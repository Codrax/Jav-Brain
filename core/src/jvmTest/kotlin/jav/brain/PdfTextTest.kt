package jav.brain

import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Owner: "It should also be able to read PDFs alongside images".
class PdfTextTest {
    private fun flate(s: String): ByteArray {
        val d = Deflater(); d.setInput(s.toByteArray(Charsets.ISO_8859_1)); d.finish()
        val o = ByteArrayOutputStream(); val b = ByteArray(4096)
        while (!d.finished()) o.write(b, 0, d.deflate(b)); return o.toByteArray()
    }
    private fun pdf(vararg objs: Pair<String, ByteArray?>): ByteArray {
        val o = ByteArrayOutputStream(); o.write("%PDF-1.7\n".toByteArray())
        objs.forEachIndexed { i, (dict, stream) ->
            o.write("${i + 1} 0 obj\n$dict".toByteArray(Charsets.ISO_8859_1))
            if (stream != null) { o.write("\nstream\n".toByteArray()); o.write(stream); o.write("\nendstream".toByteArray()) }
            o.write("\nendobj\n".toByteArray())
        }
        o.write("trailer << /Root 1 0 R >>\n%%EOF".toByteArray()); return o.toByteArray()
    }

    @Test fun plainAndCompressedWithUnicode() {
        val page1 = "BT /F1 12 Tf 72 700 Td (Invoice No. 42) Tj 0 -14 Td [(Total: ) -300 (120 EUR)] TJ ET"
        // Two-byte codes through a ToUnicode map: 0001 = "Ș", 0002..0004 = "a", "l", "t".
        val page2 = "BT /F2 11 Tf 72 700 Td <0001000200030004> Tj ET"
        val cmap = "/CIDInit /ProcSet findresource begin begincmap 1 begincodespacerange <0000> <FFFF> endcodespacerange " +
            "1 beginbfchar <0001> <0218> endbfchar 1 beginbfrange <0002> <0004> [<0061> <006C> <0074>] endbfrange endcmap"
        val doc = pdf(
            "<< /Type /Catalog /Pages 2 0 R >>" to null,
            "<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>" to null,
            "<< /Type /Page /Parent 2 0 R /Resources << /Font << /F1 5 0 R >> >> /Contents 7 0 R >>" to null,
            "<< /Type /Page /Parent 2 0 R /Resources << /Font << /F2 6 0 R >> >> /Contents 8 0 R >>" to null,
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>" to null,
            "<< /Type /Font /Subtype /Type0 /ToUnicode 9 0 R >>" to null,
            "<< /Length ${page1.length} >>" to page1.toByteArray(),
            flate(page2).let { "<< /Length ${it.size} /Filter /FlateDecode >>" to it },
            flate(cmap).let { "<< /Length ${it.size} /Filter /FlateDecode >>" to it },
        )
        val t = PdfText.text(doc)!!
        assertTrue("Invoice No. 42" in t && "Total: 120 EUR" in t, t)
        assertTrue("Șalt" in t, t)
        assertTrue(t.indexOf("Invoice") < t.indexOf("Șalt"), "page order")
        assertNull(PdfText.text("not a pdf".toByteArray()))
        assertEquals(null, pdfText(ByteArray(3)))
    }
}
