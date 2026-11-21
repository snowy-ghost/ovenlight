package com.snowyghost.ovenlight

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Set up my computer once an app has arrived, on a device. The owner's signed-in node and a
 * found app are seeded into the screen's state, since a real one needs a Tailscale account.
 */
@RunWith(AndroidJUnit4::class)
class SetUpComputerArrivedTests {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun testSetUpMyComputerShowsTheAppThatArrived() {
        val chores = WebApp(name = "Chores", startURL = URI("https://chores.tail0000.ts.net/"), discovered = true)
        val opened = mutableListOf<WebApp>()
        composeRule.setContent {
            Looked(Look.Light) {
                SetUpComputerScreen(LauncherState(apps = listOf(chores), ownerEnabled = true, ownerState = NodeState.Ready, open = { opened += it }), onClose = {})
            }
        }
        composeRule.onNodeWithText(SetUpComputer.signedIn).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(SetUpComputer.arrived("Chores")).performScrollTo().assertIsDisplayed()
        // `-e shot <name>` saves the screen to the app's files folder, for the design pass.
        InstrumentationRegistry.getArguments().getString("shot")?.let { name ->
            val folder = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
            File(folder, "$name.png").outputStream().use { composeRule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        composeRule.onNodeWithText(SetUpComputer.open("Chores")).performScrollTo().performClick()
        assertEquals(listOf(chores), opened)
    }
}
