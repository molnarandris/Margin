package io.github.molnarandris.margin.ui.pdfviewer

import androidx.compose.ui.geometry.Offset

/**
 * Decides whether a newly drawn [stroke] belongs to the same word-level group as [group]
 * (the strokes of the most recent group on the page).
 *
 * Coordinates are normalized; [pageW]/[pageH] (points) restore the real aspect ratio.
 */
internal fun continuesInkGroup(
    group: List<InkStroke>,
    stroke: InkStroke,
    msSinceLastStroke: Long,
    pageW: Float,
    pageH: Float,
): Boolean {
    if (group.isEmpty()) return false
    val first = group.first()
    if (stroke.color != first.color || stroke.thickness != first.thickness) return false
    if (msSinceLastStroke > 4000L) return false

    fun bbox(pts: List<Offset>) = floatArrayOf(
        pts.minOf { it.x } * pageW, pts.minOf { it.y } * pageH,
        pts.maxOf { it.x } * pageW, pts.maxOf { it.y } * pageH,
    )
    val g = bbox(group.flatMap { it.points })
    val s = bbox(stroke.points)
    // Typical letter size: the larger of the two heights, but at least a few points.
    val size = maxOf(g[3] - g[1], s[3] - s[1], 4f)

    val gapX = maxOf(s[0] - g[2], g[0] - s[2], 0f)
    val gapY = maxOf(s[1] - g[3], g[1] - s[3], 0f)
    if (gapX <= size * 0.15f && gapY <= size * 0.25f) return true  // i-dots, t-crosses, corrections
    if (msSinceLastStroke > 700L) return false                      // a pause starts a new word
    // Written in quick succession: same word unless there is a word gap or a new line.
    return gapY <= size * 0.5f && gapX <= size * 0.6f
}
