package rikka.shizuku.server

import android.content.IContentProvider
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import kerneldroid.nightzuku.api.LegacyParcelCodec
import kerneldroid.nightzuku.api.NightProtocol
import moe.shizuku.api.BinderContainer
import rikka.hidden.compat.ActivityManagerApis
import rikka.hidden.compat.DeviceIdleControllerApis
import rikka.parcelablelist.ParcelableListSlice
import rikka.shizuku.common.util.InstalledPackagesCompat
import rikka.shizuku.server.util.IContentProviderUtils
import rikka.shizuku.server.util.ServerSmartLogCollector

/**
 * Handles binder delivery to manager and client applications across allowed Android users,
 * as well as enumerating Shizuku/Nightzuku-capable installed packages.
 */
internal object BinderDelivery {

    fun getApplications(service: ShizukuService, userId: Int): ParcelableListSlice<PackageInfo> {
        val list = ArrayList<PackageInfo>()
        val users = ArrayList<Int>()
        if (userId == -1) {
            users.addAll(service.configManager.getAllowedUserIds())
        } else if (service.configManager.isUserAllowed(userId)) {
            users.add(userId)
        }

        for (user in users) {
            for (pi in InstalledPackagesCompat.getInstalledPackagesNoThrow(
                (PackageManager.GET_META_DATA or PackageManager.GET_PERMISSIONS).toLong(), user
            )) {
                if (ManagerIdentity.packageName == pi.packageName) continue
                val applicationInfo = pi.applicationInfo ?: continue

                val uid = applicationInfo.uid
                var flags = 0
                val entry = service.configManager.find(uid)
                if (entry != null) {
                    val entryPackages = entry.packages
                    if (entryPackages != null && !entryPackages.contains(pi.packageName)) {
                        continue
                    }
                    flags = entry.flags and ConfigManager.MASK_PERMISSION
                }

                if (flags != 0 || service.isTemporaryGrantActive(uid)) {
                    list.add(pi)
                } else if (ClientRouting.route(pi) != null) {
                    val metaData = applicationInfo.metaData
                    val wire = ClientRouting.route(pi)
                    if (wire == ClientRouting.Wire.NIGHTZUKU ||
                        (metaData != null && metaData.getBoolean("moe.shizuku.client.V3_SUPPORT", false))
                    ) {
                        list.add(pi)
                    }
                }
            }
        }
        return ParcelableListSlice(list)
    }

    fun sendBinderToClientForUser(
        service: ShizukuService,
        legacyBinder: Binder,
        nightBinder: Binder,
        userId: Int
    ) {
        try {
            for (pi in InstalledPackagesCompat.getInstalledPackagesNoThrow(
                PackageManager.GET_PERMISSIONS.toLong(), userId
            )) {
                val wire = ClientRouting.route(pi) ?: continue
                if (!service.shouldDeliverBinderForPackage(pi, wire, userId)) continue
                sendBinderToClientPackage(
                    pi,
                    wire,
                    legacyBinder,
                    nightBinder,
                    userId,
                    allowLegacyWire = service.configManager.isLegacyWireAllowed()
                )
            }
        } catch (tr: Throwable) {
            Service.LOGGER.e("exception when call getInstalledPackages", tr)
        }
    }

    fun sendBinderToClientPackage(
        pi: PackageInfo,
        primaryWire: ClientRouting.Wire,
        legacyBinder: Binder,
        nightBinder: Binder,
        userId: Int,
        allowLegacyWire: Boolean = true
    ) {
        if (primaryWire == ClientRouting.Wire.NIGHTZUKU) {
            sendBinderToUserApp(ClientRouting.Wire.NIGHTZUKU, nightBinder, pi.packageName, userId, true)
            if (allowLegacyWire && ClientRouting.supportsLegacyWire(pi)) {
                sendBinderToUserApp(ClientRouting.Wire.SHIZUKU, legacyBinder, pi.packageName, userId, false)
            }
        } else if (allowLegacyWire) {
            sendBinderToUserApp(ClientRouting.Wire.SHIZUKU, legacyBinder, pi.packageName, userId, true)
        }
    }

    fun sendBinderToManager(legacyBinder: Binder, nightBinder: Binder, userId: Int) {
        sendBinderToUserApp(ClientRouting.Wire.NIGHTZUKU, nightBinder, ManagerIdentity.packageName, userId, true)
        sendBinderToUserApp(ClientRouting.Wire.SHIZUKU, legacyBinder, ManagerIdentity.packageName, userId, false)
    }

    fun sendBinderToManager(binder: Binder, userId: Int) {
        sendBinderToUserApp(ClientRouting.Wire.SHIZUKU, binder, ManagerIdentity.packageName, userId, true)
    }

    fun sendBinderToUserApp(
        wire: ClientRouting.Wire,
        binder: Binder,
        packageName: String,
        userId: Int,
        retry: Boolean
    ) {
        try {
            DeviceIdleControllerApis.addPowerSaveTempWhitelistApp(packageName, 30 * 1000L, userId, 316, "shell")
            Service.LOGGER.v("Add %d:%s to power save temp whitelist for 30s", userId, packageName)
        } catch (tr: Throwable) {
            Service.LOGGER.e(tr, "Failed to add %d:%s to power save temp whitelist", userId, packageName)
        }

        // Manager provider authorities are fixed so native clients keep working with
        // stealth package ids; client providers stay in their own package.
        val name = if (packageName == ManagerIdentity.packageName) {
            ManagerIdentity.AUTHORITY_BASE + ClientRouting.providerSuffix(wire)
        } else {
            packageName + ClientRouting.providerSuffix(wire)
        }
        var provider: IContentProvider? = null
        val token: IBinder? = null

        try {
            val p = ActivityManagerApis.getContentProviderExternal(name, userId, token, name)
            provider = p
            if (p == null) {
                Service.LOGGER.v("provider is null %s %d", name, userId)
                return
            }
            if (!p.asBinder().pingBinder()) {
                Service.LOGGER.e("provider is dead %s %d", name, userId)

                if (retry) {
                    try {
                        ActivityManagerApis.removeContentProviderExternal(name, token)
                    } catch (tr: Throwable) {
                        Service.LOGGER.w(tr, "removeContentProviderExternal")
                    }
                    provider = null
                    ActivityManagerApis.forceStopPackageNoThrow(packageName, userId)
                    Service.LOGGER.e("kill %s in user %d and try again", packageName, userId)
                    Thread.sleep(1000)
                    sendBinderToUserApp(wire, binder, packageName, userId, false)
                }
                return
            }

            if (!retry) {
                Service.LOGGER.e("retry works")
            }

            val extra: Bundle
            val method: String
            if (wire == ClientRouting.Wire.NIGHTZUKU) {
                extra = Bundle().apply {
                    putBinder(NightProtocol.EXTRA_BINDER, binder)
                }
                method = NightProtocol.METHOD_SEND_BINDER
            } else {
                extra = Bundle().apply {
                    putParcelable(LegacyParcelCodec.LEGACY_BINDER_EXTRA_KEY, BinderContainer(binder))
                }
                method = "sendBinder"
            }

            val reply = IContentProviderUtils.callCompat(p, null, name, method, null, extra)
            if (reply != null) {
                Service.LOGGER.i("send binder (%s) to user app %s in user %d", wire.name, packageName, userId)
            } else {
                Service.LOGGER.w("failed to send binder (%s) to user app %s in user %d", wire.name, packageName, userId)
            }
        } catch (tr: Throwable) {
            Service.LOGGER.e(tr, "failed send binder (%s) to user app %s in user %d", wire.name, packageName, userId)
            if (packageName == ManagerIdentity.packageName) {
                ServerSmartLogCollector.recordServerError(
                    category = "SEND_BINDER_MANAGER_FAILED",
                    summary = "Failed to send ${wire.name} binder to manager app in user $userId",
                    throwable = tr
                )
            }
        } finally {
            if (provider != null) {
                try {
                    ActivityManagerApis.removeContentProviderExternal(name, token)
                } catch (tr: Throwable) {
                    Service.LOGGER.w(tr, "removeContentProviderExternal")
                }
            }
        }
    }
}
