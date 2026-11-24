package com.snowyghost.ovenlight

import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Where an app takes a share: its web manifest's `share_target`, from its connector's
 * ovenlight.json or, without a connector, from the manifest itself.
 */
@Serializable
data class ShareTarget(
    /** A path on the app's own origin. */
    val action: String,
    val method: String,
    val enctype: String,
    val params: Params,
) {
    @Serializable
    data class Params(val title: String? = null, val text: String? = null, val url: String? = null) {
        val isEmpty: Boolean get() = listOf(title, text, url).all { it.isNullOrEmpty() }
    }

    /** What sending an item comes to. */
    sealed interface Send {
        data class Request(val request: ShareRequest) : Send
        data object TooLong : Send
        data object Unusable : Send
    }

    /** Its characters, which [OvenlightManifest.parse] holds to [maxSaved]. */
    val size: Int get() = action.length + method.length + enctype.length + listOf(params.title, params.text, params.url).sumOf { it?.length ?: 0 }

    /** Text and links, as a GET or an urlencoded POST, to the app's own origin. This comes from the app's manifest as saved, so nothing it says is taken on trust. */
    fun canSend(app: WebApp): Boolean = page(app) != null

    /** The app's page the action names, for a target [canSend] takes. */
    private fun page(app: WebApp): String? =
        if ((method == "GET" || method == "POST") && enctype == urlencoded && !params.isEmpty) Router.page(action, app) else null

    /** The form an item makes: only declared params, none empty. A URL with no param of its own goes at the end of the text. */
    fun fields(item: ShareItem): List<Pair<String, String>> {
        var text = item.text
        if (params.url.isNullOrEmpty() && item.url.isNotEmpty()) {
            text = if (text.isEmpty()) item.url else "$text ${item.url}"
        }
        return listOf(params.title to item.title, params.text to text, params.url to item.url).mapNotNull { (name, value) ->
            if (name.isNullOrEmpty() || value.isEmpty()) null else name to value
        }
    }

    /** Whether the app gets the item's text or link. A title is only their label, so an app it alone reaches isn't offered. */
    fun takes(item: ShareItem) = fields(ShareItem(text = item.text, url = item.url)).isNotEmpty()

    /** The request that sends [item]: a GET with the form in its query, or a POST with it as its body. */
    fun send(item: ShareItem, app: WebApp): Send {
        val form = fields(item)
        // A fragment never reaches the app, and a query added after one wouldn't either.
        val page = page(app)?.let(AppPage::withoutFragment)
        if (page == null || form.isEmpty()) return Send.Unusable
        val encoded = form.joinToString("&") { (name, value) -> "${formEncoded(name)}=${formEncoded(value)}" }
        if (method == "POST") {
            val body = encoded.encodeToByteArray()
            if (body.size > maxBody) return Send.TooLong
            return Send.Request(ShareRequest(page, body))
        }
        // After any query the action has of its own.
        val separator = if (uri(page)?.rawQuery == null) "?" else "&"
        val full = page + separator + encoded
        if (full.encodeToByteArray().size > maxURL) return Send.TooLong
        return Send.Request(ShareRequest(full, null, mapOf(header to "1")))
    }

    companion object {
        const val urlencoded = "application/x-www-form-urlencoded"
        const val maxURL = 8 * 1024
        const val maxBody = 64 * 1024

        /** The longest share target a connector's ovenlight.json saves, as a manifest's links are held to 2 KB ([resolving]). */
        const val maxSaved = 2 * 1024

        /**
         * Tells the app's connector this request is a share, so it keeps no copy of the answer and
         * no record of the address (the connector's `shareHeader`). `WebView.postUrl` takes no
         * headers, so only a GET says it; the connector never records a POST anyway.
         */
        const val header = "Ovenlight-Share"

        /**
         * The manifest's `share_target`, as the connector reads it (`webManifest.shareTarget`):
         * null for a field that's there with another type, or an action off the manifest's
         * origin. Keys go by their case, and spaces around the action aren't part of it, as a
         * browser reads it. Which methods and params a phone can send is [canSend]'s to say.
         */
        fun fromManifest(json: JsonObject, manifestURL: URI): ShareTarget? {
            val declared = json["params"].takeUnless { it is JsonNull } ?: JsonObject(emptyMap())
            if (declared !is JsonObject) return null
            if (!json.allStrings("action", "method", "enctype") || !declared.allStrings("title", "text", "url")) return null
            val params = Params(declared.string("title"), declared.string("text"), declared.string("url"))
            val method = (json.string("method") ?: "GET").uppercase(Locale.ROOT)
            val enctype = (json.string("enctype") ?: urlencoded).lowercase(Locale.ROOT)
            val action = json.string("action")?.trim { it <= ' ' }?.takeIf { it.isNotEmpty() } ?: return null
            val url = manifestURL.resolving(action)?.takeIf { NavigationPolicy.isAppOrigin(it, manifestURL) } ?: return null
            val path = url.rawPath.orEmpty() + (url.rawQuery?.let { "?$it" } ?: "")
            return ShareTarget(path, method, enctype, params)
        }

        /** Each of [keys] is missing, null or a string. */
        private fun JsonObject.allStrings(vararg keys: String): Boolean =
            keys.all { key -> this[key].let { it == null || it is JsonNull || (it is JsonPrimitive && it.isString) } }

        /** application/x-www-form-urlencoded, as a browser submits a form. */
        private fun formEncoded(value: String): String = URLEncoder.encode(value, "UTF-8")
    }
}

/** A share on its way to a page: a GET's [url] with [headers], or a POST's [body] (`WebView.postUrl`). */
class ShareRequest(val url: String, val body: ByteArray? = null, val headers: Map<String, String> = emptyMap())

/** The words a share's picker and its failures use. */
object ShareCopy {
    const val empty = "None of your apps accepts this yet."
    const val ownGroup = "Your computers"
    const val sharedGroup = "Shared with you"
    const val dontSend = "Don’t send"
    const val send = "Send"
    const val cantTake = "Ovenlight couldn’t receive this. Try sharing it again."
    const val notFiles = "Ovenlight accepts links and text, not files."
    const val noLinkOrText = "Ovenlight found no link or text in this share."

    fun tooLong(app: String) = "This is too long for $app."

    fun whose(app: WebApp) = if (app.isShared) "${owner(app)}’s computer" else "Your computer"

    // With no sharer's name the confirmation has words of its own, since "Its owner" starts a sentence.
    fun confirmTitle(app: WebApp) = "Send to ${app.sharedBy ?: "its owner"}’s computer?"

    fun confirmMessage(app: WebApp) =
        app.sharedBy?.let { "$it runs ${app.name} and can read what you send." } ?: "The person who runs ${app.name} can read what you send."

    /** A send that found [app]'s computer out of reach, or the phone with no network ([TailnetCore.online]). */
    fun cantReach(app: WebApp, phoneOffline: Boolean = false) =
        if (phoneOffline) {
            "This phone is offline, so nothing was sent. Share it again once it’s back online."
        } else {
            "${whose(app)} can’t be reached, so nothing was sent. Share it again when it’s back."
        }

    /** What a page's share that went no further says: before it went nothing was sent, and once it went the app may have it. */
    fun notSent(app: WebApp, started: Boolean, phoneOffline: Boolean) = if (started) noAnswer(app) else cantReach(app, phoneOffline)

    /** The share failed once its request had gone, so the app may have it. */
    fun noAnswer(app: WebApp) = "Ovenlight couldn’t tell whether ${app.name} got what you shared. Check ${app.name} before you share it again."

    private fun owner(app: WebApp) = app.sharedBy ?: "Its owner"
}

/** A row of the share picker: an app that takes this item, and whether its computer answers. */
data class ShareRow(val app: WebApp, val isUnreachable: Boolean)

/**
 * The picker's rows. Which apps it lists comes from each one's saved target; a starter copy is
 * not the live app, and its claim is still waiting, so it takes nothing.
 */
class ShareRows(apps: List<WebApp>, item: ShareItem, unreachable: Set<UUID>) {
    val own: List<ShareRow>
    val shared: List<ShareRow>

    init {
        val rows = apps.filter { app ->
            !app.isStarter && app.shareTarget?.let { it.canSend(app) && it.takes(item) } == true
        }.map { ShareRow(it, it.id in unreachable) }
        own = rows.filter { !it.app.isShared }
        shared = rows.filter { it.app.isShared }
    }

    val isEmpty: Boolean get() = own.isEmpty() && shared.isEmpty()
}
