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
    fun `writeJsonTo and loadFrom round-trip full config via AtomicFile`() {
        val file = File(tempFolder.root, "shizuku.json")
        val atomicFile = AtomicFile(file)

        val original = ShizukuConfig(
            mutableListOf(
                ShizukuConfig.PackageEntry(10250, ConfigManager.FLAG_ALLOWED).apply {
                    packages = mutableListOf("com.example.persisted")
                    signers = mutableListOf("0123456789abcdef")
                    lastConnectedAt = 1_700_000_123_000L
                    expiresAt = 1_900_000_000_000L
                }
            )
        ).apply {
            nightDogEnabled = false
            accessPaused = true
            blockIsolatedProfiles = true
            allowWorkProfile = true
            allowSecondaryUsers = false
            allowedUserIds = mutableListOf(10)
            binderDeliveryMode = UserAccessPolicy.BINDER_DELIVERY_AUTHORIZED_ONLY
            allowLegacyWire = false
        }

        assertTrue(ShizukuConfigManager.writeJsonTo(atomicFile, ShizukuConfigManager.toJson(original)))
        assertTrue(file.exists())

        val loaded = ShizukuConfigManager.loadFrom(atomicFile)
        assertEquals(ShizukuConfig.LATEST_VERSION, loaded.version)
        assertFalse(loaded.nightDogEnabled)
        assertTrue(loaded.accessPaused)
        assertTrue(loaded.allowWorkProfile)
        assertEquals(listOf(10), loaded.allowedUserIds)
        assertEquals(UserAccessPolicy.BINDER_DELIVERY_AUTHORIZED_ONLY, loaded.binderDeliveryMode)
        assertFalse(loaded.allowLegacyWire)
        assertEquals(1, loaded.packages!!.size)
        assertEquals(10250, loaded.packages!![0].uid)
        assertEquals(listOf("com.example.persisted"), loaded.packages!![0].packages)
    }

    @Test
    fun `loadFrom recovers cleanly from missing file and truncated corrupt JSON`() {
        val missingFile = AtomicFile(File(tempFolder.root, "does-not-exist.json"))
        val emptyConfig = ShizukuConfigManager.loadFrom(missingFile)
        assertEquals(ShizukuConfig.LATEST_VERSION, emptyConfig.version)
        assertTrue(emptyConfig.packages!!.isEmpty())

        val corruptFile = File(tempFolder.root, "corrupt.json")
        corruptFile.writeText("{\"version\":3,\"packages\":[{\"uid\":10100", StandardCharsets.UTF_8)
        val recovered = ShizukuConfigManager.loadFrom(AtomicFile(corruptFile))
        assertEquals(ShizukuConfig.LATEST_VERSION, recovered.version)
        assertFalse(recovered.accessPaused)
        assertTrue(recovered.packages!!.isEmpty())
    }

    @Test
    fun `AtomicFile failWrite preserves previous valid config backup`() {
        val file = File(tempFolder.root, "atomic-recovery.json")
        val atomicFile = AtomicFile(file)

        val goodConfig = ShizukuConfig(
            mutableListOf(
                ShizukuConfig.PackageEntry(10888, ConfigManager.FLAG_ALLOWED).apply {
                    packages = mutableListOf("com.example.good")
                }
            )
        )
        assertTrue(ShizukuConfigManager.writeJsonTo(atomicFile, ShizukuConfigManager.toJson(goodConfig)))

        // Simulate an interrupted write that writes corrupt bytes then fails.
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
