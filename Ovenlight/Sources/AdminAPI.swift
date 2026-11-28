import Foundation
import os

// The owner's admin API on the connector: HTTPS on port 8443 of every app node, JSON,
// owner only (WhoIs), closed to guests by policy. Changes need `X-Ovenlight-Request: 1`.
// Types mirror the views in connector/wire.go (its testdata/wire files pin them). Only
// what identifies a record is required; the rest falls back, and each list decodes one
// record at a time, so a connector newer or older than this app still fills its screens.

/// One published app, as `GET /v1/apps` lists it.
struct AdminApp: Decodable, Equatable, Identifiable {
    var slug: String
    var name: String
    var url: String?
    /// The app answers on its local port.
    var online: Bool
    var shareable: Bool
    var guests: Int
    /// Whose iPhones keep a Keep Warm copy: owner, everyone or off. Nil from a connector
    /// that predates Keep Warm.
    var keepWarm: String? = nil
    /// Tailscale's stable node ID of the app's node, nil while the app is stopped or starting.
    var node: String? = nil

    var id: String { slug }
    var guestsKeepCopies: Bool { keepWarm == "everyone" }
    var host: String? { url.flatMap { URL(string: $0)?.host }.map(Discovery.normalizedHost) }
}

extension AdminApp {
    /// A slug as the connector names one (`slugPattern`, connector/config.go). An app's tile
    /// falls back to an address built from it, so an app with another slug is left out. `\z`,
    /// since ICU's `$` also matches before a final newline.
    static let slugPattern = #"^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\z"#

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        slug = try c.decode(String.self, forKey: .slug)
        guard slug.range(of: Self.slugPattern, options: .regularExpression) != nil else {
            throw DecodingError.dataCorruptedError(forKey: .slug, in: c, debugDescription: "not a slug")
        }
        name = try c.decode(String.self, forKey: .name)
        // Only an address that names a host, which the tile opens.
        url = (try? c.decodeIfPresent(String.self, forKey: .url)).flatMap { URL(string: $0)?.host != nil ? $0 : nil }
        online = (try? c.decodeIfPresent(Bool.self, forKey: .online)) ?? false
        shareable = (try? c.decodeIfPresent(Bool.self, forKey: .shareable)) ?? false
        guests = (try? c.decodeIfPresent(Int.self, forKey: .guests)) ?? 0
        keepWarm = try? c.decodeIfPresent(String.self, forKey: .keepWarm)
        node = (try? c.decodeIfPresent(String.self, forKey: .node)).flatMap { $0.isEmpty ? nil : $0 }
    }

    private enum CodingKeys: String, CodingKey { case slug, name, url, online, shareable, guests, keepWarm, node }
}

struct AdminInvite: Decodable, Equatable, Identifiable {
    static let sent = "sent"

    var id: String
    /// Whom it's for, or a group invite's label ("Family chat").
    var to: String
    /// Who the invite admits; see `AdminGuest.person`. Empty for a group invite, which
    /// belongs to no one: each who joins becomes their own person.
    var person: String
    var app: String
    var state: String
    var expires: Date
    /// Made with `ovenlight share --review` for Apple's App Review.
    var review: Bool?
    /// One link for several phones (`places`), of which `joined` have joined.
    var group = false
    var joined = 0
    var places = 0
    /// Why the connector canceled a group link itself, which lists until the link would
    /// have expired.
    var canceledWhy: String?

    /// When it expires, as people say it: "in 7 days", "tomorrow". Days rather than weeks,
    /// or a new invite would expire "next week". Counted in `calendar`'s days from `now`, so
    /// one that ends just before midnight after a clock change is a day sooner.
    func expiresIn(now: Date = .now, calendar: Calendar = .autoupdatingCurrent) -> String {
        // The anchored style says where its anchor is, seen from the date it formats.
        now.formatted(Date.AnchoredRelativeFormatStyle(anchor: expires, allowedFields: [.year, .month, .day, .hour, .minute, .second],
                                                       presentation: .named, calendar: calendar))
    }
}

extension AdminInvite {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        app = try c.decode(String.self, forKey: .app)
        state = try c.decode(String.self, forKey: .state)
        expires = try c.decode(Date.self, forKey: .expires)
        to = (try? c.decodeIfPresent(String.self, forKey: .to)) ?? ""
        person = (try? c.decodeIfPresent(String.self, forKey: .person)) ?? ""
        review = try? c.decodeIfPresent(Bool.self, forKey: .review)
        group = (try? c.decodeIfPresent(Bool.self, forKey: .group)) ?? false
        joined = (try? c.decodeIfPresent(Int.self, forKey: .joined)) ?? 0
        places = (try? c.decodeIfPresent(Int.self, forKey: .places)) ?? 0
        canceledWhy = (try? c.decodeIfPresent(String.self, forKey: .canceledWhy)).map(AdminAPI.shown)
    }

    private enum CodingKeys: String, CodingKey { case id, to, person, app, state, expires, review, group, joined, places, canceledWhy }
}

struct AdminGuest: Decodable, Equatable, Identifiable {
    var deviceId: String
    /// The person the device belongs to, the same on every device and app of theirs.
    var person: String
    var name: String
    var app: String
    var claimedAt: Date
    var removedAt: Date?
    /// The day this device last used the app, if it has since the list's `openedSince`: the
    /// start of the day the connector names, on this iPhone's calendar.
    var lastOpened: Date?
    /// The invite the device joined with.
    var inviteId: String?
    /// Whether that invite was made for Apple's App Review, which the connector won't move.
    var review: Bool?

    var id: String { "\(deviceId)/\(app)" }
    var isActive: Bool { removedAt == nil }
}

extension AdminGuest {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        deviceId = try c.decode(String.self, forKey: .deviceId)
        person = try c.decode(String.self, forKey: .person)
        app = try c.decode(String.self, forKey: .app)
        claimedAt = try c.decode(Date.self, forKey: .claimedAt)
        name = (try? c.decodeIfPresent(String.self, forKey: .name)) ?? ""
        removedAt = try? c.decodeIfPresent(Date.self, forKey: .removedAt)
        lastOpened = (try? c.decodeIfPresent(String.self, forKey: .lastOpened)).flatMap { AdminAPI.parseDay($0) }
        inviteId = try? c.decodeIfPresent(String.self, forKey: .inviteId)
        review = try? c.decodeIfPresent(Bool.self, forKey: .review)
    }

    private enum CodingKeys: String, CodingKey { case deviceId, person, name, app, claimedAt, removedAt, lastOpened, inviteId, review }
}

/// One person's active devices, for listing and removing guests together.
struct GuestPerson: Identifiable, Equatable {
    var id: String
    var name: String
    var guests: [AdminGuest]

    /// Groups active guests by person, in order of who joined first.
    static func all(_ guests: [AdminGuest]) -> [GuestPerson] {
        var out: [GuestPerson] = []
        for guest in guests where guest.isActive {
            if let i = out.firstIndex(where: { $0.id == guest.person }) {
                out[i].guests.append(guest)
                out[i].name = guest.name
            } else {
                out.append(GuestPerson(id: guest.person, name: guest.name, guests: [guest]))
            }
        }
        return out
    }

    /// Everyone shared with or invited on a machine, any app, as the connector counts them
    /// when it checks a name.
    static func everyone(in list: AdminGuestList) -> [GuestPerson] {
        var out = all(list.guests)
        for invite in list.invites where !out.contains(where: { $0.id == invite.person }) {
            out.append(GuestPerson(id: invite.person, name: invite.to, guests: []))
        }
        return out
    }

    /// Someone already shared with or invited who has the typed name, as the connector
    /// compares it: a new person can't take it.
    static func namesake(of name: String, in list: AdminGuestList) -> GuestPerson? {
        everyone(in: list).first { sameName($0.name, name) }
    }

    /// The connector's `sameName`: `nameKey`s that are equal without case. Go's `strings.EqualFold`
    /// folds each character on its own, by Unicode's simple case folding (ß stays ß, İ is no "i"
    /// with a dot), where Foundation's `caseInsensitiveCompare` folds whole strings, and only
    /// the scripts it knows.
    static func sameName(_ a: String, _ b: String) -> Bool {
        nameKey(a).unicodeScalars.elementsEqual(nameKey(b).unicodeScalars) { folded($0) == folded($1) }
    }

    /// A character's simple case fold: the lowercase of its uppercase, each when it is one
    /// character. The dotless ı folds to nothing, and three characters whose uppercase is
    /// several fold to the ones they pair with.
    private static func folded(_ c: Unicode.Scalar) -> Unicode.Scalar {
        switch c {
        case "\u{131}": return c
        case "\u{1FD3}": return "\u{390}"
        case "\u{1FE3}": return "\u{3B0}"
        case "\u{FB06}": return "\u{FB05}"
        default: break
        }
        func one(_ text: String) -> Unicode.Scalar? { text.unicodeScalars.count == 1 ? text.unicodeScalars.first : nil }
        let upper = one(c.properties.uppercaseMapping) ?? c
        return one(upper.properties.lowercaseMapping) ?? upper
    }

    /// A name as it reads, as the connector's `nameKey` has it, for comparing only: without the
    /// characters that don't show (format characters, variation selectors, the other
    /// default-ignorable ones such as the Hangul fillers), every run of spaces of any kind
    /// (the Braille blank too) as one plain space, trimmed, and composed last.
    static func nameKey(_ name: String) -> String {
        var words: [String] = []
        var word = String.UnicodeScalarView()
        for scalar in name.unicodeScalars {
            let kind = scalar.properties
            if kind.generalCategory == .format || kind.isVariationSelector || kind.isDefaultIgnorableCodePoint { continue }
            if kind.isWhitespace || scalar == "\u{2800}" {
                if !word.isEmpty { words.append(String(word)) }
                word = String.UnicodeScalarView()
            } else {
                word.append(scalar)
            }
        }
        if !word.isEmpty { words.append(String(word)) }
        return words.joined(separator: " ").precomposedStringWithCanonicalMapping
    }

    /// Those to offer for another invite: everyone but App Review while a review invite (made
    /// in the terminal) is open.
    static func invitable(in list: AdminGuestList) -> [GuestPerson] {
        let review = Set(list.invites.filter { $0.review == true }.map(\.person))
        return everyone(in: list).filter { !review.contains($0.id) }
    }

    /// How many devices, each counted once whatever apps it has: "2 devices". Guest phones
    /// join under random names, which would tell the owner nothing.
    var devices: String {
        let count = Set(guests.map(\.deviceId)).count
        return count == 1 ? "1 device" : "\(count) devices"
    }

    /// "2 devices · opened today": how many devices, and when they last opened the apps of
    /// `guests`.
    func summary(since: Date?) -> String {
        "\(devices) · \(GuestActivity(guests, since: since).phrase())"
    }

    /// Everyone with a device in any app, those who opened one most recently first, so the
    /// people who stopped gather at the end.
    static func byActivity(_ list: AdminGuestList) -> [GuestPerson] {
        func last(_ person: GuestPerson) -> Date {
            GuestActivity(person.guests, since: list.openedSince).lastOpened ?? .distantPast
        }
        return all(list.guests).sorted { a, b in
            let (x, y) = (last(a), last(b))
            return x != y ? x > y : a.name.localizedStandardCompare(b.name) == .orderedAscending
        }
    }
}

/// When someone last opened an app, from their guest records: the day the connector noted,
/// or what its silence means given when it began noting (`openedSince`).
enum GuestActivity: Equatable {
    case opened(Date)
    /// They joined before the connector began noting, and haven't opened it since then.
    case notSince(Date)
    case notYet
    /// From a connector that doesn't note opens: only when they joined.
    case joined(Date)

    init(_ guests: [AdminGuest], since: Date?) {
        if let last = guests.compactMap(\.lastOpened).max() {
            self = .opened(last)
        } else if let since {
            self = guests.contains { $0.claimedAt < since } ? .notSince(since) : .notYet
        } else {
            self = .joined(guests.map(\.claimedAt).min() ?? .now)
        }
    }

    var lastOpened: Date? { if case .opened(let date) = self { date } else { nil } }

    /// "opened today", "not opened since Oct 14", "not opened yet", or "joined 3 days ago".
    func phrase(now: Date = .now, calendar: Calendar = .current) -> String {
        switch self {
        case .opened(let date):
            return "opened \(Self.day(date, now: now, calendar: calendar))"
        case .notSince(let date):
            var style = Date.FormatStyle.dateTime.month(.abbreviated).day()
            if !calendar.isDate(date, equalTo: now, toGranularity: .year) { style = style.year() }
            style.calendar = calendar
            style.timeZone = calendar.timeZone
            return "not opened since \(date.formatted(style))"
        case .notYet:
            return "not opened yet"
        case .joined(let date):
            return "joined \(date.formatted(.relative(presentation: .named)))"
        }
    }

    /// The phrase as a caption of its own: "Opened today".
    var caption: String {
        let text = phrase()
        return text.prefix(1).uppercased() + text.dropFirst()
    }

    /// A day as people say it: "today", "yesterday", "3 days ago", "last week".
    static func day(_ date: Date, now: Date = .now, calendar: Calendar = .current) -> String {
        let formatter = RelativeDateTimeFormatter()
        formatter.dateTimeStyle = .named
        formatter.calendar = calendar
        // From midnight to midnight, so the formatter never gets down to hours.
        let (day, today) = (calendar.startOfDay(for: date), calendar.startOfDay(for: now))
        return day < today ? formatter.localizedString(for: day, relativeTo: today) : formatter.localizedString(from: DateComponents(day: 0))
    }
}

/// The tailnet's tagged devices, which Tailscale's plans count apart from people's own:
/// the connector's shareable apps and guest devices, and every tagged device.
struct AdminTaggedDevices: Decodable, Equatable {
    var apps: Int
    var guests: Int
    var tailnet: Int
}

struct AdminGuestList: Decodable, Equatable {
    var guests: [AdminGuest]
    var invites: [AdminInvite]
    /// Group links, apart from people's invites: open ones, and those the connector canceled.
    var groupInvites: [AdminInvite]
    /// When the connector began noting when guests open apps; nil from one that doesn't.
    var openedSince: Date?
    /// As of the connector's last sync with the tailnet.
    var taggedDevices: AdminTaggedDevices?
    /// What the connector can do that older ones can't: "group" invites, and "move" a device
    /// to another person. An older connector lists nothing, and is offered neither.
    var can: Set<String>

    init(guests: [AdminGuest] = [], invites: [AdminInvite] = [], groupInvites: [AdminInvite] = [], openedSince: Date? = nil,
         taggedDevices: AdminTaggedDevices? = nil, can: Set<String> = []) {
        self.guests = guests
        self.invites = invites
        self.groupInvites = groupInvites
        self.openedSince = openedSince
        self.taggedDevices = taggedDevices
        self.can = can
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        guests = (try? c.decodeIfPresent(EachDecoded<AdminGuest>.self, forKey: .guests))?.elements ?? []
        invites = (try? c.decodeIfPresent(EachDecoded<AdminInvite>.self, forKey: .invites))?.elements ?? []
        groupInvites = (try? c.decodeIfPresent(EachDecoded<AdminInvite>.self, forKey: .groupInvites))?.elements ?? []
        openedSince = try? c.decodeIfPresent(Date.self, forKey: .openedSince)
        taggedDevices = try? c.decodeIfPresent(AdminTaggedDevices.self, forKey: .taggedDevices)
        can = Set((try? c.decodeIfPresent([String].self, forKey: .can)) ?? [])
    }

    private enum CodingKeys: String, CodingKey { case guests, invites, groupInvites, openedSince, taggedDevices, can }

    var offersGroupInvites: Bool { can.contains("group") }
    var offersMove: Bool { can.contains("move") }

    /// Whether these guests' device can move to another person: not one that joined through a
    /// review invite, which the connector refuses.
    func canMove(_ guests: [AdminGuest]) -> Bool {
        offersMove && !guests.contains { $0.review == true }
    }

    /// The open group links these guests joined through, which removing them cancels.
    func openGroups(of guests: [AdminGuest]) -> [AdminInvite] {
        let used = Set(guests.compactMap(\.inviteId))
        return groupInvites.filter { $0.state == AdminInvite.sent && used.contains($0.id) }
    }

    /// Whether the person has an open invite, for `app` or any: removing them cancels those.
    func hasOpenInvites(_ person: String, app: String? = nil, review: Bool = false) -> Bool {
        invites.contains { $0.person == person && $0.state == AdminInvite.sent && (app == nil || $0.app == app) && (!review || $0.review == true) }
    }
}

/// A minted invite. `link`, the universal link to send, carries the key and is shown once.
struct AdminShareResult: Decodable, Equatable {
    var invite: AdminInvite
    var link: String?
    /// The connector's wording of the message to send, as `ovenlight share` words it.
    var sentMessage: String?

    private enum CodingKeys: String, CodingKey { case invite, link, sentMessage = "message" }

    /// What the owner sends: the connector's message, or just the link without one.
    var message: String {
        sentMessage.flatMap { $0.isEmpty ? nil : $0 } ?? link ?? ""
    }
}

/// Where a guest device goes: someone new, by the name the owner types, or someone already
/// shared with, by their person ID.
enum AdminMoveTarget: Equatable {
    case new(String)
    case person(String)

    var body: [String: String] {
        switch self {
        case .new(let name): ["to": name]
        case .person(let id): ["person": id]
        }
    }
}

/// A device moved: all the phone reads of the answer, since it refreshes the list after.
struct AdminMoveResult: Decodable, Equatable {
    /// What didn't go as it should though the device moved, such as saving it or retagging.
    var errors: [String]?

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        errors = (try? c.decodeIfPresent([String].self, forKey: .errors))?.map(AdminAPI.warning)
    }

    private enum CodingKeys: String, CodingKey { case errors }
}

struct AdminRevokeResult: Decodable, Equatable {
    var removed: [AdminGuest]
    var errors: [String]?

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        removed = (try? c.decodeIfPresent(EachDecoded<AdminGuest>.self, forKey: .removed))?.elements ?? []
        errors = (try? c.decodeIfPresent([String].self, forKey: .errors))?.map(AdminAPI.warning)
    }

    private enum CodingKeys: String, CodingKey { case removed, errors }
}

struct AdminFeedback: Decodable, Equatable, Identifiable {
    var id: String
    var at: Date
    var app: String
    var from: String
    var role: String
    var device: String?
    var pageUrl: String?
    var note: String
    var screenshot: String?

    var hasScreenshot: Bool { !(screenshot ?? "").isEmpty }
    var isFromGuest: Bool { role == "guest" }
}

extension AdminFeedback {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        at = try c.decode(Date.self, forKey: .at)
        app = try c.decode(String.self, forKey: .app)
        from = (try? c.decodeIfPresent(String.self, forKey: .from)) ?? ""
        role = (try? c.decodeIfPresent(String.self, forKey: .role)) ?? ""
        note = (try? c.decodeIfPresent(String.self, forKey: .note)) ?? ""
        device = try? c.decodeIfPresent(String.self, forKey: .device)
        pageUrl = try? c.decodeIfPresent(String.self, forKey: .pageUrl)
        screenshot = try? c.decodeIfPresent(String.self, forKey: .screenshot)
    }

    private enum CodingKeys: String, CodingKey {
        case id, at, app, from, role, device, pageUrl, note, screenshot
    }
}

enum AdminAPI {
    static let port = 8443
    static let header = "X-Ovenlight-Request"
    /// The connector's version, on each of its answers.
    static let versionHeader = "Ovenlight-Connector-Version"
    /// The answering computer's code (connector/cmd_pilot.go `computerCode`), on each of its
    /// admin answers: what `OwnerSharing.unpublished` keys a computer's listing by.
    static let computerHeader = "Ovenlight-Computer"

    /// The computer code `response` states, nil when it states none or one of another shape.
    static func computer(_ response: HTTPURLResponse?) -> String? {
        response?.value(forHTTPHeaderField: computerHeader).flatMap {
            $0.range(of: #"^[0-9a-f]{4}(-[0-9a-f]{4}){4}\z"#, options: .regularExpression) != nil ? $0 : nil
        }
    }

    /// Go's time.Time JSON: RFC 3339 with up to nine fractional digits.
    static func parseDate(_ text: String) -> Date? {
        if let date = try? Date.ISO8601FormatStyle().parse(text) { return date }
        // Foundation's parser takes milliseconds, not Go's nanoseconds: trim the fraction.
        guard let dot = text.firstIndex(of: ".") else { return nil }
        let after = text[text.index(after: dot)...]
        let digits = String(after.prefix { $0.isNumber })
        let rest = String(after.dropFirst(digits.count))
        let trimmed = String(text[..<dot]) + "." + String((digits + "000").prefix(3)) + rest
        return try? Date.ISO8601FormatStyle(includingFractionalSeconds: true).parse(trimmed)
    }

    /// A day the connector names as 2026-10-13: its start in this iPhone's time zone, so it
    /// reads as the same day whatever the time zones. The day is Gregorian, whatever calendar
    /// the iPhone uses.
    static func parseDay(_ text: String, calendar: Calendar = .current) -> Date? {
        let parts = text.split(separator: "-").compactMap { Int($0) }
        guard parts.count == 3 else { return nil }
        var gregorian = Calendar(identifier: .gregorian)
        gregorian.timeZone = calendar.timeZone
        return gregorian.date(from: DateComponents(year: parts[0], month: parts[1], day: parts[2]))
    }

    static var decoder: JSONDecoder {
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .custom { decoder in
            let text = try decoder.singleValueContainer().decode(String.self)
            guard let date = parseDate(text) else {
                throw DecodingError.dataCorrupted(.init(codingPath: decoder.codingPath, debugDescription: "not a date: \(text)"))
            }
            return date
        }
        return decoder
    }

    static func url(host: String, path: String) -> URL? {
        URL(string: "https://\(host):\(port)\(path)")
    }

    /// Builds a request. Anything that changes something carries the header the
    /// connector requires, which a web page can't add without a CORS preflight.
    static func request(host: String, method: String, path: String, json: Data? = nil) -> URLRequest? {
        guard let url = url(host: host, path: path) else { return nil }
        var request = URLRequest(url: url)
        request.httpMethod = method
        if method != "GET" { request.setValue("1", forHTTPHeaderField: header) }
        if let json {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = json
        }
        return request
    }

    static func path(_ base: String, _ component: String) -> String {
        var allowed = CharacterSet.urlPathAllowed
        allowed.remove("/")
        return base + (component.addingPercentEncoding(withAllowedCharacters: allowed) ?? component)
    }

    /// The `{"error": "...", "code": "..."}` the connector answers with. One longer than a
    /// connector writes, which a sharer's could send to stall the phone drawing it, is left
    /// for the caller's own words.
    static func errorMessage(_ data: Data) -> String? {
        (try? JSONDecoder().decode(ErrorBody.self, from: data.shallowJSON()))?.error.flatMap { $0.utf8.count <= 1000 ? shown($0) : nil }
    }

    /// A connector's message as the phone shows it, read through here: a connector marks
    /// commands with backticks, which the phone would show as they are.
    static func shown(_ message: String) -> String {
        message.replacingOccurrences(of: "`", with: "")
    }

    /// One of an answer's `errors` as the phone shows it: a sentence of its own, so it starts
    /// with a capital, as `AdminError.message` does.
    static func warning(_ message: String) -> String {
        let text = shown(message)
        return text.prefix(1).uppercased() + text.dropFirst()
    }

    fileprivate struct ErrorBody: Decodable {
        var error: String?
        var code: String?
    }
}

/// What went wrong, as the connector names it: `code` in its JSON errors, or the
/// `Ovenlight-Error` header on its plain-text refusals. Callers act only on these, never on
/// an error's words: a missing code, or one this version doesn't know, is an unknown
/// failure that never ends access or deletes anything.
enum ConnectorError: String {
    case notInvited = "not_invited"
    case usedElsewhere = "used_elsewhere"
    case otherPerson = "other_person"
    case ownerOnly = "owner_only"
    case notFound = "not_found"
    case badRequest = "bad_request"
    case nameTaken = "name_taken"
    case unknownCaller = "unknown_caller"
    case rateLimited = "rate_limited"
    case tooLarge = "too_large"
    /// A request named another app node than the one that answered (`WebCoordinator.nodeHeader`).
    case otherNode = "other_node"
    case unavailable

    static let header = "Ovenlight-Error"

    init?(header: String?, body: Data) {
        let code = (try? JSONDecoder().decode(AdminAPI.ErrorBody.self, from: body.shallowJSON()))?.code ?? header
        guard let known = code.flatMap({ Self(rawValue: $0.trimmingCharacters(in: .whitespaces)) }) else { return nil }
        self = known
    }

    init?(_ response: URLResponse?, body: Data) {
        self.init(header: (response as? HTTPURLResponse)?.value(forHTTPHeaderField: Self.header), body: body)
    }
}

enum AdminError: Error, Equatable {
    case notOwner
    case unreachable
    case failed(String)
    /// The connector's 404 `not_found`: for a route it doesn't have, its version is older
    /// than the route. `connector` is the version it says it is (`AdminAPI.versionHeader`).
    case notFound(String, connector: String? = nil)

    var message: String {
        switch self {
        case .notOwner: return "The Ovenlight connector on this computer is set up for another owner. To make it yours, run ovenlight setup-sharing --owner with your login there."
        case .unreachable: return "Couldn’t reach the computer. It may be asleep or offline."
        case .failed(let message), .notFound(let message, _): return message.prefix(1).uppercased() + message.dropFirst()
        }
    }

    /// For the log, which is public: the case only, since the connector's words can name an
    /// app or a person.
    var logDescription: String {
        switch self {
        case .notOwner: "notOwner"
        case .unreachable: "unreachable"
        case .failed: "failed"
        case .notFound: "notFound"
        }
    }

    /// The connector's words, or that the computer didn't answer.
    static func message(for failure: Error) -> String {
        (failure as? AdminError)?.message ?? unreachable.message
    }
}

/// Talks to one connector's admin API through the owner's own node.
struct AdminClient {
    let host: String
    let session: URLSession

    private static let retryableSafely: Set<Int> = [NSURLErrorBadURL, NSURLErrorCannotConnectToHost, NSURLErrorCannotFindHost]
    /// Not timeouts: a machine that didn't answer in the request's time won't the next.
    private static let retryable: Set<Int> = retryableSafely.union([NSURLErrorNetworkConnectionLost])

    /// `body` goes as JSON, or `json` as it is.
    func send<T: Decodable>(_ method: String, _ path: String, body: [String: String]? = nil, json: Data? = nil, as type: T.Type) async throws -> T {
        try Self.decode(T.self, from: try await raw(method, path, json: json ?? body.flatMap { try? JSONEncoder().encode($0) }))
    }

    private static func decode<T: Decodable>(_ type: T.Type, from data: Data) throws -> T {
        do {
            return try AdminAPI.decoder.decode(T.self, from: data.shallowJSON())
        } catch {
            throw AdminError.failed("The Ovenlight connector on this computer sent a reply this version of the app doesn’t understand. Update both to the latest version.")
        }
    }

    func raw(_ method: String, _ path: String, json: Data? = nil) async throws -> Data { try await answer(method, path, json: json).data }

    /// Sends a request, for its body and the answer it came in. A lost first WireGuard
    /// handshake shows up as a connection failure; a GET retries those, a change only when it
    /// can't have been sent.
    private func answer(_ method: String, _ path: String, json: Data? = nil) async throws -> (data: Data, response: HTTPURLResponse?) {
        guard let request = AdminAPI.request(host: host, method: method, path: path, json: json) else { throw AdminError.unreachable }
        let retryable = method == "GET" ? Self.retryable : Self.retryableSafely
        var attempt = 0
        while true {
            attempt += 1
            do {
                let (data, response) = try await session.cappedData(for: request)
                let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                switch status {
                case 200: return (data, response as? HTTPURLResponse)
                case 403 where ConnectorError(response, body: data) == .ownerOnly:
                    throw AdminError.notOwner
                case 404 where ConnectorError(response, body: data) == .notFound:
                    throw AdminError.notFound(AdminAPI.errorMessage(data) ?? "The Ovenlight connector on this computer doesn’t have this yet. Update it there.",
                                              connector: (response as? HTTPURLResponse)?.value(forHTTPHeaderField: AdminAPI.versionHeader))
                default: throw AdminError.failed(AdminAPI.errorMessage(data) ?? "The Ovenlight connector on this computer returned an error (\(status)). Run ovenlight doctor there.")
                }
            } catch let error as URLError where retryable.contains(error.code.rawValue) && attempt < 3 {
                try await Task.sleep(for: .milliseconds(600 * attempt))
            } catch is URLError {
                throw AdminError.unreachable
            }
        }
    }

    /// With the positions of entries this version can't read, which leave the listing in doubt,
    /// and the code of the computer that answered (`AdminAPI.computer`).
    func apps() async throws -> (computer: String?, apps: EachDecoded<AdminApp>) {
        let (data, response) = try await answer("GET", "/v1/apps")
        return (AdminAPI.computer(response), try Self.decode(EachDecoded<AdminApp>.self, from: data))
    }
    func guests() async throws -> AdminGuestList { try await send("GET", "/v1/guests", as: AdminGuestList.self) }
    func feedback(limit: Int = 100) async throws -> [AdminFeedback] {
        try await send("GET", "/v1/feedback?limit=\(limit)", as: EachDecoded<AdminFeedback>.self).elements
    }
    func screenshot(_ id: String) async throws -> Data {
        try await raw("GET", AdminAPI.path("/v1/feedback/", id) + "/screenshot")
    }
    func createInvite(to name: String, app slug: String) async throws -> AdminShareResult {
        try await send("POST", "/v1/invites", body: ["to": name, "app": slug], as: AdminShareResult.self)
    }
    /// An invite for someone already shared with: another app, or another device.
    func createInvite(person: String, app slug: String) async throws -> AdminShareResult {
        try await send("POST", "/v1/invites", body: ["person": person, "app": slug], as: AdminShareResult.self)
    }
    /// One link for a group chat: each who joins types their name and becomes their own person.
    func createGroupInvite(_ label: String, app slug: String) async throws -> AdminShareResult {
        try await send("POST", "/v1/invites", body: ["group": label, "app": slug], as: AdminShareResult.self)
    }
    func cancelInvite(_ id: String) async throws -> AdminInvite {
        try await send("DELETE", AdminAPI.path("/v1/invites/", id), as: AdminInvite.self)
    }
    /// Removes a person from one app, every device of theirs.
    func removeGuest(_ person: GuestPerson, app slug: String) async throws -> AdminRevokeResult {
        try await send("DELETE", AdminAPI.path("/v1/guests/", person.id) + "?app=\(slug)&by=person",
                       as: AdminRevokeResult.self)
    }
    /// Removes a person from every app: all their devices, and their unused invites.
    func removePerson(_ id: String) async throws -> AdminRevokeResult {
        try await send("DELETE", AdminAPI.path("/v1/guests/", id) + "?by=person", as: AdminRevokeResult.self)
    }
    /// Puts a device, with every app it has, under another person.
    func moveDevice(_ id: String, to target: AdminMoveTarget) async throws -> AdminMoveResult {
        try await send("POST", AdminAPI.path("/v1/guests/", id) + "/move", body: target.body, as: AdminMoveResult.self)
    }
    /// Removes one device from every app.
    func removeDevice(_ id: String) async throws -> AdminRevokeResult {
        try await send("DELETE", AdminAPI.path("/v1/guests/", id), as: AdminRevokeResult.self)
    }
}

/// What the owner's connectors report, for the Sharing screen and the app menu's Share.
/// One connector serves the same admin API on each of its app nodes, so Ovenlight asks one
/// node per machine once it knows which hosts share a machine (see `load`).
@MainActor
final class OwnerSharing: ObservableObject {
    static let listings = UnbackedRecord(file: SavedJSON.directory.appendingPathComponent("owner-listings.json"))
    static let shared = OwnerSharing()

    struct Machine: Identifiable, Equatable {
        /// The app node Ovenlight talks to.
        var adminHost: String
        var apps: [AdminApp]
        var guests = AdminGuestList()
        var feedback: [AdminFeedback] = []
        /// Why the last refresh couldn't read this machine, which then shows as it was before.
        var problem: String?
        var id: String { adminHost }

        /// What a screen with several computers heads this one with, as Pilot Light names it
        /// (`PilotLightCopy.computer`): the name the connector gave, else its apps.
        func title(computers: [String: PilotLightStore.Computer]) -> String {
            var name: String?
            if case .status(let status)? = computers[adminHost] { name = status.computer }
            return PilotLightCopy.computer(name, apps: apps.map(\.name), start: true)
        }
    }

    /// One computer's answer to its app listing, as `unpublished` reads it: the code it
    /// stated (`AdminAPI.computer`), each app with the host and node it stated, none for an
    /// app stopped or still starting, and whether every entry could be read.
    struct Listing {
        var adminHost: String
        var computer: String?
        var apps: [LastListing.ListedApp]
        var complete: Bool

        init(adminHost: String, computer: String?, apps: [LastListing.ListedApp], complete: Bool = true) {
            (self.adminHost, self.computer, self.apps, self.complete) = (adminHost, computer, apps, complete)
        }

        init(adminHost: String, computer: String?, _ answer: EachDecoded<AdminApp>) {
            self.init(adminHost: adminHost, computer: computer, apps: answer.elements.map { .init(slug: $0.slug, host: $0.host, node: $0.node) },
                      complete: answer.skipped.isEmpty)
        }
    }

    /// What a computer listed, by its code, the last time `unpublished` took its answer: each
    /// app's slug, with the host and node it stated, or a stopped app's last ones.
    struct LastListing: Codable, Hashable {
        struct ListedApp: Codable, Hashable {
            var slug: String
            var host: String?
            var node: String?
        }
        var computer: String
        var apps: [ListedApp]
    }

    @Published private(set) var machines: [Machine] = []
    @Published private(set) var isLoading = false
    @Published private(set) var problem: String?
    private var lastRefresh: Date?
    /// The refresh under way, and whether someone asked for another while it ran.
    private var loading: Task<Void, Never>?
    private var again = false
    private var latestApps: [WebApp] = []
    private let log = Logger(subsystem: "com.snowyghost.ovenlight", category: "sharing")

    /// The admin API goes over the owner's node, so it needs the owner connected.
    var isAvailable: Bool { NodeManager.shared.ownerIsConnected }

    func client(for machine: Machine) -> AdminClient? {
        NodeManager.shared.owner.makeSession(timeout: 30).map { AdminClient(host: machine.adminHost, session: $0) }
    }

    /// The connector's view of one of the owner's apps, by host.
    func info(for app: WebApp) -> (machine: Machine, app: AdminApp)? {
        guard !app.isShared else { return nil }
        let host = Discovery.normalizedHost(app.host)
        for machine in machines {
            if let found = machine.apps.first(where: { $0.host == host }) { return (machine, found) }
        }
        return nil
    }

    /// Candidate hosts: the owner's apps found through connectors, and their nodes `tagged` as
    /// a connector's (so one discovery missed is still asked), only among `ownersHosts` (`load`
    /// passes the ones online now).
    nonisolated static func candidateHosts(_ apps: [WebApp], discovered: [DiscoveredApp], ownersHosts: Set<String>,
                                           tagged: Set<String> = []) -> [String] {
        let hosts = apps.filter { !$0.isShared && $0.discovered }.map { Discovery.normalizedHost($0.host) }
            + discovered.map { Discovery.normalizedHost($0.host) } + tagged
        return Array(Set(hosts)).filter(ownersHosts.contains).sorted()
    }

    /// One machine's listing, without apps on hosts it can't vouch for (any but the owner's
    /// own machines: a connector can list any name), and the hosts it covers so no other
    /// machine is asked about them.
    nonisolated static func vouched(_ listed: [AdminApp], ownersHosts: Set<String>) -> (apps: [AdminApp], covered: Set<String>) {
        let covered = Set(listed.compactMap(\.host)).intersection(ownersHosts)
        return (listed.filter { $0.host.map(covered.contains) ?? true }, covered)
    }

    /// The hosts to ask first: each machine that answered last time, through the host it
    /// answered on, then every host none of those listed. Answers are taken in this order,
    /// so a machine keeps its admin host (and the screens showing it) while that answers.
    nonisolated static func firstRound(_ candidates: [String], known: [Machine]) -> [String] {
        let hosts = Set(candidates)
        let kept = known.filter { hosts.contains($0.adminHost) }
        let listed = Set(kept.flatMap { [$0.adminHost] + $0.apps.compactMap(\.host) })
        return kept.map(\.adminHost).sorted() + candidates.filter { !listed.contains($0) }
    }

    /// Lists every machine's apps, guests and feedback. Asked while a refresh runs (after a
    /// change, say), it runs once more after that one, for everyone who asked meanwhile.
    func refresh(apps: [WebApp]) async {
        guard isAvailable else { return }
        latestApps = apps
        if let loading {
            again = true
            return await loading.value
        }
        let task = Task {
            repeat {
                again = false
                await load(latestApps)
            } while again && !Task.isCancelled
            // Forgotten meanwhile: `forget` already let go of it.
            guard !Task.isCancelled else { return }
            loading = nil
            isLoading = false
        }
        loading = task
        isLoading = true
        await task.value
    }

    /// Sign Out: the account's computers, people, invites and feedback go, with any refresh
    /// under way, so another account signed in next never sees them.
    func forget() {
        loading?.cancel()
        loading = nil
        again = false
        isLoading = false
        machines = []
        problem = nil
        lastRefresh = nil
        Self.listings.ownerComputerListings = []
    }

    /// Everything, unless it was read in the last few seconds or is being read: for the
    /// Home Screen's menus and an open app's Share.
    func refreshIfStale(apps: [WebApp]) async {
        if let loading { return await loading.value }
        if let last = lastRefresh, Date.now.timeIntervalSince(last) < 15 { return }
        await refresh(apps: apps)
    }

    /// One pass over the owner's online machines, all at once. A connector lists all its
    /// apps on each app node, so after `firstRound` only hosts no answer listed are asked,
    /// those a machine that didn't answer had listed last time.
    private func load(_ apps: [WebApp]) async {
        let nodes = NodeManager.shared
        guard let session = nodes.owner.makeSession(timeout: 15) else { return }
        defer { session.finishTasksAndInvalidate() }
        let owners = nodes.ownersHosts
        let candidates = Self.candidateHosts(apps, discovered: nodes.discovered, ownersHosts: nodes.ownersOnlineHosts,
                                             tagged: Discovery.taggedHosts(in: nodes.owner.status))
        var found: [Machine] = []
        var covered = Set<String>()
        var asked = Set<String>()
        var answers: [Listing] = []
        var failedHosts: [String: AdminError] = [:]
        func failed(_ host: String, _ error: AdminError) {
            log.info("admin \(host, privacy: .private(mask: .hash)): \(error.logDescription, privacy: .public)")
            failedHosts[host] = error
        }
        var round = Self.firstRound(candidates, known: machines)
        while !round.isEmpty {
            asked.formUnion(round)
            let listings = await Self.ask(round) { try await AdminClient(host: $0, session: session).apps() }
            var listed: [Machine] = []
            for host in round where !covered.contains(host) {
                switch listings[host] {
                case .success(let answer):
                    answers.append(Listing(adminHost: host, computer: answer.computer, answer.apps))
                    let listing = Self.vouched(answer.apps.elements, ownersHosts: owners)
                    covered.insert(host)
                    covered.formUnion(listing.covered)
                    listed.append(Machine(adminHost: host, apps: listing.apps))
                case .failure(let error): failed(host, error)
                case nil: break
                }
            }
            let details = await Self.ask(listed.map(\.adminHost)) { host in
                let client = AdminClient(host: host, session: session)
                async let guests = client.guests()
                async let feedback = client.feedback()
                return try await (guests, feedback)
            }
            for var machine in listed {
                switch details[machine.adminHost] {
                case .success(let (guests, feedback)):
                    machine.guests = guests
                    machine.feedback = feedback
                case .failure(let error):
                    // Its listing answered, so it stays, with its people and feedback as they were, and why.
                    failed(machine.adminHost, error)
                    if let before = machines.first(where: { $0.adminHost == machine.adminHost }) {
                        (machine.guests, machine.feedback) = (before.guests, before.feedback)
                    }
                    machine.problem = error.message
                case nil: break
                }
                found.append(machine)
            }
            round = candidates.filter { !covered.contains($0) && !asked.contains($0) }
        }
        guard !Task.isCancelled else { return }
        // A computer asleep is listed offline, so it was asked nothing: it couldn't be reached.
        machines = Self.keepingFailed(found, failed: failedHosts, previous: machines, asleep: owners.subtracting(nodes.ownersOnlineHosts))
        // A pass that only failed doesn't count as fresh: the next menu asks again.
        if !found.isEmpty || failedHosts.isEmpty { lastRefresh = .now }
        problem = found.isEmpty ? Self.problem(failed: failedHosts, lockedOut: nodes.owner.isLockedOut) : nil
        // Read now, after the last answer: the polled map can be from before an app moved.
        let map = await nodes.owner.currentStatus()
        guard !Task.isCancelled else { return }
        let unpublished = Self.unpublished(answers, previous: Self.listings.ownerComputerListings, map: map, owners: owners)
        Self.listings.ownerComputerListings = unpublished.listed
        if !unpublished.gone.isEmpty { GuestManager.shared.unpublished(unpublished.gone) }
    }

    /// The hosts the owner's computers stopped publishing, and what each listed, for next time.
    /// Host H of computer C goes only when every entry of every answer read, C answered under
    /// its code, alone, continuing its last listing (a node it states now is among that
    /// listing's), C's answer no longer lists H by host or by slug, no answer lists H (one with
    /// no code included), and `map`, the owner's status read after the last answer and loaded,
    /// has H's name at exactly the node C stated for H, offline. In that order: named by an
    /// answer with no code, H is carried in C's listing; by another computer's, it leaves C's;
    /// with the map not loaded, it's carried; at C's stated node online, it's carried, since the
    /// map may be from before a move (an unpublished app's node closes); at another node or
    /// none, it leaves C's listing and stays.
    /// Anything else removes nothing, and an answer with no code is kept as nothing. An answer
    /// that continues nothing is a first answer: it replaces its code's listing and compares
    /// with nothing. Only apps on the `owners` hosts are kept, as `vouched` keeps them. A
    /// listing stays until its code answers again, and goes once another code states one of its
    /// nodes. A computer's last app never goes: only app nodes answer.
    nonisolated static func unpublished(_ answers: [Listing], previous: [LastListing], map: TailnetStatus?,
                                        owners: Set<String>) -> (gone: Set<String>, listed: [LastListing]) {
        guard answers.allSatisfy(\.complete) else { return ([], previous) }
        func hosts(_ answers: [Listing]) -> Set<String> { Set(answers.flatMap { [$0.adminHost] + $0.apps.compactMap(\.host) }) }
        let uncoded = hosts(answers.filter { $0.computer == nil })
        let codes = answers.compactMap(\.computer)
        let alone: [(code: String, answer: Listing)] = answers.compactMap { answer in
            answer.computer.flatMap { code in codes.filter { $0 == code }.count == 1 ? (code: code, answer: answer) : nil }
        }
        let nodes: [String: TailnetStatus.Peer]? = map.flatMap { status in
            NodePins.isLoaded(status) ? Dictionary(status.peers.map { (Discovery.normalizedHost($0.dnsName), $0) }) { _, last in last } : nil
        }
        var gone = Set<String>()
        var listed: [LastListing] = []
        for (code, answer) in alone {
            // Only the other answers name H: C may answer from H's own node, between dropping
            // it from its config and closing it.
            let named = hosts(answers.filter { $0.computer != code })
            // An answer that states none of its code's last nodes (all rebuilt, or none stated
            // last time) continues nothing: it's a first answer, kept in place of that listing.
            let stated = Set(answer.apps.compactMap(\.node))
            let before: LastListing? = previous.first { $0.computer == code }.flatMap { stated.isDisjoint(with: $0.apps.compactMap(\.node)) ? nil : $0 }
            // Listed stopped, an app keeps its last host, and its last node unless it states one.
            var apps: [LastListing.ListedApp] = answer.apps.map { app in
                guard app.host == nil, let last = before?.apps.first(where: { $0.slug == app.slug }) else { return app }
                return .init(slug: app.slug, host: last.host, node: app.node ?? last.node)
            }
            for app in before?.apps ?? [] {
                guard let host = app.host, !answer.apps.contains(where: { $0.slug == app.slug || $0.host == host }) else { continue }
                if uncoded.contains(host) {
                    apps.append(app)
                } else if named.contains(host) {
                    continue
                } else if let nodes {
                    guard let node = app.node, let peer = nodes[host], peer.id == node else { continue }
                    if peer.online { apps.append(app) } else { gone.insert(host) }
                } else {
                    apps.append(app)
                }
            }
            apps = apps.filter { $0.host.map(owners.contains) ?? true }
            listed.append(LastListing(computer: code, apps: apps.sorted { ($0.slug, $0.host ?? "") < ($1.slug, $1.host ?? "") }))
        }
        let claims = answers.compactMap { answer in answer.computer.map { (code: $0, nodes: Set(answer.apps.compactMap(\.node))) } }
        let all = listed + previous.filter { before in !listed.contains { $0.computer == before.computer } }
        let kept = all.filter { listing in
            !claims.contains { $0.code != listing.computer && !$0.nodes.isDisjoint(with: listing.apps.compactMap(\.node)) }
        }
        return (gone, kept.sorted { $0.computer < $1.computer })
    }

    /// Why a pass found no computer: on a node Tailnet Lock keeps out, the lock, asked or not;
    /// else the first failure by host, or nil when nothing was asked.
    static func problem(failed: [String: AdminError], lockedOut: Bool) -> String? {
        lockedOut ? ConnectionCopy.lockedOutDetail : failed.min { $0.key < $1.key }?.value.message
    }

    /// This pass's machines, then each machine from before whose host failed this time, or is
    /// `asleep` (the owner's, listed offline), and no answer covers, as it was, with why: a
    /// computer that didn't answer once keeps its apps and people rather than showing none.
    /// Its apps show offline only when the computer couldn't be reached.
    nonisolated static func keepingFailed(_ found: [Machine], failed: [String: AdminError], previous: [Machine],
                                          asleep: Set<String>) -> [Machine] {
        let covered = Set(found.flatMap { [$0.adminHost] + $0.apps.compactMap(\.host) })
        return found + previous.compactMap { machine in
            // Asleep counts only when no answer covers any of its apps: one app node can stay
            // offline after its app is unpublished while the computer answers on another.
            let isAsleep = asleep.contains(machine.adminHost) && covered.isDisjoint(with: machine.apps.compactMap(\.host))
            guard let error = failed[machine.adminHost] ?? (isAsleep ? .unreachable : nil),
                  !covered.contains(machine.adminHost) else { return nil }
            var kept = machine
            kept.problem = error.message
            if error == .unreachable { kept.apps = kept.apps.map { var app = $0; app.online = false; return app } }
            return kept
        }
    }

    /// Sends one request to each host at once.
    private nonisolated static func ask<T: Sendable>(_ hosts: [String], _ request: @escaping @Sendable (String) async throws -> T) async -> [String: Result<T, AdminError>] {
        await withTaskGroup(of: (String, Result<T, AdminError>).self) { group in
            for host in hosts {
                group.addTask {
                    do {
                        return (host, .success(try await request(host)))
                    } catch {
                        return (host, .failure(error as? AdminError ?? .unreachable))
                    }
                }
            }
            var answers: [String: Result<T, AdminError>] = [:]
            for await (host, answer) in group { answers[host] = answer }
            return answers
        }
    }

    #if DEBUG
    func useFixture(_ fixture: [Machine]) { machines = fixture }
    #endif
}

extension UnbackedRecord {
    /// What each of the owner's computers listed, by its code, written after every pass and
    /// forgotten at Sign Out, so the first answer after Ovenlight starts again is compared with
    /// it (`OwnerSharing.unpublished`). One kept before computer codes reads as none. Android
    /// keeps its own in another shape, and neither phone's file mirrors the other's.
    var ownerComputerListings: [OwnerSharing.LastListing] {
        get { read().flatMap { try? JSONDecoder().decode([OwnerSharing.LastListing].self, from: $0) } ?? [] }
        nonmutating set { write(newValue.isEmpty ? nil : try? JSONEncoder().encode(newValue)) }
    }
}
