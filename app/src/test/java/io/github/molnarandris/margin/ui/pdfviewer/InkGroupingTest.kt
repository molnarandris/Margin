package io.github.molnarandris.margin.ui.pdfviewer

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InkGroupingTest {
    private val w = 600f
    private val h = 800f

    /** A stroke filling the box (x, y, width, height) in points. */
    private fun stroke(x: Float, y: Float, width: Float = 5f, height: Float = 8f, color: StrokeColor = StrokeColor.BLACK) =
        InkStroke(0, listOf(Offset(x / w, (y + height) / h), Offset((x + width) / w, y / h)), color = color)

    @Test
    fun nextLetterWrittenQuicklyJoinsTheWord() =
        assertTrue(continuesInkGroup(listOf(stroke(100f, 100f)), stroke(106f, 100f), 200, w, h))

    @Test
    fun wordGapStartsANewGroup() =
        assertFalse(continuesInkGroup(listOf(stroke(100f, 100f)), stroke(115f, 100f), 200, w, h))

    @Test
    fun newLineStartsANewGroup() =
        assertFalse(continuesInkGroup(listOf(stroke(100f, 100f)), stroke(100f, 115f), 200, w, h))

    @Test
    fun pauseStartsANewGroupUnlessTouchingTheWord() {
        val group = listOf(stroke(100f, 100f, width = 20f))
        assertFalse(continuesInkGroup(group, stroke(122f, 100f), 1500, w, h))
        // i-dot added later, right above the word
        assertTrue(continuesInkGroup(group, stroke(110f, 98f, width = 1f, height = 1f), 1500, w, h))
    }

    @Test
    fun colourChangeStartsANewGroup() =
        assertFalse(continuesInkGroup(listOf(stroke(100f, 100f)), stroke(104f, 100f, color = StrokeColor.RED), 100, w, h))
}
