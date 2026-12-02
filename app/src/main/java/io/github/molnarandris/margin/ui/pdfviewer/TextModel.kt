package io.github.molnarandris.margin.ui.pdfviewer

import android.graphics.RectF

/** One character. bounds.top is the baseline (see CLAUDE.md), PR space. */
data class TextChar(val text: String, val bounds: RectF)

data class TextWord(
    val text: String,
    val bounds: RectF,   // PR space; top = baseline
    val chars: List<TextChar>
)

/** Groups chars into lines by baseline proximity, top-to-bottom, each line left-to-right. */
internal fun groupIntoLines(chars: List<TextChar>): List<List<TextChar>> {
    if (chars.isEmpty()) return emptyList()
    val threshold = chars.map { it.bounds.height() }.average().toFloat() * 0.5f
    val lines = mutableListOf<MutableList<TextChar>>()
    for (char in chars.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))) {
        val line = lines.firstOrNull { kotlin.math.abs(it.first().bounds.top - char.bounds.top) < threshold }
        if (line != null) line.add(char) else lines.add(mutableListOf(char))
    }
    return lines
}

/** Text of [selected] chars in extraction order, words separated by spaces. */
internal fun selectedText(words: List<TextWord>, selected: Collection<TextChar>): String {
    val set = selected.toHashSet()
    return words.filter { w -> w.chars.any { it in set } }
        .joinToString(" ") { w -> w.chars.filter { it in set }.joinToString("") { it.text } }
}

/**
 * Text of the line nearest to a region given in PR space, for annotation context.
 * Returns at most [maxChars] characters.
 */
internal fun textNear(words: List<TextWord>, left: Float, top: Float, right: Float, bottom: Float, maxChars: Int = 200): String? {
    if (words.isEmpty()) return null
    val cy = (top + bottom) / 2f
    val nearest = words.minByOrNull { w ->
        val wTop = w.bounds.top - w.bounds.height()
        val dy = when { cy < wTop -> wTop - cy; cy > w.bounds.top -> cy - w.bounds.top; else -> 0f }
        val dx = when { right < w.bounds.left -> w.bounds.left - right; left > w.bounds.right -> left - w.bounds.right; else -> 0f }
        dy * 4f + dx
    } ?: return null
    val baseline = nearest.bounds.top
    val tol = nearest.bounds.height() * 0.5f
    val line = words.filter { kotlin.math.abs(it.bounds.top - baseline) < tol }.sortedBy { it.bounds.left }
    return line.joinToString(" ") { it.text }.take(maxChars).ifBlank { null }
}
