package org.phononai.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.phononai.app.Settings

class UpdateBannerTest {
    private val changelog = "Fixes a startup hang and updates the mark."

    @Test
    fun `fresh install never shows the banner`() {
        assertFalse(UpdateBanner.shouldShow(0, 23, 0, changelog))
    }

    @Test
    fun `upgrade with a changelog shows once per version code`() {
        assertTrue(UpdateBanner.shouldShow(22, 23, 0, changelog))
        assertFalse(UpdateBanner.shouldShow(23, 23, 0, changelog))
        assertFalse(UpdateBanner.shouldShow(23, 22, 0, changelog))
    }

    @Test
    fun `missing changelog or dismissed version hides the banner`() {
        assertFalse(UpdateBanner.shouldShow(22, 23, 0, ""))
        assertFalse(UpdateBanner.shouldShow(22, 23, 0, "  \n\t "))
        assertFalse(UpdateBanner.shouldShow(22, 23, 23, changelog))
        assertTrue(UpdateBanner.shouldShow(22, 23, 22, changelog))
    }


    @Test
    fun `absent prefs on a pre-feature upgrade shows through the show decision until dismissed`() {
        val current = 23
        // An install from before the feature has no preference at all; the
        // Settings getter's 0 default is not a recorded value. The package
        // update time is later than first install, so it is an upgrade.
        val firstRun = Settings.resolveLaunchVersionBaseline(
            hasRecordedVersion = false,
            recordedVersionCode = Settings.DEFAULT_LAST_RUN_VERSION_CODE,
            currentVersionCode = current,
            firstInstallTimeMs = 1_000L,
            lastUpdateTimeMs = 2_000L,
        )
        assertEquals(22, firstRun.previousVersionCode)
        assertEquals(22, firstRun.seedVersionCode)
        assertTrue(
            UpdateBanner.shouldShow(firstRun.previousVersionCode, current, 0, changelog),
        )

        // Launching again before dismissal uses the seeded baseline below
        // current, so the banner is still there.
        val relaunch = Settings.resolveLaunchVersionBaseline(
            hasRecordedVersion = true,
            recordedVersionCode = firstRun.seedVersionCode!!,
            currentVersionCode = current,
            firstInstallTimeMs = 1_000L,
            lastUpdateTimeMs = 2_000L,
        )
        assertEquals(22, relaunch.previousVersionCode)
        assertNull(relaunch.seedVersionCode)
        assertTrue(
            UpdateBanner.shouldShow(relaunch.previousVersionCode, current, 0, changelog),
        )

        // Dismissal advances both codes to current, so later launches hide it.
        assertFalse(UpdateBanner.shouldShow(current, current, current, changelog))
    }

    @Test
    fun `true fresh install and recorded zero do not show the banner`() {
        val fresh = Settings.resolveLaunchVersionBaseline(
            hasRecordedVersion = false,
            recordedVersionCode = Settings.DEFAULT_LAST_RUN_VERSION_CODE,
            currentVersionCode = 23,
            firstInstallTimeMs = 2_000L,
            lastUpdateTimeMs = 2_000L,
        )
        assertEquals(0, fresh.previousVersionCode)
        assertEquals(23, fresh.seedVersionCode)
        assertFalse(UpdateBanner.shouldShow(fresh.previousVersionCode, 23, 0, changelog))

        // A recorded 0 is distinct from an absent pref: it stays hidden this
        // launch even though the package times now look like an update, and
        // seeds current for the next upgrade.
        val recordedZero = Settings.resolveLaunchVersionBaseline(
            hasRecordedVersion = true,
            recordedVersionCode = Settings.DEFAULT_LAST_RUN_VERSION_CODE,
            currentVersionCode = 23,
            firstInstallTimeMs = 1_000L,
            lastUpdateTimeMs = 2_000L,
        )
        assertEquals(0, recordedZero.previousVersionCode)
        assertEquals(23, recordedZero.seedVersionCode)
        assertFalse(
            UpdateBanner.shouldShow(recordedZero.previousVersionCode, 23, 0, changelog),
        )

        val nextLaunch = Settings.resolveLaunchVersionBaseline(
            hasRecordedVersion = true,
            recordedVersionCode = fresh.seedVersionCode!!,
            currentVersionCode = 23,
            firstInstallTimeMs = 1_000L,
            lastUpdateTimeMs = 2_000L,
        )
        assertFalse(
            UpdateBanner.shouldShow(nextLaunch.previousVersionCode, 23, 0, changelog),
        )
    }

    @Test
    fun `release notes point at the installed version tag`() {
        assertEquals(
            "https://github.com/chezgoulet/phonon/releases/tag/v0.2.2",
            UpdateBanner.releaseNotesUrl("0.2.2"),
        )
        assertEquals(
            "https://github.com/chezgoulet/phonon/releases/tag/v0.3.0",
            UpdateBanner.releaseNotesUrl("v0.3.0"),
        )
    }
}
