import SwiftUI

/// Where a share goes: shown only past the lock, while a hand-off waits. Nothing is preselected
/// or remembered, and only a tap sends. Closing it deletes the item, sent or not.
struct SharePicker: View {
    /// The lines under a row's name.
    static let detail = Color.secondaryText

    let item: ShareItem

    @EnvironmentObject private var registry: AppRegistry
    @EnvironmentObject private var router: Router
    @EnvironmentObject private var lock: LockManager
    /// The phone's own network, so a row or a failure while it's offline doesn't blame the computer.
    @ObservedObject private var network = NetworkPath.shared
    /// Computers that didn't answer. A row looks fine until then, and a tap checks for itself.
    @State private var unreachable: Set<UUID> = []
    @State private var sending: UUID?
    @State private var confirming: WebApp?
    @State private var tooLong: WebApp?
    @State private var failure: String?

    private var rows: ShareRows { ShareRows(apps: registry.apps, item: item, unreachable: unreachable) }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if !item.title.isEmpty { Text(item.title).font(.headline).lineLimit(2) }
                    if !item.text.isEmpty { Text(item.text).lineLimit(4) }
                    if !item.url.isEmpty { Text(item.url).font(.footnote).foregroundStyle(Self.detail).lineLimit(2) }
                }
                .ovenlightRows()
                if rows.isEmpty {
                    Section { Text(ShareCopy.empty) }.ovenlightRows()
                }
                group(ShareCopy.ownGroup, rows.own)
                group(ShareCopy.sharedGroup, rows.shared)
            }
            .ovenlightGroupedBackground()
            .navigationTitle("Choose an App")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { router.sheet = nil } }
            }
        }
        .alert(confirming.map(ShareCopy.confirmTitle) ?? "", isPresented: Binding(get: { confirming != nil }, set: { if !$0 { confirming = nil } }),
               presenting: confirming) { app in
            Button(ShareCopy.dontSend, role: .cancel) {}
            Button(ShareCopy.send) { Task { await send(to: app) } }
        } message: { app in
            Text(ShareCopy.confirmMessage(app))
        }
        .alert(tooLong.map { ShareCopy.tooLong($0.name) } ?? "", isPresented: Binding(get: { tooLong != nil }, set: { if !$0 { tooLong = nil } })) {
            Button("OK", role: .cancel) {}
        }
        // Nothing's left to send once a send has failed, so the picker goes with its alert.
        .alert(failure ?? "", isPresented: Binding(get: { failure != nil }, set: { if !$0 { failure = nil; router.sheet = nil } })) {
            Button("OK", role: .cancel) {}
        }
        // A new share takes this one's place, in the same view: what was asked about this one
        // goes with it, and closing a failure's alert mustn't close the new one.
        .onChange(of: item) {
            confirming = nil
            tooLong = nil
            failure = nil
        }
        .task { await lookAtComputers() }
        .onDisappear { router.shareClosed() }
    }

    @ViewBuilder
    private func group(_ title: String, _ rows: [ShareRow]) -> some View {
        if !rows.isEmpty {
            Section {
                ForEach(rows) { row in
                    Button { tapped(row.app) } label: { label(row) }
                        .disabled(row.isUnreachable || sending != nil)
                }
            } header: {
                FormHeader { Text(title) }
            }
            .ovenlightRows()
        }
    }

    private func label(_ row: ShareRow) -> some View {
        HStack(spacing: 12) {
            AppIconView(app: row.app, image: registry.icon(for: row.app), size: 36)
            VStack(alignment: .leading, spacing: 2) {
                Text(row.app.name).foregroundStyle(row.isUnreachable ? Self.detail : Color.primary)
                Text(ShareCopy.whose(row.app)).font(.footnote).foregroundStyle(Self.detail)
            }
            .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
            Spacer()
            if sending == row.id {
                ProgressView()
            } else if row.isUnreachable {
                Text(ShareCopy.unreachable(offline: !network.isSatisfied)).font(.footnote).foregroundStyle(Self.detail)
            }
        }
    }

    private func tapped(_ app: WebApp) {
        guard let target = app.shareTarget else { return }
        if target.send(item, to: app) == .tooLong {
            tooLong = app
        } else if app.isShared {
            confirming = app
        } else {
            Task { await send(to: app) }
        }
    }

    /// Only with its computer answering this moment: the item goes before the app opens, and
    /// the share is the page's to load, which a copy never takes (see `WebCoordinator.share`).
    /// The request is the app's as listed once its computer answers, not as it was tapped.
    private func send(to app: WebApp) async {
        sending = app.id
        let reach = await ShareReach.reach(app)
        sending = nil
        // Closed or replaced meanwhile, nothing goes. Locked, the picker's still there past the lock.
        guard let app = router.mayStillSend(item, to: app, among: registry.apps), !lock.holdsLinks,
              let target = app.shareTarget, case .request(let request) = target.send(item, to: app) else { return }
        // A failed one keeps the item until its alert's OK closes the picker, so a return to
        // Ovenlight meanwhile finds the same share and leaves the alert up.
        guard reach == .reached else {
            failure = ShareCopy.cantReach(app, offline: !network.isSatisfied)
            return
        }
        ShareHandoff().delete()
        WebViewPool.shared.share(request, to: app)
        router.open(app)
    }

    /// Looks at each app's computer as the picker opens, none waiting on another's sleep, and
    /// once it answers reads the app's manifest again, which only an add, a join, a manual tap
    /// or a missing icon does otherwise. So an app that declared a target since its last read
    /// comes in here. A computer that doesn't answer keeps being looked at, so its row wakes
    /// with it, for as long as the picker's open.
    private func lookAtComputers() async {
        await withTaskGroup(of: Void.self) { group in
            for app in registry.apps where !app.isStarter {
                group.addTask { await look(at: app) }
            }
        }
    }

    private func look(at app: WebApp) async {
        let started = ContinuousClock.now
        while !Task.isCancelled {
            if await ShareReach.reach(app) == .reached {
                unreachable.remove(app.id)
                await registry.refreshMetadata(for: app.id, keepingIcon: true)
                return
            }
            // A node still starting says nothing about the computer, for a while.
            guard !Task.isCancelled else { return }
            if NodeManager.shared.node(for: app)?.state.isBusy != true || started.duration(to: .now) >= .seconds(AppLoadGate.reachTimeout) {
                unreachable.insert(app.id)
            }
            try? await Task.sleep(for: .seconds(3))
        }
    }
}

enum ShareReach {
    /// One look at the app's computer, as the load gate's (see `WebCoordinator.runGate`): a
    /// computer listed offline isn't probed, and neither is an app on no tailnet Ovenlight knows.
    @MainActor static func reach(_ app: WebApp) async -> Reach {
        if let node = NodeManager.shared.node(for: app) {
            return node.isListedOffline(app.host) ? .unreachable : await node.canReach(app)
        }
        guard NodeManager.shared.route(for: app.startURL) == .direct else { return .unreachable }
        return await WebCoordinator.canReachDirectly(app.startURL) ? .reached : .unreachable
    }
}

extension Router {
    /// Past the lock and in front: a share waiting shows its picker, or takes the place of the
    /// one the picker shows. The sweep comes first, so a stale one never shows, and a picker
    /// whose share is gone closes.
    func shareMayShow(_ handoff: ShareHandoff = ShareHandoff()) {
        handoff.sweep()
        guard let item = handoff.read() else {
            if case .share = sheet { sheet = nil }
            return
        }
        shareItem = item
        presentSharePicker()
    }

    /// The app as listed now, while the item still has a picker up and is still the one at rest.
    /// `shareItem` alone lasts until the picker is off the screen, which Cancel started a moment
    /// ago, and until a newer share that landed meanwhile is read at the next look, which
    /// sending would delete unseen. An app removed while its computer was asked gets nothing.
    func mayStillSend(_ item: ShareItem, to app: WebApp, among apps: [WebApp], handoff: ShareHandoff = ShareHandoff()) -> WebApp? {
        guard case .share = sheet, shareItem == item, handoff.read() == item else { return nil }
        return apps.first { $0.id == app.id }
    }

    /// The picker has closed: the item goes, sent or not, with the notification that led to it.
    func shareClosed(_ handoff: ShareHandoff = ShareHandoff()) {
        handoff.discard()
        shareItem = nil
    }
}
