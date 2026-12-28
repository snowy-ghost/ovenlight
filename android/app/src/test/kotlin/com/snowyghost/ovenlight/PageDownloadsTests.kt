package com.snowyghost.ovenlight

import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast

/**
 * Which blob and data downloads make a file: WebView's start and the page script's report must
 * meet, from the app's own origin, while its page is on screen and unlocked. http(s) refetches
 * run in the instrumented tests and the e2e downloads scenario.
 */
@RunWith(AndroidJUnit4::class)
class PageDownloadsTests {
    @get:Rule
    val temp = TemporaryFolder()
    private val folder: File get() = temp.root

    private val app = UUID.randomUUID()
    private val host = "recipes.tail0000.ts.net"
    private var clock = 1_000_000L
    private var onScreen = true
    private var locked = false
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    /** What the refetch's server answers: a status, and a body. */
    private var free = Long.MAX_VALUE / 2
    private var answer: Pair<Int, String> = 200 to "flour,500\n"
    private var held: java.util.concurrent.CountDownLatch? = null
    /** The refetch's body never ends, though it comes no faster than a few megabytes a second. */
    private var endless = false
    private val server = OkHttpClient.Builder().addInterceptor { chain ->
        held?.await(5, java.util.concurrent.TimeUnit.SECONDS)
        val (code, body) = answer
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("answer")
            .apply { if (code in 300..399) header("Location", "https://pantry.tail0000.ts.net/secret") }
            .header("Content-Disposition", "attachment; filename=\"export.csv\"")
            .body(if (endless) endlessBody() else body.toResponseBody()).build()
    }.build()

    private fun endlessBody() = object : okio.Source {
        override fun read(sink: okio.Buffer, byteCount: Long): Long {
            Thread.sleep(10)
            sink.write(ByteArray(64 * 1024))
            return 64 * 1024L
        }
        override fun timeout() = okio.Timeout.NONE
        override fun close() = Unit
    }.buffer().asResponseBody(null, -1)
    /** The names of downloads that said they failed, and of those among them that said the phone was full. */
    private val failures = java.util.concurrent.CopyOnWriteArrayList<String?>()
    private val full = java.util.concurrent.CopyOnWriteArrayList<String?>()
    private val failed: (String?, Boolean) -> Unit = { name, space ->
        failures += name
        if (space) full += name
    }
    // Made in the test, once the folder is.
    private val downloads by lazy {
        PageDownloads(
            app, URI("https://$host/"), folder, scope, mayStart = { onScreen && !locked },
            client = { server }, freeBytes = { free }, failed = failed, now = { clock },
        )
    }

    /** The page's thread, run a task at a time. */
    private val queued = object : CoroutineDispatcher() {
        val tasks = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.add(block) }
    }

    @After
    fun cleanUp() {
        scope.cancel()
    }

    /** The files on the shelf for the app, once [count] have arrived (or after 2 seconds), in the order they finished. */
    private fun shelf(count: Int = 1): List<File> {
        repeat(200) {
            val files = DownloadShelf.waiting.value[app].orEmpty().map { it.file }
            if (files.size >= count) return files
            Thread.sleep(10)
        }
        return DownloadShelf.waiting.value[app].orEmpty().map { it.file }
    }

    private fun start(url: String, type: String = "") = downloads.onDownloadStart(url, "agent", null, type, 0)

    private fun blob(url: String, bytes: String, name: String = "note.txt") =
        downloads.blob(PageBlob(url, name, "text/plain", bytes.toByteArray()))

    @Test
    fun testADataURLNeedsTheClickThatStartedIt() {
        start("data:text/plain,nobody clicked")
        assertTrue("WebView's start alone makes nothing", shelf().isEmpty())
        clock += PageDownloads.PAIR_MILLIS + 1
        downloads.clicked("data:text/plain,nobody clicked", "late.txt")
        assertTrue("nor a click that came long after", shelf().isEmpty())

        downloads.clicked("data:text/plain,first", "first.txt")
        start("data:text/plain,first")
        start("data:text/plain,second")
        downloads.clicked("data:text/plain,second", "second.txt")
        val files = shelf(2).sortedBy { it.name }
        assertEquals(listOf("first.txt", "second.txt"), files.map { it.name })
        assertEquals("second", files[1].readText())
    }

    @Test
    fun testADataURLJavaCantParseStillDownloads() {
        // WebView keeps this href as written; cut to 64 characters it ends inside the brackets.
        val odd = "data://${"a".repeat(58)}@[::1]/,hi"
        downloads.clicked(odd, "odd.txt")
        start(odd)
        assertEquals("odd.txt", shelf().single().name)
    }

    @Test
    fun testABlobArrivesWithItsBytesInEitherOrder() {
        val first = "blob:https://$host/6c1f0b2e-1d2a-4c8e-9a51-0b7a3e5d9f10"
        val second = "blob:https://$host/0b7a3e5d-9f10-4c8e-9a51-6c1f0b2e1d2a"
        start(first)
        blob(first, "one", name = "one.txt")
        blob(second, "two", name = "two.txt")
        start(second)
        val files = shelf(2).sortedBy { it.name }
        assertEquals(listOf("one.txt", "two.txt"), files.map { it.name })
        assertEquals("one", files[0].readText())

        blob("blob:https://widget.example.com/6c1f0b2e-1d2a-4c8e-9a51-0b7a3e5d9f10", "x")
        start("blob:https://widget.example.com/6c1f0b2e-1d2a-4c8e-9a51-0b7a3e5d9f10")
        val prevented = "blob:https://$host/1d2a6c1f-0b2e-4c8e-9a51-0b7a3e5d9f10"
        blob(prevented, "the page cancelled the click")
        clock += PageDownloads.PAIR_MILLIS + 1
        start(prevented)
        assertEquals("another site's blob, and bytes no download used, make nothing", 2, shelf(3).size)
    }

    @Test
    fun testNothingStartsOffScreenOrLocked() {
        downloads.clicked("data:text/plain,hidden", "a.txt")
        onScreen = false
        start("data:text/plain,hidden")
        onScreen = true
        locked = true
        downloads.clicked("data:text/plain,locked", "b.txt")
        start("data:text/plain,locked")
        locked = false
        start("https://cdn.example.com/export.csv")
        start("file:///sdcard/x")
        assertTrue(shelf().isEmpty())
    }

    @Test
    fun testEmptyFilesAreSkippedAndUnnamedOnesNamedForTheirType() {
        downloads.clicked("data:text/plain,", "empty.txt")
        start("data:text/plain,")
        downloads.clicked("data:text/plain,named", "")
        start("data:text/plain,named")
        val files = shelf()
        assertEquals(1, files.size)
        assertTrue(files[0].name, files[0].name.startsWith("Download"))
        assertEquals("the empty file left no folder behind", 1, folder.listFiles()!!.size)
    }

    @Test
    fun testARefetchFollowsNoRedirect() {
        val client = PageDownloads.client(OkHttpClient.Builder(), CookieJar.NO_COOKIES)
        assertFalse(client.followRedirects)
        assertEquals("no limit on a download that keeps arriving", 0, client.callTimeoutMillis)
        assertEquals("the headers may take minutes", PageDownloads.HEADERS_WAIT_MINUTES * 60_000, client.readTimeoutMillis.toLong())
        answer = 302 to "elsewhere"
        start("https://$host/export.csv")
        assertTrue("a 302 to another app is no file", shelf().isEmpty())
        answer = 200 to "flour,500\n"
        start("https://$host/export.csv")
        assertEquals("flour,500\n", shelf().single().readText())
    }

    /**
     * A download stops, and its file goes, before the phone's free space would fall under the
     * floor: an app's server can send without end, and nothing on screen shows a download
     * running. One whose stated size would cross it writes nothing.
     */
    @Test
    fun testADownloadStopsBeforeThePhoneFills() {
        free = PageDownloads.FREE_SPACE_FLOOR + 4
        answer = 200 to "flour,500\n"
        start("https://$host/export.csv")
        downloads.clicked("data:text/plain,hello", "a.txt")
        start("data:text/plain,hello")
        assertTrue(shelf().isEmpty())
        assertEquals("and the partial files went", 0, folder.listFiles()!!.size)

        free = Long.MAX_VALUE / 2
        endless = true
        start("https://$host/endless.csv")
        val writing = { folder.walkTopDown().any { it.isFile && it.length() > 0 } }
        repeat(300) { if (!writing()) Thread.sleep(10) }
        assertTrue("the endless download didn't start", writing())
        free = PageDownloads.FREE_SPACE_FLOOR - 1
        repeat(300) { if (folder.listFiles()!!.isNotEmpty()) Thread.sleep(10) }
        assertEquals("it ran on under the floor, or its file stayed", 0, folder.listFiles()!!.size)
        assertTrue(shelf().isEmpty())
    }

    /**
     * A download that ends with the phone's free space under the floor, between the checks at
     * each megabyte, is dropped as it finishes, and the person who started it hears it didn't
     * make it.
     */
    @Test
    fun testADownloadThatEndsUnderTheFloorIsDropped() {
        var checks = 0
        val downloads = PageDownloads(
            app, URI("https://$host/"), folder, scope, mayStart = { true }, client = { server },
            // Room as its head comes, none once its last bytes are in.
            freeBytes = { if (checks++ == 0) Long.MAX_VALUE / 2 else PageDownloads.FREE_SPACE_FLOOR - 1 },
            failed = failed, now = { clock },
        )
        downloads.onDownloadStart("https://$host/export.csv", "agent", null, "text/csv", 0)
        repeat(200) { if (failures.isEmpty()) Thread.sleep(10) }
        assertEquals("the person didn't hear it", listOf("export.csv"), failures)
        assertEquals("or didn't hear why", listOf("export.csv"), full)
        assertEquals("both checks ran", 2, checks)
        assertTrue("a file that ended under the floor was offered", shelf().isEmpty())
        assertEquals("its file stayed", 0, folder.listFiles()!!.size)
    }

    @Test
    fun testCancelEndsADownloadUnderWay() {
        held = java.util.concurrent.CountDownLatch(1)
        var busy = false
        val downloads = PageDownloads(
            app, URI("https://$host/"), folder, scope, mayStart = { true },
            client = { server }, freeBytes = { free }, busy = { busy = it }, now = { clock },
        )
        downloads.onDownloadStart("https://$host/export.csv", "agent", null, "text/csv", 0)
        assertTrue(busy)
        downloads.cancel()
        held!!.countDown()
        repeat(200) { if (busy) Thread.sleep(10) }
        assertFalse("the page no longer counts as downloading", busy)
        assertTrue("and nothing reached the sheet", shelf().isEmpty())
        assertEquals(0, folder.listFiles()!!.size)
    }

    /** Cancel ends a download whose body stalls after its headers at once, not at the read timeout. */
    @Test
    fun testCancelInterruptsAStalledBody() {
        val socket = java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
        val release = java.util.concurrent.CountDownLatch(1)
        Thread {
            socket.accept().use { connection ->
                val input = connection.getInputStream().bufferedReader()
                while (input.readLine()?.isNotEmpty() == true) continue
                connection.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Disposition: attachment; filename=\"export.csv\"\r\nContent-Length: 100\r\n\r\nflour,".toByteArray())
                    flush()
                }
                release.await(60, java.util.concurrent.TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true }.start()
        // The app's host, reached at the local socket, with the timeouts a download has.
        val stalling = PageDownloads.client(OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url("http://127.0.0.1:${socket.localPort}/export.csv").build())
        }, CookieJar.NO_COOKIES)
        var busy = false
        val downloads = PageDownloads(
            app, URI("https://$host/"), folder, scope, mayStart = { true },
            client = { stalling }, freeBytes = { free }, busy = { busy = it }, now = { clock },
        )
        try {
            downloads.onDownloadStart("https://$host/export.csv", "agent", null, "text/csv", 0)
            repeat(300) { if (folder.walkTopDown().none { it.isFile && it.length() > 0 }) Thread.sleep(10) }
            assertTrue("the body started", folder.walkTopDown().any { it.isFile && it.length() > 0 })
            downloads.cancel()
            val deadline = System.nanoTime() + 3_000_000_000L
            while (busy && System.nanoTime() < deadline) Thread.sleep(10)
            assertFalse("the page no longer counts as downloading, well before the read timeout", busy)
            assertEquals("and the partial file went", 0, folder.listFiles()!!.size)
            assertTrue(shelf().isEmpty())
        } finally {
            release.countDown()
            socket.close()
        }
    }

    /**
     * Android only: a download keeps Ovenlight's window on until it ends, wherever its page is:
     * one whose view left the screen, as the person went back to the apps, would die at the
     * screen's timeout.
     */
    @Test
    fun testADownloadKeepsTheWindowOnUntilItEnds() {
        held = java.util.concurrent.CountDownLatch(1)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val downloading = DownloadingPages().also { it.keepOn(activity) }
        // A page with no view on screen.
        val page = Any()
        val downloads = PageDownloads(
            app, URI("https://$host/"), folder, scope, mayStart = { true },
            client = { server }, freeBytes = { free }, busy = { downloading.busy(page, it) }, now = { clock },
        )
        fun keptOn(): Boolean {
            shadowOf(Looper.getMainLooper()).idle()
            return activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        }
        assertFalse(keptOn())
        downloads.onDownloadStart("https://$host/export.csv", "agent", null, "text/csv", 0)
        assertTrue("on while it runs", keptOn())
        held!!.countDown()
        assertEquals(1, shelf().size)
        repeat(200) { if (keptOn()) Thread.sleep(10) }
        assertFalse("and off once it ends", keptOn())
    }

    /** A page whose renderer goes on screen is replaced, and the download it can't carry on says it stopped, under its name. */
    @Test
    fun testADownloadEndedWithItsPageSaysSo() {
        held = java.util.concurrent.CountDownLatch(1)
        start("https://$host/export.csv", "text/csv")
        downloads.cancel(saying = true)
        held!!.countDown()
        assertEquals(listOf<String?>("export.csv"), failures.toList())
    }

    /**
     * A download that has just finished says nothing as its page goes, or as Ovenlight leaves,
     * while the page's thread has yet to let go of it: it didn't stop.
     */
    @Test
    fun testADownloadThatJustFinishedDoesntSayItStopped() {
        val turned = java.util.concurrent.CountDownLatch(1)
        val downloads = PageDownloads(
            app, URI("https://$host/"), folder, CoroutineScope(queued), mayStart = { true },
            client = { server }, freeBytes = { turned.await(10, java.util.concurrent.TimeUnit.SECONDS); free },
            failed = failed, now = { clock },
        )
        // Named already, so the job's first turn goes straight to the file's work.
        downloads.clicked("https://$host/export.csv", "export.csv")
        downloads.onDownloadStart("https://$host/export.csv", "agent", null, "text/csv", 0)
        queued.tasks.poll()!!.run()
        // The file's work can't finish until that turn has, so it comes back as a task of its own.
        turned.countDown()
        // Back from the file's work, the job ends, and its letting go waits its turn.
        queued.tasks.poll(10, java.util.concurrent.TimeUnit.SECONDS)!!.run()
        assertEquals("the file is on the shelf", 1, shelf().size)
        assertEquals("only the letting go waits", 1, queued.tasks.size)
        downloads.left()
        downloads.returned()
        downloads.cancel(saying = true)
        assertEquals(emptyList<String?>(), failures.toList())
    }

    /**
     * One whose file is on the shelf says nothing either, while its job's end has yet to reach
     * the page's thread: the file is made.
     */
    @Test
    fun testADownloadOnTheShelfDoesntSayItStopped() {
        val downloads = PageDownloads(
            app, URI("https://$host/"), folder, CoroutineScope(queued), mayStart = { true },
            client = { server }, freeBytes = { free }, failed = failed, now = { clock },
        )
        held = java.util.concurrent.CountDownLatch(1)
        // Named already, so the job's first turn goes straight to the file's work.
        downloads.clicked("https://$host/export.csv", "export.csv")
        downloads.onDownloadStart("https://$host/export.csv", "agent", null, "text/csv", 0)
        queued.tasks.poll()!!.run()
        assertTrue("the rest is off the page's thread", queued.tasks.isEmpty())
        held!!.countDown()
        // The page's thread runs nothing more, so the job's end can't reach it.
        repeat(200) { if (DownloadShelf.waiting.value[app].orEmpty().isEmpty()) Thread.sleep(10) }
        assertEquals(1, shelf().size)
        downloads.left()
        downloads.returned()
        downloads.cancel(saying = true)
        assertEquals(emptyList<String?>(), failures.toList())
    }

    /** Android only: a download that leaving Ovenlight ended says so, under its name, once its page is back on screen. */
    @Test
    fun testADownloadLeavingEndedSaysSoOnReturn() {
        held = java.util.concurrent.CountDownLatch(1)
        start("https://$host/export.csv", "text/csv")
        onScreen = false
        downloads.left()
        held!!.countDown()
        Thread.sleep(100)
        assertTrue("not while away", failures.isEmpty())
        onScreen = true
        downloads.returned()
        downloads.returned()
        assertEquals("once", listOf<String?>("export.csv"), failures.toList())
        assertTrue("and nothing reached the sheet", shelf().isEmpty())
    }

    /** Android only: the page's report of an `<a download>` click can come after WebView's start, over the port. */
    @Test
    fun testAnHttpDownloadTakesTheNameOfAClickReportedJustAfter() {
        downloads.onDownloadStart("https://$host/export.csv", "agent", null, "text/csv", 0)
        Thread.sleep(120)
        downloads.clicked("https://$host/export.csv", "Recipes export.csv")
        assertEquals(listOf("Recipes export.csv"), shelf().map { it.name })
    }

    @Test
    fun testADownloadWaitingForItsNameStopsIfThePageLeavesTheScreen() {
        downloads.onDownloadStart("https://$host/export.csv", "agent", null, "text/csv", 0)
        onScreen = false
        assertTrue(shelf().isEmpty())
    }

    /** Android only: the app's own address with characters java.net.URI refuses, as Chromium writes them, still downloads. */
    @Test
    fun testAnAppsOwnOddAddressStillDownloads() {
        start("https://$host/export.csv?q={%22a%22:1}&a|b")
        assertEquals(1, shelf().size)
        start("https://pantry.tail0000.ts.net/x?q={a}")
        assertEquals("another app's stays refused", 1, shelf(2).size)
    }

    @Test
    fun testAtMostThreeDownloadsAtOnce() {
        held = java.util.concurrent.CountDownLatch(1)
        repeat(PageDownloads.CONCURRENT + 1) { start("https://$host/export-$it.csv") }
        held!!.countDown()
        assertEquals(PageDownloads.CONCURRENT, shelf(PageDownloads.CONCURRENT + 1).size)
    }

    /**
     * Android only: a page's download failures show one toast at a time, the newest, as the
     * iPhone's notice shows the newest failure. A page that keeps its downloads full leaves no
     * stream of toasts to show on after the person leaves, and a real failure among its
     * refusals is still told.
     */
    @Test
    fun testDownloadFailuresShowTheNewestOneAtATime() {
        val notice = DownloadNotice(ApplicationProvider.getApplicationContext())
        val toasts = (0 until 20).map { "more-$it.csv" }.plus("later.csv").map { notice.say(it, full = false); ShadowToast.getLatestToast() }
        assertEquals(21, ShadowToast.shownToastCount())
        assertTrue("every toast but the newest is gone", toasts.dropLast(1).all { shadowOf(it).isCancelled })
        assertFalse(shadowOf(toasts.last()).isCancelled)
        assertEquals("Couldn’t download later.csv", ShadowToast.getTextOfLatestToast())
    }

    /** A download stopped at the floor, by its stated size or as it ran, says the phone is almost full; one that failed otherwise doesn't. */
    @Test
    fun testADownloadStoppedForSpaceSaysThePhoneIsAlmostFull() {
        answer = 302 to "elsewhere"
        start("https://$host/export.csv")
        repeat(200) { if (failures.isEmpty()) Thread.sleep(10) }
        assertEquals(listOf("export.csv"), failures)
        assertTrue("a redirect is no lack of space", full.isEmpty())

        free = PageDownloads.FREE_SPACE_FLOOR + 4
        downloads.clicked("data:text/plain,hello", "a.txt")
        start("data:text/plain,hello")
        repeat(200) { if (full.isEmpty()) Thread.sleep(10) }
        assertEquals("by its stated size", listOf("a.txt"), full)

        free = Long.MAX_VALUE / 2
        answer = 200 to ""
        endless = true
        start("https://$host/endless.csv")
        repeat(300) { if (folder.walkTopDown().none { it.isFile && it.length() > 0 }) Thread.sleep(10) }
        free = PageDownloads.FREE_SPACE_FLOOR - 1
        repeat(300) { if (full.size < 2) Thread.sleep(10) }
        assertEquals("as it ran", 2, full.size)

        val notice = DownloadNotice(ApplicationProvider.getApplicationContext())
        notice.say("export.csv", full = true)
        assertEquals("Your phone is almost out of storage. Couldn’t download export.csv.", ShadowToast.getTextOfLatestToast())
        notice.say(null, full = true)
        assertEquals("Your phone is almost out of storage. Couldn’t download the file.", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun testWhatWaitsToBePairedStaysSmall() {
        onScreen = false
        downloads.clicked("data:text/plain,hidden", "a.txt")
        onScreen = true
        start("data:text/plain,hidden")
        assertTrue("a report off screen is dropped", shelf().isEmpty())

        repeat(PageDownloads.PENDING_CLICKS + 1) { downloads.clicked("data:text/plain,$it", "$it.txt") }
        start("data:text/plain,0")
        assertTrue("the oldest click went", shelf().isEmpty())
        start("data:text/plain,${PageDownloads.PENDING_CLICKS}")
        assertEquals("${PageDownloads.PENDING_CLICKS}.txt", shelf().single().name)

        val first = "blob:https://$host/6c1f0b2e-1d2a-4c8e-9a51-0b7a3e5d9f10"
        blob(first, "first")
        blob("blob:https://$host/0b7a3e5d-9f10-4c8e-9a51-6c1f0b2e1d2a", "second")
        start(first)
        assertEquals("one blob read waits at a time", 1, shelf(2).size)
    }

    /** Android only: a blob as large as one may be still meets WebView's start, which came first. */
    @Test
    fun testABlobAtTheLimitMeetsItsStart() {
        val url = "blob:https://$host/6c1f0b2e-1d2a-4c8e-9a51-0b7a3e5d9f10"
        start(url)
        downloads.blob(PageBlob(url, "big.bin", "application/octet-stream", ByteArray(PageDownloads.BLOB_LIMIT)))
        assertEquals(PageDownloads.BLOB_LIMIT.toLong(), shelf().single().length())
    }

    @Test
    fun testOnlySoManyFilesWaitForTheSheet() {
        repeat(PageDownloads.WAITING_FILES + 1) {
            downloads.clicked("data:text/plain,$it", "$it.txt")
            start("data:text/plain,$it")
            shelf(minOf(it + 1, PageDownloads.WAITING_FILES))
        }
        assertEquals(PageDownloads.WAITING_FILES, shelf(PageDownloads.WAITING_FILES + 1).size)
        assertEquals("the refused file left nothing behind", PageDownloads.WAITING_FILES, folder.listFiles()!!.size)
    }

    /** Android only: a download the person started that makes no file says so, under its name; a hidden page's attempt doesn't. */
    @Test
    fun testADownloadThatMakesNoFileSaysSo() {
        answer = 302 to "elsewhere"
        start("https://$host/export.csv")
        repeat(200) { if (failures.isEmpty()) Thread.sleep(10) }
        assertEquals(listOf("export.csv"), failures)

        free = PageDownloads.FREE_SPACE_FLOOR + 4
        downloads.clicked("data:text/plain,hello", "a.txt")
        start("data:text/plain,hello")
        repeat(200) { if (failures.size < 2) Thread.sleep(10) }
        assertEquals(listOf("export.csv", "a.txt"), failures)
        downloads.clicked("data:text/plain,goodbye", "")
        start("data:text/plain,goodbye")
        repeat(200) { if (failures.size < 3) Thread.sleep(10) }
        assertEquals("no real name, so the file", listOf("export.csv", "a.txt", null), failures)

        onScreen = false
        start("https://$host/export.csv")
        Thread.sleep(100)
        assertEquals("nobody could have clicked", 3, failures.size)
    }
}
