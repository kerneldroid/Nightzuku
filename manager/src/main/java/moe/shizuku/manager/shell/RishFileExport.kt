package moe.shizuku.manager.shell

import java.io.IOException

internal object RishFileExport {
    const val SCRIPT = "rish"
    const val DEX = "rish_shizuku.dex"
    val names = listOf(SCRIPT, DEX)

    // Check both names before creating either file. A match is a conflict regardless of
    // MIME type: deleting a SAF directory may recursively delete its contents.
    fun <T> copyTo(
        existingNames: Set<String>,
        create: (String) -> Pair<T, String?>,
        writeAsset: (String, T) -> Unit
    ): Boolean {
        if (names.any(existingNames::contains)) return false
        for (name in names) {
            val (created, actualName) = create(name)
            // Providers may uniquify the name after a concurrent create. The two assets
            // depend on their exact names; don't write to a renamed/unknown document.
            if (actualName != name) throw IOException("Unexpected export name")
            writeAsset(name, created)
        }
        return true
    }
}
