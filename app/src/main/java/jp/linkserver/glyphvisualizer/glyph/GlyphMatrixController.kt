package jp.linkserver.glyphvisualizer.glyph

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.nothing.ketchum.Common
import com.nothing.ketchum.Glyph
import com.nothing.ketchum.GlyphException
import com.nothing.ketchum.GlyphMatrixManager
import jp.linkserver.glyphvisualizer.AppLogger
import jp.linkserver.glyphvisualizer.GlyphDeviceCatalog
import jp.linkserver.glyphvisualizer.R
import jp.linkserver.glyphvisualizer.audio.AudioRouteDiagnostics
import jp.linkserver.glyphvisualizer.audio.MediaSessionPlaybackGate
import jp.linkserver.glyphvisualizer.audio.MediaTrackTitleChangeDetector
import jp.linkserver.glyphvisualizer.update.isIntDevBuild
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

private data class MatrixRenderInput(
    val nowMs: Long,
    val renderMode: GlyphPatternRenderMode,
    val renderLevel: Float,
    val openReelPlayback: MediaSessionPlaybackGate.PlaybackSnapshot?,
    val renderingSilenceDrain: Boolean,
    val rippleDrainProgress: Float,
    val frameIntervalMs: Long
)

private sealed interface MatrixRenderResult {
    data object ReuseLastFrame : MatrixRenderResult

    data class GeneratedFrame(
        val deviceFrame: IntArray,
        val silenceDrainComplete: Boolean
    ) : MatrixRenderResult
}

class GlyphMatrixController(
    private val context: Context,
    private val onStatusChanged: (String) -> Unit,
    private val initialPhone4aProEmulationEnabled: Boolean = false,
    private val ownerHandler: Handler? = null,
    private val previewDeviceProfile: GlyphDeviceProfile? = null,
    private val previewFrameListener: ((GlyphPreviewFrame.Matrix) -> Unit)? = null,
    private val mediaPlaybackOnlyProvider: (() -> Boolean)? = null,
    private val matrixRecoveryDiagnosticsEnabled: Boolean = ENABLE_MATRIX_RECOVERY_DIAGNOSTICS,
    private val matrixRecoveryIntDevBuild: Boolean = isIntDevBuild(),
) : GlyphOutputController {

    companion object {
        private const val TAG = "GlyphMatrixController"
        private const val COLOR_ON = 255
        private const val COLOR_OFF = 0
        private const val SILENCE_ACTIVITY_THRESHOLD = MatrixAudioSilencePolicy.ACTIVITY_THRESHOLD
        private const val RIPPLE_SILENCE_DRAIN_MS = 900L
        private const val SILENCE_DRAIN_BRIGHTNESS_THRESHOLD = 0.02f
        private const val DEFAULT_AUTO_SCALE_WINDOW_MS = 30_000f
        private const val ALL_BRIGHTNESS_ON_THRESHOLD = 0.075f
        private const val ALL_BRIGHTNESS_OFF_THRESHOLD = 0.045f
        private const val ALL_BRIGHTNESS_CURVE_FLOOR = 0.06f
        private const val ALL_BRIGHTNESS_MIN_LIGHT = 240
        private const val ALL_BRIGHTNESS_MAX_LIGHT = 4095
        private const val ALL_BRIGHTNESS_RESPONSE_GAMMA = 1.8f
        private const val ALL_BRIGHTNESS_MIN_LIGHT_MATRIX = 60
        private const val ALL_BRIGHTNESS_MAX_LIGHT_MATRIX = 255
        private const val FRAME_INTERVAL_SMOOTH_MS = 16L // allow higher effective fps when callbacks are uneven
        private const val FRAME_INTERVAL_REDUCED_MS = 33L // ~30fps
        private const val FRAME_REFRESH_MS = 1_000L
        private const val FRAME_DIAGNOSTIC_MS = 30_000L
        private const val PLAYBACK_CHECK_INTERVAL_MS = 250L
        private const val SPECTROGRAM_REFERENCE_MATRIX_LENGTH = 25
        private const val SPECTROGRAM_REFERENCE_SHIFT_INTERVAL_MS = FRAME_INTERVAL_REDUCED_MS
        private const val SIGNATURE_EDGE_BRIGHTNESS_STEP = 32
        private const val SIGNATURE_ALL_BRIGHTNESS_STEP = 8
        private const val RAIN_TAIL_LENGTH = 4
        private const val MATRIX_WAVE_FIELD_BRIGHTNESS_BOOST = 1.55f
        private const val MATRIX_RIPPLE_BRIGHTNESS_BOOST = 1.7f
        private const val MATRIX_RAIN_BRIGHTNESS_BOOST = 1.45f
        private const val MATRIX_SPECTROGRAM_BRIGHTNESS_BOOST = 1.3f
        private const val MATRIX_SPECTRUM_ANALYZER_BRIGHTNESS_BOOST = 1.35f
        private const val MATRIX_PULSE_GRID_BRIGHTNESS_BOOST = 1.45f
    }

    private val glyphMatrixManager = GlyphMatrixManager.getInstance(context.applicationContext)
    private var isBound = false
    private var isSessionOpen = false
    private var bindRequested = false
    private var sdkConnected = false
    private var sdkBindingGeneration = 0L
    private var sdkConnectionGeneration = 0L
    // Rendering is disabled after any release attempt, even if the SDK close is unconfirmed.
    private var pendingCloseConnection: Long? = null
    private var sessionStopped = false
    private val sessionRecovery = MatrixSessionRecovery()
    private var lastSdkFrameAtMs = 0L
    private var lastFrameDiagnosticAtMs = 0L
    private var glyphOutputAllowed = NothingOsGlyphSettings.currentState(context).outputAllowed
    private val nothingOsGlyphSettingsMonitor = NothingOsGlyphSettingsMonitor(context) { state ->
        runOnOwnerThread {
            val changed = glyphOutputAllowed != state.outputAllowed
            glyphOutputAllowed = state.outputAllowed
            if (changed) {
                AppLogger.i(
                    TAG,
                    "Nothing OS Glyph sync changed: system=${state.systemEnabled} allowed=${state.outputAllowed}"
                )
            }
            reconcileSdkBinding()
        }
    }
    private var reverseDirection = false
    private var glyphMode = GlyphDeviceCatalog.defaultGlyphModeForCurrentDevice()
    private var binaryMode = false
    private var experimentalPerformanceOptimizationsEnabled = false
    private var matrixSmoothMotionEnabled = false
    private var matrixTrackTitleEnabled = false
    private var matrixTrackArtistEnabled = false
    private val normalPlaybackPolicy = MatrixPlaybackSessionPolicy()
    private var normalMediaPlaybackOnly = false
    private var normalPlaybackSnapshot: MediaSessionPlaybackGate.PlaybackSnapshot? = null
    private var lastNormalPlaybackDecision: MatrixPlaybackSessionPolicy.Decision? = null
    private val playbackCheckHandler = ownerHandler ?: Handler(Looper.myLooper() ?: Looper.getMainLooper())
    private var normalPlaybackCheck: Runnable? = null
    private var normalPlaybackCheckAtMs = 0L
    private var normalPlaybackGeneration = 0L
    private var lastNormalAudioFrameAtMs: Long? = null
    private var lastNormalAudioActivity = 0f
    private var recoveryTestMode = MatrixRecoveryTestSettings.load(context)
    private var recoveryTestSettingsObserved = false
    private var recoveryTestSessionHeld = false
    private var recoveryTestFrameLogPending = true
    private val recoveryTestSettingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        runOnOwnerThread { refreshRecoveryTestMode() }
    }
    private val spectrumSignalGate = MatrixSpectrumSignalGate()
    private var hasSpectrumAnalysis = false
    private val trackTitleDetector = MediaTrackTitleChangeDetector()
    private val trackTitleAnimation = MatrixTrackTitleAnimation()
    private var trackTitleRenderer: MatrixTrackTitleRenderer? = null
    private var trackTitleComposite = IntArray(0)
    private var trackTitleColumnHeights = IntArray(0)
    private var lastFrameHadTrackTitle = false
    private var outputGamma = ALL_BRIGHTNESS_RESPONSE_GAMMA
    private var levelAutoScaleEnabled = false
    private var spectrumAutoScaleEnabled = false
    private var allBrightnessAutoScaleEnabled = false
    private var autoScaleWindowMs = DEFAULT_AUTO_SCALE_WINDOW_MS
    private var autoScaleOffset = 0f
    private var autoScaleStrategy = GlyphAutoScaleStrategy.ADAPTIVE
    private var visualTuningOverride: GlyphVisualTuning? = null
    private val legacyLevelAutoScale = LegacyAutoScaleController()
    private val legacySpectrumAutoScale = LegacySpectrumAutoScaleController()
    private val legacyAllBrightnessAutoScale = LegacyAutoScaleController()
    private val levelAutoGain = AutoGainController()
    private val spectrumAutoGain = AutoGainController()
    private val spectrumOverallLevelEnvelope = SpectrumOverallLevelEnvelope()
    private val allBrightnessAutoGain = AutoGainController()
    private val levelVisualDynamicsExpander = VisualDynamicsExpander()
    private val spectrumVisualDynamicsState = SpectrumVisualDynamicsState()
    private val allBrightnessVisualDynamicsExpander = VisualDynamicsExpander()
    private var allBrightnessGateOn = false
    private var lastPreviewLevel = 0f
    private var physicalMatrixLength = 0
    private var matrixLength = 0
    private var pendingLevel = -1f
    private var lastRenderAt = 0L
    private var lastLitRows = -1
    private var lastMatrixBrightness = -1
    private var failureCount = 0
    private var frameBuffer = IntArray(0)
    private var lowEnergy = 0f
    private var highEnergy = 0f
    private var leftLevel = 0f
    private var rightLevel = 0f
    private var spectrumBands = FloatArray(0)
    private var rawSpectrumPeak = 0f
    private var waveformSamples = FloatArray(0)
    private var leftWaveformSamples = FloatArray(0)
    private var rightWaveformSamples = FloatArray(0)
    private var smoothedSpectrumBands = FloatArray(0)
    private var silenceStartedAt = 0L
    private var matrixTurnedOffForSilence = false
    private var matrixReleasedForSilence = false
    private var matrixProfile = GlyphDeviceProfile.PHONE3_MATRIX
    private var physicalMatrixProfile = GlyphDeviceProfile.PHONE3_MATRIX
    private var phone4aProEmulatedOnPhone3 = false
    
    private var lastSentFrameBuffer = IntArray(0)
    private var previewMirroredBlack = false
    private var sdkOutputFrameBuffer = IntArray(0)
    private var sdkPhysicalColumnHeights = IntArray(0)
    private var sdkPhysicalProfile: GlyphDeviceProfile? = null
    private var physicalFrameBuffer = IntArray(0)
    private var cachedMaxPixelsByColumn: IntArray? = null
    private var cachedMaxPixelsLength = -1
    private var normalizedSpectrumBands = FloatArray(0)
    private var cachedCircleRingIndexLength = -1
    private var cachedCircleRingIndexNormal: IntArray? = null
    private var cachedCircleRingIndexReverse: IntArray? = null
    private var cachedSpectrumBandIndexLength = -1
    private var cachedSpectrumBandIndexBandCount = -1
    private var cachedSpectrumBandIndexNormal: IntArray? = null
    private var cachedSpectrumBandIndexReverse: IntArray? = null
    private var cachedSpectrumBandIndexCenterNormal: IntArray? = null
    private var cachedSpectrumBandIndexCenterReverse: IntArray? = null
    private var lastRenderSignature = Long.MIN_VALUE
    private var cachedBrightnessLut = IntArray(0)
    private var cachedBrightnessLutGamma = Float.NaN
    private var lastRenderedMode: GlyphPatternRenderMode? = null
    private var lastRowBrightnessByRow = IntArray(0)
    private var lastSpectrumFullPxByColumn = IntArray(0)
    private var lastSpectrumEdgeBrightnessByColumn = IntArray(0)
    private var lastCircleBrightnessByRing = IntArray(0)
    private var cachedCircleRingPixelsLength = -1
    private var cachedCircleRingPixelsNormal: Array<IntArray>? = null
    private var cachedCircleRingPixelsReverse: Array<IntArray>? = null
    private var rainHeadByColumn = FloatArray(0)
    private var rainBrightnessByColumn = FloatArray(0)
    private var rainSpeedByColumn = FloatArray(0)
    private var lastRainUpdateMs = 0L
    private var spectrogramHistory = FloatArray(0)
    private var lastSpectrogramShiftMs = 0L
    private var wavePhase = 0f
    private var pulsePhase = 0f
    private var ripplePhase = 0f
    private var openReelStartMs = 0L
    private val openReelMotionController = OpenReelMotionController()
    private val openReelTrackSwapController = OpenReelTrackSwapController()
    private var lastOpenReelMotionFrame: OpenReelMotionFrame? = null
    private var pulseGridSeed = 0
    private val renderEngine = MatrixRenderEngine()
    private fun callbackForBinding(generation: Long) = object : GlyphMatrixManager.Callback {
        override fun onServiceConnected(componentName: ComponentName) {
            runOnOwnerThread {
                if (isCurrentSdkBinding(generation)) handleServiceConnected()
            }
        }

        override fun onServiceDisconnected(componentName: ComponentName) {
            runOnOwnerThread {
                if (isCurrentSdkBinding(generation)) handleServiceDisconnected()
            }
        }
    }

    private fun isCurrentSdkBinding(generation: Long): Boolean {
        if (generation == sdkBindingGeneration && isBound) return true
        AppLogger.i(TAG, "Ignoring stale SDK callback: binding=$generation current=$sdkBindingGeneration bound=$isBound")
        return false
    }

    init {
        previewDeviceProfile?.let { profile ->
            require(
                profile == GlyphDeviceProfile.PHONE3_MATRIX ||
                    profile == GlyphDeviceProfile.PHONE4A_PRO_MATRIX
            )
            matrixProfile = profile
            physicalMatrixProfile = profile
            matrixLength = if (profile == GlyphDeviceProfile.PHONE4A_PRO_MATRIX) {
                GlyphMatrixProfileEmulator.PHONE4A_PRO_MATRIX_LENGTH
            } else {
                25
            }
            physicalMatrixLength = matrixLength
            frameBuffer = IntArray(matrixLength * matrixLength)
            physicalFrameBuffer = IntArray(matrixLength * matrixLength)
            isSessionOpen = true
            isBound = true
        }
    }

    private fun runOnOwnerThread(action: () -> Unit) {
        val handler = ownerHandler
        if (handler == null || Looper.myLooper() == handler.looper) {
            action()
        } else {
            handler.post { action() }
        }
    }

    private fun handleServiceConnected() {
        if (!isBound || !bindRequested || !glyphOutputAllowed) return
        if (sdkConnected) {
            AppLogger.i(TAG, "Ignoring duplicate SDK connected: binding=$sdkBindingGeneration open=$isSessionOpen")
            return
        }
        cancelNormalPlaybackCheck()
        recoveryTestSessionHeld = false
        AppLogger.i(TAG, "SDK connected: bound=$isBound requested=$bindRequested stopped=$sessionStopped allowed=$glyphOutputAllowed")
        sdkConnected = true
        sdkConnectionGeneration++
        pendingCloseConnection = null // A new transport must never inherit a previous close.
        logRecoveryTest("sdk-connected")
        resetTrackTitle()
        trackTitleRenderer = null // Select again after the actual device/profile is known.
        if (sessionStopped) return
        isSessionOpen = false
        sessionRecovery.cancel()
        invalidateLastSentFrame()
        val currentDevice = GlyphDeviceCatalog.currentOrNull()
        val actualMatrixProfile = when (currentDevice?.profile) {
            GlyphDeviceProfile.PHONE4A_PRO_MATRIX -> GlyphDeviceProfile.PHONE4A_PRO_MATRIX
            GlyphDeviceProfile.PHONE3_MATRIX -> GlyphDeviceProfile.PHONE3_MATRIX
            else -> {
                onStatusChanged(context.getString(R.string.status_glyph_matrix_device_unsupported, Build.MODEL))
                return
            }
        }
        physicalMatrixProfile = actualMatrixProfile

        physicalMatrixLength = Common.getDeviceMatrixLength()
        if (physicalMatrixLength <= 0) {
            onStatusChanged(context.getString(R.string.status_glyph_matrix_length_unavailable))
            return
        }
        phone4aProEmulatedOnPhone3 = initialPhone4aProEmulationEnabled &&
            actualMatrixProfile == GlyphDeviceProfile.PHONE3_MATRIX &&
            physicalMatrixLength >= GlyphMatrixProfileEmulator.PHONE4A_PRO_MATRIX_LENGTH
        matrixProfile = if (phone4aProEmulatedOnPhone3) {
            GlyphDeviceProfile.PHONE4A_PRO_MATRIX
        } else {
            actualMatrixProfile
        }
        levelVisualDynamicsExpander.reset()
        spectrumVisualDynamicsState.reset()
        allBrightnessVisualDynamicsExpander.reset()
        matrixLength = if (phone4aProEmulatedOnPhone3) {
            GlyphMatrixProfileEmulator.PHONE4A_PRO_MATRIX_LENGTH
        } else {
            physicalMatrixLength
        }
        frameBuffer = IntArray(matrixLength * matrixLength)
        physicalFrameBuffer = IntArray(physicalMatrixLength * physicalMatrixLength)

        sessionRecovery.request(SystemClock.elapsedRealtime(), immediate = true)
        if (!tryRegisterMatrixSession(SystemClock.elapsedRealtime(), "SDK connected")) {
            onStatusChanged(context.getString(R.string.status_glyph_matrix_registration_failed))
            return
        }

        isSessionOpen = true
        failureCount = 0
        lastLitRows = -1
        lastMatrixBrightness = -1
        lastRenderSignature = Long.MIN_VALUE
        lastRenderedMode = null
        pulseGridSeed = ((SystemClock.elapsedRealtimeNanos() xor matrixLength.toLong()) and 0x7fffffffL).toInt()
        silenceStartedAt = 0L
        matrixTurnedOffForSilence = false
        matrixReleasedForSilence = false
        onStatusChanged(context.getString(R.string.status_glyph_matrix_session_ready, Build.MODEL))

        val pending = pendingLevel
        if (pending >= 0f) {
            pendingLevel = -1f
            updateLevel(pending)
        }
    }

    private fun handleServiceDisconnected() {
        cancelNormalPlaybackCheck()
        recoveryTestSessionHeld = false
        AppLogger.w(TAG, "SDK disconnected: open=$isSessionOpen silenceReleased=$matrixReleasedForSilence failures=$failureCount")
        sdkConnected = false
        sdkConnectionGeneration++
        pendingCloseConnection = null
        resetTrackTitle()
        invalidateLastSentFrame()
        isSessionOpen = false
        logRecoveryTest("sdk-disconnected", detail = "local session invalidated; no SDK call after disconnect")
        onStatusChanged(context.getString(R.string.status_glyph_matrix_service_disconnected))
    }

    override fun bind() {
        if (previewDeviceProfile != null) return
        refreshRecoveryTestMode()
        if (!recoveryTestSettingsObserved && MatrixRecoveryTestSettings.isAvailable(intDevBuild = matrixRecoveryIntDevBuild, diagnosticsEnabled = matrixRecoveryDiagnosticsEnabled)) {
            MatrixRecoveryTestSettings.register(context, recoveryTestSettingsListener)
            recoveryTestSettingsObserved = true
        }
        bindRequested = true
        val restarting = sessionStopped
        sessionStopped = false
        if (restarting) sessionRecovery.cancel()
        glyphOutputAllowed = NothingOsGlyphSettings.currentState(context).outputAllowed
        nothingOsGlyphSettingsMonitor.start()
        reconcileSdkBinding()
        if (isBound && sdkConnected && !isSessionOpen && !sessionStopped && glyphOutputAllowed) {
            sessionRecovery.request(SystemClock.elapsedRealtime(), immediate = true)
        }
    }

    private fun reconcileSdkBinding() {
        if (previewDeviceProfile != null) return
        if (bindRequested && glyphOutputAllowed) {
            bindSdk()
        } else {
            unbindSdk()
        }
    }

    private fun bindSdk() {
        if (isBound) return
        AppLogger.i(TAG, "SDK binding requested")
        val generation = ++sdkBindingGeneration
        pendingCloseConnection = null
        sdkConnected = false
        isBound = true
        try {
            glyphMatrixManager.init(callbackForBinding(generation))
        } catch (error: Throwable) {
            sdkBindingGeneration++
            isBound = false
            sdkConnected = false
            throw error
        }
        logRecoveryTest("init-returned", "init", "connection is asynchronous; LED=unverified")
        onStatusChanged(context.getString(R.string.status_glyph_matrix_connecting))
    }

    override fun unbind() {
        stopRecoveryTestSettingsObserver()
        if (previewDeviceProfile != null) {
            turnOff()
            return
        }
        bindRequested = false
        nothingOsGlyphSettingsMonitor.stop()
        unbindSdk()
    }

    private fun unbindSdk() {
        cancelNormalPlaybackCheck()
        if (!isBound && !isSessionOpen && pendingCloseConnection == null) return
        // Invalidate notifications before close/unInit; the SDK may notify inline or enqueue
        // owner work while teardown is in progress. Keep the transport usable for one close.
        sdkBindingGeneration++
        // OS disable is temporary while bindRequested remains true. Preserve explicit-stop intent
        // so enabling Glyph again can reconnect, without undoing a user's stopped capture.
        if (!bindRequested) sessionStopped = true
        sessionRecovery.cancel()
        closeMatrixSession(if (bindRequested) "OS Glyph disabled" else "unbind")
        try {
            if (isBound) {
                isBound = false
                AppLogger.i(TAG, "SDK unbinding")
                glyphMatrixManager.unInit()
                logRecoveryTest("uninit-returned", "unInit", "LED=unverified")
            }
        } finally {
            isBound = false
            sdkConnected = false
            isSessionOpen = false
            sdkConnectionGeneration++
            pendingCloseConnection = null
        }
    }

    override fun setReverseDirection(reverse: Boolean) {
        if (reverseDirection != reverse) {
            reverseDirection = reverse
            lastRenderSignature = Long.MIN_VALUE
            lastRenderedMode = null
        }
    }

    override fun setGlyphMode(mode: String) {
        if (glyphMode != mode) {
            val diagnosticBlackoutOpen = previewDeviceProfile == null &&
                GlyphDeviceCatalog.currentOrNull()?.profile == GlyphDeviceProfile.PHONE4A_PRO_MATRIX && isSessionOpen &&
                matrixTurnedOffForSilence &&
                GlyphPatternRegistry.recipeFor(glyphMode)?.renderMode != GlyphPatternRenderMode.MATRIX_OPEN_REEL
            if (recoveryTestSessionHeld || diagnosticBlackoutOpen) {
                closeMatrixSession("mode change ends diagnostic hold")
                sessionRecovery.cancel()
                if (bindRequested && isBound && sdkConnected && glyphOutputAllowed && !sessionStopped) {
                    sessionRecovery.request(SystemClock.elapsedRealtime(), immediate = true)
                }
            }
            cancelNormalPlaybackCheck()
            normalPlaybackPolicy.reset()
            lastNormalPlaybackDecision = null
            glyphMode = mode
            lastLitRows = -1
            lastMatrixBrightness = -1
            lastRenderSignature = Long.MIN_VALUE
            lastRenderedMode = null
            resetLevelScaleTracking()
            resetSpectrumScaleTracking()
            resetAllBrightnessScaleTracking()
            resetPatternVisualState()
            scheduleNormalPlaybackCheck(SystemClock.elapsedRealtime())
        }
    }

    override fun setBinaryMode(binary: Boolean) {
        if (binaryMode != binary) {
            binaryMode = binary
            lastMatrixBrightness = -1
            lastRenderSignature = Long.MIN_VALUE
            lastRenderedMode = null
            resetPatternVisualState()
        }
    }

    override fun setExperimentalPerformanceOptimizationsEnabled(enabled: Boolean) {
        if (experimentalPerformanceOptimizationsEnabled != enabled) {
            experimentalPerformanceOptimizationsEnabled = enabled
            lastRenderSignature = Long.MIN_VALUE
            lastRenderedMode = null
            resetPatternVisualState()
        }
    }

    override fun setMatrixSmoothMotionEnabled(enabled: Boolean) {
        if (matrixSmoothMotionEnabled != enabled) {
            matrixSmoothMotionEnabled = enabled
            lastRenderSignature = Long.MIN_VALUE
            lastRenderedMode = null
            resetPatternVisualState()
        }
    }

    override fun setMatrixTrackTitleSettings(enabled: Boolean, showArtist: Boolean) {
        if (matrixTrackTitleEnabled != enabled) resetTrackTitle()
        matrixTrackTitleEnabled = enabled
        matrixTrackArtistEnabled = showArtist
    }

    private fun resetTrackTitle() {
        if (trackTitleAnimation.active) AppLogger.i(TAG, "Track title cancelled: silence/session/settings reset")
        trackTitleDetector.reset()
        trackTitleAnimation.cancel()
        trackTitleRenderer?.clear()
        // Keep lastFrameHadTrackTitle until the next frame replaces the composite.
    }

    private fun updateTrackTitle(snapshot: MediaSessionPlaybackGate.PlaybackSnapshot, nowMs: Long, keepMissingSession: Boolean = false) {
        val wasActive = trackTitleAnimation.active
        val holdMissingSession = !snapshot.activeForOpenReel && keepMissingSession
        // A missing/NONE snapshot must not erase the identity used to deduplicate the returning song.
        val changed = if (holdMissingSession) {
            trackTitleDetector.clearPending()
            false
        } else trackTitleDetector.observe(snapshot, nowMs)
        if ((!snapshot.activeForOpenReel && !holdMissingSession) || trackTitleDetector.awaitingBrowserTitle) {
            trackTitleAnimation.cancel()
            trackTitleRenderer?.clear()
        } else if (changed) {
            AppLogger.i(TAG, "Track changed: status=${snapshot.status} package=${snapshot.packageName} titleLength=${snapshot.title?.length ?: 0} replacing=$wasActive")
            try {
                val renderer = trackTitleRenderer ?: MatrixTrackTitleRendererFactory.create(
                    context, physicalMatrixProfile, matrixProfile, matrixLength
                ).also { trackTitleRenderer = it }
                val width = snapshot.title?.takeIf { it.isNotBlank() }?.let {
                    renderer.prepare(
                        it, snapshot.artist.takeIf { matrixTrackArtistEnabled }, matrixLength
                    )
                } ?: 0
                if (width > 0) {
                    trackTitleAnimation.start(nowMs, matrixLength, width, renderer.pixelsPerSecond,
                        renderer.leadingMargin, renderer.trailingMargin, renderer.rightToLeft)
                    AppLogger.i(TAG, "Track title started: renderer=${renderer.javaClass.simpleName} width=$width duration=${trackTitleAnimation.scrollDurationMs}ms")
                } else {
                    trackTitleAnimation.cancel()
                    renderer.clear()
                }
            } catch (error: Exception) {
                trackTitleAnimation.cancel()
                trackTitleRenderer?.clear()
                AppLogger.w(TAG, "Track title preparation failed", error)
            }
        }
        trackTitleAnimation.advance(nowMs)
        if (wasActive && !trackTitleAnimation.active) {
            AppLogger.i(TAG, "Track title ended: status=${snapshot.status} changed=$changed")
        }
    }

    /** Matrix owner thread only. The service and renderer share this normal-mode decision. */
    internal fun isNormalMatrixPlaybackOutputAllowed(mediaPlaybackOnly: Boolean, activity: Float): Boolean {
        normalMediaPlaybackOnly = mediaPlaybackOnly
        if (sessionStopped) return false
        val decision = evaluateNormalPlayback(SystemClock.elapsedRealtime(), activity)
        // The service only calls suspendSession when entering suppression. Apply this on every
        // observation so confirmation can expire into a genuine pause/stop without another edge.
        if (!decision.allowOutput) suppressNormalMatrixOutput(decision)
        return decision.allowOutput
    }

    private fun evaluateNormalPlayback(nowMs: Long, activity: Float, fromDeadline: Boolean = false,
        silenceReleasePossible: Boolean = false): MatrixPlaybackSessionPolicy.Decision {
        val previousFrameAt = lastNormalAudioFrameAtMs
        val previousAudioActive = lastNormalAudioActivity >= SILENCE_ACTIVITY_THRESHOLD
        if (!fromDeadline) {
            lastNormalAudioFrameAtMs = nowMs
            lastNormalAudioActivity = activity
        }
        var snapshot = MediaSessionPlaybackGate.currentPlaybackSnapshot(context, forceRefresh = fromDeadline)
        val audioActive = activity >= SILENCE_ACTIVITY_THRESHOLD
        var evaluation = normalPlaybackPolicy.prepare(snapshot, nowMs, audioActive, normalMediaPlaybackOnly)
        if (!fromDeadline && isSessionOpen && !recoveryTestSessionHeld && !evaluation.decision.retainSession &&
            (!evaluation.decision.allowOutput || silenceReleasePossible)
        ) {
            // Refresh before committing a release candidate. The rejected proposal has never
            // mutated the policy, so a returning PLAYING session keeps its confirmed history.
            snapshot = MediaSessionPlaybackGate.currentPlaybackSnapshot(context, forceRefresh = true)
            evaluation = normalPlaybackPolicy.prepare(snapshot, nowMs, audioActive, normalMediaPlaybackOnly)
        }
        normalPlaybackSnapshot = snapshot
        val decision = normalPlaybackPolicy.commit(evaluation)
        if (!fromDeadline && (previousFrameAt == null || previousAudioActive != audioActive)) {
            logRecoveryTest(if (audioActive) "signal-returned" else "silence-start", detail = "captureActivity=$activity")
        }
        if (decision != lastNormalPlaybackDecision) {
            recoveryTestFrameLogPending = true
            AppLogger.i(TAG, "Normal Matrix playback: status=${snapshot.status} raw=${snapshot.rawState} access=${snapshot.sessionAccessAvailable} decision=$decision retainSession=${decision.retainSession} allowOutput=${decision.allowOutput} musicOnly=$normalMediaPlaybackOnly")
            lastNormalPlaybackDecision = decision
        }
        scheduleNormalPlaybackCheck(nowMs)
        return decision
    }

    private fun canCheckNormalPlayback(): Boolean = previewDeviceProfile == null &&
        GlyphPatternRegistry.recipeFor(glyphMode)?.renderMode != GlyphPatternRenderMode.MATRIX_OPEN_REEL &&
        isSessionOpen && isBound && bindRequested && sdkConnected && glyphOutputAllowed && !sessionStopped

    private fun cancelNormalPlaybackCheck() {
        normalPlaybackGeneration++
        normalPlaybackCheck?.let(playbackCheckHandler::removeCallbacks)
        normalPlaybackCheck = null
        normalPlaybackCheckAtMs = 0L
    }

    private fun scheduleNormalPlaybackCheck(nowMs: Long) {
        if (!canCheckNormalPlayback()) {
            cancelNormalPlaybackCheck()
            return
        }
        // Frames evaluate playback themselves. Keep an idle-frame check as well as exact
        // grace deadlines, without forcing a second MediaSession read during healthy capture.
        val lastFrameAt = lastNormalAudioFrameAtMs
        val pollAt = if (lastFrameAt != null && nowMs - lastFrameAt < PLAYBACK_CHECK_INTERVAL_MS) {
            lastFrameAt + PLAYBACK_CHECK_INTERVAL_MS
        } else nowMs + PLAYBACK_CHECK_INTERVAL_MS
        val dueAt = minOf(pollAt,
            normalPlaybackPolicy.nextEvaluationAtMs ?: Long.MAX_VALUE)
        if (normalPlaybackCheck != null && normalPlaybackCheckAtMs <= dueAt) return
        cancelNormalPlaybackCheck()
        val generation = normalPlaybackGeneration
        lateinit var check: Runnable
        check = Runnable {
            if (normalPlaybackCheck !== check || generation != normalPlaybackGeneration) return@Runnable
            normalPlaybackCheck = null
            normalPlaybackCheckAtMs = 0L
            if (!canCheckNormalPlayback()) return@Runnable
            val now = SystemClock.elapsedRealtime()
            val frameAge = lastNormalAudioFrameAtMs?.let { now - it } ?: Long.MAX_VALUE
            val deadlineDue = normalPlaybackPolicy.nextEvaluationAtMs?.let { now >= it } == true
            if (frameAge < PLAYBACK_CHECK_INTERVAL_MS && !deadlineDue) {
                scheduleNormalPlaybackCheck(now)
                return@Runnable
            }
            normalMediaPlaybackOnly = mediaPlaybackOnlyProvider?.invoke() ?: normalMediaPlaybackOnly
            // Old envelopes are not evidence that audio is still playing after capture stops.
            val activity = max(
                if (frameAge < PLAYBACK_CHECK_INTERVAL_MS) lastNormalAudioActivity else 0f,
                if (AudioRouteDiagnostics.isMusicActive(context)) SILENCE_ACTIVITY_THRESHOLD else 0f
            )
            val decision = evaluateNormalPlayback(now, activity, fromDeadline = true)
            if (!decision.allowOutput) {
                suppressNormalMatrixOutput(decision)
            } else if (!decision.retainSession && activity < SILENCE_ACTIVITY_THRESHOLD &&
                frameAge >= MatrixAudioSilencePolicy.RELEASE_MS
            ) {
                // AUDIO_FALLBACK permits future frames, but cannot retain a silent, stalled
                // capture forever. Never register or replay an old lit frame from this timer.
                releaseMatrixForSilence()
            }
        }
        normalPlaybackCheck = check
        normalPlaybackCheckAtMs = dueAt
        // Snapshot reads can take time; convert the absolute deadline at enqueue time.
        if (!playbackCheckHandler.postDelayed(check, (dueAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L))) {
            cancelNormalPlaybackCheck()
        }
    }

    private fun submitTrackTitleFrame() {
        if (!trackTitleAnimation.active) {
            submitMatrixFrame(frameForPhysicalDevice())
            lastFrameHadTrackTitle = false
            trackTitleRenderer?.clear()
            return
        }
        val text = try {
            trackTitleAnimation.textX?.let { requireNotNull(trackTitleRenderer).render(it) }
        } catch (error: Exception) {
            AppLogger.w(TAG, "Track title rendering failed", error)
            trackTitleAnimation.cancel()
            trackTitleRenderer?.clear()
            null
        }
        if (trackTitleComposite.size != frameBuffer.size) {
            trackTitleComposite = IntArray(frameBuffer.size)
            trackTitleColumnHeights = GlyphMatrixPreviewGeometry.columnHeights(matrixProfile, matrixLength)
        }
        val preserveTextBrightness = text != null && trackTitleRenderer?.preservesTextBrightness == true
        MatrixTrackTitleCompositor.compose(
            frameBuffer, text, trackTitleAnimation.backgroundBrightness, matrixLength,
            trackTitleColumnHeights, trackTitleComposite,
            preserveTextBrightness = preserveTextBrightness
        )
        submitMatrixFrame(frameForPhysicalDevice(trackTitleComposite))
        lastFrameHadTrackTitle = trackTitleAnimation.active
    }

    override fun setOutputGamma(gamma: Float) {
        outputGamma = gamma.coerceIn(0.6f, 2.6f)
        cachedBrightnessLutGamma = Float.NaN
    }

    override fun setLevelAutoScaleEnabled(enabled: Boolean) {
        if (levelAutoScaleEnabled != enabled) {
            levelAutoScaleEnabled = enabled
            resetLevelScaleTracking()
        }
    }

    override fun setAutoScaleStrategy(strategy: GlyphAutoScaleStrategy) {
        if (autoScaleStrategy != strategy) {
            autoScaleStrategy = strategy
            resetLevelScaleTracking()
            resetSpectrumScaleTracking()
            resetAllBrightnessScaleTracking()
        }
    }

    override fun setVisualTuningOverride(tuning: GlyphVisualTuning?) {
        visualTuningOverride = tuning
    }

    override fun setSpectrumAutoScaleEnabled(enabled: Boolean) {
        if (spectrumAutoScaleEnabled != enabled) {
            spectrumAutoScaleEnabled = enabled
            resetSpectrumScaleTracking()
        }
    }

    override fun setAllBrightnessAutoScaleEnabled(enabled: Boolean) {
        if (allBrightnessAutoScaleEnabled != enabled) {
            allBrightnessAutoScaleEnabled = enabled
            resetAllBrightnessScaleTracking()
        }
    }

    override fun setAutoScaleWindowSeconds(seconds: Float) {
        val nextWindowMs = seconds.coerceIn(5f, 60f) * 1_000f
        if (autoScaleWindowMs != nextWindowMs) {
            autoScaleWindowMs = nextWindowMs
        }
    }

    override fun setAutoScaleOffset(offset: Float) {
        val nextOffset = offset.coerceIn(0f, 0.4f)
        if (autoScaleOffset != nextOffset) {
            autoScaleOffset = nextOffset
            resetLevelScaleTracking()
            resetSpectrumScaleTracking()
            resetAllBrightnessScaleTracking()
        }
    }

    override fun setSmoothing(smoothing: Float, smoothingBalance: Float) = Unit

    override fun updateAnalysis(
        lowEnergy: Float,
        highEnergy: Float,
        leftLevel: Float,
        rightLevel: Float,
        spectrumBands: FloatArray?,
        spectrumRawPeak: Float,
        phone4aBaseBandLevel: Float,
        waveformSamples: FloatArray?,
        leftWaveformSamples: FloatArray?,
        rightWaveformSamples: FloatArray?
    ) {
        this.lowEnergy = lowEnergy.coerceIn(0f, 1f)
        this.highEnergy = highEnergy.coerceIn(0f, 1f)
        this.leftLevel = leftLevel.coerceIn(0f, 1f)
        this.rightLevel = rightLevel.coerceIn(0f, 1f)
        val raw = spectrumBands ?: FloatArray(0)
        val resampled = if (matrixProfile == GlyphDeviceProfile.PHONE4A_PRO_MATRIX && raw.size > 13) {
            downsampleBands(raw, 13)
        } else {
            raw
        }
        val openReel = GlyphPatternRegistry.recipeFor(glyphMode)?.renderMode == GlyphPatternRenderMode.MATRIX_OPEN_REEL
        // SpectrumAnalyzer.bands is normalized to its own maximum even for tiny noise. Its
        // maximum is not an absolute signal level. Keep Open Reel's established analysis path.
        rawSpectrumPeak = if (openReel) resampled.maxOrNull()?.coerceIn(0f, 1f) ?: 0f
            else spectrumRawPeak.coerceIn(0f, 1f)
        if (!openReel) {
            hasSpectrumAnalysis = true
            val wasQuiet = spectrumSignalGate.quiet
            spectrumSignalGate.update(rawSpectrumPeak, waveformSamples, SystemClock.elapsedRealtime())
            if (spectrumSignalGate.quiet) {
                if (!wasQuiet) {
                    legacySpectrumAutoScale.reset()
                    spectrumAutoGain.reset()
                    spectrumOverallLevelEnvelope.reset()
                    spectrumVisualDynamicsState.reset()
                    if (GlyphPatternRegistry.kindOf(glyphMode) == GlyphPatternKind.SPECTRUM) resetLevelScaleTracking()
                }
                if (smoothedSpectrumBands.size != resampled.size) smoothedSpectrumBands = FloatArray(resampled.size)
                smoothedSpectrumBands.fill(0f)
                this.spectrumBands = smoothedSpectrumBands
            } else {
                // Start releasing the old shape immediately, before AGC can magnify noise.
                val input = if (spectrumSignalGate.holdGainIncrease) {
                    if (normalizedSpectrumBands.size != resampled.size) normalizedSpectrumBands = FloatArray(resampled.size)
                    normalizedSpectrumBands.also { it.fill(0f) }
                } else resampled
                this.spectrumBands = normalizeSpectrumBands(applySpectrumSmoothing(input), rawSpectrumPeak)
            }
        } else {
            this.spectrumBands = normalizeSpectrumBands(applySpectrumSmoothing(resampled), rawSpectrumPeak)
        }
        this.waveformSamples = waveformSamples?.copyOf() ?: FloatArray(0)
        this.leftWaveformSamples = leftWaveformSamples?.copyOf() ?: FloatArray(0)
        this.rightWaveformSamples = rightWaveformSamples?.copyOf() ?: FloatArray(0)
    }

    private fun applySpectrumSmoothing(input: FloatArray): FloatArray {
        if (input.isEmpty()) return input
        if (smoothedSpectrumBands.size != input.size) {
            smoothedSpectrumBands = input.copyOf()
            return smoothedSpectrumBands
        }
        for (i in input.indices) {
            val v = input[i].coerceIn(0f, 1f)
            val alpha = if (v > smoothedSpectrumBands[i]) {
                SPECTRUM_SMOOTHING_ATTACK
            } else {
                SPECTRUM_SMOOTHING_RELEASE
            }
            smoothedSpectrumBands[i] += (v - smoothedSpectrumBands[i]) * alpha
        }
        return smoothedSpectrumBands
    }

    private fun downsampleBands(input: FloatArray, targetCount: Int): FloatArray {
        if (input.size <= targetCount) return input
        val out = FloatArray(targetCount)
        for (i in 0 until targetCount) {
            val f0 = (i.toFloat() / targetCount) * input.size
            val f1 = ((i + 1f) / targetCount) * input.size
            val k0 = f0.toInt().coerceIn(0, input.lastIndex)
            val k1 = (f1.toInt() - 1).coerceIn(k0, input.lastIndex)
            var sum = 0f
            var count = 0
            for (k in k0..k1) { sum += input[k]; count++ }
            out[i] = if (count > 0) sum / count else 0f
        }
        return out
    }

    private fun normalizeSpectrumBands(
        input: FloatArray,
        spectrumRawPeak: Float
    ): FloatArray {
        val rawPeak = spectrumRawPeak.coerceIn(0f, 1f)
        if (!spectrumAutoScaleEnabled) return input

        val now = SystemClock.elapsedRealtime()
        if (autoScaleStrategy == GlyphAutoScaleStrategy.LEGACY) {
            if (GlyphPatternRegistry.recipeFor(glyphMode)?.renderMode != GlyphPatternRenderMode.MATRIX_OPEN_REEL &&
                spectrumSignalGate.holdGainIncrease) return input
            return legacySpectrumAutoScale.update(
                input = input,
                nowMs = now,
                windowMs = autoScaleWindowMs,
                offset = autoScaleOffset,
                output = normalizedSpectrumBands
            ).also { normalizedSpectrumBands = it }
        }

        val gain = spectrumAutoGain.update(
            referenceRaw = rawPeak,
            nowMs = now,
            targetLevel = effectiveAutoScaleTargetLevel(autoScaleOffset),
            gainUpTauSeconds = SPECTRUM_AUTO_GAIN_UP_TAU_SECONDS,
            holdGainIncrease = rawPeak < SILENCE_ACTIVITY_THRESHOLD ||
                (GlyphPatternRegistry.recipeFor(glyphMode)?.renderMode != GlyphPatternRenderMode.MATRIX_OPEN_REEL && spectrumSignalGate.holdGainIncrease)
        )
        if (normalizedSpectrumBands.size != input.size) {
            normalizedSpectrumBands = FloatArray(input.size)
        }

        val displayOverallLevel = spectrumOverallLevelEnvelope.update(
            targetLevel = spectrumOverallLevelTarget(rawPeak, gain),
            nowMs = now
        )
        applySpectrumOverallLevel(
            normalizedBands = input,
            overallLevel = displayOverallLevel,
            output = normalizedSpectrumBands
        )
        return applyAdaptiveSpectrumVisualDynamics(
            agcBands = normalizedSpectrumBands,
            autoScaleEnabled = spectrumAutoScaleEnabled,
            strategy = autoScaleStrategy,
            profile = matrixProfile,
            patternId = glyphMode,
            patternKind = GlyphPatternRegistry.kindOf(glyphMode),
            state = spectrumVisualDynamicsState,
            nowMs = now,
            windowMs = autoScaleWindowMs,
            override = visualTuningOverride,
            output = normalizedSpectrumBands
        )
    }

    private fun resetSpectrumScaleTracking() {
        spectrumSignalGate.reset()
        hasSpectrumAnalysis = false
        legacySpectrumAutoScale.reset()
        spectrumAutoGain.reset()
        spectrumOverallLevelEnvelope.reset()
        rawSpectrumPeak = 0f
        smoothedSpectrumBands = FloatArray(0)
        normalizedSpectrumBands = FloatArray(0)
        spectrumVisualDynamicsState.reset()
    }

    private fun resetAllBrightnessScaleTracking() {
        legacyAllBrightnessAutoScale.reset()
        allBrightnessAutoGain.reset()
        allBrightnessVisualDynamicsExpander.reset()
        allBrightnessGateOn = false
    }

    private fun resetLevelScaleTracking() {
        legacyLevelAutoScale.reset()
        levelAutoGain.reset()
        levelVisualDynamicsExpander.reset()
    }

    private fun normalizeLevelForMode(level: Float, nowMs: Long): Float {
        if (!levelAutoScaleEnabled || !isLevelAutoScaleMode()) return level
        if (autoScaleStrategy == GlyphAutoScaleStrategy.LEGACY) {
            return legacyLevelAutoScale.update(
                value = level,
                nowMs = nowMs,
                windowMs = autoScaleWindowMs,
                offset = autoScaleOffset
            )
        }
        val gain = levelAutoGain.update(
            referenceRaw = level,
            nowMs = nowMs,
            targetLevel = effectiveAutoScaleTargetLevel(autoScaleOffset),
            gainUpTauSeconds = autoScaleWindowMs / 1_000f,
            holdGainIncrease = level < SILENCE_ACTIVITY_THRESHOLD
        )
        return applyAdaptiveVisualDynamics(
            agcLevel = level * gain,
            autoScaleEnabled = levelAutoScaleEnabled,
            strategy = autoScaleStrategy,
            profile = matrixProfile,
            patternId = glyphMode,
            patternKind = GlyphPatternRegistry.kindOf(glyphMode),
            expander = levelVisualDynamicsExpander,
            nowMs = nowMs,
            windowMs = autoScaleWindowMs,
            override = visualTuningOverride
        )
    }

    private fun isLevelAutoScaleMode(): Boolean {
        return GlyphPatternRegistry.isLevelAutoScale(glyphMode)
    }

    private fun normalizeAllBrightnessLevel(level: Float, nowMs: Long): Float {
        if (!allBrightnessAutoScaleEnabled) return level
        if (autoScaleStrategy == GlyphAutoScaleStrategy.LEGACY) {
            return legacyAllBrightnessAutoScale.update(
                value = level,
                nowMs = nowMs,
                windowMs = autoScaleWindowMs,
                offset = autoScaleOffset
            )
        }

        allBrightnessGateOn = if (allBrightnessGateOn) {
            level > ALL_BRIGHTNESS_OFF_THRESHOLD
        } else {
            level >= ALL_BRIGHTNESS_ON_THRESHOLD
        }

        val gain = allBrightnessAutoGain.update(
            referenceRaw = level,
            nowMs = nowMs,
            targetLevel = effectiveAutoScaleTargetLevel(autoScaleOffset),
            gainUpTauSeconds = autoScaleWindowMs / 1_000f,
            holdGainIncrease = !allBrightnessGateOn
        )
        return if (allBrightnessGateOn) {
            applyAdaptiveVisualDynamics(
                agcLevel = level * gain,
                autoScaleEnabled = allBrightnessAutoScaleEnabled,
                strategy = autoScaleStrategy,
                profile = matrixProfile,
                patternId = glyphMode,
                patternKind = GlyphPatternRegistry.kindOf(glyphMode),
                expander = allBrightnessVisualDynamicsExpander,
                nowMs = nowMs,
                windowMs = autoScaleWindowMs,
                override = visualTuningOverride
            )
        } else {
            0f
        }
    }

    override fun updateLevel(level: Float) {
        val now = SystemClock.elapsedRealtime()
        val activity = max(max(level.coerceIn(0f, 1f), max(leftLevel, rightLevel)), rawSpectrumPeak)
        if (matrixLength <= 0 || sessionStopped) {
            pendingLevel = level
            return
        }
        val renderMode = GlyphPatternRegistry.recipeFor(glyphMode)?.renderMode ?: GlyphPatternRenderMode.MATRIX_BAR
        val spectrumQuiet = renderMode != GlyphPatternRenderMode.MATRIX_OPEN_REEL &&
            hasSpectrumAnalysis && spectrumSignalGate.quiet &&
            GlyphPatternRegistry.kindOf(glyphMode) == GlyphPatternKind.SPECTRUM
        val visualActivity = if (spectrumQuiet) 0f else activity
        // Smoothed UI/RMS envelopes can outlive the signal. Do not mistake their tails for a
        // different audio source when deciding whether a stopped MediaSession may fall back.
        val mediaActivity = if (hasSpectrumAnalysis) max(rawSpectrumPeak, max(lowEnergy, highEnergy)) else activity
        val silenceReleasePossible = visualActivity < SILENCE_ACTIVITY_THRESHOLD && (
            (silenceStartedAt > 0L && now - silenceStartedAt >= MatrixAudioSilencePolicy.RELEASE_MS) ||
                renderMode == GlyphPatternRenderMode.MATRIX_RAIN ||
                renderMode == GlyphPatternRenderMode.MATRIX_SPECTROGRAM ||
                renderMode == GlyphPatternRenderMode.MATRIX_RIPPLE)
        val normalPlayback = if (renderMode != GlyphPatternRenderMode.MATRIX_OPEN_REEL) {
            evaluateNormalPlayback(now, mediaActivity, silenceReleasePossible = silenceReleasePossible)
        } else null
        val retainSession = normalPlayback?.retainSession == true
        if (normalPlayback?.cancelTitle == true && trackTitleAnimation.active) resetTrackTitle()
        if (normalPlayback?.allowOutput == false) {
            suppressNormalMatrixOutput(normalPlayback)
            return
        }
        if (!isSessionOpen && !sessionRecovery.pending && !matrixReleasedForSilence) {
            pendingLevel = level
            return
        }
        if (!isSessionOpen && !matrixReleasedForSilence) {
            pendingLevel = level
            if ((!retainSession && activity < SILENCE_ACTIVITY_THRESHOLD) || !tryRegisterMatrixSession(now, "output recovery")) return
        }
        pendingLevel = -1f

        val clamped = level.coerceIn(0f, 1f)
        var renderLevel = if (spectrumQuiet) 0f else if (renderMode == GlyphPatternRenderMode.ALL_BRIGHTNESS) {
            if (isAllBrightnessOff(clamped, allBrightnessAutoScaleEnabled, autoScaleStrategy)) {
                0f
            } else {
                normalizeAllBrightnessLevel(clamped, now)
            }
        } else {
            normalizeLevelForMode(clamped, now)
        }
        // Legacy offsets/dynamics may lift a zero input. In normal Matrix modes, a zero
        // audio envelope must still be zero; Open Reel keeps its existing motion/display path.
        if (normalPlayback != null && clamped <= 0f) renderLevel = 0f
        val openReelPlayback = if (normalPlayback != null) normalPlaybackSnapshot
            else MediaSessionPlaybackGate.currentPlaybackSnapshot(context)
        if (matrixTrackTitleEnabled && openReelPlayback != null) updateTrackTitle(openReelPlayback, now, retainSession)
        val holdOpenReelFrameForPause =
            openReelPlayback?.motionPaused == true
        var silenceDecision = MatrixAudioSilencePolicy.evaluate(
            renderMode = renderMode,
            activity = visualActivity,
            silenceElapsedMs = 0L,
            holdOpenReelFrameForPause = holdOpenReelFrameForPause,
        )
        if (
            previewDeviceProfile != null &&
            renderMode != GlyphPatternRenderMode.MATRIX_OPEN_REEL &&
            silenceDecision.isSilent && !retainSession
        ) {
            spectrumOverallLevelEnvelope.reset()
            spectrumVisualDynamicsState.reset()
            frameBuffer.fill(COLOR_OFF)
            submitMatrixFrame(frameBuffer)
            return
        }
        val isSilent = silenceDecision.isSilent
        if (isSilent && !retainSession) {
            spectrumOverallLevelEnvelope.reset()
            spectrumVisualDynamicsState.reset()
        }
        val silenceElapsedMs = if (isSilent) {
            if (silenceStartedAt <= 0L) {
                silenceStartedAt = now
            }
            now - silenceStartedAt
        } else {
            0L
        }
        silenceDecision = MatrixAudioSilencePolicy.evaluate(
            renderMode = renderMode,
            activity = visualActivity,
            silenceElapsedMs = silenceElapsedMs,
            holdOpenReelFrameForPause = holdOpenReelFrameForPause,
        )
        val silenceDrainsBeforeRelease = silenceDecision.drainsBeforeRelease
        val renderingSilenceDrain = isSilent && silenceDrainsBeforeRelease
        val rippleDrainProgress = if (renderingSilenceDrain && renderMode == GlyphPatternRenderMode.MATRIX_RIPPLE) {
            (silenceElapsedMs / RIPPLE_SILENCE_DRAIN_MS.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        if (isSilent && !silenceDrainsBeforeRelease && !retainSession) {
            if (!matrixTurnedOffForSilence && silenceDecision.blackoutDue) {
                blackoutMatrixForSilence()
            }
            if (!matrixReleasedForSilence && silenceDecision.releaseDue) {
                releaseMatrixForSilence()
            }
            if (!silenceDecision.renderWhileSilent) {
                return
            }
        }
        if (isSilent && matrixReleasedForSilence && !retainSession) {
            return
        }
        if (!isSilent) {
            silenceStartedAt = 0L
        }
        if (renderingSilenceDrain) {
            lastPreviewLevel = 0f // Audio is zero even while the pattern's history finishes fading.
            renderLevel = when (renderMode) {
                GlyphPatternRenderMode.MATRIX_RIPPLE -> (1f - (rippleDrainProgress * 0.15f)).coerceIn(0f, 1f)
                else -> 0f
            }
        } else {
            lastPreviewLevel = renderLevel
        }
        if (matrixTurnedOffForSilence && (!isSilent || retainSession)) {
            recoveryTestSessionHeld = false
            recoveryTestFrameLogPending = true
            logRecoveryTest("resume", detail = "next normal frame uses current session; LED unverified")
            AppLogger.i(TAG, "Matrix output resumed: mediaRetained=$retainSession silenceReleased=$matrixReleasedForSilence")
            matrixTurnedOffForSilence = false
            lastRenderSignature = Long.MIN_VALUE
            lastRenderedMode = null
        }

        if (matrixReleasedForSilence && (!isSilent || retainSession)) {
            sessionRecovery.request(now, immediate = true)
            if (!tryRegisterMatrixSession(now, "audio/media resume")) return
        }

        val frameIntervalMs = if (matrixSmoothMotionEnabled) {
            FRAME_INTERVAL_SMOOTH_MS
        } else {
            FRAME_INTERVAL_REDUCED_MS
        }
        if (now - lastRenderAt < frameIntervalMs) return
        lastRenderAt = now

        if (spectrumQuiet && !renderingSilenceDrain) {
            frameBuffer.fill(COLOR_OFF)
            lastRenderSignature = Long.MIN_VALUE
            lastRenderedMode = null
            lastPreviewLevel = 0f
            if (trackTitleAnimation.active || lastFrameHadTrackTitle) submitTrackTitleFrame()
            else submitMatrixFrame(frameForPhysicalDevice())
            return
        }

        when (
            val result = renderEngine.render(
                MatrixRenderInput(
                    nowMs = now,
                    renderMode = renderMode,
                    renderLevel = renderLevel,
                    openReelPlayback = openReelPlayback,
                    renderingSilenceDrain = renderingSilenceDrain,
                    rippleDrainProgress = rippleDrainProgress,
                    frameIntervalMs = frameIntervalMs
                )
            )
        ) {
            MatrixRenderResult.ReuseLastFrame -> {
                if (trackTitleAnimation.active || lastFrameHadTrackTitle) submitTrackTitleFrame()
                else deliverLastMatrixFrame()
            }
            is MatrixRenderResult.GeneratedFrame -> {
                if (trackTitleAnimation.active || lastFrameHadTrackTitle) submitTrackTitleFrame()
                else submitMatrixFrame(result.deviceFrame)
                if (
                    renderingSilenceDrain &&
                    !retainSession &&
                    result.silenceDrainComplete &&
                    isSessionOpen &&
                    !matrixReleasedForSilence
                ) {
                    releaseMatrixForSilence()
                }
            }
        }
    }

    // Frame generation only. SDK/session operations stay in the outer controller.
    private inner class MatrixRenderEngine {
        fun render(input: MatrixRenderInput): MatrixRenderResult {
            val now = input.nowMs
            val renderMode = input.renderMode
            val renderLevel = input.renderLevel
            val openReelPlayback = input.openReelPlayback
            val renderingSilenceDrain = input.renderingSilenceDrain
            val rippleDrainProgress = input.rippleDrainProgress
            val frameIntervalMs = input.frameIntervalMs

        val litRows = (renderLevel * matrixLength).roundToInt().coerceIn(0, matrixLength)
        val renderBrightness = matrixBrightnessFor(renderLevel)
        lastLitRows = litRows
        lastMatrixBrightness = renderBrightness

        if (frameBuffer.size != matrixLength * matrixLength) {
            frameBuffer = IntArray(matrixLength * matrixLength)
        }

        val barWidth = (matrixLength / 8).coerceAtLeast(1)
        val leftCenter = (matrixLength * 0.35f).roundToInt().coerceIn(0, matrixLength - 1)
        val rightCenter = (matrixLength * 0.65f).roundToInt().coerceIn(0, matrixLength - 1)
        val virtualRows = renderLevel.coerceIn(0f, 1f) * matrixLength
        val fullRows = virtualRows.toInt().coerceIn(0, matrixLength)
        val edgeRowBrightness = if (binaryMode) {
            COLOR_OFF
        } else {
            ((virtualRows - fullRows) * COLOR_ON).roundToInt().coerceIn(COLOR_OFF, COLOR_ON)
        }
        val circleRingCount = (((matrixLength - 1) / 2f).toInt()).coerceAtLeast(1)
        val virtualRings = renderLevel.coerceIn(0f, 1f) * circleRingCount
        val fullRings = virtualRings.toInt().coerceIn(0, circleRingCount)
        val edgeRingBrightness = if (binaryMode) {
            COLOR_OFF
        } else {
            ((virtualRings - fullRings) * COLOR_ON).roundToInt().coerceIn(COLOR_OFF, COLOR_ON)
        }
        val allBrightnessFrameBrightness = if (renderMode == GlyphPatternRenderMode.ALL_BRIGHTNESS) {
            if (
                isAllBrightnessDisplayOff(
                    displayLevel = renderLevel,
                    autoScaleEnabled = allBrightnessAutoScaleEnabled,
                    strategy = autoScaleStrategy,
                    adaptiveGateOn = allBrightnessGateOn
                )
            ) {
                COLOR_OFF
            } else {
                val normalized = ((renderLevel - ALL_BRIGHTNESS_CURVE_FLOOR) / (1f - ALL_BRIGHTNESS_CURVE_FLOOR))
                    .coerceIn(0f, 1f)
                val shaped = normalized.pow(outputGamma)
                (ALL_BRIGHTNESS_MIN_LIGHT_MATRIX +
                    ((ALL_BRIGHTNESS_MAX_LIGHT_MATRIX - ALL_BRIGHTNESS_MIN_LIGHT_MATRIX) * shaped))
                    .roundToInt()
                    .coerceIn(COLOR_OFF, COLOR_ON)
            }
        } else {
            COLOR_OFF
        }
        if (experimentalPerformanceOptimizationsEnabled) {
            val renderSignature = when (renderMode) {
                GlyphPatternRenderMode.MATRIX_SPECTRUM ->
                    computeSpectrumRenderSignature(renderLevel, centerLowToHigh = false)
                GlyphPatternRenderMode.MATRIX_SPECTRUM_CENTER ->
                    computeSpectrumRenderSignature(renderLevel, centerLowToHigh = true)
                GlyphPatternRenderMode.MATRIX_SPECTRUM_BOTTOM ->
                    computeSpectrumRenderSignature(renderLevel, centerLowToHigh = false)
                else -> computeRenderSignature(
                    renderMode = renderMode,
                    fullRows = fullRows,
                    edgeRowBrightness = edgeRowBrightness,
                    fullRings = fullRings,
                    edgeRingBrightness = edgeRingBrightness,
                    allBrightness = allBrightnessFrameBrightness
                )
            }
            if (MatrixFrameOptimizer.shouldReuseFrame(renderSignature, lastRenderSignature)) {
                return MatrixRenderResult.ReuseLastFrame
            }
            lastRenderSignature = renderSignature ?: Long.MIN_VALUE
        } else {
            lastRenderSignature = Long.MIN_VALUE
        }

        val supportsDiffRendering = experimentalPerformanceOptimizationsEnabled &&
            MatrixFrameOptimizer.supportsDiffRendering(renderMode)
        val diffModeContinuing = supportsDiffRendering && lastRenderedMode == renderMode

        if (!diffModeContinuing && renderMode != GlyphPatternRenderMode.ALL_BRIGHTNESS) {
            frameBuffer.fill(COLOR_OFF)
        }
        var silenceDrainComplete = false

        fun rowBrightnessForMeter(index: Int): Int {
            return when {
                index < fullRows -> COLOR_ON
                index == fullRows && fullRows < matrixLength -> edgeRowBrightness
                else -> COLOR_OFF
            }
        }

        fun sampleBandForRatio(ratio: Float): Float {
            if (spectrumBands.isNotEmpty()) {
                if (spectrumBands.size == 1) return spectrumBands[0].coerceIn(0f, 1f)
                val scaled = ratio.coerceIn(0f, 1f) * (spectrumBands.size - 1)
                val lo = scaled.toInt().coerceIn(0, spectrumBands.lastIndex)
                val hi = (lo + 1).coerceIn(0, spectrumBands.lastIndex)
                val t = scaled - lo
                return ((spectrumBands[lo] * (1f - t)) + (spectrumBands[hi] * t)).coerceIn(0f, 1f)
            }
            return ((lowEnergy * (1f - ratio)) + (highEnergy * ratio)).coerceIn(0f, 1f)
        }

        fun drawBar(centerX: Int) {
            val startX = (centerX - barWidth / 2).coerceAtLeast(0)
            val endXExclusive = (startX + barWidth).coerceAtMost(matrixLength)

            if (supportsDiffRendering) {
                ensureRowBrightnessCache()
                for (row in 0 until matrixLength) {
                    val brightness = rowBrightnessForMeter(row)
                    val y = if (reverseDirection) row else (matrixLength - 1 - row)
                    if (diffModeContinuing && lastRowBrightnessByRow[y] == brightness) continue
                    val rowOffset = y * matrixLength
                    for (x in startX until endXExclusive) {
                        frameBuffer[rowOffset + x] = brightness
                    }
                    lastRowBrightnessByRow[y] = brightness
                }
                return
            }

            MatrixBarPatternRenderer.render(
                frame = frameBuffer,
                matrixLength = matrixLength,
                centerX = centerX,
                barWidth = barWidth,
                fullRows = fullRows,
                edgeRowBrightness = edgeRowBrightness,
                reverseDirection = reverseDirection,
                colorOn = COLOR_ON
            )
        }

        fun drawSpectrum(centerLowToHigh: Boolean, anchorBottom: Boolean = false) {
            val centerY = matrixLength / 2
            val maxPixelsByColumn = buildColumnMaxPixels(matrixLength, matrixProfile)
            val bandIndexByColumn = if (spectrumBands.isNotEmpty() && experimentalPerformanceOptimizationsEnabled) {
                buildSpectrumBandIndexMap(matrixLength, spectrumBands.size, centerLowToHigh, reverseDirection)
            } else {
                null
            }
            if (supportsDiffRendering) {
                ensureSpectrumColumnCaches()
            }

            fun sampleBandForColumn(x: Int): Float {
                if (spectrumBands.isNotEmpty()) {
                    val idx = bandIndexByColumn?.get(x) ?: run {
                        val sampledX = if (!centerLowToHigh && reverseDirection) {
                            matrixLength - 1 - x
                        } else {
                            x
                        }
                        val rawRatio = if (centerLowToHigh) {
                            val center = (matrixLength - 1f) / 2f
                            if (center <= 0f) 0f else (kotlin.math.abs(sampledX - center) / center).coerceIn(0f, 1f)
                        } else {
                            if (matrixLength <= 1) 0f else (sampledX / (matrixLength - 1f)).coerceIn(0f, 1f)
                        }
                        val ratio = if (centerLowToHigh && reverseDirection) 1f - rawRatio else rawRatio
                        (ratio * (spectrumBands.size - 1)).roundToInt().coerceIn(0, spectrumBands.lastIndex)
                    }
                    return spectrumBands[idx].coerceIn(0f, 1f)
                }
                val sampledX = if (!centerLowToHigh && reverseDirection) {
                    matrixLength - 1 - x
                } else {
                    x
                }
                val rawRatio = if (centerLowToHigh) {
                    val center = (matrixLength - 1f) / 2f
                    if (center <= 0f) 0f else (kotlin.math.abs(sampledX - center) / center).coerceIn(0f, 1f)
                } else {
                    if (matrixLength <= 1) 0f else (sampledX / (matrixLength - 1f)).coerceIn(0f, 1f)
                }
                val ratio = if (centerLowToHigh && reverseDirection) 1f - rawRatio else rawRatio
                return ((lowEnergy * (1f - ratio)) + (highEnergy * ratio)).coerceIn(0f, 1f)
            }

            for (x in 0 until matrixLength) {
                val band = sampleBandForColumn(x)
                val maxPx = maxPixelsByColumn[x].coerceAtLeast(1)
                val weightedLevel = (renderLevel * band).coerceIn(0f, 1f)
                val virtualPx = maxPx * weightedLevel
                val fullPx = virtualPx.toInt().coerceIn(0, maxPx)
                val edgeBrightness = if (binaryMode) {
                    COLOR_OFF
                } else {
                    ((virtualPx - fullPx) * COLOR_ON).roundToInt().coerceIn(COLOR_OFF, COLOR_ON)
                }
                if (supportsDiffRendering &&
                    diffModeContinuing &&
                    lastSpectrumFullPxByColumn[x] == fullPx &&
                    lastSpectrumEdgeBrightnessByColumn[x] == edgeBrightness
                ) continue
                if (supportsDiffRendering) {
                    clearSpectrumColumn(x)
                }
                if (fullPx <= 0 && edgeBrightness <= 0) {
                    if (supportsDiffRendering) {
                        lastSpectrumFullPxByColumn[x] = fullPx
                        lastSpectrumEdgeBrightnessByColumn[x] = edgeBrightness
                    }
                    continue
                }

                if (anchorBottom) {
                    val columnHeight = maxPx.coerceAtLeast(1)
                    val topPadding = (matrixLength - columnHeight) / 2
                    val bottomY = (topPadding + columnHeight - 1).coerceIn(0, matrixLength - 1)
                    for (step in 0 until fullPx.coerceAtMost(columnHeight)) {
                        val y = (bottomY - step).coerceIn(0, matrixLength - 1)
                        frameBuffer[y * matrixLength + x] = COLOR_ON
                    }
                    if (edgeBrightness > 0 && fullPx < columnHeight) {
                        val y = (bottomY - fullPx).coerceIn(0, matrixLength - 1)
                        frameBuffer[y * matrixLength + x] = edgeBrightness
                    }
                } else {
                    // 奇数画素で中央軸対称にする
                    val oddFullPx = if (fullPx % 2 == 0) (fullPx - 1).coerceAtLeast(0) else fullPx
                    val fullHalf = oddFullPx / 2

                    // 中央を軸に、まず full の明るさで埋める
                    for (dy in 0 until if (oddFullPx > 0) fullHalf + 1 else 0) {
                        val yTop = (centerY - dy).coerceIn(0, matrixLength - 1)
                        val yBottom = (centerY + dy).coerceIn(0, matrixLength - 1)
                        frameBuffer[yTop * matrixLength + x] = COLOR_ON
                        frameBuffer[yBottom * matrixLength + x] = COLOR_ON
                    }

                    // 端の1段だけ partial 明るさにして、Matrix Bar に近い見た目へ寄せる
                    if (edgeBrightness > 0 && oddFullPx < maxPx) {
                        val edgeOffset = if (oddFullPx == 0) 0 else fullHalf + 1
                        val yTop = (centerY - edgeOffset).coerceIn(0, matrixLength - 1)
                        val yBottom = (centerY + edgeOffset).coerceIn(0, matrixLength - 1)
                        frameBuffer[yTop * matrixLength + x] = edgeBrightness
                        frameBuffer[yBottom * matrixLength + x] = edgeBrightness
                    }
                }
                if (supportsDiffRendering) {
                    lastSpectrumFullPxByColumn[x] = fullPx
                    lastSpectrumEdgeBrightnessByColumn[x] = edgeBrightness
                }
            }
        }

        fun drawSkyline() {
            val maxPixelsByColumn = buildColumnMaxPixels(matrixLength, matrixProfile)
            for (x in 0 until matrixLength) {
                val ratio = if (matrixLength <= 1) 0f else x / (matrixLength - 1f)
                val smoothedBand = (
                    sampleBandForRatio((ratio - 0.08f).coerceIn(0f, 1f)) * 0.2f +
                        sampleBandForRatio((ratio - 0.04f).coerceIn(0f, 1f)) * 0.3f +
                        sampleBandForRatio(ratio) * 0.35f +
                        sampleBandForRatio((ratio + 0.04f).coerceIn(0f, 1f)) * 0.1f +
                        sampleBandForRatio((ratio + 0.08f).coerceIn(0f, 1f)) * 0.05f
                    ).coerceIn(0f, 1f)
                val columnHeight = maxPixelsByColumn[x].coerceAtLeast(1)
                val weightedLevel = (renderLevel * (0.18f + smoothedBand * 0.82f)).coerceIn(0f, 1f)
                val virtualPx = columnHeight * weightedLevel
                val fullPx = virtualPx.toInt().coerceIn(0, columnHeight)
                val edgeBrightness = if (binaryMode) {
                    COLOR_OFF
                } else {
                    ((virtualPx - fullPx) * COLOR_ON).roundToInt().coerceIn(COLOR_OFF, COLOR_ON)
                }
                val topPadding = (matrixLength - columnHeight) / 2
                val bottomY = (topPadding + columnHeight - 1).coerceIn(0, matrixLength - 1)
                for (step in 0 until fullPx.coerceAtMost(columnHeight)) {
                    val y = (bottomY - step).coerceIn(0, matrixLength - 1)
                    frameBuffer[y * matrixLength + x] = COLOR_ON
                }
                if (edgeBrightness > 0 && fullPx < columnHeight) {
                    val y = (bottomY - fullPx).coerceIn(0, matrixLength - 1)
                    frameBuffer[y * matrixLength + x] = edgeBrightness
                }
            }
        }

        fun drawWaveField() {
            val elapsedMs = if (lastRenderAt <= 0L) frameIntervalMs else frameIntervalMs
            wavePhase += (elapsedMs.toFloat() / 1000f) * (2.8f + (highEnergy * 4.2f))
            val maxPixelsByColumn = buildColumnMaxPixels(matrixLength, matrixProfile)
            for (x in 0 until matrixLength) {
                val columnHeight = maxPixelsByColumn[x].coerceAtLeast(1)
                val topPadding = (matrixLength - columnHeight) / 2
                val ratio = if (matrixLength <= 1) 0f else x / (matrixLength - 1f)
                val band = sampleBandForRatio(ratio)
                for (localY in 0 until columnHeight) {
                    val y = topPadding + localY
                    val normX = if (matrixLength <= 1) 0f else x / (matrixLength - 1f)
                    val normY = if (columnHeight <= 1) 0f else localY / (columnHeight - 1f)
                    val wave = ((sin(wavePhase + (normX * 6.5f) - (normY * 5.5f) + band * 2.5f) + 1f) * 0.5f)
                    val envelope = (renderLevel * (0.10f + band * 0.90f)).coerceIn(0f, 1f)
                    val brightness = (wave * envelope * MATRIX_WAVE_FIELD_BRIGHTNESS_BOOST).coerceIn(0f, 1f)
                    if (brightness <= 0.02f) continue
                    frameBuffer[y * matrixLength + x] = brightnessToMatrixColor(brightness)
                }
            }
        }

        fun drawSpectrogram() {
            ensureSpectrogramState()
            val rowCount = matrixLength.coerceAtLeast(1)
            val insertAt = if (reverseDirection) rowCount - 1 else 0
            val shiftIntervalMs = spectrogramShiftIntervalMs(rowCount)
            val shiftCount = if (lastSpectrogramShiftMs <= 0L) {
                lastSpectrogramShiftMs = now
                1
            } else {
                val elapsed = (now - lastSpectrogramShiftMs).coerceAtLeast(0L)
                val steps = (elapsed / shiftIntervalMs).toInt().coerceIn(0, rowCount)
                if (steps > 0) {
                    lastSpectrogramShiftMs += shiftIntervalMs * steps
                }
                steps
            }
            repeat(shiftCount) {
                shiftSpectrogramHistory(rowCount)
            }
            val insertOffset = insertAt * rowCount
            for (row in 0 until rowCount) {
                val bandRatio = if (rowCount <= 1) {
                    0.5f
                } else {
                    1f - (row / (rowCount - 1f))
                }
                spectrogramHistory[insertOffset + row] = if (renderingSilenceDrain) {
                    0f
                } else {
                    val band = sampleBandForRatio(bandRatio)
                    (
                        (0.03f + band * 0.97f) *
                            renderLevel *
                            MATRIX_SPECTROGRAM_BRIGHTNESS_BOOST
                        ).coerceIn(0f, 1f)
                }
            }

            for (x in 0 until matrixLength) {
                val columnOffset = x * rowCount
                for (y in 0 until matrixLength) {
                    val historyRow = y.coerceIn(0, rowCount - 1)
                    val brightness = spectrogramHistory[columnOffset + historyRow]
                    if (brightness <= 0.02f) continue
                    frameBuffer[y * matrixLength + x] = brightnessToMatrixColor(brightness)
                }
            }
            if (renderingSilenceDrain) {
                silenceDrainComplete = spectrogramHistory.all { it <= SILENCE_DRAIN_BRIGHTNESS_THRESHOLD }
            }
        }

        fun drawSpectrumAnalyzer() {
            if (renderLevel <= 0f) return
            val maxPixelsByColumn = buildColumnMaxPixels(matrixLength, matrixProfile)
            var previousY = -1f
            var previousBrightness = 0f

            fun plotAnalyzerPoint(x: Int, yFloat: Float, brightness: Float) {
                if (x !in 0 until matrixLength || brightness <= 0.01f) return
                val primaryY = yFloat.roundToInt().coerceIn(0, matrixLength - 1)
                val primary = brightnessToMatrixColor(brightness)
                val rowOffset = primaryY * matrixLength
                frameBuffer[rowOffset + x] = max(frameBuffer[rowOffset + x], primary)

                val glow = brightnessToMatrixColor((brightness * 0.45f).coerceIn(0f, 1f))
                if (glow > COLOR_OFF) {
                    if (primaryY > 0) {
                        val upperOffset = (primaryY - 1) * matrixLength
                        frameBuffer[upperOffset + x] = max(frameBuffer[upperOffset + x], glow)
                    }
                    if (primaryY < matrixLength - 1) {
                        val lowerOffset = (primaryY + 1) * matrixLength
                        frameBuffer[lowerOffset + x] = max(frameBuffer[lowerOffset + x], glow)
                    }
                }
            }

            for (x in 0 until matrixLength) {
                val ratio = if (matrixLength <= 1) {
                    0.5f
                } else {
                    x / (matrixLength - 1f)
                }
                val smoothedBand = (
                    sampleBandForRatio((ratio - 0.06f).coerceIn(0f, 1f)) * 0.18f +
                        sampleBandForRatio((ratio - 0.02f).coerceIn(0f, 1f)) * 0.28f +
                        sampleBandForRatio(ratio) * 0.34f +
                        sampleBandForRatio((ratio + 0.02f).coerceIn(0f, 1f)) * 0.14f +
                        sampleBandForRatio((ratio + 0.06f).coerceIn(0f, 1f)) * 0.06f
                    ).coerceIn(0f, 1f)
                val columnHeight = maxPixelsByColumn[x].coerceAtLeast(1)
                val topPadding = (matrixLength - columnHeight) / 2
                val curveLevel = (0.06f + (smoothedBand * renderLevel * 0.94f)).coerceIn(0f, 1f)
                val yFloat = (topPadding + (1f - curveLevel) * (columnHeight - 1)).coerceIn(
                    topPadding.toFloat(),
                    (topPadding + columnHeight - 1).toFloat()
                )
                val brightness = if (binaryMode) {
                    1f
                } else {
                    (renderLevel * (0.22f + smoothedBand * 0.78f) * MATRIX_SPECTRUM_ANALYZER_BRIGHTNESS_BOOST)
                        .coerceIn(0f, 1f)
                }

                if (previousY >= 0f) {
                    val steps = max(1, abs(yFloat - previousY).roundToInt())
                    for (step in 1..steps) {
                        val t = step / steps.toFloat()
                        val interpY = previousY + ((yFloat - previousY) * t)
                        val interpBrightness = (previousBrightness * (1f - t)) + (brightness * t)
                        plotAnalyzerPoint(x, interpY, interpBrightness)
                    }
                } else {
                    plotAnalyzerPoint(x, yFloat, brightness)
                }
                previousY = yFloat
                previousBrightness = brightness
            }
        }

        fun drawOscilloscope() {
            if (waveformSamples.isEmpty()) return
            val verticalPadding = when {
                matrixLength >= 21 -> 2
                matrixLength >= 9 -> 1
                else -> 0
            }
            val topY = verticalPadding.coerceAtMost((matrixLength - 1) / 2)
            val bottomY = (matrixLength - 1 - verticalPadding).coerceAtLeast(topY)
            val drawableHeight = (bottomY - topY + 1).coerceAtLeast(1)
            val centerY = topY + ((drawableHeight - 1) / 2f)
            val amplitudeRange = ((drawableHeight - 1) * 0.40f).coerceAtLeast(0.5f)

            fun sampleWaveform(ratio: Float): Float {
                if (waveformSamples.size == 1) return waveformSamples[0].coerceIn(-1f, 1f)
                val scaled = ratio.coerceIn(0f, 1f) * (waveformSamples.size - 1)
                val lo = scaled.toInt().coerceIn(0, waveformSamples.lastIndex)
                val hi = (lo + 1).coerceIn(0, waveformSamples.lastIndex)
                val t = scaled - lo
                return ((waveformSamples[lo] * (1f - t)) + (waveformSamples[hi] * t)).coerceIn(-1f, 1f)
            }

            fun plotWavePoint(xFloat: Float, yFloat: Float, visible: Boolean) {
                if (!visible) return
                if (binaryMode) {
                    val x = xFloat.roundToInt().coerceIn(0, matrixLength - 1)
                    val y = yFloat.roundToInt().coerceIn(0, matrixLength - 1)
                    frameBuffer[y * matrixLength + x] = COLOR_ON
                    return
                }
                val clampedX = xFloat.coerceIn(0f, (matrixLength - 1).toFloat())
                val leftX = clampedX.toInt().coerceIn(0, matrixLength - 1)
                val rightX = (leftX + 1).coerceIn(0, matrixLength - 1)
                val xFraction = (clampedX - leftX).coerceIn(0f, 1f)

                fun plotAt(x: Int, xWeight: Float) {
                    if (x !in 0 until matrixLength || xWeight <= 0f) return
                    val clampedY = yFloat.coerceIn(topY.toFloat(), bottomY.toFloat())
                    val lowerY = clampedY.toInt().coerceIn(0, matrixLength - 1)
                    val upperY = (lowerY + 1).coerceIn(0, matrixLength - 1)
                    val yFraction = (clampedY - lowerY).coerceIn(0f, 1f)
                    val lowerBrightness = brightnessToMatrixColor(((1f - yFraction) * xWeight).coerceIn(0f, 1f))
                    frameBuffer[lowerY * matrixLength + x] = max(frameBuffer[lowerY * matrixLength + x], lowerBrightness)
                    if (upperY != lowerY && yFraction > 0f) {
                        val upperBrightness = brightnessToMatrixColor((yFraction * xWeight).coerceIn(0f, 1f))
                        frameBuffer[upperY * matrixLength + x] = max(frameBuffer[upperY * matrixLength + x], upperBrightness)
                    }
                }

                plotAt(leftX, 1f - xFraction)
                if (rightX != leftX && xFraction > 0f) {
                    plotAt(rightX, xFraction)
                }
            }

            var previousY = -1f
            var previousX = -1f
            var previousVisible = false
            for (x in 0 until matrixLength) {
                val sourceX = if (reverseDirection) matrixLength - 1 - x else x
                val ratio = if (matrixLength <= 1) 0.5f else sourceX / (matrixLength - 1f)
                val sample = sampleWaveform(ratio)
                val amplitudeScale = (0.72f + renderLevel * 0.24f).coerceIn(0.65f, 0.96f)
                val yFloat = (centerY - (sample * amplitudeRange * amplitudeScale)).coerceIn(
                    topY.toFloat(),
                    bottomY.toFloat()
                )
                val sampleStrength = abs(sample)
                val visible = sampleStrength > 0.015f || renderLevel > 0.02f

                if (previousY >= 0f) {
                    val steps = max(1, max(abs(yFloat - previousY), abs(x - previousX)).roundToInt())
                    for (step in 1..steps) {
                        val t = step / steps.toFloat()
                        val interpX = previousX + ((x - previousX) * t)
                        val interpY = previousY + ((yFloat - previousY) * t)
                        plotWavePoint(interpX, interpY, visible || previousVisible)
                    }
                } else {
                    plotWavePoint(x.toFloat(), yFloat, visible)
                }
                previousY = yFloat
                previousX = x.toFloat()
                previousVisible = visible
            }
        }

        fun drawRadialSpectrum() {
            val center = (matrixLength - 1f) / 2f
            val innerRadius = (matrixLength * 0.22f).coerceAtLeast(2f)
            val outerRadius = (matrixLength * 0.69f).coerceAtMost(center * 1.42f)
            val availableLength = if (reverseDirection) outerRadius else (outerRadius - innerRadius).coerceAtLeast(1f)
            for (y in 0 until matrixLength) {
                for (x in 0 until matrixLength) {
                    val dx = x - center
                    val dy = y - center
                    val radius = kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                    if ((!reverseDirection && radius < innerRadius) || radius > outerRadius) continue
                    val angleRatio = ((atan2(dy, dx) + Math.PI).toFloat() / (Math.PI.toFloat() * 2f))
                        .coerceIn(0f, 1f)
                    val rotatedRatio = (angleRatio + 0.75f) % 1f
                    val symmetricRatio = (abs(rotatedRatio - 0.5f) * 2f).coerceIn(0f, 1f)
                    val band = sampleBandForRatio(symmetricRatio)
                    val virtualLength = availableLength * (band * renderLevel).coerceIn(0f, 1f)
                    val radialPosition = if (reverseDirection) outerRadius - radius else radius - innerRadius
                    val distanceFromTip = virtualLength - radialPosition
                    val brightness = when {
                        radialPosition < virtualLength.toInt() -> COLOR_ON
                        binaryMode -> COLOR_OFF
                        distanceFromTip > 0f ->
                            (distanceFromTip * COLOR_ON).roundToInt().coerceIn(COLOR_OFF, COLOR_ON)
                        else -> COLOR_OFF
                    }
                    if (brightness > COLOR_OFF) {
                        frameBuffer[y * matrixLength + x] = max(frameBuffer[y * matrixLength + x], brightness)
                    }
                }
            }
        }

        fun drawOpenReel() {
            if (openReelStartMs <= 0L) {
                openReelStartMs = now
            }
            val fallbackProgress = (((now - openReelStartMs).coerceAtLeast(0L) % 180_000L) / 180_000f)
                .coerceIn(0f, 1f)
            val targetProgress = openReelPlayback?.progress ?: fallbackProgress
            val playbackPaused = openReelPlayback?.motionPaused == true
            val centerX = (matrixLength - 1f) / 2f
            val centerY = (matrixLength - 1f) / 2f
            val reelRadius = (matrixLength * 0.36f).coerceAtMost(centerX + 0.8f)
                .coerceAtLeast(3f)
            val hubRadius = (matrixLength * 0.07f).coerceAtLeast(0.75f)
            val previousMotion = lastOpenReelMotionFrame
            val swap = openReelTrackSwapController.update(
                nowMs = now,
                matrixLength = matrixLength,
                matrixCenterX = centerX,
                matrixCenterY = centerY,
                trackKey = openReelPlayback?.trackKey,
                directionHint = openReelPlayback?.trackChangeDirection,
                currentProgress = previousMotion?.progress ?: targetProgress,
                currentPhase = previousMotion?.phase ?: 0f,
                latestTrackProgress = targetProgress
            )
            val motion = if (swap.active) {
                null
            } else {
                if (swap.completed) {
                    openReelMotionController.reset()
                }
                openReelMotionController.update(
                    nowMs = now,
                    frameIntervalMs = frameIntervalMs,
                    targetProgress = targetProgress,
                    durationMs = openReelPlayback?.durationMs ?: 180_000L,
                    playbackPaused = playbackPaused
                ).also { lastOpenReelMotionFrame = it }
            }

            fun putPixel(x: Int, y: Int, brightness: Float) {
                if (x !in 0 until matrixLength || y !in 0 until matrixLength) return
                val value = if (binaryMode) {
                    if (brightness > 0f) COLOR_ON else COLOR_OFF
                } else {
                    brightnessToMatrixColor(brightness.coerceIn(0f, 1f))
                }
                val index = y * matrixLength + x
                frameBuffer[index] = max(frameBuffer[index], value)
            }

            fun plotPoint(x: Float, y: Float, brightness: Float) {
                val xi = x.roundToInt()
                val yi = y.roundToInt()
                putPixel(xi, yi, brightness)
            }

            fun drawDottedCircle(
                reelCenterX: Float,
                reelCenterY: Float,
                radius: Float,
                brightness: Float
            ) {
                val steps = max(40, (radius * 12f).roundToInt())
                for (step in 0 until steps) {
                    val angle = step / steps.toFloat() * Math.PI.toFloat() * 2f
                    plotPoint(
                        reelCenterX + cos(angle) * radius,
                        reelCenterY + sin(angle) * radius,
                        brightness
                    )
                }
            }

            fun drawLine(
                x0: Float,
                y0: Float,
                x1: Float,
                y1: Float,
                brightness: Float,
                endBrightness: Float = brightness
            ) {
                val steps = max(1, max(abs(x1 - x0), abs(y1 - y0)).roundToInt() * 2)
                for (step in 0..steps) {
                    val t = step / steps.toFloat()
                    val lineBrightness = brightness + (endBrightness - brightness) * t
                    plotPoint(x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, lineBrightness)
                }
            }

            fun drawReel(reelCenterX: Float, reelCenterY: Float, phase: Float) {
                drawDottedCircle(reelCenterX, reelCenterY, reelRadius, 1f)
                for (y in 0 until matrixLength) {
                    for (x in 0 until matrixLength) {
                        val dx = x - reelCenterX
                        val dy = y - reelCenterY
                        val distance = kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                        if (distance <= hubRadius) {
                            putPixel(x, y, 1f)
                        }
                    }
                }

                for (slot in 0 until 2) {
                    val angle = phase + slot * Math.PI.toFloat()
                    val slotInner = hubRadius + 0.9f
                    val slotOuter = (reelRadius * 0.70f).coerceAtLeast(slotInner + 1.2f)
                    drawLine(
                        reelCenterX + cos(angle) * slotInner,
                        reelCenterY + sin(angle) * slotInner,
                        reelCenterX + cos(angle) * slotOuter,
                        reelCenterY + sin(angle) * slotOuter,
                        1f
                    )
                }
            }

            fun drawTapeExit(reelCenterX: Float, reelCenterY: Float, tapeProgress: Float) {
                val clampedProgress = tapeProgress.coerceIn(0f, 1f)
                val tapeExitAngle = 0.92f - clampedProgress * 0.82f
                val tapeStartX = reelCenterX + cos(tapeExitAngle) * reelRadius
                val tapeStartY = reelCenterY + sin(tapeExitAngle) * reelRadius
                val tapeEndX = (matrixLength - 1f).coerceAtLeast(tapeStartX)
                val tapeEndY = reelCenterY + reelRadius * (0.46f - clampedProgress * 0.38f)
                drawLine(tapeStartX, tapeStartY, tapeEndX, tapeEndY, 0.78f, 0.66f)
            }

            if (swap.active) {
                drawReel(swap.outgoingCenter.x, swap.outgoingCenter.y, swap.outgoingPhase)
                drawReel(swap.incomingCenter.x, swap.incomingCenter.y, swap.incomingPhase)
            } else {
                val currentMotion = checkNotNull(motion)
                drawReel(centerX, centerY, currentMotion.phase)
                if (swap.drawTapeExit) {
                    drawTapeExit(centerX, centerY, currentMotion.progress)
                }
            }
        }

        fun drawPulseGrid() {
            val maxPixelsByColumn = buildColumnMaxPixels(matrixLength, matrixProfile)
            val centerX = (matrixLength - 1f) / 2f
            val centerY = (matrixLength - 1f) / 2f
            val maxRadius = max(centerX, centerY).coerceAtLeast(1f)
            for (x in 0 until matrixLength) {
                val columnHeight = maxPixelsByColumn[x].coerceAtLeast(1)
                val topPadding = (matrixLength - columnHeight) / 2
                for (localY in 0 until columnHeight) {
                    val y = topPadding + localY
                    val dx = x - centerX
                    val dy = y - centerY
                    val radialRatio = kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                        .div(maxRadius)
                        .coerceIn(0f, 1f)
                    val verticalRatio = if (columnHeight <= 1) 0.5f else (localY / (columnHeight - 1f)).coerceIn(0f, 1f)
                    val hash = ((x * 73856093) xor (y * 19349663) xor (matrixLength * 83492791) xor pulseGridSeed) and 0x7fffffff
                    val randomUnit = (hash % 10_000) / 9_999f
                    val randomOffset = (randomUnit - 0.5f) * 0.34f
                    val structuredRatio = ((radialRatio * 0.72f) + (verticalRatio * 0.18f) + 0.05f + randomOffset)
                        .coerceIn(0f, 1f)
                    val bandRatio = if (reverseDirection) 1f - structuredRatio else structuredRatio
                    val pixelBand = sampleBandForRatio(bandRatio)
                    val brightness = (
                        (0.05f + pixelBand * 0.95f) *
                            renderLevel *
                            MATRIX_PULSE_GRID_BRIGHTNESS_BOOST
                        ).coerceIn(0f, 1f)
                    if (brightness > 0.015f) {
                        frameBuffer[y * matrixLength + x] = brightnessToMatrixColor(brightness)
                    }
                }
            }
        }

        fun drawRipple() {
            val elapsedMs = if (lastRenderAt <= 0L) frameIntervalMs else frameIntervalMs
            ripplePhase += (elapsedMs.toFloat() / 1000f) * (2.1f + renderLevel * 3.4f)
            val maxPixelsByColumn = buildColumnMaxPixels(matrixLength, matrixProfile)
            val centerX = (matrixLength - 1f) / 2f
            val centerY = (matrixLength - 1f) / 2f
            val maxRadius = max(centerX, centerY).coerceAtLeast(1f)
            val activeRadius = if (renderingSilenceDrain) {
                (0.12f + rippleDrainProgress * 1.22f).coerceIn(0f, 1.34f)
            } else {
                (0.12f + renderLevel * 0.88f).coerceIn(0f, 1f)
            }
            val drainFade = if (renderingSilenceDrain) {
                (1f - rippleDrainProgress).coerceIn(0f, 1f)
            } else {
                1f
            }
            for (x in 0 until matrixLength) {
                val columnHeight = maxPixelsByColumn[x].coerceAtLeast(1)
                val topPadding = (matrixLength - columnHeight) / 2
                for (localY in 0 until columnHeight) {
                    val y = topPadding + localY
                    val dx = x - centerX
                    val dy = y - centerY
                    val distance = kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                    val radius = (distance / maxRadius).coerceIn(0f, 1f)
                    val ripple = ((sin((radius * 11f) - (ripplePhase * 4.2f)) + 1f) * 0.5f)
                    val radiusWindow = (1f - (abs(radius - activeRadius) * 2.4f)).coerceIn(0f, 1f)
                    val envelope = ((0.32f + renderLevel * 0.68f) * (0.48f + radiusWindow * 0.52f) * drainFade).coerceIn(0f, 1f)
                    val brightness = (ripple * envelope * MATRIX_RIPPLE_BRIGHTNESS_BOOST).coerceIn(0f, 1f)
                    if (brightness <= 0.03f) continue
                    frameBuffer[y * matrixLength + x] = brightnessToMatrixColor(brightness)
                }
            }
            if (renderingSilenceDrain) {
                silenceDrainComplete = rippleDrainProgress >= 1f
            }
        }

        fun drawRain() {
            ensureRainState()
            val elapsedMs = if (lastRainUpdateMs <= 0L) frameIntervalMs else (now - lastRainUpdateMs).coerceAtLeast(1L)
            lastRainUpdateMs = now
            val maxPixelsByColumn = buildColumnMaxPixels(matrixLength, matrixProfile)
            for (x in 0 until matrixLength) {
                val ratio = if (matrixLength <= 1) 0f else x / (matrixLength - 1f)
                val band = sampleBandForRatio(ratio)
                val intensity = ((0.26f + renderLevel * 0.74f) * (0.36f + band * 0.64f) * MATRIX_RAIN_BRIGHTNESS_BOOST)
                    .coerceIn(0f, 1f)
                val columnHeight = maxPixelsByColumn[x].coerceAtLeast(1)
                if (rainHeadByColumn[x] < 0f) {
                    val spawnWindow = ((intensity * 10f).roundToInt()).coerceIn(0, 9)
                    val bucket = ((now / frameIntervalMs) + (x * 7L)) % 10L
                    if (!renderingSilenceDrain && intensity > 0.16f && bucket <= spawnWindow.toLong()) {
                        rainHeadByColumn[x] = 0f
                        rainBrightnessByColumn[x] = (0.62f + intensity * 0.38f).coerceIn(0f, 1f)
                        rainSpeedByColumn[x] = (0.45f + intensity * 1.35f).coerceIn(0.35f, 2.1f)
                    }
                } else {
                    rainHeadByColumn[x] += rainSpeedByColumn[x] * (elapsedMs / 33f)
                    rainBrightnessByColumn[x] = (rainBrightnessByColumn[x] - (elapsedMs / 1000f) * 0.08f).coerceAtLeast(0.32f)
                    if (rainHeadByColumn[x] > columnHeight + RAIN_TAIL_LENGTH) {
                        rainHeadByColumn[x] = -1f
                        rainBrightnessByColumn[x] = 0f
                        rainSpeedByColumn[x] = 0f
                    }
                }
                if (rainHeadByColumn[x] < 0f) continue
                val topPadding = (matrixLength - columnHeight) / 2
                val bottomY = (topPadding + columnHeight - 1).coerceIn(0, matrixLength - 1)
                val headRow = rainHeadByColumn[x].roundToInt()
                for (tail in 0..RAIN_TAIL_LENGTH) {
                    val progress = 1f - (tail / (RAIN_TAIL_LENGTH + 1f))
                    val localBrightness = (rainBrightnessByColumn[x] * progress).coerceIn(0f, 1f)
                    val localRow = headRow - tail
                    if (localRow < 0 || localRow >= columnHeight) continue
                    val y = if (reverseDirection) {
                        (bottomY - localRow).coerceIn(0, matrixLength - 1)
                    } else {
                        (topPadding + localRow).coerceIn(0, matrixLength - 1)
                    }
                    frameBuffer[y * matrixLength + x] = max(
                        frameBuffer[y * matrixLength + x],
                        brightnessToMatrixColor(localBrightness)
                    )
                }
            }
            if (renderingSilenceDrain) {
                silenceDrainComplete = rainHeadByColumn.all { it < 0f }
            }
        }

        when (renderMode) {
            GlyphPatternRenderMode.MATRIX_FIELD -> {
                // 行ごとに full / partial / off を持たせ、Linear のように先端だけ半点灯させる
                if (supportsDiffRendering) {
                    ensureRowBrightnessCache()
                    for (row in 0 until matrixLength) {
                        val brightness = rowBrightnessForMeter(row)
                        val y = if (reverseDirection) row else (matrixLength - 1 - row)
                        if (diffModeContinuing && lastRowBrightnessByRow[y] == brightness) continue
                        val rowOffset = y * matrixLength
                        for (x in 0 until matrixLength) {
                            frameBuffer[rowOffset + x] = brightness
                        }
                        lastRowBrightnessByRow[y] = brightness
                    }
                } else {
                    MatrixFieldPatternRenderer.render(
                        frame = frameBuffer,
                        matrixLength = matrixLength,
                        fullRows = fullRows,
                        edgeRowBrightness = edgeRowBrightness,
                        reverseDirection = reverseDirection,
                        colorOn = COLOR_ON
                    )
                }
            }
            GlyphPatternRenderMode.MATRIX_CIRCLE -> {
                fun ringBrightnessForMeter(index: Int): Int {
                    return when {
                        index < fullRings -> COLOR_ON
                        index == fullRings && fullRings < circleRingCount -> edgeRingBrightness
                        else -> COLOR_OFF
                    }
                }

                if (supportsDiffRendering) {
                    ensureCircleRingBrightnessCache(circleRingCount)
                    val ringPixelsByRing = buildCircleRingPixelBuckets(matrixLength, reverseDirection)
                    for (ringIndex in 0 until circleRingCount) {
                        val brightness = ringBrightnessForMeter(ringIndex)
                        if (diffModeContinuing && lastCircleBrightnessByRing[ringIndex] == brightness) continue
                        for (pixelIndex in ringPixelsByRing[ringIndex]) {
                            frameBuffer[pixelIndex] = brightness
                        }
                        lastCircleBrightnessByRing[ringIndex] = brightness
                    }
                } else {
                    val ringIndexByPixel = if (experimentalPerformanceOptimizationsEnabled) {
                        buildCircleRingIndexMap(matrixLength, reverseDirection)
                    } else {
                        null
                    }
                    val center = (matrixLength - 1) / 2f
                    val maxRadius = (matrixLength - 1) / 2f
                    for (index in frameBuffer.indices) {
                        val ringIndex = ringIndexByPixel?.get(index) ?: run {
                            val y = index / matrixLength
                            val x = index % matrixLength
                            val dx = x - center
                            val dy = y - center
                            val distance = kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                            if (distance > maxRadius) {
                                -1
                            } else if (reverseDirection) {
                                ((maxRadius - distance).coerceAtLeast(0f)).toInt().coerceIn(0, circleRingCount - 1)
                            } else {
                                distance.toInt().coerceIn(0, circleRingCount - 1)
                            }
                        }
                        if (ringIndex < 0) continue
                        val brightness = ringBrightnessForMeter(ringIndex)
                        if (brightness > 0) {
                            frameBuffer[index] = brightness
                        }
                    }
                }
            }
            GlyphPatternRenderMode.MATRIX_RIPPLE -> drawRipple()
            GlyphPatternRenderMode.MATRIX_SPECTRUM -> drawSpectrum(centerLowToHigh = false)
            GlyphPatternRenderMode.MATRIX_SPECTRUM_CENTER -> drawSpectrum(centerLowToHigh = true)
            GlyphPatternRenderMode.MATRIX_SPECTRUM_BOTTOM -> drawSpectrum(centerLowToHigh = false, anchorBottom = true)
            GlyphPatternRenderMode.MATRIX_SPECTROGRAM -> drawSpectrogram()
            GlyphPatternRenderMode.MATRIX_SPECTRUM_ANALYZER -> drawSpectrumAnalyzer()
            GlyphPatternRenderMode.MATRIX_OSCILLOSCOPE -> drawOscilloscope()
            GlyphPatternRenderMode.MATRIX_RADIAL_SPECTRUM -> drawRadialSpectrum()
            GlyphPatternRenderMode.MATRIX_OPEN_REEL -> drawOpenReel()
            GlyphPatternRenderMode.MATRIX_RAIN -> drawRain()
            GlyphPatternRenderMode.MATRIX_WAVE_FIELD -> drawWaveField()
            GlyphPatternRenderMode.MATRIX_SKYLINE -> drawSkyline()
            GlyphPatternRenderMode.MATRIX_PULSE_GRID -> drawPulseGrid()
            GlyphPatternRenderMode.ALL_BRIGHTNESS -> {
                MatrixAllBrightnessPatternRenderer.render(frameBuffer, allBrightnessFrameBrightness)
                lastMatrixBrightness = allBrightnessFrameBrightness
                if (allBrightnessFrameBrightness == COLOR_OFF) {
                    lastPreviewLevel = 0f
                }
            }
            else -> drawBar(matrixLength / 2)
        }
        lastRenderedMode = renderMode

        return MatrixRenderResult.GeneratedFrame(
            deviceFrame = frameForPhysicalDevice(),
            silenceDrainComplete = silenceDrainComplete
        )
        }
    }

    private fun deliverLastMatrixFrame() {
        if (lastSentFrameBuffer.isEmpty()) return
        // Reuse remains cheap, but it must not suppress SDK output indefinitely.
        submitMatrixFrame(lastSentFrameBuffer)
    }

    private fun submitMatrixFrame(deviceFrame: IntArray) = submitMatrixFrame(deviceFrame, forcePreview = false)

    private fun submitMatrixFrame(deviceFrame: IntArray, forcePreview: Boolean) {
        if (previewDeviceProfile != null) {
            if (lastSentFrameBuffer.size != deviceFrame.size) {
                lastSentFrameBuffer = deviceFrame.copyOf()
            } else {
                deviceFrame.copyInto(lastSentFrameBuffer)
            }
            previewFrameListener?.invoke(
                GlyphPreviewFrame.Matrix(
                    deviceProfile = matrixProfile,
                    physicalDeviceProfile = physicalMatrixProfile,
                    glyphMode = glyphMode,
                    timestampMs = SystemClock.elapsedRealtime(),
                    matrixSize = physicalMatrixLength,
                    pixels = deviceFrame.copyOf()
                )
            )
            return
        }
        if (!isSessionOpen || matrixReleasedForSilence || sessionStopped || !glyphOutputAllowed) return
        val now = SystemClock.elapsedRealtime()
        val identical = lastSentFrameBuffer.size == deviceFrame.size &&
            lastSentFrameBuffer.contentEquals(deviceFrame)
        if (
            identical && now - lastSdkFrameAtMs < FRAME_REFRESH_MS
        ) {
            mirrorMatrixPreviewFrame(deviceFrame, force = forcePreview)
            return
        }

        try {
            if (sdkOutputFrameBuffer.size != deviceFrame.size) {
                sdkOutputFrameBuffer = IntArray(deviceFrame.size)
            }
            if (sdkPhysicalColumnHeights.size != physicalMatrixLength || sdkPhysicalProfile != physicalMatrixProfile) {
                sdkPhysicalColumnHeights = GlyphMatrixPreviewGeometry.columnHeights(physicalMatrixProfile, physicalMatrixLength)
                sdkPhysicalProfile = physicalMatrixProfile
            }
            // Convert after gamma, auto scaling, composition and device mapping, exactly once.
            MatrixFrameBrightness.copyToSdk(deviceFrame, sdkOutputFrameBuffer,
                physicalMatrixLength, sdkPhysicalColumnHeights)
            glyphMatrixManager.setAppMatrixFrame(sdkOutputFrameBuffer)
            lastSdkFrameAtMs = now
            if (recoveryTestFrameLogPending || now - lastFrameDiagnosticAtMs >= FRAME_DIAGNOSTIC_MS) {
                logRecoveryTest("frame-returned", "setAppMatrixFrame", "max8=${deviceFrame.maxOrNull()} max12=${sdkOutputFrameBuffer.maxOrNull()} refresh=$identical LED=unverified")
                recoveryTestFrameLogPending = false
            }
            if (now - lastFrameDiagnosticAtMs >= FRAME_DIAGNOSTIC_MS) {
                lastFrameDiagnosticAtMs = now
                // A returned SDK call is not an acknowledgement from the hardware.
                AppLogger.i(TAG, "Matrix frame call returned: refresh=$identical max8=${deviceFrame.maxOrNull()} max12=${sdkOutputFrameBuffer.maxOrNull()} open=$isSessionOpen connected=$sdkConnected title=${trackTitleAnimation.active} failures=$failureCount")
            }
            if (lastSentFrameBuffer.size != deviceFrame.size) {
                lastSentFrameBuffer = deviceFrame.copyOf()
            } else {
                deviceFrame.copyInto(lastSentFrameBuffer)
            }
            mirrorMatrixPreviewFrame(deviceFrame, force = forcePreview)
            failureCount = 0
            if (sessionRecovery.frameSucceeded(now)) AppLogger.i(TAG, "Matrix recovery stable for 10s; retry budget reset")
        } catch (error: GlyphException) {
            handleMatrixFrameFailure(error)
        } catch (error: Throwable) {
            handleMatrixFrameFailure(error)
        }
    }

    private fun handleMatrixFrameFailure(error: Throwable) {
        invalidateLastSentFrame()
        sessionRecovery.frameFailed()
        failureCount++
        AppLogger.w(TAG, "setAppMatrixFrame failed: consecutive=$failureCount open=$isSessionOpen connected=$sdkConnected", error)
        logRecoveryTest("frame-failed", "setAppMatrixFrame", "consecutive=$failureCount error=${error.javaClass.simpleName} LED=unverified")
        if (failureCount < 3) return
        // Keep the binding and recovery intent. Public releaseSession is an intentional stop.
        closeMatrixSession("three consecutive frame failures")
        sessionRecovery.request(SystemClock.elapsedRealtime())
        AppLogger.w(TAG, "Matrix recovery pending: attempts=${sessionRecovery.attempts} next=${sessionRecovery.nextAttemptAtMs} exhausted=${sessionRecovery.exhausted}")
        onStatusChanged(context.getString(R.string.status_glyph_matrix_update_failed))
    }

    private fun tryRegisterMatrixSession(nowMs: Long, reason: String): Boolean {
        if (!bindRequested || !isBound || !sdkConnected || !glyphOutputAllowed || sessionStopped) return false
        if (!sessionRecovery.takeAttempt(nowMs)) return false
        // A failed close on this transport must finish before registering another session.
        // These attempts share the existing bounded registration backoff, never per-frame retry.
        if (pendingCloseConnection == sdkConnectionGeneration && !tryCloseMatrixSession("before register: $reason")) return false
        AppLogger.i(TAG, "Matrix register: reason=$reason attempt=${sessionRecovery.attempts}/${MatrixSessionRecovery.MAX_ATTEMPTS}")
        val registered = try {
            glyphMatrixManager.register(currentDeviceCode())
        } catch (error: Throwable) {
            AppLogger.w(TAG, "Matrix register threw: reason=$reason", error)
            false
        }
        recoveryTestFrameLogPending = true
        if (!registered) {
            logRecoveryTest("register-result", "register", "result=false reason=$reason attempt=${sessionRecovery.attempts} LED=unverified")
            AppLogger.w(TAG, "Matrix register failed: next=${sessionRecovery.nextAttemptAtMs} exhausted=${sessionRecovery.exhausted}")
            onStatusChanged(context.getString(R.string.status_glyph_matrix_resume_failed))
            return false
        }
        sessionRecovery.registered()
        isSessionOpen = true
        matrixReleasedForSilence = false
        matrixTurnedOffForSilence = false
        failureCount = 0
        logRecoveryTest("register-result", "register", "result=true reason=$reason attempt=${sessionRecovery.attempts} LED=unverified")
        invalidateLastSentFrame()
        try {
            glyphMatrixManager.setGlyphMatrixTimeout(true)
            logRecoveryTest("timeout-setting-returned", "setGlyphMatrixTimeout", "value=true LED=unverified")
        } catch (error: Throwable) {
            AppLogger.w(TAG, "setGlyphMatrixTimeout(true) failed: reason=$reason", error)
            logRecoveryTest("timeout-setting-failed", "setGlyphMatrixTimeout", error.javaClass.simpleName)
        }
        AppLogger.i(TAG, "Matrix registered: reason=$reason length=$physicalMatrixLength profile=$matrixProfile")
        scheduleNormalPlaybackCheck(nowMs)
        onStatusChanged(context.getString(R.string.status_glyph_matrix_session_ready, Build.MODEL))
        return true
    }

    private fun invalidateLastSentFrame() {
        if (lastSentFrameBuffer.isNotEmpty()) {
            lastSentFrameBuffer = IntArray(0)
        }
        lastRenderSignature = Long.MIN_VALUE
        lastRenderedMode = null
    }

    override fun turnOff() {
        when (val mode = effectiveRecoveryTestMode()) {
            MatrixRecoveryTestMode.KEEP_SESSION, MatrixRecoveryTestMode.TURN_OFF_ONLY -> {
                // Capture restart and back-down suppression also use this non-final entry point.
                // Keep the chosen experiment intact; final lifecycle release bypasses it below.
                resetPatternVisualState()
                silenceStartedAt = 0L
                logRecoveryTest("display-off-request", detail = "non-final controller turnOff")
                holdRecoveryTestSession(mode)
                return
            }
            MatrixRecoveryTestMode.CLOSE_ONLY -> {
                resetPatternVisualState()
                silenceStartedAt = 0L
                logRecoveryTest("display-off-request", detail = "non-final controller turnOff")
                if (isSessionOpen && sdkConnected) blackoutMatrixForSilence()
                return
            }
            MatrixRecoveryTestMode.STANDARD -> turnOffStandard()
        }
    }

    private fun turnOffStandard() {
        resetTrackTitle()
        invalidateLastSentFrame()
        lastPreviewLevel = 0f
        silenceStartedAt = 0L
        lastRenderSignature = Long.MIN_VALUE
        lastRenderedMode = null
        resetPatternVisualState()
        if (previewDeviceProfile != null) {
            previewFrameListener?.invoke(
                GlyphPreviewFrame.Matrix(
                    deviceProfile = matrixProfile,
                    physicalDeviceProfile = physicalMatrixProfile,
                    glyphMode = glyphMode,
                    timestampMs = SystemClock.elapsedRealtime(),
                    matrixSize = physicalMatrixLength,
                    pixels = IntArray(physicalMatrixLength * physicalMatrixLength)
                )
            )
            return
        }
        if (avoidsSdkTurnOff()) {
            sendBlackFrameBeforeRelease()
            return
        }
        try {
            glyphMatrixManager.turnOff()
            logRecoveryTest("turn-off-returned", "turnOff", "asynchronous clear requested; LED=unverified")
            mirrorOffMatrixPreviewFrame()
        } catch (error: Throwable) {
            AppLogger.w(TAG, "turnOff ignored", error)
        }
    }

    override fun releaseSession() {
        stopRecoveryTestSettingsObserver()
        cancelNormalPlaybackCheck()
        lastNormalAudioFrameAtMs = null
        lastNormalAudioActivity = 0f
        normalPlaybackPolicy.reset()
        lastNormalPlaybackDecision = null
        sessionStopped = true
        sessionRecovery.cancel()
        closeMatrixSession("intentional release")
    }

    private fun closeMatrixSession(reason: String) {
        cancelNormalPlaybackCheck()
        AppLogger.i(TAG, "Matrix session release: reason=$reason open=$isSessionOpen failures=$failureCount")
        turnOffStandard() // 4a Pro B/D use a best-effort black frame even during explicit stop.
        tryCloseMatrixSession(reason, allowUnregisteredClose = !avoidsSdkTurnOff())
        isSessionOpen = false
        recoveryTestSessionHeld = false
        matrixTurnedOffForSilence = false
        matrixReleasedForSilence = false
        logRecoveryTest("full-session-ended", detail = "reason=$reason closePending=${pendingCloseConnection != null} LED=unverified")
    }

    /** One synchronous attempt, with no frame failure handler or automatic retry loop. */
    private fun tryCloseMatrixSession(reason: String, allowUnregisteredClose: Boolean = false): Boolean {
        if (!sdkConnected) {
            AppLogger.i(TAG, "Matrix close skipped: disconnected reason=$reason")
            return false
        }
        if (pendingCloseConnection != null && pendingCloseConnection != sdkConnectionGeneration) {
            pendingCloseConnection = null
        }
        if (!isSessionOpen && pendingCloseConnection == null && !allowUnregisteredClose) return true
        pendingCloseConnection = sdkConnectionGeneration
        return try {
            glyphMatrixManager.closeAppMatrix()
            pendingCloseConnection = null
            AppLogger.i(TAG, "Matrix close call returned: connection=$sdkConnectionGeneration reason=$reason LED=unverified")
            true
        } catch (error: Throwable) {
            AppLogger.w(TAG, "Matrix close failed; pending on connection=$sdkConnectionGeneration reason=$reason", error)
            false
        }
    }

    override fun suspendSession() {
        val decision = lastNormalPlaybackDecision
        if (GlyphPatternRegistry.recipeFor(glyphMode)?.renderMode != GlyphPatternRenderMode.MATRIX_OPEN_REEL &&
            decision != null && !decision.allowOutput && decision.retainSession
        ) {
            suppressNormalMatrixOutput(decision)
            return
        }
        AppLogger.i(TAG, "Matrix session suspended by playback policy")
        if (!sessionStopped && !matrixReleasedForSilence) releaseMatrixForSilence()
    }

    private fun suppressNormalMatrixOutput(decision: MatrixPlaybackSessionPolicy.Decision) {
        if (decision.cancelTitle) resetTrackTitle()
        if (!decision.retainSession) {
            if (previewDeviceProfile != null) turnOff()
            else if (!matrixReleasedForSilence && !sessionStopped) releaseMatrixForSilence()
            return
        }
        sendBlackMatrixFrame()
    }

    private fun sendBlackMatrixFrame() {
        lastPreviewLevel = 0f
        if (matrixLength <= 0) return
        if (frameBuffer.size != matrixLength * matrixLength) {
            frameBuffer = IntArray(matrixLength * matrixLength)
        } else {
            frameBuffer.fill(COLOR_OFF)
        }
        lastRenderSignature = Long.MIN_VALUE
        lastRenderedMode = null
        lastFrameHadTrackTitle = false
        // Use the normal frame path and its deduplication; neither turnOff nor close/register.
        // If disconnected/already closed, submitMatrixFrame's guards keep it closed.
        // Bypass the preview throttle once per black episode so a display-off right after a lit
        // frame cannot leave that frame in the live mirror; repeated black refreshes stay throttled.
        submitMatrixFrame(frameForPhysicalDevice(), forcePreview = !previewMirroredBlack)
    }

    private fun releaseMatrixForSilence() {
        val testMode = effectiveRecoveryTestMode()
        if (testMode == MatrixRecoveryTestMode.KEEP_SESSION || testMode == MatrixRecoveryTestMode.TURN_OFF_ONLY) {
            holdRecoveryTestSession(testMode)
            return
        }
        cancelNormalPlaybackCheck()
        logRecoveryTest("release-request", detail = if (testMode == MatrixRecoveryTestMode.CLOSE_ONLY) "close only; residual pixels possible" else "standard release")
        AppLogger.i(TAG, "Matrix silence/policy release: elapsed=${SystemClock.elapsedRealtime() - silenceStartedAt}ms open=$isSessionOpen")
        // A genuine silence/playback-policy suspension ends this output episode. Rapid, healthy
        // track skips must not consume the retry budget for a continuous SDK failure episode.
        sessionRecovery.cancel()
        resetTrackTitle()
        invalidateLastSentFrame()
        if (testMode == MatrixRecoveryTestMode.CLOSE_ONLY && !matrixTurnedOffForSilence) {
            // A playback-policy deadline can arrive without an audio blackout frame first.
            sendBlackFrameBeforeRelease()
        }
        if (testMode != MatrixRecoveryTestMode.CLOSE_ONLY) {
            try {
                glyphMatrixManager.turnOff()
                logRecoveryTest("silence-turn-off-returned", "turnOff", "asynchronous clear requested; LED=unverified")
                mirrorOffMatrixPreviewFrame()
            } catch (error: Throwable) {
                AppLogger.w(TAG, "turnOff during silence release failed", error)
                logRecoveryTest("silence-turn-off-failed", "turnOff", error.javaClass.simpleName)
            }
        }
        tryCloseMatrixSession("silence/playback policy")
        if (testMode == MatrixRecoveryTestMode.CLOSE_ONLY) mirrorOffMatrixPreviewFrame()
        matrixTurnedOffForSilence = true
        matrixReleasedForSilence = true
        isSessionOpen = false
        logRecoveryTest("session-released", detail = "LED=unverified")
    }

    private fun blackoutMatrixForSilence() {
        logRecoveryTest("blackout-request")
        when (val testMode = effectiveRecoveryTestMode()) {
            MatrixRecoveryTestMode.KEEP_SESSION, MatrixRecoveryTestMode.TURN_OFF_ONLY -> {
                holdRecoveryTestSession(testMode)
                return
            }
            MatrixRecoveryTestMode.CLOSE_ONLY -> {
                // Keep A's blackout/release timing. Only the existing silence or playback
                // policy may release the session; a display-off request only sends black.
                sessionRecovery.frameFailed()
                resetTrackTitle()
                invalidateLastSentFrame()
                recoveryTestFrameLogPending = true
                sendBlackMatrixFrame()
                matrixTurnedOffForSilence = true
                return
            }
            MatrixRecoveryTestMode.STANDARD -> Unit
        }
        AppLogger.i(TAG, "Matrix silence blackout: elapsed=${SystemClock.elapsedRealtime() - silenceStartedAt}ms")
        sessionRecovery.frameFailed()
        resetTrackTitle()
        invalidateLastSentFrame()
        try {
            glyphMatrixManager.turnOff()
            logRecoveryTest("blackout-turn-off-returned", "turnOff", "asynchronous clear requested; LED=unverified")
            mirrorOffMatrixPreviewFrame()
        } catch (error: Throwable) {
            AppLogger.w(TAG, "turnOff during silence blackout failed", error)
        }
        matrixTurnedOffForSilence = true
    }

    private fun effectiveRecoveryTestMode(): MatrixRecoveryTestMode = MatrixRecoveryTestSettings.effectiveMode(
        selected = recoveryTestMode,
        actualProfile = GlyphDeviceCatalog.currentOrNull()?.profile,
        normalMatrix = previewDeviceProfile == null &&
            GlyphPatternRegistry.recipeFor(glyphMode)?.renderMode != GlyphPatternRenderMode.MATRIX_OPEN_REEL,
        diagnosticsEnabled = matrixRecoveryDiagnosticsEnabled,
        intDevBuild = matrixRecoveryIntDevBuild,
    )

    private fun avoidsSdkTurnOff(): Boolean = when (effectiveRecoveryTestMode()) {
        MatrixRecoveryTestMode.KEEP_SESSION, MatrixRecoveryTestMode.CLOSE_ONLY -> true
        else -> false
    }

    /** Owner thread only. Never enter submitMatrixFrame's failure/re-registration path here. */
    private fun sendBlackFrameBeforeRelease() {
        if (previewDeviceProfile != null || !sdkConnected || !isBound || !isSessionOpen ||
            !glyphOutputAllowed || matrixReleasedForSilence || physicalMatrixLength <= 0) return
        try {
            // Zero is also zero in the SDK's brightness space; no conversion or render needed.
            glyphMatrixManager.setAppMatrixFrame(IntArray(physicalMatrixLength * physicalMatrixLength))
            logRecoveryTest("release-black-returned", "setAppMatrixFrame", "max12=0 LED=unverified")
            mirrorOffMatrixPreviewFrame()
        } catch (error: Throwable) {
            // One attempt only. A failing clear must not recurse into closeMatrixSession or
            // consume/reset the normal registration retry budget. Always continue to close.
            AppLogger.w(TAG, "Black frame before Matrix release failed; continuing release", error)
        }
    }

    private fun logRecoveryTest(event: String, sdk: String = "none", detail: String = "") {
        if (previewDeviceProfile != null || !MatrixRecoveryTestSettings.isAvailable(intDevBuild = matrixRecoveryIntDevBuild, diagnosticsEnabled = matrixRecoveryDiagnosticsEnabled) ||
            GlyphPatternRegistry.recipeFor(glyphMode)?.renderMode == GlyphPatternRenderMode.MATRIX_OPEN_REEL
        ) return
        AppLogger.i(TAG, "Matrix recovery test: t=${SystemClock.elapsedRealtime()} selected=${recoveryTestMode.code} effective=${effectiveRecoveryTestMode().code} event=$event sdk=$sdk status=${normalPlaybackSnapshot?.status} raw=${normalPlaybackSnapshot?.rawState} musicOnly=$normalMediaPlaybackOnly connected=$sdkConnected open=$isSessionOpen held=$recoveryTestSessionHeld released=$matrixReleasedForSilence generation=$normalPlaybackGeneration $detail")
    }

    private fun holdRecoveryTestSession(mode: MatrixRecoveryTestMode) {
        // A missing/failed SDK session must stay closed and retain its existing recovery intent.
        if (!isSessionOpen || !sdkConnected || sessionStopped || !glyphOutputAllowed || !bindRequested) return
        val firstHold = !recoveryTestSessionHeld
        recoveryTestSessionHeld = true
        lastPreviewLevel = 0f
        matrixTurnedOffForSilence = true
        if (firstHold) {
            sessionRecovery.frameFailed()
            resetTrackTitle()
            invalidateLastSentFrame()
            recoveryTestFrameLogPending = true
            logRecoveryTest("session-held", detail = "SDK session retained after silence/playback deadline")
        }
        if (mode == MatrixRecoveryTestMode.KEEP_SESSION) {
            sendBlackMatrixFrame() // Deduplicates repeated zero frames; refreshes at the normal rate.
        } else if (firstHold) {
            try {
                glyphMatrixManager.turnOff()
                logRecoveryTest("held-turn-off-returned", "turnOff", "asynchronous clear requested; LED=unverified")
                mirrorOffMatrixPreviewFrame()
            } catch (error: Throwable) {
                AppLogger.w(TAG, "turnOff during diagnostic hold failed", error)
                logRecoveryTest("held-turn-off-failed", "turnOff", error.javaClass.simpleName)
            }
        }
        scheduleNormalPlaybackCheck(SystemClock.elapsedRealtime())
    }

    private fun refreshRecoveryTestMode() {
        if (!MatrixRecoveryTestSettings.isAvailable(intDevBuild = matrixRecoveryIntDevBuild, diagnosticsEnabled = matrixRecoveryDiagnosticsEnabled)) return
        val selected = MatrixRecoveryTestSettings.load(context)
        if (selected == recoveryTestMode) return
        val wasHeld = recoveryTestSessionHeld
        recoveryTestMode = selected
        recoveryTestFrameLogPending = true
        logRecoveryTest("setting-changed", detail = "no SDK reinitialization")
        if (!wasHeld || !canCheckNormalPlayback()) return
        cancelNormalPlaybackCheck()
        recoveryTestSessionHeld = false
        val now = SystemClock.elapsedRealtime()
        normalMediaPlaybackOnly = mediaPlaybackOnlyProvider?.invoke() ?: normalMediaPlaybackOnly
        val activity = max(
            if (lastNormalAudioFrameAtMs?.let { now - it < PLAYBACK_CHECK_INTERVAL_MS } == true) lastNormalAudioActivity else 0f,
            if (AudioRouteDiagnostics.isMusicActive(context)) SILENCE_ACTIVITY_THRESHOLD else 0f
        )
        val decision = evaluateNormalPlayback(now, activity, fromDeadline = true)
        if (!decision.retainSession && (!decision.allowOutput || activity < SILENCE_ACTIVITY_THRESHOLD)) {
            // A B/C hold can start at blackout, before the silence release deadline. Switching
            // to D must not turn that early hold into a close; playback-policy stops still use
            // their own already-expired deadline, just as A does.
            val waitingForSilenceRelease = selected == MatrixRecoveryTestMode.CLOSE_ONLY && decision.allowOutput &&
                !MatrixAudioSilencePolicy.evaluate(
                    renderMode = GlyphPatternRegistry.recipeFor(glyphMode)?.renderMode ?: GlyphPatternRenderMode.MATRIX_BAR,
                    activity = activity,
                    silenceElapsedMs = if (silenceStartedAt > 0L) now - silenceStartedAt else 0L,
                ).releaseDue
            if (waitingForSilenceRelease) blackoutMatrixForSilence() else releaseMatrixForSilence()
        } else if (!decision.allowOutput) suppressNormalMatrixOutput(decision)
    }

    private fun stopRecoveryTestSettingsObserver() {
        if (!recoveryTestSettingsObserved) return
        MatrixRecoveryTestSettings.unregister(context, recoveryTestSettingsListener)
        recoveryTestSettingsObserved = false
    }

    private fun mirrorMatrixPreviewFrame(deviceFrame: IntArray, force: Boolean = false) {
        if (physicalMatrixLength <= 0) return
        // Only a forced (unthrottled) black publish proves the mirror is black; any lit frame resets it.
        previewMirroredBlack = if (force) deviceFrame.all { it == COLOR_OFF } else previewMirroredBlack && deviceFrame.all { it == COLOR_OFF }
        GlyphPreviewFrameStore.publishMatrix(
            deviceProfile = matrixProfile,
            physicalDeviceProfile = physicalMatrixProfile,
            glyphMode = glyphMode,
            matrixSize = physicalMatrixLength,
            pixels = deviceFrame,
            force = force
        )
    }

    private fun mirrorOffMatrixPreviewFrame() {
        if (physicalMatrixLength <= 0) return
        mirrorMatrixPreviewFrame(
            deviceFrame = IntArray(physicalMatrixLength * physicalMatrixLength),
            force = true
        )
    }

    private fun currentDeviceCode(): String {
        return requireNotNull(GlyphDeviceCatalog.currentOrNull()?.matrixSpec?.sdkDeviceId) {
            "Matrix device spec is unavailable for the current device."
        }
    }

    private fun matrixBrightnessFor(level: Float): Int {
        val clamped = level.coerceIn(0f, 1f)
        if (clamped <= 0f) return COLOR_OFF
        if (binaryMode) return COLOR_ON
        if (experimentalPerformanceOptimizationsEnabled) {
            ensureBrightnessLut()
            val index = (clamped * 255f).roundToInt().coerceIn(0, 255)
            return cachedBrightnessLut[index]
        }
        return (clamped.pow(outputGamma) * COLOR_ON).roundToInt().coerceIn(COLOR_OFF, COLOR_ON)
    }

    private fun ensureBrightnessLut() {
        if (cachedBrightnessLut.size == 256 && cachedBrightnessLutGamma == outputGamma) return
        cachedBrightnessLut = IntArray(256) { index ->
            val clamped = index / 255f
            if (clamped <= 0f) {
                COLOR_OFF
            } else {
                (clamped.pow(outputGamma) * COLOR_ON).roundToInt().coerceIn(COLOR_OFF, COLOR_ON)
            }
        }
        cachedBrightnessLutGamma = outputGamma
    }

    private fun ensureRowBrightnessCache() {
        if (lastRowBrightnessByRow.size != matrixLength) {
            lastRowBrightnessByRow = IntArray(matrixLength) { -1 }
        }
    }

    private fun ensureSpectrumColumnCaches() {
        if (lastSpectrumFullPxByColumn.size != matrixLength) {
            lastSpectrumFullPxByColumn = IntArray(matrixLength) { -1 }
        }
        if (lastSpectrumEdgeBrightnessByColumn.size != matrixLength) {
            lastSpectrumEdgeBrightnessByColumn = IntArray(matrixLength) { -1 }
        }
    }

    private fun ensureCircleRingBrightnessCache(ringCount: Int) {
        if (lastCircleBrightnessByRing.size != ringCount) {
            lastCircleBrightnessByRing = IntArray(ringCount) { -1 }
        }
    }

    private fun clearSpectrumColumn(x: Int) {
        for (y in 0 until matrixLength) {
            frameBuffer[y * matrixLength + x] = COLOR_OFF
        }
    }

    private fun frameForPhysicalDevice(logicalFrame: IntArray = frameBuffer): IntArray {
        if (!phone4aProEmulatedOnPhone3) return logicalFrame
        val requiredSize = physicalMatrixLength * physicalMatrixLength
        if (physicalFrameBuffer.size != requiredSize) {
            physicalFrameBuffer = IntArray(requiredSize)
        }
        GlyphMatrixProfileEmulator.copyPhone4aProFrameIntoCenteredRegion(
            source = logicalFrame,
            physicalMatrixLength = physicalMatrixLength,
            destination = physicalFrameBuffer
        )
        return physicalFrameBuffer
    }

    private fun computeSpectrumRenderSignature(renderLevel: Float, centerLowToHigh: Boolean): Long {
        val maxPixelsByColumn = buildColumnMaxPixels(matrixLength, matrixProfile)
        val bandIndexByColumn = if (spectrumBands.isNotEmpty()) {
            buildSpectrumBandIndexMap(matrixLength, spectrumBands.size, centerLowToHigh, reverseDirection)
        } else {
            null
        }
        var signature = if (centerLowToHigh) (6L shl 60) else (5L shl 60)
        for (x in 0 until matrixLength) {
            val band = if (spectrumBands.isNotEmpty()) {
                spectrumBands[bandIndexByColumn!![x]].coerceIn(0f, 1f)
            } else {
                val sampledX = if (!centerLowToHigh && reverseDirection) {
                    matrixLength - 1 - x
                } else {
                    x
                }
                val rawRatio = if (centerLowToHigh) {
                    val center = (matrixLength - 1f) / 2f
                    if (center <= 0f) 0f else (kotlin.math.abs(sampledX - center) / center).coerceIn(0f, 1f)
                } else {
                    if (matrixLength <= 1) 0f else (sampledX / (matrixLength - 1f)).coerceIn(0f, 1f)
                }
                val ratio = if (centerLowToHigh && reverseDirection) 1f - rawRatio else rawRatio
                ((lowEnergy * (1f - ratio)) + (highEnergy * ratio)).coerceIn(0f, 1f)
            }
            val maxPx = maxPixelsByColumn[x].coerceAtLeast(1)
            val weightedLevel = (renderLevel * band).coerceIn(0f, 1f)
            val virtualPx = maxPx * weightedLevel
            val fullPx = virtualPx.toInt().coerceIn(0, maxPx)
            val edgeBrightness = if (binaryMode) {
                COLOR_OFF
            } else {
                ((virtualPx - fullPx) * COLOR_ON).roundToInt().coerceIn(COLOR_OFF, COLOR_ON)
            }
            val quantizedEdgeBrightness = quantizeForSignature(edgeBrightness, SIGNATURE_EDGE_BRIGHTNESS_STEP)
            signature = (signature * 1315423911L) xor ((fullPx.toLong() shl 8) or quantizedEdgeBrightness.toLong())
        }
        return signature
    }

    private fun computeRenderSignature(
        renderMode: GlyphPatternRenderMode,
        fullRows: Int,
        edgeRowBrightness: Int,
        fullRings: Int,
        edgeRingBrightness: Int,
        allBrightness: Int
    ): Long? {
        val reverseBit = if (reverseDirection) 1L else 0L
        val quantizedEdgeRowBrightness = quantizeForSignature(edgeRowBrightness, SIGNATURE_EDGE_BRIGHTNESS_STEP)
        val quantizedEdgeRingBrightness = quantizeForSignature(edgeRingBrightness, SIGNATURE_EDGE_BRIGHTNESS_STEP)
        val quantizedAllBrightness = quantizeForSignature(allBrightness, SIGNATURE_ALL_BRIGHTNESS_STEP)
        return when (renderMode) {
            GlyphPatternRenderMode.MATRIX_BAR ->
                (1L shl 60) or (reverseBit shl 59) or (fullRows.toLong() shl 16) or quantizedEdgeRowBrightness.toLong()
            GlyphPatternRenderMode.MATRIX_FIELD ->
                (2L shl 60) or (reverseBit shl 59) or (fullRows.toLong() shl 16) or quantizedEdgeRowBrightness.toLong()
            GlyphPatternRenderMode.MATRIX_CIRCLE ->
                (3L shl 60) or (reverseBit shl 59) or (fullRings.toLong() shl 16) or quantizedEdgeRingBrightness.toLong()
            GlyphPatternRenderMode.ALL_BRIGHTNESS ->
                (4L shl 60) or quantizedAllBrightness.toLong()
            else -> null
        }
    }

    private fun brightnessToMatrixColor(value: Float): Int {
        val safe = value.coerceIn(0f, 1f)
        if (binaryMode) {
            return if (safe >= 0.5f) COLOR_ON else COLOR_OFF
        }
        return (safe.pow(outputGamma) * COLOR_ON).roundToInt().coerceIn(COLOR_OFF, COLOR_ON)
    }

    private fun ensureRainState() {
        if (rainHeadByColumn.size == matrixLength) return
        rainHeadByColumn = FloatArray(matrixLength) { -1f }
        rainBrightnessByColumn = FloatArray(matrixLength)
        rainSpeedByColumn = FloatArray(matrixLength)
        lastRainUpdateMs = 0L
    }

    private fun ensureSpectrogramState() {
        val requiredSize = matrixLength * matrixLength
        if (spectrogramHistory.size == requiredSize) return
        spectrogramHistory = FloatArray(requiredSize)
        lastSpectrogramShiftMs = 0L
    }

    private fun spectrogramShiftIntervalMs(rowCount: Int): Long {
        val targetTravelMs = SPECTROGRAM_REFERENCE_MATRIX_LENGTH *
            SPECTROGRAM_REFERENCE_SHIFT_INTERVAL_MS
        return ((targetTravelMs + (rowCount / 2)) / rowCount.coerceAtLeast(1)).coerceAtLeast(1L)
    }

    private fun shiftSpectrogramHistory(rowCount: Int) {
        if (reverseDirection) {
            for (x in 0 until rowCount - 1) {
                val dstOffset = x * rowCount
                val srcOffset = (x + 1) * rowCount
                spectrogramHistory.copyInto(
                    destination = spectrogramHistory,
                    destinationOffset = dstOffset,
                    startIndex = srcOffset,
                    endIndex = srcOffset + rowCount
                )
            }
        } else {
            for (x in (rowCount - 1) downTo 1) {
                val dstOffset = x * rowCount
                val srcOffset = (x - 1) * rowCount
                spectrogramHistory.copyInto(
                    destination = spectrogramHistory,
                    destinationOffset = dstOffset,
                    startIndex = srcOffset,
                    endIndex = srcOffset + rowCount
                )
            }
        }
    }

    private fun resetPatternVisualState() {
        rainHeadByColumn = FloatArray(0)
        rainBrightnessByColumn = FloatArray(0)
        rainSpeedByColumn = FloatArray(0)
        spectrogramHistory = FloatArray(0)
        lastSpectrogramShiftMs = 0L
        lastRainUpdateMs = 0L
        wavePhase = 0f
        pulsePhase = 0f
        ripplePhase = 0f
        openReelStartMs = 0L
        openReelMotionController.reset()
        openReelTrackSwapController.reset()
        lastOpenReelMotionFrame = null
    }

    private fun quantizeForSignature(value: Int, step: Int): Int {
        if (value <= 0 || step <= 1) return value.coerceAtLeast(0)
        return ((value + (step / 2)) / step) * step
    }

    private fun buildCircleRingIndexMap(length: Int, reverseDirection: Boolean): IntArray {
        if (cachedCircleRingIndexLength != length || cachedCircleRingIndexNormal == null || cachedCircleRingIndexReverse == null) {
            val center = (length - 1) / 2f
            val maxRadius = (length - 1) / 2f
            val ringCount = maxRadius.toInt().coerceAtLeast(1)
            val normal = IntArray(length * length)
            val reverse = IntArray(length * length)
            for (index in normal.indices) {
                val y = index / length
                val x = index % length
                val dx = x - center
                val dy = y - center
                val distance = kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                if (distance > maxRadius) {
                    normal[index] = -1
                    reverse[index] = -1
                } else {
                    normal[index] = distance.toInt().coerceIn(0, ringCount - 1)
                    reverse[index] = ((maxRadius - distance).coerceAtLeast(0f)).toInt().coerceIn(0, ringCount - 1)
                }
            }
            cachedCircleRingIndexLength = length
            cachedCircleRingIndexNormal = normal
            cachedCircleRingIndexReverse = reverse
        }
        return if (reverseDirection) {
            cachedCircleRingIndexReverse!!
        } else {
            cachedCircleRingIndexNormal!!
        }
    }

    private fun buildCircleRingPixelBuckets(length: Int, reverseDirection: Boolean): Array<IntArray> {
        if (cachedCircleRingPixelsLength != length ||
            cachedCircleRingPixelsNormal == null ||
            cachedCircleRingPixelsReverse == null
        ) {
            val ringCount = (((length - 1) / 2f).toInt()).coerceAtLeast(1)
            val normalIndexMap = buildCircleRingIndexMap(length, reverseDirection = false)
            val reverseIndexMap = buildCircleRingIndexMap(length, reverseDirection = true)

            fun buildBuckets(indexMap: IntArray): Array<IntArray> {
                val counts = IntArray(ringCount)
                for (ringIndex in indexMap) {
                    if (ringIndex >= 0) {
                        counts[ringIndex] += 1
                    }
                }
                val buckets = Array(ringCount) { ring -> IntArray(counts[ring]) }
                val offsets = IntArray(ringCount)
                for (pixelIndex in indexMap.indices) {
                    val ringIndex = indexMap[pixelIndex]
                    if (ringIndex < 0) continue
                    buckets[ringIndex][offsets[ringIndex]++] = pixelIndex
                }
                return buckets
            }

            cachedCircleRingPixelsLength = length
            cachedCircleRingPixelsNormal = buildBuckets(normalIndexMap)
            cachedCircleRingPixelsReverse = buildBuckets(reverseIndexMap)
        }
        return if (reverseDirection) {
            cachedCircleRingPixelsReverse!!
        } else {
            cachedCircleRingPixelsNormal!!
        }
    }

    private fun buildSpectrumBandIndexMap(
        length: Int,
        bandCount: Int,
        centerLowToHigh: Boolean,
        reverseDirection: Boolean
    ): IntArray {
        if (cachedSpectrumBandIndexLength != length || cachedSpectrumBandIndexBandCount != bandCount ||
            cachedSpectrumBandIndexNormal == null || cachedSpectrumBandIndexReverse == null ||
            cachedSpectrumBandIndexCenterNormal == null || cachedSpectrumBandIndexCenterReverse == null
        ) {
            val normal = IntArray(length)
            val reverse = IntArray(length)
            val centerNormal = IntArray(length)
            val centerReverse = IntArray(length)
            val center = (length - 1f) / 2f
            for (x in 0 until length) {
                val ratioNormal = if (length <= 1) 0f else (x / (length - 1f)).coerceIn(0f, 1f)
                val ratioReverse = if (length <= 1) 0f else ((length - 1 - x) / (length - 1f)).coerceIn(0f, 1f)
                val centerRatio = if (center <= 0f) 0f else (kotlin.math.abs(x - center) / center).coerceIn(0f, 1f)
                normal[x] = (ratioNormal * (bandCount - 1)).roundToInt().coerceIn(0, bandCount - 1)
                reverse[x] = (ratioReverse * (bandCount - 1)).roundToInt().coerceIn(0, bandCount - 1)
                centerNormal[x] = (centerRatio * (bandCount - 1)).roundToInt().coerceIn(0, bandCount - 1)
                centerReverse[x] = ((1f - centerRatio) * (bandCount - 1)).roundToInt().coerceIn(0, bandCount - 1)
            }
            cachedSpectrumBandIndexLength = length
            cachedSpectrumBandIndexBandCount = bandCount
            cachedSpectrumBandIndexNormal = normal
            cachedSpectrumBandIndexReverse = reverse
            cachedSpectrumBandIndexCenterNormal = centerNormal
            cachedSpectrumBandIndexCenterReverse = centerReverse
        }
        return when {
            centerLowToHigh && reverseDirection -> cachedSpectrumBandIndexCenterReverse!!
            centerLowToHigh -> cachedSpectrumBandIndexCenterNormal!!
            reverseDirection -> cachedSpectrumBandIndexReverse!!
            else -> cachedSpectrumBandIndexNormal!!
        }
    }

    override fun previewLevel(): Float = lastPreviewLevel.coerceIn(0f, 1f)

    override fun previewSpectrumBands(): FloatArray = spectrumBands.copyOf()

    private fun buildColumnMaxPixels(length: Int, deviceProfile: GlyphDeviceProfile): IntArray {
        if (cachedMaxPixelsLength == length && cachedMaxPixelsByColumn != null) {
            return cachedMaxPixelsByColumn!!
        }

        val out = GlyphMatrixPreviewGeometry.columnHeights(deviceProfile, length)

        cachedMaxPixelsLength = length
        cachedMaxPixelsByColumn = out
        return out
    }
}
