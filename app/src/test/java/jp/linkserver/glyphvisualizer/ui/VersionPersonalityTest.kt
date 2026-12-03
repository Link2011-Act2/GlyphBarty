package jp.linkserver.glyphvisualizer.ui

import jp.linkserver.glyphvisualizer.BuildConfig
import jp.linkserver.glyphvisualizer.TrickuildMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class VersionPersonalityTest {
    @Test fun generatedBuildConfigContainsActualVersionSeedAndUnsignedShaRoll() {
        val core = BuildConfig.VERSION_NAME.substringBefore('-').substringBefore('+').split('.')
        val seed = "GlyphBarty:${core[0]}.${core[1]}"
        val unsignedByte = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))[0].toInt() and 0xff
        assertEquals(seed, TrickuildMetadata.PERSONALITY_SEED)
        assertEquals((unsignedByte % 5) + 1, TrickuildMetadata.PERSONALITY_NUMBER)
        if (seed == "GlyphBarty:2.2") assertEquals(4, TrickuildMetadata.PERSONALITY_NUMBER)
        assertTrue(TrickuildMetadata.CODE_NAME.isNotBlank())
        assertTrue(TrickuildMetadata.BUILD_NUMBER.startsWith("${TrickuildMetadata.CODE_NAME}-"))
    }
}
