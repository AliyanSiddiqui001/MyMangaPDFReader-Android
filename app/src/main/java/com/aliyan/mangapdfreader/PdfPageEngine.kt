package com.aliyan.mangapdfreader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.artifex.mupdf.fitz.ColorSpace
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFObject
import com.artifex.mupdf.fitz.PDFPage
import com.artifex.mupdf.fitz.SeekableInputStream
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.sqrt

data class WordBox(val rect: RectF, val text: String)

class PdfPageEngine(private val context: Context) {

    private var pfd: ParcelFileDescriptor? = null
    private var fis: FileInputStream? = null
    private var doc: Document? = null
    private val wordCache = mutableMapOf<Int, List<WordBox>>()
    private val aspectCache = mutableMapOf<Int, Float>()

    private var cachedMasterPage = -1
    private var cachedMasterBmp: Bitmap? = null

    @Volatile
    var pageCount: Int = 0
        private set

    init {
        cleanOldCache()
    }

    private fun cleanOldCache() {
        try {
            context.cacheDir?.listFiles()?.forEach { file ->
                if (file.name.startsWith("active_book") ||
                    file.name.startsWith("PDFBox") ||
                    file.name.endsWith(".pdf") ||
                    file.name.endsWith(".tmp")
                ) {
                    file.deleteRecursively()
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun openDocument(uri: Uri): Boolean {
        synchronized(this) {
            closeInternal()
            return try {
                val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: return false
                val inputStream = FileInputStream(descriptor.fileDescriptor)
                val channel = inputStream.channel

                val seekable = object : SeekableInputStream {
                    override fun seek(offset: Long, whence: Int): Long {
                        val newPos = when (whence) {
                            SeekableInputStream.SEEK_SET -> offset
                            SeekableInputStream.SEEK_CUR -> channel.position() + offset
                            SeekableInputStream.SEEK_END -> channel.size() + offset
                            else -> offset
                        }.coerceIn(0L, channel.size())
                        channel.position(newPos)
                        return newPos
                    }

                    override fun position(): Long = channel.position()

                    override fun read(buf: ByteArray): Int {
                        if (channel.position() >= channel.size()) return -1
                        val bb = ByteBuffer.wrap(buf)
                        val n = channel.read(bb)
                        return if (n <= 0) -1 else n
                    }
                }

                val mupdfDoc = Document.openDocument(seekable, "application/pdf")
                val count = mupdfDoc.countPages()
                if (count <= 0) {
                    mupdfDoc.destroy()
                    inputStream.close()
                    descriptor.close()
                    return false
                }

                pfd = descriptor
                fis = inputStream
                doc = mupdfDoc
                pageCount = count
                true
            } catch (t: Throwable) {
                t.printStackTrace()
                closeInternal()
                false
            }
        }
    }

    fun getPageAspectRatio(pageIndex: Int): Float {
        synchronized(this) {
            aspectCache[pageIndex]?.let { return it }
            val d = doc ?: return 0.7f
            if (pageIndex !in 0 until pageCount) return 0.7f
            return try {
                val page = d.loadPage(pageIndex)
                val bounds = page.bounds
                val w = (bounds.x1 - bounds.x0).coerceAtLeast(1f)
                val h = (bounds.y1 - bounds.y0).coerceAtLeast(1f)
                page.destroy()
                val ratio = w / h
                aspectCache[pageIndex] = ratio
                ratio
            } catch (_: Throwable) {
                0.7f
            }
        }
    }
    private fun findSingleImageRef(resObj: PDFObject?, depth: Int = 0): PDFObject? {
        if (resObj == null || depth > 3) return null
        val xobjDict = resObj.get("XObject") ?: return null
        if (!xobjDict.isDictionary) return null

        val count = xobjDict.size()
        var foundImg: PDFObject? = null
        var imgCount = 0

        for (i in 0 until count) {
            val valObj = xobjDict.get(i) ?: continue
            val subtype = valObj.get("Subtype")?.asName()
            if (subtype == "Image") {
                imgCount++
                foundImg = valObj
            } else if (subtype == "Form") {
                val nestedRes = valObj.get("Resources")
                val nestedImg = findSingleImageRef(nestedRes, depth + 1)
                if (nestedImg != null) {
                    imgCount++
                    foundImg = nestedImg
                }
            }
        }
        return if (imgCount == 1) foundImg else null
    }

    private fun extractUntouchedEmbeddedBitmap(
        pdfDoc: PDFDocument,
        pdfPage: PDFPage
    ): Bitmap? {
        var fitzImg: com.artifex.mupdf.fitz.Image? = null
        var rawPix: com.artifex.mupdf.fitz.Pixmap? = null
        return try {
            val pageObj = pdfPage.getObject() ?: return null
            val resObj = pageObj.get("Resources") ?: return null
            val singleImageRef = findSingleImageRef(resObj) ?: return null

            fitzImg = pdfDoc.loadImage(singleImageRef)
            rawPix = fitzImg.toPixmap()

            val w = rawPix.width
            val h = rawPix.height
            val n = rawPix.numberOfComponents
            val hasAlpha = rawPix.alpha
            if (w < 100 || h < 100) return null

            val samples = rawPix.samples
            val stride = rawPix.stride
            val pixels = IntArray(w * h)

            for (y in 0 until h) {
                val rowStart = y * stride
                val dstStart = y * w
                for (x in 0 until w) {
                    val idx = rowStart + x * n
                    val r: Int
                    val g: Int
                    val b: Int
                    if (n >= 3 && (!hasAlpha || n >= 4)) {
                        r = samples[idx].toInt() and 0xFF
                        g = samples[idx + 1].toInt() and 0xFF
                        b = samples[idx + 2].toInt() and 0xFF
                    } else if (n == 1 || (n == 2 && hasAlpha)) {
                        val gray = samples[idx].toInt() and 0xFF
                        r = gray
                        g = gray
                        b = gray
                    } else {
                        return null
                    }
                    pixels[dstStart + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }

            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            bmp
        } catch (_: Throwable) {
            null
        } finally {
            try { rawPix?.destroy() } catch (_: Throwable) {}
            try { fitzImg?.destroy() } catch (_: Throwable) {}
        }
    }

    private fun getOrBuildMasterBitmap(pageIndex: Int, targetPhysWidth: Int): Bitmap? {
        val d = doc ?: return null
        val desiredMasterW = maxOf(targetPhysWidth * 2, 2600).coerceIn(600, 3800)

        val existing = cachedMasterBmp
        if (cachedMasterPage == pageIndex && existing != null && !existing.isRecycled) {
            return existing
        }

        var page: com.artifex.mupdf.fitz.Page? = null
        var dev: AndroidDrawDevice? = null
        return try {
            page = d.loadPage(pageIndex)

            var masterBmp: Bitmap? = null
            if (d is PDFDocument && page is PDFPage) {
                masterBmp = extractUntouchedEmbeddedBitmap(d, page)
            }

            if (masterBmp == null) {
                val bounds = page.bounds
                val pdfW = (bounds.x1 - bounds.x0).coerceAtLeast(1f)
                val pdfH = (bounds.y1 - bounds.y0).coerceAtLeast(1f)
                val aspect = pdfH / pdfW

                var mw = desiredMasterW
                var mh = (mw * aspect).toInt().coerceAtLeast(600)
                if (mh > 5200) {
                    mh = 5200
                    mw = (mh / aspect).toInt().coerceAtLeast(600)
                }

                val bmp = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)

                val scaleX = mw / pdfW
                val scaleY = mh / pdfH
                val ctm = Matrix(scaleX, 0f, 0f, scaleY, -bounds.x0 * scaleX, -bounds.y0 * scaleY)

                dev = AndroidDrawDevice(bmp, 0, 0, 0, 0, mw, mh)
                page.run(dev, ctm, null)
                dev.close()
                dev.destroy()
                dev = null
                masterBmp = bmp
            }

            page.destroy()
            page = null

            val validMaster = masterBmp ?: return null
            if (existing != null && existing !== validMaster && !existing.isRecycled) {
                existing.recycle()
            }
            cachedMasterPage = pageIndex
            cachedMasterBmp = validMaster
            validMaster
        } catch (t: Throwable) {
            t.printStackTrace()
            try { dev?.destroy() } catch (_: Throwable) {}
            try { page?.destroy() } catch (_: Throwable) {}
            null
        }
    }
    fun renderPageBitmap(
        pageIndex: Int,
        targetPhysWidth: Int,
        proseTheme: String
    ): Bitmap? {
        synchronized(this) {
            if (doc == null || pageIndex !in 0 until pageCount) return null

            return try {
                val master = getOrBuildMasterBitmap(pageIndex, targetPhysWidth) ?: return null
                val aspect = master.height.toFloat() / master.width.toFloat().coerceAtLeast(1f)

                var w = targetPhysWidth.coerceIn(64, 3600)
                var h = (w * aspect).toInt().coerceAtLeast(64)
                if (h > 4800) {
                    h = 4800
                    w = (h / aspect).toInt().coerceAtLeast(64)
                }

                val crispBmp = LanczosResampler.resize(master, w, h)

                if (proseTheme == "original") return crispBmp

                applyProseTheme(crispBmp, proseTheme)
            } catch (t: Throwable) {
                t.printStackTrace()
                null
            }
        }
    }

    fun renderPageRegionBitmap(
        pageIndex: Int,
        normalizedRegion: RectF,
        targetWidth: Int,
        targetHeight: Int,
        proseTheme: String
    ): Bitmap? {
        synchronized(this) {
            val d = doc ?: return null
            if (pageIndex !in 0 until pageCount) return null

            var page: com.artifex.mupdf.fitz.Page? = null
            var dev: AndroidDrawDevice? = null
            var renderBmp: Bitmap? = null
            return try {
                val loadedPage = d.loadPage(pageIndex)
                page = loadedPage
                val bounds = loadedPage.bounds
                val pageW = (bounds.x1 - bounds.x0).coerceAtLeast(1f)
                val pageH = (bounds.y1 - bounds.y0).coerceAtLeast(1f)
                val left = normalizedRegion.left.coerceIn(0f, 1f)
                val top = normalizedRegion.top.coerceIn(0f, 1f)
                val right = normalizedRegion.right.coerceIn(left, 1f)
                val bottom = normalizedRegion.bottom.coerceIn(top, 1f)
                if (right <= left || bottom <= top) return null

                val outputScale = minOf(
                    1f,
                    4096f / targetWidth.coerceAtLeast(1),
                    4096f / targetHeight.coerceAtLeast(1),
                    sqrt(4_000_000f / (targetWidth.toFloat().coerceAtLeast(1f) * targetHeight.coerceAtLeast(1)))
                )
                val outputW = (targetWidth * outputScale).toInt().coerceAtLeast(1)
                val outputH = (targetHeight * outputScale).toInt().coerceAtLeast(1)
                val renderScale = minOf(
                    1.5f,
                    4096f / outputW,
                    4096f / outputH,
                    sqrt(6_000_000f / (outputW.toFloat() * outputH))
                ).coerceAtLeast(1f)
                val renderW = ceil(outputW * renderScale).toInt().coerceAtLeast(1)
                val renderH = ceil(outputH * renderScale).toInt().coerceAtLeast(1)

                val cropX0 = bounds.x0 + pageW * left
                val cropY0 = bounds.y0 + pageH * top
                val cropW = pageW * (right - left)
                val cropH = pageH * (bottom - top)
                val scaleX = renderW / cropW
                val scaleY = renderH / cropH

                val rendered = Bitmap.createBitmap(renderW, renderH, Bitmap.Config.ARGB_8888)
                renderBmp = rendered
                rendered.eraseColor(Color.WHITE)
                val device = AndroidDrawDevice(rendered, 0, 0, 0, 0, renderW, renderH)
                dev = device
                loadedPage.run(
                    device,
                    Matrix(scaleX, 0f, 0f, scaleY, -cropX0 * scaleX, -cropY0 * scaleY),
                    null
                )
                device.close()
                device.destroy()
                dev = null

                val result = LanczosResampler.resize(rendered, outputW, outputH)
                rendered.recycle()
                renderBmp = null
                if (proseTheme == "original") result else applyProseTheme(result, proseTheme)
            } catch (t: Throwable) {
                t.printStackTrace()
                null
            } finally {
                try { dev?.destroy() } catch (_: Throwable) {}
                try { renderBmp?.recycle() } catch (_: Throwable) {}
                try { page?.destroy() } catch (_: Throwable) {}
            }
        }
    }

    private fun applyProseTheme(bmp: Bitmap, theme: String): Bitmap {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)

        val inkR: Float
        val inkG: Float
        val inkB: Float
        val papR: Float
        val papG: Float
        val papB: Float

        if (theme == "sepia") {
            inkR = 59f; inkG = 38f; inkB = 24f
            papR = 240f; papG = 225f; papB = 212f
        } else {
            inkR = 220f; inkG = 220f; inkB = 220f
            papR = 18f; papG = 18f; papB = 18f
        }

        for (i in pixels.indices) {
            val px = pixels[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            val lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            val outR = (inkR + (papR - inkR) * lum + 0.5f).toInt().coerceIn(0, 255)
            val outG = (inkG + (papG - inkG) * lum + 0.5f).toInt().coerceIn(0, 255)
            val outB = (inkB + (papB - inkB) * lum + 0.5f).toInt().coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
        }

        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        return bmp
    }

    fun getNormalizedWords(pageIndex: Int): List<WordBox> {
        synchronized(this) {
            wordCache[pageIndex]?.let { return it }
            val d = doc ?: return emptyList()
            if (pageIndex !in 0 until pageCount) return emptyList()

            val result = mutableListOf<WordBox>()
            var page: com.artifex.mupdf.fitz.Page? = null
            var stext: com.artifex.mupdf.fitz.StructuredText? = null
            try {
                page = d.loadPage(pageIndex)
                val bounds = page.bounds
                val pageW = (bounds.x1 - bounds.x0).coerceAtLeast(1f)
                val pageH = (bounds.y1 - bounds.y0).coerceAtLeast(1f)

                stext = page.toStructuredText()
                for (block in stext.blocks) {
                    for (line in block.lines) {
                        val wordBuf = StringBuilder()
                        var wordRect: RectF? = null
                        for (ch in line.chars) {
                            val c = ch.c.toChar()
                            if (c.isWhitespace()) {
                                if (wordBuf.isNotEmpty() && wordRect != null) {
                                    result.add(WordBox(wordRect!!, wordBuf.toString()))
                                    wordBuf.clear()
                                    wordRect = null
                                }
                            } else {
                                val r = RectF(
                                    (ch.quad.ll_x - bounds.x0) / pageW,
                                    (ch.quad.ul_y - bounds.y0) / pageH,
                                    (ch.quad.lr_x - bounds.x0) / pageW,
                                    (ch.quad.ll_y - bounds.y0) / pageH
                                )
                                wordRect = if (wordRect == null) r else RectF(
                                    minOf(wordRect!!.left, r.left),
                                    minOf(wordRect!!.top, r.top),
                                    maxOf(wordRect!!.right, r.right),
                                    maxOf(wordRect!!.bottom, r.bottom)
                                )
                                wordBuf.append(c)
                            }
                        }
                        if (wordBuf.isNotEmpty() && wordRect != null) {
                            result.add(WordBox(wordRect!!, wordBuf.toString()))
                        }
                    }
                }
            } catch (t: Throwable) {
                t.printStackTrace()
            } finally {
                try { stext?.destroy() } catch (_: Throwable) {}
                try { page?.destroy() } catch (_: Throwable) {}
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
        aspectCache.clear()
        val master = cachedMasterBmp
        cachedMasterBmp = null
        cachedMasterPage = -1
        if (master != null && !master.isRecycled) {
            master.recycle()
        }
        try { doc?.destroy() } catch (_: Throwable) {}
        try { fis?.close() } catch (_: Throwable) {}
        try { pfd?.close() } catch (_: Throwable) {}
        doc = null
        fis = null
        pfd = null
        pageCount = 0
        cleanOldCache()
    }
}
