package jp.linkserver.glyphvisualizer.update

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.glyphvisualizer.R
import jp.linkserver.glyphvisualizer.ui.UpdateOverviewContent
import jp.linkserver.goldy.ApkInstaller
import jp.linkserver.goldy.UpdateCandidate
import jp.linkserver.goldy.R as GoldR
import jp.linkserver.goldy.compose.DownloadProgressFormatter
import jp.linkserver.goldy.compose.UpdateAction
import jp.linkserver.goldy.compose.UpdateTransferState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class UpdateSchedulingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val connectivity get() = app.getSystemService(ConnectivityManager::class.java)
    private val notifications get() = app.getSystemService(NotificationManager::class.java)

    @Test fun offlineJobShowsWaitingWithKnownTotalAndNotificationCancel() = runBlocking<Unit> {
        assumeTrue("Requires an offline emulator", connectivity.activeNetwork == null)
        withScheduledUpdate { runtime, candidate ->
            compose.setContent {
                val state by runtime.state.collectAsState()
                MaterialTheme { UpdateOverviewContent(candidate, state, {}, { runtime.action(candidate, it) }) }
            }
            compose.waitUntil(15_000) {
                (runtime.state.value.transfer as? UpdateTransferState.Queued)?.waitingForNetwork == true
            }
            val queued = runtime.state.value.transfer as UpdateTransferState.Queued
            assertEquals(0L, queued.progress.bytes)
            assertEquals(ApkUpdateProfile.selection.select(candidate.release)?.size, queued.progress.total)
            assertNotNull(queued.progress.total)
            val waiting = app.getString(GoldR.string.goldy_apk_waiting_for_network)
            val amount = DownloadProgressFormatter.format(queued.progress, app.resources.configuration.locales[0])
            compose.onNodeWithText(waiting).assertIsDisplayed()
            compose.onNodeWithText(amount).assertIsDisplayed()
            compose.onNodeWithText(app.getString(R.string.goldy_update_cancel_download)).assertIsDisplayed()

            compose.waitUntil(5_000) { notice()?.extras?.getCharSequence(Notification.EXTRA_SUB_TEXT) == waiting }
            val notification = checkNotNull(notice())
            assertEquals(amount, notification.extras.getCharSequence(Notification.EXTRA_TEXT))
            assertFalse(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
            notification.actions.single().actionIntent.send()
            compose.waitUntil(5_000) { runtime.state.value.transfer == UpdateTransferState.Cancelled && notice() == null }
        }
    }

    @Test fun apkJobStartsNormallyWithAnActiveVpn() = runBlocking<Unit> {
        assumeTrue("Requires an active VPN on the emulator", connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
        withScheduledUpdate { runtime, _ ->
            compose.waitUntil(15_000) {
                ((runtime.state.value.transfer as? UpdateTransferState.Downloading)?.progress?.bytes ?: 0) > 0
            }
            val scheduler = app.getSystemService(JobScheduler::class.java).forNamespace(ApkUpdateProfile.JOB_NAMESPACE)
            val job = checkNotNull(scheduler.getPendingJob(AndroidUpdateTransferExecution.JOB_ID))
            assertFalse(checkNotNull(job.requiredNetwork).hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
            val downloading = app.getString(GoldR.string.goldy_apk_downloading)
            compose.waitUntil(5_000) { notice()?.extras?.getCharSequence(Notification.EXTRA_SUB_TEXT) == downloading }
        }
    }

    private fun notice(): Notification? = notifications.activeNotifications
        .firstOrNull { it.id == UpdateTransferNotifications.ID }?.notification

    private suspend fun withScheduledUpdate(block: suspend (UpdateTransferRuntime, UpdateCandidate) -> Unit) {
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        assertTrue("Disposable emulator only", Build.MODEL.contains("sdk", ignoreCase = true))
        assertTrue(app.packageManager.canRequestPackageInstalls())
        val ledger = app.getSharedPreferences("goldy_apk_transfer_state", 0)
        val original = ledger.all.toMap()
        val singleton = UpdateTransferRuntime::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val previous = singleton.get(null)
        val owner = Any()
        val candidate = selfApkCandidate(app)
        lateinit var runtime: UpdateTransferRuntime
        var runtimeCreated = false
        try {
            ledger.edit().clear().commit()
            instrumentation.runOnMainSync {
                runtime = UpdateTransferRuntime(app, selfApkDownloader(app, 100), ApkInstaller.create(app)) {
                    error("Installer opened during scheduling test")
                }
                runtimeCreated = true
                singleton.set(null, runtime)
            }
            runtime.awaitInitialization()
            instrumentation.runOnMainSync {
                runtime.setForeground(owner, true)
                runtime.action(candidate, UpdateAction.Download)
            }
            block(runtime, candidate)
        } finally {
            if (runtimeCreated) runtime.cancel()
            singleton.set(null, previous)
            restorePreferences(ledger, original)
        }
    }
}
