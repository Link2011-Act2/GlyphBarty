package jp.linkserver.glyphvisualizer.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.glyphvisualizer.AppLogger
import jp.linkserver.glyphvisualizer.BuildConfig
import jp.linkserver.glyphvisualizer.R
import jp.linkserver.glyphvisualizer.TrickuildMetadata
import jp.linkserver.glyphvisualizer.ui.theme.GlyphBartyTheme
import org.junit.Rule
import org.junit.Test

class VersionDetailsDialogUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun aboutVersionTapShowsGeneratedMetadataAndBackDismisses() {
        AppLogger.init(InstrumentationRegistry.getInstrumentation().targetContext)
        compose.setContent {
            GlyphBartyTheme(dynamicColor = false) { AboutScreen(onBack = {}) }
        }
        val versionLabel = compose.activity.getString(R.string.about_overview_version_title)
        compose.onNodeWithText(versionLabel).performScrollTo().performClick()
        compose.onNodeWithTag("version_details_version").assertTextEquals(BuildConfig.VERSION_NAME)
        compose.onNodeWithTag("version_details_codename").performScrollTo()
            .assertTextEquals(TrickuildMetadata.CODE_NAME)
        compose.onNodeWithTag("version_details_personality").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("version_details_code").performScrollTo()
            .assertTextEquals(BuildConfig.VERSION_CODE.toString())
        compose.onNodeWithTag("version_details_build").performScrollTo()
            .assertTextEquals(TrickuildMetadata.BUILD_NUMBER)
        compose.onNodeWithTag("version_details_seed").assertDoesNotExist()
        Espresso.pressBack()
        compose.waitUntil {
            compose.onAllNodesWithTag("version_details_dialog").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText(versionLabel).assertIsDisplayed()
    }
}
