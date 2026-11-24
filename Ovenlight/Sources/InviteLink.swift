import Foundation
import Network

/// An invite to one app on someone else's machine, as the owner's connector writes it: a
/// universal link, `https://ovenlight.app/join#v=1&control=&key=&owner=&app=&invite=&host=&name=&to=&sign=`,
/// or the same fields as `ovenlight://join?...`. The fields ride in the universal link's
/// fragment, which never reaches the website. The key is a single-use credential until
/// Ovenlight has joined with it. A group invite is `v=2` with `group=1` and no `to`: one link
/// for several people, each naming themself as they join.
struct InviteLink: Codable, Equatable, Hashable {
    /// The owner's control server, where Ovenlight's guest node registers.
    var control: URL
    /// Single-use auth key for the guest node; also proves the claim.
    var key: String
    /// How the owner calls themself ("Riley").
    var owner: String
    /// The app's slug on the owner's connector.
    var app: String
    /// The invite's ID on the connector.
    var invite: String
    /// The app node's name, where Ovenlight claims the invite and opens the app.
    var host: String
    /// The app's name.
    var name: String
    /// What the owner called the person they invited ("Sam").
    var to: String
    /// The connector's Ed25519 public key, in unpadded base64url, which signs the invite's
    /// starter copy (`Mailbox.openStarter`). A link without it gets none.
    var sign: String?
    /// A group invite. Nil for a person's, and in what builds before group invites saved.
    var group: Bool?
    /// A trial server's invite (`trial=1`). Nil for any other, and in what builds before
    /// trials saved. Unsigned, as the owner's name is: it changes words only, and hides only
    /// the first-open tip, never a check, a step or the flow. So the words claim nothing a
    /// faked link could misuse: no lender, no computer, and no promise about the data.
    var trial: Bool?

    static let version = "1"
    static let groupVersion = "2"
    static let maxLabel = 64

    enum ParseError: Error, Equatable {
        case notAnInvite
        case unsupportedVersion
        case insecureControl
        case missingField(String)
        case invalidField(String)
    }

    var appURL: URL { URL(string: "https://\(host)/")! }

    var isGroup: Bool { group == true }

    var isTrial: Bool { trial == true }

    /// The owner's network, as the part of the app's name after its first label. Two
    /// invites with the same control server and domain come from the same owner.
    var networkDomain: String { InviteLink.networkDomain(of: host) }

    /// The link scheme Ovenlight opens.
    static let scheme = "ovenlight"

    /// Tailscale's control server, by either of its names.
    static let tailscaleControlHosts: Set<String> = ["controlplane.tailscale.com", "login.tailscale.com"]

    /// What a page can't send the Safari view to: the control server's hosts and the console,
    /// where Ovenlight's own Machines page approves this iPhone. Not `tailscaleControlHosts`,
    /// which says what counts as Tailscale's control server.
    static let tailscalePagesCantOpenHosts = tailscaleControlHosts.union(["console.tailscale.com"])

    /// Registers with Tailscale's own control server rather than one the owner runs.
    var usesTailscaleControl: Bool { Self.controlKey(control) == Self.tailscaleKey }

    private static let tailscaleKey = "tailscale"

    private static func controlKey(_ url: URL) -> String {
        let scheme = url.scheme?.lowercased() ?? ""
        let host = Discovery.normalizedHost(url.host ?? "")
        let port = url.port ?? (scheme == "http" ? 80 : 443)
        if scheme == "https", tailscaleControlHosts.contains(host), port == 443 { return tailscaleKey }
        return "\(scheme)://\(host):\(port)"
    }

    /// Whether a node's MagicDNS suffix is the network this invite names. A guest node
    /// must be in it before it claims or counts as joined.
    func isNetwork(_ magicDNSSuffix: String?) -> Bool {
        guard let suffix = magicDNSSuffix.map(Discovery.normalizedHost), !suffix.isEmpty else { return false }
        return suffix == networkDomain
    }

    static func networkDomain(of host: String) -> String {
        let host = Discovery.normalizedHost(host)
        guard let dot = host.firstIndex(of: ".") else { return host }
        return String(host[host.index(after: dot)...])
    }

    /// The join page's hosts. iOS opens the app for a tapped link only to another domain than
    /// the page's own, so the page's Open in Ovenlight on iPhone links to `open`.
    private static let universalHosts: Set<String> = ["ovenlight.app", "open.ovenlight.app"]

    /// Whether a link is an invite, in any form Ovenlight accepts, before checking its fields.
    static func isInvite(_ url: URL) -> Bool { encodedFields(of: url) != nil }

    /// The form-encoded fields of an invite link: the query of `ovenlight://join`, or
    /// the fragment of the universal link.
    private static func encodedFields(of url: URL) -> String? {
        let scheme = url.scheme?.lowercased() ?? ""
        if scheme == Self.scheme {
            guard url.host?.lowercased() == "join" else { return nil }
            return URLComponents(url: url, resolvingAgainstBaseURL: false)?.percentEncodedQuery ?? ""
        }
        guard scheme == "https", universalHosts.contains(url.host?.lowercased() ?? ""), url.port == nil,
              universalPaths.contains(url.path) else { return nil }
        guard let fields = URLComponents(url: url, resolvingAgainstBaseURL: false)?.percentEncodedFragment,
              !fields.isEmpty else { return nil }
        return fields
    }

    /// Paths of the universal link: the site serves the page with and without `.html`,
    /// and a trailing slash still reaches it.
    private static let universalPaths: Set<String> = ["/join", "/join/", "/join.html"]

    /// Reads and checks a link. `allowLocalHTTP` accepts an http control server on this
    /// machine, for development against a local Headscale; release builds never do.
    static func parse(_ url: URL, allowLocalHTTP: Bool = isDebugBuild) throws(ParseError) -> InviteLink {
        guard let fields = encodedFields(of: url) else { throw .notAnInvite }
        let items = fields.split(separator: "&").map { pair in
            let parts = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            return (name: String(parts[0]), value: parts.count > 1 ? String(parts[1]) : "")
        }
        // The connector form-encodes: "+" is a space, a literal plus arrives as %2B.
        func value(_ name: String) -> String? {
            items.first { $0.name == name }?.value
                .replacingOccurrences(of: "+", with: "%20").removingPercentEncoding
        }
        func required(_ name: String) throws(ParseError) -> String {
            guard let text = value(name)?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty else {
                throw .missingField(name)
            }
            return text
        }
        // The connector writes v last, so a link cut short loses it first: incomplete, not newer.
        let v = try required("v")
        let group = v == groupVersion && value("group") == "1"
        guard v == version || group else { throw .unsupportedVersion }

        let controlText = try required("control")
        guard let control = URL(string: controlText), let controlHost = control.host, !controlHost.isEmpty,
              control.user == nil, control.password == nil else { throw .invalidField("control") }
        let local = control.scheme?.lowercased() == "http" && allowLocalHTTP
            && ["127.0.0.1", "localhost", "::1"].contains(controlHost.lowercased())
        guard control.scheme?.lowercased() == "https" || local else { throw .insecureControl }

        let key = try required("key")
        guard key.count <= 1024, key.allSatisfy({ $0.isASCII && !$0.isWhitespace }) else { throw .invalidField("key") }
        let app = try required("app")
        guard app.count <= 64, app.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-" || $0 == "_") }) else {
            throw .invalidField("app")
        }
        let invite = try required("invite")
        guard invite.count <= 64, invite.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-") }) else {
            throw .invalidField("invite")
        }
        let host = Discovery.normalizedHost(try required("host"))
        guard isDNSName(host) else { throw .invalidField("host") }

        // A key that isn't one only costs the starter copy. The connector writes no starter for
        // a group invite, so a group link's sign is someone else's.
        let sign = group ? nil : value("sign").flatMap { MailboxSeal.decodeBase64URL($0)?.count == 32 && !$0.contains("=") ? $0 : nil }
        let link = InviteLink(control: control, key: key, owner: label(value("owner")) ?? "Someone", app: app, invite: invite,
                              host: host, name: label(value("name")) ?? app, to: group ? "" : label(value("to")) ?? "", sign: sign,
                              group: group ? true : nil, trial: value("trial") == "1" ? true : nil)
        // Only Tailscale's own control server names networks under ts.net, or in development
        // the local one. Another's invite there would hold a real Tailscale app's host with a
        // starter, and the real invite would be refused as the same app.
        let domain = link.networkDomain
        if domain == "ts.net" || domain.hasSuffix(".ts.net"), !link.usesTailscaleControl, !local { throw .insecureControl }
        return link
    }

    /// Finds an invite in pasted text, for example the whole message the owner sent. Punctuation
    /// after the link ends the sentence, not the link, whose last field is the version number.
    static func parse(text: String, allowLocalHTTP: Bool = isDebugBuild) throws(ParseError) -> InviteLink {
        let pattern = #"(ovenlight://join\?|https://(open\.)?ovenlight\.app/join(\.html|/)?#)[^\s<>"']+"#
        guard let range = text.range(of: pattern, options: [.regularExpression, .caseInsensitive]) else { throw .notAnInvite }
        var link = text[range]
        while let last = link.last, ".,;:!?)]}".contains(last) { link.removeLast() }
        guard let url = URL(string: String(link)) else { throw .notAnInvite }
        return try parse(url, allowLocalHTTP: allowLocalHTTP)
    }

    /// A display label: trimmed, without control characters, on one line, at most 64 characters,
    /// and nil unless one shows, as for a typed name (`isVisibleInName`). A character can carry
    /// any number of combining marks, so only 16 scalars a character are kept.
    static func label(_ text: String?) -> String? {
        guard let text else { return nil }
        let visible = text.unicodeScalars.lazy.filter { !isHidden($0) }
            .map { [.lineSeparator, .paragraphSeparator].contains($0.properties.generalCategory) ? " " : $0 }.prefix(maxLabel * 16)
        let cleaned = String(String.UnicodeScalarView(visible)).trimmingCharacters(in: .whitespacesAndNewlines)
        var kept = String.UnicodeScalarView()
        for character in cleaned.prefix(maxLabel) {
            kept.append(contentsOf: character.unicodeScalars.prefix(16))
            // Cut short, a character can end in a joiner that would take in the next one.
            if character.unicodeScalars.count > 16 { break }
        }
        return kept.contains(where: isVisibleInName) ? String(kept) : nil
    }

    /// A name typed for the connector, for a person, a group link or a group invite's guest,
    /// as the connector takes it: trimmed, and at most 64 scalars, which is what it counts.
    /// Nil for one it refuses: with no visible character, with a control character, a bidi
    /// control that can make it read as another, a line or paragraph separator, "=?", which
    /// apps would read as an encoded name, or a leading "-", which commands would read as an option.
    static func guestName(_ text: String) -> String? {
        let name = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard name.unicodeScalars.contains(where: isVisibleInName), name.unicodeScalars.count <= maxLabel, !name.contains("=?"),
              !name.hasPrefix("-"),
              !name.unicodeScalars.contains(where: isRefusedInName) else { return nil }
        return name
    }

    /// What the connector keeps of a name to tell names apart: not a format character, a
    /// variation selector or another that never shows (U+3164, the Hangul filler), nor a space
    /// or the blank braille pattern (U+2800), which it counts as one (`GuestPerson.nameKey`).
    private static func isVisibleInName(_ scalar: Unicode.Scalar) -> Bool {
        !scalar.properties.isDefaultIgnorableCodePoint && scalar.properties.generalCategory != .format && !scalar.properties.isWhitespace
            && scalar != "\u{2800}"
    }

    private static func isRefusedInName(_ scalar: Unicode.Scalar) -> Bool {
        [.control, .lineSeparator, .paragraphSeparator].contains(scalar.properties.generalCategory) || scalar.properties.isBidiControl
    }

    /// Control and invisible format characters, bidi overrides among them, which can make a
    /// label read as something else. Not the joiners that emoji sequences and scripts such as
    /// Persian and Hindi need (U+200C, U+200D), nor the tags in flags like England's.
    private static func isHidden(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar.value {
        case 0x200C, 0x200D, 0xE0020...0xE007F: return false
        default: return CharacterSet.controlCharacters.contains(scalar)
        }
    }

    /// A multi-label DNS name: letters, digits and hyphens, no port, and no IP address however
    /// it's written (iOS dials `0x7f.0.0.1` as loopback, past the proxy), and no localhost name
    /// (`app.localhost` is loopback too).
    static func isDNSName(_ host: String) -> Bool {
        let labels = host.split(separator: ".", omittingEmptySubsequences: false)
        guard labels.count >= 2, host.count <= 253, !host.allSatisfy({ $0.isNumber || $0 == "." }), IPv4Address(host) == nil,
              !NavigationPolicy.isLocalhostName(host.lowercased()) else {
            return false
        }
        return labels.allSatisfy { label in
            !label.isEmpty && label.count <= 63 && !label.hasPrefix("-") && !label.hasSuffix("-")
                && label.allSatisfy { $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-") }
        }
    }

    static var isDebugBuild: Bool {
        #if DEBUG
        true
        #else
        false
        #endif
    }
}

extension InviteLink.ParseError {
    /// What Ovenlight says about a link it can't use. Neutral: anyone can see it.
    var message: String {
        switch self {
        case .notAnInvite: "This isn’t an Ovenlight invite. Copy the whole invite link you were sent, then try again."
        case .unsupportedVersion: "This invite needs a newer Ovenlight. Update Ovenlight, then open the invite again."
        case .insecureControl: "This invite isn’t secure, so Ovenlight won’t use it. Ask for a new one."
        case .missingField, .invalidField: "This link is incomplete. Ask for it again and copy the whole link."
        }
    }
}
