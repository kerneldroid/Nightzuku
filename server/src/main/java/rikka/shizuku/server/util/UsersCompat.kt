package rikka.shizuku.server.util

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.UserInfo
import android.os.Build
import android.os.IBinder
import android.os.IInterface
import android.os.IUserManager
import android.os.RemoteException
import android.os.ServiceManager
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import rikka.hidden.compat.UserManagerApis
import rikka.hidden.compat.util.SystemServiceBinder
import rikka.shizuku.common.util.PlatformUsers
import rikka.shizuku.server.ManagerIdentity

/**
 * Multi-user enumeration and foreground user resolution helpers compatible with Android 17+.
 *
 * Android 17 narrowed `IUserManager.getUsers` to the single-boolean signature
 * `getUsers(boolean excludeDying)`, causing 3-boolean hidden-compat calls to throw
 * `NoSuchMethodError` (an `IncompatibleClassChangeError`).
 */
object UsersCompat {

    private const val API_ANDROID_17 = 37

    private enum class GetUsersMode {
        THREE_ARG,
        SINGLE_ARG
    }

    private val LOGGER = Logger("UsersCompat")

    private val userManagerBinder = SystemServiceBinder<IUserManager>(Context.USER_SERVICE) {
        IUserManager.Stub.asInterface(it)
    }

    @Volatile
    private var resolvedGetUsersMode: GetUsersMode? = null

    @Volatile
    private var cachedActivityManager: Any? = null

    @Volatile
    private var cachedGetCurrentUserMethod: Method? = null

    @Volatile
    private var cachedGetProfileParentMethod: Method? = null

    @JvmStatic
    @Throws(RemoteException::class)
    fun getUsers(
        excludePartial: Boolean = true,
        excludeDying: Boolean = true,
        excludePreCreated: Boolean = true,
        singleArgFallback: (Boolean) -> List<UserInfo> = { dying ->
            userManagerBinder.get()?.getUsers(dying).orEmpty()
        }
    ): List<UserInfo> = getUsersInternal(
        excludePartial = excludePartial,
        excludeDying = excludeDying,
        excludePreCreated = excludePreCreated,
        sdkInt = Build.VERSION.SDK_INT,
        singleArgFallback = singleArgFallback
    )

    @Throws(RemoteException::class)
    internal fun getUsersInternal(
        excludePartial: Boolean = true,
        excludeDying: Boolean = true,
        excludePreCreated: Boolean = true,
        sdkInt: Int = Build.VERSION.SDK_INT,
        singleArgFallback: (Boolean) -> List<UserInfo> = { dying ->
            userManagerBinder.get()?.getUsers(dying).orEmpty()
        }
    ): List<UserInfo> {
        val preferred = resolvedGetUsersMode ?: if (sdkInt < Build.VERSION_CODES.R || sdkInt >= API_ANDROID_17) {
            GetUsersMode.SINGLE_ARG
        } else {
            GetUsersMode.THREE_ARG
        }

        return if (preferred == GetUsersMode.SINGLE_ARG) {
            try {
                val users = filterSingleArgUsers(
                    singleArgFallback(excludeDying),
                    excludePartial = excludePartial,
                    excludePreCreated = excludePreCreated
                )
                resolvedGetUsersMode = GetUsersMode.SINGLE_ARG
                users
            } catch (_: IncompatibleClassChangeError) {
                val users = UserManagerApis.getUsers(excludePartial, excludeDying, excludePreCreated)
                resolvedGetUsersMode = GetUsersMode.THREE_ARG
                users
            }
        } else {
            try {
                val users = UserManagerApis.getUsers(excludePartial, excludeDying, excludePreCreated)
                resolvedGetUsersMode = GetUsersMode.THREE_ARG
                users
            } catch (_: IncompatibleClassChangeError) {
                val users = filterSingleArgUsers(
                    singleArgFallback(excludeDying),
                    excludePartial = excludePartial,
                    excludePreCreated = excludePreCreated
                )
                resolvedGetUsersMode = GetUsersMode.SINGLE_ARG
                users
            }
        }
    }

    internal fun resetGetUsersModeForTest() {
        resolvedGetUsersMode = null
    }

    private fun filterSingleArgUsers(
        users: List<UserInfo>,
        excludePartial: Boolean,
        excludePreCreated: Boolean
    ): List<UserInfo> {
        if (!excludePartial && !excludePreCreated) return users
        return users.filter { user ->
            (!excludePartial || !PlatformUsers.isPartialUser(user)) &&
                (!excludePreCreated || !PlatformUsers.isPreCreatedUser(user))
        }
    }

    @JvmStatic
    fun getUserIdsNoThrow(): List<Int> {
        val fallbackUserId = ManagerIdentity.userId
        return try {
            val users = getUsers(excludePartial = true, excludeDying = true, excludePreCreated = true)
            val ids = LinkedHashSet<Int>(users.size)
            for (user in users) {
                ids.add(user.id)
            }
            if (ids.isEmpty()) listOf(fallbackUserId) else ids.toList()
        } catch (t: Throwable) {
            LOGGER.w(t, "Failed to enumerate users, falling back to user %d", fallbackUserId)
            ServerSmartLogCollector.recordQprCompatFailure(
                operationName = "GET_USERS",
                serviceName = Context.USER_SERVICE,
                interfaceName = "android.os.IUserManager",
                targetProxy = runCatching { userManagerBinder.get() }.getOrNull(),
                triedCandidates = "getUsers(boolean,boolean,boolean); getUsers(boolean)",
                methodKeywords = listOf("getUsers", "getUserInfo", "getAliveUsers"),
                failure = t
            )
            listOf(fallbackUserId)
        }
    }

    @JvmStatic
    fun getUserInfo(userId: Int): UserInfo? {
        return try {
            UserManagerApis.getUserInfo(userId)
        } catch (t: Throwable) {
            LOGGER.w(t, "getUserInfo(%d) failed", userId)
            null
        }
    }

    fun getProfileParentId(userId: Int): Int? = runCatching {
        val service = userManagerBinder.get() ?: return@runCatching null
        val method = cachedGetProfileParentMethod ?: IUserManager::class.java
            .getMethod("getProfileParent", Int::class.javaPrimitiveType)
            .also { cachedGetProfileParentMethod = it }
        val parent = method.invoke(service, userId) as? UserInfo
        parent?.id
    }.getOrNull()

    @Synchronized
    fun invalidateActivityManager() {
        cachedActivityManager = null
    }

    @SuppressLint("SoonBlockedPrivateApi", "PrivateApi")
    @Synchronized
    @Throws(Exception::class)
    private fun resolveActivityManager(): Any {
        cachedActivityManager?.let { cached ->
            val alive = (cached as? IInterface)?.asBinder()?.pingBinder() ?: true
            if (alive) {
                return cached
            }
            cachedActivityManager = null
        }
        val resolved = try {
            val binder = ServiceManager.getService(Context.ACTIVITY_SERVICE)
                ?: throw IllegalStateException("activity service unavailable")
            val stubClass = Class.forName("android.app.IActivityManager\$Stub")
            stubClass.getDeclaredMethod("asInterface", IBinder::class.java).invoke(null, binder)
        } catch (_: ClassNotFoundException) {
            Class.forName("android.app.ActivityManagerNative")
                .getDeclaredMethod("getDefault")
                .invoke(null)
        } ?: throw IllegalStateException("IActivityManager proxy is null")
        cachedActivityManager = resolved
        return resolved
    }

    @Synchronized
    @Throws(Exception::class)
    private fun resolveGetCurrentUserMethod(): Method {
        cachedGetCurrentUserMethod?.let { return it }
        val method = Class.forName("android.app.IActivityManager").getMethod("getCurrentUser")
        cachedGetCurrentUserMethod = method
        return method
    }

    /**
     * Returns the foreground Android user ID currently displayed on screen, or `null` if it
     * cannot be determined. Retries once after invalidating the cached proxy in case
     * `system_server` restarted.
     */
    @JvmStatic
    fun getForegroundUserId(): Int? {
        repeat(2) { attempt ->
            try {
                val am = resolveActivityManager()
                val userInfo = resolveGetCurrentUserMethod().invoke(am) as? UserInfo
                return userInfo?.id
            } catch (t: Throwable) {
                val cause = (t as? InvocationTargetException)?.targetException ?: t
                if (attempt == 0) {
                    invalidateActivityManager()
                } else {
                    LOGGER.w(cause, "Unable to read foreground user ID")
                    ServerSmartLogCollector.recordQprCompatFailure(
                        operationName = "GET_CURRENT_USER",
                        serviceName = Context.ACTIVITY_SERVICE,
                        interfaceName = "android.app.IActivityManager",
                        targetProxy = cachedActivityManager,
                        triedCandidates = "IActivityManager.getCurrentUser()",
                        methodKeywords = listOf("getCurrentUser", "getCurrentUserId"),
                        failure = cause
                    )
                }
            }
        }
        return null
    }

    @JvmStatic
    fun isUserForeground(userId: Int): Boolean {
        val fg = getForegroundUserId() ?: return userId == ManagerIdentity.userId
        return fg == userId
    }
}
