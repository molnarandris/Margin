package io.github.molnarandris.margin.ui.pdfviewer

import android.content.ContentResolver
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Guards the [PdfRenderer], which reads the same file the document session writes.
 * Rendering holds the lock briefly; writing closes the renderer, writes, and reopens it.
 */
class PdfFileAccessCoordinator(private val contentResolver: ContentResolver) {

    private val mutex = Mutex()
    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null

    suspend fun open(uri: Uri) = mutex.withLock {
        closeLocked()
        openLocked(uri)
    }

    suspend fun close() = mutex.withLock { closeLocked() }

    /**
     * Closes the renderer, runs [write], and reopens the renderer on [reopenUri] — even if
     * [write] throws, so a failed write never leaves the viewer without a renderer.
     */
    suspend fun <T> withWrite(reopenUri: Uri, write: suspend () -> T): T = mutex.withLock {
        closeLocked()
        try {
            write()
        } finally {
            runCatching { openLocked(reopenUri) }
        }
    }

    /** Runs [block] with the renderer, if one is open. */
    suspend fun withRenderer(block: suspend (PdfRenderer) -> Unit) = mutex.withLock {
        renderer?.let { block(it) }
    }

    private fun openLocked(uri: Uri) {
        val newPfd = contentResolver.openFileDescriptor(uri, "r") ?: return
        pfd = newPfd
        renderer = PdfRenderer(newPfd)
    }

    private fun closeLocked() {
        renderer?.close()
        pfd?.close()
        renderer = null
        pfd = null
    }
}
