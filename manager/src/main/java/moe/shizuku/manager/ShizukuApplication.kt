package moe.shizuku.manager

import moe.shizuku.manager.session.OfflineRestart
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import com.topjohnwu.superuser.Shell
import moe.shizuku.manager.admin.DeviceAdminRecovery
import moe.shizuku.manager.control.ControlPolicyStore
import moe.shizuku.manager.ktx.logd
import moe.shizuku.manager.management.ManagementIconLoader
import moe.shizuku.manager.nightdog.NightDogClient
import moe.shizuku.manager.utils.SmartLogManager
import kerneldroid.nightzuku.util.HiddenApiIntrospector
import rikka.core.util.BuildUtils.atLeast30
import rikka.material.app.LocaleDelegate

lateinit var application: ShizukuApplication

class ShizukuApplication : Application() {

    companion object {

        init {
            logd("ShizukuApplication", "init")

            Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_REDIRECT_STDERR))
            if (Build.VERSION.SDK_INT >= 28) {
                HiddenApiIntrospector.exemptHiddenApis()
            }
            if (atLeast30) {
                System.loadLibrary("adb")
            }
        }
    }

    private fun init(context: Context) {
        ShizukuSettings.initialize(context)
        ControlPolicyStore.initialize(context)
        SmartLogManager.init(context)
        LocaleDelegate.defaultLocale = ShizukuSettings.getLocale()
        AppCompatDelegate.setDefaultNightMode(ShizukuSettings.getNightMode())
        OfflineRestart.initialize()
        NightDogClient.init(context)
        DeviceAdminRecovery.reconcileReceiverState(context)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // UI_HIDDEN is delivered on modern Android; older releases can also signal RUNNING_LOW.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) ManagementIconLoader.trim()
    }

    override fun onCreate() {
        super.onCreate()
        application = this
        init(this)
    }

}
