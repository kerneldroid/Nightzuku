package kerneldroid.shizutest

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.os.SystemClock
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kerneldroid.nightzuku.api.NightBinderWrapper
import kerneldroid.nightzuku.api.NightClient
import kerneldroid.nightzuku.api.NightDiagnostics
import kerneldroid.nightzuku.api.NightProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.ShizukuSystemProperties
import rikka.shizuku.SystemServiceHelper

/**
 * Comprehensive verification suite for Nightzuku client/server, nightzuku-api,
 * FD-backed large command transport, concurrency/re-entrancy safety, and Automation & Intents.
 */
object NightTestSuite {

    private const val CONTROL_URI = "content://kerneldroid.nightzuku.control"
    private const val CONTROL_ACTION = "kerneldroid.nightzuku.action.CONTROL"
    private const val MANAGER_PKG = "kerneldroid.nightzuku"
    private const val CONTROL_RECEIVER = "moe.shizuku.manager.control.NightControlReceiver"

    fun createInitialTests(): List<DiagnosticTest> = listOf(
        DiagnosticTest(
            "ping",
            "Dual-Wire Binder & Diagnostics",
            "Verify NightClient session, NightDiagnostics, ServerDiagnostics & Legacy wire"
        ),
        DiagnosticTest(
            "night_exec",
            "NightClient Sync & Async Exec",
            "Verify execFast, execAsync, env, working dir, stderr & non-zero exit codes"
        ),
        DiagnosticTest(
            "timeout_cancel",
            "Timeout & Async Cancel Safety",
            "Verify server timeout enforcement and oneway cancelExec process-group kill"
        ),
        DiagnosticTest(
            "large_fd",
            "Large >256 KB FD-Pipe Exec",
            "Verify LargeExecCodec pipe transport for execFast, execAsync & newProcess"
        ),
        DiagnosticTest(
            "concurrent_stress",
            "24x Concurrent Async Stress",
            "Run 24 parallel execAsync calls to verify demux, throughput & zero deadlocks"
        ),
        DiagnosticTest(
            "reentrancy",
            "Re-entrancy & Recursion Guard",
            "Verify sticky listeners & repeated connectFast have zero recursion or leaks"
        ),
        DiagnosticTest(
            "remote_process",
            "NightClient.newProcess & EOF",
            "Verify kernel-EOF remote process streaming, exit code & destroy()"
        ),
        DiagnosticTest(
            "transact_security",
            "TransactRemote & Self-Recursion Block",
            "Verify privileged IPackageManager wrap and server-binder recursion rejection"
        ),
        DiagnosticTest(
            "properties",
            "System Properties & SELinux",
            "Verify restricted system properties read and server SELinux confinement"
        ),
        DiagnosticTest(
            "control_intents",
            "Automation & Intents Security",
            "Verify NightControlProvider describe/challenge and forged Broadcast rejection"
        ),
        DiagnosticTest(
            "latency",
            "IPC Latency & Jitter (20x)",
            "Measure 20-trial Binder ping and execFast roundtrip latency for lag"
        )
    )

    suspend fun runAll(
        context: Context,
        onUpdate: (id: String, transform: (DiagnosticTest) -> DiagnosticTest) -> Unit
    ): List<DiagnosticTest> {
        val results = createInitialTests().toMutableList()
        fun emit(id: String, transform: (DiagnosticTest) -> DiagnosticTest) {
            val idx = results.indexOfFirst { it.id == id }
            if (idx != -1) {
                results[idx] = transform(results[idx])
            }
            onUpdate(id, transform)
        }

        suspend fun runOne(id: String, block: suspend () -> TestResult) {
            emit(id) { it.copy(status = TestStatus.RUNNING, details = "Running...") }
            val startMs = SystemClock.elapsedRealtime()
            try {
                val res = withContext(Dispatchers.IO) { block() }
                val elapsed = SystemClock.elapsedRealtime() - startMs
                emit(id) {
                    it.copy(
                        status = res.status,
                        summary = res.summary,
                        details = res.details,
                        executionTimeMs = elapsed
                    )
                }
            } catch (t: Throwable) {
                val elapsed = SystemClock.elapsedRealtime() - startMs
                val sw = StringWriter()
                t.printStackTrace(PrintWriter(sw))
                emit(id) {
                    it.copy(
                        status = TestStatus.FAILED,
                        summary = t.message?.take(48) ?: t.javaClass.simpleName,
                        details = sw.toString(),
                        executionTimeMs = elapsed
                    )
                }
            }
        }

        runOne("ping") { testPingAndDiagnostics(context) }
        runOne("night_exec") { testNightExec() }
        runOne("timeout_cancel") { testTimeoutAndCancel() }
        runOne("large_fd") { testLargeFdExec() }
        runOne("concurrent_stress") { testConcurrentStress() }
        runOne("reentrancy") { testReentrancyAndNoRecursion(context) }
        runOne("remote_process") { testRemoteProcess() }
        runOne("transact_security") { testTransactRemoteAndSecurity() }
        runOne("properties") { testPropertiesAndSeLinux() }
        runOne("control_intents") { testControlPlaneAndIntents(context) }
        runOne("latency") { testLatencyAndJitter() }

        exportReport(context, results)
        return results
    }

    private fun requireNightPermission() {
        check(NightClient.pingBinder()) { "NightClient binder is inactive." }
        check(NightClient.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            "NightClient permission not granted."
        }
    }

    private fun testPingAndDiagnostics(context: Context): TestResult {
        if (!NightClient.pingBinder()) {
            NightClient.connectFast(context)
        }
        val nightActive = NightClient.pingBinder()
        val legacyActive = Shizuku.pingBinder()
        check(nightActive) { "NightClient wire is not connected." }

        val session = requireNotNull(NightClient.getSession()) { "NightSession is null while pingBinder=true" }
        val diag = NightClient.getDiagnostics()
        check(diag is NightDiagnostics.Connected) { "Expected NightDiagnostics.Connected, got $diag" }

        val srvDiag = NightClient.getServerDiagnostics()
        val maxCmdline = NightClient.getMaxAppProcessCmdlineBytes()
        check(maxCmdline >= 1024 * 1024) { "Expected maxCmdlineBytes >= 1 MiB, got $maxCmdline" }

        val transport = srvDiag?.getString(NightProtocol.DIAG_KEY_EXTENDED_CMDLINE_TRANSPORT) ?: "unknown"
        val activeClients = srvDiag?.getInt("activeClientsCount", -1) ?: -1

        return TestResult(
            status = TestStatus.GOOD,
            summary = if (legacyActive) "Dual-Wire v${session.serverVersion}" else "Night v${session.serverVersion}",
            details = buildString {
                appendLine("NightWire: active (sessionId=${session.sessionId}, uid=${session.serverUid}, v${session.serverVersion})")
                appendLine("LegacyWire: $legacyActive (v${if (legacyActive) Shizuku.getVersion() else -1})")
                appendLine("Capabilities: 0x${Integer.toHexString(session.capabilities)}")
                appendLine("Extended Cmdline: $maxCmdline bytes via $transport")
                appendLine("Active Server Clients: $activeClients")
            }.trim()
        )
    }

    private suspend fun testNightExec(): TestResult {
        requireNightPermission()

        // 1. Basic sync execFast
        val idRes = NightClient.execFast(arrayOf("id"))
        check(idRes.exitCode == 0 && !idRes.timedOut) { "execFast('id') failed: code=${idRes.exitCode}" }

        // 2. Custom env + dir + stderr + non-zero exit code
        val envRes = NightClient.execFast(
            cmd = arrayOf("/system/bin/sh", "-c", "printf '%s|%s' \"\$NIGHT_ENV_KEY\" \"\$PWD\"; echo 'err_line' >&2; exit 7"),
            env = arrayOf("NIGHT_ENV_KEY=ok_42", "PATH=/system/bin:/vendor/bin"),
            dir = "/data/local/tmp"
        )
        check(envRes.exitCode == 7) { "Expected exitCode=7, got ${envRes.exitCode}" }
        check(envRes.outputText.contains("ok_42") && envRes.outputText.contains("/data/local/tmp")) {
            "Unexpected env/dir stdout: ${envRes.outputText}"
        }
        check(envRes.errorText.contains("err_line")) {
            "Unexpected stderr: ${envRes.errorText}"
        }

        // 3. Coroutine execAsync
        val asyncRes = NightClient.execAsync(arrayOf("uname", "-r"))
        check(asyncRes.exitCode == 0 && asyncRes.outputText.isNotBlank()) {
            "execAsync('uname -r') failed: code=${asyncRes.exitCode}"
        }

        // 4. CompletableFuture execAsyncFuture
        val futureRes = NightClient.execAsyncFuture(arrayOf("echo", "future_ok")).get(5, TimeUnit.SECONDS)
        check(futureRes.exitCode == 0 && futureRes.outputText.trim() == "future_ok") {
            "execAsyncFuture failed: ${futureRes.outputText}"
        }

        return TestResult(
            status = TestStatus.GOOD,
            summary = "sync+async+env+stderr",
            details = buildString {
                appendLine("execFast('id'): ${idRes.outputText.trim()}")
                appendLine("env+dir+exit7: stdout='${envRes.outputText}' stderr='${envRes.errorText.trim()}' exit=${envRes.exitCode}")
                appendLine("execAsync('uname -r'): ${asyncRes.outputText.trim()}")
                appendLine("execAsyncFuture: ${futureRes.outputText.trim()}")
            }.trim()
        )
    }

    private suspend fun testTimeoutAndCancel(): TestResult {
        requireNightPermission()

        // 1. Timeout enforcement on execFast
        val t0 = SystemClock.elapsedRealtime()
        val timeoutRes = NightClient.execFast(
            cmd = arrayOf("/system/bin/sh", "-c", "sleep 15"),
            timeoutMs = 450L
        )
        val timeoutElapsed = SystemClock.elapsedRealtime() - t0
        check(timeoutRes.timedOut && timeoutRes.exitCode == 124) {
            "Expected timedOut=true exitCode=124, got timedOut=${timeoutRes.timedOut} exit=${timeoutRes.exitCode}"
        }
        check(timeoutElapsed < 4000L) {
            "Timeout took too long (${timeoutElapsed}ms); process group kill may have stalled"
        }

        // 2. Oneway cancelExec on execAsyncFuture with unique marker to verify child process death
        val marker = "night_cancel_${SystemClock.elapsedRealtime()}"
        val c0 = SystemClock.elapsedRealtime()
        val future = NightClient.execAsyncFuture(
            cmd = arrayOf("/system/bin/sh", "-c", "sleep 20 # $marker"),
            timeoutMs = 15_000L
        )
        delay(200)
        val cancelled = future.cancel(true)
        val cancelElapsed = SystemClock.elapsedRealtime() - c0
        check(cancelled && future.isCancelled) { "Future cancel failed" }

        // Give server a brief moment to reap the process group, then verify no lingering sleep with our marker
        delay(250)
        val checkAlive = NightClient.execFast(arrayOf("/system/bin/sh", "-c", "ps -ef | grep '$marker' | grep -v grep || true"))
        check(checkAlive.outputText.trim().isEmpty()) {
            "Cancelled child process still alive: ${checkAlive.outputText}"
        }

        return TestResult(
            status = TestStatus.GOOD,
            summary = "timeout=${timeoutElapsed}ms, cancel=${cancelElapsed}ms",
            details = buildString {
                appendLine("execFast timeout(450ms): timedOut=${timeoutRes.timedOut}, exit=${timeoutRes.exitCode}, elapsed=${timeoutElapsed}ms")
                appendLine("execAsyncFuture cancel: cancelled=$cancelled, elapsed=${cancelElapsed}ms, lingering=0")
            }.trim()
        )
    }

    private suspend fun testLargeFdExec(): TestResult {
        requireNightPermission()

        // Build a >300 KiB argument to force LargeExecCodec FD-pipe transport (> 256 KiB threshold)
        val payloadSize = 320 * 1024
        val payload = "A".repeat(payloadSize)
        val script = "DATA='$payload'; printf '%d' \"\${#DATA}\""

        val fastRes = NightClient.execFast(
            cmd = arrayOf("/system/bin/sh", "-c", script),
            timeoutMs = 10_000L
        )
        check(fastRes.exitCode == 0 && fastRes.outputText.trim() == payloadSize.toString()) {
            "execFast FD failed: exit=${fastRes.exitCode} out='${fastRes.outputText}' err='${fastRes.errorText}'"
        }

        val asyncRes = NightClient.execAsync(
            cmd = arrayOf("/system/bin/sh", "-c", script),
            timeoutMs = 10_000L
        )
        check(asyncRes.exitCode == 0 && asyncRes.outputText.trim() == payloadSize.toString()) {
            "execAsync FD failed: exit=${asyncRes.exitCode} out='${asyncRes.outputText}' err='${asyncRes.errorText}'"
        }

        // Also test newProcess FD transport (>256 KiB)
        val proc = NightClient.newProcess(
            cmd = arrayOf("/system/bin/sh", "-c", script)
        )
        val procOut = proc.inputStream.bufferedReader().use { it.readText() }.trim()
        val procExit = proc.waitFor()
        check(procExit == 0 && procOut == payloadSize.toString()) {
            "newProcess FD failed: exit=$procExit out='$procOut'"
        }

        return TestResult(
            status = TestStatus.GOOD,
            summary = "320 KiB x3 OK",
            details = buildString {
                appendLine("Payload size: $payloadSize bytes (threshold: ${NightProtocol.EXEC_INLINE_PARCEL_THRESHOLD_BYTES})")
                appendLine("execFast FD: $procOut bytes (exit=0)")
                appendLine("execAsync FD: ${asyncRes.outputText.trim()} bytes (exit=0)")
                appendLine("newProcess FD: $procOut bytes (exit=0)")
            }.trim()
        )
    }

    private suspend fun testConcurrentStress(): TestResult = coroutineScope {
        requireNightPermission()
        val count = 24
        val start = SystemClock.elapsedRealtime()
        val deferreds = (0 until count).map { idx ->
            async(Dispatchers.IO) {
                val res = NightClient.execAsync(
                    cmd = arrayOf("/system/bin/sh", "-c", "printf 'TAG_%d' $idx"),
                    timeoutMs = 10_000L
                )
                idx to res
            }
        }
        val pairs = deferreds.awaitAll()
        val elapsed = SystemClock.elapsedRealtime() - start

        for ((idx, res) in pairs) {
            val expected = "TAG_$idx"
            check(res.exitCode == 0 && res.outputText == expected) {
                "Mismatch for call #$idx: expected='$expected' got='${res.outputText}' exit=${res.exitCode} err='${res.errorText}'"
            }
        }

        TestResult(
            status = TestStatus.GOOD,
            summary = "${count}/${count} in ${elapsed}ms",
            details = "Executed $count concurrent execAsync calls in ${elapsed}ms (~${elapsed / count}ms/call amortized) with 0 mismatches, 0 dropped callbacks, and 0 deadlocks."
        )
    }

    private fun testReentrancyAndNoRecursion(context: Context): TestResult {
        requireNightPermission()
        val initialSessionId = requireNotNull(NightClient.getSession()).sessionId

        // 1. Sticky listener re-entrancy test: invoke NightClient getters inside callback and self-remove
        val callbackCount = AtomicInteger(0)
        val latch = CountDownLatch(1)
        lateinit var listener: NightClient.OnBinderReceivedListener
        listener = NightClient.OnBinderReceivedListener {
            val hits = callbackCount.incrementAndGet()
            if (hits == 1) {
                // Re-entrant API calls inside listener must not recurse or deadlock on stateLock
                NightClient.pingBinder()
                NightClient.getSession()
                NightClient.getCapabilities()
                NightClient.checkSelfPermission()
                NightClient.removeBinderReceivedListener(listener)
                latch.countDown()
            }
        }
        NightClient.addBinderReceivedListenerSticky(listener)
        check(latch.await(3, TimeUnit.SECONDS)) { "Sticky binder listener did not fire within 3s" }
        check(callbackCount.get() == 1) { "Expected exactly 1 sticky callback, got ${callbackCount.get()}" }

        // 2. Repeated connectFast idempotency (must not re-attach or bump sessionId)
        repeat(10) {
            check(NightClient.connectFast(context)) { "connectFast returned false on iteration $it" }
        }
        val afterSessionId = requireNotNull(NightClient.getSession()).sessionId
        check(afterSessionId == initialSessionId) {
            "connectFast churned sessionId: before=$initialSessionId after=$afterSessionId"
        }

        return TestResult(
            status = TestStatus.GOOD,
            summary = "depth=1, idempotent",
            details = "Sticky listener fired once with re-entrant API calls (no deadlock/recursion); 10x connectFast preserved sessionId=$initialSessionId."
        )
    }

    private fun testRemoteProcess(): TestResult {
        requireNightPermission()
        val proc = NightClient.newProcess(arrayOf("/system/bin/sh", "-c", "echo line1; echo line2; echo err1 >&2; exit 3"))
        val stdout = proc.inputStream.bufferedReader().use { it.readText() }.trim()
        val stderr = proc.errorStream.bufferedReader().use { it.readText() }.trim()
        val exit = proc.waitFor()
        check(exit == 3 && proc.exitValue() == 3) { "Expected exit=3, got $exit" }
        check(stdout == "line1\nline2" && stderr == "err1") {
            "Unexpected streams: stdout='$stdout' stderr='$stderr'"
        }

        // Long-running process destroy() test
        val sleeper = NightClient.newProcess(arrayOf("/system/bin/sh", "-c", "sleep 30"))
        sleeper.destroy()
        val destroyedExit = sleeper.waitFor()

        return TestResult(
            status = TestStatus.GOOD,
            summary = "exit=3, destroy=$destroyedExit",
            details = "Streamed stdout/stderr + exitValue=3 verified; destroy() terminated child with code $destroyedExit."
        )
    }

    private fun testTransactRemoteAndSecurity(): TestResult {
        requireNightPermission()

        // 1. Positive privileged IPackageManager wrap (Android 17-safe parameter types)
        val rawPm = SystemServiceHelper.getSystemService("package")
            ?: error("System service 'package' not found")
        val wrappedPm = NightBinderWrapper(rawPm)
        val stubClass = Class.forName("android.content.pm.IPackageManager\$Stub")
        val pmInstance = stubClass.getMethod("asInterface", android.os.IBinder::class.java)
            .invoke(null, wrappedPm)

        val getInstalled = pmInstance.javaClass.methods
            .filter { it.name == "getInstalledPackages" && it.parameterTypes.isNotEmpty() && it.parameterTypes[0] == Long::class.javaPrimitiveType }
            .maxByOrNull { it.parameterTypes.size }
            ?: error("IPackageManager.getInstalledPackages(long, ...) not found")

        val args = getInstalled.parameterTypes.map { type ->
            when (type) {
                Long::class.javaPrimitiveType, Long::class.java -> 0L
                Int::class.javaPrimitiveType, Int::class.java -> 0
                Boolean::class.javaPrimitiveType, Boolean::class.java -> false
                else -> null
            }
        }.toTypedArray<Any?>()
        val parceledSlice = getInstalled.invoke(pmInstance, *args)
        @Suppress("UNCHECKED_CAST")
        val pkgList = (parceledSlice.javaClass.getMethod("getList").invoke(parceledSlice) as? List<Any>).orEmpty()
        check(pkgList.isNotEmpty()) { "IPackageManager returned 0 packages" }

        // 2. Security negative test: self-recursion transactRemote targeting NightService binder MUST be rejected
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        var selfTransactBlocked = false
        try {
            data.writeInterfaceToken(NightProtocol.DESCRIPTOR)
            NightClient.transactRemote(NightClient.requireBinder(), NightProtocol.TRANSACTION_CHECK_PERMISSION, data, reply, 0)
            reply.readException()
        } catch (e: SecurityException) {
            selfTransactBlocked = true
        } catch (e: Throwable) {
            if (e.cause is SecurityException || e.message?.contains("self", ignoreCase = true) == true ||
                e.message?.contains("target", ignoreCase = true) == true ||
                e.message?.contains("recursion", ignoreCase = true) == true
            ) {
                selfTransactBlocked = true
            } else {
                throw e
            }
        } finally {
            reply.recycle()
            data.recycle()
        }
        check(selfTransactBlocked) { "SECURITY FAILURE: transactRemote allowed targeting NightService binder itself!" }

        return TestResult(
            status = TestStatus.GOOD,
            summary = "${pkgList.size} pkgs, guard OK",
            details = buildString {
                appendLine("IPackageManager.getInstalledPackages(${getInstalled.parameterTypes.joinToString { it.simpleName }}): ${pkgList.size} packages")
                appendLine("Self-recursion transactRemote guard: BLOCKED (SecurityException)")
            }.trim()
        )
    }

    private fun testPropertiesAndSeLinux(): TestResult {
        requireNightPermission()
        val model = NightClient.getSystemProperty("ro.product.model")
        val brand = NightClient.getSystemProperty("ro.product.brand")
        val fp = NightClient.getSystemProperty("ro.build.fingerprint")
        val fallback = NightClient.getSystemProperty("persist.nightzuku.nonexistent.test", "fallback_ok")
        val seContext = NightClient.getSELinuxContext()
        check(!model.isNullOrBlank() && !fp.isNullOrBlank()) { "Failed to read system properties" }
        check(fallback == "fallback_ok") { "Expected default fallback 'fallback_ok', got '$fallback'" }
        check(!seContext.isNullOrBlank()) { "SELinux context is empty" }

        return TestResult(
            status = TestStatus.GOOD,
            summary = "${model} / ${seContext.substringAfterLast(':')}",
            details = buildString {
                appendLine("ro.product.brand = $brand")
                appendLine("ro.product.model = $model")
                appendLine("ro.build.fingerprint = $fp")
                appendLine("default fallback = $fallback")
                appendLine("SELinux context = $seContext")
            }.trim()
        )
    }

    private fun testControlPlaneAndIntents(context: Context): TestResult {
        val uri = Uri.parse(CONTROL_URI)
        val resolver = context.contentResolver

        // 1. Describe endpoint must always respond cleanly
        val desc = resolver.call(uri, "describe", null, null)
            ?: error("NightControlProvider describe returned null")
        val descOk = desc.getBoolean("ok", false)
        val controlEnabled = desc.getBoolean("control_enabled", false)
        val requireHmac = desc.getBoolean("require_hmac", true)
        val authorized = desc.getBoolean("authorized", false)
        check(descOk) { "NightControlProvider describe failed: ${desc.getString("code")}" }

        // 2. Unauthorized / disabled execute must be cleanly rejected
        val badArgs = Bundle().apply { putString("command", "status") }
        val execReply = resolver.call(uri, "execute", null, badArgs)
            ?: error("NightControlProvider execute returned null")
        val execOk = execReply.getBoolean("ok", false)
        val execCode = execReply.getString("code", "")
        if (!controlEnabled) {
            check(!execOk && execCode == "DISABLED") {
                "Expected DISABLED when control plane is off, got ok=$execOk code=$execCode"
            }
        } else if (!authorized) {
            check(!execOk && execCode in setOf("UNAUTHORIZED", "KEY_DISABLED", "HMAC_REQUIRED", "RATE_LIMITED")) {
                "Unauthorized caller was not blocked: ok=$execOk code=$execCode"
            }
        }

        // 3. Challenge endpoint check
        val chalReply = resolver.call(uri, "challenge", null, null)
            ?: error("NightControlProvider challenge returned null")
        val chalCode = chalReply.getString("code", "")
        if (!controlEnabled) {
            check(!chalReply.getBoolean("ok", false) && chalCode == "DISABLED") {
                "Expected challenge DISABLED when control plane is off, got $chalCode"
            }
        }

        // 4. Forged ordered broadcast to NightControlReceiver MUST NOT succeed
        val latch = CountDownLatch(1)
        var bcCode = -999
        var bcData: String? = null
        var bcOk = false
        val intent = Intent(CONTROL_ACTION).apply {
            setClassName(MANAGER_PKG, CONTROL_RECEIVER)
            putExtra("command", "status")
            putExtra("key_id", "forged_key_id")
            putExtra("timestamp", System.currentTimeMillis() / 1000L)
            putExtra("nonce", "forged_nonce_123456")
            putExtra("signature", "0000000000000000000000000000000000000000000000000000000000000000")
        }
        context.sendOrderedBroadcast(
            intent,
            null,
            object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, resIntent: Intent?) {
                    bcCode = resultCode
                    bcData = resultData
                    bcOk = getResultExtras(false)?.getBoolean("ok", false) ?: false
                    latch.countDown()
                }
            },
            null,
            Activity.RESULT_CANCELED,
            null,
            null
        )
        check(latch.await(5, TimeUnit.SECONDS)) { "Ordered broadcast to NightControlReceiver timed out" }
        check(!bcOk) { "SECURITY FAILURE: forged control broadcast succeeded (code=$bcCode, data=$bcData)!" }

        return TestResult(
            status = TestStatus.GOOD,
            summary = if (controlEnabled) "enabled, forged blocked" else "disabled-by-default OK",
            details = buildString {
                appendLine("Provider describe: ok=$descOk enabled=$controlEnabled requireHmac=$requireHmac authorized=$authorized")
                appendLine("Provider execute(status): ok=$execOk code=$execCode")
                appendLine("Provider challenge: code=$chalCode")
                appendLine("Forged ordered broadcast: resultCode=$bcCode data=$bcData ok=$bcOk (blocked)")
            }.trim()
        )
    }

    private fun testLatencyAndJitter(): TestResult {
        requireNightPermission()
        val trials = 20
        val pingNs = LongArray(trials)
        val execNs = LongArray(trials)
        for (i in 0 until trials) {
            val t0 = System.nanoTime()
            check(NightClient.pingBinder())
            pingNs[i] = System.nanoTime() - t0

            val t1 = System.nanoTime()
            val r = NightClient.execFast(arrayOf("/system/bin/true"))
            execNs[i] = System.nanoTime() - t1
            check(r.exitCode == 0) { "execFast('/system/bin/true') failed on trial $i" }
        }
        pingNs.sort()
        execNs.sort()
        val pingAvg = pingNs.average() / 1_000_000.0
        val pingP95 = pingNs[(trials * 95) / 100 - 1] / 1_000_000.0
        val execAvg = execNs.average() / 1_000_000.0
        val execP95 = execNs[(trials * 95) / 100 - 1] / 1_000_000.0

        return TestResult(
            status = TestStatus.GOOD,
            summary = String.format(Locale.US, "ping %.2fms / exec %.1fms", pingAvg, execAvg),
            details = String.format(
                Locale.US,
                "20-trial IPC benchmark:\n- pingBinder: avg=%.3f ms, p95=%.3f ms, max=%.3f ms\n- execFast(true): avg=%.2f ms, p95=%.2f ms, max=%.2f ms",
                pingAvg, pingP95, pingNs.last() / 1_000_000.0,
                execAvg, execP95, execNs.last() / 1_000_000.0
            )
        )
    }

    fun exportReport(context: Context, tests: List<DiagnosticTest>): File {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        val logFile = File(dir, "shizutest_diagnostics.log")
        logFile.printWriter().use { out ->
            out.println("==================================================")
            out.println("SHIZUTEST AUTOMATED DIAGNOSTICS REPORT")
            out.println("Date: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date()))
            out.println("OS: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            out.println("Device Model: ${Build.MODEL}")
            out.println("==================================================")
            tests.forEach { test ->
                out.println("Test: ${test.title} (${test.id})")
                out.println("Status: ${test.status} (${test.summary})")
                out.println("Time: ${test.executionTimeMs} ms")
                out.println("Details:\n${test.details}")
                out.println("--------------------------------------------------")
            }
        }
        return logFile
    }
}
