package com.music.bitchord.ui.scrobble

import com.music.bitchord.data.scrobbling.LastFM
import org.junit.Assert.assertEquals
import org.junit.Test

class GenreTasteAggregationTest {
    @Test
    fun ranksLastFmArtistTagsByLastFmPlayCountsWithoutDoubleCountingArtistTags() {
        val artists = listOf(
            LastFM.RankedArtist("A", 12, null),
            LastFM.RankedArtist("B", 7, null),
            LastFM.RankedArtist("C", 20, null),
        )
        val result = rankLastFmGenreTaste(artists) { artist ->
            when (artist) {
                "A" -> listOf("Indie", "Indie", "Rock")
                "B" -> listOf("Rock")
                "C" -> emptyList()
                else -> emptyList()
            }
        }
        assertEquals(listOf(GenreTasteEntry("Rock", 19L), GenreTasteEntry("Indie", 12L)), result)
    }

    @Test
    fun emptyOrNonpositiveArtistWeightsDoNotInventTasteCounts() {
        val artists = listOf(LastFM.RankedArtist("A", -1, null))
        assertEquals(emptyList<GenreTasteEntry>(), rankLastFmGenreTaste(artists) { listOf("Ambient") })
        assertEquals(emptyList<GenreTasteEntry>(), rankLastFmGenreTaste(emptyList()) { listOf("Ambient") })
    }
}
