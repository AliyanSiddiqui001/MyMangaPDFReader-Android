package com.aliyan.mangapdfreader

import android.graphics.Bitmap
import android.graphics.RectF
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/**
 * On-demand, on-device OCR helper backed by Google ML Kit Text Recognition v2.
 * Runs synchronously on a caller-provided background thread and returns normalized
 * [0, 1] [WordBox] coordinates matching [PdfPageEngine.getNormalizedWords].
 */
class PageOcrEngine {

    private val latinRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val japaneseRecognizer by lazy {
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    }

    /**
     * Recognizes visible text in [bitmap] without modifying or recycling it.
     * Uses Latin v2 first and falls back to Japanese v2 when no text is found
     * (supporting manga vertical/horizontal Japanese layouts as well as Latin).
     */
    fun recognizeBitmap(bitmap: Bitmap): List<WordBox> {
        val width = bitmap.width.toFloat().coerceAtLeast(1f)
        val height = bitmap.height.toFloat().coerceAtLeast(1f)
        val image = InputImage.fromBitmap(bitmap, 0)

        val latinResult = try {
            Tasks.await(latinRecognizer.process(image))
        } catch (t: Throwable) {
            ReaderDiagnostics.exception("OCR Latin recognition failed", t)
            null
        }
        val latinWords = latinResult?.let { extractWordBoxes(it, width, height) }.orEmpty()
        if (latinWords.isNotEmpty()) {
            return latinWords
        }

        val jpResult = try {
            Tasks.await(japaneseRecognizer.process(image))
        } catch (t: Throwable) {
            ReaderDiagnostics.exception("OCR Japanese recognition failed", t)
            null
        }
        return jpResult?.let { extractWordBoxes(it, width, height) }.orEmpty()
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
        try { japaneseRecognizer.close() } catch (_: Throwable) {}
    }
}
