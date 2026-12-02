package io.github.molnarandris.margin.ui.pdfviewer

/**
 * Undo entries store before/after snapshots of one page's annotations of one kind.
 * Undo and redo just put the other snapshot back, which is simple and can't drift.
 * Page-structure changes (insert/delete page) clear the stacks, since they shift indices.
 */
sealed class UndoableAction {
    data class InkChanged(val pageIndex: Int, val before: List<InkStroke>, val after: List<InkStroke>) : UndoableAction()
    data class HighlightsChanged(val pageIndex: Int, val before: List<PdfHighlight>, val after: List<PdfHighlight>) : UndoableAction()
    data class ImagesChanged(val pageIndex: Int, val before: List<PdfImageAnnotation>, val after: List<PdfImageAnnotation>) : UndoableAction()
    data class PageJumped(val fromPage: Int, val toPage: Int) : UndoableAction()
    data class MetadataChanged(val before: DocumentMeta, val after: DocumentMeta) : UndoableAction()
    data class OutlineChanged(val before: List<OutlineItem>, val after: List<OutlineItem>) : UndoableAction()
}
