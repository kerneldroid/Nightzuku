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
        HiddenApiIntrospector.exemptHiddenApis()
        assertFalse(hiddenApiExemptedFlag().get())
    }

    @Test
    fun exemptHiddenApisCachesExemptionOnApi28PlusWithoutThrowing() {
        HiddenApiIntrospector.exemptHiddenApis()
        assertTrue(hiddenApiExemptedFlag().get())

        // Repeat call stays idempotent and non-throwing.
        HiddenApiIntrospector.exemptHiddenApis()
        assertTrue(hiddenApiExemptedFlag().get())
    }

    @Test
    fun resolveServiceProxyReturnsNullSafelyWhenServiceManagerUnavailable() {
        assertNull(
            HiddenApiIntrospector.resolveServiceProxy(
                serviceName = "nonexistent_service",
                interfaceName = "android.content.pm.IPackageManager"
            )
        )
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
    fun inspectInterfaceMethodsHandlesMissingClassGracefully() {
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
        for (iface in listOf(
            "android.content.pm.IPackageManager",
            "android.permission.IPermissionManager",
            "android.os.IUserManager",
            "android.app.IActivityManager",
            "android.debug.IAdbManager",
            "android.os.IDeviceIdleController"
        )) {
            assertTrue("Expected probe output for $iface", probe.contains(iface))
        }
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
