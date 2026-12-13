package jp.linkserver.glyphvisualizer.glyph

/** The single 8-bit -> SDK 12-bit boundary. Internal and preview frames stay 8-bit. */
internal object MatrixFrameBrightness {
    const val SDK_MAX_BRIGHTNESS = 4095
    private val sdkLevels = IntArray(256) { (it * SDK_MAX_BRIGHTNESS + 127) / 255 }

    fun toSdk(value: Int): Int {
        require(value in 0..255) { "Expected an 8-bit Matrix brightness" }
        return sdkLevels[value]
    }

    fun copyToSdk(
        frame8Bit: IntArray,
        destination: IntArray,
        matrixLength: Int,
        physicalColumnHeights: IntArray,
    ) {
        require(frame8Bit !== destination) { "SDK conversion must not modify the internal frame" }
        require(frame8Bit.size == matrixLength * matrixLength && destination.size == frame8Bit.size)
        require(physicalColumnHeights.size == matrixLength)
        destination.fill(0)
        for (x in 0 until matrixLength) {
            val height = physicalColumnHeights[x]
            val top = (matrixLength - height) / 2
            val start = maxOf(0, top)
            val end = minOf(matrixLength, top + height)
            var index = start * matrixLength + x
            for (y in start until end) {
                destination[index] = toSdk(frame8Bit[index])
                index += matrixLength
            }
        }
    }
}
