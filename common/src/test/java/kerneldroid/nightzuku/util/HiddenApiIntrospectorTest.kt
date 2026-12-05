package kerneldroid.nightzuku.util

import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HiddenApiIntrospectorTest {

    @Suppress("unused")
    class SampleContainer(val items: List<String>) {
        fun getList(): List<String> = items
        fun count(): Int = items.size
    }

    @Suppress("unused")
    interface SampleHiddenInterface {
        fun queryPackages(flags: Long, userId: Int): SampleContainer
        fun checkPermission(permName: String, uid: Int): Int
        fun updateFlags(codes: IntArray, matrix: Array<Array<String>>)
    }

    private fun hiddenApiExemptedFlag(): AtomicBoolean {
        val field = HiddenApiIntrospector::class.java.getDeclaredField("hiddenApiExempted")
        field.isAccessible = true
        return field.get(HiddenApiIntrospector) as AtomicBoolean
    }

    @Before
    fun setUp() {
        hiddenApiExemptedFlag().set(false)
    }

    @After
    fun tearDown() {
        hiddenApiExemptedFlag().set(false)
    }

    @Test
    @Config(sdk = [26])
    fun exemptHiddenApisIsNoOpBelowApi28() {
        hiddenApiExemptedFlag().set(false)
        HiddenApiIntrospector.exemptHiddenApis()
        assertFalse(hiddenApiExemptedFlag().get())
    }

    @Test
    fun exemptHiddenApisShortCircuitsWhenAlreadyExempted() {
        val flag = hiddenApiExemptedFlag()
        flag.set(true)

        // Repeated calls must remain idempotent and keep the cached exempted state.
        HiddenApiIntrospector.exemptHiddenApis()
        HiddenApiIntrospector.exemptHiddenApis()
        assertTrue(flag.get())
    }

    @Test
    fun exemptHiddenApisCachesExemptionOnApi28PlusWithoutThrowing() {
        val flag = hiddenApiExemptedFlag()
        flag.set(false)

        // Under Robolectric SDK 34, dalvik.system.VMRuntime is present and succeeds; subsequent
        // invocations must stay cached and never throw.
        HiddenApiIntrospector.exemptHiddenApis()
        assertTrue(flag.get())

        HiddenApiIntrospector.exemptHiddenApis()
        assertTrue(flag.get())
    }

    @Test
    fun resolveServiceProxyReturnsNullSafelyWhenServiceManagerUnavailable() {
        val proxy = HiddenApiIntrospector.resolveServiceProxy(
            serviceName = "nonexistent_service",
            interfaceName = "android.content.pm.IPackageManager"
        )
        assertNull(proxy)
    }

    @Test
    fun getAllMethodsUnfilteredReturnsDeduplicatedMethods() {
        val methods = HiddenApiIntrospector.getAllMethodsUnfiltered(SampleHiddenInterface::class.java)
        val names = methods.map { it.name }
        assertTrue(names.contains("queryPackages"))
        assertTrue(names.contains("checkPermission"))
        assertTrue(names.contains("updateFlags"))
        assertEquals(names.distinct().size, names.size)
    }

    @Test
    fun inspectInterfaceMethodsFiltersKeywordsAndInspectsCustomReturnContainers() {
        val report = HiddenApiIntrospector.inspectInterfaceMethods(
            serviceName = "sample_svc",
            interfaceName = SampleHiddenInterface::class.java.name,
            methodKeywords = listOf("query")
        )

        assertTrue(report.contains("Service: sample_svc"))
        assertTrue(report.contains("SampleContainer queryPackages(long, int)"))
        assertFalse(report.contains("checkPermission("))
        assertTrue(report.contains("Return Container Types:"))
        assertTrue(report.contains(SampleContainer::class.java.name))
        assertTrue(report.contains("getList():List"))
        assertTrue(report.contains("count():int"))
    }

    @Test
    fun inspectInterfaceMethodsHandlesMissingClassAndUnmatchedKeywordsGracefully() {
        val missingReport = HiddenApiIntrospector.inspectInterfaceMethods(
            serviceName = "missing_svc",
            interfaceName = "kerneldroid.nightzuku.DoesNotExistInterface",
            methodKeywords = listOf("anything")
        )
        assertTrue(missingReport.contains("Interface class lookup failed:"))
        assertTrue(missingReport.contains("Matched Methods: <none matching anything>"))
    }

    @Test
    fun runLiveCompatProbeCompletesResilientlyForAllCriticalInterfaces() {
        val probe = HiddenApiIntrospector.runLiveCompatProbe()
        assertTrue(probe.contains("[QPR / Hidden API Live Compatibility Probe"))
        assertTrue(probe.contains("android.content.pm.IPackageManager"))
        assertTrue(probe.contains("android.permission.IPermissionManager"))
        assertTrue(probe.contains("android.os.IUserManager"))
        assertTrue(probe.contains("android.app.IActivityManager"))
        assertTrue(probe.contains("android.debug.IAdbManager"))
        assertTrue(probe.contains("android.os.IDeviceIdleController"))
    }

    @Test
    fun formatMethodSignatureHandlesPrimitivesObjectsAndMultiDimensionalArrays() {
        val queryMethod = SampleHiddenInterface::class.java.getDeclaredMethod(
            "queryPackages",
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        )
        assertEquals(
            "SampleContainer queryPackages(long, int)",
            HiddenApiIntrospector.formatMethodSignature(queryMethod)
        )

        val arrayMethod = SampleHiddenInterface::class.java.getDeclaredMethod(
            "updateFlags",
            IntArray::class.java,
            Array<Array<String>>::class.java
        )
        assertEquals(
            "void updateFlags(int[], String[][])",
            HiddenApiIntrospector.formatMethodSignature(arrayMethod)
        )
    }
}
