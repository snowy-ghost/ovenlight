package com.snowyghost.ovenlight

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.browser.customtabs.CustomTabsSession
import androidx.core.net.toUri
import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Web pages outside Ovenlight's apps (Tailscale's sign-in and Machines page, the support and
 * privacy pages) open in a Custom Tab, never a WebView, since Google refuses sign-in in an
 * embedded one. The browser is chosen once and kept, so the sign-in carries over to the
 * approval; where no browser offers Custom Tabs, pages open in one browser through ACTION_VIEW.
 */
object CustomTabs {
    /** What [open] did: [KeptAlive] when the tab went with Ovenlight's session, which keeps Ovenlight running behind it. */
    enum class Opened { Failed, Shown, KeptAlive }

    private var chosen: String? = null

    /** The browser [connect] bound to, how, and the session it gave, once it answers. */
    private var connected: String? = null
    private var connection: CustomTabsServiceConnection? = null
    private val session = MutableStateFlow<CustomTabsSession?>(null)

    /**
     * Connects to the browser ahead of a sign-in or approval. A tab opened with the session it
     * gives (which [open] uses for those pages alone) keeps Ovenlight running while the tab is in
     * front (see [TabKeepAlive]). Without it Android freezes Ovenlight about a minute after the
     * tab covers it, and the node can't see the phone connect until the tab closes.
     */
    fun connect(context: Context) {
        val browser = browser(context) ?: return
        if (connected == browser || CustomTabsClient.getPackageName(context, listOf(browser), true) != browser) return
        disconnect(context)
        val app = context.applicationContext
        val connection = object : CustomTabsServiceConnection() {
            override fun onCustomTabsServiceConnected(name: ComponentName, client: CustomTabsClient) {
                session.value = client.newSession(null)
            }

            override fun onServiceDisconnected(name: ComponentName) {
                session.value = null
            }

            // The browser was updated or force-stopped: Ovenlight connects again as it comes to the front.
            override fun onBindingDied(name: ComponentName) = disconnect(app)
        }
        if (systemCall("connect to $browser", false) { CustomTabsClient.bindCustomTabsService(app, browser, connection) }) {
            connected = browser
            this.connection = connection
        }
    }

    /**
     * Lets the browser go once the sign-in is over or the node stops, so a binding that lives
     * with the process can't start the browser again after Android ends it. A tab still open
     * keeps its keep-alive, which the browser holds for the session.
     */
    fun disconnect(context: Context) {
        connection?.let { systemCall("disconnect from $connected", Unit) { context.applicationContext.unbindService(it) } }
        connected = null
        connection = null
        session.value = null
    }

    /**
     * Waits for the browser [connect] just bound to, up to [wait], to give its session: a cold
     * browser takes a second or so, and a page the node has sooner, as at Connect my computer's
     * tap, would open without the keep-alive. At once when it has answered or nothing is bound.
     */
    suspend fun awaitSession(wait: Duration = 3.seconds) {
        if (connected == null) return
        withTimeoutOrNull(wait) { session.first { it != null } }
    }

    /**
     * Opens [url], [Opened.Failed] when nothing on the phone can show it. Ovenlight's own tab is an
     * excursion (see AppLifecycle), which opening one begins, so a sign-in or a page read in it
     * finds everything as it left it. Only the sign-in and Machines pages, [keepAlive], go with
     * Ovenlight's session: any other page would get Ovenlight as its referrer, and keep
     * Ovenlight running behind someone else's site. Every other tab is ephemeral where the
     * browser offers it (asked on each open, so an updated browser counts), so a site a page
     * opens, or a redirect from it, never finds the browser signed in to Tailscale. Those open
     * in a task of their own, as other apps do, never under Ovenlight's card; the sign-in's stay
     * in Ovenlight's task, which singleTask's return closes.
     */
    fun open(context: Context, url: URI, lifecycle: AppLifecycle, keepAlive: Boolean = false): Opened {
        val uri = url.toString().toUri()
        val browser = browser(context)
        // With no browser to name, Android would hand Ovenlight's own App Link back to Ovenlight.
        if (browser == null && NavigationPolicy.isOvenlightLink(url)) return Opened.Failed
        val tabs = browser != null && CustomTabsClient.getPackageName(context, listOf(browser), true) == browser
        var kept: CustomTabsSession? = null
        val intent = if (tabs) {
            kept = session.value?.takeIf { keepAlive && connected == browser }
            val ephemeral = !keepAlive && CustomTabsClient.isEphemeralBrowsingSupported(context, browser)
            CustomTabsIntent.Builder(kept).setShowTitle(true).setShareState(CustomTabsIntent.SHARE_STATE_OFF).setEphemeralBrowsingEnabled(ephemeral)
                .build().intent.setData(uri).apply {
                    if (kept != null) putExtra(EXTRA_KEEP_ALIVE, Intent(context, TabKeepAlive::class.java))
                }
        } else {
            Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        }
        browser?.let(intent::setPackage)
        if (!keepAlive) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (context.startOrFalse(intent)) {
            lifecycle.beginExcursion()
            return if (kept != null) Opened.KeptAlive else Opened.Shown
        }
        chosen = null
        return Opened.Failed
    }

    /** The browser pages open in: the default one if it offers Custom Tabs, else any that does, else the default. */
    private fun browser(context: Context): String? {
        chosen?.let { if (installed(context, it)) return it }
        val pick = CustomTabsClient.getPackageName(context, null) ?: defaultBrowser(context)
        chosen = pick
        return pick
    }

    private fun defaultBrowser(context: Context): String? {
        val view = Intent(Intent.ACTION_VIEW, "https://ovenlight.app/".toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        val match = context.packageManager.resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        // "android" is the chooser: no default is set, so take the first browser there is.
        return match?.takeIf { it != "android" }
            ?: context.packageManager.queryIntentActivities(view, 0).firstOrNull()?.activityInfo?.packageName
    }

    private fun installed(context: Context, packageName: String): Boolean =
        runCatching { context.packageManager.getPackageInfo(packageName, 0) }.isSuccess

    /** Chrome's: the service its tab binds while in front. androidx.browser has no builder for it. */
    private const val EXTRA_KEEP_ALIVE = "android.support.customtabs.extra.KEEP_ALIVE"
}

/**
 * Bound by the browser while Ovenlight's tab is in front, which makes Ovenlight's process count
 * as visible, so Android doesn't freeze it: the node goes on learning where the sign-in got, and
 * Ovenlight comes back over the tab once the phone is connected. It does nothing else.
 */
class TabKeepAlive : Service() {
    override fun onBind(intent: Intent) = Binder()
}

/**
 * A call that hands a page's address to the system: starting an activity, or asking which
 * ones take an intent. Any of them throws for an intent too big for a binder transaction
 * (TransactionTooLargeException, wrapped in a RuntimeException), as well as for no app or an
 * app closed to others, so each goes through here and comes back [fallback] instead.
 */
internal inline fun <T> systemCall(what: String, fallback: T, call: () -> T): T = try {
    call()
} catch (e: RuntimeException) {
    OvenlightLog.i("couldn't $what: ${e.javaClass.simpleName}")
    fallback
}

/** Starts another app's screen; false when nothing takes it (see [systemCall]). */
internal fun Context.startOrFalse(intent: Intent): Boolean = systemCall("start ${intent.action}", false) { startActivity(intent); true }

/** The activity under a context: a page's context holds it while the page is on screen. */
internal tailrec fun Context.componentActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.componentActivity()
    else -> null
}
