package rikka.shizuku.nightdog

import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.ServiceManager
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object NightDog {

    private const val TAG = "NightDog"

    const val DEFAULT_TIMEOUT_MS = 60_000L
    const val DEFAULT_POLL_INTERVAL_MS = 60_000L
    private const val MIN_CHECK_DELAY_MS = 1_000L
    private const val INITIAL_REBIND_DELAY_MS = 2_000L
    private const val BACKOFF_BASE_MS = 5_000L
    private const val MAX_BACKOFF_MS = 60_000L
    private const val MAX_REBIND_ATTEMPTS = 10

    private val CRITICAL_SERVICES = arrayOf("package", "activity", "user", "appops")
    private val OPTIONAL_SERVICES = arrayOf("permissionmgr")

    interface Listener {
        fun onServiceRecovered(name: String) {}
        fun onFatalFault(reason: String) {}
    }

    private val lock = Any()
    @Volatile
    private var active: Session? = null

    @Volatile
    internal var serviceLookup: (String) -> IBinder? = { name -> ServiceManager.getService(name) }

    @Volatile
    internal var processTerminator: (Int) -> Unit = { pid -> Process.killProcess(pid) }

    internal fun getWatchdogLooperForTest(): Looper? = active?.worker?.looper
    internal fun getHeartbeatLooperForTest(): Looper? = active?.timer?.looper

    internal fun resetForTest() {
        stop()
        serviceLookup = { name -> ServiceManager.getService(name) }
        processTerminator = { pid -> Process.killProcess(pid) }
    }

    @JvmOverloads
    fun start(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        listener: Listener? = null
    ) {
        synchronized(lock) {
            if (active != null) return
            val session = Session(timeoutMs.coerceAtLeast(5_000L), pollIntervalMs.coerceAtLeast(5_000L), listener)
            active = session
            session.begin()
        }
    }

    fun stop() {
        val session = synchronized(lock) {
            val current = active ?: return
            active = null
            current
        }
        session.close()
    }

    fun beat() {
        val session = active ?: return
        session.lastBeat.set(SystemClock.uptimeMillis())
        session.beats.incrementAndGet()
    }

    fun isStarted(): Boolean = active != null
    fun getBoundServiceCount(): Int = active?.bindings?.size ?: 0
    fun getBoundServiceNames(): List<String> = active?.bindings?.keys?.sorted().orEmpty()
    fun getTotalRebinds(): Int = active?.rebinds?.get() ?: 0
    fun getBeatCount(): Long = active?.beats?.get() ?: 0L
    fun getUptimeMs(): Long {
        val start = active?.startedAt ?: return 0L
        return (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L)
    }

    private fun newHandler(name: String): Handler {
        val thread = HandlerThread(name).apply {
            isDaemon = true
            start()
        }
        return Handler(thread.looper)
    }

    // Each run owns its callbacks and counters. A slow Binder transaction can outlive stop().
    private class Session(
        val timeoutMs: Long,
        val pollMs: Long,
        val listener: Listener?
    ) {
        val worker = newHandler("nightdog")
        // Never queue heartbeat deadlines behind synchronous Binder calls.
        val timer = newHandler("nightdog-heartbeat")
        val startedAt = SystemClock.elapsedRealtime()
        val lastBeat = AtomicLong(SystemClock.uptimeMillis())
        val beats = AtomicLong()
        val rebinds = AtomicInteger()
        val bindings = ConcurrentHashMap<String, Binding>()
        private val terminating = AtomicBoolean()
        private val pending = mutableSetOf<String>() // worker thread only

        private fun running() = active === this && !terminating.get()

        fun begin() {
            timer.postDelayed(::checkHeartbeat, timeoutMs)
            worker.post {
                for (name in CRITICAL_SERVICES) {
                    if (!running()) return@post
                    if (!bind(name)) retry(name)
                }
                for (name in OPTIONAL_SERVICES) {
                    if (!running()) return@post
                    bind(name)
                }
                worker.postDelayed(::pollServices, pollMs)
            }
        }

        fun close() {
            timer.looper.quit()
            worker.looper.quit()
            for (binding in bindings.values) binding.detach()
        }

        private fun checkHeartbeat() {
            if (!running()) return
            val beat = lastBeat.get()
            val elapsed = SystemClock.uptimeMillis() - beat
            if (elapsed >= timeoutMs) {
                dumpMainThreadStackTrace()
                // Stack collection can race a delayed heartbeat or a manual stop.
                if (beat == lastBeat.get()) {
                    fail("heartbeat_timeout:${elapsed}ms")
                    return
                }
            }
            val remaining = timeoutMs - (SystemClock.uptimeMillis() - lastBeat.get())
            timer.postDelayed(::checkHeartbeat, remaining.coerceAtLeast(MIN_CHECK_DELAY_MS))
        }

        inner class Binding(val name: String, val binder: IBinder) : IBinder.DeathRecipient {
            override fun binderDied() {
                if (running()) worker.post { lost() }
            }

            fun lost() {
                if (running() && detach()) retry(name)
            }

            fun detach(): Boolean {
                if (!bindings.remove(name, this)) return false
                unlink()
                return true
            }

            fun unlink() {
                try {
                    binder.unlinkToDeath(this, 0)
                } catch (_: Exception) {
                    // Binder death may already have removed the recipient.
                }
            }
        }

        private fun bind(name: String): Boolean {
            val binding = try {
                val binder = serviceLookup(name) ?: return false
                if (!running() || !binder.pingBinder()) return false
                Binding(name, binder).also { binder.linkToDeath(it, 0) }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to bind '$name'", e)
                return false
            }

            // Never hold the lifecycle lock across IPC. Publish or undo the link as a unit.
            synchronized(lock) {
                if (running()) {
                    bindings[name] = binding
                    return true
                }
            }
            binding.unlink()
            return false
        }

        private fun retry(name: String, failures: Int = 0) {
            if (!running() || !pending.add(name)) return
            val delay = if (failures == 0) INITIAL_REBIND_DELAY_MS
                else minOf(BACKOFF_BASE_MS shl (failures - 1), MAX_BACKOFF_MS)
            worker.postDelayed({
                pending.remove(name)
                if (!running()) return@postDelayed
                if (bind(name)) {
                    recovered(name)
                } else if (failures + 1 < MAX_REBIND_ATTEMPTS) {
                    retry(name, failures + 1)
                } else if (name in CRITICAL_SERVICES) {
                    fail("service_unrecoverable:$name")
                } else {
                    Log.w(TAG, "Optional service '$name' unavailable after $MAX_REBIND_ATTEMPTS attempts")
                }
            }, delay)
        }

        private fun recovered(name: String) {
            if (!running()) return
            rebinds.incrementAndGet()
            Log.i(TAG, "System service recovered: $name")
            try {
                listener?.onServiceRecovered(name)
            } catch (t: Throwable) {
                Log.w(TAG, "Listener onServiceRecovered($name) threw", t)
            }
        }

        private fun pollServices() {
            for (name in CRITICAL_SERVICES + OPTIONAL_SERVICES) {
                if (!running()) return
                if (name in pending) continue
                val binding = bindings[name]
                if (binding == null) {
                    if (name in CRITICAL_SERVICES) retry(name)
                    else if (bind(name)) recovered(name)
                    continue
                }
                try {
                    if (!binding.binder.pingBinder()) binding.lost()
                } catch (e: Exception) {
                    Log.w(TAG, "Fallback check failed for '$name'", e)
                    binding.lost()
                }
            }
            if (running()) worker.postDelayed(::pollServices, pollMs)
        }

        private fun fail(reason: String) {
            if (active !== this || !terminating.compareAndSet(false, true)) return
            Log.e(TAG, "NightDog fatal fault: $reason")
            try {
                listener?.onFatalFault(reason)
            } catch (t: Throwable) {
                Log.w(TAG, "Listener onFatalFault threw", t)
            }
            synchronized(lock) {
                if (active !== this) return
                active = null
                // Do not wait for worker IPC or unlinkToDeath before terminating.
                processTerminator(Process.myPid())
            }
            close()
        }
    }

    private fun dumpMainThreadStackTrace() {
        try {
            val mainThread = Looper.getMainLooper()?.thread ?: return
            val stack = mainThread.stackTrace
            val sb = StringBuilder(512)
            sb.append("Main thread '").append(mainThread.name)
                .append("' (state=").append(mainThread.state).append(") stack trace:\n")
            for (element in stack) {
                sb.append("    at ").append(element).append('\n')
            }
            Log.e(TAG, sb.toString())
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to capture main thread stack trace", t)
        }
    }
}
