package jp.linkserver.glyphvisualizer.ui

import jp.linkserver.glyphvisualizer.glyph.GlyphDeviceProfile
import jp.linkserver.glyphvisualizer.glyph.GlyphPatternRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class MeterModelTest {
    private fun center(
        level: Float,
        reverse: Boolean = false,
        binary: Boolean = false
    ) = buildUiMeterModel(
        level, 0, GlyphPatternRegistry.P2_C1_CENTER, GlyphDeviceProfile.PHONE2,
        binary, true, false, reverse
    )

    private fun UiMeterModel.levels() = FloatArray(segmentCount, ::levelAt)

    @Test fun evenCenterSupportsFractionalEdgesReverseAndBinary() {
        val normal = center(0.3125f)
        assertEquals(6, normal.activeSegments)
        assertArrayEquals(
            floatArrayOf(0f, 0f, 0f, 0f, 0f, .5f, 1f, 1f, 1f, 1f, .5f, 0f, 0f, 0f, 0f, 0f),
            normal.levels(), 0f
        )
        val reversed = center(0.3125f, reverse = true)
        assertArrayEquals(
            floatArrayOf(1f, 1f, .5f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, .5f, 1f, 1f),
            reversed.levels(), 0f
        )
        val binary = center(0.3125f, binary = true)
        assertEquals(4, binary.activeSegments)
        assertEquals(0f, binary.levelAt(5), 0f)
        assertEquals(1f, binary.levelAt(6), 0f)
        assertEquals(0f, binary.levelAt(16), 0f)
    }

    @Test fun recordingLightAndSmallMatrixUseOneCenter() {
        val phone = buildUiMeterModel(
            0.375f, 0, GlyphPatternRegistry.P4A_CENTER, GlyphDeviceProfile.PHONE4A,
            false, true, true, false
        )
        assertArrayEquals(floatArrayOf(0f, 0f, .5f, 1f, .5f, 0f, 0f), phone.levels(), 0f)
        val matrix = buildUiMeterModel(
            0.5f, 0, GlyphPatternRegistry.P3_MATRIX_CIRCLE, GlyphDeviceProfile.PHONE4A_PRO_MATRIX,
            false, true, false, true
        )
        assertArrayEquals(
            floatArrayOf(1f, 1f, 1f, .5f, 0f, 0f, 0f, 0f, 0f, .5f, 1f, 1f, 1f),
            matrix.levels(), 0f
        )
        assertEquals(8, matrix.activeSegments)
    }

    @Test fun tinyLinearEdgesRemainVisibleBelowCountThresholdAndLegacyUsesItsOwnCount() {
        fun model(preview: Boolean) = buildUiMeterModel(
            0.00005f, 7, GlyphPatternRegistry.P2_C1_LINEAR, GlyphDeviceProfile.PHONE2,
            false, preview, false, true
        )
        assertEquals(0.0008f, model(true).levelAt(0), 0f)
        assertEquals(0, model(true).activeSegments)
        assertEquals(0f, center(0.00005f).levelAt(8), 0f)
        assertEquals(7, model(false).activeSegments)
        assertEquals(1f, model(false).levelAt(6), 0f)
        assertEquals(0f, model(false).levelAt(7), 0f)
    }

    @Test fun nativeSpectrumResizesAndClearsPrivateOutputWithoutMutatingPublishedInput() {
        fun normalize(input: FloatArray, output: FloatArray) = normalizedSpectrumMeterBands(
            input, GlyphPatternRegistry.P3_MATRIX_SPECTRUM,
            GlyphDeviceProfile.PHONE4A_PRO_MATRIX, false, output
        )
        val input = floatArrayOf(-1f, 2f)
        val result = normalize(input, FloatArray(25))
        assertEquals(13, result.size)
        assertEquals(0f, result.first(), 0f)
        assertEquals(.5f, result[6], 0f)
        assertEquals(1f, result.last(), 0f)
        assertArrayEquals(floatArrayOf(-1f, 2f), input, 0f)
        assertNotSame(result, normalize(result, result))
        assertSame(result, normalize(floatArrayOf(), result))
        assertArrayEquals(FloatArray(13), result, 0f)
    }
}
