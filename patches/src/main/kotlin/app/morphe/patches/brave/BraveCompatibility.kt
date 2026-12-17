package app.morphe.patches.brave

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal const val BRAVE_APP_ICON_COLOR = 0xFF4500

internal fun braveCompatibilities(stableExperimental: Boolean = false): List<Compatibility> = listOf(
    Compatibility(
        name = "Brave Browser",
        packageName = "com.brave.browser",
        apkFileType = ApkFileType.APK,
        appIconColor = BRAVE_APP_ICON_COLOR,
        targets = listOf(AppTarget(version = null, isExperimental = stableExperimental)),
    ),
    Compatibility(
        name = "Brave Browser APKM",
        packageName = "com.brave.browser",
        apkFileType = ApkFileType.APKM,
        appIconColor = BRAVE_APP_ICON_COLOR,
        targets = listOf(AppTarget(version = null, isExperimental = stableExperimental)),
    ),
    Compatibility(
        name = "Brave Beta",
        packageName = "com.brave.browser_beta",
        apkFileType = ApkFileType.APK,
        appIconColor = BRAVE_APP_ICON_COLOR,
        targets = listOf(AppTarget(version = null, isExperimental = true)),
    ),
    Compatibility(
        name = "Brave Beta APKM",
        packageName = "com.brave.browser_beta",
        apkFileType = ApkFileType.APKM,
        appIconColor = BRAVE_APP_ICON_COLOR,
        targets = listOf(AppTarget(version = null, isExperimental = true)),
    ),
    Compatibility(
        name = "Brave Nightly",
        packageName = "com.brave.browser_nightly",
        apkFileType = ApkFileType.APK,
        appIconColor = BRAVE_APP_ICON_COLOR,
        targets = listOf(AppTarget(version = null, isExperimental = true)),
    ),
    Compatibility(
        name = "Brave Nightly APKM",
        packageName = "com.brave.browser_nightly",
        apkFileType = ApkFileType.APKM,
        appIconColor = BRAVE_APP_ICON_COLOR,
        targets = listOf(AppTarget(version = null, isExperimental = true)),
    ),
)
