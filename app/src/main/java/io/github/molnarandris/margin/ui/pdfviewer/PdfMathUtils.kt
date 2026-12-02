package io.github.molnarandris.margin.ui.pdfviewer

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.IntSize
import kotlin.math.sqrt

internal fun rdpSimplify(points: List<Offset>, epsilon: Float): List<Offset> {
    if (points.size < 3) return points
    val first = points.first(); val last = points.last()
    val dx = last.x - first.x; val dy = last.y - first.y
    val lenSq = dx * dx + dy * dy
    var maxDist = 0f; var maxIdx = 0
    for (i in 1 until points.size - 1) {
        val dist = if (lenSq == 0f) {
            val ex = points[i].x - first.x; val ey = points[i].y - first.y
            sqrt(ex * ex + ey * ey)
        } else {
            val t = ((points[i].x - first.x) * dx + (points[i].y - first.y) * dy) / lenSq
            val cx = first.x + t * dx; val cy = first.y + t * dy
            val ex = points[i].x - cx; val ey = points[i].y - cy
            sqrt(ex * ex + ey * ey)
        }
        if (dist > maxDist) { maxDist = dist; maxIdx = i }
    }
    return if (maxDist > epsilon) {
        val left = rdpSimplify(points.subList(0, maxIdx + 1), epsilon)
        val right = rdpSimplify(points.subList(maxIdx, points.size), epsilon)
        left.dropLast(1) + right
    } else {
        listOf(first, last)
    }
}

// Build a smooth Catmull-Rom spline as a Compose Path. Points must already be in pixel space.
internal fun catmullRomPath(pts: List<Offset>): Path {
    val path = Path()
    if (pts.isEmpty()) return path
    path.moveTo(pts[0].x, pts[0].y)
    if (pts.size < 3) {
        pts.drop(1).forEach { path.lineTo(it.x, it.y) }
        return path
    }
    for (i in 0 until pts.size - 1) {
        val prev = if (i == 0) i else i - 1
        val next2 = if (i + 2 >= pts.size) pts.size - 1 else i + 2
        val p = pts[i]; val q = pts[i + 1]
        val pp = pts[prev]; val nn = pts[next2]
        val cp1x = p.x + (q.x - pp.x) / 6f; val cp1y = p.y + (q.y - pp.y) / 6f
        val cp2x = q.x - (nn.x - p.x) / 6f; val cp2y = q.y - (nn.y - p.y) / 6f
        path.cubicTo(cp1x, cp1y, cp2x, cp2y, q.x, q.y)
    }
    return path
}

/** Convex hull (Andrew's monotone chain), counter-clockwise in a y-down space. */
internal fun convexHull(pts: List<Offset>): List<Offset> {
    val points = pts.distinct().sortedWith(compareBy({ it.x }, { it.y }))
    if (points.size < 3) return points
    fun cross(o: Offset, a: Offset, b: Offset) = (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)
    val lower = mutableListOf<Offset>()
    for (p in points) {
        while (lower.size >= 2 && cross(lower[lower.size - 2], lower.last(), p) <= 0f) lower.removeAt(lower.lastIndex)
        lower.add(p)
    }
    val upper = mutableListOf<Offset>()
    for (p in points.asReversed()) {
        while (upper.size >= 2 && cross(upper[upper.size - 2], upper.last(), p) <= 0f) upper.removeAt(upper.lastIndex)
        upper.add(p)
    }
    return lower.dropLast(1) + upper.dropLast(1)
}

internal fun isApproxRectangle(points: List<Offset>): Boolean {
    if (points.size < 10) return false
    val minX = points.minOf { it.x }; val maxX = points.maxOf { it.x }
    val minY = points.minOf { it.y }; val maxY = points.maxOf { it.y }
    val dx = maxX - minX; val dy = maxY - minY
    val bboxDiag = sqrt(dx * dx + dy * dy)
    val simplified = rdpSimplify(points, epsilon = bboxDiag * 0.04f)
    if (simplified.size < 4) return false
    var cornerCount = 0
    for (i in simplified.indices) {
        val prev = simplified[(i - 1 + simplified.size) % simplified.size]
        val curr = simplified[i]
        val next = simplified[(i + 1) % simplified.size]
        val v1x = curr.x - prev.x; val v1y = curr.y - prev.y
        val v2x = next.x - curr.x; val v2y = next.y - curr.y
        val dot = v1x * v2x + v1y * v2y
        val mag = sqrt(v1x * v1x + v1y * v1y) * sqrt(v2x * v2x + v2y * v2y)
        if (mag == 0f) continue
        // Require a genuinely sharp corner (angle > ~73°); smooth ellipse curves stay below this.
        if ((dot / mag).coerceIn(-1f, 1f) < 0.3f) cornerCount++
    }
    return cornerCount in 3..6
}

// Returns true if the drawn path is approximately closed (end ≈ start relative to bounding-box size).
internal fun isApproxClosed(points: List<Offset>): Boolean {
    if (points.size < 20) return false
    val minX = points.minOf { it.x }; val maxX = points.maxOf { it.x }
    val minY = points.minOf { it.y }; val maxY = points.maxOf { it.y }
    val bboxDiag = sqrt((maxX - minX) * (maxX - minX) + (maxY - minY) * (maxY - minY))
    if (bboxDiag < 50f) return false
    val dx = points.last().x - points.first().x
    val dy = points.last().y - points.first().y
    return sqrt(dx * dx + dy * dy) < bboxDiag * 0.30f
}

internal fun isApproxStraightLine(points: List<Offset>): Boolean {
    if (points.size < 2) return false
    val first = points.first(); val last = points.last()
    val dx = last.x - first.x; val dy = last.y - first.y
    val lineLen = sqrt(dx * dx + dy * dy)
    if (lineLen < 40f) return false
    val lenSq = lineLen * lineLen
    var maxDev = 0f
    for (pt in points) {
        val ex = pt.x - first.x; val ey = pt.y - first.y
        val dist = if (lenSq == 0f) sqrt(ex * ex + ey * ey)
        else {
            val t = (ex * dx + ey * dy) / lenSq
            val cx = first.x + t * dx; val cy = first.y + t * dy
            sqrt((pt.x - cx) * (pt.x - cx) + (pt.y - cy) * (pt.y - cy))
        }
        if (dist > maxDev) maxDev = dist
    }
    return maxDev < lineLen * 0.05f
}

// Snaps `end` to horizontal or vertical relative to `start` if within 2° of those axes.
internal fun snapToCardinal(start: Offset, end: Offset): Offset {
    val dx = end.x - start.x; val dy = end.y - start.y
    val ax = kotlin.math.abs(dx); val ay = kotlin.math.abs(dy)
    return when {
        ay > 0f && ax / ay > 28.636f -> Offset(end.x, start.y)
        ax > 0f && ay / ax > 28.636f -> Offset(start.x, end.y)
        else -> end
    }
}

// Ray-casting point-in-polygon test (all in the same coordinate space).
internal fun pointInPolygon(pt: Offset, poly: List<Offset>): Boolean {
    var inside = false
    var j = poly.size - 1
    for (i in poly.indices) {
        val xi = poly[i].x; val yi = poly[i].y
        val xj = poly[j].x; val yj = poly[j].y
        if ((yi > pt.y) != (yj > pt.y) && pt.x < (xj - xi) * (pt.y - yi) / (yj - yi) + xi)
            inside = !inside
        j = i
    }
    return inside
}

// Fraction of a stroke's points (un-normalized to screen pixels) that are inside the polygon.
internal fun fractionInsidePolygon(stroke: InkStroke, polyPx: List<Offset>, pageSize: IntSize): Float {
    if (stroke.points.isEmpty()) return 0f
    val pts = stroke.points.map { Offset(it.x * pageSize.width, it.y * pageSize.height) }
    return pts.count { pointInPolygon(it, polyPx) }.toFloat() / pts.size
}

// Tight bounding box of all stroke points in screen-pixel space, with padding.
internal fun computeSelectionBounds(strokes: List<InkStroke>, pageSize: IntSize): Rect {
    val allPts = strokes.flatMap { it.points }
    val pad = 12f
    return Rect(
        left   = allPts.minOf { it.x } * pageSize.width  - pad,
        top    = allPts.minOf { it.y } * pageSize.height - pad,
        right  = allPts.maxOf { it.x } * pageSize.width  + pad,
        bottom = allPts.maxOf { it.y } * pageSize.height + pad
    )
}
