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
    private fun zip(vararg entries: Pair<String, String>) = folder.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { output ->
            for ((name, text) in entries) {
                output.putNextEntry(ZipEntry(name))
                output.write(text.toByteArray())
                output.closeEntry()
            }
        }
    }

    @Test fun filenameHintsDoNotLoseCsvOrMarkdownWithoutSuffix() {
        assertEquals("Report.csv", documentName("Report", "text/csv; charset=utf-8"))
        assertEquals("Budget.tsv", documentName("Budget", "text/tab-separated-values"))
        assertEquals("Agenda.md", documentName("Agenda", "text/markdown"))
        assertEquals("notes.JSON", documentName("notes.JSON", "application/json"))
        assertEquals("project.zip", documentName("project", "application/zip"))
    }

    @Test fun utf16TextAndCompressedMarkdownAreBounded() {
        val file = folder.newFile()
        file.writeText("नमस्कार", Charsets.UTF_16)
        assertEquals("नमस्कार", readDocument(file, "txt"))
        val large = zip("notes.md" to "A".repeat(2_000_000))
        val text = readArchiveText(large, "notes.md")
        assertTrue(text.endsWith("Preview truncated"))
        assertTrue(text.length < 100100)
    }

    @Test fun zipBrowsesImplicitFoldersAndIgnoresUnsafePathsWithoutExtracting() {
        val file = zip("z.txt" to "read me", "B/x.txt" to "one", "a/sub/note.md" to "two",
            "a/sub/y.txt" to "three", "../bad" to "", "/absolute" to "", "bad\\path" to "",
            "a/../other" to "", "a/\u202Etxt.exe" to "")
        val index = archiveIndex(file)
        assertTrue(index.incomplete)
        assertEquals(listOf("a/", "B/", "z.txt"), index.children(""))
        assertEquals(listOf("a/sub/"), index.children("a/"))
        assertEquals(listOf("a/sub/note.md", "a/sub/y.txt"), index.children("a/sub/"))
        assertEquals("two", readArchiveText(file, "a/sub/note.md"))
        assertEquals(1, folder.root.listFiles()?.size)
    }

    @Test fun decodeOfficeTextWithoutRenderingXmlOrRunningFormulas() {
        val word = zip("word/document.xml" to
            "<w:p><w:r><w:t>A &amp; B</w:t></w:r></w:p><w:p><w:t>Next</w:t></w:p>")
        assertEquals("A & B\nNext", readDocument(word, "docx"))
        val sheet = zip(
            "xl/sharedStrings.xml" to "<sst><si><t>Tea</t></si><si><t>Apples</t></si></sst>",
            "xl/worksheets/sheet2.xml" to "<row><c t='inlineStr'><is><t>Oranges</t></is></c></row>",
            "xl/worksheets/sheet1.xml" to
                "<row><c t='s' r='A1'><v>1</v></c><c r='C1'><f>SECRET()</f><v>12</v></c></row>",
        )
        val text = readDocument(sheet, "xlsx")
        assertTrue(text.contains("A1  Apples") && text.contains("C1  12"))
        assertFalse(text.contains("Tea") || text.contains("SECRET()"))
        assertTrue(text.indexOf("Sheet 1") < text.indexOf("Sheet 2"))
        assertTrue(text.contains("Oranges"))
    }

    @Test fun officeTextUsesNumericSlideOrderAndRejectsExternalDeclarations() {
        val deck = zip(
            "ppt/slides/slide10.xml" to "<a:p>Last</a:p>",
            "ppt/slides/slide2.xml" to "<a:p>First</a:p>",
        )
        val text = readDocument(deck, "pptx")
        assertTrue(text.indexOf("First") < text.indexOf("Last"))
        val invalid = zip("content.xml" to "<!DOCTYPE foo><text:p>bad</text:p>")
        assertTrue(runCatching { readDocument(invalid, "odt") }.isFailure)
    }
}
