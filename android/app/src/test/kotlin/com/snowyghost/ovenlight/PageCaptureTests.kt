package com.snowyghost.ovenlight

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.media.AudioManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Process
import android.webkit.PermissionRequest
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.snowyghost.ovenlight.MediaCapturePolicy.MediaCaptureType
import java.net.URI
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Ovenlight's side of a page's microphone and camera: who asks, what's remembered, and the stop. */
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalCoroutinesApi::class)
class PageCaptureTests {
    private class Request(private val from: String, private vararg val wanted: String) : PermissionRequest() {
        var granted: List<String>? = null
        var denied = false
        override fun getOrigin(): Uri = Uri.parse(from)
        override fun getResources(): Array<out String> = wanted
        override fun grant(resources: Array<out String>) {
            granted = resources.toList()
        }

        override fun deny() {
            denied = true
        }
    }

    private val audio = PermissionRequest.RESOURCE_AUDIO_CAPTURE
    private val video = PermissionRequest.RESOURCE_VIDEO_CAPTURE
    private val own = "https://coach.tailabc123.ts.net"
    private val app = WebApp(name = "Coach", startURL = URI("$own/"), discovered = true)

    private var locked = false
    private var onScreen = true
    private var covered = false
    private var held = true
    private var capturing = false

    /** A camera went unavailable while Ovenlight was in front. */
    private var cameraHeld = false
    private var destroyed = 0
    private val asked = mutableListOf<List<String>>()

    /** What Android refuses without asking, turned off for Ovenlight for good. */
    private var refusedForGood = emptyList<String>()

    /** Android's answer, held until the test gives it, when the test asks to hold it. */
    private var holdAndroidsAnswer = false
    private var androidsAnswer: (() -> Unit)? = null

    private fun TestScope.capture() = PageCapture(
        app, ownersHosts = { setOf("coach.tailabc123.ts.net") }, isLocked = { locked }, isOnScreen = { onScreen }, mayRaise = { onScreen && !covered }, covered = { covered }, scope = this,
        permissions = { needed, refused, done ->
            asked += needed
            needed.filter { it in refusedForGood }.takeIf { it.isNotEmpty() }?.let(refused)
            if (holdAndroidsAnswer) androidsAnswer = { done(held) } else done(held)
        },
        holds = { held },
        stillCapturing = { camera -> capturing || (camera && cameraHeld) },
        destroy = { destroyed += 1 },
    )

    @Test
    fun testTheOwnersOwnAppGetsOnlyTheMicrophoneWithoutAsking() = runTest {
        val capture = capture()
        val request = Request(own, audio)
        capture.onPermissionRequest(request)
        assertEquals(listOf(audio), request.granted)
        assertNull(capture.prompt.value)
        assertEquals("Android's own permission first", listOf(listOf(Manifest.permission.RECORD_AUDIO)), asked)
    }

    /** Android refused for good, without asking: Ovenlight says which, both when both, and where to allow it. */
    @Test
    fun testARefusedCameraOrMicrophoneSaysWhereToAllowIt() = runTest {
        val capture = capture()
        held = false
        fun refused(vararg resources: String): MediaCaptureType? {
            // Each from the page's start: Android isn't asked again for what it refused for good.
            capture.stop()
            capture.onPermissionRequest(Request(own, *resources))
            return capture.refused.value
        }
        refusedForGood = listOf(Manifest.permission.RECORD_AUDIO)
        assertEquals(MediaCaptureType.Microphone, refused(audio))
        assertEquals(MediaCaptureType.Microphone, refused(video, audio))
        assertNull("the camera isn't asked for", refused(video))
        refusedForGood = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        assertEquals(MediaCaptureType.Camera, refused(video))
        assertEquals(MediaCaptureType.CameraAndMicrophone, refused(video, audio))
        refusedForGood = emptyList()
        assertNull("Android still asks", refused(video, audio))
        capture.refused.value = MediaCaptureType.Camera
        capture.stop()
        assertNull("the lock or closing the app puts it away", capture.refused.value)
    }

    /**
     * What Android refused for good isn't asked for again while the page runs, whatever it
     * loads: Android would refuse at once without a word, so a page that reloads on each
     * refusal would only keep its permission screen opening. Allowed in Settings, it's asked
     * about again.
     */
    @Test
    fun testWhatAndroidRefusedForGoodIsntAskedForAgain() = runTest {
        val capture = capture()
        held = false
        refusedForGood = listOf(Manifest.permission.CAMERA)
        capture.onPermissionRequest(Request(own, video))
        assertEquals(MediaCaptureType.Camera, capture.refused.value)
        capture.refused.value = null
        repeat(3) {
            capture.documentChanged()
            val again = Request(own, video)
            capture.onPermissionRequest(again)
            assertTrue(again.denied)
        }
        assertNull("the notice once", capture.refused.value)
        assertEquals("and Android's permission screen once", 1, asked.size)
        capture.onPermissionRequest(Request(own, audio))
        assertEquals("what it didn't refuse is still asked for", 2, asked.size)

        held = true
        capture.documentChanged()
        capture.onPermissionRequest(Request(own, video))
        assertTrue("allowed in Settings, it's asked about again", capture.prompt.value != null)
    }

    @Test
    fun testAnAllowLastsForTheDocument() = runTest {
        val capture = capture()
        val first = Request(own, video, audio)
        capture.onPermissionRequest(first)
        val prompt = capture.prompt.value!!
        assertEquals(MediaCaptureType.CameraAndMicrophone, prompt.type)
        assertNull(prompt.otherHost)
        prompt.answer(true)
        assertEquals(listOf(video, audio), first.granted)
        assertNull(capture.prompt.value)

        val again = Request(own, video)
        capture.onPermissionRequest(again)
        assertEquals("asked once in this document", listOf(video), again.granted)

        capture.documentChanged()
        capture.onPermissionRequest(Request(own, video))
        assertTrue("a new document asks again", capture.prompt.value != null)
    }

    /**
     * A refusal lasts for the document, as in WebKit: a page that asks again on each one is
     * refused at once, without Ovenlight's question, Android's or the refused notice coming
     * back, until a new document or the stop. What Android refused is asked about again once
     * Settings allows it.
     */
    @Test
    fun testARefusalLastsForTheDocument() = runTest {
        val capture = capture()
        capture.onPermissionRequest(Request(own, video))
        capture.prompt.value!!.answer(false)
        val again = Request(own, video, audio)
        capture.onPermissionRequest(again)
        capture.onPermissionRequest(Request("https://meet.example.com", video))
        assertTrue(again.denied)
        assertNull("not asked again, whichever frame asks", capture.prompt.value)
        assertEquals("nor Android", 1, asked.size)
        capture.onPermissionRequest(Request("https://meet.example.com", audio))
        assertTrue("what wasn't refused is still asked about", capture.prompt.value != null)
        capture.prompt.value!!.answer(false)

        capture.stop()
        capture.onPermissionRequest(Request(own, video))
        assertTrue("the stop forgets it", capture.prompt.value != null)
        capture.prompt.value!!.answer(false)
        capture.documentChanged()
        capture.onPermissionRequest(Request(own, video))
        assertTrue("and so does a new document", capture.prompt.value != null)
        capture.prompt.value!!.answer(false)

        capture.documentChanged()
        asked.clear()
        held = false
        refusedForGood = listOf(Manifest.permission.CAMERA)
        capture.onPermissionRequest(Request(own, video))
        assertEquals(MediaCaptureType.Camera, capture.refused.value)
        capture.refused.value = null
        capture.onPermissionRequest(Request(own, video))
        assertNull("the notice once a document", capture.refused.value)
        assertEquals("and Android's question once", 1, asked.size)
        held = true
        capture.onPermissionRequest(Request(own, video))
        assertTrue("allowed in Settings, it's asked about again", capture.prompt.value != null)
    }

    @Test
    fun testNothingWhileLockedOrOffScreenOrWithoutAndroidsPermission() = runTest {
        val capture = capture()
        locked = true
        val underLock = Request(own, audio)
        capture.onPermissionRequest(underLock)
        onScreen = false
        locked = false
        val hidden = Request(own, video)
        capture.onPermissionRequest(hidden)
        assertTrue(underLock.denied && hidden.denied)
        assertTrue("not even Android's prompt", asked.isEmpty())

        onScreen = true
        held = false
        val refused = Request(own, video)
        capture.onPermissionRequest(refused)
        assertTrue(refused.denied)
        assertNull(capture.prompt.value)

        val midi = Request(own, PermissionRequest.RESOURCE_MIDI_SYSEX)
        capture.onPermissionRequest(midi)
        assertTrue("only the microphone and camera are asked for", midi.denied)
    }

    /**
     * Another port of the app's computer, such as its node's admin API, isn't the app: it gets
     * no microphone without asking, and its question names it, not the app.
     */
    @Test
    fun testAnotherPortOfTheAppsComputerCantUseTheCamera() = runTest {
        val capture = capture()
        val microphone = Request("$own:8443", audio)
        capture.onPermissionRequest(microphone)
        assertNull("no microphone without asking", microphone.granted)
        assertEquals("coach.tailabc123.ts.net:8443", capture.prompt.value?.otherHost)
        capture.prompt.value!!.answer(false)
        capture.onPermissionRequest(Request("$own:8443", video))
        assertEquals("coach.tailabc123.ts.net:8443", capture.prompt.value?.otherHost)
        capture.prompt.value!!.answer(false)
        // A refusal lasts for the document, whoever asked.
        capture.documentChanged()
        capture.onPermissionRequest(Request("$own:443", video))
        assertNull("the app's own, written with its port", capture.prompt.value!!.otherHost)
    }

    @Test
    fun testAFrameOnAnotherHostIsNamed() = runTest {
        val capture = capture()
        capture.onPermissionRequest(Request("https://meet.example.com", audio))
        assertEquals("meet.example.com", capture.prompt.value!!.otherHost)
    }

    @Test
    fun testAPromptGoesWithTheRequestOrTheStop() = runTest {
        val capture = capture()
        val canceled = Request(own, video)
        capture.onPermissionRequest(canceled)
        capture.onPermissionRequestCanceled(canceled)
        assertNull(capture.prompt.value)
        assertNull(canceled.granted)

        val stopped = Request(own, video)
        capture.onPermissionRequest(stopped)
        capture.stop()
        assertNull(capture.prompt.value)
        assertTrue(stopped.denied)
    }

    @Test
    fun testAViewStillCapturingAfterTheStopIsDestroyed() = runTest {
        val capture = capture()
        capture.stop()
        capturing = true
        advanceTimeBy(PageCapture.STOP_WAIT_MILLIS + 1)
        assertEquals("a page never granted capture can't hold any", 0, destroyed)

        capture.onPermissionRequest(Request(own, audio))
        onScreen = false
        capture.stop()
        advanceTimeBy(PageCapture.STOP_WAIT_MILLIS - 1)
        assertEquals("the system is given two seconds to let go", 0, destroyed)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, destroyed)

        capture.stop()
        advanceTimeBy(PageCapture.STOP_WAIT_MILLIS / 2)
        capturing = false
        advanceTimeBy(PageCapture.STOP_WAIT_MILLIS)
        assertEquals("let go within the wait, it stays", 1, destroyed)
    }

    /**
     * Ovenlight leaving or locking stops capture while the page is still the one on screen: the
     * backstop still checks the system, and a view that holds on goes. The page leaving the
     * screen by itself ends the wait once it is back.
     */
    @Test
    fun testStoppingBecauseOvenlightLeftRunsTheBackstopWithThePageOnScreen() = runTest {
        val capture = capture()
        capture.onPermissionRequest(Request(own, audio))
        capturing = true
        capture.stop()
        advanceTimeBy(PageCapture.STOP_WAIT_MILLIS + 1)
        assertEquals("a page that is still on screen is capturing for the person", 0, destroyed)

        capture.stop(byOvenlight = true)
        advanceTimeBy(PageCapture.STOP_WAIT_MILLIS - 1)
        assertEquals("the system is given two seconds to let go", 0, destroyed)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, destroyed)

        capture.stop(byOvenlight = true)
        advanceTimeBy(PageCapture.STOP_WAIT_MILLIS / 2)
        capturing = false
        advanceTimeBy(PageCapture.STOP_WAIT_MILLIS)
        assertEquals("let go within the wait, it stays", 1, destroyed)
    }

    /**
     * Locking stops every page's microphone and camera as Ovenlight's own stop, so a page on
     * screen that holds on still goes. An unlock stops nothing.
     */
    @Test
    fun testLockingStopsEveryPagesCapture() = runTest {
        val pages = listOf(capture(), capture())
        pages.first().onPermissionRequest(Request(own, audio))
        capturing = true
        val stopped = mutableListOf<Int>()
        pages.forEachIndexed { i, page -> page.capturing { stopped += i } }
        val isLocked = MutableStateFlow(false)
        WebViewPool.stopCaptureWhenLocked(backgroundScope, isLocked) { pages }
        runCurrent()
        assertEquals(emptyList<Int>(), stopped)
        isLocked.value = true
        runCurrent()
        assertEquals("each page's tracks stop", listOf(0, 1), stopped)
        advanceTimeBy(PageCapture.STOP_WAIT_MILLIS + 1)
        assertEquals("the page on screen that holds on goes", 1, destroyed)
        isLocked.value = false
        runCurrent()
        assertEquals("an unlock stopped capture", listOf(0, 1), stopped)
    }

    /** A page granted only the microphone holds no camera, so one held after the stop isn't its. */
    @Test
    fun testAHeldCameraCountsOnlyForAPageGrantedOne() = runTest {
        val capture = capture()
        cameraHeld = true
        capture.onPermissionRequest(Request(own, audio))
        onScreen = false
        capture.stop()
        advanceTimeBy(PageCapture.STOP_WAIT_MILLIS + 1)
        assertEquals(0, destroyed)

        onScreen = true
        capture.onPermissionRequest(Request(own, video))
        capture.prompt.value!!.answer(true)
        onScreen = false
        capture.stop()
        advanceTimeBy(PageCapture.STOP_WAIT_MILLIS + 1)
        assertEquals(1, destroyed)
    }

    /**
     * Under a sheet of Ovenlight's own (the invite composer, the feedback sheet) a request gets
     * no microphone and no question that could pass for Ovenlight's. The person's Allow to a
     * question asked in front is still honored, whatever came up since.
     */
    @Test
    fun testAPageUnderASheetOfOvenlightsOwnGetsNoCaptureQuestion() = runTest {
        val capture = capture()
        covered = true
        val microphone = Request(own, audio)
        val camera = Request(own, video)
        capture.onPermissionRequest(microphone)
        capture.onPermissionRequest(camera)
        assertTrue(microphone.denied && camera.denied)
        assertNull(microphone.granted)
        assertNull(capture.prompt.value)
        assertTrue("not even Android's prompt", asked.isEmpty())

        covered = false
        val asking = Request(own, video)
        capture.onPermissionRequest(asking)
        val prompt = capture.prompt.value!!
        covered = true
        prompt.answer(true)
        assertEquals(listOf(video), asking.granted)
    }

    /** A question due once Android answers, with a sheet of Ovenlight's own come over the page meanwhile, is answered no, not shown over the sheet. */
    @Test
    fun testAQuestionDueUnderASheetOfOvenlightsOwnIsAnsweredNo() = runTest {
        val capture = capture()
        holdAndroidsAnswer = true
        val camera = Request(own, video)
        capture.onPermissionRequest(camera)
        covered = true
        androidsAnswer!!()
        assertNull("no question over the sheet", capture.prompt.value)
        assertTrue(camera.denied)
    }

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Another app records (Android lists it, anonymized) while Ovenlight's own microphone and camera are off. */
    private fun anotherAppRecords() {
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))
        audio.setActiveRecordingConfigurations(listOf(audio.createActiveRecordingConfiguration(MediaRecorder.AudioSource.MIC, 1, "com.example.recorder")), false)
    }

    @Test
    @Config(sdk = [34])
    fun testAnotherAppsRecordingIsNotOvenlightsCapture() {
        anotherAppRecords()
        assertFalse(CaptureMonitor.capturing(context, camera = false))
        assertFalse(CaptureMonitor.capturing(context, camera = true))
    }

    @Test
    @Config(sdk = [34])
    fun testOvenlightsOwnMicrophoneAndCameraAreCapture() {
        anotherAppRecords()
        val ops = context.getSystemService(AppOpsManager::class.java)
        ops.startOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName, null, null)
        assertTrue(CaptureMonitor.capturing(context, camera = false))
        ops.finishOp(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName, null)
        ops.startOpNoThrow(AppOpsManager.OPSTR_CAMERA, Process.myUid(), context.packageName, null, null)
        assertFalse("a camera counts only for a camera grant", CaptureMonitor.capturing(context, camera = false))
        assertTrue(CaptureMonitor.capturing(context, camera = true))
    }
}
