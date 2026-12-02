package io.github.molnarandris.margin.ui.pdfviewer

import android.view.MotionEvent
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.brush.Brush
import androidx.ink.brush.StockBrushes
import androidx.ink.strokes.Stroke as InkLibStroke
import androidx.input.motionprediction.MotionEventPredictor
import kotlin.math.hypot

/** What the stylus controller reports back to the page. All points are page pixels. */
internal interface StylusCallbacks {
    /** Pen stroke finished. [times] are ms since the stroke started. */
    fun onStroke(points: List<Offset>, times: List<Float>)
    /** Pen held still on a closed loop: select what's inside. */
    fun onLasso(points: List<Offset>)
    /** Live straight-line preview while the pen is still down; null clears it. */
    fun onStraightLinePreview(start: Offset, end: Offset)
    fun onStraightLineFinished(start: Offset, end: Offset)
    /** Eraser end / side button: an erase gesture starts, continues along [segment], ends. */
    fun onEraseStart()
    fun onErase(segment: List<Offset>)
    fun onEraseEnd()
    /** Hold progress (0..1) toward lasso or straight-line; null = none. */
    fun onHoldProgress(kind: HoldKind?, progress: Float, at: Offset)
}

internal enum class HoldKind { LASSO, STRAIGHT_LINE }

/**
 * Turns stylus [MotionEvent]s into ink. Drawing goes through [InProgressStrokesView]
 * (front-buffered, motion-predicted, every historical sample) for minimal latency; the
 * same full-rate samples are collected here for the committed stroke and for the
 * lasso / straight-line hold gestures.
 */
internal class StylusInkController(
    private val callbacks: () -> StylusCallbacks,
    private val brush: () -> Brush,
) {
    var view: InProgressStrokesView? = null
        set(value) { field = value; predictor = value?.let { MotionEventPredictor.newInstance(it) } }
    private var predictor: MotionEventPredictor? = null

    private enum class Mode { IDLE, INK, ERASE, STRAIGHT, IGNORE }
    private var mode = Mode.IDLE
    private var pointerId = -1
    private var inkId: InProgressStrokeId? = null
    private val points = ArrayList<Offset>(512)
    private val times = ArrayList<Float>(512)
    private var downTime = 0L

    // Hold detection
    private val recentSpeeds = ArrayDeque<Float>()
    private var holdKind: HoldKind? = null
    private var holdStart = 0L
    private var straightStart = Offset.Zero

    /** Returns true if the event stream belongs to the stylus (and is consumed here). */
    fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> return onDown(ev)
            MotionEvent.ACTION_MOVE -> onMove(ev)
            MotionEvent.ACTION_UP -> onUp(ev)
            MotionEvent.ACTION_CANCEL -> cancel(ev)
        }
        return mode != Mode.IDLE || ev.actionMasked == MotionEvent.ACTION_UP
    }

    private fun onDown(ev: MotionEvent): Boolean {
        val tool = ev.getToolType(0)
        if (tool != MotionEvent.TOOL_TYPE_STYLUS && tool != MotionEvent.TOOL_TYPE_ERASER) return false
        pointerId = ev.getPointerId(0)
        points.clear(); times.clear(); recentSpeeds.clear()
        downTime = ev.eventTime
        holdKind = null
        val erase = tool == MotionEvent.TOOL_TYPE_ERASER ||
            (ev.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY)) != 0
        addSample(ev.getX(0), ev.getY(0), ev.eventTime)
        if (erase) {
            mode = Mode.ERASE
            callbacks().onEraseStart()
            callbacks().onErase(listOf(points.last()))
        } else {
            mode = Mode.INK
            val v = view
            if (v != null) {
                predictor?.record(ev)
                inkId = v.startStroke(ev, pointerId, brush())
            }
        }
        return true
    }

    private fun onMove(ev: MotionEvent) {
        val idx = ev.findPointerIndex(pointerId)
        if (idx < 0) return
        val before = points.size
        for (h in 0 until ev.historySize) addSample(ev.getHistoricalX(idx, h), ev.getHistoricalY(idx, h), ev.getHistoricalEventTime(h))
        addSample(ev.getX(idx), ev.getY(idx), ev.eventTime)
        when (mode) {
            Mode.INK -> {
                val v = view; val id = inkId
                if (v != null && id != null) {
                    predictor?.record(ev)
                    v.addToStroke(ev, pointerId, id, predictor?.predict())
                }
                detectHold(ev.eventTime)
            }
            Mode.STRAIGHT -> callbacks().onStraightLinePreview(straightStart, snapToCardinal(straightStart, points.last()))
            Mode.ERASE -> callbacks().onErase(points.subList((before - 1).coerceAtLeast(0), points.size).toList())
            else -> {}
        }
    }

    private fun onUp(ev: MotionEvent) {
        when (mode) {
            Mode.INK -> {
                val idx = ev.findPointerIndex(pointerId)
                if (idx >= 0) addSample(ev.getX(idx), ev.getY(idx), ev.eventTime)
                inkId?.let { id -> view?.finishStroke(ev, pointerId, id) }
                callbacks().onHoldProgress(null, 0f, Offset.Zero)
                callbacks().onStroke(points.toList(), times.toList())
            }
            Mode.STRAIGHT -> callbacks().onStraightLineFinished(straightStart, snapToCardinal(straightStart, points.last()))
            Mode.ERASE -> callbacks().onEraseEnd()
            else -> {}
        }
        reset()
    }

    private fun cancel(ev: MotionEvent) {
        if (mode == Mode.INK) inkId?.let { view?.cancelStroke(it, ev) }
        if (mode == Mode.ERASE) callbacks().onEraseEnd()
        callbacks().onHoldProgress(null, 0f, Offset.Zero)
        reset()
    }

    private fun reset() {
        mode = Mode.IDLE
        inkId = null
        holdKind = null
    }

    private fun addSample(x: Float, y: Float, t: Long) {
        val p = Offset(x, y)
        if (points.isNotEmpty()) {
            val last = points.last()
            val dt = (t - downTime - times.last()).coerceAtLeast(1f)
            recentSpeeds.addLast(hypot(p.x - last.x, p.y - last.y) / dt)
            if (recentSpeeds.size > 12) recentSpeeds.removeFirst()
            if (p == last) return
        }
        points.add(p)
        times.add((t - downTime).toFloat())
    }

    /** Pen held nearly still: a closed loop becomes a lasso, a straight stroke a ruler line. */
    private fun detectHold(now: Long) {
        val slow = recentSpeeds.isNotEmpty() && recentSpeeds.average() < HOLD_SPEED_PX_PER_MS
        val kind = when {
            !slow -> null
            isApproxClosed(points) -> HoldKind.LASSO
            isApproxStraightLine(points) -> HoldKind.STRAIGHT_LINE
            else -> null
        }
        if (kind != holdKind) { holdKind = kind; holdStart = now }
        val cb = callbacks()
        if (kind == null) { cb.onHoldProgress(null, 0f, Offset.Zero); return }
        val needed = if (kind == HoldKind.LASSO) LASSO_HOLD_MS else STRAIGHT_HOLD_MS
        val progress = ((now - holdStart).toFloat() / needed).coerceIn(0f, 1f)
        cb.onHoldProgress(kind, progress, points.last())
        if (progress < 1f) return
        inkId?.let { view?.cancelStroke(it) }
        inkId = null
        cb.onHoldProgress(null, 0f, Offset.Zero)
        when (kind) {
            HoldKind.LASSO -> { mode = Mode.IGNORE; cb.onLasso(points.toList()) }
            HoldKind.STRAIGHT_LINE -> {
                mode = Mode.STRAIGHT
                straightStart = points.first()
                cb.onStraightLinePreview(straightStart, snapToCardinal(straightStart, points.last()))
            }
        }
    }

    companion object {
        private const val HOLD_SPEED_PX_PER_MS = 0.5f
        private const val LASSO_HOLD_MS = 600L
        private const val STRAIGHT_HOLD_MS = 700L
    }
}

/** Creates the constant-width pen brush for the current colour and on-screen width. */
internal fun penBrush(color: StrokeColor, widthPx: Float): Brush =
    Brush.createWithColorIntArgb(StockBrushes.marker(), color.composeColor.toArgb(), widthPx.coerceAtLeast(0.5f), 0.1f)

/** Hosts the low-latency [InProgressStrokesView] for [controller]. */
@Composable
internal fun InProgressInkHost(controller: StylusInkController, modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            InProgressStrokesView(ctx).also { v ->
                v.addFinishedStrokesListener(object : InProgressStrokesFinishedListener {
                    override fun onStrokesFinished(strokes: Map<InProgressStrokeId, InkLibStroke>) {
                        // The committed copy is already drawn by the Compose ink layer.
                        v.removeFinishedStrokes(strokes.keys)
                    }
                })
                controller.view = v
            }
        },
    )
    DisposableEffect(controller) { onDispose { controller.view = null } }
}

/**
 * Draws committed strokes. Paths are built once per stroke and reused across frames, so
 * redraw cost doesn't grow with point count.
 */
@Composable
internal fun CommittedInkCanvas(
    strokes: List<InkStroke>,
    page: PdfPage,
    selectedIds: Set<Int>,
    selectionOffsetPx: Offset,
    draft: StraightLineDraft?,
    modifier: Modifier = Modifier,
) {
    val cache = remember { HashMap<Int, CachedPath>() }
    Canvas(modifier) {
        if (size.width <= 0f) return@Canvas
        val pxPerPt = size.width / page.nativeWidth
        val live = HashSet<Int>(strokes.size)
        for (stroke in strokes) {
            live.add(stroke.id)
            val w = stroke.thickness.widthPt * pxPerPt
            val color = stroke.color.composeColor
            val style = Stroke(width = w, cap = StrokeCap.Round, join = StrokeJoin.Round)
            if (draft != null && stroke.id == draft.strokeId) {
                drawLine(color, draft.startPx, draft.endPx, strokeWidth = w, cap = StrokeCap.Round)
                continue
            }
            val cached = cache[stroke.id]
            val path = if (cached != null && cached.points === stroke.points && cached.width == size.width) cached.path
                else strokePath(stroke.points, size.width, size.height).also {
                    cache[stroke.id] = CachedPath(stroke.points, size.width, it)
                }
            val offset = if (stroke.id in selectedIds) selectionOffsetPx else Offset.Zero
            translate(offset.x, offset.y) {
                if (stroke.points.size == 1 || stroke.points.first() == stroke.points.last() && stroke.points.size <= 2) {
                    drawCircle(color, w / 2f, Offset(stroke.points[0].x * size.width, stroke.points[0].y * size.height))
                } else {
                    drawPath(path, color, style = style)
                }
            }
        }
        if (cache.size > live.size) cache.keys.retainAll(live)
    }
}

internal class CachedPath(val points: List<Offset>, val width: Float, val path: Path)

private fun strokePath(pts: List<Offset>, w: Float, h: Float): Path =
    catmullRomPath(pts.map { Offset(it.x * w, it.y * h) })

/** Small ring at the pen tip that fills up while the pen is held for lasso / straight line. */
@Composable
internal fun HoldProgressIndicator(kind: HoldKind?, progress: Float, at: Offset, modifier: Modifier = Modifier) {
    if (kind == null || progress <= 0f) return
    Canvas(modifier) {
        val r = 14f * density
        val color = if (kind == HoldKind.LASSO) Color(0xFF00BCD4) else Color(0xFFFF9800)
        drawCircle(color.copy(alpha = 0.25f), r, at, style = Stroke(3f))
        drawArc(color, -90f, 360f * progress, false,
            topLeft = Offset(at.x - r, at.y - r), size = androidx.compose.ui.geometry.Size(r * 2, r * 2),
            style = Stroke(4f, cap = StrokeCap.Round))
    }
}

/** Converts page pixels to normalized page coordinates. */
internal fun List<Offset>.toNorm(size: IntSize) = map { Offset(it.x / size.width, it.y / size.height) }
internal fun Offset.toNorm(size: IntSize) = Offset(x / size.width, y / size.height)

/** Ink strokes at least [fraction] inside the lasso polygon (page pixels). */
internal fun strokesInLasso(strokes: List<InkStroke>, lassoPx: List<Offset>, pageSize: IntSize, fraction: Float = 0.8f) =
    strokes.filter { fractionInsidePolygon(it, lassoPx, pageSize) >= fraction }
