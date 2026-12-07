package com.snowyghost.ovenlight

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A link in the connector's encoding (url.Values.Encode: spaces as "+", sorted keys), with the
 * escapes its golden file (connector/testdata/wire/invite-created.json) doesn't have.
 */
private const val connectorLink = "ovenlight://join?app=echo-board&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=echo-board.taildef456.ts.net" +
    "&invite=3f9a1c2b7e&key=tskey-auth-kX1abc-DEF%2Bghi&name=Echo+Board&owner=Riley&to=Sam+Lee&v=1"

/** The same invite as the App Link the connector sends: the fields in the fragment. */
private val universalLink = connectorLink.replace("ovenlight://join?", "https://ovenlight.app/join#")

/** A group invite: version 2, no `to`, and `group=1`. */
private val groupLink = connectorLink.replace("&to=Sam+Lee&v=1", "&group=1&v=2")

class InviteLinkTests {
    private fun parse(text: String, local: Boolean = false): InviteLink = InviteLink.parse(URI(text), allowLocalHTTP = local)

    private fun error(text: String, local: Boolean = false): InviteLink.ParseError? = try {
        InviteLink.parse(URI(text), allowLocalHTTP = local)
        null
    } catch (e: InviteLink.ParseError) {
        e
    }

    /** The connector's own link is read in `testDecodesEveryGoldenFileFromTheConnector`. */
    @Test
    fun testReadsTheConnectorsEscapes() {
        val link = parse(connectorLink)
        assertEquals("%2B is a literal plus", "tskey-auth-kX1abc-DEF+ghi", link.key)
        assertEquals("+ is a space", "Sam Lee", link.to)
        assertEquals("taildef456.ts.net", link.networkDomain)
        assertEquals("https://echo-board.taildef456.ts.net/", link.appURL.toString())
    }

    /**
     * A control server that isn't Tailscale's can't name its network under ts.net, where it would
     * hold a real Tailscale app's host with a starter copy.
     */
    @Test
    fun testAnInviteUnderTsNetNeedsTailscalesOwnControl() {
        val other = connectorLink.replace("https%3A%2F%2Fcontrolplane.tailscale.com", "https%3A%2F%2Fheadscale.example.net")
        assertEquals(InviteLink.ParseError.InsecureControl, error(other))
        assertEquals("only the local control is exempt", InviteLink.ParseError.InsecureControl, error(other, local = true))
        assertEquals("the apex itself", InviteLink.ParseError.InsecureControl, error(other.replace("taildef456.ts.net", "ts.net")))
        assertEquals("as normalized", InviteLink.ParseError.InsecureControl, error(other.replace("echo-board.taildef456.ts.net", "echo-board.TS.NET.")))
        val port = connectorLink.replace("controlplane.tailscale.com", "controlplane.tailscale.com%3A8443")
        assertEquals("another port of Tailscale's name isn't its server", InviteLink.ParseError.InsecureControl, error(port))
        parse(connectorLink)
        parse(connectorLink.replace("controlplane", "login"))
        parse(other.replace("taildef456.ts.net", "home.example.net"))
        parse(other.replace("taildef456.ts.net", "notts.net"))
    }

    @Test
    fun testReadsTheUniversalLink() {
        val link = parse(connectorLink)
        assertEquals(link, parse(universalLink))
        for (variant in listOf(
            "https://Ovenlight.APP/join#", "https://ovenlight.app/join.html#", "https://ovenlight.app/join/#",
            "https://open.ovenlight.app/join#",
        )) {
            val text = universalLink.replace("https://ovenlight.app/join#", variant)
            assertEquals(variant, link, parse(text))
        }
        assertTrue(InviteLink.isInvite(URI(universalLink)) && InviteLink.isInvite(URI(connectorLink)))
    }

    /** Android only: the join page hands an invite to an unverified App Link this way. */
    @Test
    fun testReadsTheAppSchemeWithTheFieldsInTheFragment() {
        val link = parse(connectorLink)
        val fragment = connectorLink.replace("ovenlight://join?", "ovenlight://join#")
        assertEquals(link, parse(fragment))
        assertTrue(InviteLink.isInvite(URI(fragment)))
        assertEquals("the query wins when both are there", link, parse(connectorLink + "#v=2"))
        assertEquals("no fields at all is incomplete", InviteLink.ParseError.MissingField("v"), error("ovenlight://join"))
        assertEquals("found in a message too", "3f9a1c2b7e", InviteLink.parse(text = "Open this: $fragment", allowLocalHTTP = false).invite)
        assertEquals("an empty address is none, as iOS's URL(string:) says", null, uri(""))
    }

    @Test
    fun testRefusesUniversalLinksFromElsewhere() {
        val fields = universalLink.split("#", limit = 2)[1]
        for (text in listOf(
            "https://evil.example/join#", "https://ovenlight.app.evil.example/join#",
            "https://www.ovenlight.app/join#", "https://open.ovenlight.app.evil.example/join#", "http://ovenlight.app/join#", "https://ovenlight.app:8443/join#",
            "https://ovenlight.app/ovenlight/join#", "https://ovenlight.app/joined#",
            "https://ovenlight.app/privacy#",
        )) {
            assertEquals(text, InviteLink.ParseError.NotAnInvite, error(text + fields))
        }
        assertEquals("the page itself, without an invite", InviteLink.ParseError.NotAnInvite, error("https://ovenlight.app/join"))
        assertEquals("fields the server would see", InviteLink.ParseError.NotAnInvite, error("https://ovenlight.app/join?$fields"))
        assertFalse(InviteLink.isInvite(URI("https://ovenlight.app/privacy")))
        // The old address is no longer an App Link, in a message or on its own.
        for (old in listOf("https://snowyghost.com/ovenlight/join#", "https://www.snowyghost.com/ovenlight/join#")) {
            assertEquals(old, InviteLink.ParseError.NotAnInvite, error(old + fields))
            assertThrows(InviteLink.ParseError::class.java) { InviteLink.parse(text = "Open this link: ${old + fields}", allowLocalHTTP = false) }
        }
    }

    @Test
    fun testFindsTheLinkInsideAMessage() {
        val message = "Riley shared Echo Board with you in Ovenlight. Install Ovenlight on your iPhone, then open this link there: $connectorLink\n"
        assertEquals("3f9a1c2b7e", InviteLink.parse(text = message, allowLocalHTTP = false).invite)
        val universal = "Riley shared Echo Board with you in Ovenlight. Open this link on your iPhone: $universalLink\n"
        assertEquals("3f9a1c2b7e", InviteLink.parse(text = universal, allowLocalHTTP = false).invite)
        // The join page on iPhone links Open in Ovenlight to the open host, so an address copied from there has it.
        val open = universal.replace("https://ovenlight.app/join#", "https://open.ovenlight.app/join#")
        assertEquals(InviteLink.parse(text = universal, allowLocalHTTP = false), InviteLink.parse(text = open, allowLocalHTTP = false))
        assertThrows(InviteLink.ParseError::class.java) { InviteLink.parse(text = "no link here", allowLocalHTTP = false) }
    }

    /** A sentence's punctuation after the link isn't read as part of its version. */
    @Test
    fun testALinkEndingASentenceKeepsItsVersion() {
        for (end in listOf(".", ",", ";", ":", "!", "?", ")", "]", "}", ").", "!)")) {
            assertEquals(end, "3f9a1c2b7e", InviteLink.parse(text = "Open this link ($connectorLink$end on your phone", allowLocalHTTP = false).invite)
            assertEquals(end, "3f9a1c2b7e", InviteLink.parse(text = "Open $universalLink$end", allowLocalHTTP = false).invite)
            // The pool writes trial before v, which still ends the link.
            val trial = InviteLink.parse(text = "Open ${universalLink.replace("&v=1", "&trial=1&v=1")}$end", allowLocalHTTP = false)
            assertEquals(end, "3f9a1c2b7e", trial.invite)
            assertTrue(end, trial.isTrial)
        }
    }

    /** Only `trial=1` marks a trial. Unsigned, it changes words only. A link with it still parses in full. */
    @Test
    fun testOnlyTrialOneMarksATrial() {
        val trial = parse(connectorLink.replace("&v=1", "&trial=1&v=1"))
        assertTrue(trial.isTrial)
        assertEquals(parse(connectorLink).copy(isTrial = true), trial)
        assertTrue("the holder's, as the pool writes it", parse(universalLink.replace("&to=Sam+Lee&v=1", "&trial=1&v=1")).isTrial)
        for (other in listOf("&trial=0&v=1", "&trial=yes&v=1", "&trial=&v=1", "&v=1")) {
            assertFalse(other, parse(connectorLink.replace("&v=1", other)).isTrial)
        }
    }

    @Test
    fun testChecksVersionControlAndRequiredFields() {
        assertEquals(InviteLink.ParseError.NotAnInvite, error("ovenlight://open?app=Coach"))
        assertEquals(InviteLink.ParseError.NotAnInvite, error("https://example.com/join?v=1"))
        assertEquals(InviteLink.ParseError.UnsupportedVersion, error(connectorLink.replace("&v=1", "&v=2")))
        assertEquals(InviteLink.ParseError.InsecureControl, error(connectorLink.replace("https%3A%2F%2F", "http%3A%2F%2F")))
        for (field in listOf("key", "app", "invite", "host", "control")) {
            val without = connectorLink.replace(Regex("""(^|[?&])$field=[^&]*"""), "$1")
            assertNotNull("missing $field", error(without))
        }
        assertEquals(
            InviteLink.ParseError.MissingField("key"),
            error(connectorLink.replace("key=tskey-auth-kX1abc-DEF%2Bghi", "key=")),
        )
    }

    /** On a tailnet with Tailnet Lock the connector sends the auth key wrapped for it, about 335 characters. */
    @Test
    fun testAnInviteKeyCanBeAsLongAsATailnetLockWrappedKey() {
        val authKey = "tskey-auth-" + "kMadeUpKeyCNTRL" + "-" + "madeup00".repeat(4)
        val wrapped = authKey + "--TL" + "0123456789abcdef".repeat(20).take(335 - authKey.length - 4)
        assertEquals(335, wrapped.length)
        assertEquals(wrapped, parse(connectorLink.replace("key=tskey-auth-kX1abc-DEF%2Bghi", "key=$wrapped")).key)
        assertEquals(
            InviteLink.ParseError.InvalidField("key"),
            error(connectorLink.replace("key=tskey-auth-kX1abc-DEF%2Bghi", "key=" + "a".repeat(1025))),
        )
    }

    /** The connector writes v last, so a link cut short loses it first: it's incomplete, not for a newer Ovenlight. */
    @Test
    fun testAnInviteMissingItsVersionIsIncomplete() {
        val cut = connectorLink.substringBefore("&to=")
        assertEquals(InviteLink.ParseError.MissingField("v"), error(cut))
        assertEquals("This link is incomplete. Ask for it again and copy the whole link.", error(cut)?.message)
        assertEquals(InviteLink.ParseError.MissingField("v"), error(connectorLink.replace("&v=1", "&v=")))
        assertEquals(InviteLink.ParseError.UnsupportedVersion, error(connectorLink.replace("&v=1", "&v=2")))
    }

    @Test
    fun testRefusesHostsThatArentNames() {
        // An IPv4 address however it's written: hex, octal, short and mixed forms are all one to Chromium.
        val addresses = listOf("10.0.0.1", "127.1", "0177.0.0.1", "0x7f.0.0.1", "0X7F.0.0.1", "0xa9.0xfe.0.1", "0x7f000001", "2130706433", "127.0.0.0x1", "127.0.0.1.")
        for (host in addresses + listOf("echo", "echo.ts.net%2Fpath", "echo.ts.net%3A8443", "-echo.ts.net", "ec%20ho.ts.net")) {
            assertEquals(host, InviteLink.ParseError.InvalidField("host"), error(connectorLink.replace("echo-board.taildef456.ts.net", host)))
        }
        // Numbers elsewhere in a name are fine.
        assertTrue(InviteLink.isDNSName("0x7f.e2e.ts.net"))
        assertTrue(InviteLink.isDNSName("app-1.tail0123.ts.net"))
        assertEquals(InviteLink.ParseError.InvalidField("app"), error(connectorLink.replace("app=echo-board", "app=..%2Fetc")))
    }

    /** The phone dials a localhost name itself, past the node. */
    @Test
    fun testAnInviteHostCantBeALocalhostName() {
        for (host in listOf("app.localhost", "a.b.localhost", "localhost.localdomain", "localhost6.localdomain6", "APP.LOCALHOST")) {
            assertEquals(host, InviteLink.ParseError.InvalidField("host"), error(connectorLink.replace("echo-board.taildef456.ts.net", host)))
        }
        assertTrue("a name that only contains it is fine", InviteLink.isDNSName("localhost.example.ts.net"))
        assertTrue(InviteLink.isDNSName("notlocalhost.ts.net"))
    }

    @Test
    fun testLocalHTTPControlOnlyForDevelopmentOnThisMachine() {
        // A Headscale names its network under its own domain, and ts.net only on this computer in development.
        val local = connectorLink.replace("https%3A%2F%2Fcontrolplane.tailscale.com", "http%3A%2F%2F127.0.0.1%3A18092")
            .replace("taildef456.ts.net", "home.example.net")
        assertEquals(InviteLink.ParseError.InsecureControl, error(local))
        assertEquals(18092, parse(local, local = true).control.port)
        val remote = connectorLink.replace("https%3A%2F%2Fcontrolplane.tailscale.com", "http%3A%2F%2Fevil.example")
        assertEquals(InviteLink.ParseError.InsecureControl, error(remote, local = true))
        val tailnet = connectorLink.replace("https%3A%2F%2Fcontrolplane.tailscale.com", "http%3A%2F%2F127.0.0.1%3A18092")
        assertEquals("a local control server names ts.net only in development", InviteLink.ParseError.InsecureControl, error(tailnet))
        assertEquals("taildef456.ts.net", parse(tailnet, local = true).networkDomain)
    }

    @Test
    fun testLabelsAreCleanedAndBounded() {
        val long = "x".repeat(100)
        val link = parse(
            connectorLink.replace("owner=Riley", "owner=%0ARi%07ley+")
                .replace("to=Sam+Lee", "to=$long")
                .replace("name=Echo+Board", "name="),
        )
        assertEquals("Riley", link.owner)
        assertEquals(InviteLink.maxLabel, link.to.graphemeCount())
        assertEquals("the slug stands in for a missing name", "echo-board", link.name)
    }

    /** A label shows on one line: Unicode's line and paragraph separators would break it. */
    @Test
    fun testAnInviteLabelTurnsLineAndParagraphSeparatorsIntoSpaces() {
        assertEquals("Sam Lee", InviteLink.label("Sam\u2028Lee"))
        assertEquals("Book Club", InviteLink.label("Book\u2029Club"))
        assertEquals("trimmed at the ends", "Sam Lee", InviteLink.label("\u2028Sam\u2029Lee\u2029"))
    }

    /** Counted in grapheme clusters with java.text.BreakIterator, as Swift counts characters. */
    @Test
    fun testLabelsKeepTheJoinersEmojiAndScriptsNeed() {
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 Family"
        assertEquals(family, InviteLink.label(family))
        assertEquals("Persian keeps its zero-width non-joiner", "می\u200Cخواهم", InviteLink.label("می\u200Cخواهم"))
        val england = "\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC62\uDB40\uDC65\uDB40\uDC6E\uDB40\uDC67\uDB40\uDC7F Club"
        assertEquals(england, InviteLink.label(england))
        assertEquals(
            "bidi controls and invisible characters go",
            "BanknigoL Pay",
            InviteLink.label("Bank\u202EnigoL\u202C \u2066Pay\u2069\u200F\u200B\uFEFF"),
        )
        assertEquals("counted as people see them", InviteLink.maxLabel, InviteLink.label(family.repeat(30))?.graphemeCount())
        val marked = InviteLink.label("G" + "\u0301".repeat(100_000) + "arden")
        assertEquals("a character's marks are read only so far", 16, marked?.codePointCount(0, marked.length))
        assertEquals(
            "each character keeps 16 code points, and one cut ends the label",
            "G" + "\u0301".repeat(15), InviteLink.label("G" + "\u0301".repeat(1_000) + "arden"),
        )
        val thumbs = "\ud83d\udc4d"
        assertEquals(
            "a cut character ending in a joiner took in the next",
            thumbs + "\u0301".repeat(14) + "\u200d", InviteLink.label(thumbs + "\u0301".repeat(14) + "\u200d" + thumbs.repeat(11)),
        )
    }

    /**
     * A name a link, a claim or a connector gives must show: one that reads as nothing stands in
     * as if missing, as `guestName` refuses it.
     */
    @Test
    fun testALabelWithNoVisibleCharacterIsMissing() {
        for (invisible in listOf("\u3164", "\u2800", "\u115f", "\ufe0f", "\u200d", "\udb40\udc67\udb40\udc7f", "\u200b \u3164")) {
            assertNull("no visible character: ${invisible.codePoints().toArray().joinToString { it.toString(16) }}", InviteLink.label(invisible))
        }
        val link = parse(connectorLink.replace("owner=Riley", "owner=%E3%85%A4").replace("name=Echo+Board", "name=%E2%A0%80"))
        assertEquals("Someone", link.owner)
        assertEquals("echo-board", link.name)
    }

    @Test
    fun testControlServerAndNetwork() {
        val link = parse(connectorLink)
        assertTrue(link.usesTailscaleControl)
        val other = parse(connectorLink.replace("controlplane.tailscale.com", "hs.example.com").replace("taildef456.ts.net", "home.example.net"))
        assertFalse(other.usesTailscaleControl)

        assertTrue(link.isNetwork("Taildef456.ts.net."))
        assertFalse("the key led to another network", link.isNetwork("tail0000.ts.net"))
        assertFalse(link.isNetwork(""))
        assertFalse(link.isNetwork(null))
    }

    @Test
    fun testAJoinLeavesOnlyANetworkItJustJoinedAndProvablyWrong() {
        val link = parse(connectorLink)
        assertEquals(Claim.Landing.InNetwork, Claim.landing(link, suffix = "taildef456.ts.net", registeredNow = true))
        assertEquals(Claim.Landing.Elsewhere(leave = true), Claim.landing(link, suffix = "tail0000.ts.net", registeredNow = true))
        assertEquals(
            "a node that joined before keeps its login and the owner's other apps",
            Claim.Landing.Elsewhere(leave = false),
            Claim.landing(link, suffix = "tail0000.ts.net", registeredNow = false),
        )
        for (registered in listOf(true, false)) {
            assertEquals("a node that couldn't say retries", Claim.Landing.Unknown, Claim.landing(link, suffix = null, registeredNow = registered))
            assertEquals(Claim.Landing.Unknown, Claim.landing(link, suffix = "", registeredNow = registered))
        }
        assertTrue(JoinError.Network.isRetryable)
    }

    @Test
    fun testReadsAGroupLinkInBothForms() {
        val link = parse(groupLink)
        assertTrue(link.isGroup)
        assertEquals("a group invite is for no one in particular", "", link.to)
        assertEquals("3f9a1c2b7e", link.invite)
        assertEquals(link, parse(groupLink.replace("ovenlight://join?", "https://ovenlight.app/join#")))
        assertFalse(parse(connectorLink).isGroup)
    }

    /** The connector writes no starter for a group invite, so a sign someone added to the link opens none. */
    @Test
    fun testAGroupLinkCarriesNoSign() {
        val sign = "&sign=tvnueX3C7jpU8KK3qvBfQ666-HH8gQTTXRYK_-rs_jE"
        val link = parse(groupLink + sign)
        assertNull("the connector writes no starter for a group invite", link.sign)
        assertNull(link.signingKey)
        assertNotNull("a personal link keeps its sign", parse(connectorLink + sign).signingKey)
    }

    @Test
    fun testVersion2IsReadOnlyAsAGroup() {
        assertEquals(InviteLink.ParseError.UnsupportedVersion, error(groupLink.replace("group=1&", "")))
        assertEquals(InviteLink.ParseError.UnsupportedVersion, error(groupLink.replace("group=1", "group=0")))
        assertEquals(InviteLink.ParseError.UnsupportedVersion, error(groupLink.replace("v=2", "v=3")))
        assertFalse("version 1 is never a group", parse(connectorLink.replace("&v=1", "&group=1&v=1")).isGroup)
    }

    /** A typed name passes only as the connector takes it, so Join, Create and Move stay off for one it would refuse after the screen lock. */
    @Test
    fun testATypedNameIsOneTheConnectorTakes() {
        assertEquals("Annie B", InviteLink.guestName("  Annie B \n"))
        assertNull(InviteLink.guestName(" \n "))
        assertNull("a control character", InviteLink.guestName("An\u0007nie"))
        assertNull("read by apps as an encoded name", InviteLink.guestName("Annie =?utf-8?b?Qm9i?="))
        for (dashed in listOf("-Sam", " -Sam")) assertNull("read by commands as an option", InviteLink.guestName(dashed))
        assertEquals("a dash past the start stays", "Sam-Lee", InviteLink.guestName("Sam-Lee"))
        for (invisible in listOf("\u3164", "\u200B", "\u2060\u2060", "\uFE0F\u00A0\u3000", "\u2800\u2800")) {
            assertNull("no visible character", InviteLink.guestName(invisible))
        }
        assertEquals("a joiner beside a visible one stays", "Ki\u200Bm", InviteLink.guestName("Ki\u200Bm"))
        for (bidi in listOf(0x061C, 0x200E, 0x200F, 0x202A, 0x202E, 0x2066, 0x2069, 0x2028, 0x2029)) {
            assertNull(bidi.toString(16), InviteLink.guestName("Ann" + String(Character.toChars(bidi)) + "ie"))
        }
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        val name = InviteLink.guestName(family.repeat(12) + "Kim")!!
        assertEquals("emoji joiners stay, and count as the connector counts", 63, name.codePointCount(0, name.length))
        val four = family + "\u200D\uD83D\uDC66"
        assertNull("27 characters, but 69 code points", InviteLink.guestName(four.repeat(7) + "a".repeat(20)))
    }

    /**
     * Join, Create and Move say why they wait for a name the connector refuses, and say
     * nothing while none is typed or for one it takes.
     */
    @Test
    fun testARefusedNameSaysWhy() {
        for (refused in listOf("a".repeat(65), "An\u0007nie", "\u200B", "Annie =?utf-8?b?Qm9i?=")) {
            assertEquals(refused, ConnectionCopy.nameRefused, ConnectionCopy.nameProblem(refused))
        }
        assertEquals(ConnectionCopy.nameDash, ConnectionCopy.nameProblem("-Sam"))
        for (taken in listOf("", " \n ", "Annie B", "a".repeat(64))) {
            assertNull(taken, ConnectionCopy.nameProblem(taken))
        }
    }

    @Test
    fun testParseErrorsHaveNeutralMessages() {
        val errors = listOf(
            InviteLink.ParseError.NotAnInvite, InviteLink.ParseError.UnsupportedVersion, InviteLink.ParseError.InsecureControl,
            InviteLink.ParseError.MissingField("key"), InviteLink.ParseError.InvalidField("host"),
        )
        for (message in errors.map { it.message }) CopyRules.assertNeutral(message)
    }

    /** Android only: a character outside the BMP, written raw, decodes whole, as Swift's removingPercentEncoding does. */
    @Test
    fun testARawEmojiSurvivesDecoding() {
        assertEquals("\uD83C\uDF73 Pantry", removingPercentEncoding("\uD83C\uDF73%20Pantry"))
        assertEquals("Riley \uD83C\uDF73", parse(connectorLink.replace("owner=Riley", "owner=Riley+\uD83C\uDF73")).owner)
    }
}
