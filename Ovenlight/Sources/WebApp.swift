import Foundation

/// One web app the user can open. Each app gets its own website data store, so cookies,
/// localStorage and caches never leak between apps.
struct WebApp: Codable, Identifiable, Hashable {
    var id: UUID
    var name: String
    var startURL: URL
    var themeColorHex: String?
    /// File name of the cached icon inside the icons directory, if one was fetched.
    var iconFile: String?
    var dataStoreID: UUID
    /// Found on the tailnet through a connector's ovenlight.json, rather than added by URL.
    var discovered: Bool
    /// The person added it by its address, before or after discovery found it: it stays until
    /// they remove it, even once its computer stops publishing it (`GuestManager.unpublished`).
    var addedByAddress: Bool
    /// The name the app's manifest gave it last, so a later rename in the manifest can
    /// replace it without overwriting a name the user chose.
    var manifestName: String?
    /// The app's slug on its connector, from ovenlight.json or the invite.
    var slug: String?
    /// Set for an app someone else shared: the guest membership whose node reaches it.
    /// Nil for the owner's own apps and apps added by address.
    var membershipID: String?
    /// Who shared it ("Riley"), for "from Riley" on its tile.
    var sharedBy: String?
    /// Arrived on its own (shared with this iPhone, or discovered) and not opened yet: its
    /// tile shows the blue dot the Home Screen gives newly installed apps.
    var isNew: Bool
    /// For an app added from an invite's starter copy while its claim waits
    /// (`GuestManager.openStarter`): when the copy stops opening, the invite's expiry, and
    /// the invite it opened for, which only this entry records.
    var starterExpires: Date?
    var starterInvite: String?
    /// Where the app takes a share, from its manifest. Nil for one that takes none, and for
    /// one no refresh has read since it came from a version without this field.
    var shareTarget: ShareTarget?

    init(name: String, startURL: URL, themeColorHex: String? = nil, discovered: Bool = false) {
        self.id = UUID()
        self.name = name
        self.startURL = startURL
        self.themeColorHex = themeColorHex
        self.iconFile = nil
        self.dataStoreID = UUID()
        self.discovered = discovered
        self.addedByAddress = false
        self.isNew = false
    }

    /// Shared with this iPhone by someone else, as a guest.
    var isShared: Bool { membershipID != nil }

    /// Shared from a trial server (`Membership.trial`). What that may change: `InviteLink.trial`.
    @MainActor var isTrial: Bool { membershipID.flatMap { NodeManager.shared.memberships[$0] }?.trial == true }

    var isStarter: Bool { starterExpires != nil }

    /// Served by an Ovenlight connector, which answers feedback and whoami.
    var hasConnector: Bool { isShared || discovered }

    var host: String { startURL.host ?? "" }

    /// True unless the user renamed the app.
    var hasDefaultName: Bool { name.isEmpty || name == host || name == manifestName }

    /// The longest theme color `Color(hex:)` reads. A longer string can't be a color, and
    /// isn't kept in the file every launch reads.
    static let maxThemeColor = 16

    /// A theme color from a computer or that file, to keep: none past `maxThemeColor`.
    static func keptThemeColor(_ text: String?) -> String? {
        text.flatMap { $0.utf8.count <= maxThemeColor ? $0 : nil }
    }

    /// A slug from a computer, an invite or that file, to keep: only one the connector would
    /// name (`AdminApp.slugPattern`).
    static func keptSlug(_ text: String?) -> String? {
        text.flatMap { $0.range(of: AdminApp.slugPattern, options: .regularExpression) != nil ? $0 : nil }
    }
}

extension WebApp {
    /// Only what opens the app and finds its data is required; the rest falls back, so a
    /// file another version wrote still loads.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(UUID.self, forKey: .id)
        startURL = try c.decode(URL.self, forKey: .startURL)
        starterExpires = try? c.decodeIfPresent(Date.self, forKey: .starterExpires)
        starterInvite = try? c.decodeIfPresent(String.self, forKey: .starterInvite)
        dataStoreID = try c.decode(UUID.self, forKey: .dataStoreID)
        // A shared app without its membership would count as the owner's own.
        membershipID = try c.decodeIfPresent(String.self, forKey: .membershipID)
        name = (try? c.decodeIfPresent(String.self, forKey: .name)) ?? ""
        themeColorHex = Self.keptThemeColor(try? c.decodeIfPresent(String.self, forKey: .themeColorHex))
        iconFile = try? c.decodeIfPresent(String.self, forKey: .iconFile)
        discovered = (try? c.decodeIfPresent(Bool.self, forKey: .discovered)) ?? false
        addedByAddress = (try? c.decodeIfPresent(Bool.self, forKey: .addedByAddress)) ?? false
        manifestName = try? c.decodeIfPresent(String.self, forKey: .manifestName)
        slug = Self.keptSlug(try? c.decodeIfPresent(String.self, forKey: .slug))
        sharedBy = try? c.decodeIfPresent(String.self, forKey: .sharedBy)
        isNew = (try? c.decodeIfPresent(Bool.self, forKey: .isNew)) ?? false
        shareTarget = try? c.decodeIfPresent(ShareTarget.self, forKey: .shareTarget)
    }
}

/// Folds apps found on the tailnet into the user's list: one tile per host, however the
/// app got there, and never one the user removed. A host a shared app holds stays its, as
/// `AppRegistry.addShared` keeps one membership's host from another: discovery is the one
/// way an app of the owner's becomes a connector's, with a push key under its host, and
/// that key would be the one the shared app's connector holds.
enum DiscoveryMerge {
    static func merge(_ found: [DiscoveredApp], into apps: [WebApp], dismissedHosts: Set<String>) -> [WebApp] {
        var apps = apps
        var seen = Set(apps.filter(\.isShared).map { Discovery.normalizedHost($0.host) })
        for item in found {
            let host = Discovery.normalizedHost(item.host)
            guard !host.isEmpty, !dismissedHosts.contains(host), seen.insert(host).inserted else { continue }
            // Only the owner's own apps; a shared app belongs to its owner's network.
            if let index = apps.firstIndex(where: { !$0.isShared && Discovery.normalizedHost($0.host) == host }) {
                if apps[index].hasDefaultName { apps[index].name = item.manifest.name }
                apps[index].manifestName = item.manifest.name
                if let theme = item.manifest.themeColor { apps[index].themeColorHex = theme }
                if let slug = item.manifest.slug { apps[index].slug = slug }
                apps[index].shareTarget = item.manifest.shareTarget(keeping: apps[index].shareTarget)
                // Added by its address, it's still a connector's app: Send Feedback and Share.
                apps[index].discovered = true
            } else {
                var app = WebApp(name: item.manifest.name, startURL: item.startURL,
                                 themeColorHex: item.manifest.themeColor, discovered: true)
                app.manifestName = item.manifest.name
                app.slug = item.manifest.slug
                app.shareTarget = item.manifest.shareTarget
                app.isNew = true
                apps.append(app)
            }
        }
        return apps
    }
}

/// Parses an app's home page and web manifest into display metadata.
enum ManifestParser {
    struct Metadata: Equatable {
        var name: String?
        var themeColorHex: String?
        var iconURL: URL?
        var shareTarget: ShareTarget?
    }

    /// Finds `<link rel="manifest">` and `<link rel="apple-touch-icon">` in an HTML page. Only
    /// links on the page's own host count, as for a connector's icon (`DiscoveredApp.iconURL`).
    static func links(inHTML html: String, baseURL: URL) -> (manifest: URL?, touchIcon: URL?) {
        var manifest: URL?
        var touchIcon: URL?
        // A tag's run stops at the next `<`, so one that never closes costs its own run, not the rest of the page.
        for tag in matches(of: "<link\\b[^<>]*>", in: html) {
            guard let rel = attribute("rel", in: tag)?.lowercased(),
                  let href = attribute("href", in: tag),
                  let url = resolve(href, against: baseURL), isOnHost(url, of: baseURL) else { continue }
            let rels = rel.split(separator: " ")
            if manifest == nil, rels.contains("manifest") { manifest = url }
            if touchIcon == nil, rels.contains("apple-touch-icon") { touchIcon = url }
        }
        return (manifest, touchIcon)
    }

    static func title(inHTML html: String) -> String? {
        // The tag's run stops at the next `<`, as in `links`.
        guard let range = html.range(of: "<title[^<>]*>([^<]*)</title>",
                                     options: [.regularExpression, .caseInsensitive]) else { return nil }
        let inner = html[range].replacingOccurrences(of: "<[^>]+>", with: "", options: .regularExpression)
        let trimmed = inner.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : trimmed
    }

    /// Reads name, theme color and the best raster icon from a web manifest, counting only
    /// icons on its own host.
    static func metadata(fromManifest data: Data, manifestURL: URL) -> Metadata {
        guard let json = try? JSONSerialization.jsonObject(with: data.shallowJSON()) as? [String: Any] else {
            return Metadata()
        }
        let name = (json["name"] as? String) ?? (json["short_name"] as? String)
        let theme = WebApp.keptThemeColor(json["theme_color"] as? String)
        var best: (size: Int, url: URL)?
        for icon in (json["icons"] as? [[String: Any]]) ?? [] {
            guard let src = icon["src"] as? String,
                  let url = resolve(src, against: manifestURL), isOnHost(url, of: manifestURL) else { continue }
            // UIImage can't decode SVG; skip it and anything declared as non-raster.
            if let type = icon["type"] as? String, type.contains("svg") { continue }
            if url.pathExtension.lowercased() == "svg" { continue }
            let size = largestSize(icon["sizes"] as? String)
            // Prefer the largest icon up to 512px; anything bigger only wastes download.
            let score = size > 512 ? 512 - (size - 512) / 1000 : size
            if best == nil || score > best!.size { best = (score, url) }
        }
        let shareTarget = (json["share_target"] as? [String: Any]).flatMap { ShareTarget(manifest: $0, manifestURL: manifestURL) }
        return Metadata(name: name, themeColorHex: theme, iconURL: best?.url, shareTarget: shareTarget)
    }

    /// A link resolved against `base`, or nil past 2 KB, which no icon's or manifest's address
    /// reaches: as on Android, a page's endless run of `..` segments then costs nothing on any
    /// iOS version.
    static func resolve(_ reference: String, against base: URL) -> URL? {
        reference.utf8.count <= 2048 ? URL(string: reference, relativeTo: base)?.absoluteURL : nil
    }

    private static func isOnHost(_ url: URL, of base: URL) -> Bool {
        Discovery.normalizedHost(url.host ?? "") == Discovery.normalizedHost(base.host ?? "")
    }

    private static func largestSize(_ sizes: String?) -> Int {
        guard let sizes else { return 0 }
        return sizes.split(separator: " ").compactMap { token -> Int? in
            let parts = token.lowercased().split(separator: "x")
            guard parts.count == 2 else { return nil }
            return Int(parts[0])
        }.max() ?? 0
    }

    private static func matches(of pattern: String, in text: String) -> [String] {
        guard let regex = try? NSRegularExpression(pattern: pattern, options: .caseInsensitive) else { return [] }
        let ns = text as NSString
        return regex.matches(in: text, range: NSRange(location: 0, length: ns.length)).map { ns.substring(with: $0.range) }
    }

    /// The attributes `links` reads, compiled once rather than for each of a page's tags.
    private static let attributes = ["rel", "href"].reduce(into: [String: NSRegularExpression]()) { patterns, name in
        patterns[name] = try? NSRegularExpression(pattern: "\\b\(name)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", options: .caseInsensitive)
    }

    private static func attribute(_ name: String, in tag: String) -> String? {
        guard let regex = attributes[name] else { return nil }
        let ns = tag as NSString
        guard let match = regex.firstMatch(in: tag, range: NSRange(location: 0, length: ns.length)) else { return nil }
        for group in 1...3 where match.range(at: group).location != NSNotFound {
            return ns.substring(with: match.range(at: group))
        }
        return nil
    }
}

/// Decides what happens when an app's page tries to navigate somewhere.
enum NavigationPolicy {
    enum Decision: Equatable {
        case allow
        /// Leave the app: open in an in-app Safari sheet (web) or hand to the system (mailto, tel...).
        case openExternally(URL)
        case refuse
    }

    static let maxAddressBytes = 2 << 20

    /// Schemes iOS itself confirms before opening (calls). Every other app Ovenlight asks
    /// about first: a page's script can fake a link tap, and `shortcuts://` runs shortcuts.
    /// Not FaceTime, which iOS may start without asking.
    static let systemConfirms: Set<String> = ["tel"]

    static func asksBeforeOpening(_ url: URL) -> Bool {
        !systemConfirms.contains(url.scheme?.lowercased() ?? "")
    }

    /// The link as the confirmation names it, cut short without hiding the site: what follows
    /// the host goes first, and a host too long for the room keeps as much of its right-hand end,
    /// the site that owns it, as fits. A link with no host (`sms:`) is cut at its end.
    static func target(of url: URL) -> String {
        let text = url.absoluteString
        return "\u{201C}" + (text.count > 80 ? cut(text, to: 79) : text) + "\u{201D}"
    }

    /// At most `room` characters of `text`, and an ellipsis for each end cut.
    private static func cut(_ text: String, to room: Int) -> String {
        guard let parts = URLComponents(string: text), let host = parts.rangeOfHost else { return String(text.prefix(room)) + "\u{2026}" }
        let start = (parts.rangeOfUser ?? host).lowerBound, end = (parts.rangeOfPort ?? host).upperBound
        let head = String(text[..<end])
        if head.count <= room { return head + text[end...].prefix(room - head.count) + "\u{2026}" }
        let lead = String(text[..<start]) + "\u{2026}"
        // A scheme that leaves no room for the host, which no site's link has, is cut at the end.
        guard lead.count < room else { return String(text.prefix(room)) + "\u{2026}" }
        let tail = text[start..<end].suffix(room - lead.count)
        // From the first label that starts inside it while two labels still show, else all of it.
        let label = tail.firstIndex(of: ".").map { tail[tail.index(after: $0)...] }.flatMap { $0.contains(".") ? $0 : nil } ?? tail
        return lead + label + (end < text.endIndex ? "\u{2026}" : "")
    }

    /// Plain HTTP to a tailnet name, which nothing in Ovenlight sends: the exception Keep Warm
    /// needs from App Transport Security for ts.net would otherwise let it through.
    static func isPlainHTTPToTailnet(_ url: URL?) -> Bool {
        url?.scheme?.lowercased() == "http" && Discovery.normalizedHost(url?.host ?? "").hasSuffix(".ts.net")
    }

    /// Whether a page may send the person's Safari view to this host: not to a Tailscale
    /// control server (`controlHosts`: its sign-in and device approval pages run in the same
    /// browser as Ovenlight's own), nor to a name under ts.net (Safari would look it up in
    /// public DNS, and the app's own origin is allowed before this), nor to the phone itself or
    /// an address on the owner's own network, which Safari would reach outside Ovenlight's
    /// proxy. The ranges
    /// `ContentRules.blockedHosts` blocks, with Tailscale's. A host is as the URL parses it, so
    /// decimal, hex and octal spellings of an IPv4 address count too.
    static func isUnreachableForSafari(_ host: String, controlHosts: Set<String>) -> Bool {
        var host = Discovery.normalizedHost(host)
        if host.hasPrefix("["), host.hasSuffix("]") { host = String(host.dropFirst().dropLast()) }
        if let zone = host.firstIndex(of: "%") { host = String(host[..<zone]) }
        if controlHosts.contains(host) || isLocalhostName(host) || isLocalNetworkName(host) { return true }
        if host == "ts.net" || host.hasSuffix(".ts.net") { return true }
        var v4 = in_addr(), v6 = in6_addr()
        if inet_aton(host, &v4) == 1 { return isLocalOrTailnet(v4: withUnsafeBytes(of: &v4) { Array($0) }) }
        guard inet_pton(AF_INET6, host, &v6) == 1 else { return false }
        let b = withUnsafeBytes(of: &v6) { Array($0) }
        // ::a.b.c.d (so :: and ::1), ::ffff:a.b.c.d and ::ffff:0:a.b.c.d are the IPv4 address.
        if b[..<10].allSatisfy({ $0 == 0 }), b[10] == b[11], b[10] == 0 || b[10] == 0xff {
            return isLocalOrTailnet(v4: Array(b[12...]))
        }
        if b[..<8].allSatisfy({ $0 == 0 }), b[8...11] == [0xff, 0xff, 0, 0] { return isLocalOrTailnet(v4: Array(b[12...])) }
        // 64:ff9b::/96 (NAT64) carries the IPv4 address the same way.
        if b[..<12] == [0, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0] {
            return isLocalOrTailnet(v4: Array(b[12...]))
        }
        // 64:ff9b:1::/48 (RFC 8215) is local-use: never a public destination, and where its IPv4
        // address sits depends on the prefix length, so all of it goes.
        if b[..<6] == [0, 0x64, 0xff, 0x9b, 0, 1] { return true }
        // fc00::/7 (with Tailscale's fd7a:115c:a1e0::/48) and fe80::/10.
        return b[0] & 0xfe == 0xfc || b[0] == 0xfe && b[1] & 0xc0 == 0x80
    }

    /// Claude's new chat, `https://claude.ai/new`, where Fix with Claude sends its message: a tap
    /// opens it in Claude's own app where it's installed (`WebCoordinator.openExternally`), which
    /// only fills the composer. That host and path exactly, with no port or user.
    static func isClaudeComposer(_ url: URL) -> Bool {
        url.scheme == "https" && url.host == "claude.ai" && url.port == nil && url.user == nil && url.password == nil
            && url.path(percentEncoded: true) == "/new"
    }

    /// Claude's Add custom connector, prefilled with a box's MCP address, as a box's Add to Claude
    /// answers its tap: opened in Claude's own app the same way, where the person still taps Add.
    /// Only that path, with exactly `modal=add-custom-connector`, `connectorName=Ovenlight` and a
    /// `connectorUrl`, each once and nothing else, as written, and only an address
    /// `boxConnectorURLPattern` takes whole once its escapes are undone, once, on the tailnet of
    /// the page's own app (`appHost`, `isOnTailnet`): the box's Claude node sits beside its app.
    static func isClaudeConnectorAdd(_ url: URL, appHost: String) -> Bool {
        guard url.scheme == "https", url.host == "claude.ai", url.port == nil, url.user == nil, url.password == nil,
              url.path(percentEncoded: true) == "/customize/connectors", url.fragment == nil,
              let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.percentEncodedQueryItems,
              items.count == 3, Set(items.map(\.name)).count == 3 else { return false }
        let value = { (name: String) in items.first { $0.name == name }?.value }
        guard value("modal") == "add-custom-connector", value("connectorName") == "Ovenlight",
              let box = value("connectorUrl")?.removingPercentEncoding else { return false }
        // The whole text: ICU's `$` also matches before a final line break, and Go's doesn't.
        let whole = NSRange(box.startIndex..., in: box)
        guard boxConnectorURL.firstMatch(in: box, options: .anchored, range: whole)?.range == whole else { return false }
        // The pattern allows no user, port or other slash, so the host runs from the scheme to /mcp.
        return isOnTailnet(String(box.dropFirst("https://".count).prefix { $0 != "/" }), of: appHost)
    }

    /// Whether `host` is a node on the tailnet of `appHost`, itself a node under ts.net
    /// (`<node>.<tailnet>.ts.net`): it ends in a dot and the app host's last three labels,
    /// compared in lowercase.
    static func isOnTailnet(_ host: String, of appHost: String) -> Bool {
        let labels = Discovery.normalizedHost(appHost).split(separator: ".", omittingEmptySubsequences: false)
        let tailnet = labels.suffix(3)
        guard labels.count >= 4, tailnet.last == "net", tailnet.dropLast().last == "ts", !labels.contains("") else { return false }
        return Discovery.normalizedHost(host).hasSuffix("." + tailnet.joined(separator: "."))
    }

    /// A box's connector address, character for character the pattern the box and /connect
    /// check it with (connector/box_signin.go's `boxConnectorURL`, site/connect.js's `BOX_URL`).
    static let boxConnectorURLPattern = #"^https:\/\/(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+[Tt][Ss]\.[Nn][Ee][Tt]\/mcp(?:\/[A-Za-z0-9_-]+)?$"#
    private static let boxConnectorURL = try! NSRegularExpression(pattern: boxConnectorURLPattern)

    /// What a tap on a page of the app at `appHost` hands to Claude's own app
    /// (`WebCoordinator.openExternally`).
    static func opensInClaude(_ url: URL, appHost: String) -> Bool { isClaudeComposer(url) || isClaudeConnectorAdd(url, appHost: appHost) }

    /// Whether `openExternally` hands a link to Claude's own app (`opensInClaude`): only the
    /// person's tap (`tapped`), within 10 seconds of their last touch on the page, as for "Not
    /// saved", with the page on top. A touch only counts on the page itself (`TouchWatcher` sits
    /// on its web view), and under Ovenlight's own sheet the page isn't on top. Anything else
    /// goes to the Safari view, with its asks. A touch the clock puts in the future, set back
    /// since, is no touch.
    static func handsToClaude(url: URL, appHost: String, tapped: Bool, lastTouch: Date, now: Date, onTop: Bool) -> Bool {
        let age = now.timeIntervalSince(lastTouch)
        return tapped && onTop && 0 <= age && age < 10 && opensInClaude(url, appHost: appHost)
    }

    /// localhost and its subdomains, which no app host is.
    static func isLocalhostName(_ host: String) -> Bool { host == "localhost" || host.hasSuffix(".localhost") }

    /// Names only the local network answers (mDNS's `local`, and `home.arpa`), which Safari
    /// would reach outside Ovenlight's proxy.
    static func isLocalNetworkName(_ host: String) -> Bool {
        ["local", "home.arpa"].contains { host == $0 || host.hasSuffix("." + $0) }
    }

    /// Other browsers' schemes, as each documents or registers them (lowercased), which open the
    /// address they carry in that browser, outside `isUnreachableForSafari`. No such list can be
    /// complete, and none needs to be: what keeps the sign-in from going along is the Safari
    /// view's clean data (`SafariData`), never this list.
    static let browserSchemes: Set<String> = [
        "x-safari-http", "x-safari-https", "googlechrome", "googlechromes", "googlechrome-x-callback", "firefox",
        "firefox-focus", "firefox-klar", "brave", "ddgquicklink", "microsoft-edge-http", "microsoft-edge-https",
    ]

    private static func isLocalOrTailnet(v4 b: [UInt8]) -> Bool {
        switch (b[0], b[1]) {
        case (0, _), (10, _), (127, _), (192, 168), (169, 254), (172, 16...31), (100, 64...127): true
        default: false
        }
    }

    /// `tapped`: a link activated in the main frame. Other apps (mailto, tel...)
    /// open only then, never from a script or a frame. `inStarter`: the page is a starter copy,
    /// an invite's signed page while its claim waits, which opens nothing else: no other site
    /// or app, whose view would load whatever the page put in the address.
    static func decide(url: URL, appURL: URL, isMainFrame: Bool, tapped: Bool, inStarter: Bool,
                       controlHosts: Set<String>, download: Bool = false) -> Decision {
        let scheme = url.scheme?.lowercased() ?? ""
        // Chrome refuses an address over 2 MB, so no app needs one, and Ovenlight would otherwise
        // load a page's endless popup itself, or hand it to Safari, at gigabytes of memory.
        guard scheme == "data" || url.absoluteString.utf8.count <= maxAddressBytes else { return .refuse }
        switch scheme {
        case "http", "https":
            // Another site's page leaves for Safari, plain HTTP too. Not to Tailscale's sign-in,
            // a tailnet name or an address on the phone or the owner's network, whether tapped
            // or not (a script's click counts as a tap).
            if isMainFrame, !isAppOrigin(url, appURL) {
                return inStarter || isUnreachableForSafari(url.host ?? "", controlHosts: controlHosts) ? .refuse : .openExternally(url)
            }
            return isPlainHTTPToTailnet(url) ? .refuse : .allow
        case "blob":
            // A frame of another site can make one too: the page shows only the app's own.
            return !isMainFrame || isAppOrigin(url, appURL) ? .allow : .refuse
        case "data":
            // A frame of another site could replace the page with a document of its own. The
            // app's pages show their own in frames, and `<a download>` saves one.
            return !isMainFrame || download ? .allow : .refuse
        case "about", "javascript":
            return .allow
        default:
            // Never Ovenlight's own scheme, where a page could hand it an invite of its choosing,
            // nor another browser's.
            return tapped && isMainFrame && !inStarter && scheme != InviteLink.scheme && !browserSchemes.contains(scheme)
                ? .openExternally(url) : .refuse
        }
    }

    /// Whether `url` is of the app's own origin, `appURL`'s scheme, host and port (443 or 80
    /// when none is written), as a blob URL is of the page that made it
    /// (`blob:https://host/<uuid>`). Another port of the app's computer, such as its node's
    /// admin API, is another site. Every check of the app's own pages comes here, as on Android.
    static func isAppOrigin(_ url: URL, _ appURL: URL) -> Bool {
        let page = url.scheme?.lowercased() == "blob" ? URL(string: String(url.absoluteString.dropFirst("blob:".count))) : url
        guard let page, let origin = origin(of: page) else { return false }
        return origin == self.origin(of: appURL)
    }

    private struct Origin: Equatable {
        let scheme: String, host: String, port: Int
    }

    private static func origin(of url: URL) -> Origin? {
        guard let scheme = url.scheme?.lowercased(), let host = url.host, !host.isEmpty,
              let port = url.port ?? ["https": 443, "http": 80][scheme] else { return nil }
        return Origin(scheme: scheme, host: Discovery.normalizedHost(host), port: port)
    }

    /// A popup loaded in the app's own view goes out as Ovenlight's load, without the
    /// cross-site marking the connector checks and with the app's SameSite cookies, so only
    /// the app's own pages may make one: one from a frame of another site, `origin`, or with
    /// no frame is dropped (nil), as one for another site is.
    static func popupRequest(_ request: URLRequest, from origin: URL?, appURL: URL) -> URLRequest? {
        origin.map { isAppOrigin($0, appURL) } == true ? request : nil
    }
}

/// Turns what someone types into Add App into an app address. A bare host gets https, and
/// a bare name (`notes`) the owner's tailnet once it's known; anything that isn't https is
/// refused. Add App opens only the owner's own computers: apps anywhere else come by an
/// invite, or by discovery once their owner publishes them.
enum AppAddress {
    static func url(from text: String, completingWith suffix: String? = nil) -> URL? {
        var text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if !text.contains("://") { text = "https://" + text }
        guard var url = URL(string: text), url.scheme?.lowercased() == "https", let host = url.host else { return nil }
        if !host.contains("."), let suffix = suffix.map(Discovery.normalizedHost), !suffix.isEmpty,
           var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) {
            parts.host = host + "." + suffix
            url = parts.url ?? url
        }
        return url.host?.contains(".") == true ? url : nil
    }

    /// The address, only if it's on the owner's own tailnet. Nil `ownerSuffix` (owner mode
    /// off, or not signed in yet) takes nothing.
    static func url(from text: String, ownerSuffix: String?) -> URL? {
        guard let url = url(from: text, completingWith: ownerSuffix),
              Routing.isOnOwnersTailnet(host: url.host ?? "", ownerSuffix: ownerSuffix) else { return nil }
        return url
    }

    // Guests can open Add App too, so none of this names the network underneath.
    static let signInFirst = "Add App opens apps on your own computers. Connect to them first, then add an app by its address."
    static let stillConnecting = "Add App opens apps on your own computers. Ovenlight is still connecting to them, and you can add an app here once it’s connected."

    /// What Add App says before the owner’s tailnet is seen: to wait while their computers connect, else to connect.
    static func beforeConnected(ownerEnabled: Bool, state: NodeState) -> String {
        ownerEnabled && state.isBusy ? stillConnecting : signInFirst
    }
    static let notYourComputer = "Ovenlight opens apps on your own computers. Publish this app with the Ovenlight connector, or ask its owner for an invite."
}
