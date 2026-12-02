package io.github.molnarandris.margin.ui.pdfviewer

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Renders page bitmaps on demand and keeps a bounded number of them.
 *
 * - "base" bitmaps: whole page at roughly screen width; a handful are cached.
 * - thumbnails: small whole-page renders for the page overview.
 * - regions: arbitrary sub-rectangles at arbitrary resolution (zoom detail, excerpts).
 *
 * Bitmaps are keyed by page index, so around a structural change (insert/delete page) the
 * owner calls [block] with the index mapping and [unblock] once the renderer has the new
 * file. While blocked nothing new is rendered, so no stale page can appear at a shifted index.
 */
class PageBitmapCache(private val coordinator: PdfFileAccessCoordinator) {

    private val base = object : LruCache<Int, Bitmap>(BASE_BUDGET_BYTES) {
        override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount
    }
    private val thumbs = object : LruCache<Int, Bitmap>(THUMB_BUDGET_BYTES) {
        override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount
    }

    @Volatile private var blocked = false

    private val _generation = MutableStateFlow(0)
    /** Bumps whenever cached bitmaps become stale; observers should re-request. */
    val generation: StateFlow<Int> = _generation.asStateFlow()

    fun peekBase(index: Int): Bitmap? = base.get(index)

    suspend fun base(index: Int, widthPx: Int): Bitmap? {
        if (blocked || widthPx <= 0) return null
        base.get(index)?.let { if (it.width >= widthPx * 0.9f) return it }
        val bmp = render(index) { page -> wholePage(page, widthPx.coerceAtMost(MAX_BASE_WIDTH)) } ?: return null
        if (!blocked) base.put(index, bmp)
        return bmp
    }

    suspend fun thumbnail(index: Int, widthPx: Int): Bitmap? {
        if (blocked) return null
        thumbs.get(index)?.let { return it }
        val bmp = render(index) { page -> wholePage(page, widthPx) } ?: return null
        if (!blocked) thumbs.put(index, bmp)
        return bmp
    }

    /**
     * Renders [normRect] (0–1 page coordinates) of page [index] into a bitmap of
     * [outW] × [outH] pixels. Not cached.
     */
    suspend fun region(index: Int, normRect: RectF, outW: Int, outH: Int): Bitmap? {
        if (blocked || outW <= 0 || outH <= 0) return null
        return render(index) { page ->
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(android.graphics.Color.WHITE)
            val sx = outW / (normRect.width() * page.width)
            val sy = outH / (normRect.height() * page.height)
            val m = Matrix().apply {
                setScale(sx, sy)
                postTranslate(-normRect.left * page.width * sx, -normRect.top * page.height * sy)
            }
            page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bmp
        }
    }

    /** Drops cached renders of [indices] (e.g. after their annotations were saved). */
    fun invalidate(indices: Collection<Int>) {
        if (indices.isEmpty()) return
        indices.forEach { base.remove(it); thumbs.remove(it) }
        _generation.value++
    }

    /**
     * Stops rendering until [unblock] and moves cached bitmaps to their new page indices
     * ([remap] returns null for removed pages), so pages stay visible across the change.
     */
    fun block(remap: (Int) -> Int?) {
        blocked = true
        fun LruCache<Int, Bitmap>.remapAll() {
            val old = snapshot()
            evictAll()
            old.forEach { (k, v) -> remap(k)?.let { put(it, v) } }
        }
        base.remapAll(); thumbs.remapAll()
        _generation.value++
    }

    fun unblock() {
        blocked = false
        _generation.value++
    }

    private suspend fun render(index: Int, draw: (PdfRenderer.Page) -> Bitmap): Bitmap? =
        withContext(Dispatchers.IO) {
            var out: Bitmap? = null
            coordinator.withRenderer { r ->
                if (index in 0 until r.pageCount) r.openPage(index).use { out = draw(it) }
            }
            out
        }

    private fun wholePage(page: PdfRenderer.Page, widthPx: Int): Bitmap {
        val heightPx = (widthPx.toFloat() * page.height / page.width).toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.WHITE)
        val m = Matrix().apply { setScale(widthPx.toFloat() / page.width, heightPx.toFloat() / page.height) }
        page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return bmp
    }

    companion object {
        private const val BASE_BUDGET_BYTES = 96 * 1024 * 1024
        private const val THUMB_BUDGET_BYTES = 24 * 1024 * 1024
        private const val MAX_BASE_WIDTH = 2600
    }
}

/** Links of every page, read once from the renderer. */
internal suspend fun PdfFileAccessCoordinator.readAllLinks(): List<List<PdfLink>> =
    withContext(Dispatchers.IO) {
        val result = mutableListOf<List<PdfLink>>()
        withRenderer { r ->
            for (i in 0 until r.pageCount) r.openPage(i).use { result.add(it.extractLinks()) }
        }
        result
    }

/** Native page sizes (points) of every page, read from the renderer. */
internal suspend fun PdfFileAccessCoordinator.readPageSizes(): List<Pair<Int, Int>> =
    withContext(Dispatchers.IO) {
        val result = mutableListOf<Pair<Int, Int>>()
        withRenderer { r ->
            for (i in 0 until r.pageCount) r.openPage(i).use { result.add(it.width to it.height) }
        }
        result
    }

internal fun PdfRenderer.Page.extractLinks(): List<PdfLink> = buildList {
    linkContents.forEach { add(PdfLink(it.bounds, LinkTarget.Url(it.uri))) }
    gotoLinks.forEach { dest ->
        add(PdfLink(dest.bounds, LinkTarget.Goto(
            dest.destination.pageNumber, dest.destination.xCoordinate,
            dest.destination.yCoordinate, dest.destination.zoom)))
    }
}
