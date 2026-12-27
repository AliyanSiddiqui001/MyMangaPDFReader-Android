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
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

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
    var onCenterTapped: (() -> Unit)? = null

    // Keep this executor alive for the lifetime of the View. A View can be
    // detached and attached again; shutting this executor down on detach
    // would make all later rendering and text-selection requests fail.
    private val executor = Executors.newSingleThreadExecutor()

    // Full-page bitmaps are previews/base layers. Zoom tiles are rendered
    // separately for the visible part of a page at the current screen resolution.
    private val bmpCache = LinkedHashMap<String, Bitmap>(8, 0.75f, true)
    private val pendingKeys = mutableSetOf<String>()
    private val tileCache = LinkedHashMap<String, Bitmap>(8, 0.75f, true)
    private val pendingTileKeys = mutableSetOf<String>()
    private var cacheGeneration = 0

    private var singlePageRect = RectF()
    private val proseSlots = mutableListOf<RectF>()
    private var proseTotalHeight = 0f
    private var scaleFactor = 1f
    private var crispZoomScale = 1f
    private var panX = 0f
    private var panY = 0f
    private var isZoomed250 = false
    private var crispPassReady = false

    // Xodo-style multi-word selection state.
    private var selPageIndex: Int = -1
    private var selPageWords: List<WordBox> = emptyList()
    private var selStartWordIdx: Int = -1
    private var selEndWordIdx: Int = -1
    private val selectedWordRects = mutableListOf<RectF>()
    private var selectedWordText: String? = null
    private var draggingHandle: Int = 0 // 0=none, 1=start handle, 2=end handle

    private val crispPassRunnable = Runnable {
        crispZoomScale = scaleFactor
        crispPassReady = true
        invalidate()
    }

    private val crispPaint = Paint().apply {
        isFilterBitmap = false
    }
    private val previewPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val slotPaint = Paint().apply {
        color = Color.parseColor("#1C1C1E")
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

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (draggingHandle != 0) return false

                val previousScale = scaleFactor
                scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(1f, 8f)
                val ratio = scaleFactor / previousScale

                panX = detector.focusX - (detector.focusX - panX) * ratio
                panY = detector.focusY - (detector.focusY - panY) * ratio

                clampPan()
                crispPassReady = false
                scheduleCrispLanczosPass()
                invalidate()
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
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
                    val ratio = target / scaleFactor
                    scaleFactor = target

                    // Lock horizontally to the exact middle of the picture.
                    val pageCenterX = if (
                        mode != "prose" && singlePageRect.width() > 0f
                    ) {
                        singlePageRect.centerX()
                    } else {
                        width / 2f
                    }

                    panX = (width / 2f) - pageCenterX * scaleFactor
                    panY = e.y - (e.y - panY) * ratio
                    isZoomed250 = true
                } else {
                    resetZoomAndPan()
                }

                clampPan()
                crispZoomScale = scaleFactor
                crispPassReady = true
                invalidate()
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distX: Float,
                distY: Float
            ): Boolean {
                if (draggingHandle != 0) return true

                if (mode != "prose" && scaleFactor <= 1.05f) {
                    return true
                }

                panX -= distX
                panY -= distY
                clampPan()

                if (mode == "prose") {
                    updateCurrentProsePageFromScroll()
                }

                if (scaleFactor > 1.05f) {
                    crispPassReady = false
                    scheduleCrispLanczosPass()
                }

                invalidate()
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velX: Float,
                velY: Float
            ): Boolean {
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
        }
    )

    private fun scheduleCrispLanczosPass() {
        removeCallbacks(crispPassRunnable)
        postDelayed(crispPassRunnable, 120L)
    }

    fun onDocumentLoaded() {
        clearCache()
        clearSelection()
        currentPage = 0
        resetZoomAndPan()
        updateCanvasBackground()
        rebuildLayout()
    }

    fun setReadingMode(newMode: String) {
        if (mode == newMode) return
        mode = newMode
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

        currentPage = targetIndex.coerceIn(0, total - 1)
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
            proseSlots.clear()
            val slotW = width * 0.94f
            val left = (width - slotW) / 2f
            var y = 16f
            val gap = 28f

            for (i in 0 until total) {
                val aspect = eng.getPageAspectRatio(i)
                val slotH = slotW / aspect
                proseSlots.add(RectF(left, y, left + slotW, y + slotH))
                y += slotH + gap
            }

            proseTotalHeight = y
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
            val visibleTop = (-panY) / scaleFactor - height
            val visibleBottom = (-panY + height) / scaleFactor + height

            for (i in proseSlots.indices) {
                val pageRect = proseSlots[i]
                if (pageRect.bottom >= visibleTop && pageRect.top <= visibleBottom) {
                    drawPageInRect(canvas, i, pageRect, activeTheme)
                }
            }
        }

        for (rect in selectedWordRects) {
            canvas.drawRoundRect(rect, 4f, 4f, selFillPaint)
        }

        canvas.restore()
        drawSelectionHandles(canvas)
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

    private fun drawTeardropHandle(
        canvas: Canvas,
        tipX: Float,
        tipY: Float,
        isStart: Boolean
    ) {
        val radius = 18f
        val centerX = if (isStart) tipX - radius * 0.7f else tipX + radius * 0.7f
        val centerY = tipY + radius * 1.15f

        val path = Path().apply {
            moveTo(tipX, tipY)
            lineTo(centerX + radius * 0.85f, centerY - radius * 0.35f)
            lineTo(centerX - radius * 0.85f, centerY - radius * 0.35f)
            close()
        }

        canvas.drawPath(path, selHandlePaint)
        canvas.drawCircle(centerX, centerY, radius, selHandlePaint)
        canvas.drawCircle(centerX, centerY, radius, selHandleStrokePaint)
    }

    private fun drawPageInRect(
        canvas: Canvas,
        pageIndex: Int,
        dest: RectF,
        theme: String
    ) {
        val exactPhysW = (dest.width() * crispZoomScale)
            .roundToInt()
            .coerceIn(64, 3600)
        val targetKey = "${pageIndex}_${exactPhysW}_$theme"
        val exactBitmap = bmpCache[targetKey]

        if (exactBitmap != null && !exactBitmap.isRecycled) {
            val activePaint = if (crispZoomScale == scaleFactor) crispPaint else previewPaint
            canvas.drawBitmap(exactBitmap, null, dest, activePaint)
        } else {
            val fallbackBitmap = bmpCache.entries.lastOrNull { (key, bitmap) ->
                key.startsWith("${pageIndex}_") &&
                    key.endsWith("_$theme") &&
                    !bitmap.isRecycled
            }?.value

            if (fallbackBitmap != null) {
                canvas.drawBitmap(fallbackBitmap, null, dest, previewPaint)
            } else {
                canvas.drawRect(dest, slotPaint)
            }

            requestBitmapAsync(pageIndex, exactPhysW, theme, targetKey)
        }

        if (scaleFactor > 1.05f && crispPassReady) {
            drawVisibleZoomTile(canvas, pageIndex, dest, theme)
        }

        if (mode != "prose" && pageIndex == currentPage) {
            prefetchAdjacentPages(theme)
        }
    }

    /**
     * Draws a high-resolution tile over the full-page preview. The tile covers
     * only the part of the page currently visible on screen.
     */
    private fun drawVisibleZoomTile(
        canvas: Canvas,
        pageIndex: Int,
        pageRect: RectF,
        theme: String
    ) {
        val sceneViewport = RectF(
            -panX / scaleFactor,
            -panY / scaleFactor,
            (width - panX) / scaleFactor,
            (height - panY) / scaleFactor
        )
        val visibleRect = RectF(pageRect)

        if (!visibleRect.intersect(sceneViewport)) return
        if (visibleRect.width() <= 1f || visibleRect.height() <= 1f) return

        val leftNorm = ((visibleRect.left - pageRect.left) / pageRect.width())
            .coerceIn(0f, 1f)
        val topNorm = ((visibleRect.top - pageRect.top) / pageRect.height())
            .coerceIn(0f, 1f)
        val rightNorm = ((visibleRect.right - pageRect.left) / pageRect.width())
            .coerceIn(0f, 1f)
        val bottomNorm = ((visibleRect.bottom - pageRect.top) / pageRect.height())
            .coerceIn(0f, 1f)

        // Quantize crop coordinates to avoid creating a new cache entry for
        // insignificant sub-pixel movements during a gesture.
        val qLeft = (leftNorm * 1000f).roundToInt().coerceIn(0, 999)
        val qTop = (topNorm * 1000f).roundToInt().coerceIn(0, 999)
        val qRight = (rightNorm * 1000f).roundToInt().coerceIn(qLeft + 1, 1000)
        val qBottom = (bottomNorm * 1000f).roundToInt().coerceIn(qTop + 1, 1000)

        val normalizedRegion = RectF(
            qLeft / 1000f,
            qTop / 1000f,
            qRight / 1000f,
            qBottom / 1000f
        )

        // Preserve the visible region's aspect ratio when applying the
        // maximum tile dimension. Independent width/height caps would distort it.
        val rawWidth = (visibleRect.width() * scaleFactor).roundToInt().coerceAtLeast(1)
        val rawHeight = (visibleRect.height() * scaleFactor).roundToInt().coerceAtLeast(1)
        val dimensionScale = minOf(
            1f,
            4096f / rawWidth.toFloat(),
            4096f / rawHeight.toFloat()
        )
        val requestedWidth = (rawWidth * dimensionScale).roundToInt().coerceAtLeast(64)
        val requestedHeight = (rawHeight * dimensionScale).roundToInt().coerceAtLeast(64)

        val tileKey = buildTileKey(
            pageIndex,
            normalizedRegion,
            requestedWidth,
            requestedHeight,
            theme
        )
        val tileBitmap = tileCache[tileKey]

        if (tileBitmap != null && !tileBitmap.isRecycled) {
            // Draw the quantized crop region, matching the crop sent to MuPDF.
            val tileDest = RectF(
                pageRect.left + normalizedRegion.left * pageRect.width(),
                pageRect.top + normalizedRegion.top * pageRect.height(),
                pageRect.left + normalizedRegion.right * pageRect.width(),
                pageRect.top + normalizedRegion.bottom * pageRect.height()
            )
            canvas.drawBitmap(tileBitmap, null, tileDest, crispPaint)
        } else {
            requestZoomTileAsync(
                pageIndex,
                normalizedRegion,
                requestedWidth,
                requestedHeight,
                theme,
                tileKey
            )
        }
    }

    private fun buildTileKey(
        pageIndex: Int,
        region: RectF,
        targetWidth: Int,
        targetHeight: Int,
        theme: String
    ): String {
        return "tile_${pageIndex}_" +
            "${(region.left * 1000f).roundToInt()}_" +
            "${(region.top * 1000f).roundToInt()}_" +
            "${(region.right * 1000f).roundToInt()}_" +
            "${(region.bottom * 1000f).roundToInt()}_" +
            "${targetWidth}_${targetHeight}_${theme}"
    }

    private fun requestZoomTileAsync(
        pageIndex: Int,
        region: RectF,
        targetWidth: Int,
        targetHeight: Int,
        theme: String,
        key: String
    ) {
        if (tileCache.containsKey(key) || !pendingTileKeys.add(key)) return

        val eng = engine ?: run {
            pendingTileKeys.remove(key)
            return
        }
        val requestGeneration = cacheGeneration
        val regionCopy = RectF(region)

        executor.execute {
            val bitmap = try {
                eng.renderPageRegionBitmap(
                    pageIndex,
                    regionCopy,
                    targetWidth,
                    targetHeight,
                    theme
                )
            } catch (_: Exception) {
                null
            }

            post {
                pendingTileKeys.remove(key)

                if (requestGeneration != cacheGeneration) {
                    if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
                    return@post
                }

                if (bitmap != null && !bitmap.isRecycled) {
                    while (tileCache.size >= 5) {
                        val eldestKey = tileCache.keys.firstOrNull() ?: break
                        val evicted = tileCache.remove(eldestKey)
                        if (evicted != null && !evicted.isRecycled) {
                            evicted.recycle()
                        }
                    }

                    tileCache[key] = bitmap
                    invalidate()
                }
            }
        }
    }

    private fun prefetchAdjacentPages(theme: String) {
        val eng = engine ?: return
        val total = eng.pageCount
        val neighbors = listOf(currentPage + 1, currentPage - 1)

        for (adjacentPage in neighbors) {
            if (adjacentPage !in 0 until total) continue

            val aspect = eng.getPageAspectRatio(adjacentPage)
            val viewWidth = width * 0.98f
            val viewHeight = height * 0.98f
            val fitWidth = if (viewWidth / viewHeight < aspect) {
                viewWidth
            } else {
                viewHeight * aspect
            }

            val physicalWidth = fitWidth.roundToInt().coerceIn(64, 3600)
            val key = "${adjacentPage}_${physicalWidth}_$theme"

            if (!bmpCache.containsKey(key) && !pendingKeys.contains(key)) {
                requestBitmapAsync(adjacentPage, physicalWidth, theme, key)
            }
        }
    }

    private fun requestBitmapAsync(
        pageIndex: Int,
        requestedWidth: Int,
        theme: String,
        key: String
    ) {
        if (!pendingKeys.add(key)) return

        val eng = engine ?: run {
            pendingKeys.remove(key)
            return
        }
        val requestGeneration = cacheGeneration

        executor.execute {
            val bitmap = try {
                eng.renderPageBitmap(pageIndex, requestedWidth, theme)
            } catch (_: Exception) {
                null
            }

            post {
                pendingKeys.remove(key)

                if (requestGeneration != cacheGeneration) {
                    if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
                    return@post
                }

                if (bitmap != null && !bitmap.isRecycled) {
                    while (bmpCache.size >= 6) {
                        val eldestKey = bmpCache.keys.firstOrNull() ?: break
                        val evicted = bmpCache.remove(eldestKey)
                        if (evicted != null && !evicted.isRecycled) {
                            evicted.recycle()
                        }
                    }

                    bmpCache[key] = bitmap
                    invalidate()
                }
            }
        }
    }

    private fun findNearestWordIndex(
        words: List<WordBox>,
        normX: Float,
        normY: Float,
        maxRadius: Float
    ): Int {
        var bestIndex = -1
        var bestDistance = maxRadius

        for (i in words.indices) {
            val rect = words[i].rect
            val dx = when {
                normX < rect.left -> rect.left - normX
                normX > rect.right -> normX - rect.right
                else -> 0f
            }
            val dy = when {
                normY < rect.top -> rect.top - normY
                normY > rect.bottom -> normY - rect.bottom
                else -> 0f
            }
            val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()

            if (distance <= bestDistance) {
                bestDistance = distance
                bestIndex = i
            }
        }

        return bestIndex
    }

    private fun handleLongPressWord(touchX: Float, touchY: Float) {
        val eng = engine ?: return

        val sceneX = (touchX - panX) / scaleFactor
        val sceneY = (touchY - panY) / scaleFactor

        val targetPage = if (mode != "prose") {
            currentPage
        } else {
            proseSlots.indexOfFirst { it.contains(sceneX, sceneY) }
                .takeIf { it >= 0 } ?: return
        }

        val pageRect = if (mode != "prose") {
            RectF(singlePageRect)
        } else {
            RectF(proseSlots[targetPage])
        }

        if (!pageRect.contains(sceneX, sceneY)) return

        val normX = (sceneX - pageRect.left) / pageRect.width()
        val normY = (sceneY - pageRect.top) / pageRect.height()

        executor.execute {
            val words = eng.getNormalizedWords(targetPage)
            val hitIndex = findNearestWordIndex(
                words,
                normX,
                normY,
                maxRadius = 0.045f
            )

            post {
                if (hitIndex >= 0) {
                    selPageIndex = targetPage
                    selPageWords = words
                    selStartWordIdx = hitIndex
                    selEndWordIdx = hitIndex
                    updateSelectionFromRange()
                }
            }
        }
    }

    private fun updateSelectionFromRange() {
        selectedWordRects.clear()

        if (
            selPageIndex < 0 ||
            selPageWords.isEmpty() ||
            selStartWordIdx !in selPageWords.indices ||
            selEndWordIdx !in selPageWords.indices
        ) {
            selectedWordText = null
            onWordSelected?.invoke(null)
            invalidate()
            return
        }

        val pageRect = if (mode != "prose") {
            singlePageRect
        } else {
            proseSlots.getOrNull(selPageIndex) ?: return
        }

        val fromIndex = minOf(selStartWordIdx, selEndWordIdx)
        val toIndex = maxOf(selStartWordIdx, selEndWordIdx)
        val textBuilder = StringBuilder()

        for (i in fromIndex..toIndex) {
            val wordBox = selPageWords[i]

            selectedWordRects.add(
                RectF(
                    pageRect.left + wordBox.rect.left * pageRect.width() - 2f,
                    pageRect.top + wordBox.rect.top * pageRect.height() - 2f,
                    pageRect.left + wordBox.rect.right * pageRect.width() + 2f,
                    pageRect.top + wordBox.rect.bottom * pageRect.height() + 2f
                )
            )

            if (textBuilder.isNotEmpty()) textBuilder.append(' ')
            textBuilder.append(wordBox.text)
        }

        selectedWordText = textBuilder.toString()
        onWordSelected?.invoke(selectedWordText)
        invalidate()
    }

    private fun updateCurrentProsePageFromScroll() {
        val centerSceneY = (-panY + height / 2f) / scaleFactor

        for (i in proseSlots.indices) {
            if (centerSceneY in proseSlots[i].top..proseSlots[i].bottom) {
                if (currentPage != i) {
                    currentPage = i
                    onPageChanged?.invoke(currentPage + 1, proseSlots.size)
                }
                break
            }
        }
    }

    private fun clampPan() {
        val contentWidth = width * scaleFactor
        val contentHeight = if (mode == "prose") {
            proseTotalHeight * scaleFactor
        } else {
            height * scaleFactor
        }

        val marginX = width * 0.06f
        val marginY = height * 0.06f

        panX = if (contentWidth <= width) {
            (width - contentWidth) / 2f
        } else {
            panX.coerceIn(width - contentWidth - marginX, marginX)
        }

        panY = if (contentHeight <= height) {
            (height - contentHeight) / 2f
        } else {
            panY.coerceIn(height - contentHeight - marginY, marginY)
        }
    }

    private fun resetZoomAndPan() {
        removeCallbacks(crispPassRunnable)
        scaleFactor = 1f
        crispZoomScale = 1f
        panX = 0f
        panY = 0f
        isZoomed250 = false
        crispPassReady = false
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

    private fun clearCache() {
        removeCallbacks(crispPassRunnable)
        cacheGeneration++

        val fullPageBitmaps = bmpCache.values.toList()
        val zoomTileBitmaps = tileCache.values.toList()

        bmpCache.clear()
        tileCache.clear()
        pendingKeys.clear()
        pendingTileKeys.clear()

        fullPageBitmaps.forEach {
            if (!it.isRecycled) it.recycle()
        }
        zoomTileBitmaps.forEach {
            if (!it.isRecycled) it.recycle()
        }
    }

    override fun onDetachedFromWindow() {
        clearCache()
        super.onDetachedFromWindow()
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
                        hypot(
                            (event.x - startCenterX).toDouble(),
                            (event.y - startCenterY).toDouble()
                        ) <= hitRadius -> 1

                        hypot(
                            (event.x - endCenterX).toDouble(),
                            (event.y - endCenterY).toDouble()
                        ) <= hitRadius -> 2

                        else -> 0
                    }

                    if (draggingHandle != 0) return true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (draggingHandle != 0) {
                        val pageRect = if (mode != "prose") {
                            singlePageRect
                        } else {
                            proseSlots.getOrNull(selPageIndex)
                        }

                        if (
                            pageRect != null &&
                            pageRect.width() > 0f &&
                            pageRect.height() > 0f
                        ) {
                            val sceneX = (event.x - panX) / scaleFactor
                            val sceneY = ((event.y - 34f) - panY) / scaleFactor
                            val normX = (
                                (sceneX - pageRect.left) / pageRect.width()
                            ).coerceIn(0f, 1f)
                            val normY = (
                                (sceneY - pageRect.top) / pageRect.height()
                            ).coerceIn(0f, 1f)

                            val nearest = findNearestWordIndex(
                                selPageWords,
                                normX,
                                normY,
                                maxRadius = 0.25f
                            )

                            if (nearest >= 0) {
                                if (draggingHandle == 1 && nearest != selStartWordIdx) {
                                    selStartWordIdx = nearest
                                    updateSelectionFromRange()
                                } else if (
                                    draggingHandle == 2 &&
                                    nearest != selEndWordIdx
                                ) {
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
