package com.aliyan.mangapdfreader

import android.graphics.Bitmap
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sin

object LanczosResampler {

    private const val A = 3.0 // True 6-tap Lanczos-3 kernel (matches Perfect Viewer & PC pyvips)
    private val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
    private val pool = Executors.newFixedThreadPool(workerCount)

    private fun lanczosKernel(x: Double): Double {
        val ax = if (x < 0.0) -x else x
        if (ax == 0.0) return 1.0
        if (ax >= A) return 0.0
        val pix = PI * ax
        return (A * sin(pix) * sin(pix / A)) / (pix * pix)
    }

    private inline fun clampToRange(value: Float, minimum: Int, maximum: Int): Float {
        return value.coerceIn(minimum.toFloat(), maximum.toFloat())
    }

    private inline fun clampToRange(value: Float, minimum: Float, maximum: Float): Float {
        return value.coerceIn(minimum, maximum)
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
        val filterScale = if (scale < 1.0) scale else 1.0
        val support = A / filterScale
        val maxTaps = (ceil(support * 2.0).toInt() + 2).coerceAtLeast(1)

        val starts = IntArray(dstSize)
        val counts = IntArray(dstSize)
        val weights = FloatArray(Math.multiplyExact(dstSize, maxTaps))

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

    private fun runParallelRows(totalRows: Int, block: (startRow: Int, endRow: Int) -> Unit) {
        if (totalRows < 64) {
            block(0, totalRows)
            return
        }
        val chunk = (totalRows + workerCount - 1) / workerCount
        val tasks = ArrayList<Callable<Unit>>(workerCount)
        var row = 0
        while (row < totalRows) {
            val s = row
            val e = (row + chunk).coerceAtMost(totalRows)
            tasks.add(Callable { block(s, e) })
            row = e
        }
        val futures: List<Future<Unit>> = pool.invokeAll(tasks)
        try {
            futures.forEach { it.get() }
        } catch (failure: Throwable) {
            futures.forEach { it.cancel(true) }
            throw failure
        }
    }

    fun resize(src: Bitmap, dstW: Int, dstH: Int): Bitmap {
        val srcW = src.width
        val srcH = src.height
        val targetW = dstW.coerceAtLeast(1)
        val targetH = dstH.coerceAtLeast(1)

        if (srcW == targetW && srcH == targetH) {
            return src.copy(Bitmap.Config.ARGB_8888, false)
        }

        return resize(srcW, srcH, targetW, targetH) { row, pixels ->
            synchronized(src) {
                src.getPixels(pixels, 0, srcW, 0, row, srcW, 1)
            }
        }
    }

    fun resize(
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        readSourceRow: (row: Int, pixels: IntArray) -> Unit
    ): Bitmap {
        require(srcW > 0 && srcH > 0)
        val targetW = dstW.coerceAtLeast(1)
        val targetH = dstH.coerceAtLeast(1)
        val horizontalScale = targetW.toDouble() / srcW.toDouble()
        val verticalScale = targetH.toDouble() / srcH.toDouble()

        if (srcW == targetW && srcH == targetH) {
            val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val rowPixels = IntArray(srcW)
            for (row in 0 until srcH) {
                readSourceRow(row, rowPixels)
                out.setPixels(rowPixels, 0, targetW, 0, row, targetW, 1)
            }
            return out
        }

        // Pass 1: Horizontal Lanczos-3
        val hTable = buildTapTable(srcW, targetW)
        val tempPixels = IntArray(Math.multiplyExact(targetW, srcH))
        val hMaxTaps = hTable.maxTaps

        runParallelRows(srcH) { startY, endY ->
            val sourceRow = IntArray(srcW)
            for (y in startY until endY) {
                readSourceRow(y, sourceRow)
                val dstRow = y * targetW
                for (x in 0 until targetW) {
                    val start = hTable.starts[x]
                    val count = hTable.counts[x]
                    val wBase = x * hMaxTaps
                    val center = (x + 0.5) / horizontalScale - 0.5
                    val footprintRadius = 0.5 / horizontalScale
                    // Bound ringing without discarding ink covered by this output pixel.
                    val rangeStart = minOf(
                        floor(center).toInt(),
                        floor(center - footprintRadius - 0.5).toInt() + 1
                    ).coerceIn(0, srcW - 1)
                    val rangeEnd = maxOf(
                        floor(center).toInt() + 1,
                        ceil(center + footprintRadius + 0.5).toInt() - 1
                    ).coerceIn(0, srcW - 1)
                    var minA = 255
                    var minR = 255f
                    var minG = 255f
                    var minB = 255f
                    var maxA = 0
                    var maxR = 0f
                    var maxG = 0f
                    var maxB = 0f
                    for (sampleX in rangeStart..rangeEnd) {
                        val px = sourceRow[sampleX]
                        val a = (px ushr 24) and 0xFF
                        val alpha = a / 255f
                        val r = ((px ushr 16) and 0xFF) * alpha
                        val g = ((px ushr 8) and 0xFF) * alpha
                        val b = (px and 0xFF) * alpha
                        minA = minOf(minA, a)
                        minR = minOf(minR, r)
                        minG = minOf(minG, g)
                        minB = minOf(minB, b)
                        maxA = maxOf(maxA, a)
                        maxR = maxOf(maxR, r)
                        maxG = maxOf(maxG, g)
                        maxB = maxOf(maxB, b)
                    }

                    var aSum = 0f
                    var rSum = 0f
                    var gSum = 0f
                    var bSum = 0f

                    for (t in 0 until count) {
                        val w = hTable.weights[wBase + t]
                        val px = sourceRow[start + t]
                        val alpha = (px ushr 24) and 0xFF
                        val alphaScale = alpha / 255f
                        aSum += alpha * w
                        rSum += ((px ushr 16) and 0xFF) * alphaScale * w
                        gSum += ((px ushr 8) and 0xFF) * alphaScale * w
                        bSum += (px and 0xFF) * alphaScale * w
                    }

                    val a = (clampToRange(aSum, minA, maxA) + 0.5f).toInt()
                    val alpha = a / 255f
                    val r = unpremultiply(clampToRange(rSum, minR, maxR), alpha)
                    val g = unpremultiply(clampToRange(gSum, minG, maxG), alpha)
                    val b = unpremultiply(clampToRange(bSum, minB, maxB), alpha)
                    tempPixels[dstRow + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        // Pass 2: Vertical Lanczos-3
        val vTable = buildTapTable(srcH, targetH)
        val dstPixels = IntArray(Math.multiplyExact(targetW, targetH))
        val vMaxTaps = vTable.maxTaps

        runParallelRows(targetH) { startY, endY ->
            for (y in startY until endY) {
                val start = vTable.starts[y]
                val count = vTable.counts[y]
                val wBase = y * vMaxTaps
                val dstRow = y * targetW
                val center = (y + 0.5) / verticalScale - 0.5
                val footprintRadius = 0.5 / verticalScale
                val rangeStart = minOf(
                    floor(center).toInt(),
                    floor(center - footprintRadius - 0.5).toInt() + 1
                ).coerceIn(0, srcH - 1)
                val rangeEnd = maxOf(
                    floor(center).toInt() + 1,
                    ceil(center + footprintRadius + 0.5).toInt() - 1
                ).coerceIn(0, srcH - 1)

                for (x in 0 until targetW) {
                    var minA = 255
                    var minR = 255f
                    var minG = 255f
                    var minB = 255f
                    var maxA = 0
                    var maxR = 0f
                    var maxG = 0f
                    var maxB = 0f
                    for (sampleY in rangeStart..rangeEnd) {
                        val px = tempPixels[sampleY * targetW + x]
                        val a = (px ushr 24) and 0xFF
                        val alpha = a / 255f
                        val r = ((px ushr 16) and 0xFF) * alpha
                        val g = ((px ushr 8) and 0xFF) * alpha
                        val b = (px and 0xFF) * alpha
                        minA = minOf(minA, a)
                        minR = minOf(minR, r)
                        minG = minOf(minG, g)
                        minB = minOf(minB, b)
                        maxA = maxOf(maxA, a)
                        maxR = maxOf(maxR, r)
                        maxG = maxOf(maxG, g)
                        maxB = maxOf(maxB, b)
                    }
                    var aSum = 0f
                    var rSum = 0f
                    var gSum = 0f
                    var bSum = 0f

                    for (t in 0 until count) {
                        val w = vTable.weights[wBase + t]
                        val px = tempPixels[(start + t) * targetW + x]
                        val alpha = (px ushr 24) and 0xFF
                        val alphaScale = alpha / 255f
                        aSum += alpha * w
                        rSum += ((px ushr 16) and 0xFF) * alphaScale * w
                        gSum += ((px ushr 8) and 0xFF) * alphaScale * w
                        bSum += (px and 0xFF) * alphaScale * w
                    }

                    val a = (clampToRange(aSum, minA, maxA) + 0.5f).toInt()
                    val alpha = a / 255f
                    val r = unpremultiply(clampToRange(rSum, minR, maxR), alpha)
                    val g = unpremultiply(clampToRange(gSum, minG, maxG), alpha)
                    val b = unpremultiply(clampToRange(bSum, minB, maxB), alpha)
                    dstPixels[dstRow + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        out.setPixels(dstPixels, 0, targetW, 0, 0, targetW, targetH)
        return out
    }

    private fun unpremultiply(value: Float, alpha: Float): Int {
        if (alpha <= 0f) return 0
        return (value / alpha + 0.5f).toInt().coerceIn(0, 255)
    }
}
