package com.snowyghost.ovenlight

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.UnusedAppRestrictionsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Android only: Android's pause for apps left unopened, which stops Pilot Light's pushes, said in Settings and on the Pilot Light page. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UnusedAppPauseTests {
    @get:Rule
    val composeRule = createComposeRule()

    private val look = mutableStateOf(Look.Light)

    private fun inEveryLook(check: () -> Unit) = composeRule.inEveryLook(look) { check(); composeRule.checkAccessibility() }

    private val owner = SettingsState(owner = OwnerSettings(NodeState.Ready, deviceName = "pixel-9"), pilotLightOn = true)
    private val guest = SettingsState(shared = listOf(sharedOwner("riley", "Riley", "Recipe Box")), appNotificationsShow = true)
    private val mac = PilotLightStatus(active = true, computer = "Riley’s MacBook", sleepAlert = SleepAlert(on = true, quiet = QuietHours.NIGHT), checkedIn = Instant.now(), answered = Instant.now())
    private val subscriber = PilotLightScreenState(active = true, boughtHere = true, computers = mapOf("riley-mac.tail1.ts.net" to PilotLightComputer.Status(mac)))

    /** Only Android 12's status, whose pause stops Firebase's messages: Android 11's and its backport only reset permissions. */
    @Test
    fun testOnlyAndroid12sUnusedAppPauseShowsTheLine() {
        val shown = mapOf(
            UnusedAppRestrictionsConstants.ERROR to false,
            UnusedAppRestrictionsConstants.FEATURE_NOT_AVAILABLE to false,
            UnusedAppRestrictionsConstants.DISABLED to false,
            UnusedAppRestrictionsConstants.API_30_BACKPORT to false,
            UnusedAppRestrictionsConstants.API_30 to false,
            UnusedAppRestrictionsConstants.API_31 to true,
            6 to false,
        )
        for ((status, shows) in shown) assertEquals("status $status", shows, UnusedAppPause.shows(status))
    }

    /** The line names the switch as App info does: Android 13 renamed it. */
    @Test
    fun testTheUnusedAppPauseLineNamesTheSwitchAsEachAndroidDoes() {
        val ownerAt12 = "Android pauses apps left unopened for a few months, and a paused Ovenlight gets no notifications or offline alerts. To keep them coming, turn off “Remove permissions and free up space” in its App info."
        val guestAt13 = "Android pauses apps left unopened for a few months, and a paused Ovenlight gets no notifications. To keep them coming, turn off “Pause app activity if unused” in its App info."
        for (sdk in listOf(31, 32)) assertEquals(ownerAt12, UnusedAppPause.Line.Owner.text(sdk))
        for (sdk in listOf(33, 36, 37)) assertEquals(guestAt13, UnusedAppPause.Line.Guest.text(sdk))
        assertEquals(ownerAt12.replace("“Remove permissions and free up space”", "“Pause app activity if unused”"), UnusedAppPause.Line.Owner.text(33))
        assertEquals(guestAt13.replace("“Pause app activity if unused”", "“Remove permissions and free up space”"), UnusedAppPause.Line.Guest.text(32))
        for (line in UnusedAppPause.Line.entries) CopyRules.assertNeutral(line.text())
    }

    /** The owner's line while Pilot Light covers them, the guest's while an app's notifications show, and none while Android blocks them all. */
    @Test
    fun testWhoHearsOfTheUnusedAppPause() {
        val owner = UnusedAppPause.Line.Owner
        val guest = UnusedAppPause.Line.Guest
        assertEquals(owner, UnusedAppPause.line(paused = true, pilotLightOn = true, notificationsOff = false, appNotificationsShow = false))
        assertEquals(owner, UnusedAppPause.line(paused = true, pilotLightOn = true, notificationsOff = false, appNotificationsShow = true))
        assertEquals(guest, UnusedAppPause.line(paused = true, pilotLightOn = false, notificationsOff = false, appNotificationsShow = true))
        assertNull(UnusedAppPause.line(paused = true, pilotLightOn = false, notificationsOff = false, appNotificationsShow = false))
        assertNull(UnusedAppPause.line(paused = true, pilotLightOn = true, notificationsOff = true, appNotificationsShow = true))
        assertNull(UnusedAppPause.line(paused = false, pilotLightOn = true, notificationsOff = false, appNotificationsShow = true))
    }

    /**
     * Settings: the owner's line and the guest's, each with Open App info, which opens Android's
     * page, and gone once the pause is off, for an owner without Pilot Light, or while
     * notifications are off.
     */
    @Test
    fun testSettingsSaysWhenTheUnusedAppPauseWouldStopNotifications() {
        var opened = 0
        var state by mutableStateOf(owner.copy(unusedAppPause = true, turnOffPausing = { opened++ }))
        composeRule.setContent { Looked(look.value) { SettingsScreen(state, onClose = {}) } }
        for ((each, line) in listOf(state to UnusedAppPause.Line.Owner, state.copy(owner = null, pilotLightOn = false, shared = guest.shared, appNotificationsShow = true) to UnusedAppPause.Line.Guest)) {
            state = each
            inEveryLook {
                composeRule.onNodeWithText(line.text()).performScrollTo()
                composeRule.onNodeWithText(UnusedAppPause.TURN_OFF).performScrollTo()
            }
        }
        composeRule.onNodeWithText(UnusedAppPause.TURN_OFF).performClick()
        assertEquals(1, opened)
        for (each in listOf(state.copy(unusedAppPause = false), owner.copy(unusedAppPause = true, pilotLightOn = false), owner.copy(unusedAppPause = true, notificationsOff = true))) {
            state = each
            composeRule.waitForIdle()
            composeRule.onNodeWithText(UnusedAppPause.TURN_OFF).assertDoesNotExist()
        }
    }

    /**
     * The Pilot Light page: a subscriber's has the owner's line and Open App info where blocked
     * notifications show, once neither all nor the offline alerts' channel are; the plans have
     * neither.
     */
    @Test
    fun testPilotLightSaysWhenTheUnusedAppPauseWouldStopNotifications() {
        var opened = 0
        var state by mutableStateOf(subscriber.copy(unusedAppPause = true, turnOffPausing = { opened++ }))
        composeRule.setContent { Looked(look.value) { PilotLightScreen(state, onBack = {}) } }
        inEveryLook {
            composeRule.onNodeWithText(UnusedAppPause.Line.Owner.text()).performScrollTo()
            composeRule.onNodeWithText(UnusedAppPause.TURN_OFF).performScrollTo()
        }
        composeRule.onNodeWithText(UnusedAppPause.TURN_OFF).performClick()
        assertEquals(1, opened)
        for ((each, instead) in listOf(
            state.copy(notificationsOff = true) to PilotLightCopy.NOTIFICATIONS_OFF,
            state.copy(sleepAlertShows = false) to PilotLightCopy.SLEEP_ALERT_BLOCKED,
            state.copy(unusedAppPause = false) to PilotLightCopy.MANAGE,
            PilotLightScreenState(plans = listOf(PilotLightPlan("monthly", "$4.99", "P1M", "P1M", "month-trial")), unusedAppPause = true) to PilotLightCopy.TRY_FREE,
        )) {
            state = each
            composeRule.waitForIdle()
            composeRule.onNodeWithText(instead).performScrollTo()
            composeRule.onNodeWithText(UnusedAppPause.TURN_OFF).assertDoesNotExist()
        }
    }

    /** Open App info on a phone with no screen for Android's page, or none that takes it, does nothing. */
    @Test
    fun testOpenAppInfoWithNoScreenForItDoesNothing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val asked = mutableListOf<Intent>()
        val launcher = object : ActivityResultLauncher<Intent>() {
            override val contract: ActivityResultContract<Intent, *> = ActivityResultContracts.StartActivityForResult()
            override fun launch(input: Intent, options: ActivityOptionsCompat?) {
                asked += input
                throw ActivityNotFoundException()
            }
            override fun unregister() {}
        }
        UnusedAppPause.open(context, launcher)
        assertTrue("from Android 12 it opens App info", Build.VERSION.SDK_INT >= 31 && asked.single().action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
    }
}
