package com.aliyan.mangapdfreader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot

class ReaderCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var engine: PdfPageEngine? = null
    var mode: String = "manga_rtl" // "manga_rtl", "comic_ltr", "prose"
    var proseTheme: String = "original" // "original", "sepia", "black"
    var currentPage: Int = 0
        private set

    var onPageChanged: ((Int, Int) -> Unit)? = null
    var onWordSelected: ((String?) -> Unit)? = null
    var onSelectionBoundsChanged: ((RectF?) -> Unit)? = null
    var onCenterTapped: (() -> Unit)? = null

    private var executor: ExecutorService = newRenderExecutor()
    private val bmpCache = LinkedHashMap<String, Bitmap>(8, 0.75f, true)
    private val regionTileValidation = mutableMapOf<String, Boolean>()
    private val lastDrawState = mutableMapOf<Int, String>()
    private val pendingKeys = mutableSetOf<String>()
    private val renderTasks = mutableMapOf<String, Future<*>>()
    private val cacheBudgetBytes = (Runtime.getRuntime().maxMemory() / 8)
        .coerceIn(16L * 1024 * 1024, 64L * 1024 * 1024)
    private var cacheBytes = 0L
    private var renderGeneration = 0
    private var regionGeneration = 0
    private var layoutRequestId = 0
    private var layoutTask: Future<*>? = null
    private var scheduledPrefetchPage = -1
    private var scheduledPrefetchTheme = "original"

    private var singlePageRect = RectF()
    private val proseSlots = mutableListOf<RectF>()
    private var proseTotalHeight = 0f

    private var scaleFactor = 1f
    private var crispZoomScale = 1f
    private var crispPanX = 0f
    private var crispPanY = 0f
    private var panX = 0f
    private var panY = 0f
    private var isZoomed250 = false

    // Xodo-style multi-word selection state
    private var selPageIndex: Int = -1
    private var selPageWords: List<WordBox> = emptyList()
    private var selStartWordIdx: Int = -1
    private var selEndWordIdx: Int = -1
    private val selectedWordRects = mutableListOf<RectF>()
    private var selectedWordText: String? = null
    private var draggingHandle: Int = 0 // 0=none, 1=start handle, 2=end handle

    // On-demand OCR overlay state (only for the explicitly activated page)
    private var ocrPageIndex: Int = -1
    private var ocrOverlayWords: List<WordBox> = emptyList()

    private val crispPassRunnable = Runnable {
        crispZoomScale = scaleFactor
        crispPanX = panX
        crispPanY = panY
        ReaderDiagnostics.record(
            "Zoom/pan settled page=$currentPage mode=$mode scale=$scaleFactor " +
                "pan=${panX.toInt()},${panY.toInt()}"
        )
        invalidate()
    }

    private val adjacentPrefetchRunnable = Runnable {
        if (isAttachedToWindow && mode != "prose" && scaleFactor <= 1.05f &&
            scheduledPrefetchPage == currentPage
        ) {
            prefetchAdjacentPages(scheduledPrefetchTheme)
        }
    }

    private val crispPaint = Paint().apply { isFilterBitmap = false }
    private val previewPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val slotPaint = Paint().apply { color = Color.parseColor("#1C1C1E") }
    private val ocrBoxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(32, 0, 120, 215)
        style = Paint.Style.FILL
    }
    private val ocrBoxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 0, 150, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val selFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(85, 0, 120, 215)
    }
    private val selHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0078D4")
        style = Paint.Style.FILL
    }
    private val selHandleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private fun newRenderExecutor(): ExecutorService = Executors.newSingleThreadExecutor()

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (draggingHandle != 0) return false
            val prevScale = scaleFactor
            scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(1f, 8f)
            val ratio = scaleFactor / prevScale
            panX = detector.focusX - (detector.focusX - panX) * ratio
            panY = detector.focusY - (detector.focusY - panY) * ratio
            clampPan()
            removeCallbacks(adjacentPrefetchRunnable)
            cancelObsoleteRegionRequests()
            scheduleCrispLanczosPass()
            invalidate()
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (selectedWordText != null) {
                clearSelection()
                return true
            }
            onCenterTapped?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (selectedWordText != null) {
                clearSelection()
                return true
            }
            if (!isZoomed250 && scaleFactor < 1.35f) {
                val target = 2.85f
                val sceneTapX = (e.x - panX) / scaleFactor
                val sceneTapY = (e.y - panY) / scaleFactor
                scaleFactor = target
                panX = e.x - sceneTapX * scaleFactor
                panY = e.y - sceneTapY * scaleFactor
                isZoomed250 = true
            } else {
                resetZoomAndPan()
            }
            removeCallbacks(adjacentPrefetchRunnable)
            cancelObsoleteRegionRequests()
            clampPan()
            crispZoomScale = scaleFactor
            crispPanX = panX
            crispPanY = panY
            invalidate()
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distX: Float, distY: Float): Boolean {
            if (draggingHandle != 0) return true
            if (mode != "prose" && scaleFactor <= 1.05f) {
                return true
            }
            panX -= distX
            panY -= distY
            clampPan()
            removeCallbacks(adjacentPrefetchRunnable)
            cancelObsoleteRegionRequests()
            scheduleCrispLanczosPass()
            if (mode == "prose") updateCurrentProsePageFromScroll()
            invalidate()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velX: Float, velY: Float): Boolean {
            if (draggingHandle != 0) return false
            if (mode != "prose" && scaleFactor <= 1.05f && e1 != null) {
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > 90f && abs(dx) > abs(dy) * 1.3f && abs(velX) > 400f) {
                    if (dx > 0) {
                        if (mode == "manga_rtl") nextPage() else prevPage()
                    } else {
                        if (mode == "manga_rtl") prevPage() else nextPage()
                    }
                    return true
                }
            }
            return false
        }

        override fun onLongPress(e: MotionEvent) {
            handleLongPressWord(e.x, e.y)
        }
    })

    private fun scheduleCrispLanczosPass() {
        removeCallbacks(crispPassRunnable)
        postDelayed(crispPassRunnable, 120L)
    }

    fun onDocumentLoaded() {
        clearCache()
        layoutRequestId++
        layoutTask?.cancel(false)
        clearSelection()
        currentPage = 0
        resetZoomAndPan()
        updateCanvasBackground()
        rebuildLayout()
    }

    fun setReadingMode(newMode: String) {
        if (mode == newMode) return
        removeCallbacks(adjacentPrefetchRunnable)
        mode = newMode
        clearCache()
        layoutRequestId++
        layoutTask?.cancel(false)
        clearSelection()
        resetZoomAndPan()
        updateCanvasBackground()
        rebuildLayout()
    }

    fun setTheme(newTheme: String) {
        if (proseTheme == newTheme) return
        proseTheme = newTheme
        clearCache()
        updateCanvasBackground()
        invalidate()
    }

    private fun updateCanvasBackground() {
        val bg = if (mode == "prose") {
            when (proseTheme) {
                "sepia" -> Color.parseColor("#E3D2C3")
                "black" -> Color.parseColor("#0B0B0B")
                else -> Color.parseColor("#141414")
            }
        } else {
            Color.parseColor("#141414")
        }
        setBackgroundColor(bg)
    }

    fun nextPage() {
        val total = engine?.pageCount ?: 0
        if (currentPage < total - 1) goToPage(currentPage + 1)
    }

    fun prevPage() {
        if (currentPage > 0) goToPage(currentPage - 1)
    }

    fun goToPage(targetIndex: Int) {
        val total = engine?.pageCount ?: 0
        if (total == 0) return
        val previousPage = currentPage
        currentPage = targetIndex.coerceIn(0, total - 1)
        removeCallbacks(adjacentPrefetchRunnable)
        ReaderDiagnostics.record(
            "Page navigation from=$previousPage to=$currentPage mode=$mode total=$total"
        )
        cancelObsoleteRegionRequests()
        clearSelection()
        resetZoomAndPan()
        if (mode == "prose" && currentPage in proseSlots.indices) {
            panY = -proseSlots[currentPage].top
            clampPan()
        } else {
            rebuildLayout()
        }
        onPageChanged?.invoke(currentPage + 1, total)
        invalidate()
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        clearCache()
        clearSelection()
        resetZoomAndPan()
        rebuildLayout()
        if (mode == "prose" && currentPage in proseSlots.indices) {
            panY = -proseSlots[currentPage].top
            clampPan()
        }
    }

    fun rebuildLayout() {
        val eng = engine ?: return
        val total = eng.pageCount
        if (total == 0 || width <= 0 || height <= 0) return

        if (mode != "prose") {
            layoutRequestId++
            layoutTask?.cancel(false)
            val aspect = eng.getPageAspectRatio(currentPage)
            val vw = width * 0.98f
            val vh = height * 0.98f
            val fitW: Float
            val fitH: Float
            if (vw / vh < aspect) {
                fitW = vw
                fitH = vw / aspect
            } else {
                fitH = vh
                fitW = vh * aspect
            }
            val left = (width - fitW) / 2f
            val top = (height - fitH) / 2f
            singlePageRect.set(left, top, left + fitW, top + fitH)
        } else {
            val requestId = ++layoutRequestId
            val availableWidth = width
            val availableHeight = height
            proseSlots.clear()
            proseTotalHeight = 0f
            layoutTask?.cancel(false)
            layoutTask = executor.submit {
                val slots = ArrayList<RectF>(total)
                val slotW = availableWidth * 0.94f
                var y = 16f
                val gap = 28f
                for (i in 0 until total) {
                    if (requestId != layoutRequestId) return@submit
                    val aspect = eng.getPageAspectRatio(i).coerceAtLeast(0.0001f)
                    val fitHeightSlotW = (availableHeight * 0.94f * aspect).coerceAtMost(slotW)
                    val pageSlotW = fitHeightSlotW.coerceAtLeast(64f)
                    val pageLeft = (availableWidth - pageSlotW) / 2f
                    val slotH = pageSlotW / aspect
                    slots.add(RectF(pageLeft, y, pageLeft + pageSlotW, y + slotH))
                    y += slotH + gap
                }
                post {
                    if (requestId != layoutRequestId || mode != "prose" ||
                        engine !== eng || width != availableWidth || height != availableHeight
                    ) return@post
                    proseSlots.clear()
                    proseSlots.addAll(slots)
                    proseTotalHeight = y
                    if (currentPage in proseSlots.indices) {
                        panY = -proseSlots[currentPage].top
                        clampPan()
                    }
                    onPageChanged?.invoke(currentPage + 1, total)
                    invalidate()
                }
            }
            invalidate()
            return
        }
        onPageChanged?.invoke(currentPage + 1, total)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val eng = engine ?: return
        if (eng.pageCount == 0) return

        canvas.save()
        canvas.translate(panX, panY)
        canvas.scale(scaleFactor, scaleFactor)

        val activeTheme = if (mode == "prose") proseTheme else "original"

        if (mode != "prose") {
            drawPageInRect(canvas, currentPage, singlePageRect, activeTheme)
        } else {
            val visTop = (-panY) / scaleFactor - height
            val visBot = (-panY + height) / scaleFactor + height
            var firstVisible = proseSlots.binarySearchBy(visTop) { it.bottom }
            if (firstVisible < 0) firstVisible = -firstVisible - 1
            for (i in firstVisible until proseSlots.size) {
                val r = proseSlots[i]
                if (r.top > visBot) break
                if (r.bottom >= visTop && r.top <= visBot) {
                    drawPageInRect(canvas, i, r, activeTheme)
                }
            }
        }

        for (r in selectedWordRects) {
            canvas.drawRoundRect(r, 4f, 4f, selFillPaint)
        }
        canvas.restore()

        drawSelectionHandles(canvas)
        if (selectedWordRects.isEmpty()) {
            onSelectionBoundsChanged?.invoke(null)
        } else {
            val bounds = RectF(selectedWordRects.first())
            for (index in 1 until selectedWordRects.size) {
                bounds.union(selectedWordRects[index])
            }
            bounds.set(
                bounds.left * scaleFactor + panX,
                bounds.top * scaleFactor + panY,
                bounds.right * scaleFactor + panX,
                bounds.bottom * scaleFactor + panY
            )
            onSelectionBoundsChanged?.invoke(bounds)
        }
    }

    private fun drawSelectionHandles(canvas: Canvas) {
        if (selectedWordRects.isEmpty()) return
        val first = selectedWordRects.first()
        val last = selectedWordRects.last()

        val startScreenX = first.left * scaleFactor + panX
        val startScreenY = first.bottom * scaleFactor + panY
        val endScreenX = last.right * scaleFactor + panX
        val endScreenY = last.bottom * scaleFactor + panY

        drawTeardropHandle(canvas, startScreenX, startScreenY, isStart = true)
        drawTeardropHandle(canvas, endScreenX, endScreenY, isStart = false)
    }

    private fun drawTeardropHandle(canvas: Canvas, tipX: Float, tipY: Float, isStart: Boolean) {
        val r = 18f
        val cx = if (isStart) tipX - r * 0.7f else tipX + r * 0.7f
        val cy = tipY + r * 1.15f

        val path = Path().apply {
            moveTo(tipX, tipY)
            lineTo(cx + r * 0.85f, cy - r * 0.35f)
            lineTo(cx - r * 0.85f, cy - r * 0.35f)
            close()
        }
        canvas.drawPath(path, selHandlePaint)
        canvas.drawCircle(cx, cy, r, selHandlePaint)
        canvas.drawCircle(cx, cy, r, selHandleStrokePaint)
    }

    private fun drawPageInRect(canvas: Canvas, pageIndex: Int, dest: RectF, theme: String) {
        val basePhysW = dest.width().toInt().coerceIn(64, 3600)
        val preferEmbeddedImage = mode != "prose"
        val rendererKey = if (preferEmbeddedImage) "image" else "pdf"
        val targetKey = "${renderGeneration}_${pageIndex}_${basePhysW}_${theme}_$rendererKey"
        val baseBmp = bmpCache[targetKey]

        if (baseBmp != null && !baseBmp.isRecycled) {
            recordDrawState(pageIndex, "base", baseBmp)
            canvas.drawBitmap(baseBmp, null, dest, previewPaint)
        } else {
            val fallbackBmp = bmpCache.entries.lastOrNull { (k, v) ->
                k.startsWith("${renderGeneration}_${pageIndex}_") &&
                    k.endsWith("_${theme}_$rendererKey") && !v.isRecycled
            }?.value

            if (fallbackBmp != null) {
                recordDrawState(pageIndex, "fallback", fallbackBmp)
                canvas.drawBitmap(fallbackBmp, null, dest, previewPaint)
            } else {
                recordDrawState(pageIndex, "placeholder", null)
                canvas.drawRect(dest, slotPaint)
            }
            requestBitmapAsync(pageIndex, basePhysW, theme, targetKey, preferEmbeddedImage)
        }
        drawCrispVisibleRegion(canvas, pageIndex, dest, theme)
        if (baseBmp != null && mode != "prose" && pageIndex == currentPage) {
            scheduleAdjacentPrefetch(theme)
        }
    }

    private fun scheduleAdjacentPrefetch(theme: String) {
        scheduledPrefetchPage = currentPage
        scheduledPrefetchTheme = theme
        removeCallbacks(adjacentPrefetchRunnable)
        postDelayed(adjacentPrefetchRunnable, 1200L)
    }

    private fun drawCrispVisibleRegion(canvas: Canvas, pageIndex: Int, dest: RectF, theme: String) {
        if (scaleFactor <= 1.05f) return
        if (abs(scaleFactor - crispZoomScale) > 0.001f ||
            abs(panX - crispPanX) > 0.5f || abs(panY - crispPanY) > 0.5f
        ) return

        val viewInScene = RectF(
            -panX / scaleFactor,
            -panY / scaleFactor,
            (width - panX) / scaleFactor,
            (height - panY) / scaleFactor
        )
        val visible = RectF(
            maxOf(dest.left, viewInScene.left),
            maxOf(dest.top, viewInScene.top),
            minOf(dest.right, viewInScene.right),
            minOf(dest.bottom, viewInScene.bottom)
        )
        if (visible.width() <= 0f || visible.height() <= 0f) return

        val normalized = RectF(
            ((visible.left - dest.left) / dest.width()).coerceIn(0f, 1f),
            ((visible.top - dest.top) / dest.height()).coerceIn(0f, 1f),
            ((visible.right - dest.left) / dest.width()).coerceIn(0f, 1f),
            ((visible.bottom - dest.top) / dest.height()).coerceIn(0f, 1f)
        )
        val targetWidth = ceil(visible.width() * scaleFactor).toInt().coerceAtLeast(1)
        val targetHeight = ceil(visible.height() * scaleFactor).toInt().coerceAtLeast(1)
        val regionKey = listOf(
            "region", renderGeneration, regionGeneration, pageIndex, theme,
            if (mode != "prose") "image" else "pdf",
            java.lang.Float.floatToIntBits(normalized.left),
            java.lang.Float.floatToIntBits(normalized.top),
            java.lang.Float.floatToIntBits(normalized.right),
            java.lang.Float.floatToIntBits(normalized.bottom),
            targetWidth, targetHeight
        ).joinToString("_")
        val regionBitmap = bmpCache[regionKey]
        if (regionBitmap != null && !regionBitmap.isRecycled) {
            val isUsable = regionTileValidation[regionKey]
                ?: hasVisibleContent(regionBitmap).also { regionTileValidation[regionKey] = it }
            if (isUsable) {
                canvas.drawBitmap(regionBitmap, null, visible, previewPaint)
            } else {
                ReaderDiagnostics.record(
                    "Blank region tile rejected page=$pageIndex bitmap=" +
                        ReaderDiagnostics.bitmapSummary(regionBitmap)
                )
            }
        } else {
            requestRegionBitmapAsync(
                pageIndex,
                normalized,
                targetWidth,
                targetHeight,
                theme,
                regionKey,
                mode != "prose"
            )
        }
    }

    private fun hasVisibleContent(bitmap: Bitmap): Boolean {
        val sampleCount = 32
        for (sampleY in 0 until sampleCount) {
            val y = ((sampleY + 0.5f) / sampleCount * bitmap.height)
                .toInt().coerceIn(0, bitmap.height - 1)
            for (sampleX in 0 until sampleCount) {
                val x = ((sampleX + 0.5f) / sampleCount * bitmap.width)
                    .toInt().coerceIn(0, bitmap.width - 1)
                if (!isNearWhite(bitmap.getPixel(x, y))) return true
            }
        }
        return false
    }

    private fun isNearWhite(color: Int): Boolean =
        Color.red(color) >= 250 && Color.green(color) >= 250 && Color.blue(color) >= 250

    private fun requestRegionBitmapAsync(
        pageIndex: Int,
        normalizedRegion: RectF,
        targetWidth: Int,
        targetHeight: Int,
        theme: String,
        key: String,
        preferEmbeddedImage: Boolean
    ) {
        val region = RectF(normalizedRegion)
        queueBitmapRequest(
            key,
            "region page=$pageIndex bounds=$region target=${targetWidth}x$targetHeight theme=$theme"
        ) { eng ->
            eng.renderPageRegionBitmap(
                pageIndex, region, targetWidth, targetHeight, theme, preferEmbeddedImage
            )
        }
    }

    private fun prefetchAdjacentPages(theme: String) {
        if (pendingKeys.isNotEmpty()) return
        val eng = engine ?: return
        val total = eng.pageCount
        val neighbors = listOf(currentPage + 1, currentPage - 1)
        for (adj in neighbors) {
            if (adj in 0 until total) {
                val aspect = eng.getPageAspectRatio(adj)
                val vw = width * 0.98f
                val vh = height * 0.98f
                val fitW = if (vw / vh < aspect) vw else vh * aspect
                val physW = fitW.toInt().coerceIn(64, 3600)
                val rendererKey = if (mode != "prose") "image" else "pdf"
                val key = "${renderGeneration}_${adj}_${physW}_${theme}_$rendererKey"
                if (!bmpCache.containsKey(key) && !pendingKeys.contains(key)) {
                    requestBitmapAsync(adj, physW, theme, key, mode != "prose")
                }
            }
        }
    }

    private fun requestBitmapAsync(
        pageIndex: Int,
        reqW: Int,
        theme: String,
        key: String,
        preferEmbeddedImage: Boolean
    ) {
        queueBitmapRequest(key, "page page=$pageIndex targetWidth=$reqW theme=$theme") { eng ->
            eng.renderPageBitmap(pageIndex, reqW, theme, preferEmbeddedImage)
        }
    }

    private fun queueBitmapRequest(
        key: String,
        description: String,
        render: (PdfPageEngine) -> Bitmap?
    ) {
        if (pendingKeys.contains(key)) return
        val eng = engine ?: return
        pendingKeys.add(key)
        val generation = renderGeneration
        val requestedRegionGeneration = if (key.startsWith("region_")) regionGeneration else null
        ReaderDiagnostics.record("Render queued $description generation=$generation")
        val task = executor.submit {
            val startedAt = System.nanoTime()
            ReaderDiagnostics.record("Render started $description")
            val bmp = try {
                render(eng)
            } catch (t: Throwable) {
                ReaderDiagnostics.exception("Canvas render $description", t)
                null
            }
            ReaderDiagnostics.record(
                "Render finished $description result=" +
                    (bmp?.let { ReaderDiagnostics.bitmapSummary(it) } ?: "null") +
                    " elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000L}"
            )
            val posted = post {
                pendingKeys.remove(key)
                renderTasks.remove(key)
                if (generation != renderGeneration || requestedRegionGeneration != null &&
                    requestedRegionGeneration != regionGeneration || engine !== eng ||
                    !isAttachedToWindow
                ) {
                    ReaderDiagnostics.record(
                        "Render discarded $description currentGeneration=$renderGeneration " +
                            "attached=$isAttachedToWindow"
                    )
                    if (bmp != null && !bmp.isRecycled) bmp.recycle()
                    return@post
                }
                if (bmp != null && !bmp.isRecycled) {
                    putBitmapInCache(key, bmp)
                    if (key.startsWith("region_")) {
                        regionTileValidation.remove(key)
                    }
                    invalidate()
                } else {
                    ReaderDiagnostics.record("Render produced no bitmap $description")
                }
            }
            if (!posted && bmp != null && !bmp.isRecycled) bmp.recycle()
        }
        renderTasks[key] = task
    }

    private fun putBitmapInCache(key: String, bitmap: Bitmap) {
        val previous = bmpCache.remove(key)
        if (previous != null) {
            cacheBytes -= previous.allocationByteCount.toLong()
            if (!previous.isRecycled) previous.recycle()
        }
        bmpCache[key] = bitmap
        cacheBytes += bitmap.allocationByteCount.toLong()
        ReaderDiagnostics.record(
            "Cache insert type=${if (key.startsWith("region_")) "region" else "page"} " +
                "bytes=${bitmap.allocationByteCount} cacheBytes=$cacheBytes entries=${bmpCache.size}"
        )
        while (cacheBytes > cacheBudgetBytes && bmpCache.size > 1) {
            val eldestKey = bmpCache.keys.firstOrNull() ?: break
            val evicted = bmpCache.remove(eldestKey) ?: break
            regionTileValidation.remove(eldestKey)
            cacheBytes -= evicted.allocationByteCount.toLong()
            ReaderDiagnostics.record(
                "Cache evict key=$eldestKey bytes=${evicted.allocationByteCount} remaining=$cacheBytes"
            )
            if (!evicted.isRecycled) evicted.recycle()
        }
    }

    private fun recordDrawState(pageIndex: Int, state: String, bitmap: Bitmap?) {
        val content = bitmap?.let {
            if (hasVisibleContent(it)) "content" else "all-white"
        } ?: "none"
        val stateKey = "$renderGeneration:$state:$content"
        if (lastDrawState[pageIndex] != stateKey) {
            lastDrawState[pageIndex] = stateKey
            ReaderDiagnostics.record(
                "Canvas page=$pageIndex state=$state content=$content " +
                    "bitmap=${bitmap?.let { ReaderDiagnostics.bitmapSummary(it) } ?: "none"}"
            )
        }
    }
    private fun findNearestWordIndex(words: List<WordBox>, normX: Float, normY: Float, maxRadius: Float): Int {
        var bestIdx = -1
        var bestDist = maxRadius
        for (i in words.indices) {
            val r = words[i].rect
            val dx = when {
                normX < r.left -> r.left - normX
                normX > r.right -> normX - r.right
                else -> 0f
            }
            val dy = when {
                normY < r.top -> r.top - normY
                normY > r.bottom -> normY - r.bottom
                else -> 0f
            }
            val d = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (d <= bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun handleLongPressWord(touchX: Float, touchY: Float) {
        val eng = engine ?: return
        val sceneX = (touchX - panX) / scaleFactor
        val sceneY = (touchY - panY) / scaleFactor

        val targetPage = if (mode != "prose") currentPage else {
            proseSlots.indexOfFirst { it.contains(sceneX, sceneY) }.takeIf { it >= 0 } ?: return
        }
        val pageRect = if (mode != "prose") RectF(singlePageRect) else RectF(proseSlots[targetPage])
        if (!pageRect.contains(sceneX, sceneY)) return

        val normX = (sceneX - pageRect.left) / pageRect.width()
        val normY = (sceneY - pageRect.top) / pageRect.height()

        val generation = renderGeneration
        executor.execute {
            val nativeWords = eng.getNormalizedWords(targetPage)
            val words = if (nativeWords.isNotEmpty()) {
                nativeWords
            } else {
                eng.getCachedOcrWords(targetPage).orEmpty()
            }
            val hitIdx = findNearestWordIndex(words, normX, normY, maxRadius = 0.045f)
            post {
                if (generation != renderGeneration || engine !== eng || !isAttachedToWindow) return@post
                if (hitIdx >= 0) {
                    selPageIndex = targetPage
                    selPageWords = words
                    selStartWordIdx = hitIdx
                    selEndWordIdx = hitIdx
                    updateSelectionFromRange()
                }
            }
        }
    }

    private fun updateSelectionFromRange() {
        selectedWordRects.clear()
        if (selPageIndex < 0 || selPageWords.isEmpty() ||
            selStartWordIdx !in selPageWords.indices || selEndWordIdx !in selPageWords.indices
        ) {
            selectedWordText = null
            onWordSelected?.invoke(null)
            invalidate()
            return
        }

        val pageRect = if (mode != "prose") singlePageRect else {
            proseSlots.getOrNull(selPageIndex) ?: return
        }
        val from = minOf(selStartWordIdx, selEndWordIdx)
        val to = maxOf(selStartWordIdx, selEndWordIdx)

        val sb = StringBuilder()
        for (i in from..to) {
            val wb = selPageWords[i]
            selectedWordRects.add(
                RectF(
                    pageRect.left + wb.rect.left * pageRect.width() - 2f,
                    pageRect.top + wb.rect.top * pageRect.height() - 2f,
                    pageRect.left + wb.rect.right * pageRect.width() + 2f,
                    pageRect.top + wb.rect.bottom * pageRect.height() + 2f
                )
            )
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(wb.text)
        }
        selectedWordText = sb.toString()
        onWordSelected?.invoke(selectedWordText)
        invalidate()
    }

    private fun updateCurrentProsePageFromScroll() {
        val centerSceneY = (-panY + height / 2f) / scaleFactor
        var index = proseSlots.binarySearchBy(centerSceneY) { it.bottom }
        if (index < 0) index = -index - 1
        if (index in proseSlots.indices && centerSceneY >= proseSlots[index].top &&
            currentPage != index
        ) {
            currentPage = index
            onPageChanged?.invoke(currentPage + 1, proseSlots.size)
        }
    }

    private fun clampPan() {
        val marginX = width * 0.06f
        val marginY = height * 0.06f
        val bounds = if (mode == "prose" && proseSlots.isNotEmpty()) {
            RectF(0f, 0f, width.toFloat(), proseTotalHeight)
        } else {
            singlePageRect
        }
        val contentW = bounds.width() * scaleFactor
        val contentH = bounds.height() * scaleFactor
        panX = if (contentW <= width) {
            (width - contentW) / 2f - bounds.left * scaleFactor
        } else {
            panX.coerceIn(width - bounds.right * scaleFactor - marginX, marginX - bounds.left * scaleFactor)
        }
        panY = if (contentH <= height) {
            (height - contentH) / 2f - bounds.top * scaleFactor
        } else {
            panY.coerceIn(height - bounds.bottom * scaleFactor - marginY, marginY - bounds.top * scaleFactor)
        }
    }

    private fun resetZoomAndPan() {
        removeCallbacks(crispPassRunnable)
        scaleFactor = 1f
        crispZoomScale = 1f
        crispPanX = 0f
        crispPanY = 0f
        panX = 0f
        panY = if (mode == "prose" && currentPage in proseSlots.indices) {
            -proseSlots[currentPage].top
        } else {
            0f
        }
        isZoomed250 = false
    }

    fun clearSelection() {
        selPageIndex = -1
        selPageWords = emptyList()
        selStartWordIdx = -1
        selEndWordIdx = -1
        draggingHandle = 0
        selectedWordRects.clear()
        selectedWordText = null
        onWordSelected?.invoke(null)
        invalidate()
    }

    fun setOcrOverlay(pageIndex: Int, words: List<WordBox>) {
        ocrPageIndex = pageIndex
        ocrOverlayWords = words
        invalidate()
    }

    fun clearOcrOverlay() {
        if (ocrPageIndex >= 0 || ocrOverlayWords.isNotEmpty()) {
            ocrPageIndex = -1
            ocrOverlayWords = emptyList()
            invalidate()
        }
    }

    fun isOcrOverlayActiveOnCurrentPage(): Boolean =
        ocrPageIndex == currentPage && ocrOverlayWords.isNotEmpty()

    private fun clearCache() {
        removeCallbacks(crispPassRunnable)
        removeCallbacks(adjacentPrefetchRunnable)
        renderGeneration++
        regionGeneration++
        renderTasks.values.forEach { it.cancel(false) }
        renderTasks.clear()
        val toRecycle = bmpCache.values.toList()
        bmpCache.clear()
        regionTileValidation.clear()
        lastDrawState.clear()
        cacheBytes = 0L
        pendingKeys.clear()
        toRecycle.forEach { if (!it.isRecycled) it.recycle() }
    }

    private fun cancelObsoleteRegionRequests() {
        regionGeneration++
        val obsoleteKeys = renderTasks.keys.filter { it.startsWith("region_") }
        obsoleteKeys.forEach { key ->
            renderTasks.remove(key)?.cancel(false)
            pendingKeys.remove(key)
        }
    }

    override fun onDetachedFromWindow() {
        clearCache()
        layoutRequestId++
        layoutTask?.cancel(false)
        executor.shutdown()
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (executor.isShutdown) executor = newRenderExecutor()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (selectedWordRects.isNotEmpty()) {
            val first = selectedWordRects.first()
            val last = selectedWordRects.last()
            val startCenterX = first.left * scaleFactor + panX - 12f
            val startCenterY = first.bottom * scaleFactor + panY + 20f
            val endCenterX = last.right * scaleFactor + panX + 12f
            val endCenterY = last.bottom * scaleFactor + panY + 20f

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val hitRadius = 64f
                    draggingHandle = when {
                        hypot((event.x - startCenterX).toDouble(), (event.y - startCenterY).toDouble()) <= hitRadius -> 1
                        hypot((event.x - endCenterX).toDouble(), (event.y - endCenterY).toDouble()) <= hitRadius -> 2
                        else -> 0
                    }
                    if (draggingHandle != 0) return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (draggingHandle != 0) {
                        val pageRect = if (mode != "prose") singlePageRect else proseSlots.getOrNull(selPageIndex)
                        if (pageRect != null && pageRect.width() > 0f && pageRect.height() > 0f) {
                            val sceneX = (event.x - panX) / scaleFactor
                            val sceneY = ((event.y - 34f) - panY) / scaleFactor
                            val normX = ((sceneX - pageRect.left) / pageRect.width()).coerceIn(0f, 1f)
                            val normY = ((sceneY - pageRect.top) / pageRect.height()).coerceIn(0f, 1f)
                            val nearest = findNearestWordIndex(selPageWords, normX, normY, maxRadius = 0.25f)
                            if (nearest >= 0) {
                                if (draggingHandle == 1 && nearest != selStartWordIdx) {
                                    selStartWordIdx = nearest
                                    updateSelectionFromRange()
                                } else if (draggingHandle == 2 && nearest != selEndWordIdx) {
                                    selEndWordIdx = nearest
                                    updateSelectionFromRange()
                                }
                            }
                        }
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (draggingHandle != 0) {
                        draggingHandle = 0
                        return true
                    }
                }
            }
        }

        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }
}
