package org.phononai.app.ui

import android.content.Context
import org.phononai.app.R

/**
 * The first-launch-after-upgrade change card (#371).
 *
 * Its text comes from fastlane/metadata/android/en-US/changelogs/<versionCode>.txt
 * via the generated raw resource, never from a hand-written string here. A
 * fresh install has no earlier versionCode and therefore shows nothing; a
 * missing changelog for the current versionCode generates an empty resource
 * and also shows nothing.
 */
object UpdateBanner {
    const val RELEASE_NOTES_BASE = "https://github.com/chezgoulet/phonon/releases/tag/v"

    fun releaseNotesUrl(versionName: String): String =
        RELEASE_NOTES_BASE + versionName.trim().removePrefix("v")

    fun shouldShow(
        previousVersionCode: Int,
        currentVersionCode: Int,
        dismissedVersionCode: Int,
        changelog: String,
    ): Boolean {
        if (changelog.trim().isEmpty()) return false
        // 0 means no earlier launch recorded: a fresh install, not an upgrade.
        if (previousVersionCode <= 0) return false
        if (currentVersionCode <= previousVersionCode) return false
        if (dismissedVersionCode == currentVersionCode) return false
        return true
    }

    fun readChangelog(context: Context): String = try {
        context.resources.openRawResource(R.raw.update_changelog)
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
            .trim()
    } catch (_: Throwable) {
        ""
    }
}
