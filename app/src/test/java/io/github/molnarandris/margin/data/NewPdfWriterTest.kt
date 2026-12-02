package io.github.molnarandris.margin.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

// The PDF itself isn't tested here: PDFBox's standard fonts load from Android assets.
class NewPdfWriterTest {
    @Test
    fun fileNameHasDateAndTimeWithoutColons() {
        assertEquals("2026-12-02 14-35.pdf", NewPdfWriter.suggestedFileName(LocalDateTime.of(2026, 12, 2, 14, 35)))
    }
}
