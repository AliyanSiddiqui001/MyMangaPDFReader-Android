package com.aliyan.mangapdfreader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

class SnipOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onSnipConfirmed: ((Bitmap) -> Unit)? = null
    var onSnipCancelled: (() -> Unit)? = null

    private var frozenBitmap: Bitmap? = null
    private val cropRect = RectF()
    private val dimPaint = Paint().apply { color = Color.argb(145, 0, 0, 0) }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0078D4")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val btnBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0078D4")
    }
    private val cancelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#333337")
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 36f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private var activeHandle = 0 // 0=none, 1=TL, 2=TR, 3=BL, 4=BR, 5=move
    private var lastX = 0f
    private var lastY = 0f
    private val defineBtnRect = RectF()
    private val cancelBtnRect = RectF()

    fun startSnip(screenBitmap: Bitmap) {
        releaseFrozenBitmap()
        frozenBitmap = screenBitmap
        val cx = screenBitmap.width / 2f
        val cy = screenBitmap.height / 2f
        val hw = screenBitmap.width * 0.32f
        val hh = screenBitmap.height * 0.16f
        cropRect.set(cx - hw, cy - hh, cx + hw, cy + hh)
        visibility = VISIBLE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val bmp = frozenBitmap ?: return
        canvas.drawBitmap(bmp, 0f, 0f, null)

        // Dim outside cropRect
        canvas.drawRect(0f, 0f, width.toFloat(), cropRect.top, dimPaint)
        canvas.drawRect(0f, cropRect.bottom, width.toFloat(), height.toFloat(), dimPaint)
        canvas.drawRect(0f, cropRect.top, cropRect.left, cropRect.bottom, dimPaint)
        canvas.drawRect(cropRect.right, cropRect.top, width.toFloat(), cropRect.bottom, dimPaint)

        canvas.drawRect(cropRect, borderPaint)

        // Corner handles
        val r = 16f
        canvas.drawCircle(cropRect.left, cropRect.top, r, handlePaint)
        canvas.drawCircle(cropRect.right, cropRect.top, r, handlePaint)
        canvas.drawCircle(cropRect.left, cropRect.bottom, r, handlePaint)
        canvas.drawCircle(cropRect.right, cropRect.bottom, r, handlePaint)

        // Floating Cancel & Define (AI) buttons below crop box
        val btnW = 240f
        val btnH = 84f
        val topY = if (cropRect.bottom + btnH + 30f < height) cropRect.bottom + 20f else (cropRect.top - btnH - 20f).coerceAtLeast(20f)
        val midX = width / 2f

        cancelBtnRect.set(midX - btnW - 12f, topY, midX - 12f, topY + btnH)
        defineBtnRect.set(midX + 12f, topY, midX + btnW + 12f, topY + btnH)

        canvas.drawRoundRect(cancelBtnRect, 16f, 16f, cancelBgPaint)
        canvas.drawRoundRect(defineBtnRect, 16f, 16f, btnBgPaint)

        val textOffset = (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText("Cancel", cancelBtnRect.centerX(), cancelBtnRect.centerY() - textOffset, textPaint)
        canvas.drawText("Define (AI)", defineBtnRect.centerX(), defineBtnRect.centerY() - textOffset, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                if (cancelBtnRect.contains(x, y)) {
                    closeOverlay()
                    onSnipCancelled?.invoke()
                    return true
                }
                if (defineBtnRect.contains(x, y)) {
                    confirmCrop()
                    return true
                }
                val hit = 55f
                activeHandle = when {
                    dist(x, y, cropRect.left, cropRect.top) < hit -> 1
                    dist(x, y, cropRect.right, cropRect.top) < hit -> 2
                    dist(x, y, cropRect.left, cropRect.bottom) < hit -> 3
                    dist(x, y, cropRect.right, cropRect.bottom) < hit -> 4
                    cropRect.contains(x, y) -> 5
                    else -> 0
                }
                lastX = x
                lastY = y
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = x - lastX
                val dy = y - lastY
                val minSize = 80f
                when (activeHandle) {
                    1 -> {
                        cropRect.left = (cropRect.left + dx).coerceIn(0f, cropRect.right - minSize)
                        cropRect.top = (cropRect.top + dy).coerceIn(0f, cropRect.bottom - minSize)
                    }
                    2 -> {
                        cropRect.right = (cropRect.right + dx).coerceIn(cropRect.left + minSize, width.toFloat())
                        cropRect.top = (cropRect.top + dy).coerceIn(0f, cropRect.bottom - minSize)
                    }
                    3 -> {
                        cropRect.left = (cropRect.left + dx).coerceIn(0f, cropRect.right - minSize)
                        cropRect.bottom = (cropRect.bottom + dy).coerceIn(cropRect.top + minSize, height.toFloat())
                    }
                    4 -> {
                        cropRect.right = (cropRect.right + dx).coerceIn(cropRect.left + minSize, width.toFloat())
                        cropRect.bottom = (cropRect.bottom + dy).coerceIn(cropRect.top + minSize, height.toFloat())
                    }
                    5 -> {
                        val ndx = dx.coerceIn(-cropRect.left, width.toFloat() - cropRect.right)
                        val ndy = dy.coerceIn(-cropRect.top, height.toFloat() - cropRect.bottom)
                        cropRect.offset(ndx, ndy)
                    }
                }
                lastX = x
                lastY = y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> activeHandle = 0
        }
        return true
    }

    private fun confirmCrop() {
        val bmp = frozenBitmap ?: return
        val src = Rect(
            cropRect.left.toInt().coerceIn(0, bmp.width - 1),
            cropRect.top.toInt().coerceIn(0, bmp.height - 1),
            cropRect.right.toInt().coerceIn(1, bmp.width),
            cropRect.bottom.toInt().coerceIn(1, bmp.height)
        )
        if (src.width() >= 10 && src.height() >= 10) {
            val cropped = Bitmap.createBitmap(bmp, src.left, src.top, src.width(), src.height())
            frozenBitmap = null
            visibility = GONE
            if (bmp !== cropped && !bmp.isRecycled) bmp.recycle()
            val callback = onSnipConfirmed
            if (callback != null) callback(cropped) else cropped.recycle()
        } else {
            closeOverlay()
        }
    }

    private fun closeOverlay() {
        visibility = GONE
        releaseFrozenBitmap()
    }

    private fun releaseFrozenBitmap() {
        frozenBitmap?.let { if (!it.isRecycled) it.recycle() }
        frozenBitmap = null
    }

    override fun onDetachedFromWindow() {
        releaseFrozenBitmap()
        super.onDetachedFromWindow()
    }

    private fun dist(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        return Math.hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat()
    }
}
