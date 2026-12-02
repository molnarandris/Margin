package io.github.molnarandris.margin.data

import android.graphics.BitmapFactory
import android.graphics.RectF
import androidx.compose.ui.geometry.Offset
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationUnknown
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination
import com.tom_roush.pdfbox.util.DateConverter
import io.github.molnarandris.margin.ui.pdfviewer.InkStroke
import io.github.molnarandris.margin.ui.pdfviewer.PdfHighlight
import io.github.molnarandris.margin.ui.pdfviewer.PdfImageAnnotation
import io.github.molnarandris.margin.ui.pdfviewer.StrokeColor
import io.github.molnarandris.margin.ui.pdfviewer.StrokeThickness
import io.github.molnarandris.margin.ui.pdfviewer.newHighlightId
import io.github.molnarandris.margin.ui.pdfviewer.newInkGroupId
import java.util.Calendar
import java.util.Locale

/**
 * Maps between a page's PDF user space (y up, origin at the crop box's lower-left corner may
 * be non-zero) and the app's coordinate systems:
 *  - normalized: 0–1 over the crop box, y = 0 at the top (ink, images)
 *  - PR space: PDF points relative to the crop box, y = 0 at the top (text, highlights)
 */
class PageGeometry(val llx: Float, val lly: Float, val width: Float, val height: Float) {
    fun normToPdfX(x: Float) = llx + x * width
    fun normToPdfY(y: Float) = lly + (1f - y) * height
    fun pdfToNorm(x: Float, y: Float) = Offset((x - llx) / width, 1f - (y - lly) / height)
    fun prToPdfX(x: Float) = llx + x
    fun prToPdfY(y: Float) = lly + height - y
    fun pdfToPrX(x: Float) = x - llx
    fun pdfToPrY(y: Float) = height - (y - lly)

    companion object {
        fun of(page: PDPage): PageGeometry {
            val box = page.cropBox
            return PageGeometry(box.lowerLeftX, box.lowerLeftY, box.width, box.height)
        }
    }
}

/** Common fields for annotations Margin writes. */
data class AnnotationAuthoring(val author: String, val now: Calendar = Calendar.getInstance())

/**
 * Reads and writes Margin's annotations on PDFBox pages.
 *
 * Design goals for the stored form:
 *  - Standard PDF annotation types only (Ink, Highlight, Stamp) with complete data
 *    (full InkList, QuadPoints) so other viewers, collaborators and tools that parse
 *    annotations (e.g. an AI given the PDF) get the real geometry.
 *  - Every annotation has an appearance stream (/AP) and the Print flag, so it renders
 *    identically everywhere, including rasterizers that ignore annotations without /AP.
 *  - Every annotation has a unique /NM; the app addresses annotations by /NM, never by
 *    their position in the page's annotation array.
 */
object AnnotationCodec {

    private val SUBTYPE_INK = "Ink"
    private val SUBTYPE_HIGHLIGHT = "Highlight"
    private val SUBTYPE_STAMP = "Stamp"
    private const val IMAGE_NM_PREFIX = "img-"
    private const val FLAG_PRINT = 4

    /** Highlight colour, shared with the on-screen rendering. */
    val HIGHLIGHT_RGB = floatArrayOf(1f, 0.945f, 0.463f)

    // ── Ink ───────────────────────────────────────────────────────────────────

    /**
     * Reads every Ink annotation on [page] (Margin's and anyone else's).
     * Annotations without an /NM get one assigned in-memory so they can be addressed.
     */
    fun readInkStrokes(page: PDPage, nextId: () -> Int): List<InkStroke> {
        val geom = PageGeometry.of(page)
        val result = mutableListOf<InkStroke>()
        for (ann in page.annotations) {
            val dict = ann.cosObject
            if (dict.getNameAsString(COSName.SUBTYPE) != SUBTYPE_INK) continue
            val groupId = ensureNm(ann) { newInkGroupId() }
            val color = readColor(dict)
            val thickness = StrokeThickness.nearest(readBorderWidth(dict))
            val inkList = dict.getDictionaryObject(COSName.INKLIST) as? COSArray ?: continue
            // Legacy Margin files stored only start/end points in InkList and the full path
            // in the appearance stream; fall back to the AP when it carries more detail.
            val apStrokes by lazy { parseApSubpaths(dict, geom) }
            for (i in 0 until inkList.size()) {
                val inner = inkList.getObject(i) as? COSArray ?: continue
                var pts = readPointArray(inner, geom)
                if (pts.size == 2) {
                    val ap = apStrokes?.getOrNull(i)
                    if (ap != null && ap.size > 2) pts = ap
                }
                if (pts.isEmpty()) continue
                result.add(InkStroke(nextId(), pts, color, thickness, groupId))
            }
        }
        return result
    }

    /**
     * Rewrites the Ink annotations for [dirtyGroups] on [page] from [strokes] (all strokes
     * currently on the page). Groups that are not dirty are left untouched, so ink written
     * by collaborators keeps its original form unless it is edited here.
     */
    fun syncInk(
        doc: PDDocument,
        page: PDPage,
        strokes: List<InkStroke>,
        dirtyGroups: Set<String>,
        authoring: AnnotationAuthoring,
        nearText: (InkGroupBounds) -> String?,
    ) {
        if (dirtyGroups.isEmpty()) return
        val geom = PageGeometry.of(page)
        val annotations = page.annotations
        val previous = mutableMapOf<String, COSDictionary>()
        val toRemove = annotations.filter { ann ->
            val nm = ann.annotationName
            val isDirtyInk = ann.cosObject.getNameAsString(COSName.SUBTYPE) == SUBTYPE_INK && nm in dirtyGroups
            if (isDirtyInk) previous[nm!!] = ann.cosObject
            isDirtyInk
        }
        annotations.removeAll(toRemove)
        val byGroup = strokes.filter { it.groupId in dirtyGroups }.groupBy { it.groupId }
        for ((groupId, group) in byGroup) {
            val old = previous[groupId]
            val dict = buildInkAnnotation(doc, geom, groupId, group, authoring, old, nearText)
            annotations.add(PDAnnotationUnknown(dict))
        }
        page.annotations = annotations
    }

    /** Bounds of an ink group in PR space, used to look up nearby page text. */
    data class InkGroupBounds(val left: Float, val top: Float, val right: Float, val bottom: Float)

    internal fun buildInkAnnotation(
        doc: PDDocument,
        geom: PageGeometry,
        groupId: String,
        group: List<InkStroke>,
        authoring: AnnotationAuthoring,
        previous: COSDictionary?,
        nearText: (InkGroupBounds) -> String?,
    ): COSDictionary {
        val first = group.first()
        val widthPt = first.thickness.widthPt
        val rgb = first.color.pdfRgb

        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        val inkList = COSArray()
        val ap = StringBuilder()
        ap.append("q 1 J 1 j ")
        var curWidth = Float.NaN
        var curColor: StrokeColor? = null

        for (stroke in group) {
            val n = stroke.points.size
            val coords = FloatArray(n * 2)
            for (i in 0 until n) {
                val x = round2(geom.normToPdfX(stroke.points[i].x))
                val y = round2(geom.normToPdfY(stroke.points[i].y))
                coords[2 * i] = x; coords[2 * i + 1] = y
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
            }
            inkList.add(COSArray().apply { coords.forEach { add(COSFloat(it)) } })
            // Normally every stroke in a group shares one style; switch defensively if not.
            if (stroke.thickness.widthPt != curWidth || stroke.color != curColor) {
                if (!curWidth.isNaN()) ap.append("S ")
                curWidth = stroke.thickness.widthPt
                curColor = stroke.color
                ap.append(fmt(curWidth)).append(" w ")
                stroke.color.pdfRgb.forEach { ap.append(fmt(it)).append(' ') }
                ap.append("RG ")
            }
            appendCatmullRom(ap, coords)
        }
        ap.append("S Q")

        val maxWidth = group.maxOf { it.thickness.widthPt }
        val pad = maxWidth / 2f + 0.5f
        val rect = floatArrayOf(minX - pad, minY - pad, maxX + pad, maxY + pad)

        val apStream = PDStream(doc)
        apStream.createOutputStream(COSName.FLATE_DECODE).use { it.write(ap.toString().toByteArray()) }
        apStream.cosObject.apply {
            setName(COSName.TYPE, "XObject")
            setName(COSName.SUBTYPE, "Form")
            setItem(COSName.BBOX, floatArray(rect))
        }

        val dict = COSDictionary().apply {
            setName(COSName.TYPE, "Annot")
            setName(COSName.SUBTYPE, SUBTYPE_INK)
            setItem(COSName.RECT, floatArray(rect))
            setItem(COSName.INKLIST, inkList)
            setItem(COSName.C, floatArray(rgb))
            setItem(COSName.CA, COSFloat(1f))
            setItem(COSName.BS, COSDictionary().apply {
                setName(COSName.TYPE, "Border")
                setName(COSName.S, "S")
                setItem(COSName.W, COSFloat(widthPt))
            })
            setItem(COSName.AP, COSDictionary().apply { setItem(COSName.N, apStream.cosObject) })
            setInt(COSName.F, FLAG_PRINT)
            setString(COSName.NM, groupId)
            setString(COSName.SUBJ, "Handwriting")
        }
        applyAuthoring(dict, authoring, previous)
        val near = nearText(
            InkGroupBounds(
                geom.pdfToPrX(minX), geom.pdfToPrY(maxY), geom.pdfToPrX(maxX), geom.pdfToPrY(minY)
            )
        )
        if (!near.isNullOrBlank()) dict.setString(COSName.getPDFName("MarginNearText"), near)
        return dict
    }

    // ── Highlights ────────────────────────────────────────────────────────────

    fun readHighlights(page: PDPage): List<PdfHighlight> {
        val geom = PageGeometry.of(page)
        return page.annotations.mapNotNull { ann ->
            val dict = ann.cosObject
            if (dict.getNameAsString(COSName.SUBTYPE) != SUBTYPE_HIGHLIGHT) return@mapNotNull null
            val quads = dict.getDictionaryObject(COSName.QUADPOINTS) as? COSArray ?: return@mapNotNull null
            val q = FloatArray(quads.size()) { (quads.getObject(it) as? COSNumber)?.floatValue() ?: 0f }
            val rects = (0 until q.size / 8).map { i ->
                val b = i * 8
                val xs = floatArrayOf(q[b], q[b + 2], q[b + 4], q[b + 6])
                val ys = floatArrayOf(q[b + 1], q[b + 3], q[b + 5], q[b + 7])
                RectF(
                    geom.pdfToPrX(xs.min()), geom.pdfToPrY(ys.max()),
                    geom.pdfToPrX(xs.max()), geom.pdfToPrY(ys.min()),
                )
            }
            if (rects.isEmpty()) return@mapNotNull null
            val id = ensureNm(ann) { newHighlightId() }
            PdfHighlight(id, rects, dict.getString(COSName.CONTENTS)?.takeIf { it.isNotBlank() })
        }
    }

    /** Makes the page's Highlight annotations match [highlights] (added, removed, note edits). */
    fun syncHighlights(
        doc: PDDocument,
        page: PDPage,
        highlights: List<PdfHighlight>,
        authoring: AnnotationAuthoring,
    ) {
        val geom = PageGeometry.of(page)
        val wanted = highlights.associateBy { it.id }
        val annotations = page.annotations
        val present = mutableSetOf<String>()
        val toRemove = mutableListOf<PDAnnotation>()
        for (ann in annotations) {
            val dict = ann.cosObject
            if (dict.getNameAsString(COSName.SUBTYPE) != SUBTYPE_HIGHLIGHT) continue
            val nm = ann.annotationName
            val h = wanted[nm]
            if (h == null) { toRemove.add(ann); continue }
            present.add(h.id)
            val oldNote = dict.getString(COSName.CONTENTS)?.takeIf { it.isNotBlank() }
            if (oldNote != h.note) {
                if (h.note.isNullOrBlank()) dict.removeItem(COSName.CONTENTS)
                else dict.setString(COSName.CONTENTS, h.note)
                dict.setString(COSName.M, DateConverter.toString(authoring.now))
            }
        }
        annotations.removeAll(toRemove)
        for (h in highlights) {
            if (h.id in present) continue
            annotations.add(PDAnnotationUnknown(buildHighlightAnnotation(doc, geom, h, authoring)))
        }
        page.annotations = annotations
    }

    private fun buildHighlightAnnotation(
        doc: PDDocument, geom: PageGeometry, h: PdfHighlight, authoring: AnnotationAuthoring,
    ): COSDictionary {
        val quads = COSArray()
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        val ap = StringBuilder("q /GS0 gs ")
        HIGHLIGHT_RGB.forEach { ap.append(fmt(it)).append(' ') }
        ap.append("rg ")
        for (r in h.bounds) {
            val l = round2(geom.prToPdfX(r.left)); val rr = round2(geom.prToPdfX(r.right))
            val t = round2(geom.prToPdfY(r.top)); val b = round2(geom.prToPdfY(r.bottom))
            // QuadPoints order used by Acrobat: upper-left, upper-right, lower-left, lower-right
            floatArrayOf(l, t, rr, t, l, b, rr, b).forEach { quads.add(COSFloat(it)) }
            minX = minOf(minX, l); maxX = maxOf(maxX, rr); minY = minOf(minY, b); maxY = maxOf(maxY, t)
            ap.append("${fmt(l)} ${fmt(b)} ${fmt(rr - l)} ${fmt(t - b)} re f ")
        }
        ap.append("Q")
        val rect = floatArrayOf(minX, minY, maxX, maxY)

        val apStream = PDStream(doc)
        apStream.createOutputStream(COSName.FLATE_DECODE).use { it.write(ap.toString().toByteArray()) }
        apStream.cosObject.apply {
            setName(COSName.TYPE, "XObject")
            setName(COSName.SUBTYPE, "Form")
            setItem(COSName.BBOX, floatArray(rect))
            setItem(COSName.RESOURCES, COSDictionary().apply {
                setItem(COSName.EXT_G_STATE, COSDictionary().apply {
                    setItem(COSName.getPDFName("GS0"), COSDictionary().apply {
                        setName(COSName.TYPE, "ExtGState")
                        setName(COSName.BM, "Multiply")
                    })
                })
            })
        }
        return COSDictionary().apply {
            setName(COSName.TYPE, "Annot")
            setName(COSName.SUBTYPE, SUBTYPE_HIGHLIGHT)
            setItem(COSName.RECT, floatArray(rect))
            setItem(COSName.QUADPOINTS, quads)
            setItem(COSName.C, floatArray(HIGHLIGHT_RGB))
            setItem(COSName.AP, COSDictionary().apply { setItem(COSName.N, apStream.cosObject) })
            setInt(COSName.F, FLAG_PRINT)
            setString(COSName.NM, h.id)
            if (!h.note.isNullOrBlank()) setString(COSName.CONTENTS, h.note)
            applyAuthoring(this, authoring, previous = null)
        }
    }

    // ── Images ────────────────────────────────────────────────────────────────

    fun readImages(page: PDPage): List<PdfImageAnnotation> {
        val geom = PageGeometry.of(page)
        val result = mutableListOf<PdfImageAnnotation>()
        for (ann in page.annotations) {
            try {
                val dict = ann.cosObject
                if (dict.getNameAsString(COSName.SUBTYPE) != SUBTYPE_STAMP) continue
                val nm = ann.annotationName ?: continue
                if (!nm.startsWith(IMAGE_NM_PREFIX)) continue
                val id = nm.removePrefix(IMAGE_NM_PREFIX).toIntOrNull() ?: continue
                val rect = dict.getDictionaryObject(COSName.RECT) as? COSArray ?: continue
                val r = FloatArray(4) { (rect.getObject(it) as? COSNumber)?.floatValue() ?: 0f }
                val apDict = dict.getDictionaryObject(COSName.AP) as? COSDictionary ?: continue
                val form = apDict.getDictionaryObject(COSName.N) as? COSStream ?: continue
                val res = form.getDictionaryObject(COSName.RESOURCES) as? COSDictionary ?: continue
                val xobj = res.getDictionaryObject(COSName.XOBJECT) as? COSDictionary ?: continue
                val img = xobj.getDictionaryObject(COSName.getPDFName("Img")) as? COSStream ?: continue
                val bytes = img.createRawInputStream().use { it.readBytes() }
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
                val tl = geom.pdfToNorm(minOf(r[0], r[2]), maxOf(r[1], r[3]))
                val br = geom.pdfToNorm(maxOf(r[0], r[2]), minOf(r[1], r[3]))
                result.add(PdfImageAnnotation(id, bitmap, RectF(tl.x, tl.y, br.x, br.y)))
            } catch (e: Exception) {
                android.util.Log.w("AnnotationCodec", "Skipping unreadable image annotation", e)
            }
        }
        return result
    }

    /** Replaces all of Margin's image annotations on [page] with [images]. */
    fun syncImages(doc: PDDocument, page: PDPage, images: List<PdfImageAnnotation>, authoring: AnnotationAuthoring) {
        val geom = PageGeometry.of(page)
        val annotations = page.annotations
        annotations.removeAll(annotations.filter {
            it.cosObject.getNameAsString(COSName.SUBTYPE) == SUBTYPE_STAMP &&
                (it.annotationName ?: "").startsWith(IMAGE_NM_PREFIX)
        })
        // Images go before ink so ink drawn on top of a photo stays on top in other viewers.
        val firstInk = annotations.indexOfFirst { it.cosObject.getNameAsString(COSName.SUBTYPE) == SUBTYPE_INK }
        var insertAt = if (firstInk >= 0) firstInk else annotations.size
        for (img in images) {
            annotations.add(insertAt++, PDAnnotationUnknown(buildImageAnnotation(doc, geom, img, authoring)))
        }
        page.annotations = annotations
    }

    private fun buildImageAnnotation(
        doc: PDDocument, geom: PageGeometry, img: PdfImageAnnotation, authoring: AnnotationAuthoring,
    ): COSDictionary {
        val r = img.rectNorm
        val x0 = geom.normToPdfX(r.left); val x1 = geom.normToPdfX(r.right)
        val y0 = geom.normToPdfY(r.bottom); val y1 = geom.normToPdfY(r.top)
        val w = x1 - x0; val h = y1 - y0
        val pdImage = JPEGFactory.createFromImage(doc, img.bitmap)
        val apStream = PDStream(doc)
        apStream.createOutputStream(COSName.FLATE_DECODE).use {
            it.write("q ${fmt(w)} 0 0 ${fmt(h)} 0 0 cm /Img Do Q".toByteArray())
        }
        apStream.cosObject.apply {
            setName(COSName.TYPE, "XObject")
            setName(COSName.SUBTYPE, "Form")
            setItem(COSName.BBOX, floatArray(floatArrayOf(0f, 0f, w, h)))
            setItem(COSName.RESOURCES, COSDictionary().apply {
                setItem(COSName.XOBJECT, COSDictionary().apply {
                    setItem(COSName.getPDFName("Img"), pdImage.cosObject)
                })
            })
        }
        return COSDictionary().apply {
            setName(COSName.TYPE, "Annot")
            setName(COSName.SUBTYPE, SUBTYPE_STAMP)
            setItem(COSName.RECT, floatArray(floatArrayOf(x0, y0, x1, y1)))
            setItem(COSName.AP, COSDictionary().apply { setItem(COSName.N, apStream.cosObject) })
            setInt(COSName.F, FLAG_PRINT)
            setString(COSName.NM, "$IMAGE_NM_PREFIX${img.id}")
            setString(COSName.SUBJ, "Photo")
            applyAuthoring(this, authoring, previous = null)
        }
    }

    // ── Note links ────────────────────────────────────────────────────────────

    const val NOTE_LINK_NM = "note-fwd"

    fun readNoteLinks(page: PDPage): List<Pair<RectF, Int>> {
        val geom = PageGeometry.of(page)
        return page.annotations.mapNotNull { ann ->
            try {
                if (ann !is PDAnnotationLink || ann.annotationName != NOTE_LINK_NM) return@mapNotNull null
                val r = ann.rectangle ?: return@mapNotNull null
                val dest = (ann.action as? PDActionGoTo)?.destination as? PDPageDestination
                    ?: return@mapNotNull null
                val target = dest.retrievePageNumber()
                if (target < 0) return@mapNotNull null
                RectF(
                    geom.pdfToPrX(r.lowerLeftX), geom.pdfToPrY(r.upperRightY),
                    geom.pdfToPrX(r.upperRightX), geom.pdfToPrY(r.lowerLeftY),
                ) to target
            } catch (e: Exception) { null }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun ensureNm(ann: PDAnnotation, make: () -> String): String {
        val nm = ann.annotationName
        if (!nm.isNullOrBlank()) return nm
        return make().also { ann.annotationName = it }
    }

    private fun applyAuthoring(dict: COSDictionary, authoring: AnnotationAuthoring, previous: COSDictionary?) {
        val nowStr = DateConverter.toString(authoring.now)
        val prevAuthor = previous?.getString(COSName.T)
        val author = prevAuthor ?: authoring.author.takeIf { it.isNotBlank() }
        if (author != null) dict.setString(COSName.T, author)
        val created = previous?.getDictionaryObject(COSName.CREATION_DATE) as? COSString
        if (created != null) dict.setItem(COSName.CREATION_DATE, created)
        else dict.setString(COSName.CREATION_DATE, nowStr)
        dict.setString(COSName.M, nowStr)
    }

    private fun readColor(dict: COSDictionary): StrokeColor {
        val c = dict.getDictionaryObject(COSName.C) as? COSArray ?: return StrokeColor.BLACK
        if (c.size() < 3) return StrokeColor.BLACK
        val v = FloatArray(3) { (c.getObject(it) as? COSNumber)?.floatValue() ?: 0f }
        return StrokeColor.nearest(v[0], v[1], v[2])
    }

    private fun readBorderWidth(dict: COSDictionary): Float {
        val bs = dict.getDictionaryObject(COSName.BS) as? COSDictionary
        (bs?.getDictionaryObject(COSName.W) as? COSNumber)?.let { return it.floatValue() }
        val border = dict.getDictionaryObject(COSName.BORDER) as? COSArray
        if (border != null && border.size() >= 3) {
            (border.getObject(2) as? COSNumber)?.let { return it.floatValue() }
        }
        return 1f
    }

    private fun readPointArray(arr: COSArray, geom: PageGeometry): List<Offset> {
        val pts = ArrayList<Offset>(arr.size() / 2)
        var j = 0
        while (j + 1 < arr.size()) {
            val x = (arr.getObject(j) as? COSNumber)?.floatValue() ?: break
            val y = (arr.getObject(j + 1) as? COSNumber)?.floatValue() ?: break
            pts.add(geom.pdfToNorm(x, y))
            j += 2
        }
        return pts
    }

    /** Sub-path anchor points of an annotation's normal appearance (legacy Margin ink files). */
    private fun parseApSubpaths(annDict: COSDictionary, geom: PageGeometry): List<List<Offset>>? {
        val apDict = annDict.getDictionaryObject(COSName.AP) as? COSDictionary ?: return null
        val stream = apDict.getDictionaryObject(COSName.N) as? COSStream ?: return null
        val content = try { stream.createInputStream().use { String(it.readBytes()) } } catch (e: Exception) { return null }
        val result = mutableListOf<MutableList<Offset>>()
        var current: MutableList<Offset>? = null
        val ops = mutableListOf<Float>()
        for (token in content.trim().split(Regex("\\s+"))) {
            val num = token.toFloatOrNull()
            if (num != null) { ops.add(num); continue }
            when (token) {
                "m" -> if (ops.size >= 2) {
                    current?.let { if (it.isNotEmpty()) result.add(it) }
                    current = mutableListOf(geom.pdfToNorm(ops[ops.size - 2], ops[ops.size - 1]))
                }
                "l", "c" -> if (ops.size >= 2) current?.add(geom.pdfToNorm(ops[ops.size - 2], ops[ops.size - 1]))
                "S", "s", "f", "F", "B", "b", "n" -> {
                    current?.let { if (it.isNotEmpty()) result.add(it) }
                    current = null
                }
            }
            ops.clear()
        }
        current?.let { if (it.isNotEmpty()) result.add(it) }
        return result.ifEmpty { null }
    }

    /** Catmull-Rom spline through [c] (x,y pairs) as PDF path operators; matches the on-screen path. */
    private fun appendCatmullRom(sb: StringBuilder, c: FloatArray) {
        val n = c.size / 2
        if (n == 0) return
        sb.append(fmt(c[0])).append(' ').append(fmt(c[1])).append(" m ")
        if (n == 1) {
            // Degenerate sub-path: with round caps this paints a dot.
            sb.append(fmt(c[0])).append(' ').append(fmt(c[1])).append(" l ")
            return
        }
        if (n == 2) {
            sb.append(fmt(c[2])).append(' ').append(fmt(c[3])).append(" l ")
            return
        }
        for (i in 0 until n - 1) {
            val p = i; val q = i + 1
            val pp = if (i == 0) i else i - 1
            val nn = if (i + 2 >= n) n - 1 else i + 2
            val cp1x = c[2 * p] + (c[2 * q] - c[2 * pp]) / 6f
            val cp1y = c[2 * p + 1] + (c[2 * q + 1] - c[2 * pp + 1]) / 6f
            val cp2x = c[2 * q] - (c[2 * nn] - c[2 * p]) / 6f
            val cp2y = c[2 * q + 1] - (c[2 * nn + 1] - c[2 * p + 1]) / 6f
            sb.append(fmt(cp1x)).append(' ').append(fmt(cp1y)).append(' ')
              .append(fmt(cp2x)).append(' ').append(fmt(cp2y)).append(' ')
              .append(fmt(c[2 * q])).append(' ').append(fmt(c[2 * q + 1])).append(" c ")
        }
    }

    private fun round2(v: Float) = Math.round(v * 100f) / 100f
    private fun fmt(v: Float) = String.format(Locale.US, "%.2f", v)
    private fun floatArray(v: FloatArray): COSArray = COSArray().apply { v.forEach { add(COSFloat(it)) } }
}
