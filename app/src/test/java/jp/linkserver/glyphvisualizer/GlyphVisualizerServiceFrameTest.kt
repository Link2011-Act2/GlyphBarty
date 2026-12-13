package jp.linkserver.glyphvisualizer

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import jp.linkserver.glyphvisualizer.glyph.GlyphAnalysisFrame
import jp.linkserver.glyphvisualizer.glyph.GlyphAnalysisFrameStore
import jp.linkserver.glyphvisualizer.glyph.GlyphOutputController
import jp.linkserver.glyphvisualizer.glyph.GlyphPatternRegistry
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class GlyphVisualizerServiceFrameTest {
    private lateinit var service: GlyphVisualizerService
    private val rendered = mutableListOf<Float>()
    private var renderThread: Thread? = null
    private var previewReads = 0
    private var wasVisible = false
    private val main = Looper.getMainLooper()
    private fun field(name: String) =
        GlyphVisualizerService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private val publish = GlyphVisualizerService::class.java.declaredMethods
        .single { it.name == "publishLevel" }.apply { isAccessible = true }

    @Before fun setup() {
        wasVisible = CaptureUiStore.isUiVisible()
        CaptureUiStore.setUiVisible(false)
        service = Robolectric.buildService(GlyphVisualizerService::class.java).get()
        val output = Proxy.newProxyInstance(
            GlyphOutputController::class.java.classLoader, arrayOf(GlyphOutputController::class.java)
        ) { _, method, args ->
            when (method.name) {
                "updateLevel" -> {
                    renderThread = Thread.currentThread()
                    rendered.add(args[0] as Float)
                    null
                }
                "previewSpectrumBands" -> { previewReads++; FloatArray(25) }
                "previewLevel" -> { previewReads++; 0f }
                else -> null
            }
        }
        field("glyphController").set(service, output)
    }

    @After fun tearDown() {
        (field("mainHandler").get(service) as Handler).removeCallbacksAndMessages(null)
        (field("matrixOutputHandler").get(service) as? Handler)?.removeCallbacksAndMessages(null)
        CaptureUiStore.setUiVisible(wasVisible)
    }

    private fun latency(delay: Float) {
        field("captureConfig").set(service, defaultServiceCaptureConfig().copy(
            latencyMs = delay, glyphMode = GlyphPatternRegistry.P2_C1_LINEAR
        ))
    }

    private fun emit(level: Float) {
        val wave = FloatArray(25) { level }
        publish.invoke(service, level, level, "VISUALIZER", level, level, level, level,
            wave, level, level, wave, wave, wave)
    }

    private fun clearMatrixQueue() {
        GlyphVisualizerService::class.java.getDeclaredMethod(
            "clearPendingMatrixFrames", Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }.invoke(service, true)
    }

    @Test fun immediateLightsNeedNoTimerAndCannotOvertakeADelayedFrame() {
        latency(0f)
        emit(0.1f)
        assertEquals(listOf(0.1f), rendered)
        val handler = field("mainHandler").get(service) as Handler
        val timer = field("latencyDrainRunnable").get(service) as Runnable
        assertFalse(handler.hasCallbacks(timer))
        latency(80f)
        emit(0.2f)
        shadowOf(main).idleFor(Duration.ofMillis(10))
        latency(0f)
        emit(0.3f)
        assertTrue(handler.hasCallbacks(timer))
        shadowOf(main).idleFor(Duration.ofMillis(69))
        assertEquals(listOf(0.1f), rendered)
        shadowOf(main).idleFor(Duration.ofMillis(1))
        assertEquals(listOf(0.1f, 0.2f, 0.3f), rendered)
        assertFalse(handler.hasCallbacks(timer))
    }

    @Test fun matrixKeepsLatestDueFrameAndInspectorWhileHiddenAndDiscardsOldEpoch() {
        // Route the dedicated handler to the test clock so its deadlines are deterministic.
        field("matrixOutputHandler").set(service, Handler(main))
        latency(50f)
        val inspected = mutableListOf<GlyphAnalysisFrame>()
        val listener: (GlyphAnalysisFrame?) -> Unit = { if (it != null) inspected.add(it) }
        GlyphAnalysisFrameStore.register(listener)
        try {
            emit(0.1f)
            emit(0.2f)
            shadowOf(main).idleFor(Duration.ofMillis(49))
            assertTrue(rendered.isEmpty())
            shadowOf(main).idleFor(Duration.ofMillis(1))
            assertEquals(listOf(0.2f), rendered)
            assertEquals(0.2f, inspected.single().waveformSamples.first(), 0f)
            emit(0.3f)
            clearMatrixQueue()
            emit(0.4f)
            shadowOf(main).idleFor(Duration.ofMillis(50))
            assertEquals(listOf(0.2f, 0.4f), rendered)
            assertEquals(listOf(0.2f, 0.4f), inspected.map { it.spectrumBands.first() })
            assertEquals(0, previewReads)
        } finally {
            GlyphAnalysisFrameStore.unregister(listener)
        }
    }

    @Test fun backlogOnTheOutputThreadCannotReplayFramesFromThePreviousSession() {
        val thread = HandlerThread("matrix-frame-test").also { it.start() }
        val handler = Handler(thread.looper)
        val resume = CountDownLatch(1)
        val drained = CountDownLatch(1)
        try {
            field("matrixOutputHandler").set(service, handler)
            latency(0f)
            // Queue a barrier before any frame. Drain only after the session changes.
            assertTrue(handler.post { resume.await(10, TimeUnit.SECONDS) })
            emit(0.1f)
            emit(0.2f)
            clearMatrixQueue()
            emit(0.3f)
            emit(0.4f)
            assertTrue(handler.post { drained.countDown() })
            resume.countDown()
            assertTrue(drained.await(10, TimeUnit.SECONDS))
            assertEquals(thread, renderThread)
            assertEquals(listOf(0.4f), rendered)
            assertEquals(0, previewReads)
        } finally {
            resume.countDown()
            thread.quitSafely()
            thread.join(5_000)
        }
    }
}
