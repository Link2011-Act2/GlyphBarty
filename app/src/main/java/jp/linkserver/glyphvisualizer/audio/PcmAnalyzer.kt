package jp.linkserver.glyphvisualizer.audio

import kotlin.math.abs
import kotlin.math.sqrt

/** Scratch samples belong to one capture worker. Only the first frameCount entries are valid. */
internal class PcmAnalyzer(sampleCapacity: Int, private val channelCount: Int) {
    private val stereo = channelCount == 2
    val monoSamples = FloatArray(sampleCapacity / channelCount)
    val leftSamples = if (stereo) FloatArray(monoSamples.size) else monoSamples
    val rightSamples = if (stereo) FloatArray(monoSamples.size) else monoSamples

    data class Levels(
        val frameCount: Int,
        val baseLevel: Float,
        val lowEnergy: Float,
        val highEnergy: Float,
        val leftLevel: Float,
        val rightLevel: Float
    )

    fun analyze(input: ShortArray, read: Int): Levels? {
        val frames = read / channelCount
        if (frames <= 0) return null
        var squareSum = 0.0
        var leftSquareSum = 0.0
        var rightSquareSum = 0.0
        var maxAmplitude = 0f
        var lowAccumulator = 0f
        var highAccumulator = 0f
        var lowState = 0f
        var previous = 0f
        var index = 0
        for (frame in 0 until frames) {
            val left = input[index++].toInt() / Short.MAX_VALUE.toFloat()
            val sample = if (stereo) {
                val right = input[index++].toInt() / Short.MAX_VALUE.toFloat()
                leftSamples[frame] = left
                rightSamples[frame] = right
                leftSquareSum += left * left
                rightSquareSum += right * right
                (left + right) * 0.5f
            } else {
                left
            }
            monoSamples[frame] = sample
            val amplitude = abs(sample)
            squareSum += amplitude * amplitude
            if (amplitude > maxAmplitude) maxAmplitude = amplitude
            lowState += (sample - lowState) * 0.055f
            lowAccumulator += abs(lowState)
            highAccumulator += abs(sample - previous)
            previous = sample
        }
        val rms = sqrt(squareSum / frames).toFloat()
        val lowEnergy = (lowAccumulator / frames).coerceIn(0f, 1f)
        val highEnergy = (highAccumulator / frames).coerceIn(0f, 1f)
        val leftLevel = if (stereo) sqrt(leftSquareSum / frames).toFloat() else rms
        val rightLevel = if (stereo) sqrt(rightSquareSum / frames).toFloat() else rms
        return Levels(
            frameCount = frames,
            baseLevel = rms * 0.52f + maxAmplitude * 0.22f + lowEnergy * 0.16f + highEnergy * 0.10f,
            lowEnergy = lowEnergy,
            highEnergy = highEnergy,
            leftLevel = leftLevel.coerceIn(0f, 1f),
            rightLevel = rightLevel.coerceIn(0f, 1f)
        )
    }
}
