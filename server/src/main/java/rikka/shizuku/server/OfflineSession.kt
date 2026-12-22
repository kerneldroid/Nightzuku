package rikka.shizuku.server

import android.os.SystemClock
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd

/** Owns only the client ends of the native supervisor's anonymous pipes. */
internal object OfflineSession {
    private const val ENV = "NIGHTZUKU_SESSION_FDS"
    private var pipes: Pair<ParcelFileDescriptor, ParcelFileDescriptor>? = null
    private val tickets = OfflineTickets()

    fun initialize() {
        val raw = System.getenv(ENV) ?: return
        Os.unsetenv(ENV)
        if (Process.myUid() != 2000) return
        val ids = raw.split(',').map { it.toIntOrNull() ?: return }
        if (ids.size != 2 || ids[0] == ids[1] || ids.any { it < 3 }) return
        val tx = ParcelFileDescriptor.adoptFd(ids[0])
        val rx = ParcelFileDescriptor.adoptFd(ids[1])
        try {
            for (pipe in listOf(tx, rx)) {
                val fd = pipe.fileDescriptor
                PipeFlags.apply(fd, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC)
                check(OsConstants.S_ISFIFO(Os.fstat(fd).st_mode))
            }
            pipes = tx to rx
        } catch (e: Exception) {
            runCatching { tx.close() }
            runCatching { rx.close() }
            android.util.Log.w("OfflineSession", "Supervisor channel unavailable", e)
        }
    }

    private fun available(): Boolean {
        val channel = pipes ?: return false
        val event = StructPollfd().apply {
            fd = channel.second.fileDescriptor
            events = OsConstants.POLLIN.toShort()
        }
        return Os.poll(arrayOf(event), 0) == 0
    }

    /** Prepare is side-effect free for the running service, including failed FD delivery. */
    @Synchronized
    fun prepare(reply: Parcel) {
        reply.writeNoException()
        if (!available()) {
            reply.writeLong(0)
            return
        }
        val (commands, events) = checkNotNull(pipes)
        val ticket = tickets.issue(SystemClock.elapsedRealtime())
        reply.writeLong(ticket)
        if (ticket == 0L) return
        reply.writeFileDescriptor(commands.fileDescriptor)
        reply.writeFileDescriptor(events.fileDescriptor)
    }

    @Synchronized
    fun claim(id: Long, code: Int): Boolean {
        return available() && tickets.claim(id, code, SystemClock.elapsedRealtime())
    }
}

/** Access serialized by OfflineSession. Authentication is checked on both Binder calls. */
internal class OfflineTickets {
    private var sequence = 0L
    private var issuedAt = 0L
    private var committed = false

    fun issue(now: Long): Long {
        if (committed) return 0L
        issuedAt = now
        return ++sequence
    }

    fun claim(id: Long, code: Int, now: Long): Boolean {
        if (committed || id <= 0L || id != sequence || (now - issuedAt) !in 0L..10_000L) return false
        if (code !in ServerConstants.OFFLINE_RESTART..ServerConstants.OFFLINE_SESSION) return false
        committed = true
        return true
    }
}
