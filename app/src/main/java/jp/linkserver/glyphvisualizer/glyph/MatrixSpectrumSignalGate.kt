package jp.linkserver.glyphvisualizer.glyph

import kotlin.math.sqrt

/** Uses absolute, pre-AGC signal values, never the per-frame normalized spectrum shape. */
internal class MatrixSpectrumSignalGate {
    companion object {
        const val RELEASE_MS = 120L
        const val CLOSE_RMS = 0.00004f
        const val OPEN_RMS = 0.00006f
        const val CLOSE_PEAK = 0.003f
        const val OPEN_PEAK = 0.0045f
    }
    var quiet = true
        private set
    var holdGainIncrease = true
        private set
    private var quietSince: Long? = null
    private var lastNow = Long.MIN_VALUE

    fun update(rawPeak: Float, waveform: FloatArray?, nowMs: Long) {
        if (nowMs < lastNow) reset()
        lastNow = nowMs
        val signal = rawPeak > (if (quiet) OPEN_PEAK else CLOSE_PEAK) ||
            hasWaveformSignal(waveform)
        holdGainIncrease = !signal
        if (signal) {
            quiet = false
            quietSince = null
        } else {
            val since = quietSince ?: nowMs.also { quietSince = it }
            if (nowMs - since >= RELEASE_MS) quiet = true
        }
    }

    private fun hasWaveformSignal(samples: FloatArray?): Boolean {
        if (samples == null || samples.isEmpty()) return false
        var squares = 0.0
        for (sample in samples) squares += sample.toDouble() * sample
        return sqrt(squares / samples.size).toFloat() > (if (quiet) OPEN_RMS else CLOSE_RMS)
    }

    fun reset() {
        quiet = true
        holdGainIncrease = true
        quietSince = null
        lastNow = Long.MIN_VALUE
    }
}
