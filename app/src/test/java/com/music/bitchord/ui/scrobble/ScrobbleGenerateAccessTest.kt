package com.music.bitchord.ui.scrobble

import com.music.bitchord.R
import com.music.bitchord.data.generate.PlaylistGenerationMode
import org.junit.Assert.assertEquals
import org.junit.Test

class ScrobbleGenerateAccessTest {
    @Test
    fun tagTopRequiresLastFmBeforeTheUserOpensItsForm() {
        val disconnected = GenerateAccounts(
            lastFmConnected = false,
            lastFmUsername = "",
            youTubeMusicSignedIn = true,
        )
        val connected = GenerateAccounts(
            lastFmConnected = true,
            lastFmUsername = "listener",
            youTubeMusicSignedIn = true,
        )

        assertEquals(R.string.scrobble_gen_needs_lastfm, disconnected.blockedReason(PlaylistGenerationMode.TAG_TOP))
        assertEquals(null, connected.blockedReason(PlaylistGenerationMode.TAG_TOP))
    }
}
