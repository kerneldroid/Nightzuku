package rikka.shizuku.server.util

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.content.pm.ProviderInfo
import android.os.DeadObjectException
import android.os.IBinder
import android.os.IInterface
import android.os.RemoteException
import android.os.ServiceManager
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

object Android17Compat {

    private const val TAG = "ShizukuAndroid17Compat"
    private const val PERSISTENT_DEVICE_ID = "default:0"
    private const val DEVICE_ID_DEFAULT = 0
    private const val REVOKE_REASON = "shizuku"

    private val LOGGER = Logger(TAG)

    private val INT: Class<*> = Int::class.javaPrimitiveType!!
    private val LONG: Class<*> = Long::class.javaPrimitiveType!!
    private val STRING: Class<*> = String::class.java

    private enum class Backend(val serviceName: String, val interfaceName: String) {
        PACKAGE("package", "android.content.pm.IPackageManager"),
        PERMISSION("permissionmgr", "android.permission.IPermissionManager")
    }

    private enum class Operation {
        PACKAGE_INFO,
        APPLICATION_INFO,
        RESOLVE_PROVIDER,
        PERMISSION_INFO,
        CHECK_PERMISSION_PACKAGE,
        CHECK_PERMISSION_UID,
        GRANT_RUNTIME_PERMISSION,
        REVOKE_RUNTIME_PERMISSION
    }

    private class ManagerHolder {
        @Volatile
        var value: Any? = null

        @Volatile
        var failure: Throwable? = null
    }

    private class Candidate(
        val backend: Backend,
        val methodName: String,
        val parameterTypes: List<Class<*>>,
        val arguments: List<Any?>
    )

    private class Resolution(
        val backend: Backend,
        val method: Method,
        val candidateIndex: Int
    )

    private class Outcome(
        val reached: Boolean,
        val value: Any?,
        val failure: Throwable?
    )

    private val packageManagerHolder = ManagerHolder()
    private val permissionManagerHolder = ManagerHolder()

    private val resolutions = HashMap<Operation, Resolution>()
    private val unresolved = HashSet<Operation>()
    private val verifiedPermissionOwners = HashMap<Pair<String, String>, Boolean>()

    @Synchronized
    fun invalidate(serviceName: String) {
        when (serviceName) {
            Backend.PACKAGE.serviceName -> {
                packageManagerHolder.value = null
                packageManagerHolder.failure = null
                resolutions.entries.removeAll { it.value.backend == Backend.PACKAGE }
                unresolved.clear()
                verifiedPermissionOwners.clear()
            }
            Backend.PERMISSION.serviceName -> {
                permissionManagerHolder.value = null
                permissionManagerHolder.failure = null
                resolutions.entries.removeAll { it.value.backend == Backend.PERMISSION }
                unresolved.clear()
                verifiedPermissionOwners.clear()
            }
        }
    }

    @Synchronized
    internal fun invalidatePermissionOwnerCache() {
        verifiedPermissionOwners.clear()
    }

    @Synchronized
    private fun managerHolder(backend: Backend): ManagerHolder =
        if (backend == Backend.PACKAGE) packageManagerHolder else permissionManagerHolder

    @Synchronized
    private fun clearCachedProxy(backend: Backend) {
        managerHolder(backend).value = null
    }

    private fun obtain(backend: Backend): Any? {
        val holder = if (backend == Backend.PACKAGE) packageManagerHolder else permissionManagerHolder
        val existing: Any? = synchronized(this) {
            val cached = holder.value
            if (cached == null && holder.failure != null) {
                return null
            }
            cached
        }
        if (existing != null) {
            if ((existing as? IInterface)?.asBinder()?.pingBinder() == true) {
                return existing
            }
            synchronized(this) {
                if (holder.value === existing) {
                    holder.value = null
                } else if (holder.value != null) {
                    return holder.value
                }
                if (holder.failure != null) {
                    return null
                }
            }
        }
        return try {
            val binder = ServiceManager.getService(backend.serviceName)
            if (binder == null) {
                LOGGER.w("%s: service is currently unavailable", backend.serviceName)
                return null
            }
            val stub = Class.forName(backend.interfaceName + "\$Stub")
            val asInterface = stub.getDeclaredMethod("asInterface", IBinder::class.java)
            val value = asInterface.invoke(null, binder)
                ?: throw IllegalStateException("asInterface of ${backend.interfaceName} returned null")
            synchronized(this) {
                holder.value = value
                holder.failure = null
            }
            value
        } catch (t: Throwable) {
            synchronized(this) {
                holder.failure = t
            }
            LOGGER.w(t, "%s: resolving %s failed", backend.serviceName, backend.interfaceName)
            ServerSmartLogCollector.recordQprCompatFailure(
                operationName = "RESOLVE_${backend.name}",
                serviceName = backend.serviceName,
                interfaceName = backend.interfaceName,
                targetProxy = null,
                triedCandidates = "${backend.interfaceName}\$Stub.asInterface(IBinder)",
                methodKeywords = listOf("asInterface", "getPackageInfo", "checkPermission"),
                failure = t
            )
            null
        }
    }

    @Synchronized
    private fun lookupFailure(backend: Backend): Throwable? = managerHolder(backend).failure

    @Synchronized
    private fun resolution(operation: Operation): Resolution? = resolutions[operation]

    @Synchronized
    private fun isUnresolved(operation: Operation): Boolean = unresolved.contains(operation)

    @Synchronized
    private fun rememberResolution(operation: Operation, resolution: Resolution) {
        resolutions[operation] = resolution
        unresolved.remove(operation)
    }

    @Synchronized
    private fun forgetResolution(operation: Operation) {
        resolutions.remove(operation)
        unresolved.remove(operation)
    }

    @Synchronized
    private fun markUnresolved(operation: Operation) {
        unresolved.add(operation)
    }

    fun getPackageInfo(packageName: String, flags: Long, userId: Int): PackageInfo? {
        return try {
            getPackageInfoOrThrow(packageName, flags, userId)
        } catch (t: Throwable) {
            LOGGER.w(t, "getPackageInfo(%s, %d) failed", packageName, userId)
            null
        }
    }

    @Throws(RemoteException::class)
    fun getPackageInfoOrThrow(packageName: String, flags: Long, userId: Int): PackageInfo? {
        return value(
            Operation.PACKAGE_INFO,
            listOf(
                Candidate(
                    Backend.PACKAGE,
                    "getPackageInfo",
                    listOf(STRING, LONG, INT),
                    listOf(packageName, flags, userId)
                ),
                // API 32 and older expose int flags; long flags arrived with
                // PackageInfoFlags in API 33.
                Candidate(
                    Backend.PACKAGE,
                    "getPackageInfo",
                    listOf(STRING, INT, INT),
                    listOf(packageName, flags.toInt(), userId)
                )
            )
        ) as PackageInfo?
    }

    fun resolveContentProvider(authority: String, userId: Int): String? {
        return try {
            val info = value(
                Operation.RESOLVE_PROVIDER,
                listOf(
                    Candidate(
                        Backend.PACKAGE,
                        "resolveContentProvider",
                        listOf(STRING, LONG, INT),
                        listOf(authority, 0L, userId)
                    ),
                    Candidate(
                        Backend.PACKAGE,
                        "resolveContentProvider",
                        listOf(STRING, INT, INT),
                        listOf(authority, 0, userId)
                    )
                )
            ) as? ProviderInfo
            info?.packageName
        } catch (t: Throwable) {
            LOGGER.w(t, "resolveContentProvider(%s, %d) failed", authority, userId)
            null
        }
    }

    fun getApplicationInfo(packageName: String, flags: Long, userId: Int): ApplicationInfo? {
        return try {
            value(
                Operation.APPLICATION_INFO,
                listOf(
                    Candidate(
                        Backend.PACKAGE,
                        "getApplicationInfo",
                        listOf(STRING, LONG, INT),
                        listOf(packageName, flags, userId)
                    ),
                    // API 32 and older expose int flags; long flags arrived with
                    // ApplicationInfoFlags in API 33.
                    Candidate(
                        Backend.PACKAGE,
                        "getApplicationInfo",
                        listOf(STRING, INT, INT),
                        listOf(packageName, flags.toInt(), userId)
                    )
                )
            ) as ApplicationInfo?
        } catch (t: Throwable) {
            LOGGER.w(t, "getApplicationInfo(%s, %d) failed", packageName, userId)
            null
        }
    }

    private fun callerOpPackageName(): String =
        if (OsUtils.getUid() == 2000) "com.android.shell" else "android"

    private fun getPermissionInfoOutcome(permissionName: String, flags: Int): Outcome {
        val opPackageName = callerOpPackageName()
        return invoke(
            Operation.PERMISSION_INFO,
            listOf(
                Candidate(
                    Backend.PERMISSION,
                    "getPermissionInfo",
                    listOf(STRING, STRING, INT),
                    listOf(permissionName, opPackageName, flags)
                ),
                Candidate(
                    Backend.PACKAGE,
                    "getPermissionInfo",
                    listOf(STRING, STRING, INT),
                    listOf(permissionName, opPackageName, flags)
                ),
                Candidate(
                    Backend.PACKAGE,
                    "getPermissionInfo",
                    listOf(STRING, INT),
                    listOf(permissionName, flags)
                )
            )
        )
    }

    fun getPermissionInfo(permissionName: String, flags: Int = 0): PermissionInfo? {
        val outcome = getPermissionInfoOutcome(permissionName, flags)
        if (!outcome.reached || outcome.failure != null) {
            return null
        }
        return outcome.value as? PermissionInfo
    }

    /**
     * Verifies that [permissionName] is declared by [expectedOwnerPackage] with base protection
     * level [PermissionInfo.PROTECTION_DANGEROUS]. Fails closed (`false`) if the permission is
     * missing, owned by a different package (squatted), declared with a non-dangerous protection
     * level (such as `normal`), or cannot be queried.
     */
    fun isPermissionOwnedAsDangerous(
        permissionName: String,
        expectedOwnerPackage: String
    ): Boolean = isPermissionOwnedAsDangerousInternal(permissionName, expectedOwnerPackage) { perm ->
        val outcome = getPermissionInfoOutcome(perm, 0)
        if (!outcome.reached || outcome.failure != null) {
            LOGGER.w(
                outcome.failure,
                "Unable to verify permission %s owner via system service; failing closed",
                perm
            )
            false to null
        } else {
            true to (outcome.value as? PermissionInfo)
        }
    }

    internal fun isPermissionOwnedAsDangerousInternal(
        permissionName: String,
        expectedOwnerPackage: String,
        lookup: (String) -> Pair<Boolean, PermissionInfo?>
    ): Boolean {
        val cacheKey = permissionName to expectedOwnerPackage
        synchronized(this) {
            verifiedPermissionOwners[cacheKey]?.let { return it }
        }
        val (reached, info) = lookup(permissionName)
        if (!reached) {
            return false
        }
        val valid = isPermissionInfoOwnedAsDangerous(info, expectedOwnerPackage)
        if (!valid) {
            LOGGER.w(
                "Permission %s rejected (owner=%s, expected=%s, protection=0x%x)",
                permissionName,
                info?.packageName ?: "<null>",
                expectedOwnerPackage,
                info?.let { baseProtectionLevel(it) } ?: -1
            )
        }
        if (info != null) {
            synchronized(this) {
                verifiedPermissionOwners[cacheKey] = valid
            }
        }
        return valid
    }

    internal fun isPermissionInfoOwnedAsDangerous(
        info: PermissionInfo?,
        expectedOwnerPackage: String
    ): Boolean {
        if (info == null) return false
        if (info.packageName != expectedOwnerPackage) return false
        return baseProtectionLevel(info) == PermissionInfo.PROTECTION_DANGEROUS
    }

    private fun baseProtectionLevel(info: PermissionInfo): Int {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            info.protection
        } else {
            @Suppress("DEPRECATION")
            info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE
        }
    }

    fun checkPermissionOrNull(permissionName: String, packageName: String, userId: Int): Int? {
        val outcome = invoke(
            Operation.CHECK_PERMISSION_PACKAGE,
            listOf(
                Candidate(
                    Backend.PERMISSION,
                    "checkPermission",
                    listOf(STRING, STRING, STRING, INT),
                    listOf(packageName, permissionName, PERSISTENT_DEVICE_ID, userId)
                ),
                Candidate(
                    Backend.PERMISSION,
                    "checkPermission",
                    listOf(STRING, STRING, INT, INT),
                    listOf(packageName, permissionName, DEVICE_ID_DEFAULT, userId)
                ),
                Candidate(
                    Backend.PERMISSION,
                    "checkPermission",
                    listOf(STRING, STRING, INT),
                    listOf(permissionName, packageName, userId)
                ),
                Candidate(
                    Backend.PACKAGE,
                    "checkPermission",
                    listOf(STRING, STRING, INT),
                    listOf(permissionName, packageName, userId)
                )
            )
        )
        if (!outcome.reached || outcome.failure != null) {
            return null
        }
        return outcome.value as? Int
    }

    fun checkPermission(permissionName: String, packageName: String, userId: Int): Int {
        return checkPermissionOrNull(permissionName, packageName, userId)
            ?: PackageManager.PERMISSION_DENIED
    }

    fun checkPermission(permissionName: String, uid: Int): Int {
        val outcome = invoke(
            Operation.CHECK_PERMISSION_UID,
            listOf(
                Candidate(
                    Backend.PERMISSION,
                    "checkUidPermission",
                    listOf(INT, STRING, INT),
                    listOf(uid, permissionName, DEVICE_ID_DEFAULT)
                ),
                Candidate(
                    Backend.PACKAGE,
                    "checkUidPermission",
                    listOf(STRING, INT),
                    listOf(permissionName, uid)
                )
            )
        )
        if (outcome.reached && outcome.failure == null) {
            val result = outcome.value
            if (result is Int) {
                return result
            }
        }
        return PackageManager.PERMISSION_DENIED
    }

    fun grantRuntimePermission(packageName: String, permissionName: String, userId: Int): Boolean {
        val outcome = invoke(
            Operation.GRANT_RUNTIME_PERMISSION,
            listOf(
                Candidate(
                    Backend.PERMISSION,
                    "grantRuntimePermission",
                    listOf(STRING, STRING, STRING, INT),
                    listOf(packageName, permissionName, PERSISTENT_DEVICE_ID, userId)
                ),
                Candidate(
                    Backend.PERMISSION,
                    "grantRuntimePermission",
                    listOf(STRING, STRING, INT, INT),
                    listOf(packageName, permissionName, DEVICE_ID_DEFAULT, userId)
                ),
                Candidate(
                    Backend.PERMISSION,
                    "grantRuntimePermission",
                    listOf(STRING, STRING, INT),
                    listOf(packageName, permissionName, userId)
                ),
                Candidate(
                    Backend.PACKAGE,
                    "grantRuntimePermission",
                    listOf(STRING, STRING, INT),
                    listOf(packageName, permissionName, userId)
                )
            )
        )
        return outcome.reached
    }

    fun revokeRuntimePermission(packageName: String, permissionName: String, userId: Int): Boolean {
        val outcome = invoke(
            Operation.REVOKE_RUNTIME_PERMISSION,
            listOf(
                Candidate(
                    Backend.PERMISSION,
                    "revokeRuntimePermission",
                    listOf(STRING, STRING, STRING, INT, STRING),
                    listOf(packageName, permissionName, PERSISTENT_DEVICE_ID, userId, REVOKE_REASON)
                ),
                Candidate(
                    Backend.PERMISSION,
                    "revokeRuntimePermission",
                    listOf(STRING, STRING, STRING, INT),
                    listOf(packageName, permissionName, PERSISTENT_DEVICE_ID, userId)
                ),
                Candidate(
                    Backend.PERMISSION,
                    "revokeRuntimePermission",
                    listOf(STRING, STRING, INT, INT, STRING),
                    listOf(packageName, permissionName, DEVICE_ID_DEFAULT, userId, REVOKE_REASON)
                ),
                Candidate(
                    Backend.PERMISSION,
                    "revokeRuntimePermission",
                    listOf(STRING, STRING, INT, INT),
                    listOf(packageName, permissionName, DEVICE_ID_DEFAULT, userId)
                ),
                Candidate(
                    Backend.PERMISSION,
                    "revokeRuntimePermission",
                    listOf(STRING, STRING, INT, STRING),
                    listOf(packageName, permissionName, userId, REVOKE_REASON)
                ),
                Candidate(
                    Backend.PERMISSION,
                    "revokeRuntimePermission",
                    listOf(STRING, STRING, INT),
                    listOf(packageName, permissionName, userId)
                ),
                Candidate(
                    Backend.PACKAGE,
                    "revokeRuntimePermission",
                    listOf(STRING, STRING, INT),
                    listOf(packageName, permissionName, userId)
                )
            )
        )
        return outcome.reached
    }

    private fun value(operation: Operation, candidates: List<Candidate>): Any? {
        val outcome = invoke(operation, candidates)
        if (!outcome.reached) {
            throw outcome.failure ?: IllegalStateException("${operation.name} was not reached")
        }
        outcome.failure?.let { throw it }
        return outcome.value
    }

    private fun invoke(operation: Operation, candidates: List<Candidate>): Outcome {
        if (isUnresolved(operation)) {
            return Outcome(false, null, null)
        }
        val cached = resolution(operation)
        if (cached != null) {
            invokeResolved(operation, cached, candidates)?.let { return it }
        }
        return search(operation, candidates)
    }

    private fun invokeResolved(operation: Operation, cached: Resolution, candidates: List<Candidate>): Outcome? {
        val candidate = candidates.getOrNull(cached.candidateIndex)
        if (candidate == null) {
            forgetResolution(operation)
            return null
        }
        val target = obtain(cached.backend)
        if (target == null) {
            return Outcome(
                false,
                null,
                lookupFailure(cached.backend)
                    ?: IllegalStateException("${cached.backend.serviceName} service is not available")
            )
        }
        val outcome = attempt(operation, candidate, target, cached.method)
        if (outcome.reached) {
            return outcome
        }
        if (outcome.failure is IllegalArgumentException) {
            forgetResolution(operation)
            return null
        }
        markUnresolved(operation)
        return outcome
    }

    private fun search(operation: Operation, candidates: List<Candidate>): Outcome {
        val triedShapes = LinkedHashSet<Triple<Backend, String, List<Class<*>>>>()
        var rejection: Throwable? = null
        var lookup: Throwable? = null

        for ((index, candidate) in candidates.withIndex()) {
            val shapeKey = Triple(candidate.backend, candidate.methodName, candidate.parameterTypes)
            if (!triedShapes.add(shapeKey)) {
                LOGGER.w(
                    "%s: candidate %d rejected, parameter shape (%s) is a duplicate",
                    operation.name,
                    index,
                    shape(candidate.parameterTypes)
                )
                continue
            }
            if (!isBound(candidate)) {
                continue
            }
            val target = obtain(candidate.backend)
            if (target == null) {
                lookup = lookupFailure(candidate.backend)
                    ?: IllegalStateException("${candidate.backend.serviceName} service is not available")
                continue
            }
            val method = findMethod(target, candidate) ?: continue
            val outcome = attempt(operation, candidate, target, method)
            if (outcome.reached) {
                rememberResolution(operation, Resolution(candidate.backend, method, index))
                return outcome
            }
            if (outcome.failure is IllegalArgumentException) {
                rejection = outcome.failure
                continue
            }
            markUnresolved(operation)
            return outcome
        }

        if (lookup == null) {
            markUnresolved(operation)
        }
        val triedShapesSummary = candidates.joinToString("; ") { "${it.methodName}(${shape(it.parameterTypes)})" }
        LOGGER.w(
            "%s: no candidate shape was accepted, candidates were (%s)",
            operation.name,
            triedShapesSummary
        )
        val primaryBackend = candidates.firstOrNull()?.backend ?: Backend.PACKAGE
        ServerSmartLogCollector.recordQprCompatFailure(
            operationName = operation.name,
            serviceName = primaryBackend.serviceName,
            interfaceName = primaryBackend.interfaceName,
            targetProxy = obtain(primaryBackend),
            triedCandidates = triedShapesSummary,
            methodKeywords = candidates.map { it.methodName }.distinct(),
            failure = rejection ?: lookup
        )
        return Outcome(false, null, rejection ?: lookup)
    }

    private fun attempt(
        operation: Operation,
        candidate: Candidate,
        target: Any,
        method: Method,
        allowDeadRetry: Boolean = true
    ): Outcome {
        return try {
            Outcome(true, method.invoke(target, *candidate.arguments.toTypedArray()), null)
        } catch (e: IllegalArgumentException) {
            Outcome(false, null, e)
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            if (allowDeadRetry && (cause is DeadObjectException || cause?.cause is DeadObjectException)) {
                LOGGER.w(cause, "%s: %s hit DeadObjectException, refreshing proxy and retrying once", operation.name, candidate.methodName)
                clearCachedProxy(candidate.backend)
                val refreshed = obtain(candidate.backend)
                if (refreshed != null) {
                    val refreshedMethod = if (refreshed.javaClass == target.javaClass) {
                        method
                    } else {
                        findMethod(refreshed, candidate)
                    }
                    if (refreshedMethod != null) {
                        return attempt(operation, candidate, refreshed, refreshedMethod, allowDeadRetry = false)
                    }
                }
            }
            LOGGER.w(cause, "%s: %s refused the request", operation.name, candidate.methodName)
            Outcome(true, null, cause)
        } catch (t: Throwable) {
            LOGGER.w(t, "%s: calling %s failed", operation.name, candidate.methodName)
            Outcome(false, null, t)
        }
    }

    private fun findMethod(target: Any, candidate: Candidate): Method? {
        for (method in target.javaClass.methods) {
            if (method.name != candidate.methodName) {
                continue
            }
            if (method.parameterTypes.toList() != candidate.parameterTypes) {
                continue
            }
            return method
        }
        return null
    }

    private fun isBound(candidate: Candidate): Boolean {
        if (candidate.parameterTypes.size != candidate.arguments.size) {
            return false
        }
        for (i in candidate.parameterTypes.indices) {
            if (!isAssignable(candidate.parameterTypes[i], candidate.arguments[i])) {
                return false
            }
        }
        return true
    }

    private fun isAssignable(parameterType: Class<*>, argument: Any?): Boolean {
        if (argument == null) {
            return !parameterType.isPrimitive
        }
        if (parameterType.isInstance(argument)) {
            return true
        }
        return when (parameterType) {
            INT -> argument is Int
            LONG -> argument is Long
            else -> false
        }
    }

    private fun shape(parameterTypes: List<Class<*>>): String =
        parameterTypes.joinToString(",") { it.simpleName }
}
