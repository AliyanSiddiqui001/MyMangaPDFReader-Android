package com.aliyan.mangapdfreader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.ParcelFileDescriptor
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

    private companion object {
        const val MAX_MASTER_PIXELS = 6_000_000f
        private const val MAX_EMBEDDED_IMAGE_PIXELS = 19_000_000L
        private const val MAX_EMBEDDED_RASTER_BYTES = 64L * 1024 * 1024
        private const val MAX_EMBEDDED_JPEG_BYTES = 32 * 1024 * 1024
        private const val EMBEDDED_SOURCE_CHECK_MAX_DIMENSION = 192
    }

    private class EmbeddedJpegSource(
        val pageIndex: Int,
        val encodedBytes: ByteArray,
        val decoder: BitmapRegionDecoder
    ) {
        val width: Int = decoder.width
        val height: Int = decoder.height
        var validated: Boolean = false

        fun close() {
            try { decoder.recycle() } catch (_: Throwable) {}
            encodedBytes.fill(0)
        }
    }

    private class EmbeddedFlateSource(
        val pageIndex: Int,
        val width: Int,
        val height: Int,
        val components: Int,
        val samples: ByteArray,
        val alphaSamples: ByteArray? = null
    ) {
        var validated: Boolean = false

        fun close() {
            samples.fill(0)
            alphaSamples?.fill(0)
        }
    }

    private var pfd: ParcelFileDescriptor? = null
    private var fis: FileInputStream? = null
    private var doc: Document? = null
    private val wordCache = mutableMapOf<Int, List<WordBox>>()
    private val aspectCache = mutableMapOf<Int, Float>()

    private var cachedMasterPage = -1
    private var cachedMasterRequestWidth = 0
    private var cachedMasterBmp: Bitmap? = null
    private var cachedMasterIsEmbeddedImage = false
    private var embeddedJpegSource: EmbeddedJpegSource? = null
    private var embeddedFlateSource: EmbeddedFlateSource? = null
    private val rejectedEmbeddedSourcePages = mutableSetOf<Int>()

    @Volatile
    var pageCount: Int = 0
        private set

    fun openDocument(uri: Uri): Boolean {
        synchronized(this) {
            closeInternal()
            var descriptor: ParcelFileDescriptor? = null
            var inputStream: FileInputStream? = null
            var openedDoc: Document? = null
            return try {
                val openedDescriptor = context.contentResolver.openFileDescriptor(uri, "r")
                    ?: return false
                descriptor = openedDescriptor
                val openedStream = FileInputStream(openedDescriptor.fileDescriptor)
                inputStream = openedStream
                val channel = openedStream.channel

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
                openedDoc = mupdfDoc
                val count = mupdfDoc.countPages()
                if (count <= 0) {
                    return false
                }

                pfd = descriptor
                fis = inputStream
                doc = mupdfDoc
                descriptor = null
                inputStream = null
                openedDoc = null
                pageCount = count
                true
            } catch (t: Throwable) {
                t.printStackTrace()
                ReaderDiagnostics.exception("Open PDF", t)
                false
            } finally {
                try { openedDoc?.destroy() } catch (_: Throwable) {}
                try { inputStream?.close() } catch (_: Throwable) {}
                try { descriptor?.close() } catch (_: Throwable) {}
            }
        }
    }

    fun getPageAspectRatio(pageIndex: Int): Float {
        synchronized(this) {
            aspectCache[pageIndex]?.let { return it }
            val d = doc ?: return 0.7f
            if (pageIndex !in 0 until pageCount) return 0.7f
            var page: com.artifex.mupdf.fitz.Page? = null
            return try {
                val loadedPage = d.loadPage(pageIndex)
                page = loadedPage
                val bounds = loadedPage.bounds
                val w = (bounds.x1 - bounds.x0).coerceAtLeast(1f)
                val h = (bounds.y1 - bounds.y0).coerceAtLeast(1f)
                val ratio = w / h
                aspectCache[pageIndex] = ratio
                ratio
            } catch (_: Throwable) {
                0.7f
            } finally {
                try { page?.destroy() } catch (_: Throwable) {}
            }
        }
    }

    private fun findSingleImageRef(resources: PDFObject?, depth: Int = 0): PDFObject? {
        if (resources == null || depth > 3) return null
        val xObjects = resources.get("XObject") ?: return null
        if (!xObjects.isDictionary) {
            xObjects.destroy()
            return null
        }

        var image: PDFObject? = null
        var imageCount = 0
        try {
            for (key in xObjects) {
                var resource: PDFObject? = null
                var subtype: PDFObject? = null
                var nestedResources: PDFObject? = null
                var imageFromResource: PDFObject? = null
                try {
                    resource = xObjects.get(key.asName())
                    subtype = resource?.get("Subtype")
                    when (subtype?.asName()) {
                        "Image" -> imageFromResource = resource.also { resource = null }
                        "Form" -> {
                            nestedResources = resource?.get("Resources")
                            imageFromResource = findSingleImageRef(nestedResources, depth + 1)
                        }
                    }
                } finally {
                    try { subtype?.destroy() } catch (_: Throwable) {}
                    try { nestedResources?.destroy() } catch (_: Throwable) {}
                    try { resource?.destroy() } catch (_: Throwable) {}
                    try { key.destroy() } catch (_: Throwable) {}
                }

                if (imageFromResource != null) {
                    imageCount++
                    if (image != null) {
                        try { image.destroy() } catch (_: Throwable) {}
                        image = null
                        try { imageFromResource.destroy() } catch (_: Throwable) {}
                        ReaderDiagnostics.record(
                            "Embedded-image search found multiple image objects depth=$depth"
                        )
                        return null
                    }
                    image = imageFromResource
                }
            }
            if (imageCount == 0) {
                ReaderDiagnostics.record(
                    "Embedded-image search found no image objects depth=$depth"
                )
            }
            return image.also { image = null }
        } finally {
            try { image?.destroy() } catch (_: Throwable) {}
            try { xObjects.destroy() } catch (_: Throwable) {}
        }
    }

    private fun findPageImageRef(pageIndex: Int): PDFObject? {
        val pdfDoc = doc as? PDFDocument ?: return null
        var page: PDFPage? = null
        return try {
            val loadedPage = pdfDoc.loadPage(pageIndex) as? PDFPage ?: return null
            page = loadedPage
            val pageObject = loadedPage.getObject() ?: return null
            val resources = try {
                pageObject.getInheritable("Resources")
            } finally {
                pageObject.destroy()
            }
            if (resources == null) return null
            try {
                findSingleImageRef(resources)
            } finally {
                resources.destroy()
            }
        } catch (t: Throwable) {
            ReaderDiagnostics.exception("Find embedded page image page=$pageIndex", t)
            null
        } finally {
            try { page?.destroy() } catch (_: Throwable) {}
        }
    }

    private fun hasPdfEntry(imageRef: PDFObject, name: String): Boolean {
        val value = imageRef.get(name) ?: return false
        return try {
            !value.isNull()
        } finally {
            try { value.destroy() } catch (_: Throwable) {}
        }
    }

    private fun getPdfFilterNames(imageRef: PDFObject): List<String>? {
        val rawFilter = imageRef.get("Filter") ?: return null
        val filter = try {
            rawFilter.resolve()
        } finally {
            try { rawFilter.destroy() } catch (_: Throwable) {}
        } ?: return null
        return try {
            when {
                filter.isName -> listOf(filter.asName())
                filter.isArray -> {
                    val names = mutableListOf<String>()
                    for (index in 0 until filter.size()) {
                        val name = filter.get(index)
                        val filterName = try {
                            if (name.isName) name.asName() else null
                        } finally {
                            name.destroy()
                        }
                        if (filterName == null) return null
                        names.add(filterName)
                    }
                    names
                }
                else -> null
            }
        } finally {
            try { filter.destroy() } catch (_: Throwable) {}
        }
    }

    private fun getPdfName(imageRef: PDFObject, key: String): String? {
        val rawValue = imageRef.get(key) ?: return null
        val value = try {
            rawValue.resolve()
        } finally {
            try { rawValue.destroy() } catch (_: Throwable) {}
        } ?: return null
        return try {
            if (value.isName) value.asName() else null
        } finally {
            try { value.destroy() } catch (_: Throwable) {}
        }
    }

    private fun getPdfInteger(imageRef: PDFObject, key: String): Int? {
        val value = imageRef.get(key) ?: return null
        return try {
            if (value.isInteger) value.asInteger() else null
        } finally {
            try { value.destroy() } catch (_: Throwable) {}
        }
    }

    private fun hasUnsupportedImageDecode(imageRef: PDFObject): Boolean =
        hasPdfEntry(imageRef, "SMask") ||
            hasPdfEntry(imageRef, "Mask") ||
            hasPdfEntry(imageRef, "Decode") ||
            imageRef.get("ImageMask")?.let { value ->
                try { value.asBoolean() } finally { value.destroy() }
            } == true

    private fun openEmbeddedJpegSource(pageIndex: Int): EmbeddedJpegSource? {
        embeddedJpegSource?.takeIf { it.pageIndex == pageIndex }?.let { return it }
        embeddedJpegSource?.close()
        embeddedJpegSource = null
        if (embeddedFlateSource?.pageIndex != pageIndex) {
            embeddedFlateSource?.close()
            embeddedFlateSource = null
        }

        val pdfDoc = doc as? PDFDocument ?: return null
        val imageRef = findPageImageRef(pageIndex) ?: return null
        var encodedBytes: ByteArray? = null
        var decoder: BitmapRegionDecoder? = null
        return try {
            if (!imageRef.isStream || hasUnsupportedImageDecode(imageRef) ||
                hasPdfEntry(imageRef, "DecodeParms")
            ) {
                ReaderDiagnostics.record(
                    "Embedded JPEG tile source unsupported page=$pageIndex reason=mask-or-decode"
                )
                return null
            }

            val colorSpace = imageRef.get("ColorSpace")
            val colorSpaceName = try {
                colorSpace?.asName()
            } finally {
                try { colorSpace?.destroy() } catch (_: Throwable) {}
            }
            if (colorSpaceName != "DeviceRGB" && colorSpaceName != "DeviceGray") {
                ReaderDiagnostics.record(
                    "Embedded JPEG tile source unsupported page=$pageIndex colorSpace=$colorSpaceName"
                )
                return null
            }

            val filterNames = getPdfFilterNames(imageRef)
            if (filterNames != listOf("DCTDecode") && filterNames != listOf("DCT")) {
                ReaderDiagnostics.record(
                    "Embedded JPEG tile source unsupported page=$pageIndex filter=$filterNames"
                )
                return null
            }

            val streamLengthObject = imageRef.get("Length")
            val declaredStreamLength = try {
                streamLengthObject?.asInteger()?.toLong()
            } finally {
                try { streamLengthObject?.destroy() } catch (_: Throwable) {}
            }
            if (declaredStreamLength != null &&
                declaredStreamLength > MAX_EMBEDDED_JPEG_BYTES
            ) {
                ReaderDiagnostics.record(
                    "Embedded JPEG tile source rejected page=$pageIndex " +
                        "declaredBytes=$declaredStreamLength"
                )
                return null
            }

            encodedBytes = imageRef.readRawStream()
            if (encodedBytes.isEmpty() || encodedBytes.size > MAX_EMBEDDED_JPEG_BYTES) {
                ReaderDiagnostics.record(
                    "Embedded JPEG tile source rejected page=$pageIndex " +
                        "encodedBytes=${encodedBytes.size}"
                )
                return null
            }

            val regionDecoder = BitmapRegionDecoder.newInstance(
                encodedBytes, 0, encodedBytes.size, false
            )
            decoder = regionDecoder
            if (regionDecoder.width <= 0 || regionDecoder.height <= 0 ||
                regionDecoder.width.toLong() * regionDecoder.height > 500_000_000L
            ) {
                ReaderDiagnostics.record(
                    "Embedded JPEG tile source rejected dimensions page=$pageIndex " +
                        "image=${regionDecoder.width}x${regionDecoder.height}"
                )
                return null
            }

            val sourceBytes = encodedBytes ?: return null
            val sourceDecoder = decoder ?: return null
            val source = EmbeddedJpegSource(pageIndex, sourceBytes, sourceDecoder)
            encodedBytes = null
            decoder = null
            embeddedJpegSource = source
            ReaderDiagnostics.record(
                "Embedded JPEG tile source ready page=$pageIndex size=${source.width}x${source.height} " +
                    "encodedBytes=${source.encodedBytes.size}"
            )
            source
        } catch (t: Throwable) {
            ReaderDiagnostics.exception("Open embedded JPEG tile source page=$pageIndex", t)
            null
        } finally {
            try { decoder?.recycle() } catch (_: Throwable) {}
            encodedBytes?.fill(0)
            try { imageRef.destroy() } catch (_: Throwable) {}
        }
    }

    private fun openEmbeddedFlateSource(pageIndex: Int): EmbeddedFlateSource? {
        embeddedFlateSource?.takeIf { it.pageIndex == pageIndex }?.let { return it }
        embeddedFlateSource?.close()
        embeddedFlateSource = null
        if (embeddedJpegSource?.pageIndex != pageIndex) {
            embeddedJpegSource?.close()
            embeddedJpegSource = null
        }

        val imageRef = findPageImageRef(pageIndex) ?: return null
        var samples: ByteArray? = null
        var alphaSamples: ByteArray? = null
        return try {
            val filterNames = getPdfFilterNames(imageRef)
            val flateFilters = listOf("FlateDecode")
            val shortFlateFilters = listOf("Fl")
            val ascii85FlateFilters = listOf("ASCII85Decode", "FlateDecode")
            val shortAscii85FlateFilters = listOf("A85", "Fl")
            if (!imageRef.isStream ||
                hasPdfEntry(imageRef, "Mask") ||
                hasPdfEntry(imageRef, "Decode") ||
                imageRef.get("ImageMask")?.let { value ->
                    try { value.asBoolean() } finally { value.destroy() }
                } == true ||
                filterNames != flateFilters &&
                filterNames != shortFlateFilters &&
                filterNames != ascii85FlateFilters &&
                filterNames != shortAscii85FlateFilters
            ) return null

            val colorSpaceName = getPdfName(imageRef, "ColorSpace")
            val components = when (colorSpaceName) {
                "DeviceGray" -> 1
                "DeviceRGB" -> 3
                else -> {
                    ReaderDiagnostics.record(
                        "Embedded Flate tile source unsupported page=$pageIndex " +
                            "colorSpace=$colorSpaceName"
                    )
                    return null
                }
            }
            val width = getPdfInteger(imageRef, "Width") ?: return null
            val height = getPdfInteger(imageRef, "Height") ?: return null
            val bitsPerComponent = getPdfInteger(imageRef, "BitsPerComponent") ?: return null
            if (bitsPerComponent != 8 || width <= 0 || height <= 0) {
                ReaderDiagnostics.record(
                    "Embedded Flate tile source unsupported page=$pageIndex " +
                        "image=${width}x$height bits=$bitsPerComponent"
                )
                return null
            }

            val expectedBytes = width.toLong() * height * components
            if (expectedBytes > MAX_EMBEDDED_RASTER_BYTES) {
                ReaderDiagnostics.record(
                    "Embedded Flate tile source rejected page=$pageIndex " +
                        "decodedBytes=$expectedBytes maxBytes=$MAX_EMBEDDED_RASTER_BYTES"
                )
                return null
            }

            val decodedSamples = imageRef.readStream()
            samples = decodedSamples
            if (decodedSamples.size.toLong() != expectedBytes) {
                ReaderDiagnostics.record(
                    "Embedded Flate tile source rejected page=$pageIndex " +
                        "decodedBytes=${decodedSamples.size} expectedBytes=$expectedBytes"
                )
                return null
            }

            val alphaRef = imageRef.get("SMask")
            if (alphaRef != null && !alphaRef.isNull()) {
                var resolvedAlpha: PDFObject? = null
                try {
                    val alphaImage = alphaRef.resolve() ?: return null
                    resolvedAlpha = alphaImage
                    val alphaFilters = getPdfFilterNames(alphaImage)
                    val alphaColorSpace = getPdfName(alphaImage, "ColorSpace")
                    val alphaWidth = getPdfInteger(alphaImage, "Width")
                    val alphaHeight = getPdfInteger(alphaImage, "Height")
                    val alphaBits = getPdfInteger(alphaImage, "BitsPerComponent")
                    val allowedAlphaFilters =
                        alphaFilters == flateFilters || alphaFilters == shortFlateFilters ||
                            alphaFilters == ascii85FlateFilters ||
                            alphaFilters == shortAscii85FlateFilters
                    if (!alphaImage.isStream || !allowedAlphaFilters ||
                        alphaColorSpace != "DeviceGray" || alphaWidth != width ||
                        alphaHeight != height || alphaBits != 8 ||
                        hasPdfEntry(alphaImage, "Mask") ||
                        hasPdfEntry(alphaImage, "Decode")
                    ) {
                        ReaderDiagnostics.record(
                            "Embedded Flate alpha tile source unsupported page=$pageIndex"
                        )
                        return null
                    }
                    val decodedAlpha = alphaImage.readStream()
                    if (decodedAlpha.size.toLong() != width.toLong() * height ||
                        expectedBytes + decodedAlpha.size > MAX_EMBEDDED_RASTER_BYTES
                    ) {
                        decodedAlpha.fill(0)
                        ReaderDiagnostics.record(
                            "Embedded Flate alpha tile source rejected page=$pageIndex " +
                                "decodedBytes=${decodedAlpha.size}"
                        )
                        return null
                    }
                    alphaSamples = decodedAlpha
                } finally {
                    try { resolvedAlpha?.destroy() } catch (_: Throwable) {}
                    try { alphaRef.destroy() } catch (_: Throwable) {}
                }
            } else {
                try { alphaRef?.destroy() } catch (_: Throwable) {}
            }

            val source = EmbeddedFlateSource(
                pageIndex, width, height, components, decodedSamples, alphaSamples
            )
            samples = null
            alphaSamples = null
            embeddedFlateSource = source
            ReaderDiagnostics.record(
                "Embedded Flate tile source ready page=$pageIndex size=${width}x$height " +
                    "components=$components alpha=${source.alphaSamples != null} " +
                    "decodedBytes=${source.samples.size}"
            )
            source
        } catch (t: Throwable) {
            ReaderDiagnostics.exception("Open embedded Flate tile source page=$pageIndex", t)
            null
        } finally {
            samples?.fill(0)
            alphaSamples?.fill(0)
            try { imageRef.destroy() } catch (_: Throwable) {}
        }
    }

    private fun extractSinglePageImage(
        pageIndex: Int,
        expectedAspect: Float,
        allowBlankImage: Boolean = false
    ): Bitmap? {
        val pdfDoc = doc as? PDFDocument ?: return null
        var page: PDFPage? = null
        var image: com.artifex.mupdf.fitz.Image? = null
        var pixmap: com.artifex.mupdf.fitz.Pixmap? = null
        var output: Bitmap? = null
        return try {
            val loadedPage = pdfDoc.loadPage(pageIndex) as? PDFPage ?: return null
            page = loadedPage
            val imageRef = findPageImageRef(pageIndex)
            if (imageRef == null) {
                ReaderDiagnostics.record(
                    "Embedded-image fallback found no unique image page=$pageIndex"
                )
                return null
            }
            val loadedImage = try {
                pdfDoc.loadImage(imageRef)
            } finally {
                imageRef.destroy()
            }
            image = loadedImage
            val sourceWidth = loadedImage.width
            val sourceHeight = loadedImage.height
            if (sourceWidth < 100 || sourceHeight < 100 ||
                sourceWidth.toLong() * sourceHeight > MAX_EMBEDDED_IMAGE_PIXELS
            ) {
                ReaderDiagnostics.record(
                    "Embedded-image fallback rejected dimensions page=$pageIndex " +
                        "image=${sourceWidth}x$sourceHeight reason=pixel-limit"
                )
                return null
            }
            val loadedPixmap = loadedImage.toPixmap()
            pixmap = loadedPixmap

            val width = loadedPixmap.width
            val height = loadedPixmap.height
            val components = loadedPixmap.numberOfComponents
            val hasAlpha = loadedPixmap.alpha
            if (width != sourceWidth || height != sourceHeight) {
                ReaderDiagnostics.record(
                    "Embedded-image fallback rejected inconsistent dimensions page=$pageIndex " +
                        "image=${width}x$height expected=${sourceWidth}x$sourceHeight " +
                        "alpha=$hasAlpha components=$components"
                )
                return null
            }

            val imageAspect = width.toFloat() / height
            if (kotlin.math.abs(imageAspect - expectedAspect) > expectedAspect * 0.002f) {
                ReaderDiagnostics.record(
                    "Embedded-image fallback aspect differs page=$pageIndex " +
                        "imageAspect=$imageAspect pageAspect=$expectedAspect"
                )
            }

            val samples = loadedPixmap.samples
            val stride = loadedPixmap.stride
            if (components !in 1..4 || hasAlpha && components != 2 && components != 4 ||
                !hasAlpha && components != 1 && components != 3 ||
                stride < width * components ||
                samples.size.toLong() < stride.toLong() * height
            ) {
                ReaderDiagnostics.record(
                    "Embedded-image fallback unsupported pixmap page=$pageIndex " +
                        "components=$components alpha=$hasAlpha stride=$stride"
                )
                return null
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            output = bitmap
            val pixels = IntArray(width)
            for (y in 0 until height) {
                val srcRow = y * stride
                for (x in 0 until width) {
                    val offset = srcRow + x * components
                    val red: Int
                    val green: Int
                    val blue: Int
                    if (components == 1) {
                        red = samples[offset].toInt() and 0xFF
                        green = red
                        blue = red
                    } else if (components == 2 && hasAlpha) {
                        red = samples[offset].toInt() and 0xFF
                        green = red
                        blue = red
                    } else {
                        red = samples[offset].toInt() and 0xFF
                        green = samples[offset + 1].toInt() and 0xFF
                        blue = samples[offset + 2].toInt() and 0xFF
                    }
                    val alpha = when {
                        !hasAlpha -> 255
                        components == 2 -> samples[offset + 1].toInt() and 0xFF
                        else -> samples[offset + components - 1].toInt() and 0xFF
                    }
                    val outRed = (red * alpha + 255 * (255 - alpha) + 127) / 255
                    val outGreen = (green * alpha + 255 * (255 - alpha) + 127) / 255
                    val outBlue = (blue * alpha + 255 * (255 - alpha) + 127) / 255
                    pixels[x] =
                        (0xFF shl 24) or (outRed shl 16) or (outGreen shl 8) or outBlue
                }
                bitmap.setPixels(pixels, 0, width, 0, y, width, 1)
            }

            if (!allowBlankImage && !hasVisibleContent(bitmap)) {
                bitmap.recycle()
                output = null
                return null
            }
            ReaderDiagnostics.record(
                "Embedded-image fallback recovered page=$pageIndex " +
                    ReaderDiagnostics.bitmapSummary(bitmap)
            )
            output = null
            bitmap
        } catch (t: Throwable) {
            ReaderDiagnostics.exception("Embedded-image fallback page=$pageIndex", t)
            try { output?.recycle() } catch (_: Throwable) {}
            null
        } finally {
            try { pixmap?.destroy() } catch (_: Throwable) {}
            try { image?.destroy() } catch (_: Throwable) {}
            try { page?.destroy() } catch (_: Throwable) {}
        }
    }

    private fun getOrBuildMasterBitmap(
        pageIndex: Int,
        targetPhysWidth: Int,
        preferEmbeddedImage: Boolean,
        allowPdfRenderFallback: Boolean = true
    ): Bitmap? {
        val d = doc ?: return null
        val desiredMasterW = (targetPhysWidth * 1.5f).toInt().coerceIn(600, 3800)

        val existing = cachedMasterBmp
        if (cachedMasterPage == pageIndex && existing != null && !existing.isRecycled &&
            (if (preferEmbeddedImage) cachedMasterIsEmbeddedImage
            else !cachedMasterIsEmbeddedImage && cachedMasterRequestWidth >= desiredMasterW)
        ) {
            ReaderDiagnostics.record(
                "Master cache hit page=$pageIndex size=${existing.width}x${existing.height} " +
                    "requestedWidth=$desiredMasterW"
            )
            return existing
        }

        if (preferEmbeddedImage && pageIndex !in rejectedEmbeddedSourcePages) {
            val embedded = extractSinglePageImage(
                pageIndex,
                getPageAspectRatio(pageIndex).coerceAtLeast(0.0001f),
                allowBlankImage = true
            )
            if (embedded != null && isEmbeddedSourceFullPage(pageIndex, embedded)) {
                rejectedEmbeddedSourcePages.remove(pageIndex)
                if (existing != null && existing !== embedded && !existing.isRecycled) {
                    existing.recycle()
                }
                cachedMasterPage = pageIndex
                cachedMasterRequestWidth = embedded.width
                cachedMasterBmp = embedded
                cachedMasterIsEmbeddedImage = true
                ReaderDiagnostics.record(
                    "Embedded source selected page=$pageIndex bitmap=" +
                        ReaderDiagnostics.bitmapSummary(embedded)
                )
                return embedded
            }
            if (embedded != null && !embedded.isRecycled) embedded.recycle()
            rejectedEmbeddedSourcePages.add(pageIndex)
            ReaderDiagnostics.record(
                "Embedded source rejected page=$pageIndex; PDF page render required"
            )
        }
        if (preferEmbeddedImage && !allowPdfRenderFallback) return null

        val startedAt = System.nanoTime()
        var page: com.artifex.mupdf.fitz.Page? = null
        var dev: AndroidDrawDevice? = null
        var renderBmp: Bitmap? = null
        return try {
            val loadedPage = d.loadPage(pageIndex)
            page = loadedPage

            val bounds = loadedPage.bounds
            val pdfW = (bounds.x1 - bounds.x0).coerceAtLeast(1f)
            val pdfH = (bounds.y1 - bounds.y0).coerceAtLeast(1f)
            val scale = minOf(
                desiredMasterW / pdfW,
                5200f / pdfH,
                sqrt(MAX_MASTER_PIXELS / (pdfW * pdfH))
            )
            val mw = ceil(pdfW * scale).toInt().coerceAtLeast(1)
            val mh = ceil(pdfH * scale).toInt().coerceAtLeast(1)

            val bmp = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888)
            renderBmp = bmp
            bmp.eraseColor(Color.WHITE)

            val ctm = Matrix(scale, 0f, 0f, scale, -bounds.x0 * scale, -bounds.y0 * scale)

            val device = AndroidDrawDevice(bmp, 0, 0, 0, 0, mw, mh)
            dev = device
            loadedPage.run(device, ctm, null)
            device.close()
            device.destroy()
            dev = null

            loadedPage.destroy()
            page = null

            val validMaster = bmp
            renderBmp = null
            if (existing != null && existing !== validMaster && !existing.isRecycled) {
                existing.recycle()
            }
            cachedMasterPage = pageIndex
            cachedMasterRequestWidth = desiredMasterW
            cachedMasterBmp = validMaster
            cachedMasterIsEmbeddedImage = false
            ReaderDiagnostics.record(
                "Master render complete page=$pageIndex bitmap=" +
                    "${ReaderDiagnostics.bitmapSummary(validMaster)} " +
                    "elapsedMs=${elapsedMs(startedAt)}"
            )
            validMaster
        } catch (t: Throwable) {
            t.printStackTrace()
            ReaderDiagnostics.exception(
                "Master render page=$pageIndex requestedWidth=$desiredMasterW",
                t
            )
            try { dev?.destroy() } catch (_: Throwable) {}
            try { page?.destroy() } catch (_: Throwable) {}
            try { renderBmp?.recycle() } catch (_: Throwable) {}
            null
        }
    }

    private fun isEmbeddedSourceFullPage(pageIndex: Int, source: Bitmap): Boolean {
        val aspect = getPageAspectRatio(pageIndex).coerceAtLeast(0.0001f)
        val checkWidth: Int
        val checkHeight: Int
        if (aspect >= 1f) {
            checkWidth = EMBEDDED_SOURCE_CHECK_MAX_DIMENSION
            checkHeight = (checkWidth / aspect).toInt().coerceAtLeast(1)
        } else {
            checkHeight = EMBEDDED_SOURCE_CHECK_MAX_DIMENSION
            checkWidth = (checkHeight * aspect).toInt().coerceAtLeast(1)
        }

        var imageCheck: Bitmap? = null
        return try {
            imageCheck = LanczosResampler.resize(source, checkWidth, checkHeight)
            imageBitmapMatchesPdfPage(pageIndex, imageCheck)
        } catch (t: Throwable) {
            ReaderDiagnostics.exception("Validate embedded page image page=$pageIndex", t)
            false
        } finally {
            try { imageCheck?.recycle() } catch (_: Throwable) {}
        }
    }

    private fun validateEmbeddedJpegSource(source: EmbeddedJpegSource): Boolean {
        val pageAspect = getPageAspectRatio(source.pageIndex).coerceAtLeast(0.0001f)
        val sourceAspect = source.width.toFloat() / source.height
        if (kotlin.math.abs(sourceAspect - pageAspect) > pageAspect * 0.002f) {
            ReaderDiagnostics.record(
                "Embedded JPEG validation page=${source.pageIndex} match=false " +
                    "reason=aspect source=$sourceAspect page=$pageAspect"
            )
            return false
        }

        val checkWidth: Int
        val checkHeight: Int
        if (pageAspect >= 1f) {
            checkWidth = EMBEDDED_SOURCE_CHECK_MAX_DIMENSION
            checkHeight = (checkWidth / pageAspect).toInt().coerceAtLeast(1)
        } else {
            checkHeight = EMBEDDED_SOURCE_CHECK_MAX_DIMENSION
            checkWidth = (checkHeight * pageAspect).toInt().coerceAtLeast(1)
        }

        var imageCheck: Bitmap? = null
        return try {
            imageCheck = renderEmbeddedJpegRegion(
                source, RectF(0f, 0f, 1f, 1f), checkWidth, checkHeight
            ) ?: return false
            imageBitmapMatchesPdfPage(source.pageIndex, imageCheck)
                .also { source.validated = it }
        } catch (t: Throwable) {
            ReaderDiagnostics.exception(
                "Validate embedded JPEG page=${source.pageIndex}",
                t
            )
            false
        } finally {
            try { imageCheck?.recycle() } catch (_: Throwable) {}
        }
    }

    private fun validateEmbeddedFlateSource(source: EmbeddedFlateSource): Boolean {
        val pageAspect = getPageAspectRatio(source.pageIndex).coerceAtLeast(0.0001f)
        val sourceAspect = source.width.toFloat() / source.height
        if (kotlin.math.abs(sourceAspect - pageAspect) > pageAspect * 0.002f) {
            ReaderDiagnostics.record(
                "Embedded Flate validation page=${source.pageIndex} match=false " +
                    "reason=aspect source=$sourceAspect page=$pageAspect"
            )
            return false
        }

        val checkWidth: Int
        val checkHeight: Int
        if (pageAspect >= 1f) {
            checkWidth = EMBEDDED_SOURCE_CHECK_MAX_DIMENSION
            checkHeight = (checkWidth / pageAspect).toInt().coerceAtLeast(1)
        } else {
            checkHeight = EMBEDDED_SOURCE_CHECK_MAX_DIMENSION
            checkWidth = (checkHeight * pageAspect).toInt().coerceAtLeast(1)
        }

        var imageCheck: Bitmap? = null
        return try {
            imageCheck = renderEmbeddedFlateRegion(
                source, RectF(0f, 0f, 1f, 1f), checkWidth, checkHeight
            ) ?: return false
            imageBitmapMatchesPdfPage(source.pageIndex, imageCheck)
                .also { source.validated = it }
        } catch (t: Throwable) {
            ReaderDiagnostics.exception(
                "Validate embedded Flate page=${source.pageIndex}",
                t
            )
            false
        } finally {
            try { imageCheck?.recycle() } catch (_: Throwable) {}
        }
    }

    private fun imageBitmapMatchesPdfPage(pageIndex: Int, imageBitmap: Bitmap): Boolean {
        val pdfBitmap = renderPageRegionBitmap(
            pageIndex,
            RectF(0f, 0f, 1f, 1f),
            imageBitmap.width,
            imageBitmap.height,
            "original"
        )
        if (pdfBitmap == null) {
            ReaderDiagnostics.record(
                "Embedded source validation failed page=$pageIndex " +
                    "reason=PDF reference render unavailable"
            )
            return false
        }

        return try {
            val pixelCount = Math.multiplyExact(imageBitmap.width, imageBitmap.height)
            val imagePixels = IntArray(pixelCount)
            val pdfPixels = IntArray(pixelCount)
            imageBitmap.getPixels(
                imagePixels, 0, imageBitmap.width, 0, 0, imageBitmap.width, imageBitmap.height
            )
            pdfBitmap.getPixels(
                pdfPixels, 0, pdfBitmap.width, 0, 0, pdfBitmap.width, pdfBitmap.height
            )

            var totalChannelDifference = 0L
            var stronglyDifferentPixels = 0
            for (index in imagePixels.indices) {
                val imagePixel = imagePixels[index]
                val pdfPixel = pdfPixels[index]
                val redDifference = kotlin.math.abs(
                    ((imagePixel ushr 16) and 0xFF) - ((pdfPixel ushr 16) and 0xFF)
                )
                val greenDifference = kotlin.math.abs(
                    ((imagePixel ushr 8) and 0xFF) - ((pdfPixel ushr 8) and 0xFF)
                )
                val blueDifference = kotlin.math.abs(
                    (imagePixel and 0xFF) - (pdfPixel and 0xFF)
                )
                totalChannelDifference += redDifference + greenDifference + blueDifference
                if (maxOf(redDifference, greenDifference, blueDifference) > 32) {
                    stronglyDifferentPixels++
                }
            }

            val meanChannelDifference =
                totalChannelDifference.toDouble() / (pixelCount.toDouble() * 3.0)
            val strongDifferenceRatio =
                stronglyDifferentPixels.toDouble() / pixelCount.toDouble()
            val matches = meanChannelDifference <= 8.0 && strongDifferenceRatio <= 0.07
            ReaderDiagnostics.record(
                "Embedded source validation page=$pageIndex match=$matches " +
                    "meanChannelDifference=${"%.2f".format(java.util.Locale.US, meanChannelDifference)} " +
                    "strongDifferenceRatio=${"%.4f".format(java.util.Locale.US, strongDifferenceRatio)}"
            )
            matches
        } finally {
            pdfBitmap.recycle()
        }
    }
    fun renderPageBitmap(
        pageIndex: Int,
        targetPhysWidth: Int,
        proseTheme: String,
        preferEmbeddedImage: Boolean = false
    ): Bitmap? {
        synchronized(this) {
            if (doc == null || pageIndex !in 0 until pageCount) {
                ReaderDiagnostics.record("Page render rejected page=$pageIndex pageCount=$pageCount")
                return null
            }

            val startedAt = System.nanoTime()
            return try {
                var w = targetPhysWidth.coerceIn(64, 3600)
                val aspect = getPageAspectRatio(pageIndex).coerceAtLeast(0.0001f)
                var h = (w / aspect).toInt().coerceAtLeast(64)
                if (h > 4800) {
                    h = 4800
                    w = (h * aspect).toInt().coerceAtLeast(64)
                }

                if (preferEmbeddedImage && pageIndex !in rejectedEmbeddedSourcePages) {
                    val jpegSource = openEmbeddedJpegSource(pageIndex)
                    if (jpegSource != null) {
                        val isValid = jpegSource.validated ||
                            validateEmbeddedJpegSource(jpegSource)
                        if (isValid) {
                            val embeddedPage = renderEmbeddedJpegRegion(
                                jpegSource, RectF(0f, 0f, 1f, 1f), w, h
                            )
                            if (embeddedPage != null) {
                                val previousMaster = cachedMasterBmp
                                cachedMasterBmp = null
                                cachedMasterPage = pageIndex
                                cachedMasterRequestWidth = jpegSource.width
                                cachedMasterIsEmbeddedImage = true
                                if (previousMaster != null && !previousMaster.isRecycled) {
                                    previousMaster.recycle()
                                }
                                ReaderDiagnostics.record(
                                    "Embedded source selected page=$pageIndex " +
                                        "source=${jpegSource.width}x${jpegSource.height} decoder=jpeg-region"
                                )
                                ReaderDiagnostics.record(
                                    "Page render complete page=$pageIndex theme=$proseTheme " +
                                        "bitmap=${ReaderDiagnostics.bitmapSummary(embeddedPage)} " +
                                        "source=embedded-jpeg elapsedMs=${elapsedMs(startedAt)}"
                                )
                                return if (proseTheme == "original") embeddedPage
                                else applyProseTheme(embeddedPage, proseTheme)
                            }
                        }
                        rejectedEmbeddedSourcePages.add(pageIndex)
                        jpegSource.close()
                        if (embeddedJpegSource === jpegSource) embeddedJpegSource = null
                        ReaderDiagnostics.record(
                            "Embedded JPEG source rejected page=$pageIndex; PDF page render required"
                        )
                    }
                }

                if (preferEmbeddedImage && pageIndex !in rejectedEmbeddedSourcePages) {
                    val flateSource = openEmbeddedFlateSource(pageIndex)
                    if (flateSource != null) {
                        val isValid = flateSource.validated ||
                            validateEmbeddedFlateSource(flateSource)
                        if (isValid) {
                            val embeddedPage = renderEmbeddedFlateRegion(
                                flateSource, RectF(0f, 0f, 1f, 1f), w, h
                            )
                            val previousMaster = cachedMasterBmp
                            cachedMasterBmp = null
                            cachedMasterPage = pageIndex
                            cachedMasterRequestWidth = flateSource.width
                            cachedMasterIsEmbeddedImage = true
                            if (previousMaster != null && !previousMaster.isRecycled) {
                                previousMaster.recycle()
                            }
                            ReaderDiagnostics.record(
                                "Embedded source selected page=$pageIndex " +
                                    "source=${flateSource.width}x${flateSource.height} decoder=flate-region"
                            )
                            ReaderDiagnostics.record(
                                "Page render complete page=$pageIndex theme=$proseTheme " +
                                    "bitmap=${ReaderDiagnostics.bitmapSummary(embeddedPage)} " +
                                    "source=embedded-flate elapsedMs=${elapsedMs(startedAt)}"
                            )
                            return if (proseTheme == "original") embeddedPage
                            else applyProseTheme(embeddedPage, proseTheme)
                        }
                        rejectedEmbeddedSourcePages.add(pageIndex)
                        flateSource.close()
                        if (embeddedFlateSource === flateSource) embeddedFlateSource = null
                        ReaderDiagnostics.record(
                            "Embedded Flate source rejected page=$pageIndex; PDF page render required"
                        )
                    }
                }

                val master = getOrBuildMasterBitmap(pageIndex, w, preferEmbeddedImage) ?: run {
                    ReaderDiagnostics.record("Page render has no master page=$pageIndex")
                    return null
                }
                val resized = LanczosResampler.resize(master, w, h)
                val crispBmp = if (hasVisibleContent(resized)) {
                    resized
                } else {
                    ReaderDiagnostics.record(
                        "Page render sampled blank page=$pageIndex bitmap=" +
                            ReaderDiagnostics.bitmapSummary(resized) + "; retrying direct MuPDF"
                    )
                    val directRender = renderPageRegionBitmap(
                        pageIndex,
                        RectF(0f, 0f, 1f, 1f),
                        w,
                        h,
                        "original"
                    )
                    if (directRender != null && hasVisibleContent(directRender)) {
                        ReaderDiagnostics.record(
                            "Direct full-page retry recovered page=$pageIndex bitmap=" +
                                ReaderDiagnostics.bitmapSummary(directRender)
                        )
                        resized.recycle()
                        directRender
                    } else {
                        ReaderDiagnostics.record(
                            "Direct full-page retry stayed blank page=$pageIndex " +
                                "result=${directRender?.let { ReaderDiagnostics.bitmapSummary(it) } ?: "null"}"
                        )
                        directRender?.recycle()
                        val embeddedImage =
                            extractSinglePageImage(
                                pageIndex,
                                aspect
                            )
                        if (embeddedImage != null) {
                            val extractedResult = try {
                                LanczosResampler.resize(embeddedImage, w, h)
                            } catch (t: Throwable) {
                                ReaderDiagnostics.exception(
                                    "Resample embedded-image fallback page=$pageIndex",
                                    t
                                )
                                null
                            } finally {
                                embeddedImage.recycle()
                            }
                            if (extractedResult != null) {
                                resized.recycle()
                                extractedResult
                            } else resized
                        } else {
                            ReaderDiagnostics.record(
                                "Embedded-image fallback unavailable page=$pageIndex; " +
                                    "MuPDF and direct render were blank"
                            )
                            resized
                        }
                    }
                }

                ReaderDiagnostics.record(
                    "Page render complete page=$pageIndex theme=$proseTheme " +
                        "bitmap=${ReaderDiagnostics.bitmapSummary(crispBmp)} " +
                        "elapsedMs=${elapsedMs(startedAt)}"
                )
                if (proseTheme == "original") return crispBmp

                applyProseTheme(crispBmp, proseTheme)
            } catch (t: Throwable) {
                t.printStackTrace()
                ReaderDiagnostics.exception(
                    "Page render page=$pageIndex targetWidth=$targetPhysWidth theme=$proseTheme",
                    t
                )
                null
            }
        }
    }

    private fun renderEmbeddedJpegRegion(
        source: EmbeddedJpegSource,
        normalizedRegion: RectF,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap? {
        val left = (normalizedRegion.left.coerceIn(0f, 1f) * source.width)
            .toInt().coerceIn(0, source.width - 1)
        val top = (normalizedRegion.top.coerceIn(0f, 1f) * source.height)
            .toInt().coerceIn(0, source.height - 1)
        val right = ceil(normalizedRegion.right.coerceIn(0f, 1f) * source.width)
            .toInt().coerceIn(left + 1, source.width)
        val bottom = ceil(normalizedRegion.bottom.coerceIn(0f, 1f) * source.height)
            .toInt().coerceIn(top + 1, source.height)
        val sourceRect = Rect(left, top, right, bottom)
        val sampleSize = calculateInSampleSize(
            sourceRect.width(), sourceRect.height(), targetWidth, targetHeight
        )
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        val decoded = source.decoder.decodeRegion(sourceRect, options) ?: return null
        return try {
            LanczosResampler.resize(decoded, targetWidth, targetHeight)
        } finally {
            decoded.recycle()
        }
    }

    private fun calculateInSampleSize(
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Int {
        var sampleSize = 1
        while (sourceWidth / (sampleSize * 2) >= targetWidth &&
            sourceHeight / (sampleSize * 2) >= targetHeight
        ) {
            sampleSize *= 2
        }
        return sampleSize
    }

    private fun renderEmbeddedFlateRegion(
        source: EmbeddedFlateSource,
        normalizedRegion: RectF,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap {
        val left = (normalizedRegion.left.coerceIn(0f, 1f) * source.width)
            .toInt().coerceIn(0, source.width - 1)
        val top = (normalizedRegion.top.coerceIn(0f, 1f) * source.height)
            .toInt().coerceIn(0, source.height - 1)
        val right = ceil(normalizedRegion.right.coerceIn(0f, 1f) * source.width)
            .toInt().coerceIn(left + 1, source.width)
        val bottom = ceil(normalizedRegion.bottom.coerceIn(0f, 1f) * source.height)
            .toInt().coerceIn(top + 1, source.height)
        val regionWidth = right - left
        val regionHeight = bottom - top
        return LanczosResampler.resize(
            regionWidth, regionHeight, targetWidth, targetHeight
        ) { row, pixels ->
            val sourceOffset = ((top + row) * source.width + left) * source.components
            for (x in 0 until regionWidth) {
                val offset = sourceOffset + x * source.components
                val red: Int
                val green: Int
                val blue: Int
                if (source.components == 1) {
                    red = source.samples[offset].toInt() and 0xFF
                    green = red
                    blue = red
                } else {
                    red = source.samples[offset].toInt() and 0xFF
                    green = source.samples[offset + 1].toInt() and 0xFF
                    blue = source.samples[offset + 2].toInt() and 0xFF
                }
                val alpha = source.alphaSamples
                    ?.get((top + row) * source.width + left + x)
                    ?.toInt()?.and(0xFF) ?: 255
                val outRed = (red * alpha + 255 * (255 - alpha) + 127) / 255
                val outGreen = (green * alpha + 255 * (255 - alpha) + 127) / 255
                val outBlue = (blue * alpha + 255 * (255 - alpha) + 127) / 255
                pixels[x] =
                    (0xFF shl 24) or (outRed shl 16) or (outGreen shl 8) or outBlue
            }
        }
    }

    private fun hasVisibleContent(bitmap: Bitmap): Boolean {
        val samplesPerAxis = 64
        for (sampleY in 0 until samplesPerAxis) {
            val y = ((sampleY + 0.5f) * bitmap.height / samplesPerAxis)
                .toInt().coerceIn(0, bitmap.height - 1)
            for (sampleX in 0 until samplesPerAxis) {
                val x = ((sampleX + 0.5f) * bitmap.width / samplesPerAxis)
                    .toInt().coerceIn(0, bitmap.width - 1)
                val color = bitmap.getPixel(x, y)
                if (android.graphics.Color.red(color) < 250 ||
                    android.graphics.Color.green(color) < 250 ||
                    android.graphics.Color.blue(color) < 250
                ) return true
            }
        }
        return false
    }

    fun renderPageRegionBitmap(
        pageIndex: Int,
        normalizedRegion: RectF,
        targetWidth: Int,
        targetHeight: Int,
        proseTheme: String,
        preferEmbeddedImage: Boolean = false
    ): Bitmap? {
        synchronized(this) {
            val d = doc ?: return null
            if (pageIndex !in 0 until pageCount) return null

            var page: com.artifex.mupdf.fitz.Page? = null
            var dev: AndroidDrawDevice? = null
            var renderBmp: Bitmap? = null
            val startedAt = System.nanoTime()
            ReaderDiagnostics.record(
                "Region render start page=$pageIndex region=$normalizedRegion " +
                    "target=${targetWidth}x$targetHeight theme=$proseTheme"
            )
            return try {
                if (!normalizedRegion.left.isFinite() || !normalizedRegion.top.isFinite() ||
                    !normalizedRegion.right.isFinite() || !normalizedRegion.bottom.isFinite() ||
                    targetWidth <= 0 || targetHeight <= 0
                ) return null
                if (preferEmbeddedImage) {
                    if (pageIndex !in rejectedEmbeddedSourcePages) {
                        val jpegSource = openEmbeddedJpegSource(pageIndex)
                        if (jpegSource != null) {
                            val isValid = jpegSource.validated ||
                                validateEmbeddedJpegSource(jpegSource)
                            if (isValid) {
                                val regionBitmap = renderEmbeddedJpegRegion(
                                    jpegSource,
                                    normalizedRegion,
                                    targetWidth,
                                    targetHeight
                                )
                                if (regionBitmap != null) {
                                    ReaderDiagnostics.record(
                                        "Embedded region complete page=$pageIndex " +
                                            "source=${jpegSource.width}x${jpegSource.height} decoder=jpeg-region " +
                                            "bounds=$normalizedRegion output=${targetWidth}x$targetHeight"
                                    )
                                    return regionBitmap
                                }
                            }
                            rejectedEmbeddedSourcePages.add(pageIndex)
                            jpegSource.close()
                            if (embeddedJpegSource === jpegSource) embeddedJpegSource = null
                            ReaderDiagnostics.record(
                                "Embedded JPEG region unavailable page=$pageIndex; using PDF region render"
                            )
                        }
                    }
                    if (pageIndex !in rejectedEmbeddedSourcePages) {
                        val flateSource = openEmbeddedFlateSource(pageIndex)
                        if (flateSource != null) {
                            val isValid = flateSource.validated ||
                                validateEmbeddedFlateSource(flateSource)
                            if (isValid) {
                                val regionBitmap = renderEmbeddedFlateRegion(
                                    flateSource,
                                    normalizedRegion,
                                    targetWidth,
                                    targetHeight
                                )
                                ReaderDiagnostics.record(
                                    "Embedded region complete page=$pageIndex " +
                                        "source=${flateSource.width}x${flateSource.height} decoder=flate-region " +
                                        "bounds=$normalizedRegion output=${targetWidth}x$targetHeight"
                                )
                                return regionBitmap
                            }
                            rejectedEmbeddedSourcePages.add(pageIndex)
                            flateSource.close()
                            if (embeddedFlateSource === flateSource) embeddedFlateSource = null
                            ReaderDiagnostics.record(
                                "Embedded Flate region unavailable page=$pageIndex; using PDF region render"
                            )
                        }
                    }
                    val source = getOrBuildMasterBitmap(
                        pageIndex, targetWidth, true, allowPdfRenderFallback = false
                    )
                    if (source != null && cachedMasterIsEmbeddedImage &&
                        cachedMasterPage == pageIndex
                    ) {
                        val left = (normalizedRegion.left.coerceIn(0f, 1f) * source.width)
                            .toInt().coerceIn(0, source.width - 1)
                        val top = (normalizedRegion.top.coerceIn(0f, 1f) * source.height)
                            .toInt().coerceIn(0, source.height - 1)
                        val right = (normalizedRegion.right.coerceIn(0f, 1f) * source.width)
                            .toInt().coerceIn(left + 1, source.width)
                        val bottom = (normalizedRegion.bottom.coerceIn(0f, 1f) * source.height)
                            .toInt().coerceIn(top + 1, source.height)
                        val sourceCrop = Bitmap.createBitmap(
                            source, left, top, right - left, bottom - top
                        )
                        val sourceResult = try {
                            LanczosResampler.resize(sourceCrop, targetWidth, targetHeight)
                        } finally {
                            sourceCrop.recycle()
                        }
                        ReaderDiagnostics.record(
                            "Embedded region complete page=$pageIndex source=${source.width}x${source.height} " +
                                "decoder=bitmap-crop bounds=$normalizedRegion " +
                                "output=${targetWidth}x$targetHeight"
                        )
                        return if (proseTheme == "original") sourceResult
                        else applyProseTheme(sourceResult, proseTheme)
                    }
                    ReaderDiagnostics.record(
                        "Embedded region unavailable page=$pageIndex; using MuPDF region render"
                    )
                }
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
                    1.25f,
                    4096f / outputW,
                    4096f / outputH,
                    sqrt(5_000_000f / (outputW.toFloat() * outputH))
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
                ReaderDiagnostics.record(
                    "Region render complete page=$pageIndex bitmap=" +
                        "${ReaderDiagnostics.bitmapSummary(result)} elapsedMs=${elapsedMs(startedAt)}"
                )
                if (proseTheme == "original") result else applyProseTheme(result, proseTheme)
            } catch (t: Throwable) {
                t.printStackTrace()
                ReaderDiagnostics.exception(
                    "Region render page=$pageIndex region=$normalizedRegion " +
                        "target=${targetWidth}x$targetHeight",
                    t
                )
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

    private fun elapsedMs(startedAt: Long): Long =
        (System.nanoTime() - startedAt) / 1_000_000L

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
        rejectedEmbeddedSourcePages.clear()
        embeddedJpegSource?.close()
        embeddedJpegSource = null
        embeddedFlateSource?.close()
        embeddedFlateSource = null
        val master = cachedMasterBmp
        cachedMasterBmp = null
        cachedMasterPage = -1
        cachedMasterRequestWidth = 0
        cachedMasterIsEmbeddedImage = false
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
    }
}
