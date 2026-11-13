package com.snowyghost.ovenlight

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.webkit.ProfileStore
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewMediaIntegrityApiStatusConfig
import androidx.webkit.WebViewOutcomeReceiver
import androidx.webkit.WebViewStartUpConfig
import androidx.webkit.WebViewStartUpResult
import androidx.webkit.WebViewStartupException
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * Starts WebView behind the lock and readies it for apps, once Ovenlight's screen or work that
 * needs WebView asks: a process Android starts for a push alone loads none. Nothing else touches WebView
 * before startUpWebView's callback, where the requirement check, the queued profile
 * deletions and the proxy override run, and no WebView is made until the override's own
 * callback has run.
 */
@SuppressLint("RequiresFeature") // Ready, and every view, only once every required feature was found.
object WebViewSetup {
    sealed interface State {
        data object Starting : State
        /** This phone's WebView is too old ([version], when that's the reason) or lacks a feature Ovenlight needs. */
        data class NeedsUpdate(val webViewPackage: String, val version: String? = null) : State
        data object Ready : State
    }

    /** The first WebView to pass the safe area to every page, not only to one it takes for full screen. */
    const val MINIMUM_MAJOR_VERSION = 144
    val requiredFeatures = listOf(
        WebViewFeature.PROXY_OVERRIDE,
        WebViewFeature.MULTI_PROFILE,
        WebViewFeature.DELETE_BROWSING_DATA,
        WebViewFeature.DOCUMENT_START_SCRIPT,
        // The page bridge's channel (PageBridge.kt).
        WebViewFeature.POST_WEB_MESSAGE,
        WebViewFeature.CREATE_WEB_MESSAGE_CHANNEL,
        WebViewFeature.WEB_MESSAGE_PORT_POST_MESSAGE,
        WebViewFeature.WEB_MESSAGE_PORT_SET_MESSAGE_CALLBACK,
        WebViewFeature.WEB_MESSAGE_PORT_CLOSE,
        WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER,
        // Media integrity off (configure).
        WebViewFeature.WEBVIEW_MEDIA_INTEGRITY_API_STATUS,
        // The client hints' model and Android version (configure).
        WebViewFeature.USER_AGENT_METADATA,
    )
    private const val DEFAULT_WEBVIEW_PACKAGE = "com.google.android.webview"

    private val mutableState = MutableStateFlow<State>(State.Starting)
    val state: StateFlow<State> = mutableState

    /** Start found no WebView, so none is loaded, and Android won't restart Ovenlight once one is there. */
    private var missing = false

    @Volatile private var started = false

    /** Starts WebView, once: for Ovenlight's screen. Main thread only. */
    fun start(context: Context) {
        if (started) return
        started = true
        startUp(context.applicationContext)
    }

    /**
     * Waits for the start under way: false when there's none, as in a process Android started
     * for a push alone (its queued profile deletions run at the start), or when WebView can't run
     * Ovenlight's pages.
     */
    suspend fun ready(): Boolean = started && state.first { it != State.Starting } == State.Ready

    private fun startUp(context: Context) {
        // No WebView at all (disabled, or none installed): starting one throws on the start-up
        // thread, past onError, so go straight to asking for it.
        missing = WebViewCompat.getCurrentWebViewPackage(context) == null
        if (missing) return afterStartUp(context)
        val main = ContextCompat.getMainExecutor(context)
        // Its thread ends with the start-up: shutdown lets the work under way finish.
        val background = Executors.newSingleThreadExecutor()
        val config = WebViewStartUpConfig.Builder(background).build()
        WebViewCompat.startUpWebView(context, config, object : WebViewOutcomeReceiver<WebViewStartUpResult, WebViewStartupException> {
            override fun onResult(result: WebViewStartUpResult) {
                background.shutdown()
                main.execute { afterStartUp(context) }
            }

            // A start-up that fails in the background leaves WebView to start on first use.
            override fun onError(error: WebViewStartupException) {
                background.shutdown()
                main.execute { afterStartUp(context) }
            }
        })
    }

    /** Starts as at launch once the WebView that was missing then has been enabled or installed. */
    fun startIfFound(context: Context) {
        if (missing && WebViewCompat.getCurrentWebViewPackage(context) != null) startUp(context)
    }

    private fun afterStartUp(context: Context) {
        val webView = WebViewCompat.getCurrentWebViewPackage(context)
        if (pretendingOld || !meetsRequirement(webView?.versionName) || !requiredFeatures.all(WebViewFeature::isFeatureSupported)) {
            // The version only when it's the reason: a new enough one may lack a feature.
            mutableState.value = State.NeedsUpdate(webView?.packageName ?: DEFAULT_WEBVIEW_PACKAGE, webView?.versionName?.takeUnless(::meetsRequirement))
            return
        }
        runQueued(context)
        // The default profile's too, which no app's view uses (configure covers theirs).
        ServiceWorkerController.getInstance().setServiceWorkerClient(NoServiceWorkers)
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        overrideProxy(context, "http://${TailnetCore.proxyAddress}") { if (!pretendingOld) mutableState.value = State.Ready }
    }

    /** What was queued while WebView wasn't started, before any profile loads. */
    fun runQueued(context: Context) {
        ProfileDeletions.run(context)
        ProfileCacheClears.run(context)
    }

    /** An app view's settings, set once, after its profile. */
    @SuppressLint("SetJavaScriptEnabled")
    fun configure(view: WebView) {
        // Before the view's first load: the profile's workers start only for its pages.
        WebViewCompat.getProfile(view).serviceWorkerController.setServiceWorkerClient(NoServiceWorkers)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // window.open and target=_blank navigate in place, with their real initiator.
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = false
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = WebViewPool.userAgentName(after = WebSettings.getDefaultUserAgent(view.context))
        }
        followTextSize(view)
        // Client hints say the same: no model and Android 10. Left alone, WebView gives an agent
        // that contains its default (Android 17's is already reduced) the phone's full metadata.
        WebSettingsCompat.setUserAgentMetadata(
            view.settings,
            UserAgentMetadata.Builder(WebSettingsCompat.getUserAgentMetadata(view.settings)).setModel("").setPlatformVersion("10.0.0").build(),
        )
        // WebView offers every frame an integrity check that Play services answers with
        // Ovenlight's identity: off, for every frame a page can make.
        WebSettingsCompat.setWebViewMediaIntegrityApiStatus(
            view.settings,
            WebViewMediaIntegrityApiStatusConfig.Builder(WebViewMediaIntegrityApiStatusConfig.WEBVIEW_MEDIA_INTEGRITY_API_DISABLED).build(),
        )
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(view.settings, false)
        }
    }

    /** A page's text follows the phone's font size, as Chrome's does: WebView alone keeps it at 100%. */
    fun followTextSize(view: WebView, fontScale: Float = view.resources.configuration.fontScale) {
        view.settings.textZoom = (fontScale * 100).roundToInt()
    }

    /**
     * Sends every request of every WebView to [proxy]: no implicit loopback or link-local
     * bypass and no direct rule, so a proxy that refuses or is gone means no load, never
     * a direct one.
     */
    fun overrideProxy(context: Context, proxy: String, done: () -> Unit) {
        val config = ProxyConfig.Builder().addProxyRule(proxy).removeImplicitRules().build()
        ProxyController.getInstance().setProxyOverride(config, ContextCompat.getMainExecutor(context), done)
    }

    private var pretendingOld = false

    /**
     * Debug builds show the update screen on request, before or after start-up has run, and
     * then make no web view.
     */
    fun pretendNeedsUpdate() {
        pretendingOld = true
        mutableState.value = State.NeedsUpdate(DEFAULT_WEBVIEW_PACKAGE)
    }

    fun meetsRequirement(versionName: String?): Boolean =
        (versionName?.substringBefore('.')?.toIntOrNull() ?: 0) >= MINIMUM_MAJOR_VERSION
}

/**
 * Apps get no service worker. page.js hides navigator.serviceWorker, but a page can still reach
 * it, and a worker's requests skip the view's own client, the copy server's included. So every
 * profile's workers get this client, which refuses each request: the script, its imports and
 * every fetch, even for a worker that registered before this client was set.
 */
object NoServiceWorkers : ServiceWorkerClient() {
    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArray(0).inputStream())
}

/**
 * Profiles whose app's data ended. A profile loaded in this process can't be deleted, so
 * its name is kept, synchronously, and the profile is deleted at the next launch before
 * any profile loads.
 */
@SuppressLint("RequiresFeature") // Runs only once the requirement check found MULTI_PROFILE.
object ProfileDeletions {
    private const val KEY = "pendingProfileDeletions"

    private fun preferences(context: Context) = context.getSharedPreferences("webview", Context.MODE_PRIVATE)

    fun enqueue(context: Context, profileName: String) {
        val pending = preferences(context).getStringSet(KEY, emptySet()).orEmpty()
        preferences(context).edit(commit = true) { putStringSet(KEY, pending + profileName) }
    }

    fun run(context: Context) {
        val pending = preferences(context).getStringSet(KEY, emptySet()).orEmpty()
        if (pending.isEmpty()) return
        val store = ProfileStore.getInstance()
        val existing = store.allProfileNames.toSet()
        val left = pending.filter { name -> name in existing && !runCatching { store.deleteProfile(name) }.getOrDefault(false) }
        preferences(context).edit(commit = true) { putStringSet(KEY, left.toSet()) }
    }
}

/**
 * Profiles whose HTTP cache goes before any of their pages loads again, as their host's app node
 * changed with WebView not started (WebProfiles.clearReplayed): kept synchronously, and cleared at
 * the next start, before any profile loads.
 */
@SuppressLint("RequiresFeature") // Runs only once the requirement check found MULTI_PROFILE.
object ProfileCacheClears {
    private const val KEY = "pendingCacheClears"

    private fun preferences(context: Context) = context.getSharedPreferences("webview", Context.MODE_PRIVATE)

    fun enqueue(context: Context, profileName: String) {
        val pending = preferences(context).getStringSet(KEY, emptySet()).orEmpty()
        preferences(context).edit(commit = true) { putStringSet(KEY, pending + profileName) }
    }

    fun run(context: Context) {
        val pending = preferences(context).getStringSet(KEY, emptySet()).orEmpty()
        if (pending.isEmpty()) return
        val store = ProfileStore.getInstance()
        for (name in pending) if (store.getProfile(name) != null) clear(context, name)
        preferences(context).edit(commit = true) { remove(KEY) }
    }

    /** A view in the profile clears that profile's cache, not another's. */
    fun clear(context: Context, profileName: String) {
        WebView(context).apply {
            WebViewCompat.setProfile(this, profileName)
            clearCache(true)
            destroy()
        }
    }
}

/**
 * The answer to a WebView's HTTP auth challenge. Only the proxy's own challenge, from
 * 127.0.0.1 with its realm, gets a credential, and only for a view in its app's own
 * profile, whose name is the app's data store ID. Every other challenge is canceled, so a
 * server's own 401 shows its page.
 */
object ProxyChallenge {
    data class Credential(val routeKey: String, val secret: String)

    fun answer(host: String?, realm: String?, viewProfile: String?, appDataStoreID: String, proxyRealm: String, secret: String): Credential? {
        if (host != "127.0.0.1" || realm != proxyRealm || appDataStoreID.isEmpty() || viewProfile != appDataStoreID) return null
        return Credential(routeKey(appDataStoreID), secret)
    }

    fun routeKey(appDataStoreID: String) = "app-$appDataStoreID"
}
