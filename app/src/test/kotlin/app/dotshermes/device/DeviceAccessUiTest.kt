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
import app.dotshermes.AppContainer
import app.dotshermes.BuildConfig
import app.dotshermes.data.AgentLink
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
import org.robolectric.shadows.ShadowSettings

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
    @Before fun init() { AppContainer.init(app) }
    @After fun removeOwner() {
        if (AppContainer.agents.store.get("demo") != null) AppContainer.agents.remove("demo")
    }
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
        rule.onAllNodes(isToggleable() and isOn()).assertCountEquals(DeviceAccess.options.size)
        rule.onNodeWithText("Full-screen reminders").assertDoesNotExist()
        rule.onNodeWithText("Routine log").assertDoesNotExist()
        Assert.assertFalse(DeviceAccess.options.any(access::enabled))
        Assert.assertTrue(launches.isEmpty())
        capture("device-setup")
        rule.onNodeWithText("Allow selected").performClick()
        Assert.assertEquals(listOf("location"), launches)
        rule.runOnIdle {
            shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
            registry.dispatchResult(pending, mapOf(Manifest.permission.ACCESS_COARSE_LOCATION to true))
        }
        Assert.assertEquals(listOf("location", "calls"), launches)
        rule.runOnIdle { registry.dispatchResult(pending, false) }
        Assert.assertEquals(listOf("location", "calls", "package:" + app.packageName), launches)
        restoration.emulateSavedInstanceStateRestore()
        rule.runOnIdle {
            usage(true)
            registry.dispatchResult(pending, Activity.RESULT_CANCELED, null)
        }
        rule.onNodeWithText("Device access").assertDoesNotExist()
        Assert.assertEquals(listOf("calls"), DeviceAccess.options.filterNot(access::enabled))
        Assert.assertFalse(access.needsSetup())
        Assert.assertEquals(3, launches.size)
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
        Assert.assertTrue(DeviceAccess.options.all(access::enabled))
    }

    @Test fun callChecksNeedConfirmationAndAndroidGrant() {
        setup(granted = true)
        rule.onNodeWithText("Call checks").performScrollTo().assertIsOn()
        Assert.assertFalse(access.enabled("calls"))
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
        for (label in listOf("While using other apps", "App usage", "Call checks", "Current location", "Screenshot requests"))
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
        rule.runOnIdle { registry.dispatchResult(pending, false) }
        rule.runOnIdle { registry.dispatchResult(pending, Activity.RESULT_OK, null) }
        rule.onNodeWithText("Device access").assertDoesNotExist()
        Assert.assertEquals(setOf("usage", "location", "calls"), DeviceAccess.options.filterNot(access::enabled).toSet())
        Assert.assertFalse(access.needsSetup())
    }

    @Test fun unavailableSettingsFallsBackAndCompletesWithoutUsageOrBackground() {
        noUsageSettings = true
        setup()
        rule.onNodeWithText("Phone status").performScrollTo().performClick()
        rule.onNodeWithText("Call checks").performScrollTo().performClick()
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
        rule.onNodeWithText("Phone status").performScrollTo().performClick()
        rule.onNodeWithText("While using other apps").performScrollTo().performClick()
        rule.onNodeWithText("Screenshot requests").performScrollTo().performClick()
        rule.onNodeWithText("Choose what Menaka can request", substring = true).performScrollTo()
        Assert.assertTrue(access.enabled("background"))
        capture("device-access")
        rule.onNodeWithText("Turn off requests").performClick()
        rule.onNodeWithText("While using other apps").assertDoesNotExist()
        Assert.assertFalse(access.enabled("screen"))
        Assert.assertFalse(access.enabled("status"))
        rule.onNodeWithText("Done").performClick()
        rule.onNodeWithText("Device access").assertDoesNotExist()
    }

    @Test fun permissionRowsOpenAndroidSettingsAndRefreshAfterReturn() {
        ShadowSettings.setCanDrawOverlays(false)
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG, Manifest.permission.CAMERA)
        access.finishSetup(setOf("calls"))
        val restoration = StateRestorationTester(rule)
        restoration.setContent { DotsTheme(DotPalettes.Sky, dark = true) { DeviceAccessDialog("demo") {} } }
        capture("device-permissions")
        rule.onNodeWithText("Routine log").assertDoesNotExist()
        rule.onNodeWithText("Sites can see your IP address", substring = true).assertExists()
        rule.onNode(hasText("Full-screen reminders") and hasText("Show reminders over other apps.")).assertExists()
        rule.onNode(hasText("Send SMS") and hasText("Send texts you approve from this phone.")).assertExists()
        rule.onNode(hasText("Call checks") and hasText("Check if you’ve made a planned call.")).assertExists()
        rule.onNode(hasText("Camera") and hasText("Allowed")).assertExists()
        rule.onNodeWithText("Call checks").assertIsOn()
        rule.onNode(hasText("Full-screen reminders") and hasText("Off")).assertExists()
        for ((title, action) in listOf(
            "Full-screen reminders" to Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            "Exact alarms" to Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            "Full-screen alarms" to Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
            "Microphone" to Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            "Install updates" to Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        )) {
            rule.onNodeWithText(title).performScrollTo().performClick()
            val intent = shadowOf(app).nextStartedActivity
            Assert.assertEquals(action, intent.action)
            Assert.assertEquals("package:" + app.packageName, intent.dataString)
        }
        ShadowSettings.setCanDrawOverlays(true)
        shadowOf(app).denyPermissions(Manifest.permission.READ_CALL_LOG, Manifest.permission.CAMERA)
        restoration.emulateSavedInstanceStateRestore()
        rule.onNode(hasText("Full-screen reminders") and hasText("Allowed")).assertExists()
        rule.onNode(hasText("Camera") and hasText("Off")).assertExists()
        rule.onNode(hasText("Call checks") and hasText("Android permission needed")).assertIsOff()
        Assert.assertTrue(access.enabled("calls"))
    }

    @Test fun ownerCanReviewRoutineSharingAndDeclineDuringSetup() {
        AppContainer.agents.store.upsert(AgentLink("demo", BuildConfig.DEFAULT_GATEWAY_URL, "fixture"))
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG)
        setup(granted = true)
        capture("device-setup-owner")
        rule.onNodeWithText("Only summaries are shared.", substring = true).assertExists()
        rule.onNodeWithText("Routine log").performScrollTo().assertIsOn().performClick()
        rule.onNodeWithText("Only summaries are shared.", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Allow selected").performClick()
        Assert.assertFalse(RoutineLog.enabled(app))
        Assert.assertTrue(DeviceAccess.options.all(access::enabled))
    }

    @Config(qualifiers = "w320dp-h640dp-mdpi")
    @Test fun routineAccessIsReviewedInDeviceAccessOnlyByOwner() {
        AppContainer.agents.store.upsert(AgentLink("demo", BuildConfig.DEFAULT_GATEWAY_URL, "fixture"))
        var setup by mutableStateOf(true)
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG, Manifest.permission.ACCESS_COARSE_LOCATION)
        usage(true)
        rule.setContent {
            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, 1.3f)) {
                DotsTheme(DotPalettes.Sky) {
                    key(setup) { DeviceAccessDialog("demo", setup = setup) { setup = false } }
                }
            }
        }
        Assert.assertFalse(RoutineLog.enabled(app))
        rule.onNodeWithText("Allow selected").performClick()
        capture("device-access-narrow")
        rule.onNode(hasText("Routine log") and hasText("On")).performScrollTo().performClick()
        rule.onNodeWithText("Private routine log").assertIsDisplayed()
        rule.onNodeWithText("Keep a routine log").performScrollTo().assertIsOn()
    }

    @Test fun reviewingNewOptionsDoesNotGrantOrReplaceExistingPermissions() {
        AppContainer.agents.store.upsert(AgentLink("demo", BuildConfig.DEFAULT_GATEWAY_URL, "fixture"))
        access.finishSetup(setOf("status", "background"))
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE, Manifest.permission.ACTIVITY_RECOGNITION)
        rule.setContent { DotsTheme(DotPalettes.Sky) { DeviceAccessDialog("demo", review = true) {} } }
        rule.onNodeWithText("Optional phone access").assertExists()
        rule.onNodeWithText("Phone status").assertDoesNotExist()
        for (label in listOf("Live call status", "Movement", "Sleep estimates", "Notification hints", "Bluetooth connections")) {
            rule.onNodeWithText(label).performScrollTo().assertIsOff()
        }
        rule.onNodeWithText("Live call status").performScrollTo().performClick()
        rule.onNodeWithText("Movement").performScrollTo().performClick()
        rule.onNodeWithText("Sleep estimates").performScrollTo().assertIsOff()
        Assert.assertTrue(access.enabled("call_state"))
        Assert.assertFalse(access.enabled("calls"))
        Assert.assertTrue(access.enabled("activity"))
        Assert.assertTrue(access.enabled("background"))
        Assert.assertTrue(access.enabled("status"))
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
