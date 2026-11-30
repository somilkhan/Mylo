package com.music.bitchord

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppDisplayNameTest {
    @Test
    fun appNameMatchesTheBuildFlavor() {
        val expectedName = when (BuildConfig.FLAVOR) {
            "dev" -> "Mylo Dev"
            "prod" -> "Mylo"
            else -> error("Unexpected app flavor: ${BuildConfig.FLAVOR}")
        }

        assertEquals(expectedName, RuntimeEnvironment.getApplication().getString(R.string.app_name))
    }
}
