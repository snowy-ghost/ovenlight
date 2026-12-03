import CryptoKit
import os
import UIKit
import UserNotifications

/// Pilot Light's notifications on this iPhone: it registers the app's own key (PushKeys)
/// with the connector of each app it has, with the APNs token once iOS gives one and that
/// computer has Pilot Light, and opens the app a notification is about when it's tapped.
/// Copies are sealed to the key alone, so an iPhone with no token still gets them.
///
/// Nobody is asked anything up front: Ovenlight takes provisional authorization, so the
/// first notifications arrive quietly in Notification Center, with Keep and Turn Off there.
/// Each app's menu turns its notifications off, which tells its connector, and the owner is
/// asked for full authorization after buying Pilot Light.
@MainActor
final class PushRegistration: NSObject, ObservableObject {
    static let shared = PushRegistration(pinsFile: PushRendering.pinsFile)

    /// The APNs token, in lowercase hex, once iOS gives one.
    @Published private(set) var token: String?
    /// The hosts whose notifications this iPhone turned off.
    @Published private(set) var off: Set<String>
    /// The hosts whose connector last answered a registration with `notifies`: their computer
    /// has Pilot Light, which alone leaves copies in the mailbox, so only theirs is asked for
    /// (`MailboxRefresh`), and only theirs gets the token (`due`). Kept across launches, and
    /// read each time, since a launch prewarmed before the first unlock reads no files.
    var notifies: Set<String> { record(Self.notifiesFile).hosts }
    /// The hosts whose connector took this iPhone's registration at least once, so it holds
    /// one until it's told to forget it.
    private var registered: Set<String> {
        get { record(Self.registeredFile).hosts }
        set { record(Self.registeredFile).hosts = newValue }
    }
    /// Notifications turned off for Ovenlight in iOS Settings: every app registers as off,
    /// so connectors send nothing that would only be dropped, and the Pilot Light screen and
    /// each app's menu say so.
    @Published private(set) var denied = false

    /// Where taps open apps (`start(router:)`).
    weak var router: Router?
    /// A tap that launched Ovenlight, before the root view is up to open it.
    private var pendingTap: Tap?

    /// What a notification's tap opens: an app's page, or the Pilot Light screen for the
    /// trial's reminder and for a computer's Offline Alert and all-clear.
    enum Tap: Equatable {
        /// `sealed`: the message, opened again as it's tapped, and `node` the app node it was
        /// shown for (`open(host:path:sealed:node:opening:)`).
        case app(host: String, path: String?, sealed: String, node: String?)
        case pilotLight
    }

    /// Only Ovenlight's own reminder, never a remote push, carries the trial's marker: a remote
    /// one opens only what an app's key opens, as every other push. An Offline Alert or its
    /// all-clear, once an owner's key opens it, opens the Pilot Light screen, whose row for the
    /// computer leads to its Offline Alert switch and quiet hours. Only the sealed kind counts.
    nonisolated static func tap(of userInfo: [AnyHashable: Any], remote: Bool, keys: [PushKeys.AppKey]) -> Tap? {
        if !remote, userInfo[TrialReminder.marker] as? Bool == true { return .pilotLight }
        if let target = PushRendering.target(of: userInfo, keys: keys) {
            return .app(host: target.host, path: target.path, sealed: userInfo["s"] as? String ?? "", node: userInfo["n"] as? String)
        }
        guard let sealed = userInfo["s"] as? String, let kind = PushRendering.open(sealed, keys: keys)?.kind else { return nil }
        return kind == "down" || kind == "up" ? .pilotLight : nil
    }

    func open(_ tap: Tap, with router: Router) {
        switch tap {
        case .app(let host, let path, let sealed, let node):
            open(host: host, path: path, sealed: sealed, node: node, opening: router.openNotification)
        case .pilotLight: router.openPilotLight()
        }
    }

    /// A tapped app notification opens at the page it names only for the app node it was
    /// shown for (`node`, the host's pin as its key opened it), still the host's pin, with no
    /// change of the host's node under way, and once its `sealed` message still opens, with
    /// the keys of that moment, to the same page. The page then loads only from that node
    /// (`WebCoordinator.open`). Else at its start page. The relay could leave out the
    /// extension and choose `node`, so it counts only as the pin.
    func open(host: String, path: String?, sealed: String, node: String?, opening: (String, String?, String?) -> Void) {
        let host = PushKeys.normalized(host)
        let pinned = node.flatMap { $0 == pinnedNode(of: host) && !following.contains(host) ? $0 : nil }
        let trusted = pinned != nil
            && PushRendering.target(of: ["s": sealed], keys: PushKeys.all() ?? []).map { PushKeys.normalized($0.host) == host && $0.path == path } == true
        opening(host, trusted ? path : nil, trusted ? pinned : nil)
    }

    /// Debug builds come from Xcode, whose tokens are for APNs' sandbox.
    #if DEBUG
    nonisolated static let sandbox = true
    #else
    nonisolated static let sandbox = false
    #endif
    static let offFile = "pilot-light-off.json"
    static let notifiesFile = "pilot-light-notifies.json"
    static let registeredFile = "pilot-light-registered.json"
    static let pendingFile = "pilot-light-pending-off.json"
    /// How long a removal waits for its computer before giving up on it.
    static let pendingFor: TimeInterval = 30 * 24 * 3600

    private let defaults: UserDefaults
    /// Where the pins are saved: the app group, for the extension (`PushRendering.pinnedNode`).
    let pinsFile: URL
    /// What each connector took since Ovenlight last came to the front, through this iPhone's
    /// node as it is now (`followNodes`). Each return sends every registration once more, so a
    /// connector that lost them, or was updated to take them, gets them, and its answer says
    /// whether Pilot Light started or lapsed there; a connector doesn't rewrite one that hasn't
    /// changed.
    private var sent: [String: Data] = [:]
    /// The StableID this iPhone's node had at the last read of each slot's node (`followNodes`).
    private var selves: [String: String] = [:]
    /// The registration whose answer last changed a computer's `notifies`: an answer to another
    /// one can't change it back until one agrees with it or Ovenlight comes to the front again,
    /// so a computer that answers the registration with the address one way and the one without
    /// it the other can't register and put the grants again without end.
    private var changedBy: [String: Data] = [:]
    /// A claim may go from a look (`due`), as once after each launch, return to the front, new
    /// token and binding the relay dropped.
    private var claimDue = true
    /// Each slot's registration or removal on its way.
    private var sending: [String: Task<Void, Never>] = [:]
    /// The slots whose send on its way is a removal.
    private var removing: Set<String> = []
    /// The slots whose registration on its way says something out of date (`outOfDate`).
    private var stale: Set<String> = []
    private let log = Logger(subsystem: "com.snowyghost.ovenlight", category: "notifications")

    /// Hosts whose renewal or drop is under way or waits its turn (`followNodes`): no read
    /// judges them, and no tap opens their page, until it ends.
    private var following: Set<String> = []
    /// Where the binding's mark is kept (`binding`).
    private let directory: URL

    init(defaults: UserDefaults = .standard, pinsFile: URL? = nil, directory: URL = SavedJSON.directory) {
        self.defaults = defaults
        self.pinsFile = pinsFile ?? directory.appendingPathComponent(PushRendering.pinsFile.lastPathComponent)
        self.directory = directory
        off = UnbackedRecord(file: directory.appendingPathComponent(Self.offFile)).hosts
        super.init()
    }

    /// A record of this iPhone's notifications, kept out of backups with the binding's mark.
    func record(_ name: String) -> UnbackedRecord { UnbackedRecord(file: directory.appendingPathComponent(name)) }

    /// From the root view: where taps open apps, and then provisional authorization, which
    /// asks nothing, and an APNs token, which iOS gives through the app delegate.
    func start(router: Router) {
        self.router = router
        if let tap = pendingTap {
            pendingTap = nil
            open(tap, with: router)
        }
        #if DEBUG
        // Simulator testing: `-pushToken <hex>` stands in for APNs' token.
        if let fake = UserDefaults.standard.string(forKey: "pushToken") {
            token = fake
            NodeManager.shared.registerForNotifications()
        }
        #endif
        Task {
            let center = UNUserNotificationCenter.current()
            Self.unanswered(await center.notificationSettings().authorizationStatus, defaults: defaults)
            _ = try? await center.requestAuthorization(options: Self.authorizationOptions.union(.provisional))
            await readAuthorization()
            UIApplication.shared.registerForRemoteNotifications()
        }
    }

    /// The asked flags mean "asked under the answer iOS has on record". With none on record
    /// (Reset All Settings clears it and keeps defaults), both questions are owed again.
    static func unanswered(_ status: UNAuthorizationStatus, defaults: UserDefaults) {
        guard status == .notDetermined else { return }
        defaults.removeObject(forKey: PilotLightStore.askedKey)
        defaults.removeObject(forKey: guestAskedKey)
        PilotLightStore.shared.coverageChanged()
    }

    /// What Ovenlight asks iOS for, quietly at launch and in full later. No badge: nothing here
    /// sets one, and without it iOS ignores a number in a push.
    static let authorizationOptions: UNAuthorizationOptions = [.alert, .sound]

    /// Whether iOS lets Ovenlight notify at all, read at launch and each time Ovenlight
    /// comes to the front, since the person may have changed it in Settings.
    func readAuthorization() async {
        authorizationRead(await UNUserNotificationCenter.current().notificationSettings().authorizationStatus)
    }

    func authorizationRead(_ status: UNAuthorizationStatus) {
        guard (status == .denied) != denied else { return }
        denied = status == .denied
        NodeManager.shared.registerForNotifications()
    }

    static let guestAskedKey = "pilotLight.guestAsked"

    /// A guest is asked for notifications that interrupt only once one has come, quietly, from
    /// an app someone shared: iOS asks once for all of Ovenlight, and a "Don’t Allow" with no
    /// reason to say yes would silence every owner for good. The line that comes first names
    /// the app and its owner. Nil while that isn't so.
    func guestPrompt(apps: [WebApp]) async -> String? {
        guard !defaults.bool(forKey: Self.guestAskedKey),
              await UNUserNotificationCenter.current().notificationSettings().authorizationStatus == .provisional else { return nil }
        // Keys that can't be read yet name no app, and the line waits for a later look.
        let keys = PushKeys.all() ?? []
        for delivered in await UNUserNotificationCenter.current().deliveredNotifications() {
            guard let host = PushRendering.target(of: delivered.request.content.userInfo, keys: keys)?.host,
                  let app = apps.first(where: { $0.isShared && PushKeys.normalized($0.host) == PushKeys.normalized(host) }) else { continue }
            return PilotLightCopy.guestPrompt(owner: app.sharedBy ?? "Someone", app: app.name)
        }
        return nil
    }

    /// After the guest's line: the system's own question, once.
    func askGuest() async {
        defaults.set(true, forKey: Self.guestAskedKey)
        await askForFullAuthorization()
    }

    /// After buying Pilot Light, the owner is asked for notifications that interrupt.
    func askForFullAuthorization() async {
        _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: Self.authorizationOptions)
        await readAuthorization()
    }

    func didRegister(_ deviceToken: Data) {
        #if DEBUG
        if UserDefaults.standard.string(forKey: "pushToken") != nil { return }
        #endif
        token = deviceToken.map { String(format: "%02x", $0) }.joined()
        claimDue = true
        syncRelay()
        NodeManager.shared.registerForNotifications()
    }

    func isOn(_ app: WebApp) -> Bool { !off.contains(PushKeys.normalized(app.host)) }

    /// Whether the app's computer has Pilot Light, as its connector last answered.
    func hasPilotLight(_ host: String) -> Bool { notifies.contains(PushKeys.normalized(host)) }

    /// Whether the app's menu offers its Notifications switch: only with Pilot Light, which
    /// delivers them. A mute set before stays as it is while the switch is away.
    func showsSwitch(for app: WebApp) -> Bool { app.hasConnector && hasPilotLight(app.host) }

    /// Ovenlight came to the front, so past the first unlock, where defaults read what they
    /// hold: a binding the Keychain and this install's folder both have, with no mark in
    /// defaults, lost only that write (`binding`), and is trusted again. Then each
    /// registration goes again (`registerAgain`).
    func cameToFront() {
        if case .item = PushKeys.binding(), FileManager.default.fileExists(atPath: bindingMark.path),
           !defaults.bool(forKey: Self.bindingKey) {
            defaults.set(true, forKey: Self.bindingKey)
        }
        registerAgain()
    }

    /// Each registration goes again at the next look, with the apps muted as saved, which a
    /// launch prewarmed before the first unlock couldn't read. The relay catches up on what it
    /// missed (`syncRelay`).
    func registerAgain() {
        takeOwedKeys()
        sent = [:]
        changedBy = [:]
        claimDue = true
        let saved = record(Self.offFile).hosts
        if saved != off { off = saved }
        refused = nil
        syncRelay()
    }

    /// A fresh invite to an app already listed (`GuestManager.claimed`): a record sealed to its
    /// key, from before the owner removed this person and invited them back, then opens
    /// nowhere. The key is made anew in one step, inside `wipe`, which first deletes the copies
    /// sealed to the old one (`KeepWarmSession.wipe`), so the relay's set trades the old grant
    /// for the new one in one PUT, never passing through an empty set, and the registration
    /// after the claim takes the new key to the connector. A key the Keychain didn't take goes,
    /// and the next registration makes one (`due`), as does a saved key that won't open.
    /// Whether `wipe` ran: for a host with no key saved here this does nothing, and a caller
    /// whose host's copies go either way wipes them itself, going by this one read.
    /// `dropping`: the key goes with no new one, and the host's copies are no longer asked for,
    /// until its computer answers again (`NodePins`).
    @discardableResult
    func renewKey(of app: WebApp, dropping: Bool = false, wipe: (_ rekey: () -> Void) async -> Void) async -> Bool {
        let host = PushKeys.normalized(app.host)
        guard PushKeys.saved(host: host) else { return false }
        await wipe {
            if dropping || PushKeys.replace(host: host, owner: !app.isShared, muted: off.contains(host)) == nil { PushKeys.delete(host: host) }
        }
        // Sealed to the old key, they'd open nothing, and a page trusted under it waits no longer.
        removeShown(of: host)
        router?.forgetPage(of: host)
        if dropping {
            changedBy[host] = nil
            remember(notifies: notifies.subtracting([host]))
        }
        syncRelay()
        return true
    }

    /// A read of the node `apps` go through, against the node each of their hosts was pinned
    /// to (`NodePins`): a host listed under another node goes through `nodeChanged`, and a key
    /// whose node has been gone the hold goes, its copies through `wipe`. The pages at every
    /// changed host close at the read (`close`), not at the host's turn. The hosts a tap may
    /// open the page of.
    func followNodes(_ status: TailnetStatus, apps: [WebApp], now: Date = .now,
                     wipe: @escaping (_ app: WebApp, _ rekey: () -> Void) async -> Void,
                     close: (_ hosts: Set<String>) -> Void = { _ in }) async -> Set<String> {
        // What was sent stands for the node it went through, by whose StableID the connector
        // keys this iPhone's registration: one back under a new ID registers again now, or once
        // the send on its way is done, as a node that stays ready may have no look due. Not
        // at the first read after a launch.
        if let id = status.selfNode?.id, !id.isEmpty {
            var moved = false
            for app in apps {
                let host = PushKeys.normalized(app.host)
                guard let was = selves.updateValue(id, forKey: Self.slot(host, through: app.membershipID)), was != id else { continue }
                sent[host] = nil
                changedBy[host] = nil
                outOfDate(host)
                moved = true
            }
            if moved { NodeManager.shared.registerForNotifications() }
        }
        guard let keys = PushKeys.all().map({ Set($0.map(\.account)) }) else { return [] }
        let hosts = Set(apps.map { PushKeys.normalized($0.host) }).subtracting(following)
        let saved = pins
        var read = NodePins(pins: saved)
        let (seen, verdicts) = read.read(status, hosts: hosts, keyed: hosts.filter { keys.contains(PushKeys.account($0)) }, now: now)
        if read.pins != saved { pins = read.pins }
        // Each host given a verdict, at once, so no other read renews a host this one will.
        following.formUnion(verdicts.keys)
        // And each changed host's loads wait from the read on, not from its turn.
        let changed = Set(verdicts.filter { $0.value != .drop }.keys)
        changing.formUnion(changed)
        if !changed.isEmpty { close(changed) }
        for (host, verdict) in verdicts {
            defer {
                following.remove(host)
                endChange(of: host)
            }
            guard let app = apps.first(where: { PushKeys.normalized($0.host) == host }) else { continue }
            if case .replaced(let id) = verdict {
                await change(app, to: id, wipe: wipe)
                continue
            }
            if !(await renewKey(of: app, dropping: true) { await wipe(app, $0) }) { await wipe(app, {}) }
            // Only now, so a drop cut short (iOS ending Ovenlight, say) comes again.
            pins[host] = nil
        }
        // Listed under the node pinned, with no hold running, and kept as it was.
        return seen.filter { read.pins[$0]?.id != nil && read.pins[$0]?.absentSince == nil && verdicts[$0] == nil && !following.contains($0) }
    }

    /// `app`'s host is served by another app node than the one it was pinned to: listed under
    /// `id` (`followNodes`), or unknown, as a tapped page's node answers it's another (`id`
    /// nil, and the next read pins the host at first sight). What the phone kept from the old
    /// node goes in `wipe`, which closes every page at the host first, and its key, if it has
    /// one, is made anew inside it (`renewKey`). Until then no tap opens a page at the host,
    /// and no page loads from it (`afterNodeChange`).
    func nodeChanged(_ app: WebApp, to id: String?, wipe: @escaping (_ app: WebApp, _ rekey: () -> Void) async -> Void) async {
        let host = PushKeys.normalized(app.host)
        // One under way, or waiting its turn, does it all.
        if changing.contains(host) { return await afterNodeChange(of: host) }
        changing.insert(host)
        following.insert(host)
        defer {
            following.remove(host)
            endChange(of: host)
        }
        await change(app, to: id, wipe: wipe)
    }

    private func change(_ app: WebApp, to id: String?, wipe: @escaping (_ app: WebApp, _ rekey: () -> Void) async -> Void) async {
        let host = PushKeys.normalized(app.host)
        if !(await renewKey(of: app) { await wipe(app, $0) }) { await wipe(app, {}) }
        // Only now, so a change cut short (iOS ending Ovenlight, say) comes again.
        pins[host] = id.map { NodePins.Pin(id: $0) }
    }

    /// Each host whose `nodeChanged` is under way or waits its turn, and what waits it out.
    private var changing: Set<String> = []
    private var afterChange: [String: [CheckedContinuation<Void, Never>]] = [:]

    /// Waits out a change of `host`'s node under way (`nodeChanged`): no page loads from the
    /// new node while the old one's data is still kept.
    func afterNodeChange(of host: String) async {
        let host = PushKeys.normalized(host)
        guard changing.contains(host) else { return }
        await withCheckedContinuation { afterChange[host, default: []].append($0) }
    }

    private func endChange(of host: String) {
        changing.remove(host)
        afterChange.removeValue(forKey: host)?.forEach { $0.resume() }
    }

    /// The app node `host` is pinned to (`NodePins`), by its stable ID, as a notification is
    /// shown and tapped.
    func pinnedNode(of host: String) -> String? { pins[PushKeys.normalized(host)]?.id }

    /// The app node each host was pinned to (`NodePins`), saved where the extension reads it.
    private var pins: [String: NodePins.Pin] {
        get { UnbackedRecord(file: pinsFile).read().flatMap { try? JSONDecoder().decode([String: NodePins.Pin].self, from: $0) } ?? [:] }
        set { UnbackedRecord(file: pinsFile).write(try? JSONEncoder().encode(newValue)) }
    }

    /// The app's menu: turns its notifications on or off for this iPhone, and tells its
    /// connector now if it can, else the next time it answers.
    func setOn(_ on: Bool, for app: WebApp) {
        let host = PushKeys.normalized(app.host)
        if on { off.remove(host) } else { off.insert(host) }
        record(Self.offFile).hosts = off
        // On its key too, for the extension, should its connector send before it hears.
        _ = PushKeys.key(for: host, owner: !app.isShared, muted: !on, create: false)
        // What was sent, or is on its way, says otherwise now: this goes now, or once that one
        // is done, answered or not, since the connector may have taken it.
        sent[host] = nil
        outOfDate(host)
        if let node = NodeManager.shared.node(for: app) { registerIfDue(app, node: node) }
    }

    /// An app removed from Ovenlight. Its key goes, so nothing its connector still sends
    /// opens, and so do the notifications it showed in Notification Center. Its connector is
    /// told to forget this iPhone for it, now or each time Ovenlight looks until it can be: a
    /// computer asleep when the app goes would otherwise keep notifying, and would seal the
    /// Offline Alert for the key that's gone.
    /// `now`: its removal goes now, and else only once something sends what's owed.
    func forget(_ app: WebApp, now: Bool = true) {
        forget(host: app.host, telling: app.hasConnector, through: app.membershipID, now: now)
    }

    /// Sign Out: tells the relay to drop those apps' grants, and the computers of the apps
    /// found on them to forget this iPhone while the owner's node still reaches them, since a
    /// logged-out node sends nothing. Each removal owed through that node gets one try, after
    /// the registration on its way at its slot if there is one, or is the removal on its way
    /// there, all at once and all within `removalsWait`, which a node still coming up (as one
    /// started for a Sign Out finished at launch) spends waiting for it. One still owed then
    /// stays owed for a later sign-in to the same tailnet. The owner's Offline Alerts, all-clears
    /// and Pilot Light's test leave Notification Center. The free month's reminders stay, since
    /// the subscription they warn about outlives Sign Out and they name no computer.
    func forgetOwnersApps(in apps: [WebApp]) async {
        let center = UNUserNotificationCenter.current()
        let owners: Set = [PushPresentation.computers, PushPresentation.pilotLight]
        let shown = await center.deliveredNotifications().filter {
            owners.contains($0.request.content.threadIdentifier) && !TrialReminder.ids.contains($0.request.identifier)
        }
        center.removeDeliveredNotifications(withIdentifiers: shown.map(\.request.identifier))
        // A key is the host's: an app that stays at the host keeps it (see `AppRegistry.remove`).
        let staying = Set(apps.filter { !$0.discovered || $0.isShared }.map { PushKeys.normalized($0.host) })
        for app in apps where app.discovered && !app.isShared && !staying.contains(PushKeys.normalized(app.host)) {
            forget(app, now: false)
        }
        let owed = pending.filter { $0.value.membershipID == nil }.map(\.key)
        let node = NodeManager.shared.owner
        let tries = owed.map { slot in
            // A removal already on its way is the slot's one try.
            let tried = removing.contains(slot)
            return Task { [self] in
                await sending[slot]?.value
                guard !Task.isCancelled, !tried else { return }
                while pending[slot]?.body != nil, node.state.isBusy, !Task.isCancelled {
                    await WebCoordinator.change(of: node, before: nil)
                }
                guard !Task.isCancelled else { return }
                await sendRemoval(at: slot)?.value
            }
        }
        let grants = syncRelay()
        let work = Task {
            await grants.value
            for attempt in tries { await attempt.value }
        }
        _ = await FirstResult<Bool>.ended(work) { [removalsWait] in try? await Task.sleep(for: removalsWait, clock: .suspending) }
        // The logout would cut off what's still on its way, which stays owed.
        for (attempt, slot) in zip(tries, owed) {
            attempt.cancel()
            sending[slot]?.cancel()
        }
    }

    /// How long Sign Out waits for its removals before the owner's node logs out; tests shorten it.
    var removalsWait: Duration = .seconds(20)

    /// Forgets, as `forget` does, each key whose app is gone without it (Ovenlight quit partway
    /// through a removal), whose connector's notifications would go on opening as the app.
    /// A key names no host (PushKeys), so its connector is told only when it's a computer
    /// remembered as having Pilot Light (`notifies`), the only kind with this iPhone's token
    /// or copies in the mailbox. A guest's key is told through the membership of its
    /// network, if one is left.
    func sweep(keeping apps: [WebApp], memberships: [Membership], ledger: MailboxLedger = Mailbox.shared.ledger) {
        let hosts = Set(apps.map { PushKeys.normalized($0.host) })
        let kept = Set(hosts.union([PushKeys.selfHost]).map(PushKeys.account))
        // Test builds of 1.1.0 kept these in preferences, which a backup carries.
        ["pilotLight.off", "pilotLight.notifies", "pilotLight.registered", "pilotLight.pendingOff", "keepWarm.misses",
         "ownerComputerListings", "pilotLightOn", "pilotLight.testSent"].forEach { defaults.removeObject(forKey: $0) }
        UserDefaults(suiteName: PushRendering.pinsGroup)?.removeObject(forKey: "pilotLight.nodePins")
        // A read that failed is no word of which keys are gone: what's kept of each host
        // stays, so the next sweep can still tell its connector.
        guard let keys = PushKeys.all() else { return }
        takeOwedKeys(keys)
        for key in keys where !kept.contains(key.account) {
            guard let host = notifies.first(where: { PushKeys.account($0) == key.account }) else {
                PushKeys.delete(account: key.account)
                continue
            }
            let membership = memberships.first { $0.networkDomain == InviteLink.networkDomain(of: host) }
            forget(host: host, telling: key.owner || membership != nil, through: key.owner ? nil : membership?.id)
        }
        // Only keys read say which slots are gone: a read that failed would drop every record.
        if let left = PushKeys.all() { ledger.keep(slots: Set(left.map { MailboxSeal.slot(for: $0.key.publicKey) })) }
        // A host can have misses and no key left, and a key read with no host leaves its pin.
        CopyMisses(directory: directory).forget { !hosts.contains($0) }
        if pins.keys.contains(where: { !hosts.contains($0) }) { pins = pins.filter { hosts.contains($0.key) } }
        remember(notifies: notifies.intersection(hosts))
    }

    /// Takes `host`'s notifications out of Notification Center.
    private func removeShown(of host: String) {
        Task {
            let center = UNUserNotificationCenter.current()
            let shown = await center.deliveredNotifications().filter { PushKeys.normalized($0.request.content.threadIdentifier) == host }
            center.removeDeliveredNotifications(withIdentifiers: shown.map(\.request.identifier))
        }
    }

    /// `telling`: its connector has this iPhone's registration, which goes through the
    /// membership's node, or the owner's for nil.
    private func forget(host: String, telling: Bool, through membershipID: String?, now: Bool = true) {
        let host = PushKeys.normalized(host)
        sent[host] = nil
        changedBy[host] = nil
        // An app added at the host later starts with none of these.
        CopyMisses(directory: directory).forget { $0 == host }
        // Nor a hold its key's node left (`NodePins`), which would drop a key made later at once.
        if pins[host] != nil { pins[host] = nil }
        if off.remove(host) != nil { record(Self.offFile).hosts = off }
        removeShown(of: host)
        // Nothing more goes to its connector, and the relay's next set leaves it out.
        remember(notifies: notifies.subtracting([host]))
        let took = registered.contains(host)
        if took { registered.remove(host) }
        let slot = Self.slot(host, through: membershipID)
        // Owed before the key is read, which can fail: a removal already owed there stands,
        // and else this one takes the key once the keys read (`takeOwedKeys`).
        if telling, pending[slot] == nil {
            var all = pending
            all[slot] = Pending(body: nil, membershipID: membershipID, since: .now, registered: took)
            pending = all
        }
        // Until they read, the relay still allows the removed computer.
        guard let keys = PushKeys.all() else { return }
        takeOwedKeys(keys)
        PushKeys.delete(host: host)
        // Its own, even during a Sign Out, whose one try for each removal it found came before
        // this one. What else is owed goes at the next look.
        if now { sendRemoval(at: slot) }
    }

    /// Gives each removal owed while the keys couldn't be read the key its app had, then lets
    /// the key go: one whose key is gone has nothing left to forget. At each return to the
    /// front and each look, so at the first once the keys read again. Whether any was.
    @discardableResult
    private func takeOwedKeys(_ read: [PushKeys.AppKey]? = nil) -> Bool {
        let unread = pending.filter { $0.value.body == nil }
        guard !unread.isEmpty, let keys = read ?? PushKeys.all() else { return false }
        for (slot, _) in unread {
            let host = Self.host(ofSlot: slot)
            guard let key = keys.first(where: { $0.account == PushKeys.account(host) })?.key else {
                drop(slot)
                continue
            }
            var all = pending
            all[slot]?.body = Self.removal(key: PushKeys.publicKey(of: key))
            pending = all
        }
        for host in Set(unread.keys.map(Self.host(ofSlot:))) { PushKeys.delete(host: host) }
        return true
    }

    /// Where a removal waits: its host and the guest membership whose node it goes through,
    /// or the host alone for the owner's node. Each node is a device of its own to the
    /// connector, whose registration only a removal through that node forgets, so a removal
    /// holds back only that node's registration at the host (`due`), and removals through
    /// two memberships neither wait for nor replace each other.
    nonisolated static func slot(_ host: String, through membershipID: String?) -> String {
        membershipID.map { "\(host) \($0)" } ?? host
    }

    /// The host a `slot` waits for.
    nonisolated static func host(ofSlot slot: String) -> String { String(slot.prefix { $0 != " " }) }

    /// Sends each removal still owed, through the node that reaches its computer. One is done
    /// once the connector answers, but for its own failure (5xx) and others the owner's node
    /// waits past (`removalAnswered`), and given up on after 30 days, or once its guest node
    /// is gone. A guest's node stays until then, even after Leave (see
    /// `GuestManager.collectOrphans`), but not once the owner removed this iPhone (`settle`).
    /// The sends it started.
    @discardableResult
    func retryPending() -> [Task<Void, Never>] {
        // A Sign Out gives the owner's node's removals their one try itself (`forgetOwnersApps`).
        let signingOut = NodeManager.shared.signingOut
        // The keys read again, so the relay can take the smaller set too.
        if takeOwedKeys() { syncRelay() }
        return pending.compactMap { slot, owed in signingOut && owed.membershipID == nil ? nil : sendRemoval(at: slot) }
    }

    /// Sends the removal owed at `slot`, unless a send is on its way there or its node isn't up.
    @discardableResult
    private func sendRemoval(at slot: String) -> Task<Void, Never>? {
        guard sending[slot] == nil, let owed = pending[slot], let body = owed.body else { return nil }
        let nodes = NodeManager.shared
        let node = owed.membershipID == nil ? nodes.owner : owed.membershipID.flatMap(nodes.guestNode)
        guard let node, Date.now.timeIntervalSince(owed.since) < Self.pendingFor else {
            drop(slot)
            return nil
        }
        guard node.state == .ready, let session = node.makeSession(timeout: 20) else { return nil }
        let task = Task {
            let outcome = await Self.post(body, to: Self.host(ofSlot: slot), session: session)
            session.finishTasksAndInvalidate()
            sending[slot] = nil
            removing.remove(slot)
            lookSoon(after: outcome, at: Self.host(ofSlot: slot), through: node)
            removalAnswered(outcome, at: slot)
        }
        sending[slot] = task
        removing.insert(slot)
        return task
    }

    /// Takes a removal's answer: any but one worth another try (`mayGoAgain`) is the last. Through
    /// the owner's node an answer without Pilot Light from a computer that took this iPhone's
    /// registration isn't either: it may have been rolled back to a connector without Pilot
    /// Light, which its next update brings back with the registration. A guest's node, which
    /// stays while one is owed, isn't kept for that.
    func removalAnswered(_ outcome: Outcome?, at slot: String) {
        switch outcome {
        case _ where Self.mayGoAgain(outcome):
            break
        case .unsupported where pending[slot].map { $0.membershipID == nil && $0.registered } == true:
            break
        default:
            drop(slot)
        }
    }

    /// Whether a removal is still owed through this guest membership, whose node then stays.
    func owes(through membershipID: String) -> Bool {
        pending.values.contains { $0.membershipID == membershipID }
    }

    /// The owner removed this iPhone from their network, and their connectors forgot its
    /// registrations with the device: every removal owed through that membership, those
    /// its apps' going just queued among them, is dropped unsent, so its node needn't stay.
    func settle(through membershipID: String) {
        pending = pending.filter { $0.value.membershipID != membershipID }
    }

    /// A removal done or given up on: a guest membership kept only to send it goes now.
    private func drop(_ slot: String) {
        var all = pending
        let owed = all.removeValue(forKey: slot)
        pending = all
        if owed?.membershipID != nil { Task { await GuestManager.shared.collectOrphans() } }
    }

    /// Sends this iPhone's registration to the app's connector, when due.
    func registerIfDue(_ app: WebApp, node: MembershipNode) {
        // None through the owner's node during a Sign Out, whose removals have gone, even with
        // Use My Own Computers tapped meanwhile: the connector would keep one through this
        // node, which the next one's removal doesn't forget.
        guard node !== NodeManager.shared.owner || !NodeManager.shared.signingOut else { return }
        let host = PushKeys.normalized(app.host), slot = Self.slot(host, through: app.membershipID)
        guard let (body, misses) = due(app), let session = node.makeSession(timeout: 20) else { return }
        sending[slot] = Task {
            let outcome = await Self.post(misses.map { Self.body(body, misses: $0) } ?? body, to: host, session: session)
            session.finishTasksAndInvalidate()
            sending[slot] = nil
            let wasStale = stale.remove(slot) != nil
            lookSoon(after: outcome, at: host, through: node)
            // A removal owed since outranks it: the app went, or this iPhone is signing out.
            guard pending[slot] == nil else { return }
            answered(outcome, for: host, body: body, misses: misses)
            // One gone out of date on its way (a switch flipped, a new StableID) goes again as
            // it is now, whatever its answer. The token goes once an answer says Pilot Light
            // started, and its going once one says it lapsed.
            if wasStale {
                sent[host] = nil
                registerIfDue(app, node: node)
            } else if case .registered = outcome {
                registerIfDue(app, node: node)
            }
        }
    }

    /// What's on its way to `host`, or to every host for nil, says something out of date, as
    /// for a node back under a new StableID: each registration goes again once it's done.
    private func outOfDate(_ host: String? = nil) {
        stale.formUnion(sending.keys.filter { !removing.contains($0) && (host == nil || Self.host(ofSlot: $0) == host) })
    }

    /// Takes a registration's answer: a 200 counts it, and the misses it carried, as sent,
    /// and an answer from the connector says whether its computer has Pilot Light.
    func answered(_ outcome: Outcome?, for host: String, body: Data, misses: CopyMisses.Counts?) {
        let host = PushKeys.normalized(host)
        switch outcome {
        case .registered(let on):
            sent[host] = body
            if !registered.contains(host) { registered.insert(host) }
            if let misses { CopyMisses(directory: directory).clear(misses, for: host) }
            if on == notifies.contains(host) {
                changedBy[host] = nil
            } else if (changedBy[host] ?? body) == body {
                changedBy[host] = body
                remember(notifies: on ? notifies.union([host]) : notifies.subtracting([host]))
            }
        case .unsupported:
            // A connector without Pilot Light: asked again at the next look. Copies missed
            // meanwhile aren't owed to the one that comes with the update.
            CopyMisses(directory: directory).forget { $0 == host }
            changedBy[host] = nil
            remember(notifies: notifies.subtracting([host]))
        case .refused(let status, _):
            log.info("notifications: \(host, privacy: .private(mask: .hash)) refused the registration with \(status)")
        case nil:
            // Not reached: asked again at the next look, which comes a minute on when the host
            // answered the node's last (`lookSoon`).
            break
        }
    }

    /// Whether a send's answer is worth another try: none at all, the connector's own failure
    /// (5xx), or its not knowing this iPhone's node yet (`unknown_caller`), as just after a join
    /// or a sign-in.
    nonisolated static func mayGoAgain(_ outcome: Outcome?) -> Bool {
        switch outcome {
        case nil, .refused(500..., _), .refused(_, .unknownCaller): true
        default: false
        }
    }

    /// A send through `node` whose answer may go again brings the node's next look, which sends
    /// it again, when `host` answered the node's last. A computer that didn't is looked at on its
    /// own schedule, and a send cut short says nothing. It has no cap: a computer that keeps
    /// failing is looked at no more often than one that misses a look, a minute on
    /// (`Discovery.lookAgain`).
    private func lookSoon(after outcome: Outcome?, at host: String, through node: MembershipNode) {
        guard Self.mayGoAgain(outcome), !Task.isCancelled, node.answers?[host] == true else { return }
        node.lookSoon()
    }

    /// `hosts` is what's saved, as just read, with a change.
    /// The relay's grants follow, as only these computers' apps have the address.
    private func remember(notifies hosts: Set<String>) {
        guard hosts != notifies else { return }
        // An open menu's Notifications switch follows the answer.
        objectWillChange.send()
        record(Self.notifiesFile).hosts = hosts
        syncRelay()
    }

    /// The registration the app's connector is owed, and the copies missed since the last
    /// one, which ride along and are counted once. The token goes only to a computer whose last
    /// answer said it has Pilot Light: it's one for the whole iPhone, so owners comparing what
    /// their computers keep could otherwise tie its apps together. It goes with the app's grant,
    /// once the relay holds that (`address(for:)`), which it's sent if it doesn't, as for a key
    /// made anew under a host already known (`renewKey`). Due each time Ovenlight
    /// comes to the front and again whenever it changes, as when the relay takes the grant.
    /// Nil while none is due.
    /// None while the binding can't be trusted, as one without its address would clear the
    /// connector's.
    func due(_ app: WebApp) -> (body: Data, misses: CopyMisses.Counts?)? {
        let host = PushKeys.normalized(app.host), slot = Self.slot(host, through: app.membershipID)
        // A removal still waiting for its key holds back every slot at the host, which a guest
        // app added again through another membership would otherwise register under.
        guard sending[slot] == nil, pending[slot] == nil, !untrusted,
              !pending.contains(where: { $0.value.body == nil && Self.host(ofSlot: $0.key) == host }),
              let key = PushKeys.key(for: host, owner: !app.isShared, muted: off.contains(host), create: true) else { return nil }
        let to = notifies.contains(host) ? address(for: key) : nil
        if notifies.contains(host), to == nil, binding?.secret != nil || claimDue { syncRelay(atLook: true) }
        let body = Self.body(key: PushKeys.publicKey(of: key), to: to, alerts: !denied && !off.contains(host), sleep: !denied)
        let misses = CopyMisses(directory: directory).counts(for: host)
        return sent[host] != body || misses != nil ? (body, misses) : nil
    }

    // MARK: The relay's binding

    /// What the relay holds for this iPhone's address: the secret this iPhone made when it
    /// answered the relay's challenge to its claim, the last seq the relay took, and the
    /// grants (`grantHash`) of the apps it sends for. The relay sends to this iPhone only for
    /// those, so an owner who removed this iPhone from an app can no longer reach it. A
    /// binding with no secret is a claim sent and not yet answered.
    struct Binding: Codable, Equatable {
        var token: String
        var secret: String?
        var seq = 0
        var grants: [String] = []
        /// When the relay last took `grants`.
        var confirmed: Date?
        /// While unbound, the last challenge to the claim, and when it came.
        var challenge: String?
        var challenged: Date?
        /// Earlier addresses whose DELETE hasn't got through.
        var retired: [Retired] = []
        /// The relay's ticket for `secret`, from its last 200, sent back beside it: the relay
        /// counts a PUT that carries it on limits of its own, and one without it as before.
        var ticket: String?
    }

    /// An earlier address and the secret that unbinds it.
    struct Retired: Codable, Equatable {
        var token: String
        var secret: String
    }

    static let bindingKey = "pilotLight.binding"
    /// The seqs the relay takes: whole numbers from 0 through 2^53 - 1, so the next can't overflow.
    static let seqs = 0...(1 << 53) - 1
    /// The relay's challenge, in the background push that answers a claim.
    static let claimField = "ovenlight-claim"
    /// The relay takes a challenge in its own 10-minute window and the next, so it lives 10 to
    /// 20 minutes from when it came. An answer the relay finds too late gets a 401, and the
    /// claim goes again.
    static let challengeFor: TimeInterval = 20 * 60
    /// The relay drops an address with no PUT in 400 days.
    static let putAgainAfter: TimeInterval = 300 * 24 * 3600
    /// The most grants the relay holds for an address.
    static let grantsLimit = 64

    /// Marks this install's folder once it has a binding (`binding`). Not backed up, as the
    /// binding isn't.
    private var bindingMark: URL { directory.appendingPathComponent("push-binding") }

    /// Kept in the Keychain (PushKeys), whose items outlive Ovenlight, and marked in this
    /// install's folder and its defaults, which don't. One in a folder with no mark is an
    /// earlier install's, and goes, so this one claims afresh. Defaults that read empty, as at
    /// a launch prewarmed before the first unlock, are no such sign, and nor is a Keychain
    /// read that fails now (`untrusted`). Defaults that say there's one the Keychain doesn't
    /// have, as after a move to a new iPhone, which carries defaults but never the item, mean
    /// there's none: both read only after the first unlock.
    var binding: Binding? {
        get {
            let data: Data
            switch PushKeys.binding() {
            case .item(let item):
                data = item
            case .missing:
                if defaults.bool(forKey: Self.bindingKey) { defaults.set(false, forKey: Self.bindingKey) }
                return nil
            case .unreadable:
                return nil
            }
            guard FileManager.default.fileExists(atPath: bindingMark.path) else {
                PushKeys.setBinding(nil)
                return nil
            }
            guard defaults.bool(forKey: Self.bindingKey) else { return nil }
            // A seq outside the relay's goes back to 0, and the relay's 409 answers with its own.
            guard var held = try? JSONDecoder().decode(Binding.self, from: data) else { return nil }
            if !Self.seqs.contains(held.seq) { held.seq = 0 }
            return held
        }
        set {
            // Marked in defaults and in the folder first, so a kill before the Keychain takes it
            // can't leave an item the getter throws away as an earlier install's; a mark with no
            // item reads as none. Cleared in defaults only once the Keychain let it go.
            let data = newValue.flatMap { try? JSONEncoder().encode($0) }
            if data != nil {
                defaults.set(true, forKey: Self.bindingKey)
                if !FileManager.default.fileExists(atPath: bindingMark.path) {
                    try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
                    FileManager.default.createFile(atPath: bindingMark.path, contents: Data())
                }
            }
            guard PushKeys.setBinding(data) else { return }
            #if DEBUG
            if Self.endsAfterKeychainWrite { return }
            #endif
            if data == nil { defaults.set(false, forKey: Self.bindingKey) }
        }
    }

    #if DEBUG
    /// Tests: the process ends as the Keychain takes the binding.
    nonisolated(unsafe) static var endsAfterKeychainWrite = false
    #endif

    /// The Keychain can't read the binding now, or this install's binding is in it while
    /// defaults read without its mark: they can't be read yet, nor the file of the hosts the
    /// grants come from. No step reaches the relay or writes the binding, which would take a
    /// smaller set or a claim afresh, until both can.
    private var untrusted: Bool {
        switch PushKeys.binding() {
        case .item: FileManager.default.fileExists(atPath: bindingMark.path) && !defaults.bool(forKey: Self.bindingKey)
        case .missing: false
        case .unreadable: true
        }
    }

    /// Nil while tests run, so the test host never reaches the relay, and tests set their own.
    /// Each relay step asks for it before it reads the binding, whose read can delete it.
    var relaySession: () -> URLSession? = { NodeManager.isRunningTests ? nil : PilotLightRelay.session() }
    /// The relay's work, one step after another, so each starts from what the last one saved.
    private(set) var relayWork: Task<Void, Never>?
    /// A `syncRelay` not yet started, which any other asked for meanwhile joins.
    private var queuedSync: Task<Void, Never>?
    /// The PUT a challenge brought while bound (`answer`), which another challenge joins.
    private var healing: Task<Void, Never>?
    /// Whether the queued sync was asked for only by looks (`due`).
    private var queuedAtLook = false
    /// The grants of the last PUT the relay refused, which a look doesn't send again.
    private var refused: [String]?
    /// Called once a claim binds: the test after a purchase waits for that (`PilotLightTest`).
    var onBound: () -> Void = { if !NodeManager.isRunningTests { Task { await PilotLightTest.sendIfDue() } } }

    @discardableResult
    private func onRelay(_ work: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
        let before = relayWork
        let task = Task {
            await before?.value
            await work()
        }
        relayWork = task
        return task
    }

    /// The grant for an app's key, which its connector sends with each push: HKDF-SHA256 of
    /// the key's raw bytes, in unpadded base64url.
    nonisolated static func grant(of key: Curve25519.KeyAgreement.PrivateKey) -> String {
        MailboxSeal.name(grantBytes(of: key))
    }

    /// What the relay keeps of a grant for this iPhone: the SHA-256 of the grant's digest and
    /// the secret's, in unpadded base64url, so no two phones' rows show the same app.
    /// `secret`: its 32 raw bytes.
    nonisolated static func grantHash(of key: Curve25519.KeyAgreement.PrivateKey, secret: Data) -> String {
        MailboxSeal.name(Data(SHA256.hash(data: Data(SHA256.hash(data: grantBytes(of: key))) + Data(SHA256.hash(data: secret)))))
    }

    nonisolated private static func grantBytes(of key: Curve25519.KeyAgreement.PrivateKey) -> Data {
        HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: key.rawRepresentation), salt: Data(),
                               info: Data("ovenlight push grant v1".utf8), outputByteCount: 16).withUnsafeBytes { Data($0) }
    }

    /// The keys whose grants the relay should hold: the self key's, for the test, then those
    /// of the computers that have Pilot Light, the only ones given this iPhone's address, up to
    /// the relay's limit. Nil while the Keychain can't read the keys, even when it read the
    /// binding: a set read without them would be smaller than it is.
    private var grantKeys: [Curve25519.KeyAgreement.PrivateKey]? {
        guard let all = PushKeys.all() else { return nil }
        var keys: [String: Curve25519.KeyAgreement.PrivateKey] = [:]
        for key in all { keys[key.account] = key.key }
        let hosts = [PushKeys.selfHost] + notifies.subtracting([PushKeys.selfHost]).sorted()
        return Array(hosts.compactMap { keys.removeValue(forKey: PushKeys.account($0)) }.prefix(Self.grantsLimit))
    }

    private static func grants(of keys: [Curve25519.KeyAgreement.PrivateKey], secret: Data) -> [String] {
        keys.map { grantHash(of: $0, secret: secret) }
    }

    /// The address and grant a connector may have for the key: only once the relay has taken
    /// a set that holds the grant, since until then a push sent with it would be refused.
    private func address(for key: Curve25519.KeyAgreement.PrivateKey) -> (token: String, grant: String)? {
        guard let binding, binding.token == token ?? binding.token, let secret = binding.secret.flatMap(MailboxSeal.decodeBase64URL),
              binding.grants.contains(Self.grantHash(of: key, secret: secret)) else { return nil }
        return (binding.token, Self.grant(of: key))
    }

    /// The self key's address and grant, once the relay holds it.
    func confirmed(_ key: Curve25519.KeyAgreement.PrivateKey) async -> (token: String, grant: String)? {
        await syncRelay().value
        return address(for: key)
    }

    /// Brings the relay up to date with this iPhone, at a new token, a change to the grants,
    /// and each return to the front. An address a new token retired is unbound, and so is one
    /// with no grants left, so a phone with no Pilot Light computer holds no row, until a
    /// DELETE gets through. An unbound address is claimed once there's a grant to hold, and a
    /// bound one gets a PUT of its grants when they changed or the relay last took them 300
    /// days ago.
    @discardableResult
    func syncRelay() -> Task<Void, Never> { syncRelay(atLook: false) }

    @discardableResult
    private func syncRelay(atLook look: Bool) -> Task<Void, Never> {
        if let queuedSync {
            if !look { queuedAtLook = false }
            return queuedSync
        }
        queuedAtLook = look
        let task = onRelay { [self] in
            queuedSync = nil
            let look = queuedAtLook
            guard let session = relaySession() else { return }
            defer { session.finishTasksAndInvalidate() }
            guard !untrusted, let token = token ?? binding?.token, let keys = grantKeys else { return }
            if let held = binding, held.token != token || (held.secret != nil && keys.isEmpty) {
                if held.token != token { refused = nil }
                binding = Binding(token: token, retired: held.retired + (held.secret.map { [Retired(token: held.token, secret: $0)] } ?? []))
                // A write the Keychain didn't take leaves the old binding, which is no reason to put.
                guard let now = binding, now.token == token, now.secret == nil else { return }
            }
            for old in binding?.retired ?? [] {
                // Done only at the relay's 204: any other answer, as a 403 from the edge in front of
                // it, could hide one that never reached it.
                guard let (status, _, _) = await relay("DELETE", ["to": Self.address(token: old.token), "secret": old.secret], session: session),
                      status == 204, var held = binding else { continue }
                held.retired.removeAll { $0 == old }
                binding = held.secret == nil && held.challenge == nil && held.retired.isEmpty && grantKeys?.isEmpty == true ? nil : held
            }
            if binding?.secret != nil { await put(session, atLook: look) } else { await claim(token, session: session) }
        }
        queuedSync = task
        return task
    }

    /// Claims the address: the relay answers with a challenge in a background push, which
    /// only this iPhone gets, and paces them. A challenge whose answer didn't get through is
    /// answered again while the relay still takes it, with no new claim.
    private func claim(_ token: String, session: URLSession) async {
        guard !untrusted, grantKeys?.isEmpty == false else { return }
        claimDue = false
        var held = binding ?? Binding(token: token)
        if let challenge = held.challenge, let at = held.challenged, Date.now.timeIntervalSince(at) < Self.challengeFor {
            await sendAnswer(challenge, session: session)
            return
        }
        held.challenge = nil
        held.challenged = nil
        if binding != held { binding = held }
        _ = await relay("POST", path: "v1/phone/claim", ["to": Self.address(token: held.token)], session: session)
    }

    /// Answers the relay's challenge to a claim on its way, with a new secret and the grants.
    /// The challenge is kept, for another try should this one not get through. One that comes
    /// while bound says the relay found the address unbound, as when it lost the row: a PUT
    /// goes at once, and a 401 answers the challenge, held only in memory until then.
    @discardableResult
    func answer(_ challenge: String) -> Task<Void, Never> {
        if !untrusted, var held = binding, held.secret == nil {
            held.challenge = challenge
            held.challenged = .now
            binding = held
        } else if !untrusted, binding?.secret != nil, grantKeys?.isEmpty == false {
            if let healing { return healing }
            let task = onRelay { [self] in
                defer { healing = nil }
                guard let session = relaySession() else { return }
                defer { session.finishTasksAndInvalidate() }
                await put(session, atLook: false, holding: challenge)
            }
            healing = task
            return task
        }
        return onRelay { [self] in
            guard let session = relaySession() else { return }
            defer { session.finishTasksAndInvalidate() }
            await sendAnswer(challenge, session: session)
        }
    }

    /// `rebinding`: for the bound address whose PUT the relay refused (`put`), which a failure
    /// leaves to it. True once bound.
    @discardableResult
    private func sendAnswer(_ challenge: String, session: URLSession, rebinding: Bool = false) async -> Bool {
        let keys = grantKeys
        guard !untrusted, let held = binding, (held.secret == nil) != rebinding, let keys, !keys.isEmpty else { return false }
        let bytes = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        let secret = MailboxSeal.name(bytes), grants = Self.grants(of: keys, secret: bytes)
        let fields: [String: Any] = ["to": Self.address(token: held.token), "c": challenge, "newSecret": secret,
                                     "seq": held.seq + 1, "grants": grants]
        switch await relay("PUT", fields, session: session) {
        case let (200, seq, ticket)?:
            binding = Binding(token: held.token, secret: secret, seq: seq ?? held.seq + 1, grants: grants, confirmed: .now, retired: held.retired, ticket: ticket)
            // Rebound, each registration is as it was: the address and grants are the same.
            guard !rebinding else { return true }
            // Each app registers again: a connector may have dropped the address when the relay
            // lost the row, and the registration is the same as before.
            sent = [:]
            outOfDate()
            NodeManager.shared.registerForNotifications()
            onBound()
            return true
        case (401, _, _)? where !rebinding:
            // Too old a challenge: the claim goes again.
            claimDue = true
            if var now = binding, now.challenge == challenge {
                now.challenge = nil
                now.challenged = nil
                binding = now
            }
            await claim(held.token, session: session)
        default:
            break
        }
        return false
    }

    /// A PUT of the grants. A stale seq (409) goes again above the relay's, and an unknown
    /// secret (401) means the relay holds no binding: connectors lose the address, and it's
    /// claimed again. One not reached goes at the next change or return to the front, and so
    /// does one refused otherwise, as at a 429 or 400, but never again at a look (`due`).
    /// `holding`: the relay's challenge, which makes one PUT due and a 401 answers (`answer`).
    private func put(_ session: URLSession, atLook look: Bool, holding: String? = nil) async {
        var challenge = holding
        for _ in 0..<4 {
            guard var held = binding, let secret = held.secret, let bytes = MailboxSeal.decodeBase64URL(secret), let keys = grantKeys else { return }
            // No grants left since the sync started: the next one unbinds the address instead.
            guard !keys.isEmpty else {
                syncRelay()
                return
            }
            let grants = Self.grants(of: keys, secret: bytes)
            let due = challenge != nil || held.confirmed.map { Date.now.timeIntervalSince($0) > Self.putAgainAfter } ?? true
            guard grants != held.grants || due, !look || grants != refused else { return }
            var fields: [String: Any] = ["to": Self.address(token: held.token), "secret": secret, "seq": held.seq + 1, "grants": grants]
            if let ticket = held.ticket { fields["ticket"] = ticket }
            switch await relay("PUT", fields, session: session) {
            case let (200, seq, ticket)?:
                held.seq = seq ?? held.seq + 1
                held.ticket = ticket
                held.grants = grants
                held.confirmed = .now
                binding = held
                refused = nil
                challenge = nil
                NodeManager.shared.registerForNotifications()
            case let (409, seq?, _)?:
                held.seq = seq
                binding = held
            case (401, _, _)?:
                // The relay's challenge binds the address again before any computer hears it went.
                if let challenge, await sendAnswer(challenge, session: session, rebinding: true) { return }
                binding = Binding(token: held.token, seq: held.seq, retired: held.retired)
                claimDue = true
                NodeManager.shared.registerForNotifications()
                return await claim(held.token, session: session)
            case _?:
                refused = grants
                return
            case nil:
                return
            }
        }
    }

    /// A request to the relay's /v1/phone routes: its status, and the seq and ticket its answer
    /// carries, each taken only in the relay's own shape (`seqs`, and 16 bytes in base64url for a
    /// ticket). Nil when the relay couldn't be reached.
    private func relay(_ method: String, path: String = "v1/phone", _ fields: [String: Any], session: URLSession) async -> (Int, Int?, String?)? {
        guard let url = URL(string: path, relativeTo: PilotLightRelay.url) else { return nil }
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try? JSONSerialization.data(withJSONObject: fields, options: .sortedKeys)
        guard let (data, response) = try? await session.cappedData(for: request, within: .seconds(10)),
              let status = (response as? HTTPURLResponse)?.statusCode else { return nil }
        let answer = (try? JSONSerialization.jsonObject(with: data.shallowJSON())) as? [String: Any]
        let seq = answer?["seq"] as? Int, ticket = answer?["ticket"] as? String
        return (status, seq.flatMap { Self.seqs.contains($0) ? $0 : nil }, ticket.flatMap { MailboxSeal.isName($0) ? $0 : nil })
    }

    enum Outcome: Equatable {
        /// `notifies`: the computer has Pilot Light.
        case registered(notifies: Bool)
        case unsupported
        /// With the connector's code, when it gave one.
        case refused(Int, ConnectorError? = nil)
    }

    /// Posts a registration. Nil when the connector couldn't be reached.
    nonisolated static func post(_ body: Data, to host: String, session: URLSession) async -> Outcome? {
        guard let url = URL(string: "https://\(host)/__ovenlight/push") else { return nil }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = body
        guard let (data, response) = try? await session.cappedData(for: request),
              let status = (response as? HTTPURLResponse)?.statusCode else { return nil }
        switch status {
        case 200: return .registered(notifies: ((try? JSONSerialization.jsonObject(with: data.shallowJSON())) as? [String: Any])?["notifies"] as? Bool ?? false)
        case 404 where ConnectorError(response, body: data) == .notFound: return .unsupported
        default: return .refused(status, ConnectorError(response, body: data))
        }
    }

    /// Where the relay reaches this iPhone, as connectors and the relay take it.
    nonisolated static func address(token: String) -> [String: Any] {
        ["apns": ["token": token, "sandbox": sandbox]]
    }

    /// A registration: the app's key, this iPhone's address and the app's grant once the relay
    /// holds it, and its switches. `alerts` sends the app's notifications, `sleep` the computer's Offline Alert
    /// (read only from the owner), and wakes are always on, since a background push needs no
    /// permission.
    nonisolated static func body(key: String, to: (token: String, grant: String)?, alerts: Bool, sleep: Bool) -> Data {
        var fields: [String: Any] = ["key": key, "alerts": alerts, "wakes": true, "sleep": sleep]
        if let to {
            fields["to"] = address(token: to.token)
            fields["grant"] = to.grant
        }
        return (try? JSONSerialization.data(withJSONObject: fields, options: .sortedKeys)) ?? Data()
    }

    /// A registration with the copies missed since the last one.
    nonisolated static func body(_ body: Data, misses: CopyMisses.Counts) -> Data {
        guard var fields = (try? JSONSerialization.jsonObject(with: body)) as? [String: Any] else { return body }
        var counts: [String: Int] = [:]
        if misses.none > 0 { counts["none"] = misses.none }
        if misses.old > 0 { counts["old"] = misses.old }
        fields["misses"] = counts
        return (try? JSONSerialization.data(withJSONObject: fields, options: .sortedKeys)) ?? body
    }

    /// A removed app's: forget this iPhone's registration, by the key the app had.
    nonisolated static func removal(key: String) -> Data {
        (try? JSONSerialization.data(withJSONObject: ["key": key, "remove": true], options: .sortedKeys)) ?? Data()
    }

    /// A removal owed to a removed app's connector, the guest membership whose node reaches
    /// it (nil for the owner's own), and when the app was removed.
    /// `registered`: its connector took this iPhone's registration (`registered`).
    struct Pending: Codable, Equatable {
        /// None until the keys read, to find the key the app had (`takeOwedKeys`).
        var body: Data?
        var membershipID: String?
        var since: Date
        var registered = false
    }

    /// By `slot`.
    private var pending: [String: Pending] {
        get { record(Self.pendingFile).read().flatMap { try? JSONDecoder().decode([String: Pending].self, from: $0) } ?? [:] }
        set { record(Self.pendingFile).write(try? JSONEncoder().encode(newValue)) }
    }
}

/// The openings, per app host, where a copy would have stepped in for an app whose computer
/// couldn't be reached, but there was none (`none`: no copy, or none with its start page) or
/// only one older than a day (`old`). Each registration takes them to the app's connector,
/// which tells the owner, and a 200 clears what it took.
struct CopyMisses {
    var directory = SavedJSON.directory
    static let file = "copy-misses.json"
    static let oldAfter: TimeInterval = 24 * 3600
    /// The most a count reads as, with one below none as none, so counting one more can't overflow.
    static let most = Int(Int32.max)

    enum Kind: String { case none, old }

    struct Counts: Codable, Equatable {
        var none = 0
        var old = 0
    }

    private var all: [String: Counts] {
        get {
            (record.read().flatMap { try? JSONDecoder().decode([String: Counts].self, from: $0) } ?? [:])
                .mapValues { Counts(none: min(max($0.none, 0), Self.most), old: min(max($0.old, 0), Self.most)) }
        }
        nonmutating set { record.write(try? JSONEncoder().encode(newValue)) }
    }

    private var record: UnbackedRecord { UnbackedRecord(file: directory.appendingPathComponent(Self.file)) }

    func note(_ kind: Kind, for host: String) {
        var counts = all[PushKeys.normalized(host)] ?? Counts()
        switch kind {
        case .none: counts.none += 1
        case .old: counts.old += 1
        }
        all[PushKeys.normalized(host)] = counts
    }

    /// Nil when there are none.
    func counts(for host: String) -> Counts? {
        all[PushKeys.normalized(host)].flatMap { $0 == Counts() ? nil : $0 }
    }

    /// Forgets the counts of each host `gone` says, as its app is.
    func forget(where gone: (String) -> Bool) {
        all = all.filter { !gone($0.key) }
    }

    /// Takes away what a registration carried, keeping any counted while it was on its way.
    func clear(_ sent: Counts, for host: String) {
        let host = PushKeys.normalized(host)
        guard var counts = all[host] else { return }
        counts.none = max(counts.none - sent.none, 0)
        counts.old = max(counts.old - sent.old, 0)
        all[host] = counts == Counts() ? nil : counts
    }
}

extension UnbackedRecord {
    /// A record of hosts, as a JSON array of strings.
    var hosts: Set<String> {
        get { Set(read().flatMap { try? JSONDecoder().decode([String].self, from: $0) } ?? []) }
        nonmutating set { write(try? JSONEncoder().encode(newValue.sorted())) }
    }
}

extension PushRegistration: UNUserNotificationCenterDelegate {
    /// Shown while Ovenlight is open, as on the Lock Screen: one the extension made quiet (a
    /// message shown before, one too old to be news, or one it couldn't open) goes only to
    /// Notification Center, with no banner or sound.
    nonisolated static func presentation(of content: UNNotificationContent) -> UNNotificationPresentationOptions {
        content.interruptionLevel == .passive ? [.list] : [.banner, .list, .sound]
    }

    /// The share notification leads into Ovenlight, and inside it shows nothing: the picker is
    /// already up, or comes up past the lock.
    nonisolated static func presentation(of request: UNNotificationRequest) -> UNNotificationPresentationOptions {
        request.identifier == ShareHandoff.notification ? [] : presentation(of: request.content)
    }

    /// Answered at once, on the main thread iOS calls it on: the async form answers iOS from
    /// Swift's own threads, which is what stopped the app on a tap, so neither handler uses it.
    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                            withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
        #if DEBUG
        // Simulator testing: `-pushLog YES` writes what each notification opens as to
        // Documents/push-log.txt, since a simulated push skips the notification extension:
        // title, subtitle, body, the page a tap opens and "quiet" for one with no banner.
        if UserDefaults.standard.bool(forKey: "pushLog") {
            let shown = PushRendering.content(for: notification.request.content, keys: PushKeys.all() ?? [],
                                              seen: PushSeen(), now: .now)
            let line = [shown.title, shown.subtitle, shown.body, PushRendering.target(of: shown.userInfo, keys: PushKeys.all() ?? [])?.path ?? "",
                        shown.interruptionLevel == .passive ? "quiet" : ""].joined(separator: "\t") + "\n"
            SavedJSON.appendToDocuments(line, file: "push-log.txt")
        }
        #endif
        done(Self.presentation(of: notification.request))
    }

    /// A tap on an app's notification opens the app at its page, once Ovenlight is unlocked.
    /// The completion-handler form, called on the main thread: the async form calls it on
    /// Swift's own threads, and UIKit stops the app when a tap launched or resumed it.
    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                            withCompletionHandler done: @escaping () -> Void) {
        guard response.actionIdentifier == UNNotificationDefaultActionIdentifier else { return done() }
        let request = response.notification.request
        let userInfo = request.content.userInfo, remote = request.trigger is UNPushNotificationTrigger
        // The keys are read off the main thread.
        Task {
            let tap = Self.tap(of: userInfo, remote: remote, keys: PushKeys.all() ?? [])
            await MainActor.run {
                defer { done() }
                guard let tap else { return }
                guard let router else { return pendingTap = tap }
                open(tap, with: router)
            }
        }
    }
}

/// Hands iOS's APNs token to PushRegistration, which takes notification taps from launch
/// on, as iOS requires for a tap that launches the app.
final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        UNUserNotificationCenter.current().delegate = MainActor.assumeIsolated { PushRegistration.shared }
        #if DEBUG
        // Simulator testing: `-pushClaim <c>` brings the relay's challenge to a claim here, as
        // its push would, since `simctl push` never reaches this delegate.
        if let challenge = UserDefaults.standard.string(forKey: "pushClaim") {
            self.application(application, didReceiveRemoteNotification: ["aps": ["content-available": 1], PushRegistration.claimField: challenge],
                             fetchCompletionHandler: { _ in })
        }
        #endif
        return true
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        MainActor.assumeIsolated { PushRegistration.shared.didRegister(deviceToken) }
    }

    /// The relay's wakes are background pushes, content-available, where an app's message
    /// is an alert.
    static func isWake(_ userInfo: [AnyHashable: Any]) -> Bool {
        (userInfo["aps"] as? [String: Any])?["content-available"] as? Int == 1
    }

    /// The relay's wake: a background push, sent when a manifest in the mailbox changed. A
    /// revocation's carries its sealed record (`r`), taken first, with no network. Ovenlight
    /// then checks its manifests. The wake answers within the 30 seconds iOS gives it, and a
    /// record's taking may run on past it (`MailboxRefresh.wake`).
    func application(_ application: UIApplication, didReceiveRemoteNotification userInfo: [AnyHashable: Any],
                     fetchCompletionHandler done: @escaping (UIBackgroundFetchResult) -> Void) {
        // The relay's challenge to a claim is a background push too, but no wake.
        if let challenge = userInfo[PushRegistration.claimField] as? String {
            Task { @MainActor in
                let registration = PushRegistration.shared
                // Bound, it says the relay found the address unbound (`answer`).
                guard registration.binding != nil else { return done(.noData) }
                // Within iOS's time, as the relay's other steps may be ahead of it.
                _ = await FirstResult<Bool>.ended(registration.answer(challenge)) {
                    try? await Task.sleep(for: MailboxRefresh.backgroundLimit, clock: .suspending)
                }
                done(registration.binding?.secret != nil ? .newData : .failed)
            }
            return
        }
        // iOS also brings an app's alert here while Ovenlight is in front: no wake, no pass.
        guard Self.isWake(userInfo) else { return done(.noData) }
        let record = (userInfo["r"] as? String).flatMap { Data(base64Encoded: $0) }
        Task { done(await MailboxRefresh.wake(record)) }
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        Logger(subsystem: "com.snowyghost.ovenlight", category: "notifications")
            .info("notifications: no APNs token: \(error.localizedDescription, privacy: .public)")
    }
}
