package app.dotshermes.device

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.app.Application
import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.Settings
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.DotsTheme
import java.io.File
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeviceAccessUiTest {
    @get:Rule val rule = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private val access get() = DeviceAccess(app, "demo")
    private val launches = mutableListOf<String>()
    private var pending = -1
    private var noUsageSettings = false
    private val registry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                     input: I, options: ActivityOptionsCompat?) {
            pending = requestCode
            if (contract is RequestMultiplePermissions) {
                Assert.assertEquals(setOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                    (input as Array<*>).toSet())
                launches += "location"
            } else if (contract is RequestPermission) {
                Assert.assertEquals(Manifest.permission.READ_CALL_LOG, input)
                launches += "calls"
            } else {
                val intent = contract.createIntent(app, input)
                Assert.assertEquals(Settings.ACTION_USAGE_ACCESS_SETTINGS, intent.action)
                launches += intent.dataString ?: "all apps"
                if (noUsageSettings) throw ActivityNotFoundException()
            }
        }
    }

    private fun usage(allowed: Boolean) {
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(), app.packageName, if (allowed) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_IGNORED)
    }

    private fun setup(granted: Boolean = false): StateRestorationTester {
        usage(granted)
        if (granted) shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                DotsTheme(DotPalettes.Sky, dark = true) {
                    var open by remember { mutableStateOf(access.needsSetup()) }
                    if (open) DeviceAccessDialog("demo", setup = true) { open = false }
                }
            }
        }
        return restoration
    }

    @Test fun firstOpenReviewsAllOptionsThenAsksInOrderAndChecksActualAndroidGrants() {
        val restoration = setup()
        rule.onAllNodes(isToggleable() and isOn()).assertCountEquals(6)
        Assert.assertFalse(DeviceAccess.options.any(access::enabled))
        Assert.assertTrue(launches.isEmpty())
        capture("device-setup")
        rule.onNodeWithText("Allow selected").performClick()
        Assert.assertEquals(listOf("location"), launches)
        rule.runOnIdle {
            shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
            registry.dispatchResult(pending, mapOf(Manifest.permission.ACCESS_COARSE_LOCATION to true))
        }
        Assert.assertEquals(listOf("location", "package:" + app.packageName), launches)
        restoration.emulateSavedInstanceStateRestore()
        rule.runOnIdle {
            usage(true)
            registry.dispatchResult(pending, Activity.RESULT_CANCELED, null)
        }
        rule.onNodeWithText("Device access").assertDoesNotExist()
        Assert.assertEquals(listOf("calls"), DeviceAccess.options.filterNot(access::enabled))
        Assert.assertFalse(access.needsSetup())
        Assert.assertEquals(2, launches.size)
    }

    @Test fun keepOffDoesNotRequestAnythingOrPromptAgain() {
        val restoration = setup()
        rule.onNodeWithText("Keep off").performClick()
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("Device access").assertDoesNotExist()
        Assert.assertTrue(launches.isEmpty())
        Assert.assertFalse(DeviceAccess.options.any(access::enabled))
    }

    @Test fun existingAndroidGrantsNeedOnlyConfirmation() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG)
        setup(granted = true)
        rule.onNodeWithText("Allow selected").performClick()
        Assert.assertTrue(launches.isEmpty())
        Assert.assertEquals(listOf("calls"), DeviceAccess.options.filterNot(access::enabled))
    }

    @Test fun callChecksNeedExplicitSelectionAndAndroidGrant() {
        setup(granted = true)
        rule.onNodeWithText("Call checks").performScrollTo().performClick()
        rule.onNodeWithText("Allow selected").performClick()
        Assert.assertEquals(listOf("calls"), launches)
        Assert.assertFalse(access.enabled("calls"))
        rule.runOnIdle {
            shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG)
            registry.dispatchResult(pending, true)
        }
        Assert.assertTrue(access.enabled("calls"))
        Assert.assertFalse(access.needsSetup())
    }

    @Test fun upgradeOffersOnlyCallChecksOnceAndKeepsExistingGrantsOnDenial() {
        access.set("status", true)
        access.set("background", true)
        val restoration = setup()
        rule.onNodeWithText("Phone status").assertDoesNotExist()
        rule.onNodeWithText("even when locked", substring = true).assertExists()
        Assert.assertTrue(launches.isEmpty())
        rule.onNodeWithText("Allow").performClick()
        Assert.assertEquals(listOf("calls"), launches)
        rule.runOnIdle { registry.dispatchResult(pending, false) }
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("Allow call checks?").assertDoesNotExist()
        Assert.assertEquals(setOf("status", "background"), DeviceAccess.options.filter(access::enabled).toSet())
        Assert.assertFalse(access.needsSetup())
    }

    @Test fun callChecksCanBeEnabledInSettingsAfterDecliningSetup() {
        access.finishSetup(emptySet())
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG)
        rule.setContent { DotsTheme(DotPalettes.Sky) { DeviceAccessDialog("demo") {} } }
        rule.onNodeWithText("Call checks").performScrollTo().performClick()
        Assert.assertTrue(access.enabled("calls"))
        Assert.assertFalse(access.enabled("background"))
        rule.onNodeWithText("Call checks").performScrollTo().performClick()
        Assert.assertFalse(access.enabled("calls"))
    }

    @Test fun uncheckedOptionsStayOffAndDoNotRequestPermissions() {
        val restoration = setup()
        for (label in listOf("While using other apps", "App usage", "Current location", "Screenshot requests"))
            rule.onNodeWithText(label).performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("Allow selected").performClick()
        Assert.assertTrue(launches.isEmpty())
        Assert.assertEquals(setOf("status", "places"), DeviceAccess.options.filter(access::enabled).toSet())
    }

    @Test fun permissionDenialsOnlyDisableAffectedOptions() {
        setup()
        rule.onNodeWithText("Allow selected").performClick()
        rule.runOnIdle { registry.dispatchResult(pending, emptyMap<String, Boolean>()) }
        rule.runOnIdle { registry.dispatchResult(pending, Activity.RESULT_OK, null) }
        rule.onNodeWithText("Device access").assertDoesNotExist()
        Assert.assertEquals(setOf("usage", "location", "calls"), DeviceAccess.options.filterNot(access::enabled).toSet())
        Assert.assertFalse(access.needsSetup())
    }

    @Test fun unavailableSettingsFallsBackAndCompletesWithoutUsageOrBackground() {
        noUsageSettings = true
        setup()
        rule.onNodeWithText("Phone status").performScrollTo().performClick()
        rule.onNodeWithText("Current location").performScrollTo().performClick()
        rule.onNodeWithText("Allow selected").performClick()
        rule.onNodeWithText("Device access").assertDoesNotExist()
        Assert.assertEquals(listOf("package:" + app.packageName, "all apps"), launches)
        Assert.assertEquals(setOf("places", "screen"), DeviceAccess.options.filter(access::enabled).toSet())
    }

    @Test fun backgroundRequiresOptInAndAllCanBeRevoked() {
        var open by mutableStateOf(true)
        rule.setContent {
            DotsTheme(DotPalettes.Sky, dark = true) {
                if (open) DeviceAccessDialog("demo") { open = false }
            }
        }
        rule.onNodeWithText("While using other apps").assertDoesNotExist()
        rule.onNodeWithText("Phone status").performClick()
        rule.onNodeWithText("While using other apps").performScrollTo().performClick()
        rule.onNodeWithText("Screenshot requests").performScrollTo().performClick()
        rule.onNodeWithText("Choose what Menaka can request", substring = true).performScrollTo()
        Assert.assertTrue(access.enabled("background"))
        capture("device-access")
        rule.onNodeWithText("Turn all off").performClick()
        rule.onNodeWithText("While using other apps").assertDoesNotExist()
        Assert.assertFalse(access.enabled("screen"))
        Assert.assertFalse(access.enabled("status"))
        rule.onNodeWithText("Done").performClick()
        rule.onNodeWithText("Device access").assertDoesNotExist()
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        val node = rule.onNode(isDialog()).fetchSemanticsNode()
        val root = (node.root as android.view.View).rootView
        val bitmap = rule.runOnIdle {
            Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).also { root.draw(Canvas(it)) }
        }
        File("build/zen-previews").apply { mkdirs() }.resolve("$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun screenshotCannotBeSentWithoutSelectionAndApproval() {
        val request = ScreenRequest("demo")
        rule.setContent { DotsTheme(DotPalettes.Sky) { ScreenshotPrompt(request) } }
        rule.onNodeWithText("Share once").assertDoesNotExist()
        rule.onNodeWithText("Choose image").assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()
        Assert.assertTrue(request.answer.isCompleted)
    }
}
