package jp.linkserver.glyphvisualizer.update

import jp.linkserver.goldy.*
import org.junit.Assert.*
import org.junit.Test

class GoldyProfileWiringTest {
    private fun apk(id: Long, tag: String, name: String = "glyphbarty_test.apk") = GitHubAsset(
        id = id,
        name = name,
        downloadUrl = "https://github.com/Link2011-Act2/GlyphBarty/releases/download/$tag/$name",
        size = 1024L,
        digest = null
    )

    private fun release(id: Long, tag: String, prerelease: Boolean = false, assets: List<GitHubAsset> = listOf(apk(id * 10, tag))) =
        GitHubRelease(id, tag, url = "https://github.com/Link2011-Act2/GlyphBarty/releases/tag/$tag", prerelease = prerelease, assets = assets)

    @Test fun apkUpdaterUsesUnifiedListPolicyInstalledTrackAndHostApkSelection() {
        assertEquals(GitHubRepository("Link2011-Act2", "GlyphBarty"), ApkUpdateProfile.repository)
        assertEquals("glyph-barty-v3", ApkUpdateProfile.policy.id)
        assertEquals(ReleaseFeed.ListReleases(), ApkUpdateProfile.policy.feed)
        assertEquals(ChannelPolicy.InstalledTrack, ApkUpdateProfile.policy.channels)
        assertSame(VersionPolicies.Common, ApkUpdateProfile.policy.versions)
        assertSame(ApkUpdateProfile.selection, ApkUpdateProfile.policy.apkSelection)

        val releases = listOf(
            release(1, "v2.1.0-Release"),
            release(2, "v2.2.0-Release"),
            release(3, "v2.3.0-IntDev", prerelease = true)
        )
        // Release track never receives IntDev and now collects intermediate release notes.
        val outcome = ReleaseSelector.select(
            ReleaseCatalog(releases),
            InstalledVersion("2.0.0-Release", 1),
            ApkUpdateProfile.policy
        ) as CheckOutcome.Available
        assertEquals("v2.2.0-Release", outcome.update.release.tag)
        assertEquals(listOf("v2.1.0-Release"), outcome.update.intermediateReleases.map { it.tag })

        // Missing or ambiguous APKs report NoCompatibleApk instead of UpToDate.
        val noApk = release(4, "v3.0.0-Release", assets = emptyList())
        assertEquals(
            CheckOutcome.NoCompatibleApk(noApk, ApkSelectionFailure.NoApkAsset),
            ReleaseSelector.select(ReleaseCatalog(listOf(noApk)), InstalledVersion("2.2.0-Release", 1), ApkUpdateProfile.policy)
        )
        val disambiguated = release(5, "v3.0.0-Release", assets = listOf(
            apk(1, "v3.0.0-Release", "other.apk"),
            apk(2, "v3.0.0-Release", "glyphbarty_v300release.apk")
        ))
        assertEquals("glyphbarty_v300release.apk", ApkUpdateProfile.selection.select(disambiguated)?.name)
    }

    @Test fun updateDeveloperOptionsGatingMatchesGoldyCommonChannel() {
        assertTrue(isUpdateDeveloperOptionsAvailable("1.0.0-IntDev"))
        assertTrue(isUpdateDeveloperOptionsAvailable("1.0.0-IntDev_rev3"))
        assertTrue(isUpdateDeveloperOptionsAvailable("1.0.0-Internal"))
        for (nonIntDev in listOf(
            "1.0.0", "1.0.0-Release", "1.0.0-Stable", "1.0.0-Beta", "1.0.0-RC1",
            "1.0-Release+intdev", "2.0-Stable-IntDev", "2.0-Release-beta", "invalid"
        )) {
            assertFalse(nonIntDev, isUpdateDeveloperOptionsAvailable(nonIntDev))
        }
    }

    @Test fun androidExecutionIsScopedToAppApkUpdates() {
        assertEquals("glyph-apk-updates", ApkUpdateProfile.JOB_NAMESPACE)
        assertEquals("glyph-apk-update-transfer-v1", ApkUpdateProfile.WORK_NAME)
        assertEquals("glyph-apk-update-transfer", ApkUpdateProfile.CHANNEL)
        assertTrue(ApkUpdateProfile.ACTION_VIEW_TRANSFER.startsWith("jp.linkserver.glyphvisualizer."))
    }
}
