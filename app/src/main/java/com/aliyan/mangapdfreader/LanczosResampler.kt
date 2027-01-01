package com.aliyan.mangapdfreader

import android.graphics.Bitmap
import android.graphics.ColorSpace
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sin

object LanczosResampler {

    private const val A = 3.0
    private const val INTERMEDIATE_MAX = 65_535.0
    private val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(1, 6)
    private val pool = Executors.newFixedThreadPool(workerCount)
    private val srgbToLinear = FloatArray(256) { channel ->
        val encoded = channel / 255.0
        (if (encoded <= 0.04045) encoded / 12.92
        else Math.pow((encoded + 0.055) / 1.055, 2.4)).toFloat()
    }
    private val linearToSrgb = ByteArray(65_536) { sample ->
        val linear = sample / INTERMEDIATE_MAX
        val encoded = if (linear <= 0.0031308) {
            linear * 12.92
        } else {
            1.055 * Math.pow(linear, 1.0 / 2.4) - 0.055
        }
        (encoded * 255.0 + 0.5).toInt().coerceIn(0, 255).toByte()
    }

    private fun lanczosKernel(x: Double): Double {
        val ax = if (x < 0.0) -x else x
        if (ax == 0.0) return 1.0
        if (ax >= A) return 0.0
        val pix = PI * ax
        return (A * sin(pix) * sin(pix / A)) / (pix * pix)
    }

    private class TapTable(
        val starts: IntArray,
        val counts: IntArray,
        val weights: DoubleArray,
        val maxTaps: Int,
        val clampStarts: IntArray,
        val clampEnds: IntArray
    )

    private fun buildTapTable(srcSize: Int, dstSize: Int): TapTable {
        val scale = dstSize.toDouble() / srcSize.toDouble()
        val filterScale = if (scale < 1.0) scale else 1.0
        val support = A / filterScale
        val maxTaps = (ceil(support * 2.0).toInt() + 2).coerceAtLeast(1)

        val starts = IntArray(dstSize)
        val counts = IntArray(dstSize)
        val weights = DoubleArray(Math.multiplyExact(dstSize, maxTaps))
        val clampStarts = IntArray(dstSize)
        val clampEnds = IntArray(dstSize)

        for (dst in 0 until dstSize) {
            val center = (dst + 0.5) / scale - 0.5
            val left = floor(center - support).toInt().coerceAtLeast(0)
            val right = ceil(center + support).toInt().coerceAtMost(srcSize - 1)
            val footprintRadius = 0.5 / scale

            starts[dst] = left
            clampStarts[dst] = minOf(
                floor(center).toInt(),
                floor(center - footprintRadius - 0.5).toInt() + 1
            ).coerceIn(0, srcSize - 1)
            clampEnds[dst] = maxOf(
                floor(center).toInt() + 1,
                ceil(center + footprintRadius + 0.5).toInt() - 1
            ).coerceIn(0, srcSize - 1)
            var count = 0
            var weightSum = 0.0
            val baseIdx = dst * maxTaps

            for (src in left..right) {
                val w = lanczosKernel((src - center) * filterScale)
                weights[baseIdx + count] = w
                weightSum += w
                count++
            }

            if (weightSum != 0.0) {
                val invSum = 1.0 / weightSum
                for (i in 0 until count) {
                    weights[baseIdx + i] *= invSum
                }
            } else {
                starts[dst] = center.toInt().coerceIn(0, srcSize - 1)
                weights[baseIdx] = 1.0
                count = 1
            }
            counts[dst] = count
        }

        return TapTable(starts, counts, weights, maxTaps, clampStarts, clampEnds)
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
        val futures = try {
            pool.invokeAll(tasks)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Lanczos resampling interrupted").also {
                it.initCause(interrupted)
            }
        }
        try {
            futures.forEach { it.get() }
        } catch (interrupted: InterruptedException) {
            futures.forEach { it.cancel(true) }
            Thread.currentThread().interrupt()
            throw CancellationException("Lanczos resampling interrupted").also {
                it.initCause(interrupted)
            }
        } catch (failure: ExecutionException) {
            futures.forEach { it.cancel(true) }
            throw failure.cause ?: failure
        } catch (cancelled: CancellationException) {
            futures.forEach { it.cancel(true) }
            throw cancelled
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

        if (srcW == targetW && srcH == targetH) {
            val out = createSrgbBitmap(targetW, targetH)
            val rowPixels = IntArray(srcW)
            for (row in 0 until srcH) {
                readSourceRow(row, rowPixels)
                out.setPixels(rowPixels, 0, targetW, 0, row, targetW, 1)
            }
            return out
        }

        val hTable = buildTapTable(srcW, targetW)
        val tempPixelCount = Math.multiplyExact(
            Math.multiplyExact(targetW, srcH),
            4
        )
        // 16-bit linear samples preserve more precision than the 8-bit source and output.
        val tempPixels = ShortArray(tempPixelCount)

        runParallelRows(srcH) { startY, endY ->
            val sourceRow = IntArray(srcW)
            for (y in startY until endY) {
                checkWorkerInterrupted()
                readSourceRow(y, sourceRow)
                val dstRow = y * targetW * 4
                for (x in 0 until targetW) {
                    val start = hTable.starts[x]
                    val count = hTable.counts[x]
                    val wBase = x * hTable.maxTaps
                    var minA = 1f
                    var minR = 1f
                    var minG = 1f
                    var minB = 1f
                    var maxA = 0f
                    var maxR = 0f
                    var maxG = 0f
                    var maxB = 0f
                    for (sampleX in hTable.clampStarts[x]..hTable.clampEnds[x]) {
                        val px = sourceRow[sampleX]
                        val alpha = ((px ushr 24) and 0xFF) / 255f
                        val r = srgbToLinear[(px ushr 16) and 0xFF] * alpha
                        val g = srgbToLinear[(px ushr 8) and 0xFF] * alpha
                        val b = srgbToLinear[px and 0xFF] * alpha
                        minA = minOf(minA, alpha)
                        minR = minOf(minR, r)
                        minG = minOf(minG, g)
                        minB = minOf(minB, b)
                        maxA = maxOf(maxA, alpha)
                        maxR = maxOf(maxR, r)
                        maxG = maxOf(maxG, g)
                        maxB = maxOf(maxB, b)
                    }

                    var aSum = 0.0
                    var rSum = 0.0
                    var gSum = 0.0
                    var bSum = 0.0

                    for (t in 0 until count) {
                        val w = hTable.weights[wBase + t]
                        val px = sourceRow[start + t]
                        val alpha = ((px ushr 24) and 0xFF) / 255.0
                        aSum += alpha * w
                        rSum += srgbToLinear[(px ushr 16) and 0xFF] * alpha * w
                        gSum += srgbToLinear[(px ushr 8) and 0xFF] * alpha * w
                        bSum += srgbToLinear[px and 0xFF] * alpha * w
                    }

                    val offset = dstRow + x * 4
                    tempPixels[offset] = toIntermediateSample(
                        aSum.coerceIn(minA.toDouble(), maxA.toDouble())
                    )
                    tempPixels[offset + 1] = toIntermediateSample(
                        rSum.coerceIn(minR.toDouble(), maxR.toDouble())
                    )
                    tempPixels[offset + 2] = toIntermediateSample(
                        gSum.coerceIn(minG.toDouble(), maxG.toDouble())
                    )
                    tempPixels[offset + 3] = toIntermediateSample(
                        bSum.coerceIn(minB.toDouble(), maxB.toDouble())
                    )
                }
            }
        }

        val vTable = buildTapTable(srcH, targetH)
        val dstPixels = IntArray(Math.multiplyExact(targetW, targetH))

        runParallelRows(targetH) { startY, endY ->
            for (y in startY until endY) {
                checkWorkerInterrupted()
                val start = vTable.starts[y]
                val count = vTable.counts[y]
                val wBase = y * vTable.maxTaps
                val dstRow = y * targetW
                for (x in 0 until targetW) {
                    var minA = 1f
                    var minR = 1f
                    var minG = 1f
                    var minB = 1f
                    var maxA = 0f
                    var maxR = 0f
                    var maxG = 0f
                    var maxB = 0f
                    for (sampleY in vTable.clampStarts[y]..vTable.clampEnds[y]) {
                        val sourceOffset = (sampleY * targetW + x) * 4
                        val alpha = fromIntermediateSample(tempPixels[sourceOffset])
                        val r = fromIntermediateSample(tempPixels[sourceOffset + 1])
                        val g = fromIntermediateSample(tempPixels[sourceOffset + 2])
                        val b = fromIntermediateSample(tempPixels[sourceOffset + 3])
                        minA = minOf(minA, alpha)
                        minR = minOf(minR, r)
                        minG = minOf(minG, g)
                        minB = minOf(minB, b)
                        maxA = maxOf(maxA, alpha)
                        maxR = maxOf(maxR, r)
                        maxG = maxOf(maxG, g)
                        maxB = maxOf(maxB, b)
                    }
                    var aSum = 0.0
                    var rSum = 0.0
                    var gSum = 0.0
                    var bSum = 0.0

                    for (t in 0 until count) {
                        val w = vTable.weights[wBase + t]
                        val sourceOffset = ((start + t) * targetW + x) * 4
                        aSum += fromIntermediateSample(tempPixels[sourceOffset]) * w
                        rSum += fromIntermediateSample(tempPixels[sourceOffset + 1]) * w
                        gSum += fromIntermediateSample(tempPixels[sourceOffset + 2]) * w
                        bSum += fromIntermediateSample(tempPixels[sourceOffset + 3]) * w
                    }

                    val alpha = aSum.coerceIn(minA.toDouble(), maxA.toDouble()).toFloat()
                    val premultipliedRed =
                        rSum.coerceIn(minR.toDouble(), maxR.toDouble()).toFloat()
                    val premultipliedGreen =
                        gSum.coerceIn(minG.toDouble(), maxG.toDouble()).toFloat()
                    val premultipliedBlue =
                        bSum.coerceIn(minB.toDouble(), maxB.toDouble()).toFloat()
                    val alphaByte = (alpha * 255f + 0.5f).toInt().coerceIn(0, 255)
                    val pixel = if (alpha <= 0f) {
                        0
                    } else {
                        val red = linearToSrgbByte(premultipliedRed / alpha)
                        val green = linearToSrgbByte(premultipliedGreen / alpha)
                        val blue = linearToSrgbByte(premultipliedBlue / alpha)
                        (alphaByte shl 24) or (red shl 16) or (green shl 8) or blue
                    }
                    dstPixels[dstRow + x] = pixel
                }
            }
        }

        val out = createSrgbBitmap(targetW, targetH)
        out.setPixels(dstPixels, 0, targetW, 0, 0, targetW, targetH)
        return out
    }

    private fun linearToSrgbByte(value: Float): Int {
        val sample = (value.coerceIn(0f, 1f) * INTERMEDIATE_MAX.toFloat() + 0.5f)
            .toInt().coerceIn(0, 65_535)
        return linearToSrgb[sample].toInt() and 0xFF
    }

    private fun toIntermediateSample(value: Double): Short {
        return (value.coerceIn(0.0, 1.0) * INTERMEDIATE_MAX + 0.5).toInt().toShort()
    }

    private fun fromIntermediateSample(value: Short): Float {
        return ((value.toInt() and 0xFFFF) / INTERMEDIATE_MAX).toFloat()
    }

    private fun createSrgbBitmap(width: Int, height: Int): Bitmap {
        return Bitmap.createBitmap(
            width,
            height,
            Bitmap.Config.ARGB_8888,
            true,
            ColorSpace.get(ColorSpace.Named.SRGB)
        )
    }

    private fun checkWorkerInterrupted() {
        if (Thread.currentThread().isInterrupted) {
            throw CancellationException("Lanczos resampling cancelled")
        }
    }
}
