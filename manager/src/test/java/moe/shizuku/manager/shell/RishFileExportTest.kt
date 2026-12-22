package moe.shizuku.manager.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files

class RishFileExportTest {
    @get:Rule val folder = TemporaryFolder()

    private fun export(): Boolean {
        val root = folder.root
        return RishFileExport.copyTo(root.list()!!.toSet(), create = { name ->
            val path = Files.createFile(root.toPath().resolve(name))
            path to path.fileName.toString()
        }) { name, path ->
            Files.write(path, name.toByteArray())
        }
    }

    @Test fun collisionAtSecondNamePreservesDirectoryAndChildren() {
        val existing = folder.newFolder(RishFileExport.DEX)
        val child = existing.resolve("notes").apply { writeText("keep") }
        assertFalse(export())
        assertEquals("keep", child.readText())
        assertFalse(folder.root.resolve(RishFileExport.SCRIPT).exists())
    }

    @Test fun existingFileIsNeverReplaced() {
        val existing = folder.newFile(RishFileExport.SCRIPT).apply { writeText("original") }
        assertFalse(export())
        assertEquals("original", existing.readText())
        assertFalse(folder.root.resolve(RishFileExport.DEX).exists())
    }

    @Test fun exportsExactPairWithoutTouchingOtherFiles() {
        val existing = folder.newFile("notes").apply { writeText("keep") }
        assertTrue(export())
        for (name in RishFileExport.names) assertEquals(name, folder.root.resolve(name).readText())
        assertEquals("keep", existing.readText())
    }

    @Test fun renamedDocumentIsNotWritten() {
        var writes = 0
        assertThrows(IOException::class.java) {
            RishFileExport.copyTo(emptySet(), create = { Unit to "$it (1)" }) { _, _ -> writes++ }
        }
        assertEquals(0, writes)
    }

    @Test fun writeFailureStopsExport() {
        val created = mutableListOf<String>()
        assertThrows(IOException::class.java) {
            RishFileExport.copyTo(emptySet(), create = { created.add(it); Unit to it }) { _, _ ->
                throw IOException("Destination unavailable")
            }
        }
        assertEquals(listOf(RishFileExport.SCRIPT), created)
    }
}
