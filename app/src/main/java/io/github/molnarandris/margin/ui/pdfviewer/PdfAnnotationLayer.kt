package io.github.molnarandris.margin.ui.pdfviewer

import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.RequestDisallowInterceptTouchEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

internal data class PdfPageState(
    val page: PdfPage,
    val index: Int,
    val inkStrokes: List<InkStroke>,
    val highlights: List<PdfHighlight>,
    val imageAnnotations: List<PdfImageAnnotation>,
    val imageSelection: ImageAnnotationSelection?,
    val penColor: StrokeColor,
    val penThickness: StrokeThickness,
    val inkClipboard: List<InkStroke>?,
    val searchState: SearchState,
    val destinationHighlight: DestinationHighlight?,
)

internal class PdfPageActions(
    val onBarsVisibleToggle: () -> Unit,
    val onIsDraggingHandleChanged: (Boolean) -> Unit,
    val onLinkTap: (LinkTarget, RectF) -> Unit,
    // text
    val onAddHighlight: (List<TextChar>) -> Unit,
    val onDeleteHighlight: (PdfHighlight) -> Unit,
    val onEditHighlightNote: (PdfHighlight) -> Unit,
    val onCopyText: (String) -> Unit,
    // ink (normalized page coordinates)
    val onCommitStroke: (points: List<Offset>, timesMs: List<Float>, screenMmPerPt: Float) -> Unit,
    val onBeginErase: () -> Unit,
    val onEraseAlong: (path: List<Offset>, radius: Float) -> Unit,
    val onEndErase: () -> Unit,
    val onAddStraightLine: (start: Offset, end: Offset) -> Int,
    val onReplaceStraightLine: (strokeId: Int, start: Offset, end: Offset) -> Int?,
    val onEraseStrokes: (List<Int>) -> Unit,
    val onMoveStrokes: (List<InkStroke>, dx: Float, dy: Float) -> List<InkStroke>,
    val onRestyleStrokes: (List<InkStroke>, StrokeColor?, StrokeThickness?) -> List<InkStroke>,
    val onCopyStrokes: (List<InkStroke>) -> Unit,
    val onPasteStrokes: (center: Offset) -> Unit,
    val onReportMissedScribble: (List<InkStroke>, screenMmPerPt: Float) -> Unit,
    // regions, pages
    val onCreateNotePage: (RectF, String) -> Unit,
    val onCopyPageRegion: (RectF) -> Unit,
    val onAddPageToToc: () -> Unit,
    val onInsertPageBefore: () -> Unit,
    val onInsertPageAfter: () -> Unit,
    val onRemoveNoteLink: (notePageIndex: Int) -> Unit,
    val onRemoveNotePage: (notePageIndex: Int) -> Unit,
    // images
    val onImageSelectionChanged: (ImageAnnotationSelection?) -> Unit,
    val onCommitImage: (original: PdfImageAnnotation, updated: PdfImageAnnotation) -> Unit,
    val onDeleteImage: (PdfImageAnnotation) -> Unit,
)

/**
 * Everything drawn and handled on top of a page bitmap. Selection state is local to the
 * page (the caller keys this composable by page index).
 *
 * Input routing, in order:
 *  1. Handles and active selections (straight-line draft, region, ink, image) — Initial pass.
 *  2. Stylus → [StylusInkController] (pen, lasso, ruler line, eraser).
 *  3. Finger taps / long-presses → links, highlights, text selection, context menu.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PdfAnnotationLayer(
    state: PdfPageState,
    actions: PdfPageActions,
    modifier: Modifier = Modifier,
) {
    val page = state.page
    val density = LocalDensity.current
    var pageSize by remember { mutableStateOf(IntSize.Zero) }
    val menus: MenuRegistry = remember { mutableStateMapOf() }

    var textSelection by remember { mutableStateOf<PageTextSelection?>(null) }
    var dragChars by remember { mutableStateOf<List<TextChar>?>(null) }
    var inkSelection by remember { mutableStateOf<InkStrokeSelection?>(null) }
    var rectSelection by remember { mutableStateOf<RectSelection?>(null) }
    var draft by remember { mutableStateOf<StraightLineDraft?>(null) }
    var straightPreview by remember { mutableStateOf<Pair<Offset, Offset>?>(null) }
    var hold by remember { mutableStateOf<Triple<HoldKind, Float, Offset>?>(null) }
    var contextMenuAt by remember { mutableStateOf<Offset?>(null) }
    var noteLinkMenu by remember { mutableStateOf<Pair<RectF, Int>?>(null) }

    val stateRef = rememberUpdatedState(state)
    val actionsRef = rememberUpdatedState(actions)
    val pageSizeRef = rememberUpdatedState(pageSize)
    val handleRadius = with(density) { 24.dp.toPx() }
    val eraserRadiusPx = with(density) { 8.dp.toPx() }
    val xdpi = androidx.compose.ui.platform.LocalContext.current.resources.displayMetrics.xdpi
    /** Millimetres on screen per page point at the current zoom. */
    fun screenMmPerPt() = if (pageSizeRef.value.width == 0) 0.35f
        else pageSizeRef.value.width.toFloat() / stateRef.value.page.nativeWidth * 25.4f / xdpi

    fun pxToNorm(p: Offset) = p.toNorm(pageSizeRef.value)

    val stylusCallbacks = remember {
        object : StylusCallbacks {
            override fun onStroke(points: List<Offset>, times: List<Float>) {
                draft = null
                if (pageSizeRef.value == IntSize.Zero) return
                actionsRef.value.onCommitStroke(points.toNorm(pageSizeRef.value), times, screenMmPerPt())
            }
            override fun onLasso(points: List<Offset>) {
                val size = pageSizeRef.value
                if (size == IntSize.Zero) return
                if (isApproxRectangle(points)) {
                    rectSelection = RectSelection(stateRef.value.index, Rect(
                        points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y }))
                    return
                }
                val selected = strokesInLasso(stateRef.value.inkStrokes, points, size)
                if (selected.isNotEmpty()) {
                    inkSelection = InkStrokeSelection(stateRef.value.index, selected, computeSelectionBounds(selected, size))
                }
            }
            override fun onStraightLinePreview(start: Offset, end: Offset) { straightPreview = start to end }
            override fun onStraightLineFinished(start: Offset, end: Offset) {
                straightPreview = null
                val id = actionsRef.value.onAddStraightLine(pxToNorm(start), pxToNorm(end))
                draft = StraightLineDraft(stateRef.value.index, id, start, end)
            }
            override fun onEraseStart() = actionsRef.value.onBeginErase()
            override fun onErase(segment: List<Offset>) {
                val size = pageSizeRef.value
                if (size == IntSize.Zero) return
                actionsRef.value.onEraseAlong(segment.toNorm(size), eraserRadiusPx / size.width)
            }
            override fun onEraseEnd() = actionsRef.value.onEndErase()
            override fun onHoldProgress(kind: HoldKind?, progress: Float, at: Offset) {
                hold = kind?.let { Triple(it, progress, at) }
            }
        }
    }
    val brushWidthPx = if (pageSize.width > 0) state.penThickness.widthPt * pageSize.width / page.nativeWidth else 1f
    val brushRef = rememberUpdatedState(penBrush(state.penColor, brushWidthPx))
    val controller = remember { StylusInkController({ stylusCallbacks }, { brushRef.value }) }
    val disallowIntercept = remember { RequestDisallowInterceptTouchEvent() }

    Box(modifier = modifier
        .onSizeChanged { pageSize = it }
        // 1. Handles and active selections. Runs in the Initial pass, before the stylus
        //    controller; anything handled here is consumed so it never becomes ink.
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (menus.contains(down.position)) return@awaitEachGesture
                val isStylus = down.type == PointerType.Stylus || down.type == PointerType.Eraser
                val act = actionsRef.value
                val st = stateRef.value

                draft?.let { d ->
                    if (!isStylus) return@let
                    val mid = (d.startPx + d.endPx) / 2f
                    val target = listOf(0 to d.startPx, 1 to d.endPx, 2 to mid)
                        .filter { (_, p) -> (down.position - p).getDistance() <= handleRadius }
                        .minByOrNull { (_, p) -> (down.position - p).getDistance() }?.first
                    if (target == null) { draft = null; return@let }   // pen elsewhere: just write
                    down.consume()
                    var start = d.startPx; var end = d.endPx
                    act.onIsDraggingHandleChanged(true)
                    try {
                        dragLoop(down) { pos, delta ->
                            when (target) {
                                0 -> start = snapToCardinal(end, pos)
                                1 -> end = snapToCardinal(start, pos)
                                else -> { start += delta; end += delta }
                            }
                            draft = d.copy(startPx = start, endPx = end)
                        }
                    } finally { act.onIsDraggingHandleChanged(false) }
                    val id = act.onReplaceStraightLine(d.strokeId, pxToNorm(start), pxToNorm(end))
                    draft = if (id != null) d.copy(strokeId = id, startPx = start, endPx = end) else null
                    return@awaitEachGesture
                }

                rectSelection?.let { rs ->
                    down.consume()
                    val handle = rs.rectPx.corners().firstOrNull { (_, p) -> (down.position - p).getDistance() <= handleRadius }?.first
                    if (handle == null && !rs.rectPx.contains(down.position)) { rectSelection = null; return@awaitEachGesture }
                    var total = Offset.Zero
                    act.onIsDraggingHandleChanged(true)
                    try {
                        dragLoop(down) { _, delta ->
                            total += delta
                            rectSelection = rs.copy(rectPx = if (handle != null) rs.rectPx.resized(handle, total) else rs.rectPx.translate(total))
                        }
                    } finally { act.onIsDraggingHandleChanged(false) }
                    return@awaitEachGesture
                }

                inkSelection?.let { sel ->
                    down.consume()
                    if (!sel.bounds.translate(sel.dragOffsetPx).contains(down.position)) {
                        inkSelection = null
                        return@awaitEachGesture
                    }
                    var total = Offset.Zero
                    act.onIsDraggingHandleChanged(true)
                    try {
                        dragLoop(down) { _, delta ->
                            total += delta
                            inkSelection = inkSelection?.copy(dragOffsetPx = total)
                        }
                    } finally { act.onIsDraggingHandleChanged(false) }
                    val size = pageSizeRef.value
                    if (total != Offset.Zero && size != IntSize.Zero) {
                        val moved = act.onMoveStrokes(sel.strokes, total.x / size.width, total.y / size.height)
                        inkSelection = sel.copy(strokes = moved, bounds = sel.bounds.translate(total), dragOffsetPx = Offset.Zero)
                    }
                    return@awaitEachGesture
                }

                val imgSel = st.imageSelection
                if (imgSel != null && !isStylus) {
                    val size = pageSizeRef.value
                    val rect = imageDisplayRect(imgSel.annotation, null, Size(size.width.toFloat(), size.height.toFloat()))
                    val handle = rect.corners().firstOrNull { (_, p) -> (down.position - p).getDistance() <= handleRadius }?.first
                    down.consume()
                    if (handle == null && !rect.contains(down.position)) {
                        act.onImageSelectionChanged(null)
                        return@awaitEachGesture
                    }
                    var total = Offset.Zero
                    act.onIsDraggingHandleChanged(true)
                    try {
                        dragLoop(down) { _, delta ->
                            total += delta
                            act.onImageSelectionChanged(imgSel.copy(dragOffsetPx = total, activeHandle = handle))
                        }
                    } finally { act.onIsDraggingHandleChanged(false) }
                    if (total != Offset.Zero) {
                        val newRect = (if (handle != null) rect.resized(handle, total) else rect.translate(total))
                        val r = newRect.toNormRectF(size)
                        // keep the image on the page when moving
                        if (handle == null) {
                            val w = r.width(); val h = r.height()
                            r.left = r.left.coerceIn(0f, 1f - w); r.top = r.top.coerceIn(0f, 1f - h)
                            r.right = r.left + w; r.bottom = r.top + h
                        }
                        val updated = imgSel.annotation.copy(rectNorm = r)
                        act.onCommitImage(imgSel.annotation, updated)
                        act.onImageSelectionChanged(imgSel.copy(annotation = updated, dragOffsetPx = Offset.Zero, activeHandle = null))
                    } else {
                        act.onImageSelectionChanged(imgSel.copy(dragOffsetPx = Offset.Zero, activeHandle = null))
                    }
                    return@awaitEachGesture
                }
                // Not handled: stylus goes on to the ink controller, fingers to tap handling.
            }
        }
        // 2. Stylus ink. Claims the stylus stream on ACTION_DOWN so nothing else sees it.
        .pointerInteropFilter(disallowIntercept) { ev ->
            // Let the stylus press buttons in floating menus.
            if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN && menus.contains(Offset(ev.x, ev.y))) {
                return@pointerInteropFilter false
            }
            val claimed = controller.onTouchEvent(ev)
            if (claimed && ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) disallowIntercept(true)
            claimed
        }
    ) {
        InProgressInkHost(controller, Modifier.matchParentSize())

        // 3. Finger taps and long-presses on the page surface
        Box(Modifier.matchParentSize().pointerInput(page.links, page.words, page.noteLinks, state.highlights) {
            detectTapGestures(
                onDoubleTap = { actions.onBarsVisibleToggle() },
                onTap = { tap ->
                    if (noteLinkMenu != null || contextMenuAt != null) { noteLinkMenu = null; contextMenuAt = null; return@detectTapGestures }
                    if (textSelection != null) { textSelection = null; return@detectTapGestures }
                    if (pageSize == IntSize.Zero) return@detectTapGestures
                    noteLinkHit(page, pageSize, tap, 10.dp.toPx())?.let { (r, target) ->
                        actions.onLinkTap(LinkTarget.Goto(target, 0f, 0f, 0f), r); return@detectTapGestures
                    }
                    val prX = tap.x / pageSize.width * page.nativeWidth
                    val prY = tap.y / pageSize.height * page.nativeHeight
                    state.highlights.firstOrNull { h -> h.note != null && h.hits(prX, prY) }?.let {
                        actions.onEditHighlightNote(it); return@detectTapGestures
                    }
                    val link = page.links.firstOrNull { l -> l.bounds.any { it.contains(prX, prY) } }
                    if (link != null) actions.onLinkTap(link.target, link.bounds.first())
                },
                onLongPress = { at ->
                    if (pageSize == IntSize.Zero) return@detectTapGestures
                    noteLinkHit(page, pageSize, at, 10.dp.toPx())?.let { noteLinkMenu = it; return@detectTapGestures }
                    if (state.imageSelection == null) {
                        val size = Size(pageSize.width.toFloat(), pageSize.height.toFloat())
                        state.imageAnnotations.lastOrNull { imageDisplayRect(it, null, size).contains(at) }?.let {
                            actions.onImageSelectionChanged(ImageAnnotationSelection(state.index, it)); return@detectTapGestures
                        }
                    }
                    val prX = at.x / pageSize.width * page.nativeWidth
                    val prY = at.y / pageSize.height * page.nativeHeight
                    state.highlights.firstOrNull { it.hits(prX, prY) }?.let { h ->
                        val chars = page.words.flatMap { it.chars }.filter { c ->
                            h.bounds.any { r -> c.bounds.right > r.left && c.bounds.left < r.right &&
                                c.bounds.top > r.top && c.bounds.top - c.bounds.height() < r.bottom }
                        }
                        textSelection = PageTextSelection(state.index, chars, h); return@detectTapGestures
                    }
                    val word = page.words.firstOrNull { w ->
                        prX >= w.bounds.left && prX <= w.bounds.right && prY >= w.bounds.top - w.bounds.height() && prY <= w.bounds.bottom
                    }
                    if (word != null) textSelection = PageTextSelection(state.index, word.chars)
                    else contextMenuAt = at
                },
            )
        })

        HighlightsCanvas(page, state.highlights)
        NoteLinksCanvas(page)
        state.destinationHighlight?.takeIf { it.pageIndex == state.index }?.let { d ->
            Canvas(Modifier.matchParentSize()) {
                drawCircle(Color(0xFFFF9999), 24.dp.toPx(),
                    Offset(d.x / page.nativeWidth * size.width, d.y / page.nativeHeight * size.height), blendMode = BlendMode.Multiply)
            }
        }
        SearchMatchesCanvas(page, state.index, state.searchState)
        ImagesCanvas(state.imageAnnotations, state.imageSelection)

        val sel = inkSelection
        CommittedInkCanvas(
            strokes = state.inkStrokes,
            page = page,
            selectedIds = sel?.strokes?.map { it.id }?.toSet().orEmpty(),
            selectionOffsetPx = sel?.dragOffsetPx ?: Offset.Zero,
            draft = draft,
            modifier = Modifier.matchParentSize(),
        )
        straightPreview?.let { (a, b) ->
            Canvas(Modifier.matchParentSize()) {
                drawLine(state.penColor.composeColor, a, b, strokeWidth = brushWidthPx, cap = StrokeCap.Round)
            }
        }
        hold?.let { (k, p, at) -> HoldProgressIndicator(k, p, at, Modifier.matchParentSize()) }

        // ── Overlays and menus ───────────────────────────────────────────────
        draft?.let { StraightLineHandles(it) }
        state.imageSelection?.let { imgSel ->
            ImageSelectionOverlay(imgSel, pageSize, menus) {
                actions.onDeleteImage(imgSel.annotation)
                actions.onImageSelectionChanged(null)
            }
        }
        sel?.let { s ->
            InkSelectionOverlay(
                selection = s, pageSize = pageSize, registry = menus,
                onRestyle = { c, t -> inkSelection = s.copy(strokes = actions.onRestyleStrokes(s.strokes, c, t)) },
                onCopy = { actions.onCopyStrokes(s.strokes) },
                onCut = { actions.onCopyStrokes(s.strokes); actions.onEraseStrokes(s.strokes.map { it.id }); inkSelection = null },
                onDelete = { actions.onEraseStrokes(s.strokes.map { it.id }); inkSelection = null },
                onWasScribble = { actions.onReportMissedScribble(s.strokes, screenMmPerPt()); inkSelection = null },
            )
        }
        rectSelection?.let { rs ->
            RectSelectionOverlay(
                selection = rs, pageSize = pageSize, registry = menus,
                onCopy = { actions.onCopyPageRegion(rs.rectPx.toPrRectF(pageSize, page)); rectSelection = null },
                onCreateExcerpt = { actions.onCreateNotePage(rs.rectPx.toPrRectF(pageSize, page), ""); rectSelection = null },
            )
        }
        textSelection?.let { ts ->
            TextSelectionLayer(
                page = page, sel = ts, dragChars = dragChars, pageSize = pageSize, registry = menus,
                actions = TextSelectionActions(
                    onSelectionChanged = { textSelection = it },
                    onDragCharsChanged = { dragChars = it },
                    onIsDraggingHandleChanged = actions.onIsDraggingHandleChanged,
                    onAddHighlight = actions.onAddHighlight,
                    onDeleteHighlight = actions.onDeleteHighlight,
                    onEditHighlightNote = actions.onEditHighlightNote,
                    onCreateNotePage = actions.onCreateNotePage,
                    onCopy = actions.onCopyText,
                ),
            )
        }
        noteLinkMenu?.let { (r, noteIdx) ->
            val anchor = Rect(Offset(r.right / page.nativeWidth * pageSize.width, r.top / page.nativeHeight * pageSize.height), 1f)
            FloatingMenu("note-link", anchor, pageSize, menus) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { actions.onRemoveNoteLink(noteIdx); noteLinkMenu = null }) { Text("Remove link") }
                    Box(Modifier.width(1.dp).height(24.dp).background(MaterialTheme.colorScheme.outlineVariant))
                    TextButton(onClick = { actions.onRemoveNotePage(noteIdx); noteLinkMenu = null }) { Text("Remove with note page") }
                }
            }
        }
        contextMenuAt?.let { at ->
            FloatingMenu("page-context", Rect(at, 1f), pageSize, menus) {
                Row(modifier = Modifier.padding(horizontal = 4.dp)) {
                    IconButton(onClick = { contextMenuAt = null; actions.onAddPageToToc() }) {
                        Icon(Icons.Default.BookmarkAdd, contentDescription = "Add to table of contents")
                    }
                    IconButton(onClick = { contextMenuAt = null; actions.onInsertPageBefore() }) { InsertPageIcon(before = true) }
                    IconButton(onClick = { contextMenuAt = null; actions.onInsertPageAfter() }) { InsertPageIcon(before = false) }
                    if (!state.inkClipboard.isNullOrEmpty()) {
                        IconButton(onClick = { contextMenuAt = null; actions.onPasteStrokes(at.toNorm(pageSize)) }) {
                            Icon(Icons.Default.ContentPaste, contentDescription = "Paste")
                        }
                    }
                }
            }
        }
    }
}

/** Follows the pointer that went [down] until it lifts, reporting position and delta. */
private suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.dragLoop(
    down: PointerInputChange,
    onDrag: (position: Offset, delta: Offset) -> Unit,
) {
    var prev = down.position
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val change = event.changes.firstOrNull { it.id == down.id } ?: break
        change.consume()
        if (change.position != prev) {
            onDrag(change.position, change.position - prev)
            prev = change.position
        }
        if (!change.pressed) break
    }
}

private fun PdfHighlight.hits(prX: Float, prY: Float) = bounds.any { r ->
    r.left <= prX && prX <= r.right && r.top <= prY && prY <= r.bottom + r.height() * 0.3f
}

private fun noteLinkHit(page: PdfPage, pageSize: IntSize, at: Offset, radiusPx: Float): Pair<RectF, Int>? =
    page.noteLinks.firstOrNull { (r, _) ->
        val c = Offset(r.right / page.nativeWidth * pageSize.width, r.top / page.nativeHeight * pageSize.height)
        (at - c).getDistance() <= radiusPx
    }

@Composable
private fun androidx.compose.foundation.layout.BoxScope.HighlightsCanvas(page: PdfPage, highlights: List<PdfHighlight>) {
    if (highlights.isEmpty()) return
    val (r, g, b) = AnnotationColors.highlight
    val color = Color(r, g, b)
    Canvas(Modifier.matchParentSize()) {
        highlights.forEach { h ->
            h.bounds.forEach { rr ->
                val l = rr.left / page.nativeWidth * size.width
                val t = rr.top / page.nativeHeight * size.height
                drawRect(color, Offset(l, t),
                    Size(rr.right / page.nativeWidth * size.width - l, rr.bottom / page.nativeHeight * size.height - t),
                    blendMode = BlendMode.Multiply)
            }
        }
        highlights.forEach { h ->
            if (h.note == null) return@forEach
            val fb = h.bounds.firstOrNull() ?: return@forEach
            drawCircle(Color(0xFFFF9800), 5.dp.toPx(),
                Offset(fb.right / page.nativeWidth * size.width, fb.top / page.nativeHeight * size.height))
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.NoteLinksCanvas(page: PdfPage) {
    if (page.noteLinks.isEmpty()) return
    Canvas(Modifier.matchParentSize()) {
        page.noteLinks.forEach { (r, _) ->
            val l = r.left / page.nativeWidth * size.width
            val t = r.top / page.nativeHeight * size.height
            val rr = r.right / page.nativeWidth * size.width
            val b = r.bottom / page.nativeHeight * size.height
            drawRect(Color(0xFF1E88E5).copy(alpha = 0.35f), Offset(l, t), Size(rr - l, b - t),
                style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f)))
            drawCircle(Color(0xFF1E88E5), 10.dp.toPx(), Offset(rr, t))
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.SearchMatchesCanvas(page: PdfPage, index: Int, search: SearchState) {
    val matches = search.matches.filter { it.pageIndex == index }
    if (matches.isEmpty()) return
    val current = search.matches.getOrNull(search.currentIndex)
    Canvas(Modifier.matchParentSize()) {
        matches.forEach { m ->
            val color = if (m === current) Color(0xFF00C853) else Color(0xFFB9F6CA)
            m.wordBounds.forEach { r ->
                val l = r.left / page.nativeWidth * size.width
                val t = (r.top - r.height()) / page.nativeHeight * size.height
                drawRect(color, Offset(l, t),
                    Size(r.right / page.nativeWidth * size.width - l, r.top / page.nativeHeight * size.height - t),
                    blendMode = BlendMode.Multiply)
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.ImagesCanvas(
    images: List<PdfImageAnnotation>, selection: ImageAnnotationSelection?,
) {
    if (images.isEmpty()) return
    Canvas(Modifier.matchParentSize()) {
        images.forEach { img ->
            val r = imageDisplayRect(img, selection, size)
            drawImage(
                img.bitmap.asImageBitmap(),
                dstOffset = IntOffset(r.left.toInt(), r.top.toInt()),
                dstSize = IntSize(r.width.toInt().coerceAtLeast(1), r.height.toInt().coerceAtLeast(1)),
            )
        }
    }
}

@Composable
private fun InsertPageIcon(before: Boolean) {
    val color = MaterialTheme.colorScheme.onSurface
    Canvas(modifier = Modifier.width(34.dp).height(26.dp)) {
        val rectW = size.width * 0.48f
        val gap = size.width * 0.08f
        val (lineX, rectLeft) = if (before) 0f to gap + 2f else (rectW + gap + 2f) to 0f
        drawLine(color, Offset(lineX, 0f), Offset(lineX, size.height), strokeWidth = 2.dp.toPx())
        drawRect(color, Offset(rectLeft, 0f), Size(rectW, size.height), style = Stroke(1.5.dp.toPx()))
        val cx = rectLeft + rectW / 2f; val cy = size.height / 2f; val arm = rectW * 0.25f
        drawLine(color, Offset(cx - arm, cy), Offset(cx + arm, cy), strokeWidth = 1.5.dp.toPx())
        drawLine(color, Offset(cx, cy - arm), Offset(cx, cy + arm), strokeWidth = 1.5.dp.toPx())
    }
}

/** Colours shared between on-screen rendering and the saved annotations. */
internal object AnnotationColors {
    val highlight: Triple<Float, Float, Float> get() = io.github.molnarandris.margin.data.AnnotationCodec.HIGHLIGHT_RGB
        .let { Triple(it[0], it[1], it[2]) }
}
