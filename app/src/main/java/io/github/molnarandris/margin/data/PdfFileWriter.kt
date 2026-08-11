package io.github.molnarandris.margin.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.common.PDMetadata
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * Thrown when [PdfFileWriter.save] fails to write to [targetUri] because the app doesn't
 * (or no longer does) have write access. [doc] is the already-mutated in-memory document —
 * callers should reuse it directly against a new URI rather than replaying the edit.
 */
class PdfWritePermissionException(val doc: PDDocument, val targetUri: Uri, cause: Throwable) : IOException(cause)

class PdfFileWriter(private val context: Context) {

    fun backupFileFor(uri: Uri): File =
        File(context.filesDir, "backup_${uri.toString().hashCode()}.pdf")

    fun resolveFileName(uri: Uri): String {
        val cursor = context.contentResolver.query(uri, null, null, null, null)
        return cursor?.use {
            val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && it.moveToFirst()) it.getString(nameIndex) else null
        } ?: "document.pdf"
    }

    suspend fun save(doc: PDDocument, uri: Uri) {
        fileWriteLockFor(uri).withLock {
            val backup = backupFileFor(uri)
            context.contentResolver.openInputStream(uri)?.use { input ->
                backup.outputStream().use { input.copyTo(it) }
            }
            val rounded = roundToHalfHour(Calendar.getInstance())
            doc.documentInformation.setModificationDate(rounded)
            writeDatesToXmp(doc, createDate = null, modDate = rounded)
            try {
                context.contentResolver.openOutputStream(uri, "wt")!!.use { doc.save(it) }
            } catch (e: SecurityException) {
                throw PdfWritePermissionException(doc, uri, e)
            } catch (e: IOException) {
                throw PdfWritePermissionException(doc, uri, e)
            }
            backup.delete()
        }
    }

    companion object {
        private val fileWriteLocks = ConcurrentHashMap<String, Mutex>()
        fun fileWriteLockFor(uri: Uri): Mutex =
            fileWriteLocks.getOrPut(uri.toString()) { Mutex() }

        private const val MARGIN_NS = "http://github.com/molnarandris/margin/xmp/1.0/"
        private const val RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
        private const val DC_NS = "http://purl.org/dc/elements/1.1/"
        private const val XMP_NS = "http://ns.adobe.com/xap/1.0/"

        fun roundToHalfHour(cal: Calendar): Calendar = (cal.clone() as Calendar).also {
            it.set(Calendar.MINUTE, if (it.get(Calendar.MINUTE) >= 30) 30 else 0)
            it.set(Calendar.SECOND, 0)
            it.set(Calendar.MILLISECOND, 0)
        }

        private fun calendarToXmpDate(cal: Calendar): String =
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US)
                .also { it.timeZone = cal.timeZone }
                .format(cal.time)

        fun writeDatesToXmp(doc: PDDocument, createDate: Calendar?, modDate: Calendar?) {
            if (createDate == null && modDate == null) return
            val factory = DocumentBuilderFactory.newInstance().also { it.isNamespaceAware = true }
            val builder = factory.newDocumentBuilder()
            val existingStream = doc.documentCatalog.metadata
            val parsed: org.w3c.dom.Document? = if (existingStream != null) {
                try { builder.parse(existingStream.exportXMPMetadata()) } catch (e: Exception) { null }
            } else null
            val xmpDoc: org.w3c.dom.Document = parsed ?: run {
                val d = builder.newDocument()
                val xmpmeta = d.createElementNS("adobe:ns:meta/", "x:xmpmeta")
                xmpmeta.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:x", "adobe:ns:meta/")
                d.appendChild(xmpmeta)
                val rdf = d.createElementNS(RDF_NS, "rdf:RDF")
                rdf.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:rdf", RDF_NS)
                xmpmeta.appendChild(rdf)
                d
            }

            if (createDate != null) {
                val existing = xmpDoc.getElementsByTagNameNS(XMP_NS, "CreateDate")
                repeat(existing.length) { existing.item(0).parentNode.removeChild(existing.item(0)) }
            }
            if (modDate != null) {
                val existing = xmpDoc.getElementsByTagNameNS(XMP_NS, "ModifyDate")
                repeat(existing.length) { existing.item(0).parentNode.removeChild(existing.item(0)) }
            }

            val rdfNodes = xmpDoc.getElementsByTagNameNS(RDF_NS, "RDF")
            val rdf: Element = if (rdfNodes.length > 0) rdfNodes.item(0) as Element else {
                val r = xmpDoc.createElementNS(RDF_NS, "rdf:RDF")
                r.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:rdf", RDF_NS)
                xmpDoc.documentElement.appendChild(r)
                r
            }
            var desc: Element? = null
            val descs = xmpDoc.getElementsByTagNameNS(RDF_NS, "Description")
            for (i in 0 until descs.length) {
                val d = descs.item(i) as Element
                if (d.getAttribute("xmlns:xmp") == XMP_NS) { desc = d; break }
            }
            if (desc == null) {
                desc = xmpDoc.createElementNS(RDF_NS, "rdf:Description")
                desc.setAttributeNS(RDF_NS, "rdf:about", "")
                desc.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:xmp", XMP_NS)
                rdf.appendChild(desc)
            }
            if (createDate != null) {
                val el = xmpDoc.createElementNS(XMP_NS, "xmp:CreateDate")
                el.textContent = calendarToXmpDate(createDate)
                desc.appendChild(el)
            }
            if (modDate != null) {
                val el = xmpDoc.createElementNS(XMP_NS, "xmp:ModifyDate")
                el.textContent = calendarToXmpDate(modDate)
                desc.appendChild(el)
            }

            val bytes = ByteArrayOutputStream().also { out ->
                TransformerFactory.newInstance().newTransformer()
                    .transform(DOMSource(xmpDoc), StreamResult(out))
            }.toByteArray()
            doc.documentCatalog.metadata = PDMetadata(doc, ByteArrayInputStream(bytes))
        }

        fun readProjectsFromXmp(doc: PDDocument): List<String> {
            val metaStream = doc.documentCatalog.metadata ?: return emptyList()
            return try {
                val factory = DocumentBuilderFactory.newInstance().also { it.isNamespaceAware = true }
                val xmlDoc = factory.newDocumentBuilder().parse(metaStream.exportXMPMetadata())
                val seqNodes = xmlDoc.getElementsByTagNameNS(MARGIN_NS, "Projects")
                if (seqNodes.length == 0) return emptyList()
                val lis = (seqNodes.item(0) as Element).getElementsByTagNameNS(RDF_NS, "li")
                (0 until lis.length).map { lis.item(it).textContent.trim() }.filter { it.isNotBlank() }
            } catch (e: Exception) {
                emptyList()
            }
        }

        fun writeProjectsToXmp(doc: PDDocument, projects: List<String>) {
            val factory = DocumentBuilderFactory.newInstance().also { it.isNamespaceAware = true }
            val builder = factory.newDocumentBuilder()

            val existingStream = doc.documentCatalog.metadata
            val parsed: org.w3c.dom.Document? = if (existingStream != null) {
                try { builder.parse(existingStream.exportXMPMetadata()) } catch (e: Exception) { null }
            } else null
            val xmpDoc: org.w3c.dom.Document = parsed ?: run {
                val d = builder.newDocument()
                val xmpmeta = d.createElementNS("adobe:ns:meta/", "x:xmpmeta")
                xmpmeta.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:x", "adobe:ns:meta/")
                d.appendChild(xmpmeta)
                val rdf = d.createElementNS(RDF_NS, "rdf:RDF")
                rdf.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:rdf", RDF_NS)
                xmpmeta.appendChild(rdf)
                d
            }

            // Remove any existing margin:Projects elements
            val existing = xmpDoc.getElementsByTagNameNS(MARGIN_NS, "Projects")
            repeat(existing.length) { existing.item(0).parentNode.removeChild(existing.item(0)) }

            if (projects.isNotEmpty()) {
                // Find the rdf:RDF element, creating it if missing
                val rdfNodes = xmpDoc.getElementsByTagNameNS(RDF_NS, "RDF")
                val rdf: Element = if (rdfNodes.length > 0) rdfNodes.item(0) as Element else {
                    val r = xmpDoc.createElementNS(RDF_NS, "rdf:RDF")
                    r.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:rdf", RDF_NS)
                    xmpDoc.documentElement.appendChild(r)
                    r
                }

                // Find or create a rdf:Description that carries the margin namespace
                var desc: Element? = null
                val descs = xmpDoc.getElementsByTagNameNS(RDF_NS, "Description")
                for (i in 0 until descs.length) {
                    val d = descs.item(i) as Element
                    if (d.getAttribute("xmlns:margin") == MARGIN_NS) { desc = d; break }
                }
                if (desc == null) {
                    desc = xmpDoc.createElementNS(RDF_NS, "rdf:Description")
                    desc.setAttributeNS(RDF_NS, "rdf:about", "")
                    desc.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:margin", MARGIN_NS)
                    rdf.appendChild(desc)
                }

                val projectsProp = xmpDoc.createElementNS(MARGIN_NS, "margin:Projects")
                val seq = xmpDoc.createElementNS(RDF_NS, "rdf:Seq")
                for (project in projects) {
                    val li = xmpDoc.createElementNS(RDF_NS, "rdf:li")
                    li.textContent = project
                    seq.appendChild(li)
                }
                projectsProp.appendChild(seq)
                desc.appendChild(projectsProp)
            }

            val bytes = ByteArrayOutputStream().also { out ->
                TransformerFactory.newInstance().newTransformer()
                    .transform(DOMSource(xmpDoc), StreamResult(out))
            }.toByteArray()

            doc.documentCatalog.metadata = PDMetadata(doc, ByteArrayInputStream(bytes))
        }

        fun readArxivFromXmp(doc: PDDocument): String {
            val metaStream = doc.documentCatalog.metadata ?: return ""
            return try {
                val factory = DocumentBuilderFactory.newInstance().also { it.isNamespaceAware = true }
                val xmlDoc = factory.newDocumentBuilder().parse(metaStream.exportXMPMetadata())
                val nodes = xmlDoc.getElementsByTagNameNS(MARGIN_NS, "ArxivId")
                if (nodes.length == 0) "" else nodes.item(0).textContent.trim()
            } catch (e: Exception) { "" }
        }

        fun writeArxivToXmp(doc: PDDocument, arxivId: String) {
            val factory = DocumentBuilderFactory.newInstance().also { it.isNamespaceAware = true }
            val builder = factory.newDocumentBuilder()

            val existingStream = doc.documentCatalog.metadata
            val parsed: org.w3c.dom.Document? = if (existingStream != null) {
                try { builder.parse(existingStream.exportXMPMetadata()) } catch (e: Exception) { null }
            } else null
            val xmpDoc: org.w3c.dom.Document = parsed ?: run {
                val d = builder.newDocument()
                val xmpmeta = d.createElementNS("adobe:ns:meta/", "x:xmpmeta")
                xmpmeta.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:x", "adobe:ns:meta/")
                d.appendChild(xmpmeta)
                val rdf = d.createElementNS(RDF_NS, "rdf:RDF")
                rdf.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:rdf", RDF_NS)
                xmpmeta.appendChild(rdf)
                d
            }

            val existing = xmpDoc.getElementsByTagNameNS(MARGIN_NS, "ArxivId")
            repeat(existing.length) { existing.item(0).parentNode.removeChild(existing.item(0)) }

            if (arxivId.isNotBlank()) {
                val rdfNodes = xmpDoc.getElementsByTagNameNS(RDF_NS, "RDF")
                val rdf: Element = if (rdfNodes.length > 0) rdfNodes.item(0) as Element else {
                    val r = xmpDoc.createElementNS(RDF_NS, "rdf:RDF")
                    r.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:rdf", RDF_NS)
                    xmpDoc.documentElement.appendChild(r)
                    r
                }

                var desc: Element? = null
                val descs = xmpDoc.getElementsByTagNameNS(RDF_NS, "Description")
                for (i in 0 until descs.length) {
                    val d = descs.item(i) as Element
                    if (d.getAttribute("xmlns:margin") == MARGIN_NS) { desc = d; break }
                }
                if (desc == null) {
                    desc = xmpDoc.createElementNS(RDF_NS, "rdf:Description")
                    desc.setAttributeNS(RDF_NS, "rdf:about", "")
                    desc.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:margin", MARGIN_NS)
                    rdf.appendChild(desc)
                }

                val arxivProp = xmpDoc.createElementNS(MARGIN_NS, "margin:ArxivId")
                arxivProp.textContent = arxivId
                desc.appendChild(arxivProp)
            }

            val bytes = ByteArrayOutputStream().also { out ->
                TransformerFactory.newInstance().newTransformer()
                    .transform(DOMSource(xmpDoc), StreamResult(out))
            }.toByteArray()

            doc.documentCatalog.metadata = PDMetadata(doc, ByteArrayInputStream(bytes))
        }

        fun readPeopleFromXmp(doc: PDDocument): List<String> {
            val metaStream = doc.documentCatalog.metadata ?: return emptyList()
            return try {
                val factory = DocumentBuilderFactory.newInstance().also { it.isNamespaceAware = true }
                val xmlDoc = factory.newDocumentBuilder().parse(metaStream.exportXMPMetadata())
                val seqNodes = xmlDoc.getElementsByTagNameNS(DC_NS, "contributor")
                if (seqNodes.length == 0) return emptyList()
                val lis = (seqNodes.item(0) as Element).getElementsByTagNameNS(RDF_NS, "li")
                (0 until lis.length).map { lis.item(it).textContent.trim() }.filter { it.isNotBlank() }
            } catch (e: Exception) {
                emptyList()
            }
        }

        fun writePeopleToXmp(doc: PDDocument, people: List<String>) {
            val factory = DocumentBuilderFactory.newInstance().also { it.isNamespaceAware = true }
            val builder = factory.newDocumentBuilder()

            val existingStream = doc.documentCatalog.metadata
            val parsed: org.w3c.dom.Document? = if (existingStream != null) {
                try { builder.parse(existingStream.exportXMPMetadata()) } catch (e: Exception) { null }
            } else null
            val xmpDoc: org.w3c.dom.Document = parsed ?: run {
                val d = builder.newDocument()
                val xmpmeta = d.createElementNS("adobe:ns:meta/", "x:xmpmeta")
                xmpmeta.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:x", "adobe:ns:meta/")
                d.appendChild(xmpmeta)
                val rdf = d.createElementNS(RDF_NS, "rdf:RDF")
                rdf.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:rdf", RDF_NS)
                xmpmeta.appendChild(rdf)
                d
            }

            val existing = xmpDoc.getElementsByTagNameNS(DC_NS, "contributor")
            repeat(existing.length) { existing.item(0).parentNode.removeChild(existing.item(0)) }

            if (people.isNotEmpty()) {
                val rdfNodes = xmpDoc.getElementsByTagNameNS(RDF_NS, "RDF")
                val rdf: Element = if (rdfNodes.length > 0) rdfNodes.item(0) as Element else {
                    val r = xmpDoc.createElementNS(RDF_NS, "rdf:RDF")
                    r.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:rdf", RDF_NS)
                    xmpDoc.documentElement.appendChild(r)
                    r
                }

                var desc: Element? = null
                val descs = xmpDoc.getElementsByTagNameNS(RDF_NS, "Description")
                for (i in 0 until descs.length) {
                    val d = descs.item(i) as Element
                    if (d.getAttribute("xmlns:dc") == DC_NS) { desc = d; break }
                }
                if (desc == null) {
                    desc = xmpDoc.createElementNS(RDF_NS, "rdf:Description")
                    desc.setAttributeNS(RDF_NS, "rdf:about", "")
                    desc.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:dc", DC_NS)
                    rdf.appendChild(desc)
                }

                val contributorProp = xmpDoc.createElementNS(DC_NS, "dc:contributor")
                val seq = xmpDoc.createElementNS(RDF_NS, "rdf:Seq")
                for (person in people) {
                    val li = xmpDoc.createElementNS(RDF_NS, "rdf:li")
                    li.textContent = person
                    seq.appendChild(li)
                }
                contributorProp.appendChild(seq)
                desc.appendChild(contributorProp)
            }

            val bytes = ByteArrayOutputStream().also { out ->
                TransformerFactory.newInstance().newTransformer()
                    .transform(DOMSource(xmpDoc), StreamResult(out))
            }.toByteArray()

            doc.documentCatalog.metadata = PDMetadata(doc, ByteArrayInputStream(bytes))
        }
    }
}
