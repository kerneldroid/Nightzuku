package rikka.shizuku.common.util

import android.content.Context
import android.os.Build
import android.os.IUserManager
import android.os.ServiceManager
import android.os.UserManager

object PlatformUsers {
    fun isHeadlessSystemUserMode(): Boolean? = runCatching {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && UserManager.isHeadlessSystemUserMode()
    }.getOrNull()

    /**
     * Android's designated main user owns Nightzuku on headless devices. Call this from a
     * privileged process. The app UID, foreground user and first installed copy cannot establish
     * ownership. See AOSP IUserManager.getMainUserId().
     */
    fun resolveManagerUserId(): Int? = selectManagerUser(isHeadlessSystemUserMode()) {
        val service = IUserManager.Stub.asInterface(ServiceManager.getService(Context.USER_SERVICE))
            ?: return@selectManagerUser null
        IUserManager::class.java.getMethod("getMainUserId").invoke(service) as? Int
    }

    internal fun selectManagerUser(headless: Boolean?, mainUser: () -> Int?): Int? = when (headless) {
        false -> 0
        true -> runCatching { mainUser()?.takeIf { it > 0 } }.getOrNull()
        null -> null
    }
}
