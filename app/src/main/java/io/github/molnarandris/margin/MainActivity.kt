package io.github.molnarandris.margin

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.runtime.Composable
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import io.github.molnarandris.margin.ui.pdfviewer.PdfViewerScreen
import io.github.molnarandris.margin.ui.settings.SettingsScreen
import io.github.molnarandris.margin.ui.start.StartScreen
import android.net.Uri
import androidx.compose.runtime.LaunchedEffect
import io.github.molnarandris.margin.ui.theme.MarginTheme

class MainActivity : ComponentActivity() {
    var pendingIntent by mutableStateOf<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            navigationBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT,
            ),
        )
        setContent {
            MarginTheme {
                MarginApp(
                    initialIntent = intent,
                    pendingIntent = pendingIntent,
                    onPendingIntentConsumed = { pendingIntent = null }
                )
            }
        }
    }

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

@Composable
fun MarginApp(
    initialIntent: Intent? = null,
    pendingIntent: Intent? = null,
    onPendingIntentConsumed: () -> Unit = {}
) {
    val navController = rememberNavController()

    fun navigateToPdf(uri: Uri) {
        val encodedUri = Uri.encode(uri.toString())
        navController.navigate("pdf_viewer?uri=$encodedUri") {
            popUpTo("start") { inclusive = false }
        }
    }

    val initialUri = initialIntent
        ?.takeIf { it.action == Intent.ACTION_VIEW }
        ?.data
    val startDestination = if (initialUri != null) {
        "pdf_viewer?uri=${Uri.encode(initialUri.toString())}"
    } else {
        "start"
    }

    LaunchedEffect(pendingIntent) {
        val uri = pendingIntent
            ?.takeIf { it.action == Intent.ACTION_VIEW }
            ?.data
        if (uri != null) {
            navigateToPdf(uri)
            onPendingIntentConsumed()
        }
    }

    NavHost(navController = navController, startDestination = startDestination) {
        composable("start") {
            StartScreen(
                onPdfPicked = { uri -> navigateToPdf(uri) },
                onOpenSettings = { navController.navigate("settings") }
            )
        }
        composable("settings") {
            SettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(
            route = "pdf_viewer?uri={uri}",
            arguments = listOf(navArgument("uri") { type = NavType.StringType })
        ) { backStackEntry ->
            val uri = Uri.parse(backStackEntry.arguments?.getString("uri") ?: return@composable)
            PdfViewerScreen(uri = uri)
        }
    }
}
