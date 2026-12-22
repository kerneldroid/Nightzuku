package rikka.shizuku.server

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import kerneldroid.nightzuku.api.LargeExecCodec

/** Reads the SDK's large-command pipe without waiting indefinitely for an incomplete request. */
internal object CommandPipe {
    private const val READ_TIMEOUT_MS = 10_000L

    fun decode(descriptor: ParcelFileDescriptor): LargeExecCodec.DecodedExecRequest = descriptor.use {
        val fd = it.fileDescriptor
        try {
            if (!OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)) {
                throw IOException("Expected a command payload pipe")
            }
            val flags = PipeFlags.apply(fd, OsConstants.F_GETFL, 0)
            PipeFlags.apply(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
            val pollFd = StructPollfd().apply {
                this.fd = fd
                events = OsConstants.POLLIN.toShort()
            }
            val pollFds = arrayOf(pollFd)
            val deadline = SystemClock.elapsedRealtime() + READ_TIMEOUT_MS
            LargeExecCodec.decodeFromStream(object : InputStream() {
                override fun read(): Int {
                    val byte = ByteArray(1)
                    return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 0xff
                }

                override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                    if (count == 0) return 0
                    while (true) {
                        val remaining = deadline - SystemClock.elapsedRealtime()
                        if (remaining <= 0) throw SocketTimeoutException("Command payload read timed out")
                        try {
                            if (Os.poll(pollFds, remaining.toInt()) == 0) {
                                throw SocketTimeoutException("Command payload read timed out")
                            }
                            val size = Os.read(fd, buffer, offset, count)
                            return if (size == 0) -1 else size
                        } catch (e: ErrnoException) {
                            if (e.errno != OsConstants.EINTR && e.errno != OsConstants.EAGAIN) throw e
                        }
                    }
                }
            })
        } catch (e: ErrnoException) {
            throw IOException("Unable to read command payload pipe", e)
        }
    }
}
