import Combine
import UIKit
import SwiftUI
import WebKit
import XCTest
@testable import Ovenlight

/// A link in the connector's encoding (url.Values.Encode: spaces as "+", sorted keys), with
/// the escapes its golden file (connector/testdata/wire/invite-created.json) doesn't have.
private let connectorLink = "ovenlight://join?app=echo-board&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=echo-board.taildef456.ts.net"
    + "&invite=3f9a1c2b7e&key=tskey-auth-kX1abc-DEF%2Bghi&name=Echo+Board&owner=Riley&to=Sam+Lee&v=1"

/// The same invite as the universal link the connector sends: the fields in the fragment.
private let universalLink = connectorLink.replacingOccurrences(of: "ovenlight://join?", with: "https://ovenlight.app/join#")

/// A group invite: version 2, no `to`, and `group=1`.
private let groupLink = connectorLink.replacingOccurrences(of: "&to=Sam+Lee&v=1", with: "&group=1&v=2")

/// A trial server's invite: `trial=1` before the version, which stays last.
private let trialLink = connectorLink.replacingOccurrences(of: "&v=1", with: "&trial=1&v=1")

final class InviteLinkTests: XCTestCase {
    private func parse(_ text: String, local: Bool = false) throws -> InviteLink {
        try InviteLink.parse(URL(string: text)!, allowLocalHTTP: local)
    }

    private func error(_ text: String, local: Bool = false) -> InviteLink.ParseError? {
        do {
            _ = try InviteLink.parse(URL(string: text)!, allowLocalHTTP: local)
            return nil
        } catch {
            return error
        }
    }

    /// The connector's own link is read in `testDecodesEveryGoldenFileFromTheConnector`.
    func testReadsTheConnectorsEscapes() throws {
        let link = try parse(connectorLink)
        XCTAssertEqual(link.key, "tskey-auth-kX1abc-DEF+ghi", "%2B is a literal plus")
        XCTAssertEqual(link.to, "Sam Lee", "+ is a space")
        XCTAssertEqual(link.networkDomain, "taildef456.ts.net")
        XCTAssertEqual(link.appURL.absoluteString, "https://echo-board.taildef456.ts.net/")
    }

    /// A control server that isn't Tailscale's can't name its network under ts.net, where it
    /// would hold a real Tailscale app's host with a starter copy.
    func testAnInviteUnderTsNetNeedsTailscalesOwnControl() throws {
        let other = connectorLink.replacingOccurrences(of: "https%3A%2F%2Fcontrolplane.tailscale.com", with: "https%3A%2F%2Fheadscale.example.net")
        XCTAssertEqual(error(other), .insecureControl)
        XCTAssertEqual(error(other, local: true), .insecureControl, "only the local control is exempt")
        XCTAssertEqual(error(other.replacingOccurrences(of: "taildef456.ts.net", with: "ts.net")), .insecureControl, "the apex itself")
        XCTAssertEqual(error(other.replacingOccurrences(of: "echo-board.taildef456.ts.net", with: "echo-board.TS.NET.")), .insecureControl, "as normalized")
        let port = connectorLink.replacingOccurrences(of: "controlplane.tailscale.com", with: "controlplane.tailscale.com%3A8443")
        XCTAssertEqual(error(port), .insecureControl, "another port of Tailscale's name isn't its server")
        XCTAssertNoThrow(try parse(connectorLink))
        XCTAssertNoThrow(try parse(connectorLink.replacingOccurrences(of: "controlplane", with: "login")))
        XCTAssertNoThrow(try parse(other.replacingOccurrences(of: "taildef456.ts.net", with: "home.example.net")), "an owner's own domain")
        XCTAssertNoThrow(try parse(other.replacingOccurrences(of: "taildef456.ts.net", with: "notts.net")))
    }

    func testReadsTheUniversalLink() throws {
        let link = try parse(connectorLink)
        XCTAssertEqual(try parse(universalLink), link)
        for variant in ["https://Ovenlight.APP/join#", "https://ovenlight.app/join.html#", "https://ovenlight.app/join/#",
                        "https://open.ovenlight.app/join#"] {
            let text = universalLink.replacingOccurrences(of: "https://ovenlight.app/join#", with: variant)
            XCTAssertEqual(try parse(text), link, variant)
        }
        XCTAssertTrue(InviteLink.isInvite(URL(string: universalLink)!) && InviteLink.isInvite(URL(string: connectorLink)!))
    }

    func testRefusesUniversalLinksFromElsewhere() {
        let fields = String(universalLink.split(separator: "#", maxSplits: 1)[1])
        for text in ["https://evil.example/join#", "https://ovenlight.app.evil.example/join#",
                     "https://www.ovenlight.app/join#", "https://open.ovenlight.app.evil.example/join#", "http://ovenlight.app/join#", "https://ovenlight.app:8443/join#",
                     "https://ovenlight.app/ovenlight/join#", "https://ovenlight.app/joined#",
                     "https://ovenlight.app/privacy#"] {
            XCTAssertEqual(error(text + fields), .notAnInvite, text)
        }
        XCTAssertEqual(error("https://ovenlight.app/join"), .notAnInvite, "the page itself, without an invite")
        XCTAssertEqual(error("https://ovenlight.app/join?" + fields), .notAnInvite, "fields the server would see")
        XCTAssertFalse(InviteLink.isInvite(URL(string: "https://ovenlight.app/privacy")!))
    }

    func testFindsTheLinkInsideAMessage() throws {
        let message = "Riley shared Echo Board with you in Ovenlight. Install Ovenlight on your iPhone, then open this link there: \(connectorLink)\n"
        XCTAssertEqual(try InviteLink.parse(text: message, allowLocalHTTP: false).invite, "3f9a1c2b7e")
        let universal = "Riley shared Echo Board with you in Ovenlight. Open this link on your iPhone: \(universalLink)\n"
        XCTAssertEqual(try InviteLink.parse(text: universal, allowLocalHTTP: false).invite, "3f9a1c2b7e")
        let openHost = universal.replacingOccurrences(of: "https://ovenlight.app/join#", with: "https://open.ovenlight.app/join#")
        XCTAssertEqual(try InviteLink.parse(text: openHost, allowLocalHTTP: false).invite, "3f9a1c2b7e")
        XCTAssertThrowsError(try InviteLink.parse(text: "no link here", allowLocalHTTP: false))
    }

    /// A sentence's punctuation after the link isn't read as part of its version.
    func testALinkEndingASentenceKeepsItsVersion() throws {
        for end in [".", ",", ";", ":", "!", "?", ")", "]", "}", ").", "!)"] {
            XCTAssertEqual(try InviteLink.parse(text: "Open this link (\(connectorLink)\(end) on your iPhone", allowLocalHTTP: false).invite,
                           "3f9a1c2b7e", end)
            XCTAssertEqual(try InviteLink.parse(text: "Open \(universalLink)\(end)", allowLocalHTTP: false).invite, "3f9a1c2b7e", end)
            let trial = try InviteLink.parse(text: "Open \(trialLink)\(end)", allowLocalHTTP: false)
            XCTAssertEqual(trial.invite, "3f9a1c2b7e", end)
            XCTAssertTrue(trial.isTrial, end)
        }
    }

    /// A trial server's invite carries `trial=1`, as the pool and the connector write it. Only
    /// that marks one, and the rest of the link reads as without it.
    func testOnlyTrialOneMarksATrial() throws {
        let trial = try parse(trialLink)
        XCTAssertTrue(trial.isTrial)
        var plain = trial
        plain.trial = nil
        XCTAssertEqual(plain, try parse(connectorLink), "every other field as without the mark")
        XCTAssertTrue(try parse(trialLink.replacingOccurrences(of: "ovenlight://join?", with: "https://ovenlight.app/join#")).isTrial)
        for value in ["0", "yes", "", "true", "11"] {
            XCTAssertFalse(try parse(trialLink.replacingOccurrences(of: "trial=1", with: "trial=\(value)")).isTrial, value)
        }
        XCTAssertFalse(try parse(connectorLink).isTrial, "no mark")
        XCTAssertFalse(try parse(groupLink).isTrial)
    }

    func testChecksVersionControlAndRequiredFields() {
        XCTAssertEqual(error("ovenlight://open?app=Coach"), .notAnInvite)
        XCTAssertEqual(error("https://example.com/join?v=1"), .notAnInvite)
        XCTAssertEqual(error(connectorLink.replacingOccurrences(of: "&v=1", with: "&v=2")), .unsupportedVersion)
        XCTAssertEqual(error(connectorLink.replacingOccurrences(of: "https%3A%2F%2F", with: "http%3A%2F%2F")), .insecureControl)
        for field in ["key", "app", "invite", "host", "control"] {
            let without = connectorLink.replacingOccurrences(of: #"(^|[?&])\#(field)=[^&]*"#, with: "$1", options: .regularExpression)
            XCTAssertNotNil(error(without), "missing \(field)")
        }
        XCTAssertEqual(error(connectorLink.replacingOccurrences(of: "key=tskey-auth-kX1abc-DEF%2Bghi", with: "key=")),
                       .missingField("key"))
    }

    /// The connector writes v last, so a link cut off at the end loses it first: that reads
    /// as incomplete, not as needing a newer Ovenlight.
    func testAnInviteMissingItsVersionIsIncomplete() {
        XCTAssertEqual(error(String(connectorLink.dropLast("&v=1".count))), .missingField("v"))
        XCTAssertEqual(error(String(universalLink.dropLast("=1".count))), .missingField("v"))
        XCTAssertEqual(InviteLink.ParseError.missingField("v").message, "This link is incomplete. Ask for it again and copy the whole link.")
    }

    func testRefusesHostsThatArentNames() {
        for host in ["10.0.0.1", "0x7f.0.0.1", "0xa9.0xfe.0.1", "echo", "echo.ts.net%2Fpath", "echo.ts.net%3A8443", "-echo.ts.net",
                     "ec%20ho.ts.net"] {
            XCTAssertEqual(error(connectorLink.replacingOccurrences(of: "echo-board.taildef456.ts.net", with: host)),
                           .invalidField("host"), host)
        }
        XCTAssertEqual(error(connectorLink.replacingOccurrences(of: "app=echo-board", with: "app=..%2Fetc")), .invalidField("app"))
    }

    /// A tailnet with Tailnet Lock hands out the auth key wrapped with its signature, about
    /// 335 characters: a real-length key and the --TL part.
    func testAnInviteKeyCanBeAsLongAsATailnetLockWrappedKey() throws {
        let alphabet = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789")
        let key = "tskey-auth-kX1abcD3CNTRL-" + String((0..<32).map { alphabet[$0 % alphabet.count] })
            + "--TL" + String((0..<274).map { alphabet[($0 * 7) % alphabet.count] })
        XCTAssertEqual(key.count, 335)
        let link = connectorLink.replacingOccurrences(of: "key=tskey-auth-kX1abc-DEF%2Bghi", with: "key=\(key)")
        XCTAssertEqual(try parse(link).key, key)
        let tooLong = connectorLink.replacingOccurrences(of: "key=tskey-auth-kX1abc-DEF%2Bghi",
                                                         with: "key=" + String(repeating: "k", count: 1025))
        XCTAssertEqual(error(tooLong), .invalidField("key"))
    }

    func testAnInviteHostCantBeALocalhostName() {
        for host in ["echo.localhost", "app.echo.localhost", "ECHO.LOCALHOST"] {
            XCTAssertEqual(error(connectorLink.replacingOccurrences(of: "echo-board.taildef456.ts.net", with: host)),
                           .invalidField("host"), host)
        }
        XCTAssertTrue(InviteLink.isDNSName("localhost.tailabc123.ts.net"), "only a name that ends in localhost is loopback")
    }

    func testLocalHTTPControlOnlyForDevelopmentOnThisMachine() throws {
        let home = connectorLink.replacingOccurrences(of: "echo-board.taildef456.ts.net", with: "echo-board.home.example.net")
        let local = home.replacingOccurrences(of: "https%3A%2F%2Fcontrolplane.tailscale.com", with: "http%3A%2F%2F127.0.0.1%3A18092")
        XCTAssertEqual(error(local), .insecureControl)
        XCTAssertEqual(try parse(local, local: true).control.port, 18092)
        let remote = home.replacingOccurrences(of: "https%3A%2F%2Fcontrolplane.tailscale.com", with: "http%3A%2F%2Fevil.example")
        XCTAssertEqual(error(remote, local: true), .insecureControl)
        let tailnet = connectorLink.replacingOccurrences(of: "https%3A%2F%2Fcontrolplane.tailscale.com", with: "http%3A%2F%2F127.0.0.1%3A18092")
        XCTAssertEqual(error(tailnet), .insecureControl, "a local control server names ts.net only in development")
        XCTAssertEqual(try parse(tailnet, local: true).networkDomain, "taildef456.ts.net")
    }

    func testLabelsAreCleanedAndBounded() throws {
        let long = String(repeating: "x", count: 100)
        let link = try parse(connectorLink.replacingOccurrences(of: "owner=Riley", with: "owner=%0ARi%07ley+")
            .replacingOccurrences(of: "to=Sam+Lee", with: "to=\(long)")
            .replacingOccurrences(of: "name=Echo+Board", with: "name="))
        XCTAssertEqual(link.owner, "Riley")
        XCTAssertEqual(link.to.count, InviteLink.maxLabel)
        XCTAssertEqual(link.name, "echo-board", "the slug stands in for a missing name")
    }

    func testLabelsKeepTheJoinersEmojiAndScriptsNeed() throws {
        let family = "\u{1F468}\u{200D}\u{1F469}\u{200D}\u{1F467} Family"
        XCTAssertEqual(InviteLink.label(family), family)
        XCTAssertEqual(InviteLink.label("می\u{200C}خواهم"), "می\u{200C}خواهم", "Persian keeps its zero-width non-joiner")
        let england = "\u{1F3F4}\u{E0067}\u{E0062}\u{E0065}\u{E006E}\u{E0067}\u{E007F} Club"
        XCTAssertEqual(InviteLink.label(england), england)
        XCTAssertEqual(InviteLink.label("Bank\u{202E}nigoL\u{202C} \u{2066}Pay\u{2069}\u{200F}\u{200B}\u{FEFF}"), "BanknigoL Pay",
                       "bidi controls and invisible characters go")
        XCTAssertEqual(InviteLink.label(String(repeating: family, count: 30))?.count, InviteLink.maxLabel, "counted as people see them")
        let marked = InviteLink.label("G" + String(repeating: "\u{301}", count: 100_000) + "arden")
        XCTAssertEqual(marked?.unicodeScalars.count, 16, "a character's marks are read only so far")
        XCTAssertEqual(InviteLink.label("G" + String(repeating: "\u{301}", count: 1_000) + "arden"),
                       "G" + String(repeating: "\u{301}", count: 15), "each character keeps 16 scalars, and one cut ends the label")
        let joined = "\u{1F44D}" + String(repeating: "\u{301}", count: 14) + "\u{200D}\u{1F44D}"
        let cut = try XCTUnwrap(InviteLink.label(joined + String(repeating: "\u{1F44D}", count: 10)))
        XCTAssertTrue(cut.allSatisfy { $0.unicodeScalars.count <= 16 }, "a cut character ending in a joiner took in the next")
    }

    /// A name a link, a claim or a connector gives must show: one that reads as nothing
    /// stands in as if missing, as `guestName` refuses it.
    func testALabelWithNoVisibleCharacterIsMissing() throws {
        for invisible in ["\u{3164}", "\u{2800}", "\u{115F}", "\u{FE0F}", "\u{200D}", "\u{E0067}\u{E007F}", "\u{200B} \u{3164}"] {
            XCTAssertNil(InviteLink.label(invisible), "no visible character: \(invisible.unicodeScalars.map { String($0.value, radix: 16) })")
        }
        let link = try parse(connectorLink.replacingOccurrences(of: "owner=Riley", with: "owner=%E3%85%A4")
            .replacingOccurrences(of: "name=Echo+Board", with: "name=%E2%A0%80"))
        XCTAssertEqual(link.owner, "Someone")
        XCTAssertEqual(link.name, "echo-board")
    }

    /// A line or paragraph separator would break a name across lines, so it reads as a space.
    func testAnInviteLabelTurnsLineAndParagraphSeparatorsIntoSpaces() {
        XCTAssertEqual(InviteLink.label("Sam\u{2028}Lee"), "Sam Lee")
        XCTAssertEqual(InviteLink.label("Book\u{2029}Club"), "Book Club")
        XCTAssertEqual(InviteLink.label("\u{2028}Sam\u{2029}Lee\u{2029}"), "Sam Lee", "trimmed at the ends")
    }

    func testControlServerAndNetwork() throws {
        let link = try parse(connectorLink)
        XCTAssertTrue(link.usesTailscaleControl)
        let other = try parse(connectorLink.replacingOccurrences(of: "controlplane.tailscale.com", with: "hs.example.com")
            .replacingOccurrences(of: "taildef456.ts.net", with: "home.example.net"))
        XCTAssertFalse(other.usesTailscaleControl)

        XCTAssertTrue(link.isNetwork("Taildef456.ts.net."))
        XCTAssertFalse(link.isNetwork("tail0000.ts.net"), "the key led to another network")
        XCTAssertFalse(link.isNetwork(""))
        XCTAssertFalse(link.isNetwork(nil))
    }

    func testAJoinLeavesOnlyANetworkItJustJoinedAndProvablyWrong() throws {
        let link = try parse(connectorLink)
        XCTAssertEqual(Claim.landing(of: link, suffix: "taildef456.ts.net", registeredNow: true), .inNetwork)
        XCTAssertEqual(Claim.landing(of: link, suffix: "tail0000.ts.net", registeredNow: true), .elsewhere(leave: true))
        XCTAssertEqual(Claim.landing(of: link, suffix: "tail0000.ts.net", registeredNow: false), .elsewhere(leave: false),
                       "a node that joined before keeps its login and the owner's other apps")
        for registered in [true, false] {
            XCTAssertEqual(Claim.landing(of: link, suffix: nil, registeredNow: registered), .unknown, "a node that couldn't say retries")
            XCTAssertEqual(Claim.landing(of: link, suffix: "", registeredNow: registered), .unknown)
        }
    }

    func testReadsAGroupLinkInBothForms() throws {
        let link = try parse(groupLink)
        XCTAssertTrue(link.isGroup)
        XCTAssertEqual(link.to, "", "a group invite is for no one in particular")
        XCTAssertEqual(link.invite, "3f9a1c2b7e")
        XCTAssertEqual(try parse(groupLink.replacingOccurrences(of: "ovenlight://join?", with: "https://ovenlight.app/join#")), link)
        XCTAssertFalse(try parse(connectorLink).isGroup)
    }

    /// The connector writes no starter for a group invite, so a sign someone added to a group
    /// link is dropped and no starter opens for it.
    func testAGroupLinkCarriesNoSign() throws {
        let sign = "&sign=tvnueX3C7jpU8KK3qvBfQ666-HH8gQTTXRYK_-rs_jE"
        XCTAssertNil(try parse(groupLink.replacingOccurrences(of: "&group=1", with: sign + "&group=1")).sign)
        XCTAssertEqual(try parse(connectorLink.replacingOccurrences(of: "&to=", with: sign + "&to=")).sign,
                       "tvnueX3C7jpU8KK3qvBfQ666-HH8gQTTXRYK_-rs_jE", "a personal link keeps it")
    }

    func testVersion2IsReadOnlyAsAGroup() {
        XCTAssertEqual(error(groupLink.replacingOccurrences(of: "group=1&", with: "")), .unsupportedVersion)
        XCTAssertEqual(error(groupLink.replacingOccurrences(of: "group=1", with: "group=0")), .unsupportedVersion)
        XCTAssertEqual(error(groupLink.replacingOccurrences(of: "v=2", with: "v=3")), .unsupportedVersion)
        XCTAssertFalse((try? parse(connectorLink.replacingOccurrences(of: "&v=1", with: "&group=1&v=1")))?.isGroup ?? true,
                       "version 1 is never a group")
    }

    /// A typed name passes only as the connector takes it, so Join, Create and Move stay
    /// off for one it would refuse after Face ID.
    func testATypedNameIsOneTheConnectorTakes() {
        XCTAssertEqual(InviteLink.guestName("  Annie B \n"), "Annie B")
        XCTAssertNil(InviteLink.guestName(" \n "))
        for invisible in ["\u{3164}", "\u{200B}", "\u{2060}\u{2060}", "\u{FE0F}\u{00A0}", "\u{2800}\u{2800}"] {
            XCTAssertNil(InviteLink.guestName(invisible), "no visible character: \(invisible.unicodeScalars.map { String($0.value, radix: 16) })")
        }
        XCTAssertNil(InviteLink.guestName("An\u{7}nie"), "a control character")
        XCTAssertNil(InviteLink.guestName("Annie =?utf-8?b?Qm9i?="), "read by apps as an encoded name")
        XCTAssertNil(InviteLink.guestName(" -Sam"), "read by commands as an option")
        XCTAssertEqual(InviteLink.guestName("Sam-Lee"), "Sam-Lee")
        for bidi in [0x061C, 0x200E, 0x200F, 0x202A, 0x202E, 0x2066, 0x2069, 0x2028, 0x2029] {
            XCTAssertNil(InviteLink.guestName("Ann\(Character(Unicode.Scalar(bidi)!))ie"), String(bidi, radix: 16))
        }
        let family = "\u{1F468}\u{200D}\u{1F469}\u{200D}\u{1F467}"
        XCTAssertEqual(InviteLink.guestName(String(repeating: family, count: 12) + "Kim")?.unicodeScalars.count, 63,
                       "emoji joiners stay, and count as the connector counts")
        let four = family + "\u{200D}\u{1F466}"
        XCTAssertNil(InviteLink.guestName(String(repeating: four, count: 7) + String(repeating: "a", count: 20)),
                     "27 characters, but 69 scalars")
    }

    /// Join, Create and Move say why they wait for a name the connector refuses, and say
    /// nothing while none is typed or for one it takes.
    func testARefusedNameSaysWhy() {
        for refused in [String(repeating: "a", count: 65), "An\u{7}nie", "\u{200B}", "Annie =?utf-8?b?Qm9i?="] {
            XCTAssertEqual(ConnectionCopy.nameProblem(refused), ConnectionCopy.nameRefused, refused)
        }
        XCTAssertEqual(ConnectionCopy.nameProblem(" -Sam"), "Try a name that doesn’t start with “-”.")
        for taken in ["", " \n ", "Annie B", "Sam-Lee", String(repeating: "a", count: 64)] {
            XCTAssertNil(ConnectionCopy.nameProblem(taken), taken)
        }
    }

    func testParseErrorsHaveNeutralMessages() {
        let errors: [InviteLink.ParseError] = [.notAnInvite, .unsupportedVersion, .insecureControl, .missingField("key"), .invalidField("host")]
        for message in errors.map(\.message) { CopyRules.assertNeutral(message) }
    }

    /// The link the guest pasted is their key, and Copy Invite left it on the general
    /// pasteboard, where Universal Clipboard shares it and nothing expires it: taking it clears
    /// it. Something copied since stays.
    func testPastingTheInviteClearsItFromThePasteboard() {
        let pasteboard = UIPasteboard(name: UIPasteboard.Name("InviteLinkTests.\(UUID().uuidString)"), create: true)!
        defer { UIPasteboard.remove(withName: pasteboard.name) }
        let link = "https://ovenlight.app/join#key"
        var paste = InvitePasteboard()
        pasteboard.string = link
        paste.pasted(link, on: pasteboard)
        paste.taken(link, from: pasteboard)
        XCTAssertNil(pasteboard.string)
        XCTAssertFalse(pasteboard.hasStrings)
        pasteboard.string = link
        paste.pasted(link, on: pasteboard)
        pasteboard.string = "Dinner at 7"
        paste.taken(link, from: pasteboard)
        XCTAssertEqual(pasteboard.string, "Dinner at 7")
    }

    /// An invite from the Paste button leaves the pasteboard once it parses, judged by the
    /// change count alone. Any other way in leaves the pasteboard alone: the field can't tell a
    /// paste from a drop or dictation without reading the pasteboard, which asks the person.
    /// So does a paste that was changed since. (Android reads its clipboard to compare.)
    func testEveryWayInClearsAPastedInvite() {
        let pasteboard = UIPasteboard(name: UIPasteboard.Name("InviteLinkTests.\(UUID().uuidString)"), create: true)!
        defer { UIPasteboard.remove(withName: pasteboard.name) }
        let link = connectorLink
        var paste = InvitePasteboard()
        func holds(_ text: String) { pasteboard.string = text; paste = InvitePasteboard() }

        // The Paste button.
        holds(link)
        paste.pasted(link, on: pasteboard)
        paste.taken(link, from: pasteboard)
        XCTAssertNil(pasteboard.string, "Paste button")
        // Entered in the field, typed, dropped or pasted there, or scanned, with the link still
        // on the pasteboard from Copy Invite.
        holds(link)
        paste.taken(link, from: pasteboard)
        XCTAssertEqual(pasteboard.string, link, "entered or scanned")
        // Pasted, then copied over, or edited before it was used.
        holds(link)
        paste.pasted(link, on: pasteboard)
        pasteboard.string = "Dinner at 7"
        paste.taken(link, from: pasteboard)
        XCTAssertEqual(pasteboard.string, "Dinner at 7", "copied since")
        holds(link)
        paste.pasted(link, on: pasteboard)
        paste.taken(link + "&x=1", from: pasteboard)
        XCTAssertEqual(pasteboard.string, link, "not the text that was pasted")
        // Once only: a second use of the same text finds nothing noted.
        holds(link)
        paste.pasted(link, on: pasteboard)
        paste.taken(link, from: pasteboard)
        pasteboard.string = link
        paste.taken(link, from: pasteboard)
        XCTAssertEqual(pasteboard.string, link, "one paste, one clear")
    }
}

@MainActor
final class MembershipTests: XCTestCase {
    private func invite(_ host: String = "echo-board.taildef456.ts.net", id: String = "inv1",
                        control: String = "https://controlplane.tailscale.com") -> InviteLink {
        InviteLink(control: URL(string: control)!, key: "tskey-\(id)", owner: "Riley", app: "echo-board", invite: id,
                   host: host, name: "Echo Board", to: "Sam")
    }

    func testPersistsAndReloads() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        var membership = Membership(invite: invite())
        membership.pendingClaims = [PendingClaim(invite: invite())]
        let store = MembershipStore(directory: dir)
        store.upsert(membership)
        store.update(membership.id) { $0.joined = true }

        let reopened = MembershipStore(directory: dir)
        XCTAssertEqual(reopened.memberships.count, 1)
        XCTAssertNotNil(reopened[membership.id]?.hostName)
        XCTAssertNotEqual(Membership(invite: invite()).hostName, membership.hostName, "each membership its own name")
        XCTAssertEqual(reopened[membership.id]?.joined, true)
        XCTAssertEqual(reopened[membership.id]?.pendingClaims.first?.invite.key, "tskey-inv1")
        let saved = try XCTUnwrap(reopened[membership.id])
        XCTAssertTrue(saved.matches(invite("notes.taildef456.ts.net", id: "inv2")), "another app of the same owner reuses the node")
        XCTAssertFalse(saved.matches(invite("echo.tail0000.ts.net")), "another network")
        XCTAssertFalse(saved.matches(invite(control: "https://headscale.example.com")), "another control server")
        reopened.delete(membership.id)
        XCTAssertEqual(MembershipStore(directory: dir).memberships, [])
    }

    /// tsnet uses a node's auth key only while its state holds no login, so only then does a
    /// start register with the invite's key. A state that can't be read may hold one.
    func testOnlyAStateWithNoLoginRegistersWithTheKey() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let file = dir.appendingPathComponent("tailscaled.state")
        XCTAssertTrue(NodeManager.hasNoLogin(in: dir), "no state yet")
        try Data(#"{"_machinekey":"AA=="}"#.utf8).write(to: file)
        XCTAssertTrue(NodeManager.hasNoLogin(in: dir), "started, never logged in")
        try Data(#"{"_machinekey":"AA==","_current-profile":"AA==","_profiles":"AA==","profile-1a2b":"AA=="}"#.utf8).write(to: file)
        XCTAssertFalse(NodeManager.hasNoLogin(in: dir), "logged in")
        try Data("not json".utf8).write(to: file)
        XCTAssertFalse(NodeManager.hasNoLogin(in: dir), "unreadable")
    }

    /// A node started only to log out takes no traffic: it doesn't poll, so no look or hook runs for
    /// a device that is leaving.
    @MainActor
    func testTheNodeStartedOnlyToLogOutDoesntPoll() async throws {
        let id = "log-out-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        try Data(#"{"profile-1a2b":"AA=="}"#.utf8).write(to: directory.appendingPathComponent("tailscaled.state"))
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "log-out-test") }
        var polling: Bool?
        node.sendLogout = { [weak node] _ in polling = node?.pollTask != nil }
        await node.logOutAndForget()
        XCTAssertEqual(polling, false, "the logout was sent by a node that was started")
        XCTAssertFalse(node.isRunning)
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path), "its state goes")
    }

    /// A restart that comes in while the node logs out and forgets, as a foreground check's on a
    /// dead loopback, starts no node over the state being deleted. A caller can start it after.
    @MainActor
    func testARestartDuringTheLogoutStartsNoNode() async throws {
        let id = "log-out-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        try Data(#"{"profile-1a2b":"AA=="}"#.utf8).write(to: directory.appendingPathComponent("tailscaled.state"))
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "log-out-test") }
        node.sendLogout = { [weak node] _ in await node?.restart() }
        await node.logOutAndForget()
        XCTAssertFalse(node.isRunning, "a restart during the logout started a node")
        XCTAssertFalse(node.forgetting, "a caller can start it again")
    }

    /// A restart while the node starts only to log out leaves it to send the logout, so the
    /// device doesn't stay listed on the network.
    @MainActor
    func testARestartDuringTheLogoutsOwnStartStillLogsOut() async throws {
        let id = "log-out-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        try Data(#"{"profile-1a2b":"AA=="}"#.utf8).write(to: directory.appendingPathComponent("tailscaled.state"))
        var restart: (() -> Void)?
        let node = MembershipNode(id: id) {
            // Read as the logout's start begins: the restart comes in while it opens the node.
            restart?()
            restart = nil
            return .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "log-out-test")
        }
        var restarted: Task<Void, Never>?
        restart = { restarted = Task { await node.restart() } }
        var sent = false
        node.sendLogout = { _ in sent = true }
        await node.logOutAndForget()
        await restarted?.value
        XCTAssertTrue(sent, "the logout went")
        XCTAssertFalse(node.isRunning)
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path), "its state goes")
    }

    /// A node whose loopback died while Ovenlight was suspended, as during a Sign Out's wait at
    /// the Home Screen, starts again for its logout, so the device doesn't stay listed.
    @MainActor
    func testASignOutsLogoutGoesThroughAFreshNodeWhenTheOldOneIsGone() async throws {
        let id = "log-out-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        try Data(#"{"profile-1a2b":"AA=="}"#.utf8).write(to: directory.appendingPathComponent("tailscaled.state"))
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "log-out-test") }
        await node.start()
        XCTAssertTrue(node.isRunning)
        var asked: [URL] = [], sent: URL?
        node.askLoopback = { request in
            if let url = request.url { asked.append(url) }
            return false
        }
        node.sendLogout = { sent = $0.url }
        await node.logOutAndForget()
        let dead = try XCTUnwrap(asked.first, "the loopback wasn't checked"), logout = try XCTUnwrap(sent, "no logout went")
        XCTAssertNotEqual(logout.port, dead.port, "the logout went to the dead loopback")
        XCTAssertFalse(node.isRunning)
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path), "its state goes")
    }

    /// Two logouts of one node at once log it out once, and leave it free to start after.
    @MainActor
    func testOverlappingLogoutsOfOneNodeLogItOutOnce() async throws {
        let id = "log-out-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        try Data(#"{"profile-1a2b":"AA=="}"#.utf8).write(to: directory.appendingPathComponent("tailscaled.state"))
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "log-out-test") }
        var logouts = 0
        node.sendLogout = { _ in logouts += 1 }
        let first = Task { await node.logOutAndForget() }
        let second = Task { await node.logOutAndForget() }
        await first.value
        await second.value
        XCTAssertEqual(logouts, 1)
        XCTAssertFalse(node.isRunning)
        XCTAssertFalse(node.forgetting, "a caller can start it again")
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path), "its state goes")
    }

    /// Waits for Up on a node that stays open share its one `up()`, which holds a thread
    /// until the node runs, refuses the key or closes.
    @MainActor
    func testWaitsForUpOnANodeThatStaysOpenShareOneUp() async throws {
        let id = "wedged-close-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "wedged-close-test") }
        var ups = 0
        node.bringUp = { ups += 1; try await $0.up() }
        await node.start()
        for _ in 0..<2 {
            guard case .failure(.network) = await node.waitUntilUp(timeout: .milliseconds(500)) else { return XCTFail("not a timeout") }
        }
        XCTAssertEqual(ups, 1)
        await node.stop()
    }

    /// A close that never returns holds up no caller and says so. No second node opens over the
    /// directory; the start asked meanwhile runs if the close ever ends.
    @MainActor
    func testAWedgedCloseBlocksNoCallerAndOpensNoSecondNode() async throws {
        let id = "wedged-close-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "wedged-close-test") }
        await node.start()
        XCTAssertTrue(node.isRunning)
        let released = FirstResult<Void>()
        node.closeNode = { await released.value; try await $0.close() }
        node.stepLimit = .milliseconds(100)

        let stopped = await returns { await node.stop() }
        XCTAssertTrue(stopped, "the stop holds up its caller only so long")
        let stuck = await returns { while !node.state.isStuck { try? await Task.sleep(for: .milliseconds(20)) } }
        XCTAssertTrue(stuck, "it says so")
        XCTAssertFalse(node.state.isOff, "Settings offers no Reconnect")
        XCTAssertFalse(node.state.endsSignIn, "the sign-in page stays")
        node.stepLimit = .seconds(30) // a restart that queued would hold its caller past the clock
        let restarted = await returns { await node.restart() }
        XCTAssertTrue(restarted && node.state.isStuck, "Try Again queues nothing")
        node.stepLimit = .milliseconds(100)
        let started = await returns { await node.start() }
        XCTAssertTrue(started, "the start holds up its caller only so long")
        XCTAssertFalse(node.isRunning, "a second node opened over the directory")

        released.offer(())
        node.stepLimit = .seconds(30)
        let ran = await returns { await node.start(within: .seconds(30)) }
        XCTAssertTrue(ran && node.isRunning, "the start waited for the close, then ran")
        XCTAssertFalse(node.state.isStuck)
        await node.stop()
    }

    /// Try Again's restart of a node no computer has answered, over a close that never returns:
    /// the node says it's stuck after the step limit, as Reconnect's restart does, and a tap after
    /// queues nothing over it. The restart's start runs if the close ever ends.
    @MainActor
    func testTryAgainOverAWedgedCloseSaysStuckAndQueuesNothing() async throws {
        let id = "wedged-close-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "wedged-close-test") }
        await node.start()
        XCTAssertTrue(node.isRunning)
        final class Closes: @unchecked Sendable { var count = 0 }
        let closes = Closes()
        let released = FirstResult<Void>()
        node.closeNode = { closes.count += 1; await released.value; try await $0.close() }
        node.stepLimit = .milliseconds(100)
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        defer { NetworkPath.shared.pretend(satisfied: satisfied) }
        let host = "recipes.wedged-close-test.ts.net"
        node.pretend(readyWith: URLSession(configuration: .ephemeral), heardNothing: true)
        node.restartIfUnheard(host)
        node.restartIfUnheard(host)
        let stuck = await returns { while !node.state.isStuck { try? await Task.sleep(for: .milliseconds(20)) } }
        XCTAssertTrue(stuck, "it doesn't say it's stuck")
        node.restartIfUnheard(host)
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertEqual(closes.count, 1, "a second restart piled onto the wedged close")
        XCTAssertTrue(node.state.isStuck)

        released.offer(())
        node.stepLimit = .seconds(30)
        let ran = await returns { while !node.isRunning || node.state.isStuck { try? await Task.sleep(for: .milliseconds(50)) } }
        XCTAssertTrue(ran, "the restart's start didn't run once the close ended")
        await node.stop()
    }

    /// Closing a node ends the wait for it with an error about its handle, which isn't the
    /// invite's failure: a join goes on to the next node.
    @MainActor
    func testAStopEndsAWaitForUpAsCanceled() async throws {
        let id = "wedged-close-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "wedged-close-test") }
        await node.start()
        var result: Result<Void, JoinError>?
        // The stop ends well inside the first of the wait's half-second looks at the generation.
        let waiting = Task { result = await node.waitUntilUp(timeout: .seconds(20)) }
        try await Task.sleep(for: .milliseconds(100))
        await node.stop()
        let ended = await returns { await waiting.value }
        XCTAssertTrue(ended, "closing the node ends the wait")
        guard case .failure(.canceled) = result else { return XCTFail("\(String(describing: result))") }
    }

    /// A wait begun between a stop's call and its step reads the stop's generation, on the node
    /// about to close: that's still a replacement.
    @MainActor
    func testAWaitBegunAsAStopRunsIsCanceledToo() async throws {
        let id = "wedged-close-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "wedged-close-test") }
        await node.start()
        var result: Result<Void, JoinError>?
        let stopping = Task { await node.stop() }
        let waiting = Task { result = await node.waitUntilUp(timeout: .seconds(2)) }
        await stopping.value
        let ended = await returns { await waiting.value }
        XCTAssertTrue(ended)
        guard case .failure(.canceled) = result else { return XCTFail("\(String(describing: result))") }
    }

    /// A signed-in owner's node can look ready and carry nothing, so Reconnect shows once it's up
    /// as well as at Off. A guest-only phone has no such section (`ownerEnabled`).
    func testReconnectShowsOffOrSignedInAndNeverOnTheWayIn() throws {
        let login = try XCTUnwrap(URL(string: "https://login.example"))
        let up: [NodeState] = [.connecting, .ready, .retrying(attempt: 1)]
        for state in up + [.idle, .failed("No network")] {
            XCTAssertTrue(state.offersReconnect(signedIn: true), "\(state)")
        }
        for state: NodeState in [.starting, .needsLogin(login), .awaitingApproval, .failed(ConnectionCopy.stuck)] {
            XCTAssertFalse(state.offersReconnect(signedIn: true), "\(state)")
        }
        for state in up {
            XCTAssertFalse(state.offersReconnect(signedIn: false), "\(state)")
        }
        for state: NodeState in [.idle, .failed("No network")] {
            XCTAssertTrue(state.offersReconnect(signedIn: false), "\(state)")
        }
    }

    /// People & Sharing's Not Connected card leaves no state bare: Sign In Again while the node
    /// asks for a sign-in, the Machines page while it waits for approval, progress while it's on
    /// its way, Try Again for a node that's off or failed, and for a stuck one only the words.
    /// On its way, it says Connecting with progress alone.
    func testTheNotConnectedCardsStep() throws {
        let login = try XCTUnwrap(URL(string: "https://login.example"))
        typealias Step = SharingList.NotConnectedStep
        let cases: [(NodeState, Step?)] = [
            (.needsLogin(login), .signIn(login)),
            (.awaitingApproval, .approve),
            (.starting, .connecting), (.connecting, .connecting), (.retrying(attempt: 1), .connecting),
            (.idle, .tryAgain), (.failed("No network"), .tryAgain), (.failed(ConnectionCopy.couldNotStart), .tryAgain),
            (.failed(ConnectionCopy.stuck), .stuck),
            (.ready, nil),
        ]
        for (state, step) in cases {
            XCTAssertEqual(SharingList.notConnectedStep(state), step, "\(state)")
        }
        XCTAssertEqual(Step.connecting.title, "Connecting…")
        XCTAssertFalse(Step.connecting.explains, "under Connecting… the no-network symbol and the disconnected line read as a failure")
        for step: Step in [.signIn(login), .approve, .tryAgain, .stuck] {
            XCTAssertEqual(step.title, "Not Connected", "\(step)")
            XCTAssertTrue(step.explains, "\(step)")
        }
    }

    /// While not connected a Sharing row keeps its app's people and drops whether it's online,
    /// which only the last read said.
    func testARowSaysOnlineOnlyWhileConnected() {
        let app = AdminApp(slug: "chores", name: "Chores", online: true, shareable: true, guests: 2)
        XCTAssertEqual(SharingAppRow.summary(app, connected: true), "Online · 2 people")
        XCTAssertEqual(SharingAppRow.summary(app, connected: false), "2 people")
        var off = app
        off.online = false
        off.guests = 1
        XCTAssertEqual(SharingAppRow.summary(off, connected: true), "\(ConnectionCopy.cantBeReached) · 1 person")
        XCTAssertEqual(SharingAppRow.summary(off, connected: false), "1 person")
        off.guests = 0
        XCTAssertEqual(SharingAppRow.summary(off, connected: false), "No one yet")
        off.shareable = false
        XCTAssertEqual(SharingAppRow.summary(off, connected: false), "Only you")
    }

    /// A second tap of Reconnect, with a restart still closing the node, adds nothing to it and
    /// waits for nothing.
    func testAReconnectTappedTwiceRestartsOnce() async throws {
        let id = "wedged-close-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "wedged-close-test") }
        await node.start()
        let released = FirstResult<Void>()
        var closes = 0
        node.closeNode = { closes += 1; await released.value; try await $0.close() }

        let first = Task { await node.restart() }
        let closing = await returns { while closes == 0 { try? await Task.sleep(for: .milliseconds(20)) } }
        XCTAssertTrue(closing)
        let second = await returns { await node.restart() }
        XCTAssertTrue(second, "the second tap waits for nothing")
        released.offer(())
        await first.value
        XCTAssertEqual(closes, 1, "the node replaced once")
        XCTAssertTrue(node.isRunning)
        await node.stop()
    }

    /// Stuck, a retry does nothing, so neither the pill nor the card over an app offers one, and
    /// the pill's message takes the lines it needs on a narrow phone.
    @MainActor
    func testTheStuckStateOffersNoRetryAndKeepsItsMessage() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        func labels(_ object: NSObject) -> [String] {
            var found = object.isAccessibilityElement ? [object.accessibilityLabel ?? ""] : []
            for element in object.accessibilityElements ?? [] { if let element = element as? NSObject { found += labels(element) } }
            for view in (object as? UIView)?.subviews ?? [] { found += labels(view) }
            return found
        }
        func shown(_ view: some View, waitingFor words: String) async throws -> String {
            let window = UIWindow(windowScene: scene)
            window.rootViewController = UIHostingController(rootView: view)
            window.makeKeyAndVisible()
            defer { window.isHidden = true }
            for _ in 0..<40 where !labels(window).joined().contains(words) { try await Task.sleep(for: .milliseconds(50)) }
            return labels(window).joined(separator: "|")
        }
        let stuck = ConnectionCopy.stuck

        let pill = try await shown(TailnetStatusPill(state: .failed(stuck)) {}, waitingFor: stuck)
        XCTAssertTrue(pill.contains(stuck), pill)
        XCTAssertFalse(pill.contains("Try Again"), pill)
        let narrow = UIHostingController(rootView: TailnetStatusPill(state: .failed(stuck)) {}).sizeThatFits(in: CGSize(width: 160, height: 1000))
        XCTAssertGreaterThan(narrow.height, 50, "the message is on one line, cut short")

        let card = try await shown(NodeActionOverlay(appName: "Notes", action: .failed(stuck), connect: {}, retry: {}, close: {}), waitingFor: stuck)
        XCTAssertTrue(card.contains(stuck), card)
        XCTAssertFalse(card.contains("Try Again"), card)
        let other = try await shown(NodeActionOverlay(appName: "Notes", action: .failed(ConnectionCopy.couldNotStart), connect: {}, retry: {}, close: {}), waitingFor: "Try Again")
        XCTAssertTrue(other.contains("Try Again"), other)
    }

    /// A failed start with a Try Again keeps its message at a narrow width, wrapped, as the
    /// stuck one does.
    @MainActor
    func testTheFailedPillWrapsItsMessageRatherThanDroppingIt() {
        let narrow = UIHostingController(rootView: TailnetStatusPill(state: .failed(ConnectionCopy.couldNotStart)) {})
            .sizeThatFits(in: CGSize(width: 160, height: 1000))
        XCTAssertGreaterThan(narrow.height, 50, "only Try Again shows, on one line")
    }

    /// A start past the usual limit keeps its caller as long as that caller said, as a join does,
    /// and leaves no word that it was stuck once it ends.
    @MainActor
    func testACallerWithItsOwnLimitWaitsOutASlowStep() async throws {
        let id = "wedged-close-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "wedged-close-test") }
        await node.start()
        let released = FirstResult<Void>()
        node.closeNode = { await released.value; try await $0.close() }
        node.stepLimit = .milliseconds(100)
        _ = await returns { await node.stop() }

        let start = Task { await node.start(within: .seconds(30)) }
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertFalse(node.isRunning)
        released.offer(())
        let ran = await returns { await start.value }
        XCTAssertTrue(ran && node.isRunning, "the caller waited on the start")
        XCTAssertFalse(node.state.isStuck)
        await node.stop()
    }

    /// Raced with a clock, so a call that never returns fails the test rather than hanging it.
    @MainActor
    private func returns(_ call: @escaping @MainActor () async -> Void) async -> Bool {
        let outcome = FirstResult<Bool>()
        Task { await call(); outcome.offer(true) }
        Task { try? await Task.sleep(for: .seconds(10)); outcome.offer(false) }
        return await outcome.value
    }

    /// A Sign Out over a close that never returns keeps the state until the close ends, so its mark
    /// makes the next launch log out and delete. It never deletes under a node still open.
    @MainActor
    func testALogoutWaitsForAWedgedCloseToDeleteTheState() async throws {
        let id = "wedged-close-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "wedged-close-test") }
        await node.start()
        let released = FirstResult<Void>()
        node.closeNode = { await released.value; try await $0.close() }
        node.stepLimit = .milliseconds(100)

        let forgetting = Task { await node.logOutAndForget() }
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertTrue(FileManager.default.fileExists(atPath: directory.path), "deleted under a node still open")
        released.offer(())
        let forgot = await returns { await forgetting.value }
        XCTAssertTrue(forgot)
        XCTAssertFalse(node.state.isStuck, "no word of it outlives the step")
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path), "its state goes once the close ends")
    }

    /// A Sign Out's one step, the logout and a close that takes longer than a step but within
    /// its own, never says it's stuck.
    @MainActor
    func testALogoutWhoseCloseTakesAStepIsntStuck() async throws {
        let id = "wedged-close-test-\(UUID().uuidString)"
        let directory = try NodeManager.makeStateDirectory(for: id)
        defer { try? FileManager.default.removeItem(at: directory) }
        let node = MembershipNode(id: id) { .init(controlURL: "http://127.0.0.1:9", authKey: nil, hostName: "wedged-close-test") }
        await node.start()
        node.stepLimit = .seconds(1)
        node.closeNode = { try await Task.sleep(for: .milliseconds(1500)); try await $0.close() }
        var stuck = false
        let watch = node.$state.sink { if $0.isStuck { stuck = true } }
        defer { watch.cancel() }
        await node.logOutAndForget()
        XCTAssertFalse(stuck, "the logout said it was stuck")
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path))
    }

    /// A step that ends as its watch's last sleep does (here holding the main actor past it)
    /// doesn't say it's stuck afterwards.
    @MainActor
    func testAStepEndingAsItsWatchWakesIsntStuck() async throws {
        var holds = true
        let node = MembershipNode(id: "late-watch-test-\(UUID().uuidString)") {
            if holds { holds = false; Thread.sleep(forTimeInterval: 0.6) }
            return nil
        }
        node.stepLimit = .milliseconds(100)
        await node.start()
        try await Task.sleep(for: .milliseconds(800))
        XCTAssertFalse(node.state.isStuck, "the start said it was stuck after it ended")
    }

    /// A Create that failed says why under the name until the name changes: then the footer is
    /// the name's again, with any namesake warning that says why Create waits. Editing back to
    /// the name doesn't bring the error back, and a group's failed Create says why on its own
    /// form only, whatever the name's edits.
    @MainActor
    func testAFailedCreatesErrorGoesWithTheNameItWasFor() async throws {
        let owner = NodeManager.shared.owner.state
        guard owner != .ready, !owner.isRetrying else { throw XCTSkip("Create would ask for Face ID") }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let app = AdminApp(slug: "notes", name: "Notes", url: "https://notes.t.ts.net/", online: true, shareable: true, guests: 0)
        let machine = OwnerSharing.Machine(adminHost: "notes.t.ts.net", apps: [app], guests: AdminGuestList(can: ["group"]))
        let host = UIHostingController(rootView: InviteComposer(machine: machine, app: app)
            .environmentObject(AppRegistry(directory: dir, session: { _ in nil }))
            .environmentObject(Router()))
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = host
        window.makeKeyAndVisible()
        defer { window.isHidden = true }
        func labels(_ object: NSObject) -> [String] {
            var found = object.isAccessibilityElement ? [object.accessibilityLabel ?? ""] : []
            for element in object.accessibilityElements ?? [] { if let element = element as? NSObject { found += labels(element) } }
            for view in (object as? UIView)?.subviews ?? [] { found += labels(view) }
            return found
        }
        func shows(_ words: String) async throws -> Bool {
            for _ in 0..<40 {
                if labels(window).contains(where: { $0.contains(words) }) { return true }
                try await Task.sleep(for: .milliseconds(50))
            }
            return false
        }
        func field(in view: UIView) -> UITextField? { view as? UITextField ?? view.subviews.lazy.compactMap(field).first }
        var name: UITextField?
        for _ in 0..<40 where name == nil {
            name = field(in: window)
            try await Task.sleep(for: .milliseconds(50))
        }
        let typed = try XCTUnwrap(name)
        typed.becomeFirstResponder()
        typed.insertText("Sam")
        // Return, which submits it.
        typed.insertText("\n")
        let failed = try await shows(ConnectionCopy.notConnected)
        XCTAssertTrue(failed, "the failed Create says why")
        typed.becomeFirstResponder()
        typed.insertText("my")
        let renamed = try await shows("Sammy sees this name")
        XCTAssertTrue(renamed, "the footer is the new name's")
        XCTAssertFalse(labels(window).contains { $0.contains(ConnectionCopy.notConnected) }, "the error went with the name it was for")
        typed.deleteBackward()
        typed.deleteBackward()
        let back = try await shows("Sam sees this name")
        XCTAssertTrue(back, "the footer is the name's")
        XCTAssertFalse(labels(window).contains { $0.contains(ConnectionCopy.notConnected) }, "editing back doesn't bring the error back")
        typed.resignFirstResponder()

        func find(_ label: String, in object: NSObject) -> NSObject? {
            if object.isAccessibilityElement, object.accessibilityLabel == label { return object }
            for element in object.accessibilityElements ?? [] {
                if let element = element as? NSObject, let found = find(label, in: element) { return found }
            }
            return ((object as? UIView)?.subviews ?? []).lazy.compactMap { find(label, in: $0) }.first
        }
        func fields(in view: UIView) -> [UITextField] { (view as? UITextField).map { [$0] } ?? view.subviews.flatMap(fields) }
        XCTAssertTrue(try XCTUnwrap(find(SharingCopy.inviteGroup, in: window)).accessibilityActivate())
        var group: UITextField?
        for _ in 0..<40 where group == nil {
            group = fields(in: window).first { $0 !== typed }
            try await Task.sleep(for: .milliseconds(50))
        }
        let label = try XCTUnwrap(group)
        label.becomeFirstResponder()
        label.insertText("Book club")
        label.insertText("\n")
        let groupFailed = try await shows(ConnectionCopy.notConnected)
        XCTAssertTrue(groupFailed, "the group's failed Create says why")
        label.resignFirstResponder()
        func navigation(_ controller: UIViewController) -> UINavigationController? {
            controller as? UINavigationController ?? controller.children.lazy.compactMap(navigation).first
        }
        try XCTUnwrap(navigation(host)).popViewController(animated: false)
        let main = try await shows("Sam sees this name")
        XCTAssertTrue(main, "back on the name's form")
        XCTAssertFalse(labels(window).contains { $0.contains(ConnectionCopy.notConnected) }, "the group's error stays on its form")
        typed.becomeFirstResponder()
        typed.insertText("my")
        typed.resignFirstResponder()
        XCTAssertTrue(try XCTUnwrap(find(SharingCopy.inviteGroup, in: window)).accessibilityActivate())
        let kept = try await shows(ConnectionCopy.notConnected)
        XCTAssertTrue(kept, "editing the name leaves the group's error")
    }

    /// The invite counts as sent when the share sheet says a way to send it was used, not when it
    /// opens: a sheet canceled leaves the link unsent, so closing still asks.
    func testAnInviteCountsAsSentOnlyWhenTheShareSheetCompletes() {
        var sent = 0
        let sheet = InviteResultView.shareSheet(for: "Join Chores", subject: "Chores in Ovenlight") { sent += 1 }
        let handler = sheet.completionWithItemsHandler
        XCTAssertNotNil(handler)
        handler?(nil, false, nil, nil)
        XCTAssertEqual(sent, 0, "canceled")
        handler?(.message, true, nil, nil)
        XCTAssertEqual(sent, 1)
    }

    func testJoinKeyOnlyUntilJoined() {
        var membership = Membership(invite: invite())
        XCTAssertNil(membership.joinKey)
        membership.pendingClaims = [PendingClaim(invite: invite())]
        XCTAssertEqual(membership.joinKey, "tskey-inv1")
        membership.joined = true
        XCTAssertNil(membership.joinKey, "a joined node restarts from its state, never the spent key")
    }

    func testSharedWebAppSurvivesSaving() throws {
        let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.tailabc123.ts.net/")!)
        XCTAssertFalse(app.isShared)
        var shared = app
        shared.membershipID = "m1"
        shared.sharedBy = "Riley"
        let again = try JSONDecoder().decode(WebApp.self, from: JSONEncoder().encode(shared))
        XCTAssertEqual(again.sharedBy, "Riley")
        XCTAssertTrue(again.isShared && again.hasConnector)
    }

    func testSharedAppsAreAddedOnceAndNeverMergedWithOwnApps() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let first = try XCTUnwrap(registry.addShared(name: "Echo Board", host: "Echo-Board.taildef456.ts.net.", slug: "echo-board",
                                                     membershipID: "m1", sharedBy: "Riley"))
        let again = try XCTUnwrap(registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board",
                                                     membershipID: "m1", sharedBy: "Riley"))
        XCTAssertEqual(first.id, again.id)
        XCTAssertEqual(first.startURL.absoluteString, "https://echo-board.taildef456.ts.net/")
        let found = DiscoveredApp(host: "echo-board.taildef456.ts.net", manifest: OvenlightManifest(name: "Mine", version: 1))
        await registry.mergeDiscovered([found])
        XCTAssertEqual(registry.apps.count, 1, "discovery neither adopts a shared app's tile nor adds one beside it")
        XCTAssertEqual(registry.apps.first { $0.isShared }?.name, "Echo Board")

        await registry.remove([first.id])
        await registry.mergeDiscovered([])
        XCTAssertEqual(registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board",
                                          membershipID: "m1", sharedBy: "Riley")?.name, "Echo Board",
                       "removing a shared app doesn't dismiss its host")
    }

    /// A shared app takes the name its connector's whoami gives it now, unless the guest
    /// renamed it; another owner's app doesn't.
    func testASharedAppTakesItsNewName() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let echo = try XCTUnwrap(registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board", membershipID: "m1", sharedBy: "Riley"))
        let notes = try XCTUnwrap(registry.addShared(name: "Notes", host: "notes.taildef456.ts.net", slug: "notes", membershipID: "m1", sharedBy: "Riley"))
        let other = try XCTUnwrap(registry.addShared(name: "Echo Board", host: "echo-board.tail0000.ts.net", slug: "echo-board", membershipID: "m2", sharedBy: "Kim"))
        registry.rename(notes.id, to: "My Notes")
        let whoami = try Data(contentsOf: URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("connector/testdata/wire/whoami-guest.json"))
        XCTAssertEqual(GuestProbe.said(whoami).appName, "Interview Coach")
        registry.takeSharedNames(["echo-board.taildef456.ts.net": "Echo Board 2", "notes.taildef456.ts.net": "Notes 2",
                                  "echo-board.tail0000.ts.net": "Echo Board 3"], in: "m1")
        func name(_ app: WebApp) -> String? { registry.apps.first { $0.id == app.id }?.name }
        XCTAssertEqual(name(echo), "Echo Board 2")
        XCTAssertEqual(name(notes), "My Notes", "the guest's own name stays")
        XCTAssertEqual(name(other), "Echo Board")
        XCTAssertEqual(AppRegistry(directory: dir, session: { _ in nil }).apps.map(\.name), ["Echo Board 2", "My Notes", "Echo Board"])
    }

    func testEachClaimGivesTheOwnersAppsTheirCurrentName() {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board", membershipID: "m1", sharedBy: "Riley")
        registry.addShared(name: "Notes", host: "notes.tail0000.ts.net", slug: "notes", membershipID: "m2", sharedBy: "Kim")
        registry.addShared(name: "Notes", host: "notes.taildef456.ts.net", slug: "notes", membershipID: "m1", sharedBy: "Riley Q")
        XCTAssertEqual(registry.apps.map(\.sharedBy), ["Riley Q", "Kim", "Riley Q"], "every app of that owner, no one else's")
        XCTAssertEqual(AppRegistry(directory: dir, session: { _ in nil }).apps.map(\.sharedBy), ["Riley Q", "Kim", "Riley Q"])
    }

    /// The app a starter copy added takes the claim's names in place of the link's when the
    /// claim lands.
    func testAClaimGivesTheStarterAppItsNames() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let starter = try XCTUnwrap(registry.addShared(name: "Linked", host: "echo-board.taildef456.ts.net", slug: "linked", membershipID: "m1",
                                                       sharedBy: "Riley", dataStoreID: UUID(), starterExpires: .now + 3600, starterInvite: "i0"))
        let claimed = try XCTUnwrap(registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board",
                                                       membershipID: "m1", sharedBy: "Riley Q"))
        XCTAssertEqual(claimed.id, starter.id)
        XCTAssertEqual([claimed.name, claimed.slug, claimed.sharedBy], ["Echo Board", "echo-board", "Riley Q"])
    }

    /// A starter app keeps what makes it one across a relaunch.
    func testAStarterAppIsSavedAsOne() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let starter = registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board",
                                         membershipID: "m1", sharedBy: "Riley", dataStoreID: UUID(),
                                         starterExpires: Date(timeIntervalSinceReferenceDate: 800_000_000), starterInvite: "i0")
        registry.addShared(name: "Notes", host: "notes.taildef456.ts.net", slug: "notes", membershipID: "m1", sharedBy: "Riley")

        let reloaded = AppRegistry(directory: dir, session: { _ in nil })
        XCTAssertEqual(reloaded.apps.map(\.isStarter), [true, false])
        XCTAssertEqual(reloaded.apps.first, starter)
        XCTAssertTrue(reloaded.readInFull)
    }

    /// The claim landing, for whichever of the host's invites, makes the starter app an app
    /// like any other.
    func testAClaimEndsTheStarter() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board", membershipID: "m1",
                           sharedBy: "Riley", dataStoreID: UUID(), starterExpires: .now + 3600, starterInvite: "i0")
        let claimed = try XCTUnwrap(registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board",
                                                       membershipID: "m1", sharedBy: "Riley"))
        XCTAssertFalse(claimed.isStarter)
        XCTAssertNil(claimed.starterInvite, "no longer the starter of the invite that opened it")
        let reloaded = AppRegistry(directory: dir, session: { _ in nil }).apps
        XCTAssertEqual(reloaded.map(\.isStarter), [false])
        XCTAssertEqual(reloaded.map(\.starterInvite), [nil])
    }

    /// One host belongs to one membership, since push keys, slots and mailbox copies go by
    /// host: another membership's link naming it adds nothing, claimed or as a starter.
    func testAHostAnotherMembershipHoldsIsNotAdded() {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board", membershipID: "m1", sharedBy: "Riley")
        XCTAssertNil(registry.addShared(name: "Echo Board", host: "Echo-Board.taildef456.ts.net.", slug: "echo-board",
                                        membershipID: "m2", sharedBy: "Kim"))
        XCTAssertNil(registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board", membershipID: "m2",
                                        sharedBy: "Kim", dataStoreID: UUID(), starterExpires: .now + 3600, starterInvite: "i0"))
        XCTAssertEqual(registry.apps.map(\.membershipID), ["m1"])
        XCTAssertEqual(registry.apps.map(\.sharedBy), ["Riley"], "nor renames the owner")
        XCTAssertTrue(registry.isShared("echo-board.taildef456.ts.net", outside: "m2"))
        XCTAssertTrue(registry.isShared("echo-board.taildef456.ts.net", outside: nil))
        XCTAssertFalse(registry.isShared("echo-board.taildef456.ts.net", outside: "m1"))
        XCTAssertNotNil(registry.addShared(name: "Notes", host: "notes.taildef456.ts.net", slug: "notes", membershipID: "m2", sharedBy: "Kim"))
    }

    /// An app whose list couldn't be saved isn't added, and a claim for a starter app that
    /// couldn't be saved ends the starter for good only once the same claim again is saved.
    func testAFailedRegistrySaveFailsTheAdd() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        func claim(_ name: String, _ host: String) -> WebApp? {
            registry.addShared(name: name, host: host, slug: name, membershipID: "m1", sharedBy: "Riley")
        }
        func saved() -> [WebApp] { AppRegistry(directory: dir, session: { _ in nil }).apps }
        registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board", membershipID: "m1",
                           sharedBy: "Riley", dataStoreID: UUID(), starterExpires: .now + 3600, starterInvite: "i0")
        try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: dir.path)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: dir.path) }
        XCTAssertNil(claim("Notes", "notes.taildef456.ts.net"))
        XCTAssertEqual(registry.apps.map(\.name), ["Echo Board"], "nothing added")
        XCTAssertNil(claim("Echo Board", "echo-board.taildef456.ts.net"))
        XCTAssertEqual(saved().map(\.isStarter), [true])
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: dir.path)
        XCTAssertNotNil(claim("Echo Board", "echo-board.taildef456.ts.net"), "the starter it ended in memory is saved")
        XCTAssertEqual(saved().map(\.isStarter), [false])
    }

    /// A guest's node goes once nothing else holds it, as when its membership is removed:
    /// what it's wired to call holds no reference to it.
    func testAGuestNodeGoesOnceNothingHoldsIt() {
        _ = GuestManager.shared
        weak var gone: MembershipNode?
        do {
            let node = MembershipNode(id: "wired-node-test-\(UUID().uuidString)") { nil }
            NodeManager.shared.configureGuest(node)
            gone = node
        }
        XCTAssertNil(gone, "its wiring keeps it")
    }
}

final class GuestCleanupTests: XCTestCase {
    private let echo = "echo-board.taildef456.ts.net"
    private let notes = "notes.taildef456.ts.net"

    private func membership(_ id: String, claiming hosts: [String] = [], joined: Bool = true) -> Membership {
        var m = Membership(id: id, invite: InviteLink(control: URL(string: "https://c.example")!, key: "k", owner: "Riley",
                                                      app: "a", invite: "i", host: echo, name: "Echo", to: "Sam"))
        m.joined = joined
        m.pendingClaims = hosts.enumerated().map { index, host in
            PendingClaim(invite: InviteLink(control: m.controlURL, key: "k\(index)", owner: "Riley", app: "a", invite: "i\(index)",
                                            host: host, name: "App", to: "Sam"))
        }
        return m
    }

    private func app(_ host: String, in membershipID: String?, slug: String? = nil) -> WebApp {
        var app = WebApp(name: host, startURL: URL(string: "https://\(host)/")!)
        app.membershipID = membershipID
        app.slug = slug
        return app
    }

    func testOrphansHaveNoAppsAndNoInviteWaiting() {
        let memberships = [membership("a"), membership("b", claiming: [notes]), membership("c")]
        let apps = [app(echo, in: "a"), app("coach.tailabc123.ts.net", in: nil)]
        XCTAssertEqual(GuestCleanup.orphans(memberships, apps: apps), ["c"])
    }

    func testRevokesOnlyClaimedAppsTheConnectorRefused() {
        let m = membership("a", claiming: [notes])
        let apps = [app(echo, in: "a"), app(notes, in: "a"), app("other.taildef456.ts.net", in: "a"), app(echo, in: "b")]
        let revoked = GuestCleanup.revokedApps(in: m, apps: apps, notInvited: [echo, notes])
        XCTAssertEqual(revoked.map(\.host), [echo], "not the app being claimed, not another membership's")
        XCTAssertEqual(GuestCleanup.revokedApps(in: m, apps: apps, notInvited: ["Echo-Board.taildef456.ts.net"]).count, 0,
                       "hosts arrive normalized from the probe")
    }

    func testWhoamiAndClaimAnswers() {
        func refusal(_ code: String, _ words: String = "refused") -> Data { Data(#"{"error":"\#(words)","code":"\#(code)"}"#.utf8) }
        XCTAssertEqual(GuestProbe.classify(status: 403, header: "unknown_caller", body: Data("Unknown caller.".utf8)), .reached)
        XCTAssertEqual(GuestProbe.classify(status: 200, body: Data(#"{"role":"guest"}"#.utf8)), .reached)
        XCTAssertEqual(GuestProbe.classify(status: 502, body: Data()), .reached, "any answer proves the path")

        let ok = Data(#"{"name":"Sam","userId":"guest:7","app":"echo-board","appName":"Echo Board","owner":"Riley"}"#.utf8)
        XCTAssertEqual(Claim.interpret(status: 200, body: ok),
                       .claimed(ClaimResponse(app: "echo-board", appName: "Echo Board", owner: "Riley", name: "Sam")))
        XCTAssertEqual(Claim.interpret(status: 403, header: "unknown_caller", body: Data("Unknown caller.".utf8)), .retry,
                       "the connector hasn't seen the device yet")
        XCTAssertEqual(Claim.interpret(status: 500, body: refusal("internal")), .retry)
        XCTAssertEqual(Claim.interpret(status: 500, body: Data()), .retry)
        XCTAssertEqual(Claim.interpret(status: 200, body: Data("<html>".utf8)), .retry)

        // Each refusal is named by its code, in the JSON or the header, whatever the words.
        XCTAssertEqual(Claim.interpret(status: 403, body: refusal("used_elsewhere")), .failed(.usedOnAnotherDevice))
        XCTAssertEqual(Claim.interpret(status: 403, body: refusal("other_person", "not invited: another guest")), .failed(.someoneElses))
        XCTAssertEqual(Claim.interpret(status: 403, body: refusal("not_invited")), .failed(.notInvited))
        XCTAssertEqual(Claim.interpret(status: 400, body: refusal("bad_request")), .failed(.notInvited))
        XCTAssertEqual(Claim.interpret(status: 404, header: "not_found", body: Data("404 page not found".utf8)), .failed(.notInvited))
        XCTAssertEqual(Claim.interpret(status: 403, body: refusal("rate_limited", "not invited")), .retry)
        XCTAssertEqual(Claim.interpret(status: 403, header: "used_elsewhere", body: Data("Refused.".utf8)), .failed(.usedOnAnotherDevice))
        XCTAssertEqual(GuestProbe.classify(status: 403, header: "not_invited", body: Data("Refused.".utf8)), .notInvited)
        XCTAssertEqual(GuestProbe.classify(status: 403, header: "owner_only", body: Data("You're not invited.".utf8)), .reached)

        // Without a code this version knows, nothing ends access or deletes anything,
        // whatever the words say: the answer is an unknown failure, tried again.
        for words in [refusal("from_the_future", "not invited"), Data(#"{"error":"not invited"}"#.utf8),
                      Data("You're not invited to this app.\n".utf8),
                      Data(#"{"error":"not invited: this device already belongs to another guest"}"#.utf8),
                      Data(#"{"error":"this invite was already used by another device"}"#.utf8)] {
            for status in [400, 403, 404] {
                XCTAssertEqual(Claim.interpret(status: status, body: words), .retry, "\(status) \(String(decoding: words, as: UTF8.self))")
                XCTAssertEqual(GuestProbe.classify(status: status, body: words), .reached)
            }
        }
        XCTAssertEqual(ConnectorError(header: nil, body: refusal("owner_only")), .ownerOnly)
        XCTAssertEqual(AdminAPI.errorMessage(refusal("owner_only", "for the owner only")), "for the owner only")

        let request = Claim.request(for: InviteLink(control: URL(string: "https://c.example")!, key: "tskey-1", owner: "R", app: "a",
                                                    invite: "i", host: echo, name: "E", to: ""), at: echo)
        XCTAssertEqual(request.url?.absoluteString, "https://\(echo)/__ovenlight/claim")
        XCTAssertEqual(request.httpMethod, "POST")
        XCTAssertEqual(try JSONDecoder().decode([String: String].self, from: request.httpBody!), ["key": "tskey-1"])
    }

    func testAGroupClaimSendsTheTypedName() throws {
        let invite = InviteLink(control: URL(string: "https://c.example")!, key: "tskey-1", owner: "R", app: "a", invite: "i",
                                host: echo, name: "E", to: "", group: true)
        let named = Claim.request(for: invite, at: echo, waited: 5400, name: "Annie")
        XCTAssertEqual(try JSONSerialization.jsonObject(with: XCTUnwrap(named.httpBody)) as? NSDictionary,
                       ["key": "tskey-1", "waited": 5400, "name": "Annie"])
        let unnamed = Claim.request(for: invite, at: echo)
        XCTAssertEqual(try JSONSerialization.jsonObject(with: XCTUnwrap(unnamed.httpBody)) as? NSDictionary, ["key": "tskey-1"])
    }

    /// Every group link asks a name, starting with the one this phone has with its owner:
    /// the connector uses it only for a phone with no person there. An invite's `to` names
    /// no one until its claim lands.
    func testAGroupLinkAlwaysAsksANameStartingWithTheOneThisPhoneHas() {
        var m = membership("m1")
        let group = InviteLink(control: m.controlURL, key: "k", owner: "Riley", app: "notes", invite: "g", host: notes, name: "Notes",
                               to: "", group: true)
        XCTAssertNil(Claim.knownName(for: group, in: [m]), "invited as Sam, not claimed yet")
        m.guestName = "Sam"
        XCTAssertEqual(Claim.knownName(for: group, in: [m]), "Sam")
        m.guestName = ""
        XCTAssertNil(Claim.knownName(for: group, in: [m]))
        XCTAssertNil(Claim.knownName(for: group, in: []), "a phone new to the owner's network")
        let named = Claim.request(for: group, at: notes, name: "Annie")
        XCTAssertEqual((try? JSONSerialization.jsonObject(with: named.httpBody ?? Data()) as? [String: Any])?["name"] as? String, "Annie")
    }

    /// An invite borrows a name when its owner has the name of someone whose apps the phone has,
    /// compared without case, while those apps come from another network.
    func testAnInviteBorrowsANameOnlyFromAnotherNetwork() {
        let riley = membership("m1")
        func invite(owner: String = "Riley", control: String = "https://c.example", host: String) -> InviteLink {
            InviteLink(control: URL(string: control)!, key: "k", owner: owner, app: "notes", invite: "n", host: host, name: "Notes", to: "Sam")
        }
        let elsewhere = "notes.tailevil99.ts.net"
        XCTAssertTrue(Claim.borrowsAName(invite(host: elsewhere), from: [("Riley", riley)]), "same name, another network")
        XCTAssertTrue(Claim.borrowsAName(invite(control: "https://other.example", host: notes), from: [("Riley", riley)]),
                      "same name, another control server")
        XCTAssertFalse(Claim.borrowsAName(invite(host: notes), from: [("Riley", riley)]), "a second invite from the same network")
        XCTAssertFalse(Claim.borrowsAName(invite(owner: "Jordan", host: elsewhere), from: [("Riley", riley)]), "another name")
        XCTAssertFalse(Claim.borrowsAName(invite(host: elsewhere), from: []), "no shares on the phone")
        let other = Membership(id: "m2", invite: invite(host: elsewhere))
        for host in [notes, elsewhere] {
            XCTAssertFalse(Claim.borrowsAName(invite(host: host), from: [("Riley", riley), ("Riley", other)]),
                           "two owners of the name on two networks, an invite from \(host)")
        }
        XCTAssertTrue(Claim.borrowsAName(invite(owner: "RILEY", host: elsewhere), from: [("riley", riley)]), "case doesn't count")
        XCTAssertTrue(Claim.borrowsAName(invite(owner: "Riley\u{200B}", host: elsewhere), from: [("Riley", riley)]),
                      "nor a character that doesn't show")
    }

    /// A node that joined but holds no app and waits on no other claim can't reach a group's
    /// app, so the group link registers it again with its own key, as its join starts.
    func testAGroupLinkRegistersAgainOnlyANodeWithNoAppAndNoOtherClaim() {
        var m = membership("m1")
        let group = InviteLink(control: m.controlURL, key: "kg", owner: "Riley", app: "notes", invite: "g", host: notes, name: "Notes",
                               to: "", group: true)
        m.pendingClaims = [PendingClaim(invite: group)]
        XCTAssertTrue(Claim.registersAgain("g", membership: m, apps: []))
        var starter = app(echo, in: "m1")
        starter.starterExpires = .distantFuture
        XCTAssertTrue(Claim.registersAgain("g", membership: m, apps: [starter]), "a starter copy isn't a claimed app")
        XCTAssertFalse(Claim.registersAgain("g", membership: m, apps: [app(echo, in: "m1")]), "it joins as its person")
        var unjoined = m
        unjoined.joined = false
        XCTAssertFalse(Claim.registersAgain("g", membership: unjoined, apps: []), "not registered yet")
        var registered = m
        registered.pendingClaims[0].registeredNode = true
        XCTAssertFalse(Claim.registersAgain("g", membership: registered, apps: []), "this link registered it")
        var behind = membership("m1", claiming: [echo])
        behind.pendingClaims.append(PendingClaim(invite: group))
        XCTAssertFalse(Claim.registersAgain("g", membership: behind, apps: []), "another claim waits")
        var person = group
        person.group = nil
        m.pendingClaims = [PendingClaim(invite: person)]
        XCTAssertFalse(Claim.registersAgain("g", membership: m, apps: []))
    }

    /// A group invite's claim waits for the claims accepted before it, so one waiting for its
    /// computer is never dropped: the group's goes once it lands, through the app it adds.
    func testAGroupClaimWaitsForTheClaimsBeforeIt() {
        var m = membership("m1", claiming: [echo])
        let group = InviteLink(control: m.controlURL, key: "kg", owner: "Riley", app: "notes", invite: "g", host: notes, name: "Notes",
                               to: "", group: true)
        m.pendingClaims.append(PendingClaim(invite: group))
        XCTAssertTrue(Claim.waits("g", in: m, apps: []))
        XCTAssertFalse(Claim.waits("i0", in: m, apps: []), "the claim before it goes first")
        XCTAssertFalse(Claim.waits("g", in: m, apps: [app(echo, in: "m1")]), "a claim again for an app already here, which the node holds")
        XCTAssertTrue(Claim.waits("g", in: m, apps: [app(echo, in: "m2")]), "another membership's")
        m.pendingClaims.removeFirst()
        XCTAssertFalse(Claim.waits("g", in: m, apps: []), "nothing before it now")
        var person = group
        person.group = nil
        m.pendingClaims = [membership("m1", claiming: [echo]).pendingClaims[0], PendingClaim(invite: person)]
        XCTAssertFalse(Claim.waits("g", in: m, apps: []), "a person's invite doesn't wait")
        XCTAssertFalse(Claim.waits("g", in: nil, apps: []))
    }

    /// whoami says who this phone's person is now, as after a move renames them.
    func testWhoamiSaysWhoThePhoneIsNow() throws {
        let wire = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("connector/testdata/wire")
        XCTAssertEqual(GuestProbe.said(try Data(contentsOf: wire.appendingPathComponent("whoami-guest.json"))).user, "Sam")
        XCTAssertNil(GuestProbe.said(try Data(contentsOf: wire.appendingPathComponent("whoami-owner.json"))).user, "the owner's")
        XCTAssertNil(GuestProbe.said(Data(#"{"role":"guest","user":" "}"#.utf8)).user)
    }

    /// A look's whoami gives, host by host, the ID of the person each computer takes this phone
    /// for, which a move changes: only a guest's, only an admitted one's, and never an empty one.
    @MainActor
    func testWhoamiGivesEachHostsPersonID() async throws {
        let wire = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("connector/testdata/wire")
        WhoamiProtocol.answers = [
            "coach.tailabc123.ts.net": (200, try Data(contentsOf: wire.appendingPathComponent("whoami-guest.json"))),
            "recipes.tailabc123.ts.net": (200, Data(#"{"role":"guest","user":"Sam","userId":"guest:p-sam"}"#.utf8)),
            "own.tailabc123.ts.net": (200, try Data(contentsOf: wire.appendingPathComponent("whoami-owner.json"))),
            "blank.tailabc123.ts.net": (200, Data(#"{"role":"guest","user":"Sam","userId":""}"#.utf8)),
            "gone.tailabc123.ts.net": (403, Data(#"{"role":"guest","userId":"guest:p-sam","code":"not_invited"}"#.utf8)),
        ]
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [WhoamiProtocol.self]
        let session = URLSession(configuration: config)
        defer { session.invalidateAndCancel() }
        var ids: [String: String] = [:]
        _ = await GuestProbe.probe(hosts: Array(WhoamiProtocol.answers.keys), session: session, firstAnswer: {}) { host, id, _ in ids[host] = id }
        XCTAssertEqual(ids, ["coach.tailabc123.ts.net": "guest:7c2e91a4d0", "recipes.tailabc123.ts.net": "guest:p-sam"])
    }

    func testAClaimSaysWhoThePhoneJoinedAs() {
        let ok = Data(#"{"name":"Annie","userId":"guest:7","app":"echo-board","appName":"Echo Board","owner":"Riley"}"#.utf8)
        guard case .claimed(let response) = Claim.interpret(status: 200, body: ok) else { return XCTFail("claimed") }
        XCTAssertEqual(response.name, "Annie")
        XCTAssertEqual(ConnectionCopy.joinedDetail(owner: "Riley", as: "Annie"),
                       "It’s with your apps now, shared by Riley. You joined as Annie.")
        XCTAssertEqual(ConnectionCopy.joinedDetail(owner: "Riley", as: nil), "It’s with your apps now, shared by Riley.")
    }

    /// A taken name sends the person back to the name field, and the join waits for another,
    /// sent from the same phone.
    @MainActor
    func testATakenNameAsksAgainAndKeepsTheJoinWaiting() async throws {
        let taken = Data(#"{"error":"someone here is already called Annie","code":"name_taken"}"#.utf8)
        XCTAssertEqual(Claim.interpret(status: 409, body: taken, group: true), .nameTaken)
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "", group: true)
        let notice = try XCTUnwrap(GuestNotice.nameTaken("Annie", invite: invite, screenShown: false))
        XCTAssertEqual(notice.message, "Someone already joined as Annie. Try another name, like adding a last initial.")
        XCTAssertEqual(notice.invite, invite, "it brings back the name field")
        XCTAssertNil(GuestNotice.nameTaken("Annie", invite: invite, screenShown: true))

        let guests = GuestManager.shared
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        await guests.accept(invite, name: "Annie")
        await guests.rename(invite, to: "Annie B")
        let membershipID = try XCTUnwrap(guests.membershipID(for: invite), "still waiting")
        XCTAssertEqual(MembershipStore()[membershipID]?.pendingClaims.first { $0.invite.invite == invite.invite }?.name, "Annie B")
        await guests.cancel(invite)
        await NodeManager.shared.removeGuest(membershipID)
    }

    /// Stop Joining asks first once this phone registered with the invite's key, which may not
    /// work again, and not before: a phone that never reached Tailscale left the key unused.
    @MainActor
    func testStopJoiningAsksOnceThePhoneRegisteredWithTheInvite() async throws {
        XCTAssertEqual(ConnectionCopy.stopJoiningTitle("Chores"), "Stop Joining Chores?")
        XCTAssertEqual(ConnectionCopy.stopJoiningDetail("Riley"), "Riley’s invite may not work again after this. If it doesn’t, ask Riley for a new one.")
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "", group: true)
        let guests = GuestManager.shared, store = NodeManager.shared.memberships
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        await guests.accept(invite, name: "Annie")
        let membershipID = try XCTUnwrap(guests.membershipID(for: invite), "kept for Try Again")
        XCTAssertFalse(guests.registered(with: invite), "offline, the key is unused")
        store.update(membershipID) { $0.pendingClaims[0].registeredNode = true }
        XCTAssertTrue(guests.registered(with: invite))
        await guests.cancel(invite)
        await NodeManager.shared.removeGuest(membershipID)
    }

    /// A key Tailscale refused may have been used, canceled or expired, so its words blame no
    /// one. A connector's not_invited still says the owner may have canceled it.
    func testARefusedKeyMayHaveBeenUsedCanceledOrExpired() {
        XCTAssertEqual(JoinError(upMessage: "invalid key: unable to validate API key"), .keyRefused)
        XCTAssertEqual(JoinError.keyRefused.message(owner: "Riley", app: "Chores"), "It may have been used already, canceled or expired. Ask Riley for a new one.")
        XCTAssertEqual(JoinError.notInvited.message(owner: "Riley", app: "Chores"), "Riley may have canceled it. Ask Riley for a new one.")
        XCTAssertEqual(JoinError.keyRefused.title(owner: "Riley", app: "Chores"), "This Invite Didn’t Work")
    }

    /// A taken name is saved with its claim, so after a relaunch the join still waits for
    /// another name and says why, rather than sending the taken one again.
    @MainActor
    func testATakenNameStillWaitsForAnotherAfterARelaunch() async throws {
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "", group: true)
        let guests = GuestManager.shared, store = NodeManager.shared.memberships
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        await guests.accept(invite, name: "Annie")
        let membershipID = try XCTUnwrap(guests.membershipID(for: invite), "kept for Try Again")
        // As the connector's refusal left it, before Ovenlight was closed.
        store.update(membershipID) { $0.pendingClaims[0].nameTaken = true }
        await guests.resumePending()
        XCTAssertEqual(guests.phase(for: invite), .nameTaken("Annie"), "the taken name went again")
        await guests.rename(invite, to: "Annie B")
        let claim = try XCTUnwrap(MembershipStore()[membershipID]?.pendingClaims.first { $0.invite.invite == invite.invite })
        XCTAssertEqual(claim.name, "Annie B")
        XCTAssertNil(claim.nameTaken, "the new name waits as taken")
        await guests.cancel(invite)
        await NodeManager.shared.removeGuest(membershipID)
    }

    /// A join waiting on a new name, or one that failed, says why on its line in Settings'
    /// Shared with You and the launcher's banner, as the join screen's title does, rather than
    /// that it's still joining.
    func testAStoppedJoinSaysWhyOnItsLine() {
        XCTAssertEqual(JoinPhase.nameTaken("Annie").stopReason(owner: "Riley", app: "Chores"), "Choose Another Name")
        XCTAssertEqual(JoinPhase.failed(.network).stopReason(owner: "Riley", app: "Chores"), "Can’t Reach Riley’s Chores")
        for phase in [JoinPhase.joining, .claiming, .joined(UUID())] {
            XCTAssertNil(phase.stopReason(owner: "Riley", app: "Chores"), "\(phase)")
        }
    }

    /// While the name field still holds a taken name, in any case, it says so under the field
    /// and Join waits; another name clears it.
    func testATakenNameMarksTheFieldUntilItChanges() {
        let phase = JoinPhase.nameTaken("Annie")
        XCTAssertEqual(phase.taken(by: InviteLink.guestName("  Annie ")), "Annie")
        XCTAssertEqual(phase.taken(by: "annie"), "Annie", "the connector matches names regardless of case")
        XCTAssertNil(phase.taken(by: "Annie B"))
        XCTAssertNil(phase.taken(by: nil))
        XCTAssertNil(JoinPhase.joining.taken(by: "Annie"))
        XCTAssertEqual(ConnectionCopy.nameTakenField("Annie"), "Someone already joined as Annie")
    }

    /// A group claim behind one whose name was taken waits for that one's rename, which carries
    /// it on, rather than failing as if the network were down.
    @MainActor
    func testAClaimBehindATakenNameWaitsForTheRename() async throws {
        func group(_ app: String, _ host: String) -> InviteLink {
            InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: app,
                       invite: UUID().uuidString, host: host, name: app, to: "", group: true)
        }
        let first = group("echo-board", echo), second = group("recipes", "recipes.taildef456.ts.net")
        let guests = GuestManager.shared, store = NodeManager.shared.memberships
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        await guests.accept(first, name: "Annie")
        let membershipID = try XCTUnwrap(guests.membershipID(for: first), "kept for Try Again")
        store.update(membershipID) { $0.pendingClaims[0].nameTaken = true }
        await guests.accept(second, name: "Annie")
        XCTAssertEqual(guests.membershipID(for: second), membershipID, "one network, one membership")
        XCTAssertEqual(guests.phase(for: first), .nameTaken("Annie"))
        XCTAssertEqual(guests.phase(for: second), .joining, "it waits for the rename")
        await guests.cancel(second)
        await guests.cancel(first)
        await NodeManager.shared.removeGuest(membershipID)
    }

    /// A group claim accepted while the one before it was in flight, which then ended name-taken,
    /// still waits for that one's rename as the end carries it on.
    @MainActor
    func testAClaimBehindAnInFlightClaimThatEndsNameTakenWaits() async throws {
        func group(_ app: String, _ host: String) -> InviteLink {
            InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: app,
                       invite: UUID().uuidString, host: host, name: app, to: "", group: true)
        }
        let first = group("echo-board", echo), second = group("recipes", "recipes.taildef456.ts.net")
        let guests = GuestManager.shared, store = NodeManager.shared.memberships
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        await guests.accept(first, name: "Annie")
        let membershipID = try XCTUnwrap(guests.membershipID(for: first), "kept for Try Again")
        store.update(membershipID) { $0.pendingClaims[0].nameTaken = true }
        await guests.accept(second, name: "Annie")
        XCTAssertEqual(guests.membershipID(for: second), membershipID, "one network, one membership")
        // As the first's end, name-taken, carries on the claims behind it (`run`).
        guests.resumeClaims(in: membershipID, answered: [Discovery.normalizedHost(second.host)])
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertEqual(guests.phase(for: second), .joining, "it waits for the rename")
        await guests.cancel(second)
        await guests.cancel(first)
        await NodeManager.shared.removeGuest(membershipID)
    }

    /// A group join's logout that ends after Ovenlight was away past its limit, with the phone
    /// awake, isn't stuck: the time away counts once, as in a step's watch.
    @MainActor
    func testAJoinAwayPastTheLogoutLimitIsntStuck() async throws {
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "", group: true)
        let guests = GuestManager.shared, nodes = NodeManager.shared
        var membership = Membership(invite: invite)
        membership.joined = true
        nodes.memberships.upsert(membership)
        let node = try XCTUnwrap(nodes.guestNode(membership.id))
        await node.start()
        let closing = FirstResult<Void>(), released = FirstResult<Void>()
        node.closeNode = { closing.offer(()); await released.value; try await $0.close() }
        node.stepLimit = .milliseconds(100)
        defer { node.stepLimit = .seconds(20) }
        let ended = FirstResult<Void>()
        Task { await guests.accept(invite, name: "Annie"); ended.offer(()) }
        await closing.value
        try await Task.sleep(for: .milliseconds(100))
        // Away past the logout's 5.2 seconds: nothing on the main actor runs, as while iOS
        // suspends Ovenlight.
        Thread.sleep(forTimeInterval: 5.5)
        released.offer(())
        await ended.value
        XCTAssertNotEqual(guests.phase(for: invite), .failed(.stuck), "the time away made it stuck")
        await guests.cancel(invite)
        await nodes.removeGuest(membership.id)
    }

    /// A group join whose logout to register again won't end says Ovenlight is stuck, rather
    /// than joining for good, and keeps the invite for the relaunch that ends it.
    @MainActor
    func testAGroupJoinWhoseLogoutIsStuckSaysSo() async throws {
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "", group: true)
        let guests = GuestManager.shared, nodes = NodeManager.shared
        var membership = Membership(invite: invite)
        membership.joined = true
        nodes.memberships.upsert(membership)
        let node = try XCTUnwrap(nodes.guestNode(membership.id))
        await node.start()
        let released = FirstResult<Void>()
        node.closeNode = { await released.value; try await $0.close() }
        node.stepLimit = .milliseconds(100)
        let ended = FirstResult<Bool>()
        Task { await guests.accept(invite, name: "Annie"); ended.offer(true) }
        Task { try? await Task.sleep(for: .seconds(15)); ended.offer(false) }
        let returned = await ended.value
        XCTAssertTrue(returned, "the join waited on the logout for good")
        XCTAssertEqual(guests.phase(for: invite), .failed(.stuck))
        XCTAssertEqual(JoinError.stuck.title(owner: "Riley", app: "Echo Board"), "Can’t Finish Joining Riley’s Echo Board")
        XCTAssertEqual(JoinError.stuck.message(owner: "Riley", app: "Echo Board"), ConnectionCopy.stuck)
        XCTAssertEqual(guests.membershipID(for: invite), membership.id, "the invite waits for the relaunch")
        released.offer(())
        node.stepLimit = .seconds(20)
        await guests.cancel(invite)
        await nodes.removeGuest(membership.id)
    }

    func testAFullGroupSaysSo() {
        let full = Data(#"{"error":"this invite was already used by another device","code":"used_elsewhere"}"#.utf8)
        XCTAssertEqual(Claim.interpret(status: 403, body: full, group: true), .failed(.groupFull))
        XCTAssertEqual(Claim.interpret(status: 403, body: full), .failed(.usedOnAnotherDevice), "a person's invite keeps its words")
        XCTAssertEqual(JoinError.groupFull.title(owner: "Riley", app: "Notes"), "This Group Link Is Full or Has Ended")
        XCTAssertEqual(JoinError.groupFull.message(owner: "Riley", app: "Notes"), "Ask Riley for an invite of your own.")
        // The connector deletes a group's key at its last place, so registering with it fails.
        for error in [JoinError.keyRefused, .expired, .keyUsed] {
            XCTAssertEqual(error.registering(group: true), .groupFull)
            XCTAssertEqual(error.registering(group: false), error, "a person's invite keeps its words")
        }
        XCTAssertEqual(JoinError.network.registering(group: true), .network)
    }

    /// The name goes with the pending join, saved, so a join resumed after Ovenlight was
    /// closed still sends it.
    @MainActor
    func testATypedNameRidesWithAJoinThatResumes() async throws {
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "", group: true)
        let guests = GuestManager.shared
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        await guests.accept(invite, name: "Annie")
        let membershipID = try XCTUnwrap(guests.membershipID(for: invite), "kept for Try Again")
        let saved = try XCTUnwrap(MembershipStore()[membershipID]?.pendingClaims.first { $0.invite.invite == invite.invite })
        XCTAssertEqual(saved.name, "Annie")
        XCTAssertTrue(saved.invite.isGroup)
        await guests.cancel(invite)
        await NodeManager.shared.removeGuest(membershipID)
    }

    /// An invite ID is the sender's to choose, so a group's link puts one in every member's
    /// hands. Another network's link with the ID of a join under way shows nothing of that
    /// join under its own names, and its Stop Joining leaves that join and its starter alone.
    @MainActor
    func testAnInviteIDNamesAJoinOnlyInItsOwnNetwork() async throws {
        let guests = GuestManager.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let id = UUID().uuidString
        let riley = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                               invite: id, host: echo, name: "Echo Board", to: "Sam")
        let other = InviteLink(control: URL(string: "http://127.0.0.1:10")!, key: "tskey-2", owner: "Riley", app: "photos",
                               invite: id, host: "photos.tailabc123.ts.net", name: "Book Club Photos", to: "Sam")
        await guests.accept(riley)
        XCTAssertEqual(guests.phase(for: riley), .failed(.network), "kept for Try Again")
        let membershipID = try XCTUnwrap(guests.membershipID(for: riley))
        let starter = try XCTUnwrap(registry.addShared(name: "Echo Board", host: echo, slug: "echo-board", membershipID: membershipID,
                                                       sharedBy: "Riley", dataStoreID: UUID(), starterExpires: .now + 3600, starterInvite: id))

        XCTAssertNil(guests.phase(for: other), "another network's join showed under this link's names")
        XCTAssertNil(guests.starterApp(for: other), "this link's Open would open another network's starter")
        XCTAssertNil(guests.membershipID(for: other))
        await guests.cancel(other)
        XCTAssertEqual(guests.membershipID(for: riley), membershipID, "Stop Joining withdrew another network's join")
        XCTAssertEqual(guests.phase(for: riley), .failed(.network))
        XCTAssertTrue(registry.apps.contains { $0.id == starter.id }, "and took its starter")

        // Joined too, the other network's invite waits in a membership of its own, and its
        // Stop Joining still leaves Riley's.
        await guests.accept(other)
        let otherID = try XCTUnwrap(guests.membershipID(for: other))
        XCTAssertNotEqual(otherID, membershipID)
        XCTAssertEqual(guests.phase(for: other), .failed(.network))
        XCTAssertNil(guests.starterApp(for: other))
        await guests.cancel(other)
        XCTAssertNil(guests.membershipID(for: other))
        XCTAssertEqual(guests.membershipID(for: riley), membershipID)
        XCTAssertTrue(registry.apps.contains { $0.id == starter.id })

        await guests.cancel(riley)
        XCTAssertFalse(registry.apps.contains { $0.id == starter.id })
        await NodeManager.shared.removeGuest(membershipID)
        await NodeManager.shared.removeGuest(otherID)
    }

    /// A join saved before joins were known by their network goes on under the link that
    /// started it: one 1.0.2 saved (a claim waiting) with a starter TestFlight build 40 added
    /// for it. Stop Joining ends it, with its starter.
    @MainActor
    func testAJoinSavedByAnEarlierBuildResumesAndStops() async throws {
        let guests = GuestManager.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let id = UUID().uuidString, inviteID = UUID().uuidString
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try Data(#"""
            [{"id":"\#(id)","ownerName":"Riley","controlURL":"http://127.0.0.1:9","networkDomain":"taildef456.ts.net","guestName":"",
              "created":0,"joined":false,"hostName":"ovenlight-x","pendingClaims":[{"accepted":0,"invite":{"control":"http://127.0.0.1:9",
              "key":"tskey-1","owner":"Riley","app":"echo-board","invite":"\#(inviteID)","host":"echo-board.taildef456.ts.net",
              "name":"Echo Board","to":"Sam"}}]}]
            """#.utf8).write(to: dir.appendingPathComponent("memberships.json"))
        NodeManager.shared.memberships.upsert(try XCTUnwrap(MembershipStore(directory: dir)[id]))
        // As build 40 saved a starter: its invite's ID, in its membership.
        let starter = try XCTUnwrap(registry.addShared(name: "Echo Board", host: echo, slug: "echo-board", membershipID: id, sharedBy: "Riley",
                                                       dataStoreID: UUID(), starterExpires: .now + 3600, starterInvite: inviteID))
        // The same link, opened again.
        let link = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                              invite: inviteID, host: echo, name: "Echo Board", to: "Sam")

        await guests.resumePending()
        for _ in 0..<50 where guests.phase(for: link) != .failed(.network) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(guests.phase(for: link), .failed(.network), "the saved join didn't go on under its link")
        XCTAssertEqual(guests.membershipID(for: link), id)
        XCTAssertEqual(guests.starterApp(for: link)?.id, starter.id)
        await guests.cancel(link)
        XCTAssertNil(guests.membershipID(for: link))
        XCTAssertNil(guests.phase(for: link))
        XCTAssertFalse(registry.apps.contains { $0.id == starter.id }, "Stop Joining left the starter")
        await NodeManager.shared.removeGuest(id)
    }

    /// Kim waits on Riley's invite for her when she opens his group link: her claim stays
    /// first, and the group's waits behind it rather than registering the phone again. The
    /// name field starts empty: an invite's `to` names no one until its claim lands.
    @MainActor
    func testAGroupLinkWaitsBehindAClaimThatWaits() async throws {
        let guests = GuestManager.shared
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let control = URL(string: "http://127.0.0.1:9")!
        let personal = InviteLink(control: control, key: "tskey-1", owner: "Riley", app: "echo-board", invite: UUID().uuidString,
                                  host: echo, name: "Echo Board", to: "Kim")
        let group = InviteLink(control: control, key: "tskey-g", owner: "Riley", app: "notes", invite: UUID().uuidString,
                               host: notes, name: "Notes", to: "", group: true)
        await guests.accept(personal)
        XCTAssertEqual(guests.phase(for: personal), .failed(.network))
        XCTAssertNil(guests.knownName(for: group), "the name field starts empty")
        await guests.accept(group, name: "Kim")
        let membershipID = try XCTUnwrap(guests.membershipID(for: personal))
        for _ in 0..<50 where guests.phase(for: group) != .failed(.network) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(guests.phase(for: group), .failed(.network), "it waits, kept for later")
        XCTAssertEqual(guests.phase(for: personal), .failed(.network), "hers went first")
        XCTAssertEqual(MembershipStore()[membershipID]?.pendingClaims.map(\.invite.invite), [personal.invite, group.invite])
        // Withdrawing hers lets the group's go on.
        await guests.cancel(personal)
        XCTAssertEqual(guests.membershipID(for: group), membershipID)
        XCTAssertFalse(Claim.waits(group.invite, in: MembershipStore()[membershipID], apps: []))
        await guests.cancel(group)
        await NodeManager.shared.removeGuest(membershipID)
    }

    /// A look takes the name whoami gives this phone's person, so a move's rename reaches
    /// "You joined as" and the next group link's name field.
    @MainActor
    func testALookTakesThePersonsNameNow() async throws {
        let guests = GuestManager.shared
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "Eugene")
        await guests.accept(invite)
        let membershipID = try XCTUnwrap(guests.membershipID(for: invite))
        let node = try XCTUnwrap(NodeManager.shared.guestNode(membershipID))
        node.onGuestName("Annie")
        XCTAssertEqual(guests.knownName(for: invite), "Annie")
        XCTAssertEqual(MembershipStore()[membershipID]?.guestName, "Annie")
        await guests.cancel(invite)
        await NodeManager.shared.removeGuest(membershipID)
    }

    /// A claim the connector took whose app couldn't be saved stays for Try Again, so a
    /// relaunch claims it again rather than losing the app.
    @MainActor
    func testAJoinWhoseSaveFailsKeepsItsClaim() async throws {
        let guests = GuestManager.shared
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "Sam")
        await guests.accept(invite)
        let membershipID = try XCTUnwrap(guests.membershipID(for: invite), "kept for Try Again")
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let launcher = guests.registry, registry = AppRegistry(directory: dir, session: { _ in nil })
        try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: dir.path)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: dir.path) }
        guests.registry = registry
        defer { guests.registry = launcher }
        let node = try XCTUnwrap(NodeManager.shared.guestNode(membershipID))
        await guests.claimed(invite.invite, in: membershipID, ClaimResponse(app: "echo-board", appName: "Echo Board", owner: "Riley"), node: node)
        XCTAssertEqual(MembershipStore()[membershipID]?.pendingClaims.map(\.invite.invite), [invite.invite])
        XCTAssertEqual(guests.phase(for: invite), .failed(.network), "not joined")
        XCTAssertEqual(registry.apps.count, 0)
        guests.registry = launcher
        await guests.cancel(invite)
        await NodeManager.shared.removeGuest(membershipID)
    }

    /// The same invite accepted while a leave logs the node out joins again: the leave's end
    /// takes only the membership it left.
    @MainActor
    func testAnInviteAcceptedWhileALeaveEndsKeepsItsMembership() async throws {
        let guests = GuestManager.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "Sam")
        await guests.accept(invite)
        let left = try XCTUnwrap(guests.membershipID(for: invite))
        _ = try XCTUnwrap(registry.addShared(name: "Echo Board", host: echo, slug: "echo-board", membershipID: left, sharedBy: "Riley"))
        let leave = Task { await guests.leave(left) }
        await Task.yield()
        XCTAssertNotNil(NodeManager.shared.memberships[left], "the leave hasn't ended")
        await guests.accept(invite)
        await leave.value
        let joined = try XCTUnwrap(guests.membershipID(for: invite), "the new claim stays")
        XCTAssertNotEqual(joined, left)
        XCTAssertEqual(MembershipStore()[joined]?.pendingClaims.map(\.invite.invite), [invite.invite])
        await guests.cancel(invite)
        await NodeManager.shared.removeGuest(joined)
    }

    /// A link naming the address of another owner's app on this iPhone is refused before
    /// joining: one host belongs to one membership.
    @MainActor
    func testAnInviteForAnotherOwnersAddressIsRefused() async throws {
        let guests = GuestManager.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        let held = try XCTUnwrap(registry.addShared(name: "Echo Board", host: echo, slug: "echo-board", membershipID: UUID().uuidString,
                                                    sharedBy: "Kim"))
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "Sam")
        XCTAssertEqual(guests.preflight(invite), .refused(.wrongNetwork))
        await guests.accept(invite)
        XCTAssertEqual(guests.phase(for: invite), .failed(.wrongNetwork))
        XCTAssertNil(guests.membershipID(for: invite), "no membership waits on it")
        XCTAssertEqual(JoinError.wrongNetwork.message(owner: "Riley", app: "Echo Board"),
                       "It didn’t lead to Riley’s Echo Board, so Ovenlight added nothing. Ask Riley for a new one.")
        await guests.cancel(invite)
        await registry.remove([held.id])
        XCTAssertEqual(guests.preflight(invite), .ready)
    }

    /// An invite for an app already here that can't be claimed yet, as with its computer
    /// asleep, waits for it, rather than going as an old link's does.
    @MainActor
    func testAnInviteForAnAppHereWaitsForItsComputer() async throws {
        let guests = GuestManager.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        func invite() -> InviteLink {
            InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                       invite: UUID().uuidString, host: echo, name: "Echo Board", to: "Sam")
        }
        let first = invite()
        await guests.accept(first)
        let membershipID = try XCTUnwrap(guests.membershipID(for: first))
        let app = try XCTUnwrap(registry.addShared(name: "Echo Board", host: echo, slug: "echo-board", membershipID: membershipID,
                                                   sharedBy: "Riley"))
        let again = invite()
        await guests.accept(again)
        XCTAssertEqual(guests.phase(for: again), .joined(app.id))
        XCTAssertEqual(MembershipStore()[membershipID]?.pendingClaims.map(\.invite.invite), [first.invite, again.invite],
                       "kept for when its computer wakes")
        for waiting in [first, again] { await guests.cancel(waiting) }
        await registry.remove([app.id])
        await NodeManager.shared.removeGuest(membershipID)
    }

    /// A join that fails for good with its screen closed loses its launcher row with the
    /// invite, so a notice says why; with its screen open, the screen says it.
    func testAJoinThatFailsWithItsScreenClosedSaysWhy() {
        let invite = InviteLink(control: URL(string: "https://c.example")!, key: "k", owner: "Riley", app: "echo-board",
                                invite: "i", host: echo, name: "Echo Board", to: "Sam")
        let notice = GuestNotice.joinFailed(.expired, invite: invite, screenShown: false)
        XCTAssertEqual(notice?.title, "This Invite No Longer Works")
        XCTAssertEqual(notice?.message, "Invites expire, and each works only once. Ask Riley for a new one.")
        XCTAssertNil(GuestNotice.joinFailed(.expired, invite: invite, screenShown: true))
    }

    /// Two shares ending together are each said: the second waits for the first to be answered.
    @MainActor
    func testTwoSharesEndingTogetherAreEachSaid() async throws {
        let guests = GuestManager.shared, registry = try XCTUnwrap(guests.registry), launcher = guests.router
        // Under a sheet, so both notices wait for it to close, as with an app open.
        let router = Router()
        router.present(.settings)
        router.sheetAppeared()
        guests.router = router
        addTeardownBlock { @MainActor in
            // The shared manager's queue goes empty, so a failure partway leaves no notice for later tests.
            router.sheet = nil
            router.sheetDismissed()
            repeat { guests.notice = nil; guests.showWaitingNotice() } while guests.notice != nil
            guests.router = launcher
        }
        let riley = try XCTUnwrap(registry.addShared(name: "Echo Board", host: "echo-board.tailabc123.ts.net", slug: "echo-board",
                                                     membershipID: UUID().uuidString, sharedBy: "Riley"))
        let kim = try XCTUnwrap(registry.addShared(name: "Notes", host: "notes.tail0000.ts.net", slug: "notes",
                                                   membershipID: UUID().uuidString, sharedBy: "Kim"))
        // Each is told once its removal is done, in whichever order they finish.
        let first = guests.accessEnded(for: [riley]), second = guests.accessEnded(for: [kim])
        await first?.value
        await second?.value
        router.sheet = nil
        router.sheetDismissed()
        var said = [guests.notice?.message]
        guests.notice = nil
        guests.showWaitingNotice()
        said.append(guests.notice?.message)
        XCTAssertEqual(Set(said), [ConnectionCopy.noLongerShared(apps: ["Echo Board"], owner: "Riley"),
                                   ConnectionCopy.noLongerShared(apps: ["Notes"], owner: "Kim")], "the second replaced the first")
        guests.notice = nil
        guests.showWaitingNotice()
        XCTAssertNil(guests.notice)
    }

    /// Access ending for several apps clears each one's data before retrying any store still in
    /// use, as Sign Out does (`AppRegistryTests.testRemovingSeveralAppsClearsEachBeforeRetryingAny`).
    @MainActor
    func testAccessEndingForSeveralAppsClearsEachBeforeRetryingAny() async throws {
        // The launch's sweep takes any record no app of the host's own uses.
        try await waitOutTheLaunchSweep()
        let guests = GuestManager.shared, registry = try XCTUnwrap(guests.registry), launcher = guests.router
        // Under a sheet, so the notice waits rather than showing over the test host.
        let router = Router()
        router.present(.settings)
        router.sheetAppeared()
        guests.router = router
        addTeardownBlock { @MainActor in
            router.sheet = nil
            router.sheetDismissed()
            repeat { guests.notice = nil; guests.showWaitingNotice() } while guests.notice != nil
            guests.router = launcher
        }
        // A membership in the store: a shared app with none is an orphan, which the test host's
        // `collectOrphans` takes at the next await, before access could end.
        let nodes = NodeManager.shared
        let membership = Membership(invite: InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: "tskey-1",
                                                       owner: "Riley", app: "recipe-box", invite: UUID().uuidString,
                                                       host: "recipe-box.tailabc123.ts.net", name: "Recipe Box", to: "Sam"))
        nodes.memberships.upsert(membership)
        addTeardownBlock { @MainActor in await nodes.removeGuest(membership.id) }
        let membershipID = membership.id
        let first = try XCTUnwrap(registry.addShared(name: "Recipe Box", host: "recipe-box.tailabc123.ts.net", slug: "recipe-box",
                                                     membershipID: membershipID, sharedBy: "Riley"))
        let second = try XCTUnwrap(registry.addShared(name: "Interview Coach", host: "interview-coach.tailabc123.ts.net",
                                                      slug: "interview-coach", membershipID: membershipID, sharedBy: "Riley"))
        addTeardownBlock { @MainActor in await registry.remove([first.id, second.id]) }
        for app in [first, second] { CopyStore.shared.see("guest:p-sam", for: app.dataStoreID) }
        defer { for app in [first, second] { CopyStore.shared.removePerson(of: app.dataStoreID) } }
        // The first app's store stays in use, as behind a page still closing, so its removal fails
        // and is retried.
        var held: WKWebsiteDataStore? = WKWebsiteDataStore(forIdentifier: first.dataStoreID)
        let cookie = try XCTUnwrap(HTTPCookie(properties: [.domain: first.host, .path: "/", .name: "session", .value: "1"]))
        await held?.httpCookieStore.setCookie(cookie)
        let removal = try XCTUnwrap(guests.accessEnded(for: [first, second]))
        // The retries can't end while the store is held, so it comes free only once the second
        // app's data is gone.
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

    /// With no network, a join fails at once rather than after its 45 s wait, and keeps the
    /// invite for Try Again and the next return to Ovenlight.
    @MainActor
    func testJoiningOfflineFailsAtOnce() async {
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "Sam")
        let guests = GuestManager.shared
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let start = ContinuousClock.now
        await guests.accept(invite)
        XCTAssertLessThan(ContinuousClock.now - start, .seconds(5))
        XCTAssertEqual(guests.phase(for: invite), .failed(.network))
        let membershipID = guests.membershipID(for: invite)
        XCTAssertNotNil(membershipID, "kept for Try Again")
        await guests.cancel(invite)
        if let membershipID { await NodeManager.shared.removeGuest(membershipID) }
    }

    /// An invite accepted with the phone offline, on the wall clock `wall` reads, kept for Try
    /// Again; the clock and the network go back as they were after the test.
    @MainActor
    private func acceptOffline(_ invite: InviteLink, wall: @escaping () -> Date) async throws -> String {
        let guests = GuestManager.shared
        guests.pretend(now: wall)
        NetworkPath.shared.pretend(satisfied: false)
        addTeardownBlock { @MainActor in
            guests.pretend(now: nil)
            NetworkPath.shared.pretend(satisfied: true)
            if let id = guests.membershipID(for: invite) {
                await guests.cancel(invite)
                await NodeManager.shared.removeGuest(id)
            }
        }
        await guests.accept(invite)
        XCTAssertEqual(guests.phase(for: invite), .failed(.network))
        return try XCTUnwrap(guests.membershipID(for: invite), "kept for Try Again")
    }

    private func echoInvite() -> InviteLink {
        InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                   invite: UUID().uuidString, host: echo, name: "Echo Board", to: "Sam")
    }

    /// A join held up only by the phone's own network says it waited for nothing: a starter
    /// copy wouldn't have shortened it. Nor does a claim that finds its computer out of reach
    /// while the phone has no network.
    @MainActor
    func testAJoinHeldUpOnlyByThePhonesNetworkSendsNoWait() async throws {
        let invite = echoInvite(), guests = GuestManager.shared
        var wall = Date(timeIntervalSince1970: 1_800_000_000)
        let membershipID = try await acceptOffline(invite) { wall }
        wall += 600
        await guests.retry(invite)
        await guests.openStarter(invite.invite, in: membershipID, status: nil)
        // Long enough after that an out-of-reach moment noted offline would read as a wait.
        wall += 600
        XCTAssertNil(guests.claimWaited(invite.invite, in: membershipID))
        let body = try XCTUnwrap(Claim.request(for: invite, at: echo, waited: guests.claimWaited(invite.invite, in: membershipID)).httpBody)
        XCTAssertEqual(try JSONSerialization.jsonObject(with: body) as? [String: AnyHashable], ["key": "tskey-1"])
    }

    /// A claim tried again says how long it has waited since it first found its computer out of
    /// reach, by the date: not since the invite was accepted, the try, nor Ovenlight's start.
    @MainActor
    func testAClaimTriedAgainSaysHowLongItWaited() async throws {
        let invite = echoInvite(), guests = GuestManager.shared
        var wall = Date(timeIntervalSince1970: 1_800_000_000)
        let membershipID = try await acceptOffline(invite) { wall }
        wall += 300
        NetworkPath.shared.pretend(satisfied: true)
        await guests.openStarter(invite.invite, in: membershipID, status: nil) // as a pass that ended in retry
        wall += 60
        await guests.openStarter(invite.invite, in: membershipID, status: nil)
        wall += 540
        XCTAssertEqual(guests.claimWaited(invite.invite, in: membershipID), 600)
        let body = try XCTUnwrap(Claim.request(for: invite, at: echo, waited: guests.claimWaited(invite.invite, in: membershipID)).httpBody)
        XCTAssertEqual(try JSONSerialization.jsonObject(with: body) as? [String: AnyHashable], ["key": "tskey-1", "waited": 600])
    }

    /// The moment a claim found its computer out of reach goes with its invite: the same link
    /// accepted again after Stop Joining waits afresh.
    @MainActor
    func testTheOutOfReachMomentGoesWithItsInvite() async throws {
        let invite = echoInvite(), guests = GuestManager.shared
        var wall = Date(timeIntervalSince1970: 1_800_000_000)
        let first = try await acceptOffline(invite) { wall }
        addTeardownBlock { @MainActor in await NodeManager.shared.removeGuest(first) }
        NetworkPath.shared.pretend(satisfied: true)
        await guests.openStarter(invite.invite, in: first, status: nil)
        NetworkPath.shared.pretend(satisfied: false)
        await guests.cancel(invite)
        await guests.accept(invite)
        let again = try XCTUnwrap(guests.membershipID(for: invite))
        wall += 600
        XCTAssertNil(guests.claimWaited(invite.invite, in: again))
    }

    /// After Leave, the same invite opened again asks to join, rather than saying its app is
    /// ready: App Review is told to Leave, and may open the same link again.
    @MainActor
    func testJoiningAgainAfterLeavingAsksAgain() async throws {
        func invite(_ host: String) -> InviteLink {
            InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "a",
                       invite: UUID().uuidString, host: host, name: "App", to: "Sam")
        }
        let guests = GuestManager.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let joined = invite(echo)
        await guests.accept(joined)
        let membershipID = try XCTUnwrap(guests.membershipID(for: joined))
        let app = try XCTUnwrap(registry.addShared(name: "Echo Board", host: echo, slug: "echo-board", membershipID: membershipID, sharedBy: "Riley"))
        // The app is here, so the join ends as joined even offline.
        await guests.accept(joined)
        XCTAssertEqual(guests.phase(for: joined), .joined(app.id))
        let waiting = invite(notes)
        await guests.accept(waiting)
        XCTAssertEqual(guests.phase(for: waiting), .failed(.network))

        await guests.leave(membershipID)
        XCTAssertNil(guests.phase(for: joined), "its app is gone")
        XCTAssertNil(guests.phase(for: waiting), "withdrawn")
        XCTAssertNil(guests.membershipID(for: waiting))
    }

    /// A join whose membership goes while the join waits leaves no phase, so the link opened
    /// again isn't stuck on "Joining…" until a relaunch. Stop Joining can land after a join
    /// reads its claim, which then writes a phase with the membership still saved, before the
    /// removal Stop Joining started deletes it.
    @MainActor
    func testAJoinWhoseMembershipGoesWhileItWaitsLeavesNoPhase() async throws {
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "Sam")
        let guests = GuestManager.shared, nodes = NodeManager.shared
        NetworkPath.shared.pretend(satisfied: true)
        var waiting = Membership(invite: invite)
        waiting.pendingClaims = [PendingClaim(invite: invite)]
        let membership = waiting
        nodes.memberships.upsert(membership)
        addTeardownBlock { @MainActor in await NodeManager.shared.removeGuest(membership.id) }
        let node = try XCTUnwrap(nodes.guestNode(membership.id))
        let begun = FirstResult<Void>(), proceed = FirstResult<Void>()
        node.front.beforeStart = { begun.offer(()); await proceed.value }
        let joining = Task { await guests.retry(invite) }
        await begun.value
        XCTAssertEqual(guests.phase(for: invite), .joining, "waiting for its node")
        nodes.memberships.delete(membership.id) // as the removal ends
        proceed.offer(())
        await joining.value
        XCTAssertNil(guests.phase(for: invite))
    }

    /// The join sheet's bar: Cancel only while leaving gives up a join that isn't running, Done
    /// once it runs or the app is already here.
    @MainActor
    func testTheJoinSheetCancelsOnlyAJoinNotRunning() {
        let cancels: [(JoinPhase?, Bool, Bool)] = [
            (nil, false, true), (nil, true, false),
            (.failed(.expired), false, true), (.failed(.expired), true, true), (.nameTaken("Sam"), false, true),
            (.joining, false, false), (.claiming, false, false), (.joined(UUID()), false, false),
        ]
        for (phase, added, cancel) in cancels {
            XCTAssertEqual(JoinFlowView.offersCancel(phase: phase, alreadyAdded: added), cancel, "\(String(describing: phase)), already added \(added)")
        }
        // A failed join waits for Try Again, and a taken name for another: the button only
        // closes the sheet. Before the join runs, closing cancels it.
        XCTAssertEqual(JoinFlowView.cancelLabel(phase: .failed(.network)), "Close")
        XCTAssertEqual(JoinFlowView.cancelLabel(phase: .nameTaken("Sam")), "Close")
        XCTAssertEqual(JoinFlowView.cancelLabel(phase: nil), "Cancel")
    }

    /// The join landing while its sheet shows opens the app once.
    @MainActor
    func testJoiningOpensTheApp() async throws {
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "echo-board",
                                invite: UUID().uuidString, host: echo, name: "Echo Board", to: "Sam")
        let guests = GuestManager.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        await guests.accept(invite)
        let membershipID = try XCTUnwrap(guests.membershipID(for: invite))
        let router = Router()
        var opened: [UUID] = []
        let watch = router.$openApp.compactMap { $0?.id }.sink { opened.append($0) }
        defer { watch.cancel() }
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIHostingController(rootView: JoinFlowView(request: JoinRequest(invite: .success(invite)))
            .environmentObject(registry).environmentObject(router))
        window.makeKeyAndVisible()
        defer { window.isHidden = true }
        for _ in 0..<40 where !guests.shownJoins.contains(.init(invite)) { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertTrue(guests.shownJoins.contains(.init(invite)), "the sheet is up")
        XCTAssertEqual(opened, [])
        let app = try XCTUnwrap(registry.addShared(name: "Echo Board", host: echo, slug: "echo-board", membershipID: membershipID, sharedBy: "Riley"))
        // The app is here, so the join ends as joined even offline.
        await guests.accept(invite)
        XCTAssertEqual(guests.phase(for: invite), .joined(app.id))
        for _ in 0..<40 where opened.isEmpty { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertEqual(opened, [app.id])
        // Anything else changing while it shows opens nothing more.
        registry.rename(app.id, to: "Echo")
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(opened, [app.id])
        await guests.leave(membershipID)
    }

    /// What VoiceOver finds on the join sheet for `invite`, once its title is up: each element's
    /// label and hint.
    @MainActor
    private func joinSheet(_ invite: InviteLink, registry: AppRegistry, title: String? = nil) async throws -> (labels: [String], hints: [String]) {
        let title = title ?? ConnectionCopy.joinTitle(owner: invite.owner, app: invite.name)
        let found = try await accessibility(of: JoinFlowView(request: JoinRequest(invite: .success(invite)))
            .environmentObject(registry).environmentObject(Router()), showing: title)
        XCTAssertTrue(found.labels.contains(title), "the sheet is up: \(found.labels)")
        return found
    }

    /// What VoiceOver finds in `root`, once a label holds `text`: each element's label and hint.
    @MainActor
    private func accessibility(of root: some View, showing text: String) async throws -> (labels: [String], hints: [String]) {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIHostingController(rootView: root)
        window.makeKeyAndVisible()
        defer { window.isHidden = true }
        try await until { voiceOver(in: window).labels.contains { $0.contains(text) } }
        return voiceOver(in: window)
    }

    /// What VoiceOver finds in `window`: each element's label and hint.
    @MainActor
    private func voiceOver(in window: UIWindow) -> (labels: [String], hints: [String]) {
        func read(_ object: NSObject) -> (labels: [String], hints: [String]) {
            var labels: [String] = [], hints: [String] = []
            if object.isAccessibilityElement {
                labels.append(object.accessibilityLabel ?? "")
                hints.append(object.accessibilityHint ?? "")
            }
            for child in (object.accessibilityElements ?? []).compactMap({ $0 as? NSObject }) + ((object as? UIView)?.subviews ?? []) {
                let more = read(child)
                labels += more.labels
                hints += more.hints
            }
            return (labels, hints)
        }
        guard let view = window.rootViewController?.view else { return ([], []) }
        return read(view)
    }

    /// Waits for `done`, which a busy machine may take a while to bring. The bound only stops a hang.
    @MainActor
    private func until(_ done: () -> Bool) async throws {
        let deadline = ContinuousClock.now + .seconds(30)
        while !done(), ContinuousClock.now < deadline { try await Task.sleep(for: .milliseconds(50)) }
    }

    /// A link that borrows the name of an owner whose apps the phone has, from another network,
    /// gets one more line on the join sheet, its address included, which VoiceOver reads once.
    /// A second invite from the same network gets the sheet as it always was.
    @MainActor
    func testTheJoinSheetSaysWhenALinkBorrowsAKnownOwnersName() async throws {
        let control = URL(string: "https://controlplane.tailscale.com")!
        let known = InviteLink(control: control, key: "tskey-1", owner: "Riley", app: "echo-board", invite: UUID().uuidString,
                               host: "echo-board.taildef456.ts.net", name: "Echo Board", to: "Sam")
        let registry = try XCTUnwrap(GuestManager.shared.registry, "the test host's launcher set it")
        let membership = Membership(invite: known)
        NodeManager.shared.memberships.upsert(membership)
        let app = try XCTUnwrap(registry.addShared(name: "Echo Board", host: known.host, slug: "echo-board",
                                                   membershipID: membership.id, sharedBy: "Riley"))
        addTeardownBlock { @MainActor in
            await registry.remove([app.id])
            await NodeManager.shared.removeGuest(membership.id)
        }
        let borrowed = InviteLink(control: control, key: "tskey-2", owner: "riley", app: "notes", invite: UUID().uuidString,
                                  host: "notes.tailevil99.ts.net", name: "Notes", to: "Sam")
        let line = ConnectionCopy.otherNetwork(owner: "riley", host: borrowed.host)
        XCTAssertEqual(line, "This is a different network from the riley you already have apps from. Address: notes.tailevil99.ts.net")
        let sheet = try await joinSheet(borrowed, registry: registry)
        // The walk meets each element more than once (as an accessibility element and as a view), so
        // "once" is as often as the title: its own element, not repeated inside another.
        let title = ConnectionCopy.joinTitle(owner: borrowed.owner, app: borrowed.name)
        XCTAssertEqual(sheet.labels.filter { $0 == line }.count, sheet.labels.filter { $0 == title }.count, "the line, once: \(sheet.labels)")
        XCTAssertFalse((sheet.labels + sheet.hints).contains { $0 != line && $0.contains(borrowed.host) }, "the address read twice: \(sheet)")

        let second = InviteLink(control: control, key: "tskey-3", owner: "Riley", app: "notes", invite: UUID().uuidString,
                                host: "notes.taildef456.ts.net", name: "Notes", to: "Sam")
        let ordinary = try await joinSheet(second, registry: registry)
        XCTAssertFalse(ordinary.labels.contains { $0.contains("different network") }, "a second invite from the same network: \(ordinary.labels)")
        XCTAssertTrue(ordinary.hints.contains(ConnectionCopy.appAddress(second.host)), "the address stays a hint: \(ordinary.hints)")
    }

    /// Once the app is on the phone, the sheet names it and its owner as the app has them,
    /// which its owner's computer gave, not as a second link to it says.
    @MainActor
    func testTheJoinSheetNamesAnAppAlreadyAddedAsTheAppHasIt() async throws {
        let control = URL(string: "http://127.0.0.1:9")!
        let first = InviteLink(control: control, key: "tskey-1", owner: "Riley", app: "echo-board", invite: UUID().uuidString,
                               host: "echo-board.taildef456.ts.net", name: "Echo Board", to: "Sam")
        let registry = try XCTUnwrap(GuestManager.shared.registry, "the test host's launcher set it")
        let membership = Membership(invite: first)
        NodeManager.shared.memberships.upsert(membership)
        let app = try XCTUnwrap(registry.addShared(name: "Echo Board", host: first.host, slug: "echo-board",
                                                   membershipID: membership.id, sharedBy: "Riley"))
        addTeardownBlock { @MainActor in
            await registry.remove([app.id])
            await NodeManager.shared.removeGuest(membership.id)
        }
        let doctored = InviteLink(control: control, key: "tskey-2", owner: "Your Bank", app: "echo-board", invite: UUID().uuidString,
                                  host: first.host, name: "Bank Login", to: "Sam")
        guard case .alreadyAdded(let found) = GuestManager.shared.preflight(doctored), found.id == app.id else {
            return XCTFail("the app isn't already added: \(GuestManager.shared.preflight(doctored))")
        }
        let sheet = try await joinSheet(doctored, registry: registry, title: ConnectionCopy.joined("Echo Board"))
        XCTAssertTrue(sheet.labels.contains(ConnectionCopy.joinedDetail(owner: "Riley", as: nil)), "\(sheet.labels)")
        XCTAssertTrue(sheet.labels.contains("Open Echo Board"), "\(sheet.labels)")
        XCTAssertFalse(sheet.labels.contains { $0.contains("Bank") }, "the link's names: \(sheet.labels)")

        // Join Again while the sheet shows, held at its node's start: the sheet, the launcher's
        // banner and VoiceOver name the app as the app has it while the join runs.
        let words = ConnectionCopy.joining(owner: "Riley", app: "Echo Board"), joined = ConnectionCopy.joined("Echo Board")
        let saidJoining = expectation(description: "VoiceOver hears the join start"), saidJoined = expectation(description: "VoiceOver hears the join land")
        saidJoining.assertForOverFulfill = false
        saidJoined.assertForOverFulfill = false
        var said: [String] = []
        let post = Announcer.post
        Announcer.post = {
            let heard = String($0.characters)
            said.append(heard)
            if heard == words { saidJoining.fulfill() }
            if heard == joined { saidJoined.fulfill() }
        }
        defer { Announcer.post = post }
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in await GuestManager.shared.cancel(doctored) }
        let node = try XCTUnwrap(NodeManager.shared.guestNode(membership.id))
        let begun = FirstResult<Void>(), proceed = FirstResult<Void>()
        node.front.beforeStart = { begun.offer(()); await proceed.value }
        node.bringUp = { _ in throw URLError(.cannotConnectToHost) }
        let window = UIWindow(windowScene: try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene))
        window.rootViewController = UIHostingController(rootView: JoinFlowView(request: JoinRequest(invite: .success(doctored)))
            .environmentObject(registry).environmentObject(Router()))
        window.makeKeyAndVisible()
        defer { window.isHidden = true }
        // The sheet announces a phase it sees change, so it must be up before the join starts. Its
        // own window says so: the set of shown joins may still hold the sheet above's.
        try await until { voiceOver(in: window).labels.contains(joined) }
        XCTAssertTrue(voiceOver(in: window).labels.contains(joined), "the sheet is up before the join starts")
        let joining = Task { await GuestManager.shared.accept(doctored) }
        await begun.value
        XCTAssertEqual(GuestManager.shared.phase(for: doctored), .joining)
        let running = try await joinSheet(doctored, registry: registry, title: words)
        XCTAssertFalse(running.labels.contains { $0.contains("Bank") }, "the link's names: \(running.labels)")
        let banner = try await accessibility(of: PendingInvitesBanner(open: { _ in }).environmentObject(NodeManager.shared), showing: words)
        XCTAssertTrue(banner.labels.contains { $0.contains("Echo Board") && $0.contains(words) }, "\(banner.labels)")
        XCTAssertFalse(banner.labels.contains { $0.contains("Bank") }, "the link's names: \(banner.labels)")
        await fulfillment(of: [saidJoining], timeout: 30)
        XCTAssertTrue(said.contains(words), "\(said)")
        XCTAssertFalse(said.contains { $0.contains("Bank") }, "the link's names: \(said)")

        // Its computer not answering, the join ends as joined, the app being here.
        proceed.offer(())
        await joining.value
        XCTAssertEqual(GuestManager.shared.phase(for: doctored), .joined(app.id))
        await fulfillment(of: [saidJoined], timeout: 30)
        XCTAssertTrue(said.contains(joined), "\(said)")
        XCTAssertFalse(said.contains(ConnectionCopy.joined("Bank Login")), "the link's name: \(said)")
    }

    /// A lost login keeps the invites still waiting, as one accepted since the owner removed
    /// the device: the node signs in again with the first one's key, and only the apps go.
    @MainActor
    func testALostLoginKeepsTheInvitesWaiting() async throws {
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "notes",
                                invite: UUID().uuidString, host: notes, name: "Notes", to: "Sam")
        let guests = GuestManager.shared
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        await guests.accept(invite)
        XCTAssertEqual(guests.phase(for: invite), .failed(.network))
        let membershipID = try XCTUnwrap(guests.membershipID(for: invite))
        // Joined before, with this invite, for an app already here, failed for the network:
        // then the owner removed the device.
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        let app = try XCTUnwrap(registry.addShared(name: "Notes", host: notes, slug: "notes", membershipID: membershipID, sharedBy: "Riley"))
        NodeManager.shared.memberships.update(membershipID) { $0.joined = true }
        try XCTUnwrap(NodeManager.shared.guestNode(membershipID)).onLoginLost()
        for _ in 0..<50 where registry.apps.contains(where: { $0.id == app.id }) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(registry.apps.contains { $0.id == app.id }, "its data is the removed device's: the claim adds it afresh")
        XCTAssertEqual(guests.phase(for: invite), .failed(.network))
        XCTAssertEqual(guests.membershipID(for: invite), membershipID)
        XCTAssertEqual(NodeManager.shared.memberships[membershipID]?.joined, false, "it registers with the invite's key")
        await guests.cancel(invite)
        await NodeManager.shared.removeGuest(membershipID)
    }

    func testJoinErrorsFromTheControlServer() {
        XCTAssertEqual(JoinError(upMessage: "tsnet.Up: backend: authkey already used"), .keyUsed)
        XCTAssertEqual(JoinError(upMessage: "tsnet.Up: backend: authkey expired"), .expired)
        XCTAssertEqual(JoinError(upMessage: "tsnet.Up: backend: invalid key: unable to validate API key"), .keyRefused)
        XCTAssertEqual(JoinError(upMessage: "dial tcp: connection refused"), .network)
        XCTAssertTrue(JoinError.network.isRetryable)
        XCTAssertFalse(JoinError.keyUsed.isRetryable)
    }

    /// A guest's phone that Tailnet Lock keeps out joins, and its claim goes unanswered: only the
    /// owner signing it lets it in, so the failure says so, and Try Again stays.
    func testAJoinOnALockedOutNodeSaysWhoMustSignIt() {
        XCTAssertEqual(JoinError.network.onNode(lockedOut: true), .lockedOut)
        XCTAssertEqual(JoinError.network.onNode(lockedOut: false), .network)
        XCTAssertEqual(JoinError.notInvited.onNode(lockedOut: true), .notInvited, "the connector answered")
        XCTAssertTrue(JoinError.lockedOut.isRetryable)
        XCTAssertTrue(JoinError.lockedOut.keepsInvite)
        let device = ConnectionCopy.device
        XCTAssertEqual(JoinError.lockedOut.title(owner: "Riley", app: "Echo Board"), "Riley Needs to Sign This \(device)")
        XCTAssertEqual(JoinError.lockedOut.message(owner: "Riley", app: "Echo Board"),
                       "Riley’s Tailscale network uses Tailnet Lock, which keeps a new \(device) out until Riley signs it from one of their signing devices. Ask Riley to sign it, then try again.")
        XCTAssertEqual(JoinPhase.failed(.lockedOut).stopReason(owner: "Riley", app: "Echo Board"), "Riley Needs to Sign This \(device)")
    }

    func testCancelingStopsOnlyTheNodeRegisteringWithThatInvite() {
        let m = membership("a", claiming: [echo, notes], joined: false)
        XCTAssertTrue(GuestCleanup.isRegistering(m, with: "i0"), "the first waiting invite's key registers the node")
        XCTAssertFalse(GuestCleanup.isRegistering(m, with: "i1"), "a queued invite leaves the node alone")
        XCTAssertFalse(GuestCleanup.isRegistering(membership("a", claiming: [echo]), with: "i0"), "a joined node keeps the owner's apps")
    }

    /// A claim keeps trying for 25 s in all (docs/protocol.md): waits double from half a
    /// second to 4 s, and neither a wait nor a try's timeout runs past what's left.
    func testAClaimTriesWithinItsBudget() {
        var left = Claim.budget
        var waits: [Duration] = []
        var attempt = 0
        while let wait = Claim.wait(after: attempt, left: left) {
            waits.append(wait)
            left -= wait
            attempt += 1
        }
        XCTAssertEqual(Array(waits.prefix(5)), [.milliseconds(500), .seconds(1), .seconds(2), .seconds(4), .seconds(4)])
        XCTAssertEqual(waits.reduce(.zero, +), Claim.budget, "the waits alone end at the budget")
        XCTAssertEqual(Claim.tryTimeout(left: .seconds(20)), .seconds(8))
        XCTAssertEqual(Claim.tryTimeout(left: .seconds(5)), .seconds(5), "no longer than what's left")
        XCTAssertEqual(Claim.tryTimeout(left: .zero), .seconds(2), "the try after a last wait still gets a moment")
    }

    func testClaimAnswerNamesAreCleanedLikeTheInvites() {
        let invite = InviteLink(control: URL(string: "https://c.example")!, key: "k", owner: "Riley", app: "echo-board", invite: "i",
                                host: echo, name: "Echo Board", to: "Sam")
        let long = String(repeating: "x", count: 100)
        let names = ClaimResponse(app: " echo\u{7}", appName: long, owner: "\nRi\u{0}ley ").names(for: invite)
        XCTAssertEqual(names.owner, "Riley")
        XCTAssertEqual(names.appName.count, InviteLink.maxLabel)
        XCTAssertEqual(names.app, "echo")
        let blank = ClaimResponse(app: nil, appName: "  ", owner: "").names(for: invite)
        XCTAssertEqual([blank.owner, blank.appName, blank.app], ["Riley", "Echo Board", "echo-board"], "the invite's where the answer has none")
    }

    /// A claim answer with no owner name keeps the name the share already has: a second link to
    /// it can't rename its owner to whatever that link says. A first join has only the link's.
    @MainActor
    func testAClaimAnswerWithNoOwnerKeepsTheSharesName() async throws {
        let guests = GuestManager.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let control = URL(string: "http://127.0.0.1:9")!
        let first = InviteLink(control: control, key: "tskey-1", owner: "Riley", app: "echo-board", invite: UUID().uuidString,
                               host: echo, name: "Echo Board", to: "Sam")
        await guests.accept(first)
        let membershipID = try XCTUnwrap(guests.membershipID(for: first), "kept for Try Again")
        addTeardownBlock { @MainActor in
            await registry.remove(registry.apps.filter { $0.membershipID == membershipID }.map(\.id))
            await NodeManager.shared.removeGuest(membershipID)
        }
        let node = try XCTUnwrap(NodeManager.shared.guestNode(membershipID))
        await guests.claimed(first.invite, in: membershipID, ClaimResponse(), node: node)
        XCTAssertEqual(registry.apps.first { $0.membershipID == membershipID }?.sharedBy, "Riley", "a first join takes the link's name")

        let second = InviteLink(control: control, key: "tskey-2", owner: "Your Bank", app: "notes", invite: UUID().uuidString,
                                host: notes, name: "Notes", to: "Sam")
        await guests.accept(second)
        XCTAssertEqual(guests.membershipID(for: second), membershipID, "the same network's share")
        await guests.claimed(second.invite, in: membershipID, ClaimResponse(), node: node)
        let apps = registry.apps.filter { $0.membershipID == membershipID }
        XCTAssertEqual(apps.count, 2)
        XCTAssertEqual(apps.map(\.sharedBy), ["Riley", "Riley"], "the second link renamed the owner")
        XCTAssertEqual(MembershipStore()[membershipID]?.ownerName, "Riley")
        await guests.accept(second)
        await guests.claimed(second.invite, in: membershipID, ClaimResponse(owner: "Riley Chen"), node: node)
        XCTAssertEqual(registry.apps.filter { $0.membershipID == membershipID }.map(\.sharedBy), ["Riley Chen", "Riley Chen"],
                       "the owner's computer's own name still renames it")
    }

    /// A guest node's status, as the node reports it, with these peers online or not, and the tag each carries.
    private func status(_ backend: String = "Running", peers: [String: Bool], tags: [String: String] = [:]) throws -> TailnetStatus {
        let list = peers.map { host, online in
            #""\#(host)":{"DNSName":"\#(host).","Online":\#(online),"Tags":[\#(tags[host].map { "\"\($0)\"" } ?? "")]}"#
        }.joined(separator: ",")
        return try XCTUnwrap(TailnetStatus.decode(Data(#"{"BackendState":"\#(backend)","Peer":{\#(list)}}"#.utf8)))
    }

    func testAnAppNodeGoneFromThePeersIsNoLongerShared() throws {
        let hosts: Set<String> = [echo, notes]
        XCTAssertEqual(GuestProbe.absentHosts(hosts, in: try status(peers: [echo: true, notes: false])), [], "offline is still listed")
        XCTAssertEqual(GuestProbe.absentHosts(hosts, in: try status(peers: [echo: true])), [notes])
        XCTAssertNil(GuestProbe.absentHosts(hosts, in: try status(peers: [:])), "every app gone is a partial list, not a revoke")
        XCTAssertNil(GuestProbe.absentHosts(hosts, in: try status("Starting", peers: [echo: true])))

        var absence = PeerAbsence()
        for _ in 1..<PeerAbsence.pollsToEnd { XCTAssertEqual(absence.record([notes]), []) }
        XCTAssertEqual(absence.record([notes]), [notes], "missing for every poll of a few minutes")
        XCTAssertEqual(absence.record([notes]), [notes], "again while still missing, for a host skipped while being claimed")

        absence = PeerAbsence()
        for _ in 1..<PeerAbsence.pollsToEnd { _ = absence.record([notes]) }
        _ = absence.record([])
        XCTAssertEqual(absence.record([notes]), [], "back in the list starts over")
    }

    /// Echo Board's computer under the name Tailscale gives it after the owner renamed it.
    private let renamed = "echo-board-1.taildef456.ts.net"

    /// One poll of a guest node holding `apps`, as its peers-gone path runs it: the hosts of the
    /// apps it takes away.
    private func poll(_ absence: inout PeerAbsence, _ apps: [WebApp], in membership: Membership, status: TailnetStatus) -> [String] {
        let hosts = Set(apps.map { Discovery.normalizedHost($0.host) })
        guard let absent = GuestProbe.absentHosts(hosts, in: status) else { return [] }
        let slugs = Dictionary(uniqueKeysWithValues: apps.compactMap { app in app.slug.map { (Discovery.normalizedHost(app.host), $0) } })
        let gone = absence.record(absent, slugs: slugs, in: status)
        return GuestCleanup.revokedApps(in: membership, apps: apps, notInvited: gone).map(\.host)
    }

    /// The apps the poll count of polls with this status takes away.
    private func peersGone(_ apps: [WebApp], in membership: Membership, status: TailnetStatus) -> [String] {
        var absence = PeerAbsence()
        var gone: [String] = []
        for _ in 0..<PeerAbsence.pollsToEnd { gone = poll(&absence, apps, in: membership, status: status) }
        return gone
    }

    /// The owner renamed Echo Board's computer in Tailscale: its node keeps its tag under the
    /// new name, and the guest's access grant points at the tag, so the app stays.
    func testARenamedAppNodeKeepsItsApp() throws {
        let apps = [app(echo, in: "a", slug: "echo-board"), app(notes, in: "a", slug: "notes")]
        let now = try status(peers: [renamed: true, notes: true],
                             tags: [renamed: "tag:ovenlight-app-echo-board", notes: "tag:ovenlight-app-notes"])
        XCTAssertEqual(GuestProbe.absentHosts([echo, notes], in: now), [echo], "its old name left the peers")
        XCTAssertEqual(peersGone(apps, in: membership("a"), status: now), [])
    }

    /// Removed from Echo Board while keeping Notes, the guest's device is retagged, which takes
    /// Echo Board's node out of its peers under any name: the app goes.
    func testAGuestRemovedFromAnAppDropsIt() throws {
        let apps = [app(echo, in: "a", slug: "echo-board"), app(notes, in: "a", slug: "notes")]
        let retagged = try status(peers: [notes: true], tags: [notes: "tag:ovenlight-app-notes"])
        XCTAssertEqual(peersGone(apps, in: membership("a"), status: retagged), [echo])
    }

    /// An unpublished app's node is deleted, so no peer carries its tag. Another app's tag that
    /// only begins with it doesn't count.
    func testAnUnpublishedAppDrops() throws {
        let apps = [app(echo, in: "a", slug: "echo-board"), app(notes, in: "a", slug: "notes")]
        let other = "echo-board-2.taildef456.ts.net"
        let unpublished = try status(peers: [notes: true, other: true],
                                     tags: [notes: "tag:ovenlight-app-notes", other: "tag:ovenlight-app-echo-board-2"])
        XCTAssertEqual(peersGone(apps, in: membership("a"), status: unpublished), [echo])
    }

    /// A kept app waits out the poll count like any other: one list that misses its renamed
    /// node, as a reshare's new login or a moment's partial list, takes nothing. Its tag gone
    /// for good, as after the guest's removal, it goes after the poll count.
    func testAKeptAppSurvivesAPollThatMissesItsNode() throws {
        let apps = [app(echo, in: "a", slug: "echo-board"), app(notes, in: "a", slug: "notes")]
        let kept = try status(peers: [renamed: true, notes: true],
                              tags: [renamed: "tag:ovenlight-app-echo-board", notes: "tag:ovenlight-app-notes"])
        let missed = try status(peers: [notes: true], tags: [notes: "tag:ovenlight-app-notes"])
        var absence = PeerAbsence()
        for _ in 0...PeerAbsence.pollsToEnd { XCTAssertEqual(poll(&absence, apps, in: membership("a"), status: kept), []) }
        XCTAssertEqual(poll(&absence, apps, in: membership("a"), status: missed), [], "one poll without its node")
        for _ in 2..<PeerAbsence.pollsToEnd { XCTAssertEqual(poll(&absence, apps, in: membership("a"), status: missed), []) }
        XCTAssertEqual(poll(&absence, apps, in: membership("a"), status: missed), [echo], "missing for the poll count")
    }

    /// An app saved with no slug has no tag to look for: its host decides, as before.
    func testAnAppWithNoSlugGoesByItsHost() throws {
        let apps = [app(echo, in: "a"), app(notes, in: "a", slug: "notes")]
        let now = try status(peers: [renamed: true, notes: true],
                             tags: [renamed: "tag:ovenlight-app-echo-board", notes: "tag:ovenlight-app-notes"])
        XCTAssertEqual(peersGone(apps, in: membership("a"), status: now), [echo])
    }

    /// A guest's node checks the tags of its membership's apps: a host whose app's tag a peer
    /// carries counts as present, and one whose tag no peer carries goes after the poll count.
    @MainActor
    func testPeersGoneKeepsAnAppAPeerCarriesTheTagOf() async throws {
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "notes",
                                invite: UUID().uuidString, host: notes, name: "Notes", to: "Sam")
        let guests = GuestManager.shared
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        await guests.accept(invite)
        let membershipID = try XCTUnwrap(guests.membershipID(for: invite))
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        let coach = "coach.taildef456.ts.net"
        let kept = try XCTUnwrap(registry.addShared(name: "Echo Board", host: echo, slug: "echo-board", membershipID: membershipID, sharedBy: "Riley"))
        let dropped = try XCTUnwrap(registry.addShared(name: "Coach", host: coach, slug: "coach", membershipID: membershipID, sharedBy: "Riley"))
        let node = try XCTUnwrap(NodeManager.shared.guestNode(membershipID))
        XCTAssertEqual(node.guestSlugs(), [echo: "echo-board", coach: "coach"], "its apps', not the invite waiting")

        let now = try status(peers: [notes: true, renamed: true], tags: [notes: "tag:ovenlight-app-notes", renamed: "tag:ovenlight-app-echo-board"])
        var gone: [Set<String>] = []
        node.onPeersGone = { gone.append($0) }
        let nowhere = URLSessionConfiguration.ephemeral
        nowhere.proxyConfigurations = [MembershipNode.closedProxy]
        node.pretend(readyWith: URLSession(configuration: nowhere))
        for _ in 0..<PeerAbsence.pollsToEnd - 1 { node.pretend(peersPolled: now) }
        XCTAssertEqual(gone, [], "less than the poll count")
        node.pretend(peersPolled: now)
        XCTAssertEqual(gone, [[coach]], "only the app whose tag no peer carries")
        await registry.remove([kept.id, dropped.id])
        await guests.cancel(invite)
        await NodeManager.shared.removeGuest(membershipID)
    }

    /// A phone that joined under another name doesn't reach the new invite's host, so it
    /// claims through the owner's other apps it does reach, and at the invite's host last.
    func testAClaimGoesThroughAnotherAppOnlyWhenItsHostIsAbsent() throws {
        let coach = "coach.taildef456.ts.net"
        let invite = InviteLink(control: URL(string: "https://c.example")!, key: "k", owner: "Riley", app: "recipes",
                                invite: "i", host: "recipes.taildef456.ts.net", name: "Recipes", to: "Sam Lee")
        let apps = [notes, echo, "Coach.taildef456.ts.net.", "gone.taildef456.ts.net"]
        XCTAssertEqual(Claim.hosts(for: invite, apps: apps, in: try status(peers: [echo: false, notes: true, coach: true])),
                       [coach, notes, echo, invite.host], "online first, and none the node doesn't reach")
        XCTAssertEqual(Claim.hosts(for: invite, apps: apps, in: try status(peers: [echo: true, invite.host: false])), [invite.host],
                       "listed offline isn't absent")
        XCTAssertEqual(Claim.hosts(for: invite, apps: apps, in: try status(peers: [echo: true, invite.host: true])), [invite.host])
        XCTAssertEqual(Claim.hosts(for: invite, apps: [invite.host], in: try status(peers: [echo: true])), [invite.host], "no other app")
        XCTAssertEqual(Claim.hosts(for: invite, apps: apps, in: try status(peers: ["other.taildef456.ts.net": true])), [invite.host],
                       "no other app among the peers")
        XCTAssertEqual(Claim.hosts(for: invite, apps: apps, in: try status("Starting", peers: [echo: true])), [invite.host])
        XCTAssertEqual(Claim.hosts(for: invite, apps: apps, in: nil), [invite.host])
    }

    /// After a claim through another app, the app waits for its host to join the peers.
    func testAClaimThroughAnotherAppWaitsForItsHost() async throws {
        let before = try status(peers: [echo: true])
        let after = try status(peers: [echo: true, notes: false])
        var reads = 0
        let came = await Claim.waitForHost(notes, every: .milliseconds(1)) {
            reads += 1
            return reads == 1 ? nil : reads < 4 ? before : after
        }
        XCTAssertTrue(came, "listed, even offline")
        XCTAssertEqual(reads, 4)

        reads = 0
        let never = await Claim.waitForHost(notes, timeout: .milliseconds(10), every: .milliseconds(1)) {
            reads += 1
            return before
        }
        XCTAssertFalse(never)
        XCTAssertEqual(reads, 11, "once more at the timeout")
    }

    /// A sleeping computer's apps aren't probed, so their tiles say Offline at once rather
    /// than after every probe times out.
    func testAppsOnAComputerListedOfflineArentProbed() throws {
        let hosts = [echo, "Notes.taildef456.ts.net.", echo]
        func probed(_ peers: [String: Bool], onlineReported: Bool = true) throws -> [String] {
            GuestProbe.hostsToProbe(hosts, in: try status(peers: peers), onlineReported: onlineReported)
        }
        XCTAssertEqual(try probed([echo: true, notes: false]), [echo])
        XCTAssertEqual(try probed([echo: true]), [echo, notes], "one not listed yet is probed")
        XCTAssertEqual(GuestProbe.hostsToProbe(hosts, in: nil, onlineReported: true), [echo, notes])
        XCTAssertEqual(try probed([echo: false, notes: false]), [])

        // A network that never said a peer is online may just not tell this node: every app
        // is probed, as in 1.0.1, so ended access is still noticed.
        XCTAssertFalse(GuestProbe.reportsOnline(try status(peers: [echo: false, notes: false])))
        XCTAssertEqual(try probed([echo: false, notes: false], onlineReported: false), [echo, notes])
        XCTAssertTrue(GuestProbe.reportsOnline(try status(peers: [echo: true, notes: false])))
        XCTAssertEqual(Discovery.offlineHosts(["Echo-Board.taildef456.ts.net"], in: try status(peers: [echo: false])),
                       ["Echo-Board.taildef456.ts.net"])
    }

    func testGuestsNeverGetSignInOrOwnerApprovalCopy() {
        var shared = app(echo, in: "a")
        shared.sharedBy = "Riley"
        let login = NodeState.needsLogin(URL(string: "https://login.example/a")!)
        XCTAssertNil(NodeActionOverlay.action(for: login, app: shared, ownerEnabled: false))
        XCTAssertNil(NodeActionOverlay.action(for: .idle, app: shared, ownerEnabled: false))
        XCTAssertNil(NodeActionOverlay.action(for: .awaitingApproval, app: shared, ownerEnabled: true))
        let own = app("coach.tailabc123.ts.net", in: nil)
        XCTAssertEqual(NodeActionOverlay.action(for: login, app: own, ownerEnabled: true), .signIn)
        XCTAssertEqual(NodeActionOverlay.action(for: .idle, app: own, ownerEnabled: false), .signIn)
        XCTAssertEqual(NodeActionOverlay.action(for: .awaitingApproval, app: own, ownerEnabled: true), .ownerApproval)
    }

    /// Over a copy, sign-in, approval and a stuck node still get their screen, since no looking
    /// for the computer gets past them, but another failed node doesn't: the copy's Try Again
    /// restarts it.
    func testSignInAndApprovalShowOverACopy() {
        let own = app("coach.tailabc123.ts.net", in: nil)
        let login = NodeState.needsLogin(URL(string: "https://login.example/a")!)
        XCTAssertEqual(NodeActionOverlay.action(for: login, app: own, ownerEnabled: true, overPage: true), .signIn)
        XCTAssertEqual(NodeActionOverlay.action(for: .awaitingApproval, app: own, ownerEnabled: true, overPage: true), .ownerApproval)
        XCTAssertNil(NodeActionOverlay.action(for: .failed("Ovenlight lost its connection."), app: own, ownerEnabled: true, overPage: true))
        XCTAssertEqual(NodeActionOverlay.action(for: .failed(ConnectionCopy.stuck), app: own, ownerEnabled: true, overPage: true),
                       .failed(ConnectionCopy.stuck))
        XCTAssertEqual(NodeActionOverlay.action(for: .failed("Ovenlight lost its connection."), app: own, ownerEnabled: true),
                       .failed("Ovenlight lost its connection."))
    }

    /// With owner mode off and no sign-in, as after Stop Using My Own Computers, one of the owner's
    /// apps asks for the sign-in: a name on a tailnet goes through the owner's node, and any other
    /// name, refused, takes the owner's node's screen. Only on a tailnet known is it on another account.
    func testAnOwnersAppBeforeTheirSignInAsksForIt() {
        let owner = "owner"
        let onTailnet = app("coach.tailabc123.ts.net", in: nil)
        XCTAssertEqual(Routing.node(for: onTailnet, owner: owner, ownerSuffix: nil) { _ in "guest" }, owner)
        let elsewhere = app("house-guide.example.internal", in: nil)
        XCTAssertNil(Routing.node(for: elsewhere, owner: owner, ownerSuffix: nil) { _ in "guest" }, "refused")
        XCTAssertEqual(Routing.route(host: "house-guide.example.internal", ownerSuffix: nil), .refused)
        XCTAssertEqual(NodeActionOverlay.coverNode(nil, owner: owner, app: elsewhere, refused: true, ownerSuffix: nil), owner)
        XCTAssertEqual(NodeActionOverlay.action(for: .idle, app: elsewhere, ownerEnabled: false), .signIn)
        XCTAssertNil(NodeActionOverlay.coverNode(nil, owner: owner, app: elsewhere, refused: true, ownerSuffix: "tailabc123.ts.net"),
                     "on another account")
        var shared = app("echo.tailabc123.ts.net", in: "a")
        shared.sharedBy = "Riley"
        XCTAssertNil(NodeActionOverlay.coverNode(nil, owner: owner, app: shared, refused: true, ownerSuffix: nil), "a guest's")
        XCTAssertEqual(NodeActionOverlay.coverNode("guest", owner: owner, app: onTailnet, refused: false, ownerSuffix: nil), "guest", "its own")
    }

    /// A live page that loaded gets the node's screen for sign-in, approval and a stuck node, as
    /// its copy does, since its calls' look ends at them. Another failure stays quiet, for the
    /// page's own Can't reach, and a load error says its own.
    func testTheNodesScreenCoversALoadedLivePage() {
        let own = app("coach.tailabc123.ts.net", in: nil)
        let login = NodeState.needsLogin(URL(string: "https://login.example/a")!)
        func cover(_ state: NodeState, loadError: String? = nil) -> NodeActionOverlay.Action? {
            NodeActionOverlay.cover(for: state, app: own, ownerEnabled: true, loaded: true, loadError: loadError)
        }
        XCTAssertEqual(cover(login), .signIn, "a live page whose node needs sign-in says nothing")
        XCTAssertEqual(cover(.awaitingApproval), .ownerApproval)
        XCTAssertEqual(cover(.failed(ConnectionCopy.stuck)), .failed(ConnectionCopy.stuck))
        XCTAssertNil(cover(.failed("x")))
        XCTAssertNil(cover(.ready))
        XCTAssertNil(cover(login, loadError: "x"))
        XCTAssertEqual(NodeActionOverlay.cover(for: .failed("x"), app: own, ownerEnabled: true, loaded: false, loadError: nil), .failed("x"))
    }

    /// The page is out of reach, for VoiceOver too, under each cover: the node's screen over a
    /// page that shows, a load error over one, and the placeholder before one shows. Only a
    /// page that shows with neither is in reach.
    func testEachCoverTakesThePageOutOfReach() {
        XCTAssertTrue(NodeActionOverlay.covers(nodeAction: .signIn, pageShows: true, loadError: nil), "the node's screen")
        XCTAssertTrue(NodeActionOverlay.covers(nodeAction: nil, pageShows: true, loadError: "x"), "a load error")
        XCTAssertTrue(NodeActionOverlay.covers(nodeAction: nil, pageShows: false, loadError: nil), "the placeholder")
        XCTAssertFalse(NodeActionOverlay.covers(nodeAction: nil, pageShows: true, loadError: nil))
    }
}

final class GuestSilenceTests: XCTestCase {
    func testRestartsAfterSilentLooksThenBacksOff() {
        var silence = GuestSilence()
        let hosts = ["two-nights.example.ts.net"]
        func looksUntilRestart() -> Int {
            var n = 0
            repeat { n += 1 } while !silence.record(probed: hosts, reachable: false)
            return n
        }
        XCTAssertEqual(looksUntilRestart(), GuestSilence.firstRestart)
        XCTAssertEqual(looksUntilRestart(), GuestSilence.firstRestart * 2)
        for _ in 0..<10 { _ = looksUntilRestart() }
        XCTAssertEqual(looksUntilRestart(), GuestSilence.maxGap)
    }

    /// A pull that hears nothing isn't counted, however often the person pulls; one that hears
    /// an answer still starts over.
    func testAPullIsntCountedAsALook() {
        var silence = GuestSilence()
        let hosts = ["two-nights.example.ts.net"]
        for _ in 1..<GuestSilence.firstRestart { XCTAssertFalse(silence.record(probed: hosts, reachable: false)) }
        for _ in 0..<10 { XCTAssertFalse(silence.record(probed: hosts, reachable: false, pulled: true), "a pull counted") }
        XCTAssertTrue(silence.record(probed: hosts, reachable: false), "the pulls reset the count")
        for _ in 1..<GuestSilence.firstRestart { XCTAssertFalse(silence.record(probed: hosts, reachable: false)) }
        XCTAssertFalse(silence.record(probed: hosts, reachable: true, pulled: true))
        for _ in 1..<GuestSilence.firstRestart { XCTAssertFalse(silence.record(probed: hosts, reachable: false)) }
    }

    /// A pull moves neither the clock the automatic looks run from nor the stale clocks, so
    /// pulling again and again can't put off the looks a silent guest's restart counts, or the
    /// restart a stale node is owed. Coming back to the front resets the stale clocks.
    @MainActor
    func testAPullLeavesTheAutomaticClocksRunning() async throws {
        let node = MembershipNode(id: "pull-clock-test") { nil }
        node.pretend(readyWith: StubProtocol.session())
        await node.rediscover()
        let automatic = try XCTUnwrap(node.lastProbe)
        try await Task.sleep(for: .milliseconds(20))
        await node.rediscover(pulled: true)
        XCTAssertEqual(node.lastProbe, automatic, "a pull put off the automatic looks")

        let owner = NodeManager.shared.owner
        var outOfPoll = StaleNode()
        _ = outOfPoll.polled(outOfMapPoll: true, canHear: true, now: .now)
        owner.pretend(stale: outOfPoll)
        defer { owner.pretend(stale: StaleNode()) }
        await NodeManager.shared.didBecomeActive(pulled: true)
        XCTAssertEqual(owner.staleClocks, outOfPoll, "a pull reset the stale clocks")
        await NodeManager.shared.didBecomeActive()
        XCTAssertEqual(owner.staleClocks, StaleNode())
    }

    func testAnAnswerOrNothingOnlineNeverRestarts() {
        var silence = GuestSilence()
        let hosts = ["two-nights.example.ts.net"]
        for _ in 1..<GuestSilence.firstRestart { XCTAssertFalse(silence.record(probed: hosts, reachable: false)) }
        XCTAssertFalse(silence.record(probed: hosts, reachable: true), "an answer starts over")
        for _ in 1..<GuestSilence.firstRestart { XCTAssertFalse(silence.record(probed: hosts, reachable: false)) }
        for _ in 0..<10 { XCTAssertFalse(silence.record(probed: [], reachable: false), "asleep computers aren't silence") }
        XCTAssertTrue(silence.record(probed: hosts, reachable: false))
    }
}

/// Nothing Ovenlight stores goes into an iPhone backup, so a restored iPhone starts clean as an
/// Android phone does.
@MainActor
final class BackupTests: XCTestCase {
    /// After launch each folder Ovenlight and WebKit keep its data in reports itself excluded, and
    /// an app's own web data lands in one of them.
    func testNothingOvenlightStoresGoesIntoABackup() async throws {
        let library = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask)[0]
        let id = UUID()
        addTeardownBlock { try? await WKWebsiteDataStore.remove(forIdentifier: id) }
        let cookie = try XCTUnwrap(HTTPCookie(properties: [.domain: "recipes.tailabc123.ts.net", .path: "/", .name: "a", .value: "b",
                                                           .expires: Date.now.addingTimeInterval(3600)]))
        await WKWebsiteDataStore(forIdentifier: id).httpCookieStore.setCookie(cookie)
        // WebsiteDataStore/<id> in Library/WebKit, a folder named for the app between them on the simulator.
        let webKit = library.appendingPathComponent("WebKit", isDirectory: true)
        func made() -> Bool {
            (FileManager.default.subpaths(atPath: webKit.path) ?? []).contains { $0.lowercased().hasSuffix("websitedatastore/" + id.uuidString.lowercased()) }
        }
        for _ in 0..<50 where !made() { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(made(), "an app's web data store isn't in Library/WebKit")
        for folder in ["Application Support", "WebKit", "Cookies", "HTTPStorages"] {
            let values = try? library.appendingPathComponent(folder, isDirectory: true).resourceValues(forKeys: [.isExcludedFromBackupKey])
            XCTAssertEqual(values?.isExcludedFromBackup, true, folder)
        }
    }
}

@MainActor
final class StaleNodeTests: XCTestCase {
    private let host = "recipes.tailabc123.ts.net"
    private let start = ContinuousClock.now

    private func at(_ seconds: Int) -> ContinuousClock.Instant { start + .seconds(seconds) }

    /// A poll at `seconds`, out of its map poll unless `out` is false, then the look the node
    /// runs when `needsLook` asks for one, which hears no computer.
    private func poll(_ stale: inout StaleNode, out: Bool = true, canHear: Bool = true, at seconds: Int) -> Bool {
        let restarts = stale.polled(outOfMapPoll: out, canHear: canHear, now: at(seconds))
        if stale.needsLook { stale.looked(answered: false) }
        return restarts
    }

    /// Six polls in a row out of its map poll, a minute, restart the node; one back in it
    /// starts the count over.
    func testANodeOutOfItsMapPollRestartsAfterAMinute() {
        var stale = StaleNode()
        var n = 0
        func poll(out: Bool = true) -> Bool {
            n += 1
            return self.poll(&stale, out: out, at: n * 10)
        }
        for _ in 1...5 { XCTAssertFalse(poll()) }
        XCTAssertFalse(poll(out: false), "back in its poll")
        for _ in 1...5 { XCTAssertFalse(poll()) }
        XCTAssertTrue(poll())
    }

    /// Away from the front or with no network, a node out of its map poll says nothing: the
    /// count starts over, as it does when Ovenlight comes back to the front.
    func testTheCountStartsOverWhenTheAppLeavesTheFrontOrLosesItsNetwork() async {
        var stale = StaleNode()
        var n = 0
        func poll(canHear: Bool = true) -> Bool {
            n += 1
            return self.poll(&stale, canHear: canHear, at: n * 10)
        }
        for _ in 0..<60 { XCTAssertFalse(poll(canHear: false), "away or offline") }
        for _ in 1...5 { XCTAssertFalse(poll()) }
        XCTAssertFalse(poll(canHear: false))
        for _ in 1...5 { XCTAssertFalse(poll()) }
        stale.reset()
        for _ in 1...5 { XCTAssertFalse(poll()) }
        XCTAssertTrue(poll())

        // A node's polls away from the front, then in front with no network.
        let node = readyNode("stale-node-test")
        node.isInFront = { false }
        for _ in 1...12 { await node.pretend(polled: status(inMapPoll: false)) }
        node.isInFront = { true }
        NetworkPath.shared.pretend(satisfied: false)
        for _ in 1...12 { await node.pretend(polled: status(inMapPoll: false)) }
        for _ in 0..<5 { await Task.yield() }
        try? await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(node.state, .ready, "restarted away from the front or offline")
    }

    /// One stale restart per node every ten minutes, counted from the one that ran.
    func testStaleRestartsAreTenMinutesApart() {
        var stale = StaleNode()
        for second in stride(from: 10, through: 50, by: 10) { XCTAssertFalse(poll(&stale, at: second)) }
        XCTAssertTrue(poll(&stale, at: 60))
        stale.restarted(now: at(60))
        stale.reset()
        for second in stride(from: 70, through: 650, by: 10) {
            XCTAssertFalse(poll(&stale, at: second), "out of its poll again at \(second) s")
        }
        XCTAssertFalse(poll(&stale, at: 659))
        XCTAssertTrue(poll(&stale, at: 660))
    }

    /// A look that answered holds off the restart until a later look hears no computer, as a
    /// failed app open brings: the next poll then restarts the node.
    func testAMissedLookAfterOneThatAnsweredRestartsTheNode() {
        var stale = StaleNode()
        for second in stride(from: 10, through: 50, by: 10) {
            XCTAssertFalse(stale.polled(outOfMapPoll: true, canHear: true, now: at(second)))
        }
        stale.looked(answered: true)
        for second in stride(from: 60, through: 120, by: 10) {
            XCTAssertFalse(poll(&stale, at: second), "restarted after a look that answered at \(second) s")
        }
        stale.looked(answered: false)
        XCTAssertTrue(poll(&stale, at: 130), "no restart after a missed look")
    }

    /// A restart refused, as during a Sign Out, takes no turn: the next poll out of the map poll
    /// restarts the node.
    func testARefusedStaleRestartKeepsItsSlot() async {
        var stale = StaleNode()
        for second in stride(from: 10, through: 50, by: 10) { XCTAssertFalse(poll(&stale, at: second)) }
        XCTAssertTrue(poll(&stale, at: 60))
        XCTAssertTrue(poll(&stale, at: 70), "a refused restart took a turn")

        let key = NodeManager.signOutPendingKey
        let pending = UserDefaults.standard.object(forKey: key)
        addTeardownBlock { UserDefaults.standard.set(pending, forKey: key) }
        let node = readyNode(Membership.ownerID)
        let outOfPoll = status(inMapPoll: false)
        UserDefaults.standard.set(true, forKey: key)
        for _ in 1...7 { await node.pretend(polled: outOfPoll) }
        for _ in 0..<5 { await Task.yield() }
        try? await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(node.state, .ready, "restarted during a Sign Out")
        UserDefaults.standard.set(false, forKey: key)
        await node.pretend(polled: outOfPoll)
        for _ in 0..<30 where node.state == .ready { try? await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNotEqual(node.state, .ready, "the refused restart kept its turn")
    }

    /// A node out of its map poll whose computers still answer, as in an outage of Tailscale's
    /// coordination servers, keeps working on the map it holds: no restart, the owner's or a
    /// guest's.
    func testAStaleNodeWhoseComputersAnswerIsLeftAlone() async {
        WhoamiProtocol.answers[host] = (200, Data(#"{"name":"Recipe Box","version":1}"#.utf8))
        addTeardownBlock { WhoamiProtocol.answers = [:] }
        let answering = URLSessionConfiguration.ephemeral
        answering.protocolClasses = [WhoamiProtocol.self]
        for id in [Membership.ownerID, "stale-node-test"] {
            let node = readyNode(id)
            node.pretend(readyWith: URLSession(configuration: answering))
            var t = start
            node.now = { t }
            for _ in 1...120 {
                await node.pretend(polled: status(inMapPoll: false))
                t += .seconds(10)
            }
            for _ in 0..<5 { await Task.yield() }
            try? await Task.sleep(for: .milliseconds(300))
            XCTAssertEqual(node.state, .ready, "\(id): restarted while its computers answer")
        }
    }

    /// A node out of its map poll whose computers stopped answering, the stuck node a restart
    /// cures, restarts at its sixth poll out of it, a minute, though no look had heard them since
    /// it left: the owner's and a guest's.
    func testAStaleNodeWhoseComputersDontAnswerRestartsAfterAMinute() async {
        for id in [Membership.ownerID, "stale-node-test"] {
            let node = readyNode(id)
            for _ in 1...5 { await node.pretend(polled: status(inMapPoll: false)) }
            for _ in 0..<5 { await Task.yield() }
            try? await Task.sleep(for: .milliseconds(300))
            XCTAssertEqual(node.state, .ready, "\(id): restarted before a minute")
            await node.pretend(polled: status(inMapPoll: false))
            for _ in 0..<30 where node.state == .ready { try? await Task.sleep(for: .milliseconds(100)) }
            XCTAssertNotEqual(node.state, .ready, "\(id): not restarted at its sixth poll")
        }
    }

    /// A stale restart's log reads a handshake's age as Go writes its time, and none for Go's
    /// zero time.
    func testAStaleRestartReadsTheHandshakesAge() throws {
        let now = try XCTUnwrap(ISO8601DateFormatter().date(from: "2026-11-07T22:00:00Z"))
        XCTAssertEqual(StaleSigns.age(of: "2026-11-07T21:58:30.123456789Z", now: now), 90)
        XCTAssertEqual(StaleSigns.age(of: "2026-11-07T16:59:00-05:00", now: now), 60)
        XCTAssertNil(StaleSigns.age(of: "0001-01-01T00:00:00Z", now: now))
        XCTAssertNil(StaleSigns.age(of: nil, now: now))
    }

    /// The node's status, `host` the owner's computer listed online, the node in its map poll or out of it.
    private func status(inMapPoll: Bool) -> TailnetStatus {
        TailnetStatus.decode(Data(#"{"BackendState":"Running","CurrentTailnet":{"Name":"example.com","MagicDNSSuffix":"tailabc123.ts.net"},"Self":{"DNSName":"phone.tailabc123.ts.net.","Online":\#(inMapPoll),"UserID":1},"Peer":{"p0":{"DNSName":"\#(host).","Online":true,"UserID":1}}}"#.utf8))!
    }

    /// A ready node that reaches nothing, in front with a network, in its map poll.
    private func readyNode(_ id: String) -> MembershipNode {
        let node = MembershipNode(id: id) { nil }
        let nowhere = URLSessionConfiguration.ephemeral
        nowhere.proxyConfigurations = [MembershipNode.closedProxy]
        node.pretend(readyWith: URLSession(configuration: nowhere))
        node.pretend(status: status(inMapPoll: true))
        node.isInFront = { true }
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        // A guest's network that has listed a peer online is believed when it lists one offline.
        UserDefaults.standard.set(true, forKey: "onlineReported.\(id)")
        addTeardownBlock { UserDefaults.standard.removeObject(forKey: "onlineReported.\(id)") }
        if id != Membership.ownerID { node.guestHosts = { [self.host] } }
        return node
    }

    /// A computer that doesn't answer, asleep while a live map poll still lists it online, as
    /// Keep Warm's openings meet it, restarts no node for ten minutes of misses, the owner's or a
    /// guest's.
    func testAReadyNodeLeavesAnAsleepComputerAlone() async {
        for id in [Membership.ownerID, "stale-node-test"] {
            let node = readyNode(id)
            let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(host)/")!)
            var t = start
            node.now = { t }
            for _ in 0...60 {
                let reach = await node.canReach(app)
                XCTAssertEqual(reach, .unreachable)
                await node.pretend(polled: status(inMapPoll: true))
                t += .seconds(10)
            }
            for _ in 0..<5 { await Task.yield() }
            XCTAssertEqual(node.state, .ready, "\(id): restarted for an asleep computer")
        }
    }
}

final class FeedbackTests: XCTestCase {
    func testBuildsThePayloadTheConnectorExpects() throws {
        let png = Data([0x89, 0x50, 0x4E, 0x47])
        let payload = try FeedbackPayload.make(note: "  the button overlaps \n", pageURL: URL(string: "https://e.ts.net/page"), png: png)
        let json = try JSONSerialization.jsonObject(with: JSONEncoder().encode(payload)) as? [String: String]
        XCTAssertEqual(json, ["note": "the button overlaps", "pageUrl": "https://e.ts.net/page", "screenshotPngBase64": "iVBORw=="])

        let noteOnly = try FeedbackPayload.make(note: "hi", pageURL: nil, png: nil)
        let keys = try JSONSerialization.jsonObject(with: JSONEncoder().encode(noteOnly)) as? [String: String]
        XCTAssertEqual(keys, ["note": "hi", "pageUrl": ""], "no screenshot key at all")
    }

    /// A note of only what the connector strips is empty, as the connector would find it.
    func testAFeedbackNoteOfStrippedCharactersIsEmpty() {
        XCTAssertThrowsError(try FeedbackPayload.make(note: "\u{202A}", pageURL: nil, png: nil)) {
            XCTAssertEqual($0 as? FeedbackPayload.Problem, .empty)
        }
        XCTAssertEqual(try FeedbackPayload.make(note: " \u{2066}Soup\u{0}\n\tbowls\u{2069}", pageURL: nil, png: nil).note, "Soup\n\tbowls")
    }

    /// A fragment can hold what the page keeps from its server, such as a share link's key. The
    /// query goes too, as the connector drops it, so a long one doesn't lose the page.
    func testTheAddressGoesWithoutItsFragment() throws {
        let payload = try FeedbackPayload.make(note: "hi", pageURL: URL(string: "https://e.ts.net/p?a=1#key=secret"), png: nil)
        XCTAssertEqual(payload.pageUrl, "https://e.ts.net/p")
        let long = try FeedbackPayload.make(note: "hi", pageURL: URL(string: "https://e.ts.net/p?" + String(repeating: "q", count: 2100)), png: nil)
        XCTAssertEqual(long.pageUrl, "https://e.ts.net/p")
    }

    func testRefusesWhatTheConnectorWould() {
        XCTAssertThrowsError(try FeedbackPayload.make(note: "  ", pageURL: nil, png: nil)) { XCTAssertEqual($0 as? FeedbackPayload.Problem, .empty) }
        XCTAssertThrowsError(try FeedbackPayload.make(note: String(repeating: "é", count: 4001), pageURL: nil, png: nil)) {
            XCTAssertEqual($0 as? FeedbackPayload.Problem, .noteTooLong)
        }
        XCTAssertThrowsError(try FeedbackPayload.make(note: "", pageURL: nil, png: Data(count: FeedbackPayload.maxScreenshot + 1))) {
            XCTAssertEqual($0 as? FeedbackPayload.Problem, .screenshotTooLarge)
        }
        XCTAssertNoThrow(try FeedbackPayload.make(note: "", pageURL: nil, png: Data(count: 10)), "a screenshot alone is fine")
        let long = URL(string: "https://e.ts.net/" + String(repeating: "a", count: 3000))
        XCTAssertEqual(try FeedbackPayload.make(note: "x", pageURL: long, png: nil).pageUrl, "", "an overlong page URL is dropped")
    }

    func testShrinksLargeScreenshotsUnderTheLimit() throws {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 3
        let image = UIGraphicsImageRenderer(size: CGSize(width: 400, height: 800), format: format).image { context in
            for y in stride(from: 0, to: 800, by: 2) {
                UIColor(hue: CGFloat(y) / 800, saturation: 1, brightness: 1, alpha: 1).setFill()
                context.fill(CGRect(x: CGFloat(y % 7), y: CGFloat(y), width: 400, height: 1))
            }
        }
        let full = try XCTUnwrap(FeedbackPayload.png(from: image, limit: .max))
        let limited = try XCTUnwrap(FeedbackPayload.png(from: image, limit: full.count - 1))
        XCTAssertLessThan(limited.count, full.count)
    }

    /// The wait for Sent ends once VoiceOver has said Sent's words, not another announcement's,
    /// and a while after it was cut off saying them. The sheet's choice to wait is not covered.
    @MainActor
    func testTheWaitForSentEndsOnlyOnceVoiceOverHasSaidIt() async throws {
        func finished(_ text: String, _ said: Bool) {
            NotificationCenter.default.post(name: UIAccessibility.announcementDidFinishNotification, object: nil, userInfo: [
                UIAccessibility.announcementStringValueUserInfoKey: text, UIAccessibility.announcementWasSuccessfulUserInfoKey: said,
            ])
        }
        let sent = "Sent. Riley sees it."
        let wait = FeedbackSheet.announcementEnds(of: sent)
        var closed = false
        Task { await wait.value; closed = true }
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertFalse(closed, "still being said")
        finished("Something else", true)
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertFalse(closed, "another announcement ended")
        finished(sent, true)
        await wait.value
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertTrue(closed)

        let cut = FeedbackSheet.announcementEnds(of: sent)
        var cutClosed = false
        Task { await cut.value; cutClosed = true }
        finished(sent, false)
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertFalse(cutClosed, "cut off, it shows as long as without VoiceOver")
        await cut.value
        let capped = FeedbackSheet.announcementEnds(of: sent, cap: .milliseconds(100))
        await capped.value
    }

    /// A page opened again while the cancelled load of the one before is still out gets its
    /// screenshot from that load. One that went keeps nothing, marks nothing failed, and leaves
    /// the next load free to fetch. A fetch that ended with the page that went, as a real one
    /// does, leaves the page open now to fetch it itself, not to say it couldn't load.
    @MainActor
    func testAScreenshotAskedForAgainComesFromTheLoadStillOut() async throws {
        let png = try XCTUnwrap(UIGraphicsImageRenderer(size: CGSize(width: 40, height: 30)).image { context in
            UIColor.orange.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 40, height: 30))
        }.pngData())
        var replies: [CheckedContinuation<Data?, Never>] = []
        let shots = ScreenshotCache { _, _ in await withCheckedContinuation { replies.append($0) } }
        let machine = OwnerSharing.Machine(adminHost: "notes.t.ts.net", apps: [])
        func open(_ count: Int) async -> Task<Void, Never> {
            let page = Task { await shots.load("f1", .screen, from: machine) }
            while replies.count < count { await Task.yield() }
            return page
        }
        func settle() async { for _ in 0..<50 { await Task.yield() } }

        let gone = await open(1)
        gone.cancel()
        let now = Task { await shots.load("f1", .screen, from: machine) }
        await settle()
        replies[0].resume(returning: png)
        await gone.value
        await now.value
        XCTAssertNotNil(shots.image("f1", .screen), "the page open now")

        shots.drop("f1", .screen)
        let closed = await open(2)
        closed.cancel()
        let again = Task { await shots.load("f1", .screen, from: machine) }
        await settle()
        again.cancel()
        await again.value
        replies[1].resume(returning: png)
        await closed.value
        XCTAssertNil(shots.image("f1", .screen), "opened again and gone again")
        XCTAssertFalse(shots.failed("f1", .screen))

        let next = await open(3)
        replies[2].resume(returning: png)
        await next.value
        XCTAssertNotNil(shots.image("f1", .screen))

        shots.drop("f1", .screen)
        let ended = await open(4)
        ended.cancel()
        let after = Task { await shots.load("f1", .screen, from: machine) }
        await settle()
        replies[3].resume(returning: nil)
        await ended.value
        XCTAssertFalse(shots.failed("f1", .screen), "its fetch ended with the page that went")
        await settle()
        XCTAssertEqual(replies.count, 5, "the page open now fetches it itself")
        guard replies.count == 5 else { return }
        replies[4].resume(returning: png)
        await after.value
        XCTAssertNotNil(shots.image("f1", .screen))
        XCTAssertFalse(shots.failed("f1", .screen))
    }

    /// A page that goes takes its ask with it, for a thumbnail too: a row that asked again while
    /// the first row's load was out, both gone as that fetch ends, marks nothing failed, and the
    /// next row fetches it.
    @MainActor
    func testAThumbnailAskedForAgainByARowThatWentMarksNothingFailed() async throws {
        let png = try XCTUnwrap(UIGraphicsImageRenderer(size: CGSize(width: 40, height: 30)).image { context in
            UIColor.orange.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 40, height: 30))
        }.pngData())
        var replies: [CheckedContinuation<Data?, Never>] = []
        let shots = ScreenshotCache { _, _ in await withCheckedContinuation { replies.append($0) } }
        let machine = OwnerSharing.Machine(adminHost: "notes.t.ts.net", apps: [])
        let first = Task { await shots.load("f1", .thumbnail, from: machine) }
        while replies.isEmpty { await Task.yield() }
        let again = Task { await shots.load("f1", .thumbnail, from: machine) }
        for _ in 0..<50 { await Task.yield() }
        first.cancel()
        again.cancel()
        await again.value
        replies[0].resume(returning: png)
        await first.value
        XCTAssertFalse(shots.failed("f1", .thumbnail), "both rows went")
        XCTAssertNil(shots.image("f1", .thumbnail))

        let next = Task { await shots.load("f1", .thumbnail, from: machine) }
        while replies.count < 2 { await Task.yield() }
        replies[1].resume(returning: png)
        await next.value
        XCTAssertNotNil(shots.image("f1", .thumbnail), "the next row's")
        XCTAssertEqual(replies.count, 2)

        // A row that goes as the load ends, before its own task runs again, counts as gone.
        shots.drop("f1", .thumbnail)
        let starter = Task { await shots.load("f1", .thumbnail, from: machine) }
        while replies.count < 3 { await Task.yield() }
        let late = Task { await shots.load("f1", .thumbnail, from: machine) }
        for _ in 0..<50 { await Task.yield() }
        starter.cancel()
        replies[2].resume(returning: png)
        // The starter takes its reply and decodes it, then waits behind this test for its turn.
        for _ in 0..<5 { await Task.yield() }
        Thread.sleep(forTimeInterval: 0.3)
        late.cancel()
        await late.value
        await starter.value
        XCTAssertNil(shots.image("f1", .thumbnail), "kept for a row that went")
        XCTAssertFalse(shots.failed("f1", .thumbnail))
    }

    /// One Face ID prompt at a time: a second tap while it's up asks nothing and does nothing,
    /// so each change can show it's under way only once the owner said yes.
    @MainActor
    func testASecondOwnerConfirmWhileOneAsksIsRefused() async {
        let evaluate = OwnerAuth.evaluate
        defer { OwnerAuth.evaluate = evaluate }
        var asked = 0
        var answer: CheckedContinuation<Bool, Never>?
        OwnerAuth.evaluate = { _ in
            asked += 1
            if asked > 1 { return true }
            return await withCheckedContinuation { answer = $0 }
        }
        let first = Task { await OwnerAuth.confirm("Remove Sam") }
        while answer == nil { await Task.yield() }
        let second = await OwnerAuth.confirm("Remove Sam")
        answer?.resume(returning: true)
        let confirmed = await first.value
        XCTAssertEqual([confirmed, second], [true, false])
        XCTAssertEqual(asked, 1)
    }

    func testScreenshotsAreDecodedSmall() throws {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let image = UIGraphicsImageRenderer(size: CGSize(width: 3000, height: 2000), format: format).image { context in
            UIColor.orange.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 3000, height: 2000))
        }
        let png = try XCTUnwrap(image.pngData())
        let thumbnail = try XCTUnwrap(Screenshot.image(from: png, maxPixels: ScreenshotCache.Size.thumbnail.rawValue))
        XCTAssertEqual(thumbnail.cgImage.map { [$0.width, $0.height] }, [240, 160])
        XCTAssertNil(Screenshot.image(from: Data("not an image".utf8), maxPixels: 240))
    }

    /// The Feedback count is what came after the newest item an inbox last showed, so it
    /// says something arrived rather than an all-time total.
    func testTheFeedbackCountShowsOnlyNewOnes() {
        let t0 = Date(timeIntervalSince1970: 1_790_000_000)
        let items = [0, 60, 120].map { AdminFeedback(id: "f\($0)", at: t0.addingTimeInterval(Double($0)), app: "coach", from: "Sam",
                                                     role: "guest", note: "hi") }
        XCTAssertEqual(FeedbackInbox.unseen(items, seenUntil: 0), 3, "an inbox never opened")
        XCTAssertEqual(FeedbackInbox.unseen(items, seenUntil: t0.addingTimeInterval(60).timeIntervalSince1970), 1)
        XCTAssertEqual(FeedbackInbox.unseen(items, seenUntil: t0.addingTimeInterval(120).timeIntervalSince1970), 0, "no number")

        // An inbox moves the mark to its newest item; one app's inbox only while no other
        // app has feedback from before that newest no one has seen.
        let newest = t0.addingTimeInterval(120).timeIntervalSince1970
        let notes = AdminFeedback(id: "n", at: t0.addingTimeInterval(30), app: "notes", from: "Kim", role: "guest", note: "hey")
        XCTAssertEqual(FeedbackInbox.seenUntil(0, showing: items + [notes], leavingOut: []), newest, "the full inbox")
        XCTAssertEqual(FeedbackInbox.seenUntil(0, showing: items, leavingOut: [notes]), 0, "Notes' is still new")
        XCTAssertEqual(FeedbackInbox.seenUntil(notes.at.timeIntervalSince1970, showing: items, leavingOut: [notes]), newest)
        let later = AdminFeedback(id: "l", at: t0.addingTimeInterval(180), app: "notes", from: "Kim", role: "guest", note: "again")
        XCTAssertEqual(FeedbackInbox.seenUntil(0, showing: items, leavingOut: [later]), newest, "Notes' newer one stays counted")
        XCTAssertEqual(FeedbackInbox.seenUntil(newest, showing: items, leavingOut: []), newest, "never back")
    }

    /// A group joiner can type any name: one that reads as "You" is marked as a guest's, so it
    /// never reads as the owner's own feedback.
    func testAGuestNamedYouDoesntReadAsTheOwner() {
        let at = Date(timeIntervalSince1970: 1_790_000_000)
        func item(_ from: String, _ role: String) -> AdminFeedback {
            AdminFeedback(id: from, at: at, app: "book-club", from: from, role: role, note: "hi")
        }
        XCTAssertEqual(FeedbackInbox.who(item("you", "guest")), "you (guest)")
        XCTAssertEqual(FeedbackInbox.who(item("YOU", "guest")), "YOU (guest)")
        XCTAssertEqual(FeedbackInbox.who(item("You\u{200B}", "guest")), "You\u{200B} (guest)")
        XCTAssertEqual(FeedbackInbox.who(item("Y\u{FE0F}ou\n", "guest")), "Y\u{FE0F}ou\n (guest)")
        XCTAssertEqual(FeedbackInbox.who(item("Dimitri", "owner")), "You")
        XCTAssertEqual(FeedbackInbox.who(item("Sam", "guest")), "Sam")
    }

    func testAnswers() {
        XCTAssertEqual(FeedbackResult.interpret(status: 200, body: Data(#"{"id":"a1"}"#.utf8)), .sent)
        XCTAssertEqual(FeedbackResult.interpret(status: 429, body: Data()), .failed(ConnectionCopy.feedbackTooMany))
        XCTAssertEqual(FeedbackResult.interpret(status: 400, body: Data(#"{"error":"the screenshot must be a PNG"}"#.utf8)),
                       .failed("The screenshot must be a PNG."))
    }
}

final class AdminAPITests: XCTestCase {
    /// The connector's own examples of everything Ovenlight reads (connector/wire.go writes
    /// them): each must decode in full, and a new one needs a line here.
    func testDecodesEveryGoldenFileFromTheConnector() throws {
        let wire = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("connector/testdata/wire")
        let files = try FileManager.default.contentsOfDirectory(at: wire, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "json" }.sorted { $0.lastPathComponent < $1.lastPathComponent }
        XCTAssertFalse(files.isEmpty)
        func count(_ data: Data, _ key: String? = nil) throws -> Int {
            let json = try JSONSerialization.jsonObject(with: data)
            let list: Any? = if let key { (json as? [String: Any])?[key] } else { json }
            return (list as? [Any])?.count ?? 0
        }
        for file in files {
            let name = file.deletingPathExtension().lastPathComponent
            let data = try Data(contentsOf: file)
            switch name {
            case "apps":
                let apps = try AdminAPI.decoder.decode(EachDecoded<AdminApp>.self, from: data).elements
                XCTAssertEqual(apps.count, try count(data))
                XCTAssertEqual(apps.map(\.host), ["coach.tail1.ts.net", nil])
                XCTAssertEqual(apps.map(\.node), ["ncoach", nil], "a running app states its node, a stopped one none")
                XCTAssertEqual(apps.map(\.keepWarm), ["owner", "owner"])
            case "guests":
                let list = try AdminAPI.decoder.decode(AdminGuestList.self, from: data)
                XCTAssertEqual(list.guests.count, try count(data, "guests"))
                XCTAssertEqual(list.invites.count, try count(data, "invites"))
                XCTAssertEqual(list.groupInvites.count, try count(data, "groupInvites"))
                XCTAssertTrue(list.offersGroupInvites && list.offersMove)
                XCTAssertEqual(list.groupInvites.map { $0.canceledWhy != nil }, [false, true])
                XCTAssertEqual(list.openGroups(of: list.guests).map(\.to), ["Family chat"], "Annie joined through the open link")
                XCTAssertEqual(list.guests.map { $0.lastOpened != nil }, [true, false, false, false, false])
                XCTAssertEqual(list.guests.map { $0.review == true }, [false, false, false, false, true], "App Review's phone")
                XCTAssertNotNil(list.openedSince)
                XCTAssertEqual(list.taggedDevices, AdminTaggedDevices(apps: 1, guests: 3, tailnet: 5))
            case "invite-created-group":
                let result = try AdminAPI.decoder.decode(AdminShareResult.self, from: data)
                XCTAssertTrue(result.invite.group)
                XCTAssertEqual(result.invite.person, "", "a group invite is no one's")
                XCTAssertGreaterThan(result.invite.places, 0)
                let link = try InviteLink.parse(XCTUnwrap(URL(string: XCTUnwrap(result.link))), allowLocalHTTP: false)
                XCTAssertTrue(link.isGroup)
                XCTAssertEqual(link.invite, result.invite.id)
            case "guest-moved", "guest-moved-with-errors":
                let result = try AdminAPI.decoder.decode(AdminMoveResult.self, from: data)
                if name == "guest-moved" {
                    XCTAssertNil(result.errors)
                } else {
                    XCTAssertEqual(result.errors?.count, 1)
                    XCTAssertEqual(result.errors?.first?.hasPrefix("Moved, but tagging device nSamPad"), true)
                }
            case "invite-canceled":
                _ = try AdminAPI.decoder.decode(AdminInvite.self, from: data)
            case "invite-created":
                var result = try AdminAPI.decoder.decode(AdminShareResult.self, from: data)
                let sent = try XCTUnwrap(result.sentMessage)
                XCTAssertEqual(result.message, sent)
                let link = try XCTUnwrap(result.link)
                XCTAssertTrue(sent.hasSuffix(link))
                result.sentMessage = nil
                XCTAssertEqual(result.message, link, "without the connector's message, just the link")

                // The links the connector writes read back as the invite it made.
                let invite = try InviteLink.parse(XCTUnwrap(URL(string: link)), allowLocalHTTP: false)
                let appLink = try InviteLink.parse(XCTUnwrap(URL(string: XCTUnwrap(
                    (JSONSerialization.jsonObject(with: data) as? [String: Any])?["appLink"] as? String))), allowLocalHTTP: false)
                XCTAssertEqual(appLink, invite, "the universal link and the app link carry the same invite")
                XCTAssertEqual(invite.invite, result.invite.id)
                XCTAssertEqual(invite.app, result.invite.app)
                XCTAssertEqual(invite.to, result.invite.to)
                XCTAssertEqual(invite.host, "coach.tail1.ts.net")
                XCTAssertEqual(invite.control.absoluteString, "https://controlplane.tailscale.com")
                XCTAssertEqual(invite.key, "tskey-auth-kExample1CNTRL-ExampleSecretNotReal")
            case "guest-removed", "guest-removed-with-errors":
                let result = try AdminAPI.decoder.decode(AdminRevokeResult.self, from: data)
                XCTAssertEqual(result.removed.count, try count(data, "removed"))
            case "feedback":
                let items = try AdminAPI.decoder.decode(EachDecoded<AdminFeedback>.self, from: data).elements
                XCTAssertEqual(items.map(\.hasScreenshot), [true, false])
            case "claim":
                guard case .claimed = Claim.interpret(status: 200, body: data) else { return XCTFail(name) }
            case "whoami-guest", "whoami-owner":
                XCTAssertEqual(GuestProbe.classify(status: 200, body: data), .reached)
            case "feedback-sent":
                // The phone reads only the status; the answer stays an object with the item's ID.
                let json = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
                XCTAssertNotNil(json["id"] as? String)
            case "site-manifest":
                let manifest = try XCTUnwrap(OvenlightManifest.parse(data))
                let json = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
                XCTAssertEqual(manifest.name, json["name"] as? String)
                XCTAssertEqual(manifest.slug, json["slug"] as? String)
                XCTAssertEqual(manifest.icon, json["icon"] as? String)
                XCTAssertEqual(manifest.themeColor, json["themeColor"] as? String)
                XCTAssertNotNil(DiscoveredApp(host: "coach.tail1.ts.net", manifest: manifest).iconURL, "the icon is on the app's own host")
                let target = try XCTUnwrap(manifest.shareTarget)
                XCTAssertEqual(target.params.url, "link")
                XCTAssertTrue(target.canSend(to: WebApp(name: "Coach", startURL: URL(string: "https://coach.tail1.ts.net/")!)))
            case "copy":
                let manifest = try XCTUnwrap(CopyManifest.decode(data), "a Keep Warm copy's manifest")
                XCTAssertEqual(manifest.entries.map(\.path), ["/", "/app.js"])
                XCTAssertEqual(manifest.entries.first?.headers["Content-Type"], "text/html; charset=utf-8")
                let json = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
                XCTAssertEqual((json["whoami"] as? [String: Any])?["role"] as? String, "owner")
            case "pilot-light":
                let status = try AdminAPI.decoder.decode(PilotLightStatus.self, from: data)
                XCTAssertEqual(status.apps.map(\.slug), ["coach", "chores"], "every published app, quiet ones too")
                XCTAssertEqual(status.apps.first?.waits.first?.name, "Sam")
                XCTAssertEqual(status.apps.map(\.missed), [true, false], "copies off for guests is no miss")
                XCTAssertEqual(status.apps.last?.copiesOff, 4)
                XCTAssertEqual(status.apps.map(\.tooLarge), [false, true])
                XCTAssertFalse(status.active, "a refused purchase is no active one")
                XCTAssertTrue(status.refused)
                XCTAssertEqual(status.proof, "play:example-purchase-token")
                XCTAssertEqual(status.alerts, true)
                XCTAssertEqual(status.alertsDefault, true)
                XCTAssertEqual(PilotLightComputers.withSleepAlert(["h": .status(status)], covered: true), [],
                               "a refused computer shows its stopped line, not an Offline Alert row")
                var accepted = status
                accepted.refused = false
                XCTAssertEqual(PilotLightComputers.withSleepAlert(["h": .status(accepted)], covered: true), ["h"], "the row reads the file's alerts")
                XCTAssertEqual(status.quiet, QuietHours(from: "23:00", to: "07:00"))
                XCTAssertEqual(status.utcOffset, -420)
                XCTAssertEqual(status.computer, "Studio Mac")
            case "error-name_taken":
                XCTAssertEqual(Claim.interpret(status: 409, body: data, group: true), .nameTaken)
                XCTAssertNotNil(AdminAPI.errorMessage(data))
            case "error-self_named":
                // The refusal for someone who named themselves on a group link: a code this version
                // doesn't know yet, so it's an unknown failure, and the invite and move screens show
                // the connector's own sentence.
                XCTAssertNil(ConnectorError(header: nil, body: data))
                let sentence = try XCTUnwrap((JSONSerialization.jsonObject(with: data) as? [String: Any])?["error"] as? String)
                XCTAssertEqual(AdminAPI.errorMessage(data), sentence)
            case _ where name.hasPrefix("error-"):
                XCTAssertEqual(ConnectorError(header: nil, body: data)?.rawValue, String(name.dropFirst("error-".count)))
                XCTAssertNotNil(AdminAPI.errorMessage(data))
            default:
                XCTFail("\(name).json: decode it here")
            }
        }
    }

    func testOffersGroupInvitesAndMovingOnlyWhereTheConnectorCan() throws {
        func list(_ json: String) throws -> AdminGuestList { try AdminAPI.decoder.decode(AdminGuestList.self, from: Data(json.utf8)) }
        let both = try list(#"{"guests":[],"invites":[],"can":["group","move"]}"#)
        XCTAssertTrue(both.offersGroupInvites && both.offersMove)
        let move = try list(#"{"guests":[],"can":["move","later"]}"#)
        XCTAssertFalse(move.offersGroupInvites)
        XCTAssertTrue(move.offersMove)
        let older = try list(#"{"guests":[],"invites":[]}"#)
        XCTAssertFalse(older.offersGroupInvites || older.offersMove, "an older connector gets neither")
    }

    /// The connector refuses to move a device that joined through a review invite, and says so on
    /// the guest, since the invite list holds open invites only.
    func testAMoveIsNotOfferedForAGuestWhoseInviteIsUnderReview() throws {
        let list = try AdminAPI.decoder.decode(AdminGuestList.self, from: Data(#"{"guests":[],"invites":[],"can":["move"]}"#.utf8))
        let older = AdminGuestList()
        func guest(_ fields: String) throws -> AdminGuest {
            try AdminAPI.decoder.decode(AdminGuest.self, from: Data(#"{"deviceId":"d1","person":"p1","app":"coach","claimedAt":"2026-10-01T12:00:00Z",\#(fields)}"#.utf8))
        }
        let reviewed = try guest(#""inviteId":"r1","review":true"#)
        XCTAssertFalse(list.canMove([reviewed]))
        XCTAssertFalse(list.canMove([try guest(#""inviteId":"i2""#), reviewed]), "one reviewed device holds back the person's move")
        XCTAssertTrue(list.canMove([try guest(#""inviteId":"i2""#)]))
        XCTAssertTrue(list.canMove([try guest(#""inviteId":"i2","review":false"#)]))
        XCTAssertTrue(list.canMove([try guest(#""inviteId":null"#)]))
        XCTAssertFalse(older.canMove([try guest(#""inviteId":"i2""#)]), "an older connector can't move anyone")
    }

    /// Group links list apart from people's invites, open ones and those the connector canceled.
    func testDecodesAGroupInvite() throws {
        let group = #"{"id":"g1","to":"Family chat","person":"","app":"coach","state":"sent","expires":"2026-10-04T12:00:00Z","group":true,"joined":3,"places":10}"#
        let canceled = #"{"id":"g2","to":"Book club","person":"","app":"coach","state":"canceled","expires":"2026-10-04T12:00:00Z","group":true,"joined":4,"places":10,"canceledWhy":"the link may have reached people outside the group"}"#
        let json = #"{"guests":[],"invites":[{"id":"i1","to":"Kim","person":"pKim","app":"coach","state":"sent","expires":"2026-10-08T12:00:00Z"}],"groupInvites":["# + group + "," + canceled + "]}"
        let list = try AdminAPI.decoder.decode(AdminGuestList.self, from: Data(json.utf8))
        XCTAssertEqual(list.invites.map(\.to), ["Kim"])
        XCTAssertFalse(list.invites[0].group)
        XCTAssertEqual(list.groupInvites.map(\.id), ["g1", "g2"])
        let open = list.groupInvites[0]
        XCTAssertEqual([open.group ? 1 : 0, open.joined, open.places], [1, 3, 10])
        XCTAssertEqual(open.person, "")
        XCTAssertNil(open.canceledWhy)
        XCTAssertEqual(list.groupInvites[1].canceledWhy, "the link may have reached people outside the group")
    }

    func testDecodesTheMoveAnswer() throws {
        let json = #"{"from":"Eugene","to":"Annie","person":"p2","guests":[{"deviceId":"nAnnie","person":"p2","name":"Annie","app":"coach","claimedAt":"2026-10-01T12:00:00Z"},{"deviceId":"x"}]}"#
        XCTAssertNil(try AdminAPI.decoder.decode(AdminMoveResult.self, from: Data(json.utf8)).errors)
        let saving = #"{"person":"p2","guests":[],"errors":["moved, but saving that failed; run `ovenlight doctor`"]}"#
        XCTAssertEqual(try AdminAPI.decoder.decode(AdminMoveResult.self, from: Data(saving.utf8)).errors,
                       ["Moved, but saving that failed; run ovenlight doctor"], "shown as a removal's are")
    }

    func testAMoveNamesSomeoneNewOrAPersonByID() throws {
        func body(_ target: AdminMoveTarget) throws -> [String: String] {
            let request = try XCTUnwrap(AdminAPI.request(host: "coach.tail1.ts.net", method: "POST",
                                                         path: AdminAPI.path("/v1/guests/", "nAnnie") + "/move", json: JSONEncoder().encode(target.body)))
            XCTAssertEqual(request.url?.path(), "/v1/guests/nAnnie/move")
            return try JSONDecoder().decode([String: String].self, from: XCTUnwrap(request.httpBody))
        }
        XCTAssertEqual(try body(.new("Annie")), ["to": "Annie"])
        XCTAssertEqual(try body(.person("p2")), ["person": "p2"])
    }

    func testOneUnreadableRecordDoesntCostTheRest() throws {
        let apps = #"[{"slug":"coach","name":"Coach"},{"name":"No slug"},{"slug":"notes","name":"Notes","guests":"many","newField":{}}]"#
        let each = try AdminAPI.decoder.decode(EachDecoded<AdminApp>.self, from: Data(apps.utf8))
        XCTAssertEqual(each.skipped, [1])
        let decoded = each.elements
        XCTAssertEqual(decoded.map(\.slug), ["coach", "notes"])
        XCTAssertEqual(decoded.map(\.guests), [0, 0], "what isn't essential falls back")

        let guests = #"{"guests":[{"deviceId":"7","person":"p1","app":"echo","claimedAt":"2026-09-28T17:05:00Z"},{"deviceId":"8"}],"invites":null}"#
        let list = try AdminAPI.decoder.decode(AdminGuestList.self, from: Data(guests.utf8))
        XCTAssertEqual(list.guests.map(\.deviceId), ["7"])
        XCTAssertEqual(list.invites, [])
    }

    /// Each listed app's tile stands on its address, or with none, on one its slug names, so a
    /// listing keeps an address only when it's a URL with a host, and no app whose slug can't
    /// name one.
    @MainActor
    func testAListedAppsTileAlwaysHasAnAddress() throws {
        let apps = #"[{"slug":"a b","name":"Spaced"},{"slug":"echo\n","name":"Echo"},{"slug":"coach","name":"Coach","url":""},{"slug":"notes","name":"Notes","url":"https://["},"#
            + #"{"slug":"book","name":"Book","url":"/book"},{"slug":"chores","name":"Chores","url":"https://chores.t.ts.net/"}]"#
        let decoded = try AdminAPI.decoder.decode(EachDecoded<AdminApp>.self, from: Data(apps.utf8)).elements
        XCTAssertEqual(decoded.map(\.slug), ["coach", "notes", "book", "chores"])
        XCTAssertEqual(decoded.map(\.url), [nil, nil, nil, "https://chores.t.ts.net/"])
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        for app in decoded {
            XCTAssertGreaterThan(UIHostingController(rootView: AdminAppIcon(app: app).environmentObject(registry))
                .sizeThatFits(in: CGSize(width: 100, height: 100)).width, 0, app.slug)
        }
    }

    func testRequestsCarryTheHeaderOnlyForChanges() throws {
        let get = try XCTUnwrap(AdminAPI.request(host: "echo.e2e.ovenlight.test", method: "GET", path: "/v1/apps"))
        XCTAssertEqual(get.url?.absoluteString, "https://echo.e2e.ovenlight.test:8443/v1/apps")
        XCTAssertNil(get.value(forHTTPHeaderField: AdminAPI.header))
        let post = try XCTUnwrap(AdminAPI.request(host: "echo.e2e.ovenlight.test", method: "POST", path: "/v1/invites",
                                                  json: JSONEncoder().encode(["to": "Sam", "app": "echo"])))
        XCTAssertEqual(post.value(forHTTPHeaderField: "X-Ovenlight-Request"), "1")
        XCTAssertEqual(try JSONDecoder().decode([String: String].self, from: post.httpBody!), ["to": "Sam", "app": "echo"])
        let delete = try XCTUnwrap(AdminAPI.request(host: "h.test", method: "DELETE", path: AdminAPI.path("/v1/guests/", "Sam Lee/x")))
        XCTAssertEqual(delete.url?.path(percentEncoded: true), "/v1/guests/Sam%20Lee%2Fx")
        XCTAssertEqual(delete.value(forHTTPHeaderField: AdminAPI.header), "1")
        XCTAssertEqual(AdminAPI.errorMessage(Data(#"{"error":"the admin API is for the owner only"}"#.utf8)), "the admin API is for the owner only")
    }

    /// An owner's host that doesn't answer brings another look when it's a shareable app's
    /// node, a private app's untagged node already found, or still owed a sooner look; a
    /// laptop or TV without a connector misses through those, and then no more.
    func testWatchesAppHostsAndNewOnes() throws {
        let json = """
        {"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},
         "Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},
         "Peer":{"a":{"DNSName":"Coach.tailabc123.ts.net.","OS":"linux","Online":true,"Tags":["tag:ovenlight-app-coach"]},
                 "b":{"DNSName":"notes.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1},
                 "c":{"DNSName":"tv.tailabc123.ts.net.","OS":"tvOS","Online":true,"UserID":1}}}
        """
        let status = try XCTUnwrap(TailnetStatus.decode(Data(json.utf8)))
        let (coach, notes, tv) = ("coach.tailabc123.ts.net", "notes.tailabc123.ts.net", "tv.tailabc123.ts.net")
        let hosts = [coach, notes, tv]
        XCTAssertEqual(Discovery.watchedHosts(hosts, in: status, found: [], apps: [], misses: [:]), [coach, notes, tv], "all new")
        let missed = Dictionary(uniqueKeysWithValues: hosts.map { ($0, Discovery.soonerLooks + 1) })
        XCTAssertEqual(Discovery.watchedHosts(hosts, in: status, found: [notes], apps: [], misses: missed), [coach, notes],
                       "the private app found on the untagged node, not the TV")
        XCTAssertEqual(Discovery.watchedHosts(hosts, in: status, found: [], apps: [], misses: missed), [coach])
        // An untagged host found on its first look stays watched for its sooner looks, though
        // seen: a private app's node published a moment ago.
        XCTAssertEqual(Discovery.watchedHosts(hosts, in: status, found: [], apps: [], misses: [coach: 1, notes: 1, tv: Discovery.soonerLooks]),
                       [coach, notes, tv])
    }

    /// A private app that misses a look leaves the node's list, but its tile stays on the
    /// launcher, so its host stays watched and the next miss brings another look. An app
    /// added by its address isn't watched for this, nor one someone shared.
    func testAPrivateAppOnTheLauncherStaysWatchedAfterAMiss() throws {
        let json = """
        {"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},
         "Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},
         "Peer":{"b":{"DNSName":"notes.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1},
                 "c":{"DNSName":"tv.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1},
                 "d":{"DNSName":"book.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1}}}
        """
        let status = try XCTUnwrap(TailnetStatus.decode(Data(json.utf8)))
        let hosts = ["notes.tailabc123.ts.net", "tv.tailabc123.ts.net", "book.tailabc123.ts.net"]
        let notes = WebApp(name: "Notes", startURL: URL(string: "https://Notes.tailabc123.ts.net/")!, discovered: true)
        let typed = WebApp(name: "TV", startURL: URL(string: "https://tv.tailabc123.ts.net/")!)
        var shared = WebApp(name: "Book Club", startURL: URL(string: "https://book.tailabc123.ts.net/")!, discovered: true)
        shared.membershipID = "riley"
        XCTAssertEqual(Discovery.watchedHosts(hosts, in: status, found: [], apps: [notes, typed, shared],
                                              misses: Dictionary(uniqueKeysWithValues: hosts.map { ($0, Discovery.soonerLooks + 1) })),
                       ["notes.tailabc123.ts.net"])
    }

    /// Sign Out forgets the account's people, invites and feedback, so another account
    /// signed in next never sees them.
    @MainActor func testSigningOutForgetsTheAccountsPeople() async {
        let sharing = OwnerSharing.shared
        sharing.useFixture([OwnerSharing.Machine(adminHost: "notes.tailabc123.ts.net", apps: [])])
        XCTAssertFalse(sharing.machines.isEmpty)
        await NodeManager.shared.onOwnerForgotten()
        XCTAssertTrue(sharing.machines.isEmpty)
    }

    func testAsksOnlyOnlineMachines() throws {
        let json = """
        {"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},
         "Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},
         "Peer":{"a":{"DNSName":"coach.tailabc123.ts.net.","OS":"linux","Online":true,"Tags":["tag:ovenlight-app-coach"]},
                 "b":{"DNSName":"notes.tailabc123.ts.net.","OS":"linux","Online":false,"Tags":["tag:ovenlight-app-notes"]}}}
        """
        let status = try XCTUnwrap(TailnetStatus.decode(Data(json.utf8)))
        let apps = ["coach", "notes"].map { WebApp(name: $0, startURL: URL(string: "https://\($0).tailabc123.ts.net/")!, discovered: true) }
        XCTAssertEqual(OwnerSharing.candidateHosts(apps, discovered: [], ownersHosts: Set(Discovery.candidateHosts(in: status))),
                       ["coach.tailabc123.ts.net"], "an offline machine can only time out")
    }

    func testFirstRoundAsksEachKnownMachineOnce() {
        func app(_ slug: String) -> AdminApp {
            AdminApp(slug: slug, name: slug, url: "https://\(slug).t.ts.net/", online: true, shareable: true, guests: 0)
        }
        let candidates = ["coach", "echo", "notes", "web"].map { "\($0).t.ts.net" }
        XCTAssertEqual(OwnerSharing.firstRound(candidates, known: []), candidates, "nothing known: every host")
        let known = [OwnerSharing.Machine(adminHost: "notes.t.ts.net", apps: [app("coach"), app("notes")]),
                     OwnerSharing.Machine(adminHost: "gone.t.ts.net", apps: [app("echo")])]
        XCTAssertEqual(OwnerSharing.firstRound(candidates, known: known), ["notes.t.ts.net", "echo.t.ts.net", "web.t.ts.net"],
                       "the host a machine answered on first, and hosts no machine still online listed")
    }

    /// The STATUS.md removals table: an app goes only when its computer, by its code, answered
    /// in full, continuing what it listed last time, without it, no answer lists it, and the
    /// map read after the answers still has it at the node its computer stated, offline. The Mac (K1)
    /// last listed Chores and Notes, the PC (K2) Coach.
    func testAnAppItsComputerNoLongerListsWasUnpublished() throws {
        let unread = try JSONDecoder().decode(EachDecoded<AdminApp>.self, from: Data("""
            [{"slug":"coach","name":"Coach","url":"https://coach.t.ts.net/","online":true,"shareable":true,"guests":0,"node":"k1"},{"slug":7}]
            """.utf8))
        let beforeCodes = UnbackedRecord(file: URL.throwaway(for: self).appendingPathComponent("owner-listings.json"))
        beforeCodes.write(Data(#"[{"adminHost":"chores.t.ts.net","apps":[{"slug":"chores","host":"chores.t.ts.net"},{"slug":"notes","host":"notes.t.ts.net"}]}]"#.utf8))
        func row(_ label: String, _ answers: [OwnerSharing.Listing], previous: [OwnerSharing.LastListing]? = nil, map: TailnetStatus,
                 owners: Set<String>? = nil, gone: Set<String> = [], stored: [OwnerSharing.LastListing]) {
            let pass = OwnerSharing.unpublished(answers, previous: previous ?? [mac, pc], map: map, owners: owners ?? self.owners)
            XCTAssertEqual(pass.gone, gone, label)
            XCTAssertEqual(Set(pass.listed), Set(stored), label)
        }
        let chores = listed("chores", "c1"), notes = listed("notes", "n1"), coach = listed("coach", "k1")
        row("dropped from its computer's list, its node still there", [answer(k1, chores)],
            map: try ownerMap(["chores": "c1", "notes": "n1"], offline: ["notes"]), gone: ["notes.t.ts.net"], stored: [last(k1, chores), pc])
        row("dropped, its node deleted (a shareable app)", [answer(k1, chores)], map: try ownerMap(["chores": "c1"]), stored: [last(k1, chores), pc])
        row("moved to a computer that didn't answer (A5-2)", [answer(k1, chores)], map: try ownerMap(["notes": "n2"]), stored: [last(k1, chores), pc])
        row("moved to a computer new to the phone, the old one silent (S7-1)", [answer(k3, listed("notes", "n2"), listed("blog", "b3"))],
            map: try ownerMap(["notes": "n2", "blog": "b3", "chores": "c1"]), stored: [mac, pc, last(k3, listed("blog", "b3"), listed("notes", "n2"))])
        row("the map hasn't loaded", [answer(k1, chores)], map: try ownerMap(["chores": "c1", "notes": "n1"], loaded: false), stored: [mac, pc])
        row("a listing kept before computer codes", [answer(k1, chores)], previous: beforeCodes.ownerComputerListings,
            map: try ownerMap(["notes": "n1"]), stored: [last(k1, chores)])
        let moved = listed("notes", "n1", at: "family-notes.t.ts.net")
        row("the same slug at a new address (S7-2)", [answer(k1, chores, moved)], map: try ownerMap(["family-notes": "n1"]),
            stored: [last(k1, chores, moved), pc])
        row("an unread entry on another computer (S7-2)", [answer(k1, chores), OwnerSharing.Listing(adminHost: "coach.t.ts.net", computer: k2, unread)],
            map: try ownerMap(["notes": "n1"]), stored: [mac, pc])
        row("moved, both answer", [answer(k1, chores), answer(k2, coach, listed("notes", "n2"))], map: try ownerMap(["notes": "n2"]),
            stored: [last(k1, chores), last(k2, coach, listed("notes", "n2"))])
        row("a first answer, still starting, every app listed", [answer(k1, chores, stopped("notes"))], previous: [pc],
            map: try ownerMap(["chores": "c1"]), stored: [last(k1, chores, stopped("notes")), pc])
        row("an answer with no computer code", [answer(nil, listed("chores"))], map: try ownerMap(["notes": "n1"]), stored: [mac, pc])
        row("an answer with no computer code lists the app", [answer(k1, chores), answer(nil, listed("notes"))], map: try ownerMap(["notes": "n1"]),
            stored: [mac, pc])
        row("two answers with one code", [answer(k1, chores), answer(k1, listed("blog", "b9"))], map: try ownerMap(["notes": "n1"]), stored: [mac, pc])
        row("a new code", [answer(k9, chores)], map: try ownerMap(["chores": "c1", "notes": "n1"]), stored: [last(k9, chores), pc])
        row("the copy answering alone", [answer(k1, listed("blog", "b9"))],
            map: try ownerMap(["chores": "c1", "notes": "n1", "blog": "b9"], offline: ["notes"]), stored: [last(k1, listed("blog", "b9")), pc])
        row("a listing whose apps were all stopped", [answer(k1, chores)], previous: [last(k1, listed("chores"), listed("notes")), pc],
            map: try ownerMap(["notes": "n1"]), stored: [last(k1, chores), pc])
        row("listed stopped keeps its host and node", [answer(k1, chores, stopped("notes"))], map: try ownerMap(["notes": "n1"], offline: ["notes"]),
            stored: [mac, pc])
        row("claimed by another computer's answer at the same node", [answer(k1, chores), answer(k2, coach, notes)],
            map: try ownerMap(["notes": "n1"], offline: ["notes"]), stored: [last(k1, chores), last(k2, coach, notes)])
        row("claimed by another computer's answer, map not loaded", [answer(k1, chores), answer(k2, coach, listed("notes", "n2"))],
            map: try ownerMap(["notes": "n2"], loaded: false), stored: [last(k1, chores), last(k2, coach, listed("notes", "n2"))])
        row("named by an answer with no code, at another node", [answer(k1, chores), answer(nil, listed("notes"))], map: try ownerMap(["notes": "n2"]),
            stored: [mac, pc])
        row("listed stopped, stating a new node", [answer(k1, chores, stopped("notes", node: "n7"))], map: try ownerMap(["notes": "n1"]),
            stored: [last(k1, chores, listed("notes", "n7")), pc])
        row("the stated node online", [answer(k1, chores)], map: try ownerMap(["chores": "c1", "notes": "n1"]), stored: [mac, pc])
        row("answered from the unpublished app's own node", [OwnerSharing.Listing(adminHost: "notes.t.ts.net", computer: k1, apps: [chores])],
            map: try ownerMap(["chores": "c1", "notes": "n1"]), stored: [mac, pc])
        row("listed stopped, its last address no longer vouched for", [answer(k1, chores, stopped("notes"))], map: try ownerMap(["chores": "c1"]),
            owners: owners.subtracting(["notes.t.ts.net"]), stored: [last(k1, chores), pc])
        // Off the table: a stored app with a host and no node never goes.
        row("a stored app with no node", [answer(k1, chores)], previous: [last(k1, chores, listed("notes")), pc], map: try ownerMap(["chores": "c1"]),
            stored: [last(k1, chores), pc])
        row("an app on a host the owner's status doesn't vouch for", [answer(k1, chores, notes, listed("blog", "b9"))],
            map: try ownerMap(["chores": "c1", "notes": "n1", "blog": "b9"]), owners: owners.subtracting(["blog.t.ts.net"]), stored: [mac, pc])
    }

    /// The removal tests' computer codes, and the Mac and the PC as the phone last kept them.
    private let k1 = "1111-1111-1111-1111-1111", k2 = "2222-2222-2222-2222-2222", k3 = "3333-3333-3333-3333-3333", k9 = "9999-9999-9999-9999-9999"
    private var mac: OwnerSharing.LastListing { last(k1, listed("chores", "c1"), listed("notes", "n1")) }
    private var pc: OwnerSharing.LastListing { last(k2, listed("coach", "k1")) }
    /// The owner's hosts the removal tests' answers can be vouched for on.
    private var owners: Set<String> { Set(["chores", "notes", "coach", "blog", "family-notes"].map { "\($0).t.ts.net" }) }

    /// An app as its computer states it, at `<slug>.t.ts.net` unless `at` says, on `node`.
    private func listed(_ slug: String, _ node: String? = nil, at host: String? = nil) -> OwnerSharing.LastListing.ListedApp {
        .init(slug: slug, host: host ?? "\(slug).t.ts.net", node: node)
    }

    /// An app listed stopped or still starting: no address, and a node only when it states one.
    private func stopped(_ slug: String, node: String? = nil) -> OwnerSharing.LastListing.ListedApp { .init(slug: slug, node: node) }

    /// A computer's answer under `code`, nil for none, on its first app's host.
    private func answer(_ code: String?, _ apps: OwnerSharing.LastListing.ListedApp...) -> OwnerSharing.Listing {
        OwnerSharing.Listing(adminHost: apps.compactMap(\.host).first ?? "starting.t.ts.net", computer: code, apps: apps)
    }

    private func last(_ code: String, _ apps: OwnerSharing.LastListing.ListedApp...) -> OwnerSharing.LastListing {
        OwnerSharing.LastListing(computer: code, apps: apps)
    }

    /// The owner's status listing each app's node by slug, on the owner's tagged app nodes.
    private func ownerMap(_ nodes: [String: String], offline: Set<String> = [], loaded: Bool = true) throws -> TailnetStatus {
        let peers = nodes.sorted { $0.key < $1.key }.enumerated().map { i, peer in
            #""p\#(i)":{"DNSName":"\#(peer.key).t.ts.net.","ID":"\#(peer.value)","OS":"linux","Online":\#(!offline.contains(peer.key)),"UserID":1,"Tags":["tag:ovenlight-app-\#(peer.key)"]}"#
        }
        return try XCTUnwrap(TailnetStatus.decode(Data(#"{"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"t.ts.net"},"Self":{"DNSName":"phone.t.ts.net.","OS":"iOS","Online":\#(loaded),"UserID":1},"Peer":{\#(peers.joined(separator: ","))}}"#.utf8)))
    }

    /// The map that decides is read from the node after the pass's last answer: polled before
    /// it, or read as the pass began, it still had Notes at the node the Mac stated, but Notes
    /// left it as the Mac answered without it, so it moved or went, and its tile stays.
    @MainActor
    func testTheMapIsReadAfterTheAnswers() async throws {
        let after = try ownerMap(["chores": "c1"])
        let registry = try await passOverNotes { before in StubProtocol.seen.contains { $0.url?.path == "/v1/apps" } ? after : before }
        XCTAssertEqual(OwnerSharing.listings.ownerComputerListings, [last(k1, listed("chores", "c1"))], "the Mac answered, and Notes left its listing")
        // A removal takes its tile on the main actor after the pass.
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(registry.apps.map(\.name), ["Notes"])
    }

    /// A Sign Out while the pass reads the map ends the pass: it writes no listing over the
    /// cleared one, and Notes, which that map would have removed, stays.
    @MainActor
    func testASignOutWhileTheMapIsReadRemovesNothing() async throws {
        let registry = try await passOverNotes { before in
            MainActor.assumeIsolated { OwnerSharing.shared.forget() }
            return before
        }
        XCTAssertEqual(OwnerSharing.listings.ownerComputerListings, [], "Sign Out's empty listing stays")
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(registry.apps.map(\.name), ["Notes"])
    }

    /// One owner's pass over a found Notes tile: the Mac, last listing Chores and Notes, answers
    /// "chores c1" under K1, the polled map has Notes offline at the node the Mac stated, and
    /// `readNow` gives the map read after the answers from that one. The owner's node is
    /// stopped first, so the pass never depends on what ran before.
    @MainActor
    private func passOverNotes(readNow: @escaping (TailnetStatus) -> TailnetStatus?) async throws -> AppRegistry {
        let nodes = NodeManager.shared, node = nodes.owner, sharing = OwnerSharing.shared, guests = GuestManager.shared
        await node.stop()
        XCTAssertFalse(node.isRunning)
        XCTAssertEqual(node.state, .idle)
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let notes = WebApp(name: "Notes", startURL: URL(string: "https://notes.t.ts.net/")!, discovered: true)
        try SavedJSON.encode([notes], keeping: []).write(to: dir.appendingPathComponent("apps.json"))
        // The manager holds its registry weakly.
        let launcher = guests.registry, registry = AppRegistry(directory: dir, session: { _ in nil }), enabled = nodes.ownerEnabled
        guests.registry = registry
        addTeardownBlock { @MainActor in
            withExtendedLifetime(registry) { guests.registry = launcher }
            repeat { guests.notice = nil; guests.showWaitingNotice() } while guests.notice != nil
            StubProtocol.answers = [:]
            StubProtocol.seen = []
            await node.stop()
            node.pretend(readNow: nil)
            node.pretend(sessionsThrough: nil)
            nodes.pretend(ownerEnabled: enabled)
            sharing.forget()
            try? FileManager.default.removeItem(at: dir)
        }
        sharing.forget()
        OwnerSharing.listings.ownerComputerListings = [mac]
        // The header as the connector names it, not the phone's own constant.
        StubProtocol.answers = ["/v1/apps": (200, ["Ovenlight-Computer": k1], Data("""
            [{"slug":"chores","name":"Chores","url":"https://chores.t.ts.net/","online":true,"shareable":true,"guests":0,"node":"c1"}]
            """.utf8))]
        StubProtocol.seen = []
        let before = try ownerMap(["chores": "c1", "notes": "n1"], offline: ["notes"])
        nodes.pretend(ownerEnabled: true)
        node.pretend(sessionsThrough: [StubProtocol.self])
        node.pretend(status: before)
        node.pretend(readNow: { readNow(before) })
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        node.pretend(.reachable)
        await sharing.refresh(apps: [])
        return registry
    }

    /// A computer's code is taken only in the connector's shape, five groups of four lowercase
    /// hex digits, under the header the connector names.
    func testTheComputerCodeHasOneShape() {
        func code(_ value: String?) -> String? {
            AdminAPI.computer(HTTPURLResponse(url: URL(string: "https://chores.t.ts.net/v1/apps")!, statusCode: 200, httpVersion: nil,
                                              headerFields: value.map { ["Ovenlight-Computer": $0] }))
        }
        XCTAssertEqual(code("0a1b-2c3d-4e5f-6789-abcd"), "0a1b-2c3d-4e5f-6789-abcd")
        XCTAssertNil(code("0A1B-2C3D-4E5F-6789-ABCD"), "uppercase")
        XCTAssertNil(code("0a1b-2c3d-4e5f-6789"), "four groups")
        XCTAssertNil(code("0a1b-2c3d-4e5f-6789-abcd-ef01"), "six groups")
        XCTAssertNil(code("0a1b2c3d4e5f6789abcd"), "no dashes")
        XCTAssertNil(code("0a1b-2c3d-4e5f-6789-abcg"), "not hex")
        XCTAssertNil(code(""), "empty")
        XCTAssertNil(code(nil), "none")
        XCTAssertNil(AdminAPI.computer(nil), "no answer")
    }

    /// A computer that doesn't answer (asleep, offline, its connector stopped) removes nothing,
    /// and what it listed waits for its next answer.
    func testAComputerThatDoesntAnswerRemovesNothing() throws {
        let map = try ownerMap(["chores": "c1", "notes": "n1", "coach": "k1"])
        let pass = OwnerSharing.unpublished([answer(k2, listed("coach", "k1"))], previous: [mac, pc], map: map, owners: owners)
        XCTAssertEqual(pass.gone, [])
        XCTAssertEqual(Set(pass.listed), [mac, pc])
        XCTAssertEqual(OwnerSharing.unpublished([], previous: [mac, pc], map: map, owners: owners).gone, [], "no computer answered")
    }

    /// Each computer's last listing is kept on the phone by its code, with each app's node, as
    /// an array of codes and apps (Android keeps an object keyed by code, and neither file
    /// mirrors the other), so the first answer after Ovenlight starts again removes an app its
    /// computer stopped listing. A first answer ever still removes nothing, and Sign Out
    /// forgets the listing.
    @MainActor
    func testTheLastListingOutlivesARelaunch() throws {
        let file = URL.throwaway(for: self).appendingPathComponent("owner-listings.json"), saved = UnbackedRecord(file: file)
        let map = try ownerMap(["chores": "c1", "notes": "n1"], offline: ["notes"])
        let first = OwnerSharing.unpublished([answer(k1, listed("chores", "c1"), listed("notes", "n1"))], previous: saved.ownerComputerListings, map: map, owners: owners)
        XCTAssertEqual(first.gone, [], "a first answer ever removes nothing")
        saved.ownerComputerListings = first.listed

        let shape = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(saved.read())) as? [[String: Any]])
        XCTAssertEqual(shape.first?["computer"] as? String, k1)
        XCTAssertEqual(shape.first?["apps"] as? [[String: String]], [["slug": "chores", "host": "chores.t.ts.net", "node": "c1"],
                                                                   ["slug": "notes", "host": "notes.t.ts.net", "node": "n1"]])

        // Started again: only what was saved is left, and the computer answers without Notes,
        // its node still in the map.
        let relaunched = UnbackedRecord(file: file)
        XCTAssertEqual(OwnerSharing.unpublished([answer(k1, listed("chores", "c1"))], previous: relaunched.ownerComputerListings, map: map, owners: owners).gone,
                       ["notes.t.ts.net"])

        OwnerSharing.listings.ownerComputerListings = first.listed
        OwnerSharing.shared.forget()
        XCTAssertNil(OwnerSharing.listings.read(), "Sign Out forgets the listing")
    }

    /// After a relaunch, a computer that doesn't answer the first pass keeps its saved listing,
    /// so its next answer still removes what it stopped listing.
    func testAComputerSilentAfterARelaunchStillLosesWhatItStopsListing() throws {
        let saved = UnbackedRecord(file: URL.throwaway(for: self).appendingPathComponent("owner-listings.json"))
        let map = try ownerMap(["chores": "c1", "notes": "n1", "coach": "k1"], offline: ["notes"])
        saved.ownerComputerListings = [mac, pc]
        let first = OwnerSharing.unpublished([answer(k2, listed("coach", "k1"))], previous: saved.ownerComputerListings, map: map, owners: owners)
        XCTAssertEqual(first.gone, [])
        saved.ownerComputerListings = first.listed
        XCTAssertEqual(OwnerSharing.unpublished([answer(k1, listed("chores", "c1"))], previous: saved.ownerComputerListings, map: map, owners: owners).gone,
                       ["notes.t.ts.net"])
    }

    /// An unpublished app goes as Remove App takes it, a shared app and one added by its
    /// address stay, and publishing it again brings it back: it isn't dismissed.
    @MainActor
    func testAnUnpublishedAppGoesAndComesBackWhenPublishedAgain() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let chores = WebApp(name: "Chores", startURL: URL(string: "https://chores.tail0000.ts.net/")!, discovered: true)
        let typed = WebApp(name: "Notes", startURL: URL(string: "https://notes.tail0000.ts.net/")!, discovered: false)
        var shared = WebApp(name: "Echo", startURL: URL(string: "https://echo.taildef456.ts.net/")!, discovered: true)
        shared.membershipID = "m1"
        try SavedJSON.encode([chores, typed, shared], keeping: []).write(to: dir.appendingPathComponent("apps.json"))
        // The manager holds its registry weakly.
        let guests = GuestManager.shared, launcher = guests.registry, registry = AppRegistry(directory: dir, session: { _ in nil })
        guests.registry = registry
        defer { withExtendedLifetime(registry) { guests.registry = launcher } }
        // The shared manager's queue goes empty, so this leaves no notice for later tests.
        addTeardownBlock { @MainActor in repeat { guests.notice = nil; guests.showWaitingNotice() } while guests.notice != nil }
        let removal = try XCTUnwrap(guests.unpublished(["chores.tail0000.ts.net", "notes.tail0000.ts.net", "echo.taildef456.ts.net"]))
        await removal.value
        XCTAssertEqual(registry.apps.map(\.name), ["Notes", "Echo"])
        XCTAssertEqual(guests.notice?.title, ConnectionCopy.unpublishedTitle(apps: ["Chores"]))
        XCTAssertNil(guests.unpublished(["chores.tail0000.ts.net"]), "said once")
        await registry.mergeDiscovered([DiscoveredApp(host: "chores.tail0000.ts.net", manifest: OvenlightManifest(name: "Chores", version: 1))])
        XCTAssertEqual(registry.apps.map(\.name), ["Notes", "Echo", "Chores"], "published again, it's back")
        XCTAssertEqual(ConnectionCopy.unpublishedTitle(apps: ["Chores"]), "Chores Is No Longer Published")
        XCTAssertEqual(ConnectionCopy.unpublished(apps: ["Chores"]),
                       "Your computer no longer publishes Chores, so Ovenlight removed it and everything it stored on this \(ConnectionCopy.device). Publish it again to bring it back here.")
        XCTAssertEqual(ConnectionCopy.unpublishedTitle(apps: ["Chores", "Coach"]), "Apps No Longer Published")
        XCTAssertEqual(ConnectionCopy.unpublished(apps: ["Chores", "Coach"]),
                       "Your computer no longer publishes Chores and Coach, so Ovenlight removed them and everything they stored on this \(ConnectionCopy.device). Publish one again to bring it back here.")
    }

    /// An app added by its address stays when its computer stops publishing it, whether
    /// discovery found it after it was added or before.
    @MainActor
    func testAnAppAddedByItsAddressOutlivesUnpublishing() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let guests = GuestManager.shared, launcher = guests.registry, registry = AppRegistry(directory: dir, session: { _ in nil })
        guests.registry = registry
        defer { withExtendedLifetime(registry) { guests.registry = launcher } }
        addTeardownBlock { @MainActor in repeat { guests.notice = nil; guests.showWaitingNotice() } while guests.notice != nil }
        let notes = "notes.tail0000.ts.net", chores = "chores.tail0000.ts.net"
        registry.add(url: URL(string: "https://\(notes)/")!)
        await registry.mergeDiscovered([DiscoveredApp(host: notes, manifest: OvenlightManifest(name: "Notes", version: 1)),
                                        DiscoveredApp(host: chores, manifest: OvenlightManifest(name: "Chores", version: 1))])
        registry.add(url: URL(string: "https://\(chores)/")!)
        XCTAssertEqual(registry.apps.map(\.discovered), [true, true], "both are a connector's apps")
        XCTAssertNil(guests.unpublished([notes, chores]), "an app added by its address went")
        XCTAssertEqual(registry.apps.map(\.host), [notes, chores])
        let saved = try JSONDecoder().decode(WebApp.self, from: JSONEncoder().encode(registry.apps[1]))
        XCTAssertTrue(saved.addedByAddress, "the mark isn't saved")
    }

    /// A computer that failed this pass keeps what it had, with why, rather than showing
    /// no one and no apps; one an answer covers, or that wasn't asked, doesn't.
    func testAFailedRefreshKeepsTheMachineAsItWas() {
        func app(_ slug: String) -> AdminApp {
            AdminApp(slug: slug, name: slug, url: "https://\(slug).t.ts.net/", online: true, shareable: true, guests: 0)
        }
        let coach = OwnerSharing.Machine(adminHost: "coach.t.ts.net", apps: [app("coach")],
                                         guests: AdminGuestList(guests: [AdminGuest(deviceId: "n1", person: "p1", name: "Sam", app: "coach", claimedAt: .now)]))
        let notes = OwnerSharing.Machine(adminHost: "notes.t.ts.net", apps: [app("notes")])
        let gone = OwnerSharing.Machine(adminHost: "gone.t.ts.net", apps: [app("gone")])
        let echo = OwnerSharing.Machine(adminHost: "echo.t.ts.net", apps: [app("echo"), app("notes")])
        let web = OwnerSharing.Machine(adminHost: "web.t.ts.net", apps: [app("web")])
        let kept = OwnerSharing.keepingFailed([echo], failed: ["coach.t.ts.net": .unreachable, "notes.t.ts.net": .unreachable,
                                                               "web.t.ts.net": .failed("an answer this version can't read")],
                                              previous: [coach, notes, gone, web], asleep: [])
        XCTAssertEqual(kept.map(\.adminHost), ["echo.t.ts.net", "coach.t.ts.net", "web.t.ts.net"])
        XCTAssertEqual(kept[1].guests, coach.guests)
        XCTAssertEqual(kept[1].problem, AdminError.unreachable.message)
        XCTAssertEqual(kept[1].apps.map(\.online), [false], "a computer that couldn't be reached is offline")
        XCTAssertEqual(kept[2].problem, "An answer this version can't read")
        XCTAssertEqual(kept[2].apps.map(\.online), [true], "one that answered badly isn't")
        XCTAssertNil(kept[0].problem)
    }

    /// On an owner node Tailnet Lock keeps out, no computer answering says to sign this iPhone,
    /// not that they may be asleep.
    @MainActor
    func testNoComputerAnsweringALockedOutOwnerSaysToSignIt() {
        let unreachable: [String: AdminError] = ["coach.t.ts.net": .unreachable]
        XCTAssertEqual(OwnerSharing.problem(failed: unreachable, lockedOut: true), ConnectionCopy.lockedOutDetail)
        XCTAssertEqual(OwnerSharing.problem(failed: [:], lockedOut: true), ConnectionCopy.lockedOutDetail, "with nothing asked")
        XCTAssertEqual(OwnerSharing.problem(failed: unreachable, lockedOut: false), AdminError.unreachable.message, "signed, its computer asleep")
        XCTAssertNil(OwnerSharing.problem(failed: [:], lockedOut: false), "nothing asked: the screen's own words")
    }

    /// A computer that went to sleep is listed offline, so the refresh asks it nothing: it
    /// stays, as it was, with its apps offline and why, rather than vanishing.
    func testAnAsleepComputerKeepsItsListing() {
        let coach = OwnerSharing.Machine(adminHost: "coach.t.ts.net", apps: [
            AdminApp(slug: "coach", name: "Coach", url: "https://coach.t.ts.net/", online: true, shareable: true, guests: 1)])
        let kept = OwnerSharing.keepingFailed([], failed: [:], previous: [coach], asleep: ["coach.t.ts.net"])
        XCTAssertEqual(kept.map(\.adminHost), ["coach.t.ts.net"])
        XCTAssertEqual(kept.first?.problem, "Couldn’t reach the computer. It may be asleep or offline.")
        XCTAssertEqual(kept.first?.apps.map(\.online), [false])
        XCTAssertEqual(OwnerSharing.keepingFailed([], failed: [:], previous: [coach], asleep: []).count, 0,
                       "one the network no longer lists at all goes")
        var computer = coach
        computer.apps.append(AdminApp(slug: "notes", name: "Notes", url: "https://notes.t.ts.net/", online: true, shareable: false, guests: 0))
        let notes = OwnerSharing.Machine(adminHost: "notes.t.ts.net", apps: [computer.apps[1]])
        XCTAssertEqual(OwnerSharing.keepingFailed([notes], failed: [:], previous: [computer], asleep: ["coach.t.ts.net"]).map(\.adminHost),
                       ["notes.t.ts.net"], "the same computer answered through another app's host")
    }

    /// A connector marks commands with backticks, which the phone would show as they are:
    /// every message it sends loses them as it's read.
    func testConnectorMessagesLoseTheirBackticks() throws {
        XCTAssertEqual(AdminAPI.errorMessage(Data(#"{"error":"run `ovenlight doctor` there"}"#.utf8)), "run ovenlight doctor there")
        let result = try AdminAPI.decoder.decode(AdminRevokeResult.self, from: Data(#"{"removed":[],"errors":["run `ovenlight doctor` there"]}"#.utf8))
        XCTAssertEqual(result.errors, ["Run ovenlight doctor there"])
    }

    /// A connector's `errors` are lowercase clauses ("blocked on your computer, but ..."), which
    /// the phone shows as sentences of their own.
    func testConnectorWarningsStartWithACapital() throws {
        let json = #"{"removed":[],"errors":["blocked on your computer, but deleting device nSamPhone from the tailnet failed (retried every few minutes): tailscale api: DELETE /api/v2/device/nSamPhone: 500 Internal Server Error"]}"#
        XCTAssertEqual(try AdminAPI.decoder.decode(AdminRevokeResult.self, from: Data(json.utf8)).errors,
                       ["Blocked on your computer, but deleting device nSamPhone from the tailnet failed (retried every few minutes): tailscale api: DELETE /api/v2/device/nSamPhone: 500 Internal Server Error"])
    }

    func testAnOverlongConnectorMessageIsDropped() {
        let long = "G" + String(repeating: "\u{301}", count: 100_000)
        XCTAssertNil(AdminAPI.errorMessage(Data(#"{"error":"\#(long)"}"#.utf8)))
        XCTAssertEqual(AdminAPI.errorMessage(Data(#"{"error":"\#(String(repeating: "a", count: 1000))"}"#.utf8))?.count, 1000)
    }

    func testGoTimestamps() {
        XCTAssertNotNil(AdminAPI.parseDate("2026-09-28T17:03:00Z"))
        XCTAssertNotNil(AdminAPI.parseDate("2026-09-28T17:03:00-04:00"))
        XCTAssertEqual(AdminAPI.parseDate("2026-09-28T21:03:00.999999999Z")!.timeIntervalSince1970, 1_790_629_380.999, accuracy: 0.001)
        XCTAssertEqual(AdminAPI.parseDate("2026-09-28T21:03:00.5Z")!.timeIntervalSince1970, 1_790_629_380.5, accuracy: 0.001)
        XCTAssertNil(AdminAPI.parseDate("yesterday"))
    }
}

enum CopyRules {
    static func assertNeutral(_ text: String, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertFalse(text.localizedCaseInsensitiveContains("tailscale"), text, file: file, line: line)
        XCTAssertFalse(text.localizedCaseInsensitiveContains("tailnet"), text, file: file, line: line)
        XCTAssertFalse(text.contains("\u{2014}") || text.contains("\u{2013}"), "no em or en dashes: \(text)", file: file, line: line)
    }
}

final class GuestCopyTests: XCTestCase {
    func testEverythingAGuestCanSeeIsNeutral() {
        var copy = [
            ConnectionCopy.sharedBy("Riley"), ConnectionCopy.joinTitle(owner: "Riley", app: "Echo"),
            ConnectionCopy.joinDetail(owner: "Riley", app: "Echo", to: "Sam"), ConnectionCopy.joinDetail(owner: "Riley", app: "Echo", to: ""),
            ConnectionCopy.joining(owner: "Riley", app: "Echo"), ConnectionCopy.joiningDetail, ConnectionCopy.joined("Echo"),
            ConnectionCopy.noLongerSharedTitle, ConnectionCopy.noLongerShared(apps: ["Echo", "Notes"], owner: "Riley"),
            ConnectionCopy.joinWithInvite, ConnectionCopy.invitePrompt, ConnectionCopy.feedbackSent,
            ConnectionCopy.appAddress("echo.taildef456.ts.net"), ConnectionCopy.privateServer("hs.example.com", owner: "Riley"),
            ConnectionCopy.feedbackSentDetail(to: "Riley"), ConnectionCopy.feedbackSentDetail(to: nil), ConnectionCopy.feedbackFailed,
            ConnectionCopy.feedbackTooMany, ConnectionCopy.feedbackNetwork, ConnectionCopy.feedbackOffline,
            ConnectionCopy.reportProblem, ConnectionCopy.leaveApps("Riley"), ConnectionCopy.leaveTitle("Riley"),
            ConnectionCopy.stopJoiningTitle("Echo"), ConnectionCopy.stopJoiningDetail("Riley"),
            ConnectionCopy.leaveDetail("Riley"), ConnectionCopy.removeSharedDetail("Riley"),
            AppAddress.signInFirst, AppAddress.stillConnecting, AppAddress.notYourComputer,
            ConnectionCopy.connecting, ConnectionCopy.stopped, ConnectionCopy.couldNotStart, ConnectionCopy.stuck,
            ConnectionCopy.connecting(to: "Echo"), ConnectionCopy.cantReach("Echo"),
            ConnectionCopy.cantReachDetail(sharedBy: nil), ConnectionCopy.cantReachDetail(sharedBy: "Riley"),
            ConnectionCopy.signIn(toOpen: "Echo"), ConnectionCopy.cantOpen("Echo"), ConnectionCopy.pageFailed,
            ConnectionCopy.offline, ConnectionCopy.offlineDetail,
            NodeState.starting.summary(lockedOut: false), NodeMachine.next(.ready, .backend(state: "Stopped", authURL: nil)).summary(lockedOut: false),
            LauncherWelcome.title, LauncherWelcome.guestLead, LauncherWelcome.ownerLead, LauncherWelcome.howLead, LauncherWelcome.howLink,
            LauncherWelcome.howLabel, SignInCopy.connect, SignInCopy.slow,
            TailnetBanner.finding, TailnetBanner.signedInTitle,
            TrialWords.joinTitle, TrialWords.joinDetail, TrialWords.friendDetail(owner: "Riley", app: "Notes"),
        ]
        let report = MailDraft.problemReport(appName: "Echo", host: "echo.example.com", sharedBy: "Riley",
                                             connection: NodeState.ready.summary(lockedOut: false), version: "1.0 (3)", iOS: "26.5")
        copy += [report.subject, report.body]
        let errors: [JoinError] = [.keyUsed, .expired, .keyRefused, .notInvited, .usedOnAnotherDevice, .someoneElses, .network, .canceled, .ownApp, .wrongNetwork]
        copy += errors.flatMap { [$0.title(owner: "Riley", app: "Echo"), $0.message(owner: "Riley", app: "Echo")] }
        for text in copy { CopyRules.assertNeutral(text) }
    }

    /// The owner's own app on a node Tailnet Lock keeps out says to sign this iPhone; an app
    /// someone shared says who must sign it, in the join's words.
    @MainActor
    func testTheOwnersCantReachOnALockedOutNodeSaysToSignIt() {
        let device = ConnectionCopy.device
        let signIt = "Your Tailscale network uses Tailnet Lock, so this \(device) can’t reach your apps until you sign it. Find it marked Locked out on the Machines page and sign it from one of your signing devices, then try again."
        let rileySignsIt = "Riley’s Tailscale network uses Tailnet Lock, which keeps a new \(device) out until Riley signs it from one of their signing devices. Ask Riley to sign it, then try again."
        let asleep = "Your computer may be asleep or offline. Wake it, or run ovenlight doctor on it, then try again."
        let rileysAsleep = "Riley’s computer may be asleep or offline. Try again in a moment, or let Riley know."
        let own = WebApp(name: "Notes", startURL: URL(string: "https://notes.tailabc123.ts.net/")!)
        var shared = own
        (shared.membershipID, shared.sharedBy) = ("m1", "Riley")
        let node = MembershipNode(id: "locked-out-test") { nil }
        node.pretend(status: TailnetStatus.decode(Data(#"{"BackendState":"Running","Health":["this node is locked out; it will not have connectivity until it is signed. For more info, see https://tailscale.com/s/locked-out"]}"#.utf8)))
        XCTAssertEqual(WebCoordinator(app: own, node: node).cantReachDetail, signIt)
        XCTAssertEqual(WebCoordinator(app: shared, node: node).cantReachDetail, rileySignsIt)
        XCTAssertEqual(JoinError.lockedOut.message(owner: "Riley", app: "Notes"), rileySignsIt, "as the join says it")
        XCTAssertEqual(WebCoordinator(app: own, node: nil).cantReachDetail, asleep)
        node.pretend(status: nil)
        XCTAssertEqual(WebCoordinator(app: own, node: node).cantReachDetail, asleep, "signed, or stopped")
        XCTAssertEqual(WebCoordinator(app: shared, node: node).cantReachDetail, rileysAsleep, "signed, or stopped")
    }

    /// An app someone shared, stored with no name for them, names no one: asleep or locked out,
    /// and never in the owner's words.
    @MainActor
    func testASharedAppWithNoOwnersNameSaysItsComputer() {
        let itsAsleep = "Its computer may be asleep or offline. Try again in a moment."
        var shared = WebApp(name: "Notes", startURL: URL(string: "https://notes.tailabc123.ts.net/")!)
        shared.membershipID = "m1"
        let node = MembershipNode(id: "locked-out-test") { nil }
        node.pretend(status: TailnetStatus.decode(Data(#"{"BackendState":"Running","Health":["this node is locked out; it will not have connectivity until it is signed. For more info, see https://tailscale.com/s/locked-out"]}"#.utf8)))
        XCTAssertEqual(WebCoordinator(app: shared, node: node).cantReachDetail, itsAsleep, "locked out")
        XCTAssertEqual(WebCoordinator(app: shared, node: nil).cantReachDetail, itsAsleep)
        node.pretend(status: nil)
        XCTAssertEqual(WebCoordinator(app: shared, node: node).cantReachDetail, itsAsleep, "signed, or stopped")
    }

    /// A form sent with no answer says it may not have arrived, whoever's computer it is and
    /// whether or not that computer is back. Tailnet Lock keeps Can't Reach's way in, and one
    /// shared with no name stored still names no one.
    func testAFormWithNoAnswerSaysWhatWasSentMayNotHaveArrived() {
        let rest = "didn’t answer, so what you sent may not have arrived. What you typed is still here if you need to send it again."
        let own = WebApp(name: "Notes", startURL: URL(string: "https://notes.tailabc123.ts.net/")!)
        var unnamed = own
        unnamed.membershipID = "m1"
        var shared = unnamed
        shared.sharedBy = "Sam"
        XCTAssertEqual(ConnectionCopy.noAnswer("Notes"), "No Answer from Notes")
        XCTAssertEqual(ConnectionCopy.noAnswerDetail(for: own), "Your computer \(rest)")
        XCTAssertEqual(ConnectionCopy.noAnswerDetail(for: shared), "Sam’s computer \(rest)")
        XCTAssertEqual(ConnectionCopy.noAnswerDetail(for: unnamed), "Its computer \(rest)")
        XCTAssertEqual(ConnectionCopy.noAnswerDetail(for: own, lockedOut: true), ConnectionCopy.lockedOutDetail)
        XCTAssertEqual(ConnectionCopy.noAnswerDetail(for: shared, lockedOut: true), ConnectionCopy.signThis(owner: "Sam"))
        XCTAssertEqual(ConnectionCopy.noAnswerDetail(for: unnamed, lockedOut: true), "Its computer \(rest)")
        for text in [ConnectionCopy.noAnswer("Notes"), ConnectionCopy.noAnswerDetail(for: shared), ConnectionCopy.noAnswerDetail(for: unnamed)] {
            CopyRules.assertNeutral(text)
        }
    }

    /// A trial server's join sheet, the holder's and a friend's, within what the mark may
    /// change (`InviteLink.trial`).
    func testTheTrialWordsAreExact() {
        XCTAssertEqual(TrialWords.joinTitle, "Join Your Trial Server?")
        XCTAssertEqual(TrialWords.joinDetail, "It\u{2019}s yours for 7 days.")
        XCTAssertEqual(TrialWords.friendDetail(owner: "Riley", app: "Notes"), "Riley shared Notes with you. It runs on a 7-day trial server.")
        XCTAssertEqual(TrialWords.friendDetail(owner: "Trial holder", app: "Notes"),
                       "Trial holder shared Notes with you. It runs on a 7-day trial server.")
        for text in [TrialWords.joinTitle, TrialWords.joinDetail, TrialWords.friendDetail(owner: "Riley", app: "Notes")] {
            XCTAssertFalse(text.localizedCaseInsensitiveContains("computer"), text)
            XCTAssertFalse(text.localizedCaseInsensitiveContains("Snowy Ghost"), text)
        }
    }

    /// Settings' Shared with You row names one or two people, and counts three or more.
    func testSharedSummaryNamesOneOrTwoPeopleThenCounts() {
        XCTAssertEqual(ConnectionCopy.sharedSummary(["Riley"]), "Riley")
        XCTAssertEqual(ConnectionCopy.sharedSummary(["Riley", "Sam"]), "Riley and Sam")
        XCTAssertEqual(ConnectionCopy.sharedSummary(["Riley", "Sam", "Kim"]), "3 People")
        XCTAssertEqual(ConnectionCopy.sharedSummary(["Riley", "Sam", "Kim", "Lee"]), "4 People")
    }
}

final class SupportMailTests: XCTestCase {
    func testContactUsGivesThePhonesLines() {
        XCTAssertEqual(MailDraft.contactUs(version: "1.0.2 (27)", iOS: "26.5", computers: "Connected (ready)").body, """



            Ovenlight: 1.0.2 (27)
            iOS: 26.5
            Your Computers: Connected (ready)
            """)
        XCTAssertFalse(MailDraft.contactUs(version: "1.0.2 (27)", iOS: "26.5", computers: nil).body.contains("Your Computers"),
                       "not for someone who doesn't use their own computers")
        XCTAssertEqual(MailDraft.connection(.ready, lockedOut: false, listedOffline: false), "\(NodeState.ready.summary(lockedOut: false)) (ready)")
    }

    /// Tell Us Why opens on its question, as Report a Problem does, over Contact Us's lines.
    func testLeavingDraftStartsWithItsQuestion() {
        let draft = MailDraft.leaving(.contactUs(version: "1.1.0 (50)", iOS: "26.5", computers: nil))
        XCTAssertEqual(draft.subject, "Pilot Light")
        XCTAssertEqual(draft.body, """
            Why I’m leaving:


            Ovenlight: 1.1.0 (50)
            iOS: 26.5
            """)
    }

    /// Settings' Version row gives the version alone until five taps ask for the build, which
    /// the mails always carry.
    func testVersionRowLeavesOutTheBuildUntilAsked() {
        let info = ["CFBundleShortVersionString": "1.1.0", "CFBundleVersion": "50"]
        XCTAssertEqual(Bundle.versionString(info, build: false), "1.1.0")
        XCTAssertEqual(Bundle.versionString(info, build: true), "1.1.0 (50)")
    }

    /// Opening says what failed after the gate opened: an error's domain and code, never its
    /// address or words.
    @MainActor
    func testTheOpeningLineSaysWhatFailed() {
        let error = NSError(domain: NSURLErrorDomain, code: -1202,
                            userInfo: [NSURLErrorFailingURLStringErrorKey: "https://coach.example.com/?token=1",
                                       NSLocalizedDescriptionKey: "The certificate for this server is invalid."])
        XCTAssertEqual(WebCoordinator.opening(gate: .ready, failure: WebCoordinator.failure(error)),
                       "ready, page failed (NSURLErrorDomain -1202)")
        XCTAssertEqual(WebCoordinator.opening(gate: .ready, failure: "app not responding (502 unavailable)"),
                       "ready, app not responding (502 unavailable)")
        XCTAssertEqual(WebCoordinator.opening(gate: .unreachable, failure: nil), "unreachable")
    }

    func testProblemReportForASharedApp() {
        let draft = MailDraft.problemReport(appName: "Echo Board", host: "echo-board.taildef456.ts.net", sharedBy: "Riley",
                                            connection: "Connected", version: "0.2.0 (7)", iOS: "26.5")
        XCTAssertEqual(draft.to, "team@snowyghost.com")
        XCTAssertEqual(draft.subject, "Ovenlight report: Echo Board")
        XCTAssertEqual(draft.body, """
            What happened:



            App: Echo Board
            Address: echo-board.taildef456.ts.net
            Shared by: Riley
            Connection: Connected
            Ovenlight: 0.2.0 (7)
            iOS: 26.5
            """)
    }

    func testProblemReportWithoutAConnection() {
        let draft = MailDraft.problemReport(appName: "Coach", host: "coach.example.com", sharedBy: nil, connection: nil,
                                            version: "1.0 (1)", iOS: "26.5")
        XCTAssertFalse(draft.body.contains("Shared by"))
        XCTAssertFalse(draft.body.contains("Connection"), "no node, no connection to report")
        XCTAssertTrue(draft.body.hasPrefix("What happened:"))
        XCTAssertTrue(draft.body.hasSuffix("App: Coach\nAddress: coach.example.com\nOvenlight: 1.0 (1)\niOS: 26.5"))
    }

    func testProblemReportSaysWhereTheConnectionAndOpeningAre() {
        let login = NodeState.needsLogin(URL(string: "https://login.tailscale.com/a/secret")!)
        XCTAssertEqual(MailDraft.connection(login, lockedOut: false, listedOffline: false), "Not Signed In (needsLogin)", "never the sign-in link")
        let connection = MailDraft.connection(.retrying(attempt: 2), lockedOut: false, listedOffline: true)
        XCTAssertEqual(connection, "Connecting (retrying(attempt: 2), computer listed offline)")
        let draft = MailDraft.problemReport(appName: "Echo", host: "echo.taildef456.ts.net", sharedBy: "Riley", connection: connection,
                                            opening: String(describing: AppLoadGate.unreachable), version: "1.0.2 (1)", iOS: "26.5")
        XCTAssertTrue(draft.body.contains("\nConnection: Connecting (retrying(attempt: 2), computer listed offline)\nOpening: unreachable\nOvenlight: 1.0.2 (1)"))
        CopyRules.assertNeutral(draft.body)
    }

    func testMailtoFallbackCarriesSubjectAndBody() throws {
        let draft = MailDraft.problemReport(appName: "Echo & Notes+", host: "echo.example.com", sharedBy: "Riley", connection: nil,
                                            version: "1.0 (1)", iOS: "26.5")
        let url = try XCTUnwrap(draft.mailtoURL)
        XCTAssertEqual(url.scheme, "mailto")
        let parts = try XCTUnwrap(URLComponents(url: url, resolvingAgainstBaseURL: false))
        XCTAssertEqual(parts.path, "team@snowyghost.com")
        XCTAssertEqual(parts.queryItems?.first { $0.name == "subject" }?.value, "Ovenlight report: Echo & Notes+")
        XCTAssertEqual(parts.queryItems?.first { $0.name == "body" }?.value, draft.body)
    }
}

@MainActor
final class RouterTests: XCTestCase {
    private func join(_ router: Router) -> JoinRequest? {
        if case .join(let request) = router.sheet { return request }
        return nil
    }

    func testInviteOpensTheJoinSheet() throws {
        let router = Router()
        router.handle(URL(string: universalLink)!)
        XCTAssertEqual(try join(router)?.invite?.get().invite, "3f9a1c2b7e")
        // Another page on the site isn't an invite and opens nothing.
        router.sheet = nil
        router.sheetDismissed()
        router.handle(URL(string: "https://ovenlight.app/privacy")!)
        XCTAssertNil(router.sheet)
    }

    func testInviteOverAnOpenAppWaitsForItToClose() throws {
        let router = Router()
        router.open(WebApp(name: "Coach", startURL: URL(string: "https://coach.example.com/")!))
        router.appAppeared(router.openApp!)
        router.handle(URL(string: connectorLink)!)
        XCTAssertNil(router.openApp)
        XCTAssertNil(router.sheet, "a sheet can't present while the cover is closing")
        router.appDismissed()
        XCTAssertEqual(try join(router)?.invite?.get().invite, "3f9a1c2b7e")
    }

    /// An invite being made or not yet sent, or a note in Send Feedback, keeps its sheet:
    /// a link waits until it closes.
    func testALinkWaitsForUnsentWork() throws {
        let router = Router()
        let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.example.com/")!)
        router.open(app)
        router.appAppeared(router.openApp!)
        let composer = UUID()
        router.hold(composer, true)
        router.handle(URL(string: universalLink)!)
        XCTAssertEqual(router.openApp?.id, app.id, "the app and its sheet stay")
        XCTAssertNil(router.sheet)
        router.hold(composer, false)
        XCTAssertNil(router.openApp)
        router.appDismissed()
        XCTAssertEqual(try join(router)?.invite?.get().invite, "3f9a1c2b7e", "then the link goes on")
    }

    /// A held link reads the list as it goes: an app removed while it waited would open as a
    /// blank cover with no way out.
    func testAHeldLinkForAnAppRemovedMeanwhileOpensNothing() {
        let notes = WebApp(name: "Notes", startURL: URL(string: "https://notes.example.com/")!)
        var listed = [notes]
        let router = Router(apps: { listed })
        let feedback = UUID()
        router.hold(feedback, true)
        router.handle(URL(string: "ovenlight://open?app=Notes")!)
        listed = []
        router.hold(feedback, false)
        XCTAssertNil(router.openApp)
    }

    func testAHeldNotificationForAnAppRemovedMeanwhileOpensNothing() {
        let notes = WebApp(name: "Notes", startURL: URL(string: "https://notes.example.com/")!)
        var listed = [notes]
        let router = Router(apps: { listed })
        let feedback = UUID()
        router.hold(feedback, true)
        router.openNotification(host: notes.host, path: nil, node: nil)
        listed = []
        router.hold(feedback, false)
        XCTAssertNil(router.openApp)
    }

    /// A notification tapped while locked waits `linkWait` from the tap, and only while its app
    /// stays listed: once its app left the list, or the wait ran out, nothing opens by itself.
    /// One held behind a sheet goes with its app too.
    func testATapWhileLockedOpensNothingOnceItsAppLeftOrItsWaitRanOut() {
        var now = ContinuousClock.now, locked = true, pages: [URL] = []
        let notes = WebApp(name: "Notes", startURL: URL(string: "https://notes.example.com/")!)
        defer { WebViewPool.shared.discard(notes.id) }
        let router = Router(isLocked: { locked }, apps: { [notes] }, now: { now }, openPage: { _, url, _ in pages.append(url) })
        router.openNotification(host: notes.host, path: "/today", node: "n1")
        router.appsChanged([])
        router.appsChanged([notes])
        locked = false
        router.appsChanged([notes])
        XCTAssertNil(router.openApp, "its app left the list")

        locked = true
        router.openNotification(host: notes.host, path: "/today", node: "n1")
        now += Router.linkWait + .seconds(1)
        locked = false
        router.appsChanged([notes])
        XCTAssertNil(router.openApp, "the wait ran out under the lock")

        let feedback = UUID()
        router.hold(feedback, true)
        router.openNotification(host: notes.host, path: "/today", node: "n1")
        router.appsChanged([])
        router.appsChanged([notes])
        router.hold(feedback, false)
        XCTAssertNil(router.openApp, "held, its app left the list")
        XCTAssertEqual(pages, [])
    }

    func testOpeningAnAppFromASheetWaitsForItToClose() {
        let router = Router()
        let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.example.com/")!)
        defer { WebViewPool.shared.discard(app.id) }
        router.present(.settings)
        router.sheetAppeared()
        router.open(app)
        XCTAssertNil(router.sheet)
        XCTAssertNil(router.openApp)
        XCTAssertNotNil(WebViewPool.shared.opening(of: app.id), "its page starts while the sheet closes")
        router.sheetDismissed()
        XCTAssertEqual(router.openApp?.id, app.id)
    }

    /// An app the list loses while it's open (a starter whose claim finally failed) closes
    /// for good rather than leave a blank cover, and so does one opening behind a sheet.
    func testAnOpenAppRemovedFromTheListClosesItsCover() {
        let router = Router()
        let notes = WebApp(name: "Notes", startURL: URL(string: "https://notes.example.com/")!)
        let photos = WebApp(name: "Photos", startURL: URL(string: "https://photos.example.com/")!)
        defer { WebViewPool.shared.discard(notes.id) }
        router.open(notes)
        router.appAppeared(notes)
        router.closeIfGone(from: [notes, photos])
        XCTAssertEqual(router.openApp?.id, notes.id, "still listed")
        router.closeIfGone(from: [photos])
        XCTAssertNil(router.openApp)
        router.appDismissed()
        XCTAssertNil(router.cameBackFrom, "nothing to rate")

        router.present(.settings)
        router.sheetAppeared()
        router.open(notes)
        router.closeIfGone(from: [photos])
        XCTAssertNil(router.openOrOpening)
        router.sheetDismissed()
        XCTAssertNil(router.openApp, "the app opening behind the sheet went")
    }

    func testAppReplacedByAppStaysOnScreen() {
        let router = Router()
        router.open(WebApp(name: "Coach", startURL: URL(string: "https://coach.example.com/")!))
        router.appAppeared(router.openApp!)
        router.open(WebApp(name: "Notes", startURL: URL(string: "https://notes.example.com/")!))
        // The replaced app's dismissal leaves the new one up.
        router.appDismissed()
        var ran = false
        router.afterClear { ran = true }
        XCTAssertFalse(ran)
    }

    /// Opening an app by name is for the simulator and UI tests: in Release the link does what
    /// any other `ovenlight://` link does, which is nothing.
    func testOpeningAnAppByNameIsDebugOnly() {
        let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.example.com/")!)
        defer { WebViewPool.shared.discard(app.id) }
        let router = Router(isLocked: { false }, apps: { [app] })
        Router.opensAppsByName = false
        defer { Router.opensAppsByName = true }
        for link in ["ovenlight://open?app=coach", "ovenlight://elsewhere?app=coach"] {
            router.handle(URL(string: link)!)
            XCTAssertFalse(router.appsChanged([app]), link)
            XCTAssertNil(router.openApp, link)
            XCTAssertNil(router.sheet, link)
        }
        Router.opensAppsByName = true
        router.handle(URL(string: "ovenlight://open?app=coach")!)
        XCTAssertEqual(router.openApp?.id, app.id, "a Debug build opens it")
    }

    func testALinkedAppWaitsForTheUnlock() {
        var locked = true
        let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.example.com/")!)
        let router = Router(isLocked: { locked }, apps: { [app] })
        router.handle(URL(string: "ovenlight://open?app=coach")!)
        XCTAssertNil(router.openApp, "nothing opens under the lock screen")
        locked = false
        XCTAssertTrue(router.appsChanged([app]), "the app it opens shows its own files")
        XCTAssertEqual(router.openApp?.id, app.id)
        locked = true
        router.handle(URL(string: "ovenlight://open?app=coach")!)
        locked = false
        XCTAssertFalse(router.appsChanged([app]), "already open: the unlock shows its files")
    }

    /// A later tap or link takes the place of an app's still waiting for the unlock: after a
    /// tap on an app's notification under the lock screen, a sleep alert's or the trial
    /// reminder's tap keeps the Pilot Light screen, and an invite link its join sheet, with
    /// nothing opening over them as Ovenlight unlocks.
    func testALaterTapWinsOverAnEarlierAppTap() throws {
        var locked = true
        let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.example.com/")!)
        let router = Router(isLocked: { locked }, apps: { [app] }, openPage: { _, _, _ in XCTFail("the earlier tap's page opened") })
        router.openNotification(host: app.host, path: "/today", node: "n1")
        router.openPilotLight()
        locked = false
        XCTAssertFalse(router.appsChanged([app]))
        XCTAssertNil(router.openApp, "the earlier app tap opened over Pilot Light")
        guard case .pilotLight = router.sheet else { return XCTFail("the Pilot Light screen didn't show") }

        router.sheet = nil
        router.sheetDismissed()
        locked = true
        router.openNotification(host: app.host, path: "/today", node: "n1")
        router.handle(URL(string: universalLink)!)
        locked = false
        XCTAssertFalse(router.appsChanged([app]))
        XCTAssertNil(router.openApp, "the earlier app tap opened over the join sheet")
        XCTAssertEqual(try join(router)?.invite?.get().invite, "3f9a1c2b7e", "the invite's join sheet stays")
    }

    /// Discovery may list the app a link names a moment later, but not whenever it turns up:
    /// the wait counts from when the link could first open, so a long unlock doesn't use it up.
    func testALinkedAppNotListedStopsWaitingAfterDiscovery() {
        var now = ContinuousClock.now
        var locked = true
        let router = Router(isLocked: { locked }, now: { now })
        let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.example.com/")!)
        let link = URL(string: "ovenlight://open?app=coach")!
        router.handle(link)
        now += Router.linkWait + .seconds(5)
        locked = false
        router.appsChanged([])
        now += Router.linkWait
        router.appsChanged([app])
        XCTAssertEqual(router.openApp?.id, app.id, "the wait under the lock doesn't count")

        let late = Router(now: { now })
        late.handle(link)
        now += Router.linkWait + .seconds(1)
        late.appsChanged([app])
        XCTAssertNil(late.openApp, "the app turned up too late")
        now += .seconds(1)
        late.appsChanged([app])
        XCTAssertNil(late.openApp, "and the link is gone, not waiting on")
    }

    /// On a return from the background, a link arrives before the lock does.
    func testALinkedAppWaitsWhileTheLockIsDue() {
        var now = ContinuousClock.now
        var saved = false
        let lock = LockManager(hasSavedData: { saved }, now: { now }, defaults: .throwaway(for: self))
        let previous = lock.lockAfterSeconds
        defer { lock.lockAfterSeconds = previous }
        lock.lockAfterSeconds = 60
        saved = true
        // Stands in for Face ID, which a test can't pass; the rest is the app's own check.
        var unlocked = false
        let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.example.com/")!)
        let router = Router(isLocked: { !unlocked && lock.holdsLinks }, apps: { [app] })
        lock.didEnterBackground()
        now += .seconds(60)
        router.handle(URL(string: "ovenlight://open?app=coach")!)
        XCTAssertNil(router.openApp, "nothing loads before the lock screen covers it")
        lock.willBecomeActive()
        XCTAssertTrue(lock.isLocked)
        router.appsChanged([app])
        XCTAssertNil(router.openApp)
        unlocked = true
        router.appsChanged([app])
        XCTAssertEqual(router.openApp?.id, app.id)
    }

    func testSheetsReplaceEachOther() {
        let router = Router()
        router.present(.settings)
        router.sheetAppeared()
        router.present(.addApp)
        XCTAssertEqual(router.sheet?.id, RootSheet.addApp.id)
        var ran = false
        router.afterClear { ran = true }
        // The replaced sheet's dismissal leaves the new one up.
        router.sheetDismissed()
        XCTAssertFalse(ran)
        router.sheet = nil
        router.sheetDismissed()
        XCTAssertTrue(ran)
    }
}

final class GuestActivityTests: XCTestCase {
    private var calendar: Calendar {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "America/Los_Angeles")!
        calendar.locale = Locale(identifier: "en_US")
        return calendar
    }
    /// Tuesday 13 October 2026, 9:41 in the afternoon, Pacific time.
    private var now: Date { calendar.date(from: DateComponents(year: 2026, month: 10, day: 13, hour: 21, minute: 41))! }

    private func guest(_ device: String, person: String = "pSam", name: String = "Sam", app: String = "coach", claimed: Date,
                       opened: Date? = nil) -> AdminGuest {
        AdminGuest(deviceId: device, person: person, name: name, app: app, claimedAt: claimed, lastOpened: opened)
    }

    private func daysAgo(_ days: Double) -> Date { now.addingTimeInterval(-86_400 * days) }

    func testDaysAsPeopleSayThem() {
        let cases: [(Date, String)] = [
            (now.addingTimeInterval(-60 * 60 * 21), "today"), // this morning, just after midnight
            (now.addingTimeInterval(3_600), "today"), // the connector's clock runs ahead
            (now.addingTimeInterval(-60 * 60 * 22), "yesterday"), // just before midnight
            (daysAgo(3), "3 days ago"),
            (daysAgo(8), "last week"),
            (daysAgo(20), "2 weeks ago"),
            (daysAgo(45), "last month"),
            (daysAgo(100), "3 months ago"),
            (daysAgo(400), "last year"),
        ]
        for (date, want) in cases {
            XCTAssertEqual(GuestActivity.day(date, now: now, calendar: calendar), want, "\(date)")
        }
    }

    func testDaysAreReadOnThisCalendar() {
        let day = AdminAPI.parseDay("2026-09-29", calendar: calendar)
        XCTAssertEqual(day, calendar.date(from: DateComponents(year: 2026, month: 9, day: 29)))
        XCTAssertEqual(day.map { GuestActivity.day($0, now: now, calendar: calendar) }, "2 weeks ago")
        XCTAssertNil(AdminAPI.parseDay("yesterday"))
    }

    /// The connector's days are Gregorian, on an iPhone set to the Buddhist or Japanese
    /// calendar too.
    func testLastOpenedReadsOnAnyCalendar() {
        for identifier in [Calendar.Identifier.buddhist, .japanese] {
            var other = Calendar(identifier: identifier)
            other.timeZone = calendar.timeZone
            other.locale = calendar.locale
            let day = AdminAPI.parseDay("2026-09-29", calendar: other)
            XCTAssertEqual(day, calendar.date(from: DateComponents(year: 2026, month: 9, day: 29)), "\(identifier)")
            XCTAssertEqual(day.map { GuestActivity.day($0, now: now, calendar: other) }, "2 weeks ago", "\(identifier)")
        }
    }

    func testActivityFromTheRecords() {
        let since = daysAgo(30)
        let old = guest("nOld", claimed: daysAgo(90), opened: daysAgo(40))
        let new = guest("nNew", claimed: daysAgo(10), opened: daysAgo(2))
        XCTAssertEqual(GuestActivity([old, new], since: since), .opened(daysAgo(2)), "the latest of any device")
        let quiet = guest("nQuiet", claimed: daysAgo(90))
        XCTAssertEqual(GuestActivity([quiet], since: since), .notSince(since), "joined before the connector began noting")
        XCTAssertEqual(GuestActivity([guest("nNew", claimed: daysAgo(10))], since: since), .notYet)
        XCTAssertEqual(GuestActivity([quiet, guest("nNew", claimed: daysAgo(10))], since: nil), .joined(daysAgo(90)),
                       "a connector that doesn't note opens")

        XCTAssertEqual(GuestActivity.opened(daysAgo(2)).phrase(now: now, calendar: calendar), "opened 2 days ago")
        XCTAssertEqual(GuestActivity.notSince(since).phrase(now: now, calendar: calendar), "not opened since Sep 13")
        XCTAssertEqual(GuestActivity.notSince(daysAgo(400)).phrase(now: now, calendar: calendar), "not opened since Sep 8, 2025")
        XCTAssertEqual(GuestActivity.notYet.phrase(now: now, calendar: calendar), "not opened yet")
        XCTAssertEqual(GuestActivity.notYet.caption, "Not opened yet")
    }

    func testANewInviteExpiresInDaysNotNextWeek() {
        var newYork = Calendar(identifier: .gregorian)
        newYork.timeZone = TimeZone(identifier: "America/New_York")!
        newYork.locale = Locale(identifier: "en_US")
        func at(_ month: Int, _ day: Int, _ hour: Int, _ minute: Int) -> Date {
            newYork.date(from: DateComponents(year: 2026, month: month, day: day, hour: hour, minute: minute))!
        }
        func expiresIn(from now: Date, after seconds: TimeInterval) -> String {
            AdminInvite(id: "i", to: "Sam", person: "p", app: "coach", state: AdminInvite.sent,
                        expires: now + seconds).expiresIn(now: now, calendar: newYork)
        }
        let week = 7 * 86_400.0 - 60
        XCTAssertEqual(expiresIn(from: at(6, 15, 0, 30), after: week), "in 7 days")
        XCTAssertEqual(expiresIn(from: at(6, 15, 0, 30), after: 90 * 86_400), "in 3 months")
        // Clocks go back on Nov 1: a week of seconds from just after midnight ends late on the 6th day.
        XCTAssertEqual(expiresIn(from: at(10, 26, 0, 30), after: week), "in 6 days")
        XCTAssertEqual(expiresIn(from: at(10, 26, 12, 0), after: week), "in 7 days")
    }

    /// The Share page's footer names group links where the computer offers them.
    func testTheShareFooterNamesGroupLinks() {
        XCTAssertEqual(SharingCopy.shareFooter(groups: false),
                       "Each invite is a link that works once, on one phone, for 7 days. Guests reach only this app.")
        XCTAssertEqual(SharingCopy.shareFooter(groups: true),
                       "A personal invite works once, on one phone, for 7 days. A group link lets up to 10 phones join within 3 days. Guests reach only this app.")
    }

    func testAnOpenGroupInviteSaysHowManyJoined() {
        let expires = now.addingTimeInterval(3 * 86_400 - 60)
        var group = AdminInvite(id: "g", to: "Family chat", person: "", app: "coach", state: AdminInvite.sent, expires: expires)
        group.group = true
        group.joined = 2
        group.places = 10
        XCTAssertEqual(SharingCopy.inviteTitle(group), "Family chat")
        XCTAssertEqual(SharingCopy.inviteDetail(group, now: now), "Group, 2 of 10 joined, expires in 3 days")
        let person = AdminInvite(id: "i", to: "Kim", person: "pKim", app: "coach", state: AdminInvite.sent, expires: expires)
        XCTAssertEqual(SharingCopy.inviteTitle(person), "For Kim")
        XCTAssertEqual(SharingCopy.inviteDetail(person, now: now), "Unused, expires in 3 days")
    }

    /// The hour or so the connector still lists an unused invite after it runs out, its row
    /// says it expired, in the past tense.
    func testAnInvitePastItsExpirySaysExpired() {
        let person = AdminInvite(id: "i", to: "Kim", person: "pKim", app: "coach", state: AdminInvite.sent, expires: now.addingTimeInterval(-25 * 60))
        XCTAssertEqual(SharingCopy.inviteDetail(person, now: now), "Unused, expired 25 minutes ago")
    }

    func testACanceledGroupLinkSaysWhy() {
        var link = AdminInvite(id: "g", to: "Family chat", person: "", app: "coach", state: "canceled", expires: now)
        link.group = true
        link.canceledWhy = "the link may have reached people outside the group"
        XCTAssertEqual(SharingCopy.inviteTitle(link), "Family chat")
        XCTAssertEqual(SharingCopy.inviteDetail(link, now: now), "Canceled: the link may have reached people outside the group.")
    }

    /// Removing someone who joined through a group link still open says the link closes, since
    /// the connector cancels it with the removal. The line comes after the removal text and
    /// before the unused invites and the review warning, and ends the device confirmation. A
    /// link canceled already isn't counted.
    func testRemovingAGroupJoinerSaysTheLinkCloses() {
        func group(_ id: String, _ label: String, state: String = AdminInvite.sent) -> AdminInvite {
            var invite = AdminInvite(id: id, to: label, person: "", app: "recipes", state: state, expires: now)
            invite.group = true
            return invite
        }
        var phone = guest("nAnnie", person: "pAnnie", name: "Annie", app: "recipes", claimed: daysAgo(2))
        phone.inviteId = "g1"
        var pad = guest("nAnniePad", person: "pAnnie", name: "Annie", app: "recipes", claimed: daysAgo(1))
        pad.inviteId = "g2"
        var bo = guest("nBo", person: "pBo", name: "Bo", app: "recipes", claimed: daysAgo(1))
        bo.inviteId = "g3"
        let unused = AdminInvite(id: "i1", to: "Annie", person: "pAnnie", app: "recipes", state: AdminInvite.sent, expires: now)
        let list = AdminGuestList(guests: [phone, pad, bo], invites: [unused],
                                  groupInvites: [group("g1", "Family chat"), group("g2", "Book club"), group("g3", "Team", state: "canceled")])
        XCTAssertEqual(list.openGroups(of: [bo]), [], "a canceled link is closed already")
        XCTAssertEqual(SharingCopy.groupLinksCanceled(list.openGroups(of: [bo]).count), "")

        let devices = "Each of their devices is also removed from your Tailscale network unless it has another of your apps."
        XCTAssertEqual(SharingCopy.removal("Annie", from: "Recipes", copies: false)
                        + SharingCopy.groupLinksCanceled(list.openGroups(of: [phone]).count)
                        + SharingCopy.invitesCanceled(list, person: "pAnnie", app: "recipes", appName: "Recipes"),
                       "Annie can’t open Recipes anymore, on any device. \(devices) The group link they joined with is canceled, so no one else can join with it. Their unused invites to Recipes are canceled too.")
        XCTAssertEqual(SharingCopy.removal("Annie", copies: false)
                        + SharingCopy.groupLinksCanceled(list.openGroups(of: [phone, pad]).count)
                        + SharingCopy.invitesCanceled(list, person: "pAnnie"),
                       "Annie can’t open your apps anymore, on any device, and their devices are removed from your Tailscale network. The group links they joined with are canceled, so no one else can join with them. Their unused invites are canceled too.")
        let kept = "Each of their phones keeps its saved copy until Ovenlight next connects on it, 30 days at most."
        XCTAssertEqual(SharingCopy.removal("Annie", from: "Recipes", copies: true) + SharingCopy.groupLinksCanceled(2)
                        + SharingCopy.invitesCanceled(review: true, to: "Recipes"),
                       "Annie can’t open Recipes anymore. \(kept) \(devices) The group links they joined with are canceled, so no one else can join with them. Their unused invites to Recipes are canceled too. \(SharingCopy.cancelReview)")
        XCTAssertEqual(SharingCopy.removal(deviceOf: "Annie", copies: true) + SharingCopy.groupLinksCanceled(list.openGroups(of: [pad]).count),
                       "Annie can’t open your apps on this device anymore, and it’s removed from your Tailscale network. It keeps its saved copy until Ovenlight next connects on it, 30 days at most. The group link they joined with is canceled, so no one else can join with it.")
    }

    /// Every removal confirmation says a phone keeps its copy when an app the removal takes
    /// keeps copies for everyone, and promises no access on any device only when none does.
    func testRemovalsSayWhenPhonesKeepCopies() {
        var coach = AdminApp(slug: "coach", name: "Coach", url: "https://coach.t.ts.net/", online: true, shareable: true, guests: 1)
        coach.keepWarm = "everyone"
        let notes = AdminApp(slug: "notes", name: "Notes", url: "https://notes.t.ts.net/", online: true, shareable: true, guests: 1)
        let onCoach = guest("nPhone", claimed: daysAgo(1)), onNotes = guest("nPhone", app: "notes", claimed: daysAgo(1))
        XCTAssertTrue(SharingCopy.keepsCopies([onCoach, onNotes], apps: [coach, notes]))
        XCTAssertFalse(SharingCopy.keepsCopies([onNotes], apps: [coach, notes]))
        let kept = "Each of their phones keeps its saved copy until Ovenlight next connects on it, 30 days at most."
        let devices = "Each of their devices is also removed from your Tailscale network unless it has another of your apps."
        XCTAssertEqual(SharingCopy.removal("Sam", from: "Coach", copies: true), "Sam can’t open Coach anymore. \(kept) \(devices)")
        XCTAssertEqual(SharingCopy.removal("Sam", from: "Notes", copies: false), "Sam can’t open Notes anymore, on any device. \(devices)")
        XCTAssertEqual(SharingCopy.removal("Sam", copies: true),
                       "Sam can’t open your apps anymore, and their devices are removed from your Tailscale network. \(kept)")
        XCTAssertEqual(SharingCopy.removal("Sam", copies: false),
                       "Sam can’t open your apps anymore, on any device, and their devices are removed from your Tailscale network.")
        XCTAssertEqual(SharingCopy.removal(deviceOf: "Sam", copies: true),
                       "Sam can’t open your apps on this device anymore, and it’s removed from your Tailscale network. It keeps its saved copy until Ovenlight next connects on it, 30 days at most.")
    }

    /// Removing someone from one app names the app, on its page as on theirs: "Remove Sam"
    /// alone is removal from every app.
    func testRemovalFromOneAppNamesTheApp() {
        XCTAssertEqual(SharingCopy.remove("Sam", from: "Book Club"), "Remove Sam from Book Club")
        XCTAssertEqual(SharingCopy.removeTitle("Sam", from: "Book Club"), "Remove Sam from Book Club?")
        XCTAssertEqual(SharingCopy.removeTitle("Sam", from: nil), "Remove Sam from the App?", "a title, in title case")
        XCTAssertEqual(SharingCopy.remove("Sam", from: nil), "Remove Sam from the app")
    }

    /// The move sheet's footer says what goes with the device: the connector keeps the person
    /// when their only device ever, removed records included, moves to someone new.
    func testTheMoveFooterSaysWhatGoesWithTheDevice() {
        let phone = guest("nPhone", claimed: daysAgo(3))
        var notes = guest("nPhone", app: "notes", claimed: daysAgo(2))
        notes.removedAt = daysAgo(1)
        let kim = GuestPerson(id: "pKim", name: "Kim", guests: [])
        func footer(_ list: [AdminGuest], to target: GuestPerson?) -> String {
            SharingCopy.moveFooter("Sam’s device", deviceID: "nPhone", of: GuestPerson.all(list)[0], to: target,
                                   in: AdminGuestList(guests: list))
        }
        XCTAssertEqual(footer([phone, notes], to: nil),
                       "Sam’s device moves with all its apps. Apps see the new name from now on, and keep what was done on this device.")
        XCTAssertEqual(footer([phone], to: kim),
                       "Sam’s device moves with all its apps. Apps see Kim from now on. What was done in an app on this device stays behind.")
        var gone = guest("nOldPhone", claimed: daysAgo(30))
        gone.removedAt = daysAgo(20)
        let other = "Sam’s device moves with all its apps. Apps see the new person from now on. What was done in an app as Sam stays with Sam."
        XCTAssertEqual(footer([phone, gone], to: nil), other, "a removed device counts")
        XCTAssertEqual(footer([phone, guest("nPad", claimed: daysAgo(5))], to: kim), other)
    }

    func testPeopleWhoOpenedAppsMostRecentlyComeFirst() {
        let since = daysAgo(30)
        let list = AdminGuestList(guests: [
            guest("nQuiet", person: "pJo", name: "Jo", claimed: daysAgo(60)),
            guest("nKim", person: "pKim", name: "Kim", claimed: daysAgo(20), opened: daysAgo(5)),
            guest("nSamOld", claimed: daysAgo(90), opened: daysAgo(25)),
            guest("nSamNew", app: "notes", claimed: daysAgo(10), opened: daysAgo(1)),
            guest("nAl", person: "pAl", name: "Al", claimed: daysAgo(2)),
        ], openedSince: since)
        let people = GuestPerson.byActivity(list)
        XCTAssertEqual(people.map(\.name), ["Sam", "Kim", "Al", "Jo"], "then those who haven't opened one, by name")
        XCTAssertEqual(people[0].guests.count, 2, "every app and device of theirs")
        XCTAssertEqual(people[0].summary(since: since).components(separatedBy: " · ").first, "2 devices")
    }

    /// Two devices that joined the same day are told apart by the time; one on a day of its own keeps the date alone.
    func testDevicesJoinedTheSameDayAreToldApartByTime() {
        let morning = calendar.date(from: DateComponents(year: 2026, month: 10, day: 14, hour: 9, minute: 5))!
        let evening = calendar.date(from: DateComponents(year: 2026, month: 10, day: 14, hour: 19, minute: 5))!
        let later = calendar.date(from: DateComponents(year: 2026, month: 10, day: 20, hour: 9, minute: 5))!
        XCTAssertEqual(SharingCopy.joinedLabels([morning, later], calendar: calendar), ["Joined Oct 14, 2026", "Joined Oct 20, 2026"])
        // iOS sets a narrow no-break space before AM and PM.
        XCTAssertEqual(SharingCopy.joinedLabels([morning, evening, later], calendar: calendar),
                       ["Joined Oct 14, 2026, 9:05\u{202F}AM", "Joined Oct 14, 2026, 7:05\u{202F}PM", "Joined Oct 20, 2026"])
    }

    func testTaggedDevicesSentence() {
        func machine(_ tagged: AdminTaggedDevices?) -> OwnerSharing.Machine {
            OwnerSharing.Machine(adminHost: "coach.tail1.ts.net", apps: [], guests: AdminGuestList(taggedDevices: tagged))
        }
        XCTAssertEqual(SharingList.taggedDevices([machine(AdminTaggedDevices(apps: 1, guests: 3, tailnet: 5))]),
                       "Your shareable apps and your guests’ devices use 4 of the 5 tagged devices in your Tailscale network. Tailscale’s plans include a set number and charge for more.")
        XCTAssertEqual(SharingList.taggedDevices([machine(AdminTaggedDevices(apps: 2, guests: 2, tailnet: 4))])?.contains("use all 4 tagged devices"), true)
        XCTAssertEqual(SharingList.taggedDevices([machine(AdminTaggedDevices(apps: 1, guests: 0, tailnet: 1))])?.contains("use the only tagged device"), true)
        XCTAssertNil(SharingList.taggedDevices([machine(nil)]), "not counted yet")
        XCTAssertNil(SharingList.taggedDevices([machine(AdminTaggedDevices(apps: 0, guests: 0, tailnet: 3))]), "nothing of Ovenlight's")
    }
}

final class AppMenuPlanTests: XCTestCase {
    private let t0 = Date(timeIntervalSince1970: 1_790_000_000)

    private func admin(shareable: Bool) -> AdminApp {
        AdminApp(slug: "coach", name: "Coach", url: "https://coach.tail1.ts.net/", online: true, shareable: shareable, guests: 0)
    }

    private func guest(_ name: String, app: String = "coach", removed: Bool = false) -> AdminGuest {
        AdminGuest(deviceId: "n\(name)", person: "p\(name)", name: name, app: app, claimedAt: t0,
                   removedAt: removed ? t0 : nil)
    }

    private func invite(_ to: String, app: String = "coach") -> AdminInvite {
        AdminInvite(id: "i\(to)", to: to, person: "p\(to)", app: app, state: AdminInvite.sent, expires: t0)
    }

    func testGroupsDevicesByPerson() {
        var pad = guest("Sam")
        pad.deviceId = "nPad"
        let sam = guest("Sam")
        let people = GuestPerson.all([sam, guest("Kim"), pad, guest("Sam", app: "notes"), guest("Lee", removed: true)])
        XCTAssertEqual(people.map(\.name), ["Sam", "Kim"])
        XCTAssertEqual(people[0].devices, "2 devices")
        XCTAssertEqual(people[1].devices, "1 device")
        XCTAssertEqual(people[1].id, "pKim")
    }

    /// A name that reads like one already there is its namesake, as the connector compares them:
    /// the iPhone's check can't pass what the connector refuses after Face ID.
    func testNamesakesAreFoundAsTheConnectorReadsNames() {
        let list = AdminGuestList(guests: [guest("Sam Ōno"), guest("Kim")], invites: [invite("Lee Park")])
        for typed in ["sam ōno", "Sam\u{200B} Ōno", "Sam\u{FE0F}\u{00A0}\u{3000}Ōno", "Sam   O\u{0304}no", "Sam\u{2800}Ōno", "KI\u{3164}M",
                      "  Lee\u{2009}Park ", "Kim\u{034F}"] {
            XCTAssertNotNil(GuestPerson.namesake(of: typed, in: list), typed)
        }
        XCTAssertEqual(GuestPerson.namesake(of: "Sam\u{200B} Ōno", in: list)?.id, "pSam Ōno")
        for typed in ["Sam", "SamŌno", "Kimm", "Lee"] {
            XCTAssertNil(GuestPerson.namesake(of: typed, in: list), typed)
        }
    }

    /// The connector folds case with Go's `strings.EqualFold`, character by character, and the
    /// iPhone's check says the same: it blocks no name the connector takes (Foundation reads ß as
    /// "ss", and İ as an i with a dot) and passes none it refuses (Foundation misses the Deseret
    /// capitals, which `EqualFold` folds).
    func testNamesakesFoldCaseAsTheConnectorDoes() {
        let list = AdminGuestList(guests: [guest("Straße"), guest("İpek"), guest("\u{1041D}"), guest("Σίσυφος"), guest("Sam")], invites: [])
        for typed in ["STRASSE", "i\u{307}pek"] {
            XCTAssertNil(GuestPerson.namesake(of: typed, in: list), "the connector takes \(typed)")
        }
        for typed in ["\u{10445}", "σίσυφοσ", "sam", "straße", "İPEK", "İpek\u{200B}"] {
            XCTAssertNotNil(GuestPerson.namesake(of: typed, in: list), "the connector refuses \(typed)")
        }
    }

    /// With several computers, each is headed as Pilot Light names it, never by an app node's
    /// MagicDNS name.
    func testAComputerIsHeadedByItsNameElseItsApps() throws {
        let app = { (slug: String) in AdminApp(slug: slug, name: slug.capitalized, url: "https://\(slug).t.ts.net/", online: true, shareable: true, guests: 0) }
        let machine = OwnerSharing.Machine(adminHost: "coach.t.ts.net", apps: [app("coach"), app("notes")])
        func status(_ computer: String?) throws -> PilotLightStore.Computer {
            var fields: [String: Any] = ["active": false, "refused": false, "apps": []]
            fields["computer"] = computer
            return .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: fields)))
        }
        XCTAssertEqual(machine.title(computers: ["coach.t.ts.net": try status("Riley’s Mac")]), "Riley’s Mac")
        XCTAssertEqual(machine.title(computers: ["coach.t.ts.net": try status(nil)]), "The computer with Coach and Notes")
        XCTAssertEqual(machine.title(computers: ["coach.t.ts.net": .tooOld(.install)]), "The computer with Coach and Notes")
        XCTAssertEqual(machine.title(computers: [:]), "The computer with Coach and Notes")
    }

    func testOwnerShareableAppCountsActiveGuestsOfThatApp() {
        let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.tail1.ts.net/")!)
        let guests = AdminGuestList(guests: [guest("Sam"), guest("Kim"), guest("Lee", removed: true), guest("Max", app: "notes")])
        let plan = AppMenuPlan.plan(for: app, admin: (admin(shareable: true), guests))
        XCTAssertEqual(plan, AppMenuPlan(share: .available, people: 2))
        XCTAssertEqual(AppMenuPlan.peopleTitle(2), "People (2)")
        XCTAssertEqual(AppMenuPlan.peopleTitle(0), "People")
    }

    func testOwnerAppNotShareableOffersNoPeople() {
        let app = WebApp(name: "Coach", startURL: URL(string: "https://coach.tail1.ts.net/")!)
        let plan = AppMenuPlan.plan(for: app, admin: (admin(shareable: false), AdminGuestList(guests: [guest("Sam")])))
        XCTAssertEqual(plan, AppMenuPlan(share: .notShareable))
    }

    /// Share stays in the menu, enabled, and opens the one command that starts sharing on its
    /// computer, which asks there who the app is for.
    func testAnAppThatIsntShareableNamesTheShareCommand() {
        let app = WebApp(name: "Budget", startURL: URL(string: "https://budget.tail1.ts.net/")!)
        XCTAssertEqual(AppMenuPlan.plan(for: app, admin: (admin(shareable: false), AdminGuestList())).share, .notShareable)
        XCTAssertEqual(AppMenuPlan.notShareableDetail, "Not shared yet. Set it up on your computer.")
        XCTAssertEqual(SharingCopy.shareCommand("budget"), "ovenlight share budget")
    }

    func testAppWithoutConnectorOffersNothing() {
        let app = WebApp(name: "Example", startURL: URL(string: "https://example.com/")!)
        XCTAssertEqual(AppMenuPlan.plan(for: app, admin: nil), AppMenuPlan())
    }

    func testGuestNeverSeesShareOrPeople() {
        var app = WebApp(name: "Echo", startURL: URL(string: "https://echo.tail5.ts.net/")!)
        app.membershipID = "m1"
        app.sharedBy = "Riley"
        // Even if the owner's view of a same-host app were at hand.
        let plan = AppMenuPlan.plan(for: app, admin: (admin(shareable: true), AdminGuestList()), ownersApps: 2)
        XCTAssertEqual(plan, AppMenuPlan(reportProblem: true, leaveOwner: "Riley"))
        XCTAssertEqual(AppMenuPlan.plan(for: app, admin: nil, ownersApps: 1), AppMenuPlan(reportProblem: true),
                       "with one app from Riley, Remove App is the way out")
    }

    /// A name a person already has can't go to a new one: Move waits, rather than asking for Face
    /// ID and then being refused. The words are the invite composer's.
    func testANewNameThatAPersonHasIsATakenName() {
        let list = AdminGuestList(guests: [guest("Sam")], invites: [invite("Kim", app: "notes")])
        XCTAssertEqual(GuestPerson.namesake(of: " sam ", in: list)?.name, "Sam")
        XCTAssertEqual(GuestPerson.namesake(of: "KIM", in: list)?.name, "Kim", "one with only an invite counts")
        XCTAssertNil(GuestPerson.namesake(of: "Sam L", in: list))
        let sam = GuestPerson.everyone(in: list)[0]
        XCTAssertEqual(SharingCopy.namesakeWarning(sam, listed: true, where: "above"),
                       "Sam is already in the list above. Choose them there, or use a name that tells them apart, like Sam L.")
        XCTAssertEqual(SharingCopy.namesakeWarning(sam, listed: false, where: "above"),
                       "Sam already has an invite. Use a name that tells them apart, like Sam L.")
    }

    /// The name typed to move a device is the name of the person it's moving from, who isn't
    /// among the choices: they have the device, not an invite.
    func testAMoveToTheDevicesOwnPersonsNameSaysTheyHaveIt() throws {
        let list = AdminGuestList(guests: [guest("Kim"), guest("Lee")])
        let kim = try XCTUnwrap(GuestPerson.everyone(in: list).first { $0.name == "Kim" })
        let choices = GuestPerson.invitable(in: list).filter { $0.id != kim.id }
        let namesake = try XCTUnwrap(GuestPerson.namesake(of: "kim", in: list))
        XCTAssertEqual(MoveDeviceSheet.warning(for: namesake, moving: kim, choices: choices),
                       "Kim already has this device. To move it to another Kim, use a name that tells them apart, like Kim L.")
        let lee = try XCTUnwrap(GuestPerson.namesake(of: "Lee", in: list))
        XCTAssertEqual(MoveDeviceSheet.warning(for: lee, moving: kim, choices: choices),
                       "Lee is already in the list above. Choose them there, or use a name that tells them apart, like Lee L.")
    }

    /// Removing a reviewer cancels the review invite too, and says what that means.
    func testRemovingAReviewerSaysTheReviewNeedsTheInvite() {
        XCTAssertEqual(SharingCopy.invitesCanceled(review: false), " Their unused invites are canceled too.")
        XCTAssertTrue(SharingCopy.invitesCanceled(review: true).hasSuffix(" " + SharingCopy.cancelReview))
        // Removing someone from one app cancels their open invites for it, as from every app.
        let expires = Date(timeIntervalSince1970: 1_790_000_000)
        var review = AdminInvite(id: "r", to: "App Review", person: "p", app: "coach", state: AdminInvite.sent, expires: expires)
        review.review = true
        let list = AdminGuestList(invites: [review])
        // From one app, the line names it: their invites to other apps stay.
        XCTAssertEqual(SharingCopy.invitesCanceled(list, person: "p", app: "coach", appName: "Coach"),
                       " Their unused invites to Coach are canceled too. " + SharingCopy.cancelReview)
        XCTAssertEqual(SharingCopy.invitesCanceled(list, person: "p"), SharingCopy.invitesCanceled(review: true))
        XCTAssertEqual(SharingCopy.invitesCanceled(list, person: "p", app: "notes", appName: "Notes"), "", "no invite for Notes")
        XCTAssertEqual(SharingCopy.invitesCanceled(list, person: "q"), "")
        // While choosing people to remove, the one that invite protects says why it can't be chosen.
        XCTAssertEqual(SharingPeopleList.detail("2 devices", selecting: false, reviewed: true), "2 devices")
        XCTAssertEqual(SharingPeopleList.detail("2 devices", selecting: true, reviewed: false), "2 devices")
        XCTAssertEqual(SharingPeopleList.detail("2 devices", selecting: true, reviewed: true), SharingCopy.cancelReview)
    }

    func testInviteChoicesLeaveOutAppReview() {
        var review = invite("App Review")
        review.review = true
        let list = AdminGuestList(guests: [guest("Sam")], invites: [invite("Kim", app: "notes"), review])
        XCTAssertEqual(GuestPerson.invitable(in: list).map(\.name), ["Sam", "Kim"])
        XCTAssertEqual(GuestPerson.everyone(in: list).map(\.name), ["Sam", "Kim", "App Review"], "still a name taken")
    }
}

@MainActor
final class LockManagerTests: XCTestCase {
    func testLocksOnlyOnceSomethingIsSaved() {
        var saved = false
        let lock = LockManager(hasSavedData: { saved }, defaults: .throwaway(for: self))
        let previous = lock.lockAfterSeconds
        defer { lock.lockAfterSeconds = previous }
        lock.lockAfterSeconds = 0
        XCTAssertFalse(lock.isLocked, "a new install has nothing to protect")
        lock.didEnterBackground()
        lock.willBecomeActive()
        XCTAssertFalse(lock.isLocked)
        saved = true
        lock.didEnterBackground()
        lock.willBecomeActive()
        XCTAssertTrue(lock.isLocked)
    }

    /// Turning the lock off asks first, and a cancel keeps the delay. A delay doesn't ask.
    func testTurningTheLockOffAsksFirst() async {
        let lock = LockManager(defaults: .throwaway(for: self))
        let previous = lock.lockAfterSeconds
        defer { lock.lockAfterSeconds = previous }
        lock.lockAfterSeconds = 300
        var asked: [String] = []
        await lock.setLockAfter(LockManager.off) { asked.append($0); return false }
        XCTAssertEqual(lock.lockAfterSeconds, 300, "canceled")
        await lock.setLockAfter(LockManager.off) { asked.append($0); return true }
        XCTAssertEqual(lock.lockAfterSeconds, LockManager.off)
        XCTAssertEqual(asked, ["Turn off Ovenlight’s lock", "Turn off Ovenlight’s lock"])
        await lock.setLockAfter(60) { _ in XCTFail("a delay doesn't ask"); return false }
        XCTAssertEqual(lock.lockAfterSeconds, 60)
    }
}

final class PageDialogTests: XCTestCase {
    func testAPagesTextIsCutWithoutSplittingACharacter() {
        XCTAssertEqual(PageDialogs.cut("short"), "short")
        let long = PageDialogs.cut(String(repeating: "x", count: 5_000_000))
        XCTAssertEqual(long.utf16.count, 4_001)
        XCTAssertEqual(long.last, "\u{2026}")
        // A face that would straddle the cut goes whole.
        let emoji = PageDialogs.cut(String(repeating: "x", count: 3_999) + "\u{1F600}" + "y")
        XCTAssertEqual(emoji, String(repeating: "x", count: 3_999) + "\u{2026}")
    }

    /// Past three dialogs in a row, each within a second of the last one closing, each offers
    /// the way out, however long it was read.
    func testADialogLoopEnds() {
        var now = ContinuousClock.now
        var dialogs = PageDialogs(now: { now })
        for _ in 1...PageDialogs.loopCount {
            XCTAssertFalse(dialogs.next())
            now += .seconds(20)
            dialogs.closed()
            now += .milliseconds(900)
        }
        XCTAssertTrue(dialogs.next(), "the fourth in a row")
        dialogs.closed()
        now += .seconds(2)
        XCTAssertFalse(dialogs.next(), "a pause starts a new run")
    }
}

@MainActor
final class DialogAnswerTests: XCTestCase {
    func testAnswersOnceAndFallsBackWhenLetGoUnanswered() async {
        var answers: [String?] = []
        let answer = DialogAnswer<String?>(fallback: nil) { answers.append($0) }
        answer("Sam")
        answer("again")
        XCTAssertEqual(answers, ["Sam"])

        let fellBack = expectation(description: "a dialog taken away still answers")
        _ = DialogAnswer(fallback: false) { confirmed in
            XCTAssertFalse(confirmed)
            fellBack.fulfill()
        }
        await fulfillment(of: [fellBack], timeout: 1)
    }
}

/// Answers each host's whoami as `answers` says, by host.
private final class WhoamiProtocol: URLProtocol {
    static var answers: [String: (status: Int, body: Data)] = [:]

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let url = request.url, let answer = url.host.flatMap({ Self.answers[$0] }) else { return }
        client?.urlProtocol(self, didReceive: HTTPURLResponse(url: url, statusCode: answer.status, httpVersion: nil, headerFields: nil)!,
                            cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: answer.body)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}
