package com.aliyan.mangapdfreader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import java.io.FileOutputStream

data class WordBox(val rect: RectF, val text: String)

class PdfPageEngine(private val context: Context) {

    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var pdDoc: PDDocument? = null
    private val wordCache = mutableMapOf<Int, List<WordBox>>()
    var pageCount: Int = 0
        private set

    init {
        PDFBoxResourceLoader.init(context.applicationContext)
    }

    fun openDocument(uri: Uri): Boolean {
        close()
        return try {
            val tempFile = File(context.cacheDir, "active_book.pdf")
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    input.copyTo(output)
                }
            }
            pfd = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(pfd!!)
            pageCount = renderer!!.pageCount
            pdDoc = PDDocument.load(tempFile)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun getPageAspectRatio(pageIndex: Int): Float {
        val r = renderer ?: return 0.7f
        if (pageIndex !in 0 until pageCount) return 0.7f
        synchronized(this) {
            r.openPage(pageIndex).use { page ->
                return page.width.toFloat() / page.height.toFloat().coerceAtLeast(1f)
            }
        }
    }
    fun renderPageBitmap(
        pageIndex: Int,
        targetPhysWidth: Int,
        proseTheme: String
    ): Bitmap? {
        val r = renderer ?: return null
        if (pageIndex !in 0 until pageCount) return null

        synchronized(this) {
            r.openPage(pageIndex).use { page ->
                val aspect = page.height.toFloat() / page.width.toFloat().coerceAtLeast(1f)
                val w = targetPhysWidth.coerceAtLeast(64)
                val h = (w * aspect).toInt().coerceAtLeast(64)

                val rawBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                rawBmp.eraseColor(Color.WHITE)
                page.render(rawBmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                if (proseTheme == "original") return rawBmp

                val themedBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(themedBmp)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)

                val cm = if (proseTheme == "sepia") {
                    ColorMatrix(
                        floatArrayOf(
                            0.710f, 0f, 0f, 0f, 59f,
                            0f, 0.733f, 0f, 0f, 38f,
                            0f, 0f, 0.737f, 0f, 24f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                } else {
                    ColorMatrix(
                        floatArrayOf(
                            -0.804f, 0f, 0f, 0f, 220f,
                            0f, -0.804f, 0f, 0f, 220f,
                            0f, 0f, -0.804f, 0f, 220f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                }
                paint.colorFilter = ColorMatrixColorFilter(cm)
                canvas.drawBitmap(rawBmp, 0f, 0f, paint)
                rawBmp.recycle()
                return themedBmp
            }
        }
    }

    fun getNormalizedWords(pageIndex: Int): List<WordBox> {
        wordCache[pageIndex]?.let { return it }
        val doc = pdDoc ?: return emptyList()
        if (pageIndex !in 0 until pageCount) return emptyList()

        val result = mutableListOf<WordBox>()
        try {
            val pdPage = doc.getPage(pageIndex)
            val pageW = pdPage.mediaBox.width.coerceAtLeast(1f)
            val pageH = pdPage.mediaBox.height.coerceAtLeast(1f)

            val stripper = object : PDFTextStripper() {
                override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
                    var wordBuf = StringBuilder()
                    var box: RectF? = null
                    for (tp in textPositions) {
                        val ch = tp.unicode
                        if (ch.isBlank()) {
                            if (wordBuf.isNotEmpty() && box != null) {
                                result.add(WordBox(box!!, wordBuf.toString()))
                                wordBuf = StringBuilder()
                                box = null
                            }
                        } else {
                            val r = RectF(
                                tp.xDirAdj / pageW,
                                (tp.yDirAdj - tp.heightDir) / pageH,
                                (tp.xDirAdj + tp.widthDirAdj) / pageW,
                                (tp.yDirAdj + tp.heightDir * 0.25f) / pageH
                            )
                            box = if (box == null) r else RectF(
                                minOf(box!!.left, r.left),
                                minOf(box!!.top, r.top),
                                maxOf(box!!.right, r.right),
                                maxOf(box!!.bottom, r.bottom)
                            )
                            wordBuf.append(ch)
                        }
                    }
                    if (wordBuf.isNotEmpty() && box != null) {
                        result.add(WordBox(box!!, wordBuf.toString()))
                    }
                }
            }
            stripper.startPage = pageIndex + 1
            stripper.endPage = pageIndex + 1
            stripper.getText(doc)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        wordCache[pageIndex] = result
        return result
    }

    fun close() {
        wordCache.clear()
        try { pdDoc?.close() } catch (_: Exception) {}
        try { renderer?.close() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        pdDoc = null
        renderer = null
        pfd = null
        pageCount = 0
    }
}
