package io.github.molnarandris.margin.ui.pdfviewer

import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ReportProblem
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal data class PageTextSelection(
    val pageIndex: Int,
    val selectedChars: List<TextChar>,
    val existingHighlight: PdfHighlight? = null
)

internal data class InkStrokeSelection(
    val pageIndex: Int,
    val strokes: List<InkStroke>,
    val bounds: Rect,
    val dragOffsetPx: Offset = Offset.Zero
)

internal enum class ResizeHandle { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

internal data class ImageAnnotationSelection(
    val pageIndex: Int,
    val annotation: PdfImageAnnotation,
    val dragOffsetPx: Offset = Offset.Zero,
    val activeHandle: ResizeHandle? = null,
)

internal data class RectSelection(val pageIndex: Int, val rectPx: Rect)

internal data class StraightLineDraft(
    val pageIndex: Int,
    val strokeId: Int,
    val startPx: Offset,
    val endPx: Offset,
)

internal data class DestinationHighlight(val pageIndex: Int, val x: Float, val y: Float)

internal val SelectionCyan = Color(0xFF00BCD4)

/** Bounds of the floating menus currently shown on a page (page pixels), by key. */
internal typealias MenuRegistry = SnapshotStateMap<String, Rect>

internal fun MenuRegistry.contains(p: Offset) = values.any { it.contains(p) }

/**
 * A small card placed centred above [anchor] (page pixels), or below it when there is no
 * room above. Registers its bounds in [registry] so page gestures can let taps through.
 */
@Composable
internal fun FloatingMenu(
    key: String,
    anchor: Rect,
    pageSize: IntSize,
    registry: MenuRegistry,
    content: @Composable () -> Unit,
) {
    var menuSize by remember { mutableStateOf(IntSize.Zero) }
    val gap = with(LocalDensity.current) { 8.dp.roundToPx() }
    DisposableEffect(key) { onDispose { registry.remove(key) } }
    Box(
        modifier = Modifier
            .offset {
                val x = (anchor.center.x - menuSize.width / 2f).roundToInt()
                    .coerceIn(0, (pageSize.width - menuSize.width).coerceAtLeast(0))
                val above = (anchor.top - gap - menuSize.height).roundToInt()
                val y = if (above >= 0) above else (anchor.bottom + gap).roundToInt()
                    .coerceAtMost((pageSize.height - menuSize.height).coerceAtLeast(0))
                IntOffset(x, y)
            }
            .onGloballyPositioned {
                menuSize = it.size
                registry[key] = it.boundsInParent()
            }
    ) {
        Card(
            elevation = CardDefaults.cardElevation(4.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White),
        ) { content() }
    }
}

internal fun DrawScope.drawSelectionRect(r: Rect) = drawRect(
    color = SelectionCyan,
    topLeft = r.topLeft,
    size = r.size,
    style = Stroke(2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 6f), 0f)),
)

internal fun DrawScope.drawHandle(center: Offset, radius: Float = 7.dp.toPx()) {
    drawCircle(Color.White, radius, center)
    drawCircle(SelectionCyan, radius, center, style = Stroke(2.dp.toPx()))
}

internal fun Rect.corners() = listOf(
    ResizeHandle.TOP_LEFT to topLeft, ResizeHandle.TOP_RIGHT to topRight,
    ResizeHandle.BOTTOM_LEFT to bottomLeft, ResizeHandle.BOTTOM_RIGHT to bottomRight,
)

internal fun Rect.resized(handle: ResizeHandle, delta: Offset, minSize: Float = 20f): Rect = when (handle) {
    ResizeHandle.TOP_LEFT -> Rect((left + delta.x).coerceAtMost(right - minSize), (top + delta.y).coerceAtMost(bottom - minSize), right, bottom)
    ResizeHandle.TOP_RIGHT -> Rect(left, (top + delta.y).coerceAtMost(bottom - minSize), (right + delta.x).coerceAtLeast(left + minSize), bottom)
    ResizeHandle.BOTTOM_LEFT -> Rect((left + delta.x).coerceAtMost(right - minSize), top, right, (bottom + delta.y).coerceAtLeast(top + minSize))
    ResizeHandle.BOTTOM_RIGHT -> Rect(left, top, (right + delta.x).coerceAtLeast(left + minSize), (bottom + delta.y).coerceAtLeast(top + minSize))
}

/** Image's current on-screen rect, including an in-progress move or resize. */
internal fun imageDisplayRect(img: PdfImageAnnotation, sel: ImageAnnotationSelection?, pageSize: Size): Rect {
    val r = img.rectNorm
    val base = Rect(r.left * pageSize.width, r.top * pageSize.height, r.right * pageSize.width, r.bottom * pageSize.height)
    if (sel == null || sel.annotation.id != img.id) return base
    return when (val h = sel.activeHandle) {
        null -> base.translate(sel.dragOffsetPx)
        else -> base.resized(h, sel.dragOffsetPx)
    }
}

internal fun Rect.toNormRectF(pageSize: IntSize) =
    RectF(left / pageSize.width, top / pageSize.height, right / pageSize.width, bottom / pageSize.height)

internal fun Rect.toPrRectF(pageSize: IntSize, page: PdfPage) = RectF(
    left / pageSize.width * page.nativeWidth, top / pageSize.height * page.nativeHeight,
    right / pageSize.width * page.nativeWidth, bottom / pageSize.height * page.nativeHeight,
)

// ── Ink selection ────────────────────────────────────────────────────────────

@Composable
internal fun BoxScope.InkSelectionOverlay(
    selection: InkStrokeSelection,
    pageSize: IntSize,
    registry: MenuRegistry,
    onRestyle: (StrokeColor?, StrokeThickness?) -> Unit,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onDelete: () -> Unit,
    onWasScribble: () -> Unit,
) {
    val b = selection.bounds.translate(selection.dragOffsetPx)
    Canvas(Modifier.matchParentSize()) { drawSelectionRect(b) }
    FloatingMenu("ink-selection", b, pageSize, registry) {
        val selColor = selection.strokes.map { it.color }.toSet().singleOrNull()
        val selThickness = selection.strokes.map { it.thickness }.toSet().singleOrNull()
        Column {
            Row(
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                StrokeThickness.entries.forEach { t ->
                    StyleChip(selected = selThickness == t, onClick = { onRestyle(null, t) }) {
                        Box(Modifier.size(18.dp, thicknessPreviewHeight(t)).background(Color.Black))
                    }
                }
                Box(Modifier.size(1.dp, 20.dp).background(MaterialTheme.colorScheme.outlineVariant))
                StrokeColor.entries.forEach { c ->
                    StyleChip(selected = selColor == c, onClick = { onRestyle(c, null) }) {
                        Box(Modifier.size(16.dp).background(c.composeColor, RoundedCornerShape(50)))
                    }
                }
            }
            Row(modifier = Modifier.padding(horizontal = 4.dp)) {
                IconButton(onClick = onCopy) { Icon(Icons.Default.ContentCopy, contentDescription = "Copy") }
                IconButton(onClick = onCut) { Icon(Icons.Default.ContentCut, contentDescription = "Cut") }
                IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, contentDescription = "Delete") }
                IconButton(onClick = onWasScribble) {
                    Icon(Icons.Default.ReportProblem, contentDescription = "This was a scribble: erase and report")
                }
            }
        }
    }
}

internal fun thicknessPreviewHeight(t: StrokeThickness) = when (t) {
    StrokeThickness.THIN -> 1.5.dp
    StrokeThickness.MEDIUM -> 3.dp
    StrokeThickness.THICK -> 6.dp
}

@Composable
internal fun StyleChip(selected: Boolean, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(Modifier.size(32.dp).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        if (selected) Box(Modifier.size(26.dp).border(1.5.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(35)))
        content()
    }
}

// ── Rect (region) selection ─────────────────────────────────────────────────

@Composable
internal fun BoxScope.RectSelectionOverlay(
    selection: RectSelection,
    pageSize: IntSize,
    registry: MenuRegistry,
    onCopy: () -> Unit,
    onCreateExcerpt: () -> Unit,
) {
    val r = selection.rectPx
    Canvas(Modifier.matchParentSize()) {
        drawSelectionRect(r)
        r.corners().forEach { (_, p) -> drawHandle(p) }
    }
    FloatingMenu("rect-selection", r, pageSize, registry) {
        Row(modifier = Modifier.padding(horizontal = 4.dp)) {
            IconButton(onClick = onCopy) { Icon(Icons.Default.ContentCopy, contentDescription = "Copy region as image") }
            TextButton(onClick = onCreateExcerpt) { Text("Create excerpt") }
        }
    }
}

// ── Images ──────────────────────────────────────────────────────────────────

@Composable
internal fun BoxScope.ImageSelectionOverlay(
    selection: ImageAnnotationSelection,
    pageSize: IntSize,
    registry: MenuRegistry,
    onDelete: () -> Unit,
) {
    val rect = imageDisplayRect(selection.annotation, selection, Size(pageSize.width.toFloat(), pageSize.height.toFloat()))
    Canvas(Modifier.matchParentSize()) {
        drawSelectionRect(rect)
        rect.corners().forEach { (_, p) -> drawHandle(p, 10.dp.toPx()) }
    }
    FloatingMenu("image-selection", rect, pageSize, registry) {
        IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, contentDescription = "Delete image") }
    }
}

// ── Straight line handles ───────────────────────────────────────────────────

@Composable
internal fun BoxScope.StraightLineHandles(draft: StraightLineDraft) {
    Canvas(Modifier.matchParentSize()) {
        drawHandle(draft.startPx)
        drawHandle(draft.endPx)
        drawHandle((draft.startPx + draft.endPx) / 2f)
    }
}
