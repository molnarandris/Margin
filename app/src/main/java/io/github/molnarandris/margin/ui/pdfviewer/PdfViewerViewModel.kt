package io.github.molnarandris.margin.ui.pdfviewer

import android.app.Application
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.github.molnarandris.margin.data.PdfFileWriter
import io.github.molnarandris.margin.data.PdfWritePermissionException
import io.github.molnarandris.margin.data.PreferencesRepository
import java.io.File

private fun PdfRenderer.Page.extractLinks(): List<PdfLink> {
    val links = mutableListOf<PdfLink>()
    getLinkContents().forEach { links.add(PdfLink(it.bounds, LinkTarget.Url(it.uri))) }
    getGotoLinks().forEach { dest ->
        links.add(PdfLink(dest.bounds, LinkTarget.Goto(dest.destination.pageNumber,
            dest.destination.xCoordinate, dest.destination.yCoordinate, dest.destination.zoom)))
    }
    return links
}

class PdfViewerViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow<PdfViewerUiState>(PdfViewerUiState.Loading)
    val uiState: StateFlow<PdfViewerUiState> = _uiState.asStateFlow()

    private val _documentMeta = MutableStateFlow(DocumentMeta())
    val documentMeta: StateFlow<DocumentMeta> = _documentMeta.asStateFlow()

    private val _searchState = MutableStateFlow(SearchState())
    val searchState: StateFlow<SearchState> = _searchState.asStateFlow()

    private val _outline = MutableStateFlow<List<OutlineItem>>(emptyList())
    val outline: StateFlow<List<OutlineItem>> = _outline.asStateFlow()

    private var nextStrokeId = 0
    private val _completedInkStrokes = MutableStateFlow<Map<Int, List<InkStroke>>>(emptyMap())
    val completedInkStrokes: StateFlow<Map<Int, List<InkStroke>>> = _completedInkStrokes.asStateFlow()

    private var nextImageAnnotationId = 0
    private val _imageAnnotations = MutableStateFlow<Map<Int, List<PdfImageAnnotation>>>(emptyMap())
    val imageAnnotations: StateFlow<Map<Int, List<PdfImageAnnotation>>> = _imageAnnotations.asStateFlow()

    private val _inkClipboard = MutableStateFlow<List<InkStroke>?>(null)
    val inkClipboard: StateFlow<List<InkStroke>?> = _inkClipboard.asStateFlow()

    private val _penColor = MutableStateFlow(StrokeColor.BLACK)
    val penColor: StateFlow<StrokeColor> = _penColor.asStateFlow()

    private val _penThickness = MutableStateFlow(StrokeThickness.MEDIUM)
    val penThickness: StateFlow<StrokeThickness> = _penThickness.asStateFlow()

    private val prefsRepo = PreferencesRepository(application)
    private val pdfFileWriter = PdfFileWriter(application)
    private val pdfEditor = PdfEditor(application, pdfFileWriter)

    init {
        viewModelScope.launch {
            prefsRepo.getPenColor()
                ?.let { name -> StrokeColor.entries.firstOrNull { it.name == name } }
                ?.let { _penColor.value = it }
            prefsRepo.getPenThickness()
                ?.let { name -> StrokeThickness.entries.firstOrNull { it.name == name } }
                ?.let { _penThickness.value = it }
        }
    }

    fun setPenColor(color: StrokeColor) {
        _penColor.value = color
        viewModelScope.launch { prefsRepo.savePenColor(color.name) }
    }

    fun setPenThickness(t: StrokeThickness) {
        _penThickness.value = t
        viewModelScope.launch { prefsRepo.savePenThickness(t.name) }
    }

    private val undoStack = ArrayDeque<UndoableAction>()  // max 10
    private val redoStack = ArrayDeque<UndoableAction>()
    private var isUndoRedoInProgress = false
    private val _canUndo = MutableStateFlow(false)
    private val _canRedo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    private fun pushUndo(action: UndoableAction) {
        if (isUndoRedoInProgress) return
        if (undoStack.size >= 10) undoStack.removeFirst()
        undoStack.addLast(action)
        redoStack.clear()
        _canUndo.value = true
        _canRedo.value = false
    }

    private fun updateUndoRedoState() {
        _canUndo.value = undoStack.isNotEmpty()
        _canRedo.value = redoStack.isNotEmpty()
    }

    fun recordPageJump(fromPage: Int, toPage: Int) {
        pushUndo(UndoableAction.PageJumped(fromPage, toPage))
    }

    private val _tocUndoMessage = MutableStateFlow<String?>(null)
    val tocUndoMessage: StateFlow<String?> = _tocUndoMessage.asStateFlow()
    fun clearTocUndoMessage() { _tocUndoMessage.value = null }

    fun updateOutline(newItems: List<OutlineItem>) {
        val recomputed = newItems.mapIndexed { i, item ->
            item.copy(hasChildren = i + 1 < newItems.size && newItems[i + 1].level > item.level)
        }
        pushUndo(UndoableAction.OutlineChanged(_outline.value, recomputed))
        _outline.value = recomputed
        launchSave { uri ->
            coordinator.withWrite(uri) {
                pdfEditor.writeOutlineToPdf(uri, recomputed)
            }
        }
    }

    private fun findHighlightByBounds(pageIndex: Int, bounds: List<RectF>): PdfHighlight? {
        val state = _uiState.value as? PdfViewerUiState.Ready ?: return null
        return state.pages.getOrNull(pageIndex)?.highlights?.firstOrNull { it.bounds == bounds }
    }

    fun undo() {
        val action = undoStack.removeLastOrNull() ?: return
        redoStack.addLast(action)
        isUndoRedoInProgress = true
        try {
            when (action) {
                is UndoableAction.StrokeAdded ->
                    eraseInkStrokes(action.pageIndex, listOf(action.stroke.id))
                is UndoableAction.StrokesErased ->
                    action.strokes.forEach { addStrokeDirectly(action.pageIndex, it) }
                is UndoableAction.PageJumped ->
                    _pendingScrollToPage.value = action.fromPage
                is UndoableAction.HighlightAdded ->
                    findHighlightByBounds(action.pageIndex, action.bounds)?.let { deleteHighlight(it) }
                is UndoableAction.HighlightDeleted ->
                    addHighlightFromData(action.pageIndex, action.bounds, action.note)
                is UndoableAction.AnnotationEdited ->
                    findHighlightByBounds(action.pageIndex, action.bounds)?.let {
                        setHighlightNote(it, action.oldNote ?: "")
                    }
                is UndoableAction.MetadataChanged ->
                    setMetadata(action.oldTitle, action.oldAuthors, action.oldProjects, action.oldPeople, action.oldArxivId)
                is UndoableAction.StrokesMoved ->
                    moveInkStrokes(action.pageIndex, action.movedStrokes, action.originalStrokes)
                is UndoableAction.ImageAnnotationAdded ->
                    removeImageAnnotationDirectly(action.pageIndex, action.annotation.id)
                is UndoableAction.ImageAnnotationDeleted ->
                    addImageAnnotationDirectly(action.pageIndex, action.annotation)
                is UndoableAction.ImageAnnotationTransformed ->
                    replaceImageAnnotationDirectly(action.pageIndex, action.new, action.old)
                is UndoableAction.OutlineChanged -> {
                    updateOutline(action.oldOutline)
                    _tocUndoMessage.value = "TOC edit undone"
                }
            }
        } finally {
            isUndoRedoInProgress = false
            updateUndoRedoState()
        }
    }

    fun redo() {
        val action = redoStack.removeLastOrNull() ?: return
        undoStack.addLast(action)
        isUndoRedoInProgress = true
        try {
            when (action) {
                is UndoableAction.StrokeAdded ->
                    addStrokeDirectly(action.pageIndex, action.stroke)
                is UndoableAction.StrokesErased ->
                    eraseInkStrokes(action.pageIndex, action.strokes.map { it.id })
                is UndoableAction.PageJumped ->
                    _pendingScrollToPage.value = action.toPage
                is UndoableAction.HighlightAdded ->
                    addHighlightFromData(action.pageIndex, action.bounds, action.note)
                is UndoableAction.HighlightDeleted ->
                    findHighlightByBounds(action.pageIndex, action.bounds)?.let { deleteHighlight(it) }
                is UndoableAction.AnnotationEdited ->
                    findHighlightByBounds(action.pageIndex, action.bounds)?.let {
                        setHighlightNote(it, action.newNote ?: "")
                    }
                is UndoableAction.MetadataChanged ->
                    setMetadata(action.newTitle, action.newAuthors, action.newProjects, action.newPeople, action.newArxivId)
                is UndoableAction.StrokesMoved ->
                    moveInkStrokes(action.pageIndex, action.originalStrokes, action.movedStrokes)
                is UndoableAction.ImageAnnotationAdded ->
                    addImageAnnotationDirectly(action.pageIndex, action.annotation)
                is UndoableAction.ImageAnnotationDeleted ->
                    removeImageAnnotationDirectly(action.pageIndex, action.annotation.id)
                is UndoableAction.ImageAnnotationTransformed ->
                    replaceImageAnnotationDirectly(action.pageIndex, action.old, action.new)
                is UndoableAction.OutlineChanged -> {
                    updateOutline(action.newOutline)
                    _tocUndoMessage.value = "TOC edit redone"
                }
            }
        } finally {
            isUndoRedoInProgress = false
            updateUndoRedoState()
        }
    }

    private val coordinator = PdfFileAccessCoordinator(application.contentResolver)

    sealed class SaveAsOutcome {
        data class Retry(val newUri: Uri) : SaveAsOutcome()
        object AlreadyWritten : SaveAsOutcome()
        object Cancelled : SaveAsOutcome()
    }

    data class SaveAsRequest(val suggestedName: String)

    private val _saveAsRequest = MutableStateFlow<SaveAsRequest?>(null)
    val saveAsRequest: StateFlow<SaveAsRequest?> = _saveAsRequest.asStateFlow()

    private val _saveFailedMessage = MutableStateFlow<String?>(null)
    val saveFailedMessage: StateFlow<String?> = _saveFailedMessage.asStateFlow()
    fun clearSaveFailedMessage() { _saveFailedMessage.value = null }

    private var pendingSaveAsDeferred: CompletableDeferred<Uri?>? = null

    // Handles a write failure caused by lack of write permission on the current docUri:
    // the first failing job prompts the user to pick a new save location; any concurrent
    // failures piggyback on that same prompt instead of showing it multiple times.
    private suspend fun handleWritePermissionFailure(e: PdfWritePermissionException): SaveAsOutcome {
        val inFlight = pendingSaveAsDeferred
        if (inFlight != null) {
            e.doc.close()
            val newUri = inFlight.await()
            return if (newUri != null) SaveAsOutcome.Retry(newUri) else SaveAsOutcome.Cancelled
        }
        val deferred = CompletableDeferred<Uri?>()
        pendingSaveAsDeferred = deferred
        _saveAsRequest.value = SaveAsRequest(suggestedName = loadedFileName.ifBlank { "document" })
        val newUri = deferred.await()
        return if (newUri != null) {
            pdfFileWriter.save(e.doc, newUri)
            e.doc.close()
            docUri = newUri
            loadedFileName = pdfFileWriter.resolveFileName(newUri).removeSuffix(".pdf")
            coordinator.withWrite(newUri) {}
            SaveAsOutcome.AlreadyWritten
        } else {
            e.doc.close()
            SaveAsOutcome.Cancelled
        }
    }

    /** Called by the UI once the user has picked (or cancelled) a Save-As destination. */
    fun onSaveAsUriPicked(uri: Uri?) {
        _saveAsRequest.value = null
        val deferred = pendingSaveAsDeferred
        pendingSaveAsDeferred = null
        if (uri == null) _saveFailedMessage.value = "Couldn't save — pick a location to keep your changes"
        deferred?.complete(uri)
    }

    private fun launchSave(block: suspend CoroutineScope.(uri: Uri) -> Unit): Job =
        coordinator.saveScope.launch {
            val uri = docUri ?: return@launch
            try {
                block(uri)
            } catch (e: PdfWritePermissionException) {
                val outcome = handleWritePermissionFailure(e)
                if (outcome is SaveAsOutcome.Retry) block(outcome.newUri)
            }
        }

    // Pending ink strokes awaiting a batched save (main-thread access only)
    private val pendingInkStrokes = mutableMapOf<Int, MutableList<InkStroke>>() // pageIndex → strokes
    private var strokeSaveJob: Job? = null
    private val STROKE_SAVE_DEBOUNCE_MS = 1000L

    private var pendingDeleteJob: Job? = null
    private var deletedPageSnapshot: Triple<Int, PdfPage, List<InkStroke>>? = null

    private var rerenderJob: Job? = null
    private var currentRenderScale = 2f
    private var docUri: Uri? = null
    private var loadedFileName: String = ""
    private var isNoteDocument = false
    var firstVisiblePageIndex: Int = 0

    private val _pendingScrollToPage = MutableStateFlow(-1)
    val pendingScrollToPage: StateFlow<Int> = _pendingScrollToPage.asStateFlow()
    fun clearPendingScroll() { _pendingScrollToPage.value = -1 }

    fun onVisiblePageChanged(index: Int) {
        firstVisiblePageIndex = index
        val uri = docUri ?: return
        viewModelScope.launch { prefsRepo.saveLastPage(uri, index) }
    }

    fun loadPdf(uri: Uri) {
        rerenderJob?.cancel()
        viewModelScope.launch {
            _uiState.value = PdfViewerUiState.Loading
            val app = getApplication<Application>()
            val fileName = withContext(Dispatchers.IO) {
                app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0).removeSuffix(".pdf") else ""
                    } ?: ""
            }
            loadedFileName = fileName
            val lastPage = prefsRepo.getLastPage(uri) ?: 0
            renderPages(uri, fileName, lastPage)
        }
    }

    fun insertPage(insertBeforeIndex: Int) {
        rerenderJob?.cancel()
        flushPendingInkStrokes()

        // Phase 1: show blank page immediately (no IO)
        val currentState = _uiState.value
        if (currentState is PdfViewerUiState.Ready) {
            val newPages = currentState.pages.toMutableList()

            val refPage = newPages.getOrElse(insertBeforeIndex) { newPages.last() }
            val blankBitmap = Bitmap.createBitmap(
                refPage.bitmap.width, refPage.bitmap.height, Bitmap.Config.ARGB_8888
            ).also { android.graphics.Canvas(it).drawColor(android.graphics.Color.WHITE) }
            val blankPage = PdfPage(
                bitmap = blankBitmap,
                nativeWidth = refPage.nativeWidth,
                nativeHeight = refPage.nativeHeight,
                links = emptyList(),
                words = emptyList(),
                highlights = emptyList(),
                isNotePage = isNoteDocument
            )
            newPages.add(insertBeforeIndex.coerceIn(0, newPages.size), blankPage)
            _uiState.value = currentState.copy(pages = newPages)

            // Shift ink stroke page indices for pages at or after insertion point
            _completedInkStrokes.update { map ->
                map.entries.associate { (pageIndex, strokes) ->
                    if (pageIndex >= insertBeforeIndex) pageIndex + 1 to strokes
                    else pageIndex to strokes
                }
            }

            _pendingScrollToPage.value = insertBeforeIndex

            // Phase 2: save to PDF and silently reopen renderer in background
            launchSave { uri ->
                coordinator.withWrite(uri) {
                    pdfEditor.insertPageInDoc(uri, insertBeforeIndex)
                }
            }

        } else {
            // Fallback: not Ready (Loading/Error) — go through full reload (original behaviour)
            launchSave { uri ->
                coordinator.withWrite(uri) {
                    pdfEditor.insertPageInDoc(uri, insertBeforeIndex)
                }
                withContext(Dispatchers.Main) {
                    _pendingScrollToPage.value = insertBeforeIndex
                    _uiState.value = PdfViewerUiState.Loading
                }
                renderPages(uri, loadedFileName)
            }
        }
    }

    fun deletePage(pageIndex: Int) {
        val currentState = _uiState.value as? PdfViewerUiState.Ready ?: return
        if (pageIndex !in currentState.pages.indices) return

        flushPendingInkStrokes()

        // Save snapshot for potential undo
        val inkStrokes = _completedInkStrokes.value[pageIndex] ?: emptyList()
        deletedPageSnapshot = Triple(pageIndex, currentState.pages[pageIndex], inkStrokes)

        // Phase 1: Optimistic UI removal
        val newPages = currentState.pages.toMutableList().also { it.removeAt(pageIndex) }
        _uiState.value = currentState.copy(pages = newPages)
        _completedInkStrokes.update { map ->
            map.entries
                .filter { it.key != pageIndex }
                .associate { (idx, strokes) ->
                    if (idx > pageIndex) idx - 1 to strokes else idx to strokes
                }
        }
        // Phase 2: Delayed disk write — cancelled if undo is triggered
        pendingDeleteJob = launchSave { uri ->
            delay(1100)
            coordinator.withWrite(uri) {
                pdfEditor.deletePageFromDoc(uri, pageIndex)
            }
            deletedPageSnapshot = null
        }
    }

    fun deletePages(pageIndices: Set<Int>) {
        val currentState = _uiState.value as? PdfViewerUiState.Ready ?: return
        val sorted = pageIndices.filter { it in currentState.pages.indices }.sorted()
        if (sorted.isEmpty()) return

        pendingDeleteJob?.cancel()
        pendingDeleteJob = null
        deletedPageSnapshot = null

        flushPendingInkStrokes()

        val removedSet = sorted.toSet()
        val newPages = currentState.pages.filterIndexed { idx, _ -> idx !in removedSet }
        _uiState.value = currentState.copy(pages = newPages)
        _completedInkStrokes.update { map ->
            buildMap {
                map.forEach { (idx, strokes) ->
                    if (idx !in removedSet)
                        put(idx - sorted.count { it < idx }, strokes)
                }
            }
        }
        launchSave { uri ->
            coordinator.withWrite(uri) {
                pdfEditor.deletePagesFromDoc(uri, sorted)
            }
        }
    }

    fun cancelDelete() {
        pendingDeleteJob?.cancel()
        pendingDeleteJob = null
        val (pageIndex, page, inkStrokes) = deletedPageSnapshot ?: return
        deletedPageSnapshot = null

        val currentState = _uiState.value as? PdfViewerUiState.Ready ?: return
        val newPages = currentState.pages.toMutableList().also {
            it.add(pageIndex.coerceIn(0, it.size), page)
        }
        _uiState.value = currentState.copy(pages = newPages)
        _completedInkStrokes.update { map ->
            val shifted = map.entries.associate { (idx, strokes) ->
                if (idx >= pageIndex) idx + 1 to strokes else idx to strokes
            }.toMutableMap()
            if (inkStrokes.isNotEmpty()) shifted[pageIndex] = inkStrokes
            shifted
        }
        _pendingScrollToPage.value = pageIndex
    }

    fun updateRenderScale(displayScale: Float, visibleIndices: List<Int>) {
        val targetScale = (displayScale * 2f).coerceIn(2f, 8f)
        if (kotlin.math.abs(targetScale - currentRenderScale) < 0.5f) return
        rerenderJob?.cancel()
        rerenderJob = viewModelScope.launch {
            val state = _uiState.value as? PdfViewerUiState.Ready ?: return@launch
            val newPages = state.pages.toMutableList()
            withContext(Dispatchers.IO) {
                coordinator.withRenderer { r ->
                    currentRenderScale = targetScale
                    for (index in visibleIndices) {
                        if (index !in newPages.indices) continue
                        r.openPage(index).use { page ->
                            val bitmap = Bitmap.createBitmap(
                                (page.width * targetScale).toInt(),
                                (page.height * targetScale).toInt(),
                                Bitmap.Config.ARGB_8888
                            ).also { it.eraseColor(android.graphics.Color.WHITE) }
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                            newPages[index] = newPages[index].copy(bitmap = bitmap)
                        }
                    }
                }
            }
            _uiState.value = state.copy(pages = newPages)
        }
    }

    fun search(query: String) {
        viewModelScope.launch(Dispatchers.Default) {
            if (query.isBlank()) {
                _searchState.value = SearchState()
                return@launch
            }
            val pages = (_uiState.value as? PdfViewerUiState.Ready)?.pages ?: return@launch
            val allMatches = mutableListOf<SearchMatch>()
            val lowerQuery = query.lowercase()
            for ((pageIndex, page) in pages.withIndex()) {
                val words = page.words
                if (words.isEmpty()) continue
                // Build concatenated text with word char ranges
                val wordRanges = mutableListOf<IntRange>()
                val sb = StringBuilder()
                for (word in words) {
                    val start = sb.length
                    sb.append(word.text)
                    wordRanges.add(start until sb.length)
                    sb.append(' ')
                }
                val text = sb.toString().lowercase()
                var idx = 0
                while (true) {
                    val found = text.indexOf(lowerQuery, idx)
                    if (found < 0) break
                    val end = found + lowerQuery.length
                    val matchBounds = words.indices
                        .filter { i -> wordRanges[i].first < end && wordRanges[i].last >= found }
                        .map { i -> words[i].bounds }
                    if (matchBounds.isNotEmpty()) {
                        allMatches.add(SearchMatch(pageIndex, matchBounds))
                    }
                    idx = found + 1
                }
            }
            _searchState.value = SearchState(allMatches, if (allMatches.isEmpty()) -1 else 0)
        }
    }

    fun nextMatch() {
        val s = _searchState.value
        if (s.matches.isEmpty()) return
        _searchState.value = s.copy(currentIndex = (s.currentIndex + 1) % s.matches.size)
    }

    fun prevMatch() {
        val s = _searchState.value
        if (s.matches.isEmpty()) return
        _searchState.value = s.copy(currentIndex = (s.currentIndex - 1 + s.matches.size) % s.matches.size)
    }

    fun clearSearch() {
        _searchState.value = SearchState()
    }

    fun addHighlight(pageIndex: Int, selectedChars: List<TextChar>) {
        // Phase 1: compute bounds and show highlight immediately (no IO)
        val sortedChars = selectedChars.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
        val lines = pdfEditor.groupCharsIntoLines(sortedChars)
        val lineBounds = lines.map { lineChars ->
            val left  = lineChars.minOf { it.bounds.left }
            val right = lineChars.maxOf { it.bounds.right }
            val top   = lineChars.minOf { it.bounds.top - it.bounds.height() * 1.6f }
            val bot   = lineChars.maxOf { it.bounds.top + it.bounds.height() * 0.5f }
            RectF(left, top, right, bot)
        }
        val optimisticHighlight = PdfHighlight(pageIndex, lineBounds, annotationIndex = -1)
        _uiState.update { state ->
            if (state !is PdfViewerUiState.Ready) return@update state
            val newPages = state.pages.toMutableList()
            val page = newPages[pageIndex]
            newPages[pageIndex] = page.copy(highlights = page.highlights + optimisticHighlight)
            state.copy(pages = newPages)
        }

        // Phase 2: save to PDF and update annotationIndex in background
        flushPendingInkStrokes()
        launchSave { uri ->
            var newHighlights: List<PdfHighlight>? = null
            coordinator.withWrite(uri) {
                newHighlights = pdfEditor.addHighlightAnnotation(uri, pageIndex, lineBounds, null)
            }
            // Replace optimistic highlight with real one (correct annotationIndex)
            newHighlights?.let { highlights ->
                _uiState.update { state ->
                    if (state !is PdfViewerUiState.Ready) return@update state
                    val newPages = state.pages.toMutableList()
                    newPages[pageIndex] = newPages[pageIndex].copy(highlights = highlights)
                    state.copy(pages = newPages)
                }
                withContext(Dispatchers.Main) {
                    pushUndo(UndoableAction.HighlightAdded(pageIndex, lineBounds, null))
                }
            }
        }
    }

    private fun flushPendingInkStrokes() {
        strokeSaveJob?.cancel()
        strokeSaveJob = null
        val toSave = pendingInkStrokes.mapValues { it.value.toList() }
        pendingInkStrokes.clear()
        if (toSave.isEmpty()) return
        launchSave { uri ->
            // Filter out strokes erased from the overlay while the save was queued
            val filtered = toSave.mapValues { (pageIndex, strokes) ->
                val current = _completedInkStrokes.value[pageIndex].orEmpty()
                strokes.filter { s -> current.any { it.id == s.id } }
            }.filter { it.value.isNotEmpty() }
            if (filtered.isEmpty()) return@launchSave
            coordinator.withWrite(uri) {
                pdfEditor.writeInkStrokesToPdf(uri, filtered)
            }
        }
    }

    fun moveInkStrokes(pageIndex: Int, originalStrokes: List<InkStroke>, movedStrokes: List<InkStroke>) {
        _completedInkStrokes.update { map ->
            val origIds = originalStrokes.map { it.id }.toSet()
            val kept = map[pageIndex].orEmpty().filter { it.id !in origIds }
            map + (pageIndex to kept + movedStrokes)
        }
        pushUndo(UndoableAction.StrokesMoved(pageIndex, originalStrokes, movedStrokes))
        // Partition: strokes still pending (not yet in PDF) vs. already in PDF
        val origIds = originalStrokes.map { it.id }.toSet()
        val pendingPage = pendingInkStrokes[pageIndex]
        val pendingMovedIds = if (pendingPage != null)
            origIds.filter { id -> pendingPage.removeAll { it.id == id } }
        else emptyList()
        if (pendingPage != null && pendingPage.isEmpty()) pendingInkStrokes.remove(pageIndex)
        // Re-add moved versions of the pending strokes into the pending batch
        val pendingMovedIdSet = pendingMovedIds.toSet()
        if (pendingMovedIdSet.isNotEmpty()) {
            val movedPending = movedStrokes.filter { it.id in pendingMovedIdSet }
            pendingInkStrokes.getOrPut(pageIndex) { mutableListOf() }.addAll(movedPending)
        }
        val idsInPdf = origIds - pendingMovedIds.toSet()
        if (idsInPdf.isEmpty()) {
            // All moved strokes were pending — no PDF write needed, just re-debounce
            strokeSaveJob?.cancel()
            strokeSaveJob = viewModelScope.launch {
                delay(STROKE_SAVE_DEBOUNCE_MS)
                flushPendingInkStrokes()
            }
            return
        }
        // Flush remaining pending strokes + do the move in one PDF write
        strokeSaveJob?.cancel(); strokeSaveJob = null
        val remainingPending = pendingInkStrokes.mapValues { it.value.toList() }
        pendingInkStrokes.clear()
        val inPdfOriginals = originalStrokes.filter { it.id in idsInPdf }
        val inPdfMoved = movedStrokes.filter { it.id in idsInPdf }
        launchSave { uri ->
            val filteredPending = remainingPending.mapValues { (pi, strokes) ->
                val current = _completedInkStrokes.value[pi].orEmpty()
                strokes.filter { s -> current.any { it.id == s.id } }
            }.filter { it.value.isNotEmpty() }
            coordinator.withWrite(uri) {
                pdfEditor.removeInkAnnotationsAndAdd(
                    uri = uri,
                    pageIndex = pageIndex,
                    strokeIdsToRemove = inPdfOriginals.map { it.id }.toSet(),
                    strokesToAdd = inPdfMoved,
                    alsoWritePending = filteredPending
                )
            }
        }
    }

    fun addInkAnnotation(
        pageIndex: Int, points: List<Offset>, displayWidth: Int, displayHeight: Int,
        color: StrokeColor = _penColor.value,
        thickness: StrokeThickness = _penThickness.value
    ): Int {
        val simplified = rdpSimplify(points, epsilon = 0.5f)
        val normalized = simplified.map { Offset(it.x / displayWidth, it.y / displayHeight) }
        val strokeId = nextStrokeId++
        val stroke = InkStroke(strokeId, normalized, color, thickness, roundCap = true, timestamp = System.currentTimeMillis())
        _completedInkStrokes.update { map ->
            map + (pageIndex to (map[pageIndex].orEmpty() + stroke))
        }
        pushUndo(UndoableAction.StrokeAdded(pageIndex, stroke))
        pendingInkStrokes.getOrPut(pageIndex) { mutableListOf() }.add(stroke)
        strokeSaveJob?.cancel()
        strokeSaveJob = viewModelScope.launch {
            delay(STROKE_SAVE_DEBOUNCE_MS)
            flushPendingInkStrokes()
        }
        return strokeId
    }

    private fun addStrokeDirectly(pageIndex: Int, stroke: InkStroke) {
        _completedInkStrokes.update { map ->
            map + (pageIndex to (map[pageIndex].orEmpty() + stroke))
        }
        pendingInkStrokes.getOrPut(pageIndex) { mutableListOf() }.add(stroke)
        strokeSaveJob?.cancel()
        strokeSaveJob = viewModelScope.launch {
            delay(STROKE_SAVE_DEBOUNCE_MS)
            flushPendingInkStrokes()
        }
    }

    fun eraseInkStrokes(pageIndex: Int, strokeIds: List<Int>) {
        val erasedStrokes = _completedInkStrokes.value[pageIndex].orEmpty().filter { it.id in strokeIds }
        pushUndo(UndoableAction.StrokesErased(pageIndex, erasedStrokes))
        // Remove from overlay immediately
        _completedInkStrokes.update { map ->
            val remaining = map[pageIndex].orEmpty().filter { it.id !in strokeIds }
            if (remaining.isEmpty()) map - pageIndex else map + (pageIndex to remaining)
        }
        // Partition: strokes still pending (not yet written to PDF) vs. already in PDF
        val strokeIdSet = strokeIds.toSet()
        val pendingPage = pendingInkStrokes[pageIndex]
        val pendingErased = if (pendingPage != null)
            strokeIdSet.filter { id -> pendingPage.removeAll { it.id == id } }
        else emptyList()
        if (pendingPage != null && pendingPage.isEmpty()) pendingInkStrokes.remove(pageIndex)
        val idsInPdf = strokeIdSet - pendingErased.toSet()

        if (idsInPdf.isEmpty()) {
            // All erased strokes were pending — no PDF write needed
            return
        }
        // Flush any remaining pending strokes, then erase in a single PDF write
        strokeSaveJob?.cancel(); strokeSaveJob = null
        val remainingPending = pendingInkStrokes.mapValues { it.value.toList() }
        pendingInkStrokes.clear()
        launchSave { uri ->
            val filteredPending = remainingPending.mapValues { (pi, strokes) ->
                val current = _completedInkStrokes.value[pi].orEmpty()
                strokes.filter { s -> current.any { it.id == s.id } }
            }.filter { it.value.isNotEmpty() }
            coordinator.withWrite(uri, write = {
                pdfEditor.removeInkAnnotationsAndAdd(
                    uri = uri,
                    pageIndex = pageIndex,
                    strokeIdsToRemove = idsInPdf,
                    strokesToAdd = emptyList(),
                    alsoWritePending = filteredPending
                )
            }, afterOpen = { r ->
                reloadPage(r, uri, pageIndex)
            })
        }
    }

    fun replaceInkStroke(
        pageIndex: Int,
        originalStrokeId: Int,
        newStartNorm: Offset,
        newEndNorm: Offset,
    ): Int? {
        val original = _completedInkStrokes.value[pageIndex]
            ?.firstOrNull { it.id == originalStrokeId } ?: return null
        val newStroke = original.copy(
            id = nextStrokeId++,
            points = listOf(newStartNorm, newEndNorm),
        )
        moveInkStrokes(pageIndex, listOf(original), listOf(newStroke))
        return newStroke.id
    }

    fun copyInkStrokes(strokes: List<InkStroke>) {
        _inkClipboard.value = strokes
    }

    fun pasteInkStrokes(pageIndex: Int, centerNorm: Offset) {
        val clipStrokes = _inkClipboard.value ?: return
        if (clipStrokes.isEmpty()) return
        val allPts = clipStrokes.flatMap { it.points }
        val clipCenter = Offset(
            (allPts.minOf { it.x } + allPts.maxOf { it.x }) / 2f,
            (allPts.minOf { it.y } + allPts.maxOf { it.y }) / 2f
        )
        val dx = centerNorm.x - clipCenter.x
        val dy = centerNorm.y - clipCenter.y
        clipStrokes.forEach { stroke ->
            val newStroke = stroke.copy(
                id = nextStrokeId++,
                points = stroke.points.map { Offset(it.x + dx, it.y + dy) }
            )
            pushUndo(UndoableAction.StrokeAdded(pageIndex, newStroke))
            addStrokeDirectly(pageIndex, newStroke)
        }
    }

    // ── Note Pages ───────────────────────────────────────────────────────────

    fun createNotePage(pageIndex: Int, sourceRectPR: android.graphics.RectF, quotedText: String) {
        val state = _uiState.value as? PdfViewerUiState.Ready ?: return
        val sourcePage = state.pages.getOrNull(pageIndex) ?: return
        val label = pdfEditor.positionLabel(
            sourceRectPR, sourcePage.nativeWidth.toFloat(), sourcePage.nativeHeight.toFloat()
        )
        flushPendingInkStrokes()
        launchSave { uri ->
            val noteIdx = pdfEditor.createNotePage(
                uri, pageIndex, sourceRectPR, sourcePage.bitmap, quotedText, label, pageIndex + 1
            )
            coordinator.withWrite(uri, afterOpen = { r ->
                val notePdfPage = r.openPage(noteIdx).use { page ->
                    val bitmap = Bitmap.createBitmap(
                        (page.width * currentRenderScale).toInt(),
                        (page.height * currentRenderScale).toInt(),
                        Bitmap.Config.ARGB_8888
                    ).also { it.eraseColor(android.graphics.Color.WHITE) }
                    page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    val links = buildList {
                        page.getLinkContents().forEach { add(PdfLink(it.bounds, LinkTarget.Url(it.uri))) }
                        page.getGotoLinks().forEach { dest ->
                            add(PdfLink(dest.bounds, LinkTarget.Goto(dest.destination.pageNumber,
                                dest.destination.xCoordinate, dest.destination.yCoordinate, dest.destination.zoom)))
                        }
                    }
                    PdfPage(bitmap, page.width, page.height, links, emptyList(), emptyList(), isNotePage = true)
                }
                val sourceLinks = r.openPage(pageIndex).use { page ->
                    buildList {
                        page.getLinkContents().forEach { add(PdfLink(it.bounds, LinkTarget.Url(it.uri))) }
                        page.getGotoLinks().forEach { dest ->
                            add(PdfLink(dest.bounds, LinkTarget.Goto(dest.destination.pageNumber,
                                dest.destination.xCoordinate, dest.destination.yCoordinate, dest.destination.zoom)))
                        }
                    }
                }
                val currentState = _uiState.value as? PdfViewerUiState.Ready ?: return@withWrite
                val newPages = currentState.pages.toMutableList()
                newPages[pageIndex] = newPages[pageIndex].copy(
                    links = sourceLinks,
                    noteLinks = newPages[pageIndex].noteLinks + Pair(sourceRectPR, noteIdx)
                )
                newPages.add(notePdfPage)
                withContext(Dispatchers.Main) {
                    _uiState.value = currentState.copy(pages = newPages)
                    _pendingScrollToPage.value = noteIdx
                }
            })
        }
    }

    // ── Note Link Removal ────────────────────────────────────────────────────

    fun removeNoteLink(sourcePageIndex: Int, notePageIndex: Int) {
        _uiState.update { state ->
            if (state !is PdfViewerUiState.Ready) return@update state
            val newPages = state.pages.toMutableList()
            val src = newPages[sourcePageIndex]
            newPages[sourcePageIndex] = src.copy(
                noteLinks = src.noteLinks.filter { (_, idx) -> idx != notePageIndex },
                links = src.links.filter { link ->
                    val t = link.target; !(t is LinkTarget.Goto && t.pageNumber == notePageIndex)
                }
            )
            state.copy(pages = newPages)
        }
        launchSave { uri ->
            coordinator.withWrite(uri) {
                pdfEditor.removeNoteLinkAnnotation(uri, sourcePageIndex, notePageIndex)
            }
        }
    }

    fun removeNotePage(sourcePageIndex: Int, notePageIndex: Int) {
        val currentState = _uiState.value as? PdfViewerUiState.Ready ?: return
        val newPages = currentState.pages.toMutableList()
        newPages.removeAt(notePageIndex)
        for (i in newPages.indices) {
            val page = newPages[i]
            val updatedNoteLinks = page.noteLinks.mapNotNull { (r, dest) ->
                when { dest == notePageIndex -> null; dest > notePageIndex -> Pair(r, dest - 1); else -> Pair(r, dest) }
            }
            val updatedLinks = page.links.filter { link ->
                val t = link.target; !(t is LinkTarget.Goto && t.pageNumber == notePageIndex)
            }
            if (updatedNoteLinks != page.noteLinks || updatedLinks != page.links)
                newPages[i] = page.copy(noteLinks = updatedNoteLinks, links = updatedLinks)
        }
        _uiState.value = currentState.copy(pages = newPages)
        _completedInkStrokes.update { map ->
            map.entries.filter { it.key != notePageIndex }
                .associate { (idx, strokes) -> if (idx > notePageIndex) idx - 1 to strokes else idx to strokes }
        }
        launchSave { uri ->
            coordinator.withWrite(uri) {
                pdfEditor.removeNotePageAndLink(uri, sourcePageIndex, notePageIndex)
            }
        }
    }

    // ── Image Annotations ────────────────────────────────────────────────────

    /** Insert a new image annotation on the given page, save to PDF, and return it. */
    fun insertImageAnnotation(bitmap: android.graphics.Bitmap, pageIndex: Int): PdfImageAnnotation {
        val state = _uiState.value as? PdfViewerUiState.Ready
        val page = state?.pages?.getOrNull(pageIndex)
        val aspectRatio = bitmap.width.toFloat() / bitmap.height.toFloat()
        val normWidth = 0.4f
        val normHeight = if (page != null)
            normWidth / aspectRatio * (page.nativeWidth.toFloat() / page.nativeHeight.toFloat())
        else
            normWidth / aspectRatio
        val normLeft = (1f - normWidth)  / 2f
        val normTop  = (1f - normHeight) / 2f
        val rectNorm = android.graphics.RectF(normLeft, normTop, normLeft + normWidth, normTop + normHeight)
        val id = nextImageAnnotationId++
        val annotation = PdfImageAnnotation(id = id, bitmap = bitmap, rectNorm = rectNorm)
        addImageAnnotationDirectly(pageIndex, annotation)
        pushUndo(UndoableAction.ImageAnnotationAdded(pageIndex, annotation))
        saveImageAnnotations(pageIndex)
        return annotation
    }

    /** Move/resize an image annotation: replaces old with new in the overlay and queues a PDF save. */
    fun moveImageAnnotation(pageIndex: Int, original: PdfImageAnnotation, moved: PdfImageAnnotation) {
        replaceImageAnnotationDirectly(pageIndex, original, moved)
        pushUndo(UndoableAction.ImageAnnotationTransformed(pageIndex, original, moved))
        saveImageAnnotations(pageIndex)
    }

    /** Delete an image annotation from the overlay and PDF. */
    fun deleteImageAnnotation(pageIndex: Int, annotation: PdfImageAnnotation) {
        removeImageAnnotationDirectly(pageIndex, annotation.id)
        pushUndo(UndoableAction.ImageAnnotationDeleted(pageIndex, annotation))
        saveImageAnnotations(pageIndex)
    }

    private fun addImageAnnotationDirectly(pageIndex: Int, annotation: PdfImageAnnotation) {
        _imageAnnotations.update { map ->
            map + (pageIndex to (map[pageIndex].orEmpty() + annotation))
        }
        if (annotation.id >= nextImageAnnotationId) nextImageAnnotationId = annotation.id + 1
    }

    private fun removeImageAnnotationDirectly(pageIndex: Int, id: Int) {
        _imageAnnotations.update { map ->
            val remaining = map[pageIndex].orEmpty().filter { it.id != id }
            if (remaining.isEmpty()) map - pageIndex else map + (pageIndex to remaining)
        }
    }

    private fun replaceImageAnnotationDirectly(pageIndex: Int, old: PdfImageAnnotation, new: PdfImageAnnotation) {
        _imageAnnotations.update { map ->
            val updated = map[pageIndex].orEmpty().map { if (it.id == old.id) new else it }
            map + (pageIndex to updated)
        }
    }

    private fun saveImageAnnotations(pageIndex: Int) {
        launchSave { uri ->
            coordinator.withWrite(uri) {
                try {
                    val annotations = _imageAnnotations.value[pageIndex].orEmpty()
                    pdfEditor.writeImageAnnotationsToPage(uri, pageIndex, annotations)
                } catch (e: Exception) {
                    android.util.Log.e("PdfViewer", "Failed to save image annotations", e)
                }
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────

    fun deleteHighlight(highlight: PdfHighlight) {
        pushUndo(UndoableAction.HighlightDeleted(highlight.pageIndex, highlight.bounds, highlight.note))
        flushPendingInkStrokes()
        launchSave { uri ->
            coordinator.withWrite(uri, write = {
                pdfEditor.deleteHighlightAnnotation(uri, highlight.pageIndex, highlight.annotationIndex)
            }, afterOpen = { r ->
                reloadPage(r, uri, highlight.pageIndex)
            })
        }
    }

    private fun addHighlightFromData(pageIndex: Int, bounds: List<RectF>, note: String?) {
        // Optimistic UI update
        val optimisticHighlight = PdfHighlight(pageIndex, bounds, annotationIndex = -1, note = note)
        _uiState.update { state ->
            if (state !is PdfViewerUiState.Ready) return@update state
            val newPages = state.pages.toMutableList()
            val page = newPages[pageIndex]
            newPages[pageIndex] = page.copy(highlights = page.highlights + optimisticHighlight)
            state.copy(pages = newPages)
        }
        flushPendingInkStrokes()
        launchSave { uri ->
            var newHighlights: List<PdfHighlight>? = null
            coordinator.withWrite(uri) {
                newHighlights = pdfEditor.addHighlightAnnotation(uri, pageIndex, bounds, note)
            }
            newHighlights?.let { highlights ->
                _uiState.update { state ->
                    if (state !is PdfViewerUiState.Ready) return@update state
                    val newPages = state.pages.toMutableList()
                    newPages[pageIndex] = newPages[pageIndex].copy(highlights = highlights)
                    state.copy(pages = newPages)
                }
            }
        }
    }

    fun setHighlightNote(highlight: PdfHighlight, note: String) {
        pushUndo(UndoableAction.AnnotationEdited(
            highlight.pageIndex, highlight.bounds,
            oldNote = highlight.note,
            newNote = note.ifBlank { null }
        ))
        flushPendingInkStrokes()
        launchSave { uri ->
            coordinator.withWrite(uri, write = {
                pdfEditor.setHighlightNoteInPdf(uri, highlight.pageIndex, highlight.annotationIndex, note)
            }, afterOpen = { r ->
                reloadPage(r, uri, highlight.pageIndex)
            })
        }
    }

    private suspend fun reloadPage(renderer: PdfRenderer, uri: Uri, pageIndex: Int) {
        val state = _uiState.value as? PdfViewerUiState.Ready ?: return
        val newPages = state.pages.toMutableList()
        // Re-render bitmap; ink stroke memory is authoritative so strokes are not re-extracted
        renderer.openPage(pageIndex).use { page ->
            val scale = currentRenderScale
            val bitmap = Bitmap.createBitmap(
                (page.width * scale).toInt(),
                (page.height * scale).toInt(),
                Bitmap.Config.ARGB_8888
            ).also { it.eraseColor(android.graphics.Color.WHITE) }
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
            val (words, highlights) = pdfEditor.loadPageData(uri, pageIndex, page.height.toFloat())
            newPages[pageIndex] = newPages[pageIndex].copy(
                bitmap = bitmap,
                words = words,
                highlights = highlights
            )
        }
        withContext(Dispatchers.Main) {
            _uiState.value = state.copy(pages = newPages)
        }
    }

    private suspend fun renderPages(uri: Uri, fileName: String, initialPage: Int = 0) {
        docUri = uri
        try {
            val cr = getApplication<Application>().contentResolver
            val (newPfd, pdDoc) = PdfFileWriter.fileWriteLockFor(uri).withLock {
                val pfd = cr.openFileDescriptor(uri, "r") ?: throw java.io.IOException("Could not open file")
                pfd to PDDocument.load(cr.openInputStream(uri)!!)
            }
            coordinator.open(newPfd)
            renderPagesCore(fileName, initialPage, pdDoc)
        } catch (e: Exception) {
            val backup = pdfFileWriter.backupFileFor(uri)
            withContext(Dispatchers.Main) {
                _uiState.value = if (backup.exists())
                    PdfViewerUiState.CorruptedWithBackup(backup, uri)
                else
                    PdfViewerUiState.Error(e.message ?: "Failed to render PDF")
            }
        }
    }

    private suspend fun renderPagesCore(fileName: String, initialPage: Int, pdDoc: PDDocument): Unit =
        withContext(Dispatchers.IO) {
            PDFBoxResourceLoader.init(getApplication())
            currentRenderScale = 2f
            val title    = pdDoc.documentInformation?.title?.takeIf { it.isNotBlank() } ?: ""
            val authors  = pdDoc.documentInformation?.author
                ?.split(";")?.map { it.trim() }?.filter { it.isNotBlank() }
                ?: emptyList()
            val projects = PdfFileWriter.readProjectsFromXmp(pdDoc)
            val people   = PdfFileWriter.readPeopleFromXmp(pdDoc)
            val arxivId  = PdfFileWriter.readArxivFromXmp(pdDoc)
            val createdAt = pdDoc.documentInformation?.creationDate?.timeInMillis ?: 0L
            val isNote   = pdDoc.documentInformation?.creator == "Margin"
            withContext(Dispatchers.Main) {
                _documentMeta.value = DocumentMeta(
                    title = title.ifBlank { fileName },
                    authors = authors,
                    projects = projects,
                    people = people,
                    arxivId = arxivId,
                    createdAt = createdAt,
                    isNote = isNote
                )
            }

            val outline = pdfEditor.extractOutline(pdDoc)
            withContext(Dispatchers.Main) { _outline.value = outline }

            isNoteDocument = isNote

            val firstIndex = initialPage.coerceIn(0, coordinator.pageCount - 1)

            val notePageFlags = (0 until coordinator.pageCount).map { i ->
                isNote || pdfEditor.isNotePage(pdDoc.getPage(i))
            }

            val pages = mutableListOf<PdfPage>()
            coordinator.withRenderer { r ->
                for (index in 0 until r.pageCount) {
                    r.openPage(index).use { page ->
                        if (index == firstIndex) {
                            val bitmap = Bitmap.createBitmap(
                                (page.width * 2f).toInt(),
                                (page.height * 2f).toInt(),
                                Bitmap.Config.ARGB_8888
                            ).also { it.eraseColor(android.graphics.Color.WHITE) }
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                            pages.add(PdfPage(bitmap, page.width, page.height, page.extractLinks(), emptyList(), emptyList(), isNotePage = notePageFlags[index]))
                        } else {
                            pages.add(PdfPage(Bitmap.createBitmap(8, 10, Bitmap.Config.ARGB_8888),
                                page.width, page.height, emptyList(), emptyList(), emptyList(), isNotePage = notePageFlags[index]))
                        }
                    }
                }
            }

            withContext(Dispatchers.Main) {
                _uiState.value = PdfViewerUiState.Ready(pages)
                if (initialPage > 0) _pendingScrollToPage.value = initialPage
            }

            val firstHighlights = pdfEditor.extractHighlights(pdDoc, firstIndex, pages[firstIndex].nativeHeight.toFloat())
            val firstInkStrokes = pdfEditor.extractInkStrokes(pdDoc, firstIndex, pages[firstIndex].nativeWidth.toFloat(), pages[firstIndex].nativeHeight.toFloat())
            val firstImageAnnotations = pdfEditor.extractImageAnnotations(pdDoc, firstIndex, pages[firstIndex].nativeWidth.toFloat(), pages[firstIndex].nativeHeight.toFloat())
            if (firstHighlights.isNotEmpty() || firstInkStrokes.isNotEmpty() || firstImageAnnotations.isNotEmpty()) {
                if (firstHighlights.isNotEmpty())
                    pages[firstIndex] = pages[firstIndex].copy(highlights = firstHighlights)
                val state = _uiState.value as? PdfViewerUiState.Ready
                if (state != null) {
                    withContext(Dispatchers.Main) {
                        _uiState.value = state.copy(pages = pages.toList())
                        if (firstInkStrokes.isNotEmpty()) {
                            _completedInkStrokes.value = mapOf(firstIndex to firstInkStrokes)
                            val maxId = firstInkStrokes.maxOfOrNull { it.id } ?: -1
                            if (maxId >= nextStrokeId) nextStrokeId = maxId + 1
                        }
                        if (firstImageAnnotations.isNotEmpty()) {
                            _imageAnnotations.value = mapOf(firstIndex to firstImageAnnotations)
                            val maxId = firstImageAnnotations.maxOfOrNull { it.id } ?: -1
                            if (maxId >= nextImageAnnotationId) nextImageAnnotationId = maxId + 1
                        }
                    }
                }
            }

            val remainingIndices = buildList {
                var lo = firstIndex - 1
                var hi = firstIndex + 1
                while (lo >= 0 || hi < pages.size) {
                    if (hi < pages.size) add(hi++)
                    if (lo >= 0) add(lo--)
                }
            }
            for (index in remainingIndices) {
                coordinator.withRenderer { r ->
                    r.openPage(index).use { page ->
                        val bitmap = Bitmap.createBitmap(
                            (page.width * 2f).toInt(),
                            (page.height * 2f).toInt(),
                            Bitmap.Config.ARGB_8888
                        ).also { it.eraseColor(android.graphics.Color.WHITE) }
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        pages[index] = pages[index].copy(bitmap = bitmap, links = page.extractLinks())
                    }
                }
                val state = _uiState.value as? PdfViewerUiState.Ready ?: continue
                withContext(Dispatchers.Main) {
                    _uiState.value = state.copy(pages = pages.toList())
                }
            }

            val pageCount = pages.size

            val allHighlights = (0 until pageCount).map { i ->
                pdfEditor.extractHighlights(pdDoc, i, pages[i].nativeHeight.toFloat())
            }
            val allNoteLinks = (0 until pageCount).map { i ->
                pdfEditor.extractNoteLinks(pdDoc, i)
            }
            val pagesWithHighlights = pages.mapIndexed { i, page ->
                page.copy(highlights = allHighlights[i], noteLinks = allNoteLinks[i])
            }
            withContext(Dispatchers.Main) {
                _uiState.value = PdfViewerUiState.Ready(pagesWithHighlights)
            }

            val allInkStrokes = (0 until pageCount).associate { i ->
                i to pdfEditor.extractInkStrokes(pdDoc, i, pages[i].nativeWidth.toFloat(), pages[i].nativeHeight.toFloat())
            }.filter { it.value.isNotEmpty() }
            val allImageAnnotations = (0 until pageCount).associate { i ->
                i to pdfEditor.extractImageAnnotations(pdDoc, i, pages[i].nativeWidth.toFloat(), pages[i].nativeHeight.toFloat())
            }.filter { it.value.isNotEmpty() }
            withContext(Dispatchers.Main) {
                _completedInkStrokes.value = allInkStrokes
                val maxId = allInkStrokes.values.flatten().maxOfOrNull { it.id } ?: -1
                if (maxId >= nextStrokeId) nextStrokeId = maxId + 1
                _imageAnnotations.value = allImageAnnotations
                val maxImgId = allImageAnnotations.values.flatten().maxOfOrNull { it.id } ?: -1
                if (maxImgId >= nextImageAnnotationId) nextImageAnnotationId = maxImgId + 1
            }

            val allWords = pdfEditor.extractAllWords(pdDoc, pageCount)
            pdDoc.close()

            val enrichedPages = pagesWithHighlights.mapIndexed { i, page ->
                page.copy(words = allWords[i])
            }
            withContext(Dispatchers.Main) {
                _uiState.value = PdfViewerUiState.Ready(enrichedPages)
            }
        }

    fun setMetadata(newTitle: String, newAuthors: List<String>, newProjects: List<String>, newPeople: List<String>, newArxivId: String = "") {
        val oldMeta = _documentMeta.value
        pushUndo(UndoableAction.MetadataChanged(
            oldTitle = oldMeta.title,
            newTitle = newTitle,
            oldAuthors = oldMeta.authors,
            newAuthors = newAuthors,
            oldProjects = oldMeta.projects,
            newProjects = newProjects,
            oldPeople = oldMeta.people,
            newPeople = newPeople,
            oldArxivId = oldMeta.arxivId,
            newArxivId = newArxivId
        ))
        flushPendingInkStrokes()
        launchSave { uri ->
            coordinator.withWrite(uri) {
                pdfEditor.setMetadataInDoc(uri, newTitle, newAuthors, newProjects, newPeople, newArxivId)
            }
            withContext(Dispatchers.Main) {
                _documentMeta.update { it.copy(
                    title = newTitle,
                    authors = newAuthors,
                    projects = newProjects,
                    people = newPeople,
                    arxivId = newArxivId
                )}
            }
        }
    }

    fun restoreFromBackup(backupFile: File, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) { _uiState.value = PdfViewerUiState.Loading }
            backupFile.inputStream().use { input ->
                getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!.use {
                    input.copyTo(it)
                }
            }
            backupFile.delete()
            renderPages(uri, loadedFileName)
        }
    }

    override fun onCleared() {
        flushPendingInkStrokes()
        super.onCleared()
        coordinator.close()
    }

}
