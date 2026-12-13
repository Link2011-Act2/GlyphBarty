package jp.linkserver.glyphvisualizer.audio

/** Published arrays are snapshots. Capture workers must never reuse them as scratch buffers. */
data class AudioAnalysisFrame(
    val level: Float,
    val peak: Float,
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

/** Keep the scalar arguments primitive on the audio-to-render path. */
fun interface AudioLevelCallback {
    operator fun invoke(
        level: Float,
        peak: Float,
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
    )
}

internal fun AudioAnalysisFrame.deliverTo(callback: AudioLevelCallback) {
    callback(
        level,
        peak,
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
}
