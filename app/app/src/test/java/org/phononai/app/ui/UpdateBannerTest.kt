package org.phononai.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
