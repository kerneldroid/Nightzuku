@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package moe.shizuku.manager.settings

import android.app.Application
import android.os.Looper
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.descendants
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ui.compose.TvShizukuTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
class TvSettingsNavigationTest {
    @Test
    fun remoteMovesBetweenRailAndCurrentSection() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        val activity = controller.get()
        ShizukuSettings.initialize(activity.applicationContext)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(Dispatchers.Main + clock)
        CoroutineScope(Dispatchers.Main + clock).launch { recomposer.runRecomposeAndApplyChanges() }
        activity.setTheme(android.R.style.Theme_Material_NoActionBar_Fullscreen)
        controller.setup().windowFocusChanged(true)
        try {
            activity.setContent(parent = recomposer) {
                TvShizukuTheme {
                    TvSettingsScreen(rememberSettingsUiState(activity), null, "English", "Light", {}, {})
                }
            }
            val decor = activity.window.decorView as ViewGroup
            val root = decor.descendants.filterIsInstance<ViewRootForTest>().first()
            fun expectFocus(label: Int) {
                repeat(10) {
                    Snapshot.sendApplyNotifications()
                    clock.sendFrame(android.os.SystemClock.uptimeMillis() * 1_000_000L)
                    shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
                    root.measureAndLayoutForTest()
                    root.view.invalidate()
                }
                val focused = focusedLabel(root.semanticsOwner.rootSemanticsNode)
                assertEquals(activity.getString(label), focused)
            }
            fun press(key: Int) {
                root.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                root.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            }

            expectFocus(R.string.settings_startup)
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            expectFocus(R.string.settings_adb_options_section)
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            expectFocus(R.string.offline_title)
            press(KeyEvent.KEYCODE_DPAD_LEFT)
            expectFocus(R.string.settings_adb_options_section)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            expectFocus(R.string.offline_title)
            activity.onBackPressedDispatcher.onBackPressed()
            expectFocus(R.string.settings_adb_options_section)
        } finally {
            recomposer.cancel()
            controller.pause().stop().destroy()
        }
    }

    private fun focusedLabel(node: SemanticsNode): String? {
        if (node.config.getOrNull(SemanticsProperties.Focused) == true) {
            return node.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
        }
        return node.children.firstNotNullOfOrNull(::focusedLabel)
    }
}
