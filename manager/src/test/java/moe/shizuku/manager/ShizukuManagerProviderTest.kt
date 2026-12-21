package moe.shizuku.manager

import android.app.Application
import android.content.pm.ProviderInfo
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import kerneldroid.nightzuku.api.NightClient
import kerneldroid.nightzuku.api.NightProtocol
import kerneldroid.nightzuku.util.SmartLogEngine
import moe.shizuku.api.BinderContainer
import moe.shizuku.manager.utils.SmartLogManager
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.ShizukuProvider

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ShizukuManagerProviderTest {

    private lateinit var context: Application
    private lateinit var provider: ShizukuManagerProvider

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        ShizukuSettings.initialize(context)
        SmartLogManager.resetForTesting(context)
        NightClient.onBinderReceived(null, null)
        Shizuku.onBinderReceived(null, null)
        ShadowBinder.setCallingUid(Process.myUid())

        val info = ProviderInfo().apply {
            authority = "kerneldroid.nightzuku.nightzuku"
            exported = true
            multiprocess = false
        }
        provider = Robolectric.buildContentProvider(ShizukuManagerProvider::class.java)
            .create(info)
            .get()
    }

    @After
    fun tearDown() {
        ShadowBinder.reset()
        NightClient.onBinderReceived(null, null)
        Shizuku.onBinderReceived(null, null)
    }

    @Test
    fun `unprivileged caller is rejected on METHOD_GET_BINDER even when binder is live`() {
        val binder = StubServiceBinder()
        seedLiveNightBinder(binder)

        ShadowBinder.setCallingUid(10234)
        assertNull(provider.call(NightProtocol.METHOD_GET_BINDER, null, Bundle()))
        assertNull(provider.call(NightProtocol.METHOD_GET_BINDER, null, null))
    }

    @Test
    fun `unprivileged caller is rejected on sendUserService and sendNightUserService`() {
        val binder = StubServiceBinder()
        seedLiveNightBinder(binder)

        val extras = Bundle().apply {
            putBinder(NightProtocol.EXTRA_BINDER, Binder())
            putString(NightProtocol.EXTRA_USER_SERVICE_TOKEN, "forged-token")
            putString(ShizukuApiConstants.USER_SERVICE_ARG_TOKEN, "forged-token")
        }

        ShadowBinder.setCallingUid(10234)
        assertNull(provider.call(NightProtocol.METHOD_SEND_USER_SERVICE, null, extras))
        assertNull(provider.call("sendUserService", null, extras))
        assertFalse(binder.attachUserServiceCalled)
    }

    @Test
    fun `unprivileged caller is rejected on METHOD_PUSH_SMART_LOG`() {
        val snap = SmartLogEngine.SmartLogSnapshot(
            source = "TEST",
            category = "SECURITY",
            severity = "ERROR",
            summary = "forged",
            details = "unprivileged"
        )
        val payload = SmartLogEngine.serializeSnapshot(snap)

        ShadowBinder.setCallingUid(10234)
        assertNull(provider.call(SmartLogEngine.METHOD_PUSH_SMART_LOG, payload, Bundle()))
    }

    @Test
    fun `privileged and self callers are permitted on METHOD_GET_BINDER and METHOD_PUSH_SMART_LOG`() {
        val binder = StubServiceBinder()
        seedLiveNightBinder(binder)

        for (uid in intArrayOf(0, 2000, Process.myUid())) {
            ShadowBinder.setCallingUid(uid)
            val reply = provider.call(NightProtocol.METHOD_GET_BINDER, null, Bundle())
            assertNotNull("Expected binder reply for uid=$uid", reply)
            assertSame(binder, reply?.getBinder(NightProtocol.EXTRA_BINDER))
        }

        ShadowBinder.setCallingUid(2000)
        val snap = SmartLogEngine.SmartLogSnapshot(
            source = "RUST_STARTER",
            category = "START",
            severity = "ERROR",
            summary = "privileged push",
            details = "ok"
        )
        val pushReply = provider.call(
            SmartLogEngine.METHOD_PUSH_SMART_LOG,
            SmartLogEngine.serializeSnapshot(snap),
            Bundle()
        )
        assertNotNull(pushReply)
        assertTrue(pushReply!!.getBoolean("accepted", false))
    }

    private fun seedLiveNightBinder(binder: IBinder) {
        ShadowBinder.setCallingUid(2000)
        val extras = Bundle().apply {
            putBinder(NightProtocol.EXTRA_BINDER, binder)
            putParcelable(ShizukuProvider.METHOD_SEND_BINDER, BinderContainer(binder))
        }
        provider.call(NightProtocol.METHOD_SEND_BINDER, null, extras)
    }

    private class StubServiceBinder : Binder() {
        @Volatile
        var attachUserServiceCalled = false

        override fun pingBinder(): Boolean = true

        override fun getInterfaceDescriptor(): String = NightProtocol.DESCRIPTOR

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == NightProtocol.TRANSACTION_ATTACH) {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeInt(NightProtocol.ATTACH_STATUS_OK)
                reply?.writeInt(NightProtocol.PROTOCOL_VERSION)
                reply?.writeInt(NightProtocol.MIN_PROTOCOL_VERSION)
                reply?.writeInt(2000)
                reply?.writeInt(NightProtocol.STATE_GRANTED)
                reply?.writeInt(NightProtocol.DEFAULT_CAPABILITIES)
                reply?.writeString("u:r:shell:s0")
                return true
            }
            if (code == 10002 || code == 9) {
                attachUserServiceCalled = true
            }
            reply?.writeNoException()
            return true
        }
    }
}
