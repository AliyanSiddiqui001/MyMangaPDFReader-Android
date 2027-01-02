package com.aliyan.mangapdfreader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/**
 * On-demand, on-device English OCR helper backed by Google ML Kit Text Recognition v2.
 * Runs synchronously on a caller-provided background thread and returns normalized
 * [0, 1] [WordBox] coordinates matching [PdfPageEngine.getNormalizedWords].
 */
class PageOcrEngine {

    private val latinRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    /**
     * Recognizes visible English text in [bitmap] without modifying or recycling it.
     * Runs a high-resolution original pass and a grayscale contrast-enhanced pass,
     * keeping whichever result captures more readable alphanumeric text.
     */
    fun recognizeBitmap(bitmap: Bitmap): List<WordBox> {
        val width = bitmap.width.toFloat().coerceAtLeast(1f)
        val height = bitmap.height.toFloat().coerceAtLeast(1f)

        val primaryWords = runLatinPass(bitmap, width, height)
        val primaryScore = readabilityScore(primaryWords)

        val enhanced = createEnhancedCopy(bitmap) ?: return primaryWords
        return try {
            val enhancedWords = runLatinPass(enhanced, width, height)
            val enhancedScore = readabilityScore(enhancedWords)
            if (enhancedScore > primaryScore) enhancedWords else primaryWords
        } finally {
            if (!enhanced.isRecycled) enhanced.recycle()
        }
    }

    private fun readabilityScore(words: List<WordBox>): Int {
        var score = 0
        for (wb in words) {
            for (ch in wb.text) {
                if (ch.isLetterOrDigit()) score++
            }
        }
        return score
    }

    private fun runLatinPass(bitmap: Bitmap, width: Float, height: Float): List<WordBox> {
        val latinResult = try {
            Tasks.await(latinRecognizer.process(InputImage.fromBitmap(bitmap, 0)))
        } catch (t: Throwable) {
            ReaderDiagnostics.exception("OCR Latin recognition failed", t)
            null
        }
        return latinResult?.let { extractWordBoxes(it, width, height) }.orEmpty()
    }

    private fun createEnhancedCopy(source: Bitmap): Bitmap? {
        return try {
            val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val cm = ColorMatrix().apply { setSaturation(0f) }
            val contrast = 1.35f
            val translate = (-0.5f * contrast + 0.5f) * 255f
            val contrastMatrix = ColorMatrix(
                floatArrayOf(
                    contrast, 0f, 0f, 0f, translate,
                    0f, contrast, 0f, 0f, translate,
                    0f, 0f, contrast, 0f, translate,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            cm.postConcat(contrastMatrix)
            val paint = Paint().apply {
                colorFilter = ColorMatrixColorFilter(cm)
            }
            canvas.drawBitmap(source, 0f, 0f, paint)
            out
        } catch (t: Throwable) {
            ReaderDiagnostics.exception("OCR contrast enhance failed", t)
            null
        }
    }

    private fun extractWordBoxes(
        result: Text,
        imageWidth: Float,
        imageHeight: Float
    ): List<WordBox> {
        val boxes = mutableListOf<WordBox>()
        for (block in result.textBlocks) {
            for (line in block.lines) {
                if (line.elements.isNotEmpty()) {
                    for (element in line.elements) {
                        val rect = element.boundingBox ?: continue
                        val text = element.text.trim()
                        if (text.isEmpty()) continue
                        boxes.add(
                            WordBox(
                                rect = normalizeRect(rect, imageWidth, imageHeight),
                                text = text
                            )
                        )
                    }
                } else {
                    val rect = line.boundingBox ?: continue
                    val text = line.text.trim()
                    if (text.isEmpty()) continue
                    boxes.add(
                        WordBox(
                            rect = normalizeRect(rect, imageWidth, imageHeight),
                            text = text
                        )
                    )
                }
            }
        }
        return boxes
    }

    private fun normalizeRect(
        rect: android.graphics.Rect,
        imageWidth: Float,
        imageHeight: Float
    ): RectF = RectF(
        (rect.left / imageWidth).coerceIn(0f, 1f),
        (rect.top / imageHeight).coerceIn(0f, 1f),
        (rect.right / imageWidth).coerceIn(0f, 1f),
        (rect.bottom / imageHeight).coerceIn(0f, 1f)
    )

    fun close() {
        try { latinRecognizer.close() } catch (_: Throwable) {}
    }
}
