package jp.linkserver.glyphvisualizer.ui
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import jp.linkserver.glyphvisualizer.R
import jp.linkserver.goldy.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
class GoldyAboutActionsTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    @Test fun catalogChangeReplacesTheEarlierManualResult() {
        var state by mutableStateOf(GoldyState())
        compose.setContent { MaterialTheme { AboutScreen(onBack = {}, updateState = state,
            onCheckForUpdates = { CheckOutcome.UpToDate.also { state = GoldyState(lastOutcome = it) } }) } }
        fun label(id: Int) = compose.activity.getString(id)
        compose.onNodeWithText(label(R.string.about_update_check_button)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(CheckOutcome.UpToDate, state.lastOutcome) }
        compose.runOnIdle { state = GoldyState(lastOutcome = CheckOutcome.NoEligibleRelease) }
        compose.onNodeWithText(label(R.string.about_update_no_eligible)).performScrollTo().assertIsDisplayed()
    }
    @Test fun availableAndSavedUpdatesShowOnlyTheViewAction() {
        val candidate=UpdateCandidate(GitHubRelease(701,"v99.0.0-Release",url="https://github.com/example/app/releases/tag/v99.0.0-Release"))
        var available: UpdateCandidate? by mutableStateOf(null)
        var saved by mutableStateOf(false)
        var checks=0;var opens=0
        val check: suspend () -> CheckOutcome={checks++;available=candidate;CheckOutcome.Available(candidate)}
        compose.setContent { MaterialTheme { AboutScreen(onBack={}, updateState=GoldyState(availableUpdate=available), hasSavedUpdate=saved,
            onOpenUpdateCenter={opens++}, onUpdateAvailable={opens++}, onCheckForUpdates=check) } }
        fun label(id:Int)=compose.activity.getString(id)
        compose.onNodeWithText(label(R.string.about_update_not_checked)).assertExists()
        compose.onNodeWithText(label(R.string.about_update_check_button)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1,checks);assertEquals(0,opens) }
        compose.onNodeWithText(compose.activity.getString(R.string.about_update_available, candidate.release.tag))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.about_update_not_checked)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.about_update_check_button)).assertDoesNotExist()
        compose.onAllNodesWithText(label(R.string.goldy_update_view)).assertCountEquals(1)
        compose.onNodeWithText(label(R.string.goldy_update_view)).performScrollTo().performClick()
        assertEquals(1,opens)
        // Pending APK / paused or restoring transfer remains accessible without a catalog candidate.
        compose.runOnIdle { available=null;saved=true }
        compose.onAllNodesWithText(label(R.string.goldy_update_view)).assertCountEquals(1)
        compose.onNodeWithText(label(R.string.goldy_update_view)).performScrollTo().performClick()
        assertEquals(2,opens);assertEquals(1,checks)
        compose.onNodeWithText(label(R.string.about_update_check_button)).assertDoesNotExist()
    }
}
