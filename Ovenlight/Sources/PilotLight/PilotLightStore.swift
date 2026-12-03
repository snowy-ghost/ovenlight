import CryptoKit
import StoreKit
import SwiftUI
import TipKit
import UserNotifications

/// The owner's Pilot Light purchase. StoreKit keeps it, and Ovenlight sends it, as the App
/// Store signed it, to each of the owner's connectors, which hand it to Pilot Light's relay
/// with every request. The relay checks Apple's signature, so no account is needed.
@MainActor
final class PilotLightStore: ObservableObject {
    static let shared = PilotLightStore()
    /// Monthly at $4.99 and yearly at $39.99, each with a month's free trial. The store screen
    /// lists them in this order and starts with the first selected.
    nonisolated static let monthly = "com.snowyghost.ovenlight.pilotlight.monthly", yearly = "com.snowyghost.ovenlight.pilotlight.yearly"
    nonisolated static let productIDs = [monthly, yearly]

    /// The purchase that covers now, as the App Store signed it.
    @Published private(set) var transaction: String? {
        didSet {
            // A subscription that lapses and comes back keeps its original transaction: its
            // hand-off is tried again before the line under "You’re Subscribed" returns.
            if transaction == nil { tried = nil }
            coverageChanged()
        }
    }
    /// StoreKit's purchases have been read this launch: until then, nil `transaction` says nothing.
    @Published private(set) var readOnce = false
    /// This App Store account has bought Pilot Light: any verified purchase in its history,
    /// expired or refunded ones included. Nil until StoreKit's purchases are read this launch.
    @Published private(set) var everBought: Bool?
    /// The purchase as connectors and the relay take it.
    var proof: String? { transaction.map { "apple:" + $0 } }
    /// The covering transaction Request a Refund names: none in the free month, where nothing
    /// was charged and Manage Subscription is the way out.
    @Published private(set) var refundable: StoreKit.Transaction.ID?
    /// False once the subscription is set not to renew: the Pilot Light screen's mail link
    /// then goes to the top.
    @Published private(set) var willAutoRenew = true
    /// The plan this iPhone's purchase is on, as the store sells it: nil until the store says,
    /// and with no purchase.
    @Published private(set) var plan: Product?
    /// The plan it renews into, as the store sells it: `plan`, unless the person switched plans,
    /// which takes effect at the renewal.
    @Published private(set) var renewal: Product?
    /// When the free month this iPhone's purchase is in ends: nil outside one.
    @Published private(set) var freeUntil: Date?
    /// When the paid period this iPhone's purchase is in ends: nil in the free month and with
    /// no purchase. Kept in memory only, for the plan line.
    @Published private(set) var paidUntil: Date?
    /// A renewal that failed and may still go through, as StoreKit's renewal state says: in
    /// Apple's grace period this purchase still covers; in billing retry it doesn't, and the
    /// relay takes no purchase, so only another purchase can.
    enum Lapse: Equatable { case grace, retry }
    @Published private(set) var lapse: Lapse?
    /// The original transaction of this Apple Account's purchase in billing retry: like one
    /// refunded (`ended`), it covers no computer that holds it, awake or remembered asleep.
    private(set) var retrying: String? {
        didSet { coverageChanged() }
    }
    /// Either lapse: the screen keeps Manage Subscription and offers nothing meanwhile.
    var isLapsing: Bool { lapse != nil }
    #if DEBUG
    /// For tests: a lapse `pretend` set, kept through the store's own reads, which the app's
    /// launch and each return to the front start whenever they like.
    private var pretendsLapse: Lapse?
    #endif
    /// A purchase waiting for approval, as Ask to Buy holds one: the plans say so until the App
    /// Store delivers it.
    @Published private(set) var purchaseAwaitingApproval = false
    /// Restore Subscription under way on the Pilot Light Is On screen.
    @Published private(set) var restoring = false
    /// Each of the owner's computers, by admin host, as `GET /v1/pilot-light` last answered.
    @Published private(set) var computers: [String: Computer] = [:] {
        didSet { remember() }
    }
    /// Each computer whose Pilot Light was on when it last answered, by admin host, with the
    /// expiry the relay gave it, or the time it answered when the relay gave none. Kept across
    /// launches, never with its purchase, only the original transaction of an App Store one:
    /// one that doesn't answer still covers the owner, until that time and the relay's grace
    /// pass. Read again at each refresh while empty, since a launch prewarmed before the first
    /// unlock can't read its file and takes none.
    @Published private(set) var remembered: [String: Remembered] = PilotLightStore.saved() {
        didSet { coverageChanged() }
    }
    struct Remembered: Codable, Equatable {
        var until: Date
        /// The purchase's original transaction (see `purchase(of:)`).
        var purchase: String?
    }
    static let rememberedFile = UnbackedRecord(file: SavedJSON.directory.appendingPathComponent("pilot-light-on.json"))
    private static func saved() -> [String: Remembered] {
        rememberedFile.read().flatMap { try? JSONDecoder().decode([String: Remembered].self, from: $0) } ?? [:]
    }
    /// This iPhone's own original transactions that StoreKit shows refunded (see `ended(_:live:)`),
    /// as the last refresh read them.
    @Published private(set) var ended: Set<String> = [] {
        didSet { coverageChanged() }
    }
    /// How long the relay counts a purchase past its expiry while the store catches up.
    static let grace: TimeInterval = 3 * 24 * 3600
    /// Set once notifications that interrupt have been asked for (see `coverageChanged`).
    static let askedKey = "pilotLightAskedForAlerts"

    /// How many Offline Alert changes each computer has answered, or failed to, by admin host:
    /// a read sent before the count moved is older than the change's answer (`newer`).
    private(set) var alertAnswers: [String: Int] = [:]

    enum Computer: Equatable {
        case status(PilotLightStatus)
        /// Its connector predates Pilot Light: every released connector before it answers 404,
        /// naming its version, which says how it gets the update.
        case tooOld(Update)
    }

    /// How a computer too old for Pilot Light gets the update: a release from 1.1.0 on updates
    /// itself; one before it, a pre-release, a build from source or one that didn't say needs
    /// the latest installed.
    enum Update: Equatable {
        case itself, install

        init(connector version: String?) {
            // A plain release number, as the connector's own `semver` reads one.
            let parts = (version ?? "").split(separator: ".", omittingEmptySubsequences: false)
            let numbers = parts.compactMap { part in Int(part).flatMap { $0 >= 0 && "\($0)" == part ? $0 : nil } }
            self = parts.count == 3 && numbers.count == 3 && !numbers.lexicographicallyPrecedes([1, 1, 0]) ? .itself : .install
        }
    }

    private var updates: Task<Void, Never>?
    private var statusUpdates: Task<Void, Never>?
    /// Each computer's admin host, and the purchase it was handed and when.
    private var sent: [String: (proof: String, at: Date)] = [:]
    /// When one of the owner's computers last answered a read. Readable for tests.
    private(set) var lastLook: Date?
    static let lookEvery: TimeInterval = 60
    /// How long a computer that took a purchase but doesn't have Pilot Light on waits to be
    /// handed it again: a Play purchase back from account hold keeps its token, and the
    /// computer's connector asks the relay about a refused one again only once it's handed.
    static let handAgainEvery: TimeInterval = 3600
    /// The most computers one subscription covers: the relay's `MAX_CONNECTORS`.
    static let computersPerSubscription = 10
    /// Each computer's read under way, by admin host: another look waits on it rather than ask again.
    private var reading: [String: Task<Void, Never>] = [:]
    /// Sign-outs so far: an answer to a read begun before one is dropped.
    private var forgotten = 0
    /// The Pilot Light screen's read is under way (`look`).
    @Published private(set) var looking = false
    private var looks = 0
    /// The purchase (its original transaction) whose hand-off has ended for this owner after
    /// their computers were read. Set as a `forward` ends; cleared at Sign Out and as the
    /// purchase leaves.
    @Published private var tried: String?
    /// A read of the computers has ended since launch or the last Sign Out, whether or not it
    /// reached any.
    private var readEnded = false
    /// This iPhone's purchase has been handed to this owner's computers after they were read, and
    /// the hand-off ended, whatever it reached: the computers have said all they will for now.
    /// Never anything in flight, so a later look or hand-off never takes it back.
    var lookFinished: Bool {
        tried != nil && tried == transaction.flatMap(Self.originalTransaction(of:))
    }

    /// What covers the owner: a purchase on this iPhone's App Store account, or one a computer
    /// holds that the relay takes, bought through another store.
    enum Coverage: Equatable {
        /// The Pilot Light screen offers Apple's management sheet.
        case own
        /// The screen shows Pilot Light on, with no offer and no management sheet: the store
        /// it was bought from manages it.
        case elsewhere
        /// The screen offers the subscription.
        case none
    }

    var coverage: Coverage { Self.coverage(entitled: transaction != nil, computers: computers, remembered: remembered, ended: notCovering, now: .now) }
    /// Some computer has Pilot Light on, as it answered or as it's remembered: what covers
    /// besides this iPhone's purchase. The page's title and the purchase's test say Pilot Light
    /// is on only then.
    var computerHasIt: Bool { Self.coverage(entitled: false, computers: computers, remembered: remembered, ended: notCovering, now: .now) != .none }
    /// This iPhone's own purchases that no computer holding them counts for: refunded, or in billing retry.
    private var notCovering: Set<String> { retrying.map { ended.union([$0]) } ?? ended }
    /// Never offered again while covered, so nobody pays twice.
    var isActive: Bool { coverage != .none }

    /// What the Pilot Light screen shows: this iPhone's own purchase (one in billing retry too),
    /// with the line naming another subscription when a computer holds one; Pilot Light on, when
    /// a computer covers; and otherwise the plans, saying meanwhile that its read is under way.
    enum Offer: Equatable {
        case own(anotherSubscription: Bool)
        case status
        /// Pilot Light on through a computer before StoreKit's first read this launch, when the
        /// purchase may be this iPhone's: on, with neither the line naming another store nor
        /// Restore Subscription.
        case statusUnread
        case plans(looking: Bool)
    }

    /// Coverage as the Pilot Light screen shows it: a subscription in billing retry is still the
    /// iPhone's own, so Manage Subscription stays and no offer shows over it.
    var shownCoverage: Coverage { isLapsing ? .own : coverage }

    /// This iPhone's plan and price, or in the free month when it ends and the price of the plan
    /// it renews into, or once a paid plan won't renew the day it ends (`PilotLightCopy.planLine`).
    var planLine: String? {
        guard let plan else { return nil }
        let priced = freeUntil == nil ? plan : renewal ?? plan
        return PilotLightCopy.planLine(priced.id, price: priced.displayPrice, freeUntil: freeUntil, paidUntil: paidUntil,
                                       renews: willAutoRenew, now: .now)
    }

    /// `purchasing` while a purchase the screen began hasn't completed: the plans stay up through
    /// a covering answer meanwhile, so the purchase's completion still runs.
    func offer(purchasing: Bool = false) -> Offer {
        Self.offer(shownCoverage, looking: looking,
                   anotherSubscription: Self.anotherSubscription(own: transaction, willAutoRenew: willAutoRenew, computers: computers, now: .now),
                   purchasing: purchasing, read: readOnce)
    }

    static func offer(_ coverage: Coverage, looking: Bool, anotherSubscription: Bool, purchasing: Bool = false, read: Bool = true) -> Offer {
        switch coverage {
        case .own: .own(anotherSubscription: anotherSubscription)
        case .elsewhere where !purchasing: read ? .status : .statusUnread
        case .elsewhere, .none: .plans(looking: looking)
        }
    }

    /// This iPhone's purchase renews while a computer read this launch holds a live one from
    /// another subscription: a Google Play one, or an App Store one with another original
    /// transaction. Two of the owner's would both renew. The relay checked the computer's, so
    /// reading its transaction is a match, not a trust check. Not while the owner has more
    /// computers than one subscription covers, read or not (`PilotLightComputers.owned`), where
    /// both are needed.
    static func anotherSubscription(own: String?, willAutoRenew: Bool, computers: [String: Computer], now: Date) -> Bool {
        guard let own, willAutoRenew, PilotLightComputers.owned(computers) <= computersPerSubscription else { return false }
        return computers.values.contains {
            guard case .status(let status) = $0, status.active, let expires = status.expires, expires > now, let proof = status.proof else { return false }
            return proof.hasPrefix("play:") || proof.hasPrefix("apple:") && purchase(of: proof) != originalTransaction(of: own)
        }
    }

    /// The original transaction of an App Store purchase a computer holds, nil for another
    /// store's.
    static func purchase(of proof: String?) -> String? {
        guard let proof, proof.hasPrefix("apple:") else { return nil }
        return originalTransaction(of: String(proof.dropFirst(6)))
    }

    /// A signed transaction's `originalTransactionId`, from its payload.
    static func originalTransaction(of jws: String) -> String? {
        let parts = jws.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 3 else { return nil }
        guard let payload = MailboxSeal.decodeBase64URL(String(parts[1])),
              let fields = try? JSONSerialization.jsonObject(with: payload.shallowJSON()) as? [String: Any] else { return nil }
        return fields["originalTransactionId"] as? String
    }

    /// `entitled` is any purchase this iPhone holds, one in a billing grace period, past its
    /// expiry, included: the relay still takes it, and Apple's sheet is where to fix the payment.
    /// A computer that hasn't answered this launch counts as it last said, until its time in
    /// `remembered` and the relay's grace pass. An answer of one asleep since lapses the same way.
    /// One holding a purchase of this iPhone's own that StoreKit shows `ended` doesn't count,
    /// asleep or not.
    static func coverage(entitled: Bool, computers: [String: Computer], remembered: [String: Remembered], ended: Set<String>, now: Date) -> Coverage {
        if entitled { return .own }
        let answered = computers.values.contains {
            if case .status(let status) = $0 {
                status.active && now <= (status.expires ?? status.answered) + grace && purchase(of: status.proof).map(ended.contains) != true
            } else { false }
        }
        let unanswered = remembered.contains { host, entry in
            computers[host] == nil && now <= entry.until + grace && entry.purchase.map(ended.contains) != true
        }
        return answered || unanswered ? .elsewhere : .none
    }

    /// The computers to keep: each answer replaces its computer's, on with its expiry or the
    /// time it answered, and dropped when off or too old for Pilot Light. One past its time and
    /// the relay's grace, one no longer among the owner's (`owners`, when the owner's network
    /// is known), and one whose computer has answered on another host (`superseded`) drop out.
    static func remembering(_ remembered: [String: Remembered], computers: [String: Computer], owners: Set<String>,
                            superseded: Set<String> = [], now: Date) -> [String: Remembered] {
        var kept = remembered.filter { host, entry in
            let host = Discovery.normalizedHost(host)
            return now <= entry.until + grace && (owners.isEmpty || owners.contains(host)) && !superseded.contains(host)
        }
        for (host, computer) in computers {
            if case .status(let status) = computer, status.active {
                kept[host] = Remembered(until: status.expires ?? status.answered, purchase: purchase(of: status.proof))
            } else {
                kept[host] = nil
            }
        }
        return kept
    }

    /// The hosts each listed computer names beside the admin host it answered on this launch:
    /// what's remembered of one of them is that computer's older answer.
    static func superseded(_ machines: [OwnerSharing.Machine], computers: [String: Computer]) -> Set<String> {
        Set(machines.filter { computers[$0.adminHost] != nil }.flatMap { machine in
            machine.apps.compactMap(\.host).filter { $0 != machine.adminHost }
        })
    }

    /// Into what's saved, as just read, so a launch that read nothing doesn't write over it.
    func remember() {
        let saved = Self.saved()
        let kept = Self.remembering(saved, computers: computers, owners: NodeManager.shared.ownersHosts,
                                    superseded: Self.superseded(OwnerSharing.shared.machines, computers: computers), now: .now)
        if kept != remembered { remembered = kept }
        if kept != saved { Self.rememberedFile.write(try? JSONEncoder().encode(kept)) }
    }

    /// Stop Using My Own Computers and Sign Out: none of the owner's computers is remembered.
    func ownerForgotten() {
        forgotten += 1
        reading = [:]
        readEnded = false
        tried = nil
        computers = [:]
        remembered = [:]
        Self.rememberedFile.write(nil)
    }

    /// Pilot Light covers this phone and notifications that interrupt haven't been asked for:
    /// until they are, the Offline Alert would arrive quietly. The launcher asks, once it's on
    /// screen and unlocked with nothing over it (see `askForAlerts`), never over the lock or
    /// an app opening.
    @Published private(set) var owesAlertsQuestion = false

    /// Whatever covered this phone first (a purchase here or restored, Ask to Buy approved
    /// later, or one through another store), the question is owed.
    func coverageChanged() {
        owesAlertsQuestion = coverage != .none && !UserDefaults.standard.bool(forKey: Self.askedKey)
    }

    /// The owed question, once, then this phone's own purchase sends its test, which arrives
    /// as the alerts will.
    func askForAlerts() async {
        await Self.askOnce(defaults: .standard) { await PushRegistration.shared.askForFullAuthorization() }
        owesAlertsQuestion = false
        if transaction != nil { await PilotLightTest.sendIfDue() }
    }

    /// The question while it's up, so a caller that comes meanwhile (refresh, before its
    /// test) waits for the answer.
    private static var asking: Task<Void, Never>?

    static func askOnce(defaults: UserDefaults, _ ask: @escaping @MainActor () async -> Void) async {
        if let asking { return await asking.value }
        guard !defaults.bool(forKey: askedKey) else { return }
        let task = Task { await ask() }
        asking = task
        await task.value
        defaults.set(true, forKey: askedKey)
        asking = nil
    }

    /// At launch: purchases made elsewhere (another iPhone, a renewal) arrive as updates,
    /// and a renewal turned off or on, in Apple's sheet or Settings, as a status update.
    func start() {
        guard updates == nil else { return }
        updates = Task { [weak self] in
            for await result in Transaction.updates {
                if case .verified(let transaction) = result { await transaction.finish() }
                await self?.refresh()
            }
        }
        statusUpdates = Task { [weak self] in
            for await _ in Product.SubscriptionInfo.Status.updates { await self?.refresh() }
        }
        Task {
            await refresh()
            // Not in the test host, whose sweep would take the self key the tests make.
            if !NodeManager.isRunningTests { sweepTestKey() }
        }
    }

    /// A purchase's end on the store screen: the failure to show, if any.
    func purchased(_ result: Result<Product.PurchaseResult, any Error>, apps: [WebApp]) async -> String? {
        switch result {
        case .success(.success(.verified(let transaction))):
            await transaction.finish()
            // Asked at once, so the test that refresh sends arrives as alerts will.
            await Self.askOnce(defaults: .standard) { await PushRegistration.shared.askForFullAuthorization() }
            // On as soon as StoreKit says so. The computers hear of it after, without holding
            // the screen: one that's slow to answer would leave it on the plans.
            await refresh(handingOff: false)
            Task {
                await handOn()
                await loadComputers(apps: apps)
            }
        case .success(.success(.unverified(_, let error))):
            return error.localizedDescription
        case .failure(let error):
            return error.localizedDescription
        case .success(.pending):
            purchaseAwaitingApproval = true
        default:
            break // cancelled
        }
        return nil
    }

    /// Restore Subscription where a computer covers: what it found, for the screen that asked
    /// to show for its visit, or nil when the person cancelled the sign-in. None found only
    /// while StoreKit shows no subscription either, one in billing retry included.
    func restore(sync: () async throws -> Void = { try await AppStore.sync() }) async -> String? {
        guard !restoring else { return nil }
        restoring = true
        defer { restoring = false }
        var problem: String?
        do {
            try await sync()
        } catch StoreKitError.userCancelled {
            return nil
        } catch {
            problem = error.localizedDescription
        }
        await refresh(handingOff: false)
        // As after a purchase: what was found shows at once, and the computers hear after.
        Task { await handOn() }
        return problem ?? (shownCoverage == .elsewhere ? PilotLightCopy.noneToRestore : nil)
    }

    /// The key only the test after a purchase is sealed to (`PilotLightTest`) goes once this
    /// iPhone holds no purchase.
    func sweepTestKey() {
        guard transaction == nil else { return }
        PushKeys.delete(host: PushKeys.selfHost)
        PushRegistration.shared.syncRelay()
    }

    /// Reads the purchase that covers now, and sends it on unless `handingOff` is false, as in
    /// background refresh, where a computer that doesn't answer would use up the task.
    func refresh(handingOff: Bool = true) async {
        // A task of its own, which a cancelled caller doesn't cancel, so the next refresh
        // never waits on one left partway.
        let section = Task { [previous = refreshing] in
            await previous?.value
            await readAndApply()
        }
        refreshing = section
        await section.value
        coverageChanged()
        if handingOff { await handOn() }
    }

    /// The purchase sent on to the computers, then this phone's test.
    private func handOn() async {
        await forward()
        // Owed until the relay says it reached this phone: tried at each refresh, which every
        // return to the front brings.
        if transaction != nil { await PilotLightTest.sendIfDue() }
    }

    /// The latest refresh's reads and applies, which the next refresh waits for: reads never
    /// overlap, and an older read can't land after a newer one.
    private var refreshing: Task<Void, Never>?

    /// What `refresh` reads from StoreKit, and the state it applies from it. A read StoreKit
    /// doesn't answer in time ends the refresh with nothing applied: the page, the computers and
    /// the reminders stay as the last read left them, and the next refresh reads again. Only a
    /// product (`product`) the store doesn't give in time reads as none, as when it fails.
    private func readAndApply() async {
        if remembered.isEmpty { remembered = Self.saved() }
        guard let entitled = await answered(Self.entitled), let bought = await answered(Self.bought) else { return }
        let (latest, live) = entitled
        let ended = Self.ended(bought, live: live)
        guard let renews = await answered({ if let latest { await self.readsRenewal(latest.transaction) } else { true } }) else { return }
        // Asked of the store again only as the plan changes, or until it answers.
        let planID = latest?.transaction.productID
        let plan = if planID == self.plan?.id { self.plan } else { await product(planID) }
        guard let lapsed = await answered(Self.lapse) else { return }
        // The reminders give the price of the plan the free month renews into, which a switch of
        // plan in the free month changes. A later read that finds another replaces them.
        guard let renewsInto = await answered({ () -> String? in if let latest { await Self.renewsInto(latest.transaction) } else { nil } }) else { return }
        let renewal = if let renewsInto, renewsInto != plan?.id { await product(renewsInto) } else { plan }
        // Applied together once every read is in, so no state shows half of one read.
        if ended != self.ended { self.ended = ended }
        everBought = bought.contains(where: \.verified)
        // A purchase found again, as a restore finds one, goes to every computer again.
        if latest != nil, transaction == nil { sent = [:] }
        transaction = latest?.jws
        refundable = latest.flatMap { $0.transaction.isFreeMonth ? nil : $0.transaction.id }
        // Only while the free month is ahead: in billing grace after it, its end has passed.
        freeUntil = latest.flatMap { $0.transaction.isFreeMonth && $0.expires > .now ? $0.expires : nil }
        paidUntil = latest.flatMap { $0.transaction.isFreeMonth ? nil : $0.expires }
        if transaction != nil { purchaseAwaitingApproval = false }
        willAutoRenew = renews
        self.plan = plan
        #if DEBUG
        lapse = lapsed?.lapse ?? pretendsLapse
        #else
        lapse = lapsed?.lapse
        #endif
        retrying = lapsed?.lapse == .retry ? lapsed?.original : nil
        self.renewal = renewal
        readOnce = true
        await TrialReminder.update(for: latest?.transaction, price: renewal.flatMap { PilotLightCopy.priced($0.displayPrice, plan: $0.id) },
                                   willAutoRenew: renews)
    }

    /// Whether the subscription renews, as `renews` reads it. Tests hold a read back while a
    /// second refresh starts.
    var readsRenewal: (StoreKit.Transaction) async -> Bool = { await PilotLightStore.renews($0) }

    /// The product the store sells as `id`, or nil where it can't say: one it doesn't give in
    /// time reads as one it couldn't give, so the rest of the read still applies.
    private func product(_ id: String?) async -> Product? {
        guard let id else { return nil }
        return await answered { await self.readsProduct(id) } ?? nil
    }

    /// The product the store sells as an ID, as `Product.products` reads it. Tests hold a fetch
    /// back.
    var readsProduct: (String) async -> Product? = { try? await Product.products(for: [$0]).first }

    /// How long a refresh waits on each of StoreKit's answers: a minute, as Android waits on
    /// Google Play's. Tests end the wait when they choose.
    var waitsForAnswer: () async -> Void = { try? await Task.sleep(for: .seconds(60)) }

    /// `read`'s answer, or nil once `waitsForAnswer` ends first. The read is left to finish on
    /// its own, since a StoreKit query needn't stop when cancelled, so no refresh waits behind it.
    private func answered<T: Sendable>(_ read: @escaping @MainActor () async -> T) async -> T? {
        let first = FirstResult<T?>()
        let timer = Task { @MainActor in
            await self.waitsForAnswer()
            first.offer(nil)
        }
        Task { @MainActor in first.offer(await read()) }
        let answer = await first.value
        timer.cancel()
        return answer
    }

    /// The covering purchase StoreKit lists, the latest to expire, and every live original transaction.
    nonisolated static func entitled() async -> (latest: (jws: String, expires: Date, transaction: StoreKit.Transaction)?, live: Set<String>) {
        var latest: (jws: String, expires: Date, transaction: StoreKit.Transaction)?
        var live: Set<String> = []
        for await result in Transaction.currentEntitlements {
            guard case .verified(let transaction) = result, productIDs.contains(transaction.productID),
                  transaction.revocationDate == nil, let expires = transaction.expirationDate else { continue }
            live.insert(String(transaction.originalID))
            if latest.map({ expires > $0.expires }) ?? true { latest = (result.jwsRepresentation, expires, transaction) }
        }
        return (latest, live)
    }

    /// Every Pilot Light transaction this Apple Account made, as `ended` reads them.
    nonisolated static func bought() async -> [Bought] {
        var bought: [Bought] = []
        for await result in Transaction.all {
            let transaction = result.unsafePayloadValue
            guard productIDs.contains(transaction.productID) else { continue }
            let verified = if case .verified = result { true } else { false }
            bought.append(Bought(original: String(transaction.originalID), purchased: transaction.purchaseDate,
                                 revoked: transaction.revocationDate != nil, verified: verified))
        }
        return bought
    }

    /// A transaction as `Transaction.all` lists it, as far as `ended` reads it.
    struct Bought {
        var original: String
        var purchased: Date
        var revoked: Bool
        var verified: Bool
    }

    /// This iPhone's own original transactions that StoreKit shows refunded: the latest
    /// transaction of each, by when it was bought, verified and revoked, and none live. One
    /// expired, or missing, is no sign of a refund: billing retry and a renewal StoreKit hasn't
    /// heard of yet look the same. An earlier period refunded doesn't end the renewals after it,
    /// nor does one that doesn't verify, latest or not: only a signed refund ends a purchase.
    static func ended(_ bought: [Bought], live: Set<String>) -> Set<String> {
        let latest = Dictionary(bought.map { ($0.original, $0) }) { $0.purchased >= $1.purchased ? $0 : $1 }
        return Set(latest.values.filter { $0.verified && $0.revoked }.map(\.original)).subtracting(live)
    }

    /// What the subscription's renewal info says, true when it can't say.
    nonisolated static func renews(_ transaction: StoreKit.Transaction) async -> Bool {
        guard case .verified(let info)? = await transaction.subscriptionStatus?.renewalInfo else { return true }
        return info.willAutoRenew
    }

    /// The plan the subscription renews into: its own, unless the person switched plans.
    nonisolated static func renewsInto(_ transaction: StoreKit.Transaction) async -> String? {
        guard case .verified(let info)? = await transaction.subscriptionStatus?.renewalInfo else { return nil }
        return info.autoRenewPreference
    }

    /// The subscription's original transaction, which the test is sent once for.
    nonisolated static func originalID() async -> String? {
        for await result in Transaction.currentEntitlements {
            if case .verified(let transaction) = result, productIDs.contains(transaction.productID) { return String(transaction.originalID) }
        }
        return nil
    }

    #if DEBUG
    /// For tests: this iPhone's purchase, as the App Store would sign it, whether it's lapsing,
    /// and whether it renews. A lapsing purchase is in Apple's grace period, and with none, in
    /// billing retry, as StoreKit lists them.
    func pretend(purchase: String?, lapsing: Bool, renewing: Bool = true) {
        transaction = purchase
        lapse = lapsing ? purchase == nil ? .retry : .grace : nil
        pretendsLapse = lapse
        willAutoRenew = renewing
    }

    /// For tests: a purchase waiting for approval, and a read under way.
    func pretend(awaitingApproval: Bool, looking: Bool) {
        purchaseAwaitingApproval = awaitingApproval
        self.looking = looking
    }
    #endif

    /// The free month Monthly, the plan picked first, offers this Apple Account: nil while it
    /// offers none.
    nonisolated static func freeMonth() async -> Product.SubscriptionPeriod? {
        guard let subscription = try? await Product.products(for: [monthly]).first?.subscription,
              let offer = subscription.introductoryOffer, offer.paymentMode == .freeTrial,
              await subscription.isEligibleForIntroOffer else { return nil }
        return offer.period
    }

    /// When the free month would end if it started now.
    nonisolated static func freeMonthEnds(_ period: Product.SubscriptionPeriod) -> Date? {
        let unit: Calendar.Component = switch period.unit {
        case .day: .day
        case .week: .weekOfYear
        case .month: .month
        case .year: .year
        @unknown default: .month
        }
        return freeMonthEnds(adding: period.value, unit, to: .now, in: .current)
    }

    /// The App Store counts its month in the Gregorian calendar, whatever calendar the person
    /// reads dates in, and doesn't say which time zone it counts in. So the end is the earliest of
    /// the month counted in their zone, in UTC and in US Pacific time, and no day shown from it is
    /// after the store's. It's shown in their zone.
    nonisolated static func freeMonthEnds(adding value: Int, _ unit: Calendar.Component, to start: Date, in person: Calendar) -> Date? {
        [person.timeZone, .gmt, TimeZone(identifier: "America/Los_Angeles")].compactMap { zone -> Date? in
            guard let zone else { return nil }
            var gregorian = Calendar(identifier: .gregorian)
            gregorian.timeZone = zone
            return gregorian.date(byAdding: unit, value: value, to: start)
        }.min()
    }

    /// StoreKit's renewal state for this Apple Account's subscription, with its original transaction.
    nonisolated static func lapse() async -> (lapse: Lapse, original: String)? {
        for id in productIDs {
            guard case .verified(let transaction)? = await Transaction.latest(for: id),
                  let state = await transaction.subscriptionStatus?.state else { continue }
            if state == .inGracePeriod { return (.grace, String(transaction.originalID)) }
            if state == .inBillingRetryPeriod { return (.retry, String(transaction.originalID)) }
        }
        return nil
    }

    /// Reads each of the owner's computers' Pilot Light, then hands each what it lacks.
    func loadComputers(apps: [WebApp]) async {
        if await readComputers(apps: apps, fresh: false) { await forward() }
    }

    /// The Pilot Light screen's look: `looking` while its read is under way, not its hand-off.
    /// It lists the computers afresh, so one found since the last listing is read too.
    func look(apps: [WebApp]) async {
        looks += 1
        let look = looks, owner = forgotten
        looking = true
        _ = await readComputers(apps: apps, fresh: true)
        if look == looks { looking = false }
        // Tried even when nothing could be asked, since its end is what `lookFinished` waits for.
        if owner == forgotten { await forward() }
        // A computer refusing the purchase that covers here, lapsed say, which StoreKit may
        // announce no change for: StoreKit is read again, so an open screen follows it, and once
        // per refusal, so a refusal StoreKit doesn't share isn't read again at every look.
        let refused = Self.refuses(computers, own: transaction)
        if refused, !refusalRead { await refresh(handingOff: false) }
        refusalRead = refused
    }

    /// The last look found a computer refusing this iPhone's purchase, and read StoreKit again (see `look`).
    private var refusalRead = false

    /// Whether a computer refuses the purchase `own` signs, or a renewal of it.
    static func refuses(_ computers: [String: Computer], own: String?) -> Bool {
        guard let original = own.flatMap(originalTransaction(of:)) else { return false }
        return computers.values.contains {
            if case .status(let status) = $0 { status.refused && purchase(of: status.proof) == original } else { false }
        }
    }

    /// A row reads not watching yet (`SleepAlert.row`) for a computer that's online to ask:
    /// covered, its Offline Alert on, and the relay not hearing from it.
    static func awaitsWatch(_ computers: [String: Computer], covered: Bool, online: Set<String>) -> Bool {
        PilotLightComputers.withSleepAlert(computers, covered: covered).contains { host in
            guard online.contains(host), case .status(let status) = computers[host] else { return false }
            return SleepAlert(status).on && !status.watched
        }
    }

    /// The Pilot Light screen's looks while it's open: each `lookEvery`, until the screen goes.
    /// While on, a refund or a lapse a computer learns of shows. While off, a purchase another
    /// phone handed a computer shows, so the owner isn't offered a second. While a row reads
    /// not watching yet, the first comes sooner (`first`), since a computer checks in within
    /// seconds of taking a purchase.
    func lookWhileCovered(apps: [WebApp], first: Duration = .seconds(15), every: Duration = .seconds(lookEvery)) async {
        var wait = Self.awaitsWatch(computers, covered: isActive, online: NodeManager.shared.ownersOnlineHosts) ? first : every
        while !Task.isCancelled {
            do { try await Task.sleep(for: wait) } catch { return }
            await look(apps: apps)
            wait = every
        }
    }

    /// Reads each of the owner's computers' Pilot Light: the counts its apps keep, and
    /// whether its connector is too old for Pilot Light. Each answer counts as it lands. False
    /// when nothing could be asked or a Sign Out came meanwhile.
    private func readComputers(apps: [WebApp], fresh: Bool) async -> Bool {
        let forgotten = forgotten, asked = alertAnswers
        defer { if forgotten == self.forgotten { readEnded = true } }
        let sharing = OwnerSharing.shared
        if fresh { await sharing.refresh(apps: apps) } else { await sharing.refreshIfStale(apps: apps) }
        guard forgotten == self.forgotten, let session = NodeManager.shared.owner.makeSession(timeout: 20) else { return false }
        defer { session.finishTasksAndInvalidate() }
        let hosts = Self.asking(sharing.machines.map(\.adminHost), online: NodeManager.shared.ownersOnlineHosts)
        for read in hosts.map({ read($0, session: session, asked: asked) }) { await read.value }
        guard forgotten == self.forgotten else { return false }
        // One no longer among the owner's computers drops out, and one asleep keeps its last answer.
        let machines = Set(sharing.machines.map(\.adminHost))
        let kept = computers.filter { machines.contains($0.key) }
        if kept != computers { computers = kept } else { remember() }
        return true
    }

    private func read(_ host: String, session: URLSession, asked: [String: Int]) -> Task<Void, Never> {
        if let read = reading[host] { return read }
        let forgotten = forgotten
        let read = Task {
            let computer: Computer?
            do {
                computer = .status(try await AdminClient(host: host, session: session).send("GET", "/v1/pilot-light", as: PilotLightStatus.self))
            } catch AdminError.notFound(_, let version) {
                computer = .tooOld(Update(connector: version))
            } catch {
                computer = nil
            }
            guard forgotten == self.forgotten else { return }
            reading[host] = nil
            guard let computer else { return }
            lastLook = .now
            computers[host] = newer(computer, on: host, asked: asked)
        }
        reading[host] = read
        return read
    }

    /// Of the owner's computers, those to ask: the ones listed online. One listed offline
    /// (asleep) is asked nothing, as `OwnerSharing.load` asks it nothing, so the screen never
    /// waits out its timeout, and it keeps its last answer.
    static func asking(_ hosts: [String], online: Set<String>) -> [String] {
        hosts.filter(online.contains)
    }

    /// The owner's computers answered, or Ovenlight came to the front: they're read again, at
    /// most once a minute, so a purchase reaches each, one set up later included.
    func computersAnswered(apps: [WebApp]) async {
        if let lastLook, Date.now.timeIntervalSince(lastLook) < Self.lookEvery { return }
        await loadComputers(apps: apps)
    }

    /// Changes a computer's Offline Alert by a body `SleepAlert.change` made. The connector
    /// answers with its view, which shows from then on, unless a Sign Out came meanwhile.
    func changeAlerts(_ body: Data, on host: String, session given: URLSession? = nil) async throws {
        guard let session = given ?? NodeManager.shared.owner.makeSession(timeout: 20) else { throw AdminError.unreachable }
        defer { session.finishTasksAndInvalidate() }
        defer { alertAnswers[host, default: 0] += 1 }
        let forgotten = forgotten
        let answer = try await AdminClient(host: host, session: session)
            .send("PUT", "/v1/pilot-light/alerts", json: body, as: PilotLightStatus.self)
        if forgotten == self.forgotten { computers[host] = .status(answer) }
    }

    /// `computer` as a read sent when the counts were `asked` answered it, with the Offline Alert
    /// settings of a change answered since, which are newer.
    private func newer(_ computer: Computer, on host: String, asked: [String: Int]) -> Computer {
        guard alertAnswers[host] != asked[host], case .status(var status) = computer, case .status(let changed) = computers[host] else { return computer }
        status.alerts = changed.alerts
        status.alertsDefault = changed.alertsDefault
        status.quiet = changed.quiet
        status.utcOffset = changed.utcOffset
        return .status(status)
    }

    /// Hands each computer what `handOffs` says, and takes their answers (`took`). Each end, one
    /// with nothing to hand included, marks this iPhone's purchase `tried`: if a read of the
    /// computers had ended as it began, the owner and purchase are still those it began with,
    /// and it wasn't cancelled (a closed page's look), which would end it without trying.
    func forward() async {
        let forgotten = forgotten, read = readEnded, purchase = transaction.flatMap(Self.originalTransaction(of:))
        defer {
            if read, !Task.isCancelled, let purchase, forgotten == self.forgotten,
               purchase == transaction.flatMap(Self.originalTransaction(of:)) { tried = purchase }
        }
        guard let (proof, hosts) = Self.handOffs(own: proof, computers: computers, sent: sent, online: NodeManager.shared.ownersOnlineHosts),
              let session = NodeManager.shared.owner.makeSession(timeout: 30) else { return }
        defer { session.finishTasksAndInvalidate() }
        let asked = alertAnswers
        var answers: [String: Computer] = [:]
        for host in hosts {
            do {
                answers[host] = .status(try await AdminClient(host: host, session: session)
                    .send("PUT", "/v1/pilot-light", body: ["proof": proof], as: PilotLightStatus.self))
            } catch AdminError.notFound(_, let version) {
                answers[host] = .tooOld(Update(connector: version))
            } catch {
                // Tried again as the computers next answer.
            }
        }
        if forgotten == self.forgotten { took(answers, proof: proof, asked: asked) }
    }

    /// The computers' answers to a hand-off, sent when the change counts were `asked`. One
    /// that took it isn't handed it again for an hour (`handAgainEvery`); one that didn't is
    /// tried again as the computers next answer. Once one has Pilot Light on, every app registers again, as at a
    /// return to the front, and its connector's answer says `notifies`, which the mailbox and
    /// background refresh go by.
    func took(_ answers: [String: Computer], proof: String, asked: [String: Int]) {
        for (host, computer) in answers {
            if case .status = computer { sent[host] = (proof, .now) }
            computers[host] = newer(computer, on: host, asked: asked)
        }
        guard answers.values.contains(where: { if case .status(let status) = $0 { status.active } else { false } }) else { return }
        PushRegistration.shared.registerAgain()
        NodeManager.shared.registerForNotifications()
    }

    /// What to hand on, and to which computers: this iPhone's own purchase or, with none here,
    /// one a computer holds that the relay takes, whatever store sold it, to each computer
    /// with none the relay takes that wasn't handed it in the last hour. A computer whose purchase
    /// the relay takes keeps it, so two phones with a purchase each don't take turns replacing it.
    /// One listed offline (`online` lacks it) is handed nothing until it's back.
    static func handOffs(own: String?, computers: [String: Computer], sent: [String: (proof: String, at: Date)],
                         online: Set<String>, now: Date = .now) -> (proof: String, hosts: [String])? {
        let statuses = computers.compactMap { host, computer in
            if case .status(let status) = computer { (host: host, status: status) } else { nil }
        }.sorted { $0.host < $1.host }
        guard let proof = own ?? statuses.lazy.filter(\.status.active).compactMap(\.status.proof).first else { return nil }
        let hosts = statuses.filter { status in
            let handed = sent[status.host].map { $0.proof == proof && now.timeIntervalSince($0.at) < handAgainEvery } ?? false
            return !status.status.active && !handed && online.contains(status.host)
        }.map(\.host)
        return hosts.isEmpty ? nil : (proof, hosts)
    }
}

extension StoreKit.Transaction {
    /// Bought as the free month: an introductory offer that's free. A paid introductory offer is
    /// charged, so it offers a refund and sends no free-month reminders, like any other period.
    var isFreeMonth: Bool { Self.isFreeMonth(offer?.type, offer?.paymentMode) }

    static func isFreeMonth(_ type: OfferType?, _ mode: Offer.PaymentMode?) -> Bool {
        type == .introductory && mode == .freeTrial
    }
}

/// The reminders the free trial promises, 16 and 3 days before it ends, as local notifications
/// with fixed IDs, so each refresh replaces them, their days and price as they read then. Both
/// go once the subscription is set not to renew, since there's then nothing to be reminded of,
/// or isn't a trial, and each goes once its time has passed. A refresh that read no
/// subscription at all, or no price for the plan, leaves them: their own dates bound them.
enum TrialReminder {
    /// Each reminder's ID and how many days before the end it comes.
    static let reminders: [(id: String, days: Int)] = [
        ("pilotLight.trialReminder.16", 16),
        ("pilotLight.trialReminder.3", 3),
    ]
    static var ids: [String] { reminders.map(\.id) }
    /// In the reminders' userInfo: a tap opens the Pilot Light screen.
    static let marker = "pilotLightTrial"

    /// `price` with its period, as `PilotLightCopy.priced` gives it.
    static func content(ends: Date, price: String) -> UNNotificationContent {
        let content = UNMutableNotificationContent()
        content.title = PilotLightCopy.trialEndsTitle(ends)
        content.body = PilotLightCopy.trialEndsBody(ends, price: price)
        content.threadIdentifier = PushPresentation.pilotLight
        content.sound = .default
        content.userInfo = [marker: true]
        return content
    }

    /// The trial's end: nil unless the transaction is a trial's.
    static func ends(_ transaction: StoreKit.Transaction) -> Date? {
        transaction.isFreeMonth ? transaction.expirationDate : nil
    }

    /// The reminders still ahead of `now` for a trial that renews and ends at `ends`, and when:
    /// 10:00 on the day that many days before the end, with no time zone, so the phone's own
    /// applies wherever it is by then. The 16-day one then lands 15 days 14 hours to 16 days 14
    /// hours before the end, an hour more or less across a clock change, inside the 15 to 21 days
    /// the law asks for. The day is worked out in the time zone the phone is in when it's
    /// scheduled: after a change of time zone, the reminder is rescheduled at the next refresh,
    /// and until then can fire up to a few hours inside 15 days.
    static func due(ends: Date?, now: Date, calendar: Calendar = .current) -> [(id: String, at: DateComponents)] {
        guard let ends else { return [] }
        return reminders.compactMap { reminder in
            guard let day = calendar.date(byAdding: .day, value: -reminder.days, to: ends) else { return nil }
            var at = calendar.dateComponents([.year, .month, .day], from: day)
            at.hour = 10
            guard let date = calendar.date(from: at), date > now else { return nil }
            return (reminder.id, at)
        }
    }

    /// Decided and requested on the main actor, as part of `refresh`, with `price` the renewal's
    /// with its period, as `PilotLightCopy.priced` gives it.
    @MainActor static func update(for transaction: StoreKit.Transaction?, price: String?, willAutoRenew: Bool, now: Date = .now,
                                  center: UNUserNotificationCenter = .current()) async {
        guard let transaction else { return }
        let renewing = willAutoRenew ? Self.ends(transaction) : nil
        let due = Self.due(ends: renewing, now: now)
        center.removePendingNotificationRequests(withIdentifiers: ids.filter { id in !due.contains { $0.id == id } })
        // One already shown says the free month renews, which is no longer so.
        if renewing == nil { center.removeDeliveredNotifications(withIdentifiers: ids) }
        guard let renewing, let price else { return }
        for (id, at) in due {
            try? await center.add(UNNotificationRequest(identifier: id, content: content(ends: renewing, price: price),
                                                        trigger: UNCalendarNotificationTrigger(dateMatching: at, repeats: false)))
        }
    }
}

/// The notification the owner sends themself through the relay right after buying, so Pilot
/// Light shows working with no computer in reach. It's sealed to a key of this iPhone's own
/// (`PushKeys.selfHost`) as kind `test`, which the extension shows only when that key opens
/// it, and sent once per original transaction.
enum PilotLightTest {
    static let sentFile = UnbackedRecord(file: SavedJSON.directory.appendingPathComponent("pilot-light-test-sent.json"))

    static func message(title: String = PilotLightCopy.testTitle,
                        id: String = MailboxSeal.name(SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) }), now: Date = .now) -> Data {
        let fields: [String: Any] = ["v": 1, "kind": "test", "id": id, "at": Int(now.timeIntervalSince1970),
                                     "title": title, "body": PilotLightCopy.testBody]
        return (try? JSONSerialization.data(withJSONObject: fields, options: .sortedKeys)) ?? Data()
    }

    /// Sealed as a connector seals: HPKE in push's suite, the encapsulated key then the
    /// ciphertext, in base64.
    static func seal(_ plain: Data, to key: Curve25519.KeyAgreement.PublicKey) throws -> String {
        var sender = try HPKE.Sender(recipientKey: key, ciphersuite: PushSeal.suite, info: PushSeal.info)
        return (sender.encapsulatedKey + (try sender.seal(plain))).base64EncodedString()
    }

    /// `to`: this iPhone's address and the self key's grant, which the relay holds.
    static func body(proof: String, to: (token: String, grant: String), sealed: String) -> Data {
        let fields: [String: Any] = ["to": PushRegistration.address(token: to.token), "grant": to.grant, "sealed": sealed, "proof": proof]
        return (try? JSONSerialization.data(withJSONObject: fields, options: .sortedKeys)) ?? Data()
    }

    /// A test under way, so a second refresh meanwhile doesn't send another.
    @MainActor private static var sending = false

    /// The test's title as it goes: Pilot Light on once a computer has it, as the page's title
    /// says, else subscribed.
    static func title(computerHasIt: Bool) -> String {
        computerHasIt ? PilotLightCopy.testTitle : PilotLightCopy.subscribedTestTitle
    }

    /// Whether the relay's answer says the test reached the phone. It answers 200 whatever
    /// the push service said, with `{"result": {"status": ...}}`, and only `sent` means it went.
    static func reached(_ data: Data, status: Int?) -> Bool {
        guard status == 200, let answer = try? JSONSerialization.jsonObject(with: data.shallowJSON()) as? [String: Any],
              let result = answer["result"] as? [String: Any] else { return false }
        return result["status"] as? String == "sent"
    }

    /// Whether the test is still owed for this purchase: not counted yet, and iOS lets it show.
    /// While notifications are denied it stays owed, since the one test would only be dropped.
    static func owed(_ original: String, sent: [String], denied: Bool) -> Bool {
        !denied && !sent.contains(original)
    }

    #if DEBUG
    /// For tests: the registration the test goes through and the original transaction it's
    /// for, in place of the app's and StoreKit's.
    @MainActor static var pretended: (registration: PushRegistration, original: String)?
    #endif

    /// The registration the test goes through.
    @MainActor private static var registration: PushRegistration {
        #if DEBUG
        if let pretended { return pretended.registration }
        #endif
        return .shared
    }

    /// The original transaction the test is for.
    @MainActor private static func original() async -> String? {
        #if DEBUG
        if let pretended { return pretended.original }
        #endif
        return await PilotLightStore.originalID()
    }

    /// Sends the test once per original transaction, counted only once it reached the phone,
    /// and only once the alerts question has been asked, so it arrives as the alerts will.
    @MainActor
    static func sendIfDue() async {
        guard UserDefaults.standard.bool(forKey: PilotLightStore.askedKey) else { return }
        let registration = Self.registration
        let sent = { sentFile.read().flatMap { try? JSONDecoder().decode([String].self, from: $0) } ?? [] }
        guard !sending else { return }
        sending = true
        defer { sending = false }
        // Read now rather than trusted from the last look: a return to the front reads it
        // apart from this, and the person may have just allowed them in Settings.
        await registration.readAuthorization()
        guard let proof = PilotLightStore.shared.proof, registration.token != nil,
              let original = await Self.original(), let key = PushKeys.key(for: PushKeys.selfHost, owner: false, create: true),
              owed(original, sent: sent(), denied: registration.denied),
              // The relay sends only to a grant it holds, so the self key's goes to it first.
              let to = await registration.confirmed(key),
              let sealed = try? seal(message(title: title(computerHasIt: PilotLightStore.shared.computerHasIt)), to: key.publicKey),
              let url = URL(string: "v1/test", relativeTo: PilotLightRelay.url),
              // The relay's own session, which the test host never has.
              let session = registration.relaySession() else { return }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = body(proof: proof, to: to, sealed: sealed)
        defer { session.finishTasksAndInvalidate() }
        guard let (data, response) = try? await session.cappedData(for: request),
              reached(data, status: (response as? HTTPURLResponse)?.statusCode) else { return }
        sentFile.write(try? JSONEncoder().encode(sent() + [original]))
    }
}

/// A connector's Pilot Light, as `GET /v1/pilot-light` answers (connector/pilot.go): whether
/// it sends, the purchase it holds and what each app missed. The purchase this iPhone holds
/// is the one that decides what shows.
struct PilotLightStatus: Decodable, Equatable {
    /// It holds a purchase the relay takes.
    var active: Bool
    /// The relay turned down the purchase it holds, the last time it was asked.
    var refused: Bool
    /// Why, while `refused`: none for an ended subscription, or a code this version doesn't know,
    /// which reads as one.
    var refusedFor: RefusedFor?
    /// That purchase, which this iPhone hands to the owner's computers that have none,
    /// whatever store sold it. Anyone holding it could send as the owner: never logged or shown.
    var proof: String?
    /// What each published app missed for want of Pilot Light, over 7 days.
    var apps: [AppCounts]
    /// When the purchase stops counting, as the relay last told the connector: none before its
    /// first answer.
    var expires: Date?
    /// The Offline Alert: whether it's on now, whether that follows the computer's battery and
    /// lid because nobody set it, and the quiet hours, in the computer's local time.
    var alerts: Bool?
    var alertsDefault = false
    var quiet: QuietHours?
    /// The computer's current offset from UTC, in minutes.
    var utcOffset: Int?
    /// The computer's name, as the Offline Alert names it.
    var computer: String?
    /// When the relay last took a check-in that watches the computer for the Offline Alert:
    /// none while it isn't watching, as `ovenlight status` says.
    var checkedIn: Date?
    /// Whether another purchase's watch covers the computer instead, as `ovenlight status` says.
    var watchedElsewhere = false
    /// Whether the relay is watching the computer for the Offline Alert, through this purchase or another.
    var watched: Bool { checkedIn != nil || watchedElsewhere }
    /// How many of the owner's phones the Offline Alert can't reach, past the relay's line, as of
    /// the last check-in: none while the alert is off.
    var sleepPhoneLimit: Int
    /// Until when the mailbox sends the relay no copies, and the relay's code for why, as
    /// `ovenlight status` says.
    var mailboxHeldUntil: Date?
    var mailboxHeldFor: String?
    /// When it answered, which an answer with no expiry lapses from: decoded as it arrives.
    var answered: Date

    /// The relay's codes for refusing a purchase that hasn't ended: the computers it already
    /// covers are as many as one subscription takes, or support closed it to the ones it names.
    enum RefusedFor: String, Decodable {
        case tooManyConnectors = "too_many_connectors"
        case closed
    }

    struct AppCounts: Decodable, Equatable {
        /// The most a count reads as, with one below none as none: a ceiling for showing, so a sum can't overflow.
        static let maxCount = 1_000_000

        var slug: String
        /// Notifications the relay refused.
        var refused: Int
        /// Notifications the relay didn't deliver, to phones past its line for the computer.
        var phoneLimit: Int
        /// Claims that waited for the computer.
        var waits: [Wait]
        /// Openings with no copy, or an old one, for people the app keeps copies for.
        var missing: Int
        var old: Int
        /// Openings that found no copy because the app keeps none for that person.
        var copiesOff: Int
        /// The mailbox skips the app: its copies pass 64 MiB or would fill the mailbox past its 155,000 files.
        var tooLarge: Bool

        struct Wait: Decodable, Equatable {
            /// The longest wait the connector counts (`maxWait`, connector/pilot_counts.go): a
            /// longer one reads as it, and one below none as none.
            static let maxSeconds = 8 * 24 * 60 * 60

            var name: String
            var seconds: Int
            var at: Date?

            init(from decoder: Decoder) throws {
                let c = try decoder.container(keyedBy: CodingKeys.self)
                name = try c.decode(String.self, forKey: .name)
                seconds = min(max(try c.decode(Int.self, forKey: .seconds), 0), Self.maxSeconds)
                at = try c.decodeIfPresent(Date.self, forKey: .at)
            }

            private enum CodingKeys: String, CodingKey { case name, seconds, at }
        }

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            func count(_ key: CodingKeys) -> Int { min(max((try? c.decodeIfPresent(Int.self, forKey: key)) ?? 0, 0), Self.maxCount) }
            slug = try c.decode(String.self, forKey: .slug)
            refused = count(.refused)
            phoneLimit = count(.phoneLimit)
            waits = (try? c.decodeIfPresent(EachDecoded<Wait>.self, forKey: .waits))?.elements ?? []
            missing = count(.missing)
            old = count(.old)
            copiesOff = count(.copiesOff)
            tooLarge = (try? c.decodeIfPresent(Bool.self, forKey: .tooLarge)) ?? false
        }

        private enum CodingKeys: String, CodingKey { case slug, refused, phoneLimit, waits, missing, old, copiesOff, tooLarge }

        /// Whether Pilot Light would have helped: what the card and the screen speak of.
        var missed: Bool { refused > 0 || !waits.isEmpty || missing > 0 }
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        active = (try? c.decodeIfPresent(Bool.self, forKey: .active)) ?? false
        refused = (try? c.decodeIfPresent(Bool.self, forKey: .refused)) ?? false
        refusedFor = (try? c.decodeIfPresent(String.self, forKey: .refusedFor)).flatMap(RefusedFor.init(rawValue:))
        proof = (try? c.decodeIfPresent(String.self, forKey: .proof)).flatMap { $0.isEmpty ? nil : $0 }
        apps = (try? c.decodeIfPresent(EachDecoded<AppCounts>.self, forKey: .apps))?.elements ?? []
        expires = try? c.decodeIfPresent(Date.self, forKey: .expires)
        alerts = try? c.decodeIfPresent(Bool.self, forKey: .alerts)
        alertsDefault = (try? c.decodeIfPresent(Bool.self, forKey: .alertsDefault)) ?? false
        quiet = try? c.decodeIfPresent(QuietHours.self, forKey: .quiet)
        // Within a day either way, in minutes: another can't be a zone, and `zone` multiplies it.
        utcOffset = (try? c.decodeIfPresent(Int.self, forKey: .utcOffset)).flatMap { (-1440...1440).contains($0) ? $0 : nil }
        computer = (try? c.decodeIfPresent(String.self, forKey: .computer)).flatMap { $0.isEmpty ? nil : $0 }
        checkedIn = try? c.decodeIfPresent(Date.self, forKey: .checkedIn)
        watchedElsewhere = (try? c.decodeIfPresent(Bool.self, forKey: .sleepWatchedElsewhere)) ?? false
        sleepPhoneLimit = min(max((try? c.decodeIfPresent(Int.self, forKey: .sleepPhoneLimit)) ?? 0, 0), AppCounts.maxCount)
        mailboxHeldUntil = try? c.decodeIfPresent(Date.self, forKey: .mailboxHeldUntil)
        mailboxHeldFor = try? c.decodeIfPresent(String.self, forKey: .mailboxHeldFor)
        answered = .now
    }

    private enum CodingKeys: String, CodingKey { case active, refused, refusedFor, proof, apps, expires, alerts, alertsDefault, quiet, utcOffset, computer, checkedIn, sleepWatchedElsewhere, sleepPhoneLimit, mailboxHeldUntil, mailboxHeldFor }
}

/// A computer's quiet hours: one daily window, in its own local time, as "HH:MM". The
/// connector refuses one from and to the same time.
struct QuietHours: Codable, Equatable {
    var from: String
    var to: String

    /// What the sheet offers first: overnight.
    static let overnight = QuietHours(from: "23:00", to: "07:00")

    /// Minutes past midnight, or nil for a time that isn't "HH:MM".
    static func minutes(_ time: String) -> Int? {
        let parts = time.split(separator: ":", omittingEmptySubsequences: false)
        guard parts.count == 2, parts.allSatisfy({ $0.count == 2 }), let hour = Int(parts[0]), let minute = Int(parts[1]),
              (0..<24).contains(hour), (0..<60).contains(minute) else { return nil }
        return hour * 60 + minute
    }

    /// Why the connector would refuse these, in its own words: it takes neither an empty
    /// window nor one longer than 23 hours, which keeps the relay's hold under its cap.
    var problem: String? {
        guard let from = Self.minutes(from), let to = Self.minutes(to) else { return nil }
        if from == to { return PilotLightCopy.quietSameTime }
        return (to - from + 24 * 60) % (24 * 60) > 23 * 60 ? PilotLightCopy.quietTooLong : nil
    }

    static func time(_ minutes: Int) -> String { String(format: "%02d:%02d", minutes / 60 % 24, minutes % 60) }

    /// A time as the phone shows one: "11 PM", "6:30 AM" or "23:00".
    static func shown(_ minutes: Int, locale: Locale) -> String {
        let twelveHour = DateFormatter.dateFormat(fromTemplate: "j", options: 0, locale: locale)?.contains("a") ?? false
        let at = Date(timeIntervalSince1970: TimeInterval(minutes * 60))
        guard twelveHour, minutes % 60 == 0 else { return at.formatted(Date.FormatStyle(date: .omitted, time: .shortened, locale: locale, timeZone: .gmt)) }
        return at.formatted(Date.FormatStyle(date: .omitted, time: .omitted, locale: locale, timeZone: .gmt).hour())
    }
}

/// A computer's Offline Alert, as the Pilot Light screen shows it and its sheet changes it.
/// Named before its rename, it's `sleep` on the wire (a registration's field, and the
/// connector's `sleep…` fields) and `SleepAlert` or `sleepAlert` in identifiers.
struct SleepAlert: Equatable {
    var on: Bool
    /// `on` follows the computer's battery and lid, since nobody has set it.
    var isDefault: Bool
    /// Only times the sheet can show: the connector writes nothing else.
    var quiet: QuietHours?

    init(on: Bool, isDefault: Bool, quiet: QuietHours?) {
        self.on = on
        self.isDefault = isDefault
        self.quiet = quiet
    }

    init(_ status: PilotLightStatus) {
        let quiet = status.quiet.flatMap { QuietHours.minutes($0.from) != nil && QuietHours.minutes($0.to) != nil ? $0 : nil }
        self.init(on: status.alerts ?? false, isDefault: status.alertsDefault, quiet: quiet)
    }

    /// "On", "Off" or the quiet hours, in the phone's locale, or while it's on and the relay
    /// isn't `watched`, that it isn't yet. Ahead of those, while the computer isn't `reachable`,
    /// that it can't be reached, as the alert itself says. Off while nobody has set it says
    /// why, as `defaultNote` does.
    func row(watched: Bool = true, reachable: Bool = true, locale: Locale = .current) -> String {
        guard on else { return isDefault ? PilotLightCopy.alertOffForALaptop : PilotLightCopy.alertOff }
        guard reachable else { return PilotLightCopy.alertCantBeReached }
        guard watched else { return PilotLightCopy.alertNotWatched }
        guard let quiet, let from = QuietHours.minutes(quiet.from), let to = QuietHours.minutes(quiet.to) else { return PilotLightCopy.alertOn }
        return PilotLightCopy.quietRow(from: QuietHours.shown(from, locale: locale), to: QuietHours.shown(to, locale: locale))
    }

    /// Why the alert is on or off, while that's the default.
    var defaultNote: String? {
        guard isDefault else { return nil }
        return on ? PilotLightCopy.onNotALaptop : PilotLightCopy.offOnBattery
    }

    /// The body of `PUT /v1/pilot-light/alerts` for a change from `old`: only the settings
    /// that differ, so a change on another phone meanwhile stays, and nil when none does.
    /// Quiet hours the connector would refuse (`QuietHours.problem`) wait.
    static func change(from old: SleepAlert, to new: SleepAlert) -> Data? {
        var fields: [String: Any] = [:]
        // The sheet pins the switch and never resets it, so a default `new` (an edit made before another phone pinned it) leaves it alone.
        if !new.isDefault, new.on != old.on || old.isDefault { fields["on"] = new.on }
        if new.quiet != old.quiet {
            if let quiet = new.quiet {
                if quiet.problem == nil { fields["quiet"] = ["from": quiet.from, "to": quiet.to] }
            } else {
                fields["quiet"] = NSNull()
            }
        }
        return fields.isEmpty ? nil : try? JSONSerialization.data(withJSONObject: fields, options: .sortedKeys)
    }

    /// The computer's offset from UTC as the sheet labels it, when it isn't this phone's.
    static func zone(utcOffset: Int?, phone: TimeZone = .current, now: Date = .now) -> String? {
        guard let utcOffset, utcOffset * 60 != phone.secondsFromGMT(for: now) else { return nil }
        guard utcOffset != 0 else { return "UTC" }
        let hours = abs(utcOffset) / 60, minutes = abs(utcOffset) % 60
        return "UTC" + (utcOffset < 0 ? "-" : "+") + (minutes == 0 ? "\(hours)" : String(format: "%d:%02d", hours, minutes))
    }
}

/// Settings, Pilot Light. Off: Apple's subscription store, its plans, Try It Free and Restore
/// pinned under what Pilot Light does. On: a grouped list, as Settings is, of where the
/// purchase stands, each computer's Offline Alert and the week's misses. Both push Missed
/// This Week and How It Works.
struct PilotLightView: View {
    @EnvironmentObject private var registry: AppRegistry
    @EnvironmentObject private var node: NodeManager
    @EnvironmentObject private var lock: LockManager
    @ObservedObject private var store = PilotLightStore.shared
    @ObservedObject private var push = PushRegistration.shared
    /// A purchase that failed: with a completion action set, StoreKit shows no alert of its own.
    @State private var failure: String?
    @State private var mail: MailDraft?
    @State private var managing = false
    /// The transaction Request a Refund was tapped for, kept while Apple's sheet is up.
    @State private var refunding: StoreKit.Transaction.ID?
    /// A link the page opened in a sheet: the Terms, the Privacy Policy or the docs.
    @State private var policy: URL?
    /// A purchase begun here hasn't completed. The view's own, so one it never hears end goes with it.
    @State private var purchasing = false
    /// What Restore Subscription found, for this visit.
    @State private var restored: String?
    /// The page pushed from this one.
    @State private var page: PilotLightPage?
    /// The free month the store offers this account, its date worked out as the page draws.
    @State private var offeredFreeMonth: Product.SubscriptionPeriod?
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    /// The page's motion, or none with Reduce Motion: nothing moves to make room, and what
    /// changes simply shows.
    static func motion(_ animation: Animation, reduceMotion: Bool) -> Animation? { reduceMotion ? nil : animation }

    /// What VoiceOver hears as the plans' lines change: the lines new since `before`, by `key`,
    /// or nothing. A line already showing isn't said again when its words change, one that
    /// becomes another kind of line is, and nothing is said while the lock, a pushed `page` or
    /// the Safari sheet (`policy`) covers the plans: each says its own.
    static func landed(_ lines: [PilotLightComputers.Line], before: [String], locked: Bool, page: PilotLightPage?, policy: URL?) -> String? {
        let new = lines.filter { !before.contains($0.key) }
        return !locked && page == nil && policy == nil && !new.isEmpty ? new.map(\.text).joined(separator: " ") : nil
    }

    static let terms = URL(string: "https://www.apple.com/legal/internet-services/itunes/dev/stdeula/")!
    /// Both as Markdown links, made a String first: a literal handed to LocalizedStringKey turns
    /// each interpolation into a placeholder, and the links would carry that instead.
    static let policies = "[Terms of Use](\(terms.absoluteString)) and [Privacy Policy](\(AppLinks.privacyPolicy.absoluteString))"

    var body: some View {
        Group {
            if Self.showsStore(store.offer(purchasing: purchasing), purchasing: purchasing) {
                subscriptionStore
            } else {
                list
            }
        }
        // Either page's links, the terms and the update lines' docs, open in a sheet, as Settings
        // opens the privacy policy. The store's own push Safari under this page's Back, a second
        // way out whose Close shuts the whole sheet.
        .environment(\.openURL, OpenURLAction { url in
            policy = url
            return .handled
        })
        .sheet(isPresented: Binding(get: { policy != nil }, set: { if !$0 { policy = nil } })) {
            if let policy { SafariView(url: policy).ignoresSafeArea() }
        }
        .navigationTitle("Pilot Light")
        .navigationBarTitleDisplayMode(.inline)
        // Outside both pages, so a page pushed from the plans stays as Pilot Light turns on.
        .pilotLightPages($page, computers: store.computers, covered: store.isActive, apps: registry.apps,
                         freeMonth: freeMonth, cancelInSettings: store.offer(purchasing: purchasing) != .status)
        .mailComposer($mail)
        .manageSubscriptionsSheet(isPresented: $managing)
        // A renewal turned off in the sheet may reach the status updates only later.
        .onChange(of: managing) { _, open in if !open { Task { await store.refresh() } } }
        // At the root, not on the button, which a refund granted while the sheet is up takes
        // away. The outcome arrives as any refund does, through the store's updates.
        .refundRequestSheet(for: refunding ?? 0, isPresented: Binding(get: { refunding != nil }, set: { if !$0 { refunding = nil } }))
        // Again as the owner's node comes up, and as their computers come online or their
        // apps are found.
        .task(id: [node.ownerIsConnected ? node.ownersOnlineHosts : nil, Set(node.discovered.map(\.host))]) {
            await store.look(apps: registry.apps)
        }
        // And on a timer while open, whether Pilot Light is on or off (`lookWhileCovered`).
        .task(id: awaitsWatch) {
            await store.lookWhileCovered(apps: registry.apps)
        }
        // Asked again as a purchase comes or goes, which uses up the free month.
        .task(id: store.transaction) { offeredFreeMonth = await PilotLightStore.freeMonth() }
    }

    private var awaitsWatch: Bool {
        PilotLightStore.awaitsWatch(store.computers, covered: store.isActive, online: online ?? [])
    }

    private var online: Set<String>? { node.ownerIsConnected ? node.ownersOnlineHosts : nil }

    private var freeMonth: Bool { Self.speaksOfFreeMonth(store, offered: offeredFreeMonth != nil) }

    /// Whether How It Works speaks of a free month: one the store offers, or this iPhone's
    /// purchase is in and will renew after.
    static func speaksOfFreeMonth(_ store: PilotLightStore, offered: Bool) -> Bool {
        store.isActive ? store.freeUntil != nil && store.willAutoRenew : offered && !store.purchaseAwaitingApproval
    }

    /// The store, with its plans and purchase controls, shows only while nothing covers the
    /// owner, and through a purchase it began, so the purchase's completion still runs.
    /// Covered, the list shows: by this iPhone's purchase, or by a computer's.
    static func showsStore(_ offer: PilotLightStore.Offer, purchasing: Bool) -> Bool {
        if case .plans = offer { return true }
        return purchasing
    }

    /// The store controls draw a white label on their tint whatever the appearance, so they
    /// take the ember as light mode has it, dark enough for white at 4.5:1, and its
    /// Increase Contrast variant with that setting on.
    static let storeTint = Color(uiColor: UIColor { traits in
        let ember = UIColor(named: "AccentColor") ?? .systemOrange
        return ember.resolvedColor(with: traits.modifyingTraits { $0.userInterfaceStyle = .light })
    })

    // MARK: On

    /// Pilot Light on, or this iPhone's renewal failing: the header, then a group for each thing
    /// to do, each computer's Offline Alert, and Missed This Week and How It Works last. A failing
    /// payment shows only how to fix it, with those last two.
    private var list: some View {
        let offer = store.offer(purchasing: purchasing)
        let failing = store.isLapsing && store.coverage == .none
        // Every computer waiting on the update: that comes first, since Pilot Light runs on none.
        let updatesFirst = PilotLightComputers.allTooOld(store.computers)
        return Form {
            // A failing payment's line waits for the computers' read, with nothing above it meanwhile.
            if !failing || !store.looking {
                Section { header(offer) }
                    .listRowBackground(Color.clear)
            }
            if !failing, updatesFirst {
                PilotLightComputers(computers: store.computers, covered: store.isActive, online: online, page: $page)
            } else if !failing, let coming = PilotLightComputers.coming(own: store.transaction != nil, signedIn: node.ownerSignedIn,
                                                                       ownerEnabled: node.ownerEnabled,
                                                                       computerHasIt: store.computerHasIt,
                                                                       lookFinished: store.lookFinished,
                                                                       refused: PilotLightStore.refuses(store.computers, own: store.transaction),
                                                                       only: PilotLightComputers.ownsOne(store.computers)) {
                PilotLightComputers.loose(Text(coming))
            }
            if !failing, push.denied {
                // Every computer is told not to alert this iPhone, the Offline Alert included.
                Section {
                    Button(PilotLightCopy.openSettings) {
                        if let url = URL(string: UIApplication.openNotificationSettingsURLString) { UIApplication.shared.open(url) }
                    }
                } footer: {
                    FormFooter { Text(PilotLightCopy.notificationsOff) }
                }
                .ovenlightRows()
            }
            if case .own(let another) = offer {
                Section {
                    // The store has no control of its own for changing or cancelling a subscription.
                    Button(PilotLightCopy.manage) { managing = true }
                    if !failing {
                        // Right under it, as the HIG asks: no scroll or second screen before the sheet.
                        if let id = store.refundable {
                            Button(PilotLightCopy.refund) { refunding = id }
                        }
                        // Set not to renew: the one way to hear why, with no accounts.
                        if !store.willAutoRenew {
                            Button(PilotLightCopy.tellUs) { mail = .leaving(.contactUs()) }
                        }
                    }
                } footer: {
                    if another, !failing { FormFooter { ProblemLabel(PilotLightCopy.anotherSubscription) } }
                }
                .ovenlightRows()
            }
            // A purchase on this iPhone's App Store account, one a remembered computer covers
            // meanwhile, still has a way back.
            if offer == .status {
                Section {
                    Button { Task { restored = nil; restored = await store.restore() } } label: {
                        HStack {
                            Text(PilotLightCopy.restore)
                            if store.restoring {
                                Spacer()
                                ProgressView()
                            }
                        }
                    }
                    .disabled(store.restoring)
                } footer: {
                    if let restored { FormFooter { Text(restored) } }
                }
                .ovenlightRows()
            }
            if !failing, !updatesFirst {
                PilotLightComputers(computers: store.computers, covered: store.isActive, online: online, page: $page)
            }
            Section {
                missedRow(covered: !failing)
                PilotLightRow(title: PilotLightHowItWorks.title) { page = .howItWorks }
            }
            .ovenlightRows()
        }
        // A computer taking the purchase: what comes and goes with "Pilot Light Is On" moves
        // as the page's lines do.
        .animation(Self.motion(.default, reduceMotion: reduceMotion), value: store.computerHasIt)
        .ovenlightGroupedBackground()
        .announcing(restored)
    }

    /// The flame and Pilot Light on, with the plan, or who manages it. Until a computer has
    /// Pilot Light, the title says only that the owner subscribed, under a flame not yet lit.
    /// A failed payment says so in place of the plan (`underTitle`).
    private func header(_ offer: PilotLightStore.Offer) -> some View {
        VStack(spacing: 0) {
            if store.coverage != .none {
                Image(systemName: "flame.fill")
                    .font(.system(size: 32))
                    .foregroundStyle(store.computerHasIt ? Color.ember : Color.secondaryText)
                    .accessibilityHidden(true)
                PilotLightOnTitle(on: store.computerHasIt)
                    .contentTransition(.opacity)
                    .padding(.top, 8)
            }
            Group {
                if offer == .status {
                    Text(PilotLightCopy.managedElsewhere)
                } else if let line = Self.underTitle(lapse: store.lapse, covered: store.coverage != .none, plan: store.planLine) {
                    Text(line)
                }
            }
            .font(.subheadline)
            .foregroundStyle(Color.secondaryText)
            .padding(.top, 4)
        }
        .multilineTextAlignment(.center)
        .frame(maxWidth: .infinity)
        // The title and the flame's colour crossfade as a computer takes the purchase.
        .animation(Self.motion(.easeInOut(duration: 0.3), reduceMotion: reduceMotion), value: store.computerHasIt)
    }

    /// The header's line for this iPhone's purchase: in Apple's grace period, the payment to fix;
    /// in billing retry, that another purchase keeps Pilot Light on, so this one can go, or with
    /// nothing covering that Pilot Light is off; else the plan line.
    static func underTitle(lapse: PilotLightStore.Lapse?, covered: Bool, plan: String?) -> String? {
        switch lapse {
        case nil: plan
        case .grace: PilotLightCopy.paymentFailed
        case .retry: covered ? PilotLightCopy.paymentFailedCovered : PilotLightCopy.lapsing
        }
    }


    /// Missed This Week, with the week's one fact (`PilotLightComputers.fact`), once a computer
    /// has said. Covered, it says when nothing was missed, with nothing to open; on the plans,
    /// it shows only for something Pilot Light would have helped with.
    @ViewBuilder
    private func missedRow(covered: Bool) -> some View {
        if PilotLightComputers.missed(store.computers, covered: covered) != nil {
            if let fact = PilotLightComputers.fact(store.computers, covered: covered, apps: registry.apps) {
                PilotLightRow(title: PilotLightCopy.missedHeading, detail: fact) { page = .missed }
            } else if covered {
                PilotLightRow(title: PilotLightCopy.missedHeading, detail: PilotLightCopy.nothingMissed)
            }
        }
    }

    // MARK: Off

    /// Above the plans: the headline, what Pilot Light does, what's wrong on each computer, the
    /// read under way, who pays, the rows to Missed This Week and How It Works, the computers'
    /// update line, then the small print. The terms, dated while a free month is offered, the
    /// plans, Try It Free and Restore stay pinned below (`PilotLightControls`), until the largest
    /// text sizes, where they end the scroll.
    private var subscriptionStore: some View {
        SubscriptionStoreView(productIDs: PilotLightStore.productIDs) {
            // Covered only through a purchase's completion, which the list follows.
            let covered = store.shownCoverage != .none
            let lines = PilotLightComputers.warnings(store.computers, bought: store.everBought, freeMonth: freeMonthEnds != nil)
            // The stopped line under what Pilot Light does. An update waits under the rows.
            let top = lines.filter { !$0.isUpdate }, update = lines.filter(\.isUpdate)
            VStack(spacing: 24) {
                // Closer together, so who pays shows above the plans.
                VStack(spacing: 14) {
                    if covered {
                        header(store.offer(purchasing: purchasing))
                        PilotLightLines(lines: top)
                    } else if store.purchaseAwaitingApproval {
                        // The wait for approval, in the pitch's place.
                        Label(PilotLightCopy.awaitingApproval, systemImage: "hourglass")
                            .font(.subheadline)
                            .foregroundStyle(Color.secondaryText)
                        PilotLightLines(lines: top)
                    } else {
                        PilotLightPitch(lines: top)
                    }
                    if case .plans(looking: true) = store.offer(purchasing: purchasing) {
                        Label { Text(ConnectionCopy.lookingFor(owner: nil)) } icon: { ProgressView() }
                            .font(.subheadline)
                            .foregroundStyle(Color.secondaryText)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    Text(PilotLightCopy.youPay)
                        .font(.subheadline)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                card {
                    if !covered, PilotLightComputers.fact(store.computers, covered: false, apps: registry.apps) != nil {
                        missedRow(covered: false)
                        Divider()
                    }
                    PilotLightRow(title: PilotLightHowItWorks.title) { page = .howItWorks }
                }
                PilotLightLines(lines: update)
                smallPrint
            }
            // A computer's answer lands after the page opens: its lines ease in, and what
            // they push down moves with them. VoiceOver hears each as it lands, unless the lock,
            // a page pushed from this one or the Safari sheet covers it.
            .animation(Self.motion(.default, reduceMotion: reduceMotion), value: lines)
            .onChange(of: lines.map(\.key)) { before, _ in
                if let said = Self.landed(lines, before: before, locked: lock.isLocked, page: page, policy: policy) { Announcer.post(AttributedString(said)) }
            }
            // Every line at its full height: the store offers its content less than the words
            // need once they span its margins, and the lines it cuts move with the words.
            .fixedSize(horizontal: false, vertical: true)
            .padding(.top, 4)
            .padding(.bottom, 24)
            // At the top, where the store would centre a page shorter than its room.
            .frame(maxHeight: .infinity, alignment: .top)
            // The same paper above the page's top, edge to edge, moving with it: the paper behind
            // the page scrolls with it too, so a pull past the top would open the store's white.
            // 1000 pt, more than any pull or rubber band reaches on a phone.
            .background(alignment: .top) {
                Color.groupedBackground.frame(height: 1000).padding(.horizontal, -1000).offset(y: -1000)
            }
            // The page's own controls keep the app's ember, which their labels are made for.
            .tint(Color.ember)
            // Warm paper behind the page, as every other sheet: the store reads it from its
            // content, not from a modifier on the store view.
            .containerBackground(Color.groupedBackground, for: .subscriptionStoreFullHeight)
        }
        .subscriptionStoreControlStyle(PilotLightControls(freeMonthEnds: freeMonthEnds), placement: typeSize.isAccessibilitySize ? .scrollView : .bottomBar)
        .tint(Self.storeTint)
        // The paper under the pinned price, Try It Free and Restore where the system takes it.
        // iOS 26's bottom bar paints its own white over it, with or without the hard edge.
        .subscriptionStoreControlBackground(Color.groupedBackground)
        // Opaque under that bar, so the page scrolling past never shows through it.
        .opaqueBottomEdge()
        // The hard edge hides that the page goes on: the scroll bar shows it once.
        .scrollIndicatorsFlash(onAppear: true)
        .storeButton(.visible, for: .restorePurchases)
        .storeButton(.hidden, for: .policies)
        // Its sheet has Done and its settings page Back: no second close.
        .storeButton(.hidden, for: .cancellation)
        .onInAppPurchaseStart { _ in purchasing = true }
        .onInAppPurchaseCompletion { _, result in
            defer { purchasing = false }
            failure = await store.purchased(result, apps: registry.apps)
        }
        .announcing(store.purchaseAwaitingApproval ? PilotLightCopy.awaitingApproval : nil)
        .alert("Couldn’t Subscribe", isPresented: Binding(get: { failure != nil }, set: { if !$0 { failure = nil } })) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(failure ?? "")
        }
    }

    /// While the store offers a free month and nothing covers or waits for approval: the day it
    /// would end, for the terms and the update line's word on it.
    private var freeMonthEnds: Date? {
        store.shownCoverage != .none || store.purchaseAwaitingApproval ? nil : offeredFreeMonth.flatMap(PilotLightStore.freeMonthEnds)
    }

    /// The small print's phones sentence, left out while a computer's warning says its line is
    /// full, which says it already.
    static func showsPhoneLine(_ computers: [String: PilotLightStore.Computer]) -> Bool {
        !computers.values.contains { computer in
            guard case .status(let status) = computer else { return false }
            return PilotLightComputers.warning(status, apps: []) == PilotLightCopy.phoneLineFull(status.computer, apps: [])
        }
    }

    /// A row on the plans' paper, drawn as a list's row: plain, since the store gives the
    /// buttons in its content its own filled style.
    private func card(@ViewBuilder _ rows: () -> some View) -> some View {
        VStack(spacing: 6) { rows() }
            .buttonStyle(.plain)
            .padding(.horizontal, 16)
            .padding(.vertical, 6)
            .background(Color.groupedRow, in: RoundedRectangle(cornerRadius: 22, style: .continuous))
    }

    /// What Pilot Light keeps for the owner, and its limits.
    private var smallPrint: some View {
        VStack(spacing: 8) {
            Text(PilotLightPitch.footnote)
            Text(Self.showsPhoneLine(store.computers) ? PilotLightPitch.computersLine + " " + PilotLightPitch.phonesLine : PilotLightPitch.computersLine)
        }
        .font(.footnote)
        .foregroundStyle(Color.secondaryText)
        .multilineTextAlignment(.center)
    }
}

/// A page the Pilot Light screen pushes in its own stack.
enum PilotLightPage: Hashable {
    /// A computer's Offline Alert, by admin host.
    case alert(String)
    case missed
    case howItWorks
}

extension View {
    /// The Pilot Light screen's pushed pages. An Offline Alert's page goes back as its row goes,
    /// when Pilot Light lapses, and stays closed when it comes back.
    func pilotLightPages(_ page: Binding<PilotLightPage?>, computers: [String: PilotLightStore.Computer], covered: Bool,
                         apps: [WebApp], freeMonth: Bool, cancelInSettings: Bool) -> some View {
        navigationDestination(item: page) { shown in
            switch shown {
            case .alert(let host): SleepAlertPage(host: host, apps: PilotLightComputers.names(on: host))
            case .missed: PilotLightMissedPage(apps: apps)
            case .howItWorks: PilotLightHowItWorks(freeMonth: freeMonth, cancelInSettings: cancelInSettings)
            }
        }
        .onChange(of: PilotLightComputers.withSleepAlert(computers, covered: covered)) { _, hosts in
            if case .alert(let open)? = page.wrappedValue, !hosts.contains(open) { page.wrappedValue = nil }
        }
    }
}

/// Notifications turned off for Ovenlight in iOS Settings, with the way to turn them on.
struct NotificationsOff: View {
    var body: some View {
        VStack(spacing: 8) {
            ProblemLabel(PilotLightCopy.notificationsOff)
            Button(PilotLightCopy.openSettings) {
                if let url = URL(string: UIApplication.openNotificationSettingsURLString) { UIApplication.shared.open(url) }
            }
            .buttonStyle(.bordered)
        }
    }
}

/// The Pilot Light list's group for each of the owner's computers: its Offline Alert's row
/// while Pilot Light is on, a header naming the computer when the owner has more than one, and
/// under it the one thing wrong with its Pilot Light now (`warning`). One too old for Pilot
/// Light says how it gets the update, and one with a warning and no row shows the warning,
/// alone in the same place.
struct PilotLightComputers: View {
    let computers: [String: PilotLightStore.Computer]
    let covered: Bool
    /// The owner's computers online now, or nil while that isn't known.
    var online: Set<String>? = nil
    @Binding var page: PilotLightPage?

    var body: some View {
        let withAlert = Self.withSleepAlert(computers, covered: covered), only = Self.ownsOne(computers)
        ForEach(computers.keys.sorted(), id: \.self) { host in
            switch computers[host] {
            case .tooOld(let update):
                Self.loose(Text(PilotLightCopy.linkingDocs(PilotLightCopy.update(update, apps: Self.names(on: host), only: only))))
            case .status(let status):
                let warning = Self.warning(status, apps: Self.names(on: host), only: only)
                if withAlert.contains(host) {
                    Section {
                        PilotLightRow(title: PilotLightCopy.sleepAlert,
                                      value: SleepAlert(status).row(watched: status.watched, reachable: online?.contains(host) ?? true)) {
                            page = .alert(host)
                        }
                    } header: {
                        if !only {
                            FormHeader { Text(PilotLightCopy.computer(status.computer, apps: Self.names(on: host), start: true)) }
                                .textCase(nil)
                        }
                    } footer: {
                        if let warning { FormFooter { Self.warningText(warning, stopped: status.refused) } }
                    }
                    .ovenlightRows()
                } else if let warning {
                    Self.loose(Self.warningText(warning, stopped: status.refused))
                }
            case nil:
                EmptyView()
            }
        }
    }

    /// A line for a computer with no row, hung under the group above as that group's footer
    /// would be, not halfway to the next.
    static func loose(_ line: some View) -> some View {
        // No spacing on either side of it, so the gap under the line is the footer's own,
        // grown to the list's usual one between groups.
        Section {} footer: { FormFooter { line }.padding(.bottom, 28) }
            .listSectionSpacing(0)
    }

    /// The stopped line in plain words, any other warning as one.
    @ViewBuilder
    private static func warningText(_ text: String, stopped: Bool) -> some View {
        if stopped { Text(text) } else { ProblemLabel(text) }
    }

    /// An app that missed something this week, on the computer whose connector is `host`.
    struct Missed: Identifiable {
        let host: String
        let counts: PilotLightStatus.AppCounts
        let lines: [String]
        var id: String { host + "/" + counts.slug }
    }

    /// The computers that said how their apps fared, by admin host, in the list's order.
    private static func statuses(_ computers: [String: PilotLightStore.Computer]) -> [(String, PilotLightStatus)] {
        computers.keys.sorted().compactMap { host in
            if case .status(let status) = computers[host] { (host, status) } else { nil }
        }
    }

    /// Missed This Week's rows, by computer: each app that missed something, and none that
    /// missed nothing, `covered` for a subscriber's (`PilotLightCopy.missedLines`). Nil until a
    /// computer has said, so the row waits for an answer.
    static func missed(_ computers: [String: PilotLightStore.Computer], covered: Bool) -> [Missed]? {
        let statuses = statuses(computers)
        guard !statuses.isEmpty else { return nil }
        return statuses.flatMap { host, status in
            status.apps.compactMap { counts in
                let lines = PilotLightCopy.missedLines(counts, subscriber: covered)
                return lines.isEmpty ? nil : Missed(host: host, counts: counts, lines: lines)
            }
        }
    }

    /// The Missed This Week row's second line: the first kind in the page's order
    /// (`MissedFact`) that any app has, and of those the app with the largest count or the
    /// longest wait, the first in the list's order on a tie. Nil when none has.
    static func fact(_ computers: [String: PilotLightStore.Computer], covered: Bool, apps: [WebApp]) -> String? {
        let found = statuses(computers).flatMap { host, status in status.apps.map { (host: host, counts: $0) } }
        for kind in covered ? PilotLightCopy.MissedFact.subscriber : PilotLightCopy.MissedFact.plans {
            var best: (host: String, counts: PilotLightStatus.AppCounts)?, most = 0
            for app in found where kind.measure(app.counts) > most {
                best = app
                most = kind.measure(app.counts)
            }
            if let best { return kind.line(best.counts, app: name(of: best.counts.slug, on: best.host, apps: apps)) }
        }
        return nil
    }

    /// How many computers the owner has: as their apps list them, and as Pilot Light read them.
    static func owned(_ computers: [String: PilotLightStore.Computer]) -> Int {
        Set(OwnerSharing.shared.machines.map(\.adminHost)).union(computers.keys).count
    }

    /// Whether the owner has one computer, which the stopped line then calls "your computer".
    static func ownsOne(_ computers: [String: PilotLightStore.Computer]) -> Bool { owned(computers) == 1 }

    /// The line under "You’re Subscribed" saying when Pilot Light starts: while this iPhone's
    /// purchase covers and no computer has Pilot Light, once the look has finished, so a purchase
    /// whose computer takes it at once never shows it. Not while a computer refuses the purchase,
    /// which this phone did reach and whose stopped line says so. (Every computer needing the
    /// update shows their lines in its place.) `only` when the owner has one computer. While this
    /// phone isn't `signedIn` to its computers, which nothing reaches until it is, it says so:
    /// naming where to sign in while owner mode is off, and in short while `ownerEnabled`, as
    /// Settings then shows the way to sign in already.
    static func coming(own: Bool, signedIn: Bool, ownerEnabled: Bool, computerHasIt: Bool, lookFinished: Bool, refused: Bool,
                       only: Bool) -> String? {
        guard own else { return nil }
        guard signedIn else { return ownerEnabled ? PilotLightCopy.signIn : PilotLightCopy.signedOut }
        guard !computerHasIt, lookFinished, !refused else { return nil }
        return PilotLightCopy.startsOnceReached(only: only)
    }

    /// Whether every one of the owner's computers is too old for Pilot Light: the subscriber's
    /// list then says so under its header.
    static func allTooOld(_ computers: [String: PilotLightStore.Computer]) -> Bool {
        !computers.isEmpty && computers.count == owned(computers) && computers.values.allSatisfy { if case .tooOld = $0 { true } else { false } }
    }

    /// A line on the plans page about the owner's computers: plain words, or a warning.
    struct Line: Equatable {
        let id: String
        var text: String
        let plain: Bool
        /// The computers' update line, which the plans show under their rows.
        var isUpdate: Bool { id == "update" }
        /// The line and its kind: a computer's line keeps its host as its id whatever it says, so
        /// its warning becoming the stopped line is a line of its own.
        var key: String { "\(id)/\(plain)" }
    }

    /// The plans page's lines, the plain ones first: the computers that turned the owner's
    /// purchase down, together (the stopped line), with why and what to do said once after the
    /// last of those refused for the same reason (`rest`); then the computers too old for Pilot
    /// Light, in one line however they get the update (`isUpdate`); then each other computer's
    /// `warning`. The stopped line waits until it's known whether this phone `bought` Pilot Light
    /// (`PilotLightStore.everBought`), so it shows once, at its length. While a `freeMonth` is
    /// offered and no computer can take Pilot Light yet, the update line ends by saying when the
    /// free month starts.
    static func warnings(_ computers: [String: PilotLightStore.Computer], bought: Bool?, freeMonth: Bool = false) -> [Line] {
        let only = ownsOne(computers)
        let found = computers.keys.sorted().compactMap { host -> Line? in
            guard case .status(let status) = computers[host] else { return nil }
            // A stopped computer's first sentence alone: why follows its group.
            if status.refused { return Line(id: host, text: PilotLightCopy.stopped(apps: names(on: host), only: only), plain: true) }
            return warning(status, apps: names(on: host), only: only).map { Line(id: host, text: $0, plain: false) }
        }
        var lines: [Line] = []
        if let bought {
            for reason in [nil, .tooManyConnectors, .closed] as [PilotLightStatus.RefusedFor?] {
                var group = found.filter { line in
                    guard line.plain, case .status(let status) = computers[line.id] else { return false }
                    return status.refusedFor == reason
                }
                if !group.isEmpty { group[group.count - 1].text += " " + rest(reason, several: group.count > 1, bought: bought) }
                lines += group
            }
        }
        let owned = owned(computers)
        let counts = [PilotLightStore.Update.itself, .install].map { update in (update, computers.values.filter { $0 == .tooOld(update) }.count) }
        let tooOld = counts.map(\.1).reduce(0, +)
        let words: String? = if counts.allSatisfy({ $0.1 > 0 }) {
            PilotLightCopy.updateBothKinds(computers: tooOld, owned: owned)
        } else if let (update, count) = counts.first(where: { $0.1 > 0 }) {
            PilotLightCopy.update(update, computers: count, owned: owned)
        } else { nil }
        if var words {
            // No computer can take Pilot Light yet, so a free month begun now starts first.
            if freeMonth, tooOld == owned { words += " " + PilotLightCopy.freeMonthStarts }
            lines.append(Line(id: "update", text: words, plain: true))
        }
        return lines + found.filter { !$0.plain }
    }

    /// Why the stopped computers refused for one `reason` did, said after the last of them on the
    /// plans: an ended subscription's, with the question for a phone that never `bought`, the
    /// subscription's limit, or support's close with how to add them.
    static func rest(_ reason: PilotLightStatus.RefusedFor?, several: Bool, bought: Bool) -> String {
        switch reason {
        case nil: PilotLightCopy.stoppedRest(several: several, bought: bought)
        case .tooManyConnectors: PilotLightCopy.noPlace(several: several)
        case .closed: PilotLightCopy.closed(several: several)
        }
    }

    /// The one thing wrong with the computer's Pilot Light now, the most important first: the
    /// relay turned its purchase down (the stopped line's first sentence, then the limit or
    /// support's close when that's why), its mailbox is paused, its phone line is full, then its
    /// Offline Alert is past
    /// its line. `only` when it's the owner's one computer.
    static func warning(_ status: PilotLightStatus, apps: [String], only: Bool = false, now: Date = .now,
                        locale: Locale = .current, timeZone: TimeZone = .current) -> String? {
        if status.refused {
            let stopped = PilotLightCopy.stopped(apps: apps, only: only)
            return switch status.refusedFor {
            case .tooManyConnectors: stopped + " " + PilotLightCopy.noPlace(several: false)
            case .closed: stopped + " " + PilotLightCopy.closed(several: false)
            case nil: stopped
            }
        }
        // A pause of a few minutes passes before it's worth saying.
        if let until = status.mailboxHeldUntil, until > now + 5 * 60, status.mailboxHeldFor == "rate_limited" {
            let at = Calendar.current.dateComponents(in: timeZone, from: until)
            return PilotLightCopy.mailboxPaused(apps: apps, until: QuietHours.shown((at.hour ?? 0) * 60 + (at.minute ?? 0), locale: locale))
        }
        if status.apps.contains(where: { $0.phoneLimit > 0 }) { return PilotLightCopy.phoneLineFull(status.computer, apps: apps) }
        if status.sleepPhoneLimit > 0 { return PilotLightCopy.sleepPastLine(status.computer, apps: apps, phones: status.sleepPhoneLimit) }
        return nil
    }

    /// The computers that show the Offline Alert's row, by admin host: while Pilot Light is on,
    /// each that said how it's set, unless the relay refused it, since the relay won't watch it.
    /// Each is named when the owner has more than one computer.
    static func withSleepAlert(_ computers: [String: PilotLightStore.Computer], covered: Bool) -> [String] {
        computers.keys.sorted().filter { if case .status(let status) = computers[$0] { covered && status.alerts != nil && !status.refused } else { false } }
    }

    /// The owner's own apps whose computer this host's connector is: they share its domain
    /// and answer through it (`OwnerSharing`).
    static func names(on host: String) -> [String] {
        OwnerSharing.shared.machines.first { $0.adminHost == host }?.apps.map(\.name) ?? []
    }

    /// An app's name: as its computer's connector lists it, else as the launcher has it.
    static func name(of slug: String, on host: String, apps: [WebApp]) -> String {
        OwnerSharing.shared.machines.first { $0.adminHost == host }?.apps.first { $0.slug == slug }?.name
            ?? apps.first { !$0.isShared && $0.slug == slug }?.name ?? slug
    }
}

/// The covered screen's title, a heading for VoiceOver's headings rotor: Pilot Light on once a
/// computer has it (`computerHasIt`), else subscribed. VoiceOver hears it as it changes.
struct PilotLightOnTitle: View {
    var on = true

    var body: some View {
        let title = on ? PilotLightCopy.isOn : PilotLightCopy.subscribed
        Text(title).font(.display(.title3)).accessibilityAddTraits(.isHeader)
            .announcing(title)
    }
}

struct PilotLightAppRow: View {
    let name: String
    /// What the app missed, a sentence each (`PilotLightCopy.missedLines`).
    let lines: [String]

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(name).font(.subheadline.weight(.semibold))
            ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
                Text(line).foregroundStyle(Color.secondaryText)
            }
        }
        .accessibilityElement(children: .contain)
    }
}

/// The line to give the owner's agent for notifications, shown in full, and the button that
/// copies exactly it.
struct PilotLightAgentLine: View {
    @State private var copied = false

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(PilotLightCopy.agentLine)
                .font(.subheadline)
                .textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(12)
                .background(Color.groupedRow, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            Button {
                UIPasteboard.general.string = PilotLightCopy.agentLine
                copied = true
                AccessibilityNotification.Announcement("Copied").post()
            } label: {
                // The regular capsule pads its label 7 points above and below: this makes the
                // capsule itself 44 points tall at the default text size, and it grows past that.
                Label(copied ? "Copied" : PilotLightCopy.copyLine, systemImage: copied ? "checkmark" : "doc.on.doc")
                    .frame(minHeight: 30)
            }
            .buttonStyle(.bordered)
            .sensoryFeedback(.success, trigger: copied)
            // Back to the button after two seconds, as the site's Copy does.
            .task(id: copied) {
                guard copied else { return }
                try? await Task.sleep(for: .seconds(2))
                copied = false
            }
        }
    }
}

/// A row that pushes one of the Pilot Light screen's pages, drawn as a NavigationLink's row:
/// its title, then a value beside it while it fits or a second line under it, and the
/// chevron. With no action, it opens nothing and shows no chevron.
struct PilotLightRow: View {
    let title: String
    var value: String? = nil
    var detail: String? = nil
    var action: (() -> Void)? = nil

    var body: some View {
        if let action {
            Button(action: action) { content(chevron: true) }
        } else {
            content(chevron: false).accessibilityElement(children: .combine)
        }
    }

    private func content(chevron: Bool) -> some View {
        HStack(spacing: 12) {
            Group {
                if let value {
                    // Beside the title while it fits, under it after (`SecondaryValueStyle`).
                    LabeledContent { Text(value) } label: { Text(title) }
                } else {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(title)
                        if let detail { Text(detail).foregroundStyle(Color.secondaryText) }
                    }
                }
            }
            .foregroundStyle(Color.primary)
            .frame(maxWidth: .infinity, alignment: .leading)
            if chevron {
                Image(systemName: "chevron.right")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(Color.secondaryText)
                    .accessibilityHidden(true)
            }
        }
        .contentShape(.rect)
        .minimumHitArea()
    }
}

/// Missed This Week: what the owner's computers counted over the last 7 days, by computer and
/// app (`PilotLightCopy.missedLines`), between the line saying what's counted and the one
/// saying who keeps the counts.
struct PilotLightMissedPage: View {
    /// The launcher's apps, to name an app its computer doesn't list.
    let apps: [WebApp]
    @ObservedObject private var store = PilotLightStore.shared

    var body: some View {
        // Whose page it is, as the row that opens it says (`missedRow`).
        let covered = store.isActive
        let missed = PilotLightComputers.missed(store.computers, covered: covered) ?? []
        let sections = Self.sections(store.computers, covered: covered)
        let closing = Self.closing(store.computers)
        Form {
            if sections.isEmpty {
                Section {
                    Text(PilotLightCopy.nothingMissed)
                } header: {
                    FormHeader { Self.opening }.textCase(nil)
                } footer: {
                    FormFooter { Text(closing) }
                }
                .ovenlightRows()
            }
            ForEach(Array(sections.enumerated()), id: \.element.host) { index, section in
                Section {
                    ForEach(missed.filter { $0.host == section.host }) { row in
                        PilotLightAppRow(name: PilotLightComputers.name(of: row.counts.slug, on: section.host, apps: apps), lines: row.lines)
                    }
                } header: {
                    FormHeader {
                        VStack(alignment: .leading, spacing: 16) {
                            if index == 0 { Self.opening }
                            if let title = section.title {
                                Text(title)
                                    .accessibilityAddTraits(.isHeader)
                            }
                        }
                    }
                    .textCase(nil)
                } footer: {
                    if index == sections.count - 1 { FormFooter { Text(closing) } }
                }
                .ovenlightRows()
            }
        }
        .ovenlightGroupedBackground()
        .navigationTitle(PilotLightCopy.missedHeading)
        .navigationBarTitleDisplayMode(.inline)
    }

    /// Each computer that missed something, in the list's order, named over its apps only once
    /// two have.
    static func sections(_ computers: [String: PilotLightStore.Computer], covered: Bool) -> [(host: String, title: String?)] {
        let hosts = (PilotLightComputers.missed(computers, covered: covered) ?? []).map(\.host).reduce(into: [String]()) { if $0.last != $1 { $0.append($1) } }
        return hosts.map { host in
            guard hosts.count > 1 else { return (host, nil) }
            let name: String? = if case .status(let status) = computers[host] { status.computer } else { nil }
            return (host, PilotLightCopy.computer(name, apps: PilotLightComputers.names(on: host), start: true))
        }
    }

    /// Who keeps the counts: the owner's computer, or their computers once they have more than one.
    static func closing(_ computers: [String: PilotLightStore.Computer]) -> String {
        PilotLightCopy.missedClosing(many: !PilotLightComputers.ownsOne(computers))
    }

    /// The line saying what's counted, quiet as a footer, not in a header's weight.
    private static var opening: some View { Text(PilotLightCopy.missedOpening).font(.footnote) }
}

/// The card on the owner's launcher, once, the first time Pilot Light would have helped:
/// only while this iPhone has no Pilot Light, and no renewal that may still go through.
struct PilotLightTip: Tip {
    var line: String

    var title: Text { Text("Pilot Light") }
    var message: Text? { Text(line) }
    var image: Image? { Image(systemName: "flame.fill") }
    var options: [any TipOption] { [MaxDisplayCount(1)] }
    var actions: [Action] { [Action(id: "open", title: PilotLightCopy.seePilotLight)] }

    /// What the owner's computers counted, as one line, or nil when nothing was missed.
    static func line(for computers: [String: PilotLightStore.Computer], name: (String, String) -> String) -> String? {
        var found: [(host: String, counts: PilotLightStatus.AppCounts)] = []
        for (host, computer) in computers.sorted(by: { $0.key < $1.key }) {
            guard case .status(let status) = computer else { continue }
            found += status.apps.filter(\.missed).map { (host, $0) }
        }
        if let (host, counts) = found.first(where: { !$0.counts.waits.isEmpty }), let wait = counts.waits.first {
            return PilotLightCopy.cardWaited(guest: wait.name, app: name(counts.slug, host), seconds: wait.seconds)
        }
        if let (host, counts) = found.first(where: { $0.counts.refused > 0 }) {
            return PilotLightCopy.cardRefused(app: name(counts.slug, host), count: counts.refused)
        }
        if let (host, counts) = found.first {
            return PilotLightCopy.cardMissed(app: name(counts.slug, host), count: counts.missing)
        }
        return nil
    }
}

struct PilotLightCard: View {
    @EnvironmentObject private var router: Router
    @EnvironmentObject private var registry: AppRegistry
    @ObservedObject private var store = PilotLightStore.shared

    var body: some View {
        if !store.isActive, !store.isLapsing, let line = PilotLightTip.line(for: store.computers, name: { slug, host in
            PilotLightComputers.name(of: slug, on: host, apps: registry.apps)
        }) {
            TipView(PilotLightTip(line: line)) { _ in router.present(.pilotLight) }
                .tipViewStyle(Style())
                // The style draws the card: TipView's own backing would show around it.
                .tipBackground(Color.clear)
                .padding(.bottom, 8)
        }
    }

    /// Drawn as `TailnetBanner` draws its cards, above which it sits.
    private struct Style: TipViewStyle {
        func makeBody(configuration: Configuration) -> some View {
            VStack(alignment: .leading, spacing: 12) {
                HStack(alignment: .top, spacing: 10) {
                    SettingsSymbol(systemName: "flame.fill", color: .ember)
                    VStack(alignment: .leading, spacing: 4) {
                        configuration.title
                            .font(.headline)
                            .accessibilityAddTraits(.isHeader)
                        configuration.message?
                            .font(.subheadline)
                            .foregroundStyle(.primary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    Button { configuration.tip.invalidate(reason: .tipClosed) } label: {
                        Image(systemName: "xmark")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(.primary)
                            .frame(minWidth: 44, minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .accessibilityLabel("Close")
                    .padding(.top, -12)
                    .padding(.trailing, -12)
                }
                ForEach(configuration.actions) { action in
                    Button(action: action.handler) { action.label().fontWeight(.semibold).minimumHitArea() }
                        .tint(Color.ember)
                }
            }
            .launcherCard()
        }
    }
}

/// Pilot Light's words, apart from the store's: the counts, the card, the trial reminder
/// and the test notification.
enum PilotLightCopy {
    static let tellUs = "Leaving Pilot Light? Tell Us Why"
    static let anotherSubscription = "Your computers already have Pilot Light through another subscription. To pay once, cancel that one where you bought it. This one takes over when it ends."
    static let manage = "Manage Subscription"
    static let refund = "Request a Refund"
    static let lapsing = "Your last payment didn’t go through, so Pilot\u{00A0}Light is off.\nTap Manage Subscription to fix it."
    /// In place of the plan line in Apple's grace period, while this purchase still covers.
    static let paymentFailed = "Your last payment didn’t go through.\nTap Manage Subscription to fix it."
    /// In place of the plan line in billing retry while another purchase covers: fixing this
    /// one would pay twice.
    static let paymentFailedCovered = "Your last payment didn’t go through.\nAnother purchase already keeps Pilot\u{00A0}Light on for your computers, so you can tap Manage Subscription and cancel this one."
    /// Settings' Pilot Light row: what's wrong ahead of On, a failed payment first while this
    /// purchase is what covers or nothing does, or nothing while it's off for no reason to fix.
    /// In billing retry while another purchase covers, nothing needs fixing, so On, as Android's
    /// row says for a purchase on hold. Subscribed in place of On until a computer has it, as
    /// the page's title.
    static func settingsRow(active: Bool, lapse: PilotLightStore.Lapse?, notificationsOff: Bool, computerHasIt: Bool) -> String? {
        if lapse == .grace || lapse == .retry && !active { return "Payment Problem" }
        if active { return notificationsOff ? "Notifications Off" : computerHasIt ? alertOn : "Subscribed" }
        return nil
    }
    static let restore = "Restore Subscription"
    static let seePilotLight = "See Pilot Light"
    static let isOn = "Pilot Light Is On"
    /// The title while this iPhone's purchase covers and no computer has Pilot Light yet.
    static let subscribed = "You’re Subscribed"
    static let managedElsewhere = "You manage Pilot Light with the store you bought it from."
    static let renews = "Renews until canceled."
    static let youPay = "You pay. The people you share with never do."
    /// A day as the free month's lines give it: "Dec 26".
    static func day(_ date: Date, in zone: TimeZone = .current) -> String {
        var style = Date.FormatStyle.dateTime.month(.abbreviated).day()
        style.timeZone = zone
        return date.formatted(style)
    }
    /// The start of the last day on which cancelling at any hour still avoids the charge at
    /// `ends`: Apple needs 24 hours, so it's the day before the day of 24 hours before the end.
    static func cancelBy(_ ends: Date, in calendar: Calendar = .current) -> Date {
        calendar.startOfDay(for: calendar.startOfDay(for: ends - 24 * 3600) - 1)
    }
    /// The plans' terms while the store offers a free month, in the renew line's place: the day
    /// one started now would end, which is the first payment's, and the day to cancel by.
    static func freeMonth(ends: Date) -> String { firstPayment(ends: ends) + " " + payNothing(ends: ends) }
    /// The free month's sentence that states the renewal.
    static func firstPayment(ends: Date) -> String {
        "First payment on \(day(ends)), then renews until you cancel in the Settings app."
    }
    static func payNothing(ends: Date) -> String { "Cancel by \(day(cancelBy(ends))) to pay nothing." }
    /// The refund policy, with the offer.
    static let refundPolicy = "If you cancel, you keep the time left and it won’t renew. Apple handles refund requests."
    /// A plan's price with its period, "$4.99 a month": nil for a product that isn't one of the two.
    static func priced(_ price: String, plan productID: String) -> String? {
        switch productID {
        case PilotLightStore.yearly: "\(price) a year"
        case PilotLightStore.monthly: "\(price) a month"
        default: nil
        }
    }
    /// This iPhone's plan in its free month: when it ends, and the price after while it renews.
    static func freeUntil(_ ends: Date, plan productID: String, price: String?) -> String {
        guard let priced = price.flatMap({ Self.priced($0, plan: productID) }) else { return "Free until \(day(ends))" }
        return "Free until \(day(ends)), then \(priced)"
    }
    /// This iPhone's plan and its price, in the store's own words for the price: nil for a
    /// product that isn't one of the two.
    static func plan(_ productID: String, price: String) -> String? {
        switch productID {
        case PilotLightStore.yearly: "Yearly plan, \(price) a year"
        case PilotLightStore.monthly: "Monthly plan, \(price) a month"
        default: nil
        }
    }
    /// The line under This iPhone's plan: in the free month when it ends (`freeUntil`), past it
    /// the plan and its price while it renews or its end has passed (billing grace), and once it
    /// won't renew, the plan and the day it ends.
    static func planLine(_ productID: String, price: String, freeUntil free: Date?, paidUntil: Date?, renews: Bool, now: Date) -> String? {
        if let free { return freeUntil(free, plan: productID, price: renews ? price : nil) }
        guard !renews, let paidUntil, paidUntil > now,
              let name = productID == PilotLightStore.yearly ? "Yearly" : productID == PilotLightStore.monthly ? "Monthly" : nil else {
            return plan(productID, price: price)
        }
        return "\(name) plan until \(day(paidUntil, from: now))"
    }
    /// A day as a paid plan's end gives it: "Dec 28", with the year once it is six calendar
    /// months or more after `now`.
    static func day(_ date: Date, from now: Date) -> String {
        guard let sixMonths = Calendar.current.date(byAdding: .month, value: 6, to: now), sixMonths <= date else { return day(date) }
        return date.formatted(.dateTime.month(.abbreviated).day().year())
    }
    static let notificationsOff = "Notifications are off for Ovenlight, so you won’t get your apps’ notifications or offline alerts."
    static let openSettings = "Open Settings"
    static let awaitingApproval = "Your purchase was sent for approval, and starts if it’s approved."
    static let noneToRestore = "No Pilot Light subscription found on this Apple Account."
    static let offInSettings = "Off in Settings"
    static let testTitle = "Pilot Light is on"
    /// The test's title when no computer has Pilot Light by the time it goes.
    static let subscribedTestTitle = "You’re subscribed to Pilot Light"
    static let testBody = "Notifications about your apps arrive like this, and so does an alert when a computer you leave on can’t be reached."
    static func trialEndsTitle(_ ends: Date) -> String { "Pilot Light: free till \(day(ends))" }
    /// `price` with its period, as `priced` gives it. The support page typed out, never an email
    /// address: a notification's text opens no links. It allows for a cancel since it was
    /// scheduled, which only a later refresh would see.
    static func trialEndsBody(_ ends: Date, price: String) -> String {
        "If you haven’t canceled, it then renews automatically at \(price) until you do. To avoid being charged, cancel by \(day(cancelBy(ends))): tap here, then Manage Subscription. Questions: ovenlight.app/support"
    }

    /// The row in Pilot Light and the title of its screen.
    static let sleepAlert = "Offline Alert"
    static let alertOn = "On"
    static let alertOff = "Off"
    static let alertNotWatched = "On, not watching yet"
    static let alertCantBeReached = "Can’t Be Reached"
    static let alertOffForALaptop = "Off for a Laptop"
    static let quietHours = "Quiet Hours"
    static let quietFrom = "From"
    static let quietTo = "To"
    static let quietSameTime = "Quiet hours can’t start and end at the same time."
    static let quietTooLong = "Quiet hours can’t be longer than 23 hours."
    static let offOnBattery = "Off, since it’s a laptop that sleeps when closed."
    static let onNotALaptop = "On, since it isn’t a laptop that sleeps when closed."

    static func quietRow(from: String, to: String) -> String { "Quiet \(from) to \(to)" }
    static func computersZone(_ zone: String) -> String { "In the computer’s own time (\(zone))" }
    /// A computer as its Offline Alert's row and sheet name it: by the name the alert gives it,
    /// else by its apps as the stopped line names it, else as "your computer". `start` is for the
    /// start of a sentence.
    static func computer(_ name: String?, apps: [String], start: Bool = false) -> String {
        if let name { return name }
        let which = apps.isEmpty ? "your computer" : "the computer with \(apps.formatted(.list(type: .and)))"
        return start ? which.prefix(1).uppercased() + which.dropFirst() : which
    }
    static func alertMe(_ computer: String?, apps: [String]) -> String {
        "Alert me when \(Self.computer(computer, apps: apps)) can’t be reached"
    }
    static func quietFooter(_ computer: String?, apps: [String]) -> String {
        "\(Self.computer(computer, apps: apps, start: true)) can sleep then without an alert. If it still can’t be reached when they end, the alert comes within about 11 minutes."
    }
    static func changeWhileOnline(_ computer: String?, apps: [String]) -> String {
        "Change these while \(Self.computer(computer, apps: apps)) is online."
    }

    /// A computer by its apps, else as one of the owner's, at the start of a sentence.
    private static func which(_ apps: [String]) -> String {
        apps.isEmpty ? "One of your computers" : "The computer with \(apps.formatted(.list(type: .and)))"
    }

    /// The plans page's line for the owner's computers too old for Pilot Light that get the
    /// update one way (`Update`): `computers` of the `owned` (`ownsOne`).
    static func update(_ update: PilotLightStore.Update, computers: Int, owned: Int) -> String {
        let after = switch update {
        case .itself: "after Ovenlight updates there. It usually updates itself within a few days, with nothing for you to do."
        case .install: "after you install the latest Ovenlight there. The install command is at ovenlight.app/docs/connector."
        }
        if owned == 1 { return "Pilot Light starts on your computer \(after)" }
        return "On \(Self.computers(computers, of: owned)), Pilot Light starts \(after)"
    }

    /// The plans page's one line while some of the computers too old for Pilot Light update
    /// themselves and others need installing: `computers` of the `owned`, of both kinds.
    static func updateBothKinds(computers: Int, owned: Int) -> String {
        "On \(Self.computers(computers, of: owned)), Pilot Light starts after Ovenlight updates there. Not all of them update themselves, so run the install command at ovenlight.app/docs/connector on each."
    }

    /// The update line's last sentence while a free month is offered and none of the owner's
    /// computers can take Pilot Light yet.
    static let freeMonthStarts = "Your free month starts when you subscribe, not when Pilot Light does."

    private static func computers(_ count: Int, of owned: Int) -> String {
        count == owned ? "your computers" : count > 1 ? "\(count) of your computers" : "one of your computers"
    }

    /// The subscriber's line for one computer too old for Pilot Light: by its apps, past three
    /// the first two and how many more, or as the owner's one computer.
    static func update(_ update: PilotLightStore.Update, apps: [String], only: Bool) -> String {
        let named = apps.count > 3 ? Array(apps.prefix(2)) + ["\(apps.count - 2) more apps"] : apps
        let which = only ? "your computer" : apps.isEmpty ? "one of your computers" : "the computer with \(named.formatted(.list(type: .and)))"
        return switch update {
        // One computer needs no "where"; with others, the command installs wherever it runs.
        case .itself: "Pilot Light starts on \(which) after Ovenlight updates there, usually within a few days. If it takes longer, you or your agent can run the install command at ovenlight.app/docs/connector\(only ? "" : " on that computer")."
        case .install: "Pilot Light starts on \(which) after you install the latest Ovenlight there. The install command is at ovenlight.app/docs/connector."
        }
    }

    /// Under "You’re Subscribed" while no computer has been reached (`PilotLightComputers.coming`).
    static func startsOnceReached(only: Bool) -> String {
        only ? "Pilot Light starts once this phone reaches your computer, which happens while Ovenlight is open and your computer is awake."
            : "Pilot Light starts on each computer once this phone reaches it, which happens while Ovenlight is open and that computer is awake."
    }

    /// Under "You’re Subscribed" while this phone isn't signed in to its computers with owner
    /// mode off (`PilotLightComputers.coming`).
    static let signedOut = "This phone isn’t signed in to your computers. To see them here, tap Use My Own Computers in Settings and sign in."
    /// In its place while owner mode is on with no account, as a login expired or a sign-in
    /// not yet finished.
    static let signIn = "This phone isn’t signed in to your computers. Sign in to see them here."

    /// Where the update lines say the install command is.
    static let docsAddress = "ovenlight.app/docs/connector"

    /// A line with the docs address in it, as the page shows it: the address a link to the
    /// page's install section, which never breaks across lines (a word joiner after each slash).
    static func linkingDocs(_ line: String) -> AttributedString {
        var shown = AttributedString(line)
        guard let range = shown.range(of: docsAddress) else { return shown }
        var address = AttributedString(docsAddress.replacingOccurrences(of: "/", with: "/\u{2060}"))
        address.link = URL(string: "https://" + docsAddress + "#install")
        shown.replaceSubrange(range, with: address)
        return shown
    }

    /// A computer whose purchase the relay turned down, the stopped line's first sentence: by
    /// its apps, or as the owner's one computer.
    static func stopped(apps: [String], only: Bool) -> String {
        "Pilot Light is off for \(only ? "your computer" : which(apps).prefix(1).lowercased() + which(apps).dropFirst())."
    }
    /// The rest of the stopped line, on the plans, said once after the last stopped computer. Only
    /// a phone that never `bought` Pilot Light is asked whether the owner subscribed on another.
    static func stoppedRest(several: Bool, bought: Bool) -> String {
        "\(several ? "Their" : "Its") subscription isn’t active." + (bought ? "" : " Subscribed on another phone? Open Ovenlight there.")
    }
    /// Why computers the relay's limit refused stopped: the stopped line's second sentence in
    /// place of `stoppedRest`. A place frees 30 days after a computer's last request the relay
    /// took (relay `STALE`).
    static func noPlace(several: Bool) -> String {
        "\(several ? "Their" : "Its") subscription already covers 10 other computers. A place frees up 30 days after one of them stops using it."
    }
    /// The stopped line's second sentence, in place of `stoppedRest`, for computers support
    /// closed the subscription to: why, and how to add them back. The code is the one
    /// `ovenlight pilot-light` shows on each computer.
    static func closed(several: Bool) -> String {
        several
            ? "Support closed their subscription to all but the computers it named. To add them, tap Contact Us in Settings and send the codes that ovenlight pilot-light shows on them."
            : "Support closed its subscription to all but the computers it named. To add this one, tap Contact Us in Settings and send the code that ovenlight pilot-light shows on it."
    }

    /// A computer whose apps' notifications the relay didn't deliver this week, to phones past
    /// its line, named mid-sentence as the Offline Alert's warning names it.
    static func phoneLineFull(_ computer: String?, apps: [String]) -> String {
        "Notifications from \(Self.computer(computer, apps: apps)) reach up to 15 different phones in any 30 days. It was at 15 this week, so notifications to any more phones weren’t delivered. A phone counts for 30 days after its last notification. To make room, remove guests who no longer use your apps."
    }

    /// A computer whose Offline Alert can't reach some of the owner's phones, past the relay's line.
    static func sleepPastLine(_ computer: String?, apps: [String], phones: Int) -> String {
        "The offline alert for \(Self.computer(computer, apps: apps)) can’t reach \(phones) of your phones. It reaches 20 phones at most, including any that got your apps’ notifications in the last 30 days. To make room, remove guests who no longer use your apps."
    }

    /// A computer whose mailbox the relay paused until `until`, for its writes: the relay asked
    /// for a pause, or the day's room for copies is spent (`rate_limited` either way).
    static func mailboxPaused(apps: [String], until: String) -> String {
        "\(which(apps)) won’t send new copies until \(until). It has sent as many as Pilot Light takes for now."
    }

    /// A wait as the Missed row says it (`waited`).
    static func cardWaited(guest: String, app: String, seconds: Int) -> String {
        "\(guest) waited \(waited(seconds)) to join \(app). With Pilot Light, they’d have seen a copy right away."
    }

    static func cardRefused(app: String, count: Int) -> String {
        count == 1
            ? "\(app) tried to send 1 notification this week, with no server to deliver it."
            : "\(app) tried to send \(count) notifications this week, with no server to deliver them."
    }

    static func cardMissed(app: String, count: Int) -> String {
        "\(count == 1 ? "Someone opened \(app) once" : "People opened \(app) \(count) times") this week while your computer couldn’t be reached, and found no saved copy. With Pilot Light, they’d have seen the latest."
    }

    static let missedHeading = "Missed This Week"
    static let nothingMissed = "Nothing missed."
    static let copyLine = "Copy a Line for Your Agent"
    static let missedOpening = "The last 7 days. An open counts only when a phone couldn’t reach your computer."
    static func missedClosing(many: Bool) -> String {
        many ? "Your computers keep these counts, and they never reach our servers."
            : "Your computer keeps these counts, and they never reach our servers."
    }

    /// The Missed This Week row's kinds of fact, each with the app named, in the order the row
    /// looks for them. The plans leave out what a subscription doesn't fix. A subscriber's row
    /// takes every kind, notifications with no server too (from before Pilot Light was on), so
    /// it never says nothing was missed over a page that lists something.
    enum MissedFact: CaseIterable {
        case wait, missing, old, refused, phoneLimit, copiesOff, tooLarge
        static let plans: [MissedFact] = [.wait, .missing, .refused]
        static let subscriber = allCases

        /// How much of it the app has, none at 0: for a wait, the longest.
        func measure(_ counts: PilotLightStatus.AppCounts) -> Int {
            switch self {
            case .wait: counts.waits.map { $0.seconds + 1 }.max() ?? 0
            case .missing: counts.missing
            case .old: counts.old
            case .refused: counts.refused
            case .phoneLimit: counts.phoneLimit
            case .copiesOff: counts.copiesOff
            case .tooLarge: counts.tooLarge ? 1 : 0
            }
        }

        func line(_ counts: PilotLightStatus.AppCounts, app: String) -> String {
            func opened(_ n: Int) -> String { n == 1 ? "\(app) opened once" : "\(app) opened \(n) times" }
            switch self {
            case .wait:
                let wait = counts.waits.max { $0.seconds < $1.seconds }
                return "\(wait?.name ?? "") waited \(waited(wait?.seconds ?? 0)) to join \(app)."
            case .missing: return "\(opened(counts.missing)) with no saved copy."
            case .old: return "\(opened(counts.old)) with a copy over a day old."
            case .refused:
                return counts.refused == 1 ? "\(app) had 1 notification with no server to deliver it."
                    : "\(app) had \(counts.refused) notifications with no server to deliver them."
            case .phoneLimit:
                return counts.phoneLimit == 1 ? "\(app) had 1 notification that wasn’t delivered."
                    : "\(app) had \(counts.phoneLimit) notifications that weren’t delivered."
            case .copiesOff: return "\(opened(counts.copiesOff)) by \(counts.copiesOff == 1 ? "someone" : "people") it keeps no copy for."
            case .tooLarge: return "\(app)’s copies are too large to send through Pilot Light."
            }
        }
    }

    /// A wait as Missed This Week says it: the largest whole unit, or less than a minute.
    static func waited(_ seconds: Int) -> String {
        seconds < 60 ? "less than a minute"
            : Duration.seconds(seconds).formatted(.units(allowed: [.days, .hours, .minutes], width: .wide, maximumUnitCount: 1))
    }

    /// What the app missed over the week, a sentence for each count: none when it missed nothing.
    /// Old copies only for a `subscriber`: on the plans, a day-old copy that was the latest is
    /// nothing Pilot Light would have changed.
    static func missedLines(_ counts: PilotLightStatus.AppCounts, subscriber: Bool) -> [String] {
        func opened(_ n: Int) -> String { n == 1 ? "Opened once" : "Opened \(n) times" }
        func notifications(_ n: Int, _ one: String, _ many: String) -> String { n == 1 ? "1 notification \(one)" : "\(n) notifications \(many)" }
        var lines: [String] = []
        if counts.missing > 0 { lines.append("\(opened(counts.missing)) with no saved copy.") }
        if subscriber, counts.old > 0 { lines.append("\(opened(counts.old)) with a copy over a day old.") }
        if counts.refused > 0 {
            lines.append(notifications(counts.refused, "had no server to deliver it.", "had no server to deliver them."))
        }
        if counts.phoneLimit > 0 { lines.append(notifications(counts.phoneLimit, "wasn’t delivered.", "weren’t delivered.")) }
        for wait in counts.waits { lines.append("\(wait.name) waited \(waited(wait.seconds)) to join.") }
        if counts.copiesOff > 0 { lines.append("\(opened(counts.copiesOff)) by \(counts.copiesOff == 1 ? "someone" : "people") it keeps no copy for.") }
        if counts.tooLarge { lines.append("Its copies are too large to send through Pilot Light.") }
        return lines
    }

    /// The line the owner gives their agent, in How It Works.
    static let agentLine = "Add Ovenlight notifications to my apps for the moments someone should hear about, like a chore assigned to them."

    static func guestPrompt(owner: String, app: String) -> String {
        "You have a notification about \(owner)’s \(app). To see new ones as they arrive, allow notifications when asked."
    }
}

/// The plans page's lines about the owner's computers (`PilotLightComputers.warnings`): the
/// stopped line and the update lines in plain words, the rest as warnings. Nothing, and no gap,
/// when there are none.
struct PilotLightLines: View {
    let lines: [PilotLightComputers.Line]
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// A line that lands late fades in once what it pushes down has made room, never over it.
    /// One that leaves goes at once, so what moves up never passes under its words. With Reduce
    /// Motion nothing moves to make room, and a line simply shows.
    private var arrives: AnyTransition {
        PilotLightView.motion(.default.delay(0.3), reduceMotion: reduceMotion)
            .map { .asymmetric(insertion: .opacity.animation($0), removal: .identity) } ?? .identity
    }

    var body: some View {
        if !lines.isEmpty {
            VStack(alignment: .leading, spacing: 14) {
                ForEach(lines, id: \.id) { line in
                    Group { if line.plain { Text(PilotLightCopy.linkingDocs(line.text)) } else { ProblemLabel(line.text) } }
                        .transition(arrives)
                }
            }
            .font(.subheadline)
            .frame(maxWidth: .infinity, alignment: .leading)
            .transition(arrives)
        }
    }
}

/// The renewal, the refund policy, then Terms and Privacy, as App Review asks of a subscription,
/// where the store would show its own. Pinned right above the plans (`PilotLightControls`), so
/// they show with the plans and the button on every phone. They open in the page's sheet
/// (`PilotLightView.body`).
struct PilotLightTerms: View {
    /// While a free month is offered, the day it would end: its dates take the renew line's place.
    var freeMonthEnds: Date? = nil

    /// As Markdown: the sentence that states the renewal in bold, as some states ask of a
    /// renewing plan's terms, then the free month's day to cancel by, the refund policy and the links.
    static func markdown(freeMonthEnds ends: Date?) -> String {
        let renewal = ends.map { PilotLightCopy.firstPayment(ends: $0) } ?? PilotLightCopy.renews
        let payNothing = ends.map { [PilotLightCopy.payNothing(ends: $0)] } ?? []
        return (["**\(renewal)**"] + payNothing + [PilotLightCopy.refundPolicy, PilotLightView.policies]).joined(separator: " ")
    }

    var body: some View {
        Text(LocalizedStringKey(Self.markdown(freeMonthEnds: freeMonthEnds)))
            .font(.footnote)
            .foregroundStyle(Color.secondaryText)
            .multilineTextAlignment(.center)
    }
}

/// What Pilot Light does, above the store's prices: a headline and a row for each thing it
/// does, a title and a quieter line. Its small print ends the page.
struct PilotLightPitch: View {
    /// What's wrong on the owner's computers, under what Pilot Light does.
    var lines: [PilotLightComputers.Line] = []

    struct Row {
        let symbol: String
        let title: String
        let detail: String
    }

    /// "Pilot Light" never breaks across lines.
    static let headline = "When your computer sleeps or goes offline, Pilot\u{00A0}Light stays lit."
    static let rows = [
        Row(symbol: "moon.zzz", title: "Your apps open with the latest",
            detail: "Even while your computer sleeps, your phone shows what changed."),
        Row(symbol: "envelope.open", title: "Invites open right away",
            detail: "Invite someone and they see a copy, even while your computer sleeps."),
        Row(symbol: "app.badge", title: "Our servers deliver notifications",
            detail: "When an app sends one, it reaches you and the people you share with."),
        Row(symbol: "bell.badge", title: offlineTitle,
            detail: "Get an alert when a computer you leave on can’t be reached."),
    ]
    static let offlineTitle = "Know when your computer is offline"
    static let footnote = "Your apps’ copies, notifications and alerts are encrypted on your computer, so no one in between can read them, us included."
    static let computersLine = "One subscription covers up to 10 computers."
    static let phonesLine = "Each computer’s notifications reach up to 15 different phones in any 30 days."

    /// One width for every row's symbol, so the titles and their lines start together.
    @ScaledMetric(relativeTo: .subheadline) private var symbolWidth: CGFloat = 24

    var body: some View {
        VStack(spacing: 10) {
            Text(Self.headline)
                .font(.display(.title3))
                .accessibilityAddTraits(.isHeader)
                .multilineTextAlignment(.center)
            VStack(alignment: .leading, spacing: 6) {
                ForEach(Self.rows, id: \.title) { row in
                    HStack(alignment: .firstTextBaseline, spacing: 12) {
                        Image(systemName: row.symbol)
                            .frame(width: symbolWidth)
                            .accessibilityHidden(true)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(row.title).fontWeight(.semibold)
                            Text(row.detail).foregroundStyle(Color.secondaryText)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    // One stop for VoiceOver, the title then its line.
                    .accessibilityElement(children: .combine)
                }
            }
            .font(.subheadline)
            PilotLightLines(lines: lines)
        }
    }
}

/// The store's pinned controls with the terms right above the plans: the compact picker, Try It
/// Free and Restore as the store draws them, so the terms stay in view with the button.
struct PilotLightControls: SubscriptionStoreControlStyle {
    typealias Placement = CompactPickerSubscriptionStoreControlStyle.Placement
    var freeMonthEnds: Date?

    func makeBody(configuration: Configuration) -> some View {
        VStack(spacing: 16) {
            // In from the edges as the plans are.
            PilotLightTerms(freeMonthEnds: freeMonthEnds)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 16)
                .tint(Color.ember)
            CompactPickerSubscriptionStoreControlStyle().makeBody(configuration: configuration)
        }
        // The bar at its own height, whatever the page offers it: offered room, it has the
        // whole page measured again under it each time the scroll meets its end, a stall of a
        // few frames (`testThePlansScrollToTheirEndWithoutAStall`).
        .fixedSize(horizontal: false, vertical: true)
    }
}

/// How It Works, from the plans and from the list alike: what a buyer asks, each answered in
/// a few sentences, the line to give the owner's agent for notifications, then the open source
/// line and the Privacy Policy.
struct PilotLightHowItWorks: View {
    static let title = "How It Works"
    static let openSource = "Your subscription keeps Ovenlight open source."
    static let privacyPolicy = "Privacy Policy"
    /// The answer the agent's line follows.
    static let notificationsQuestion = "How do my apps send notifications?"

    /// A free month is offered, or this iPhone's purchase is in one and renews after it.
    var freeMonth = false
    /// Cancelling is in the Settings app: false while another store's purchase covers the owner.
    var cancelInSettings = true
    @State private var privacy = false

    struct Answer: Hashable {
        let question: String
        let answer: String
    }

    static func answers(freeMonth: Bool, cancelInSettings: Bool) -> [Answer] {
        var charged = "When your free month ends, or right away if you’ve had one before. After that, your plan renews each month or year until you cancel."
        // `TrialReminder`: only in a free month that renews after it.
        if freeMonth { charged += " To avoid a charge, cancel at least a day before the free month ends. If notifications are on, Ovenlight reminds you in time to cancel." }
        if cancelInSettings { charged += " You can cancel any time in the Settings app." }
        return [
            Answer(question: "What if I don’t subscribe?",
                   answer: "Your apps still open whenever your computer is awake. While it sleeps, they can show what you last saw, and invites wait for it to wake. Either way, there’s no server to deliver your apps’ notifications or offline alerts."),
            Answer(question: "Can people change things while my computer sleeps?",
                   answer: "Usually not, even with Pilot\u{00A0}Light. A copy is for looking, so a change made there isn’t saved unless the app says it will send it later."),
            Answer(question: "When am I charged?", answer: charged),
            Answer(question: notificationsQuestion,
                   answer: "An app asks Ovenlight on your computer to send one, and our servers deliver it to you and the people you share with. Your computer sends them only while it’s awake, so a reminder for a set time needs it awake then. To add them to your apps, give your agent this line:"),
            Answer(question: "When do I get an offline alert?",
                   answer: "Usually about 11 minutes after a computer you leave on can’t be reached, with an all-clear once it’s back. On a laptop that sleeps when closed, the alert is off unless you turn it on."),
            Answer(question: "Do two computers cost twice?",
                   answer: "No. One subscription covers up to 10 computers. Each computer’s notifications reach up to 15 different phones in any 30 days."),
            Answer(question: "What do invites show?",
                   answer: "With Pilot\u{00A0}Light, someone you invite by name sees a copy until they can join. Someone using a group link waits for your computer to wake."),
            Answer(question: "Do guests keep a copy?", answer: "Only for apps where you turn that on, from your computer or with your agent."),
            Answer(question: "What’s kept on our servers?",
                   answer: "Copies of your apps for when your computer sleeps. Your computer encrypts them, along with the notifications and alerts we pass on, so no one in between can read them, us included. Copies are deleted about 30 days after the last one your computer sends. The Privacy Policy lists the rest."),
        ]
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 24) {
                ForEach(Self.answers(freeMonth: freeMonth, cancelInSettings: cancelInSettings), id: \.self) { answer in
                    VStack(alignment: .leading, spacing: 6) {
                        Text(answer.question)
                            .font(.headline)
                            .accessibilityAddTraits(.isHeader)
                        Text(answer.answer)
                            .font(.subheadline)
                            .foregroundStyle(Color.secondaryText)
                        if answer.question == Self.notificationsQuestion {
                            PilotLightAgentLine().padding(.top, 6)
                        }
                    }
                }
                Text(Self.openSource)
                    .font(.subheadline)
                    .foregroundStyle(Color.secondaryText)
                Button(Self.privacyPolicy) { privacy = true }
                    .font(.subheadline.weight(.semibold))
                    .minimumHitArea()
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(24)
        }
        .background(Color.groupedBackground)
        .navigationTitle(Self.title)
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $privacy) { SafariView(url: AppLinks.privacyPolicy).ignoresSafeArea() }
    }
}

/// One of the owner's computers' Offline Alert: the switch, with why while it's the default,
/// and the quiet hours. Each change goes to the computer at once, one after another, and
/// its answer is what shows. While the computer can't be reached the settings show
/// read-only, since its connector holds them.
struct SleepAlertPage: View {
    let host: String
    /// The computer's apps, to name it by when its connector gives no name.
    let apps: [String]
    @ObservedObject private var store = PilotLightStore.shared
    @ObservedObject private var node = NodeManager.shared
    @ObservedObject private var push = PushRegistration.shared
    @Environment(\.dismiss) private var dismiss
    /// The settings as changed here, ahead of the computer's answer.
    @State private var changed: SleepAlert?
    @State private var saving: Task<Void, Never>?
    @State private var failure: String?

    /// A save the computer didn't answer, rather than one it refused.
    static func unanswered(_ error: Error) -> Bool { (error as? AdminError ?? .unreachable) == .unreachable }

    /// The settings as changed here once a save of `wanted` has ended, with the computer's
    /// `answer`: that shows, unless an edit made since is still to be saved, or a quiet window
    /// the connector would refuse is (it stays on top of the answer, with its reason).
    static func settled(_ changed: SleepAlert?, after wanted: SleepAlert, answer: SleepAlert) -> SleepAlert? {
        guard changed == wanted else { return changed }
        guard let quiet = wanted.quiet, quiet.problem != nil else { return nil }
        var shown = answer
        shown.quiet = quiet
        return shown
    }

    private var status: PilotLightStatus? {
        if case .status(let status) = store.computers[host] { status } else { nil }
    }

    var body: some View {
        Group {
            if let status { form(status) } else { ProgressView() }
        }
        .navigationTitle(PilotLightCopy.sleepAlert)
        .navigationBarTitleDisplayMode(.inline)
        // The computer now answers on another host, or the owner signed out: it goes back, as on Android.
        .onChange(of: status == nil) { _, gone in if gone { dismiss() } }
    }

    /// A quiet hours time. A disabled picker keeps its time black: read-only greys it, as the
    /// switches dim, and VoiceOver reads the picker's own name.
    private func quietTime(_ title: String, _ selection: Binding<Date>, readOnly: Bool) -> some View {
        LabeledContent {
            DatePicker(title, selection: selection, displayedComponents: .hourAndMinute)
                .labelsHidden()
                .opacity(readOnly ? 0.4 : 1)
        } label: {
            Text(title).accessibilityHidden(true)
        }
    }

    private func form(_ status: PilotLightStatus) -> some View {
        let alert = changed ?? SleepAlert(status)
        // Away (listed offline): read-only. A save it didn't answer shows why and leaves the settings as editable as before.
        let readOnly = !node.ownersOnlineHosts.contains(host)
        let offline = PilotLightCopy.changeWhileOnline(status.computer, apps: apps)
        return Form {
            // Open Settings works whether or not the computer is away.
            if push.denied {
                Section { NotificationsOff().frame(maxWidth: .infinity) }
                    .ovenlightRows()
            }
            Section {
                Toggle(PilotLightCopy.alertMe(status.computer, apps: apps), isOn: Binding(get: { alert.on }) { on in
                    change { $0.on = on; $0.isDefault = false }
                })
            } footer: {
                FormFooter {
                    VStack(alignment: .leading, spacing: 8) {
                        if let failure { ProblemLabel(failure) }
                        if readOnly, failure != offline { Text(offline) }
                        if let note = alert.defaultNote { Text(note) }
                    }
                }
            }
            .ovenlightRows()
            // The switches and pickers beside their labels: the grouped style stacks a long value.
            .labeledContentStyle(.automatic)
            .disabled(readOnly)
            if alert.on {
                Section {
                    Toggle(PilotLightCopy.quietHours, isOn: Binding(get: { alert.quiet != nil }) { on in
                        change { $0.quiet = on ? .overnight : nil }
                    })
                    if let quiet = alert.quiet {
                        quietTime(PilotLightCopy.quietFrom, time(quiet.from) { minutes in change { $0.quiet?.from = minutes } }, readOnly: readOnly)
                        quietTime(PilotLightCopy.quietTo, time(quiet.to) { minutes in change { $0.quiet?.to = minutes } }, readOnly: readOnly)
                    }
                } footer: {
                    FormFooter {
                        VStack(alignment: .leading, spacing: 8) {
                            if let problem = alert.quiet?.problem { ProblemLabel(problem) }
                            if alert.quiet != nil, let zone = SleepAlert.zone(utcOffset: status.utcOffset) {
                                Text(PilotLightCopy.computersZone(zone))
                            }
                            Text(PilotLightCopy.quietFooter(status.computer, apps: apps))
                        }
                    }
                }
                .ovenlightRows()
                .labeledContentStyle(.automatic)
                // The pickers show the computer's own time: a time of day as a date in UTC.
                .environment(\.timeZone, .gmt)
                .disabled(readOnly)
            }
        }
        .ovenlightGroupedBackground()
        .announcing(failure)
        .announcing(readOnly ? offline : nil)
    }

    /// A picker's time of day, "HH:MM", as a date on 1 January 1970 in UTC.
    private func time(_ value: String, set: @escaping (String) -> Void) -> Binding<Date> {
        Binding {
            Date(timeIntervalSince1970: TimeInterval((QuietHours.minutes(value) ?? 0) * 60))
        } set: { date in
            var calendar = Calendar(identifier: .gregorian)
            calendar.timeZone = .gmt
            let parts = calendar.dateComponents([.hour, .minute], from: date)
            set(QuietHours.time((parts.hour ?? 0) * 60 + (parts.minute ?? 0)))
        }
    }

    /// Shows a change at once and sends it after any before it. What goes is what differs
    /// from the computer's last answer by then. One it refuses or doesn't answer puts its answer
    /// back and says why, unless a later edit is waiting, which the next save sends with it.
    private func change(_ edit: (inout SleepAlert) -> Void) {
        guard let status else { return }
        var alert = changed ?? SleepAlert(status)
        let problem = alert.quiet?.problem
        edit(&alert)
        changed = alert
        // The inline reason, said aloud: the window isn't sent.
        if let now = alert.quiet?.problem, now != problem { AccessibilityNotification.Announcement(now).post() }
        failure = nil
        let before = saving
        saving = Task {
            await before?.value
            guard let status = self.status, let wanted = changed else { return }
            guard let body = SleepAlert.change(from: SleepAlert(status), to: wanted) else {
                changed = Self.settled(changed, after: wanted, answer: SleepAlert(status))
                return
            }
            do {
                try await store.changeAlerts(body, on: host)
                failure = nil
            } catch {
                failure = Self.unanswered(error) ? PilotLightCopy.changeWhileOnline(status.computer, apps: apps) : AdminError.message(for: error)
            }
            changed = Self.settled(changed, after: wanted, answer: SleepAlert(self.status ?? status))
        }
    }
}
