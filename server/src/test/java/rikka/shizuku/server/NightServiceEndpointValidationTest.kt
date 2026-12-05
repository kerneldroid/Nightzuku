package rikka.shizuku.server

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import kerneldroid.nightzuku.api.NightProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doNothing
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.server.util.Logger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class NightServiceEndpointValidationTest {

    @Test
    fun `NightServiceEndpoint responds to INTERFACE_TRANSACTION and rejects wrong descriptor`() {
        val service = mock(ShizukuService::class.java)
        val endpoint = NightServiceEndpoint(service)
        try {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                assertTrue(endpoint.transact(IBinder.INTERFACE_TRANSACTION, data, reply, 0))
                reply.setDataPosition(0)
                assertEquals(NightProtocol.DESCRIPTOR, reply.readString())
            } finally {
                data.recycle()
                reply.recycle()
            }

            val badData = Parcel.obtain()
            val badReply = Parcel.obtain()
            try {
                badData.writeInterfaceToken("com.example.wrong.Interface")
                badData.setDataPosition(0)
                endpoint.transact(NightProtocol.TRANSACTION_CHECK_PERMISSION, badData, badReply, 0)
                badReply.setDataPosition(0)
                assertThrows(SecurityException::class.java) {
                    badReply.readException()
                }
            } finally {
                badData.recycle()
                badReply.recycle()
            }
        } finally {
            endpoint.shutdown()
        }
    }

    @Test
    fun `NightServiceEndpoint transactRemote blocks self-referential target binders and missing capability`() {
        val service = mock(ShizukuService::class.java)
        val configManager = mock(ShizukuConfigManager::class.java)
        `when`(service.configManager).thenReturn(configManager)
        `when`(configManager.isAccessPaused()).thenReturn(false)
        doNothing().`when`(service).enforceCallingPermission(anyString())

        val endpoint = NightServiceEndpoint(service)
        try {
            // 1. Missing CAP_BINDER_PROXY is rejected with SecurityException.
            `when`(service.checkCallerManagerPermission(anyString(), anyInt(), anyInt())).thenReturn(false)
            `when`(service.isTemporaryGrantActive(anyInt())).thenReturn(false)
            `when`(configManager.find(anyInt())).thenReturn(
                ShizukuConfig.PackageEntry(10100, ConfigManager.FLAG_ALLOWED or NightProtocol.CAP_SHELL_EXEC)
            )

            val noCapData = Parcel.obtain()
            val noCapReply = Parcel.obtain()
            try {
                noCapData.writeInterfaceToken(NightProtocol.DESCRIPTOR)
                noCapData.writeStrongBinder(Binder())
                noCapData.writeInt(1)
                noCapData.writeInt(0)
                noCapData.setDataPosition(0)
                endpoint.transact(NightProtocol.TRANSACTION_TRANSACT_REMOTE, noCapData, noCapReply, 0)
                noCapReply.setDataPosition(0)
                assertThrows(SecurityException::class.java) {
                    noCapReply.readException()
                }
            } finally {
                noCapData.recycle()
                noCapReply.recycle()
            }

            // 2. With CAP_BINDER_PROXY granted, targeting NightServiceEndpoint itself is still blocked.
            `when`(configManager.find(anyInt())).thenReturn(
                ShizukuConfig.PackageEntry(10100, ConfigManager.FLAG_ALLOWED or NightProtocol.CAP_BINDER_PROXY)
            )
            val selfTargetData = Parcel.obtain()
            val selfTargetReply = Parcel.obtain()
            try {
                selfTargetData.writeInterfaceToken(NightProtocol.DESCRIPTOR)
                selfTargetData.writeStrongBinder(endpoint)
                selfTargetData.writeInt(1)
                selfTargetData.writeInt(0)
                selfTargetData.setDataPosition(0)
                endpoint.transact(NightProtocol.TRANSACTION_TRANSACT_REMOTE, selfTargetData, selfTargetReply, 0)
                selfTargetReply.setDataPosition(0)
                assertThrows(SecurityException::class.java) {
                    selfTargetReply.readException()
                }
            } finally {
                selfTargetData.recycle()
                selfTargetReply.recycle()
            }
        } finally {
            endpoint.shutdown()
        }
    }

    @Test
    fun `NightServiceEndpoint getSystemProperty enforces CAP_SYSTEM_PROPS capability`() {
        val service = mock(ShizukuService::class.java)
        val configManager = mock(ShizukuConfigManager::class.java)
        `when`(service.configManager).thenReturn(configManager)
        `when`(configManager.isAccessPaused()).thenReturn(false)
        `when`(service.checkCallerManagerPermission(anyString(), anyInt(), anyInt())).thenReturn(false)
        `when`(service.isTemporaryGrantActive(anyInt())).thenReturn(false)
        `when`(configManager.find(anyInt())).thenReturn(
            ShizukuConfig.PackageEntry(10100, ConfigManager.FLAG_ALLOWED or NightProtocol.CAP_SHELL_EXEC)
        )
        doNothing().`when`(service).enforceCallingPermission(anyString())

        val endpoint = NightServiceEndpoint(service)
        try {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(NightProtocol.DESCRIPTOR)
                data.writeString("ro.build.version.sdk")
                data.writeString("")
                data.setDataPosition(0)
                endpoint.transact(NightProtocol.TRANSACTION_GET_SYSTEM_PROPERTY, data, reply, 0)
                reply.setDataPosition(0)
                assertThrows(SecurityException::class.java) {
                    reply.readException()
                }
            } finally {
                data.recycle()
                reply.recycle()
            }
        } finally {
            endpoint.shutdown()
        }
    }

    @Test
    fun `NightServiceEndpoint requestPermission delegates to service with requestCode`() {
        val service = mock(ShizukuService::class.java)
        val endpoint = NightServiceEndpoint(service)
        try {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(NightProtocol.DESCRIPTOR)
                data.writeInt(777)
                data.setDataPosition(0)
                assertTrue(endpoint.transact(NightProtocol.TRANSACTION_REQUEST_PERMISSION, data, reply, 0))
                verify(service).requestPermissionFromNightWire(Binder.getCallingUid(), Binder.getCallingPid(), 777)
            } finally {
                data.recycle()
                reply.recycle()
            }
        } finally {
            endpoint.shutdown()
        }
    }

    @Test
    fun `ManagerTransactionDispatcher rejects non-manager callers and returns false for unknown codes`() {
        val service = mock(ShizukuService::class.java)
        `when`(service.checkCallerManagerPermission(anyString(), anyInt(), anyInt())).thenReturn(false)
        val dispatcher = ManagerTransactionDispatcher(service)

        val managerOnlyCodes = listOf(
            ServerConstants.BINDER_TRANSACTION_setNightDogEnabled,
            ServerConstants.BINDER_TRANSACTION_getNightDogEnabled,
            ServerConstants.BINDER_TRANSACTION_getNightDogStatus,
            ServerConstants.BINDER_TRANSACTION_setAccessPaused,
            ServerConstants.BINDER_TRANSACTION_getAccessPaused,
            ServerConstants.BINDER_TRANSACTION_setOneTimeGrant,
            ServerConstants.BINDER_TRANSACTION_isOneTimeGrant,
            ServerConstants.BINDER_TRANSACTION_setAccessTimer,
            ServerConstants.BINDER_TRANSACTION_getAccessTimerRemaining,
            ServerConstants.BINDER_TRANSACTION_forceStopApp,
            ServerConstants.BINDER_TRANSACTION_getAppControlInfo,
            ServerConstants.BINDER_TRANSACTION_getSmartLogs,
            ServerConstants.BINDER_TRANSACTION_clearSmartLogs,
            ServerConstants.BINDER_TRANSACTION_getSecurityPolicy,
            ServerConstants.BINDER_TRANSACTION_setSecurityPolicy,
            ServerConstants.BINDER_TRANSACTION_getDeviceUsers
        )

        for (code in managerOnlyCodes) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
                data.setDataPosition(0)
                assertTrue("Code $code should be handled", dispatcher.dispatch(code, data, reply))
                reply.setDataPosition(0)
                assertThrows("Code $code must write SecurityException for non-manager", SecurityException::class.java) {
                    reply.readException()
                }
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        val unknownData = Parcel.obtain()
        val unknownReply = Parcel.obtain()
        try {
            assertFalse(dispatcher.dispatch(99999, unknownData, unknownReply))
        } finally {
            unknownData.recycle()
            unknownReply.recycle()
        }
    }

    @Test
    fun `execFast enforces concurrent permit cap and releases permits on completion and failure`() {
        val service = mock(ShizukuService::class.java)
        val executor = NightExecExecutor(
            service = service,
            logger = Logger("NightExecTest"),
            notifyExecResult = { _, _, _, _, _, _ -> true },
            maxConcurrentExecFast = NightExecExecutor.EXEC_FAST_MAX_CONCURRENT,
            execFastAcquireTimeoutMs = 100L
        )
        val pool = Executors.newFixedThreadPool(NightExecExecutor.EXEC_FAST_MAX_CONCURRENT)
        try {
            assertEquals(NightExecExecutor.EXEC_FAST_MAX_CONCURRENT, executor.availableExecFastPermits())

            val allEntered = CountDownLatch(NightExecExecutor.EXEC_FAST_MAX_CONCURRENT)
            val releaseHolders = CountDownLatch(1)

            val holders = (0 until NightExecExecutor.EXEC_FAST_MAX_CONCURRENT).map {
                pool.submit {
                    executor.withExecFastPermit {
                        allEntered.countDown()
                        assertTrue(releaseHolders.await(5, TimeUnit.SECONDS))
                    }
                }
            }

            assertTrue("All 4 execFast permits should be acquired", allEntered.await(5, TimeUnit.SECONDS))
            assertEquals(0, executor.availableExecFastPermits())

            val overflow = assertThrows(IllegalStateException::class.java) {
                executor.withExecFastPermit { Unit }
            }
            assertEquals("Too many concurrent execFast requests", overflow.message)

            releaseHolders.countDown()
            holders.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(
                "All permits must be released after completion",
                NightExecExecutor.EXEC_FAST_MAX_CONCURRENT,
                executor.availableExecFastPermits()
            )

            // Verify permit release in finally even when the executed block throws
            assertThrows(RuntimeException::class.java) {
                executor.withExecFastPermit<Unit> { throw RuntimeException("simulated failure") }
            }
            assertEquals(
                "Permit must be released when execution throws",
                NightExecExecutor.EXEC_FAST_MAX_CONCURRENT,
                executor.availableExecFastPermits()
            )
            assertEquals("ok", executor.withExecFastPermit { "ok" })
        } finally {
            pool.shutdownNow()
            executor.shutdown()
        }
    }

    @Test
    fun `NightServiceEndpoint TRANSACTION_EXEC_FAST rejects saturation with IllegalStateException`() {
        val service = mock(ShizukuService::class.java)
        doNothing().`when`(service).enforceShellExecution(anyString(), anyInt(), anyInt())
        `when`(service.resolveManagerApkPathNoThrow()).thenReturn(null)

        val endpoint = NightServiceEndpoint(service)
        val pool = Executors.newFixedThreadPool(NightExecExecutor.EXEC_FAST_MAX_CONCURRENT)
        try {
            val started = CountDownLatch(NightExecExecutor.EXEC_FAST_MAX_CONCURRENT)
            val holders = (0 until NightExecExecutor.EXEC_FAST_MAX_CONCURRENT).map {
                pool.submit {
                    val data = Parcel.obtain()
                    val reply = Parcel.obtain()
                    try {
                        data.writeInterfaceToken(NightProtocol.DESCRIPTOR)
                        data.writeStringArray(arrayOf("/bin/sh", "-c", "sleep 0.6"))
                        data.writeStringArray(null)
                        data.writeString(null)
                        data.writeLong(5_000L)
                        data.setDataPosition(0)
                        started.countDown()
                        endpoint.transact(NightProtocol.TRANSACTION_EXEC_FAST, data, reply, 0)
                        reply.setDataPosition(0)
                        reply.readException()
                        assertEquals(0, reply.readInt())
                    } finally {
                        data.recycle()
                        reply.recycle()
                    }
                }
            }

            assertTrue(started.await(5, TimeUnit.SECONDS))
            // Give the 4 binder calls a brief moment to enter execFast and hold all 4 permits
            Thread.sleep(100L)

            val overflowData = Parcel.obtain()
            val overflowReply = Parcel.obtain()
            try {
                overflowData.writeInterfaceToken(NightProtocol.DESCRIPTOR)
                overflowData.writeStringArray(arrayOf("/bin/sh", "-c", "echo overflow"))
                overflowData.writeStringArray(null)
                overflowData.writeString(null)
                overflowData.writeLong(5_000L)
                overflowData.setDataPosition(0)
                endpoint.transact(NightProtocol.TRANSACTION_EXEC_FAST, overflowData, overflowReply, 0)
                overflowReply.setDataPosition(0)
                val ex = assertThrows(IllegalStateException::class.java) {
                    overflowReply.readException()
                }
                assertEquals("Too many concurrent execFast requests", ex.message)
            } finally {
                overflowData.recycle()
                overflowReply.recycle()
            }

            holders.forEach { it.get(5, TimeUnit.SECONDS) }

            // After holders finish, permits are released and a subsequent execFast succeeds
            val okData = Parcel.obtain()
            val okReply = Parcel.obtain()
            try {
                okData.writeInterfaceToken(NightProtocol.DESCRIPTOR)
                okData.writeStringArray(arrayOf("/bin/sh", "-c", "echo recovered"))
                okData.writeStringArray(null)
                okData.writeString(null)
                okData.writeLong(5_000L)
                okData.setDataPosition(0)
                endpoint.transact(NightProtocol.TRANSACTION_EXEC_FAST, okData, okReply, 0)
                okReply.setDataPosition(0)
                okReply.readException()
                assertEquals(0, okReply.readInt())
                assertEquals(0, okReply.readInt())
                assertEquals("recovered", String(okReply.createByteArray() ?: ByteArray(0)).trim())
            } finally {
                okData.recycle()
                okReply.recycle()
            }
        } finally {
            pool.shutdownNow()
            endpoint.shutdown()
        }
    }
}
