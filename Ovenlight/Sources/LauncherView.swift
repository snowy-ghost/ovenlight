import SafariServices
import SwiftUI

struct LauncherView: View {
    @EnvironmentObject private var registry: AppRegistry
    @EnvironmentObject private var lock: LockManager
    @EnvironmentObject private var router: Router
    @EnvironmentObject private var node: NodeManager
    @State private var renaming: WebApp?
    @State private var renameText = ""
    @State private var clearing: WebApp?
    @State private var removing: WebApp?
    /// Counts removals the person confirmed, for their haptic; apps a share takes away don't.
    @State private var removals = 0
    /// Counts Clear App Data and Refresh Icon done, and Refresh Icon failed, for their haptics.
    @State private var finished = 0
    @State private var failed = 0
    @State private var isEditing = false
    /// Where the controls go while a status bar runs down one side (`EdgeInsets.sideBarControls`),
    /// and the status with them. Nil on every other iPhone and the iPad, which keep the row
    /// across the top.
    @State private var sideBar: CGPoint?
    @State private var mail: MailDraft?
    @State private var leaving: Membership?
    /// The Connect card's way back asks first, with apps found on the computers to remove.
    @State private var undoingOwner = false
    @ObservedObject private var sharing = OwnerSharing.shared
    @ObservedObject private var network = NetworkPath.shared
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.dynamicTypeSize) private var typeSize

    /// Whether the launcher says its status changes: not under the lock, an open app, which says
    /// its own, or a sheet, which covers it as Android's screens do.
    static func statusSaid(locked: Bool, openApp: WebApp?, sheet: RootSheet?) -> Bool {
        !locked && openApp == nil && sheet == nil
    }

    var body: some View {
        // Connect My Computer keeps the welcome up until the person is signed in or backs out.
        let welcome = registry.apps.isEmpty && (!node.ownerEnabled || node.signInHoldsWelcome) && GuestManager.shared.shownMemberships.isEmpty
        let shown = Self.statusSaid(locked: lock.isLocked, openApp: router.openApp, sheet: router.sheet)
        let card = OwnerEmptyState.of(ownerEnabled: node.ownerEnabled, state: node.state, account: node.status?.account?.loginName,
                                      signedIn: !node.ownerHasNoAccount || node.owner.loginLanded, looked: node.owner.hasLooked,
                                      lockedOut: node.owner.isLockedOut, apps: registry.apps)
            ?? OwnerEmptyState.banner(ownerEnabled: node.ownerEnabled, state: node.state)
        // The owner's own connection only once they set Ovenlight up for their machines.
        let status = TailnetStatusPill(state: !welcome && (node.ownerEnabled || node.state.isStuck) ? OwnerEmptyState.pill(node.state, beside: card) : .idle,
                                       lockedOut: node.owner.isLockedOut,
                                       offline: !network.isSatisfied, shown: shown, footing: sideBar == nil ? 0 : 8) {
            Task { await node.owner.restart() }
        }
        VStack(spacing: 0) {
            HomeTopBar(isEditing: $isEditing, showsLock: !welcome, showsAddApp: node.ownerEnabled, showsEditApps: !registry.apps.isEmpty,
                       sideBar: sideBar, lock: { lock.lock() }, addApp: { router.present(.addApp) }, settings: { router.present(.settings) }) {
                status
            } menuItems: {
                LauncherShareMenuItems()
            }
            // Stops growing where the system's bars do.
            .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
            if welcome {
                LauncherWelcome(join: { router.present(.join(JoinRequest())) }, setUp: { router.present(.setUpComputer) })
                    // Beside a status bar down one side, the status (Offline, here) is laid over
                    // the welcome's foot: the welcome places itself from the height it's given,
                    // and an inset would move it as the pill comes and goes. Where it scrolls,
                    // it scrolls clear of the pill and the 8 under it.
                    .contentMargins(.bottom, sideBar != nil && !network.isSatisfied ? 42 : 0, for: .scrollContent)
                    .overlay(alignment: .bottom) {
                        if sideBar != nil {
                            status.padding(.horizontal, 16).dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                        }
                    }
            } else {
            HomeScreenGrid(apps: registry.apps, ownerEnabled: node.ownerEnabled, isEditing: $isEditing,
                           isOffline: { node.isOffline($0) },
                           copyMade: { node.copyMade(of: $0) },
                           open: { router.open($0) },
                           move: { registry.move($0, to: $1) },
                           remove: { removing = $0 },
                           addApp: { router.present(.addApp) },
                           refresh: { [registry, node] in
                               await LauncherRefresh.shared.pull { await RootView.lookAgain(registry: registry, node: node, pulled: true) }
                           }) { app in
                menu(for: app)
            } preview: { app in
                AppPreviewCard(app: app, icon: registry.icon(for: app),
                               badge: AppPreviewCard.badge(offline: node.isOffline(app), copyMade: node.copyMade(of: app),
                                                          phoneOffline: !network.isSatisfied))
                    // The menu is open: bring its People count and Share up to date.
                    .task { if !app.isShared { await refreshSharing() } }
            } header: {
                VStack(spacing: 0) {
                    TailnetBanner(card: card, signedInBefore: node.owner.magicDNSSuffixSeen != nil,
                                  connect: { url in if let url { router.present(.login(url)) } else { node.signIn() } },
                                  approve: { router.present(.approve) },
                                  setUp: { router.present(.setUpComputer) }, wayBack: connectWayBack,
                                  retry: { Task { await node.owner.restart() } },
                                  signIn: SignInShown.of(node.signInIntent, offline: !network.isSatisfied))
                    PendingInvitesBanner(shown: shown) { router.present(.join(JoinRequest(invite: .success($0)))) }
                        .padding(.horizontal, 26)
                    if node.ownerEnabled { PilotLightCard() }
                }
                // The reader's own size: the grid's limit is for its names.
                .dynamicTypeSize(typeSize)
            } footer: {
                // Not while editing, as in the row.
                if sideBar != nil && !isEditing { status }
            }
            // Any larger and names break inside words.
            .dynamicTypeSize(...DynamicTypeSize.accessibility1)
            // The card changes, or leaves as the first app arrives, and the tiles move with it.
            .animation(.smooth, value: card)
            }
        }
        .readingSideBar($sideBar)
        .background(HomeWallpaper())
        .animation(.smooth, value: node.state)
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { Task { await refreshSharing() } }
        }
        // Which apps can be shared follows the owner's computers: ask again once the connection
        // is up (the ask at launch usually comes first) and whenever a computer comes or goes.
        .onChange(of: node.ownerIsConnected ? node.ownersOnlineHosts : nil) { _, hosts in
            if hosts != nil { Task { await refreshSharing(force: true) } }
        }
        // And as discovery adds or drops the owner's apps: at the first connection the node is
        // ready before they're found, and the ask then had nothing to ask about.
        .onChange(of: Set(registry.apps.filter { !$0.isShared && $0.discovered }.map(\.host))) {
            Task { await refreshSharing(force: true) }
        }
        .task {
            await registry.refreshAllMissingIcons()
            await refreshSharing()
        }
        .mailComposer($mail)
        .leaveConfirmation($leaving)
        // As Settings asks before its Stop Using My Own Computers.
        .ownerRemovalConfirmation($undoingOwner, signedIn: false) { undoOwner() }
        .alert("Rename App", isPresented: isPresent($renaming)) {
            TextField("Name", text: $renameText)
                .submitLabel(.done)
            Button("Cancel", role: .cancel) {}
            Button("Save") {
                let name = renameText.trimmingCharacters(in: .whitespacesAndNewlines)
                if let app = renaming, !name.isEmpty { registry.rename(app.id, to: name) }
            }
        }
        .alert(clearing.map { "Clear \($0.name)’s Data?" } ?? "", isPresented: isPresent($clearing),
               presenting: clearing) { app in
            Button("Cancel", role: .cancel) {}
            Button("Clear App Data", role: .destructive) {
                Task {
                    await registry.clearData(app.id)
                    finished += 1
                }
            }
        } message: { _ in
            Text("This deletes everything the app stored on this \(ConnectionCopy.device), including any sign-in. The app stays.")
        }
        .alert(removing.map { "Remove \($0.name)?" } ?? "", isPresented: isPresent($removing),
               presenting: removing) { app in
            Button("Cancel", role: .cancel) {}
            Button("Remove App", role: .destructive) {
                removals += 1
                Task { await GuestManager.shared.remove(app) }
            }
        } message: { app in
            Text(app.sharedBy.map(ConnectionCopy.removeSharedDetail)
                 ?? "This removes the app from Ovenlight and deletes everything it stored on this \(ConnectionCopy.device)."
                 + (app.discovered ? " It won’t come back on its own. Add it again with Add App." : ""))
        }
        .sensoryFeedback(.success, trigger: removals)
        .sensoryFeedback(.success, trigger: finished)
        .sensoryFeedback(.error, trigger: failed)
        // The owner's first app arrives: the card gives way to its tile.
        .modifier(OwnerArrival.Said(arrival: OwnerArrival(apps: registry.apps, readInFull: registry.readInFull), shown: shown))
        .onChange(of: registry.apps.isEmpty) { _, empty in if empty { isEditing = false } }
    }

    @ViewBuilder
    private func menu(for app: WebApp) -> some View {
        #if DEBUG
        let app = SharingFixture.apply(to: app)
        #endif
        let info = sharing.info(for: app)
        let plan = AppMenuPlan.plan(for: app, admin: info.map { ($0.app, $0.machine.guests) },
                                    ownersApps: registry.apps.filter { $0.isShared && $0.membershipID == app.membershipID }.count)
        Section {
            Button { router.open(app) } label: { Label("Open", systemImage: "arrow.up.forward.app") }
            Button { renameText = app.name; renaming = app } label: { Label("Rename", systemImage: "pencil") }
            Button {
                Task { if await registry.refreshMetadata(for: app.id) { finished += 1 } else { failed += 1 } }
            } label: {
                Label("Refresh Icon", systemImage: "arrow.clockwise")
            }
        }
        if plan != AppMenuPlan() {
            Section {
                switch plan.share {
                case .available:
                    Button { if let info { router.present(.invite(info.machine, info.app)) } } label: { Label("Share…", systemImage: "square.and.arrow.up") }
                case .notShareable:
                    Button { if let info { router.present(.shareSetUp(appName: app.name, slug: info.app.slug)) } } label: {
                        Label("Share…", systemImage: "square.and.arrow.up")
                        Text(AppMenuPlan.notShareableDetail)
                    }
                case .hidden:
                    EmptyView()
                }
                if let people = plan.people, let info {
                    Button { router.present(.people(machineID: info.machine.id, slug: info.app.slug)) } label: {
                        Label(AppMenuPlan.peopleTitle(people), systemImage: "person.2")
                    }
                }
                if plan.reportProblem {
                    Button { mail = .problemReport(for: app) } label: {
                        Label(ConnectionCopy.reportProblem, systemImage: "flag")
                    }
                }
                if let owner = plan.leaveOwner {
                    Button(role: .destructive) { leaving = membership(of: app) } label: {
                        Label(ConnectionCopy.leaveApps(owner), systemImage: "rectangle.portrait.and.arrow.right")
                    }
                }
            }
        }
        // As on the Home Screen: Edit near the bottom, over the destructive actions.
        Section {
            Button { withAnimation { isEditing = true } } label: {
                Label("Edit Apps", systemImage: "apps.iphone")
            }
        }
        Section {
            Button { clearing = app } label: {
                Label("Clear App Data", systemImage: "eraser")
            }
            Button(role: .destructive) { removing = app } label: {
                Label("Remove App", systemImage: "trash")
            }
        }
    }

    private func membership(of app: WebApp) -> Membership? {
        node.memberships.memberships.first { $0.id == app.membershipID }
    }

    /// The owner's guests and shareable apps, for the menus. `force` asks even when the last
    /// answer is recent, since a computer came or went since.
    private func refreshSharing(force: Bool = false) async {
        #if DEBUG
        if SharingFixture.isOn { return sharing.useFixture(SharingFixture.machines(for: registry.apps)) }
        #endif
        guard node.ownerIsConnected, registry.apps.contains(where: { !$0.isShared && $0.discovered }) else { return }
        if force { await sharing.refresh(apps: registry.apps) } else { await sharing.refreshIfStale(apps: registry.apps) }
        // What the owner's apps missed for want of Pilot Light, for its card.
        await PilotLightStore.shared.loadComputers(apps: registry.apps)
    }

    /// The Connect card's way back while no account is signed in: undoes Use My Own Computers as
    /// Settings' Stop Using My Own Computers does.
    private var connectWayBack: (label: String, action: () -> Void)? {
        guard node.ownerHasNoAccount,
              let label = TailnetBanner.wayBack(signedInBefore: node.owner.magicDNSSuffixSeen != nil, toWelcome: undoLandsOnWelcome)
        else { return nil }
        return (label, {
            if OwnerApprovalPrompt.asksFirst(registry.apps) { OwnerRemoval.ask($undoingOwner) } else { undoOwner() }
        })
    }

    /// Nothing stays once the apps found on the computers go: the welcome screen comes back.
    private var undoLandsOnWelcome: Bool {
        registry.apps.allSatisfy { !$0.isShared && $0.discovered } && GuestManager.shared.shownMemberships.isEmpty
    }

    /// Back to the welcome screen, with Join with Invite open over it, as its label says; or back
    /// to the shared apps.
    private func undoOwner() {
        let invite = undoLandsOnWelcome
        Task { await node.disableOwner() }
        if invite { router.present(.join(JoinRequest())) }
    }

    private func isPresent(_ item: Binding<WebApp?>) -> Binding<Bool> {
        Binding(get: { item.wrappedValue != nil }, set: { if !$0 { item.wrappedValue = nil } })
    }
}

/// The first of the owner's apps to arrive on a launcher that had none of theirs, for its haptic
/// and announcement: not a reordering, a removal, or a list read late (`AppRegistry.reloadIfFailed`).
struct OwnerArrival: Equatable {
    var first: WebApp?
    var readInFull: Bool

    init(apps: [WebApp], readInFull: Bool) {
        first = apps.first { !$0.isShared && $0.discovered }
        self.readInFull = readInFull
    }

    static func arrived(from old: OwnerArrival, to new: OwnerArrival) -> WebApp? {
        old.readInFull && new.readInFull && old.first == nil ? new.first : nil
    }

    /// The success haptic and the "{App} is on your phone" announcement, as it arrives.
    struct Said: ViewModifier {
        let arrival: OwnerArrival
        let shown: Bool
        /// The app that arrived, until none of the owner's is left.
        @State private var arrived: WebApp?

        func body(content: Content) -> some View {
            content
                .onChange(of: arrival) { old, new in
                    arrived = OwnerArrival.arrived(from: old, to: new) ?? (new.first == nil ? nil : arrived)
                }
                .sensoryFeedback(.success, trigger: arrived?.id) { _, new in new != nil }
                .announcing(arrived.map { SetUpComputerSheet.arrived($0.name) }, shown: shown)
        }
    }
}

/// The one card on the owner's launcher while no app of theirs is found, from owner mode, the
/// node and the apps: the next step, or that the phone is looking. Never nothing.
enum OwnerEmptyState: Equatable {
    /// Sign in: at the node's page, or, with none yet, through `NodeManager.signIn`.
    case connect(URL?)
    case approve
    /// Signed in, with the node on its way to ready or its first look not back yet.
    case finding
    /// The node failed: nothing waits, so the card's button starts it again.
    case couldNotConnect
    /// Only reopening Ovenlight gets past a stuck node (`NodeState.isStuck`): the card says how,
    /// and offers no button.
    case stuck
    /// Ready, with no app yet. The account once the node has read it.
    case signedIn(account: String?)
    case lockedOut

    /// Nil with owner mode off or an app of the owner's on the launcher (one someone shared
    /// doesn't count); otherwise exactly one card. `looked`: the ready node's first look came back.
    static func of(ownerEnabled: Bool, state: NodeState, account: String?, signedIn: Bool, looked: Bool, lockedOut: Bool,
                   apps: [WebApp]) -> OwnerEmptyState? {
        guard ownerEnabled, !apps.contains(where: { !$0.isShared }) else { return nil }
        if let card = banner(ownerEnabled: true, state: state) { return card }
        if lockedOut { return .lockedOut }
        if state.isStuck { return .stuck }
        // No account: the step is to sign in, which starts a failed node over.
        guard signedIn else { return .connect(nil) }
        switch state {
        case .failed: return .couldNotConnect
        case .ready where looked: return .signedIn(account: account)
        default: return .finding
        }
    }

    /// The pill's state beside `card`: one card, one action, so the pill keeps quiet beside a
    /// card, but for Offline.
    static func pill(_ state: NodeState, beside card: OwnerEmptyState?) -> NodeState {
        card == nil ? state : .idle
    }

    /// An owner with apps sees a card only for a step to take: sign in again, or approval.
    static func banner(ownerEnabled: Bool, state: NodeState) -> OwnerEmptyState? {
        guard ownerEnabled else { return nil }
        switch state {
        case .needsLogin(let url): return .connect(url)
        case .awaitingApproval: return .approve
        default: return nil
        }
    }
}

/// The owner's card above the apps (`OwnerEmptyState`). The only place on the Home Screen that
/// names Tailscale. Beside a card the pill keeps quiet (`OwnerEmptyState.pill`); with apps up,
/// connecting and failures show in `TailnetStatusPill`.
struct TailnetBanner: View {
    let card: OwnerEmptyState?
    /// Connected before and not signed out since: the sign-in ended (it expired, or the phone
    /// was removed from the account), which the card says rather than starting over.
    let signedInBefore: Bool
    let connect: (URL?) -> Void
    let approve: () -> Void
    /// Set Up My Computer, from the Signed In card.
    var setUp: () -> Void = {}
    /// Under Connect, the way back from owner mode (`wayBack`).
    var wayBack: (label: String, action: () -> Void)?
    /// Locked out's Try Again.
    var retry: () -> Void = {}
    /// Where a Connect with no sign-in page yet has got to, as the welcome shows it.
    var signIn: SignInShown = .idle
    @Environment(\.dynamicTypeSize) private var typeSize
    /// Half a headline capital: a badge's middle sits that far above the title's first baseline.
    @ScaledMetric(relativeTo: .headline) private var halfCap = 6.0

    static func signIn(before: Bool) -> (title: String, message: String, button: String) {
        before ? ("Sign In Again", "This \(ConnectionCopy.device)’s Tailscale sign-in ended. Sign in again to reach your computers.", "Sign In")
            : ("Connect Your Computers", "Sign in with the Tailscale account your computers use, and the apps on them show up here. Ovenlight connects to them privately, without a VPN.", "Connect")
    }

    static let finding = "Looking for your apps…"
    static let couldNotConnect = (title: "Couldn’t Connect", button: "Try Again")
    static var couldNotConnectBody: String { "Your apps show up here once this \(ConnectionCopy.device) reaches Tailscale." }
    static let signedInTitle = "You’re Signed In"
    static let signedInBody = "Apps you publish on your computer show up here on their own, once it’s signed in to the same Tailscale account."
    static let signedInAs = "Signed in as"
    static func signedInAs(_ account: String) -> String { "\(signedInAs) \(account)" }

    /// The first Connect card's way back, which undoes owner mode: to the welcome screen and an
    /// invite when that is where it lands, else Not Now for someone with shared apps. None on
    /// Sign In Again.
    static func wayBack(signedInBefore: Bool, toWelcome: Bool) -> String? {
        signedInBefore ? nil : toWelcome ? "I Have an Invite Instead" : "Not Now"
    }

    var body: some View {
        switch card {
        case .connect(let url):
            let copy = Self.signIn(before: signedInBefore)
            panel {
                VStack(alignment: .leading, spacing: 12) {
                    title(copy.title, symbol: "network")
                    Text(copy.message)
                        .font(.subheadline)
                        .fixedSize(horizontal: false, vertical: true)
                    if url == nil {
                        // The tap starts the sign-in, which takes a moment to open Tailscale's page.
                        SignInButton(title: copy.button, shown: signIn, prominent: true) { connect(nil) }
                            .font(.body.weight(.semibold))
                            .controlSize(.large)
                        if let line = signIn.line { SignInLine(line: line, shown: signIn) }
                    } else {
                        prominent(copy.button) { connect(url) }
                    }
                    if let wayBack {
                        Button(action: wayBack.action) { Text(wayBack.label).frame(maxWidth: .infinity).minimumHitArea() }
                            .buttonStyle(.borderless)
                    }
                }
            }
        case .approve:
            panel { OwnerApprovalPrompt(approve: approve) }
        case .finding:
            panel {
                HStack(spacing: 12) {
                    ProgressView()
                    Text(Self.finding).font(.subheadline)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityElement(children: .combine)
            }
        case .signedIn(let account):
            panel {
                VStack(alignment: .leading, spacing: 12) {
                    title(Self.signedInTitle, symbol: "checkmark.circle")
                    Text(Self.signedInBody)
                        .font(.subheadline)
                        .fixedSize(horizontal: false, vertical: true)
                    if let account {
                        Group {
                            // At the largest sizes an address would break mid-word, so it gets its
                            // own line and shrinks to fit there.
                            if typeSize.isAccessibilitySize {
                                VStack(alignment: .leading, spacing: 0) {
                                    Text(Self.signedInAs)
                                    Text(account).lineLimit(1).minimumScaleFactor(0.7)
                                }
                                .accessibilityElement(children: .combine)
                            } else {
                                Text(Self.signedInAs(account))
                            }
                        }
                        .font(.footnote)
                        .foregroundStyle(.primary)
                    }
                    prominent("Set Up My Computer", action: setUp)
                    DifferentAccountButton()
                }
            }
        case .couldNotConnect:
            panel {
                VStack(alignment: .leading, spacing: 12) {
                    title(Self.couldNotConnect.title, symbol: "exclamationmark.triangle")
                    Text(Self.couldNotConnectBody)
                        .font(.subheadline)
                        .fixedSize(horizontal: false, vertical: true)
                    // Through the sign-in, so the Connect card takes over if one turns out to be needed.
                    prominent(Self.couldNotConnect.button) { connect(nil) }
                }
            }
        case .stuck:
            panel {
                VStack(alignment: .leading, spacing: 12) {
                    title(ConnectionCopy.stuckTitle, symbol: "exclamationmark.triangle")
                    Text(ConnectionCopy.stuckBody)
                        .font(.subheadline)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        case .lockedOut:
            panel {
                VStack(alignment: .leading, spacing: 12) {
                    title(ConnectionCopy.lockedOut, symbol: "exclamationmark.triangle")
                    Text(ConnectionCopy.lockedOutDetail)
                        .font(.subheadline)
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    // The words end "then try again": the node starts over, as the pill's retry does.
                    prominent(Self.couldNotConnect.button, action: retry)
                }
            }
        case nil:
            EmptyView()
        }
    }

    private func title(_ text: String, symbol: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            SettingsSymbol(systemName: symbol, color: .ember)
                .alignmentGuide(.firstTextBaseline) { $0[VerticalAlignment.center] + halfCap }
            Text(text)
                .font(.headline)
                .accessibilityAddTraits(.isHeader)
        }
    }

    private func prominent(_ label: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(label)
                .font(.body.weight(.semibold))
                .frame(maxWidth: .infinity)
        }
        .buttonStyle(.ovenlightProminent)
        .buttonBorderShape(.capsule)
        .controlSize(.large)
    }

    private func panel(@ViewBuilder _ content: () -> some View) -> some View {
        content()
            .launcherCard()
            // Room for the card's shadow under the scroll view's top edge, which clips it.
            .padding(.top, 12)
            .padding(.bottom, 4)
            .transition(.opacity.combined(with: .scale(scale: 0.96)))
    }
}

/// What the owner sees while their own node waits for approval (device approval is on in
/// their tailnet).
struct OwnerApprovalPrompt: View {
    /// Tailscale's device list, where a new device waits for approval.
    static let machinesPage = URL(string: "https://console.tailscale.com/admin/machines")!

    let approve: () -> Void
    /// The launcher's card offers Use a Different Account. Over an open app, Back to Apps is
    /// the way out instead.
    var offersDifferentAccount = true
    @EnvironmentObject private var node: NodeManager

    var body: some View {
        let name = Text(node.deviceName).bold()
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 12) {
                SettingsSymbol(systemName: "checkmark.shield", color: .ember)
                Text(ConnectionCopy.approveDevice)
                    .font(.headline)
                    .accessibilityAddTraits(.isHeader)
            }
            Text("Your Tailscale network asks you to approve each new device once. On the Machines page, find \(name), open its ••• menu and choose Approve. Ovenlight connects as soon as you do.")
                .accessibilityLabel("Your Tailscale network asks you to approve each new device once. On the Machines page, find \(node.deviceName), open its three-dot menu and choose Approve. Ovenlight connects as soon as you do.")
                .font(.subheadline)
                .fixedSize(horizontal: false, vertical: true)
            Button(action: approve) {
                Text("Open Machines Page")
                    .font(.body.weight(.semibold))
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.ovenlightProminent)
            .buttonBorderShape(.capsule)
            .controlSize(.large)
            // Signed in with the wrong account, the way out: back to the Connect card.
            if offersDifferentAccount { DifferentAccountButton() }
        }
    }

    static let differentAccount = "Use a Different Account"

    /// Whether undoing the owner's sign-in asks first: the apps found on the owner's computers
    /// would go with their data.
    static func asksFirst(_ apps: [WebApp]) -> Bool { apps.contains { !$0.isShared && $0.discovered } }
}

/// Use a Different Account: back to the sign-in with owner mode kept on, asking first when apps
/// found on the computers would go.
struct DifferentAccountButton: View {
    var fullWidth = true
    @EnvironmentObject private var node: NodeManager
    @EnvironmentObject private var registry: AppRegistry
    @State private var confirming = false
    /// The words' own height, for the compact button's spacing.
    @State private var height: CGFloat = 44

    var body: some View {
        Button { if OwnerApprovalPrompt.asksFirst(registry.apps) { OwnerRemoval.ask($confirming) } else { useDifferentAccount() } } label: {
            Text(OwnerApprovalPrompt.differentAccount)
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
                .frame(maxWidth: fullWidth ? .infinity : nil).minimumHitArea()
        }
        .buttonStyle(.borderless)
        // Compact, in a list of steps: spaced by its words, its 44 points still taking the tap.
        .padding(.vertical, fullWidth ? 0 : -max(0, 44 - height) / 2)
        .ownerRemovalConfirmation($confirming, signedIn: true) { useDifferentAccount() }
    }

    private func useDifferentAccount() { Task { await node.useDifferentAccount() } }
}

/// Tailscale's sign-in page, or its Machines page for approving this iPhone, inside Ovenlight
/// rather than Safari, whose cookies are separate, so approving can use the sign-in. The
/// sign-in page closes once the node connects, which with device approval means once the
/// iPhone is approved. The Machines page stays until Done. The launcher and an open app each
/// show it as their own `sheet`.
struct TailscaleSheet: View {
    /// The sign-in page, or nil for the Machines page.
    let signIn: URL?
    @Binding var sheet: RootSheet?
    /// The open app it's over, or nil over the launcher.
    var over: WebApp?
    @ObservedObject private var node = NodeManager.shared
    @EnvironmentObject private var router: Router
    /// The sign-in page on screen, once the node has moved on from `signIn` (`page`).
    @State private var latest: URL?
    /// No clear under way, so the page shows (`SafariData.whenSettled`).
    @State private var settled = false
    /// The wait for a clear has run long enough to show a spinner, which a quick one never does.
    @State private var waitShown = false

    /// Sign-in and Machines pages on screen. A page's Safari view never opens meanwhile (`SafariData`).
    static var shown = 0

    var body: some View {
        let page = signIn.map { latest ?? $0 } ?? OwnerApprovalPrompt.machinesPage
        // A new sign-in page takes the old one's place inside the sheet, which stays up: closing
        // it would clear the sign-in the new page carries on from.
        ZStack {
            Color.clear
            if settled {
                SafariView(url: page, keepsSession: signIn != nil).id(page)
            } else if waitShown {
                ProgressView()
            }
        }
        .ignoresSafeArea()
        .task {
            try? await Task.sleep(for: .milliseconds(400))
            waitShown = true
        }
        .onAppear {
            Self.shown += 1
            SafariData.whenSettled { settled = true }
        }
        .onDisappear {
            Self.shown -= 1
            if signIn != nil { Self.signInLeft($sheet, state: { [node] in node.state }, router: router, over: over) }
        }
        .onChange(of: node.state) { _, state in
            guard signIn != nil else { return }
            latest = Self.page(page, state: state)
            if state.endsSignIn, case .login = sheet { sheet = nil }
        }
    }

    /// The sign-in page to show: the node's latest. A node that asks for a page again (a key
    /// that expired) offers a new link for a new key, and the old page would sign in a key the
    /// node no longer holds. Between links, and after the sign-in, the page stays.
    static func page(_ page: URL, state: NodeState) -> URL {
        if case .needsLogin(let url) = state { return url }
        return page
    }

    /// A node the sign-in just started, which may still reach the approval: the status is
    /// read once a second, so it lags what the page said.
    static func mayReachApproval(_ state: NodeState) -> Bool {
        switch state {
        case .needsLogin, .starting, .connecting: true
        default: false
        }
    }

    /// The sign-in page left the screen. With the node not yet at the approval (closed in the
    /// second after Tailscale said Logged in), waits up to `wait` for it before the sign-in
    /// goes, so the Machines page still follows. A page's Safari view waits too
    /// (`SafariData.holds`), with no clear that would take the sign-in from the Machines page,
    /// until the sign-in goes or the Machines page is up, which it is given a second to do. A
    /// sign-in or the Machines page on screen by then keeps the data, and clears it as it closes.
    /// A login that landed holds the wait past `wait` (`MembershipNode.isLanding`), until the
    /// node is past its sign-in or its wait fails.
    @discardableResult
    static func signInLeft(_ sheet: Binding<RootSheet?>, state: @escaping () -> NodeState, router: Router, over app: WebApp?,
                           waiting wait: Duration = .seconds(5),
                           landing: (@MainActor () -> Bool)? = nil) -> Task<Void, Never> {
        let landing = landing ?? { NodeManager.shared.owner.isLanding }
        SafariData.holds += 1
        // The page that left, so its wait can't undo a newer tap's.
        let page = NodeManager.shared.signInIntent.page
        return Task {
            defer { SafariData.holds -= 1 }
            let deadline = ContinuousClock.now + wait
            while mayReachApproval(state()) && ContinuousClock.now < deadline || landing() {
                try? await Task.sleep(for: .milliseconds(250))
            }
            // A page Connect My Computer opened, closed with no account signed in, takes back
            // what the tap turned on.
            NodeManager.shared.signInPageLeft(page)
            guard shown == 0 else { return }
            signInClosed(&sheet.wrappedValue, state: state(), router: router, over: app)
            let handedOn = ContinuousClock.now
            while case .approve? = sheet.wrappedValue, shown == 0, ContinuousClock.now < handedOn + .seconds(1) {
                try? await Task.sleep(for: .milliseconds(50))
            }
            // Handed to a Machines page that never came up: the sign-in goes.
            if case .approve? = sheet.wrappedValue, shown == 0 { SafariData.clear() }
        }
    }

    /// The sign-in page closed. With the iPhone still waiting and no other sheet or app in its
    /// place (a notification or link can open one), on to the Machines page, in the same
    /// browser, which keeps the sign-in: it stays until Done, for an app waiting too. Otherwise
    /// the sign-in goes.
    static func signInClosed(_ sheet: inout RootSheet?, state: NodeState, router: Router, over app: WebApp?) {
        if sheet == nil, router.openOrOpening?.id == app?.id, state == .awaitingApproval {
            sheet = .approve
        } else {
            SafariData.clear()
        }
    }
}

/// The browser data every Safari view of Ovenlight shares, the sign-in's included, and the one
/// gate a page's own Safari view opens through (`WebCoordinator.openExternally`). The data is
/// clean only once a clear has finished that began after any Safari view of Ovenlight's last
/// came on screen or left it. A page's Safari view opens only on clean data, and never while
/// Tailscale's sign-in or Machines page is up. A clear that hasn't finished by `timeout` leaves
/// the data as it was, and the pages waiting for it open nothing. The clears as each Safari
/// view goes keep the data tidy, but the gate counts on none of them.
@MainActor
enum SafariData {
    /// Bumped as any Safari view of Ovenlight's comes on screen or leaves it.
    private static var touched = 0
    /// `touched` as the latest clear that finished began.
    private static var clearedAt = -1
    static var isClean: Bool { clearedAt == touched }
    /// The latest clear, until it finishes or times out.
    private static var underWay: (id: Int, from: Int)?
    private static var clears = 0
    /// Page Safari views waiting for clean data.
    private static var waiting: [@MainActor (Bool) -> Void] = []
    /// While the sign-in that just closed may still hand on to the Machines page: the pages
    /// waiting start no clear (`TailscaleSheet.signInLeft`).
    static var holds = 0 { didSet { settle() } }
    static var timeout: Duration = .seconds(10)
    /// Tailscale sheets waiting for the clear under way (`whenSettled`).
    private static var settling: [@MainActor () -> Void] = []
    /// Clears the data and calls back once it's done. A test swaps it to finish when it likes, or never.
    static var clearData: @MainActor (@escaping @MainActor () -> Void) -> Void = { done in
        SFSafariViewController.DataStore.default.clearWebsiteData { Task { @MainActor in done() } }
    }

    static func touch() { touched += 1 }

    static func clear() {
        clears += 1
        let clear = (id: clears, from: touched)
        underWay = clear
        clearData {
            clearedAt = max(clearedAt, clear.from)
            if underWay?.id == clear.id { underWay = nil }
            settle()
            settled()
        }
        Task {
            try? await Task.sleep(for: timeout)
            guard underWay?.id == clear.id else { return }
            underWay = nil
            answer(false)
            settled()
        }
    }

    /// `go` once no clear is under way, at once if none is. A Tailscale sheet shows its page
    /// only then, so a clear a page's Safari view began as it closed takes nothing it signs in.
    static func whenSettled(_ go: @escaping @MainActor () -> Void) {
        settling.append(go)
        settled()
    }

    private static func settled() {
        guard underWay == nil else { return }
        let ready = settling
        settling = []
        ready.forEach { $0() }
    }

    /// `open` with true once the data is clean, at once if it is already. Starts a clear unless
    /// one under way began since the data was last touched. With false while a Tailscale sheet
    /// is up, or once the clear has timed out.
    static func whenClean(_ open: @escaping @MainActor (Bool) -> Void) {
        waiting.append(open)
        settle()
    }

    private static func settle() {
        guard !waiting.isEmpty, holds == 0 else { return }
        if TailscaleSheet.shown > 0 { return answer(false) }
        if isClean { return answer(true) }
        if underWay?.from != touched { clear() }
    }

    private static func answer(_ clean: Bool) {
        let answers = waiting
        waiting = []
        answers.forEach { $0(clean) }
    }
}

/// A web page in a Safari view inside Ovenlight, in a sheet (`SafariController`).
struct SafariView: UIViewControllerRepresentable {
    let url: URL
    var keepsSession = false

    /// At launch, before a page can raise a Safari view: a sign-in an earlier version, or a
    /// kill with the sign-in or Machines page up, left behind. Not while either is up again.
    static func forgetLeftoverTailscaleSession(sheet: RootSheet?) {
        switch sheet {
        case .login, .approve: return
        default: SafariData.clear()
        }
    }

    func makeUIViewController(context: Context) -> SafariController {
        SafariController(url: url, keepsSession: keepsSession)
    }

    func updateUIViewController(_ controller: SafariController, context: Context) {}
}

/// Every Safari view of Ovenlight's, a page's own included. They all share their browser data,
/// so each marks it touched as it comes on screen or leaves (`SafariData`), and clears the data
/// to forget a Tailscale sign-in made in it, to keep it tidy, once it has left the screen for
/// good: closed, or taken away with what it was presented over or sits in (an
/// app's cover or a sheet that goes). Only the sign-in page `keepsSession`, which
/// `TailscaleSheet` hands on to the Machines page or clears itself. A test fails if any other
/// code shows a web page in Safari.
final class SafariController: SFSafariViewController {
    let keepsSession: Bool
    /// On screen since it last forgot.
    private var shown = false

    init(url: URL, keepsSession: Bool = false) {
        self.keepsSession = keepsSession
        super.init(url: url, configuration: Configuration())
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        shown = true
        SafariData.touch()
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        SafariData.touch()
        guard isGoing else { return }
        shown = false
        if !keepsSession { SafariData.clear() }
    }

    /// It, or what it sits in or was presented over, is being dismissed or removed: not merely
    /// covered by something it presented.
    private var isGoing: Bool {
        var controller: UIViewController? = self
        while let current = controller {
            if current.isBeingDismissed || current.isMovingFromParent { return true }
            controller = current.parent ?? current.presentingViewController
        }
        return false
    }

    /// Let go some other way while it was on screen.
    deinit {
        guard shown else { return }
        let keepsSession = keepsSession
        Task { @MainActor in
            SafariData.touch()
            if !keepsSession { SafariData.clear() }
        }
    }
}

struct AppTile: View {
    @EnvironmentObject private var registry: AppRegistry
    @ObservedObject private var network = NetworkPath.shared
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let app: WebApp
    var namespace: Namespace.ID?
    /// Set when the app's machine isn't answering: the icon dims, or gets the copy's badge
    /// when the app opens as its copy, made then.
    var isOffline = false
    var copyMade: Date?
    /// Editing the Home Screen: a tap doesn't open the app.
    var isEditing = false

    var iconSize: CGFloat = 64

    var body: some View {
        VStack(spacing: HomeGridLayout.labelGap) {
            AppIconView(app: app, image: registry.icon(for: app), size: iconSize)
                .launchSource(for: app, in: namespace, iconSize: iconSize)
                .opacity(Self.dims(offline: isOffline, copyMade: copyMade) ? 0.5 : 1)
                .overlay(alignment: .topTrailing) {
                    if Self.badged(offline: isOffline, copyMade: copyMade) { OfflineBadge().offset(x: 4, y: -4) }
                }
                .shadow(color: .black.opacity(0.08), radius: 3, y: 1)
            label
                .font(.caption)
                .lineLimit(dynamicTypeSize.isAccessibilitySize ? 2 : 1)
                .multilineTextAlignment(.center)
                .foregroundStyle(.primary)
                .fixedSize(horizontal: false, vertical: true)
            if let owner = app.sharedBy {
                SharedByCaption(owner: owner).padding(.top, -HomeGridLayout.labelGap + 1)
            }
        }
        .frame(maxWidth: .infinity)
        .contentShape(Rectangle())
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(app.sharedBy.map { "\(app.name), \(ConnectionCopy.sharedBy($0))" } ?? app.name)
        .accessibilityValue([app.isNew ? "New" : nil, offlineValue].compactMap { $0 }.joined(separator: ", "))
        .accessibilityHint(isEditing ? "" : "Opens the app")
    }

    /// A tile that can't be reached and has no copy dims, with no badge; one with a copy keeps
    /// its color and gets the copy's clock. Either says which in words, to VoiceOver.
    static func dims(offline: Bool, copyMade: Date?) -> Bool { offline && copyMade == nil }
    static func badged(offline: Bool, copyMade: Date?) -> Bool { offline && copyMade != nil }

    /// The same words as the long-press preview's (`AppPreviewCard.badge`).
    private var offlineValue: String? {
        AppPreviewCard.badge(offline: isOffline, copyMade: copyMade, phoneOffline: !network.isSatisfied)
    }

    /// The name, after a blue dot while the app is new, as the Home Screen marks newly
    /// installed apps. The dot is inline text, so the label keeps its height.
    private var label: Text {
        guard app.isNew else { return Text(app.name) }
        return Text(Image(systemName: "circle.fill")).font(.system(size: 7)).foregroundStyle(.blue).baselineOffset(1)
            + Text("\u{2009}") + Text(app.name)
    }
}

/// The lifted card a long press shows: the app, bigger, with where it lives, and what its
/// tile's badge means when it carries one.
struct AppPreviewCard: View {
    let app: WebApp
    let icon: UIImage?
    var badge: String?

    /// What the tile's look means, in words: it opens as its copy, made then, or its computer
    /// can't be reached, or the phone is offline. Nil for a tile that shows nothing.
    static func badge(offline: Bool, copyMade: Date?, phoneOffline: Bool, now: Date = .now) -> String? {
        guard offline else { return nil }
        return copyMade.map { ConnectionCopy.opensCopy($0, now: now) } ?? noCopy(phoneOffline: phoneOffline)
    }

    /// An offline tile with no copy: the phone is offline, or else its computer can't be reached.
    static func noCopy(phoneOffline: Bool) -> String { phoneOffline ? ConnectionCopy.offlineStatus : ConnectionCopy.cantBeReached }

    var body: some View {
        VStack(spacing: 16) {
            AppIconView(app: app, image: icon, size: 88)
            VStack(spacing: 3) {
                Text(app.name)
                    .font(.headline)
                Text(app.sharedBy.map(ConnectionCopy.sharedBy) ?? app.host)
                    .font(.footnote)
                    .foregroundStyle(Color.secondaryText)
                if let badge {
                    Text(badge)
                        .font(.footnote)
                        .foregroundStyle(Color.secondaryText)
                }
            }
            .multilineTextAlignment(.center)
        }
        .padding(.vertical, 28)
        .padding(.horizontal, 36)
        .frame(minWidth: 240)
        .background(Color(.systemBackground))
    }
}

struct AddAppView: View {
    static let insecureWarning = "Ovenlight only opens secure addresses that start with https."
    @EnvironmentObject private var registry: AppRegistry
    @EnvironmentObject private var node: NodeManager
    @EnvironmentObject private var router: Router
    @Environment(\.dismiss) private var dismiss
    @State private var text = ""
    /// Add was tapped with an address that isn't on the owner's own computers.
    @State private var refused = false
    @FocusState private var focused: Bool

    /// The owner's tailnet, the only place Add App opens apps from. Nil until they sign in.
    private var ownerSuffix: String? { node.ownerEnabled ? node.owner.magicDNSSuffixSeen : nil }
    private var isInsecure: Bool { text.trimmingCharacters(in: .whitespaces).lowercased().hasPrefix("http://") }

    var body: some View {
        NavigationStack {
            Form {
                if let ownerSuffix {
                    Section {
                        TextField("Address", text: $text, prompt: Text(verbatim: "my-app.\(ownerSuffix)"))
                            // A field with a prompt passes neither its title nor a name to VoiceOver.
                            .accessibilityLabel("Address")
                            .keyboardType(.URL)
                            .textContentType(.URL)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .submitLabel(.done)
                            .focused($focused)
                            .onSubmit(add)
                            .onChange(of: text) { refused = false }
                            .announcing(isInsecure ? Self.insecureWarning : nil)
                    } footer: {
                        FormFooter {
                            if isInsecure {
                                ProblemLabel(Self.insecureWarning)
                            } else if refused {
                                ProblemLabel(AppAddress.notYourComputer)
                            } else {
                                Text("Ovenlight fetches the app’s name and icon from its web manifest. Each app gets its own private storage.")
                            }
                        }
                    }
                    .ovenlightRows()
                } else {
                    Section {
                        Text(AppAddress.beforeConnected(ownerEnabled: node.ownerEnabled, state: node.state))
                        if case .needsLogin(let url) = node.state {
                            Button("Sign In to Your Computers") { router.present(.login(url)) }
                        } else if node.state == .awaitingApproval {
                            Button(ConnectionCopy.approveDevice) { router.present(.approve) }
                        }
                    }
                    .ovenlightRows()
                }
            }
            .ovenlightGroupedBackground()
            .navigationTitle("Add App")
            .navigationBarTitleDisplayMode(.inline)
            // Add App is for owner mode, which shows it: it goes with it.
            .onChange(of: node.ownerEnabled) { if !node.ownerEnabled { dismiss() } }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                if ownerSuffix != nil {
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Add", action: add).disabled(AppAddress.url(from: text, completingWith: ownerSuffix) == nil)
                    }
                }
            }
            .onAppear { focused = true }
        }
        .presentationDetents([.medium, .large])
        .sensoryFeedback(.success, trigger: registry.apps.count) { old, new in new > old }
    }

    private func add() {
        guard let url = AppAddress.url(from: text, ownerSuffix: ownerSuffix) else {
            refused = AppAddress.url(from: text, completingWith: ownerSuffix) != nil
            // The refusal shows under the field, away from VoiceOver's focus.
            if refused { AccessibilityNotification.Announcement(AppAddress.notYourComputer).post() }
            return
        }
        let listed = Set(registry.apps.map(\.id))
        let app = registry.add(url: url)
        // One already here opens instead.
        if listed.contains(app.id) { return router.open(app) }
        // An app discovery already found (one removed, then added back) joins it at once.
        Task { await registry.mergeDiscovered(node.discovered) }
        dismiss()
    }
}

struct SettingsView: View {
    @EnvironmentObject private var node: NodeManager
    @EnvironmentObject private var registry: AppRegistry
    @EnvironmentObject private var router: Router
    @EnvironmentObject private var lock: LockManager
    @Environment(\.dismiss) private var dismiss
    @AppStorage(LockManager.lockAfterKey) private var lockAfterSeconds = LockManager.defaultLockAfter
    @ObservedObject private var pilotLight = PilotLightStore.shared
    @ObservedObject private var push = PushRegistration.shared
    @Environment(\.dynamicTypeSize) private var typeSize
    /// Stop Using My Own Computers with apps to remove asks first.
    @State private var confirming = false
    @State private var mail: MailDraft?
    @State private var showingPrivacyPolicy = false
    /// Five taps on Version show the build, until Settings closes.
    @State private var versionTaps = 0
    @Environment(\.openURL) private var openURL

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    // The menu's value would be cut short at the largest sizes; a page of its own has the room.
                    if typeSize.isAccessibilitySize {
                        lockAfterPicker.pickerStyle(.navigationLink)
                    } else {
                        lockAfterMenu
                    }
                } footer: {
                    FormFooter {
                        if lock.noPasscode {
                            Text("Ovenlight can’t lock until this \(ConnectionCopy.device) has a passcode. Set one in the Settings app.")
                        } else {
                            Text("How long Ovenlight can stay in the background before it locks, if at all.")
                        }
                    }
                }
                .ovenlightRows()
                // The picker is the row's own control, read once by VoiceOver, not as a value beside a label.
                .labeledContentStyle(.automatic)
                SharedSettingsSections()
                if node.ownerEnabled {
                    Section {
                        if signedIn {
                            NavigationLink { YourComputersView(signOut: stopUsingMyOwnComputers) } label: {
                                LabeledContent {
                                    Text(computersSummary)
                                } label: {
                                    computersLabel
                                }
                            }
                        } else if case .needsLogin(let url) = node.state {
                            Button("Sign In to Your Computers") { router.present(.login(url)) }
                        } else {
                            LabeledContent {
                                Text(node.summary)
                            } label: {
                                computersLabel
                            }
                            if node.state == .awaitingApproval {
                                Button(ConnectionCopy.approveDevice) { router.present(.approve) }
                            }
                            if node.state.offersReconnect(signedIn: signedIn) {
                                Button("Reconnect") { Task { await node.owner.restart() } }
                            }
                        }
                        // While no account is signed in, "Use My Own Computers" can still be taken back.
                        if !signedIn {
                            Button {
                                if registry.apps.contains(where: { !$0.isShared && $0.discovered }) {
                                    OwnerRemoval.ask($confirming)
                                } else {
                                    stopUsingMyOwnComputers()
                                }
                            } label: {
                                Label { Text("Stop Using My Own Computers") } icon: {
                                    SettingsSymbol(systemName: "rectangle.portrait.and.arrow.right", color: .gray)
                                }
                            }
                        }
                    }
                    .ovenlightRows()
                    .ownerRemovalConfirmation($confirming, signedIn: false) { stopUsingMyOwnComputers() }
                }
                // Kept while Apple still tries to charge, which StoreKit lists with no purchase.
                if Self.showsPilotLight(ownerEnabled: node.ownerEnabled, subscribed: pilotLight.transaction != nil || pilotLight.isLapsing) {
                    Section {
                        NavigationLink { PilotLightView() } label: {
                            LabeledContent {
                                // A payment problem waits for the computers' read, as the screen's does.
                                if let value = PilotLightCopy.settingsRow(active: pilotLight.isActive,
                                                                          lapsing: pilotLight.isLapsing && !pilotLight.looking,
                                                                          notificationsOff: push.denied,
                                                                          computerHasIt: pilotLight.computerHasIt) {
                                    Text(value)
                                }
                            } label: {
                                Label { Text("Pilot Light") } icon: {
                                    SettingsSymbol(systemName: "flame.fill", color: .orange)
                                }
                            }
                        }
                    }
                    .ovenlightRows()
                }
                Section {
                    Button { mail = .contactUs() } label: {
                        Label { Text("Contact Us") } icon: {
                            SettingsSymbol(systemName: "envelope.fill", color: .blue)
                        }
                    }
                    // A Button, as its neighbours are: a Link row draws its own full-width separator.
                    Button { openURL(AppLinks.writeReview) } label: {
                        Label { Text("Rate Ovenlight") } icon: {
                            SettingsSymbol(systemName: "star.fill", color: .yellow)
                        }
                    }
                    Button { showingPrivacyPolicy = true } label: {
                        Label { Text("Privacy Policy") } icon: {
                            SettingsSymbol(systemName: "hand.raised.fill", color: .gray)
                        }
                    }
                    NavigationLink { AcknowledgementsView() } label: {
                        Label { Text("Acknowledgements") } icon: {
                            SettingsSymbol(systemName: "doc.text.fill", color: .gray)
                        }
                    }
                } header: {
                    FormHeader { Text("Support") }
                } footer: {
                    // The address, for a phone whose Contact Us opens no mail app.
                    FormFooter { Text(verbatim: "Or email \(AppLinks.supportEmail).").textSelection(.enabled) }
                }
                .tint(.primary)
                .ovenlightRows()
                Section {
                    LabeledContent("Version", value: Bundle.versionString(Bundle.main.infoDictionary ?? [:], build: versionTaps >= 5))
                        .contentShape(Rectangle())
                        .onTapGesture { versionTaps += 1 }
                }
                .ovenlightRows()
            }
            .ovenlightGroupedBackground()
            .mailComposer($mail)
            .sheet(isPresented: $showingPrivacyPolicy) { SafariView(url: AppLinks.privacyPolicy).ignoresSafeArea() }
            .navigationTitle("Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
            }
        }
    }

    private var lockAfterPicker: some View {
        Picker(selection: Binding(get: { lockAfterSeconds }, set: { seconds in Task { await lock.setLockAfter(seconds) } })) {
            ForEach(Self.lockAfterChoices, id: \.seconds) { Text($0.name).tag($0.seconds) }
        } label: {
            lockAfterLabel
        }
    }

    /// The picker in a menu of the row's own: a menu picker draws its value in the system's
    /// secondary label, under 4.5:1 on the light rows, whatever color it's given.
    private var lockAfterMenu: some View {
        Menu {
            lockAfterPicker.pickerStyle(.inline)
        } label: {
            LabeledContent {
                HStack(spacing: 4) {
                    Text(lockAfterName)
                    Image(systemName: "chevron.up.chevron.down").font(.footnote.weight(.medium))
                        .accessibilityHidden(true)
                }
                .foregroundStyle(Color.secondaryText)
            } label: {
                lockAfterLabel
            }
        }
        // A menu tints its label with the accent; the rows' labels are the primary color.
        .tint(.primary)
        // Named as the picker was, its choice the value: a menu reads its whole label as its name.
        .accessibilityLabel(Text("Require \(lock.biometry.name)"))
        .accessibilityValue(Text(lockAfterName))
    }

    private var lockAfterName: String {
        Self.lockAfterChoices.first { $0.seconds == lockAfterSeconds }?.name ?? ""
    }

    private var lockAfterLabel: some View {
        Label { Text("Require \(lock.biometry.name)") } icon: {
            SettingsSymbol(systemName: lock.biometry.symbol, color: .green)
        }
    }

    private static let lockAfterChoices: [(name: String, seconds: Int)] = [
        ("Immediately", 0), ("After 1 Minute", 60), ("After 5 Minutes", 300), ("After 15 Minutes", 900), ("Off", LockManager.off),
    ]

    /// Your Computers opens its page while an account is signed in, node up or not, and Stop
    /// Using My Own Computers shows before one.
    private var signedIn: Bool { node.ownerSignedIn }

    /// Pilot Light stays in Settings while this phone holds a subscription, signed in to its
    /// computers or not: signing out leaves the way to manage it where the tap was.
    static func showsPilotLight(ownerEnabled: Bool, subscribed: Bool) -> Bool { ownerEnabled || subscribed }

    private var computersSummary: String { Self.computersSummary(node.owner) }

    private var computersLabel: some View {
        Label { Text("Your Computers") } icon: {
            SettingsSymbol(systemName: "desktopcomputer", color: .indigo)
        }
    }

    /// The Your Computers row's value, one line beside its name at the default size on the
    /// smallest phones: the node's summary, or a word or two for an error or a lockout the page
    /// says whole.
    static func computersSummary(_ node: MembershipNode) -> String {
        switch node.state {
        case .failed: SharingList.notConnected
        case .ready where node.isLockedOut: "Locked Out"
        default: node.summary
        }
    }

    /// Sign Out and Stop Using My Own Computers, one action (see `NodeManager.disableOwner`).
    private func stopUsingMyOwnComputers() {
        Task { await node.disableOwner() }
        dismiss()
    }
}

/// A signed-in owner's computers: the connection's details, the one restart that works when
/// it says Connected and carries nothing, and Sign Out. The only place Settings names Tailscale.
struct YourComputersView: View {
    @EnvironmentObject private var node: NodeManager
    @EnvironmentObject private var router: Router
    @Environment(\.dismiss) private var dismiss
    /// Settings' own Sign Out, which closes Settings too.
    let signOut: () -> Void
    @State private var confirming = false

    var body: some View {
        Form {
            Section {
                LabeledContent("Status", value: node.summary)
                if let account = node.status?.account {
                    LabeledContent("Tailscale Account", value: account.loginName)
                }
                if let tailnet = node.status?.tailnet?.name, !tailnet.isEmpty {
                    LabeledContent("Tailnet", value: tailnet)
                }
                LabeledContent("This \(ConnectionCopy.device)", value: node.deviceName)
            }
            .ovenlightRows()
            if node.state == .awaitingApproval {
                Section {
                    Button(ConnectionCopy.approveDevice) { router.present(.approve) }
                }
                .ovenlightRows()
            }
            if node.state.offersReconnect(signedIn: true) {
                Section {
                    Button("Reconnect") { Task { await node.owner.restart() } }
                } footer: {
                    FormFooter {
                        Text("Restarts this \(ConnectionCopy.device)’s connection to your computers. Try it if an app won’t open and its computer is awake and online.")
                    }
                }
                .ovenlightRows()
            }
            Section {
                Button("Sign Out", role: .destructive) { OwnerRemoval.ask($confirming) }
            }
            .ovenlightRows()
        }
        .ovenlightGroupedBackground()
        .ownerRemovalConfirmation($confirming, signedIn: true) { signOut() }
        .navigationTitle("Your Computers")
        .navigationBarTitleDisplayMode(.inline)
        // Signed out, or asked to sign in again, there's no account to show, and Settings'
        // row has gone back to its sign-in.
        .onChange(of: node.ownerSignedIn) { _, signedIn in
            if !signedIn { dismiss() }
        }
    }
}

extension Bundle {
    /// The version and its build, as the support mails carry them.
    var versionString: String { Self.versionString(infoDictionary ?? [:], build: true) }

    /// The version, and its build when `build`: Settings' Version row leaves it out until asked.
    static func versionString(_ info: [String: Any], build: Bool) -> String {
        let version = info["CFBundleShortVersionString"] as? String ?? "?"
        return build ? "\(version) (\(info["CFBundleVersion"] as? String ?? "?"))" : version
    }
}
