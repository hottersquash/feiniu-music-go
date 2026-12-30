package dev.feiniumusicgo.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ArtworkStyleTest {
    @Test fun defaultsToAlbumImageForMissingOrUnknownPreferences() {
        assertEquals(ArtworkStyle.COVER, ArtworkStyle.fromKey(null))
        assertEquals(ArtworkStyle.COVER, ArtworkStyle.fromKey(""))
        assertEquals(ArtworkStyle.COVER, ArtworkStyle.fromKey("UNKNOWN"))
    }

    @Test fun restoresSavedArtworkChoice() {
        assertEquals(ArtworkStyle.VINYL, ArtworkStyle.fromKey("VINYL"))
        assertEquals(ArtworkStyle.VINYL, ArtworkStyle.fromKey("vinyl"))
        assertEquals(ArtworkStyle.COVER, ArtworkStyle.fromKey("COVER"))
    }

    @Test fun exposesChineseLabelsForBothChoices() {
        assertEquals(listOf("专辑图片", "黑胶唱片"), ArtworkStyle.entries.map { it.label })
    }
}
