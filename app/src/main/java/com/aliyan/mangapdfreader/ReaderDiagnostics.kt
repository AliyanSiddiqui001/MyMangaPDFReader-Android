package com.aliyan.mangapdfreader

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

object ReaderDiagnostics {

    private const val TAG = "MangaReaderDiag"
    private const val MAX_ENTRIES = 600
    private val entries = ArrayDeque<String>(MAX_ENTRIES)
    private val timestampFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun record(event: String) {
        val line = "${timestampFormat.format(Date())} ${Thread.currentThread().name}: $event"
        if (entries.size == MAX_ENTRIES) entries.removeFirst()
        entries.addLast(line)
        Log.i(TAG, line)
    }

    fun exception(event: String, error: Throwable) {
        val message = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
        record("$event failed: $message")
        Log.e(TAG, event, error)
    }

    fun bitmapSummary(bitmap: Bitmap): String {
        var minLuma = 255
        var maxLuma = 0
        var nonWhiteSamples = 0
        val samplesPerAxis = 12
        for (sampleY in 0 until samplesPerAxis) {
            val y = ((sampleY + 0.5f) * bitmap.height / samplesPerAxis)
                .toInt().coerceIn(0, bitmap.height - 1)
            for (sampleX in 0 until samplesPerAxis) {
                val x = ((sampleX + 0.5f) * bitmap.width / samplesPerAxis)
                    .toInt().coerceIn(0, bitmap.width - 1)
                val color = bitmap.getPixel(x, y)
                val luma = (Color.red(color) * 299 + Color.green(color) * 587 +
                    Color.blue(color) * 114) / 1000
                minLuma = minOf(minLuma, luma)
                maxLuma = maxOf(maxLuma, luma)
                if (luma < 250) nonWhiteSamples++
            }
        }
        return "${bitmap.width}x${bitmap.height} ${bitmap.config} " +
            "samplesNonWhite=$nonWhiteSamples/144 luma=$minLuma..$maxLuma"
    }

    @Synchronized
    fun report(): String = buildString {
        appendLine("MyMangaPDFReader diagnostic log")
        appendLine("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
        val runtime = Runtime.getRuntime()
        appendLine(
            "Memory: used=${(runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024}MB " +
                "heap=${runtime.totalMemory() / 1024 / 1024}MB max=${runtime.maxMemory() / 1024 / 1024}MB"
        )
        appendLine("Events: ${entries.size}")
        entries.forEach { appendLine(it) }
    }
}
