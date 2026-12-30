package dev.feiniumusicgo.ui

import android.content.Context
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.feiniumusicgo.R
import dev.feiniumusicgo.data.LyricTrack
import kotlin.math.abs

internal class PlayerLyricsView(
    context: Context,
    private val baseSize: Float,
    private val advancedAnimations: Boolean = true,
) : FrameLayout(context) {
    var onSeek: (Long) -> Unit = {}
    var onOptions: () -> Unit = {}
    private val car = context.carLayout != null
    private val muted = if (car) 0xAAFFFFFF.toInt() else 0x50FFFFFF
    private val lines = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        overScrollMode = OVER_SCROLL_NEVER
        addView(lines, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }
    private val message = UiKit.text(context, "", 16f, 0xAAFFFFFF.toInt()).apply { gravity = Gravity.CENTER }
    private val timestamp = UiKit.text(context, "", 12f, 0xDDFFFFFF.toInt(), 600).apply {
        val arrow = context.getDrawable(R.drawable.ic_play_arrow)?.mutate()?.apply {
            setBounds(0, 0, dp(15), dp(15))
            setTint(0xDDFFFFFF.toInt())
        }
        setCompoundDrawables(arrow, null, null, null)
        setPadding(dp(6), dp(5), dp(10), dp(5))
        if (car) minHeight = dp(44)
        gravity = Gravity.CENTER
        background = UiKit.clickableBackground(context, 0x1FFFFFFF, 30f)
        setOnClickListener { activeTime?.let { seek(it) } }
    }
    private var track: LyricTrack? = null
    private var timed = false
    private var activeTime: Long? = null
    private var activeIndex = -1
    var fontScale = 1f
        set(value) {
            field = value
            resizeLines()
        }
    private var browsing = false
    private val resumeFollowing = Runnable {
        browsing = false
        centerLine(smooth = true)
    }
    private var needsCenter = false

    init {
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(message, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        addView(timestamp, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL))
        showMessage("正在加载歌词…")
    }

    fun canScrollUp() = scroll.canScrollVertically(-1)

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (activeIndex >= 0) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    removeCallbacks(resumeFollowing)
                    browsing = true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> postDelayed(resumeFollowing, 3500)
            }
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN && !handled) browsing = false
        return handled
    }

    private fun dp(value: Int) = UiKit.dp(context, value)

    fun showMessage(text: String, retry: (() -> Unit)? = null) {
        setTrack(null)
        message.text = text
        message.setOnClickListener { retry?.invoke() }
        message.isClickable = retry != null
        message.isFocusable = retry != null
    }

    fun setTrack(value: LyricTrack?) {
        removeCallbacks(resumeFollowing)
        browsing = false
        track = value
        activeTime = null
        activeIndex = -1
        lines.removeAllViews()
        scroll.scrollTo(0, 0)
        timed = value?.lines?.any { it.timeMs != null } == true
        message.visibility = if (value == null) VISIBLE else GONE
        scroll.visibility = if (value == null) GONE else VISIBLE
        (scroll.layoutParams as LayoutParams).rightMargin = if (timed) dp(if (car) 80 else 66) else 0
        timestamp.visibility = GONE
        if (value == null) return
        val color = if (timed) muted else 0xC0FFFFFF.toInt()
        value.lines.forEach { line ->
            val row = UiKit.text(context, line.text, baseSize * fontScale, color, 400).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setLineSpacing(dp(3).toFloat(), 1f)
                line.timeMs?.let { ms -> setOnClickListener { seek(ms) } }
                setOnLongClickListener {
                    onOptions()
                    true
                }
            }
            lines.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        resizeLines()
    }

    private fun resizeLines() {
        val padding = dp((baseSize * fontScale * 0.38f).toInt())
        for (i in 0 until lines.childCount) {
            val row = lines.getChildAt(i) as TextView
            row.textSize = UiKit.sp(context, baseSize * fontScale)
            row.setPadding(0, padding, 0, padding)
        }
        needsCenter = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scroll.setFadingEdgeLength((h * 0.32f).toInt())
        needsCenter = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val space = if (timed) MeasureSpec.getSize(heightMeasureSpec) / 2 else 0
        lines.setPadding(0, space, 0, space)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (needsCenter) {
            needsCenter = false
            centerLine(smooth = false)
        }
    }

    fun updatePosition(positionMs: Long) {
        val lyrics = track ?: return
        if (!timed) return
        val time = lyrics.activeTime(positionMs)
        if (time == activeTime) return
        val old = activeIndex
        activeTime = time
        activeIndex = if (time == null) -1 else lyrics.lines.indexOfFirst { it.timeMs == time }
        if (old >= 0) styleAround(old, clear = true)
        if (activeIndex >= 0) styleAround(activeIndex, clear = false)
        timestamp.visibility = if (time == null) GONE else VISIBLE
        if (time != null) {
            timestamp.text = formatTime(time)
            timestamp.contentDescription = "定位到 ${timestamp.text}"
        }
        if (!browsing && !needsCenter) centerLine(smooth = old >= 0)
    }

    private fun styleAround(center: Int, clear: Boolean) {
        val lyrics = track ?: return
        for (index in maxOf(0, center - 7)..minOf(lines.childCount - 1, center + 7)) {
            val row = lines.getChildAt(index) as TextView
            val selected = !clear && activeTime != null && lyrics.lines[index].timeMs == activeTime
            row.setTextColor(if (selected) Color.WHITE else muted)
            if (Build.VERSION.SDK_INT >= 31) {
                val distance = abs(index - center)
                val blur = (distance - 1).coerceAtLeast(0) * resources.displayMetrics.density * 0.85f
                row.setRenderEffect(if (clear || selected || blur == 0f) null else
                    RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP))
            }
        }
    }

    private fun centerLine(smooth: Boolean) {
        val row = lines.getChildAt(activeIndex.coerceAtLeast(0)) ?: return
        val target = (row.top + (row.height - scroll.height) / 2).coerceAtLeast(0)
        if (smooth && advancedAnimations && ValueAnimator.areAnimatorsEnabled()) scroll.smoothScrollTo(0, target)
        else scroll.scrollTo(0, target)
    }

    private fun seek(time: Long) {
        removeCallbacks(resumeFollowing)
        browsing = false
        val sameLine = time == activeTime
        onSeek(time)
        updatePosition(time)
        if (sameLine) centerLine(smooth = true)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(resumeFollowing)
        super.onDetachedFromWindow()
    }
}
