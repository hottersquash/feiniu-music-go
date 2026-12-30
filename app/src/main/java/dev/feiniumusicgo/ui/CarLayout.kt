package dev.feiniumusicgo.ui

import android.app.Activity
import android.content.Context
import android.graphics.Point
import android.os.Build
import android.view.WindowInsets

/** The launcher build also runs on head units that do not advertise the automotive feature. */
data class CarLayout(val scale: Float, val widthDp: Int) {
    internal fun textSizeSp(value: Float): Float {
        // Keep numerical badges proportional, with larger minimums for captions and labels.
        val size = when (value) {
            in 11f..13f -> 15f
            in 14f..16f -> 17f
            else -> value
        }
        return size * scale
    }

    companion object {
        internal fun forWindow(activity: Activity): CarLayout? {
            val metrics = activity.resources.displayMetrics
            val wm = activity.windowManager
            if (Build.VERSION.SDK_INT >= 30) {
                val window = wm.currentWindowMetrics
                val bounds = window.bounds
                // Keep the same layout when the keyboard appears or system bars temporarily hide.
                val bars = window.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                return calculate(
                    bounds.width(), bounds.height(), metrics.density,
                    bounds.width() - bars.left - bars.right, bounds.height() - bars.top - bars.bottom,
                )
            }
            val size = Point(metrics.widthPixels, metrics.heightPixels)
            @Suppress("DEPRECATION")
            if (!activity.isInMultiWindowMode) wm.defaultDisplay.getRealSize(size)
            // On older releases the configuration excludes the status and navigation bars.
            val contentHeight = (activity.resources.configuration.screenHeightDp * metrics.density).toInt()
            val usableHeight = contentHeight.takeIf { it in 1..metrics.heightPixels } ?: metrics.heightPixels
            return calculate(size.x, size.y, metrics.density, metrics.widthPixels, usableHeight)
        }

        internal fun calculate(
            width: Int, height: Int, density: Float,
            usableWidth: Int = width, usableHeight: Int = height,
        ): CarLayout? {
            // Test the whole window: subtracting the climate bar can make a 16:9 display look ultra-wide.
            if (height <= 0 || usableHeight <= 0 || density <= 0f) return null
            if (width < height * 2.25f || usableWidth < 900 * density) return null
            // Reserve space for search, shortcuts, a heading, two song rows and playback.
            // E.g. 1920px at 130 dpi otherwise reports 2363dp and fits phone-sized controls.
            // Some cars already raise the app density. Never multiply that enlargement a second time.
            val target = minOf(usableWidth / 1000f, usableHeight / 338f).coerceAtLeast(density)
            return CarLayout(target / density, (usableWidth / target).toInt())
        }
    }
}

internal interface CarLayoutHost {
    val carLayout: CarLayout?
}

internal val Context.carLayout: CarLayout? get() = (this as? CarLayoutHost)?.carLayout
