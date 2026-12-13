package jp.linkserver.glyphvisualizer.audio

import jp.linkserver.glyphvisualizer.glyph.MatrixSpectrumSignalGate
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class SpectrumAnalyzerTest {
    @Test
    fun fftMatchesWindowedDftForRealSignalsAndEveryTransformSize() {
        val random = Random(72)
        for (n in listOf(64, 128, 256)) {
            val rate = if (n == 128) 8_820 else 44_100
            val signals = listOf(
                FloatArray(n),
                FloatArray(n) { 0.7f },
                FloatArray(n) { if (it % 2 == 0) 1f else -1f },
                FloatArray(n) { if (it == n / 3) 1f else 0f },
                FloatArray(n) { if (it == 0 || it == n - 1) 1f else 0f },
                FloatArray(n) { (sin(2 * PI * it * 5 / n) * 1e-10).toFloat() },
                FloatArray(n) { sin(2 * PI * it * 7 / n).toFloat() },
                FloatArray(n) { random.nextFloat() * 2f - 1f },
                FloatArray(n) { (sin(2 * PI * it * 1.4 / n) + 0.3 * cos(2 * PI * it * 12 / n)).toFloat() },
                FloatArray(n + 13) {
                    val t = it.toDouble() / rate
                    (0.4 * exp(-16 * t) * sin(2 * PI * 82.4 * t) + 0.26 * sin(2 * PI * 329.6 * t) +
                        0.14 * sin(2 * PI * 493.9 * t) + 0.05 * random.nextFloat()).toFloat()
                }
            )
            for (samples in signals) compareWithDft(samples, rate, 25)
        }
    }

    @Test
    fun layoutUsesInclusiveBinsAndStrictFrequencyOverlapAcrossParameterChanges() {
        val samples = FloatArray(513) { sin(2 * PI * 3 * it / 256).toFloat() }
        for (rate in listOf(8_000, 9_600, 48_000, 8_000)) {
            for (bands in listOf(1, 7, 25, 64)) {
                compareWithDft(samples, rate, bands, 10f, 120f, 60f)
                compareWithDft(samples, rate, bands, 40f, 0f, 40f)
                compareWithDft(samples, rate, bands, 40f, 40f, 120f)
                compareWithDft(samples, rate, bands, 75f, 150f, 200f)
            }
        }
        compareWithDft(samples, 2_560, 5, 40f, 80f, 160f)
    }

    @Test
    fun nearGateThresholdsTheSameSignalOpensAndClosesTheMatrix() {
        val referenceGate = MatrixSpectrumSignalGate()
        val actualGate = MatrixSpectrumSignalGate()
        val tone = FloatArray(256) { sin(2 * PI * it * 2 / 256).toFloat() }
        val raw = reference(tone, 8_820, 25, 40f, 60f, 120f).rawPeak
        val thresholds = listOf(MatrixSpectrumSignalGate.OPEN_PEAK, MatrixSpectrumSignalGate.CLOSE_PEAK)
        var time = 0L
        for (threshold in thresholds) {
            for (target in listOf(Math.nextUp(threshold), threshold, Math.nextDown(threshold))) {
                val gain = (target / raw) * (target / raw)
                val input = FloatArray(tone.size) { tone[it] * gain }
                val expected = reference(input, 8_820, 25, 40f, 60f, 120f)
                val actual = SpectrumAnalyzer.analyzeLogBands(input, 8_820, 25)
                assertEquals(expected.rawPeak > threshold, actual.rawPeak > threshold)
                assertEquals(expected.rawPeak < 0.003f, actual.rawPeak < 0.003f)
                repeat(2) {
                    time += MatrixSpectrumSignalGate.RELEASE_MS
                    referenceGate.update(expected.rawPeak, null, time)
                    actualGate.update(actual.rawPeak, null, time)
                    assertEquals(referenceGate.quiet, actualGate.quiet)
                    assertEquals(referenceGate.holdGainIncrease, actualGate.holdGainIncrease)
                }
            }
        }
    }

    @Test
    fun partialReadsAndDecimationIgnoreTheUnusedTailAndKeepPublishedResults() {
        val processor = SpectrumAnalysisProcessor()
        val buffer = FloatArray(2_048) { if (it < 1_024) sin(it * 0.038).toFloat() else Float.NaN }
        val published = processor.analyze(buffer, 8_820, true, 100L, sampleCount = 1_024, sampleStride = 5)
        val expected = FloatArray(1_024 / 5) { buffer[it * 5] }
        val saved = published.bands.copyOf()
        assertArrayEquals(SpectrumAnalyzer.computeLogBands(expected, 8_820, 25), saved, 0f)
        buffer.fill(0f, 0, 63)
        assertSame(published, processor.analyze(buffer, 8_820, true, 132L, sampleCount = 63))
        val silence = processor.analyze(buffer, 8_820, true, 133L, sampleCount = 63)
        assertArrayEquals(FloatArray(25), silence.bands, 0f)
        for (count in listOf(64, 127, 128, 255, 256, 300, 1_024)) {
            val next = processor.analyze(buffer, 44_100, false, 134L, sampleCount = count)
            assertNotSame(published.bands, next.bands)
            assertArrayEquals(SpectrumAnalyzer.computeLogBands(buffer.copyOf(count), 44_100, 25), next.bands, 0f)
        }
        assertArrayEquals(saved, published.bands, 0f)
    }

    @Test
    fun workersCanAnalyzeDifferentWindowsConcurrently() {
        val workers = Executors.newFixedThreadPool(3)
        try {
            val tasks = listOf(64, 128, 256).map { n ->
                val input = FloatArray(n) { cos(it * 0.07).toFloat() }
                val expected = SpectrumAnalyzer.computeLogBands(input, 48_000, n / 4)
                workers.submit {
                    repeat(200) {
                        assertArrayEquals(expected, SpectrumAnalyzer.computeLogBands(input, 48_000, n / 4), 0f)
                    }
                }
            }
            tasks.forEach { it.get() }
        } finally {
            workers.shutdownNow()
        }
    }

    private fun compareWithDft(
        samples: FloatArray, rate: Int, count: Int, min: Float = 40f, low: Float = 60f, high: Float = 120f
    ) {
        val expected = reference(samples, rate, count, min, low, high)
        val actual = SpectrumAnalyzer.analyzeLogBands(samples, rate, count, min, low, high)
        assertArrayEquals(expected.bands, actual.bands, 1e-6f)
        assertEquals(expected.rawPeak, actual.rawPeak, 1e-7f)
        assertEquals(expected.rangePeak, actual.rangePeak, 1e-7f)
        assertEquals(expected.normalizedRangePeak, actual.normalizedRangePeak, 1e-6f)
        for (i in actual.bands.indices) {
            assertEquals((expected.bands[i] * 255).roundToInt(), (actual.bands[i] * 255).roundToInt())
            assertEquals(expected.bands[i] >= 0.5f, actual.bands[i] >= 0.5f)
        }
    }

    // Independent direct transform and band accumulation, following the original DFT.
    private fun reference(
        samples: FloatArray, rate: Int, count: Int, min: Float, low: Float, high: Float
    ): SpectrumAnalyzer.AnalysisResult {
        val n = Integer.highestOneBit(minOf(256, samples.size))
        val x = DoubleArray(n) { samples[samples.size - n + it] * (0.5 - 0.5 * cos(2 * PI * it / (n - 1))) }
        val magnitudes = FloatArray(n / 2)
        for (k in 1 until n / 2) {
            var re = 0.0
            var im = 0.0
            for (i in x.indices) {
                val phase = 2 * PI * k * i / n
                re += x[i] * cos(phase)
                im -= x[i] * sin(phase)
            }
            magnitudes[k] = (sqrt(re * re + im * im) / n).toFloat()
        }
        val start = min.coerceAtLeast(20f)
        val end = maxOf(rate / 2f, start + 1f)
        val ratio = maxOf(1.0001f, end / start)
        var rangePeak = 0f
        val bands = FloatArray(count) { i ->
            val f0 = start * ratio.pow(i / count.toFloat())
            val f1 = start * ratio.pow((i + 1f) / count.toFloat())
            val from = (f0 / rate * n).toInt().coerceIn(1, magnitudes.lastIndex)
            val to = (f1 / rate * n).toInt().coerceIn(from, magnitudes.lastIndex)
            var sum = 0f
            for (k in from..to) sum += magnitudes[k]
            val value = sqrt(sum / (to - from + 1))
            if (f1 > maxOf(start, minOf(low, high)) && f0 < minOf(end, maxOf(low, high))) {
                rangePeak = maxOf(rangePeak, value)
            }
            value
        }
        val peak = bands.max()
        if (peak > 0f) for (i in bands.indices) bands[i] /= peak
        return SpectrumAnalyzer.AnalysisResult(
            bands, peak.coerceAtMost(1f), if (peak > 0f) rangePeak / peak else 0f, rangePeak.coerceAtMost(1f)
        )
    }
}
