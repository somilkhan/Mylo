package com.music.bitchord.data.scrobbling

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibreFMTest {
    @Test
    fun mobileAuthUsesLowercaseUsernameAndMd5OfPasswordThenMd5OfCombinedValue() {
        assertEquals(
            "76a1a601e276cf8212bf093e5e1c23b0",
            LibreFM.mobileAuthToken(" User@Example.com ", "correct horse"),
        )
    }

    @Test
    fun missingMobileAuthInputsAreRejectedWithoutNetwork() {
        assertTrue(runCatching { LibreFM.mobileAuthToken("", "password") }.isFailure)
        assertTrue(runCatching { LibreFM.mobileAuthToken("username", "") }.isFailure)
    }

    @Test
    fun unsupportedStatisticsPeriodsFailBeforeNetwork() {
        val result = kotlinx.coroutines.runBlocking {
            LibreFM.getTopArtistsChart("alice", "2month")
        }
        assertFalse(result.isSuccess)
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }
}
