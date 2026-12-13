package jp.linkserver.glyphvisualizer.glyph

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** The positive gamma curve is monotonic. Reuse a color only if both ends round identically. */
internal class MatrixPixelBrightness(val gamma: Float) {
    private companion object {
        const val INTERVALS = 2048
    }

    private val colors = ByteArray(INTERVALS + 1) { exact(it.toFloat() / INTERVALS).toByte() }

    fun color(level: Float): Int {
        val value = level.coerceIn(0f, 1f)
        val index = (value * INTERVALS).toInt().coerceAtMost(INTERVALS - 1)
        val lower = colors[index]
        return if (lower == colors[index + 1]) lower.toInt() and 0xff else exact(value)
    }

    private fun exact(level: Float): Int = (level.pow(gamma) * 255).roundToInt().coerceIn(0, 255)
}

internal class RadialSpectrumGeometry(val length: Int) {
    val radii = FloatArray(length * length)
    val bandRatios = FloatArray(length * length)

    init {
        val center = (length - 1f) / 2f
        for (index in radii.indices) {
            val dx = index % length - center
            val dy = index / length - center
            radii[index] = sqrt((dx * dx + dy * dy).toDouble()).toFloat()
            val angle = ((atan2(dy, dx) + Math.PI).toFloat() / (Math.PI.toFloat() * 2f)).coerceIn(0f, 1f)
            val rotated = (angle + 0.75f) % 1f
            bandRatios[index] = (abs(rotated - 0.5f) * 2f).coerceIn(0f, 1f)
        }
    }
}

internal class PulseGridGeometry(val heights: IntArray, val seed: Int) {
    val bandRatios = FloatArray(heights.size * heights.size) { -1f }

    init {
        val length = heights.size
        val center = (length - 1f) / 2f
        val maxRadius = center.coerceAtLeast(1f)
        for (x in heights.indices) {
            val height = heights[x].coerceAtLeast(1)
            val top = (length - height) / 2
            for (localY in 0 until height) {
                val y = top + localY
                val dx = x - center
                val dy = y - center
                val radius = sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                val radialRatio = (radius / maxRadius).coerceIn(0f, 1f)
                val verticalRatio = if (height <= 1) 0.5f else localY / (height - 1f)
                val hash = ((x * 73856093) xor (y * 19349663) xor (length * 83492791) xor seed) and 0x7fffffff
                val offset = ((hash % 10_000) / 9_999f - 0.5f) * 0.34f
                bandRatios[y * length + x] =
                    (radialRatio * 0.72f + verticalRatio * 0.18f + 0.05f + offset).coerceIn(0f, 1f)
            }
        }
    }
}

/** Keep subpixel offsets until the moving reel centre has been added. */
internal class OpenReelRim(val radius: Float) {
    private val steps = maxOf(40, (radius * 12f).roundToInt())
    val x = FloatArray(steps)
    val y = FloatArray(steps)

    init {
        for (step in 0 until steps) {
            val angle = step / steps.toFloat() * Math.PI.toFloat() * 2f
            x[step] = cos(angle) * radius
            y[step] = sin(angle) * radius
        }
    }
}

internal object MatrixFrameOptimizer {
    fun supportsDiffRendering(renderMode: GlyphPatternRenderMode): Boolean {
        return when (renderMode) {
            GlyphPatternRenderMode.MATRIX_BAR,
            GlyphPatternRenderMode.MATRIX_FIELD,
            GlyphPatternRenderMode.MATRIX_CIRCLE,
            GlyphPatternRenderMode.MATRIX_SPECTRUM,
            GlyphPatternRenderMode.MATRIX_SPECTRUM_CENTER,
            GlyphPatternRenderMode.MATRIX_SPECTRUM_BOTTOM,
            GlyphPatternRenderMode.ALL_BRIGHTNESS -> true
            else -> false
        }
    }

    fun shouldReuseFrame(renderSignature: Long?, lastRenderSignature: Long): Boolean {
        return renderSignature != null && renderSignature == lastRenderSignature
    }
}

internal object MatrixBarPatternRenderer {
    fun render(
        frame: IntArray,
        matrixLength: Int,
        centerX: Int,
        barWidth: Int,
        fullRows: Int,
        edgeRowBrightness: Int,
        reverseDirection: Boolean,
        colorOn: Int
    ) {
        val startX = (centerX - barWidth / 2).coerceAtLeast(0)
        val endXExclusive = (startX + barWidth).coerceAtMost(matrixLength)
        for (row in 0 until matrixLength) {
            val brightness = SignalScalingPipeline.brightnessForSlot(
                index = row,
                fullSlots = fullRows,
                slotCount = matrixLength,
                edgeBrightness = edgeRowBrightness,
                fullBrightness = colorOn
            )
            if (brightness <= 0) continue
            val y = if (reverseDirection) row else (matrixLength - 1 - row)
            val rowOffset = y * matrixLength
            for (x in startX until endXExclusive) {
                frame[rowOffset + x] = brightness
            }
        }
    }
}

internal object MatrixFieldPatternRenderer {
    fun render(
        frame: IntArray,
        matrixLength: Int,
        fullRows: Int,
        edgeRowBrightness: Int,
        reverseDirection: Boolean,
        colorOn: Int
    ) {
        for (row in 0 until matrixLength) {
            val brightness = SignalScalingPipeline.brightnessForSlot(
                index = row,
                fullSlots = fullRows,
                slotCount = matrixLength,
                edgeBrightness = edgeRowBrightness,
                fullBrightness = colorOn
            )
            val y = if (reverseDirection) row else (matrixLength - 1 - row)
            val rowOffset = y * matrixLength
            for (x in 0 until matrixLength) {
                frame[rowOffset + x] = brightness
            }
        }
    }
}

internal object MatrixAllBrightnessPatternRenderer {
    fun render(frame: IntArray, brightness: Int) {
        frame.fill(brightness)
    }
}
