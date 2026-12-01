import Foundation
import os
import TailscaleKit

/// Why joining someone's app didn't work. Guests see them, so every message is neutral but
/// `lockedOut`'s, which names the Tailnet Lock that keeps the owner's network shut to this iPhone.
enum JoinError: Error, Equatable {
    /// The control server refused the key because it was used before.
    case keyUsed
    case expired
    /// The control server refused the key for another reason.
    case keyRefused
    /// The connector didn't accept the claim (the invite was canceled or never existed).
    case notInvited
    case usedOnAnotherDevice
    /// The invite is for someone else, and this iPhone is already set up as another guest.
    case someoneElses
    /// Couldn't reach the owner's network or app in time. The invite is kept to retry.
    case network
    /// As `network`, on a node Tailnet Lock keeps out (`TailnetStatus.isLockedOut`): only the
    /// owner signing it lets it in. The invite is kept to retry.
    case lockedOut
    case canceled
    /// The invite is for one of this iPhone's own apps.
    case ownApp
    /// The key registered the node in a network other than the one the invite names, or the
    /// app's address is another membership's.
    case wrongNetwork
    /// A group invite's places are all taken, or it ended.
    case groupFull
    /// The node's logout to register again is stuck, which only a relaunch ends. The invite is
    /// kept for then.
    case stuck

    /// Reads the message `up()` fails with when the control server refuses the key:
    /// "authkey already used", "authkey expired" (Headscale), "invalid key: ..." (Tailscale).
    init(upError error: Error) {
        let message: String
        if case .internalError(let details) = error as? TailscaleError {
            message = details ?? ""
        } else {
            message = String(describing: error)
        }
        self.init(upMessage: message)
    }

    init(upMessage message: String) {
        let text = message.lowercased()
        if text.contains("expired") {
            self = .expired
        } else if text.contains("already used") || text.contains("used up") {
            self = .keyUsed
        } else if text.contains("invalid key") || text.contains("authkey") || text.contains("auth key") || text.contains("not valid") {
            self = .keyRefused
        } else {
            self = .network
        }
    }

    /// Kept for Try Again: nothing says the invite itself is bad.
    var isRetryable: Bool { self == .network || self == .lockedOut }
    /// Whether the invite waits to be joined again, rather than going with the failure.
    var keepsInvite: Bool { isRetryable || self == .stuck }

    /// As registering with a group link's key fails: the connector deletes the key once its
    /// last place is taken, so a refused, used or expired one means the group is full or ended.
    func registering(group: Bool) -> JoinError {
        group && [.keyRefused, .expired, .keyUsed].contains(self) ? .groupFull : self
    }

    /// As joining fails on a node that runs and that Tailnet Lock may keep out.
    func onNode(lockedOut: Bool) -> JoinError {
        self == .network && lockedOut ? .lockedOut : self
    }

    func title(owner: String, app: String) -> String {
        switch self {
        case .keyUsed: "This Invite Was Already Used"
        // A connector expires an invite's key once it's claimed, so "expired" also means used.
        case .expired: "This Invite No Longer Works"
        case .keyRefused, .notInvited: "This Invite Didn’t Work"
        case .usedOnAnotherDevice: "This Invite Was Used on Another Phone"
        case .someoneElses: "This Invite Is for Someone Else"
        case .network: "Can’t Reach \(owner)’s \(app)"
        case .lockedOut: "\(owner) Needs to Sign This \(ConnectionCopy.device)"
        case .stuck: "Can’t Finish Joining \(owner)’s \(app)"
        case .canceled: "Joining Canceled"
        case .ownApp: "\(app) Is Already Yours"
        case .wrongNetwork: "This Invite Leads Somewhere Else"
        case .groupFull: "This Group Link Is Full or Has Ended"
        }
    }

    func message(owner: String, app: String) -> String {
        switch self {
        case .keyUsed, .usedOnAnotherDevice: "Each invite works once. Ask \(owner) for a new one."
        case .expired: "Invites expire, and each works only once. Ask \(owner) for a new one."
        case .keyRefused: "It may have been used already, canceled or expired. Ask \(owner) for a new one."
        case .notInvited: "\(owner) may have canceled it. Ask \(owner) for a new one."
        case .someoneElses: "This \(ConnectionCopy.device) already joined \(owner)’s apps under another name. Ask \(owner) to invite that name instead."
        case .network: "Check that you’re online. \(owner)’s computer may also be asleep or offline. Try again in a moment, or let \(owner) know."
        case .lockedOut: ConnectionCopy.signThis(owner: owner)
        case .canceled: "Nothing was added to Ovenlight."
        case .ownApp: "This invite is for one of your own apps. Open it from your apps instead."
        case .wrongNetwork: "It didn’t lead to \(owner)’s \(app), so Ovenlight added nothing. Ask \(owner) for a new one."
        case .groupFull: "Ask \(owner) for an invite of your own."
        case .stuck: ConnectionCopy.stuck
        }
    }
}

/// Where accepting one invite is.
enum JoinPhase: Equatable {
    case joining
    case claiming
    case joined(UUID)
    case failed(JoinError)
    /// Someone in the owner's network already has the name typed for a group invite: the join
    /// waits for another.
    case nameTaken(String)

    /// Why a join stopped, in the join screen's title, for a line about it: the launcher's
    /// banner and Settings' Shared with You. Nil while it's under way or done.
    func stopReason(owner: String, app: String) -> String? {
        switch self {
        case .failed(let error): error.title(owner: owner, app: app)
        case .nameTaken: ConnectionCopy.nameTakenTitle
        case .joining, .claiming, .joined: nil
        }
    }

    /// The taken name while `typed` is still it, for the name field to say and Join to wait on.
    /// By the connector's own match (`GuestPerson.sameName`).
    func taken(by typed: String?) -> String? {
        guard case .nameTaken(let name) = self, let typed, GuestPerson.sameName(typed, name) else { return nil }
        return name
    }
}

/// The connector's answer to `POST /__ovenlight/claim`.
struct ClaimResponse: Decodable, Equatable {
    var app: String?
    var appName: String?
    var owner: String?
    /// Who the connector says this phone joined as.
    var name: String? = nil

    /// The names to save, cleaned like an invite's, with the invite's for any left out. An owner
    /// left out keeps the name the share has (`owner`): only a first join takes the link's.
    func names(for invite: InviteLink, owner kept: String? = nil) -> (owner: String, appName: String, app: String) {
        (InviteLink.label(owner) ?? kept ?? invite.owner, InviteLink.label(appName) ?? invite.name, InviteLink.label(app) ?? invite.app)
    }
}

enum Claim {
    enum Step: Equatable {
        case claimed(ClaimResponse)
        /// Not yet: the connector hasn't seen this device, or answered with a server error.
        case retry
        case failed(JoinError)
        /// The name sent for a group invite is someone else's.
        case nameTaken
    }

    static let path = "/__ovenlight/claim"

    /// How long a claim keeps trying, in all.
    static let budget: Duration = .seconds(25)

    /// One try's timeout: 8 s, or what's left of the budget, but never under 2 s.
    static func tryTimeout(left: Duration) -> Duration {
        max(min(left, .seconds(8)), .seconds(2))
    }

    /// The wait before the next try, doubling from half a second up to 4 s, and no longer
    /// than what's left of the budget. Nil once it's spent.
    static func wait(after attempt: Int, left: Duration) -> Duration? {
        guard left > .zero else { return nil }
        return min(.milliseconds(500) * (1 << min(attempt, 3)), left)
    }

    enum Landing: Equatable {
        case inNetwork
        /// The node couldn't say (it was just replaced, or didn't answer): try again later.
        case unknown
        /// In another network. `leave`: this join registered the node, so it logs out;
        /// a node that joined before keeps its login and the owner's other apps.
        case elsewhere(leave: Bool)
    }

    /// Where a guest node is, against the network the invite names.
    static func landing(of invite: InviteLink, suffix: String?, registeredNow: Bool) -> Landing {
        guard let suffix, !suffix.isEmpty else { return .unknown }
        return invite.isNetwork(suffix) ? .inNetwork : .elsewhere(leave: registeredNow)
    }

    /// Where a claim is posted, in turn until one answers: the invite's host. When the node's
    /// peers don't list it (see `GuestProbe.absentHosts`), as when the invite names someone
    /// other than the person this device joined as, the membership's other apps the peers
    /// list go first, online before offline, since the connector settles an invite through
    /// any app its guest reaches (docs/protocol.md). A node that just joined has no other apps.
    static func hosts(for invite: InviteLink, apps: [String], in status: TailnetStatus?) -> [String] {
        let others = Set(apps.map(Discovery.normalizedHost)).subtracting([invite.host])
        guard let status, GuestProbe.absentHosts(others.union([invite.host]), in: status)?.contains(invite.host) == true else {
            return [invite.host]
        }
        let listed = status.peers.filter { others.contains(Discovery.normalizedHost($0.dnsName)) }
        return (listed.filter(\.online) + listed.filter { !$0.online }).map { Discovery.normalizedHost($0.dnsName) } + [invite.host]
    }

    /// How long a claim through another app waits for the invite's host to join the peers,
    /// which it does once the connector's retag of this device reaches the network.
    static let hostWait: Duration = .seconds(30)

    /// Reads the node's status until `host` is among its peers, for up to `timeout`; whether
    /// it came.
    @discardableResult
    static func waitForHost(_ host: String, timeout: Duration = hostWait, every interval: Duration = .milliseconds(500),
                            status: () async -> TailnetStatus?) async -> Bool {
        var waited = Duration.zero
        while true {
            if await status()?.peers.contains(where: { Discovery.normalizedHost($0.dnsName) == host }) == true { return true }
            guard waited < timeout else { return false }
            try? await Task.sleep(for: interval)
            waited += interval
        }
    }

    /// `waited` tells the owner how long the person waited for the computer (`waited(since:)`).
    /// `name` is the one typed for a group invite: the connector names a new person by it.
    static func request(for invite: InviteLink, at host: String, waited: Int? = nil, name: String? = nil) -> URLRequest {
        var request = URLRequest(url: URL(string: "https://\(host)\(path)")!)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        var body: [String: Any] = ["key": invite.key]
        if let waited { body["waited"] = waited }
        if let name { body["name"] = name }
        request.httpBody = try? JSONSerialization.data(withJSONObject: body, options: .sortedKeys)
        return request
    }

    /// What this phone is called in the invite's network, as its last claim there answered or
    /// a look's whoami says now: what a group invite's name field starts with, and who "You
    /// joined as" names.
    static func knownName(for invite: InviteLink, in memberships: [Membership]) -> String? {
        memberships.first { $0.matches(invite) }.flatMap { $0.guestName.isEmpty ? nil : $0.guestName }
    }

    /// Whether the invite's owner has the name of someone whose apps this phone has (`shares`:
    /// each app's owner and membership), compared as the connector compares names, while no
    /// app of that name's comes from the invite's network. A link can say any name; the
    /// network is the owner's own.
    static func borrowsAName(_ invite: InviteLink, from shares: [(owner: String, membership: Membership)]) -> Bool {
        let namesakes = shares.filter { GuestPerson.sameName($0.owner, invite.owner) }
        return !namesakes.isEmpty && !namesakes.contains { $0.membership.matches(invite) }
    }

    /// The claims accepted before a group invite's in its membership that it waits for: it goes
    /// once they land, through the app this phone then holds, or once they end. A claim waiting
    /// for the computer is never dropped for a group link. Not one for an app already here, which
    /// the node holds already: such a claim can wait for its computer for days.
    static func ahead(_ inviteID: String, in membership: Membership?, apps: [WebApp]) -> [PendingClaim] {
        guard let membership, let index = membership.pendingClaims.firstIndex(where: { $0.invite.invite == inviteID }),
              index > 0, membership.pendingClaims[index].invite.isGroup else { return [] }
        return membership.pendingClaims.prefix(index).filter { claim in
            !apps.contains { !$0.isStarter && $0.membershipID == membership.id && Discovery.normalizedHost($0.host) == Discovery.normalizedHost(claim.invite.host) }
        }
    }

    static func waits(_ inviteID: String, in membership: Membership?, apps: [WebApp]) -> Bool {
        !ahead(inviteID, in: membership, apps: apps).isEmpty
    }

    /// Whether a group invite's claim registers the membership's node again, with the group's
    /// key, as its join starts: a node that joined but holds no app and waits on no other
    /// claim can't reach the group's app. One this invite registered keeps its login.
    static func registersAgain(_ inviteID: String, membership: Membership, apps: [WebApp]) -> Bool {
        guard membership.pendingClaims.count == 1, let claim = membership.pendingClaims.first, claim.invite.invite == inviteID else {
            return false
        }
        return claim.invite.isGroup && membership.joined && claim.registeredNode != true
            && !apps.contains { $0.membershipID == membership.id && !$0.isStarter }
    }

    /// The whole seconds since the claim first found its computer out of reach, up to 8 days,
    /// from a minute up.
    static func waited(since outOfReach: Date, now: Date = .now) -> Int? {
        let seconds = Int(min(max(now.timeIntervalSince(outOfReach), 0), 8 * 24 * 3600))
        return seconds >= 60 ? seconds : nil
    }

    /// Reads one answer. Only the connector's codes are final: `not_invited`,
    /// `used_elsewhere` (for a group invite, every place taken), `other_person`,
    /// `name_taken`, and a request it refuses (`bad_request`, `not_found`). Anything else,
    /// `unknown_caller` (its netmap doesn't have the new device yet), server errors and
    /// answers without a code among them, is worth another try.
    static func interpret(status: Int, header: String? = nil, body: Data, group: Bool = false) -> Step {
        if status == 200 {
            guard let response = try? JSONDecoder().decode(ClaimResponse.self, from: body.shallowJSON()) else { return .retry }
            return .claimed(response)
        }
        switch ConnectorError(header: header, body: body) {
        case .nameTaken: return .nameTaken
        case .usedElsewhere: return .failed(group ? .groupFull : .usedOnAnotherDevice)
        case .otherPerson: return .failed(.someoneElses)
        case .notInvited, .badRequest, .notFound: return .failed(.notInvited)
        default: return .retry
        }
    }
}

/// What happened to a guest's apps out of sight, said once: someone's apps stopped being
/// shared with this iPhone, or a join failed for good with its screen closed.
struct GuestNotice: Identifiable, Equatable {
    let id = UUID()
    var title: String
    var message: String

    static func accessEnded(owner: String, apps: [String]) -> GuestNotice {
        GuestNotice(title: ConnectionCopy.noLongerSharedTitle, message: ConnectionCopy.noLongerShared(apps: apps, owner: owner))
    }

    /// The owner's computer stopped publishing `apps`.
    static func unpublished(apps: [String]) -> GuestNotice {
        GuestNotice(title: ConnectionCopy.unpublishedTitle(apps: apps), message: ConnectionCopy.unpublished(apps: apps))
    }

    /// A move closed `app` on screen: `name` is the new person, as the moving whoami gives them.
    static func moved(owner: String, to name: String?, app: String) -> GuestNotice {
        GuestNotice(title: ConnectionCopy.movedTitle(to: name), message: ConnectionCopy.moved(app: app, owner: owner, to: name))
    }

    /// The join that brings its screen back to the name field, when there's one to bring back.
    var invite: InviteLink?

    /// Nil while the join's screen asks for another name.
    static func nameTaken(_ name: String, invite: InviteLink, screenShown: Bool) -> GuestNotice? {
        guard !screenShown else { return nil }
        return GuestNotice(title: ConnectionCopy.nameTakenTitle, message: ConnectionCopy.nameTaken(name), invite: invite)
    }

    /// Nil while the join's screen shows why.
    static func joinFailed(_ error: JoinError, invite: InviteLink, screenShown: Bool) -> GuestNotice? {
        guard !screenShown else { return nil }
        return GuestNotice(title: error.title(owner: invite.owner, app: invite.name), message: error.message(owner: invite.owner, app: invite.name))
    }
}

/// Guest memberships from invites: joining, claiming, resuming an interrupted join, and
/// taking apps away when their owner stops sharing them.
@MainActor
final class GuestManager: ObservableObject {
    static let shared = GuestManager()

    /// Set once at launch; the launcher's apps.
    weak var registry: AppRegistry?
    weak var router: Router?

    /// An invite's join: its ID within the network it joins, as a membership matches an
    /// invite (`Membership.matches`). The ID is the sender's to choose, so another network's
    /// link can carry it too.
    struct JoinKey: Hashable {
        let control: URL
        let network: String
        let invite: String

        init(_ invite: InviteLink) {
            (control, network, self.invite) = (invite.control, invite.networkDomain, invite.invite)
        }

        init(_ invite: String, in membership: Membership) {
            (control, network, self.invite) = (membership.controlURL, membership.networkDomain, invite)
        }
    }

    /// Invites being accepted this session.
    @Published private(set) var phases: [JoinKey: JoinPhase] = [:]
    @Published var notice: GuestNotice?
    /// Notices that came while another showed, in the order they came.
    private var waitingNotices: [GuestNotice] = []
    /// Invites whose join screen shows, which says itself why a join failed.
    var shownJoins: Set<JoinKey> = []
    /// Where starter copies come from: tests serve their own.
    var mailbox = Mailbox.shared

    private var inFlight: Set<JoinKey> = []
    /// Memberships whose leave is under way.
    private var leaving: Set<String> = []
    /// The last join queued for each membership; each waits for the one before.
    private var joins: [String: Task<Void, Never>] = [:]
    private var verifying: Set<UUID> = []
    private var nodes: NodeManager { .shared }
    private var store: MembershipStore { NodeManager.shared.memberships }
    private let log = Logger(subsystem: "com.snowyghost.ovenlight", category: "guests")

    private init() {
        NodeManager.shared.configureGuest = { [weak self] node in self?.wire(node) }
    }

    private func wire(_ node: MembershipNode) {
        let id = node.id
        node.guestHosts = { [weak self] in
            guard let self else { return [] }
            let apps = (registry?.apps ?? []).filter { $0.membershipID == id }.map(\.host)
            return apps + (store[id]?.pendingClaims.map(\.invite.host) ?? [])
        }
        // A node renamed in Tailscale leaves under its old name and stays under its app's tag.
        node.guestSlugs = { [weak self] in
            let apps = (self?.registry?.apps ?? []).filter { $0.membershipID == id }
            return Dictionary(apps.compactMap { app in app.slug.map { (Discovery.normalizedHost(app.host), $0) } }) { first, _ in first }
        }
        node.onNotInvited = { [weak self] hosts in
            guard let self, let membership = store[id], let apps = registry?.apps else { return }
            for app in GuestCleanup.revokedApps(in: membership, apps: apps, notInvited: hosts) {
                Task { await self.verifyAccess(to: app) }
            }
        }
        node.onAppNames = { [weak self] names in self?.registry?.takeSharedNames(names, in: id) }
        // Moving the phone to another person renames it there.
        node.onGuestName = { [weak self] name in
            guard let self, store[id]?.guestName != name else { return }
            store.update(id) { $0.guestName = name }
        }
        // As each whoami answers: whom each app's computer takes this phone for (`CopyStore.person(of:)`), whose copy a change brings.
        // A change that closes the copy on screen says so, with the name the same answer gives.
        node.onPersonID = { [weak self] host, person, name in
            guard let self else { return }
            var closed: WebApp?
            for app in registry?.apps ?? [] where app.membershipID == id && Discovery.normalizedHost(app.host) == host {
                if CopyStore.shared.see(person, for: app.dataStoreID), nodes.dropCopy(of: app) { closed = app }
            }
            guard let closed else { return }
            let notice = GuestNotice.moved(owner: closed.sharedBy ?? "Its owner", to: name, app: closed.name)
            show(notice)
        }
        // The connector can't say "not invited" through a path that's gone: the owner
        // stopped sharing an app with a guest who keeps another (see `GuestProbe.absentHosts`).
        node.onPeersGone = { [weak self] hosts in
            guard let self, let membership = store[id], let apps = registry?.apps else { return }
            let gone = GuestCleanup.revokedApps(in: membership, apps: apps, notInvited: hosts)
            guard !gone.isEmpty else { return }
            log.notice("\(id, privacy: .private(mask: .hash)): \(hosts.sorted().joined(separator: ", "), privacy: .private(mask: .hash)) left the peers")
            accessEnded(for: gone)
        }
        node.onLoginLost = { [weak self, weak node] in
            // The owner removed this iPhone: only once it had joined, since a first join
            // passes through NeedsLogin briefly. The node asks only after it held a moment.
            guard let self, let membership = store[id], membership.joined else { return }
            log.notice("\(id, privacy: .private(mask: .hash)): the owner removed this device")
            let apps = (registry?.apps ?? []).filter { $0.membershipID == id }
            // An invite accepted since, as the owner's next one after the removal, waits: the
            // node signs in again with its key (`Membership.joinKey`), and only the apps go.
            if !membership.pendingClaims.isEmpty {
                store.update(id) { $0.joined = false }
                Task { [weak node] in
                    await self.accessEnded(for: apps, deviceRemoved: true)?.value
                    PushRegistration.shared.settle(through: id)
                    await node?.logOutAndForget()
                    await node?.start()
                }
                return
            }
            // As Leave withdraws them: opened again, each asks to join, not to Try Again.
            Task {
                await self.accessEnded(for: apps)?.value
                // Its connectors forgot this iPhone with the device: nothing owed through it
                // can go, or needs to, so the node logs out now.
                PushRegistration.shared.settle(through: id)
                await self.nodes.removeGuest(id)
            }
        }
    }

    /// Whether the app's host has an invite still being claimed in its membership, as the
    /// app added from a starter copy has.
    func isClaiming(_ app: WebApp) -> Bool {
        guard let id = app.membershipID, let membership = store[id] else { return false }
        return membership.pendingClaims.contains { Discovery.normalizedHost($0.invite.host) == Discovery.normalizedHost(app.host) }
    }

    func phase(for invite: InviteLink) -> JoinPhase? { phases[JoinKey(invite)] }

    /// The key of the join of `inviteID` in `membershipID`, while that membership is saved.
    private func key(_ inviteID: String, in membershipID: String) -> JoinKey? {
        store[membershipID].map { JoinKey(inviteID, in: $0) }
    }

    private func setPhase(_ phase: JoinPhase?, of inviteID: String, in membershipID: String) {
        if let key = key(inviteID, in: membershipID) { phases[key] = phase }
    }

    /// Whether this phone registered with the invite's key, which may then not work again.
    func registered(with invite: InviteLink) -> Bool {
        store.memberships.contains { $0.matches(invite) && $0.pendingClaims.contains { $0.invite.invite == invite.invite && $0.registeredNode == true } }
    }

    /// The app added from the invite's starter copy, while its claim waits.
    func starterApp(for invite: InviteLink) -> WebApp? {
        guard let id = membershipID(for: invite) else { return nil }
        return registry?.apps.first { $0.starterInvite == invite.invite && $0.membershipID == id }
    }

    /// A look found these hosts answering: the claims waiting on them go on.
    func resumeClaims(in membershipID: String, answered: Set<String>) {
        guard let membership = store[membershipID] else { return }
        for claim in membership.pendingClaims where answered.contains(Discovery.normalizedHost(claim.invite.host)) {
            resume(claim.invite.invite, in: membershipID)
        }
    }

    /// Whether it started the join again.
    @discardableResult
    private func resume(_ inviteID: String, in membershipID: String) -> Bool {
        guard let key = key(inviteID, in: membershipID), !inFlight.contains(key) else { return false }
        if case .failed(let error) = phases[key], !error.isRetryable { return false }
        // A taken name is sent again only once another is typed (`rename`), and says so again
        // after a relaunch.
        if let claim = store[membershipID]?.pendingClaims.first(where: { $0.invite.invite == inviteID }), claim.nameTaken == true {
            phases[key] = .nameTaken(claim.name ?? "")
            return false
        }
        Task { await run(inviteID, in: membershipID) }
        return true
    }

    // MARK: Joining

    enum Preflight: Equatable {
        case ready
        case alreadyAdded(WebApp)
        /// Not joined: one of this iPhone's own apps, or an address another owner's app has.
        case refused(JoinError)
    }

    /// What accepting this invite would do, for the confirmation sheet.
    func preflight(_ invite: InviteLink) -> Preflight {
        if nodes.ownerEnabled, invite.isNetwork(nodes.owner.magicDNSSuffixSeen) {
            return .refused(.ownApp)
        }
        if registry?.isShared(invite.host, outside: membership(for: invite)?.id) == true { return .refused(.wrongNetwork) }
        if let app = registry?.apps.first(where: { app in
            guard let id = app.membershipID, let membership = store[id] else { return false }
            return membership.matches(invite) && Discovery.normalizedHost(app.host) == invite.host
        }) {
            return .alreadyAdded(app)
        }
        return .ready
    }

    /// The memberships Ovenlight shows: each with an app or an invite waiting. One kept only
    /// to tell its computers to forget this iPhone (see `collectOrphans`) shows nowhere.
    var shownMemberships: [Membership] {
        let orphans = Set(GuestCleanup.orphans(store.memberships, apps: registry?.apps ?? []))
        return store.memberships.filter { !orphans.contains($0.id) }
    }

    func knownName(for invite: InviteLink) -> String? { Claim.knownName(for: invite, in: store.memberships.filter { !isLeaving($0) }) }

    /// Whether the invite borrows the name of an owner whose apps this phone has, from another
    /// network (see `Claim.borrowsAName`).
    func borrowsAName(_ invite: InviteLink) -> Bool {
        let shares = (registry?.apps ?? []).compactMap { app -> (owner: String, membership: Membership)? in
            guard !app.isStarter, let id = app.membershipID, let membership = store[id], !isLeaving(membership) else { return nil }
            return (app.sharedBy ?? membership.ownerName, membership)
        }
        return Claim.borrowsAName(invite, from: shares)
    }

    /// The membership an invite to its network joins through, unless that one is leaving.
    private func membership(for invite: InviteLink) -> Membership? {
        store.memberships.first { $0.matches(invite) && !isLeaving($0) }
    }

    /// A membership being left, or kept only to send a removal it owes (see `collectOrphans`):
    /// a new invite to its network makes a new one, and it finishes the removal from its own node.
    private func isLeaving(_ membership: Membership) -> Bool {
        leaving.contains(membership.id)
            || membership.pendingClaims.isEmpty && !(registry?.apps ?? []).contains { $0.membershipID == membership.id }
            && PushRegistration.shared.owes(through: membership.id)
    }

    /// The membership whose claim waits on this invite.
    func membershipID(for invite: InviteLink) -> String? {
        store.memberships.first { $0.matches(invite) && $0.pendingClaims.contains { $0.invite.invite == invite.invite } }?.id
    }

    /// Joins the owner's network with the invite's key (or reuses the node already there
    /// for this owner), claims the invite at the app's connector, and adds the app. `name` is
    /// the one typed for a group invite, kept with the claim until it lands.
    func accept(_ invite: InviteLink, name: String? = nil) async {
        switch preflight(invite) {
        case .refused(let error):
            phases[JoinKey(invite)] = .failed(error)
            return
        case .alreadyAdded, .ready:
            // Claimed again even for an app already here: after the owner removed it, a
            // new invite must reach the connector (an old link just fails quietly).
            break
        }
        // An existing membership keeps its names until this invite's claim succeeds.
        var membership = self.membership(for: invite) ?? Membership(invite: invite)
        membership.trial = membership.trial || invite.isTrial
        if !membership.pendingClaims.contains(where: { $0.invite.invite == invite.invite }) {
            membership.pendingClaims.append(PendingClaim(invite: invite, name: name))
        }
        store.upsert(membership)
        await start(invite.invite, in: membership.id)
    }

    /// Runs the join, or, for a group invite's claim waiting for those before it, starts
    /// those: it follows them (see `run`), and one waiting for another name follows its rename.
    private func start(_ inviteID: String, in membershipID: String) async {
        let ahead = Claim.ahead(inviteID, in: store[membershipID], apps: registry?.apps ?? [])
        if !ahead.isEmpty {
            setPhase(.joining, of: inviteID, in: membershipID)
            let started = ahead.filter { resume($0.invite.invite, in: membershipID) }
            let waiting = ahead.contains { $0.nameTaken == true || key($0.invite.invite, in: membershipID).map(inFlight.contains) == true }
            if !started.isEmpty || waiting { return }
        }
        await run(inviteID, in: membershipID)
    }

    /// Sends a group invite's claim again with another name, after the one typed was taken.
    func rename(_ invite: InviteLink, to name: String) async {
        guard let id = membershipID(for: invite) else { return }
        store.update(id) { membership in
            if let index = membership.pendingClaims.firstIndex(where: { $0.invite.invite == invite.invite }) {
                membership.pendingClaims[index].name = name
                membership.pendingClaims[index].nameTaken = nil
            }
        }
        phases[JoinKey(invite)] = nil
        await run(invite.invite, in: id)
    }

    /// Try Again after a network failure.
    func retry(_ invite: InviteLink) async {
        guard let id = membershipID(for: invite) else { return }
        await start(invite.invite, in: id)
    }

    /// The seconds a claim for `inviteID` says it waited: since it first found its computer out
    /// of reach (`PendingClaim.outOfReach`), by the date, however many tries and launches came
    /// between. None for a claim held up only by the phone's own network, which a starter copy
    /// wouldn't have shortened.
    func claimWaited(_ inviteID: String, in membershipID: String) -> Int? {
        guard let since = store[membershipID]?.pendingClaims.first(where: { $0.invite.invite == inviteID })?.outOfReach else { return nil }
        return Claim.waited(since: since, now: now())
    }

    /// The wall clock a claim's wait is read on.
    private func now() -> Date {
        #if DEBUG
        if let pretendedNow { return pretendedNow() }
        #endif
        return .now
    }

    #if DEBUG
    /// For tests: the wall clock `now` reads, nil for the real one.
    func pretend(now: (() -> Date)?) { pretendedNow = now }
    private var pretendedNow: (() -> Date)?
    #endif

    /// Withdraws from an invite that hasn't finished. A membership left with nothing leaves;
    /// one that keeps another invite stops a node registering with this one's key (the
    /// next start registers with the next invite's).
    func cancel(_ invite: InviteLink) async {
        phases[JoinKey(invite)] = nil
        guard let id = membershipID(for: invite) else { return }
        await cancel(invite.invite, in: id)
    }

    private func cancel(_ inviteID: String, in id: String) async {
        guard let membership = store[id] else { return }
        phases[JoinKey(inviteID, in: membership)] = nil
        let starter = registry?.apps.first { $0.starterInvite == inviteID && $0.membershipID == id }
        store.update(id) { $0.pendingClaims.removeAll { $0.invite.invite == inviteID } }
        if let starter { await registry?.remove([starter.id]) }
        await collectOrphans()
        if store[id] != nil, GuestCleanup.isRegistering(membership, with: inviteID) { await nodes.guestNode(id)?.stop() }
        // A group claim that waited for this one goes on.
        if membership.pendingClaims.first?.invite.invite == inviteID, let next = membership.pendingClaims.dropFirst().first,
           Claim.waits(next.invite.invite, in: membership, apps: registry?.apps ?? []), store[id] != nil {
            resume(next.invite.invite, in: id)
        }
    }

    /// Removes an app from the launcher. A starter withdraws its invite with it, so its claim
    /// can't open it again: like any app someone shared, it takes a new invite to come back.
    func remove(_ app: WebApp) async {
        if let invite = app.starterInvite, let id = app.membershipID { await cancel(invite, in: id) }
        await registry?.remove([app.id])
    }

    /// Finishes joins interrupted by a relaunch or a lost connection.
    func resumePending() async {
        // A starter copy past its invite's expiry stops opening, once it's off screen.
        for app in registry?.apps ?? [] {
            guard let expires = app.starterExpires, expires < .now, KeepWarmSession.showing[app.dataStoreID] == nil else { continue }
            await KeepWarmSession.stopFetching(app.dataStoreID)
            CopyStore.shared.remove(app.dataStoreID)
        }
        for membership in store.memberships {
            for claim in membership.pendingClaims { resume(claim.invite.invite, in: membership.id) }
        }
    }

    private func run(_ inviteID: String, in membershipID: String) async {
        guard let key = key(inviteID, in: membershipID), !inFlight.contains(key) else { return }
        inFlight.insert(key)
        defer { inFlight.remove(key) }
        // One invite at a time per membership: a node that hasn't joined registers with
        // one key, and the next invite needs the node started over with its own.
        phases[key] = .joining
        await inOrder(in: membershipID) { await self.join(inviteID, in: membershipID, key: key) }
        // The group claims that waited for this one go on, or say why they still wait.
        guard let membership = store[membershipID], !Claim.waits(inviteID, in: membership, apps: registry?.apps ?? []) else { return }
        for claim in membership.pendingClaims where claim.invite.isGroup && claim.invite.invite != inviteID {
            resume(claim.invite.invite, in: membershipID)
        }
    }

    private func inOrder(in membershipID: String, _ work: @escaping @MainActor () async -> Void) async {
        let previous = joins[membershipID]
        let task = Task { @MainActor in
            await previous?.value
            await work()
        }
        joins[membershipID] = task
        await task.value
        if joins[membershipID] == task { joins[membershipID] = nil }
    }

    /// Every phase it writes goes to `key`, the join's from its start: looked up again, a key
    /// would be gone with a membership deleted meanwhile, and the last write, which clears what
    /// an earlier one said, would be lost.
    private func join(_ inviteID: String, in membershipID: String, key: JoinKey) async {
        let ahead = Claim.ahead(inviteID, in: store[membershipID], apps: registry?.apps ?? [])
        if !ahead.isEmpty, let node = nodes.guestNode(membershipID) {
            // One ahead that ended name-taken carries this one on after its rename (see `start`).
            if ahead.contains(where: { $0.nameTaken == true }) { return }
            log.notice("invite \(inviteID, privacy: .private(mask: .hash)) waits for the claims before it")
            return await fail(inviteID, in: membershipID, key: key, .network, node: node)
        }
        if let membership = store[membershipID], Claim.registersAgain(inviteID, membership: membership, apps: registry?.apps ?? []) {
            // Registered again with the group's key, its node is a new device.
            log.notice("\(membershipID, privacy: .private(mask: .hash)): no app and no other claim, registering again for group invite \(inviteID, privacy: .private(mask: .hash))")
            if let node = nodes.guestNode(membershipID), !(await node.logOutAndForget(untilStuck: true)) {
                return await fail(inviteID, in: membershipID, key: key, .stuck, node: node)
            }
            store.update(membershipID) { $0.joined = false }
        }
        guard let invite = pendingInvite(inviteID, in: membershipID), let node = nodes.guestNode(membershipID) else {
            phases[key] = nil
            return
        }
        // Nothing to wait for with no network: the invite is kept for Try Again, and the next
        // return to Ovenlight joins.
        guard NetworkPath.shared.isSatisfied else { return await fail(inviteID, in: membershipID, key: key, .network, node: node) }
        // Put this invite's key first, and restart a node started with another.
        if store[membershipID]?.joined == false, store[membershipID]?.pendingClaims.first?.invite.invite != inviteID {
            store.update(membershipID) { membership in
                if let i = membership.pendingClaims.firstIndex(where: { $0.invite.invite == inviteID }) {
                    membership.pendingClaims.insert(membership.pendingClaims.remove(at: i), at: 0)
                }
            }
            await node.stop() // after any start under way, which then closes its node
        }

        log.notice("joining \(invite.host, privacy: .private(mask: .hash)) (invite \(inviteID, privacy: .private(mask: .hash)), membership \(membershipID, privacy: .private(mask: .hash)))")
        let wasJoined = store[membershipID]?.joined == true
        var up: Result<Void, JoinError> = .failure(.canceled)
        // A foreground can replace a node whose listener iOS reclaimed, which ends this
        // wait; keep waiting on the new node while the invite is still wanted.
        for _ in 0..<5 {
            if !node.isRunning { await node.start(within: .seconds(45)) } // a slow start isn't a failed join
            if store[membershipID]?.joined == true {
                up = await waitForRunning(node, timeout: .seconds(30))
            } else {
                up = await node.waitUntilUp(timeout: .seconds(45))
            }
            guard case .failure(.canceled) = up, pendingInvite(inviteID, in: membershipID) != nil else { break }
            try? await Task.sleep(for: .milliseconds(500))
        }
        guard pendingInvite(inviteID, in: membershipID) != nil else {
            phases[key] = nil // canceled by the person
            return
        }
        if case .failure(let error) = up {
            return await fail(inviteID, in: membershipID, key: key, error.registering(group: invite.isGroup), node: node)
        }
        // The key must have put the node in the network the invite names; a link that
        // pairs someone's app with another network's key would otherwise claim there.
        let status = await node.currentStatus()
        let suffix = status?.tailnet?.magicDNSSuffix
        switch Claim.landing(of: invite, suffix: suffix, registeredNow: !wasJoined) {
        case .inNetwork:
            break
        case .unknown:
            return await fail(inviteID, in: membershipID, key: key, .network, node: node)
        case .elsewhere(let leave):
            log.error("invite \(inviteID, privacy: .private(mask: .hash)) names \(invite.networkDomain, privacy: .private(mask: .hash)) but the node is in \(suffix ?? "", privacy: .private(mask: .hash))")
            if leave { await node.logOutAndForget() }
            return await fail(inviteID, in: membershipID, key: key, .wrongNetwork, node: node)
        }
        // Only a node that started with no saved login registered with this invite's key: one
        // that logged in with another invite's and never joined reuses that login.
        let registered = node.registeredWith == invite.key
        store.update(membershipID) { membership in
            membership.joined = true
            if registered, let index = membership.pendingClaims.firstIndex(where: { $0.invite.invite == inviteID }) {
                membership.pendingClaims[index].registeredNode = true
            }
        }

        let apps = (registry?.apps ?? []).filter { $0.membershipID == membershipID }.map(\.host)
        let hosts = Claim.hosts(for: invite, apps: apps, in: status)
        if hosts.first != invite.host {
            log.notice("\(invite.host, privacy: .private(mask: .hash)) isn't among the peers, claiming through \(hosts.dropLast().joined(separator: ", "), privacy: .private(mask: .hash))")
        }
        // One stopped while the status was read never shows Claiming.
        guard pendingInvite(inviteID, in: membershipID) != nil else {
            phases[key] = nil
            return
        }
        phases[key] = .claiming
        // A computer listed offline won't answer the claim soon: its starter copy, if it
        // left one, opens meanwhile.
        if node.isListedOffline(invite.host) { await openStarter(inviteID, in: membershipID, status: status) }
        let pending = store[membershipID]?.pendingClaims.first { $0.invite.invite == inviteID }
        let outcome = await claim(invite, at: hosts, through: node, waited: claimWaited(inviteID, in: membershipID), name: pending?.name)
        // After a claim through another app, the app can open once its host joins the peers.
        if case .claimed = outcome, hosts.first != invite.host {
            await Claim.waitForHost(invite.host) { await node.currentStatus() }
        }
        guard pendingInvite(inviteID, in: membershipID) != nil else {
            phases[key] = nil // canceled while claiming; nothing is added
            return
        }
        switch outcome {
        case .claimed(let response):
            await claimed(inviteID, in: membershipID, response, node: node)
        case .failed(let error):
            await fail(inviteID, in: membershipID, key: key, error, node: node)
        case .nameTaken:
            let taken = pending?.name ?? ""
            log.notice("invite \(inviteID, privacy: .private(mask: .hash)): the name is taken")
            store.update(membershipID) { membership in
                if let index = membership.pendingClaims.firstIndex(where: { $0.invite.invite == inviteID }) {
                    membership.pendingClaims[index].nameTaken = true
                }
            }
            phases[key] = .nameTaken(taken)
            if let notice = GuestNotice.nameTaken(taken, invite: invite, screenShown: shownJoins.contains(JoinKey(invite))) {
                show(notice)
            }
        case .retry:
            await openStarter(inviteID, in: membershipID, status: await node.currentStatus())
            await fail(inviteID, in: membershipID, key: key, .network, node: node)
        }
    }

    /// The connector took the claim: its app is added, and the claim goes once the app is saved.
    /// Until then it stays for Try Again, which the connector takes again from this device. An
    /// app already here, not a starter, gets a fresh push key before the claim goes, so a stop
    /// before its key was made anew leaves the claim to make it (`renewKey`).
    func claimed(_ inviteID: String, in membershipID: String, _ response: ClaimResponse, node: MembershipNode) async {
        guard let invite = pendingInvite(inviteID, in: membershipID), let key = key(inviteID, in: membershipID) else { return }
        guard let registry, !registry.isShared(invite.host, outside: membershipID) else {
            return await fail(inviteID, in: membershipID, key: key, .wrongNetwork, node: node)
        }
        // A link's names are its sender's words: an answer with no owner renames no share already here.
        let shared = registry.apps.first { !$0.isStarter && $0.membershipID == membershipID }?.sharedBy
        let (owner, appName, slug) = response.names(for: invite, owner: shared)
        let host = Discovery.normalizedHost(invite.host)
        let here = registry.apps.contains { !$0.isStarter && $0.membershipID == membershipID && Discovery.normalizedHost($0.host) == host }
        // A starter app for the host, whichever invite opened it, is the one returned.
        guard let app = registry.addShared(name: appName, host: invite.host, slug: slug, membershipID: membershipID, sharedBy: owner) else {
            return await fail(inviteID, in: membershipID, key: key, .network, node: node)
        }
        if here { await renewKey(of: app, among: registry.apps) }
        store.update(membershipID) {
            $0.pendingClaims.removeAll { $0.invite.invite == inviteID }
            $0.ownerName = owner
            if let name = InviteLink.label(response.name) { $0.guestName = name }
        }
        log.notice("claimed \(invite.host, privacy: .private(mask: .hash))")
        phases[key] = .joined(app.id)
        await node.rediscover()
    }

    /// Makes the push key of `app`'s host anew (`PushRegistration.renewKey`) once the copies of
    /// every app at the host are gone, since the key is the host's (`KeepWarmSession.wipe`).
    private func renewKey(of app: WebApp, among apps: [WebApp]) async {
        let host = Discovery.normalizedHost(app.host)
        let sharing = apps.filter { !$0.isStarter && Discovery.normalizedHost($0.host) == host }
        await PushRegistration.shared.renewKey(of: app) { rekey in
            await KeepWarmSession.wipe(sharing, in: mailbox, close: { _ = closePages(of: $0) }, makeSession: nodes.copySession(for:), rekey: rekey)
        }
    }

    /// Adds the app from the invite's starter copy, when its connector left one in the
    /// mailbox and the link's signing key signed it, so it opens while the claim waits for
    /// the computer. Not for an app already here, which keeps its own storage.
    /// Only for a host the node's `status` lists among its peers, online or offline. Whoever
    /// relays a link can swap its host for a made-up one under the owner's suffix and sign a
    /// starter for it, but a guest's tag reaches only the owner's app nodes, so a listed host is
    /// the real one. A guest who already has another of the owner's apps gets no starter for a
    /// new one until the retag lists its host, so none while the computer is off.
    /// Called where the claim finds its computer out of reach, it first notes the first such
    /// moment, with a network, whether or not a starter opens: the claim's wait counts from it
    /// (`claimWaited`).
    func openStarter(_ inviteID: String, in membershipID: String, status: TailnetStatus?) async {
        if NetworkPath.shared.isSatisfied,
           store[membershipID]?.pendingClaims.contains(where: { $0.invite.invite == inviteID && $0.outOfReach == nil }) == true {
            let at = now()
            store.update(membershipID) { membership in
                if let index = membership.pendingClaims.firstIndex(where: { $0.invite.invite == inviteID }) {
                    membership.pendingClaims[index].outOfReach = at
                }
            }
        }
        guard let claim = store[membershipID]?.pendingClaims.first(where: { $0.invite.invite == inviteID }),
              status?.peers.contains(where: { Discovery.normalizedHost($0.dnsName) == claim.invite.host }) == true,
              claim.invite.sign != nil, NetworkPath.shared.isSatisfied,
              registry?.apps.contains(where: { $0.membershipID == membershipID && Discovery.normalizedHost($0.host) == claim.invite.host }) == false
        else { return }
        guard let starter = await mailbox.openStarter(for: claim) else { return }
        // The claim may have landed or been withdrawn meanwhile.
        guard pendingInvite(inviteID, in: membershipID) != nil else { return mailbox.store.remove(starter.storeID) }
        log.notice("\(claim.invite.host, privacy: .private(mask: .hash)): opening its starter copy while the claim waits")
        // The membership's owner name stays until a claim gives one, and the claim's names
        // replace the link's on this app.
        let invite = claim.invite
        if registry?.addShared(name: invite.name, host: invite.host, slug: invite.app, membershipID: membershipID,
                               sharedBy: store[membershipID]?.ownerName ?? invite.owner, dataStoreID: starter.storeID,
                               starterExpires: starter.expires, starterInvite: inviteID) == nil {
            mailbox.store.remove(starter.storeID)
        }
    }

    private func fail(_ inviteID: String, in membershipID: String, key: JoinKey, _ error: JoinError, node: MembershipNode) async {
        // Offline, being online is the first thing to fix.
        let error = NetworkPath.shared.isSatisfied ? error.onNode(lockedOut: node.isLockedOut) : error
        log.notice("invite \(inviteID, privacy: .private(mask: .hash)) failed: \(String(describing: error), privacy: .public)")
        // An invite for an app already here that couldn't be claimed again (an old link)
        // still leaves the app; say so rather than fail.
        let invite = pendingInvite(inviteID, in: membershipID)
        let host = invite.map { Discovery.normalizedHost($0.host) }
        // The app this invite's starter copy added isn't one already here: a final failure takes it.
        let starter = registry?.apps.first { $0.starterInvite == inviteID && $0.membershipID == membershipID }
        let existing = error == .wrongNetwork ? nil : registry?.apps.first {
            !$0.isStarter && $0.membershipID == membershipID && Discovery.normalizedHost($0.host) == host
        }
        // One stopped meanwhile says nothing.
        phases[key] = invite == nil ? nil : existing.map { .joined($0.id) } ?? .failed(error)
        // A node that never joined shouldn't sit on a refused or unused key; the next
        // start registers with the next invite's key.
        if store[membershipID]?.joined == false { await node.stop() }
        if error.keepsInvite { return }
        store.update(membershipID) { $0.pendingClaims.removeAll { $0.invite.invite == inviteID } }
        if let starter { await registry?.remove([starter.id]) }
        // Its row in the launcher goes with it, so with its screen closed, a notice says why.
        if existing == nil, let invite, let notice = GuestNotice.joinFailed(error, invite: invite, screenShown: shownJoins.contains(JoinKey(invite))) {
            show(notice)
        }
        await collectOrphans()
    }

    private func pendingInvite(_ inviteID: String, in membershipID: String) -> InviteLink? {
        store[membershipID]?.pendingClaims.first { $0.invite.invite == inviteID }?.invite
    }

    /// For a node that already joined: wait until it runs again.
    private func waitForRunning(_ node: MembershipNode, timeout: Duration) async -> Result<Void, JoinError> {
        var waited = Duration.zero
        while waited < timeout {
            if node.status?.backendState == "Running" { return .success(()) }
            try? await Task.sleep(for: .milliseconds(500))
            waited += .milliseconds(500)
        }
        return .failure(.network)
    }

    /// Posts the invite's key to the app's connector, at each of `hosts` in turn until one
    /// answers (see `Claim.hosts`). Right after joining, the connector may not know the device
    /// yet, so connection failures and "Unknown caller" retry for up to `Claim.budget` in all
    /// (docs/protocol.md), each try with a new session from the node, which may have been
    /// replaced meanwhile. The budget is kept on a clock that stops while the phone sleeps,
    /// and a try always follows a wait, so a suspension by itself doesn't fail the claim.
    private func claim(_ invite: InviteLink, at hosts: [String], through node: MembershipNode, waited: Int?, name: String?) async -> Claim.Step {
        let clock = SuspendingClock()
        let deadline = clock.now.advanced(by: Claim.budget)
        var attempt = 0
        while true {
            for host in hosts {
                let timeout = Claim.tryTimeout(left: clock.now.duration(to: deadline)) / .seconds(1)
                guard let session = node.makeSession(timeout: timeout, resource: timeout) else { break }
                defer { session.invalidateAndCancel() }
                guard let (data, response) = try? await session.cappedData(for: Claim.request(for: invite, at: host, waited: waited, name: name)),
                      let http = response as? HTTPURLResponse else { continue }
                let step = Claim.interpret(status: http.statusCode, header: http.value(forHTTPHeaderField: ConnectorError.header), body: data,
                                           group: invite.isGroup)
                if step != .retry { return step }
                log.info("claim answered \(http.statusCode), trying again")
                break
            }
            guard let wait = Claim.wait(after: attempt, left: clock.now.duration(to: deadline)) else { return .retry }
            try? await Task.sleep(for: wait, clock: clock)
            attempt += 1
        }
    }

    /// Shows `notice` once nothing covers the launcher, after any notice already showing, so
    /// two shares ending together are each said.
    private func show(_ notice: GuestNotice) {
        router?.afterClear { [self] in
            if self.notice == nil { self.notice = notice } else { waitingNotices.append(notice) }
        }
    }

    /// Once the notice showing was answered, the next one waiting.
    func showWaitingNotice() {
        guard notice == nil, !waitingNotices.isEmpty else { return }
        show(waitingNotices.removeFirst())
    }

    // MARK: Access ending

    /// Checks with the app's connector, and takes the app away if it answers "not invited".
    func verifyAccess(to app: WebApp) async {
        guard app.isShared, !verifying.contains(app.id), let node = nodes.node(for: app) else { return }
        verifying.insert(app.id)
        defer { verifying.remove(app.id) }
        if await node.canReach(app) == .notInvited { accessEnded(for: [app]) }
    }

    /// Takes apps away whose owner stopped sharing them: closes them, wipes their data,
    /// and says so once. The task that removes them, when there are any to remove.
    /// `deviceRemoved`, as a lost login with an invite waiting: an app a waiting invite names
    /// goes too, without a word, since its data is the removed device's and the claim adds it
    /// afresh. Only a waiting invite's starter copy stays.
    @discardableResult
    func accessEnded(for apps: [WebApp], deviceRemoved: Bool = false) -> Task<Void, Never>? {
        // Until its claim lands, an invite's computer says this iPhone isn't invited: the
        // claim goes on instead.
        for app in apps where isClaiming(app) {
            guard let id = app.membershipID, let claim = store[id]?.pendingClaims.first(where: {
                Discovery.normalizedHost($0.invite.host) == Discovery.normalizedHost(app.host)
            }) else { continue }
            resume(claim.invite.invite, in: id)
        }
        let apps = apps.filter { app in
            (deviceRemoved ? !isWaitingStarter(app) : !isClaiming(app)) && registry?.apps.contains { $0.id == app.id } == true
        }
        guard !apps.isEmpty else { return nil }
        log.notice("access ended for \(apps.map(\.host).joined(separator: ", "), privacy: .private(mask: .hash))")
        closePages(of: apps)
        let told = apps.filter { !isClaiming($0) }
        let notice = told.first.map { GuestNotice.accessEnded(owner: $0.sharedBy ?? "Its owner", apps: told.map(\.name)) }
        return Task {
            await registry?.remove(apps.map(\.id))
            await collectOrphans()
            // An alert can't present over the app's cover or a sheet.
            if let notice { show(notice) }
        }
    }

    /// The owner's computers stopped publishing `hosts` (`OwnerSharing.unpublished`): the apps
    /// discovery found there close and go with everything they stored, as a guest's do when
    /// sharing ends, and the person is told once. They aren't dismissed, so publishing one again
    /// brings it back. A shared app, or one added by its address (`WebApp.addedByAddress`), stays.
    @discardableResult
    func unpublished(_ hosts: Set<String>) -> Task<Void, Never>? {
        let gone = Set(hosts.map(Discovery.normalizedHost))
        let apps = (registry?.apps ?? []).filter { !$0.isShared && $0.discovered && !$0.addedByAddress && gone.contains(Discovery.normalizedHost($0.host)) }
        guard !apps.isEmpty else { return nil }
        log.notice("unpublished: \(apps.map(\.host).joined(separator: ", "), privacy: .private(mask: .hash))")
        closePages(of: apps)
        let notice = GuestNotice.unpublished(apps: apps.map(\.name))
        return Task {
            await registry?.remove(apps.map(\.id), dismissing: false)
            show(notice)
        }
    }

    /// An app added from the starter copy of an invite still waiting in its membership.
    private func isWaitingStarter(_ app: WebApp) -> Bool {
        guard let invite = app.starterInvite, let id = app.membershipID else { return false }
        return store[id]?.pendingClaims.contains { $0.invite.invite == invite } == true
    }

    /// Closes the apps' pages, one on screen first: as access to them ends, and as a move
    /// makes the copy one shows another person's (`KeepWarmSession.dropCopy`). Whether one was on screen.
    @discardableResult
    func closePages(of apps: [WebApp]) -> Bool {
        let onScreen = router?.openApp.map { open in apps.contains { $0.id == open.id } } ?? false
        if onScreen { router?.closeForGood() }
        for app in apps { WebViewPool.shared.discard(app.id) }
        return onScreen
    }

    /// Leaves someone's network on purpose: removes their apps and data, and logs out once
    /// their computers have been told to forget this iPhone (see `collectOrphans`). Its
    /// invites still waiting are withdrawn, as Cancel withdraws one.
    func leave(_ membershipID: String) async {
        // Leaving at once, so the same invite accepted before its node is gone makes a membership of its own.
        leaving.insert(membershipID)
        defer { leaving.remove(membershipID) }
        for claim in store[membershipID]?.pendingClaims ?? [] { phases[JoinKey(claim.invite)] = nil }
        store.update(membershipID) { $0.pendingClaims = [] }
        if let registry { await registry.remove(registry.apps.filter { $0.membershipID == membershipID }.map(\.id)) }
        if !PushRegistration.shared.owes(through: membershipID) { await nodes.removeGuest(membershipID) }
        await collectOrphans()
    }

    /// Memberships left with no app and no invite waiting log out and delete their state. One
    /// that still owes a computer a removal (`PushRegistration.retryPending`) stays until it's
    /// delivered or given up on, and meanwhile holds nothing and shows nowhere. Logged out at
    /// once, it could never tell that computer to forget this iPhone.
    func collectOrphans() async {
        // With either list unread, or an entry of one, what it names would look orphaned.
        guard let registry, registry.readInFull, store.readInFull else { return }
        // A shared app whose membership is gone can't be reached or checked any more.
        let unreachable = registry.apps.filter { $0.isShared && $0.membershipID.flatMap({ store[$0] }) == nil }
        await registry.remove(unreachable.map(\.id))
        let apps = registry.apps
        // A join whose app is gone is over, however it went: its invite, opened again, asks
        // to join again rather than saying the app is ready.
        for (invite, phase) in phases {
            if case .joined(let id) = phase, !apps.contains(where: { $0.id == id }) { phases[invite] = nil }
        }
        for id in GuestCleanup.orphans(store.memberships, apps: apps) where !PushRegistration.shared.owes(through: id) {
            log.notice("\(id, privacy: .private(mask: .hash)): no apps left, leaving")
            await nodes.removeGuest(id)
        }
    }
}

extension GuestCleanup {
    /// Whether a node that hasn't joined registers with this invite's key: the first
    /// waiting invite's (see `Membership.joinKey`).
    static func isRegistering(_ membership: Membership, with inviteID: String) -> Bool {
        !membership.joined && membership.pendingClaims.first?.invite.invite == inviteID
    }
}
