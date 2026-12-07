package rikka.shizuku.server.util

import android.content.pm.UserInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.Mockito.times
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rikka.hidden.compat.UserManagerApis
import rikka.shizuku.server.ManagerIdentity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class UsersCompatTest {

    private lateinit var userManagerMock: MockedStatic<UserManagerApis>
    private var previousManagerUserId: Int = 0

    @Before
    fun setUp() {
        previousManagerUserId = ManagerIdentity.userId
        setManagerUserId(0)
        UsersCompat.resetGetUsersModeForTest()
        userManagerMock = Mockito.mockStatic(UserManagerApis::class.java)
    }

    @After
    fun tearDown() {
        userManagerMock.close()
        UsersCompat.resetGetUsersModeForTest()
        setManagerUserId(previousManagerUserId)
    }

    private fun setManagerUserId(userId: Int) {
        val field = ManagerIdentity::class.java.getDeclaredField("userId")
        field.isAccessible = true
        field.setInt(ManagerIdentity, userId)
    }

    private data class UserSpec(
        val id: Int,
        val partial: Boolean = false,
        val preCreated: Boolean = false
    )

    private fun makeUsers(vararg specs: UserSpec): List<UserInfo> =
        specs.map { spec ->
            UserInfo().apply {
                this.id = spec.id
                name = "user-${spec.id}"
                flags = 0
                UserInfo::class.java.getField("partial").setBoolean(this, spec.partial)
                UserInfo::class.java.getField("preCreated").setBoolean(this, spec.preCreated)
            }
        }

    private fun makeUsers(vararg ids: Int): List<UserInfo> =
        makeUsers(*ids.map { UserSpec(it) }.toTypedArray())

    @Test
    fun `getUsers uses 3-boolean overload when supported by platform`() {
        userManagerMock.`when`<List<UserInfo>> {
            UserManagerApis.getUsers(true, true, true)
        }.thenReturn(makeUsers(0, 10))

        val ids = UsersCompat.getUsers(true, true, true) {
            throw AssertionError("Fallback must not be invoked when 3-boolean overload succeeds")
        }.map { it.id }

        assertEquals(listOf(0, 10), ids)
    }

    @Test
    fun `getUsers falls back to single-boolean overload on IncompatibleClassChangeError and caches working mode`() {
        userManagerMock.`when`<List<UserInfo>> {
            UserManagerApis.getUsers(anyBoolean(), anyBoolean(), anyBoolean())
        }.thenThrow(AbstractMethodError("IUserManager.getUsers(ZZZ)"))

        var fallbackCalls = 0
        var capturedExcludeDying: Boolean? = null
        val first = UsersCompat.getUsers(
            excludePartial = true,
            excludeDying = false,
            excludePreCreated = true
        ) { excludeDying ->
            fallbackCalls++
            capturedExcludeDying = excludeDying
            makeUsers(0, 11)
        }.map { it.id }

        val second = UsersCompat.getUsers(
            excludePartial = true,
            excludeDying = true,
            excludePreCreated = true
        ) { excludeDying ->
            fallbackCalls++
            capturedExcludeDying = excludeDying
            makeUsers(0, 12)
        }.map { it.id }

        assertEquals(listOf(0, 11), first)
        assertEquals(listOf(0, 12), second)
        assertEquals(true, capturedExcludeDying)
        assertEquals(2, fallbackCalls)
        // Cached SINGLE_ARG mode avoids repeating the failing 3-arg call on the second invocation.
        userManagerMock.verify(
            { UserManagerApis.getUsers(anyBoolean(), anyBoolean(), anyBoolean()) },
            times(1)
        )
    }

    @Test
    fun `getUsers chooses single-boolean overload directly on API 37+ and API 29 without throwing`() {
        userManagerMock.`when`<List<UserInfo>> {
            UserManagerApis.getUsers(anyBoolean(), anyBoolean(), anyBoolean())
        }.thenThrow(AssertionError("3-arg overload must not be probed first on API <30 or >=37"))

        val api37 = UsersCompat.getUsersInternal(
            excludePartial = true,
            excludeDying = true,
            excludePreCreated = true,
            sdkInt = 37
        ) {
            makeUsers(0, 10)
        }.map { it.id }
        assertEquals(listOf(0, 10), api37)

        UsersCompat.resetGetUsersModeForTest()
        val api29 = UsersCompat.getUsersInternal(
            excludePartial = true,
            excludeDying = true,
            excludePreCreated = true,
            sdkInt = 29
        ) {
            makeUsers(0, 11)
        }.map { it.id }
        assertEquals(listOf(0, 11), api29)
    }

    @Test
    fun `single-boolean path filters partial and preCreated users when requested`() {
        val raw = makeUsers(
            UserSpec(0),
            UserSpec(10, partial = true),
            UserSpec(11, preCreated = true),
            UserSpec(12)
        )

        val filtered = UsersCompat.getUsersInternal(
            excludePartial = true,
            excludeDying = true,
            excludePreCreated = true,
            sdkInt = 37
        ) { raw }.map { it.id }
        assertEquals(listOf(0, 12), filtered)

        val keepPartial = UsersCompat.getUsersInternal(
            excludePartial = false,
            excludeDying = true,
            excludePreCreated = true,
            sdkInt = 37
        ) { raw }.map { it.id }
        assertEquals(listOf(0, 10, 12), keepPartial)

        val keepPreCreated = UsersCompat.getUsersInternal(
            excludePartial = true,
            excludeDying = true,
            excludePreCreated = false,
            sdkInt = 37
        ) { raw }.map { it.id }
        assertEquals(listOf(0, 11, 12), keepPreCreated)

        val keepAll = UsersCompat.getUsersInternal(
            excludePartial = false,
            excludeDying = true,
            excludePreCreated = false,
            sdkInt = 37
        ) { raw }.map { it.id }
        assertEquals(listOf(0, 10, 11, 12), keepAll)
    }

    @Test
    fun `getUserIdsNoThrow falls back to ManagerIdentity userId on error or empty list including HSUM`() {
        userManagerMock.`when`<List<UserInfo>> {
            UserManagerApis.getUsers(anyBoolean(), anyBoolean(), anyBoolean())
        }.thenThrow(IllegalStateException("user service dead"))

        assertEquals(listOf(0), UsersCompat.getUserIdsNoThrow())

        setManagerUserId(10)
        assertEquals(listOf(10), UsersCompat.getUserIdsNoThrow())

        userManagerMock.`when`<List<UserInfo>> {
            UserManagerApis.getUsers(anyBoolean(), anyBoolean(), anyBoolean())
        }.thenReturn(emptyList())
        assertEquals(listOf(10), UsersCompat.getUserIdsNoThrow())
    }

    @Test
    fun `isUserForeground falls back to ManagerIdentity userId when foreground user is unavailable`() {
        setManagerUserId(10)
        UsersCompat.invalidateActivityManager()
        assertTrue(UsersCompat.isUserForeground(10))
        assertFalse(UsersCompat.isUserForeground(0))
    }
}
