package moe.shizuku.manager.shell

import android.app.Application
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import androidx.test.core.app.ApplicationProvider
import moe.shizuku.manager.settings.SecurityPolicyState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ShellBinderRequestHandlerTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private class RecordingReplyBinder(private val throwOnTransact: Throwable? = null) : Binder() {
        var callCount = 0
        var lastCode = -1
        var lastFlags = -1
        var receivedBinder: IBinder? = null
        var receivedSourceDir: String? = null

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            callCount++
            lastCode = code
            lastFlags = flags
            if (throwOnTransact != null) {
                throw throwOnTransact
            }
            data.setDataPosition(0)
            receivedBinder = data.readStrongBinder()
            receivedSourceDir = data.readString()
            return true
        }
    }

    private fun buildRequestIntent(
        action: String? = ShellBinderRequestHandler.ACTION_REQUEST_BINDER_NIGHT,
        replyBinder: IBinder?
    ): Intent = Intent(action).apply {
        if (replyBinder != null) {
            putExtra("data", Bundle().apply { putBinder("binder", replyBinder) })
        }
    }

    @Before
    fun setUp() {
        ShellBinderRequestHandler.resetProvidersForTest()
        context.applicationInfo.sourceDir = "/data/app/~~test==/kerneldroid.nightzuku/base.apk"
    }

    @After
    fun tearDown() {
        ShellBinderRequestHandler.resetProvidersForTest()
    }

    @Test
    fun `rejects unsupported action or missing reply binder without querying service`() {
        var providerQueried = false
        ShellBinderRequestHandler.binderProvider = {
            providerQueried = true
            Binder()
        }
        val reply = RecordingReplyBinder()

        assertFalse(ShellBinderRequestHandler.handleRequest(context, buildRequestIntent("com.example.OTHER", reply)))
        assertFalse(ShellBinderRequestHandler.handleRequest(context, buildRequestIntent(null, reply)))
        assertFalse(ShellBinderRequestHandler.handleRequest(context, buildRequestIntent(replyBinder = null)))
        assertFalse(providerQueried)
        assertEquals(0, reply.callCount)
    }

    @Test
    fun `delivers live binder and sourceDir over FLAG_ONEWAY for both Night and legacy actions when allowed`() {
        val shizukuBinder = Binder()
        ShellBinderRequestHandler.binderProvider = { shizukuBinder }
        ShellBinderRequestHandler.policyProvider = {
            SecurityPolicyState(
                accessPaused = false,
                allowLegacyWire = true,
                binderDeliveryMode = SecurityPolicyState.BINDER_DELIVERY_ALL_DECLARED
            )
        }

        for (action in listOf(
            ShellBinderRequestHandler.ACTION_REQUEST_BINDER_NIGHT,
            ShellBinderRequestHandler.ACTION_REQUEST_BINDER_LEGACY
        )) {
            val reply = RecordingReplyBinder()
            assertTrue(ShellBinderRequestHandler.handleRequest(context, buildRequestIntent(action, reply)))
            assertEquals(1, reply.callCount)
            assertEquals(1, reply.lastCode)
            assertEquals(IBinder.FLAG_ONEWAY, reply.lastFlags)
            assertSame(shizukuBinder, reply.receivedBinder)
            assertEquals(context.applicationInfo.sourceDir, reply.receivedSourceDir)
        }
    }

    @Test
    fun `fails closed and sends null binder when security policy is null or throws`() {
        val shizukuBinder = Binder()
        ShellBinderRequestHandler.binderProvider = { shizukuBinder }

        val failingProviders: List<() -> SecurityPolicyState?> = listOf(
            { null },
            { throw IllegalStateException("policy IPC failed") }
        )

        for (provider in failingProviders) {
            ShellBinderRequestHandler.policyProvider = provider
            val reply = RecordingReplyBinder()
            assertFalse(ShellBinderRequestHandler.handleRequest(context, buildRequestIntent(replyBinder = reply)))
            assertEquals(1, reply.callCount)
            assertEquals(IBinder.FLAG_ONEWAY, reply.lastFlags)
            assertNull("Must never leak Shizuku binder when policy is unavailable", reply.receivedBinder)
            assertEquals(context.applicationInfo.sourceDir, reply.receivedSourceDir)
        }
    }

    @Test
    fun `blocks binder delivery when policy pauses access, disables legacy wire, or restricts to authorized only`() {
        val shizukuBinder = Binder()
        ShellBinderRequestHandler.binderProvider = { shizukuBinder }

        val blockingPolicies = listOf(
            SecurityPolicyState(accessPaused = true, allowLegacyWire = true),
            SecurityPolicyState(accessPaused = false, allowLegacyWire = false),
            SecurityPolicyState(
                accessPaused = false,
                allowLegacyWire = true,
                binderDeliveryMode = SecurityPolicyState.BINDER_DELIVERY_AUTHORIZED_ONLY
            )
        )

        for (policy in blockingPolicies) {
            ShellBinderRequestHandler.policyProvider = { policy }
            val reply = RecordingReplyBinder()
            assertFalse(ShellBinderRequestHandler.handleRequest(context, buildRequestIntent(replyBinder = reply)))
            assertEquals(1, reply.callCount)
            assertNull("Blocked policy must send null binder", reply.receivedBinder)
            assertEquals(context.applicationInfo.sourceDir, reply.receivedSourceDir)
        }
    }

    @Test
    fun `sends null binder without querying policy when Shizuku service is not running`() {
        var policyQueried = false
        ShellBinderRequestHandler.binderProvider = { null }
        ShellBinderRequestHandler.policyProvider = {
            policyQueried = true
            SecurityPolicyState(accessPaused = true)
        }

        val reply = RecordingReplyBinder()
        assertTrue(ShellBinderRequestHandler.handleRequest(context, buildRequestIntent(replyBinder = reply)))
        assertFalse(policyQueried)
        assertEquals(1, reply.callCount)
        assertNull(reply.receivedBinder)
        assertEquals(context.applicationInfo.sourceDir, reply.receivedSourceDir)
    }

    @Test
    fun `returns false cleanly when reply binder transact fails`() {
        ShellBinderRequestHandler.binderProvider = { Binder() }
        ShellBinderRequestHandler.policyProvider = {
            SecurityPolicyState(accessPaused = false, allowLegacyWire = true)
        }

        val failingReply = RecordingReplyBinder(throwOnTransact = RemoteException("peer died"))
        assertFalse(ShellBinderRequestHandler.handleRequest(context, buildRequestIntent(replyBinder = failingReply)))
        assertEquals(1, failingReply.callCount)
    }
}
