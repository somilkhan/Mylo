package com.music.bitchord.data.scrobbling

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImportedListenHistoryTest {
    @Test
    fun stableIdentityIsRepeatableForTheSameAccountAndListen() {
        val first = stableListenId("account-a", "listenbrainz_export", 1_700_000_000, "Artist", "Track", "Album", null)
        val repeated = stableListenId("account-a", "listenbrainz_export", 1_700_000_000, "artist", "track", "album", null)
        assertEquals(first, repeated)
    }

    @Test
    fun identicalListensRemainIsolatedAcrossAccountsAndProvenance() {
        val base = stableListenId("account-a", "listenbrainz_export", 1_700_000_000, "Artist", "Track", null, null)
        val otherAccount = stableListenId("account-b", "listenbrainz_export", 1_700_000_000, "Artist", "Track", null, null)
        val otherSource = stableListenId("account-a", "lastfm:source", 1_700_000_000, "Artist", "Track", null, null)
        assertNotEquals(base, otherAccount)
        assertNotEquals(base, otherSource)
    }

    @Test
    fun parsesListenBrainzExportRecordWithTimestampAndResolvedMbid() {
        val raw = """{"listened_at":1700000000,"track_metadata":{"artist_name":" Artist ","track_name":"Track","release_name":"Album","additional_info":{"duration_ms":210000},"mbid_mapping":{"recording_mbid":"recording-id","caa_release_mbid":"123e4567-e89b-12d3-a456-426614174000","caa_id":12345}}}"""
        val row = ListenBrainzExportParser.parseListen(raw, "account-id")!!
        assertEquals("account-id", row.accountId)
        assertEquals("listenbrainz_export", row.source)
        assertEquals(1_700_000_000L, row.listenedAt)
        assertEquals("Artist", row.artist)
        assertEquals("recording-id", row.recordingMbid)
        assertEquals(210000L, row.durationMs)
        assertEquals("https://coverartarchive.org/release/123e4567-e89b-12d3-a456-426614174000/12345-250.jpg", row.artworkUrl)
    }

    @Test
    fun malformedAndNowPlayingRowsAreNotImported() {
        assertNull(ListenBrainzExportParser.parseListen("not-json", "account-id"))
        assertNull(ListenBrainzExportParser.parseListen("""{"track_metadata":{"artist_name":"Artist","track_name":"Track"}}""", "account-id"))
    }
}
