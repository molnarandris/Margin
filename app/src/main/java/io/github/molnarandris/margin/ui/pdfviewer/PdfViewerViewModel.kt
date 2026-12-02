package io.github.molnarandris.margin.ui.pdfviewer

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.molnarandris.margin.data.AnnotationAuthoring
import io.github.molnarandris.margin.data.PageChanges
import io.github.molnarandris.margin.data.PdfDocumentSession
import io.github.molnarandris.margin.data.PdfWritePermissionException
import io.github.molnarandris.margin.data.PreferencesRepository
import io.github.molnarandris.margin.data.ScribbleReport
import io.github.molnarandris.margin.data.ScribbleReportWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Shown after an automatic scribble-erase so the user can undo and report it. */
data class ScribbleEraseEvent(
    val id: Long,
    val erasedCount: Int,
    internal val pageIndex: Int,
    internal val erased: List<InkStroke>,
    internal val undoAction: UndoableAction,
    internal val report: ScribbleReport,
)

/**
 * State holder for an open document.
 *
 * Annotation state (ink, highlights, images) lives here and is authoritative. Edits update
 * it immediately, record which pages/groups changed, and schedule a debounced save that
 * syncs only those changes into the in-memory PDF ([PdfDocumentSession]) and writes it out.
 * All main-thread state is touched only on the main thread.
 */
class PdfViewerViewModel(application: Application) : AndroidViewModel(application) {

    private val app get() = getApplication<Application>()
    private val prefsRepo = PreferencesRepository(application)
    private val reportWriter = ScribbleReportWriter(application)
    private val coordinator = PdfFileAccessCoordinator(application.contentResolver)
    val bitmapCache = PageBitmapCache(coordinator)

    private var session: PdfDocumentSession? = null
    private var docUri: Uri? = null
    private var loadedFileName = ""
    private var authorName = ""

    // ── Observable state ─────────────────────────────────────────────────────

    private val _uiState = MutableStateFlow<PdfViewerUiState>(PdfViewerUiState.Loading)
    val uiState: StateFlow<PdfViewerUiState> = _uiState.asStateFlow()

    private val _documentMeta = MutableStateFlow(DocumentMeta())
    val documentMeta: StateFlow<DocumentMeta> = _documentMeta.asStateFlow()

    private val _searchState = MutableStateFlow(SearchState())
    val searchState: StateFlow<SearchState> = _searchState.asStateFlow()

    private val _outline = MutableStateFlow<List<OutlineItem>>(emptyList())
    val outline: StateFlow<List<OutlineItem>> = _outline.asStateFlow()

    private val _inkStrokes = MutableStateFlow<Map<Int, List<InkStroke>>>(emptyMap())
    val inkStrokes: StateFlow<Map<Int, List<InkStroke>>> = _inkStrokes.asStateFlow()

    private val _highlights = MutableStateFlow<Map<Int, List<PdfHighlight>>>(emptyMap())
    val highlights: StateFlow<Map<Int, List<PdfHighlight>>> = _highlights.asStateFlow()

    private val _imageAnnotations = MutableStateFlow<Map<Int, List<PdfImageAnnotation>>>(emptyMap())
    val imageAnnotations: StateFlow<Map<Int, List<PdfImageAnnotation>>> = _imageAnnotations.asStateFlow()

    private val _inkClipboard = MutableStateFlow<List<InkStroke>?>(null)
    val inkClipboard: StateFlow<List<InkStroke>?> = _inkClipboard.asStateFlow()

    private val _penColor = MutableStateFlow(StrokeColor.BLACK)
    val penColor: StateFlow<StrokeColor> = _penColor.asStateFlow()

    private val _penThickness = MutableStateFlow(StrokeThickness.MEDIUM)
    val penThickness: StateFlow<StrokeThickness> = _penThickness.asStateFlow()

    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()
    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    private val _pendingScrollToPage = MutableStateFlow(-1)
    val pendingScrollToPage: StateFlow<Int> = _pendingScrollToPage.asStateFlow()
    fun clearPendingScroll() { _pendingScrollToPage.value = -1 }

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()
    fun clearSnackbarMessage() { _snackbarMessage.value = null }

    private val _scribbleEvent = MutableStateFlow<ScribbleEraseEvent?>(null)
    val scribbleEvent: StateFlow<ScribbleEraseEvent?> = _scribbleEvent.asStateFlow()
    fun clearScribbleEvent() { _scribbleEvent.value = null }

    data class SaveAsRequest(val suggestedName: String)
    private val _saveAsRequest = MutableStateFlow<SaveAsRequest?>(null)
    val saveAsRequest: StateFlow<SaveAsRequest?> = _saveAsRequest.asStateFlow()

    var firstVisiblePageIndex: Int = 0
        private set

    private val strokeIds = AtomicInteger(0)
    private var nextImageId = 0

    init {
        viewModelScope.launch {
            prefsRepo.getPenColor()?.let { n -> StrokeColor.entries.firstOrNull { it.name == n } }?.let { _penColor.value = it }
            prefsRepo.getPenThickness()?.let { n -> StrokeThickness.entries.firstOrNull { it.name == n } }?.let { _penThickness.value = it }
        }
        viewModelScope.launch { prefsRepo.userName.collect { authorName = it } }
    }

    fun setPenColor(color: StrokeColor) {
        _penColor.value = color
        viewModelScope.launch { prefsRepo.savePenColor(color.name) }
    }

    fun setPenThickness(t: StrokeThickness) {
        _penThickness.value = t
        viewModelScope.launch { prefsRepo.savePenThickness(t.name) }
    }

    private val pages: List<PdfPage> get() = (_uiState.value as? PdfViewerUiState.Ready)?.pages.orEmpty()

    private fun updatePages(transform: (List<PdfPage>) -> List<PdfPage>) {
        _uiState.update { s -> if (s is PdfViewerUiState.Ready) s.copy(pages = transform(s.pages)) else s }
    }

    // ── Loading ──────────────────────────────────────────────────────────────

    fun loadPdf(uri: Uri) {
        if (uri == docUri && session != null) return
        viewModelScope.launch { openDocument(uri) }
    }

    private suspend fun openDocument(uri: Uri) {
        _uiState.value = PdfViewerUiState.Loading
        val s = try {
            PdfDocumentSession.open(app, uri).also { coordinator.open(uri) }
        } catch (e: Exception) {
            val backup = PdfDocumentSession.backupFileFor(app, uri)
            _uiState.value = if (backup.exists()) PdfViewerUiState.CorruptedWithBackup(backup, uri)
                             else PdfViewerUiState.Error(e.message ?: "Failed to open PDF")
            return
        }
        session = s
        docUri = uri
        loadedFileName = withContext(Dispatchers.IO) { PdfDocumentSession.displayName(app, uri) }
        authorName = prefsRepo.getUserName()

        val (meta, outline, annots) = s.run {
            Triple(s.readMeta(loadedFileName), s.readOutline(), s.readPageAnnotations { strokeIds.getAndIncrement() })
        }
        val sizes = coordinator.readPageSizes()
        val links = coordinator.readAllLinks()
        val loadedPages = sizes.mapIndexed { i, (w, h) ->
            val a = annots.getOrNull(i)
            PdfPage(w, h, links.getOrElse(i) { emptyList() },
                noteLinks = a?.noteLinks.orEmpty(), isNotePage = a?.isNotePage ?: false)
        }
        _documentMeta.value = meta
        _outline.value = outline
        _inkStrokes.value = annots.withIndex().filter { it.value.strokes.isNotEmpty() }.associate { it.index to it.value.strokes }
        _highlights.value = annots.withIndex().filter { it.value.highlights.isNotEmpty() }.associate { it.index to it.value.highlights }
        _imageAnnotations.value = annots.withIndex().filter { it.value.images.isNotEmpty() }.associate { it.index to it.value.images }
        nextImageId = (annots.flatMap { a -> a.images.map { it.id } }.maxOrNull() ?: -1) + 1
        _uiState.value = PdfViewerUiState.Ready(loadedPages)

        val lastPage = prefsRepo.getLastPage(uri) ?: 0
        firstVisiblePageIndex = lastPage.coerceIn(0, (loadedPages.size - 1).coerceAtLeast(0))
        _pendingScrollToPage.value = firstVisiblePageIndex
        rememberAsLastOpened(uri)

        // Text is only needed for selection and search; extract it after the page is up.
        val words = s.run { s.extractAllWords() }
        updatePages { current ->
            if (current.size != words.size) current
            else current.mapIndexed { i, p -> p.copy(words = words[i]) }
        }
    }

    private suspend fun rememberAsLastOpened(uri: Uri) {
        val persisted = app.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        prefsRepo.saveLastOpenedUri(if (persisted) uri else null)
    }

    fun onVisiblePageChanged(index: Int) {
        firstVisiblePageIndex = index
        val uri = docUri ?: return
        viewModelScope.launch { prefsRepo.saveLastPage(uri, index) }
    }

    fun restoreFromBackup(backupFile: File, uri: Uri) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                backupFile.inputStream().use { input ->
                    app.contentResolver.openOutputStream(uri, "wt")!!.use { input.copyTo(it) }
                }
                backupFile.delete()
            }
            openDocument(uri)
        }
    }

    // ── Saving ───────────────────────────────────────────────────────────────

    private val dirtyInkGroups = mutableMapOf<Int, MutableSet<String>>()
    private val dirtyHighlightPages = mutableSetOf<Int>()
    private val dirtyImagePages = mutableSetOf<Int>()
    private var saveJob: Job? = null
    private var awaitingSaveAs = false

    private fun scheduleSave(delayMs: Long = SAVE_DEBOUNCE_MS) {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(delayMs)
            saveNow()
        }
    }

    /** Pushes pending annotation changes into the in-memory document (ordered with other ops). */
    private fun enqueueApplyChanges() {
        val s = session ?: return
        val pageIdx = dirtyInkGroups.keys + dirtyHighlightPages + dirtyImagePages
        if (pageIdx.isEmpty()) return
        val changes = pageIdx.associateWith { p ->
            PageChanges(
                strokes = _inkStrokes.value[p].orEmpty(),
                dirtyInkGroups = dirtyInkGroups[p].orEmpty().toSet(),
                highlights = if (p in dirtyHighlightPages) _highlights.value[p].orEmpty() else null,
                images = if (p in dirtyImagePages) _imageAnnotations.value[p].orEmpty() else null,
            )
        }
        dirtyInkGroups.clear(); dirtyHighlightPages.clear(); dirtyImagePages.clear()
        val wordsSnapshot = pages.map { it.words }
        val authoring = AnnotationAuthoring(authorName)
        s.enqueue {
            s.applyPageChanges(changes, authoring) { page, b ->
                textNear(wordsSnapshot.getOrElse(page) { emptyList() }, b.left, b.top, b.right, b.bottom)
            }
            pendingRerender.addAll(changes.keys)
        }
    }

    private val pendingRerender = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    /**
     * Applies pending changes and writes the file. [afterWrite] runs on the main thread once
     * the write has finished (successfully or not), in order with other session ops.
     */
    private fun saveNow(afterWrite: (suspend () -> Unit)? = null) {
        saveJob?.cancel(); saveJob = null
        val s = session ?: return
        enqueueApplyChanges()
        val uri = docUri ?: return
        s.enqueue {
            if (!awaitingSaveAs) {
                try {
                    coordinator.withWrite(uri) { s.writeTo(uri, PdfDocumentSession.backupFileFor(app, uri)) }
                    val rerender = synchronized(pendingRerender) { pendingRerender.toList().also { pendingRerender.clear() } }
                    withContext(Dispatchers.Main) { bitmapCache.invalidate(rerender) }
                } catch (e: PdfWritePermissionException) {
                    withContext(Dispatchers.Main) { requestSaveAs() }
                } catch (e: Exception) {
                    android.util.Log.e("PdfViewer", "Save failed", e)
                    withContext(Dispatchers.Main) { _snackbarMessage.value = "Couldn't save: ${e.message}" }
                }
            }
            afterWrite?.let { withContext(Dispatchers.Main) { it() } }
        }
    }

    /** Saves immediately, e.g. when the app goes to the background. */
    fun flush() = saveNow()

    private fun requestSaveAs() {
        if (awaitingSaveAs) return
        awaitingSaveAs = true
        _saveAsRequest.value = SaveAsRequest(loadedFileName.ifBlank { "document" })
    }

    /** Called once the user has picked (or cancelled) a Save-As destination. */
    fun onSaveAsUriPicked(uri: Uri?) {
        _saveAsRequest.value = null
        awaitingSaveAs = false
        if (uri == null) {
            _snackbarMessage.value = "Not saved — this file is read-only. Edit again to pick a location."
            return
        }
        runCatching {
            app.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        val oldUri = docUri
        docUri = uri
        loadedFileName = PdfDocumentSession.displayName(app, uri).ifBlank { loadedFileName }
        viewModelScope.launch { rememberAsLastOpened(uri); oldUri?.let { prefsRepo.getLastPage(it) }?.let { prefsRepo.saveLastPage(uri, it) } }
        saveNow()
    }

    // ── Undo / redo ──────────────────────────────────────────────────────────

    private val undoStack = ArrayDeque<UndoableAction>()
    private val redoStack = ArrayDeque<UndoableAction>()

    private fun pushUndo(action: UndoableAction) {
        if (undoStack.size >= MAX_UNDO) undoStack.removeFirst()
        undoStack.addLast(action)
        redoStack.clear()
        updateUndoRedoState()
    }

    private fun updateUndoRedoState() {
        _canUndo.value = undoStack.isNotEmpty()
        _canRedo.value = redoStack.isNotEmpty()
    }

    private fun clearUndoHistory() {
        undoStack.clear(); redoStack.clear(); updateUndoRedoState()
    }

    fun undo() {
        val action = undoStack.removeLastOrNull() ?: return
        redoStack.addLast(action)
        apply(action, forward = false)
        updateUndoRedoState()
    }

    fun redo() {
        val action = redoStack.removeLastOrNull() ?: return
        undoStack.addLast(action)
        apply(action, forward = true)
        updateUndoRedoState()
    }

    private fun apply(action: UndoableAction, forward: Boolean) {
        when (action) {
            is UndoableAction.InkChanged ->
                setInk(action.pageIndex, if (forward) action.after else action.before, record = false)
            is UndoableAction.HighlightsChanged ->
                setHighlights(action.pageIndex, if (forward) action.after else action.before, record = false)
            is UndoableAction.ImagesChanged ->
                setImages(action.pageIndex, if (forward) action.after else action.before, record = false)
            is UndoableAction.PageJumped ->
                _pendingScrollToPage.value = if (forward) action.toPage else action.fromPage
            is UndoableAction.MetadataChanged ->
                setMetadataInternal(if (forward) action.after else action.before)
            is UndoableAction.OutlineChanged -> {
                setOutlineInternal(if (forward) action.after else action.before)
                _snackbarMessage.value = if (forward) "TOC edit redone" else "TOC edit undone"
            }
        }
    }

    fun recordPageJump(fromPage: Int, toPage: Int) = pushUndo(UndoableAction.PageJumped(fromPage, toPage))

    // ── Ink ──────────────────────────────────────────────────────────────────

    /** Sets the strokes of [pageIndex], marking every group whose content changed as dirty. */
    private fun setInk(pageIndex: Int, strokes: List<InkStroke>, record: Boolean = true) {
        val before = _inkStrokes.value[pageIndex].orEmpty()
        if (before == strokes) return
        val beforeGroups = before.groupBy { it.groupId }
        val afterGroups = strokes.groupBy { it.groupId }
        val changed = (beforeGroups.keys + afterGroups.keys).filter { beforeGroups[it] != afterGroups[it] }
        dirtyInkGroups.getOrPut(pageIndex) { mutableSetOf() }.addAll(changed)
        _inkStrokes.update { m -> if (strokes.isEmpty()) m - pageIndex else m + (pageIndex to strokes) }
        if (record) pushUndo(UndoableAction.InkChanged(pageIndex, before, strokes))
        scheduleSave()
    }

    private data class LastStroke(val pageIndex: Int, val groupId: String, val endedAt: Long)
    private var lastStroke: LastStroke? = null

    /** Recent strokes' timestamps, kept so a "missed scribble" report can include timing. */
    private val recentStrokeTimes = object : LinkedHashMap<Int, List<Float>>(64, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<Float>>?) = size > 64
    }

    /**
     * Commits a finished pen stroke. [points] are normalized page coordinates (full input
     * rate), [timesMs] the matching times since the stroke started. Runs scribble detection
     * in the background; if the stroke is a scribble, the covered strokes and the scribble
     * itself are removed as a single undoable step.
     */
    fun commitStroke(pageIndex: Int, points: List<Offset>, timesMs: List<Float>, screenMmPerPt: Float) {
        val page = pages.getOrNull(pageIndex) ?: return
        val pageW = page.nativeWidth.toFloat(); val pageH = page.nativeHeight.toFloat()
        // Simplify in point space with a tolerance well under the pen width.
        val simplified = rdpSimplify(points.map { Offset(it.x * pageW, it.y * pageH) }, SIMPLIFY_EPSILON_PT)
            .map { Offset(it.x / pageW, it.y / pageH) }
        val now = System.currentTimeMillis()
        val existing = _inkStrokes.value[pageIndex].orEmpty()
        var stroke = InkStroke(
            id = strokeIds.getAndIncrement(), points = simplified,
            color = _penColor.value, thickness = _penThickness.value, createdAt = now,
        )
        val last = lastStroke
        if (last != null && last.pageIndex == pageIndex) {
            val group = existing.filter { it.groupId == last.groupId }
            if (continuesInkGroup(group, stroke, now - last.endedAt, pageW, pageH)) {
                stroke = stroke.copy(groupId = last.groupId)
            }
        }
        lastStroke = LastStroke(pageIndex, stroke.groupId, now)
        recentStrokeTimes[stroke.id] = timesMs
        setInk(pageIndex, existing + stroke)

        viewModelScope.launch {
            val decision = withContext(Dispatchers.Default) {
                ScribbleDetector.evaluate(points, timesMs, existing, pageW, pageH, screenMmPerPt, SCRIBBLE_CONFIG)
            }
            if (!decision.isScribble) return@launch
            val current = _inkStrokes.value[pageIndex].orEmpty()
            if (current.none { it.id == stroke.id }) return@launch   // already undone/erased
            val remove = decision.targetIds.toSet() + stroke.id
            val after = current.filter { it.id !in remove }
            // Replace the "stroke added" undo entry with one step that goes back to the page
            // as it was before the scribble: targets restored, scribble gone.
            val top = undoStack.lastOrNull()
            if (top is UndoableAction.InkChanged && top.pageIndex == pageIndex && top.after.lastOrNull()?.id == stroke.id) {
                undoStack.removeLast()
            }
            setInk(pageIndex, after, record = false)
            val undoAction = UndoableAction.InkChanged(pageIndex, current.filter { it.id != stroke.id }, after)
            pushUndo(undoAction)
            if (lastStroke?.groupId == stroke.groupId) lastStroke = null
            _scribbleEvent.value = ScribbleEraseEvent(
                id = now, erasedCount = decision.targetIds.size, pageIndex = pageIndex,
                erased = current.filter { it.id in decision.targetIds }, undoAction = undoAction,
                report = ScribbleReport(
                    verdict = "false_positive", scribblePoints = points, scribbleTimesMs = timesMs,
                    pageStrokes = nearbyStrokes(existing, points), decision = decision, config = SCRIBBLE_CONFIG,
                    pageWidthPt = pageW, pageHeightPt = pageH, screenMmPerPt = screenMmPerPt, erasedIds = decision.targetIds,
                ),
            )
        }
    }

    /** "Undo & report": reverts an automatic scribble-erase and saves a false-positive report. */
    fun undoScribbleAndReport(event: ScribbleEraseEvent) {
        if (undoStack.lastOrNull() === event.undoAction) {
            undo()
        } else {
            // Other edits happened since; put the erased strokes back without touching them.
            val current = _inkStrokes.value[event.pageIndex].orEmpty()
            val missing = event.erased.filter { e -> current.none { it.id == e.id } }
            if (missing.isNotEmpty()) setInk(event.pageIndex, current + missing)
        }
        viewModelScope.launch {
            val uri = reportWriter.write(event.report)
            _snackbarMessage.value = if (uri != null) "Reported — thanks" else "Couldn't save the report"
        }
        _scribbleEvent.value = null
    }

    /**
     * "Was a scribble": the user lassoed a scribble the detector missed (plus what it covers).
     * Erases the selection and saves a false-negative report.
     */
    fun reportMissedScribble(pageIndex: Int, selected: List<InkStroke>, screenMmPerPt: Float) {
        val page = pages.getOrNull(pageIndex) ?: return
        if (selected.isEmpty()) return
        val pageW = page.nativeWidth.toFloat(); val pageH = page.nativeHeight.toFloat()
        // The scribble is the selected stroke that looks most like one.
        val scribble = selected.maxBy { s ->
            val f = ScribbleDetector.shapeFeatures(s.points.map { Offset(it.x * pageW, it.y * pageH) }, emptyList(), screenMmPerPt, SCRIBBLE_CONFIG)
            f.reversals * f.density
        }
        val times = recentStrokeTimes[scribble.id].orEmpty()
        val current = _inkStrokes.value[pageIndex].orEmpty()
        val others = current.filter { it.id != scribble.id }
        val decision = ScribbleDetector.evaluate(scribble.points, times, others, pageW, pageH, screenMmPerPt, SCRIBBLE_CONFIG)
        val ids = selected.map { it.id }.toSet()
        setInk(pageIndex, current.filter { it.id !in ids })
        viewModelScope.launch {
            val uri = reportWriter.write(ScribbleReport(
                verdict = "false_negative", scribblePoints = scribble.points, scribbleTimesMs = times,
                pageStrokes = nearbyStrokes(others, scribble.points), decision = decision, config = SCRIBBLE_CONFIG,
                pageWidthPt = pageW, pageHeightPt = pageH, screenMmPerPt = screenMmPerPt,
                erasedIds = selected.filter { it.id != scribble.id }.map { it.id },
            ))
            _snackbarMessage.value = if (uri != null) "Erased and reported — thanks" else "Erased (couldn't save the report)"
        }
    }

    private fun nearbyStrokes(strokes: List<InkStroke>, around: List<Offset>): List<InkStroke> {
        if (around.isEmpty()) return emptyList()
        val pad = 0.05f
        val minX = around.minOf { it.x } - pad; val maxX = around.maxOf { it.x } + pad
        val minY = around.minOf { it.y } - pad; val maxY = around.maxOf { it.y } + pad
        return strokes.filter { s -> s.points.any { it.x in minX..maxX && it.y in minY..maxY } }
    }

    private var eraseBefore: Pair<Int, List<InkStroke>>? = null

    /** Stylus eraser: everything erased in one gesture is a single undo step. */
    fun beginErase(pageIndex: Int) {
        eraseBefore = pageIndex to _inkStrokes.value[pageIndex].orEmpty()
    }

    /** Erases strokes touched by the stylus eraser along [pathNorm]. */
    fun eraseAlong(pageIndex: Int, pathNorm: List<Offset>, radiusNorm: Float) {
        val current = _inkStrokes.value[pageIndex].orEmpty()
        val hit = current.filter { s ->
            pathNorm.any { p -> ScribbleDetector.distanceToPolyline(p, s.points) <= radiusNorm }
        }.map { it.id }.toSet()
        if (hit.isNotEmpty()) setInk(pageIndex, current.filter { it.id !in hit }, record = eraseBefore == null)
    }

    fun endErase(pageIndex: Int) {
        val (page, before) = eraseBefore ?: return
        eraseBefore = null
        if (page != pageIndex) return
        val after = _inkStrokes.value[pageIndex].orEmpty()
        if (after != before) pushUndo(UndoableAction.InkChanged(pageIndex, before, after))
    }

    fun eraseInkStrokes(pageIndex: Int, strokeIds: Collection<Int>) {
        val ids = strokeIds.toSet()
        setInk(pageIndex, _inkStrokes.value[pageIndex].orEmpty().filter { it.id !in ids })
    }

    /** Replaces [originals] with [replacements] (same ids, moved/restyled). */
    fun replaceInkStrokes(pageIndex: Int, originals: List<InkStroke>, replacements: List<InkStroke>) {
        val ids = originals.map { it.id }.toSet()
        val kept = _inkStrokes.value[pageIndex].orEmpty().filter { it.id !in ids }
        setInk(pageIndex, kept + replacements)
    }

    fun moveInkStrokes(pageIndex: Int, strokes: List<InkStroke>, dxNorm: Float, dyNorm: Float): List<InkStroke> {
        val moved = strokes.map { s -> s.copy(points = s.points.map { Offset(it.x + dxNorm, it.y + dyNorm) }) }
        replaceInkStrokes(pageIndex, strokes, moved)
        return moved
    }

    /** Restyled strokes move to new groups so every stored annotation has a single style. */
    fun restyleInkStrokes(pageIndex: Int, strokes: List<InkStroke>, color: StrokeColor?, thickness: StrokeThickness?): List<InkStroke> {
        val newGroups = strokes.map { it.groupId }.distinct().associateWith { newInkGroupId() }
        val restyled = strokes.map { s ->
            s.copy(color = color ?: s.color, thickness = thickness ?: s.thickness, groupId = newGroups.getValue(s.groupId))
        }
        replaceInkStrokes(pageIndex, strokes, restyled)
        return restyled
    }

    /** Replaces a straight line being adjusted; returns the new stroke id. */
    fun replaceStraightLine(pageIndex: Int, strokeId: Int, startNorm: Offset, endNorm: Offset): Int? {
        val original = _inkStrokes.value[pageIndex]?.firstOrNull { it.id == strokeId } ?: return null
        val updated = original.copy(points = listOf(startNorm, endNorm))
        replaceInkStrokes(pageIndex, listOf(original), listOf(updated))
        return updated.id
    }

    /** Adds a straight line (two points) with the current pen. Returns its id. */
    fun addStraightLine(pageIndex: Int, startNorm: Offset, endNorm: Offset): Int {
        val stroke = InkStroke(strokeIds.getAndIncrement(), listOf(startNorm, endNorm),
            _penColor.value, _penThickness.value, createdAt = System.currentTimeMillis())
        lastStroke = null
        setInk(pageIndex, _inkStrokes.value[pageIndex].orEmpty() + stroke)
        return stroke.id
    }

    fun copyInkStrokes(strokes: List<InkStroke>) { _inkClipboard.value = strokes }

    fun pasteInkStrokes(pageIndex: Int, centerNorm: Offset) {
        val clip = _inkClipboard.value?.takeIf { it.isNotEmpty() } ?: return
        val all = clip.flatMap { it.points }
        val dx = centerNorm.x - (all.minOf { it.x } + all.maxOf { it.x }) / 2f
        val dy = centerNorm.y - (all.minOf { it.y } + all.maxOf { it.y }) / 2f
        val newGroups = clip.map { it.groupId }.distinct().associateWith { newInkGroupId() }
        val pasted = clip.map { s ->
            s.copy(id = strokeIds.getAndIncrement(), groupId = newGroups.getValue(s.groupId),
                points = s.points.map { Offset(it.x + dx, it.y + dy) })
        }
        setInk(pageIndex, _inkStrokes.value[pageIndex].orEmpty() + pasted)
    }

    // ── Highlights ───────────────────────────────────────────────────────────

    private fun setHighlights(pageIndex: Int, list: List<PdfHighlight>, record: Boolean = true) {
        val before = _highlights.value[pageIndex].orEmpty()
        if (before == list) return
        _highlights.update { m -> if (list.isEmpty()) m - pageIndex else m + (pageIndex to list) }
        dirtyHighlightPages.add(pageIndex)
        if (record) pushUndo(UndoableAction.HighlightsChanged(pageIndex, before, list))
        scheduleSave()
    }

    fun addHighlight(pageIndex: Int, selectedChars: List<TextChar>) {
        val lineBounds = groupIntoLines(selectedChars).map { line ->
            RectF(
                line.minOf { it.bounds.left },
                line.minOf { it.bounds.top - it.bounds.height() * 1.6f },
                line.maxOf { it.bounds.right },
                line.maxOf { it.bounds.top + it.bounds.height() * 0.5f },
            )
        }
        if (lineBounds.isEmpty()) return
        setHighlights(pageIndex, _highlights.value[pageIndex].orEmpty() + PdfHighlight(newHighlightId(), lineBounds))
    }

    fun deleteHighlight(pageIndex: Int, highlight: PdfHighlight) =
        setHighlights(pageIndex, _highlights.value[pageIndex].orEmpty().filter { it.id != highlight.id })

    fun setHighlightNote(pageIndex: Int, highlight: PdfHighlight, note: String) =
        setHighlights(pageIndex, _highlights.value[pageIndex].orEmpty().map {
            if (it.id == highlight.id) it.copy(note = note.ifBlank { null }) else it
        })

    // ── Images ───────────────────────────────────────────────────────────────

    private fun setImages(pageIndex: Int, list: List<PdfImageAnnotation>, record: Boolean = true) {
        val before = _imageAnnotations.value[pageIndex].orEmpty()
        if (before == list) return
        _imageAnnotations.update { m -> if (list.isEmpty()) m - pageIndex else m + (pageIndex to list) }
        dirtyImagePages.add(pageIndex)
        if (record) pushUndo(UndoableAction.ImagesChanged(pageIndex, before, list))
        scheduleSave()
    }

    fun insertImageAnnotation(bitmap: Bitmap, pageIndex: Int): PdfImageAnnotation {
        val page = pages.getOrNull(pageIndex)
        val aspect = bitmap.width.toFloat() / bitmap.height
        val w = 0.4f
        val h = if (page != null) w / aspect * (page.nativeWidth.toFloat() / page.nativeHeight) else w / aspect
        val rect = RectF((1f - w) / 2f, (1f - h) / 2f, (1f + w) / 2f, (1f + h) / 2f)
        val annotation = PdfImageAnnotation(nextImageId++, bitmap, rect)
        setImages(pageIndex, _imageAnnotations.value[pageIndex].orEmpty() + annotation)
        return annotation
    }

    fun moveImageAnnotation(pageIndex: Int, original: PdfImageAnnotation, moved: PdfImageAnnotation) =
        setImages(pageIndex, _imageAnnotations.value[pageIndex].orEmpty().map { if (it.id == original.id) moved else it })

    fun deleteImageAnnotation(pageIndex: Int, annotation: PdfImageAnnotation) =
        setImages(pageIndex, _imageAnnotations.value[pageIndex].orEmpty().filter { it.id != annotation.id })

    // ── Metadata / outline ───────────────────────────────────────────────────

    fun setMetadata(title: String, authors: List<String>) {
        val before = _documentMeta.value
        val after = before.copy(title = title, authors = authors)
        if (before == after) return
        pushUndo(UndoableAction.MetadataChanged(before, after))
        setMetadataInternal(after)
    }

    private fun setMetadataInternal(meta: DocumentMeta) {
        _documentMeta.value = meta
        val s = session ?: return
        s.enqueue { s.setMetadata(meta.title, meta.authors) }
        scheduleSave()
    }

    fun updateOutline(newItems: List<OutlineItem>) {
        val recomputed = PdfDocumentSession.withChildFlags(newItems)
        pushUndo(UndoableAction.OutlineChanged(_outline.value, recomputed))
        setOutlineInternal(recomputed)
    }

    private fun setOutlineInternal(items: List<OutlineItem>) {
        _outline.value = items
        val s = session ?: return
        s.enqueue { s.writeOutline(items) }
        scheduleSave()
    }

    // ── Page structure ───────────────────────────────────────────────────────

    private fun <T> Map<Int, T>.remapKeys(f: (Int) -> Int?): Map<Int, T> =
        entries.mapNotNull { (k, v) -> f(k)?.let { it to v } }.toMap()

    /**
     * Applies an index remapping to all per-page state, runs [docOp] on the document, saves,
     * and re-enables rendering once the renderer sees the new file.
     */
    private fun restructure(remap: (Int) -> Int?, newPages: List<PdfPage>, docOp: (PdfDocumentSession) -> Unit) {
        val s = session ?: return
        enqueueApplyChanges()          // pending edits land on the old page indices first
        clearUndoHistory()
        lastStroke = null
        _inkStrokes.update { it.remapKeys(remap) }
        _highlights.update { it.remapKeys(remap) }
        _imageAnnotations.update { it.remapKeys(remap) }
        _outline.value = _outline.value.mapNotNull { item -> remap(item.pageIndex)?.let { item.copy(pageIndex = it) } }
        _searchState.value = SearchState()
        updatePages { newPages }
        bitmapCache.block(remap)
        s.enqueue { docOp(s) }
        saveNow { refreshLinksAndRendering() }
    }

    private suspend fun refreshLinksAndRendering() {
        val links = coordinator.readAllLinks()
        updatePages { current ->
            if (current.size != links.size) current else current.mapIndexed { i, p -> p.copy(links = links[i]) }
        }
        bitmapCache.unblock()
    }

    fun insertPage(insertBeforeIndex: Int) {
        val current = pages
        if (current.isEmpty()) return
        val at = insertBeforeIndex.coerceIn(0, current.size)
        val ref = current[at.coerceAtMost(current.size - 1)]
        val shift: (Int) -> Int? = { if (it >= at) it + 1 else it }
        val newPages = current.map { p -> p.copy(noteLinks = p.noteLinks.map { (r, t) -> r to shift(t)!! }) }
            .toMutableList().apply { add(at, PdfPage(ref.nativeWidth, ref.nativeHeight)) }
        restructure(shift, newPages) { it.insertBlankPage(at) }
        _pendingScrollToPage.value = at
    }

    fun deletePages(pageIndices: Set<Int>) {
        val current = pages
        val sorted = pageIndices.filter { it in current.indices }.sorted()
        if (sorted.isEmpty() || sorted.size == current.size) return
        val removed = sorted.toSet()
        val remap: (Int) -> Int? = { i -> if (i in removed) null else i - sorted.count { it < i } }
        val newPages = current.filterIndexed { i, _ -> i !in removed }.map { p ->
            p.copy(noteLinks = p.noteLinks.mapNotNull { (r, t) -> remap(t)?.let { r to it } })
        }
        restructure(remap, newPages) { it.deletePages(sorted) }
    }

    fun createNotePage(pageIndex: Int, sourceRectPR: RectF, quotedText: String) {
        val s = session ?: return
        val source = pages.getOrNull(pageIndex) ?: return
        val label = positionLabel(sourceRectPR, source.nativeWidth.toFloat(), source.nativeHeight.toFloat())
        viewModelScope.launch {
            val norm = RectF(sourceRectPR.left / source.nativeWidth, sourceRectPR.top / source.nativeHeight,
                sourceRectPR.right / source.nativeWidth, sourceRectPR.bottom / source.nativeHeight)
            val pxPerPt = 3f
            val excerpt = bitmapCache.region(pageIndex, norm,
                (sourceRectPR.width() * pxPerPt).toInt().coerceAtLeast(1),
                (sourceRectPR.height() * pxPerPt).toInt().coerceAtLeast(1)) ?: return@launch
            enqueueApplyChanges()
            val noteIndex = s.run { s.createNotePage(pageIndex, sourceRectPR, excerpt, quotedText, label) }
            val outline = s.run { s.readOutline() }
            updatePages { current ->
                current.mapIndexed { i, p -> if (i == pageIndex) p.copy(noteLinks = p.noteLinks + (sourceRectPR to noteIndex)) else p } +
                    PdfPage(source.nativeWidth, source.nativeHeight, isNotePage = true)
            }
            _outline.value = outline
            saveNow { refreshLinksAndRendering() }
            _pendingScrollToPage.value = noteIndex
        }
    }

    fun removeNoteLink(sourcePageIndex: Int, notePageIndex: Int) {
        val s = session ?: return
        updatePages { current ->
            current.mapIndexed { i, p ->
                if (i != sourcePageIndex) p else p.copy(
                    noteLinks = p.noteLinks.filter { it.second != notePageIndex },
                    links = p.links.filter { l -> (l.target as? LinkTarget.Goto)?.pageNumber != notePageIndex },
                )
            }
        }
        s.enqueue { s.removeNoteLink(sourcePageIndex, notePageIndex) }
        scheduleSave()
    }

    fun removeNotePage(sourcePageIndex: Int, notePageIndex: Int) {
        val current = pages
        if (notePageIndex !in current.indices) return
        val remap: (Int) -> Int? = { i -> when { i == notePageIndex -> null; i > notePageIndex -> i - 1; else -> i } }
        val newPages = current.filterIndexed { i, _ -> i != notePageIndex }.map { p ->
            p.copy(noteLinks = p.noteLinks.mapNotNull { (r, t) -> remap(t)?.let { r to it } })
        }
        restructure(remap, newPages) { it.removeNotePage(sourcePageIndex, notePageIndex) }
    }

    private fun positionLabel(r: RectF, pageW: Float, pageH: Float): String {
        val vert = if (r.centerY() < pageH / 3f) "upper" else if (r.centerY() > pageH * 2f / 3f) "lower" else "middle"
        val horiz = if (r.centerX() < pageW / 3f) "left" else if (r.centerX() > pageW * 2f / 3f) "right" else "centre"
        return "$vert $horiz"
    }

    // ── Search ───────────────────────────────────────────────────────────────

    fun search(query: String) {
        if (query.isBlank()) { _searchState.value = SearchState(); return }
        val snapshot = pages
        viewModelScope.launch(Dispatchers.Default) {
            val lower = query.lowercase()
            val matches = mutableListOf<SearchMatch>()
            for ((pageIndex, page) in snapshot.withIndex()) {
                val words = page.words
                if (words.isEmpty()) continue
                val ranges = mutableListOf<IntRange>()
                val sb = StringBuilder()
                for (w in words) { val start = sb.length; sb.append(w.text); ranges.add(start until sb.length); sb.append(' ') }
                val text = sb.toString().lowercase()
                var idx = 0
                while (true) {
                    val found = text.indexOf(lower, idx)
                    if (found < 0) break
                    val end = found + lower.length
                    val bounds = words.indices.filter { ranges[it].first < end && ranges[it].last >= found }.map { words[it].bounds }
                    if (bounds.isNotEmpty()) matches.add(SearchMatch(pageIndex, bounds))
                    idx = found + 1
                }
            }
            _searchState.value = SearchState(matches, if (matches.isEmpty()) -1 else 0)
        }
    }

    fun nextMatch() {
        val s = _searchState.value
        if (s.matches.isNotEmpty()) _searchState.value = s.copy(currentIndex = (s.currentIndex + 1) % s.matches.size)
    }

    fun prevMatch() {
        val s = _searchState.value
        if (s.matches.isNotEmpty()) _searchState.value = s.copy(currentIndex = (s.currentIndex - 1 + s.matches.size) % s.matches.size)
    }

    fun clearSearch() { _searchState.value = SearchState() }

    // ── Closing ──────────────────────────────────────────────────────────────

    /** The user closed the document: don't reopen it on the next launch. */
    fun closeDocument() {
        flush()
        viewModelScope.launch { prefsRepo.saveLastOpenedUri(null) }
    }

    override fun onCleared() {
        val s = session
        if (s != null) {
            saveNow()
            s.enqueue { coordinator.close() }
            s.close()
            session = null
        }
        super.onCleared()
    }

    companion object {
        private const val SAVE_DEBOUNCE_MS = 1500L
        private const val MAX_UNDO = 100
        private const val SIMPLIFY_EPSILON_PT = 0.05f
        val SCRIBBLE_CONFIG = ScribbleConfig()
    }
}
