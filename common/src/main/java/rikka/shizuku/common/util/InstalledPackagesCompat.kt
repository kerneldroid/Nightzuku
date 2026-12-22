package rikka.shizuku.common.util

import android.content.pm.PackageInfo
import android.os.Build
import android.os.IBinder
import android.os.ServiceManager
import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kerneldroid.nightzuku.util.HiddenApiIntrospector
import kerneldroid.nightzuku.util.SmartLogEngine

object InstalledPackagesCompat {

    private const val TAG = "InstalledPackagesCompat"
    private const val ANDROID_13 = 33
    private const val PARCELED_LIST_SLICE = "android.content.pm.ParceledListSlice"
    private val reportedFailureOnce = AtomicBoolean(false)

    private class ServicesHolder(
        val holder: Any,
        val getMethod: Method
    )

    private class ActivityThreadReflection(
        val currentActivityThread: Method,
        val getApplication: Method,
        val systemMain: Method,
        val getSystemContext: Method
    )

    private val servicesHolderLock = Any()
    @Volatile
    private var servicesHolderResolved = false
    @Volatile
    private var cachedServicesHolder: ServicesHolder? = null

    @Volatile
    private var cachedPmStubAsInterface: Method? = null

    private val activityThreadLock = Any()
    @Volatile
    private var cachedActivityThreadReflection: ActivityThreadReflection? = null

    private val installedPackagesLongMethods = ConcurrentHashMap<Class<*>, Method>()
    private val installedPackagesIntMethods = ConcurrentHashMap<Class<*>, Method>()
    private val installedPackagesAsUserMethods = ConcurrentHashMap<Class<*>, Method>()
    private val contextGetPackageManagerMethods = ConcurrentHashMap<Class<*>, Method>()
    private val getListMethods = ConcurrentHashMap<Class<*>, Method>()

    @JvmStatic
    fun getInstalledPackagesNoThrow(flags: Long, userId: Int): List<PackageInfo> =
        getInstalledPackagesResult(flags, userId).getOrDefault(emptyList())

    /** Preserves failure separately from a successful query that returns no packages. */
    fun getInstalledPackagesResult(flags: Long, userId: Int): Result<List<PackageInfo>> =
        runCatching { getInstalledPackages(flags, userId) }.onFailure { error ->
            Log.w(TAG, "getInstalledPackages failed", error)
            recordSmartFailure(flags, userId, error)
        }

    private fun recordSmartFailure(flags: Long, userId: Int, error: Throwable) {
        if (!reportedFailureOnce.compareAndSet(false, true)) return
        try {
            HiddenApiIntrospector.exemptHiddenApis()
            val reflectionDump = HiddenApiIntrospector.inspectInterfaceMethods(
                serviceName = "package",
                interfaceName = "android.content.pm.IPackageManager",
                targetProxy = runCatching { getPackageManager() }.getOrNull(),
                methodKeywords = listOf("getInstalledPackages", "getInstalledApplications", "getPackageInfo")
            )
            val snap = SmartLogEngine.SmartLogSnapshot(
                source = "QPR_COMPAT",
                category = "IPACKAGEMANAGER_INSTALLED_PACKAGES",
                severity = "ERROR",
                summary = "getInstalledPackages(flags=$flags, userId=$userId) failed: ${error.javaClass.simpleName}: ${error.message}",
                details = buildString {
                    appendLine(reflectionDump)
                    appendLine()
                    appendLine("Stack trace:")
                    appendLine(SmartLogEngine.stackTraceToString(error))
                }
            )
            SmartLogEngine.appendServerSnapshot(snap)
        } catch (e: Throwable) {
            Log.d(TAG, "Failed to append SmartLog snapshot for package lookup", e)
        }
    }

    @Suppress("UNCHECKED_CAST")
    @JvmStatic
    fun getInstalledPackages(flags: Long, userId: Int): List<PackageInfo> {
        HiddenApiIntrospector.exemptHiddenApis()
        // ApplicationPackageManager.getInstalledPackagesAsUser only accepts int flags. On API 33+
        // PackageInfoFlags is 64-bit, so this fast path would silently drop the high bits.
        if (Build.VERSION.SDK_INT < ANDROID_13) {
            try {
                val packageManager = getContextPackageManager()
                val method = resolveInstalledPackagesAsUserMethod(packageManager.javaClass)
                val result = invoke(method, packageManager, flags.toInt(), userId)
                return if (result == null) emptyList() else result as List<PackageInfo>
            } catch (e: NoSuchMethodException) {
                Log.d(TAG, "getInstalledPackagesAsUser not present, falling back to hidden API", e)
            } catch (e: Exception) {
                Log.d(TAG, "getInstalledPackagesAsUser failed, falling back to hidden API", e)
            }
        }

        val packageManager = getPackageManager()
        return getInstalledPackagesFromProxy(packageManager, flags, userId, Build.VERSION.SDK_INT)
    }

    @Suppress("UNCHECKED_CAST")
    internal fun getInstalledPackagesFromProxy(
        packageManager: Any,
        flags: Long,
        userId: Int,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): List<PackageInfo> {
        val result: Any? = if (sdkInt >= ANDROID_13) {
            val method = resolveInstalledPackagesMethod(packageManager.javaClass, useLongFlags = true)
            invoke(method, packageManager, flags, userId)
        } else {
            val method = resolveInstalledPackagesMethod(packageManager.javaClass, useLongFlags = false)
            invoke(method, packageManager, flags.toInt(), userId)
        }

        if (result == null) {
            return emptyList()
        }

        val resultClass = result.javaClass
        val resultClassName = resultClass.name
        if (resultClassName.startsWith(PARCELED_LIST_SLICE) || resultClassName.contains("PackageInfoList")) {
            val list = invoke(resolveGetListMethod(resultClass), result)
            return if (list == null) emptyList() else list as List<PackageInfo>
        }

        val fallbackGetList = runCatching { resolveGetListMethod(resultClass) }.getOrNull()
        if (fallbackGetList != null) {
            recordSmartFailure(
                flags,
                userId,
                IllegalStateException("QPR return type drift detected: $resultClassName (recovered via getList())")
            )
            val list = invoke(fallbackGetList, result)
            return if (list == null) emptyList() else list as List<PackageInfo>
        }

        throw IllegalStateException("Unsupported getInstalledPackages return type: $resultClassName")
    }

    private fun resolveInstalledPackagesMethod(proxyClass: Class<*>, useLongFlags: Boolean): Method {
        val cache = if (useLongFlags) installedPackagesLongMethods else installedPackagesIntMethods
        cache[proxyClass]?.let { return it }
        val flagsType = if (useLongFlags) Long::class.java else Int::class.java
        val method = proxyClass.getMethod("getInstalledPackages", flagsType, Int::class.java)
        cache.putIfAbsent(proxyClass, method)
        return method
    }

    private fun resolveInstalledPackagesAsUserMethod(pmClass: Class<*>): Method {
        installedPackagesAsUserMethods[pmClass]?.let { return it }
        val method = pmClass.getMethod("getInstalledPackagesAsUser", Int::class.java, Int::class.java)
        installedPackagesAsUserMethods.putIfAbsent(pmClass, method)
        return method
    }

    private fun resolveGetListMethod(containerClass: Class<*>): Method {
        getListMethods[containerClass]?.let { return it }
        val method = containerClass.getMethod("getList")
        getListMethods.putIfAbsent(containerClass, method)
        return method
    }

    private fun resolveServicesHolder(): ServicesHolder? {
        if (servicesHolderResolved) return cachedServicesHolder
        synchronized(servicesHolderLock) {
            if (servicesHolderResolved) return cachedServicesHolder
            cachedServicesHolder = try {
                val servicesClass = Class.forName("rikka.hidden.compat.Services")
                val field = servicesClass.getDeclaredField("packageManager")
                field.isAccessible = true
                val holder = field.get(null)
                if (holder != null) {
                    ServicesHolder(holder, holder.javaClass.getMethod("get"))
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
            servicesHolderResolved = true
            return cachedServicesHolder
        }
    }

    private fun resolvePmStubAsInterface(): Method {
        cachedPmStubAsInterface?.let { return it }
        val stub = Class.forName("android.content.pm.IPackageManager\$Stub")
        val method = stub.getDeclaredMethod("asInterface", IBinder::class.java)
        cachedPmStubAsInterface = method
        return method
    }

    private fun resolveActivityThreadReflection(): ActivityThreadReflection {
        cachedActivityThreadReflection?.let { return it }
        synchronized(activityThreadLock) {
            cachedActivityThreadReflection?.let { return it }
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val resolved = ActivityThreadReflection(
                currentActivityThread = activityThreadClass.getMethod("currentActivityThread"),
                getApplication = activityThreadClass.getMethod("getApplication"),
                systemMain = activityThreadClass.getMethod("systemMain"),
                getSystemContext = activityThreadClass.getMethod("getSystemContext")
            )
            cachedActivityThreadReflection = resolved
            return resolved
        }
    }

    private fun resolveContextGetPackageManager(contextClass: Class<*>): Method {
        contextGetPackageManagerMethods[contextClass]?.let { return it }
        val method = contextClass.getMethod("getPackageManager")
        contextGetPackageManagerMethods.putIfAbsent(contextClass, method)
        return method
    }

    private fun getPackageManager(): Any {
        // The hidden compat holder is kept by R8 via proguard-rules.pro for the manager;
        // cache only the SystemServiceBinder holder + get() Method, never the returned binder proxy.
        val servicesHolder = resolveServicesHolder()
        if (servicesHolder != null) {
            try {
                val proxy = invoke(servicesHolder.getMethod, servicesHolder.holder)
                if (proxy != null) {
                    return proxy
                }
            } catch (_: Throwable) {
                // Fall back to direct ServiceManager lookup below (usable in shizuku_server).
            }
        }
        val binder: IBinder = ServiceManager.getService("package")
            ?: throw IllegalStateException("package service is unavailable")
        return invoke(resolvePmStubAsInterface(), null, binder)
            ?: throw IllegalStateException("IPackageManager.Stub.asInterface returned null")
    }

    private fun getContextPackageManager(): Any {
        val at = resolveActivityThreadReflection()
        var activityThread: Any? = invoke(at.currentActivityThread, null)
        if (activityThread != null) {
            val application = invoke(at.getApplication, activityThread)
            if (application != null) {
                return invoke(resolveContextGetPackageManager(application.javaClass), application)!!
            }
        }

        activityThread = invoke(at.systemMain, null)
        val systemContext = invoke(at.getSystemContext, activityThread)!!
        return invoke(resolveContextGetPackageManager(systemContext.javaClass), systemContext)!!
    }

    private fun invoke(method: Method, receiver: Any?, vararg args: Any?): Any? {
        try {
            return method.invoke(receiver, *args)
        } catch (e: InvocationTargetException) {
            val cause = e.cause
            if (cause is ReflectiveOperationException) {
                throw cause
            }
            if (cause is RuntimeException) {
                throw cause
            }
            if (cause is Error) {
                throw cause
            }
            throw e
        }
    }
}
