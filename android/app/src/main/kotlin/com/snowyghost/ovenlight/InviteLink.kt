package com.snowyghost.ovenlight

import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.text.BreakIterator
import java.util.Base64
import java.util.Locale
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * An invite to one app on someone else's computer, as the owner's connector writes it: an
 * App Link, `https://ovenlight.app/join#v=1&control=&key=&owner=&app=&invite=&host=&name=&to=&sign=`,
 * or the same fields as `ovenlight://join?...`. The fields ride in the App Link's fragment,
 * which never reaches the website. The key is a single-use credential until Ovenlight has
 * joined with it. A group invite is `v=2` with `group=1` and no `to`: one link for several
 * people, each naming themself as they join.
 */
@Serializable
data class InviteLink(
    /** The owner's control server, where Ovenlight's guest node registers. */
    @Serializable(with = URISerializer::class) val control: URI,
    /** Single-use auth key for the guest node; also proves the claim. */
    val key: String,
    /** How the owner calls themself ("Riley"). */
    val owner: String,
    /** The app's slug on the owner's connector. */
    val app: String,
    /** The invite's ID on the connector. */
    val invite: String,
    /** The app node's name, where Ovenlight claims the invite and opens the app. */
    val host: String,
    /** The app's name. */
    val name: String,
    /** What the owner called the person they invited ("Sam"). */
    val to: String,
    /**
     * The connector's Ed25519 public key, in unpadded base64url, which signs the invite's starter
     * copy ([Mailbox.openStarter]). A link without it gets none.
     */
    val sign: String? = null,
    /** A group invite. Null for a person's, and in what builds before group invites saved. */
    val group: Boolean? = null,
    /**
     * A trial server's invite (`trial=1`). Unsigned, since anyone can add it, so it changes only
     * words and what presentation hides, never a check, a consent step or the flow.
     */
    val isTrial: Boolean = false,
) {
    /** Why a link can't be used, with what Ovenlight says about it. Neutral: anyone can see it. */
    sealed class ParseError(override val message: String) : Exception(message) {
        data object NotAnInvite : ParseError("This isn’t an Ovenlight invite. Copy the whole invite link you were sent, then try again.")
        data object UnsupportedVersion : ParseError("This invite needs a newer Ovenlight. Update Ovenlight, then open the invite again.")
        data object InsecureControl : ParseError("This invite isn’t secure, so Ovenlight won’t use it. Ask for a new one.")
        data class MissingField(val field: String) : ParseError(INCOMPLETE)
        data class InvalidField(val field: String) : ParseError(INCOMPLETE)

        private companion object {
            const val INCOMPLETE = "This link is incomplete. Ask for it again and copy the whole link."
        }
    }

    val appURL: URI get() = URI("https://$host/")

    val isGroup: Boolean get() = group == true

    /** [sign] as its 32 bytes. */
    val signingKey: ByteArray? get() = sign?.let(::decodeSigningKey)

    /**
     * The owner's network, as the part of the app's name after its first label. Two invites
     * with the same control server and domain come from the same owner.
     */
    val networkDomain: String get() = networkDomain(host)

    /** Registers with Tailscale's own control server rather than one the owner runs. */
    val usesTailscaleControl: Boolean get() = controlKey(control) == tailscaleKey

    /**
     * Whether a node's MagicDNS suffix is the network this invite names. A guest node must be
     * in it before it claims or counts as joined.
     */
    fun isNetwork(magicDNSSuffix: String?): Boolean {
        val suffix = magicDNSSuffix?.let(Discovery::normalizedHost)
        if (suffix.isNullOrEmpty()) return false
        return suffix == networkDomain
    }

    companion object {
        const val version = "1"
        const val groupVersion = "2"
        const val maxLabel = 64

        /** The link scheme Ovenlight opens. */
        const val scheme = "ovenlight"

        /** Tailscale's control server, by either of its names. */
        val tailscaleControlHosts = setOf("controlplane.tailscale.com", "login.tailscale.com")

        private const val tailscaleKey = "tailscale"

        /** The page App Links open. With Ovenlight installed Android hands them to it; otherwise the page offers Ovenlight. */
        val joinPage: URI = URI("https://ovenlight.app/join")

        /**
         * The join page's hosts. The page on iPhone links its Open in Ovenlight to `open`, so a
         * link copied from there is one too.
         */
        private val universalHosts = setOf("ovenlight.app", "open.ovenlight.app")

        /** Paths of the App Link: the site serves the page with and without `.html`, and a trailing slash still reaches it. */
        internal val universalPaths = setOf("/join", "/join/", "/join.html")

        // Up to white space as iOS's ICU regex reads \s, the same on the JVM and Android.
        private val linkInText = Regex(
            """(ovenlight://join[?#]|https://(open\.)?ovenlight\.app/join(\.html|/)?#)[^\t\n\f\r\p{Z}<>"']+""",
            RegexOption.IGNORE_CASE,
        )

        /** Debug builds accept an http control server on this computer (see [parse]). */
        val isDebugBuild: Boolean get() = BuildConfig.DEBUG

        private fun controlKey(url: URI): String {
            val scheme = url.scheme?.lowercase() ?: ""
            val host = Discovery.normalizedHost(url.bareHost ?: "")
            val port = if (url.port != -1) url.port else if (scheme == "http") 80 else 443
            if (scheme == "https" && host in tailscaleControlHosts && port == 443) return tailscaleKey
            return "$scheme://$host:$port"
        }

        fun networkDomain(host: String): String {
            val normalized = Discovery.normalizedHost(host)
            val dot = normalized.indexOf('.')
            return if (dot < 0) normalized else normalized.substring(dot + 1)
        }

        /** Whether a link is an invite, in any form Ovenlight accepts, before checking its fields. */
        fun isInvite(url: URI): Boolean = encodedFields(url) != null

        /**
         * The form-encoded fields of an invite link: the query of `ovenlight://join`, or the
         * fragment of the App Link. Android also takes `ovenlight://join` with the fields in its
         * fragment, which is how the join page hands an invite over when Ovenlight's App Link
         * isn't verified.
         */
        private fun encodedFields(url: URI): String? {
            val scheme = url.scheme?.lowercase() ?: ""
            if (scheme == this.scheme) {
                if (url.host?.lowercase() != "join") return null
                return url.rawQuery?.takeIf { it.isNotEmpty() } ?: url.rawFragment ?: ""
            }
            if (scheme != "https" || url.host?.lowercase() !in universalHosts || url.port != -1) return null
            // As iOS reads a path, without its trailing slash.
            val path = url.path?.let { if (it.length > 1) it.removeSuffix("/") else it }
            if (path !in universalPaths) return null
            return url.rawFragment?.takeIf { it.isNotEmpty() }
        }

        /**
         * Reads and checks a link. [allowLocalHTTP] accepts an http control server on this
         * computer, for development against a local Headscale; release builds never do.
         */
        fun parse(url: URI, allowLocalHTTP: Boolean = isDebugBuild): InviteLink {
            val fields = encodedFields(url) ?: throw ParseError.NotAnInvite
            val items = fields.split('&').filter { it.isNotEmpty() }.map { pair ->
                val equals = pair.indexOf('=')
                if (equals < 0) pair to "" else pair.substring(0, equals) to pair.substring(equals + 1)
            }
            // The connector form-encodes: "+" is a space, a literal plus arrives as %2B.
            fun value(name: String): String? =
                items.firstOrNull { it.first == name }?.second?.replace("+", "%20")?.let(::removingPercentEncoding)
            fun required(name: String): String =
                value(name)?.trimmingWhitespaceAndNewlines()?.takeIf { it.isNotEmpty() } ?: throw ParseError.MissingField(name)

            // The connector sorts the fields, so v comes last and a link cut short loses it first.
            val v = required("v")
            val group = v == groupVersion && value("group") == "1"
            if (v != version && !group) throw ParseError.UnsupportedVersion

            val control = uri(required("control"))
            val controlHost = control?.bareHost
            if (control == null || controlHost.isNullOrEmpty() || control.rawUserInfo != null) throw ParseError.InvalidField("control")
            val local = control.scheme?.lowercase() == "http" && allowLocalHTTP &&
                controlHost.lowercase() in setOf("127.0.0.1", "localhost", "::1")
            if (control.scheme?.lowercase() != "https" && !local) throw ParseError.InsecureControl

            val key = required("key")
            if (key.length > 1024 || !key.all { it.code < 128 && !it.isAsciiWhitespace() }) throw ParseError.InvalidField("key")
            val app = required("app")
            if (app.length > 64 || !app.all { it.isAsciiLetterOrDigit() || it == '-' || it == '_' }) throw ParseError.InvalidField("app")
            val invite = required("invite")
            if (invite.length > 64 || !invite.all { it.isAsciiLetterOrDigit() || it == '-' }) throw ParseError.InvalidField("invite")
            val host = Discovery.normalizedHost(required("host"))
            if (!isDNSName(host)) throw ParseError.InvalidField("host")

            // A key that isn't one only costs the starter copy. The connector writes none for a group
            // invite, so a sign on one is someone else's.
            val sign = if (group) null else value("sign")?.takeIf { decodeSigningKey(it) != null }
            val link = InviteLink(
                control = control, key = key, owner = label(value("owner")) ?: "Someone", app = app, invite = invite,
                host = host, name = label(value("name")) ?: app, to = if (group) "" else label(value("to")) ?: "", sign = sign,
                group = if (group) true else null, isTrial = value("trial") == "1",
            )
            // Only Tailscale's own control server names networks under ts.net, or in development
            // the local one. Another's invite there would hold a real Tailscale app's host with a
            // starter, and the real invite would be refused as the same app.
            val domain = link.networkDomain
            if ((domain == "ts.net" || domain.endsWith(".ts.net")) && !link.usesTailscaleControl && !local) {
                throw ParseError.InsecureControl
            }
            return link
        }

        private fun decodeSigningKey(text: String): ByteArray? =
            if ('=' in text) null else runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull()?.takeIf { it.size == 32 }

        /**
         * Finds an invite in pasted text, for example the whole message the owner sent. Punctuation
         * after the link ends the sentence, not the link, whose last field is the version number.
         */
        fun parse(text: String, allowLocalHTTP: Boolean = isDebugBuild): InviteLink {
            val match = linkInText.find(text) ?: throw ParseError.NotAnInvite
            val link = match.value.trimEnd { it in ".,;:!?)]}" }
            return parse(uri(link) ?: throw ParseError.NotAnInvite, allowLocalHTTP)
        }

        /**
         * A display label: trimmed, without control characters, its line and paragraph separators
         * spaces, at most 64 characters as people see them. A character can carry any number of
         * combining marks, so only 16 code points a character are kept, and one cut short ends the
         * label. Null unless a character shows ([shows]), as a name of only fillers, spaces or variation selectors reads as none.
         */
        fun label(text: String?): String? {
            if (text == null) return null
            val visible = StringBuilder()
            text.codePoints().filter { !isHidden(it) }.limit(maxLabel * 16L).forEach { visible.appendCodePoint(if (it == 0x2028 || it == 0x2029) ' '.code else it) }
            val cleaned = visible.toString().trimmingWhitespaceAndNewlines()
            val kept = StringBuilder()
            val characters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(cleaned) }
            var start = characters.first()
            for (count in 0 until maxLabel) {
                val end = characters.next()
                if (end == BreakIterator.DONE) break
                val points = cleaned.codePointCount(start, end)
                kept.append(cleaned, start, cleaned.offsetByCodePoints(start, minOf(points, 16)))
                // Cut short, a character can end in a joiner that would take in the next one.
                if (points > 16) break
                start = end
            }
            return kept.toString().takeIf { it.codePoints().anyMatch(::shows) }
        }

        /**
         * A name typed for the connector, for a person, a group link or a group invite's guest, as
         * the connector takes it: trimmed, and at most 64 code points, which is what it counts.
         * Null for one it refuses: with no character that shows, a control character, a bidi
         * control that can make it read as another, a line or paragraph separator, "=?", which
         * apps would read as an encoded name, or a leading "-", which commands would read as an option.
         */
        fun guestName(text: String): String? {
            val name = text.trimmingWhitespaceAndNewlines()
            if (name.isEmpty() || name.codePointCount(0, name.length) > maxLabel || "=?" in name || name.startsWith("-")) return null
            return name.takeIf { name.codePoints().anyMatch(::shows) && name.codePoints().noneMatch(::isRefusedInName) }
        }

        /**
         * A character that shows, as the connector's nameKey counts them: not a format character,
         * a variation selector, one of Unicode's other default-ignorables (Hangul fillers among
         * them), a space or the blank braille pattern (U+2800), which it counts as one.
         */
        private fun shows(c: Int): Boolean = !ignorable(c) && !Character.isWhitespace(c) && !Character.isSpaceChar(c) && c != 0x85 && c != 0x2800

        /** A format character, a variation selector or one of Unicode's other default-ignorables: it doesn't show. */
        internal fun ignorable(c: Int): Boolean = Character.getType(c) == Character.FORMAT.toInt() || notShowing.any { c in it }

        private val notShowing = listOf(
            0x180B..0x180D, 0x180F..0x180F, 0xFE00..0xFE0F,
            0x034F..0x034F, 0x115F..0x1160, 0x17B4..0x17B5, 0x2065..0x2065, 0x3164..0x3164, 0xFFA0..0xFFA0,
            0xFFF0..0xFFF8, 0xE0000..0xE0FFF,
        )

        /** As the connector's validGuestName: a control character, any of Unicode's bidi controls, or a line or paragraph separator. */
        private fun isRefusedInName(c: Int): Boolean =
            Character.getType(c).toByte() in setOf(Character.CONTROL, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR) ||
                c == 0x061C || c == 0x200E || c == 0x200F || c in 0x202A..0x202E || c in 0x2066..0x2069

        /**
         * Control and invisible format characters, bidi overrides among them, which can make a
         * label read as something else. Not the joiners that emoji sequences and scripts such as
         * Persian and Hindi need (U+200C, U+200D), nor the tags in flags like England's.
         */
        private fun isHidden(codePoint: Int): Boolean = when (codePoint) {
            0x200C, 0x200D, in 0xE0020..0xE007F -> false
            else -> Character.getType(codePoint).let { it == Character.CONTROL.toInt() || it == Character.FORMAT.toInt() }
        }

        /**
         * A multi-label DNS name: letters, digits and hyphens, no port, and no IP address however
         * it's written, and no name for the phone itself (`app.localhost`), which it dials past the
         * node. A host whose last label is a number, decimal or hex, is an IPv4 address to URL
         * parsers (0x7f.0.0.1, 127.1 and 0177.0.0.1 are all 127.0.0.1 in Chromium).
         */
        fun isDNSName(host: String): Boolean {
            val labels = host.split('.')
            if (labels.size < 2 || host.length > 253 || numberLabel.matches(labels.last()) || NavigationPolicy.isLocalhostName(host.lowercase())) return false
            return labels.all { label ->
                label.isNotEmpty() && label.length <= 63 && !label.startsWith("-") && !label.endsWith("-") &&
                    label.all { it.isAsciiLetterOrDigit() || it == '-' }
            }
        }

        private val numberLabel = Regex("[0-9]*|0[xX][0-9a-fA-F]*")
    }
}

/** java.net.URI as its string, as iOS saves a URL. */
object URISerializer : KSerializer<URI> {
    override val descriptor = PrimitiveSerialDescriptor("com.snowyghost.ovenlight.URI", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: URI) = encoder.encodeString(value.toString())

    override fun deserialize(decoder: Decoder): URI {
        val text = decoder.decodeString()
        return uri(text) ?: throw SerializationException("not a URL: $text")
    }
}

/** The address, or null when it isn't one, as iOS's `URL(string:)` answers. */
internal fun uri(text: String): URI? = try {
    if (text.isEmpty()) null else URI(text)
} catch (_: Exception) {
    null
}

/** A link resolved against this one, as iOS's `URL(string:relativeTo:)` does: a base with no path counts as "/". */
internal fun URI.resolving(reference: String): URI? = try {
    val base = if (rawAuthority != null && rawPath.isNullOrEmpty()) resolve("/") else this
    when {
        // iOS reads an empty reference as no link at all.
        reference.isEmpty() -> null
        // java.net.URI drops `..` segments in time that grows with the square of their number,
        // and an icon's or manifest's address is never this long.
        reference.length > 2 * 1024 -> null
        // RFC 3986 keeps the base's path for a query alone, where java.net.URI drops its last segment.
        reference.startsWith("?") -> URI(base.toString().substringBefore('#').substringBefore('?') + reference)
        else -> base.resolve(reference)
    }
} catch (_: Exception) {
    null
}

/** The host without the brackets java.net.URI keeps around an IPv6 address, as iOS's `URL.host` gives it. */
internal val URI.bareHost: String?
    get() = host?.removeSurrounding("[", "]")

/** [text] as UTF-8, percent-encoded but for ASCII letters, digits and the characters in [keep]. */
internal fun percentEncoded(text: String, keep: String): String = buildString {
    for (byte in text.toByteArray(Charsets.UTF_8)) {
        val value = byte.toInt() and 0xFF
        val c = value.toChar()
        if (c.isAsciiLetterOrDigit() || c in keep) append(c) else append('%').append(HEX[value shr 4]).append(HEX[value and 0xF])
    }
}

private const val HEX = "0123456789ABCDEF"

/** Percent-decoded as UTF-8, or null when an escape is malformed or the bytes aren't UTF-8. */
internal fun removingPercentEncoding(text: String): String? {
    val bytes = ByteArrayOutputStream()
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '%') {
            if (i + 2 >= text.length) return null
            val high = hexDigit(text[i + 1])
            val low = hexDigit(text[i + 2])
            if (high < 0 || low < 0) return null
            bytes.write(high * 16 + low)
            i += 3
        } else {
            // The run up to the next escape whole, so a character outside the BMP keeps both halves.
            val end = text.indexOf('%', i).let { if (it < 0) text.length else it }
            bytes.write(text.substring(i, end).toByteArray(Charsets.UTF_8))
            i = end
        }
    }
    return try {
        strictUTF8(bytes.toByteArray())
    } catch (_: CharacterCodingException) {
        null
    }
}

/** The bytes as UTF-8 text, throwing on bytes that aren't UTF-8 rather than replacing them, as iOS's JSON decoder does. */
internal fun strictUTF8(bytes: ByteArray): String =
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()

/** Trimmed of Unicode white space and newlines, as iOS's `.whitespacesAndNewlines` trims. */
internal fun String.trimmingWhitespaceAndNewlines(): String = trim(Char::isWhitespaceOrNewline)

/** In iOS's `.whitespacesAndNewlines`. */
internal fun Char.isWhitespaceOrNewline(): Boolean =
    this in '\t'..'\r' || this == '\u0085' || Character.getType(this).let { type ->
        type == Character.SPACE_SEPARATOR.toInt() || type == Character.LINE_SEPARATOR.toInt() ||
            type == Character.PARAGRAPH_SEPARATOR.toInt()
    }

/** Trimmed of spaces and tabs, as iOS's `.whitespaces` trims. */
internal fun String.trimmingWhitespace(): String = trim { it == '\t' || Character.getType(it) == Character.SPACE_SEPARATOR.toInt() }

/** The text's first [count] characters as people see them: grapheme clusters, an emoji family or a flag counting once. */
internal fun String.graphemePrefix(count: Int): String {
    val breaks = BreakIterator.getCharacterInstance(Locale.ROOT)
    breaks.setText(this)
    var end = 0
    repeat(count) {
        val next = breaks.next()
        if (next == BreakIterator.DONE) return this
        end = next
    }
    return substring(0, end)
}

/** How many characters people see in the text (see [graphemePrefix]). */
internal fun String.graphemeCount(): Int {
    val breaks = BreakIterator.getCharacterInstance(Locale.ROOT)
    breaks.setText(this)
    var count = 0
    while (breaks.next() != BreakIterator.DONE) count++
    return count
}

private fun hexDigit(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}

private fun Char.isAsciiDigit() = this in '0'..'9'

private fun Char.isAsciiLetterOrDigit() = this in 'a'..'z' || this in 'A'..'Z' || isAsciiDigit()

private fun Char.isAsciiWhitespace() = this == ' ' || this in '\t'..'\r'
