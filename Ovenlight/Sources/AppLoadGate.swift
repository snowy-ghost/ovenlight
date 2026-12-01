import UIKit

/// When an app reached through Ovenlight's node may load its page. Opening the app shows its
/// placeholder at once; the first navigation waits until the node is ready and a probe
/// to that app's host through the node's current proxy answers, so an app that can't be
/// reached shows Can't Reach rather than a failed page.
enum AppLoadGate: Equatable {
    /// Ovenlight's own connection isn't ready.
    case waiting
    /// Checking that the app's host answers through the current proxy.
    case probing
    /// The page may load, and did.
    case ready
    /// The host didn't answer in time.
    case unreachable
    /// Ovenlight's own connection never became ready in time: the phone's side, not the
    /// computer's.
    case notConnected
    /// The phone has no network at all: nothing was tried, and it opens once there is one.
    case offline
    /// The page shows the app's Keep Warm copy, since its computer can't be reached, and
    /// goes live once the computer answers.
    case copy

    /// On its way to the live page, or on it: nothing here stands in for the computer.
    var headsForLive: Bool { self == .waiting || self == .probing || self == .ready }

    enum Event: Equatable {
        case nodeReady
        case nodeNotReady
        case reached
        case gaveUp
        /// The node never became ready in time.
        case nodeGaveUp
        /// Try Again, or Reload from the app menu.
        case retry
        /// The first navigation failed at the connection level; check the path again.
        case loadFailed
        /// The app's computer, listed offline when the gate gave up, answered a quiet retry.
        case woke
        /// The phone lost every network path, and got one back.
        case offline
        case online
        /// The app's Keep Warm copy stands in for its computer.
        case showCopy
    }

    /// How long the app's host may take to answer once the node is ready.
    static let reachTimeout: TimeInterval = 10
    /// How long a live page back on screen probes its computer before giving way to its copy:
    /// two probes, the second after WireGuard resends a lost handshake (`checkStillLive`).
    static let liveReachTimeout: TimeInterval = 5
    /// How long to wait for the node itself before giving up on this app.
    static let nodeTimeout: TimeInterval = 30
    /// When an app waiting on a node that isn't ready gives up: `nodeTimeout` after the node
    /// turned busy (starting, connecting, retrying), counted again after each wait for the
    /// owner at sign-in or approval and after the node was off or failed, so a slow sign-in
    /// or a late Try Again doesn't end on Can't Reach. A moment of ready between retries
    /// doesn't start it over.
    static func nodeDeadline(busySince: inout Date?, state: NodeState, now: Date) -> Date? {
        switch state {
        case .needsLogin, .awaitingApproval, .idle, .failed:
            busySince = nil
            return nil
        default:
            guard state.isBusy else { return nil }
        }
        let since = busySince ?? now
        busySince = since
        return since.addingTimeInterval(nodeTimeout)
    }

    /// Giving up on a node that wasn't ready by its deadline. One still retrying is up and
    /// only no computer answered, so the app is unreachable, not the phone unconnected.
    static func nodeGiveUp(_ state: NodeState) -> Event { state.isRetrying ? .gaveUp : .nodeGaveUp }

    /// Between quiet retries of an app whose computer is listed offline.
    static let quietRetryInterval: TimeInterval = 3

    /// What a look for a live page's computer makes of the node, for the check as the page
    /// comes back and the look after a call that missed (`checkStillLive`, `watchCalls`).
    /// Only a ready node on a phone that's online can tell whether the computer answers.
    /// Sign-in, approval and a stuck node end it: the node's own screen covers the page for
    /// them (`NodeActionOverlay.cover`), and no waiting gets past it. Otherwise (the node
    /// starting, connecting, retrying with no computer answering yet, or failed another way,
    /// or the phone offline) the look waits, up to `nodeTimeout`, before it counts.
    enum LiveLook { case probe, wait, stop }

    static func liveLook(_ state: NodeState, online: Bool) -> LiveLook {
        switch state {
        case .needsLogin, .awaitingApproval: .stop
        case .failed where state.isStuck: .stop
        case .ready where online: .probe
        default: .wait
        }
    }

    /// The connector answered for the app, but the app itself isn't running on its computer:
    /// every released connector sends a plain-text 502 with the code `unavailable`. The
    /// probe can't tell, since the connector answers it.
    static func appIsDown(status: Int?, header: String?) -> Bool {
        status == 502 && ConnectorError(header: header, body: Data()) == .unavailable
    }

    /// Seconds before each new try of a first page whose app is down; then Ovenlight says
    /// so itself, rather than showing the connector's text.
    static let appDownRetries: [Double] = [1, 2, 4]

    func next(_ event: Event) -> AppLoadGate {
        switch (self, event) {
        case (_, .retry):
            return .waiting
        case (_, .showCopy):
            return .copy
        case (.copy, .reached), (.copy, .woke):
            return .ready
        case (.ready, .loadFailed):
            return .waiting
        case (.unreachable, .woke):
            return .ready
        case (.offline, .online):
            return .waiting
        case (.waiting, .offline), (.probing, .offline):
            return .offline
        case (.ready, _), (.unreachable, _), (.notConnected, _), (.offline, _), (.copy, _):
            // A loaded page stays put through node restarts; a gate that gave up waits for Retry,
            // and a copy for its computer.
            return self
        case (.waiting, .nodeReady):
            return .probing
        case (.probing, .nodeNotReady):
            return .waiting
        case (.probing, .reached):
            return .ready
        case (.waiting, .gaveUp), (.probing, .gaveUp):
            return .unreachable
        case (.waiting, .nodeGaveUp):
            return .notConnected
        default:
            return self
        }
    }
}

/// Whether a live page's own calls (its fetches, sockets and loads) reach its computer,
/// from what the node saw of them (`FrontProxy.calls`). A call that missed starts a look
/// for the computer, and only a look that still can't reach it `confirm` after the miss
/// makes it `failing`, so one call that failed doesn't flash a word. A call or a look that
/// reaches it clears it at once, and a miss within `confirm` of one starts no look.
struct CallWatch: Equatable {
    static let confirm = AppLoadGate.quietRetryInterval

    private(set) var missedSince: Date?
    private(set) var failing = false
    /// Try Again is looking, until the look's answer.
    var looking = false
    private(set) var reachedAt: Date?

    /// A call that missed. True when it starts a look: one is already under way otherwise,
    /// or the computer just answered.
    mutating func missed(at now: Date) -> Bool {
        guard missedSince == nil, reachedAt.map({ now.timeIntervalSince($0) >= Self.confirm }) ?? true else { return false }
        missedSince = now
        return true
    }

    /// A look that couldn't reach the computer.
    mutating func lookMissed(at now: Date) {
        looking = false
        if let missedSince, now.timeIntervalSince(missedSince) >= Self.confirm { failing = true }
    }

    /// A call or a look reached the computer.
    mutating func reached(at now: Date) { self = CallWatch(reachedAt: now) }

    /// The look stopped, the page off screen or Ovenlight away: a miss not yet confirmed goes,
    /// and a confirmed one stands unsaid, so a look on return says it again or clears it
    /// quietly.
    mutating func paused() {
        if failing { (failing, looking) = (false, false) } else { self = CallWatch(reachedAt: reachedAt) }
    }
}

/// Words for connection states. Only the locked-out ones (`lockedOut`, `lockedOutDetail` and
/// `signThis`) name Tailscale, so a guest, who never signs in, can be shown any of the rest; those
/// for the owner's own apps (`sharedBy` nil, and `notOnThisAccount`) say what to do on their
/// computers or account. Copy that asks the owner to act in their Tailscale account lives only in
/// the sign-in card, Settings, the approval prompt over the owner's apps and `lockedOutDetail`.
enum ConnectionCopy {
    /// "iPhone", or "iPad" where Ovenlight runs on one, for copy that says "this iPhone".
    static let device = UIDevice.current.model
    static let approveDevice = "Approve This \(device)"
    static let connecting = "Connecting…"
    static let stopped = "Ovenlight lost its connection."
    static let couldNotStart = "Ovenlight couldn’t connect."
    /// A start or stop that never ended: only a new process gets past it (see `MembershipNode.inOrder`).
    /// The launcher's card shows the title over the body; one line, where no card is up, says both.
    static let stuckTitle = "Ovenlight Is Stuck"
    static let stuckBody = "Swipe up on it in the App Switcher, then open it again."
    static let stuck = "\(stuckTitle.prefix(1))\(stuckTitle.dropFirst().lowercased()). \(stuckBody)"
    /// Ovenlight's own connection never came up: the phone's network, not the computer.
    static let notConnected = "Ovenlight couldn’t connect. Check that you’re online, then try again."
    /// The same, over an app that didn't open (`AppLoadGate.notConnected`).
    static let couldntConnect = "Couldn’t Connect"
    static let couldntConnectDetail = "Check that your phone is online, then try again."

    static func connecting(to app: String) -> String { "Connecting to \(app)…" }
    static func cantReach(_ app: String) -> String { "Can’t Reach \(app)" }

    // The chrome's label, its handle's tag, its VoiceOver hint and its alert's message, while a
    // live page's own calls can't reach its computer (see `CallWatch`). The alert's title is
    // `cantReach`.
    static func cantReachComputer(owner: String?) -> String { "Can’t reach \(computer(of: owner))" }
    static let cantReachTag = "Can’t reach"
    /// An app whose computer didn't answer, on its tile and in lists: the phone's own lack of a
    /// network is "offline".
    static let cantBeReached = "Can’t be reached"
    static let aboutCantReach = "Says what that means, and offers Try Again."
    static func callsDetail(app: String, owner: String?, offline: Bool) -> String {
        if offline { return "This \(device) is offline, so \(app) can’t save or load anything until it’s back online. Ovenlight leaves the page as it is." }
        let whose = owner == nil ? "Your computer" : computer(of: owner)
        return "\(whose) isn’t answering, so \(app) can’t save or load anything until it’s back. Ovenlight leaves the page as it is."
    }
    /// The owner's own app says what to do on their computer; one someone shared names them,
    /// since only they can wake its computer. On a node Tailnet Lock keeps out, either says who
    /// must sign this iPhone.
    static func cantReachDetail(sharedBy owner: String?, lockedOut: Bool = false) -> String {
        guard let owner else {
            return lockedOut ? lockedOutDetail : "Your computer may be asleep or offline. Wake it, or run ovenlight doctor on it, then try again."
        }
        return lockedOut ? signThis(owner: owner) : "\(owner)’s computer may be asleep or offline. Try again in a moment, or let \(owner) know."
    }
    /// `cantReachDetail(sharedBy:lockedOut:)` for `app`: one someone shared, stored with no name
    /// for them, names no one, asleep or locked out.
    static func cantReachDetail(for app: WebApp, lockedOut: Bool = false) -> String {
        guard app.isShared else { return cantReachDetail(sharedBy: nil, lockedOut: lockedOut) }
        guard let owner = app.sharedBy else { return "Its computer may be asleep or offline. Try again in a moment." }
        return cantReachDetail(sharedBy: owner, lockedOut: lockedOut)
    }
    /// A form the person sent that got no answer (`WebCoordinator`): the computer may be back
    /// by now, and may have had it, so the words claim neither. On a node Tailnet Lock keeps
    /// out, Can't Reach's way in instead.
    static func noAnswer(_ app: String) -> String { "No Answer from \(app)" }
    static func noAnswerDetail(for app: WebApp, lockedOut: Bool = false) -> String {
        let sent = "didn’t answer, so what you sent may not have arrived. What you typed is still here if you need to send it again."
        guard app.isShared else { return lockedOut ? lockedOutDetail : "Your computer \(sent)" }
        guard let owner = app.sharedBy else { return "Its computer \(sent)" }
        return lockedOut ? signThis(owner: owner) : "\(owner)’s computer \(sent)"
    }
    /// The owner's node is locked out (`TailnetStatus.isLockedOut`): `NodeState.summary` and the
    /// fix for it.
    static let lockedOut = "Locked Out by Tailnet Lock"
    static let lockedOutDetail = "Your Tailscale network uses Tailnet Lock, so this \(device) can’t reach your apps until you sign it. Find it marked Locked out on the Machines page and sign it from one of your signing devices, then try again."
    /// A guest's node is locked out: only `owner` can let it in (`JoinError.lockedOut`).
    static func signThis(owner: String) -> String {
        "\(owner)’s Tailscale network uses Tailnet Lock, which keeps a new \(device) out until \(owner) signs it from one of their signing devices. Ask \(owner) to sign it, then try again."
    }
    static func notResponding(_ app: String, sharedBy owner: String?) -> String {
        guard let owner else { return "\(app) isn’t running on your computer. Run ovenlight doctor there, then try again." }
        return "\(app) isn’t responding on \(owner)’s computer right now. Try again in a moment, or let \(owner) know."
    }
    /// An app of the owner's on a tailnet the phone doesn't know (`Routing.Route.refused`).
    static func notOnThisAccount(_ app: String) -> String {
        "\(app) isn’t on the account you’re signed in to. Sign in with the account it’s on, or remove it."
    }
    static func signIn(toOpen app: String) -> String { "Sign In to Open \(app)" }
    static func cantOpen(_ app: String) -> String { "Can’t Open \(app)" }
    /// The error page's title, since it is one.
    static let offline = "You’re Offline"
    /// The phone has no network, as a status: the pill, a tile's badge and its value.
    static let offlineStatus = "Offline"
    static let offlineDetail = "Connect to Wi-Fi or mobile data, and Ovenlight tries again."
    static let pageFailed = "This page couldn’t load. Try again in a moment."

    // Apps someone shared, and joining them. Guests see all of these.

    static func sharedBy(_ owner: String) -> String { "from \(owner)" }
    static func joinTitle(owner: String, app: String) -> String { "Join \(owner)’s \(app)?" }
    static func joinDetail(owner: String, app: String, to guest: String) -> String {
        let who = guest.isEmpty ? "\(owner) invited you." : "\(owner) invited you as \(guest)."
        return "\(who) \(app) runs on \(owner)’s computer. You don’t need an account."
    }
    /// A group invite. The connector names a phone new to the owner's network as typed; one
    /// already there joins as its person.
    static func groupJoinDetail(owner: String, app: String) -> String {
        "\(owner) shared \(app) with a group. Type your name so \(owner) knows who joined. \(app) runs on \(owner)’s computer. You don’t need an account."
    }
    static let yourName = "Your name"
    /// Why a name typed for a person, a group or a group's guest can't go: the connector
    /// refuses it (`InviteLink.guestName`). Nil for one it takes, or while nothing is typed.
    static func nameProblem(_ typed: String) -> String? {
        // Foundation's trim also drops U+200B, which Unicode doesn't count as white space.
        guard !typed.unicodeScalars.allSatisfy(\.properties.isWhitespace), InviteLink.guestName(typed) == nil else { return nil }
        return typed.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix("-") ? nameStartsWithDash : nameRefused
    }
    static let nameRefused = "Try a shorter name, or one without hidden characters or “=?”."
    static let nameStartsWithDash = "Try a name that doesn’t start with “-”."
    static let nameTakenTitle = "Choose Another Name"
    static func nameTaken(_ name: String) -> String {
        "Someone already joined as \(name). Try another name, like adding a last initial."
    }
    /// Under the name field while it still holds the taken name.
    static func nameTakenField(_ name: String) -> String { "Someone already joined as \(name)" }
    static let chooseName = "Choose a Name"
    static func appAddress(_ host: String) -> String { "Address: \(host)" }
    /// On the join sheet, when the invite's owner has the name of one whose apps this phone has
    /// from another network.
    static func otherNetwork(owner: String, host: String) -> String {
        "This is a different network from the \(owner) you already have apps from. \(appAddress(host))"
    }
    static func privateServer(_ server: String, owner: String) -> String {
        "This invite uses \(server), a connection server \(owner) chose. Join only if you know this invite came from \(owner)."
    }
    static func joining(owner: String, app: String) -> String { "Joining \(owner)’s \(app)…" }
    static let joiningDetail = "This can take up to a minute."
    /// An invite whose computer can't be reached yet, opened as the copy it left.
    static func starterReady(owner: String, app: String) -> String {
        "You can open a copy of \(app) now. Ovenlight finishes joining once \(owner)’s computer is back."
    }
    static func joined(_ app: String) -> String { "\(app) Is Ready" }
    /// Under "Echo Board Is Ready": who shared it, and who the connector says this phone is,
    /// so a phone filed under someone else's name shows it.
    static func joinedDetail(owner: String, as name: String?) -> String {
        "It’s with your apps now, shared by \(owner)." + (name.map { " You joined as \($0)." } ?? "")
    }
    static let noLongerSharedTitle = "No Longer Shared with You"
    static func noLongerShared(apps: [String], owner: String) -> String {
        let names = ListFormatter.localizedString(byJoining: apps)
        let them = apps.count == 1 ? "it and everything it" : "them and everything they"
        return "\(owner) stopped sharing \(names) with you, so Ovenlight removed \(them) stored on this \(device)."
    }
    static func unpublishedTitle(apps: [String]) -> String {
        apps.count == 1 ? "\(apps[0]) Is No Longer Published" : "Apps No Longer Published"
    }
    static func unpublished(apps: [String]) -> String {
        let names = ListFormatter.localizedString(byJoining: apps)
        let (them, one) = apps.count == 1 ? ("it and everything it", "it") : ("them and everything they", "one")
        return "Your computer no longer publishes \(names), so Ovenlight removed \(them) stored on this \(device). Publish \(one) again to bring it back here."
    }
    /// After a move closed the copy on screen. With no name from the connector, the person goes unnamed.
    static func movedTitle(to name: String?) -> String { "Now Shared as \(name ?? "Another Person")" }
    static func moved(app: String, owner: String, to name: String?) -> String {
        "\(owner) moved this \(device) to \(name ?? "another person"), so Ovenlight closed \(app). Open it again to use it as \(name ?? "that person")."
    }
    static let joinWithInvite = "Join with Invite"
    static let invitePrompt = "Go back to your message and tap the invite link again. Or paste it here, or scan its code."
    static let feedbackSent = "Feedback Sent"
    static func feedbackSentDetail(to owner: String?) -> String {
        owner.map { "\($0) will see it." } ?? "It’s in your feedback in People & Sharing."
    }
    static let feedbackFailed = "Couldn’t Send Feedback"
    static let feedbackTooMany = "That’s a lot of feedback for one hour. Try again later."
    static let feedbackNetwork = "Ovenlight couldn’t reach the app’s computer. Try again in a moment."
    static let feedbackOffline = "You’re offline. Your note is kept, so send it again once you’re connected."
    static let reportProblem = "Report a Problem"
    /// Settings' Shared with You row: who shared, by name for one or two people, then how many.
    static func sharedSummary(_ owners: [String]) -> String {
        owners.count > 2 ? "\(owners.count) People" : ListFormatter.localizedString(byJoining: owners)
    }
    static func stopJoiningTitle(_ app: String) -> String { "Stop Joining \(app)?" }
    static func stopJoiningDetail(_ owner: String) -> String {
        "\(owner)’s invite may not work again after this. If it doesn’t, ask \(owner) for a new one."
    }
    static func leaveApps(_ owner: String) -> String { "Leave \(owner)’s Apps" }
    static func leaveTitle(_ owner: String) -> String { "Leave \(owner)’s Apps?" }
    static func leaveDetail(_ owner: String) -> String {
        "\(owner)’s apps and everything they stored on this \(device) will be removed. You’ll need a new invite from \(owner) to open them again."
    }
    static func removeSharedDetail(_ owner: String) -> String {
        "This removes the app and everything it stored on this \(device). You’ll need a new invite from \(owner) to open it again."
    }
}

/// The join sheet's words for a trial server's invite: "trial" for the offer, "server" for the
/// thing, within what the mark may change (`InviteLink.trial`).
enum TrialWords {
    /// The holder's own invite, with no `to`.
    static let joinTitle = "Join Your Trial Server?"
    static let joinDetail = "It’s yours for 7 days."
    /// A friend's, under `ConnectionCopy.joinTitle`.
    static func friendDetail(owner: String, app: String) -> String {
        "\(owner) shared \(app) with you. It runs on a 7-day trial server."
    }
}
