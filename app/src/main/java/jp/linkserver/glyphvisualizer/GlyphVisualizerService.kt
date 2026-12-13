package jp.linkserver.glyphvisualizer

import android.app.Service
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.TileService
import jp.linkserver.glyphvisualizer.audio.AudioPlaybackVisualizer
import jp.linkserver.glyphvisualizer.audio.AudioRouteDiagnostics
import jp.linkserver.glyphvisualizer.audio.MediaPlaybackActivityTracker
import jp.linkserver.glyphvisualizer.audio.MediaSessionPlaybackGate
import jp.linkserver.glyphvisualizer.audio.OutputMixVisualizer
import jp.linkserver.glyphvisualizer.audio.VisualizerCaptureHealth
import jp.linkserver.glyphvisualizer.audio.WaveformSampler
import jp.linkserver.glyphvisualizer.glyph.GlyphAutoScaleStrategy
import jp.linkserver.glyphvisualizer.glyph.GlyphAnalysisFrameStore
import jp.linkserver.glyphvisualizer.glyph.GlyphDeviceProfile
import jp.linkserver.glyphvisualizer.glyph.GlyphPatternRegistry
import jp.linkserver.glyphvisualizer.glyph.GlyphPatternRenderMode
import jp.linkserver.glyphvisualizer.glyph.GlyphOutputController
import jp.linkserver.glyphvisualizer.glyph.GlyphVisualTuning
import jp.linkserver.glyphvisualizer.glyph.GlyphVisualTuningKey
import jp.linkserver.glyphvisualizer.glyph.GlyphLightController
import jp.linkserver.glyphvisualizer.glyph.GlyphMatrixController
import jp.linkserver.glyphvisualizer.glyph.GlyphSdkSessionCoordinator
import jp.linkserver.glyphvisualizer.glyph.glyphAutoScaleStrategy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class VisualizerStartSource {
    APP,
    QUICK_SETTINGS
}

class GlyphVisualizerService : Service() {
    companion object {
        private const val TAG = "GlyphVisualizerSvc"
        private const val DEBUG_UI_VISIBILITY_LOGS = false
        private const val BACK_DOWN_ENABLE_Z_THRESHOLD = 8.5f
        private const val BACK_DOWN_DISABLE_Z_THRESHOLD = 7.5f
        private const val ACTIVE_MODE_VISUALIZER = "VISUALIZER"
        private const val ACTIVE_MODE_MEDIA_PROJECTION = "MEDIA PROJECTION"
        private const val ACTIVE_MODE_IDLE = "IDLE"
        private const val GLYPH_WARMUP_RESYNC_DELAY_MS = 900L
        private const val UI_PREVIEW_INTERVAL_MS = 50L
        private const val LIGHTWEIGHT_METER_UI_UPDATE_INTERVAL_MS = 100L
        private const val MEDIA_PLAYBACK_CHECK_INTERVAL_MS = 250L
        private const val MEDIA_PLAYBACK_RESUME_CONFIRM_MS = 1_000L
        private const val OPEN_REEL_MEDIA_SESSION_GRACE_MS = 750L
        private const val OPEN_REEL_PAUSED_HOLD_MS = 30_000L
        private const val UI_LEVEL_QUANTIZATION_STEPS = 64f
        private const val UI_PEAK_QUANTIZATION_STEPS = 64f
        private const val UI_SPECTRUM_QUANTIZATION_STEPS = 32f

        internal fun shouldTrackMediaPlayback(
            allowPaused: Boolean,
            mediaPlaybackOnlyEnabled: Boolean,
        ): Boolean {
            return allowPaused || mediaPlaybackOnlyEnabled
        }

        internal fun shouldDropOpenReelFrameForPausedTimeout(
            currentModeIsOpenReel: Boolean,
            pausedTimeoutSuppressed: Boolean,
        ): Boolean {
            return currentModeIsOpenReel && pausedTimeoutSuppressed
        }

        internal fun shouldClearOpenReelPausedTimeoutSuppression(
            status: MediaSessionPlaybackGate.PlaybackStatus,
        ): Boolean {
            return status == MediaSessionPlaybackGate.PlaybackStatus.PLAYING ||
                status == MediaSessionPlaybackGate.PlaybackStatus.BUFFERING
        }

        fun startVisualizer(
            context: Context,
            sensitivity: Float,
            noiseGate: Float,
            dynamics: Float,
            toneFocus: Float,
            smoothing: Float,
            smoothingBalance: Float,
            reverseDirection: Boolean,
            peakHoldEnabled: Boolean,
            glyphMode: String,
            fillOtherGlyphLights: Boolean,
            phone1ClassicCSplitEnabled: Boolean,
            binaryMode: Boolean,
            baseIndicatorEnabled: Boolean,
            levelAutoScale: Boolean,
            spectrumAutoScale: Boolean,
            allBrightnessAutoScale: Boolean,
            autoScaleWindowSeconds: Float,
            autoScaleOffset: Float,
            latencyMs: Float,
            mediaPlaybackOnlyEnabled: Boolean,
            experimentalVisualizerStabilizationEnabled: Boolean,
            experimentalVisualizerSignalWatchdogEnabled: Boolean,
            experimentalSpectrumDecayEnabled: Boolean,
            experimentalPerformanceOptimizationsEnabled: Boolean,
            matrixSmoothMotionEnabled: Boolean,
            turnOffWhenBackDown: Boolean,
            outputGamma: Float = 1.8f,
            oscilloscopeAutoTimeAxisEnabled: Boolean = false,
            recordingLightIncluded: Boolean = false,
            startSource: VisualizerStartSource = VisualizerStartSource.APP
        ) {
            CaptureCommandGateway.startVisualizer(
                context = context,
                config = CaptureConfig(
                    sensitivity = sensitivity,
                    noiseGate = noiseGate,
                    dynamics = dynamics,
                    outputGamma = outputGamma,
                    toneFocus = toneFocus,
                    smoothing = smoothing,
                    smoothingBalance = smoothingBalance,
                    reverseDirection = reverseDirection,
                    peakHoldEnabled = peakHoldEnabled,
                    glyphMode = glyphMode,
                    fillOtherGlyphLights = fillOtherGlyphLights,
                    phone1ClassicCSplitEnabled = phone1ClassicCSplitEnabled,
                    binaryMode = binaryMode,
                    baseIndicatorEnabled = baseIndicatorEnabled,
                    recordingLightIncluded = recordingLightIncluded,
                    levelAutoScale = levelAutoScale,
                    spectrumAutoScale = spectrumAutoScale,
                    allBrightnessAutoScale = allBrightnessAutoScale,
                    autoScaleWindowSeconds = autoScaleWindowSeconds,
                    autoScaleOffset = autoScaleOffset,
                    latencyMs = latencyMs,
                    mediaPlaybackOnlyEnabled = mediaPlaybackOnlyEnabled,
                    experimentalVisualizerStabilizationEnabled =
                        experimentalVisualizerStabilizationEnabled,
                    experimentalVisualizerSignalWatchdogEnabled =
                        experimentalVisualizerSignalWatchdogEnabled,
                    experimentalSpectrumDecayEnabled = experimentalSpectrumDecayEnabled,
                    experimentalPerformanceOptimizationsEnabled =
                        experimentalPerformanceOptimizationsEnabled,
                    matrixSmoothMotionEnabled = matrixSmoothMotionEnabled,
                    oscilloscopeAutoTimeAxisEnabled = oscilloscopeAutoTimeAxisEnabled,
                    turnOffWhenBackDown = turnOffWhenBackDown
                ),
                source = startSource
            )
        }

        fun startMediaProjection(
            context: Context,
            resultCode: Int,
            data: Intent,
            sensitivity: Float,
            noiseGate: Float,
            dynamics: Float,
            toneFocus: Float,
            smoothing: Float,
            smoothingBalance: Float,
            reverseDirection: Boolean,
            peakHoldEnabled: Boolean,
            glyphMode: String,
            fillOtherGlyphLights: Boolean,
            phone1ClassicCSplitEnabled: Boolean,
            binaryMode: Boolean,
            baseIndicatorEnabled: Boolean,
            levelAutoScale: Boolean,
            spectrumAutoScale: Boolean,
            allBrightnessAutoScale: Boolean,
            autoScaleWindowSeconds: Float,
            autoScaleOffset: Float,
            latencyMs: Float,
            mediaPlaybackOnlyEnabled: Boolean,
            experimentalVisualizerStabilizationEnabled: Boolean,
            experimentalVisualizerSignalWatchdogEnabled: Boolean,
            experimentalSpectrumDecayEnabled: Boolean,
            experimentalPerformanceOptimizationsEnabled: Boolean,
            matrixSmoothMotionEnabled: Boolean,
            turnOffWhenBackDown: Boolean,
            outputGamma: Float = 1.8f,
            oscilloscopeAutoTimeAxisEnabled: Boolean = false,
            recordingLightIncluded: Boolean = false
        ) {
            CaptureCommandGateway.startMediaProjection(
                context = context,
                resultCode = resultCode,
                data = data,
                config = CaptureConfig(
                    sensitivity = sensitivity,
                    noiseGate = noiseGate,
                    dynamics = dynamics,
                    outputGamma = outputGamma,
                    toneFocus = toneFocus,
                    smoothing = smoothing,
                    smoothingBalance = smoothingBalance,
                    reverseDirection = reverseDirection,
                    peakHoldEnabled = peakHoldEnabled,
                    glyphMode = glyphMode,
                    fillOtherGlyphLights = fillOtherGlyphLights,
                    phone1ClassicCSplitEnabled = phone1ClassicCSplitEnabled,
                    binaryMode = binaryMode,
                    baseIndicatorEnabled = baseIndicatorEnabled,
                    recordingLightIncluded = recordingLightIncluded,
                    levelAutoScale = levelAutoScale,
                    spectrumAutoScale = spectrumAutoScale,
                    allBrightnessAutoScale = allBrightnessAutoScale,
                    autoScaleWindowSeconds = autoScaleWindowSeconds,
                    autoScaleOffset = autoScaleOffset,
                    latencyMs = latencyMs,
                    mediaPlaybackOnlyEnabled = mediaPlaybackOnlyEnabled,
                    experimentalVisualizerStabilizationEnabled =
                        experimentalVisualizerStabilizationEnabled,
                    experimentalVisualizerSignalWatchdogEnabled =
                        experimentalVisualizerSignalWatchdogEnabled,
                    experimentalSpectrumDecayEnabled = experimentalSpectrumDecayEnabled,
                    experimentalPerformanceOptimizationsEnabled =
                        experimentalPerformanceOptimizationsEnabled,
                    matrixSmoothMotionEnabled = matrixSmoothMotionEnabled,
                    oscilloscopeAutoTimeAxisEnabled = oscilloscopeAutoTimeAxisEnabled,
                    turnOffWhenBackDown = turnOffWhenBackDown
                )
            )
        }

        fun updateSensitivity(
            context: Context,
            sensitivity: Float,
            noiseGate: Float,
            dynamics: Float,
            toneFocus: Float,
            smoothing: Float,
            smoothingBalance: Float,
            reverseDirection: Boolean,
            peakHoldEnabled: Boolean,
            glyphMode: String,
            fillOtherGlyphLights: Boolean,
            phone1ClassicCSplitEnabled: Boolean,
            binaryMode: Boolean,
            baseIndicatorEnabled: Boolean,
            levelAutoScale: Boolean,
            spectrumAutoScale: Boolean,
            allBrightnessAutoScale: Boolean,
            autoScaleWindowSeconds: Float,
            autoScaleOffset: Float,
            latencyMs: Float,
            mediaPlaybackOnlyEnabled: Boolean,
            experimentalVisualizerStabilizationEnabled: Boolean,
            experimentalVisualizerSignalWatchdogEnabled: Boolean,
            experimentalSpectrumDecayEnabled: Boolean,
            experimentalPerformanceOptimizationsEnabled: Boolean,
            matrixSmoothMotionEnabled: Boolean,
            turnOffWhenBackDown: Boolean,
            outputGamma: Float = Float.NaN,
            oscilloscopeAutoTimeAxisEnabled: Boolean = false,
            recordingLightIncluded: Boolean? = null
        ) {
            CaptureCommandGateway.updateLegacyConfig(
                context = context,
                config = CaptureConfig(
                    sensitivity = sensitivity,
                    noiseGate = noiseGate,
                    dynamics = dynamics,
                    outputGamma = outputGamma,
                    toneFocus = toneFocus,
                    smoothing = smoothing,
                    smoothingBalance = smoothingBalance,
                    reverseDirection = reverseDirection,
                    peakHoldEnabled = peakHoldEnabled,
                    glyphMode = glyphMode,
                    fillOtherGlyphLights = fillOtherGlyphLights,
                    phone1ClassicCSplitEnabled = phone1ClassicCSplitEnabled,
                    binaryMode = binaryMode,
                    baseIndicatorEnabled = baseIndicatorEnabled,
                    recordingLightIncluded = recordingLightIncluded ?: false,
                    levelAutoScale = levelAutoScale,
                    spectrumAutoScale = spectrumAutoScale,
                    allBrightnessAutoScale = allBrightnessAutoScale,
                    autoScaleWindowSeconds = autoScaleWindowSeconds,
                    autoScaleOffset = autoScaleOffset,
                    latencyMs = latencyMs,
                    mediaPlaybackOnlyEnabled = mediaPlaybackOnlyEnabled,
                    experimentalVisualizerStabilizationEnabled =
                        experimentalVisualizerStabilizationEnabled,
                    experimentalVisualizerSignalWatchdogEnabled =
                        experimentalVisualizerSignalWatchdogEnabled,
                    experimentalSpectrumDecayEnabled = experimentalSpectrumDecayEnabled,
                    experimentalPerformanceOptimizationsEnabled =
                        experimentalPerformanceOptimizationsEnabled,
                    matrixSmoothMotionEnabled = matrixSmoothMotionEnabled,
                    oscilloscopeAutoTimeAxisEnabled = oscilloscopeAutoTimeAxisEnabled,
                    turnOffWhenBackDown = turnOffWhenBackDown
                ),
                encodedOutputGamma = outputGamma,
                encodedRecordingLightIncluded = recordingLightIncluded
            )
        }

        fun stop(context: Context) {
            CaptureCommandGateway.stop(context)
        }

        fun isRunning(context: Context): Boolean {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return false
            @Suppress("DEPRECATION")
            val services = manager.getRunningServices(Int.MAX_VALUE)
            return services.any { it.service.className == GlyphVisualizerService::class.java.name }
        }
    }

    private val glyphSessionOwnerToken = Any()
    private lateinit var glyphController: GlyphOutputController
    private lateinit var audioPlaybackVisualizer: AudioPlaybackVisualizer
    private lateinit var outputMixVisualizer: OutputMixVisualizer

    @Volatile
    private var captureConfig = defaultServiceCaptureConfig()
    private val sensitivity get() = captureConfig.sensitivity
    private val noiseGate get() = captureConfig.noiseGate
    private val dynamics get() = captureConfig.dynamics
    private val outputGamma get() = captureConfig.outputGamma
    private val toneFocus get() = captureConfig.toneFocus
    private val smoothing get() = captureConfig.smoothing
    private val smoothingBalance get() = captureConfig.smoothingBalance
    private val reverseDirection get() = captureConfig.reverseDirection
    private val peakHoldEnabled get() = captureConfig.peakHoldEnabled
    private val glyphMode get() = captureConfig.glyphMode
    private val fillOtherGlyphLights get() = captureConfig.fillOtherGlyphLights
    private val phone1ClassicCSplitEnabled get() = captureConfig.phone1ClassicCSplitEnabled
    private val binaryMode get() = captureConfig.binaryMode
    private val baseIndicatorEnabled get() = captureConfig.baseIndicatorEnabled
    private val recordingLightIncluded get() = captureConfig.recordingLightIncluded
    private val levelAutoScale get() = captureConfig.levelAutoScale
    private val spectrumAutoScale get() = captureConfig.spectrumAutoScale
    private val allBrightnessAutoScale get() = captureConfig.allBrightnessAutoScale
    private val autoScaleWindowSeconds get() = captureConfig.autoScaleWindowSeconds
    private val autoScaleOffset get() = captureConfig.autoScaleOffset
    private val latencyMs get() = captureConfig.latencyMs
    private val mediaPlaybackOnlyEnabled get() = captureConfig.mediaPlaybackOnlyEnabled
    private val experimentalVisualizerStabilizationEnabled
        get() = captureConfig.experimentalVisualizerStabilizationEnabled
    private val experimentalVisualizerSignalWatchdogEnabled
        get() = captureConfig.experimentalVisualizerSignalWatchdogEnabled
    private val experimentalSpectrumDecayEnabled get() = captureConfig.experimentalSpectrumDecayEnabled
    private val experimentalPerformanceOptimizationsEnabled
        get() = captureConfig.experimentalPerformanceOptimizationsEnabled
    private val matrixSmoothMotionEnabled get() = captureConfig.matrixSmoothMotionEnabled
    private val oscilloscopeAutoTimeAxisEnabled get() = captureConfig.oscilloscopeAutoTimeAxisEnabled
    private val turnOffWhenBackDown get() = captureConfig.turnOffWhenBackDown
    @Volatile
    private var isBackDownSuppressed = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var matrixOutputThread: HandlerThread? = null
    private var matrixOutputHandler: Handler? = null
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val captureSessionCoordinator = CaptureSessionCoordinator()
    private val visualizerStartRequestId get() = captureSessionCoordinator.snapshot().requestId
    private val visualizerStartActionAtMs get() = captureSessionCoordinator.snapshot().startActionAtMs
    private val visualizerStartSource get() = captureSessionCoordinator.snapshot().startSource
    private var pendingVisualizerRecoveryRetryRunnable: Runnable? = null
    private var pendingVisualizerRecoveryReason: VisualizerRecoveryReason? = null
    private var pendingVisualizerRecoveryAtMs = 0L
    private var recoverySpatialAudioWarningReported = false
    private val visualizerRecoveryPolicy = VisualizerRecoveryPolicy()
    private lateinit var notificationController: CaptureNotificationController
    private var audioDeviceCallbackRegistered = false
    private var lastAudioRouteSignature: String? = null
    private var suppressRouteRestartUntilMs = 0L
    private var lastUiPublishAtMs = 0L
    private var publishUiFrameCallCount = 0
    private var lastPublishUiFrameCallLogAtMs = 0L
    private var lastMediaPlaybackCheckAtMs = 0L
    private val mediaPlaybackActivityTracker = MediaPlaybackActivityTracker(
        resumeConfirmMs = MEDIA_PLAYBACK_RESUME_CONFIRM_MS,
        openReelGraceMs = OPEN_REEL_MEDIA_SESSION_GRACE_MS,
        openReelPausedHoldMs = OPEN_REEL_PAUSED_HOLD_MS,
    )
    @Volatile
    private var openReelPausedTimeoutRunnable: Runnable? = null
    @Volatile
    private var openReelPausedTimeoutHandler: Handler? = null
    @Volatile
    private var openReelMediaSessionWatchdogRunnable: Runnable? = null
    @Volatile
    private var openReelMediaSessionWatchdogHandler: Handler? = null
    private var mediaPlaybackSuppressed = false
    @Volatile
    private var openReelPausedTimeoutSuppressed = false
    @Volatile
    private var openReelPausedSuppressionDropLogged = false
    private data class DelayedLevelFrame(
        val dueAtMs: Long,
        val level: Float,
        val peak: Float,
        val mode: String,
        val lowEnergy: Float,
        val highEnergy: Float,
        val leftLevel: Float,
        val rightLevel: Float,
        val spectrumBands: FloatArray,
        val spectrumRawPeak: Float,
        val phone4aBaseBandLevel: Float,
        val waveformSamples: FloatArray,
        val leftWaveformSamples: FloatArray,
        val rightWaveformSamples: FloatArray
    )
    private data class QueuedMatrixFrame(
        val epoch: Long,
        val frame: DelayedLevelFrame
    )
    private data class MatrixUiFrame(
        val level: Float,
        val peak: Float,
        val spectrumBands: FloatArray,
        val glyphPreviewLevel: Float,
        val glyphPreviewSpectrumBands: FloatArray,
        val mode: String,
        val backDownSuppressed: Boolean
    )
    private data class GlyphControllerSettingsSnapshot(
        val phone4bEmulationEnabled: Boolean,
        val reverseDirection: Boolean,
        val glyphMode: String,
        val fillOtherGlyphLights: Boolean,
        val phone1ClassicCSplitEnabled: Boolean,
        val binaryMode: Boolean,
        val baseIndicatorEnabled: Boolean,
        val recordingLightIncluded: Boolean,
        val outputGamma: Float,
        val smoothing: Float,
        val smoothingBalance: Float,
        val levelAutoScale: Boolean,
        val spectrumAutoScale: Boolean,
        val autoScaleStrategy: GlyphAutoScaleStrategy,
        val experimentalPerformanceOptimizationsEnabled: Boolean,
        val matrixSmoothMotionEnabled: Boolean,
        val matrixTrackTitleEnabled: Boolean,
        val matrixTrackArtistEnabled: Boolean,
        val allBrightnessAutoScale: Boolean,
        val autoScaleWindowSeconds: Float,
        val autoScaleOffset: Float,
        val visualTuningOverride: GlyphVisualTuning?,
        val fillOtherVisualTuningOverride: GlyphVisualTuning?
    )
    private val pendingLevelFrames = LatencyFrameScheduler<DelayedLevelFrame> { it.dueAtMs }
    private val latencyDrainRunnable = Runnable { drainPendingLevelFrames() }
    private var latestLevelFrame: DelayedLevelFrame? = null
    private val matrixFrameLock = Any()
    private val pendingMatrixFrames = LatencyFrameScheduler<QueuedMatrixFrame> { it.frame.dueAtMs }
    private var latestMatrixLevelFrame: DelayedLevelFrame? = null
    private var matrixFrameEpoch = 0L
    private var matrixDrainScheduled = false
    private val matrixLatencyDrainRunnable = Runnable { drainPendingMatrixFrames() }
    private val matrixUiLock = Any()
    private var latestMatrixUiFrame: MatrixUiFrame? = null
    private var matrixUiPublishScheduled = false
    private val matrixUiPublishRunnable = Runnable { drainLatestMatrixUiFrame() }
    private val glyphWarmupResyncRunnable = Runnable {
        if (CaptureUiStore.runtimeState.activeMode == ACTIVE_MODE_IDLE) return@Runnable
        applyGlyphControllerSettings()
        if (usesMatrixOutputThread()) {
            replayLatestMatrixFrame()
        } else {
            latestLevelFrame?.let { renderLevelFrame(it) }
        }
    }
    private val sensorManager by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    private var gravitySensor: Sensor? = null
    private val restartVisualizerForRouteChangeRunnable = Runnable {
        if (!shouldRestartVisualizerForRouteChange()) return@Runnable
        cancelPendingVisualizerRecoveryRetry()
        val requestId = captureSessionCoordinator.invalidate().requestId
        AppLogger.i(
            TAG,
            "Restarting Visualizer(0) after route change. requestId=$requestId ${AudioRouteDiagnostics.snapshot(this)}"
        )
        startVisualizerMode(requestId = requestId, attempt = 1, recovering = true)
    }
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            applyLatencyPresetForCurrentRoute("added")
            handleAudioRouteChanged("added", addedDevices)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            applyLatencyPresetForCurrentRoute("removed")
            handleAudioRouteChanged("removed", removedDevices)
        }
    }
    private val gravityListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!turnOffWhenBackDown) return
            val z = event.values.getOrNull(2) ?: return
            val nextSuppressed = when {
                isBackDownSuppressed -> z >= BACK_DOWN_DISABLE_Z_THRESHOLD
                else -> z >= BACK_DOWN_ENABLE_Z_THRESHOLD
            }
            if (nextSuppressed == isBackDownSuppressed) return
            isBackDownSuppressed = nextSuppressed
            if (isBackDownSuppressed) {
                runGlyphControllerCommand {
                    try {
                        turnOff()
                    } catch (error: Throwable) {
                        AppLogger.w(TAG, "glyphController.turnOff failed while back-down suppressing", error)
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }
    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        notificationController = CaptureNotificationController(this)
        notificationController.createChannels()
        val savedSettings = SettingsPreferences.loadEffective(this).state
        val actualDeviceProfile = GlyphDeviceCatalog.currentProfile()
        val outputDeviceProfile = GlyphDeviceCatalog.effectiveOutputProfile(
            actualProfile = actualDeviceProfile,
            phone4bEmulationEnabled = savedSettings.phone4bEmulationEnabled,
            debugDeviceProfileOverride = savedSettings.debugDeviceProfileOverride
        )
        val usesMatrixController =
            GlyphDeviceCatalog.currentOrFallback().controllerFamily == GlyphControllerFamily.MATRIX
        if (usesMatrixController) {
            matrixOutputThread = HandlerThread("glyph-matrix-output").also { it.start() }
            matrixOutputHandler = Handler(requireNotNull(matrixOutputThread).looper)
        }
        glyphController = if (usesMatrixController) {
            GlyphMatrixController(
                context = this,
                onStatusChanged = ::publishGlyphControllerStatus,
                initialPhone4aProEmulationEnabled =
                    actualDeviceProfile == GlyphDeviceProfile.PHONE3_MATRIX &&
                        outputDeviceProfile == GlyphDeviceProfile.PHONE4A_PRO_MATRIX,
                ownerHandler = matrixOutputHandler,
                mediaPlaybackOnlyProvider = { mediaPlaybackOnlyEnabled }
            )
        } else {
            GlyphLightController(
                context = this,
                onStatusChanged = ::publishGlyphControllerStatus,
                initialPhone4bEmulationEnabled =
                    actualDeviceProfile == GlyphDeviceProfile.PHONE4A &&
                        outputDeviceProfile == GlyphDeviceProfile.PHONE4B
            )
        }
        val glyphSessionGranted = GlyphSdkSessionCoordinator.claimVisualizer(
            token = glyphSessionOwnerToken,
            onSuspend = ::suspendGlyphSessionForBattery,
            onResume = ::resumeGlyphSessionAfterBattery
        )
        audioPlaybackVisualizer = AudioPlaybackVisualizer(this)
        outputMixVisualizer = OutputMixVisualizer(this)
        if (glyphSessionGranted) runGlyphControllerCommand { bind() }
        CaptureUiStore.update {
            it.copy(phone4bEmulationEnabled = savedSettings.phone4bEmulationEnabled)
        }
        gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        lastAudioRouteSignature = AudioRouteDiagnostics.outputSignature(this)
        applyLatencyPresetForCurrentRoute("service created")
        registerAudioDeviceCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (val command = CaptureIntentCommandCodec.decode(intent, currentCaptureConfig())) {
            is CaptureCommand.StartVisualizer -> {
                try {
                    cancelPendingVisualizerRecoveryRetry()
                    visualizerRecoveryPolicy.reset()
                    val actionReceivedAt = SystemClock.elapsedRealtime()
                    val session = captureSessionCoordinator.beginVisualizer(
                        source = command.source,
                        actionAtMs = actionReceivedAt
                    )
                    clearSpatialAudioWarning()
                    applyCaptureConfig(command.config)
                    applyGlyphControllerSettings()
                    AppLogger.i(
                        TAG,
                        "ACTION_START_VISUALIZER received: requestId=${session.requestId} source=${session.startSource} glyphMode=$glyphMode btLikely=${
                            AudioRouteDiagnostics.isBluetoothOutputLikelyConnected(this)
                        } musicActive=${AudioRouteDiagnostics.isMusicActive(this)}"
                    )
                    startServiceNotification(getString(R.string.notification_mode_visualizer))
                    AppLogger.i(
                        TAG,
                        "Foreground notification posted for visualizer: requestId=${session.requestId} elapsedMs=${SystemClock.elapsedRealtime() - actionReceivedAt}"
                    )
                    scheduleGlyphWarmupResync()
                    startVisualizerMode(requestId = session.requestId, attempt = 1)
                } catch (error: SecurityException) {
                    // パーミッション不足は即座に失敗（リトライ不要）
                    val msg = getString(
                        R.string.status_permission_denied,
                        error.message ?: getString(R.string.status_unknown_error)
                    )
                    AppLogger.e(TAG, "ACTION_START_VISUALIZER permission denied", error)
                    CaptureUiStore.updateRuntime { it.copy(statusText = msg, logMessage = msg) }
                    safeStopForeground()
                    stopSelf()
                } catch (error: Throwable) {
                    AppLogger.e(TAG, "ACTION_START_VISUALIZER failed", error)
                    stopCapture(
                        getString(
                            R.string.status_visualizer_service_start_failed,
                            error.message ?: getString(R.string.status_unknown_error)
                        )
                    )
                    safeStopForeground()
                    stopSelf()
                }
            }

            is CaptureCommand.StartMediaProjection -> {
                cancelPendingVisualizerRecoveryRetry()
                captureSessionCoordinator.invalidate()
                applyCaptureConfig(command.config)
                applyGlyphControllerSettings()
                if (command.resultCode != 0 && command.data != null) {
                    startServiceNotification(getString(R.string.notification_mode_media_projection), mediaProjection = true)
                    scheduleGlyphWarmupResync()
                    startMediaProjectionMode(command.resultCode, command.data)
                } else {
                    stopCapture(getString(R.string.status_media_projection_data_missing))
                    stopSelf()
                }
            }

            is CaptureCommand.UpdateConfig -> {
                if (!CaptureUiStore.runtimeState.isCapturing) {
                    AppLogger.i(TAG, "Discarding settings update because capture is no longer active")
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                applyCaptureConfig(command.config)
                applyGlyphControllerSettings()
                CaptureUiStore.update { state ->
                    command.config.applyToServicePublishedUiState(state)
                }
            }

            CaptureCommand.Stop -> {
                cancelPendingVisualizerRecoveryRetry()
                captureSessionCoordinator.invalidate()
                try {
                    stopCapture(getString(R.string.status_capture_stopped_ready))
                } catch (error: Throwable) {
                    AppLogger.e(TAG, "stopCapture failed while handling ACTION_STOP", error)
                }
                safeStopForeground()
                stopSelf()
            }

            null -> Unit
        }
        return START_NOT_STICKY
    }

    private fun currentCaptureConfig(): CaptureConfig = captureConfig

    private fun applyCaptureConfig(config: CaptureConfig) {
        val wasOpenReel = isOpenReelMode(captureConfig.glyphMode)
        captureConfig = config
        if (wasOpenReel && !isOpenReelMode(config.glyphMode)) {
            stopOpenReelMediaSessionWatchdog()
            cancelOpenReelPausedTimeout()
            mediaPlaybackActivityTracker.clearOpenReelPausedHoldState()
            clearOpenReelPausedTimeoutSuppression()
        } else if (!wasOpenReel && isOpenReelMode(config.glyphMode) &&
            CaptureUiStore.runtimeState.isCapturing
        ) {
            startOpenReelMediaSessionWatchdog()
        }
        WaveformSampler.setAutoTimeAxisEnabled(oscilloscopeAutoTimeAxisEnabled)
    }

    override fun onDestroy() {
        stopOpenReelMediaSessionWatchdog()
        cancelOpenReelPausedTimeout()
        clearOpenReelPausedTimeoutSuppression()
        cancelPendingVisualizerRecoveryRetry()
        captureSessionCoordinator.invalidate()
        try {
            stopCapture(CaptureUiStore.runtimeState.statusText)
        } catch (error: Throwable) {
            AppLogger.w(TAG, "stopCapture failed in onDestroy", error)
        }
        if (usesMatrixOutputThread()) {
            shutdownMatrixOutputThread()
        } else {
            try {
                glyphController.unbind()
            } catch (error: Throwable) {
                AppLogger.w(TAG, "glyphController.unbind failed in onDestroy", error)
            }
        }
        GlyphSdkSessionCoordinator.releaseVisualizer(glyphSessionOwnerToken)
        try {
            sensorManager.unregisterListener(gravityListener)
        } catch (_: Throwable) {
        }
        unregisterAudioDeviceCallback()
        mainHandler.removeCallbacks(restartVisualizerForRouteChangeRunnable)
        mainHandler.removeCallbacks(latencyDrainRunnable)
        mainHandler.removeCallbacks(glyphWarmupResyncRunnable)
        mainHandler.removeCallbacks(matrixUiPublishRunnable)
        pendingLevelFrames.clear()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun usesMatrixOutputThread(): Boolean = matrixOutputHandler != null

    private fun suspendGlyphSessionForBattery() {
        AppLogger.i(TAG, "Suspending visualizer Glyph session for battery display")
        runGlyphControllerCommand {
            try {
                unbind()
            } catch (error: Throwable) {
                AppLogger.w(TAG, "Could not suspend Glyph session for battery display", error)
            }
        }
    }

    private fun resumeGlyphSessionAfterBattery() {
        AppLogger.i(TAG, "Resuming visualizer Glyph session after battery display")
        runGlyphControllerCommand {
            try {
                bind()
            } catch (error: Throwable) {
                AppLogger.w(TAG, "Could not resume Glyph session after battery display", error)
            }
        }
        scheduleGlyphWarmupResync()
    }

    private fun runGlyphControllerCommand(action: GlyphOutputController.() -> Unit) {
        val handler = matrixOutputHandler
        if (handler == null || Looper.myLooper() == handler.looper) {
            glyphController.action()
            return
        }
        if (!handler.post {
                try {
                    glyphController.action()
                } catch (error: Throwable) {
                    AppLogger.e(TAG, "Matrix controller command failed", error)
                }
            }
        ) {
            AppLogger.w(TAG, "Matrix controller command rejected because output thread is stopping")
        }
    }

    private fun publishGlyphControllerStatus(status: String) {
        val publish = {
            CaptureUiStore.updateRuntime { it.copy(statusText = status) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            publish()
        } else {
            mainHandler.post { publish() }
        }
    }

    private fun resetMediaPlaybackTracking() {
        stopOpenReelMediaSessionWatchdog()
        cancelOpenReelPausedTimeout()
        clearOpenReelPausedTimeoutSuppression()
        lastMediaPlaybackCheckAtMs = 0L
        mediaPlaybackActivityTracker.reset()
        mediaPlaybackSuppressed = false
    }

    private fun shutdownMatrixOutputThread() {
        val handler = matrixOutputHandler ?: return
        val thread = matrixOutputThread ?: return
        clearPendingMatrixFrames(clearLatest = true)
        clearPendingMatrixUiFrames()
        val shutdownComplete = CountDownLatch(1)
        val cleanupPosted = handler.post {
            try {
                glyphController.unbind()
                resetMediaPlaybackTracking()
            } catch (error: Throwable) {
                AppLogger.w(TAG, "glyphController.unbind failed in matrix output shutdown", error)
            } finally {
                shutdownComplete.countDown()
                thread.quitSafely()
            }
        }
        if (cleanupPosted) {
            try {
                if (!shutdownComplete.await(2L, TimeUnit.SECONDS)) {
                    AppLogger.w(TAG, "Timed out waiting for Matrix session shutdown")
                    thread.quitSafely()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                thread.quitSafely()
            }
        } else {
            AppLogger.w(TAG, "Matrix output cleanup was rejected because the thread already stopped")
            thread.quitSafely()
        }
        try {
            thread.join(500L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        matrixOutputHandler = null
        matrixOutputThread = null
    }

    private fun startVisualizerMode(requestId: Int, attempt: Int, recovering: Boolean = false) {
        if (requestId != visualizerStartRequestId) return
        val startAttemptAt = SystemClock.elapsedRealtime()
        suppressRouteRestartUntilMs = SystemClock.uptimeMillis() + visualizerRouteRestartSuppressionMs()
        AppLogger.i(
            TAG,
            "Visualizer start attempt begin: requestId=$requestId attempt=$attempt elapsedSinceActionMs=${
                if (visualizerStartActionAtMs > 0L) startAttemptAt - visualizerStartActionAtMs else -1L
            }"
        )
        try {
            stopRunningCapture(clearStatus = false)
        } catch (error: Throwable) {
            AppLogger.w(TAG, "stopRunningCapture failed before visualizer start", error)
        }
        if (recovering) {
            // The foreground session remains requested even if reinitialization takes time/fails.
            // In particular, a settings update during recovery must not stop the service as idle.
            CaptureUiStore.updateRuntime {
                it.copy(isCapturing = true, activeMode = ACTIVE_MODE_VISUALIZER)
            }
        }
        val started = outputMixVisualizer.start(
            sensitivityProvider = { sensitivity },
            noiseGateProvider = { noiseGate },
            dynamicsProvider = { dynamics },
            toneFocusProvider = { toneFocus },
            smoothingProvider = { smoothing },
            smoothingBalanceProvider = { smoothingBalance },
            experimentalVisualizerStabilizationEnabled = experimentalVisualizerStabilizationEnabled,
            experimentalVisualizerSignalWatchdogEnabled = experimentalVisualizerSignalWatchdogEnabled,
            experimentalPerformanceOptimizationsEnabled = experimentalPerformanceOptimizationsEnabled,
            dispatchLevelChangesOnMain = !usesMatrixOutputThread(),
            onStateChanged = { status ->
                val now = SystemClock.elapsedRealtime()
                AppLogger.i(
                    TAG,
                    "Visualizer start reached active state: requestId=$requestId attempt=$attempt elapsedSinceActionMs=${
                        if (visualizerStartActionAtMs > 0L) now - visualizerStartActionAtMs else -1L
                    } attemptDurationMs=${now - startAttemptAt} status=$status"
                )
                CaptureUiStore.update { state ->
                    captureConfig.applyToStartedUiState(
                        state = state,
                        statusText = status,
                        activeMode = ACTIVE_MODE_VISUALIZER
                    )
                }
                if (isOpenReelMode()) startOpenReelMediaSessionWatchdog()
                notifyTile()
            },
            onLevelChanged = { level, peak, lowEnergy, highEnergy, leftLevel, rightLevel, spectrumBands, spectrumRawPeak, phone4aBaseBandLevel, waveformSamples, leftWaveformSamples, rightWaveformSamples ->
                publishLevel(
                    level,
                    peak,
                    "VISUALIZER",
                    lowEnergy,
                    highEnergy,
                    leftLevel,
                    rightLevel,
                    spectrumBands,
                    spectrumRawPeak,
                    phone4aBaseBandLevel,
                    waveformSamples,
                    leftWaveformSamples,
                    rightWaveformSamples
                )
            },
            onStartFailed = { failureReason ->
                if (recovering) {
                    if (requestId != visualizerStartRequestId) return@start
                    val spatializerConflict = failureReason ==
                        OutputMixVisualizer.StartFailureReason.UNRECOVERABLE_SPATIALIZER_CONFLICT
                    if (spatializerConflict && !recoverySpatialAudioWarningReported) {
                        publishSpatialAudioWarning()
                        recoverySpatialAudioWarningReported = true
                    }
                    scheduleVisualizerRecoveryRetry(requestId, if (spatializerConflict) {
                        VisualizerRecoveryReason.SPATIALIZER_CONFLICT
                    } else {
                        VisualizerRecoveryReason.START_FAILURE
                    })
                    return@start
                }
                val maxAttempts = visualizerStartMaxAttempts()
                val unrecoverableSpatializerConflict =
                    failureReason == OutputMixVisualizer.StartFailureReason.UNRECOVERABLE_SPATIALIZER_CONFLICT
                if (requestId == visualizerStartRequestId && unrecoverableSpatializerConflict) {
                    AppLogger.e(
                        TAG,
                        "Visualizer async start hit unrecoverable Framework Spatializer conflict: requestId=$requestId attempt=$attempt elapsedSinceActionMs=${
                            if (visualizerStartActionAtMs > 0L) SystemClock.elapsedRealtime() - visualizerStartActionAtMs else -1L
                        }"
                    )
                    finishVisualizerStartFailure(showSpatialAudioWarning = true)
                } else if (requestId == visualizerStartRequestId && attempt < maxAttempts) {
                    val nextAttempt = attempt + 1
                    val retryMs = visualizerRetryDelayMs(attempt)
                    AppLogger.w(
                        TAG,
                        "Visualizer async start failed: requestId=$requestId attempt=$attempt retryInMs=$retryMs elapsedAttemptMs=${SystemClock.elapsedRealtime() - startAttemptAt}"
                    )
                    CaptureUiStore.updateRuntime {
                        it.copy(statusText = getString(R.string.status_visualizer_retrying, nextAttempt, maxAttempts))
                    }
                    mainHandler.postDelayed(
                        { startVisualizerMode(requestId = requestId, attempt = nextAttempt) },
                        retryMs
                    )
                } else if (requestId == visualizerStartRequestId) {
                    AppLogger.e(
                        TAG,
                        "Visualizer async start exhausted retries: requestId=$requestId attempts=$attempt elapsedSinceActionMs=${
                            if (visualizerStartActionAtMs > 0L) SystemClock.elapsedRealtime() - visualizerStartActionAtMs else -1L
                        }"
                    )
                    finishVisualizerStartFailure(
                        showSpatialAudioWarning = false
                    )
                }
            },
            onCaptureHealthChanged = { health ->
                handleVisualizerCaptureHealth(requestId, health)
            },
            onCrashed = {
                // ワーカースレッドが予期せずクラッシュした場合、自動再起動
                if (requestId == visualizerStartRequestId) {
                    AppLogger.w(TAG, "Visualizer worker crashed, auto-restarting")
                    val retryRequestId = captureSessionCoordinator.invalidate().requestId
                    scheduleVisualizerRecoveryRetry(retryRequestId, VisualizerRecoveryReason.WORKER_CRASH)
                }
            }
        )
        if (!started) {
            if (recovering) {
                scheduleVisualizerRecoveryRetry(requestId, VisualizerRecoveryReason.START_FAILURE)
                return
            }
            val maxAttempts = visualizerStartMaxAttempts()
            if (requestId == visualizerStartRequestId && attempt < maxAttempts) {
                val nextAttempt = attempt + 1
                val retryMs = visualizerRetryDelayMs(attempt)
                AppLogger.w(
                    TAG,
                    "Visualizer start attempt failed: requestId=$requestId attempt=$attempt retryInMs=$retryMs elapsedAttemptMs=${SystemClock.elapsedRealtime() - startAttemptAt}"
                )
                CaptureUiStore.updateRuntime {
                    it.copy(statusText = getString(R.string.status_visualizer_retrying, nextAttempt, maxAttempts))
                }
                mainHandler.postDelayed(
                    { startVisualizerMode(requestId = requestId, attempt = nextAttempt) },
                    retryMs
                )
                return
            }
            AppLogger.e(
                TAG,
                "Visualizer start exhausted retries: requestId=$requestId attempts=$attempt elapsedSinceActionMs=${
                    if (visualizerStartActionAtMs > 0L) SystemClock.elapsedRealtime() - visualizerStartActionAtMs else -1L
                }"
            )
            val msg = getString(R.string.status_visualizer_try_media_projection)
            val logMsg = getString(R.string.status_visualizer_try_media_projection)
            AppLogger.e(TAG, logMsg)
            stopCapture(msg)
            safeStopForeground()
            stopSelf()
        }
    }

    private fun startMediaProjectionMode(resultCode: Int, data: Intent) {
        stopRunningCapture(clearStatus = false)
        val started = audioPlaybackVisualizer.start(
            resultCode = resultCode,
            data = data,
            sensitivityProvider = { sensitivity },
            noiseGateProvider = { noiseGate },
            dynamicsProvider = { dynamics },
            toneFocusProvider = { toneFocus },
            smoothingProvider = { smoothing },
            smoothingBalanceProvider = { smoothingBalance },
            experimentalPerformanceOptimizationsEnabled = experimentalPerformanceOptimizationsEnabled,
            dispatchLevelChangesOnMain = !usesMatrixOutputThread(),
            onStateChanged = { status ->
                CaptureUiStore.update { state ->
                    captureConfig.applyToStartedUiState(
                        state = state,
                        statusText = status,
                        activeMode = ACTIVE_MODE_MEDIA_PROJECTION
                    )
                }
                if (isOpenReelMode()) startOpenReelMediaSessionWatchdog()
                notifyTile()
            },
            onLevelChanged = { level, peak, lowEnergy, highEnergy, leftLevel, rightLevel, spectrumBands, spectrumRawPeak, phone4aBaseBandLevel, waveformSamples, leftWaveformSamples, rightWaveformSamples ->
                publishLevel(
                    level,
                    peak,
                    "MEDIA PROJECTION",
                    lowEnergy,
                    highEnergy,
                    leftLevel,
                    rightLevel,
                    spectrumBands,
                    spectrumRawPeak,
                    phone4aBaseBandLevel,
                    waveformSamples,
                    leftWaveformSamples,
                    rightWaveformSamples
                )
            },
            onCaptureFailed = { error ->
                AppLogger.e(TAG, "MediaProjection audio capture stopped unexpectedly", error)
                val status = getString(
                    R.string.status_media_projection_service_start_failed,
                    error.message ?: getString(R.string.status_unknown_error)
                )
                stopCapture(status)
                safeStopForeground()
                stopSelf()
            }
        )
        if (!started) {
            stopCapture(getString(R.string.status_media_projection_service_start_failed, getString(R.string.status_unknown_error)))
            safeStopForeground()
            stopSelf()
        }
    }

    private fun publishLevel(
        level: Float,
        peak: Float,
        mode: String,
        lowEnergy: Float,
        highEnergy: Float,
        leftLevel: Float,
        rightLevel: Float,
        spectrumBands: FloatArray,
        spectrumRawPeak: Float,
        phone4aBaseBandLevel: Float,
        waveformSamples: FloatArray,
        leftWaveformSamples: FloatArray,
        rightWaveformSamples: FloatArray
    ) {
        enqueueDelayedLevelFrame(
            level = level,
            peak = peak,
            mode = mode,
            lowEnergy = lowEnergy,
            highEnergy = highEnergy,
            leftLevel = leftLevel,
            rightLevel = rightLevel,
            spectrumBands = spectrumBands,
            spectrumRawPeak = spectrumRawPeak,
            phone4aBaseBandLevel = phone4aBaseBandLevel,
            waveformSamples = waveformSamples,
            leftWaveformSamples = leftWaveformSamples,
            rightWaveformSamples = rightWaveformSamples
        )
    }

    private fun enqueueDelayedLevelFrame(
        level: Float,
        peak: Float,
        mode: String,
        lowEnergy: Float,
        highEnergy: Float,
        leftLevel: Float,
        rightLevel: Float,
        spectrumBands: FloatArray,
        spectrumRawPeak: Float,
        phone4aBaseBandLevel: Float,
        waveformSamples: FloatArray,
        leftWaveformSamples: FloatArray,
        rightWaveformSamples: FloatArray
    ) {
        val now = SystemClock.uptimeMillis()
        val dueAtMs = now + latencyMs.coerceIn(0f, 500f).roundToLong()
        // Both capture paths publish owned snapshots. Only their private PCM/FFT scratch
        // buffers are reused, so delayed frames may retain these read-only arrays directly.
        val frame = DelayedLevelFrame(
            dueAtMs = dueAtMs,
            level = level,
            peak = peak,
            mode = mode,
            lowEnergy = lowEnergy,
            highEnergy = highEnergy,
            leftLevel = leftLevel,
            rightLevel = rightLevel,
            spectrumBands = spectrumBands,
            spectrumRawPeak = spectrumRawPeak,
            phone4aBaseBandLevel = phone4aBaseBandLevel,
            waveformSamples = waveformSamples,
            leftWaveformSamples = leftWaveformSamples,
            rightWaveformSamples = rightWaveformSamples
        )
        if (usesMatrixOutputThread()) {
            enqueueMatrixFrame(frame)
        } else {
            latestLevelFrame = frame
            val firstDue = pendingLevelFrames.nextDueAtMs()
            if (firstDue == null && dueAtMs <= now) {
                renderLevelFrame(frame)
            } else {
                pendingLevelFrames.enqueue(frame)
                // A future head already has a callback. Keep FIFO order even when latency falls.
                if (firstDue == null) mainHandler.postAtTime(latencyDrainRunnable, dueAtMs)
                else if (firstDue <= now) drainPendingLevelFrames()
            }
        }
    }

    private fun drainPendingLevelFrames(forceAll: Boolean = false) {
        mainHandler.removeCallbacks(latencyDrainRunnable)
        val now = SystemClock.uptimeMillis()
        val drain = pendingLevelFrames.drainAllDue(nowMs = now, forceAll = forceAll)
        drain.frames.forEach(::renderLevelFrame)
        drain.nextDueAtMs?.let { dueAtMs ->
            mainHandler.postAtTime(latencyDrainRunnable, dueAtMs)
        }
    }

    private fun enqueueMatrixFrame(frame: DelayedLevelFrame) {
        val handler = matrixOutputHandler ?: return
        val epoch: Long
        synchronized(matrixFrameLock) {
            epoch = matrixFrameEpoch
            pendingMatrixFrames.enqueue(QueuedMatrixFrame(epoch, frame))
            latestMatrixLevelFrame = frame
            if (matrixDrainScheduled) return
            matrixDrainScheduled = true
        }
        val at = maxOf(frame.dueAtMs, SystemClock.uptimeMillis())
        if (!handler.postAtTime(matrixLatencyDrainRunnable, at)) {
            synchronized(matrixFrameLock) {
                if (matrixFrameEpoch == epoch) matrixDrainScheduled = false
            }
        }
    }

    private fun drainPendingMatrixFrames() {
        val handler = matrixOutputHandler ?: return
        val now = SystemClock.uptimeMillis()
        var drainEpoch = 0L
        var latestDueFrame: DelayedLevelFrame? = null
        var nextDueAtMs: Long? = null
        synchronized(matrixFrameLock) {
            drainEpoch = matrixFrameEpoch
            val drain = pendingMatrixFrames.drainLatestDue(now) { it.epoch == drainEpoch }
            latestDueFrame = drain.frames.singleOrNull()?.frame
            nextDueAtMs = drain.nextDueAtMs
            if (latestDueFrame == null) {
                if (nextDueAtMs == null) {
                    matrixDrainScheduled = false
                }
            }
        }

        val frame = latestDueFrame
        if (frame == null) {
            nextDueAtMs?.let { dueAtMs ->
                if (!handler.postAtTime(matrixLatencyDrainRunnable, dueAtMs)) {
                    synchronized(matrixFrameLock) {
                        if (matrixFrameEpoch == drainEpoch) matrixDrainScheduled = false
                    }
                }
            }
            return
        }

        val uiFrame = renderMatrixLevelFrame(frame)
        val stillCurrent = synchronized(matrixFrameLock) {
            matrixFrameEpoch == drainEpoch
        }
        if (stillCurrent && uiFrame != null) {
            enqueueLatestMatrixUiFrame(uiFrame)
        }

        synchronized(matrixFrameLock) {
            if (matrixFrameEpoch != drainEpoch) return
            nextDueAtMs = pendingMatrixFrames.nextDueAtMs()
            if (nextDueAtMs == null) {
                matrixDrainScheduled = false
            }
        }
        nextDueAtMs?.let { dueAtMs ->
            if (!handler.postAtTime(matrixLatencyDrainRunnable, dueAtMs)) {
                synchronized(matrixFrameLock) {
                    if (matrixFrameEpoch == drainEpoch) matrixDrainScheduled = false
                }
            }
        }
    }

    private fun clearPendingMatrixFrames(clearLatest: Boolean) {
        matrixOutputHandler?.removeCallbacks(matrixLatencyDrainRunnable)
        synchronized(matrixFrameLock) {
            matrixFrameEpoch += 1L
            pendingMatrixFrames.clear()
            matrixDrainScheduled = false
            if (clearLatest) latestMatrixLevelFrame = null
        }
    }

    private fun replayLatestMatrixFrame() {
        val handler = matrixOutputHandler ?: return
        handler.post {
            val (epoch, frame) = synchronized(matrixFrameLock) {
                matrixFrameEpoch to latestMatrixLevelFrame
            }
            val uiFrame = frame?.let { renderMatrixLevelFrame(it) }
            val stillCurrent = synchronized(matrixFrameLock) {
                matrixFrameEpoch == epoch
            }
            if (stillCurrent && uiFrame != null) {
                enqueueLatestMatrixUiFrame(uiFrame)
            }
        }
    }

    private fun renderLevelFrame(frame: DelayedLevelFrame) {
        if (shouldDropOpenReelPausedTimeoutFrame()) return
        val allowPausedMediaSession =
            GlyphPatternRegistry.recipeFor(frame.mode)?.renderMode == GlyphPatternRenderMode.MATRIX_OPEN_REEL
        val mediaPlaybackActive = isMediaPlaybackAllowed(allowPaused = allowPausedMediaSession)
        if (!mediaPlaybackActive) {
            val enteringMediaPlaybackSuppression = !mediaPlaybackSuppressed
            mediaPlaybackSuppressed = true
            if (enteringMediaPlaybackSuppression) {
                try {
                    glyphController.suspendSession()
                    AppLogger.i(TAG, "Glyph session suspended because no playing MediaSession is active")
                } catch (error: Throwable) {
                    AppLogger.w(TAG, "glyphController.suspendSession failed during media playback suppression", error)
                }
            }
            if (shouldPublishUiFrame()) {
                publishUiFrame(
                    level = 0f,
                    peak = 0f,
                    spectrumBands = FloatArray(frame.spectrumBands.size),
                    mode = frame.mode
                )
            }
            return
        }
        mediaPlaybackSuppressed = false
        if (!isBackDownSuppressed) {
            publishInspectorAnalysisFrame(frame)
            glyphController.updateAnalysis(
                frame.lowEnergy,
                frame.highEnergy,
                frame.leftLevel,
                frame.rightLevel,
                frame.spectrumBands,
                frame.spectrumRawPeak,
                frame.phone4aBaseBandLevel,
                frame.waveformSamples,
                frame.leftWaveformSamples,
                frame.rightWaveformSamples
            )
            glyphController.updateLevel(frame.level)
        } else if (isBackDownSuppressed) {
            try {
                glyphController.turnOff()
            } catch (error: Throwable) {
                AppLogger.w(TAG, "glyphController.turnOff failed while back-down suppressing", error)
            }
        }
        if (shouldPublishUiFrame()) {
            val useGlyphPreviewValues =
                CaptureUiStore.state.glyphMeterPreviewEnabled && !isBackDownSuppressed
            val previewLevel = if (useGlyphPreviewValues) {
                glyphController.previewLevel().coerceIn(0f, 1f)
            } else {
                frame.level.coerceIn(0f, 1f)
            }
            val previewSpectrumBands = if (useGlyphPreviewValues) {
                glyphController.previewSpectrumBands()
            } else {
                frame.spectrumBands
            }
            publishUiFrame(
                level = previewLevel,
                peak = frame.peak,
                spectrumBands = if (previewSpectrumBands.isNotEmpty()) previewSpectrumBands else frame.spectrumBands,
                mode = frame.mode
            )
        }
    }

    private fun renderMatrixLevelFrame(frame: DelayedLevelFrame): MatrixUiFrame? {
        if (shouldDropOpenReelPausedTimeoutFrame()) return null
        val allowPausedMediaSession =
            GlyphPatternRegistry.recipeFor(frame.mode)?.renderMode == GlyphPatternRenderMode.MATRIX_OPEN_REEL
        val mediaPlaybackActive = if (allowPausedMediaSession) {
            isMediaPlaybackAllowed(allowPaused = true) // Open Reel's existing watchdog/30s hold.
        } else {
            (glyphController as? GlyphMatrixController)?.isNormalMatrixPlaybackOutputAllowed(
                mediaPlaybackOnlyEnabled,
                maxOf(frame.lowEnergy, frame.highEnergy, frame.spectrumRawPeak)
            ) ?: isMediaPlaybackAllowed()
        }
        if (!mediaPlaybackActive) {
            val enteringMediaPlaybackSuppression = !mediaPlaybackSuppressed
            mediaPlaybackSuppressed = true
            if (enteringMediaPlaybackSuppression) {
                try {
                    glyphController.suspendSession()
                    AppLogger.i(TAG, "Glyph session suspended because no playing MediaSession is active")
                } catch (error: Throwable) {
                    AppLogger.w(TAG, "glyphController.suspendSession failed during media playback suppression", error)
                }
            }
            if (!shouldPublishUiFrame()) return null
            return MatrixUiFrame(
                level = 0f,
                peak = 0f,
                spectrumBands = FloatArray(frame.spectrumBands.size),
                glyphPreviewLevel = 0f,
                glyphPreviewSpectrumBands = FloatArray(0),
                mode = frame.mode,
                backDownSuppressed = false
            )
        }

        if (mediaPlaybackSuppressed) AppLogger.i(TAG, "Matrix MediaSession suppression cleared; audio-driven session resume allowed")
        mediaPlaybackSuppressed = false
        val backDownSuppressed = isBackDownSuppressed
        if (!backDownSuppressed) {
            publishInspectorAnalysisFrame(frame)
            glyphController.updateAnalysis(
                frame.lowEnergy,
                frame.highEnergy,
                frame.leftLevel,
                frame.rightLevel,
                frame.spectrumBands,
                frame.spectrumRawPeak,
                frame.phone4aBaseBandLevel,
                frame.waveformSamples,
                frame.leftWaveformSamples,
                frame.rightWaveformSamples
            )
            glyphController.updateLevel(frame.level)
        } else {
            try {
                glyphController.turnOff()
            } catch (error: Throwable) {
                AppLogger.w(TAG, "glyphController.turnOff failed while back-down suppressing", error)
            }
        }

        if (!shouldPublishUiFrame()) return null
        return MatrixUiFrame(
            level = frame.level.coerceIn(0f, 1f),
            peak = frame.peak,
            spectrumBands = frame.spectrumBands,
            glyphPreviewLevel = if (backDownSuppressed) 0f else glyphController.previewLevel().coerceIn(0f, 1f),
            glyphPreviewSpectrumBands = if (backDownSuppressed) {
                FloatArray(0)
            } else {
                glyphController.previewSpectrumBands()
            },
            mode = frame.mode,
            backDownSuppressed = backDownSuppressed
        )
    }

    private fun publishInspectorAnalysisFrame(frame: DelayedLevelFrame) {
        GlyphAnalysisFrameStore.publish(
            level = frame.level,
            peak = frame.peak,
            lowEnergy = frame.lowEnergy,
            highEnergy = frame.highEnergy,
            leftLevel = frame.leftLevel,
            rightLevel = frame.rightLevel,
            spectrumBands = frame.spectrumBands,
            spectrumRawPeak = frame.spectrumRawPeak,
            phone4aBaseBandLevel = frame.phone4aBaseBandLevel,
            waveformSamples = frame.waveformSamples,
            leftWaveformSamples = frame.leftWaveformSamples,
            rightWaveformSamples = frame.rightWaveformSamples
        )
    }

    private fun enqueueLatestMatrixUiFrame(frame: MatrixUiFrame) {
        if (!CaptureUiStore.shouldPublishLiveUiFrames()) return
        var shouldSchedule = false
        synchronized(matrixUiLock) {
            latestMatrixUiFrame = frame
            if (!matrixUiPublishScheduled) {
                matrixUiPublishScheduled = true
                shouldSchedule = true
            }
        }
        if (shouldSchedule && !mainHandler.post(matrixUiPublishRunnable)) {
            synchronized(matrixUiLock) {
                matrixUiPublishScheduled = false
            }
        }
    }

    private fun drainLatestMatrixUiFrame() {
        if (!CaptureUiStore.shouldPublishLiveUiFrames()) {
            synchronized(matrixUiLock) {
                latestMatrixUiFrame = null
                matrixUiPublishScheduled = false
            }
            return
        }

        val intervalMs = currentMatrixUiUpdateIntervalMs()
        val now = SystemClock.uptimeMillis()
        val remainingMs = intervalMs - (now - lastUiPublishAtMs)
        if (remainingMs > 0L) {
            mainHandler.postDelayed(matrixUiPublishRunnable, remainingMs)
            return
        }

        val frame = synchronized(matrixUiLock) {
            latestMatrixUiFrame.also { latestMatrixUiFrame = null }
        }
        if (frame != null) {
            val useGlyphPreviewValues =
                CaptureUiStore.state.glyphMeterPreviewEnabled && !frame.backDownSuppressed
            val previewSpectrumBands = if (useGlyphPreviewValues) {
                frame.glyphPreviewSpectrumBands
            } else {
                frame.spectrumBands
            }
            publishUiFrame(
                level = if (useGlyphPreviewValues) frame.glyphPreviewLevel else frame.level,
                peak = frame.peak,
                spectrumBands = if (previewSpectrumBands.isNotEmpty()) {
                    previewSpectrumBands
                } else {
                    frame.spectrumBands
                },
                mode = frame.mode
            )
        }

        var hasPendingFrame = false
        synchronized(matrixUiLock) {
            hasPendingFrame = latestMatrixUiFrame != null
            if (!hasPendingFrame) matrixUiPublishScheduled = false
        }
        if (hasPendingFrame) {
            mainHandler.postDelayed(matrixUiPublishRunnable, currentMatrixUiUpdateIntervalMs())
        }
    }

    private fun currentMatrixUiUpdateIntervalMs(): Long {
        val uiState = CaptureUiStore.state
        return if (uiState.lightweightMeterEnabled && uiState.meterVisibleEnabled) {
            UI_PREVIEW_INTERVAL_MS.coerceAtLeast(LIGHTWEIGHT_METER_UI_UPDATE_INTERVAL_MS)
        } else {
            UI_PREVIEW_INTERVAL_MS
        }
    }

    private fun clearPendingMatrixUiFrames() {
        mainHandler.removeCallbacks(matrixUiPublishRunnable)
        synchronized(matrixUiLock) {
            latestMatrixUiFrame = null
            matrixUiPublishScheduled = false
        }
    }

    private fun stopRunningCapture(clearStatus: Boolean, releaseGlyphSession: Boolean = false) {
        stopOpenReelMediaSessionWatchdog()
        cancelOpenReelPausedTimeout()
        clearOpenReelPausedTimeoutSuppression()
        try {
            outputMixVisualizer.stop()
        } catch (error: Throwable) {
            AppLogger.w(TAG, "outputMixVisualizer.stop failed", error)
        }
        try {
            audioPlaybackVisualizer.stop()
        } catch (error: Throwable) {
            AppLogger.w(TAG, "audioPlaybackVisualizer.stop failed", error)
        }
        if (usesMatrixOutputThread()) {
            clearPendingMatrixFrames(clearLatest = true)
            clearPendingMatrixUiFrames()
            runGlyphControllerCommand {
                try {
                    if (releaseGlyphSession) releaseSession() else turnOff()
                } catch (error: Throwable) {
                    val operation = if (releaseGlyphSession) "releaseSession" else "turnOff"
                    AppLogger.w(TAG, "glyphController.$operation failed", error)
                }
                resetMediaPlaybackTracking()
            }
        } else if (releaseGlyphSession) {
            try {
                glyphController.releaseSession()
            } catch (error: Throwable) {
                AppLogger.w(TAG, "glyphController.releaseSession failed", error)
            }
        } else {
            try {
                glyphController.turnOff()
            } catch (error: Throwable) {
                AppLogger.w(TAG, "glyphController.turnOff failed", error)
            }
        }
        mainHandler.removeCallbacks(latencyDrainRunnable)
        mainHandler.removeCallbacks(glyphWarmupResyncRunnable)
        pendingLevelFrames.clear()
        latestLevelFrame = null
        GlyphAnalysisFrameStore.clear()
        CaptureUiStore.update { state ->
            captureConfig.applyToStoppedUiState(
                state = state,
                statusText = if (clearStatus) {
                    getString(R.string.status_capture_stopped_ready)
                } else {
                    state.statusText
                }
            )
        }
        CaptureUiStore.syncLiveFrameFromState()
        isBackDownSuppressed = false
        lastUiPublishAtMs = 0L
        publishUiFrameCallCount = 0
        lastPublishUiFrameCallLogAtMs = 0L
        if (!usesMatrixOutputThread()) {
            resetMediaPlaybackTracking()
        }
    }

    private fun applyGlyphControllerSettings() {
        val savedSettings = SettingsPreferences.loadEffective(this).state
        val actualDeviceProfile = GlyphDeviceCatalog.currentProfile()
        val outputDeviceProfile = GlyphDeviceCatalog.effectiveOutputProfile(
            actualProfile = actualDeviceProfile,
            phone4bEmulationEnabled = savedSettings.phone4bEmulationEnabled,
            debugDeviceProfileOverride = savedSettings.debugDeviceProfileOverride
        )
        val snapshot = GlyphControllerSettingsSnapshot(
            phone4bEmulationEnabled = actualDeviceProfile == GlyphDeviceProfile.PHONE4A &&
                outputDeviceProfile == GlyphDeviceProfile.PHONE4B,
            reverseDirection = reverseDirection,
            glyphMode = glyphMode,
            fillOtherGlyphLights = fillOtherGlyphLights,
            phone1ClassicCSplitEnabled = phone1ClassicCSplitEnabled,
            binaryMode = binaryMode,
            baseIndicatorEnabled = baseIndicatorEnabled,
            recordingLightIncluded = recordingLightIncluded,
            outputGamma = outputGamma,
            smoothing = smoothing,
            smoothingBalance = smoothingBalance,
            levelAutoScale = levelAutoScale,
            spectrumAutoScale = spectrumAutoScale,
            autoScaleStrategy = glyphAutoScaleStrategy(
                savedSettings.legacyAutoScaleEnabled
            ),
            experimentalPerformanceOptimizationsEnabled = experimentalPerformanceOptimizationsEnabled,
            matrixSmoothMotionEnabled = matrixSmoothMotionEnabled,
            matrixTrackTitleEnabled = captureConfig.matrixTrackTitleEnabled,
            matrixTrackArtistEnabled = captureConfig.matrixTrackArtistEnabled,
            allBrightnessAutoScale = allBrightnessAutoScale,
            autoScaleWindowSeconds = autoScaleWindowSeconds,
            autoScaleOffset = autoScaleOffset,
            visualTuningOverride = savedSettings.visualDynamicsOverrides[
                GlyphVisualTuningKey(outputDeviceProfile, glyphMode)
            ]?.let { dynamics -> GlyphVisualTuning(dynamics = dynamics) },
            fillOtherVisualTuningOverride = GlyphPatternRegistry
                .classicPatternIdFor(outputDeviceProfile)
                ?.let { classicPatternId ->
                    savedSettings.visualDynamicsOverrides[
                        GlyphVisualTuningKey(outputDeviceProfile, classicPatternId)
                    ]?.let { dynamics -> GlyphVisualTuning(dynamics = dynamics) }
                }
        )
        runGlyphControllerCommand {
            setPhone4bEmulationEnabled(snapshot.phone4bEmulationEnabled)
            setReverseDirection(snapshot.reverseDirection)
            setGlyphMode(snapshot.glyphMode)
            setFillOtherGlyphLightsEnabled(snapshot.fillOtherGlyphLights)
            setPhone1ClassicCSplitEnabled(snapshot.phone1ClassicCSplitEnabled)
            setBinaryMode(snapshot.binaryMode)
            setBaseIndicatorEnabled(snapshot.baseIndicatorEnabled)
            setRecordingLightIncluded(snapshot.recordingLightIncluded)
            setOutputGamma(snapshot.outputGamma)
            setSmoothing(snapshot.smoothing, snapshot.smoothingBalance)
            setLevelAutoScaleEnabled(snapshot.levelAutoScale)
            setSpectrumAutoScaleEnabled(snapshot.spectrumAutoScale)
            setAutoScaleStrategy(snapshot.autoScaleStrategy)
            setExperimentalPerformanceOptimizationsEnabled(snapshot.experimentalPerformanceOptimizationsEnabled)
            setMatrixSmoothMotionEnabled(snapshot.matrixSmoothMotionEnabled)
            setMatrixTrackTitleSettings(snapshot.matrixTrackTitleEnabled, snapshot.matrixTrackArtistEnabled)
            setAllBrightnessAutoScaleEnabled(snapshot.allBrightnessAutoScale)
            setAutoScaleWindowSeconds(snapshot.autoScaleWindowSeconds)
            setAutoScaleOffset(snapshot.autoScaleOffset)
            setVisualTuningOverride(snapshot.visualTuningOverride)
            setFillOtherVisualTuningOverride(snapshot.fillOtherVisualTuningOverride)
        }
        updateBackDownSensorState()
    }

    private fun scheduleGlyphWarmupResync() {
        mainHandler.removeCallbacks(glyphWarmupResyncRunnable)
        mainHandler.postDelayed(glyphWarmupResyncRunnable, GLYPH_WARMUP_RESYNC_DELAY_MS)
    }

    private fun handleVisualizerCaptureHealth(requestId: Int, health: VisualizerCaptureHealth) {
        if (!captureSessionCoordinator.isCurrent(requestId)) return
        visualizerRecoveryPolicy.observeHealth(health, SystemClock.elapsedRealtime())
        when (health) {
            VisualizerCaptureHealth.NO_SIGNAL ->
                scheduleVisualizerRecoveryRetry(requestId, VisualizerRecoveryReason.NO_SIGNAL)
            VisualizerCaptureHealth.API_ERROR ->
                scheduleVisualizerRecoveryRetry(requestId, VisualizerRecoveryReason.API_ERROR)
            // An unsuccessful read is not evidence of recovery. Keep the original deadline.
            VisualizerCaptureHealth.API_PENDING -> Unit
            else -> cancelPendingVisualizerRecoveryRetry()
        }
    }

    private fun scheduleVisualizerRecoveryRetry(requestId: Int, reason: VisualizerRecoveryReason) {
        if (!captureSessionCoordinator.isCurrent(requestId)) return
        if (pendingVisualizerRecoveryRetryRunnable != null &&
            (reason == pendingVisualizerRecoveryReason || reason == VisualizerRecoveryReason.NO_SIGNAL)
        ) return
        val previousDueAtMs = pendingVisualizerRecoveryRetryRunnable?.let { pendingVisualizerRecoveryAtMs }
        cancelPendingVisualizerRecoveryRetry()
        if (reason == VisualizerRecoveryReason.WORKER_CRASH ||
            reason == VisualizerRecoveryReason.START_FAILURE ||
            reason == VisualizerRecoveryReason.SPATIALIZER_CONFLICT
        ) {
            visualizerRecoveryPolicy.observeHealth(VisualizerCaptureHealth.WAITING, SystemClock.elapsedRealtime())
        }
        val retryMs = visualizerRecoveryPolicy.retryDelayMs(
            silent = reason == VisualizerRecoveryReason.NO_SIGNAL,
            bluetoothOutputActive = AudioRouteDiagnostics.isBluetoothOutputLikelyConnected(this),
            musicActive = AudioRouteDiagnostics.isMusicActive(this)
        )
        val nowMs = SystemClock.uptimeMillis()
        val dueAtMs = minOf(nowMs + retryMs, previousDueAtMs ?: Long.MAX_VALUE)
        val remainingMs = (dueAtMs - nowMs).coerceAtLeast(0L)
        AppLogger.w(TAG, "Visualizer recovery scheduled: requestId=$requestId reason=$reason retryInMs=$remainingMs; capture will not be stopped for silence/retry exhaustion")
        lateinit var retryRunnable: Runnable
        retryRunnable = Runnable {
            if (pendingVisualizerRecoveryRetryRunnable !== retryRunnable) return@Runnable
            cancelPendingVisualizerRecoveryRetry()
            if (!captureSessionCoordinator.isCurrent(requestId)) return@Runnable
            if ((reason == VisualizerRecoveryReason.NO_SIGNAL || reason == VisualizerRecoveryReason.API_ERROR) &&
                !outputMixVisualizer.claimRecoveryRestart()
            ) return@Runnable
            // Invalidate callbacks from the capture being replaced as well as old service retries.
            val nextRequestId = captureSessionCoordinator.invalidate().requestId
            startVisualizerMode(requestId = nextRequestId, attempt = 1, recovering = true)
        }
        pendingVisualizerRecoveryRetryRunnable = retryRunnable
        pendingVisualizerRecoveryReason = reason
        pendingVisualizerRecoveryAtMs = dueAtMs
        mainHandler.postDelayed(retryRunnable, remainingMs)
    }

    private fun cancelPendingVisualizerRecoveryRetry() {
        pendingVisualizerRecoveryRetryRunnable?.let(mainHandler::removeCallbacks)
        pendingVisualizerRecoveryRetryRunnable = null
        pendingVisualizerRecoveryReason = null
        pendingVisualizerRecoveryAtMs = 0L
    }

    private fun updateBackDownSensorState() {
        if (!turnOffWhenBackDown) {
            isBackDownSuppressed = false
            try {
                sensorManager.unregisterListener(gravityListener)
            } catch (_: Throwable) {
            }
            return
        }
        val sensor = gravitySensor ?: return
        try {
            sensorManager.unregisterListener(gravityListener)
        } catch (_: Throwable) {
        }
        sensorManager.registerListener(gravityListener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
    }

    private fun stopCapture(status: String) {
        cancelPendingVisualizerRecoveryRetry()
        try {
            stopRunningCapture(clearStatus = false, releaseGlyphSession = true)
        } catch (error: Throwable) {
            AppLogger.e(TAG, "stopRunningCapture failed in stopCapture", error)
        }
        CaptureUiStore.updateRuntime { it.copy(statusText = status) }
        notifyTile()
    }

    private fun publishSpatialAudioWarning(): String {
        val productName = AudioRouteDiagnostics.nothingOrCmfBluetoothOutputProductName(this)
        val message = spatialAudioWarningMessage(productName)
        val showInApp =
            visualizerStartSource == VisualizerStartSource.APP && CaptureUiStore.isUiVisible()
        val notificationShown = if (showInApp) {
            false
        } else {
            showSpatialAudioWarningNotification(productName)
        }
        CaptureUiStore.updateRuntime {
            it.copy(
                logMessage = message,
                pendingSpatialAudioWarning = if (showInApp || !notificationShown) {
                    SpatialAudioWarning(nothingOrCmfProductName = productName)
                } else {
                    null
                }
            )
        }
        AppLogger.w(
            TAG,
            "Framework Spatializer warning dispatched after unrecoverable Visualizer(0) creation failure: nothingOrCmfProductName=$productName source=$visualizerStartSource notificationShown=$notificationShown"
        )
        return message
    }

    private fun finishVisualizerStartFailure(showSpatialAudioWarning: Boolean) {
        val message = if (showSpatialAudioWarning) {
            publishSpatialAudioWarning()
        } else {
            getString(R.string.status_visualizer_try_media_projection)
        }
        AppLogger.e(TAG, message)
        stopCapture(message)
        safeStopForeground()
        stopSelf()
    }

    private fun clearSpatialAudioWarning() {
        recoverySpatialAudioWarningReported = false
        CaptureUiStore.updateRuntime { it.copy(pendingSpatialAudioWarning = null) }
        notificationController.cancelSpatialAudioWarning()
    }

    private fun showSpatialAudioWarningNotification(productName: String?): Boolean {
        val message = spatialAudioWarningMessage(productName)
        return notificationController.showSpatialAudioWarning(message)
    }

    private fun spatialAudioWarningMessage(nothingOrCmfProductName: String?): String {
        return if (nothingOrCmfProductName != null) {
            getString(R.string.spatial_audio_warning_message, nothingOrCmfProductName)
        } else {
            getString(R.string.spatial_audio_warning_message_generic)
        }
    }

    private fun notifyTile() {
        try {
            GlyphTileService.refresh(this)
        } catch (_: Exception) {}
    }

    private fun currentUiUpdateIntervalMs(): Long {
        return UI_PREVIEW_INTERVAL_MS
    }

    private fun isOpenReelMode(mode: String = glyphMode): Boolean {
        return GlyphPatternRegistry.recipeFor(mode)?.renderMode ==
            GlyphPatternRenderMode.MATRIX_OPEN_REEL
    }

    private fun isOpenReelPlaybackContextActive(): Boolean {
        return CaptureUiStore.runtimeState.isCapturing && isOpenReelMode()
    }

    private fun enableOpenReelPausedTimeoutSuppression() {
        if (openReelPausedTimeoutSuppressed) return
        openReelPausedTimeoutSuppressed = true
        openReelPausedSuppressionDropLogged = false
        AppLogger.i(TAG, "Open Reel PAUSED output suppression enabled")
    }

    private fun clearOpenReelPausedTimeoutSuppression() {
        openReelPausedTimeoutSuppressed = false
        openReelPausedSuppressionDropLogged = false
    }

    private fun shouldDropOpenReelPausedTimeoutFrame(): Boolean {
        if (
            !shouldDropOpenReelFrameForPausedTimeout(
                currentModeIsOpenReel = isOpenReelMode(),
                pausedTimeoutSuppressed = openReelPausedTimeoutSuppressed,
            )
        ) return false
        if (!openReelPausedSuppressionDropLogged) {
            openReelPausedSuppressionDropLogged = true
            AppLogger.i(TAG, "Open Reel frame dropped due to PAUSED timeout suppression")
        }
        return true
    }

    private fun scheduleOpenReelPausedTimeout(
        delayMs: Long = OPEN_REEL_PAUSED_HOLD_MS,
    ) {
        cancelOpenReelPausedTimeout(logCancellation = false)
        val handler = matrixOutputHandler ?: mainHandler
        lateinit var timeoutRunnable: Runnable
        timeoutRunnable = Runnable {
            if (openReelPausedTimeoutRunnable !== timeoutRunnable) return@Runnable
            openReelPausedTimeoutRunnable = null
            openReelPausedTimeoutHandler = null
            AppLogger.i(TAG, "Open Reel PAUSED timeout fired")
            if (!isOpenReelPlaybackContextActive()) return@Runnable

            val snapshot = MediaSessionPlaybackGate.currentPlaybackSnapshot(
                context = this,
                forceRefresh = true,
            )
            val now = SystemClock.uptimeMillis()
            lastMediaPlaybackCheckAtMs = now
            val result = mediaPlaybackActivityTracker.update(
                nowMs = now,
                rawMediaPlaybackActive = snapshot.activeForOpenReel,
                allowPaused = true,
                openReelNonPlayingSessionActive =
                    snapshot.activeForOpenReel &&
                        snapshot.status != MediaSessionPlaybackGate.PlaybackStatus.PLAYING,
                openReelMotionPaused = snapshot.motionPaused,
            )
            if (!snapshot.motionPaused) {
                AppLogger.i(
                    TAG,
                    "timeout fired but playback is no longer PAUSED; ignoring",
                )
                return@Runnable
            }
            if (result.allowed) {
                val remainingMs = OPEN_REEL_PAUSED_HOLD_MS -
                    (now - mediaPlaybackActivityTracker.openReelPausedSinceMs)
                scheduleOpenReelPausedTimeout(remainingMs.coerceAtLeast(1L))
                return@Runnable
            }
            if (
                result.events.contains(
                    MediaPlaybackActivityTracker.Event.OPEN_REEL_PAUSED_HOLD_EXPIRED,
                )
            ) {
                if (!isOpenReelPlaybackContextActive()) return@Runnable
                AppLogger.i(TAG, "Open Reel PAUSED hold expired; suspending session")
                AppLogger.i(TAG, "Open Reel PAUSED timeout confirmed; suspending session")
                enableOpenReelPausedTimeoutSuppression()
                mediaPlaybackSuppressed = true
                runGlyphControllerCommand {
                    try {
                        suspendSession()
                    } catch (error: Throwable) {
                        AppLogger.w(
                            TAG,
                            "glyphController.suspendSession failed during PAUSED timeout",
                            error,
                        )
                    }
                }
            }
        }
        openReelPausedTimeoutRunnable = timeoutRunnable
        openReelPausedTimeoutHandler = handler
        if (handler.postDelayed(timeoutRunnable, delayMs)) {
            AppLogger.i(TAG, "Open Reel PAUSED timeout scheduled")
        } else {
            openReelPausedTimeoutRunnable = null
            openReelPausedTimeoutHandler = null
        }
    }

    private fun cancelOpenReelPausedTimeout(logCancellation: Boolean = true) {
        val timeoutRunnable = openReelPausedTimeoutRunnable ?: return
        openReelPausedTimeoutHandler?.removeCallbacks(timeoutRunnable)
        openReelPausedTimeoutRunnable = null
        openReelPausedTimeoutHandler = null
        if (logCancellation) {
            AppLogger.i(TAG, "Open Reel PAUSED timeout cancelled")
        }
    }

    private fun handleMediaPlaybackTrackerEvents(
        events: List<MediaPlaybackActivityTracker.Event>,
    ) {
        events.forEach { event ->
            when (event) {
                MediaPlaybackActivityTracker.Event.OPEN_REEL_GRACE_STARTED ->
                    AppLogger.i(TAG, "Open Reel MediaSession missing; starting grace window")

                MediaPlaybackActivityTracker.Event.OPEN_REEL_GRACE_KEEPING_ALIVE ->
                    AppLogger.i(
                        TAG,
                        "Open Reel MediaSession still missing; keeping Glyph session alive",
                    )

                MediaPlaybackActivityTracker.Event.OPEN_REEL_GRACE_RECOVERED ->
                    AppLogger.i(
                        TAG,
                        "Open Reel MediaSession recovered within grace window",
                    )

                MediaPlaybackActivityTracker.Event.OPEN_REEL_GRACE_EXPIRED ->
                    AppLogger.i(
                        TAG,
                        "Open Reel MediaSession grace expired; suspending Glyph session",
                    )

                MediaPlaybackActivityTracker.Event.OPEN_REEL_PAUSED_HOLD_STARTED -> {
                    AppLogger.i(TAG, "Open Reel watchdog detected PAUSED")
                    AppLogger.i(TAG, "Open Reel PAUSED hold started")
                    scheduleOpenReelPausedTimeout()
                }

                MediaPlaybackActivityTracker.Event.OPEN_REEL_PAUSED_HOLD_CLEARED -> {
                    AppLogger.i(TAG, "Open Reel PAUSED hold recovered / cleared")
                    cancelOpenReelPausedTimeout()
                }

                MediaPlaybackActivityTracker.Event.OPEN_REEL_PAUSED_HOLD_EXPIRED -> {
                    AppLogger.i(
                        TAG,
                        "Open Reel PAUSED hold expired; suspending session",
                    )
                    cancelOpenReelPausedTimeout(logCancellation = false)
                }

                MediaPlaybackActivityTracker.Event.PLAYBACK_RESUMED_CONFIRMED ->
                    AppLogger.i(
                        TAG,
                        "MediaSession playback remained active; allowing Glyph session resume",
                    )
            }
        }
    }

    private fun updateOpenReelMediaSessionFromWatchdog() {
        if (!isOpenReelPlaybackContextActive()) return
        val snapshot = MediaSessionPlaybackGate.currentPlaybackSnapshot(
            context = this,
            forceRefresh = true,
        )
        val now = SystemClock.uptimeMillis()
        lastMediaPlaybackCheckAtMs = now
        val result = mediaPlaybackActivityTracker.update(
            nowMs = now,
            rawMediaPlaybackActive = snapshot.activeForOpenReel,
            allowPaused = true,
            openReelNonPlayingSessionActive =
                snapshot.activeForOpenReel &&
                    snapshot.status != MediaSessionPlaybackGate.PlaybackStatus.PLAYING,
            openReelMotionPaused = snapshot.motionPaused,
        )
        if (
            openReelPausedTimeoutSuppressed &&
            shouldClearOpenReelPausedTimeoutSuppression(snapshot.status)
        ) {
            clearOpenReelPausedTimeoutSuppression()
            AppLogger.i(TAG, "Open Reel PAUSED output suppression cleared: playback resumed")
        }
        if (
            result.events.contains(
                MediaPlaybackActivityTracker.Event.OPEN_REEL_PAUSED_HOLD_EXPIRED,
            )
        ) {
            enableOpenReelPausedTimeoutSuppression()
        }
        handleMediaPlaybackTrackerEvents(result.events)
        if (
            !result.allowed &&
            !mediaPlaybackSuppressed &&
            (!snapshot.activeForOpenReel ||
                result.events.contains(
                    MediaPlaybackActivityTracker.Event.OPEN_REEL_PAUSED_HOLD_EXPIRED,
                )) &&
            isOpenReelPlaybackContextActive()
        ) {
            mediaPlaybackSuppressed = true
            runGlyphControllerCommand {
                try {
                    suspendSession()
                    AppLogger.i(TAG, "Glyph session suspended because no playing MediaSession is active")
                } catch (error: Throwable) {
                    AppLogger.w(
                        TAG,
                        "glyphController.suspendSession failed during media playback suppression",
                        error,
                    )
                }
            }
        }
    }

    private fun startOpenReelMediaSessionWatchdog() {
        if (!isOpenReelPlaybackContextActive()) return
        if (openReelMediaSessionWatchdogRunnable != null) return
        val handler = matrixOutputHandler ?: mainHandler
        lateinit var watchdogRunnable: Runnable
        watchdogRunnable = Runnable {
            if (openReelMediaSessionWatchdogRunnable !== watchdogRunnable) return@Runnable
            if (!isOpenReelPlaybackContextActive()) {
                stopOpenReelMediaSessionWatchdog()
                cancelOpenReelPausedTimeout()
                return@Runnable
            }
            updateOpenReelMediaSessionFromWatchdog()
            if (openReelMediaSessionWatchdogRunnable === watchdogRunnable) {
                if (!handler.postDelayed(watchdogRunnable, MEDIA_PLAYBACK_CHECK_INTERVAL_MS)) {
                    stopOpenReelMediaSessionWatchdog()
                }
            }
        }
        openReelMediaSessionWatchdogRunnable = watchdogRunnable
        openReelMediaSessionWatchdogHandler = handler
        AppLogger.i(TAG, "Open Reel MediaSession watchdog started")
        updateOpenReelMediaSessionFromWatchdog()
        if (
            openReelMediaSessionWatchdogRunnable === watchdogRunnable &&
            !handler.postDelayed(watchdogRunnable, MEDIA_PLAYBACK_CHECK_INTERVAL_MS)
        ) {
            stopOpenReelMediaSessionWatchdog()
        }
    }

    private fun stopOpenReelMediaSessionWatchdog() {
        val watchdogRunnable = openReelMediaSessionWatchdogRunnable ?: return
        openReelMediaSessionWatchdogHandler?.removeCallbacks(watchdogRunnable)
        openReelMediaSessionWatchdogRunnable = null
        openReelMediaSessionWatchdogHandler = null
        AppLogger.i(TAG, "Open Reel MediaSession watchdog stopped")
    }

    private fun isMediaPlaybackAllowed(allowPaused: Boolean = false): Boolean {
        if (allowPaused) {
            startOpenReelMediaSessionWatchdog()
            return mediaPlaybackActivityTracker.lastMediaPlaybackActive
        }
        if (!shouldTrackMediaPlayback(allowPaused, mediaPlaybackOnlyEnabled)) {
            return true
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastMediaPlaybackCheckAtMs >= MEDIA_PLAYBACK_CHECK_INTERVAL_MS) {
            lastMediaPlaybackCheckAtMs = now
            val rawMediaPlaybackActive = MediaSessionPlaybackGate.isMediaSessionPlaybackActive(this)
            val result = mediaPlaybackActivityTracker.update(
                nowMs = now,
                rawMediaPlaybackActive = rawMediaPlaybackActive,
                allowPaused = allowPaused,
                openReelNonPlayingSessionActive = false,
                openReelMotionPaused = false,
            )
            handleMediaPlaybackTrackerEvents(result.events)
        }
        return mediaPlaybackActivityTracker.lastMediaPlaybackActive
    }

    private fun publishUiFrame(
        level: Float,
        peak: Float,
        spectrumBands: FloatArray,
        mode: String,
        force: Boolean = false
    ) {
        if (!shouldPublishUiFrame()) return

        val entryNow = SystemClock.uptimeMillis()
        publishUiFrameCallCount += 1
        if (
            DEBUG_UI_VISIBILITY_LOGS &&
                (
                    publishUiFrameCallCount == 1 ||
                        entryNow - lastPublishUiFrameCallLogAtMs >= 5_000L
                    )
        ) {
            lastPublishUiFrameCallLogAtMs = entryNow
            AppLogger.i(
                TAG,
                "publishUiFrame entered: count=$publishUiFrameCallCount mode=$mode force=$force uiVisible=${CaptureUiStore.shouldPublishLiveUiFrames()}"
            )
        }
        val uiState = CaptureUiStore.state
        val lightweightMeter = uiState.lightweightMeterEnabled && uiState.meterVisibleEnabled
        val intervalMs = if (lightweightMeter) {
            currentUiUpdateIntervalMs().coerceAtLeast(LIGHTWEIGHT_METER_UI_UPDATE_INTERVAL_MS)
        } else {
            currentUiUpdateIntervalMs()
        }
        val now = SystemClock.uptimeMillis()
        if (!force && intervalMs > 0L && now - lastUiPublishAtMs < intervalMs) return
        lastUiPublishAtMs = now
        val quantizedLevel = quantizeUiValue(level, UI_LEVEL_QUANTIZATION_STEPS)
        val quantizedPeak = if (lightweightMeter) 0f else quantizeUiValue(peak, UI_PEAK_QUANTIZATION_STEPS)
        val quantizedMeterSegments = (quantizedLevel * 16f).roundToInt().coerceIn(0, 16)
        val quantizedSpectrumBands = if (lightweightMeter) FloatArray(0) else quantizeSpectrumBandsForUi(spectrumBands)
        if (uiState.mainScreenUiIsolationEnabled) {
            val currentFrame = CaptureUiStore.liveFrame
            val sameSpectrum = currentFrame.spectrumBands.contentEquals(quantizedSpectrumBands)
            val unchanged =
                currentFrame.level == quantizedLevel &&
                    currentFrame.peak == quantizedPeak &&
                    currentFrame.meterSegments == quantizedMeterSegments &&
                    sameSpectrum
            if (!unchanged) {
                CaptureUiStore.publishLiveFrame(
                    level = quantizedLevel,
                    peak = quantizedPeak,
                    meterSegments = quantizedMeterSegments,
                    spectrumBands = if (sameSpectrum) currentFrame.spectrumBands else quantizedSpectrumBands
                )
            }
        } else {
            var shouldPublishDirectFrame = false
            var directSpectrumBands = quantizedSpectrumBands
            CaptureUiStore.update {
                val sameSpectrum = it.spectrumBands.contentEquals(quantizedSpectrumBands)
                val unchanged =
                    it.level == quantizedLevel &&
                        it.peak == quantizedPeak &&
                        it.meterSegments == quantizedMeterSegments &&
                        it.isCapturing &&
                        it.activeMode == mode &&
                        sameSpectrum
                if (unchanged) {
                    it
                } else {
                    shouldPublishDirectFrame = true
                    directSpectrumBands = if (sameSpectrum) it.spectrumBands else quantizedSpectrumBands
                    it.copy(
                        level = quantizedLevel,
                        peak = quantizedPeak,
                        meterSegments = quantizedMeterSegments,
                        spectrumBands = if (sameSpectrum) it.spectrumBands else quantizedSpectrumBands,
                        isCapturing = true,
                        activeMode = mode
                    )
                }
            }
            if (shouldPublishDirectFrame) {
                CaptureUiStore.publishDirectLiveFrame(
                    level = quantizedLevel,
                    peak = quantizedPeak,
                    meterSegments = quantizedMeterSegments,
                    spectrumBands = directSpectrumBands
                )
            }
        }
    }

    private fun shouldPublishUiFrame(): Boolean {
        return CaptureUiStore.shouldPublishLiveUiFrames()
    }

    private fun quantizeUiValue(value: Float, steps: Float): Float {
        if (steps <= 0f) return value.coerceIn(0f, 1f)
        return ((value.coerceIn(0f, 1f) * steps).roundToInt() / steps).coerceIn(0f, 1f)
    }

    private fun quantizeSpectrumBandsForUi(spectrumBands: FloatArray): FloatArray {
        if (spectrumBands.isEmpty()) return spectrumBands
        return FloatArray(spectrumBands.size) { index ->
            quantizeUiValue(spectrumBands[index], UI_SPECTRUM_QUANTIZATION_STEPS)
        }
    }

    private fun registerAudioDeviceCallback() {
        if (audioDeviceCallbackRegistered) return
        try {
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            audioDeviceCallbackRegistered = true
            AppLogger.i(TAG, "Audio device callback registered")
        } catch (error: Throwable) {
            AppLogger.w(TAG, "registerAudioDeviceCallback failed", error)
        }
    }

    private fun unregisterAudioDeviceCallback() {
        if (!audioDeviceCallbackRegistered) return
        try {
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (error: Throwable) {
            AppLogger.w(TAG, "unregisterAudioDeviceCallback failed", error)
        }
        audioDeviceCallbackRegistered = false
    }

    private fun handleAudioRouteChanged(reason: String, devices: Array<AudioDeviceInfo>) {
        val sinks = devices.filter { it.isSink }.toTypedArray()
        if (sinks.isEmpty()) return
        val nextSignature = AudioRouteDiagnostics.outputSignature(this)
        if (nextSignature == lastAudioRouteSignature) {
            AppLogger.i(TAG, "Audio route $reason callback matched existing signature; ignoring")
            return
        }
        lastAudioRouteSignature = nextSignature
        AppLogger.i(
            TAG,
            "Audio route $reason: ${AudioRouteDiagnostics.describeDevices(sinks)} ${AudioRouteDiagnostics.snapshot(this)}"
        )
        if (!shouldRestartVisualizerForRouteChange()) return
        if (SystemClock.uptimeMillis() < suppressRouteRestartUntilMs) {
            AppLogger.i(TAG, "Audio route restart suppressed during visualizer startup window")
            return
        }
        mainHandler.removeCallbacks(restartVisualizerForRouteChangeRunnable)
        mainHandler.postDelayed(restartVisualizerForRouteChangeRunnable, 350L)
    }

    private fun shouldRestartVisualizerForRouteChange(): Boolean {
        val runtime = CaptureUiStore.runtimeState
        return runtime.isCapturing && runtime.activeMode == ACTIVE_MODE_VISUALIZER
    }

    private fun applyLatencyPresetForCurrentRoute(reason: String) {
        val saved = SettingsPreferences.loadEffective(this).state
        val bluetoothOutputActive = AudioRouteDiagnostics.isBluetoothOutputLikelyConnected(this)
        val resolved = saved.withResolvedLatency(bluetoothOutputActive)
        val nextLatencyMs = resolved.latencyMs
        if (latencyMs != nextLatencyMs) {
            AppLogger.i(
                TAG,
                "Latency applied on route $reason. bluetooth=$bluetoothOutputActive latencyMs=$nextLatencyMs"
            )
            captureConfig = captureConfig.copy(latencyMs = nextLatencyMs)
            if (usesMatrixOutputThread()) {
                clearPendingMatrixFrames(clearLatest = false)
            } else {
                pendingLevelFrames.clear()
                mainHandler.removeCallbacks(latencyDrainRunnable)
            }
        }
        CaptureUiStore.update {
            it.copy(
                latencyMs = latencyMs,
                defaultOutputLatencyMs = resolved.defaultOutputLatencyMs,
                bluetoothLatencyMs = resolved.bluetoothLatencyMs,
                latencyAutoSwitchEnabled = resolved.latencyAutoSwitchEnabled,
                isBluetoothOutputActive = bluetoothOutputActive
            )
        }
    }

    private fun visualizerStartMaxAttempts(): Int {
        return CaptureRetryPolicy.maxAttempts(
            bluetoothOutputActive = AudioRouteDiagnostics.isBluetoothOutputLikelyConnected(this),
            musicActive = AudioRouteDiagnostics.isMusicActive(this)
        )
    }

    private fun visualizerRetryDelayMs(attempt: Int): Long {
        return CaptureRetryPolicy.retryDelayMs(
            attempt = attempt,
            bluetoothOutputActive = AudioRouteDiagnostics.isBluetoothOutputLikelyConnected(this),
            musicActive = AudioRouteDiagnostics.isMusicActive(this)
        )
    }

    private fun visualizerRouteRestartSuppressionMs(): Long {
        return CaptureRetryPolicy.routeRestartSuppressionMs(
            bluetoothOutputActive = AudioRouteDiagnostics.isBluetoothOutputLikelyConnected(this),
            musicActive = AudioRouteDiagnostics.isMusicActive(this)
        )
    }

    private fun safeStopForeground() {
        notificationController.stopForegroundSafely()
    }

    private fun startServiceNotification(label: String, mediaProjection: Boolean = false) {
        notificationController.startForeground(label, mediaProjection)
    }
}
