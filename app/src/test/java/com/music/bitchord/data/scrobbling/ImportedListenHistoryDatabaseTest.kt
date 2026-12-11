package com.music.bitchord.data.scrobbling

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [35])
class ImportedListenHistoryDatabaseTest {
    @Test
    fun batchInsertIsTransactionalDeduplicatedAndAccountScoped() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("mylo_imported_listens.db")
        val store = ImportedListenHistory(context)
        val first = ImportedListen("account-a", "listenbrainz_export", 1_700_000_000, "Artist", "Track")
        val same = first.copy()
        val otherAccount = first.copy(accountId = "account-b")

        assertEquals(2, store.insertBatch(listOf(first, same, otherAccount)))
        assertEquals(0, store.insertBatch(listOf(first)))
        assertEquals(1L, store.listenCount("account-a"))
        assertEquals(1L, store.listenCount("account-b"))
        store.close()
        context.deleteDatabase("mylo_imported_listens.db")
    }

    @Test
    fun checkpointPersistsExportAndTransferResumeFields() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("mylo_imported_listens.db")
        val store = ImportedListenHistory(context)
        val expected = HistoryJobCheckpoint(
            jobKey = "transfer:source:destination", accountId = "source:destination", kind = "lastfm_to_listenbrainz",
            state = "paused", page = 7, batch = 2, totalPages = 30, totalRows = 5_900,
            upperBound = 1_800_000_000, processed = 1_000, submitted = 1_000,
        )
        store.saveCheckpoint(expected)
        val actual = store.checkpoint(expected.jobKey)

        assertNotNull(actual)
        assertEquals(expected.page, actual!!.page)
        assertEquals(expected.batch, actual.batch)
        assertEquals(expected.totalPages, actual.totalPages)
        assertEquals(expected.totalRows, actual.totalRows)
        assertEquals(expected.upperBound, actual.upperBound)
        store.close()
        context.deleteDatabase("mylo_imported_listens.db")
    }
}
