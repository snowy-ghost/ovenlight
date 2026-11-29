import CoreImage.CIFilterBuiltins
import ImageIO
import LocalAuthentication
import os
import SwiftUI

/// Face ID (or the passcode) before creating an invite, removing a guest or their device, moving a
/// device or turning off Ovenlight's lock. An iPhone with no passcode has nothing to ask for, and
/// Ovenlight already opens without one there (see `LockManager`).
@MainActor
enum OwnerAuth {
    /// The prompt is up. It makes Ovenlight inactive, which is no reason for the privacy
    /// cover over the sheet that asked.
    private(set) static var isAsking = false
    /// Face ID or the passcode, for `reason`; tests replace it.
    static var evaluate: (String) async throws -> Bool = {
        try await LAContext().evaluatePolicy(.deviceOwnerAuthentication, localizedReason: $0)
    }

    /// One prompt at a time: a second tap while it's up asks nothing and does nothing, so a
    /// change shows it's under way only once the owner said yes.
    static func confirm(_ reason: String) async -> Bool {
        guard !isAsking else { return false }
        isAsking = true
        defer {
            isAsking = false
            OverlayPresenter.ownerAuthEnded()
        }
        do {
            return try await evaluate(reason)
        } catch {
            return LockManager.isPasscodeNotSet(error)
        }
    }
}

/// The launcher menu's entries for sharing: Join with Invite for everyone, and People &
/// Sharing (every app at once) for an owner whose connectors Ovenlight found.
struct LauncherShareMenuItems: View {
    @EnvironmentObject private var node: NodeManager
    @EnvironmentObject private var registry: AppRegistry
    @EnvironmentObject private var router: Router

    var body: some View {
        Button { router.present(.join(JoinRequest())) } label: {
            Label(ConnectionCopy.joinWithInvite, systemImage: "person.badge.plus")
        }
        if node.ownerIsConnected, registry.apps.contains(where: { !$0.isShared && $0.discovered }) {
            Button { router.present(.sharing) } label: { Label("People & Sharing", systemImage: "person.2") }
        }
    }
}

/// None of the owner's computers answered, and why, where a list would be.
struct SharingProblemView: View {
    let problem: String?

    var body: some View {
        ContentUnavailableView {
            Label("No Computers Answered", systemImage: "desktopcomputer.trianglebadge.exclamationmark")
        } description: {
            FormFooter { Text(problem ?? "Your computers may be asleep or offline. Wake one, or run ovenlight doctor on it.") }
        }
        .ovenlightRows()
    }
}

/// A failure in a sharing list's row or footer.
struct ProblemLabel: View {
    let text: String
    init(_ text: String) { self.text = text }

    var body: some View {
        Label(text, systemImage: "exclamationmark.triangle.fill").labelStyle(.warning)
    }
}

/// Why a typed name waits, said to VoiceOver as it shows, as the errors beside it are. An
/// `error`, which its screen says itself, shows first, and `otherwise` while the name is fine.
struct NameProblemLabel<Otherwise: View>: View {
    let name: String
    var error: String?
    @ViewBuilder var otherwise: Otherwise

    var body: some View {
        if let error {
            ProblemLabel(error)
        } else if let problem = ConnectionCopy.nameProblem(name) {
            ProblemLabel(problem)
                .onAppear { Announcer.post(AttributedString(problem)) }
                .announcing(problem)
        } else {
            otherwise
        }
    }
}

extension NameProblemLabel where Otherwise == EmptyView {
    init(name: String, error: String? = nil) { self.init(name: name, error: error) { EmptyView() } }
}

/// The words for group invites and moving a device, on the owner's sharing screens.
enum SharingCopy {
    /// What makes an app shareable on its computer. It asks there who the app is for, which the
    /// phone doesn't know, so it names no one.
    static func shareCommand(_ slug: String) -> String { "ovenlight share \(slug)" }
    /// Under the Keep Warm command, for an app only its owner keeps a copy of.
    static func starterCopyFooter(_ app: String) -> String {
        "With Pilot Light, a personal invite shows a copy of \(app) while your computer sleeps, until the person can join. A group link waits for your computer."
    }
    static let inviteGroup = "Invite a Group"
    static let groupName = "Group name"
    static let groupNamePrompt = "Family chat"
    /// The Share page's footer, naming group links where the computer offers them.
    static func shareFooter(groups: Bool) -> String {
        groups ? "A personal invite works once, on one phone, for 7 days. A group link lets up to 10 phones join within 3 days. Guests reach only this app."
            : "Each invite is a link that works once, on one phone, for 7 days. Guests reach only this app."
    }
    static let groupFooter = "One link for up to 10 phones, for 3 days. Each person types their name as they join. Anyone with the link can join, so share it only in a chat you trust."
    static func groupPlaces(_ places: Int) -> String { "For up to \(places) phones." }
    static func groupResult(appName: String) -> String {
        "Anyone with the link can join without your approval and reaches only \(appName). Share it only in a chat you trust."
    }

    /// An open invite's row: whom it's for, then what it is and when it expires, or why the
    /// connector canceled a group link.
    static func inviteTitle(_ invite: AdminInvite) -> String { invite.group ? invite.to : "For \(invite.to)" }
    static func inviteDetail(_ invite: AdminInvite, now: Date = .now) -> String {
        if let why = invite.canceledWhy { return "Canceled: \(why)." }
        let kind = invite.group ? "Group, \(invite.joined) of \(invite.places) joined" : invite.review == true ? "Review invite" : "Unused"
        return "\(kind), \(invite.expires > now ? "expires" : "expired") \(invite.expiresIn(now: now))"
    }

    /// Whether a removal of these guest records leaves copies on their phones: one of their
    /// apps keeps copies for everyone.
    static func keepsCopies(_ guests: [AdminGuest], apps: [AdminApp]) -> Bool {
        let slugs = Set(guests.map(\.app))
        return apps.contains { $0.guestsKeepCopies && slugs.contains($0.slug) }
    }

    /// What removing someone from one app does, which with guests' copies on includes the
    /// copy their phone keeps until Ovenlight next connects on it.
    static func removal(_ who: String, from app: String, copies: Bool) -> String {
        let devices = "Each of their devices is also removed from your Tailscale network unless it has another of your apps."
        guard copies else { return "\(who) can’t open \(app) anymore, on any device. \(devices)" }
        return "\(who) can’t open \(app) anymore. \(keptCopies) \(devices)"
    }

    /// The menu item and screen lock's words for removing someone from one app, on its page as
    /// on theirs: "Remove Sam" alone is removal from every app.
    static func remove(_ who: String, from app: String?) -> String { "Remove \(who) from \(app ?? "the app")" }

    /// The confirmation's title for `remove`, in title case as alert titles are.
    static func removeTitle(_ who: String, from app: String?) -> String { "Remove \(who) from \(app ?? "the App")?" }

    /// Removing someone from every app.
    static func removal(_ who: String, copies: Bool) -> String {
        guard copies else { return "\(who) can’t open your apps anymore, on any device, and their devices are removed from your Tailscale network." }
        return "\(who) can’t open your apps anymore, and their devices are removed from your Tailscale network. \(keptCopies)"
    }

    /// Removing one of someone's devices.
    static func removal(deviceOf who: String, copies: Bool) -> String {
        "\(who) can’t open your apps on this device anymore, and it’s removed from your Tailscale network."
            + (copies ? " It keeps its saved copy until Ovenlight next connects on it, 30 days at most." : "")
    }

    private static let keptCopies = "Each of their phones keeps its saved copy until Ovenlight next connects on it, 30 days at most."

    /// What a removal adds when the people removed joined through `links` group links still
    /// open, which the connector cancels with it. Nothing for none.
    static func groupLinksCanceled(_ links: Int) -> String {
        switch links {
        case 0: ""
        case 1: " The group link they joined with is canceled, so no one else can join with it."
        default: " The group links they joined with are canceled, so no one else can join with them."
        }
    }

    static let cancelReviewTitle = "Cancel the Review Invite?"
    /// What a removal adds when the person has unused invites, to `app` alone when it names one;
    /// a review invite is said so, as canceling it alone is.
    static func invitesCanceled(review: Bool, to app: String? = nil) -> String {
        " Their unused invites\(app.map { " to \($0)" } ?? "") are canceled too." + (review ? " " + cancelReview : "")
    }

    /// The same, when removing the person from `app` (named `appName`), or from every app,
    /// cancels an open invite.
    static func invitesCanceled(_ guests: AdminGuestList?, person: String, app: String? = nil, appName: String? = nil) -> String {
        guard let guests, guests.hasOpenInvites(person, app: app) else { return "" }
        return invitesCanceled(review: guests.hasOpenInvites(person, app: app, review: true), to: appName)
    }
    static let cancelReview = "A review under way needs this invite. Once it’s canceled, the reviewer can’t join."
    static let thisIsSomeoneElse = "This Is Someone Else…"
    static let someoneElse = "Someone Else"
    static let someoneYouShareWith = "Someone You Share With"
    static let someoneNew = "Someone New"
    /// Why a typed name waits: `listed` when the person is among those to choose, `where` the list is.
    static func namesakeWarning(_ namesake: GuestPerson, listed: Bool, where place: String) -> String {
        listed
            ? "\(namesake.name) is already in the list \(place). Choose them there, or use a name that tells them apart, like \(namesake.name) L."
            : "\(namesake.name) already has an invite. Use a name that tells them apart, like \(namesake.name) L."
    }
    /// The name typed for a device's move is its own person's, who has the device, not an invite.
    static func ownNameWarning(_ person: GuestPerson) -> String {
        "\(person.name) already has this device. To move it to another \(person.name), use a name that tells them apart, like \(person.name) L."
    }
    static let move = "Move"
    /// A guest device as the owner knows it: whose it is, and when it joined when they have
    /// several. Its name in the network is random, and would say nothing.
    static func device(of person: String, joined: Date?, titled: Bool = false) -> String {
        let device = "\(person)’s \(titled ? "Device" : "device")"
        return joined.map { "\(device) from \($0.formatted(.dateTime.month(.abbreviated).day()))" } ?? device
    }
    /// "Joined Oct 14, 2026" for each of a person's devices, by when it joined. Two that joined
    /// the same day would read alike, so those also say the time.
    static func joinedLabels(_ joined: [Date], calendar: Calendar = .current) -> [String] {
        let date = Date.FormatStyle(date: .abbreviated, time: .omitted, locale: calendar.locale ?? .current, calendar: calendar, timeZone: calendar.timeZone)
        let time = Date.FormatStyle(date: .omitted, time: .shortened, locale: calendar.locale ?? .current, calendar: calendar, timeZone: calendar.timeZone)
        let days = Dictionary(grouping: joined) { $0.formatted(date) }.mapValues(\.count)
        return joined.map { at in
            let day = at.formatted(date)
            return "Joined " + (days[day]! > 1 ? "\(day), \(at.formatted(time))" : day)
        }
    }
    static func moveTitle(_ device: String) -> String { "Who Uses \(device)?" }
    /// The move sheet's footer, for moving `deviceID` from `person` to `target` (nil for
    /// someone new). The connector keeps the person when their only device ever, removed
    /// records included, moves to someone new: a rename, so the apps keep what it did.
    static func moveFooter(_ device: String, deviceID: String, of person: GuestPerson, to target: GuestPerson?,
                           in list: AdminGuestList) -> String {
        let only = Set(list.guests.filter { $0.person == person.id }.map(\.deviceId)) == [deviceID]
        switch (only, target) {
        case (true, nil):
            return "\(device) moves with all its apps. Apps see the new name from now on, and keep what was done on this device."
        case (true, let target?):
            return "\(device) moves with all its apps. Apps see \(target.name) from now on. What was done in an app on this device stays behind."
        case (false, _):
            return "\(device) moves with all its apps. Apps see the new person from now on. What was done in an app as \(person.name) stays with \(person.name)."
        }
    }
}

/// The owner's controls for their connectors: apps and who they're shared with, and
/// feedback. Admin credentials never leave the machines; Ovenlight asks each connector
/// over the owner's own node.
struct SharingList: View {
    @EnvironmentObject private var registry: AppRegistry
    @EnvironmentObject private var router: Router
    @ObservedObject private var sharing = OwnerSharing.shared
    @ObservedObject private var pilotLight = PilotLightStore.shared
    @ObservedObject private var node = NodeManager.shared
    @State private var showingPricing = false
    @AppStorage(FeedbackInbox.seenKey) private var feedbackSeenUntil: Double = 0

    /// The Not Connected card's step, as the launcher's card has it: Sign In Again while the node
    /// asks for a sign-in, the Machines page while it waits for approval, progress while it's on
    /// its way, Try Again for a node that's off or failed, and for a stuck one, which only
    /// reopening Ovenlight gets past, how to do that. Nil once it's connected.
    enum NotConnectedStep: Equatable {
        case signIn(URL), approve, connecting, tryAgain, stuck

        /// On its way, the card says Connecting with the spinner alone, as Settings and Set Up
        /// do: the no-network symbol and the line that explains being disconnected would read
        /// as a failure there.
        var title: String { self == .connecting ? ConnectionCopy.connecting : SharingList.notConnected }
        var explains: Bool { self != .connecting }
    }

    static let notConnected = "Not Connected"

    static func notConnectedStep(_ state: NodeState) -> NotConnectedStep? {
        switch state {
        case .needsLogin(let url): .signIn(url)
        case .awaitingApproval: .approve
        case .starting, .connecting, .retrying: .connecting
        case .failed where state.isStuck: .stuck
        case .idle, .failed: .tryAgain
        case .ready: nil
        }
    }

    private var feedbackCount: Int { FeedbackInbox.unseen(sharing.machines.flatMap(\.feedback), seenUntil: feedbackSeenUntil) }
    private var peopleCount: Int { sharing.machines.reduce(0) { $0 + GuestPerson.all($1.guests.guests).count } }

    private func notConnectedButton(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) { Text(title).font(.body.weight(.semibold)).frame(maxWidth: .infinity) }
            .buttonStyle(.ovenlightProminent)
            .buttonBorderShape(.capsule)
            .controlSize(.large)
            .padding([.horizontal, .bottom], 16)
    }

    var body: some View {
        List {
            if !sharing.isAvailable {
                // Try Again sits below the view rather than in its actions, where a list row
                // pushes the symbol out of the card.
                let step = Self.notConnectedStep(node.state)
                VStack(spacing: 0) {
                    ContentUnavailableView {
                        if step?.explains ?? true {
                            Label(step?.title ?? Self.notConnected, systemImage: "network.slash")
                        } else {
                            // The style the view gives a Label's title.
                            WholeWords(step?.title ?? Self.notConnected).font(.title2.bold())
                        }
                    } description: {
                        if step?.explains ?? true { FormFooter { Text("Ovenlight needs to be connected to your computers to manage sharing.") } }
                    }
                    switch step {
                    case .signIn(let url):
                        // In place of this sheet, as Add App's sign-in goes.
                        notConnectedButton("Sign In Again") { router.present(.login(url)) }
                    case .approve:
                        notConnectedButton("Open Machines Page") { router.present(.approve) }
                    case .connecting:
                        // The title says it.
                        ProgressView()
                            .controlSize(.large)
                            .padding(.bottom, 16)
                            .accessibilityHidden(true)
                    case .tryAgain:
                        notConnectedButton("Try Again") { Task { await node.owner.restart() } }
                    case .stuck:
                        // Under Not Connected, the stuck card's words with the title that says what "it" is.
                        Text(ConnectionCopy.stuck)
                            .font(.subheadline)
                            .foregroundStyle(Color.secondaryText)
                            .multilineTextAlignment(.center)
                            .padding([.horizontal, .bottom], 16)
                    case nil:
                        EmptyView()
                    }
                }
                .ovenlightRows()
            } else if sharing.machines.isEmpty {
                if sharing.isLoading {
                    HStack { Spacer(); ProgressView(); Spacer() }.listRowBackground(Color.clear)
                } else {
                    SharingProblemView(problem: sharing.problem)
                }
            }
            ForEach(sharing.machines) { machine in
                Section {
                    ForEach(machine.apps) { app in
                        NavigationLink {
                            SharingAppView(machineID: machine.id, slug: app.slug)
                        } label: {
                            SharingAppRow(app: app, connected: sharing.isAvailable)
                        }
                    }
                } header: {
                    FormHeader { Text(sharing.machines.count > 1 ? machine.title(computers: pilotLight.computers) : "Apps") }
                } footer: {
                    FormFooter {
                        if let problem = machine.problem { ProblemLabel(problem) }
                    }
                }
                .ovenlightRows()
            }
            if !sharing.machines.isEmpty {
                Section {
                    if peopleCount > 0 {
                        NavigationLink {
                            SharingPeopleList()
                        } label: {
                            LabeledContent {
                                Text("\(peopleCount)")
                            } label: {
                                SharingSymbolRow(title: "People", systemImage: "person.2")
                            }
                        }
                    }
                    NavigationLink {
                        FeedbackInbox()
                    } label: {
                        LabeledContent {
                            if feedbackCount > 0 { Text("\(feedbackCount)") }
                        } label: {
                            SharingSymbolRow(title: "Feedback", systemImage: "exclamationmark.bubble")
                        }
                    }
                } footer: {
                    FormFooter {
                        if let tagged = Self.taggedDevices(sharing.machines) {
                            // The link opens Tailscale's pricing in a sheet, as Settings opens the privacy policy.
                            Text(LocalizedStringKey("\(tagged) [Learn More](\(AppLinks.tailscalePricing.absoluteString))"))
                                .environment(\.openURL, OpenURLAction { _ in
                                    showingPricing = true
                                    return .handled
                                })
                        }
                    }
                }
                .ovenlightRows()
            }
        }
        .ovenlightGroupedBackground()
        .navigationTitle("People & Sharing")
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await sharing.refresh(apps: registry.apps) }
        .task { await sharing.refresh(apps: registry.apps) }
        .animation(.default, value: sharing.machines)
        .sheet(isPresented: $showingPricing) { SafariView(url: AppLinks.tailscalePricing).ignoresSafeArea() }
    }

    /// How many of the tailnet's tagged devices, which Tailscale's plans count, the owner's
    /// shareable apps and guests' devices take. Nil before a connector has counted them.
    static func taggedDevices(_ machines: [OwnerSharing.Machine]) -> String? {
        let counts = machines.compactMap(\.guests.taggedDevices)
        guard let all = counts.map(\.tailnet).max() else { return nil }
        let used = min(counts.reduce(0) { $0 + $1.apps + $1.guests }, all)
        guard used > 0 else { return nil }
        let share = used < all ? "\(used) of the \(all) tagged devices" : used == 1 ? "the only tagged device" : "all \(all) tagged devices"
        return "Your shareable apps and your guests’ devices use \(share) in your Tailscale network. Tailscale’s plans include a set number and charge for more."
    }
}

/// A row with a symbol in place of an app's icon: the symbol centred in the icon's column and
/// the same gap, so its title starts where the apps' names do.
private struct SharingSymbolRow: View {
    let title: String
    let systemImage: String

    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: systemImage)
                .foregroundStyle(Color.ember)
                // At least the icon's width: the largest sizes outgrow it.
                .frame(minWidth: AdminAppIcon.size)
                .accessibilityHidden(true)
            Text(title)
        }
    }
}

struct SharingAppRow: View {
    let app: AdminApp
    /// While not connected the list is the last one read: it keeps who has each app, and says
    /// nothing of whether the app can be reached now.
    let connected: Bool

    var body: some View {
        HStack(spacing: 12) {
            AdminAppIcon(app: app)
            VStack(alignment: .leading, spacing: 2) {
                Text(app.name)
                Text(Self.summary(app, connected: connected)).font(.caption).foregroundStyle(Color.secondaryText)
            }
            .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
        }
        .accessibilityElement(children: .combine)
    }

    static func summary(_ app: AdminApp, connected: Bool) -> String {
        let people = !app.shareable ? "Only you" : app.guests == 0 ? "No one yet" : app.guests == 1 ? "1 person" : "\(app.guests) people"
        guard connected else { return people }
        return "\(app.online ? "Online" : ConnectionCopy.cantBeReached) · \(people)"
    }
}

/// A connector's app with its icon from the Home Screen, or a plain tile when it isn't there.
struct AdminAppIcon: View {
    static let size: CGFloat = 36
    let app: AdminApp
    @EnvironmentObject private var registry: AppRegistry

    var body: some View {
        let local = registry.apps.first { !$0.isShared && Discovery.normalizedHost($0.host) == app.host }
        let tile = local ?? WebApp(name: app.name, startURL: URL(string: app.url ?? "https://\(app.slug).invalid/")!)
        AppIconView(app: tile, image: local.flatMap(registry.icon(for:)), size: Self.size)
    }
}

/// One app: share it, and see and remove the people it's shared with.
struct SharingAppView: View {
    let machineID: String
    let slug: String

    @EnvironmentObject private var registry: AppRegistry
    @ObservedObject private var sharing = OwnerSharing.shared
    /// The composer gets the machine and app as they were when it opened, so no refresh can
    /// empty it while it shows an invite's link, which is shown only once.
    @State private var composing: Composing?
    @State private var removing: GuestPerson?
    /// A review invite, which a stray swipe would cancel with the review under way.
    @State private var cancelingReview: AdminInvite?
    @State private var error: String?
    /// The Remove or Cancel Invite under way, said in the bar while the rows' actions wait for it.
    @State private var working: String?
    @AppStorage(FeedbackInbox.seenKey) private var feedbackSeenUntil: Double = 0

    private var machine: OwnerSharing.Machine? { sharing.machines.first { $0.id == machineID } }

    private var removalTitle: String { removing.map { SharingCopy.removeTitle($0.name, from: app?.name) } ?? "" }

    private func removalMessage(_ person: GuestPerson) -> String {
        SharingCopy.removal(person.name, from: app?.name ?? "the app", copies: app?.guestsKeepCopies == true)
            + SharingCopy.groupLinksCanceled(openGroups(person).count)
            + SharingCopy.invitesCanceled(machine?.guests, person: person.id, app: slug, appName: app?.name ?? "the app")
    }

    /// The group links still open that `person` joined this app through.
    private func openGroups(_ person: GuestPerson) -> [AdminInvite] {
        machine?.guests.openGroups(of: person.guests.filter { $0.app == slug }) ?? []
    }
    private var app: AdminApp? { machine?.apps.first { $0.slug == slug } }

    struct Composing: Identifiable {
        let target: InviteComposer.Target
        let machine: OwnerSharing.Machine
        let app: AdminApp
        var id: String { target.id }
    }

    private func compose(_ target: InviteComposer.Target) {
        if let machine, let app { composing = Composing(target: target, machine: machine, app: app) }
    }

    var body: some View {
        List {
            // Above everything, so a failed Cancel or Remove says so even when the app or its
            // computer is gone from the list.
            if let error = error ?? machine?.problem {
                Section { ProblemLabel(error) }
                    .ovenlightRows()
            }
            if let app, let machine {
                let people = GuestPerson.all(machine.guests.guests.filter { $0.app == slug })
                let invites = (machine.guests.invites + machine.guests.groupInvites)
                    .filter { $0.app == slug && ($0.state == AdminInvite.sent || $0.canceledWhy != nil) }
                let feedback = FeedbackInbox.unseen(machine.feedback.filter { $0.app == slug }, seenUntil: feedbackSeenUntil)
                Section {
                    if app.shareable {
                        Button { compose(.anyone) } label: {
                            Label("Share \(app.name)…", systemImage: "square.and.arrow.up")
                        }
                    } else {
                        Text("\(app.name) is only for you.")
                    }
                } footer: {
                    FormFooter {
                        if app.shareable {
                            VStack(alignment: .leading, spacing: 8) {
                                Text(SharingCopy.shareFooter(groups: machine.guests.offersGroupInvites))
                                if app.guestsKeepCopies {
                                    Text("Guests’ phones keep a saved copy of \(app.name), with what each of them opened, for when your computer is asleep.")
                                } else if app.keepWarm == "owner" {
                                    // Not for off, which the owner chose: the command would turn their own copy back on.
                                    VStack(alignment: .leading, spacing: 4) {
                                        // A personal invite's starter copy goes out while its computer has Pilot Light (mailbox.go).
                                        Text("Only you keep a saved copy of \(app.name) for when your computer is asleep. To let guests keep one too, run this on its computer:")
                                        Text(verbatim: "ovenlight publish --slug \(app.slug) --keep-warm everyone")
                                            .font(.footnote.monospaced())
                                            .textSelection(.enabled)
                                        Text(SharingCopy.starterCopyFooter(app.name))
                                    }
                                }
                            }
                        } else {
                            VStack(alignment: .leading, spacing: 4) {
                                Text("To share it, run this on its computer:")
                                Text(verbatim: SharingCopy.shareCommand(app.slug))
                                    .font(.footnote.monospaced())
                                    .textSelection(.enabled)
                            }
                        }
                    }
                }
                .ovenlightRows()
                if app.shareable {
                    Section {
                        if people.isEmpty {
                            Text("No one yet").foregroundStyle(Color.secondaryText)
                        }
                        ForEach(people) { person in
                            NavigationLink {
                                SharingPersonView(machineID: machine.id, personID: person.id)
                            } label: {
                                GuestPersonRow(name: person.name, detail: person.summary(since: machine.guests.openedSince))
                            }
                            .swipeActions {
                                if working == nil {
                                    // Not destructive, so the row stays while the confirmation asks.
                                    Button("Remove") { removing = person }
                                        .tint(.red)
                                    Button("Add Device") { compose(.person(person)) }.tint(.accentColor)
                                }
                            }
                            .contextMenu {
                                if working == nil {
                                    Button("Add a Device for \(person.name)", systemImage: "plus.rectangle.on.rectangle") { compose(.person(person)) }
                                    Button(SharingCopy.remove(person.name, from: app.name), systemImage: "person.fill.xmark", role: .destructive) { removing = person }
                                }
                            }
                        }
                    } header: {
                        FormHeader { Text("People") }
                    }
                    .ovenlightRows()
                    if !invites.isEmpty {
                        Section {
                            ForEach(invites) { invite in
                                GuestPersonRow(name: SharingCopy.inviteTitle(invite), detail: SharingCopy.inviteDetail(invite))
                                    .swipeActions {
                                        if working == nil, invite.state == AdminInvite.sent, invite.review == true {
                                            // Not destructive, so the row stays while the owner answers.
                                            Button("Cancel Invite") { cancelingReview = invite }
                                                .tint(.red)
                                        } else if working == nil, invite.state == AdminInvite.sent {
                                            Button("Cancel Invite", role: .destructive) { Task { await cancel(invite) } }
                                        }
                                    }
                            }
                        } header: {
                            FormHeader { Text("Active Invites") }
                        } footer: {
                            // Only sent invites swipe; a canceled group link stays listed until it expires.
                            if invites.contains(where: { $0.state == AdminInvite.sent }) {
                                FormFooter {
                                    Text("Swipe an invite to cancel it.")
                                }
                            }
                        }
                        .ovenlightRows()
                    }
                }
                Section {
                    NavigationLink {
                        FeedbackInbox(only: (machine.id, slug))
                    } label: {
                        LabeledContent {
                            if feedback > 0 { Text("\(feedback)") }
                        } label: {
                            Label("Feedback", systemImage: "exclamationmark.bubble")
                        }
                    }
                }
                .ovenlightRows()
            } else if let problem = sharing.problem {
                SharingProblemView(problem: problem)
            } else {
                ContentUnavailableView("App Not Found", systemImage: "questionmark.app")
                    .ovenlightRows()
            }
        }
        .ovenlightGroupedBackground()
        .navigationTitle(app?.name ?? "App")
        .announcing(error)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if let working { ToolbarItem(placement: .topBarTrailing) { WorkingIndicator(working) } }
        }
        // A failed change's words go as the refresh starts: a refresh that fails says so itself.
        .refreshable {
            error = nil
            await sharing.refresh(apps: registry.apps)
        }
        .task { await sharing.refreshIfStale(apps: registry.apps) }
        .sheet(item: $composing) { InviteComposer(machine: $0.machine, app: $0.app, target: $0.target) }
        .alert(removalTitle, isPresented: Binding(
            get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing) { person in
            Button("Cancel", role: .cancel) {}
            Button("Remove", role: .destructive) { Task { await remove(person) } }
        } message: { person in
            Text(removalMessage(person))
        }
        .alert(SharingCopy.cancelReviewTitle, isPresented: Binding(get: { cancelingReview != nil }, set: { if !$0 { cancelingReview = nil } }),
               presenting: cancelingReview) { invite in
            Button("Keep", role: .cancel) {}
            Button("Cancel Invite", role: .destructive) { Task { await cancel(invite) } }
        } message: { _ in
            Text(SharingCopy.cancelReview)
        }
    }

    private func remove(_ person: GuestPerson) async {
        guard working == nil, await OwnerAuth.confirm(SharingCopy.remove(person.name, from: app?.name)) else { return }
        await change("Removing") { try await $0.removeGuest(person, app: slug).errors?.first }
    }

    private func cancel(_ invite: AdminInvite) async {
        await change("Canceling") { client in
            _ = try await client.cancelInvite(invite.id)
            return nil
        }
    }

    /// One change at a time: its error, or none, then the page as it is now.
    private func change(_ label: String, _ work: (AdminClient) async throws -> String?) async {
        guard let machine, working == nil else { return }
        guard let client = sharing.client(for: machine) else {
            error = AdminError.unreachable.message
            return
        }
        working = label
        defer {
            working = nil
            client.session.finishTasksAndInvalidate()
        }
        do {
            error = try await work(client)
        } catch {
            self.error = AdminError.message(for: error)
        }
        await sharing.refresh(apps: registry.apps)
    }
}

/// Who to invite, then the invite itself.
struct InviteComposer: View {
    /// Someone new or already shared with (`.anyone`), or another device for one person.
    enum Target: Identifiable {
        case anyone
        case person(GuestPerson)
        var id: String { if case .person(let p) = self { "person/\(p.id)" } else { "anyone" } }
    }

    let machine: OwnerSharing.Machine
    let app: AdminApp
    var target: Target = .anyone

    @EnvironmentObject private var registry: AppRegistry
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var groupName = ""
    @State private var working = false
    @State private var failure: Failure?
    @State private var result: AdminShareResult?
    @FocusState private var focused: Bool

    /// Why Create failed, with the form and the words it was for. An edit on its form clears it,
    /// so editing back doesn't bring it back, and one that answers after an edit or from the
    /// other form never shows.
    private struct Failure {
        let message: String
        let group: Bool
        let typed: String
    }

    private func error(group: Bool = false) -> String? {
        guard let failure, failure.group == group, failure.typed == (group ? groupName : name) else { return nil }
        return failure.message
    }

    private var trimmed: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var groupLabel: String { groupName.trimmingCharacters(in: .whitespacesAndNewlines) }

    private var choices: [GuestPerson] { GuestPerson.invitable(in: machine.guests) }

    /// Someone already shared with who has the typed name.
    private var namesake: GuestPerson? { GuestPerson.namesake(of: trimmed, in: machine.guests) }

    /// Why Create waits, under the name, while an error isn't showing there instead.
    private var namesakeWarning: String? {
        guard let namesake, error() == nil else { return nil }
        return SharingCopy.namesakeWarning(namesake, listed: choices.contains { $0.id == namesake.id }, where: "below")
    }

    var body: some View {
        if let result {
            InviteResultView(result: result, appName: app.name)
        } else {
            NavigationStack {
                Form {
                    if case .person(let person) = target {
                        Section {
                            LabeledContent(person.name, value: person.devices)
                        } footer: {
                            FormFooter {
                                footer("The invite adds a phone for \(person.name): \(app.name) sees one person on all of them. It works once, on one phone, for 7 days.")
                            }
                        }
                        .ovenlightRows()
                    } else {
                        newPerson
                            .ovenlightRows()
                        if !choices.isEmpty {
                            Section {
                                ForEach(choices) { person in
                                    // The whole row is the button. Add a Device is an action, in the
                                    // ember, dimmed with the names while an invite is made; Invited
                                    // and the device count are statuses.
                                    let adds = person.guests.contains { $0.app == app.slug }
                                    Button { Task { await create(person) } } label: {
                                        LabeledContent {
                                            Text(adds ? "Add a Device" : person.guests.isEmpty ? "Invited" : person.devices)
                                                .foregroundStyle(adds && !working ? Color.ember : Color.secondaryText)
                                        } label: {
                                            Text(person.name)
                                        }
                                    }
                                    // The name stays in the label colour.
                                    .tint(.primary)
                                    .disabled(working)
                                }
                            } header: {
                                FormHeader { Text("Someone You’ve Shared With") }
                            } footer: {
                                FormFooter {
                                    Text("Choose someone here and your apps see them as one person, on every device.")
                                }
                            }
                            .ovenlightRows()
                        }
                        if machine.guests.offersGroupInvites {
                            Section {
                                NavigationLink { groupForm } label: { Label(SharingCopy.inviteGroup, systemImage: "person.3") }
                                    .disabled(working)
                            }
                            .ovenlightRows()
                        }
                    }
                }
                .ovenlightGroupedBackground()
                .navigationTitle("Share \(app.name)")
                .announcing(error() ?? error(group: true))
                .announcing(namesakeWarning)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() }.disabled(working) }
                    ToolbarItem(placement: .confirmationAction) {
                        if working {
                            WorkingIndicator("Creating the invite")
                        } else if case .person(let person) = target {
                            Button("Create") { Task { await create(person) } }
                        } else {
                            Button("Create") { Task { await create() } }
                                .disabled(InviteLink.guestName(name) == nil || namesake != nil)
                        }
                    }
                }
                .onAppear { if case .anyone = target { focused = true } }
            }
            .presentationDetents(choices.isEmpty ? [.medium] : [.large])
            // A swipe meanwhile would lose the link, which shows once.
            .interactiveDismissDisabled(working)
            // From the first tap, and while a Create that failed says why.
            .holdingLinks(working || failure != nil)
        }
    }

    private var newPerson: some View {
        Section {
            TextField("Their name, like Sam", text: $name)
                // Once a name is typed, VoiceOver would read only the name.
                .accessibilityLabel("Name")
                .textContentType(.name)
                .textInputAutocapitalization(.words)
                .autocorrectionDisabled()
                .submitLabel(.done)
                .focused($focused)
                .onChange(of: name) { if failure?.group == false { failure = nil } }
                .onSubmit { Task { await create() } }
        } header: {
            FormHeader { Text("Someone New") }
        } footer: {
            FormFooter {
                if let namesakeWarning {
                    Label(namesakeWarning, systemImage: "person.2.fill")
                        .labelStyle(.warning)
                } else {
                    footer("\(trimmed.isEmpty ? "They see" : "\(trimmed) sees") this name on the invite, and \(app.name) knows them by it. You send the invite yourself next, by message or QR code. It works once, on one phone, for 7 days.")
                }
            }
        }
    }

    private var groupForm: some View {
        Form {
            Section {
                TextField(SharingCopy.groupName, text: $groupName, prompt: Text(SharingCopy.groupNamePrompt))
                    // A field with a prompt passes neither its title nor a name to VoiceOver.
                    .accessibilityLabel(SharingCopy.groupName)
                    .submitLabel(.done)
                    .onChange(of: groupName) { if failure?.group == true { failure = nil } }
                    .onSubmit { Task { await create(group: true) } }
            } footer: {
                FormFooter {
                    footer(SharingCopy.groupFooter, group: true)
                }
            }
            .ovenlightRows()
        }
        .ovenlightGroupedBackground()
        .navigationTitle(SharingCopy.inviteGroup)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                if working {
                    WorkingIndicator("Creating the invite")
                } else {
                    Button("Create") { Task { await create(group: true) } }
                        .disabled(InviteLink.guestName(groupName) == nil)
                }
            }
        }
    }

    /// The error, or why Create waits for another name.
    @ViewBuilder private func footer(_ text: String, group: Bool = false) -> some View {
        NameProblemLabel(name: group ? groupName : name, error: error(group: group)) { Text(text) }
    }

    /// Invites someone new by name, or, given a person, someone already shared with, or a
    /// group by its label.
    private func create(_ person: GuestPerson? = nil, group: Bool = false) async {
        failure = nil
        let typed = group ? groupName : name
        func fail(_ message: String) { failure = Failure(message: message, group: group, typed: typed) }
        let who = group ? groupLabel : person?.name ?? trimmed
        guard person != nil || InviteLink.guestName(who) != nil, group || person != nil || namesake == nil, !working else { return }
        // Not even Face ID while the phone's own connection is down: nothing could reach the
        // computer. One that is up, retrying the computers that didn't answer, may reach it.
        guard NodeManager.shared.owner.state == .ready || NodeManager.shared.owner.state.isRetrying else {
            fail(ConnectionCopy.notConnected)
            return
        }
        guard await OwnerAuth.confirm("Share \(app.name) with \(who)") else { return }
        working = true
        defer { working = false }
        guard let client = OwnerSharing.shared.client(for: machine) else {
            fail(AdminError.unreachable.message)
            return
        }
        defer { client.session.finishTasksAndInvalidate() }
        do {
            let shared = if group {
                try await client.createGroupInvite(groupLabel, app: app.slug)
            } else if let person {
                try await client.createInvite(person: person.id, app: app.slug)
            } else {
                try await client.createInvite(to: trimmed, app: app.slug)
            }
            withAnimation { result = shared }
            Task { await OwnerSharing.shared.refresh(apps: registry.apps) }
        } catch {
            fail(AdminError.message(for: error))
        }
    }
}

/// A fresh invite: its code for in person, and the link to send. This is the link's only
/// showing, so until it's sent or copied, closing asks first and a swipe doesn't close.
struct InviteResultView: View {
    let result: AdminShareResult
    let appName: String
    /// Made once: each tap here draws the view again.
    private let code: UIImage?
    @Environment(\.dismiss) private var dismiss
    @State private var copied = false
    @State private var sent = false
    @State private var confirmingClose = false

    init(result: AdminShareResult, appName: String) {
        self.result = result
        self.appName = appName
        code = result.link.flatMap(QRCode.image(for:))
    }

    private var invite: AdminInvite { result.invite }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 20) {
                    VStack(spacing: 6) {
                        Text("Invite for \(invite.to)")
                            .font(.display(.title2))
                            .accessibilityAddTraits(.isHeader)
                        Text("\(invite.group ? SharingCopy.groupPlaces(invite.places) : "Works once.") Expires \(invite.expiresIn()), at \(invite.expires.formatted(date: .omitted, time: .shortened)).")
                            .font(.subheadline)
                            .foregroundStyle(Color.secondaryText)
                    }
                    .multilineTextAlignment(.center)
                    if let code {
                        Image(uiImage: code)
                            .interpolation(.none)
                            .resizable()
                            .scaledToFit()
                            .padding(16)
                            .background(Color.white, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                            .overlay(RoundedRectangle(cornerRadius: 20, style: .continuous).strokeBorder(Color.primary.opacity(0.08)))
                            .frame(maxWidth: 260)
                            .accessibilityLabel("Invite code")
                        Text("In person: they scan this with their phone’s camera.")
                            .font(.footnote)
                            .foregroundStyle(Color.secondaryText)
                            .multilineTextAlignment(.center)
                    }
                    VStack(spacing: 10) {
                        // A button rather than a ShareLink, so however it's activated, VoiceOver
                        // included, the link counts as sent once the share sheet says it went.
                        Button {
                            share()
                        } label: {
                            Label("Send Invite", systemImage: "square.and.arrow.up")
                                .font(.headline)
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.ovenlightProminent)
                        .buttonBorderShape(.capsule)
                        .controlSize(.large)
                        Button {
                            // A live credential: this iPhone only, and gone once the invite expires.
                            UIPasteboard.general.setItems([["public.utf8-plain-text": result.link ?? ""]],
                                                          options: [.localOnly: true, .expirationDate: invite.expires])
                            copied = true
                            sent = true
                            AccessibilityNotification.Announcement("Copied").post()
                        } label: {
                            Label(copied ? "Copied" : "Copy Link", systemImage: copied ? "checkmark" : "doc.on.doc")
                                .fontWeight(.semibold)
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        .buttonBorderShape(.capsule)
                        .controlSize(.large)
                        .sensoryFeedback(.success, trigger: copied)
                    }
                    Text(invite.group ? SharingCopy.groupResult(appName: appName)
                         : "\(invite.to) can join without your approval and reaches only \(appName). Until it’s used, the link works like a key, so send it privately.")
                        .font(.footnote)
                        .foregroundStyle(Color.secondaryText)
                        .multilineTextAlignment(.center)
                }
                .padding(24)
            }
            .ovenlightGroupedBackground()
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { if sent { dismiss() } else { confirmingClose = true } }
                }
            }
            .alert("Close Without Sending?", isPresented: $confirmingClose) {
                Button("Keep", role: .cancel) {}
                Button("Close", role: .destructive) { dismiss() }
            } message: {
                Text("This link won’t show again. The invite stays open until it expires, and you can cancel it in People & Sharing.")
            }
        }
        .interactiveDismissDisabled(!sent)
        .holdingLinks(!sent)
    }

    /// The share sheet for the invite's message, over this sheet.
    private func share() {
        var top = OverlayPresenter.pageWindow?.rootViewController
        while let presented = top?.presentedViewController { top = presented }
        let sheet = Self.shareSheet(for: result.message, subject: "\(appName) in Ovenlight") { sent = true }
        top?.present(sheet, animated: true)
    }

    /// `sent` runs only once a way to send it was used: a sheet canceled leaves the link unsent.
    static func shareSheet(for message: String, subject: String, sent: @escaping () -> Void) -> UIActivityViewController {
        let sheet = UIActivityViewController(activityItems: [InviteMessage(message: message, subject: subject)], applicationActivities: nil)
        // Copy Link, under Send Invite, copies the link with its local-only and expiry options.
        sheet.excludedActivityTypes = [.copyToPasteboard]
        sheet.completionWithItemsHandler = { _, completed, _, _ in if completed { sent() } }
        return sheet
    }
}

/// An invite's message, with the subject an email of it takes.
private final class InviteMessage: NSObject, UIActivityItemSource {
    let message: String
    let subject: String

    init(message: String, subject: String) {
        self.message = message
        self.subject = subject
    }

    func activityViewControllerPlaceholderItem(_ controller: UIActivityViewController) -> Any { message }
    func activityViewController(_ controller: UIActivityViewController, itemForActivityType type: UIActivity.ActivityType?) -> Any? { message }
    func activityViewController(_ controller: UIActivityViewController, subjectForActivityType type: UIActivity.ActivityType?) -> String { subject }
}

enum QRCode {
    private static let context = CIContext()

    static func image(for text: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 10, y: 10)),
              let cgImage = context.createCGImage(output, from: output.extent) else { return nil }
        return UIImage(cgImage: cgImage)
    }
}

/// Notes and screenshots people sent from Ovenlight, newest first, across machines.
struct FeedbackInbox: View {
    /// One app's feedback only: its machine and slug.
    var only: (machineID: String, slug: String)?

    @EnvironmentObject private var registry: AppRegistry
    @ObservedObject private var sharing = OwnerSharing.shared
    @StateObject private var shots = ScreenshotCache()
    @AppStorage(FeedbackInbox.seenKey) private var seenUntil: Double = 0

    /// The newest feedback an inbox has shown, as seconds since 1970: the counts show only
    /// what came after it. The connector has no read marks to keep.
    static let seenKey = "feedbackSeenUntil"

    /// How many of `items` came after what an inbox last showed.
    nonisolated static func unseen(_ items: [AdminFeedback], seenUntil: Double) -> Int {
        items.filter { $0.at.timeIntervalSince1970 > seenUntil }.count
    }

    /// The mark once an inbox has shown `shown`: its newest item, unless feedback it leaves
    /// out (other apps', in one app's inbox) from before that newest came after the mark,
    /// which no one has seen yet. Newer feedback stays counted either way.
    nonisolated static func seenUntil(_ seenUntil: Double, showing shown: [AdminFeedback], leavingOut others: [AdminFeedback]) -> Double {
        guard let newest = shown.map(\.at.timeIntervalSince1970).max(), newest > seenUntil,
              unseen(others.filter { $0.at.timeIntervalSince1970 <= newest }, seenUntil: seenUntil) == 0 else { return seenUntil }
        return newest
    }

    private var all: [(OwnerSharing.Machine, AdminFeedback)] { sharing.machines.flatMap { m in m.feedback.map { (m, $0) } } }

    private func isShown(_ entry: (OwnerSharing.Machine, AdminFeedback)) -> Bool {
        only == nil || (entry.0.id == only?.machineID && entry.1.app == only?.slug)
    }

    private var items: [(OwnerSharing.Machine, AdminFeedback)] {
        all.filter(isShown).sorted { $0.1.at > $1.1.at }
    }

    var body: some View {
        List {
            if items.isEmpty {
                ContentUnavailableView {
                    Label("No Feedback Yet", systemImage: "exclamationmark.bubble")
                } description: {
                    FormFooter { Text("People send it with Send Feedback in an open app’s menu.") }
                }
                .ovenlightRows()
            }
            ForEach(items, id: \.1.id) { machine, item in
                NavigationLink {
                    FeedbackDetail(machine: machine, item: item, shots: shots)
                } label: {
                    HStack(alignment: .top, spacing: 12) {
                        thumbnail(machine, item)
                        VStack(alignment: .leading, spacing: 4) {
                            Text(item.note.isEmpty ? "Screenshot only" : item.note)
                                .lineLimit(3)
                                .foregroundStyle(item.note.isEmpty ? Color.secondaryText : .primary)
                            Text(meta(item, on: machine))
                                .font(.caption)
                                .foregroundStyle(Color.secondaryText)
                        }
                    }
                    .padding(.vertical, 2)
                }
            }
            .ovenlightRows()
        }
        .ovenlightGroupedBackground()
        .navigationTitle("Feedback")
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await sharing.refresh(apps: registry.apps) }
        .onChange(of: items.first?.1.at, initial: true) {
            let mark = Self.seenUntil(seenUntil, showing: items.map(\.1), leavingOut: all.filter { !isShown($0) }.map(\.1))
            if mark != seenUntil { seenUntil = mark }
        }
    }

    @ViewBuilder
    private func thumbnail(_ machine: OwnerSharing.Machine, _ item: AdminFeedback) -> some View {
        if item.hasScreenshot {
            Group {
                if let image = shots.image(item.id, .thumbnail) {
                    Image(uiImage: image).resizable().scaledToFill()
                } else {
                    Rectangle().fill(Color(.secondarySystemFill))
                }
            }
            .frame(width: 44, height: 72)
            .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 6, style: .continuous).strokeBorder(Color.primary.opacity(0.08)))
            .task { await shots.load(item.id, .thumbnail, from: machine) }
        }
    }

    /// Who sent `item`, as its row says: "You" for the owner. A group joiner types their own
    /// name, so one that reads as "You" is marked as a guest's.
    nonisolated static func who(_ item: AdminFeedback) -> String {
        guard item.isFromGuest else { return "You" }
        return GuestPerson.sameName(item.from, "You") ? "\(item.from) (guest)" : item.from
    }

    private func meta(_ item: AdminFeedback, on machine: OwnerSharing.Machine) -> String {
        let app = machine.apps.first { $0.slug == item.app }?.name ?? item.app
        return "\(Self.who(item)) · \(app) · \(item.at.formatted(.relative(presentation: .named)))"
    }
}

private struct FeedbackDetail: View {
    let machine: OwnerSharing.Machine
    let item: AdminFeedback
    @ObservedObject var shots: ScreenshotCache
    /// Each Try Again, so the page's own load runs again and goes with the page.
    @State private var attempt = 0

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if !item.note.isEmpty {
                    Text(item.note).font(.body).textSelection(.enabled)
                }
                VStack(alignment: .leading, spacing: 4) {
                    Text("From \(item.from)\(item.isFromGuest ? " (guest)" : "")")
                    if let device = item.device, !device.isEmpty { Text(device) }
                    Text(item.at.formatted(date: .abbreviated, time: .shortened))
                    if let page = item.pageUrl, !page.isEmpty {
                        Text(page).lineLimit(2).textSelection(.enabled)
                    }
                }
                .font(.footnote)
                .foregroundStyle(Color.secondaryText)
                if item.hasScreenshot {
                    if shots.failed(item.id, .screen) {
                        VStack(alignment: .leading, spacing: 8) {
                            Text("Couldn’t load the screenshot.")
                                .font(.footnote)
                                .foregroundStyle(Color.secondaryText)
                            Button("Try Again") { attempt += 1 }
                        }
                    } else if let image = shots.image(item.id, .screen) ?? shots.image(item.id, .thumbnail) {
                        // The list's thumbnail, the same shape, until the sharp one arrives.
                        Image(uiImage: image)
                            .resizable()
                            .scaledToFit()
                            .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                            .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Color.primary.opacity(0.08)))
                            .accessibilityLabel("Screenshot")
                    } else {
                        ProgressView().frame(maxWidth: .infinity, minHeight: 200)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(16)
        }
        .ovenlightGroupedBackground()
        .navigationTitle(machine.apps.first { $0.slug == item.app }?.name ?? item.app)
        .navigationBarTitleDisplayMode(.inline)
        .task(id: attempt) { await shots.load(item.id, .screen, from: machine) }
        // Screen-sized images are big: only the open one is kept.
        .onDisappear { shots.drop(item.id, .screen) }
    }
}

/// Screenshots fetched from the connectors, kept while the inbox is open: small for the
/// list, the most recent `maxThumbnails` of them, and screen-sized for the one open only,
/// never at full size.
@MainActor
final class ScreenshotCache: ObservableObject {
    /// The most pixels on the long side: a row's thumbnail, and the largest screen, rounded up.
    enum Size: Int {
        case thumbnail = 240
        case screen = 3000
    }

    /// A row whose thumbnail went fetches it again as it scrolls back into view.
    static let maxThumbnails = 60

    private struct Key: Hashable {
        var id: String
        var size: Size
    }

    @Published private var images: [Key: UIImage] = [:]
    /// The last try to fetch or decode each of these failed.
    @Published private var failures: Set<Key> = []
    /// Oldest first.
    private var thumbnails: [Key] = []
    private var loading: Set<Key> = []
    /// The pages waiting on each load under way that another page started, each by its own key:
    /// whether it went, marked the moment it's cancelled, and its wait.
    private var waiting: [Key: [UUID: (gone: OSAllocatedUnfairLock<Bool>, wait: CheckedContinuation<Void, Never>)]] = [:]
    /// A screenshot's bytes from its computer, nil when they couldn't be fetched.
    private let fetch: (String, OwnerSharing.Machine) async -> Data?

    init(fetch: @escaping (String, OwnerSharing.Machine) async -> Data? = ScreenshotCache.screenshot) {
        self.fetch = fetch
    }

    private static func screenshot(_ id: String, from machine: OwnerSharing.Machine) async -> Data? {
        guard let client = OwnerSharing.shared.client(for: machine) else { return nil }
        defer { client.session.finishTasksAndInvalidate() }
        return try? await client.screenshot(id)
    }

    func image(_ id: String, _ size: Size) -> UIImage? { images[Key(id: id, size: size)] }

    func failed(_ id: String, _ size: Size) -> Bool { failures.contains(Key(id: id, size: size)) }

    func drop(_ id: String, _ size: Size) {
        images[Key(id: id, size: size)] = nil
    }

    func load(_ id: String, _ size: Size, from machine: OwnerSharing.Machine) async {
        let key = Key(id: id, size: size)
        guard images[key] == nil else { return }
        // A page that asks while another's load is out waits on it, for as long as it stays open,
        // and fetches it itself if that load ended with its page: only an open page's load marks
        // a failure.
        while loading.contains(key) {
            await endOfLoad(key)
            guard !Task.isCancelled, images[key] == nil, !failures.contains(key) else { return }
        }
        loading.insert(key)
        failures.remove(key)
        defer {
            loading.remove(key)
            waiting.removeValue(forKey: key)?.values.forEach { $0.wait.resume() }
        }
        let data = await fetch(id, machine)
        let image = await Task.detached(operation: { data.flatMap { Screenshot.image(from: $0, maxPixels: size.rawValue) } }).value
        // A page that went cancels its load, whose fetch may have ended with it: nothing failed,
        // and nothing kept unless an open page waits on it.
        guard !Task.isCancelled || image != nil && waiting[key]?.values.contains(where: { !$0.gone.withLock { $0 } }) == true else { return }
        guard let image else {
            failures.insert(key)
            return
        }
        store(image, for: key)
    }

    /// Returns once the load of `key` under way ends, or once the caller is cancelled.
    private func endOfLoad(_ key: Key) async {
        let waiter = UUID()
        let gone = OSAllocatedUnfairLock(initialState: false)
        await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                if Task.isCancelled { continuation.resume() } else { waiting[key, default: [:]][waiter] = (gone, continuation) }
            }
        } onCancel: {
            // Gone at once, wherever the cancel came from: the load can end before this page's
            // task runs again, and keeps nothing for a page that went.
            gone.withLock { $0 = true }
            Task { @MainActor [weak self] in self?.waiting[key]?.removeValue(forKey: waiter)?.wait.resume() }
        }
    }

    private func store(_ image: UIImage, for key: Key) {
        switch key.size {
        case .screen:
            images = images.filter { $0.key.size != .screen }
        case .thumbnail:
            thumbnails.removeAll { $0 == key }
            thumbnails.append(key)
            if thumbnails.count > Self.maxThumbnails { images[thumbnails.removeFirst()] = nil }
        }
        images[key] = image
    }
}

enum Screenshot {
    /// Decodes an image no larger than `maxPixels` on its long side without making the
    /// full-size bitmap first: a guest chooses what the connector stores.
    static func image(from data: Data, maxPixels: Int) -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary) else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixels,
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary).map { UIImage(cgImage: $0) }
    }
}
