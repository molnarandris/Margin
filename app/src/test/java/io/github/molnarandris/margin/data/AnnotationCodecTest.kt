package io.github.molnarandris.margin.data

import androidx.compose.ui.geometry.Offset
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationUnknown
import io.github.molnarandris.margin.ui.pdfviewer.InkStroke
import io.github.molnarandris.margin.ui.pdfviewer.StrokeColor
import io.github.molnarandris.margin.ui.pdfviewer.StrokeThickness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class AnnotationCodecTest {

    private fun newDoc(): Pair<PDDocument, PDPage> {
        val doc = PDDocument()
        val page = PDPage(PDRectangle(600f, 800f))
        doc.addPage(page)
        return doc to page
    }

    private fun saveAndReload(doc: PDDocument): PDDocument {
        val bytes = ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        doc.close()
        return PDDocument.load(bytes)
    }

    private val wave = (0..200).map { i -> Offset(0.2f + i * 0.001f, 0.3f + 0.01f * kotlin.math.sin(i / 10f)) }

    @Test
    fun inkRoundTripsWithFullGeometry() {
        val (doc, page) = newDoc()
        val group = "margin-ink-test"
        val strokes = listOf(
            InkStroke(1, wave, StrokeColor.BLUE, StrokeThickness.THICK, group),
            InkStroke(2, listOf(Offset(0.5f, 0.5f)), StrokeColor.BLUE, StrokeThickness.THICK, group),
        )
        AnnotationCodec.syncInk(doc, page, strokes, setOf(group), AnnotationAuthoring("Tester")) { "nearby text" }

        val reloaded = saveAndReload(doc)
        val rPage = reloaded.getPage(0)
        val ann = rPage.annotations.single()
        val dict = ann.cosObject
        // Standard fields other tools rely on
        assertEquals(group, ann.annotationName)
        assertEquals("Tester", dict.getString(COSName.T))
        assertNotNull(dict.getDictionaryObject(COSName.AP))
        assertEquals(4, dict.getInt(COSName.F))
        assertEquals("nearby text", dict.getString(COSName.getPDFName("MarginNearText")))
        val inkList = dict.getDictionaryObject(COSName.INKLIST) as COSArray
        assertEquals(wave.size * 2, (inkList.getObject(0) as COSArray).size())

        var id = 100
        val read = AnnotationCodec.readInkStrokes(rPage) { id++ }
        assertEquals(2, read.size)
        assertEquals(wave.size, read[0].points.size)
        assertEquals(StrokeColor.BLUE, read[0].color)
        assertEquals(StrokeThickness.THICK, read[0].thickness)
        assertEquals(group, read[0].groupId)
        read[0].points.zip(wave).forEach { (a, b) ->
            assertEquals(b.x, a.x, 0.0001f); assertEquals(b.y, a.y, 0.0001f)
        }
        assertEquals(1, read[1].points.size)
    }

    @Test
    fun onlyDirtyGroupsAreRewritten() {
        val (doc, page) = newDoc()
        val a = InkStroke(1, wave, groupId = "A")
        val b = InkStroke(2, wave.map { it + Offset(0f, 0.2f) }, groupId = "B")
        AnnotationCodec.syncInk(doc, page, listOf(a, b), setOf("A", "B"), AnnotationAuthoring("x")) { null }
        val untouched = page.annotations.first { it.annotationName == "B" }.cosObject

        // Erase group A: only A's annotation goes away, B's dictionary is the same object.
        AnnotationCodec.syncInk(doc, page, listOf(b), setOf("A"), AnnotationAuthoring("x")) { null }
        assertEquals(listOf("B"), page.annotations.map { it.annotationName })
        assertTrue(untouched === page.annotations.single().cosObject)
    }

    @Test
    fun rewriteKeepsOriginalAuthor() {
        val (doc, page) = newDoc()
        val s = InkStroke(1, wave, groupId = "G")
        AnnotationCodec.syncInk(doc, page, listOf(s), setOf("G"), AnnotationAuthoring("Collaborator")) { null }
        AnnotationCodec.syncInk(doc, page, listOf(s.copy(points = wave.map { it + Offset(0.01f, 0f) })),
            setOf("G"), AnnotationAuthoring("Me")) { null }
        assertEquals("Collaborator", page.annotations.single().cosObject.getString(COSName.T))
    }

    @Test
    fun readsLegacyMarginInkFromAppearanceStream() {
        // Old format: InkList holds only start/end, the full path lives in /AP.
        val (doc, page) = newDoc()
        val ap = PDStream(doc)
        ap.createOutputStream().use {
            it.write("q 1 J 1 j 1.5 w 0 0 0 RG 100 700 m 110 690 120 680 130 670 c 140 660 150 650 160 640 c S Q".toByteArray())
        }
        val dict = COSDictionary().apply {
            setName(COSName.TYPE, "Annot"); setName(COSName.SUBTYPE, "Ink")
            setItem(COSName.INKLIST, COSArray().apply {
                add(COSArray().apply { listOf(100f, 700f, 160f, 640f).forEach { add(COSFloat(it)) } })
            })
            setItem(COSName.AP, COSDictionary().apply { setItem(COSName.N, ap.cosObject) })
            setString(COSName.NM, "ink-7,8")
            setItem(COSName.BS, COSDictionary().apply { setItem(COSName.W, COSFloat(1.5f)) })
        }
        page.annotations = listOf(PDAnnotationUnknown(dict))
        val read = AnnotationCodec.readInkStrokes(page) { 0 }
        assertEquals(1, read.size)
        assertEquals(3, read[0].points.size)
        assertEquals("ink-7,8", read[0].groupId)
        assertEquals(StrokeThickness.MEDIUM, read[0].thickness)
    }

    @Test
    fun foreignInkWithoutNameGetsAnId() {
        val (_, page) = newDoc()
        val dict = COSDictionary().apply {
            setName(COSName.TYPE, "Annot"); setName(COSName.SUBTYPE, "Ink")
            setItem(COSName.INKLIST, COSArray().apply {
                add(COSArray().apply { listOf(10f, 10f, 20f, 20f, 30f, 10f).forEach { add(COSFloat(it)) } })
            })
        }
        page.annotations = listOf(PDAnnotationUnknown(dict))
        val read = AnnotationCodec.readInkStrokes(page) { 0 }
        assertEquals(3, read.single().points.size)
        assertTrue(read.single().groupId.isNotBlank())
        assertEquals(read.single().groupId, page.annotations.single().annotationName)
    }

    /** Writes a sample file for checking with external tools (build/codec-sample.pdf). */
    @Test
    fun writesSampleFileForExternalTools() {
        val (doc, page) = newDoc()
        val strokes = listOf(
            InkStroke(1, wave, StrokeColor.BLACK, StrokeThickness.MEDIUM, "margin-ink-a"),
            InkStroke(2, wave.map { it + Offset(0f, 0.05f) }, StrokeColor.RED, StrokeThickness.THICK, "margin-ink-b"),
            InkStroke(3, listOf(Offset(0.5f, 0.6f)), StrokeColor.BLUE, StrokeThickness.THICK, "margin-ink-c"),
        )
        AnnotationCodec.syncInk(doc, page, strokes, strokes.map { it.groupId }.toSet(), AnnotationAuthoring("Tester")) { "near" }
        val out = java.io.File("build/codec-sample.pdf")
        out.parentFile?.mkdirs()
        doc.save(out)
        doc.close()
        assertTrue(out.length() > 0)
    }
}
