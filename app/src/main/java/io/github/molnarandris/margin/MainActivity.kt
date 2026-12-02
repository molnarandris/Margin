package io.github.molnarandris.margin

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import io.github.molnarandris.margin.data.PreferencesRepository
import io.github.molnarandris.margin.ui.pdfviewer.PdfViewerScreen
import io.github.molnarandris.margin.ui.settings.SettingsScreen
import io.github.molnarandris.margin.ui.start.StartScreen
import io.github.molnarandris.margin.ui.theme.MarginTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var pendingIntent by mutableStateOf<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        val launchIntent = intent
        setContent {
            MarginTheme {
                MarginApp(
                    launchIntent = launchIntent,
                    pendingIntent = pendingIntent,
                    onPendingIntentConsumed = { pendingIntent = null },
                )
            }
        }
    }

    // launchMode=singleTask: an "Open with" while Margin is running (even with the file
    // picker on top) clears the task down to this activity and arrives here.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        pendingIntent = intent
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}

private const val START_ROUTE = "start?pick={pick}"
private const val VIEWER_ROUTE = "pdf_viewer?uri={uri}"

private fun viewerRoute(uri: Uri) = "pdf_viewer?uri=${Uri.encode(uri.toString())}"
private fun startRoute(pick: Boolean) = "start?pick=$pick"

private fun Intent.viewUri(): Uri? = takeIf { it.action == Intent.ACTION_VIEW }?.data

@Composable
fun MarginApp(
    launchIntent: Intent?,
    pendingIntent: Intent?,
    onPendingIntentConsumed: () -> Unit,
) {
    val context = LocalContext.current
    val navController = rememberNavController()

    // Decide where to start: an "Open with" URI, else the last opened PDF if it is still
    // there, else the start screen with the file picker.
    val startDestination by produceState<String?>(initialValue = null) {
        val viewUri = launchIntent?.viewUri()
        value = when {
            viewUri != null -> { tryPersistAccess(context, viewUri); viewerRoute(viewUri) }
            else -> lastOpenedIfAvailable(context)?.let(::viewerRoute) ?: startRoute(pick = true)
        }
    }

    LaunchedEffect(pendingIntent) {
        val uri = pendingIntent?.viewUri() ?: return@LaunchedEffect
        tryPersistAccess(context, uri)
        navController.openPdf(uri)
        onPendingIntentConsumed()
    }

    val start = startDestination ?: return
    NavHost(navController = navController, startDestination = start) {
        composable(
            route = START_ROUTE,
            arguments = listOf(navArgument("pick") { type = NavType.BoolType; defaultValue = false }),
        ) { entry ->
            StartScreen(
                autoLaunchPicker = entry.arguments?.getBoolean("pick") == true,
                onPdfPicked = { navController.openPdf(it) },
                onPdfCreated = { navController.openPdf(it) },
                onOpenSettings = { navController.navigate("settings") },
            )
        }
        composable("settings") {
            SettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(
            route = VIEWER_ROUTE,
            arguments = listOf(navArgument("uri") { type = NavType.StringType }),
        ) { entry ->
            val uri = Uri.parse(entry.arguments?.getString("uri") ?: return@composable)
            PdfViewerScreen(
                uri = uri,
                onOpenPdf = { navController.openPdf(it) },
                onCloseDocument = {
                    navController.navigate(startRoute(pick = true)) {
                        popUpTo(navController.graph.id) { inclusive = true }
                    }
                },
            )
        }
    }
}

/** Shows [uri] as the only document on the back stack. */
private fun NavHostController.openPdf(uri: Uri) {
    navigate(viewerRoute(uri)) {
        popUpTo(graph.id) { inclusive = true }
    }
}

/** Keeps access to [uri] across restarts when the provider allows it (needed to reopen it). */
private fun tryPersistAccess(context: Context, uri: Uri) {
    val rw = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    runCatching { context.contentResolver.takePersistableUriPermission(uri, rw) }
        .recoverCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
}

/** The last opened PDF, if we still have access and it still exists. */
private suspend fun lastOpenedIfAvailable(context: Context): Uri? {
    val uri = PreferencesRepository(context).getLastOpenedUri() ?: return null
    val hasGrant = context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
    if (!hasGrant) return null
    return withContext(Dispatchers.IO) {
        runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false }
            .getOrDefault(false)
    }.takeIf { it }?.let { uri }
}
