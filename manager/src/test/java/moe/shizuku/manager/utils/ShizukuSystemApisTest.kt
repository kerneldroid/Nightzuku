package moe.shizuku.manager.utils

import android.app.Application
import android.content.pm.UserInfo
import android.os.DeadObjectException
import android.os.IBinder
import android.os.IInterface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rikka.hidden.compat.UserManagerApis
import rikka.shizuku.Shizuku

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ShizukuSystemApisTest {

    @Suppress("unused")
    private class DeadThrowingProxy(private val binder: IBinder) : IInterface {
        override fun asBinder(): IBinder = binder

        @Throws(DeadObjectException::class)
        fun pingTarget(arg: String, userId: Int): Int {
            throw DeadObjectException("system_server died")
        }
    }

    @Before
    fun setUp() {
        ShizukuSystemApis.clearUsersCacheForTest()
        ShizukuSystemApis.setCachedProxiesForTest(null, null)
        ShizukuSystemApis.pingBinderProvider = { Shizuku.pingBinder() }
    }

    @After
    fun tearDown() {
        ShizukuSystemApis.clearUsersCacheForTest()
        ShizukuSystemApis.setCachedProxiesForTest(null, null)
        ShizukuSystemApis.pingBinderProvider = { Shizuku.pingBinder() }
    }

    private fun makeUsers(vararg specs: Pair<Int, String?>): List<UserInfo> =
        specs.map { (id, name) ->
            UserInfo().apply {
                this.id = id
                this.name = name
            }
        }

    @Test
    fun `getUsers does not cache fallback when binder is disconnected and returns immutable copies once connected`() {
        var connected = false
        ShizukuSystemApis.pingBinderProvider = { connected }
        val userManagerMock = Mockito.mockStatic(UserManagerApis::class.java)
        try {
            val disconnected = ShizukuSystemApis.getUsers(useCache = true)
            assertEquals(listOf(UserHandleCompat.myUserId() to "Owner"), disconnected.map { it.id to it.name })

            connected = true
            userManagerMock.`when`<List<UserInfo>> {
                UserManagerApis.getUsers(true, true, true)
            }.thenReturn(makeUsers(0 to "Owner", 10 to "Work profile", 11 to null))

            val connectedFirst = ShizukuSystemApis.getUsers(useCache = true)
            val connectedSecond = ShizukuSystemApis.getUsers(useCache = true)

            assertEquals(
                listOf(0 to "Owner", 10 to "Work profile", 11 to "User 11"),
                connectedFirst.map { it.id to it.name }
            )
            assertNotSame("getUsers must return a defensive copy rather than internal ArrayList", connectedFirst, connectedSecond)
            assertEquals("Work profile", ShizukuSystemApis.getUserInfo(10).name)
            assertEquals("User 11", ShizukuSystemApis.getUserInfo(11).name)
            val unknown = ShizukuSystemApis.getUserInfo(99)
            assertEquals(99, unknown.id)
            assertEquals("Unknown", unknown.name)
        } finally {
            userManagerMock.close()
        }
    }

    @Test
    fun `getUsers does not cache fallback on query failure and recovers on subsequent call`() {
        ShizukuSystemApis.pingBinderProvider = { true }
        val userManagerMock = Mockito.mockStatic(UserManagerApis::class.java)
        try {
            userManagerMock.`when`<List<UserInfo>> {
                UserManagerApis.getUsers(true, true, true)
            }.thenThrow(RuntimeException("transient failure"))

            val failed = ShizukuSystemApis.getUsers(useCache = true)
            assertEquals(listOf(UserHandleCompat.myUserId() to "Owner"), failed.map { it.id to it.name })

            userManagerMock.`when`<List<UserInfo>> {
                UserManagerApis.getUsers(true, true, true)
            }.thenReturn(makeUsers(0 to "Owner", 12 to "Secondary"))

            val recovered = ShizukuSystemApis.getUsers(useCache = true)
            assertEquals(listOf(0 to "Owner", 12 to "Secondary"), recovered.map { it.id to it.name })
        } finally {
            userManagerMock.close()
        }
    }

    @Test
    fun `cached binder proxies are checked via pingBinder and invalidated on DeadObjectException`() {
        val aliveBinder = mock(IBinder::class.java)
        `when`(aliveBinder.pingBinder()).thenReturn(true)
        val aliveProxy = DeadThrowingProxy(aliveBinder)

        ShizukuSystemApis.setCachedProxiesForTest(packageManager = aliveProxy, permissionManager = aliveProxy)
        assertSame(aliveProxy, ShizukuSystemApis.getPackageManager())
        assertSame(aliveProxy, ShizukuSystemApis.getPermissionManager())

        // Simulate DeadObjectException during reflective invocation: both cached slots pointing to target must clear.
        val method = DeadThrowingProxy::class.java.getMethod("pingTarget", String::class.java, Int::class.javaPrimitiveType)
        assertThrows(RuntimeException::class.java) {
            ShizukuSystemApis.invokeCompat(method, aliveProxy, "pkg", 0)
        }
        assertNull(ShizukuSystemApis.getCachedPackageManagerForTest())
        assertNull(ShizukuSystemApis.getCachedPermissionManagerForTest())

        // Simulate dead binder detected proactively via pingBinder() == false: dead proxy must never be returned.
        val deadBinder = mock(IBinder::class.java)
        `when`(deadBinder.pingBinder()).thenReturn(false)
        val deadProxy = DeadThrowingProxy(deadBinder)
        ShizukuSystemApis.setCachedProxiesForTest(packageManager = deadProxy, permissionManager = deadProxy)

        val refreshedPm = ShizukuSystemApis.getPackageManager()
        val refreshedPerm = ShizukuSystemApis.getPermissionManager()
        assertNotSame(deadProxy, refreshedPm)
        assertNotSame(deadProxy, refreshedPerm)
        assertNotSame(deadProxy, ShizukuSystemApis.getCachedPackageManagerForTest())
        assertNotSame(deadProxy, ShizukuSystemApis.getCachedPermissionManagerForTest())
    }
}
