package io.github.molnarandris.margin.ui.pdfviewer

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * All tunables of scribble-to-erase in one place. Tune these against collected reports.
 *
 * Geometry is measured in PDF points (1/72 in of the page), so "is the scribble on the ink"
 * scales with the content and doesn't depend on zoom. Speed is measured physically, in mm/s
 * on the screen, because it describes the hand's motion, which zoom doesn't change.
 */
data class ScribbleConfig(
    /** Minimum back-and-forth reversals along the oscillation axis. */
    val minReversals: Int = 4,
    /** A reversal only counts if the pen retreats by this fraction of the axis extent. */
    val reversalHysteresis: Float = 0.25f,
    /** Path length ÷ (extent along both axes); a dense back-and-forth scores high. */
    val minDensity: Float = 2.0f,
    /** Mean pen speed on screen in mm/s; scribbles are fast, writing is slower. */
    val minSpeedMmPerSec: Float = 50f,
    /**
     * Fraction of the scribble's length that must lie on existing ink. Keeps zig-zags drawn
     * on blank paper as ink. Text has gaps between letters, so this can't be close to 1;
     * neighbouring words are protected by [minTargetCoverage] instead.
     */
    val minOnInkFraction: Float = 0.35f,
    /** Distance (pt) within which a scribble point counts as "on ink". */
    val onInkDistancePt: Float = 2.0f,
    /** Fraction of a target stroke's length that must be covered by the scribble. */
    val minTargetCoverage: Float = 0.6f,
    /** Extra margin (pt) around the scribble's hull when testing target coverage. */
    val coverageMarginPt: Float = 1.0f,
    /** Minimum scribble length (pt). */
    val minLengthPt: Float = 15f,
)

data class ScribbleFeatures(
    val lengthPt: Float,
    val extentMajorPt: Float,
    val extentMinorPt: Float,
    val reversals: Int,
    val density: Float,
    val durationMs: Float,
    val speedMmPerSec: Float,
    val onInkFraction: Float,
)

data class ScribbleDecision(
    val isScribble: Boolean,
    val features: ScribbleFeatures,
    /** Ids of strokes to erase; empty if not a scribble. */
    val targetIds: List<Int>,
    /** Coverage of each candidate stroke that intersects the scribble's bounds (id → 0..1). */
    val candidateCoverage: Map<Int, Float>,
    /** Which gate rejected it, for reports; null when accepted. */
    val rejectedBy: String?,
)

object ScribbleDetector {

    /**
     * [points] are normalized page coordinates of the candidate scribble, [timesMs] the
     * matching timestamps (ms since stroke start). [strokes] are the other strokes on the page.
     * [screenMmPerPt] is how many millimetres one page point spans on screen while drawing.
     */
    fun evaluate(
        points: List<Offset>,
        timesMs: List<Float>,
        strokes: List<InkStroke>,
        pageW: Float,
        pageH: Float,
        screenMmPerPt: Float,
        config: ScribbleConfig = ScribbleConfig(),
    ): ScribbleDecision {
        val pts = points.map { Offset(it.x * pageW, it.y * pageH) }
        val features0 = shapeFeatures(pts, timesMs, screenMmPerPt, config)
        fun reject(reason: String, f: ScribbleFeatures = features0, cov: Map<Int, Float> = emptyMap()) =
            ScribbleDecision(false, f, emptyList(), cov, reason)

        if (pts.size < 6) return reject("too_few_points")
        if (features0.lengthPt < config.minLengthPt) return reject("too_short")
        if (features0.reversals < config.minReversals) return reject("reversals")
        if (features0.density < config.minDensity) return reject("density")
        if (features0.speedMmPerSec < config.minSpeedMmPerSec) return reject("speed")

        // Candidates: strokes whose bounds touch the scribble's bounds.
        val minX = pts.minOf { it.x } - config.coverageMarginPt
        val maxX = pts.maxOf { it.x } + config.coverageMarginPt
        val minY = pts.minOf { it.y } - config.coverageMarginPt
        val maxY = pts.maxOf { it.y } + config.coverageMarginPt
        val candidates = strokes.mapNotNull { s ->
            val sp = s.points.map { Offset(it.x * pageW, it.y * pageH) }
            if (sp.maxOf { it.x } < minX || sp.minOf { it.x } > maxX ||
                sp.maxOf { it.y } < minY || sp.minOf { it.y } > maxY) null else s to sp
        }

        val onInk = if (candidates.isEmpty()) 0f else {
            val segs = candidates.map { it.second }
            fractionOfPath(pts) { p -> segs.any { distanceToPolyline(p, it) <= config.onInkDistancePt } }
        }
        val features = features0.copy(onInkFraction = onInk)
        if (onInk < config.minOnInkFraction) return reject("not_on_ink", features)

        val hull = convexHull(pts)
        val coverage = candidates.associate { (s, sp) ->
            s.id to fractionOfPath(sp) { p ->
                pointInPolygon(p, hull) || distanceToPolyline(p, hull + hull.first()) <= config.coverageMarginPt
            }
        }
        val targets = coverage.filter { it.value >= config.minTargetCoverage }.keys.toList()
        if (targets.isEmpty()) return reject("no_targets", features, coverage)
        return ScribbleDecision(true, features, targets, coverage, null)
    }

    internal fun shapeFeatures(pts: List<Offset>, timesMs: List<Float>, screenMmPerPt: Float, config: ScribbleConfig): ScribbleFeatures {
        if (pts.size < 2) return ScribbleFeatures(0f, 0f, 0f, 0, 0f, 0f, 0f, 0f)
        var length = 0f
        for (i in 1 until pts.size) length += (pts[i] - pts[i - 1]).getDistance()

        // Principal axes from the covariance of the points.
        val mx = pts.sumOf { it.x.toDouble() } / pts.size
        val my = pts.sumOf { it.y.toDouble() } / pts.size
        var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        for (p in pts) { val dx = p.x - mx; val dy = p.y - my; sxx += dx * dx; syy += dy * dy; sxy += dx * dy }
        val theta = 0.5 * atan2(2 * sxy, sxx - syy)
        val u = Offset(cos(theta).toFloat(), sin(theta).toFloat())
        val v = Offset(-u.y, u.x)
        val projU = pts.map { it.x * u.x + it.y * u.y }
        val projV = pts.map { it.x * v.x + it.y * v.y }
        val extentU = projU.max() - projU.min()
        val extentV = projV.max() - projV.min()

        // A scribble oscillates along one axis; it may also progress along the other
        // (zig-zag across a word), so count reversals on both and keep the larger.
        val reversals = maxOf(
            countReversals(projU, maxOf(extentU * config.reversalHysteresis, 0.8f)),
            countReversals(projV, maxOf(extentV * config.reversalHysteresis, 0.8f)),
        )
        val density = length / maxOf(extentU + extentV, 1f)
        val duration = if (timesMs.size >= 2) (timesMs.last() - timesMs.first()).coerceAtLeast(1f) else 0f
        val speed = if (duration > 0f) length * screenMmPerPt / (duration / 1000f) else 0f
        return ScribbleFeatures(
            lengthPt = length,
            extentMajorPt = maxOf(extentU, extentV),
            extentMinorPt = minOf(extentU, extentV),
            reversals = reversals,
            density = density,
            durationMs = duration,
            speedMmPerSec = speed,
            onInkFraction = 0f,
        )
    }

    /** Counts direction reversals of a 1-D signal, ignoring wiggles smaller than [hysteresis]. */
    internal fun countReversals(s: List<Float>, hysteresis: Float): Int {
        if (s.size < 3) return 0
        var reversals = 0
        var dir = 0           // +1 rising, -1 falling, 0 unknown
        var extreme = s[0]    // running extreme in the current direction
        for (x in s) {
            when (dir) {
                0 -> if (abs(x - extreme) >= hysteresis) { dir = if (x > extreme) 1 else -1; extreme = x }
                1 -> if (x > extreme) extreme = x else if (extreme - x >= hysteresis) { reversals++; dir = -1; extreme = x }
                -1 -> if (x < extreme) extreme = x else if (x - extreme >= hysteresis) { reversals++; dir = 1; extreme = x }
            }
        }
        return reversals
    }

    /** Fraction of a polyline's length whose sample points satisfy [inside]. */
    private fun fractionOfPath(pts: List<Offset>, inside: (Offset) -> Boolean): Float {
        if (pts.isEmpty()) return 0f
        if (pts.size == 1) return if (inside(pts[0])) 1f else 0f
        var total = 0f; var covered = 0f
        for (i in 1 until pts.size) {
            val a = pts[i - 1]; val b = pts[i]
            val len = (b - a).getDistance()
            // Sample long segments so a coarse polyline isn't judged by its endpoints only.
            val steps = (len / 0.75f).toInt().coerceIn(1, 64)
            for (k in 0 until steps) {
                val t = (k + 0.5f) / steps
                val p = Offset(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
                if (inside(p)) covered += len / steps
            }
            total += len
        }
        return if (total <= 0f) (if (inside(pts[0])) 1f else 0f) else covered / total
    }

    internal fun distanceToPolyline(p: Offset, poly: List<Offset>): Float {
        if (poly.size == 1) return (p - poly[0]).getDistance()
        var best = Float.MAX_VALUE
        for (i in 1 until poly.size) best = minOf(best, pointToSegmentDist(p, poly[i - 1], poly[i]))
        return best
    }
}

internal fun pointToSegmentDist(p: Offset, a: Offset, b: Offset): Float {
    val dx = b.x - a.x; val dy = b.y - a.y
    val lenSq = dx * dx + dy * dy
    if (lenSq == 0f) return hypot(p.x - a.x, p.y - a.y)
    val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq).coerceIn(0f, 1f)
    return hypot(p.x - (a.x + t * dx), p.y - (a.y + t * dy))
}
