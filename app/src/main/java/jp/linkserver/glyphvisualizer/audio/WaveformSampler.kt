package jp.linkserver.glyphvisualizer.audio

import kotlin.math.abs

class WaveformSamplerSession internal constructor(
    private val autoTimeAxisEnabledProvider: () -> Boolean,
    private val onMultiplierChanged: (Float) -> Unit = {}
) {
    private companion object {
        const val ZERO_CROSS_SYNC_ENABLED = true
        const val FIXED_WINDOW_MULTIPLIER = 7
        const val AUTO_MIN_WINDOW_MULTIPLIER = 2
        const val AUTO_MAX_WINDOW_MULTIPLIER = 160
        const val AUTO_WINDOW_SMOOTHING = 0.28f
        const val AUTO_HISTORY_CAPACITY = 8_192
        const val HISTORY_MASK = AUTO_HISTORY_CAPACITY - 1
    }

    private var autoTimeAxisEnabled = autoTimeAxisEnabledProvider()
    private var smoothedAutoDisplayLength = 0f
    private var waveformHistory = FloatArray(0)
    private var historyStart = 0
    private var historySize = 0
    private var historyHasRisingCrossing = false

    private fun refreshAutoTimeAxisSetting() {
        val enabled = autoTimeAxisEnabledProvider()
        val changed = autoTimeAxisEnabled != enabled
        autoTimeAxisEnabled = enabled
        if (changed) {
            smoothedAutoDisplayLength = 0f
            waveformHistory = FloatArray(0)
            historyStart = 0
            historySize = 0
            historyHasRisingCrossing = false
            onMultiplierChanged(1f)
        }
    }

    fun downsample(samples: FloatArray, targetCount: Int = 25, sampleCount: Int = samples.size): FloatArray {
        require(sampleCount in 0..samples.size)
        refreshAutoTimeAxisSetting()
        if (targetCount <= 0 || sampleCount == 0) return FloatArray(0)
        if (sampleCount == targetCount) return samples.copyOf(sampleCount)
        if (autoTimeAxisEnabled) appendHistory(samples, sampleCount)
        val sourceSize = if (autoTimeAxisEnabled) historySize else sampleCount
        val fixedDisplayLength = fixedDisplayLength(targetCount)
        val displayLength = if (autoTimeAxisEnabled) {
            smoothAutoDisplayLength(
                estimateDisplayLengthForWaveform(targetCount, sampleCount),
                fallback = fixedDisplayLength
            )
        } else {
            fixedDisplayLength
        }
        val currentAutoTimeAxisMultiplier = if (autoTimeAxisEnabled) {
            displayLength / fixedDisplayLength.toFloat()
        } else {
            1f
        }
        onMultiplierChanged(currentAutoTimeAxisMultiplier)
        val sourceLength = displayLength.coerceAtMost(sourceSize).coerceAtLeast(1)
        val sourceStart = if (ZERO_CROSS_SYNC_ENABLED) {
            findDisplayStart(samples, sourceSize, sourceLength)
        } else {
            (sourceSize - sourceLength).coerceAtLeast(0)
        }
        val output = FloatArray(targetCount)
        for (index in 0 until targetCount) {
            val start = (sourceStart + ((index.toFloat() / targetCount) * sourceLength).toInt())
                .coerceIn(sourceStart, sourceSize - 1)
            val end = (sourceStart + ((((index + 1f) / targetCount) * sourceLength).toInt() - 1))
                .coerceIn(start, sourceSize - 1)
            var peak = 0f
            var signedPeak = 0f
            for (sampleIndex in start..end) {
                val raw = if (autoTimeAxisEnabled) historySample(sampleIndex) else samples[sampleIndex]
                val sample = raw.coerceIn(-1f, 1f)
                val amplitude = abs(sample)
                if (amplitude >= peak) {
                    peak = amplitude
                    signedPeak = sample
                }
            }
            output[index] = signedPeak
        }
        return output
    }

    private fun estimateDisplayLengthForWaveform(targetCount: Int, appended: Int): Int {
        // Only the last four valid periods contributed to the original average.
        var periodSum = 0
        var recentPeriodCount = 0
        var nextCrossing = -1
        // When the previous history had no rising edge, only new samples and the
        // boundary with the retained tail can introduce one (common during silence).
        val first = if (historyHasRisingCrossing) 1 else maxOf(1, historySize - appended)
        for (index in historySize - 1 downTo first) {
            if (historySample(index - 1) < 0f && historySample(index) >= 0f) {
                if (nextCrossing >= 0) {
                    val period = nextCrossing - index
                    if (period in 6..(historySize / 2)) {
                        periodSum += period
                        recentPeriodCount += 1
                        if (recentPeriodCount == 4) break
                    }
                }
                nextCrossing = index
            }
        }
        historyHasRisingCrossing = nextCrossing >= 0
        if (recentPeriodCount == 0) {
            return fixedDisplayLength(targetCount)
        }
        val averagePeriod = periodSum.toFloat() / recentPeriodCount
        val cyclesToShow = when {
            averagePeriod < 9f -> 5.4f
            averagePeriod < 16f -> 4.3f
            averagePeriod < 32f -> 3.3f
            averagePeriod < 160f -> 2.2f
            else -> 2.2f
        }
        return (averagePeriod * cyclesToShow)
            .toInt()
            .coerceIn(targetCount * AUTO_MIN_WINDOW_MULTIPLIER, targetCount * AUTO_MAX_WINDOW_MULTIPLIER)
    }

    private fun smoothAutoDisplayLength(estimated: Int, fallback: Int): Int {
        val safeEstimated = if (estimated > 0) estimated.toFloat() else fallback.toFloat()
        smoothedAutoDisplayLength = if (smoothedAutoDisplayLength <= 0f) {
            safeEstimated
        } else {
            smoothedAutoDisplayLength + ((safeEstimated - smoothedAutoDisplayLength) * AUTO_WINDOW_SMOOTHING)
        }
        return smoothedAutoDisplayLength.toInt().coerceAtLeast(1)
    }

    private fun fixedDisplayLength(targetCount: Int): Int {
        return (targetCount * FIXED_WINDOW_MULTIPLIER).coerceAtLeast(targetCount)
    }

    private fun historySample(index: Int): Float =
        waveformHistory[(historyStart + index) and HISTORY_MASK]

    private fun appendHistory(samples: FloatArray, count: Int) {
        if (waveformHistory.isEmpty()) waveformHistory = FloatArray(AUTO_HISTORY_CAPACITY)
        if (count >= AUTO_HISTORY_CAPACITY) {
            samples.copyInto(waveformHistory, 0, count - AUTO_HISTORY_CAPACITY, count)
            historyStart = 0
            historySize = AUTO_HISTORY_CAPACITY
            return
        }
        val write = (historyStart + historySize) and HISTORY_MASK
        val first = minOf(count, AUTO_HISTORY_CAPACITY - write)
        samples.copyInto(waveformHistory, write, 0, first)
        if (first < count) samples.copyInto(waveformHistory, 0, first, count)
        val total = historySize + count
        historySize = minOf(total, AUTO_HISTORY_CAPACITY)
        historyStart = (historyStart + total - historySize) and HISTORY_MASK
    }

    private fun findDisplayStart(samples: FloatArray, sourceSize: Int, sourceLength: Int): Int {
        val defaultStart = sourceSize - sourceLength
        if (!autoTimeAxisEnabled) {
            val searchEnd = (sourceSize - 1).coerceAtMost(sourceSize / 2)
            for (index in 1..searchEnd) {
                if (samples[index - 1] < 0f && samples[index] >= 0f) {
                    return index
                }
            }
            return 0
        }
        if (!historyHasRisingCrossing) return defaultStart
        val searchStart = (defaultStart - sourceLength / 2).coerceAtLeast(1)
        val searchEnd = defaultStart.coerceAtLeast(searchStart).coerceAtMost(sourceSize - 1)
        for (index in searchEnd downTo searchStart) {
            if (historySample(index - 1) < 0f && historySample(index) >= 0f) return index
        }
        return defaultStart
    }
}

class WaveformSamplerCaptureSession internal constructor(
    val mono: WaveformSamplerSession,
    val left: WaveformSamplerSession,
    val right: WaveformSamplerSession,
    private val closeAction: () -> Unit
) : AutoCloseable {
    @Volatile
    private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        closeAction()
    }
}

/** Compatibility facade for the existing setting and UI readout; sample history is session-owned. */
object WaveformSampler {
    private val stateLock = Any()

    @Volatile
    private var autoTimeAxisEnabled = false

    @Volatile
    private var currentAutoTimeAxisMultiplier = 1f

    private var nextCaptureSessionId = 0L
    private var activeCaptureSessionId = 0L

    fun setAutoTimeAxisEnabled(enabled: Boolean) {
        val changed = autoTimeAxisEnabled != enabled
        autoTimeAxisEnabled = enabled
        if (changed) {
            currentAutoTimeAxisMultiplier = 1f
        }
    }

    fun currentAutoTimeAxisMultiplier(): Float = currentAutoTimeAxisMultiplier

    fun createCaptureSession(): WaveformSamplerCaptureSession {
        val captureSessionId = synchronized(stateLock) {
            (++nextCaptureSessionId).also {
                activeCaptureSessionId = it
                currentAutoTimeAxisMultiplier = 1f
            }
        }
        fun createChannel(): WaveformSamplerSession =
            WaveformSamplerSession(
                autoTimeAxisEnabledProvider = { autoTimeAxisEnabled },
                onMultiplierChanged = { multiplier ->
                    publishMultiplier(captureSessionId, multiplier)
                }
            )

        return WaveformSamplerCaptureSession(
            mono = createChannel(),
            left = createChannel(),
            right = createChannel(),
            closeAction = { closeCaptureSession(captureSessionId) }
        )
    }

    private fun publishMultiplier(captureSessionId: Long, multiplier: Float) {
        synchronized(stateLock) {
            if (activeCaptureSessionId == captureSessionId) {
                currentAutoTimeAxisMultiplier = multiplier
            }
        }
    }

    private fun closeCaptureSession(captureSessionId: Long) {
        synchronized(stateLock) {
            if (activeCaptureSessionId == captureSessionId) {
                activeCaptureSessionId = 0L
                currentAutoTimeAxisMultiplier = 1f
            }
        }
    }
}
