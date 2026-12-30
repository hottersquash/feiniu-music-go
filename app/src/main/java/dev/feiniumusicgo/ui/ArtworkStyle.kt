package dev.feiniumusicgo.ui

enum class ArtworkStyle(val label: String) {
    COVER("专辑图片"),
    VINYL("黑胶唱片");

    companion object {
        fun fromKey(key: String?): ArtworkStyle =
            entries.firstOrNull { it.name.equals(key, ignoreCase = true) } ?: COVER
    }
}
