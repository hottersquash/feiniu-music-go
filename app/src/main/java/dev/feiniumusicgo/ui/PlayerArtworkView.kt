package dev.feiniumusicgo.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView

/** The cover and both turntable layers share one coordinate system, with the disc at (0, 0). */
internal class PlayerArtworkView(context: Context, vinyl: Boolean, private val advancedAnimations: Boolean = true) : FrameLayout(context) {
    val cover = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(0xFF403E40.toInt())
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val radius = view.width * (0.064f + 0.436f * fraction)
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
    }
    private val record = Record(context)
    private val arm = Tonearm(context)
    private val spin = ObjectAnimator.ofFloat(cover, ROTATION, 0f, 360f).apply {
        duration = 12_000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
    }
    private var transition: ValueAnimator? = null
    private var visible = false
    private var fraction = if (vinyl) 1f else 0f
    var isVinyl = vinyl
        private set
    var playing = false
        set(value) {
            if (field == value) return
            field = value
            val angle = if (value) 0f else PARKED_ANGLE
            if (visible && isVinyl && advancedAnimations && ValueAnimator.areAnimatorsEnabled()) {
                arm.animate().rotation(angle).setDuration(360L).start()
            } else {
                arm.animate().cancel()
                arm.rotation = angle
            }
            updateSpin()
        }

    init {
        addView(record)
        addView(cover, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        addView(arm)
        arm.rotation = PARKED_ANGLE
        isFocusable = true
        applyShape(fraction)
        updateDescription()
        setOnClickListener {
            isVinyl = !isVinyl
            updateDescription()
            transition?.cancel()
            spin.cancel()
            if (!advancedAnimations || !ValueAnimator.areAnimatorsEnabled()) {
                cover.rotation = 0f
                applyShape(if (isVinyl) 1f else 0f)
                return@setOnClickListener
            }
            val angle = (cover.rotation + 540f) % 360f - 180f
            transition = ValueAnimator.ofFloat(fraction, if (isVinyl) 1f else 0f).apply {
                duration = 300L
                addUpdateListener {
                    cover.rotation = angle * (1f - it.animatedFraction)
                    applyShape(it.animatedValue as Float)
                }
                start()
            }
        }
    }

    private fun updateDescription() {
        contentDescription = if (isVinyl) "黑胶唱片，点击切换为专辑封面" else "专辑封面，点击切换为黑胶唱片"
    }

    private fun applyShape(value: Float) {
        fraction = value
        updateCoverTransform()
        record.alpha = value
        arm.alpha = value
        record.visibility = if (value == 0f) INVISIBLE else VISIBLE
        arm.visibility = record.visibility
        if (value == 1f) updateSpin()
    }

    private fun updateCoverTransform() {
        if (width == 0) return
        val labelScale = 2f * LABEL_RADIUS * tableScale / width
        cover.scaleX = 1f + fraction * (labelScale - 1f)
        cover.scaleY = cover.scaleX
        cover.translationY = fraction * DISC_OFFSET * tableScale
        cover.invalidateOutline()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        arm.pivotX = w / 2f
        arm.pivotY = h / 2f + (DISC_OFFSET + PIVOT_Y) * tableScale
        updateCoverTransform()
    }

    private fun updateSpin() {
        if (visible && playing && isVinyl && fraction == 1f && advancedAnimations && ValueAnimator.areAnimatorsEnabled()) {
            if (spin.isPaused) spin.resume() else if (!spin.isStarted) spin.start()
        } else if (spin.isRunning) {
            spin.pause()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        updateSpin()
    }

    override fun onDetachedFromWindow() {
        visible = false
        transition?.end()
        arm.animate().cancel()
        spin.cancel()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(heightMeasureSpec)
        val side = minOf(MeasureSpec.getSize(widthMeasureSpec), available)
        // Use extra portrait space for the arm without changing the square cover or moving controls.
        val height = minOf(available, (side * TABLE_HEIGHT / TABLE_WIDTH).toInt())
        cover.layoutParams.height = side
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
    }

    private abstract class TableLayer(context: Context) : View(context) {
        protected val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            canvas.translate(width / 2f, height / 2f + DISC_OFFSET * tableScale)
            canvas.scale(tableScale, tableScale)
        }
    }

    private class Record(context: Context) : TableLayer(context) {
        private val rim = RadialGradient(0f, 0f, 255f, intArrayOf(
            0xAA000000.toInt(), 0x36000000, 0x0BFFFFFF, 0x18FFFFFF,
        ), floatArrayOf(0.91f, 0.94f, 0.99f, 1f), Shader.TileMode.CLAMP)
        private val sheen = SweepGradient(0f, 0f, intArrayOf(
            0xFF343436.toInt(), 0xFF151517.toInt(), 0xFF030304.toInt(), 0xFF131315.toInt(),
            0xFF303032.toInt(), 0xFF151517.toInt(), 0xFF030304.toInt(), 0xFF18181A.toInt(), 0xFF343436.toInt(),
        ), null)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            paint.style = Paint.Style.FILL
            paint.alpha = 255
            paint.shader = rim
            canvas.drawCircle(0f, 0f, 255f, paint)
            paint.shader = null
            paint.color = 0xFF050506.toInt()
            canvas.drawCircle(0f, 0f, DISC_RADIUS, paint)
            paint.shader = sheen
            canvas.drawCircle(0f, 0f, DISC_RADIUS - 2f, paint)
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            paint.color = 0x26000000
            val grooveSpacing = (DISC_RADIUS - LABEL_RADIUS) / 11f
            for (i in 1..10) {
                canvas.drawCircle(0f, 0f, LABEL_RADIUS + i * grooveSpacing, paint)
            }
            paint.strokeWidth = 6f
            paint.color = 0x99000000.toInt()
            canvas.drawCircle(0f, 0f, LABEL_RADIUS + 2f, paint)
        }
    }

    private class Tonearm(context: Context) : TableLayer(context) {
        private val shaft = Path().apply {
            moveTo(0f, PIVOT_Y)
            cubicTo(11f, -314f, 22f, -257f, 40f, -228f)
            quadTo(64f, -201f, 98f, -174f)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            paint.style = Paint.Style.FILL
            paint.color = 0x30000000
            canvas.drawCircle(0f, PIVOT_Y, 23f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeWidth = 10f
            paint.color = 0xFFFFFFFF.toInt()
            canvas.drawPath(shaft, paint)
            paint.style = Paint.Style.FILL
            canvas.drawCircle(0f, PIVOT_Y, 13.5f, paint)
            paint.color = 0xFFE0DFDE.toInt()
            canvas.drawCircle(0f, PIVOT_Y, 5f, paint)

            canvas.translate(94f, -177f)
            canvas.rotate(40f)
            paint.color = 0xFF545454.toInt()
            canvas.drawRoundRect(-15f, -1.5f, 0f, 1.5f, 1.5f, 1.5f, paint)
            paint.color = 0xFFFFFFFF.toInt()
            canvas.drawRoundRect(-6f, -8f, 30f, 8f, 2f, 2f, paint)
            canvas.drawRoundRect(25f, -12f, 50f, 12f, 3f, 3f, paint)
            paint.color = 0xFFE6E6E6.toInt()
            canvas.drawRect(32f, -6f, 47f, -4f, paint)
            canvas.drawRect(32f, 4f, 47f, 6f, paint)
        }
    }

    private companion object {
        const val TABLE_WIDTH = 520f
        const val TABLE_HEIGHT = 656f
        const val DISC_OFFSET = (TABLE_HEIGHT - TABLE_WIDTH) / 2f
        const val DISC_RADIUS = 235f
        const val LABEL_RADIUS = DISC_RADIUS * 0.69f
        const val PIVOT_Y = -365f
        const val PARKED_ANGLE = -18f
        val View.tableScale get() = minOf(width / TABLE_WIDTH, height / TABLE_HEIGHT)
    }
}
