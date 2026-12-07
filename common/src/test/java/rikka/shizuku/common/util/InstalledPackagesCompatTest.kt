package rikka.shizuku.common.util

import android.content.pm.PackageInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class InstalledPackagesCompatTest {

    @Suppress("unused")
    class FakeParceledListSlice(private val items: List<PackageInfo>) {
        fun getList(): List<PackageInfo> = items
    }

    @Suppress("unused")
    class FakePackageInfoList(private val items: List<PackageInfo>) {
        fun getList(): List<PackageInfo> = items
    }

    @Suppress("unused")
    class FakeUnsupportedContainer

    @Suppress("unused")
    class FakeProxyApi33Plus(private val container: Any?) {
        var calls = 0
        var lastFlags: Long = -1L
        var lastUserId: Int = -1

        fun getInstalledPackages(flags: Long, userId: Int): Any? {
            calls++
            lastFlags = flags
            lastUserId = userId
            return container
        }
    }

    @Suppress("unused")
    class FakeProxyPreApi33(private val container: Any?) {
        var calls = 0
        var lastFlags: Int = -1
        var lastUserId: Int = -1

        fun getInstalledPackages(flags: Int, userId: Int): Any? {
            calls++
            lastFlags = flags
            lastUserId = userId
            return container
        }
    }

    private fun pkg(name: String): PackageInfo = PackageInfo().apply {
        packageName = name
    }

    @Test
    fun `API 33+ invokes long-flags overload and normalizes PackageInfoList without caching proxy instance`() {
        val firstProxy = FakeProxyApi33Plus(FakePackageInfoList(listOf(pkg("com.example.one"))))
        val secondProxy = FakeProxyApi33Plus(FakePackageInfoList(listOf(pkg("com.example.two"))))

        val first = InstalledPackagesCompat.getInstalledPackagesFromProxy(firstProxy, 0x1_0000_0001L, 10, sdkInt = 37)
        val second = InstalledPackagesCompat.getInstalledPackagesFromProxy(secondProxy, 4096L, 0, sdkInt = 37)

        assertEquals(listOf("com.example.one"), first.map { it.packageName })
        assertEquals(listOf("com.example.two"), second.map { it.packageName })
        assertEquals(1, firstProxy.calls)
        assertEquals(0x1_0000_0001L, firstProxy.lastFlags)
        assertEquals(10, firstProxy.lastUserId)
        assertEquals(1, secondProxy.calls)
        assertEquals(4096L, secondProxy.lastFlags)
        assertEquals(0, secondProxy.lastUserId)
    }

    @Test
    fun `pre-API 33 invokes int-flags overload and recovers getList container`() {
        val proxy = FakeProxyPreApi33(FakeParceledListSlice(listOf(pkg("com.example.legacy"))))

        val result = InstalledPackagesCompat.getInstalledPackagesFromProxy(proxy, 128L, 0, sdkInt = 32)

        assertEquals(listOf("com.example.legacy"), result.map { it.packageName })
        assertEquals(1, proxy.calls)
        assertEquals(128, proxy.lastFlags)
        assertEquals(0, proxy.lastUserId)
    }

    @Test
    fun `null return yields empty list and unsupported container throws`() {
        val nullProxy = FakeProxyApi33Plus(null)
        assertEquals(
            emptyList<PackageInfo>(),
            InstalledPackagesCompat.getInstalledPackagesFromProxy(nullProxy, 0L, 0, sdkInt = 37)
        )

        val badProxy = FakeProxyApi33Plus(FakeUnsupportedContainer())
        assertThrows(IllegalStateException::class.java) {
            InstalledPackagesCompat.getInstalledPackagesFromProxy(badProxy, 0L, 0, sdkInt = 37)
        }
    }
}
