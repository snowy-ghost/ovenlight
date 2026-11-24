import Foundation
import UserNotifications

/// Where an app takes a share: its web manifest's `share_target`, from its connector's
/// ovenlight.json or, without a connector, from the manifest itself.
struct ShareTarget: Codable, Hashable {
    struct Params: Codable, Hashable {
        var title: String?
        var text: String?
        var url: String?

        var isEmpty: Bool { [title, text, url].allSatisfy { $0?.isEmpty ?? true } }
    }

    /// A path on the app's own origin.
    var action: String
    var method: String
    var enctype: String
    var params: Params

    static let urlencoded = "application/x-www-form-urlencoded"
    static let maxURL = 8 * 1024
    static let maxBody = 64 * 1024
    /// The longest share target a connector's ovenlight.json saves, as a manifest's links are
    /// held to 2 KB (`ManifestParser.resolve`).
    static let maxSaved = 2 * 1024
    /// Tells the app's connector this request is a share, so it keeps no copy of the answer and
    /// no record of the address (the connector's `shareHeader`).
    static let header = "Ovenlight-Share"

    /// What sending an item comes to.
    enum Send: Equatable {
        case request(URLRequest)
        case tooLong
        case unusable
    }

    /// The manifest's `share_target`, as the connector reads it (`webManifest.shareTarget`):
    /// nil for an action off the manifest's origin, or a member of another type, with keys as
    /// the spec spells them, and a null member counts as none. Which methods and params a
    /// phone sends is `canSend`'s to say, and a multipart target stays as declared for it.
    init?(manifest json: [String: Any], manifestURL: URL) {
        /// None for a missing or null member, and nil for one of another type.
        func string(_ value: Any?) -> String?? {
            guard let value, !(value is NSNull) else { return .some(nil) }
            guard let string = value as? String else { return nil }
            return string
        }
        let declared = json["params"].flatMap { $0 is NSNull ? nil : $0 } ?? [String: Any]()
        guard let params = declared as? [String: Any], let title = string(params["title"]), let text = string(params["text"]),
              let link = string(params["url"]), let method = string(json["method"]), let enctype = string(json["enctype"]),
              let action = (json["action"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !action.isEmpty,
              let url = ManifestParser.resolve(action, against: manifestURL), NavigationPolicy.isAppOrigin(url, manifestURL),
              let parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return nil }
        self.params = Params(title: title, text: text, url: link)
        self.method = (method ?? "GET").uppercased()
        self.enctype = (enctype ?? Self.urlencoded).lowercased()
        self.action = parts.percentEncodedPath + (parts.percentEncodedQuery.map { "?\($0)" } ?? "")
    }

    init(action: String, method: String = "GET", enctype: String = Self.urlencoded, params: Params) {
        self.action = action
        self.method = method
        self.enctype = enctype
        self.params = params
    }

    /// Its characters, which `OvenlightManifest.parse` holds to `maxSaved`.
    var size: Int { [action, method, enctype, params.title, params.text, params.url].reduce(0) { $0 + ($1?.utf16.count ?? 0) } }

    /// Text and links, as a GET or an urlencoded POST, to the app's own origin. This comes from
    /// the app's manifest as saved, so nothing it says is taken on trust.
    func canSend(to app: WebApp) -> Bool { page(in: app) != nil }

    /// The action's page in `app`, for a target a phone can send.
    private func page(in app: WebApp) -> URL? {
        guard ["GET", "POST"].contains(method), enctype == Self.urlencoded, !params.isEmpty else { return nil }
        return Router.page(action, of: app)
    }

    /// The form an item makes: only declared params, none empty. A URL with no param of its
    /// own goes at the end of the text.
    func fields(for item: ShareItem) -> [(name: String, value: String)] {
        var text = item.text
        if params.url?.isEmpty ?? true, !item.url.isEmpty {
            text = text.isEmpty ? item.url : "\(text) \(item.url)"
        }
        return [(params.title, item.title), (params.text, text), (params.url, item.url)].compactMap { name, value in
            guard let name, !name.isEmpty, !value.isEmpty else { return nil }
            return (name, value)
        }
    }

    /// Whether the item gives the app more than a title, which alone is no share.
    func takes(_ item: ShareItem) -> Bool {
        !fields(for: ShareItem(text: item.text, url: item.url)).isEmpty
    }

    /// The request that sends `item`: a GET with the form in its query, or a POST with it as
    /// its body, never a stream, which WebKit wouldn't carry into a new process.
    func send(_ item: ShareItem, to app: WebApp) -> Send {
        let form = fields(for: item)
        guard !form.isEmpty, let page = page(in: app), var parts = URLComponents(url: page, resolvingAgainstBaseURL: false) else { return .unusable }
        // A fragment never reaches the app, and a query added after one wouldn't either.
        parts.fragment = nil
        guard let url = parts.url else { return .unusable }
        let encoded = form.map { "\(Self.formEncoded($0.name))=\(Self.formEncoded($0.value))" }.joined(separator: "&")
        if method == "POST" {
            guard encoded.utf8.count <= Self.maxBody else { return .tooLong }
            var request = URLRequest(url: url)
            request.httpMethod = "POST"
            request.httpBody = Data(encoded.utf8)
            request.setValue(Self.urlencoded, forHTTPHeaderField: "Content-Type")
            request.setValue("1", forHTTPHeaderField: Self.header)
            return .request(request)
        }
        // After any query the action has of its own.
        let separator = url.query == nil ? "?" : "&"
        guard let full = URL(string: url.absoluteString + separator + encoded) else { return .unusable }
        guard full.absoluteString.utf8.count <= Self.maxURL else { return .tooLong }
        var request = URLRequest(url: full)
        request.setValue("1", forHTTPHeaderField: Self.header)
        return .request(request)
    }

    private static let formSafe = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789*-._ ")

    /// application/x-www-form-urlencoded, as a browser submits a form.
    private static func formEncoded(_ value: String) -> String {
        (value.addingPercentEncoding(withAllowedCharacters: formSafe) ?? "").replacingOccurrences(of: " ", with: "+")
    }
}

extension ShareHandoff {
    /// How long a share waits for the picker. Nothing on the phone can run on time, so it goes
    /// the first time Ovenlight runs past this, by the file's date, which reads on a locked phone,
    /// and its notification goes with it.
    static let maxAge: TimeInterval = 24 * 60 * 60

    func sweep(now: Date = .now) {
        guard let file, let written = (try? FileManager.default.attributesOfItem(atPath: file.path))?[.modificationDate] as? Date,
              now.timeIntervalSince(written) >= Self.maxAge else { return }
        discard()
    }

    /// The share goes, with the notification that leads to it.
    func discard() {
        delete()
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [Self.notification])
    }
}

/// The words a share's picker and its failures use.
enum ShareCopy {
    static let empty = "None of your apps accepts this yet."
    static let ownGroup = "Your Computers"
    static let sharedGroup = "Shared with You"
    static let dontSend = "Don’t Send"
    static let send = "Send"

    static func tooLong(_ app: String) -> String { "This is too long for \(app)." }

    static func whose(_ app: WebApp) -> String { app.isShared ? "\(owner(of: app))’s computer" : "Your computer" }

    // With no sharer's name the confirmation has words of its own, since "Its owner" starts a sentence.
    static func confirmTitle(_ app: WebApp) -> String { "Send to \(app.sharedBy ?? "Its Owner")’s Computer?" }

    static func confirmMessage(_ app: WebApp) -> String {
        app.sharedBy.map { "\($0) runs \(app.name) and can read what you send." } ?? "The person who runs \(app.name) can read what you send."
    }

    /// `offline`: the phone has no network, which says nothing about the computer.
    static func cantReach(_ app: WebApp, offline: Bool = false) -> String {
        if offline { return "This \(ConnectionCopy.device) is offline, so nothing was sent. Share it again once it’s back online." }
        return "\(whose(app)) can’t be reached, so nothing was sent. Share it again when it’s back."
    }

    /// A row whose computer didn't answer, as a tile says it: the phone's own lack of a network is "Offline".
    static func unreachable(offline: Bool) -> String { offline ? ConnectionCopy.offlineStatus : ConnectionCopy.cantBeReached }

    /// The share failed once its request had gone, so the app may have it, and a second could add it twice.
    static func noAnswer(_ app: WebApp) -> String {
        "Ovenlight couldn’t tell whether \(app.name) got what you shared. Check \(app.name) before you share it again."
    }

    private static func owner(of app: WebApp) -> String { app.sharedBy ?? "Its owner" }
}

/// A row of the share picker: an app that takes this item, and whether its computer answers.
struct ShareRow: Identifiable, Equatable {
    let app: WebApp
    let isUnreachable: Bool

    var id: UUID { app.id }
}

/// The picker's rows. Which apps it lists comes from each one's saved target; a starter copy
/// is not the live app, and its claim is still waiting, so it takes nothing.
struct ShareRows: Equatable {
    var own: [ShareRow] = []
    var shared: [ShareRow] = []

    var isEmpty: Bool { own.isEmpty && shared.isEmpty }

    init(apps: [WebApp], item: ShareItem, unreachable: Set<UUID>) {
        for app in apps where !app.isStarter {
            guard let target = app.shareTarget, target.canSend(to: app), target.takes(item) else { continue }
            let row = ShareRow(app: app, isUnreachable: unreachable.contains(app.id))
            if app.isShared { shared.append(row) } else { own.append(row) }
        }
    }
}
