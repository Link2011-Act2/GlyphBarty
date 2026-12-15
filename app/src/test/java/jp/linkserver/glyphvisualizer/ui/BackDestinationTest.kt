package jp.linkserver.glyphvisualizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackDestinationTest {
    private fun back(screen: Screen, experimental: Boolean = false, detailed: Boolean = false) =
        screen.backDestination(
            settingsReturnScreen = Screen.EXTRAS,
            trackTitleSettingsReturnScreen = Screen.DETAILS,
            updateReturnScreen = Screen.ABOUT,
            experimentalMainUiEnabled = experimental,
            detailedHomeEnabled = detailed
        )

    @Test fun rootsDelegateToSystem() {
        assertNull(back(Screen.MAIN))
        assertNull(back(Screen.WELCOME))
    }

    @Test fun eachOriginIsIndependent() {
        assertEquals(Screen.EXTRAS, back(Screen.SETTINGS))
        assertEquals(Screen.DETAILS, back(Screen.MATRIX_TRACK_TITLE_SETTINGS))
        assertEquals(Screen.ABOUT, back(Screen.UPDATE))
    }

    @Test fun nestedSettingsAndHomeRoutes() {
        assertEquals(Screen.EXPERIMENTAL, back(Screen.GLYPH_INSPECTOR))
        assertEquals(Screen.SETTINGS, back(Screen.EXPERIMENTAL))
        assertEquals(Screen.ABOUT, back(Screen.OSS))
        assertEquals(Screen.SETTINGS, back(Screen.ABOUT))
        assertEquals(Screen.MAIN, back(Screen.EXTRAS))
        assertEquals(Screen.MAIN, back(Screen.DETAILS))
    }

    @Test fun latencyUsesDetailsOnlyWhenSeparate() {
        assertEquals(Screen.MAIN, back(Screen.LATENCY))
        assertEquals(Screen.MAIN, back(Screen.LATENCY, detailed = true))
        assertEquals(Screen.MAIN, back(Screen.LATENCY, experimental = true, detailed = true))
        assertEquals(Screen.DETAILS, back(Screen.LATENCY, experimental = true))
    }
}
