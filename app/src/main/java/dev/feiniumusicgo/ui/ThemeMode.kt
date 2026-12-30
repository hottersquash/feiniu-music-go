package dev.feiniumusicgo.ui

import android.content.Context
import android.content.res.Configuration

enum class ThemeMode(val label: String) {
    AUTO("跟随系统"),
    LIGHT("浅色"),
    DARK("深色");

    fun resolve(context: Context): Boolean = when (this) {
        AUTO -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        LIGHT -> false
        DARK -> true
    }

    companion object {
        fun fromKey(key: String?): ThemeMode =
            entries.firstOrNull { it.name.equals(key, ignoreCase = true) } ?: DARK
    }
}
