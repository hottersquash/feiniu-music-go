package dev.feiniumusicgo.playback

import dev.feiniumusicgo.data.MusicDirectory
import dev.feiniumusicgo.data.MusicFolder
import dev.feiniumusicgo.data.QueueCursor
import dev.feiniumusicgo.data.Song
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QueuePagerTest {
    private fun song(index: Int) = Song("$index", "Song $index", "", "", "", 60)

    @Test fun crossesPageAndWindowBoundariesWithoutSkippingTracks() = runBlocking {
        val songs = (1..726).map(::song)
        val queue = songs.take(50).toMutableList()
        var current = 49
        var page = 2
        val played = mutableListOf<Song>()
        while (current < queue.size) {
            val cursor = QueueCursor("title,desc", songs.size, page)
            val capacity = QueuePager.capacity(queue.size, current)
            val batch = QueuePager.read(cursor, capacity, queue.map { it.id }.toSet(), false) {
                val rows = songs.drop((it - 1) * 50).take(50)
                QueueBatch(rows, if (it * 50 < songs.size) it + 1 else 0)
            }
            page = batch.nextPage
            val drop = (queue.size + batch.songs.size - ShufflePlanner.MAX_QUEUE).coerceAtLeast(0)
            queue.subList(0, drop).clear()
            current -= drop
            queue.addAll(batch.songs)
            assertTrue(queue.size <= ShufflePlanner.MAX_QUEUE)
            played.add(queue[current++])
        }
        assertEquals(songs.drop(49), played)
    }

    @Test fun skipsUnavailablePagesAndDuplicateIds() = runBlocking {
        val batch = QueuePager.read(QueueCursor("title,asc", 155, 2), 100, setOf("1"), false) { page ->
            when (page) {
                2 -> QueueBatch(listOf(song(2).copy(available = false)), 3)
                3 -> QueueBatch(listOf(song(1)), 4)
                else -> QueueBatch(listOf(song(151), song(151), song(152)), 0)
            }
        }
        assertEquals(listOf(song(151), song(152)), batch.songs)
        assertEquals(0, batch.nextPage)
    }

    @Test fun shuffleIncludesUnloadedPagesAndSkipsSelectedTrack() = runBlocking {
        val cursor = QueueCursor("createdAt,desc", 120, 1, skipId = "88")
        val batch = QueuePager.read(cursor, 299, emptySet(), true) {
            QueueBatch(((it - 1) * 50 + 1..minOf(it * 50, 120)).map(::song), if (it < 3) it + 1 else 0)
        }
        assertEquals((1..120).filter { it != 88 }.map(::song), batch.songs)
        assertEquals(0, batch.nextPage)
    }

    @Test fun wholeDirectoryAndRepeatedPagesRemainComplete() {
        val folder = MusicFolder("dir", "dir", true)
        val all = MusicDirectory(listOf(folder), (1..135).map(::song))
        val first = MusicDirectory(listOf(folder), all.songs.take(50), 2)
        assertEquals(all, first.append(all))
        assertEquals(first.copy(nextPage = null), first.append(first))
    }
}
