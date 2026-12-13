package jp.linkserver.glyphvisualizer.audio

import android.content.ComponentName
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.Settings
import jp.linkserver.glyphvisualizer.MediaSessionNotificationListenerService
import jp.linkserver.glyphvisualizer.audio.MediaSessionPlaybackGate.PlaybackStatus
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaController
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [MediaSessionSelectionTest.CountedController::class])
class MediaSessionSelectionTest {
    @Implements(MediaController::class)
    class CountedController : ShadowMediaController() {
        var reads = 0

        @Implementation
        public override fun getPlaybackState(): PlaybackState? {
            reads++
            return super.getPlaybackState()
        }
    }

    @Test fun oneReadPerControllerPreservesPriorityOrderAndSnapshotLifetime() {
        val context = RuntimeEnvironment.getApplication()
        Settings.Secure.putString(
            context.contentResolver, "enabled_notification_listeners",
            ComponentName(context, MediaSessionNotificationListenerService::class.java).flattenToString()
        )
        val manager = shadowOf(context.getSystemService(MediaSessionManager::class.java))
        val sessions = List(3) { MediaSession(context, "player-$it") }
        try {
            val controllers = sessions.mapIndexed { i, session ->
                manager.addController(session.controller)
                Shadow.extract<CountedController>(session.controller).apply { setPackageName("player-$i") }
            }
            fun setStates(vararg states: Int?) {
                controllers.forEachIndexed { i, controller ->
                    controller.setPlaybackState(states[i]?.let {
                        PlaybackState.Builder().setState(it, 0L, 1f).build()
                    })
                    controller.reads = 0
                }
            }
            fun snapshot() = MediaSessionPlaybackGate.currentPlaybackSnapshot(context, forceRefresh = true)

            setStates(PlaybackState.STATE_STOPPED, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_PAUSED)
            assertFalse(MediaSessionPlaybackGate.isMediaSessionPlaybackActive(context))
            assertEquals(listOf(1, 1, 1), controllers.map { it.reads })
            val buffered = snapshot()
            assertEquals(PlaybackStatus.BUFFERING, buffered.status)
            assertEquals("player-1", buffered.packageName)
            assertEquals(listOf(2, 2, 2), controllers.map { it.reads })

            setStates(PlaybackState.STATE_PAUSED, PlaybackState.STATE_PLAYING, PlaybackState.STATE_PLAYING)
            ShadowSystemClock.advanceBy(Duration.ofMillis(249))
            assertSame(buffered, MediaSessionPlaybackGate.currentPlaybackSnapshot(context))
            assertEquals(listOf(0, 0, 0), controllers.map { it.reads })
            ShadowSystemClock.advanceBy(Duration.ofMillis(1))
            val playing = MediaSessionPlaybackGate.currentPlaybackSnapshot(context)
            assertEquals("player-1", playing.packageName)
            assertEquals(PlaybackStatus.PLAYING, playing.status)
            assertEquals(listOf(1, 1, 0), controllers.map { it.reads })
            assertTrue(MediaSessionPlaybackGate.isMediaSessionPlaybackActive(context))
            assertEquals(listOf(2, 2, 1), controllers.map { it.reads })

            setStates(null, PlaybackState.STATE_NONE, PlaybackState.STATE_STOPPED)
            val stopped = snapshot()
            assertEquals("player-1", stopped.packageName)
            assertEquals(PlaybackState.STATE_NONE, stopped.rawState)
            assertEquals(PlaybackStatus.STOPPED, stopped.status)
            assertEquals(listOf(1, 1, 1), controllers.map { it.reads })
            setStates(null, null, null)
            assertEquals(PlaybackStatus.NONE, snapshot().status)
            assertEquals(listOf(1, 1, 1), controllers.map { it.reads })
        } finally {
            sessions.forEach { it.release() }
        }
    }
}
