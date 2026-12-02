package io.github.molnarandris.margin.ui.pdfviewer

import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.automirrored.filled.StickyNote2
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

internal class TextSelectionActions(
    val onSelectionChanged: (PageTextSelection?) -> Unit,
    val onDragCharsChanged: (List<TextChar>?) -> Unit,
    val onIsDraggingHandleChanged: (Boolean) -> Unit,
    val onAddHighlight: (List<TextChar>) -> Unit,
    val onDeleteHighlight: (PdfHighlight) -> Unit,
    val onEditHighlightNote: (PdfHighlight) -> Unit,
    val onCreateNotePage: (RectF, String) -> Unit,
    val onCopy: (String) -> Unit,
)

/** Selection highlight, drag handles and the action popup for a text selection. */
@Composable
internal fun BoxScope.TextSelectionLayer(
    page: PdfPage,
    sel: PageTextSelection,
    dragChars: List<TextChar>?,
    pageSize: IntSize,
    registry: MenuRegistry,
    actions: TextSelectionActions,
) {
    val displayed = dragChars ?: sel.selectedChars
    val overlayChars = if (sel.existingHighlight != null) sel.selectedChars else displayed
    val dragCharsRef = rememberUpdatedState(dragChars)
    fun sx(x: Float) = x / page.nativeWidth * pageSize.width
    fun sy(y: Float) = y / page.nativeHeight * pageSize.height

    Canvas(Modifier.matchParentSize()) {
        groupIntoLines(overlayChars).forEach { line ->
            val l = sx(line.minOf { it.bounds.left })
            val t = sy(line.minOf { it.bounds.top - it.bounds.height() * 1.6f })
            val r = sx(line.maxOf { it.bounds.right })
            val b = sy(line.maxOf { it.bounds.top + it.bounds.height() * 0.5f })
            drawRect(Color(0xFFBBDEFB), Offset(l, t), Size(r - l, b - t), blendMode = BlendMode.Multiply)
        }
        if (sel.existingHighlight == null) {
            val handleR = 10.dp.toPx()
            fun teardrop(cx: Float, cy: Float) {
                val bodyY = cy + handleR * 1.5f
                val path = Path().apply {
                    moveTo(cx, cy)
                    cubicTo(cx + handleR * 0.4f, cy + handleR * 0.3f, cx + handleR, bodyY - handleR * 0.5f, cx + handleR, bodyY)
                    arcTo(Rect(cx - handleR, bodyY - handleR, cx + handleR, bodyY + handleR), 0f, 180f, false)
                    cubicTo(cx - handleR, bodyY - handleR * 0.5f, cx - handleR * 0.4f, cy + handleR * 0.3f, cx, cy)
                    close()
                }
                drawPath(path, Color(0xFF1565C0))
            }
            firstChar(displayed)?.let { teardrop(sx(it.bounds.left), sy(it.bounds.bottom)) }
            lastChar(displayed)?.let { teardrop(sx(it.bounds.right), sy(it.bounds.bottom)) }
        }
    }

    // Handle dragging (and tap-outside to clear)
    Box(Modifier.matchParentSize().pointerInput(sel, pageSize) {
        val touchThresh = 32.dp.toPx()
        val handleOffsetY = 10.dp.toPx() * 1.5f
        awaitEachGesture {
            val current = dragCharsRef.value ?: sel.selectedChars
            val first = firstChar(current) ?: return@awaitEachGesture
            val last = lastChar(current) ?: return@awaitEachGesture
            val down = awaitFirstDown(requireUnconsumed = false)
            if (registry.contains(down.position)) return@awaitEachGesture
            val start = Offset(sx(first.bounds.left), sy(first.bounds.bottom) + handleOffsetY)
            val end = Offset(sx(last.bounds.right), sy(last.bounds.bottom) + handleOffsetY)
            val dStart = (down.position - start).getDistance()
            val dEnd = (down.position - end).getDistance()
            if (sel.existingHighlight != null || (dStart >= touchThresh && dEnd >= touchThresh)) {
                actions.onSelectionChanged(null)
                return@awaitEachGesture
            }
            val draggingStart = dStart < touchThresh && (dEnd >= touchThresh || dStart <= dEnd)
            // Anchor the touch to the grabbed character so the drag never jumps rows.
            val anchorScreenY = down.position.y
            val anchorPdfY = if (draggingStart) first.bounds.centerY() else last.bounds.centerY()
            down.consume()
            val allChars = page.words.flatMap { it.chars }
            val lines = groupIntoLines(allChars)
            var lastDrag: List<TextChar>? = null
            actions.onIsDraggingHandleChanged(true)
            try {
                do {
                    val event = awaitPointerEvent()
                    event.changes.forEach { it.consume() }
                    val pos = event.changes.firstOrNull()?.position ?: continue
                    val prX = pos.x / pageSize.width * page.nativeWidth
                    val prY = (pos.y - anchorScreenY) / pageSize.height * page.nativeHeight + anchorPdfY
                    val nearest = allChars.minByOrNull { c ->
                        val dx = c.bounds.centerX() - prX; val dy = c.bounds.centerY() - prY
                        dx * dx + dy * dy
                    } ?: continue
                    val fixed = if (draggingStart) sel.selectedChars.last() else sel.selectedChars.first()
                    val fixedLine = lines.indexOfFirst { fixed in it }
                    val nearestLine = lines.indexOfFirst { nearest in it }
                    val crossed = if (draggingStart) nearestLine > fixedLine else nearestLine < fixedLine
                    val clamped = if (fixedLine >= 0 && crossed)
                        lines[fixedLine].minByOrNull { kotlin.math.abs(it.bounds.centerX() - nearest.bounds.centerX()) } ?: nearest
                    else nearest
                    val chars = charsBetween(clamped, fixed, allChars)
                    lastDrag = chars
                    actions.onDragCharsChanged(chars)
                } while (event.changes.any { it.pressed })
            } finally {
                actions.onIsDraggingHandleChanged(false)
            }
            lastDrag?.let {
                actions.onSelectionChanged(sel.copy(selectedChars = it))
                actions.onDragCharsChanged(null)
            }
        }
    })

    if (displayed.isEmpty()) return
    val anchor = Rect(
        sx(displayed.minOf { it.bounds.left }), sy(displayed.minOf { it.bounds.top - it.bounds.height() }),
        sx(displayed.maxOf { it.bounds.right }), sy(displayed.maxOf { it.bounds.bottom }),
    )
    FloatingMenu("text-selection", anchor, pageSize, registry) {
        Row(modifier = Modifier.padding(horizontal = 4.dp)) {
            val h = sel.existingHighlight
            IconButton(onClick = {
                if (h == null) actions.onAddHighlight(sel.selectedChars) else actions.onDeleteHighlight(h)
                actions.onSelectionChanged(null)
            }) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.size(28.dp).background(Color(0xFFFFEB3B), RoundedCornerShape(4.dp)),
                ) {
                    Text("A", style = MaterialTheme.typography.titleMedium,
                        color = if (h == null) Color.Unspecified else Color(0xFF9E9E9E))
                }
            }
            if (h != null) {
                IconButton(onClick = { actions.onEditHighlightNote(h) }) {
                    Icon(Icons.AutoMirrored.Filled.StickyNote2, contentDescription = "Add note")
                }
                IconButton(onClick = {
                    val (rect, quote) = notePageRegion(page, sel.selectedChars)
                    actions.onCreateNotePage(rect, quote)
                }) {
                    Icon(Icons.AutoMirrored.Filled.NoteAdd, contentDescription = "Add note page")
                }
            }
            IconButton(onClick = {
                actions.onCopy(selectedText(page.words, sel.selectedChars))
                actions.onSelectionChanged(null)
            }) {
                Icon(Icons.Default.ContentCopy, contentDescription = "Copy")
            }
        }
    }
}

private fun firstChar(chars: List<TextChar>) = chars.minWithOrNull(compareBy({ it.bounds.top }, { it.bounds.left }))
private fun lastChar(chars: List<TextChar>) = chars.maxWithOrNull(compareBy({ it.bounds.bottom }, { it.bounds.right }))

/** Chars in extraction (reading) order between [a] and [b], inclusive. */
private fun charsBetween(a: TextChar, b: TextChar, allChars: List<TextChar>): List<TextChar> {
    val i = allChars.indexOf(a); val j = allChars.indexOf(b)
    if (i < 0 || j < 0) return listOf(a)
    return allChars.subList(minOf(i, j), maxOf(i, j) + 1)
}

/** Region (PR space) of the full lines around a highlight, plus its text, for a note page. */
private fun notePageRegion(page: PdfPage, chars: List<TextChar>): Pair<RectF, String> {
    val lineH = chars.map { it.bounds.height() }.average().toFloat()
    val set = chars.toHashSet()
    val baselines = page.words.filter { w -> w.chars.any { it in set } }.map { it.bounds.top }
    val lineWords = if (baselines.isEmpty()) emptyList() else page.words.filter { w ->
        w.bounds.top >= baselines.min() - lineH * 0.5f && w.bounds.top <= baselines.max() + lineH * 0.5f
    }
    val left = lineWords.minOfOrNull { it.bounds.left } ?: chars.minOf { it.bounds.left }
    val right = lineWords.maxOfOrNull { it.bounds.right } ?: chars.maxOf { it.bounds.right }
    val top = chars.minOf { it.bounds.top - it.bounds.height() }
    val bottom = chars.maxOf { it.bounds.top }
    return RectF(left, top - lineH * 2f, right, bottom + lineH * 2f) to selectedText(page.words, chars)
}
