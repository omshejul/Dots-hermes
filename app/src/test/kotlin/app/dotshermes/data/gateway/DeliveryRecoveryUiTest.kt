package app.dotshermes.data.gateway

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.AppContainer
import app.dotshermes.data.model.*
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.chat.*
import app.dotshermes.ui.theme.DotsTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h650dp-mdpi")
class DeliveryRecoveryUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun recoveryIsVisibleOnOlderFailedBubbleAndDoesNotOfferMissingFileRetry() {
        AppContainer.init(RuntimeEnvironment.getApplication())
        var failure by mutableStateOf(SendFailure.Rejected)
        rule.setContent {
            val now = Instant.ofEpochMilli(5000)
            val file = MessageContent.File("brief.txt", "text/plain", 500, caption = "Please review this")
            val failed = ChatMessage("failed", Sender.User, file, now, Delivery.Failed, failure = failure)
            val sent = ChatMessage("sent", Sender.User, MessageContent.Text("Next"), now, Delivery.Sent)
            val rows = buildChatRows(listOf(failed, sent), AgentActivity.Idle)
            val scope = rememberCoroutineScope()
            val reveal = remember { TimestampReveal(scope, 60f) }
            DotsTheme(DotAppearance().palette, false) {
                Column {
                    rows.filterIsInstance<ChatRow.Bubble>().forEach { row ->
                        MessageRow(0, row, {}, {}, {}, attachments = AttachmentControls({ null }, { _, _ -> }),
                            onMenu = {}, onReply = {}, timeReveal = reveal,
                            replySource = null, agentName = "Menaka", nav = ChatNavigation(null, MAIN_CHAT),
                            recovery = { DeliveryRecovery(row.message, "main", MAIN_CHAT) })
                    }
                }
            }
        }
        for (text in listOf("Please review this", "This file was rejected.", "Next")) {
            rule.onNodeWithText(text).assertIsDisplayed()
        }
        for (label in listOf("Retry", "Cancel", "Choose file")) {
            rule.onNodeWithText(label).assertIsDisplayed().assertHasClickAction()
        }
        rule.runOnIdle { failure = SendFailure.Unavailable }
        rule.onNodeWithText("Retry").assertDoesNotExist()
        rule.onNodeWithText("Choose file").assertIsDisplayed()
        rule.onNodeWithText("Cancel").assertIsDisplayed()
    }
}
