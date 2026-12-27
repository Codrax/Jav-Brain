package jav.brain

/** A PDF's text (PdfText on the JVM / Android), null if it isn't one or has none. */
internal expect fun pdfText(bytes: ByteArray): String?

/** A file from the web (picture.look on a link), up to 20 MB. */
internal expect suspend fun fetchBytes(url: String): ByteArray
