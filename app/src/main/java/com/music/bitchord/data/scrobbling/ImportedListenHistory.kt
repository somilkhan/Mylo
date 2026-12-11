package com.music.bitchord.data.scrobbling

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest

/** ListenBrainz imports are kept separate from the device-only ListeningHistory journal. */
data class ImportedListen(
    val accountId: String,
    val source: String,
    val listenedAt: Long,
    val artist: String,
    val track: String,
    val release: String? = null,
    val recordingMbid: String? = null,
    val artworkUrl: String? = null,
    val durationMs: Long? = null,
) {
    val stableId: String get() = stableListenId(accountId, source, listenedAt, artist, track, release, recordingMbid)
}

data class HistoryJobCheckpoint(
    val jobKey: String,
    val accountId: String,
    val kind: String,
    val state: String,
    val exportId: Long? = null,
    val page: Int = 1,
    val batch: Int = 0,
    val totalPages: Int = 0,
    val totalRows: Long = -1,
    val upperBound: Long = 0,
    val processed: Long = 0,
    val submitted: Long = 0,
    val rejected: Long = 0,
    val skipped: Long = 0,
    val detail: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

internal fun stableListenId(
    accountId: String, source: String, listenedAt: Long, artist: String, track: String,
    release: String?, recordingMbid: String?,
): String {
    val key = listOf(accountId, source, listenedAt.toString(), artist.trim(), track.trim(), release.orEmpty().trim(), recordingMbid.orEmpty())
        .joinToString("\u001f") { it.lowercase() }
    return MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

class ImportedListenHistory(context: Context) : SQLiteOpenHelper(context.applicationContext, "mylo_imported_listens.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE listens (
            stable_id TEXT PRIMARY KEY NOT NULL, account_id TEXT NOT NULL, source TEXT NOT NULL,
            listened_at INTEGER NOT NULL, artist TEXT NOT NULL, track TEXT NOT NULL,
            release TEXT, recording_mbid TEXT, artwork_url TEXT, duration_ms INTEGER, imported_at INTEGER NOT NULL
        )""")
        db.execSQL("CREATE INDEX listens_account_time ON listens(account_id, listened_at DESC)")
        db.execSQL("""CREATE TABLE jobs (
            job_key TEXT PRIMARY KEY NOT NULL, account_id TEXT NOT NULL, kind TEXT NOT NULL,
            state TEXT NOT NULL, export_id INTEGER, page INTEGER NOT NULL, upper_bound INTEGER NOT NULL,
            processed INTEGER NOT NULL, submitted INTEGER NOT NULL, rejected INTEGER NOT NULL,
            skipped INTEGER NOT NULL, detail TEXT, updated_at INTEGER NOT NULL, batch INTEGER NOT NULL DEFAULT 0,
            total_pages INTEGER NOT NULL DEFAULT 0, total_rows INTEGER NOT NULL DEFAULT -1
        )""")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized
    fun insertBatch(rows: List<ImportedListen>): Int {
        if (rows.isEmpty()) return 0
        val db = writableDatabase
        var inserted = 0
        db.beginTransaction()
        try {
            rows.forEach { row ->
                val values = ContentValues().apply {
                    put("stable_id", row.stableId); put("account_id", row.accountId); put("source", row.source)
                    put("listened_at", row.listenedAt); put("artist", row.artist); put("track", row.track)
                    put("release", row.release); put("recording_mbid", row.recordingMbid); put("artwork_url", row.artworkUrl)
                    if (row.durationMs == null) putNull("duration_ms") else put("duration_ms", row.durationMs)
                    put("imported_at", System.currentTimeMillis())
                }
                if (db.insertWithOnConflict("listens", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L) inserted++
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return inserted
    }

    @Synchronized
    fun saveCheckpoint(c: HistoryJobCheckpoint) {
        val values = ContentValues().apply {
            put("job_key", c.jobKey); put("account_id", c.accountId); put("kind", c.kind); put("state", c.state)
            if (c.exportId == null) putNull("export_id") else put("export_id", c.exportId)
            put("page", c.page); put("upper_bound", c.upperBound); put("processed", c.processed)
            put("batch", c.batch)
            put("total_pages", c.totalPages); put("total_rows", c.totalRows)
            put("submitted", c.submitted); put("rejected", c.rejected); put("skipped", c.skipped)
            put("detail", c.detail); put("updated_at", c.updatedAt)
        }
        writableDatabase.insertWithOnConflict("jobs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun checkpoint(jobKey: String): HistoryJobCheckpoint? = readableDatabase.rawQuery(
        "SELECT job_key,account_id,kind,state,export_id,page,upper_bound,processed,submitted,rejected,skipped,detail,updated_at,batch,total_pages,total_rows FROM jobs WHERE job_key=?",
        arrayOf(jobKey),
    ).use { c -> if (!c.moveToFirst()) null else HistoryJobCheckpoint(
        jobKey = c.getString(0), accountId = c.getString(1), kind = c.getString(2), state = c.getString(3),
        exportId = if (c.isNull(4)) null else c.getLong(4), page = c.getInt(5), upperBound = c.getLong(6),
        processed = c.getLong(7), submitted = c.getLong(8), rejected = c.getLong(9), skipped = c.getLong(10),
        detail = if (c.isNull(11)) null else c.getString(11), updatedAt = c.getLong(12), batch = c.getInt(13),
        totalPages = c.getInt(14), totalRows = c.getLong(15),
    ) }

    @Synchronized
    fun listenCount(accountId: String): Long = readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM listens WHERE account_id=?", arrayOf(accountId),
    ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
}

/** Only a one-way digest is persisted, never an account token or session key. */
internal fun accountFingerprint(provider: String, account: String): String = stableListenId(
    "account", provider, 0, account.trim().lowercase(), "", null, null,
)
