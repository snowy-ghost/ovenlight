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
    /// nil for an action off the manifest's origin, a method other than GET or POST, or no
    /// params. A multipart target stays as declared, and `canSend` turns it down for now.
    init?(manifest json: [String: Any], manifestURL: URL) {
        let params = json["params"] as? [String: Any] ?? [:]
        self.params = Params(title: params["title"] as? String, text: params["text"] as? String, url: params["url"] as? String)
        method = (json["method"] as? String ?? "GET").uppercased()
        enctype = (json["enctype"] as? String ?? Self.urlencoded).lowercased()
        guard let action = json["action"] as? String, !action.isEmpty,
              let url = ManifestParser.resolve(action, against: manifestURL), NavigationPolicy.isAppOrigin(url, manifestURL),
              let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
              !self.params.isEmpty, ["GET", "POST"].contains(method) else { return nil }
        self.action = parts.percentEncodedPath + (parts.percentEncodedQuery.map { "?\($0)" } ?? "")
    }

    init(action: String, method: String = "GET", enctype: String = Self.urlencoded, params: Params) {
        self.action = action
        self.method = method
        self.enctype = enctype
        self.params = params
    }

    /// Text and links, as a GET or an urlencoded POST, to the app's own origin. This comes from
    /// the app's manifest as saved, so nothing it says is taken on trust.
    func canSend(to app: WebApp) -> Bool {
        ["GET", "POST"].contains(method) && enctype == Self.urlencoded && !params.isEmpty && Router.page(action, of: app) != nil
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

    /// The request that sends `item`: a GET with the form in its query, or a POST with it as
    /// its body, never a stream, which WebKit wouldn't carry into a new process.
    func send(_ item: ShareItem, to app: WebApp) -> Send {
        let form = fields(for: item)
        guard canSend(to: app), !form.isEmpty, let page = Router.page(action, of: app),
              var parts = URLComponents(url: page, resolvingAgainstBaseURL: false) else { return .unusable }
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
        delete()
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [Self.notification])
    }
}

/// The words a share's picker and its failures use.
enum ShareCopy {
    static let empty = "None of your apps takes shares yet."
    static let ownGroup = "Your computers"
    static let sharedGroup = "Shared with you"
    static let dontSend = "Don’t Send"
    static let send = "Send"

    static func tooLong(_ app: String) -> String { "This is too long for \(app)." }

    static func whose(_ app: WebApp) -> String { app.isShared ? "\(owner(of: app))’s computer" : "Your computer" }

    // With no sharer's name the confirmation has words of its own, since "Its owner" starts a sentence.
    static func confirmTitle(_ app: WebApp) -> String { "Send to \(app.sharedBy ?? "Its Owner")’s Computer?" }

    static func confirmMessage(_ app: WebApp) -> String {
        app.sharedBy.map { "\($0) runs \(app.name) and can read what you send." } ?? "The person who runs \(app.name) can read what you send."
    }

    static func cantReach(_ app: WebApp) -> String {
        "\(whose(app)) can’t be reached, so nothing was sent. Share it again when it’s back."
    }

    /// The share left with no answer: the app may have it, and a second could add it twice.
    static func noAnswer(_ app: WebApp) -> String {
        "Ovenlight couldn’t tell whether \(app.name) got it. Look there before you share it again."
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
            guard let target = app.shareTarget, target.canSend(to: app), !target.fields(for: item).isEmpty else { continue }
            let row = ShareRow(app: app, isUnreachable: unreachable.contains(app.id))
            if app.isShared { shared.append(row) } else { own.append(row) }
        }
    }
}
