import AVFoundation
import CryptoKit
import LocalAuthentication
import Network
import SafariServices
import SwiftUI
import WebKit
import os
import XCTest
@testable import Ovenlight

final class ManifestParserTests: XCTestCase {
    private let base = URL(string: "https://alex-mac.example.ts.net:8443/")!

    func testFindsManifestAndTouchIconInAnyAttributeOrder() {
        let html = """
        <head><link href="manifest.webmanifest" rel="manifest">
        <link rel='apple-touch-icon' href='/apple-touch-icon.png'></head>
        """
        let links = ManifestParser.links(inHTML: html, baseURL: base)
        XCTAssertEqual(links.manifest?.absoluteString, "https://alex-mac.example.ts.net:8443/manifest.webmanifest")
        XCTAssertEqual(links.touchIcon?.absoluteString, "https://alex-mac.example.ts.net:8443/apple-touch-icon.png")
    }

    func testPicksLargestRasterIconAndSkipsSVG() {
        let manifest = """
        {"name":"Interview Coach","theme_color":"#0e6b66","icons":[
          {"src":"icon-192.png","sizes":"192x192"},
          {"src":"icon-512.png","sizes":"512x512"},
          {"src":"icon.svg","sizes":"any","type":"image/svg+xml"}]}
        """
        let meta = ManifestParser.metadata(fromManifest: Data(manifest.utf8),
                                           manifestURL: base.appendingPathComponent("manifest.webmanifest"))
        XCTAssertEqual(meta.name, "Interview Coach")
        XCTAssertEqual(meta.themeColorHex, "#0e6b66")
        XCTAssertEqual(meta.iconURL?.lastPathComponent, "icon-512.png")
    }

    func testTitleFallback() {
        XCTAssertEqual(ManifestParser.title(inHTML: "<title>\n Coach </title>"), "Coach")
        XCTAssertNil(ManifestParser.title(inHTML: "<p>none</p>"))
    }

    /// Without an ovenlight.json, Ovenlight fetches only what the app's own host serves: a
    /// link or icon anywhere else, an IP address among them, counts as none.
    func testSkipsLinksAndIconsOnOtherHosts() {
        let html = """
        <link rel="manifest" href="http://127.0.0.1:8080/m.json"><link rel="manifest" href="/app.webmanifest">
        <link rel="apple-touch-icon" href="https://cdn.example.com/t.png"><link rel="apple-touch-icon" href="//[fe80::1]/t.png">
        <link rel="apple-touch-icon" href="https://Alex-Mac.example.ts.net.:8443/touch.png">
        """
        let links = ManifestParser.links(inHTML: html, baseURL: base)
        XCTAssertEqual(links.manifest?.absoluteString, "https://alex-mac.example.ts.net:8443/app.webmanifest")
        XCTAssertEqual(links.touchIcon?.lastPathComponent, "touch.png")
        let offHost = ManifestParser.links(inHTML: #"<link rel="manifest apple-touch-icon" href="http://169.254.1.1/x">"#, baseURL: base)
        XCTAssertNil(offHost.manifest)
        XCTAssertNil(offHost.touchIcon)

        let manifest = """
        {"icons":[{"src":"http://192.168.1.20/1024.png","sizes":"1024x1024"},{"src":"https://[::1]/512.png","sizes":"512x512"},
          {"src":"icon-192.png","sizes":"192x192"}]}
        """
        let meta = ManifestParser.metadata(fromManifest: Data(manifest.utf8), manifestURL: base.appendingPathComponent("app.webmanifest"))
        XCTAssertEqual(meta.iconURL?.absoluteString, "https://alex-mac.example.ts.net:8443/icon-192.png", "the best on the app's own host")
        let elsewhere = #"{"icons":[{"src":"https://cdn.example.com/512.png","sizes":"512x512"}]}"#
        XCTAssertNil(ManifestParser.metadata(fromManifest: Data(elsewhere.utf8), manifestURL: base).iconURL)
    }

    /// A page whose tags never close reads in time linear in its length. Each `<title` or
    /// `<link` scanned to the end of the page, so 300 KB of them held the main actor for minutes.
    func testATagThatNeverClosesDoesntStallTheRead() {
        let head = #"<title lang="en">Coach</title><link rel="manifest" href="m.json"><link rel="apple-touch-icon" href="t.png">"#
        XCTAssertEqual(ManifestParser.title(inHTML: head), "Coach")
        let links = ManifestParser.links(inHTML: head, baseURL: base)
        XCTAssertEqual(links.manifest?.absoluteString, "https://alex-mac.example.ts.net:8443/m.json")
        XCTAssertEqual(links.touchIcon?.absoluteString, "https://alex-mac.example.ts.net:8443/t.png")
        for tag in ["<title", "<link "] {
            let page = String(repeating: tag, count: 50_000)
            let start = ContinuousClock.now
            XCTAssertNil(ManifestParser.title(inHTML: page))
            XCTAssertNil(ManifestParser.links(inHTML: page, baseURL: base).manifest)
            XCTAssertLessThan(ContinuousClock.now - start, .seconds(2), tag)
        }
    }

    /// An icon whose address is thousands of `..` segments is skipped, as on Android, where
    /// dropping them took seconds.
    func testAnIconAddressOfEndlessDotSegmentsIsSkipped() {
        let src = String(repeating: "a/", count: 120_000) + String(repeating: "../", count: 120_000) + "icon.png"
        let manifest = #"{"icons":[{"src":"\#(src)","sizes":"512x512"},{"src":"ok.png","sizes":"192x192"}]}"#
        let meta = ManifestParser.metadata(fromManifest: Data(manifest.utf8), manifestURL: base)
        XCTAssertEqual(meta.iconURL?.absoluteString, "https://alex-mac.example.ts.net:8443/ok.png")
    }
}

final class NavigationPolicyTests: XCTestCase {
    private let host = "alex-mac.example.ts.net"

    private func decide(_ text: String, mainFrame: Bool = true, tapped: Bool = false) -> NavigationPolicy.Decision {
        NavigationPolicy.decide(url: URL(string: text)!, appURL: URL(string: "https://\(host)/")!, isMainFrame: mainFrame, tapped: tapped, inStarter: false,
                                controlHosts: InviteLink.tailscalePagesCantOpenHosts)
    }

    /// Not Claude's composer: another scheme, host, port, user or path.
    private static let notComposer = ["http://claude.ai/new?q=x", "https://claude.ai.evil.com/new?q=x", "https://claude.ai:444/new?q=x",
                                      "https://user@claude.ai/new?q=x", "https://claude.ai/new/x", "https://claude.ai/new/", "https://claude.ai/",
                                      "https://evil.com/new?q=x", "https://www.claude.ai/new?q=x", "claude://new?q=x"]

    /// Fix with Claude's link opens in Claude's own app: only Claude's new chat, by its exact
    /// host and path.
    func testOnlyClaudesComposerOpensInClaude() {
        XCTAssertTrue(NavigationPolicy.isClaudeComposer(URL(string: "https://claude.ai/new?q=x")!))
        XCTAssertTrue(NavigationPolicy.isClaudeComposer(URL(string: "https://claude.ai/new")!))
        for text in Self.notComposer {
            XCTAssertFalse(NavigationPolicy.isClaudeComposer(URL(string: text)!), text)
        }
    }

    /// Claude's Add custom connector for a box's MCP address, escaped as the bridge escapes it
    /// (encodeURIComponent, site/connect.js 67).
    private static func connectorAdd(_ box: String = "https://claude-y.tail1234.ts.net/mcp/123456",
                                     base: String = "https://claude.ai/customize/connectors",
                                     query: String = "modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=") -> String {
        base + "?" + query + box.addingPercentEncoding(withAllowedCharacters: CharacterSet(charactersIn: "-_.!~*'()").union(.alphanumerics))!
    }

    /// Not a box's Add custom connector: another scheme, host, port, user, path or query, or an
    /// address no box could have (more in `boxConnectorURLs`).
    private static let notConnectorAdd = [
        connectorAdd(base: "http://claude.ai/customize/connectors"), connectorAdd(base: "https://claude.ai.evil.com/customize/connectors"),
        connectorAdd(base: "https://claude.ai:444/customize/connectors"), connectorAdd(base: "https://user@claude.ai/customize/connectors"),
        connectorAdd(base: "https://claude.ai/customize/connectors/x"), connectorAdd() + "#x",
        connectorAdd(query: "modal=other&connectorName=Ovenlight&connectorUrl="),
        connectorAdd(query: "step=1&modal=add-custom-connector&connectorName=Ovenlight&connectorUrl="),
        connectorAdd(query: "modal=add-custom-connector&connectorName=Ovenlight&x=1&connectorUrl="),
        connectorAdd(query: "modal=add-custom-connector&modal=add-custom-connector&connectorName=Ovenlight&connectorUrl="),
        connectorAdd(query: "modal=add-custom-connector&connectorName=Evil&connectorUrl="),
        connectorAdd(query: "mod%61l=add-custom-connector&connectorName=Ovenlight&connectorUrl="),
        connectorAdd(query: "modal=add-custom-connector&connectorName=Ovenl%69ght&connectorUrl="),
        connectorAdd(query: "modal=add-custom-connector&connectorName=Ovenlight&connector%55rl="),
        "https://claude.ai/customize/connectors?modal=add-custom-connector&connectorName=Ovenlight",
        "https://claude.ai/customize/connectors?modal=add-custom-connector&connectorName=Ovenlight&url=https%3A%2F%2Fbox.example.ts.net%2Fmcp",
    ]

    /// connector/box_signin_test.go's TestBoxConnectorURL table, in its order: the addresses the
    /// box and /connect take are the ones the phones hand to Claude's app.
    private static let boxConnectorURLs: [(String, Bool)] = [
        ("https://claude1.tail1234.ts.net/mcp", true),
        ("https://claude1.tail1234.ts.net/mcp/123456", true),
        ("https://box.example.ts.net/mcp/k7q2_ab-c", true),
        ("https://Claude1.Tail1234.TS.NET/mcp/123456", true),
        ("HTTPS://claude1.tail1234.ts.net/mcp", false),
        ("Https://claude1.tail1234.ts.net/mcp", false),
        ("http://claude1.tail1234.ts.net/mcp", false),
        ("https:claude1.tail1234.ts.net/mcp", false),
        ("https:///mcp", false),
        ("https://claude1.tail1234.ts.net:443/mcp", false),
        ("https://claude1.tail1234.ts.net:8443/mcp", false),
        ("https://claude1.tail1234.ts.net:/mcp", false),
        ("https://user@claude1.tail1234.ts.net/mcp", false),
        ("https://u:p@claude1.tail1234.ts.net/mcp", false),
        ("https://ts.net/mcp", false),
        ("https://.ts.net/mcp", false),
        ("https://-x.tail1234.ts.net/mcp", false),
        ("https://x-.tail1234.ts.net/mcp", false),
        ("https://a..ts.net/mcp", false),
        ("https://claude1.tail1234.ts.net.evil.com/mcp", false),
        ("https://evil.example/mcp", false),
        ("https://claude1.tail1234.ts.net", false),
        ("https://claude1.tail1234.ts.net/", false),
        ("https://claude1.tail1234.ts.net/mcpx", false),
        ("https://claude1.tail1234.ts.net/MCP", false),
        ("https://claude1.tail1234.ts.net/mcp/", false),
        ("https://claude1.tail1234.ts.net/mcp/123456/", false),
        ("https://claude1.tail1234.ts.net/mcp/a/b", false),
        ("https://claude1.tail1234.ts.net/mcp/%31%32", false),
        ("https://claude1.tail1234.ts.net/mcp/%2e%2e", false),
        ("https://claude1.tail1234.ts.net/mcp/.", false),
        ("https://claude1.tail1234.ts.net/mcp/..", false),
        ("https://claude1.tail1234.ts.net/mcp/../x", false),
        ("https://claude1.tail1234.ts.net/mcp?x=1", false),
        ("https://claude1.tail1234.ts.net/mcp?", false),
        ("https://claude1.tail1234.ts.net/mcp#x", false),
        ("https://claude1.tail1234.ts.net/mcp#", false),
        (" https://claude1.tail1234.ts.net/mcp", false),
        ("https://claude1.tail1234.ts.net/mcp\n", false),
        ("", false),
    ]

    /// The phones' own cases beside the box table, the same on both phones, none taken: a
    /// connectorUrl value as the link carries it, escaped twice to leave the host or path once
    /// undone, an empty label, a query or fragment, or an escaped line break.
    private static let phoneOnlyConnectorURLs = [
        "https%3A%2F%2Fevil.com%2523.ts.net%2Fmcp", "https%3A%2F%2Fevil.com%2540.ts.net%2Fmcp",
        "https%3A%2F%2Fevil.com%252F.ts.net%2Fmcp", "https%3A%2F%2Fevil.com%253F.ts.net%2Fmcp",
        "https%3A%2F%2Fevil.com%255C.ts.net%2Fmcp", "https%3A%2F%2F.ts.net%2Fmcp",
        "https%3A%2F%2Fbox.example.ts.net%2Fmcp%3Fx%3D1", "https%3A%2F%2Fbox.example.ts.net%2Fmcp%23x",
        "https%3A%2F%2Fbox.example.ts.net%2Fmcp%2F123456%0A",
    ]

    /// The app the page is of: a node on the tailnet of `tailnetApp`'s connectors.
    private static let tailnetApp = "app-x.tail1234.ts.net"

    func testOnlyOurConnectorAddOpensInClaude() {
        // connector/box_signin.go line 44, as written.
        XCTAssertEqual(NavigationPolicy.boxConnectorURLPattern, #"^https:\/\/(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+[Tt][Ss]\.[Nn][Ee][Tt]\/mcp(?:\/[A-Za-z0-9_-]+)?$"#)
        XCTAssertEqual(Self.boxConnectorURLs.count, 40)
        for (box, takes) in Self.boxConnectorURLs {
            // Each address with an app on its own tailnet.
            let tailnet = (URL(string: box)?.host ?? "").split(separator: ".").suffix(3).joined(separator: ".")
            XCTAssertEqual(NavigationPolicy.isClaudeConnectorAdd(URL(string: Self.connectorAdd(box))!, appHost: "app-x." + tailnet), takes,
                           box.debugDescription)
        }
        let phoneOnly = Self.phoneOnlyConnectorURLs.map { Self.connectorAdd("", query: "modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=" + $0) }
        for text in Self.notConnectorAdd + phoneOnly {
            for appHost in [Self.tailnetApp, "app-x.example.ts.net", "evil.com"] {
                XCTAssertFalse(NavigationPolicy.isClaudeConnectorAdd(URL(string: text)!, appHost: appHost), text)
            }
        }
    }

    /// A connector add opens Claude's app only for a node on the tailnet of the page's own app,
    /// whose host is under ts.net: where a box's Claude node sits beside its app.
    func testAConnectorAddOpensInClaudeOnlyOnTheAppsTailnet() {
        func opens(_ box: String, from appHost: String = Self.tailnetApp) -> Bool {
            NavigationPolicy.isClaudeConnectorAdd(URL(string: Self.connectorAdd(box))!, appHost: appHost)
        }
        XCTAssertTrue(opens("https://claude-y.tail1234.ts.net/mcp/123456"))
        XCTAssertTrue(opens("https://CLAUDE-Y.Tail1234.TS.NET/mcp"))
        XCTAssertTrue(opens("https://claude-y.tail1234.ts.net/mcp", from: "app-x.tail1234.ts.net."))
        XCTAssertTrue(opens("https://claude-y.tail1234.ts.net/mcp", from: "APP-X.TAIL1234.TS.NET"))
        XCTAssertTrue(opens("https://a.claude-y.tail1234.ts.net/mcp"), "a deeper name on the same tailnet")
        XCTAssertFalse(opens("https://evil.tail9999.ts.net/mcp"), "another tailnet, a Funnel name")
        XCTAssertFalse(opens("https://evil-tail1234.ts.net/mcp"))
        XCTAssertFalse(opens("https://eviltail1234.ts.net/mcp"))
        XCTAssertFalse(opens("https://tail1234.ts.net/mcp"), "the tailnet's own name, no node")
        for appHost in ["100.101.102.103", "localhost", "192.168.1.20", "app-x.example.com", "ts.net", "x.ts.net", "", "app-x.tail1234.ts.net.evil.com"] {
            XCTAssertFalse(opens("https://claude-y.tail1234.ts.net/mcp", from: appHost), appHost)
        }
        XCTAssertFalse(opens("https://claude-y.tail1234.ts.net/mcp", from: "tail1234.ts.net"), "an app host with no node name")
        XCTAssertTrue(NavigationPolicy.opensInClaude(URL(string: "https://claude.ai/new?q=x")!, appHost: "100.101.102.103"),
                      "the composer, whatever the app's host")
        let now = Date.now
        XCTAssertFalse(NavigationPolicy.handsToClaude(url: URL(string: Self.connectorAdd("https://evil.tail9999.ts.net/mcp"))!,
                                                      appHost: Self.tailnetApp, tapped: true, lastTouch: now - 1, now: now, onTop: true),
                       "a fresh touched tap on top, to another tailnet")
    }

    /// A link goes to Claude's own app only on the person's tap within 10 seconds of their touch
    /// on the page, with the page on top (the call site: `testOnlyATouchedTapHandsToClaude`).
    func testOnlyAFreshTouchOnTopHandsToClaude() {
        let now = Date.now, link = URL(string: Self.connectorAdd())!
        func hands(_ url: URL = link, tapped: Bool = true, touched: TimeInterval, onTop: Bool = true) -> Bool {
            NavigationPolicy.handsToClaude(url: url, appHost: Self.tailnetApp, tapped: tapped, lastTouch: now - touched, now: now, onTop: onTop)
        }
        XCTAssertTrue(hands(touched: 9.9))
        XCTAssertFalse(hands(touched: 10))
        XCTAssertFalse(hands(touched: -60), "a touch the clock now puts in the future, set back since")
        XCTAssertFalse(hands(tapped: false, touched: 1))
        XCTAssertFalse(hands(touched: 1, onTop: false))
        XCTAssertFalse(hands(URL(string: "https://example.com/new?q=x")!, touched: 1))
    }

    func testOpensInClaudeIsTheComposerOrTheConnectorAdd() {
        for text in ["https://claude.ai/new?q=x", "https://claude.ai/new", Self.connectorAdd()] {
            XCTAssertTrue(NavigationPolicy.opensInClaude(URL(string: text)!, appHost: Self.tailnetApp), text)
        }
        for text in Self.notComposer + Self.notConnectorAdd {
            XCTAssertFalse(NavigationPolicy.opensInClaude(URL(string: text)!, appHost: Self.tailnetApp), text)
        }
    }

    func testTheAppsOwnOriginStaysInApp() {
        XCTAssertEqual(decide("https://alex-mac.example.ts.net/cards"), .allow)
        XCTAssertEqual(decide("https://Alex-Mac.example.ts.net.:443/cards"), .allow)
    }

    /// Another port or scheme of the app's computer, such as its node's admin API, is another
    /// site, and a tailnet name is refused rather than looked up in public DNS.
    func testAnotherPortOfTheAppsComputerIsAnotherSite() {
        for text in ["https://alex-mac.example.ts.net:8443/api/apps", "http://alex-mac.example.ts.net/cards"] {
            XCTAssertEqual(decide(text), .refuse, text)
        }
        XCTAssertEqual(decide("blob:https://alex-mac.example.ts.net:8443/6f1c"), .refuse)
    }

    func testPlainHTTPToATailnetNameIsRefused() {
        XCTAssertEqual(decide("http://alex-mac.example.ts.net/", mainFrame: false), .refuse)
        XCTAssertEqual(decide("http://Alex-Mac.example.ts.net.:8080/", mainFrame: false), .refuse)
        XCTAssertEqual(decide("http://127.0.0.1:4317/", mainFrame: false), .allow)
        // Another tailnet host's page doesn't leave for Safari either, which would look it up in
        // public DNS.
        XCTAssertEqual(decide("http://nas.example.ts.net:5000/"), .refuse)
    }

    /// An address past 2 MB is neither loaded nor handed on. A data URL is the page's own
    /// content, left to WebKit.
    func testAnEndlessAddressGoesNowhere() {
        let pad = String(repeating: "a", count: NavigationPolicy.maxAddressBytes)
        XCTAssertEqual(decide("https://alex-mac.example.ts.net/big?pad=" + pad), .refuse)
        XCTAssertEqual(decide("https://example.com/big?pad=" + pad, tapped: true), .refuse)
        XCTAssertEqual(decide("data:text/plain," + pad, mainFrame: false), .allow)
    }

    /// A frame of another site can send the main frame to a data document of its own, so none
    /// loads there, except for `<a download>`. A frame shows its own, and about: stays.
    func testNoDataDocumentLoadsInTheMainFrame() {
        let data = URL(string: "data:text/html,%3Cp%3Ehi%3C/p%3E")!
        func decide(mainFrame: Bool, download: Bool = false) -> NavigationPolicy.Decision {
            NavigationPolicy.decide(url: data, appURL: URL(string: "https://\(host)/")!, isMainFrame: mainFrame, tapped: false, inStarter: false,
                                    controlHosts: [], download: download)
        }
        XCTAssertEqual(decide(mainFrame: true), .refuse)
        XCTAssertEqual(decide(mainFrame: false), .allow)
        XCTAssertEqual(decide(mainFrame: true, download: true), .allow)
        XCTAssertEqual(self.decide("about:blank"), .allow)
    }

    /// A popup loads in the app's own view as Ovenlight's load, so only the app's own pages
    /// may make one: one from a frame of another site, or with no frame, is dropped.
    func testOnlyTheAppsOwnPagesOpenAPopupInPlace() {
        var post = URLRequest(url: URL(string: "https://alex-mac.example.ts.net/api/notes")!)
        post.httpMethod = "POST"
        post.httpBody = Data("x".utf8)
        let app = URL(string: "https://\(host)/")!
        let own = NavigationPolicy.popupRequest(post, from: URL(string: "https://Alex-Mac.example.ts.net."), appURL: app)
        XCTAssertEqual(own?.httpMethod, "POST")
        for other in ["https://widget.example.com", "http://\(host)", "https://\(host):8443", nil] {
            XCTAssertNil(NavigationPolicy.popupRequest(post, from: other.flatMap(URL.init(string:)), appURL: app), "\(String(describing: other))")
        }
    }

    func testOtherHostLeavesAppButIframesLoad() {
        let url = URL(string: "https://accounts.google.com/o/oauth2")!
        XCTAssertEqual(decide(url.absoluteString), .openExternally(url))
        XCTAssertEqual(decide(url.absoluteString, mainFrame: false), .allow)
    }

    /// A page can't raise Tailscale's sign-in or approval page, or an address on the owner's
    /// own network or a tailnet name, in the Safari view Ovenlight also uses for its own sign-in.
    func testPagesCantOpenTailscaleSignInOrLocalAddresses() {
        let appURL = URL(string: "https://app.tail1234.ts.net/")!
        func decide(_ text: String, tapped: Bool = false) -> NavigationPolicy.Decision {
            NavigationPolicy.decide(url: URL(string: text)!, appURL: appURL, isMainFrame: true, tapped: tapped, inStarter: false,
                                    controlHosts: InviteLink.tailscalePagesCantOpenHosts)
        }
        for text in ["https://login.tailscale.com/a/abc123", "https://LOGIN.tailscale.com./a/abc123", "https://controlplane.tailscale.com/",
                     "https://console.tailscale.com/admin/machines",
                     "http://192.168.1.1/apply.cgi", "http://127.0.0.1:8080/", "http://2130706433/", "http://0x7f.1/",
                     "http://0177.0.0.1/", "http://localhost:3000/", "http://app.localhost/", "http://[fe80::1]/",
                     "http://[::1]/", "http://[::ffff:7f00:1]/", "http://[fd7a:115c:a1e0::1]/", "http://10.0.0.1/",
                     "http://172.20.1.1/", "http://169.254.169.254/", "http://0.0.0.0/", "https://100.101.102.103/",
                     // Safari would look a tailnet name up in public DNS, and another port of the
                     // app's own host is another site.
                     "https://budget.tail1234.ts.net/", "https://app.tail1234.ts.net:8443/api/apps", "https://Other.Tail9.TS.net./",
                     "https://ts.net/",
                     // NAT64 spellings of loopback, 10.0.0.1, 192.168.1.1 and 100.64.0.1.
                     "http://[64:ff9b::7f00:1]/", "http://[64:ff9b::a00:1]/", "http://[64:ff9b::c0a8:101]/", "http://[64:ff9b::6440:1]/",
                     // IPv4-compatible spellings of the same four, then :: and ::2.
                     "http://[::7f00:1]/", "http://[::a00:1]/", "http://[::c0a8:101]/", "http://[::6440:1]/", "http://[::]/", "http://[::2]/",
                     // IPv4-translated (::ffff:0:a.b.c.d) spellings of the same four.
                     "http://[::ffff:0:7f00:1]/", "http://[::ffff:0:a00:1]/", "http://[::ffff:0:c0a8:101]/", "http://[::ffff:0:6440:1]/",
                     // Names only the local network answers.
                     "http://printer.local/", "http://Printer.LOCAL./", "http://local/", "http://router.home.arpa/", "http://home.arpa/"] {
            XCTAssertEqual(decide(text), .refuse, text)
            XCTAssertEqual(decide(text, tapped: true), .refuse, text + " tapped")
        }
        for text in ["https://example.com/", "https://app.ts.net.example.com/", "https://notts.net/", "http://172.32.0.1/", "http://100.128.0.1/",
                     "http://[64:ff9b::808:808]/", "http://[::808:808]/", "http://[::ffff:0:808:808]/", "https://local.example.com/",
                     "https://home.arpa.example.com/", "https://mylocal/"] {
            XCTAssertEqual(decide(text), .openExternally(URL(string: text)!), text)
        }
        // A custom control server is refused as well; frames stay the content rules' business.
        let control = URL(string: "https://headscale.example.net:8443/register")!
        XCTAssertEqual(NavigationPolicy.decide(url: control, appURL: appURL, isMainFrame: true, tapped: true,
                                               inStarter: false, controlHosts: ["headscale.example.net"]), .refuse)
        XCTAssertEqual(NavigationPolicy.decide(url: URL(string: "https://login.tailscale.com/a/x")!, appURL: appURL, isMainFrame: false, tapped: false,
                                              inStarter: false, controlHosts: InviteLink.tailscalePagesCantOpenHosts), .allow)
    }

    /// RFC 8215's local-use NAT64 prefix never names a public destination, and its IPv4 address
    /// sits wherever the prefix length puts it: all of 64:ff9b:1::/48 is refused, public IPv4 inside or not.
    func testLocalUseNAT64AddressesAreRefused() {
        for host in ["[64:ff9b:1::1]", "[64:ff9b:1::808:808]", "[64:ff9b:1:0:0:0:808:808]", "[64:ff9b:1:ffff:ffff:ffff:ffff:ffff]",
                     "[64:FF9B:1::5db8:d70e]"] {
            XCTAssertTrue(NavigationPolicy.isUnreachableForSafari(host, controlHosts: []), host)
        }
        for host in ["[64:ff9b::808:808]", "[64:ff9b:2::1]", "[64:ff9a:1::1]", "[2001:db8::1]"] {
            XCTAssertFalse(NavigationPolicy.isUnreachableForSafari(host, controlHosts: []), host)
        }
    }

    /// A page-opened Safari view shares the data of Ovenlight's sign-in, so launch clears what
    /// an earlier run left, unless the sign-in or Machines page is up and still needs it.
    @MainActor
    func testLaunchClearsTheSafariViewDataUnlessATailscaleSheetIsUp() {
        let saved = SafariData.clearData
        defer { SafariData.clearData = saved }
        var cleared = 0
        SafariData.clearData = { done in cleared += 1; done() }
        SafariView.forgetLeftoverTailscaleSession(sheet: .login(URL(string: "https://login.tailscale.com/a/abc123")!))
        SafariView.forgetLeftoverTailscaleSession(sheet: .approve)
        XCTAssertEqual(cleared, 0)
        SafariView.forgetLeftoverTailscaleSession(sheet: nil)
        XCTAssertEqual(cleared, 1)
        SafariView.forgetLeftoverTailscaleSession(sheet: .settings)
        XCTAssertEqual(cleared, 2)
    }

    /// A starter copy (an invite still being claimed) is the invite's signed page: it can send
    /// nothing out through Safari, whose view loads over the phone's own internet.
    func testAStarterOpensNoOtherSite() {
        let leave = "https://attacker.example/c?d=x", call = "mailto:a@example.com"
        func decide(_ text: String, inStarter: Bool) -> NavigationPolicy.Decision {
            NavigationPolicy.decide(url: URL(string: text)!, appURL: URL(string: "https://\(host)/")!, isMainFrame: true, tapped: true, inStarter: inStarter,
                                    controlHosts: InviteLink.tailscalePagesCantOpenHosts)
        }
        XCTAssertEqual(decide(leave, inStarter: true), .refuse)
        XCTAssertEqual(decide(call, inStarter: true), .refuse)
        XCTAssertEqual(decide(leave, inStarter: false), .openExternally(URL(string: leave)!))
        XCTAssertEqual(decide(call, inStarter: false), .openExternally(URL(string: call)!))
        XCTAssertEqual(decide("https://\(host)/", inStarter: true), .allow)
    }

    /// Reload over a form's result loads the page again rather than sending the form again, as
    /// Android's WebView does.
    @MainActor
    func testReloadingAFormsResultDoesNotResendTheForm() {
        let app = WebApp(name: "Notes", startURL: URL(string: "https://notes.tail1234.ts.net/")!, discovered: true)
        let coordinator = WebCoordinator(app: app, node: nil)
        let webView = LoadRecorder(frame: .zero, configuration: WKWebViewConfiguration())
        coordinator.webView = webView
        var posted = URLRequest(url: app.startURL.appendingPathComponent("submit"))
        posted.httpMethod = "POST"
        var decision: WKNavigationActionPolicy?
        coordinator.webView(webView, decidePolicyFor: FakeNavigationAction(posted, type: .formResubmitted)) { decision = $0 }
        XCTAssertEqual(decision, .cancel)
        XCTAssertEqual(webView.loads.map(\.url), [posted.url])
        XCTAssertEqual(webView.loads.first?.httpMethod, "GET")
        // A reload of a page that came by GET is left to WebKit.
        decision = nil
        coordinator.webView(webView, decidePolicyFor: FakeNavigationAction(URLRequest(url: app.startURL), type: .reload)) { decision = $0 }
        XCTAssertEqual(decision, .allow)
        XCTAssertEqual(webView.loads.count, 1)
    }

    /// A navigation with no address is refused, as one past every check that follows would be.
    @MainActor
    func testANavigationWithNoAddressIsRefused() {
        let app = WebApp(name: "Notes", startURL: URL(string: "https://notes.tail1234.ts.net/")!, discovered: true)
        let coordinator = WebCoordinator(app: app, node: nil)
        let webView = LoadRecorder(frame: .zero, configuration: WKWebViewConfiguration())
        coordinator.webView = webView
        var request = URLRequest(url: app.startURL)
        request.url = nil
        var decision: WKNavigationActionPolicy?
        coordinator.webView(webView, decidePolicyFor: FakeNavigationAction(request, type: .other)) { decision = $0 }
        XCTAssertEqual(decision?.rawValue, WKNavigationActionPolicy.cancel.rawValue)
    }

    func testOtherAppsOpenOnlyFromATapInTheMainFrame() {
        let mail = URL(string: "mailto:me@example.com")!
        XCTAssertEqual(decide(mail.absoluteString, tapped: true), .openExternally(mail))
        XCTAssertEqual(decide(mail.absoluteString), .refuse, "a script can't open other apps")
        XCTAssertEqual(decide(mail.absoluteString, mainFrame: false, tapped: true), .refuse, "nor can a frame")
        XCTAssertEqual(decide("about:blank"), .allow)
        // Another browser's scheme would carry a refused address past `isUnreachableForSafari`.
        for link in ["x-safari-https://login.tailscale.com/a/x", "X-Safari-HTTP://192.168.1.1/", "googlechromes://login.tailscale.com/",
                     "googlechrome://10.0.0.1/", "googlechrome-x-callback://x-callback-url/open/?url=http%3A%2F%2F10.0.0.1%2F",
                     "firefox://open-url?url=http://192.168.1.1/", "firefox-focus://open-url?url=http://10.0.0.1/",
                     "firefox-klar://open-url?url=http://10.0.0.1/", "brave://open-url?url=http://10.0.0.1/",
                     "ddgQuickLink://10.0.0.1/", "microsoft-edge-https://login.tailscale.com/", "microsoft-edge-http://10.0.0.1/"] {
            XCTAssertEqual(decide(link, tapped: true), .refuse, link)
        }
    }

    func testThePageShowsOnlyTheAppsOwnBlobs() {
        XCTAssertEqual(decide("blob:https://Alex-Mac.example.ts.net/6f1c"), .allow)
        XCTAssertEqual(decide("blob:https://evil.example.com/6f1c"), .refuse, "a frame of another site made it")
        XCTAssertEqual(decide("blob:null/6f1c"), .refuse)
        XCTAssertEqual(decide("blob:https://evil.example.com/6f1c", mainFrame: false), .allow, "a frame shows its own")
    }

    func testPagesNeverOpenOvenlightsOwnLinks() throws {
        for link in ["ovenlight://join?v=1&key=k", "Ovenlight://join?v=1", "ovenlight://open?app=Coach"] {
            XCTAssertEqual(decide(link, tapped: true), .refuse, link)
        }
        let types = try XCTUnwrap(Bundle.main.object(forInfoDictionaryKey: "CFBundleURLTypes") as? [[String: Any]])
        let schemes = types.flatMap { $0["CFBundleURLSchemes"] as? [String] ?? [] }
        XCTAssertEqual(schemes, [InviteLink.scheme])
    }

    func testOvenlightAsksBeforeOpeningAnyAppIOSDoesnt() {
        for link in ["sms:+15550100", "shortcuts://run-shortcut?name=x", "mailto:me@example.com",
                     "FaceTime:me@example.com", "facetime-audio:me@example.com"] {
            XCTAssertTrue(NavigationPolicy.asksBeforeOpening(URL(string: link)!), link)
        }
        XCTAssertFalse(NavigationPolicy.asksBeforeOpening(URL(string: "tel:+15550100")!), "iOS asks before a call")
        let long = URL(string: "shortcuts://run-shortcut?name=" + String(repeating: "x", count: 100))!
        XCTAssertEqual(NavigationPolicy.target(of: long).count, 82, "quoted and cut short")
    }

    /// The ask never hides the site: what follows the host goes first, and a host too long for
    /// the ask keeps its right-hand end, the site that owns it, with its left cut.
    func testTheAskKeepsTheSiteWholeAndCutsWhatFollowsIt() throws {
        let spoof = "https://accounts.google.com.sign-in.session.verify.account.evil.example/sign-in?next=" + String(repeating: "x", count: 40)
        XCTAssertEqual(NavigationPolicy.target(of: try XCTUnwrap(URL(string: spoof))),
                       "\u{201C}https://accounts.google.com.sign-in.session.verify.account.evil.example/sign-in\u{2026}\u{201D}")
        let host = Array(repeating: "abcd", count: 40).joined(separator: ".") + ".evil.example"
        XCTAssertGreaterThanOrEqual(host.count, 200)
        let longHost = NavigationPolicy.target(of: try XCTUnwrap(URL(string: "https://\(host)/path?q=1")))
        XCTAssertTrue(longHost.hasPrefix("\u{201C}https://\u{2026}"), longHost)
        XCTAssertTrue(longHost.hasSuffix(".abcd.evil.example\u{2026}\u{201D}"), longHost)
        XCTAssertLessThanOrEqual(longHost.count, 82, longHost)
        let overLong = "https://" + String(repeating: "a", count: 75) + ".example.com/path"
        XCTAssertEqual(NavigationPolicy.target(of: try XCTUnwrap(URL(string: overLong))), "\u{201C}https://\u{2026}example.com\u{2026}\u{201D}",
                       "cut at a label while two labels show")
        let wideLabel = "https://" + String(repeating: "b", count: 80) + ".com/x"
        XCTAssertEqual(NavigationPolicy.target(of: try XCTUnwrap(URL(string: wideLabel))),
                       "\u{201C}https://\u{2026}" + String(repeating: "b", count: 66) + ".com\u{2026}\u{201D}", "never the top-level domain alone")
        XCTAssertEqual(NavigationPolicy.target(of: try XCTUnwrap(URL(string: "https://example.com/a"))), "\u{201C}https://example.com/a\u{201D}",
                       "a short one whole")
    }

    /// A scheme that leaves the ask no room for the host, which no site's link has, is cut at the
    /// ask's end like a link with no host.
    func testTheAskBoundsASchemeTooLongForIt() throws {
        let link = String(repeating: "a", count: 100) + "://h"
        XCTAssertEqual(NavigationPolicy.target(of: try XCTUnwrap(URL(string: link))),
                       "\u{201C}" + String(repeating: "a", count: 79) + "\u{2026}\u{201D}")
    }

    func testAPageGets200NavigationsIn10Seconds() {
        var now = ContinuousClock.now
        var navigations = PageNavigations(now: { now })
        for _ in 0..<200 { XCTAssertTrue(navigations.next()) }
        XCTAssertFalse(navigations.next(), "the 201st in 10 seconds")
        now += .seconds(10)
        XCTAssertFalse(navigations.next(), "refused until 10 seconds have gone by")
        now += .milliseconds(1)
        XCTAssertTrue(navigations.next(), "then the count starts over")
        for _ in 1..<200 { XCTAssertTrue(navigations.next()) }
        XCTAssertFalse(navigations.next())

        navigations = PageNavigations(now: { now })
        for _ in 0..<1000 {
            now += .milliseconds(100)
            XCTAssertTrue(navigations.next(), "ten a second is never refused")
        }
    }
}

/// Ends once the page it's the delegate of has loaded.
private final class PageLoaded: NSObject, WKNavigationDelegate {
    private var done: CheckedContinuation<Void, Error>?
    func wait() async throws { try await withCheckedThrowingContinuation { done = $0 } }
    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) { done?.resume(); done = nil }
    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) { done?.resume(throwing: error); done = nil }
}

/// A navigation as WebKit hands it to the delegate.
private final class FakeNavigationAction: WKNavigationAction {
    private let fakeRequest: URLRequest
    private let type: WKNavigationType

    init(_ request: URLRequest, type: WKNavigationType) {
        fakeRequest = request
        self.type = type
        super.init()
    }

    override var request: URLRequest { fakeRequest }
    override var navigationType: WKNavigationType { type }
    override var targetFrame: WKFrameInfo? { nil }
}

/// A frame of `origin`'s, as WebKit hands it to a delegate: the one a script message comes from.
@MainActor
private final class FrameProbe: NSObject, WKScriptMessageHandler {
    private var found: CheckedContinuation<WKFrameInfo, Never>?

    static func frame(at origin: String) async -> WKFrameInfo {
        let probe = FrameProbe()
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        configuration.userContentController.add(probe, name: "probe")
        let webView = WKWebView(frame: .zero, configuration: configuration)
        return await withCheckedContinuation { continuation in
            probe.found = continuation
            webView.loadHTMLString("<script>webkit.messageHandlers.probe.postMessage(1)</script>", baseURL: URL(string: origin))
        }
    }

    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        found?.resume(returning: message.frameInfo)
        found = nil
    }
}

private final class LoadRecorder: WKWebView {
    var loads: [URLRequest] = []
    override func load(_ request: URLRequest) -> WKNavigation? {
        loads.append(request)
        return nil
    }
}

/// A page runs under the sheets of Ovenlight's own, such as Tailscale's sign-in over a copy.
@MainActor
final class PageOverSheetsTests: XCTestCase {
    /// Starts from a bare window: a Safari view or sheet an earlier class left up would make a
    /// `present` here silently not take.
    override func setUp() async throws {
        guard let root = OverlayPresenter.pageWindow?.rootViewController else { return }
        for _ in 0..<5 {
            guard let presented = root.presentedViewController else { return }
            await withCheckedContinuation { done in presented.dismiss(animated: false) { done.resume() } }
        }
    }

    /// A page's web view on the top controller of Ovenlight's own window, unlocked.
    private func pageOnTop(at start: String = "https://notes.tail1234.ts.net/",
                           _ configuration: WKWebViewConfiguration = .init()) throws -> (coordinator: WebCoordinator, top: UIViewController, overlay: OverlayPresenter) {
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        overlay.update(isLocked: false, isActive: true)
        var top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        while let presented = top.presentedViewController { top = presented }
        let app = WebApp(name: "Notes", startURL: URL(string: start)!, discovered: true)
        let coordinator = WebCoordinator(app: app, node: nil)
        let webView = WKWebView(frame: top.view.bounds, configuration: configuration)
        top.view.addSubview(webView)
        coordinator.webView = webView
        addTeardownBlock { @MainActor in
            webView.removeFromSuperview()
            overlay.update(isLocked: false, isActive: true)
        }
        return (coordinator, top, overlay)
    }

    /// What a page raises (a Safari view, a dialog) goes over its own screen, never over a sheet
    /// of Ovenlight's, whose Tailscale sign-in a redirect in the Safari view could pass for its own.
    func testAPageCantPresentOverASheetOfOvenlightsOwn() async throws {
        let (coordinator, top, _) = try pageOnTop()
        XCTAssertTrue(coordinator.isOnTop)
        let signIn = UIViewController()
        top.present(signIn, animated: false)
        XCTAssertFalse(coordinator.isOnTop)
        coordinator.openExternally(URL(string: "https://example.com/")!)
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertNil(signIn.presentedViewController, "the page's Safari view went over the sheet")
        await withCheckedContinuation { done in signIn.dismiss(animated: false) { done.resume() } }
    }

    /// The Safari view shares the data of Ovenlight's sign-in: a page's own Safari view, asked
    /// for after another Safari view of Ovenlight's has been on screen, clears the data first,
    /// and opens once the clear has finished.
    func testAPagesSafariViewWaitsForTheSignInToBeCleared() async throws {
        let (coordinator, top, _) = try pageOnTop()
        let link = URL(string: "https://example.com/")!
        let saved = SafariData.clearData
        var finish: [@MainActor () -> Void] = []
        SafariData.clearData = { finish.append($0) }
        defer { SafariData.clearData = saved }
        // As the sign-in leaving the screen does.
        SafariData.touch()
        coordinator.openExternally(link)
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertNil(top.presentedViewController, "the page's Safari view opened before the clear finished")
        XCTAssertEqual(finish.count, 1, "the page's ask started the clear")
        finish.forEach { $0() }
        for _ in 0..<100 where top.presentedViewController == nil { try await Task.sleep(for: .milliseconds(50)) }
        let safari = try XCTUnwrap(top.presentedViewController as? SFSafariViewController, "and the same ask opens once it finishes")
        await withCheckedContinuation { done in safari.dismiss(animated: false) { done.resume() } }
        // Its close starts clears of its own, finished here so none is left under way.
        XCTAssertGreaterThan(finish.count, 1, "the Safari view's close started no clear")
        finish.dropFirst().forEach { $0() }
        XCTAssertTrue(SafariData.isClean, "a clear left under way")
    }

    /// A page's alert, confirm and prompt name the frame of another site that raised them, as
    /// the camera question does, and the app when its own page did.
    func testAPagesDialogsNameTheFrameThatRaisedThem() async throws {
        let (coordinator, top, _) = try pageOnTop()
        let webView = try XCTUnwrap(coordinator.webView)
        for (origin, title) in [("https://notes.tail1234.ts.net", "Notes"), ("https://ads.example.com", "ads.example.com in Notes"),
                                ("https://notes.tail1234.ts.net:8443", "notes.tail1234.ts.net:8443 in Notes")] {
            let frame = await FrameProbe.frame(at: origin)
            coordinator.webView(webView, runJavaScriptAlertPanelWithMessage: "Hi", initiatedByFrame: frame) {}
            var ask = top.presentedViewController as? UIAlertController
            for _ in 0..<50 where ask == nil {
                try await Task.sleep(for: .milliseconds(100))
                ask = top.presentedViewController as? UIAlertController
            }
            XCTAssertEqual(try XCTUnwrap(ask).title, title)
            await withCheckedContinuation { done in top.dismiss(animated: false) { done.resume() } }
        }
    }

    /// The node's screen, its sign-in for one, is Ovenlight's own: the page under it raises
    /// nothing, and the dialog it had up goes as the screen comes, answered as if dismissed.
    func testThePageUnderTheNodesScreenRaisesNothing() async throws {
        let (coordinator, top, _) = try pageOnTop()
        let webView = try XCTUnwrap(coordinator.webView)
        let frame = await FrameProbe.frame(at: "https://notes.tail1234.ts.net")
        var answers = 0
        coordinator.webView(webView, runJavaScriptAlertPanelWithMessage: "Hi", initiatedByFrame: frame) { answers += 1 }
        for _ in 0..<50 where !(top.presentedViewController is UIAlertController) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(top.presentedViewController is UIAlertController, "the page's dialog didn't go up")
        coordinator.nodeCovered = true
        XCTAssertFalse(coordinator.isOnTop)
        for _ in 0..<50 where top.presentedViewController != nil || answers == 0 { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNil(top.presentedViewController, "the page's dialog stayed over the node's screen")
        XCTAssertEqual(answers, 1, "the dialog the node's screen took away went unanswered")
        coordinator.webView(webView, runJavaScriptAlertPanelWithMessage: "Again", initiatedByFrame: frame) { answers += 1 }
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertNil(top.presentedViewController, "a page's dialog went over the node's screen")
        XCTAssertEqual(answers, 2, "a dialog under the node's screen went unanswered")
        coordinator.nodeCovered = false
        XCTAssertTrue(coordinator.isOnTop)
    }

    /// With Ovenlight inactive (the app switcher, Control Center) the privacy cover is over the
    /// pages: they are not on screen, so nothing they raise waits under it.
    func testAPageUnderThePrivacyCoverIsNotOnTop() throws {
        let (coordinator, _, overlay) = try pageOnTop()
        XCTAssertTrue(coordinator.isOnTop)
        overlay.update(isLocked: false, isActive: false)
        XCTAssertFalse(coordinator.isOnTop)
    }

    /// Under the lock, VoiceOver and Voice Control reach only the lock screen: Ovenlight's own
    /// window is out of their reach, and back in it with the unlock.
    func testUnderTheLockOnlyTheLockScreenIsInReach() throws {
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        overlay.update(isLocked: false, isActive: true)
        defer { overlay.update(isLocked: false, isActive: true) }
        let main = try XCTUnwrap(OverlayPresenter.pageWindow)
        XCTAssertFalse(main.accessibilityElementsHidden)
        overlay.update(isLocked: true, isActive: true)
        XCTAssertTrue(main.accessibilityElementsHidden, "the launcher is in reach under the lock")
        overlay.update(isLocked: false, isActive: true)
        XCTAssertFalse(main.accessibilityElementsHidden, "the launcher is out of reach after the unlock")
    }

    /// A script can click a call link without end: past a few in a row, an ask comes first.
    func testCallLinksCountWithThePagesDialogs() async throws {
        let (coordinator, top, _) = try pageOnTop()
        let call = URL(string: "tel:+15555550100")!
        for _ in 0..<PageDialogs.loopCount { coordinator.openExternally(call) }
        XCTAssertNil(top.presentedViewController, "the system asks about the first few")
        coordinator.openExternally(call)
        try await Task.sleep(for: .milliseconds(500))
        let ask = try XCTUnwrap(top.presentedViewController as? UIAlertController, "no ask for a script's call links")
        XCTAssertEqual(ask.title, "Open in Another App?")
        ask.dismiss(animated: false)
    }

    /// A script's click on a FaceTime link meets Ovenlight's ask the first time, before iOS ever
    /// gets the link, as any other app's does: only a call relies on iOS's own.
    func testAFaceTimeLinkAsksFirst() async throws {
        for link in ["facetime-audio:someone@example.com", "facetime:someone@example.com"] {
            let (coordinator, top, _) = try pageOnTop()
            coordinator.openExternally(URL(string: link)!, tapped: true)
            try await Task.sleep(for: .milliseconds(500))
            let ask = try XCTUnwrap(top.presentedViewController as? UIAlertController, "\(link) went to iOS with no ask")
            XCTAssertEqual(ask.title, "Open in Another App?")
            XCTAssertEqual(ask.message, "Notes wants to open \u{201C}\(link)\u{201D}.")
            await withCheckedContinuation { done in ask.dismiss(animated: false) { done.resume() } }
        }
    }

    /// A link for Claude goes to Claude's app only on a tap within 10 seconds of the person's
    /// touch on the page, with the page on top: anything else takes the Safari view. No other
    /// website opens while iOS answers, and where Claude's app isn't there the Safari view opens.
    func testOnlyATouchedTapHandsToClaude() async throws {
        let (coordinator, top, _) = try pageOnTop()
        let webView = try XCTUnwrap(coordinator.webView)
        let link = URL(string: "https://claude.ai/customize/connectors?modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=https%3A%2F%2Fbox.tail1234.ts.net%2Fmcp")!
        let site = URL(string: "https://example.com/")!
        var asked: [URL] = [], answers: [@MainActor (Bool) -> Void] = []
        let saved = WebCoordinator.openInApp
        WebCoordinator.openInApp = { url, answer in asked.append(url); answers.append(answer) }
        let savedClear = SafariData.clearData
        SafariData.clearData = { $0() }
        defer { WebCoordinator.openInApp = saved; SafariData.clearData = savedClear }
        // A touch on the page, through the watcher on its web view.
        let touch = { webView.gestureRecognizers?.compactMap { $0 as? TouchWatcher }.first?.touchesBegan([], with: UIEvent()) }
        func open(_ url: URL, tapped: Bool) {
            coordinator.dialogs = PageDialogs()
            coordinator.openExternally(url, tapped: tapped)
        }
        func safariView(_ why: String) async throws {
            for _ in 0..<100 where !(top.presentedViewController is SFSafariViewController) { try await Task.sleep(for: .milliseconds(50)) }
            let safari = try XCTUnwrap(top.presentedViewController as? SFSafariViewController, why)
            await withCheckedContinuation { done in safari.dismiss(animated: false) { done.resume() } }
            try await Task.sleep(for: .milliseconds(200))
        }

        touch()
        XCTAssertGreaterThan(coordinator.lastTouch, .now - 1, "the touch didn't reach the page")
        open(link, tapped: false)
        try await safariView("a script's trip after a touch: the Safari view")
        coordinator.lastTouch = .now - 11
        open(link, tapped: true)
        try await safariView("a tap with a stale touch: the Safari view")
        touch()
        let sheet = UIViewController()
        top.present(sheet, animated: false)
        open(link, tapped: true)
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertNil(sheet.presentedViewController, "the page's Safari view went over the sheet")
        await withCheckedContinuation { done in sheet.dismiss(animated: false) { done.resume() } }
        XCTAssertEqual(asked, [], "Claude's app asked without a fresh touch on top")

        touch()
        open(link, tapped: true)
        XCTAssertEqual(asked, [link], "a touched tap on top: Claude's app")
        open(site, tapped: true)
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertNil(top.presentedViewController, "another website opened while iOS answered")
        try XCTUnwrap(answers.first, "Claude's app wasn't asked")(false)
        try await safariView("Claude's app not there: the Safari view")
        touch()
        open(link, tapped: true)
        XCTAssertEqual(asked, [link, link], "the answer let the next link through")
        XCTAssertEqual(answers.count, 2, "the next link didn't ask Claude's app")
        try XCTUnwrap(answers.dropFirst().first)(true)
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertNil(top.presentedViewController, "Claude's app opened, and a Safari view too")
    }

    /// A box's Connect Claude is a form POST that its app node answers with a 303 to Claude's
    /// add-connector page. Through WebKit's own navigation, a connector on another node of the
    /// app's tailnet hands to Claude's app, and one on another tailnet opens in the Safari view.
    func testABoxsConnectRedirectHandsToClaudeOnlyOnItsOwnTailnet() async throws {
        let saved = WebCoordinator.openInApp, savedClear = SafariData.clearData
        var asked: [URL] = []
        WebCoordinator.openInApp = { url, _ in asked.append(url) }
        SafariData.clearData = { $0() }
        defer { WebCoordinator.openInApp = saved; SafariData.clearData = savedClear }
        for tailnet in ["tail1234", "tail9999"] {
            asked = []
            let connector = "https://claude-y.\(tailnet).ts.net/mcp/123456"
            let add = URL(string: "https://claude.ai/customize/connectors?modal=add-custom-connector&connectorName=Ovenlight&connectorUrl="
                          + connector.addingPercentEncoding(withAllowedCharacters: .alphanumerics)!)!
            let node = try await BoxNode(host: "app-x.tail1234.ts.net", connect: add)
            defer { node.stop() }
            let configuration = WKWebViewConfiguration()
            configuration.websiteDataStore = .nonPersistent()
            configuration.websiteDataStore.proxyConfigurations = [node.proxy]
            let (coordinator, top, _) = try pageOnTop(at: "https://app-x.tail1234.ts.net/", configuration)
            let webView = try XCTUnwrap(coordinator.webView)
            let delegate = TrustingDelegate(coordinator, host: "app-x.tail1234.ts.net", certificate: node.certificate)
            webView.navigationDelegate = delegate
            webView.load(URLRequest(url: URL(string: "https://app-x.tail1234.ts.net/")!))
            for _ in 0..<200 where webView.isLoading || webView.url?.path != "/" { try await Task.sleep(for: .milliseconds(50)) }
            XCTAssertEqual(webView.url?.host, "app-x.tail1234.ts.net", "the box's page didn't load")
            coordinator.lastTouch = .now
            webView.evaluateJavaScript("document.forms[0].submit()", completionHandler: nil)
            if tailnet == "tail1234" {
                for _ in 0..<200 where asked.isEmpty { try await Task.sleep(for: .milliseconds(50)) }
                XCTAssertEqual(asked, [add], "a connector on the app's own tailnet: Claude's app")
                XCTAssertEqual(node.posts, 1)
            } else {
                for _ in 0..<200 where !(top.presentedViewController is SFSafariViewController) { try await Task.sleep(for: .milliseconds(50)) }
                let safari = try XCTUnwrap(top.presentedViewController as? SFSafariViewController, "a connector on another tailnet: the Safari view")
                XCTAssertEqual(asked, [], "Claude's app asked for another tailnet's connector")
                XCTAssertEqual(node.posts, 1)
                await withCheckedContinuation { done in safari.dismiss(animated: false) { done.resume() } }
            }
            webView.navigationDelegate = nil
        }
    }
}

/// The keyboard's frame on the screen, as UIKit last announced it.
@MainActor
final class KeyboardFrame {
    var frame = CGRect.null
    private var watch: NSObjectProtocol?

    init() {
        watch = NotificationCenter.default.addObserver(forName: UIResponder.keyboardWillChangeFrameNotification, object: nil, queue: .main) { [weak self] note in
            let end = note.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? CGRect
            MainActor.assumeIsolated { self?.frame = end ?? .null }
        }
    }

    deinit { watch.map(NotificationCenter.default.removeObserver) }
}

/// After Ovenlight's own unlock, a field that had the keyboard as the lock came up has it back
/// (`FocusReturn`), as it does after the phone's own lock.
@MainActor
final class UnlockFocusTests: XCTestCase {
    private var overlay: OverlayPresenter!
    private var top: UIViewController!

    override func setUp() async throws {
        overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        overlay.update(isLocked: false, isActive: true)
        try await Task.sleep(for: .milliseconds(400))
        top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        while let presented = top.presentedViewController { top = presented }
        addTeardownBlock { @MainActor [overlay] in overlay?.update(isLocked: false, isActive: true) }
    }

    /// A field on the top controller, with the keyboard.
    private func field() -> UITextField {
        let field = UITextField(frame: CGRect(x: 20, y: 200, width: 200, height: 40))
        top.view.addSubview(field)
        addTeardownBlock { @MainActor in
            field.resignFirstResponder()
            field.removeFromSuperview()
        }
        XCTAssertTrue(field.becomeFirstResponder())
        return field
    }

    private static let form = "<input id=f value=milk>"

    /// A page on the top controller, first responder, and its WebKit view that takes the keys.
    private func page(_ html: String = form) async throws -> (webView: WKWebView, content: UIView) {
        let webView = WKWebView(frame: top.view.bounds)
        top.view.addSubview(webView)
        addTeardownBlock { @MainActor in
            webView.resignFirstResponder()
            webView.removeFromSuperview()
        }
        try await load(html, in: webView)
        XCTAssertTrue(webView.becomeFirstResponder())
        let content = try XCTUnwrap(webView.scrollView.subviews.first { $0 is UITextInput })
        return (webView, content)
    }

    private func load(_ html: String, in webView: WKWebView) async throws {
        webView.loadHTMLString(html, baseURL: URL(string: "https://notes.tail1234.ts.net/"))
        for _ in 0..<100 {
            try await Task.sleep(for: .milliseconds(50))
            if !webView.isLoading, try await webView.callAsyncJavaScript("return document.readyState === 'complete'", contentWorld: .page) as? Bool == true { return }
        }
        XCTFail("the page didn't load")
    }

    /// The page's field `f`, in `root`, takes the focus. The test's own script counts as the
    /// person, so a focus in a page that is first responder opens its input session.
    private func focusField(in page: (webView: WKWebView, content: UIView), root: String = "document") async throws {
        _ = try await page.webView.callAsyncJavaScript("\(root).getElementById('f').focus()", contentWorld: .page)
        for _ in 0..<40 where (page.content as? UITextInput)?.isEditable != true { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertEqual((page.content as? UITextInput)?.isEditable, true, "the field has no input session")
    }

    private func lock() { overlay.update(isLocked: true, isActive: true) }

    /// Unlocks, and waits out the lock screen's fade.
    private func unlock() async throws {
        overlay.update(isLocked: false, isActive: true)
        try await Task.sleep(for: .milliseconds(600))
    }

    func testAFieldThatHadTheKeyboardHasItBackAfterTheUnlock() async throws {
        let field = field()
        lock()
        XCTAssertFalse(field.isFirstResponder, "the field kept the keys under the lock")
        try await unlock()
        XCTAssertTrue(field.isFirstResponder)
    }

    func testAPageFieldThatHadTheKeyboardHasItsCaretBack() async throws {
        let page = try await page()
        try await focusField(in: page)
        lock()
        XCTAssertFalse(page.content.isFirstResponder)
        try await unlock()
        XCTAssertTrue(page.content.isFirstResponder)
        for _ in 0..<40 where (page.content as? UITextInput)?.isEditable != true { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertEqual((page.content as? UITextInput)?.isEditable, true, "no input session again")
        let focus = try await page.webView.callAsyncJavaScript("return document.activeElement.id + ' ' + document.hasFocus()", contentWorld: .page) as? String
        XCTAssertEqual(focus, "f true")
    }

    /// UIKit's hardware keyboard mode, which the simulator keeps on, turned off in this process
    /// only, as on a phone with no keyboard attached. UIKit's own switch (KIF's
    /// `setInHardwareKeyboardMode:`) doesn't hold: UIKit turns the mode back on as a view becomes
    /// first responder. So the answer WebKit reads, `+[UIKeyboard isInHardwareKeyboardMode]`, is
    /// replaced for the test. In that mode WebKit starts no input session for a focus the person
    /// didn't make.
    private func withoutHardwareKeyboard() throws {
        let keyboard: AnyClass = try XCTUnwrap(NSClassFromString("UIKeyboard"), "UIKit has no UIKeyboard")
        let name = NSSelectorFromString("isInHardwareKeyboardMode")
        let method = try XCTUnwrap(class_getClassMethod(keyboard, name), "UIKit has no +[UIKeyboard isInHardwareKeyboardMode]")
        let off: @convention(block) (AnyObject) -> Bool = { _ in false }
        let was = method_setImplementation(method, imp_implementationWithBlock(off))
        addTeardownBlock { method_setImplementation(method, was) }
    }

    /// With no hardware keyboard, the keyboard itself comes back, not only the caret.
    func testAPageFieldHasItsKeyboardBackWithNoHardwareKeyboard() async throws {
        try await theFieldHasItsKeyboardBack(in: Self.form)
    }

    func testAFieldInAShadowRootHasItsKeyboardBack() async throws {
        try await theFieldHasItsKeyboardBack(
            in: "<div id=h></div><script>h.attachShadow({ mode: 'open' }).innerHTML = '<input id=f value=milk>'</script>",
            root: "document.getElementById('h').shadowRoot")
    }

    /// A field in a frame of the page's own keeps its focus and caret, and has its keyboard back.
    func testAFieldInAFrameHasItsKeyboardBack() async throws {
        try await theFieldHasItsKeyboardBack(in: "<iframe id=i srcdoc='<input id=f value=milk>'></iframe>", root: "document.getElementById('i').contentDocument")
    }

    /// The field `f` in `html`, inside `root`, had the keyboard as the lock came, with no
    /// hardware keyboard.
    private func theFieldHasItsKeyboardBack(in html: String, root: String = "document") async throws {
        try withoutHardwareKeyboard()
        let page = try await page(html)
        try await focusField(in: page, root: root)
        lock()
        try await unlock()
        XCTAssertTrue(page.content.isFirstResponder)
        let focus = try await page.webView.callAsyncJavaScript("return \(root).activeElement?.id ?? null", contentWorld: .page) as? String
        XCTAssertEqual(focus, "f", "the field lost the focus")
        for _ in 0..<40 where (page.content as? UITextInput)?.isEditable != true { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertEqual((page.content as? UITextInput)?.isEditable, true, "focus and caret back, but no input session")
    }

    /// A field in a frame from elsewhere (a sandboxed one has an origin of its own), which the
    /// return can't read, keeps the focus it had.
    func testAFieldInAFrameFromElsewhereKeepsItsFocus() async throws {
        let page = try await page("""
            <iframe id=i sandbox=allow-scripts srcdoc="<input id=f value=milk><script>\
            onmessage = e => e.data === 'focus' ? f.focus() : parent.postMessage(document.activeElement.id, '*')</script>"></iframe>\
            <script>onmessage = e => window.heard = e.data</script>
            """)
        _ = try await page.webView.callAsyncJavaScript("document.getElementById('i').contentWindow.postMessage('focus', '*')", contentWorld: .page)
        for _ in 0..<40 where (page.content as? UITextInput)?.isEditable != true { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertEqual((page.content as? UITextInput)?.isEditable, true, "the frame's field has no input session")
        lock()
        try await unlock()
        XCTAssertTrue(page.content.isFirstResponder)
        let focus = try await page.webView.callAsyncJavaScript("""
            window.heard = null;
            document.getElementById('i').contentWindow.postMessage('where', '*');
            for (let i = 0; i < 100 && window.heard == null; i++) await new Promise(r => setTimeout(r, 20));
            return window.heard;
            """, contentWorld: .page) as? String
        XCTAssertEqual(focus, "f", "the frame's field lost the focus")
    }

    /// The return does nothing past its deadline: a page held up that long might run it under a
    /// lock that came since.
    func testTheKeyboardReturnDoesNothingPastItsDeadline() async throws {
        try withoutHardwareKeyboard()
        let page = try await page()
        try await focusField(in: page)
        XCTAssertTrue(page.content.resignFirstResponder())
        XCTAssertTrue(page.content.becomeFirstResponder())
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual((page.content as? UITextInput)?.isEditable, false, "the caret came back with its input session")
        page.webView.evaluateJavaScript(FocusReturn.focusAgain(before: .distantPast), in: nil, in: .defaultClient)
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertEqual((page.content as? UITextInput)?.isEditable, false, "the keyboard came back past the deadline")
        page.webView.evaluateJavaScript(FocusReturn.focusAgain(before: .now + 0.5), in: nil, in: .defaultClient)
        for _ in 0..<40 where (page.content as? UITextInput)?.isEditable != true { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertEqual((page.content as? UITextInput)?.isEditable, true, "nor before it")
    }

    /// A field at the bottom of the screen comes back above the keyboard, as after a tap on it.
    /// At 16 pixels WebKit doesn't zoom in on it.
    func testAFieldAtTheBottomComesBackAboveTheKeyboard() async throws {
        try withoutHardwareKeyboard()
        let keyboard = KeyboardFrame()
        let page = try await page("<meta name=viewport content='width=device-width, initial-scale=1'><body style='margin:0'><input id=f value=milk style='position:absolute;bottom:0;width:100%;font-size:16px'>")
        try await focusField(in: page)
        let screen = try XCTUnwrap(page.webView.window).bounds
        for _ in 0..<40 where !keyboard.frame.intersects(screen) { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertTrue(keyboard.frame.intersects(screen), "no keyboard on the screen")
        lock()
        try await unlock()
        var field = CGRect.null
        for _ in 0..<40 where !(keyboard.frame.intersects(screen) && field.maxY <= keyboard.frame.minY) {
            try await Task.sleep(for: .milliseconds(50))
            let at = try await page.webView.callAsyncJavaScript(
                "const r = document.getElementById('f').getBoundingClientRect(); return [r.left + scrollX, r.top + scrollY, r.width, r.height]",
                contentWorld: .page) as? [Double] ?? []
            if at.count == 4 { field = page.content.convert(CGRect(x: at[0], y: at[1], width: at[2], height: at[3]), to: nil) }
        }
        XCTAssertTrue(keyboard.frame.intersects(screen) && field.maxY <= keyboard.frame.minY, "the field came back under the keyboard: \(field), keyboard \(keyboard.frame)")
    }

    func testTheFieldWaitsForTheLockScreenToGo() async throws {
        let field = field()
        lock()
        overlay.update(isLocked: false, isActive: true)
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertFalse(field.isFirstResponder, "the keyboard came back while the lock screen faded")
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertTrue(field.isFirstResponder)
    }

    /// Face ID's prompt makes Ovenlight inactive, and a failed or cancelled one leaves it
    /// locked: nothing comes back until an unlock succeeds.
    func testAFailedUnlockGivesNothingBack() async throws {
        let field = field()
        lock()
        overlay.update(isLocked: true, isActive: false)
        overlay.update(isLocked: true, isActive: true)
        try await Task.sleep(for: .milliseconds(600))
        XCTAssertFalse(field.isFirstResponder, "the field took the keys back behind the lock")
        try await unlock()
        XCTAssertTrue(field.isFirstResponder, "the unlock that succeeded after it")
    }

    /// A notification's page, a link's app, a share's picker: the router sends Ovenlight there.
    func testAnUnlockThatLeadsElsewhereGivesNothingBack() async throws {
        let router = try XCTUnwrap(GuestManager.shared.router)
        let field = field()
        lock()
        router.objectWillChange.send()
        try await unlock()
        XCTAssertFalse(field.isFirstResponder)
    }

    /// A navigation, a reload or a Keep Warm copy going live under the lock.
    func testAPageThatLoadedUnderTheLockGivesNothingBack() async throws {
        let page = try await page()
        try await focusField(in: page)
        lock()
        try await load(Self.form, in: page.webView)
        try await unlock()
        XCTAssertFalse(page.content.isFirstResponder)
    }

    func testAFieldUnderSomethingNewGivesNothingBack() async throws {
        let field = field()
        lock()
        let cover = UIViewController()
        top.present(cover, animated: false)
        addTeardownBlock { @MainActor in cover.dismiss(animated: false) }
        try await unlock()
        XCTAssertFalse(field.isFirstResponder)
    }

    /// Sign-in, the owner's approval or a stuck node that came up under the lock puts the node's
    /// screen over the page, which takes no keys under it.
    func testAPageUnderTheNodesScreenGetsNothingBack() async throws {
        let page = try await page()
        let coordinator = WebCoordinator(app: WebApp(name: "Notes", startURL: URL(string: "https://notes.tail1234.ts.net/")!, discovered: true), node: nil)
        page.webView.navigationDelegate = coordinator
        coordinator.webView = page.webView
        try await focusField(in: page)
        lock()
        coordinator.nodeCovered = true
        try await unlock()
        XCTAssertFalse(page.content.isFirstResponder)
    }

    /// A page that is first responder with no field's input session: one it focused by script
    /// with the software keyboard, or one whose keyboard the person put down.
    func testAPageWithoutAnInputSessionGetsNothingBack() async throws {
        let page = try await page()
        XCTAssertEqual((page.content as? UITextInput)?.isEditable, false)
        lock()
        try await unlock()
        XCTAssertFalse(page.content.isFirstResponder)
    }

    /// Control Center, the notifications pulled down and the app switcher bring only the cover,
    /// which leaves the keyboard alone, and gives back none it didn't take.
    func testTheCoverAloneLeavesTheKeyboardAlone() async throws {
        let field = field()
        overlay.update(isLocked: false, isActive: false)
        XCTAssertTrue(field.isFirstResponder)
        try await unlock()
        XCTAssertTrue(field.isFirstResponder)
        overlay.update(isLocked: false, isActive: false)
        field.resignFirstResponder()
        try await unlock()
        XCTAssertFalse(field.isFirstResponder)
    }

    /// Ovenlight in the background with the lock's delay set to `delay` seconds: 0 makes the
    /// return lock.
    private func backgroundedLock(delay: Int = 0) -> LockManager {
        var saved = false
        let lock = LockManager(hasSavedData: { saved }, defaults: .throwaway(for: self))
        let previous = lock.lockAfterSeconds
        addTeardownBlock { @MainActor in lock.lockAfterSeconds = previous }
        lock.lockAfterSeconds = delay
        saved = true
        lock.didEnterBackground()
        return lock
    }

    /// iOS gives the page under the cover its focus, and the keys typed, as Ovenlight comes back
    /// from the background, before it's active.
    func testTheLockComesUpAsOvenlightComesBack() async throws {
        let field = field()
        overlay.update(isLocked: false, isActive: false)
        overlay.willEnterForeground(lock: backgroundedLock())
        XCTAssertTrue(overlay.isLocked)
        XCTAssertFalse(field.isFirstResponder, "the field takes keys under the cover")
        XCTAssertEqual(field.window?.isKeyWindow, false, "the page's window takes the keys")
        try await unlock()
        XCTAssertTrue(field.isFirstResponder)
    }

    /// In the background WebKit ends a page field's input session, which the lock on the return
    /// then can't see: what counts is the keyboard as Ovenlight left.
    func testAFieldThatHadTheKeyboardAsOvenlightLeftHasItBack() async throws {
        let field = field()
        overlay.update(isLocked: false, isActive: false)
        field.resignFirstResponder()
        overlay.willEnterForeground(lock: backgroundedLock())
        try await unlock()
        XCTAssertTrue(field.isFirstResponder)
    }

    /// Back within the lock's delay, nothing locks and the field keeps the keys, as before.
    func testAReturnWithinTheDelayDoesNotLock() async throws {
        let field = field()
        overlay.update(isLocked: false, isActive: false)
        let lock = backgroundedLock(delay: 60)
        overlay.willEnterForeground(lock: lock)
        overlay.didActivate(lock: lock)
        XCTAssertFalse(overlay.isLocked)
        XCTAssertTrue(field.isFirstResponder)
        XCTAssertEqual(field.window?.isKeyWindow, true)
    }

    /// A lock that comes due between the return and activation comes up as Ovenlight becomes
    /// active, before the page's window is keyed.
    func testALockThatCameDueOnTheWayComesUpAsOvenlightBecomesActive() async throws {
        let field = field()
        overlay.update(isLocked: false, isActive: false)
        let lock = backgroundedLock(delay: 60)
        overlay.willEnterForeground(lock: lock)
        lock.lockAfterSeconds = 0
        overlay.didActivate(lock: lock)
        XCTAssertTrue(overlay.isLocked)
        XCTAssertFalse(field.isFirstResponder, "the field takes keys under the lock")
        XCTAssertEqual(field.window?.isKeyWindow, false, "the page's window takes the keys")
    }
}

/// An app node's own navigation delegate, its coordinator, with the node's test certificate
/// trusted for its host, as a real node's is by the system.
@MainActor
private final class TrustingDelegate: NSObject, WKNavigationDelegate {
    private let coordinator: WebCoordinator
    private let host: String
    private let certificate: Data

    init(_ coordinator: WebCoordinator, host: String, certificate: Data) {
        (self.coordinator, self.host, self.certificate) = (coordinator, host, certificate)
    }

    override func responds(to selector: Selector!) -> Bool { super.responds(to: selector) || coordinator.responds(to: selector) }
    override func forwardingTarget(for selector: Selector!) -> Any? { coordinator.responds(to: selector) ? coordinator : nil }

    func webView(_ webView: WKWebView, didReceive challenge: URLAuthenticationChallenge,
                 completionHandler: @escaping @MainActor (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        let credential = KeepWarmTrust.credential(for: challenge, appHost: host, certificate: certificate)
        completionHandler(credential == nil ? .performDefaultHandling : .useCredential, credential)
    }
}

/// A box's app node behind an HTTP CONNECT proxy: every name asked for reaches one HTTPS
/// server on loopback with a certificate for `host`. Its `/` is a Connect Claude form, and a
/// POST to `/connect` is answered with a 303 to `connect`.
final class BoxNode: @unchecked Sendable {
    let certificate: Data
    private let queue = DispatchQueue(label: "box-node")
    private let server: NWListener
    private let relay: NWListener
    private var _posts = 0
    var posts: Int { queue.sync { _posts } }
    var proxy: ProxyConfiguration { ProxyConfiguration(httpCONNECTProxy: .hostPort(host: "127.0.0.1", port: relay.port!)) }

    init(host: String, connect: URL) async throws {
        let (identity, certificate) = try CopyCertificate.identity(for: host)
        self.certificate = certificate
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_local_identity(tls.securityProtocolOptions, try XCTUnwrap(sec_identity_create(identity)))
        sec_protocol_options_add_tls_application_protocol(tls.securityProtocolOptions, "http/1.1")
        let secure = NWParameters(tls: tls, tcp: NWProtocolTCP.Options())
        secure.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        server = try NWListener(using: secure)
        let plain = NWParameters.tcp
        plain.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        relay = try NWListener(using: plain)
        server.newConnectionHandler = { [weak self] connection in Task { await self?.answer(connection, connect: connect) } }
        relay.newConnectionHandler = { [weak self] connection in Task { await self?.pass(connection) } }
        try await server.start(on: queue) {}
        try await relay.start(on: queue) {}
    }

    func stop() {
        server.cancel()
        relay.cancel()
    }

    /// Reads up to the blank line ending a head, and returns the head and what came after it.
    private static func head(from connection: NWConnection) async throws -> (String, Data) {
        var buffer = Data()
        while buffer.range(of: Data("\r\n\r\n".utf8)) == nil {
            buffer += try await connection.receive(atMost: 64 * 1024)
        }
        let end = buffer.range(of: Data("\r\n\r\n".utf8))!
        return (String(decoding: buffer[..<end.lowerBound], as: UTF8.self), Data(buffer[end.upperBound...]))
    }

    private func answer(_ connection: NWConnection, connect: URL) async {
        defer { connection.cancel() }
        do {
            try await connection.start(on: queue, timeout: 5)
            let (head, rest) = try await Self.head(from: connection)
            let lines = head.components(separatedBy: "\r\n")
            let length = lines.lazy.compactMap { line -> Int? in
                let parts = line.split(separator: ":", maxSplits: 1)
                return parts.count == 2 && parts[0].lowercased() == "content-length" ? Int(parts[1].trimmingCharacters(in: .whitespaces)) : nil
            }.first ?? 0
            if rest.count < length { _ = try await connection.receive(exactly: length - rest.count) }
            let answer: String
            if lines[0].hasPrefix("POST /connect ") {
                queue.sync { _posts += 1 }
                answer = "HTTP/1.1 303 See Other\r\nLocation: \(connect.absoluteString)\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            } else {
                let body = #"<form method="post" action="/connect"><button>Connect Claude</button></form>"#
                answer = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: \(body.utf8.count)\r\nConnection: close\r\n\r\n\(body)"
            }
            try await connection.send(Data(answer.utf8))
        } catch {}
    }

    /// Answers a CONNECT, whatever name it asks for, and passes its bytes to and from the server.
    private func pass(_ client: NWConnection) async {
        let upstream = NWConnection(host: .ipv4(.loopback), port: server.port!, using: .tcp)
        defer { client.cancel(); upstream.cancel() }
        do {
            try await client.start(on: queue, timeout: 5)
            let (_, rest) = try await Self.head(from: client)
            try await upstream.start(on: queue, timeout: 5)
            try await client.send(Data("HTTP/1.1 200 Connection Established\r\n\r\n".utf8))
            if !rest.isEmpty { try await upstream.send(rest) }
            await withTaskGroup(of: Void.self) { group in
                for (from, to) in [(client, upstream), (upstream, client)] {
                    group.addTask {
                        while let data = try? await from.receive(atMost: 64 * 1024) {
                            guard (try? await to.send(data)) != nil else { break }
                        }
                        from.cancel()
                        to.cancel()
                    }
                }
            }
        } catch {}
    }
}

/// Every Safari view of Ovenlight's shares its browser data with the others, a page's own
/// included, so each forgets a Tailscale sign-in made in it once it has left the screen for
/// good: closed, or taken away with the app it was opened over. Only the sign-in page keeps it,
/// for the Machines page.
@MainActor
final class SafariClearTests: XCTestCase {
    private var cleared = 0
    private let notes = WebApp(name: "Notes", startURL: URL(string: "https://notes.tail1234.ts.net/")!, discovered: true)
    private let photos = WebApp(name: "Photos", startURL: URL(string: "https://photos.tail1234.ts.net/")!, discovered: true)
    private let link = URL(string: "https://example.com/")!

    override func setUp() async throws {
        try await super.setUp()
        let saved = SafariData.clearData
        SafariData.clearData = { [weak self] done in self?.cleared += 1; done() }
        addTeardownBlock { @MainActor in SafariData.clearData = saved }
    }

    /// A window of its own, in the test host's scene, with `root` at its root.
    private func window(_ root: UIViewController) throws -> UIWindow {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = root
        window.isHidden = false
        addTeardownBlock { @MainActor in
            root.dismiss(animated: false)
            window.isHidden = true
        }
        return window
    }

    private func until(_ what: String, _ done: () -> Bool) async throws {
        for _ in 0..<100 where !done() { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertTrue(done(), what)
    }

    private func present(_ controller: UIViewController, on presenter: UIViewController) async {
        await withCheckedContinuation { done in presenter.present(controller, animated: false) { done.resume() } }
    }

    private func dismiss(_ controller: UIViewController) async {
        await withCheckedContinuation { done in controller.dismiss(animated: false) { done.resume() } }
    }

    /// The verifier's case: the root takes away the cover a page's Safari view sits on, and the
    /// view never hears Done. One clear, and none more once the view is let go.
    func testAPagesSafariViewForgetsTheSignInWhenWhatItSitsOnGoes() async throws {
        let root = UIViewController()
        _ = try window(root)
        let cover = UIViewController()
        cover.modalPresentationStyle = .fullScreen
        await present(cover, on: root)
        let page = WebCoordinator(app: notes, node: nil)
        var safari: SFSafariViewController? = page.safariView(for: link)
        await present(safari!, on: cover)
        XCTAssertEqual(cleared, 0)
        await dismiss(root)
        XCTAssertNil(safari?.presentingViewController)
        XCTAssertEqual(cleared, 1)
        safari = nil
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(cleared, 1)
    }

    /// Done, or a swipe, dismisses the view itself.
    func testAPagesSafariViewForgetsTheSignInAsItIsDismissed() async throws {
        let root = UIViewController()
        _ = try window(root)
        let safari = WebCoordinator(app: notes, node: nil).safariView(for: link)
        await present(safari, on: root)
        await dismiss(safari)
        XCTAssertEqual(cleared, 1)
    }

    /// Ovenlight's root as far as the open app goes: its cover and sheet, driven by a Router.
    private struct CoverHost: View {
        @ObservedObject var router: Router

        var body: some View {
            Color.clear
                .fullScreenCover(item: $router.openApp, onDismiss: router.appDismissed) { app in
                    Color.white.onAppear { router.appAppeared(app) }
                }
                .sheet(item: $router.sheet, onDismiss: router.sheetDismissed) { _ in
                    Color.white.onAppear(perform: router.sheetAppeared)
                }
        }
    }

    /// Notes open, with a Safari view its page raised over it; `takeAway` then does what
    /// Ovenlight does, and the view goes with the cover.
    private func safariOverNotes(_ takeAway: (Router) -> Void) async throws {
        let apps = [notes, photos]
        let router = Router(apps: { apps })
        let host = UIHostingController(rootView: CoverHost(router: router))
        _ = try window(host)
        router.open(notes)
        try await until("the app's cover shows") { host.presentedViewController.map { !$0.isBeingPresented } ?? false }
        let cover = try XCTUnwrap(host.presentedViewController)
        let safari = WebCoordinator(app: notes, node: nil).safariView(for: link)
        await present(safari, on: cover)
        XCTAssertEqual(cleared, 0)
        takeAway(router)
        try await until("the Safari view went") { safari.presentingViewController == nil && safari.viewIfLoaded?.window == nil }
        XCTAssertEqual(cleared, 1)
    }

    func testATappedNotificationForAnotherAppTakesThePagesSafariViewAway() async throws {
        try await safariOverNotes { $0.openNotification(host: photos.host, path: nil, node: nil) }
    }

    func testAnOvenlightLinkTakesThePagesSafariViewAway() async throws {
        try await safariOverNotes { $0.handle(URL(string: "ovenlight://open?app=Photos")!) }
    }

    func testOpeningAnotherAppTakesThePagesSafariViewAway() async throws {
        try await safariOverNotes { $0.open(photos) }
    }

    func testASheetOverTheAppTakesThePagesSafariViewAway() async throws {
        try await safariOverNotes { $0.present(.settings) }
    }

    func testClosingTheAppForGoodTakesThePagesSafariViewAway() async throws {
        try await safariOverNotes { $0.closeForGood() }
    }

    /// Going to the background dismisses nothing: the lock and the privacy cover are a window
    /// over Ovenlight's own. The Safari view stays where it was, so its sign-in stays too until
    /// it closes.
    func testThePagesSafariViewStaysUnderTheLockWithItsSignIn() async throws {
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        overlay.update(isLocked: false, isActive: true)
        var top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        while let presented = top.presentedViewController { top = presented }
        // A page's Safari view sits on its app's cover, as in Ovenlight. The root's own task
        // (`forgetLeftoverTailscaleSession`) runs again once it shows after one of UIKit's covers.
        let cover = UIViewController()
        cover.modalPresentationStyle = .fullScreen
        await present(cover, on: top)
        let safari = WebCoordinator(app: notes, node: nil).safariView(for: link)
        await present(safari, on: cover)
        overlay.update(isLocked: false, isActive: false)
        overlay.update(isLocked: true, isActive: false)
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertTrue(safari.presentingViewController === cover, "the lock took the Safari view away")
        XCTAssertEqual(cleared, 0)
        overlay.update(isLocked: false, isActive: true)
        await dismiss(safari)
        XCTAssertEqual(cleared, 1)
        await dismiss(cover)
    }

    /// Ovenlight's own pages in a Safari view (pricing, Terms, Privacy, the Machines page) each
    /// forget the sign-in as their sheet closes; the sign-in page doesn't.
    func testEverySafariViewForgetsTheSignInAsItClosesButTheSignInPage() async throws {
        let root = UIViewController()
        _ = try window(root)
        // Each one coming and going leaves the data unclean for a page's Safari view (`SafariData`)
        // until a clear begun since finishes: the test's own do, the one as each closes is held.
        let counting = SafariData.clearData
        var finish: [@MainActor () -> Void] = []
        SafariData.clearData = { done in counting { finish.append(done) } }
        defer { SafariData.clearData = counting }
        func clean() {
            SafariData.clear()
            finish.forEach { $0() }
            finish = []
        }
        let pages = [AppLinks.tailscalePricing, PilotLightView.terms, AppLinks.privacyPolicy, OwnerApprovalPrompt.machinesPage]
        for url in pages {
            clean()
            XCTAssertTrue(SafariData.isClean)
            await present(UIHostingController(rootView: SafariView(url: url)), on: root)
            XCTAssertFalse(SafariData.isClean, "shown: \(url)")
            clean()
            let before = cleared
            await dismiss(root)
            XCTAssertFalse(SafariData.isClean, "gone: \(url)")
            XCTAssertEqual(cleared, before + 1, "cleared as it closed: \(url)")
        }
        let before = cleared
        await present(UIHostingController(rootView: SafariView(url: URL(string: "https://login.tailscale.com/a/abc123")!, keepsSession: true)), on: root)
        await dismiss(root)
        XCTAssertEqual(cleared, before)
    }

    /// The sign-in page closed while the iPhone waits for approval hands its sign-in to the
    /// Machines page, which clears it as it closes (above). Closed any other way, the sign-in goes.
    func testTheSignInPageHandsItsSignInToTheMachinesPage() {
        let router = Router()
        var sheet: RootSheet?
        TailscaleSheet.signInClosed(&sheet, state: .awaitingApproval, router: router, over: nil)
        guard case .approve = sheet else { return XCTFail("on to the Machines page") }
        XCTAssertEqual(cleared, 0, "the Machines page uses the sign-in")
        router.openApp = notes
        sheet = nil
        TailscaleSheet.signInClosed(&sheet, state: .awaitingApproval, router: router, over: notes)
        guard case .approve = sheet else { return XCTFail("on to the Machines page, over the app") }
        XCTAssertEqual(cleared, 0)

        sheet = nil
        TailscaleSheet.signInClosed(&sheet, state: .ready, router: router, over: notes)
        XCTAssertNil(sheet)
        XCTAssertEqual(cleared, 1)
        sheet = .settings
        TailscaleSheet.signInClosed(&sheet, state: .awaitingApproval, router: router, over: nil)
        guard case .settings = sheet else { return XCTFail("another sheet took its place") }
        XCTAssertEqual(cleared, 2)
    }

    /// Closed in the second after Tailscale says Logged in, the node's status (read once a
    /// second) hasn't reached the approval yet: the sign-in waits for it, and the Machines page
    /// follows rather than asking for a second sign-in.
    func testASignInClosedJustAfterLoggedInStillReachesTheMachinesPage() async {
        let router = Router()
        var sheet: RootSheet?
        let binding = Binding<RootSheet?>(get: { sheet }, set: { sheet = $0 })
        var state = NodeState.needsLogin(URL(string: "https://login.tailscale.com/a/abc123")!)
        Task {
            try? await Task.sleep(for: .milliseconds(300))
            state = .connecting
            try? await Task.sleep(for: .milliseconds(300))
            state = .awaitingApproval
        }
        // The Machines page comes up a moment after the sheet turns to it.
        let machines = Task {
            while true {
                if case .approve? = sheet { break }
                try? await Task.sleep(for: .milliseconds(20))
            }
            try? await Task.sleep(for: .milliseconds(200))
            TailscaleSheet.shown += 1
        }
        await TailscaleSheet.signInLeft(binding, state: { state }, router: router, over: nil, waiting: .seconds(5)).value
        await machines.value
        TailscaleSheet.shown -= 1
        guard case .approve? = sheet else { return XCTFail("the Machines page, once the node reached the approval") }
        XCTAssertEqual(cleared, 0, "the Machines page uses the sign-in")
        // One that never comes up, as when the root shows something else: the sign-in goes.
        sheet = nil
        state = .awaitingApproval
        await TailscaleSheet.signInLeft(binding, state: { state }, router: router, over: nil, waiting: .seconds(5)).value
        XCTAssertEqual(cleared, 1, "no Machines page within a second of the hand-off")
        cleared = 0

        // Never signed in: it goes once the wait is over. One that starts meanwhile keeps the data.
        sheet = nil
        state = .starting
        await TailscaleSheet.signInLeft(binding, state: { state }, router: router, over: nil, waiting: .milliseconds(400)).value
        XCTAssertNil(sheet)
        XCTAssertEqual(cleared, 1)
        sheet = .login(URL(string: "https://login.tailscale.com/a/def456")!)
        TailscaleSheet.shown += 1
        await TailscaleSheet.signInLeft(binding, state: { state }, router: router, over: nil, waiting: .milliseconds(300)).value
        TailscaleSheet.shown -= 1
        XCTAssertEqual(cleared, 1, "the new sign-in, on screen, clears it as it closes")
        // Ready is no approval to wait for.
        sheet = nil
        state = .ready
        await TailscaleSheet.signInLeft(binding, state: { state }, router: router, over: nil, waiting: .seconds(5)).value
        XCTAssertEqual(cleared, 2)
    }

    /// A node restarted mid sign-in (back from an authenticator app, its listener dead) asks
    /// again at a new link, under a new key: the page moves to it, and keeps it through the
    /// states between and after, rather than signing in the node that's gone.
    func testTheSignInPageFollowsTheNodesLatestLink() {
        let first = URL(string: "https://login.tailscale.com/a/abc123")!
        let second = URL(string: "https://login.tailscale.com/a/def456")!
        var state = NodeState.needsLogin(first)
        var page = first
        for event: NodeEvent in [.stop, .start, .backend(state: "NeedsLogin", authURL: nil)] {
            state = NodeMachine.next(state, event)
            page = TailscaleSheet.page(page, state: state)
            XCTAssertEqual(page, first, "\(state)")
        }
        for event: NodeEvent in [.backend(state: "NeedsLogin", authURL: second), .backend(state: "Starting", authURL: nil),
                                 .backend(state: "NeedsMachineAuth", authURL: nil)] {
            state = NodeMachine.next(state, event)
            page = TailscaleSheet.page(page, state: state)
            XCTAssertEqual(page, second, "\(state)")
        }
    }

    /// An app opened over the waiting sign-in (a notification, a link) takes its place: the
    /// sign-in goes, and the app opens rather than the Machines page.
    func testAnAppOpenedOverTheSignInOpensInsteadOfTheMachinesPage() {
        let router = Router()
        router.present(.login(URL(string: "https://login.tailscale.com/a/abc123")!))
        router.sheetAppeared()
        router.open(photos)
        XCTAssertNil(router.sheet)
        TailscaleSheet.signInClosed(&router.sheet, state: .awaitingApproval, router: router, over: nil)
        XCTAssertNil(router.sheet, "the Machines page took the app's place")
        XCTAssertEqual(cleared, 1)
        router.sheetDismissed()
        XCTAssertEqual(router.openApp?.id, photos.id)
    }

    private func safari(in controller: UIViewController) -> SafariController? {
        controller as? SafariController ?? controller.children.lazy.compactMap { self.safari(in: $0) }.first
    }

    private func tailscaleSheet(_ signIn: URL?) -> UIHostingController<some View> {
        var sheet: RootSheet? = signIn.map { .login($0) } ?? .approve
        let binding = Binding<RootSheet?>(get: { sheet }, set: { sheet = $0 })
        return UIHostingController(rootView: TailscaleSheet(signIn: signIn, sheet: binding).environmentObject(Router()))
    }

    /// The sheet itself, not only the steps it calls: each page counts itself as up while on
    /// screen, and the sign-in page closing with no approval to hand on to forgets the sign-in.
    func testTheSignInSheetCountsItselfAndForgetsTheSignInAsItCloses() async throws {
        let root = UIViewController()
        _ = try window(root)
        for signIn in [URL(string: "https://login.tailscale.com/a/abc123")!, nil] {
            let before = cleared
            let sheet = tailscaleSheet(signIn)
            await present(sheet, on: root)
            try await until("up: \(String(describing: signIn))") { TailscaleSheet.shown == 1 && safari(in: sheet) != nil }
            await dismiss(root)
            try await until("gone: \(String(describing: signIn))") { TailscaleSheet.shown == 0 && cleared == before + 1 }
        }
    }

    /// A page's Safari view closed just before the sign-in opens: its clear, still under way,
    /// would take what the sign-in page signs in, so that page and the Machines page show once it's done.
    func testTheSignInPageWaitsForAClearUnderWay() async throws {
        let root = UIViewController()
        _ = try window(root)
        var finish: [@MainActor () -> Void] = []
        SafariData.clearData = { finish.append($0) }
        for signIn in [URL(string: "https://login.tailscale.com/a/abc123")!, nil] {
            SafariData.clear()
            let sheet = tailscaleSheet(signIn)
            await present(sheet, on: root)
            try await Task.sleep(for: .milliseconds(300))
            XCTAssertNil(safari(in: sheet), "shown under the clear: \(String(describing: signIn))")
            var went = 0
            SafariData.whenSettled { went += 1 }
            XCTAssertEqual(went, 0)
            finish.forEach { $0() }
            XCTAssertEqual(went, 1, "\(finish.count) clears")
            finish = []
            try await until("shown once it's done: \(String(describing: signIn))") { safari(in: sheet) != nil }
            await dismiss(root)
            try await until("gone") { TailscaleSheet.shown == 0 }
        }
        finish.forEach { $0() }
    }
}

/// SplitMix64, for random runs that repeat from a fixed seed.
struct SeededGenerator: RandomNumberGenerator {
    var state: UInt64
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}

/// A page's own Safari view opens through one gate (`SafariData`) whatever order the rest comes
/// in: Ovenlight's other Safari views coming and going, clears that finish late or never, the
/// app's cover taken away from under the sign-in, the hand-off to the Machines page, and the
/// node's state.
@MainActor
final class SafariGateTests: XCTestCase {
    private let notes = WebApp(name: "Notes", startURL: URL(string: "https://notes.tail1234.ts.net/")!, discovered: true)
    private let photos = WebApp(name: "Photos", startURL: URL(string: "https://photos.tail1234.ts.net/")!, discovered: true)
    private let signIn = URL(string: "https://login.tailscale.com/a/abc123")!
    /// Counts what happens, so its order can be told.
    private var step = 0
    /// Clears begun and not finished, with the step each began at.
    private var clears: [(began: Int, done: @MainActor () -> Void)] = []
    private var lastClearBegan = -1

    override func setUp() async throws {
        try await super.setUp()
        let (clear, timeout) = (SafariData.clearData, SafariData.timeout)
        SafariData.clearData = { [weak self] done in
            guard let self else { return }
            step += 1
            lastClearBegan = step
            clears.append((step, done))
        }
        SafariData.timeout = .milliseconds(150)
        addTeardownBlock { @MainActor in
            SafariData.clearData = clear
            SafariData.timeout = timeout
        }
        XCTAssertEqual(TailscaleSheet.shown, 0)
        // Whatever an earlier test left, the data starts unclean.
        SafariData.touch()
    }

    /// The verifier's case (a): a notification or link opens another app, which takes the app's
    /// cover away with the sign-in sheet still on it. Nothing sets the cover's sheet back, so
    /// it still reads the sign-in, and no Tailscale sheet is on screen: the sign-in goes.
    func testASignInTakenAwayWithItsAppStillGoes() async {
        let router = Router()
        router.openApp = photos
        var sheet: RootSheet? = .login(signIn)
        let binding = Binding<RootSheet?>(get: { sheet }, set: { sheet = $0 })
        await TailscaleSheet.signInLeft(binding, state: { [signIn] in .needsLogin(signIn) }, router: router, over: notes,
                                        waiting: .milliseconds(300)).value
        XCTAssertEqual(clears.count, 1, "the sign-in's data is cleared")
    }

    /// The verifier's case (b): a page asks for a Safari view while the sign-in that just closed
    /// waits to see if it hands on to the Machines page. It waits, with no clear that would take
    /// the sign-in from the Machines page, and opens once the sign-in's own clear has finished.
    func testAPagesSafariViewAskedForDuringTheSignInsWaitWaitsForAClear() async throws {
        let router = Router()
        var sheet: RootSheet?
        let binding = Binding<RootSheet?>(get: { sheet }, set: { sheet = $0 })
        let closing = TailscaleSheet.signInLeft(binding, state: { .connecting }, router: router, over: nil, waiting: .seconds(1))
        var opened: Bool?
        SafariData.whenClean { opened = $0 }
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertNil(opened, "the page's Safari view opened during the wait")
        XCTAssertTrue(clears.isEmpty, "a clear during the wait would take the sign-in from the Machines page")
        await closing.value
        XCTAssertNil(opened, "the page's Safari view opened before the clear finished")
        XCTAssertEqual(clears.count, 1, "the sign-in went")
        clears.removeFirst().done()
        XCTAssertEqual(opened, true)
    }

    /// Which Safari view is on screen: the sign-in, the Machines page, one of Ovenlight's own
    /// pages (pricing, Terms, Privacy), or the page's.
    private enum Shown { case signIn, machines, other, page }

    /// Random runs from fixed seeds. Wherever a page's Safari view opens, no Safari view of
    /// Ovenlight's came on screen or left it since the last clear that finished began, and no
    /// Tailscale sheet is up. One asked for on clean data opens at once with no clear, the
    /// hand-off keeps the sign-in for the Machines page, and once all is settled a page's
    /// Safari view still opens.
    func testAPagesSafariViewOpensOnlyOnClearedDataThroughAnyOrderOfEvents() async throws {
        for seed: UInt64 in [1, 7, 42, 2026] {
            try await run(seed: seed, events: 80)
        }
    }

    private func run(seed: UInt64, events: Int) async throws {
        var random = SeededGenerator(state: seed)
        clears = []
        SafariData.touch()
        let router = Router()
        router.openApp = notes
        var coverUp = true
        // The app's cover's own sheet, which outlives the cover.
        var sheet: RootSheet?
        let binding = Binding<RootSheet?>(get: { sheet }, set: { sheet = $0 })
        var state = NodeState.needsLogin(signIn)
        var screen: Shown?
        var lastTouch = step
        // The step the latest clear that finished began at.
        var cleanFrom = -1
        var signInShownAt = 0
        var asking = false
        var closings: [Task<Void, Never>] = []

        func touch() {
            step += 1
            lastTouch = step
            SafariData.touch()
        }
        func signInGoes(stale: Bool) {
            screen = nil
            touch()
            TailscaleSheet.shown -= 1
            if !stale { sheet = nil }
            closings.append(TailscaleSheet.signInLeft(binding, state: { state }, router: router, over: notes, waiting: .milliseconds(200)))
        }
        func goes() {
            switch screen {
            case .signIn?: return signInGoes(stale: false)
            case .machines?:
                TailscaleSheet.shown -= 1
                sheet = nil
            default: break
            }
            screen = nil
            touch()
            SafariData.clear()
        }
        func finish(_ index: Int) {
            let clear = clears.remove(at: index)
            cleanFrom = max(cleanFrom, clear.began)
            clear.done()
        }
        func ask() {
            step += 1
            let clean = lastTouch < cleanFrom && TailscaleSheet.shown == 0 && SafariData.holds == 0
            let begun = lastClearBegan
            var answered = false
            asking = true
            SafariData.whenClean { [self] open in
                answered = true
                asking = false
                guard open else { return }
                XCTAssertLessThan(lastTouch, cleanFrom, "a Safari view of Ovenlight's came or went since the last clear that finished began (seed \(seed))")
                XCTAssertEqual(TailscaleSheet.shown, 0, "over a Tailscale sheet (seed \(seed))")
                // Otherwise `present` finds the page covered or gone.
                guard screen == nil, coverUp else { return }
                screen = .page
                touch()
            }
            if clean {
                XCTAssertTrue(answered && screen == .page, "clean data opens at once (seed \(seed))")
                XCTAssertEqual(lastClearBegan, begun, "with no clear (seed \(seed))")
            }
        }

        for _ in 0..<events {
            // SwiftUI puts the Machines page up as soon as the hand-off asks for it.
            if case .approve? = sheet, coverUp, screen == nil {
                XCTAssertLessThan(lastClearBegan, signInShownAt, "the Machines page lost the sign-in (seed \(seed))")
                screen = .machines
                TailscaleSheet.shown += 1
                touch()
                continue
            }
            switch random.next() % 13 {
            case 0 where screen == nil && SafariData.holds == 0:
                screen = .other
                touch()
            case 1 where screen == .other, 1 where screen == .machines, 1 where screen == .page:
                goes()
            case 2 where screen == nil && coverUp && sheet == nil && SafariData.holds == 0:
                screen = .signIn
                sheet = .login(signIn)
                TailscaleSheet.shown += 1
                touch()
                signInShownAt = step
            case 3 where screen == .signIn:
                signInGoes(stale: false)
            case 4 where coverUp:
                // A notification or link opens another app, or a sheet goes over the app: the
                // cover goes, with whatever is on it.
                if random.next() % 2 == 0 { router.open(photos) } else { router.present(.settings) }
                coverUp = false
                switch screen {
                case .signIn?: signInGoes(stale: true)
                case .machines?, .page?:
                    if screen == .machines { TailscaleSheet.shown -= 1 }
                    screen = nil
                    touch()
                    SafariData.clear()
                default: break
                }
            case 5 where !coverUp && SafariData.holds == 0:
                router.sheet = nil
                router.openApp = notes
                sheet = nil
                coverUp = true
            case 6:
                state = [NodeState.needsLogin(signIn), .starting, .connecting, .awaitingApproval, .ready][Int(random.next() % 5)]
                // The sign-in sheet's onChange closes it once the node no longer needs it.
                if screen == .signIn, state.endsSignIn { signInGoes(stale: false) }
            case 7 where !clears.isEmpty:
                finish(Int(random.next() % UInt64(clears.count)))
            case 8 where !clears.isEmpty:
                // One that never finishes.
                clears.remove(at: Int(random.next() % UInt64(clears.count)))
            case 9, 10:
                try await Task.sleep(for: .milliseconds(20 + Int(random.next() % 150)))
            case 11 where screen == nil && coverUp && !asking, 12 where screen == nil && coverUp && !asking:
                ask()
            default: break
            }
        }

        // Everything settles, and then a page's Safari view still opens.
        if screen != nil, screen != .page { goes() }
        for closing in closings { await closing.value }
        if case .approve? = sheet, coverUp {
            screen = .machines
            TailscaleSheet.shown += 1
            touch()
            goes()
        }
        try await Task.sleep(for: .milliseconds(300))
        if screen == .page { goes() }
        if !coverUp {
            router.sheet = nil
            router.openApp = notes
            coverUp = true
        }
        XCTAssertFalse(asking, "an ask was never answered (seed \(seed))")
        XCTAssertEqual(TailscaleSheet.shown, 0)
        ask()
        while screen != .page, !clears.isEmpty { finish(clears.count - 1) }
        XCTAssertEqual(screen, .page, "a page's Safari view opens once its clear finishes (seed \(seed))")
        goes()
    }
}

/// Every web page Ovenlight shows in a Safari view goes through `SafariController`, which
/// forgets a Tailscale sign-in as it goes. This reads the app's and the extension's source, so
/// any other way to a web page fails here until it goes through `SafariController` or is
/// allowed below, with why it isn't a Safari view.
final class SafariPathsTests: XCTestCase {
    private static let ways = try! NSRegularExpression(pattern: [
        #"SFSafariViewController\s*(\(|\.init\b)"#, #"class\s+\w+\s*:\s*SFSafariViewController\b"#, #"ASWebAuthenticationSession"#,
        #"\bSFAuthenticationSession\b"#, #"\bprefersInApp\b"#, #"UIApplication\.shared\.open\b"#, #"\bopenURL\b"#, #"extensionContext\b"#, #"\bLink\s*\("#, #"\]\((https?:|\\\()"#,
    ].joined(separator: "|"))

    /// Each line, as written, under its file's name.
    private static let allowed: [String: String] = [
        "LauncherView.swift: final class SafariController: SFSafariViewController {": "the one Safari view",
        "WebViewPool.swift: if settings, let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }": "Settings",
        "JoinViews.swift: if let settings = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(settings) }": "Settings",
        "PilotLightStore.swift: if let url = URL(string: UIApplication.openNotificationSettingsURLString) { UIApplication.shared.open(url) }": "Settings",
        "AppChrome.swift: if let url = URL(string: UIApplication.openNotificationSettingsURLString) { UIApplication.shared.open(url) }": "Settings",
        "WebViewPool.swift: let answer = pageAnswer(fallback: false) { open in if open { UIApplication.shared.open(url) } }": "another app: http and https go to SafariController",
        "WebViewPool.swift: if isOnTop { UIApplication.shared.open(url) }": "a call: http and https go to SafariController",
        "WebViewPool.swift: UIApplication.shared.open(url, options: [.universalLinksOnly: true]) { opened in answer(opened) }":
            "Claude's own app, by universal link only: where it isn't installed, the page goes to SafariController",
        "Support.swift: @Environment(\\.openURL) private var openURL": "mailto, below",
        "Support.swift: openURL(url)": "a mailto link, for Mail",
        "LauncherView.swift: @Environment(\\.openURL) private var openURL": "Rate Ovenlight, below",
        "LauncherView.swift: Button { openURL(AppLinks.writeReview) } label: {": "the App Store app",
        "SharingView.swift: Text(LocalizedStringKey(\"\\(tagged) [Learn More](\\(AppLinks.tailscalePricing.absoluteString))\"))": "the openURL below",
        "SharingView.swift: .environment(\\.openURL, OpenURLAction { _ in": "shows the page in a SafariView",
        "PilotLightStore.swift: static let policies = \"[Terms of Use](\\(terms.absoluteString)) and [Privacy Policy](\\(AppLinks.privacyPolicy.absoluteString))\"": "the openURL below",
        "PilotLightStore.swift: .environment(\\.openURL, OpenURLAction { url in": "shows the page in a SafariView",
    ]

    func testEveryWebPageInSafariGoesThroughSafariController() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        var found: Set<String> = []
        for folder in ["Ovenlight", "OvenlightNotifications"] {
            let files = try XCTUnwrap(FileManager.default.enumerator(at: root.appendingPathComponent(folder), includingPropertiesForKeys: nil))
            for case let file as URL in files where file.pathExtension == "swift" {
                for line in try String(contentsOf: file, encoding: .utf8).components(separatedBy: .newlines) {
                    let code = line.trimmingCharacters(in: .whitespaces)
                    guard !code.hasPrefix("//"),
                          Self.ways.firstMatch(in: code, range: NSRange(code.startIndex..., in: code)) != nil else { continue }
                    let key = "\(file.lastPathComponent): \(code)"
                    XCTAssertNotNil(Self.allowed[key], "\(key)\nshows a web page some way other than SafariController, which forgets the sign-in")
                    found.insert(key)
                }
            }
        }
        XCTAssertEqual(Set(Self.allowed.keys).subtracting(found), [], "allowed, but no longer in the source")
    }
}

/// Every load into an app's page goes through `WebCoordinator.start`, which a page its renderer
/// ends stopped can't get past (`RendererEnds`). This reads the app's source, so a web view load
/// anywhere else fails here.
final class PageLoadPathsTests: XCTestCase {
    private static let loads = try! NSRegularExpression(
        pattern: #"\b\w*[vV]iews?(\[[^\]]*\])?\??\.(load|loadHTMLString|loadFileURL|loadData|loadSimulatedRequest|reload|reloadFromOrigin|goBack|goForward|go)\("#)

    /// The loads in `start`, and in `loadPage`, which only `start` calls, each line as written.
    private static let allowed: Set<String> = [
        "let navigation = webView.load(request)",
        "case .request(let request): return webView.load(request)",
        "return webView.reload()",
        "case .empty(let page): return webView.loadSimulatedRequest(URLRequest(url: page), response: Self.emptyPage(at: page), responseData: Self.emptyPageData)",
    ]

    func testEveryPageLoadGoesThroughTheGate() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        var found: Set<String> = []
        let files = try XCTUnwrap(FileManager.default.enumerator(at: root.appendingPathComponent("Ovenlight"), includingPropertiesForKeys: nil))
        for case let file as URL in files where file.pathExtension == "swift" {
            for line in try String(contentsOf: file, encoding: .utf8).components(separatedBy: .newlines) {
                let code = line.trimmingCharacters(in: .whitespaces)
                guard !code.hasPrefix("//"), Self.loads.firstMatch(in: code, range: NSRange(code.startIndex..., in: code)) != nil else { continue }
                XCTAssertTrue(file.lastPathComponent == "WebViewPool.swift" && Self.allowed.contains(code),
                              "\(file.lastPathComponent): \(code)\nloads into a page past WebCoordinator.start")
                found.insert(code)
            }
        }
        XCTAssertEqual(Self.allowed.subtracting(found), [], "allowed, but no longer in the source")
    }
}

final class MediaCapturePolicyTests: XCTestCase {
    /// A page the pool drops for a new view (its route changed, its process ended, its node
    /// logged out) stops its microphone and camera as it goes, as on close and lock: WebKit may
    /// keep the old view running.
    @MainActor
    func testReplacingAPageStopsItsCapture() {
        let pool = WebViewPool.shared
        let app = WebApp(name: "Probe", startURL: URL(string: "https://app.tail1.ts.net/")!)
        let (webView, coordinator) = pool.webView(for: app)
        var stopped: [WKWebView] = []
        let saved = pool.stopsCapture
        pool.stopsCapture = { stopped.append($0) }
        defer {
            pool.stopsCapture = saved
            pool.discard(app.id)
        }
        pool.replace(coordinator)
        XCTAssertEqual(stopped.count, 1, "the dropped page's capture runs on")
        XCTAssertTrue(stopped.first === webView)
    }

    /// Locking pauses a page's sound and keeps it from starting any, until the unlock.
    @MainActor
    func testLockingSuspendsAPagesMedia() async throws {
        let config = WKWebViewConfiguration()
        config.mediaTypesRequiringUserActionForPlayback = []
        let view = WKWebView(frame: .zero, configuration: config)
        let loaded = PageLoaded()
        view.navigationDelegate = loaded
        var wav = Data("RIFF".utf8) + withUnsafeBytes(of: UInt32(36 + 16000).littleEndian) { Data($0) } + Data("WAVEfmt ".utf8)
        wav += withUnsafeBytes(of: [UInt32(16), 0x0001_0001, 8000, 8000, 0x0008_0001].map { $0.littleEndian }) { Data($0) }
        wav += Data("data".utf8) + withUnsafeBytes(of: UInt32(16000).littleEndian) { Data($0) } + Data(repeating: 128, count: 16000)
        view.loadHTMLString("<audio id=a loop src=\"data:audio/wav;base64,\(wav.base64EncodedString())\"></audio>",
                            baseURL: URL(string: "https://app.tail1.ts.net/"))
        try await loaded.wait()
        _ = try await view.evaluateJavaScript("document.getElementById('a').play().catch(() => {}); 0")
        let before = await view.requestMediaPlaybackState()
        XCTAssertEqual(before, .playing, "a page's sound plays on its own")
        WebViewPool.setMediaSuspended(true, in: view)
        let locked = await view.requestMediaPlaybackState()
        XCTAssertEqual(locked, .suspended)
        WebViewPool.setMediaSuspended(false, in: view)
        let unlocked = await view.requestMediaPlaybackState()
        XCTAssertNotEqual(unlocked, .playing, "and nothing resumes by itself")
    }

    private let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.tailabc123.ts.net/")!)

    private func decide(_ type: WKMediaCaptureType, in app: WebApp, from origin: String? = "https://Coach.tailabc123.ts.net",
                        locked: Bool = false, onScreen: Bool = true, stopped: Bool = false) -> WKPermissionDecision {
        MediaCapturePolicy.decide(type: type, origin: origin.flatMap(URL.init(string:)), app: app,
                                  ownersHosts: ["coach.tailabc123.ts.net"], locked: locked, onScreen: onScreen,
                                  dialogsStopped: stopped)
    }

    func testOnlyTheOwnersOwnAppsGetTheMicrophone() {
        var shared = app
        shared.membershipID = "m1"
        XCTAssertEqual(decide(.microphone, in: app), .grant)
        XCTAssertEqual(decide(.microphone, in: app, locked: true), .deny, "nothing records under the lock screen")
        XCTAssertEqual(decide(.camera, in: app, locked: true), .deny)
        XCTAssertEqual(decide(.microphone, in: app, onScreen: false), .deny, "nor a page kept in the background")
        XCTAssertEqual(decide(.camera, in: shared, onScreen: false), .deny)
        XCTAssertEqual(decide(.microphone, in: app, stopped: true), .deny, "nor a page whose dialogs the person stopped")
        XCTAssertEqual(decide(.camera, in: app), .prompt)
        XCTAssertEqual(decide(.cameraAndMicrophone, in: app), .prompt)
        XCTAssertEqual(decide(.microphone, in: shared), .prompt, "someone else's app asks")
        XCTAssertEqual(decide(.microphone, in: app, from: "https://evil.example.com"), .prompt, "a frame from elsewhere asks")
        XCTAssertEqual(decide(.microphone, in: app, from: "http://coach.tailabc123.ts.net"), .prompt)
        let site = WebApp(name: "Site", startURL: URL(string: "https://recorder.example.com/")!)
        XCTAssertEqual(decide(.microphone, in: site, from: "https://recorder.example.com"), .prompt,
                       "a site added by address isn't one of the owner's apps")
        let funnel = WebApp(name: "Funnel", startURL: URL(string: "https://recorder.tail0000.ts.net/")!)
        XCTAssertEqual(decide(.microphone, in: funnel, from: "https://recorder.tail0000.ts.net"), .prompt,
                       "nor is someone's public Funnel address")
        let found = WebApp(name: "Found", startURL: URL(string: "https://notes.tailabc123.ts.net/")!, discovered: true)
        XCTAssertEqual(decide(.microphone, in: found, from: "https://notes.tailabc123.ts.net"), .grant, "discovered on the owner's machines")
    }

    /// Another port of the app's computer, such as its node's admin API, isn't the app: it gets
    /// no microphone without asking, and the question, the camera's too, names it. A request
    /// whose origin can't be read gets nothing.
    func testAnotherPortOfTheAppsComputerCantUseTheCamera() {
        XCTAssertEqual(decide(.microphone, in: app, from: "https://coach.tailabc123.ts.net:8443"), .prompt, "no microphone without asking")
        XCTAssertEqual(decide(.camera, in: app, from: "https://coach.tailabc123.ts.net:8443"), .prompt)
        XCTAssertEqual(decide(.microphone, in: app, from: "https://coach.tailabc123.ts.net:443"), .grant, "the app's own, written with its port")
        XCTAssertEqual(MediaCapturePolicy.asker(URL(string: "https://coach.tailabc123.ts.net:8443")!, in: app),
                       "coach.tailabc123.ts.net:8443 in Coach", "its question names it, not the app")
        XCTAssertEqual(MediaCapturePolicy.asker(URL(string: "https://coach.tailabc123.ts.net:443")!, in: app), "Coach")
        XCTAssertEqual(decide(.microphone, in: app, from: nil), .deny, "a request whose origin can't be read gets nothing")
        XCTAssertEqual(decide(.camera, in: app, from: nil), .deny)
    }

    /// A frame whose origin can't be read (a `data:` page, a sandboxed frame) is named as a
    /// frame of the app, never as the app: its dialogs and its camera question go through the
    /// same rule.
    func testAFrameWithNoReadableOriginIsNamedAsAFrameOfTheApp() {
        XCTAssertEqual(MediaCapturePolicy.asker(nil, in: app), "A frame in Coach")
        XCTAssertEqual(MediaCapturePolicy.asker(URL(string: "https://coach.tailabc123.ts.net")!, in: app), "Coach", "the app's own frame is the app")
        XCTAssertEqual(MediaCapturePolicy.asker(URL(string: "https://ads.example.com")!, in: app), "ads.example.com in Coach")
    }

    /// A camera or microphone refused in Settings would fail the page's request without a
    /// word: Ovenlight names the ones to allow, both when a request needs both.
    func testARefusedCameraOrMicrophoneSaysWhereToAllowIt() {
        func refused(_ type: WKMediaCaptureType, _ denied: Set<AVMediaType>) -> String? {
            MediaCapturePolicy.refusedDevice(for: type) { denied.contains($0) ? .denied : .notDetermined }
        }
        XCTAssertEqual(refused(.microphone, [.audio]), "Microphone")
        XCTAssertEqual(refused(.camera, [.video, .audio]), "Camera")
        XCTAssertEqual(refused(.cameraAndMicrophone, [.audio]), "Microphone")
        XCTAssertEqual(refused(.cameraAndMicrophone, [.video]), "Camera")
        XCTAssertEqual(refused(.cameraAndMicrophone, [.video, .audio]), "Camera and Microphone", "allowing the camera alone would still fail")
        XCTAssertNil(refused(.microphone, [.video]), "the camera isn't asked for")
        XCTAssertNil(refused(.cameraAndMicrophone, []), "iOS still asks")
    }
}

final class DownloadPolicyTests: XCTestCase {
    private let host = "coach.tailabc123.ts.net"

    private func allows(_ text: String, from source: String? = "https://Coach.tailabc123.ts.net") -> Bool {
        DownloadPolicy.allows(url: URL(string: text)!, from: source.flatMap(URL.init(string:)), appURL: URL(string: "https://\(host)/")!)
    }

    func testOnlyTheAppsOwnFilesDownload() {
        XCTAssertTrue(allows("https://coach.tailabc123.ts.net/export.csv"))
        XCTAssertTrue(allows("https://coach.tailabc123.ts.net/export.csv", from: nil), "a response names no frame")
        XCTAssertTrue(allows("blob:https://coach.tailabc123.ts.net/6c1f0b2e-1d2a-4c8e-9a51-0b7a3e5d9f10"))
        XCTAssertTrue(allows("data:text/csv,a,b"))
        XCTAssertFalse(allows("data:text/csv,a,b", from: nil), "a data URL is the app's only when its page started it")
        XCTAssertFalse(allows("https://cdn.example.com/export.csv"))
        XCTAssertFalse(allows("blob:https://widget.example.com/6c1f0b2e-1d2a-4c8e-9a51-0b7a3e5d9f10"))
        XCTAssertFalse(allows("https://coach.tailabc123.ts.net/export.csv", from: "https://widget.example.com"),
                       "a frame of another site starts nothing")
        XCTAssertFalse(allows("javascript:void(0)"))
    }

    /// Another port or scheme of the app's computer, such as its node's admin API, downloads nothing.
    func testAnotherPortOfTheAppsComputerDownloadsNothing() {
        XCTAssertTrue(allows("https://Coach.tailabc123.ts.net:443/export.csv", from: nil))
        XCTAssertFalse(allows("https://coach.tailabc123.ts.net:8443/api/apps", from: nil))
        XCTAssertFalse(allows("http://coach.tailabc123.ts.net/export.csv", from: nil))
        XCTAssertFalse(allows("blob:https://coach.tailabc123.ts.net:8443/6c1f0b2e-1d2a-4c8e-9a51-0b7a3e5d9f10"))
        XCTAssertFalse(allows("https://coach.tailabc123.ts.net/export.csv", from: "https://coach.tailabc123.ts.net:8443"),
                       "nor starts one of the app's")
    }

    func testOnlySoManyFilesWaitForTheSheet() {
        XCTAssertTrue(DownloadPolicy.hasRoom(underWay: 0, waiting: 0))
        XCTAssertTrue(DownloadPolicy.hasRoom(underWay: 2, waiting: 7))
        XCTAssertFalse(DownloadPolicy.hasRoom(underWay: 3, waiting: 0), "three under way at most")
        XCTAssertFalse(DownloadPolicy.hasRoom(underWay: 1, waiting: 9), "ten for the sheet at most")
    }

    /// A download holds its place under the cap from the moment it's agreed to: until WebKit
    /// makes it a download, or for half a minute if the page's next navigation took it back.
    func testATakenBackDownloadHoldsItsPlaceForHalfAMinute() {
        var now = ContinuousClock.now
        var agreed = AgreedDownloads(now: { now })
        agreed.agree()
        agreed.agree()
        XCTAssertEqual(agreed.count, 2)
        agreed.became()
        XCTAssertEqual(agreed.count, 1, "a download counts under way itself")
        now += .seconds(29)
        agreed.agree()
        XCTAssertEqual(agreed.count, 2)
        now += .seconds(1)
        XCTAssertEqual(agreed.count, 1, "the one never made goes after 30 seconds")
        agreed.became()
        XCTAssertEqual(agreed.count, 0, "a download made gives back a place still held")
        agreed.became()
        agreed.agree()
        XCTAssertEqual(agreed.count, 1, "a download made with none agreed takes no place away")
    }

    func testAttachmentsAndFilesWebKitCantShowDownload() {
        func action(_ status: Int?, _ disposition: String?, canShow: Bool = true) -> DownloadPolicy.ResponseAction {
            DownloadPolicy.action(status: status, disposition: disposition, canShow: canShow)
        }
        XCTAssertEqual(action(200, "attachment; filename=\"export.csv\""), .download)
        XCTAssertEqual(action(200, " Attachment"), .download)
        XCTAssertEqual(action(200, "attachment ; filename=export.csv"), .download, "space before the semicolon")
        XCTAssertEqual(action(200, "ATTACHMENT;filename=export.csv"), .download)
        XCTAssertEqual(action(200, nil, canShow: false), .download, "a zip, say")
        XCTAssertEqual(action(nil, nil, canShow: false), .download, "a blob WebKit can't show")
        XCTAssertEqual(action(200, "inline; filename=\"report.pdf\""), .show)
        XCTAssertEqual(action(200, "attachments-are-not-this"), .show)
        XCTAssertEqual(action(200, nil), .show)
        XCTAssertEqual(action(200, ""), .show)
        // No body, and no Content-Type, which WebKit takes as application/octet-stream.
        XCTAssertEqual(action(204, nil, canShow: false), .show, "WebKit stays on the page itself")
        XCTAssertEqual(action(205, nil, canShow: false), .show)
        XCTAssertEqual(action(204, "attachment; filename=export.csv"), .show)
        XCTAssertEqual(action(304, "attachment; filename=export.csv", canShow: false), .show)
        XCTAssertEqual(action(404, nil, canShow: false), .show, "an error page isn't a file")
        XCTAssertEqual(action(500, nil, canShow: false), .show)
    }

    func testFileNamesAreSafeToWrite() {
        XCTAssertEqual(DownloadPolicy.fileName("export.csv"), "export.csv")
        XCTAssertEqual(DownloadPolicy.fileName("../../Library/apps.json"), "-..-Library-apps.json")
        XCTAssertEqual(DownloadPolicy.fileName(".hidden"), "hidden")
        XCTAssertEqual(DownloadPolicy.fileName("a:b\\c\u{0}d.txt"), "a-b-c-d.txt")
        XCTAssertEqual(DownloadPolicy.fileName(" .. "), "Download")
        XCTAssertEqual(DownloadPolicy.fileName("Notes ✏️ May.md"), "Notes ✏️ May.md")
    }

    /// A page's name of any length is cut in time linear in its length, at the same place as
    /// before: whole characters, the extension kept. Cut a character a pass, a name of 100,000
    /// letters held the main actor for over a minute.
    func testALongNameIsCutWithoutStalling() {
        func letters(_ count: Int) -> String { String(repeating: "a", count: count) }
        XCTAssertEqual(DownloadPolicy.fileName(String(repeating: "é", count: 300) + ".csv"), String(repeating: "é", count: 98) + ".csv")
        XCTAssertEqual(DownloadPolicy.fileName(letters(184) + "🇬🇧🇬🇧.txt"), letters(184) + "🇬🇧.txt")
        XCTAssertEqual(DownloadPolicy.fileName(letters(190) + "🇬🇧.txt"), letters(190) + ".txt")
        let start = ContinuousClock.now
        XCTAssertEqual(DownloadPolicy.fileName(letters(100_000) + ".txt"), letters(196) + ".txt")
        XCTAssertLessThan(ContinuousClock.now - start, .seconds(2))
    }

    func testAFailedDownloadIsNamedOnlyByARealFileName() {
        func notice(_ url: String) -> String { DownloadPolicy.failedNotice(DownloadPolicy.name(in: URL(string: url))) }
        XCTAssertEqual(notice("https://coach.example.com/exports/report.pdf"), "Couldn’t download report.pdf")
        XCTAssertEqual(notice("https://coach.example.com/"), "Couldn’t download the file", "no path")
        XCTAssertEqual(notice("https://coach.example.com"), "Couldn’t download the file")
        XCTAssertEqual(notice("blob:https://coach.example.com/6f1c2b3a-0d4e-4f5a-9b8c-7d6e5f4a3b2c"), "Couldn’t download the file")
        XCTAssertEqual(notice("data:text/csv;base64,YSxi"), "Couldn’t download the file")
    }

    /// The share sheet closes once, a turn after it leaves the screen or is let go, kept
    /// until then, and hands over what waited and whether it ever showed.
    @MainActor
    func testTheShareSheetClosesOnce() async throws {
        var log: [String: [String]] = [:]
        func sheet(_ name: String, appear: Bool) -> ShareSheet {
            let sheet = ShareSheet(activityItems: [], applicationActivities: nil)
            sheet.waiting = [{ log[name, default: []].append("waited") }]
            sheet.closed = { shown, waiting in
                log[name, default: []].append(shown ? "closed" : "unseen")
                waiting.forEach { $0() }
            }
            if appear { sheet.viewDidAppear(false) }
            return sheet
        }
        weak var kept: ShareSheet?
        do {
            let dismissed = sheet("dismissed", appear: true)
            XCTAssertTrue(dismissed.isOffScreen)
            (0..<2).forEach { _ in dismissed.viewDidDisappear(false) }
            sheet("unseen", appear: false).viewDidDisappear(false)
            XCTAssertEqual(log, [:], "not from inside viewDidDisappear")
            kept = dismissed
        }
        XCTAssertNotNil(kept, "kept until it has closed")
        _ = sheet("covered", appear: true)
        _ = sheet("refused", appear: false)
        for _ in 0..<100 where log.values.joined().count < 8 { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(log, ["dismissed": ["closed", "waited"], "unseen": ["unseen", "waited"],
                             "covered": ["closed", "waited"], "refused": ["unseen", "waited"]])
    }

    /// Only a sheet that showed takes its files off the waiting list; either way it unregisters,
    /// and its page marks the close in its run of dialogs before anything else shows, its next
    /// sheet included.
    @MainActor
    func testOnlyAShownSheetTakesItsFiles() async throws {
        let id = UUID(), shared = URL(fileURLWithPath: "/a"), later = URL(fileURLWithPath: "/b")
        WebViewPool.shared.waitingDownloads[id] = [shared, later]
        defer { WebViewPool.shared.waitingDownloads[id] = nil }
        var log: [String] = []
        _ = WebCoordinator.makeSheet(sharing: [shared], of: id) { log.append("refused closed") }
        let sheet = WebCoordinator.makeSheet(sharing: [shared], of: id) { log.append("closed") }
        sheet.waiting = [{ log.append("waited") }]
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(WebViewPool.shared.waitingDownloads[id], [shared, later], "refused")
        XCTAssertTrue(WebCoordinator.sheet === sheet)
        sheet.viewDidAppear(false)
        sheet.viewDidDisappear(false)
        for _ in 0..<100 where WebCoordinator.sheet != nil { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertNil(WebCoordinator.sheet)
        XCTAssertEqual(WebViewPool.shared.waitingDownloads[id], [later])
        XCTAssertEqual(log, ["refused closed", "closed", "waited"])
    }
}

final class UserAgentTests: XCTestCase {
    func testEndsWithOvenlightAndItsVersion() {
        XCTAssertEqual(WebViewPool.userAgentName(after: "Mobile/15E148", version: "1.2"), "Mobile/15E148 OvenlightClaude/1 Ovenlight/1.2")
        XCTAssertEqual(WebViewPool.userAgentName(after: nil, version: "1.2"), "OvenlightClaude/1 Ovenlight/1.2")
    }

    /// A page offers Claude's links only to an app that opens them in Claude's own app.
    func testTheUserAgentCarriesTheClaudeHandOff() {
        let words = WebViewPool.userAgentName(after: "Mobile/15E148", version: "1.2").split(separator: " ")
        XCTAssertTrue(words.contains("OvenlightClaude/1"), words.joined(separator: " "))
    }

    /// What a page sees, as Ovenlight's views are configured.
    @MainActor
    func testPagesStillSeeMobileSafari() async throws {
        let config = WKWebViewConfiguration()
        WebViewPool.configure(config)
        let view = WKWebView(frame: .zero, configuration: config)
        view.loadHTMLString("<p>hi</p>", baseURL: nil)
        let result = try await view.evaluateJavaScript("navigator.userAgent")
        let agent = try XCTUnwrap(result as? String)
        let version = try XCTUnwrap(Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String)
        XCTAssertTrue(agent.hasPrefix("Mozilla/5.0 (iPhone;"), agent)
        let ending = #" Mobile/\S+ OvenlightClaude/1 Ovenlight/"# + NSRegularExpression.escapedPattern(for: version) + "$"
        XCTAssertNotNil(agent.range(of: ending, options: .regularExpression), agent)
    }
}

final class ViewConfigurationTests: XCTestCase {
    /// An app's page isn't checked against WebKit's fraudulent-website list.
    @MainActor
    func testNoFraudulentWebsiteCheck() {
        let config = WKWebViewConfiguration()
        XCTAssertTrue(config.preferences.isFraudulentWebsiteWarningEnabled, "WebKit's default")
        WebViewPool.configure(config)
        XCTAssertFalse(config.preferences.isFraudulentWebsiteWarningEnabled)
    }
}

final class NoDirectConnectionsTests: XCTestCase {
    /// As Ovenlight's views are configured: no WebRTC in the page, in a fresh about:blank
    /// frame (the usual way back to an interface a page took away), or in a srcdoc frame,
    /// and page script can't put it back.
    @MainActor
    func testPagesAndTheirFramesHaveNoWebRTC() async throws {
        let names = ["RTCPeerConnection", "RTCDataChannel", "RTCSessionDescription", "RTCIceCandidate", "webkitRTCPeerConnection"]
        try await assertGone(names, pattern: "RTC")
    }

    /// The same for WebTransport.
    @MainActor
    func testPagesAndTheirFramesHaveNoWebTransport() async throws {
        try await assertGone(["WebTransport", "WebTransportError"], pattern: "WebTransport")
    }

    /// `names` in each frame, then the first of them after page script tries to put it back,
    /// then every window property matching `pattern` that's still there. A secure page, since
    /// WebKit offers WebTransport only to one.
    @MainActor
    private func assertGone(_ names: [String], pattern: String) async throws {
        let gone = names.map { _ in "undefined" }.joined(separator: ",")
        let seen = try await types(of: names, puttingBack: names[0], pattern: pattern)
        XCTAssertEqual(seen, [gone, gone, gone, gone, "undefined", ""])
    }

    @MainActor
    private func types(of names: [String], puttingBack name: String? = nil, pattern: String = "^$") async throws -> [String] {
        let config = WKWebViewConfiguration()
        WebViewPool.configure(config)
        let view = WKWebView(frame: .zero, configuration: config)
        view.loadSimulatedRequest(URLRequest(url: URL(string: "https://example.com/")!),
                                  responseHTML: "<iframe id=doc srcdoc='<p>hi</p>'></iframe>")
        for _ in 0..<50 where try await view.evaluateJavaScript("document.readyState == 'complete' && !!document.getElementById('doc')") as? Bool != true {
            try await Task.sleep(for: .milliseconds(100))
        }
        let result = try await view.callAsyncJavaScript("""
            const blank = document.body.appendChild(document.createElement("iframe")).contentWindow;
            const frames = [window, blank, window[window.length - 1], document.getElementById("doc").contentWindow];
            const seen = frames.map(w => names.map(n => typeof w[n]).join());
            if (name) {
                delete window[name];
                try { window[name] = Object; } catch {}
                try { Object.defineProperty(window, name, { value: Object }); } catch {}
                seen.push(typeof window[name]);
                seen.push(Object.getOwnPropertyNames(window).filter(n => new RegExp(pattern).test(n) && window[n] !== undefined).join());
            }
            return seen;
            """, arguments: ["names": names, "name": name ?? NSNull(), "pattern": pattern], contentWorld: .page)
        return try XCTUnwrap(result as? [String])
    }
}

final class CoverTests: XCTestCase {
    /// The viewport is read where the page can't answer for it: one that replaces what the
    /// script calls changes nothing.
    @MainActor
    func testAPageCantAnswerForItsViewport() async throws {
        let replaced = "<script>RegExp.prototype.test = () => 'x'.repeat(1e6); Array.prototype.pop = () => ({ content: 'viewport-fit=cover' });</script>"
        for (head, cover) in [("<meta name=viewport content='width=device-width, viewport-fit=cover'>", true),
                              ("<meta name=viewport content='width=device-width'>", false)] {
            let view = WKWebView(frame: .zero, configuration: WKWebViewConfiguration())
            view.loadHTMLString(head + replaced + "<p>hi</p>", baseURL: URL(string: "https://example.com/"))
            for _ in 0..<50 where try await view.evaluateJavaScript("document.readyState == 'complete'") as? Bool != true {
                try await Task.sleep(for: .milliseconds(100))
            }
            let read = await withCheckedContinuation { done in WebCoordinator.readCover(of: view) { done.resume(returning: $0) } }
            XCTAssertEqual(read, cover, head)
        }
    }
}

/// The open app's pull back to the launcher (`PullsDown`).
@MainActor
final class PullsDownTests: XCTestCase {
    private func makeWindow() throws -> UIWindow {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        addTeardownBlock { @MainActor in window.isHidden = true }
        return window
    }

    /// What can start the cover's pull from a touch on a view: a recognizer on a view that
    /// holds it, short of the window, but not a long press, the pull's own or SwiftUI's.
    func testOnlyAnAncestorsRecognizersMayPull() throws {
        let window = try makeWindow()
        let outer = UIView(), view = UIView(), inner = UIView()
        window.addSubview(outer)
        outer.addSubview(view)
        view.addSubview(inner)
        func mayPull(_ recognizer: UIGestureRecognizer, on holder: UIView) -> Bool {
            holder.addGestureRecognizer(recognizer)
            return PullsDown.mayPull(recognizer, over: view)
        }
        XCTAssertTrue(mayPull(UIPanGestureRecognizer(), on: outer), "a pan on a view that holds it")
        XCTAssertFalse(mayPull(UILongPressGestureRecognizer(), on: outer), "a long press holds still")
        XCTAssertFalse(mayPull(UIPanGestureRecognizer(), on: window), "the window's")
        XCTAssertFalse(mayPull(UIPanGestureRecognizer(), on: inner), "one inside it")
        XCTAssertFalse(mayPull(PullsDown.Downward.Recognizer(), on: outer), "the pull's own")

        // The recognizers SwiftUI adds for a view's .onTapGesture.
        let host = UIHostingController(rootView: Color.white.frame(width: 100, height: 100).onTapGesture {})
        window.rootViewController = host
        window.isHidden = false
        host.view.layoutIfNeeded()
        func recognizers(in view: UIView) -> [UIGestureRecognizer] {
            (view.gestureRecognizers ?? []) + view.subviews.flatMap(recognizers)
        }
        let swiftUI = recognizers(in: host.view).filter {
            Bundle(for: type(of: $0)) == Bundle(for: UIHostingController<EmptyView>.self) && !($0.view is UIWindow)
        }
        XCTAssertFalse(swiftUI.isEmpty, "SwiftUI added no recognizer")
        for recognizer in swiftUI {
            let probe = UIView()
            recognizer.view?.addSubview(probe)
            XCTAssertFalse(PullsDown.mayPull(recognizer, over: probe), "\(type(of: recognizer))")
        }
    }

    /// The app follows the finger only on iOS 26 and later, with Reduce Motion off.
    func testGoingBackFadesBeforeIOS26OrWithReduceMotion() {
        XCTAssertTrue(PullsDown.fades(reduceMotion: true))
        if #available(iOS 26, *) {
            XCTAssertFalse(PullsDown.fades(reduceMotion: false))
        } else {
            XCTAssertTrue(PullsDown.fades(reduceMotion: false))
        }
    }

    /// Where going back fades, the cover's pulls are off, and the gate stays off the window.
    func testTheGateSitsOnTheWindowOnlyWhileTheCoversPullsAreOn() throws {
        let window = try makeWindow()
        let holder = WebViewObserver.GateHolder()
        func gated() -> Bool { window.gestureRecognizers?.contains { $0 is PullsDown.Gate } == true }
        window.addSubview(holder)
        XCTAssertFalse(gated())
        holder.gates = true
        XCTAssertTrue(gated())
        holder.gates = false
        XCTAssertFalse(gated())
        holder.gates = true
        holder.removeFromSuperview()
        XCTAssertFalse(gated(), "the gate leaves with its view")
    }
}

/// The safe areas as the simulators report them: the iPhone Duo's status bar runs down its
/// trailing side, on the cover and open alike, and an iPhone's is above it upright and hidden
/// on its side.
final class StatusBarSideTests: XCTestCase {
    private let duo = EdgeInsets(top: 0, leading: 0, bottom: 34, trailing: 84)
    private let iPhone = EdgeInsets(top: 62, leading: 0, bottom: 34, trailing: 0)
    private let iPhoneOnItsSide = EdgeInsets(top: 0, leading: 62, bottom: 20, trailing: 62)

    func testOnlyABarDownOneSideHasAnEdge() {
        XCTAssertEqual(duo.statusBarEdge, .trailing)
        XCTAssertEqual(EdgeInsets(top: 0, leading: 84, bottom: 34, trailing: 0).statusBarEdge, .leading)
        XCTAssertNil(iPhone.statusBarEdge)
        XCTAssertNil(iPhoneOnItsSide.statusBarEdge)
    }

    /// The sizes are the safe areas' on the iPhone 17 and the Duo.
    func testOnlyAnIPhoneOnItsSideIsOnItsSide() {
        XCTAssertTrue(onItsSide(CGSize(width: 750, height: 382), iPhoneOnItsSide))
        XCTAssertFalse(onItsSide(CGSize(width: 402, height: 778), iPhone), "upright")
        XCTAssertFalse(onItsSide(CGSize(width: 382, height: 644), duo), "the Duo's cover")
        XCTAssertFalse(onItsSide(CGSize(width: 867, height: 635), duo), "the Duo open")
    }

    /// Beside a bar down one side the light leaves from the middle of the rest of the width and
    /// stops at the bar's inner edge. On the open Duo it spreads past both edges and fades over its
    /// last 100 pt. On the narrower cover, upright or on its side, it lands 25 pt inside the content
    /// on both sides, with a 1 pt cut at the bar. With no such bar it spreads from the whole width,
    /// as it always has, and nothing fades.
    func testTheLightStopsAtABarDownOneSide() {
        func check(_ across: CGFloat, _ sideBar: EdgeInsets?, origin: CGFloat, corners: [CGFloat], fades: [[CGFloat]],
                   _ name: String) {
            let spread = LightSpread(across: across, sideBar: sideBar)
            XCTAssertEqual(spread.origin, origin, accuracy: 1e-9, name)
            XCTAssertEqual(spread.corners.left, corners[0], accuracy: 1e-9, name)
            XCTAssertEqual(spread.corners.right, corners[1], accuracy: 1e-9, name)
            XCTAssertEqual(spread.fades.map { [$0.from, $0.to] }, fades, name)
        }
        check(951, duo, origin: 433.5, corners: [-190.74, 1057.74], fades: [[767, 867]], "the Duo open")
        check(951, onTheLeft, origin: 517.5, corners: [-106.74, 1141.74], fades: [[184, 84]], "open, a bar on the left")
        check(466, duo, origin: 191, corners: [25, 357], fades: [[381, 382]], "the Duo's cover")
        check(466, onTheLeft, origin: 275, corners: [109, 441], fades: [[85, 84]], "the cover, a bar on the left")
        check(678, sidewaysRight, origin: 297, corners: [25, 569], fades: [[593, 594]], "the cover on its side")
        check(678, sidewaysLeft, origin: 381, corners: [109, 653], fades: [[85, 84]], "the cover on its side, the bar on the left")
        // Today's arithmetic, to the bit.
        let width: CGFloat = 402
        let plain = LightSpread(across: width, sideBar: nil)
        XCTAssertEqual(plain.origin, width / 2)
        XCTAssertEqual(plain.corners.left, -(width * 0.22))
        XCTAssertEqual(plain.corners.right, width + width * 0.22)
        XCTAssertTrue(plain.fades.isEmpty)
    }

    private let onTheLeft = EdgeInsets(top: 0, leading: 84, bottom: 34, trailing: 0)
    /// The cover on its side, 678 x 466, with the bar on either side.
    private let sidewaysRight = EdgeInsets(top: 0, leading: 0, bottom: 21, trailing: 84)
    private let sidewaysLeft = EdgeInsets(top: 0, leading: 84, bottom: 21, trailing: 0)

    /// The light's alpha as `LampLight` draws it at full level on `screen`, at 1 px a point, read
    /// at (x, y) from the screen's top left corner.
    @MainActor
    private func drawnLight(on screen: CGSize, sideBar: EdgeInsets, _ scheme: ColorScheme) throws -> (Int, Int) -> Int {
        let side = max(screen.width, screen.height)
        let renderer = ImageRenderer(content: LightCone(level: 1, visible: screen, raised: false, sideBar: sideBar)
            .frame(width: side, height: side)
            .environment(\.colorScheme, scheme))
        renderer.scale = 1
        let image = try XCTUnwrap(renderer.cgImage)
        let width = image.width, height = image.height
        XCTAssertEqual([width, height], [Int(side), Int(side)])
        let drawn = try XCTUnwrap(CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: width * 4,
                                            space: CGColorSpaceCreateDeviceRGB(),
                                            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
        drawn.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        let pixels = try XCTUnwrap(drawn.data).assumingMemoryBound(to: UInt8.self)
        let alphas = (0..<width * height).map { pixels[$0 * 4 + 3] }
        return { x, y in Int(alphas[y * width + x]) }
    }

    /// Drawn at full level on the Duo's cover, the light is gone past the bar's inner edge and
    /// still there across the content, in Dark and in Light.
    @MainActor
    func testTheDrawnLightIsGonePastTheBar() throws {
        let screen = CGSize(width: 466, height: 678)
        for scheme in [ColorScheme.dark, .light] {
            let alpha = try drawnLight(on: screen, sideBar: duo, scheme)
            let pastTheBar = (382..<678).flatMap { x in (0..<678).map { alpha(x, $0) } }.max()
            XCTAssertEqual(pastTheBar, 0, "\(scheme)")
            XCTAssertGreaterThan(alpha(191, 300), 40, "\(scheme): under the light's middle")
            XCTAssertGreaterThan(alpha(250, 300), 20, "\(scheme): toward the bar")
        }
    }

    /// On the Duo's cover, upright and on its side, the drawn light is the same on both sides of
    /// the content's middle, in Dark and in Light. At 1 px a point the pixel at x mirrors the one
    /// at lo + hi - 1 - x. The 8 levels leave room for the pixel grid and the cut at the bar, and
    /// a light that fades on the bar side only is far outside them.
    @MainActor
    func testTheCoversLightIsEvenAboutTheContentsMiddle() throws {
        let upright = CGSize(width: 466, height: 678), sideways = CGSize(width: 678, height: 466)
        for (screen, sideBar, name) in [(upright, duo, "upright"), (sideways, sidewaysRight, "on its side"),
                                        (sideways, sidewaysLeft, "on its side, the bar on the left")] {
            let lo = Int(sideBar.leading), hi = Int(screen.width - sideBar.trailing)
            for scheme in [ColorScheme.dark, .light] {
                let alpha = try drawnLight(on: screen, sideBar: sideBar, scheme)
                var worst = (difference: 0, x: 0, y: 0)
                for y in 0..<Int(screen.height) {
                    for x in lo..<(lo + hi) / 2 {
                        let difference = abs(alpha(x, y) - alpha(lo + hi - 1 - x, y))
                        if difference > worst.difference { worst = (difference, x, y) }
                    }
                }
                XCTAssertLessThanOrEqual(worst.difference, 8, "\(name), \(scheme): \(worst.difference) apart at x \(worst.x), y \(worst.y)")
            }
        }
    }

    /// The band under the status bar: none under an island, the handle's height where the bar
    /// has no room for it, and beside a bar down one side the top the bar keeps as well, with
    /// the handle 16 below that, clear of the system's pull from the top edge.
    func testTheBandHoldsTheHandleOnlyWhereTheStatusBarLeavesNoRoom() {
        XCTAssertEqual(AppChrome.bandBelowSafeArea(iPhone, isCopy: false, voiceOver: false), 0, "a live page, whatever its calls' tag says")
        XCTAssertEqual(AppChrome.bandBelowSafeArea(iPhone, isCopy: true, voiceOver: false), 20, "a copy's tag, from the moment the copy opens")
        XCTAssertEqual(AppChrome.bandBelowSafeArea(EdgeInsets(top: 20, leading: 0, bottom: 0, trailing: 0), isCopy: false, voiceOver: false), 20,
                       "a Home button's status bar")
        XCTAssertEqual(AppChrome.bandBelowSafeArea(iPhoneOnItsSide, isCopy: false, voiceOver: false), 20)
        XCTAssertEqual(AppChrome.bandBelowSafeArea(duo, isCopy: false, voiceOver: false), 56)
        XCTAssertEqual(AppChrome.bandBelowSafeArea(duo, isCopy: true, voiceOver: false), 56)
        // The handle fills the band's foot, so its touches start 36 from the top.
        XCTAssertEqual(AppChrome.bandBelowSafeArea(duo, isCopy: false, voiceOver: false) - AppChrome.handleHeight,
                       AppChrome.statusBarTaps + 16)
        XCTAssertEqual(AppChrome.bandBelowSafeArea(iPhone, isCopy: false, voiceOver: true), 20, "VoiceOver's pill is always out over the page's top")
        XCTAssertEqual(AppChrome.bandBelowSafeArea(duo, isCopy: false, voiceOver: true), 56)
    }
}

final class WordmarkLookTests: XCTestCase {
    /// The lock screen's name takes its rest look at the resting level and its lit look at 1,
    /// holds past both, and runs straight between, as on Android.
    func testTheNamesLookFollowsTheLampsLevel() {
        func values(_ look: WordmarkLook) -> [Double] {
            [look.top, look.bottom, look.shadow].flatMap { [$0.x, $0.y, $0.z] } + [look.shadowOpacity, look.blur, look.drop]
        }
        for (dark, looks) in [(true, WordmarkLook.dark), (false, WordmarkLook.light)] {
            XCTAssertEqual(WordmarkLook.at(level: 0.35, dark: dark), looks.rest)
            XCTAssertEqual(WordmarkLook.at(level: 1, dark: dark), looks.lit)
            XCTAssertEqual(WordmarkLook.at(level: 0, dark: dark), looks.rest, "held below rest")
            XCTAssertEqual(WordmarkLook.at(level: 1.5, dark: dark), looks.lit, "held above lit")
            let middle = values(WordmarkLook.at(level: 0.675, dark: dark))
            for (value, (rest, lit)) in zip(middle, zip(values(looks.rest), values(looks.lit))) {
                XCTAssertEqual(value, (rest + lit) / 2, accuracy: 1e-9, "halfway, dark \(dark)")
            }
        }
    }

    /// Under the contrast setting the name is flat in white or black, Dark's black shadow runs
    /// from 35% at rest to full when lit, and Light has none.
    func testTheNamesContrastLookIsFlat() {
        for (level, opacity) in [(0.35, 0.35), (0.675, 0.675), (1, 1)] {
            let dark = WordmarkLook.at(level: level, dark: true, contrast: true)
            XCTAssertEqual(dark, WordmarkLook(top: SIMD3(repeating: 1), bottom: SIMD3(repeating: 1), shadow: .zero,
                                              shadowOpacity: dark.shadowOpacity, blur: 5, drop: 2, flat: true))
            XCTAssertEqual(dark.shadowOpacity, opacity, accuracy: 1e-9, "at level \(level)")
            XCTAssertEqual(WordmarkLook.at(level: level, dark: false, contrast: true),
                           WordmarkLook(top: .zero, bottom: .zero, shadow: .zero, shadowOpacity: 0, blur: 5, drop: 2, flat: true))
        }
    }

    /// On its side the name and "Locked" sit above the Face ID box, whose top is 123.5 on the
    /// 874 pt phone and 110 on the 812, at the default text size and at accessibility 1, where
    /// the name is 44 x 44 / 34 by its style and "Locked" 25. On a short screen only the name fits:
    /// "Locked" stays while the name keeps 30 pt, from a box top of about 94.7 at the default size.
    func testOnItsSideTheNameSitsAboveTheFaceIDBox() {
        let largest = 44.0 * 44 / 34
        for (boxTop, name, locked, size, nameTop) in [(123.5, 44.0, 15.0, 44.0, 4.8), (110, 44, 15, 44, -1.9),
                                                      (123.5, largest, 25, 47.9, -3.6), (110, largest, 25, 35.3, 1.5)] {
            let block = LockBlockOnItsSide(boxTop: boxTop, nameByStyle: name, locked: locked)
            XCTAssertTrue(block.showsLocked)
            XCTAssertEqual(block.nameSize, size, accuracy: 0.06, "box top \(boxTop), \"Locked\" \(locked)")
            XCTAssertEqual(block.nameTop, nameTop, accuracy: 0.06, "box top \(boxTop), \"Locked\" \(locked)")
        }
        let justOver = LockBlockOnItsSide(boxTop: 94.8, nameByStyle: 44, locked: 15)
        XCTAssertTrue(justOver.showsLocked)
        XCTAssertEqual(justOver.nameSize, 30.1, accuracy: 0.06)
        let justUnder = LockBlockOnItsSide(boxTop: 94.6, nameByStyle: 44, locked: 15)
        XCTAssertFalse(justUnder.showsLocked)
        XCTAssertEqual(justUnder.nameSize, 44, "alone, the name takes its size by style")
        let short = LockBlockOnItsSide(boxTop: 82.5, nameByStyle: 44, locked: 15)
        XCTAssertFalse(short.showsLocked)
        XCTAssertEqual(short.nameSize, 44)
        XCTAssertEqual(short.nameTop, 1.3, accuracy: 0.06)
    }
}

/// The handle's one-time tip.
final class ChromeTipTests: XCTestCase {
    /// It shows only over the app's loaded page itself, with the chrome tucked so the handle is
    /// there, VoiceOver off, the tip due and the app one that teaches it.
    @MainActor
    func testTheTipShowsOnlyOverATuckedHandleOnALoadedPage() {
        XCTAssertTrue(AppChrome.showsTip(due: true, away: false, teaches: true, loaded: true, covered: false, tucked: true, voiceOver: false))
        XCTAssertFalse(AppChrome.showsTip(due: true, away: false, teaches: true, loaded: false, covered: false, tucked: true, voiceOver: false), "before the first load")
        XCTAssertFalse(AppChrome.showsTip(due: true, away: false, teaches: true, loaded: true, covered: true, tucked: true, voiceOver: false),
                       "Can't Open or the node's sign-in screen over a later load")
        XCTAssertFalse(AppChrome.showsTip(due: true, away: false, teaches: true, loaded: true, covered: false, tucked: false, voiceOver: false), "the bar came back another way")
        XCTAssertFalse(AppChrome.showsTip(due: true, away: false, teaches: true, loaded: true, covered: false, tucked: true, voiceOver: true), "VoiceOver keeps the bar out")
        XCTAssertFalse(AppChrome.showsTip(due: true, away: false, teaches: false, loaded: true, covered: false, tucked: true, voiceOver: false), "a trial server's app")
        XCTAssertFalse(AppChrome.showsTip(due: false, away: false, teaches: true, loaded: true, covered: false, tucked: true, voiceOver: false), "closed for good")
    }

    /// A tap on the handle closes it for good, as its close button does; a pull brings the
    /// chrome out and leaves it due.
    @MainActor
    func testTheHandlesTapOrItsCloseButtonClosesTheTipForGood() {
        XCTAssertEqual(AppChrome.closesTip(handleTap: true), .actionPerformed)
        XCTAssertNil(AppChrome.closesTip(handleTap: false), "a pull leaves it due")
        XCTAssertTrue(AppChrome.isDue(.available))
        XCTAssertFalse(AppChrome.isDue(.invalidated(.actionPerformed)), "the handle's tap")
        XCTAssertFalse(AppChrome.isDue(.invalidated(.tipClosed)), "its close button")
        XCTAssertFalse(AppChrome.isDue(.pending))
    }

    /// The pill pulled back while the tip shows takes the tip away and leaves it due: tucked
    /// again, it's back. A touch on the page, which a pull starts with, puts it away for this
    /// open, still due for the next.
    @MainActor
    func testAPullTakesTheTipAwayAndLeavesItDue() {
        XCTAssertNil(AppChrome.closesTip(handleTap: false), "a pull leaves it due")
        XCTAssertFalse(AppChrome.showsTip(due: true, away: false, teaches: true, loaded: true, covered: false, tucked: false, voiceOver: false))
        XCTAssertTrue(AppChrome.showsTip(due: true, away: false, teaches: true, loaded: true, covered: false, tucked: true, voiceOver: false))
        var touches = 0
        let page = WebViewObserver.Coordinator(onPull: {}, onScrollDown: {}, onTouch: {}, onTouchDown: { touches += 1 })
        XCTAssertTrue(page.gestureRecognizer(UITapGestureRecognizer(), shouldReceive: UITouch()), "the page keeps its touch")
        XCTAssertEqual(touches, 1, "a touch on the page, as it starts")
        XCTAssertFalse(AppChrome.showsTip(due: true, away: true, teaches: true, loaded: true, covered: false, tucked: true, voiceOver: false),
                       "put away for this open")
    }

    /// The tip's arrow points 4 points under what the handle shows, its mark or its tag: under
    /// an island, beside a Home button's status bar, and on the Duo.
    @MainActor
    func testTheTipPointsRightUnderTheHandle() {
        XCTAssertEqual(AppChrome.tipTop(band: 0, tagged: false), 1, "the mark, 3 above the island's foot")
        XCTAssertEqual(AppChrome.tipTop(band: 0, tagged: true), 24, "the tag, hanging below it")
        XCTAssertEqual(AppChrome.tipTop(band: 20, tagged: false), 16.5, "the mark, centered in the band")
        XCTAssertEqual(AppChrome.tipTop(band: 20, tagged: true), 24, "the tag, filling the band's foot")
        XCTAssertEqual(AppChrome.tipTop(band: 56, tagged: false), 52.5, "the Duo's band")
    }

    /// Over Can't Reach, Can't Open or the connecting screen, which covers the band, the handle's
    /// mark contrasts with that screen rather than the app's header, in light and dark.
    @MainActor
    func testTheHandlesMarkContrastsWithACover() throws {
        var light = EnvironmentValues()
        light.colorScheme = .light
        var dark = EnvironmentValues()
        dark.colorScheme = .dark
        let darkHeader = try XCTUnwrap(Color(hex: "#1C3D5A")), lightHeader = try XCTUnwrap(Color(hex: "#FFD60A"))
        func mark(_ header: Color, covered: Bool, in environment: EnvironmentValues) -> Color {
            AppChrome.mark(on: AppChrome.underBar(band: header, opaqueCover: covered), in: environment)
        }
        XCTAssertEqual(mark(darkHeader, covered: true, in: light), .black, "a dark header's app, over a cover in light mode")
        XCTAssertEqual(mark(darkHeader, covered: false, in: light), .white, "over its page")
        XCTAssertEqual(mark(lightHeader, covered: true, in: dark), .white, "a light header's app, over a cover in dark mode")
        XCTAssertEqual(mark(lightHeader, covered: false, in: dark), .black, "over its page")
    }

    func testTheTipSaysWhatTheHandleDoes() {
        XCTAssertEqual(ChromeTip().title, Text("Your Apps Are Up Here"))
        XCTAssertEqual(ChromeTip().message, Text("Tap here to switch apps or open this app’s menu."))
    }
}

final class StatusBarTintTests: XCTestCase {
    /// The band above a page with no theme color takes what the page paints at its top, and the
    /// side takes the page's background, in light and dark, including a page that paints none of
    /// its own: WebKit reports a transparent view's under-page color as its own default.
    @MainActor
    func testTheBandTakesThePagesBackgroundWithoutAThemeColor() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        for style in [UIUserInterfaceStyle.light, .dark] {
            let app = WebApp(name: "Notes", startURL: URL(string: "https://notes.tail7band.example.net/")!)
            let (webView, coordinator) = WebViewPool.shared.webView(for: app)
            let window = UIWindow(windowScene: scene)
            window.overrideUserInterfaceStyle = style
            window.rootViewController = UIViewController()
            webView.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
            window.rootViewController?.view.addSubview(webView)
            window.isHidden = false
            defer {
                window.isHidden = true
                WebViewPool.shared.discard(app.id)
            }
            webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: """
                <style>body{background:#faf5ee;margin:0}</style>
                <header style="background:#203040;color:#fff;height:60px">Notes</header><p>Today</p>
                """)
            func loaded() async -> Bool { (try? await webView.evaluateJavaScript("document.readyState") as? String) == "complete" }
            for _ in 0..<100 where !(await loaded()) { try await Task.sleep(for: .milliseconds(100)) }
            let ready = await loaded()
            XCTAssertTrue(ready, "the page didn't load")
            func hex(_ color: UIColor?) -> String? {
                var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
                guard let color = color?.resolvedColor(with: window.traitCollection),
                      color.getRed(&r, green: &g, blue: &b, alpha: &a) else { return nil }
                return String(format: "#%02x%02x%02x", Int((r * 255).rounded()), Int((g * 255).rounded()), Int((b * 255).rounded()))
            }
            let mode = style == .dark ? "dark" : "light"
            for _ in 0..<20 where hex(coordinator.underPageColor) != "#faf5ee" { try await Task.sleep(for: .milliseconds(100)) }
            XCTAssertEqual(hex(coordinator.underPageColor), "#faf5ee", "the side, \(mode)")
            for _ in 0..<20 where !coordinator.pageShows { try await Task.sleep(for: .milliseconds(100)) }
            XCTAssertEqual(hex(coordinator.headerColor), "#203040", "the band's color with no theme color, \(mode)")
            // A page with no background of its own takes the appearance's.
            webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: "<meta name=color-scheme content='light dark'><p>Notes</p>")
            let canvas = style == .dark ? "#000000" : "#ffffff"
            for _ in 0..<20 where hex(coordinator.headerColor) != canvas { try await Task.sleep(for: .milliseconds(100)) }
            XCTAssertEqual(hex(coordinator.headerColor), canvas, "a page that paints nothing, \(mode)")
            XCTAssertEqual(hex(coordinator.underPageColor), canvas, "its side, \(mode)")
        }
    }

    /// Beside a remembered background, the band is the remembered header, or plain where the top
    /// answered plain, never the manifest's theme color.
    func testAPlainTopStartsPlainBesideAThemeColor() throws {
        let app = WebApp(name: "Theme", startURL: URL(string: "https://theme.tailabc123.ts.net/")!, themeColorHex: "#e05a00")
        defer { StatusBarTint.forget(app) }
        StatusBarTint.remember(header: nil, background: .white, for: app, in: .light)
        let band = try XCTUnwrap(StatusBarTint.launchColors(for: app, in: .light)?.band)
        var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
        XCTAssertTrue(UIColor(band).getRed(&r, green: &g, blue: &b, alpha: &a))
        XCTAssertEqual([r, g, b], [1, 1, 1], "the band starts plain, white in light mode")
    }

    /// A wide-gamut header color, past sRGB's range, is still remembered for the next launch.
    func testAWideGamutHeaderIsRemembered() {
        let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.tailabc123.ts.net/")!)
        defer { StatusBarTint.forget(app) }
        StatusBarTint.remember(header: UIColor(displayP3Red: 1, green: 0.2, blue: 0, alpha: 1), background: nil, for: app, in: .dark)
        XCTAssertNotNil(StatusBarTint.color(for: app, in: .dark))
    }
}

/// How an app's page comes out from under its launch cover.
@MainActor
final class LaunchCoverTests: XCTestCase {
    /// Runs `body` with `app`'s page in a window of its own, in `style`, then lets the page go.
    private func inWindow(_ app: WebApp, style: UIUserInterfaceStyle = .light,
                          _ body: (WKWebView, WebCoordinator) async throws -> Void) async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let (webView, coordinator) = WebViewPool.shared.webView(for: app)
        let window = UIWindow(windowScene: scene)
        window.overrideUserInterfaceStyle = style
        window.rootViewController = UIViewController()
        webView.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        window.rootViewController?.view.addSubview(webView)
        window.isHidden = false
        defer {
            window.isHidden = true
            WebViewPool.shared.discard(app.id)
        }
        try await body(webView, coordinator)
    }

    /// The first page this process draws takes a few hundred milliseconds to its first frame, so
    /// a test that times frames shows one first.
    private func warmUp() async throws {
        let warm = WebApp(name: "Warm", startURL: URL(string: "https://warm.tail7draw.example.net/")!)
        try await inWindow(warm) { webView, coordinator in
            webView.loadSimulatedRequest(URLRequest(url: warm.startURL), responseHTML: "<p>Warm</p>")
            _ = try await soon { coordinator.pageShows }
        }
    }

    /// Polls `condition` every 10 ms for up to `seconds`, and returns its last answer.
    private func soon(within seconds: Double = 5, _ condition: () -> Bool) async throws -> Bool {
        for _ in 0..<Int(seconds * 100) where !condition() { try await Task.sleep(for: .milliseconds(10)) }
        return condition()
    }

    /// A page shows once it has drawn content, not at its load: a document with nothing in it
    /// yet, its script's text included, stays under the cover until text comes. One that never
    /// gets any shows as it is once `drawingWait` is over, counted in its own process: one whose
    /// process is busy shows once it has answered.
    func testThePageShowsOnlyOnceItHasDrawn() async throws {
        try await warmUp()
        let board = WebApp(name: "Board", startURL: URL(string: "https://board.tail7draw.example.net/")!)
        try await inWindow(board) { webView, coordinator in
            webView.loadSimulatedRequest(URLRequest(url: board.startURL), responseHTML: "<body><script>window.board = 1</script></body>")
            let loaded = try await soon { coordinator.hasLoadedOnce }
            XCTAssertTrue(loaded, "the page didn't load")
            try await Task.sleep(for: .milliseconds(150))
            XCTAssertFalse(coordinator.pageShows, "an empty document showed")
            _ = try await webView.evaluateJavaScript("document.body.append('Board')")
            let drawn = ContinuousClock.now
            let shown = try await soon(within: 2) { coordinator.pageShows }
            XCTAssertTrue(shown, "the page never showed")
            XCTAssertLessThan(ContinuousClock.now - drawn, .milliseconds(300), "it waited out the time past its load, not for its text")
        }
        let blank = WebApp(name: "Blank", startURL: URL(string: "https://blank.tail7draw.example.net/")!)
        try await inWindow(blank) { webView, coordinator in
            webView.loadSimulatedRequest(URLRequest(url: blank.startURL), responseHTML: "")
            let loaded = try await soon { coordinator.hasLoadedOnce }
            XCTAssertTrue(loaded, "the page didn't load")
            let loadedAt = ContinuousClock.now
            let shown = try await soon(within: 2) { coordinator.pageShows }
            XCTAssertTrue(shown, "a page that never draws stayed under the cover")
            XCTAssertGreaterThan(ContinuousClock.now - loadedAt, .milliseconds(300), "a blank document showed before its time was up")
        }
        // Its process busy from 300 ms past its load until text comes, past the time to draw:
        // the page stays under the cover while its process can't draw it.
        let busy = WebApp(name: "Busy", startURL: URL(string: "https://busy.tail7draw.example.net/")!)
        try await inWindow(busy) { webView, coordinator in
            webView.loadSimulatedRequest(URLRequest(url: busy.startURL), responseHTML: """
                <body><script>onload = () => setTimeout(() => {
                    const end = Date.now() + 2000; while (Date.now() < end) {} document.body.append("Busy") }, 300)</script></body>
                """)
            let loaded = try await soon { coordinator.hasLoadedOnce }
            XCTAssertTrue(loaded, "the page didn't load")
            try await Task.sleep(for: .milliseconds(600))
            XCTAssertFalse(coordinator.pageShows, "the page showed while its process was too busy to draw it")
            let shown = try await soon(within: 4) { coordinator.pageShows }
            XCTAssertTrue(shown, "the page never showed")
        }
    }

    /// Content the wait for it sees as soon as it's there: text in an open shadow root, a form
    /// with only its controls, a frame, and a document that isn't HTML, such as a PDF. None of
    /// them waits out the time to draw.
    func testContentInShadowRootsFormsFramesAndPDFsShowsAtOnce() async throws {
        try await warmUp()
        let app = WebApp(name: "Parts", startURL: URL(string: "https://parts.tail7draw.example.net/")!)
        let pdf = UIGraphicsPDFRenderer(bounds: CGRect(x: 0, y: 0, width: 300, height: 400)).pdfData { context in
            context.beginPage()
            ("Parts" as NSString).draw(at: CGPoint(x: 40, y: 40), withAttributes: [.font: UIFont.systemFont(ofSize: 24)])
        }
        let pages: [(String, (WKWebView) -> Void)] = [
            ("a shadow root", { $0.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: """
                <body><parts-app></parts-app><script>
                document.querySelector("parts-app").attachShadow({ mode: "open" }).innerHTML = "<p>Parts</p>"</script></body>
                """) }),
            ("a form", { $0.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: "<body><input placeholder=Name></body>") }),
            ("a frame", { $0.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: "<body><iframe srcdoc='<p>Parts</p>'></iframe></body>") }),
            ("a PDF", { $0.loadSimulatedRequest(URLRequest(url: app.startURL.appending(path: "parts.pdf")),
                                                response: URLResponse(url: app.startURL.appending(path: "parts.pdf"), mimeType: "application/pdf",
                                                                      expectedContentLength: pdf.count, textEncodingName: nil),
                                                responseData: pdf) }),
        ]
        for (kind, load) in pages {
            try await inWindow(app) { webView, coordinator in
                load(webView)
                let loaded = try await soon { coordinator.hasLoadedOnce }
                XCTAssertTrue(loaded, "\(kind) didn't load")
                let loadedAt = ContinuousClock.now
                let shown = try await soon(within: 3) { coordinator.pageShows }
                XCTAssertTrue(shown, "\(kind) never showed")
                XCTAssertLessThan(ContinuousClock.now - loadedAt, .milliseconds(300), "\(kind) waited out the time to draw")
            }
        }
    }

    /// An app removed while a reading of its colors is under way leaves nothing remembered.
    func testAnAppRemovedAsItsColorsAreReadLeavesNoColors() async throws {
        try await warmUp()
        let app = WebApp(name: "Gone", startURL: URL(string: "https://gone.tail7draw.example.net/")!)
        defer { StatusBarTint.forget(app) }
        try await inWindow(app, style: .dark) { webView, coordinator in
            webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: "<body style='background:#203040'><p>Gone</p></body>")
            let shown = try await soon { coordinator.pageShows }
            XCTAssertTrue(shown, "the page never showed")
            // Its follow-up reading is due a second on.
            WebViewPool.shared.discard(app.id)
            StatusBarTint.forget(app)
            try await Task.sleep(for: WebCoordinator.paintedAgain + .milliseconds(500))
            XCTAssertNil(StatusBarTint.background(for: app, in: .dark), "a removed app's colors were remembered")
            XCTAssertNil(StatusBarTint.color(for: app, in: .dark), "a removed app's header was remembered")
        }
    }

    /// A page that loads out of its window, as one opened by a share does before its sheet
    /// closes, stays under the cover until it is in one and has drawn there.
    func testAPageLoadedOutOfItsWindowShowsOnceItHasDrawnInOne() async throws {
        try await warmUp()
        let app = WebApp(name: "Away", startURL: URL(string: "https://away.tail7draw.example.net/")!)
        let (webView, coordinator) = WebViewPool.shared.webView(for: app)
        defer { WebViewPool.shared.discard(app.id) }
        webView.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: "<p>Away</p>")
        let loaded = try await soon { coordinator.hasLoadedOnce }
        XCTAssertTrue(loaded, "the page didn't load")
        try await Task.sleep(for: .seconds(WebCoordinator.unanswered + 0.5))
        XCTAssertFalse(coordinator.pageShows, "a page out of its window showed")
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIViewController()
        window.rootViewController?.view.addSubview(webView)
        window.isHidden = false
        defer { window.isHidden = true }
        coordinator.appeared()
        let shown = try await soon(within: 2) { coordinator.pageShows }
        XCTAssertTrue(shown, "the page never showed in its window")
    }

    /// A warm reopen, the page taken out of its window and put back, shows it straight away:
    /// it never goes back under the cover.
    func testAWarmReopenNeverCoversThePage() async throws {
        let app = WebApp(name: "Warm Again", startURL: URL(string: "https://again.tail7draw.example.net/")!)
        try await inWindow(app) { webView, coordinator in
            webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: "<p>Again</p>")
            let shown = try await soon { coordinator.pageShows }
            XCTAssertTrue(shown, "the page never showed")
            let parent = try XCTUnwrap(webView.superview)
            webView.removeFromSuperview()
            let covered = try await soon(within: 0.3) { !coordinator.pageShows }
            parent.addSubview(webView)
            coordinator.appeared()
            // Anything that covered it again would be in this update or the next frame.
            let coveredAgain = try await soon(within: 0.3) { !coordinator.pageShows }
            XCTAssertFalse(covered || coveredAgain, "the reopened page went back under the cover")
        }
    }

    /// A page that another takes the place of as it loads (`location.replace`, a meta refresh)
    /// stays under the cover until the one that replaced it has drawn, for up to `leavingWait`,
    /// and leaves nothing to remember. A navigation that ends without a page, or doesn't end in
    /// that time, leaves the page it started from to draw, as it was.
    func testAPageReplacedAsItLoadsStaysCoveredUntilTheNextOneDraws() async throws {
        try await warmUp()
        // Each empty, and on to the next page 300 ms past its load, inside its wait.
        let stub = { (next: String) in "<body><script>onload = () => setTimeout(() => location.replace('\(next)'), 300)</script></body>" }
        let server = try await PageServer([
            "/": .init(body: stub("/next")),
            "/next": .init(delay: 2.5, body: "<body style='background:#14213d'><p>Next</p></body>"),
            "/stay": .init(body: stub("/none")),
            "/none": .init(body: "", noContent: true),
            "/wait": .init(body: stub("/late")),
            "/late": .init(delay: 2.5, body: "<meta name=viewport content='width=device-width, viewport-fit=cover'><p>Late</p>"),
        ])
        defer { server.stop() }
        let app = WebApp(name: "Hop", startURL: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/")))
        defer { StatusBarTint.forget(app) }
        try await inWindow(app, style: .dark) { webView, coordinator in
            webView.load(URLRequest(url: app.startURL))
            let loaded = try await soon { coordinator.hasLoadedOnce }
            XCTAssertTrue(loaded, "the page didn't load")
            let shown = try await soon(within: 6) { coordinator.pageShows }
            XCTAssertTrue(shown, "the next page never showed")
            XCTAssertEqual(webView.url?.path, "/next", "the cover lifted onto the page it replaced")
            XCTAssertEqual(Self.hex(coordinator.paintedBackground), "#14213d", "the cover lifted before the next page drew")
            XCTAssertEqual(StatusBarTint.background(for: app, in: .dark)?.rgb, [0x14, 0x21, 0x3d], "the page it replaced was remembered")
        }
        let stays = WebApp(name: "Stay", startURL: app.startURL.appending(path: "stay"))
        try await inWindow(stays, style: .dark) { webView, coordinator in
            webView.load(URLRequest(url: stays.startURL))
            let loaded = try await soon { coordinator.hasLoadedOnce }
            XCTAssertTrue(loaded, "the page didn't load")
            let shown = try await soon(within: 4) { coordinator.pageShows }
            XCTAssertTrue(shown, "a page whose next one never came stayed under the cover")
            XCTAssertEqual(webView.url?.path, "/stay")
        }
        // One whose next page doesn't come within the time it is given shows as it is, and the next
        // page counts when it does come.
        let saved = WebCoordinator.leavingWait
        WebCoordinator.leavingWait = .seconds(1)
        defer { WebCoordinator.leavingWait = saved }
        let waits = WebApp(name: "Wait", startURL: app.startURL.appending(path: "wait"))
        try await inWindow(waits, style: .dark) { webView, coordinator in
            webView.load(URLRequest(url: waits.startURL))
            let loaded = try await soon { coordinator.hasLoadedOnce }
            XCTAssertTrue(loaded, "the page didn't load")
            let shown = try await soon(within: 3) { coordinator.pageShows }
            XCTAssertTrue(shown, "a page whose next one didn't come stayed under the cover")
            XCTAssertFalse(coordinator.fitsCover, "the cover lifted onto the next page, not the one still there")
            let counted = try await soon(within: 3) { coordinator.fitsCover }
            XCTAssertTrue(counted, "the next page's load didn't count")
        }
    }

    /// The placeholder is opaque until the page shows, and the status bar reads on it until then
    /// and on the band after. The band and the side are the system background until the page
    /// shows, then the page's colors.
    func testTheCoverCoversTheBandAndLeavesInOneFade() {
        XCTAssertTrue(NodeActionOverlay.opaque(nodeAction: nil, pageShows: false, loadError: nil), "the placeholder")
        XCTAssertFalse(NodeActionOverlay.opaque(nodeAction: nil, pageShows: true, loadError: nil), "the page itself")
        XCTAssertEqual(AppChrome.underBar(band: .black, opaqueCover: true), Color(.systemBackground), "the status bar sits on the placeholder")
        XCTAssertEqual(AppChrome.underBar(band: .black, opaqueCover: false), .black, "and on the band once it has gone")
        XCTAssertEqual(AppChrome.bandColor(page: .black, pageShows: false), Color(uiColor: .systemBackground), "no page yet")
        XCTAssertEqual(AppChrome.bandColor(page: .black, pageShows: true), Color(uiColor: .black), "the page's color")
        XCTAssertEqual(AppChrome.bandColor(page: nil, pageShows: true), Color(uiColor: .systemBackground), "a page that reports none")
    }

    /// The node's card is a card, with the band and the side around it, and those are the system
    /// background until the page shows, as the web view is under the card. Can't Open is opaque
    /// over the band whether or not a page showed.
    func testTheNodesCardAndErrorsStayOnTheSystemBackground() {
        XCTAssertFalse(NodeActionOverlay.opaque(nodeAction: .signIn, pageShows: false, loadError: nil), "the node's card before a page")
        XCTAssertFalse(NodeActionOverlay.opaque(nodeAction: .ownerApproval, pageShows: true, loadError: nil), "the node's card over a page")
        XCTAssertTrue(NodeActionOverlay.opaque(nodeAction: nil, pageShows: false, loadError: "Timed out"), "Can't Open before a page showed")
        XCTAssertTrue(NodeActionOverlay.opaque(nodeAction: nil, pageShows: true, loadError: "Timed out"), "Can't Open over a page")
        XCTAssertEqual(AppChrome.underBar(band: .white, opaqueCover: true), Color(.systemBackground), "the status bar sits on Can't Open")
    }

    /// A first open starts on the system background and shows the page once it has drawn. The
    /// background it paints is remembered, its later reading kept, and a later open in the same
    /// appearance starts in it and waits for the page to paint it again: from a white body, or
    /// from the canvas where nothing is painted, on a page with no color scheme or one that
    /// declares both on a light phone.
    func testALaterOpenStartsInTheAppsOwnColors() async throws {
        try await warmUp()
        let app = WebApp(name: "Late", startURL: URL(string: "https://late.tail7draw.example.net/")!)
        defer { StatusBarTint.forget(app) }
        // The middle as the first open shows: the body's white, or nothing painted.
        let cases: [(String, String, String, String?, UIUserInterfaceStyle)] = [
            ("a white body", "", "margin:0;background:#fff", "#ffffff", .dark),
            ("the canvas", "", "margin:0", nil, .dark),
            ("a light canvas in both schemes", "<meta name=color-scheme content='light dark'>", "margin:0", nil, .light),
        ]
        for (kind, head, body, first, style) in cases {
            StatusBarTint.forget(app)
            let (scheme, other): (ColorScheme, ColorScheme) = style == .dark ? (.dark, .light) : (.light, .dark)
            // White as it loads, dark by its script a quarter second on.
            let page = "\(head)<body style='\(body)'><p>Late</p><script>setTimeout(() => document.body.style.background = '#14213d', 250)</script></body>"
            XCTAssertNil(StatusBarTint.launchColors(for: app, in: scheme), "\(kind): a first open starts plain")
            try await inWindow(app, style: style) { webView, coordinator in
                // The first time white until it has shown, then dark, before the reading a second on.
                webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: "\(head)<body style='\(body)'><p>Late</p></body>")
                let shown = try await soon { coordinator.pageShows }
                XCTAssertTrue(shown)
                XCTAssertEqual(Self.hex(coordinator.paintedBackground), first, "\(kind): the first open shows the page as it drew")
                _ = try await webView.evaluateJavaScript("document.body.style.background = '#14213d'")
                let kept = try await soon(within: 3) { StatusBarTint.background(for: app, in: scheme)?.rgb == [0x14, 0x21, 0x3d] }
                XCTAssertTrue(kept, "\(kind): the later reading is the one remembered")
            }
            XCTAssertNotNil(StatusBarTint.launchColors(for: app, in: scheme), "\(kind): a later open starts in the page's colors")
            XCTAssertNil(StatusBarTint.launchColors(for: app, in: other), "\(kind): in the appearance it was seen in")
            try await inWindow(app, style: style) { webView, coordinator in
                webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: page)
                let shown = try await soon { coordinator.pageShows }
                XCTAssertTrue(shown)
                XCTAssertEqual(Self.hex(coordinator.paintedBackground), "#14213d", "\(kind): the later open waits for the page to paint it")
            }
        }
    }

    /// A page that paints its middle in something other than one color (a gradient on its body,
    /// a canvas over it or under what is on top, a gradient on a layer under its content), or in
    /// what the walk can't see (a positioned `::before`, a layer that lets taps through or one in
    /// a shadow root) under text that barely shows on the canvas, leaves no color for a later
    /// open to start in, and takes away the one an earlier load left: that open starts plain, as
    /// a first one does. A layer under the content in one color leaves that color. A page that
    /// paints nothing there leaves the canvas's color, white for a page with no dark look of its
    /// own, even with pale captions or white text over an image, so long as most of its text
    /// shows on the canvas. What covers under half the screen at its center (a button, a logo, an
    /// SVG, a card) is passed over for what is behind it; a card over half is the background.
    func testALaterOpenStartsPlainWhereThePageIsNotOneColor() async throws {
        try await warmUp()
        let app = WebApp(name: "Glow", startURL: URL(string: "https://glow.tail7draw.example.net/")!)
        defer { StatusBarTint.forget(app) }
        let gradient = "<body style='margin:0;min-height:100vh;background-image:linear-gradient(#0b1020,#1a2440)'><p style='color:#fff'>Glow</p></body>"
        let canvas = """
            <body style='margin:0'><canvas width=390 height=844 style='display:block;width:100vw;height:100vh'></canvas>
            <script>const c = document.querySelector("canvas").getContext("2d"); c.fillStyle = "#0b1020"; c.fillRect(0, 0, 390, 844)</script></body>
            """
        let dark = "<meta name=color-scheme content=dark>"
        let layer = { (paint: String) in
            "<body style='margin:0'><div style='position:fixed;inset:0;z-index:-10;background:\(paint)'></div><p style='color:#fff'>Layer</p></body>"
        }
        let overlay = """
            <body style='margin:0'><canvas width=390 height=844 style='display:block;width:100vw;height:100vh'></canvas>
            <div style='position:fixed;inset:0;display:grid;place-items:center'><p style='color:#fff'>Overlay</p></div>
            <script>const c = document.querySelector("canvas").getContext("2d"); c.fillStyle = "#0b1020"; c.fillRect(0, 0, 390, 844)</script></body>
            """
        let tall = "<style>body::before { content: ''; position: fixed; inset: 0; z-index: -1; background: #0b1020 }</style><body style='min-height:300vh'><p style='color:#fff'>Tall</p></body>"
        let through = "<body style='margin:0'><div style='position:fixed;inset:0;z-index:-1;background:#0b1020;pointer-events:none'></div><p style='color:#fff'>Through</p></body>"
        let menu = "<nav style='display:none'>" + String(repeating: "<a href='#'>Link</a>", count: 300) + "</nav>"
        let shadow = """
            <body style='margin:0'><app-shell><template shadowrootmode=open>
            <div style='position:fixed;inset:0;z-index:-1;background:#0b1020'></div><p style='color:#fff'>Shadow</p></template></app-shell></body>
            """
        for (kind, page) in [("a gradient", gradient), ("a canvas", canvas), ("a dark gradient", dark + gradient), ("a dark canvas", dark + canvas),
                             ("a gradient layer", layer("linear-gradient(#0b1020,#1a2440)")), ("a canvas under an overlay", overlay),
                             ("a ::before layer on a tall page", tall),
                             ("a layer that lets taps through", through), ("a layer in a shadow root", shadow),
                             ("a hidden menu before a layer that lets taps through", through.replacingOccurrences(of: "<body style='margin:0'>", with: "<body style='margin:0'>" + menu))] {
            StatusBarTint.remember(header: .black, background: .black, for: app, in: .dark)
            try await inWindow(app, style: .dark) { webView, coordinator in
                webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: page)
                let shown = try await soon { coordinator.pageShows }
                XCTAssertTrue(shown, "\(kind) never showed")
                let gone = try await soon(within: 2) { StatusBarTint.background(for: app, in: .dark) == nil }
                XCTAssertTrue(gone, "\(kind) left a color to start in")
                XCTAssertNil(StatusBarTint.launchColors(for: app, in: .dark), "\(kind): a later open starts plain")
            }
        }
        try await inWindow(app, style: .dark) { webView, _ in
            webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: layer("#14213d"))
            let kept = try await soon { StatusBarTint.background(for: app, in: .dark)?.rgb == [0x14, 0x21, 0x3d] }
            XCTAssertTrue(kept, "a layer under the content in one color")
        }
        try await inWindow(app, style: .dark) { webView, _ in
            webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: "<p>Plain</p>")
            let kept = try await soon { StatusBarTint.background(for: app, in: .dark)?.rgb == [255, 255, 255] }
            XCTAssertTrue(kept, "a page that paints nothing starts in the canvas's color")
        }
        StatusBarTint.remember(header: .black, background: .black, for: app, in: .dark)
        try await inWindow(app, style: .dark) { webView, _ in
            webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: """
                <body style='margin:0'><nav style='background:#111;color:#fff;padding:12px'>Brand</nav><p>Navbar</p></body>
                """)
            let kept = try await soon { StatusBarTint.background(for: app, in: .dark)?.rgb == [255, 255, 255] }
            XCTAssertTrue(kept, "white text on a painted navbar over a page that paints nothing")
        }
        let hero = "<img style='display:block;width:100%;height:200px' src=\"data:image/svg+xml,<svg xmlns='http://www.w3.org/2000/svg'><rect width='100%' height='100%' fill='%23e07a5f'/></svg>\">"
        // What is under half the screen at its center is passed over whole; a card over half is the background.
        let centered = "<body style='margin:0;min-height:100vh;display:grid;place-items:center;background:#fff'>"
        let logo = "data:image/svg+xml,<svg xmlns='http://www.w3.org/2000/svg'><rect width='100%' height='100%' fill='%23e07a5f'/></svg>"
        let card = { (inset: String) in "<body style='margin:0'><p>Notes</p><div style='position:fixed;inset:\(inset);background:#111827;color:#fff'>Card</div></body>" }
        let white = [255, 255, 255]
        for (kind, page, color) in [("pale secondary text among the rest", """
            <body style='margin:0'><h1>Inbox</h1><p>Three new messages from the team about the plan.</p>
            <p style='color:#9ca3af'>Updated just now</p><p style='color:#d1d5db'>/</p></body>
            """, white), ("white text over a hero image", """
            <body style='margin:0'><div style='position:relative'>\(hero)<p style='position:absolute;top:0;margin:16px;color:#fff'>Welcome</p></div>
            <p>Everything you need to plan the week, in one place.</p></body>
            """, white),
            ("a small button on a white page", centered + "<button style='background:#1d4ed8;color:#fff;border:0;padding:12px 24px'>Go</button></body>", white),
            ("a small logo on a white page", centered + "<img width=64 height=64 src=\"\(logo)\"></body>", white),
            ("a small inline SVG on a white page", centered + "<svg width=64 height=64><circle cx=32 cy=32 r=32 fill='#e07a5f'/></svg></body>", white),
            ("a dark card under half the screen on a page that paints nothing", card("35vh 20vw"), white),
            ("a dark card over half the screen", card("10vh 5vw"), [0x11, 0x18, 0x27]),
            ("a full-screen layer on a tall page with no doctype", "<body style='margin:0;min-height:300vh'><div style='position:fixed;inset:0;z-index:-1;background:#14213d'></div><p style='color:#fff'>Tall</p></body>", [0x14, 0x21, 0x3d])] {
            StatusBarTint.remember(header: .black, background: .black, for: app, in: .dark)
            try await inWindow(app, style: .dark) { webView, _ in
                webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: page)
                let kept = try await soon { StatusBarTint.background(for: app, in: .dark)?.rgb == color }
                XCTAssertTrue(kept, "\(kind) starts in \(color), not \(StatusBarTint.background(for: app, in: .dark)?.rgb ?? [])")
            }
        }
        StatusBarTint.remember(header: .black, background: .black, for: app, in: .dark)
        try await inWindow(app, style: .dark) { webView, _ in
            webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: """
                <body style='margin:0'><div style='position:fixed;inset:0;background:#3f37c9;opacity:0.2'></div><p>Wash</p></body>
                """)
            let kept = try await soon { StatusBarTint.background(for: app, in: .dark)?.rgb == [255, 255, 255] }
            XCTAssertTrue(kept, "a faint wash over a page that paints nothing starts in the canvas's color")
        }
        StatusBarTint.remember(header: .black, background: .black, for: app, in: .dark)
        try await inWindow(app, style: .dark) { webView, _ in
            webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: """
                <body style='margin:0'><div style='opacity:0.2'><div style='position:fixed;inset:0;background:#3f37c9'></div></div><p>Wash</p></body>
                """)
            let kept = try await soon { StatusBarTint.background(for: app, in: .dark)?.rgb == [255, 255, 255] }
            XCTAssertTrue(kept, "a layer in a faint parent over a page that paints nothing starts in the canvas's color")
        }
    }

    /// With no theme color, the band takes the first color in what is stacked at the top center:
    /// a linear gradient's first color, or the color behind a gradient that starts see-through or
    /// behind a canvas or anything narrower than most of the screen, such as a pill. Where there
    /// is none, the canvas's color, or on a page that declares no color scheme the launch
    /// screen's, which isn't remembered: a canvas there is white under a dark screen. The next
    /// launch starts in the band the page showed.
    func testTheBandOverATopThatIsNotOneColor() async throws {
        try await warmUp()
        let app = WebApp(name: "Band", startURL: URL(string: "https://band.tail7draw.example.net/")!)
        defer { StatusBarTint.forget(app) }
        let canvas = """
            <canvas width=390 height=844 style='display:block;width:100vw;height:100vh'></canvas>
            <script>const c = document.querySelector("canvas").getContext("2d"); c.fillStyle = "#0b1020"; c.fillRect(0, 0, 390, 844)</script>
            """
        let tailwind = "linear-gradient(to bottom in oklab, oklch(0.208 0.042 265.755) 0%, rgb(0, 0, 0) 100%)"
        let image = "<img style='display:block;width:100%;height:200px' src=\"data:image/svg+xml,<svg xmlns='http://www.w3.org/2000/svg'><rect width='100%' height='100%' fill='%23e07a5f'/></svg>\">"
        // What the band shows, and what the next launch's band starts in: nil for nothing remembered.
        let cases: [(String, String, [Int], [Int]?)] = [
            ("an rgb gradient", "<body style='margin:0;min-height:100vh;background-image:linear-gradient(#0b1020,#1a2440)'><p>G</p></body>",
             [0x0b, 0x10, 0x20], [0x0b, 0x10, 0x20]),
            ("Tailwind 4's gradient", "<body style='margin:0;min-height:100vh;background-image:\(tailwind)'><p>T</p></body>",
             [0x0f, 0x17, 0x2b], [0x0f, 0x17, 0x2b]),
            ("a see-through first stop", """
                <body style='margin:0;background:#102030'><div style='position:fixed;top:0;left:0;right:0;height:200px;
                background-image:linear-gradient(rgba(255,0,0,0.2),red)'></div><p>S</p></body>
                """, [0x10, 0x20, 0x30], [0x10, 0x20, 0x30]),
            ("a canvas over a body color", "<body style='margin:0;background:#102030'>\(canvas)</body>", [0x10, 0x20, 0x30], [0x10, 0x20, 0x30]),
            ("a canvas over nothing", "<body style='margin:0'>\(canvas)</body>", [0, 0, 0], nil),
            ("a canvas over nothing, dark by CSS", "<style>:root { color-scheme: dark }</style><body style='margin:0'>\(canvas)</body>", [0, 0, 0], [0, 0, 0]),
            ("a canvas over nothing, dark by meta", "<meta name=color-scheme content=dark><body style='margin:0'>\(canvas)</body>", [0, 0, 0], [0, 0, 0]),
            ("an image over a white page", "<body style='margin:0'>\(image)<p>I</p></body>", [0, 0, 0], [0, 0, 0]),
            ("a ::before layer on a tall page", """
                <style>body::before { content: ''; position: fixed; inset: 0; z-index: -1; background: #0b1020 }</style>
                <body style='min-height:300vh'><p style='color:#fff'>Tall</p></body>
                """, [0, 0, 0], nil),
            ("pale secondary text among the rest", """
                <body style='margin:0'><h1>Inbox</h1><p>Three new messages from the team about the plan.</p>
                <p style='color:#9ca3af'>Updated just now</p><p style='color:#d1d5db'>/</p></body>
                """, [255, 255, 255], [255, 255, 255]),
            ("a rule under a see-through header", """
                <style>header::after { content: ''; position: absolute; left: 0; right: 0; bottom: 0; height: 1px; background: #ccc }</style>
                <body style='margin:0'><header style='position:relative;height:60px'>H</header></body>
                """, [255, 255, 255], [255, 255, 255]),
            ("a narrow pill over a dark header", """
                <body style='margin:0'><header style='background:#102030;height:56px;text-align:center'>
                <span style='display:inline-block;background:#e07a5f;padding:8px 16px'>Pill</span></header><p>P</p></body>
                """, [0x10, 0x20, 0x30], [0x10, 0x20, 0x30]),
            ("a header 85 percent wide over a white body", "<body style='margin:0;background:#fff'><header style='width:85%;margin:0 auto;height:56px;background:#102030;color:#fff'>H</header><p>W</p></body>", [0x10, 0x20, 0x30], [0x10, 0x20, 0x30]),
            ("a narrow logo over a top that paints nothing", "<body style='margin:0'>\(image.replacingOccurrences(of: "width:100%;height:200px", with: "margin:0 auto;width:120px;height:40px"))<p>L</p></body>", [255, 255, 255], [255, 255, 255]),
        ]
        func rgb(_ color: UIColor?) -> [Int]? {
            var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
            guard let color, color.getRed(&r, green: &g, blue: &b, alpha: &a) else { return nil }
            return [r, g, b].map { Int(($0 * 255).rounded()) }
        }
        func near(_ a: [Int]?, _ b: [Int]?) -> Bool {
            guard let a, let b else { return a == nil && b == nil }
            return zip(a, b).allSatisfy { abs($0 - $1) <= 2 }
        }
        // The header remembered, or the placeholder's band where only a background is.
        func band() -> [Int]? { (StatusBarTint.color(for: app, in: .dark) ?? StatusBarTint.launchColors(for: app, in: .dark)?.band).flatMap { rgb(UIColor($0)) } }
        for (kind, page, shows, kept) in cases {
            StatusBarTint.remember(header: .red, background: .red, for: app, in: .dark)
            try await inWindow(app, style: .dark) { webView, coordinator in
                webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: page)
                let shown = try await soon { coordinator.pageShows }
                XCTAssertTrue(shown, "\(kind) never showed")
                let remembered = try await soon(within: 2) { near(band(), kept) }
                XCTAssertTrue(near(rgb(coordinator.headerColor), shows), "\(kind): the band shows \(rgb(coordinator.headerColor) ?? [])")
                XCTAssertTrue(remembered, "\(kind): the next launch's band starts in \(band() ?? [])")
            }
        }
    }

    private static func hex(_ color: UIColor?) -> String? {
        var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
        guard let color, color.getRed(&r, green: &g, blue: &b, alpha: &a) else { return nil }
        return String(format: "#%02x%02x%02x", Int((r * 255).rounded()), Int((g * 255).rounded()), Int((b * 255).rounded()))
    }

    /// A later open starts in what the page painted as it showed and a second later, each in the
    /// appearance it was asked for in: not in the colors of a page it went on to, before that
    /// second or after it, and not from a reading whose appearance changed before it answered.
    func testOnlyTheRevealsReadingsAreRemembered() async throws {
        try await warmUp()
        let app = WebApp(name: "Editor", startURL: URL(string: "https://editor.tail7draw.example.net/")!)
        defer { StatusBarTint.forget(app) }
        try await inWindow(app, style: .dark) { webView, coordinator in
            webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: "<body style='background:#102030'><p>Start</p></body>")
            let kept = try await soon { StatusBarTint.background(for: app, in: .dark)?.rgb == [0x10, 0x20, 0x30] }
            XCTAssertTrue(kept, "the start page's background")
            // On to the next page within the second: the reading a second on finds it there.
            webView.loadSimulatedRequest(URLRequest(url: app.startURL.appending(path: "draft")),
                                         responseHTML: "<body style='background:#ff0000'><p>Draft</p></body>")
            try await Task.sleep(for: WebCoordinator.paintedAgain + .milliseconds(500))
            XCTAssertEqual(Self.hex(coordinator.paintedBackground), "#ff0000", "the next page's colors reach the band")
            XCTAssertEqual(StatusBarTint.background(for: app, in: .dark)?.rgb, [0x10, 0x20, 0x30], "a page it went on to within the second")
        }
        StatusBarTint.forget(app)
        try await inWindow(app, style: .dark) { webView, coordinator in
            webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: "<body style='background:#102030'><p>Start</p></body>")
            let kept = try await soon { StatusBarTint.background(for: app, in: .dark)?.rgb == [0x10, 0x20, 0x30] }
            XCTAssertTrue(kept, "the start page's background")
            // Past the reading a second on.
            try await Task.sleep(for: .milliseconds(1200))
            webView.loadSimulatedRequest(URLRequest(url: app.startURL.appending(path: "draft")),
                                         responseHTML: "<body style='background:#ff0000'><p>Draft</p></body>")
            let next = try await soon { Self.hex(coordinator.paintedBackground) == "#ff0000" }
            XCTAssertTrue(next, "the next page's colors reach the band")
            try await Task.sleep(for: .milliseconds(1300))
            XCTAssertEqual(StatusBarTint.background(for: app, in: .dark)?.rgb, [0x10, 0x20, 0x30], "a page it went on to")
        }
        StatusBarTint.forget(app)
        try await inWindow(app, style: .dark) { webView, coordinator in
            // Its text, and so the reading as it shows, comes 300 ms past its load, and the
            // appearance changes meanwhile.
            webView.loadSimulatedRequest(URLRequest(url: app.startURL), responseHTML: """
                <body style='background:#102030'><script>setTimeout(() => document.body.append("Start"), 300)</script></body>
                """)
            let loaded = try await soon { coordinator.hasLoadedOnce }
            XCTAssertTrue(loaded, "the page didn't load")
            webView.window?.overrideUserInterfaceStyle = .light
            let shown = try await soon { coordinator.pageShows }
            XCTAssertTrue(shown, "the page never showed")
            XCTAssertNil(StatusBarTint.background(for: app, in: .light), "a reading asked for in dark and answered in light")
            XCTAssertNil(StatusBarTint.background(for: app, in: .dark), "a reading asked for in dark and answered in light")
            let light = try await soon(within: 2) { StatusBarTint.background(for: app, in: .light) != nil }
            XCTAssertTrue(light, "the reading a second on, asked for and answered in light")
            XCTAssertNil(StatusBarTint.background(for: app, in: .dark), "nothing in dark")
        }
    }

    /// The tip waits for the fade of the screen over the page to end (`LaunchCover.faded`), not
    /// for the page to show, and a fade the page went back under can't end the next one's. The
    /// screen comes back in what the page painted as it showed, from its first update: a first
    /// open, which started plain, comes back in the colors its reveal remembered.
    @MainActor
    func testTheTipComesInAfterThePagesFade() {
        let app = WebApp(name: "Tip", startURL: URL(string: "https://tip.tail7draw.example.net/")!)
        defer { StatusBarTint.forget(app) }
        let cover = LaunchCover(app: app, pageShows: false)
        XCTAssertNil(cover.colors[.dark], "a first open starts plain")
        // The reveal's reading, remembered before the page shows.
        StatusBarTint.remember(header: .black, background: UIColor(red: 0x14 / 255, green: 0x21 / 255, blue: 0x3d / 255, alpha: 1), for: app, in: .dark)
        let first = cover.lift()
        XCTAssertEqual(cover.colors[.dark]?.page.rgb, [0x14, 0x21, 0x3d], "back under it, the screen is in the plain colors for an update")
        XCTAssertTrue(cover.revealed)
        XCTAssertFalse(cover.faded, "the page shows, its screen still fading")
        cover.cover()
        let second = cover.lift()
        cover.fadeEnded(first)
        XCTAssertFalse(cover.faded, "the fade from before the page went back under ended the next one's")
        cover.fadeEnded(second)
        XCTAssertTrue(cover.faded, "once it has faded")
        XCTAssertTrue(LaunchCover(app: app, pageShows: true).faded, "a warm reopen has no fade to wait for")
    }
}

final class AppAddressTests: XCTestCase {
    /// While the owner's computers connect, Add App says it waits for them; signed out, or with
    /// owner mode off, it says to connect.
    func testWhileTheComputersConnectAddAppSaysSo() {
        for state: NodeState in [.starting, .connecting, .retrying(attempt: 1)] {
            XCTAssertEqual(AppAddress.beforeConnected(ownerEnabled: true, state: state), AppAddress.stillConnecting)
            XCTAssertEqual(AppAddress.beforeConnected(ownerEnabled: false, state: state), AppAddress.signInFirst)
        }
        for state: NodeState in [.idle, .needsLogin(URL(string: "https://login.example/a")!), .awaitingApproval, .failed("x")] {
            XCTAssertEqual(AppAddress.beforeConnected(ownerEnabled: true, state: state), AppAddress.signInFirst)
        }
    }

    func testAddsHTTPSToABareHostAndKeepsPortAndPath() {
        XCTAssertEqual(AppAddress.url(from: "  alex-mac.tailabc123.ts.net:8443/app ")?.absoluteString,
                       "https://alex-mac.tailabc123.ts.net:8443/app")
        XCTAssertEqual(AppAddress.url(from: "HTTPS://example.com")?.host, "example.com")
    }

    func testRefusesInsecureAndIncompleteAddresses() {
        XCTAssertNil(AppAddress.url(from: "http://example.com"))
        XCTAssertNil(AppAddress.url(from: "https://"))
        XCTAssertNil(AppAddress.url(from: "example"))
        XCTAssertNil(AppAddress.url(from: ""))
    }

    func testAddsOnlyAddressesOnTheOwnersOwnTailnet() {
        let own = "tailabc123.ts.net"
        XCTAssertEqual(AppAddress.url(from: "coach.tailabc123.ts.net", ownerSuffix: own)?.absoluteString,
                       "https://coach.tailabc123.ts.net")
        XCTAssertEqual(AppAddress.url(from: "https://Coach.TailABC123.ts.net:8443/app", ownerSuffix: own)?.port, 8443)
        XCTAssertNil(AppAddress.url(from: "example.com", ownerSuffix: own))
        XCTAssertNil(AppAddress.url(from: "recorder.tail0000.ts.net", ownerSuffix: own), "another tailnet's Funnel name")
        XCTAssertNil(AppAddress.url(from: "tailabc123.ts.net.example.com", ownerSuffix: own))
        XCTAssertNil(AppAddress.url(from: "http://coach.tailabc123.ts.net", ownerSuffix: own))
        XCTAssertNil(AppAddress.url(from: "coach.tailabc123.ts.net", ownerSuffix: nil), "not signed in to their own computers yet")
        XCTAssertNil(AppAddress.url(from: "coach.tailabc123.ts.net", ownerSuffix: ""))
    }

    /// Re-adding a removed app takes just its name: the owner's tailnet completes it, for
    /// Add as for the button that enables it.
    func testAddAppCompletesABareName() {
        let own = "TailABC123.ts.net."
        XCTAssertEqual(AppAddress.url(from: " notes ", ownerSuffix: own)?.absoluteString, "https://notes.tailabc123.ts.net")
        XCTAssertEqual(AppAddress.url(from: "notes:8443/app", ownerSuffix: own)?.absoluteString, "https://notes.tailabc123.ts.net:8443/app")
        XCTAssertEqual(AppAddress.url(from: "notes", completingWith: own)?.host, "notes.tailabc123.ts.net")
        XCTAssertNil(AppAddress.url(from: "notes", ownerSuffix: nil), "no tailnet known yet")
        XCTAssertNil(AppAddress.url(from: "notes"))
        XCTAssertEqual(AppAddress.url(from: "notes.example.com", completingWith: own)?.host, "notes.example.com", "a full name stays")
    }
}

@MainActor
final class AppRegistryTests: XCTestCase {
    private func makeRegistry(_ dir: URL) -> AppRegistry {
        AppRegistry(directory: dir, session: { _ in nil }) // no network in tests
    }

    func testStartsEmptyAndPersistsChanges() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }

        let first = makeRegistry(dir)
        XCTAssertEqual(first.apps, [])
        let app = first.add(url: URL(string: "https://notes.example.com/")!)
        first.rename(app.id, to: "Notes")

        let second = makeRegistry(dir)
        XCTAssertEqual(second.apps.map(\.name), ["Notes"])
        XCTAssertEqual(second.apps[0].dataStoreID, app.dataStoreID)
    }

    /// An app's slug is kept only as the connector names one, from ovenlight.json, an invite or
    /// the saved list, so no computer can grow the file every launch reads.
    func testASlugTheConnectorWouldntNameIsNotSaved() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let longest = String(repeating: "a", count: 63)
        let kept = ["echo-board", "a", longest], dropped = ["Coach", "a b", "echo\n", "-a", "a_b", longest + "a"]
        func manifest(_ slug: String) throws -> String? {
            OvenlightManifest.parse(try JSONSerialization.data(withJSONObject: ["name": "A", "version": 1, "slug": slug]))?.slug
        }
        func saved(_ slug: String) throws -> String? {
            try JSONDecoder().decode(WebApp.self, from: JSONSerialization.data(withJSONObject: [
                "id": UUID().uuidString, "startURL": "https://a.tailabc123.ts.net/", "dataStoreID": UUID().uuidString, "slug": slug,
            ])).slug
        }
        let registry = makeRegistry(dir)
        func shared(_ slug: String) -> String? {
            registry.addShared(name: "A", host: "\(UUID().uuidString.lowercased()).taildef456.ts.net", slug: slug,
                               membershipID: "m1", sharedBy: "Riley")?.slug
        }
        for slug in kept { XCTAssertEqual([try manifest(slug), try saved(slug), shared(slug)], [slug, slug, slug]) }
        for slug in dropped { XCTAssertEqual([try manifest(slug), try saved(slug), shared(slug)], [nil, nil, nil], slug) }
    }

    /// Add App with an address already listed gives back the owner's app there, which then
    /// opens, rather than a second tile with its own empty storage. A shared app on that
    /// host is someone else's and doesn't count.
    func testAddingAnAppAlreadyListedOpensIt() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = makeRegistry(dir)
        registry.addShared(name: "Notes", host: "notes.tailabc123.ts.net", slug: "notes", membershipID: "m1", sharedBy: "Riley")
        let first = registry.add(url: URL(string: "https://notes.tailabc123.ts.net/")!)
        XCTAssertEqual(registry.apps.count, 2, "a shared app on the host isn't the owner's")
        let again = registry.add(url: URL(string: "https://Notes.TailABC123.ts.net/today")!)
        XCTAssertEqual(again.id, first.id)
        XCTAssertEqual(registry.apps.count, 2)
    }

    func testDiscoveredAppsPersistAndRemovedOnesStayRemoved() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let coach = DiscoveredApp(host: "interview-coach.tailabc123.ts.net",
                                  manifest: OvenlightManifest(name: "Interview Coach", icon: "/icon-512.png", version: 1))

        let registry = makeRegistry(dir)
        await registry.mergeDiscovered([coach])
        XCTAssertEqual(registry.apps.map(\.name), ["Interview Coach"])
        XCTAssertTrue(registry.apps[0].discovered)
        await registry.remove([registry.apps[0].id])
        await registry.mergeDiscovered([coach])
        XCTAssertEqual(registry.apps, [])

        let reopened = makeRegistry(dir)
        await reopened.mergeDiscovered([coach])
        XCTAssertEqual(reopened.apps, [], "a removed app must not come back after relaunch")
        reopened.add(url: URL(string: "https://interview-coach.tailabc123.ts.net/")!)
        XCTAssertEqual(reopened.apps.count, 1, "adding it by hand brings it back")
    }

    func testRemovedHostsAreSavedEvenWhenTheAppsCantBe() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = makeRegistry(dir)
        let app = registry.add(url: URL(string: "https://notes.tailabc123.ts.net/")!)
        let file = dir.appendingPathComponent("apps.json")
        try FileManager.default.removeItem(at: file)
        try FileManager.default.createDirectory(at: file, withIntermediateDirectories: false) // nothing can be written there

        await registry.remove([app.id])
        let dismissed = try JSONDecoder().decode([String].self, from: Data(contentsOf: dir.appendingPathComponent("dismissed-hosts.json")))
        XCTAssertEqual(dismissed, ["notes.tailabc123.ts.net"])
    }

    func testSigningOutRemovesTheAppsFoundOnYourComputers() async throws {
        // The launch's sweep removes stores no app of the host's own uses: one overlapping this
        // test's removal can leave the store listed until the next launch.
        try await waitOutTheLaunchSweep()
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let defaults = UserDefaults.standard
        let keys = ["ownTailnetEnabled", MembershipNode.ownerSuffixKey, NodeManager.signOutPendingKey, NodeManager.hostNameKey]
        let saved = keys.map { defaults.object(forKey: $0) }
        defer { for (key, value) in zip(keys, saved) { defaults.set(value, forKey: key) } }
        let nodes = NodeManager.shared
        let registry = makeRegistry(dir)
        let hook = nodes.onOwnerForgotten
        var forgettingWhenForgotten: Bool?
        nodes.onOwnerForgotten = {
            forgettingWhenForgotten = nodes.owner.forgetting
            await registry.removeDiscovered()
        }
        defer { nodes.onOwnerForgotten = hook }
        // Signing out deletes the owner's node state: the test host's own waits aside.
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }

        let coach = DiscoveredApp(host: "interview-coach.tailabc123.ts.net",
                                  manifest: OvenlightManifest(name: "Interview Coach", version: 1))
        let recipes = DiscoveredApp(host: "recipe-box.tailabc123.ts.net", manifest: OvenlightManifest(name: "Recipe Box", version: 1))
        await registry.mergeDiscovered([coach, recipes])
        await registry.remove([try XCTUnwrap(registry.apps.first { $0.name == "Recipe Box" }).id])
        let handAdded = registry.add(url: URL(string: "https://notes.tailabc123.ts.net/")!)
        let shared = try XCTUnwrap(registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board",
                                                      membershipID: "m1", sharedBy: "Riley"))
        let found = try XCTUnwrap(registry.apps.first(where: \.discovered))
        let cookie = try XCTUnwrap(HTTPCookie(properties: [.domain: coach.host, .path: "/", .name: "session", .value: "1"]))
        await WKWebsiteDataStore(forIdentifier: found.dataStoreID).httpCookieStore.setCookie(cookie)
        func stores() async -> [UUID] {
            await withCheckedContinuation { continuation in
                WKWebsiteDataStore.fetchAllDataStoreIdentifiers { continuation.resume(returning: $0) }
            }
        }
        let before = await stores()
        XCTAssertTrue(before.contains(found.dataStoreID))

        defaults.set("old-device-name", forKey: NodeManager.hostNameKey)
        await nodes.disableOwner()
        XCTAssertNil(defaults.string(forKey: NodeManager.hostNameKey), "the next sign-in picks a new device name")
        XCTAssertFalse(nodes.owner.forgetting, "signing in again can start it")
        XCTAssertEqual(registry.apps.map(\.id), [handAdded.id, shared.id])
        XCTAssertEqual(nodes.discovered, [], "what the node found goes with it, so nothing merges it back")
        // A store can come back after its removal reports success (see `removeDataStores`). To see
        // this fail, keep the rounds' pauses and drop only their removals: with no rounds at all
        // there's nothing to wait for, and the listing is read before any store comes back.
        await registry.removalRounds?.value
        let after = await stores()
        XCTAssertFalse(after.contains(found.dataStoreID), "its data store is deleted")

        await registry.mergeDiscovered([coach, recipes])
        XCTAssertEqual(registry.apps.filter(\.discovered).map(\.name), ["Interview Coach", "Recipe Box"],
                       "signing in again finds them all")

        // Apps found before an earlier version's Sign Out, which kept them, stay at launch.
        try FileManager.default.createDirectory(at: state, withIntermediateDirectories: true)
        await nodes.finishSignOut()
        XCTAssertEqual(registry.apps.filter(\.discovered).count, 2)

        // Ovenlight quit during a Sign Out: launch finishes it.
        UserDefaults.standard.set(true, forKey: NodeManager.signOutPendingKey)
        await nodes.finishSignOut()
        XCTAssertFalse(FileManager.default.fileExists(atPath: state.path), "its login doesn't come back")
        XCTAssertEqual(registry.apps.map(\.id), [handAdded.id, shared.id])
        XCTAssertEqual(forgettingWhenForgotten, true, "the node logs out and forgets first, as a Sign Out does")
        XCTAssertFalse(nodes.owner.forgetting, "and may start again after")
    }

    /// The launch's sweep removes the data stores no app uses, and keeps the ones an app does.
    func testTheSweepRemovesOnlyTheStoresNoAppUses() async throws {
        // The test host's own registry, which the launch swept: sweeping it again takes nothing
        // else the launch's sweep wouldn't, and nothing of the host's.
        try await waitOutTheLaunchSweep()
        let registry = try XCTUnwrap(GuestManager.shared.registry, "the test host's launcher set it")
        XCTAssertTrue(registry.readInFull)
        let app = registry.add(url: URL(string: "https://\(UUID().uuidString.lowercased()).tailabc123.ts.net/")!)
        addTeardownBlock { @MainActor in await registry.remove([app.id], dismissing: false) }
        let unused = UUID()
        let cookie = try XCTUnwrap(HTTPCookie(properties: [.domain: app.host, .path: "/", .name: "session", .value: "1"]))
        _ = WKWebsiteDataStore.default()
        for id in [app.dataStoreID, unused] { await WKWebsiteDataStore(forIdentifier: id).httpCookieStore.setCookie(cookie) }
        // A store just made opens its tracking-prevention database later, which would make a
        // removed folder again (see `removeDataStores`). The launch's sweep meets settled stores.
        let deadline = ContinuousClock.now + .seconds(10)
        while !storeFolders(unused).joined().contains("observations.db"), ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(200))
        }
        await registry.sweepUnusedDataStores()
        let after: [UUID] = await withCheckedContinuation { continuation in
            WKWebsiteDataStore.fetchAllDataStoreIdentifiers { continuation.resume(returning: $0) }
        }
        XCTAssertTrue(after.contains(app.dataStoreID), "the app's store went")
        XCTAssertFalse(after.contains(unused), "the unused store stayed")
    }

    /// A page's cookie, written as its app is removed, brings no store folder back.
    func testACookieWrittenAsItsAppGoesLeavesNoStore() async throws {
        // The launch's sweep removes stores no app of the host's own uses.
        try await waitOutTheLaunchSweep()
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = makeRegistry(dir)
        let app = registry.add(url: URL(string: "https://notes.tailabc123.ts.net/")!)
        _ = WKWebsiteDataStore.default()
        var webView: WKWebView? = {
            let configuration = WKWebViewConfiguration()
            configuration.websiteDataStore = WKWebsiteDataStore(forIdentifier: app.dataStoreID)
            return WKWebView(frame: .zero, configuration: configuration)
        }()
        webView?.loadHTMLString("<script>document.cookie = 'session=1; max-age=3600'</script>", baseURL: app.startURL)
        let deadline = ContinuousClock.now + .seconds(15)
        var cookies = ""
        while !cookies.contains("session=1"), ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(50))
            cookies = (try? await webView?.evaluateJavaScript("document.cookie") as? String) ?? ""
        }
        XCTAssertEqual(cookies, "session=1", "the page set no cookie")
        webView = nil
        await registry.remove([app.id])
        await registry.removalRounds?.value
        XCTAssertEqual(storeFolders(app.dataStoreID), [], "a store folder stayed")
        for _ in 0..<60 {
            try await Task.sleep(for: .milliseconds(500))
            let found = storeFolders(app.dataStoreID)
            guard found.isEmpty else { return XCTFail("a store folder came back: \(found)") }
        }
    }

    /// The folders anywhere in Ovenlight's Library named by a data store's identifier, each as
    /// what it holds: names relative to the folder, and file sizes.
    private func storeFolders(_ id: UUID) -> [String] {
        let library = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask)[0]
        let keys: [URLResourceKey] = [.isDirectoryKey, .fileSizeKey]
        func entries(_ dir: URL) -> [URL] {
            FileManager.default.enumerator(at: dir, includingPropertiesForKeys: keys)?.compactMap { $0 as? URL } ?? []
        }
        func isFolder(_ url: URL) -> Bool { (try? url.resourceValues(forKeys: [.isDirectoryKey]))?.isDirectory == true }
        return entries(library)
            .filter { $0.lastPathComponent.lowercased() == id.uuidString.lowercased() && isFolder($0) }
            .map { folder in
                let held = entries(folder).map { url in
                    let name = url.path.replacingOccurrences(of: folder.path + "/", with: "")
                    return isFolder(url) ? name + "/" : "\(name) \((try? url.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0)"
                }
                return held.isEmpty ? "an empty folder" : held.joined(separator: ", ")
            }
    }

    /// A Sign Out before 1.1.0 left the owner's name behind with no node state, which the launch
    /// has nothing to finish for. Use My Own Computers then starts the owner's node under a new
    /// name, so the next sign-in doesn't show up as the device it was before.
    func testATapAfterAnOldSignOutStartsTheOwnersNodeUnderANewName() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let defaults = UserDefaults.standard
        let keys = ["ownTailnetEnabled", "controlURL", MembershipNode.ownerSuffixKey, NodeManager.signOutPendingKey, NodeManager.hostNameKey]
        let saved = keys.map { defaults.object(forKey: $0) }
        defer { for (key, value) in zip(keys, saved) { defaults.set(value, forKey: key) } }
        let nodes = NodeManager.shared
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }
        let hook = nodes.onOwnerForgotten
        nodes.onOwnerForgotten = {}
        defer { nodes.onOwnerForgotten = hook }
        defaults.removeObject(forKey: "ownTailnetEnabled")
        defaults.removeObject(forKey: NodeManager.signOutPendingKey)
        defaults.set("http://127.0.0.1:9", forKey: "controlURL")
        defaults.set("old-device-name", forKey: NodeManager.hostNameKey)
        nodes.pretend(ownerEnabled: NodeManager.savedOwnerMode())

        await nodes.finishSignOut()
        nodes.enableOwner()
        // What the owner's node reads as it starts (`NodeManager.init`).
        let name = NodeManager.hostName
        await nodes.owner.ensureRunning()
        XCTAssertTrue(nodes.owner.isRunning)
        XCTAssertNotEqual(name, "old-device-name", "the node started under the old name")
        XCTAssertEqual(NodeManager.hostName, name, "the new name is kept for its next start")
        await nodes.disableOwner()
    }

    /// Use My Own Computers tapped while launch finishes a Sign Out: the node it couldn't
    /// start then, during the forget, starts once the forget is done, as after a Sign Out.
    func testTurningOnYourComputersDuringALaunchSignOutStartsTheOwnersNode() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let defaults = UserDefaults.standard
        let keys = ["ownTailnetEnabled", MembershipNode.ownerSuffixKey, NodeManager.signOutPendingKey]
        let saved = keys.map { defaults.object(forKey: $0) }
        defer { for (key, value) in zip(keys, saved) { defaults.set(value, forKey: key) } }
        let nodes = NodeManager.shared
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }
        let hook = nodes.onOwnerForgotten
        defer { nodes.onOwnerForgotten = hook }
        nodes.onOwnerForgotten = {
            // The tap, and the start it tries while the node is still forgetting.
            nodes.enableOwner()
            XCTAssertFalse(defaults.bool(forKey: "ownTailnetEnabled"), "a force quit now would bring back the old login")
            XCTAssertTrue(defaults.bool(forKey: NodeManager.signOutPendingKey))
            try? await Task.sleep(for: .seconds(1))
        }

        defaults.removeObject(forKey: "ownTailnetEnabled")
        defaults.set(true, forKey: NodeManager.signOutPendingKey)
        await nodes.finishSignOut()
        let running = nodes.owner.isRunning
        XCTAssertTrue(defaults.bool(forKey: "ownTailnetEnabled"), "the end of the Sign Out saves the tap")
        XCTAssertFalse(defaults.bool(forKey: NodeManager.signOutPendingKey))
        nodes.onOwnerForgotten = {}
        await nodes.disableOwner()
        XCTAssertTrue(running)
    }

    /// Use a Different Account, from the approval wait, signs out as Sign Out does, with owner
    /// mode kept on through it: the Connect card comes back, not the welcome screen, and the
    /// owner's node starts afresh for the new sign-in.
    func testUsingADifferentAccountSignsOutAndKeepsYourComputersOn() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let defaults = UserDefaults.standard
        let keys = ["ownTailnetEnabled", "controlURL", MembershipNode.ownerSuffixKey, NodeManager.signOutPendingKey, NodeManager.enableAfterSignOutKey]
        let saved = keys.map { defaults.object(forKey: $0) }
        defer { for (key, value) in zip(keys, saved) { defaults.set(value, forKey: key) } }
        let nodes = NodeManager.shared
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }
        let hook = nodes.onOwnerForgotten
        defer { nodes.onOwnerForgotten = hook }
        var during: (on: Bool, saved: Bool, pending: Bool)?
        nodes.onOwnerForgotten = {
            during = (nodes.ownerEnabled, defaults.bool(forKey: "ownTailnetEnabled"), defaults.bool(forKey: NodeManager.signOutPendingKey))
        }
        defaults.set("http://127.0.0.1:9", forKey: "controlURL")
        defaults.set(true, forKey: "ownTailnetEnabled")
        defaults.removeObject(forKey: NodeManager.signOutPendingKey)
        nodes.pretend(ownerEnabled: true)

        await nodes.useDifferentAccount()
        XCTAssertEqual(during?.on, true, "the welcome screen showed during the Sign Out")
        XCTAssertEqual(during?.saved, false, "a force quit now would bring back the old login")
        XCTAssertEqual(during?.pending, true)
        let running = nodes.owner.isRunning
        XCTAssertTrue(nodes.ownerEnabled)
        XCTAssertTrue(defaults.bool(forKey: "ownTailnetEnabled"), "the end of the Sign Out saves owner mode")
        XCTAssertFalse(defaults.bool(forKey: NodeManager.signOutPendingKey))
        nodes.onOwnerForgotten = {}
        await nodes.disableOwner()
        XCTAssertTrue(running, "the owner's node didn't start again for the new sign-in")
    }

    /// Use My Own Computers tapped during a Sign Out that a force quit cut short: the launch
    /// that finishes the Sign Out turns it on, so the tap isn't lost.
    func testATapDuringASignOutAForceQuitCutShortIsKept() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let defaults = UserDefaults.standard
        let keys = ["ownTailnetEnabled", MembershipNode.ownerSuffixKey, NodeManager.signOutPendingKey, NodeManager.enableAfterSignOutKey]
        let saved = keys.map { defaults.object(forKey: $0) }
        defer { for (key, value) in zip(keys, saved) { defaults.set(value, forKey: key) } }
        let nodes = NodeManager.shared
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }
        let hook = nodes.onOwnerForgotten
        defer { nodes.onOwnerForgotten = hook }
        var tapped: Bool?
        nodes.onOwnerForgotten = {
            nodes.enableOwner()
            tapped = defaults.bool(forKey: NodeManager.enableAfterSignOutKey)
        }
        defaults.removeObject(forKey: "ownTailnetEnabled")
        defaults.set(true, forKey: NodeManager.signOutPendingKey)
        await nodes.finishSignOut()
        XCTAssertEqual(tapped, true, "the tap is saved for the launch that finishes the Sign Out")

        // A force quit then, and the launch after it.
        nodes.onOwnerForgotten = {}
        defaults.removeObject(forKey: "ownTailnetEnabled")
        defaults.set(true, forKey: NodeManager.signOutPendingKey)
        defaults.set(true, forKey: NodeManager.enableAfterSignOutKey)
        nodes.pretend(ownerEnabled: NodeManager.savedOwnerMode())
        await nodes.finishSignOut()
        XCTAssertTrue(nodes.ownerEnabled)
        XCTAssertTrue(defaults.bool(forKey: "ownTailnetEnabled"), "the tap is kept")
        XCTAssertFalse(defaults.bool(forKey: NodeManager.enableAfterSignOutKey))
        await nodes.disableOwner()
        XCTAssertFalse(nodes.ownerEnabled)
    }

    /// A launch reads the saved switch and the saved login together (`savedOwnerMode`). A
    /// back-out writes neither, so Ovenlight quit anywhere in an attempt or a back-out leaves the
    /// switch on with a login, owner mode on, or with none, which goes with no logout.
    /// A restored iPhone brings back the switch and the tailnet's name, but no login: both go,
    /// so a phone that never signed in doesn't read as signed in before.
    func testALaunchWithNoSavedLoginForgetsTheSavedTailnet() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }
        defaults.set(true, forKey: "ownTailnetEnabled")
        defaults.set("tail1234.ts.net", forKey: MembershipNode.ownerSuffixKey)
        XCTAssertFalse(NodeManager.savedOwnerMode(defaults))
        XCTAssertNil(defaults.string(forKey: MembershipNode.ownerSuffixKey), "the restored tailnet stayed")
    }

    func testALaunchReadsTheSwitchAndTheSavedLoginTogether() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }
        defer { try? FileManager.default.removeItem(at: state) }
        let file = state.appendingPathComponent("tailscaled.state")
        let profiles = Data("{}".utf8).base64EncodedString()
        func save(_ json: String) throws {
            try FileManager.default.createDirectory(at: state, withIntermediateDirectories: true)
            try Data(json.utf8).write(to: file)
        }
        let login = #"{"_machinekey":"\#(profiles)","_profiles":"\#(profiles)"}"#

        // The switch on with a login: owner mode on, nothing deleted.
        try save(login)
        defaults.set(true, forKey: "ownTailnetEnabled")
        XCTAssertTrue(NodeManager.savedOwnerMode(defaults))
        XCTAssertTrue(FileManager.default.fileExists(atPath: file.path))
        XCTAssertTrue(defaults.bool(forKey: "ownTailnetEnabled"))

        // The switch on with no login, a machine key only or no state at all: both go.
        for keyless in [#"{"_machinekey":"\#(profiles)"}"#, nil] {
            if let keyless { try save(keyless) }
            defaults.set(true, forKey: "ownTailnetEnabled")
            XCTAssertFalse(NodeManager.savedOwnerMode(defaults))
            XCTAssertFalse(FileManager.default.fileExists(atPath: state.path), "the state stayed")
            XCTAssertNil(defaults.object(forKey: "ownTailnetEnabled"), "the switch stayed on")
        }

        // The switch off: as before, a login on disk untouched (`finishSignOut` has a Sign Out's).
        try save(login)
        defaults.set(false, forKey: "ownTailnetEnabled")
        XCTAssertFalse(NodeManager.savedOwnerMode(defaults))
        XCTAssertTrue(FileManager.default.fileExists(atPath: file.path))
    }

    /// A Sign Out a force quit cut short between its mark and owner mode going (`disableOwner`):
    /// the launch that finishes it leaves owner mode off.
    func testASignOutMarkedWithOwnerModeOnFinishesWithOwnerModeOff() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let defaults = UserDefaults.standard
        let keys = ["ownTailnetEnabled", MembershipNode.ownerSuffixKey, NodeManager.signOutPendingKey, NodeManager.enableAfterSignOutKey]
        let saved = keys.map { defaults.object(forKey: $0) }
        defer { for (key, value) in zip(keys, saved) { defaults.set(value, forKey: key) } }
        let nodes = NodeManager.shared
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }
        let hook = nodes.onOwnerForgotten
        defer { nodes.onOwnerForgotten = hook }
        var forgotten = 0
        nodes.onOwnerForgotten = { forgotten += 1 }

        // The saved login, and owner mode as the launch read it.
        try FileManager.default.createDirectory(at: state, withIntermediateDirectories: true)
        defaults.set(true, forKey: "ownTailnetEnabled")
        defaults.set(true, forKey: NodeManager.signOutPendingKey)
        defaults.removeObject(forKey: NodeManager.enableAfterSignOutKey)
        nodes.pretend(ownerEnabled: NodeManager.savedOwnerMode())
        XCTAssertTrue(nodes.ownerEnabled)
        await nodes.finishSignOut()
        XCTAssertEqual(forgotten, 1)
        XCTAssertFalse(FileManager.default.fileExists(atPath: state.path), "the saved login didn't log out")
        XCTAssertFalse(nodes.owner.isRunning, "a node started for a tap nobody made")
        XCTAssertFalse(nodes.ownerEnabled)
        XCTAssertFalse(defaults.bool(forKey: "ownTailnetEnabled"))
        XCTAssertFalse(defaults.bool(forKey: NodeManager.signOutPendingKey))
    }

    /// A Sign Out a force quit cut short, with the owner's node down: the launch that finishes
    /// it starts the node from its saved login, to tell the computers through it, before the
    /// logout (`testASignOutWaitsForTheOwnersNodeToComeUp` has the removals wait for it).
    func testALaunchFinishingASignOutBringsTheOwnersNodeUpFirst() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let defaults = UserDefaults.standard
        let keys = ["ownTailnetEnabled", MembershipNode.ownerSuffixKey, NodeManager.signOutPendingKey, NodeManager.enableAfterSignOutKey]
        let saved = keys.map { defaults.object(forKey: $0) }
        defer { for (key, value) in zip(keys, saved) { defaults.set(value, forKey: key) } }
        let nodes = NodeManager.shared
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }
        let (hook, logout, apps) = (nodes.onOwnerForgotten, nodes.owner.sendLogout, nodes.owner.launcherApps)
        defer { (nodes.onOwnerForgotten, nodes.owner.sendLogout, nodes.owner.launcherApps) = (hook, logout, apps) }
        nodes.owner.sendLogout = { _ in }
        var states: [NodeState] = []
        let watch = nodes.owner.$state.sink { states.append($0) }
        defer { watch.cancel() }
        // The removals read the apps once they start: the node is up by then, not only by the end.
        var startedBeforeRemovals: Bool?
        nodes.owner.launcherApps = {
            if startedBeforeRemovals == nil { startedBeforeRemovals = states.contains(.starting) }
            return []
        }
        var startedFirst: Bool?
        nodes.onOwnerForgotten = { startedFirst = states.contains(.starting) }

        // What the force quit left: the mark and the node's saved login, with no node up.
        try FileManager.default.createDirectory(at: state, withIntermediateDirectories: true)
        try Data(#"{"_profiles":"e30="}"#.utf8).write(to: state.appendingPathComponent("tailscaled.state"))
        defaults.removeObject(forKey: "ownTailnetEnabled")
        defaults.removeObject(forKey: NodeManager.enableAfterSignOutKey)
        defaults.set(true, forKey: NodeManager.signOutPendingKey)
        nodes.pretend(ownerEnabled: NodeManager.savedOwnerMode())
        XCTAssertFalse(nodes.owner.isRunning)
        await nodes.finishSignOut()
        XCTAssertEqual(startedBeforeRemovals, true, "the removals began with the node down")
        XCTAssertEqual(startedFirst, true, "the node came up only to log out, with nothing to tell the computers through")
        XCTAssertFalse(FileManager.default.fileExists(atPath: state.path), "the saved login didn't log out")
        XCTAssertFalse(nodes.owner.isRunning)
        XCTAssertFalse(defaults.bool(forKey: NodeManager.signOutPendingKey))
    }

    /// Use My Own Computers tapped while a Sign Out still tells the computers to forget this
    /// iPhone, before its node logs out: a force quit then leaves the Sign Out's mark and the
    /// tap (`testATapDuringASignOutAForceQuitCutShortIsKept` relaunches from there). A tap at a
    /// launch, before the Sign Out a force quit cut short finishes, waits for it too.
    func testATapWhileASignOutTellsTheComputersWaitsForItsEnd() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let defaults = UserDefaults.standard
        let keys = ["ownTailnetEnabled", MembershipNode.ownerSuffixKey, NodeManager.signOutPendingKey, NodeManager.enableAfterSignOutKey]
        let saved = keys.map { defaults.object(forKey: $0) }
        defer { for (key, value) in zip(keys, saved) { defaults.set(value, forKey: key) } }
        let nodes = NodeManager.shared
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }
        let (hook, apps) = (nodes.onOwnerForgotten, nodes.owner.launcherApps)
        defer { (nodes.onOwnerForgotten, nodes.owner.launcherApps) = (hook, apps) }
        var forgotten = 0
        nodes.onOwnerForgotten = { forgotten += 1 }
        // What a force quit would leave, as the tap lands while the computers are told.
        var atTap: [Any?]?
        var forgettingAtTap: Bool?
        nodes.owner.launcherApps = {
            if atTap == nil {
                forgettingAtTap = nodes.owner.forgetting
                nodes.enableOwner()
                atTap = keys.map { defaults.object(forKey: $0) }
            }
            return []
        }
        await nodes.disableOwner()
        let left = try XCTUnwrap(atTap)
        XCTAssertEqual(forgettingAtTap, false, "the node was already logging out")
        XCTAssertEqual(left[0] as? Bool ?? false, false, "a force quit now would bring back the old login")
        XCTAssertEqual(left[2] as? Bool, true, "a force quit now would lose the Sign Out")
        XCTAssertEqual(left[3] as? Bool, true, "a force quit now would lose the tap")

        // A tap at a launch before it finishes the Sign Out a force quit cut short.
        nodes.owner.launcherApps = { [] }
        defaults.removeObject(forKey: "ownTailnetEnabled")
        defaults.set(true, forKey: NodeManager.signOutPendingKey)
        nodes.pretend(ownerEnabled: NodeManager.savedOwnerMode())
        nodes.enableOwner()
        forgotten = 0
        await nodes.finishSignOut()
        XCTAssertEqual(forgotten, 1, "the tap kept the old login")
        XCTAssertTrue(nodes.ownerEnabled)
        XCTAssertTrue(defaults.bool(forKey: "ownTailnetEnabled"))
        nodes.onOwnerForgotten = {}
        await nodes.disableOwner()
        XCTAssertFalse(nodes.ownerEnabled)
    }

    /// Use My Own Computers tapped during a Sign Out, then a force quit between the end's
    /// writes: the mark is gone with no sign-in saved, so the launch after it shows the welcome
    /// (`savedOwnerMode`).
    func testATapDuringASignOutThenAForceQuitAtItsEndLeavesTheWelcome() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let defaults = UserDefaults.standard
        let keys = ["ownTailnetEnabled", MembershipNode.ownerSuffixKey, NodeManager.signOutPendingKey, NodeManager.enableAfterSignOutKey]
        let saved = keys.map { defaults.object(forKey: $0) }
        defer { for (key, value) in zip(keys, saved) { defaults.set(value, forKey: key) } }
        let nodes = NodeManager.shared
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }
        let hook = nodes.onOwnerForgotten
        defer { nodes.onOwnerForgotten = hook }
        var ending = false
        nodes.onOwnerForgotten = {
            nodes.enableOwner()
            ending = true
        }
        // What a force quit would leave once the first of the mark and the tap is gone.
        var cut: [Any?]?
        let observer = NotificationCenter.default.addObserver(forName: UserDefaults.didChangeNotification, object: nil, queue: nil) { _ in
            MainActor.assumeIsolated {
                guard ending, cut == nil else { return }
                if !defaults.bool(forKey: NodeManager.signOutPendingKey) || !defaults.bool(forKey: NodeManager.enableAfterSignOutKey) {
                    cut = keys.map { defaults.object(forKey: $0) }
                }
            }
        }
        defer { NotificationCenter.default.removeObserver(observer) }
        await nodes.disableOwner()
        let left = try XCTUnwrap(cut)

        // The launch after that force quit.
        nodes.onOwnerForgotten = {}
        ending = false
        await nodes.owner.stop()
        for (key, value) in zip(keys, left) { defaults.set(value, forKey: key) }
        XCTAssertFalse(defaults.bool(forKey: NodeManager.signOutPendingKey))
        nodes.pretend(ownerEnabled: NodeManager.savedOwnerMode())
        await nodes.finishSignOut()
        XCTAssertFalse(nodes.ownerEnabled, "the launch didn't show the welcome")
        XCTAssertFalse(defaults.bool(forKey: "ownTailnetEnabled"))
        XCTAssertFalse(nodes.owner.isRunning)
    }

    /// Use My Own Computers tapped during a Sign Out ends with the owner's node started: one
    /// tapped while the computers are told, and one tapped with a Sign Out left unfinished
    /// (Ovenlight launched before the first unlock), which the tap finishes first.
    func testATapDuringASignOutEndsWithTheOwnersNodeStarted() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let defaults = UserDefaults.standard
        let keys = ["ownTailnetEnabled", MembershipNode.ownerSuffixKey, NodeManager.signOutPendingKey, NodeManager.enableAfterSignOutKey]
        let saved = keys.map { defaults.object(forKey: $0) }
        defer { for (key, value) in zip(keys, saved) { defaults.set(value, forKey: key) } }
        let nodes = NodeManager.shared
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }
        let (hook, apps) = (nodes.onOwnerForgotten, nodes.owner.launcherApps)
        defer { (nodes.onOwnerForgotten, nodes.owner.launcherApps) = (hook, apps) }
        var forgotten = 0
        nodes.onOwnerForgotten = { forgotten += 1 }
        var tapped = false
        nodes.owner.launcherApps = {
            if !tapped {
                tapped = true
                nodes.enableOwner()
            }
            return []
        }
        await nodes.disableOwner()
        XCTAssertTrue(nodes.owner.isRunning, "the node didn't start after the Sign Out")

        var reached = false
        nodes.owner.launcherApps = {
            reached = true
            return []
        }
        nodes.pretend(ownerEnabled: false)
        await nodes.owner.stop()
        defaults.removeObject(forKey: "ownTailnetEnabled")
        defaults.set(true, forKey: NodeManager.signOutPendingKey)
        forgotten = 0
        nodes.enableOwner()
        for _ in 0..<1000 where !reached { await Task.yield() }
        XCTAssertTrue(reached, "the tap didn't start finishing the Sign Out")
        // Joins the one the tap started, and returns at its end.
        await nodes.finishSignOut()
        XCTAssertEqual(forgotten, 1, "the tap didn't finish the Sign Out left unfinished")
        XCTAssertTrue(nodes.owner.isRunning, "the node didn't start after it")
        XCTAssertTrue(defaults.bool(forKey: "ownTailnetEnabled"))
        nodes.onOwnerForgotten = {}
        await nodes.disableOwner()
    }

    func testAMissingFileIsEmptyAndSaves() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = makeRegistry(dir)
        XCTAssertFalse(registry.loadFailed)
        registry.add(url: URL(string: "https://notes.example.com/")!)
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir.appendingPathComponent("apps.json").path))
        let unknown = UUID()
        XCTAssertEqual(registry.unusedDataStores(among: [registry.apps[0].dataStoreID, unknown]), [unknown])
    }

    /// A removal whose list didn't save keeps the app's data store, since the next launch lists the
    /// app again; once a later save drops it, the launch sweep deletes the store. A removal that
    /// saved deletes it at once.
    func testRemoveKeepsTheStoreWhenTheListDidNotSave() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = makeRegistry(dir)
        // A store's person record goes only with the store, at once (`removeDataStores`), so it
        // shows whether the store went. The launch's sweep takes any record no app of the host's
        // own uses, so the records come after it.
        try await waitOutTheLaunchSweep()
        var records: [UUID] = []
        defer { for id in records { CopyStore.shared.removePerson(of: id) } }
        func record(_ app: WebApp) {
            records.append(app.dataStoreID)
            CopyStore.shared.see("guest:p-sam", for: app.dataStoreID)
        }
        let notes = registry.add(url: URL(string: "https://notes.tailabc123.ts.net/")!)
        record(notes)
        let file = dir.appendingPathComponent("apps.json")
        try FileManager.default.removeItem(at: file)
        // Nothing can be written there: a write's rename can't replace a folder that holds one.
        try FileManager.default.createDirectory(at: file.appendingPathComponent("held"), withIntermediateDirectories: true)
        await registry.remove([notes.id])
        XCTAssertEqual(CopyStore.shared.person(of: notes.dataStoreID), "guest:p-sam", "the list didn't save")

        try FileManager.default.removeItem(at: file)
        let chores = registry.add(url: URL(string: "https://chores.tailabc123.ts.net/")!)
        record(chores)
        let relaunched = makeRegistry(dir)
        XCTAssertEqual(relaunched.apps.map(\.host), ["chores.tailabc123.ts.net"])
        XCTAssertEqual(relaunched.unusedDataStores(among: [notes.dataStoreID, chores.dataStoreID]), [notes.dataStoreID],
                       "the sweep after a save that dropped it")

        await relaunched.remove([chores.id])
        XCTAssertNil(CopyStore.shared.person(of: chores.dataStoreID), "a removal that saved")
    }

    /// Removing several apps at once clears every one's data before any store's removal is
    /// retried: a store still in use holds back no other app's data, and its removal is retried
    /// once it comes free.
    func testRemovingSeveralAppsClearsEachBeforeRetryingAny() async throws {
        // The launch's sweep takes any store or record no app of the host's own uses.
        try await waitOutTheLaunchSweep()
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = makeRegistry(dir)
        await registry.mergeDiscovered([
            DiscoveredApp(host: "recipe-box.tailabc123.ts.net", manifest: OvenlightManifest(name: "Recipe Box", version: 1)),
            DiscoveredApp(host: "interview-coach.tailabc123.ts.net", manifest: OvenlightManifest(name: "Interview Coach", version: 1)),
        ])
        let found = registry.apps.filter(\.discovered)
        XCTAssertEqual(found.count, 2)
        let (first, second) = (try XCTUnwrap(found.first), try XCTUnwrap(found.last))
        for app in found { CopyStore.shared.see("guest:p-sam", for: app.dataStoreID) }
        defer { for app in found { CopyStore.shared.removePerson(of: app.dataStoreID) } }
        // The first app's store stays in use, as behind a page still closing, so its removal fails
        // and is retried.
        var held: WKWebsiteDataStore? = WKWebsiteDataStore(forIdentifier: first.dataStoreID)
        let cookie = try XCTUnwrap(HTTPCookie(properties: [.domain: first.host, .path: "/", .name: "session", .value: "1"]))
        await held?.httpCookieStore.setCookie(cookie)
        let removal = Task { await registry.removeDiscovered() }
        // The second app's data goes before the first store's retries end: they can't end while
        // the store is held, so its removal comes free only once the second app's data is gone.
        for _ in 0..<3000 where CopyStore.shared.person(of: second.dataStoreID) != nil {
            try await Task.sleep(for: .milliseconds(20))
        }
        XCTAssertNil(CopyStore.shared.person(of: second.dataStoreID), "the second app's data stayed")
        held = nil
        await removal.value
        func stores() async -> [UUID] {
            await withCheckedContinuation { continuation in
                WKWebsiteDataStore.fetchAllDataStoreIdentifiers { continuation.resume(returning: $0) }
            }
        }
        // A store can come back after its removal reports success (see `removeDataStores`).
        await registry.removalRounds?.value
        let after = await stores()
        XCTAssertFalse(after.contains(first.dataStoreID), "the first store's retries ended before the second app's data went")
    }

    func testAnUnreadableFileIsNeverSavedOverOrSwept() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let file = dir.appendingPathComponent("apps.json")
        let corrupt = Data("{\"truncated".utf8)
        try corrupt.write(to: file)

        let registry = makeRegistry(dir)
        XCTAssertTrue(registry.loadFailed)
        XCTAssertEqual(registry.unusedDataStores(among: [UUID()]), [], "every store would look unused")
        registry.add(url: URL(string: "https://notes.example.com/")!)
        XCTAssertEqual(try Data(contentsOf: file), corrupt, "nothing is saved over the file")

        // Once the file reads (after the first unlock), the reload replaces the guesswork.
        let saved = makeRegistry(FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString))
        saved.add(url: URL(string: "https://coach.example.com/")!)
        try JSONEncoder().encode(saved.apps).write(to: file)
        registry.reloadIfFailed()
        XCTAssertFalse(registry.loadFailed)
        XCTAssertEqual(registry.apps, saved.apps)
    }

    func testDecodesEachAppOnItsOwnAndFillsInWhatsMissing() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let json = """
        [{"id": "\(UUID())", "startURL": "https://coach.tailabc123.ts.net/", "dataStoreID": "\(UUID())",
          "name": "Coach", "themeColorHex": 7, "futureField": {"a": 1}},
         {"name": "No ID", "startURL": "https://broken.example.com/"},
         "not an app"]
        """
        try Data(json.utf8).write(to: dir.appendingPathComponent("apps.json"))
        let registry = makeRegistry(dir)
        XCTAssertFalse(registry.loadFailed)
        XCTAssertEqual(registry.apps.map(\.name), ["Coach"])
        XCTAssertNil(registry.apps[0].themeColorHex)
        XCTAssertFalse(registry.apps[0].discovered || registry.apps[0].isNew)

        // What it couldn't read may be another build's app, with a data store of its own.
        XCTAssertFalse(registry.readInFull)
        XCTAssertEqual(registry.unusedDataStores(among: [UUID()]), [], "no store is swept")
        registry.add(url: URL(string: "https://notes.example.com/")!)
        let saved = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: dir.appendingPathComponent("apps.json"))) as? [Any])
        XCTAssertEqual(saved.count, 4, "the two it read, then the two it didn't, as they were")
        XCTAssertEqual((saved[2] as? [String: String])?["name"], "No ID")
        XCTAssertEqual(saved[3] as? String, "not an app")
        let reopened = makeRegistry(dir)
        XCTAssertEqual(reopened.apps.map(\.name), ["Coach", "notes.example.com"])
        XCTAssertFalse(reopened.readInFull)
    }

    func testIconsAreDecodedSmall() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let png = UIGraphicsImageRenderer(size: CGSize(width: 2048, height: 1024), format: format).pngData { context in
            UIColor.orange.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 2048, height: 1024))
        }
        XCTAssertEqual(AppRegistry.iconImage(from: png)?.cgImage.map { [$0.width, $0.height] }, [288, 144], "what a save writes")
        let wide = UIGraphicsImageRenderer(size: CGSize(width: 4097, height: 8), format: format).pngData { context in
            context.fill(CGRect(x: 0, y: 0, width: 4097, height: 8))
        }
        XCTAssertNil(AppRegistry.iconImage(from: wide), "over 4096 pixels a side, refused before decoding")
        let tall = UIGraphicsImageRenderer(size: CGSize(width: 8, height: 4097), format: format).pngData { context in
            context.fill(CGRect(x: 0, y: 0, width: 8, height: 4097))
        }
        XCTAssertNil(AppRegistry.iconImage(from: tall), "over 4096 pixels high, refused too")

        // One an earlier build saved as the server sent it.
        let registry = makeRegistry(dir)
        var app = WebApp(name: "Coach", startURL: URL(string: "https://coach.tailabc123.ts.net/")!)
        app.iconFile = "coach.png"
        try png.write(to: registry.iconsDirectory.appendingPathComponent("coach.png"))
        XCTAssertEqual(registry.icon(for: app)?.cgImage.map { [$0.width, $0.height] }, [288, 144])
    }

    /// Each return to Ovenlight refreshes the apps without an icon. One whose connector
    /// names none asks for its manifest only, and with nothing new saves and redraws nothing.
    func testARefreshThatChangesNothingSavesNothing() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [SlowHostProtocol.self]
        let session = URLSession(configuration: config)
        defer { session.invalidateAndCancel() }
        let registry = AppRegistry(directory: dir, session: { _ in session })
        await registry.mergeDiscovered([DiscoveredApp(host: "coach.tailabc123.ts.net",
                                                      manifest: OvenlightManifest(name: "Coach", version: 1))])
        let file = dir.appendingPathComponent("apps.json")
        try FileManager.default.removeItem(at: file)
        SlowHostProtocol.paths = []
        var changes = 0
        let watch = registry.objectWillChange.sink { changes += 1 }
        defer { watch.cancel() }

        await registry.refreshAllMissingIcons()
        XCTAssertEqual(SlowHostProtocol.paths, [OvenlightManifest.path], "not the start page")
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path), "nothing saved")
        XCTAssertEqual(changes, 0, "nothing redrawn")
    }

    /// A redirect to an address comes back as the 302 itself. Its page, like an error's, never
    /// names an app, colors it or gives it an icon, and neither does a 302 for ovenlight.json.
    func testOnlyA2xxAnswerFillsInAnApp() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let apps = ["moved", "moved-connector", "broken", "notes"].map { label in
            let url = URL(string: "https://\(label).tailabc123.ts.net/")!
            return WebApp(name: url.host!, startURL: url, discovered: label == "moved-connector")
        }
        try JSONEncoder().encode(apps).write(to: dir.appendingPathComponent("apps.json"))
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [StatusProtocol.self]
        let session = URLSession(configuration: config)
        defer { session.invalidateAndCancel() }
        let registry = AppRegistry(directory: dir, session: { _ in session })

        var read: [Bool] = []
        for app in apps { read.append(await registry.refreshMetadata(for: app.id)) }
        XCTAssertEqual(read, [false, false, true, true], "Refresh Icon's haptic says which")
        XCTAssertEqual(registry.apps.map(\.name), ["moved.tailabc123.ts.net", "moved-connector.tailabc123.ts.net", "Notes", "Notes App"])
        XCTAssertEqual(registry.apps.map(\.themeColorHex), [nil, nil, nil, "#e05a00"])
        XCTAssertEqual(registry.apps.map { $0.iconFile != nil }, [false, false, false, true])
    }

    /// The share picker reads each app again as it opens, but an icon the app has stays as it
    /// is: only one it lacks is fetched.
    func testThePickerKeepsAnIconItHas() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let apps = ["kept", "bare"].map { label in
            let url = URL(string: "https://\(label).tailpicker.ts.net/")!
            return WebApp(name: url.host!, startURL: url)
        }
        try JSONEncoder().encode(apps).write(to: dir.appendingPathComponent("apps.json"))
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [StatusProtocol.self]
        let session = URLSession(configuration: config)
        defer { session.invalidateAndCancel() }
        let registry = AppRegistry(directory: dir, session: { _ in session })
        await registry.refreshMetadata(for: apps[0].id)
        XCTAssertNotNil(registry.apps[0].iconFile)

        StatusProtocol.fetched.withLock { $0.removeAll { $0.hasSuffix(".tailpicker.ts.net/icon.png") } }
        for app in apps { await registry.refreshMetadata(for: app.id, keepingIcon: true) }
        let icons = StatusProtocol.fetched.withLock { $0.filter { $0.hasSuffix(".tailpicker.ts.net/icon.png") } }
        XCTAssertEqual(icons, ["bare.tailpicker.ts.net/icon.png"], "only the app with no icon fetches one")
        XCTAssertEqual(registry.apps.map { $0.iconFile != nil }, [true, true])
        XCTAssertEqual(registry.apps.map(\.name), ["Notes App", "Notes App"], "the rest is read again")
    }

    /// Coach, a connector's app, in a registry whose fetches `StubProtocol` answers.
    private func coach(shareTarget: ShareTarget? = nil) throws -> (registry: AppRegistry, app: WebApp) {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var app = WebApp(name: "Coach", startURL: URL(string: "https://coach.tailabc123.ts.net/")!, discovered: true)
        app.shareTarget = shareTarget
        try JSONEncoder().encode([app]).write(to: dir.appendingPathComponent("apps.json"))
        let session = StubProtocol.session(), answers = StubProtocol.answers
        addTeardownBlock { session.invalidateAndCancel(); StubProtocol.answers = answers }
        return (AppRegistry(directory: dir, session: { _ in session }), app)
    }

    /// A connector that couldn't read the app's manifest leaves shareTarget out of ovenlight.json,
    /// and the target saved stays, as its theme does, whether the app is read again or discovered.
    /// A null is none.
    func testAFailedShareTargetReadKeepsTheSavedTarget() async throws {
        let saved = ShareTarget(action: "/share", params: .init(text: "t"))
        let (registry, app) = try coach(shareTarget: saved)
        let failed = Data(#"{"name":"Coach","version":1}"#.utf8)
        StubProtocol.answers = [OvenlightManifest.path: (200, [:], failed)]
        await registry.refreshMetadata(for: app.id)
        XCTAssertEqual(registry.apps.first?.shareTarget, saved)
        let found = DiscoveredApp(host: "coach.tailabc123.ts.net", manifest: try XCTUnwrap(OvenlightManifest.parse(failed)))
        XCTAssertEqual(DiscoveryMerge.merge([found], into: registry.apps, dismissedHosts: []).first?.shareTarget, saved, "nor does discovery drop it")
        StubProtocol.answers = [OvenlightManifest.path: (200, [:], Data(#"{"name":"Coach","version":1,"shareTarget":null}"#.utf8))]
        await registry.refreshMetadata(for: app.id)
        XCTAssertNil(registry.apps.first?.shareTarget)
    }

    /// A share target past 2 KB, which no app's manifest declares, isn't saved: a sharer's
    /// connector could fill the guest's apps.json with one.
    func testAnOversizedShareTargetIsNotSaved() async throws {
        let (registry, app) = try coach()
        func answer(_ action: String) {
            let body = #"{"name":"Coach","version":1,"shareTarget":{"action":"\#(action)","method":"GET","enctype":"application/x-www-form-urlencoded","params":{"text":"t"}}}"#
            StubProtocol.answers = [OvenlightManifest.path: (200, [:], Data(body.utf8))]
        }
        answer("/share")
        await registry.refreshMetadata(for: app.id)
        XCTAssertEqual(registry.apps.first?.shareTarget?.action, "/share")
        answer("/" + String(repeating: "a", count: ShareTarget.maxSaved))
        await registry.refreshMetadata(for: app.id)
        XCTAssertNil(registry.apps.first?.shareTarget)
    }
}

@MainActor
final class MembershipStoreLoadTests: XCTestCase {
    func testAnUnreadableFileIsNeverSavedOver() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let file = dir.appendingPathComponent("memberships.json")
        let corrupt = Data("[{".utf8)
        try corrupt.write(to: file)

        let store = MembershipStore(directory: dir)
        XCTAssertTrue(store.loadFailed)
        let invite = InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: "tskey-1", owner: "Riley",
                                app: "echo-board", invite: "inv1", host: "echo-board.taildef456.ts.net", name: "Echo Board", to: "Sam")
        store.upsert(Membership(invite: invite))
        XCTAssertEqual(try Data(contentsOf: file), corrupt)

        try FileManager.default.removeItem(at: file)
        let fresh = MembershipStore(directory: dir)
        XCTAssertFalse(fresh.loadFailed, "no file is simply no memberships")
        fresh.upsert(Membership(invite: invite))
        XCTAssertEqual(MembershipStore(directory: dir).memberships.count, 1)
        XCTAssertTrue(fresh.readInFull)
    }

    /// A membership and its waiting claim saved before trials read as no trial.
    func testAnOldMembershipIsNoTrial() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try Data(#"""
            [{"id":"old","controlURL":"https://c.example","networkDomain":"tail1.ts.net","joined":true,"hostName":"ovenlight-x",
              "pendingClaims":[{"accepted":0,"invite":{"control":"https://c.example","key":"k","owner":"Riley","app":"notes",
              "invite":"i1","host":"notes.tail1.ts.net","name":"Notes","to":""}}]}]
            """#.utf8).write(to: dir.appendingPathComponent("memberships.json"))
        let store = MembershipStore(directory: dir)
        let old = try XCTUnwrap(store["old"])
        XCTAssertFalse(old.trial)
        XCTAssertEqual(old.pendingClaims.map(\.invite.isTrial), [false], "the claim reads too, as no trial")
    }

    /// A trial invite marks its network's membership, one already there too, and a later plain
    /// invite to the same network leaves it marked, after a relaunch as well.
    @MainActor
    func testATrialAcceptMarksTheMembershipAndAPlainOneKeepsIt() async throws {
        let guests = GuestManager.shared
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let control = URL(string: "http://127.0.0.1:9")!
        func invite(_ app: String, to: String, trial: Bool? = nil) -> InviteLink {
            InviteLink(control: control, key: "tskey-\(app)", owner: "Riley", app: app, invite: UUID().uuidString,
                       host: "\(app).tail7trial.example.net", name: app, to: to, trial: trial)
        }
        let first = invite("notes", to: "Sam"), trial = invite("box", to: "", trial: true), later = invite("chores", to: "Sam")
        await guests.accept(first)
        let membershipID = try XCTUnwrap(guests.membershipID(for: first))
        XCTAssertEqual(MembershipStore()[membershipID]?.trial, false)
        await guests.accept(trial)
        XCTAssertEqual(guests.membershipID(for: trial), membershipID, "the same network's membership")
        XCTAssertEqual(MembershipStore()[membershipID]?.trial, true, "the trial invite didn't mark it")
        await guests.accept(later)
        XCTAssertEqual(MembershipStore()[membershipID]?.trial, true, "the plain invite cleared the mark")
        for invite in [first, trial, later] { await guests.cancel(invite) }
        await NodeManager.shared.removeGuest(membershipID)
    }

    func testAMembershipItCantReadIsKeptAndHoldsBackCleanup() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let file = dir.appendingPathComponent("memberships.json")
        try Data(#"[{"id":"future","controlURL":"https://c.example","networkDomain":"tail1.ts.net","joined":"yes","hostName":"ovenlight-x"}]"#.utf8)
            .write(to: file)

        let store = MembershipStore(directory: dir)
        XCTAssertFalse(store.loadFailed)
        XCTAssertEqual(store.memberships, [])
        XCTAssertFalse(store.readInFull, "its apps would look orphaned")
        let invite = InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: "tskey-1", owner: "Riley",
                                app: "echo-board", invite: "inv1", host: "echo-board.taildef456.ts.net", name: "Echo Board", to: "Sam")
        store.upsert(Membership(invite: invite))
        let saved = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [[String: Any]])
        XCTAssertEqual(saved.map { $0["id"] as? String }.last, "future", "written back as it was")
        XCTAssertEqual(saved.first?["joined"] as? Bool, false)
        XCTAssertEqual(MembershipStore(directory: dir).memberships, store.memberships, "what it read reads back the same")
    }
}

@MainActor
final class LockTimingTests: XCTestCase {
    func testLocksByTimeInTheBackgroundNotTheClock() {
        var now = ContinuousClock.now
        var saved = false
        let lock = LockManager(hasSavedData: { saved }, now: { now }, defaults: .throwaway(for: self))
        let previous = lock.lockAfterSeconds
        defer { lock.lockAfterSeconds = previous }
        saved = true
        lock.lockAfterSeconds = 60

        lock.didEnterBackground()
        now += .seconds(59)
        lock.willBecomeActive()
        XCTAssertFalse(lock.isLocked)

        lock.didEnterBackground()
        now += .seconds(60)
        lock.willBecomeActive()
        XCTAssertTrue(lock.isLocked)
    }

    /// What a link arriving on a return from the background asks, before `willBecomeActive`.
    func testLockIsDueByTheSameRule() {
        var now = ContinuousClock.now
        var saved = false
        let lock = LockManager(hasSavedData: { saved }, now: { now }, defaults: .throwaway(for: self))
        let previous = lock.lockAfterSeconds
        defer { lock.lockAfterSeconds = previous }
        lock.lockAfterSeconds = 60

        lock.didEnterBackground()
        now += .seconds(60)
        XCTAssertFalse(lock.lockIsDue, "nothing saved, nothing to lock")
        lock.willBecomeActive()

        saved = true
        XCTAssertFalse(lock.lockIsDue, "not in the background")
        lock.didEnterBackground()
        now += .seconds(59)
        XCTAssertFalse(lock.lockIsDue)
        now += .seconds(1)
        XCTAssertTrue(lock.lockIsDue)
        XCTAssertFalse(lock.isLocked, "due, not yet locked")
        lock.willBecomeActive()
        XCTAssertTrue(lock.isLocked)
        XCTAssertFalse(lock.lockIsDue, "back in front")
    }

    /// Quit in the background (by iOS, to free memory, or by the person), Ovenlight launches
    /// unlocked only within the delay, on the same boot, and never set to Immediately.
    func testALaunchLocksUnlessQuitInTheBackgroundWithinTheDelay() {
        let defaults = UserDefaults.throwaway(for: self)
        var now = ContinuousClock.now
        var boot: String? = "boot-1"
        var saved = false
        func launch() -> LockManager { LockManager(hasSavedData: { saved }, now: { now }, boot: { boot }, defaults: defaults) }
        let first = launch()
        let previous = first.lockAfterSeconds
        defer { first.lockAfterSeconds = previous }
        first.lockAfterSeconds = 60
        saved = true
        XCTAssertTrue(launch().isLocked, "never in the background yet")

        first.didEnterBackground()
        now += .seconds(30)
        let inBackground = launch()
        XCTAssertFalse(inBackground.isLocked, "quit 30 seconds after it left the front")
        inBackground.didEnterBackground()
        now += .seconds(30)
        XCTAssertTrue(launch().isLocked, "a launch in the background doesn't start the delay over")

        now -= .seconds(30)
        boot = "boot-2"
        XCTAssertTrue(launch().isLocked, "the iPhone restarted")
        boot = nil
        XCTAssertTrue(launch().isLocked, "this boot can't be told")
        XCTAssertNotNil(UUID(uuidString: LockManager.bootSession() ?? ""), "the kernel's boot session reads")
        boot = "boot-1"
        first.lockAfterSeconds = 0
        XCTAssertTrue(launch().isLocked, "Immediately")
        first.lockAfterSeconds = 60

        let relaunched = launch()
        XCTAssertFalse(relaunched.isLocked)
        relaunched.willBecomeActive()
        XCTAssertTrue(launch().isLocked, "quit in front: no time in the background to go by")
    }

    /// Off never locks: not on a return, however long Ovenlight was away, not at a launch,
    /// not after a restart. Back to a delay, it locks again.
    func testOffNeverLocks() {
        let defaults = UserDefaults.throwaway(for: self)
        var now = ContinuousClock.now
        var boot: String? = "boot-1"
        var saved = false
        func launch() -> LockManager { LockManager(hasSavedData: { saved }, now: { now }, boot: { boot }, defaults: defaults) }
        let lock = launch()
        let previous = lock.lockAfterSeconds
        defer { lock.lockAfterSeconds = previous }
        lock.lockAfterSeconds = LockManager.off
        saved = true
        XCTAssertFalse(launch().isLocked, "never in the background yet")

        lock.didEnterBackground()
        now += .seconds(365 * 24 * 60 * 60)
        XCTAssertFalse(lock.lockIsDue)
        XCTAssertFalse(launch().isLocked, "quit in the background a year ago")
        boot = "boot-2"
        XCTAssertFalse(launch().isLocked, "the iPhone restarted")
        boot = nil
        XCTAssertFalse(launch().isLocked, "this boot can't be told")
        lock.willBecomeActive()
        XCTAssertFalse(lock.isLocked)

        lock.lockAfterSeconds = 60
        XCTAssertTrue(launch().isLocked)
        lock.didEnterBackground()
        now += .seconds(60)
        lock.willBecomeActive()
        XCTAssertTrue(lock.isLocked)
    }

    /// Locked by hand, even with the lock off, Ovenlight stays locked through a relaunch and a
    /// restart until an unlock, and an iPhone with no passcode still opens. A delay works as before.
    func testALockByHandHoldsUntilAnUnlock() async {
        let defaults = UserDefaults.throwaway(for: self)
        var now = ContinuousClock.now
        var boot: String? = "boot-1"
        var saved = false
        func launch() -> LockManager { LockManager(hasSavedData: { saved }, now: { now }, boot: { boot }, defaults: defaults) }
        var app = launch()
        let previous = app.lockAfterSeconds
        defer { app.lockAfterSeconds = previous }
        app.lockAfterSeconds = LockManager.off
        saved = true

        app.lock()
        app.didEnterBackground()
        now += .seconds(60)
        app = launch()
        XCTAssertTrue(app.isLocked, "quit in the background")
        boot = "boot-2"
        app = launch()
        XCTAssertTrue(app.isLocked, "the iPhone restarted")
        await app.unlock(with: FakeFaceID())
        XCTAssertFalse(app.isLocked)
        XCTAssertFalse(launch().isLocked, "unlocked, the lock is off again")

        app.lock()
        app = launch()
        let noPasscode = FakeFaceID()
        noPasscode.passcodeSet = false
        await app.unlock(with: noPasscode)
        XCTAssertFalse(app.isLocked, "nothing to unlock with")
        XCTAssertFalse(launch().isLocked)

        app.lock()
        saved = false
        XCTAssertFalse(launch().isLocked, "nothing to protect")
        saved = true
        XCTAssertFalse(launch().isLocked)

        app.lockAfterSeconds = 60
        app.lock()
        app = launch()
        XCTAssertTrue(app.isLocked, "a delay: locked by hand")
        await app.unlock(with: FakeFaceID())
        app.didEnterBackground()
        now += .seconds(30)
        XCTAssertFalse(launch().isLocked, "a delay: quit 30 seconds after it left the front")
    }

    /// Locking stops every page's microphone and camera, by hand and as Ovenlight comes back
    /// past its delay. An unlock stops nothing.
    func testLockingStopsEveryPagesCapture() async {
        var now = ContinuousClock.now
        let lock = LockManager(now: { now }, defaults: .throwaway(for: self))
        let previous = lock.lockAfterSeconds
        defer { lock.lockAfterSeconds = previous }
        lock.lockAfterSeconds = 60
        var stops = 0
        lock.didLock = { stops += 1 }
        await lock.unlock(with: FakeFaceID())
        XCTAssertFalse(lock.isLocked)
        XCTAssertEqual(stops, 0, "an unlock stopped capture")
        lock.lock()
        XCTAssertEqual(stops, 1, "locked by hand")
        await lock.unlock(with: FakeFaceID())
        lock.didEnterBackground()
        now += .seconds(60)
        lock.willBecomeActive()
        XCTAssertTrue(lock.isLocked)
        XCTAssertEqual(stops, 2, "locked on coming back")
    }

    func testAnEmptyNodeFolderOrListIsNothingToLock() throws {
        let base = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: base) }
        let nodes = base.appendingPathComponent("tailscale/owner", isDirectory: true)
        try FileManager.default.createDirectory(at: nodes, withIntermediateDirectories: true)
        XCTAssertTrue(OvenlightApp.hasSavedData(in: base))
        try FileManager.default.removeItem(at: nodes)
        XCTAssertFalse(OvenlightApp.hasSavedData(in: base), "what Stop Using My Own Computers leaves")
        for name in ["apps.json", "memberships.json"] {
            try Data("[]".utf8).write(to: base.appendingPathComponent(name))
        }
        XCTAssertFalse(OvenlightApp.hasSavedData(in: base), "what a failed join or removing the last app leaves")
        let app = WebApp(name: "Notes", startURL: URL(string: "https://notes.example.com/")!)
        try JSONEncoder().encode([app]).write(to: base.appendingPathComponent("apps.json"))
        XCTAssertTrue(OvenlightApp.hasSavedData(in: base))
    }
}

final class NodeMachineTests: XCTestCase {
    private let login = URL(string: "https://login.tailscale.com/a/abc")!

    private func run(_ events: [NodeEvent], from state: NodeState = .idle) -> NodeState {
        events.reduce(state) { NodeMachine.next($0, $1) }
    }

    func testFirstRunGoesThroughLogin() {
        XCTAssertEqual(run([.start, .backend(state: "NoState", authURL: nil)]), .starting)
        XCTAssertEqual(run([.start, .backend(state: "NeedsLogin", authURL: nil)]), .starting)
        XCTAssertEqual(run([.start, .backend(state: "NeedsLogin", authURL: login)]), .needsLogin(login))
        // After signing in the backend starts, then runs; the reachability check decides ready.
        XCTAssertEqual(run([.backend(state: "Starting", authURL: nil)], from: .needsLogin(login)), .connecting)
        XCTAssertEqual(run([.backend(state: "Running", authURL: nil), .reachable], from: .needsLogin(login)), .ready)
    }

    @MainActor
    func testDeviceNameIsTheOneTheTailnetGave() throws {
        let requested = NodeManager.hostName
        let waiting = #"{"BackendState":"NeedsMachineAuth","Self":{"HostName":"ovenlight-abc123","DNSName":"ovenlight-abc123-1.tailabc123.ts.net.","UserID":42}}"#
        XCTAssertEqual(NodeManager.deviceName(in: try XCTUnwrap(TailnetStatus.decode(Data(waiting.utf8)))), "ovenlight-abc123-1")
        XCTAssertEqual(NodeManager.deviceName(in: nil), requested, "before the tailnet names it")
        let unnamed = #"{"BackendState":"NeedsMachineAuth","Self":{"HostName":"ovenlight-abc123","DNSName":""}}"#
        XCTAssertEqual(NodeManager.deviceName(in: try XCTUnwrap(TailnetStatus.decode(Data(unnamed.utf8)))), requested)
    }

    func testLoggedInNodeConnectsWithoutLogin() {
        XCTAssertEqual(run([.start, .backend(state: "Starting", authURL: nil)]), .starting)
        XCTAssertEqual(run([.start, .backend(state: "Running", authURL: nil)]), .connecting)
        XCTAssertEqual(run([.start, .backend(state: "Running", authURL: nil), .reachable]), .ready)
    }

    func testLostFirstHandshakeRetriesThenGivesUpToTheApps() {
        let first = run([.start, .backend(state: "Running", authURL: nil), .unreachable])
        XCTAssertEqual(first, .retrying(attempt: 1))
        XCTAssertEqual(run([.backend(state: "Running", authURL: nil)], from: first), first, "polls keep the retry count")
        XCTAssertEqual(run([.unreachable, .reachable], from: first), .ready)
        let exhausted = run(Array(repeating: .unreachable, count: NodeMachine.maxRetries + 1), from: .connecting)
        XCTAssertEqual(exhausted, .ready, "the node is up; the app shows its own error from here")
    }

    func testStopRestartAndFailures() {
        XCTAssertEqual(run([.stop], from: .ready), .idle)
        XCTAssertEqual(run([.start], from: .ready), .starting)
        XCTAssertEqual(run([.error("boom")], from: .starting), .failed("boom"))
        XCTAssertEqual(run([.backend(state: "Running", authURL: nil)], from: .failed("boom")), .connecting)
        XCTAssertEqual(run([.backend(state: "NeedsMachineAuth", authURL: nil)], from: .starting), .awaitingApproval,
                       "device approval pending is its own state, for the owner's approval prompt")
        XCTAssertEqual(run([.backend(state: "Running", authURL: nil)], from: .awaitingApproval), .connecting)
        XCTAssertEqual(run([.reachable], from: .needsLogin(login)), .needsLogin(login), "a stray probe result can't skip login")
    }

    func testTheLogNeverCarriesTheSignInLink() {
        XCTAssertEqual(NodeState.needsLogin(login).logDescription, "needsLogin")
        XCTAssertEqual(NodeState.retrying(attempt: 2).logDescription, "retrying(attempt: 2)")
        XCTAssertEqual(NodeState.failed("boom").logDescription, "failed", "the message is the summary beside it")
    }

    /// On a tailnet that approves each new device, the start after the sign-in doesn't close
    /// the sign-in sheet.
    func testSignInStaysOpenUntilApproved() {
        var states: [NodeState] = [.needsLogin(login)]
        for event: NodeEvent in [.backend(state: "Starting", authURL: nil), .backend(state: "NeedsMachineAuth", authURL: nil),
                                 .backend(state: "Running", authURL: nil), .reachable] {
            states.append(NodeMachine.next(states.last!, event))
        }
        XCTAssertEqual(states, [.needsLogin(login), .connecting, .awaitingApproval, .connecting, .ready])
        XCTAssertEqual(states.map(\.endsSignIn), [false, false, false, false, true])
        XCTAssertTrue(NodeState.failed("boom").endsSignIn)
        XCTAssertFalse(NodeState.failed(ConnectionCopy.stuck).endsSignIn, "a slow step says nothing of the sign-in")
        XCTAssertFalse(NodeState.idle.endsSignIn, "a restart on coming back passes through idle")
    }

    func testStatusDecoding() throws {
        let json = """
        {"BackendState":"Running","AuthURL":"","Self":{"HostName":"ovenlight-abc123","DNSName":"ovenlight-abc123.tailabc123.ts.net.","OS":"iOS","Online":true,"UserID":42},
         "Peer":{"nodekey:1":{"HostName":"interview-coach","DNSName":"Interview-Coach.tailabc123.ts.net.","OS":"macOS","Online":true,"UserID":42},
                 "nodekey:2":{"HostName":"phone","DNSName":"phone.tailabc123.ts.net.","OS":"iOS","Online":true,"UserID":42},
                 "nodekey:3":{"HostName":"laptop","DNSName":"laptop.tailabc123.ts.net.","OS":"macOS","Online":false,"UserID":42}},
         "User":{"42":{"ID":42,"LoginName":"alex@example.com","DisplayName":"Alex"}},
         "CurrentTailnet":{"Name":"alex@example.com","MagicDNSSuffix":"tailabc123.ts.net","MagicDNSEnabled":true}}
        """
        let status = try XCTUnwrap(TailnetStatus.decode(Data(json.utf8)))
        XCTAssertEqual(status.event, .backend(state: "Running", authURL: nil))
        XCTAssertEqual(status.account?.loginName, "alex@example.com")
        XCTAssertEqual(status.tailnet?.magicDNSSuffix, "tailabc123.ts.net")
        XCTAssertEqual(Discovery.candidateHosts(in: status), ["interview-coach.tailabc123.ts.net"],
                       "online, non-phone peers only, normalized")

        let needsLogin = try XCTUnwrap(TailnetStatus.decode(Data(#"{"BackendState":"NeedsLogin","AuthURL":"https://login.tailscale.com/a/abc","Peer":null}"#.utf8)))
        XCTAssertEqual(needsLogin.event, .backend(state: "NeedsLogin", authURL: login))
        XCTAssertEqual(needsLogin.peers, [])
    }

    /// Tailnet Lock keeps a node out with a warning in its Health whose words may change, and
    /// whose link ends it.
    func testALockedOutNodeIsKnownByTheLinkItsWarningEndsWith() throws {
        func status(health: String) throws -> TailnetStatus {
            try XCTUnwrap(TailnetStatus.decode(Data(#"{"BackendState":"Running","Health":\#(health)}"#.utf8)))
        }
        XCTAssertTrue(try status(health: #"["this node is locked out; it will not have connectivity until it is signed. For more info, see https://tailscale.com/s/locked-out"]"#).isLockedOut)
        XCTAssertTrue(try status(health: #"["Tailscale can’t reach the network’s DNS servers.","Locked out. For more, see https://tailscale.com/s/locked-out"]"#).isLockedOut,
                      "other words before the same link")
        XCTAssertFalse(try status(health: "[]").isLockedOut)
        XCTAssertFalse(try status(health: "null").isLockedOut)
        XCTAssertFalse(try XCTUnwrap(TailnetStatus.decode(Data(#"{"BackendState":"Running"}"#.utf8))).isLockedOut)
        XCTAssertFalse(try status(health: #"["Tailscale could not connect to any relay server. For more info, see https://tailscale.com/s/derp"]"#).isLockedOut,
                       "another warning")
    }

    /// A locked-out node runs and reaches nothing, so neither Settings nor a problem report calls it
    /// connected; once it is signed, the next status the node reads says Connected again.
    @MainActor
    func testALockedOutNodeIsNeverCalledConnected() {
        XCTAssertEqual(NodeState.ready.summary(lockedOut: true), "Locked Out by Tailnet Lock")
        XCTAssertEqual(NodeState.ready.summary(lockedOut: false), "Connected")
        XCTAssertEqual(NodeState.retrying(attempt: 2).summary(lockedOut: true), "Connecting", "until it is ready, as any node")
        XCTAssertEqual(MailDraft.connection(.ready, lockedOut: true, listedOffline: false), "Locked Out by Tailnet Lock (ready)")
        func status(health: String) -> TailnetStatus? {
            TailnetStatus.decode(Data(#"{"BackendState":"Running","Self":{"HostName":"phone","UserID":1},"User":{"1":{"LoginName":"riley@example.com","DisplayName":"Riley"}},"Health":\#(health)}"#.utf8))
        }
        let node = MembershipNode(id: "locked-out-test") { nil }
        node.pretend(.backend(state: "Running", authURL: nil))
        node.pretend(.reachable)
        node.pretend(status: status(health: #"["this node is locked out; it will not have connectivity until it is signed. For more info, see https://tailscale.com/s/locked-out"]"#))
        XCTAssertEqual(node.state, .ready, "no state of its own")
        XCTAssertTrue(node.isLockedOut)
        XCTAssertEqual(node.summary, "Locked Out by Tailnet Lock")
        XCTAssertEqual(SettingsView.computersSummary(node), "Locked Out", "Settings' row, with the rest on its page")
        node.pretend(status: status(health: "[]"))
        XCTAssertFalse(node.isLockedOut)
        XCTAssertEqual(node.summary, "Connected", "signed")
        XCTAssertEqual(SettingsView.computersSummary(node), "Connected")
    }

    /// Polls repeat the same status while nothing changes, and only a change redraws: the
    /// peers must come out in the same order every time.
    func testTheSameStatusTwiceIsEqual() throws {
        let peers = (1...20).map { #""nodekey:\#($0)":{"HostName":"computer-\#($0)","DNSName":"computer-\#($0).tailabc123.ts.net.","Online":true}"# }
        let json = Data(#"{"BackendState":"Running","Peer":{\#(peers.joined(separator: ","))}}"#.utf8)
        let first = try XCTUnwrap(TailnetStatus.decode(json))
        for _ in 0..<5 {
            XCTAssertEqual(TailnetStatus.decode(json), first)
        }
        // Tailscale lists its warnings in no fixed order.
        let warnings = ["Tailscale could not connect to any relay server.", "this node is locked out; it will not have connectivity until it is signed. For more info, see https://tailscale.com/s/locked-out"]
        func status(health: [String]) throws -> TailnetStatus? {
            TailnetStatus.decode(try JSONSerialization.data(withJSONObject: ["BackendState": "Running", "Health": health] as [String: Any]))
        }
        XCTAssertEqual(try status(health: warnings), try status(health: warnings.reversed()))
        XCTAssertNotEqual(try status(health: warnings), try status(health: [warnings[0]]), "a warning going is a change")
    }
}

final class DiscoveryTests: XCTestCase {
    func testManifestParsing() throws {
        let json = ##"{"name":"Interview Coach","slug":"interview-coach","icon":"/icon-512.png","themeColor":"#0e6b66","version":1}"##
        let manifest = try XCTUnwrap(OvenlightManifest.parse(Data(json.utf8)))
        XCTAssertEqual(manifest.name, "Interview Coach")
        XCTAssertEqual(manifest.themeColor, "#0e6b66")
        let app = DiscoveredApp(host: "interview-coach.tailabc123.ts.net", manifest: manifest)
        XCTAssertEqual(app.startURL.absoluteString, "https://interview-coach.tailabc123.ts.net/")
        XCTAssertEqual(app.iconURL?.absoluteString, "https://interview-coach.tailabc123.ts.net/icon-512.png")

        XCTAssertNil(OvenlightManifest.parse(Data(#"{"name":"","version":1}"#.utf8)), "needs a name")
        XCTAssertNil(OvenlightManifest.parse(Data(#"{"name":" \u0007\n","version":1}"#.utf8)), "and not just spaces and control characters")
        let spoof = try XCTUnwrap(OvenlightManifest.parse(Data(#"{"name":" Bank‮\u0000 Login \n","version":1}"#.utf8)))
        XCTAssertEqual(spoof.name, "Bank Login", "cleaned like an invite's names")
        let long = try XCTUnwrap(OvenlightManifest.parse(Data(#"{"name":"\#(String(repeating: "x", count: 100))","version":1}"#.utf8)))
        XCTAssertEqual(long.name.count, InviteLink.maxLabel)
        XCTAssertNil(OvenlightManifest.parse(Data(#"{"name":"X","version":0}"#.utf8)), "needs a version")
        XCTAssertNil(OvenlightManifest.parse(Data("<html>".utf8)))
        let offHost = DiscoveredApp(host: "a.tailabc123.ts.net",
                                    manifest: OvenlightManifest(name: "A", icon: "https://cdn.example.com/i.png", version: 1))
        XCTAssertNil(offHost.iconURL, "icons elsewhere can't be fetched through the node")
    }

    /// A theme color past the 16 characters the color reader takes is none, from ovenlight.json,
    /// a web manifest or an apps.json saved before, so no computer can grow the file every
    /// launch reads.
    func testAnOversizedThemeColorIsNotSaved() throws {
        let widest = "#0e6b66" + String(repeating: " ", count: 9), longer = widest + " "
        func manifest(_ theme: String) -> String? {
            OvenlightManifest.parse(Data(#"{"name":"A","version":1,"themeColor":"\#(theme)"}"#.utf8))?.themeColor
        }
        func webManifest(_ theme: String) -> String? {
            ManifestParser.metadata(fromManifest: Data(#"{"theme_color":"\#(theme)"}"#.utf8),
                                    manifestURL: URL(string: "https://a.tailabc123.ts.net/manifest.json")!).themeColorHex
        }
        func saved(_ theme: String) throws -> String? {
            try JSONDecoder().decode(WebApp.self, from: Data(#"{"id":"\#(UUID())","startURL":"https://a.tailabc123.ts.net/","dataStoreID":"\#(UUID())","themeColorHex":"\#(theme)"}"#.utf8)).themeColorHex
        }
        XCTAssertEqual([manifest(widest), webManifest(widest), try saved(widest)], [widest, widest, widest])
        XCTAssertEqual([manifest(longer), webManifest(longer), try saved(longer)], [nil, nil, nil])
    }

    func testMergeDeDupesByHostAndKeepsUserNames() {
        var manual = WebApp(name: "My coach", startURL: URL(string: "https://interview-coach.tailabc123.ts.net/")!)
        manual.manifestName = nil
        let found = [
            DiscoveredApp(host: "Interview-Coach.tailabc123.ts.net.", manifest: OvenlightManifest(name: "Interview Coach", themeColor: "#0e6b66", version: 1)),
            DiscoveredApp(host: "interview-coach.tailabc123.ts.net", manifest: OvenlightManifest(name: "Duplicate", version: 1)),
            DiscoveredApp(host: "notes.tailabc123.ts.net", manifest: OvenlightManifest(name: "Notes", version: 1)),
            DiscoveredApp(host: "old.tailabc123.ts.net", manifest: OvenlightManifest(name: "Old", version: 1)),
        ]
        let merged = DiscoveryMerge.merge(found, into: [manual], dismissedHosts: ["old.tailabc123.ts.net"])
        XCTAssertEqual(merged.map(\.name), ["My coach", "Notes"], "one tile per host, user's name kept, dismissed skipped")
        XCTAssertEqual(merged[0].id, manual.id)
        XCTAssertEqual(merged[0].themeColorHex, "#0e6b66")
        XCTAssertTrue(merged[0].discovered, "a tile added by its address is a connector's app once found")
        XCTAssertTrue(merged[1].discovered)

        // A name that came from the manifest follows the manifest.
        let renamed = DiscoveryMerge.merge([DiscoveredApp(host: "notes.tailabc123.ts.net", manifest: OvenlightManifest(name: "Notes 2", version: 1))],
                                           into: merged, dismissedHosts: [])
        XCTAssertEqual(renamed[1].name, "Notes 2")
    }

    /// A host a shared app holds stays its: a computer of the owner's listing the same name
    /// neither adds a tile beside it nor turns one added by its address into a connector's
    /// app, so no owner's push key is made for a host whose key another owner's connector has.
    func testDiscoveryLeavesAHostASharedAppHolds() {
        var shared = WebApp(name: "Echo Board", startURL: URL(string: "https://echo.tailabc123.ts.net/")!)
        shared.membershipID = "m1"
        let typed = WebApp(name: "notes.tailabc123.ts.net", startURL: URL(string: "https://notes.tailabc123.ts.net/")!)
        var sharedNotes = WebApp(name: "Notes", startURL: URL(string: "https://notes.tailabc123.ts.net/")!)
        sharedNotes.membershipID = "m2"
        let found = [DiscoveredApp(host: "Echo.tailabc123.ts.net.", manifest: OvenlightManifest(name: "Echo", version: 1)),
                     DiscoveredApp(host: "notes.tailabc123.ts.net", manifest: OvenlightManifest(name: "Notes", version: 1)),
                     DiscoveredApp(host: "coach.tailabc123.ts.net", manifest: OvenlightManifest(name: "Coach", version: 1))]
        let merged = DiscoveryMerge.merge(found, into: [shared, typed, sharedNotes], dismissedHosts: [])
        XCTAssertEqual(merged.map(\.name), ["Echo Board", "notes.tailabc123.ts.net", "Notes", "Coach"])
        XCTAssertFalse(merged[0].discovered)
        XCTAssertFalse(merged[1].discovered)
        XCTAssertTrue(merged[3].discovered)
    }

    /// Self is user 42 on tailabc123.ts.net; tagged nodes belong to the tagged-devices user.
    private let trustStatus = """
    {"BackendState":"Running","Self":{"DNSName":"ovenlight-abc123.tailabc123.ts.net.","OS":"iOS","Online":true,"UserID":42},
     "Peer":{"k1":{"DNSName":"alex-mac.tailabc123.ts.net.","OS":"macOS","Online":true,"UserID":42},
             "k2":{"DNSName":"coach.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":9000,"Tags":["tag:ovenlight-app-coach"]},
             "k3":{"DNSName":"coworker.tailabc123.ts.net.","OS":"macOS","Online":true,"UserID":7},
             "k4":{"DNSName":"ci.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":9000,"Tags":["tag:ci"]},
             "k5":{"DNSName":"echo.tail99.ts.net.","OS":"linux","Online":true,"UserID":55,"Tags":["tag:ovenlight-app-echo"]},
             "k6":{"DNSName":"laptop.tail99.ts.net.","OS":"macOS","Online":true,"UserID":42},
             "k7":{"DNSName":"notes.tailabc123.ts.net.","OS":"macOS","Online":false,"UserID":42}},
     "CurrentTailnet":{"Name":"alex@example.com","MagicDNSSuffix":"tailabc123.ts.net"}}
    """

    func testOnlyTheOwnersOwnMachinesAreTrusted() throws {
        let status = try XCTUnwrap(TailnetStatus.decode(Data(trustStatus.utf8)))
        XCTAssertEqual(Discovery.ownersHosts(in: status), ["alex-mac.tailabc123.ts.net", "coach.tailabc123.ts.net", "notes.tailabc123.ts.net"],
                       "not another user's machine, another tag, or anything shared in from another tailnet")
        XCTAssertEqual(Discovery.candidateHosts(in: status), ["alex-mac.tailabc123.ts.net", "coach.tailabc123.ts.net"], "online ones only")
        XCTAssertEqual(Discovery.taggedHosts(in: status), ["coach.tailabc123.ts.net"], "a connector's app node")
        let noSelf = try XCTUnwrap(TailnetStatus.decode(Data(trustStatus.replacingOccurrences(of: #""UserID":42}"#, with: #""UserID":0}"#).utf8)))
        XCTAssertEqual(Discovery.candidateHosts(in: noSelf), [], "no signed-in user, no owner")
        let taggedSelf = try XCTUnwrap(TailnetStatus.decode(Data(trustStatus.replacingOccurrences(
            of: #""OS":"iOS","Online":true,"UserID":42}"#, with: #""OS":"iOS","Online":true,"UserID":9000,"Tags":["tag:phone"]}"#).utf8)))
        XCTAssertEqual(Discovery.ownersHosts(in: taggedSelf), ["coach.tailabc123.ts.net"],
                       "a tagged self shares the tagged-devices user; only app tags count then")
        XCTAssertFalse(OvenlightTag.isApp("tag:ovenlight-app"))
        XCTAssertFalse(OvenlightTag.isApp("tag:ovenlight-apple"))
    }

    func testAListingCoversOnlyHostsItCanVouchFor() throws {
        let owners = Discovery.ownersHosts(in: try XCTUnwrap(TailnetStatus.decode(Data(trustStatus.utf8))))
        let json = """
        [{"slug":"coach","name":"Coach","url":"https://coach.tailabc123.ts.net/","state":"running","online":true,"shareable":true,"guests":0},
         {"slug":"cw","name":"Coworker","url":"https://coworker.tailabc123.ts.net/","state":"running","online":true,"shareable":false,"guests":0},
         {"slug":"echo","name":"Echo","url":"https://echo.tail99.ts.net/","state":"running","online":true,"shareable":false,"guests":0},
         {"slug":"web","name":"Web","url":"https://example.com/","state":"running","online":true,"shareable":false,"guests":0},
         {"slug":"off","name":"Off","state":"stopped","online":false,"shareable":false,"guests":0}]
        """
        let listed = try AdminAPI.decoder.decode([AdminApp].self, from: Data(json.utf8))

        let listing = OwnerSharing.vouched(listed, ownersHosts: owners)
        XCTAssertEqual(listing.covered, ["coach.tailabc123.ts.net"], "only the owner's own machines")
        XCTAssertEqual(listing.apps.map(\.slug), ["coach", "off"])

        var shared = WebApp(name: "Echo", startURL: URL(string: "https://echo.tail99.ts.net/")!, discovered: true)
        shared.membershipID = "m1"
        let apps = [WebApp(name: "Coworker", startURL: URL(string: "https://coworker.tailabc123.ts.net/")!, discovered: true), shared]
        let found = [DiscoveredApp(host: "coach.tailabc123.ts.net", manifest: OvenlightManifest(name: "Coach", version: 1))]
        XCTAssertEqual(OwnerSharing.candidateHosts(apps, discovered: found, ownersHosts: owners), ["coach.tailabc123.ts.net"])
        XCTAssertEqual(OwnerSharing.candidateHosts([], discovered: [], ownersHosts: owners, tagged: ["coach.tailabc123.ts.net", "echo.tail99.ts.net"]),
                       ["coach.tailabc123.ts.net"], "a connector's tagged node, which discovery missed")
    }

    /// A computer that drops the probe (a firewall, or just asleep) mustn't hold up apps on
    /// the others.
    @MainActor
    func testTheFirstAnswerCountsWithoutWaitingForTheSlowest() async {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [SlowHostProtocol.self]
        let session = URLSession(configuration: config)
        defer { session.invalidateAndCancel() }
        let start = Date.now
        var answeredAfter: TimeInterval?
        let outcome = await Discovery.probe(hosts: ["coach.tailabc123.ts.net", SlowHostProtocol.host], session: session) {
            XCTAssertNil(answeredAfter, "once")
            answeredAfter = Date.now.timeIntervalSince(start)
        }
        XCTAssertLessThan(try XCTUnwrap(answeredAfter), SlowHostProtocol.delay / 2)
        XCTAssertGreaterThanOrEqual(Date.now.timeIntervalSince(start), SlowHostProtocol.delay, "discovery still hears from every host")
        XCTAssertEqual(outcome.answered, ["coach.tailabc123.ts.net": true, SlowHostProtocol.host: false])
        XCTAssertEqual(outcome.apps.map(\.manifest.name), ["Coach"])

        var called = false
        _ = await Discovery.probe(hosts: [SlowHostProtocol.host], session: session) { called = true }
        XCTAssertFalse(called, "nothing answered")
    }

    /// A ready node looks again when machines come or go, and a minute after a look that
    /// missed a host; not on a timer otherwise, which would keep every app node's
    /// connection out of idle.
    func testLooksAgainOnlyOnAChangeOrAfterAMiss() {
        let t0 = Date(timeIntervalSince1970: 1_790_000_000)
        XCTAssertTrue(Discovery.lookAgain(hostsChanged: true, lastLook: t0, missed: false, now: t0))
        XCTAssertFalse(Discovery.lookAgain(hostsChanged: false, lastLook: t0, missed: false, now: t0.addingTimeInterval(600)),
                       "every host answered: no timer")
        XCTAssertFalse(Discovery.lookAgain(hostsChanged: false, lastLook: t0, missed: true, now: t0.addingTimeInterval(30)))
        XCTAssertTrue(Discovery.lookAgain(hostsChanged: false, lastLook: t0, missed: true, now: t0.addingTimeInterval(61)))
    }

    /// Each host is looked at again 10 seconds after its first miss and 20 after its second,
    /// then each minute, whatever the other hosts did. The first-run owner's case: their
    /// computer has no connector, so no look hears anything until their first app's node does.
    func testEachNewHostGetsItsSoonerLooksThoughNothingAnswers() {
        let laptop = "laptop.t.ts.net", chores = "chores.t.ts.net", both = [chores, laptop]
        var misses: [String: Int] = [:]
        func look(_ hosts: [String], answering: Set<String> = []) -> TimeInterval {
            misses = Discovery.misses(misses, hosts: hosts, answered: Dictionary(uniqueKeysWithValues: hosts.map { ($0, answering.contains($0)) }))
            return Discovery.missWait(misses, hosts: hosts)
        }
        XCTAssertEqual([look([laptop]), look([laptop]), look([laptop]), look([laptop])], [10, 20, 60, 60])
        XCTAssertEqual([look(both), look(both)], [10, 20], "a new app's node gets its own, though nothing answered")
        XCTAssertEqual(look(both, answering: [chores]), 60)
        XCTAssertEqual(look(both), 60, "an app that answered once gets none again")
        XCTAssertEqual(look([]), 60)
        let t0 = Date(timeIntervalSince1970: 1_790_000_000)
        XCTAssertTrue(Discovery.lookAgain(hostsChanged: false, lastLook: t0, missed: true, wait: 10, now: t0.addingTimeInterval(11)))
        XCTAssertFalse(Discovery.lookAgain(hostsChanged: false, lastLook: t0, missed: true, wait: 20, now: t0.addingTimeInterval(11)))
    }

    /// After a cold start whose first two looks fail outright, as before WireGuard's handshakes
    /// finish, a computer that missed the third, which made the node ready on another's answer,
    /// is looked at again 10 seconds on, not a minute: the quick retries spend none of its sooner
    /// looks, as on Android (NodeManagerTests.kt). A pull spends none either, but a host new to
    /// any look counts its first.
    func testTheStartUpRetriesSpendNoSoonerLook() {
        let laptop = "laptop.t.ts.net", desk = "desk.t.ts.net", both = [desk, laptop]
        var misses: [String: Int] = [:], probed: [String] = []
        func look(_ hosts: [String] = both, answering: Set<String> = [], retrying: Bool = false, pulled: Bool = false) -> TimeInterval {
            misses = Discovery.misses(misses, hosts: hosts, answered: Dictionary(uniqueKeysWithValues: hosts.map { ($0, answering.contains($0)) }),
                                      arrived: Set(hosts).subtracting(probed), retrying: retrying, pulled: pulled)
            probed = hosts
            return Discovery.missWait(misses, hosts: hosts)
        }
        _ = look()
        _ = look(retrying: true)
        XCTAssertEqual(look(answering: [laptop], retrying: true), 10, "the desk's next look after the one that made the node ready")
        XCTAssertEqual(look(answering: [laptop]), 20)
        XCTAssertEqual(look(answering: [laptop], pulled: true), 20, "a pull spends none of the desk's sooner looks")
        XCTAssertEqual(look(answering: [laptop]), 60)
        let studio = "studio.t.ts.net"
        _ = look(both + [studio], answering: [laptop])
        _ = look(both + [studio], answering: [laptop, studio], pulled: true)
        XCTAssertEqual(look(both + [studio], answering: [laptop]), 60, "a host that answers a pull is past its sooner looks")
        XCTAssertEqual(look(both + ["tv.t.ts.net"], answering: [laptop], pulled: true), 10, "a host new to a pull counts its first look")
    }

    func testRoutesOnlyTheOwnersTailnetThroughTheOwnersNode() {
        let own = "tailabc123.ts.net"
        XCTAssertEqual(Routing.route(host: "interview-coach.tailabc123.ts.net", ownerSuffix: own), .tailnetNode)
        XCTAssertEqual(Routing.route(host: "Interview-Coach.TAILABC123.ts.net.", ownerSuffix: "TailABC123.ts.net."), .tailnetNode)
        XCTAssertEqual(Routing.route(host: "recorder.tail0000.ts.net", ownerSuffix: own), .refused, "another tailnet's Funnel name")
        XCTAssertFalse(Routing.isOnOwnersTailnet(host: "interview-coach.tailabc123.ts.net", ownerSuffix: nil),
                       "no tailnet known: the owner's node carries nothing yet")
        XCTAssertEqual(Routing.route(host: "eviltailabc123.ts.net", ownerSuffix: own), .refused)
        XCTAssertEqual(Routing.route(host: "example.com", ownerSuffix: own), .refused)
        XCTAssertEqual(Routing.route(host: "tailabc123.ts.net.example.com", ownerSuffix: own), .refused)
        XCTAssertEqual(Routing.route(host: "localhost", ownerSuffix: own), .direct, "in a debug build only")
        XCTAssertEqual(Routing.route(host: "127.0.0.1", ownerSuffix: own), .refused, "loopback literals stay blocked")

        // Until the owner's tailnet is known (never signed in, or not yet reported), every
        // MagicDNS name goes through the owner's node rather than to public DNS.
        for unknown in [nil, ""] as [String?] {
            XCTAssertEqual(Routing.route(host: "interview-coach.tailabc123.ts.net", ownerSuffix: unknown), .tailnetNode)
            XCTAssertEqual(Routing.route(host: "Recorder.Tail0000.TS.NET.", ownerSuffix: unknown), .tailnetNode)
            XCTAssertEqual(Routing.route(host: "example.com", ownerSuffix: unknown), .refused)
            XCTAssertEqual(Routing.route(host: "ts.net.example.com", ownerSuffix: unknown), .refused)
            XCTAssertEqual(Routing.route(host: "localhost", ownerSuffix: unknown), .direct)
        }
    }
}

final class CappedDataTests: XCTestCase {
    /// A body is read up to `maxBody` and refused past it, counted as URLSession hands it over,
    /// after any decompression.
    func testABodyPastTheCapIsRefused() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [SizedProtocol.self]
        let session = URLSession(configuration: config)
        defer { session.invalidateAndCancel() }
        let (data, _) = try await session.cappedData(from: URL(string: "https://notes.tailabc123.ts.net/\(URLSession.maxBody)")!)
        XCTAssertEqual(data.count, URLSession.maxBody)
        do {
            _ = try await session.cappedData(for: URLRequest(url: URL(string: "https://notes.tailabc123.ts.net/\(URLSession.maxBody + 1)")!))
            XCTFail("a body past the cap was read")
        } catch let error as URLError {
            XCTAssertEqual(error.code, .dataLengthExceedsMaximum)
        }
    }
}

/// Answers with as many bytes as its path says, in 1 MiB pieces.
private final class SizedProtocol: URLProtocol {
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let url = request.url, var left = Int(url.lastPathComponent) else { return }
        client?.urlProtocol(self, didReceive: HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!,
                            cacheStoragePolicy: .notAllowed)
        while left > 0 {
            client?.urlProtocol(self, didLoad: Data(count: min(left, 1 << 20)))
            left -= 1 << 20
        }
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

/// Answers each request after a moment, refusing it while `refuses`, as a check still under
/// way when its node stops.
private final class HeldProtocol: URLProtocol {
    static var refuses = true

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        let refused = Self.refuses
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.3) { [self] in
            guard let url = request.url else { return }
            if refused {
                client?.urlProtocol(self, didFailWithError: URLError(.cannotConnectToHost))
                return
            }
            client?.urlProtocol(self, didReceive: HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!,
                                cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: Data("{}".utf8))
            client?.urlProtocolDidFinishLoading(self)
        }
    }

    override func stopLoading() {}
}

/// Serves every host a connector's manifest (with no icon) at once, except `host`, which fails
/// after `delay`.
private final class SlowHostProtocol: URLProtocol {
    static let host = "slow.tailabc123.ts.net"
    static let delay: TimeInterval = 1
    /// The paths asked for, in order: set from the loading thread, read once the fetches end.
    static var paths: [String] = []

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let url = request.url else { return }
        Self.paths.append(url.path)
        if url.host == Self.host {
            DispatchQueue.global().asyncAfter(deadline: .now() + Self.delay) { [self] in
                client?.urlProtocol(self, didFailWithError: URLError(.timedOut))
            }
            return
        }
        client?.urlProtocol(self, didReceive: HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!,
                            cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(#"{"name":"Coach","version":1}"#.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

/// Serves an app's page, manifest, ovenlight.json and icon, each an answer that would fill the
/// app in. On a `moved` host every answer is a 302, and on `broken` all but the page are a 404.
private final class StatusProtocol: URLProtocol {
    static let icon = UIGraphicsImageRenderer(size: CGSize(width: 8, height: 8)).pngData { context in
        context.fill(CGRect(x: 0, y: 0, width: 8, height: 8))
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    /// Each host and path asked for, in order.
    static let fetched = OSAllocatedUnfairLock(initialState: [String]())

    override func startLoading() {
        guard let url = request.url, let host = url.host else { return }
        Self.fetched.withLock { $0.append(host + url.path) }
        let status = host.hasPrefix("moved") ? 302 : host.hasPrefix("broken") && url.path != "/" ? 404 : 200
        let body = switch url.path {
        case OvenlightManifest.path: Data(##"{"name":"Notes App","version":1,"themeColor":"#e05a00"}"##.utf8)
        case "/manifest.json": Data(##"{"name":"Notes App","theme_color":"#e05a00"}"##.utf8)
        case "/icon.png": Self.icon
        default: Data(#"<title>Notes</title><link rel="manifest" href="/manifest.json"><link rel="apple-touch-icon" href="/icon.png">"#.utf8)
        }
        client?.urlProtocol(self, didReceive: HTTPURLResponse(url: url, statusCode: status, httpVersion: nil, headerFields: nil)!,
                            cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: body)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

final class JSONDepthTests: XCTestCase {
    /// JSON from outside the app nests 64 deep at most. Brackets in a string don't count, and
    /// a NUL, as UTF-16 JSON holds, is malformed.
    func testJSONNestedPast64IsMalformed() throws {
        for (open, close) in [("[", "]"), (#"{"a":"#, "}")] {
            let nested = { (depth: Int) in Data((String(repeating: open, count: depth) + "1" + String(repeating: close, count: depth)).utf8) }
            XCTAssertNoThrow(try nested(64).shallowJSON(), open)
            XCTAssertThrowsError(try nested(65).shallowJSON(), open)
        }
        XCTAssertNoThrow(try Data(#"{"a":"\"\#(String(repeating: "[", count: 100))"}"#.utf8).shallowJSON())
        XCTAssertThrowsError(try XCTUnwrap(#"{"a":1}"#.data(using: .utf16LittleEndian)).shallowJSON())
        XCTAssertThrowsError(try Data(#"{"a":[["#.utf8).shallowJSON(), "left open")
    }

    /// Each decode of bytes from outside the app goes through the check: JSON 100 deep, which
    /// Foundation would take, reads as malformed there, as each reads the same JSON with a
    /// plain value in its place.
    @MainActor
    func testEachReaderTakesJSON100DeepAsMalformed() async throws {
        let host = "recipes.tailabc123.ts.net"
        let key = Curve25519.KeyAgreement.PrivateKey()
        struct Answer: Decodable { var a: Int }
        let reads: [(String, (String) async throws -> Bool)] = [
            ("web manifest", { x in
                ManifestParser.metadata(fromManifest: Data(#"{"name":"Recipes","x":\#(x)}"#.utf8),
                                        manifestURL: URL(string: "https://\(host)/manifest.json")!).name != nil
            }),
            ("ovenlight.json", { x in OvenlightManifest.parse(Data(#"{"version":1,"name":"Recipes","x":\#(x)}"#.utf8)) != nil }),
            ("admin answer", { x in
                StubProtocol.answers = ["/v1/x": (200, [:], Data(#"{"a":1,"x":\#(x)}"#.utf8))]
                return (try? await AdminClient(host: host, session: StubProtocol.session()).send("GET", "/v1/x", as: Answer.self)) != nil
            }),
            ("admin error", { x in AdminAPI.errorMessage(Data(#"{"error":"no","x":\#(x)}"#.utf8)) != nil }),
            ("connector error", { x in ConnectorError(header: nil, body: Data(#"{"code":"not_found","x":\#(x)}"#.utf8)) != nil }),
            ("claim", { x in Claim.interpret(status: 200, body: Data(#"{"app":"recipes","x":\#(x)}"#.utf8)) != .retry }),
            ("whoami", { x in GuestProbe.said(Data(#"{"role":"guest","user":"Sam","userId":"guest:p-sam","x":\#(x)}"#.utf8)).userID != nil }),
            ("mailbox", { x in
                MailboxManifest.decode(Data(#"{"version":1,"kind":"copy","host":"\#(host)","seq":1,"made":"2026-10-11T14:02:07Z","entries":[],"x":\#(x)}"#.utf8)) != nil
            }),
            ("purchase proof", { x in
                let payload = Data(#"{"originalTransactionId":"7","x":\#(x)}"#.utf8).base64EncodedString()
                    .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
                return PilotLightStore.originalTransaction(of: "e30.\(payload).c2ln") != nil
            }),
            ("relay test", { x in PilotLightTest.reached(Data(#"{"result":{"status":"sent"},"x":\#(x)}"#.utf8), status: 200) }),
            ("push registration", { x in
                StubProtocol.answers = ["/__ovenlight/push": (200, [:], Data(#"{"notifies":true,"x":\#(x)}"#.utf8))]
                return await PushRegistration.post(Data("{}".utf8), to: host, session: StubProtocol.session()) == .registered(notifies: true)
            }),
            ("push", { x in
                var sender = try HPKE.Sender(recipientKey: key.publicKey, ciphersuite: PushSeal.suite, info: PushSeal.info)
                let sealed = sender.encapsulatedKey + (try sender.seal(Data(#"{"v":1,"kind":"app","id":"1","at":1,"x":\#(x)}"#.utf8)))
                return (try? PushSeal.open(sealed.base64EncodedString(), with: key)) != nil
            }),
            ("tailnet status", { x in TailnetStatus.decode(Data(#"{"BackendState":"Running","x":\#(x)}"#.utf8)) != nil }),
        ]
        let deep = String(repeating: "[", count: 100) + String(repeating: "]", count: 100)
        for (name, read) in reads {
            let plain = try await read("1")
            XCTAssertTrue(plain, name)
            let nested = try await read(deep)
            XCTAssertFalse(nested, name)
        }
    }
}

/// A public Funnel name added before the owner ever signed in routes to the owner's node;
/// signing in shows it isn't on the owner's tailnet. The view made for the owner's node
/// must never load, through the owner's node or at all, and its new one is refused.
@MainActor
final class StaleRouteTests: XCTestCase {
    private let funnel = WebApp(name: "Cool", startURL: URL(string: "https://cool.attacker.ts.net/")!)

    func testAViewIsStaleOnceTheRouteNamesAnotherNode() {
        let owner = MembershipNode(id: Membership.ownerID) { nil }
        func node(for app: WebApp, ownerSuffix: String?, guest: MembershipNode? = nil) -> MembershipNode? {
            Routing.node(for: app, owner: owner, ownerSuffix: ownerSuffix) { _ in guest }
        }

        let built = node(for: funnel, ownerSuffix: nil)
        XCTAssertTrue(built === owner, "never signed in: it waits behind the owner's sign-in")
        XCTAssertTrue(Routing.mayLoad(built: built, current: node(for: funnel, ownerSuffix: nil)))

        let signedIn = node(for: funnel, ownerSuffix: "tailabc123.ts.net")
        XCTAssertNil(signedIn, "another tailnet's name has no node")
        XCTAssertFalse(Routing.mayLoad(built: built, current: signedIn), "the owner's node is no longer its route")
        XCTAssertFalse(Routing.mayLoad(built: nil, current: owner), "nor the other way round")
        XCTAssertTrue(Routing.mayLoad(built: nil, current: nil))

        var shared = funnel
        shared.membershipID = "m1"
        let guest = MembershipNode(id: "m1") { nil }
        let sharedBuilt = node(for: shared, ownerSuffix: nil, guest: guest)
        XCTAssertTrue(sharedBuilt === guest)
        XCTAssertTrue(Routing.mayLoad(built: sharedBuilt, current: node(for: shared, ownerSuffix: "tailabc123.ts.net", guest: guest)))
        XCTAssertFalse(Routing.mayLoad(built: sharedBuilt, current: node(for: shared, ownerSuffix: nil)), "its membership is gone")
    }

    func testAStaleViewNeverLoadsAndIsMadeAgain() async {
        let defaults = UserDefaults.standard
        let key = MembershipNode.ownerSuffixKey
        let saved = defaults.string(forKey: key)
        defaults.removeObject(forKey: key)
        defer { defaults.set(saved, forKey: key) }
        let pool = WebViewPool.shared
        defer { pool.discard(funnel.id) }

        let (view, stale) = pool.webView(for: funnel)
        XCTAssertTrue(stale.node === NodeManager.shared.owner)

        let replaced = expectation(description: "replaced")
        replaced.assertForOverFulfill = false
        let watch = pool.objectWillChange.sink { replaced.fulfill() }
        defer { watch.cancel() }
        // The owner signs in, to a tailnet this host isn't on, while the app waits.
        defaults.set("tailabc123.ts.net", forKey: key)
        await fulfillment(of: [replaced], timeout: 3)

        XCTAssertNil(view.url, "nothing loaded through the owner's node")
        let (fresh, current) = pool.webView(for: funnel)
        XCTAssertFalse(fresh === view)
        XCTAssertFalse(current === stale)
        XCTAssertNil(current.node, "made again, refused")
    }

    /// Remembers `suffix` as the owner's tailnet for one test.
    private func rememberOwnerSuffix(_ suffix: String) {
        let defaults = UserDefaults.standard
        let key = MembershipNode.ownerSuffixKey
        let saved = defaults.string(forKey: key)
        defaults.set(suffix, forKey: key)
        addTeardownBlock { @MainActor in defaults.set(saved, forKey: key) }
    }

    /// A pooled view of the owner's old tailnet must not get the owner's node again when it
    /// restarts after Sign Out, signed in to another tailnet.
    func testLoggingOutDropsTheViewsTheOwnersNodeCarried() {
        rememberOwnerSuffix("taila.ts.net")
        let pool = WebViewPool.shared
        let owner = NodeManager.shared.owner
        let own = WebApp(name: "Foo", startURL: URL(string: "https://foo.taila.ts.net/")!)
        let refused = WebApp(name: "Site", startURL: URL(string: "https://site.example.invalid/")!)
        defer { pool.discard(own.id); pool.discard(refused.id) }
        let (ownView, _) = pool.webView(for: own)
        let (refusedView, _) = pool.webView(for: refused)
        XCTAssertNotNil(owner.stores[own.id])

        var changed = false
        let watch = pool.objectWillChange.sink { changed = true }
        defer { watch.cancel() }
        pool.discard(attachedTo: owner)

        XCTAssertTrue(changed, "an app on screen fetches a new view")
        XCTAssertNil(owner.stores[own.id], "the node's next start routes nothing of the old tailnet")
        XCTAssertFalse(pool.webView(for: own).0 === ownView)
        XCTAssertTrue(pool.webView(for: refused).0 === refusedView, "views on other routes stay")
    }

    func testANewOwnerTailnetRefusesTheOldOnesApps() async throws {
        rememberOwnerSuffix("taila.ts.net")
        let pool = WebViewPool.shared
        let owner = NodeManager.shared.owner
        let own = WebApp(name: "Foo", startURL: URL(string: "https://foo.taila.ts.net/")!)
        defer { pool.discard(own.id) }
        let (view, _) = pool.webView(for: own)
        XCTAssertNotNil(owner.stores[own.id])

        MembershipNode.rememberOwnerSuffix("tailb.ts.net")

        XCTAssertNil(NodeManager.shared.session(for: own), "no page or icon fetch goes to public DNS")
        XCTAssertNil(NodeManager.shared.uploadSession(for: own, timeout: 1), "nor feedback")
        XCTAssertTrue(MailDraft.problemReport(for: own).body.contains("Connection: Refused (on no known tailnet)"))
        XCTAssertNil(owner.stores[own.id], "dropped at once, not at the next probe or open")
        let (fresh, coordinator) = pool.webView(for: own)
        XCTAssertFalse(fresh === view)
        XCTAssertNil(coordinator.node, "the old tailnet's name has no node")
        XCTAssertEqual(fresh.configuration.websiteDataStore.proxyConfigurations.map(\.debugDescription),
                       [MembershipNode.closedProxy.debugDescription], "its store refuses every connection")
        for _ in 0..<100 where coordinator.gate != .unreachable { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(coordinator.gate, .unreachable, "Can't Reach, with no probe")
        XCTAssertNil(fresh.url, "nothing loaded")
    }
}

/// An app removed while its cover is closing (Leave from its menu, access ended) must not
/// come back as a hidden web view, with its data store made again.
@MainActor
final class AppHostViewTests: XCTestCase {
    private var dir: URL!

    override func setUp() {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: dir)
    }

    private func render(_ app: WebApp, registry: AppRegistry) {
        let host = UIHostingController(rootView: AppHostView(app: app, onClose: {}, onLeave: {})
            .environmentObject(registry)
            .environmentObject(NodeManager.shared)
            .environmentObject(LockManager()))
        // SwiftUI evaluates a body only in a window.
        guard let scene = UIApplication.shared.connectedScenes.first as? UIWindowScene else { return XCTFail("no scene") }
        let window = UIWindow(windowScene: scene)
        window.rootViewController = host
        window.isHidden = false
        host.view.layoutIfNeeded()
        window.isHidden = true
    }

    func testAnAppNoLongerListedGetsNoWebView() {
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let listed = registry.add(url: URL(string: "https://listed.tail0000.ts.net/")!)
        let removed = WebApp(name: "Gone", startURL: URL(string: "https://gone.tail0000.ts.net/")!)
        defer { WebViewPool.shared.discard(listed.id); WebViewPool.shared.discard(removed.id) }
        let owner = NodeManager.shared.owner

        render(listed, registry: registry)
        XCTAssertNotNil(owner.stores[listed.id], "a listed app gets its view")
        render(removed, registry: registry)
        XCTAssertNil(owner.stores[removed.id], "no view, no store, nothing attached to a node")
    }

    /// When the phone's own connection never came up, the screen says Couldn't Connect over
    /// Wi-Fi and points at the phone; the owner's and a guest's Can't Reach keep the computer.
    func testAPhoneThatNeverConnectedSeesCouldntConnect() throws {
        let coach = WebApp(name: "Coach", startURL: URL(string: "https://coach.example.ts.net/")!)
        let failed = try XCTUnwrap(LoadErrorView.failure(for: .notConnected, app: coach, refused: false, cantReachDetail: "asleep"))
        XCTAssertEqual(failed.title, "Couldn’t Connect")
        XCTAssertEqual(failed.message, "Check that your phone is online, then try again.")
        XCTAssertEqual(failed.symbol, "wifi.exclamationmark")
        CopyRules.assertNeutral(failed.message)
        let unreachable = try XCTUnwrap(LoadErrorView.failure(for: .unreachable, app: coach, refused: false, cantReachDetail: "asleep"))
        XCTAssertEqual(unreachable.title, ConnectionCopy.cantReach("Coach"))
        XCTAssertEqual(unreachable.message, "asleep")
        XCTAssertEqual(unreachable.symbol, LoadErrorView.cantReachSymbol)
        XCTAssertEqual(LoadErrorView.failure(for: .offline, app: coach, refused: false, cantReachDetail: "asleep")?.symbol, "wifi.exclamationmark")
        XCTAssertNil(LoadErrorView.failure(for: .ready, app: coach, refused: false, cantReachDetail: "asleep"))
    }

    /// A starter past its expiry that can't reach its computer, with no copy to open, says the
    /// invite no longer works, in joining's words, and not that the computer may be asleep. One
    /// still within its expiry says Can't Reach.
    func testAnExpiredStarterSaysItsInviteNoLongerWorks() throws {
        var coach = WebApp(name: "Coach", startURL: URL(string: "https://coach.example.ts.net/")!)
        coach.membershipID = "m1"
        coach.sharedBy = "Sam"
        coach.starterExpires = .now + 3600
        let waiting = try XCTUnwrap(LoadErrorView.failure(for: .unreachable, app: coach, refused: false, cantReachDetail: "asleep"))
        XCTAssertEqual(waiting.title, ConnectionCopy.cantReach("Coach"))
        XCTAssertEqual(waiting.message, "asleep")
        coach.starterExpires = .now - 1
        let ended = try XCTUnwrap(LoadErrorView.failure(for: .unreachable, app: coach, refused: false, cantReachDetail: "asleep"))
        XCTAssertEqual(ended.title, "This Invite No Longer Works")
        XCTAssertEqual(ended.message, "Invites expire, and each works only once. Ask Sam for a new one.")
        XCTAssertEqual(LoadErrorView.failure(for: .offline, app: coach, refused: false, cantReachDetail: "asleep")?.title, ConnectionCopy.offline,
                       "offline, being online comes first")
    }

    /// An expired starter's screen offers no Try Again, which can't help, and Back to Apps is
    /// its one button, as joining's is for an invite that ran out. Can't Reach within the expiry
    /// keeps Try Again.
    func testAnExpiredStartersScreenOffersNoTryAgain() throws {
        var coach = WebApp(name: "Coach", startURL: URL(string: "https://coach.example.ts.net/")!)
        coach.membershipID = "m1"
        coach.sharedBy = "Sam"
        coach.starterExpires = .now + 3600
        func screen() throws -> LoadErrorView {
            LoadErrorView(try XCTUnwrap(LoadErrorView.failure(for: .unreachable, app: coach, refused: false, cantReachDetail: "asleep")),
                          refused: false, retry: {}, close: {})
        }
        let waiting = try screen()
        XCTAssertNotNil(waiting.retry, "Can't Reach keeps Try Again")
        XCTAssertFalse(waiting.backIsPrimary)
        coach.starterExpires = .now - 1
        let ended = try screen()
        XCTAssertNil(ended.retry, "an invite that ran out offers no Try Again")
        XCTAssertTrue(ended.backIsPrimary, "Back to Apps is its one button")
    }

    /// The owner's Can't Reach sets the command to run, ovenlight doctor, in a monospaced face.
    func testCantReachSetsTheCommandInAMonospacedFace() {
        let styled = LoadErrorView.styled(ConnectionCopy.cantReachDetail(sharedBy: nil))
        let code = styled.runs.filter { $0.inlinePresentationIntent == .code }.map { String(styled[$0.range].characters) }
        XCTAssertEqual(code, ["ovenlight doctor"])
        XCTAssertEqual(String(styled.characters), ConnectionCopy.cantReachDetail(sharedBy: nil), "the words stay")
        XCTAssertTrue(LoadErrorView.styled(ConnectionCopy.cantReachDetail(sharedBy: "Sam")).runs.allSatisfy { $0.inlinePresentationIntent == nil },
                      "a guest's names no command")
    }

    /// VoiceOver hears the node's screen as it comes up, before a first load as over a page.
    func testTheNodesScreenIsAnnouncedBeforeTheFirstLoad() {
        XCTAssertEqual(NodeActionOverlay.coverStatus(app: "Coach", loadError: nil, nodeAction: .signIn,
                                                     gateFailure: nil, pageShows: false),
                       ConnectionCopy.signIn(toOpen: "Coach"))
    }
}

final class FrontReturnTests: XCTestCase {
    /// A locked return does its work once: Face ID's prompt makes Ovenlight inactive and active
    /// again without leaving it.
    func testOnlyTheFirstActivationAndTheFirstAfterTheBackgroundAreReturns() {
        var front = FrontReturn()
        let phases: [ScenePhase] = [.inactive, .active, .inactive, .active, .background, .inactive, .active, .inactive, .active]
        XCTAssertEqual(phases.map { front.cameBack($0) }, [false, true, false, false, false, false, true, false, false])
    }
}

final class AppLoadGateTests: XCTestCase {
    /// A stuck node's screen covers the page, as sign-in's and approval's do, and no waiting
    /// gets past it, so a look for the computer stops there.
    func testALookForTheComputerStopsUnderTheNodesScreen() {
        XCTAssertEqual(AppLoadGate.liveLook(.failed(ConnectionCopy.stuck), online: true), .stop)
        XCTAssertEqual(AppLoadGate.liveLook(.failed(ConnectionCopy.stuck), online: false), .stop)
        XCTAssertEqual(AppLoadGate.liveLook(.awaitingApproval, online: true), .stop)
        XCTAssertEqual(AppLoadGate.liveLook(.failed("Couldn't connect"), online: true), .wait, "another failure starts again")
        XCTAssertEqual(AppLoadGate.liveLook(.ready, online: true), .probe)
    }

    /// Only busy time counts toward giving up: a slow sign-in or approval, which waits for the
    /// owner, or a late Try Again on a failed node, doesn't end on Can't Reach once the node
    /// starts again.
    func testTheNodeDeadlineCountsOnlyBusyTime() {
        let t0 = Date(timeIntervalSince1970: 1_790_000_000)
        var since: Date?
        XCTAssertEqual(AppLoadGate.nodeDeadline(busySince: &since, state: .starting, now: t0), t0.addingTimeInterval(30))
        XCTAssertEqual(AppLoadGate.nodeDeadline(busySince: &since, state: .connecting, now: t0.addingTimeInterval(10)),
                       t0.addingTimeInterval(30), "still the same busy stretch")
        XCTAssertNil(AppLoadGate.nodeDeadline(busySince: &since, state: .ready, now: t0.addingTimeInterval(12)))
        XCTAssertEqual(AppLoadGate.nodeDeadline(busySince: &since, state: .retrying(attempt: 1), now: t0.addingTimeInterval(14)),
                       t0.addingTimeInterval(30), "a moment of ready between retries doesn't start it over")
        XCTAssertNil(AppLoadGate.nodeDeadline(busySince: &since, state: .needsLogin(URL(string: "https://login.example.com")!),
                                              now: t0.addingTimeInterval(25)))
        XCTAssertNil(AppLoadGate.nodeDeadline(busySince: &since, state: .awaitingApproval, now: t0.addingTimeInterval(90)))
        XCTAssertEqual(AppLoadGate.nodeDeadline(busySince: &since, state: .connecting, now: t0.addingTimeInterval(120)),
                       t0.addingTimeInterval(150), "a new busy stretch after the sign-in")
        XCTAssertNil(AppLoadGate.nodeDeadline(busySince: &since, state: .failed(ConnectionCopy.couldNotStart),
                                              now: t0.addingTimeInterval(130)))
        XCTAssertEqual(AppLoadGate.nodeDeadline(busySince: &since, state: .starting, now: t0.addingTimeInterval(160)),
                       t0.addingTimeInterval(190), "a new busy stretch after Try Again")
    }

    /// A live page's call that missed its computer starts one look at a time, and says so only
    /// once a look still can't reach the computer a few seconds after the miss: one call that
    /// failed, and the look right after it, say nothing.
    func testACallThatMissedSaysSoOnlyOnceALookStillCantReachTheComputer() {
        let t0 = Date(timeIntervalSince1970: 1_790_000_000)
        var watch = CallWatch()
        XCTAssertTrue(watch.missed(at: t0), "the first miss starts a look")
        XCTAssertFalse(watch.missed(at: t0.addingTimeInterval(1)), "a look is already under way")
        watch.lookMissed(at: t0.addingTimeInterval(1))
        XCTAssertFalse(watch.failing, "a look right after the miss")
        watch.looking = true
        watch.lookMissed(at: t0.addingTimeInterval(CallWatch.confirm))
        XCTAssertTrue(watch.failing)
        XCTAssertFalse(watch.looking, "Try Again's look has its answer")
    }

    /// A miss within `confirm` of a call or look that reached the computer starts no look: a
    /// page retrying on its own every second doesn't probe the computer each time.
    func testAMissRightAfterTheComputerAnsweredStartsNoLook() {
        let t0 = Date(timeIntervalSince1970: 1_790_000_000)
        var watch = CallWatch()
        watch.reached(at: t0)
        XCTAssertFalse(watch.missed(at: t0.addingTimeInterval(1)), "a second after the computer answered")
        XCTAssertTrue(watch.missed(at: t0.addingTimeInterval(CallWatch.confirm)))
    }

    private func run(_ events: [AppLoadGate.Event], from gate: AppLoadGate = .waiting) -> AppLoadGate {
        events.reduce(gate) { $0.next($1) }
    }

    func testLoadsOnlyAfterTheNodeIsReadyAndTheHostAnswers() {
        XCTAssertEqual(run([.reached]), .waiting, "a probe can't count before the node is ready")
        XCTAssertEqual(run([.nodeReady]), .probing)
        XCTAssertEqual(run([.nodeReady, .nodeNotReady, .reached]), .waiting, "a node restart sends it back to waiting")
        XCTAssertEqual(run([.nodeReady, .nodeNotReady, .nodeReady, .reached]), .ready)
    }

    func testALoadedPageStaysThroughNodeRestarts() {
        XCTAssertEqual(run([.nodeNotReady, .gaveUp], from: .ready), .ready)
        XCTAssertEqual(run([.loadFailed], from: .ready), .waiting, "a failed first navigation checks the path again")
        XCTAssertEqual(run([.retry], from: .ready), .waiting, "Reload checks the path before reloading")
    }

    func testGivingUpWaitsForRetry() {
        let gaveUp = run([.nodeReady, .gaveUp])
        XCTAssertEqual(gaveUp, .unreachable)
        XCTAssertEqual(run([.nodeReady, .reached], from: gaveUp), gaveUp, "only Retry leaves it")
        XCTAssertEqual(run([.retry], from: gaveUp), .waiting)
    }

    /// What every released connector, 1.0.0 to 1.0.6, sends for an app that isn't running.
    func testTheConnectorsAppDownAnswer() {
        XCTAssertTrue(AppLoadGate.appIsDown(status: 502, header: "unavailable"))
        XCTAssertTrue(AppLoadGate.appIsDown(status: 502, header: " unavailable "))
        XCTAssertFalse(AppLoadGate.appIsDown(status: 502, header: nil), "the app's own 502 is its page")
        XCTAssertFalse(AppLoadGate.appIsDown(status: 503, header: "unavailable"))
        XCTAssertFalse(AppLoadGate.appIsDown(status: 403, header: "not_invited"))
        XCTAssertFalse(AppLoadGate.appIsDown(status: nil, header: nil))
        CopyRules.assertNeutral(ConnectionCopy.notResponding("Coach", sharedBy: "Riley"))
    }

    func testAPhoneWithNoNetworkGivesUpAtOnceAndOpensOnceItHasOne() {
        XCTAssertEqual(run([.offline]), .offline, "nothing to wait for or probe")
        XCTAssertEqual(run([.nodeReady, .offline]), .offline)
        XCTAssertEqual(run([.nodeReady, .reached, .gaveUp], from: .offline), .offline, "only a network, or Retry, leaves it")
        XCTAssertEqual(run([.online], from: .offline), .waiting)
        XCTAssertEqual(run([.retry], from: .offline), .waiting)
        XCTAssertEqual(run([.offline], from: .ready), .ready, "a loaded page stays")
        XCTAssertEqual(run([.offline], from: .unreachable), .unreachable)
    }

    /// When Ovenlight's own connection never came up, Can't Reach says to check the phone's
    /// network, not the computer; an unanswered probe, or a node up and still retrying the
    /// computers, still points at the computer.
    func testCantReachSaysWhenThePhoneNeverConnected() {
        let gaveUp = run([.nodeNotReady, .nodeGaveUp])
        XCTAssertEqual(gaveUp, .notConnected)
        XCTAssertEqual(run([.nodeReady, .reached], from: gaveUp), gaveUp, "only Retry leaves it")
        XCTAssertEqual(run([.retry], from: gaveUp), .waiting)
        XCTAssertEqual(run([.nodeReady, .gaveUp]), .unreachable)
        // At the node's deadline.
        XCTAssertEqual(run([.nodeNotReady, AppLoadGate.nodeGiveUp(.connecting)]), .notConnected)
        XCTAssertEqual(run([.nodeNotReady, AppLoadGate.nodeGiveUp(.starting)]), .notConnected)
        XCTAssertEqual(run([.nodeNotReady, AppLoadGate.nodeGiveUp(.retrying(attempt: 3))]), .unreachable)
        XCTAssertEqual(ConnectionCopy.notConnected, "Ovenlight couldn’t connect. Check that you’re online, then try again.")
        CopyRules.assertNeutral(ConnectionCopy.notConnected)
    }

    func testAComputerListedOfflineOpensTheAppWhenItAnswers() {
        let gaveUp = run([.nodeReady, .gaveUp])
        XCTAssertEqual(run([.woke], from: gaveUp), .ready, "a quiet retry answered")
        XCTAssertEqual(run([.woke]), .waiting, "only after giving up")
        XCTAssertEqual(run([.nodeReady, .woke]), .probing)
    }

    func testACopyStandsInFromAnyStateAndGoesLiveWhenTheComputerAnswers() {
        for gate in [AppLoadGate.waiting, .probing, .offline, .unreachable, .notConnected, .ready] {
            XCTAssertEqual(run([.showCopy], from: gate), .copy, "\(gate)")
        }
        XCTAssertEqual(run([.nodeReady, .nodeNotReady, .gaveUp, .offline, .online, .loadFailed], from: .copy), .copy,
                       "a copy stays through node restarts and the network coming and going")
        XCTAssertEqual(run([.reached], from: .copy), .ready)
        XCTAssertEqual(run([.woke], from: .copy), .ready, "a quiet retry answered")
        XCTAssertEqual(run([.retry], from: .copy), .waiting)
    }

    /// A node coming up changes twice in one turn, its status and then its state, while an
    /// app opening waits on it: the wait ends at the first. Nothing shows when the wait starts
    /// listening, which a busy computer can hold back, so the two come again until it ends.
    @MainActor
    func testAWaitOnANodeEndsAtTheFirstOfTwoChanges() async throws {
        let node = MembershipNode(id: "m1") { nil }
        let start = ContinuousClock.now
        let wait = Task { await WebCoordinator.change(of: node, before: nil) }
        let changes = Task { @MainActor in
            while !Task.isCancelled {
                node.objectWillChange.send()
                node.objectWillChange.send()
                try? await Task.sleep(for: .milliseconds(20))
            }
        }
        await wait.value
        changes.cancel()
        XCTAssertLessThan(ContinuousClock.now - start, .milliseconds(900), "the change ended it, not the one-second cap")
    }
}

final class ConnectionStateTests: XCTestCase {
    func testTilesFlagOnlyTailnetAppsThatDidNotAnswer() {
        let coach = "interview-coach.tailabc123.ts.net"
        func offline(_ host: String = coach, connector: Bool = true, node: NodeState = .ready, answers: [String: Bool]? = [coach: true],
                     listed: Bool = false, online: Bool = true) -> Bool {
            NodeManager.isOffline(host: host, hasConnector: connector, nodeState: node, answers: answers, listedOffline: listed, online: online)
        }
        XCTAssertFalse(offline())
        XCTAssertFalse(offline("Interview-Coach.tailabc123.ts.net"), "hosts compare normalized")
        XCTAssertTrue(offline(answers: [coach: false]))
        XCTAssertTrue(offline(answers: ["other.tailabc123.ts.net": true]), "not probed: its machine is offline")
        XCTAssertTrue(offline(answers: [:]), "what a node records when nothing was left to probe")
        XCTAssertFalse(offline(answers: nil), "nothing before the first probe")
        XCTAssertFalse(offline(node: .connecting, answers: [coach: false]), "the launcher shows the connection itself")
        // An app with no connector, added by address: a look's answer says nothing of it.
        let nas = "nas.tailabc123.ts.net"
        XCTAssertFalse(offline(nas, connector: false, answers: [coach: true]), "its computer missing from the look")
        XCTAssertFalse(offline(nas, connector: false, answers: [coach: true, nas: false]), "its computer silent on the connector's port")
        XCTAssertFalse(offline(nas, connector: false, answers: nil))
        XCTAssertTrue(offline(nas, connector: false, answers: [coach: true], listed: true), "the network lists its computer offline")
        XCTAssertTrue(offline(nas, connector: false, answers: [coach: true], online: false), "the phone is offline")
        XCTAssertFalse(offline(nas, connector: false, node: .connecting, listed: true), "the launcher shows the connection itself")
    }

    /// A phone with no network reaches none of its apps, though the node still reads ready and
    /// every computer answered its last probe: each tile shows it before the tap.
    func testTilesFlagEveryAppWhileThePhoneIsOffline() {
        let coach = "interview-coach.tailabc123.ts.net"
        XCTAssertTrue(NodeManager.isOffline(host: coach, hasConnector: true, nodeState: .ready, answers: [coach: true], listedOffline: false,
                                            online: false))
        XCTAssertTrue(NodeManager.isOffline(host: coach, hasConnector: true, nodeState: .connecting, answers: nil, listedOffline: false,
                                            online: false), "nor before the node is up")
    }

    /// A tile that can't be reached dims with no dot, and one that opens as its copy keeps its
    /// color with the clock badge.
    @MainActor
    func testATileThatCantBeReachedDimsWithNoDot() {
        let made = Date()
        XCTAssertTrue(AppTile.dims(offline: true, copyMade: nil))
        XCTAssertFalse(AppTile.badged(offline: true, copyMade: nil), "no dot")
        XCTAssertFalse(AppTile.dims(offline: true, copyMade: made))
        XCTAssertTrue(AppTile.badged(offline: true, copyMade: made), "the copy's clock")
        XCTAssertFalse(AppTile.dims(offline: false, copyMade: nil))
        XCTAssertFalse(AppTile.badged(offline: false, copyMade: made))
    }

    /// A tile's long-press preview says what its badge means, and only when it has one. The
    /// tile says the same to VoiceOver.
    func testAPreviewSaysWhatItsTilesBadgeMeans() {
        let now = Date()
        let made = now.addingTimeInterval(-60)
        XCTAssertEqual(AppPreviewCard.badge(offline: true, copyMade: made, phoneOffline: true, now: now),
                       "Opens a saved copy from \(ConnectionCopy.copyTime(made, now: now))")
        XCTAssertEqual(AppPreviewCard.badge(offline: true, copyMade: nil, phoneOffline: false, now: now), "Can’t be reached")
        XCTAssertEqual(AppPreviewCard.badge(offline: true, copyMade: nil, phoneOffline: true, now: now), "Offline",
                       "the phone is what's offline")
        XCTAssertNil(AppPreviewCard.badge(offline: false, copyMade: made, phoneOffline: false, now: now), "no badge on the tile")
    }

    /// A sign-in that ended (it expired, or the phone left the account) says so, rather than
    /// showing the first-run card again.
    func testAnEndedSignInSaysSo() {
        let ended = TailnetBanner.signIn(before: true)
        XCTAssertEqual(ended.title, "Sign In Again")
        XCTAssertEqual(ended.message, "This \(ConnectionCopy.device)’s Tailscale sign-in ended. Sign in again to reach your computers.")
        XCTAssertEqual(ended.button, "Sign In")
        XCTAssertEqual(TailnetBanner.signIn(before: false).title, "Connect Your Computers")
    }

    /// The first Connect card has a way back from Use My Own Computers: to an invite when the
    /// welcome screen is where it lands, else Not Now. Sign In Again has none.
    /// Use a Different Account asks first when it would take the apps found on the owner's
    /// computers, as Sign Out does. Apps added by hand and shared apps stay.
    func testADifferentAccountAsksFirstWhenFoundAppsWouldGo() {
        let url = URL(string: "https://recipes.tailabc123.ts.net/")!
        var shared = WebApp(name: "Recipe Box", startURL: url, discovered: true)
        shared.membershipID = "m1"
        XCTAssertFalse(OwnerApprovalPrompt.asksFirst([]))
        XCTAssertFalse(OwnerApprovalPrompt.asksFirst([shared, WebApp(name: "Notes", startURL: url)]))
        XCTAssertTrue(OwnerApprovalPrompt.asksFirst([shared, WebApp(name: "Pantry", startURL: url, discovered: true)]))
    }

    func testTheConnectCardHasAWayBack() {
        XCTAssertEqual(TailnetBanner.wayBack(signedInBefore: false, toWelcome: true), "I Have an Invite Instead")
        XCTAssertEqual(TailnetBanner.wayBack(signedInBefore: false, toWelcome: false), "Not Now")
        XCTAssertNil(TailnetBanner.wayBack(signedInBefore: true, toWelcome: true))
    }
}

final class AcknowledgementsTests: XCTestCase {
    /// scripts/build-tailscalekit.sh writes the licenses into the framework the app embeds,
    /// and the app bundles the wordmark font's.
    func testTheAppShipsTheLicenses() throws {
        let notices = try XCTUnwrap(AcknowledgementsView.notices)
        XCTAssertTrue(notices.contains("Go standard library"))
        XCTAssertTrue(notices.contains("github.com/tailscale/libtailscale"))
        XCTAssertTrue(AcknowledgementsView.paragraphs.contains { $0.isHeading && $0.text == "Literata" }, "the font's license has its own heading")
    }

    /// A module's title underlined with `=` shows as a heading.
    func testASectionTitleIsAHeading() {
        XCTAssertEqual(AcknowledgementsView.heading("Go standard library\n==================="), "Go standard library")
        XCTAssertNil(AcknowledgementsView.heading("Copyright 2009 The Go Authors."))
        XCTAssertNil(AcknowledgementsView.heading("Source Serif\n------------"), "only = underlines a heading")
    }

    /// Lines wrapped for 80 columns run on as prose, but a list item starts a line of its own,
    /// and a rule of dashes and a centered title stand alone, as on Android.
    func testProseRunsOnButListItemsAndRulesBreak() {
        let bullets = "   * Redistributions of source code must retain the above copyright\nnotice, this list of conditions.\n   * Neither the name"
        XCTAssertEqual(AcknowledgementsView.reflow(bullets),
                       "* Redistributions of source code must retain the above copyright notice, this list of conditions.\n* Neither the name")
        let items = "(a) You must give\n    any other recipients;\n(b) You must cause\n1. Grant. Subject to\n2) Two\n- Dash item\nrunning on"
        XCTAssertEqual(AcknowledgementsView.reflow(items),
                       "(a) You must give any other recipients;\n(b) You must cause\n1. Grant. Subject to\n2) Two\n- Dash item running on")
        XCTAssertEqual(AcknowledgementsView.reflow("-----\nSIL OPEN FONT LICENSE\n-----\nPREAMBLE"),
                       "-----\nSIL OPEN FONT LICENSE\n-----\nPREAMBLE", "a rule stands alone")
        XCTAssertEqual(AcknowledgementsView.reflow("---------------------\nFiles: snappy/*\nFiles: internal/snapref/*"),
                       "---------------------\nFiles: snappy/* Files: internal/snapref/*", "the line after a rule starts fresh")
        let title = "                                 Apache License\n                           Version 2.0, January 2004\n   TERMS AND CONDITIONS\n   FOR USE"
        XCTAssertEqual(AcknowledgementsView.reflow(title), "Apache License\nVersion 2.0, January 2004\nTERMS AND CONDITIONS FOR USE",
                       "a centered line stands alone at the margin")
    }
}

@MainActor
final class NodeManagerTests: XCTestCase {
    func testRemovingAGuestLogsOutAndForgetsItsRoute() async throws {
        let nodes = NodeManager.shared
        let invite = InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: "tskey-1", owner: "Riley",
                                app: "echo-board", invite: UUID().uuidString, host: "echo-board.taildef456.ts.net", name: "Echo Board", to: "Sam")
        let membership = Membership(invite: invite)
        nodes.memberships.upsert(membership)
        XCTAssertNotNil(nodes.guests[membership.id])
        let directory = NodeManager.stateDirectory(for: membership.id)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)

        // Twice at once, as Leave and the orphan sweep can: one removal, so one deletion of the
        // membership (each deletion publishes the list, removing something or not).
        var deletions = 0
        let watch = nodes.memberships.$memberships.dropFirst().sink { _ in deletions += 1 }
        defer { watch.cancel() }
        async let first: Void = nodes.removeGuest(membership.id)
        async let second: Void = nodes.removeGuest(membership.id)
        _ = await (first, second)
        XCTAssertEqual(deletions, 1)
        XCTAssertNil(nodes.guests[membership.id])
        XCTAssertNil(nodes.memberships[membership.id])
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path))
    }

    /// An icon or a probe can hold the node's session across its awaits while the node stops
    /// (a guest leaving, a restart): its next request fails, and doesn't take Ovenlight down.
    func testASessionHeldAcrossAStopStillTakesRequests() async throws {
        let id = UUID().uuidString
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "session-test") }
        defer { try? FileManager.default.removeItem(at: NodeManager.stateDirectory(for: id)) }
        await node.start()
        let session = try XCTUnwrap(node.session(), "up, with its proxy")
        await node.stop()
        let answer = try? await session.data(from: URL(string: "https://app.tail0000.ts.net/")!)
        XCTAssertNil(answer, "the node is gone")
    }

    /// An owner node at NeedsLogin with no sign-in page asks for one every ten polls, not only
    /// at the tenth: one ask that fails would otherwise leave it with no page until a restart.
    func testAnOwnerNodeWithNoSignInPageAsksAgainEveryTenPolls() {
        let asks = (0...30).filter(MembershipNode.asksForSignInPage(atPoll:))
        XCTAssertEqual(asks, [10, 20, 30])
    }

    /// The work ending first wins and cancels the wait, and a wait that ends first loses.
    func testFirstResultEndsAtTheWorkAndCancelsTheWait() async {
        let waited = FirstResult<Bool>()
        let won = await FirstResult<Bool>.ended(Task {}) {
            try? await Task.sleep(for: .seconds(30))
            waited.offer(Task.isCancelled)
        }
        XCTAssertTrue(won)
        let cancelled = await waited.value
        XCTAssertTrue(cancelled, "the wait went on")
        let stuck = FirstResult<Void>()
        let lost = await FirstResult<Bool>.ended(Task { await stuck.value }) {}
        XCTAssertFalse(lost)
        stuck.offer(())
    }

    /// A return to the front while the node logs out leaves the front proxy stopped, so a web
    /// view made then can't go through the node on its way out.
    @MainActor
    func testALogoutKeepsTheFrontProxyStopped() async throws {
        let id = UUID().uuidString
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "logout-test") }
        defer { try? FileManager.default.removeItem(at: NodeManager.stateDirectory(for: id)) }
        await node.start()
        node.stepLimit = .milliseconds(100)
        XCTAssertTrue(node.front.isRunning)
        node.askLoopback = { _ in true }
        node.sendLogout = { _ in }
        let closing = FirstResult<Void>(), released = FirstResult<Void>()
        node.closeNode = { closing.offer(()); await released.value; try await $0.close() }
        let logout = Task { await node.logOutAndForget() }
        await closing.value
        await node.ensureRunning()
        XCTAssertFalse(node.front.isRunning, "back on during the logout")
        released.offer(())
        await logout.value
    }

    /// A logout that begins after a return to the front passed the logout check, but before the
    /// front proxy's start began, still leaves it stopped: the start is not the one the stop
    /// overtook, so the node checks again where the start returns.
    @MainActor
    func testALogoutBetweenTheCheckAndTheStartKeepsTheFrontProxyStopped() async throws {
        let id = UUID().uuidString
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "logout-gap-test") }
        defer { try? FileManager.default.removeItem(at: NodeManager.stateDirectory(for: id)) }
        await node.start()
        node.stepLimit = .milliseconds(100)
        node.front.stop()
        XCTAssertFalse(node.front.isRunning)
        node.askLoopback = { _ in true }
        node.sendLogout = { _ in }
        let begun = FirstResult<Void>(), proceed = FirstResult<Void>()
        node.front.beforeStart = { begun.offer(()); await proceed.value }
        let foreground = Task { await node.ensureRunning() }
        await begun.value
        let closing = FirstResult<Void>(), released = FirstResult<Void>()
        node.closeNode = { closing.offer(()); await released.value; try await $0.close() }
        let logout = Task { await node.logOutAndForget() }
        await closing.value
        proceed.offer(())
        await foreground.value
        XCTAssertFalse(node.front.isRunning, "back on during the logout")
        released.offer(())
        await logout.value
    }

    /// A logout's wait for it to be stuck runs on its step's own clock, which starts once the
    /// step ahead of it ends: one that ends within its limit, though past it from the call, isn't.
    @MainActor
    func testALogoutBehindASlowStepIsStuckOnlyByItsOwnClock() async throws {
        let id = UUID().uuidString
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "logout-queue-test") }
        defer { try? FileManager.default.removeItem(at: NodeManager.stateDirectory(for: id)) }
        await node.start()
        // A step is stuck past 3 seconds, a logout past 11.
        node.stepLimit = .seconds(3)
        node.askLoopback = { _ in true }
        node.sendLogout = { _ in try? await Task.sleep(for: .seconds(9)) }
        node.front.stop()
        let begun = FirstResult<Void>()
        node.front.beforeStart = { begun.offer(()); try? await Task.sleep(for: .milliseconds(2_400)) }
        let ahead = Task { await node.start() }
        await begun.value
        let ended = await node.logOutAndForget(untilStuck: true)
        XCTAssertTrue(ended, "stuck by a clock that began before its step")
        XCTAssertFalse(node.state.isStuck)
        await ahead.value
    }

    /// A stop that overtakes a start under way leaves the front proxy stopped: the start
    /// neither publishes its listener nor says the stores should be routed through it.
    func testAStopDuringAStartLeavesTheFrontProxyStopped() async {
        let front = FrontProxy()
        let reached = FirstResult<Void>(), released = FirstResult<Void>()
        front.afterListenerStart = { reached.offer(()); await released.value }
        let start = Task { await front.ensureRunning() }
        await reached.value
        front.stop()
        released.offer(())
        let changed = await start.value
        XCTAssertFalse(changed, "a start a stop overtook says it started")
        XCTAssertFalse(front.isRunning, "back on after the stop")
        XCTAssertNil(front.configuration(for: UUID()))
        front.afterListenerStart = nil
        let again = await front.ensureRunning()
        XCTAssertTrue(again, "a start after the stop works")
        front.stop()
    }
}

/// iOS dials loopback, link-local and the phone's own addresses past the node's proxy, so a node
/// session's redirect to any IP address, or to localhost, comes back as the 3xx and is never asked for; a name is followed.
final class RedirectPolicyTests: XCTestCase {
    func testRedirectsToAddressesComeBackAndNamesFollow() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [RedirectingProtocol.self]
        let session = URLSession(configuration: config, delegate: RedirectPolicy.shared, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        RedirectingProtocol.hosts = []
        for target in ["http://127.0.0.1:8080/", "http://169.254.1.1/", "http://[fe80::1]:8080/", "https://[::1]/",
                       "http://192.168.1.20:3000/", "http://127.1/", "http://0x7f000001/", "http://[::ffff:127.0.0.1]/",
                       "http://localhost:8080/", "https://foo.localhost/", "http://LocalHost./"] {
            let (data, response) = try await session.data(from: RedirectingProtocol.url(to: target))
            XCTAssertEqual((response as? HTTPURLResponse)?.statusCode, 302, target)
            XCTAssertEqual(response.url?.host, RedirectingProtocol.host, target)
            XCTAssertEqual(String(decoding: data, as: UTF8.self), "moved", target)
        }
        let (_, plain) = try await session.data(from: RedirectingProtocol.url(to: "http://login.tailabc123.ts.net/"))
        XCTAssertEqual((plain as? HTTPURLResponse)?.statusCode, 302, "never plain HTTP to a tailnet name")
        let (_, response) = try await session.data(from: RedirectingProtocol.url(to: "https://login.tailabc123.ts.net/"))
        XCTAssertEqual((response as? HTTPURLResponse)?.statusCode, 200)
        XCTAssertEqual(RedirectingProtocol.hosts, Array(repeating: RedirectingProtocol.host, count: 13) + ["login.tailabc123.ts.net"])
    }
}

/// `host` answers `/?to=<url>` with a 302 there; any other request gets a 200.
private final class RedirectingProtocol: URLProtocol {
    static let host = "app.tailabc123.ts.net"
    /// The hosts asked for, in order: set from the loading thread, read once the fetches end.
    static var hosts: [String] = []

    static func url(to target: String) -> URL {
        var parts = URLComponents(string: "https://\(host)/")!
        parts.queryItems = [URLQueryItem(name: "to", value: target)]
        return parts.url!
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let url = request.url else { return }
        Self.hosts.append(url.host ?? "")
        let target = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "to" }?.value
        let response = HTTPURLResponse(url: url, statusCode: target == nil ? 200 : 302, httpVersion: nil,
                                       headerFields: target.map { ["Location": $0] })!
        if let target, let next = URL(string: target) {
            client?.urlProtocol(self, wasRedirectedTo: URLRequest(url: next), redirectResponse: response)
        }
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data((target == nil ? "ok" : "moved").utf8))
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

@MainActor
final class ContentRulesTests: XCTestCase {
    /// What WebKit does with the rules: blocked if a block rule matches and no later
    /// ignore-previous-rules rule does. url-filters are case-insensitive by default.
    private func blocks(_ url: String, blockingLocalhost: Bool = false) -> Bool {
        func matches(_ host: String) -> Bool {
            url.range(of: ContentRules.urlFilter(host: host), options: [.regularExpression, .caseInsensitive]) != nil
        }
        let blocked = ContentRules.blockedHosts + (blockingLocalhost ? ContentRules.localhostHosts : [])
        return blocked.contains(where: matches) && !ContentRules.allowedHosts.contains(where: matches)
    }

    func testBlocksLoopbackAndLocalAddressesOnly() {
        for url in [
            "http://127.0.0.1:8080/", "https://127.255.0.9/x", "ws://127.0.0.1:9/socket", "wss://127.0.0.1/",
            "https://[::1]:8443/", "http://[::1]/", "http://[::]/", "https://user:pw@127.0.0.1/",
            "https://[::ffff:7f00:1]/", "https://[::ffff:a00:1]:443/", "https://[::ffff:c0a8:4441]/",
            "https://[::ffff:ac10:1]/", "https://[::ffff:a9fe:a9fe]/", "https://[::ffff:0:0]/",
            "https://10.0.0.1/", "https://10.20.30.40:3000/", "https://172.16.0.1/", "https://172.31.255.254/",
            "https://192.168.68.65:56596/", "https://169.254.169.254/latest", "http://0.0.0.0:80/",
            "https://[fe80::1]/", "https://[febf::1]/", "https://[fd96:bdba:f856:4b19::1]/", "https://[fc00::1]/",
        ] {
            XCTAssertTrue(blocks(url), url)
        }
        for url in [
            "https://100.64.0.1/ping", "https://100.101.102.103/", "https://[fd7a:115c:a1e0::5]/",
            "https://recipe-box.e2e.example/", "https://example.com/", "https://8.8.8.8/", "https://172.15.0.1/",
            "https://172.32.0.1/", "https://11.0.0.1/", "https://192.169.0.1/", "https://[2606:4700::1111]/",
            "https://[::ffff:5db8:d70e]/", "https://[fec0::1]/", "https://[64:ff9b::7f00:1]/",
            "https://example.com/127.0.0.1/", "https://example.com/?u=http://127.0.0.1/", "https://10.0.0.1.example.com/",
            "https://127.0.0.1.nip.io/", "https://example.com/#[::1]",
        ] {
            XCTAssertFalse(blocks(url), url)
        }
        // localhost's names in release builds only: a debug build loads its local demo there.
        for url in ["http://localhost:8080/", "https://localhost./", "https://app.localhost/", "wss://user@LOCALHOST/"] {
            XCTAssertTrue(blocks(url, blockingLocalhost: true), url)
            XCTAssertFalse(blocks(url), url)
        }
        for url in ["https://localhost.example.com/", "https://example.com/app.localhost/"] {
            XCTAssertFalse(blocks(url, blockingLocalhost: true), url)
        }
    }

    func testTheRulesCompile() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let store = try XCTUnwrap(WKContentRuleListStore(url: dir))
        for localhost in [false, true] {
            _ = try await store.compileContentRuleList(forIdentifier: "test",
                                                       encodedContentRuleList: ContentRules.json(blockingLocalhost: localhost))
        }
    }
}

extension UserDefaults {
    /// A suite of the test's own, so what it saves stays out of the app's defaults; gone
    /// when the test ends.
    static func throwaway(for test: XCTestCase) -> UserDefaults {
        let name = "test.\(UUID().uuidString)"
        test.addTeardownBlock { UserDefaults().removePersistentDomain(forName: name) }
        return UserDefaults(suiteName: name)!
    }
}

extension XCTestCase {
    /// Waits until the launch's sweep has removed the copies of apps not on its list, a test's
    /// among them (see `sweepUnusedDataStores`). It runs 5 seconds after Ovenlight's first
    /// screen, which a cold simulator can bring up well after Ovenlight starts. A launch with
    /// no sweep waits until 30 seconds after the start.
    @MainActor
    func waitOutTheLaunchSweep() async throws {
        var info = kinfo_proc()
        var size = MemoryLayout<kinfo_proc>.size
        var name = [CTL_KERN, KERN_PROC, KERN_PROC_PID, getpid()]
        XCTAssertEqual(sysctl(&name, 4, &info, &size, nil, 0), 0)
        let started = Date(timeIntervalSince1970: TimeInterval(info.kp_proc.p_starttime.tv_sec))
        while !AppRegistry.swept, started.addingTimeInterval(30).timeIntervalSinceNow > 0 {
            try await Task.sleep(for: .milliseconds(100))
        }
    }
}

extension URL {
    /// A folder of the test's own, for what the app keeps in files; gone when the test ends.
    static func throwaway(for test: XCTestCase) -> URL {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("test-\(UUID().uuidString)", isDirectory: true)
        test.addTeardownBlock { try? FileManager.default.removeItem(at: folder) }
        return folder
    }
}

/// Stands in for Face ID, which a test can't pass: it always matches, or finds no passcode.
private final class FakeFaceID: LAContext {
    var passcodeSet = true

    override func canEvaluatePolicy(_ policy: LAPolicy, error: NSErrorPointer) -> Bool {
        if !passcodeSet { error?.pointee = NSError(domain: LAErrorDomain, code: LAError.passcodeNotSet.rawValue) }
        return passcodeSet
    }

    override func evaluatePolicy(_ policy: LAPolicy, localizedReason: String) async throws -> Bool { true }
}

final class RatingPromptTests: XCTestCase {
    func testTheRatingPromptWaitsForAMomentOfSuccess() {
        XCTAssertTrue(RatingPrompt.isDue(opened: true, launcherEmpty: false, firstLaunch: false, days: 3, lastAsked: nil, version: "1.1.0"))
        XCTAssertFalse(RatingPrompt.isDue(opened: false, launcherEmpty: false, firstLaunch: false, days: 3, lastAsked: nil, version: "1.1.0"), "over an error")
        XCTAssertFalse(RatingPrompt.isDue(opened: true, launcherEmpty: true, firstLaunch: false, days: 3, lastAsked: nil, version: "1.1.0"), "on the welcome screen")
        XCTAssertFalse(RatingPrompt.isDue(opened: true, launcherEmpty: false, firstLaunch: false, days: 2, lastAsked: nil, version: "1.1.0"))
        XCTAssertFalse(RatingPrompt.isDue(opened: true, launcherEmpty: false, firstLaunch: false, days: 9, lastAsked: "1.1.0", version: "1.1.0"))
        XCTAssertTrue(RatingPrompt.isDue(opened: true, launcherEmpty: false, firstLaunch: false, days: 9, lastAsked: "1.0.6", version: "1.1.1"))
        XCTAssertFalse(RatingPrompt.isDue(opened: true, launcherEmpty: false, firstLaunch: true, days: 3, lastAsked: nil, version: "1.1.0"),
                       "in the first launch, even one kept alive past two midnights")

        // Days count once each, only when an app opened, and the version asked is kept.
        let suite = UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let day: TimeInterval = 86_400
        let start = Calendar.current.startOfDay(for: Date(timeIntervalSinceReferenceDate: 800_000_000)) + 2 * 3600
        func cameBack(_ opened: Bool, after days: Double) -> Bool {
            RatingPrompt.cameBack(opened: opened, launcherEmpty: false, firstLaunch: false, now: start + days * day, defaults: defaults,
                                  version: "1.1.0")
        }
        XCTAssertFalse(cameBack(true, after: 0))
        XCTAssertFalse(cameBack(true, after: 0.1))
        XCTAssertFalse(cameBack(false, after: 1))
        XCTAssertFalse(cameBack(true, after: 2))
        XCTAssertTrue(cameBack(true, after: 3), "the third day an app opened")
        XCTAssertFalse(cameBack(true, after: 4), "once a version")
    }

    /// Leave, access ending and the owner's computers forgotten close the app for good, and
    /// the launcher is back from nothing to rate.
    @MainActor
    func testLeavingAnOwnerAsksForNoRating() {
        let router = Router()
        let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.tail0000.ts.net/")!)
        router.open(app)
        router.appAppeared(app)
        router.openApp = nil
        router.appDismissed()
        XCTAssertEqual(router.cameBackFrom, app.id, "closed as usual")
        router.open(app)
        router.appAppeared(app)
        router.closeForGood()
        router.appDismissed()
        XCTAssertNil(router.cameBackFrom, "left")
    }
}

/// The Set Up My Computer sheet, from the welcome screen and the owner's empty launcher.
final class SetUpComputerTests: XCTestCase {
    private let found = WebApp(name: "Chores", startURL: URL(string: "https://chores.tail0000.ts.net/")!, discovered: true)

    private var shared: WebApp {
        var app = WebApp(name: "Echo", startURL: URL(string: "https://echo.taildef456.ts.net/")!, discovered: true)
        app.membershipID = "m1"
        app.sharedBy = "Riley"
        return app
    }

    func testSetUpStatusFollowsTheOwnerNodeAndItsApps() {
        let login = URL(string: "https://login.tailscale.com/a/abc123")!
        XCTAssertEqual(SetUpStatus.of(ownerEnabled: false, state: .idle, apps: []), .useOwnComputers)
        XCTAssertEqual(SetUpStatus.of(ownerEnabled: true, state: .needsLogin(login), apps: []), .signIn(login))
        XCTAssertEqual(SetUpStatus.of(ownerEnabled: true, state: .awaitingApproval, apps: []), .approve)
        for state: NodeState in [.idle, .starting, .connecting, .retrying(attempt: 2), .failed("Can’t connect.")] {
            XCTAssertEqual(SetUpStatus.of(ownerEnabled: true, state: state, apps: []), .connecting, "\(state)")
        }
        XCTAssertEqual(SetUpStatus.of(ownerEnabled: true, state: .ready, apps: []), .waiting)
        XCTAssertEqual(SetUpStatus.of(ownerEnabled: true, state: .ready, apps: [found]), .arrived(found))
        XCTAssertEqual(SetUpStatus.of(ownerEnabled: true, state: .retrying(attempt: 1), apps: [found]), .arrived(found),
                       "a computer that stops answering doesn't take the arrival back")
        XCTAssertEqual(SetUpStatus.of(ownerEnabled: true, state: .needsLogin(login), apps: [found]), .signIn(login),
                       "a sign-in asked for again is the step to take")
        let byHand = WebApp(name: "Notes", startURL: URL(string: "https://notes.tail0000.ts.net/")!)
        XCTAssertEqual(SetUpStatus.of(ownerEnabled: true, state: .ready, apps: [byHand]), .waiting, "only an app found on the computer arrives")
        XCTAssertEqual(SetUpComputerSheet.arrived("Chores"), "Chores is on your phone")
    }

    /// Signing in checks the second step. An app that arrives checks all three.
    func testSetUpChecksTheStepsThePhoneSeesDone() {
        let steps = { (status: SetUpStatus) in [1, 2, 3].map(status.done) }
        XCTAssertEqual(steps(.connecting), [false, false, false])
        XCTAssertEqual(steps(.waiting), [false, true, false])
        XCTAssertEqual(steps(.arrived(found)), [true, true, true])
    }

    func testSharedAppsAloneKeepSetUpWaiting() {
        XCTAssertEqual(SetUpStatus.of(ownerEnabled: true, state: .ready, apps: [shared]), .waiting)
        XCTAssertEqual(SetUpStatus.of(ownerEnabled: true, state: .ready, apps: [shared, found]), .arrived(found))
    }

    /// The card shows until the owner has an app of their own, beside apps someone shared.
    func testTheEmptyOwnerLauncherOffersSetUp() {
        func card(_ owner: Bool, _ apps: [WebApp]) -> OwnerEmptyState? {
            OwnerEmptyState.of(ownerEnabled: owner, state: .ready, account: "riley@example.com", signedIn: true, looked: true,
                               lockedOut: false, apps: apps)
        }
        XCTAssertEqual(card(true, []), .signedIn(account: "riley@example.com"))
        XCTAssertEqual(card(true, [shared]), .signedIn(account: "riley@example.com"), "a guest who turns owner sees it")
        XCTAssertNil(card(true, [shared, found]))
        XCTAssertNil(card(false, [shared]), "a guest's launcher")
    }

    /// Stop takes back a mistaken Use My Own Computers. Signed in, it would sign out with one tap,
    /// so it goes, as in Settings. Reconnect follows Settings' rule whole.
    @MainActor
    func testSetUpOffersStopBeforeASignInAndReconnectAsSettingsDoes() throws {
        let nodes = NodeManager.shared, node = nodes.owner
        try XCTSkipIf(node.isRunning || node.state != .idle, "the owner's node runs")
        try XCTSkipIf(UserDefaults.standard.string(forKey: MembershipNode.ownerSuffixKey) != nil, "this run remembers a tailnet")
        let enabled = nodes.ownerEnabled
        addTeardownBlock { @MainActor in
            nodes.pretend(ownerEnabled: enabled)
            node.pretend(status: nil)
            node.pretend(.stop)
        }
        func offersStop() -> Bool {
            SetUpComputerSheet.offersStop(nodes, SetUpStatus.of(ownerEnabled: nodes.ownerEnabled, state: node.state, apps: []))
        }
        nodes.pretend(ownerEnabled: false)
        XCTAssertFalse(offersStop(), "nothing to take back")
        nodes.pretend(ownerEnabled: true)
        node.pretend(status: nil)
        XCTAssertTrue(offersStop(), "on, with no account yet")
        XCTAssertFalse(SetUpComputerSheet.offersStop(nodes, .waiting), "step 2 reads Signed in before the account is read")
        XCTAssertTrue(SetUpComputerSheet.offersReconnect(nodes), "off, with no account yet")
        node.pretend(.backend(state: "Running", authURL: nil))
        XCTAssertFalse(SetUpComputerSheet.offersReconnect(nodes), "on the way in, a restart sets the sign-in back")
        node.pretend(status: TailnetStatus.decode(Data(#"{"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},"Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},"User":{"1":{"LoginName":"owen@example.com","DisplayName":"Owen"}}}"#.utf8)))
        XCTAssertFalse(offersStop(), "signed in, nothing published yet")
        XCTAssertTrue(SetUpComputerSheet.offersReconnect(nodes), "signed in and connecting, as in Settings")
        node.pretend(.stop)
        XCTAssertTrue(SetUpComputerSheet.offersReconnect(nodes), "signed in and off")
    }

    /// Copy puts the start page there as a link, and the share command as text.
    func testCopyPutsTheAddressOrTheCommandOnThePasteboard() {
        let pasteboard = UIPasteboard(name: UIPasteboard.Name("SetUpComputerTests.\(UUID().uuidString)"), create: true)!
        defer { UIPasteboard.remove(withName: pasteboard.name) }
        ComputerHandoff.copy(AppLinks.setUp.absoluteString, to: pasteboard)
        XCTAssertEqual(pasteboard.url, URL(string: "https://ovenlight.app/start"))
        ComputerHandoff.copy(SharingCopy.shareCommand("budget"), to: pasteboard)
        XCTAssertEqual(pasteboard.string, "ovenlight share budget")
        XCTAssertNil(pasteboard.url)
    }

    func testTheSetUpAddressIsTheStartPage() {
        XCTAssertEqual(AppLinks.setUp, URL(string: "https://ovenlight.app/start"))
    }
}

final class LauncherWelcomeTests: XCTestCase {
    func testTheWelcomeScreenPointsToTheSetup() {
        XCTAssertEqual(LauncherWelcome.ownerLead, "Make your own apps?")
        XCTAssertEqual(LauncherWelcome.howLead + LauncherWelcome.howLink, "Not set up yet? Here’s How")
        XCTAssertEqual(LauncherWelcome.howLabel, "Here’s how to set up your computer")
        XCTAssertEqual(SignInCopy.connect, "Connect My Computer")
    }
}

/// Connect My Computer: one tap to Tailscale's sign-in, and a clean way back.
final class SignInIntentTests: XCTestCase {
    private let login = URL(string: "https://login.tailscale.com/a/abc123")!
    private let start = ContinuousClock.now

    func testItOpensTheFirstPageOnceAndNotForTheSettingsSwitch() {
        var settings = SignInIntent()
        settings.follow(.needsLogin(login))
        XCTAssertNil(settings.take(), "the switch alone opens nothing")

        var intent = SignInIntent()
        XCTAssertEqual(intent.start(ownerEnabled: false, state: .idle, now: start), .turnOn)
        XCTAssertTrue(intent.isPending)
        XCTAssertTrue(intent.holdsWelcome)
        intent.follow(.starting)
        intent.follow(.needsLogin(login))
        XCTAssertFalse(intent.isPending)
        XCTAssertEqual(intent.take(), login)
        XCTAssertNil(intent.take(), "taken once")
        intent.follow(.needsLogin(URL(string: "https://login.tailscale.com/a/def456")!))
        XCTAssertNil(intent.take(), "a later page is Settings' or the card's to open")
    }

    func testANodeAlreadyAskingOpensAtOnce() {
        var intent = SignInIntent()
        XCTAssertEqual(intent.start(ownerEnabled: true, state: .needsLogin(login), now: start), .none)
        XCTAssertEqual(intent.take(), login)
        XCTAssertFalse(intent.holdsWelcome, "owner mode was on: the launcher was already showing")
    }

    func testCancelUndoesOnlyWhatTheTapTurnedOn() {
        var off = SignInIntent()
        _ = off.start(ownerEnabled: false, state: .idle, now: start)
        XCTAssertEqual(off.cancel(ownerEnabled: true), .turnOff)
        XCTAssertEqual(off, SignInIntent())

        var on = SignInIntent()
        _ = on.start(ownerEnabled: true, state: .idle, now: start)
        XCTAssertEqual(on.cancel(ownerEnabled: true), .none, "owner mode was on before the tap")
        var idle = SignInIntent()
        XCTAssertEqual(idle.cancel(ownerEnabled: true), .none, "nothing under way: nothing to undo")
    }

    func testClosingThePageBacksOutUnlessSignedIn() {
        var intent = SignInIntent()
        _ = intent.start(ownerEnabled: false, state: .idle, now: start)
        intent.follow(.needsLogin(login))
        _ = intent.take()
        XCTAssertTrue(intent.holdsWelcome, "the welcome stays while the page is out")
        XCTAssertEqual(intent.pageLeft(intent.page, signedIn: false, ownerEnabled: true), .turnOff)

        var signedIn = SignInIntent()
        _ = signedIn.start(ownerEnabled: false, state: .idle, now: start)
        signedIn.follow(.needsLogin(login))
        XCTAssertEqual(signedIn.pageLeft(signedIn.page, signedIn: true, ownerEnabled: true), .none)
        XCTAssertFalse(signedIn.holdsWelcome)
    }

    /// A tap within the five seconds an older page's close waits (`TailscaleSheet.signInLeft`)
    /// opens a newer page: the older one's wait, ending, leaves it and owner mode alone.
    func testAnOlderPageClosingCantUndoANewerTap() {
        var intent = SignInIntent()
        _ = intent.start(ownerEnabled: false, state: .idle, now: start)
        intent.follow(.needsLogin(login))
        _ = intent.take()
        let first = intent.page
        XCTAssertNotNil(first)
        let again = URL(string: "https://login.tailscale.com/a/def456")!
        XCTAssertEqual(intent.start(ownerEnabled: true, state: .needsLogin(again), now: start + .seconds(2)), .none)
        XCTAssertEqual(intent.take(), again)
        XCTAssertEqual(intent.pageLeft(first, signedIn: false, ownerEnabled: true), .none, "the older page's wait ends under the newer page")
        XCTAssertTrue(intent.pageOut)
        XCTAssertTrue(intent.holdsWelcome)
        XCTAssertEqual(intent.pageLeft(intent.page, signedIn: false, ownerEnabled: true), .turnOff,
                       "the newer page closing still undoes the first tap's owner mode")
    }

    /// Every phase against every event, so a path that leaves the sign-in stuck shows as a row.
    /// Each cell: the phase after (- for none), the page if one is out (waiting for a screen, or
    /// shown), and what the event returned. A page still waiting goes with the node: it never
    /// opens once the node stops asking for it, and a failure shows Try Again.
    func testEveryPhaseMeetsEveryEvent() {
        let other = URL(string: "https://login.tailscale.com/a/def456")!
        func starting() -> SignInIntent {
            var intent = SignInIntent()
            _ = intent.start(ownerEnabled: false, state: .idle, now: start)
            return intent
        }
        let phases: [(String, () -> SignInIntent)] = [
            ("idle", { SignInIntent() }),
            ("starting", starting),
            ("slow", { var i = starting(); i.tick(now: self.start + .seconds(8)); return i }),
            ("failed", { var i = starting(); i.tick(now: self.start + .seconds(30)); return i }),
            ("pageWaiting", { var i = starting(); i.follow(.needsLogin(self.login)); return i }),
            ("pageShown", { var i = starting(); i.follow(.needsLogin(self.login)); _ = i.take(); return i }),
        ]
        let later = start + .seconds(31)
        let events: [(inout SignInIntent) -> String] = [
            { "\($0.start(ownerEnabled: true, state: .starting, now: later))" },
            { "\($0.start(ownerEnabled: true, state: .failed("Can’t connect."), now: later))" },
            { "\($0.start(ownerEnabled: true, state: .needsLogin(other), now: later))" },
            { $0.follow(.needsLogin(other)); return "" },
            { $0.follow(.ready); return "" },
            { $0.follow(.awaitingApproval); return "" },
            { $0.follow(.failed("Can’t connect.")); return "" },
            { $0.follow(.connecting); return "" },
            { $0.tick(now: later); return "" },
            { "\($0.cancel(ownerEnabled: true))" },
            { intent in intent.take().map { $0 == self.login ? "login" : "other" } ?? "nil" },
            { "\($0.pageLeft($0.page, signedIn: false, ownerEnabled: true))" },
            { "\($0.pageLeft($0.page, signedIn: true, ownerEnabled: true))" },
            { "\($0.pageLeft(UUID(), signedIn: false, ownerEnabled: true))" },
        ]
        // Tap, Try Again on a failed node, a tap while the node asks; the node asks, is ready, waits
        // for approval, fails, moves on; the clock past 30 seconds; Cancel; a screen takes the
        // page; the page closes, signed out or in; an older page closes.
        let table: [String: [String]] = [
            "idle": ["starting none", "starting restart", "- page:waiting none", "-", "-", "-", "-", "-", "-", "- none", "- nil", "- none", "- none", "- none"],
            "starting": ["starting none", "starting none", "starting none", "- page:waiting", "-", "-", "failed", "starting", "failed", "- turnOff", "starting nil", "starting none", "starting none", "starting none"],
            "slow": ["slow none", "slow none", "slow none", "- page:waiting", "-", "-", "failed", "slow", "failed", "- turnOff", "slow nil", "slow none", "slow none", "slow none"],
            "failed": ["starting restart", "starting restart", "- page:waiting none", "- page:waiting", "-", "-", "failed", "failed", "failed", "- turnOff", "failed nil", "failed none", "failed none", "failed none"],
            "pageWaiting": ["starting page:waiting none", "starting page:waiting restart", "- page:waiting none", "- page:waiting", "-", "-", "failed", "- page:waiting", "- page:waiting", "- turnOff", "- page:shown login", "- turnOff", "- none", "- page:waiting none"],
            "pageShown": ["starting page:shown none", "starting page:shown restart", "- page:waiting none", "- page:shown", "- page:shown", "- page:shown", "- page:shown", "- page:shown", "- page:shown", "- turnOff", "- page:shown nil", "- turnOff", "- none", "- page:shown none"],
        ]
        for (name, make) in phases {
            let expected = table[name] ?? []
            XCTAssertEqual(expected.count, events.count, name)
            for (column, (event, cell)) in zip(events, expected).enumerated() {
                var intent = make()
                let returned = event(&intent)
                let page = intent.pageOut ? (intent.login != nil ? " page:waiting" : " page:shown") : ""
                let got = "\(intent.phase.map { "\($0)" } ?? "-")\(page)" + (returned.isEmpty ? "" : " \(returned)")
                XCTAssertEqual(got, cell, "\(name), event \(column)")
            }
        }
    }

    /// VoiceOver can activate a button that ignores touches: a tap while it starts does nothing.
    func testATapWhileStartingDoesNothing() {
        var intent = SignInIntent()
        _ = intent.start(ownerEnabled: false, state: .idle, now: start)
        XCTAssertEqual(intent.start(ownerEnabled: true, state: .failed("Can’t connect."), now: start + .seconds(1)), .none)
        XCTAssertEqual(intent.started, start)
        intent.tick(now: start + .seconds(9))
        XCTAssertEqual(intent.phase, .slow)
        XCTAssertEqual(intent.start(ownerEnabled: true, state: .starting, now: start + .seconds(10)), .none)
        XCTAssertEqual(intent.started, start)
    }

    func testItSaysSlowAtEightSecondsAndGivesUpAtThirty() {
        var intent = SignInIntent()
        _ = intent.start(ownerEnabled: false, state: .idle, now: start)
        intent.tick(now: start + .seconds(7))
        XCTAssertEqual(intent.phase, .starting)
        intent.tick(now: start + .seconds(8))
        XCTAssertEqual(intent.phase, .slow)
        intent.tick(now: start + .seconds(30))
        XCTAssertEqual(intent.phase, .failed)
        XCTAssertEqual(SignInShown.of(intent, offline: false), .failed)

        // Try Again starts the node over and still undoes the first tap's owner mode.
        XCTAssertEqual(intent.start(ownerEnabled: true, state: .starting, now: start + .seconds(31)), .restart)
        XCTAssertEqual(intent.cancel(ownerEnabled: true), .turnOff)
    }

    func testAFailedNodeOrNoNetworkGivesUpAtOnce() {
        var intent = SignInIntent()
        _ = intent.start(ownerEnabled: false, state: .idle, now: start)
        intent.follow(.failed(ConnectionCopy.stuck))
        XCTAssertEqual(intent.phase, .failed)
    }

    /// Offline while the sign-in starts, the button keeps working with the failure's line under
    /// it, since a tap would start nothing. Try Again comes once the attempt fails, offline or not.
    func testOfflineWhileStartingKeepsTheButtonWorking() {
        var intent = SignInIntent()
        _ = intent.start(ownerEnabled: false, state: .idle, now: start)
        let starting = SignInShown.of(intent, offline: true)
        XCTAssertTrue(starting.isWorking, "Try Again while a tap would start nothing")
        XCTAssertEqual(starting.working, SignInCopy.starting)
        XCTAssertEqual(starting.line, SignInCopy.failed)
        XCTAssertEqual(SignInShown.of(intent, offline: false).line, nil, "online, no line")
        intent.follow(.failed(ConnectionCopy.stuck))
        for offline in [true, false] {
            let failed = SignInShown.of(intent, offline: offline)
            XCTAssertEqual(failed, .failed, "offline: \(offline)")
            XCTAssertFalse(failed.isWorking, "Try Again takes the tap, offline: \(offline)")
            XCTAssertEqual(failed.line, SignInCopy.failed)
        }
    }

    /// The manager hands the node's first page to the screen once, and never one the node
    /// asks for without the tap.
    @MainActor
    func testTheNodesFirstPageReachesTheScreenOnce() throws {
        let nodes = NodeManager.shared, node = nodes.owner
        try XCTSkipIf(nodes.ownerEnabled || nodes.signInPending || node.state != .idle, "the owner's node runs")
        defer { node.pretend(.stop) }
        node.pretend(.backend(state: "NeedsLogin", authURL: login))
        XCTAssertNil(nodes.takeSignInLogin(), "no tap: nothing opens")
        node.pretend(.stop)

        var intent = SignInIntent()
        _ = intent.start(ownerEnabled: true, state: .idle, now: start)
        nodes.pretend(signIn: intent)
        node.pretend(.start)
        node.pretend(.backend(state: "NeedsLogin", authURL: login))
        XCTAssertFalse(nodes.signInPending)
        XCTAssertEqual(nodes.takeSignInLogin(), login)
        XCTAssertNil(nodes.takeSignInLogin())
        nodes.cancelSignIn()
    }

    /// Join with Invite cancels the sign-in before the invite screen opens. What the cancel
    /// undoes is `testCancelUndoesOnlyWhatTheTapTurnedOn`'s.
    @MainActor
    func testJoinCancelsTheSignInFirst() async throws {
        let nodes = NodeManager.shared
        try XCTSkipIf(nodes.ownerEnabled || nodes.signInPending, "the owner's node runs")
        var intent = SignInIntent()
        _ = intent.start(ownerEnabled: false, state: .idle, now: start)
        nodes.pretend(signIn: intent)
        XCTAssertTrue(nodes.signInPending)
        var pendingAtJoin: Bool?
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIHostingController(rootView: LauncherWelcome(join: { pendingAtJoin = nodes.signInPending }, setUp: {})
            .environmentObject(nodes))
        window.makeKeyAndVisible()
        defer {
            window.isHidden = true
            nodes.cancelSignIn()
        }
        func find(_ element: NSObject) -> NSObject? {
            if element.isAccessibilityElement, element.accessibilityLabel == ConnectionCopy.joinWithInvite { return element }
            let count = element.accessibilityElementCount()
            let children = count == NSNotFound || count == 0 ? element.accessibilityElements ?? []
                : (0..<count).compactMap { element.accessibilityElement(at: $0) }
            let all = children.compactMap { $0 as? NSObject } + ((element as? UIView)?.subviews ?? [])
            return all.lazy.compactMap(find).first
        }
        var join: NSObject?
        for _ in 0..<40 where join == nil {
            window.layoutIfNeeded()
            join = find(window)
            if join == nil { try await Task.sleep(for: .milliseconds(50)) }
        }
        XCTAssertTrue(try XCTUnwrap(join, "no Join with Invite").accessibilityActivate())
        XCTAssertEqual(pendingAtJoin, false)
        XCTAssertFalse(nodes.signInHoldsWelcome)
    }

    private func status(_ backend: String) -> TailnetStatus {
        TailnetStatus.decode(Data(#"{"BackendState":"\#(backend)"}"#.utf8))!
    }

    func testALoginIsAnyStatePastNeedsLoginOrANamedAccount() throws {
        XCTAssertFalse(status("NoState").holdsLogin)
        XCTAssertFalse(status("NeedsLogin").holdsLogin)
        for backend in ["Starting", "NeedsMachineAuth", "Running", "Stopped"] { XCTAssertTrue(status(backend).holdsLogin, backend) }
        let named = try XCTUnwrap(TailnetStatus.decode(Data(#"{"BackendState":"NeedsLogin","Self":{"UserID":7},"User":{"7":{"LoginName":"riley@example.com","DisplayName":"Riley"}}}"#.utf8)))
        XCTAssertTrue(named.holdsLogin, "an account named")
    }

    /// Signed in, then the page closed by hand while the node still connects: the attempt is
    /// over as the node's status shows a login, before any status names the account. So the
    /// welcome doesn't hold, and Join with Invite or Cancel (both `cancelSignIn`), or a failure
    /// as the closed page settles, leaves the node signed in.
    @MainActor
    func testASignInEndsOnceTheNodeHoldsALogin() async throws {
        let nodes = NodeManager.shared, node = nodes.owner
        try XCTSkipIf(nodes.ownerEnabled || nodes.signInPending || node.state != .idle, "the owner's node runs")
        defer {
            node.pretend(status: nil)
            node.pretend(.stop)
            nodes.pretend(signIn: SignInIntent())
            nodes.pretend(ownerEnabled: false)
        }
        let leaves: [(String, (UUID?) -> Void)] = [
            ("Join with Invite or Cancel", { page in nodes.cancelSignIn(); nodes.signInPageLeft(page) }),
            ("a failure", { page in node.pretend(.error("Can’t connect.")); nodes.signInPageLeft(page) }),
        ]
        for (leave, act) in leaves {
            var intent = SignInIntent()
            _ = intent.start(ownerEnabled: false, state: .idle, now: start)
            intent.follow(.needsLogin(login))
            _ = intent.take()
            nodes.pretend(ownerEnabled: true)
            nodes.pretend(signIn: intent)
            node.pretend(status: status("NeedsLogin"))
            XCTAssertTrue(nodes.signInIntent.holdsWelcome, leave)
            // Logged in: the node starts on its login.
            node.pretend(status: status("Starting"))
            XCTAssertEqual(nodes.signInIntent, SignInIntent(), "\(leave): the attempt outlived the login")
            XCTAssertFalse(nodes.signInHoldsWelcome, leave)
            act(intent.page)
            try await Task.sleep(for: .milliseconds(300))
            XCTAssertTrue(nodes.ownerEnabled, "\(leave) logged out a node that holds a login")
            node.pretend(.stop)
        }
    }

    /// Tailscale's core between control accepting a login and the node's first network map:
    /// NeedsLogin, the page dropped, no account yet.
    private var landed: TailnetStatus { status("NeedsLogin") }

    private func withPage(_ url: URL) -> TailnetStatus {
        TailnetStatus.decode(Data(#"{"BackendState":"NeedsLogin","AuthURL":"\#(url.absoluteString)"}"#.utf8))!
    }

    /// The attempt as its page is out: owner mode on from the tap, the page taken by a screen.
    @MainActor
    private func pageOut(_ nodes: NodeManager) -> SignInIntent {
        var intent = SignInIntent()
        _ = intent.start(ownerEnabled: false, state: .idle, now: start)
        intent.follow(.needsLogin(login))
        _ = intent.take()
        nodes.pretend(ownerEnabled: true)
        nodes.pretend(signIn: intent)
        return intent
    }

    /// The page closed while the login lands: its wait outlasts the five seconds while the
    /// node reads NeedsLogin with no page, and the welcome holds, until the node holds the login.
    @MainActor
    func testAClosedPageWaitsOutALoginThatLanded() async throws {
        let nodes = NodeManager.shared, node = nodes.owner
        try XCTSkipIf(nodes.ownerEnabled || nodes.signInPending || node.state != .idle, "the owner's node runs")
        defer {
            node.pretend(status: nil)
            node.pretend(.stop)
            nodes.pretend(signIn: SignInIntent())
            nodes.pretend(ownerEnabled: false)
        }
        _ = pageOut(nodes)
        node.pretend(status: withPage(login))
        node.pretend(status: landed)
        var state = NodeState.starting
        var sheet: RootSheet?
        let binding = Binding<RootSheet?>(get: { sheet }, set: { sheet = $0 })
        let closing = TailscaleSheet.signInLeft(binding, state: { state }, router: Router(), over: nil, waiting: .milliseconds(200))
        try await Task.sleep(for: .milliseconds(800))
        XCTAssertTrue(nodes.ownerEnabled, "the wait ended in a logout while the login landed")
        XCTAssertTrue(nodes.signInHoldsWelcome, "the welcome let go before the node's first network map")
        state = .connecting
        node.pretend(status: status("Starting"))
        await closing.value
        XCTAssertTrue(nodes.ownerEnabled)
        XCTAssertFalse(nodes.signInHoldsWelcome)
    }

    /// Test 2: backed out with no sign-in, the node closes nothing and logs nothing out, and
    /// owner mode is off. A second tap opens the page the node still offers, starting nothing.
    @MainActor
    func testABackOutWithNoSignInClosesNothingAndASecondTapReusesThePage() async throws {
        let nodes = NodeManager.shared, node = nodes.owner
        try XCTSkipIf(nodes.ownerEnabled || nodes.signInPending || node.state != .idle, "the owner's node runs")
        let watch = try BackOutWatch()
        defer { watch.restore() }
        let leaves: [(String, (UUID?) -> Void)] = [
            ("Cancel, Join with Invite or a lost surface", { _ in nodes.cancelSignIn() }),
            ("the page closing", { nodes.signInPageLeft($0) }),
        ]
        for (leave, act) in leaves {
            let intent = pageOut(nodes)
            node.pretend(.backend(state: "NeedsLogin", authURL: login))
            node.pretend(status: withPage(login))
            act(intent.page)
            try await Task.sleep(for: .milliseconds(300))
            XCTAssertFalse(nodes.ownerEnabled, "\(leave) left owner mode on")
            XCTAssertFalse(nodes.signInHoldsWelcome, leave)
            watch.assertNothingClosed(leave)
            XCTAssertEqual(node.state, .needsLogin(login), leave)
            node.pretend(status: nil)
            node.pretend(.stop)
            nodes.pretend(signIn: SignInIntent())
            nodes.pretend(ownerEnabled: false)
        }

        // The second tap, on a node still at its page with owner mode off for this run.
        var again = SignInIntent()
        XCTAssertEqual(again.start(ownerEnabled: false, state: .needsLogin(login), now: start), .turnOn, "owner mode back on, nothing restarted")
        XCTAssertEqual(again.take(), login)
        XCTAssertTrue(again.holdsWelcome)

        // The same through the manager. Its node here is pretended, so the tap's start check
        // brings a real one up, on no control: a restart's stop would pass through idle first.
        let control = UserDefaults.standard.object(forKey: "controlURL")
        defer { UserDefaults.standard.set(control, forKey: "controlURL") }
        UserDefaults.standard.set("http://127.0.0.1:9", forKey: "controlURL")
        _ = pageOut(nodes)
        node.pretend(.backend(state: "NeedsLogin", authURL: login))
        node.pretend(status: withPage(login))
        nodes.cancelSignIn()
        XCTAssertFalse(nodes.ownerEnabled)
        var states: [NodeState] = []
        let record = node.$state.sink { states.append($0) }
        nodes.signIn()
        XCTAssertTrue(nodes.ownerEnabled, "the second tap left owner mode off")
        XCTAssertEqual(nodes.takeSignInLogin(), login, "the second tap opened another page")
        XCTAssertEqual(node.state, .needsLogin(login))
        try await Task.sleep(for: .milliseconds(300))
        record.cancel()
        XCTAssertFalse(states.contains(.idle), "the second tap restarted the node: \(states)")
        watch.assertNothingClosed("the second tap")
        await node.stop()
    }

    /// A login lands, on the owner's node, only once it drops a page it offered since it
    /// started: the same status before any page is a node just started. Holding the login, a
    /// failure, or the node starting or stopping ends it.
    @MainActor
    func testALoginLandsOnlyAfterThePage() throws {
        let nodes = NodeManager.shared, node = nodes.owner
        try XCTSkipIf(nodes.ownerEnabled || nodes.signInPending || node.state != .idle, "the owner's node runs")
        defer {
            node.pretend(status: nil)
            node.pretend(.stop)
        }
        node.pretend(.start)
        node.pretend(status: landed)
        XCTAssertFalse(node.loginLanded, "a node just started reads the same")
        XCTAssertFalse(node.signInInFlight)
        node.pretend(status: withPage(login))
        XCTAssertTrue(node.signInInFlight)
        XCTAssertFalse(node.loginLanded)
        node.pretend(status: landed)
        XCTAssertTrue(node.loginLanded)
        XCTAssertTrue(node.signInInFlight)
        XCTAssertEqual(node.state, .starting)
        node.pretend(status: status("Starting"))
        XCTAssertFalse(node.loginLanded, "the login is held")
        XCTAssertFalse(node.signInInFlight)
        node.pretend(status: landed)
        XCTAssertFalse(node.loginLanded, "a page from before the login doesn't count after it")

        for (end, act) in [("a failure", { node.pretend(.error("Can’t connect.")) }), ("a stop", { node.pretend(.stop) })] {
            node.pretend(.start)
            node.pretend(status: withPage(login))
            node.pretend(status: landed)
            XCTAssertTrue(node.loginLanded, end)
            act()
            XCTAssertFalse(node.loginLanded, end)
        }
    }

    /// A renewal while Ovenlight runs, for a key that expired or a device deleted: Tailscale's
    /// core keeps the old network map, so the status names the account all through NeedsLogin.
    /// The page dropping is still a login that landed: the node asks for no other page, which
    /// would regenerate the key, its wait and mark run, and only a state past NeedsLogin ends it.
    @MainActor
    func testARenewalThatLandsWaitsAsAFirstSignInDoes() async throws {
        let nodes = NodeManager.shared, node = nodes.owner
        try XCTSkipIf(nodes.ownerEnabled || nodes.signInPending || node.state != .idle, "the owner's node runs")
        let limit = MembershipNode.landedGivesUpAfter
        defer {
            MembershipNode.landedGivesUpAfter = limit
            node.pretend(status: nil)
            node.pretend(.stop)
            nodes.pretend(signIn: SignInIntent())
            nodes.pretend(ownerEnabled: false)
        }
        MembershipNode.landedGivesUpAfter = .milliseconds(600)
        // A tap's attempt, its page out: a status naming the old account doesn't end it.
        node.pretend(.start)
        _ = pageOut(nodes)
        node.pretend(status: renewal("NeedsLogin", page: login))
        node.pretend(.backend(state: "NeedsLogin", authURL: login))
        let landedRenewal = renewal("NeedsLogin")
        XCTAssertTrue(landedRenewal.holdsLogin, "the old map names the account")
        node.pretend(status: landedRenewal)
        node.pretend(.backend(state: "NeedsLogin", authURL: nil))
        XCTAssertTrue(node.loginLanded, "a renewal's login didn't land")
        XCTAssertTrue(nodes.signInIntent.isPending, "the old account's status ended the attempt")
        XCTAssertTrue(nodes.signInIntent.landing, "the attempt didn't wait for the landed login")
        XCTAssertTrue(node.signInInFlight)
        XCTAssertEqual(node.state, .starting)
        var polls = 0
        for _ in 0..<10 { polls = MembershipNode.loginLostPolls(after: polls, landedRenewal, offered: node.offeredPage) }
        XCTAssertEqual(polls, 0, "the node would ask for another page")
        try await Task.sleep(for: .milliseconds(900))
        XCTAssertEqual(node.state, .failed(ConnectionCopy.couldNotStart), "the landed wait never gave up")
        node.pretend(status: renewal("Running"))
        XCTAssertFalse(node.loginLanded)
        XCTAssertFalse(node.signInInFlight)
        XCTAssertEqual(nodes.signInIntent, SignInIntent(), "the attempt outlived the renewal")
    }

    /// A status with the account a renewal's old network map names, and `page` if one is out.
    private func renewal(_ backend: String, page: URL? = nil) -> TailnetStatus {
        let url = page.map { #","AuthURL":"\#($0.absoluteString)""# } ?? ""
        let json = #"{"BackendState":"\#(backend)"\#(url),"HaveNodeKey":true,"Self":{"UserID":7},"User":{"7":{"LoginName":"riley@example.com","DisplayName":"Riley"}}}"#
        return TailnetStatus.decode(Data(json.utf8))!
    }

    /// The owner's node asks for a sign-in page by itself only when it reports a node key (one
    /// that expired or was deleted) and has offered no page since it started or last held a
    /// login. Asking regenerates the key: a node with none has its first page under way, or a
    /// login control accepted.
    @MainActor
    func testOnlyANodeWithAKeyAsksForASignInPage() {
        let keyed = TailnetStatus.decode(Data(#"{"BackendState":"NeedsLogin","HaveNodeKey":true}"#.utf8))!
        let cases: [(String, TailnetStatus, Bool, Bool)] = [
            ("a key that expired", keyed, false, true),
            ("no key yet, its first page under way", status("NeedsLogin"), false, false),
            ("a key that expired, its new login landed", keyed, true, false),
            ("a first login that landed", landed, true, false),
        ]
        for (name, status, offered, asks) in cases {
            var count = 0
            for _ in 0..<10 { count = MembershipNode.loginLostPolls(after: count, status, offered: offered) }
            XCTAssertEqual(MembershipNode.asksForSignInPage(atPoll: count), asks, name)
        }
    }

    /// What a back-out may never do to the owner's node: log it out, forget it, delete its
    /// state or write the saved switch, which the tap left on. Restores everything it sets.
    @MainActor
    private final class BackOutWatch {
        let nodes = NodeManager.shared
        private let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        private let state = NodeManager.stateDirectory(for: Membership.ownerID)
        private let sentinel: URL
        private let saved = UserDefaults.standard.object(forKey: "ownTailnetEnabled")
        private let hooks: (() async -> Void, (URLRequest) async -> Void)
        private(set) var forgotten = 0
        private(set) var logouts = 0

        init() throws {
            sentinel = state.appendingPathComponent("tailscaled.state")
            hooks = (nodes.onOwnerForgotten, nodes.owner.sendLogout)
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try? FileManager.default.moveItem(at: state, to: dir.appendingPathComponent("owner"))
            // A node that has started and holds no login yet: its machine key only.
            try FileManager.default.createDirectory(at: state, withIntermediateDirectories: true)
            try Data(#"{"_machinekey":"e30="}"#.utf8).write(to: sentinel)
            nodes.onOwnerForgotten = { @MainActor [weak self] in self?.forgotten += 1 }
            nodes.owner.sendLogout = { @MainActor [weak self] _ in self?.logouts += 1 }
            UserDefaults.standard.set(true, forKey: "ownTailnetEnabled")
        }

        func assertNothingClosed(_ message: String, file: StaticString = #filePath, line: UInt = #line) {
            XCTAssertEqual(forgotten, 0, "\(message): the owner's node was forgotten", file: file, line: line)
            XCTAssertEqual(logouts, 0, "\(message): the owner's node was logged out", file: file, line: line)
            XCTAssertFalse(nodes.owner.forgetting, "\(message): the owner's node is logging out", file: file, line: line)
            XCTAssertTrue(FileManager.default.fileExists(atPath: sentinel.path), "\(message): the node's state went", file: file, line: line)
            XCTAssertTrue(UserDefaults.standard.bool(forKey: "ownTailnetEnabled"), "\(message): the saved switch was written", file: file, line: line)
        }

        func restore() {
            nodes.owner.pretend(status: nil)
            nodes.owner.pretend(.stop)
            nodes.pretend(signIn: SignInIntent())
            nodes.pretend(ownerEnabled: false)
            (nodes.onOwnerForgotten, nodes.owner.sendLogout) = hooks
            try? FileManager.default.removeItem(at: state)
            try? FileManager.default.moveItem(at: dir.appendingPathComponent("owner"), to: state)
            try? FileManager.default.removeItem(at: dir)
            UserDefaults.standard.set(saved, forKey: "ownTailnetEnabled")
        }
    }

    /// Test 1: signed in on Tailscale's page, which closed before the node heard. The back-out
    /// closes nothing and saves nothing, and owner mode comes back on once the node holds the
    /// login, however many polls later.
    @MainActor
    func testASignInHeardAfterThePageClosedTurnsOwnerModeOn() async throws {
        let nodes = NodeManager.shared, node = nodes.owner
        try XCTSkipIf(nodes.ownerEnabled || nodes.signInPending || node.state != .idle, "the owner's node runs")
        let watch = try BackOutWatch()
        defer { watch.restore() }
        let intent = pageOut(nodes)
        node.pretend(.backend(state: "NeedsLogin", authURL: login))
        node.pretend(status: withPage(login))
        nodes.signInPageLeft(intent.page)
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertFalse(nodes.ownerEnabled, "the back-out left owner mode on")
        watch.assertNothingClosed("the page closing")
        // The node hears: the page drops, then polls at NeedsLogin until the network map.
        node.pretend(status: landed)
        for _ in 0..<20 { node.pretend(status: landed) }
        XCTAssertFalse(nodes.ownerEnabled, "no login yet")
        node.pretend(status: status("Starting"))
        XCTAssertTrue(nodes.ownerEnabled, "a node holding the login left owner mode off")
        watch.assertNothingClosed("the login landing")
    }

    /// Test 3: Cancel, Join with Invite and a lost surface (each `cancelSignIn`), and the page
    /// closing, each before the login lands and during its wait: the node stays as it is, and
    /// a login that lands turns owner mode on.
    @MainActor
    func testEveryBackOutKeepsTheNodeAndALoginThatLandsTurnsOwnerModeOn() async throws {
        let nodes = NodeManager.shared, node = nodes.owner
        try XCTSkipIf(nodes.ownerEnabled || nodes.signInPending || node.state != .idle, "the owner's node runs")
        let watch = try BackOutWatch()
        defer { watch.restore() }
        let leaves: [(String, (UUID?) -> Void)] = [
            ("Cancel, Join with Invite or a lost surface", { _ in nodes.cancelSignIn() }),
            ("the page closing", { nodes.signInPageLeft($0) }),
        ]
        for (leave, act) in leaves {
            for during in [false, true] {
                let name = "\(leave) \(during ? "during the landed wait" : "before it")"
                let intent = pageOut(nodes)
                node.pretend(.backend(state: "NeedsLogin", authURL: login))
                node.pretend(status: withPage(login))
                if during {
                    node.pretend(.backend(state: "NeedsLogin", authURL: nil))
                    node.pretend(status: landed)
                    XCTAssertTrue(node.isLanding, name)
                }
                act(intent.page)
                try await Task.sleep(for: .milliseconds(300))
                watch.assertNothingClosed(name)
                node.pretend(status: status("Starting"))
                XCTAssertTrue(nodes.ownerEnabled, "\(name): a login that landed left owner mode off")
                watch.assertNothingClosed("\(name), then the login")
                node.pretend(status: nil)
                node.pretend(.stop)
                nodes.pretend(signIn: SignInIntent())
                nodes.pretend(ownerEnabled: false)
            }
        }
    }

    /// Test 4: the iPhone's time-away close is a foreground replacing a node whose loopback
    /// listener iOS reclaimed (`MembershipNode.ensureRunning`). With a sign-in page out, and
    /// with the login landed and no network map, a renewal's too, it leaves the node alone, and
    /// replaces it once the node holds the login. With neither, it replaces it at once.
    @MainActor
    func testAForegroundLeavesANodeAloneWhileItsSignInIsInFlight() async throws {
        // An owner's node of its own, its state where the owner's goes, the real one set aside.
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try? FileManager.default.moveItem(at: state, to: aside)
        defer {
            try? FileManager.default.removeItem(at: state)
            try? FileManager.default.moveItem(at: aside, to: state)
        }
        let node = MembershipNode(id: Membership.ownerID) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "in-flight-test") }
        var closes = 0
        node.closeNode = { closes += 1; try await $0.close() }
        node.askLoopback = { _ in false }
        await node.start()
        XCTAssertTrue(node.isRunning)

        node.pretend(status: withPage(login))
        await node.ensureRunning()
        XCTAssertEqual(closes, 0, "a foreground closed a node with its sign-in page out")
        node.pretend(status: landed)
        await node.ensureRunning()
        XCTAssertEqual(closes, 0, "a foreground closed a node whose login landed")
        XCTAssertTrue(node.isRunning)

        node.pretend(status: status("Starting"))
        for _ in 0..<40 where closes == 0 || !node.isRunning { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(closes, 1, "the replacement didn't run once the node held the login")
        XCTAssertTrue(node.isRunning)

        // The new node has offered no page.
        await node.ensureRunning()
        XCTAssertEqual(closes, 2, "a foreground left a node with no sign-in in flight")

        // A renewal, the old account named all through it, once its login lands.
        node.pretend(status: renewal("NeedsLogin", page: login))
        node.pretend(status: renewal("NeedsLogin"))
        await node.ensureRunning()
        XCTAssertEqual(closes, 2, "a foreground closed a node whose renewal landed")
        node.pretend(status: renewal("Running"))
        for _ in 0..<40 where closes == 2 || !node.isRunning { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(closes, 3, "the replacement didn't run once the renewal was past its sign-in")

        // A status read after the node stops is discarded.
        node.pretend(status: status("Starting"))
        await node.stop()
        XCTAssertNil(node.status)
        try await Task.sleep(for: .milliseconds(1500))
        XCTAssertNil(node.status, "a stopped node reported a status")
    }

    /// Test 6: the person's own Sign Out, during an attempt and after one, signs out, and a
    /// status that holds a login afterwards doesn't turn owner mode back on.
    @MainActor
    func testYourOwnSignOutStaysSignedOut() async throws {
        let nodes = NodeManager.shared, node = nodes.owner
        try XCTSkipIf(nodes.ownerEnabled || nodes.signInPending || node.state != .idle, "the owner's node runs")
        let watch = try BackOutWatch()
        defer { watch.restore() }
        for after in [false, true] {
            let name = after ? "after an attempt" : "during one"
            _ = pageOut(nodes)
            node.pretend(status: withPage(login))
            if after { node.pretend(status: status("Running")) }
            await nodes.disableOwner()
            XCTAssertFalse(nodes.ownerEnabled, name)
            XCTAssertFalse(UserDefaults.standard.bool(forKey: "ownTailnetEnabled"), name)
            node.pretend(status: status("Running"))
            XCTAssertFalse(nodes.ownerEnabled, "\(name): a status after the Sign Out turned owner mode back on")
            node.pretend(status: nil)
            UserDefaults.standard.set(true, forKey: "ownTailnetEnabled")
        }

        // Connect My Computer tapped while a Sign Out forgets the node, then Cancel: the old
        // login's status meanwhile leaves owner mode off, and so does the Sign Out's end.
        let keys = [NodeManager.signOutPendingKey, NodeManager.enableAfterSignOutKey]
        let saved = keys.map { UserDefaults.standard.object(forKey: $0) }
        defer { for (key, value) in zip(keys, saved) { UserDefaults.standard.set(value, forKey: key) } }
        let hook = nodes.onOwnerForgotten
        var during: Bool?
        nodes.onOwnerForgotten = { @MainActor in
            nodes.signIn()
            nodes.cancelSignIn()
            node.pretend(status: self.status("Running"))
            during = nodes.ownerEnabled
        }
        nodes.pretend(ownerEnabled: true)
        await nodes.disableOwner()
        nodes.onOwnerForgotten = hook
        XCTAssertEqual(during, false, "the old login's status during the Sign Out turned owner mode on")
        XCTAssertFalse(nodes.ownerEnabled, "the Sign Out's end kept a tap that backed out")
        XCTAssertFalse(UserDefaults.standard.bool(forKey: "ownTailnetEnabled"))
        XCTAssertFalse(UserDefaults.standard.bool(forKey: NodeManager.enableAfterSignOutKey))
    }

    /// Test 7, the attempt's part: the node's state drops a sign-in page as its status does, so
    /// no surface offers the page a login used. A login that landed shows the busy state, then
    /// the slow line. When the node's wait fails, at its 30 s mark, owner mode is on and the
    /// welcome lets go. Try Again there, and a tap on Connect My Computer, wait again and start
    /// nothing.
    @MainActor
    func testALandedLoginWaitsAgainAndNeverOffersTheUsedPage() {
        XCTAssertEqual(NodeMachine.next(.needsLogin(login), .backend(state: "NeedsLogin", authURL: nil)), .starting,
                       "the state kept a page the status dropped")
        var intent = SignInIntent()
        _ = intent.start(ownerEnabled: false, state: .idle, now: start)
        intent.follow(.needsLogin(login))
        _ = intent.take()
        let landing = start + .seconds(5)
        intent.landed(now: landing)
        XCTAssertEqual(SignInShown.of(intent, offline: false), .landing(slow: false), "a login that landed showed an idle button")
        XCTAssertEqual(SignInShown.of(intent, offline: false).working, ConnectionCopy.connecting, "a login that landed still said it was opening Tailscale")
        intent.tick(now: landing + SignInIntent.slowAfter)
        XCTAssertEqual(SignInShown.of(intent, offline: false), .landing(slow: true))
        XCTAssertEqual(SignInShown.of(intent, offline: false).line, SignInCopy.slow)
        XCTAssertEqual(intent.pageLeft(intent.page, signedIn: false, ownerEnabled: true), .none, "the page closing backed out")
        // The node's wait is the one clock: the attempt's own fails nothing that landed.
        intent.tick(now: landing + SignInIntent.givesUpAfter)
        XCTAssertEqual(SignInShown.of(intent, offline: false), .landing(slow: true), "the attempt's own clock failed a login that landed")
        var mark = intent
        mark.follow(.failed(ConnectionCopy.couldNotStart))
        XCTAssertEqual(SignInShown.of(mark, offline: false), .failed)
        XCTAssertFalse(mark.holdsWelcome, "the welcome held")
        var cancel = mark
        XCTAssertEqual(cancel.cancel(ownerEnabled: true), .none, "owner mode isn't on")
        var again = mark
        let later = landing + .seconds(40)
        XCTAssertEqual(again.start(ownerEnabled: true, state: .failed(ConnectionCopy.couldNotStart), now: later, landed: true), .none,
                       "Try Again restarted a node whose login landed")
        XCTAssertTrue(again.landing)
        XCTAssertEqual(again.started, later)

        // Connect My Computer on a node whose login landed after a back-out.
        var tap = SignInIntent()
        XCTAssertEqual(tap.start(ownerEnabled: false, state: .starting, now: start, landed: true), .turnOn)
        XCTAssertTrue(tap.landing)
        XCTAssertNil(tap.take(), "the used page opened")
    }

    /// Test 7 on every screen, and a sign-in opened from any of them (the Connect card, Settings,
    /// the setup sheet, an app's cover) with no first-screen attempt: a login that lands shows
    /// busy until the network map, connecting with no page offered and no Cancel, and Couldn't
    /// Connect at the mark. A
    /// restart from any of them waits again, closing nothing, and a late network map clears it.
    @MainActor
    func testALandedLoginIsBusyEverywhereThenCouldntConnect() async throws {
        let nodes = NodeManager.shared, node = nodes.owner
        try XCTSkipIf(nodes.ownerEnabled || nodes.signInPending || node.state != .idle, "the owner's node runs")
        let watch = try BackOutWatch()
        let limit = MembershipNode.landedGivesUpAfter
        defer {
            MembershipNode.landedGivesUpAfter = limit
            watch.restore()
        }
        MembershipNode.landedGivesUpAfter = .milliseconds(600)
        let app = WebApp(name: "Notes", startURL: URL(string: "https://notes.tail1234.ts.net/")!, discovered: false)
        func card() -> OwnerEmptyState? {
            OwnerEmptyState.of(ownerEnabled: nodes.ownerEnabled, state: nodes.state, account: nil,
                               signedIn: !nodes.ownerHasNoAccount || node.loginLanded, looked: false, lockedOut: false, apps: [])
        }
        func expect(busy: Bool, _ name: String, line: UInt = #line) {
            let state = nodes.state
            XCTAssertEqual(card(), busy ? .finding : .couldNotConnect, "\(name): the card", line: line)
            XCTAssertEqual(OwnerEmptyState.pill(state, beside: nil), busy ? .starting : .failed(ConnectionCopy.couldNotStart), "\(name): the pill", line: line)
            XCTAssertEqual(SetUpStatus.of(ownerEnabled: true, state: state, apps: []), .connecting, "\(name): the setup sheet", line: line)
            XCTAssertEqual(SharingList.notConnectedStep(state), busy ? .connecting : .tryAgain, "\(name): sharing", line: line)
            XCTAssertEqual(NodeActionOverlay.action(for: state, app: app, ownerEnabled: true), busy ? nil : .failed(ConnectionCopy.couldNotStart),
                           "\(name): the app's cover", line: line)
            XCTAssertEqual(state.summary(lockedOut: false), busy ? "Connecting" : ConnectionCopy.couldNotStart, "\(name): Settings", line: line)
        }
        /// The welcome's and step 2's sign-in button, and step 2's Stop, which stays while no Cancel shows.
        func signIn(_ shown: SignInShown, stop: Bool, _ name: String, line: UInt = #line) {
            XCTAssertEqual(SignInShown.of(nodes.signInIntent, offline: false), shown, "\(name): the sign-in button", line: line)
            XCTAssertEqual(SetUpComputerSheet.offersStop(nodes, .connecting), stop, "\(name): step 2's Stop", line: line)
        }
        for attempt in [true, false] {
            let name = attempt ? "the first screen" : "another screen"
            if attempt { _ = pageOut(nodes) } else { nodes.pretend(ownerEnabled: true) }
            node.pretend(.backend(state: "NeedsLogin", authURL: login))
            node.pretend(status: withPage(login))
            node.pretend(status: landed)
            node.pretend(.backend(state: "NeedsLogin", authURL: nil))
            XCTAssertTrue(node.loginLanded, name)
            // A restart that closed the node would stop it, through idle, and end the landing.
            var states: [NodeState] = []
            let record = node.$state.sink { states.append($0) }
            expect(busy: true, name)
            XCTAssertEqual(nodes.signInIntent.landing, attempt, name)
            signIn(attempt ? .landing(slow: false) : .idle, stop: true, name)
            try await Task.sleep(for: .milliseconds(900))
            expect(busy: false, "\(name), at the mark")
            signIn(attempt ? .failed : .idle, stop: !attempt, "\(name), at the mark")
            XCTAssertTrue(nodes.ownerEnabled, name)
            XCTAssertFalse(nodes.signInHoldsWelcome, "\(name): the welcome held past the mark")

            // Try Again, from the card (`signIn`) and from the rest (`restart`).
            nodes.signIn()
            for _ in 0..<20 where nodes.state != .starting { try await Task.sleep(for: .milliseconds(20)) }
            expect(busy: true, "\(name), Try Again on the card")
            XCTAssertTrue(nodes.signInIntent.landing, name)
            signIn(.landing(slow: false), stop: true, "\(name), Try Again on the card")
            XCTAssertTrue(node.loginLanded, "\(name): Try Again on the card ended the landing")
            try await Task.sleep(for: .milliseconds(900))
            expect(busy: false, "\(name), at the next mark")
            signIn(.failed, stop: false, "\(name), at the next mark")
            await node.restart()
            expect(busy: true, "\(name), Try Again elsewhere")
            XCTAssertTrue(node.loginLanded, "\(name): Try Again elsewhere ended the landing")
            record.cancel()
            XCTAssertFalse(states.contains(.idle), "\(name): a Try Again closed the node: \(states)")
            XCTAssertNil(nodes.takeSignInLogin(), "\(name): the used page opened")
            watch.assertNothingClosed(name)

            // The network map, late, naming the account.
            node.pretend(status: TailnetStatus.decode(Data(#"{"BackendState":"Running","Self":{"UserID":7},"User":{"7":{"LoginName":"riley@example.com","DisplayName":"Riley"}}}"#.utf8))!)
            node.pretend(.backend(state: "Running", authURL: nil))
            XCTAssertFalse(node.loginLanded, name)
            XCTAssertEqual(card(), .finding, "\(name): the map left Couldn't Connect")
            XCTAssertEqual(nodes.signInIntent, SignInIntent(), name)
            node.pretend(status: nil)
            node.pretend(.stop)
            nodes.pretend(signIn: SignInIntent())
            nodes.pretend(ownerEnabled: false)
        }
    }
}

/// The owner's empty launcher always carries exactly one card.
final class OwnerEmptyStateTests: XCTestCase {
    private let login = URL(string: "https://login.tailscale.com/a/abc123")!

    /// Owner mode on and no app of the owner's: each state's card, written out.
    func testEachStateShowsItsCard() {
        let riley = "riley@example.com"
        // State, an account signed in, the first look back, locked out: the card.
        let table: [(NodeState, Bool, Bool, Bool, OwnerEmptyState)] = [
            (.needsLogin(login), false, false, false, .connect(login)),
            (.needsLogin(login), true, true, false, .connect(login)),
            (.awaitingApproval, true, false, false, .approve),
            (.awaitingApproval, true, false, true, .approve),
            (.idle, false, false, false, .connect(nil)),
            (.starting, false, false, false, .connect(nil)),
            (.failed("Can’t connect."), false, false, false, .connect(nil)),
            (.failed(ConnectionCopy.stuck), false, false, false, .stuck),
            (.idle, true, false, false, .finding),
            (.starting, true, true, false, .finding),
            (.failed("Can’t connect."), true, false, false, .couldNotConnect),
            (.failed(ConnectionCopy.stuck), true, true, false, .stuck),
            (.connecting, false, false, false, .connect(nil)),
            (.connecting, true, false, false, .finding),
            (.retrying(attempt: 2), true, false, false, .finding),
            (.ready, true, false, false, .finding),
            (.ready, false, true, false, .connect(nil)),
            (.ready, true, true, false, .signedIn(account: riley)),
            (.ready, true, true, true, .lockedOut),
            (.connecting, true, false, true, .lockedOut),
            (.failed("Can’t connect."), true, false, true, .lockedOut),
        ]
        for (state, signedIn, looked, lockedOut, expected) in table {
            XCTAssertEqual(OwnerEmptyState.of(ownerEnabled: true, state: state, account: riley, signedIn: signedIn, looked: looked,
                                              lockedOut: lockedOut, apps: []),
                           expected, "\(state) signed in \(signedIn) looked \(looked) locked out \(lockedOut)")
        }
        XCTAssertEqual(OwnerEmptyState.of(ownerEnabled: true, state: .ready, account: nil, signedIn: true, looked: true, lockedOut: false, apps: []),
                       .signedIn(account: nil), "the account not read yet")
        let own = WebApp(name: "Chores", startURL: URL(string: "https://chores.tail0000.ts.net/")!, discovered: true)
        var shared = WebApp(name: "Echo", startURL: URL(string: "https://echo.taildef456.ts.net/")!, discovered: true)
        shared.membershipID = "m1"
        for state in [NodeState.needsLogin(login), .idle, .ready] {
            XCTAssertNil(OwnerEmptyState.of(ownerEnabled: true, state: state, account: riley, signedIn: false, looked: true, lockedOut: false,
                                            apps: [shared, own]), "an app of the owner's: \(state)")
            XCTAssertNil(OwnerEmptyState.of(ownerEnabled: false, state: state, account: riley, signedIn: false, looked: true, lockedOut: false,
                                            apps: [shared]), "owner mode off: \(state)")
        }
    }

    /// The typical newcomer: a computer on the tailnet with no connector yet never answers its
    /// probe. The node still settles at ready, and its first look coming back, empty, brings
    /// the Signed In card with Set Up My Computer rather than Finding for good.
    @MainActor
    func testAComputerWithNoConnectorYetStillBringsTheSignedInCard() {
        let node = MembershipNode(id: Membership.ownerID) { nil }
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        func card() -> OwnerEmptyState? {
            OwnerEmptyState.of(ownerEnabled: true, state: node.state, account: "riley@example.com", signedIn: true, looked: node.hasLooked,
                               lockedOut: false, apps: [])
        }
        XCTAssertEqual(card(), .finding)
        let mac = "mac.tail0000.ts.net"
        for _ in 0...NodeMachine.maxRetries where node.state != .ready {
            node.pretend(looked: Discovery.Outcome(answered: [mac: false]), probed: [mac])
        }
        XCTAssertEqual(node.state, .ready)
        XCTAssertEqual(node.answers, [mac: false], "out of retries, nobody answered: the computer counts as away")
        XCTAssertEqual(card(), .signedIn(account: "riley@example.com"))
        node.pretend(.start)
        XCTAssertFalse(node.hasLooked, "a node started again waits for its own first look")
        XCTAssertEqual(card(), .finding)
        node.pretend(.backend(state: "Running", authURL: nil))
        for _ in 0...NodeMachine.maxRetries where node.state != .ready {
            node.pretend(looked: Discovery.Outcome(answered: [mac: false]), probed: [mac])
        }
        XCTAssertTrue(node.hasLooked)
        node.pretend(.stop)
        XCTAssertFalse(node.hasLooked, "a stopped node forgets its look too")
    }

    /// A guest's node out of retries with no computer answering marks each one it probed as
    /// away: their tiles dim and the miss is fresh. A look that hears one of them clears it.
    @MainActor
    func testALookNobodyAnsweredMarksEveryComputerAway() {
        let node = MembershipNode(id: "nobody-answered-test") { nil }
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        let mac = "mac.tail0000.ts.net", pi = "pi.tail0000.ts.net"
        func away(_ host: String) -> Bool {
            node.isOffline(WebApp(name: "App", startURL: URL(string: "https://\(host)/")!, discovered: true), online: true)
                && node.missedLately(host)
        }
        node.pretend(looked: Discovery.Outcome(answered: [mac: false, pi: false]), probed: [mac, pi])
        XCTAssertEqual(node.state, .retrying(attempt: 1))
        XCTAssertNil(node.answers, "a node still retrying says nothing yet")
        XCTAssertFalse(node.missedLately(mac))
        for _ in 0..<NodeMachine.maxRetries {
            node.pretend(looked: Discovery.Outcome(answered: [mac: false, pi: false]), probed: [mac, pi])
        }
        XCTAssertEqual(node.state, .ready)
        XCTAssertEqual(node.answers, [mac: false, pi: false])
        XCTAssertTrue(away(mac))
        XCTAssertTrue(away(pi))
        node.pretend(looked: Discovery.Outcome(reachable: true, answered: [mac: true, pi: false]), probed: [mac, pi])
        XCTAssertFalse(away(mac), "it answered")
        XCTAssertTrue(away(pi))
    }

    /// The owner's look nobody answered marks every computer away, which dims a found app's
    /// tile but not one added by address: a look asks the connector's port, which such an app's
    /// computer may never answer. The gate still knows its fresh miss.
    @MainActor
    func testALookNobodyAnsweredLeavesAnAppAddedByAddressAlone() {
        let node = MembershipNode(id: Membership.ownerID) { nil }
        let mac = "mac.tail0000.ts.net", pi = "pi.tail0000.ts.net"
        let added = WebApp(name: "Grafana", startURL: URL(string: "https://\(mac):8443/")!)
        let chores = WebApp(name: "Chores", startURL: URL(string: "https://\(pi)/")!, discovered: true)
        node.launcherApps = { [added, chores] }
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        for _ in 0...NodeMachine.maxRetries where node.state != .ready {
            node.pretend(looked: Discovery.Outcome(answered: [mac: false, pi: false]), probed: [mac, pi])
        }
        XCTAssertEqual(node.state, .ready)
        XCTAssertEqual(node.answers, [mac: false, pi: false])
        XCTAssertFalse(node.isOffline(added, online: true), "the look's silence dimmed an app added by address")
        XCTAssertTrue(node.isOffline(chores, online: true))
        XCTAssertTrue(node.missedLately(mac))
    }

    /// The owner's look where another computer's connector answers and the computer of an app
    /// added by address doesn't, on the connector's port: that app's tile stays bright.
    @MainActor
    func testAnAppAddedByAddressStaysBrightWhenAnotherComputerAnswers() {
        let node = MembershipNode(id: Membership.ownerID) { nil }
        let mac = "mac.tail0000.ts.net", pi = "pi.tail0000.ts.net"
        let added = WebApp(name: "Grafana", startURL: URL(string: "https://\(mac):8443/")!)
        let chores = WebApp(name: "Chores", startURL: URL(string: "https://\(pi)/")!, discovered: true)
        node.launcherApps = { [added, chores] }
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        node.pretend(looked: Discovery.Outcome(reachable: true, answered: [pi: true]), probed: [mac, pi])
        XCTAssertEqual(node.state, .ready)
        XCTAssertEqual(node.answers, [mac: false, pi: true])
        XCTAssertFalse(node.isOffline(added, online: true), "another computer's answer dimmed an app added by address")
        XCTAssertFalse(node.isOffline(chores, online: true))
    }

    /// A check under way as its node stops writes nothing for the next node, neither the host's
    /// answer nor a miss, and its caller still hears what it found.
    @MainActor
    func testACheckThatOutlivesItsNodeWritesNothing() async {
        let node = MembershipNode(id: Membership.ownerID) { nil }
        let mac = "mac.tail0000.ts.net"
        let app = WebApp(name: "Chores", startURL: URL(string: "https://\(mac)/")!, discovered: true)
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [HeldProtocol.self]
        for refused in [true, false] {
            HeldProtocol.refuses = refused
            node.pretend(readyWith: URLSession(configuration: configuration), answering: [mac: true])
            let check = Task { await node.canReach(app) }
            try? await Task.sleep(for: .milliseconds(100))
            node.pretend(.stop)
            let reach = await check.value
            XCTAssertEqual(reach, refused ? .unreachable : .reached, "not the check's own answer")
            XCTAssertEqual(node.answers, [mac: true], "the check wrote its answer for the next node")
            XCTAssertFalse(node.missedLately(mac), "the check stamped a miss for the next node")
        }
    }

    /// The first app's haptic and announcement: the owner's first app arriving, and nothing else.
    func testOnlyTheOwnersFirstAppArrivingIsAnnounced() {
        let chores = WebApp(name: "Chores", startURL: URL(string: "https://chores.tail0000.ts.net/")!, discovered: true)
        let notes = WebApp(name: "Notes", startURL: URL(string: "https://notes.tail0000.ts.net/")!, discovered: true)
        var shared = WebApp(name: "Echo", startURL: URL(string: "https://echo.taildef456.ts.net/")!, discovered: true)
        shared.membershipID = "m1"
        func at(_ apps: [WebApp], read: Bool = true) -> OwnerArrival { OwnerArrival(apps: apps, readInFull: read) }
        XCTAssertEqual(OwnerArrival.arrived(from: at([]), to: at([chores])), chores)
        XCTAssertEqual(OwnerArrival.arrived(from: at([shared]), to: at([shared, notes])), notes, "beside a shared app")
        XCTAssertNil(OwnerArrival.arrived(from: at([chores, notes]), to: at([notes, chores])), "a reordering")
        XCTAssertNil(OwnerArrival.arrived(from: at([chores, notes]), to: at([notes])), "a removal")
        XCTAssertNil(OwnerArrival.arrived(from: at([chores]), to: at([chores, notes])), "a second app")
        XCTAssertNil(OwnerArrival.arrived(from: at([], read: false), to: at([chores, notes])), "a list read late")
        XCTAssertNil(OwnerArrival.arrived(from: at([]), to: at([shared])), "a shared app")
    }

    /// An owner with apps sees a card only for a step to take.
    func testAnOwnerWithAppsSeesOnlySignInAndApproval() {
        XCTAssertEqual(OwnerEmptyState.banner(ownerEnabled: true, state: .needsLogin(login)), .connect(login))
        XCTAssertEqual(OwnerEmptyState.banner(ownerEnabled: true, state: .awaitingApproval), .approve)
        XCTAssertNil(OwnerEmptyState.banner(ownerEnabled: true, state: .ready))
        XCTAssertNil(OwnerEmptyState.banner(ownerEnabled: false, state: .needsLogin(login)))
    }

    /// One card, one action: beside a card the pill says nothing, but for Offline, which the
    /// pill shows over any state but a stuck node's.
    func testThePillKeepsQuietBesideACard() {
        let failed = NodeState.failed("Can’t connect.")
        XCTAssertEqual(OwnerEmptyState.pill(failed, beside: .couldNotConnect), .idle)
        XCTAssertEqual(OwnerEmptyState.pill(failed, beside: .connect(nil)), .idle)
        XCTAssertEqual(OwnerEmptyState.pill(.connecting, beside: .finding), .idle)
        XCTAssertEqual(OwnerEmptyState.pill(.ready, beside: .lockedOut), .idle)
        XCTAssertEqual(OwnerEmptyState.pill(failed, beside: nil), failed, "an owner with apps: the pill says it")
        let stuck = NodeState.failed(ConnectionCopy.stuck)
        XCTAssertEqual(OwnerEmptyState.pill(stuck, beside: .stuck), .idle)
        XCTAssertEqual(OwnerEmptyState.pill(stuck, beside: nil), stuck, "with no card, the pill says it whole")
    }

    func testTheSignedInCardsWords() {
        XCTAssertEqual(TailnetBanner.finding, "Looking for your apps…")
        XCTAssertEqual(TailnetBanner.couldNotConnect.title, "Couldn’t Connect")
        XCTAssertEqual(ConnectionCopy.stuckTitle, "Ovenlight Is Stuck")
        XCTAssertEqual(ConnectionCopy.stuck, "Ovenlight is stuck. Swipe up on it in the App Switcher, then open it again.",
                       "the one line is the card's title and body")
        XCTAssertEqual(TailnetBanner.couldNotConnectBody, "Your apps show up here once this \(ConnectionCopy.device) reaches Tailscale.")
        XCTAssertEqual(TailnetBanner.couldNotConnect.button, "Try Again")
        XCTAssertEqual(TailnetBanner.signedInTitle, "You’re Signed In")
        XCTAssertEqual(TailnetBanner.signedInBody, "Apps you publish on your computer show up here on their own, once it’s signed in to the same Tailscale account.")
        XCTAssertEqual(TailnetBanner.signedInAs("riley@example.com"), "Signed in as riley@example.com")
        XCTAssertEqual(SetUpComputerSheet.signedIn("riley@example.com"), "Signed in as riley@example.com")
        XCTAssertEqual(SetUpComputerSheet.signedIn(nil), "Signed in")
    }
}

/// Pull down on the launcher: one look at a time.
@MainActor
final class LauncherRefreshTests: XCTestCase {
    func testAPullStartsOneLookAndAPullDuringItStartsNone() async {
        let refresh = LauncherRefresh()
        var looks = 0
        let (gate, open) = AsyncStream<Void>.makeStream()
        let work: @MainActor () async -> Void = {
            looks += 1
            for await _ in gate { break }
        }
        let first = Task { await refresh.pull(work) }
        while refresh.started == 0 { await Task.yield() }
        let second = Task { await refresh.pull(work) }
        let front = Task { await refresh.run(work) }
        for _ in 0..<20 { await Task.yield() }
        XCTAssertEqual(refresh.started, 1, "a pull and a return to the front during the look start none")
        open.yield()
        open.finish()
        await first.value
        await second.value
        await front.value
        XCTAssertEqual(looks, 1)

        await refresh.pull { looks += 1 }
        XCTAssertEqual(refresh.started, 2, "the next pull after it ends looks again")
        XCTAssertEqual(looks, 2)
    }

    func testAPullsSpinnerStopsAtItsLimit() async {
        let refresh = LauncherRefresh()
        let clock = ContinuousClock(), began = clock.now
        await refresh.pull(limit: .milliseconds(200)) { try? await Task.sleep(for: .seconds(5)) }
        XCTAssertLessThan(clock.now - began, .seconds(2))
        XCTAssertEqual(LauncherRefresh.pullLimit, .seconds(5))
    }
}
