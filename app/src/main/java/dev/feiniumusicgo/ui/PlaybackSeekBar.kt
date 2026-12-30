package dev.feiniumusicgo.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

internal class PlaybackSeekBar @JvmOverloads constructor(context: Context, mini: Boolean = false) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var activeColor = 0xFFF93D63.toInt()
    private var inactiveColor = 0xFF4B4457.toInt()
    private var progress = 0f
    private var buffered = 0f
    private var durationMs = 0L
    private val car = context.carLayout != null
    private val trackHeight = UiKit.dp(context, if (!mini) 6 else if (car) 5 else 3).toFloat()
    private var beforeDrag = 0f
    private var dragging = false
    val isDragging get() = dragging
    var onSeek: ((Float, Boolean) -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "播放进度"
        minimumHeight = UiKit.dp(context, 48)
    }

    fun setColors(active: Int, inactive: Int) {
        activeColor = active
        inactiveColor = inactive
        invalidate()
    }

    fun setProgress(positionMs: Long, totalMs: Long, bufferedMs: Long = 0L) {
        durationMs = totalMs.coerceAtLeast(0L)
        if (dragging) return
        val fraction = if (durationMs > 0L) (positionMs.coerceIn(0L, durationMs).toFloat() / durationMs) else 0f
        val loaded = if (durationMs > 0L) bufferedMs.coerceIn(0L, durationMs).toFloat() / durationMs else 0f
        if (abs(fraction - progress) > 0.0005f || abs(loaded - buffered) > 0.0005f) {
            progress = fraction
            buffered = loaded
            invalidate()
        }
    }

    fun reset() {
        progress = 0f
        buffered = 0f
        durationMs = 0L
        dragging = false
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = UiKit.dp(context, 56)
        setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val corner = trackHeight / 2f
        val activeX = width * progress
        paint.color = inactiveColor
        canvas.drawRoundRect(0f, (height - trackHeight) / 2, width.toFloat(), (height + trackHeight) / 2, corner, corner, paint)
        if (buffered > progress) {
            paint.color = UiKit.withAlpha(activeColor, 0.055f)
            canvas.drawRoundRect(0f, height / 2f - corner, width * buffered, height / 2f + corner, corner, corner, paint)
        }
        paint.color = activeColor
        canvas.drawRoundRect(0f, (height - trackHeight) / 2, activeX, (height + trackHeight) / 2, corner, corner, paint)
        if (dragging || (car && durationMs > 0L)) {
            val radius = corner * (if (dragging) 1.8f else 1.5f)
            val edge = if (car) minOf(radius, width / 2f) else 0f
            canvas.drawCircle(activeX.coerceIn(edge, width - edge), height / 2f, radius, paint)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        onSeek?.invoke(progress, true)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                beforeDrag = progress
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                preview(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) preview(event.x)
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    progress = fractionAt(event.x)
                    dragging = false
                    invalidate()
                    performClick()
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    progress = beforeDrag
                    invalidate()
                }
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun fractionAt(x: Float) = (x / width.coerceAtLeast(1)).coerceIn(0f, 1f)

    private fun preview(x: Float) {
        progress = fractionAt(x)
        invalidate()
        onSeek?.invoke(progress, false)
    }
}
