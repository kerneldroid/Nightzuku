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
        assertEquals(14, PlatformUsers.selectManagerUser(true) { 14 })
        assertEquals(22, PlatformUsers.selectManagerUser(true) { 22 })
    }

    @Test
    fun missingOrInvalidPlatformDataFailsClosed() {
        assertNull(PlatformUsers.selectManagerUser(null) { 14 })
        assertNull(PlatformUsers.selectManagerUser(true) { null })
        assertNull(PlatformUsers.selectManagerUser(true) { 0 })
        assertNull(PlatformUsers.selectManagerUser(true) { -10000 })
        assertNull(PlatformUsers.selectManagerUser(true) { throw SecurityException() })
    }
}
