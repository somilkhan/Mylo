package com.music.bitchord.data.scrobbling

import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.music.bitchord.data.Http
import com.music.bitchord.BuildConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicLong
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.add

/**
 * ListenBrainz's submit endpoint.
 *
 * The submission methods return a Boolean, but the durable queue
 * ([ScrobbleRetry]) needs to know *why* a submission failed: a 401 is a token
 * the user must replace, while a 503 is worth retrying. [submitListen] is that
 * lower-level entry point and returns the HTTP status; the Boolean methods are
 * thin wrappers over it, so there is one request path rather than two that can
 * drift apart.
 */
object ListenBrainzManager {
    private const val TAG = "ListenBrainzManager"
    private const val API_URL = "https://api.listenbrainz.org/1/submit-listens"
    private const val USER_AGENT = "Mylo/${BuildConfig.VERSION_NAME} (https://github.com/somilkhan/Mylo)"
    private const val MIN_INTERVAL_MS = 1_000L
    private val requestMutex = Mutex()
    private val lastRequestAt = AtomicLong(0L)
    private val serverResetAt = AtomicLong(0L)

    /** Remaining server-requested cooldown, in milliseconds. */
    fun rateLimitResetInMs(): Long = (serverResetAt.get() - System.nanoTime() / 1_000_000L).coerceAtLeast(0L)

    /** No HTTP answer at all: connection refused, timeout, DNS failure. */
    const val HTTP_TRANSPORT_FAILURE = -1

    private const val MIN_LISTEN_TIMESTAMP = 1_033_430_400L

    suspend fun submitPlayingNow(
        token: String,
        song: Song?,
        positionMs: Long,
        durationMsOverride: Long? = null,
        primaryArtistOnly: Boolean = false,
    ): Boolean {
        if (token.isBlank() || song == null) return false
        val durationMs = durationMsOverride ?: parseDurationMs(song.durationText)
        val artist = if (primaryArtistOnly) song.artist.primaryArtist() else song.artist
        val metadata = trackMetadata(artist, song.title, song.albumName, durationMs, "\"position_ms\":$positionMs,")
        val bodyJson = "{\"listen_type\":\"playing_now\",\"payload\":[{$metadata}]}"
        return post(token, bodyJson, "playing_now") in 200..299
    }

    suspend fun submitFinished(
        token: String,
        song: Song?,
        startMs: Long,
        endMs: Long,
        durationMsOverride: Long? = null,
        primaryArtistOnly: Boolean = false,
    ): Boolean {
        if (token.isBlank() || song == null) return false
        val durationMs = durationMsOverride ?: parseDurationMs(song.durationText)
        if (!ScrobbleTiming.isListenBrainzFinishedCountable(startMs, endMs, durationMs.takeIf { it > 0L })) return false
        val artist = if (primaryArtistOnly) song.artist.primaryArtist() else song.artist
        return submitListen(
            token = token,
            artist = artist,
            track = song.title,
            album = song.albumName,
            durationSeconds = durationMs.takeIf { it > 0 }?.div(1000)?.toInt(),
            startMs = startMs,
            endMs = endMs,
            listenedAtSeconds = startMs / 1000L,
        ) in 200..299
    }

    /**
     * Submits one finished listen and reports the HTTP status.
     *
     * Used both by [submitFinished] and by the retry queue, which needs the
     * status to tell a permanent rejection from a temporary one.
     */
    suspend fun submitListen(
        token: String,
        artist: String,
        track: String,
        album: String?,
        durationSeconds: Int?,
        startMs: Long,
        endMs: Long,
        listenedAtSeconds: Long,
    ): Int {
        if (token.isBlank()) return 401
        val durationMs = (durationSeconds ?: 0).coerceAtLeast(0) * 1000L
        var listenedAt = listenedAtSeconds
        if (listenedAt < MIN_LISTEN_TIMESTAMP) {
            listenedAt = System.currentTimeMillis() / 1000L
        }
        val metadata =
            trackMetadata(
                artist = artist,
                track = track,
                album = album,
                durationMs = durationMs,
                extra = "\"start_ms\":$startMs,\"end_ms\":$endMs,",
            )
        val bodyJson = "{\"listen_type\":\"single\",\"payload\":[{\"listened_at\":$listenedAt,$metadata}]}"
        return post(token, bodyJson, "finished")
    }

    private fun trackMetadata(
        artist: String,
        track: String,
        album: String?,
        durationMs: Long,
        extra: String,
    ): String {
        // The API rejects a zero/negative duration_ms, and it is optional — so
        // only send it when it is actually known.
        val durationPart = if (durationMs > 0) "\"duration_ms\":$durationMs," else ""
        val releasePart =
            album
                ?.takeIf { it.isNotBlank() }
                ?.let { "\"release_name\":\"${escapeJson(it)}\"," }
                .orEmpty()
        return "\"track_metadata\":{\"artist_name\":\"${escapeJson(artist)}\"," +
            "\"track_name\":\"${escapeJson(track)}\",$releasePart\"additional_info\":{" +
                "$durationPart$extra\"submission_client\":\"Mylo\"}}"
    }

    private suspend fun post(
        token: String,
        bodyJson: String,
        label: String,
    ): Int =
        withContext(Dispatchers.IO) {
            try {
                awaitRequestSlot()
                Log.d(TAG, "$label: $bodyJson")
                val body = bodyJson.toRequestBody("application/json".toMediaType())
                val request =
                    Request
                        .Builder()
                        .url(API_URL)
                        .post(body)
                        .addHeader("Content-Type", "application/json")
                        .addHeader("Authorization", "Token $token")
                        .addHeader("User-Agent", USER_AGENT)
                        .build()

                Http.client.newCall(request).execute().use { resp ->
                    captureReset(resp.header("X-RateLimit-Reset-In"))
                    if (resp.isSuccessful) {
                        Log.d(TAG, "$label submitted")
                    } else {
                        val bodyText = try { resp.body?.string().orEmpty() } catch (_: Exception) { "" }
                        Log.w(TAG, "$label submit failed: ${resp.code} - $bodyText")
                    }
                    resp.code
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ex: Exception) {
                Log.e(TAG, "$label submit failed", ex)
                HTTP_TRANSPORT_FAILURE
            }
        }

    /** Resolve the public account name from the saved user token. */
    suspend fun validateToken(token: String): ListenBrainzResult<String> {
        if (token.isBlank()) return ListenBrainzResult(null, 401, "ListenBrainz token is missing")
        return get(listOf("1", "validate-token"), emptyMap(), ListenBrainzParser::validatedUsername, token)
    }

    /** Recent history API; the endpoint limits count to 1000. */
    suspend fun getRecentListens(username: String, count: Int = 100): ListenBrainzResult<List<ListenBrainzListen>> =
        get(listOf("1", "user", username, "listens"), mapOf("count" to count.coerceIn(1, 1000).toString()), ListenBrainzParser::recentListens)

    suspend fun getArtists(username: String, count: Int = 25, offset: Int = 0, range: String? = null): ListenBrainzResult<List<ListenBrainzArtistStat>> =
        getStats(username, "artists", count, offset, range, ListenBrainzParser::artists)
    suspend fun getReleases(username: String, count: Int = 25, offset: Int = 0, range: String? = null): ListenBrainzResult<List<ListenBrainzNamedStat>> =
        getStats(username, "releases", count, offset, range) { ListenBrainzParser.namedStats(it, "release_name", "release_mbid") }
    suspend fun getReleaseGroups(username: String, count: Int = 25, offset: Int = 0, range: String? = null): ListenBrainzResult<List<ListenBrainzNamedStat>> =
        getStats(username, "release-groups", count, offset, range) { ListenBrainzParser.namedStats(it, "release_group_name", "release_group_mbid") }
    suspend fun getRecordings(username: String, count: Int = 25, offset: Int = 0, range: String? = null): ListenBrainzResult<List<ListenBrainzNamedStat>> =
        getStats(username, "recordings", count, offset, range) { ListenBrainzParser.namedStats(it, "track_name", "recording_mbid") }
    suspend fun getListeningActivity(username: String, count: Int = 25, offset: Int = 0, range: String? = null): ListenBrainzResult<List<ListenBrainzListeningActivity>> =
        getStats(username, "listening-activity", count, offset, range, ListenBrainzParser::listeningActivity)

    private suspend fun <T> getStats(username: String, endpoint: String, count: Int, offset: Int, range: String?, parse: (String) -> T): ListenBrainzResult<T> {
        val args = mutableMapOf("count" to count.coerceAtLeast(1).toString(), "offset" to offset.coerceAtLeast(0).toString())
        range?.takeIf(String::isNotBlank)?.let { args["range"] = it }
        return get(listOf("1", "stats", "user", username, endpoint), args, parse)
    }

    private suspend fun <T> get(pathSegments: List<String>, params: Map<String, String>, parse: (String) -> T, token: String? = null): ListenBrainzResult<T> = withContext(Dispatchers.IO) {
        try {
            awaitRequestSlot()
            val url = apiUrl(pathSegments, params)
            val request = Request.Builder().url(url).get()
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
            token?.let { request.header("Authorization", "Token $it") }
            val req = request.build()
            Http.client.newCall(req).execute().use { response ->
                captureReset(response.header("X-RateLimit-Reset-In"))
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    ListenBrainzResult(null, response.code, "ListenBrainz HTTP ${response.code}")
                } else {
                    val bodyError = if (response.code == 204) null
                    else nonJsonResponseError(response.code, response.header("Content-Type"), text)
                    if (bodyError != null) {
                        ListenBrainzResult(null, response.code, bodyError)
                    } else try {
                        ListenBrainzResult(parse(if (response.code == 204) "{}" else text), response.code)
                    } catch (e: Exception) {
                        ListenBrainzResult(null, response.code, "Invalid ListenBrainz JSON response: ${e.message?.substringBefore(" JSON input:") ?: "malformed JSON"}")
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) { ListenBrainzResult(null, null, e.message ?: "ListenBrainz request failed") }
    }

    data class ExportJob(val id: Long, val status: String, val progress: String? = null, val availableUntil: String? = null)

    suspend fun listExports(token: String): ListenBrainzResult<List<ExportJob>> = get(
        listOf("1", "export", "list"), emptyMap(), { body ->
            val root = Json.parseToJsonElement(body)
            val jobs = when (root) {
                is JsonArray -> root
                is JsonObject -> root["exports"]?.jsonArray ?: JsonArray(emptyList())
                else -> JsonArray(emptyList())
            }
            jobs.mapNotNull(::parseExport)
        }, token,
    )

    suspend fun createExport(token: String): ListenBrainzResult<ExportJob> = requestJson(
        listOf("1", "export"), token, "POST", "{}".toByteArray(Charsets.UTF_8), ::parseExportResponse,
    )

    suspend fun getExport(token: String, exportId: Long): ListenBrainzResult<ExportJob> = get(
        listOf("1", "export", exportId.toString()), emptyMap(), ::parseExportResponse, token,
    )

    /** ZIP downloads are not range-resumable. Retain exportId and restart this file after interruption. */
    suspend fun downloadExport(token: String, exportId: Long, target: File): ListenBrainzResult<Long> = withContext(Dispatchers.IO) {
        try {
            awaitRequestSlot()
            val request = Request.Builder().url(apiUrl(listOf("1", "export", exportId.toString(), "download"), emptyMap()))
                .get().header("Authorization", "Token $token").header("User-Agent", USER_AGENT).build()
            Http.client.newCall(request).execute().use { response ->
                captureReset(response.header("X-RateLimit-Reset-In"))
                if (!response.isSuccessful) return@withContext ListenBrainzResult(null, response.code, "ListenBrainz export download HTTP ${response.code}")
                val body = response.body ?: return@withContext ListenBrainzResult(null, response.code, "ListenBrainz export was empty")
                target.parentFile?.mkdirs()
                var count = 0L
                target.outputStream().buffered().use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            count += read
                            if (count > 2L * 1024 * 1024 * 1024) return@withContext ListenBrainzResult(null, response.code, "ListenBrainz export exceeds the 2 GiB safety limit")
                            output.write(buffer, 0, read)
                        }
                    }
                }
                ListenBrainzResult(count, response.code)
            }
        } catch (cancelled: CancellationException) { target.delete(); throw cancelled }
        catch (e: Exception) { target.delete(); ListenBrainzResult(null, null, e.message ?: "ListenBrainz export download failed") }
    }

    /** Send a bounded historical import request, never the live single-listen endpoint. */
    suspend fun submitImportedBatch(token: String, listens: List<ImportedListen>): Int {
        require(listens.isNotEmpty() && listens.size <= 1000)
        val json = buildJsonObject {
            put("listen_type", "import")
            put("payload", buildJsonArray {
                listens.forEach { row -> add(buildJsonObject {
                    put("listened_at", row.listenedAt)
                    put("track_metadata", buildJsonObject {
                        put("artist_name", row.artist); put("track_name", row.track)
                        row.release?.takeIf(String::isNotBlank)?.let { put("release_name", it) }
                        row.recordingMbid?.takeIf(String::isNotBlank)?.let { mbid ->
                            put("additional_info", buildJsonObject { put("recording_mbid", mbid) })
                        }
                    })
                }) }
            })
        }.toString()
        require(json.toByteArray(Charsets.UTF_8).size < 9_000_000) { "ListenBrainz import batch exceeds the safe request size" }
        return postHistorical(listOf("1", "submit-listens"), token, json)
    }

    private fun parseExportResponse(body: String): ExportJob = parseExport(Json.parseToJsonElement(body))
        ?: error("ListenBrainz export response omitted export_id or status")

    private fun parseExport(value: JsonElement): ExportJob? = runCatching {
        val obj = value.jsonObject
        ExportJob(obj["export_id"]?.jsonPrimitive?.longOrNull ?: return null,
            obj["status"]?.jsonPrimitive?.contentOrNull ?: return null,
            obj["progress"]?.jsonPrimitive?.contentOrNull,
            obj["available_until"]?.jsonPrimitive?.contentOrNull)
    }.getOrNull()

    private suspend fun postHistorical(path: List<String>, token: String, bodyText: String): Int = withContext(Dispatchers.IO) {
        try {
            awaitRequestSlot()
            val request = Request.Builder().url(apiUrl(path, emptyMap())).post(bodyText.toRequestBody("application/json".toMediaType()))
                .header("Authorization", "Token $token").header("User-Agent", USER_AGENT).build()
            Http.client.newCall(request).execute().use { response ->
                captureReset(response.header("X-RateLimit-Reset-In")); response.code
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { HTTP_TRANSPORT_FAILURE }
    }

    private suspend fun <T> requestJson(path: List<String>, token: String, method: String, body: ByteArray, parse: (String) -> T): ListenBrainzResult<T> = withContext(Dispatchers.IO) {
        try {
            awaitRequestSlot()
            val request = Request.Builder().url(apiUrl(path, emptyMap()))
                .method(method, body.toRequestBody("application/json".toMediaType()))
                .header("Authorization", "Token $token").header("User-Agent", USER_AGENT).build()
            Http.client.newCall(request).execute().use { response ->
                captureReset(response.header("X-RateLimit-Reset-In"))
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) ListenBrainzResult(null, response.code, "ListenBrainz HTTP ${response.code}")
                else try { ListenBrainzResult(parse(text), response.code) }
                catch (e: Exception) { ListenBrainzResult(null, response.code, e.message ?: "Invalid export response") }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) { ListenBrainzResult(null, null, e.message ?: "ListenBrainz request failed") }
    }

    internal fun apiUrl(pathSegments: List<String>, params: Map<String, String>): okhttp3.HttpUrl =
        okhttp3.HttpUrl.Builder().scheme("https").host("api.listenbrainz.org").apply {
            pathSegments.forEach { addPathSegment(it) }
            params.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()

    internal fun nonJsonResponseError(statusCode: Int, contentType: String?, body: String): String? {
        val trimmed = body.trimStart()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) return null
        val isHtml = contentType?.contains("text/html", ignoreCase = true) == true ||
            trimmed.startsWith("<!doctype html", ignoreCase = true) ||
            trimmed.startsWith("<html", ignoreCase = true)
        return if (isHtml) {
            "ListenBrainz returned an HTML verification/error page (HTTP $statusCode) instead of API JSON. The API endpoint is temporarily unavailable; retry later."
        } else {
            "ListenBrainz returned a non-JSON response (HTTP $statusCode${contentType?.let { ", $it" }.orEmpty()})."
        }
    }

    private suspend fun awaitRequestSlot() = requestMutex.withLock {
        while (true) {
            val now = System.nanoTime() / 1_000_000L
            val waitMs = maxOf(lastRequestAt.get() + MIN_INTERVAL_MS - now, serverResetAt.get() - now)
            if (waitMs <= 0L) { lastRequestAt.set(now); return@withLock }
            delay(waitMs)
        }
    }
    private fun captureReset(value: String?) {
        val seconds = value?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: return
        serverResetAt.set(System.nanoTime() / 1_000_000L + seconds * 1_000L)
    }
    private fun parseDurationMs(text: String?): Long {
        if (text == null) return 0L
        val parts = text.split(":")
        if (parts.size != 2) return 0L
        val minutes = parts[0].toLongOrNull() ?: return 0L
        val seconds = parts[1].toLongOrNull() ?: return 0L
        return (minutes * 60 + seconds) * 1000
    }

    internal fun escapeJson(s: String): String =
        buildString {
            for (c in s) {
                when (c) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
                }
            }
        }
}
