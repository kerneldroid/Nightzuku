package rikka.shizuku.server

import android.util.AtomicFile
import java.io.File
import java.io.StringReader
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ConfigPersistenceRecoveryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `loadFrom recovers cleanly from missing file and truncated corrupt JSON`() {
        val missingConfig = ShizukuConfigManager.loadFrom(AtomicFile(File(tempFolder.root, "missing.json")))
        assertEquals(ShizukuConfig.LATEST_VERSION, missingConfig.version)
        assertTrue(missingConfig.packages!!.isEmpty())

        val corruptFile = File(tempFolder.root, "corrupt.json").apply {
            writeText("{\"version\":3,\"packages\":[{\"uid\":10100", StandardCharsets.UTF_8)
        }
        val recovered = ShizukuConfigManager.loadFrom(AtomicFile(corruptFile))
        assertEquals(ShizukuConfig.LATEST_VERSION, recovered.version)
        assertFalse(recovered.accessPaused)
        assertTrue(recovered.packages!!.isEmpty())
    }

    @Test
    fun `AtomicFile failWrite preserves previous valid config backup`() {
        val atomicFile = AtomicFile(File(tempFolder.root, "atomic-recovery.json"))
        val goodConfig = ShizukuConfig(
            mutableListOf(
                ShizukuConfig.PackageEntry(10888, ConfigManager.FLAG_ALLOWED).apply {
                    packages = mutableListOf("com.example.good")
                }
            )
        )
        assertTrue(ShizukuConfigManager.writeJsonTo(atomicFile, ShizukuConfigManager.toJson(goodConfig)))

        val out = atomicFile.startWrite()
        out.write("{corrupt partial write".toByteArray(StandardCharsets.UTF_8))
        atomicFile.failWrite(out)

        val restored = ShizukuConfigManager.loadFrom(atomicFile)
        assertEquals(1, restored.packages!!.size)
        assertEquals(10888, restored.packages!![0].uid)
        assertEquals(listOf("com.example.good"), restored.packages!![0].packages)
    }

    @Test
    fun `parseReader normalizes null lists and out-of-range binderDeliveryMode`() {
        val json = """
            {
              "version": 3,
              "packages": null,
              "allowedUserIds": null,
              "binderDeliveryMode": 999
            }
        """.trimIndent()

        val parsed = ShizukuConfigManager.parseReader(StringReader(json))
        assertTrue(parsed.packages != null && parsed.packages!!.isEmpty())
        assertTrue(parsed.allowedUserIds != null && parsed.allowedUserIds!!.isEmpty())
        assertEquals(UserAccessPolicy.BINDER_DELIVERY_ALL_DECLARED, parsed.binderDeliveryMode)
    }
}
