package jp.linkserver.glyphvisualizer.audio

import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class PcmAnalyzerTest {
    @Test
    fun stereoKeepsChannelEnergyWhenOppositePhasesCancelAndIgnoresAnOddTail() {
        val input = shortArrayOf(32767, -32767, -16384, 16384, 32767)
        val analyzer = PcmAnalyzer(input.size, 2)
        val levels = checkNotNull(analyzer.analyze(input, input.size))
        val amplitude = 16384f / 32767f
        assertEquals(2, levels.frameCount)
        assertEquals(0f, levels.baseLevel, 0f)
        assertEquals(0f, levels.lowEnergy, 0f)
        assertEquals(0f, levels.highEnergy, 0f)
        assertEquals(sqrt((1.0 + amplitude * amplitude) / 2).toFloat(), levels.leftLevel, 0f)
        assertEquals(levels.leftLevel, levels.rightLevel, 0f)
        assertArrayEquals(floatArrayOf(1f, -amplitude), analyzer.leftSamples, 0f)
        assertArrayEquals(floatArrayOf(-1f, amplitude), analyzer.rightSamples, 0f)
        assertArrayEquals(FloatArray(2), analyzer.monoSamples, 0f)
        assertNull(analyzer.analyze(input, 1))
        assertNull(analyzer.analyze(input, 0))
    }

    @Test
    fun monoMatchesTheOriginalPcmEnvelopeInputsIncludingNegativeFullScale() {
        val input = shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE, -20, 1200, 0)
        val analyzer = PcmAnalyzer(input.size, 1)
        val levels = checkNotNull(analyzer.analyze(input, input.size))
        val mono = FloatArray(input.size) { input[it] / 32767f }
        var previous = 0f
        var state = 0f
        var low = 0f
        var high = 0f
        var sum = 0.0
        for (sample in mono) {
            sum += sample * sample
            state += (sample - state) * 0.055f
            low += abs(state)
            high += abs(sample - previous)
            previous = sample
        }
        val rms = sqrt(sum / mono.size).toFloat()
        val expected = rms * 0.52f + mono.maxOf { abs(it) } * 0.22f +
            low / mono.size * 0.16f + high / mono.size * 0.10f
        assertEquals(expected, levels.baseLevel, 0f)
        assertEquals(rms, levels.leftLevel, 0f)
        assertEquals(rms, levels.rightLevel, 0f)
        assertArrayEquals(mono, analyzer.monoSamples, 0f)
        assertSame(analyzer.monoSamples, analyzer.leftSamples)
        assertSame(analyzer.monoSamples, analyzer.rightSamples)
        val clipped = checkNotNull(analyzer.analyze(input, 1))
        assertEquals(1f, clipped.leftLevel, 0f)
    }

    @Test
    fun shorterReadsDoNotIncludeOldSamplesOrModifyDeliveredWaveforms() {
        val analyzer = PcmAnalyzer(2048, 2)
        val buffer = ShortArray(2048) { if (it % 2 == 0) 18000 else 22000 }
        val scratch = analyzer.monoSamples
        val session = WaveformSamplerSession({ false })
        val loud = checkNotNull(analyzer.analyze(buffer, buffer.size))
        val published = session.downsample(scratch, sampleCount = loud.frameCount)
        val saved = published.copyOf()
        buffer.fill(0, 0, 512)
        for (count in listOf(50, 128, 256, 512)) {
            val current = checkNotNull(analyzer.analyze(buffer, count))
            assertSame(scratch, analyzer.monoSamples)
            assertEquals(0f, current.baseLevel, 0f)
            val waveform = session.downsample(scratch, sampleCount = current.frameCount)
            assertNotSame(scratch, waveform)
            assertArrayEquals(FloatArray(25), waveform, 0f)
            val spectrum = SpectrumAnalyzer.analyzeLogBands(scratch, 44_100, 25, sampleCount = current.frameCount)
            assertArrayEquals(FloatArray(25), spectrum.bands, 0f)
        }
        assertArrayEquals(saved, published, 0f)
    }
}
