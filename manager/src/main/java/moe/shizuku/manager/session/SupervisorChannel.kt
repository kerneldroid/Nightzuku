package moe.shizuku.manager.session

import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.server.ServerConstants

/** A single request, bound to one verified server Binder. Never persisted or exported. */
internal class SupervisorChannel private constructor(
    private val server: IBinder,
    private val ticket: Long,
    private val commands: ParcelFileDescriptor,
    private val events: ParcelFileDescriptor
) : Closeable {
    fun commit(mode: OfflineMode) {
        val request = Parcel.obtain()
        try {
            request.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            request.writeLong(ticket)
            request.writeInt(mode.exitCode)
            // The reply comes from the parent after waitpid, since the Binder owner exits.
            check(server.transact(ServerConstants.BINDER_TRANSACTION_commitOffline, request, null, IBinder.FLAG_ONEWAY))
        } finally {
            request.recycle()
        }
    }

    fun next(timeoutMs: Int): Int {
        val poll = StructPollfd().apply {
            fd = this@SupervisorChannel.events.fileDescriptor
            this.events = OsConstants.POLLIN.toShort()
        }
        check(Os.poll(arrayOf(poll), timeoutMs) > 0) { "Supervisor acknowledgement timed out" }
        val event = ByteArray(1)
        return if (Os.read(events.fileDescriptor, event, 0, 1) == 1) event[0].toInt() else -1
    }

    fun send(command: Char) {
        check(Os.write(commands.fileDescriptor, byteArrayOf(command.code.toByte()), 0, 1) == 1)
    }

    override fun close() {
        try {
            commands.close()
        } finally {
            events.close()
        }
    }

    companion object {
        fun prepare(server: IBinder): SupervisorChannel {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
                check(server.transact(ServerConstants.BINDER_TRANSACTION_prepareOffline, data, reply, 0))
                reply.readException()
                val ticket = reply.readLong()
                check(ticket > 0) { "Offline restart unavailable" }
                val tx = checkNotNull(reply.readFileDescriptor())
                try {
                    val rx = checkNotNull(reply.readFileDescriptor())
                    return SupervisorChannel(server, ticket, tx, rx)
                } catch (failure: Throwable) {
                    tx.close()
                    throw failure
                }
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }
}
