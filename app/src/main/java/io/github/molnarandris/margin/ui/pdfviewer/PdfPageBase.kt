package io.github.molnarandris.margin.ui.pdfviewer

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * A page: its rendered bitmap plus [content] on top.
 *
 * The bitmap comes from [cache] at about screen width. When the page is shown larger than
 * that (zoomed in), a sharp tile of just the visible part is rendered once panning settles.
 */
@Composable
fun PdfPageBase(
    page: PdfPage,
    pageIndex: Int,
    cache: PageBitmapCache,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val generation by cache.generation.collectAsState()
    val density = LocalDensity.current
    val screenWidthPx = with(density) { LocalConfiguration.current.screenWidthDp.dp.roundToPx() }
    var pageSize by remember { mutableStateOf(IntSize.Zero) }
    var visible by remember { mutableStateOf<Rect?>(null) }
    var base by remember(pageIndex) { mutableStateOf<Bitmap?>(cache.peekBase(pageIndex)) }
    var tile by remember(pageIndex) { mutableStateOf<Pair<RectF, Bitmap>?>(null) }

    LaunchedEffect(pageIndex, pageSize.width, generation) {
        if (pageSize.width == 0) return@LaunchedEffect
        cache.base(pageIndex, minOf(pageSize.width, screenWidthPx))?.let { base = it }
    }

    LaunchedEffect(pageIndex, visible, pageSize, generation) {
        val v = visible
        val b = base
        val w = pageSize.width.toFloat(); val h = pageSize.height.toFloat()
        if (v == null || w == 0f || b == null || w <= b.width * 1.15f) { tile = null; return@LaunchedEffect }
        delay(150)  // wait for panning/zooming to settle
        val norm = RectF(v.left / w, v.top / h, v.right / w, v.bottom / h)
        cache.region(pageIndex, norm, v.width.roundToInt(), v.height.roundToInt())?.let { tile = norm to it }
    }

    Box(modifier = modifier
        .onGloballyPositioned { c ->
            pageSize = c.size
            val origin = c.positionInWindow()
            val vis = c.boundsInWindow().translate(-origin)
            visible = if (vis.width > 0f && vis.height > 0f) vis else null
        }
    ) {
        Canvas(Modifier.matchParentSize()) {
            drawRect(Color.White)
            base?.let {
                drawImage(it.asImageBitmap(), dstSize = IntSize(size.width.toInt(), size.height.toInt()),
                    filterQuality = FilterQuality.Medium)
            }
            tile?.let { (r, bmp) ->
                drawImage(bmp.asImageBitmap(),
                    dstOffset = IntOffset((r.left * size.width).roundToInt(), (r.top * size.height).roundToInt()),
                    dstSize = IntSize((r.width() * size.width).roundToInt(), (r.height() * size.height).roundToInt()))
            }
            if (page.isNotePage) {
                // 6 mm grid; PDF is 72 pts/inch → 1 mm = 72/25.4 pts
                val step = 6f * 72f / 25.4f * size.width / page.nativeWidth
                val lineColor = Color(0x2200A8FF)
                val stroke = 1.dp.toPx()
                var x = (size.width % step) / 2f
                while (x < size.width) { drawLine(lineColor, Offset(x, 0f), Offset(x, size.height), stroke); x += step }
                var y = (size.height % step) / 2f
                while (y < size.height) { drawLine(lineColor, Offset(0f, y), Offset(size.width, y), stroke); y += step }
            }
        }
        content()
    }
}
