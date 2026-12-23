package moe.shizuku.manager.adb

import android.util.Log
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_RSAPUBLICKEY
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_SIGNATURE
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_TOKEN
import moe.shizuku.manager.adb.AdbProtocol.A_AUTH
import moe.shizuku.manager.adb.AdbProtocol.A_CLSE
import moe.shizuku.manager.adb.AdbProtocol.A_CNXN
import moe.shizuku.manager.adb.AdbProtocol.A_MAXDATA
import moe.shizuku.manager.adb.AdbProtocol.A_OKAY
import moe.shizuku.manager.adb.AdbProtocol.A_OPEN
import moe.shizuku.manager.adb.AdbProtocol.A_STLS
import moe.shizuku.manager.adb.AdbProtocol.A_STLS_VERSION
import moe.shizuku.manager.adb.AdbProtocol.A_VERSION
import moe.shizuku.manager.adb.AdbProtocol.A_WRTE
import rikka.core.util.BuildUtils
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLException
import javax.net.ssl.SSLProtocolException
import javax.net.ssl.SSLSocket

private const val TAG = "AdbClient"
private const val CONNECT_TIMEOUT_MS = 10_000
private const val SO_TIMEOUT_MS = 30_000
private const val AUTH_TOKEN_BYTES = 20

class AdbClient @JvmOverloads constructor(
    private val host: String,
    private val port: Int,
    private val key: AdbKey,
    private val requireTls: Boolean = false
) : Closeable {

    @Volatile
    private var closed = false
    @Volatile
    private var socket: Socket? = null
    @Volatile
    private var plainInputStream: DataInputStream? = null
    @Volatile
    private var plainOutputStream: DataOutputStream? = null

    @Volatile
    private var useTls = false

    @Volatile
    private var tlsSocket: SSLSocket? = null
    @Volatile
    private var tlsInputStream: DataInputStream? = null
    @Volatile
    private var tlsOutputStream: DataOutputStream? = null

    private val inputStream: DataInputStream
        get() = (if (useTls) tlsInputStream else plainInputStream)
            ?: throw IllegalStateException("ADB input stream is not open")

    private val outputStream: DataOutputStream
        get() = (if (useTls) tlsOutputStream else plainOutputStream)
            ?: throw IllegalStateException("ADB output stream is not open")

    fun connect() {
        val rawSocket = Socket()
        rawSocket.tcpNoDelay = true
        rawSocket.soTimeout = SO_TIMEOUT_MS
        socket = rawSocket
        if (closed) {
            close()
            throw IOException("ADB client closed")
        }
        rawSocket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        plainInputStream = DataInputStream(rawSocket.getInputStream())
        plainOutputStream = DataOutputStream(rawSocket.getOutputStream())

        write(A_CNXN, A_VERSION, A_MAXDATA, "host::")

        var message = read()
        if (message.command == A_STLS) {
            if (!BuildUtils.atLeast29) {
                error("Connect to adb with TLS is not supported before Android 9")
            }
            write(A_STLS, A_STLS_VERSION, 0)

            val sslContext = key.sslContext
            val createdTlsSocket = sslContext.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket
            createdTlsSocket.soTimeout = SO_TIMEOUT_MS
            tlsSocket = createdTlsSocket
            if (closed) {
                close()
                throw IOException("ADB client closed")
            }
            try {
                createdTlsSocket.startHandshake()
                Log.d(TAG, "Handshake succeeded.")

                tlsInputStream = DataInputStream(createdTlsSocket.inputStream)
                tlsOutputStream = DataOutputStream(createdTlsSocket.outputStream)
                useTls = true

                // In TLS 1.3, adbd sends its fatal certificate-rejection alert on the first read
                // after startHandshake() returns.
                message = read()
            } catch (e: SSLProtocolException) {
                throw AdbPairingRequiredException("Wireless ADB TLS client certificate rejected; pairing required", e)
            } catch (e: SSLException) {
                if (e.cause is SSLProtocolException || e.message?.contains(" alert ", ignoreCase = true) == true) {
                    throw AdbPairingRequiredException("Wireless ADB TLS handshake rejected; pairing required", e)
                }
                throw e
            }
        } else if (message.command == A_AUTH) {
            if (requireTls) {
                throw AdbException("Server requested legacy A_AUTH when TLS is required")
            }
            validateAuthToken(message)
            write(A_AUTH, ADB_AUTH_SIGNATURE, 0, key.sign(message.data))

            message = read()
            if (message.command != A_CNXN) {
                validateAuthToken(message)
                write(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, key.adbPublicKey)
                message = read()
            }
        }

        if (requireTls && !useTls) {
            throw AdbException("Server did not negotiate TLS (A_STLS)")
        }
        if (message.command != A_CNXN) error("not A_CNXN")
    }

    private fun validateAuthToken(message: AdbMessage) {
        if (message.command != A_AUTH || message.arg0 != ADB_AUTH_TOKEN || message.data_length != AUTH_TOKEN_BYTES) {
            adbError("Invalid ADB authentication token")
        }
    }

    fun shellCommand(command: String, listener: ((ByteArray) -> Unit)?) {
        val localId = 1
        write(A_OPEN, localId, 0, "shell:$command")

        var message = read()
        when (message.command) {
            A_OKAY -> {
                while (true) {
                    message = read()
                    val remoteId = message.arg0
                    if (message.command == A_WRTE) {
                        if (message.data_length > 0) {
                            listener?.invoke(message.data!!)
                        }
                        write(A_OKAY, localId, remoteId)
                    } else if (message.command == A_CLSE) {
                        write(A_CLSE, localId, remoteId)
                        break
                    } else {
                        error("not A_WRTE or A_CLSE")
                    }
                }
            }
            A_CLSE -> {
                val remoteId = message.arg0
                write(A_CLSE, localId, remoteId)
            }
            else -> {
                error("not A_OKAY or A_CLSE")
            }
        }
    }

    /**
     * Switches `adbd` into TCP/IP listening mode on [port] via the ADB `tcpip:<port>` service.
     *
     * Because `adbd` restarts itself immediately after accepting `tcpip:<port>`, an EOF or socket
     * close after `A_OKAY` is treated as normal completion.
     */
    fun enableTcpIp(port: Int): String {
        require(port in 1..65535) { "Invalid ADB TCP port: $port" }
        return openRestartService("tcpip:$port", "restarting into TCP mode")
    }

    /**
     * Switches `adbd` back into USB mode via the ADB `usb:` service.
     *
     * Because `adbd` restarts itself immediately after accepting `usb:`, an EOF or socket
     * close after `A_OKAY` is treated as normal completion.
     */
    fun enableUsb(): String {
        return openRestartService("usb:", "restarting into USB mode")
    }

    private fun openRestartService(service: String, phase: String): String {
        val localId = 2
        val output = StringBuilder()
        write(A_OPEN, localId, 0, service)

        var message = read()
        when (message.command) {
            A_OKAY -> {
                try {
                    while (true) {
                        message = read()
                        val remoteId = message.arg0
                        if (message.command == A_WRTE) {
                            if (message.data_length > 0 && message.data != null) {
                                output.append(String(message.data))
                            }
                            write(A_OKAY, localId, remoteId)
                        } else if (message.command == A_CLSE) {
                            write(A_CLSE, localId, remoteId)
                            break
                        } else {
                            break
                        }
                    }
                } catch (e: IOException) {
                    // adbd closes the connection while restarting.
                    Log.d(TAG, "ADB connection closed while $phase", e)
                }
            }
            A_CLSE -> {
                write(A_CLSE, localId, message.arg0)
                throw AdbException("adbd rejected $service")
            }
            else -> {
                error("not A_OKAY or A_CLSE")
            }
        }
        return output.toString().trim()
    }

    private fun write(command: Int, arg0: Int, arg1: Int, data: ByteArray? = null) = write(AdbMessage(command, arg0, arg1, data))

    private fun write(command: Int, arg0: Int, arg1: Int, data: String) = write(AdbMessage(command, arg0, arg1, data))

    private fun write(message: AdbMessage) {
        outputStream.write(message.toByteArray())
        outputStream.flush()
        Log.d(TAG, "write ${message.toStringShort()}")
    }

    private fun read(): AdbMessage {
        val message = AdbMessage.readFrom(inputStream)
        Log.d(TAG, "read ${message.toStringShort()}")
        return message
    }

    override fun close() {
        closed = true
        // Close sockets first so any blocked I/O unblocks immediately before closing wrapper streams.
        runCatching { tlsSocket?.close() }
        runCatching { socket?.close() }
        runCatching { tlsInputStream?.close() }
        runCatching { tlsOutputStream?.close() }
        runCatching { plainInputStream?.close() }
        runCatching { plainOutputStream?.close() }
    }
}
