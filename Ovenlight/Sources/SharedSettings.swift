import SwiftUI

/// Settings rows for sharing: apps others shared with this iPhone (with Leave), and the
/// way in for someone who hasn't set up their own machines. The owner shares from the
/// Home Screen: each app's menu, and People & Sharing in the More menu.
struct SharedSettingsSections: View {
    @EnvironmentObject private var node: NodeManager
    @EnvironmentObject private var registry: AppRegistry
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var guests = GuestManager.shared
    @State private var leaving: Membership?

    var body: some View {
        let memberships = guests.shownMemberships
        if !memberships.isEmpty {
            Section {
                ForEach(memberships) { membership in
                    let apps = registry.apps.filter { $0.membershipID == membership.id }
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(membership.ownerName)
                            Text(apps.isEmpty ? joinDetail(membership) : ListFormatter.localizedString(byJoining: apps.map(\.name)))
                                .font(.caption)
                                .foregroundStyle(Color.secondaryText)
                        }
                        Spacer()
                        Button("Leave", role: .destructive) { leaving = membership }
                            .buttonStyle(.borderless)
                            .accessibilityLabel(ConnectionCopy.leaveApps(membership.ownerName))
                    }
                }
            } header: {
                FormHeader { Text("Shared with You") }
            } footer: {
                FormFooter {
                    Text("Leaving removes their apps and everything they stored on this \(ConnectionCopy.device).")
                }
            }
            .ovenlightRows()
            .leaveConfirmation($leaving)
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

    /// A membership with no apps yet: a line for each invite still joining, its app and how
    /// joining it went, as the join screen says it.
    private func joinDetail(_ membership: Membership) -> String {
        guard !membership.pendingClaims.isEmpty else { return "Joining…" }
        return membership.pendingClaims.map(\.invite).map { invite in
            "\(invite.name) · \(guests.phase(for: invite)?.stopReason(owner: membership.ownerName, app: invite.name) ?? "Joining…")"
        }.joined(separator: "\n")
    }
}
