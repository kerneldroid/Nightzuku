package rikka.shizuku.server

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ManagerIdentitySecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `userId 0 rejects spoofed rogue manager APK that does not match starter CLASSPATH`() {
        assertEquals(0, ManagerIdentity.userId)
        val starterApk = tempFolder.newFile("nightzuku-base.apk")
        val rogueApk = tempFolder.newFile("rogue-spoof-base.apk")

        assertFalse(
            "Spoofed manager APK on user 0 must be rejected when it differs from starter CLASSPATH",
            ManagerIdentity.matchesStarterApk(starterApk.absolutePath, rogueApk.absolutePath)
        )
    }

    @Test
    fun `matchesStarterApk accepts canonical path equality across exact, relative, and symlink paths`() {
        val apkDir = tempFolder.newFolder("app", "nightzuku")
        val starterApk = File(apkDir, "base.apk").apply { createNewFile() }

        // Exact path equality
        assertTrue(ManagerIdentity.matchesStarterApk(starterApk.absolutePath, starterApk.absolutePath))

        // Relative path with redundant segments normalizing to the same canonical file
        val relativePath = File(apkDir, "../nightzuku/./base.apk").path
        assertTrue(ManagerIdentity.matchesStarterApk(starterApk.absolutePath, relativePath))
        assertTrue(ManagerIdentity.matchesStarterApk(relativePath, starterApk.absolutePath))

        // Symlink pointing to the same APK
        val symlinkPath = tempFolder.root.toPath().resolve("linked-base.apk")
        Files.createSymbolicLink(symlinkPath, starterApk.toPath())
        assertTrue(ManagerIdentity.matchesStarterApk(starterApk.absolutePath, symlinkPath.toString()))
        assertTrue(ManagerIdentity.matchesStarterApk(symlinkPath.toString(), starterApk.absolutePath))
    }

    @Test
    fun `matchesStarterApk rejects missing or blank CLASSPATH and manager sourceDir`() {
        val starterApk = tempFolder.newFile("valid-base.apk")

        assertFalse(ManagerIdentity.matchesStarterApk(null, starterApk.absolutePath))
        assertFalse(ManagerIdentity.matchesStarterApk("", starterApk.absolutePath))
        assertFalse(ManagerIdentity.matchesStarterApk("   ", starterApk.absolutePath))

        assertFalse(ManagerIdentity.matchesStarterApk(starterApk.absolutePath, null))
        assertFalse(ManagerIdentity.matchesStarterApk(starterApk.absolutePath, ""))
        assertFalse(ManagerIdentity.matchesStarterApk(starterApk.absolutePath, "   "))

        assertFalse(ManagerIdentity.matchesStarterApk(null, null))
        assertFalse(ManagerIdentity.matchesStarterApk("", ""))
    }
}
