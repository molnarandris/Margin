package io.github.molnarandris.margin.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDMetadata
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDColor
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDNamedDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitWidthDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageXYZDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import io.github.molnarandris.margin.ui.pdfviewer.DocumentMeta
import io.github.molnarandris.margin.ui.pdfviewer.InkStroke
import io.github.molnarandris.margin.ui.pdfviewer.OutlineItem
import io.github.molnarandris.margin.ui.pdfviewer.PdfHighlight
import io.github.molnarandris.margin.ui.pdfviewer.PdfImageAnnotation
import io.github.molnarandris.margin.ui.pdfviewer.TextChar
import io.github.molnarandris.margin.ui.pdfviewer.TextWord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Calendar
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/** Thrown when the document can't be written back to its URI (e.g. a read-only source). */
class PdfWritePermissionException(val targetUri: Uri, cause: Throwable) : IOException(cause)

/** Annotation state of one page, as read from the file. */
data class PageAnnotations(
    val strokes: List<InkStroke>,
    val highlights: List<PdfHighlight>,
    val images: List<PdfImageAnnotation>,
    val noteLinks: List<Pair<RectF, Int>>,
    val isNotePage: Boolean,
)

/** What changed on one page since the last save. */
data class PageChanges(
    val strokes: List<InkStroke>,
    val dirtyInkGroups: Set<String>,
    val highlights: List<PdfHighlight>?,     // null = unchanged
    val images: List<PdfImageAnnotation>?,   // null = unchanged
)

/**
 * Owns the open [PDDocument] for the lifetime of a viewer session.
 *
 * All access to the document goes through [run], which executes operations one at a time
 * in submission order on a background thread. Edits mutate the in-memory document; [save]
 * writes it out. This replaces the old "load file → mutate → save → close" per edit, which
 * re-read and re-wrote the whole file for every stroke batch.
 */
class PdfDocumentSession private constructor(
    private val context: Context,
    private val doc: PDDocument,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (op in queue) {
                try { op() } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                    android.util.Log.e("PdfDocumentSession", "Operation failed", e)
                }
            }
        }
    }

    /** Queues [op] and suspends until it has run. Ops run strictly in submission order. */
    suspend fun <T> run(op: suspend (PDDocument) -> T): T {
        val result = CompletableDeferred<T>()
        val sent = queue.trySend {
            try { result.complete(op(doc)) } catch (e: Throwable) { result.completeExceptionally(e) }
        }
        if (!sent.isSuccess) throw IllegalStateException("Document session is closed")
        return result.await()
    }

    /** Queues [op] without waiting. Call from the main thread to keep ordering with UI events. */
    fun enqueue(op: suspend (PDDocument) -> Unit) {
        queue.trySend { op(doc) }
    }

    /** Runs everything already queued, then closes the document. */
    fun close() {
        enqueue { d -> d.close() }
        queue.close()
    }

    // ── Reading ───────────────────────────────────────────────────────────────

    fun readMeta(fallbackTitle: String): DocumentMeta {
        val info = doc.documentInformation
        return DocumentMeta(
            title = info?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle,
            authors = info?.author?.split(";")?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList(),
            createdAt = info?.creationDate?.timeInMillis ?: 0L,
        )
    }

    fun readPageAnnotations(nextStrokeId: () -> Int): List<PageAnnotations> =
        (0 until doc.numberOfPages).map { i ->
            val page = doc.getPage(i)
            PageAnnotations(
                strokes = runCatching { AnnotationCodec.readInkStrokes(page, nextStrokeId) }.getOrDefault(emptyList()),
                highlights = runCatching { AnnotationCodec.readHighlights(page) }.getOrDefault(emptyList()),
                images = AnnotationCodec.readImages(page),
                noteLinks = AnnotationCodec.readNoteLinks(page),
                isNotePage = isNotePage(page),
            )
        }

    fun readOutline(): List<OutlineItem> {
        val result = mutableListOf<OutlineItem>()
        val root = doc.documentCatalog.documentOutline ?: return result
        fun traverse(item: PDOutlineItem?, level: Int) {
            var current = item
            while (current != null) {
                val title = current.title.orEmpty().trim()
                val dest = try { current.destination } catch (e: Exception) { null }
                    ?: try { (current.action as? PDActionGoTo)?.destination } catch (e: Exception) { null }
                val resolved: PDPageDestination? = when (dest) {
                    is PDPageDestination -> dest
                    is PDNamedDestination -> try { doc.documentCatalog.findNamedDestinationPage(dest) } catch (e: Exception) { null }
                    else -> null
                }
                val pageIndex = resolved?.retrievePageNumber() ?: -1
                if (title.isNotEmpty() && pageIndex >= 0) result.add(OutlineItem(title, pageIndex, level))
                traverse(current.firstChild, level + 1)
                current = current.nextSibling
            }
        }
        traverse(root.firstChild, 0)
        return withChildFlags(result)
    }

    /** Words for every page, in PR space. */
    fun extractAllWords(): List<List<TextWord>> {
        val pageCount = doc.numberOfPages
        return try {
            WordExtractor(pageCount).also { it.getText(doc) }.wordsByPage.map { it.toList() }
        } catch (e: Exception) {
            List(pageCount) { emptyList() }
        }
    }

    fun extractWords(pageIndex: Int): List<TextWord> = try {
        WordExtractor(doc.numberOfPages).also {
            it.startPage = pageIndex + 1
            it.endPage = pageIndex + 1
            it.getText(doc)
        }.wordsByPage[pageIndex].toList()
    } catch (e: Exception) { emptyList() }

    // ── Annotation sync ───────────────────────────────────────────────────────

    fun applyPageChanges(
        changes: Map<Int, PageChanges>,
        authoring: AnnotationAuthoring,
        nearText: (pageIndex: Int, AnnotationCodec.InkGroupBounds) -> String?,
    ) {
        for ((pageIndex, c) in changes) {
            if (pageIndex !in 0 until doc.numberOfPages) continue
            val page = doc.getPage(pageIndex)
            AnnotationCodec.syncInk(doc, page, c.strokes, c.dirtyInkGroups, authoring) { nearText(pageIndex, it) }
            c.highlights?.let { AnnotationCodec.syncHighlights(doc, page, it, authoring) }
            c.images?.let { AnnotationCodec.syncImages(doc, page, it, authoring) }
        }
    }

    // ── Structure ─────────────────────────────────────────────────────────────

    fun insertBlankPage(insertBeforeIndex: Int) {
        val ref = doc.getPage(insertBeforeIndex.coerceIn(0, doc.numberOfPages - 1))
        val newPage = PDPage(ref.mediaBox)
        if (insertBeforeIndex >= doc.numberOfPages) doc.addPage(newPage)
        else doc.pages.insertBefore(newPage, doc.getPage(insertBeforeIndex))
    }

    fun deletePages(pageIndices: Collection<Int>) {
        pageIndices.sortedDescending().forEach { doc.removePage(it) }
    }

    fun writeOutline(items: List<OutlineItem>) {
        val root = PDDocumentOutline()
        doc.documentCatalog.documentOutline = root
        val stack = mutableListOf<PDOutlineNode>(root)
        for (item in items) {
            if (item.pageIndex !in 0 until doc.numberOfPages) continue
            val node = PDOutlineItem()
            node.title = item.title
            node.destination = PDPageFitWidthDestination().apply { page = doc.getPage(item.pageIndex) }
            while (stack.size > item.level + 1) stack.removeAt(stack.lastIndex)
            stack.last().addLast(node)
            stack.add(node)
        }
    }

    fun setMetadata(title: String, authors: List<String>) {
        val info = doc.documentInformation
        info.title = title
        info.author = authors.joinToString("; ").ifBlank { null }
        doc.documentInformation = info
    }

    // ── Note pages ────────────────────────────────────────────────────────────

    private fun isNotePage(page: PDPage): Boolean =
        page.cosObject.getBoolean(COSName.getPDFName(NOTE_PAGE_KEY), false)

    /**
     * Appends a note page for a region of [sourcePageIndex] and links the two.
     * [excerpt] is a rendering of the region. Returns the new page's index.
     */
    fun createNotePage(
        sourcePageIndex: Int,
        sourceRectPR: RectF,
        excerpt: Bitmap,
        quotedText: String,
        positionLabel: String,
    ): Int {
        val sourcePage = doc.getPage(sourcePageIndex)
        val geom = PageGeometry.of(sourcePage)
        val box = sourcePage.mediaBox
        val pageW = box.width; val pageH = box.height
        val displayNumber = sourcePageIndex + 1

        val noteIndex = doc.numberOfPages
        val notePage = PDPage(PDRectangle(pageW, pageH))
        doc.addPage(notePage)
        notePage.cosObject.setBoolean(COSName.getPDFName(NOTE_PAGE_KEY), true)

        val margin = 36f
        val maxW = pageW - 2 * margin
        val maxH = pageH * 0.35f
        val aspect = excerpt.width.toFloat() / excerpt.height
        val (imgW, imgH) = if (aspect > maxW / maxH) maxW to maxW / aspect else maxH * aspect to maxH
        val headerH = if (quotedText.isNotBlank()) 42f else 22f
        val excerptY = pageH - margin - headerH - imgH
        val dividerY = excerptY - 12f

        val pdImage = LosslessFactory.createFromImage(doc, excerpt)
        PDPageContentStream(doc, notePage).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA_BOLD, 11f)
            cs.newLineAtOffset(margin, pageH - margin - 14f)
            cs.showText(winAnsiSafe("Note for page $displayNumber - $positionLabel"))
            cs.endText()
            if (quotedText.isNotBlank()) {
                val truncated = if (quotedText.length > 120) quotedText.take(117) + "..." else quotedText
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_OBLIQUE, 9f)
                cs.newLineAtOffset(margin, pageH - margin - 28f)
                cs.showText(winAnsiSafe(truncated))
                cs.endText()
            }
            cs.drawImage(pdImage, margin, excerptY, imgW, imgH)
            cs.setLineWidth(0.5f)
            cs.moveTo(margin, dividerY)
            cs.lineTo(pageW - margin, dividerY)
            cs.stroke()
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 9f)
            cs.setNonStrokingColor(0.2f, 0.4f, 0.8f)
            cs.newLineAtOffset(margin, dividerY - 14f)
            cs.showText("<- Back to page $displayNumber")
            cs.endText()
        }

        // Back link on the note page
        notePage.annotations.add(PDAnnotationLink().apply {
            action = PDActionGoTo().apply {
                destination = PDPageXYZDestination().apply {
                    page = sourcePage
                    left = geom.prToPdfX(sourceRectPR.centerX()).toInt()
                    top = geom.prToPdfY(sourceRectPR.centerY()).toInt()
                    zoom = 0f
                }
            }
            rectangle = PDRectangle(margin, dividerY - 22f, 150f, 18f)
            borderStyle = PDBorderStyleDictionary().apply { style = PDBorderStyleDictionary.STYLE_UNDERLINE; width = 0f }
        })

        // Forward link on the source page
        sourcePage.annotations.add(PDAnnotationLink().apply {
            action = PDActionGoTo().apply {
                destination = PDPageFitWidthDestination().apply { page = notePage; top = pageH.toInt() }
            }
            val llx = geom.prToPdfX(sourceRectPR.left)
            val lly = geom.prToPdfY(sourceRectPR.bottom)
            rectangle = PDRectangle(llx, lly, sourceRectPR.width(), sourceRectPR.height())
            color = PDColor(floatArrayOf(0.2f, 0.4f, 0.8f), PDDeviceRGB.INSTANCE)
            borderStyle = PDBorderStyleDictionary().apply { style = PDBorderStyleDictionary.STYLE_SOLID; width = 1f }
            annotationName = AnnotationCodec.NOTE_LINK_NM
        })

        val hadNotePages = (0 until noteIndex).any { isNotePage(doc.getPage(it)) }
        if (!hadNotePages) writeOutline(readOutline() + OutlineItem("Notes", noteIndex, level = 0))
        return noteIndex
    }

    fun removeNoteLink(sourcePageIndex: Int, notePageIndex: Int) {
        val src = doc.getPage(sourcePageIndex)
        val annotations = src.annotations
        annotations.removeAll(annotations.filter { ann ->
            ann is PDAnnotationLink && ann.annotationName == AnnotationCodec.NOTE_LINK_NM &&
                ((ann.action as? PDActionGoTo)?.destination as? PDPageDestination)?.retrievePageNumber() == notePageIndex
        })
        src.annotations = annotations
    }

    fun removeNotePage(sourcePageIndex: Int, notePageIndex: Int) {
        removeNoteLink(sourcePageIndex, notePageIndex)
        doc.removePage(notePageIndex)
    }

    // ── Writing ───────────────────────────────────────────────────────────────

    /**
     * Writes the document to [uri]. The bytes go to [backupFile] first and are then copied
     * over the target, so an interrupted copy leaves a complete backup to restore from.
     * Must be called from inside [run]/[enqueue].
     */
    fun writeTo(uri: Uri, backupFile: File) {
        val now = roundToHalfHour(Calendar.getInstance())
        doc.documentInformation.modificationDate = now
        writeXmpModifyDate(doc, now)
        backupFile.outputStream().buffered().use { doc.save(it) }
        try {
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                backupFile.inputStream().use { it.copyTo(out) }
            } ?: throw IOException("Could not open $uri for writing")
        } catch (e: SecurityException) {
            throw PdfWritePermissionException(uri, e)
        } catch (e: IOException) {
            throw PdfWritePermissionException(uri, e)
        }
        backupFile.delete()
    }

    companion object {
        private const val NOTE_PAGE_KEY = "MarginNotePage"

        /** Loads [uri]. Throws if the file can't be read or parsed. */
        suspend fun open(context: Context, uri: Uri): PdfDocumentSession = withContext(Dispatchers.IO) {
            PDFBoxResourceLoader.init(context.applicationContext)
            val doc = context.contentResolver.openInputStream(uri)?.use {
                PDDocument.load(it, MemoryUsageSetting.setupMixed(64L * 1024 * 1024))
            } ?: throw IOException("Could not open $uri")
            PdfDocumentSession(context.applicationContext, doc)
        }

        fun backupFileFor(context: Context, uri: Uri): File =
            File(context.filesDir, "backup_${uri.toString().hashCode()}.pdf")

        fun displayName(context: Context, uri: Uri): String =
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                ?.removeSuffix(".pdf") ?: ""

        fun withChildFlags(items: List<OutlineItem>): List<OutlineItem> = items.mapIndexed { i, item ->
            item.copy(hasChildren = i + 1 < items.size && items[i + 1].level > item.level)
        }

        fun roundToHalfHour(cal: Calendar): Calendar = (cal.clone() as Calendar).also {
            it.set(Calendar.MINUTE, if (it.get(Calendar.MINUTE) >= 30) 30 else 0)
            it.set(Calendar.SECOND, 0)
            it.set(Calendar.MILLISECOND, 0)
        }

        private fun winAnsiSafe(s: String): String =
            s.map { if (it.code in 32..126 || it.code in 160..255) it else '?' }.joinToString("")

        private const val RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
        private const val XMP_NS = "http://ns.adobe.com/xap/1.0/"
        private const val XMLNS = "http://www.w3.org/2000/xmlns/"

        /** Sets xmp:ModifyDate, keeping the rest of the document's XMP packet intact. */
        private fun writeXmpModifyDate(doc: PDDocument, modDate: Calendar) {
            try {
                val builder = DocumentBuilderFactory.newInstance().also { it.isNamespaceAware = true }.newDocumentBuilder()
                val xmp = doc.documentCatalog.metadata
                    ?.let { runCatching { builder.parse(it.exportXMPMetadata()) }.getOrNull() }
                    ?: builder.newDocument().also { d ->
                        val meta = d.createElementNS("adobe:ns:meta/", "x:xmpmeta")
                        meta.setAttributeNS(XMLNS, "xmlns:x", "adobe:ns:meta/")
                        d.appendChild(meta)
                    }
                val existing = xmp.getElementsByTagNameNS(XMP_NS, "ModifyDate")
                while (existing.length > 0) existing.item(0).parentNode.removeChild(existing.item(0))
                val rdfNodes = xmp.getElementsByTagNameNS(RDF_NS, "RDF")
                val rdf = if (rdfNodes.length > 0) rdfNodes.item(0) as Element else
                    xmp.createElementNS(RDF_NS, "rdf:RDF").also {
                        it.setAttributeNS(XMLNS, "xmlns:rdf", RDF_NS)
                        xmp.documentElement.appendChild(it)
                    }
                val desc = xmp.createElementNS(RDF_NS, "rdf:Description").also {
                    it.setAttributeNS(RDF_NS, "rdf:about", "")
                    it.setAttributeNS(XMLNS, "xmlns:xmp", XMP_NS)
                    rdf.appendChild(it)
                }
                desc.appendChild(xmp.createElementNS(XMP_NS, "xmp:ModifyDate").also {
                    it.textContent = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US)
                        .also { f -> f.timeZone = modDate.timeZone }.format(modDate.time)
                })
                val bytes = ByteArrayOutputStream().also {
                    TransformerFactory.newInstance().newTransformer().transform(DOMSource(xmp), StreamResult(it))
                }.toByteArray()
                doc.documentCatalog.metadata = PDMetadata(doc, ByteArrayInputStream(bytes))
            } catch (e: Exception) {
                android.util.Log.w("PdfDocumentSession", "Could not update XMP date", e)
            }
        }
    }

    /** Splits PDFBox text output into words with per-character bounds (PR space). */
    private class WordExtractor(pageCount: Int) : PDFTextStripper() {
        val wordsByPage: Array<MutableList<TextWord>> = Array(pageCount) { mutableListOf() }
        private val current = mutableListOf<TextPosition>()

        override fun writeString(text: String, positions: List<TextPosition>) {
            for (pos in positions) if (pos.unicode.isBlank()) flushWord() else current.add(pos)
            flushWord()
        }

        private fun flushWord() {
            if (current.isEmpty()) return
            val pageIdx = currentPageNo - 1
            if (pageIdx in wordsByPage.indices) {
                val chars = current.map { TextChar(it.unicode, RectF(it.x, it.y, it.x + it.width, it.y + it.height)) }
                wordsByPage[pageIdx].add(TextWord(
                    text = current.joinToString("") { it.unicode },
                    bounds = RectF(current.minOf { it.x }, current.minOf { it.y },
                        current.maxOf { it.x + it.width }, current.maxOf { it.y + it.height }),
                    chars = chars,
                ))
            }
            current.clear()
        }
    }
}
