package rikka.shizuku.server

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rikka.shizuku.ShizukuApiConstants

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class OfflineBinderTest {
    private val service = mock(ShizukuService::class.java)
    private val dispatcher = ManagerTransactionDispatcher(service)

    private fun dispatch(code: Int, payload: (Parcel) -> Unit = {}) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            payload(data)
            data.setDataPosition(0)
            assertTrue(dispatcher.dispatch(code, data, reply))
            if (code == ServerConstants.BINDER_TRANSACTION_prepareOffline) {
                reply.setDataPosition(0)
                reply.readException()
                assertEquals(0L, reply.readLong())
                assertEquals(0, reply.dataAvail())
            }
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    @Test
    fun untrustedCallerCannotPrepareOrCommit() {
        for (code in listOf(ServerConstants.BINDER_TRANSACTION_prepareOffline, ServerConstants.BINDER_TRANSACTION_commitOffline)) {
            assertThrows(SecurityException::class.java) { dispatch(code) }
        }
        verify(service, never()).exitForOfflineSession(anyInt())
    }

    @Test
    fun cachedAuthorizationAloneIsInsufficient() {
        `when`(service.checkCallerManagerPermission(anyString(), anyInt(), anyInt())).thenReturn(true)
        assertThrows(SecurityException::class.java) { dispatch(ServerConstants.BINDER_TRANSACTION_prepareOffline) }
        assertThrows(SecurityException::class.java) { dispatch(ServerConstants.BINDER_TRANSACTION_commitOffline) }
        verify(service, never()).exitForOfflineSession(anyInt())
    }

    @Test
    fun missingChannelOrMalformedCommitLeavesServiceRunning() {
        `when`(service.checkCallerManagerPermission(anyString(), anyInt(), anyInt())).thenReturn(true)
        `when`(service.verifyManagerSignature(false, true)).thenReturn(true)
        dispatch(ServerConstants.BINDER_TRANSACTION_prepareOffline)
        dispatch(ServerConstants.BINDER_TRANSACTION_commitOffline) { it.writeLong(1L) }
        dispatch(ServerConstants.BINDER_TRANSACTION_commitOffline) {
            it.writeLong(1L)
            it.writeInt(ServerConstants.OFFLINE_RESTART)
        }
        verify(service, never()).exitForOfflineSession(anyInt())
    }
}
