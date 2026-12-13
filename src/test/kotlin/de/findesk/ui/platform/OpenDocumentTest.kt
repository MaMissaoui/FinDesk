package de.findesk.ui.platform

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** "Open" hands a file to the OS, so only document types FinDesk itself stores are ever opened. */
class OpenDocumentTest {
    @TempDir
    lateinit var tmp: File

    @Test
    fun `only files with a document extension are openable`() {
        File(tmp, "x.pdf").apply { writeText("pdf") }
        File(tmp, "y.PNG").apply { writeText("png") }

        assertTrue(isOpenableDocument(File(tmp, "x.pdf")))
        assertTrue(isOpenableDocument(File(tmp, "y.PNG")), "the extension check is case-insensitive")
    }

    @Test
    fun `executables, unknown extensions, directories and missing files are rejected`() {
        File(tmp, "x.exe").apply { writeText("exe") }
        File(tmp, "x.pdf.exe").apply { writeText("exe") }
        File(tmp, "x.command").apply { writeText("script") }
        File(tmp, "x").apply { writeText("no extension") }
        File(tmp, "dir.pdf").mkdirs()

        assertFalse(isOpenableDocument(File(tmp, "x.exe")))
        assertFalse(isOpenableDocument(File(tmp, "x.pdf.exe")), "the last extension decides")
        assertFalse(isOpenableDocument(File(tmp, "x.command")))
        assertFalse(isOpenableDocument(File(tmp, "x")))
        assertFalse(isOpenableDocument(File(tmp, "dir.pdf")), "a directory named like a document is not a file")
        assertFalse(isOpenableDocument(File(tmp, "missing.pdf")))
    }
}
