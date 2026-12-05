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

    private fun registerDefaultCriticalServices(includeOptional: Boolean = true) {
        for (name in listOf("package", "activity", "user", "appops")) {
            services[name] = FakeServiceBinder(aliveInitially = true)
        }
        if (includeOptional) {
            services["permissionmgr"] = FakeServiceBinder(aliveInitially = true)
        }
    }

    @Before
    fun setUp() {
        NightDog.resetForTest()
        services.clear()
        terminatedPids.clear()
        NightDog.serviceLookup = { name -> services[name]?.binder }
        NightDog.processTerminator = { pid -> terminatedPids.add(pid) }
    }

    @After
    fun tearDown() {
        NightDog.resetForTest()
    }

    private fun idleWatchdog(advanceMs: Long = 0L) {
        val looper = NightDog.getWatchdogLooperForTest() ?: return
        if (advanceMs > 0L) {
            shadowOf(looper).idleFor(Duration.ofMillis(advanceMs))
        } else {
            shadowOf(looper).idle()
        }
    }

    @Test
    fun `start and stop are idempotent, unlink bound services, and reset lifecycle metrics`() {
        registerDefaultCriticalServices(includeOptional = true)

        assertFalse(NightDog.isStarted())
        assertEquals(0L, NightDog.getUptimeMs())

        // Calling stop() before start() is a safe no-op
        NightDog.stop()
        assertFalse(NightDog.isStarted())

        NightDog.start(timeoutMs = 10_000L, pollIntervalMs = 10_000L)
        assertTrue(NightDog.isStarted())
        assertNotNull(NightDog.getWatchdogLooperForTest())
        idleWatchdog()

        assertEquals(5, NightDog.getBoundServiceCount())
        assertEquals(
            listOf("activity", "appops", "package", "permissionmgr", "user"),
            NightDog.getBoundServiceNames()
        )
        assertEquals(0L, NightDog.getBeatCount())

        NightDog.beat()
        NightDog.beat()
        assertEquals(2L, NightDog.getBeatCount())

        ShadowSystemClock.advanceBy(Duration.ofMillis(3_500))
        assertTrue(NightDog.getUptimeMs() >= 3_500L)

        // Second start() while already started must be a no-op
        NightDog.start(timeoutMs = 20_000L, pollIntervalMs = 20_000L)
        assertEquals(2L, NightDog.getBeatCount())
        assertEquals(5, NightDog.getBoundServiceCount())

        NightDog.stop()
        assertFalse(NightDog.isStarted())
        assertEquals(0L, NightDog.getUptimeMs())
        assertEquals(0, NightDog.getBoundServiceCount())
        assertTrue(NightDog.getBoundServiceNames().isEmpty())
        for (fake in services.values) {
            assertEquals("Each bound service must be unlinked on stop()", 1, fake.unlinkCount.get())
        }

        // Second stop() is a safe no-op
        NightDog.stop()
        assertFalse(NightDog.isStarted())
        assertTrue(terminatedPids.isEmpty())
    }

    @Test
    fun `regular heartbeats prevent stall detection while overdue heartbeat triggers fatal fault and recovery`() {
        registerDefaultCriticalServices(includeOptional = false)
        val fatalReasons = CopyOnWriteArrayList<String>()

        NightDog.start(
            timeoutMs = 6_000L,
            pollIntervalMs = 5_000L,
            listener = object : NightDog.Listener {
                override fun onFatalFault(reason: String) {
                    fatalReasons.add(reason)
                }
            }
        )
        idleWatchdog()
        assertEquals(4, NightDog.getBoundServiceCount())

        // Keep beating every 4s (below 6s timeout) across multiple health checks
        repeat(3) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(4_000))
            NightDog.beat()
            idleWatchdog()
        }
        assertTrue("Healthy heartbeats must not trigger fatal fault", fatalReasons.isEmpty())
        assertTrue(terminatedPids.isEmpty())
        assertTrue(NightDog.isStarted())

        // Stop beating and advance past timeoutMs (6_000ms)
        idleWatchdog(advanceMs = 7_000L)

        assertEquals(1, fatalReasons.size)
        assertTrue(
            "Expected heartbeat_timeout reason, got: ${fatalReasons.first()}",
            fatalReasons.first().startsWith("heartbeat_timeout:")
        )
        assertFalse("Watchdog must stop itself upon fatal fault", NightDog.isStarted())
        assertEquals(listOf(Process.myPid()), terminatedPids)
    }

    @Test
    fun `service death triggers rebind, increments totalRebinds, and notifies listener`() {
        registerDefaultCriticalServices(includeOptional = false)
        val recovered = CopyOnWriteArrayList<String>()

        NightDog.start(
            timeoutMs = 30_000L,
            pollIntervalMs = 30_000L,
            listener = object : NightDog.Listener {
                override fun onServiceRecovered(name: String) {
                    recovered.add(name)
                }
            }
        )
        idleWatchdog()
        assertEquals(4, NightDog.getBoundServiceCount())
        assertEquals(0, NightDog.getTotalRebinds())

        // Simulate "activity" system_server binder death and replacement with a fresh binder
        val oldActivity = services.getValue("activity")
        val newActivity = FakeServiceBinder(aliveInitially = true)
        services["activity"] = newActivity

        oldActivity.simulateDeath()
        idleWatchdog()

        // Rebind is delayed by INITIAL_REBIND_DELAY_MS (2_000ms)
        assertEquals(0, NightDog.getTotalRebinds())
        assertTrue(recovered.isEmpty())

        // Advance 1_500ms: still throttled before initial rebind delay elapses
        idleWatchdog(advanceMs = 1_500L)
        assertEquals(0, NightDog.getTotalRebinds())
        assertTrue(recovered.isEmpty())

        // Advance remaining 500ms to reach 2_000ms: rebind executes and notifies listener
        idleWatchdog(advanceMs = 500L)
        assertEquals(1, NightDog.getTotalRebinds())
        assertEquals(listOf("activity"), recovered)
        assertEquals(1, newActivity.linkCount.get())
        assertEquals(4, NightDog.getBoundServiceCount())
        assertTrue(terminatedPids.isEmpty())
    }

    @Test
    fun `listener exception during onServiceRecovered does not crash watchdog`() {
        registerDefaultCriticalServices(includeOptional = false)
        val calls = AtomicInteger(0)

        NightDog.start(
            timeoutMs = 30_000L,
            pollIntervalMs = 30_000L,
            listener = object : NightDog.Listener {
                override fun onServiceRecovered(name: String) {
                    calls.incrementAndGet()
                    throw RuntimeException("listener failure")
                }
            }
        )
        idleWatchdog()

        val oldPackage = services.getValue("package")
        services["package"] = FakeServiceBinder(aliveInitially = true)
        oldPackage.simulateDeath()
        idleWatchdog(advanceMs = 2_000L)

        assertEquals(1, calls.get())
        assertEquals(1, NightDog.getTotalRebinds())
        assertTrue("Watchdog must remain started after listener exception", NightDog.isStarted())
        assertTrue(terminatedPids.isEmpty())
    }

    @Test
    fun `unresponsive binder detected by fallback ping triggers recovery`() {
        registerDefaultCriticalServices(includeOptional = false)
        val recovered = CopyOnWriteArrayList<String>()

        NightDog.start(
            timeoutMs = 30_000L,
            pollIntervalMs = 5_000L,
            listener = object : NightDog.Listener {
                override fun onServiceRecovered(name: String) {
                    recovered.add(name)
                }
            }
        )
        idleWatchdog()

        // Mark "user" binder dead WITHOUT firing DeathRecipient (simulates missed death callback)
        val staleUser = services.getValue("user")
        staleUser.alive.set(false)
        services["user"] = FakeServiceBinder(aliveInitially = true)

        // Keep heartbeat fresh and trigger fallback poll at 5_000ms
        NightDog.beat()
        idleWatchdog(advanceMs = 5_000L)
        assertEquals(0, NightDog.getTotalRebinds())

        // Advance 2_000ms for INITIAL_REBIND_DELAY_MS rebind
        idleWatchdog(advanceMs = 2_000L)
        assertEquals(1, NightDog.getTotalRebinds())
        assertEquals(listOf("user"), recovered)
        assertTrue(terminatedPids.isEmpty())
    }

    @Test
    fun `critical service rebind uses exponential backoff throttling and terminates after max attempts`() {
        registerDefaultCriticalServices(includeOptional = false)
        val lookupCounts = AtomicInteger(0)
        val fatalReasons = CopyOnWriteArrayList<String>()

        NightDog.serviceLookup = { name ->
            if (name == "appops") {
                lookupCounts.incrementAndGet()
                null
            } else {
                services[name]?.binder
            }
        }

        NightDog.start(
            timeoutMs = 60_000L,
            pollIntervalMs = 60_000L,
            listener = object : NightDog.Listener {
                override fun onFatalFault(reason: String) {
                    fatalReasons.add(reason)
                }
            }
        )
        // Initial linkToServices probes "appops" once and schedules rebind in 2_000ms
        idleWatchdog()
        assertEquals(1, lookupCounts.get())

        // Expected backoff sequence for attempts 1..10:
        // Initial delay = 2s (attempt 1 -> schedules 5s)
        // Attempt 2 after 5s -> schedules 10s
        // Attempt 3 after 10s -> schedules 20s
        // Attempt 4 after 20s -> schedules 40s
        // Attempt 5 after 40s -> schedules 60s (capped)
        // Attempts 6..10 each after 60s; attempt 10 triggers terminateForRecovery
        val expectedDelaysMs = listOf(
            2_000L,
            5_000L,
            10_000L,
            20_000L,
            40_000L,
            60_000L,
            60_000L,
            60_000L,
            60_000L,
            60_000L
        )

        var expectedLookups = 1
        for ((index, delayMs) in expectedDelaysMs.withIndex()) {
            // Keep heartbeat fresh so heartbeat timeout doesn't interfere
            NightDog.beat()

            // Verify throttling: advancing to delayMs - 1 must NOT trigger the next rebind
            idleWatchdog(advanceMs = delayMs - 1L)
            assertEquals(
                "Attempt ${index + 1} fired prematurely before ${delayMs}ms backoff",
                expectedLookups,
                lookupCounts.get()
            )
            assertTrue(fatalReasons.isEmpty())

            // Advancing the final 1ms triggers the rebind attempt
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
        registerDefaultCriticalServices(includeOptional = true)
        val fatalReasons = CopyOnWriteArrayList<String>()

        NightDog.start(
            timeoutMs = 120_000L,
            pollIntervalMs = 120_000L,
            listener = object : NightDog.Listener {
                override fun onFatalFault(reason: String) {
                    fatalReasons.add(reason)
                }
            }
        )
        idleWatchdog()
        assertEquals(5, NightDog.getBoundServiceCount())

        // Kill optional "permissionmgr" and remove it permanently from ServiceManager
        val optional = services.remove("permissionmgr")!!
        optional.simulateDeath()
        idleWatchdog()

        val backoffDelaysMs = listOf(
            2_000L, 5_000L, 10_000L, 20_000L, 40_000L,
            60_000L, 60_000L, 60_000L, 60_000L, 60_000L
        )
        for (delayMs in backoffDelaysMs) {
            NightDog.beat()
            idleWatchdog(advanceMs = delayMs)
        }

        assertTrue("Optional service exhaustion must not trigger fatal fault", fatalReasons.isEmpty())
        assertTrue(terminatedPids.isEmpty())
        assertTrue(NightDog.isStarted())
        assertEquals(4, NightDog.getBoundServiceCount())
    }
}
