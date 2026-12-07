package rikka.shizuku.common.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlatformUsersTest {
    @Test
    fun normalAndroidDoesNotResolveASecondaryOwner() {
        assertEquals(0, PlatformUsers.selectManagerUser(false) { error("Unexpected user lookup") })
    }

    @Test
    fun headlessAndroidUsesTheDesignatedUserRegardlessOfId() {
        assertEquals(
            14,
            PlatformUsers.selectManagerUser(
                headless = true,
                mainUser = { 14 },
                users = { error("Unexpected user enumeration") }
            )
        )
        assertEquals(22, PlatformUsers.selectManagerUser(true) { 22 })
    }

    @Test
    fun headlessWithoutMainUserFallsBackToFullAdminUser() {
        val googlebookUsers = listOf(
            PlatformUsers.UserCandidate(0, 0x811),
            PlatformUsers.UserCandidate(10, 0xc13),
            PlatformUsers.UserCandidate(11, 0x1030)
        )
        assertEquals(
            10,
            PlatformUsers.selectManagerUser(
                headless = true,
                mainUser = { PlatformUsers.USER_NULL },
                users = { googlebookUsers }
            )
        )

        val multiAdminUsers = listOf(
            PlatformUsers.UserCandidate(0, 0x811),
            PlatformUsers.UserCandidate(12, PlatformUsers.FLAG_FULL or PlatformUsers.FLAG_ADMIN),
            PlatformUsers.UserCandidate(10, PlatformUsers.FLAG_FULL or PlatformUsers.FLAG_ADMIN)
        )
        assertEquals(
            10,
            PlatformUsers.selectManagerUser(
                headless = true,
                mainUser = { PlatformUsers.USER_NULL },
                users = { multiAdminUsers }
            )
        )

        val flaggedMainUsers = listOf(
            PlatformUsers.UserCandidate(10, PlatformUsers.FLAG_FULL or PlatformUsers.FLAG_ADMIN),
            PlatformUsers.UserCandidate(14, PlatformUsers.FLAG_FULL or PlatformUsers.FLAG_ADMIN or PlatformUsers.FLAG_MAIN)
        )
        assertEquals(
            14,
            PlatformUsers.selectManagerUser(
                headless = true,
                mainUser = { PlatformUsers.USER_NULL },
                users = { flaggedMainUsers }
            )
        )
    }

    @Test
    fun missingOrInvalidPlatformDataFailsClosed() {
        assertNull(PlatformUsers.selectManagerUser(null) { 14 })
        assertNull(PlatformUsers.selectManagerUser(true) { null })
        assertNull(
            PlatformUsers.selectManagerUser(
                headless = true,
                mainUser = { 0 },
                users = { error("Unexpected fallback on invalid main user 0") }
            )
        )
        assertNull(PlatformUsers.selectManagerUser(true) { PlatformUsers.USER_NULL })
        assertNull(
            PlatformUsers.selectManagerUser(
                headless = true,
                mainUser = { throw SecurityException() },
                users = { error("Unexpected fallback on SecurityException") }
            )
        )

        val ineligibleUsers = listOf(
            PlatformUsers.UserCandidate(0, 0x813),
            PlatformUsers.UserCandidate(11, PlatformUsers.FLAG_PROFILE or PlatformUsers.FLAG_MANAGED_PROFILE),
            PlatformUsers.UserCandidate(12, PlatformUsers.FLAG_FULL),
            PlatformUsers.UserCandidate(13, PlatformUsers.FLAG_FULL or PlatformUsers.FLAG_GUEST),
            PlatformUsers.UserCandidate(14, PlatformUsers.FLAG_FULL or PlatformUsers.FLAG_ADMIN or PlatformUsers.FLAG_DISABLED),
            PlatformUsers.UserCandidate(15, PlatformUsers.FLAG_FULL or PlatformUsers.FLAG_ADMIN or PlatformUsers.FLAG_PROFILE)
        )
        assertNull(
            PlatformUsers.selectManagerUser(
                headless = true,
                mainUser = { PlatformUsers.USER_NULL },
                users = { ineligibleUsers }
            )
        )
    }
}
