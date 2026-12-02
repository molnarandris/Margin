package io.github.molnarandris.margin.data

import android.content.Context
import android.net.Uri
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.GregorianCalendar
import java.util.Locale

/** Creates new, blank note PDFs stamped with their creation date and time. */
object NewPdfWriter {
    private val fileNameFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm", Locale.ROOT)
    private val titleFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
    private val headerFormat = DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy  ·  HH:mm", Locale.ENGLISH)

    /** File name for a note created at [time], e.g. "2026-12-02 14-35.pdf" (no ':' — not allowed on shared storage). */
    fun suggestedFileName(time: LocalDateTime): String = "${fileNameFormat.format(time)}.pdf"

    /** Writes a one-page A4 PDF with the date and time at the top into [uri]. */
    suspend fun write(context: Context, uri: Uri, time: LocalDateTime, author: String) = withContext(Dispatchers.IO) {
        PDFBoxResourceLoader.init(context.applicationContext)
        context.contentResolver.openOutputStream(uri, "wt")?.use { writeTo(it, time, author) }
            ?: throw IOException("Could not write $uri")
    }

    internal fun writeTo(out: OutputStream, time: LocalDateTime, author: String) {
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val margin = 36f
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 11f)
                cs.setNonStrokingColor(0.35f, 0.35f, 0.35f)
                cs.newLineAtOffset(margin, page.mediaBox.height - margin - 11f)
                // "·" is in WinAnsiEncoding, so the standard font can show it.
                cs.showText(headerFormat.format(time))
                cs.endText()
            }
            val info = doc.documentInformation
            info.title = "Notes ${titleFormat.format(time)}"
            if (author.isNotBlank()) info.author = author
            val created = GregorianCalendar.from(time.atZone(ZoneId.systemDefault()))
            info.creationDate = created
            info.modificationDate = created
            info.creator = "Margin"
            doc.documentInformation = info
            doc.save(out)
        }
    }
}
