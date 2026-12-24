package com.aliyan.mangapdfreader

import android.graphics.Bitmap
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sin

object LanczosResampler {

    private const val A = 3.0 // True Lanczos-3 kernel radius

    private fun lanczosKernel(x: Double): Double {
        val ax = if (x < 0.0) -x else x
        if (ax == 0.0) return 1.0
        if (ax >= A) return 0.0
        val pix = PI * ax
        return (A * sin(pix) * sin(pix / A)) / (pix * pix)
    }

    private class TapTable(
        val dstSize: Int,
        val starts: IntArray,
        val counts: IntArray,
        val weights: FloatArray,
        val maxTaps: Int
    )

    private fun buildTapTable(srcSize: Int, dstSize: Int): TapTable {
        val scale = dstSize.toDouble() / srcSize.toDouble()
        // Support radius widens when downscaling (anti-aliased), stays 3.0 when upscaling
        val filterScale = if (scale < 1.0) scale else 1.0
        val support = A / filterScale
        val maxTaps = (ceil(support * 2.0).toInt() + 2).coerceAtLeast(1)

        val starts = IntArray(dstSize)
        val counts = IntArray(dstSize)
        val weights = FloatArray(dstSize * maxTaps)

        for (dst in 0 until dstSize) {
            val center = (dst + 0.5) / scale - 0.5
            val left = floor(center - support).toInt().coerceAtLeast(0)
            val right = ceil(center + support).toInt().coerceAtMost(srcSize - 1)

            starts[dst] = left
            var count = 0
            var weightSum = 0.0
            val baseIdx = dst * maxTaps

            for (src in left..right) {
                val w = lanczosKernel((src - center) * filterScale)
                if (w != 0.0) {
                    weights[baseIdx + count] = w.toFloat()
                    weightSum += w
                    count++
                }
            }

            if (weightSum != 0.0) {
                val invSum = (1.0 / weightSum).toFloat()
                for (i in 0 until count) {
                    weights[baseIdx + i] *= invSum
                }
            } else {
                starts[dst] = center.toInt().coerceIn(0, srcSize - 1)
                weights[baseIdx] = 1.0f
                count = 1
            }
            counts[dst] = count
        }

        return TapTable(dstSize, starts, counts, weights, maxTaps)
    }

    /**
     * Two-pass separable Lanczos-3 resampling (Horizontal -> Vertical)
     * for both downscaling and upscaling without color shift or whitening.
     */
    fun resize(src: Bitmap, dstW: Int, dstH: Int): Bitmap {
        val targetW = dstW.coerceAtLeast(1)
        val targetH = dstH.coerceAtLeast(1)
        val srcW = src.width
        val srcH = src.height

        if (srcW == targetW && srcH == targetH) {
            return src.copy(Bitmap.Config.ARGB_8888, false)
        }

        val srcPixels = IntArray(srcW * srcH)
        src.getPixels(srcPixels, 0, srcW, 0, 0, srcW, srcH)

        // Pass 1: Horizontal resample (srcW x srcH -> targetW x srcH)
        val hTable = buildTapTable(srcW, targetW)
        val tempPixels = IntArray(targetW * srcH)
        val hMaxTaps = hTable.maxTaps

        for (y in 0 until srcH) {
            val srcRow = y * srcW
            val dstRow = y * targetW
            for (x in 0 until targetW) {
                val start = hTable.starts[x]
                val count = hTable.counts[x]
                val wBase = x * hMaxTaps

                var aSum = 0f
                var rSum = 0f
                var gSum = 0f
                var bSum = 0f

                for (t in 0 until count) {
                    val w = hTable.weights[wBase + t]
                    val px = srcPixels[srcRow + start + t]
                    aSum += ((px ushr 24) and 0xFF) * w
                    rSum += ((px ushr 16) and 0xFF) * w
                    gSum += ((px ushr 8) and 0xFF) * w
                    bSum += (px and 0xFF) * w
                }

                val a = (aSum + 0.5f).toInt().coerceIn(0, 255)
                val r = (rSum + 0.5f).toInt().coerceIn(0, 255)
                val g = (gSum + 0.5f).toInt().coerceIn(0, 255)
                val b = (bSum + 0.5f).toInt().coerceIn(0, 255)
                tempPixels[dstRow + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        // Pass 2: Vertical resample (targetW x srcH -> targetW x targetH)
        val vTable = buildTapTable(srcH, targetH)
        val dstPixels = IntArray(targetW * targetH)
        val vMaxTaps = vTable.maxTaps

        for (y in 0 until targetH) {
            val start = vTable.starts[y]
            val count = vTable.counts[y]
            val wBase = y * vMaxTaps
            val dstRow = y * targetW

            for (x in 0 until targetW) {
                var aSum = 0f
                var rSum = 0f
                var gSum = 0f
                var bSum = 0f

                for (t in 0 until count) {
                    val w = vTable.weights[wBase + t]
                    val px = tempPixels[(start + t) * targetW + x]
                    aSum += ((px ushr 24) and 0xFF) * w
                    rSum += ((px ushr 16) and 0xFF) * w
                    gSum += ((px ushr 8) and 0xFF) * w
                    bSum += (px and 0xFF) * w
                }

                val a = (aSum + 0.5f).toInt().coerceIn(0, 255)
                val r = (rSum + 0.5f).toInt().coerceIn(0, 255)
                val g = (gSum + 0.5f).toInt().coerceIn(0, 255)
                val b = (bSum + 0.5f).toInt().coerceIn(0, 255)
                dstPixels[dstRow + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        out.setPixels(dstPixels, 0, targetW, 0, 0, targetW, targetH)
        return out
    }
}
