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

    /**
     * Renders only the requested visible region of a PDF page.
     *
     * Embedded manga scans are extracted at their original resolution
     * and resized using Lanczos-3.
     *
     * Vector and prose pages are rendered directly by MuPDF at a
     * higher resolution, then downsampled using Lanczos-3.
     */
    fun renderPageRegionBitmap(
        pageIndex: Int,
        normalizedRegion: RectF,
        targetPhysWidth: Int,
        targetPhysHeight: Int,
        proseTheme: String
    ): Bitmap? {
        synchronized(this) {
            val d = doc ?: return null

            if (pageIndex !in 0 until pageCount) {
                return null
            }

            val region = RectF(
                normalizedRegion.left.coerceIn(0f, 1f),
                normalizedRegion.top.coerceIn(0f, 1f),
                normalizedRegion.right.coerceIn(0f, 1f),
                normalizedRegion.bottom.coerceIn(0f, 1f)
            )

            if (region.width() <= 0f || region.height() <= 0f) {
                return null
            }

            val requestedW = targetPhysWidth.coerceIn(1, 4096)
            val requestedH = targetPhysHeight.coerceIn(1, 4096)

            // Bound output bitmap memory without reducing normal
            // phone-screen resolutions.
            val maxOutputPixels = 6_000_000.0

            val outputScale = kotlin.math.sqrt(
                maxOutputPixels /
                    (requestedW.toDouble() * requestedH.toDouble())
            ).coerceAtMost(1.0)

            val targetW = (requestedW * outputScale)
                .toInt()
                .coerceAtLeast(1)

            val targetH = (requestedH * outputScale)
                .toInt()
                .coerceAtLeast(1)

            var page: com.artifex.mupdf.fitz.Page? = null
            var embeddedBitmap: Bitmap? = null
            var highResBitmap: Bitmap? = null
            var drawDevice: AndroidDrawDevice? = null

            try {
                val loadedPage = d.loadPage(pageIndex)
                page = loadedPage

                // First preference: original embedded manga scan.
                if (d is PDFDocument && loadedPage is PDFPage) {
                    embeddedBitmap = extractUntouchedEmbeddedBitmap(
                        d,
                        loadedPage
                    )
                }

                val tileBitmap: Bitmap

                if (embeddedBitmap != null) {

                    // ------------------------------------------------
                    // ORIGINAL EMBEDDED IMAGE PATH
                    // ------------------------------------------------

                    val source = embeddedBitmap

                    val srcLeft = (region.left * source.width)
                        .toInt()
                        .coerceIn(0, source.width - 1)

                    val srcTop = (region.top * source.height)
                        .toInt()
                        .coerceIn(0, source.height - 1)

                    val srcRight = (region.right * source.width)
                        .toInt()
                        .coerceIn(srcLeft + 1, source.width)

                    val srcBottom = (region.bottom * source.height)
                        .toInt()
                        .coerceIn(srcTop + 1, source.height)

                    val cropBitmap = Bitmap.createBitmap(
                        source,
                        srcLeft,
                        srcTop,
                        srcRight - srcLeft,
                        srcBottom - srcTop
                    )

                    tileBitmap = try {
                        LanczosResampler.resize(
                            cropBitmap,
                            targetW,
                            targetH
                        )
                    } finally {
                        if (
                            cropBitmap !== source &&
                            !cropBitmap.isRecycled
                        ) {
                            cropBitmap.recycle()
                        }
                    }

                } else {

                    // ------------------------------------------------
                    // DIRECT MUPDF VECTOR RENDERING PATH
                    // ------------------------------------------------

                    val bounds = loadedPage.bounds

                    val pageW = (bounds.x1 - bounds.x0)
                        .coerceAtLeast(1f)

                    val pageH = (bounds.y1 - bounds.y0)
                        .coerceAtLeast(1f)

                    val cropPdfLeft =
                        bounds.x0 + pageW * region.left

                    val cropPdfTop =
                        bounds.y0 + pageH * region.top

                    val cropPdfWidth =
                        (pageW * region.width()).coerceAtLeast(1f)

                    val cropPdfHeight =
                        (pageH * region.height()).coerceAtLeast(1f)

                    // Supersample the visible region, but keep
                    // temporary bitmap memory bounded.
                    val maxRenderPixels = 6_000_000.0

                    val supersample = kotlin.math.sqrt(
                        maxRenderPixels /
                            (targetW.toDouble() * targetH.toDouble())
                    ).coerceIn(1.0, 1.5)

                    val renderW = (targetW * supersample)
                        .toInt()
                        .coerceAtLeast(targetW)

                    val renderH = (targetH * supersample)
                        .toInt()
                        .coerceAtLeast(targetH)

                    val highBitmap = Bitmap.createBitmap(
                        renderW,
                        renderH,
                        Bitmap.Config.ARGB_8888
                    )

                    highResBitmap = highBitmap

                    highBitmap.eraseColor(Color.WHITE)

                    val scaleX = renderW / cropPdfWidth
                    val scaleY = renderH / cropPdfHeight

                    val ctm = Matrix(
                        scaleX,
                        0f,
                        0f,
                        scaleY,
                        -cropPdfLeft * scaleX,
                        -cropPdfTop * scaleY
                    )

                    val device = AndroidDrawDevice(
                        highBitmap,
                        0,
                        0,
                        0,
                        0,
                        renderW,
                        renderH
                    )

                    drawDevice = device

                    loadedPage.run(
                        device,
                        ctm,
                        null
                    )

                    device.close()
                    device.destroy()

                    drawDevice = null

                    tileBitmap = try {
                        LanczosResampler.resize(
                            highBitmap,
                            targetW,
                            targetH
                        )
                    } finally {
                        highBitmap.recycle()
                        highResBitmap = null
                    }
                }

                // Apply prose themes only after high-quality
                // region rendering has completed.
                return if (proseTheme == "original") {
                    tileBitmap
                } else {
                    applyProseTheme(tileBitmap, proseTheme)
                }

            } catch (t: Throwable) {
                t.printStackTrace()
                return null

            } finally {
                try {
                    drawDevice?.close()
                } catch (_: Throwable) {
                }

                try {
                    drawDevice?.destroy()
                } catch (_: Throwable) {
                }

                try {
                    page?.destroy()
                } catch (_: Throwable) {
                }

                try {
                    embeddedBitmap?.recycle()
                } catch (_: Throwable) {
                }

                try {
                    highResBitmap?.recycle()
                } catch (_: Throwable) {
                }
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
