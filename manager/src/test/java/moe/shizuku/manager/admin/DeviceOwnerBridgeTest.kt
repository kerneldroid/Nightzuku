package moe.shizuku.manager.admin

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PersistableBundle
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import moe.shizuku.manager.ShizukuSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DeviceOwnerBridgeTest {

    private lateinit var context: Context
    private lateinit var dpm: DevicePolicyManager
    private lateinit var userManager: UserManager
    private lateinit var admin: ComponentName

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShizukuSettings.initialize(context)
        ShizukuSettings.setDeviceAdminReceiverEnabled(false)
        dpm = context.getSystemService(DevicePolicyManager::class.java)
        userManager = context.getSystemService(UserManager::class.java)
        admin = NightzukuDeviceAdminReceiver.getComponentName(context)
        context.packageManager.setComponentEnabledSetting(
            admin,
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            PackageManager.DONT_KILL_APP
        )
        shadowOf(userManager).setUserUnlocked(true)
    }

    @Test
    fun `returns false cleanly when app is not device owner`() {
        assertFalse(DeviceOwnerBridge.isDeviceOwner(context))
        assertFalse(DeviceOwnerBridge.isProfileOwner(context))
        assertFalse(DeviceOwnerBridge.isAdminActive(context))
        assertEquals(DeviceOwnerBridge.AdminRole.NONE, DeviceOwnerBridge.getAdminStatus(context).role)
        assertFalse(DeviceOwnerBridge.ensureUsbDebuggingEnabled(context))
        assertFalse(DeviceOwnerBridge.setApplicationHidden(context, "com.example.app", true))
    }

    @Test
    fun `reports device owner active when provisioned`() {
        shadowOf(dpm).setDeviceOwner(admin)

        assertTrue(DeviceOwnerBridge.isDeviceOwner(context))
        assertEquals(DeviceOwnerBridge.AdminRole.DEVICE_OWNER, DeviceOwnerBridge.getAdminStatus(context).role)
        assertTrue(DeviceOwnerBridge.ensureUsbDebuggingEnabled(context))
    }

    @Test
    fun `reconcile disables receiver when unlocked, inactive, and not opted in`() {
        val status = DeviceOwnerBridge.reconcileReceiverComponentState(context)

        assertEquals(DeviceOwnerBridge.AdminRole.NONE, status.role)
        assertFalse(status.receiverEnabled)
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            context.packageManager.getComponentEnabledSetting(admin)
        )
    }

    @Test
    fun `reconcile preserves receiver during locked direct boot`() {
        shadowOf(userManager).setUserUnlocked(false)

        val status = DeviceOwnerBridge.reconcileReceiverComponentState(context)

        assertTrue(status.receiverEnabled)
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            context.packageManager.getComponentEnabledSetting(admin)
        )
    }

    @Test
    fun `reconcile keeps receiver enabled when device owner is active even without opt-in`() {
        shadowOf(dpm).setDeviceOwner(admin)

        val status = DeviceOwnerBridge.reconcileReceiverComponentState(context)

        assertEquals(DeviceOwnerBridge.AdminRole.DEVICE_OWNER, status.role)
        assertTrue(status.receiverEnabled)
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            context.packageManager.getComponentEnabledSetting(admin)
        )
    }

    @Test
    fun `reconcile preserves receiver fail-safe when DevicePolicyManager throws`() {
        val failingDpm = mock(DevicePolicyManager::class.java)
        `when`(failingDpm.isDeviceOwnerApp(context.packageName))
            .thenThrow(RuntimeException("binder error"))
        val wrapped = wrapWithServices(context, failingDpm, userManager)

        DeviceOwnerBridge.reconcileReceiverComponentState(wrapped)

        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            context.packageManager.getComponentEnabledSetting(admin)
        )
    }

    @Test
    fun `opt-in toggle enables and disables receiver safely when inactive, never disables while active`() {
        DeviceOwnerBridge.reconcileReceiverComponentState(context)
        assertFalse(DeviceOwnerBridge.getAdminStatus(context).receiverEnabled)

        val enabled = DeviceOwnerBridge.setDeviceAdminReceiverOptIn(context, true)
        assertTrue(enabled.receiverEnabled)
        assertTrue(enabled.receiverOptIn)

        shadowOf(dpm).setDeviceOwner(admin)
        val stillEnabled = DeviceOwnerBridge.setDeviceAdminReceiverOptIn(context, false)
        assertTrue(stillEnabled.receiverEnabled)
        assertFalse(stillEnabled.receiverOptIn)
    }

    @Test
    fun `revoke clears device owner and disables receiver`() {
        val mockDpm = mock(DevicePolicyManager::class.java)
        var isDo = true
        `when`(mockDpm.isDeviceOwnerApp(context.packageName)).thenAnswer { isDo }
        `when`(mockDpm.isProfileOwnerApp(context.packageName)).thenReturn(false)
        `when`(mockDpm.isAdminActive(admin)).thenAnswer { isDo }
        `when`(mockDpm.activeAdmins).thenAnswer { if (isDo) listOf(admin) else emptyList() }
        @Suppress("DEPRECATION")
        doAnswer {
            isDo = false
            null
        }.`when`(mockDpm).clearDeviceOwnerApp(context.packageName)

        ShizukuSettings.setDeviceAdminReceiverEnabled(true)
        val wrapped = wrapWithServices(context, mockDpm, userManager)

        val result = DeviceOwnerBridge.revokeOwnershipOrAdmin(wrapped)

        assertTrue(result is DeviceOwnerBridge.RevokeResult.Success)
        assertEquals(
            DeviceOwnerBridge.AdminRole.DEVICE_OWNER,
            (result as DeviceOwnerBridge.RevokeResult.Success).previousRole
        )
        @Suppress("DEPRECATION")
        verify(mockDpm).clearDeviceOwnerApp(context.packageName)
        assertFalse(DeviceOwnerBridge.isDeviceOwner(wrapped))
        assertFalse(DeviceOwnerBridge.isAdminActive(wrapped))
        assertFalse(ShizukuSettings.isDeviceAdminReceiverEnabled())
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            context.packageManager.getComponentEnabledSetting(admin)
        )
    }

    @Test
    fun `revoke reports failure and keeps receiver enabled when device owner remains active`() {
        shadowOf(dpm).setDeviceOwner(admin)

        // Robolectric 4.16 does not shadow clearDeviceOwnerApp, which naturally exercises our
        // post-condition check ensuring we never falsely claim success or disable an active owner.
        val result = DeviceOwnerBridge.revokeOwnershipOrAdmin(context)

        assertTrue(result is DeviceOwnerBridge.RevokeResult.Failed)
        assertTrue(DeviceOwnerBridge.isDeviceOwner(context))
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            context.packageManager.getComponentEnabledSetting(admin)
        )
    }

    @Test
    fun `revoke clears profile owner and disables receiver`() {
        shadowOf(dpm).setProfileOwner(admin)

        val result = DeviceOwnerBridge.revokeOwnershipOrAdmin(context)

        assertTrue(result is DeviceOwnerBridge.RevokeResult.Success)
        assertEquals(
            DeviceOwnerBridge.AdminRole.PROFILE_OWNER,
            (result as DeviceOwnerBridge.RevokeResult.Success).previousRole
        )
        assertFalse(DeviceOwnerBridge.isProfileOwner(context))
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            context.packageManager.getComponentEnabledSetting(admin)
        )
    }

    @Test
    fun `revoke removes plain active device admin and disables receiver`() {
        shadowOf(dpm).setActiveAdmin(admin)

        val result = DeviceOwnerBridge.revokeOwnershipOrAdmin(context)

        assertTrue(result is DeviceOwnerBridge.RevokeResult.Success)
        assertEquals(
            DeviceOwnerBridge.AdminRole.DEVICE_ADMIN,
            (result as DeviceOwnerBridge.RevokeResult.Success).previousRole
        )
        assertFalse(DeviceOwnerBridge.isAdminActive(context))
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            context.packageManager.getComponentEnabledSetting(admin)
        )
    }

    @Test
    fun `revoke returns NotActive when no role is held`() {
        val result = DeviceOwnerBridge.revokeOwnershipOrAdmin(context)

        assertEquals(DeviceOwnerBridge.RevokeResult.NotActive, result)
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            context.packageManager.getComponentEnabledSetting(admin)
        )
    }

    @Test
    fun `revoke returns ManagedProfileUnsupported when clearProfileOwner fails on managed profile`() {
        val mockDpm = mock(DevicePolicyManager::class.java)
        `when`(mockDpm.isDeviceOwnerApp(context.packageName)).thenReturn(false)
        `when`(mockDpm.isProfileOwnerApp(context.packageName)).thenReturn(true)
        `when`(mockDpm.isAdminActive(admin)).thenReturn(true)
        `when`(mockDpm.activeAdmins).thenReturn(listOf(admin))
        @Suppress("DEPRECATION")
        doThrow(SecurityException("Cannot clear profile owner on managed profile"))
            .`when`(mockDpm).clearProfileOwner(admin)

        val wrapped = wrapWithServices(context, mockDpm, userManager)
        val result = DeviceOwnerBridge.revokeOwnershipOrAdmin(wrapped)

        assertTrue(result is DeviceOwnerBridge.RevokeResult.ManagedProfileUnsupported)
    }

    @Test
    fun `revokeAndSettle keeps receiver enabled until async admin removal completes`() = runTest {
        val mockDpm = mock(DevicePolicyManager::class.java)
        var isDo = true
        val activeAdminChecksAfterClear = AtomicInteger(0)

        `when`(mockDpm.isDeviceOwnerApp(context.packageName)).thenAnswer { isDo }
        `when`(mockDpm.isProfileOwnerApp(context.packageName)).thenReturn(false)
        `when`(mockDpm.isAdminActive(admin)).thenAnswer {
            if (isDo) {
                true
            } else {
                // Simulate DPMS mRemovingAdmins staying active for first 2 checks after clearDeviceOwnerApp
                activeAdminChecksAfterClear.incrementAndGet() <= 2
            }
        }
        `when`(mockDpm.activeAdmins).thenAnswer {
            if (isDo || activeAdminChecksAfterClear.get() <= 2) listOf(admin) else emptyList()
        }
        @Suppress("DEPRECATION")
        doAnswer {
            isDo = false
            null
        }.`when`(mockDpm).clearDeviceOwnerApp(context.packageName)

        val wrapped = wrapWithServices(context, mockDpm, userManager)
        val result = DeviceOwnerBridge.revokeOwnershipOrAdminAndSettle(wrapped)

        assertTrue(result is DeviceOwnerBridge.RevokeResult.Success)
        assertFalse((result as DeviceOwnerBridge.RevokeResult.Success).pendingAdminCleanup)
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            context.packageManager.getComponentEnabledSetting(admin)
        )
    }

    @Test
    fun `transferOwnership returns NotOwner when app is not owner and succeeds when owner`() {
        val target = ComponentName("com.example.dpc", "com.example.dpc.AdminReceiver")
        assertEquals(
            DeviceOwnerBridge.TransferResult.NotOwner,
            DeviceOwnerBridge.transferOwnership(context, target)
        )

        val mockDpm = mock(DevicePolicyManager::class.java)
        var isDo = true
        `when`(mockDpm.isDeviceOwnerApp(context.packageName)).thenAnswer { isDo }
        `when`(mockDpm.isProfileOwnerApp(context.packageName)).thenReturn(false)
        `when`(mockDpm.isAdminActive(admin)).thenAnswer { isDo }
        `when`(mockDpm.activeAdmins).thenAnswer { if (isDo) listOf(admin) else emptyList() }
        doAnswer {
            isDo = false
            null
        }.`when`(mockDpm).transferOwnership(eq(admin), eq(target), any(PersistableBundle::class.java))

        val wrapped = wrapWithServices(context, mockDpm, userManager)
        val result = DeviceOwnerBridge.transferOwnership(wrapped, target)

        assertEquals(DeviceOwnerBridge.TransferResult.Success(target), result)
        verify(mockDpm).transferOwnership(eq(admin), eq(target), any(PersistableBundle::class.java))
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            context.packageManager.getComponentEnabledSetting(admin)
        )
    }

    @Test
    fun `receiver onDisableRequested returns null and onDisabled reconciles component after delay`() {
        val receiver = NightzukuDeviceAdminReceiver()
        assertNull(receiver.onDisableRequested(context, Intent()))

        receiver.onDisabled(context, Intent())
        // Component is not disabled synchronously inside onDisabled
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            context.packageManager.getComponentEnabledSetting(admin)
        )

        ShadowLooper.idleMainLooper(600L, TimeUnit.MILLISECONDS)
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            context.packageManager.getComponentEnabledSetting(admin)
        )
    }

    private fun wrapWithServices(
        base: Context,
        customDpm: DevicePolicyManager,
        customUserManager: UserManager
    ): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this

        override fun getSystemService(name: String): Any? = when (name) {
            Context.DEVICE_POLICY_SERVICE -> customDpm
            Context.USER_SERVICE -> customUserManager
            else -> super.getSystemService(name)
        }
    }
}
