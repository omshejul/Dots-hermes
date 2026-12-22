package app.dotshermes.device

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SecretInputTest {
    @get:Rule val rule = createComposeRule()
    private val marker = "another-fictional-value"
    private val name = "ACME_API_KEY"
    private val calls = mutableListOf<String>()
    private var closed: Boolean? = null

    private fun show(fromChat: Boolean = true, saved: Boolean = false, usable: Boolean = true) {
        val prompt = if (fromChat) SecretPrompt("test", "e".repeat(32), name, { true }) {} else null
        rule.setContent {
            DotsTheme(DotPalettes.Sky) {
                SecretsDialog(prompt, { closed = it }) { action, item, value ->
                    calls.add(action)
                    if (action in setOf("save", "once")) assertEquals(marker, value) else assertTrue(value.isEmpty())
                    if (action != "list") assertEquals(name, item.name)
                    when (action) {
                        "list" -> JSONObject().put("status", "listed").put("names", JSONArray().put(name))
                        "inspect" -> JSONObject().put("status", "ready")
                            .put("version", if (saved) "version" else "")
                            .put("target", if (usable) "task" else "")
                            .put("purpose", if (usable) "Check access" else "")
                        "delete" -> JSONObject().put("status", "deleted")
                        "save" -> JSONObject().put("status", if (saved) "replaced" else "saved")
                        else -> JSONObject().put("status", "verified")
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()

    @Test fun useOnceNeverSavesOrShowsPlaintext() {
        show()
        rule.onNodeWithText("Save securely").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Secret value").performScrollTo().performTextInput(marker)
        rule.onNodeWithText(marker).assertDoesNotExist()
        click("Use once without saving")
        rule.onNodeWithText("Access verified.", substring = true).assertExists()
        assertEquals(listOf("inspect", "once"), calls)
        rule.onNodeWithContentDescription("Secret value").assertDoesNotExist()
    }

    @Test fun saveOnlyHasNoRunControlAndDoesNotTest() {
        show(usable = false)
        rule.onNodeWithText("Storage only.", substring = true).assertExists()
        rule.onNodeWithText("Use once without saving").assertDoesNotExist()
        rule.onNodeWithContentDescription("Secret value").performScrollTo().performTextInput(marker)
        rule.onNodeWithText("Save securely").performClick()
        rule.onNodeWithText("Saved securely. Nothing was run.").assertExists()
        assertEquals(listOf("inspect", "save"), calls)
    }

    @Test fun customNameIsPublicAndSeparateFromInput() {
        show(fromChat = false)
        rule.onNodeWithText("Add secret").performClick()
        rule.onNodeWithContentDescription("Name only").performScrollTo().performTextInput("acme_api_key")
        rule.onNodeWithText("Next").performClick()
        rule.onNodeWithContentDescription("Secret value").performScrollTo().performTextInput(marker)
        rule.onNodeWithText("Save securely").performClick()
        rule.onNodeWithText("Saved securely. Nothing was run.").assertExists()
        assertEquals(listOf("list", "inspect", "save"), calls)
    }

    @Test fun settingsRequiresDeleteConfirmation() {
        show(fromChat = false, saved = true)
        click(name)
        click("Delete secret")
        assertEquals(listOf("list", "inspect"), calls)
        rule.onNodeWithText("Delete").performClick()
        rule.onNodeWithText("Deleted from Menaka.").assertExists()
        assertEquals(listOf("list", "inspect", "delete"), calls)
    }

    @Test fun promptCannotDeleteAndCancelNeverSubmits() {
        show(saved = true)
        rule.onNodeWithText("Delete secret").assertDoesNotExist()
        rule.onNodeWithText("Use saved once").assertExists()
        rule.onNodeWithContentDescription("Secret value").performScrollTo().performTextInput(marker)
        rule.onNodeWithText("Use saved once").assertDoesNotExist()
        rule.onNodeWithText("Cancel").performClick()
        assertEquals(true, closed)
        assertEquals(listOf("inspect"), calls)
    }

    @Test fun nameScopeAndReceiptBoundToSingleSubmission() {
        for (invalid in listOf("PATH", "BASH_ENV", "MY_KEY=leak", "foo_TOKEN", "GITHUB_TOKEN\n", "A".repeat(48)+"_PASSWORD")) {
            assertFalse(secretName.matches(invalid))
        }
        val info = SecretInfo(name)
        assertNull(secretPayload("save", info, "", "a\nb"))
        assertNull(secretPayload("save", info, "", "a".repeat(4097)))
        assertNull(secretPayload("once", info, "", marker))
        assertNull(secretPayload("inspect", info, "", marker))
        assertNull(secretPayload("delete", info.copy(version = "present"), "f".repeat(32), ""))
        val raw = requireNotNull(secretPayload("save", info, "", marker))
        val key = "d".repeat(64)
        val answer = JSONObject().put("status", "saved").toString()
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(key.toByteArray(), "HmacSHA256"))
        val proof = mac.doFinal("vault-reply:$raw\n$answer".toByteArray()).joinToString("") { "%02x".format(it) }
        val reply = JSONObject().put("answer", answer).put("proof", proof)
        assertEquals("saved", PhoneSend.secretReceipt(key, raw, reply)?.getString("status"))
        assertNull(PhoneSend.verifiedAnswer(key, raw, reply))
        val retry = requireNotNull(secretPayload("save", info, "", marker))
        assertNull(PhoneSend.secretReceipt(key, retry, reply))
        assertNull(PhoneSend.secretReceipt(key, raw, reply.put("answer", "modified")))
    }
}
