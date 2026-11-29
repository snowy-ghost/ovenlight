import AVFoundation
import SwiftUI
import VisionKit

/// What the join sheet opens with: an invite from a link, or nothing yet (the "Join with
/// Invite" entry, which takes a pasted link or a scanned code).
struct JoinRequest: Identifiable {
    let id = UUID()
    var invite: Result<InviteLink, InviteLink.ParseError>?

    init(url: URL) {
        do {
            invite = .success(try InviteLink.parse(url))
        } catch {
            invite = .failure(error)
        }
    }

    init(invite: Result<InviteLink, InviteLink.ParseError>? = nil) {
        self.invite = invite
    }
}

/// The whole join, in one sheet: find the invite, confirm it, then follow it through
/// joining and the claim. Nothing in it names the network underneath.
struct JoinFlowView: View {
    @State var request: JoinRequest
    /// Whether this phone can scan a code. A test sets it, as the simulator has no camera.
    static var canScan = DataScannerViewController.isSupported
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var guests = GuestManager.shared

    /// Cancel while leaving abandons a join that hasn't started: no invite yet, one that can't be
    /// used, or one not yet joined (`offersCancel(phase:alreadyAdded:)`). Done otherwise.
    private var offersCancel: Bool {
        guard case .success(let invite) = request.invite else { return true }
        let added = if case .alreadyAdded = guests.preflight(invite) { true } else { false }
        return Self.offersCancel(phase: guests.phase(for: invite), alreadyAdded: added)
    }

    private var cancelLabel: String {
        guard case .success(let invite) = request.invite else { return "Cancel" }
        return Self.cancelLabel(phase: guests.phase(for: invite))
    }

    /// A failed join waits for Try Again, and a taken name for another, so their button only
    /// closes the sheet: the page's Stop Joining gives the invite up.
    static func cancelLabel(phase: JoinPhase?) -> String {
        switch phase {
        case .failed, .nameTaken: "Close"
        default: "Cancel"
        }
    }

    /// Cancel before a join runs, or after it stopped (failed, or a group name taken), when
    /// leaving gives it up. Once it runs Done only closes the sheet: the join goes on, and the
    /// page's own Stop Joining stops it. An app already here, or joined, has nothing to give up.
    static func offersCancel(phase: JoinPhase?, alreadyAdded: Bool) -> Bool {
        switch phase {
        case nil: !alreadyAdded
        case .failed, .nameTaken: true
        case .joining, .claiming, .joined: false
        }
    }

    var body: some View {
        NavigationStack {
            Group {
                switch request.invite {
                case nil:
                    InviteEntryView { request.invite = $0 }
                case .failure(let error):
                    ContentUnavailableView {
                        Label {
                            Text("Can’t Use This Invite").font(.display(.title2))
                                .accessibilityAddTraits(.isHeader)
                        } icon: {
                            Image(systemName: "exclamationmark.circle")
                        }
                    } description: {
                        FormFooter { Text(error.message) }
                    } actions: {
                        Button { request.invite = nil } label: { Text("Try Another Invite").font(.headline) }
                            .buttonStyle(.ovenlightProminent)
                            .buttonBorderShape(.capsule)
                            .controlSize(.large)
                    }
                case .success(let invite):
                    JoinInviteView(invite: invite, close: { dismiss() })
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .ovenlightGroupedBackground()
            .toolbar {
                if offersCancel {
                    ToolbarItem(placement: .cancellationAction) { Button(cancelLabel) { dismiss() } }
                } else {
                    ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
                }
            }
            .navigationBarTitleDisplayMode(.inline)
        }
        .presentationDetents([.large])
    }
}

/// Paste the link or scan its code.
private struct InviteEntryView: View {
    let found: (Result<InviteLink, InviteLink.ParseError>) -> Void

    @EnvironmentObject private var lock: LockManager
    @State private var text = ""
    @State private var error: String?
    @State private var scanning = false
    @State private var pasteboard = InvitePasteboard()

    /// Even with the camera refused: the scanner then says where to allow it.
    private var canScan: Bool { JoinFlowView.canScan }

    private var typed: Bool { !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    @ViewBuilder
    private var quickPaths: some View {
        PasteButton(payloadType: String.self) { strings in
            guard let pasted = strings.first else { return }
            Task { @MainActor in
                pasteboard.pasted(pasted)
                use(pasted)
            }
        }
        .buttonBorderShape(.capsule)
        // The system draws its label white, as on the store's controls: the ember dark enough
        // for that (`PilotLightView.storeTint`).
        .tint(PilotLightView.storeTint)
        if canScan {
            Button { scanning = true } label: {
                Label("Scan Invite Code", systemImage: "qrcode.viewfinder")
                    .font(.body.weight(.semibold))
            }
            .buttonStyle(.bordered)
            .buttonBorderShape(.capsule)
            // Paste's size: the system's Paste has no large one, and keeps its own height.
        }
    }

    var body: some View {
        Form {
            // The quick paths first, typing last. Paste is the one prominent control. Side by
            // side, stacked only once the text is too large for one row.
            Section {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 12) { quickPaths }
                    VStack(spacing: 12) { quickPaths }
                }
                // Left, as the line above and Or Type It below are.
                .frame(maxWidth: .infinity, alignment: .leading)
                .listRowBackground(Color.clear)
                .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 0))
            } header: {
                Text(ConnectionCopy.invitePrompt)
                    .textCase(nil)
                    .font(.subheadline)
                    .foregroundStyle(Color.secondaryText)
                    .padding(.bottom, 8)
            }
            Section {
                TextField("Invite Link", text: $text, prompt: Text(verbatim: "https://ovenlight.app/join#…"))
                    // A field with a prompt passes neither its title nor a name to VoiceOver.
                    .accessibilityLabel("Invite Link")
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .font(.callout.monospaced())
                    .submitLabel(.continue)
                    .onSubmit { use(text) }
                    // The warning is about the text it was shown for.
                    .onChange(of: text) { error = nil }
            } header: {
                Text("Or Type It")
                    .textCase(nil)
                    .font(.footnote)
                    .foregroundStyle(Color.secondaryText)
            } footer: {
                FormFooter {
                    if let error {
                        ProblemLabel(error)
                    }
                }
            }
            .ovenlightRows()
        }
        .navigationTitle(ConnectionCopy.joinWithInvite)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) { Button("Continue") { use(text) }.disabled(!typed) }
        }
        .fullScreenCover(isPresented: $scanning) {
            InviteScannerView { url in
                scanning = false
                use(url.absoluteString)
            } cancel: {
                scanning = false
            }
        }
        // The camera stops when the lock comes: nothing runs under it.
        .onChange(of: lock.isLocked) { _, locked in if locked { scanning = false } }
    }

    /// Whether `text` was an invite link. Every way in comes through here once it parses.
    @discardableResult
    private func use(_ text: String) -> Bool {
        do {
            let invite = try InviteLink.parse(text: text)
            pasteboard.taken(text)
            found(.success(invite))
            return true
        } catch {
            withAnimation { self.error = error.message }
            // The message shows under the field, away from VoiceOver's focus.
            AccessibilityNotification.Announcement(error.message).post()
            return false
        }
    }
}

/// An invite taken by paste. The link is the guest's key, which Copy Invite on the join page
/// left on the general pasteboard, shared with their other devices and kept: once it's taken,
/// it goes. A paste is noted with the pasteboard's change count, which reads without iOS's
/// paste prompt, and the pasteboard is emptied only while that count stands, so something
/// copied since stays. Its content is never read. Only the Paste button counts: the field
/// can't tell a paste from a drop or dictation, so an invite entered there, or scanned, leaves
/// the pasteboard alone.
struct InvitePasteboard {
    private var text: String?
    private var count = 0

    /// The Paste button handed over `text`.
    mutating func pasted(_ text: String, on pasteboard: UIPasteboard = .general) {
        self.text = text
        count = pasteboard.changeCount
    }

    /// An invite that parsed, `text` as entered: if it is the one pasted and nothing has been
    /// copied since, the pasteboard is emptied. A write asks nothing of the person.
    mutating func taken(_ text: String, from pasteboard: UIPasteboard = .general) {
        defer { self = InvitePasteboard() }
        guard text == self.text, pasteboard.changeCount == count else { return }
        pasteboard.items = []
    }
}

/// "Join Riley's Echo Board?", then its progress.
private struct JoinInviteView: View {
    let invite: InviteLink
    let close: () -> Void

    @EnvironmentObject private var registry: AppRegistry
    @EnvironmentObject private var router: Router
    @ObservedObject private var guests = GuestManager.shared
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// The name typed for a group invite, which starts as the one this phone has with its owner.
    @State private var name = ""
    @State private var confirmingStop = false

    private var preview: WebApp {
        WebApp(name: invite.name, startURL: invite.appURL)
    }

    /// The invited app once it's on this iPhone, joined now or before. Its icon can't be
    /// fetched until joining gives this iPhone access to its computer; adding the app
    /// fetches it, so the letter turns into the real icon a moment after joining.
    private func added(_ phase: JoinPhase?) -> WebApp? {
        if case .joined(let id) = phase { return registry.apps.first { $0.id == id } }
        if case .alreadyAdded(let app) = guests.preflight(invite) { return app }
        return nil
    }

    var body: some View {
        let phase = guests.phase(for: invite)
        // One layout that scrolls when it doesn't fit, so the keyboard coming up never swaps
        // the name field for another one and drops its focus.
        GeometryReader { geo in
            ScrollView {
                layout(for: phase).frame(minHeight: geo.size.height)
            }
            .scrollBounceBehavior(.basedOnSize)
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.25), value: phase)
        .onAppear {
            guests.shownJoins.insert(.init(invite))
            if name.isEmpty, invite.isGroup { name = guests.knownName(for: invite) ?? "" }
        }
        .onDisappear { guests.shownJoins.remove(.init(invite)) }
        // The join landing while the sheet shows opens the app. One already joined when the
        // sheet came up keeps its Open button.
        .onChange(of: phase) { old, new in
            guard case .joined(let id) = new else { return }
            if case .joined = old { return }
            open(id)
        }
        .announcing(announcement(for: phase))
        .sensoryFeedback(trigger: phase) { _, new in
            switch new {
            case .joined: .success
            case .failed: .error
            default: nil
            }
        }
        .alert(ConnectionCopy.stopJoiningTitle(invite.name), isPresented: $confirmingStop) {
            Button("Keep Waiting", role: .cancel) {}
            Button("Stop Joining", role: .destructive) { Task { await guests.cancel(invite); close() } }
        } message: {
            Text(ConnectionCopy.stopJoiningDetail(invite.owner))
        }
    }

    /// Stops joining, asking first once this phone registered with the invite's key, which
    /// may not work again.
    private func stopJoining() {
        if guests.registered(with: invite) { confirmingStop = true } else { Task { await guests.cancel(invite); close() } }
    }

    /// What VoiceOver hears as joining moves on: the screen's title, and why it failed.
    private func announcement(for phase: JoinPhase?) -> String? {
        switch phase {
        case .joining, .claiming: joining(phase)
        case .joined: ConnectionCopy.joined(added(phase)?.name ?? invite.name)
        case .failed(let error): "\(error.title(owner: invite.owner, app: invite.name)). \(error.message(owner: invite.owner, app: invite.name))"
        case .nameTaken(let taken): ConnectionCopy.nameTaken(taken)
        case nil: nil
        }
    }

    /// The title while joining runs: an app already here, joined again, by its own names.
    private func joining(_ phase: JoinPhase?) -> String {
        let app = added(phase)
        return ConnectionCopy.joining(owner: app?.sharedBy ?? invite.owner, app: app?.name ?? invite.name)
    }

    private func layout(for phase: JoinPhase?) -> some View {
        VStack(spacing: 0) {
            Spacer(minLength: 24)
            let app = added(phase)
            AppIconView(app: app ?? preview, image: app.flatMap(registry.icon(for:)), size: 88)
                .shadow(color: .black.opacity(0.1), radius: 8, y: 4)
                .overlay(alignment: .bottomTrailing) { badge(for: phase) }
                .padding(.bottom, 24)
            // Anchored just above the buttons rather than floating mid-sheet.
            content(for: phase)
                .padding(.bottom, 40)
            controls(for: phase)
                .padding(.bottom, 12)
        }
        .padding(.horizontal, 24)
        .frame(maxWidth: .infinity)
    }

    @ViewBuilder
    private func badge(for phase: JoinPhase?) -> some View {
        switch phase {
        case .joined:
            Image(systemName: "checkmark.circle.fill")
                .font(.system(size: 28))
                .foregroundStyle(.white, .green)
                .background(Circle().fill(Color.groupedBackground).padding(2))
                .offset(x: 8, y: 8)
                .transition(.scale.combined(with: .opacity))
                // The heading under it says the same.
                .accessibilityHidden(true)
        default:
            EmptyView()
        }
    }

    @ViewBuilder
    private func content(for phase: JoinPhase?) -> some View {
        VStack(spacing: 8) {
            switch (phase, guests.preflight(invite)) {
            case (.joined, _), (nil, .alreadyAdded):
                // The app's own names, which its owner's computer gave (`claimed`), not the link's.
                let app = added(phase)
                title(ConnectionCopy.joined(app?.name ?? invite.name))
                detail(ConnectionCopy.joinedDetail(owner: app?.sharedBy ?? invite.owner, as: guests.knownName(for: invite)))
            case (.nameTaken(let taken), _):
                title(ConnectionCopy.nameTakenTitle)
                detail(ConnectionCopy.nameTaken(taken))
                nameField
            // The copy's line waits for the computer, where a locked-out phone waits to be signed.
            case (.failed(let error), _) where error == .network && guests.starterApp(for: invite) != nil:
                title(error.title(owner: invite.owner, app: invite.name))
                detail(ConnectionCopy.starterReady(owner: invite.owner, app: invite.name))
            case (.failed(let error), _):
                title(error.title(owner: invite.owner, app: invite.name))
                detail(error.message(owner: invite.owner, app: invite.name))
            case (.joining, _), (.claiming, _):
                title(joining(phase))
                detail(ConnectionCopy.joiningDetail)
                ProgressView().padding(.top, 6)
            case (nil, .refused(let error)):
                title(error.title(owner: invite.owner, app: invite.name))
                detail(error.message(owner: invite.owner, app: invite.name))
            case (nil, .ready):
                let holder = invite.isTrial && invite.to.isEmpty && !invite.isGroup
                title(holder ? TrialWords.joinTitle : ConnectionCopy.joinTitle(owner: invite.owner, app: invite.name))
                let borrowed = guests.borrowsAName(invite)
                // The address reads as code to a friend; VoiceOver still offers it.
                detail(holder ? TrialWords.joinDetail
                       : invite.isTrial ? TrialWords.friendDetail(owner: invite.owner, app: invite.name)
                       : invite.isGroup ? ConnectionCopy.groupJoinDetail(owner: invite.owner, app: invite.name)
                       : ConnectionCopy.joinDetail(owner: invite.owner, app: invite.name, to: invite.to))
                    .accessibilityHint(borrowed ? "" : ConnectionCopy.appAddress(invite.host))
                // The link's names are its sender's words: one that borrows a known owner's shows
                // where it comes from, the address with it, read once.
                if borrowed {
                    detail(ConnectionCopy.otherNetwork(owner: invite.owner, host: invite.host))
                        .font(.footnote)
                        .padding(.top, 4)
                }
                if invite.isGroup { nameField }
                if !invite.usesTailscaleControl {
                    ProblemLabel(ConnectionCopy.privateServer(invite.control.host ?? "", owner: invite.owner))
                        .font(.footnote)
                        .padding(.top, 4)
                }
            }
        }
        .multilineTextAlignment(.center)
    }

    private var nameField: some View {
        VStack(spacing: 8) {
            TextField(ConnectionCopy.yourName, text: $name)
                // Once a name is typed, VoiceOver would read only the name.
                .accessibilityLabel(ConnectionCopy.yourName)
                .textContentType(.name)
                .textInputAutocapitalization(.words)
                .autocorrectionDisabled()
                .submitLabel(.join)
                .onSubmit(join)
                .padding(.horizontal, 16)
                .padding(.vertical, 12)
                .background(Color.groupedRow, in: Capsule())
            // Why Join waits: the name taken, while the field still holds it, which the detail
            // above has said.
            NameProblemLabel(name: name, error: takenName.map(ConnectionCopy.nameTakenField)).font(.footnote)
        }
        .padding(.top, 10)
    }

    private func title(_ text: String) -> some View {
        Text(text).font(.display(.title2)).accessibilityAddTraits(.isHeader)
    }

    private func detail(_ text: String) -> some View {
        Text(text).foregroundStyle(Color.secondaryText)
    }

    @ViewBuilder
    private func controls(for phase: JoinPhase?) -> some View {
        VStack(spacing: 12) {
            switch (phase, guests.preflight(invite)) {
            case (.joined(let id), _):
                primary("Open \(added(phase)?.name ?? invite.name)") { open(id) }
            case (nil, .alreadyAdded(let app)):
                primary("Open \(app.name)") { open(app.id) }
                // A new invite after the owner removed the app must reach its connector.
                // A group link names the person, as this phone's claim answered or whoami says.
                Button { Task { await guests.accept(invite, name: invite.isGroup ? guests.knownName(for: invite) : nil) } } label: {
                    Text("Join Again").minimumHitArea()
                }
            case (.failed(let error), _) where error.isRetryable:
                // A starter copy opens while the claim waits for the computer.
                if let starter = guests.starterApp(for: invite) {
                    primary("Open \(invite.name)") { open(starter.id) }
                    Button { Task { await guests.retry(invite) } } label: { Text("Try Again").minimumHitArea() }
                } else {
                    primary("Try Again") { Task { await guests.retry(invite) } }
                }
                Button(role: .destructive, action: stopJoining) { Text("Stop Joining").minimumHitArea() }
            case (.failed, _), (nil, .refused):
                primary("Done", action: close)
            case (.joining, _), (.claiming, _):
                if let starter = guests.starterApp(for: invite) {
                    primary("Open \(invite.name)") { open(starter.id) }
                }
            case (.nameTaken, _):
                primary("Join", action: join)
                    .disabled(InviteLink.guestName(name) == nil || takenName != nil)
                Button(role: .destructive, action: stopJoining) { Text("Stop Joining").minimumHitArea() }
            case (nil, .ready):
                primary("Join", action: join)
                    .disabled(invite.isGroup && InviteLink.guestName(name) == nil)
                Button(action: close) { Text("Not Now").minimumHitArea() }
            }
        }
    }

    private func primary(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title).font(.headline).frame(maxWidth: .infinity)
        }
        .buttonStyle(.ovenlightProminent)
        .buttonBorderShape(.capsule)
        .controlSize(.large)
    }

    /// The taken name, while the field still holds it.
    private var takenName: String? { guests.phase(for: invite)?.taken(by: InviteLink.guestName(name)) }

    private func join() {
        let typed = InviteLink.guestName(name)
        guard !invite.isGroup || (typed != nil && takenName == nil) else { return }
        if case .nameTaken = guests.phase(for: invite), let typed {
            Task { await guests.rename(invite, to: typed) }
        } else {
            Task { await guests.accept(invite, name: invite.isGroup ? typed : nil) }
        }
    }

    private func open(_ id: UUID) {
        if let app = registry.apps.first(where: { $0.id == id }) { router.open(app) } else { close() }
    }
}

/// Scans an invite's QR code with the camera, or says where to allow it.
struct InviteScannerView: View {
    let found: (URL) -> Void
    let cancel: () -> Void

    @State private var refused = AVCaptureDevice.authorizationStatus(for: .video) == .denied

    var body: some View {
        ZStack(alignment: .top) {
            if refused {
                VStack(spacing: 18) {
                    Text("Ovenlight can’t use the camera. Allow it in Settings to scan the invite code.")
                        .multilineTextAlignment(.center)
                    Button {
                        if let settings = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(settings) }
                    } label: {
                        Text("Open Settings").font(.headline)
                    }
                    .buttonStyle(.ovenlightProminent)
                    .buttonBorderShape(.capsule)
                    .controlSize(.large)
                }
                .padding(32)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(Color.groupedBackground)
            } else {
                ScannerRepresentable(found: found) { refused = true }
                    .ignoresSafeArea()
            }
            // Each word keeps its inset from the capsule's curve as it grows, and Cancel takes
            // a tap at least 44 points tall.
            HStack {
                if !refused {
                    Text("Point at the invite code")
                        .font(.subheadline.weight(.semibold))
                        .padding(.vertical, 12)
                }
                Spacer()
                Button(action: cancel) { Text("Cancel").padding(.vertical, 12).minimumHitArea() }
                    .font(.subheadline.weight(.semibold))
            }
            .padding(.horizontal, 18)
            .ovenlightGlass(in: Capsule())
            .padding(.horizontal, 16)
            .padding(.top, 8)
        }
    }

    private struct ScannerRepresentable: UIViewControllerRepresentable {
        let found: (URL) -> Void
        /// The camera was refused, at its prompt or before.
        let unavailable: () -> Void

        func makeUIViewController(context: Context) -> DataScannerViewController {
            let scanner = DataScannerViewController(recognizedDataTypes: [.barcode(symbologies: [.qr])],
                                                    qualityLevel: .balanced, recognizesMultipleItems: false,
                                                    isHighFrameRateTrackingEnabled: false, isHighlightingEnabled: true)
            scanner.delegate = context.coordinator
            do { try scanner.startScanning() } catch { DispatchQueue.main.async(execute: unavailable) }
            return scanner
        }

        func updateUIViewController(_ controller: DataScannerViewController, context: Context) {}

        static func dismantleUIViewController(_ controller: DataScannerViewController, coordinator: Coordinator) {
            controller.stopScanning()
        }

        func makeCoordinator() -> Coordinator { Coordinator(found: found, unavailable: unavailable) }

        final class Coordinator: NSObject, DataScannerViewControllerDelegate {
            let found: (URL) -> Void
            let unavailable: () -> Void
            private var done = false

            init(found: @escaping (URL) -> Void, unavailable: @escaping () -> Void) {
                self.found = found
                self.unavailable = unavailable
            }

            func dataScanner(_ scanner: DataScannerViewController, becameUnavailableWithError error: DataScannerViewController.ScanningUnavailable) {
                unavailable()
            }

            func dataScanner(_ scanner: DataScannerViewController, didAdd items: [RecognizedItem], allItems: [RecognizedItem]) {
                for case .barcode(let code) in items {
                    guard !done, let text = code.payloadStringValue, let url = URL(string: text),
                          InviteLink.isInvite(url) else { continue }
                    done = true
                    found(url)
                }
            }
        }
    }
}

/// Under a shared app's name on its tile: who shared it.
struct SharedByCaption: View {
    let owner: String

    var body: some View {
        Text(ConnectionCopy.sharedBy(owner))
            .font(.caption2)
            .foregroundStyle(Color.overLight)
            .lineLimit(1)
    }
}

private extension InviteLink {
    var joinKey: GuestManager.JoinKey { GuestManager.JoinKey(self) }
}

/// Above the apps: invites still joining.
struct PendingInvitesBanner: View {
    @EnvironmentObject private var node: NodeManager
    @ObservedObject private var guests = GuestManager.shared
    /// False while something covers the launcher (`announcing`).
    var shown = true
    let open: (InviteLink) -> Void

    /// One row per join, known as the join is (`JoinKey`): an invite ID is the sender's to
    /// choose, so two networks' invites can carry the same one.
    private var pending: [InviteLink] {
        var joins = Set<GuestManager.JoinKey>()
        return node.memberships.memberships.flatMap { $0.pendingClaims.map(\.invite) }.filter { joins.insert(GuestManager.JoinKey($0)).inserted }
    }

    var body: some View {
        let pending = self.pending
        if !pending.isEmpty {
            VStack(spacing: 8) {
                ForEach(pending, id: \.joinKey) { invite in
                    Button { open(invite) } label: { row(invite) }
                        .buttonStyle(.plain)
                }
            }
            .padding(.top, 8)
        }
    }

    private func row(_ invite: InviteLink) -> some View {
        HStack(spacing: 12) {
            let app = held(invite)
            AppIconView(app: app ?? WebApp(name: invite.name, startURL: invite.appURL), image: nil, size: 36)
            VStack(alignment: .leading, spacing: 2) {
                Text(app?.name ?? invite.name).font(.subheadline.weight(.semibold))
                Text(status(invite)).font(.footnote)
            }
            Spacer(minLength: 8)
            switch guests.phase(for: invite) {
            case .failed, .nameTaken:
                Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.orange)
            default:
                ProgressView()
            }
        }
        .padding(12)
        .ovenlightGlass(in: RoundedRectangle(cornerRadius: 16, style: .continuous), interactive: true)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
        // Why a join stopped, as it shows. The join's own screen says it while it shows.
        .announcing(said(invite), shown: shown && !guests.shownJoins.contains(.init(invite)))
    }

    /// A name taken is left to its alert (`GuestNotice.nameTaken`), which says it. A relaunch
    /// brings it back on the row with no alert, and it isn't said again.
    private func said(_ invite: InviteLink) -> String? {
        if case .nameTaken? = guests.phase(for: invite) { return nil }
        return stopReason(invite)
    }

    private func stopReason(_ invite: InviteLink) -> String? {
        guests.phase(for: invite)?.stopReason(owner: invite.owner, app: invite.name)
    }

    /// The app the invite is for, when the phone already holds it: a new invite to it waits
    /// for its computer under the app's own names, as the join's screen shows it.
    private func held(_ invite: InviteLink) -> WebApp? {
        if case .alreadyAdded(let app) = guests.preflight(invite) { return app }
        return nil
    }

    private func status(_ invite: InviteLink) -> String {
        let app = held(invite)
        return stopReason(invite) ?? ConnectionCopy.joining(owner: app?.sharedBy ?? invite.owner, app: app?.name ?? invite.name)
    }
}

/// The launcher before anything is set up. Nothing here assumes the person runs their own
/// computers: a friend who got an invite starts here too, and the guest's group comes first.
/// The owner's group is Connect My Computer, one tap to Tailscale's sign-in, and the way to
/// start on the computer for someone who hasn't.
struct LauncherWelcome: View {
    @EnvironmentObject private var node: NodeManager
    @ObservedObject private var network = NetworkPath.shared
    let join: () -> Void
    let setUp: () -> Void

    static let title = "Welcome to Ovenlight"
    // Each group says whose it is, just above its button.
    static let guestLead = "Got an invite?"
    static let ownerLead = "Make your own apps?"
    static let howLead = "Not set up yet? "
    static let howLink = "Here’s How"
    /// Starts with the link's own words, so Voice Control finds it by what it shows.
    static let howLabel = "Here’s how to set up your computer"

    var body: some View {
        // Scrolls only when the largest text sizes don't fit.
        ViewThatFits(in: .vertical) {
            RatioPlacement { content }
            ScrollView { content.padding(.vertical, 24) }
        }
        .frame(maxHeight: .infinity)
    }

    private var content: some View {
        let shown = SignInShown.of(node.signInIntent, offline: !network.isSatisfied)
        return VStack(spacing: 0) {
            Text(Self.title)
                .font(.display(.title))
                .accessibilityAddTraits(.isHeader)
            lead(Self.guestLead)
                .padding(.top, 32)
            Button {
                // An invite instead: the sign-in under way goes first.
                node.cancelSignIn()
                join()
            } label: {
                Text(ConnectionCopy.joinWithInvite).frame(maxWidth: .infinity)
            }
            .font(.headline)
            .buttonStyle(.ovenlightProminent)
            .buttonBorderShape(.capsule)
            .controlSize(.large)
            .padding(.top, 8)
            lead(Self.ownerLead)
                .padding(.top, 40)
            SignInButton(title: SignInCopy.connect, shown: shown, action: node.signIn)
                .font(.headline)
                .controlSize(.large)
                .padding(.top, 8)
            // The line's place is kept while it's empty, so nothing jumps when it comes.
            ZStack {
                Text(verbatim: " ").font(.footnote).hidden().accessibilityHidden(true)
                if let line = shown.line {
                    SignInLine(line: line, shown: shown, color: .overLight)
                }
            }
            .padding(.top, 8)
            Group {
                if shown == .idle {
                    Button(action: setUp) {
                        (Text(Self.howLead) + Text(Self.howLink).fontWeight(.semibold).foregroundStyle(Color.overLightLink))
                            .minimumHitArea()
                    }
                    .foregroundStyle(Color.overLight)
                    .accessibilityLabel(Self.howLabel)
                    .accessibilityInputLabels([Self.howLink, Self.howLabel])
                } else {
                    Button(action: node.cancelSignIn) { Text(SignInCopy.cancel).minimumHitArea() }
                        .fontWeight(.semibold)
                        .tint(Color.overLightLink)
                }
            }
            .font(.subheadline)
            .padding(.top, 12)
        }
        .frame(maxWidth: 440)
        .multilineTextAlignment(.center)
        .padding(.horizontal, 24)
        .frame(maxWidth: .infinity)
    }

    private func lead(_ text: String) -> some View {
        Text(text)
            .font(.subheadline)
            .foregroundStyle(Color.overLight)
    }
}

/// Places its one view with the space left over split 1.08 to 1 above and below, at least 24
/// each: the welcome's block sits just below the middle, in the light's cone and in reach.
struct RatioPlacement: Layout {
    var above: CGFloat = 1.08
    var below: CGFloat = 1
    var minimum: CGFloat = 24

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let height = subviews.first?.sizeThatFits(ProposedViewSize(width: proposal.width, height: nil)).height ?? 0
        return CGSize(width: proposal.width ?? 0, height: max(proposal.height ?? 0, height + 2 * minimum))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard let view = subviews.first else { return }
        let size = view.sizeThatFits(ProposedViewSize(width: bounds.width, height: nil))
        let spare = max(bounds.height - size.height, 2 * minimum)
        let top = max(minimum, spare * above / (above + below))
        view.place(at: CGPoint(x: bounds.minX, y: bounds.minY + top), proposal: ProposedViewSize(width: bounds.width, height: size.height))
    }
}
