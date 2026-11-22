package com.snowyghost.ovenlight

import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * One web app the user can open. Each app gets its own WebView profile, so cookies,
 * localStorage and caches never leak between apps.
 */
@Serializable(with = WebApp.Serializer::class)
data class WebApp(
    val name: String,
    val startURL: URI,
    val themeColorHex: String? = null,
    /** Found on the tailnet through a connector's ovenlight.json, rather than added by URL. */
    val discovered: Boolean = false,
    /**
     * The person added it by its address, before or after discovery found it: it stays until
     * they remove it, even once its computer stops publishing it ([OwnerSharing.unpublished]).
     */
    val addedByAddress: Boolean = false,
    val id: UUID = UUID.randomUUID(),
    /** File name of the cached icon inside the icons directory, if one was fetched. */
    val iconFile: String? = null,
    val dataStoreID: UUID = UUID.randomUUID(),
    /**
     * The name the app's manifest gave it last, so a later rename in the manifest can replace it
     * without overwriting a name the user chose.
     */
    val manifestName: String? = null,
    /** The app's slug on its connector, from ovenlight.json or the invite. */
    val slug: String? = null,
    /**
     * Set for an app someone else shared: the guest membership whose node reaches it. Null for
     * the owner's own apps and apps added by address.
     */
    val membershipID: String? = null,
    /** Who shared it ("Riley"), for "from Riley" on its tile. */
    val sharedBy: String? = null,
    /**
     * Arrived on its own (shared with this phone, or discovered) and not opened yet: its tile
     * shows the dot a newly installed app gets.
     */
    val isNew: Boolean = false,
    /**
     * For an app added from an invite's starter copy while its claim waits (GuestManager's
     * openStarter): when the copy stops opening, the invite's expiry, and the invite it opened
     * for, which only this entry records.
     */
    val starterExpires: Instant? = null,
    val starterInvite: String? = null,
    /** Where the app takes a share, from its manifest. */
    val shareTarget: ShareTarget? = null,
) {
    /** Shared with this phone by someone else, as a guest. */
    val isShared: Boolean get() = membershipID != null

    val isStarter: Boolean get() = starterExpires != null

    /** Served by an Ovenlight connector, which answers feedback and whoami. */
    val hasConnector: Boolean get() = isShared || discovered

    val host: String get() = startURL.host ?: ""

    /** True unless the user renamed the app. */
    val hasDefaultName: Boolean get() = name.isEmpty() || name == host || name == manifestName

    companion object {
        /** The longest theme color [themeColor] reads. A longer string can't be a color, and isn't kept in the file every launch reads. */
        const val MAX_THEME_COLOR = 16

        /** A theme color from a computer or that file, to keep: none past [MAX_THEME_COLOR]. */
        fun keptThemeColor(text: String?): String? = text?.takeIf { it.length <= MAX_THEME_COLOR }

        /** A slug from a computer, an invite or that file, to keep: only one the connector would name ([AdminApp.slugPattern]). */
        fun keptSlug(text: String?): String? = text?.takeIf(AdminApp.slugPattern::matches)
    }

    /**
     * Only what opens the app and finds its data is required; the rest falls back, so a file
     * another version wrote still loads.
     */
    object Serializer : KSerializer<WebApp> {
        override val descriptor = buildClassSerialDescriptor("com.snowyghost.ovenlight.WebApp")

        override fun deserialize(decoder: Decoder): WebApp {
            val fields = (decoder as JsonDecoder).decodeJsonElement() as? JsonObject ?: throw SerializationException("not an object")
            // A shared app without its membership would count as the owner's own.
            val membership = fields["membershipID"]
            if (membership != null && membership != JsonNull && fields.string("membershipID") == null) {
                throw SerializationException("membershipID")
            }
            return WebApp(
                id = fields.uuid("id"),
                // As WebView reports it, as Add App now writes it: one an older build saved as typed compares equal too.
                startURL = uri(fields.requiredString("startURL"))
                    ?.let { runCatching { it.toString().toHttpUrlOrNull()?.toUri() }.getOrNull() ?: it } ?: throw SerializationException("startURL"),
                starterExpires = fields["starterExpires"]?.let { SavedDate.decode(it) ?: throw SerializationException("starterExpires") },
                starterInvite = fields.string("starterInvite"),
                dataStoreID = fields.uuid("dataStoreID"),
                membershipID = fields.string("membershipID"),
                name = fields.string("name") ?: "",
                themeColorHex = keptThemeColor(fields.string("themeColorHex")),
                iconFile = fields.string("iconFile"),
                discovered = fields.boolean("discovered") ?: false,
                addedByAddress = fields.boolean("addedByAddress") ?: false,
                manifestName = fields.string("manifestName"),
                slug = keptSlug(fields.string("slug")),
                sharedBy = fields.string("sharedBy"),
                isNew = fields.boolean("isNew") ?: false,
                shareTarget = fields["shareTarget"]?.let { runCatching { ovenlightJSON.decodeFromJsonElement(ShareTarget.serializer(), it) }.getOrNull() },
            )
        }

        override fun serialize(encoder: Encoder, value: WebApp) {
            (encoder as JsonEncoder).encodeJsonElement(
                buildJsonObject {
                    put("id", value.id.toString().uppercase())
                    put("name", value.name)
                    put("startURL", value.startURL.toString())
                    value.starterExpires?.let { put("starterExpires", SavedDate.encode(it)) }
                    value.starterInvite?.let { put("starterInvite", it) }
                    value.themeColorHex?.let { put("themeColorHex", it) }
                    value.iconFile?.let { put("iconFile", it) }
                    put("dataStoreID", value.dataStoreID.toString().uppercase())
                    put("discovered", value.discovered)
                    put("addedByAddress", value.addedByAddress)
                    value.manifestName?.let { put("manifestName", it) }
                    value.slug?.let { put("slug", it) }
                    value.membershipID?.let { put("membershipID", it) }
                    value.sharedBy?.let { put("sharedBy", it) }
                    put("isNew", value.isNew)
                    value.shareTarget?.let { put("shareTarget", ovenlightJSON.encodeToJsonElement(ShareTarget.serializer(), it)) }
                },
            )
        }

        private val uuidPattern = Regex("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}")

        /** A UUID in its one written form, as iOS reads one. */
        private fun JsonObject.uuid(key: String): UUID {
            val text = requiredString(key)
            if (!uuidPattern.matches(text)) throw SerializationException(key)
            return UUID.fromString(text)
        }
    }
}

/**
 * Whether the app is on a trial server, by its membership's mark ([Membership.trial]). After the
 * join everything asks the app this; the join screen asks the invite.
 */
fun WebApp.isTrial(memberships: List<Membership>): Boolean = membershipID?.let { id -> memberships.firstOrNull { it.id == id }?.trial } == true

/**
 * Folds apps found on the tailnet into the user's list: one tile per host, however the app got
 * there, and never one the user removed. A host a shared app holds stays its, as
 * [AppRegistry.addShared] keeps one membership's host from another: discovery is the one way an
 * app of the owner's becomes a connector's, with a push key under its host, and that key would be
 * the one the shared app's connector holds.
 */
object DiscoveryMerge {
    fun merge(found: List<DiscoveredApp>, into: List<WebApp>, dismissedHosts: Set<String>): List<WebApp> {
        val apps = into.toMutableList()
        val seen = into.filter { it.isShared }.map { Discovery.normalizedHost(it.host) }.toMutableSet()
        for (item in found) {
            val host = Discovery.normalizedHost(item.host)
            if (host.isEmpty() || host in dismissedHosts || !seen.add(host)) continue
            // Only the owner's own apps; a shared app belongs to its owner's network.
            val index = apps.indexOfFirst { !it.isShared && Discovery.normalizedHost(it.host) == host }
            if (index >= 0) {
                val app = apps[index]
                apps[index] = app.copy(
                    name = if (app.hasDefaultName) item.manifest.name else app.name,
                    manifestName = item.manifest.name,
                    themeColorHex = item.manifest.themeColor ?: app.themeColorHex,
                    slug = item.manifest.slug ?: app.slug,
                    shareTarget = item.manifest.shareTarget(app.shareTarget),
                    // Added by its address, it's still a connector's app: Send Feedback and Share.
                    discovered = true,
                )
            } else {
                apps += WebApp(
                    name = item.manifest.name, startURL = item.startURL, themeColorHex = item.manifest.themeColor, discovered = true,
                    manifestName = item.manifest.name, slug = item.manifest.slug, isNew = true, shareTarget = item.manifest.shareTarget,
                )
            }
        }
        return apps
    }
}

/** Parses an app's home page and web manifest into display metadata. */
object ManifestParser {
    data class Metadata(val name: String? = null, val themeColorHex: String? = null, val iconURL: URI? = null, val shareTarget: ShareTarget? = null)

    data class Links(val manifest: URI?, val touchIcon: URI?)

    // A tag's run stops at the next `<`, so one that never closes costs its own run, not the rest of the page.
    private val linkTag = Regex("""<link\b[^<>]*>""", RegexOption.IGNORE_CASE)
    private val titleTag = Regex("<title[^<>]*>([^<]*)</title>", RegexOption.IGNORE_CASE)
    private val anyTag = Regex("<[^>]+>")
    private val integer = Regex("[+-]?[0-9]+")

    /**
     * Finds `<link rel="manifest">` and `<link rel="apple-touch-icon">` in an HTML page. Only
     * links on the page's own host count, as on iOS.
     */
    fun links(inHTML: String, baseURL: URI): Links {
        var manifest: URI? = null
        var touchIcon: URI? = null
        // One Matcher: on Android, each of findAll's matches copies the whole page again.
        val tags = linkTag.toPattern().matcher(inHTML)
        while (tags.find()) {
            val tag = tags.group()
            val rel = attribute("rel", tag)?.lowercase() ?: continue
            val url = attribute("href", tag)?.let(baseURL::resolving)?.takeIf { isOnHost(it, baseURL) } ?: continue
            val rels = rel.split(' ').filter { it.isNotEmpty() }
            if (manifest == null && "manifest" in rels) manifest = url
            if (touchIcon == null && "apple-touch-icon" in rels) touchIcon = url
        }
        return Links(manifest, touchIcon)
    }

    fun title(inHTML: String): String? {
        val match = titleTag.find(inHTML) ?: return null
        val trimmed = match.value.replace(anyTag, "").trimmingWhitespaceAndNewlines()
        return trimmed.ifEmpty { null }
    }

    /** Reads name, theme color and the best raster icon from a web manifest, counting only icons on its own host. */
    fun metadata(fromManifest: ByteArray, manifestURL: URI): Metadata {
        val json = try {
            parseJSON(fromManifest) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return Metadata()
        val name = json.string("name") ?: json.string("short_name")
        val theme = WebApp.keptThemeColor(json.string("theme_color"))
        var best: Pair<Int, URI>? = null
        // As iOS reads it, a list with anything but objects in it is no list of icons.
        val icons = (json["icons"] as? JsonArray)?.takeIf { list -> list.all { it is JsonObject } }?.map { it as JsonObject } ?: emptyList()
        for (icon in icons) {
            val url = icon.string("src")?.let(manifestURL::resolving)?.takeIf { isOnHost(it, manifestURL) } ?: continue
            // Skip SVG, which the icon cache doesn't draw, and anything declared as it.
            if (icon.string("type")?.contains("svg") == true) continue
            if (url.path.orEmpty().substringAfterLast('/').substringAfterLast('.', "").lowercase() == "svg") continue
            val size = largestSize(icon.string("sizes"))
            // Prefer the largest icon up to 512px; anything bigger only wastes download.
            val score = if (size > 512) 512 - (size - 512) / 1000 else size
            if (best == null || score > best.first) best = score to url
        }
        val shareTarget = (json["share_target"] as? JsonObject)?.let { ShareTarget.fromManifest(it, manifestURL) }
        return Metadata(name, theme, best?.second, shareTarget)
    }

    private fun isOnHost(url: URI, base: URI): Boolean =
        Discovery.normalizedHost(url.bareHost.orEmpty()) == Discovery.normalizedHost(base.bareHost.orEmpty())

    private fun largestSize(sizes: String?): Int {
        if (sizes == null) return 0
        return sizes.split(' ').filter { it.isNotEmpty() }.mapNotNull { token ->
            val parts = token.lowercase().split('x').filter { it.isNotEmpty() }
            if (parts.size == 2 && integer.matches(parts[0])) parts[0].toIntOrNull() else null
        }.maxOrNull() ?: 0
    }

    /** The attributes [links] reads, compiled once rather than for each of a page's tags. */
    private val attributes = listOf("rel", "href").associateWith {
        Regex("""\b$it\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    }

    private fun attribute(name: String, tag: String): String? {
        val match = attributes.getValue(name).find(tag) ?: return null
        return (1..3).firstNotNullOfOrNull { match.groups[it]?.value }
    }
}

/** Decides what happens when an app's page tries to navigate somewhere. */
object NavigationPolicy {
    sealed class Decision {
        data object Allow : Decision()

        /** Leave the app: open in a Custom Tab (web) or hand to the system (mailto, tel...). */
        data class OpenExternally(val url: URI) : Decision()
        data object Refuse : Decision()
    }

    /**
     * Schemes the system itself confirms before acting: Android's dialer opens with the number
     * for the person to call, so `tel:` needs no question. Every other app Ovenlight asks about
     * first, since a page's script can fake a link tap. iOS also leaves out FaceTime, which
     * Android doesn't have.
     */
    val systemConfirms = setOf("tel")

    /**
     * Schemes a page never opens: an `android-app:` link can start any exported activity with
     * extras of the page's choosing, `file:` and `content:` would read the phone's own files,
     * and the browsers' own links (`googlechrome:` and the like) open a web page past the
     * checks a plain link to it gets. iOS has none of them. An `intent:` link is another app,
     * asked about first, once PageEdges has taken out everything that could aim it elsewhere.
     */
    val androidRefuses = setOf("android-app", "file", "content", "googlechrome", "firefox", "microsoft-edge", "samsunginternet")

    /**
     * Tailscale's pages a page never opens: its sign-in and device approval pages, and the
     * Machines page where a device waits for approval. NodeManager.controlHosts adds every
     * other control server this phone registers with.
     */
    val tailscalePages = InviteLink.tailscaleControlHosts + "console.tailscale.com"

    /** Mail and messages, which another app composes (`ACTION_SENDTO`). */
    val composes = setOf("mailto", "sms", "smsto", "mms", "mmsto")

    fun asksBeforeOpening(url: URI): Boolean = url.scheme?.lowercase() !in systemConfirms

    /**
     * Claude's new chat, which Fix with Claude fills: https, claude.ai exactly, /new exactly, and
     * no port or user. A page can at most fill Claude's composer through it, and the person sends,
     * so PageEdges opens it in Claude's app when the phone has it.
     */
    fun isClaudeComposer(url: URI): Boolean = onClaude(url, "/new")

    /**
     * Claude's add-connector modal, prefilled with a box's sign-in, which the box page's Add to
     * Claude reaches: [onClaude] at /customize/connectors with no fragment, and a query of exactly
     * `modal=add-custom-connector`, `connectorName=Ovenlight` and `connectorUrl`, each once, so
     * Claude's universal link (which a `step` key leaves out) always takes it. The connectorUrl,
     * percent-decoded once and never parsed, must match [boxConnectorURL], on the tailnet of the
     * page's own app ([appHost], [isOnTailnet]): the box's Claude node sits beside its app.
     * Claude's modal still waits for the person's Add.
     */
    fun isClaudeConnectorAdd(url: URI, appHost: String): Boolean {
        if (!onClaude(url, "/customize/connectors") || url.rawFragment != null) return false
        val pairs = url.rawQuery?.split("&")?.map { it.substringBefore("=") to it.substringAfter("=", "") } ?: return false
        val query = pairs.toMap()
        if (pairs.size != 3 || query.size != 3 || query["modal"] != "add-custom-connector" || query["connectorName"] != "Ovenlight") return false
        val box = query["connectorUrl"]?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() } ?: return false
        if (!boxConnectorURL.matches(box)) return false
        // The pattern allows no user, port or other slash, so the host runs from the scheme to /mcp.
        return isOnTailnet(box.removePrefix("https://").substringBefore("/"), appHost)
    }

    /**
     * Whether [host] is a node on the tailnet of [appHost], itself a node under ts.net (a label
     * before `<tailnet>.ts.net`): it ends in a dot and the app host's last three labels,
     * compared normalized.
     */
    internal fun isOnTailnet(host: String, appHost: String): Boolean {
        val labels = Discovery.normalizedHost(appHost).split(".")
        if (labels.size < 4 || labels.last() != "net" || labels[labels.size - 2] != "ts" || "" in labels) return false
        return Discovery.normalizedHost(host).endsWith("." + labels.takeLast(3).joinToString("."))
    }

    /**
     * A box's connector address, the box's own pattern text (connector/box_signin.go's
     * boxConnectorURL, which site/connect.js and the iPhone share): https written lowercase, a
     * name under .ts.net, /mcp or /mcp/<segment>, and no port, user, query, fragment, escape or
     * dot segment.
     */
    internal val boxConnectorURL = Regex("""^https:\/\/(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+[Tt][Ss]\.[Nn][Ee][Tt]\/mcp(?:\/[A-Za-z0-9_-]+)?$""")

    /** A link PageEdges hands to Claude's app when the phone has it, from a page of the app at [appHost]: Claude's composer (Fix with Claude, or the box page's Open Claude), or a box's Add to Claude. */
    fun opensInClaude(url: URI, appHost: String): Boolean = isClaudeComposer(url) || isClaudeConnectorAdd(url, appHost)

    /** https, claude.ai exactly, [path] exactly, and no port or user. */
    private fun onClaude(url: URI, path: String): Boolean =
        url.scheme.equals("https", ignoreCase = true) && url.host.equals("claude.ai", ignoreCase = true) &&
            url.port == -1 && url.rawUserInfo == null && url.rawPath == path

    /**
     * Ovenlight's own links: its scheme, and every address its App Link takes (the join page,
     * in any letter case and on any port). A page never hands one to Ovenlight, since it could
     * pick the invite: the scheme is refused everywhere, and the join page opens only in a
     * named browser (CustomTabs) at [joinPage], never through a hand-off Ovenlight's App Link
     * could catch.
     */
    fun isOvenlightLink(url: URI): Boolean {
        val scheme = url.scheme?.lowercase()
        if (scheme == InviteLink.scheme) return true
        if (scheme != "http" && scheme != "https") return false
        return Discovery.normalizedHost(url.host ?: "") == InviteLink.joinPage.host && url.path?.lowercase() in InviteLink.universalPaths
    }

    /**
     * The join page as the site serves it without a redirect, keeping the query and the
     * invite in the fragment. The site redirects its other forms to it, and a browser may hand
     * a redirect to the App Link that takes it, which is Ovenlight; a tab's first page from
     * Ovenlight stays in the browser.
     */
    fun joinPage(url: URI): URI =
        URI(InviteLink.joinPage.toString() + (url.rawQuery?.let { "?$it" } ?: "") + (url.rawFragment?.let { "#$it" } ?: ""))

    /**
     * What an `intent:` link may hand another app: no data, or data that is neither the phone's
     * files nor Ovenlight's own link, nor a web page, which opens as a plain link to it does
     * (PageEdges.openExternally).
     */
    fun mayCarry(data: URI?): Boolean {
        if (data == null) return true
        val scheme = data.scheme?.lowercase() ?: return false
        return scheme !in setOf("intent", "http", "https") && scheme !in androidRefuses && !isOvenlightLink(data)
    }

    /**
     * An intent extra that names an address, which another app might load or read (a
     * `browser_fallback_url`, an output path): anything starting with a scheme or `//`.
     * Plain text that happens to look like one goes too, which costs nothing.
     */
    fun carriesURI(value: String): Boolean {
        val text = value.trimmingWhitespace()
        return text.startsWith("//") || uriScheme.containsMatchIn(text)
    }

    private val uriScheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

    /**
     * The longest address Ovenlight hands to another app or a browser, in characters (about
     * 64 KB). A page can make one of megabytes, which no intent carries.
     */
    const val maxHandOffLength = 64 * 1024

    /**
     * A page's address as java.net.URI, read as Chromium writes it. An http(s) address goes
     * through OkHttp's HttpUrl, which encodes what java.net.URI refuses (`{`, `"`, `|`, `^`,
     * `[` in a path); anything else is read as written. Null, so refused, when it can't be
     * read, or when the encoding would name another host (HttpUrl drops characters such as
     * `{` from one, which Chromium keeps).
     */
    fun pageURI(text: String): URI? {
        val http = text.toHttpUrlOrNull() ?: return uri(text)
        // toUri throws for some userinfo HttpUrl takes, such as a stray `%`.
        val url = runCatching { http.toUri() }.getOrNull() ?: return null
        // java.net.URI leaves the host out for names it won't take (`a_b.com`).
        val host = url.host?.removeSurrounding("[", "]") ?: return url
        return url.takeIf { host.equals(http.host, ignoreCase = true) }
    }

    /**
     * The link as the confirmation names it, cut short without hiding the site: what follows
     * the host goes first, and a host too long for the room keeps as much of its right-hand end,
     * the site that owns it, as fits: from a label's start while two labels still show, and
     * otherwise from inside the label.
     */
    fun target(url: URI): String {
        val text = url.toString()
        return "\u201C" + (if (text.graphemeCount() > TARGET_LENGTH) cut(url, text) else text) + "\u201D"
    }

    private const val TARGET_LENGTH = 80

    private fun cut(url: URI, text: String): String {
        val room = TARGET_LENGTH - 1
        val authority = url.rawAuthority?.takeUnless { url.isOpaque } ?: return text.graphemePrefix(room) + "\u2026"
        val head = "${url.scheme}://$authority"
        if (head.length <= room) return head + text.removePrefix(head).graphemePrefix(room - head.length) + "\u2026"
        val start = "${url.scheme}://\u2026"
        // A scheme that leaves no room for the host, which no site's link has, is cut at the end.
        if (start.length >= room) return text.graphemePrefix(room) + "\u2026"
        val tail = authority.takeLast(room - start.length)
        val boundary = tail.substring(tail.indexOf('.') + 1)
        val end = if ('.' in boundary.dropLast(1)) boundary else tail
        return start + end + if (text.length > head.length) "\u2026" else ""
    }

    /**
     * [tapped]: the navigation carries a user gesture, which a script's click can carry too. Other apps (mailto, tel...) open
     * only then, and only from the main frame.
     * [controlHosts]: Tailscale's pages and every control server this phone registers with (NodeManager.controlHosts).
     * [inStarter]: the page is a starter copy, an invite's signed page while its claim waits, which opens nothing else:
     * no other site or app opens, whose view would load whatever the page put in the address.
     */
    fun decide(url: URI, appURL: URI, isMainFrame: Boolean, tapped: Boolean, controlHosts: Set<String>, inStarter: Boolean): Decision {
        val scheme = url.scheme?.lowercase() ?: ""
        return when (scheme) {
            "http", "https" -> when {
                !isMainFrame -> Decision.Allow
                isAppOrigin(url, appURL) -> Decision.Allow
                // Tapped or not, since a script's click counts as a tap: a page never sends the person to the sign-in or to this phone's own network.
                inStarter || isSignInOrLocal(url, controlHosts) -> Decision.Refuse
                else -> Decision.OpenExternally(url)
            }
            // A frame of another site can make one too: the page shows only the app's own.
            "blob" -> if (!isMainFrame || isAppOrigin(url, appURL)) Decision.Allow else Decision.Refuse
            // A frame of another site can make a data: page too, which would replace the app's own: only a frame shows one.
            "data" -> if (isMainFrame) Decision.Refuse else Decision.Allow
            "about", "javascript" -> Decision.Allow
            // Never Ovenlight's own scheme: a page could hand it an invite of its choosing.
            else -> if (tapped && isMainFrame && !inStarter && !isOvenlightLink(url) && scheme !in androidRefuses) {
                Decision.OpenExternally(url)
            } else {
                Decision.Refuse
            }
        }
    }

    /** The usual names for this phone itself, beside every name under `.localhost`. */
    private val loopbackNames = setOf("localhost", "localhost.localdomain", "localhost6", "localhost6.localdomain6", "ip6-localhost", "ip6-loopback")

    /** Whether [host], in lower case, is a name for this phone itself, which the phone dials past the node. */
    fun isLocalhostName(host: String): Boolean = host in loopbackNames || host.endsWith(".localhost")

    /** Whether [host], in lower case, is under `.local` (multicast DNS) or `home.arpa`, which only the local network answers. */
    private fun isLocalNetworkName(host: String): Boolean =
        host == "local" || host.endsWith(".local") || host == "home.arpa" || host.endsWith(".home.arpa")

    /**
     * Whether [url] names one of [controlHosts], this phone, a name only the local network
     * answers, a name under `ts.net` (the browser would look it up in public DNS, where it isn't,
     * and the app's own origin is allowed before this), or a local or tailnet address written as
     * an IP address. Any other name that resolves
     * to one isn't known without a lookup, and opens in the browser as a link from any site can.
     */
    private fun isSignInOrLocal(url: URI, controlHosts: Set<String>): Boolean {
        // OkHttp reads the host as Chromium does; java.net.URI has none for `2130706433` or `0x7f.1`.
        val host = Discovery.normalizedHost(url.toString().toHttpUrlOrNull()?.host ?: url.bareHost ?: return true)
        if (host in controlHosts) return true
        if (isLocalhostName(host) || isLocalNetworkName(host)) return true
        if (host == "ts.net" || host.endsWith(".ts.net")) return true
        val address = if (':' in host) ipv6(host) else ipv4(host)
        return address != null && address.let(::isLocalOrTailnet)
    }

    /** An address as `inet_aton` reads it (1 to 4 parts, each decimal, 0x hex or 0 octal; the last fills the rest), as the four bytes. */
    private fun ipv4(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size > 4) return null
        val numbers = parts.map { part ->
            when {
                part.startsWith("0x", ignoreCase = true) -> part.drop(2).ifEmpty { "0" }.toLongOrNull(16)
                part.length > 1 && part.startsWith("0") -> part.drop(1).toLongOrNull(8)
                else -> part.toLongOrNull()
            }?.takeIf { it >= 0 } ?: return null
        }
        if (numbers.dropLast(1).any { it > 255 } || numbers.last() >= 1L shl (8 * (5 - numbers.size))) return null
        var value = numbers.last()
        numbers.dropLast(1).forEachIndexed { i, n -> value += n shl (8 * (3 - i)) }
        return ByteArray(4) { (value shr (8 * (3 - it))).toByte() }
    }

    /** An IPv6 literal as bytes; an IPv4-mapped one as its four. */
    private fun ipv6(host: String): ByteArray? =
        runCatching { java.net.InetAddress.getByName(host.substringBefore('%')).address }.getOrNull()

    /** Unspecified, loopback, private, link-local, or Tailscale's (100.64.0.0/10, fd7a:115c:a1e0::/48 inside fc00::/7), also as IPv4-compatible, IPv4-translated and NAT64 addresses write them. */
    private fun isLocalOrTailnet(bytes: ByteArray): Boolean {
        val b = bytes.map { it.toInt() and 0xFF }
        return if (b.size == 4) {
            b[0] in listOf(0, 10, 127) || (b[0] == 169 && b[1] == 254) || (b[0] == 172 && b[1] in 16..31) ||
                (b[0] == 192 && b[1] == 168) || (b[0] == 100 && b[1] in 64..127)
        } else if (b.take(10).all { it == 0 } && b[10] == b[11] && (b[10] == 0 || b[10] == 0xFF)) {
            // ::a.b.c.d (so :: and ::1) and ::ffff:a.b.c.d are the IPv4 address in the last four bytes.
            isLocalOrTailnet(bytes.copyOfRange(12, 16))
        } else if (b.take(12) == listOf(0, 0, 0, 0, 0, 0, 0, 0, 0xFF, 0xFF, 0, 0) || b.take(12) == listOf(0x00, 0x64, 0xFF, 0x9B, 0, 0, 0, 0, 0, 0, 0, 0)) {
            // ::ffff:0:a.b.c.d (IPv4-translated) and 64:ff9b::/96 (NAT64) carry it the same way.
            isLocalOrTailnet(bytes.copyOfRange(12, 16))
        } else {
            // 64:ff9b:1::/48 (RFC 8215), a network's own NAT64 prefix, is refused outright.
            b.take(6) == listOf(0x00, 0x64, 0xFF, 0x9B, 0x00, 0x01) || (b[0] and 0xFE) == 0xFC || (b[0] == 0xFE && (b[1] and 0xC0) == 0x80)
        }
    }

    /**
     * Whether [url] is of the app's own origin, [appURL]'s scheme, host and port, as a blob URL
     * is of the page that made it (`blob:https://host/<uuid>`). Another port of the app's
     * computer, such as its node's admin API, is another site.
     */
    fun isAppOrigin(url: URI, appURL: URI): Boolean {
        val page = pageOf(url)
        return page != null && origin(page)?.equals(origin(appURL)) == true
    }

    /** The page that made a blob URL, else [url] itself. */
    private fun pageOf(url: URI): URI? =
        if (url.scheme.equals("blob", ignoreCase = true)) uri(url.toString().drop("blob:".length)) else url

    /** What [otherHost] returns for a frame with no origin to name. */
    const val UNNAMED_FRAME = ""

    /**
     * How a question names the frame at [origin]: null only when its origin can be read and is
     * the app's own, else its host, and its port when one is written (another port of the app's
     * computer is another site). A blob URL is of the page that made it. A frame whose address
     * can't be read ([origin] null), or has no host to name (data:, about:), is [UNNAMED_FRAME],
     * never taken for the app.
     */
    fun otherHost(origin: URI?, appURL: URI): String? {
        if (origin == null) return UNNAMED_FRAME
        if (isAppOrigin(origin, appURL)) return null
        val page = pageOf(origin)
        val host = page?.takeIf { it.scheme?.lowercase() !in setOf("data", "about") }?.host?.takeIf { it.isNotEmpty() }
            ?: return UNNAMED_FRAME
        return host + if (page.port != -1) ":${page.port}" else ""
    }

    private fun origin(url: URI): Triple<String, String, Int>? {
        val scheme = url.scheme?.lowercase() ?: return null
        val port = url.port.takeIf { it != -1 } ?: when (scheme) {
            "https" -> 443
            "http" -> 80
            else -> return null
        }
        return Triple(scheme, Discovery.normalizedHost(url.host ?: return null), port)
    }
}

/**
 * Turns what someone types into Add App into an app address. A bare host gets https; anything
 * that isn't https is refused. Add App opens only the owner's own computers: apps anywhere else
 * come by an invite, or by discovery once their owner publishes them.
 */
object AppAddress {
    /**
     * What's typed, as an https address. A host with no dot takes [suffix], the owner's tailnet,
     * when it's known, as the removal dialog's "Add it again" suggests: notes is notes.<tailnet>.
     * Written as WebView reports it (the host in lowercase, `/` for no path, and no :443), so
     * the start page compares equal to the page WebView says it loaded.
     */
    fun url(from: String, suffix: String? = null): URI? {
        var text = from.trimmingWhitespaceAndNewlines()
        if (!text.contains("://")) text = "https://$text"
        var url = uri(text) ?: return null
        val host = url.host
        val tailnet = suffix?.let(Discovery::normalizedHost)
        if (host != null && '.' !in host && !tailnet.isNullOrEmpty()) {
            url = runCatching { URI(url.scheme, url.userInfo, "$host.$tailnet", url.port, url.path, url.query, url.fragment) }.getOrNull() ?: return null
        }
        if (url.scheme?.lowercase() != "https" || url.host?.contains('.') != true) return null
        return runCatching { url.toString().toHttpUrlOrNull()?.toUri() }.getOrNull()
    }

    /**
     * The address, bare names completed, only if it's on the owner's own tailnet. A null
     * [ownerSuffix] (owner mode off, or not signed in yet) takes nothing.
     */
    fun ownURL(from: String, ownerSuffix: String?): URI? {
        val url = url(from, ownerSuffix) ?: return null
        return if (Routing.isOnOwnersTailnet(url.host ?: "", ownerSuffix)) url else null
    }

    // Guests can open Add App too, so none of this names the network underneath.
    const val signInFirst = "Add app opens apps on your own computers. Connect to them first, then add an app by its address."
    const val stillConnecting = "Add app opens apps on your own computers. Ovenlight is still connecting to them, and you can add an app here once it’s connected."

    /** What Add app says before the owner’s tailnet is seen: to wait while their computers connect, else to connect. */
    fun beforeConnected(state: NodeState): String = if (state.isBusy) stillConnecting else signInFirst
    const val notYourComputer = "Ovenlight opens apps on your own computers. Publish this app with the Ovenlight connector, or ask its owner for an invite."
}
