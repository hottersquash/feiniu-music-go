package dev.feiniumusicgo.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import dev.feiniumusicgo.R

/** Created in code with the current appearance and persistence callbacks. */
@SuppressLint("ViewConstructor")
internal class AppearanceSettingsView(
    context: Context,
    theme: UiTheme,
    onAccent: (AccentColor) -> Unit,
    onAnimations: (Boolean) -> Unit,
    onGlass: (Boolean) -> Unit,
    onArtworkStyle: (ArtworkStyle) -> Unit,
) : LinearLayout(context) {
    private val colors = theme.colors

    init {
        id = R.id.appearance_panel
        orientation = VERTICAL
        setPadding(dp(16), 0, dp(16), 0)
        background = UiThemeLoader.glassSurface(context, colors, 16f, theme.liquidGlass,
            if (colors.isDark) 0x0AFFFFFF else 0xCCFFFFFF.toInt())
        val accentRow = row()
        val palette = LinearLayout(context).apply {
            id = R.id.appearance_accent_colors
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        AccentColor.entries.forEach { accent ->
            val selected = accent == theme.accent
            val option = FrameLayout(context).apply {
                contentDescription = "选择${accent.label}主题色"
                isSelected = selected
                isFocusable = true
                background = UiKit.clickableBackground(context, Color.TRANSPARENT, 999f, UiKit.rippleColor(colors))
                setOnClickListener { if (!selected) onAccent(accent) }
                if (selected) addView(View(context).apply {
                    background = UiKit.rounded(context, Color.TRANSPARENT, 999f, accent.color, 1.5f)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
                addView(View(context).apply {
                    background = UiKit.rounded(context, accent.color, 999f)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
            }
            palette.addView(option, LayoutParams(dp(40), dp(44)))
        }
        if (resources.configuration.screenWidthDp < 340 || resources.configuration.fontScale > 1.25f) {
            accentRow.orientation = VERTICAL
            accentRow.gravity = Gravity.START
            accentRow.setPadding(0, dp(14), 0, dp(10))
            accentRow.addView(title("主题色"))
            accentRow.addView(palette, LayoutParams(WRAP_CONTENT, dp(44)).apply { topMargin = dp(8) })
        } else {
            accentRow.addView(title("主题色"), LayoutParams(0, WRAP_CONTENT, 1f))
            accentRow.addView(palette)
        }
        addView(accentRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addDivider()
        addView(artworkRow(theme.artworkStyle, onArtworkStyle))
        addDivider()
        addView(toggleRow("启用高级动画", R.id.appearance_advanced_animations, theme.advancedAnimations, onAnimations))
        addDivider()
        addView(toggleRow("液态玻璃", R.id.appearance_liquid_glass, theme.liquidGlass, onGlass))
    }

    private fun artworkRow(selected: ArtworkStyle, onPick: (ArtworkStyle) -> Unit): View {
        val options = LinearLayout(context).apply {
            id = R.id.appearance_artwork_style
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ArtworkStyle.entries.forEachIndexed { index, style ->
            val option = UiKit.chip(context, colors, style.label, style == selected) {
                if (style != selected) onPick(style)
            }.apply {
                id = when (style) {
                    ArtworkStyle.COVER -> R.id.appearance_artwork_cover
                    ArtworkStyle.VINYL -> R.id.appearance_artwork_vinyl
                }
            }
            options.addView(option, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                if (index > 0) leftMargin = dp(8)
            })
        }
        val row = row()
        if (resources.configuration.screenWidthDp < 340 || resources.configuration.fontScale > 1.25f) {
            row.orientation = VERTICAL
            row.gravity = Gravity.START
            row.setPadding(0, dp(14), 0, dp(10))
            row.addView(title("播放页封面"))
            row.addView(options, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        } else {
            row.addView(title("播放页封面"), LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(options)
        }
        return row
    }

    private fun toggleRow(label: String, viewId: Int, checked: Boolean, onChange: (Boolean) -> Unit): View = row().apply {
        val toggle = Switch(context).apply {
            id = viewId
            contentDescription = label
            showText = false
            splitTrack = false
            switchMinWidth = dp(50)
            thumbDrawable = UiKit.rounded(context, Color.WHITE, 999f).apply { setSize(dp(26), dp(26)) }
            trackDrawable = UiKit.rounded(context, colors.primary, 999f).apply { setSize(dp(50), dp(28)) }
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(colors.primary, UiKit.withAlpha(colors.onSurface, if (colors.isDark) 0.1f else 0.15f)),
            )
            isChecked = checked
            jumpDrawablesToCurrentState()
            setOnCheckedChangeListener { _, value -> onChange(value) }
        }
        addView(title(label).apply { labelFor = viewId }, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(toggle, LayoutParams(WRAP_CONTENT, dp(44)))
        setOnClickListener { toggle.performClick() }
    }

    private fun addDivider() = addView(UiKit.divider(context, UiThemeLoader.glassOutline(colors)))
    private fun title(text: String) = UiKit.text(context, text, 14f, colors.onSurface, 600)
    private fun row() = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(64)
    }
    private fun dp(value: Int) = UiKit.dp(context, value)
}
