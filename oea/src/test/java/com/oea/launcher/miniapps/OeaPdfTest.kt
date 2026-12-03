package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OEA's PDF reader, pinned against documents built for the cases that break naive
 * parsers.
 *
 * These are built in the test rather than checked in as binary fixtures, so the
 * file states exactly what it is testing. A checked-in PDF would make it
 * possible to change the fixture without anyone seeing which behaviour moved.
 */
class OeaPdfTest {

    /** A one-page PDF whose content stream is [content], Flate-compressed. */
    private fun pdfWith(content: ByteArray, pages: Int = 1): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write("%PDF-1.4\n".toByteArray())
        out.write("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n".toByteArray())
        val kids = (0 until pages).joinToString(" ") { "${3 + it * 2} 0 R" }
        out.write("2 0 obj\n<< /Type /Pages /Kids [$kids] /Count $pages >>\nendobj\n".toByteArray())
        repeat(pages) { index ->
            val pageNumber = 3 + index * 2
            val contentNumber = pageNumber + 1
            out.write(
                ("$pageNumber 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] " +
                    "/Contents $contentNumber 0 R >>\nendobj\n").toByteArray()
            )
            val compressed = deflate(content)
            out.write("$contentNumber 0 obj\n<< /Length ${compressed.size} /Filter /FlateDecode >>\nstream\n".toByteArray())
            out.write(compressed)
            out.write("\nendstream\nendobj\n".toByteArray())
        }
        // No trailer: the reader finds objects by scanning, which is what lets it
        // open a damaged file whose xref is unusable.
        return out.toByteArray()
    }

    private fun deflate(bytes: ByteArray): ByteArray {
        val deflater = java.util.zip.Deflater()
        deflater.setInput(bytes)
        deflater.finish()
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (!deflater.finished()) {
            val n = deflater.deflate(buffer)
            out.write(buffer, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    @Test
    fun readsTheTextOfAPage() {
        val document = OeaPdf.readBytes(pdfWith("BT /F1 12 Tf 72 700 Td (Hello from OEA) Tj ET".toByteArray()))
        assertNull(document.error)
        assertEquals(1, document.pageCount)
        assertEquals("Hello from OEA", document.pages[0].text)
    }

    @Test
    fun pagesKeepTheirOrder() {
        val document = OeaPdf.readBytes(pdfWith("BT (first) Tj ET".toByteArray(), pages = 2))
        assertEquals(2, document.pageCount)
        assertEquals(listOf(1, 2), document.pages.map { it.number })
        assertTrue(document.pages[0].text.contains("first"))
    }

    @Test
    fun aMoveOfTheTextPositionIsALineBreak() {
        // Without honouring Td, every paragraph runs into one line. This is the
        // difference between a readable page and a wall of words.
        val document = OeaPdf.readBytes(
            pdfWith("BT 72 720 Td (line one) Tj 72 700 Td (line two) Tj ET".toByteArray())
        )
        assertEquals("line one\nline two", document.pages[0].text)
    }

    @Test
    fun aLargeKerningOffsetIsASpaceAndASmallOneIsNot() {
        // Word spacing and letter spacing are the same operator with different
        // numbers. Treating both as spaces breaks up every word; treating neither
        // as a space welds the words together.
        val document = OeaPdf.readBytes(pdfWith("BT [(word)-400(gap)] TJ ET".toByteArray(), pages = 2))
        assertEquals("word gap", document.pages[0].text)
        val tight = OeaPdf.readBytes(pdfWith("BT [(tight)-50(kern)] TJ ET".toByteArray()))
        assertEquals("tightkern", tight.pages[0].text)
    }

    @Test
    fun escapedCharactersSurvive() {
        val document = OeaPdf.readBytes(
            pdfWith("BT (a \\(parenthesised\\) value) Tj ET".toByteArray())
        )
        assertEquals("a (parenthesised) value", document.pages[0].text)
    }

    @Test
    fun thePageBoxIsReported() {
        val document = OeaPdf.readBytes(pdfWith("BT (x) Tj ET".toByteArray()))
        assertEquals(612f, document.pages[0].widthPt, 0.5f)
        assertEquals(792f, document.pages[0].heightPt, 0.5f)
    }

    @Test
    fun somethingThatIsNotAPdfIsRefusedRatherThanGuessed() {
        val document = OeaPdf.readBytes("this is a text file, not a pdf".toByteArray())
        assertNull(document.pages.firstOrNull())
        assertFalse(document.isPdf)
    }

    @Test
    fun aTruncatedPdfDoesNotThrow() {
        val whole = pdfWith("BT (hello) Tj ET".toByteArray())
        val document = OeaPdf.readBytes(whole.copyOfRange(0, whole.size / 2))
        // Whatever it decides, it must decide rather than crash.
        assertTrue(document.isPdf || document.error != null)
    }

    @Test
    fun aReferenceIsOneValueNotThree() {
        // "2 0 R" is the detail that decides whether any page is found at all. If
        // the lexer reads it as 2, 0, "R" then /Pages resolves to nothing and the
        // document appears to have zero pages.
        val document = OeaPdf.readBytes(pdfWith("BT (ref test) Tj ET".toByteArray()))
        assertEquals(1, document.pageCount)
        assertEquals("ref test", document.pages[0].text)
    }
}
