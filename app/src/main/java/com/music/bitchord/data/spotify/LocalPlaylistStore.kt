package com.music.bitchord.data.spotify

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.UUID

data class LocalPlaylist(
    val id: String,
    val title: String,
    val songs: List<Song>,
    /** Creation time for generated/local playlists; zero means legacy data. */
    val createdAtEpochMillis: Long = 0L,
    /** Stable generator mode identifier, null for imported/manual playlists. */
    val generationMode: String? = null,
    val isPinned: Boolean = false,
    /** Persisted content URI chosen by the user; null uses the first track's artwork. */
    val customCoverUri: String? = null,
) {
    val browseId: String get() = "local:playlist:$id"
}

object LocalPlaylistStore {
    private const val PREF_NAME = "bitchord_local_playlists"
    private const val KEY_PLAYLISTS = "playlists_json"

    private lateinit var prefs: SharedPreferences
    private val mutationMutex = Mutex()
    private val legacyMutationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _playlists = MutableStateFlow<List<LocalPlaylist>>(emptyList())
    val playlists = _playlists.asStateFlow()
    private val _loadError = MutableStateFlow<String?>(null)
    val loadError = _loadError.asStateFlow()

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        load()
    }

    suspend fun reload() {
        mutationMutex.lock()
        try {
            withContext(Dispatchers.IO) { load() }
        } finally {
            mutationMutex.unlock()
        }
    }

    private fun load() {
        if (!this::prefs.isInitialized) {
            _loadError.value = "Local playlist storage is not initialized"
            return
        }
        try {
            val raw = prefs.getString(KEY_PLAYLISTS, null)
            _playlists.value = if (raw.isNullOrBlank()) emptyList() else LocalPlaylistCodec.decode(raw)
            _loadError.value = null
        } catch (error: Exception) {
            _loadError.value = error.message ?: "Couldn't load local playlists"
        }
    }

    suspend fun savePlaylist(
        title: String,
        songs: List<Song>,
        generationMode: String? = null,
    ): LocalPlaylist = mutate {
        val playlist = LocalPlaylist(
            id = "sp_local_" + UUID.randomUUID(),
            title = title,
            songs = songs.toList(),
            createdAtEpochMillis = System.currentTimeMillis(),
            generationMode = generationMode,
        )
        val updated = listOf(playlist) + _playlists.value
        check(persist(updated)) { "Couldn't save playlist to device storage." }
        _playlists.value = updated
        playlist
    }

    suspend fun deletePlaylist(id: String): Boolean = mutate {
        val current = _playlists.value
        val updated = current.filterNot { it.id == id || it.browseId == id || it.id == id.removePrefix("local:playlist:") }
        if (updated.size == current.size || !persist(updated)) return@mutate false
        _playlists.value = updated
        true
    }

    suspend fun renamePlaylist(id: String, newTitle: String): Boolean = mutate {
        val cleanId = id.removePrefix("local:playlist:").removePrefix("VL")
        val current = _playlists.value
        val index = current.indexOfFirst { it.id == cleanId || it.id == id || it.browseId == id }
        if (index < 0) return@mutate false
        val updated = current.toMutableList().apply {
            this[index] = this[index].copy(title = newTitle)
        }
        if (!persist(updated)) return@mutate false
        _playlists.value = updated
        true
    }

    /** Replaces tracks without changing playlist identity or metadata. */
    suspend fun updatePlaylistSongs(id: String, songs: List<Song>): Boolean = mutate {
        val cleanId = normalizeId(id)
        val current = _playlists.value
        val index = current.indexOfFirst { it.id == cleanId || it.browseId == id }
        if (index < 0) return@mutate false
        val updated = current.toMutableList().apply {
            this[index] = this[index].copy(songs = songs.toList())
        }
        if (!persist(updated)) return@mutate false
        _playlists.value = updated
        true
    }

    /** Adds one catalogue track, rejecting invalid ids and duplicate YouTube identities. */
    suspend fun addSongIfAbsent(id: String, song: Song): Boolean = mutate {
        val cleanId = normalizeId(id)
        val current = _playlists.value
        val index = current.indexOfFirst { it.id == cleanId || it.browseId == id }
        if (index < 0) return@mutate false
        val existing = current[index]
        val updatedSongs = appendUniquePlaylistSong(existing.songs, song) ?: return@mutate false
        val updated = current.toMutableList().apply {
            this[index] = existing.copy(songs = updatedSongs)
        }
        if (!persist(updated)) return@mutate false
        _playlists.value = updated
        true
    }

    suspend fun setPinned(id: String, pinned: Boolean): Boolean = mutate {
        val cleanId = normalizeId(id)
        val current = _playlists.value
        val index = current.indexOfFirst { it.id == cleanId || it.browseId == id }
        if (index < 0) return@mutate false
        val updated = current.toMutableList().apply {
            this[index] = this[index].copy(isPinned = pinned)
        }
        if (!persist(updated)) return@mutate false
        _playlists.value = updated
        true
    }

    suspend fun setCustomCover(id: String, uri: String?): Boolean = mutate {
        val cleanId = normalizeId(id)
        val current = _playlists.value
        val index = current.indexOfFirst { it.id == cleanId || it.browseId == id }
        if (index < 0) return@mutate false
        val updated = current.toMutableList().apply {
            this[index] = this[index].copy(customCoverUri = uri)
        }
        if (!persist(updated)) return@mutate false
        _playlists.value = updated
        true
    }

    suspend fun movePlaylist(id: String, destinationIndex: Int): Boolean = mutate {
        movePlaylistLocked(id, destinationIndex)
    }

    /** Shelf up/down actions stay relative to the live order, even during generation. */
    suspend fun movePlaylistBy(id: String, direction: Int): Boolean = mutate {
        val cleanId = normalizeId(id)
        val from = _playlists.value.indexOfFirst { it.id == cleanId || it.browseId == id }
        if (from < 0) return@mutate false
        movePlaylistLocked(id, from + direction.coerceIn(-1, 1))
    }

    private suspend fun movePlaylistLocked(id: String, destinationIndex: Int): Boolean {
        val cleanId = normalizeId(id)
        val current = _playlists.value
        val from = current.indexOfFirst { it.id == cleanId || it.browseId == id }
        if (from < 0 || current.isEmpty()) return false
        val to = destinationIndex.coerceIn(0, current.lastIndex)
        if (from == to) return true
        val updated = current.toMutableList()
        val moved = updated.removeAt(from)
        updated.add(to, moved)
        if (!persist(updated)) return false
        _playlists.value = updated
        return true
    }

    suspend fun moveSong(id: String, sourceIndex: Int, expectedVideoId: String, direction: Int): Boolean = mutate {
        val cleanId = normalizeId(id)
        val current = _playlists.value
        val index = current.indexOfFirst { it.id == cleanId || it.browseId == id }
        if (index < 0) return@mutate false
        val playlist = current[index]
        val songs = movePlaylistSong(playlist.songs, sourceIndex, expectedVideoId, direction) ?: return@mutate false
        if (songs == playlist.songs) return@mutate true
        val updated = current.toMutableList().apply {
            this[index] = playlist.copy(songs = songs)
        }
        if (!persist(updated)) return@mutate false
        _playlists.value = updated
        true
    }

    suspend fun removeSong(id: String, sourceIndex: Int, expectedVideoId: String): Boolean = mutate {
        val cleanId = normalizeId(id)
        val current = _playlists.value
        val index = current.indexOfFirst { it.id == cleanId || it.browseId == id }
        if (index < 0) return@mutate false
        val playlist = current[index]
        val songs = removePlaylistSong(playlist.songs, sourceIndex, expectedVideoId) ?: return@mutate false
        val updated = current.toMutableList().apply {
            this[index] = playlist.copy(songs = songs)
        }
        if (!persist(updated)) return@mutate false
        _playlists.value = updated
        true
    }

    /**
     * Takes one row of [song] out of the playlist at [browseId]. The first
     * copy, when the playlist holds it twice: rows here carry no per-row id
     * to say which copy was picked, and they play the same either way.
     */
    fun removeSong(browseId: String, song: Song) {
        // Preserve the immediate legacy callback when idle, but never overwrite
        // an add/reorder/save snapshot while a suspending mutation owns the lock.
        if (mutationMutex.tryLock()) {
            try {
                removeLegacySong(browseId, song)
            } finally {
                mutationMutex.unlock()
            }
        } else {
            legacyMutationScope.launch { mutate { removeLegacySong(browseId, song) } }
        }
    }

    private fun removeLegacySong(browseId: String, song: Song) {
        val updated = _playlists.value.map { playlist ->
            if (playlist.browseId != browseId) return@map playlist
            val index = playlist.songs.indexOfFirst { it.videoId == song.videoId }
            if (index < 0) playlist else playlist.copy(songs = playlist.songs.filterIndexed { i, _ -> i != index })
        }
        if (updated == _playlists.value) return
        _playlists.value = updated
        persistNow(updated)
    }

    /** Test seam: sets the in-memory playlists, without device storage. */
    internal fun setPlaylistsForTest(playlists: List<LocalPlaylist>) {
        _playlists.value = playlists
    }

    /**
     * Takes one row of [song] out of the playlist at [browseId]. The first
     * copy, when the playlist holds it twice: rows here carry no per-row id
     * to say which copy was picked, and they play the same either way.
     */
    fun removeSong(browseId: String, song: Song) {
        val updated = _playlists.value.map { playlist ->
            if (playlist.browseId != browseId) return@map playlist
            val index = playlist.songs.indexOfFirst { it.videoId == song.videoId }
            if (index < 0) playlist else playlist.copy(songs = playlist.songs.filterIndexed { i, _ -> i != index })
        }
        _playlists.value = updated
        persist(updated)
    }

    fun getPlaylist(id: String): LocalPlaylist? {
        val cleanId = normalizeId(id)
        return _playlists.value.firstOrNull { it.id == cleanId || it.id == id || it.browseId == id }
    }

    private fun normalizeId(id: String): String =
        id.removePrefix("local:playlist:").removePrefix("VL")

    private suspend fun <T> mutate(block: suspend () -> T): T {
        mutationMutex.lock()
        return try {
            withContext(NonCancellable) { block() }
        } finally {
            mutationMutex.unlock()
        }
    }

    /**
     * The same write as [persist], for the callers that cannot suspend (the
     * one-row removal above). Fire and forget on the calling thread, as the
     * upstream store wrote it.
     */
    private fun persistNow(list: List<LocalPlaylist>) {
        if (!this@LocalPlaylistStore::prefs.isInitialized) return
        val saved = runCatching {
            prefs.edit().putString(KEY_PLAYLISTS, LocalPlaylistCodec.encode(list)).apply()
        }.isSuccess
        if (saved) _loadError.value = null
    }

    private suspend fun persist(list: List<LocalPlaylist>): Boolean = withContext(Dispatchers.IO) {
        if (!this@LocalPlaylistStore::prefs.isInitialized) return@withContext false
        val saved = runCatching {
            prefs.edit().putString(KEY_PLAYLISTS, LocalPlaylistCodec.encode(list)).commit()
        }.getOrDefault(false)
        if (saved) _loadError.value = null
        saved
    }
}


/** Moves one playlist row by its stable video identity without replacing a stale snapshot. */
internal fun movePlaylistSong(
    songs: List<Song>,
    sourceIndex: Int,
    expectedVideoId: String,
    direction: Int,
): List<Song>? {
    val from = if (songs.getOrNull(sourceIndex)?.videoId == expectedVideoId) {
        sourceIndex
    } else {
        songs.indexOfFirst { it.videoId == expectedVideoId }
    }
    if (from < 0) return null
    val to = (from + direction).coerceIn(0, songs.lastIndex)
    if (from == to) return songs
    return songs.toMutableList().apply { add(to, removeAt(from)) }
}

/** Removes one playlist row by its stable video identity. */
internal fun removePlaylistSong(
    songs: List<Song>,
    sourceIndex: Int,
    expectedVideoId: String,
): List<Song>? {
    val index = if (songs.getOrNull(sourceIndex)?.videoId == expectedVideoId) {
        sourceIndex
    } else {
        songs.indexOfFirst { it.videoId == expectedVideoId }
    }
    if (index < 0) return null
    return songs.toMutableList().apply { removeAt(index) }
}

/**
 * Appends a catalogue track to a local playlist, rejecting empty ids, video
 * uploads and duplicate YouTube identities while preserving existing order.
 */
internal fun appendUniquePlaylistSong(existing: List<Song>, candidate: Song): List<Song>? {
    val videoId = candidate.videoId.trim()
    if (videoId.isEmpty() || candidate.isVideo || existing.any { it.videoId.trim() == videoId }) return null
    return existing + candidate.copy(videoId = videoId)
}


/** CSV/M3U serializers for a local playlist; kept pure for unit testing. */
internal object LocalPlaylistExport {
    fun csv(playlist: LocalPlaylist): String = buildString {
        appendLine(csvRow(listOf("title", "artist", "video_id", "duration", "video_url")))
        playlist.songs.forEach { song ->
            appendLine(
                csvRow(
                    listOf(
                        song.title,
                        song.artist,
                        song.videoId,
                        song.durationText.orEmpty(),
                        "https://music.youtube.com/watch?v=${song.videoId}",
                    ),
                ),
            )
        }
    }

    fun m3u(playlist: LocalPlaylist): String = buildString {
        appendLine("#EXTM3U")
        playlist.songs.filter { it.videoId.isNotBlank() && !it.isVideo }.forEach { song ->
            val duration = song.durationText?.split(':')?.map { it.toLongOrNull() }
                ?.takeIf { values -> values.isNotEmpty() && values.all { it != null } }
                ?.let { values ->
                    when (values.size) {
                        2 -> values[0]!! * 60 + values[1]!!
                        3 -> values[0]!! * 3_600 + values[1]!! * 60 + values[2]!!
                        else -> -1L
                    }
                } ?: -1L
            val label = "${song.artist} - ${song.title}".replace('\r', ' ').replace('\n', ' ')
            appendLine("#EXTINF:$duration,$label")
            appendLine("https://music.youtube.com/watch?v=${song.videoId}")
        }
    }

    fun fileName(title: String, extension: String): String {
        val ext = when (extension.lowercase(java.util.Locale.ROOT).removePrefix(".")) {
            "csv" -> "csv"
            "m3u" -> "m3u"
            else -> "txt"
        }
        val invalid = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
        val safeTitle = title.map { if (it in invalid || it.isISOControl()) '_' else it }
            .joinToString("").trim().trim('.').take(80).ifBlank { "Playlist" }
        return "$safeTitle.$ext"
    }

    private fun csvRow(values: List<String>): String = values.joinToString(",") { value ->
        "\"" + value.replace("\"", "\"\"") + "\""
    }
}
