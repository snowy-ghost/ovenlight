package com.snowyghost.ovenlight

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.snowyghost.ovenlight.core.Core
import com.snowyghost.ovenlight.core.Platform
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.net.NetworkInterface
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * The proxy's credential, for the proxy's own CONNECT challenge (OkHttp's preemptive one
 * included) and nothing else. OkHttp also asks a proxy authenticator about a 407 that the origin
 * sends inside the tunnel, and answering that would hand the secret to whatever server the
 * route reaches. A CONNECT that already carried it was refused, so it isn't sent again.
 */
class ProxyAuth(private val routeKey: String, private val secret: String) : Authenticator {
    override fun authenticate(route: Route?, response: Response): Request? {
        val request = response.request
        if (request.method != "CONNECT" || request.header("Proxy-Authorization") != null) return null
        return request.newBuilder().header("Proxy-Authorization", Credentials.basic(routeKey, secret)).build()
    }
}

/**
 * The Go core's Android side: it starts the core and its local proxy on first use (WebView's
 * proxy override, a node, a fetch), answers its questions about the phone's network, and tells
 * it when the default network changes.
 */
object TailnetCore : Platform, TailnetClients {
    private class Listener(val address: String, val secret: String, val realm: String)

    private val started = lazy {
        Core.init(this, BuildConfig.DEBUG)
        coreStarted = true
        Listener(Core.proxyAddress(), Core.proxySecret(), Core.proxyRealm()).also { reportNetwork() }
    }
    private val listener by started

    /** Set as Core.init returns, before the lazy stores its value, so the report its start queues isn't dropped. */
    @Volatile private var coreStarted = false

    /** "127.0.0.1:<port>", for the WebView proxy override and OkHttp. */
    val proxyAddress: String get() = listener.address
    val proxySecret: String get() = listener.secret
    val proxyRealm: String get() = listener.realm

    private lateinit var connectivity: ConnectivityManager

    private val mutableOnline = MutableStateFlow(true)

    /** The phone has a default network that offers the internet, as iOS's satisfied path: not in airplane mode or with no signal. */
    val online: StateFlow<Boolean> = mutableOnline

    /** For tests: as if the phone's network said so, until it next reports. Debug builds only: a release does nothing. */
    internal fun pretend(online: Boolean) {
        if (BuildConfig.DEBUG) mutableOnline.value = online
    }

    /** Watches the phone's network; the core itself waits for its first use. */
    fun start(context: Context) {
        connectivity = context.getSystemService(ConnectivityManager::class.java)
        mutableOnline.value = hasInternet(connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities))
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                mutableOnline.value = hasInternet(capabilities)
            }
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = reports.execute { report(properties) }
            // Only when no network takes over: a new default arrives with its own capabilities.
            override fun onLost(network: Network) {
                mutableOnline.value = false
                reports.execute { report(null) }
            }
        })
    }

    private fun hasInternet(capabilities: NetworkCapabilities?): Boolean =
        capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

    /**
     * Reports the current default network, as Ovenlight comes to the foreground, on the same
     * thread as the network callback's own reports, so they arrive in order.
     */
    fun reportNetwork() {
        reports.execute { report(connectivity.activeNetwork?.let(connectivity::getLinkProperties)) }
    }

    private val reports = Executors.newSingleThreadExecutor()

    /** Only to a core that has started, whose start reports the network then. */
    private fun report(properties: LinkProperties?) {
        if (!coreStarted) return
        if (properties == null) return Core.networkChanged("", "", "")
        // A directly connected default route, as cellular often has, reports 0.0.0.0 or :: as
        // its gateway, which the port mapper would then probe: only a real next hop counts.
        val defaults = properties.routes.filter { it.isDefaultRoute && it.hasGateway() }
        val gateway = (defaults.firstOrNull { it.gateway is Inet4Address } ?: defaults.firstOrNull())?.gateway
        Core.networkChanged(properties.interfaceName.orEmpty(), gateway?.hostAddress.orEmpty(), nat64Prefix(properties))
    }

    /** The network's own NAT64 prefix, as "2001:db8:64::/96", which Android reports from API 30. */
    internal fun nat64Prefix(properties: LinkProperties): String =
        if (Build.VERSION.SDK_INT >= 30) properties.nat64Prefix?.toString().orEmpty() else ""

    /**
     * Never throws: Go calls it on its own threads, where gobind leaves an exception pending
     * rather than raising it. An interface that goes away while it's read, as during a Wi-Fi
     * drop, is skipped.
     */
    override fun interfacesJSON(): String {
        val list = JSONArray()
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (_: Exception) {
            return "[]"
        }
        for (ni in interfaces) {
            try {
                val addrs = JSONArray()
                for (a in ni.interfaceAddresses) {
                    val ip = a.address?.hostAddress ?: continue
                    addrs.put(JSONObject().put("ip", ip).put("prefixLen", a.networkPrefixLength.toInt()))
                }
                list.put(
                    JSONObject()
                        .put("name", ni.name)
                        .put("index", ni.index)
                        .put("mtu", ni.mtu)
                        .put("up", ni.isUp)
                        .put("loopback", ni.isLoopback)
                        .put("pointToPoint", ni.isPointToPoint)
                        .put("multicast", ni.supportsMulticast())
                        .put("addrs", addrs),
                )
            } catch (_: Exception) {
                continue
            }
        }
        return list.toString()
    }

    override fun newNode(id: String, directory: File, hostName: String, controlURL: String, authKey: String): TailnetNode {
        started.value // The core starts with its first node.
        val node = Core.newNode(id, directory.path, hostName, controlURL, authKey)
        return object : TailnetNode {
            override fun start() = node.start()
            override fun waitUp(timeoutMillis: Long) = node.waitUp(timeoutMillis)
            override fun statusJSON(): String = node.statusJSON()
            override fun loginInteractive() = node.loginInteractive()
            override fun logout() = node.logout()
            override fun close() = node.close()
        }
    }

    override fun forget(membershipID: String) = clearRoute("node-$membershipID")

    /** Where the app pages' calls go, on the main thread (see [called]); the pool sets it at launch. */
    @Volatile var calls: ((routeKey: String, host: String, reached: Boolean) -> Unit)? = null

    /** Whether an app page's call by [routeKey] reached [host], as the proxy saw it: on the proxy's own thread, so it only hands it on. */
    override fun called(routeKey: String, host: String, reached: Boolean) {
        val calls = calls ?: return
        main.post { calls(routeKey, host, reached) }
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** A core that hasn't started has no routes to clear. */
    fun clearRoute(routeKey: String) {
        if (coreStarted) Core.clearRoute(routeKey)
    }

    /**
     * Fetches through the proxy with [routeKey], answering its challenge up front. Null when
     * nothing answered; any HTTP answer, an error page included, is a response. A body past
     * the cap is no answer either, since every fetch here is a small page, manifest, API answer or
     * feedback screenshot.
     */
    override fun session(routeKey: String, timeoutMillis: Long, totalMillis: Long): Send = session(client(routeKey), timeoutMillis, totalMillis)

    /**
     * The connector may take half a minute to make a copy, and a body runs to 8 MiB. Copy calls
     * have their own dispatcher: OkHttp runs 5 calls at once per host, and a fetch's 4 bodies at
     * once (each held until it's read whole) would leave the app's admin calls, feedback and
     * probes one between them.
     */
    override fun copySession(routeKey: String): Send = session(client(routeKey).dispatcher(copies), 45_000, 120_000)

    private val copies = Dispatcher()

    private fun session(builder: OkHttpClient.Builder, timeoutMillis: Long, totalMillis: Long): Send {
        val client = builder
            .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .callTimeout(totalMillis, TimeUnit.MILLISECONDS)
            // Not even on a pooled connection that died: a change (an admin DELETE, say) may have
            // arrived. Callers that may ask again do (AdminClient's GETs, the claim, the polls).
            .retryOnConnectionFailure(false)
            .build()
        return { request -> client.fetch(request) }
    }

    /**
     * A client through the proxy with [routeKey], which answers its challenge up front. Every
     * OkHttp client through the proxy is made here, so only [ProxyAuth] ever sends the secret.
     */
    fun client(routeKey: String): OkHttpClient.Builder = http.newBuilder()
        .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyAddress.substringAfterLast(':').toInt())))
        .proxyAuthenticator(ProxyAuth(routeKey, proxySecret))

    // Redirects are followed, as iOS's sessions follow them (an app's start page that sends
    // `/` to `/login` still names the app), but never from https to http.
    // Idle connections go after 90 s, before the connector closes them at 2 minutes: a pooled
    // GET on a closed one fails at once, as retries are off.
    private val http = OkHttpClient.Builder().cache(null).followSslRedirects(false)
        .connectionPool(ConnectionPool(5, 90, TimeUnit.SECONDS)).build()
    /**
     * Above the connector's 5 MiB for a feedback screenshot, the largest answer Ovenlight reads
     * but a Keep Warm copy's, whose requests name their own ([CopyFetcher.Cap]).
     */
    internal const val MAX_BODY = 6L shl 20

    /**
     * The response with its whole body, or null, as for no answer at all, when the body broke
     * off or ran past [cap]: a claim must never read as answered with nothing.
     */
    internal fun answer(response: Response, cap: Long = MAX_BODY): FetchResponse? = response.use {
        try {
            val source = it.body.source()
            if (source.request(cap + 1)) null else FetchResponse(it.code, source.buffer.readByteArray(), it.headers.toMap())
        } catch (_: IOException) {
            null
        }
    }

    /** Only debug builds get lines, with sign-in links and keys already removed. */
    override fun log(line: String) {
        Log.d("OvenlightCore", line)
    }
}

/** Sends [request], reading at most its [CopyFetcher.Cap], else [TailnetCore.MAX_BODY], as [TailnetCore.answer] does. */
internal suspend fun OkHttpClient.fetch(request: Request): FetchResponse? = suspendCancellableCoroutine { done ->
    val call = newCall(request)
    done.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (done.isActive) done.resume(null)
        }

        override fun onResponse(call: Call, response: Response) {
            val answer = TailnetCore.answer(response, request.tag(CopyFetcher.Cap::class.java)?.bytes ?: TailnetCore.MAX_BODY)
            if (done.isActive) done.resume(answer)
        }
    })
}
