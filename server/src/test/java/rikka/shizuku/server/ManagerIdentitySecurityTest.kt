package rikka.shizuku.server

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ManagerIdentitySecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `matchesStarterApk rejects spoofed rogue manager APK that differs from starter CLASSPATH`() {
        val starterApk = tempFolder.newFile("nightzuku-base.apk")
        val rogueApk = tempFolder.newFile("rogue-spoof-base.apk")

        assertFalse(
            "Spoofed manager APK must be rejected when it differs from starter CLASSPATH",
            ManagerIdentity.matchesStarterApk(starterApk.absolutePath, rogueApk.absolutePath)
        )
    }

    @Test
    fun `matchesStarterApk accepts canonical path equality across exact, relative, and symlink paths`() {
        val apkDir = tempFolder.newFolder("app", "nightzuku")
        val starterApk = File(apkDir, "base.apk").apply { createNewFile() }

        assertTrue(ManagerIdentity.matchesStarterApk(starterApk.absolutePath, starterApk.absolutePath))

        val relativePath = File(apkDir, "../nightzuku/./base.apk").path
        assertTrue(ManagerIdentity.matchesStarterApk(starterApk.absolutePath, relativePath))
        assertTrue(ManagerIdentity.matchesStarterApk(relativePath, starterApk.absolutePath))

        val symlinkPath = tempFolder.root.toPath().resolve("linked-base.apk")
        Files.createSymbolicLink(symlinkPath, starterApk.toPath())
        assertTrue(ManagerIdentity.matchesStarterApk(starterApk.absolutePath, symlinkPath.toString()))
        assertTrue(ManagerIdentity.matchesStarterApk(symlinkPath.toString(), starterApk.absolutePath))
    }

    @Test
    fun `matchesStarterApk rejects missing or blank CLASSPATH and manager sourceDir`() {
        val starterApk = tempFolder.newFile("valid-base.apk")

        for (blank in listOf(null, "", "   ")) {
            assertFalse(ManagerIdentity.matchesStarterApk(blank, starterApk.absolutePath))
            assertFalse(ManagerIdentity.matchesStarterApk(starterApk.absolutePath, blank))
            assertFalse(ManagerIdentity.matchesStarterApk(blank, blank))
        }
    }
}
