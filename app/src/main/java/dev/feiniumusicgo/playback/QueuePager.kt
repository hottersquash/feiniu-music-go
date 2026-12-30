package dev.feiniumusicgo.playback

import dev.feiniumusicgo.data.QueueCursor
import dev.feiniumusicgo.data.Song
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class QueueBatch(val songs: List<Song>, val nextPage: Int)

internal object QueuePager {
    // Keep recent history, the current song and every unplayed song. Free older slots
    // only when approaching the tail, so playing a long list doesn't churn the timeline.
    fun capacity(count: Int, current: Int): Int {
        val reclaimable = if (count - current <= 100) (current - 20).coerceAtLeast(0) else 0
        return ShufflePlanner.MAX_QUEUE - count + reclaimable
    }

    fun required(cursor: QueueCursor, page: Int): Int {
        if (cursor.total < 0) return QueueCursor.PAGE_SIZE
        val remaining = cursor.total.toLong() - (page - 1L) * QueueCursor.PAGE_SIZE
        return remaining.coerceIn(1, QueueCursor.PAGE_SIZE.toLong()).toInt()
    }

    suspend fun read(
        cursor: QueueCursor, capacity: Int, existing: Set<String>, shuffle: Boolean,
        fetch: suspend (Int) -> QueueBatch,
    ): QueueBatch {
        val seen = existing.toMutableSet()
        val songs = mutableListOf<Song>()
        var page = cursor.nextPage
        while (page > 0 && capacity - songs.size >= required(cursor, page)) {
            currentCoroutineContext().ensureActive()
            val result = fetch(page)
            val fresh = result.songs.filter { it.id.isNotBlank() && seen.add(it.id) }
            if (result.songs.isNotEmpty() && fresh.isEmpty() && cursor.folderPath != null) {
                // A non-paginated folder with exactly one full page may be repeated.
                page = 0
                break
            }
            songs.addAll(fresh.filter { it.available && it.id != cursor.skipId })
            check(songs.size <= capacity)
            page = result.nextPage
            // Return the immediate successor quickly. Shuffle candidates across multiple pages.
            if (!shuffle && songs.isNotEmpty()) break
        }
        return QueueBatch(songs, page)
    }
}
