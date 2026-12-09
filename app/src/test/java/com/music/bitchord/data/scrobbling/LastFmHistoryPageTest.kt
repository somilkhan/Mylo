package com.music.bitchord.data.scrobbling

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LastFmHistoryPageTest {
    @Test
    fun pageMetadataIsValidatedAndNowPlayingRowsAreCountedAsSkipped() {
        val raw = """{"recenttracks":{"track":[{"name":"Track","artist":{"#text":"Artist"},"album":{"#text":"Release"},"date":{"uts":"1700000000"}},{"name":"Playing","artist":{"#text":"Artist"},"@attr":{"nowplaying":"true"}}],"@attr":{"page":"1","perPage":"200","totalPages":"1","total":"1"}}}"""
        val page = parseLastFmRecentTracksPage(raw)
        assertTrue(page.paginationValid)
        assertEquals(1, page.totalPages)
        assertEquals(1, page.pageNumber)
        assertEquals(200, page.pageSize)
        assertEquals(1L, page.total)
        assertEquals(1, page.items.size)
        assertEquals("Release", page.items[0].album)
        assertEquals(1, page.skippedRows)
    }

    @Test
    fun missingPaginationMetadataIsRejected() {
        val raw = """{"recenttracks":{"track":[]}}"""
        val page = parseLastFmRecentTracksPage(raw)
        assertFalse(page.paginationValid)
    }

    @Test
    fun emptyHistoryWithZeroPagesIsValid() {
        val raw = """{"recenttracks":{"track":[],"@attr":{"page":"1","perPage":"200","totalPages":"0","total":"0"}}}"""
        val page = parseLastFmRecentTracksPage(raw)
        assertTrue(page.paginationValid)
        assertEquals(0, page.totalPages)
        assertEquals(0L, page.total)
        assertTrue(page.items.isEmpty())
    }
}
