package rikka.shizuku.server.util

import android.Manifest
import android.content.pm.PermissionInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rikka.shizuku.server.ClientSessionCoordinator
import rikka.shizuku.server.ServerConstants

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class Android17CompatTest {

    @Before
    fun setUp() {
        Android17Compat.invalidatePermissionOwnerCache()
    }

    @After
    fun tearDown() {
        Android17Compat.invalidatePermissionOwnerCache()
    }

    @Suppress("DEPRECATION")
    private fun permissionInfo(owner: String?, protectionLevel: Int): PermissionInfo =
        PermissionInfo().apply {
            name = ServerConstants.PERMISSION
            packageName = owner
            this.protectionLevel = protectionLevel
        }

    @Test
    fun `isPermissionInfoOwnedAsDangerous accepts only expected owner with base PROTECTION_DANGEROUS`() {
        val managerPkg = "kerneldroid.nightzuku"

        assertTrue(
            Android17Compat.isPermissionInfoOwnedAsDangerous(
                permissionInfo(managerPkg, PermissionInfo.PROTECTION_DANGEROUS),
                managerPkg
            )
        )
        assertTrue(
            Android17Compat.isPermissionInfoOwnedAsDangerous(
                permissionInfo(
                    managerPkg,
                    PermissionInfo.PROTECTION_DANGEROUS or PermissionInfo.PROTECTION_FLAG_RUNTIME_ONLY
                ),
                managerPkg
            )
        )
        assertFalse(
            "Squatted normal permission must be rejected",
            Android17Compat.isPermissionInfoOwnedAsDangerous(
                permissionInfo("com.evil.squatter", PermissionInfo.PROTECTION_NORMAL),
                managerPkg
            )
        )
        assertFalse(
            "Squatted dangerous permission owned by foreign package must be rejected",
            Android17Compat.isPermissionInfoOwnedAsDangerous(
                permissionInfo("com.evil.squatter", PermissionInfo.PROTECTION_DANGEROUS),
                managerPkg
            )
        )
        assertFalse(
            "Normal permission declared by manager must be rejected",
            Android17Compat.isPermissionInfoOwnedAsDangerous(
                permissionInfo(managerPkg, PermissionInfo.PROTECTION_NORMAL),
                managerPkg
            )
        )
        assertFalse(
            "Signature permission must not be treated as dangerous runtime permission",
            Android17Compat.isPermissionInfoOwnedAsDangerous(
                permissionInfo(managerPkg, PermissionInfo.PROTECTION_SIGNATURE),
                managerPkg
            )
        )
        assertFalse(
            Android17Compat.isPermissionInfoOwnedAsDangerous(null, managerPkg)
        )
    }

    @Test
    fun `isPermissionOwnedAsDangerous caches definite answers and clears cache on service invalidation`() {
        val managerPkg = "kerneldroid.nightzuku"
        var lookupCount = 0
        val validInfo = permissionInfo(managerPkg, PermissionInfo.PROTECTION_DANGEROUS)

        assertTrue(
            Android17Compat.isPermissionOwnedAsDangerousInternal(ServerConstants.PERMISSION, managerPkg) {
                lookupCount++
                true to validInfo
            }
        )
        assertTrue(
            Android17Compat.isPermissionOwnedAsDangerousInternal(ServerConstants.PERMISSION, managerPkg) {
                lookupCount++
                true to validInfo
            }
        )
        assertEquals("Verified result must be cached across calls", 1, lookupCount)

        Android17Compat.invalidate("package")
        val squatterInfo = permissionInfo("com.evil.squatter", PermissionInfo.PROTECTION_NORMAL)
        assertFalse(
            Android17Compat.isPermissionOwnedAsDangerousInternal(ServerConstants.PERMISSION, managerPkg) {
                lookupCount++
                true to squatterInfo
            }
        )
        assertEquals("invalidate(package) must clear permission owner cache", 2, lookupCount)

        assertFalse(
            Android17Compat.isPermissionOwnedAsDangerousInternal(ServerConstants.PERMISSION, managerPkg) {
                lookupCount++
                true to validInfo
            }
        )
        assertEquals("Definite negative owner verdict must be cached until invalidated", 2, lookupCount)

        Android17Compat.invalidate("permissionmgr")
        assertTrue(
            Android17Compat.isPermissionOwnedAsDangerousInternal(ServerConstants.PERMISSION, managerPkg) {
                lookupCount++
                true to validInfo
            }
        )
        assertEquals("invalidate(permissionmgr) must clear permission owner cache", 3, lookupCount)
    }

    @Test
    fun `isPermissionOwnedAsDangerous fails closed without caching transient or null lookups`() {
        val managerPkg = "kerneldroid.nightzuku"
        var lookupCount = 0

        assertFalse(
            Android17Compat.isPermissionOwnedAsDangerousInternal(ServerConstants.PERMISSION, managerPkg) {
                lookupCount++
                false to null
            }
        )
        assertFalse(
            Android17Compat.isPermissionOwnedAsDangerousInternal(ServerConstants.PERMISSION, managerPkg) {
                lookupCount++
                true to null
            }
        )
        val validInfo = permissionInfo(managerPkg, PermissionInfo.PROTECTION_DANGEROUS)
        assertTrue(
            Android17Compat.isPermissionOwnedAsDangerousInternal(ServerConstants.PERMISSION, managerPkg) {
                lookupCount++
                true to validInfo
            }
        )
        assertEquals("Transient and missing lookups must not poison the cache", 3, lookupCount)
    }

    @Test
    fun `managerAutoGrantPermissions scales with Android 16 and Android 17 local network permissions`() {
        assertEquals(
            listOf(Manifest.permission.WRITE_SECURE_SETTINGS),
            ClientSessionCoordinator.managerAutoGrantPermissions(sdkInt = 35)
        )
        assertEquals(
            listOf(
                Manifest.permission.WRITE_SECURE_SETTINGS,
                Manifest.permission.NEARBY_WIFI_DEVICES
            ),
            ClientSessionCoordinator.managerAutoGrantPermissions(sdkInt = 36)
        )
        assertEquals(
            listOf(
                Manifest.permission.WRITE_SECURE_SETTINGS,
                Manifest.permission.NEARBY_WIFI_DEVICES,
                ClientSessionCoordinator.PERMISSION_ACCESS_LOCAL_NETWORK
            ),
            ClientSessionCoordinator.managerAutoGrantPermissions(sdkInt = 37)
        )
    }
}
