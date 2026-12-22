package moe.shizuku.manager.shell

import android.content.ContentResolver
import android.content.res.AssetManager
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException

internal fun exportRishFiles(resolver: ContentResolver, assets: AssetManager, tree: Uri): Boolean {
    val parent = DocumentsContract.getTreeDocumentId(tree)
    val directory = DocumentsContract.buildDocumentUriUsingTree(tree, parent)
    val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
    val projection = arrayOf(Document.COLUMN_DISPLAY_NAME)

    val collisions = resolver.query(children, projection, null, null, null)?.use { cursor ->
        if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
            cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) {
            throw IOException("Incomplete destination listing")
        }
        buildSet<String> {
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: throw IOException("Missing document name")
                if (name in RishFileExport.names) add(name)
            }
        }
    } ?: throw IOException("Cannot list destination")

    return RishFileExport.copyTo(collisions, create = { name ->
        val uri = DocumentsContract.createDocument(resolver, directory, "application/octet-stream", name)
            ?: throw IOException("Cannot create export document")
        val actualName = resolver.query(uri, projection, null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        uri to actualName
    }) { name, uri ->
        assets.open(name).use { input ->
            val output = resolver.openOutputStream(uri) ?: throw IOException("Cannot open export document")
            output.use { input.copyTo(it) }
        }
    }
}
