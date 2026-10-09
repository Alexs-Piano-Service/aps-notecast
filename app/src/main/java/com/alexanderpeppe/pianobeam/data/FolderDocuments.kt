package com.alexanderpeppe.pianobeam.data

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException
import java.io.InputStream

internal data class FolderDocument(val uri: Uri, val name: String, val isDirectory: Boolean)

/** The small provider boundary also allows folder imports to be tested without a real file picker. */
internal interface FolderDocuments {
    fun root(): FolderDocument
    fun children(directory: FolderDocument): List<FolderDocument>
    fun open(document: FolderDocument): InputStream
}

internal class DocumentTree(
    private val resolver: ContentResolver,
    private val treeUri: Uri
) : FolderDocuments {
    override fun root(): FolderDocument {
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        return resolver.query(uri, COLUMNS, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) throw IOException("The selected folder is unavailable.")
            FolderDocument(
                uri = uri,
                name = cursor.getString(1).orEmpty().ifBlank { "Imported folder" },
                isDirectory = cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
            )
        } ?: throw IOException("Could not open the selected folder.")
    }

    override fun children(directory: FolderDocument): List<FolderDocument> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri, DocumentsContract.getDocumentId(directory.uri)
        )
        return resolver.query(uri, COLUMNS, null, null, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(FolderDocument(
                        uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(0)),
                        name = cursor.getString(1).orEmpty(),
                        isDirectory = cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                    ))
                }
            }
        } ?: throw IOException("Could not read ${directory.name}.")
    }

    override fun open(document: FolderDocument): InputStream =
        resolver.openInputStream(document.uri) ?: throw IOException("Could not open ${document.name}.")

    private companion object {
        val COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
    }
}
