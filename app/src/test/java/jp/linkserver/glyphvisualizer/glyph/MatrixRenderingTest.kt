package jp.linkserver.glyphvisualizer.glyph

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MatrixRenderingTest {
    @Test
    fun pixelGammaPreservesRoundingOnBothSidesOfEveryEightBitThreshold() {
        for (gamma in listOf(0.6f, 0.95f, 1f, 1.25f, 1.8f, 2f, 2.6f)) {
            val curve = MatrixPixelBrightness(gamma)
            fun checkLevel(level: Float) {
                val expected = (level.coerceIn(0f, 1f).pow(gamma) * 255).roundToInt()
                assertEquals(expected, curve.color(level))
            }
            for (step in -1..65_537) checkLevel(step / 65_536f)
            for (color in 0 until 255) {
                val boundary = ((color + 0.5) / 255).pow(1.0 / gamma).toFloat()
                checkLevel(Math.nextDown(boundary))
                checkLevel(boundary)
                checkLevel(Math.nextUp(boundary))
            }
        }
    }

    @Test
    fun coordinateTablesPreserveBothMatrixProfilesAndPulseSeeds() {
        for ((profile, length) in listOf(GlyphDeviceProfile.PHONE3_MATRIX to 25, GlyphDeviceProfile.PHONE4A_PRO_MATRIX to 13)) {
            val heights = GlyphMatrixPreviewGeometry.columnHeights(profile, length)
            val polar = RadialSpectrumGeometry(length)
            val center = (length - 1f) / 2f
            for (seed in listOf(0, 987_654_321)) {
                val grid = PulseGridGeometry(heights, seed)
                for (y in 0 until length) for (x in 0 until length) {
                    val index = y * length + x
                    val dx = x - center
                    val dy = y - center
                    val radius = sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                    val angle = ((atan2(dy, dx) + PI).toFloat() / (PI.toFloat() * 2f)).coerceIn(0f, 1f)
                    assertEquals(radius, polar.radii[index], 0f)
                    assertEquals(abs((angle + 0.75f) % 1f - 0.5f) * 2f, polar.bandRatios[index], 0f)
                    val localY = y - (length - heights[x]) / 2
                    if (localY !in 0 until heights[x]) {
                        assertEquals(-1f, grid.bandRatios[index], 0f)
                        continue
                    }
                    val vertical = localY / (heights[x] - 1f)
                    val hash = ((x * 73856093) xor (y * 19349663) xor (length * 83492791) xor seed) and 0x7fffffff
                    val offset = ((hash % 10_000) / 9_999f - 0.5f) * 0.34f
                    val ratio = (radius / center).coerceIn(0f, 1f) * 0.72f + vertical * 0.18f + 0.05f + offset
                    assertEquals(ratio.coerceIn(0f, 1f), grid.bandRatios[index], 0f)
                }
            }
        }
    }

    @Test
    fun movingReelCoordinatesAreRoundedOnlyAfterTranslation() {
        for (length in listOf(13, 25)) {
            val radius = length * 0.36f
            val rim = OpenReelRim(radius)
            val steps = maxOf(40, (radius * 12f).roundToInt())
            for (step in 0 until steps) {
                val angle = step / steps.toFloat() * PI.toFloat() * 2f
                for (center in listOf(-3.25f, 2.5f, 6f, 12f, 19.49f)) {
                    assertEquals((center + cos(angle) * radius).roundToInt(), (center + rim.x[step]).roundToInt())
                    assertEquals((center + sin(angle) * radius).roundToInt(), (center + rim.y[step]).roundToInt())
                }
            }
        }
    }

    @Test
    fun barRenderer_preservesBottomAnchoredFullAndPartialRows() {
        val frame = IntArray(25)

        MatrixBarPatternRenderer.render(
            frame = frame,
            matrixLength = 5,
            centerX = 2,
            barWidth = 1,
            fullRows = 2,
            edgeRowBrightness = 128,
            reverseDirection = false,
            colorOn = 255
        )

        assertArrayEquals(
            intArrayOf(
                0, 0, 0, 0, 0,
                0, 0, 0, 0, 0,
                0, 0, 128, 0, 0,
                0, 0, 255, 0, 0,
                0, 0, 255, 0, 0
            ),
            frame
        )
    }

    @Test
    fun fieldRenderer_preservesReversedRowOrder() {
        val frame = IntArray(9)

        MatrixFieldPatternRenderer.render(
            frame = frame,
            matrixLength = 3,
            fullRows = 1,
            edgeRowBrightness = 64,
            reverseDirection = true,
            colorOn = 255
        )

        assertArrayEquals(
            intArrayOf(
                255, 255, 255,
                64, 64, 64,
                0, 0, 0
            ),
            frame
        )
    }

    @Test
    fun allBrightnessRenderer_fillsEveryPixel() {
        val frame = IntArray(6)

        MatrixAllBrightnessPatternRenderer.render(frame, 73)

        assertArrayEquals(IntArray(6) { 73 }, frame)
    }

    @Test
    fun frameOptimizer_keepsExistingDiffModeContract() {
        assertTrue(MatrixFrameOptimizer.supportsDiffRendering(GlyphPatternRenderMode.MATRIX_BAR))
        assertTrue(MatrixFrameOptimizer.supportsDiffRendering(GlyphPatternRenderMode.MATRIX_SPECTRUM_BOTTOM))
        assertTrue(MatrixFrameOptimizer.supportsDiffRendering(GlyphPatternRenderMode.ALL_BRIGHTNESS))
        assertFalse(MatrixFrameOptimizer.supportsDiffRendering(GlyphPatternRenderMode.MATRIX_RAIN))
        assertTrue(MatrixFrameOptimizer.shouldReuseFrame(renderSignature = 42L, lastRenderSignature = 42L))
        assertFalse(MatrixFrameOptimizer.shouldReuseFrame(renderSignature = null, lastRenderSignature = 42L))
    }
}
