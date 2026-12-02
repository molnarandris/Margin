package io.github.molnarandris.margin.ui.pdfviewer

import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import java.io.File
import java.util.UUID

sealed class LinkTarget {
    data class Url(val uri: Uri) : LinkTarget()
    data class Goto(val pageNumber: Int, val x: Float, val y: Float, val zoom: Float) : LinkTarget()
}

data class PdfLink(val bounds: List<RectF>, val target: LinkTarget)

/**
 * A highlight annotation. [id] is the annotation's /NM, which is stable across edits
 * (unlike its position in the page's annotation array).
 */
data class PdfHighlight(
    val id: String,
    val bounds: List<RectF>,    // PR space; one rect per line
    val note: String? = null,   // PDF /Contents; null = no note
)

data class SearchMatch(
    val pageIndex: Int,
    val wordBounds: List<RectF>   // PR space, one rect per matching word
)

data class SearchState(
    val matches: List<SearchMatch> = emptyList(),
    val currentIndex: Int = -1    // -1 = no results
)

data class OutlineItem(val title: String, val pageIndex: Int, val level: Int, val hasChildren: Boolean = false)

enum class StrokeColor(val composeColor: Color, val pdfRgb: FloatArray) {
    BLACK(Color.Black,               floatArrayOf(0f, 0f, 0f)),
    RED  (Color(0xFFE53935.toInt()), floatArrayOf(0.898f, 0.224f, 0.208f)),
    GREEN(Color(0xFF43A047.toInt()), floatArrayOf(0.263f, 0.627f, 0.278f)),
    BLUE (Color(0xFF1E88E5.toInt()), floatArrayOf(0.118f, 0.533f, 0.898f));

    companion object {
        fun nearest(r: Float, g: Float, b: Float): StrokeColor = entries.minBy { c ->
            val dr = c.pdfRgb[0] - r; val dg = c.pdfRgb[1] - g; val db = c.pdfRgb[2] - b
            dr * dr + dg * dg + db * db
        }
    }
}

enum class StrokeThickness(val multiplier: Float) {
    THIN(0.5f), MEDIUM(1.0f), THICK(2.5f);

    /** Line width in PDF points. The same value is used on screen and in the saved file. */
    val widthPt: Float get() = multiplier * BASE_STROKE_WIDTH_PT

    companion object {
        const val BASE_STROKE_WIDTH_PT = 1.0f

        fun nearest(widthPt: Float): StrokeThickness =
            entries.minBy { kotlin.math.abs(it.widthPt - widthPt) }
    }
}

/**
 * One pen stroke. [points] are normalized page coordinates (0–1, y = 0 at the top).
 *
 * [groupId] is the /NM of the PDF Ink annotation the stroke is stored in. Strokes written
 * in quick succession share a group (roughly one word), so a collaborator's viewer or an AI
 * sees one annotation per written unit rather than one per pen-lift.
 */
data class InkStroke(
    val id: Int,
    val points: List<Offset>,
    val color: StrokeColor = StrokeColor.BLACK,
    val thickness: StrokeThickness = StrokeThickness.MEDIUM,
    val groupId: String = newInkGroupId(),
    val createdAt: Long = 0L,   // epoch ms when drawn in this session; 0 = loaded from the file
)

fun newInkGroupId(): String = "margin-ink-" + UUID.randomUUID()
fun newHighlightId(): String = "margin-hl-" + UUID.randomUUID()

data class PdfImageAnnotation(
    val id: Int,
    val bitmap: Bitmap,
    val rectNorm: RectF, // left, top, right, bottom in 0–1 page coords (y=0 at top)
)

/** Static (non-annotation) page data. Bitmaps live in [PageBitmapCache], not here. */
data class PdfPage(
    val nativeWidth: Int,
    val nativeHeight: Int,
    val links: List<PdfLink> = emptyList(),
    val words: List<TextWord> = emptyList(),
    val noteLinks: List<Pair<RectF, Int>> = emptyList(),  // bounds (PR space) → note page index
    val isNotePage: Boolean = false,
)

data class DocumentMeta(
    val title: String = "",
    val authors: List<String> = emptyList(),
    val createdAt: Long = 0L,
)

sealed class PdfViewerUiState {
    object Loading : PdfViewerUiState()
    data class Ready(val pages: List<PdfPage>) : PdfViewerUiState()
    data class Error(val message: String) : PdfViewerUiState()
    data class CorruptedWithBackup(val backupFile: File, val uri: Uri) : PdfViewerUiState()
}
