package jp.linkserver.glyphvisualizer.audio

import kotlin.math.PI
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveformSamplerSessionTest {
    @After
    fun resetGlobalSettingFacade() {
        WaveformSampler.setAutoTimeAxisEnabled(false)
    }

    @Test
    fun captureSessions_doNotShareWaveformHistory() {
        WaveformSampler.setAutoTimeAxisEnabled(true)
        val first = WaveformSampler.createCaptureSession()
        first.mono.downsample(FloatArray(200) { 1f })

        val second = WaveformSampler.createCaptureSession()
        val secondResult = second.mono.downsample(FloatArray(12))

        assertArrayEquals(FloatArray(25), secondResult, 0f)
        first.close()
        second.close()
    }

    @Test
    fun monoLeftAndRightChannels_keepIndependentHistory() {
        WaveformSampler.setAutoTimeAxisEnabled(true)
        val capture = WaveformSampler.createCaptureSession()
        capture.mono.downsample(FloatArray(200) { 1f })

        val monoWithHistory = capture.mono.downsample(FloatArray(12))
        val leftWithoutHistory = capture.left.downsample(FloatArray(12))
        val rightWithoutHistory = capture.right.downsample(FloatArray(12))

        assertTrue(monoWithHistory.any { it != 0f })
        assertArrayEquals(FloatArray(25), leftWithoutHistory, 0f)
        assertArrayEquals(FloatArray(25), rightWithoutHistory, 0f)
        assertFalse(monoWithHistory.contentEquals(leftWithoutHistory))
        capture.close()
    }

    @Test
    fun fixedTimeAxis_keepsThePreviousStatelessOutput() {
        val samples = floatArrayOf(
            -0.1f, 0.2f, 0.3f, -0.8f, 0.4f, 0.9f, -0.2f, -0.5f,
            0.7f, 0.1f, -0.4f, 0.6f, -0.3f, 0.2f, -0.9f, 0.8f
        )
        val session = WaveformSamplerSession(autoTimeAxisEnabledProvider = { false })

        val actual = session.downsample(samples, targetCount = 7)
        val expected = legacyFixedDownsample(samples, targetCount = 7)

        assertArrayEquals(expected, actual, 0f)
    }

    @Test
    fun inactiveCaptureSession_cannotOverwriteTheCurrentTimeAxisReadout() {
        WaveformSampler.setAutoTimeAxisEnabled(true)
        val first = WaveformSampler.createCaptureSession()
        first.right.downsample(sineWave(period = 12, sampleCount = 400))
        val firstMultiplier = WaveformSampler.currentAutoTimeAxisMultiplier()

        val second = WaveformSampler.createCaptureSession()
        second.right.downsample(sineWave(period = 80, sampleCount = 400))
        val secondMultiplier = WaveformSampler.currentAutoTimeAxisMultiplier()
        first.right.downsample(sineWave(period = 12, sampleCount = 400))

        assertNotEquals(firstMultiplier, secondMultiplier)
        assertEquals(secondMultiplier, WaveformSampler.currentAutoTimeAxisMultiplier(), 0f)
        first.close()
        second.close()
    }

    @Test
    fun automaticHistoryWrapsAtCapacityWithoutReadingUnusedOrOverwrittenData() {
        var enabled = true
        val session = WaveformSamplerSession({ enabled })
        val buffer = FloatArray(9_100)
        var history = FloatArray(0)
        var offset = 0
        for (count in listOf(8_100, 135, 37, 8_192, 17, 9_000, 7)) {
            buffer.fill(Float.NaN)
            for (i in 0 until count) buffer[i] = ((offset + i) % 193) / 193f
            offset += count
            history = (history + buffer.copyOf(count)).takeLast(8_192).toFloatArray()
            val expected = legacyFixedDownsample(history.copyOfRange(history.size - 175, history.size), 25)
            val actual = session.downsample(buffer, sampleCount = count)
            assertArrayEquals(expected, actual, 0f)
        }
        enabled = false
        session.downsample(buffer, sampleCount = 7)
        enabled = true
        assertArrayEquals(FloatArray(25), session.downsample(FloatArray(3)), 0f)
    }

    @Test
    fun lastFourValidPeriodsAndMostRecentCrossingSurviveWraparound() {
        var multiplier = 0f
        val session = WaveformSamplerSession({ true }) { multiplier = it }
        session.downsample(FloatArray(8_180))
        val samples = FloatArray(320) { -0.25f }
        // The 3-sample gap is not a valid period but still separates its neighbours.
        for (index in listOf(4, 44, 74, 94, 97, 127, 167, 217)) samples[index] = 0.75f
        val result = session.downsample(samples)
        val estimated = (((20 + 30 + 40 + 50) / 4f) * 2.2f).toInt()
        val length = (175f + (estimated - 175f) * 0.28f).toInt()
        assertEquals(length / 175f, multiplier, 0f)
        // The latest crossing at or before 320 - length is at 167.
        assertEquals(0.75f, result.first(), 0f)
        assertEquals(0.75f, result[8], 0f)
        assertEquals(2, result.count { it > 0f })
    }

    @Test
    fun firstCrossingAfterSilenceCanStraddleTwoReads() {
        var multiplier = 0f
        val session = WaveformSamplerSession({ true }) { multiplier = it }
        session.downsample(FloatArray(8_192))
        session.downsample(floatArrayOf(-0.5f))
        val samples = FloatArray(220) { -0.5f }
        samples[0] = 0.8f
        samples[40] = 0.8f
        val result = session.downsample(samples)
        val length = (175f + (40f * 2.2f - 175f) * 0.28f).toInt()
        assertEquals(length / 175f, multiplier, 0f)
        assertEquals(0.8f, result.first(), 0f)
        assertArrayEquals(FloatArray(25), session.downsample(FloatArray(9_000)), 0f)
    }

    @Test
    fun exactSizeReturnsAnOwnedCopyWithoutAdvancingHistory() {
        val session = WaveformSamplerSession({ true })
        val buffer = FloatArray(200) { 0.6f }
        val result = session.downsample(buffer, sampleCount = 25)
        buffer.fill(0f)
        assertArrayEquals(FloatArray(25) { 0.6f }, result, 0f)
        assertArrayEquals(FloatArray(25), session.downsample(buffer, sampleCount = 4), 0f)
    }

    private fun legacyFixedDownsample(samples: FloatArray, targetCount: Int): FloatArray {
        val displayLength = targetCount * 7
        val sourceLength = displayLength.coerceAtMost(samples.size).coerceAtLeast(1)
        val searchEnd = (samples.size - 1).coerceAtMost(samples.size / 2)
        var sourceStart = 0
        for (index in 1..searchEnd) {
            if (samples[index - 1] < 0f && samples[index] >= 0f) {
                sourceStart = index
                break
            }
        }
        return FloatArray(targetCount) { index ->
            val start = (sourceStart + ((index.toFloat() / targetCount) * sourceLength).toInt())
                .coerceIn(sourceStart, samples.lastIndex)
            val end = (
                sourceStart +
                    ((((index + 1f) / targetCount) * sourceLength).toInt() - 1)
                ).coerceIn(start, samples.lastIndex)
            var peak = 0f
            var signedPeak = 0f
            for (sampleIndex in start..end) {
                val sample = samples[sampleIndex].coerceIn(-1f, 1f)
                val amplitude = kotlin.math.abs(sample)
                if (amplitude >= peak) {
                    peak = amplitude
                    signedPeak = sample
                }
            }
            signedPeak
        }
    }

    private fun sineWave(period: Int, sampleCount: Int): FloatArray =
        FloatArray(sampleCount) { index ->
            sin((2.0 * PI * index) / period).toFloat()
        }
}
