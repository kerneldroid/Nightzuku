package rikka.shizuku.common.util

import android.content.Context
import android.content.pm.UserInfo
import android.os.Build
import android.os.IUserManager
import android.os.ServiceManager
import android.os.UserManager
import java.lang.reflect.InvocationTargetException

object PlatformUsers {
    internal const val USER_NULL = -10000

    internal const val FLAG_ADMIN = 0x00000002
    internal const val FLAG_GUEST = 0x00000004
    internal const val FLAG_RESTRICTED = 0x00000008
    internal const val FLAG_MANAGED_PROFILE = 0x00000020
    internal const val FLAG_DISABLED = 0x00000040
    internal const val FLAG_EPHEMERAL = 0x00000100
    internal const val FLAG_DEMO = 0x00000200
    internal const val FLAG_FULL = 0x00000400
    internal const val FLAG_PROFILE = 0x00001000
    internal const val FLAG_MAIN = 0x00004000

    private const val REQUIRED_FALLBACK_ADMIN_FLAGS = FLAG_FULL or FLAG_ADMIN
    private const val DISALLOWED_FALLBACK_ADMIN_FLAGS =
        FLAG_PROFILE or FLAG_MANAGED_PROFILE or FLAG_GUEST or
            FLAG_RESTRICTED or FLAG_DISABLED or FLAG_EPHEMERAL or FLAG_DEMO

    internal data class UserCandidate(val id: Int, val flags: Int)

    fun isHeadlessSystemUserMode(): Boolean? = runCatching {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && UserManager.isHeadlessSystemUserMode()
    }.getOrNull()

    /**
     * Android's designated main user owns Nightzuku on headless devices, falling back to the
     * lowest-ID full non-profile admin user only when Android confirms no main user is set
     * (e.g. Googlebook OS). Call this from a privileged process. The app UID, foreground user
     * and first installed copy cannot establish ownership. See AOSP IUserManager.getMainUserId().
     */
    fun resolveManagerUserId(): Int? = selectManagerUser(
        headless = isHeadlessSystemUserMode(),
        mainUser = {
            val service = getUserManagerService() ?: return@selectManagerUser null
            queryMainUserId(service)
        },
        users = {
            val service = getUserManagerService() ?: return@selectManagerUser null
            queryUsers(service)
        }
    )

    private fun getUserManagerService(): IUserManager? =
        IUserManager.Stub.asInterface(ServiceManager.getService(Context.USER_SERVICE))

    private fun queryMainUserId(service: IUserManager): Int? {
        return try {
            IUserManager::class.java.getMethod("getMainUserId").invoke(service) as? Int
        } catch (_: NoSuchMethodException) {
            USER_NULL
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    private fun queryUsers(service: IUserManager): List<UserCandidate>? {
        val rawUsers = try {
            try {
                IUserManager::class.java
                    .getMethod(
                        "getUsers",
                        Boolean::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType
                    )
                    .invoke(service, true, true, true)
            } catch (_: NoSuchMethodException) {
                IUserManager::class.java
                    .getMethod("getUsers", Boolean::class.javaPrimitiveType)
                    .invoke(service, true)
            }
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
        val list = rawUsers as? List<*> ?: return null
        return list.mapNotNull { entry ->
            val info = entry as? UserInfo ?: return@mapNotNull null
            UserCandidate(info.id, info.flags)
        }
    }

    internal fun selectManagerUser(headless: Boolean?, mainUser: () -> Int?): Int? =
        selectManagerUser(headless, mainUser) { null }

    internal fun selectManagerUser(
        headless: Boolean?,
        mainUser: () -> Int?,
        users: () -> List<UserCandidate>?
    ): Int? = when (headless) {
        false -> 0
        true -> runCatching {
            when (val designated = mainUser()) {
                null -> null
                USER_NULL -> selectFallbackAdminUser(users().orEmpty())
                else -> designated.takeIf { it > 0 }
            }
        }.getOrNull()
        null -> null
    }

    internal fun selectFallbackAdminUser(users: List<UserCandidate>): Int? {
        val mainCandidate = users
            .filter { it.id > 0 && (it.flags and FLAG_MAIN) != 0 && (it.flags and FLAG_DISABLED) == 0 }
            .minByOrNull { it.id }
        if (mainCandidate != null) {
            return mainCandidate.id
        }
        return users
            .filter {
                it.id > 0 &&
                    (it.flags and REQUIRED_FALLBACK_ADMIN_FLAGS) == REQUIRED_FALLBACK_ADMIN_FLAGS &&
                    (it.flags and DISALLOWED_FALLBACK_ADMIN_FLAGS) == 0
            }
            .minByOrNull { it.id }
            ?.id
    }
}
