package dev.feiniumusicgo.ui

import android.app.Activity
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.feiniumusicgo.R
import dev.feiniumusicgo.data.CoverRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.sin

internal fun formatTime(milliseconds: Long): String {
    val seconds = milliseconds.coerceAtLeast(0L) / 1000L
    return "%d:%02d".format(seconds / 60, seconds % 60)
}

enum class UiButtonStyle { FILLED, TONAL, OUTLINED, TEXT, DANGER }

data class ActionItem(
    val iconRes: Int,
    val label: String,
    val tint: Int? = null,
    val selected: Boolean = false,
    val onClick: () -> Unit,
)

object UiKit {
    private const val PANEL_RADIUS = 24f

    fun panel(context: Context, colors: UiColors) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(context, colors.surfaceContainerHigh, PANEL_RADIUS, colors.outlineVariant, 1f)
    }

    fun dialog(activity: Activity) = Dialog(activity).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(true)
        window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.55f)
        }
    }

    private fun showPanel(activity: Activity, dialog: Dialog, content: View, sheet: Boolean) {
        val metrics = activity.resources.displayMetrics
        val width = minOf(metrics.widthPixels - dp(activity, 32), dp(activity, if (sheet) 480 else 420))
        val maxHeight = (metrics.heightPixels * 0.82f).toInt()
        content.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST),
        )
        dialog.setContentView(content)
        dialog.show()
        dialog.window?.apply {
            setLayout(width, content.measuredHeight.coerceAtMost(maxHeight))
            if (sheet && activity.resources.configuration.screenWidthDp < 600) {
                setGravity(Gravity.BOTTOM)
                attributes = attributes.apply { y = dp(activity, 12) }
            } else setGravity(Gravity.CENTER)
        }
    }

    fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density * (context.carLayout?.scale ?: 1f) + 0.5f).toInt()

    fun dp(context: Context, value: Int): Int = dp(context, value.toFloat())

    internal fun sp(context: Context, value: Float): Float = context.carLayout?.textSizeSp(value) ?: value

    fun mix(top: Int, bottom: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        fun channel(shift: Int): Int {
            val a = (top ushr shift) and 0xFF
            val b = (bottom ushr shift) and 0xFF
            return (b + (a - b) * f + 0.5f).toInt().coerceIn(0, 255)
        }
        return (channel(24) shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    fun withAlpha(color: Int, alpha: Float): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24)

    fun rippleColor(colors: UiColors): Int =
        if (colors.isDark) 0x33FFFFFF else 0x1F000000

    fun text(
        context: Context,
        value: CharSequence,
        sizeSp: Float,
        color: Int,
        weight: Int = 400,
        maxLines: Int = Int.MAX_VALUE,
        ellipsize: TextUtils.TruncateAt? = null,
    ): TextView = TextView(context).apply {
        text = value
        textSize = sp(context, sizeSp)
        setTextColor(color)
        includeFontPadding = false
        typeface = Typeface.create(Typeface.DEFAULT, weight, false)
        this.maxLines = maxLines
        if (ellipsize != null) this.ellipsize = ellipsize
        gravity = Gravity.CENTER_VERTICAL
    }

    fun rounded(
        context: Context,
        color: Int,
        radiusDp: Float,
        strokeColor: Int = 0,
        strokeDp: Float = 0f,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = dp(context, radiusDp).toFloat()
        if (strokeDp > 0f && strokeColor != 0) setStroke(dp(context, strokeDp), strokeColor)
    }

    fun clickableBackground(
        context: Context,
        color: Int,
        radiusDp: Float,
        rippleColor: Int = 0x33FFFFFF,
        strokeColor: Int = 0,
        strokeDp: Float = 0f,
    ): RippleDrawable {
        val content = rounded(context, color, radiusDp, strokeColor, strokeDp)
        val mask = rounded(context, Color.WHITE, radiusDp)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    fun selectableBackground(
        context: Context,
        normalColor: Int,
        selectedColor: Int,
        radiusDp: Float,
        rippleColor: Int,
        strokeColor: Int = 0,
        strokeDp: Float = 0f,
    ): RippleDrawable {
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_activated), rounded(context, selectedColor, radiusDp, strokeColor, strokeDp))
            addState(intArrayOf(android.R.attr.state_selected), rounded(context, selectedColor, radiusDp, strokeColor, strokeDp))
            addState(intArrayOf(), rounded(context, normalColor, radiusDp, strokeColor, strokeDp))
        }
        val mask = rounded(context, Color.WHITE, radiusDp)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), states, mask)
    }

    fun inputBackground(context: Context, colors: UiColors, radiusDp: Float = 14f): StateListDrawable {
        val normal = rounded(context, colors.surfaceContainerLowest, radiusDp, colors.outlineVariant, 1f)
        val focused = rounded(context, colors.surfaceContainerLowest, radiusDp, colors.primary, 2f)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun roundClip(view: View, radiusDp: Float) {
        val radius = dp(view.context, radiusDp).toFloat()
        view.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, radius)
            }
        }
        view.clipToOutline = true
    }

    fun circleClip(view: View) {
        view.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, outline: android.graphics.Outline) {
                outline.setOval(0, 0, v.width, v.height)
            }
        }
        view.clipToOutline = true
    }

    fun iconButton(
        context: Context,
        iconRes: Int,
        description: String,
        tint: Int,
        sizeDp: Int = 44,
        ripple: Int = 0x22000000,
        onClick: () -> Unit,
    ): ImageView {
        val car = context.carLayout != null
        val size = dp(context, if (car) maxOf(48, sizeDp) else sizeDp)
        val icon = dp(context, if (car) 30f else (sizeDp * 0.5f).coerceIn(18f, 26f))
        val inset = ((size - icon) / 2f).toInt()
        return ImageView(context).apply {
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.FIT_CENTER
            imageTintList = ColorStateList.valueOf(tint)
            setPadding(inset, inset, inset, inset)
            background = clickableBackground(context, Color.TRANSPARENT, 999f, ripple)
            contentDescription = description
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(size, size)
        }
    }

    fun button(
        context: Context,
        colors: UiColors,
        label: String,
        style: UiButtonStyle = UiButtonStyle.FILLED,
        iconRes: Int = 0,
        onClick: () -> Unit,
    ): TextView {
        val containerColor = when (style) {
            UiButtonStyle.FILLED -> colors.primary
            UiButtonStyle.TONAL -> colors.secondaryContainer
            UiButtonStyle.OUTLINED -> Color.TRANSPARENT
            UiButtonStyle.TEXT -> Color.TRANSPARENT
            UiButtonStyle.DANGER -> colors.errorContainer
        }
        val foreground = when (style) {
            UiButtonStyle.FILLED -> colors.onPrimary
            UiButtonStyle.TONAL -> colors.onSecondaryContainer
            UiButtonStyle.OUTLINED -> colors.primary
            UiButtonStyle.TEXT -> colors.primary
            UiButtonStyle.DANGER -> colors.onErrorContainer
        }
        val strokeColor = if (style == UiButtonStyle.OUTLINED) colors.outlineVariant else 0
        val strokeDp = if (style == UiButtonStyle.OUTLINED) 1f else 0f
        val tint = ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(withAlpha(foreground, 0.38f), foreground),
        )
        return text(context, label, 14f, foreground, 600, 1, TextUtils.TruncateAt.END).apply {
            setTextColor(tint)
            gravity = Gravity.CENTER
            minHeight = dp(context, 44)
            val padding = dp(context, if (style == UiButtonStyle.TEXT) 12 else 16)
            setPadding(padding, 0, padding, 0)
            background = clickableBackground(
                context,
                containerColor,
                999f,
                rippleColor(colors),
                strokeColor,
                strokeDp,
            )
            isClickable = true
            isFocusable = true
            if (iconRes != 0) {
                val icon = context.getDrawable(iconRes)?.mutate()
                icon?.setBounds(0, 0, dp(context, 18), dp(context, 18))
                setCompoundDrawables(icon, null, null, null)
                compoundDrawablePadding = dp(context, 6)
                compoundDrawableTintList = tint
            }
            setOnClickListener { onClick() }
        }
    }

    fun chip(
        context: Context,
        colors: UiColors,
        label: String,
        selected: Boolean,
        onClick: () -> Unit,
    ): TextView = text(
        context,
        label,
        13f,
        if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
        if (selected) 600 else 400,
        1,
        TextUtils.TruncateAt.END,
    ).apply {
        gravity = Gravity.CENTER
        setPadding(dp(context, 14), dp(context, 8), dp(context, 14), dp(context, 8))
        background = selectableBackground(
            context,
            colors.surfaceContainerHigh,
            colors.secondaryContainer,
            999f,
            rippleColor(colors),
            if (selected) 0 else colors.outlineVariant,
            if (selected) 0f else 1f,
        )
        isActivated = selected
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    fun input(
        context: Context,
        colors: UiColors,
        hint: String,
        value: String = "",
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        onDone: (() -> Unit)? = null,
    ): EditText = EditText(context).apply {
        this.hint = hint
        setText(value)
        textSize = sp(context, 15f)
        setTextColor(colors.onSurface)
        setHintTextColor(colors.onSurfaceVariant)
        isSingleLine = true
        // Setting singleLine resets the transformation, including masking on credential fields.
        this.inputType = inputType
        isSaveEnabled = false
        background = inputBackground(context, colors)
        setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
        if (onDone != null) {
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE ||
                    actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                    actionId == android.view.inputmethod.EditorInfo.IME_ACTION_GO
                ) {
                    onDone()
                    true
                } else false
            }
        }
    }

    fun divider(context: Context, color: Int): View = View(context).apply {
        setBackgroundColor(color)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1))
    }

    fun spacer(context: Context, heightDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(context, heightDp))
    }

    fun horizontalScroll(context: Context): android.widget.HorizontalScrollView =
        android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }

    fun progressBar(context: Context, color: Int): android.widget.ProgressBar =
        android.widget.ProgressBar(context).apply {
            indeterminateTintList = ColorStateList.valueOf(color)
        }

    fun sectionHeader(
        context: Context,
        colors: UiColors,
        title: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            text(context, title, 20f, colors.onSurface, 700, 1, TextUtils.TruncateAt.END),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (actionLabel != null && onAction != null) {
            val action = button(context, colors, actionLabel, UiButtonStyle.TEXT, onClick = onAction)
            addView(action, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    fun showActionSheet(
        activity: Activity,
        colors: UiColors,
        title: String,
        subtitle: String = "",
        actions: List<ActionItem>,
    ) {
        val dialog = dialog(activity)
        val content = panel(activity, colors).apply {
            setPadding(dp(activity, 20), dp(activity, 18), dp(activity, 20), dp(activity, 14))
        }
        content.addView(text(activity, title, 20f, colors.onSurface, 600, 2, TextUtils.TruncateAt.END))
        if (subtitle.isNotBlank()) {
            content.addView(text(activity, subtitle, 13f, colors.onSurfaceVariant, 400, 3, TextUtils.TruncateAt.END).apply {
                setPadding(0, dp(activity, 4), 0, dp(activity, 8))
            })
        }
        val scroll = ScrollView(activity).apply {
            isFillViewport = false
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                actions.forEach { action ->
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(activity, 52)
                        setPadding(dp(activity, 10), 0, dp(activity, 10), 0)
                        background = clickableBackground(
                            activity,
                            if (action.selected) colors.secondaryContainer else Color.TRANSPARENT,
                            14f,
                            rippleColor(colors),
                        )
                        isClickable = true
                        isFocusable = true
                        contentDescription = action.label
                        setOnClickListener {
                            dialog.dismiss()
                            action.onClick()
                        }
                    }
                    if (action.iconRes != 0) {
                        val icon = ImageView(activity).apply {
                            setImageResource(action.iconRes)
                            imageTintList = ColorStateList.valueOf(
                                action.tint ?: if (action.selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                            )
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                        row.addView(icon, LinearLayout.LayoutParams(dp(activity, 22), dp(activity, 22)).apply {
                            rightMargin = dp(activity, 14)
                        })
                    }
                    row.addView(
                        text(
                            activity,
                            action.label,
                            15f,
                            action.tint ?: if (action.selected) colors.onSecondaryContainer else colors.onSurface,
                            if (action.selected) 600 else 400,
                        ),
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                    )
                    if (action.selected) {
                        val check = ImageView(activity).apply {
                            setImageResource(R.drawable.ic_check)
                            imageTintList = ColorStateList.valueOf(colors.onSecondaryContainer)
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                        row.addView(check, LinearLayout.LayoutParams(dp(activity, 20), dp(activity, 20)).apply {
                            leftMargin = dp(activity, 8)
                        })
                    }
                    addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(activity, 2)
                    })
                }
            })
        }
        content.addView(scroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(activity, 8) })
        showPanel(activity, dialog, content, sheet = true)
    }

    fun showChoiceSheet(
        activity: Activity,
        colors: UiColors,
        title: String,
        options: List<Pair<String, Boolean>>,
        onPick: (Int) -> Unit,
    ) {
        showActionSheet(
            activity,
            colors,
            title,
            actions = options.mapIndexed { index, (label, selected) ->
                ActionItem(
                    iconRes = 0,
                    label = label,
                    selected = selected,
                    onClick = { onPick(index) },
                )
            },
        )
    }

    fun showInputDialog(
        activity: Activity,
        colors: UiColors,
        title: String,
        initial: String,
        hint: String,
        positive: String,
        onConfirm: (String) -> Unit,
    ) {
        val input = input(activity, colors, hint, initial)
        showPrompt(activity, colors, title, input, positive, false, validate = {
            val valid = input.text.isNotBlank()
            if (!valid) input.error = "不能为空"
            valid
        }) { onConfirm(input.text.toString().trim()) }
    }

    fun showConfirmDialog(
        activity: Activity,
        colors: UiColors,
        title: String,
        message: String,
        positive: String,
        destructive: Boolean = true,
        onConfirm: () -> Unit,
    ) {
        val body = text(activity, message, 14f, colors.onSurfaceVariant).apply {
            setLineSpacing(dp(activity, 3).toFloat(), 1f)
        }
        showPrompt(activity, colors, title, body, positive, destructive, onConfirm = onConfirm)
    }

    private fun showPrompt(
        activity: Activity,
        colors: UiColors,
        title: String,
        body: View,
        positive: String,
        destructive: Boolean,
        validate: () -> Boolean = { true },
        onConfirm: () -> Unit,
    ) {
        val dialog = dialog(activity)
        val content = panel(activity, colors).apply {
            setPadding(dp(activity, 20), dp(activity, 18), dp(activity, 20), dp(activity, 16))
            addView(text(activity, title, 20f, colors.onSurface, 600))
            addView(body, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(activity, 14) })
        }
        val buttons = LinearLayout(activity).apply {
            gravity = Gravity.END
            addView(button(activity, colors, "取消", UiButtonStyle.TEXT) { dialog.dismiss() },
                LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(activity, 8) })
            val style = if (destructive) UiButtonStyle.DANGER else UiButtonStyle.FILLED
            addView(button(activity, colors, positive, style) {
                if (validate()) {
                    dialog.dismiss()
                    onConfirm()
                }
            })
        }
        content.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(activity, 16) })
        showPanel(activity, dialog, ScrollView(activity).apply { addView(content) }, sheet = false)
    }
}

/** Load only thumbnails that reach the viewport. Off-screen rows retain no bitmap. */
internal class ListCoverView(context: Context) : ImageView(context) {
    private var request: (() -> Unit)? = null
    private var visibleCover = false
    private val rect = android.graphics.Rect()
    private val loadVisible = Runnable {
        if (isAttachedToWindow && getLocalVisibleRect(rect)) request?.invoke()
    }
    private val scroll = android.view.ViewTreeObserver.OnScrollChangedListener { updateVisibility() }

    fun bind(load: () -> Unit) {
        request = load
        if (isAttachedToWindow) updateVisibility()
    }

    private fun updateVisibility() {
        val visible = getLocalVisibleRect(rect)
        if (visibleCover == visible) return
        visibleCover = visible
        if (visible) postDelayed(loadVisible, 70) else release()
    }

    private fun release() {
        removeCallbacks(loadVisible)
        (getTag(R.id.cover_job) as? Job)?.cancel()
        setTag(R.id.cover_job, null)
        visibleCover = false
        setImageDrawable(null)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnScrollChangedListener(scroll)
        post { if (isAttachedToWindow) updateVisibility() }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) updateVisibility()
    }

    override fun onDetachedFromWindow() {
        if (viewTreeObserver.isAlive) viewTreeObserver.removeOnScrollChangedListener(scroll)
        release()
        super.onDetachedFromWindow()
    }
}

class CoverLoader(
    private val covers: CoverRepository,
    private val scope: CoroutineScope,
) {
    fun load(
        view: ImageView,
        coverId: String,
        placeholderTint: Int,
        placeholderRes: Int = R.drawable.ic_music_placeholder,
    ) {
        if (view is ListCoverView) {
            view.bind { loadInto(view, coverId, placeholderTint, placeholderRes) }
        } else loadInto(view, coverId, placeholderTint, placeholderRes)
    }

    private fun loadInto(view: ImageView, coverId: String, placeholderTint: Int, placeholderRes: Int) {
        val previous = view.getTag(R.id.cover_job) as? Job
        previous?.cancel()
        view.tag = coverId
        view.setImageResource(placeholderRes)
        view.imageTintList = ColorStateList.valueOf(placeholderTint)
        if (coverId.isBlank()) {
            view.setTag(R.id.cover_job, null)
            return
        }
        val job = scope.launch {
            val pixels = if (view is ListCoverView) maxOf(view.width, view.height).coerceAtLeast(64) else 1024
            val bitmap = runCatching { covers.load(coverId, pixels) }.getOrNull()
            if (view.tag == coverId && bitmap != null) {
                view.imageTintList = null
                view.setImageBitmap(bitmap)
            }
        }
        view.setTag(R.id.cover_job, job)
    }
}

class PlayingBars(
    context: Context,
    private val activeColor: Int,
    private val idleColor: Int,
    private val advancedAnimations: Boolean = true,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var playing = false
    private var selected = false
    private var phase = 0f

    private val frame = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || !playing || !selected || !advancedAnimations || !ValueAnimator.areAnimatorsEnabled()) return
            phase += 0.17f
            invalidate()
            postOnAnimation(this)
        }
    }

    fun setState(isPlaying: Boolean, isSelected: Boolean) {
        val shouldAnimate = isPlaying && isSelected && advancedAnimations && ValueAnimator.areAnimatorsEnabled()
        playing = isPlaying
        selected = isSelected
        removeCallbacks(frame)
        if (shouldAnimate) postOnAnimation(frame) else invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frame)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val barWidth = width / 5.2f
        val gap = (width - barWidth * 3f) / 4f
        paint.color = if (selected) activeColor else idleColor
        for (index in 0 until 3) {
            val wave = (sin((phase + index * 1.35f).toDouble()) + 1.0) / 2.0
            val level = if (selected && playing) 0.34f + 0.66f * wave.toFloat() else 0.38f + 0.16f * (index % 2)
            val barHeight = height * level
            val left = gap + index * (barWidth + gap)
            val top = (height - barHeight) / 2f
            canvas.drawRoundRect(left, top, left + barWidth, top + barHeight, barWidth / 2f, barWidth / 2f, paint)
        }
    }
}
