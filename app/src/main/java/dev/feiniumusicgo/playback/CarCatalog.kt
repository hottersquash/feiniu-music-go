package dev.feiniumusicgo.playback

// The host may request Int.MAX_VALUE items, or page within a single browse folder.
internal fun <T> List<T>.browserPage(page: Int, size: Int): List<T> {
    require(page >= 0 && size > 0)
    val from = page.toLong() * size
    if (from >= this.size) return emptyList()
    return subList(from.toInt(), minOf(from + size, this.size.toLong()).toInt())
}

internal data class CarFolder(val kind: String, val page: Int = 1, val guid: String = "") {
    fun id(owner: String): String = "$owner/$kind/$page/$guid"

    companion object {
        const val SIZE = 80
        private val collections = setOf("favorites", "history", "tracks", "playlists", "artists", "albums")
        private val details = setOf("playlist", "artist", "album")
        private val validGuid = Regex("[a-zA-Z0-9_.-]{1,256}")

        fun parse(id: String, owner: String): CarFolder {
            val parts = id.split('/', limit = 4)
            require(parts.size == 4 && parts[0] == owner && owner.isNotBlank())
            val (_, kind, number, guid) = parts
            val page = number.toInt()
            require(page in 1..Int.MAX_VALUE / SIZE && number == page.toString())
            require((kind in collections && guid.isEmpty()) || (kind in details && validGuid.matches(guid)))
            return CarFolder(kind, page, guid)
        }

        fun trackId(group: String, guid: String): String {
            require(validGuid.matches(guid))
            return "$group/song/$guid"
        }

        fun parseTrack(id: String, owner: String): Pair<String, String> {
            val group = id.substringBeforeLast("/song/", "")
            val guid = id.substringAfterLast("/song/", "")
            require(trackId(group, guid) == id)
            if (group.startsWith("$owner/search/")) {
                require(validGuid.matches(group.removePrefix("$owner/search/")))
            } else {
                val folder = parse(group, owner)
                require(folder.kind !in setOf("artists", "albums", "playlists"))
            }
            return group to guid
        }
    }
}
