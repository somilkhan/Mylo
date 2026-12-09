package com.music.bitchord.data.scrobbling

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.music.bitchord.data.settings.AppSettings
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

object HistoryTransfer {
    const val EXPORT_KIND = "listenbrainz_export_import"
    const val TRANSFER_KIND = "lastfm_to_listenbrainz"
    private const val INPUT_JOB_KEY = "history_job_key"

    fun exportJobName(accountId: String) = "history-export-$accountId"
    fun transferJobName(sourceId: String, destinationId: String) = "history-transfer-$sourceId-$destinationId"

    fun enqueueExport(context: Context) {
        val token = AppSettings.listenBrainzToken.value
        val key = accountFingerprint("listenbrainz", token)
        enqueue(context, exportJobName(key), key, EXPORT_KIND)
    }

    fun enqueueTransfer(context: Context) {
        val sourceId = accountFingerprint("lastfm", AppSettings.lastfmUsername.value)
        val destinationId = accountFingerprint("listenbrainz", AppSettings.listenBrainzToken.value)
        val key = "transfer:$sourceId:$destinationId"
        enqueue(context, transferJobName(sourceId, destinationId), key, TRANSFER_KIND)
    }

    private fun enqueue(context: Context, uniqueName: String, key: String, kind: String) {
        val request = OneTimeWorkRequestBuilder<HistoryTransferWorker>()
            .setInputData(Data.Builder().putString(INPUT_JOB_KEY, key).putString("kind", kind).build())
            .addTag(uniqueName).build()
        WorkManager.getInstance(context).enqueueUniqueWork(uniqueName, ExistingWorkPolicy.KEEP, request)
    }

    fun cancelExport(context: Context, accountId: String) = WorkManager.getInstance(context).cancelUniqueWork(exportJobName(accountId))
    fun cancelTransfer(context: Context, sourceId: String, destinationId: String) = WorkManager.getInstance(context).cancelUniqueWork(transferJobName(sourceId, destinationId))
}

class HistoryTransferWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val store by lazy { ImportedListenHistory(applicationContext) }
    private val jobKey = inputData.getString("history_job_key").orEmpty()
    private val kind = inputData.getString("kind").orEmpty()

    override suspend fun doWork(): Result {
        if (jobKey.isBlank()) return Result.failure()
        return try {
            if (kind == HistoryTransfer.EXPORT_KIND) runExport() else if (kind == HistoryTransfer.TRANSFER_KIND) runLastFmTransfer() else Result.failure()
        } catch (cancelled: CancellationException) {
            store.checkpoint(jobKey)?.let { store.saveCheckpoint(it.copy(state = "paused", detail = "Cancelled; safe to resume")) }
            throw cancelled
        } catch (e: Exception) {
            val cp = store.checkpoint(jobKey)
            if (cp != null) store.saveCheckpoint(cp.copy(state = "failed", detail = e.message?.take(240) ?: "History job failed"))
            Result.failure(Data.Builder().putString("error", e.message).build())
        }
    }

    private suspend fun runExport(): Result {
        val token = AppSettings.listenBrainzToken.value
        if (token.isBlank()) return fail("Connect ListenBrainz before importing its history")
        if (accountFingerprint("listenbrainz", token) != jobKey) return fail("ListenBrainz account changed before export started")
        val validation = ListenBrainzManager.validateToken(token)
        val username = validation.value ?: return fail(validation.error ?: "ListenBrainz token could not be validated")
        val accountId = accountFingerprint("listenbrainz", username)
        var cp = store.checkpoint(jobKey)?.takeIf { it.accountId == accountId && it.kind == HistoryTransfer.EXPORT_KIND }
            ?: HistoryJobCheckpoint(jobKey, accountId, HistoryTransfer.EXPORT_KIND, "starting")
        if (cp.exportId == null) {
            val existing = ListenBrainzManager.listExports(token)
            if (!existing.isSuccess) return fail(existing.error ?: "Could not check existing ListenBrainz exports", cp)
            val reusable = existing.value.orEmpty().firstOrNull { it.status in setOf("waiting", "in_progress", "completed") }
            val created = if (reusable != null) ListenBrainzResult(reusable, 200) else ListenBrainzManager.createExport(token)
            val exportJob = created.value ?: run {
                // A timed-out create may have succeeded. Recheck before another creation attempt.
                val after = ListenBrainzManager.listExports(token)
                val raced = after.value.orEmpty().firstOrNull { it.status in setOf("waiting", "in_progress", "completed") }
                if (raced == null) return fail(created.error ?: "Could not queue ListenBrainz export", cp)
                raced
            }
            cp = cp.copy(exportId = exportJob.id, state = exportJob.status, detail = exportJob.progress)
            store.saveCheckpoint(cp)
        }
        val id = cp.exportId ?: return fail("ListenBrainz export ID was not saved", cp)
        var pollDelaySeconds = 30L
        while (true) {
            currentCoroutineContext().ensureActive()
            val response = ListenBrainzManager.getExport(token, id)
            val status = response.value ?: return fail(response.error ?: "Could not read export status", cp)
            cp = cp.copy(state = status.status, detail = status.progress)
            store.saveCheckpoint(cp)
            setProgress(Data.Builder().putString("phase", status.status).putLong("processed", cp.processed).putLong("export_id", id).build())
            when (status.status) {
                "completed" -> break
                "failed" -> return fail(status.progress ?: "ListenBrainz export failed", cp)
                "waiting", "in_progress" -> { delay(pollDelaySeconds * 1000L); pollDelaySeconds = (pollDelaySeconds + 15L).coerceAtMost(120L) }
                else -> return fail("ListenBrainz returned unknown export state: ${status.status}", cp)
            }
        }
        val archive = File(applicationContext.filesDir, "history-export-$accountId-$id.zip")
        archive.delete() // ZIP exports have no byte-range resume; retain the export ID and restart the download.
        val downloaded = ListenBrainzManager.downloadExport(token, id, archive)
        if (!downloaded.isSuccess) { archive.delete(); return fail(downloaded.error ?: "Export download failed", cp) }
        cp = cp.copy(state = "importing", detail = "Reading exported history")
        store.saveCheckpoint(cp)
        val counts = withContext(Dispatchers.IO) {
            ListenBrainzExportParser.importArchive(archive, accountId, store) { total ->
                cp = cp.copy(processed = total, detail = "Imported $total records")
                store.saveCheckpoint(cp)
                setProgress(Data.Builder().putString("phase", "importing").putLong("processed", total).putLong("export_id", id).build())
            }
        }
        archive.delete()
        val skipped = counts.skipped + (counts.processed - counts.inserted).coerceAtLeast(0L)
        cp = cp.copy(state = "completed", processed = counts.processed, submitted = counts.inserted, skipped = skipped, detail = "${counts.inserted} added; $skipped malformed or duplicate records skipped")
        store.saveCheckpoint(cp)
        setProgress(Data.Builder().putString("phase", "completed").putLong("processed", counts.processed).putLong("inserted", counts.inserted).putLong("skipped", skipped).build())
        return Result.success(Data.Builder().putString("result", cp.detail).build())
    }

    private suspend fun runLastFmTransfer(): Result {
        val token = AppSettings.listenBrainzToken.value
        val sourceUser = AppSettings.lastfmUsername.value.trim()
        val apiKey = AppSettings.lastfmApiKey.value
        val secret = AppSettings.lastfmSecret.value
        if (token.isBlank() || sourceUser.isBlank() || apiKey.isBlank()) return fail("Connect both Last.fm and ListenBrainz first")
        val validation = ListenBrainzManager.validateToken(token)
        val destinationUser = validation.value ?: return fail(validation.error ?: "ListenBrainz token could not be validated")
        val sourceId = accountFingerprint("lastfm", sourceUser)
        val destinationId = accountFingerprint("listenbrainz", token)
        val destinationAccountId = accountFingerprint("listenbrainz", destinationUser)
        val key = "transfer:$sourceId:$destinationId"
        if (key != jobKey) return fail("Account changed before history transfer started")
        var cp = store.checkpoint(jobKey)?.takeIf { it.accountId == "$sourceId:$destinationAccountId" && it.kind == HistoryTransfer.TRANSFER_KIND }
            ?: HistoryJobCheckpoint(jobKey, "$sourceId:$destinationAccountId", HistoryTransfer.TRANSFER_KIND, "starting", page = 1, upperBound = System.currentTimeMillis() / 1000L)
        if (cp.upperBound <= 1_033_430_400L) return fail("Last.fm history transfer has an invalid time range", cp)
        var page = cp.page.coerceAtLeast(1)
        var expectedPages: Int? = cp.totalPages.takeIf { it > 0 }
        var expectedTotal: Long? = cp.totalRows.takeIf { it >= 0L }
        var pagesSeen = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val result = LastFM.getRecentTracksPage(sourceUser, 1_033_430_400L, cp.upperBound, page, 200, apiKey, secret)
            val paged = result.getOrElse { return fail("Last.fm page $page failed: ${it.message}", cp.copy(state = "paused", page = page)) }
            delay(1_000L)
            if (!paged.paginationValid || paged.pageNumber != page || paged.pageSize != 200 ||
                paged.items.size + paged.skippedRows > 201 || paged.totalPages !in 0..100_000 || paged.total < 0L ||
                (paged.totalPages == 0 && paged.total != 0L)) {
                return fail("Last.fm page $page returned missing or invalid pagination metadata", cp)
            }
            if (paged.total == 0L && paged.totalPages == 0) {
                cp = cp.copy(totalPages = 0, totalRows = 0, state = "transferring", detail = "No Last.fm history in this date range")
                store.saveCheckpoint(cp)
                break
            }
            val expectedPageCount = expectedPages ?: paged.totalPages
            val expectedRowCount = expectedTotal ?: paged.total
            if (paged.totalPages != expectedPageCount || paged.total != expectedRowCount || page > expectedPageCount) {
                return fail("Last.fm pagination changed during transfer; resume to retry this page", cp.copy(state = "paused", page = page))
            }
            expectedPages = expectedPageCount
            expectedTotal = expectedRowCount
            cp = cp.copy(totalPages = paged.totalPages, totalRows = paged.total)
            store.saveCheckpoint(cp)
            pagesSeen++
            if (pagesSeen > expectedPages) return fail("Last.fm pagination did not advance", cp)
            if (paged.total == 0L) {
                cp = cp.copy(skipped = cp.skipped + paged.skippedRows, state = "transferring")
                store.saveCheckpoint(cp)
                break
            }
            val rows = mutableListOf<ImportedListen>()
            var skipped = paged.skippedRows.toLong()
            for (track in paged.items) {
                if (track.nowPlaying || track.timestamp !in 1_033_430_400L..cp.upperBound || track.name.isBlank() || track.artist.isBlank()) { skipped++; continue }
                rows += ImportedListen(destinationAccountId, "lastfm:$sourceId", track.timestamp, track.artist, track.name, track.album)
            }
            for ((batchIndex, batch) in rows.chunked(500).withIndex()) {
                if (batchIndex < cp.batch) continue
                currentCoroutineContext().ensureActive()
                val status = ListenBrainzManager.submitImportedBatch(token, batch)
                if (status !in 200..299) {
                    val failed = cp.copy(state = "paused", page = page,
                        detail = "ListenBrainz import returned HTTP $status; resume at page $page")
                    if (status in 400..499 && status != 429) {
                        store.saveCheckpoint(failed.copy(state = "failed", rejected = failed.rejected + batch.size, detail = "ListenBrainz rejected a batch (HTTP $status)"))
                        return Result.failure(Data.Builder().putString("error", "ListenBrainz rejected a batch (HTTP $status)").build())
                    }
                    store.saveCheckpoint(failed)
                    return Result.retry()
                }
                cp = cp.copy(submitted = cp.submitted + batch.size, processed = cp.processed + batch.size, batch = batchIndex + 1)
                store.saveCheckpoint(cp)
            }
            cp = cp.copy(page = page + 1, batch = 0, skipped = cp.skipped + skipped, state = "transferring", detail = "Page $page of ${expectedPages}; ${cp.submitted} submitted")
            store.saveCheckpoint(cp)
            setProgress(Data.Builder().putString("phase", "transferring").putInt("page", page).putInt("total_pages", expectedPages!!)
                .putLong("submitted", cp.submitted).putLong("skipped", cp.skipped).build())
            if (page >= expectedPages!!) break
            page++
        }
        cp = cp.copy(state = "completed", page = (expectedPages ?: page) + 1, detail = "${cp.submitted} submitted; ${cp.rejected} rejected; ${cp.skipped} skipped")
        store.saveCheckpoint(cp)
        return Result.success(Data.Builder().putString("result", cp.detail).build())
    }

    private fun fail(message: String, cp: HistoryJobCheckpoint? = null): Result {
        cp?.let { store.saveCheckpoint(it.copy(state = "failed", detail = message.take(240))) }
        return Result.failure(Data.Builder().putString("error", message.take(240)).build())
    }
}

internal data class ArchiveImportCounts(val processed: Long, val inserted: Long, val skipped: Long)

/** Parses monthly exported JSONL directly from ZIP entries, holding only one database batch in memory. */
internal object ListenBrainzExportParser {
    private const val MAX_LINE_CHARS = 1_000_000
    private const val BATCH_SIZE = 500

    suspend fun importArchive(file: File, accountId: String, store: ImportedListenHistory, onProgress: suspend (Long) -> Unit): ArchiveImportCounts {
        var processed = 0L
        var inserted = 0L
        var skipped = 0L
        var decompressedChars = 0L
        val batch = ArrayList<ImportedListen>(BATCH_SIZE)
        ZipInputStream(FileInputStream(file).buffered()).use { zip ->
            var entry = zip.nextEntry
            var entryCount = 0
            while (entry != null) {
                entryCount++
                require(entryCount <= 100_000) { "Export contains too many ZIP entries" }
                if (!entry.isDirectory && entry.name.startsWith("listens/") && entry.name.endsWith(".jsonl")) {
                    val reader = BufferedReader(InputStreamReader(zip, Charsets.UTF_8), 32 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val record = readBoundedLine(reader) ?: break
                        decompressedChars += record.size.toLong() + 1L
                        require(decompressedChars <= 2L * 1024 * 1024 * 1024) { "Unpacked ListenBrainz export exceeds the 2 GiB safety limit" }
                        val line = record.content
                        if (line == null) { skipped++; continue }
                        val row = parseListen(line, accountId)
                        if (row == null) skipped++ else { batch += row; processed++ }
                        if (batch.size >= BATCH_SIZE) {
                            inserted += store.insertBatch(batch); batch.clear(); onProgress(processed)
                        }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        if (batch.isNotEmpty()) { inserted += store.insertBatch(batch); onProgress(processed) }
        return ArchiveImportCounts(processed, inserted, skipped)
    }

    private data class JsonlLine(val content: String?, val size: Int)

    private fun readBoundedLine(reader: BufferedReader): JsonlLine? {
        val line = StringBuilder()
        var size = 0
        var oversized = false
        while (true) {
            val code = reader.read()
            if (code < 0) return if (size == 0) null else JsonlLine(if (oversized) null else line.toString(), size)
            if (code == '\n'.code) return JsonlLine(if (oversized) null else line.toString().removeSuffix("\r"), size)
            size++
            if (!oversized) {
                if (size <= MAX_LINE_CHARS) line.append(code.toChar()) else { oversized = true; line.setLength(0) }
            }
        }
    }

    internal fun parseListen(line: String, accountId: String): ImportedListen? = runCatching {
        val obj = Json.parseToJsonElement(line).jsonObject
        val timestamp = obj["listened_at"]?.jsonPrimitive?.longOrNull?.takeIf { it >= 1_033_430_400L } ?: return null
        val metadata = obj["track_metadata"]?.jsonObject ?: return null
        val artist = metadata["artist_name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val track = metadata["track_name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val release = metadata["release_name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
        val additional = metadata["additional_info"]?.jsonObject
        val mapping = metadata["mbid_mapping"]?.jsonObject
        val mbid = additional?.get("recording_mbid")?.jsonPrimitive?.contentOrNull
            ?: mapping?.get("recording_mbid")?.jsonPrimitive?.contentOrNull
        val caaRelease = mapping?.get("caa_release_mbid")?.jsonPrimitive?.contentOrNull
        val caaId = mapping?.get("caa_id")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val artwork = if (caaRelease?.matches(Regex("[0-9a-fA-F-]{36}")) == true && caaId != null && caaId > 0L) {
            "https://coverartarchive.org/release/$caaRelease/$caaId-250.jpg"
        } else null
        val duration = additional?.get("duration_ms")?.jsonPrimitive?.longOrNull?.takeIf { it in 1..86_400_000L }
        ImportedListen(accountId, "listenbrainz_export", timestamp, artist, track, release, mbid, artwork, duration)
    }.getOrNull()
}
