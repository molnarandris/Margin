package io.github.molnarandris.margin.ui.start

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import io.github.molnarandris.margin.data.NewPdfWriter
import io.github.molnarandris.margin.data.PreferencesRepository
import kotlinx.coroutines.launch
import java.time.LocalDateTime

/**
 * Returns a function that asks where to save a new note PDF (named after the current date
 * and time), writes it, and calls [onCreated] with its URI.
 */
@Composable
fun rememberNewPdfLauncher(onCreated: (Uri) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val holder = remember { arrayOfNulls<LocalDateTime>(1) }

    val launcher = rememberLauncherForActivityResult(CreatePdfInDocuments) { uri ->
        val time = holder[0] ?: LocalDateTime.now()
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = runCatching {
                val author = PreferencesRepository(context).getUserName()
                NewPdfWriter.write(context, uri, time, author)
            }
            if (result.isFailure) {
                Toast.makeText(context, "Could not create the PDF", Toast.LENGTH_LONG).show()
                return@launch
            }
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            onCreated(uri)
        }
    }

    return {
        val now = LocalDateTime.now()
        holder[0] = now
        launcher.launch(NewPdfWriter.suggestedFileName(now))
    }
}

/** Save dialog for a new PDF that starts in Documents on primary storage. */
private object CreatePdfInDocuments : ActivityResultContracts.CreateDocument("application/pdf") {
    private val initialUri: Uri = DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents", "primary:Documents"
    )

    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
}
