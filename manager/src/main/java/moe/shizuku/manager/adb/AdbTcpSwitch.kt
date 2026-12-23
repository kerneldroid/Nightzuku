package moe.shizuku.manager.adb

import android.os.SystemProperties
import android.util.Log
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.delay

/**
 * Coordinates switching `adbd` to TCP/IP mode **before** spawning `shizuku_server`.
 *
 * In ADB mode (`UID 2000`), `rust/starter` cannot move `shizuku_server` out of `adbd`'s cgroup
 * under SELinux, so calling `tcpip:<port>` after `Starter.internalCommand` restarts `adbd` and
 * kills the freshly started server. Switching first ensures the server is launched under the
 * already-restarted `adbd` process group.
 */
object AdbTcpSwitch {

    private const val TAG = "AdbTcpSwitch"
    private const val DEFAULT_WAIT_TIMEOUT_MS = 6_000L
    private const val POLL_INTERVAL_MS = 200L
    private const val PROBE_TIMEOUT_MS = 400

    enum class PortState {
        FREE,
        ADB_LISTENING,
        OCCUPIED_NON_ADB
    }

    data class SwitchResult(
        val readyTcpPort: Int?,
        val response: String = "",
        val restartedAdbd: Boolean = false,
        val skippedReason: String? = null
    )

    internal fun inspectLoopbackPort(
        port: Int,
        host: String = AdbPortScanner.LOOPBACK_IP,
        connectTimeoutMs: Int = PROBE_TIMEOUT_MS,
        probeTimeoutMs: Int = PROBE_TIMEOUT_MS
    ): PortState {
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return PortState.FREE
        val tcpOpen = try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(addr, port), connectTimeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
        if (!tcpOpen) return PortState.FREE
        val scanner = AdbPortScanner(
            host = host,
            requireTlsOnly = false,
            connectTimeoutMs = connectTimeoutMs,
            probeTimeoutMs = probeTimeoutMs,
            onPort = {}
        )
        return if (scanner.probePort(addr, port)) {
            PortState.ADB_LISTENING
        } else {
            PortState.OCCUPIED_NON_ADB
        }
    }

    internal fun readActiveTcpPort(): Int = runCatching {
        SystemProperties.getInt("service.adb.tcp.port", -1)
    }.getOrDefault(-1)

    /**
     * Switches the connected TLS `adbd` session to `tcpip:[targetPort]` when safe, and waits for
     * `service.adb.tcp.port` or a live loopback ADB listener on [targetPort].
     *
     * Note: when [SwitchResult.restartedAdbd] is `true`, the caller's original TLS [client]
     * connection has been dropped by `adbd` restart and must not be reused without reconnecting.
     */
    suspend fun switchBeforeStart(
        client: AdbClient,
        currentPort: Int,
        targetPort: Int,
        waitTimeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
        portInspector: (Int) -> PortState = ::inspectLoopbackPort,
        tcpPortPropertyReader: () -> Int = ::readActiveTcpPort,
        logWarning: (String, Throwable?) -> Unit = { msg, err ->
            if (err != null) Log.w(TAG, msg, err) else Log.w(TAG, msg)
        }
    ): SwitchResult {
        if (currentPort == targetPort) {
            return SwitchResult(readyTcpPort = null, restartedAdbd = false, skippedReason = "already_on_target_port")
        }
        when (portInspector(targetPort)) {
            PortState.ADB_LISTENING -> {
                return SwitchResult(readyTcpPort = null, restartedAdbd = false, skippedReason = "adb_already_listening")
            }
            PortState.OCCUPIED_NON_ADB -> {
                logWarning("Skipping tcpip:$targetPort switch because port is already in use by another listener", null)
                return SwitchResult(readyTcpPort = null, restartedAdbd = false, skippedReason = "port_occupied")
            }
            PortState.FREE -> Unit
        }

        val response = try {
            client.enableTcpIp(targetPort)
        } catch (t: Throwable) {
            logWarning("Pre-start switch to tcpip:$targetPort failed", t)
            return SwitchResult(readyTcpPort = null, restartedAdbd = false, skippedReason = "enable_failed")
        }

        val deadline = System.currentTimeMillis() + waitTimeoutMs
        while (System.currentTimeMillis() < deadline) {
            val propPort = tcpPortPropertyReader()
            if ((propPort == -1 || propPort == targetPort) &&
                portInspector(targetPort) == PortState.ADB_LISTENING
            ) {
                return SwitchResult(readyTcpPort = targetPort, response = response, restartedAdbd = true)
            }
            delay(POLL_INTERVAL_MS)
        }
        logWarning("Timed out waiting for adbd on tcpip:$targetPort after switch", null)
        return SwitchResult(readyTcpPort = null, response = response, restartedAdbd = true, skippedReason = "wait_timeout")
    }
}
