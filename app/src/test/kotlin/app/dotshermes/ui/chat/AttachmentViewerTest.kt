package app.dotshermes.ui.chat

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.AppContainer
import app.dotshermes.R
import app.dotshermes.data.model.MessageContent
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.theme.DotsTheme
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h780dp-mdpi")
class AttachmentViewerTest {
    @get:Rule val ui = createComposeRule()
    @get:Rule val folder = TemporaryFolder()

    @Before fun setup() {
        AppContainer.init(RuntimeEnvironment.getApplication())
    }

    private fun waitFor(text: String) {
        ui.waitUntil(5000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun usesT3NamesAndCompoundExtensionsAndFallsBackForPhoneFiles() {
        assertEquals(R.drawable.pierre_markdown, t3FileIcon("topics/plans/SHOW.MD"))
        assertEquals(R.drawable.pierre_agents, t3FileIcon("AGENTS.md"))
        assertEquals(R.drawable.pierre_typescript_test, t3FileIcon("card.test.tsx:25:2"))
        assertEquals(R.drawable.pierre_table, t3FileIcon("sales.tsv"))
        assertEquals(R.drawable.pierre_typescript, t3FileIcon("tsconfig.build.json"))
        assertEquals(R.drawable.pierre_npm, t3FileIcon("package.json"))
        assertEquals(R.drawable.pierre_zip, t3FileIcon("assets.ZIP"))
        assertEquals(R.drawable.pierre_video, t3FileIcon("show.MOV"))
        assertEquals(null, t3FileIcon("unknown"))
        assertEquals("audio", attachmentFormat("clip", "audio/ogg"))
        assertEquals("md", attachmentFormat("schedule", "text/markdown; charset=utf-8"))
        assertEquals("pdf", attachmentFormat("proposal.PDF", "application/octet-stream"))
        assertEquals("xlsx", attachmentFormat("Expenses", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun archiveShowsDifferentIconsAndCanOpenAMarkdownEntry() {
        val file = folder.newFile("Exhibition.zip")
        ZipOutputStream(file.outputStream()).use { out ->
            for (path in listOf("Photos/cover.jpg", "Brief.md", "Budget.xlsx", "Checklist.csv", "Details.docx",
                "Floor plan.pdf", "Interview.m4a", "Invitation.png", "Layout.json", "Slides.pptx", "Walkthrough.mp4")) {
                out.putNextEntry(ZipEntry(path))
                if (path == "Brief.md") out.write("# Exhibition".toByteArray())
                out.closeEntry()
            }
        }
        ui.setContent {
            DotsTheme(DotAppearance().palette, dark = false) {
                AttachmentViewer(file, file.name, "application/zip", external = {}, close = {})
            }
        }
        waitFor("Brief.md")
        ui.onNodeWithText("Photos").assertIsDisplayed()
        System.getenv("MENAKA_MEMORY_RENDER_DIR")?.takeIf { it.isNotBlank() }?.let { directory ->
            val image = ui.runOnIdle {
                val view = ShadowDialog.getLatestDialog().window!!.decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            }
            File(directory).apply { mkdirs() }.resolve("archive.png").outputStream().use {
                image.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        ui.onNodeWithText("Brief.md").performClick()
        waitFor("Exhibition")
        ui.onNodeWithText("Source").performClick()
        ui.onNodeWithText("# Exhibition").assertIsDisplayed()
    }

    @Test fun browseZipAndReturnOneLevelAtATime() {
        val file = folder.newFile("archive.zip")
        ZipOutputStream(file.outputStream()).use { output ->
            output.putNextEntry(ZipEntry("trip/agenda.txt"))
            output.write("Meet at the park".toByteArray())
            output.closeEntry()
        }
        ui.setContent {
            DotsTheme(DotAppearance().palette, dark = true) {
                AttachmentViewer(file, "Archive", "application/zip",
                    external = { error("Opened another app") }, close = {})
            }
        }
        waitFor("trip")
        ui.onNodeWithText("trip").performClick()
        waitFor("agenda.txt")
        ui.onNodeWithText("agenda.txt").performClick()
        waitFor("Meet at the park")
        ui.onNodeWithText("Open archive with").assertIsDisplayed()
        ui.onNodeWithContentDescription("Up one level").performClick()
        waitFor("agenda.txt")
        ui.onNodeWithText("Meet at the park").assertDoesNotExist()
        ui.onNodeWithContentDescription("Up one level").performClick()
        waitFor("trip")
        ui.onNodeWithText("Open with").assertIsDisplayed()
    }

    @Test fun sentAndReceivedFilesOpenInChatAndFailedLoadCanRetry() {
        val sent = folder.newFile("sent").apply { writeText("My notes") }
        val received = folder.newFile("received").apply { writeText("Her notes") }
        var attempts = 0
        val controls = AttachmentControls(load = {
            if (it == "sent") sent else {
                if (attempts++ == 0) throw IOException()
                received
            }
        }, open = { _, _ -> error("Unexpected external open") })
        ui.setContent {
            DotsTheme(DotAppearance().palette) {
                Column {
                    FileBubble("sent", MessageContent.File("mine.txt", "text/plain", sent.length()), true, controls)
                    FileBubble("received", MessageContent.File("hers.txt", "text/plain", received.length()), false, controls)
                }
            }
        }
        ui.onNodeWithText("mine.txt").performClick()
        waitFor("My notes")
        ui.onNodeWithText("Close").performClick()
        ui.onNodeWithText("hers.txt").performClick()
        ui.waitForIdle()
        ui.onNodeWithText("hers.txt").performClick()
        waitFor("Her notes")
        assertEquals(2, attempts)
    }

    @Test fun binaryOffersAnExplicitFallbackWithoutOpeningAnApp() {
        val file = folder.newFile("sample.bin").apply { writeBytes(byteArrayOf(0, 1)) }
        var external = 0
        ui.setContent {
            DotsTheme(DotAppearance().palette) {
                AttachmentViewer(file, file.name, "application/octet-stream",
                    external = { external++ }, close = {})
            }
        }
        waitFor("Preview unavailable")
        assertEquals(0, external)
        ui.onNodeWithText("Open with").performClick()
        assertEquals(1, external)
    }
}
