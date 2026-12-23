package moe.shizuku.manager.settings

import android.app.Application
import android.content.ComponentName
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.control.ControlClient
import moe.shizuku.manager.control.ControlConfig
import moe.shizuku.manager.control.ControlDialogs
import moe.shizuku.manager.control.ControlSnapshot
import moe.shizuku.manager.receiver.BootCompleteReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DeviceSettingsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var state: SettingsUiState

    @Before
    fun setUp() {
        ShizukuSettings.initialize(app)
        val prefs = ShizukuSettings.getPreferences()
        prefs.edit().clear().commit()
        state = SettingsUiState(app, ComponentName(app, BootCompleteReceiver::class.java),
            prefs, CoroutineScope(Dispatchers.Main), isRooted = true)
    }

    private fun rows(build: DeviceRows.() -> Unit): List<DeviceRow> {
        val rows = DeviceRows(app).apply(build).rows
        assertTrue(rows.isNotEmpty())
        assertEquals(rows.size, rows.distinctBy { it.id }.size)
        assertTrue(rows.first().activate != null)
        return rows
    }

    @Test
    fun everyPhoneRouteOpensAnAppropriateSection() {
        assertEquals(DevicePage.APPEARANCE, DevicePage.from(SettingsCategory.LANGUAGE))
        assertEquals(DevicePage.SECURITY, DevicePage.from(SettingsCategory.SECURITY))
        assertEquals(DevicePage.BOOT, DevicePage.from(SettingsCategory.STARTUP))
        assertEquals(DevicePage.AUTOMATION, DevicePage.from(SettingsCategory.AUTOMATION))
        assertEquals(DevicePage.APPEARANCE, DevicePage.from(SettingsCategory.APPEARANCE))
    }

    @Test
    fun startupOnlyOffersWirelessOptionsForWirelessBoot() {
        state.startOnBoot = false
        assertEquals(1, rows { startup(state) }.size)
        state.startOnBoot = true
        state.bootLaunchMethod = ShizukuSettings.LaunchMethod.ROOT
        assertEquals(2, rows { startup(state) }.size)
        state.bootLaunchMethod = ShizukuSettings.LaunchMethod.ADB
        val wireless = rows { startup(state) }
        assertEquals(5, wireless.size)
        wireless.single { it.id == R.string.settings_boot_retries_title.toString() }.activate!!()
        assertTrue(state.showBootRetriesDialog)
    }

    @Test
    fun unsupportedTcpHidesThePortEvenWithAnOldPreference() {
        state.adbTcpMode = true
        val compact = rows { adb(state, "Off", legacyTcp = false) }
        assertEquals(3, compact.size)
        compact.first().activate!!()
        assertTrue(state.showOfflineDialog)
        assertEquals(5, rows { adb(state, "Off", legacyTcp = true) }.size)
        state.adbTcpMode = false
        assertEquals(4, rows { adb(state, "Off", legacyTcp = true) }.size)
    }

    @Test
    fun primaryAndBlockedProfilesRemainReadOnly() {
        state.serverRunning = false
        assertEquals(R.string.settings_security_server_stopped_title.toString(), rows { security(state) }.first().id)
        state.serverRunning = true
        state.securityPolicy = SecurityPolicyState(blockIsolatedProfiles = true)
        val owner = DeviceUserEntry(0, "Owner", DeviceUserEntry.KIND_PRIMARY, true)
        val isolated = DeviceUserEntry(10, "Private", DeviceUserEntry.KIND_ISOLATED_CONTAINER, false)
        val work = DeviceUserEntry(11, "Work", DeviceUserEntry.KIND_WORK_PROFILE, true)
        state.deviceUsers = listOf(owner, isolated, work)
        val controls = rows { security(state) }.associateBy { it.id }
        assertNull(controls.getValue("user-0").activate)
        assertNull(controls.getValue("user-10").activate)
        assertNotNull(controls.getValue("user-11").activate)
        controls.getValue(R.string.settings_security_delivery_mode_title.toString()).activate!!()
        assertTrue(state.showDeliveryModeDialog)
        val policy = state.securityPolicy.copy(allowWorkProfile = true,
            allowSecondaryUsers = true, allowedUserIds = setOf(11, 12))
        assertEquals(policy, policy.withUserAccess(owner, false))
        assertEquals(policy, policy.withUserAccess(isolated, true))
        val revoked = policy.withUserAccess(work, false)
        assertFalse(revoked.allowWorkProfile)
        assertTrue(revoked.allowSecondaryUsers)
        assertEquals(setOf(12), revoked.allowedUserIds)
    }

    @Test
    fun automationKeepsIssuerDialogsOffTheWatchAndHidesInactivePolicy() {
        val controls = ControlDialogs()
        val disabled = ControlSnapshot()
        assertEquals(1, rows { automation(disabled, controls) }.size)
        val enabled = ControlSnapshot(config = ControlConfig(enabled = true, allowBroadcastIntents = false),
            clients = listOf(ControlClient("abc", "Test")))
        val tv = rows { automation(enabled, controls) }
        val watch = rows { automation(enabled, null) }
        assertFalse(tv.any { it.id == R.string.settings_automation_require_hmac_title.toString() })
        assertFalse(watch.any { it.id == R.string.settings_automation_action_new_key.toString() })
        assertTrue(watch.single { it.id == "client-abc" }.checked == true)
        tv.single { it.id == "client-abc" }.activate!!()
        assertEquals("abc", controls.managingClient?.keyId)
        val broadcasts = enabled.copy(config = enabled.config.copy(allowBroadcastIntents = true))
        assertTrue(rows { automation(broadcasts, controls) }
            .any { it.id == R.string.settings_automation_strict_sender_title.toString() })
    }

    @Test
    fun appearanceHidesBlackThemeInLightModeAndKeepsLanguageReachable() {
        state.nightMode = AppCompatDelegate.MODE_NIGHT_NO
        val light = rows { appearance(state, "en", "Light") }
        assertFalse(light.any { it.id == R.string.settings_black_night_theme.toString() })
        light.first().activate!!()
        assertTrue(state.showLanguageDialog)
        state.nightMode = AppCompatDelegate.MODE_NIGHT_YES
        assertEquals(light.size + 1, rows { appearance(state, "en", "Dark") }.size)
    }
}
