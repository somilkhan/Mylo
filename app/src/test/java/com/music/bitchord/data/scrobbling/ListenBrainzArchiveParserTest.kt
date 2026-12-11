package com.music.bitchord.data.scrobbling

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [35])
class ListenBrainzArchiveParserTest {
    @Test
    fun streamsMultipleMonthlyEntriesAndDeduplicatesRepeatedListen() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("mylo_imported_listens.db")
        val store = ImportedListenHistory(context)
        val file = File.createTempFile("listenbrainz-export", ".zip", context.cacheDir)
        val record = """{"listened_at":1700000000,"track_metadata":{"artist_name":"Artist","track_name":"Track"}}"""
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("listens/2023/11.jsonl"))
            zip.write("$record\nnot-json\n".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("listens/2023/12.jsonl"))
            zip.write("$record\n".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("user.json"))
            zip.write("{}".toByteArray())
            zip.closeEntry()
        }

        val result = ListenBrainzExportParser.importArchive(file, "account-a", store) { }
        assertEquals(2L, result.processed)
        assertEquals(1L, result.inserted)
        assertEquals(1L, result.skipped)
        assertEquals(1L, store.listenCount("account-a"))
        file.delete()
        store.close()
        context.deleteDatabase("mylo_imported_listens.db")
        Unit
    }
}
