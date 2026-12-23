package moe.shizuku.manager.home

import moe.shizuku.manager.home.TvHomeFocusTarget.*
import org.junit.Assert.assertEquals
import org.junit.Test

class TvHomeFocusPlanTest {
    @Test
    fun stoppedTvFocusesTheFirstAvailableStartupAction() {
        assertEquals(TvHomeFocusPlan(ROOT_START, 1), plan(rooted = true, wireless = true))
        assertEquals(TvHomeFocusPlan(WIRELESS_START, 1), plan(permission = true, wireless = true))
        assertEquals(TvHomeFocusPlan(ADB_COMMAND, 1), plan())
    }

    @Test
    fun runningTvFocusesManageAppsOrRestrictedAdbHelp() {
        assertEquals(TvHomeFocusPlan(MANAGE_APPS, 1), plan(running = true, permission = true))
        assertEquals(TvHomeFocusPlan(ADB_LIMITED_HELP, 1), plan(running = true))
    }

    @Test
    fun missingStartSectionUsesRefreshAndStandbyOffersResume() {
        assertEquals(TvHomeFocusPlan(REFRESH), plan(showStartSection = false))
        assertEquals(TvHomeFocusPlan(RESUME), plan(running = true, canResume = true))
    }

    private fun plan(
        running: Boolean = false,
        permission: Boolean = false,
        showStartSection: Boolean = true,
        rooted: Boolean = false,
        wireless: Boolean = false,
        canResume: Boolean = false
    ) = tvHomeFocusPlan(running, permission, showStartSection, rooted, wireless, canResume)
}
