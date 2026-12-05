package rikka.shizuku.server

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.server.util.Logger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class NightServiceEndpointValidationTest {

    private fun <T> transactWithParcels(
        endpoint: IBinder,
        code: Int,
        writeData: (Parcel) -> Unit = {},
        readReply: (Boolean, Parcel) -> T
    ): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            writeData(data)
            data.setDataPosition(0)
            val handled = endpoint.transact(code, data, reply, 0)
            reply.setDataPosition(0)
            readReply(handled, reply)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun writeExecFastArgs(data: Parcel, command: String, timeoutMs: Long = 5_000L) {
        data.writeInterfaceToken(NightProtocol.DESCRIPTOR)
        data.writeStringArray(arrayOf("/bin/sh", "-c", command))
        data.writeStringArray(null)
        data.writeString(null)
        data.writeLong(timeoutMs)
    }

    private fun mockRestrictedClientService(caps: Int): Pair<ShizukuService, ShizukuConfigManager> {
        val service = mock(ShizukuService::class.java)
        val configManager = mock(ShizukuConfigManager::class.java)
        `when`(service.configManager).thenReturn(configManager)
        `when`(configManager.isAccessPaused()).thenReturn(false)
        `when`(service.checkCallerManagerPermission(anyString(), anyInt(), anyInt())).thenReturn(false)
        `when`(service.isTemporaryGrantActive(anyInt())).thenReturn(false)
        `when`(configManager.find(anyInt())).thenReturn(
            ShizukuConfig.PackageEntry(10100, ConfigManager.FLAG_ALLOWED or caps)
        )
        doNothing().`when`(service).enforceCallingPermission(anyString())
        return service to configManager
    }

    @Test
    fun `NightServiceEndpoint responds to INTERFACE_TRANSACTION and rejects wrong descriptor`() {
        val endpoint = NightServiceEndpoint(mock(ShizukuService::class.java))
        try {
            transactWithParcels(endpoint, IBinder.INTERFACE_TRANSACTION) { handled, reply ->
                assertTrue(handled)
                assertEquals(NightProtocol.DESCRIPTOR, reply.readString())
            }

            transactWithParcels(
                endpoint,
                NightProtocol.TRANSACTION_CHECK_PERMISSION,
                writeData = { it.writeInterfaceToken("com.example.wrong.Interface") }
            ) { _, reply ->
                assertThrows(SecurityException::class.java) { reply.readException() }
            }
        } finally {
            endpoint.shutdown()
        }
    }

    @Test
    fun `NightServiceEndpoint transactRemote blocks missing capability and self-referential target`() {
        val (service, configManager) = mockRestrictedClientService(NightProtocol.CAP_SHELL_EXEC)
        val endpoint = NightServiceEndpoint(service)
        try {
            transactWithParcels(
                endpoint,
                NightProtocol.TRANSACTION_TRANSACT_REMOTE,
                writeData = {
                    it.writeInterfaceToken(NightProtocol.DESCRIPTOR)
                    it.writeStrongBinder(Binder())
                    it.writeInt(1)
                    it.writeInt(0)
                }
            ) { _, reply ->
                assertThrows(SecurityException::class.java) { reply.readException() }
            }

            `when`(configManager.find(anyInt())).thenReturn(
                ShizukuConfig.PackageEntry(10100, ConfigManager.FLAG_ALLOWED or NightProtocol.CAP_BINDER_PROXY)
            )
            transactWithParcels(
                endpoint,
                NightProtocol.TRANSACTION_TRANSACT_REMOTE,
                writeData = {
                    it.writeInterfaceToken(NightProtocol.DESCRIPTOR)
                    it.writeStrongBinder(endpoint)
                    it.writeInt(1)
                    it.writeInt(0)
                }
            ) { _, reply ->
                assertThrows(SecurityException::class.java) { reply.readException() }
            }
        } finally {
            endpoint.shutdown()
        }
    }

    @Test
    fun `NightServiceEndpoint getSystemProperty enforces CAP_SYSTEM_PROPS capability`() {
        val (service, _) = mockRestrictedClientService(NightProtocol.CAP_SHELL_EXEC)
        val endpoint = NightServiceEndpoint(service)
        try {
            transactWithParcels(
                endpoint,
                NightProtocol.TRANSACTION_GET_SYSTEM_PROPERTY,
                writeData = {
                    it.writeInterfaceToken(NightProtocol.DESCRIPTOR)
                    it.writeString("ro.build.version.sdk")
                    it.writeString("")
                }
            ) { _, reply ->
                assertThrows(SecurityException::class.java) { reply.readException() }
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
            transactWithParcels(
                endpoint,
                NightProtocol.TRANSACTION_REQUEST_PERMISSION,
                writeData = {
                    it.writeInterfaceToken(NightProtocol.DESCRIPTOR)
                    it.writeInt(777)
                }
            ) { handled, _ ->
                assertTrue(handled)
                verify(service).requestPermissionFromNightWire(Binder.getCallingUid(), Binder.getCallingPid(), 777)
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
        val executor = NightExecExecutor(
            service = mock(ShizukuService::class.java),
            logger = Logger("NightExecTest"),
            notifyExecResult = { _, _, _, _, _, _ -> true },
            maxConcurrentExecFast = NightExecExecutor.EXEC_FAST_MAX_CONCURRENT,
            execFastAcquireTimeoutMs = 100L
        )
        val pool = Executors.newFixedThreadPool(NightExecExecutor.EXEC_FAST_MAX_CONCURRENT)
        try {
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

            assertTrue(allEntered.await(5, TimeUnit.SECONDS))
            assertEquals(0, executor.availableExecFastPermits())

            val overflow = assertThrows(IllegalStateException::class.java) {
                executor.withExecFastPermit { }
            }
            assertEquals("Too many concurrent execFast requests", overflow.message)

            releaseHolders.countDown()
            holders.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(NightExecExecutor.EXEC_FAST_MAX_CONCURRENT, executor.availableExecFastPermits())

            assertThrows(RuntimeException::class.java) {
                executor.withExecFastPermit<Unit> { throw RuntimeException("simulated failure") }
            }
            assertEquals(NightExecExecutor.EXEC_FAST_MAX_CONCURRENT, executor.availableExecFastPermits())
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
                    started.countDown()
                    transactWithParcels(
                        endpoint,
                        NightProtocol.TRANSACTION_EXEC_FAST,
                        writeData = { writeExecFastArgs(it, "sleep 0.6") }
                    ) { _, reply ->
                        reply.readException()
                        assertEquals(0, reply.readInt())
                    }
                }
            }

            assertTrue(started.await(5, TimeUnit.SECONDS))
            Thread.sleep(100L)

            transactWithParcels(
                endpoint,
                NightProtocol.TRANSACTION_EXEC_FAST,
                writeData = { writeExecFastArgs(it, "echo overflow") }
            ) { _, reply ->
                val ex = assertThrows(IllegalStateException::class.java) { reply.readException() }
                assertEquals("Too many concurrent execFast requests", ex.message)
            }

            holders.forEach { it.get(5, TimeUnit.SECONDS) }

            transactWithParcels(
                endpoint,
                NightProtocol.TRANSACTION_EXEC_FAST,
                writeData = { writeExecFastArgs(it, "echo recovered") }
            ) { _, reply ->
                reply.readException()
                assertEquals(0, reply.readInt())
                assertEquals(0, reply.readInt())
                assertEquals("recovered", String(reply.createByteArray() ?: ByteArray(0)).trim())
            }
        } finally {
            pool.shutdownNow()
            endpoint.shutdown()
        }
    }
}
