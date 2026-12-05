package moe.shizuku.manager.utils

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.SystemProperties
import android.os.UserManager
import java.io.File
import rikka.shizuku.common.util.PlatformUsers

object EnvironmentUtils {

    @JvmStatic
    fun isWatch(context: Context): Boolean {
        return (context.getSystemService(UiModeManager::class.java).currentModeType
                == Configuration.UI_MODE_TYPE_WATCH)
    }

    @JvmStatic
    fun isTV(context: Context): Boolean {
        return (context.getSystemService(UiModeManager::class.java).currentModeType
                == Configuration.UI_MODE_TYPE_TELEVISION)
    }

    fun canStartServer(context: Context): Boolean {
        val userId = UserHandleCompat.myUserId()
        return when (PlatformUsers.isHeadlessSystemUserMode()) {
            false -> userId == 0
            true -> userId > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && runCatching {
                context.getSystemService(UserManager::class.java)?.isAdminUser == true
            }.getOrDefault(false)
            null -> false
        }
    }

    // Do not replace a working TLS debugging session with legacy TCP on headless devices.
    fun supportsLegacyAdbTcp(): Boolean = PlatformUsers.isHeadlessSystemUserMode() == false

    fun isRooted(): Boolean {
        return System.getenv("PATH")?.split(File.pathSeparatorChar)?.find { File("$it/su").exists() } != null
    }

    fun getAdbTcpPort(): Int {
        if (!supportsLegacyAdbTcp()) return -1
        var port = SystemProperties.getInt("service.adb.tcp.port", -1)
        if (port == -1) port = SystemProperties.getInt("persist.adb.tcp.port", -1)
        return port
    }

    @JvmStatic
    fun isUserUnlocked(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return true
        return runCatching {
            context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
        }.getOrDefault(false)
    }
}
