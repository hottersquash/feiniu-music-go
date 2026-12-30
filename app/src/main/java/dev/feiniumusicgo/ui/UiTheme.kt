package dev.feiniumusicgo.ui

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.Build

enum class UiBackdrop { DEFAULT, FAVORITES, RECENT }

enum class AccentColor(val label: String, val color: Int) {
    RED("红色", 0xFFF93D63.toInt()),
    PINK("粉色", 0xFFEC2F58.toInt()),
    PURPLE("紫色", 0xFFAC34B6.toInt()),
    BLUE("蓝色", 0xFF147DFD.toInt()),
    GREEN("绿色", 0xFF46B65A.toInt());

    companion object {
        fun fromKey(key: String?): AccentColor = entries.firstOrNull { it.name == key } ?: RED
    }
}

data class UiColors(
    val isDark: Boolean,
    val pageBackground: Int,
    val surface: Int,
    val surfaceVariant: Int,
    val surfaceDim: Int,
    val surfaceBright: Int,
    val surfaceContainerLowest: Int,
    val surfaceContainerLow: Int,
    val surfaceContainer: Int,
    val surfaceContainerHigh: Int,
    val surfaceContainerHighest: Int,
    val primary: Int,
    val onPrimary: Int,
    val primaryContainer: Int,
    val onPrimaryContainer: Int,
    val secondary: Int,
    val onSecondary: Int,
    val secondaryContainer: Int,
    val onSecondaryContainer: Int,
    val tertiary: Int,
    val onTertiary: Int,
    val tertiaryContainer: Int,
    val onTertiaryContainer: Int,
    val onSurface: Int,
    val onSurfaceVariant: Int,
    val outline: Int,
    val outlineVariant: Int,
    val error: Int,
    val onError: Int,
    val errorContainer: Int,
    val onErrorContainer: Int,
    val inverseSurface: Int,
    val inverseOnSurface: Int,
    val inversePrimary: Int,
    val scrim: Int = Color.BLACK,
)

data class UiTheme(
    val colors: UiColors,
    val isDark: Boolean,
    val accent: AccentColor,
    val advancedAnimations: Boolean,
    val liquidGlass: Boolean,
    val artworkStyle: ArtworkStyle,
)

object UiThemeLoader {
    private const val PREFS = "feiniu_music_go_ui"
    private const val KEY_PALETTE_VERSION = "feiniu_palette_version"
    private const val KEY_ACCENT = "accent_color"
    private const val KEY_ANIMATIONS = "advanced_animations"
    private const val KEY_GLASS = "liquid_glass"
    private const val KEY_ARTWORK_STYLE = "player_artwork_style"

    private fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): UiTheme {
        val preferences = preferences(context)
        // Apply the requested website theme once. Later appearance choices remain user-controlled.
        if (preferences.getInt(KEY_PALETTE_VERSION, 0) < 1) {
            preferences.edit().putInt(KEY_PALETTE_VERSION, 1)
                .putString("theme_mode", ThemeMode.DARK.name).apply()
        }
        val mode = ThemeMode.fromKey(preferences.getString("theme_mode", null))
        val dark = mode.resolve(context)
        val accent = AccentColor.fromKey(preferences.getString(KEY_ACCENT, null))
        val baseColors = defaultColors(dark)
        val colors = if (accent == AccentColor.RED) baseColors else baseColors.copy(
            primary = accent.color,
            primaryContainer = UiKit.mix(accent.color, baseColors.surfaceContainerLowest, if (dark) 0.26f else 0.13f),
            onPrimaryContainer = if (dark) UiKit.mix(accent.color, Color.WHITE, 0.18f) else UiKit.mix(accent.color, Color.BLACK, 0.42f),
            inversePrimary = if (dark) accent.color else UiKit.mix(accent.color, Color.WHITE, 0.48f),
        )
        return UiTheme(
            colors = colors,
            isDark = dark,
            accent = accent,
            advancedAnimations = preferences.getBoolean(KEY_ANIMATIONS, true),
            liquidGlass = preferences.getBoolean(KEY_GLASS, false),
            artworkStyle = ArtworkStyle.fromKey(preferences.getString(KEY_ARTWORK_STYLE, null)),
        )
    }

    fun setAccent(context: Context, accent: AccentColor) {
        preferences(context).edit().putString(KEY_ACCENT, accent.name).apply()
    }

    fun setAdvancedAnimations(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(KEY_ANIMATIONS, enabled).apply()
    }

    fun setLiquidGlass(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(KEY_GLASS, enabled).apply()
    }

    fun setArtworkStyle(context: Context, style: ArtworkStyle) {
        preferences(context).edit().putString(KEY_ARTWORK_STYLE, style.name).apply()
    }

    fun glassSurface(
        context: Context,
        colors: UiColors,
        radiusDp: Float,
        liquidGlass: Boolean,
        baseColor: Int = glassBackground(colors),
    ): Drawable {
        if (!liquidGlass) return UiKit.rounded(context, baseColor, radiusDp, glassOutline(colors), 1f)
        val base = UiKit.rounded(context, baseColor, radiusDp)
        val reflection = GradientDrawable(GradientDrawable.Orientation.TL_BR, if (colors.isDark)
            intArrayOf(0x35FFFFFF, 0x09FFFFFF, 0x20FFFFFF) else
            intArrayOf(0xF2FFFFFF.toInt(), 0x88FFFFFF.toInt(), 0xD9FFFFFF.toInt())).apply {
            cornerRadius = UiKit.dp(context, radiusDp).toFloat()
            setStroke(UiKit.dp(context, 1), if (colors.isDark) 0x55FFFFFF else 0xDDFFFFFF.toInt())
        }
        return LayerDrawable(arrayOf(base, reflection))
    }

    fun backdrop(colors: UiColors, page: UiBackdrop = UiBackdrop.DEFAULT): Drawable {
        if (!colors.isDark || page == UiBackdrop.DEFAULT) return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(colors.pageBackground, colors.surfaceDim),
        )
        val gradient = when (page) {
            UiBackdrop.FAVORITES -> GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFFEF7033.toInt(), 0xFFF28D23.toInt()))
            else -> GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF1A4D2E.toInt(), 0xFF4F9D69.toInt()))
        }
        val shade = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x6614121B, 0xFF14121B.toInt(), 0xFF14121B.toInt()))
        if (Build.VERSION.SDK_INT >= 29) {
            shade.setColors(intArrayOf(0x6614121B, 0xFF14121B.toInt(), 0xFF14121B.toInt()), floatArrayOf(0f, 0.7f, 1f))
        }
        return LayerDrawable(arrayOf(gradient, shade))
    }

    fun backdropTop(colors: UiColors, page: UiBackdrop): Int = if (!colors.isDark) colors.pageBackground else when (page) {
        UiBackdrop.DEFAULT -> colors.pageBackground
        UiBackdrop.FAVORITES -> 0xFF974A29.toInt()
        UiBackdrop.RECENT -> 0xFF183526.toInt()
    }

    fun glassBackground(colors: UiColors): Int = if (colors.isDark) 0x33000000 else 0xCCFFFFFF.toInt()

    fun glassOutline(colors: UiColors): Int = if (colors.isDark) 0x1FFFFFFF else 0x1F30283A

    fun defaultColors(dark: Boolean): UiColors = if (dark) UiColors(
        isDark = true,
        pageBackground = 0xFF2D293A.toInt(),
        surface = 0xFF211D2A.toInt(),
        surfaceVariant = 0xFF3B3546.toInt(),
        surfaceDim = 0xFF14121B.toInt(),
        surfaceBright = 0xFF3E3749.toInt(),
        surfaceContainerLowest = 0xFF14121B.toInt(),
        surfaceContainerLow = 0xFF211D2A.toInt(),
        surfaceContainer = 0xFF292432.toInt(),
        surfaceContainerHigh = 0xFF332D3D.toInt(),
        surfaceContainerHighest = 0xFF3E3749.toInt(),
        primary = 0xFFF93D63.toInt(),
        onPrimary = 0xFFFFFFFF.toInt(),
        primaryContainer = 0xFF4C2635.toInt(),
        onPrimaryContainer = 0xFFFFD9E2.toInt(),
        secondary = 0xFFCCC6D5.toInt(),
        onSecondary = 0xFF292432.toInt(),
        secondaryContainer = 0xFF3B3546.toInt(),
        onSecondaryContainer = 0xFFFFFFFF.toInt(),
        tertiary = 0xFFC4B5E8.toInt(),
        onTertiary = 0xFF302446.toInt(),
        tertiaryContainer = 0xFF3E324F.toInt(),
        onTertiaryContainer = 0xFFEADDFF.toInt(),
        onSurface = 0xFFFFFFFF.toInt(),
        onSurfaceVariant = 0xFFBDB9C5.toInt(),
        outline = 0xFF8B8495.toInt(),
        outlineVariant = 0xFF4B4457.toInt(),
        error = 0xFFF2B8B5.toInt(),
        onError = 0xFF601410.toInt(),
        errorContainer = 0xFF8C1D18.toInt(),
        onErrorContainer = 0xFFF9DEDC.toInt(),
        inverseSurface = 0xFFECE7F1.toInt(),
        inverseOnSurface = 0xFF292432.toInt(),
        inversePrimary = 0xFFC8224A.toInt(),
    ) else UiColors(
        isDark = false,
        pageBackground = 0xFFF8F6FB.toInt(),
        surface = 0xFFFCFAFF.toInt(),
        surfaceVariant = 0xFFE7E1EC.toInt(),
        surfaceDim = 0xFFEFECF4.toInt(),
        surfaceBright = 0xFFFCFAFF.toInt(),
        surfaceContainerLowest = 0xFFFFFFFF.toInt(),
        surfaceContainerLow = 0xFFF7F3FA.toInt(),
        surfaceContainer = 0xFFF0EBF5.toInt(),
        surfaceContainerHigh = 0xFFEAE4F0.toInt(),
        surfaceContainerHighest = 0xFFE2DCE9.toInt(),
        primary = 0xFFCF2850.toInt(),
        onPrimary = 0xFFFFFFFF.toInt(),
        primaryContainer = 0xFFFFD9E2.toInt(),
        onPrimaryContainer = 0xFF541124.toInt(),
        secondary = 0xFF625B6C.toInt(),
        onSecondary = 0xFFFFFFFF.toInt(),
        secondaryContainer = 0xFFE7DFF0.toInt(),
        onSecondaryContainer = 0xFF292432.toInt(),
        tertiary = 0xFF6D578E.toInt(),
        onTertiary = 0xFFFFFFFF.toInt(),
        tertiaryContainer = 0xFFEADDFF.toInt(),
        onTertiaryContainer = 0xFF302446.toInt(),
        onSurface = 0xFF211D2A.toInt(),
        onSurfaceVariant = 0xFF625B6C.toInt(),
        outline = 0xFF81788D.toInt(),
        outlineVariant = 0xFFCEC5D8.toInt(),
        error = 0xFFB3261E.toInt(),
        onError = 0xFFFFFFFF.toInt(),
        errorContainer = 0xFFF9DEDC.toInt(),
        onErrorContainer = 0xFF410002.toInt(),
        inverseSurface = 0xFF292432.toInt(),
        inverseOnSurface = 0xFFF0EBF5.toInt(),
        inversePrimary = 0xFFFFADC0.toInt(),
    )

}
