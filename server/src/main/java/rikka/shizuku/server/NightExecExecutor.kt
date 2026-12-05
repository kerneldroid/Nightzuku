package rikka.shizuku.server

import android.os.Binder
import android.os.Build
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kerneldroid.nightzuku.api.LargeExecCodec
import kerneldroid.nightzuku.api.NightProtocol
import rikka.rish.RishHost
import rikka.shizuku.server.api.RemoteProcessHolder
import rikka.shizuku.server.util.Logger

private fun Process.destroyCompat() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        destroyForcibly()
    } else {
        destroy()
    }
}

private fun Process.waitForCompat(timeoutMs: Long): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        return waitFor(timeoutMs, TimeUnit.MILLISECONDS)
    }
    val deadline = SystemClock.elapsedRealtime() + timeoutMs
    while (SystemClock.elapsedRealtime() < deadline) {
        try {
            exitValue()
            return true
        } catch (_: IllegalThreadStateException) {
            Thread.sleep(50)
        }
    }
    return try {
        exitValue()
        true
    } catch (_: IllegalThreadStateException) {
        false
    }
}

/**
 * Manages bounded synchronous (`execFast`/`execFastFd`) and asynchronous (`execAsync`/`execAsyncFd`)
 * shell command execution, process-group cancellation, and worker thread pools for [NightServiceEndpoint].
 */
internal class NightExecExecutor(
    private val service: ShizukuService,
    private val logger: Logger,
    private val notifyExecResult: (
        pid: Int,
        callId: Long,
        exitCode: Int,
        timedOut: Boolean,
        stdout: ByteArray,
        stderr: ByteArray
    ) -> Boolean,
    maxConcurrentExecFast: Int = EXEC_FAST_MAX_CONCURRENT,
    private val execFastAcquireTimeoutMs: Long = EXEC_FAST_ACQUIRE_TIMEOUT_MS
) {

    private data class ExecCallKey(val uid: Int, val pid: Int, val callId: Long)

    private interface ShutdownCloseableTask : Runnable {
        fun closeOnShutdown()
    }

    private class ActiveExecHandle(
        val callId: Long,
        val callingUid: Int,
        val callingPid: Int
    ) {
        @Volatile
        var pid: Int = -1

        @Volatile
        var process: Process? = null

        val cancelled = AtomicBoolean(false)
        val clientDied = AtomicBoolean(false)
        val notified = AtomicBoolean(false)

        fun terminate(fromClientDeath: Boolean = false) {
            if (fromClientDeath) {
                clientDied.set(true)
            }
            if (!cancelled.compareAndSet(false, true)) return
            val targetPid = pid
            if (targetPid > 0) {
                RemoteProcessHolder.killProcessGroup(targetPid)
            }
            process?.destroyCompat()
        }
    }

    private data class CommandOutput(
        val exitCode: Int,
        val timedOut: Boolean,
        val stdout: ByteArray,
        val stderr: ByteArray
    )

    private class BoundedBuffer(private val maxBytes: Int) {
        private val out = ByteArrayOutputStream()

        @Synchronized
        fun append(buf: ByteArray, length: Int) {
            val remaining = maxBytes - out.size()
            if (remaining > 0) {
                out.write(buf, 0, minOf(length, remaining))
            }
        }

        @Synchronized
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private val EXEC_DISPATCH_POOL_SIZE = 4
    private val EXEC_QUEUE_CAPACITY = 64
    private val EXEC_IO_MAX_POOL_SIZE = 64
    private val execDispatchThreadSeq = AtomicInteger(0)
    private val execIoThreadSeq = AtomicInteger(0)
    private val activeExecCalls = ConcurrentHashMap<ExecCallKey, ActiveExecHandle>()

    /**
     * Bounds concurrent synchronous `execFast` / `execFastFd` calls so a single rogue or buggy
     * authorized app cannot saturate the Binder thread pool (16 threads).
     */
    private val execFastSemaphore = Semaphore(maxConcurrentExecFast.coerceAtLeast(1), true)

    internal fun availableExecFastPermits(): Int = execFastSemaphore.availablePermits()

    internal fun <T> withExecFastPermit(block: () -> T): T {
        val acquired = try {
            execFastSemaphore.tryAcquire(execFastAcquireTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while waiting for execFast permit", e)
        }
        if (!acquired) {
            throw IllegalStateException("Too many concurrent execFast requests")
        }
        return try {
            block()
        } finally {
            execFastSemaphore.release()
        }
    }

    /** Dedicated pool for dispatching outer async command tasks (`execAsync` / `execAsyncFd`). */
    private val execDispatchPool = ThreadPoolExecutor(
        EXEC_DISPATCH_POOL_SIZE,
        EXEC_DISPATCH_POOL_SIZE,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(EXEC_QUEUE_CAPACITY),
        { r -> Thread(r, "night-exec-dispatch-${execDispatchThreadSeq.incrementAndGet()}").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    /**
     * Separate I/O and wait worker pool used inside [executeCommandBoundedPrepared] for draining
     * stdout/stderr pipes and awaiting child PIDs. Keeping this isolated from [execDispatchPool]
     * prevents thread-pool starvation deadlocks when all dispatch threads are occupied.
     */
    private val execIoPool = ThreadPoolExecutor(
        0,
        EXEC_IO_MAX_POOL_SIZE,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        { r -> Thread(r, "night-exec-io-${execIoThreadSeq.incrementAndGet()}").apply { isDaemon = true } }
    )

    fun shutdown() {
        val queuedTasks = execDispatchPool.shutdownNow()
        for (task in queuedTasks) {
            if (task is ShutdownCloseableTask) {
                task.closeOnShutdown()
            }
        }
        for ((key, handle) in ArrayList(activeExecCalls.entries)) {
            activeExecCalls.remove(key, handle)
            handle.terminate(fromClientDeath = false)
        }
        execIoPool.shutdownNow()
    }

    fun cancelActiveExecCallsForPid(pid: Int) {
        for ((key, handle) in ArrayList(activeExecCalls.entries)) {
            if (handle.callingPid == pid) {
                activeExecCalls.remove(key, handle)
                handle.terminate(fromClientDeath = true)
            }
        }
    }

    fun decodeCommandPipe(pfd: ParcelFileDescriptor): LargeExecCodec.DecodedExecRequest = try {
        CommandPipe.decode(pfd)
    } catch (e: IOException) {
        throw IllegalArgumentException(e.message ?: "Invalid command payload", e)
    }

    fun handleExecFastFd(data: Parcel, reply: Parcel) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        service.enforceShellExecution("execFast", callingUid, callingPid)

        val pfd = ParcelFileDescriptor.CREATOR.createFromParcel(data)
        val timeoutMs: Long
        val decoded = try {
            timeoutMs = data.readLong().coerceIn(100L, 300_000L)
            decodeCommandPipe(pfd)
        } catch (t: Throwable) {
            runCatching { pfd.close() }
            throw t
        }
        service.enforceShellExecution("execFast", callingUid, callingPid)
        val out = withExecFastPermit {
            executeCommandBounded(decoded.cmd, decoded.env, decoded.dir, timeoutMs)
        }

        reply.writeNoException()
        reply.writeInt(out.exitCode)
        reply.writeInt(if (out.timedOut) 1 else 0)
        reply.writeByteArray(out.stdout)
        reply.writeByteArray(out.stderr)
    }

    fun handleExecAsyncFd(
        data: Parcel,
        resolveOnewayCallingPid: (reportedPid: Int, callingUid: Int) -> Int
    ) {
        val callingUid = Binder.getCallingUid()
        val callId = data.readLong()
        val pfd = ParcelFileDescriptor.CREATOR.createFromParcel(data)
        val timeoutMs: Long
        val callingPid: Int
        try {
            timeoutMs = data.readLong().coerceIn(100L, 300_000L)
            val reportedPid = if (data.dataAvail() >= 4) data.readInt() else 0
            callingPid = resolveOnewayCallingPid(reportedPid, callingUid)
        } catch (t: Throwable) {
            runCatching { pfd.close() }
            logger.w(t, "Failed to parse execAsyncFd parcel for uid=%d callId=%d", callingUid, callId)
            return
        }

        try {
            service.enforceShellExecution("execAsync", callingUid, callingPid)
        } catch (t: Throwable) {
            runCatching { pfd.close() }
            val errBytes = (t.message ?: "execAsync rejected").toByteArray(StandardCharsets.UTF_8)
            notifyExecResult(callingPid, callId, -1, false, ByteArray(0), errBytes)
            return
        }

        val callKey = ExecCallKey(callingUid, callingPid, callId)
        val handle = ActiveExecHandle(callId, callingUid, callingPid)
        if (activeExecCalls.putIfAbsent(callKey, handle) != null) {
            runCatching { pfd.close() }
            val errBytes = "Duplicate in-flight callId=$callId".toByteArray(StandardCharsets.UTF_8)
            notifyExecResult(callingPid, callId, -1, false, ByteArray(0), errBytes)
            return
        }

        val task = object : ShutdownCloseableTask {
            override fun closeOnShutdown() {
                runCatching { pfd.close() }
                activeExecCalls.remove(callKey, handle)
                handle.terminate(fromClientDeath = false)
            }

            override fun run() {
                try {
                    if (handle.cancelled.get()) {
                        runCatching { pfd.close() }
                        return
                    }
                    service.enforceShellExecution("execAsync", callingUid, callingPid)
                    val decoded = decodeCommandPipe(pfd)
                    if (handle.cancelled.get()) return
                    service.enforceShellExecution("execAsync", callingUid, callingPid)
                    val out = executeCommandBounded(decoded.cmd, decoded.env, decoded.dir, timeoutMs, handle)
                    if (!handle.clientDied.get() && handle.notified.compareAndSet(false, true)) {
                        val exitCode = if (handle.cancelled.get() && out.exitCode == 0) 137 else out.exitCode
                        notifyExecResult(callingPid, callId, exitCode, out.timedOut, out.stdout, out.stderr)
                    }
                } catch (t: Throwable) {
                    runCatching { pfd.close() }
                    if (!handle.clientDied.get() && handle.notified.compareAndSet(false, true)) {
                        val exitCode = if (handle.cancelled.get()) 137 else -1
                        val errBytes = (t.message ?: "execAsync failed").toByteArray(StandardCharsets.UTF_8)
                        notifyExecResult(callingPid, callId, exitCode, false, ByteArray(0), errBytes)
                    }
                } finally {
                    activeExecCalls.remove(callKey, handle)
                }
            }
        }

        try {
            execDispatchPool.execute(task)
        } catch (e: RejectedExecutionException) {
            runCatching { pfd.close() }
            activeExecCalls.remove(callKey, handle)
            if (!handle.clientDied.get() && handle.notified.compareAndSet(false, true)) {
                val errBytes = (e.message ?: "execAsync queue is full").toByteArray(StandardCharsets.UTF_8)
                notifyExecResult(callingPid, callId, -1, false, ByteArray(0), errBytes)
            }
        }
    }

    fun handleExecFast(data: Parcel, reply: Parcel) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        service.enforceShellExecution("execFast", callingUid, callingPid)

        val cmd = data.createStringArray()
        if (cmd.isNullOrEmpty()) {
            throw IllegalArgumentException("Command array must not be empty")
        }
        val env = data.createStringArray()
        val dir = data.readString()
        val timeoutMs = data.readLong().coerceIn(100L, 300_000L)

        val out = withExecFastPermit {
            executeCommandBounded(cmd, env, dir, timeoutMs)
        }

        reply.writeNoException()
        reply.writeInt(out.exitCode)
        reply.writeInt(if (out.timedOut) 1 else 0)
        reply.writeByteArray(out.stdout)
        reply.writeByteArray(out.stderr)
    }

    fun handleExecAsync(
        data: Parcel,
        resolveOnewayCallingPid: (reportedPid: Int, callingUid: Int) -> Int
    ) {
        val callingUid = Binder.getCallingUid()
        val callId = data.readLong()
        val cmd = data.createStringArray()
        val env = data.createStringArray()
        val dir = data.readString()
        val timeoutMs = data.readLong().coerceIn(100L, 300_000L)
        val reportedPid = if (data.dataAvail() >= 4) data.readInt() else 0
        val callingPid = resolveOnewayCallingPid(reportedPid, callingUid)

        try {
            service.enforceShellExecution("execAsync", callingUid, callingPid)
            if (cmd.isNullOrEmpty()) {
                throw IllegalArgumentException("Command array must not be empty")
            }
        } catch (t: Throwable) {
            val errBytes = (t.message ?: "execAsync rejected").toByteArray(StandardCharsets.UTF_8)
            notifyExecResult(callingPid, callId, -1, false, ByteArray(0), errBytes)
            return
        }

        val callKey = ExecCallKey(callingUid, callingPid, callId)
        val handle = ActiveExecHandle(callId, callingUid, callingPid)
        if (activeExecCalls.putIfAbsent(callKey, handle) != null) {
            val errBytes = "Duplicate in-flight callId=$callId".toByteArray(StandardCharsets.UTF_8)
            notifyExecResult(callingPid, callId, -1, false, ByteArray(0), errBytes)
            return
        }

        try {
            execDispatchPool.execute {
                try {
                    if (handle.cancelled.get()) return@execute
                    service.enforceShellExecution("execAsync", callingUid, callingPid)
                    val out = executeCommandBounded(cmd, env, dir, timeoutMs, handle)
                    if (!handle.clientDied.get() && handle.notified.compareAndSet(false, true)) {
                        val exitCode = if (handle.cancelled.get() && out.exitCode == 0) 137 else out.exitCode
                        notifyExecResult(callingPid, callId, exitCode, out.timedOut, out.stdout, out.stderr)
                    }
                } catch (t: Throwable) {
                    if (!handle.clientDied.get() && handle.notified.compareAndSet(false, true)) {
                        val exitCode = if (handle.cancelled.get()) 137 else -1
                        val errBytes = (t.message ?: "execAsync failed").toByteArray(StandardCharsets.UTF_8)
                        notifyExecResult(callingPid, callId, exitCode, false, ByteArray(0), errBytes)
                    }
                } finally {
                    activeExecCalls.remove(callKey, handle)
                }
            }
        } catch (e: RejectedExecutionException) {
            activeExecCalls.remove(callKey, handle)
            if (!handle.clientDied.get() && handle.notified.compareAndSet(false, true)) {
                val errBytes = (e.message ?: "execAsync queue is full").toByteArray(StandardCharsets.UTF_8)
                notifyExecResult(callingPid, callId, -1, false, ByteArray(0), errBytes)
            }
        }
    }

    fun handleCancelExec(
        data: Parcel,
        resolveOnewayCallingPid: (reportedPid: Int, callingUid: Int) -> Int
    ) {
        val callingUid = Binder.getCallingUid()
        val callId = data.readLong()
        val reportedPid = if (data.dataAvail() >= 4) data.readInt() else 0
        val callingPid = resolveOnewayCallingPid(reportedPid, callingUid)
        val isManager = service.checkCallerManagerPermission("cancelExec", callingUid, callingPid)
        val entry = findExecCall(callingUid, callingPid, callId, isManager) ?: return
        val (key, handle) = entry
        if (handle.callingUid != callingUid && !isManager) {
            throw SecurityException("Cannot cancel execAsync callId=$callId owned by uid=${handle.callingUid}")
        }
        activeExecCalls.remove(key, handle)
        handle.terminate(fromClientDeath = false)
        if (handle.notified.compareAndSet(false, true)) {
            val errBytes = "Command execution cancelled".toByteArray(StandardCharsets.UTF_8)
            notifyExecResult(handle.callingPid, callId, 137, false, ByteArray(0), errBytes)
        }
    }

    /**
     * Finds an in-flight exec call scoped to the calling client. Call IDs are generated per
     * client process, so the same callId may exist concurrently for different clients.
     */
    private fun findExecCall(
        callingUid: Int,
        callingPid: Int,
        callId: Long,
        isManager: Boolean
    ): Pair<ExecCallKey, ActiveExecHandle>? {
        if (callingPid > 0) {
            val key = ExecCallKey(callingUid, callingPid, callId)
            activeExecCalls[key]?.let { return key to it }
        }
        val matches = activeExecCalls.entries.filter { entry ->
            entry.key.callId == callId && (isManager || entry.key.uid == callingUid)
        }
        return matches.singleOrNull()?.let { it.key to it.value }
    }

    private fun executeCommandBounded(
        cmd: Array<String>,
        env: Array<String>?,
        dir: String?,
        timeoutMs: Long,
        handle: ActiveExecHandle? = null
    ): CommandOutput {
        val prepared = LargeCommandTransport.prepare(cmd, env, service.resolveManagerApkPathNoThrow())
        return try {
            executeCommandBoundedPrepared(prepared.cmd, prepared.env, dir, timeoutMs, handle)
        } finally {
            prepared.cleanup()
        }
    }

    private fun executeCommandBoundedPrepared(
        cmd: Array<String>,
        env: Array<String>?,
        dir: String?,
        timeoutMs: Long,
        handle: ActiveExecHandle? = null
    ): CommandOutput {
        val stdoutBuffer = BoundedBuffer(NightProtocol.EXEC_FAST_MAX_OUTPUT_BYTES)
        val stderrBuffer = BoundedBuffer(NightProtocol.EXEC_FAST_MAX_OUTPUT_BYTES)

        val spawned = RishHost.spawnProcessGroupOrNull(cmd, env, dir)
        if (spawned != null) {
            val pid = spawned.pid
            handle?.pid = pid
            if (handle?.cancelled?.get() == true) {
                RemoteProcessHolder.killProcessGroup(pid)
                runCatching { spawned.stdinPfd.close() }
                runCatching { spawned.stdoutPfd.close() }
                runCatching { spawned.stderrPfd.close() }
                runCatching { RishHost.waitForPid(pid) }
                return CommandOutput(137, false, ByteArray(0), ByteArray(0))
            }

            runCatching { spawned.stdinPfd.close() }

            val stdoutStream = ParcelFileDescriptor.AutoCloseInputStream(spawned.stdoutPfd)
            val stderrStream = ParcelFileDescriptor.AutoCloseInputStream(spawned.stderrPfd)

            var submittedStdout: Future<*>? = null
            var submittedStderr: Future<*>? = null
            val stdoutFuture: Future<*>
            val stderrFuture: Future<*>
            val waitFuture: Future<Int>
            try {
                submittedStdout = execIoPool.submit {
                    drainStreamIntoBuffer(stdoutStream, stdoutBuffer)
                }
                submittedStderr = execIoPool.submit {
                    drainStreamIntoBuffer(stderrStream, stderrBuffer)
                }
                waitFuture = execIoPool.submit<Int> {
                    RishHost.waitForPid(pid)
                }
                stdoutFuture = submittedStdout
                stderrFuture = submittedStderr
            } catch (t: Throwable) {
                RemoteProcessHolder.killProcessGroup(pid)
                runCatching { stdoutStream.close() }
                runCatching { stderrStream.close() }
                submittedStdout?.cancel(true)
                submittedStderr?.cancel(true)
                runCatching { RishHost.waitForPid(pid) }
                throw t
            }

            var timedOut = false
            val exitCode = try {
                waitFuture.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                timedOut = true
                RemoteProcessHolder.killProcessGroup(pid)
                runCatching { stdoutStream.close() }
                runCatching { stderrStream.close() }
                runCatching { waitFuture.get(250, TimeUnit.MILLISECONDS) }
                waitFuture.cancel(true)
                124
            } catch (e: InterruptedException) {
                RemoteProcessHolder.killProcessGroup(pid)
                runCatching { stdoutStream.close() }
                runCatching { stderrStream.close() }
                waitFuture.cancel(true)
                stdoutFuture.cancel(true)
                stderrFuture.cancel(true)
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while waiting for process", e)
            } catch (e: Throwable) {
                RemoteProcessHolder.killProcessGroup(pid)
                runCatching { stdoutStream.close() }
                runCatching { stderrStream.close() }
                waitFuture.cancel(true)
                stdoutFuture.cancel(true)
                stderrFuture.cancel(true)
                throw IllegalStateException("Process execution failed", e)
            }

            try {
                stdoutFuture.get(250, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                runCatching { stdoutStream.close() }
                stdoutFuture.cancel(true)
            }
            try {
                stderrFuture.get(250, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                runCatching { stderrStream.close() }
                stderrFuture.cancel(true)
            }

            return CommandOutput(
                exitCode = exitCode,
                timedOut = timedOut,
                stdout = stdoutBuffer.toByteArray(),
                stderr = stderrBuffer.toByteArray()
            )
        }

        val process = try {
            Runtime.getRuntime().exec(cmd, env, if (!dir.isNullOrEmpty()) File(dir) else null)
        } catch (e: Exception) {
            throw IllegalStateException("Failed to start process: ${e.message}", e)
        }

        handle?.process = process
        if (handle?.cancelled?.get() == true) {
            process.destroyCompat()
            return CommandOutput(137, false, ByteArray(0), ByteArray(0))
        }

        try {
            process.outputStream.close()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.d("Failed to close child process stdin", t)
        }

        var submittedStdout: Future<*>? = null
        var submittedStderr: Future<*>? = null
        val stdoutFuture: Future<*>
        val stderrFuture: Future<*>
        try {
            submittedStdout = execIoPool.submit {
                drainStreamIntoBuffer(process.inputStream, stdoutBuffer)
            }
            submittedStderr = execIoPool.submit {
                drainStreamIntoBuffer(process.errorStream, stderrBuffer)
            }
            stdoutFuture = submittedStdout
            stderrFuture = submittedStderr
        } catch (t: Throwable) {
            process.destroyCompat()
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            submittedStdout?.cancel(true)
            submittedStderr?.cancel(true)
            throw t
        }

        var timedOut = false
        val exitCode = try {
            if (process.waitForCompat(timeoutMs)) {
                process.exitValue()
            } else {
                timedOut = true
                process.destroyCompat()
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                124
            }
        } catch (e: InterruptedException) {
            process.destroyCompat()
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            stdoutFuture.cancel(true)
            stderrFuture.cancel(true)
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while waiting for process", e)
        }

        try {
            stdoutFuture.get(250, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            runCatching { process.inputStream.close() }
            stdoutFuture.cancel(true)
        }
        try {
            stderrFuture.get(250, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            runCatching { process.errorStream.close() }
            stderrFuture.cancel(true)
        }

        return CommandOutput(
            exitCode = exitCode,
            timedOut = timedOut,
            stdout = stdoutBuffer.toByteArray(),
            stderr = stderrBuffer.toByteArray()
        )
    }

    private fun drainStreamIntoBuffer(input: InputStream, target: BoundedBuffer) {
        try {
            input.use { stream ->
                val buf = ByteArray(4096)
                while (true) {
                    val read = stream.read(buf)
                    if (read < 0) break
                    if (read > 0) {
                        target.append(buf, read)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.d("Stopped draining process output stream", t)
        }
    }

    companion object {
        internal const val EXEC_FAST_MAX_CONCURRENT = 4
        internal const val EXEC_FAST_ACQUIRE_TIMEOUT_MS = 250L
    }
}
