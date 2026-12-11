package com.music.bitchord.data.scrobbling

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Parsed ListenBrainz listen, preserving the service's millisecond timestamp. */
data class ListenBrainzListen(
    val listenedAt: Long?,
    val artist: String,
    val track: String,
    val release: String?,
    val recordingMsid: String?,
    val releaseMbid: String? = null,
)

data class ListenBrainzArtistStat(val name: String, val listenCount: Long, val artistMbid: String?)
data class ListenBrainzNamedStat(
    val name: String,
    val listenCount: Long,
    val mbid: String?,
    val artistName: String? = null,
)
data class ListenBrainzListeningActivity(val fromTs: Long, val toTs: Long, val listenCount: Long)

/** Successful response or an HTTP/transport/parsing failure; status is retained for callers. */
data class ListenBrainzResult<T>(val value: T?, val statusCode: Int?, val error: String? = null) {
    val isSuccess: Boolean get() = value != null && error == null && statusCode?.let { it in 200..299 } == true
}

/** Pure parsers: tolerate absent or malformed optional fields while rejecting malformed roots. */
object ListenBrainzParser {
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    fun validatedUsername(body: String): String {
        val payload = json.parseToJsonElement(body).jsonObject
        val valid = payload["valid"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true
        val username = payload["user_name"]?.jsonPrimitive?.content?.trim().orEmpty()
        require(valid && username.isNotBlank()) { "ListenBrainz token is invalid or has no account name" }
        return username
    }

    fun recentListens(body: String): List<ListenBrainzListen> {
        val root = json.parseToJsonElement(body).jsonObject
        val listens = root["payload"]?.jsonObject?.get("listens")?.jsonArray
            ?: root["listens"]?.jsonArray ?: JsonArray(emptyList())
        return listens.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val meta = obj["track_metadata"] as? JsonObject ?: return@mapNotNull null
            val additional = meta["additional_info"] as? JsonObject
            val artist = meta.string("artist_name")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val track = meta.string("track_name")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            ListenBrainzListen(obj.long("listened_at")?.times(1000L), artist, track,
                meta.string("release_name"), additional?.string("recording_msid"),
                additional?.string("release_mbid") ?: meta.string("release_mbid"))
        }
    }

    fun artists(body: String): List<ListenBrainzArtistStat> = stats(body).mapNotNull { obj ->
        val name = obj.string("artist_name")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        ListenBrainzArtistStat(name, obj.long("listen_count") ?: 0L, obj.string("artist_mbid"))
    }

    fun namedStats(body: String, nameKey: String, mbidKey: String): List<ListenBrainzNamedStat> =
        stats(body).mapNotNull { obj ->
            val name = obj.string(nameKey)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            ListenBrainzNamedStat(name, obj.long("listen_count") ?: 0L, obj.string(mbidKey), obj.string("artist_name"))
        }

    fun listeningActivity(body: String): List<ListenBrainzListeningActivity> = stats(body).mapNotNull { obj ->
        val from = obj.long("from_ts") ?: return@mapNotNull null
        val to = obj.long("to_ts") ?: return@mapNotNull null
        ListenBrainzListeningActivity(from, to, obj.long("listen_count") ?: 0L)
    }

    private fun stats(body: String): List<JsonObject> {
        val root = json.parseToJsonElement(body).jsonObject
        val payload = root["payload"]?.jsonObject ?: root
        val values = payload["data"]?.jsonObject?.get("artists")?.jsonArray
            ?: payload["data"]?.jsonObject?.get("releases")?.jsonArray
            ?: payload["data"]?.jsonObject?.get("release_groups")?.jsonArray
            ?: payload["data"]?.jsonObject?.get("recordings")?.jsonArray
            ?: payload["data"]?.jsonObject?.get("listening_activity")?.jsonArray
            ?: payload["artists"]?.jsonArray ?: payload["listening_activity"]?.jsonArray
            ?: JsonArray(emptyList())
        return values.mapNotNull { it as? JsonObject }
    }

    private fun JsonObject.string(key: String): String? = runCatching { this[key]?.jsonPrimitive?.content }.getOrNull()
    private fun JsonObject.long(key: String): Long? = runCatching { this[key]?.jsonPrimitive?.content?.toLong() }.getOrNull()
}
