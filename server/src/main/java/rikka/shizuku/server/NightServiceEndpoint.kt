package rikka.shizuku.server

import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.RemoteException
import android.os.SystemProperties
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import kerneldroid.nightzuku.api.NightProtocol
import moe.shizuku.server.IShizukuApplication
import moe.shizuku.server.IShizukuServiceConnection
import rikka.hidden.compat.PackageManagerApis
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.server.util.Logger
import rikka.shizuku.server.util.OsUtils
import rikka.shizuku.server.util.ServerSmartLogCollector

class NightServiceEndpoint(
    private val service: ShizukuService
) : Binder() {

    private val logger = Logger("NightEndpoint")
    private val nightCallbacks = ConcurrentHashMap<Int, IBinder>()
    private val nightCallbackDeaths = ConcurrentHashMap<Int, IBinder.DeathRecipient>()
    private val callbackUids = ConcurrentHashMap<Int, Int>()
    private val execExecutor = NightExecExecutor(service, logger, ::notifyExecResult)

    init {
        attachInterface(null, NightProtocol.DESCRIPTOR)
    }

    internal fun shutdown() {
        execExecutor.shutdown()
    }

    override fun getInterfaceDescriptor(): String = NightProtocol.DESCRIPTOR

    fun hasNightCallback(pid: Int): Boolean = nightCallbacks.containsKey(pid)

    fun notifyPermissionChanged(uid: Int, pid: Int, allowed: Boolean, rationale: Boolean, capabilities: Int): Boolean {
        val cb = nightCallbacks[pid] ?: return false
        val data = Parcel.obtain()
        return try {
            data.writeInterfaceToken(NightProtocol.CALLBACK_DESCRIPTOR)
            data.writeInt(if (allowed) 1 else 0)
            data.writeInt(if (rationale) 1 else 0)
            data.writeInt(capabilities)
            cb.transact(NightProtocol.CALLBACK_ON_PERMISSION_CHANGED, data, null, IBinder.FLAG_ONEWAY)
        } catch (t: Throwable) {
            logger.w(t, "notifyPermissionChanged failed for uid=%d pid=%d", uid, pid)
            false
        } finally {
            data.recycle()
        }
    }

    fun notifyRequestPermissionResult(uid: Int, pid: Int, requestCode: Int, allowed: Boolean, capabilities: Int): Boolean {
        val cb = nightCallbacks[pid] ?: return false
        val data = Parcel.obtain()
        return try {
            data.writeInterfaceToken(NightProtocol.CALLBACK_DESCRIPTOR)
            data.writeInt(requestCode)
            data.writeInt(if (allowed) 1 else 0)
            data.writeInt(capabilities)
            cb.transact(NightProtocol.CALLBACK_ON_REQUEST_PERMISSION_RESULT, data, null, IBinder.FLAG_ONEWAY)
        } catch (t: Throwable) {
            logger.w(t, "notifyRequestPermissionResult failed for uid=%d pid=%d", uid, pid)
            false
        } finally {
            data.recycle()
        }
    }

    fun notifyExecResult(
        pid: Int,
        callId: Long,
        exitCode: Int,
        timedOut: Boolean,
        stdout: ByteArray,
        stderr: ByteArray
    ): Boolean {
        val cb = nightCallbacks[pid] ?: return false
        val data = Parcel.obtain()
        return try {
            data.writeInterfaceToken(NightProtocol.CALLBACK_DESCRIPTOR)
            data.writeLong(callId)
            data.writeInt(exitCode)
            data.writeInt(if (timedOut) 1 else 0)
            data.writeByteArray(stdout)
            data.writeByteArray(stderr)
            cb.transact(NightProtocol.CALLBACK_ON_EXEC_RESULT, data, null, IBinder.FLAG_ONEWAY)
        } catch (t: Throwable) {
            logger.w(t, "notifyExecResult failed for pid=%d callId=%d", pid, callId)
            false
        } finally {
            data.recycle()
        }
    }

    @Throws(RemoteException::class)
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            ServerConstants.BINDER_TRANSACTION_prepareOffline,
            ServerConstants.BINDER_TRANSACTION_commitOffline -> return service.onTransact(code, data, reply, flags)
            INTERFACE_TRANSACTION -> {
                reply?.writeString(NightProtocol.DESCRIPTOR)
                return true
            }
            NightProtocol.TRANSACTION_ATTACH -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                handleAttach(data, replyParcel)
                return true
            }
            NightProtocol.TRANSACTION_TRANSACT_REMOTE -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                handleTransactRemote(data, reply, flags)
                return true
            }
            NightProtocol.TRANSACTION_EXEC_FAST -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                execExecutor.handleExecFast(data, replyParcel)
                return true
            }
            NightProtocol.TRANSACTION_EXEC_FAST_FD -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                execExecutor.handleExecFastFd(data, replyParcel)
                return true
            }
            NightProtocol.TRANSACTION_EXEC_ASYNC -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                execExecutor.handleExecAsync(data, ::resolveOnewayCallingPid)
                return true
            }
            NightProtocol.TRANSACTION_EXEC_ASYNC_FD -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                execExecutor.handleExecAsyncFd(data, ::resolveOnewayCallingPid)
                return true
            }
            NightProtocol.TRANSACTION_CANCEL_EXEC -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                execExecutor.handleCancelExec(data, ::resolveOnewayCallingPid)
                return true
            }
            NightProtocol.TRANSACTION_CHECK_PERMISSION -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                handleCheckPermission(replyParcel)
                return true
            }
            NightProtocol.TRANSACTION_REQUEST_PERMISSION -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val requestCode = data.readInt()
                service.requestPermissionFromNightWire(Binder.getCallingUid(), Binder.getCallingPid(), requestCode)
                reply?.writeNoException()
                return true
            }
            NightProtocol.TRANSACTION_GET_SYSTEM_PROPERTY -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                val name = data.readString() ?: ""
                val defaultValue = data.readString()
                val callingUid = Binder.getCallingUid()
                val callingPid = Binder.getCallingPid()
                service.enforceCallingPermission("getSystemProperty")
                TransactGuard.enforceCapability(
                    service.configManager,
                    callingUid,
                    service.checkCallerManagerPermission("getSystemProperty", callingUid, callingPid),
                    NightProtocol.CAP_SYSTEM_PROPS,
                    "getSystemProperty",
                    service.isTemporaryGrantActive(callingUid)
                )
                val value = try {
                    SystemProperties.get(name, defaultValue)
                } catch (t: Throwable) {
                    throw IllegalStateException(t.message)
                }
                replyParcel.writeNoException()
                replyParcel.writeString(value)
                return true
            }
            NightProtocol.TRANSACTION_SET_SYSTEM_PROPERTY -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                val name = data.readString() ?: ""
                val value = data.readString() ?: ""
                val callingUid = Binder.getCallingUid()
                val callingPid = Binder.getCallingPid()
                service.enforceCallingPermission("setSystemProperty")
                TransactGuard.enforceCapability(
                    service.configManager,
                    callingUid,
                    service.checkCallerManagerPermission("setSystemProperty", callingUid, callingPid),
                    NightProtocol.CAP_SYSTEM_PROPS,
                    "setSystemProperty",
                    service.isTemporaryGrantActive(callingUid)
                )
                try {
                    SystemProperties.set(name, value)
                } catch (t: Throwable) {
                    throw IllegalStateException(t.message)
                }
                replyParcel.writeNoException()
                return true
            }
            NightProtocol.TRANSACTION_CLAIM_USER_SERVICE -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                val token = data.readString()
                val callingUid = Binder.getCallingUid()
                val callingPid = Binder.getCallingPid()
                if (callingUid != OsUtils.getUid()) {
                    throw SecurityException("claimUserServiceLaunch may only be invoked by the privileged starter uid")
                }
                val claimed = token != null && service.userServiceManager.claimUserServiceLaunch(token, callingPid)
                replyParcel.writeNoException()
                replyParcel.writeInt(if (claimed) 1 else 0)
                return true
            }
            NightProtocol.TRANSACTION_GET_UID_CAPABILITIES -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                service.enforceManagerPermission("getUidCapabilities")
                val targetUid = data.readInt()
                val entry = service.configManager.find(targetUid)
                val caps = TransactGuard.effectiveCapabilities(
                    entry,
                    service.configManager.isAccessPaused(),
                    service.isTemporaryGrantActive(targetUid)
                )
                replyParcel.writeNoException()
                replyParcel.writeInt(caps)
                return true
            }
            NightProtocol.TRANSACTION_SET_UID_CAPABILITIES -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                service.enforceManagerPermission("setUidCapabilities")
                val targetUid = data.readInt()
                val caps = data.readInt() and NightProtocol.MASK_CAPABILITIES
                val packages = PackageManagerApis.getPackagesForUidNoThrow(targetUid).toMutableList()
                service.configManager.update(targetUid, packages, NightProtocol.MASK_CAPABILITIES, caps)
                service.notifyCapabilitiesUpdated(targetUid)
                replyParcel.writeNoException()
                return true
            }
            NightProtocol.TRANSACTION_GET_ACCESS_PAUSED -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                service.enforceManagerPermission("getAccessPaused")
                replyParcel.writeNoException()
                replyParcel.writeInt(if (service.configManager.isAccessPaused()) 1 else 0)
                return true
            }
            NightProtocol.TRANSACTION_SET_ACCESS_PAUSED -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                service.enforceManagerPermission("setAccessPaused")
                val paused = data.readInt() != 0
                service.setAccessPaused(paused)
                replyParcel.writeNoException()
                return true
            }
            NightProtocol.TRANSACTION_GET_SERVER_DIAGNOSTICS -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                service.enforceCallingPermission("getServerDiagnostics")
                val isManager = service.checkCallerManagerPermission(
                    "getServerDiagnostics",
                    Binder.getCallingUid(),
                    Binder.getCallingPid()
                )
                val smartBundle = if (isManager) ServerSmartLogCollector.buildSmartLogsBundle() else null
                val diagnostics = Bundle().apply {
                    putInt("uid", OsUtils.getUid())
                    putInt("pid", OsUtils.getPid())
                    putInt("protocolVersion", NightProtocol.PROTOCOL_VERSION)
                    putInt("minProtocolVersion", NightProtocol.MIN_PROTOCOL_VERSION)
                    putString("seContext", OsUtils.getSELinuxContext())
                    putBoolean("accessPaused", service.configManager.isAccessPaused())
                    putBoolean("nightDogEnabled", service.configManager.getNightDogEnabled())
                    putInt("activeClientsCount", service.clientManager.getActiveClients().size)
                    putBoolean("supportsExtendedAppProcessCmdline", true)
                    putInt("maxAppProcessCmdlineBytes", LargeCommandTransport.MAX_EXTENDED_CMD_BYTES)
                    putInt("safeInlineArgBytes", LargeCommandTransport.SAFE_SINGLE_ARG_BYTES)
                    putString("extendedCmdlineTransport", LargeCommandTransport.TRANSPORT_ID)
                    if (smartBundle != null) {
                        putInt("smartSnapshotCount", smartBundle.getInt("snapshotCount", 0))
                        putString("serializedSmartSnapshots", smartBundle.getString("serializedSnapshots"))
                        putString("qprCompatAudit", smartBundle.getString("qprCompatAudit"))
                    }
                }
                replyParcel.writeNoException()
                replyParcel.writeBundle(diagnostics)
                return true
            }
            NightProtocol.TRANSACTION_ADD_USER_SERVICE -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                val connBinder = data.readStrongBinder()
                val conn = IShizukuServiceConnection.Stub.asInterface(connBinder)
                val options = data.readBundle(Bundle::class.java.classLoader) ?: Bundle()
                val res = service.addUserService(conn, options)
                replyParcel.writeNoException()
                replyParcel.writeInt(res)
                return true
            }
            NightProtocol.TRANSACTION_REMOVE_USER_SERVICE -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                val connBinder = data.readStrongBinder()
                val conn = IShizukuServiceConnection.Stub.asInterface(connBinder)
                val options = data.readBundle(Bundle::class.java.classLoader) ?: Bundle()
                val res = service.removeUserService(conn, options)
                replyParcel.writeNoException()
                replyParcel.writeInt(res)
                return true
            }
            NightProtocol.TRANSACTION_NEW_PROCESS -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                val cmd = data.createStringArray()
                if (cmd.isNullOrEmpty()) {
                    throw IllegalArgumentException("Command array must not be empty")
                }
                val env = data.createStringArray()
                val dir = data.readString()
                replyNewProcess(cmd, env, dir, replyParcel)
                return true
            }
            NightProtocol.TRANSACTION_NEW_PROCESS_FD -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val replyParcel = reply ?: return true
                service.enforceShellExecution("newProcess", Binder.getCallingUid(), Binder.getCallingPid())
                val decoded = execExecutor.decodeCommandPipe(ParcelFileDescriptor.CREATOR.createFromParcel(data))
                replyNewProcess(decoded.cmd, decoded.env, decoded.dir, replyParcel)
                return true
            }
        }
        if (service.onTransactRish(code, data, reply, flags)) {
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun unlinkCallback(pid: Int) {
        callbackUids.remove(pid)
        val oldBinder = nightCallbacks.remove(pid)
        val oldDeath = nightCallbackDeaths.remove(pid)
        if (oldBinder != null && oldDeath != null) {
            try {
                oldBinder.unlinkToDeath(oldDeath, 0)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.d("unlinkToDeath failed while removing Night callback for pid=$pid", t)
            }
        }
    }

    private fun handleAttach(data: Parcel, reply: Parcel) {
        val callbackBinder = data.readStrongBinder()
        val clientProtocolVersion = data.readInt()
        val packageName = data.readString() ?: throw IllegalArgumentException("packageName is null")

        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()

        val packages = PackageManagerApis.getPackagesForUidNoThrow(callingUid)
        if (!packages.contains(packageName)) {
            throw SecurityException("Package $packageName does not belong to calling uid $callingUid")
        }

        val handshakeStatus = when {
            clientProtocolVersion < NightProtocol.MIN_PROTOCOL_VERSION -> NightProtocol.ATTACH_STATUS_CLIENT_TOO_OLD
            clientProtocolVersion > NightProtocol.PROTOCOL_VERSION -> NightProtocol.ATTACH_STATUS_SERVER_TOO_OLD
            else -> NightProtocol.ATTACH_STATUS_OK
        }

        if (handshakeStatus != NightProtocol.ATTACH_STATUS_OK) {
            unlinkCallback(callingPid)
            reply.writeNoException()
            reply.writeInt(handshakeStatus)
            reply.writeInt(NightProtocol.PROTOCOL_VERSION)
            reply.writeInt(NightProtocol.MIN_PROTOCOL_VERSION)
            return
        }

        unlinkCallback(callingPid)
        if (callbackBinder != null) {
            val recipient = IBinder.DeathRecipient {
                if (nightCallbacks.remove(callingPid, callbackBinder)) {
                    nightCallbackDeaths.remove(callingPid)
                }
                callbackUids.remove(callingPid, callingUid)
                execExecutor.cancelActiveExecCallsForPid(callingPid)
                service.onClientProcessDied(callingUid, callingPid)
            }
            try {
                callbackBinder.linkToDeath(recipient, 0)
                nightCallbacks[callingPid] = callbackBinder
                nightCallbackDeaths[callingPid] = recipient
                callbackUids[callingPid] = callingUid
            } catch (_: RemoteException) {
                nightCallbacks.remove(callingPid, callbackBinder)
                nightCallbackDeaths.remove(callingPid, recipient)
                callbackUids.remove(callingPid, callingUid)
            }
        }

        val fallbackBinder = Binder()
        val bridgeApp = object : IShizukuApplication {
            override fun asBinder(): IBinder = callbackBinder ?: fallbackBinder

            override fun bindApplication(bundle: Bundle?) {
                if (bundle == null) return
                val allowed = bundle.getBoolean(ShizukuApiConstants.BIND_APPLICATION_PERMISSION_GRANTED, false)
                val rationale = bundle.getBoolean(ShizukuApiConstants.BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE, false)
                val caps = TransactGuard.effectiveCapabilities(
                    service.configManager.find(callingUid),
                    service.configManager.isAccessPaused(),
                    service.isTemporaryGrantActive(callingUid)
                )
                notifyPermissionChanged(callingUid, callingPid, allowed, rationale, caps)
            }

            override fun dispatchRequestPermissionResult(requestCode: Int, bundle: Bundle?) {
                val allowed = bundle?.getBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED, false) ?: false
                val caps = TransactGuard.effectiveCapabilities(
                    service.configManager.find(callingUid),
                    service.configManager.isAccessPaused(),
                    service.isTemporaryGrantActive(callingUid)
                )
                notifyRequestPermissionResult(callingUid, callingPid, requestCode, allowed, caps)
            }
        }

        val record = service.attachNightClient(callingUid, callingPid, bridgeApp, packageName, clientProtocolVersion)
        val entry = service.configManager.find(callingUid)
        val isManager = service.checkCallerManagerPermission("attach", callingUid, callingPid)
        val paused = service.configManager.isAccessPaused()
        val grantState = when {
            isManager || (!paused && record != null && record.allowed) -> NightProtocol.STATE_GRANTED
            entry?.isDenied() == true -> NightProtocol.STATE_DENIED_PERMANENT
            else -> NightProtocol.STATE_UNDETERMINED
        }
        val capabilities = if (isManager) {
            NightProtocol.MASK_CAPABILITIES
        } else {
            TransactGuard.effectiveCapabilities(entry, paused, service.isTemporaryGrantActive(callingUid))
        }

        reply.writeNoException()
        reply.writeInt(NightProtocol.ATTACH_STATUS_OK)
        reply.writeInt(NightProtocol.PROTOCOL_VERSION)
        reply.writeInt(NightProtocol.MIN_PROTOCOL_VERSION)
        reply.writeInt(OsUtils.getUid())
        reply.writeInt(grantState)
        reply.writeInt(capabilities)
        reply.writeString(OsUtils.getSELinuxContext())
    }

    @Throws(RemoteException::class)
    private fun handleTransactRemote(data: Parcel, reply: Parcel?, flags: Int) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        service.enforceCallingPermission("transactRemote")
        TransactGuard.enforceCapability(
            service.configManager,
            callingUid,
            service.checkCallerManagerPermission("transactRemote", callingUid, callingPid),
            NightProtocol.CAP_BINDER_PROXY,
            "transactRemote",
            service.isTemporaryGrantActive(callingUid)
        )

        val targetBinder = data.readStrongBinder()
        val targetCode = data.readInt()
        val targetFlags = data.readInt()

        TransactGuard.verifyTargetBinder(targetBinder, service, this)

        val newData = Parcel.obtain()
        try {
            try {
                newData.appendFrom(data, data.dataPosition(), data.dataAvail())
            } catch (t: Throwable) {
                throw IllegalArgumentException("Failed to copy transaction payload", t)
            }
            val identity = Binder.clearCallingIdentity()
            try {
                targetBinder.transact(targetCode, newData, reply, targetFlags)
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        } finally {
            newData.recycle()
        }
    }

    private fun handleCheckPermission(reply: Parcel) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        val isManager = service.checkCallerManagerPermission("checkPermission", callingUid, callingPid)
        val paused = service.configManager.isAccessPaused()
        val allowed = isManager || (!paused && service.checkSelfPermission())
        val entry = service.configManager.find(callingUid)
        val rationale = !allowed && (entry?.isDenied() == true)
        val caps = if (isManager) {
            NightProtocol.MASK_CAPABILITIES
        } else {
            TransactGuard.effectiveCapabilities(entry, paused, service.isTemporaryGrantActive(callingUid))
        }

        reply.writeNoException()
        reply.writeInt(if (allowed) 1 else 0)
        reply.writeInt(if (rationale) 1 else 0)
        reply.writeInt(caps)
    }

    private fun replyNewProcess(
        cmd: Array<String>,
        env: Array<String>?,
        dir: String?,
        reply: Parcel
    ) {
        val proc = service.newProcess(cmd, env, dir)
        val exitFd = runCatching { proc.exitFd }.getOrNull()
        reply.writeNoException()
        reply.writeStrongBinder(proc.asBinder())
        if (exitFd != null) {
            reply.writeInt(1)
            exitFd.use {
                it.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
            }
        } else {
            reply.writeInt(0)
        }
    }

    /**
     * Oneway binder transactions report a sender PID of 0. Resolve the caller from the explicit
     * PID hint sent by newer clients, or fall back to the unique registered callback for the UID.
     * A PID hint is only honoured when it maps back to the calling UID.
     */
    private fun resolveOnewayCallingPid(reportedPid: Int, callingUid: Int): Int {
        val binderPid = Binder.getCallingPid()
        if (binderPid > 0) {
            return binderPid
        }
        if (reportedPid > 0 && callbackUids[reportedPid] == callingUid) {
            return reportedPid
        }
        var match = 0
        for ((pid, uid) in callbackUids) {
            if (uid == callingUid) {
                if (match != 0) {
                    return 0
                }
                match = pid
            }
        }
        return match
    }
}
