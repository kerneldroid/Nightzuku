package moe.shizuku.manager

import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.app.ThemeHelper
import moe.shizuku.manager.model.ServiceStatus
import moe.shizuku.manager.utils.EnvironmentUtils
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ManagerCoreEdgeCasesTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun setUp() {
        ShizukuSettings.initialize(context)
        ShizukuSettings.getPreferences().edit().clear().commit()
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        shadowOf(uiModeManager).currentModeType = Configuration.UI_MODE_TYPE_NORMAL
        context.resources.configuration.uiMode =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                Configuration.UI_MODE_NIGHT_NO
    }

    @After
    fun tearDown() {
        ShizukuSettings.getPreferences().edit().clear().commit()
    }

    // --- ServiceStatus ---

    @Test
    fun `ServiceStatus defaults to stopped and reports not running without live binder`() {
        val defaultStatus = ServiceStatus()
        assertEquals(-1, defaultStatus.uid)
        assertEquals(-1, defaultStatus.apiVersion)
        assertEquals(-1, defaultStatus.patchVersion)
        assertNull(defaultStatus.seContext)
        assertFalse(defaultStatus.permission)
        assertFalse(defaultStatus.isRunning)

        // Even with a valid shell/root uid, isRunning requires an active binder ping.
        val shellStatus = ServiceStatus(uid = 2000, apiVersion = 13, patchVersion = 6, seContext = "u:r:shell:s0", permission = true)
        assertFalse(shellStatus.isRunning)
        assertEquals(shellStatus, defaultStatus.copy(uid = 2000, apiVersion = 13, patchVersion = 6, seContext = "u:r:shell:s0", permission = true))
    }

    // --- ShizukuSettings ---

    @Test
    fun `ShizukuSettings consumeStubNotice returns true twice then permanently false`() {
        assertTrue(ShizukuSettings.consumeStubNotice())
        assertTrue(ShizukuSettings.consumeStubNotice())
        assertFalse(ShizukuSettings.consumeStubNotice())
        assertFalse(ShizukuSettings.consumeStubNotice())
    }

    @Test
    fun `ShizukuSettings clamps boot timeout, boot retries, and ADB TCP port bounds`() {
        assertEquals(ShizukuSettings.DEFAULT_BOOT_DISCOVERY_TIMEOUT_SECONDS, ShizukuSettings.getBootDiscoveryTimeoutSeconds())
        ShizukuSettings.setBootDiscoveryTimeoutSeconds(1)
        assertEquals(10, ShizukuSettings.getBootDiscoveryTimeoutSeconds())
        ShizukuSettings.setBootDiscoveryTimeoutSeconds(999)
        assertEquals(120, ShizukuSettings.getBootDiscoveryTimeoutSeconds())

        assertEquals(ShizukuSettings.DEFAULT_BOOT_MAX_RETRIES, ShizukuSettings.getBootMaxRetries())
        ShizukuSettings.setBootMaxRetries(0)
        assertEquals(1, ShizukuSettings.getBootMaxRetries())
        ShizukuSettings.setBootMaxRetries(50)
        assertEquals(10, ShizukuSettings.getBootMaxRetries())

        assertEquals(ShizukuSettings.DEFAULT_ADB_TCP_PORT, ShizukuSettings.getAdbTcpPort())
        ShizukuSettings.setAdbTcpPort(80)
        assertEquals(ShizukuSettings.MIN_ADB_TCP_PORT, ShizukuSettings.getAdbTcpPort())
        ShizukuSettings.setAdbTcpPort(70000)
        assertEquals(ShizukuSettings.MAX_ADB_TCP_PORT, ShizukuSettings.getAdbTcpPort())
    }

    @Test
    fun `ShizukuSettings resolveBootLaunchMethod falls back to ADB when not rooted`() {
        ShizukuSettings.setLastLaunchMode(LaunchMethod.ROOT)
        assertEquals(LaunchMethod.ADB, ShizukuSettings.resolveBootLaunchMethod(isRooted = false))
        assertEquals(LaunchMethod.ROOT, ShizukuSettings.resolveBootLaunchMethod(isRooted = true))

        ShizukuSettings.setLastLaunchMode(LaunchMethod.UNKNOWN)
        assertEquals(LaunchMethod.ADB, ShizukuSettings.resolveBootLaunchMethod(isRooted = true))
    }

    @Test
    fun `ShizukuSettings getLocale handles SYSTEM, empty, and explicit BCP-47 tags`() {
        val systemDefault = Locale.getDefault()
        assertEquals(systemDefault, ShizukuSettings.getLocale())

        ShizukuSettings.getPreferences().edit().putString(ShizukuSettings.LANGUAGE, "SYSTEM").commit()
        assertEquals(systemDefault, ShizukuSettings.getLocale())

        ShizukuSettings.getPreferences().edit().putString(ShizukuSettings.LANGUAGE, "").commit()
        assertEquals(systemDefault, ShizukuSettings.getLocale())

        ShizukuSettings.getPreferences().edit().putString(ShizukuSettings.LANGUAGE, "ru").commit()
        assertEquals(Locale.forLanguageTag("ru"), ShizukuSettings.getLocale())
    }

    // --- ThemeHelper ---

    @Test
    fun `ThemeHelper defaults black night theme to true on Watch and false on Phone`() {
        assertFalse(ThemeHelper.isBlackNightTheme(context))

        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        shadowOf(uiModeManager).currentModeType = Configuration.UI_MODE_TYPE_WATCH
        assertTrue(ThemeHelper.isBlackNightTheme(context))

        // Explicit preference overrides the Watch default.
        ShizukuSettings.getPreferences().edit().putBoolean(ThemeHelper.KEY_BLACK_NIGHT_THEME, false).commit()
        assertFalse(ThemeHelper.isBlackNightTheme(context))
    }

    @Test
    fun `ThemeHelper resolves black overlay only when both black theme and night mode are active`() {
        ShizukuSettings.getPreferences().edit().putBoolean(ThemeHelper.KEY_BLACK_NIGHT_THEME, true).commit()

        // Daytime configuration -> default overlay
        assertEquals("DEFAULT", ThemeHelper.getTheme(context))
        assertEquals(R.style.ThemeOverlay, ThemeHelper.getThemeStyleRes(context))

        // Night mode active -> black overlay
        context.resources.configuration.uiMode =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                Configuration.UI_MODE_NIGHT_YES
        assertEquals("BLACK", ThemeHelper.getTheme(context))
        assertEquals(R.style.ThemeOverlay_Black, ThemeHelper.getThemeStyleRes(context))
    }

    @Test
    fun `ThemeHelper isUsingSystemColor honors preference on API 31+`() {
        assertTrue(ThemeHelper.isUsingSystemColor())
        ShizukuSettings.getPreferences().edit().putBoolean(ThemeHelper.KEY_USE_SYSTEM_COLOR, false).commit()
        assertFalse(ThemeHelper.isUsingSystemColor())
    }

    // --- EnvironmentUtils ---

    @Test
    fun `EnvironmentUtils detects Watch, TV, and normal form factors accurately`() {
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager

        shadowOf(uiModeManager).currentModeType = Configuration.UI_MODE_TYPE_NORMAL
        assertFalse(EnvironmentUtils.isWatch(context))
        assertFalse(EnvironmentUtils.isTV(context))

        shadowOf(uiModeManager).currentModeType = Configuration.UI_MODE_TYPE_WATCH
        assertTrue(EnvironmentUtils.isWatch(context))
        assertFalse(EnvironmentUtils.isTV(context))

        shadowOf(uiModeManager).currentModeType = Configuration.UI_MODE_TYPE_TELEVISION
        assertFalse(EnvironmentUtils.isWatch(context))
        assertTrue(EnvironmentUtils.isTV(context))
    }

    @Test
    fun `EnvironmentUtils isUserUnlocked reflects UserManager lock state`() {
        val userManager = context.getSystemService(UserManager::class.java)!!
        shadowOf(userManager).setUserUnlocked(true)
        assertTrue(EnvironmentUtils.isUserUnlocked(context))

        shadowOf(userManager).setUserUnlocked(false)
        assertFalse(EnvironmentUtils.isUserUnlocked(context))
    }
}
