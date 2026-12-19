package app.dotshermes.ui.chat

import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class PreviewTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun previewIsBounded() {
        val file = folder.newFile("large.txt")
        file.writeText("x".repeat(300000))
        val result = readDocument(file,"txt")
        assertTrue(result.length < 100100)
        assertTrue(result.endsWith("Preview truncated"))
    }

    @Test fun rejectBinaryText() {
        val file = folder.newFile("binary")
        file.writeBytes(byteArrayOf(0,1,4))
        assertTrue(runCatching { readDocument(file,"bin") }.isFailure)
    }

    @Test fun officePreviewDoesNotExtractFiles() {
        val file = folder.newFile("sample.docx")
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry("word/document.xml"))
            it.write("<w:p><w:t>Agenda</w:t></w:p>".toByteArray())
            it.closeEntry()
            it.putNextEntry(ZipEntry("../unwanted.txt"))
            it.write("secret".toByteArray())
            it.closeEntry()
        }
        assertEquals("Agenda", readDocument(file,"docx"))
        assertTrue(readDocument(file,"zip").contains("word/document.xml"))
        assertEquals(1, folder.root.listFiles()?.size)
    }
}
