package com.aliyan.mangapdfreader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import java.io.FileOutputStream

data class WordBox(val rect: RectF, val text: String)

class PdfPageEngine(private val context: Context) {

    private var activeFile: File? = null
    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var pdDoc: PDDocument? = null
    private var pdfBoxFailed = false

    private val wordCache = mutableMapOf<Int, List<WordBox>>()
    private val rawMasterCache = LinkedHashMap<Int, Bitmap>(3, 0.75f, true)

    @Volatile
    var pageCount: Int = 0
        private set

    init {
        PDFBoxResourceLoader.init(context.applicationContext)
    }

    fun openDocument(uri: Uri): Boolean {
        synchronized(this) {
            closeInternal()
            return try {
                val tempFile = File(context.cacheDir, "active_book.pdf")
                val inputStream = context.contentResolver.openInputStream(uri) ?: return false
                inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        input.copyTo(output)
                    }
                }
                if (!tempFile.exists() || tempFile.length() == 0L) return false

                val descriptor = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY)
                val pdfRenderer = PdfRenderer(descriptor)
                activeFile = tempFile
                pfd = descriptor
                renderer = pdfRenderer
                pageCount = pdfRenderer.pageCount
                pageCount > 0
            } catch (t: Throwable) {
                t.printStackTrace()
                closeInternal()
                false
            }
        }
    }

    private fun ensurePdDocument(): PDDocument? {
        if (pdDoc != null) return pdDoc
        if (pdfBoxFailed) return null
        val file = activeFile ?: return null
        return try {
            pdDoc = PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly())
            pdDoc
        } catch (t: Throwable) {
            t.printStackTrace()
            pdfBoxFailed = true
            null
        }
    }

    fun getPageAspectRatio(pageIndex: Int): Float {
        synchronized(this) {
            val r = renderer ?: return 0.7f
            if (pageIndex !in 0 until pageCount) return 0.7f
            return try {
                r.openPage(pageIndex).use { page ->
                    page.width.toFloat() / page.height.toFloat().coerceAtLeast(1f)
                }
            } catch (_: Throwable) {
                0.7f
            }
        }
    }

    private fun extractUntouchedSingleImage(pageIndex: Int): Bitmap? {
        val doc = ensurePdDocument() ?: return null
        return try {
            val pdPage = doc.getPage(pageIndex)
            val resources = pdPage.resources ?: return null
            val imageNames = mutableListOf<COSName>()
            for (name in resources.xObjectNames) {
                if (resources.isImageXObject(name)) {
                    imageNames.add(name)
                }
            }
            if (imageNames.size != 1) return null

            val imageObj = resources.getXObject(imageNames[0]) as? PDImageXObject ?: return null
            if (imageObj.width < 100 || imageObj.height < 100) return null

            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }

            val decoded = imageObj.createInputStream().use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            } ?: imageObj.image

            if (decoded != null && decoded.config != Bitmap.Config.ARGB_8888) {
                val argb = decoded.copy(Bitmap.Config.ARGB_8888, false)
                decoded.recycle()
                argb
            } else {
                decoded
            }
        } catch (_: Throwable) {
            null
        }
    }
    private fun getOrBuildMasterBitmap(pageIndex: Int, requestedWidth: Int): Bitmap? {
        val cached = rawMasterCache[pageIndex]
        if (cached != null && !cached.isRecycled && cached.width >= requestedWidth.coerceAtMost(2400)) {
            return cached
        }

        var master = extractUntouchedSingleImage(pageIndex)

        if (master == null) {
            val r = renderer ?: return null
            r.openPage(pageIndex).use { page ->
                val aspect = page.height.toFloat() / page.width.toFloat().coerceAtLeast(1f)
                val masterW = maxOf(requestedWidth, 1800).coerceIn(300, 2600)
                val masterH = (masterW * aspect).toInt().coerceAtLeast(300)
                val bmp = Bitmap.createBitmap(masterW, masterH, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                master = bmp
            }
        }

        val validMaster = master ?: return null
        if (cached != null && cached !== validMaster && !cached.isRecycled) {
            rawMasterCache.remove(pageIndex)
            cached.recycle()
        }
        while (rawMasterCache.size >= 2) {
            val eldestKey = rawMasterCache.keys.firstOrNull() ?: break
            val evicted = rawMasterCache.remove(eldestKey)
            if (evicted != null && !evicted.isRecycled) {
                evicted.recycle()
            }
        }
        rawMasterCache[pageIndex] = validMaster
        return validMaster
    }

    fun renderPageBitmap(
        pageIndex: Int,
        targetPhysWidth: Int,
        proseTheme: String
    ): Bitmap? {
        synchronized(this) {
            if (renderer == null || pageIndex !in 0 until pageCount) return null

            return try {
                val master = getOrBuildMasterBitmap(pageIndex, targetPhysWidth) ?: return null
                val aspect = master.height.toFloat() / master.width.toFloat().coerceAtLeast(1f)

                var w = targetPhysWidth.coerceIn(64, 2400)
                var h = (w * aspect).toInt().coerceAtLeast(64)
                if (h > 3800) {
                    h = 3800
                    w = (h / aspect).toInt().coerceAtLeast(64)
                }

                val crispBmp = LanczosResampler.resize(master, w, h)

                if (proseTheme == "original") return crispBmp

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
                canvas.drawBitmap(crispBmp, 0f, 0f, paint)
                crispBmp.recycle()
                themedBmp
            } catch (t: Throwable) {
                t.printStackTrace()
                null
            }
        }
    }

    fun getNormalizedWords(pageIndex: Int): List<WordBox> {
        synchronized(this) {
            wordCache[pageIndex]?.let { return it }
            if (pageIndex !in 0 until pageCount) return emptyList()

            val doc = ensurePdDocument() ?: return emptyList()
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
            } catch (t: Throwable) {
                t.printStackTrace()
            }
            wordCache[pageIndex] = result
            return result
        }
    }

    fun close() {
        synchronized(this) {
            closeInternal()
        }
    }

    private fun closeInternal() {
        wordCache.clear()
        val masters = rawMasterCache.values.toList()
        rawMasterCache.clear()
        masters.forEach { if (!it.isRecycled) it.recycle() }

        try { pdDoc?.close() } catch (_: Throwable) {}
        try { renderer?.close() } catch (_: Throwable) {}
        try { pfd?.close() } catch (_: Throwable) {}
        pdDoc = null
        renderer = null
        pfd = null
        activeFile = null
        pdfBoxFailed = false
        pageCount = 0
    }
}
