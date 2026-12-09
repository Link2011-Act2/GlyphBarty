package jp.linkserver.glyphvisualizer.update

import android.content.Context
import jp.linkserver.glyphvisualizer.BuildConfig
import jp.linkserver.glyphvisualizer.SettingsPreferences
import jp.linkserver.goldy.*
import java.util.Locale

private const val PREFS="github_release_updates"
/** Display/build capability only: existing Matrix/debug callers keep their build-time gate. */
fun isIntDevBuild(): Boolean = detectReleaseChannel(BuildConfig.VERSION_NAME)=="IntDev"
fun detectReleaseChannel(value: String): String {
    val lower=value.lowercase(Locale.US)
    return when { "intdev" in lower || "internal" in lower -> "IntDev"; "beta" in lower -> "Beta"; "stable" in lower -> "Stable"; "release" in lower -> "Release"; else -> "Unknown" }
}
fun isUpdateDeveloperOptionsAvailable(versionName: String): Boolean =
    VersionPolicies.Common.channel(versionName) == ReleaseChannel.IntDev
fun isUpdateDeveloperOptionsAvailable(context: Context): Boolean =
    isUpdateDeveloperOptionsAvailable(installedVersionName(context))
private fun installedIntDev(context: Context): Boolean = isUpdateDeveloperOptionsAvailable(context)
fun isShowLatestReleaseForTestingEnabled(context: Context): Boolean = installedIntDev(context) && context.getSharedPreferences(PREFS,0).getBoolean("show_latest_release_for_testing",false)
fun setShowLatestReleaseForTestingEnabled(context: Context,enabled: Boolean) {
    context.getSharedPreferences(PREFS,0).edit().putBoolean("show_latest_release_for_testing",enabled && installedIntDev(context)).apply()
    AppUpdates.get(context).settingsChanged()
}
fun isUpdateCheckIntervalIgnoredForTesting(context: Context): Boolean = installedIntDev(context) && context.getSharedPreferences(PREFS,0).getBoolean("ignore_check_interval_for_testing",false)
fun setUpdateCheckIntervalIgnoredForTesting(context: Context,enabled: Boolean) {
    context.getSharedPreferences(PREFS,0).edit().putBoolean("ignore_check_interval_for_testing",enabled && installedIntDev(context)).apply()
    AppUpdates.get(context).settingsChanged()
}
fun isIgnoredVersionsBypassedForTesting(context: Context): Boolean = installedIntDev(context) && context.getSharedPreferences(PREFS,0).getBoolean("ignore_ignored_versions_for_testing",false)
fun setIgnoredVersionsBypassedForTesting(context: Context,enabled: Boolean) {
    context.getSharedPreferences(PREFS,0).edit().putBoolean("ignore_ignored_versions_for_testing",enabled && installedIntDev(context)).apply()
    AppUpdates.get(context).settingsChanged()
}
fun getUpdateCurrentVersionOverrideForTesting(context: Context): String = if (installedIntDev(context)) context.getSharedPreferences(PREFS,0).getString("current_version_override_for_testing",null).orEmpty() else ""
fun setUpdateCurrentVersionOverrideForTesting(context: Context,override: String) {
    val trimmed = override.trim()
    val edit = context.getSharedPreferences(PREFS,0).edit()
    if (!installedIntDev(context) || trimmed.isBlank()) edit.remove("current_version_override_for_testing")
    else edit.putString("current_version_override_for_testing", trimmed)
    edit.apply()
    AppUpdates.get(context).settingsChanged()
}
internal fun updateOptions(context: Context): RuntimeOptions {
    val enabled=SettingsPreferences.load(context).automaticUpdateCheckEnabled
    return RuntimeOptions(
        automaticChecksEnabled=enabled,
        notificationsEnabled=enabled,
        developer=DeveloperOptions(
            ignoreVersionComparison=isShowLatestReleaseForTestingEnabled(context),
            ignoreCheckInterval=isUpdateCheckIntervalIgnoredForTesting(context),
            currentVersionOverride=getUpdateCurrentVersionOverrideForTesting(context).takeIf { it.isNotBlank() },
            ignoreIgnoredVersions=isIgnoredVersionsBypassedForTesting(context)
        )
    )
}
