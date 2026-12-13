package jp.linkserver.glyphvisualizer.ui

import jp.linkserver.glyphvisualizer.glyph.GlyphDeviceProfile
import jp.linkserver.glyphvisualizer.glyph.GlyphPatternKind
import jp.linkserver.glyphvisualizer.glyph.GlyphPatternRegistry

internal data class UiMeterModel(
    val segmentCount: Int,
    private val fullSteps: Int,
    private val edgeFraction: Float,
    val usesGlyphBrightnessPreview: Boolean,
    val usesSymmetricCenterLayout: Boolean = false,
    val symmetricSeedCount: Int = 1,
    val centerDirectionReversed: Boolean = false
) {
    val activeSegments: Int
        get() {
            if (!usesSymmetricCenterLayout) return fullSteps + if (edgeFraction > 0.001f) 1 else 0
            var count = 0
            for (index in 0 until segmentCount) {
                if (levelAt(index) > 0.001f) count++
            }
            return count
        }

    fun levelAt(index: Int): Float {
        if (index !in 0 until segmentCount) return 0f
        val step = if (usesSymmetricCenterLayout) {
            // Segments at the same distance from the center light up together.
            val right = segmentCount / 2
            val left = right - (symmetricSeedCount - 1)
            val distance = maxOf(left - index, index - right, 0)
            if (centerDirectionReversed) maxOf(left, segmentCount - 1 - right) - distance else distance
        } else {
            index
        }
        return when {
            step < fullSteps -> 1f
            step == fullSteps -> edgeFraction
            else -> 0f
        }
    }
}

internal const val DEFAULT_SPECTRUM_METER_BANDS = 25

private fun spectrumMeterBandCount(
    glyphMode: String,
    deviceProfile: GlyphDeviceProfile,
    recordingLightIncluded: Boolean
): Int {
    return if (GlyphPatternRegistry.isSpectrum(glyphMode)) {
        GlyphPatternRegistry.uiMeterSegmentCount(
            deviceProfile,
            glyphMode,
            recordingLightIncluded
        ).coerceAtLeast(1)
    } else {
        DEFAULT_SPECTRUM_METER_BANDS
    }
}

internal fun normalizedSpectrumMeterBands(
    source: FloatArray,
    glyphMode: String,
    deviceProfile: GlyphDeviceProfile,
    recordingLightIncluded: Boolean,
    output: FloatArray? = null
): FloatArray {
    val count = spectrumMeterBandCount(glyphMode, deviceProfile, recordingLightIncluded)
    val bands = output?.takeIf { it.size == count && it !== source } ?: FloatArray(count)
    when {
        source.isEmpty() -> bands.fill(0f)
        source.size == count -> {
            for (i in bands.indices) bands[i] = source[i].coerceIn(0f, 1f)
        }
        count == 1 -> bands[0] = source[0].coerceIn(0f, 1f)
        else -> {
            for (i in bands.indices) bands[i] = sampleSpectrumBand(source, i / (count - 1f))
        }
    }
    return bands
}

private fun sampleSpectrumBand(source: FloatArray, position: Float): Float {
    if (source.isEmpty()) return 0f
    if (source.size == 1) return source[0].coerceIn(0f, 1f)
    val scaled = position.coerceIn(0f, 1f) * (source.size - 1)
    val lo = scaled.toInt().coerceIn(0, source.lastIndex)
    val hi = (lo + 1).coerceIn(0, source.lastIndex)
    val fraction = scaled - lo
    return ((source[lo] * (1f - fraction)) + (source[hi] * fraction)).coerceIn(0f, 1f)
}

internal fun buildUiMeterModel(
    level: Float,
    meterSegments: Int,
    glyphMode: String,
    deviceProfile: GlyphDeviceProfile,
    binaryMode: Boolean,
    glyphMeterPreviewEnabled: Boolean,
    recordingLightIncluded: Boolean,
    reverseDirection: Boolean
): UiMeterModel {
    if (!glyphMeterPreviewEnabled) {
        return UiMeterModel(
            segmentCount = 16,
            fullSteps = meterSegments.coerceIn(0, 16),
            edgeFraction = 0f,
            usesGlyphBrightnessPreview = false
        )
    }

    val segmentCount = GlyphPatternRegistry.uiMeterSegmentCount(
        deviceProfile,
        glyphMode,
        recordingLightIncluded
    ).coerceAtLeast(1)
    val kind = GlyphPatternRegistry.kindOf(glyphMode)
    val symmetric = kind == GlyphPatternKind.CENTER || kind == GlyphPatternKind.MATRIX_CIRCLE
    val seedCount = if (kind == GlyphPatternKind.CENTER && segmentCount % 2 == 0) 2 else 1
    val stepCount = if (symmetric) 1 + (segmentCount - seedCount) / 2 else segmentCount
    val steps = level.coerceIn(0f, 1f) * stepCount
    val fullSteps = steps.toInt().coerceIn(0, stepCount)
    val fraction = (steps - fullSteps).coerceIn(0f, 1f)

    return UiMeterModel(
        segmentCount = segmentCount,
        fullSteps = fullSteps,
        edgeFraction = if (!binaryMode && (!symmetric || fraction > 0.001f)) fraction else 0f,
        usesGlyphBrightnessPreview = true,
        usesSymmetricCenterLayout = symmetric,
        symmetricSeedCount = seedCount,
        centerDirectionReversed = symmetric && reverseDirection
    )
}

internal fun symmetricPeakDistanceSteps(segmentCount: Int, seedCount: Int): Float {
    val safeSeedCount = seedCount.coerceIn(1, segmentCount.coerceAtLeast(1))
    val pairCount = ((segmentCount - safeSeedCount).coerceAtLeast(0) / 2).coerceAtLeast(1)
    return if (safeSeedCount == 2) {
        // Even Center layouts first move from the midpoint between the two center segments
        // to the center pair itself, so they need one extra visual step to reach the ends.
        (pairCount + 1).toFloat()
    } else {
        pairCount.toFloat()
    }
}
