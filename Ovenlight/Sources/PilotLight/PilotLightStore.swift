import StoreKit
import SwiftUI

/// The owner's Pilot Light purchase. StoreKit keeps it, and Ovenlight sends it, as the App
/// Store signed it, to each of the owner's connectors, which hand it to Pilot Light's relay
/// with every request. The relay checks Apple's signature, so no account is needed.
@MainActor
final class PilotLightStore: ObservableObject {
    static let shared = PilotLightStore()
    nonisolated static let productIDs = ["com.snowyghost.ovenlight.pilotlight.monthly", "com.snowyghost.ovenlight.pilotlight.yearly"]

    /// The purchase that covers now, as the App Store signed it.
    @Published private(set) var transaction: String?
    @Published private(set) var expires: Date?

    private var updates: Task<Void, Never>?
    /// Each computer's admin host, and the purchase it was last sent.
    private var sent: [String: String] = [:]

    var isActive: Bool { expires.map { $0 > .now } ?? false }

    /// At launch: purchases made elsewhere (another iPhone, a renewal) arrive as updates.
    func start() {
        guard updates == nil else { return }
        updates = Task { [weak self] in
            for await result in Transaction.updates {
                if case .verified(let transaction) = result { await transaction.finish() }
                await self?.refresh()
            }
        }
        Task { await refresh() }
    }

    /// Reads the purchase that covers now, and sends it on.
    func refresh() async {
        var latest: (jws: String, expires: Date)?
        for await result in Transaction.currentEntitlements {
            guard case .verified(let transaction) = result, Self.productIDs.contains(transaction.productID),
                  transaction.revocationDate == nil, let expires = transaction.expirationDate else { continue }
            if latest.map({ expires > $0.expires }) ?? true { latest = (result.jwsRepresentation, expires) }
        }
        transaction = latest?.jws
        expires = latest?.expires
        await forward()
    }

    /// Sends the purchase to each of the owner's computers that doesn't have this one: on
    /// purchase, on renewal, as the owner's computers answer and each time Ovenlight comes
    /// to the front.
    func forward(apps: [WebApp]? = nil) async {
        guard let transaction else { return }
        let sharing = OwnerSharing.shared
        if let apps { await sharing.refreshIfStale(apps: apps) }
        let waiting = sharing.machines.filter { sent[$0.adminHost] != transaction }
        guard !waiting.isEmpty, let session = NodeManager.shared.owner.makeSession(timeout: 30) else { return }
        defer { session.finishTasksAndInvalidate() }
        for machine in waiting {
            let client = AdminClient(host: machine.adminHost, session: session)
            if (try? await client.send("PUT", "/v1/pilot-light", body: ["transaction": transaction], as: PilotLightStatus.self)) != nil {
                sent[machine.adminHost] = transaction
            }
        }
    }
}

/// A connector's Pilot Light, as `GET /v1/pilot-light` answers (connector/pilot.go).
struct PilotLightStatus: Decodable, Equatable {
    var active: Bool
    var product: String?
    var expires: Date?
    /// The computer's sleep alert.
    var alerts: Bool
    /// Devices that take any app's notifications from it.
    var devices: Int

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        active = (try? c.decodeIfPresent(Bool.self, forKey: .active)) ?? false
        product = try? c.decodeIfPresent(String.self, forKey: .product)
        expires = try? c.decodeIfPresent(Date.self, forKey: .expires)
        alerts = (try? c.decodeIfPresent(Bool.self, forKey: .alerts)) ?? true
        devices = (try? c.decodeIfPresent(Int.self, forKey: .devices)) ?? 0
    }

    private enum CodingKeys: String, CodingKey { case active, product, expires, alerts, devices }
}

/// Settings, Pilot Light: Apple's subscription store, with prices, terms and restore, under
/// what Pilot Light does.
struct PilotLightView: View {
    @EnvironmentObject private var registry: AppRegistry
    @ObservedObject private var store = PilotLightStore.shared
    /// A purchase that failed: with a completion action set, StoreKit shows no alert of its own.
    @State private var failure: String?

    static let privacyPolicy = URL(string: "https://ovenlight.app/privacy")!
    static let terms = URL(string: "https://www.apple.com/legal/internet-services/itunes/dev/stdeula/")!

    var body: some View {
        SubscriptionStoreView(productIDs: PilotLightStore.productIDs) {
            PilotLightPitch()
        }
        .subscriptionStoreControlStyle(.prominentPicker)
        .storeButton(.visible, for: .restorePurchases)
        .subscriptionStorePolicyDestination(url: Self.privacyPolicy, for: .privacyPolicy)
        .subscriptionStorePolicyDestination(url: Self.terms, for: .termsOfService)
        .onInAppPurchaseCompletion { _, result in
            switch result {
            case .success(.success(.verified(let transaction))):
                await transaction.finish()
                await store.refresh()
                await store.forward(apps: registry.apps)
                await PushRegistration.shared.askForFullAuthorization()
            case .success(.success(.unverified(_, let error))):
                failure = error.localizedDescription
            case .failure(let error):
                failure = error.localizedDescription
            default:
                break // cancelled, or waiting for approval (Ask to Buy)
            }
        }
        .alert("Couldn’t Subscribe", isPresented: Binding(get: { failure != nil }, set: { if !$0 { failure = nil } })) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(failure ?? "")
        }
        .navigationTitle("Pilot Light")
        .navigationBarTitleDisplayMode(.inline)
    }
}

/// What Pilot Light does, above the store's prices.
struct PilotLightPitch: View {
    var body: some View {
        VStack(spacing: 16) {
            Image(systemName: "flame.fill")
                .font(.system(size: 44))
                .foregroundStyle(Color.ember)
                .accessibilityHidden(true)
            Text("When your computer sleeps, Pilot Light stays lit.")
                .font(.title3.weight(.semibold))
                .multilineTextAlignment(.center)
            VStack(alignment: .leading, spacing: 12) {
                Label("Hear when your computer can’t be reached.", systemImage: "bell.badge")
                Label("Your apps can notify you and the people you share them with.", systemImage: "app.badge")
                Label("Sealed on your computer, so nobody in between can read them.", systemImage: "lock")
                Label("Keeps Ovenlight free and open source.", systemImage: "heart")
            }
            .font(.subheadline)
        }
        .padding(.horizontal, 24)
        .padding(.vertical, 12)
    }
}
