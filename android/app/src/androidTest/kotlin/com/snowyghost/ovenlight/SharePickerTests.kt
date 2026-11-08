package com.snowyghost.ovenlight

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The share picker on the app's own model, which any app can raise with a share. */
@RunWith(AndroidJUnit4::class)
class SharePickerTests {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val model get() = OvenlightApp.model
    private lateinit var app: WebApp

    /** The owner's node, whose state the test holds at Starting so the app's row stays one to tap ([SharePicker]'s look at each computer). */
    @Suppress("UNCHECKED_CAST")
    private val ownerState get() = MembershipNode::class.java.getDeclaredField("mutableState").apply { isAccessible = true }.get(model.nodes.owner) as MutableStateFlow<NodeState>
    private var ownerWas: NodeState? = null

    private val fingerprint = object : Authenticator {
        override suspend fun authenticate() = Authenticator.Result.Success
    }

    @Before
    fun setUp() {
        runBlocking { model.lock.unlock(fingerprint) }
        ownerWas = ownerState.value
        ownerState.value = NodeState.Starting
        val target = ShareTarget("/share", "GET", ShareTarget.urlencoded, ShareTarget.Params(text = "text"))
        runBlocking(Dispatchers.Main) {
            model.registry.mergeDiscovered(listOf(DiscoveredApp("share-check.tail0000.ts.net", OvenlightManifest("Recipe Box", shareTarget = target, version = 1))))
        }
        app = onMain { model.registry.apps.first { it.host == "share-check.tail0000.ts.net" } }
    }

    @After
    fun tearDown() {
        onMain {
            model.router.shareClosed(model.shareHandoff)
            model.router.sheet.value = null
        }
        ownerWas?.let { ownerState.value = it }
        if (::app.isInitialized) runBlocking(Dispatchers.Main) { model.registry.remove(app.id) }
    }

    /**
     * Android only: any app can start the share activity, so a tap meant for that app lands where
     * the picker's first row shows. A row takes no tap until the picker has had its window's focus
     * a moment, as Ovenlight's other prompts that something else can raise. The item is too long
     * for the app, so a tap that counts says so at once, with no computer to reach.
     */
    @Test
    fun testARowTappedAsThePickerShowsSendsNothing() {
        val item = ShareItem(text = "a".repeat(ShareTarget.maxURL))
        onMain {
            model.shareHandoff.write(item)
            model.router.shareMayShow(model.shareHandoff)
        }
        composeRule.setContent { SharePicker(model) {} }
        val answer = ShareCopy.tooLong(app.name)
        composeRule.onNodeWithText(app.name).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(answer).assertDoesNotExist()
        assertEquals("the share still waits", item, onMain { model.shareHandoff.read() })

        Thread.sleep(PROMPT_DELAY_MILLIS)
        composeRule.onNodeWithText(app.name).performClick()
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText(answer).fetchSemanticsNodes().isNotEmpty() }
    }
}
