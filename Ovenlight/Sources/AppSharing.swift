import SwiftUI

/// What an app's long-press menu offers for sharing. The owner shares and sees people per
/// app; a guest reports a problem or leaves, and never sees Share or People.
struct AppMenuPlan: Equatable {
    enum Share: Equatable {
        case hidden
        case available
        /// Published, but not shareable yet: Share opens the command that sets it up on its computer.
        case notShareable
    }

    var share: Share = .hidden
    /// People and how many have it, when the owner can share the app.
    var people: Int?
    var reportProblem = false
    /// Whose apps a guest can leave: only when they shared more than this one, since Remove
    /// App does the same for one.
    var leaveOwner: String?

    static let notShareableDetail = "Not shared yet. Set it up on your computer."

    /// `ownersApps`: how many apps on this phone the app's owner shared.
    static func plan(for app: WebApp, admin: (app: AdminApp, guests: AdminGuestList)?, ownersApps: Int = 1) -> AppMenuPlan {
        if app.isShared {
            return AppMenuPlan(reportProblem: true, leaveOwner: ownersApps > 1 ? app.sharedBy ?? "Its Owner" : nil)
        }
        guard let admin else { return AppMenuPlan() }
        guard admin.app.shareable else { return AppMenuPlan(share: .notShareable) }
        let people = GuestPerson.all(admin.guests.guests.filter { $0.app == admin.app.slug }).count
        return AppMenuPlan(share: .available, people: people)
    }

    static func peopleTitle(_ count: Int) -> String { count > 0 ? "People (\(count))" : "People" }
}

/// Share, for an app that isn't shareable yet: the one command that starts sharing on its
/// computer. Close changes nothing; once the app is shareable, the refresh on coming back to
/// Ovenlight finds it so.
struct ShareSetUpSheet: View {
    let appName: String
    let slug: String
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 20) {
                    Text("Sharing starts on your computer. Run this there. It asks who the app is for and gives you an invite link to send them. After that, you can share \(appName) from here too.")
                        .frame(maxWidth: .infinity, alignment: .leading)
                    ComputerHandoff(text: SharingCopy.shareCommand(slug))
                    Text("The first time on a computer, it asks for an API access token from Tailscale. Before it changes your Tailscale settings, it shows the change and waits for your yes. Only one computer in your Tailscale network can share apps.")
                        .font(.footnote)
                        .foregroundStyle(Color.secondaryText)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .padding(.horizontal, 24)
                .padding(.vertical, 12)
            }
            .ovenlightGroupedBackground()
            .navigationTitle("Share \(appName)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
            }
        }
        .presentationDetents([.medium, .large])
    }
}

/// One app's people, from its long-press menu.
struct AppPeopleSheet: View {
    let machineID: String
    let slug: String
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            SharingAppView(machineID: machineID, slug: slug)
                .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
    }
}

#if DEBUG
/// Simulator screenshots of sharing without a connector: `-sharingFixture YES` fills in
/// what a connector would report for Book Club (shareable, two guests, an open
/// invite) and Budget (not shareable), and shows Echo Board as shared by Riley. Sam's
/// first phone hasn't opened Book Club for two months, since a new one joined.
enum SharingFixture {
    static var isOn: Bool { UserDefaults.standard.bool(forKey: "sharingFixture") }

    static func apply(to app: WebApp) -> WebApp {
        guard isOn, app.name == "Echo Board" else { return app }
        var shared = app
        shared.membershipID = "fixture"
        shared.sharedBy = "Riley"
        return shared
    }

    static func machines(for apps: [WebApp]) -> [OwnerSharing.Machine] {
        func host(_ name: String) -> String? { apps.first { $0.name == name }.map { Discovery.normalizedHost($0.host) } }
        guard let club = host("Book Club"), let budget = host("Budget") else { return [] }
        let now = Date.now
        func ago(days: Double) -> Date { now.addingTimeInterval(-86_400 * days) }
        var machine = OwnerSharing.Machine(adminHost: club, apps: [
            AdminApp(slug: "book-club", name: "Book Club", url: "https://\(club)/", online: true, shareable: true, guests: 2),
            AdminApp(slug: "budget", name: "Budget", url: "https://\(budget)/", online: true, shareable: false, guests: 0),
        ])
        machine.guests = AdminGuestList(
            guests: [
                AdminGuest(deviceId: "n1", person: "p1", name: "Sam", app: "book-club", claimedAt: ago(days: 120),
                           lastOpened: ago(days: 64)),
                AdminGuest(deviceId: "n4", person: "p1", name: "Sam", app: "book-club", claimedAt: ago(days: 63),
                           lastOpened: ago(days: 0.1)),
                AdminGuest(deviceId: "n2", person: "p2", name: "Kim", app: "book-club", claimedAt: ago(days: 30),
                           lastOpened: ago(days: 1)),
            ],
            invites: [AdminInvite(id: "i3", to: "Lee", person: "p3", app: "book-club", state: AdminInvite.sent,
                                  expires: now.addingTimeInterval(86_400))],
            openedSince: ago(days: 200),
            taggedDevices: AdminTaggedDevices(apps: 1, guests: 3, tailnet: 5))
        machine.feedback = [AdminFeedback(id: "f1", at: now.addingTimeInterval(-1_800), app: "book-club", from: "Sam", role: "guest",
                                          note: "The chapter list stops scrolling after chapter 20.")]
        return [machine]
    }
}
#endif
