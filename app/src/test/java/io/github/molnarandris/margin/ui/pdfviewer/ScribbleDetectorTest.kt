package io.github.molnarandris.margin.ui.pdfviewer

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Synthetic geometry in PDF points on a 600 × 800 pt page. Screen scale 0.35 mm/pt is
 * roughly a tablet showing a page at fit-width.
 */
class ScribbleDetectorTest {

    private val pageW = 600f
    private val pageH = 800f
    private val mmPerPt = 0.35f
    private var nextId = 0

    private fun norm(p: Offset) = Offset(p.x / pageW, p.y / pageH)

    /** A word of [letters] "n"-like letters in the box (x, baseline-h .. baseline). */
    private fun word(x: Float, baseline: Float, width: Float, height: Float = 8f, letters: Int = 5): List<InkStroke> {
        val lw = width / letters
        return (0 until letters).map { i ->
            val x0 = x + i * lw
            val pts = listOf(
                Offset(x0, baseline), Offset(x0, baseline - height),
                Offset(x0 + lw * 0.4f, baseline - height * 1.05f), Offset(x0 + lw * 0.7f, baseline - height * 0.8f),
                Offset(x0 + lw * 0.75f, baseline),
            )
            InkStroke(nextId++, interpolate(pts, 0.5f).map(::norm))
        }
    }

    /** Vertical zig-zag across [x0, x0+width] covering [top, bottom], drawn in [durationMs]. */
    private fun scribble(x0: Float, width: Float, top: Float, bottom: Float, passes: Int, durationMs: Float): Pair<List<Offset>, List<Float>> {
        val corners = (0..passes).map { i ->
            Offset(x0 + width * i / passes, if (i % 2 == 0) top else bottom)
        }
        val pts = interpolate(corners, 0.5f)
        val times = pts.indices.map { it * durationMs / (pts.size - 1) }
        return pts.map(::norm) to times
    }

    /** Handwriting-like "mmm": up-down arches. */
    private fun mmm(x0: Float, baseline: Float, durationMs: Float): Pair<List<Offset>, List<Float>> {
        val corners = mutableListOf(Offset(x0, baseline))
        var x = x0
        repeat(3) {
            repeat(2) {
                corners += Offset(x + 1f, baseline - 7f); corners += Offset(x + 3f, baseline - 7.5f)
                corners += Offset(x + 4f, baseline); x += 4f
            }
            x += 1f
        }
        val pts = interpolate(corners, 0.5f)
        return pts.map(::norm) to pts.indices.map { it * durationMs / (pts.size - 1) }
    }

    private fun interpolate(corners: List<Offset>, step: Float): List<Offset> {
        val out = mutableListOf(corners.first())
        for (i in 1 until corners.size) {
            val a = corners[i - 1]; val b = corners[i]
            val n = ((b - a).getDistance() / step).toInt().coerceAtLeast(1)
            for (k in 1..n) out += a + (b - a) * (k.toFloat() / n)
        }
        return out
    }

    private fun evaluate(s: Pair<List<Offset>, List<Float>>, strokes: List<InkStroke>, mm: Float = mmPerPt) =
        ScribbleDetector.evaluate(s.first, s.second, strokes, pageW, pageH, mm)

    @Test
    fun scribbleOverAWordErasesTheWholeWord() {
        val w = word(100f, 110f, 60f)
        val d = evaluate(scribble(98f, 64f, 100f, 112f, passes = 14, durationMs = 600f), w)
        assertTrue("rejected by ${d.rejectedBy}: ${d.features}", d.isScribble)
        assertEquals(w.map { it.id }.toSet(), d.targetIds.toSet())
    }

    @Test
    fun neighbouringWordSurvives() {
        val a = word(100f, 110f, 60f)
        val b = word(168f, 110f, 60f)
        val d = evaluate(scribble(98f, 64f, 100f, 112f, passes = 14, durationMs = 600f), a + b)
        assertTrue(d.isScribble)
        assertTrue("neighbour erased: ${d.candidateCoverage}", b.none { it.id in d.targetIds })
    }

    @Test
    fun dotAboveTheScribbledWordSurvives() {
        val w = word(100f, 110f, 60f)
        val dot = InkStroke(nextId++, listOf(norm(Offset(130f, 92f))))
        val d = evaluate(scribble(98f, 64f, 100f, 112f, passes = 14, durationMs = 600f), w + dot)
        assertTrue(d.isScribble)
        assertFalse(dot.id in d.targetIds)
    }

    @Test
    fun handwritingOnABlankPageIsNotAScribble() {
        val d = evaluate(mmm(100f, 200f, durationMs = 1500f), emptyList())
        assertFalse(d.isScribble)
    }

    @Test
    fun handwritingOverExistingInkIsNotAScribble() {
        // Writing "mmm" right on top of earlier ink, e.g. a correction, at writing speed.
        val w = word(100f, 200f, 30f)
        val d = evaluate(mmm(100f, 200f, durationMs = 1500f), w)
        assertFalse("erased by a slow 'mmm': ${d.features}", d.isScribble)
    }

    @Test
    fun zigZagOverEmptySpaceKeepsTheStroke() {
        val d = evaluate(scribble(300f, 60f, 300f, 312f, passes = 14, durationMs = 600f), word(100f, 110f, 60f))
        assertFalse(d.isScribble)
        assertEquals("not_on_ink", d.rejectedBy)
    }

    @Test
    fun decisionDoesNotDependOnZoom() {
        // The same physical hand motion at 3× zoom spans a third of the page points.
        val w1 = word(100f, 110f, 60f)
        val d1 = evaluate(scribble(98f, 64f, 100f, 112f, passes = 14, durationMs = 600f), w1, mmPerPt)
        val w3 = word(100f, 110f, 20f, height = 8f / 3f)
        val d3 = evaluate(scribble(99.3f, 21.3f, 106.7f, 110.7f, passes = 14, durationMs = 600f), w3, mmPerPt * 3f)
        assertEquals(d1.isScribble, d3.isScribble)
        assertEquals(d1.features.speedMmPerSec, d3.features.speedMmPerSec, d1.features.speedMmPerSec * 0.05f)
    }

    @Test
    fun reversalsIgnoreSmallWiggles() {
        val signal = listOf(0f, 0.2f, 0.1f, 0.3f, 5f, 4.8f, 5.1f, 0f, 0.3f, 0.1f, 5f)
        assertEquals(2, ScribbleDetector.countReversals(signal, hysteresis = 1f))
    }
}
