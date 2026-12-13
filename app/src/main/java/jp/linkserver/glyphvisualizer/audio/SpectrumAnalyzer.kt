package jp.linkserver.glyphvisualizer.audio

import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

object SpectrumAnalyzer {
    data class AnalysisResult(
        val bands: FloatArray,
        val rawPeak: Float,
        val normalizedRangePeak: Float,
        val rangePeak: Float
    )

    fun computeLogBands(
        samples: FloatArray,
        sampleRateHz: Int,
        bandCount: Int,
        minFreqHz: Float = 40f
    ): FloatArray {
        return analyzeLogBands(samples, sampleRateHz, bandCount, minFreqHz).bands
    }

    fun analyzeLogBands(
        samples: FloatArray,
        sampleRateHz: Int,
        bandCount: Int,
        minFreqHz: Float = 40f,
        rangeLowHz: Float = 60f,
        rangeHighHz: Float = 120f,
        sampleCount: Int = samples.size,
        sampleStride: Int = 1
    ): AnalysisResult {
        require(sampleCount in 0..samples.size && sampleStride > 0)
        // Decimation used to copy exactly floor(count / stride) samples, then take the last n.
        val count = sampleCount / sampleStride
        val bands = FloatArray(bandCount.coerceAtLeast(0))
        if (count < 64 || bandCount <= 0 || sampleRateHz <= 0) {
            return AnalysisResult(bands, 0f, 0f, 0f)
        }
        val plan = when {
            count >= 256 -> fft256
            count >= 128 -> fft128
            else -> fft64
        }
        val work = workspace.get()!!
        if (!plan.transform(samples, (count - plan.n) * sampleStride, sampleStride, work)) {
            return AnalysisResult(bands, 0f, 0f, 0f)
        }

        val layout = work.layout?.takeIf {
            it.n == plan.n && it.sampleRateHz == sampleRateHz && it.bandCount == bandCount &&
                it.minFreqHz == minFreqHz && it.rangeLowHz == rangeLowHz && it.rangeHighHz == rangeHighHz
        } ?: BandLayout(plan.n, sampleRateHz, bandCount, minFreqHz, rangeLowHz, rangeHighHz).also {
            // Do not retain arbitrarily large layouts supplied by one-off callers.
            if (bandCount <= MAX_SIZE) work.layout = it
        }
        var maxBand = 0f
        var rangePeak = 0f
        for (band in bands.indices) {
            val first = layout.bins[band]
            val last = layout.bins[band + 1]
            // Adjacent bass bands often cover the very same single bin.
            val value = if (first == last && band > 0 && layout.bins[band - 1] == first) {
                bands[band - 1]
            } else {
                var sum = 0f
                for (k in first..last) sum += work.magnitudes[k]
                sqrt((sum / (last - first + 1)).coerceAtLeast(0f))
            }
            bands[band] = value
            if (value > maxBand) maxBand = value
            if (layout.inRange[band] && value > rangePeak) rangePeak = value
        }
        if (maxBand > 0f) {
            for (i in bands.indices) bands[i] = (bands[i] / maxBand).coerceIn(0f, 1f)
        }
        return AnalysisResult(
            bands = bands,
            rawPeak = maxBand.coerceIn(0f, 1f),
            normalizedRangePeak = if (maxBand > 0f) (rangePeak / maxBand).coerceIn(0f, 1f) else 0f,
            rangePeak = rangePeak.coerceIn(0f, 1f)
        )
    }

    private const val MAX_SIZE = 256
    private val fft64 = FftPlan(64)
    private val fft128 = FftPlan(128)
    private val fft256 = FftPlan(MAX_SIZE)

    // Capture workers can overlap during a restart. Only read-only tables are shared.
    // Results (including bands) always own their storage and may outlive the worker.
    private val workspace = ThreadLocal.withInitial { Workspace() }

    private class Workspace {
        val real = DoubleArray(MAX_SIZE)
        val imaginary = DoubleArray(MAX_SIZE)
        val magnitudes = FloatArray(MAX_SIZE / 2)
        var layout: BandLayout? = null
    }

    private class BandLayout(
        val n: Int,
        val sampleRateHz: Int,
        val bandCount: Int,
        val minFreqHz: Float,
        val rangeLowHz: Float,
        val rangeHighHz: Float
    ) {
        val bins = IntArray(bandCount + 1)
        val inRange = BooleanArray(bandCount)

        init {
            val safeMin = minFreqHz.coerceAtLeast(20f)
            val safeMax = (sampleRateHz / 2f).coerceAtLeast(safeMin + 1f)
            val ratio = (safeMax / safeMin).coerceAtLeast(1.0001f)
            val targetLow = minOf(rangeLowHz, rangeHighHz).coerceAtLeast(safeMin)
            val targetHigh = maxOf(rangeLowHz, rangeHighHz).coerceAtMost(safeMax)
            var previous = safeMin
            for (i in bins.indices) {
                val frequency = safeMin * ratio.pow(i / bandCount.toFloat())
                bins[i] = ((frequency / sampleRateHz) * n).toInt().coerceIn(1, n / 2 - 1)
                if (i > 0) inRange[i - 1] = frequency > targetLow && previous < targetHigh
                previous = frequency
            }
        }
    }

    private class FftPlan(val n: Int) {
        private val window = DoubleArray(n) { 0.5 - 0.5 * cos(2.0 * Math.PI * it / (n - 1)) }
        private val reversed = IntArray(n) { Integer.reverse(it) ushr (32 - Integer.numberOfTrailingZeros(n)) }
        private val cosine = DoubleArray(n / 2) { cos(2.0 * Math.PI * it / n) }
        private val negativeSine = DoubleArray(n / 2) { -sin(2.0 * Math.PI * it / n) }

        /** In-place radix-2 FFT. Exact silence needs no transform or normalization. */
        fun transform(samples: FloatArray, start: Int, stride: Int, work: Workspace): Boolean {
            val real = work.real
            val imaginary = work.imaginary
            var hasSignal = false
            for (i in 0 until n) {
                val sample = samples[start + i * stride]
                if (sample != 0f) hasSignal = true
                real[reversed[i]] = sample * window[i]
            }
            if (!hasSignal) return false
            imaginary.fill(0.0, 0, n)
            var half = 1
            while (half < n) {
                val step = n / (half * 2)
                var base = 0
                while (base < n) {
                    var phase = 0
                    for (a in base until base + half) {
                        val b = a + half
                        val c = cosine[phase]
                        val s = negativeSine[phase]
                        val re = real[b] * c - imaginary[b] * s
                        val im = real[b] * s + imaginary[b] * c
                        real[b] = real[a] - re
                        imaginary[b] = imaginary[a] - im
                        real[a] += re
                        imaginary[a] += im
                        phase += step
                    }
                    base += half * 2
                }
                half *= 2
            }
            // Keep the old DFT scale, excluding DC and Nyquist. The first bin is k=1.
            for (k in 1 until n / 2) {
                val re = real[k]
                val im = imaginary[k]
                work.magnitudes[k] = (sqrt(re * re + im * im) / n).toFloat()
            }
            return true
        }
    }
}
