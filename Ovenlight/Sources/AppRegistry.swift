import Combine
import ImageIO
import os
import SwiftUI
import WebKit

/// The user's apps, persisted as JSON in Application Support, with icons cached beside it.
@MainActor
final class AppRegistry: ObservableObject {
    @Published private(set) var apps: [WebApp] = []
    /// Hosts of apps the user removed; discovery won't add them back.
    private var dismissedHosts: Set<String> = []
    /// A file is there but couldn't be read (a prewarmed launch before the first unlock)
    /// or decoded. Nothing is saved over it and no data store is swept, until a reload
    /// reads it.
    private(set) var loadFailed = false
    /// Apps another build saved that this one can't read (see `SavedJSON.List`).
    private var unread: [Any] = []
    /// Every saved app was read, so cleaning up after the list deletes only what it means to.
    var readInFull: Bool { !loadFailed && unread.isEmpty }
    private var reloadOnUnlock: AnyCancellable?

    private let directory: URL
    private var fileURL: URL { directory.appendingPathComponent("apps.json") }
    private var dismissedURL: URL { directory.appendingPathComponent("dismissed-hosts.json") }
    var iconsDirectory: URL { directory.appendingPathComponent("icons", isDirectory: true) }
    /// The session to fetch an app's page and icon with: through the app's node (nil
    /// while it isn't up, and for a refused app; see `NodeManager.session(for:)`).
    private let session: @MainActor (WebApp) -> URLSession?

    init(directory: URL? = nil, session: (@MainActor (WebApp) -> URLSession?)? = nil) {
        let base = directory ?? SavedJSON.directory
        self.directory = base
        self.session = session ?? { NodeManager.shared.session(for: $0) }
        try? FileManager.default.createDirectory(at: iconsDirectory, withIntermediateDirectories: true)
        load()
        reloadOnUnlock = SavedJSON.whenUnlocked { [weak self] in self?.reloadIfFailed() }
    }

    /// Reads the files again if they couldn't be read before.
    func reloadIfFailed() {
        if loadFailed { load() }
    }

    private func load() {
        do {
            let loaded = try SavedJSON.read([WebApp].self, from: fileURL) ?? .init()
            dismissedHosts = Set(try SavedJSON.read([String].self, from: dismissedURL)?.elements ?? [])
            apps = loaded.elements
            unread = loaded.unread
            loadFailed = false
            if !unread.isEmpty { SavedJSON.log.error("apps: kept \(self.unread.count) this version can't read") }
        } catch {
            loadFailed = true
            SavedJSON.log.error("apps: couldn't read: \(String(describing: error), privacy: .public)")
        }
    }

    /// Whether the apps were saved: none are while the file couldn't be read.
    @discardableResult
    private func save() -> Bool {
        guard !loadFailed else { return false }
        var saved = true
        do {
            try SavedJSON.encode(apps, keeping: unread)
                .write(to: fileURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        } catch {
            saved = false
            SavedJSON.log.error("apps: couldn't save: \(String(describing: error), privacy: .public)")
        }
        do {
            try JSONEncoder().encode(dismissedHosts)
                .write(to: dismissedURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        } catch {
            SavedJSON.log.error("dismissed hosts: couldn't save: \(String(describing: error), privacy: .public)")
        }
        return saved
    }

    /// Icons read once from disk; views ask on every render.
    private var icons: [String: UIImage] = [:]

    func icon(for app: WebApp) -> UIImage? {
        guard let file = app.iconFile else { return nil }
        if let icon = icons[file] { return icon }
        let icon = (try? Data(contentsOf: iconsDirectory.appendingPathComponent(file))).flatMap(Self.iconImage(from:))
        icons[file] = icon
        return icon
    }

    /// Decodes an icon no larger than the largest one drawn (96 points, while an app
    /// opens) at 3x. The server chooses the image, and earlier builds saved it as it came,
    /// so one over 4096 pixels a side is refused before decoding: for an interlaced PNG, a
    /// GIF or a WebP, ImageIO makes the full-size bitmap even for a thumbnail.
    nonisolated static func iconImage(from data: Data) -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int, width <= 4096,
              let height = properties[kCGImagePropertyPixelHeight] as? Int, height <= 4096 else { return nil }
        return Screenshot.image(from: data, maxPixels: 288)
    }

    /// Adds an app by its address, or returns the owner's own app already listed for that host,
    /// now marked as added by it too.
    @discardableResult
    func add(url: URL) -> WebApp {
        let host = Discovery.normalizedHost(url.host ?? "")
        if let index = apps.firstIndex(where: { !$0.isShared && Discovery.normalizedHost($0.host) == host }) {
            if !apps[index].addedByAddress {
                apps[index].addedByAddress = true
                save()
            }
            return apps[index]
        }
        var app = WebApp(name: url.host ?? url.absoluteString, startURL: url)
        app.addedByAddress = true
        dismissedHosts.remove(Discovery.normalizedHost(app.host))
        apps.append(app)
        save()
        Task { await refreshMetadata(for: app.id) }
        return app
    }

    func rename(_ id: UUID, to name: String) {
        guard let index = apps.firstIndex(where: { $0.id == id }) else { return }
        apps[index].name = name
        save()
    }

    /// Adds an app someone shared, once its invite is claimed, or, as a starter opening until
    /// `starterExpires`, from the starter copy in `dataStoreID` that invite `starterInvite`
    /// opened while its claim waits. An app already listed for that host in that membership is
    /// returned with its storage kept (its claim then makes its push key anew, see
    /// `GuestManager.claimed`). A starter listed there, whichever of the host's invites
    /// opened it, becomes the claimed app: it takes the claim's names in place of the link's,
    /// stops being a starter, and starts in a fresh data store, since whoever relayed the link
    /// could have signed the starter. Every app of the membership takes the owner's name as
    /// this claim gave it, the same one its membership keeps. Nil, adding nothing, for a host
    /// another membership holds (see `isShared(_:outside:)`) or when the list couldn't be saved.
    @discardableResult
    func addShared(name: String, host: String, slug: String, membershipID: String, sharedBy: String, dataStoreID: UUID? = nil,
                   starterExpires: Date? = nil, starterInvite: String? = nil) -> WebApp? {
        let host = Discovery.normalizedHost(host)
        guard !isShared(host, outside: membershipID) else { return nil }
        let renamed = apps.indices.filter { apps[$0].membershipID == membershipID && apps[$0].sharedBy != sharedBy }
        for index in renamed { apps[index].sharedBy = sharedBy }
        if !renamed.isEmpty { save() }
        if let index = apps.firstIndex(where: { $0.membershipID == membershipID && Discovery.normalizedHost($0.host) == host }) {
            if apps[index].isStarter, starterExpires == nil {
                if apps[index].hasDefaultName { apps[index].name = name }
                apps[index].manifestName = name
                apps[index].slug = WebApp.keptSlug(slug)
                apps[index].starterExpires = nil
                apps[index].starterInvite = nil
                // A starter is read-only, so nothing in its store is worth keeping.
                let starterStore = apps[index].dataStoreID
                WebViewPool.shared.discard(apps[index].id)
                WebViewPool.shared.dropWaitingDownloads(of: apps[index].id)
                apps[index].dataStoreID = UUID()
                Task { await removeDataStores([starterStore]) }
            }
            return save() ? apps[index] : nil
        }
        var app = WebApp(name: name, startURL: URL(string: "https://\(host)/")!)
        if let dataStoreID { app.dataStoreID = dataStoreID }
        app.starterExpires = starterExpires
        app.starterInvite = starterInvite
        app.manifestName = name
        app.slug = WebApp.keptSlug(slug)
        app.membershipID = membershipID
        app.sharedBy = sharedBy
        app.isNew = true
        apps.append(app)
        guard save() else {
            apps.removeLast()
            return nil
        }
        Task { await refreshMetadata(for: app.id) }
        return app
    }

    /// Whether an app of a membership other than `membershipID` (any, when nil) is at `host`.
    /// One host belongs to one membership: push keys, slots and mailbox copies go by host.
    func isShared(_ host: String, outside membershipID: String?) -> Bool {
        let host = Discovery.normalizedHost(host)
        return apps.contains { $0.membershipID != nil && $0.membershipID != membershipID && Discovery.normalizedHost($0.host) == host }
    }

    /// A shared app's tile takes the name its connector gives it now (by host), unless the
    /// guest renamed it, as the owner's own apps do from discovery.
    func takeSharedNames(_ names: [String: String], in membershipID: String) {
        var changed = false
        for index in apps.indices where apps[index].membershipID == membershipID {
            guard let name = names[Discovery.normalizedHost(apps[index].host)], name != apps[index].manifestName else { continue }
            if apps[index].hasDefaultName { apps[index].name = name }
            apps[index].manifestName = name
            changed = true
        }
        if changed { save() }
    }

    /// The app was opened: its tile loses the new dot, for good.
    func markOpened(_ id: UUID) {
        guard let index = apps.firstIndex(where: { $0.id == id }), apps[index].isNew else { return }
        apps[index].isNew = false
        save()
    }

    /// Moves one app so it ends up at `index` (clamped), the way the Home Screen drops it.
    func move(_ id: UUID, to index: Int) {
        let moved = HomeReorder.moving(apps, id: id, to: index)
        guard moved != apps else { return }
        apps = moved
        save()
    }

    /// Removes the apps and deletes everything they stored (cookies, storage, caches, and files
    /// waiting to be saved). Several go in one call, so none waits on another's store.
    /// Discovery won't add one of the owner's own apps back, unless `dismissing` is false: an
    /// app its computer stopped publishing comes back once it's published again.
    func remove(_ ids: [UUID], dismissing: Bool = true) async {
        let gone = apps.filter { ids.contains($0.id) }
        if dismissing {
            for app in gone where !app.isShared { dismissedHosts.insert(Discovery.normalizedHost(app.host)) }
        }
        await remove(gone)
    }

    /// Removes the apps found on the owner's computers, and everything they stored, as the
    /// owner signs out. The tailnet is forgotten, so its dismissals go too: signing in again
    /// finds them all.
    func removeDiscovered() async {
        if !dismissedHosts.isEmpty {
            dismissedHosts = []
            save()
        }
        await remove(apps.filter { $0.discovered && !$0.isShared })
    }

    private func remove(_ gone: [WebApp]) async {
        guard !gone.isEmpty else { return }
        let ids = Set(gone.map(\.id))
        apps.removeAll { ids.contains($0.id) }
        let saved = save()
        for app in gone {
            WebViewPool.shared.discard(app.id)
            WebViewPool.shared.dropWaitingDownloads(of: app.id)
            if let file = app.iconFile {
                icons[file] = nil
                try? FileManager.default.removeItem(at: iconsDirectory.appendingPathComponent(file))
            }
            StatusBarTint.forget(app)
            // A key is the host's: another app at the host keeps it.
            if !apps.contains(where: { Discovery.normalizedHost($0.host) == Discovery.normalizedHost(app.host) }) {
                PushRegistration.shared.forget(app)
            }
        }
        // Unsaved, the list still names the apps at the next launch, so their data stays for them
        // until a save drops them and the launch sweep deletes the stores (`sweepUnusedDataStores`).
        if saved { await removeDataStores(gone.map(\.dataStoreID)) }
        await CopyContentRules.sweep(keeping: Set(apps.map(\.host)))
    }

    /// Deletes a data store's cookies, storage and caches. Always go through
    /// here: touching the default store first starts WebKit, and removing a store before
    /// anything else has used it crashes the app when the removal completes.
    ///
    /// A web view that is still closing keeps its store in use, and removing a store in
    /// use fails. So every store's data is cleared at once, and only then is each store
    /// itself removed once it's free: retried here, and swept at the next launch. One store's
    /// retries never keep another's data on disk.
    ///
    /// WebKit queues the open of each new store session's tracking-prevention database. A
    /// removal that beats it deletes the store's folder, and the open then makes it again,
    /// empty. So a store counts as gone only when the listing stops naming it after a pause.
    /// After the part callers wait for, rounds 1, 2, 4 and 8 seconds apart remove again each
    /// store still listed that no app uses.
    private func removeDataStores(_ ids: [UUID]) async {
        guard !ids.isEmpty else { return }
        // A Keep Warm copy is part of what the store keeps, and so is what the mailbox staged
        // for it: a fetch under way ends first.
        await KeepWarmSession.removing(ids) {
            for id in ids {
                CopyStore.shared.remove(id)
                // Its record goes with the app, though the copy's own removal keeps it.
                CopyStore.shared.removePerson(of: id)
                Mailbox.shared.removeStaged(id)
            }
        }
        _ = WKWebsiteDataStore.default()
        for id in ids {
            await WKWebsiteDataStore(forIdentifier: id).removeData(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast)
        }
        var left = ids
        for delay in [0.0, 1, 2, 4, 8] where !left.isEmpty {
            try? await Task.sleep(for: .seconds(delay))
            var inUse: [UUID] = []
            for id in left {
                if (try? await WKWebsiteDataStore.remove(forIdentifier: id)) == nil { inUse.append(id) }
            }
            left = inUse
        }
        let rounds = Task {
            for delay in [1.0, 2, 4, 8] {
                try? await Task.sleep(for: .seconds(delay))
                let listed = Set(await Self.listedDataStores())
                for id in unusedDataStores(among: ids.filter(listed.contains)) {
                    try? await WKWebsiteDataStore.remove(forIdentifier: id)
                }
            }
        }
        #if DEBUG
        removalRounds = rounds
        #endif
    }

    private static func listedDataStores() async -> [UUID] {
        await withCheckedContinuation { continuation in
            WKWebsiteDataStore.fetchAllDataStoreIdentifiers { continuation.resume(returning: $0) }
        }
    }

    #if DEBUG
    /// For tests: the launch's sweep has run, and won't take a test's copy any more.
    static var swept = false
    /// For tests: the rounds after this registry's latest removal (see `removeDataStores`).
    private(set) var removalRounds: Task<Void, Never>?
    #endif

    /// Removes data stores no app uses: ones a removal couldn't delete while a web view
    /// still held them. Runs once WebKit is up, after launch.
    func sweepUnusedDataStores() async {
        #if DEBUG
        defer { Self.swept = true }
        #endif
        if readInFull {
            CopyStore.shared.sweep(keeping: Set(apps.map(\.dataStoreID)))
            Mailbox.shared.sweepStaged(keeping: Set(apps.map(\.dataStoreID)))
            await CopyContentRules.sweep(keeping: Set(apps.map(\.host)))
        }
        _ = WKWebsiteDataStore.default()
        for id in unusedDataStores(among: await Self.listedDataStores()) {
            try? await WKWebsiteDataStore.remove(forIdentifier: id)
        }
    }

    /// None while any app couldn't be read: its store would look unused.
    func unusedDataStores(among all: [UUID]) -> [UUID] {
        guard readInFull else { return [] }
        let used = Set(apps.map(\.dataStoreID))
        return all.filter { !used.contains($0) }
    }

    /// Signs the app out of everything by wiping its data store and starting a fresh one.
    func clearData(_ id: UUID) async {
        guard let index = apps.firstIndex(where: { $0.id == id }) else { return }
        let old = apps[index].dataStoreID
        WebViewPool.shared.discard(id)
        WebViewPool.shared.dropWaitingDownloads(of: id)
        let new = UUID()
        CopyStore.shared.carryPerson(from: old, to: new)
        apps[index].dataStoreID = new
        save()
        await removeDataStores([old])
    }

    /// Adds apps found on the tailnet and updates the ones already listed.
    func mergeDiscovered(_ found: [DiscoveredApp]) async {
        let merged = DiscoveryMerge.merge(found, into: apps, dismissedHosts: dismissedHosts)
        if merged != apps {
            apps = merged
            save()
        }
        for item in found {
            guard let app = apps.first(where: { !$0.isShared && Discovery.normalizedHost($0.host) == Discovery.normalizedHost(item.host) }),
                  app.iconFile == nil, let iconURL = item.iconURL else { continue }
            await saveIcon(from: iconURL, for: app.id)
        }
    }

    /// Fetches the app's page and manifest to fill in its name, theme color and icon. A
    /// connector's ovenlight.json comes first when the app has one, and is all it needs: the
    /// connector already looked in the page for an icon. Saves only a change. `keepingIcon`
    /// leaves an icon the app has as it is. False when the app couldn't be read.
    @discardableResult
    func refreshMetadata(for id: UUID, keepingIcon: Bool = false) async -> Bool {
        guard let app = apps.first(where: { $0.id == id }), let session = session(app) else { return false }
        if app.hasConnector, let url = URL(string: "https://\(app.host)\(OvenlightManifest.path)"),
           let data = await Self.body(from: url, in: session), let manifest = OvenlightManifest.parse(data),
           let index = apps.firstIndex(where: { $0.id == id }) {
            var updated = apps[index]
            if updated.hasDefaultName { updated.name = manifest.name }
            updated.manifestName = manifest.name
            if let theme = manifest.themeColor { updated.themeColorHex = theme }
            if updated.slug == nil { updated.slug = manifest.slug }
            updated.shareTarget = manifest.shareTarget(keeping: updated.shareTarget)
            if updated != apps[index] { apps[index] = updated; save() }
            if !(keepingIcon && app.iconFile != nil),
               let iconURL = DiscoveredApp(host: Discovery.normalizedHost(app.host), manifest: manifest).iconURL {
                await saveIcon(from: iconURL, for: id)
            }
            return true
        }
        guard let data = await Self.body(from: app.startURL, in: session) else { return false }
        // Off the main actor: a page can run to megabytes.
        let (links, title) = await Task.detached { [startURL = app.startURL] in
            let html = String(decoding: data, as: UTF8.self)
            return (ManifestParser.links(inHTML: html, baseURL: startURL), ManifestParser.title(inHTML: html))
        }.value
        var meta = ManifestParser.Metadata(name: title)
        // A manifest that didn't load says nothing about its share target.
        var readTarget = links.manifest == nil
        if let manifestURL = links.manifest, let data = await Self.body(from: manifestURL, in: session) {
            let fromManifest = ManifestParser.metadata(fromManifest: data, manifestURL: manifestURL)
            meta.name = fromManifest.name ?? meta.name
            meta.themeColorHex = fromManifest.themeColorHex
            meta.iconURL = fromManifest.iconURL
            meta.shareTarget = fromManifest.shareTarget
            readTarget = true
        }
        guard let index = apps.firstIndex(where: { $0.id == id }) else { return false }
        var updated = apps[index]
        // Keep a name the user typed; only replace the placeholder host name.
        if let name = InviteLink.label(meta.name), updated.hasDefaultName, !updated.hasConnector {
            updated.name = name
        }
        if let theme = meta.themeColorHex { updated.themeColorHex = theme }
        if readTarget { updated.shareTarget = meta.shareTarget }
        if updated != apps[index] { apps[index] = updated; save() }
        if !(keepingIcon && app.iconFile != nil), let iconURL = meta.iconURL ?? links.touchIcon {
            await saveIcon(from: iconURL, for: id)
        }
        return true
    }

    private func saveIcon(from url: URL, for id: UUID) async {
        guard let app = apps.first(where: { $0.id == id }), let session = session(app),
              let data = await Self.body(from: url, in: session),
              let image = await Task.detached(operation: { Self.iconImage(from: data) }).value, let png = image.pngData(),
              let index = apps.firstIndex(where: { $0.id == id }) else { return }
        let file = "\(id.uuidString).png"
        // A write that fails leaves the icon as it was: an app with none tries again later.
        guard (try? png.write(to: iconsDirectory.appendingPathComponent(file), options: .atomic)) != nil else { return }
        // A refreshed icon keeps its file name, so `apps` may not change; say so anyway.
        objectWillChange.send()
        icons[file] = image
        apps[index].iconFile = file
        save()
    }

    /// Only a 2xx answer counts. A redirect to an address comes back as itself, and its page,
    /// like an error page, says nothing about the app. A page or manifest can name any URL,
    /// so plain HTTP to a tailnet name is refused here too (`NavigationPolicy.isPlainHTTPToTailnet`).
    private static func body(from url: URL, in session: URLSession) async -> Data? {
        guard !NavigationPolicy.isPlainHTTPToTailnet(url), let (data, response) = try? await session.cappedData(from: url),
              let status = (response as? HTTPURLResponse)?.statusCode, (200..<300).contains(status) else { return nil }
        return data
    }

    func refreshAllMissingIcons() async {
        for app in apps where app.iconFile == nil {
            await refreshMetadata(for: app.id)
        }
    }
}

extension Color {
    /// Every theme color is read here, on each draw: a string longer than a color can be is
    /// refused before it costs anything.
    init?(hex: String?) {
        guard let text = hex, text.utf8.count <= WebApp.maxThemeColor else { return nil }
        var hex = text.trimmingCharacters(in: .whitespaces)
        if hex.hasPrefix("#") { hex.removeFirst() }
        if hex.count == 3 { hex = hex.map { "\($0)\($0)" }.joined() }
        guard hex.count == 6, let value = UInt32(hex, radix: 16) else { return nil }
        self.init(red: Double((value >> 16) & 0xFF) / 255,
                  green: Double((value >> 8) & 0xFF) / 255,
                  blue: Double(value & 0xFF) / 255)
    }
}
