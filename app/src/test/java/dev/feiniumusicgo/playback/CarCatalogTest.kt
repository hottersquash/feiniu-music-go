package dev.feiniumusicgo.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CarCatalogTest {
    @Test fun supportsUnpagedLegacyBrowsersAndSafePageOffsets() {
        val items = listOf("A", "B", "C")
        assertEquals(items, items.browserPage(0, Int.MAX_VALUE))
        assertEquals(listOf("C"), items.browserPage(1, 2))
        assertEquals(emptyList<String>(), items.browserPage(Int.MAX_VALUE, Int.MAX_VALUE))
        assertThrows(IllegalArgumentException::class.java) { items.browserPage(-1, 1) }
        assertThrows(IllegalArgumentException::class.java) { items.browserPage(0, 0) }
    }

    @Test fun roundTripsBothCollectionAndDetailPages() {
        for (kind in listOf("favorites", "history", "tracks", "playlists", "artists", "albums")) {
            val folder = CarFolder(kind, page = 2)
            assertEquals(folder, CarFolder.parse(folder.id("user"), "user"))
        }
        for (kind in listOf("album", "artist", "playlist")) {
            val folder = CarFolder(kind, 3, "id-7_a")
            assertEquals(folder, CarFolder.parse(folder.id("user"), "user"))
        }
    }

    @Test fun preservesTheSelectedCollectionAndRejectsStaleTrackIds() {
        for (group in listOf("user/playlist/2/pl-1", "user/search/test", "user/history/1/")) {
            val id = CarFolder.trackId(group, "track-04")
            assertEquals(group to "track-04", CarFolder.parseTrack(id, "user"))
            assertThrows(IllegalArgumentException::class.java) { CarFolder.parseTrack(id, "other") }
        }
        for (id in listOf("user/albums/1//song/id", "user/search//song/id", "user/artist/1/x/song/a/b")) {
            assertThrows(IllegalArgumentException::class.java) { CarFolder.parseTrack(id, "user") }
        }
    }

    @Test fun rejectsForeignAccountsInvalidPagesAndUris() {
        for (id in listOf("other/tracks/1/", "user/album/1/", "user/tracks/0/",
            "user/tracks/2147483647/", "user/artist/1/a/b", "user/other/1/", "file:///test")) {
            assertThrows(IllegalArgumentException::class.java) { CarFolder.parse(id, "user") }
        }
        assertThrows(IllegalArgumentException::class.java) { CarFolder.trackId("user", "https://example.com") }
    }
}
