package moe.shizuku.manager

import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import moe.shizuku.manager.app.ThemeHelper
import moe.shizuku.manager.utils.EnvironmentUtils
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun `ShizukuSettings consumeStubNotice returns true twice then permanently false`() {
        assertTrue(ShizukuSettings.consumeStubNotice())
        assertTrue(ShizukuSettings.consumeStubNotice())
        assertFalse(ShizukuSettings.consumeStubNotice())
        assertFalse(ShizukuSettings.consumeStubNotice())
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

    @Test
    fun `ThemeHelper defaults black night theme to true on Watch and respects explicit override`() {
        assertFalse(ThemeHelper.isBlackNightTheme(context))

        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        shadowOf(uiModeManager).currentModeType = Configuration.UI_MODE_TYPE_WATCH
        assertTrue(ThemeHelper.isBlackNightTheme(context))

        ShizukuSettings.getPreferences().edit().putBoolean(ThemeHelper.KEY_BLACK_NIGHT_THEME, false).commit()
        assertFalse(ThemeHelper.isBlackNightTheme(context))
    }

    @Test
    fun `ThemeHelper resolves black overlay only when both black theme and night mode are active`() {
        ShizukuSettings.getPreferences().edit().putBoolean(ThemeHelper.KEY_BLACK_NIGHT_THEME, true).commit()

        assertEquals("DEFAULT", ThemeHelper.getTheme(context))
        assertEquals(R.style.ThemeOverlay, ThemeHelper.getThemeStyleRes(context))

        context.resources.configuration.uiMode =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                Configuration.UI_MODE_NIGHT_YES
        assertEquals("BLACK", ThemeHelper.getTheme(context))
        assertEquals(R.style.ThemeOverlay_Black, ThemeHelper.getThemeStyleRes(context))
    }

    @Test
    fun `EnvironmentUtils distinguishes Watch, TV, and normal form factors`() {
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
}
