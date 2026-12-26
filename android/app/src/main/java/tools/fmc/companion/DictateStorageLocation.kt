package tools.fmc.companion

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract as Docs
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal class AndroidDictateDocuments(context: Context) : DictateDocuments {
    private val resolver = context.contentResolver

    override fun permit(tree: String): String {
        val uri = Uri.parse(tree)
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        return displayName(directory(uri))
    }

    override fun entries(tree: String): List<DictateDocument> {
        val uri = Uri.parse(tree)
        val children = Docs.buildChildDocumentsUriUsingTree(uri, Docs.getTreeDocumentId(uri))
        return resolver.query(children, arrayOf(Docs.Document.COLUMN_DOCUMENT_ID, Docs.Document.COLUMN_DISPLAY_NAME,
            Docs.Document.COLUMN_LAST_MODIFIED, Docs.Document.COLUMN_MIME_TYPE), null, null, null).use { cursor ->
            checkNotNull(cursor)
            buildList { while (cursor.moveToNext()) {
                if (cursor.getString(3) != Docs.Document.MIME_TYPE_DIR) add(DictateDocument(
                    Docs.buildDocumentUriUsingTree(uri, cursor.getString(0)).toString(), cursor.getString(1), cursor.getLong(2)))
            } }
        }
    }

    override fun children(tree: String): Set<String> = list(Uri.parse(tree)).values.toSet()

    override fun create(tree: String, name: String): String =
        checkNotNull(Docs.createDocument(resolver, directory(Uri.parse(tree)), "text/markdown", name)).toString()

    override fun read(tree: String, document: String): ByteArray? {
        val doc = Uri.parse(document)
        if (Docs.getDocumentId(doc) !in list(Uri.parse(tree))) return null
        return checkNotNull(resolver.openInputStream(doc)).use { it.readBytes() }
    }

    override fun write(document: String, bytes: ByteArray) {
        checkNotNull(resolver.openOutputStream(Uri.parse(document), "rwt")).use { it.write(bytes) }
    }

    override fun delete(document: String) {
        check(Docs.deleteDocument(resolver, Uri.parse(document)))
    }

    private fun directory(tree: Uri) = Docs.buildDocumentUriUsingTree(tree, Docs.getTreeDocumentId(tree))

    private fun displayName(document: Uri): String =
        resolver.query(document, arrayOf(Docs.Document.COLUMN_DISPLAY_NAME), null, null, null).use {
            check(it != null && it.moveToFirst())
            it.getString(0)
        }

    private fun list(tree: Uri): Map<String, String> {
        val uri = Docs.buildChildDocumentsUriUsingTree(tree, Docs.getTreeDocumentId(tree))
        return resolver.query(uri, arrayOf(Docs.Document.COLUMN_DOCUMENT_ID, Docs.Document.COLUMN_DISPLAY_NAME),
            null, null, null).use {
            checkNotNull(it)
            buildMap { while (it.moveToNext()) put(it.getString(0), it.getString(1)) }
        }
    }

}

@Composable
internal fun DocumentFolderSection(pkg: String) {
    var folder by remember(pkg) { mutableStateOf(documentFolderName(pkg)) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) folder = selectDocumentFolder(pkg, uri.toString())
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.doc_folder), Modifier.weight(1f), fontWeight = FontWeight.Medium)
        Text(folder ?: stringResource(R.string.doc_no_folder), color = Fmc.secondary)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PrimaryButton(stringResource(R.string.doc_choose_folder)) { picker.launch(null) }
        Text(
            stringResource(R.string.doc_folder_disclosure),
            style = MaterialTheme.typography.bodySmall,
            color = Fmc.secondary,
        )
    }
}
