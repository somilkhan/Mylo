package com.music.bitchord.data.scrobbling

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.post
import io.ktor.client.request.headers
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Parameters
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import com.music.bitchord.BuildConfig
import java.security.MessageDigest
import java.util.Locale

/**
 * Libre.fm's current GNU FM 2.0 API client. It intentionally owns no Last.fm
 * runtime configuration or credentials: the two services have independent
 * sessions and use different mobile-auth parameters.
 */
object LibreFM {
    const val API_ENDPOINT = "https://libre.fm/2.0/"

    @Serializable
    data class Session(val name: String, val key: String, val subscriber: Int = 0)

    @Serializable
    data class Authentication(val session: Session)

    @Serializable
    data class ApiError(val error: Int, val message: String)

    class LibreFmException(val code: Int, override val message: String) : Exception(message)

    private val json = Json { isLenient = true; ignoreUnknownKeys = true }

    private val client by lazy {
        HttpClient(OkHttp) {
            install(ContentNegotiation) { json(json) }
            expectSuccess = false
        }
    }

    /** GNU FM's mobile protocol expects md5(lowercase username + md5(password)). */
    internal fun mobileAuthToken(username: String, password: String): String {
        val normalizedName = username.trim().lowercase(Locale.ROOT)
        require(normalizedName.isNotEmpty()) { "Libre.fm username is missing" }
        require(password.isNotEmpty()) { "Libre.fm password is missing" }
        return md5(normalizedName + md5(password))
    }

    /** Authenticate using GNU FM's `auth.getMobileSession` `authtoken` parameter. */
    suspend fun getMobileSession(username: String, password: String): Result<Authentication> = result {
        val cleanUsername = username.trim()
        postAndDecode(
            method = "auth.getMobileSession",
            extra = mapOf("username" to cleanUsername, "authtoken" to mobileAuthToken(cleanUsername, password)),
        )
    }

    suspend fun updateNowPlaying(
        sessionKey: String,
        artist: String,
        track: String,
        album: String? = null,
        trackNumber: Int? = null,
        durationSeconds: Int? = null,
    ): Result<Unit> = result {
        requireSession(sessionKey)
        requireTrack(artist, track)
        postAndRead(
            "track.updateNowPlaying",
            sessionKey = sessionKey,
            extra = buildMap {
                put("artist", artist)
                put("track", track)
                album?.takeIf(String::isNotBlank)?.let { put("album", it) }
                trackNumber?.let { put("trackNumber", it.toString()) }
                durationSeconds?.takeIf { it > 0 }?.let { put("duration", it.toString()) }
            },
        )
        Unit
    }

    suspend fun scrobble(
        sessionKey: String,
        artist: String,
        track: String,
        timestampSeconds: Long,
        album: String? = null,
        trackNumber: Int? = null,
        durationSeconds: Int? = null,
    ): Result<Unit> = result {
        requireSession(sessionKey)
        requireTrack(artist, track)
        val response = postAndRead(
            "track.scrobble",
            sessionKey = sessionKey,
            extra = buildMap {
                put("artist[0]", artist)
                put("track[0]", track)
                put("timestamp[0]", timestampSeconds.toString())
                album?.takeIf(String::isNotBlank)?.let { put("album[0]", it) }
                trackNumber?.let { put("trackNumber[0]", it.toString()) }
                durationSeconds?.takeIf { it > 0 }?.let { put("duration[0]", it.toString()) }
            },
        )
        validateScrobbleResponse(response)
    }

    private fun validateScrobbleResponse(raw: String) {
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: throw LibreFmException(16, "Libre.fm returned an invalid scrobble response")
        val scrobbles = root["scrobbles"] as? JsonObject
            ?: throw LibreFmException(16, "Libre.fm returned no scrobble result")
        val attributes = scrobbles["@attr"] as? JsonObject
        val accepted = attributes?.get("accepted")?.jsonPrimitive?.content?.toIntOrNull()
        val ignored = attributes?.get("ignored")?.jsonPrimitive?.content?.toIntOrNull()
        if ((accepted ?: 0) > 0 && (ignored ?: 0) == 0) return
        val rows = when (val value = scrobbles["scrobble"]) {
            is kotlinx.serialization.json.JsonArray -> value.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(value)
            else -> emptyList()
        }
        val ignoredCode = rows.firstNotNullOfOrNull { row ->
            (row["ignoredMessage"] as? JsonObject)?.get("code")?.jsonPrimitive?.content?.toIntOrNull()
        } ?: 0
        val message = rows.firstNotNullOfOrNull { row ->
            (row["ignoredMessage"] as? JsonObject)?.get("#text")?.jsonPrimitive?.contentOrNull
        } ?: "Libre.fm did not accept the scrobble"
        throw LibreFmException(ignoredCode, message)
    }

    /** GNU FM currently implements `user.getinfo`; returns remote Libre.fm totals only. */
    suspend fun getUserStats(username: String): Result<LastFM.UserStats> = result {
        val user = requireUsername(username)
        parseLastFmUserStats(postStatsAndRead("user.getinfo", extra = mapOf("user" to user)))
            ?: error("Libre.fm returned an invalid user profile")
    }

    /** Current GNU FM method map supports top artists and tracks, but not top albums. */
    suspend fun getTopArtistsChart(
        username: String,
        period: String,
        limit: Int = 50,
        page: Int = 1,
    ): Result<LastFM.PagedResult<LastFM.RankedArtist>> = result {
        requirePeriod(period)
        parseLastFmTopArtistsPage(
            postStatsAndRead("user.gettopartists", extra = chartParams(username, period, limit, page)),
        )
    }

    suspend fun getTopTracksChart(
        username: String,
        period: String,
        limit: Int = 50,
        page: Int = 1,
    ): Result<LastFM.PagedResult<LastFM.RankedTrack>> = result {
        requirePeriod(period)
        parseLastFmTopTracksPage(
            postStatsAndRead("user.gettoptracks", extra = chartParams(username, period, limit, page)),
        )
    }

    suspend fun getRecentTracks(
        username: String,
        limit: Int = 50,
        page: Int = 1,
        fromEpochSeconds: Long? = null,
        toEpochSeconds: Long? = null,
    ): Result<LastFM.PagedResult<LastFM.RecentTrack>> = result {
        requireUsername(username)
        require(limit in 1..200 && page >= 1) { "Invalid Libre.fm history page" }
        val response = postStatsAndRead(
            "user.getrecenttracks",
            extra = buildMap {
                put("user", username.trim())
                put("limit", limit.toString())
                put("page", page.toString())
                fromEpochSeconds?.let { put("from", it.toString()) }
                toEpochSeconds?.let { put("to", it.toString()) }
            },
        )
        parseLastFmRecentTracksPage(response)
    }

    /** GNU FM exposes API errors as {"error":{"code":"…","#text":"…"}}. */
    internal fun parseApiError(body: String): LibreFmException? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val error = root["error"] ?: return null
        val errorObject = error as? JsonObject
        val code = errorObject?.get("code")?.stringValue()?.toIntOrNull()
            ?: runCatching { error.jsonPrimitive.content.toInt() }.getOrNull()
            ?: 16
        val message = errorObject?.get("#text")?.stringValue()
            ?: root["message"]?.stringValue()
            ?: "Libre.fm API error $code"
        return LibreFmException(code, message)
    }

    private fun kotlinx.serialization.json.JsonElement.stringValue(): String? =
        runCatching { jsonPrimitive.contentOrNull }.getOrNull()

    /** Code 16 is a transient API-side error. Read-only Stats methods are safe to retry once. */
    private suspend fun postStatsAndRead(method: String, extra: Map<String, String>): String {
        repeat(2) { attempt ->
            try {
                return postAndRead(method, extra = extra)
            } catch (error: LibreFmException) {
                if (error.code != 16 || attempt == 1) throw error
                delay(750L)
            }
        }
        error("Libre.fm Stats request failed")
    }

    private fun chartParams(username: String, period: String, limit: Int, page: Int): Map<String, String> {
        requireUsername(username)
        require(limit in 1..200 && page >= 1) { "Invalid Libre.fm chart page" }
        return mapOf("user" to username.trim(), "period" to period, "limit" to limit.toString(), "page" to page.toString())
    }

    private fun requirePeriod(period: String) {
        require(period in setOf("overall", "7day", "1month", "3month", "6month", "12month")) {
            "Unsupported Libre.fm statistics period"
        }
    }

    private fun requireUsername(username: String): String = username.trim().also {
        require(it.isNotEmpty()) { "Libre.fm username is missing" }
    }

    private fun requireTrack(artist: String, track: String) {
        require(artist.isNotBlank()) { "Artist is missing" }
        require(track.isNotBlank()) { "Track is missing" }
    }

    private fun requireSession(sessionKey: String) {
        require(sessionKey.isNotBlank()) { "Libre.fm session key is missing" }
    }

    private suspend inline fun <reified T> postAndDecode(
        method: String,
        sessionKey: String? = null,
        extra: Map<String, String> = emptyMap(),
    ): T = json.decodeFromString(postAndRead(method, sessionKey, extra))

    private suspend fun postAndRead(
        method: String,
        sessionKey: String? = null,
        extra: Map<String, String> = emptyMap(),
    ): String {
        val response = client.post(API_ENDPOINT) {
            headers { append(HttpHeaders.UserAgent, "Mylo/${BuildConfig.VERSION_NAME} (https://github.com/somilkhan/Mylo)") }
            setBody(FormDataContent(Parameters.build {
                append("method", method)
                sessionKey?.let { append("sk", it) }
                extra.forEach { (key, value) -> append(key, value) }
                append("format", "json")
            }))
        }
        val body = response.bodyAsText()
        if (!response.status.isSuccess()) throw LibreFmException(response.status.value, response.status.description)
        parseApiError(body)?.let { throw it }
        return body
    }

    private suspend fun <T> result(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    private fun md5(value: String): String = MessageDigest.getInstance("MD5")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(Locale.ROOT, it) }
}
