package io.github.molnarandris.margin.ui.start

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StartScreen(
    autoLaunchPicker: Boolean,
    onPdfPicked: (Uri) -> Unit,
    onPdfCreated: (Uri) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    var hasAutoLaunched by rememberSaveable { mutableStateOf(false) }
    val createNewPdf = rememberNewPdfLauncher(onPdfCreated)

    val picker = rememberLauncherForActivityResult(
        contract = OpenPdfInPapers
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Not all providers support persisting the grant. The file still opens, but
                // Margin can't reopen it automatically on the next launch.
            }
            onPdfPicked(uri)
        }
    }

    // Opened on launch / after closing a document. Only once per visit: cancelling the
    // picker leaves this screen with its button instead of reopening the picker.
    LaunchedEffect(autoLaunchPicker) {
        if (autoLaunchPicker && !hasAutoLaunched) {
            hasAutoLaunched = true
            picker.launch(arrayOf("application/pdf"))
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Margin") },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                Icons.Default.UploadFile,
                contentDescription = null,
                modifier = Modifier.size(64.dp)
            )
            Spacer(Modifier.height(16.dp))
            Text("Open a PDF to start annotating, or start a new one")
            Spacer(Modifier.height(24.dp))
            Button(onClick = { picker.launch(arrayOf("application/pdf")) }) {
                Text("Pick a PDF")
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = createNewPdf) {
                Text("New PDF")
            }
        }
    }
}

/** Document picker that starts in Documents/Papers on primary storage. */
private object OpenPdfInPapers : ActivityResultContracts.OpenDocument() {
    private val initialUri: Uri = DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents", "primary:Documents/Papers"
    )

    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
}
