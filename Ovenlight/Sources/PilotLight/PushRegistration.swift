import os
import UIKit
import UserNotifications

/// Pilot Light's notifications on this iPhone: it asks iOS for an APNs token, registers the
/// token and this iPhone's key (PushKeys) with the connector of each app it has, and opens
/// the app a notification is about when it's tapped.
///
/// Nobody is asked anything up front: Ovenlight takes provisional authorization, so the
/// first notifications arrive quietly in Notification Center, with Keep and Turn Off there.
/// Each app's menu turns its notifications off, which unregisters this iPhone with its
/// connector, and the owner is asked for full authorization after buying Pilot Light.
@MainActor
final class PushRegistration: NSObject, ObservableObject {
    static let shared = PushRegistration()

    /// The APNs token, in lowercase hex, once iOS gives one.
    @Published private(set) var token: String?
    /// The hosts whose notifications this iPhone turned off.
    @Published private(set) var off: Set<String>

    private weak var router: Router?
    private var apps: () -> [WebApp] = { [] }
    /// A tap that launched Ovenlight, before the root view is up to open it.
    private var pendingTap: (host: String, path: String?)?

    /// Debug builds come from Xcode, whose tokens are for APNs' sandbox.
    #if DEBUG
    nonisolated static let sandbox = true
    #else
    nonisolated static let sandbox = false
    #endif
    /// How often a registration is sent again unchanged, so a connector that lost it gets it back.
    nonisolated static let renewEvery: TimeInterval = 7 * 24 * 3600
    static let offKey = "pilotLight.off"
    static let sentKey = "pilotLight.registered"

    private let defaults: UserDefaults
    private var sending: Set<String> = []
    private let log = Logger(subsystem: "com.snowyghost.ovenlight", category: "notifications")

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        off = Set(defaults.stringArray(forKey: Self.offKey) ?? [])
        super.init()
    }

    /// From the root view: where taps open apps, and then provisional authorization, which
    /// asks nothing, and an APNs token, which iOS gives through the app delegate.
    func start(router: Router, apps: @escaping () -> [WebApp]) {
        self.router = router
        self.apps = apps
        if let tap = pendingTap {
            pendingTap = nil
            router.openNotification(host: tap.host, path: tap.path, apps: apps())
        }
        #if DEBUG
        // Simulator testing: `-pushToken <hex>` stands in for APNs' token.
        if let fake = UserDefaults.standard.string(forKey: "pushToken") {
            token = fake
            NodeManager.shared.registerForNotifications()
        }
        #endif
        Task {
            _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge, .provisional])
            UIApplication.shared.registerForRemoteNotifications()
        }
    }

    /// After buying Pilot Light, the owner is asked for notifications that interrupt.
    func askForFullAuthorization() async {
        _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])
    }

    func didRegister(_ deviceToken: Data) {
        #if DEBUG
        if UserDefaults.standard.string(forKey: "pushToken") != nil { return }
        #endif
        token = deviceToken.map { String(format: "%02x", $0) }.joined()
        NodeManager.shared.registerForNotifications()
    }

    func isOn(_ app: WebApp) -> Bool { !off.contains(Discovery.normalizedHost(app.host)) }

    /// The app's menu: turns its notifications on or off for this iPhone, and tells its
    /// connector now if it can, else the next time it answers.
    func setOn(_ on: Bool, for app: WebApp) {
        let host = Discovery.normalizedHost(app.host)
        if on { off.remove(host) } else { off.insert(host) }
        defaults.set(off.sorted(), forKey: Self.offKey)
        if let node = NodeManager.shared.node(for: app) { registerIfDue(app, node: node) }
    }

    /// An app removed from Ovenlight: its connector stops notifying this iPhone, if it can be
    /// told now. A shared app's owner forgets the device anyway once the person leaves.
    func forget(_ app: WebApp) {
        let host = Discovery.normalizedHost(app.host)
        var all = sent
        all[host] = nil
        sent = all
        if off.remove(host) != nil { defaults.set(off.sorted(), forKey: Self.offKey) }
        guard app.hasConnector, let token, let key = PushKeys.key(create: false),
              let session = NodeManager.shared.node(for: app)?.makeSession(timeout: 20) else { return }
        let body = Self.body(token: token, key: PushKeys.publicKey(of: key), enabled: false)
        Task {
            _ = await Self.post(body, to: host, session: session)
            session.finishTasksAndInvalidate()
        }
    }

    /// Sends this iPhone's registration to the app's connector when it changed, or a week
    /// after the last.
    func registerIfDue(_ app: WebApp, node: MembershipNode) {
        let host = Discovery.normalizedHost(app.host)
        guard let token, !sending.contains(host), let key = PushKeys.key(create: true) else { return }
        let body = Self.body(token: token, key: PushKeys.publicKey(of: key), enabled: !off.contains(host))
        guard Self.isDue(body, sent: sent[host], now: .now), let session = node.makeSession(timeout: 20) else { return }
        sending.insert(host)
        Task {
            defer {
                sending.remove(host)
                session.finishTasksAndInvalidate()
            }
            guard let outcome = await Self.post(body, to: host, session: session) else { return }
            switch outcome {
            case .registered, .unsupported:
                // A connector without Pilot Light (404) is asked again in a week, or once
                // anything changes.
                var all = sent
                all[host] = Sent(body: body, at: .now)
                sent = all
            case .refused(let status):
                log.info("notifications: \(host, privacy: .public) refused the registration with \(status)")
            }
        }
    }

    enum Outcome: Equatable {
        case registered
        case unsupported
        case refused(Int)
    }

    /// Posts a registration. Nil when the connector couldn't be reached.
    nonisolated static func post(_ body: Data, to host: String, session: URLSession) async -> Outcome? {
        guard let url = URL(string: "https://\(host)/__ovenlight/push") else { return nil }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = body
        guard let (data, response) = try? await session.data(for: request),
              let status = (response as? HTTPURLResponse)?.statusCode else { return nil }
        switch status {
        case 200: return .registered
        case 404 where ConnectorError(response, body: data) == .notFound: return .unsupported
        default: return .refused(status)
        }
    }

    nonisolated static func body(token: String, key: String, enabled: Bool) -> Data {
        let fields: [String: Any] = ["token": token, "sandbox": sandbox, "key": key, "enabled": enabled]
        return (try? JSONSerialization.data(withJSONObject: fields, options: .sortedKeys)) ?? Data()
    }

    /// Whether a registration is due: never sent, changed since, or sent over a week ago.
    nonisolated static func isDue(_ body: Data, sent: Sent?, now: Date) -> Bool {
        guard let sent else { return true }
        return sent.body != body || now.timeIntervalSince(sent.at) > renewEvery
    }

    struct Sent: Codable, Equatable {
        var body: Data
        var at: Date
    }

    private var sent: [String: Sent] {
        get { defaults.data(forKey: Self.sentKey).flatMap { try? JSONDecoder().decode([String: Sent].self, from: $0) } ?? [:] }
        set { defaults.set(try? JSONEncoder().encode(newValue), forKey: Self.sentKey) }
    }
}

extension PushRegistration: UNUserNotificationCenterDelegate {
    /// Shown while Ovenlight is open, as on the Lock Screen.
    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async
        -> UNNotificationPresentationOptions {
        #if DEBUG
        // Simulator testing: `-pushLog YES` writes what each notification opens as to
        // Documents/push-log.txt, since a simulated push skips the notification extension.
        if UserDefaults.standard.bool(forKey: "pushLog") {
            let shown = PushRendering.content(for: notification.request.content, key: PushKeys.key(create: false),
                                              seen: PushSeen(defaults: .standard), now: .now)
            let line = [shown.title, shown.subtitle, shown.body, shown.userInfo["path"] as? String ?? ""].joined(separator: "\t") + "\n"
            let log = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("push-log.txt")
            if let handle = try? FileHandle(forWritingTo: log) {
                handle.seekToEndOfFile()
                handle.write(Data(line.utf8))
                try? handle.close()
            } else {
                try? Data(line.utf8).write(to: log)
            }
        }
        #endif
        return [.banner, .list, .sound]
    }

    /// A tap on an app's notification opens the app at its page, once Ovenlight is unlocked.
    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        let info = response.notification.request.content.userInfo
        guard response.actionIdentifier == UNNotificationDefaultActionIdentifier, let host = info["host"] as? String else { return }
        let path = info["path"] as? String
        await MainActor.run {
            guard let router else { return pendingTap = (host, path) }
            router.openNotification(host: host, path: path, apps: apps())
        }
    }
}

/// Hands iOS's APNs token to PushRegistration, which takes notification taps from launch
/// on, as iOS requires for a tap that launches the app.
final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        UNUserNotificationCenter.current().delegate = MainActor.assumeIsolated { PushRegistration.shared }
        return true
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        MainActor.assumeIsolated { PushRegistration.shared.didRegister(deviceToken) }
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        Logger(subsystem: "com.snowyghost.ovenlight", category: "notifications")
            .info("notifications: no APNs token: \(error.localizedDescription, privacy: .public)")
    }
}
