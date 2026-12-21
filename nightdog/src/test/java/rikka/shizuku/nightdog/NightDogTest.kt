package rikka.shizuku.nightdog

import android.os.IBinder
import android.os.Process
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class NightDogTest {

    private companion object {
        // Expected backoff sequence for rebind attempts 1..10:
        // initial 2s, then 5s -> 10s -> 20s -> 40s -> 60s (capped for remaining attempts).
        val REBIND_BACKOFF_DELAYS_MS = listOf(
            2_000L, 5_000L, 10_000L, 20_000L, 40_000L,
            60_000L, 60_000L, 60_000L, 60_000L, 60_000L
        )
    }

    private class FakeServiceBinder(aliveInitially: Boolean = true) {
        val alive = AtomicBoolean(aliveInitially)
        val linkCount = AtomicInteger(0)
        val unlinkCount = AtomicInteger(0)
        @Volatile
        var deathRecipient: IBinder.DeathRecipient? = null

        val binder: IBinder = mock(IBinder::class.java).also { mockBinder ->
            `when`(mockBinder.pingBinder()).thenAnswer { alive.get() }
            doAnswer { invocation ->
                deathRecipient = invocation.getArgument(0)
                linkCount.incrementAndGet()
                null
            }.`when`(mockBinder).linkToDeath(any(IBinder.DeathRecipient::class.java), anyInt())
            `when`(mockBinder.unlinkToDeath(any(IBinder.DeathRecipient::class.java), anyInt())).thenAnswer { invocation ->
                val target = invocation.getArgument<IBinder.DeathRecipient>(0)
                if (deathRecipient === target) {
                    deathRecipient = null
                }
                unlinkCount.incrementAndGet()
                true
            }
        }

        fun simulateDeath() {
            alive.set(false)
            deathRecipient?.binderDied()
        }
    }

    private val services = ConcurrentHashMap<String, FakeServiceBinder>()
    private val terminatedPids = CopyOnWriteArrayList<Int>()
    private val recoveredServices = CopyOnWriteArrayList<String>()
    private val fatalReasons = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        NightDog.resetForTest()
        services.clear()
        terminatedPids.clear()
        recoveredServices.clear()
        fatalReasons.clear()
        NightDog.serviceLookup = { name -> services[name]?.binder }
        NightDog.processTerminator = { pid -> terminatedPids.add(pid) }
    }

    @After
    fun tearDown() {
        NightDog.resetForTest()
    }

    private fun registerServices(includeOptional: Boolean = false) {
        for (name in listOf("package", "activity", "user", "appops")) {
            services[name] = FakeServiceBinder(aliveInitially = true)
        }
        if (includeOptional) {
            services["permissionmgr"] = FakeServiceBinder(aliveInitially = true)
        }
    }

    private fun startWatchdog(
        timeoutMs: Long = 30_000L,
        pollIntervalMs: Long = 30_000L,
        onRecovered: (String) -> Unit = { recoveredServices.add(it) },
        onFatal: (String) -> Unit = { fatalReasons.add(it) }
    ) {
        NightDog.start(
            timeoutMs = timeoutMs,
            pollIntervalMs = pollIntervalMs,
            listener = object : NightDog.Listener {
                override fun onServiceRecovered(name: String) = onRecovered(name)
                override fun onFatalFault(reason: String) = onFatal(reason)
            }
        )
        idleWatchdog()
    }

    private fun idleWatchdog(advanceMs: Long = 0L) {
        val looper = NightDog.getWatchdogLooperForTest() ?: return
        if (advanceMs > 0L) {
            shadowOf(looper).idleFor(Duration.ofMillis(advanceMs))
        } else {
            shadowOf(looper).idle()
        }
        NightDog.getHeartbeatLooperForTest()?.let { shadowOf(it).idle() }
    }

    @Test
    fun `start and stop are idempotent, unlink bound services, and reset lifecycle metrics`() {
        registerServices(includeOptional = true)

        NightDog.stop()
        assertFalse(NightDog.isStarted())

        startWatchdog(timeoutMs = 10_000L, pollIntervalMs = 10_000L)
        assertTrue(NightDog.isStarted())
        assertNotNull(NightDog.getWatchdogLooperForTest())
        assertEquals(
            listOf("activity", "appops", "package", "permissionmgr", "user"),
            NightDog.getBoundServiceNames()
        )

        NightDog.beat()
        NightDog.beat()
        assertEquals(2L, NightDog.getBeatCount())

        ShadowSystemClock.advanceBy(Duration.ofMillis(3_500))
        assertTrue(NightDog.getUptimeMs() >= 3_500L)

        // Second start() while active is a no-op.
        NightDog.start(timeoutMs = 20_000L, pollIntervalMs = 20_000L)
        assertEquals(2L, NightDog.getBeatCount())
        assertEquals(5, NightDog.getBoundServiceCount())

        NightDog.stop()
        assertFalse(NightDog.isStarted())
        assertEquals(0L, NightDog.getUptimeMs())
        assertEquals(0, NightDog.getBoundServiceCount())
        for (fake in services.values) {
            assertEquals("Each bound service must be unlinked on stop()", 1, fake.unlinkCount.get())
        }

        NightDog.stop()
        assertTrue(terminatedPids.isEmpty())
    }

    @Test
    fun `regular heartbeats prevent stall detection while overdue heartbeat triggers fatal fault`() {
        registerServices()
        startWatchdog(timeoutMs = 6_000L, pollIntervalMs = 5_000L)

        // Beat every 4s (below 6s timeout) across multiple poll intervals.
        repeat(3) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(4_000))
            NightDog.beat()
            idleWatchdog()
        }
        assertTrue("Healthy heartbeats must not trigger fatal fault", fatalReasons.isEmpty())
        assertTrue(terminatedPids.isEmpty())

        // Stop beating and advance past timeoutMs (6_000ms).
        idleWatchdog(advanceMs = 7_000L)

        assertEquals(1, fatalReasons.size)
        assertTrue(
            "Expected heartbeat_timeout reason, got: ${fatalReasons.first()}",
            fatalReasons.first().startsWith("heartbeat_timeout:")
        )
        assertFalse(NightDog.isStarted())
        assertEquals(listOf(Process.myPid()), terminatedPids)
    }

    @Test
    fun `service death enforces initial rebind delay, recovers binder, and isolates listener failures`() {
        registerServices()
        val listenerCalls = AtomicInteger(0)
        startWatchdog(onRecovered = { name ->
            recoveredServices.add(name)
            if (listenerCalls.incrementAndGet() == 2) {
                throw RuntimeException("listener failure")
            }
        })

        val oldActivity = services.getValue("activity")
        val newActivity = FakeServiceBinder(aliveInitially = true)
        services["activity"] = newActivity

        oldActivity.simulateDeath()
        idleWatchdog(advanceMs = 1_500L)
        assertEquals("Rebind must wait for initial 2s delay", 0, NightDog.getTotalRebinds())

        idleWatchdog(advanceMs = 500L)
        assertEquals(1, NightDog.getTotalRebinds())
        assertEquals(listOf("activity"), recoveredServices)
        assertEquals(1, newActivity.linkCount.get())

        // Second recovery throws inside listener: watchdog must stay alive.
        val oldPackage = services.getValue("package")
        services["package"] = FakeServiceBinder(aliveInitially = true)
        oldPackage.simulateDeath()
        idleWatchdog(advanceMs = 2_000L)

        assertEquals(2, NightDog.getTotalRebinds())
        assertEquals(listOf("activity", "package"), recoveredServices)
        assertTrue(NightDog.isStarted())
        assertTrue(terminatedPids.isEmpty())
    }

    @Test
    fun `unresponsive binder detected by fallback ping triggers recovery`() {
        registerServices()
        startWatchdog(timeoutMs = 30_000L, pollIntervalMs = 5_000L)

        // Mark binder dead without firing DeathRecipient (simulates missed death callback).
        services.getValue("user").alive.set(false)
        services["user"] = FakeServiceBinder(aliveInitially = true)

        NightDog.beat()
        idleWatchdog(advanceMs = 5_000L)
        assertEquals(0, NightDog.getTotalRebinds())

        idleWatchdog(advanceMs = 2_000L)
        assertEquals(1, NightDog.getTotalRebinds())
        assertEquals(listOf("user"), recoveredServices)
        assertTrue(terminatedPids.isEmpty())
    }

    @Test
    fun `critical service rebind uses exponential backoff throttling and terminates after max attempts`() {
        registerServices()
        val lookupCounts = AtomicInteger(0)
        NightDog.serviceLookup = { name ->
            if (name == "appops") {
                lookupCounts.incrementAndGet()
                null
            } else {
                services[name]?.binder
            }
        }

        startWatchdog(timeoutMs = 60_000L, pollIntervalMs = 60_000L)
        assertEquals(1, lookupCounts.get())

        var expectedLookups = 1
        for ((index, delayMs) in REBIND_BACKOFF_DELAYS_MS.withIndex()) {
            NightDog.beat()
            idleWatchdog(advanceMs = delayMs - 1L)
            assertEquals(
                "Attempt ${index + 1} fired prematurely before ${delayMs}ms backoff",
                expectedLookups,
                lookupCounts.get()
            )
            assertTrue(fatalReasons.isEmpty())

            NightDog.beat()
            idleWatchdog(advanceMs = 1L)
            expectedLookups++
            assertEquals(expectedLookups, lookupCounts.get())
        }

        assertEquals(listOf("service_unrecoverable:appops"), fatalReasons)
        assertFalse(NightDog.isStarted())
        assertEquals(listOf(Process.myPid()), terminatedPids)
    }

    @Test
    fun `optional service failing all rebind attempts does not trigger fatal fault`() {
        registerServices(includeOptional = true)
        startWatchdog(timeoutMs = 120_000L, pollIntervalMs = 120_000L)
        assertEquals(5, NightDog.getBoundServiceCount())

        services.remove("permissionmgr")!!.simulateDeath()
        idleWatchdog()

        for (delayMs in REBIND_BACKOFF_DELAYS_MS) {
            NightDog.beat()
            idleWatchdog(advanceMs = delayMs)
        }

        assertTrue("Optional service exhaustion must not trigger fatal fault", fatalReasons.isEmpty())
        assertTrue(terminatedPids.isEmpty())
        assertTrue(NightDog.isStarted())
        assertEquals(4, NightDog.getBoundServiceCount())
    }

    @Test
    fun `lookup exceptions use bounded retries and optional services can arrive late`() {
        registerServices()
        val attempts = AtomicInteger()
        NightDog.serviceLookup = { name ->
            if (name == "package" && attempts.getAndIncrement() == 0) throw SecurityException()
            services[name]?.binder
        }
        startWatchdog(pollIntervalMs = 5_000L)
        assertEquals(3, NightDog.getBoundServiceCount())
        idleWatchdog(2_000L)
        services["permissionmgr"] = FakeServiceBinder()
        idleWatchdog(3_000L)
        assertEquals(listOf("package", "permissionmgr"), recoveredServices)
        assertEquals(5, NightDog.getBoundServiceCount())
    }

    @Test
    fun `late death from an earlier registration cannot detach the same binder after restart`() {
        registerServices()
        startWatchdog()
        val old = services.getValue("activity").deathRecipient!!
        NightDog.stop()
        NightDog.beat()
        assertEquals(0L, NightDog.getBeatCount())
        startWatchdog()
        old.binderDied()
        idleWatchdog(3_000L)
        assertEquals(4, NightDog.getBoundServiceCount())
        assertEquals(0, NightDog.getTotalRebinds())
    }

    @Test
    fun `heartbeat deadline runs independently of service worker and stop cancels fatal action`() {
        registerServices()
        startWatchdog(timeoutMs = 5_000L, onFatal = {
            fatalReasons.add(it)
            NightDog.stop()
        })
        val timer = NightDog.getHeartbeatLooperForTest()!!
        assertFalse(timer === NightDog.getWatchdogLooperForTest())
        shadowOf(timer).idleFor(Duration.ofSeconds(5))
        assertEquals(1, fatalReasons.size)
        assertTrue(terminatedPids.isEmpty())
    }
}
