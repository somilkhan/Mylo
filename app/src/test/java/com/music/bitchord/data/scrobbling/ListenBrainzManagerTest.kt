package com.music.bitchord.data.scrobbling

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class ListenBrainzManagerTest {

    @Test
    fun escapedStringsParseBackToTheSameText() {
        val tricky = "quote\" back\\slash tab\t cr\r lf\n bell\u0007 nul\u0000 ff\u000C bs\b unicode ünï ✓"
        val wrapped = "{\"v\":\"${ListenBrainzManager.escapeJson(tricky)}\"}"

        val parsed = Json.parseToJsonElement(wrapped).jsonObject["v"]!!.jsonPrimitive.content

        assertEquals(tricky, parsed)
    }

    @Test
    fun plainTextIsUnchanged() {
        assertEquals("Hello World", ListenBrainzManager.escapeJson("Hello World"))
    }

    @Test
    fun parsesRecentListensAndSkipsEntriesMissingRequiredMetadata() {
        val body = """{"payload":{"listens":[{"listened_at":123,"track_metadata":{"artist_name":"A","track_name":"T","release_name":"R","additional_info":{"recording_msid":"id","release_mbid":"release-id"}}},{"track_metadata":{"track_name":"missing artist"}}]}}"""
        val result = ListenBrainzParser.recentListens(body)
        assertEquals(1, result.size)
        assertEquals("A", result.single().artist)
        assertEquals("T", result.single().track)
        assertEquals("R", result.single().release)
        assertEquals("id", result.single().recordingMsid)
        assertEquals("release-id", result.single().releaseMbid)
        assertEquals(123_000L, result.single().listenedAt)
    }

    @Test
    fun parsesStatsWithAbsentOptionalFieldsAndEmptyResponse() {
        assertEquals(0, ListenBrainzParser.artists("{}\n").size)
        val result = ListenBrainzParser.artists("""{"payload":{"data":{"artists":[{"artist_name":"A","listen_count":8}]}}}""")
        assertEquals("A", result.single().name)
        assertEquals(8L, result.single().listenCount)
        assertEquals(null, result.single().artistMbid)
    }

    @Test
    fun topRecordingStatsRetainArtistAndRecordingIdentity() {
        val result = ListenBrainzParser.namedStats(
            """{"payload":{"data":{"recordings":[{"track_name":"Song","artist_name":"Artist","recording_mbid":"recording-id","listen_count":12}]}}}""",
            "track_name",
            "recording_mbid",
        ).single()

        assertEquals("Song", result.name)
        assertEquals("Artist", result.artistName)
        assertEquals("recording-id", result.mbid)
        assertEquals(12L, result.listenCount)
    }

    @Test
    fun listeningActivityRetainsPeriodBucketsForDashboard() {
        val activity = ListenBrainzParser.listeningActivity(
            """{"payload":{"data":{"listening_activity":[{"from_ts":100,"to_ts":199,"listen_count":7}]}}}""",
        )

        assertEquals(1, activity.size)
        assertEquals(100L, activity.single().fromTs)
        assertEquals(199L, activity.single().toTs)
        assertEquals(7L, activity.single().listenCount)
    }

    @Test
    fun validatesTokenResponseAndExtractsRemoteUsername() {
        assertEquals("my-user", ListenBrainzParser.validatedUsername("""{"valid":true,"user_name":" my-user "}"""))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidTokenResponse() {
        ListenBrainzParser.validatedUsername("""{"valid":false,"user_name":"my-user"}""")
    }

    @Test(expected = IllegalArgumentException::class)
    fun malformedJsonIsReportedByPureParser() {
        ListenBrainzParser.recentListens("not-json")
    }

    @Test
    fun statsUsernameIsEncodedAsOnePathSegment() {
        val url = ListenBrainzManager.apiUrl(
            listOf("1", "stats", "user", "alice/music", "artists"),
            mapOf("range" to "all_time"),
        )

        assertEquals("/1/stats/user/alice%2Fmusic/artists", url.encodedPath)
        assertEquals("all_time", url.queryParameter("range"))
    }

    @Test
    fun htmlVerificationPageIsReportedAsUpstreamApiFailureNotMalformedJson() {
        val error = ListenBrainzManager.nonJsonResponseError(
            200,
            "text/html; charset=utf-8",
            "<!DOCTYPE html><html><head></head></html>",
        )

        assertEquals(true, error?.contains("HTML verification/error page") == true)
        assertEquals(true, error?.contains("retry later") == true)
    }

    @Test
    fun jsonContentIsNotMistakenForAnHtmlError() {
        assertEquals(null, ListenBrainzManager.nonJsonResponseError(200, "application/json", "{\"payload\":{}}"))
    }
}
