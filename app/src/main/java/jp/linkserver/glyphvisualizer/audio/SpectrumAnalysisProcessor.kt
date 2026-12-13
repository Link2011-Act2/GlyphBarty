package jp.linkserver.glyphvisualizer.audio

internal class SpectrumAnalysisProcessor(
    private val refreshIntervalMs: Long = 33L,
    private val bandCount: Int = 25
) {
    private var lastAnalysis = SpectrumAnalyzer.AnalysisResult(
        bands = FloatArray(bandCount),
        rawPeak = 0f,
        normalizedRangePeak = 0f,
        rangePeak = 0f
    )
    private var lastAnalysisAtMs = 0L

    fun analyze(
        samples: FloatArray,
        sampleRateHz: Int,
        performanceOptimizationsEnabled: Boolean,
        nowMs: Long,
        sampleCount: Int = samples.size,
        sampleStride: Int = 1
    ): SpectrumAnalyzer.AnalysisResult {
        val shouldRefresh =
            !performanceOptimizationsEnabled ||
                lastAnalysisAtMs <= 0L ||
                (nowMs - lastAnalysisAtMs) >= refreshIntervalMs
        if (!shouldRefresh) return lastAnalysis

        return SpectrumAnalyzer.analyzeLogBands(
            samples = samples,
            sampleRateHz = sampleRateHz,
            bandCount = bandCount,
            sampleCount = sampleCount,
            sampleStride = sampleStride
        ).also {
            lastAnalysis = it
            lastAnalysisAtMs = nowMs
        }
    }
}
