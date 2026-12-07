package moe.shizuku.manager.utils

import moe.shizuku.manager.utils.Logger.LOGGER

import android.annotation.SuppressLint
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.IBinder
import android.os.IInterface
import android.os.RemoteException
import android.os.ServiceManager
import rikka.hidden.compat.PackageManagerApis
import rikka.hidden.compat.PermissionManagerApis
import rikka.hidden.compat.util.SystemServiceBinder
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.common.util.InstalledPackagesCompat
import rikka.shizuku.server.util.UsersCompat
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

@SuppressLint("BlockedPrivateApi", "PrivateApi", "DiscouragedPrivateApi")
object ShizukuSystemApis {

    private const val PERSISTENT_DEVICE_ID = "default:0"
    private const val DEVICE_ID_DEFAULT = 0
    private const val REVOKE_REASON = "shizuku"

    @Volatile
    private var sPackageManager: Any? = null
    @Volatile
    private var sPackageManagerClass: Class<*>? = null
    @Volatile
    private var getInstalledPackagesMethod: Method? = null
    @Volatile
    private var getPackageInfoMethod: Method? = null
    @Volatile
    private var getApplicationInfoMethod: Method? = null
    @Volatile
    private var pmCheckPermissionMethod: Method? = null

    @Volatile
    private var sPermissionManager: Any? = null
    @Volatile
    private var sPermissionManagerClass: Class<*>? = null
    @Volatile
    private var grantRuntimePermissionMethod: Method? = null
    @Volatile
    private var revokeRuntimePermissionMethod: Method? = null
    @Volatile
    private var checkPermissionMethod: Method? = null

    init {
        SystemServiceBinder.setOnGetBinderListener {
            return@setOnGetBinderListener ShizukuBinderWrapper(it)
        }
    }

    private fun isProxyAlive(proxy: Any?): Boolean {
        val binder = (proxy as? IInterface)?.asBinder() ?: return false
        return runCatching { binder.pingBinder() }.getOrDefault(false)
    }

    private fun isDeadObject(t: Throwable?): Boolean {
        var cur = t
        while (cur != null) {
            if (cur is DeadObjectException) return true
            cur = cur.cause
        }
        return false
    }

    @Synchronized
    internal fun invalidatePackageManager(expected: Any? = null) {
        if (expected == null || sPackageManager === expected) {
            sPackageManager = null
        }
    }

    @Synchronized
    internal fun invalidatePermissionManager(expected: Any? = null) {
        if (expected == null || sPermissionManager === expected) {
            sPermissionManager = null
        }
    }

    private fun invalidateCachedProxy(target: Any?) {
        if (target == null) return
        invalidatePackageManager(target)
        invalidatePermissionManager(target)
    }

    @Volatile
    internal var pingBinderProvider: () -> Boolean = { Shizuku.pingBinder() }

    private inline fun <T> withDeadProxyRetry(block: () -> T): T {
        return try {
            block()
        } catch (t: Throwable) {
            if (isDeadObject(t) && pingBinderProvider()) {
                block()
            } else {
                throw t
            }
        }
    }

    @Synchronized
    internal fun getPackageManager(): Any? {
        sPackageManager?.let { cached ->
            if (isProxyAlive(cached)) {
                return cached
            }
            sPackageManager = null
        }
        try {
            val packageManagerStub = Class.forName("android.content.pm.IPackageManager\$Stub")
            val rawBinder = ServiceManager.getService("package") ?: return null
            val pmBinder = ShizukuBinderWrapper(rawBinder)
            val resolved = packageManagerStub.getDeclaredMethod("asInterface", IBinder::class.java).invoke(null, pmBinder)
            sPackageManager = resolved
            resolved?.let { pm ->
                if (sPackageManagerClass != pm.javaClass) {
                    resolvePackageManagerMethods(pm.javaClass)
                    sPackageManagerClass = pm.javaClass
                }
            }
        } catch (e: Throwable) {
            LOGGER.d("Failed to resolve reflective IPackageManager methods", e)
        }
        return sPackageManager
    }

    private fun resolvePackageManagerMethods(pmClass: Class<*>) {
        getInstalledPackagesMethod = null
        getPackageInfoMethod = null
        getApplicationInfoMethod = null
        pmCheckPermissionMethod = null

        val string = String::class.java
        val long = Long::class.javaPrimitiveType!!
        val int = Int::class.javaPrimitiveType!!
        fun signature(vararg types: Class<*>): Array<out Class<*>> = types
        for (method in pmClass.methods) {
            when (method.name) {
                "getInstalledPackages" -> when {
                    method.parameterTypes.contentEquals(signature(long, int)) ->
                        getInstalledPackagesMethod = method
                    getInstalledPackagesMethod == null &&
                        method.parameterTypes.contentEquals(signature(int, int)) ->
                        getInstalledPackagesMethod = method
                }
                "getPackageInfo" -> when {
                    method.parameterTypes.contentEquals(signature(string, long, int)) ->
                        getPackageInfoMethod = method
                    getPackageInfoMethod == null &&
                        method.parameterTypes.contentEquals(signature(string, int, int)) ->
                        getPackageInfoMethod = method
                }
                "getApplicationInfo" -> when {
                    method.parameterTypes.contentEquals(signature(string, long, int)) ->
                        getApplicationInfoMethod = method
                    getApplicationInfoMethod == null &&
                        method.parameterTypes.contentEquals(signature(string, int, int)) ->
                        getApplicationInfoMethod = method
                }
                "checkPermission" -> {
                    if (method.parameterTypes.contentEquals(signature(string, string, int))) {
                        pmCheckPermissionMethod = method
                    }
                }
            }
        }
    }

    @Synchronized
    internal fun getPermissionManager(): Any? {
        sPermissionManager?.let { cached ->
            if (isProxyAlive(cached)) {
                return cached
            }
            sPermissionManager = null
        }
        try {
            val permManagerStub = Class.forName("android.permission.IPermissionManager\$Stub")
            val rawBinder = ServiceManager.getService("permissionmgr") ?: return null
            val permBinder = ShizukuBinderWrapper(rawBinder)
            val resolved = permManagerStub.getDeclaredMethod("asInterface", IBinder::class.java).invoke(null, permBinder)
            sPermissionManager = resolved
            resolved?.let { pm ->
                if (sPermissionManagerClass != pm.javaClass) {
                    resolvePermissionManagerMethods(pm.javaClass)
                    sPermissionManagerClass = pm.javaClass
                }
            }
        } catch (e: Throwable) {
            LOGGER.d("Failed to resolve reflective IPermissionManager methods", e)
        }
        return sPermissionManager
    }

    private fun resolvePermissionManagerMethods(pmClass: Class<*>) {
        grantRuntimePermissionMethod = null
        revokeRuntimePermissionMethod = null
        checkPermissionMethod = null

        val string = String::class.java
        val int = Int::class.javaPrimitiveType!!
        fun signature(vararg types: Class<*>): Array<out Class<*>> = types
        for (method in pmClass.methods) {
            when (method.name) {
                "grantRuntimePermission" -> when {
                    method.parameterTypes.contentEquals(signature(string, string, string, int)) ->
                        grantRuntimePermissionMethod = method
                    grantRuntimePermissionMethod == null &&
                        method.parameterTypes.contentEquals(signature(string, string, int, int)) ->
                        grantRuntimePermissionMethod = method
                }
                "revokeRuntimePermission" -> when {
                    method.parameterTypes.contentEquals(signature(string, string, string, int, string)) ->
                        revokeRuntimePermissionMethod = method
                    revokeRuntimePermissionMethod == null &&
                        method.parameterTypes.contentEquals(signature(string, string, int, int, string)) ->
                        revokeRuntimePermissionMethod = method
                }
                "checkPermission" -> when {
                    method.parameterTypes.contentEquals(signature(string, string, string, int)) ->
                        checkPermissionMethod = method
                    checkPermissionMethod == null &&
                        method.parameterTypes.contentEquals(signature(string, string, int)) ->
                        checkPermissionMethod = method
                }
            }
        }
    }

    internal fun invokeCompat(method: Method?, target: Any?, vararg args: Any?): Any? {
        if (method == null || target == null) return null
        val paramTypes = method.parameterTypes
        val finalArgs = arrayOfNulls<Any>(paramTypes.size)

        if (paramTypes.size == args.size + 1) {
            val lastIdx = args.size - 1
            for (i in 0 until lastIdx) {
                finalArgs[i] = coerceArg(args[i], paramTypes[i])
            }
            finalArgs[lastIdx] = when (paramTypes[lastIdx]) {
                String::class.java -> PERSISTENT_DEVICE_ID
                Int::class.javaPrimitiveType, Int::class.javaObjectType -> DEVICE_ID_DEFAULT
                else -> null
            }
            finalArgs[lastIdx + 1] = coerceArg(args[lastIdx], paramTypes[lastIdx + 1])
        } else {
            val copyCount = minOf(args.size, paramTypes.size)
            for (i in 0 until copyCount) {
                finalArgs[i] = coerceArg(args[i], paramTypes[i])
            }
            for (i in copyCount until paramTypes.size) {
                finalArgs[i] = when (paramTypes[i]) {
                    Int::class.javaPrimitiveType, Int::class.javaObjectType ->
                        (args.lastOrNull() as? Int) ?: DEVICE_ID_DEFAULT
                    String::class.java -> PERSISTENT_DEVICE_ID
                    else -> null
                }
            }
        }

        return try {
            method.invoke(target, *finalArgs)
        } catch (e: InvocationTargetException) {
            val cause = e.targetException ?: e
            if (isDeadObject(cause)) {
                invalidateCachedProxy(target)
            }
            if (cause is SecurityException) throw cause
            if (cause is RemoteException) throw RuntimeException(cause.message, cause)
            if (cause is RuntimeException) throw cause
            throw RuntimeException(cause.message, cause)
        }
    }

    private fun coerceArg(value: Any?, targetType: Class<*>): Any? {
        if (value is Long && (targetType == Int::class.javaPrimitiveType || targetType == Int::class.javaObjectType)) {
            return value.toInt()
        }
        if (value is Int && (targetType == Long::class.javaPrimitiveType || targetType == Long::class.javaObjectType)) {
            return value.toLong()
        }
        return value
    }

    private val users = arrayListOf<UserInfoCompat>()

    private fun fallbackUsers(): List<UserInfoCompat> =
        listOf(UserInfoCompat(UserHandleCompat.myUserId(), "Owner"))

    private fun fetchUsersOrNull(): List<UserInfoCompat>? {
        if (!pingBinderProvider()) {
            return null
        }
        return try {
            val list = UsersCompat.getUsers(true, true, true)
            if (list.isEmpty()) {
                null
            } else {
                list.map { ui ->
                    val label = ui.name?.takeIf { it.isNotBlank() } ?: "User ${ui.id}"
                    UserInfoCompat(ui.id, label)
                }
            }
        } catch (tr: Throwable) {
            LOGGER.w(tr, "Failed to query users")
            null
        }
    }

    fun getUsers(useCache: Boolean = true): List<UserInfoCompat> {
        if (useCache) {
            synchronized(users) {
                if (users.isNotEmpty()) {
                    return users.toList()
                }
            }
        }
        val fetched = fetchUsersOrNull()
        synchronized(users) {
            if (fetched != null) {
                users.clear()
                users.addAll(fetched)
                return users.toList()
            }
            if (useCache && users.isNotEmpty()) {
                return users.toList()
            }
            return fallbackUsers()
        }
    }

    internal fun clearUsersCacheForTest() {
        synchronized(users) {
            users.clear()
        }
    }

    @Synchronized
    internal fun setCachedProxiesForTest(packageManager: Any? = null, permissionManager: Any? = null) {
        sPackageManager = packageManager
        sPackageManagerClass = null
        sPermissionManager = permissionManager
        sPermissionManagerClass = null
    }

    @Synchronized
    internal fun getCachedPackageManagerForTest(): Any? = sPackageManager

    @Synchronized
    internal fun getCachedPermissionManagerForTest(): Any? = sPermissionManager

    fun getUserInfo(userId: Int): UserInfoCompat {
        return getUsers(useCache = true).firstOrNull { it.id == userId }
            ?: UserInfoCompat(userId, "Unknown")
    }

    fun getInstalledPackages(flags: Long, userId: Int): List<PackageInfo> {
        if (!Shizuku.pingBinder()) {
            return ArrayList()
        }
        try {
            return InstalledPackagesCompat.getInstalledPackages(flags, userId)
        } catch (tr: RemoteException) {
            throw RuntimeException(tr.message, tr)
        } catch (tr: ReflectiveOperationException) {
            throw RuntimeException(tr.message, tr)
        }
    }

    fun getPackageInfo(packageName: String, flags: Long, userId: Int): PackageInfo? {
        if (!Shizuku.pingBinder()) return null
        return try {
            PackageManagerApis.getPackageInfo(packageName, flags, userId)
        } catch (e: Throwable) {
            try {
                withDeadProxyRetry {
                    val pm = getPackageManager()
                    invokeCompat(getPackageInfoMethod, pm, packageName, flags, userId) as? PackageInfo
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun getApplicationInfo(packageName: String, flags: Long, userId: Int): ApplicationInfo? {
        if (!Shizuku.pingBinder()) return null
        return try {
            PackageManagerApis.getApplicationInfo(packageName, flags, userId)
        } catch (e: Throwable) {
            try {
                withDeadProxyRetry {
                    val pm = getPackageManager()
                    invokeCompat(getApplicationInfoMethod, pm, packageName, flags, userId) as? ApplicationInfo
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun checkPermission(permName: String, pkgName: String, userId: Int): Int {
        if (!Shizuku.pingBinder()) {
            return PackageManager.PERMISSION_DENIED
        }
        try {
            return PermissionManagerApis.checkPermission(permName, pkgName, userId)
        } catch (tr: RemoteException) {
            throw RuntimeException(tr.message, tr)
        } catch (e: Throwable) {
            // Fall through to reflective IPermissionManager / IPackageManager resolution for Android 15-17
            LOGGER.d("PermissionManagerApis.checkPermission failed, falling back to reflection", e)
        }

        try {
            val res = withDeadProxyRetry {
                val permMgr = getPermissionManager()
                val method = checkPermissionMethod
                if (permMgr != null && method != null) {
                    val paramTypes = method.parameterTypes
                    if (paramTypes.size >= 4) {
                        // IPermissionManager.checkPermission(String packageName, String permissionName, String/int deviceId, int userId)
                        invokeCompat(method, permMgr, pkgName, permName, userId)
                    } else {
                        // Legacy 3-arg checkPermission(String permName, String pkgName, int userId)
                        invokeCompat(method, permMgr, permName, pkgName, userId)
                    }
                } else {
                    null
                }
            }
            if (res is Int) return res
        } catch (e: SecurityException) {
            throw e
        } catch (e: Throwable) {
            LOGGER.d("Reflective IPermissionManager.checkPermission failed", e)
        }

        try {
            val res = withDeadProxyRetry {
                val pkgMgr = getPackageManager()
                val method = pmCheckPermissionMethod
                if (pkgMgr != null && method != null) {
                    invokeCompat(method, pkgMgr, permName, pkgName, userId)
                } else {
                    null
                }
            }
            if (res is Int) return res
        } catch (e: SecurityException) {
            throw e
        } catch (e: Throwable) {
            LOGGER.d("Reflective IPackageManager.checkPermission failed", e)
        }

        return PackageManager.PERMISSION_DENIED
    }

    fun grantRuntimePermission(packageName: String, permissionName: String, userId: Int) {
        if (!Shizuku.pingBinder()) {
            return
        }
        try {
            PermissionManagerApis.grantRuntimePermission(packageName, permissionName, userId)
            return
        } catch (e: SecurityException) {
            throw e
        } catch (tr: RemoteException) {
            throw RuntimeException(tr.message, tr)
        } catch (e: Throwable) {
            // Fall through to reflective IPermissionManager invocation for Android 15-17
            LOGGER.d("PermissionManagerApis.grantRuntimePermission failed, falling back to reflection", e)
        }

        withDeadProxyRetry {
            val pm = getPermissionManager() ?: return@withDeadProxyRetry
            val method = grantRuntimePermissionMethod ?: return@withDeadProxyRetry
            invokeCompat(method, pm, packageName, permissionName, userId)
        }
    }

    fun revokeRuntimePermission(packageName: String, permissionName: String, userId: Int) {
        if (!Shizuku.pingBinder()) {
            return
        }
        try {
            PermissionManagerApis.revokeRuntimePermission(packageName, permissionName, userId)
            return
        } catch (e: SecurityException) {
            throw e
        } catch (tr: RemoteException) {
            throw RuntimeException(tr.message, tr)
        } catch (e: Throwable) {
            // Fall through to reflective IPermissionManager invocation for Android 15-17
            LOGGER.d("PermissionManagerApis.revokeRuntimePermission failed, falling back to reflection", e)
        }

        withDeadProxyRetry {
            val pm = getPermissionManager() ?: return@withDeadProxyRetry
            val method = revokeRuntimePermissionMethod ?: return@withDeadProxyRetry
            val paramTypes = method.parameterTypes
            try {
                when {
                    paramTypes.size == 5 && paramTypes[2] == String::class.java && paramTypes[4] == String::class.java -> {
                        method.invoke(pm, packageName, permissionName, PERSISTENT_DEVICE_ID, userId, REVOKE_REASON)
                    }
                    paramTypes.size == 5 && paramTypes[2] == Int::class.javaPrimitiveType && paramTypes[4] == String::class.java -> {
                        method.invoke(pm, packageName, permissionName, DEVICE_ID_DEFAULT, userId, REVOKE_REASON)
                    }
                    paramTypes.size == 4 && paramTypes[2] == Int::class.javaPrimitiveType && paramTypes[3] == String::class.java -> {
                        method.invoke(pm, packageName, permissionName, userId, REVOKE_REASON)
                    }
                    else -> {
                        invokeCompat(method, pm, packageName, permissionName, userId)
                    }
                }
            } catch (e: InvocationTargetException) {
                val cause = e.targetException ?: e
                if (isDeadObject(cause)) {
                    invalidateCachedProxy(pm)
                }
                if (cause is SecurityException) throw cause
                if (cause is RemoteException) throw RuntimeException(cause.message, cause)
                if (cause is RuntimeException) throw cause
                throw RuntimeException(cause.message, cause)
            }
        }
    }
}
