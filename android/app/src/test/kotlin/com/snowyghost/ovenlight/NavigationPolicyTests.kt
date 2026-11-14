package com.snowyghost.ovenlight

import java.net.URI
import java.net.URLEncoder
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationPolicyTests {
    private val host = "alex-mac.example.ts.net"
    private val appURL = URI("https://$host/")

    private fun decide(text: String, mainFrame: Boolean = true, tapped: Boolean = false): NavigationPolicy.Decision =
        NavigationPolicy.decide(URI(text), appURL = appURL, isMainFrame = mainFrame, tapped = tapped, NavigationPolicy.tailscalePages, inStarter = false)

    /** Whether [check] takes [text] as production reads a page's address (NavigationPolicy.pageURI), where one it can't read is refused. */
    private fun takes(check: (URI) -> Boolean, text: String): Boolean = NavigationPolicy.pageURI(text)?.let(check) == true

    /** Links Fix with Claude never hands to Claude's app. */
    private val notTheComposer = listOf(
        "http://claude.ai/new?q=x", "https://claude.ai.evil.com/new?q=x", "https://claude.ai:444/new?q=x",
        "https://user@claude.ai/new?q=x", "https://claude.ai/new/x?q=x", "https://claude.ai/?q=x", "https://www.claude.ai/new?q=x",
        "https://evil.com/new?q=x", "intent://claude.ai/new?q=x",
    )

    /** The box page's Add to Claude, built as connect.js builds it: the box's MCP URL with the code as its last segment, encodeURIComponent'd. */
    private fun connectorAdd(box: String = "https://claude-y.tail1234.ts.net/mcp/123456", prefix: String = "https://claude.ai/customize/connectors?", query: String? = null): String =
        prefix + (query ?: "modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=" + URLEncoder.encode(box, "UTF-8"))

    private val box = URLEncoder.encode("https://claude-y.tail1234.ts.net/mcp/123456", "UTF-8")

    /** The app the page is of: a node on the tailnet of [connectorAdd]'s connector. */
    private val tailnetApp = "app-x.tail1234.ts.net"

    /** The box's TestBoxConnectorURL cases (connector/box_signin_test.go): a connectorUrl, and whether a box could have it. The iPhone runs the same table. */
    private val boxConnectorURLs = listOf(
        "https://claude1.tail1234.ts.net/mcp" to true,
        "https://claude1.tail1234.ts.net/mcp/123456" to true,
        "https://box.example.ts.net/mcp/k7q2_ab-c" to true,
        "https://Claude1.Tail1234.TS.NET/mcp/123456" to true,
        "HTTPS://claude1.tail1234.ts.net/mcp" to false,
        "Https://claude1.tail1234.ts.net/mcp" to false,
        "http://claude1.tail1234.ts.net/mcp" to false,
        "https:claude1.tail1234.ts.net/mcp" to false,
        "https:///mcp" to false,
        "https://claude1.tail1234.ts.net:443/mcp" to false,
        "https://claude1.tail1234.ts.net:8443/mcp" to false,
        "https://claude1.tail1234.ts.net:/mcp" to false,
        "https://user@claude1.tail1234.ts.net/mcp" to false,
        "https://u:p@claude1.tail1234.ts.net/mcp" to false,
        "https://ts.net/mcp" to false,
        "https://.ts.net/mcp" to false,
        "https://-x.tail1234.ts.net/mcp" to false,
        "https://x-.tail1234.ts.net/mcp" to false,
        "https://a..ts.net/mcp" to false,
        "https://claude1.tail1234.ts.net.evil.com/mcp" to false,
        "https://evil.example/mcp" to false,
        "https://claude1.tail1234.ts.net" to false,
        "https://claude1.tail1234.ts.net/" to false,
        "https://claude1.tail1234.ts.net/mcpx" to false,
        "https://claude1.tail1234.ts.net/MCP" to false,
        "https://claude1.tail1234.ts.net/mcp/" to false,
        "https://claude1.tail1234.ts.net/mcp/123456/" to false,
        "https://claude1.tail1234.ts.net/mcp/a/b" to false,
        "https://claude1.tail1234.ts.net/mcp/%31%32" to false,
        "https://claude1.tail1234.ts.net/mcp/%2e%2e" to false,
        "https://claude1.tail1234.ts.net/mcp/." to false,
        "https://claude1.tail1234.ts.net/mcp/.." to false,
        "https://claude1.tail1234.ts.net/mcp/../x" to false,
        "https://claude1.tail1234.ts.net/mcp?x=1" to false,
        "https://claude1.tail1234.ts.net/mcp?" to false,
        "https://claude1.tail1234.ts.net/mcp#x" to false,
        "https://claude1.tail1234.ts.net/mcp#" to false,
        " https://claude1.tail1234.ts.net/mcp" to false,
        "https://claude1.tail1234.ts.net/mcp\n" to false,
        "" to false,
    )

    /**
     * The phones' own cases beside the box table, the same on both phones, none taken: a
     * connectorUrl value as the link carries it, escaped twice to leave the host or path once
     * undone, an empty label, a query or fragment, or an escaped line break.
     */
    private val phoneOnlyConnectorURLs = listOf(
        "https%3A%2F%2Fevil.com%2523.ts.net%2Fmcp", "https%3A%2F%2Fevil.com%2540.ts.net%2Fmcp",
        "https%3A%2F%2Fevil.com%252F.ts.net%2Fmcp", "https%3A%2F%2Fevil.com%253F.ts.net%2Fmcp",
        "https%3A%2F%2Fevil.com%255C.ts.net%2Fmcp", "https%3A%2F%2F.ts.net%2Fmcp",
        "https%3A%2F%2Fbox.example.ts.net%2Fmcp%3Fx%3D1", "https%3A%2F%2Fbox.example.ts.net%2Fmcp%23x",
        "https%3A%2F%2Fbox.example.ts.net%2Fmcp%2F123456%0A",
    )

    /** Links Add to Claude never hands to Claude's app: anywhere but the connectors page, any other query, any address a box couldn't have. */
    private val notOurConnectorAdd = listOf(
        connectorAdd(prefix = "http://claude.ai/customize/connectors?"), connectorAdd(prefix = "https://claude.ai.evil.com/customize/connectors?"),
        connectorAdd(prefix = "https://claude.ai:444/customize/connectors?"), connectorAdd(prefix = "https://user@claude.ai/customize/connectors?"),
        connectorAdd(prefix = "https://claude.ai/customize/connectors/x?"), connectorAdd() + "#x",
        connectorAdd(query = "modal=add-connector&connectorName=Ovenlight&connectorUrl=$box"),
        connectorAdd(query = "modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=$box&step=1"),
        connectorAdd(query = "modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=$box&x=1"),
        connectorAdd(query = "modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=$box&connectorUrl=$box"),
        connectorAdd(query = "modal=add-custom-connector&modal=add-custom-connector&connectorUrl=$box"),
        connectorAdd(query = "modal=add-custom-connector&connectorName=Other&connectorUrl=$box"),
        connectorAdd(query = "modal=add-custom-connector&connectorName=Ovenlight"),
        "https://claude.ai/customize/connectors",
    ) + boxConnectorURLs.filterNot { it.second }.map { connectorAdd(it.first) }

    /** Fix with Claude goes to Claude's app only for Claude's own composer: https, claude.ai exactly, /new exactly, no port or user. */
    @Test
    fun testOnlyClaudesComposerOpensInClaude() {
        assertTrue(takes(NavigationPolicy::isClaudeComposer, "https://claude.ai/new?q=x"))
        assertTrue(takes(NavigationPolicy::isClaudeComposer, "https://claude.ai/new"))
        assertTrue("https's own port, which pageURI drops", takes(NavigationPolicy::isClaudeComposer, "https://claude.ai:443/new?q=x"))
        for (text in notTheComposer) {
            assertFalse(text, takes(NavigationPolicy::isClaudeComposer, text))
        }
    }

    /** Add to Claude goes to Claude's app only as the box page builds it: three keys once each, and a box's own .ts.net /mcp address. */
    @Test
    fun testOnlyOurConnectorAddOpensInClaude() {
        assertEquals("https://claude.ai/customize/connectors?modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=https%3A%2F%2Fclaude-y.tail1234.ts.net%2Fmcp%2F123456", connectorAdd())
        assertTrue(takes({ NavigationPolicy.isClaudeConnectorAdd(it, tailnetApp) }, connectorAdd()))
        assertTrue(takes({ NavigationPolicy.isClaudeConnectorAdd(it, tailnetApp) }, connectorAdd(query = "connectorUrl=$box&connectorName=Ovenlight&modal=add-custom-connector")))
        assertEquals(
            "the box's own pattern text, connector/box_signin.go:44",
            """^https:\/\/(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+[Tt][Ss]\.[Nn][Ee][Tt]\/mcp(?:\/[A-Za-z0-9_-]+)?$""",
            NavigationPolicy.boxConnectorURL.pattern,
        )
        assertEquals(40, boxConnectorURLs.size)
        for ((raw, passes) in boxConnectorURLs) {
            // Each address with an app on its own tailnet.
            val tailnet = runCatching { URI(raw).host }.getOrNull().orEmpty().split(".").takeLast(3).joinToString(".")
            assertEquals(raw, passes, takes({ NavigationPolicy.isClaudeConnectorAdd(it, "app-x.$tailnet") }, connectorAdd(raw)))
        }
        val phoneOnly = phoneOnlyConnectorURLs.map { connectorAdd(query = "modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=$it") }
        for (text in notOurConnectorAdd + phoneOnly) {
            for (appHost in listOf(tailnetApp, "app-x.example.ts.net", "evil.com")) {
                assertFalse(text, takes({ NavigationPolicy.isClaudeConnectorAdd(it, appHost) }, text))
            }
        }
    }

    /** A connector add opens Claude's app only for a node on the tailnet of the page's own app, itself a node under ts.net: where a box's Claude node sits beside its app. */
    @Test
    fun testAConnectorAddOpensInClaudeOnlyOnTheAppsTailnet() {
        fun opens(box: String, from: String = tailnetApp) = takes({ NavigationPolicy.isClaudeConnectorAdd(it, from) }, connectorAdd(box))
        assertTrue(opens("https://claude-y.tail1234.ts.net/mcp/123456"))
        assertTrue(opens("https://CLAUDE-Y.Tail1234.TS.NET/mcp"))
        assertTrue(opens("https://claude-y.tail1234.ts.net/mcp", from = "app-x.tail1234.ts.net."))
        assertTrue(opens("https://claude-y.tail1234.ts.net/mcp", from = "APP-X.TAIL1234.TS.NET"))
        assertTrue("a deeper name on the same tailnet", opens("https://a.claude-y.tail1234.ts.net/mcp"))
        assertFalse("another tailnet, a Funnel name", opens("https://evil.tail9999.ts.net/mcp"))
        assertFalse(opens("https://evil-tail1234.ts.net/mcp"))
        assertFalse(opens("https://eviltail1234.ts.net/mcp"))
        assertFalse("the tailnet's own name, no node", opens("https://tail1234.ts.net/mcp"))
        for (appHost in listOf("100.101.102.103", "localhost", "192.168.1.20", "10.0.2.2", "app-x.example.com", "ts.net", "x.ts.net", "tail1234.ts.net", ".tail1234.ts.net", "", "app-x.tail1234.ts.net.evil.com", "app-x..ts.net")) {
            assertFalse(appHost, opens("https://claude-y.tail1234.ts.net/mcp", from = appHost))
        }
        assertTrue("the composer, whatever the app's host", takes({ NavigationPolicy.opensInClaude(it, "100.101.102.103") }, "https://claude.ai/new?q=x"))
    }

    /** One question for the hand-off to Claude's app: the composer or our connector add, and nothing either refuses. */
    @Test
    fun testOpensInClaudeIsTheComposerOrTheConnectorAdd() {
        assertTrue(takes({ NavigationPolicy.opensInClaude(it, tailnetApp) }, "https://claude.ai/new?q=x"))
        assertTrue(takes({ NavigationPolicy.opensInClaude(it, tailnetApp) }, connectorAdd()))
        for (text in notTheComposer + notOurConnectorAdd) {
            assertFalse(text, takes({ NavigationPolicy.opensInClaude(it, tailnetApp) }, text))
        }
    }

    /**
     * A link for Claude goes to Claude's app only on the person's navigation (a redirect, or a POST's,
     * carries no gesture and counts as the request that started its chain did), the person's own tap on the page under
     * 10 s old, and the page on top (PageEdges.mayRaise). Anything else takes the tab, with its asks.
     */
    @Test
    fun testOnlyAFreshTouchOnTopHandsToClaude() {
        val touch = 50_000L
        assertTrue("a tap on Add to Claude", handsToClaude(tapped = true, onTop = true, lastTap = touch, now = touch + 300))
        assertTrue("a box page's form POST, then its redirect", handsToClaude(tapped = true, onTop = true, lastTap = touch, now = touch + 9_999))
        assertFalse("a script's click with no touch", handsToClaude(tapped = true, onTop = true, lastTap = null, now = touch))
        assertFalse("a script's timer after a touch", handsToClaude(tapped = false, onTop = true, lastTap = touch, now = touch + 300))
        assertFalse("a touch gone stale", handsToClaude(tapped = true, onTop = true, lastTap = touch, now = touch + 10_000))
        assertFalse("not in front, or under Ovenlight's own", handsToClaude(tapped = true, onTop = false, lastTap = touch, now = touch + 300))
    }

    @Test
    fun testTheAppsOwnOriginStaysInApp() {
        assertEquals(NavigationPolicy.Decision.Allow, decide("https://alex-mac.example.ts.net/cards"))
        assertEquals(NavigationPolicy.Decision.Allow, decide("https://Alex-Mac.example.ts.net.:443/cards"))
    }

    /** Another port or scheme of the app's computer, such as its node's admin API, is another site, and a tailnet name is refused rather than looked up in public DNS. */
    @Test
    fun testAnotherPortOfTheAppsComputerIsAnotherSite() {
        for (text in listOf("https://alex-mac.example.ts.net:8443/api/apps", "http://alex-mac.example.ts.net/cards")) {
            assertEquals(text, NavigationPolicy.Decision.Refuse, decide(text))
        }
        assertEquals(NavigationPolicy.Decision.Refuse, decide("blob:https://alex-mac.example.ts.net:8443/6f1c"))
    }

    /** Addresses Chromium writes that java.net.URI refuses as written: read through OkHttp, they stay in the app. */
    @Test
    fun testChromiumsAddressesStayInTheApp() {
        for (suffix in listOf("/?q={%22a%22:1}", "/?a|b", "/?x^y", "/a[0]", "/?q=\"x\"", "/p#a#b")) {
            val text = "https://alex-mac.example.ts.net$suffix"
            val url = NavigationPolicy.pageURI(text)
            assertNotNull(text, url)
            assertEquals(text, NavigationPolicy.Decision.Allow, NavigationPolicy.decide(url!!, appURL, isMainFrame = true, tapped = false, NavigationPolicy.tailscalePages, inStarter = false))
        }
        assertEquals(
            "another site's stays another site's",
            NavigationPolicy.Decision.OpenExternally(NavigationPolicy.pageURI("https://forms.example.com/?a|b")!!),
            NavigationPolicy.decide(NavigationPolicy.pageURI("https://forms.example.com/?a|b")!!, appURL, isMainFrame = true, tapped = false, NavigationPolicy.tailscalePages, inStarter = false),
        )
        assertEquals("forms.example.com", NavigationPolicy.pageURI("https://forms.example.com/?a|b")?.host)
        assertEquals(URI("blob:https://alex-mac.example.ts.net/6f1c"), NavigationPolicy.pageURI("blob:https://alex-mac.example.ts.net/6f1c"))
        assertNull("anything else unreadable is refused", NavigationPolicy.pageURI("mailto:a b|c"))
        for (text in listOf("https://u%zz@alex-mac.example.ts.net/", "https://u%@alex-mac.example.ts.net/")) {
            assertNull("refused, not thrown: $text", NavigationPolicy.pageURI(text))
        }
        for (text in listOf("https://alex-mac{.example.ts.net/", "https://a{b.example.com/", "https://a%7Bb.example.com/")) {
            assertNull("HttpUrl would name another host: $text", NavigationPolicy.pageURI(text))
        }
        assertEquals("[fd7a::1]", NavigationPolicy.pageURI("https://[fd7a::1]/a|b")?.host)
    }

    @Test
    fun testOtherHostLeavesAppButIframesLoad() {
        val url = URI("https://accounts.google.com/o/oauth2")
        assertEquals(NavigationPolicy.Decision.OpenExternally(url), decide(url.toString()))
        assertEquals(NavigationPolicy.Decision.Allow, decide(url.toString(), mainFrame = false))
    }

    /** A page can't raise Tailscale's approval page, or reach this phone's own network or a tailnet name, in the browser Ovenlight's sign-in used. */
    @Test
    fun testPagesCantOpenTailscaleSignInOrLocalAddresses() {
        val appURL = URI("https://app.tail1234.ts.net/")
        fun decide(text: String, tapped: Boolean) = NavigationPolicy.decide(URI(text), appURL, isMainFrame = true, tapped = tapped, NavigationPolicy.tailscalePages, inStarter = false)
        for (tapped in listOf(false, true)) {
            for (text in listOf(
                "https://login.tailscale.com/a/abc123", "https://controlplane.tailscale.com/", "https://Login.Tailscale.com./a/abc123",
                "https://console.tailscale.com/admin/machines",
                "http://192.168.1.1/apply.cgi", "http://10.0.0.1/", "http://172.16.0.1/", "http://169.254.169.254/", "http://0.0.0.0/",
                "http://127.0.0.1:8080/", "http://2130706433/", "http://0x7f.1/", "http://0177.0.0.1/", "http://localhost:3000/", "http://LOCALHOST./",
                "http://app.localhost/", "http://localhost.localdomain:3000/", "http://LocalHost6:8080/", "http://localhost6.localdomain6/",
                "http://ip6-localhost/", "http://ip6-loopback/", "http://[::1]/", "http://[fe80::1]/", "http://[fd7a:115c:a1e0::1]/", "http://[::ffff:192.168.1.1]/",
                "https://100.101.102.103/", "http://100.64.0.1/",
                // NAT64 spellings of loopback, 10.0.0.1, 192.168.1.1 and 100.64.0.1.
                "http://[64:ff9b::7f00:1]/", "http://[64:ff9b::a00:1]/", "http://[64:ff9b::c0a8:101]/", "http://[64:ff9b::6440:1]/",
                // The IPv4-compatible forms, ::a.b.c.d: loopback, 10.0.0.1, 192.168.1.1 and 100.64.0.1, and :: and ::1.
                "http://[::7f00:1]/", "http://[::a00:1]/", "http://[::c0a8:101]/", "http://[::6440:1]/", "http://[::]/", "http://[::2]/",
                // The IPv4-translated forms, ::ffff:0:a.b.c.d, of the same four, and of 0.0.0.0.
                "http://[::ffff:0:7f00:1]/", "http://[::ffff:0:10.0.0.1]/", "http://[::ffff:0:c0a8:101]/", "http://[::ffff:0:6440:1]/", "http://[::ffff:0:0:0]/",
                // Names only the local network answers.
                "http://printer.local/", "http://Router.LOCAL./", "http://nas.home.arpa:5000/", "http://home.arpa/",
                // The browser would look a tailnet name up in public DNS, and another port of the app's own host is another site.
                "https://budget.tail1234.ts.net/", "https://app.tail1234.ts.net:8443/api/apps", "https://Other.Tail9.TS.net./", "https://ts.net/",
            )) {
                assertEquals("$text tapped=$tapped", NavigationPolicy.Decision.Refuse, decide(text, tapped))
            }
            for (text in listOf("https://example.com/", "https://app.ts.net.example.com/", "https://notts.net/", "http://172.32.0.1/", "http://100.128.0.1/", "http://8.8.8.8/", "https://notlocalhost.com/", "http://[64:ff9b::808:808]/", "http://[::808:808]/", "http://[::ffff:0:808:808]/", "https://local.example.com/", "https://notlocal/", "https://home.arpa.example.com/")) {
                assertEquals("$text tapped=$tapped", NavigationPolicy.Decision.OpenExternally(URI(text)), decide(text, tapped))
            }
        }
        val custom = NavigationPolicy.decide(
            URI("https://Headscale.Example.org.:8443/a/abc"), appURL, isMainFrame = true, tapped = false, controlHosts = setOf("headscale.example.org"), inStarter = false,
        )
        assertEquals("a custom control server is as much a sign-in page", NavigationPolicy.Decision.Refuse, custom)
        assertEquals(
            "frames still load",
            NavigationPolicy.Decision.Allow,
            NavigationPolicy.decide(URI("https://login.tailscale.com/a/abc123"), appURL, isMainFrame = false, tapped = false, NavigationPolicy.tailscalePages, inStarter = false),
        )
    }

    /** RFC 8215's local-use NAT64 range, 64:ff9b:1::/48, is a network's own prefix, whatever IPv4 address it carries: refused, as the well-known range is for local and tailnet ones. */
    @Test
    fun testLocalUseNAT64AddressesAreRefused() {
        val appURL = URI("https://app.tail1234.ts.net/")
        for (text in listOf(
            "http://[64:ff9b:1::7f00:1]/", "http://[64:ff9b:1::808:808]/", "http://[64:ff9b:1:ffff:ffff:ffff:ffff:ffff]/",
            "http://[64:ff9b:1::]/", "http://[64:ff9b:1:0:0:0:a00:1]/",
        )) {
            for (tapped in listOf(false, true)) {
                assertEquals("$text tapped=$tapped", NavigationPolicy.Decision.Refuse, NavigationPolicy.decide(URI(text), appURL, isMainFrame = true, tapped = tapped, NavigationPolicy.tailscalePages, inStarter = false))
            }
        }
        // The prefix on either side of it is no one's local use.
        for (text in listOf("http://[64:ff9b:2::808:808]/", "http://[64:ff9b::1:0:808:808]/")) {
            assertEquals(text, NavigationPolicy.Decision.OpenExternally(URI(text)), NavigationPolicy.decide(URI(text), appURL, isMainFrame = true, tapped = true, NavigationPolicy.tailscalePages, inStarter = false))
        }
    }

    /** A starter copy (an invite still being claimed) is the invite's signed page: it sends nothing out through a Custom Tab or another app. */
    @Test
    fun testAStarterOpensNoOtherSite() {
        val leave = "https://attacker.example/c?d=x"
        val call = "mailto:a@example.com"
        fun decide(text: String, inStarter: Boolean) =
            NavigationPolicy.decide(URI(text), appURL, isMainFrame = true, tapped = true, NavigationPolicy.tailscalePages, inStarter = inStarter)
        assertEquals(NavigationPolicy.Decision.Refuse, decide(leave, inStarter = true))
        assertEquals(NavigationPolicy.Decision.Refuse, decide(call, inStarter = true))
        assertEquals(NavigationPolicy.Decision.OpenExternally(URI(leave)), decide(leave, inStarter = false))
        assertEquals(NavigationPolicy.Decision.OpenExternally(URI(call)), decide(call, inStarter = false))
        assertEquals(NavigationPolicy.Decision.Allow, decide("https://$host/", inStarter = true))
    }

    @Test
    fun testOtherAppsOpenOnlyFromATapInTheMainFrame() {
        val mail = URI("mailto:me@example.com")
        assertEquals(NavigationPolicy.Decision.OpenExternally(mail), decide(mail.toString(), tapped = true))
        assertEquals("a script can't open other apps", NavigationPolicy.Decision.Refuse, decide(mail.toString()))
        assertEquals("nor can a frame", NavigationPolicy.Decision.Refuse, decide(mail.toString(), mainFrame = false, tapped = true))
        assertEquals(NavigationPolicy.Decision.Allow, decide("about:blank"))
    }

    @Test
    fun testNoDataDocumentLoadsInTheMainFrame() {
        assertEquals("a frame of another site made one", NavigationPolicy.Decision.Refuse, decide("data:text/html,%3Cp%3Ehi%3C/p%3E"))
        assertEquals("tapped too", NavigationPolicy.Decision.Refuse, decide("data:text/html;base64,PHA+aGk8L3A+", tapped = true))
        assertEquals("a frame shows its own", NavigationPolicy.Decision.Allow, decide("data:text/html,%3Cp%3Ehi%3C/p%3E", mainFrame = false))
        assertEquals(NavigationPolicy.Decision.Allow, decide("javascript:void(0)"))
    }

    @Test
    fun testThePageShowsOnlyTheAppsOwnBlobs() {
        assertEquals(NavigationPolicy.Decision.Allow, decide("blob:https://Alex-Mac.example.ts.net/6f1c"))
        assertEquals("a frame of another site made it", NavigationPolicy.Decision.Refuse, decide("blob:https://evil.example.com/6f1c"))
        assertEquals(NavigationPolicy.Decision.Refuse, decide("blob:null/6f1c"))
        assertEquals("a frame shows its own", NavigationPolicy.Decision.Allow, decide("blob:https://evil.example.com/6f1c", mainFrame = false))
    }

    /** The pure half. iOS also checks that the bundle declares only this scheme; Android's manifest filters need an instrumented test. */
    @Test
    fun testPagesNeverOpenOvenlightsOwnLinks() {
        for (link in listOf("ovenlight://join?v=1&key=k", "Ovenlight://join?v=1", "ovenlight://open?app=Coach")) {
            assertEquals(link, NavigationPolicy.Decision.Refuse, decide(link, tapped = true))
        }
    }

    /** Android asks before FaceTime too: it isn't a system app there, so nothing else would confirm it. */
    @Test
    fun testOvenlightAsksBeforeOpeningAnyAppIOSDoesnt() {
        for (link in listOf("sms:+15550100", "shortcuts://run-shortcut?name=x", "mailto:me@example.com", "FaceTime:me@example.com")) {
            assertTrue(link, NavigationPolicy.asksBeforeOpening(URI(link)))
        }
        assertFalse("the dialer asks before a call", NavigationPolicy.asksBeforeOpening(URI("tel:+15550100")))
        val long = URI("shortcuts://run-shortcut?name=" + "x".repeat(100))
        assertEquals("quoted and cut short", 82, NavigationPolicy.target(long).graphemeCount())
    }

    /**
     * The ask never hides the site: what follows the host goes first, and a host too long for the
     * ask keeps as much of its right-hand end, the site that owns it, as fits.
     */
    @Test
    fun testTheAskKeepsTheSiteWholeAndCutsWhatFollowsIt() {
        val spoof = "https://accounts.google.com.sign-in.session.verify.account.evil.example/sign-in?next=" + "x".repeat(40)
        assertEquals(
            "\u201Chttps://accounts.google.com.sign-in.session.verify.account.evil.example/sign-in\u2026\u201D",
            NavigationPolicy.target(URI(spoof)),
        )
        val host = (1..40).joinToString(".") { "abcd" } + ".evil.example"
        assertTrue(host.length >= 200)
        val longHost = NavigationPolicy.target(URI("https://$host/path?q=1"))
        assertTrue(longHost, longHost.startsWith("\u201Chttps://\u2026"))
        assertTrue(longHost, longHost.endsWith(".abcd.evil.example\u2026\u201D"))
        assertTrue(longHost, longHost.graphemeCount() <= 82)
        // Cut at a label's start while two labels still show, and otherwise inside the label.
        assertEquals(
            "“https://…example.com…”",
            NavigationPolicy.target(URI("https://" + "a".repeat(75) + ".example.com/path")),
        )
        assertEquals(
            "“https://…" + "b".repeat(66) + ".com…”",
            NavigationPolicy.target(URI("https://" + "b".repeat(80) + ".com/x")),
        )
        assertEquals("a short one whole", "\u201Chttps://example.com/a\u201D", NavigationPolicy.target(URI("https://example.com/a")))
    }

    /** A scheme that leaves the ask no room for the host, which no site's link has, is cut at the ask's end like a link with no host. */
    @Test
    fun testTheAskBoundsASchemeTooLongForIt() {
        assertEquals("\u201C" + "a".repeat(79) + "\u2026\u201D", NavigationPolicy.target(URI("a".repeat(100) + "://h")))
    }

    /** Android only: links that would start another app's activity, read the phone's files or open a web page in a browser. */
    @Test
    fun testRefusesAndroidAppLinksAndLocalFiles() {
        for (link in listOf(
            "android-app://com.example.app/https/example.com/",
            "ANDROID-APP://com.example.app/https/example.com/",
            "file:///sdcard/Download/notes.txt",
            "content://com.android.contacts/contacts",
            // A browser's own links to a web page, which would open it past the checks a plain link gets.
            "googlechrome://navigate?url=https://login.tailscale.com/a/abc", "firefox://open-url?url=https://login.tailscale.com/",
            "microsoft-edge:https://login.tailscale.com/", "samsunginternet://open?url=https://login.tailscale.com/",
        )) {
            assertEquals(link, NavigationPolicy.Decision.Refuse, decide(link, tapped = true))
            assertEquals(link, NavigationPolicy.Decision.Refuse, decide(link, mainFrame = false, tapped = true))
        }
    }

    /** An intent: link is another app: only from a tap in the main frame, and Ovenlight asks first. */
    @Test
    fun testAnIntentLinkIsAnotherApp() {
        for (link in listOf(
            "intent://scan/#Intent;scheme=zxing;package=com.google.zxing.client.android;end",
            "INTENT://settings#Intent;action=android.settings.SETTINGS;end",
        )) {
            assertEquals(link, NavigationPolicy.Decision.OpenExternally(URI(link)), decide(link, tapped = true))
            assertEquals("a script can't open it: $link", NavigationPolicy.Decision.Refuse, decide(link))
            assertEquals("nor can a frame: $link", NavigationPolicy.Decision.Refuse, decide(link, mainFrame = false, tapped = true))
            assertTrue(link, NavigationPolicy.asksBeforeOpening(URI(link)))
        }
    }

    /**
     * The join page in every form Ovenlight's App Link takes. It opens outside like any web
     * page, as iOS opens it in Safari; only the hand-offs Ovenlight's App Link could catch
     * refuse it (mayCarry, and CustomTabs without a browser to name).
     */
    @Test
    fun testTheJoinPageOpensOutsideLikeAnyWebPage() {
        for (link in listOf(
            "https://ovenlight.app/join#v=1&key=k", "https://ovenlight.app/join/", "https://ovenlight.app/join.html",
            "HTTPS://OVENLIGHT.APP/JOIN", "https://Ovenlight.App./Join.HTML", "https://ovenlight.app:8443/join", "http://ovenlight.app/join",
        )) {
            assertTrue(link, NavigationPolicy.isOvenlightLink(URI(link)))
            assertEquals(link, NavigationPolicy.Decision.OpenExternally(URI(link)), decide(link, tapped = true))
            assertFalse(link, NavigationPolicy.mayCarry(URI(link)))
        }
        for (link in listOf("https://ovenlight.app/", "https://ovenlight.app/support", "https://ovenlight.app/joined", "https://www.ovenlight.app/join")) {
            assertFalse(link, NavigationPolicy.isOvenlightLink(URI(link)))
            assertEquals(link, NavigationPolicy.Decision.OpenExternally(URI(link)), decide(link))
        }
        assertTrue(NavigationPolicy.isOvenlightLink(URI("OVENLIGHT://open?app=Coach")))
        assertEquals("a frame still shows the web page", NavigationPolicy.Decision.Allow, decide("https://ovenlight.app/join", mainFrame = false))
    }

    /** Every form of the join page opens as the one the site serves without a redirect. */
    @Test
    fun testTheJoinPageOpensWithoutARedirect() {
        for (link in listOf("https://ovenlight.app/join.html#v=1&key=k", "http://ovenlight.app/join#v=1&key=k", "HTTPS://OVENLIGHT.APP:8443/Join/#v=1&key=k")) {
            assertEquals(link, URI("https://ovenlight.app/join#v=1&key=k"), NavigationPolicy.joinPage(URI(link)))
        }
        assertEquals(URI("https://ovenlight.app/join?ref=a%20b"), NavigationPolicy.joinPage(URI("https://ovenlight.app/join/?ref=a%20b")))
        assertEquals(URI("https://ovenlight.app/join"), NavigationPolicy.joinPage(URI("https://ovenlight.app/join.html")))
    }

    /** What an intent: link may hand on: nothing of the phone's, nothing of Ovenlight's. */
    @Test
    fun testWhatAnIntentMayCarry() {
        assertTrue(NavigationPolicy.mayCarry(null))
        for (data in listOf("zxing://scan/", "geo:0,0?q=Lisbon", "market://details?id=com.example")) {
            assertTrue(data, NavigationPolicy.mayCarry(URI(data)))
        }
        for (data in listOf(
            "content://com.android.contacts/contacts", "FILE:///sdcard/notes.txt", "ovenlight://join?v=1", "https://ovenlight.app/Join/",
            "intent://x#Intent;end", "android-app://com.example.app/", "//scan/",
            // A web page opens as a plain link to it does (PageEdges.openExternally).
            "https://example.com/", "https://login.tailscale.com/a/abc", "https://controlplane.tailscale.com/", "http://192.168.1.1/", "http://localhost/",
            "googlechrome://navigate?url=https://login.tailscale.com/a/abc",
        )) {
            assertFalse(data, NavigationPolicy.mayCarry(URI(data)))
        }
    }

    @Test
    fun testExtrasThatNameAnAddress() {
        for (value in listOf("https://evil.example/", " content://media/1", "file:///sdcard/a", "//evil.example/", "intent:#Intent;end", "Note: hi")) {
            assertTrue(value, NavigationPolicy.carriesURI(value))
        }
        for (value in listOf("hello", "42", "/sdcard/a", "a b:c", "")) {
            assertFalse(value, NavigationPolicy.carriesURI(value))
        }
    }

    /** A POST commits without the callback seeing it, and is then judged as any main-frame navigation the page started itself. */
    @Test
    fun testAPageTheCallbackNeverSawIsJudgedAsUntapped() {
        assertEquals(NavigationPolicy.Decision.OpenExternally(URI("https://forms.example.com/submit")), decide("https://forms.example.com/submit"))
        assertEquals(NavigationPolicy.Decision.Allow, decide("https://alex-mac.example.ts.net/save"))
        assertEquals(NavigationPolicy.Decision.Refuse, decide("blob:https://evil.example.com/6f1c"))
    }

    @Test
    fun testAPageGets200NavigationsIn10Seconds() {
        val clock = TestTimeSource()
        var navigations = PageNavigations(clock)
        repeat(200) { assertTrue(navigations.next()) }
        assertFalse("the 201st in 10 seconds", navigations.next())
        clock += 10.seconds
        assertFalse("refused until 10 seconds have gone by", navigations.next())
        clock += 1.milliseconds
        assertTrue("then the count starts over", navigations.next())
        repeat(199) { assertTrue(navigations.next()) }
        assertFalse(navigations.next())

        navigations = PageNavigations(clock)
        repeat(1000) {
            clock += 100.milliseconds
            assertTrue("ten a second is never refused", navigations.next())
        }
    }
}
