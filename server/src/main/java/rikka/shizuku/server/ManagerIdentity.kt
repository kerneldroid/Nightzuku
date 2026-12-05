package rikka.shizuku.server

import java.io.File
import kerneldroid.nightzuku.util.SmartLogEngine
import rikka.shizuku.server.util.Android17Compat

/**
 * Identity of the installed manager package.
 *
 * The default build uses `kerneldroid.nightzuku`, while stealth builds get a randomized
 * application id. The fixed discovery authority keeps server, starter and stubs independent of
 * the package name.
 */
object ManagerIdentity {

    const val DISCOVERY_AUTHORITY = "kerneldroid.nightzuku.manager"
    const val AUTHORITY_BASE = "kerneldroid.nightzuku"

    @Volatile
    var packageName: String = ServerConstants.MANAGER_APPLICATION_ID
        private set

    @Volatile
    var userId: Int = 0
        private set

    val requestPermissionAction: String
        get() = "$packageName${ServerConstants.REQUEST_PERMISSION_ACTION_SUFFIX}"

    /**
     * Resolves the manager through the fixed provider authority. Falls back to the default id when
     * the authority is not visible (e.g. early startup or a legacy install).
     */
    @JvmStatic
    fun resolve(ownerUserId: Int): String {
        userId = ownerUserId
        val resolved = Android17Compat.resolveContentProvider(DISCOVERY_AUTHORITY, ownerUserId)
        if (!resolved.isNullOrBlank()) {
            packageName = resolved
        }
        SmartLogEngine.setManagerPackage(packageName, ownerUserId)
        return packageName
    }

    /**
     * Verifies that the resolved manager APK matches the exact APK loaded by the starter process
     * via `CLASSPATH`. Enforced unconditionally for all users (including user 0) so a rogue
     * package declaring the discovery authority cannot become the trusted manager baseline.
     */
    @JvmStatic
    fun matchesStarterApk(classPath: String?, managerSourceDir: String?): Boolean {
        if (classPath.isNullOrBlank() || managerSourceDir.isNullOrBlank()) {
            return false
        }
        return runCatching {
            File(classPath.trim()).canonicalFile == File(managerSourceDir.trim()).canonicalFile
        }.getOrDefault(false)
    }
}
