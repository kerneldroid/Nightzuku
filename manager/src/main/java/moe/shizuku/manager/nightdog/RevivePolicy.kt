package moe.shizuku.manager.nightdog

/** One recovery ticket per lost connection, valid only in the manager that saw it die. */
internal class RevivePolicy {
    data class Ticket(val id: Long, val delayMs: Long)

    private var connectedAt: Long? = null
    private var lastAttempt: Long? = null
    private var attempts = 0
    private var pending: Ticket? = null
    private var dispatched = false
    private var sequence = System.nanoTime()

    @Synchronized
    fun connected(now: Long) {
        pending = null
        if (connectedAt == null) connectedAt = now
    }

    @Synchronized
    fun cancel() {
        pending = null
        connectedAt = null
    }

    @Synchronized
    fun died(now: Long): Ticket? {
        val since = connectedAt ?: return null
        connectedAt = null
        if (now - since >= STABLE_MS) attempts = 0
        if (attempts >= MAX_ATTEMPTS) return null

        // Give the native supervisor its 5s restart delay plus time to publish Binder.
        val cooldown = lastAttempt?.let { COOLDOWN_MS - (now - it) } ?: 0L
        dispatched = false
        return Ticket(++sequence, maxOf(NATIVE_GRACE_MS, cooldown)).also { pending = it }
    }

    @Synchronized
    fun claim(ticket: Ticket, now: Long): Boolean {
        if (pending != ticket || dispatched) return false
        dispatched = true
        attempts++
        lastAttempt = now
        return true
    }

    @Synchronized
    fun isCurrent(id: Long): Boolean = dispatched && pending?.id == id

    private companion object {
        const val NATIVE_GRACE_MS = 8_000L
        const val COOLDOWN_MS = 15_000L
        const val STABLE_MS = 60_000L
        const val MAX_ATTEMPTS = 3
    }
}
