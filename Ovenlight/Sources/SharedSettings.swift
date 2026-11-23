import SwiftUI

/// Settings rows for sharing: the way into the apps others shared with this iPhone, and the
/// way in for someone who hasn't set up their own machines. The owner shares from the
/// Home Screen: each app's menu, and People & Sharing in the More menu.
struct SharedSettingsSections: View {
    @EnvironmentObject private var node: NodeManager
    // Observed so the row goes as the last person's apps do (`shownMemberships`).
    @EnvironmentObject private var registry: AppRegistry
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var guests = GuestManager.shared

    var body: some View {
        let memberships = guests.shownMemberships
        if !memberships.isEmpty {
            Section {
                NavigationLink { SharedWithYouView() } label: {
                    LabeledContent {
                        Text(ConnectionCopy.sharedSummary(memberships.map(\.ownerName)))
                    } label: {
                        Label { Text("Shared with You") } icon: {
                            SettingsSymbol(systemName: "person.2.fill", color: .teal)
                        }
                    }
                }
            }
            .ovenlightRows()
        }
        if !node.ownerEnabled {
            Section {
                Button {
                    node.enableOwner()
                    dismiss()
                } label: {
                    Label { Text("Use My Own Computers") } icon: {
                        SettingsSymbol(systemName: "network", color: .ember)
                    }
                }
            } footer: {
                FormFooter {
                    Text("Open apps that run on your own computers. You’ll sign in once to connect them.")
                }
            }
            // Black words beside the symbol, as Support's rows have.
            .tint(.primary)
            .ovenlightRows()
        }
    }
}

/// Each person who shared with this iPhone: their apps, invites still joining, and Leave,
/// which takes all of that person's apps at once (`GuestManager.leave`), so it's theirs, not
/// an app's. The launcher's Remove App takes one.
struct SharedWithYouView: View {
    // Observed so a person's section goes as they're left (`shownMemberships`).
    @EnvironmentObject private var node: NodeManager
    @EnvironmentObject private var registry: AppRegistry
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var guests = GuestManager.shared
    @State private var leaving: Membership?

    var body: some View {
        let memberships = guests.shownMemberships
        Form {
            ForEach(memberships) { membership in
                Section {
                    rows(membership)
                    Button(ConnectionCopy.leaveApps(membership.ownerName), role: .destructive) { leaving = membership }
                } header: {
                    FormHeader { Text(membership.ownerName) }
                } footer: {
                    if membership.id == memberships.last?.id {
                        FormFooter {
                            Text("Leaving removes their apps and everything they stored on this \(ConnectionCopy.device).")
                        }
                    }
                }
                .ovenlightRows()
            }
        }
        .ovenlightGroupedBackground()
        .leaveConfirmation($leaving)
        .navigationTitle("Shared with You")
        .navigationBarTitleDisplayMode(.inline)
        // With the last person left there's nothing to show, and Settings' row has gone too.
        .onChange(of: memberships.isEmpty) { _, empty in
            if empty { dismiss() }
        }
    }

    /// The person's apps, then each invite still joining whose app isn't here yet: a starter
    /// copy, or an app being claimed again, already shows as the app.
    @ViewBuilder
    private func rows(_ membership: Membership) -> some View {
        let apps = registry.apps.filter { $0.membershipID == membership.id }
        let hosts = Set(apps.map { Discovery.normalizedHost($0.host) })
        let joining = membership.pendingClaims.map(\.invite).filter { !hosts.contains(Discovery.normalizedHost($0.host)) }
        ForEach(apps) { app in
            HStack(spacing: 12) {
                AppIconView(app: app, image: registry.icon(for: app), size: AdminAppIcon.size)
                Text(app.name)
                    .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
            }
            .accessibilityElement(children: .combine)
        }
        ForEach(joining, id: \.invite) { invite in
            // How joining it went, as the join screen and the launcher's banner say it.
            HStack(spacing: 12) {
                AppIconView(app: WebApp(name: invite.name, startURL: invite.appURL), image: nil, size: AdminAppIcon.size)
                VStack(alignment: .leading, spacing: 2) {
                    Text(invite.name)
                    Text(guests.phase(for: invite)?.stopReason(owner: membership.ownerName, app: invite.name) ?? "Joining…")
                        .font(.caption)
                        .foregroundStyle(Color.secondaryText)
                }
                .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
            }
            .accessibilityElement(children: .combine)
        }
        if apps.isEmpty && joining.isEmpty {
            Text("Joining…").foregroundStyle(Color.secondaryText)
        }
    }
}
