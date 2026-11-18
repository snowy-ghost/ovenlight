import Foundation

/// Brings an app's copy from its computer, over the tailnet, while the app is live: the
/// manifest, then the bodies this iPhone lacks, each checked against its hash, then the
/// manifest swapped in. A copy that can't be completed leaves the one before in place.
enum CopyFetcher {
    enum Outcome: Equatable {
        case updated
        /// The connector keeps no copy for this person (Keep Warm off, or a connector
        /// without it), and said so with 404 `not_found`, or its copy lacks the start page:
        /// the one here was deleted.
        case removed
        case failed
    }

    static let parallel = 4

    /// `start` is the app's start page, as a request target: a copy without it is never
    /// shown, and takes the one here as the 404 does.
    static func refresh(host: String, start: String, storeID: UUID, session: URLSession, store: CopyStore = .shared,
                        now: Date = .now) async -> Outcome {
        store.fetching(storeID, true)
        defer { store.fetched(storeID, now: now) }
        guard let url = URL(string: "https://\(host)/__ovenlight/copy"),
              let (data, response) = try? await session.cappedData(from: url),
              let http = response as? HTTPURLResponse, !Task.isCancelled else { return .failed }
        // Only the connector's own 404 says there's no copy: an answer without its code
        // never deletes anything (protocol.md, Compatibility).
        if http.statusCode == 404, ConnectorError(header: http.value(forHTTPHeaderField: ConnectorError.header), body: data) == .notFound {
            store.remove(storeID)
            return .removed
        }
        guard http.statusCode == 200, let manifest = CopyManifest.decode(data) else { return .failed }
        // Only for the person this iPhone is at its computer, as only theirs would replace it.
        guard manifest.entry(for: start) != nil else {
            guard store.person(of: storeID).map({ $0 == manifest.person }) ?? true else { return .failed }
            store.remove(storeID)
            return .removed
        }
        store.collect(storeID, keeping: manifest, now: now)
        // Each body once, read up to the size its manifest gives it.
        let sizes = Dictionary(manifest.entries.map { ($0.body, $0.size) }, uniquingKeysWith: max)
        let complete = await fetchBodies(sizes.filter { !store.hasBody($0.key, in: storeID) }) { hash, size in
            await fetchBody(hash, size: size, host: host, storeID: storeID, session: session, store: store)
        }
        // Cancelled: the store is going, and nothing may bring its copy back.
        guard complete, !Task.isCancelled, (try? store.commit(manifest: data, fetched: now, for: storeID, now: now)) != nil else { return .failed }
        return .updated
    }

    /// Fetches each of a copy's bodies, `parallel` at a time, and starts no more once one
    /// fails. True when every one was fetched. None is fetched when together they'd leave less
    /// free than a download must. The mailbox's bodies come so too.
    static func fetchBodies(_ bodies: [String: Int], _ fetch: @escaping @Sendable (_ hash: String, _ size: Int) async -> Bool) async -> Bool {
        guard bodies.isEmpty || DownloadPolicy.leavesRoom(expected: Int64(bodies.values.reduce(0, +))) else { return false }
        var missing = bodies.makeIterator()
        return await withTaskGroup(of: Bool.self) { group in
            func next() -> Bool {
                guard let (hash, size) = missing.next() else { return false }
                group.addTask { await fetch(hash, size) }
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
    }

    private static func fetchBody(_ hash: String, size: Int, host: String, storeID: UUID, session: URLSession,
                                  store: CopyStore) async -> Bool {
        guard let url = URL(string: "https://\(host)/__ovenlight/copy/\(hash)"),
              let (data, response) = try? await session.cappedData(from: url, limit: size),
              (response as? HTTPURLResponse)?.statusCode == 200, !Task.isCancelled else { return false }
        return (try? store.writeBody(data, hash: hash, in: storeID)) != nil
    }
}
