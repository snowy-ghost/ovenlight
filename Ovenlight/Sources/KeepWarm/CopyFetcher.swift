import Foundation

/// Brings an app's copy from its computer, over the tailnet, while the app is live: the
/// manifest, then the bodies this iPhone lacks, each checked against its hash, then the
/// manifest swapped in. A copy that can't be completed leaves the one before in place.
enum CopyFetcher {
    enum Outcome: Equatable {
        case updated
        /// The connector keeps no copy for this person (Keep Warm off, or a connector
        /// without it): the one here was deleted.
        case removed
        case failed
    }

    static let parallel = 4

    static func refresh(host: String, storeID: UUID, session: URLSession, store: CopyStore = .shared, now: Date = .now) async -> Outcome {
        guard let url = URL(string: "https://\(host)/__ovenlight/copy"),
              let (data, response) = try? await session.data(from: url),
              let status = (response as? HTTPURLResponse)?.statusCode else { return .failed }
        if status == 404 {
            store.remove(storeID)
            return .removed
        }
        guard status == 200, let manifest = CopyManifest.decode(data) else { return .failed }
        var missing = Set(manifest.entries.map(\.body)).filter { !store.hasBody($0, in: storeID) }.makeIterator()
        let complete = await withTaskGroup(of: Bool.self) { group in
            func next() -> Bool {
                guard let hash = missing.next() else { return false }
                group.addTask { await fetchBody(hash, host: host, storeID: storeID, session: session, store: store) }
                return true
            }
            for _ in 0..<parallel where !next() { break }
            var complete = true
            for await fetched in group {
                complete = complete && fetched
                if complete { _ = next() }
            }
            return complete
        }
        guard complete, (try? store.commit(manifest: data, fetched: now, for: storeID)) != nil else { return .failed }
        return .updated
    }

    private static func fetchBody(_ hash: String, host: String, storeID: UUID, session: URLSession, store: CopyStore) async -> Bool {
        guard let url = URL(string: "https://\(host)/__ovenlight/copy/\(hash)"),
              let (data, response) = try? await session.data(from: url),
              (response as? HTTPURLResponse)?.statusCode == 200 else { return false }
        return (try? store.writeBody(data, hash: hash, in: storeID)) != nil
    }
}
