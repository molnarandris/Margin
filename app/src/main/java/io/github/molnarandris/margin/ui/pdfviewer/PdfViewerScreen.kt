package io.github.molnarandris.margin.ui.pdfviewer

import io.github.molnarandris.margin.ui.start.rememberNewPdfLauncher
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.molnarandris.margin.data.PreferencesRepository
import io.github.molnarandris.margin.ui.common.EditMetadataDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

private data class JumpOrigin(val pageIndex: Int, val highlightX: Float, val highlightY: Float)

@Composable
fun PdfViewerScreen(
    uri: Uri,
    onOpenPdf: (Uri) -> Unit,
    onCloseDocument: () -> Unit,
    viewModel: PdfViewerViewModel = viewModel(),
) {
    LaunchedEffect(uri) { viewModel.loadPdf(uri) }
    val createNewPdf = rememberNewPdfLauncher(onOpenPdf)

    val uiState by viewModel.uiState.collectAsState()
    val searchState by viewModel.searchState.collectAsState()
    val inkStrokes by viewModel.inkStrokes.collectAsState()
    val highlights by viewModel.highlights.collectAsState()
    val imageAnnotations by viewModel.imageAnnotations.collectAsState()
    val inkClipboard by viewModel.inkClipboard.collectAsState()
    val penColor by viewModel.penColor.collectAsState()
    val penThickness by viewModel.penThickness.collectAsState()
    val canUndo by viewModel.canUndo.collectAsState()
    val canRedo by viewModel.canRedo.collectAsState()
    val pendingScrollToPage by viewModel.pendingScrollToPage.collectAsState()
    val outline by viewModel.outline.collectAsState()
    val meta by viewModel.documentMeta.collectAsState()
    val snackbarMessage by viewModel.snackbarMessage.collectAsState()
    val scribbleEvent by viewModel.scribbleEvent.collectAsState()
    val saveAsRequest by viewModel.saveAsRequest.collectAsState()

    val context = LocalContext.current
    val view = LocalView.current
    val outerScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val clipboardManager = LocalClipboardManager.current
    val prefs = remember { PreferencesRepository(context.applicationContext) }
    val keepScreenOn by prefs.keepScreenOn.collectAsState(initial = false)

    var currentPage by remember { mutableStateOf(viewModel.firstVisiblePageIndex) }
    var topBarVisible by remember { mutableStateOf(true) }
    var showPageOverview by remember { mutableStateOf(false) }
    var isOutlineVisible by remember { mutableStateOf(false) }
    var collapsed by remember { mutableStateOf(emptySet<Int>()) }
    var tocContextMenuIndex by remember { mutableStateOf<Int?>(null) }
    var tocRenameIndex by remember { mutableStateOf<Int?>(null) }
    var tocDeleteIndex by remember { mutableStateOf<Int?>(null) }
    var addTocPage by remember { mutableStateOf<Int?>(null) }
    var isSearchVisible by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    val searchFocusRequester = remember { FocusRequester() }
    var isEditDialogVisible by remember { mutableStateOf(false) }
    var noteDialogTarget by remember { mutableStateOf<Pair<Int, PdfHighlight>?>(null) }
    var noteDialogText by remember { mutableStateOf("") }
    var imageSelection by remember { mutableStateOf<ImageAnnotationSelection?>(null) }
    var cameraImageUri by remember { mutableStateOf<Uri?>(null) }

    BackHandler(enabled = showPageOverview) { showPageOverview = false }

    // Save when the app leaves the foreground, so nothing is lost if the process is killed.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) viewModel.flush() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val photoUri = cameraImageUri
        if (!success || photoUri == null) return@rememberLauncherForActivityResult
        outerScope.launch {
            val bitmap = withContext(Dispatchers.IO) { decodeScaled(context, photoUri, maxDim = 2048) } ?: return@launch
            val annot = viewModel.insertImageAnnotation(bitmap, currentPage)
            imageSelection = ImageAnnotationSelection(currentPage, annot)
        }
    }

    val createDocumentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { picked -> viewModel.onSaveAsUriPicked(picked) }

    LaunchedEffect(saveAsRequest) {
        val request = saveAsRequest ?: return@LaunchedEffect
        snackbarHostState.showSnackbar("This file can't be modified — choose where to save your copy")
        createDocumentLauncher.launch("${request.suggestedName}.pdf")
    }

    LaunchedEffect(snackbarMessage) {
        val msg = snackbarMessage ?: return@LaunchedEffect
        viewModel.clearSnackbarMessage()
        snackbarHostState.showSnackbar(msg)
    }

    LaunchedEffect(scribbleEvent) {
        val event = scribbleEvent ?: return@LaunchedEffect
        val dismiss = launch { delay(3000); snackbarHostState.currentSnackbarData?.dismiss() }
        val result = snackbarHostState.showSnackbar(
            message = "Erased ${event.erasedCount} stroke${if (event.erasedCount == 1) "" else "s"}",
            actionLabel = "Undo & report",
            duration = SnackbarDuration.Indefinite,
        )
        dismiss.cancel()
        if (result == SnackbarResult.ActionPerformed) viewModel.undoScribbleAndReport(event)
        else viewModel.clearScribbleEvent()
    }

    LaunchedEffect(searchQuery) { viewModel.search(searchQuery) }
    LaunchedEffect(isSearchVisible) {
        if (isSearchVisible) { searchFocusRequester.requestFocus(); keyboardController?.show() }
    }

    LaunchedEffect(pendingScrollToPage, uiState) {
        val target = pendingScrollToPage
        val ready = uiState as? PdfViewerUiState.Ready ?: return@LaunchedEffect
        if (target >= 0) {
            currentPage = target.coerceIn(0, (ready.pages.size - 1).coerceAtLeast(0))
            viewModel.clearPendingScroll()
        }
    }
    LaunchedEffect(currentPage) {
        imageSelection = null
        viewModel.onVisiblePageChanged(currentPage)
    }

    val tocBreadcrumb = remember(outline, currentPage) { breadcrumbFor(outline, currentPage) }

    // ── Dialogs ──────────────────────────────────────────────────────────────

    if (isEditDialogVisible) {
        EditMetadataDialog(
            title = meta.title,
            authors = meta.authors,
            createdAt = meta.createdAt,
            fileUri = uri,
            onSave = { t, a -> viewModel.setMetadata(t, a); isEditDialogVisible = false },
            onDismiss = { isEditDialogVisible = false }
        )
    }

    noteDialogTarget?.let { (pageIdx, target) ->
        AlertDialog(
            onDismissRequest = { noteDialogTarget = null },
            title = { Text("Annotation") },
            text = {
                OutlinedTextField(
                    value = noteDialogText,
                    onValueChange = { noteDialogText = it },
                    label = { Text("Note") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setHighlightNote(pageIdx, target, noteDialogText)
                    noteDialogTarget = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { noteDialogTarget = null }) { Text("Cancel") } }
        )
    }

    val deleteWithUndo: (List<OutlineItem>, List<OutlineItem>) -> Unit = { newList, snapshot ->
        viewModel.updateOutline(newList)
        tocDeleteIndex = null
        outerScope.launch {
            val dismissJob = launch { delay(3000); snackbarHostState.currentSnackbarData?.dismiss() }
            val result = snackbarHostState.showSnackbar("TOC entry removed", actionLabel = "Undo")
            dismissJob.cancel()
            if (result == SnackbarResult.ActionPerformed) viewModel.updateOutline(snapshot)
        }
    }

    if (isOutlineVisible) {
        OutlinePanel(
            outline = outline,
            collapsed = collapsed,
            tocContextMenuIndex = tocContextMenuIndex,
            currentPage = currentPage,
            onDismiss = { isOutlineVisible = false; tocContextMenuIndex = null },
            onCollapsedChange = { collapsed = it },
            onContextMenuChange = { tocContextMenuIndex = it },
            onNavigate = { page -> viewModel.recordPageJump(currentPage, page); currentPage = page },
            onUpdateOutline = { viewModel.updateOutline(it) },
            onRenameClick = { idx, _ -> tocRenameIndex = idx; tocContextMenuIndex = null },
            onDeleteClick = { idx -> tocDeleteIndex = idx; tocContextMenuIndex = null },
            onDeleteWithUndo = deleteWithUndo,
        )
    }
    tocRenameIndex?.let { idx ->
        TocRenameDialog(idx, outline[idx].title, outline, { viewModel.updateOutline(it) }, { tocRenameIndex = null })
    }
    tocDeleteIndex?.let { idx ->
        TocDeleteDialog(idx, outline, deleteWithUndo, { tocDeleteIndex = null })
    }
    addTocPage?.let { p ->
        AddTocDialog(p, outline, { viewModel.updateOutline(it) }, { addTocPage = null })
    }

    // ── Layout ───────────────────────────────────────────────────────────────

    val totalPages = (uiState as? PdfViewerUiState.Ready)?.pages?.size ?: 0
    Scaffold(
        containerColor = Color(0xFFE0E0E0),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            if (topBarVisible && !showPageOverview) {
                PdfViewerBottomBar(
                    breadcrumb = tocBreadcrumb,
                    currentPage = currentPage,
                    totalPages = totalPages,
                    outline = outline,
                    onOpenOutline = { isOutlineVisible = true },
                    onLongClickPageNumber = { showPageOverview = true }
                )
            }
        },
        topBar = {
            if (topBarVisible && !showPageOverview) {
                PdfViewerTopBar(
                    isSearchVisible = isSearchVisible,
                    searchQuery = searchQuery,
                    searchFocusRequester = searchFocusRequester,
                    searchState = searchState,
                    pdfTitle = meta.title,
                    pdfAuthors = meta.authors,
                    totalPages = totalPages,
                    currentPage = currentPage,
                    canUndo = canUndo,
                    canRedo = canRedo,
                    penThickness = penThickness,
                    penColor = penColor,
                    onSearchQueryChange = { searchQuery = it },
                    onPrevMatch = { viewModel.prevMatch() },
                    onNextMatch = { viewModel.nextMatch() },
                    onCloseSearch = { isSearchVisible = false; searchQuery = ""; viewModel.clearSearch() },
                    onOpenSearch = { isSearchVisible = true },
                    onUndo = { viewModel.undo() },
                    onRedo = { viewModel.redo() },
                    onPenThicknessChange = { viewModel.setPenThickness(it) },
                    onPenColorChange = { viewModel.setPenColor(it) },
                    onEditMetadata = { isEditDialogVisible = true },
                    onInsertPhoto = {
                        val photoFile = File(context.cacheDir, "photos/camera_${System.currentTimeMillis()}.jpg")
                            .also { it.parentFile?.mkdirs() }
                        val photoUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photoFile)
                        cameraImageUri = photoUri
                        takePicture.launch(photoUri)
                    },
                    onCloseDocument = { viewModel.closeDocument(); onCloseDocument() },
                    onNewPdf = createNewPdf,
                )
            }
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize()) {
            when (val state = uiState) {
                is PdfViewerUiState.Loading -> Box(
                    Modifier.fillMaxSize().padding(innerPadding), contentAlignment = Alignment.Center
                ) { CircularProgressIndicator() }

                is PdfViewerUiState.Error -> Box(
                    Modifier.fillMaxSize().padding(innerPadding), contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Couldn't open this PDF: ${state.message}")
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = onCloseDocument) { Text("Open another") }
                    }
                }

                is PdfViewerUiState.CorruptedWithBackup -> Box(
                    Modifier.fillMaxSize().padding(innerPadding), contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("The PDF file is corrupted.")
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = { viewModel.restoreFromBackup(state.backupFile, state.uri) }) {
                            Text("Restore last saved version")
                        }
                    }
                }

                is PdfViewerUiState.Ready -> PageViewport(
                    pages = state.pages,
                    currentPage = currentPage,
                    onCurrentPageChange = { currentPage = it },
                    topBarVisible = topBarVisible,
                    innerPadding = innerPadding,
                    searchState = searchState,
                    viewModel = viewModel,
                    buildPageState = { index, page, destination ->
                        PdfPageState(
                            page = page,
                            index = index,
                            inkStrokes = inkStrokes[index].orEmpty(),
                            highlights = highlights[index].orEmpty(),
                            imageAnnotations = imageAnnotations[index].orEmpty(),
                            imageSelection = imageSelection?.takeIf { it.pageIndex == index },
                            penColor = penColor,
                            penThickness = penThickness,
                            inkClipboard = inkClipboard,
                            searchState = searchState,
                            destinationHighlight = destination,
                        )
                    },
                    buildPageActions = { index, onLink, onDraggingHandle ->
                        PdfPageActions(
                            onBarsVisibleToggle = { topBarVisible = !topBarVisible },
                            onIsDraggingHandleChanged = onDraggingHandle,
                            onLinkTap = onLink,
                            onAddHighlight = { viewModel.addHighlight(index, it) },
                            onDeleteHighlight = { viewModel.deleteHighlight(index, it) },
                            onEditHighlightNote = { h -> noteDialogTarget = index to h; noteDialogText = h.note ?: "" },
                            onCopyText = { clipboardManager.setText(AnnotatedString(it)) },
                            onCommitStroke = { pts, times, mmPerPt -> viewModel.commitStroke(index, pts, times, mmPerPt) },
                            onBeginErase = { viewModel.beginErase(index) },
                            onEraseAlong = { path, r -> viewModel.eraseAlong(index, path, r) },
                            onEndErase = { viewModel.endErase(index) },
                            onAddStraightLine = { a, b -> viewModel.addStraightLine(index, a, b) },
                            onReplaceStraightLine = { id, a, b -> viewModel.replaceStraightLine(index, id, a, b) },
                            onEraseStrokes = { viewModel.eraseInkStrokes(index, it) },
                            onMoveStrokes = { s, dx, dy -> viewModel.moveInkStrokes(index, s, dx, dy) },
                            onRestyleStrokes = { s, c, t -> viewModel.restyleInkStrokes(index, s, c, t) },
                            onCopyStrokes = { viewModel.copyInkStrokes(it) },
                            onPasteStrokes = { viewModel.pasteInkStrokes(index, it) },
                            onReportMissedScribble = { s, mmPerPt -> viewModel.reportMissedScribble(index, s, mmPerPt) },
                            onCreateNotePage = { rect, quote -> viewModel.createNotePage(index, rect, quote) },
                            onCopyPageRegion = { rect ->
                                outerScope.launch { copyRegionToClipboard(context, viewModel, index, state.pages[index], rect) }
                            },
                            onAddPageToToc = { addTocPage = index },
                            onInsertPageBefore = { viewModel.insertPage(index) },
                            onInsertPageAfter = { viewModel.insertPage(index + 1) },
                            onRemoveNoteLink = { viewModel.removeNoteLink(index, it) },
                            onRemoveNotePage = { viewModel.removeNotePage(index, it) },
                            onImageSelectionChanged = { imageSelection = it },
                            onCommitImage = { orig, updated -> viewModel.moveImageAnnotation(index, orig, updated) },
                            onDeleteImage = { viewModel.deleteImageAnnotation(index, it) },
                        )
                    },
                )
            }

            val ready = uiState as? PdfViewerUiState.Ready
            if (showPageOverview && ready != null) {
                PageOverviewScreen(
                    pages = ready.pages,
                    inkStrokes = inkStrokes,
                    bitmapCache = viewModel.bitmapCache,
                    initialPage = currentPage,
                    onClose = { showPageOverview = false },
                    onNavigateToPage = { page -> currentPage = page; showPageOverview = false },
                    onDeletePages = { toDelete ->
                        val remaining = (0 until ready.pages.size).filter { it !in toDelete }
                        if (remaining.isNotEmpty()) {
                            val keep = remaining.firstOrNull { it >= currentPage } ?: remaining.last()
                            currentPage = remaining.indexOf(keep)
                        }
                        viewModel.deletePages(toDelete)
                        showPageOverview = false
                    }
                )
            }
        }
    }
}

/**
 * The single-page viewport: pinch-zoom, pan, and horizontal swipes between pages.
 * Stylus input never pans; it always goes to the page.
 */
@Composable
private fun PageViewport(
    pages: List<PdfPage>,
    currentPage: Int,
    onCurrentPageChange: (Int) -> Unit,
    topBarVisible: Boolean,
    innerPadding: androidx.compose.foundation.layout.PaddingValues,
    searchState: SearchState,
    viewModel: PdfViewerViewModel,
    buildPageState: (Int, PdfPage, DestinationHighlight?) -> PdfPageState,
    buildPageActions: (index: Int, onLink: (LinkTarget, RectF) -> Unit, onDraggingHandle: (Boolean) -> Unit) -> PdfPageActions,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val coroutineScope = rememberCoroutineScope()
    var scale by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    var viewportHeightPx by remember { mutableFloatStateOf(0f) }
    var destinationHighlight by remember { mutableStateOf<DestinationHighlight?>(null) }
    var jumpOrigin by remember { mutableStateOf<JumpOrigin?>(null) }
    var isDraggingHandle by remember { mutableStateOf(false) }
    var showLastPageToast by remember { mutableStateOf(false) }
    var toastJob by remember { mutableStateOf<Job?>(null) }
    val pagesRef = rememberUpdatedState(pages)
    val currentPageRef = rememberUpdatedState(currentPage)
    val gestureZonePx = with(density) { 32.dp.toPx() }
    val screenWidthPx = with(density) { LocalConfiguration.current.screenWidthDp.dp.toPx() }
    val marginPx = with(density) { 8.dp.toPx() }

    fun resetView() { scale = 1f; offsetX = 0f; offsetY = 0f }

    BackHandler(enabled = jumpOrigin != null) {
        val origin = jumpOrigin!!
        jumpOrigin = null
        resetView()
        onCurrentPageChange(origin.pageIndex)
        coroutineScope.launch {
            destinationHighlight = DestinationHighlight(origin.pageIndex, origin.highlightX, origin.highlightY)
            delay(500)
            destinationHighlight = null
        }
    }

    LaunchedEffect(searchState.currentIndex) {
        val match = searchState.matches.getOrNull(searchState.currentIndex) ?: return@LaunchedEffect
        resetView()
        onCurrentPageChange(match.pageIndex)
    }

    fun maxOffsetY(pg: PdfPage, s: Float) =
        (((screenWidthPx * s - 2 * marginPx) * pg.nativeHeight / pg.nativeWidth - viewportHeightPx) / 2f).coerceAtLeast(0f)
    fun maxOffsetX(s: Float) = marginPx + screenWidthPx * (s - 1f) / 2f

    val onLinkTap: (LinkTarget, RectF) -> Unit = { target, bounds ->
        when (target) {
            is LinkTarget.Url -> context.startActivity(Intent(Intent.ACTION_VIEW, target.uri))
            is LinkTarget.Goto -> coroutineScope.launch {
                viewModel.recordPageJump(currentPageRef.value, target.pageNumber)
                jumpOrigin = JumpOrigin(currentPageRef.value, bounds.centerX(), bounds.centerY())
                resetView()
                onCurrentPageChange(target.pageNumber)
                if (!target.x.isNaN() && !target.y.isNaN()) {
                    destinationHighlight = DestinationHighlight(target.pageNumber, target.x, target.y)
                    delay(700)
                    destinationHighlight = null
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .let { if (topBarVisible) it.padding(innerPadding) else it }
            .background(Color(0xFFE0E0E0))
            .onSizeChanged { viewportHeightPx = it.height.toFloat() }
            .pointerInput(screenWidthPx, marginPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val fromLeftEdge = down.position.x < gestureZonePx
                    var wasMultiTouch = false
                    var everMultiTouch = false
                    var axis = 0            // 0 undecided, 1 horizontal, -1 vertical
                    var accum = androidx.compose.ui.geometry.Offset.Zero
                    var totalDx = 0f
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pg = pagesRef.value.getOrNull(currentPageRef.value)
                        val fingers = event.changes.filter { it.pressed && it.type != PointerType.Stylus && it.type != PointerType.Eraser }
                        if (fingers.size >= 2) {
                            if (wasMultiTouch) {
                                val zoomChange = event.calculateZoom()
                                val pan = event.calculatePan()
                                val span = (fingers[0].position - fingers[1].position).getDistance()
                                val pinching = span >= 250f || span * abs(zoomChange - 1f) > 8f
                                if (pinching && pg != null) {
                                    val centroid = event.calculateCentroid(useCurrent = false)
                                    val minScale = if (viewportHeightPx > 0f)
                                        (viewportHeightPx * pg.nativeWidth / (screenWidthPx * pg.nativeHeight)).coerceAtMost(1f) else 1f
                                    val newScale = (scale * zoomChange).coerceIn(minScale, 5f)
                                    val actualZoom = newScale / scale
                                    val contentLeft = screenWidthPx * (1f - scale) / 2f + offsetX
                                    val newContentLeft = centroid.x * (1f - actualZoom) + contentLeft * actualZoom + pan.x
                                    val rawOffsetX = newContentLeft - screenWidthPx * (1f - newScale) / 2f
                                    scale = newScale
                                    offsetX = if (newScale > 1f) rawOffsetX.coerceIn(-maxOffsetX(newScale), maxOffsetX(newScale)) else 0f
                                    offsetY = (offsetY - pan.y).coerceIn(-maxOffsetY(pg, newScale), maxOffsetY(pg, newScale))
                                } else if (pg != null) {
                                    offsetX = if (scale > 1f) (offsetX + pan.x).coerceIn(-maxOffsetX(scale), maxOffsetX(scale)) else 0f
                                    offsetY = (offsetY - pan.y).coerceIn(-maxOffsetY(pg, scale), maxOffsetY(pg, scale))
                                }
                            }
                            wasMultiTouch = true
                            everMultiTouch = true
                            axis = 0
                            fingers.forEach { it.consume() }
                        } else if (!everMultiTouch && !isDraggingHandle) {
                            val change = fingers.firstOrNull()
                            if (change != null && !change.isConsumed) {
                                val d = change.position - change.previousPosition
                                if (axis == 0) {
                                    accum += d
                                    if (accum.getDistanceSquared() > 64f) axis = if (abs(accum.x) > abs(accum.y)) 1 else -1
                                }
                                if (scale > 1f && axis == 1) {
                                    offsetX = (offsetX + d.x).coerceIn(-maxOffsetX(scale), maxOffsetX(scale))
                                    change.consume()
                                } else if (axis == -1 && pg != null && maxOffsetY(pg, scale) > 0f) {
                                    offsetY = (offsetY - d.y).coerceIn(-maxOffsetY(pg, scale), maxOffsetY(pg, scale))
                                    change.consume()
                                } else if (axis == 1 && scale <= 1f && !fromLeftEdge) {
                                    totalDx += d.x
                                    change.consume()
                                }
                            }
                        } else {
                            wasMultiTouch = false
                        }
                    } while (event.changes.any { it.pressed })

                    // Horizontal swipe at fit-width changes page
                    if (axis == 1 && scale <= 1f && !fromLeftEdge) {
                        val threshold = 60.dp.toPx()
                        val n = pagesRef.value.size
                        val cur = currentPageRef.value
                        if (totalDx < -threshold) {
                            if (cur < n - 1) {
                                onCurrentPageChange(cur + 1)
                                offsetY = pagesRef.value.getOrNull(cur + 1)?.let { -maxOffsetY(it, scale) } ?: 0f
                                toastJob?.cancel(); showLastPageToast = false
                            } else if (showLastPageToast) {
                                toastJob?.cancel(); showLastPageToast = false
                                viewModel.insertPage(cur + 1)
                            } else {
                                showLastPageToast = true
                                toastJob?.cancel()
                                toastJob = coroutineScope.launch { delay(1500); showLastPageToast = false }
                            }
                        } else if (totalDx > threshold && cur > 0) {
                            onCurrentPageChange(cur - 1)
                            offsetY = pagesRef.value.getOrNull(cur - 1)?.let { maxOffsetY(it, scale) } ?: 0f
                        }
                    }
                }
            }
    ) {
        val page = pages.getOrNull(currentPage) ?: return@Box
        val contentWidthDp = with(density) { (screenWidthPx * scale).toDp() }
        val pageHeightDp = with(density) { (screenWidthPx * scale * page.nativeHeight / page.nativeWidth).toDp() }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Card(
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                shape = RectangleShape,
                colors = CardDefaults.cardColors(containerColor = Color.White),
                modifier = Modifier
                    .requiredWidth(contentWidthDp)
                    .requiredHeight(pageHeightDp)
                    .offset { IntOffset(offsetX.roundToInt(), -offsetY.roundToInt()) }
            ) {
                key(currentPage) {
                    PdfPageBase(page = page, pageIndex = currentPage, cache = viewModel.bitmapCache, modifier = Modifier.fillMaxSize()) {
                        PdfAnnotationLayer(
                            state = buildPageState(currentPage, page, destinationHighlight),
                            actions = buildPageActions(currentPage, onLinkTap) { isDraggingHandle = it },
                            modifier = Modifier.matchParentSize(),
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = showLastPageToast,
                enter = fadeIn(), exit = fadeOut(),
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 80.dp)
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.inverseSurface,
                    modifier = Modifier.padding(horizontal = 16.dp)
                ) {
                    Text(
                        text = "Last page. Swipe again to add a new one.",
                        color = MaterialTheme.colorScheme.inverseOnSurface,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }
        }
    }
}

private fun breadcrumbFor(outline: List<OutlineItem>, currentPage: Int): List<String> {
    if (outline.isEmpty()) return emptyList()
    val activeByLevel = sortedMapOf<Int, String>()
    for (item in outline) {
        if (item.pageIndex > currentPage) break
        activeByLevel[item.level] = item.title
        activeByLevel.keys.filter { it > item.level }.forEach { activeByLevel.remove(it) }
    }
    val result = activeByLevel.values.toList()
    val topLevel = outline.filter { it.level == 0 }
    return if (topLevel.size == 1 && result.size > 1 &&
        outline.any { it.level > 0 && it.pageIndex == topLevel[0].pageIndex }) result.drop(1) else result
}

private fun decodeScaled(context: Context, uri: Uri, maxDim: Int): Bitmap? = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDim) sample *= 2
    context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
    }
} catch (e: Exception) { null }

/** Renders a page region at print-like resolution and puts it on the clipboard as a PNG. */
private suspend fun copyRegionToClipboard(context: Context, viewModel: PdfViewerViewModel, index: Int, page: PdfPage, rectPR: RectF) {
    val pxPerPt = 3f
    val norm = RectF(rectPR.left / page.nativeWidth, rectPR.top / page.nativeHeight,
        rectPR.right / page.nativeWidth, rectPR.bottom / page.nativeHeight)
    val bmp = viewModel.bitmapCache.region(index, norm,
        (rectPR.width() * pxPerPt).roundToInt().coerceAtLeast(1),
        (rectPR.height() * pxPerPt).roundToInt().coerceAtLeast(1)) ?: return
    withContext(Dispatchers.IO) {
        val file = File(context.cacheDir, "copy_region.png")
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val clip = ClipData.newUri(context.contentResolver, "PDF region", uri)
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
    }
}

@Composable
private fun BreadcrumbText(items: List<String>, modifier: Modifier = Modifier) {
    val style = MaterialTheme.typography.labelSmall
    val separator = " › "
    SubcomposeLayout(modifier) { constraints ->
        val maxWidth = constraints.maxWidth
        val sepWidth = subcompose("sep") { Text(separator, style = style, maxLines = 1) }[0].measure(Constraints()).width
        val available = (maxWidth - (items.size - 1).coerceAtLeast(0) * sepWidth).coerceAtLeast(0)
        val natural = items.mapIndexed { i, text ->
            subcompose("nat_$i") { Text(text, style = style, maxLines = 1, softWrap = false) }[0].measure(Constraints()).width
        }
        val ellipsisWidth = subcompose("ellipsis") { Text("…", style = style) }[0].measure(Constraints()).width
        // Shrink from the front until everything fits
        val widths = natural.toIntArray()
        var excess = widths.sum() - available
        for (i in items.indices) {
            if (excess <= 0) break
            val reduce = minOf(excess, (widths[i] - ellipsisWidth).coerceAtLeast(0))
            widths[i] -= reduce
            excess -= reduce
        }
        val itemPlaceables = items.mapIndexed { i, text ->
            subcompose("item_$i") {
                Text(text, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis, softWrap = false)
            }[0].measure(Constraints(maxWidth = widths[i].coerceAtLeast(0)))
        }
        val sepPlaceables = (0 until items.size - 1).map { i ->
            subcompose("sep_$i") { Text(separator, style = style, maxLines = 1) }[0].measure(Constraints())
        }
        val height = maxOf(itemPlaceables.maxOfOrNull { it.height } ?: 0, sepPlaceables.maxOfOrNull { it.height } ?: 0)
        layout(maxWidth, height) {
            var x = 0
            items.indices.forEach { i ->
                itemPlaceables[i].placeRelative(x, (height - itemPlaceables[i].height) / 2)
                x += widths[i]
                if (i < sepPlaceables.size) {
                    sepPlaceables[i].placeRelative(x, (height - sepPlaceables[i].height) / 2)
                    x += sepWidth
                }
            }
        }
    }
}

@Composable
private fun PdfViewerBottomBar(
    breadcrumb: List<String>,
    currentPage: Int,
    totalPages: Int,
    outline: List<OutlineItem>,
    onOpenOutline: () -> Unit,
    onLongClickPageNumber: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFFE0E0E0))
            .windowInsetsPadding(WindowInsets.navigationBars)
            .height(36.dp)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        if (outline.isNotEmpty()) {
            IconButton(onClick = onOpenOutline, modifier = Modifier.size(36.dp)) {
                Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Table of contents")
            }
        }
        BreadcrumbText(
            items = breadcrumb,
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp)
                .pointerInput(Unit) { detectTapGestures(onLongPress = { onOpenOutline() }) }
        )
        if (totalPages > 0) {
            Box(
                modifier = Modifier
                    .pointerInput(Unit) { detectTapGestures(onLongPress = { onLongClickPageNumber() }) }
                    .padding(horizontal = 4.dp, vertical = 8.dp)
            ) {
                Text(text = "${currentPage + 1} / $totalPages", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
