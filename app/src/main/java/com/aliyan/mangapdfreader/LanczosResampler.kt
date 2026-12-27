
package com.aliyan.mangapdfreader

import android.graphics.Bitmap
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sin

object LanczosResampler {

    private const val A = 3.0

    private val workerCount =
        Runtime.getRuntime().availableProcessors().coerceIn(2, 6)

    private val pool = Executors.newFixedThreadPool(workerCount)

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

    private fun buildTapTable(
        srcSize: Int,
        dstSize: Int
    ): TapTable {

        val scale = dstSize.toDouble() / srcSize.toDouble()
        val filterScale = if (scale < 1.0) scale else 1.0
        val support = A / filterScale

        val maxTaps =
            (ceil(support * 2.0).toInt() + 2).coerceAtLeast(1)

        val starts = IntArray(dstSize)
        val counts = IntArray(dstSize)
        val weights = FloatArray(dstSize * maxTaps)

        for (dst in 0 until dstSize) {

            val center = (dst + 0.5) / scale - 0.5

            val left =
                floor(center - support).toInt().coerceAtLeast(0)

            val right =
                ceil(center + support).toInt()
                    .coerceAtMost(srcSize - 1)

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

                starts[dst] =
                    center.toInt().coerceIn(0, srcSize - 1)

                weights[baseIdx] = 1.0f
                count = 1
            }

            counts[dst] = count
        }

        return TapTable(
            dstSize,
            starts,
            counts,
            weights,
            maxTaps
        )
    }

    private fun runParallelRows(
        totalRows: Int,
        block: (startRow: Int, endRow: Int) -> Unit
    ) {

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

            tasks.add(Callable {
                block(s, e)
            })

            row = e
        }

        pool.invokeAll(tasks)
    }

    private fun clampChannel(
        value: Float,
        minimum: Int,
        maximum: Int
    ): Int {

        return (value + 0.5f)
            .toInt()
            .coerceIn(minimum, maximum)
            .coerceIn(0, 255)
    }

    fun resize(
        src: Bitmap,
        dstW: Int,
        dstH: Int
    ): Bitmap {

        val targetW = dstW.coerceAtLeast(1)
        val targetH = dstH.coerceAtLeast(1)

        val srcW = src.width
        val srcH = src.height

        if (srcW == targetW && srcH == targetH) {
            return src.copy(Bitmap.Config.ARGB_8888, false)
        }

        val srcPixels = IntArray(srcW * srcH)

        src.getPixels(
            srcPixels,
            0,
            srcW,
            0,
            0,
            srcW,
            srcH
        )

        // Pass 1: Horizontal Lanczos-3 with anti-ringing protection.

        val hTable = buildTapTable(srcW, targetW)

        val tempPixels = IntArray(targetW * srcH)

        val hMaxTaps = hTable.maxTaps

        runParallelRows(srcH) { startY, endY ->

            for (y in startY until endY) {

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

                    var aMin = 255
                    var rMin = 255
                    var gMin = 255
                    var bMin = 255

                    var aMax = 0
                    var rMax = 0
                    var gMax = 0
                    var bMax = 0

                    for (t in 0 until count) {

                        val w = hTable.weights[wBase + t]

                        val px = srcPixels[srcRow + start + t]

                        val a = (px ushr 24) and 0xFF
                        val r = (px ushr 16) and 0xFF
                        val g = (px ushr 8) and 0xFF
                        val b = px and 0xFF

                        aSum += a * w
                        rSum += r * w
                        gSum += g * w
                        bSum += b * w

                        aMin = minOf(aMin, a)
                        rMin = minOf(rMin, r)
                        gMin = minOf(gMin, g)
                        bMin = minOf(bMin, b)

                        aMax = maxOf(aMax, a)
                        rMax = maxOf(rMax, r)
                        gMax = maxOf(gMax, g)
                        bMax = maxOf(bMax, b)
                    }

                    val outA = clampChannel(aSum, aMin, aMax)
                    val outR = clampChannel(rSum, rMin, rMax)
                    val outG = clampChannel(gSum, gMin, gMax)
                    val outB = clampChannel(bSum, bMin, bMax)

                    tempPixels[dstRow + x] =
                        (outA shl 24) or
                        (outR shl 16) or
                        (outG shl 8) or
                        outB
                }
            }
        }

        // Pass 2: Vertical Lanczos-3 with anti-ringing protection.

        val vTable = buildTapTable(srcH, targetH)

        val dstPixels = IntArray(targetW * targetH)

        val vMaxTaps = vTable.maxTaps

        runParallelRows(targetH) { startY, endY ->

            for (y in startY until endY) {

                val start = vTable.starts[y]
                val count = vTable.counts[y]
                val wBase = y * vMaxTaps
                val dstRow = y * targetW

                for (x in 0 until targetW) {

                    var aSum = 0f
                    var rSum = 0f
                    var gSum = 0f
                    var bSum = 0f

                    var aMin = 255
                    var rMin = 255
                    var gMin = 255
                    var bMin = 255

                    var aMax = 0
                    var rMax = 0
                    var gMax = 0
                    var bMax = 0

                    for (t in 0 until count) {

                        val w = vTable.weights[wBase + t]

                        val px =
                            tempPixels[(start + t) * targetW + x]

                        val a = (px ushr 24) and 0xFF
                        val r = (px ushr 16) and 0xFF
                        val g = (px ushr 8) and 0xFF
                        val b = px and 0xFF

                        aSum += a * w
                        rSum += r * w
                        gSum += g * w
                        bSum += b * w

                        aMin = minOf(aMin, a)
                        rMin = minOf(rMin, r)
                        gMin = minOf(gMin, g)
                        bMin = minOf(bMin, b)

                        aMax = maxOf(aMax, a)
                        rMax = maxOf(rMax, r)
                        gMax = maxOf(gMax, g)
                        bMax = maxOf(bMax, b)
                    }

                    val outA = clampChannel(aSum, aMin, aMax)
                    val outR = clampChannel(rSum, rMin, rMax)
                    val outG = clampChannel(gSum, gMin, gMax)
                    val outB = clampChannel(bSum, bMin, bMax)

                    dstPixels[dstRow + x] =
                        (outA shl 24) or
                        (outR shl 16) or
                        (outG shl 8) or
                        outB
                }
            }
        }

        val out = Bitmap.createBitmap(
            targetW,
            targetH,
            Bitmap.Config.ARGB_8888
        )

        out.setPixels(
            dstPixels,
            0,
            targetW,
            0,
            0,
            targetW,
            targetH
        )

        return out
    }
}
