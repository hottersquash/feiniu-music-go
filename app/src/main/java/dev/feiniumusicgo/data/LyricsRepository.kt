package dev.feiniumusicgo.data

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

data class LyricLine(val timeMs: Long?, val text: String)

data class LyricTrack(val language: String, val lines: List<LyricLine>) {
    fun activeTime(positionMs: Long): Long? = lines.asSequence().mapNotNull { it.timeMs }
        .filter { it <= positionMs }.maxOrNull()
}

class LyricsRepository(private val api: FeiniuApi, private val vault: CredentialVault) {
    suspend fun load(song: Song, refresh: Boolean = false): List<LyricTrack> {
        val generation = vault.generation
        val data = api.lyrics(song.id, refresh)
        if (generation != vault.generation) throw CancellationException("Account changed")
        val array = data.optJSONArray("list")
        val preferred = data.optString("preferred")
        val items = if (array == null) emptyList() else (0 until minOf(array.length(), 12)).mapNotNull { array.optJSONObject(it) }
        val ordered = items.sortedByDescending { it.optString("guid") == preferred }
        val tracks = ordered.mapIndexedNotNull { index, item ->
            parseItem(item, index).takeIf { it.lines.isNotEmpty() }
        }
        return tracks
    }

    private fun parseItem(json: JSONObject, index: Int): LyricTrack {
        val content = json.optString("content").take(128 * 1024)
        val offset = json.optLong("offset").coerceIn(-86_400_000, 86_400_000)
        val isLrc = json.optBoolean("isLRC", false)
        val language = json.optString("lang").ifBlank { json.optString("language") }.ifBlank {
            Regex("\\[(?:la|lang|language):([^]]*)]", RegexOption.IGNORE_CASE)
                .find(content)?.groupValues?.get(1).orEmpty()
        }.ifBlank { if (isLrc) "LRC · 版本 ${index + 1}" else "文本 · 版本 ${index + 1}" }
        val parsed = if (isLrc || TIMESTAMP.containsMatchIn(content)) parseLrc(content, offset) else parsePlain(content)
        return parsed.copy(language = language.take(32))
    }

    companion object {
        private val TIMESTAMP = Regex("\\[(\\d{1,5}):(\\d{2})(?:[.:](\\d{1,3}))?]")
        private val METADATA = Regex("\\[[a-z][a-z0-9_-]*:[^]]*]", RegexOption.IGNORE_CASE)
        private val ENHANCED = Regex("<\\d{1,5}:\\d{2}(?:[.:]\\d{1,3})?>")

        private fun clean(text: String): String =
            ENHANCED.replace(METADATA.replace(text, ""), "").trim()

        private fun parsePlain(text: String): LyricTrack {
            val lines = text.lineSequence().take(4000).map { it.trim().take(2000) }
                .filter { it.isNotBlank() }.map { LyricLine(null, clean(it)) }.toList()
            return LyricTrack("文本", lines)
        }

        fun parseLrc(text: String, extraOffsetMs: Long = 0): LyricTrack {
            val metaOffset = Regex("\\[offset:([+-]?\\d+)]", RegexOption.IGNORE_CASE)
                .find(text)?.groupValues?.get(1)?.toLongOrNull()
                ?.coerceIn(-86_400_000, 86_400_000) ?: 0L
            val offset = metaOffset + extraOffsetMs
            val lines = mutableListOf<LyricLine>()
            var characters = 0
            text.lineSequence().take(4000).forEach { raw ->
                val bounded = raw.take(64_000)
                val times = TIMESTAMP.findAll(bounded).take(32).toList()
                val occurrences = maxOf(times.size, 1)
                val value = clean(TIMESTAMP.replace(bounded, ""))
                    .take(((20_000 - characters).coerceAtLeast(0) / occurrences).coerceAtMost(2000))
                characters += value.length * occurrences
                if (value.isBlank()) return@forEach
                if (times.isEmpty()) {
                    lines.add(LyricLine(null, value))
                    return@forEach
                }
                times.forEach { match ->
                    val seconds = match.groupValues[2].toLongOrNull() ?: return@forEach
                    if (seconds >= 60) {
                        lines.add(LyricLine(null, value))
                        return@forEach
                    }
                    val fraction = match.groupValues[3].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
                    val time = (match.groupValues[1].toLongOrNull() ?: 0L) * 60_000 + seconds * 1000 + fraction
                    lines.add(LyricLine((time + offset).coerceAtLeast(0), value))
                }
            }
            val limited = lines.take(4000)
            return LyricTrack(
                "LRC",
                limited.filter { it.timeMs != null }.sortedBy { it.timeMs } + limited.filter { it.timeMs == null },
            )
        }
    }
}
