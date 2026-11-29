package com.snowyghost.ovenlight

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.net.URI
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** A request a copy answers: the page's own, as WebView hands it over, or a download's refetch. */
data class CopyRequest(
    val method: String,
    /** As WebView hands it over, which java.net.URI may refuse (see [KeepWarm.address]). */
    val url: String,
    /** Names as sent; the responder reads them without regard to case. */
    val headers: Map<String, String> = emptyMap(),
    /** The page itself loads: a navigation, not a script, which must see its write fail. */
    val mainFrame: Boolean = false,
) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

class CopyReply(val status: Int, val headers: List<Pair<String, String>>, val body: ByteArray) {
    fun header(name: String): String? = headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
}

/**
 * What a copy answers. Reads come from the copy. A script's write or a WebSocket gets a 503
 * that says the app is a copy, and a form's write a 204, which leaves the page as it was.
 * `whoami` answers as the connector did, with when the copy was made. Anything not in the
 * copy gets a 404, a short page for a navigation. A held redirect a page goes to is a page
 * that goes on with `location.replace`, since WebView takes no 3xx from Ovenlight, and one a
 * script asks for is followed inside the copy. Every answer says `no-store`, so nothing from
 * a copy stays in WebView's cache for the live app.
 */
class CopyResponder(
    val host: String,
    private val appName: String,
    /** The start page's request target, which the copy always holds. */
    private val start: String,
    val copy: CopyStore.Copy,
) {
    /** The `Ovenlight-Copy` header on every answer: when the copy was made. */
    val made: String = CopyManifest.formatDate(copy.manifest.made)

    fun reply(request: CopyRequest): CopyReply {
        // WebView sends no Sec-Fetch-Mode, so a frame's navigation is answered as a script's request.
        val navigation = request.mainFrame
        if (request.method != "GET" && request.method != "HEAD") {
            return if (navigation) notSaved() else readOnly()
        }
        if (request.header("Upgrade") != null) return json(503, "unavailable", "This is a copy of $appName, and a copy can’t keep a connection open.")
        val reply = read(KeepWarm.address(request.url)?.target ?: return notInCopy(navigation), navigation)
        return if (request.method == "HEAD") CopyReply(reply.status, reply.headers, ByteArray(0)) else reply
    }

    private fun read(target: String, navigation: Boolean): CopyReply {
        // By its path, as the connector answers it.
        if (target.substringBefore('?') == "/__ovenlight/whoami") {
            val whoami = JsonObject((copy.whoami + ("copy" to JsonObject(mapOf("at" to JsonPrimitive(made))))).toSortedMap())
            return CopyReply(200, common("application/json"), whoami.toString().toByteArray())
        }
        if (target.startsWith("/__ovenlight/")) return json(404, "not_found", "404 page not found")
        var path = target
        repeat(MAX_HOPS + 1) {
            val entry = copy.manifest.entry(path)
            val body = entry?.let(copy::body) ?: return notInCopy(navigation)
            if (entry.status !in 300..399) {
                val headers = entry.headers.entries.sortedBy { it.key }.map { it.key to it.value } + listOf("Cache-Control" to "no-store", "Ovenlight-Copy" to made)
                return CopyReply(entry.status, headers, body)
            }
            val location = entry.headers.entries.firstOrNull { it.key.equals("Location", ignoreCase = true) }?.value ?: return notInCopy(navigation)
            // The page goes on to where the redirect went, leaving no history entry for this path.
            if (navigation) return replacingPage(location)
            // Against the path alone: a query a copy names may hold what java.net.URI refuses.
            path = runCatching { URI("https://$host${path.substringBefore('?')}").resolve(location) }.getOrNull()
                ?.let { KeepWarm.address(it.toString()) }
                ?.takeIf { CopyServer.ownAddress(it, host) }
                ?.target ?: return notInCopy(navigation)
        }
        return notInCopy(navigation)
    }

    /** A script's write: a 503 that says why, as the connector words its errors. */
    fun readOnly(): CopyReply = json(503, "read_only", "This is a saved copy of $appName, which doesn’t save changes. Make them once $appName is live again.")

    private fun notInCopy(navigation: Boolean) = if (navigation) notInCopyPage() else json(404, "not_in_copy", "This isn’t in the copy of $appName.")

    private fun common(type: String, code: String? = null): List<Pair<String, String>> =
        listOfNotNull("Content-Type" to type, "Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff", "Ovenlight-Copy" to made, code?.let { ConnectorError.header to it })

    private fun json(status: Int, code: String, message: String): CopyReply {
        val body = JsonObject(sortedMapOf("code" to JsonPrimitive(code), "error" to JsonPrimitive(message)))
        return CopyReply(status, common("application/json", code), body.toString().toByteArray())
    }

    private fun replacingPage(location: String): CopyReply {
        val target = JsonPrimitive(location).toString().replace("<", "\\u003c")
        val page = "<!doctype html><meta charset=\"utf-8\"><script>location.replace($target)</script>"
        return CopyReply(200, common("text/html; charset=utf-8"), page.toByteArray())
    }

    /** A short page in the copy's own words, for a navigation to a page it doesn't hold. */
    private fun notInCopyPage(): CopyReply {
        val text = escaped("This page of $appName wasn’t saved on this phone. It opens once $appName is live again.")
        val page = """
            <!doctype html>
            <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
            <meta name="color-scheme" content="light dark"><title>Not in the copy</title>
            <style>body{font:16px system-ui,sans-serif;margin:0;min-height:100vh;display:grid;place-items:center;text-align:center;padding:0 24px}
            h1{font-size:22px;margin:0 0 8px}p{margin:0 0 20px;color:GrayText}a{color:LinkText}</style></head>
            <body><main><h1>Not in the copy</h1><p>$text</p>
            <a href="${escaped(start)}">Go to the start page</a></main></body></html>
        """.trimIndent()
        return CopyReply(404, common("text/html; charset=utf-8", "not_in_copy"), page.toByteArray())
    }

    /**
     * A change sent by a navigation, as a plain form sends one: no page, so the person stays
     * on theirs with what they typed, nothing waits in history to be sent again, and the
     * copy's label says it wasn't saved.
     */
    private fun notSaved(): CopyReply = CopyReply(204, listOf("Cache-Control" to "no-store", "Ovenlight-Copy" to made, ConnectorError.header to "read_only"), ByteArray(0))

    companion object {
        /** Redirects a script's request follows inside the copy, as many as a fetch would take of a few. */
        const val MAX_HOPS = 5

        fun escaped(text: String): String =
            text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    }
}

/**
 * One app's copy, answered inside its own web view from `shouldInterceptRequest` at the app's
 * own address, so the page finds its storage there. It answers only `https://<host>` on 443;
 * whatever it doesn't (another host or port, a WebSocket) goes to the proxy, which refuses
 * it while the page's route is cleared (see AppPage). As the copy gives way to the live app it
 * is [leaving]: a page gets an empty one, and anything else the refusal a script's write gets,
 * with no "Not saved".
 */
class CopyServer(val responder: CopyResponder, private val refused: () -> Unit = {}) {
    @Volatile
    var leaving = false

    /** Whether the copy answers [address]. */
    fun serves(address: KeepWarm.Address): Boolean = ownAddress(address, responder.host)

    fun answer(request: CopyRequest): CopyReply? {
        if (!serves(KeepWarm.address(request.url) ?: return null)) return null
        if (leaving) return if (request.mainFrame) emptyPage() else responder.readOnly()
        return responder.reply(request).also { if (it.header(ConnectorError.header) == "read_only") refused() }
    }

    /** WebView's request, answered from the copy, or null for one it doesn't serve. */
    fun answer(request: WebResourceRequest): WebResourceResponse? =
        answer(CopyRequest(request.method, request.url.toString(), request.requestHeaders.orEmpty(), request.isForMainFrame))?.let(::response)

    /** A download's refetch, answered from the copy, as the page would have had it. */
    val downloads = Interceptor { chain ->
        val request = chain.request()
        val reply = answer(CopyRequest(request.method, request.url.toString(), request.headers.toMap()))
            ?: CopyReply(503, emptyList(), ByteArray(0))
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(reply.status).message(reason(reply.status))
            .apply { reply.headers.forEach { (name, value) -> addHeader(name, value) } }
            .body(reply.body.toResponseBody(reply.header("Content-Type")?.toMediaTypeOrNull())).build()
    }

    companion object {
        /** Whether [address] is the app's own: [host], on 443, over https. */
        fun ownAddress(address: KeepWarm.Address, host: String) =
            address.scheme == "https" && Discovery.normalizedHost(address.host) == host && address.port in setOf(-1, 443)

        /**
         * An empty page, which sends nothing: the one a page gives way to (AppPage.clearPage). It
         * takes the phone's appearance, so its canvas is never white in dark mode.
         */
        fun emptyPage() = CopyReply(200, listOf("Content-Type" to "text/html", "Cache-Control" to "no-store"), """<meta name="color-scheme" content="light dark">""".toByteArray())

        /** [reply] as WebView takes it. */
        fun response(reply: CopyReply): WebResourceResponse {
            val type = reply.header("Content-Type")
            val kept = reply.headers.filterNot { it.first.equals("Content-Type", ignoreCase = true) }.toMap()
            return WebResourceResponse(type?.substringBefore(';')?.trim()?.ifEmpty { null }, charset(type), reply.status, reason(reply.status), kept, reply.body.inputStream())
        }

        private fun charset(type: String?): String? = type?.split(';')?.drop(1)?.map { it.trim() }
            ?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }?.substringAfter('=')?.trim('"')

        /** WebView needs a reason phrase; the copy keeps only the status. */
        private fun reason(status: Int): String = when (status) {
            200 -> "OK"
            201 -> "Created"
            202 -> "Accepted"
            203 -> "Non-Authoritative Information"
            204 -> "No Content"
            206 -> "Partial Content"
            404 -> "Not Found"
            503 -> "Service Unavailable"
            else -> "Status $status"
        }
    }
}
