import Combine
import CryptoKit
import Network
import os
import SwiftUI
import WebKit
import XCTest
@testable import Ovenlight

private let appHost = "recipes.tailabc123.ts.net"

private func sha(_ data: Data) -> String { SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined() }

/// A temporary copy store, deleted after the test with whom its computers take the phone for, kept beside it.
private func temporaryStore(_ test: XCTestCase) -> CopyStore {
    let folder = FileManager.default.temporaryDirectory.appendingPathComponent("copies-\(UUID().uuidString)", isDirectory: true)
    test.addTeardownBlock { try? FileManager.default.removeItem(at: folder) }
    return CopyStore(root: folder.appendingPathComponent("copies", isDirectory: true))
}

private struct Answer {
    var path: String
    var status = 200
    var headers: [String: String] = [:]
    var body: String
}

/// A manifest as the connector writes it, for `answers`, naming `maxAge` when given.
private func manifest(_ answers: [Answer], made: String = "2026-10-11T14:02:07Z", person: String = "guest:p-sam", maxAge: Any? = nil) throws -> Data {
    let entries: [[String: Any]] = answers.map {
        let body = Data($0.body.utf8)
        return ["path": $0.path, "status": $0.status, "headers": $0.headers, "body": sha(body), "size": body.count]
    }
    let whoami: [String: Any] = ["role": "guest", "user": "Sam", "userId": person, "app": "recipes", "appName": "Recipe Box", "owner": "Riley"]
    var fields: [String: Any] = ["version": 1, "made": made, "whoami": whoami, "entries": entries]
    fields["maxAge"] = maxAge
    return try JSONSerialization.data(withJSONObject: fields)
}

/// Saves a copy of `answers` in `store`, as the fetcher would.
@discardableResult
private func saveCopy(_ answers: [Answer], in store: CopyStore, id: UUID = UUID(), fetched: Date = .now,
                      made: String = "2026-10-11T14:02:07Z", maxAge: Any? = nil) throws -> UUID {
    for answer in answers {
        let body = Data(answer.body.utf8)
        try store.writeBody(body, hash: sha(body), in: id)
    }
    try store.commit(manifest: try manifest(answers, made: made, maxAge: maxAge), fetched: fetched, for: id)
    return id
}

/// Runs `work` with the lock `CopyStore.shared` counts its fetches under held by another thread,
/// as a delete elsewhere can hold it, so a copy opening meanwhile stays in its read. The lock goes
/// when `work` ends, or earlier when `work` calls the `release` it's given. The thread lets go
/// after 10 seconds all the same, which fails the test, so a hold that blocks `work` can't hang it.
@MainActor
func holdingTheStoresLock<T>(_ work: (_ release: () -> Void) async throws -> T) async rethrows -> T {
    let held = DispatchSemaphore(value: 0), letGo = DispatchSemaphore(value: 0), gone = DispatchSemaphore(value: 0)
    let timedOut = OSAllocatedUnfairLock(initialState: false)
    let holder = Thread {
        CopyStore.shared.holdingFetchCount {
            held.signal()
            if letGo.wait(timeout: .now() + 10) == .timedOut { timedOut.withLock { $0 = true } }
        }
        gone.signal()
    }
    // As the main thread, which waits for it.
    holder.qualityOfService = .userInteractive
    holder.start()
    held.wait()
    var holding = true
    func release() {
        guard holding else { return }
        holding = false
        letGo.signal()
        gone.wait()
        XCTAssertFalse(timedOut.withLock { $0 }, "the store's lock went before the test let it go")
    }
    defer { release() }
    return try await work(release)
}

/// Runs `body` on a thread with the 512 KB stack of the threads Swift concurrency runs tasks on.
private func onSmallStack(_ body: @escaping () -> Void) {
    let done = DispatchSemaphore(value: 0)
    let thread = Thread {
        body()
        done.signal()
    }
    thread.stackSize = 512 << 10
    thread.start()
    done.wait()
}

private let recipeBox = [
    Answer(path: "/", headers: ["Content-Type": "text/html; charset=utf-8"],
           body: #"<!doctype html><link rel="stylesheet" href="/style.css"><h1>Recipe Box</h1>"#),
    Answer(path: "/style.css", headers: ["Content-Type": "text/css"], body: "h1 { color: rgb(1, 2, 3) }"),
    Answer(path: "/api/recipes?sort=new", headers: ["Content-Type": "application/json", "Content-Security-Policy": "default-src 'self'"],
           body: #"[{"name":"Soup"}]"#),
    Answer(path: "/old", status: 302, headers: ["Location": "/"], body: ""),
]

final class CopyManifestTests: XCTestCase {
    /// An entry this build can't use costs only itself. A newer format, or more than a copy
    /// may hold, costs the whole manifest.
    func testLeavesOutWhatItCantUse() throws {
        XCTAssertEqual(CopyManifest.decode(try manifest(recipeBox))?.entries.count, recipeBox.count)
        let good = Answer(path: "/", body: "x")
        for (bad, why) in [(Answer(path: "x", body: "y"), "a relative path"), (Answer(path: "//evil.example.com/", body: "y"), "another origin"),
                           (Answer(path: "/missing", status: 404, body: "y"), "an error"), (Answer(path: "/", body: "y"), "a path again")] {
            XCTAssertEqual(CopyManifest.decode(try manifest([good, bad]))?.entries.map(\.path), ["/"], why)
        }
        var json = try XCTUnwrap(JSONSerialization.jsonObject(with: try manifest([good])) as? [String: Any])
        var entry = try XCTUnwrap((json["entries"] as? [[String: Any]])?.first)
        for (key, value) in [("body", "ABCD"), ("size", CopyManifest.maxBody + 1), ("status", "fine")] as [(String, Any)] {
            var bad = entry
            bad[key] = value
            bad["path"] = "/bad"
            json["entries"] = [entry, bad]
            XCTAssertEqual(CopyManifest.decode(try JSONSerialization.data(withJSONObject: json))?.entries.map(\.path), ["/"], key)
        }
        json["version"] = 2
        XCTAssertNil(CopyManifest.decode(try JSONSerialization.data(withJSONObject: json)), "a newer format")
        json["version"] = 1
        entry["size"] = CopyManifest.maxBody
        json["entries"] = (0..<9).map { var e = entry; e["path"] = "/\($0)"; return e }
        XCTAssertNil(CopyManifest.decode(try JSONSerialization.data(withJSONObject: json)), "more than a copy may hold")
    }

    /// More entries than the connector ever writes cost the whole manifest, as more bytes do.
    func testAManifestWithMoreEntriesThanTheConnectorWritesIsRefused() throws {
        let answers = (0..<CopyManifest.maxEntries).map { Answer(path: "/\($0)", body: "\($0)") }
        XCTAssertEqual(CopyManifest.decode(try manifest(answers))?.entries.count, CopyManifest.maxEntries)
        XCTAssertNil(CopyManifest.decode(try manifest(answers + [Answer(path: "/more", body: "more")])))
    }

    /// A 204 has no body to send, and a copy never keeps a 304: an entry naming a body for one is left out.
    func testLeavesOutANoContentEntryWithABody() throws {
        let entries = CopyManifest.decode(try manifest([Answer(path: "/", body: "x"), Answer(path: "/saved", status: 204, body: ""),
                                                        Answer(path: "/full", status: 204, body: "y"), Answer(path: "/same", status: 304, body: "z")]))?.entries
        XCTAssertEqual(entries?.map(\.path), ["/", "/saved"])
    }

    /// A header value with a control character would split the reply it is written into: the
    /// header goes, and the rest of the copy stays. A tab is fine.
    func testDropsAHeaderWhoseValueHoldsAControlCharacter() throws {
        let answer = Answer(path: "/", headers: ["Content-Type": "text/html", "Referrer-Policy": "no-referrer\r\nSet-Cookie: a=b",
                                                 "X-Frame-Options": "DENY\n", "Content-Language": "en\u{7f}", "Location": "/a\tb"], body: "x")
        let headers = try XCTUnwrap(CopyManifest.decode(try manifest([answer]))?.entries.first?.headers)
        XCTAssertEqual(headers, ["Content-Type": "text/html", "Location": "/a\tb"])
    }

    /// A copy's `maxAge` is how long it may show, in seconds: 30 days when absent or null, and
    /// never more. Anything but a whole number above zero that fits 64 bits refuses the manifest.
    func testMaxAgeIsTheCopysLimitUpTo30Days() throws {
        let plain = String(decoding: try manifest(recipeBox), as: UTF8.self)
        func decoded(_ raw: String?) -> CopyManifest? {
            CopyManifest.decode(Data((raw.map { #"{"maxAge":\#($0),"# + plain.dropFirst() } ?? plain).utf8))
        }
        let days30 = 30 * 24 * 60 * 60.0
        for (raw, limit) in [(nil, days30), ("null", days30), ("1", 1), ("604800", 604_800), ("2592000", days30),
                             ("2592001", days30), ("4611686018427387904", days30)] as [(String?, TimeInterval)] {
            XCTAssertEqual(decoded(raw)?.maxAge, limit, raw ?? "absent")
        }
        for raw in ["0", "-1", "1.5", #""604800""#, "true", "18446744073709551616"] {
            XCTAssertNil(decoded(raw), raw)
        }
    }
}

final class CopyStoreTests: XCTestCase {
    func testBodiesMustMatchTheirHash() throws {
        let store = temporaryStore(self)
        let id = UUID()
        XCTAssertThrowsError(try store.writeBody(Data("soup".utf8), hash: sha(Data("stew".utf8)), in: id))
        XCTAssertNoThrow(try store.writeBody(Data("soup".utf8), hash: sha(Data("soup".utf8)), in: id))
        XCTAssertTrue(store.hasBody(sha(Data("soup".utf8)), in: id))
    }

    func testACopyNeedsEveryBodyAndKeepsOnlyItsOwn() throws {
        let store = temporaryStore(self)
        let id = UUID()
        XCTAssertThrowsError(try store.commit(manifest: try manifest(recipeBox), fetched: .now, for: id), "no bodies yet")
        try store.writeBody(Data("left over".utf8), hash: sha(Data("left over".utf8)), in: id)
        try saveCopy(recipeBox, in: store, id: id)
        let copy = try XCTUnwrap(store.copy(for: id))
        XCTAssertEqual(copy.manifest.entries.count, 4)
        XCTAssertEqual(copy.whoami["user"] as? String, "Sam")
        XCTAssertEqual(copy.body(of: copy.manifest.entries[1]).map { String(decoding: $0, as: UTF8.self) }, "h1 { color: rgb(1, 2, 3) }")
        XCTAssertFalse(store.hasBody(sha(Data("left over".utf8)), in: id), "a body no entry names")
    }

    /// A commit leaves the bodies it doesn't name while another fetch is under way, which may
    /// be about to save a copy that names them, and the next commit takes them.
    func testACopyKeepsTheBodiesOfAFetchStillUnderWay() throws {
        let store = temporaryStore(self)
        let id = UUID()
        let other = Data("the other fetch's".utf8)
        store.fetching(id, true)
        store.fetching(id, true)
        try store.writeBody(other, hash: sha(other), in: id)
        try saveCopy(recipeBox, in: store, id: id)
        XCTAssertTrue(store.hasBody(sha(other), in: id), "deleted under the other fetch")
        store.fetching(id, false)
        try saveCopy(recipeBox, in: store, id: id)
        XCTAssertFalse(store.hasBody(sha(other), in: id), "kept once only this fetch was under way")
        store.fetching(id, false)
    }

    func testOldCopiesGo() throws {
        let store = temporaryStore(self)
        let id = try saveCopy(recipeBox, in: store, fetched: Date(timeIntervalSinceNow: -CopyStore.maxAge - 60))
        XCTAssertNil(store.copy(for: id))
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.directory(for: id).path))
    }

    /// A copy fetched while the iPhone's clock ran more than a day ahead isn't young once the
    /// clock is set back, or it would outlive its 30 days by the difference. One just fetched
    /// before the clock stepped back a little stays.
    func testACopyFetchedAheadOfTheClockGoes() throws {
        let store = temporaryStore(self)
        let stepped = try saveCopy(recipeBox, in: store, fetched: Date(timeIntervalSinceNow: 10 * 60))
        XCTAssertNotNil(store.copy(for: stepped))
        let id = try saveCopy(recipeBox, in: store, fetched: Date(timeIntervalSinceNow: 2 * 24 * 60 * 60))
        XCTAssertNil(store.stamp(for: id))
        XCTAssertNil(store.copy(for: id))
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.directory(for: id).path))
    }

    /// A copy shows for its `maxAge` from when it came: a second short of it, and not at it.
    func testACopyShowsForItsMaxAge() throws {
        let store = temporaryStore(self)
        let fetched = Date(timeIntervalSince1970: Date.now.timeIntervalSince1970.rounded(.down))
        let id = try saveCopy(recipeBox, in: store, fetched: fetched, maxAge: 604_800)
        XCTAssertEqual(store.stamp(for: id, now: fetched)?.maxAge, 604_800)
        XCTAssertNotNil(store.copy(for: id, now: fetched + 604_799))
        XCTAssertNotNil(CopyStore(root: store.root).readStamp(for: id, now: fetched + 604_799), "read from disk")
        XCTAssertNil(store.stamp(for: id, now: fetched + 604_800))
        XCTAssertNil(store.copy(for: id, now: fetched + 604_800))
        XCTAssertFalse(store.exists(id), "kept past its limit")
    }

    /// A newer copy brings its own limit, longer or shorter than the one it replaces.
    func testANewerCopyReplacesTheLimit() throws {
        let store = temporaryStore(self)
        let fetched = Date(timeIntervalSince1970: Date.now.timeIntervalSince1970.rounded(.down))
        let id = try saveCopy(recipeBox, in: store, fetched: fetched, maxAge: 86_400)
        try saveCopy(recipeBox, in: store, id: id, fetched: fetched + 60, made: "2026-10-12T14:02:07Z")
        XCTAssertEqual(store.stamp(for: id, now: fetched + 60)?.maxAge, CopyStore.maxAge)
        XCTAssertNotNil(store.copy(for: id, now: fetched + 2 * 86_400), "aged by the limit it replaced")
        try saveCopy(recipeBox, in: store, id: id, fetched: fetched + 120, made: "2026-10-13T14:02:07Z", maxAge: 86_400)
        XCTAssertEqual(CopyStore(root: store.root).readStamp(for: id, now: fetched + 120)?.maxAge, 86_400)
        XCTAssertNil(store.copy(for: id, now: fetched + 120 + 86_400), "kept by the limit it replaced")
    }

    /// While the iPhone is locked, a copy can't be read, so its limit waits for the next read
    /// after the unlock. The sweep of folders by their files' dates stays at 30 days.
    func testALockedCopysLimitAppliesAtTheNextUnlockedRead() throws {
        let store = temporaryStore(self)
        let fetched = Date.now
        let id = try saveCopy(recipeBox, in: store, fetched: fetched, maxAge: 86_400)
        let file = store.directory(for: id).appendingPathComponent("copy.json").path
        try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: file)
        let locked = CopyStore(root: store.root)
        locked.warm(now: fetched + 2 * 86_400)
        XCTAssertTrue(locked.exists(id), "went while it couldn't be read")
        try FileManager.default.setAttributes([.posixPermissions: 0o644], ofItemAtPath: file)
        locked.warm(now: fetched + 2 * 86_400)
        XCTAssertFalse(locked.exists(id), "kept past its limit once read")

        let bodies = UUID()
        let body = Data(recipeBox[0].body.utf8)
        try store.writeBody(body, hash: sha(body), in: bodies)
        store.warm(now: .now + 2 * 86_400)
        XCTAssertTrue(FileManager.default.fileExists(atPath: store.directory(for: bodies).path), "a folder went by a copy's limit")
        store.warm(now: .now + CopyStore.maxAge + 60)
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.directory(for: bodies).path), "kept past 30 days")
    }

    /// The launcher's view of a copy: read once, off the main thread, then kept as copies come
    /// and go. One that can't be read yet, as before the first unlock, is read the next time.
    func testStampFollowsTheCopy() throws {
        let store = temporaryStore(self)
        let id = UUID()
        XCTAssertNil(store.stamp(for: id))
        let fetched = Date(timeIntervalSince1970: 1_791_727_400)
        try saveCopy(recipeBox, in: store, id: id, fetched: fetched)
        XCTAssertEqual(store.stamp(for: id, now: fetched),
                       CopyStore.Stamp(made: Date(timeIntervalSince1970: 1_791_727_327), fetched: fetched, person: "guest:p-sam"))
        let launched = CopyStore(root: store.root)
        XCTAssertNil(launched.stamp(for: id, now: fetched), "nothing read before warm")
        let file = store.directory(for: id).appendingPathComponent("copy.json").path
        try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: file)
        XCTAssertFalse(launched.warm(now: fetched))
        try FileManager.default.setAttributes([.posixPermissions: 0o644], ofItemAtPath: file)
        XCTAssertTrue(launched.warm(now: fetched), "and tiles drawn before it draw again")
        XCTAssertEqual(launched.stamp(for: id, now: fetched)?.fetched, fetched, "read from the copy on disk")
        XCTAssertNil(store.stamp(for: id, now: fetched + CopyStore.maxAge), "too old to show")
        store.remove(id)
        XCTAssertNil(store.stamp(for: id, now: fetched))
    }

    private func deepManifest(nesting depth: Int) -> Data {
        let deep = String(repeating: #"{"a":"#, count: depth - 2) + "1" + String(repeating: "}", count: depth - 2)
        return Data(#"{"version":1,"made":"2026-10-11T14:02:07Z","whoami":{"userId":"guest:p-sam","x":\#(deep)},"entries":[]}"#.utf8)
    }

    /// copy.json holds the manifest one level down, so one as deep as a commit takes opens.
    func testAManifestAsDeepAsTheCapOpens() throws {
        let store = temporaryStore(self)
        let id = try saveCopy(recipeBox, in: store)
        try store.commit(manifest: deepManifest(nesting: Data.maxJSONDepth), fetched: .now, for: id)
        XCTAssertNotNil(store.copy(for: id))
        XCTAssertNotNil(CopyStore(root: store.root).readStamp(for: id))
    }

    /// A copy nested thousands deep, or the few hundred Foundation's own limit lets through,
    /// would run the thread that opens it out of stack: it is refused as it comes, and one on
    /// disk is refused as it opens, tile and all.
    func testADeepKeepWarmCopyIsNoWholeCopy() throws {
        let store = temporaryStore(self)
        for depth in [500, 5_000] {
            let raw = deepManifest(nesting: depth)
            let id = try saveCopy(recipeBox, in: store)
            onSmallStack { XCTAssertNil(try? store.commit(manifest: raw, fetched: .now, for: id), "\(depth) deep") }
            try (Data(#"{"fetched":"\#(ISO8601DateFormatter().string(from: .now))","manifest":"#.utf8) + raw + Data("}".utf8))
                .write(to: store.directory(for: id).appendingPathComponent("copy.json"))
            onSmallStack {
                XCTAssertNil(store.copy(for: id), "\(depth) deep")
                XCTAssertNil(CopyStore(root: store.root).readStamp(for: id), "\(depth) deep")
            }
        }
    }

    /// JSONSerialization reads -1e999 as negative infinity, which its writer refuses with an
    /// exception no `try` catches. A manifest holding a number no double holds, or one JSON
    /// doesn't have, is refused as it comes, keeping the copy before it, and one already on
    /// disk opens as no copy, leaving its bodies.
    func testACopyHoldingANumberNoDoubleHoldsIsRefused() throws {
        let store = temporaryStore(self)
        let body = Data(recipeBox[0].body.utf8)
        for number in ["-1e999", "1e999", "NaN", "-Infinity"] {
            let raw = Data((#"{"version":1,"made":"2026-10-11T14:02:07Z","whoami":{"userId":"guest:p-sam","n":\#(number)},"#
                + #""entries":[{"path":"/","status":200,"headers":{},"body":"\#(sha(body))","size":\#(body.count)}]}"#).utf8)
            let id = try saveCopy([recipeBox[0]], in: store)
            XCTAssertThrowsError(try store.commit(manifest: raw, fetched: .now, for: id), number)
            XCTAssertNotNil(store.copy(for: id), "the copy before it, \(number)")
            try (Data(#"{"fetched":"\#(ISO8601DateFormatter().string(from: .now))","manifest":"#.utf8) + raw + Data("}".utf8))
                .write(to: store.directory(for: id).appendingPathComponent("copy.json"))
            XCTAssertNil(store.copy(for: id), number)
            store.collect(id, now: .now)
            XCTAssertTrue(store.hasBody(sha(body), in: id), number)
        }
    }

    /// Tiles draw from the stamp on the main thread, so it reads none of a copy's entries,
    /// and a copy too old to show goes as warming finds it.
    func testStampReadsOnlyTheDates() throws {
        let store = temporaryStore(self)
        let id = UUID()
        let folder = store.directory(for: id)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try Data(#"{"fetched":"2026-10-11T14:05:00Z","manifest":{"version":1,"made":"2026-10-11T14:02:07.5Z","entries":"unread"}}"#.utf8)
            .write(to: folder.appendingPathComponent("copy.json"))
        let fetched = try XCTUnwrap(AdminAPI.parseDate("2026-10-11T14:05:00Z"))
        store.warm(now: fetched)
        XCTAssertEqual(store.stamp(for: id, now: fetched),
                       CopyStore.Stamp(made: try XCTUnwrap(AdminAPI.parseDate("2026-10-11T14:02:07.5Z")), fetched: fetched, person: nil))
        let later = CopyStore(root: store.root)
        later.warm(now: fetched + CopyStore.maxAge)
        XCTAssertNil(later.stamp(for: id, now: fetched + CopyStore.maxAge), "too old to show")
        XCTAssertFalse(FileManager.default.fileExists(atPath: folder.path), "and deleted")
    }

    /// A copy that ages while Ovenlight stays in memory goes as Ovenlight next comes to the
    /// front, though its stamp was read before.
    func testAnAgedCopyGoesWithoutARelaunch() throws {
        let store = temporaryStore(self)
        let fetched = Date.now
        let id = try saveCopy(recipeBox, in: store, fetched: fetched)
        store.warm(now: fetched + CopyStore.maxAge - 60)
        XCTAssertNotNil(store.stamp(for: id, now: fetched + CopyStore.maxAge - 60), "deleted before it aged")
        store.warm(now: fetched + CopyStore.maxAge)
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.directory(for: id).path), "kept until Ovenlight starts again")
    }

    /// A mailbox copy counts from when it was made, not from when its files were written. One
    /// read aged while a fetch keeps it is known as aged, and goes when that fetch ends.
    func testAnAgedCopyReadDuringAFetchGoesAfterIt() throws {
        let store = temporaryStore(self)
        let id = UUID()
        let now = Date(timeIntervalSince1970: Date.now.timeIntervalSince1970.rounded(.down))
        let made = now - CopyStore.maxAge - 24 * 60 * 60
        for answer in recipeBox {
            let body = Data(answer.body.utf8)
            try store.writeBody(body, hash: sha(body), in: id)
        }
        try store.commit(manifest: try manifest(recipeBox, made: ISO8601DateFormatter().string(from: made)), fetched: made, for: id, direct: false, now: now)
        let later = CopyStore(root: store.root)
        later.fetching(id, true)
        XCTAssertNil(later.readStamp(for: id, now: now), "too old to show")
        XCTAssertTrue(later.hasAged(id, now: now), "known as aged")
        later.fetched(id, now: now)
        XCTAssertFalse(later.exists(id), "kept by its file times")
        XCTAssertFalse(FileManager.default.fileExists(atPath: later.directory(for: id).path), "and its bodies")
    }

    /// A fetch end judges by the clock its fetch took. A copy a later fetch committed meanwhile,
    /// fetched after it, stays, as for a fetch suspended for days.
    func testAFetchEndLeavesACopyALaterFetchCommitted() throws {
        let store = temporaryStore(self)
        let id = UUID()
        let now = Date(timeIntervalSince1970: Date.now.timeIntervalSince1970.rounded(.down))
        let later = now + 2 * 24 * 60 * 60
        store.fetching(id, true)
        store.fetching(id, true)
        _ = try saveCopy(recipeBox, in: store, id: id, fetched: later)
        store.fetched(id, now: later)
        store.fetched(id, now: now)
        XCTAssertNotNil(store.stamp(for: id, now: later), "taken by the earlier fetch's end")
        let body = Data(recipeBox[0].body.utf8)
        XCTAssertTrue(store.hasBody(sha(body), in: id), "and its bodies")
    }

    /// The bodies of a fetch that never made a copy, as when the connection drops midway: no
    /// copy file dates them, so they go once each was written 30 days ago. Never while a fetch
    /// may still write there.
    func testBodiesWithNoCopyGoAfter30Days() throws {
        let store = temporaryStore(self)
        let id = UUID()
        for answer in recipeBox.prefix(2) {
            let body = Data(answer.body.utf8)
            try store.writeBody(body, hash: sha(body), in: id)
        }
        let folder = store.directory(for: id).path
        store.warm(now: .now + CopyStore.maxAge - 60)
        XCTAssertTrue(FileManager.default.fileExists(atPath: folder), "deleted before they aged")
        store.fetching(id, true)
        store.warm(now: .now + CopyStore.maxAge + 60)
        XCTAssertTrue(FileManager.default.fileExists(atPath: folder), "deleted under a fetch")
        store.fetching(id, false)
        store.warm(now: .now + CopyStore.maxAge + 60)
        XCTAssertFalse(FileManager.default.fileExists(atPath: folder), "kept past 30 days")
    }

    /// A store made since launch, as a starter's is before its join adds the app, waits for
    /// the next launch's sweep.
    func testSweepLeavesAStoreMadeSinceLaunch() throws {
        let store = temporaryStore(self)
        let id = UUID()
        let bodies = recipeBox.map { Data($0.body.utf8) }
        try store.writeBody(bodies[0], hash: sha(bodies[0]), in: id)
        store.sweep(keeping: [])
        for body in bodies.dropFirst() { try store.writeBody(body, hash: sha(body), in: id) }
        try store.commit(manifest: try manifest(recipeBox), fetched: .now, for: id)
        store.sweep(keeping: [])
        XCTAssertNotNil(store.copy(for: id))
        CopyStore(root: store.root).sweep(keeping: [])
        XCTAssertNil(store.copy(for: id))
    }

    func testSweepKeepsTheStoresStillInUse() throws {
        let made = temporaryStore(self)
        let kept = try saveCopy(recipeBox, in: made), gone = try saveCopy(recipeBox, in: made)
        // The next launch's: stores made since a launch wait for the next one's sweep.
        let store = CopyStore(root: made.root)
        XCTAssertNotNil(store.readStamp(for: kept))
        XCTAssertNotNil(store.readStamp(for: gone))
        store.sweep(keeping: [kept])
        XCTAssertNotNil(store.stamp(for: kept), "still known, with nothing read again")
        XCTAssertNil(store.stamp(for: gone))
        XCTAssertNotNil(store.copy(for: kept))
        XCTAssertNil(store.copy(for: gone))
        XCTAssertNil(store.person(of: gone), "whom its computer took the phone for outlived the store")
        XCTAssertEqual(store.person(of: kept), "guest:p-sam", "whom its computer took the phone for, read again")
        store.remove(kept)
        XCTAssertNil(store.copy(for: kept))
        XCTAssertEqual(store.person(of: kept), "guest:p-sam", "whom its computer took the phone for went with the copy")
    }

    /// The first copy's create-only write isn't atomic: a phone killed right after it can come
    /// back with an empty record, which is none, not a person no copy is built for.
    func testAnEmptyRecordCountsAsNone() throws {
        let killed = temporaryStore(self)
        let id = try saveCopy(recipeBox, in: killed)
        let record = killed.root.deletingLastPathComponent().appendingPathComponent("people").appendingPathComponent(id.uuidString)
        try Data().write(to: record)
        let store = CopyStore(root: killed.root)
        XCTAssertNil(store.person(of: id))
        XCTAssertNotNil(store.copy(for: id), "the copy opens")
        let later = "2026-10-11T15:00:00Z"
        try store.commit(manifest: try manifest(recipeBox, made: later), fetched: .now, for: id, direct: false)
        XCTAssertEqual(store.copy(for: id)?.manifest.made, AdminAPI.parseDate(later), "a copy for its person is taken")
        XCTAssertNil(store.person(of: id), "the record stays empty until a whoami says")
    }

    /// A move whose person record can't be written, as on a full disk, still closes the old
    /// person's copy: neither it nor a mailbox copy for them opens, and the new person's comes in.
    func testAMoveWhoseRecordCantBeWrittenStillClosesTheCopy() throws {
        let store = temporaryStore(self)
        let id = try saveCopy(recipeBox, in: store)
        let people = store.root.deletingLastPathComponent().appendingPathComponent("people")
        try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: people.path)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: people.path) }
        XCTAssertTrue(store.see("guest:p-annie", for: id))
        XCTAssertEqual(try String(contentsOf: people.appendingPathComponent(id.uuidString), encoding: .utf8), "guest:p-sam", "the record was written")
        XCTAssertNil(store.copy(for: id), "Sam's copy opens")
        XCTAssertThrowsError(try store.commit(manifest: try manifest(recipeBox, made: "2026-10-11T15:00:00Z"), fetched: .now, for: id, direct: false),
                             "a mailbox copy for Sam came in")
        try store.commit(manifest: try manifest(recipeBox, made: "2026-10-11T16:00:00Z", person: "guest:p-annie"), fetched: .now, for: id, direct: false)
        XCTAssertEqual(store.copy(for: id)?.manifest.person, "guest:p-annie", "Annie's mailbox copy was refused")
    }

    /// A copy whose whoami's `userId` is empty names no one, as whoami reads no one: the first
    /// copy into a store leaves it no one's, read again too, so the next copy names its person
    /// and another person's is refused after it. Taken for a person, `""` would spend the
    /// record's create-only write on no one: the next copy couldn't name Sam, and Annie's would
    /// come in over his.
    func testACopyWithAnEmptyUserIdNamesNoOne() throws {
        let store = temporaryStore(self)
        let id = UUID()
        for answer in recipeBox {
            let body = Data(answer.body.utf8)
            try store.writeBody(body, hash: sha(body), in: id)
        }
        try store.commit(manifest: try manifest(recipeBox, person: ""), fetched: .now, for: id)
        XCTAssertNil(store.person(of: id))
        let relaunched = try XCTUnwrap(CopyStore(root: store.root).readStamp(for: id))
        XCTAssertNil(relaunched.person, "read again, the copy is someone's")
        try store.commit(manifest: try manifest(recipeBox, made: "2026-10-11T15:00:00Z"), fetched: .now, for: id)
        XCTAssertEqual(store.person(of: id), "guest:p-sam", "the copy naming no one took the record")
        XCTAssertThrowsError(try store.commit(manifest: try manifest(recipeBox, made: "2026-10-11T16:00:00Z", person: "guest:p-annie"),
                                              fetched: .now, for: id), "Annie's copy came in over Sam's")
    }
}

/// Answers every request from a table, keyed by path, for the fetcher's tests.
final class StubProtocol: URLProtocol {
    /// The tables below are read on URLSession's threads and set on the test's, so each access takes the lock.
    private static let lock = NSLock()
    private static var _answers: [String: (status: Int, headers: [String: String], body: Data)] = [:]
    private static var _seen: [URLRequest] = []
    private static var _delay: TimeInterval = 0
    private static var _dribbled: Set<String> = []
    private static var _onRequest: ((URLRequest) -> Void)?
    private static var _asleep: Set<String> = []
    private static var _held: [String: String] = [:]
    private static var _waiting: [String: StubProtocol] = [:]
    private static var _lost: Set<String> = []

    static var answers: [String: (status: Int, headers: [String: String], body: Data)] {
        get { lock.withLock { _answers } }
        set { lock.withLock { _answers = newValue } }
    }
    /// The requests answered, in order.
    static var seen: [URLRequest] {
        get { lock.withLock { _seen } }
        set { lock.withLock { _seen = newValue } }
    }
    /// How long each answer takes, in seconds.
    static var delay: TimeInterval {
        get { lock.withLock { _delay } }
        set { lock.withLock { _delay = newValue } }
    }
    /// Paths answered a byte every half second, never finishing.
    static var dribbled: Set<String> {
        get { lock.withLock { _dribbled } }
        set { lock.withLock { _dribbled = newValue } }
    }
    /// Runs as each request comes in, before it's answered.
    static var onRequest: ((URLRequest) -> Void)? {
        get { lock.withLock { _onRequest } }
        set { lock.withLock { _onRequest = newValue } }
    }
    /// Hosts that never answer, as a computer asleep.
    static var asleep: Set<String> {
        get { lock.withLock { _asleep } }
        set { lock.withLock { _asleep = newValue } }
    }
    /// Hosts whose next request is answered only once a request reaches the host each names.
    static var held: [String: String] {
        get { lock.withLock { _held } }
        set {
            lock.withLock {
                _held = newValue
                _waiting = [:]
            }
        }
    }
    /// Hosts whose next answer is lost on its way, the request having reached them.
    static var lost: Set<String> {
        get { lock.withLock { _lost } }
        set { lock.withLock { _lost = newValue } }
    }
    private var dribble: Timer?

    static func session() -> URLSession {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [StubProtocol.self]
        return URLSession(configuration: configuration)
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() { dribble?.invalidate() }

    override func startLoading() {
        if Self.delay > 0 { Thread.sleep(forTimeInterval: Self.delay) }
        let url = request.url!
        Self.lock.withLock { Self._seen.append(request) }
        Self.onRequest?(request)
        let host = url.host ?? ""
        let (waits, released) = Self.lock.withLock { (Self._held.removeValue(forKey: host), Self._waiting.removeValue(forKey: host)) }
        released?.answer()
        if let other = waits {
            Self.lock.withLock { Self._waiting[other] = self }
            return
        }
        if Self.asleep.contains(host) { return }
        answer()
    }

    private func answer() {
        let url = request.url!
        if Self.lock.withLock({ Self._lost.remove(url.host ?? "") != nil }) {
            client?.urlProtocol(self, didFailWithError: URLError(.networkConnectionLost))
            return
        }
        let answer = Self.answers[url.path] ?? (404, [:], Data())
        client?.urlProtocol(self, didReceive: HTTPURLResponse(url: url, statusCode: answer.status, httpVersion: "HTTP/1.1",
                                                              headerFields: answer.headers)!, cacheStoragePolicy: .notAllowed)
        if Self.dribbled.contains(url.path) {
            // On this thread's run loop, where the client is told.
            dribble = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in
                guard let self else { return }
                client?.urlProtocol(self, didLoad: Data([0]))
            }
            return
        }
        client?.urlProtocol(self, didLoad: answer.body)
        client?.urlProtocolDidFinishLoading(self)
    }
}

/// Never answers, as a computer still making the copy: a fetch through it stays under way
/// until it's cancelled.
final class SilentProtocol: URLProtocol {
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {}
    override func stopLoading() {}
}

final class CopyFetcherTests: XCTestCase {
    private func serve(_ answers: [Answer], person: String = "guest:p-sam", made: String = "2026-10-11T14:02:07Z", maxAge: Any? = nil) throws {
        StubProtocol.answers = ["/__ovenlight/copy": (200, [:], try manifest(answers, made: made, person: person, maxAge: maxAge))]
        for answer in answers {
            let body = Data(answer.body.utf8)
            StubProtocol.answers["/__ovenlight/copy/" + sha(body)] = (200, [:], body)
        }
    }

    func testBringsTheCopyAndChecksEachBody() async throws {
        let store = temporaryStore(self)
        let id = UUID()
        try serve(recipeBox)
        let fetched = await CopyFetcher.refresh(host: appHost, start: "/", storeID: id, session: StubProtocol.session(), store: store)
        XCTAssertEqual(fetched, .updated)
        XCTAssertEqual(store.copy(for: id)?.manifest.entries.count, recipeBox.count)

        // A body that isn't what its hash names leaves the copy as it was.
        let changed = recipeBox.map { var a = $0; a.body += " (new)"; return a }
        try serve(changed)
        StubProtocol.answers["/__ovenlight/copy/" + sha(Data(changed[1].body.utf8))]?.body = Data("tampered".utf8)
        let tampered = await CopyFetcher.refresh(host: appHost, start: "/", storeID: id, session: StubProtocol.session(), store: store)
        XCTAssertEqual(tampered, .failed)
        let kept = try XCTUnwrap(store.copy(for: id))
        XCTAssertEqual(kept.body(of: kept.manifest.entries[0]).map { String(decoding: $0, as: UTF8.self) }, recipeBox[0].body)
    }

    /// A copy whose `maxAge` can't be read fails, and the copy here stays. One that can brings its limit.
    func testACopyWithABadMaxAgeFailsAndTheCopyHereStays() async throws {
        let store = temporaryStore(self)
        let id = try saveCopy(recipeBox, in: store)
        for bad in [0, -1, 1.5, "604800", true] as [Any] {
            try serve(recipeBox, made: "2026-10-12T14:02:07Z", maxAge: bad)
            let fetched = await CopyFetcher.refresh(host: appHost, start: "/", storeID: id, session: StubProtocol.session(), store: store)
            XCTAssertEqual(fetched, .failed, "\(bad)")
            XCTAssertEqual(store.copy(for: id)?.manifest.made, AdminAPI.parseDate("2026-10-11T14:02:07Z"), "\(bad)")
        }
        try serve(recipeBox, made: "2026-10-12T14:02:07Z", maxAge: 604_800)
        let good = await CopyFetcher.refresh(host: appHost, start: "/", storeID: id, session: StubProtocol.session(), store: store)
        XCTAssertEqual(good, .updated)
        XCTAssertEqual(store.stamp(for: id)?.maxAge, 604_800)
    }

    /// A copy without its start page, `/` or elsewhere, is never shown, and the one here goes, as
    /// the connector's 404 `not_found` takes it, when the copy is for the person this iPhone is at
    /// its computer, as only theirs would replace it. The next copy with the page comes in.
    func testACopyWithoutItsStartPageDeletesTheOneHere() async throws {
        let store = temporaryStore(self)
        for start in ["/", "/style.css"] {
            let id = try saveCopy(recipeBox, in: store)
            func refresh() async -> CopyFetcher.Outcome {
                await CopyFetcher.refresh(host: appHost, start: start, storeID: id, session: StubProtocol.session(), store: store)
            }
            try serve(recipeBox.filter { $0.path != start }, person: "guest:p-annie")
            let another = await refresh()
            XCTAssertEqual(another, .failed, start)
            XCTAssertEqual(store.copy(for: id)?.manifest.entries.count, recipeBox.count, "another person's copy took the one here (\(start))")
            try serve(recipeBox.filter { $0.path != start })
            let startless = await refresh()
            XCTAssertEqual(startless, .removed, start)
            XCTAssertNil(store.copy(for: id), start)
            try serve(recipeBox)
            let back = await refresh()
            XCTAssertEqual(back, .updated, start)
        }
    }

    /// A copy whose missing bodies would leave less free than a download must fails as any failed
    /// fetch does, before asking for a body, and the copy here stays. One without its start page
    /// still deletes the copy here: the room check never keeps a copy that goes.
    func testACopyThatWouldFillTheDiskFailsAndAStartlessOneStillDeletes() async throws {
        let store = temporaryStore(self)
        let id = try saveCopy(recipeBox, in: store)
        let saved = DownloadPolicy.freeBytes
        DownloadPolicy.freeBytes = { DownloadPolicy.freeSpaceFloor }
        defer { DownloadPolicy.freeBytes = saved }
        StubProtocol.seen = []
        try serve(recipeBox.map { var a = $0; a.body += " (new)"; return a })
        let full = await CopyFetcher.refresh(host: appHost, start: "/", storeID: id, session: StubProtocol.session(), store: store)
        XCTAssertEqual(full, .failed)
        XCTAssertEqual(store.copy(for: id)?.manifest.entries.count, recipeBox.count)
        XCTAssertFalse(StubProtocol.seen.contains { $0.url?.path.hasPrefix("/__ovenlight/copy/") == true }, "a body was asked for")
        try serve(recipeBox.filter { $0.path != "/" })
        let startless = await CopyFetcher.refresh(host: appHost, start: "/", storeID: id, session: StubProtocol.session(), store: store)
        XCTAssertEqual(startless, .removed)
        XCTAssertNil(store.copy(for: id))
    }

    /// A fetch that fails leaves at most its own manifest's bodies beside the copy here, for its
    /// retry: those of an earlier failed fetch, of a copy since changed, go, as Mailbox.stage
    /// keeps only its own.
    func testFailedFetchesLeaveOnlyTheLastOnesBodies() async throws {
        let store = temporaryStore(self)
        for committed in [true, false] {
            let id = UUID()
            if committed {
                try serve(recipeBox)
                let first = await CopyFetcher.refresh(host: appHost, start: "/", storeID: id, session: StubProtocol.session(), store: store)
                XCTAssertEqual(first, .updated)
            }
            var tries: [[Answer]] = []
            for n in 1...3 {
                let changed = recipeBox.map { var a = $0; a.body += " (\(n))"; return a }
                try serve(changed)
                // The last body never comes, as over a connection that drops.
                StubProtocol.answers.removeValue(forKey: "/__ovenlight/copy/" + sha(Data(changed[3].body.utf8)))
                let failed = await CopyFetcher.refresh(host: appHost, start: "/", storeID: id, session: StubProtocol.session(), store: store)
                XCTAssertEqual(failed, .failed)
                tries.append(changed)
            }
            for earlier in tries.dropLast() {
                for answer in earlier {
                    XCTAssertFalse(store.hasBody(sha(Data(answer.body.utf8)), in: id), "an earlier failed fetch's body stayed (committed: \(committed))")
                }
            }
            XCTAssertTrue(store.hasBody(sha(Data(tries[2][0].body.utf8)), in: id), "the last fetch's bodies stay for its retry")
            if committed { XCTAssertEqual(store.copy(for: id)?.manifest.entries.count, recipeBox.count, "the copy here stays whole") }
        }
    }

    /// Only the connector's own 404 says there's no copy: any other 404 deletes nothing.
    func testOnlyTheConnectorsNotFoundDeletes() async throws {
        let store = temporaryStore(self)
        let id = try saveCopy(recipeBox, in: store)
        StubProtocol.answers = ["/__ovenlight/copy": (404, [:], Data("Not Found".utf8))]
        let stray = await CopyFetcher.refresh(host: appHost, start: "/", storeID: id, session: StubProtocol.session(), store: store)
        XCTAssertEqual(stray, .failed)
        XCTAssertNotNil(store.copy(for: id))
        StubProtocol.answers["/__ovenlight/copy"] = (404, ["Ovenlight-Error": "not_found"], Data(#"{"error":"none","code":"not_found"}"#.utf8))
        let none = await CopyFetcher.refresh(host: appHost, start: "/", storeID: id, session: StubProtocol.session(), store: store)
        XCTAssertEqual(none, .removed)
        XCTAssertNil(store.copy(for: id))
    }

    /// A copy past its age that a fetch keeps goes whole once the fetch fails, with no warming
    /// after: a run of background fetches that fail never waits for Ovenlight to come to the front.
    func testAnAgedCopyGoesWhenAFailedFetchEnds() async throws {
        let (store, id, newer) = try agedCopyAndNewer()
        try serve(newer)
        StubProtocol.answers.removeValue(forKey: "/__ovenlight/copy/" + sha(Data(newer[3].body.utf8)))
        let failed = await CopyFetcher.refresh(host: appHost, start: "/", storeID: id, session: StubProtocol.session(), store: store)
        XCTAssertEqual(failed, .failed)
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.directory(for: id).path), "kept past its age")
    }

    /// The same for a fetch cut short, as when a background run's time is up. Every body
    /// comes, so only the cancel fails it.
    func testAnAgedCopyGoesWhenACancelledFetchEnds() async throws {
        let (store, id, newer) = try agedCopyAndNewer()
        try serve(newer)
        let held = "/__ovenlight/copy/" + sha(Data(newer[3].body.utf8))
        let asked = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        StubProtocol.onRequest = { if $0.url?.path == held { asked.signal(); _ = release.wait(timeout: .now() + 20) } }
        defer { StubProtocol.onRequest = nil }
        let fetch = Task { await CopyFetcher.refresh(host: appHost, start: "/", storeID: id, session: StubProtocol.session(), store: store) }
        var waited = 0
        while asked.wait(timeout: .now()) == .timedOut, waited < 50 {
            waited += 1
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertLessThan(waited, 50, "the last body never asked for")
        fetch.cancel()
        release.signal()
        let cut = await fetch.value
        XCTAssertEqual(cut, .failed)
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.directory(for: id).path), "kept past its age")
    }

    /// A copy here past its age, in a store not read yet as at a background launch, and a newer
    /// copy to fetch.
    private func agedCopyAndNewer() throws -> (CopyStore, UUID, [Answer]) {
        let store = temporaryStore(self)
        let id = try saveCopy(recipeBox, in: store, fetched: Date(timeIntervalSinceNow: -CopyStore.maxAge - 60))
        return (CopyStore(root: store.root), id, recipeBox.map { var a = $0; a.body += " (new)"; return a })
    }
}

final class CopyResponderTests: XCTestCase {
    private func responder(_ answers: [Answer] = recipeBox) throws -> CopyResponder {
        let store = temporaryStore(self)
        let copy = try XCTUnwrap(store.copy(for: try saveCopy(answers, in: store)))
        return CopyResponder(host: appHost, appName: "Recipe Box", start: "/", copy: copy)
    }

    private func request(_ target: String, _ headers: [String: String] = [:], method: String = "GET") -> HTTPHead {
        HTTPHead(method: method, target: target, version: "HTTP/1.1", headers: ["host": appHost].merging(headers) { $1 })
    }

    func testReadsComeFromTheCopy() throws {
        let r = try responder()
        let page = r.reply(to: request("/api/recipes?sort=new"))
        XCTAssertEqual(page.status, 200)
        XCTAssertEqual(String(decoding: page.body, as: UTF8.self), #"[{"name":"Soup"}]"#)
        XCTAssertEqual(page.header("Content-Security-Policy"), "default-src 'self'")
        XCTAssertEqual(page.header("Cache-Control"), "no-store")
        XCTAssertEqual(page.header("Ovenlight-Copy"), "2026-10-11T14:02:07Z")
        let redirect = r.reply(to: request("/old"))
        XCTAssertEqual(redirect.status, 302)
        XCTAssertEqual(redirect.header("Location"), "/")
        let headOnly = r.reply(to: request("/", method: "HEAD")).encoded(head: true)
        XCTAssertTrue(String(decoding: headOnly, as: UTF8.self).hasSuffix("\r\n\r\n"), "a HEAD gets no body")
        XCTAssertTrue(String(decoding: headOnly, as: UTF8.self).contains("Content-Length: \(recipeBox[0].body.utf8.count)\r\n"))
    }

    func testWritesAndConnectionsAreRefused() throws {
        let r = try responder()
        for method in ["POST", "PUT", "PATCH", "DELETE"] {
            let reply = r.reply(to: request("/api/recipes", method: method))
            XCTAssertEqual(reply.status, 503, method)
            XCTAssertEqual(reply.header("Ovenlight-Error"), "read_only")
        }
        let socket = r.reply(to: request("/ws", ["upgrade": "websocket"]))
        XCTAssertEqual(socket.status, 503)
        XCTAssertEqual(socket.header("Ovenlight-Error"), "unavailable")
        // A script reads why, naming whose computer the copy waits for. A plain form gets no
        // page, so the person stays on theirs.
        let fetched = r.reply(to: request("/api/recipes", ["accept": "application/json"], method: "POST"))
        XCTAssertTrue(String(decoding: fetched.body, as: UTF8.self).contains("Recipe Box, which doesn’t save changes. Make them once Recipe Box is live again."))
        let form = r.reply(to: request("/recipes", ["sec-fetch-mode": "navigate", "sec-fetch-dest": "document", "accept": "text/html"], method: "POST"))
        XCTAssertEqual(form.status, 204)
        XCTAssertEqual(form.header("Ovenlight-Error"), "read_only")
        XCTAssertTrue(form.body.isEmpty)
        XCTAssertFalse(String(decoding: form.encoded(head: false), as: UTF8.self).contains("Content-Length"))
        // A script that asks for HTML, as Turbo and Inertia do, still sees its write fail.
        let turbo = r.reply(to: request("/recipes", ["sec-fetch-mode": "cors", "accept": "text/vnd.turbo-stream.html, text/html"], method: "POST"))
        XCTAssertEqual(turbo.status, 503)
        XCTAssertEqual(turbo.header("Ovenlight-Error"), "read_only")
    }

    /// A 204 or 304 has no body, so one held anyway would read as the next answer on the connection.
    func testANoContentReplySendsNoBody() {
        for status in [204, 304] {
            let sent = String(decoding: HTTPReply(status: status, headers: [], body: Data("next".utf8)).encoded(head: false), as: UTF8.self)
            XCTAssertTrue(sent.hasSuffix("\r\n\r\n"), "\(status)")
            XCTAssertFalse(sent.contains("Content-Length"), "\(status)")
        }
    }

    func testWhoamiSaysItIsACopy() throws {
        let reply = try responder().reply(to: request("/__ovenlight/whoami"))
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: reply.body) as? [String: Any])
        XCTAssertEqual(json["role"] as? String, "guest")
        XCTAssertEqual((json["copy"] as? [String: Any])?["at"] as? String, "2026-10-11T14:02:07Z")
        XCTAssertEqual(try responder().reply(to: request("/__ovenlight/whoami?t=1791727327")).status, 200, "by its path, as the connector answers it")
        XCTAssertEqual(try responder().reply(to: request("/__ovenlight/copy")).status, 404)
    }

    func testWhatIsMissingSaysSo() throws {
        let r = try responder()
        let page = r.reply(to: request("/recipes/42", ["sec-fetch-dest": "document", "accept": "text/html"]))
        XCTAssertEqual(page.status, 404)
        XCTAssertEqual(page.header("Content-Type"), "text/html; charset=utf-8")
        XCTAssertTrue(String(decoding: page.body, as: UTF8.self).contains("Not in the Copy"))
        XCTAssertTrue(String(decoding: page.body, as: UTF8.self).contains("once Recipe Box is live again"))
        XCTAssertTrue(String(decoding: page.body, as: UTF8.self).contains(#"<a href="/">Go to the Start Page</a>"#))
        let api = r.reply(to: request("/api/recipes?sort=old", ["accept": "application/json"]))
        XCTAssertEqual(api.status, 404)
        XCTAssertEqual(api.header("Ovenlight-Error"), "not_in_copy")
    }

    /// Each target is what the connector records for it (Go's RequestURI, whose outputs these
    /// are), so a page the copy holds opens however WebKit sends its address.
    func testTargetsAreWhatTheConnectorRecords() throws {
        XCTAssertEqual(KeepWarm.target("/api/items?filter={%22done%22:false}|x^`"), "/api/items?filter={%22done%22:false}|x^`")
        XCTAssertEqual(KeepWarm.target("/a|b^c"), "/a%7Cb%5Ec")
        XCTAssertEqual(KeepWarm.target("/a|b%2Fc!'()*"), "/a%7Cb/c%21%27%28%29%2A")
        XCTAssertEqual(KeepWarm.target("/plain/path!$&'()*+,;=:@[]"), "/plain/path!$&'()*+,;=:@[]")
        XCTAssertEqual(KeepWarm.target("/a?"), "/a?")
        XCTAssertEqual(KeepWarm.target("/%7Bx%7D"), "/%7Bx%7D")
        XCTAssertEqual(KeepWarm.target("/caf%C3%A9?q=%C3%A9"), "/caf%C3%A9?q=%C3%A9")
        XCTAssertEqual(KeepWarm.target("/x%01|"), "/x%01%7C")
        // Go refuses a signed escape (400), so it's left as sent, matching nothing the connector records.
        XCTAssertEqual(KeepWarm.target("/x%+1|"), "/x%+1|")
        XCTAssertEqual(KeepWarm.target("/x%-1|"), "/x%-1|")
        let held = try responder(recipeBox + [Answer(path: "/a%7Cb", headers: ["Content-Type": "text/html"], body: "<h1>A or B</h1>")])
        XCTAssertEqual(String(decoding: held.reply(to: request("/a|b")).body, as: UTF8.self), "<h1>A or B</h1>")
    }

    func testOnlyTheAppsOwnHost() throws {
        let r = try responder()
        XCTAssertEqual(r.reply(to: request("/", ["host": "RECIPES.tailabc123.ts.net.:443"])).status, 200)
        XCTAssertEqual(r.reply(to: request("/", ["host": "notes.tailabc123.ts.net"])).status, 421)
    }
}

final class HTTPHeadTests: XCTestCase {
    /// The copy's status line carries no reason phrase, so none in the phone's language: a
    /// saved copy may hold any status.
    func testStatusLineIsWireText() {
        func line(_ status: Int) -> String {
            String(decoding: HTTPReply(status: status, headers: [], body: Data()).encoded(head: true), as: UTF8.self)
                .components(separatedBy: "\r\n")[0]
        }
        for status in [200, 204, 299, 304, 404, 421, 503] {
            XCTAssertEqual(line(status), "HTTP/1.1 \(status) ")
        }
    }

    func testParsesARequestHead() throws {
        let head = try XCTUnwrap(HTTPHead.parse(Data("GET /a?b=1 HTTP/1.1\r\nHost: x\r\nAccept: a\r\naccept: b\r\nConnection: keep-alive, close".utf8)))
        XCTAssertEqual(head.target, "/a?b=1")
        XCTAssertEqual(head.headers["accept"], "a, b")
        XCTAssertTrue(head.closes)
        XCTAssertFalse(try XCTUnwrap(HTTPHead.parse(Data("GET / HTTP/1.1\r\nHost: x".utf8))).closes)
        XCTAssertTrue(try XCTUnwrap(HTTPHead.parse(Data("GET / HTTP/1.0".utf8))).closes)
        for bad in ["GET /", "GET http://x/ HTTP/1.1", "GET / HTTP/2", "GET / HTTP/1.1\r\nno colon"] {
            XCTAssertNil(HTTPHead.parse(Data(bad.utf8)), bad)
        }
    }
}

final class CopyCertificateTests: XCTestCase {
    /// A key that stays in memory.
    private func key() throws -> SecKey {
        try XCTUnwrap(SecKeyCreateRandomKey([kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeySizeInBits: 256] as CFDictionary, nil))
    }

    private func trust(_ der: Data, host: String) throws -> Bool {
        let certificate = try XCTUnwrap(SecCertificateCreateWithData(nil, der as CFData))
        var trust: SecTrust?
        XCTAssertEqual(SecTrustCreateWithCertificates(certificate, SecPolicyCreateSSL(true, host as CFString), &trust), errSecSuccess)
        SecTrustSetAnchorCertificates(trust!, [certificate] as CFArray)
        return SecTrustEvaluateWithError(trust!, nil)
    }

    func testACertificateForTheHostOnly() throws {
        let key = try key()
        let point = try XCTUnwrap(SecKeyCopyExternalRepresentation(SecKeyCopyPublicKey(key)!, nil) as Data?)
        let der = try CopyCertificate.certificate(for: appHost, publicKey: point, serial: Data([0x80, 1, 2]), now: .now) {
            try XCTUnwrap(SecKeyCreateSignature(key, .ecdsaSignatureMessageX962SHA256, $0 as CFData, nil) as Data?)
        }
        let certificate = try XCTUnwrap(SecCertificateCreateWithData(nil, der as CFData))
        XCTAssertEqual(SecCertificateCopySubjectSummary(certificate) as String?, appHost)
        XCTAssertTrue(try trust(der, host: appHost), "valid for TLS to its host, signed by its key")
        XCTAssertFalse(try trust(der, host: "notes.tailabc123.ts.net"))
    }

    /// Each identity serves the certificate it comes with, made with a key of its own, and
    /// nothing of either stays in the Keychain: an item there outlives Ovenlight.
    func testTheKeychainServesIt() throws {
        let first = try CopyCertificate.identity(for: appHost)
        let second = try CopyCertificate.identity(for: appHost)
        var certificate: SecCertificate?
        SecIdentityCopyCertificate(second.identity, &certificate)
        XCTAssertEqual(certificate.map { SecCertificateCopyData($0) as Data }, second.certificate, "the identity serves the new certificate")
        XCTAssertNotEqual(first.certificate, second.certificate, "a new one each time")
        func publicKey(_ der: Data) -> Data? {
            SecCertificateCreateWithData(nil, der as CFData).flatMap(SecCertificateCopyKey).flatMap { SecKeyCopyExternalRepresentation($0, nil) as Data? }
        }
        XCTAssertNotEqual(publicKey(first.certificate), publicKey(second.certificate), "with a new key")
        func items(_ kind: CFString) -> [AnyObject] {
            var found: CFTypeRef?
            let query = [kSecClass: kind, kSecMatchLimit: kSecMatchLimitAll, kSecReturnRef: true] as CFDictionary
            return SecItemCopyMatching(query, &found) == errSecSuccess ? found as? [AnyObject] ?? [] : []
        }
        let keys = items(kSecClassKey).compactMap { SecKeyCopyPublicKey($0 as! SecKey).flatMap { SecKeyCopyExternalRepresentation($0, nil) as Data? } }
        let certificates = items(kSecClassCertificate).map { SecCertificateCopyData($0 as! SecCertificate) as Data }
        for made in [first, second] {
            XCTAssertFalse(certificates.contains(made.certificate), "a certificate left in the Keychain")
            XCTAssertFalse(keys.contains(try XCTUnwrap(publicKey(made.certificate))), "a key left in the Keychain")
        }
    }

    /// A new certificate, deleted from the Keychain at once, for a test to add as a leftover.
    private func certificate() throws -> SecCertificate {
        try XCTUnwrap(SecCertificateCreateWithData(nil, try CopyCertificate.identity(for: appHost).certificate as CFData))
    }

    /// Adds `items` to the Keychain until the test ends.
    private func add(_ items: [[CFString: Any]]) {
        for item in items {
            XCTAssertEqual(SecItemAdd(item as CFDictionary, nil), errSecSuccess)
            addTeardownBlock { SecItemDelete(item as CFDictionary) }
        }
    }

    /// A key and certificate left by an open that ended before deleting them go with the next,
    /// and only they: another key stays.
    func testAKeyAndCertificateLeftInTheKeychainGoWithTheNextIdentity() throws {
        let left: [[CFString: Any]] = [[kSecClass: kSecClassKey, kSecValueRef: try key(), kSecAttrLabel: CopyCertificate.label],
                                       [kSecClass: kSecClassCertificate, kSecValueRef: try certificate(), kSecAttrLabel: CopyCertificate.label]]
        let other: [CFString: Any] = [kSecClass: kSecClassKey, kSecValueRef: try key(), kSecAttrLabel: "another"]
        add(left + [other])
        _ = try CopyCertificate.identity(for: appHost)
        for item in left {
            XCTAssertEqual(SecItemCopyMatching(item as CFDictionary, nil), errSecItemNotFound, "\(item[kSecClass]!)")
        }
        XCTAssertEqual(SecItemCopyMatching(other as CFDictionary, nil), errSecSuccess, "another key went")
    }

    /// The launch sweep takes a key and certificate an open left, and those earlier builds left
    /// under a UUID, or under the issuer and host with a tagged key. It leaves another key, and
    /// the push keys.
    func testTheLaunchSweepTakesOnlyALeftoverKeyAndCertificate() throws {
        let host = "swept.tailabc123.ts.net"
        XCTAssertNotNil(PushKeys.key(for: host, owner: false, create: true))
        defer { PushKeys.delete(host: host) }
        let left: [[CFString: Any]] = [
            [kSecClass: kSecClassKey, kSecValueRef: try key(), kSecAttrLabel: CopyCertificate.label],
            [kSecClass: kSecClassCertificate, kSecValueRef: try certificate(), kSecAttrLabel: CopyCertificate.label],
            [kSecClass: kSecClassKey, kSecValueRef: try key(), kSecAttrLabel: UUID().uuidString],
            [kSecClass: kSecClassCertificate, kSecValueRef: try certificate(), kSecAttrLabel: UUID().uuidString],
            [kSecClass: kSecClassKey, kSecValueRef: try key(), kSecAttrApplicationTag: Data("com.snowyghost.ovenlight.keep-warm".utf8)],
            [kSecClass: kSecClassCertificate, kSecValueRef: try certificate(), kSecAttrLabel: "Ovenlight Keep Warm \(appHost)"],
        ]
        let other: [CFString: Any] = [kSecClass: kSecClassKey, kSecValueRef: try key(), kSecAttrLabel: "another"]
        add(left + [other])
        CopyCertificate.sweepLeftovers()
        for (n, item) in left.enumerated() {
            XCTAssertEqual(SecItemCopyMatching(item as CFDictionary, nil), errSecItemNotFound, "leftover \(n)")
        }
        XCTAssertEqual(SecItemCopyMatching(other as CFDictionary, nil), errSecSuccess, "another key went")
        XCTAssertTrue(try XCTUnwrap(PushKeys.all()).contains { $0.account == PushKeys.account(host) }, "a push key swept")
    }

    /// Made for one host at the same moment, as two opens can, each identity comes with the
    /// certificate it serves.
    func testEachIdentityWithTheCertificateItServes() throws {
        let made = OSAllocatedUnfairLock(initialState: [(identity: SecIdentity, certificate: Data)]())
        DispatchQueue.concurrentPerform(iterations: 12) { _ in
            if let identity = try? CopyCertificate.identity(for: appHost) { made.withLock { $0.append(identity) } }
        }
        XCTAssertFalse(made.withLock { $0 }.isEmpty)
        for (identity, certificate) in made.withLock({ $0 }) {
            var held: SecCertificate?
            SecIdentityCopyCertificate(identity, &held)
            XCTAssertEqual(held.map { SecCertificateCopyData($0) as Data }, certificate)
        }
    }

    /// An app gone, its copy's rule list goes: WebKit keeps it on disk, and it names the
    /// app's host. So does a list an earlier version compiled under a name no longer used.
    @MainActor
    func testTheRuleListsOfAppsGoneAreSwept() async throws {
        let gone = "gone.tailabc123.ts.net"
        for host in [appHost, gone] { _ = await CopyContentRules.list(for: host) }
        _ = await (CopyContentRules.leaving.value, CopyContentRules.dropped.value)
        let installed = await ContentRules.install(in: WKWebView())
        XCTAssertTrue(installed)
        _ = try await WKContentRuleListStore.default().compileContentRuleList(forIdentifier: "local-addresses",
                                                                             encodedContentRuleList: ContentRules.json())
        await CopyContentRules.sweep(keeping: [appHost.uppercased()])
        let left = Set(await WKContentRuleListStore.default().availableIdentifiers() ?? [])
        XCTAssertTrue(left.isSuperset(of: ["copy \(appHost)", "copy leaving", "copy dropped", "content-rules"]), "\(left)")
        XCTAssertFalse(left.contains("copy \(gone)"))
        XCTAssertFalse(left.contains("local-addresses"), "an earlier version's list")
    }

    /// While a copy shows, only the app's own address loads.
    func testCopyContentRulesLetOnlyTheAppsAddressThrough() throws {
        let rules = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(CopyContentRules.json(host: appHost).utf8)) as? [[String: [String: String]]])
        func blocked(_ url: String) throws -> Bool {
            var blocked = false
            for rule in rules {
                let pattern = try NSRegularExpression(pattern: try XCTUnwrap(rule["trigger"]?["url-filter"]), options: .caseInsensitive)
                guard pattern.firstMatch(in: url, range: NSRange(url.startIndex..., in: url)) != nil else { continue }
                blocked = rule["action"]?["type"] == "block"
            }
            return blocked
        }
        XCTAssertFalse(try blocked("https://\(appHost)/api/recipes"))
        XCTAssertFalse(try blocked("https://\(appHost.uppercased()):443/"))
        XCTAssertFalse(try blocked("blob:https://\(appHost)/1f2e"))
        XCTAssertTrue(try blocked("https://\(appHost):8443/api"), "another port")
        XCTAssertTrue(try blocked("wss://\(appHost)/socket"), "a socket goes nowhere")
        XCTAssertTrue(try blocked("https://api.tailabc123.ts.net/items"), "another tailnet name")
        XCTAssertTrue(try blocked("https://\(appHost).evil.example/"), "a name that only starts like the app's")
        XCTAssertTrue(try blocked("https://project.supabase.co/rest/v1/items"), "the internet")
        XCTAssertTrue(try blocked("http://\(appHost)/"))
    }
}

final class KeepWarmTrustTests: XCTestCase {
    /// Live again, the app picks up where the person moved on to in the copy only when the
    /// copy held that page, else where the copy took over.
    func testThePageAfterTheCopy() {
        let replaced = URL(string: "https://\(appHost)/recipes/7")!, landing = URL(string: "https://\(appHost)/")!
        let list = URL(string: "https://\(appHost)/list")!, logout = URL(string: "https://\(appHost)/logout")!
        func after(_ replaced: URL?, current: URL) -> URL? {
            WebCoordinator.pageAfterCopy(replaced: replaced, landing: landing, current: current) { $0 != logout }
        }
        XCTAssertEqual(after(replaced, current: list), list, "moved on to a page the copy held")
        XCTAssertEqual(after(replaced, current: logout), replaced, "a page the copy didn't hold")
        XCTAssertEqual(after(replaced, current: landing), replaced, "didn't move on")
        XCTAssertEqual(after(nil, current: logout), landing, "opened with nothing to replace")
    }

    func testOnlyTheCopyServersCertificateForTheAppsHost() throws {
        let ours = try CopyCertificate.identity(for: appHost).certificate
        let other = try CopyCertificate.identity(for: "notes.tailabc123.ts.net").certificate
        var trust: SecTrust?
        SecTrustCreateWithCertificates(SecCertificateCreateWithData(nil, ours as CFData)!, SecPolicyCreateSSL(true, appHost as CFString), &trust)
        XCTAssertTrue(KeepWarmTrust.accepts(trust!, host: "Recipes.tailabc123.ts.net.", port: 443, appHost: appHost, certificate: ours))
        XCTAssertFalse(KeepWarmTrust.accepts(trust!, host: appHost, port: 8443, appHost: appHost, certificate: ours))
        XCTAssertFalse(KeepWarmTrust.accepts(trust!, host: "notes.tailabc123.ts.net", port: 443, appHost: appHost, certificate: ours))
        XCTAssertFalse(KeepWarmTrust.accepts(trust!, host: appHost, port: 443, appHost: appHost, certificate: other))
    }

    func testOnlyAppsWithAConnectorOnTsNet() {
        var app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!)
        app.discovered = true
        XCTAssertTrue(KeepWarm.isAvailable(for: app))
        app.discovered = false
        XCTAssertFalse(KeepWarm.isAvailable(for: app), "added by address: no connector to copy from")
        app = WebApp(name: "Elsewhere", startURL: URL(string: "https://recipes.example.com/")!)
        app.discovered = true
        XCTAssertFalse(KeepWarm.isAvailable(for: app))
    }

    /// A copy from yesterday says so with its time, as it reads in a sentence; an older one gives
    /// its day, and the handle's short tag keeps to the day.
    func testACopyFromYesterdayNamesTheDay() throws {
        let now = Date(timeIntervalSince1970: 1_791_727_327)
        let yesterday = try XCTUnwrap(Calendar.current.date(byAdding: .day, value: -1, to: now))
        XCTAssertEqual(ConnectionCopy.copyTime(yesterday, now: now), "yesterday, " + yesterday.formatted(date: .omitted, time: .shortened))
        XCTAssertFalse(ConnectionCopy.copyTag(yesterday, now: now).contains("yesterday"))
        XCTAssertFalse(ConnectionCopy.copyTime(now.addingTimeInterval(-2 * 86_400), now: now).contains("yesterday"))
    }

    func testASavedCopyOfYourOwnAppSaysHowToStopKeepingOne() {
        let now = Date(timeIntervalSince1970: 1_791_727_327)
        let stop = "\n\nTo stop keeping a copy, run ovenlight publish --slug recipe-box --keep-warm off on your computer."
        for (offline, appDown) in [(false, false), (true, false), (false, true)] {
            let own = ConnectionCopy.copyDetail(app: "Recipe Box", owner: nil, made: now, now: now, offline: offline, appDown: appDown,
                                                ownSlug: "recipe-box")
            XCTAssertEqual(own, ConnectionCopy.copyDetail(app: "Recipe Box", owner: nil, made: now, now: now, offline: offline,
                                                          appDown: appDown) + stop)
        }
    }

    func testTheLabelSaysWhen() {
        let now = Date(timeIntervalSince1970: 1_791_727_327)
        XCTAssertEqual(ConnectionCopy.copyFrom(now.addingTimeInterval(-60), now: now),
                       "Saved copy from " + now.addingTimeInterval(-60).formatted(date: .omitted, time: .shortened))
        XCTAssertFalse(ConnectionCopy.copyFrom(now.addingTimeInterval(-3 * 86_400), now: now).contains(":"), "an older copy gives its day")
        XCTAssertEqual(ConnectionCopy.copyDetail(app: "Recipe Box", owner: "Riley", made: now, now: now),
                       "Riley’s computer can’t be reached, so you’re seeing a saved copy of Recipe Box from \(now.formatted(date: .omitted, time: .shortened)). You can look around, but changes made here aren’t saved. Make them once it’s back.")
        XCTAssertTrue(ConnectionCopy.copyDetail(app: "Recipe Box", owner: nil, made: now, now: now).hasPrefix("Your computer"))
        XCTAssertTrue(ConnectionCopy.copyDetail(app: "Recipe Box", owner: "Riley", made: now, now: now, offline: true)
            .hasPrefix("This iPhone is offline"), "an offline iPhone doesn't blame the computer")
        XCTAssertTrue(ConnectionCopy.copyDetail(app: "Recipe Box", owner: "Riley", made: now, now: now, appDown: true)
            .hasPrefix("Recipe Box isn’t responding on Riley’s computer"), "a computer that answers isn't blamed either")
        XCTAssertEqual(CopyLabel(made: now, owner: "Riley", looking: true, notSaved: false, downApp: "Recipe Box", now: now).text,
                       "Trying Recipe Box again…")
        // The chrome says it in full, and its handle in short.
        let copy = CopyLabel(made: now, owner: "Riley", looking: false, notSaved: false, now: now)
        XCTAssertEqual(copy.text, ConnectionCopy.copyFrom(now, now: now))
        XCTAssertTrue(copy.tag.hasPrefix("Saved "))
        XCTAssertEqual(CopyLabel(made: now, owner: "Riley", looking: true, notSaved: false, now: now).text, "Looking for Riley’s computer…")
        XCTAssertEqual(CopyLabel(made: now, owner: nil, looking: false, notSaved: true, now: now).tag, ConnectionCopy.notSavedTag)
        // Offering to go live comes after Looking and Not saved, which answers what the person
        // just did, and before the copy's time.
        let goes = CopyLabel(made: now, owner: nil, looking: false, notSaved: false, canGoLive: "Recipe Box", now: now)
        XCTAssertEqual([goes.text, goes.tag, goes.hint], [ConnectionCopy.canGoLive("Recipe Box"), ConnectionCopy.canGoLiveTag, ConnectionCopy.aboutGoLive])
        XCTAssertTrue(goes.goesLive)
        let refused = CopyLabel(made: now, owner: nil, looking: false, notSaved: true, canGoLive: "Recipe Box", now: now)
        XCTAssertEqual(refused.tag, ConnectionCopy.notSavedTag, "a change turned down said nothing under the offer")
        XCTAssertEqual(refused.hint, ConnectionCopy.aboutGoLive, "Not saved over the offer said what the copy's own alert does")
        XCTAssertTrue(refused.goesLive)
        XCTAssertEqual(CopyLabel(made: now, owner: nil, looking: true, notSaved: false, canGoLive: "Recipe Box", now: now).tag, ConnectionCopy.lookingTag)
        let lastYear = now.addingTimeInterval(-400 * 86_400)
        XCTAssertEqual(ConnectionCopy.copyTag(lastYear, now: now), "Saved " + lastYear.formatted(.dateTime.month(.abbreviated).day()),
                       "the handle gives an older copy's day without its year")
    }

    /// As the app goes live again, Live again takes the label's spot, and only while no copy's
    /// label or Can't reach is there. It's plain text, where they're buttons.
    func testLiveAgainShowsInTheLabelsSpot() {
        let copy = CopyLabel(made: .now, owner: nil, looking: false, notSaved: false)
        let calls = CopyLabel(cantReach: nil, looking: false)
        XCTAssertEqual(CopyLabel.shown(copy: nil, calls: nil, liveAgain: true), .liveAgain)
        XCTAssertEqual(CopyLabel.liveAgain.text, "Live again")
        XCTAssertEqual(CopyLabel.liveAgain.tag, "Live again")
        XCTAssertNil(CopyLabel.shown(copy: nil, calls: nil, liveAgain: false))
        XCTAssertEqual(CopyLabel.shown(copy: copy, calls: nil, liveAgain: true), copy)
        XCTAssertEqual(CopyLabel.shown(copy: nil, calls: calls, liveAgain: true), calls)
        XCTAssertFalse(CopyLabel.liveAgain.isButton)
        XCTAssertTrue(copy.isButton)
        XCTAssertTrue(calls.isButton)
    }

    /// The handle's tag keeps to the strip the docs leave it, at any text size.
    @MainActor
    func testTheTagKeepsToTheHandlesStrip() {
        let cantReach = CopyLabel(cantReach: nil, looking: false)
        for (tag, symbol) in ["Saved 12:59 PM", "Saved Sep 30", ConnectionCopy.lookingTag, ConnectionCopy.notSavedTag].map({ ($0, CopyLabel.copySymbol) })
                + [(cantReach.tag, cantReach.symbol), (CopyLabel.liveAgain.tag, CopyLabel.liveAgain.symbol),
                   (ConnectionCopy.canGoLiveTag, CopyLabel.goLiveSymbol)] {
            let view = CopyTag(tag: tag, symbol: symbol).environment(\.dynamicTypeSize, .accessibility5)
            let size = UIHostingController(rootView: view).sizeThatFits(in: CGSize(width: 1000, height: 1000))
            XCTAssertLessThanOrEqual(size.width, 120, tag)
            XCTAssertLessThanOrEqual(size.height, 20, tag)
        }
    }
}

/// A SOCKS5 server standing in for TailscaleKit's: it checks its credential and notes each
/// CONNECT. It refuses them, as a node does when the computer is away, or with `accepts`
/// lets them through and counts the bytes each brings.
final class FakeNodeProxy: @unchecked Sendable {
    let username = "tsnet", password = "node-secret"
    private let queue = DispatchQueue(label: "fake-node-proxy")
    private let lock = NSLock()
    private var listener: NWListener?
    private var _connects: [String] = []
    private var _received: [String: Int] = [:]
    private var _accepts = false
    private var _echoes = false
    var connects: [String] { lock.withLock { _connects } }
    var received: [String: Int] { lock.withLock { _received } }
    var accepts: Bool {
        get { lock.withLock { _accepts } }
        set { lock.withLock { _accepts = newValue } }
    }
    /// It sends back what it gets, as a computer answers, rather than nothing.
    var echoes: Bool {
        get { lock.withLock { _echoes } }
        set { lock.withLock { _echoes = newValue } }
    }
    private(set) var port: UInt16 = 0

    func start() async throws {
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        let listener = try NWListener(using: parameters)
        listener.newConnectionHandler = { [weak self] connection in Task { await self?.serve(connection) } }
        try await listener.start(on: queue) {}
        self.listener = listener
        port = listener.port!.rawValue
    }

    func stop() { listener?.cancel() }

    private func serve(_ connection: NWConnection) async {
        defer { connection.cancel() }
        do {
            try await connection.start(on: queue, timeout: 5)
            let greeting = try await connection.receive(exactly: 2)
            _ = try await connection.receive(exactly: Int(greeting[1]))
            try await connection.send(Data([5, 2]))
            let head = try await connection.receive(exactly: 2)
            let user = try await connection.receive(exactly: Int(head[1]))
            let length = try await connection.receive(exactly: 1)
            let pass = try await connection.receive(exactly: Int(length[0]))
            guard String(decoding: user, as: UTF8.self) == username, String(decoding: pass, as: UTF8.self) == password else {
                return try await connection.send(Data([1, 1]))
            }
            try await connection.send(Data([1, 0]))
            _ = try await connection.receive(exactly: 3)
            let target = try await SOCKS5.readTarget(from: connection)
            let name = "\(target.host):\(target.port)"
            lock.withLock { _connects.append(name) }
            guard accepts else { return try await connection.send(SOCKS5.reply(.hostUnreachable)) }
            try await connection.send(SOCKS5.reply(.succeeded))
            var count = 0
            while let data = try? await connection.receive(atMost: 64 * 1024) {
                count += data.count
                if echoes { try await connection.send(data) }
            }
            lock.withLock { _received[name] = count }
        } catch {}
    }
}

/// Loads pages in a web view routed through a front proxy, trusting a copy server as an
/// app's coordinator does. The view is in a window of its own, as an app's page is:
/// WebKit holds back a web view that isn't.
@MainActor
private final class Browser: NSObject, WKNavigationDelegate {
    let webView: WKWebView
    var certificate: Data?
    /// Trusted as its coordinator trusts it, in place of `certificate`.
    var session: KeepWarmSession?
    private let window: UIWindow
    private var finished: CheckedContinuation<Error?, Never>?

    struct TimedOut: Error {}

    init(proxy: ProxyConfiguration?) {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        configuration.websiteDataStore.proxyConfigurations = proxy.map { [$0] } ?? []
        webView = WKWebView(frame: CGRect(x: 0, y: 0, width: 390, height: 844), configuration: configuration)
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        window = scene.map { UIWindow(windowScene: $0) } ?? UIWindow(frame: webView.frame)
        let controller = UIViewController()
        controller.view.addSubview(webView)
        window.rootViewController = controller
        window.isHidden = false
        super.init()
        webView.navigationDelegate = self
    }

    func close() {
        window.isHidden = true
        webView.removeFromSuperview()
    }

    /// Loads `url`: nil once it finished, else what failed, or TimedOut.
    func load(_ url: String, within seconds: Double = 20) async -> Error? {
        await withCheckedContinuation { continuation in
            finished = continuation
            webView.load(URLRequest(url: URL(string: url)!))
            Task { @MainActor [weak self] in
                try? await Task.sleep(for: .seconds(seconds))
                self?.end(TimedOut())
            }
        }
    }

    /// Replaces the page with an empty one at its own address, as an app's coordinator does
    /// before its copy hands over to the live app.
    func clear() async -> Error? {
        await withCheckedContinuation { continuation in
            finished = continuation
            let page = webView.url!
            webView.loadSimulatedRequest(URLRequest(url: page), response: WebCoordinator.emptyPage(at: page), responseData: WebCoordinator.emptyPageData)
        }
    }

    func run(_ script: String) async throws -> String {
        try await webView.callAsyncJavaScript(script, contentWorld: .page) as? String ?? ""
    }

    private func end(_ error: Error?) {
        finished?.resume(returning: error)
        finished = nil
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) { end(nil) }
    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) { end(error) }
    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) { end(error) }

    func webView(_ webView: WKWebView, didReceive challenge: URLAuthenticationChallenge,
                 completionHandler: @escaping @MainActor (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        if let credential = session?.credential(for: challenge)
            ?? certificate.flatMap({ KeepWarmTrust.credential(for: challenge, appHost: appHost, certificate: $0) }) {
            completionHandler(.useCredential, credential)
        } else {
            completionHandler(.performDefaultHandling, nil)
        }
    }
}

/// The front proxy and copy server with a real web view, as an app shows its copy.
@MainActor
final class KeepWarmWebTests: XCTestCase {
    private var front: FrontProxy!
    private var node: FakeNodeProxy!
    private var server: CopyServer?
    private var browsers: [Browser] = []
    /// The data store of the view the copy shows in, by its app's ID.
    private let ownView = UUID()

    private func makeBrowser(for view: UUID? = nil) throws -> Browser {
        let browser = Browser(proxy: try XCTUnwrap(front.configuration(for: view ?? ownView)))
        browsers.append(browser)
        return browser
    }

    override func setUp() async throws {
        front = FrontProxy()
        let started = await front.ensureRunning()
        XCTAssertTrue(started)
        node = FakeNodeProxy()
        try await node.start()
        front.setUpstream(.init(host: "127.0.0.1", port: node.port, username: node.username, password: node.password))
    }

    override func tearDown() async throws {
        browsers.forEach { $0.close() }
        server?.stop()
        front.stop()
        node.stop()
    }

    private func showCopy(_ answers: [Answer] = recipeBox, refused: @escaping @Sendable () -> Void = {}) async throws -> CopyServer {
        let store = temporaryStore(self)
        let copy = try XCTUnwrap(store.copy(for: try saveCopy(answers, in: store)))
        let server = try await CopyServer.start(host: appHost, appName: "Recipe Box", start: "/", copy: copy, refused: refused)
        self.server = server
        front.route(appHost, for: ownView, to: server)
        return server
    }

    func testTheCopyOpensAtTheAppsOwnAddress() async throws {
        let server = try await showCopy()
        let browser = try makeBrowser()
        browser.certificate = server.certificate
        let error = await browser.load("https://\(appHost)/")
        XCTAssertNil(error)
        let result = try await browser.run("""
            const recipes = await (await fetch('/api/recipes?sort=new')).text();
            const save = await fetch('/api/recipes', { method: 'POST', body: '{}' });
            const whoami = await (await fetch('/__ovenlight/whoami')).json();
            localStorage.setItem('kept', 'yes');
            return JSON.stringify({ origin: location.origin, secure: isSecureContext, uuid: typeof crypto.randomUUID,
                color: getComputedStyle(document.querySelector('h1')).color, recipes, save: save.status,
                saveCode: save.headers.get('Ovenlight-Error'), copyAt: whoami.copy.at, kept: localStorage.getItem('kept') });
            """)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(result.utf8)) as? [String: Any])
        XCTAssertEqual(json["origin"] as? String, "https://\(appHost)")
        XCTAssertEqual(json["secure"] as? Bool, true)
        XCTAssertEqual(json["uuid"] as? String, "function")
        XCTAssertEqual(json["color"] as? String, "rgb(1, 2, 3)", "the stylesheet came from the copy")
        XCTAssertEqual(json["recipes"] as? String, #"[{"name":"Soup"}]"#)
        XCTAssertEqual(json["save"] as? Int, 503)
        XCTAssertEqual(json["saveCode"] as? String, "read_only")
        XCTAssertEqual(json["copyAt"] as? String, "2026-10-11T14:02:07Z")
        XCTAssertEqual(json["kept"] as? String, "yes")
        XCTAssertTrue(node.connects.isEmpty, "nothing went to the node: \(node.connects)")
    }

    /// A form's change leaves the page as it was, with what was typed, and nothing in history
    /// to send again, and the copy says it turned one down.
    func testAFormsChangeStaysOnItsPage() async throws {
        let refusals = OSAllocatedUnfairLock(initialState: 0)
        let server = try await showCopy(refused: { refusals.withLock { $0 += 1 } })
        let browser = try makeBrowser()
        browser.certificate = server.certificate
        let error = await browser.load("https://\(appHost)/")
        XCTAssertNil(error)
        _ = try await browser.run("""
            document.body.insertAdjacentHTML('beforeend', '<form method="post" action="/recipes"><input name="name" value="Stew"></form>');
            window.stayed = 'yes';
            document.querySelector('form').submit();
            return '';
            """)
        for _ in 0..<60 where refusals.withLock({ $0 }) == 0 { try await Task.sleep(for: .milliseconds(50)) }
        try await Task.sleep(for: .milliseconds(500))
        let page = try await browser.run("return JSON.stringify({ stayed: window.stayed ?? null, name: document.querySelector('input').value, path: location.pathname })")
        XCTAssertEqual(refusals.withLock { $0 }, 1)
        XCTAssertEqual(page, #"{"stayed":"yes","name":"Stew","path":"/"}"#)
        XCTAssertTrue(browser.webView.backForwardList.backList.isEmpty, "nothing waits in history")
    }

    /// A large write, as a photo's upload, gets the copy's answer every time: the page reads
    /// read_only, and never a dropped connection it could take for the network and send
    /// again once live.
    func testARefusedWriteOverTheLimitGetsItsAnswer() async throws {
        let server = try await showCopy()
        let browser = try makeBrowser()
        browser.certificate = server.certificate
        let error = await browser.load("https://\(appHost)/")
        XCTAssertNil(error)
        let answers = try await browser.run("""
            const answers = [];
            for (let i = 0; i < 20; i++) {
                try {
                    const answer = await fetch('/api/photos', { method: 'POST', body: new Blob([new Uint8Array(5e6)]) });
                    answers.push(answer.headers.get('Ovenlight-Error'));
                } catch (error) {
                    answers.push(String(error));
                }
            }
            return answers.join(', ');
            """)
        XCTAssertEqual(answers, Array(repeating: "read_only", count: 20).joined(separator: ", "))
    }

    /// Without the trust the coordinator gives it, the copy server's certificate is refused.
    func testTheCopyIsRefusedWithoutItsTrust() async throws {
        _ = try await showCopy()
        let browser = try makeBrowser()
        let started = Date.now
        let error = await browser.load("https://\(appHost)/")
        print("keep-warm: untrusted copy failed after \(Date.now.timeIntervalSince(started))s: \(String(describing: error))")
        XCTAssertEqual((error as NSError?)?.code, NSURLErrorServerCertificateUntrusted)
    }

    /// Back to the computer: the app's next load goes through the node, not the copy.
    func testLeavingTheCopyClosesItsConnections() async throws {
        let server = try await showCopy()
        let browser = try makeBrowser()
        browser.certificate = server.certificate
        let first = await browser.load("https://\(appHost)/")
        XCTAssertNil(first)
        front.route(appHost, for: ownView, to: nil)
        let started = Date.now
        let live = await browser.load("https://\(appHost)/")
        print("keep-warm: live load failed after \(Date.now.timeIntervalSince(started))s: \(String(describing: live))")
        XCTAssertNotNil(live, "the node refuses, as when the computer is away")
        // To the node, not the copy's connection: WebKit may try a refused connection again.
        XCTAssertFalse(node.connects.isEmpty)
        XCTAssertEqual(Set(node.connects), ["\(appHost):443"])
    }

    /// While the copy shows, another app's view reaches the app's host live, as a page that
    /// loads a widget or calls an API from it does: only the copy's own view goes to its copy
    /// server. The copy's view still gets its copy.
    func testAnotherAppsViewReachesTheHostLiveWhileItsCopyShows() async throws {
        let server = try await showCopy()
        let other = try makeBrowser(for: UUID())
        let live = await other.load("https://\(appHost)/")
        XCTAssertNotEqual((live as NSError?)?.code, NSURLErrorServerCertificateUntrusted, "it met the copy server")
        XCTAssertNotNil(live, "the node refuses, as when the computer is away")
        XCTAssertEqual(Set(node.connects), ["\(appHost):443"], "it didn't reach the node")
        let own = try makeBrowser()
        own.certificate = server.certificate
        let copy = await own.load("https://\(appHost)/")
        XCTAssertNil(copy, "the copy's view lost its copy")
    }

    /// Going live, the copy's page goes before its address does. A page that keeps trying a
    /// save again lands it on the computer once the address goes back under it. Replaced by
    /// an empty page first, it sends its tries only to the copy, and nothing comes after.
    func testTheCopysPageGoesBeforeItsAddress() async throws {
        let refusals = OSAllocatedUnfairLock(initialState: 0)
        let server = try await showCopy(refused: { refusals.withLock { $0 += 1 } })
        node.accepts = true
        let browser = try makeBrowser()
        browser.certificate = server.certificate
        func openRetrying() async throws {
            let error = await browser.load("https://\(appHost)/")
            XCTAssertNil(error)
            let before = refusals.withLock { $0 }
            _ = try await browser.run("setInterval(() => fetch('/api/recipes', { method: 'POST', body: '{}' }).catch(() => {}), 50); return ''")
            for _ in 0..<60 where refusals.withLock({ $0 }) == before { try await Task.sleep(for: .milliseconds(50)) }
            XCTAssertGreaterThan(refusals.withLock { $0 }, before, "the page tries its save again and again")
        }

        try await openRetrying()
        front.route(appHost, for: ownView, to: nil)
        for _ in 0..<40 where node.connects.isEmpty { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertFalse(node.connects.isEmpty, "the page left in place reaches the computer")

        front.route(appHost, for: ownView, to: server)
        try await openRetrying()
        let history = browser.webView.backForwardList.backList.count
        let reached = node.connects.count
        let cleared = await browser.clear()
        XCTAssertNil(cleared)
        front.route(appHost, for: ownView, to: nil)
        try await Task.sleep(for: .seconds(1))
        XCTAssertEqual(node.connects.count, reached, "nothing reached the computer: \(node.connects)")
        XCTAssertEqual(browser.webView.url?.absoluteString, "https://\(appHost)/", "the empty page keeps the address")
        XCTAssertEqual(browser.webView.backForwardList.backList.count, history, "and adds nothing to history")
    }

    /// A copy's page that moved to a document it made itself, at a blob address, goes before
    /// the app's address does too. Left in place, the document's tries reach the computer
    /// once the address goes back under it. The empty page takes its place at the blob
    /// address, from Ovenlight and not the blob, and nothing comes after.
    func testABlobPageGoesBeforeItsAddress() async throws {
        let refusals = OSAllocatedUnfairLock(initialState: 0)
        let server = try await showCopy(refused: { refusals.withLock { $0 += 1 } })
        node.accepts = true
        let browser = try makeBrowser()
        browser.certificate = server.certificate
        func openRetryingBlob() async throws {
            let error = await browser.load("https://\(appHost)/")
            XCTAssertNil(error)
            let before = refusals.withLock { $0 }
            _ = try await browser.run("""
                const page = '<script>setInterval(() => fetch(location.origin + "/api/recipes", { method: "POST", body: "{}" }).catch(() => {}), 50)</script>';
                location.href = URL.createObjectURL(new Blob([page], { type: 'text/html' }));
                return ''
                """)
            for _ in 0..<60 where refusals.withLock({ $0 }) == before { try await Task.sleep(for: .milliseconds(50)) }
            XCTAssertGreaterThan(refusals.withLock { $0 }, before, "the document tries its save again and again")
            XCTAssertEqual(browser.webView.backForwardList.currentItem?.url.scheme, "blob")
        }

        try await openRetryingBlob()
        front.route(appHost, for: ownView, to: nil)
        for _ in 0..<40 where node.connects.isEmpty { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertFalse(node.connects.isEmpty, "the document left in place reaches the computer")

        front.route(appHost, for: ownView, to: server)
        try await openRetryingBlob()
        let reached = node.connects.count
        let cleared = await browser.clear()
        XCTAssertNil(cleared)
        front.route(appHost, for: ownView, to: nil)
        try await Task.sleep(for: .seconds(1))
        XCTAssertEqual(node.connects.count, reached, "nothing reached the computer: \(node.connects)")
        XCTAssertEqual(browser.webView.url?.scheme, "blob", "the empty page keeps the address")
    }

    /// What the copy's page sends as it goes, on `pagehide`, outlives it: a beacon and a
    /// keepalive fetch reach the copy as the empty page replaces it, and once the address
    /// goes back they could reach the computer. With the leaving rules on they go nowhere.
    func testWhatTheCopysPageSendsAsItGoesIsHeldBack() async throws {
        let refusals = OSAllocatedUnfairLock(initialState: 0)
        let server = try await showCopy(refused: { refusals.withLock { $0 += 1 } })
        let browser = try makeBrowser()
        browser.certificate = server.certificate
        let compiled = await CopyContentRules.leaving.value
        let leaving = try XCTUnwrap(compiled)
        func sentAsItGoes() async throws -> Int {
            let error = await browser.load("https://\(appHost)/")
            XCTAssertNil(error)
            _ = try await browser.run("""
                addEventListener('pagehide', () => {
                    navigator.sendBeacon('/api/recipes', '{}');
                    fetch('/api/recipes', { method: 'POST', body: '{}', keepalive: true });
                });
                return ''
                """)
            let before = refusals.withLock { $0 }
            let cleared = await browser.clear()
            XCTAssertNil(cleared)
            try await Task.sleep(for: .seconds(1))
            return refusals.withLock { $0 } - before
        }
        let sent = try await sentAsItGoes()
        XCTAssertGreaterThan(sent, 0, "they reach the copy as its page goes")
        browser.webView.configuration.userContentController.add(leaving)
        let held = try await sentAsItGoes()
        XCTAssertEqual(held, 0)
    }

    /// Back to a page of the copy loads it again, never from WebKit's back-forward cache,
    /// where its scripts would wake on the live app once the address goes back. A page
    /// without no-store does come back from the cache.
    func testCopyPagesStayOutOfTheBackForwardCache() async throws {
        let server = try await showCopy(recipeBox + [Answer(path: "/list", headers: ["Content-Type": "text/html"], body: "<h1>List</h1>")])
        let browser = try makeBrowser()
        browser.certificate = server.certificate
        let pages = try await PageServer(["/a": .init(body: "<h1>A</h1>"), "/b": .init(body: "<h1>B</h1>")])
        defer { pages.stop() }
        let plain = Browser(proxy: nil)
        browsers.append(plain)
        func restored(in browser: Browser, _ first: String, then second: String) async throws -> Bool {
            let error = await browser.load(first)
            XCTAssertNil(error)
            _ = try await browser.run("window.kept = 'yes'; return ''")
            let next = await browser.load(second)
            XCTAssertNil(next)
            browser.webView.goBack()
            try await Task.sleep(for: .seconds(1.5))
            return try await browser.run("return String(window.kept)") == "yes"
        }
        let copy = try await restored(in: browser, "https://\(appHost)/", then: "https://\(appHost)/list")
        XCTAssertFalse(copy)
        let control = try await restored(in: plain, "http://localhost:\(pages.port)/a", then: "http://localhost:\(pages.port)/b")
        XCTAssertTrue(control, "the cache is on")
    }

    /// Back to the empty page that took a copy's place, once the live app has moved on to
    /// another page, loads the address again, never the empty page from WebKit's
    /// back-forward cache, where it would show as a blank page.
    func testTheEmptyPageStaysOutOfTheBackForwardCache() async throws {
        let server = try await showCopy(recipeBox + [Answer(path: "/list", headers: ["Content-Type": "text/html"], body: "<h1>List</h1>")])
        let browser = try makeBrowser()
        browser.certificate = server.certificate
        let first = await browser.load("https://\(appHost)/")
        XCTAssertNil(first)
        let cleared = await browser.clear()
        XCTAssertNil(cleared)
        _ = try await browser.run("window.kept = 'yes'; return ''")
        let next = await browser.load("https://\(appHost)/list")
        XCTAssertNil(next)
        browser.webView.goBack()
        try await Task.sleep(for: .seconds(1.5))
        let kept = try await browser.run("return String(window.kept)")
        XCTAssertNotEqual(kept, "yes", "the empty page came back from the cache")
        let shown = try await browser.run("return document.querySelector('h1')?.textContent ?? ''")
        XCTAssertEqual(shown, "Recipe Box")
    }

    /// A view the pool drops while it shows its copy: its page runs on until it's gone, and
    /// once the address goes back, nothing it tries, a save, a form or a page, goes out.
    func testADroppedCopysPageLoadsNothing() async throws {
        let server = try await showCopy()
        node.accepts = true
        let browser = try makeBrowser()
        browser.certificate = server.certificate
        let error = await browser.load("https://\(appHost)/")
        XCTAssertNil(error)
        let compiled = await CopyContentRules.dropped.value
        browser.webView.configuration.userContentController.add(try XCTUnwrap(compiled))
        front.route(appHost, for: ownView, to: nil)
        _ = try await browser.run("""
            setInterval(() => fetch('/api/recipes', { method: 'POST', body: '{}' }).catch(() => {}), 50);
            document.body.insertAdjacentHTML('beforeend', '<form method="post" action="/recipes"></form>');
            setTimeout(() => document.querySelector('form').submit(), 100);
            setTimeout(() => location.assign('/next'), 300);
            return ''
            """)
        try await Task.sleep(for: .seconds(1))
        XCTAssertTrue(node.connects.isEmpty, "reached the computer: \(node.connects)")
    }

    /// No page reaches a tailnet host in plain HTTP, on any port: the front proxy passes only
    /// TLS, so the node gets the connection but not one byte of it.
    func testOnlyTLSGoesThrough() async throws {
        node.accepts = true
        let browser = try makeBrowser()
        for port in [80, 8080] {
            let error = await browser.load("http://\(appHost):\(port)/")
            XCTAssertNotNil(error)
            XCTAssertFalse(error is Browser.TimedOut)
            let name = "\(appHost):\(port)"
            for _ in 0..<40 where node.received[name] == nil { try await Task.sleep(for: .milliseconds(50)) }
            XCTAssertEqual(node.received[name], 0, "\(name): \(node.connects)")
        }
    }

    /// Without the front proxy's credential nothing goes through it.
    func testTheFrontProxyWantsItsCredential() async throws {
        let credential = try XCTUnwrap(front.proxy(for: ownView))
        let anonymous = NWConnection(host: "127.0.0.1", port: credential.port, using: .tcp)
        defer { anonymous.cancel() }
        try await anonymous.start(on: DispatchQueue(label: "credential-test"), timeout: 5)
        try await anonymous.send(Data([5, 1, 0]))
        let refused = try await anonymous.receive(exactly: 2)
        XCTAssertEqual(refused, Data([5, 0xFF]), "no way in without a password")

        let wrong = try await frontProxyAnswer(username: credential.username, password: "guess")
        XCTAssertEqual(wrong, Data([1, 1]))
        // A guess as long as the real username, so that only the prefix turns it away.
        let store = "." + ownView.uuidString
        XCTAssertTrue(credential.username.hasSuffix(store))
        XCTAssertNotNil(UUID(uuidString: String(credential.username.dropLast(store.count))), "the guess would be the wrong length")
        let guessed = try await frontProxyAnswer(username: UUID().uuidString + store, password: credential.password)
        XCTAssertEqual(guessed, Data([1, 1]), "a store's name alone lets it in")
        let right = try await frontProxyAnswer(username: credential.username, password: credential.password)
        XCTAssertEqual(right, Data([1, 0]))
    }

    /// A listener iOS reclaimed is replaced with a new credential, which the old one doesn't
    /// pass for: a data store still set to the old port could have handed it to anyone.
    func testANewListenerTakesANewCredential() async throws {
        let old = try XCTUnwrap(front.proxy(for: ownView))
        front.stop()
        let started = await front.ensureRunning()
        XCTAssertTrue(started)
        XCTAssertNotEqual(try XCTUnwrap(front.proxy(for: ownView)).password, old.password)
        let refused = try await frontProxyAnswer(username: old.username, password: old.password)
        XCTAssertEqual(refused, Data([1, 1]))
        XCTAssertNotNil(front.configuration(for: ownView))
    }

    /// A front proxy whose socket iOS reclaimed while Ovenlight was suspended, with no failure
    /// to say so, still reads as running, and a page's load in a store it serves fails before
    /// it leaves the phone. Coming back to the front asks it, as a page would: a new listener
    /// takes its place, every store goes to it, and the page's next load reaches the node.
    func testComingToTheFrontReplacesAFrontProxyThatStoppedAnswering() async throws {
        let membership = MembershipNode(id: "front-check-test") { nil }
        let started = await membership.front.ensureRunning()
        XCTAssertTrue(started)
        defer { membership.front.stop() }
        membership.front.setUpstream(.init(host: "127.0.0.1", port: node.port, username: node.username, password: node.password))
        let browser = try makeBrowser()
        membership.attach(browser.webView.configuration.websiteDataStore, for: ownView)
        let before = try XCTUnwrap(membership.front.proxy(for: ownView))

        try await membership.front.pretendReclaimed()
        XCTAssertTrue(membership.front.isRunning, "the seam doesn't model a listener that reads as running")
        // Refused at the port, which the gate's retry takes for a computer that didn't answer.
        let failed = await browser.load("https://\(appHost)/", within: 10) as NSError?
        XCTAssertEqual(failed?.domain, NSURLErrorDomain)
        XCTAssertEqual(failed?.code, NSURLErrorCannotConnectToHost)
        XCTAssertTrue(node.connects.isEmpty, "a load went past a reclaimed port: \(node.connects)")

        await membership.ensureRunning()
        let after = try XCTUnwrap(membership.front.proxy(for: ownView))
        XCTAssertNotEqual(after.port, before.port, "the listener that stopped answering stayed")
        XCTAssertNotEqual(after.password, before.password)
        _ = await browser.load("https://\(appHost)/", within: 10)
        // WebKit may connect more than once for the one load.
        XCTAssertEqual(Set(node.connects), ["\(appHost):443"], "the store wasn't pointed at the new listener")
    }

    /// A front proxy whose port takes connections and never answers, as when iOS swallows
    /// them rather than refusing, is replaced once its check's time is up, not left waiting.
    func testAFrontProxyThatTakesConnectionsAndNeverAnswersIsReplacedInTime() async throws {
        let front = try XCTUnwrap(self.front)
        try await front.pretendReclaimed(holding: {})
        let silent = try XCTUnwrap(front.proxy(for: ownView))
        let checked = expectation(description: "the check gave up")
        let started = Task {
            defer { checked.fulfill() }
            return await front.ensureRunning()
        }
        let waited = await XCTWaiter().fulfillment(of: [checked], timeout: FrontProxy.checkLimit + 0.5)
        guard waited == .completed else { return XCTFail("the check waited on past its limit") }
        let replaced = await started.value
        XCTAssertTrue(replaced)
        let after = try XCTUnwrap(front.proxy(for: ownView))
        XCTAssertNotEqual(after.port, silent.port, "the silent listener stayed")
        let answer = try await frontProxyAnswer(username: after.username, password: after.password)
        XCTAssertEqual(answer, Data([1, 0]))
    }

    /// A stop while the front proxy's check waits stands: the start under way ends with
    /// nothing listening, not with a listener its caller has stopped.
    func testAStopWhileTheFrontProxyIsCheckedStands() async throws {
        let front = try XCTUnwrap(self.front)
        let asked = expectation(description: "the check connected")
        asked.assertForOverFulfill = false
        try await front.pretendReclaimed(holding: { asked.fulfill() })
        let started = Task { await front.ensureRunning() }
        await fulfillment(of: [asked], timeout: 5)
        front.stop()
        let restarted = await started.value
        XCTAssertFalse(restarted)
        XCTAssertFalse(front.isRunning)
        XCTAssertNil(front.proxy(for: ownView), "a listener started after the stop")
    }

    /// What became of a page's calls to its app's host, as the front proxy tells it.
    private final class Calls: @unchecked Sendable {
        private let lock = NSLock()
        private var _seen: [Bool] = []
        var seen: [Bool] { lock.withLock { _seen } }
        func add(_ reached: Bool) { lock.withLock { _seen.append(reached) } }
    }

    private func watchCalls() -> Calls {
        let calls = Calls()
        let store = ownView
        front.calls = { view, host, reached in if view == store, host == appHost { calls.add(reached) } }
        return calls
    }

    /// Waits a little for `calls` to have seen `count`.
    private func wait(for count: Int, in calls: Calls) async throws {
        for _ in 0..<40 where calls.seen.count < count { try await Task.sleep(for: .milliseconds(50)) }
    }

    /// A call to the app's host through the front proxy, as WebKit makes one: the CONNECT, and
    /// once it's let through, a TLS record. The connection, and whether it was let through.
    private func call() async throws -> (NWConnection, Bool) {
        let credential = try XCTUnwrap(front.proxy(for: ownView))
        let connection = NWConnection(host: "127.0.0.1", port: credential.port, using: .tcp)
        try await connection.start(on: DispatchQueue(label: "call-test"), timeout: 5)
        try await connection.send(Data([5, 1, 2]))
        _ = try await connection.receive(exactly: 2)
        try await connection.send(SOCKS5.credentials(username: credential.username, password: credential.password))
        _ = try await connection.receive(exactly: 2)
        try await connection.send(Data([5, 1, 0]) + SOCKS5.Target(address: .name(appHost), port: 443).encoded)
        let head = try await connection.receive(exactly: 3)
        _ = try await SOCKS5.readTarget(from: connection)
        let through = head[1] == SOCKS5.Reply.succeeded.rawValue
        if through { try await connection.send(Data([0x16, 3, 1, 0, 0])) }
        return (connection, through)
    }

    /// The front proxy tells whether a page's call reached its computer: a dial the node
    /// couldn't make, or no node at all, says it didn't, and one it made says it did. A call
    /// to a copy says nothing, since the copy says it can't reach the computer itself.
    func testTheFrontProxySaysWhetherACallReachedTheComputer() async throws {
        let calls = watchCalls()
        let (refused, refusedThrough) = try await call()
        refused.cancel()
        XCTAssertFalse(refusedThrough)
        try await wait(for: 1, in: calls)
        XCTAssertEqual(calls.seen, [false], "the node couldn't dial it")
        node.accepts = true
        let (reached, reachedThrough) = try await call()
        reached.cancel()
        XCTAssertTrue(reachedThrough)
        try await wait(for: 2, in: calls)
        XCTAssertEqual(calls.seen, [false, true])
        front.setUpstream(nil)
        let (noNode, _) = try await call()
        noNode.cancel()
        try await wait(for: 3, in: calls)
        XCTAssertEqual(calls.seen, [false, true, false], "no node to dial it")
        _ = try await showCopy()
        let (copy, copyThrough) = try await call()
        copy.cancel()
        XCTAssertTrue(copyThrough)
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(calls.seen, [false, true, false], "a call to the copy")
    }

    /// A call on a connection the node made that the computer leaves unanswered says the call
    /// didn't reach it: a computer gone to sleep under a connection a page keeps using fails no
    /// dial. One the computer answers, or that the page closes, says nothing more.
    func testACallLeftUnansweredSaysItDidntReachTheComputer() async throws {
        let answerWait = Splice.answerWait
        Splice.answerWait = 0.3
        defer { Splice.answerWait = answerWait }
        let calls = watchCalls()
        node.accepts = true
        let (silent, _) = try await call()
        defer { silent.cancel() }
        try await wait(for: 2, in: calls)
        XCTAssertEqual(calls.seen, [true, false], "the computer never answered")

        node.echoes = true
        let (answered, _) = try await call()
        defer { answered.cancel() }
        _ = try await answered.receive(atMost: 64)
        try await Task.sleep(for: .milliseconds(600))
        XCTAssertEqual(calls.seen, [true, false, true], "the computer answered")

        node.echoes = false
        let (closed, _) = try await call()
        closed.send(content: nil, contentContext: .finalMessage, isComplete: true, completion: .idempotent)
        try await Task.sleep(for: .milliseconds(600))
        closed.cancel()
        XCTAssertEqual(calls.seen, [true, false, true, true], "the page closed its connection")
    }

    /// What the front proxy answers a credential: [1, 0] lets it in.
    private func frontProxyAnswer(username: String, password: String) async throws -> Data {
        let port = try XCTUnwrap(front.proxy(for: ownView)).port
        let connection = NWConnection(host: "127.0.0.1", port: port, using: .tcp)
        defer { connection.cancel() }
        try await connection.start(on: DispatchQueue(label: "credential-test"), timeout: 5)
        try await connection.send(Data([5, 1, 2]))
        _ = try await connection.receive(exactly: 2)
        try await connection.send(SOCKS5.credentials(username: username, password: password))
        return try await connection.receive(exactly: 2)
    }

    /// A name asked for in any spelling is the host the app's address names: what the pool's
    /// calls and the copy's routing compare it with.
    func testASocksTargetsNameIsTheNormalizedHost() {
        XCTAssertEqual(SOCKS5.Target(address: .name("Recipe-Box.tailabc.ts.net."), port: 443).host, "recipe-box.tailabc.ts.net")
    }

    /// A connection arriving as the copy server stops is closed, not left open.
    func testAConnectionArrivingAsTheCopyServerStopsIsClosed() async throws {
        let server = try await showCopy()
        server.stop()
        let pages = try await PageServer([:])
        defer { pages.stop() }
        let connection = NWConnection(host: .ipv4(.loopback), port: try XCTUnwrap(NWEndpoint.Port(rawValue: pages.port)), using: .tcp)
        defer { connection.cancel() }
        try await connection.start(on: DispatchQueue(label: "copy-server-test"), timeout: 3)
        let closed = expectation(description: "closed")
        connection.stateUpdateHandler = { if case .cancelled = $0 { closed.fulfill() } }
        server.arrived(connection)
        await fulfillment(of: [closed], timeout: CopyServer.rendezvous + 1)
    }

    /// A connection the front proxy didn't open gets nothing from the copy server.
    func testTheCopyServerServesOnlyItsFrontProxy() async throws {
        let server = try await showCopy()
        let tls = NWProtocolTLS.Options()
        let queue = DispatchQueue(label: "copy-server-test")
        sec_protocol_options_set_verify_block(tls.securityProtocolOptions, { _, _, complete in complete(true) }, queue)
        let connection = NWConnection(to: server.endpoint, using: NWParameters(tls: tls))
        defer { connection.cancel() }
        do {
            try await connection.start(on: queue, timeout: CopyServer.rendezvous + 3)
            try await connection.send(Data("GET / HTTP/1.1\r\nHost: \(appHost)\r\n\r\n".utf8))
            let answer = try? await connection.receive(atMost: 4096)
            XCTAssertNil(answer, "answered a stranger")
        } catch {
            // Closed before the handshake: as it should be.
        }
    }
}

/// A plain HTTP server on loopback for driving an app's coordinator: each path's page,
/// after a delay. Anything else is a 404, which the load gate's probe takes as an answer.
final class PageServer: @unchecked Sendable {
    struct Page {
        var delay: TimeInterval = 0
        var body: String
        /// Sent as a download: its head at once, and its body after the delay.
        var attachment = false
        /// Answered with a 303 to this path instead.
        var redirect: String?
        /// Answered with a 204, which WebKit never commits.
        var noContent = false
        /// Read, then closed with no answer at all.
        var hangUp = false
        /// Answered with this status line's end, and the headers after it.
        var status: String?
        /// Read, then answered as a connector whose app is down answers: a 502 marked unavailable.
        var appDown = false
        /// Served by this app node: a request naming another (`WebCoordinator.nodeHeader`) is
        /// answered as its connector answers, a 409 marked other_node.
        var node: String?
        /// Kept by WebKit's cache for a while, where a load that may use it doesn't ask again.
        var cacheable = false
        /// Sent as a download that never ends: 64 KB every 10 ms until the client goes.
        var endless = false
    }

    private let listener: NWListener
    private let queue = DispatchQueue(label: "page-server")
    private var pages: [String: Page]
    private var requests: [String: Int] = [:]
    private var gets: [String: Int] = [:]
    private var heads: [String: [String: String]] = [:]
    var port: UInt16 { listener.port?.rawValue ?? 0 }

    /// How many requests have reached `path`.
    func requests(to path: String) -> Int { queue.sync { requests[path] ?? 0 } }

    /// How many of them were GETs: a page's loads, not the gate's HEAD probes.
    func gets(to path: String) -> Int { queue.sync { gets[path] ?? 0 } }

    /// Answers `path` with `page` from now on.
    func serve(_ path: String, _ page: Page) { queue.sync { pages[path] = page } }

    /// A header (named in lowercase) of the last request that reached `path`.
    func header(_ name: String, on path: String) -> String? { queue.sync { heads[path]?[name] } }

    init(_ pages: [String: Page]) async throws {
        self.pages = pages
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        listener = try NWListener(using: parameters)
        listener.newConnectionHandler = { [weak self] in self?.serve($0) }
        try await listener.start(on: queue) {}
    }

    func stop() { listener.cancel() }

    private func serve(_ connection: NWConnection) {
        connection.start(queue: queue)
        read(connection, Data())
    }

    /// Reads up to the blank line that ends the head, as `CopyServer` does: a head can come in
    /// pieces, and a POST's body in the same read as its head.
    private func read(_ connection: NWConnection, _ buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: HTTPHead.maxSize) { [self] data, _, done, error in
            let buffer = buffer + (data ?? Data())
            if let end = buffer.range(of: Data("\r\n\r\n".utf8)) {
                answer(HTTPHead.parse(buffer[..<end.lowerBound]), on: connection)
            } else if done || error != nil || buffer.count > HTTPHead.maxSize {
                answer(nil, on: connection)
            } else {
                read(connection, buffer)
            }
        }
    }

    private func answer(_ request: HTTPHead?, on connection: NWConnection) {
        let path = request.map { String($0.target.split(separator: "?")[0]) } ?? ""
        requests[path, default: 0] += 1
        if request?.method == "GET" { gets[path, default: 0] += 1 }
        heads[path] = request?.headers
        var page = pages[path]
        if page?.hangUp == true { return connection.cancel() }
        if let node = page?.node, let asked = request?.headers["ovenlight-node"], asked != node {
            page = Page(delay: page?.delay ?? 0, body: "other node", status: "409 Conflict\r\nOvenlight-Error: other_node")
        }
        if page?.endless == true {
            let head = "HTTP/1.1 200 OK\r\nContent-Type: text/csv\r\nContent-Disposition: attachment; filename=\"export.csv\"\r\nConnection: close\r\n\r\n"
            connection.send(content: Data(head.utf8), completion: .idempotent)
            return stream(on: connection)
        }
        let body = Data((page?.body ?? "not found").utf8)
        let disposition = page?.attachment == true ? "Content-Disposition: attachment; filename=\"export.csv\"\r\n" : ""
        let status = page == nil ? "404 Not Found" : page?.status ?? page?.redirect.map { "303 See Other\r\nLocation: \($0)" }
            ?? (page?.noContent == true ? "204 No Content" : page?.appDown == true ? "502 Bad Gateway\r\nOvenlight-Error: unavailable" : "200 OK")
        let cache = page?.cacheable == true ? "Cache-Control: max-age=600\r\n" : ""
        let head = Data("HTTP/1.1 \(status)\r\nContent-Type: text/html\r\n\(disposition)\(cache)Content-Length: \(body.count)\r\nConnection: close\r\n\r\n".utf8)
        if page?.attachment == true { connection.send(content: head, completion: .idempotent) }
        queue.asyncAfter(deadline: .now() + (page?.delay ?? 0)) {
            connection.send(content: page?.attachment == true ? body : head + body, completion: .contentProcessed { _ in connection.cancel() })
        }
    }

    private func stream(on connection: NWConnection) {
        connection.send(content: Data(count: 64 << 10), completion: .contentProcessed { [self] error in
            guard error == nil else { return connection.cancel() }
            queue.asyncAfter(deadline: .now() + .milliseconds(10)) { self.stream(on: connection) }
        })
    }
}

/// A page someone typed in keeps its place over a copy: the check sees the person's own edits
/// (`WebCoordinator.editWatch`), in the page, a web component and a frame, and the text they
/// leave there. Each page loads anew in a view made as the pool makes one, so its edits start
/// from none. The person's edit is `execCommand('insertText')` in a focused field, which WebKit
/// marks trusted as it does a key on the keyboard.
@MainActor
final class TypingTests: XCTestCase {
    private var view: WKWebView!
    private var window: UIWindow?

    override func setUp() async throws {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        WebViewPool.configure(configuration)
        view = WKWebView(frame: CGRect(x: 0, y: 0, width: 390, height: 844), configuration: configuration)
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        let window = scene.map { UIWindow(windowScene: $0) } ?? UIWindow(frame: view.frame)
        window.rootViewController = UIViewController()
        window.rootViewController?.view.addSubview(view)
        window.isHidden = false
        self.window = window
    }

    override func tearDown() async throws {
        window?.isHidden = true
    }

    /// What each page's steps can use: `put` adds markup, `type` is the person typing into a
    /// field and `clear` the person deleting all of it, each answering whether the field had
    /// focus. `frame` and `component` add one, and `inFrame` and `inComponent` focus a field
    /// in it.
    private static let helpers = """
        const put = html => document.body.insertAdjacentHTML('beforeend', html);
        const byId = id => document.getElementById(id);
        const focused = f => { f.focus(); return f.getRootNode().activeElement === f || f.ownerDocument.activeElement === f; };
        const type = (f, text) => {
            if (!focused(f)) return false;
            f.ownerDocument.execCommand('insertText', false, text);
            return true;
        };
        const clear = f => {
            if (!focused(f)) return false;
            f.ownerDocument.execCommand('selectAll');
            f.ownerDocument.execCommand('delete');
            return true;
        };
        const frame = (srcdoc, sandboxed) => new Promise(done => {
            const f = document.createElement('iframe');
            if (sandboxed) f.setAttribute('sandbox', '');
            f.srcdoc = srcdoc;
            f.onload = () => done(f);
            document.body.append(f);
        });
        const inFrame = (f, id) => {
            const field = f.contentDocument.getElementById(id);
            field.focus();
            return document.activeElement === f && f.contentDocument.activeElement === field ? field : null;
        };
        const component = (html, mode) => {
            const host = document.createElement('div');
            document.body.append(host);
            const root = host.attachShadow({ mode: mode ?? 'open' });
            root.innerHTML = html;
            return { host, root };
        };

        """

    /// Loads a new empty page and runs `steps` in it, which answer whether they all took.
    private func page(_ steps: String, line: UInt = #line) async throws {
        view.loadHTMLString("<body></body>", baseURL: URL(string: "https://example.com/"))
        for _ in 0..<100 where view.isLoading { try await Task.sleep(for: .milliseconds(50)) }
        let took = try await view.callAsyncJavaScript(Self.helpers + steps, contentWorld: .page) as? Bool ?? false
        XCTAssertTrue(took, "the page's steps didn't take", line: line)
    }

    private func typed(keys: TimeInterval = 0) async -> Bool { await WebCoordinator.hasTyped(in: view, keys: keys) }

    func testSeesFieldsInComponentsAndFrames() async throws {
        try await page(#"put('<input id="a">'); return type(byId('a'), 'milk');"#)
        let field = await typed()
        XCTAssertTrue(field)
        try await page(#"""
            const c = component('<input id="a">');
            return type(c.root.getElementById('a'), 'milk') && document.activeElement === c.host;
            """#)
        let inComponent = await typed()
        XCTAssertTrue(inComponent)
        try await page(#"""
            const f = inFrame(await frame('<textarea id="a"></textarea>'), 'a');
            return !!f && type(f, 'milk');
            """#)
        let inFrame = await typed()
        XCTAssertTrue(inFrame)
    }

    /// A page held by a long task that doesn't answer within 2 seconds counts as not typed
    /// in, so what asks, the last check before a Keep Warm copy among them, doesn't wait on it.
    func testAPageThatDoesntAnswerCountsAsNotTyping() async throws {
        try await page(#"put('<input id="a">'); return type(byId('a'), 'milk');"#)
        let answered = await typed()
        XCTAssertTrue(answered)
        view.evaluateJavaScript("{ const end = Date.now() + 6000; while (Date.now() < end); }", completionHandler: nil)
        let start = ContinuousClock.now
        let held = await typed()
        XCTAssertFalse(held)
        XCTAssertLessThan(ContinuousClock.now - start, .seconds(4))
    }

    /// The hold over a copy (`typedScript`), row by row as the B12-1 table has it, with no
    /// touch: each page is built by script, typed in as the row says, then asked as the hold
    /// and the live page's guard ask. Try Again and a touch are pinned by
    /// `testTryAgainGoesLiveWhileTyping` and `testCopyWaitsWhileTypingBeforeGoingLive`.
    func testTheHoldFollowsItsTable() async throws {
        let milk = #"put('<input id="m">'); if (!type(byId('m'), 'milk')) return false;"#
        let rows: [(name: String, holds: Bool, pages: [String])] = [
            // The person's text in the page, wherever focus went after.
            ("editedFocusKept", true, [milk + " return true;"]),
            ("editedThenLeft", true, [milk + " document.activeElement.blur(); return document.activeElement === document.body;"]
                + [#"<button id="x">Save</button>"#, #"<input id="x" type="checkbox">"#, #"<input id="x" type="radio">"#,
                   #"<select id="x"><option>One</option></select>"#].map { milk + " put('\($0)'); return focused(byId('x'));" }),
            ("editedThenCleared", false, [milk + " return clear(byId('m'));"]),
            // Accepted: the person's text is gone, the page's stays, and the label says the copy can go live.
            ("editedBesidePageText", true, [#"put('<input value="Sam"><input id="b">'); return type(byId('b'), 'milk') && clear(byId('b'));"#]),
            ("twoFieldsOneFilled", true, [milk + #" put('<input id="b">'); return focused(byId('b'));"#,
                                          #"put('<input id="a" type="number"><input id="b">'); return type(byId('a'), '12') && focused(byId('b'));"#]),
            ("textareaEmptyBesideText", true, [milk + #" put('<textarea id="b"></textarea>'); return focused(byId('b'));"#]),
            ("textareaWithText", true, [#"put('<textarea id="a"></textarea>'); return type(byId('a'), 'Buy milk');"#]),
            ("spacesOnly", false, [#"put('<input id="a">'); return type(byId('a'), '   ');"#]),
            ("spacesOnlyElsewhere", false, [#"put('<input id="a"><input id="b">'); return type(byId('a'), '   ') && focused(byId('b'));"#]),
            ("numberPartial", true, [#"""
                put('<input id="a" type="number">');
                const a = byId('a');
                return type(a, '-') && a.value === '' && a.validity.badInput;
                """#]),
            ("contentEditableWithText", true, [#"put('<div id="a" contenteditable></div>'); return type(byId('a'), 'Buy milk');"#]),
            ("contentEditableEmpty", false, [#"put('<div id="a" contenteditable></div>'); return focused(byId('a'));"#]),
            ("contentEditableEmptyBesideInput", true, [milk + #" put('<div id="b" contenteditable></div>'); return focused(byId('b'));"#]),
            ("otherContentEditableText", true, [#"put('<div id="a" contenteditable></div><input id="b">'); return type(byId('a'), 'The note') && focused(byId('b'));"#]),
            ("blockEditorNewBlock", true, [#"""
                put('<div><div id="a" contenteditable></div><div id="b" contenteditable></div></div>');
                return type(byId('a'), 'First paragraph') && focused(byId('b'));
                """#]),
            ("inputInContentEditable", true, [#"put('<div contenteditable><input id="a"></div>'); return type(byId('a'), 'milk');"#]),
            ("frameFieldBesideFrameText", true, [#"""
                const f = await frame('<input id="a"><input id="b">');
                return type(f.contentDocument.getElementById('a'), 'milk') && !!inFrame(f, 'b');
                """#]),
            ("frameFieldBesideParentText", true, [milk + #" return !!inFrame(await frame('<input id="b">'), 'b');"#,
                                                  #"""
                put('<input id="a">');
                const f = await frame('<input id="b">');
                return type(f.contentDocument.getElementById('b'), 'milk') && focused(byId('a'));
                """#]),
            // A frame with no src or srcdoc keeps its first empty document, and the watch runs there too.
            ("editorInABlankFrame", true, [#"""
                put('<iframe id="a"></iframe>');
                const d = byId('a').contentDocument;
                d.body.appendChild(d.createElement('input')).id = 'b';
                const b = inFrame(byId('a'), 'b');
                return !!b && type(b, 'milk');
                """#]),
            ("editorWrittenIntoABlankFrame", true, [#"""
                put('<iframe id="a"></iframe>');
                const d = byId('a').contentDocument;
                d.open(); d.write('<input id="b">'); d.close();
                const b = inFrame(byId('a'), 'b');
                return !!b && type(b, 'milk');
                """#]),
            ("unreadableFrameFocus", true, [#"""
                const f = await frame('<input value="milk">', true);
                f.focus();
                return document.activeElement === f && f.contentDocument === null;
                """#]),
            ("webComponents", true, [#"""
                const one = component('<input id="a">'), two = component('<input id="b">');
                return type(one.root.getElementById('a'), 'milk') && focused(two.root.getElementById('b'));
                """#]),
            // Accepted: what's typed in a closed shadow root is lost.
            ("closedShadowRoot", false, [#"return type(component('<input id="a">', 'closed').root.getElementById('a'), 'milk');"#]),
            ("readOnlyFilled", false, [#"put('<input readonly value="milk"><input id="b">'); return type(byId('b'), 'x') && clear(byId('b'));"#,
                                       #"put('<input disabled value="milk"><input id="b">'); return type(byId('b'), 'x') && clear(byId('b'));"#]),
            ("readOnlyFocused", false, [#"put('<input id="a" readonly value="https://example.com/s/4f2a">'); byId('a').select(); return focused(byId('a'));"#]),
            ("readOnlyFocusedBesideText", true, [milk + #" put('<input id="b" readonly value="https://example.com/s/4f2a">'); return focused(byId('b'));"#]),
            ("hiddenInput", false, [#"put('<input type="hidden" value="milk"><input id="b">'); return type(byId('b'), 'x') && clear(byId('b'));"#]),
            ("hiddenStepText", true, [#"""
                put('<div id="step"><input id="a"></div><input id="b">');
                if (!type(byId('a'), 'milk')) return false;
                byId('step').style.display = 'none';
                return focused(byId('b'));
                """#]),
            // The page's own text, focused or not, beside its own focus or not, holds nothing.
            ("pageFilled", false, [#"put('<input id="a" value="Sam">'); return focused(byId('a'));"#,
                                   #"put('<input value="Sam">'); return true;"#,
                                   #"put('<input value="Sam"><textarea id="b"></textarea>'); return focused(byId('b'));"#]),
            ("pageFocusedEmpty", false, [#"put('<input id="a">'); return focused(byId('a'));"#]),
            ("untouchedEmpty", false, [#"put('<input>'); return true;"#]),
            // Week too: the iPhone's WebKit has week fields (InputTypeWeekEnabled is on for iOS in
            // WebKit's UnifiedWebPreferences.yaml), so one reads back as "week", not "text", which
            // the row checks.
            ("pageFocusedBesideDefaultDate", false, [("date", "2026-11-28"), ("time", "09:30"), ("datetime-local", "2026-11-28T09:30"),
                                                      ("month", "2026-11"), ("week", "2026-W48")]
                .map { #"put('<input id="d" type="\#($0.0)" value="\#($0.1)"><input id="b">'); return byId('d').type === '\#($0.0)' && type(byId('b'), 'x') && clear(byId('b'));"# }),
            // What a page does by itself is no edit: a value it sets, its own focus, and events it sends.
            ("pageOwnEvents", false, [#"""
                put('<input id="a">');
                const a = byId('a');
                if (!focused(a)) return false;
                a.value = 'milk';
                a.dispatchEvent(new InputEvent('beforeinput', { bubbles: true, cancelable: true, inputType: 'insertText', data: 'milk' }));
                a.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: 'milk' }));
                a.dispatchEvent(new ClipboardEvent('paste', { bubbles: true }));
                a.dispatchEvent(new KeyboardEvent('keydown', { bubbles: true, key: 'm' }));
                return a.value === 'milk';
                """#]),
            // An editor that takes the edit and writes the text itself.
            ("editorWritesItsOwnText", true, [#"""
                put('<div id="a" contenteditable></div>');
                const a = byId('a');
                a.addEventListener('beforeinput', e => { e.preventDefault(); a.textContent += e.data ?? ''; });
                return type(a, 'milk') && a.textContent === 'milk';
                """#]),
            // Written after document.open(): WebKit's second run of the watch carries it today,
            // and only the observer once that run ends.
            ("afterDocumentOpen", true, [#"""
                document.open();
                document.write('<body><input id="a"></body>');
                document.close();
                await new Promise(done => setTimeout(done));
                return type(document.getElementById('a'), 'milk');
                """#]),
            // Built with DOM calls after document.open(): nothing runs the watch again, so only
            // the observer carries it.
            ("afterDocumentOpenBuiltByScript", true, [#"""
                document.open();
                const html = document.appendChild(document.createElement('html'));
                const body = html.appendChild(document.createElement('body'));
                const a = body.appendChild(document.createElement('input'));
                a.id = 'a';
                await new Promise(done => setTimeout(done));
                return type(a, 'milk');
                """#]),
        ]
        for row in rows {
            for (index, steps) in row.pages.enumerated() {
                try await page(steps)
                let holds = await typed()
                XCTAssertEqual(holds, row.holds, "\(row.name) \(index)")
            }
        }
    }

    /// "Not saved" (`typedScript` with keys), row by row: as the hold, and within 10 seconds of
    /// the person's latest key or edit too, so a field the page empties as it sends counts.
    func testNotSavedFollowsItsTable() async throws {
        let rows: [(name: String, notSaved: Bool, steps: String, keyAge: Double)] = [
            ("typedAndSentEmptied", true, #"put('<input id="a">'); if (!type(byId('a'), 'milk')) return false; byId('a').value = ''; return true;"#, 0),
            ("typedThenLeft", true, #"put('<input id="a">'); if (!type(byId('a'), 'milk')) return false; byId('a').blur(); return true;"#, 20),
            ("typedAndSentEmptiedLongAgo", false, #"put('<input id="a">'); if (!type(byId('a'), 'milk')) return false; byId('a').value = ''; return true;"#, 20),
            ("pageFocusedNothingTyped", false, #"put('<input id="a">'); return focused(byId('a'));"#, 0),
            ("pageOwnWrite", false, #"put('<input value="Sam">'); return true;"#, 0),
            ("unreadableFrameFocus", true, #"const f = await frame('<input>', true); f.focus(); return document.activeElement === f;"#, 0),
        ]
        for row in rows {
            try await page(row.steps)
            if row.keyAge > 0 {
                _ = try await view.callAsyncJavaScript("if (window.ovenlightKeyAt) window.ovenlightKeyAt -= ms", arguments: ["ms": row.keyAge * 1000],
                                                       contentWorld: .defaultClient)
            }
            let notSaved = await typed(keys: WebCoordinator.touchHolds)
            XCTAssertEqual(notSaved, row.notSaved, row.name)
        }
    }
}

/// An app's coordinator, driving a real web view, ends its first load whatever WebKit
/// reports about the loads it replaced.
@MainActor
final class CoordinatorLoadTests: XCTestCase {
    private var windows: [UIWindow] = []

    /// Ovenlight unlocked and in front, as for a person looking at its pages. The test host
    /// launches unlocked (`OvenlightApp`'s lock skips it), but its lock window comes with its
    /// first screen, which may come after the first tests start.
    override func setUp() async throws {
        _ = await within(30) { OverlayPresenter.installed != nil }
        try XCTUnwrap(OverlayPresenter.installed, "no lock window").update(isLocked: false, isActive: true)
    }

    override func tearDown() async throws {
        windows.forEach { $0.isHidden = true }
    }

    /// The coordinator of a page at `server`, in a window, with its first load started.
    /// A new coordinator and view for `app`, or for a new app, in `store`, or a store of its own.
    private func open(_ server: PageServer, as app: WebApp? = nil, store: WKWebsiteDataStore = .nonPersistent()) -> (WebCoordinator, WKWebView) {
        let app = app ?? WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let coordinator = WebCoordinator(app: app, node: nil)
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = store
        let webView = WKWebView(frame: CGRect(x: 0, y: 0, width: 390, height: 844), configuration: configuration)
        webView.navigationDelegate = coordinator
        coordinator.webView = webView
        inWindow(webView)
        coordinator.openGate()
        return (coordinator, webView)
    }

    /// The page as Ovenlight's own window shows it, the screen's top, where a download may start.
    private func inFront(_ webView: WKWebView) async throws {
        var top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        while let presented = top.presentedViewController {
            await withCheckedContinuation { done in presented.dismiss(animated: false) { done.resume() } }
            top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        }
        webView.removeFromSuperview()
        webView.frame = top.view.bounds
        top.view.addSubview(webView)
        addTeardownBlock { @MainActor in
            webView.removeFromSuperview()
            top.presentedViewController?.dismiss(animated: false)
        }
    }

    /// Puts `webView` in a window of its own, as an app's page is.
    private func inWindow(_ webView: WKWebView) {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        let window = scene.map { UIWindow(windowScene: $0) } ?? UIWindow(frame: webView.frame)
        let controller = UIViewController()
        webView.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        controller.view.addSubview(webView)
        window.rootViewController = controller
        window.isHidden = false
        windows.append(window)
    }

    /// A long press on a link in an app's page offers to copy it, and nothing else: WebKit's own
    /// menu previews the link in a Safari view, which loads it past `NavigationPolicy` and the
    /// proxy.
    func testALongPressOnALinkCanOnlyCopyIt() throws {
        let app = WebApp(name: "Probe", startURL: URL(string: "https://app.tail1.ts.net/")!)
        let (webView, coordinator) = WebViewPool.shared.webView(for: app)
        addTeardownBlock { @MainActor in WebViewPool.shared.discard(app.id) }
        XCTAssertTrue(webView.allowsLinkPreview, "off, WebKit shows no menu at all and skips the delegate")
        XCTAssertTrue(webView.uiDelegate === coordinator)
        let menu = #selector(WKUIDelegate.webView(_:contextMenuConfigurationForElement:completionHandler:))
        XCTAssertTrue(coordinator.responds(to: menu), "without the delegate, WebKit's own menu previews the link")
        var copied: [URL] = []
        let link = try XCTUnwrap(URL(string: "https://example.com/a"))
        XCTAssertNotNil(WebCoordinator.linkMenu(for: link) { copied.append($0) })
        let children = WebCoordinator.copyMenu(for: link) { copied.append($0) }.children
        let actions = children.compactMap { $0 as? UIAction }
        XCTAssertEqual(children.count, 1)
        XCTAssertEqual(actions.map(\.title), ["Copy Link"])
        actions.first?.performWithSender(nil, target: nil)
        XCTAssertEqual(copied, [link])
        XCTAssertNil(WebCoordinator.linkMenu(for: nil), "no menu for what isn't a link")
    }

    private func loaded(_ coordinator: WebCoordinator, within seconds: Double = 15) async -> Bool {
        await within(seconds) { coordinator.hasLoadedOnce }
    }

    /// Whether `condition` comes true within `seconds`.
    private func within(_ seconds: Double = 15, _ condition: () -> Bool) async -> Bool {
        let deadline = Date.now.addingTimeInterval(seconds)
        while !condition(), Date.now < deadline { try? await Task.sleep(for: .milliseconds(100)) }
        return condition()
    }

    /// A start page that sends itself on while one of its images still loads: the load
    /// that took its place counts.
    func testAStartPageThatSendsItselfOn() async throws {
        let server = try await PageServer([
            "/": .init(body: #"<img src="/slow.png"><script>setTimeout(() => location.href = "/next", 50)</script>"#),
            "/slow.png": .init(delay: 3, body: ""),
            "/next": .init(body: "<h1>Next</h1>"),
        ])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        let done = await loaded(coordinator)
        XCTAssertTrue(done, "still loading at \(webView.url?.absoluteString ?? "nil")")
    }

    /// Reload while the first page is still on its way: WebKit ignores a reload before a
    /// page has committed, so it loads the start page instead.
    func testReloadBeforeTheFirstPage() async throws {
        let server = try await PageServer(["/": .init(delay: 1.5, body: "<h1>Slow</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        try await Task.sleep(for: .milliseconds(700))
        coordinator.reload()
        let done = await loaded(coordinator)
        XCTAssertTrue(done, "still loading at \(webView.url?.absoluteString ?? "nil")")
    }

    /// A share over a live page opens at its action, and its answer ends it.
    func testAShareOpensOverALivePage() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/share": .init(body: "<h1>Thanks</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let done = await loaded(coordinator)
        XCTAssertTrue(done)
        XCTAssertTrue(coordinator.canTakeShare)
        let url = try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))
        coordinator.share(URLRequest(url: url))
        let arrived = await within { webView.url == url && !webView.isLoading }
        XCTAssertTrue(arrived, "\(String(describing: webView.url))")
        XCTAssertNil(coordinator.pendingShare)
    }

    /// A share to a page the gate hasn't opened waits for the gate, and is what it loads.
    func testAShareIsTheFirstPageAGateLoads() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/share": .init(body: "<h1>Thanks</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let url = try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))
        coordinator.share(URLRequest(url: url))
        XCTAssertNotNil(coordinator.pendingShare)
        let done = await loaded(coordinator)
        XCTAssertTrue(done)
        XCTAssertEqual(webView.url, url)
    }

    /// A share whose load fails isn't tried again, and the page already on screen stays.
    func testAShareThatFailsOverALivePageIsNotTriedAgain() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let done = await loaded(coordinator)
        XCTAssertTrue(done)
        let page = webView.url
        // The computer went away: the failing load is the share's own.
        server.stop()
        coordinator.share(URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))))
        XCTAssertNotNil(coordinator.pendingShare)
        for _ in 0..<100 where coordinator.pendingShare != nil {
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertNil(coordinator.pendingShare)
        XCTAssertTrue(coordinator.hasLoadedOnce)
        XCTAssertNil(coordinator.loadError)
        XCTAssertEqual(webView.url, page)
    }

    /// A first load that fails goes on as the app's own start page, with the share gone.
    func testAShareThatFailsAsTheFirstPageLeavesTheAppsStart() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let url = try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))
        coordinator.share(URLRequest(url: url))
        coordinator.webView(webView, didFailProvisionalNavigation: nil, withError: URLError(.cannotFindHost))
        XCTAssertNil(coordinator.pendingShare)
        XCTAssertEqual(coordinator.loadError, ConnectionCopy.cantReachDetail(sharedBy: nil))
    }

    /// A share waiting for its gate in a view the pool drops (a route change, a logout) never
    /// goes, and the app's next view says nothing was sent, unless a new share takes its place.
    func testAShareInAViewThatGoesSaysNothingWasSent() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>")])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        addTeardownBlock { @MainActor in pool.discard(app.id) }
        let (_, coordinator) = pool.webView(for: app)
        pool.share(URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))), to: app)
        XCTAssertNotNil(coordinator.pendingShare, "waiting for the gate")
        pool.discard(app.id)
        let (_, next) = pool.webView(for: app)
        XCTAssertFalse(next === coordinator)
        XCTAssertNil(next.pendingShare)
        XCTAssertEqual(next.shareFailureOwed, ShareCopy.cantReach(app))
        // Long enough for a share that slipped out to reach the server.
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertEqual(server.requests(to: "/share"), 0)
        pool.discard(app.id)
        pool.share(URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Bread"))), to: app)
        let (_, last) = pool.webView(for: app)
        XCTAssertNotNil(last.pendingShare, "the new share waits for the gate")
        XCTAssertNil(last.shareFailureOwed, "the old share's words don't land on the new one")
    }

    /// A share the app read and never answered may be there already, and so may one its
    /// connector then says is down, since the app can drop its connection after storing it: the
    /// person is told to look in the app, not that nothing was sent, and it isn't sent again.
    func testAShareWithNoAnswerSaysToLookInTheApp() async throws {
        for (why, answer) in [("no answer", PageServer.Page(body: "", hangUp: true)), ("the app down", PageServer.Page(body: "", appDown: true))] {
            let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/share": answer])
            defer { server.stop() }
            let (coordinator, _) = open(server)
            defer { coordinator.stop() }
            let done = await loaded(coordinator)
            XCTAssertTrue(done, why)
            var request = URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share")))
            request.httpMethod = "POST"
            request.httpBody = Data("text=Soup".utf8)
            request.setValue(ShareTarget.urlencoded, forHTTPHeaderField: "Content-Type")
            coordinator.share(request)
            let ended = await within { coordinator.pendingShare == nil }
            XCTAssertTrue(ended, why)
            // Long enough for a second try to reach the server.
            try await Task.sleep(for: .seconds(1))
            XCTAssertEqual(server.requests(to: "/share"), 1, why)
            XCTAssertEqual(coordinator.shareFailureOwed, ShareCopy.noAnswer(coordinator.app), why)
        }
        let probe = WebApp(name: "Probe", startURL: URL(string: "http://localhost/")!)
        XCTAssertEqual(ShareCopy.noAnswer(probe), "Ovenlight couldn’t tell whether Probe got what you shared. Check Probe before you share it again.")
    }

    /// A page whose process ends on every load is loaded again twice, then stops at an error
    /// whose Try Again starts over, rather than loading for as long as it is on screen.
    func testAPageWhoseProcessKeepsEndingStopsLoading() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let done = await loaded(coordinator)
        XCTAssertTrue(done)
        func end() {
            coordinator.pretend(gate: .ready)
            coordinator.webViewWebContentProcessDidTerminate(webView)
        }
        for _ in 0..<2 {
            end()
            XCTAssertNil(coordinator.loadError)
        }
        end()
        XCTAssertEqual(coordinator.loadError, ConnectionCopy.pageFailed)
        coordinator.reload()
        XCTAssertNil(coordinator.loadError, "Try Again starts over")
        end()
        XCTAssertNil(coordinator.loadError)
    }

    /// A page that loads fine and ends its own process afterwards, every time, doesn't start
    /// the count over by loading: past the limit it stays at the error until Try Again. The
    /// dialogs the person stopped stay stopped through each restart, and Try Again alone turns
    /// them back on.
    func testAPageWhoseRendererKeepsEndingStaysStoppedUntilTryAgain() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        coordinator.dialogs.stopped = true
        func end() {
            coordinator.pretend(gate: .ready)
            coordinator.webViewWebContentProcessDidTerminate(webView)
        }
        for round in 1...2 {
            end()
            XCTAssertNil(coordinator.loadError)
            XCTAssertTrue(coordinator.dialogs.stopped, "stays stopped through the restart (\(round))")
            let again = await loaded(coordinator)
            XCTAssertTrue(again, "the page loads fine again (\(round))")
        }
        end()
        XCTAssertEqual(coordinator.loadError, ConnectionCopy.pageFailed, "the loads that finished didn't start the count over")
        XCTAssertTrue(coordinator.dialogs.stopped)
        coordinator.reload()
        XCTAssertNil(coordinator.loadError, "Try Again starts over")
        XCTAssertFalse(coordinator.dialogs.stopped, "and turns the dialogs back on")
    }

    /// iOS reclaims a page's process in the background, hours or days apart: an end more than a
    /// minute after the one before starts the count over, so an app that loads fine is never
    /// stopped by them. Three ends, each within a minute of the one before, still stop it.
    func testRendererEndsStopAPageOnlyWhenThreeComeWithinAMinute() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        var now = ContinuousClock.now
        coordinator.rendererEnds = RendererEnds(now: { now })
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        func end() {
            coordinator.pretend(gate: .ready)
            coordinator.webViewWebContentProcessDidTerminate(webView)
        }
        for round in 1...2 {
            end()
            let again = await loaded(coordinator)
            XCTAssertTrue(again, "the page loads fine again (\(round))")
            now += .seconds(61)
        }
        end()
        XCTAssertNil(coordinator.loadError, "ends more than a minute apart never stop the page")
        let again = await loaded(coordinator)
        XCTAssertTrue(again, "and it loads again")
        now += .seconds(61)
        for _ in 1...2 {
            end()
            XCTAssertNil(coordinator.loadError)
            now += .seconds(59)
        }
        end()
        XCTAssertEqual(coordinator.loadError, ConnectionCopy.pageFailed, "three, each within a minute of the one before")
    }

    /// Random runs from fixed seeds, on a clock of the test's. The page stops exactly when three
    /// on-screen ends came, each within a minute of the one before, since the last Try Again or
    /// Reload, through the pool replacing the app's coordinator. Ends days apart never stop it.
    /// Opening a stopped app again leaves it stopped. The dialogs the person stopped stay stopped
    /// until Try Again, Reload or the app opened again, and an unlock leaves them so (`RendererEnds`).
    func testRendererEndsKeepTheirRuleThroughAnyOrderOfEvents() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>")])
        defer { server.stop() }
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        defer { overlay.update(isLocked: false, isActive: true) }
        for seed: UInt64 in [3, 11, 64, 1999] {
            var random = SeededGenerator(state: seed)
            var now = ContinuousClock.now
            let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
            var (coordinator, webView) = open(server, as: app)
            coordinator.rendererEnds = RendererEnds(now: { now })
            // The model: the on-screen ends counted, each within a minute of the one before.
            var ends: [ContinuousClock.Instant] = []
            var stopped = false
            var dialogsStopped = false
            func startOver() {
                ends = []
                stopped = false
                dialogsStopped = false
            }
            func check(_ what: String) {
                XCTAssertEqual(coordinator.loadError == ConnectionCopy.pageFailed, stopped, "\(what) (seed \(seed))")
                if dialogsStopped { XCTAssertTrue(coordinator.dialogs.stopped, "\(what): the stopped dialogs came back (seed \(seed))") }
            }
            for _ in 0..<60 {
                switch random.next() % 11 {
                case 0, 1:
                    coordinator.pretend(gate: .ready)
                    coordinator.webViewWebContentProcessDidTerminate(webView)
                    guard !stopped else { check("an end once stopped"); continue }
                    let apart = ends.last.map { $0.duration(to: now) > RendererEnds.gap } ?? true
                    ends = apart ? [now] : ends + [now]
                    stopped = ends.count == 3
                    if apart { XCTAssertNil(coordinator.loadError, "an end over a minute after the last never stops the page (seed \(seed))") }
                    check("an end on screen")
                case 2:
                    // In the background, with the page still in its window: iOS's to reclaim.
                    overlay.update(isLocked: false, isActive: false)
                    coordinator.pretend(gate: .ready)
                    coordinator.webViewWebContentProcessDidTerminate(webView)
                    overlay.update(isLocked: false, isActive: true)
                    // As the pool tells its pages, which this one isn't among.
                    coordinator.pageAppeared(cameToFront: true)
                    check("an end off screen")
                case 3:
                    if !stopped {
                        let done = await loaded(coordinator, within: 5)
                        XCTAssertTrue(done, "seed \(seed)")
                    }
                    check("a load finished")
                case 4:
                    // The pool let the view go, as under memory pressure, and made the app a new
                    // one: the count, the stop and the stopped dialogs are the pool's.
                    coordinator.stop()
                    (coordinator, webView) = open(server, as: app)
                    check("a new coordinator")
                case 5:
                    // Opened again from the launcher, as AppHostView does.
                    coordinator.opened()
                    coordinator.appeared()
                    dialogsStopped = false
                    if stopped { XCTAssertFalse(coordinator.retriesOnReopen, "a page its renderer stopped stays stopped as it opens (seed \(seed))") }
                    if coordinator.retriesOnReopen {
                        coordinator.reload()
                        startOver()
                    }
                    check("opened again")
                case 6:
                    // Unlocked, or back in front.
                    coordinator.pageAppeared(cameToFront: true)
                    check("unlocked")
                case 7:
                    let seconds: [UInt64] = [1 + random.next() % 59, 61 + random.next() % 3600, 3600 + random.next() % (3 * 86_400)]
                    now += .seconds(Int64(seconds[Int(random.next() % 3)]))
                    check("time went by")
                case 8:
                    // Try Again or Reload.
                    coordinator.reload()
                    startOver()
                    check("Try Again or Reload")
                default:
                    coordinator.dialogs.stopped = true
                    dialogsStopped = true
                    check("dialogs stopped")
                }
            }
            coordinator.stop()
        }
    }

    /// A page whose process ends while it's out of its window, under a Safari view it opened,
    /// loads nothing there, though SwiftUI fetches the app's view again meanwhile: the ended view
    /// stays. Back in its window, it gets the app's screen a new view: the pool drops it and says
    /// so, and the screen fetches the next one, which loads.
    func testAnEndOutOfItsWindowGivesTheAppsScreenANewView() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>")])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        addTeardownBlock { @MainActor in pool.discard(app.id) }
        let (webView, coordinator) = pool.webView(for: app)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        var published = 0
        let watch = pool.objectWillChange.sink { published += 1 }
        defer { watch.cancel() }
        coordinator.webViewWebContentProcessDidTerminate(webView)
        // SwiftUI rebuilds the app's screen under the Safari view.
        let (away, awayCoordinator) = pool.webView(for: app)
        let starts = NavigationStarts(for: awayCoordinator)
        away.navigationDelegate = starts
        // Time for a probe and a load.
        try await Task.sleep(for: .seconds(3))
        XCTAssertEqual(starts.count, 0, "a page loaded out of its window")
        // The Safari view closes.
        let before = published
        inWindow(away)
        awayCoordinator.appeared()
        XCTAssertGreaterThan(published, before, "the app's screen kept a view the pool let go")
        let (back, backCoordinator) = pool.webView(for: app)
        XCTAssertFalse(backCoordinator === awayCoordinator, "back in its window, the ended view stayed")
        inWindow(back)
        let again = await loaded(backCoordinator)
        XCTAssertTrue(again, "the new view didn't load")
    }

    /// A page whose process ends out of its window while one of its downloads runs loads
    /// nothing there either. Back in its window it loads again in the same view, since a new
    /// one would cancel the download, which goes on.
    func testAnEndOutOfItsWindowDuringADownloadLoadsOnlyBackInIt() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"),
                                           "/export.csv": .init(delay: 15, body: "a,b", attachment: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        addTeardownBlock { @MainActor in pool.discard(app.id) }
        let (webView, coordinator) = pool.webView(for: app)
        try await inFront(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        _ = try await webView.evaluateJavaScript("location.href = '/export.csv'; 1")
        let downloading = await within { coordinator.isDownloading }
        XCTAssertTrue(downloading, "the download didn't start")
        let starts = NavigationStarts(for: coordinator)
        webView.navigationDelegate = starts
        // A Safari view takes the page out of its window, and its process ends there.
        webView.removeFromSuperview()
        coordinator.webViewWebContentProcessDidTerminate(webView)
        // Time for a probe and a load.
        try await Task.sleep(for: .seconds(3))
        XCTAssertEqual(starts.count, 0, "a page loaded out of its window")
        inWindow(webView)
        coordinator.appeared()
        XCTAssertTrue(pool.webView(for: app).1 === coordinator, "a new view took the download's place")
        XCTAssertTrue(coordinator.isDownloading, "the download ended")
        let again = await loaded(coordinator)
        XCTAssertTrue(again, "back in its window, the page didn't load")
    }

    /// No download starts under a sheet of Ovenlight's: a script's navigation to a file spends
    /// data and holds a process assertion for a page the person isn't looking at.
    func testNoDownloadStartsUnderASheetOfOvenlights() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"),
                                           "/export.csv": .init(delay: 15, body: "a,b", attachment: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        addTeardownBlock { @MainActor in pool.discard(app.id) }
        let (webView, coordinator) = pool.webView(for: app)
        try await inFront(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        let top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        let cover = UIViewController()
        await withCheckedContinuation { done in top.present(cover, animated: false) { done.resume() } }
        XCTAssertFalse(coordinator.isOnTop)
        _ = try await webView.evaluateJavaScript("location.href = '/export.csv'; 1")
        let asked = await within { server.requests(to: "/export.csv") == 1 }
        XCTAssertTrue(asked)
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertFalse(coordinator.isDownloading, "a download started under a sheet")
        await withCheckedContinuation { done in cover.dismiss(animated: false) { done.resume() } }
        XCTAssertTrue(coordinator.isOnTop)
        _ = try await webView.evaluateJavaScript("location.href = '/export.csv'; 1")
        let downloading = await within { coordinator.isDownloading }
        XCTAssertTrue(downloading, "the download didn't start with the page on top")
    }

    /// A page's own share sheet lets its burst's later files through, but no other page's: one
    /// the pool keeps off screen starts no download under it.
    func testNoDownloadStartsOffScreenUnderAnotherPagesShareSheet() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"),
                                           "/export.csv": .init(delay: 15, body: "a,b", attachment: true)])
        defer { server.stop() }
        let front = WebApp(name: "Front", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let away = WebApp(name: "Away", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        addTeardownBlock { @MainActor in pool.discard(front.id); pool.discard(away.id) }
        let (frontView, frontCoordinator) = pool.webView(for: front)
        try await inFront(frontView)
        let (awayView, awayCoordinator) = pool.webView(for: away)
        let first = await loaded(frontCoordinator)
        let second = await loaded(awayCoordinator)
        XCTAssertTrue(first && second)
        XCTAssertNil(awayView.window)
        let top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        let sheet = ShareSheet(activityItems: [], applicationActivities: nil)
        await withCheckedContinuation { done in top.present(sheet, animated: false) { done.resume() } }
        _ = try await awayView.evaluateJavaScript("location.href = '/export.csv'; 1")
        let asked = await within { server.requests(to: "/export.csv") == 1 }
        XCTAssertTrue(asked)
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertFalse(awayCoordinator.isDownloading, "a page off screen downloaded under another's share sheet")
    }

    /// A download the app's server redirects to another origin, at once or after a hop on its
    /// own, stops being one: WebKit hands the redirect to the navigation policy as a page load,
    /// never to the download's delegate, so the other server isn't asked by the download and no
    /// file comes. Pins the WebKit behavior "downloads come only from its own origin" rests on.
    func testADownloadRedirectedOffTheAppsOriginStops() async throws {
        let elsewhere = try await PageServer(["/export.csv": .init(body: "a,b", attachment: true)])
        defer { elsewhere.stop() }
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"),
                                           "/r": .init(body: "", redirect: "http://localhost:\(elsewhere.port)/export.csv"),
                                           "/hop": .init(body: "", redirect: "/r")])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        let top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        addTeardownBlock { @MainActor in
            pool.dropWaitingDownloads(of: app.id)
            top.presentedViewController?.dismiss(animated: false)
            pool.discard(app.id)
        }
        let (webView, coordinator) = pool.webView(for: app)
        try await inFront(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        for (count, path) in ["/r", "/hop"].enumerated() {
            _ = try await webView.evaluateJavaScript("""
                { const a = document.createElement('a'); a.href = '\(path)'; a.download = ''; document.body.append(a); a.click() }; 1
                """)
            let asked = await within { server.requests(to: "/r") == count + 1 }
            XCTAssertTrue(asked, "\(path): the download didn't start")
            let ended = await within { !coordinator.isDownloading }
            XCTAssertTrue(ended, "\(path): the download ran on")
            try await Task.sleep(for: .milliseconds(500))
            XCTAssertEqual(elsewhere.requests(to: "/export.csv"), 0, "\(path): the redirect was followed")
            XCTAssertEqual(pool.waitingDownloads[app.id] ?? [], [], "\(path): another origin's file came as the app's")
        }
    }

    /// A download the app's server redirects on its own origin reaches the download's redirect
    /// check, which lets it through: the file comes.
    func testADownloadRedirectedOnTheAppsOriginComes() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"),
                                           "/same": .init(body: "", redirect: "/export.csv"),
                                           "/export.csv": .init(body: "a,b", attachment: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        let top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        addTeardownBlock { @MainActor in
            pool.dropWaitingDownloads(of: app.id)
            top.presentedViewController?.dismiss(animated: false)
            pool.discard(app.id)
        }
        let (webView, coordinator) = pool.webView(for: app)
        try await inFront(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        _ = try await webView.evaluateJavaScript("""
            { const a = document.createElement('a'); a.href = '/same'; a.download = ''; document.body.append(a); a.click() }; 1
            """)
        // Its share sheet fully up, so the teardown can take it down.
        let came = await within {
            pool.waitingDownloads[app.id]?.map(\.lastPathComponent) == ["export.csv"]
                && (top.presentedViewController as? ShareSheet)?.isBeingPresented == false
        }
        XCTAssertTrue(came, "the redirected file didn't come")
        XCTAssertEqual(server.requests(to: "/export.csv"), 1)
    }

    /// A download stops, and its file goes, before the phone's free space would fall under the
    /// floor: an app's server can send without end, and nothing on screen shows a download
    /// running. One whose stated size would cross it writes nothing.
    func testADownloadStopsBeforeThePhoneFills() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"),
                                           "/export.csv": .init(delay: 1, body: "a,b", attachment: true),
                                           "/endless.csv": .init(body: "", endless: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        let top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        var free = DownloadPolicy.freeSpaceFloor + 2
        let saved = DownloadPolicy.freeBytes
        DownloadPolicy.freeBytes = { free }
        addTeardownBlock { @MainActor in
            DownloadPolicy.freeBytes = saved
            pool.dropWaitingDownloads(of: app.id)
            top.presentedViewController?.dismiss(animated: false)
            pool.discard(app.id)
        }
        let (webView, coordinator) = pool.webView(for: app)
        try await inFront(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        let folders = { Set((try? FileManager.default.contentsOfDirectory(atPath: DownloadPolicy.directory.path)) ?? []) }
        let before = folders()
        // Three bytes stated, with two to spare over the floor.
        _ = try await webView.evaluateJavaScript("location.href = '/export.csv'; 1")
        let asked = await within { server.requests(to: "/export.csv") == 1 }
        XCTAssertTrue(asked)
        try await Task.sleep(for: .seconds(2))
        XCTAssertFalse(coordinator.isDownloading)
        XCTAssertEqual(pool.waitingDownloads[app.id] ?? [], [], "a download went under the floor")
        XCTAssertEqual(folders(), before, "it wrote a file")
        // Counted afresh, so a file the first one left can't fail what follows.
        let beforeEndless = folders()
        free = 1 << 40
        _ = try await webView.evaluateJavaScript("location.href = '/endless.csv'; 1")
        let writing = await within { coordinator.isDownloading && folders().count == beforeEndless.count + 1 }
        XCTAssertTrue(writing, "the endless download didn't start")
        free = DownloadPolicy.freeSpaceFloor - 1
        let stopped = await within(5) { !coordinator.isDownloading }
        XCTAssertTrue(stopped, "the download ran on under the floor")
        let gone = await within { folders() == beforeEndless }
        XCTAssertTrue(gone, "its file stayed")
    }

    /// A download that ends with the phone's free space under the floor, between the checks
    /// at each megabyte, is dropped as it finishes, as on Android, and the person who started
    /// it hears it didn't make it.
    func testADownloadThatEndsUnderTheFloorIsDropped() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"),
                                           "/export.csv": .init(delay: 1, body: "a,b", attachment: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        let top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        var free: Int64 = 1 << 40
        let saved = DownloadPolicy.freeBytes
        DownloadPolicy.freeBytes = { free }
        addTeardownBlock { @MainActor in
            DownloadPolicy.freeBytes = saved
            pool.dropWaitingDownloads(of: app.id)
            top.presentedViewController?.dismiss(animated: false)
            pool.discard(app.id)
        }
        let (webView, coordinator) = pool.webView(for: app)
        try await inFront(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        let folders = { Set((try? FileManager.default.contentsOfDirectory(atPath: DownloadPolicy.directory.path)) ?? []) }
        let before = folders()
        _ = try await webView.evaluateJavaScript("""
            { const a = document.createElement('a'); a.href = '/export.csv'; a.download = ''; document.body.append(a); a.click() }; 1
            """)
        // Its head is in and its folder made; its three bytes come a second later.
        let writing = await within { coordinator.isDownloading && folders().count == before.count + 1 }
        XCTAssertTrue(writing, "the download didn't start")
        free = DownloadPolicy.freeSpaceFloor - 1
        let ended = await within(5) { !coordinator.isDownloading }
        XCTAssertTrue(ended, "the download ran on")
        XCTAssertEqual(pool.waitingDownloads[app.id] ?? [], [], "a file that ended under the floor was offered")
        XCTAssertEqual(folders(), before, "its file stayed")
        XCTAssertEqual(coordinator.notice, DownloadPolicy.failedNotice("export.csv", full: true))
    }

    /// A notice stays long enough for a slow reader to read it, longer for longer text.
    func testNoticeStaysForItsText() {
        let short = DownloadPolicy.failedNotice("report.pdf")
        let full = DownloadPolicy.failedNotice("report.pdf", full: true)
        XCTAssertGreaterThanOrEqual(WebCoordinator.noticeStays(for: short), 6)
        XCTAssertGreaterThan(WebCoordinator.noticeStays(for: full), WebCoordinator.noticeStays(for: short))
    }

    /// A download the person started that the phone's free space stops says why, so they don't
    /// try again into the same wall: here the commonest stop, a stated size that would cross
    /// the floor.
    func testADownloadStoppedForSpaceSaysThePhoneIsAlmostFull() async throws {
        XCTAssertEqual(DownloadPolicy.failedNotice("report.pdf", full: true), "Couldn’t download report.pdf. Your \(ConnectionCopy.device) is almost out of storage.")
        XCTAssertEqual(DownloadPolicy.failedNotice(nil, full: true), "Couldn’t download the file. Your \(ConnectionCopy.device) is almost out of storage.")
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"),
                                           "/export.csv": .init(body: "a,b", attachment: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        let top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        // Three bytes stated, with two to spare over the floor.
        let saved = DownloadPolicy.freeBytes
        DownloadPolicy.freeBytes = { DownloadPolicy.freeSpaceFloor + 2 }
        addTeardownBlock { @MainActor in
            DownloadPolicy.freeBytes = saved
            pool.dropWaitingDownloads(of: app.id)
            top.presentedViewController?.dismiss(animated: false)
            pool.discard(app.id)
        }
        let (webView, coordinator) = pool.webView(for: app)
        try await inFront(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        _ = try await webView.evaluateJavaScript("""
            { const a = document.createElement('a'); a.href = '/export.csv'; a.download = ''; document.body.append(a); a.click() }; 1
            """)
        let told = await within { coordinator.notice == DownloadPolicy.failedNotice("export.csv", full: true) }
        XCTAssertTrue(told, "said \(coordinator.notice ?? "nothing")")
        XCTAssertEqual(pool.waitingDownloads[app.id] ?? [], [], "a download went under the floor")
    }

    /// The page's own share sheet is no cover: a burst's later files come while the sheet for
    /// its first one shows.
    func testDownloadsKeepComingWhileTheFirstSheetShows() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"),
                                           "/export.csv": .init(delay: 15, body: "a,b", attachment: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        let (webView, coordinator) = pool.webView(for: app)
        let top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        addTeardownBlock { @MainActor in
            pool.dropWaitingDownloads(of: app.id)
            top.presentedViewController?.dismiss(animated: false)
            pool.discard(app.id)
        }
        try await inFront(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        let file = DownloadPolicy.directory.appendingPathComponent(UUID().uuidString, isDirectory: true)
            .appendingPathComponent("1.csv")
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data("a,b".utf8).write(to: file)
        pool.waitingDownloads[app.id] = [file]
        coordinator.presentWaitingDownloads()
        let shown = await within { (top.presentedViewController as? ShareSheet)?.isBeingPresented == false }
        XCTAssertTrue(shown, "the first file's share sheet didn't come up")
        XCTAssertFalse(coordinator.isOnTop)
        _ = try await webView.evaluateJavaScript("location.href = '/export.csv'; 1")
        let downloading = await within { coordinator.isDownloading }
        XCTAssertTrue(downloading, "no later file under the page's own share sheet")
    }

    /// A download starts under the page's own dialog, as under its share sheet: Ovenlight's ask
    /// for a link to another app (a page's alert blocks its script, but this one doesn't).
    /// Under a sheet of Ovenlight's over that dialog, or the lock screen, none does.
    func testADownloadStartsUnderThePagesOwnDialog() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"),
                                           "/export.csv": .init(delay: 15, body: "a,b", attachment: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        addTeardownBlock { @MainActor in
            overlay.update(isLocked: false, isActive: true)
            pool.discard(app.id)
        }
        let (webView, coordinator) = pool.webView(for: app)
        try await inFront(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        overlay.update(isLocked: true, isActive: true)
        _ = try await webView.evaluateJavaScript("location.href = '/export.csv'; 1")
        let askedLocked = await within { server.requests(to: "/export.csv") == 1 }
        XCTAssertTrue(askedLocked)
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertFalse(coordinator.isDownloading, "a download started under the lock screen")
        overlay.update(isLocked: false, isActive: true)
        let top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        coordinator.openExternally(URL(string: "shortcuts://run-shortcut")!)
        _ = await within { (top.presentedViewController as? UIAlertController)?.isBeingPresented == false }
        let dialog = try XCTUnwrap(top.presentedViewController as? UIAlertController, "the page's ask didn't come up")
        XCTAssertEqual(dialog.title, "Open in Another App?")
        let cover = UIViewController()
        await withCheckedContinuation { done in dialog.present(cover, animated: false) { done.resume() } }
        _ = try await webView.evaluateJavaScript("location.href = '/export.csv'; 1")
        let asked = await within { server.requests(to: "/export.csv") == 2 }
        XCTAssertTrue(asked)
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertFalse(coordinator.isDownloading, "a download started under a sheet of Ovenlight's")
        await withCheckedContinuation { done in cover.dismiss(animated: false) { done.resume() } }
        _ = try await webView.evaluateJavaScript("location.href = '/export.csv'; 1")
        let downloading = await within { coordinator.isDownloading }
        XCTAssertTrue(downloading, "no download under the page's own dialog")
        await withCheckedContinuation { done in dialog.dismiss(animated: false) { done.resume() } }
    }

    /// Past a few sheets in a row, an ask offers the files waiting: one the page starts while
    /// it's up still starts, and waits with them, after an alert of the page's fell back too.
    func testADownloadStartsUnderTheAskForMoreFiles() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"),
                                           "/export.csv": .init(delay: 15, body: "a,b", attachment: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        addTeardownBlock { @MainActor in pool.dropWaitingDownloads(of: app.id); pool.discard(app.id) }
        let (webView, coordinator) = pool.webView(for: app)
        try await inFront(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        let top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        let file = DownloadPolicy.directory.appendingPathComponent(UUID().uuidString, isDirectory: true)
            .appendingPathComponent("first.csv")
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data("a,b".utf8).write(to: file)
        for _ in 0..<PageDialogs.loopCount {
            _ = coordinator.dialogs.next()
            coordinator.dialogs.closed()
        }
        pool.waitingDownloads[app.id] = [file]
        coordinator.presentWaitingDownloads()
        _ = await within { (top.presentedViewController as? UIAlertController)?.isBeingPresented == false }
        let ask = try XCTUnwrap(top.presentedViewController as? UIAlertController, "no ask")
        XCTAssertEqual(ask.title, "Download More Files?")
        _ = try await webView.evaluateJavaScript("alert('x'); 1")
        XCTAssertTrue(top.presentedViewController === ask, "the page's alert came up over the ask")
        _ = try await webView.evaluateJavaScript("location.href = '/export.csv'; 1")
        let downloading = await within { coordinator.isDownloading }
        XCTAssertTrue(downloading, "no download under the ask for more files")
        await withCheckedContinuation { done in ask.dismiss(animated: false) { done.resume() } }
    }

    /// A share to a page whose process ended out of its window would go with the view that
    /// `appeared` replaces, so it starts in the new one, and reaches the app.
    func testAShareReachesAPageWhoseProcessEndedWhileAway() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/share": .init(body: "<h1>Thanks</h1>")])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        addTeardownBlock { @MainActor in pool.discard(app.id) }
        let (webView, coordinator) = pool.webView(for: app)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        coordinator.webViewWebContentProcessDidTerminate(webView)
        XCTAssertFalse(coordinator.canTakeShare)
        let url = try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))
        pool.share(URLRequest(url: url), to: app)
        let (view, new) = pool.webView(for: app)
        XCTAssertFalse(new === coordinator, "a share waited in a view that goes as it shows")
        inWindow(view)
        new.appeared()
        XCTAssertTrue(pool.webView(for: app).1 === new, "the share's view was replaced")
        let arrived = await within { view.url == url && !view.isLoading }
        XCTAssertTrue(arrived, "\(String(describing: view.url))")
        XCTAssertNil(new.pendingShare)
    }

    /// The same with a download running, which a new view would cancel: the share waits in the
    /// view, and is what loads back in its window.
    func testAShareDuringADownloadWaitsForAnEndedPageToShow() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/share": .init(body: "<h1>Thanks</h1>"),
                                           "/export.csv": .init(delay: 15, body: "a,b", attachment: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        addTeardownBlock { @MainActor in pool.discard(app.id) }
        let (webView, coordinator) = pool.webView(for: app)
        try await inFront(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        _ = try await webView.evaluateJavaScript("location.href = '/export.csv'; 1")
        let downloading = await within { coordinator.isDownloading }
        XCTAssertTrue(downloading, "the download didn't start")
        webView.removeFromSuperview()
        coordinator.webViewWebContentProcessDidTerminate(webView)
        let url = try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))
        pool.share(URLRequest(url: url), to: app)
        XCTAssertTrue(pool.webView(for: app).1 === coordinator, "a new view took the download's place")
        try await Task.sleep(for: .seconds(1))
        XCTAssertEqual(server.requests(to: "/share"), 0, "a page loaded out of its window")
        XCTAssertNotNil(coordinator.pendingShare)
        inWindow(webView)
        coordinator.appeared()
        let arrived = await within { webView.url == url && !webView.isLoading }
        XCTAssertTrue(arrived, "\(String(describing: webView.url))")
        XCTAssertTrue(coordinator.isDownloading, "the download ended")
    }

    /// The same, when the download ends before the page shows: no download keeps the view, so
    /// `appeared` replaces it, and the share goes on to the new one.
    func testAShareWaitingOutADownloadThatEndsGoesToTheNewView() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/share": .init(body: "<h1>Thanks</h1>"),
                                           "/export.csv": .init(delay: 3, body: "a,b", attachment: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        addTeardownBlock { @MainActor in pool.discard(app.id) }
        let (webView, coordinator) = pool.webView(for: app)
        try await inFront(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        _ = try await webView.evaluateJavaScript("location.href = '/export.csv'; 1")
        let downloading = await within { coordinator.isDownloading }
        XCTAssertTrue(downloading, "the download didn't start")
        webView.removeFromSuperview()
        coordinator.webViewWebContentProcessDidTerminate(webView)
        let url = try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))
        pool.share(URLRequest(url: url), to: app)
        XCTAssertTrue(pool.webView(for: app).1 === coordinator, "a new view took the download's place")
        let ended = await within { !coordinator.isDownloading }
        XCTAssertTrue(ended, "the download didn't end")
        inWindow(webView)
        coordinator.appeared()
        let (view, new) = pool.webView(for: app)
        XCTAssertFalse(new === coordinator, "the view stayed")
        inWindow(view)
        new.appeared()
        let arrived = await within { view.url == url && !view.isLoading }
        XCTAssertTrue(arrived, "\(String(describing: view.url))")
        XCTAssertNil(new.pendingShare)
    }

    /// The connector keeps the copy of nothing a share's redirect leads to because WebKit carries
    /// the share's mark across it (see `shareHeader` in the connector's copies.go).
    func testAShareKeepsItsMarkAcrossARedirect() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/share": .init(body: "", redirect: "/thanks"),
                                           "/thanks": .init(body: "<h1>Thanks</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        let target = ShareTarget(action: "/share", params: .init(text: "text"))
        guard case .request(let request) = target.send(ShareItem(text: "Soup"), to: coordinator.app) else { return XCTFail("no request") }
        coordinator.share(request)
        let arrived = await within { webView.url?.path == "/thanks" && !webView.isLoading }
        XCTAssertTrue(arrived, "\(String(describing: webView.url))")
        XCTAssertEqual(server.header("ovenlight-share", on: "/share"), "1")
        XCTAssertEqual(server.header("ovenlight-share", on: "/thanks"), "1", "the redirect's target didn't carry the mark")
    }

    /// A share waiting for the gate outlasts the loaded page going somewhere of its own, a
    /// redirect included: only the share's own load gets the app's answer.
    func testAShareWaitingForTheGateOutlastsThePagesOwnNavigation() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/next": .init(body: "<h1>Next</h1>"),
                                           "/hop": .init(body: "", redirect: "/next")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        coordinator.pretend(gate: .probing)
        coordinator.share(URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))))
        XCTAssertNotNil(coordinator.pendingShare)
        for (path, loads) in [("/next", 1), ("/hop", 2)] {
            _ = try await webView.evaluateJavaScript("location.href = '\(path)'")
            let arrived = await within { server.requests(to: "/next") == loads && webView.url?.path == "/next" && !webView.isLoading }
            XCTAssertTrue(arrived, path)
            XCTAssertNotNil(coordinator.pendingShare, "\(path) dropped the share")
        }
    }

    /// The app down as the loaded page goes somewhere of its own, while a share waits for the
    /// gate: the page goes there, as with no share waiting, and the share, never sent, can't
    /// reach the app.
    func testAShareWaitingForTheGateLeavesThePageItsDownAnswer() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/next": .init(body: "Notes isn’t running", appDown: true)])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        coordinator.pretend(gate: .probing)
        coordinator.share(URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))))
        _ = try await webView.evaluateJavaScript("location.href = '/next'")
        let arrived = await within { webView.url?.path == "/next" && !webView.isLoading }
        XCTAssertTrue(arrived, "the down answer was cancelled")
        XCTAssertNil(coordinator.pendingShare)
        XCTAssertEqual(coordinator.shareFailureOwed, ShareCopy.cantReach(coordinator.app))
        XCTAssertEqual(server.requests(to: "/share"), 0)
    }

    /// The loaded page's own navigation cancelled, as when it goes somewhere else first, while a
    /// share waits for the gate: the share still waits, with nothing said.
    func testAShareWaitingForTheGateOutlastsThePagesCancelledNavigation() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        coordinator.pretend(gate: .probing)
        let share = URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup")))
        coordinator.share(share)
        coordinator.webView(webView, didFailProvisionalNavigation: nil, withError: NSError(domain: NSURLErrorDomain, code: NSURLErrorCancelled))
        XCTAssertEqual(coordinator.pendingShare?.url, share.url, "the share was dropped")
        XCTAssertNil(coordinator.shareFailureOwed)
    }

    /// A share that comes while the app's start page is down and waiting to be tried again
    /// isn't loaded over by that wait, which would send it again.
    func testAShareDuringAnAppDownWaitIsntLoadedOver() async throws {
        let server = try await PageServer(["/": .init(body: "", appDown: true), "/share": .init(body: "<title>Thanks</title>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let down = await within { server.requests(to: "/") == 1 }
        XCTAssertTrue(down, "the start page was never asked for")
        try await Task.sleep(for: .milliseconds(300))
        coordinator.share(URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))))
        let landed = await within { webView.url?.path == "/share" }
        XCTAssertTrue(landed, "the share never loaded")
        try await Task.sleep(for: .seconds(2))
        XCTAssertEqual(server.requests(to: "/"), 1, "the wait loaded the start page again")
        XCTAssertEqual(server.requests(to: "/share"), 1, "the wait sent the share again")
        XCTAssertEqual(webView.url?.path, "/share")
    }

    /// A share during the load a wait for a down app ended in takes the tries left, rather than
    /// a fresh set: the app's error comes after as many tries as without the share.
    func testAShareDuringAnAppDownRetryTakesOnlyTheTriesLeft() async throws {
        let server = try await PageServer(["/": .init(delay: 1, body: "", appDown: true), "/share": .init(body: "", appDown: true)])
        defer { server.stop() }
        let (coordinator, _) = open(server)
        defer { coordinator.stop() }
        let trying = await within { server.requests(to: "/") == 2 }
        XCTAssertTrue(trying, "the app wasn't tried again")
        try await Task.sleep(for: .milliseconds(300))
        coordinator.share(URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))))
        let failed = await within(30) { coordinator.loadError != nil }
        XCTAssertTrue(failed, "the app's error never came")
        XCTAssertEqual(server.requests(to: "/") + server.requests(to: "/share"), AppLoadGate.appDownRetries.count + 2,
                       "the share started the tries over")
    }

    /// As the first page, a 204 leaves nothing on screen, so the app's start page comes.
    func testAShareTheAppAnswersWithNoContentAsTheFirstPageLeavesTheAppsStart() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/share": .init(body: "", noContent: true)])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        coordinator.share(URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))))
        let started = await within { server.requests(to: "/") == 1 && coordinator.hasLoadedOnce }
        XCTAssertTrue(started, "the app's start page never came")
        XCTAssertNil(coordinator.loadError)
        XCTAssertNil(coordinator.pendingShare)
        XCTAssertEqual(webView.url?.path, "/")
        XCTAssertFalse(webView.canGoBack, "Back goes to the share")
        XCTAssertEqual(server.requests(to: "/share"), 1)
    }

    /// The start page that comes after a share's 204 is no answer to the share: one that answers
    /// 204 too is asked for once, not again without end.
    func testAShareAnsweredWithNoContentLoadsTheStartPageOnce() async throws {
        let server = try await PageServer(["/": .init(body: "", noContent: true), "/share": .init(body: "", noContent: true)])
        defer { server.stop() }
        let (coordinator, _) = open(server)
        defer { coordinator.stop() }
        coordinator.share(URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))))
        let asked = await within { server.requests(to: "/") >= 1 }
        XCTAssertTrue(asked, "the app's start page never came")
        try await Task.sleep(for: .seconds(2))
        XCTAssertEqual(server.requests(to: "/"), 1, "the start page loaded again")
        XCTAssertEqual(server.requests(to: "/share"), 1)
    }

    /// The app answering a share with 204 has the words and shows nothing: the share is done, the
    /// page stays, and neither a failure after it nor a share after it is told as nothing sent.
    func testAShareTheAppAnswersWithNoContentIsntCalledFailed() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/share": .init(body: "", noContent: true),
                                           "/thanks": .init(body: "<h1>Thanks</h1>")])
        defer { server.stop() }
        var top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        while let presented = top.presentedViewController {
            await withCheckedContinuation { done in presented.dismiss(animated: false) { done.resume() } }
            top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        webView.removeFromSuperview()
        webView.frame = top.view.bounds
        top.view.addSubview(webView)
        addTeardownBlock { @MainActor in
            webView.removeFromSuperview()
            top.presentedViewController?.dismiss(animated: false)
        }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        XCTAssertTrue(coordinator.isOnTop)
        let page = webView.url
        func told() async -> Bool {
            try? await Task.sleep(for: .milliseconds(500))
            return top.presentedViewController is UIAlertController
        }
        let port = server.port
        func request(_ path: String) throws -> URLRequest {
            URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(port)\(path)?text=Soup")))
        }
        coordinator.share(try request("/share"))
        let answered = await within { server.requests(to: "/share") == 1 && coordinator.pendingShare == nil }
        XCTAssertTrue(answered, "the share stayed pending after the app answered")
        let toldAfterTheShare = await told()
        XCTAssertFalse(toldAfterTheShare, "told nothing was sent")
        XCTAssertEqual(webView.url, page, "the page moved")
        // A later share still works.
        coordinator.share(try request("/thanks"))
        let arrived = await within { webView.url?.path == "/thanks" && !webView.isLoading }
        XCTAssertTrue(arrived, "\(String(describing: webView.url))")
        let toldAfterTheNext = await told()
        XCTAssertFalse(toldAfterTheNext)
        // The page's next failure is its own, not the share's: a share's load counts as the
        // person's own, and a 204 never commits to end that.
        coordinator.share(try request("/share"))
        let again = await within { server.requests(to: "/share") == 2 && coordinator.pendingShare == nil }
        XCTAssertTrue(again, "the second share stayed pending")
        server.stop()
        _ = try await webView.evaluateJavaScript("location.href = '/gone'; 1")
        let toldAfterAFailure = await told()
        XCTAssertFalse(toldAfterAFailure, "a later failure was told: \((top.presentedViewController as? UIAlertController)?.title ?? "")")
        // And a failed share is told here, so the checks above mean something.
        coordinator.share(try request("/thanks"))
        let toldWhenItFails = await within { top.presentedViewController is UIAlertController }
        XCTAssertTrue(toldWhenItFails, "a failed share isn't told here, so the checks above prove nothing")
    }

    /// Reload, or Try Again, while a share is on its way loads the page, not the share again:
    /// the app may already have it.
    func testAReloadWhileAShareIsOnItsWayDoesntSendItTwice() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/share": .init(delay: 30, body: "<h1>Thanks</h1>")])
        defer { server.stop() }
        let (coordinator, _) = open(server)
        defer { coordinator.stop() }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        var request = URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share")))
        request.httpMethod = "POST"
        request.httpBody = Data("text=Soup".utf8)
        coordinator.share(request)
        let sent = await within { server.requests(to: "/share") == 1 }
        XCTAssertTrue(sent)
        coordinator.reload()
        // Time for a probe and a load.
        try await Task.sleep(for: .seconds(3))
        XCTAssertEqual(server.requests(to: "/share"), 1, "the share went twice")
        XCTAssertNil(coordinator.pendingShare)
    }

    /// Reload over the page a share landed on loads the start page, not the share again, as on
    /// Android: the app may add it twice.
    func testAReloadOfAShareLoadsTheStartPage() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/share": .init(body: "<h1>Thanks</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        coordinator.share(URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))))
        let landed = await within { coordinator.pendingShare == nil && webView.url?.path == "/share" && !webView.isLoading }
        XCTAssertTrue(landed)
        coordinator.reload()
        let home = await within { webView.url?.path == "/" && server.requests(to: "/") == 2 && !webView.isLoading }
        XCTAssertTrue(home, "Reload didn't load the start page")
        XCTAssertEqual(server.requests(to: "/share"), 1, "the share went twice")
    }

    /// Reload loads the start page over the page a share's redirect landed on, and loads again
    /// a page the person went to since, though it has the address a share went to.
    func testReloadLoadsAgainALaterPageAtTheSharesAddress() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/post": .init(body: "", redirect: "/thanks"),
                                           "/thanks": .init(body: "<h1>Thanks</h1>"), "/share": .init(body: "<h1>Share</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        var post = URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/post")))
        post.httpMethod = "POST"
        post.httpBody = Data("text=Soup".utf8)
        coordinator.share(post)
        let redirected = await within { coordinator.pendingShare == nil && webView.url?.path == "/thanks" && !webView.isLoading }
        XCTAssertTrue(redirected)
        coordinator.reload()
        let home = await within { webView.url?.path == "/" && server.requests(to: "/") == 2 && !webView.isLoading }
        XCTAssertTrue(home, "Reload over the redirect's page didn't load the start page")
        XCTAssertEqual(server.requests(to: "/post"), 1, "the share went twice")

        let shared = "/share?text=Soup"
        coordinator.share(URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)\(shared)"))))
        let landed = await within { coordinator.pendingShare == nil && webView.url?.path == "/share" && !webView.isLoading }
        XCTAssertTrue(landed)
        for (path, loads) in [("/thanks", 2), ("/share", 2)] {
            _ = try await webView.evaluateJavaScript("location.href = '\(path == "/share" ? shared : path)'; 1")
            let arrived = await within { server.requests(to: path) == loads && webView.url?.path == path && !webView.isLoading }
            XCTAssertTrue(arrived, path)
        }
        coordinator.reload()
        let again = await within { server.requests(to: "/share") == 3 && webView.url?.path == "/share" && !webView.isLoading }
        XCTAssertTrue(again, "Reload left a later page at the share's address")
        XCTAssertEqual(server.requests(to: "/"), 2, "Reload loaded the start page")
    }

    /// A page whose process ends under the privacy cover or the lock screen loads nothing
    /// there, and loads again once the page shows: the pool tells its pages as the cover lifts
    /// and at the unlock (see `OverlayPresenter.update`).
    func testAnEndUnderTheCoverOrTheLockLoadsOnlyOnceThePageShows() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>")])
        defer { server.stop() }
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        defer { overlay.update(isLocked: false, isActive: true) }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        addTeardownBlock { @MainActor in pool.discard(app.id) }
        let (webView, coordinator) = pool.webView(for: app)
        inWindow(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        for (what, locked, active) in [("the cover", false, false), ("the lock", true, true)] {
            let starts = NavigationStarts(for: coordinator)
            webView.navigationDelegate = starts
            overlay.update(isLocked: locked, isActive: active)
            coordinator.pretend(gate: .ready)
            coordinator.webViewWebContentProcessDidTerminate(webView)
            // Time for a probe and a load.
            try await Task.sleep(for: .seconds(3))
            XCTAssertEqual(starts.count, 0, "a page loaded under \(what)")
            overlay.update(isLocked: false, isActive: true)
            let again = await loaded(coordinator)
            XCTAssertTrue(again, "the page didn't load once \(what) went")
            XCTAssertNil(coordinator.loadError, "an end under \(what) counted")
        }
        // Neither end counted: two on screen leave the page running, where a third would stop it.
        for _ in 1...2 {
            coordinator.pretend(gate: .ready)
            coordinator.webViewWebContentProcessDidTerminate(webView)
        }
        XCTAssertNil(coordinator.loadError, "an end the person couldn't see counted")
    }

    /// The dialogs the person stopped stay stopped as the pool gives the app a new view, once a
    /// page whose process ended under a Safari view is back in its window: the stop is the
    /// pool's, as the renderer ends are.
    func testStoppedDialogsStayStoppedThroughANewView() {
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:9/")!)
        let pool = WebViewPool.shared
        let (webView, coordinator) = pool.webView(for: app)
        addTeardownBlock { @MainActor in pool.discard(app.id) }
        coordinator.dialogs.stopped = true
        coordinator.pretend(gate: .ready)
        coordinator.webViewWebContentProcessDidTerminate(webView)
        inWindow(webView)
        coordinator.appeared()
        let next = pool.webView(for: app).1
        XCTAssertFalse(next === coordinator, "no new view")
        XCTAssertTrue(next.dialogs.stopped, "the new view turned the stopped dialogs back on")
        next.opened()
        XCTAssertFalse(next.dialogs.stopped, "opened from the launcher, the dialogs stay stopped")
    }

    /// The dialogs the person stopped stay stopped as the page comes back to its window, from
    /// a Safari view it opened say: only opening the app from the launcher turns them back on.
    func testStoppedDialogsComeBackOnlyFromTheLauncher() {
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:9/")!)
        let pool = WebViewPool.shared
        let (_, coordinator) = pool.webView(for: app)
        addTeardownBlock { @MainActor in pool.discard(app.id) }
        coordinator.dialogs.stopped = true
        coordinator.appeared()
        XCTAssertTrue(coordinator.dialogs.stopped, "back in its window, the stopped dialogs came back")
        coordinator.opened()
        XCTAssertFalse(coordinator.dialogs.stopped, "opened from the launcher, the dialogs stay stopped")
    }

    /// A frame of another site sends the top page to a document of its own (`top.location`
    /// set to a `data:` address, which WebKit allows once the person has tapped, as a script
    /// Ovenlight runs in the frame counts as): the app's page stays.
    func testAFrameOfAnotherSiteCantReplaceThePageWithADataDocument() async throws {
        let frame = try await PageServer(["/": .init(body: "<p>Other</p>")])
        defer { frame.stop() }
        let server = try await PageServer(["/": .init(body: #"<h1>Notes</h1><iframe src="http://127.0.0.1:\#(frame.port)/"></iframe>"#)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let coordinator = WebCoordinator(app: app, node: nil)
        let log = DecisionLog(coordinator)
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        let webView = WKWebView(frame: CGRect(x: 0, y: 0, width: 390, height: 844), configuration: configuration)
        webView.navigationDelegate = log
        coordinator.webView = webView
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        let window = scene.map { UIWindow(windowScene: $0) } ?? UIWindow(frame: webView.frame)
        let controller = UIViewController()
        controller.view.addSubview(webView)
        window.rootViewController = controller
        window.isHidden = false
        windows.append(window)
        webView.load(URLRequest(url: app.startURL))
        for _ in 0..<100 where log.frame == nil { try await Task.sleep(for: .milliseconds(100)) }
        let frameInfo = try XCTUnwrap(log.frame, "the frame never loaded")
        _ = try await webView.evaluateJavaScript("top.location.href = 'data:text/html,%3Cp%3EOther%3C/p%3E'; 1", in: frameInfo, contentWorld: .page)
        for _ in 0..<100 where log.decisions.last?.hasPrefix("data:") != true { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(log.decisions.last, "data:text/html,%3Cp%3EOther%3C/p%3E cancel")
        XCTAssertEqual(webView.url?.scheme, "http")
    }

    // MARK: A tapped page's node

    private func url(_ server: PageServer, _ path: String) -> URL { URL(string: "http://localhost:\(server.port)\(path)")! }

    /// A tapped notification's page loads from the app node its message was shown for, named in
    /// `Ovenlight-Node`, and never from WebKit's cache, where another node's page could wait.
    func testATapLoadsItsPageFromItsNodeAndNeverFromTheCache() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/today": .init(body: "<h1>Today</h1>", cacheable: true)])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        // In the cache, as an old node's page would be, and served from it.
        for path in ["/today", "/", "/today", "/"] {
            webView.load(URLRequest(url: url(server, path)))
            let shown = await within { webView.url?.path == path && !webView.isLoading }
            XCTAssertTrue(shown, path)
        }
        XCTAssertEqual(server.gets(to: "/today"), 1, "a plain load comes from the cache")
        coordinator.open(url(server, "/today"), node: "n1")
        let asked = await within { server.gets(to: "/today") == 2 }
        XCTAssertTrue(asked, "the tap loaded from the cache")
        XCTAssertEqual(server.header("ovenlight-node", on: "/today"), "n1")
        let shown = await within { webView.url?.path == "/today" && !webView.isLoading }
        XCTAssertTrue(shown)
        // Once it commits the tap is over: the page reached again by a link reloads as ever.
        for path in ["/", "/today"] {
            webView.load(URLRequest(url: url(server, path)))
            let shown = await within { webView.url?.path == path && !webView.isLoading }
            XCTAssertTrue(shown, path)
        }
        let before = server.gets(to: "/today")
        coordinator.reload()
        let again = await within { server.gets(to: "/today") > before }
        XCTAssertTrue(again)
        XCTAssertNil(server.header("ovenlight-node", on: "/today"), "named after the tap's page committed")
    }

    /// A tapped page's redirect, on its own origin, names the node too: WebKit keeps the header.
    func testATapsRedirectKeepsItsNode() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/hop": .init(body: "", redirect: "/next"),
                                           "/next": .init(body: "<h1>Next</h1>")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        coordinator.open(url(server, "/hop"), node: "n1")
        let shown = await within { webView.url?.path == "/next" && !webView.isLoading }
        XCTAssertTrue(shown)
        XCTAssertEqual(server.header("ovenlight-node", on: "/hop"), "n1")
        XCTAssertEqual(server.header("ovenlight-node", on: "/next"), "n1", "the redirect went without it")
    }

    /// Every load of a tapped page names its node until one commits: the tries again of an app
    /// that's down and Try Again after them, as the first load, and over the page it names,
    /// Try Again after a load that failed.
    func testATapsRetryAndReloadKeepItsNode() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/today": .init(body: "Notes isn’t running", appDown: true)])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        coordinator.open(url(server, "/today"), node: "n1")
        let gaveUp = await within(20) { coordinator.loadError != nil }
        XCTAssertTrue(gaveUp)
        let tries = AppLoadGate.appDownRetries.count + 1
        XCTAssertEqual(server.gets(to: "/today"), tries)
        XCTAssertEqual(server.header("ovenlight-node", on: "/today"), "n1", "a try again went without it")
        server.serve("/today", .init(body: "<h1>Today</h1>"))
        coordinator.reload()
        let shown = await within { webView.url?.path == "/today" && coordinator.hasLoadedOnce }
        XCTAssertTrue(shown)
        XCTAssertEqual(server.gets(to: "/today"), tries + 1)
        XCTAssertEqual(server.header("ovenlight-node", on: "/today"), "n1", "Try Again went without it")
        server.serve("/today", .init(body: "", hangUp: true))
        coordinator.open(url(server, "/today"), node: "n2")
        let failed = await within { server.gets(to: "/today") > tries + 1 }
        XCTAssertTrue(failed)
        _ = await within { !webView.isLoading }
        let before = server.gets(to: "/today")
        coordinator.reload()
        let again = await within { server.gets(to: "/today") > before }
        XCTAssertTrue(again)
        XCTAssertEqual(server.header("ovenlight-node", on: "/today"), "n2", "Try Again over the page went without it")
    }

    /// A tapped page whose node answers that it's another (a 409 other_node, as a stale map's
    /// tap gets) shows nothing of the answer and isn't tried again: the host's node changed
    /// (`NodeManager.otherNode`, whose renewal and start page the next test follows).
    func testAStaleMapsTapRenewsAndOpensTheStartPage() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/today": .init(body: "<h1>Today</h1>", node: "n2")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        var changed: [String] = []
        coordinator.otherNode = { changed.append($0.host) }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        coordinator.open(url(server, "/today"), node: "n1")
        let told = await within { !changed.isEmpty }
        XCTAssertTrue(told)
        XCTAssertEqual(changed, [coordinator.app.host])
        try await Task.sleep(for: .seconds(1))
        XCTAssertEqual(webView.url?.path, "/", "the other node's answer showed")
        XCTAssertEqual(server.gets(to: "/today"), 1)
    }

    /// A tapped page's 409 other_node counts even when the old page, while the tap's load waits
    /// for its answer, has a link open a new window: that action has no target frame, named no
    /// node, and leaves the tap's load under way.
    func testANewWindowDuringATapLeavesItsOtherNodeCounted() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/today": .init(delay: 1, body: "<h1>Today</h1>", node: "n2")])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        var changed: [String] = []
        coordinator.otherNode = { changed.append($0.host) }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        coordinator.open(url(server, "/today"), node: "n1")
        let asked = await within { server.gets(to: "/today") == 1 }
        XCTAssertTrue(asked)
        _ = try await webView.evaluateJavaScript("""
            const a = document.createElement('a'); a.href = '/elsewhere'; a.target = '_blank'
            document.body.append(a); a.click(); 1
            """)
        let told = await within { !changed.isEmpty }
        XCTAssertTrue(told, "the new window's missing header hid the tapped page's other_node")
        XCTAssertEqual(changed, [coordinator.app.host])
    }

    /// An app's own 409 other_node, on loads that named no node (a link's, an open without one,
    /// a reload), changes nothing: no close, no wipe, no renewal. An older connector lets an
    /// app's answer through as it was sent.
    func testAForgedOtherNodeOnALoadThatNamedNoNodeChangesNothing() async throws {
        let forged = PageServer.Page(body: "other node", status: "409 Conflict\r\nOvenlight-Error: other_node")
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>"), "/today": forged])
        defer { server.stop() }
        let (coordinator, webView) = open(server)
        defer { coordinator.stop() }
        var changed: [String] = []
        coordinator.otherNode = { changed.append($0.host) }
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        _ = try await webView.evaluateJavaScript("location.href = '/today'; 1")
        let followed = await within { server.gets(to: "/today") == 1 && !webView.isLoading }
        XCTAssertTrue(followed)
        coordinator.open(url(server, "/today"), node: nil)
        let opened = await within { server.gets(to: "/today") == 2 && !webView.isLoading }
        XCTAssertTrue(opened)
        coordinator.reload()
        let reloaded = await within { server.gets(to: "/today") == 3 }
        XCTAssertTrue(reloaded)
        try await Task.sleep(for: .seconds(1))
        XCTAssertEqual(changed, [])
        XCTAssertNil(server.header("ovenlight-node", on: "/today"))
    }

    /// A load that starts right at a change of its host's node, before what the phone kept from
    /// the old node has gone, waits for it to go: the old node's cached page never shows.
    func testALoadAtTheVerdictSeesNoOldData() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>", cacheable: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: url(server, "/"))
        let store = WKWebsiteDataStore(forIdentifier: app.dataStoreID)
        addTeardownBlock { try? await WKWebsiteDataStore.remove(forIdentifier: app.dataStoreID) }
        for _ in 0..<2 {
            let (coordinator, _) = open(server, as: app, store: store)
            let done = await loaded(coordinator)
            coordinator.stop()
            XCTAssertTrue(done)
        }
        XCTAssertEqual(server.gets(to: "/"), 1, "a plain load in the store comes from its cache")
        var fresh: WebCoordinator?
        await PushRegistration.shared.nodeChanged(app, to: nil) { app, _ in
            // At the verdict, before the old node's data goes.
            fresh = self.open(server, as: app, store: store).0
            try? await Task.sleep(for: .seconds(1))
            await store.removeData(ofTypes: NodeManager.replayable, modifiedSince: .distantPast)
        }
        let coordinator = try XCTUnwrap(fresh)
        defer { coordinator.stop() }
        let done = await loaded(coordinator)
        XCTAssertTrue(done)
        XCTAssertEqual(server.gets(to: "/"), 2, "loaded the old node's page from the cache")
    }

    /// What a change of node costs an honest owner, as at the first share: the app's page
    /// closes, once, and opens at its start page, and the page's own data stays (cookies,
    /// localStorage, IndexedDB) while its cache goes.
    func testAFirstShareCostsOnePageCloseAndKeepsCookiesAndStorage() async throws {
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>", cacheable: true)])
        defer { server.stop() }
        let app = WebApp(name: "Probe", startURL: url(server, "/"), discovered: true)
        let pool = WebViewPool.shared, nodes = NodeManager.shared, push = PushRegistration.shared
        let (apps, router) = (nodes.appsForCopies, push.router)
        let opening = Router(apps: { [app] })
        nodes.appsForCopies = { [app] }
        push.router = opening
        addTeardownBlock { @MainActor in
            nodes.appsForCopies = apps
            push.router = router
            pool.discard(app.id)
            try? await WKWebsiteDataStore.remove(forIdentifier: app.dataStoreID)
        }
        let (webView, coordinator) = pool.webView(for: app)
        inWindow(webView)
        let first = await loaded(coordinator)
        XCTAssertTrue(first)
        _ = try await webView.callAsyncJavaScript("""
            document.cookie = 'a=1; max-age=3600'
            localStorage.setItem('a', '1')
            await new Promise((done, failed) => {
                const open = indexedDB.open('kept', 1)
                open.onupgradeneeded = () => open.result.createObjectStore('s')
                open.onerror = failed
                open.onsuccess = () => {
                    const put = open.result.transaction('s', 'readwrite')
                    put.objectStore('s').put('1', 'a')
                    put.oncomplete = () => { open.result.close(); done() }
                }
            })
            """, contentWorld: .page)
        XCTAssertTrue(pool.hasOpened(app.id))
        await nodes.otherNode(of: app)
        XCTAssertFalse(pool.hasOpened(app.id), "the page stayed")
        XCTAssertEqual(opening.openApp?.id, app.id, "the start page didn't open")
        let (again, reopened) = pool.webView(for: app)
        inWindow(again)
        let second = await loaded(reopened)
        XCTAssertTrue(second)
        XCTAssertEqual(server.gets(to: "/"), 2, "the cache stayed")
        let kept = try await again.callAsyncJavaScript("""
            const stored = await new Promise((done, failed) => {
                const open = indexedDB.open('kept', 1)
                open.onerror = failed
                open.onsuccess = () => {
                    const get = open.result.transaction('s').objectStore('s').get('a')
                    get.onsuccess = () => { open.result.close(); done(get.result) }
                }
            })
            return [document.cookie, localStorage.getItem('a'), stored].join(' ')
            """, contentWorld: .page) as? String
        XCTAssertEqual(kept, "a=1 1 1", "cookies, localStorage and IndexedDB stay")
    }
}

/// Passes navigation callbacks on to a coordinator, noting the frame it loads in the page and
/// what it decides about each navigation.
@MainActor
final class DecisionLog: NSObject, WKNavigationDelegate {
    private weak var coordinator: WebCoordinator?
    private(set) var decisions: [String] = []
    private(set) var frame: WKFrameInfo?

    init(_ coordinator: WebCoordinator) { self.coordinator = coordinator }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void) {
        if action.targetFrame?.isMainFrame == false { frame = action.targetFrame }
        let url = action.request.url?.absoluteString ?? "nil"
        coordinator?.webView(webView, decidePolicyFor: action) { [weak self] policy in
            self?.decisions.append("\(url) \(policy == .allow ? "allow" : policy == .cancel ? "cancel" : "download")")
            decisionHandler(policy)
        }
    }
}

/// One app's Keep Warm session as its coordinator opens the copy.
@MainActor
final class KeepWarmSessionTests: XCTestCase {
    private var windows: [UIWindow] = []

    /// Ovenlight unlocked and in front, as `CoordinatorLoadTests` has it: a copy goes live and
    /// checks only on screen (`isOnScreen`), and a host launched in a simulator xcodebuild
    /// boots itself never becomes active.
    override func setUp() async throws {
        for _ in 0..<300 where OverlayPresenter.installed == nil { try await Task.sleep(for: .milliseconds(100)) }
        try XCTUnwrap(OverlayPresenter.installed, "no lock window").update(isLocked: false, isActive: true)
    }

    override func tearDown() async throws {
        windows.forEach { $0.isHidden = true }
    }

    /// The coordinator of `app`'s page through `node`, as the pool makes it, with its view in
    /// a window, and the view that holds it there.
    private func page(of app: WebApp, through node: MembershipNode) -> (WebCoordinator, WKWebView, UIView) {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        WebViewPool.configure(configuration)
        let webView = WKWebView(frame: CGRect(x: 0, y: 0, width: 390, height: 844), configuration: configuration)
        webView.allowsBackForwardNavigationGestures = true
        node.attach(webView.configuration.websiteDataStore, for: app.id)
        let coordinator = WebCoordinator(app: app, node: node)
        webView.navigationDelegate = coordinator
        coordinator.webView = webView
        return (coordinator, webView, inWindow(webView))
    }

    /// Puts `webView` in a window of its own, as an app's page is, and returns the view that
    /// holds it: WebKit holds back a web view that isn't in one.
    @discardableResult
    private func inWindow(_ webView: WKWebView) -> UIView {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        let window = scene.map { UIWindow(windowScene: $0) } ?? UIWindow(frame: webView.frame)
        let controller = UIViewController()
        webView.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        controller.view.addSubview(webView)
        window.rootViewController = controller
        window.isHidden = false
        windows.append(window)
        return controller.view
    }

    /// A guest's app with a copy, and its membership's node, which the app's route names, so
    /// the page's looks run. The node is down until a test pretends it's up. Its front proxy
    /// sends the live app to a computer that takes the connection and never answers.
    private func guestApp(control: URL = URL(string: "https://controlplane.tailscale.com")!) async throws -> (WebApp, MembershipNode) {
        let nodes = NodeManager.shared
        let invite = InviteLink(control: control, key: "tskey-1", owner: "Riley",
                                app: "recipes", invite: UUID().uuidString, host: appHost, name: "Recipe Box", to: "Sam")
        let membership = Membership(invite: invite)
        nodes.memberships.upsert(membership)
        addTeardownBlock { @MainActor in await nodes.removeGuest(membership.id) }
        let node = try XCTUnwrap(nodes.guests[membership.id])
        var app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!)
        app.membershipID = membership.id
        try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        addTeardownBlock { CopyStore.shared.remove(app.dataStoreID) }
        try await sendToASilentComputer(node)
        return (app, node)
    }

    /// Starts `node`'s front proxy and sends the live app to a computer that takes the
    /// connection and never answers.
    private func sendToASilentComputer(_ node: MembershipNode) async throws {
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        let computer = FakeNodeProxy()
        computer.accepts = true
        try await computer.start()
        node.front.setUpstream(.init(host: "127.0.0.1", port: computer.port, username: computer.username, password: computer.password))
        addTeardownBlock { @MainActor in
            node.front.stop()
            computer.stop()
        }
    }

    /// Shows the copy of `coordinator`'s app as when its computer answers and its pages don't
    /// load, and waits for the copy's page.
    private func showDownAppsCopy(_ coordinator: WebCoordinator, in webView: WKWebView) async throws {
        coordinator.hasLoadedOnce = false
        for _ in 0..<3 { coordinator.webView(webView, didFailProvisionalNavigation: nil, withError: URLError(.cannotConnectToHost)) }
        for _ in 0..<100 where !(coordinator.copyMade != nil && coordinator.hasLoadedOnce) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNotNil(coordinator.copyMade, "no copy")
        XCTAssertTrue(coordinator.hasLoadedOnce, "the copy's page didn't load")
    }

    /// Runs `script` in `webView`'s page and returns what it returns, as text.
    private func run(_ script: String, in webView: WKWebView) async throws -> String {
        try await webView.callAsyncJavaScript(script, contentWorld: .page) as? String ?? ""
    }

    /// The person typing `text` into the field `id` of `webView`'s page, as WebKit marks a key
    /// on the keyboard: trusted.
    private func type(_ text: String, into id: String, in webView: WKWebView) async throws {
        _ = try await webView.callAsyncJavaScript("document.getElementById(id).focus(); document.execCommand('insertText', false, text)",
                                                  arguments: ["id": id, "text": text], contentWorld: .page)
    }

    /// The person deleting all they typed in the field `id`.
    private func clear(_ id: String, in webView: WKWebView) async throws {
        _ = try await webView.callAsyncJavaScript("document.getElementById(id).focus(); document.execCommand('selectAll'); document.execCommand('delete')",
                                                  arguments: ["id": id], contentWorld: .page)
    }

    /// Waits until `webView` has loaded a page that `shown` says is the one.
    private func waitForPage(in webView: WKWebView, _ shown: (URL) -> Bool) async throws {
        for _ in 0..<50 where !(webView.url.map(shown) == true && !webView.isLoading) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(webView.url.map(shown) == true && !webView.isLoading, "the page didn't load: \(String(describing: webView.url))")
    }

    /// A guest app's page at /home, then /notes, whose copy's start page counts its loads in
    /// `window.name` and waits for a script of its own of 5 MB, so it's still loading a while
    /// after it commits.
    private func liveBeforeACopy() async throws -> (WebCoordinator, WKWebView) {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        try saveCopy([Answer(path: "/", headers: ["Content-Type": "text/html"],
                             body: "<h1>Recipe Box</h1><script>name = String(Number(name || 0) + 1)</script><script src='/app.js'></script>"),
                      Answer(path: "/app.js", headers: ["Content-Type": "text/javascript"],
                             body: String(repeating: "// Soup.\n", count: 600_000))], in: .shared, id: app.dataStoreID)
        let (coordinator, webView, _) = page(of: app, through: node)
        addTeardownBlock { @MainActor in coordinator.stop() }
        try await simulateLive("/home", "<p>Home</p>", in: webView)
        try await simulateLive("/notes", "<p>Notes</p>", in: webView)
        return (coordinator, webView)
    }

    /// The live page's cover answer, held up by a busy page until the copy's crossing has begun,
    /// is older than the crossing and can't end it: the placeholder stays up over the empty page
    /// until the copy's own page loads.
    func testACoverAnswerFromBeforeACrossingCantEndIt() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        let (coordinator, webView, _) = page(of: app, through: node)
        addTeardownBlock { @MainActor in coordinator.stop() }
        try await simulateLive("/home", "<p>Home</p>", in: webView)
        let ended = OSAllocatedUnfairLock(initialState: false)
        let watching = coordinator.$hasLoadedOnce.sink { loaded in
            if loaded, coordinator.crossing, coordinator.copyMade == nil { ended.withLock { $0 = true } }
        }
        defer { watching.cancel() }
        var crossed = false, crossedFirst: Bool?
        let crossing = coordinator.$crossing.sink { if $0 { crossed = true } }
        defer { crossing.cancel() }
        // Busy for less than the empty page's wait: the read the finish asks for waits behind it,
        // and a second read, sent after, is answered after it.
        webView.evaluateJavaScript("(() => { const end = Date.now() + 1800; while (Date.now() < end) {} })(); 1", completionHandler: nil)
        coordinator.webView(webView, didFinish: nil)
        WebCoordinator.readCover(of: webView) { _ in crossedFirst = crossed }
        try await showDownAppsCopy(coordinator, in: webView)
        for _ in 0..<50 where crossedFirst == nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(crossedFirst, true, "the crossing began after the answer")
        XCTAssertFalse(ended.withLock { $0 }, "an answer from before the crossing ended it")
    }

    /// Recipe Box's copy, with a second page.
    private let withList = recipeBox + [Answer(path: "/list", headers: ["Content-Type": "text/html"], body: "<h1>List</h1>")]

    /// A guest app's page showing its copy, which holds /list too, as when its app is down.
    private func downAppsCopy() async throws -> (WebCoordinator, WKWebView, MembershipNode) {
        // The tests outlast the sweep, which would take the copy with it.
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        try saveCopy(withList, in: .shared, id: app.dataStoreID)
        let (coordinator, webView, _) = page(of: app, through: node)
        addTeardownBlock { @MainActor in coordinator.stop() }
        try await showDownAppsCopy(coordinator, in: webView)
        return (coordinator, webView, node)
    }

    /// A share never lands in a copy on screen: it goes no further, and the copy's page stays.
    func testAShareNeverLoadsInACopyOnScreen() async throws {
        let (coordinator, webView, _) = try await downAppsCopy()
        let page = webView.url
        XCTAssertFalse(coordinator.canTakeShare)
        let url = try XCTUnwrap(URL(string: "https://\(try XCTUnwrap(page?.host()))/list?text=Soup"))
        coordinator.share(URLRequest(url: url))
        XCTAssertNil(coordinator.pendingShare)
        try await Task.sleep(for: .seconds(1))
        XCTAssertEqual(webView.url, page)
    }

    /// The pool's view on a copy gives way to a new one, so the share's own gate decides.
    func testTheComputerAnsweringAShareReplacesAViewOnItsCopy() async throws {
        try await waitOutTheLaunchSweep()
        let (app, _) = try await guestApp()
        let (first, coordinator) = WebViewPool.shared.webView(for: app)
        addTeardownBlock { @MainActor in WebViewPool.shared.discard(app.id) }
        coordinator.pretend(gate: .copy)
        WebViewPool.shared.share(URLRequest(url: app.startURL), to: app)
        let (second, new) = WebViewPool.shared.webView(for: app)
        XCTAssertFalse(first === second, "a share waited in a view on its copy")
        XCTAssertFalse(new === coordinator)
        XCTAssertNotNil(new.pendingShare)
    }

    /// The gate giving way to the copy takes the share with it, before the copy can open, so
    /// the copy never sees it.
    func testAShareGoesBeforeACopyOpens() async throws {
        let (coordinator, webView) = try await liveBeforeACopy()
        let live = webView.url
        coordinator.share(URLRequest(url: try XCTUnwrap(URL(string: "https://\(try XCTUnwrap(live?.host()))/share?text=Soup"))))
        XCTAssertNotNil(coordinator.pendingShare)
        coordinator.hasLoadedOnce = false
        for _ in 0..<3 { coordinator.webView(webView, didFailProvisionalNavigation: nil, withError: URLError(.cannotConnectToHost)) }
        XCTAssertNil(coordinator.pendingShare, "the share outlived its first failure")
        for _ in 0..<100 where !(coordinator.copyMade != nil && coordinator.hasLoadedOnce) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNotNil(coordinator.copyMade)
        XCTAssertFalse(webView.url?.query()?.contains("Soup") == true, "the copy got the share")
    }

    /// A share that fails as the first load of a page, with nothing loaded before it, is gone for
    /// good: the copy that follows doesn't keep its address, and neither does the live page that
    /// comes after the copy.
    func testAFailedShareNeverComesBackWithACopy() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        let (coordinator, webView, _) = page(of: app, through: node)
        addTeardownBlock { @MainActor in coordinator.stop() }
        let refusing = FakeNodeProxy()
        try await refusing.start()
        addTeardownBlock { refusing.stop() }
        node.front.setUpstream(.init(host: "127.0.0.1", port: refusing.port, username: refusing.username, password: refusing.password))
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        node.pretend(readyWith: StubProtocol.session())
        let record = NavigationStarts(for: coordinator)
        webView.navigationDelegate = record
        let share = try XCTUnwrap(URL(string: "https://\(appHost)/share?text=Soup"))
        coordinator.share(URLRequest(url: share))
        coordinator.openGate()
        for _ in 0..<150 where !(coordinator.copyMade != nil && coordinator.hasLoadedOnce) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNotNil(coordinator.copyMade, "no copy")
        XCTAssertNil(coordinator.pendingShare)
        // The computer answers.
        let answering = FakeNodeProxy()
        answering.accepts = true
        try await answering.start()
        addTeardownBlock { answering.stop() }
        node.front.setUpstream(.init(host: "127.0.0.1", port: answering.port, username: answering.username, password: answering.password))
        coordinator.reload()
        for _ in 0..<100 where coordinator.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(coordinator.copyMade, "the copy didn't go live")
        try await Task.sleep(for: .seconds(1))
        XCTAssertEqual(record.requested.filter { $0 == share }.count, 1, "\(record.requested)")
        XCTAssertNotEqual(record.requested.last, share, "\(record.requested)")
        XCTAssertNotEqual(webView.url, share)
    }

    /// Moves the copy's page to a document of its own, at a blob address, and marks it from
    /// outside, so only that document has the mark, not a load of it again.
    private func openOwnDocument(in webView: WKWebView) async throws {
        _ = try await run("location.href = URL.createObjectURL(new Blob(['<p>Report</p>'], { type: 'text/html' })); return ''", in: webView)
        try await waitForPage(in: webView) { $0.scheme == "blob" }
        _ = try await run("window.kept = 'yes'; return ''", in: webView)
    }

    /// The app answers: Try Again over the copy hands over to the live app, whose computer
    /// takes the connection and never answers.
    private func goLive(_ coordinator: WebCoordinator, through node: MembershipNode) async throws {
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        node.pretend(readyWith: StubProtocol.session())
        coordinator.reload()
        for _ in 0..<100 where coordinator.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(coordinator.copyMade, "the copy didn't go live")
    }

    /// Marks the page on screen, takes `step`, Back or Forward, and checks that WebKit
    /// brought back no document marked `kept`, and that the page on screen stayed.
    private func stepGoesNowhere(in webView: WKWebView, _ step: () -> Void, _ message: String) async throws {
        _ = try await run("window.here = 'yes'; return ''", in: webView)
        step()
        try await Task.sleep(for: .seconds(1.5))
        let kept = try await run("return String(window.kept)", in: webView)
        XCTAssertNotEqual(kept, "yes", message)
        let here = try await run("return String(window.here)", in: webView)
        XCTAssertEqual(here, "yes", "the page on screen went")
    }

    /// Opens live pages of the app at /home, then /notes, `body`, marks both `kept`, and opens
    /// the copy over /notes: from a link tapped in the page that couldn't reach the computer,
    /// or as when the computer answers and the app's pages don't load. `script` runs in the
    /// live page as WebKit asks about, or starts, the opening's first load, and `act` with it.
    /// Then either the copy's page shows, or the live page stays live with no pill: the live
    /// page never runs under the pill or at the copy's address. Past the bound, the live page
    /// is still there, or, gone after all, loads again. Returns whether the copy opened.
    @discardableResult
    private func copyOpens(over body: String, tapped: Bool, running script: String, _ moment: LoadStarts.Moment = .asked,
                           holdingFinish: Duration? = nil,
                           act: @escaping @MainActor (WebCoordinator, WKWebView) -> Void = { _, _ in })
        async throws -> (webView: WKWebView, opened: Bool) {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        try saveCopy(withList, in: .shared, id: app.dataStoreID)
        let (coordinator, webView, _) = page(of: app, through: node)
        addTeardownBlock { @MainActor in coordinator.stop() }
        try await simulateLive("/home", "<p>Home</p>", in: webView)
        _ = try await run("window.kept = 'yes'; return ''", in: webView)
        try await simulateLive("/notes", body + "<a id='away' href='/elsewhere'></a>", in: webView)
        _ = try await run("window.kept = 'yes'; return ''", in: webView)
        coordinator.pretend(gate: .ready)
        if tapped {
            _ = try await run("document.getElementById('away').click(); return ''", in: webView)
            try await Task.sleep(for: .milliseconds(300))
        }
        let starts = LoadStarts(running: "\(script); String(window.kept)", moment, holdingFinish: holdingFinish,
                                for: coordinator) { act(coordinator, webView) }
        webView.navigationDelegate = starts
        if tapped {
            coordinator.webView(webView, didFailProvisionalNavigation: nil, withError: URLError(.cannotConnectToHost))
        } else {
            coordinator.hasLoadedOnce = false
            for _ in 0..<3 { coordinator.webView(webView, didFailProvisionalNavigation: nil, withError: URLError(.cannotConnectToHost)) }
        }
        for _ in 0..<5000 where coordinator.copyOpening == nil && coordinator.copyMade == nil {
            try await Task.sleep(for: .milliseconds(1))
        }
        let opened = await coordinator.copyOpening?.value ?? (coordinator.copyMade != nil)
        if opened {
            XCTAssertFalse(coordinator.hasLoadedOnce, "the page took touches as the copy's first page came")
            XCTAssertFalse(webView.allowsBackForwardNavigationGestures, "a swipe could step as the copy's first page came")
        }
        for _ in 0..<400 where starts.ranIn == nil { try await Task.sleep(for: .milliseconds(10)) }
        // As WebKit asks, the page there is still the live one. Once the load has started, it
        // can be the empty page already.
        if moment == .asked {
            XCTAssertEqual(starts.ranIn, "yes", "the live page had gone")
        } else {
            XCTAssertNotNil(starts.ranIn, "the script didn't run")
        }
        XCTAssertFalse(starts.ranUnderPill, "the live page ran under the pill")
        webView.navigationDelegate = coordinator
        withExtendedLifetime(starts) {}
        if opened {
            try await waitForPage(in: webView) { $0.path == "/" }
            let kept = try await run("return String(window.kept)", in: webView)
            XCTAssertNotEqual(kept, "yes", "the live page stayed at the copy's address")
            XCTAssertTrue(webView.allowsBackForwardNavigationGestures, "swipes stayed off")
            for _ in 0..<200 where !coordinator.pageShows { try await Task.sleep(for: .milliseconds(10)) }
            XCTAssertTrue(coordinator.pageShows, "the cover stayed over the copy's page")
        } else {
            XCTAssertNil(coordinator.copyMade, "the pill over the live page")
            try await Task.sleep(for: WebCoordinator.clearingWait)
            if try await run("return String(window.kept)", in: webView) == "yes" {
                if tapped { XCTAssertTrue(coordinator.pageShows, "the live page went, or stayed under the cover") }
            } else {
                XCTAssertFalse(coordinator.hasLoadedOnce, "the empty page passed for the live one")
                XCTAssertNotEqual(coordinator.gate, .ready, "the empty page stayed, with nothing on its way")
            }
        }
        return (webView, opened)
    }

    /// The guest's app open in Ovenlight's own screen for it, in a window that stays up, its
    /// live page loaded: the page, its coordinator, and the window.
    private func openScreen(body: String) async throws -> (WKWebView, WebCoordinator, UIWindow, MembershipNode) {
        try await waitOutTheLaunchSweep()
        // The handle's tip, due on a new install, would sit over the page's top once it loads.
        // TipKit takes the close a moment later: a screen that opens first shows the tip.
        ChromeTip().invalidate(reason: .actionPerformed)
        func closed() -> Bool { if case .invalidated = ChromeTip().status { true } else { false } }
        for _ in 0..<50 where !closed() { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(closed(), "the handle's tip is still due")
        let (guest, node) = try await guestApp()
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let app = try XCTUnwrap(registry.addShared(name: guest.name, host: appHost, slug: "recipes", membershipID: try XCTUnwrap(guest.membershipID),
                                                   sharedBy: "Riley", dataStoreID: guest.dataStoreID))
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIHostingController(rootView: AppHostView(app: app, onClose: {}, onLeave: {})
            .environmentObject(registry)
            .environmentObject(NodeManager.shared)
            .environmentObject(LockManager()))
        window.makeKeyAndVisible()
        addTeardownBlock { @MainActor in
            window.isHidden = true
            WebViewPool.shared.discard(app.id)
        }
        let (webView, coordinator) = WebViewPool.shared.webView(for: app)
        for _ in 0..<50 where webView.window == nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNotNil(webView.window, "the page isn't in the screen")
        try await simulateLive("/", body, in: webView)
        coordinator.pretend(gate: .ready)
        coordinator.hasLoadedOnce = true
        return (webView, coordinator, window, node)
    }

    /// The node's own screen over a loaded live page ends the page's typing: its keyboard goes,
    /// and keys reach nothing under the screen. Nor does the page raise anything under it
    /// (`nodeCovered`, testThePageUnderTheNodesScreenRaisesNothing), until it goes.
    func testTheNodesScreenEndsTheTypingInThePageItCovers() async throws {
        let (webView, coordinator, _, node) = try await openScreen(body: "<input id='f'>")
        addTeardownBlock { @MainActor in node.pretend(.stop) }
        func focused() async throws -> String {
            try await webView.evaluateJavaScript("String(document.hasFocus() && document.activeElement.id)") as? String ?? ""
        }
        webView.becomeFirstResponder()
        _ = try await webView.evaluateJavaScript("document.getElementById('f').focus(); 1")
        for _ in 0..<30 where try await focused() != "f" { try await Task.sleep(for: .milliseconds(100)) }
        let typing = try await focused()
        XCTAssertEqual(typing, "f", "the field didn't take focus")
        XCTAssertFalse(coordinator.nodeCovered, "covered before the node's screen")
        node.pretend(.error(ConnectionCopy.stuck))
        for _ in 0..<30 where try await focused() == "f" { try await Task.sleep(for: .milliseconds(100)) }
        let covered = try await focused()
        XCTAssertNotEqual(covered, "f", "the page under the node's screen kept its field")
        XCTAssertTrue(coordinator.nodeCovered, "the page under the node's screen may raise its dialogs")
        node.pretend(readyWith: StubProtocol.session())
        for _ in 0..<30 where coordinator.nodeCovered { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(coordinator.nodeCovered, "still covered once the node's screen went")
    }

    /// The chrome's Can't reach alert closes once a call reaches the computer, rather than
    /// staying up with a Try Again that does nothing.
    func testTheCantReachAlertClosesOnceTheCallsRecover() async throws {
        let (_, coordinator, window, node) = try await openScreen(body: "<p>Recipes</p>")
        computerAway(node)
        coordinator.called(reached: false)
        for _ in 0..<60 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(coordinator.calls.failing)
        func find(_ object: NSObject, _ matches: (String) -> Bool) -> NSObject? {
            if object.isAccessibilityElement, matches(object.accessibilityLabel ?? "") { return object }
            for element in object.accessibilityElements ?? [] { if let element = element as? NSObject, let found = find(element, matches) { return found } }
            for view in (object as? UIView)?.subviews ?? [] { if let found = find(view, matches) { return found } }
            return nil
        }
        // The chrome is tucked away: the handle, tapped, brings the capsule and its label out.
        let words = ConnectionCopy.cantReachComputer(owner: "Riley")
        for _ in 0..<50 where find(window, { $0.hasSuffix("Show App Menu") }) == nil { try await Task.sleep(for: .milliseconds(100)) }
        let handle = try XCTUnwrap(find(window) { $0.hasSuffix("Show App Menu") }, "the handle isn't in the screen")
        XCTAssertTrue(handle.accessibilityActivate())
        for _ in 0..<50 where find(window, { $0 == words }) == nil { try await Task.sleep(for: .milliseconds(100)) }
        let label = try XCTUnwrap(find(window) { $0 == words }, "Can't reach isn't in the chrome")
        XCTAssertTrue(label.accessibilityActivate(), "the label didn't take the tap")
        for _ in 0..<100 where window.rootViewController?.presentedViewController == nil { try await Task.sleep(for: .milliseconds(100)) }
        let alert = try XCTUnwrap(window.rootViewController?.presentedViewController as? UIAlertController, "the alert didn't come up")
        XCTAssertEqual(alert.title, ConnectionCopy.cantReach("Recipe Box"))
        computerBack(node)
        coordinator.called(reached: true)
        for _ in 0..<50 where window.rootViewController?.presentedViewController != nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNil(window.rootViewController?.presentedViewController, "the alert stayed up after the calls recovered")
    }

    /// A copy held for what the person typed says so: its label and the handle's tag offer to go
    /// live, VoiceOver hears it once however many probes keep it, and tapping the label asks
    /// first, as it does while Not saved shows over the offer. Not Now keeps the copy and the
    /// text, and Go Live goes live at once. The offer
    /// and its alert end at a probe that can't reach the computer. A copy whose text the
    /// person clears goes live at the next probe.
    func testAHeldCopyOffersLive() async throws {
        let (webView, coordinator, window, node) = try await openScreen(body: "<p>Recipes</p>")
        addTeardownBlock { StubProtocol.answers = [:] }
        func find(_ object: NSObject, _ matches: (String) -> Bool) -> NSObject? {
            if object.isAccessibilityElement, matches(object.accessibilityLabel ?? "") { return object }
            for element in object.accessibilityElements ?? [] { if let element = element as? NSObject, let found = find(element, matches) { return found } }
            for view in (object as? UIView)?.subviews ?? [] { if let found = find(view, matches) { return found } }
            return nil
        }
        func alert() -> UIAlertController? { window.rootViewController?.presentedViewController as? UIAlertController }
        // As a tap on the button does: the alert goes and its action runs.
        func press(_ title: String) async throws {
            let shown = try XCTUnwrap(alert(), "no alert to press \(title) in")
            let action = try XCTUnwrap(shown.actions.first { $0.title == title }, "no \(title)")
            shown.perform(NSSelectorFromString("_dismissWithAction:"), with: action)
            for _ in 0..<50 where alert() != nil { try await Task.sleep(for: .milliseconds(100)) }
            XCTAssertNil(alert(), "the alert stayed up after \(title)")
        }
        var offers = 0
        let watching = coordinator.$offersLive.sink { if $0 { offers += 1 } }
        defer { watching.cancel() }
        func typeAndWaitForTheOffer() async throws {
            _ = try await run("document.body.insertAdjacentHTML('beforeend', '<input id=\"note\">'); return ''", in: webView)
            try await type("milk", into: "note", in: webView)
            _ = try await run("document.activeElement.blur(); return ''", in: webView)
            coordinator.lastTouch = .now - WebCoordinator.touchHolds - 1
            computerBack(node)
            coordinator.pageAppeared()
            for _ in 0..<100 where !coordinator.offersLive { try await Task.sleep(for: .milliseconds(50)) }
            XCTAssertTrue(coordinator.offersLive, "the held copy doesn't offer to go live")
        }

        try await showDownAppsCopy(coordinator, in: webView)
        try await typeAndWaitForTheOffer()
        // Another probe keeps the copy, and the offer, unsaid again.
        try await Task.sleep(for: .seconds(AppLoadGate.quietRetryInterval + 1))
        XCTAssertNotNil(coordinator.copyMade, "the held copy went live")
        XCTAssertEqual(offers, 1, "the offer came more than once")
        // The handle's tag, then the capsule's label, as each says the offer or Not saved over it.
        func ask(_ words: String = ConnectionCopy.canGoLive("Recipe Box"), tag shortTag: String = ConnectionCopy.canGoLiveTag) async throws {
            let tag = "\(shortTag). Show App Menu"
            for _ in 0..<50 where find(window, { $0 == words || $0 == tag }) == nil { try await Task.sleep(for: .milliseconds(100)) }
            if find(window, { $0 == words }) == nil {
                let handle = try XCTUnwrap(find(window) { $0 == tag }, "the handle doesn't offer to go live")
                XCTAssertTrue(handle.accessibilityActivate())
            }
            for _ in 0..<50 where find(window, { $0 == words }) == nil { try await Task.sleep(for: .milliseconds(100)) }
            let label = try XCTUnwrap(find(window) { $0 == words }, "the label doesn't offer to go live")
            XCTAssertEqual(label.accessibilityHint, ConnectionCopy.aboutGoLive)
            XCTAssertTrue(label.accessibilityActivate(), "the label didn't take the tap")
            for _ in 0..<100 where alert()?.isBeingPresented != false { try await Task.sleep(for: .milliseconds(100)) }
            let shown = try XCTUnwrap(alert(), "the alert didn't come up")
            XCTAssertEqual(shown.title, ConnectionCopy.goLiveTitle)
            XCTAssertEqual(shown.message, ConnectionCopy.goLiveDetail("Recipe Box"))
            XCTAssertEqual(Set(shown.actions.map(\.title)), [ConnectionCopy.notNow, ConnectionCopy.goLive])
        }
        try await ask()
        try await press(ConnectionCopy.notNow)
        // A new look, as a return to the page starts: a down app's copy looks only for a while.
        coordinator.pageAppeared()
        try await Task.sleep(for: .seconds(AppLoadGate.quietRetryInterval + 1))
        XCTAssertNotNil(coordinator.copyMade, "Not Now went live")
        let kept = try await run("return document.getElementById('note')?.value ?? ''", in: webView)
        XCTAssertEqual(kept, "milk", "Not Now lost what was typed")
        // A change the copy turns down says Not saved over the offer, and tapped, still asks to go live.
        _ = try await run("await fetch('/api/items', { method: 'POST', body: '{}' }).catch(() => {}); return ''", in: webView)
        for _ in 0..<40 where coordinator.refusedWrites == 0 { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertEqual(coordinator.refusedWrites, 1, "the change turned down didn't say Not saved")
        try await ask(ConnectionCopy.notSaved, tag: ConnectionCopy.notSavedTag)
        try await press(ConnectionCopy.notNow)
        try await ask()
        try await press(ConnectionCopy.goLive)
        for _ in 0..<60 where coordinator.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(coordinator.copyMade, "Go Live didn't go live")
        XCTAssertFalse(coordinator.offersLive, "the live page still offers to go live")

        // A copy again, whose text the person clears.
        StubProtocol.answers = [:]
        try await showDownAppsCopy(coordinator, in: webView)
        try await typeAndWaitForTheOffer()
        // Its computer goes again: the offer ends at the next probe, and its alert with it.
        try await ask()
        computerAway(node)
        coordinator.pageAppeared()
        for _ in 0..<130 where coordinator.offersLive { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertFalse(coordinator.offersLive, "the copy still offers to go live with its computer gone")
        for _ in 0..<50 where alert() != nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNil(alert(), "Go Live stayed up with the computer gone")
        XCTAssertNotNil(coordinator.copyMade, "the copy went")
        computerBack(node)
        coordinator.pageAppeared()
        for _ in 0..<100 where !coordinator.offersLive { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertTrue(coordinator.offersLive, "the copy doesn't offer to go live with its computer back")
        try await clear("note", in: webView)
        for _ in 0..<130 where coordinator.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(coordinator.copyMade, "the copy didn't go live once the person cleared what they typed")
        XCTAssertEqual(offers, 3)
    }

    /// As a copy first shows, the handle says when it was saved in full for four seconds, then
    /// its short tag. Looking and Not saved keep their own tags.
    func testACopysTagSpellsItselfOutAtFirst() async throws {
        let (webView, coordinator, window, _) = try await openScreen(body: "<p>Recipes</p>")
        try await showDownAppsCopy(coordinator, in: webView)
        let made = try XCTUnwrap(coordinator.copyMade)
        let shown = ContinuousClock.now
        func handle() -> String? {
            func find(_ object: NSObject) -> String? {
                if object.isAccessibilityElement, let label = object.accessibilityLabel, label.hasSuffix("Show App Menu") { return label }
                for element in object.accessibilityElements ?? [] { if let element = element as? NSObject, let found = find(element) { return found } }
                for view in (object as? UIView)?.subviews ?? [] { if let found = find(view) { return found } }
                return nil
            }
            return find(window)
        }
        let full = "\(ConnectionCopy.copyFrom(made)). Show App Menu", short = "\(ConnectionCopy.copyTag(made)). Show App Menu"
        for _ in 0..<20 where handle() != full { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(handle(), full, "the handle didn't spell the copy out")
        try await Task.sleep(until: shown + .milliseconds(2500))
        XCTAssertEqual(handle(), full, "the full label went too soon")
        for _ in 0..<40 where handle() != short { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(handle(), short, "the handle kept the full label")
        XCTAssertLessThan(ContinuousClock.now - shown, .seconds(6))
        XCTAssertEqual(CopyLabel(made: made, owner: nil, looking: true, notSaved: false, spelledOut: true).handleTag, ConnectionCopy.lookingTag)
        XCTAssertEqual(CopyLabel(made: made, owner: nil, looking: false, notSaved: true, spelledOut: true).handleTag, ConnectionCopy.notSavedTag)
        XCTAssertEqual(CopyLabel(made: made, owner: nil, looking: false, notSaved: false, canGoLive: "Recipe Box", spelledOut: true).handleTag,
                       ConnectionCopy.canGoLiveTag)
    }

    /// Loads a live page of the app at `path`, as its computer would answer.
    private func simulateLive(_ path: String, _ body: String, in webView: WKWebView) async throws {
        webView.loadSimulatedRequest(URLRequest(url: URL(string: "https://\(appHost)\(path)")!), responseHTML: body)
        try await waitForPage(in: webView) { $0.path == path }
    }

    /// A live page's check that its computer is still there ends once the page closes to the
    /// launcher: off screen it would swap the page the pool keeps for its copy. Opening the
    /// app again starts a new one.
    func testALiveCheckEndsOffScreen() async throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        defer { CopyStore.shared.remove(app.dataStoreID) }
        let (coordinator, webView, holder) = page(of: app, through: MembershipNode(id: "keep-warm-session-test") { nil })
        defer { coordinator.stop() }
        coordinator.pretend(gate: .ready)
        coordinator.hasLoadedOnce = true
        coordinator.appeared()
        let check = try XCTUnwrap(coordinator.liveCheck)
        let ended = OSAllocatedUnfairLock(initialState: false)
        Task { await check.value; ended.withLock { $0 = true } }
        // Its node isn't up, which the check gives 30 seconds.
        try await Task.sleep(for: .seconds(1.5))
        XCTAssertFalse(ended.withLock { $0 }, "the check ended on screen")
        webView.removeFromSuperview()
        for _ in 0..<30 where !ended.withLock({ $0 }) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(ended.withLock { $0 }, "the check ran on off screen")
        holder.addSubview(webView)
        coordinator.appeared()
        XCTAssertNotEqual(coordinator.liveCheck, check, "opened again, the page doesn't check")
    }

    /// A live page's calls that stop reaching its computer say so, once a look a few seconds on
    /// still can't reach it, and a call that reaches it clears that at once, for VoiceOver to
    /// say the app is live again. Try Again looks at once. Before the page has loaded, the gate
    /// says Can't Reach itself.
    func testALivePagesCallsThatCantReachItsComputerSaySo() async throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        let (coordinator, _, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        coordinator.called(reached: false)
        XCTAssertEqual(coordinator.calls, CallWatch(), "a miss before the path answered")
        coordinator.pretend(gate: .ready)
        coordinator.called(reached: false)
        XCTAssertEqual(coordinator.calls, CallWatch(), "a miss before the page loaded")
        coordinator.hasLoadedOnce = true
        coordinator.pretend(gate: .probing)
        coordinator.called(reached: false)
        XCTAssertEqual(coordinator.calls, CallWatch(), "a miss while Reload checks the path")
        coordinator.pretend(gate: .ready)
        computerAway(node)
        // The redraws, and those that came with Can't reach: the page's own, such as its colors
        // arriving, may come too.
        let redraws = OSAllocatedUnfairLock(initialState: 0)
        let shows = OSAllocatedUnfairLock(initialState: 0)
        let watching = coordinator.objectWillChange.sink { _ in
            redraws.withLock { $0 += 1 }
            let failing = coordinator.calls.failing
            Task { @MainActor in if coordinator.calls.failing != failing { shows.withLock { $0 += 1 } } }
        }
        coordinator.called(reached: false)
        XCTAssertNotNil(coordinator.calls.missedSince)
        XCTAssertFalse(coordinator.calls.failing, "one call that missed")
        for _ in 0..<60 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(coordinator.calls.failing)
        await Task.yield()
        XCTAssertGreaterThanOrEqual(shows.withLock { $0 }, 1, "Can't reach came without a redraw")
        // Only what the chrome shows redraws the page: a look that still can't reach it doesn't.
        redraws.withLock { $0 = 0 }
        try await Task.sleep(for: .seconds(CallWatch.confirm + 1))
        watching.cancel()
        XCTAssertEqual(redraws.withLock { $0 }, 0, "a look that still missed redrew the page")
        let back = coordinator.backLive
        coordinator.called(reached: true)
        XCTAssertFalse(coordinator.calls.failing)
        XCTAssertNil(coordinator.calls.missedSince)
        XCTAssertEqual(coordinator.backLive, back + 1)
        XCTAssertTrue(coordinator.liveAgain, "back live, and nothing on screen said so")
        XCTAssertNil(coordinator.notice, "said in the label's spot, with no notice at the bottom")
        try await Task.sleep(for: .seconds(2.5))
        XCTAssertTrue(coordinator.liveAgain, "Live again went before three seconds")
        for _ in 0..<20 where coordinator.liveAgain { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(coordinator.liveAgain, "Live again stayed past three seconds")

        try await Task.sleep(for: .seconds(CallWatch.confirm))
        coordinator.called(reached: false)
        for _ in 0..<60 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(100)) }
        computerBack(node)
        coordinator.tryCallsAgain()
        XCTAssertTrue(coordinator.calls.looking)
        for _ in 0..<30 where coordinator.calls.missedSince != nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(coordinator.calls.failing, "Try Again reached the computer")
        XCTAssertFalse(coordinator.calls.looking)
        XCTAssertNil(coordinator.calls.missedSince)
        XCTAssertEqual(coordinator.backLive, back + 2)
    }

    /// The look after a call that missed gives the phone's own node time to come up, as the
    /// check on a page's return does: a node starting or connecting isn't a computer that
    /// doesn't answer, and sign-in and approval have their own screens. Through a ready node,
    /// the computer not answering says so.
    func testALivePagesCallsWaitForItsNodeBeforeSayingItCantReach() async throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        let (coordinator, _, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        coordinator.pretend(gate: .ready)
        coordinator.hasLoadedOnce = true
        node.pretend(.start)
        coordinator.called(reached: false)
        try await Task.sleep(for: .seconds(5))
        XCTAssertFalse(coordinator.calls.failing, "a node coming up isn't a computer that doesn't answer")
        node.pretend(.backend(state: "NeedsMachineAuth", authURL: nil))
        for _ in 0..<40 where coordinator.calls.missedSince != nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(coordinator.calls, CallWatch(), "approval has its own screen")
        computerAway(node)
        coordinator.called(reached: false)
        for _ in 0..<60 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(coordinator.calls.failing, "a ready node's computer that doesn't answer")
    }

    /// A page off screen counts no miss, and one that leaves the screen before a look confirms
    /// its miss drops it, so its return doesn't start on a miss from before. One that leaves
    /// while it says Can't reach comes back saying nothing until a look, which says it again
    /// while the computer is still away, and clears it quietly once the computer answers, since
    /// that visit never heard it fail.
    func testACallThatMissedAwayFromThePageWaitsForItsReturn() async throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        let (coordinator, webView, holder) = page(of: app, through: node)
        defer { coordinator.stop() }
        coordinator.pretend(gate: .ready)
        coordinator.hasLoadedOnce = true
        computerAway(node)
        webView.removeFromSuperview()
        coordinator.called(reached: false)
        XCTAssertEqual(coordinator.calls, CallWatch(), "a miss off screen")
        holder.addSubview(webView)
        coordinator.called(reached: false)
        XCTAssertNotNil(coordinator.calls.missedSince)
        webView.removeFromSuperview()
        for _ in 0..<50 where coordinator.calls.missedSince != nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(coordinator.calls, CallWatch(), "the look stopped off screen and kept the miss")

        holder.addSubview(webView)
        coordinator.called(reached: false)
        for _ in 0..<60 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(coordinator.calls.failing)
        webView.removeFromSuperview()
        for _ in 0..<50 where coordinator.calls.failing { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(coordinator.calls.failing, "off screen, it still says Can't reach")
        XCTAssertNotNil(coordinator.calls.missedSince, "off screen, it forgot the computer didn't answer")
        let back = coordinator.backLive
        holder.addSubview(webView)
        coordinator.appeared()
        XCTAssertFalse(coordinator.calls.failing, "back on screen before a look")
        for _ in 0..<50 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(coordinator.calls.failing, "the look on return, still missing, said nothing")

        webView.removeFromSuperview()
        for _ in 0..<50 where coordinator.calls.failing { try await Task.sleep(for: .milliseconds(100)) }
        computerBack(node)
        holder.addSubview(webView)
        coordinator.appeared()
        for _ in 0..<50 where coordinator.calls.missedSince != nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNil(coordinator.calls.missedSince, "the look on return didn't reach the computer")
        XCTAssertEqual(coordinator.backLive, back, "live again, for a failure this visit never heard")
    }

    /// A copy shown because the app on its computer isn't responding, down or with pages that
    /// don't load, doesn't look for the computer by itself, since the computer answers. Opened
    /// again, it looks once, as Try Again over it does, and as the error screen it stands in
    /// for tried again.
    func testACopyOfADownAppLooksAgainWhenReopened() async throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        defer { CopyStore.shared.remove(app.dataStoreID) }
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let (coordinator, webView, holder) = page(of: app, through: node)
        defer { coordinator.stop() }
        // The probe answered, and neither the first page nor the two tries after it could
        // connect, as WebKit reports it.
        for _ in 0..<3 { coordinator.webView(webView, didFailProvisionalNavigation: nil, withError: URLError(.cannotConnectToHost)) }
        for _ in 0..<100 where !coordinator.hasLoadedOnce { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNotNil(coordinator.copyMade, "no copy")
        XCTAssertTrue(coordinator.hasLoadedOnce, "the copy's page didn't load")
        XCTAssertFalse(coordinator.copyLooksForLive)
        let shown = coordinator.gateTask
        webView.removeFromSuperview()
        holder.addSubview(webView)
        coordinator.appeared()
        XCTAssertNotEqual(coordinator.gateTask, shown, "opened again, the copy doesn't look for its computer")
    }

    /// The probe answered through the node, and the page's own load failed at a front proxy
    /// whose socket iOS reclaimed with no failure to say so. Checking the path again asks the
    /// front proxy too, with no return to the front: a new listener takes its place, and the
    /// page's next load goes through it to the node.
    func testARetriedLoadReplacesAFrontProxyThatStoppedAnswering() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        let computer = FakeNodeProxy()
        try await computer.start()
        addTeardownBlock { computer.stop() }
        node.front.setUpstream(.init(host: "127.0.0.1", port: computer.port, username: computer.username, password: computer.password))
        let (coordinator, webView, _) = page(of: app, through: node)
        addTeardownBlock { @MainActor in coordinator.stop() }
        let before = try XCTUnwrap(node.front.proxy(for: app.id))
        try await node.front.pretendReclaimed()
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8))]
        node.pretend(readyWith: StubProtocol.session())
        coordinator.pretend(gate: .ready)
        coordinator.webView(webView, didFailProvisionalNavigation: nil, withError: URLError(.cannotConnectToHost))
        for _ in 0..<100 where computer.connects.isEmpty { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNotEqual(node.front.proxy(for: app.id)?.port, before.port, "the listener that stopped answering stayed")
        XCTAssertEqual(computer.connects.first, "\(appHost):443", "the page's next load didn't reach the node")
    }

    /// A live page's calls that miss because the owner stopped sharing the app, which its
    /// computer answers as "not invited", take the app away as the load gate does, rather
    /// than counting the computer reached and leaving a page whose calls all fail. Calls that
    /// were failing aren't said to be live again as it goes.
    func testALivePagesLookThatFindsTheShareEndedTakesTheAppAway() async throws {
        let (app, node, _) = try samsPhone(withCopy: false)
        let registry = try XCTUnwrap(GuestManager.shared.registry)
        let (coordinator, _, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        coordinator.pretend(gate: .ready)
        coordinator.hasLoadedOnce = true
        computerAway(node)
        coordinator.called(reached: false)
        for _ in 0..<60 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(coordinator.calls.failing, "the calls weren't failing")
        let back = coordinator.backLive
        StubProtocol.answers = ["/__ovenlight/whoami": (403, [ConnectorError.header: "not_invited"], Data())]
        node.pretend(readyWith: StubProtocol.session())
        for _ in 0..<100 where registry.apps.contains(where: { $0.id == app.id }) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(registry.apps.contains { $0.id == app.id }, "the look counted an unshared app's computer as reached")
        XCTAssertEqual(coordinator.backLive, back, "the app taken away was said to be live again")
    }

    /// Until an invite's claim lands, its computer answers that this iPhone isn't invited: a
    /// live page's look that hears so keeps the app and its Can't reach, rather than counting
    /// the computer reached.
    func testALivePagesLookWhileItsInviteIsBeingClaimedKeepsCantReach() async throws {
        let (app, node, _) = try samsPhone(withCopy: false)
        let registry = try XCTUnwrap(GuestManager.shared.registry)
        let nodes = NodeManager.shared
        var membership = try XCTUnwrap(nodes.memberships[try XCTUnwrap(app.membershipID)])
        var claim = PendingClaim(invite: InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: "tskey-2", owner: "Riley",
                                                    app: "recipes", invite: UUID().uuidString, host: appHost, name: "Recipe Box", to: "Sam"))
        // Its claim, resumed by the look's answer, waits for another name rather than going out.
        claim.nameTaken = true
        membership.pendingClaims = [claim]
        nodes.memberships.upsert(membership)
        XCTAssertTrue(GuestManager.shared.isClaiming(app))
        let (coordinator, _, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        coordinator.pretend(gate: .ready)
        coordinator.hasLoadedOnce = true
        computerAway(node)
        coordinator.called(reached: false)
        for _ in 0..<60 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(coordinator.calls.failing, "the calls weren't failing")
        let back = coordinator.backLive
        StubProtocol.answers = ["/__ovenlight/whoami": (403, [ConnectorError.header: "not_invited"], Data())]
        StubProtocol.seen = []
        node.pretend(readyWith: StubProtocol.session())
        // Two looks heard, so the first one's answer was taken.
        func looks() -> Int { StubProtocol.seen.filter { $0.url?.path == "/__ovenlight/whoami" }.count }
        for _ in 0..<150 where looks() < 2 { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertGreaterThanOrEqual(looks(), 2, "the look didn't ask again")
        XCTAssertTrue(registry.apps.contains { $0.id == app.id }, "the app being claimed was taken away")
        XCTAssertTrue(coordinator.calls.failing, "the calls were counted reached")
        XCTAssertEqual(coordinator.backLive, back, "the page was said to be live again")
    }

    /// A computer listed offline by a map poll that ended: the node, out of its poll for a
    /// minute in front, restarts, and the app behind Can't Reach opens through the fresh node
    /// with no Try Again.
    func testAComputerListedOffByAStaleMapOpensOnceTheNodeRestarts() async throws {
        // A guest's app, whose route names its membership's node, which restarts with no network.
        let nodes = NodeManager.shared
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley",
                                app: "recipes", invite: UUID().uuidString, host: appHost, name: "Recipe Box", to: "Sam")
        let membership = Membership(invite: invite)
        nodes.memberships.upsert(membership)
        addTeardownBlock { @MainActor in await nodes.removeGuest(membership.id) }
        let node = try XCTUnwrap(nodes.guests[membership.id])
        var app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!)
        app.membershipID = membership.id
        // Its network has listed a peer online, so its listing one offline is believed.
        UserDefaults.standard.set(true, forKey: "onlineReported.\(membership.id)")
        addTeardownBlock { UserDefaults.standard.removeObject(forKey: "onlineReported.\(membership.id)") }
        node.isInFront = { true }
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        computerAway(node)
        let stale = try XCTUnwrap(TailnetStatus.decode(Data(#"{"BackendState":"Running","Self":{"Online":false},"Peer":{"p0":{"DNSName":"\#(appHost).","Online":false}}}"#.utf8)))
        node.pretend(status: stale)
        let (coordinator, _, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        coordinator.openGate()
        for _ in 0..<50 where coordinator.gate != .unreachable { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(coordinator.gate, .unreachable, "a computer listed offline shows Can't Reach at once")
        for _ in 1...StaleNode.outOfPollLimit { await node.pretend(polled: stale) }
        for _ in 0..<50 where node.state == .ready { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNotEqual(node.state, .ready, "the stale node never restarted")
        // The fresh node starts, and comes up with its computer listed and answering.
        for _ in 0..<100 where !node.isRunning { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(node.isRunning, "the fresh node never started")
        await node.stop()
        computerBack(node)
        for _ in 0..<100 where coordinator.gate != .ready { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(coordinator.gate, .ready, "the app didn't open through the fresh node")
    }

    /// A node retrying is up, with no computer answering yet: an app whose computer its network
    /// lists offline shows Can't Reach at once, rather than after the node's retries, and opens
    /// once the node is ready and the computer answers.
    func testARetryingNodeGivesUpAtOnceForAComputerListedOffline() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        CopyStore.shared.remove(app.dataStoreID)
        let membership = try XCTUnwrap(app.membershipID)
        UserDefaults.standard.set(true, forKey: "onlineReported.\(membership)")
        addTeardownBlock { UserDefaults.standard.removeObject(forKey: "onlineReported.\(membership)") }
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        node.pretend(looked: Discovery.Outcome(answered: [appHost: false]), probed: [appHost])
        XCTAssertTrue(node.state.isRetrying)
        node.pretend(status: try XCTUnwrap(TailnetStatus.decode(Data(
            #"{"BackendState":"Running","Self":{"Online":true},"Peer":{"p0":{"DNSName":"\#(appHost).","Online":false}}}"#.utf8))))
        XCTAssertTrue(node.isListedOffline(appHost))
        let (coordinator, _, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        let start = ContinuousClock.now
        coordinator.openGate()
        for _ in 0..<50 where coordinator.gate != .unreachable { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(coordinator.gate, .unreachable)
        XCTAssertLessThan(ContinuousClock.now - start, .seconds(KeepWarm.nodeWait), "it waited out the node")
        computerBack(node)
        for _ in 0..<100 where coordinator.gate != .ready { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(coordinator.gate, .ready, "the app didn't open once the computer answered")
    }

    /// The same, for an open carrying a share: it keeps the waits it had before, so right after
    /// the open the share still waits, with neither the copy nor Can't Reach.
    func testARetryingNodeKeepsAWaitingShareForAComputerListedOffline() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        let membership = try XCTUnwrap(app.membershipID)
        UserDefaults.standard.set(true, forKey: "onlineReported.\(membership)")
        addTeardownBlock { UserDefaults.standard.removeObject(forKey: "onlineReported.\(membership)") }
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        node.pretend(looked: Discovery.Outcome(answered: [appHost: false]), probed: [appHost])
        XCTAssertTrue(node.state.isRetrying)
        node.pretend(status: try XCTUnwrap(TailnetStatus.decode(Data(
            #"{"BackendState":"Running","Self":{"Online":true},"Peer":{"p0":{"DNSName":"\#(appHost).","Online":false}}}"#.utf8))))
        XCTAssertTrue(node.isListedOffline(appHost))
        let (coordinator, _, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        let share = try XCTUnwrap(URL(string: "https://\(appHost)/share?text=Soup"))
        coordinator.share(URLRequest(url: share))
        coordinator.openGate()
        try await Task.sleep(for: .seconds(1))
        XCTAssertEqual(coordinator.pendingShare?.url, share, "the share went at once")
        XCTAssertNil(coordinator.copyMade)
        XCTAssertNotEqual(coordinator.gate, .unreachable)
    }

    /// A node that failed, short of stuck, won't come back by itself: the app's copy shows at
    /// once, rather than after `nodeWait`, and goes live once the node is back.
    func testAFailedNodeShowsTheCopyAtOnce() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        node.pretend(.error(ConnectionCopy.stopped))
        XCTAssertTrue(node.state.isOff)
        let (coordinator, _, took) = try await openToItsCopy(app, through: node, within: .seconds(KeepWarm.nodeWait + 5))
        XCTAssertLessThan(took, .seconds(KeepWarm.nodeWait), "it waited out the node")
        computerBack(node)
        for _ in 0..<100 where coordinator.copyMade != nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNil(coordinator.copyMade, "the copy didn't go live")
    }

    /// The same, for an open carrying a share: the share still waits right after the open, and
    /// the copy shows only at `nodeWait`, as before.
    func testAFailedNodeKeepsAWaitingShareForItsMoment() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        node.pretend(.error(ConnectionCopy.stopped))
        XCTAssertTrue(node.state.isOff)
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (coordinator, _, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        let share = try XCTUnwrap(URL(string: "https://\(appHost)/share?text=Soup"))
        coordinator.share(URLRequest(url: share))
        let start = ContinuousClock.now
        coordinator.openGate()
        try await Task.sleep(for: .seconds(1))
        XCTAssertEqual(coordinator.pendingShare?.url, share, "the share went at once")
        XCTAssertNil(coordinator.copyMade)
        while coordinator.copyMade == nil, ContinuousClock.now - start < .seconds(KeepWarm.nodeWait + 5) {
            try await Task.sleep(for: .milliseconds(50))
        }
        XCTAssertNotNil(coordinator.copyMade, "no copy at nodeWait")
        XCTAssertGreaterThanOrEqual(ContinuousClock.now - start, .seconds(KeepWarm.nodeWait))
    }

    /// The app's computer answers, and its app too, through `node`.
    private func computerBack(_ node: MembershipNode) {
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        node.pretend(readyWith: StubProtocol.session())
    }

    /// `node` is up, with `answers` from its last look, and the app's computer doesn't answer
    /// through it.
    private func computerAway(_ node: MembershipNode, answering answers: [String: Bool]? = nil, heardNothing: Bool = false) {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [RefusedProtocol.self]
        node.pretend(readyWith: URLSession(configuration: configuration), answering: answers, heardNothing: heardNothing)
    }

    /// A control server that refuses at once, for a node a test restarts: it starts nothing
    /// that leaves the Mac.
    private static let refusingControl = URL(string: "http://127.0.0.1:9")!

    /// Refuses every request, as a node does when the computer is away.
    private final class RefusedProtocol: URLProtocol {
        private static let lock = NSLock()
        private static var _refused = 0
        /// The requests refused so far.
        static var refused: Int { lock.withLock { _refused } }
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func startLoading() {
            Self.lock.withLock { Self._refused += 1 }
            client?.urlProtocol(self, didFailWithError: URLError(.cannotConnectToHost))
        }
        override func stopLoading() {}
    }

    /// `node` is up, with `answers` from its last look, and the app's computer takes each probe
    /// and never answers, until the node's quick session gives up on it (`ComputerSilent`).
    private func computerSilent(_ node: MembershipNode, answering answers: [String: Bool]? = nil) {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [ComputerSilent.self]
        node.pretend(readyWith: URLSession(configuration: configuration), answering: answers)
    }

    /// Fails each request as timed out after `wait`, as the node's quick session
    /// (`MembershipNode.session`) gives up on a computer asleep or a connector paused.
    private final class ComputerSilent: URLProtocol {
        static let wait: TimeInterval = 4
        private static let lock = NSLock()
        private static var _taken = 0
        /// The requests taken so far.
        static var taken: Int { lock.withLock { _taken } }
        private var timer: Timer?
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func startLoading() {
            Self.lock.withLock { Self._taken += 1 }
            // On this thread's run loop, where the client is told.
            timer = Timer.scheduledTimer(timeInterval: Self.wait, target: self, selector: #selector(timedOut), userInfo: nil, repeats: false)
        }
        override func stopLoading() { timer?.invalidate() }
        @objc private func timedOut() { client?.urlProtocol(self, didFailWithError: URLError(.timedOut)) }
    }

    /// When a page first said it can't reach its computer, from the start of a test's return.
    private final class FirstSaid { var at: Duration? }

    /// A live page of `app` through `node`, loaded, with its gate ready, as a return finds it.
    private func livePage(of app: WebApp, through node: MembershipNode, body: String = "<p>Live</p>") async throws -> (WebCoordinator, WKWebView) {
        let (coordinator, webView, _) = page(of: app, through: node)
        addTeardownBlock { @MainActor in coordinator.stop() }
        webView.loadHTMLString(body, baseURL: app.startURL)
        for _ in 0..<50 where !coordinator.hasLoadedOnce { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(coordinator.hasLoadedOnce, "the live page didn't load")
        coordinator.pretend(gate: .ready)
        return (coordinator, webView)
    }

    /// A guest's live page with no copy, back on screen with its computer gone, once its return
    /// check has ended saying it can't reach the computer. With `heardNothing`, no computer has
    /// answered its node since it started, and Try Again restarts it.
    private func cantReachWithNoCopy(heardNothing: Bool = false) async throws -> (WebCoordinator, WKWebView, MembershipNode) {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (app, node) = heardNothing ? try await guestApp(control: Self.refusingControl) : try await guestApp()
        CopyStore.shared.remove(app.dataStoreID)
        computerAway(node, heardNothing: heardNothing)
        let (coordinator, webView) = try await livePage(of: app, through: node)
        coordinator.appeared()
        await (try XCTUnwrap(coordinator.liveCheck, "a page with no copy didn't check on its return")).value
        XCTAssertTrue(coordinator.calls.failing, "a page with no copy didn't say it can't reach its computer")
        return (coordinator, webView, node)
    }

    /// Opens `app`'s page through `node`, with the phone on a network, and returns its
    /// coordinator, once its copy opens, with the probes refused before it and how long it took.
    private func openToItsCopy(_ app: WebApp, through node: MembershipNode, within limit: Duration) async throws
        -> (coordinator: WebCoordinator, probes: Int, took: Duration) {
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (coordinator, _, _) = page(of: app, through: node)
        addTeardownBlock { @MainActor in coordinator.stop() }
        // Counted as the copy opens, before its own looks for the computer.
        let before = RefusedProtocol.refused
        var probes: Int?
        let watch = coordinator.$copyMade.sink { if $0 != nil, probes == nil { probes = RefusedProtocol.refused - before } }
        defer { watch.cancel() }
        let start = ContinuousClock.now
        coordinator.openGate()
        while coordinator.copyMade == nil, ContinuousClock.now - start < limit { try await Task.sleep(for: .milliseconds(50)) }
        let took = ContinuousClock.now - start
        XCTAssertNotNil(coordinator.copyMade, "no copy within \(limit)")
        return (coordinator, try XCTUnwrap(probes), took)
    }

    /// The app's computer missed a moment ago: its copy opens with no probe first, and goes
    /// live once the computer answers.
    func testAnAppWhoseComputerJustMissedOpensItsCopyAtOnce() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        computerAway(node, answering: [appHost: false])
        XCTAssertTrue(node.missedLately(appHost))
        let (coordinator, probes, took) = try await openToItsCopy(app, through: node, within: .seconds(5))
        XCTAssertEqual(probes, 0, "it probed first")
        XCTAssertLessThan(took, .seconds(2))
        computerBack(node)
        for _ in 0..<100 where coordinator.copyMade != nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNil(coordinator.copyMade, "the copy didn't go live")
        XCTAssertEqual(coordinator.gate, .ready)
    }

    /// A miss older than `freshMiss` says nothing now: the app probes its computer before its
    /// copy opens.
    func testAnOldMissStillProbesFirst() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        computerAway(node, answering: [appHost: false])
        node.now = { .now + MembershipNode.freshMiss + .seconds(1) }
        XCTAssertFalse(node.missedLately(appHost))
        let (_, probes, _) = try await openToItsCopy(app, through: node, within: .seconds(15))
        XCTAssertGreaterThanOrEqual(probes, 1, "it opened the copy without a probe")
    }

    /// Nothing known of the computer: the copy opens once the first probe misses, rather than
    /// after `reachTimeout` of them.
    func testACopyOpensAfterTheFirstMissedProbe() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        computerAway(node)
        let (_, probes, took) = try await openToItsCopy(app, through: node, within: .seconds(5))
        XCTAssertEqual(probes, 1)
        XCTAssertLessThan(took, .seconds(AppLoadGate.reachTimeout / 2))
    }

    /// An open carrying a share waits for the computer as before, even one that just missed,
    /// since the copy would drop the share for good: it probes, the share still pending after
    /// a miss, and the share goes once a later probe answers.
    func testAnOpenCarryingAShareStillProbesToItsLimit() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        computerAway(node, answering: [appHost: false])
        XCTAssertTrue(node.missedLately(appHost))
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (coordinator, webView, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        let record = NavigationStarts(for: coordinator)
        webView.navigationDelegate = record
        let share = try XCTUnwrap(URL(string: "https://\(appHost)/share?text=Soup"))
        coordinator.share(URLRequest(url: share))
        let before = RefusedProtocol.refused
        coordinator.openGate()
        for _ in 0..<50 where RefusedProtocol.refused == before { try await Task.sleep(for: .milliseconds(20)) }
        XCTAssertEqual(RefusedProtocol.refused - before, 1, "the open didn't probe first")
        computerBack(node)
        // Past the first miss, with the copy on hand: no copy, and the share still waits.
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertNil(coordinator.copyMade, "the copy took the share's place")
        XCTAssertEqual(coordinator.pendingShare?.url, share)
        for _ in 0..<50 where !record.requested.contains(share) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(record.requested.filter { $0 == share }.count, 1, "\(record.requested)")
        XCTAssertNil(coordinator.copyMade)
    }

    /// A live load that failed after its probe answered checks the path again, and a miss
    /// there doesn't open the copy at once, which would reset the failed loads' count and could
    /// cycle copy and live page on a flaky path: the probes go on.
    func testAMissAfterAFailedLoadDoesntOpenTheCopyAtOnce() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        computerAway(node)
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (coordinator, webView, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        coordinator.pretend(gate: .ready)
        let before = RefusedProtocol.refused
        coordinator.webView(webView, didFailProvisionalNavigation: nil, withError: URLError(.cannotConnectToHost))
        for _ in 0..<50 where RefusedProtocol.refused - before < 2 { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertGreaterThanOrEqual(RefusedProtocol.refused - before, 2, "the path wasn't checked again")
        XCTAssertNil(coordinator.copyMade, "the copy opened on the first miss")
    }

    /// An app with no copy, whose computer just missed, probes to `reachTimeout` as it always
    /// has before Can't Reach.
    func testAnAppWithoutACopyKeepsProbingToItsLimit() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        CopyStore.shared.remove(app.dataStoreID)
        computerAway(node, answering: [appHost: false])
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (coordinator, _, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        let before = RefusedProtocol.refused, start = ContinuousClock.now
        coordinator.openGate()
        for _ in 0..<200 where coordinator.gate != .unreachable { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(coordinator.gate, .unreachable)
        XCTAssertGreaterThanOrEqual(ContinuousClock.now - start, .seconds(AppLoadGate.reachTimeout))
        XCTAssertGreaterThanOrEqual(RefusedProtocol.refused - before, Int(AppLoadGate.reachTimeout) / 2, "it stopped probing early")
        XCTAssertNil(coordinator.copyMade)
    }

    /// Ends the page's renderer, as iOS does, with the page open or its copy.
    private func end(_ coordinator: WebCoordinator, in webView: WKWebView) {
        if coordinator.gate != .copy { coordinator.pretend(gate: .ready) }
        coordinator.webViewWebContentProcessDidTerminate(webView)
    }

    /// A copy whose renderer ends three times within a minute stops at This page couldn't
    /// load, and stays stopped as its computer comes back: nothing loads until Try Again, which
    /// goes live (`RendererEnds`).
    func testAStoppedCopyStaysStoppedAsItsComputerComesBack() async throws {
        let (coordinator, webView, node) = try await downAppsCopy()
        let starts = NavigationStarts(for: coordinator)
        webView.navigationDelegate = starts
        // Try Again over the copy: it looks for its computer for a while.
        coordinator.reload()
        for _ in 1...RendererEnds.limit {
            for _ in 0..<50 where !coordinator.hasLoadedOnce { try await Task.sleep(for: .milliseconds(100)) }
            XCTAssertTrue(coordinator.hasLoadedOnce, "the copy's page didn't load again")
            end(coordinator, in: webView)
        }
        XCTAssertEqual(coordinator.loadError, ConnectionCopy.pageFailed)
        let stopped = starts.count
        computerBack(node)
        try await Task.sleep(for: .seconds(AppLoadGate.quietRetryInterval + 1))
        XCTAssertEqual(coordinator.loadError, ConnectionCopy.pageFailed, "its computer came back, and the stop went")
        XCTAssertEqual(starts.count, stopped, "a stopped page loaded")
        coordinator.reload()
        for _ in 0..<100 where coordinator.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(coordinator.copyMade, "Try Again didn't go live")
        XCTAssertNil(coordinator.loadError)
    }

    /// Try Again over a stopped copy goes live at once as its computer comes back, even when
    /// WebKit says the copy's page started only after the empty page that leaves the copy
    /// began, and then that the empty page interrupted it: the copy leaves to its clearing.
    func testTryAgainOverAStoppedCopyGoesLiveThoughItsPageFailsAsItClears() async throws {
        let (coordinator, webView, node) = try await downAppsCopy()
        let late = LateStart(for: coordinator)
        webView.navigationDelegate = late
        coordinator.reload()
        for _ in 1...RendererEnds.limit {
            for _ in 0..<50 where !coordinator.hasLoadedOnce { try await Task.sleep(for: .milliseconds(100)) }
            XCTAssertTrue(coordinator.hasLoadedOnce, "the copy's page didn't load again")
            end(coordinator, in: webView)
        }
        XCTAssertEqual(coordinator.loadError, ConnectionCopy.pageFailed)
        computerBack(node)
        late.holdNext()
        coordinator.reload()
        for _ in 0..<50 where late.released == nil { try await Task.sleep(for: .milliseconds(100)) }
        let released = try XCTUnwrap(late.released, "the copy didn't leave")
        for _ in 0..<100 where coordinator.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(coordinator.copyMade, "Try Again didn't go live")
        XCTAssertNil(coordinator.loadError)
        let live = coordinator.app.startURL
        while !late.requested.contains(live), ContinuousClock.now - released < .seconds(AppLoadGate.quietRetryInterval - 1) {
            try await Task.sleep(for: .milliseconds(50))
        }
        XCTAssertTrue(late.requested.contains(live), "the live page waited for the next look: \(late.requested)")
    }

    /// Random runs from fixed seeds of a guest app with a copy, as its screen holds it through
    /// the pool: renderer ends on screen and under a Safari view the page opened, out of its
    /// window for a stretch, the computer coming back and going again, live checks, the app
    /// opened again, Try Again, and time going by. A page its renderer ends stopped keeps This
    /// page couldn't load and starts no navigation until Try Again, one whose process ended out
    /// of its window starts none until it's back, and the screen always has the pool's view:
    /// the pool said so when it let one go (`RendererEnds`).
    func testAStoppedPageStaysStoppedThroughItsCopyAndItsComputer() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        let pool = WebViewPool.shared
        addTeardownBlock { @MainActor in
            pool.discard(app.id)
            pool.kept[app.id] = nil
        }
        var published = 0
        let watch = pool.objectWillChange.sink { published += 1 }
        defer { watch.cancel() }
        let nowhere = URLSessionConfiguration.ephemeral
        nowhere.proxyConfigurations = [MembershipNode.closedProxy]
        for seed: UInt64 in [450, 557] {
            var random = SeededGenerator(state: seed)
            var now = ContinuousClock.now
            pool.discard(app.id)
            pool.kept[app.id] = (RendererEnds(now: { now }), PageDialogs())
            var (webView, coordinator) = pool.webView(for: app)
            let holder = inWindow(webView)
            var starts = NavigationStarts(for: coordinator)
            webView.navigationDelegate = starts
            try await showDownAppsCopy(coordinator, in: webView)
            // The model: the on-screen ends counted, each within a minute of the one before.
            var ends: [ContinuousClock.Instant] = []
            var stopped = false
            var startsAtStop = 0
            // A Safari view the page opened is up, and the starts once its process ended there.
            var away = false
            var startsAway: Int?
            func startOver() {
                ends = []
                stopped = false
            }
            // As the app's screen fetches its view when the pool says it changed, under a Safari
            // view too, and the new page appears once it's in the window.
            func screen(_ what: String, since before: Int) {
                let current = pool.webView(for: app)
                guard current.1 !== coordinator else { return }
                XCTAssertGreaterThan(published, before, "\(what): the screen kept a view the pool let go (seed \(seed))")
                (webView, coordinator) = current
                starts = NavigationStarts(for: coordinator)
                webView.navigationDelegate = starts
                startsAtStop = 0
                guard !away else {
                    startsAway = 0
                    return
                }
                holder.addSubview(webView)
                if coordinator.retriesOnReopen {
                    coordinator.reload()
                    startOver()
                }
                coordinator.appeared()
            }
            // Done in the Safari view: the page is back in its window.
            func safariClosed(since before: Int) {
                guard away else { return }
                away = false
                startsAway = nil
                holder.addSubview(webView)
                coordinator.appeared()
                screen("the Safari view closed", since: before)
            }
            func check(_ what: String) async throws {
                try await Task.sleep(for: .milliseconds(500))
                XCTAssertEqual(coordinator.loadError == ConnectionCopy.pageFailed, stopped, "\(what) (seed \(seed))")
                if stopped { XCTAssertEqual(starts.count, startsAtStop, "\(what): a stopped page loaded (seed \(seed))") }
                if let startsAway { XCTAssertEqual(starts.count, startsAway, "\(what): a page loaded out of its window (seed \(seed))") }
            }
            for _ in 0..<30 {
                let before = published
                switch random.next() % 9 {
                case 0 where away, 1 where away:
                    // Under the Safari view, unseen: the end doesn't count, and SwiftUI rebuilds
                    // the app's screen.
                    end(coordinator, in: webView)
                    startsAway = starts.count
                    screen("an end under a Safari view", since: before)
                    try await check("an end under a Safari view")
                case 0, 1:
                    end(coordinator, in: webView)
                    if !stopped {
                        let apart = ends.last.map { $0.duration(to: now) > RendererEnds.gap } ?? true
                        ends = apart ? [now] : ends + [now]
                        stopped = ends.count == RendererEnds.limit
                        startsAtStop = starts.count
                    }
                    try await check("an end on screen")
                case 2 where away:
                    safariClosed(since: before)
                    try await check("the Safari view closed")
                case 2:
                    // A Safari view takes the page out of its window, for a stretch.
                    webView.removeFromSuperview()
                    away = true
                    try await check("a Safari view opened")
                case 3:
                    computerBack(node)
                    try await Task.sleep(for: .seconds(AppLoadGate.quietRetryInterval))
                    try await check("its computer came back")
                case 4:
                    // Its computer goes again: the node is up, and nothing answers through it.
                    node.pretend(readyWith: URLSession(configuration: nowhere))
                    try await check("its computer went")
                case 5:
                    // Back in front, a live page checks that its computer is still there. The
                    // check goes on through what comes next.
                    if !stopped, startsAway == nil, coordinator.copyMade == nil, coordinator.gate == .ready { coordinator.hasLoadedOnce = true }
                    coordinator.pageAppeared(cameToFront: true)
                    try await check("a live check")
                case 6:
                    // Closed to the launcher and opened again, as the app's screen does.
                    safariClosed(since: before)
                    webView.removeFromSuperview()
                    holder.addSubview(webView)
                    coordinator.opened()
                    if stopped { XCTAssertFalse(coordinator.retriesOnReopen, "seed \(seed)") }
                    if coordinator.retriesOnReopen {
                        coordinator.reload()
                        startOver()
                    }
                    coordinator.appeared()
                    try await check("opened again")
                case 7:
                    // Try Again or Reload, once the page is back from its Safari view.
                    safariClosed(since: before)
                    coordinator.reload()
                    startOver()
                    try await check("Try Again")
                default:
                    let seconds: [UInt64] = [1 + random.next() % 59, 61 + random.next() % 3600, 3600 + random.next() % 86_400]
                    now += .seconds(Int64(seconds[Int(random.next() % 3)]))
                    try await check("time went by")
                }
            }
            coordinator.stop()
            webView.removeFromSuperview()
        }
    }

    /// A copy fetched, or a try asked, while the phone's clock ran ahead, and the clock set
    /// right since: a new copy is due, as a time ahead of now counts as long ago, rather than
    /// waiting for the clock to catch up. The mailbox is asked by the same rule.
    func testACopyFetchedAheadOfTheClockIsDue() async throws {
        let fetched = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        let asked = WebApp(name: "Notes", startURL: URL(string: "https://notes.tailabc123.ts.net/")!, discovered: true)
        try saveCopy(recipeBox, in: .shared, id: fetched.dataStoreID, fetched: .now.addingTimeInterval(24 * 3600))
        defer { CopyStore.shared.remove(fetched.dataStoreID) }
        KeepWarmSession.refreshIfDue(app: fetched) { nil }
        XCTAssertNotNil(KeepWarmSession.fetches[fetched.dataStoreID], "a copy fetched a day ahead counts as recent")
        // A try that asks, and the clock set a day back.
        let making = URLSessionConfiguration.ephemeral
        making.protocolClasses = [SilentProtocol.self]
        KeepWarmSession.refreshIfDue(app: asked) { URLSession(configuration: making) }
        try await Task.sleep(for: KeepWarm.settle + .milliseconds(500))
        await KeepWarmSession.stopFetching(asked.dataStoreID)
        KeepWarmSession.refreshIfDue(app: asked) { nil }
        XCTAssertNil(KeepWarmSession.fetches[asked.dataStoreID], "the try didn't count")
        KeepWarmSession.refreshIfDue(app: asked, makeSession: { nil }, now: .now.addingTimeInterval(-24 * 3600))
        XCTAssertNotNil(KeepWarmSession.fetches[asked.dataStoreID], "a try a day ahead counts as recent")
        for app in [fetched, asked] { await KeepWarmSession.stopFetching(app.dataStoreID) }

        // Neither app's computer has Pilot Light, so nothing is asked of the relay.
        let now = Date.now
        MailboxRefresh.fetchIfDue(fetched, now: now)
        XCTAssertEqual(MailboxRefresh.asked[fetched.dataStoreID], now, "the mailbox, for a copy fetched a day ahead")
        MailboxRefresh.fetchIfDue(asked, now: now + 24 * 3600)
        MailboxRefresh.fetchIfDue(asked, now: now)
        XCTAssertEqual(MailboxRefresh.asked[asked.dataStoreID], now, "the mailbox, asked a day ahead")
    }

    /// From the moment a copy starts opening, no new copy is fetched under it.
    func testNoFetchStartsUnderAnOpen() async throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        defer { CopyStore.shared.remove(app.dataStoreID) }
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let session = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        // The store's lock keeps the open reading the copy while the fetch is tried.
        let first = await holdingTheStoresLock { _ in
            let first = Task { await session.open(appName: app.name) }
            await Task.yield()
            // An hour on, when a new copy is due.
            KeepWarmSession.refreshIfDue(app: app, makeSession: { nil }, now: .now.addingTimeInterval(3600))
            XCTAssertNil(KeepWarmSession.fetches[app.dataStoreID], "a fetch started under the copy opening")
            return first
        }
        let opened = await first.value
        XCTAssertNotNil(opened)
        session.close()
    }

    /// A guest app's page from the pool, on screen and showing its copy, a minute short of its
    /// age as it opens, by the clock: the copy file keeps whole seconds, so a second short could
    /// be past it by then. `aged` is a minute on, past it. `node` is the app's, down. With
    /// `tapped`, the page is live first, and a notification's tap there fails into the copy. With
    /// `maxAge`, the copy names that limit.
    private func agedCopyOnScreen(tapped: URL? = nil, maxAge: Int? = nil) async throws
        -> (app: WebApp, coordinator: WebCoordinator, webView: WKWebView, node: MembershipNode, aged: Date) {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        let aged = Date.now.addingTimeInterval(61)
        try saveCopy(recipeBox, in: .shared, id: app.dataStoreID,
                     fetched: aged.addingTimeInterval(-1 - (maxAge.map(TimeInterval.init) ?? CopyStore.maxAge)), maxAge: maxAge)
        let (webView, coordinator) = WebViewPool.shared.webView(for: app)
        addTeardownBlock { @MainActor in WebViewPool.shared.discard(app.id) }
        coordinator.gateTask?.cancel()
        inWindow(webView)
        guard let tapped else {
            try await showDownAppsCopy(coordinator, in: webView)
            return (app, coordinator, webView, node, aged)
        }
        try await simulateLive("/home", "<p>Home</p>", in: webView)
        for _ in 0..<50 where !coordinator.hasLoadedOnce { try await Task.sleep(for: .milliseconds(100)) }
        // Failed once WebKit has asked about the tap's load, which counts it as the person's own.
        let loads = MainFrameRequests(coordinator)
        webView.navigationDelegate = loads
        WebViewPool.shared.open(app, at: tapped, node: "n1")
        for _ in 0..<50 where !loads.requests.contains(where: { $0.url == tapped }) { try await Task.sleep(for: .milliseconds(100)) }
        webView.navigationDelegate = coordinator
        coordinator.webView(webView, didFailProvisionalNavigation: nil,
                            withError: URLError(.cannotConnectToHost, userInfo: [NSURLErrorFailingURLErrorKey: tapped]))
        for _ in 0..<100 where !(coordinator.copyMade != nil && coordinator.hasLoadedOnce) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNotNil(coordinator.copyMade, "the tap's load didn't fail into the copy")
        return (app, coordinator, webView, node, aged)
    }

    /// A copy on screen as it turns 30 days old stays while its page does, and goes as the page
    /// next appears: the view closes, then the copy goes, and the app's screen gets a new view,
    /// which finds none, so a page that won't load says it couldn't. Before its age, or with
    /// the clock set back inside the day the store allows, an appearance changes nothing, and
    /// coming to the front deletes no file a page shows.
    func testACopyOnScreenPastItsAgeGoesWhenItsPageAppears() async throws {
        let (app, coordinator, webView, _, aged) = try await agedCopyOnScreen()
        let id = app.dataStoreID
        for now in [aged.addingTimeInterval(-120), aged.addingTimeInterval(-1 - CopyStore.maxAge - 12 * 3600)] {
            coordinator.pageAppeared(cameToFront: true, now: now)
            XCTAssertNotNil(KeepWarmSession.showing[id], "the copy closed before its age, at \(now)")
        }
        // On screen through the deadline.
        CopyStore.shared.warm(now: aged)
        XCTAssertTrue(CopyStore.shared.exists(id), "coming to the front took the files of a copy on screen")
        XCTAssertNotNil(coordinator.copyMade)
        XCTAssertNotNil(webView.window)

        coordinator.pageAppeared(cameToFront: true, now: aged)
        XCTAssertNil(KeepWarmSession.showing[id], "the aged copy's view stayed open")
        XCTAssertNil(webView.window, "the aged copy's page stayed on screen")
        // The view's count falls, and the copy goes, off the main actor (see `stopShowing`).
        for _ in 0..<50 where CopyStore.shared.exists(id) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(CopyStore.shared.exists(id), "the copy outlived its age")
        // The new view, whose pages don't load either, has no copy to show.
        let (newView, page) = WebViewPool.shared.webView(for: app)
        XCTAssertFalse(page === coordinator, "the aged copy's view stayed in the pool")
        page.gateTask?.cancel()
        inWindow(newView)
        for _ in 0..<3 { page.webView(newView, didFailProvisionalNavigation: nil, withError: URLError(.cannotConnectToHost)) }
        for _ in 0..<50 where page.loadError == nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(page.loadError, ConnectionCopy.pageFailed, "the new view doesn't say the page couldn't load")
        XCTAssertNil(page.copyMade)
    }

    /// A copy on screen as it reaches its own `maxAge`, shorter than 30 days, stays while its
    /// page does, and goes as the page next appears.
    func testACopyOnScreenPastItsMaxAgeGoesWhenItsPageAppears() async throws {
        let (app, coordinator, webView, _, aged) = try await agedCopyOnScreen(maxAge: 7 * 24 * 3600)
        let id = app.dataStoreID
        coordinator.pageAppeared(cameToFront: true, now: aged.addingTimeInterval(-120))
        XCTAssertNotNil(KeepWarmSession.showing[id], "the copy closed before its limit")
        CopyStore.shared.warm(now: aged)
        XCTAssertTrue(CopyStore.shared.exists(id), "coming to the front took the files of a copy on screen")
        coordinator.pageAppeared(cameToFront: true, now: aged)
        XCTAssertNil(KeepWarmSession.showing[id], "the copy's view stayed open past its limit")
        XCTAssertNil(webView.window, "the copy's page stayed on screen past its limit")
        for _ in 0..<50 where CopyStore.shared.exists(id) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(CopyStore.shared.exists(id), "the copy outlived its limit")
    }

    /// A fetch or the mailbox writing to the store as its aged copy's page appears: the view
    /// closes, and the store stays until the write ends. The copy it lands is new, and stays.
    func testAWriteUnderWayKeepsAnAgedCopysStore() async throws {
        let (app, coordinator, webView, _, aged) = try await agedCopyOnScreen()
        let id = app.dataStoreID
        // Counted as CopyFetcher and the mailbox count theirs.
        CopyStore.shared.fetching(id, true)
        var writing = true
        defer { if writing { CopyStore.shared.fetching(id, false) } }
        coordinator.pageAppeared(cameToFront: true, now: aged)
        XCTAssertNil(KeepWarmSession.showing[id], "the aged copy's view stayed open")
        XCTAssertNil(webView.window, "the aged copy's page stayed on screen")
        // Long enough for the view's count to fall, and its expiry to run (see `stopShowing`).
        for _ in 0..<10 {
            try await Task.sleep(for: .milliseconds(100))
            XCTAssertTrue(CopyStore.shared.exists(id), "the store went under a write")
        }
        CopyStore.shared.warm(now: aged)
        XCTAssertTrue(CopyStore.shared.exists(id), "coming to the front took the store under a write")
        try saveCopy(recipeBox, in: .shared, id: id)
        CopyStore.shared.fetching(id, false)
        writing = false
        CopyStore.shared.warm(now: aged)
        XCTAssertNotNil(CopyStore.shared.stamp(for: id, now: aged), "the copy the write landed went")
    }

    /// A copy view the pool keeps off screen, as the person went back to the launcher, closes
    /// once past its age as Ovenlight comes to the front, and its copy goes: no page shows it.
    /// Before its age, it stays.
    func testAPooledCopyOffScreenPastItsAgeGoesWhenOvenlightComesToTheFront() async throws {
        let (app, coordinator, webView, _, aged) = try await agedCopyOnScreen()
        let id = app.dataStoreID
        webView.removeFromSuperview()
        WebViewPool.shared.pagesAppeared(cameToFront: true, now: aged.addingTimeInterval(-120))
        XCTAssertNotNil(KeepWarmSession.showing[id], "the copy closed before its age")
        XCTAssertTrue(WebViewPool.shared.webView(for: app).1 === coordinator, "the view went before its age")

        WebViewPool.shared.pagesAppeared(cameToFront: true, now: aged)
        XCTAssertNil(KeepWarmSession.showing[id], "the aged copy's view stayed open off screen")
        for _ in 0..<50 where CopyStore.shared.exists(id) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(CopyStore.shared.exists(id), "the copy outlived its age off screen")
        let (_, page) = WebViewPool.shared.webView(for: app)
        page.gateTask?.cancel()
        XCTAssertFalse(page === coordinator, "the aged copy's view stayed in the pool")
    }

    /// A notification tapped onto an app whose pooled view shows an aged copy, or onto its live
    /// page, whose load of the tapped page fails into the copy: the view goes as it appears, and
    /// the new one holds the tapped page, which it opens from the tapped node once the app answers.
    func testANotificationTapOntoAnAgedCopyOpensItsPageInTheNewView() async throws {
        let tapped = try XCTUnwrap(URL(string: "https://\(appHost)/list"))
        for overLive in [false, true] { try await tapOntoAnAgedCopy(tapped, overLive: overLive) }
    }

    private func tapOntoAnAgedCopy(_ tapped: URL, overLive: Bool) async throws {
        let (app, coordinator, _, node, aged) = try await agedCopyOnScreen(tapped: overLive ? tapped : nil)
        let id = app.dataStoreID
        // As OvenlightApp opens a tapped notification: the page, then the app.
        if !overLive { WebViewPool.shared.open(app, at: tapped, node: "n1") }
        coordinator.pageAppeared(now: aged)
        let (newView, page) = WebViewPool.shared.webView(for: app)
        page.gateTask?.cancel()
        XCTAssertFalse(page === coordinator, "the aged copy's view stayed in the pool")
        for _ in 0..<50 where CopyStore.shared.exists(id) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(CopyStore.shared.exists(id), "the copy outlived its age")
        inWindow(newView)
        let loads = MainFrameRequests(page)
        newView.navigationDelegate = loads
        defer { newView.navigationDelegate = page }
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        node.pretend(readyWith: StubProtocol.session())
        page.reload()
        func opened() -> Bool {
            loads.requests.contains { $0.url?.path == "/list" && $0.value(forHTTPHeaderField: WebCoordinator.nodeHeader) == "n1" }
        }
        for _ in 0..<100 where !opened() { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(opened(), "the new view lost the tapped page, tapped over \(overLive ? "the live page" : "the copy"): \(loads.requests.compactMap(\.url))")
    }

    /// A delete elsewhere can hold the lock the store counts its fetches under: opening and
    /// closing a copy wait for it off the main actor, which stays free meanwhile.
    func testOpeningAndClosingACopyLeaveTheMainActorFreeWhileTheStoreIsLocked() async throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        defer { CopyStore.shared.remove(app.dataStoreID) }
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let session = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        /// How long the main actor is held up by `work`, with the lock held for two seconds.
        func held(_ work: () async -> Void) async -> Duration {
            let holding = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
            Thread.detachNewThread {
                CopyStore.shared.holdingFetchCount { holding.signal(); _ = release.wait(timeout: .now() + 2) }
            }
            holding.wait()
            let start = ContinuousClock.now
            await work()
            let stalled = ContinuousClock.now - start
            release.signal()
            return stalled
        }
        var opening: Task<Date?, Never>?
        let openStalled = await held {
            opening = Task { await session.open(appName: app.name) }
            // The open's first part on the main actor is over once the copy counts as showing.
            while KeepWarmSession.showing[app.dataStoreID] == nil { await Task.yield() }
        }
        XCTAssertLessThan(openStalled, .seconds(1), "opening a copy held up the main actor")
        let opened = await opening?.value
        XCTAssertNotNil(opened)
        let closeStalled = await held { session.close() }
        XCTAssertLessThan(closeStalled, .seconds(1), "closing a copy held up the main actor")
    }

    /// As a look finds the computers, at launch or back in front, each app's copy waits for
    /// the page on screen to settle. The app on screen or opening gets no session for it (see
    /// `NodeManager.refreshCopies`), which doesn't count as a try: its page brings its own as
    /// it loads.
    func testTheLaunchFetchWaitsAndSkipsTheAppOnScreen() async throws {
        let shown = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        let other = WebApp(name: "Notes", startURL: URL(string: "https://notes.tailabc123.ts.net/")!, discovered: true)
        try saveCopy(recipeBox, in: .shared, id: other.dataStoreID, fetched: .now.addingTimeInterval(-3600))
        defer { CopyStore.shared.remove(other.dataStoreID) }
        var asked: [String] = []
        for app in [shown, other] {
            KeepWarmSession.refreshIfDue(app: app, makeSession: {
                guard app.id != shown.id else { return nil }
                asked.append(app.name)
                return nil
            }, afterLook: true)
        }
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertEqual(asked, [], "asked before the page on screen settled")
        try await Task.sleep(for: KeepWarm.settle)
        XCTAssertEqual(asked, [other.name])
        KeepWarmSession.refreshIfDue(app: shown) { nil }
        XCTAssertNotNil(KeepWarmSession.fetches[shown.dataStoreID], "the app on screen doesn't fetch after its load")
        for app in [shown, other] { await KeepWarmSession.stopFetching(app.dataStoreID) }
    }

    /// An app opened just after a look found its computer: the look's fetch, still waiting to
    /// ask, gives way to the page's own, which waits for this page and holds what it asks for.
    /// The page's own keeps its place as the page loads again.
    func testAPagesFetchReplacesOneStillWaiting() async throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        try saveCopy(recipeBox, in: .shared, id: app.dataStoreID, fetched: .now.addingTimeInterval(-3600))
        defer { CopyStore.shared.remove(app.dataStoreID) }
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        KeepWarmSession.refreshIfDue(app: app, makeSession: { nil }, afterLook: true)
        let look = try XCTUnwrap(KeepWarmSession.fetches[app.dataStoreID])
        let session = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        session.refreshIfDue()
        let page = try XCTUnwrap(KeepWarmSession.fetches[app.dataStoreID])
        XCTAssertNotEqual(page, look, "the page's fetch was dropped")
        session.refreshIfDue()
        XCTAssertEqual(KeepWarmSession.fetches[app.dataStoreID], page, "the page's fetch started its wait again")
        await look.value
        XCTAssertEqual(KeepWarmSession.fetches[app.dataStoreID], page, "the look's fetch, ending, took the page's with it")
        await KeepWarmSession.stopFetching(app.dataStoreID)
    }

    /// A look's fetch that asked and found no copy, as a guest's does before their first
    /// opening since Keep Warm covered guests, doesn't stand for the page's: the app opened
    /// just after still fetches once its page has settled, since its load is what makes the
    /// copy. A look's own next try still waits.
    func testALooksTryLeavesAPageItsOwn() async throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        StubProtocol.answers = [:]
        KeepWarmSession.refreshIfDue(app: app, makeSession: { StubProtocol.session() }, afterLook: true)
        let look = try XCTUnwrap(KeepWarmSession.fetches[app.dataStoreID])
        await look.value
        KeepWarmSession.refreshIfDue(app: app, makeSession: { nil }, afterLook: true)
        XCTAssertNil(KeepWarmSession.fetches[app.dataStoreID], "a look's fetch started right after the last")
        KeepWarmSession.refreshIfDue(app: app) { nil }
        XCTAssertNotNil(KeepWarmSession.fetches[app.dataStoreID], "the page's own fetch was dropped for the look's try")
        await KeepWarmSession.stopFetching(app.dataStoreID)
    }

    /// An app opened while a look's fetch waits, from a sheet still closing as the wait ends,
    /// whose page loads only after it: the look's fetch leaves the app to its page and doesn't
    /// count as a try, so the page's own fetch, which holds what this visit asked for, still
    /// runs.
    func testALooksFetchLeavesAnAppOpenedWhileItWaits() async throws {
        let (app, node) = try await guestApp()
        try saveCopy(recipeBox, in: .shared, id: app.dataStoreID, fetched: .now.addingTimeInterval(-3600))
        let router = Router()
        router.present(.settings)
        router.sheetAppeared()
        defer { WebViewPool.shared.discard(app.id) }
        let nodes = NodeManager.shared
        let (apps, openApp) = (nodes.appsForCopies, nodes.openApp)
        defer { (nodes.appsForCopies, nodes.openApp) = (apps, openApp) }
        nodes.appsForCopies = { [app] }
        nodes.openApp = { router.openOrOpening }
        // The look finds the computer. A fetch through its node would go nowhere, and count.
        node.pretend(readyWith: StubProtocol.session(), answering: [Discovery.normalizedHost(app.host): true])
        nodes.refreshCopies()
        XCTAssertNotNil(KeepWarmSession.fetches[app.dataStoreID], "the look brings no copy")
        // A second before the look's wait ends, Settings opens the app, whose page loads as
        // the sheet closes.
        try await Task.sleep(for: KeepWarm.settle - .seconds(1))
        router.open(app)
        try await Task.sleep(for: .milliseconds(1500))
        XCTAssertNil(KeepWarmSession.fetches[app.dataStoreID], "the look's wait hasn't ended")
        router.sheetDismissed()
        XCTAssertEqual(router.openApp?.id, app.id, "the app didn't open")
        // The page finishes loading.
        KeepWarmSession.refreshIfDue(app: app) { nil }
        XCTAssertNotNil(KeepWarmSession.fetches[app.dataStoreID], "the page's own fetch was dropped")
        await KeepWarmSession.stopFetching(app.dataStoreID)
    }

    /// Sam's phone, with the copy of an app shared with him fetched a minute ago, unless not
    /// `withCopy`. `look(id)` is a look that finds the app's computer, whose whoami gives this phone's person as `id`
    /// (`MembershipNode.onPersonID`), up to where its answers bring the copies
    /// (`NodeManager.refreshCopies`).
    private func samsPhone(withCopy: Bool = true) throws -> (app: WebApp, node: MembershipNode, look: (String) -> Void) {
        let registry = try XCTUnwrap(GuestManager.shared.registry, "the test host's launcher set it")
        let nodes = NodeManager.shared
        let invite = InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: "tskey-1", owner: "Riley",
                                app: "recipes", invite: UUID().uuidString, host: appHost, name: "Recipe Box", to: "Sam")
        var membership = Membership(invite: invite)
        membership.guestName = "Sam"
        nodes.memberships.upsert(membership)
        addTeardownBlock { @MainActor in await GuestManager.shared.leave(membership.id) }
        let node = try XCTUnwrap(nodes.guests[membership.id])
        let app = try XCTUnwrap(registry.addShared(name: "Recipe Box", host: appHost, slug: "recipes", membershipID: membership.id,
                                                   sharedBy: "Riley"))
        if withCopy { try saveCopy(recipeBox, in: .shared, id: app.dataStoreID, fetched: .now.addingTimeInterval(-60)) }
        addTeardownBlock { CopyStore.shared.remove(app.dataStoreID) }
        let (apps, openApp) = (nodes.appsForCopies, nodes.openApp)
        addTeardownBlock { @MainActor in (nodes.appsForCopies, nodes.openApp) = (apps, openApp) }
        nodes.appsForCopies = { [app] }
        nodes.openApp = { nil }
        addTeardownBlock { @MainActor in await KeepWarmSession.stopFetching(app.dataStoreID) }
        let host = Discovery.normalizedHost(app.host)
        return (app, node, { id in
            // A fetch through the node goes nowhere, and counts.
            node.pretend(readyWith: StubProtocol.session(), answering: [host: true])
            node.onPersonID(host, id, nil)
            nodes.refreshCopies()
        })
    }

    /// A move: the look whose whoami gives this phone another person's ID brings the new
    /// person's copy at once, though the copy here came a minute ago, and though hers was made
    /// before it, as when another of her phones fetched first. A rename keeps the person's ID
    /// and the copy, and the look after her copy came leaves it alone.
    func testAMovedPhoneFetchesItsNewPersonsCopyAtOnce() async throws {
        let (app, node, look) = try samsPhone()
        node.onGuestName("Sam Lee")
        look("guest:p-sam")
        XCTAssertNil(KeepWarmSession.fetches[app.dataStoreID], "a rename's look fetched a copy a minute old")
        XCTAssertNotNil(CopyStore.shared.stamp(for: app.dataStoreID), "a rename's look took Sam's copy")
        look("guest:p-annie")
        for _ in 0..<50 where KeepWarmSession.fetches[app.dataStoreID] == nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNotNil(KeepWarmSession.fetches[app.dataStoreID], "the look that found Annie fetched nothing")
        XCTAssertNil(CopyStore.shared.stamp(for: app.dataStoreID), "Sam's copy stayed")
        // Her page loads meanwhile, and its fetch, through her computer, brings her copy.
        StubProtocol.answers = ["/__ovenlight/copy": (200, [:], try manifest(recipeBox, made: "2026-10-11T14:00:00Z", person: "guest:p-annie"))]
        for answer in recipeBox { StubProtocol.answers["/__ovenlight/copy/" + sha(Data(answer.body.utf8))] = (200, [:], Data(answer.body.utf8)) }
        KeepWarmSession.refreshIfDue(app: app) { StubProtocol.session() }
        let fetch = try XCTUnwrap(KeepWarmSession.fetches[app.dataStoreID])
        await fetch.value
        XCTAssertEqual(CopyStore.shared.stamp(for: app.dataStoreID)?.person, "guest:p-annie", "Annie's copy, made before Sam's, was refused")
        look("guest:p-annie")
        XCTAssertNil(KeepWarmSession.fetches[app.dataStoreID], "the look after her copy came fetched again")
    }

    /// A move while the app on the computer is down: the look whose whoami gives this phone
    /// another person's ID deletes the copy built for the person before, though its fetch of
    /// the new person's then fails, as one does at the 503 such a computer answers. Annie's
    /// openings then find no copy of Sam's to show, and none of Sam's comes in until a look
    /// takes the phone for Sam again.
    func testAMovedPhoneDropsTheOldPersonsCopyWhenTheAppIsDown() async throws {
        let (app, _, look) = try samsPhone()
        look("guest:p-annie")
        for _ in 0..<50 where CopyStore.shared.exists(app.dataStoreID) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(CopyStore.shared.exists(app.dataStoreID), "Annie's look left Sam's copy")
        let fetch = try XCTUnwrap(KeepWarmSession.fetches[app.dataStoreID], "the look asked for no copy of Annie's")
        await fetch.value
        XCTAssertFalse(CopyStore.shared.exists(app.dataStoreID), "the failed fetch brought a copy back")
        XCTAssertThrowsError(try saveCopy(recipeBox, in: .shared, id: app.dataStoreID), "Sam's copy came back")
        look("guest:p-sam")
        XCTAssertNoThrow(try saveCopy(recipeBox, in: .shared, id: app.dataStoreID), "moved back, Sam's copy stayed out")
    }

    /// The look that finds a move drops the copy once, though both its whoami and its pass over
    /// the copies find the move before the drop runs: the fetch the drop starts is the one that
    /// runs, with no second drop stopping it to start another.
    func testAMoveDropsTheOldPersonsCopyOnce() async throws {
        let (app, _, look) = try samsPhone()
        look("guest:p-annie")
        // The drop runs, and a second one queued behind it would be stopping its fetch here.
        await Task.yield()
        XCTAssertFalse(CopyStore.shared.exists(app.dataStoreID), "the look left Sam's copy")
        let fetch = try XCTUnwrap(KeepWarmSession.fetches[app.dataStoreID], "a second drop stopped the first's fetch")
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertFalse(fetch.isCancelled, "a second drop stopped the first's fetch")
        XCTAssertEqual(KeepWarmSession.fetches[app.dataStoreID], fetch, "a second drop started another fetch")
    }

    /// Sam's phone (`samsPhone`) with his copy in a page the pool keeps, as while the app on
    /// his computer is down, which a look that finds the computer leaves. With a `starter`, the
    /// copy is an invite's, in a store whose person no whoami or copy has named yet.
    private func samsCopyInAPage(starter: Bool = false) async throws -> (app: WebApp, node: MembershipNode, webView: WKWebView, look: (String) -> Void) {
        try await waitOutTheLaunchSweep()
        let (app, node, look) = try samsPhone(withCopy: !starter)
        if starter {
            for answer in recipeBox {
                let body = Data(answer.body.utf8)
                try CopyStore.shared.writeBody(body, hash: sha(body), in: app.dataStoreID)
            }
            try CopyStore.shared.commit(manifest: try manifest(recipeBox), fetched: .now.addingTimeInterval(-60), for: app.dataStoreID, names: false)
        }
        try await sendToASilentComputer(node)
        let pool = WebViewPool.shared
        addTeardownBlock { @MainActor in pool.discard(app.id) }
        let (webView, coordinator) = pool.webView(for: app)
        inWindow(webView)
        try await simulateLive("/home", "<p>Home</p>", in: webView)
        try await showDownAppsCopy(coordinator, in: webView)
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)),
                                "/": (502, ["Ovenlight-Error": "unavailable"], Data("Recipe Box isn’t running".utf8))]
        return (app, node, webView, look)
    }

    /// A move while the app on the computer is down, after Annie opened it, so Sam's copy
    /// showed, and switched away: the look that finds Annie closes the page the pool kept, as
    /// access ending closes an app's, drops Sam's copy and asks for hers.
    func testAMovedPhoneDropsTheOldPersonsCopyAPageShows() async throws {
        let (app, _, webView, look) = try await samsCopyInAPage()
        look("guest:p-annie")
        for _ in 0..<50 where CopyStore.shared.exists(app.dataStoreID) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(CopyStore.shared.exists(app.dataStoreID), "the page kept Sam's copy")
        XCTAssertNil(webView.superview, "the pool kept the page")
        XCTAssertNotNil(KeepWarmSession.fetches[app.dataStoreID], "the look asked for no copy of Annie's")
    }

    /// The same with the app on screen as Annie comes back to Ovenlight: the look closes it, as
    /// access ending does, rather than leave Sam's copy in front of her.
    func testAMovedPhoneClosesTheOldPersonsCopyOnScreen() async throws {
        let (app, _, webView, look) = try await samsCopyInAPage()
        let router = try onScreen(app)
        look("guest:p-annie")
        XCTAssertNil(router.openApp, "Sam's copy stayed on screen")
        for _ in 0..<50 where CopyStore.shared.exists(app.dataStoreID) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(CopyStore.shared.exists(app.dataStoreID), "the page kept Sam's copy")
        XCTAssertNil(webView.superview, "the pool kept the page")
    }

    /// The same when the page gate's whoami finds the move, as the retry under the copy asks:
    /// it takes the phone for Annie and closes Sam's copy, with no look.
    func testTheGatesWhoamiClosesTheOldPersonsCopyOnScreen() async throws {
        let (app, node, webView, _) = try await samsCopyInAPage()
        let router = try onScreen(app)
        node.pretend(readyWith: StubProtocol.session(), answering: [Discovery.normalizedHost(app.host): true])
        StubProtocol.answers["/__ovenlight/whoami"] = (200, [:], Data(#"{"role":"guest","user":"Annie","userId":"guest:p-annie"}"#.utf8))
        let reach = await node.canReach(app)
        XCTAssertEqual(reach, .reached)
        XCTAssertEqual(CopyStore.shared.person(of: app.dataStoreID), "guest:p-annie", "the gate's whoami kept the phone Sam's")
        XCTAssertNil(router.openApp, "Sam's copy stayed on screen")
        let membershipID = try XCTUnwrap(app.membershipID)
        XCTAssertEqual(NodeManager.shared.memberships[membershipID]?.guestName, "Sam", "the gate renamed the phone")
        XCTAssertEqual(GuestManager.shared.notice?.title, "Now Shared as Annie", "the notice didn't name the gate's whoami's person")
        for _ in 0..<50 where CopyStore.shared.exists(app.dataStoreID) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(CopyStore.shared.exists(app.dataStoreID), "the page kept Sam's copy")
        XCTAssertNil(webView.superview, "the pool kept the page")
        XCTAssertNotNil(KeepWarmSession.fetches[app.dataStoreID], "the gate asked for no copy of Annie's")
    }

    /// A move that closes Sam's copy on screen says so once the page has closed, with the name
    /// the moving whoami gives, though the look renames the phone only after its answers. The
    /// whoamis that repeat the move say nothing more.
    func testAMoveClosingTheCopyOnScreenSaysSoOnce() async throws {
        let (app, node, _, _) = try await samsCopyInAPage()
        let router = try onScreen(app)
        router.appAppeared(app)
        let guests = GuestManager.shared
        guests.notice = nil
        node.pretend(readyWith: StubProtocol.session(), answering: [Discovery.normalizedHost(app.host): true])
        StubProtocol.answers["/__ovenlight/whoami"] = (200, [:], Data(#"{"role":"guest","user":"Annie","userId":"guest:p-annie"}"#.utf8))
        await node.rediscover()
        XCTAssertNil(router.openApp, "Sam's copy stayed on screen")
        XCTAssertNil(guests.notice, "the notice came before the page closed")
        router.appDismissed()
        XCTAssertEqual(guests.notice?.title, "Now Shared as Annie")
        XCTAssertEqual(guests.notice?.message, "Riley moved this iPhone to Annie, so Ovenlight closed Recipe Box. Open it again to use it as Annie.")
        guests.notice = nil
        await node.rediscover()
        _ = await node.canReach(app)
        XCTAssertNil(guests.notice, "a whoami repeating the move said so again")
    }

    /// A move with no page of the copy on screen says nothing, though it closes the page the
    /// pool kept.
    func testAMoveWithNothingOnScreenSaysNothing() async throws {
        let (app, _, webView, look) = try await samsCopyInAPage()
        let guests = GuestManager.shared
        guests.notice = nil
        addTeardownBlock { @MainActor in guests.notice = nil }
        look("guest:p-annie")
        XCTAssertNil(webView.superview, "the pool kept the page")
        for _ in 0..<50 where CopyStore.shared.exists(app.dataStoreID) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNil(guests.notice, "a move with nothing on screen said so")
    }

    /// A starter's copy, as an invite's mailbox copy comes, on screen in a page: its claim may
    /// settle to the person this phone already is, so the first whoami, from the page gate as the
    /// app goes live, may name someone other than the starter's person. It sets the record
    /// without the drop that closes the page: nothing has been taken for anyone before.
    func testAStarterLeavesThePersonToTheFirstWhoami() async throws {
        let (app, node, webView, _) = try await samsCopyInAPage(starter: true)
        XCTAssertNil(CopyStore.shared.person(of: app.dataStoreID), "the starter named a person")
        XCTAssertNotNil(CopyStore.shared.copy(for: app.dataStoreID), "the starter opens as any copy does")
        let router = try onScreen(app)
        node.pretend(readyWith: StubProtocol.session(), answering: [Discovery.normalizedHost(app.host): true])
        StubProtocol.answers["/__ovenlight/whoami"] = (200, [:], Data(#"{"role":"guest","user":"Annie","userId":"guest:p-annie"}"#.utf8))
        let reach = await node.canReach(app)
        XCTAssertEqual(reach, .reached)
        XCTAssertEqual(CopyStore.shared.person(of: app.dataStoreID), "guest:p-annie", "the first whoami's person")
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertNotNil(router.openApp, "the whoami closed the starter's page")
        XCTAssertNotNil(webView.superview, "the whoami closed the pool's page")
        XCTAssertNil(KeepWarmSession.fetches[app.dataStoreID], "the whoami dropped the copy")
    }

    /// Opens `app` on a router of the test's own, as the one on screen. The notice a move of it
    /// leaves goes with the test.
    private func onScreen(_ app: WebApp) throws -> Router {
        let guests = GuestManager.shared
        let (router, launcher) = (Router(), guests.router)
        guests.router = router
        addTeardownBlock { @MainActor in (guests.router, guests.notice) = (launcher, nil) }
        router.open(app)
        NodeManager.shared.openApp = { router.openOrOpening }
        return router
    }

    /// A page still opening Sam's copy as the move's drop runs, which the pages closing didn't
    /// reach, holds the drop off until its open ends: the next look, finding Sam's copy for
    /// Annie, drops it then and asks for hers.
    func testAPageStillOpeningPutsTheDropOffToTheNextLook() async throws {
        let (app, node, look) = try samsPhone()
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let page = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        let opened = await page.open(appName: app.name)
        XCTAssertNotNil(opened)
        look("guest:p-annie")
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertTrue(CopyStore.shared.exists(app.dataStoreID), "the drop took Sam's copy from under the page")
        XCTAssertNil(KeepWarmSession.fetches[app.dataStoreID], "the drop asked under the page")
        page.close()
        look("guest:p-annie")
        for _ in 0..<50 where CopyStore.shared.exists(app.dataStoreID) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(CopyStore.shared.exists(app.dataStoreID), "the next look left Sam's copy")
        XCTAssertNotNil(KeepWarmSession.fetches[app.dataStoreID], "the next look asked for no copy of Annie's")
    }

    /// A look that takes this phone for someone other than the person its copy was built for,
    /// as after a move, before anything drops the copy, as when a launch's look answers before
    /// the copy's stamp is read: opening the app shows no copy of the person's before. One built
    /// for the person the look gave opens.
    func testACopyBuiltForAnotherPersonDoesntOpen() async throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        defer { CopyStore.shared.remove(app.dataStoreID) }
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let session = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        CopyStore.shared.see("guest:p-annie", for: app.dataStoreID)
        let refused = await session.open(appName: app.name)
        XCTAssertNil(refused, "Sam's copy opened for Annie")
        CopyStore.shared.see("guest:p-sam", for: app.dataStoreID)
        let opened = await session.open(appName: app.name)
        XCTAssertNotNil(opened, "Sam's copy didn't open for him")
        session.close()
    }

    /// A starter copy past the expiry its connector signed into it doesn't open, though the
    /// sweep that removes it (`GuestManager.resumePending`) hasn't run, as with Ovenlight in
    /// front all along. One before its expiry opens.
    func testAStarterPastItsExpiryDoesntOpen() async throws {
        var app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        app.starterExpires = .now - 1
        try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        defer { CopyStore.shared.remove(app.dataStoreID) }
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let expired = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        let refused = await expired.open(appName: app.name)
        XCTAssertNil(refused, "a starter past its expiry opened")
        app.starterExpires = .now + 3600
        let session = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        let opened = await session.open(appName: app.name)
        XCTAssertNotNil(opened, "a starter before its expiry didn't open")
        session.close()
    }

    /// A starter's page the pool keeps off screen, as the person went back to the launcher, goes
    /// once past the starter's expiry as it's brought back, and the app's screen gets a new view,
    /// whose copy doesn't open, so a page that won't load says it couldn't. On screen as
    /// Ovenlight comes back to the front past its expiry, the page keeps it.
    func testAPooledStarterPastItsExpiryGoesWhenBroughtBack() async throws {
        try await waitOutTheLaunchSweep()
        var (app, _) = try await guestApp()
        let expires = Date.now.addingTimeInterval(3600)
        app.starterExpires = expires
        let id = app.dataStoreID, appID = app.id
        let (webView, coordinator) = WebViewPool.shared.webView(for: app)
        addTeardownBlock { @MainActor in WebViewPool.shared.discard(appID) }
        coordinator.gateTask?.cancel()
        inWindow(webView)
        try await showDownAppsCopy(coordinator, in: webView)
        addTeardownBlock { @MainActor in KeepWarmSession.clock = { .now } }
        KeepWarmSession.clock = { expires.addingTimeInterval(1) }
        coordinator.pageAppeared(cameToFront: true)
        XCTAssertNotNil(KeepWarmSession.showing[id], "the starter on screen closed as Ovenlight came to the front")

        // Back to the launcher, then the app again.
        webView.removeFromSuperview()
        inWindow(webView)
        coordinator.appeared()
        XCTAssertNil(KeepWarmSession.showing[id], "the pooled starter's view stayed open past its expiry")
        let (newView, page) = WebViewPool.shared.webView(for: app)
        XCTAssertFalse(page === coordinator, "the pooled starter's view stayed in the pool")
        page.gateTask?.cancel()
        inWindow(newView)
        for _ in 0..<3 { page.webView(newView, didFailProvisionalNavigation: nil, withError: URLError(.cannotConnectToHost)) }
        for _ in 0..<50 where page.loadError == nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(page.loadError, ConnectionCopy.pageFailed, "the new view doesn't say the page couldn't load")
        XCTAssertNil(page.copyMade, "the new view opened the starter past its expiry")
    }

    /// A look's own whoami answers, through the node: one with Annie's ID takes the phone for
    /// her. A look whose answers name no one, as one cut short or from a 1.0.x connector,
    /// changes nothing, though it ends after hers.
    func testALooksWhoamiDecidesWhoseCopyStays() async throws {
        let (app, node, _) = try samsPhone()
        node.pretend(readyWith: StubProtocol.session(), answering: [Discovery.normalizedHost(app.host): true])
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data(#"{"role":"guest","user":"Annie","userId":"guest:p-annie"}"#.utf8))]
        await node.rediscover()
        XCTAssertEqual(CopyStore.shared.person(of: app.dataStoreID), "guest:p-annie")
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data(#"{"role":"guest","user":"Annie"}"#.utf8))]
        await node.rediscover()
        XCTAssertEqual(CopyStore.shared.person(of: app.dataStoreID), "guest:p-annie", "a look that named no one changed the person")
    }

    /// Ovenlight going to the background ends every fetch still in its wait, and starts none
    /// until it's back: a wait counts only time in front, and one that hasn't asked never
    /// counted as a try, so the return's look and the page back on screen each start their
    /// own. A fetch that has asked runs on.
    func testAWaitCountsOnlyTimeInFront() async throws {
        let asking = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        let look = WebApp(name: "Notes", startURL: URL(string: "https://notes.tailabc123.ts.net/")!, discovered: true)
        let page = WebApp(name: "Garden", startURL: URL(string: "https://garden.tailabc123.ts.net/")!, discovered: true)
        // Its computer is making the copy.
        let making = URLSessionConfiguration.ephemeral
        making.protocolClasses = [SilentProtocol.self]
        KeepWarmSession.refreshIfDue(app: asking) { URLSession(configuration: making) }
        try await Task.sleep(for: KeepWarm.settle + .milliseconds(500))
        let under = try XCTUnwrap(KeepWarmSession.fetches[asking.dataStoreID], "the fetch that asked isn't under way")
        var asked: [String] = []
        KeepWarmSession.refreshIfDue(app: look, makeSession: { asked.append(look.name); return nil }, afterLook: true)
        KeepWarmSession.refreshIfDue(app: page) { asked.append(page.name); return nil }
        let waiting = [look, page].compactMap { KeepWarmSession.fetches[$0.dataStoreID] }
        KeepWarmSession.setAway(true)
        XCTAssertNil(KeepWarmSession.fetches[look.dataStoreID], "a look's fetch still waits")
        XCTAssertNil(KeepWarmSession.fetches[page.dataStoreID], "a page's fetch still waits")
        XCTAssertEqual(KeepWarmSession.fetches[asking.dataStoreID], under, "the fetch that asked was dropped")
        XCTAssertFalse(under.isCancelled, "the fetch that asked was cancelled")
        for fetch in waiting { await fetch.value }
        XCTAssertEqual(asked, [], "a fetch asked after Ovenlight left")
        // A look that lands, and a page that loads, once Ovenlight has left.
        KeepWarmSession.refreshIfDue(app: look, makeSession: { asked.append(look.name); return nil }, afterLook: true)
        KeepWarmSession.refreshIfDue(app: page) { asked.append(page.name); return nil }
        XCTAssertNil(KeepWarmSession.fetches[look.dataStoreID], "a look's fetch started while Ovenlight was away")
        XCTAssertNil(KeepWarmSession.fetches[page.dataStoreID], "a page's fetch started while Ovenlight was away")
        // Back in front.
        KeepWarmSession.setAway(false)
        KeepWarmSession.refreshIfDue(app: page) { asked.append(page.name); return nil }
        XCTAssertNotNil(KeepWarmSession.fetches[page.dataStoreID], "the fetch that ended counted as a try")
        for app in [asking, look, page] { await KeepWarmSession.stopFetching(app.dataStoreID) }
    }

    /// A live check under way as Ovenlight leaves ends: its clock would count the time away,
    /// and give the page to its copy the moment Ovenlight is back. The return starts its own.
    func testALiveCheckEndsWhenOvenlightLeaves() {
        let coordinator = WebCoordinator(app: WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true),
                                         node: nil)
        defer { coordinator.stop() }
        let check = Task { _ = try? await Task.sleep(for: .seconds(60)) }
        coordinator.liveCheck = check
        NotificationCenter.default.post(name: UIApplication.didEnterBackgroundNotification, object: nil)
        NotificationCenter.default.post(name: UIApplication.willEnterForegroundNotification, object: nil)
        XCTAssertTrue(check.isCancelled, "the check ran on while Ovenlight was away")
    }

    /// An app opened as Ovenlight starts, before it has read the copies it saved earlier (see
    /// `CopyStore.warm`), as from a link while the phone is offline: opening asks for its copy
    /// and gets it, rather than You're Offline.
    func testOpeningFindsACopyNotReadYet() async throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        // Saved by an earlier launch.
        try saveCopy(recipeBox, in: CopyStore(root: CopyStore.shared.root), id: app.dataStoreID)
        defer { CopyStore.shared.remove(app.dataStoreID) }
        XCTAssertNil(CopyStore.shared.stamp(for: app.dataStoreID), "read already")
        let session = try XCTUnwrap(KeepWarmSession(app: app, node: MembershipNode(id: "keep-warm-session-test") { nil }))
        let found = await session.hasCopy
        XCTAssertTrue(found, "taken for no copy")
    }

    /// An opening where the copy would step in counts for the owner: none to show, or one
    /// older than a day. A fresh copy counts nothing.
    func testAnOpeningCountsNoCopyOrAnOldOne() throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        defer { CopyStore.shared.remove(app.dataStoreID) }
        let session = try XCTUnwrap(KeepWarmSession(app: app, node: MembershipNode(id: "keep-warm-miss-test") { nil }))
        let made = try XCTUnwrap(ISO8601DateFormatter().date(from: "2026-10-11T14:02:07Z"))
        XCTAssertEqual(session.miss(now: made, online: true), CopyMisses.Kind.none, "no copy counted nothing")
        try saveCopy(recipeBox, in: CopyStore.shared, id: app.dataStoreID, fetched: made)
        XCTAssertNil(session.miss(now: made + 60, online: true))
        XCTAssertEqual(session.miss(now: made + CopyMisses.oldAfter + 60, online: true), CopyMisses.Kind.old)
    }

    /// An opening while the phone itself is offline counts nothing, missing copy or old: the
    /// owner would hear it as their computer out of reach.
    func testAnOpeningOnAnOfflinePhoneCountsNoMiss() throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        defer { CopyStore.shared.remove(app.dataStoreID) }
        let session = try XCTUnwrap(KeepWarmSession(app: app, node: MembershipNode(id: "keep-warm-offline-miss-test") { nil }))
        let made = try XCTUnwrap(ISO8601DateFormatter().date(from: "2026-10-11T14:02:07Z"))
        XCTAssertNil(session.miss(now: made, online: false), "no copy counted")
        try saveCopy(recipeBox, in: CopyStore.shared, id: app.dataStoreID, fetched: made)
        XCTAssertNil(session.miss(now: made + CopyMisses.oldAfter + 60, online: false), "an old copy counted")
        XCTAssertEqual(session.miss(now: made + CopyMisses.oldAfter + 60, online: true), CopyMisses.Kind.old)
    }

    /// An app renamed while its view waits in the pool: its copy names it as it's named now.
    func testACopyNamesItsAppAsItsNamedNow() async throws {
        try await waitOutTheLaunchSweep()
        var (app, _) = try await guestApp()
        let pool = WebViewPool.shared
        let id = app.id
        addTeardownBlock { @MainActor in pool.discard(id) }
        let (webView, coordinator) = pool.webView(for: app)
        inWindow(webView)
        try await simulateLive("/home", "<p>Home</p>", in: webView)
        app.name = "Family Recipes"
        XCTAssertTrue(pool.webView(for: app).1 === coordinator, "a new view")
        try await showDownAppsCopy(coordinator, in: webView)
        // Without the copy, the fetch would wait on the computer, which never answers.
        guard coordinator.copyMade != nil else { return }
        let said = try await run("return (await (await fetch('/api/recipes', { method: 'POST', body: '{}' })).json()).error", in: webView)
        XCTAssertEqual(said, "This is a saved copy of Family Recipes, which doesn’t save changes. Make them once Family Recipes is live again.")
    }

    /// An app showing its copy, its computer down, is no app that opened for the rating
    /// prompt: only its live page is.
    func testACopyIsNoOpeningToRate() async throws {
        try await waitOutTheLaunchSweep()
        let (app, _) = try await guestApp()
        let pool = WebViewPool.shared
        let id = app.id
        addTeardownBlock { @MainActor in pool.discard(id) }
        let (webView, coordinator) = pool.webView(for: app)
        inWindow(webView)
        try await simulateLive("/home", "<p>Home</p>", in: webView)
        // A load counts once its page's cover is read, a script's answer after it finishes.
        for _ in 0..<50 where !pool.hasOpened(id) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(pool.hasOpened(id), "the live page")
        try await showDownAppsCopy(coordinator, in: webView)
        XCTAssertFalse(pool.hasOpened(id), "the copy")
    }

    /// A view the pool drops while its copy opens, and the one that replaces it: the first
    /// open comes to nothing, and the copy the second shows keeps its address and its guard.
    func testAnOpenClosedMidwayLeavesTheNextCopyAlone() async throws {
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        defer { CopyStore.shared.remove(app.dataStoreID) }
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let dropped = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        let replacement = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        // The store's lock keeps the first open reading the copy until its view is dropped.
        let opening = await holdingTheStoresLock { _ in
            let opening = Task { await dropped.open(appName: app.name) }
            await Task.yield()
            dropped.close()
            return opening
        }
        let made = await replacement.open(appName: app.name)
        XCTAssertNotNil(made)
        replacement.route()
        let droppedMade = await opening.value
        XCTAssertNil(droppedMade, "the dropped view's open came to something")
        KeepWarmSession.refreshIfDue(app: app, makeSession: { nil }, now: .now.addingTimeInterval(3600))
        XCTAssertNil(KeepWarmSession.fetches[app.dataStoreID], "the replacement's copy lost its guard")
        let browser = Browser(proxy: try XCTUnwrap(node.front.configuration(for: app.id)))
        defer { browser.close() }
        browser.session = replacement
        let error = await browser.load("https://\(appHost)/")
        XCTAssertNil(error, "the address goes to the replacement's copy")
        replacement.close()
    }

    /// A copy shown because the app on its computer is down: a look that finds the computer,
    /// on reopen or at Try Again, leaves it while the app is still down, where the connector
    /// answers the look itself. It goes live once the app answers. Ovenlight back in front
    /// looks only while Try Again still says it's looking.
    func testADownAppsCopyStaysWhileItsAppIsDown() async throws {
        let (app, node) = try await guestApp()
        let (coordinator, webView, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        try await showDownAppsCopy(coordinator, in: webView)
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)),
                                "/": (502, ["Ovenlight-Error": "unavailable"], Data("Recipe Box isn’t running".utf8))]
        node.pretend(readyWith: StubProtocol.session())
        let shown = coordinator.gateTask
        coordinator.pageAppeared(cameToFront: true)
        XCTAssertEqual(coordinator.gateTask, shown, "back in front, the copy looks")
        // Try Again, then the app switcher, which ends the look without locking.
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        defer { overlay.update(isLocked: false, isActive: true) }
        coordinator.reload()
        let tryAgain = try XCTUnwrap(coordinator.gateTask)
        overlay.update(isLocked: false, isActive: false)
        await tryAgain.value
        overlay.update(isLocked: false, isActive: true)
        coordinator.pageAppeared(cameToFront: true)
        XCTAssertNotEqual(coordinator.gateTask, tryAgain, "back in front during Try Again, the copy doesn't look")
        coordinator.appeared()
        try await Task.sleep(for: .seconds(4))
        XCTAssertNotNil(coordinator.copyMade, "the copy went for an app still down")
        StubProtocol.answers["/"] = (200, ["Content-Type": "text/html"], Data())
        for _ in 0..<100 where coordinator.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(coordinator.copyMade, "the app answers, and the copy stays")
    }

    /// A live page that moved to a document it made itself, at a blob address, then gave way
    /// to its copy. The blob is gone by the time the app is back, so the live app picks up
    /// at its start page, where the copy was, and not at the blob, which would fail to load
    /// at every try.
    func testALivePagesOwnBlobGoesLiveAtItsStartPage() async throws {
        let (app, node) = try await guestApp()
        let (coordinator, webView, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        webView.loadHTMLString("<script>location.href = URL.createObjectURL(new Blob(['<h1>Report</h1>'], { type: 'text/html' }))</script>",
                               baseURL: app.startURL)
        for _ in 0..<50 where !(webView.url?.scheme == "blob" && coordinator.hasLoadedOnce) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(webView.url?.scheme, "blob")
        try await showDownAppsCopy(coordinator, in: webView)
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        node.pretend(readyWith: StubProtocol.session())
        coordinator.reload()
        for _ in 0..<100 where coordinator.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(coordinator.copyMade, "the copy didn't go live")
        XCTAssertEqual(coordinator.returnTo, app.startURL)
    }

    /// Under Ovenlight's lock screen, which hides the apps' names, a page neither checks
    /// that its computer is still there nor, showing its copy, looks for it: either could
    /// swap the page before the person has seen it, and the copy going live is said aloud.
    /// Unlocked, the page does both again.
    func testALockedPageNeitherChecksNorLooks() async throws {
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        defer { overlay.update(isLocked: false, isActive: true) }
        let live = WebApp(name: "Notes", startURL: URL(string: "https://notes.tailabc123.ts.net/")!, discovered: true)
        try saveCopy(recipeBox, in: .shared, id: live.dataStoreID)
        defer { CopyStore.shared.remove(live.dataStoreID) }
        let (checking, _, _) = page(of: live, through: MembershipNode(id: "keep-warm-session-test") { nil })
        defer { checking.stop() }
        checking.pretend(gate: .ready)
        checking.hasLoadedOnce = true
        overlay.update(isLocked: true, isActive: true)
        checking.appeared()
        XCTAssertNil(checking.liveCheck, "the page checks under the lock")
        overlay.update(isLocked: false, isActive: true)
        checking.pageAppeared()
        let check = try XCTUnwrap(checking.liveCheck, "unlocked, the page doesn't check")
        // Locked from the app menu.
        overlay.update(isLocked: true, isActive: true)
        let ended = OSAllocatedUnfairLock(initialState: false)
        Task { await check.value; ended.withLock { $0 = true } }
        for _ in 0..<30 where !ended.withLock({ $0 }) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(ended.withLock { $0 }, "the check ran on under the lock")

        overlay.update(isLocked: false, isActive: true)
        let (app, node) = try await guestApp()
        let (copy, webView, _) = page(of: app, through: node)
        defer { copy.stop() }
        try await showDownAppsCopy(copy, in: webView)
        // Try Again looks for 15 seconds.
        copy.reload()
        let look = try XCTUnwrap(copy.gateTask)
        overlay.update(isLocked: true, isActive: true)
        let stopped = OSAllocatedUnfairLock(initialState: false)
        Task { await look.value; stopped.withLock { $0 = true } }
        for _ in 0..<50 where !stopped.withLock({ $0 }) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(stopped.withLock { $0 }, "the copy looked on under the lock")
        overlay.update(isLocked: false, isActive: true)
        copy.pageAppeared()
        XCTAssertNotEqual(copy.gateTask, look, "unlocked, the copy doesn't look")

        // Try Again, then Lock from the app menu while the look's probe is out: the copy stays
        // under the lock, and goes live once unlocked.
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        StubProtocol.delay = 1
        defer { StubProtocol.delay = 0 }
        node.pretend(readyWith: StubProtocol.session())
        copy.reload()
        let probing = try XCTUnwrap(copy.gateTask)
        try await Task.sleep(for: .milliseconds(300))
        overlay.update(isLocked: true, isActive: true)
        await probing.value
        XCTAssertNotNil(copy.copyMade, "the copy went live under the lock")
        overlay.update(isLocked: false, isActive: true)
        copy.pageAppeared()
        for _ in 0..<100 where copy.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(copy.copyMade, "unlocked, the copy doesn't go live")
    }

    /// A copy whose page's process ends under the lock screen looks for its computer again
    /// once unlocked, and goes live once it answers: the end stopped the look, and the page
    /// showing again starts it (see `WebCoordinator.pageAppeared`).
    func testACopyWhosePageEndsUnderTheLockGoesLiveOnceUnlocked() async throws {
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        defer { overlay.update(isLocked: false, isActive: true) }
        let (copy, webView, node) = try await downAppsCopy()
        XCTAssertEqual(copy.gate, .copy)
        overlay.update(isLocked: true, isActive: true)
        copy.webViewWebContentProcessDidTerminate(webView)
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        defer { StubProtocol.answers = [:] }
        node.pretend(readyWith: StubProtocol.session())
        overlay.update(isLocked: false, isActive: true)
        // As the pool tells its pages at the unlock, which this one isn't among.
        copy.pageAppeared()
        for _ in 0..<100 where copy.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(copy.copyMade, "unlocked, the copy doesn't go live")
    }

    /// A copy the person is using stays while its computer and app answer, probe after probe,
    /// and goes live at the first probe after they stop: what they typed isn't cleared under
    /// their hands. Touching holds it, and so does text they typed, which touches nothing,
    /// until they clear it.
    func testCopyWaitsWhileTypingBeforeGoingLive() async throws {
        let (copy, webView, node) = try await downAppsCopy()
        XCTAssertEqual(copy.gate, .copy)
        copy.lastTouch = .now
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        defer { StubProtocol.answers = [:] }
        node.pretend(readyWith: StubProtocol.session())
        copy.pageAppeared()
        // The first probe at once and the next one a retry later, both answered.
        try await Task.sleep(for: .seconds(AppLoadGate.quietRetryInterval + 1))
        XCTAssertNotNil(copy.copyMade, "the copy went live while the person touched it")
        XCTAssertEqual(copy.gate, .copy, "a live load started while the person touched the copy")

        _ = try await run("document.body.insertAdjacentHTML('beforeend', '<input id=\"note\">'); return ''", in: webView)
        try await type("Buy milk", into: "note", in: webView)
        copy.lastTouch = .now - WebCoordinator.touchHolds - 1
        // A new look, as a return to the page starts, with two probes in it.
        copy.pageAppeared()
        try await Task.sleep(for: .seconds(2 * AppLoadGate.quietRetryInterval + 1))
        XCTAssertNotNil(copy.copyMade, "the copy went live while the person typed in it")
        XCTAssertEqual(copy.gate, .copy, "a live load started while the person typed in the copy")

        try await clear("note", in: webView)
        for _ in 0..<150 where copy.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(copy.copyMade, "the copy didn't go live once the person cleared what they typed")
    }

    /// Text the person typed and then left, with Done, a tap on Save or the page's own blur,
    /// keeps the copy, probe after probe: no focus is needed to hold it.
    func testTextTypedThenLeftKeepsTheCopy() async throws {
        let (copy, webView, node) = try await downAppsCopy()
        XCTAssertEqual(copy.gate, .copy)
        _ = try await run("document.body.insertAdjacentHTML('beforeend', '<input id=\"note\">'); return ''", in: webView)
        try await type("milk", into: "note", in: webView)
        _ = try await run("document.activeElement.blur(); return ''", in: webView)
        copy.lastTouch = .now - WebCoordinator.touchHolds - 1
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        defer { StubProtocol.answers = [:] }
        node.pretend(readyWith: StubProtocol.session())
        copy.pageAppeared()
        try await Task.sleep(for: .seconds(2 * AppLoadGate.quietRetryInterval + 1))
        XCTAssertNotNil(copy.copyMade, "the copy went live with the person's text in it")
        let typed = try await run("return document.getElementById('note')?.value ?? ''", in: webView)
        XCTAssertEqual(typed, "milk", "what was typed went")
    }

    /// Text in the focused field keeps the copy through a trip to the Home Screen and Ovenlight's
    /// lock: unlocked, it stays while its computer and app answer, probe after probe. The hold
    /// reads the person's edit and the field's text, never focus or hasFocus(), and a real
    /// tap's field keeps its text through the lock and Face ID on both phones, though the
    /// iPhone's caret and hasFocus() don't come back
    /// (Sync/ovenlight/1.1.0-fable/prod-review/fixes/captures/lock-focus/notes.md). A probe that
    /// answers under the lock doesn't offer to go live, which would say the app's name there:
    /// the offer comes at the unlock.
    func testTextInTheFocusedFieldKeepsTheCopyThroughTheLock() async throws {
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        defer { overlay.update(isLocked: false, isActive: true) }
        let (copy, webView, node) = try await downAppsCopy()
        XCTAssertEqual(copy.gate, .copy)
        let main = try XCTUnwrap(OverlayPresenter.pageWindow, "no Ovenlight window")
        let holder = webView.superview
        main.addSubview(webView)
        defer { holder?.addSubview(webView) }
        XCTAssertTrue(webView.becomeFirstResponder(), "the page didn't take the keys")
        _ = try await run("document.body.insertAdjacentHTML('beforeend', '<input id=\"note\">'); return ''", in: webView)
        try await type("milk", into: "note", in: webView)
        let typing = await WebCoordinator.hasTyped(in: webView)
        XCTAssertTrue(typing, "the typing didn't count")
        copy.lastTouch = .now - WebCoordinator.touchHolds - 1

        // To the Home Screen, back to the lock screen, and unlocked.
        overlay.update(isLocked: true, isActive: false)
        overlay.update(isLocked: true, isActive: true)
        overlay.update(isLocked: false, isActive: true)
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        defer { StubProtocol.answers = [:] }
        // The computer answers a probe that went out on screen only once the lock is up.
        let probing = expectation(description: "a probe went out")
        probing.assertForOverFulfill = false
        StubProtocol.onRequest = { _ in probing.fulfill() }
        StubProtocol.delay = 2
        defer { (StubProtocol.onRequest, StubProtocol.delay) = (nil, 0) }
        node.pretend(readyWith: StubProtocol.session())
        copy.pageAppeared()
        await fulfillment(of: [probing], timeout: 10)
        overlay.update(isLocked: true, isActive: true)
        try await Task.sleep(for: .seconds(2 * StubProtocol.delay + 2))
        XCTAssertFalse(copy.offersLive, "the copy offered to go live under the lock")
        StubProtocol.delay = 0
        overlay.update(isLocked: false, isActive: true)
        // As the pool tells its pages at the unlock, which this one isn't among.
        copy.pageAppeared()
        try await Task.sleep(for: .seconds(2 * AppLoadGate.quietRetryInterval + 1))
        XCTAssertNotNil(copy.copyMade, "the copy went live after the lock")
        XCTAssertEqual(copy.gate, .copy, "a live load started after the lock")
        XCTAssertTrue(copy.offersLive, "the copy doesn't offer to go live after the unlock")
        let typed = try await run("return document.getElementById('note')?.value ?? ''", in: webView)
        XCTAssertEqual(typed, "milk", "what was typed went")
    }

    /// A copy whose page hasn't loaded goes live once its computer and app answer, under the
    /// person's touch too: no one has typed into it, and its page isn't asked.
    func testACopyWhosePageHasntLoadedGoesLiveUnderATouch() async throws {
        let (copy, _, node) = try await downAppsCopy()
        XCTAssertEqual(copy.gate, .copy)
        // As when the computer answers before the copy's page has loaded.
        copy.hasLoadedOnce = false
        // A touch that never stops holding: only the page not having loaded lets the copy go.
        copy.lastTouch = .distantFuture
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        defer { StubProtocol.answers = [:] }
        node.pretend(readyWith: StubProtocol.session())
        copy.pageAppeared()
        for _ in 0..<100 where copy.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(copy.copyMade, "a copy whose page hadn't loaded waited for the person")
    }

    /// A copy whose page focuses its own empty field, as a chat box or a search box does on
    /// load, goes live once its computer and app answer: nobody is typing.
    func testACopyWhosePageFocusesItsOwnFieldGoesLive() async throws {
        let (copy, webView, node) = try await downAppsCopy()
        XCTAssertEqual(copy.gate, .copy)
        _ = try await webView.callAsyncJavaScript("""
            document.body.insertAdjacentHTML('beforeend', '<input id="ask" autofocus>');
            document.getElementById('ask').focus();
            """, contentWorld: .page)
        let focused = try await run("return document.activeElement.id", in: webView)
        XCTAssertEqual(focused, "ask", "the field didn't take focus")
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        defer { StubProtocol.answers = [:] }
        node.pretend(readyWith: StubProtocol.session())
        copy.pageAppeared()
        // Within two retries.
        for _ in 0..<130 where copy.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(copy.copyMade, "an empty field the page focused held the copy")
    }

    /// A copy whose page fills a field and focuses another, as a remembered name beside a
    /// message box focused on load, goes live once its computer and app answer: the text is the
    /// page's own.
    func testACopyWhosePageFillsAndFocusesItsOwnFieldGoesLive() async throws {
        try await goesLive(after: """
            document.body.insertAdjacentHTML('beforeend', '<input value="Sam"><textarea id="message"></textarea>');
            document.getElementById('message').focus();
            return document.activeElement.id;
            """, "message", "the page's own text held the copy")
    }

    /// Runs `steps` in a copy's page, which answer `answer` once they took, and checks the copy
    /// goes live once its computer and app answer, within two retries.
    private func goesLive(after steps: String, _ answer: String, _ message: String) async throws {
        let (copy, webView, node) = try await downAppsCopy()
        XCTAssertEqual(copy.gate, .copy)
        let took = try await run(steps, in: webView)
        XCTAssertEqual(took, answer, "the page's steps didn't take")
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        defer { StubProtocol.answers = [:] }
        node.pretend(readyWith: StubProtocol.session())
        copy.pageAppeared()
        for _ in 0..<130 where copy.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(copy.copyMade, message)
    }

    /// A change the copy turns down says "Not saved" when the person just typed, as a box
    /// that empties as it sends does on Enter, and not when the page sends one by itself
    /// beside a field it focused.
    func testAWriteRightAfterTypingSaysNotSaved() async throws {
        let (copy, webView, _) = try await downAppsCopy()
        _ = try await run("""
            document.body.insertAdjacentHTML('beforeend', '<input id="item" autofocus>');
            document.getElementById('item').focus();
            await fetch('/api/items', { method: 'POST', body: '{}' }).catch(() => {});
            return '';
            """, in: webView)
        try await Task.sleep(for: .seconds(1))
        XCTAssertEqual(copy.refusedWrites, 0, "the page's own write beside its own focus said Not saved")
        try await type("milk", into: "item", in: webView)
        _ = try await run("""
            document.getElementById('item').value = '';
            await fetch('/api/items', { method: 'POST', body: '{}' }).catch(() => {});
            return '';
            """, in: webView)
        for _ in 0..<40 where copy.refusedWrites == 0 { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertEqual(copy.refusedWrites, 1, "the person's write didn't say Not saved")
    }

    /// Try Again over a copy the person is using goes live at once: they asked for it.
    func testTryAgainGoesLiveWhileTyping() async throws {
        let (copy, _, node) = try await downAppsCopy()
        XCTAssertEqual(copy.gate, .copy)
        copy.lastTouch = .now
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
        defer { StubProtocol.answers = [:] }
        node.pretend(readyWith: StubProtocol.session())
        copy.reload()
        XCTAssertTrue(copy.lookingForLive, "Try Again doesn't look")
        // Within a retry, so the first probe went live, with the touch still holding.
        for _ in 0..<50 where copy.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(copy.copyMade, "Try Again didn't go live while the person used the copy")
        XCTAssertGreaterThan(copy.lastTouch, .now - WebCoordinator.touchHolds, "the touch no longer held")
    }

    /// Live again comes only where the copy's label could have shown: a copy left before its
    /// page shows adds none, and one left after it shows adds one.
    func testLiveAgainComesOnlyAfterACopyThatShowed() async throws {
        defer { StubProtocol.answers = [:] }
        for shown in [false, true] {
            let (copy, webView, node) = try await downAppsCopy()
            if shown {
                for _ in 0..<50 where !copy.pageShows { try await Task.sleep(for: .milliseconds(100)) }
                XCTAssertTrue(copy.pageShows, "the copy's page didn't show")
            } else {
                // As when the computer answers before the copy's page has loaded.
                copy.hasLoadedOnce = false
            }
            let back = copy.backLive
            StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8)), "/": (200, ["Content-Type": "text/html"], Data())]
            node.pretend(readyWith: StubProtocol.session())
            copy.pageAppeared()
            for _ in 0..<100 where copy.copyMade != nil { try await Task.sleep(for: .milliseconds(50)) }
            XCTAssertNil(copy.copyMade, "the copy didn't go live")
            try await simulateLive("/", "<p>Live</p>", in: webView)
            for _ in 0..<20 where copy.returnTo != nil { try await Task.sleep(for: .milliseconds(50)) }
            XCTAssertNil(copy.returnTo, "the live page didn't count")
            XCTAssertEqual(copy.backLive, back + (shown ? 1 : 0), shown ? "no Live again after a copy that showed" : "Live again after a copy that never showed")
        }
    }

    /// An end the person can't see, in the app switcher, leaves Try Again's look over a copy
    /// to go on back in front, as it does with no end.
    func testTryAgainsLookGoesOnPastAnUnseenEnd() async throws {
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        defer { overlay.update(isLocked: false, isActive: true) }
        let (copy, webView, _) = try await downAppsCopy()
        // Try Again looks for 15 seconds, and finds no computer.
        copy.reload()
        XCTAssertTrue(copy.lookingForLive, "Try Again doesn't look")
        overlay.update(isLocked: false, isActive: false)
        copy.webViewWebContentProcessDidTerminate(webView)
        let stopped = copy.gateTask
        overlay.update(isLocked: false, isActive: true)
        copy.pageAppeared(cameToFront: true)
        XCTAssertTrue(copy.lookingForLive, "the copy stopped saying it's looking")
        XCTAssertNotEqual(copy.gateTask, stopped, "back in front, the look didn't go on")
    }

    /// A live page back on screen whose computer is gone gives way to its copy, unless the
    /// person has touched it since it came back: they're using it. The next return checks
    /// anew.
    func testATouchedPageStaysLiveWhenItsComputerGoes() async throws {
        // The check outlasts the sweep, which would take the copies with it.
        try await waitOutTheLaunchSweep()
        let touched = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        let untouched = WebApp(name: "Notes", startURL: URL(string: "https://notes.tailabc123.ts.net/")!, discovered: true)
        for app in [touched, untouched] { try saveCopy(recipeBox, in: .shared, id: app.dataStoreID) }
        defer { for app in [touched, untouched] { CopyStore.shared.remove(app.dataStoreID) } }
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let pages = [touched, untouched].map { page(of: $0, through: node) }
        defer { pages.forEach { $0.0.stop() } }
        for (coordinator, webView, _) in pages {
            webView.loadHTMLString("<p>Live</p>", baseURL: coordinator.app.startURL)
            for _ in 0..<50 where !coordinator.hasLoadedOnce { try await Task.sleep(for: .milliseconds(100)) }
            coordinator.pretend(gate: .ready)
            coordinator.appeared()
        }
        let checks = pages.compactMap { $0.0.liveCheck }
        XCTAssertEqual(checks.count, 2, "a page doesn't check")
        try await Task.sleep(for: .seconds(1))
        let watcher = try XCTUnwrap(pages[0].1.gestureRecognizers?.compactMap { $0 as? TouchWatcher }.first)
        watcher.touchesBegan([], with: UIEvent())
        // Their node isn't up, which the check gives 30 seconds.
        for check in checks { await check.value }
        XCTAssertNil(pages[0].0.copyMade, "the touched page gave way to its copy")
        XCTAssertNotNil(pages[1].0.copyMade, "the untouched page kept its place")
        // No probe missed, since the node wasn't up: nothing blamed the computer.
        XCTAssertFalse(pages[0].0.calls.failing, "a node that wasn't up blamed the computer")

        // The next return, with the node up and the computer gone: the touched page stays, and
        // says it can't reach the computer.
        computerAway(node)
        let (coordinator, webView, _) = pages[0]
        coordinator.appeared()
        let check = try XCTUnwrap(coordinator.liveCheck, "the page didn't check on its return")
        try await Task.sleep(for: .milliseconds(300))
        watcher.touchesBegan([], with: UIEvent())
        await check.value
        XCTAssertNil(coordinator.copyMade, "the touched page gave way to its copy")
        XCTAssertTrue(coordinator.calls.failing, "the touched page didn't say it can't reach its computer")
        let text = try await run("return document.body.innerText", in: webView)
        XCTAssertEqual(text, "Live", "the label changed the page")
    }

    /// A live page back on screen whose computer is gone stays when text the person typed is
    /// still in it, focused or not, as after Done or a tap on Save. One whose page focused its
    /// own empty field, as a search box does on load, gives way to its copy: no one typed.
    func testALivePageTypedInStaysWhenItsComputerGoes() async throws {
        try await waitOutTheLaunchSweep()
        let typed = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        let focused = WebApp(name: "Notes", startURL: URL(string: "https://notes.tailabc123.ts.net/")!, discovered: true)
        for app in [typed, focused] { try saveCopy(recipeBox, in: .shared, id: app.dataStoreID) }
        defer { for app in [typed, focused] { CopyStore.shared.remove(app.dataStoreID) } }
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let pages = [typed, focused].map { page(of: $0, through: node) }
        defer { pages.forEach { $0.0.stop() } }
        for (coordinator, webView, _) in pages {
            webView.loadHTMLString("<input id='note'>", baseURL: coordinator.app.startURL)
            for _ in 0..<50 where !coordinator.hasLoadedOnce { try await Task.sleep(for: .milliseconds(100)) }
        }
        try await type("milk", into: "note", in: pages[0].1)
        _ = try await run("document.activeElement.blur(); return ''", in: pages[0].1)
        _ = try await run("document.getElementById('note').focus(); return ''", in: pages[1].1)
        for (coordinator, _, _) in pages {
            coordinator.pretend(gate: .ready)
            coordinator.appeared()
        }
        let checks = pages.compactMap { $0.0.liveCheck }
        XCTAssertEqual(checks.count, 2, "a page doesn't check")
        // Their node isn't up, which the check gives 30 seconds.
        for check in checks { await check.value }
        XCTAssertNil(pages[0].0.copyMade, "the page typed in gave way to its copy")
        XCTAssertNotNil(pages[1].0.copyMade, "the page's own focus kept its place")
    }

    /// A live page back on screen whose computer doesn't answer gives way after one missed
    /// probe when the computer missed a moment ago, and after `liveReachTimeout` of probes
    /// when nothing is known, rather than `reachTimeout`.
    func testALivePageGivesWayAfterFewerMisses() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        for answers in [[appHost: false], nil] as [[String: Bool]?] {
            let (app, node) = try await guestApp()
            computerAway(node, answering: answers)
            let (coordinator, webView, _) = page(of: app, through: node)
            defer { coordinator.stop() }
            webView.loadHTMLString("<p>Live</p>", baseURL: app.startURL)
            for _ in 0..<50 where !coordinator.hasLoadedOnce { try await Task.sleep(for: .milliseconds(100)) }
            coordinator.pretend(gate: .ready)
            let before = RefusedProtocol.refused
            var probes: Int?
            let watch = coordinator.$copyMade.sink { if $0 != nil, probes == nil { probes = RefusedProtocol.refused - before } }
            defer { watch.cancel() }
            let start = ContinuousClock.now
            coordinator.appeared()
            await (try XCTUnwrap(coordinator.liveCheck)).value
            let took = ContinuousClock.now - start
            XCTAssertNotNil(coordinator.copyMade, "the page didn't give way")
            if answers != nil {
                XCTAssertEqual(probes, 1, "a computer that just missed got more than one probe")
            } else {
                XCTAssertGreaterThanOrEqual(try XCTUnwrap(probes), 2, "one probe gave up on a computer nothing was known of")
                XCTAssertGreaterThanOrEqual(took, .seconds(AppLoadGate.liveReachTimeout))
                XCTAssertLessThan(took, .seconds(AppLoadGate.reachTimeout), "it probed as long as the gate")
            }
        }
    }

    /// A live page back on screen whose computer its network lists offline gets one probe, as
    /// one that missed a moment ago does: the listing may be from before the computer came
    /// back, so the page gives way only once the probe misses, and stays when it answers. One
    /// carrying a share probes for the gate's 10 seconds all the same. A guest's, once its
    /// network has reported its computers online.
    func testALivePageWhoseComputerIsListedOfflineGetsOneProbe() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let offline = try XCTUnwrap(TailnetStatus.decode(Data(
            #"{"BackendState":"Running","Self":{"Online":true},"Peer":{"p0":{"DNSName":"\#(appHost).","Online":false}}}"#.utf8)))
        for (answering, sharing) in [(false, false), (true, false), (false, true)] {
            let (app, node) = try await guestApp()
            let membership = try XCTUnwrap(app.membershipID)
            UserDefaults.standard.set(true, forKey: "onlineReported.\(membership)")
            addTeardownBlock { UserDefaults.standard.removeObject(forKey: "onlineReported.\(membership)") }
            if answering { computerBack(node) } else { computerAway(node) }
            node.pretend(status: offline)
            XCTAssertTrue(node.isListedOffline(appHost))
            XCTAssertFalse(node.missedLately(appHost))
            let (coordinator, webView, _) = page(of: app, through: node)
            defer { coordinator.stop() }
            webView.loadHTMLString("<p>Live</p>", baseURL: app.startURL)
            for _ in 0..<50 where !coordinator.hasLoadedOnce { try await Task.sleep(for: .milliseconds(100)) }
            coordinator.pretend(gate: .ready)
            // Its load goes to the computer, which never answers, so the share stays on its way.
            if sharing { coordinator.share(URLRequest(url: app.startURL.appending(path: "share"))) }
            XCTAssertEqual(coordinator.pendingShare != nil, sharing)
            let before = RefusedProtocol.refused
            var probes: Int?
            let watch = coordinator.$copyMade.sink { if $0 != nil, probes == nil { probes = RefusedProtocol.refused - before } }
            defer { watch.cancel() }
            let start = ContinuousClock.now
            coordinator.appeared()
            await (try XCTUnwrap(coordinator.liveCheck)).value
            let took = ContinuousClock.now - start
            if answering {
                XCTAssertNil(coordinator.copyMade, "gave way to its copy though its computer answered")
            } else if sharing {
                XCTAssertNotNil(coordinator.copyMade, "the page carrying a share didn't give way")
                XCTAssertGreaterThanOrEqual(took, .seconds(AppLoadGate.reachTimeout), "the page carrying a share probed for less than the gate's time")
            } else {
                XCTAssertNotNil(coordinator.copyMade, "the page didn't give way")
                XCTAssertEqual(probes, 1, "a computer listed offline didn't get exactly one probe")
            }
        }
    }

    /// An untouched live page back on screen whose computer is gone gives way to its labelled copy
    /// with no Can't reach at any moment before it, whether its computer is silent or refuses at
    /// once, known away (one probe) or not (5 seconds of probes): one event, one message.
    func testAnUntouchedPageGoesToItsCopyWithNoLabelFirst() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let cases: [(silent: Bool, answers: [String: Bool]?)] = [(true, nil), (true, [appHost: false]), (false, nil), (false, [appHost: false])]
        for (silent, answers) in cases {
            let named = "\(silent ? "silent" : "refused"), \(answers == nil ? "nothing known" : "known away")"
            let (app, node) = try await guestApp()
            if silent { computerSilent(node, answering: answers) } else { computerAway(node, answering: answers) }
            let (coordinator, _) = try await livePage(of: app, through: node)
            let start = ContinuousClock.now
            coordinator.appeared()
            let check = try XCTUnwrap(coordinator.liveCheck, named)
            // When the label first shows with the live page under it: polled, for one that stays a
            // while, and at each change the page publishes, the copy's own included, for one that
            // shows only as the copy opens.
            let said = FirstSaid()
            let note = { @MainActor in
                if said.at == nil, coordinator.calls.failing, coordinator.copyMade == nil { said.at = ContinuousClock.now - start }
            }
            let saying = coordinator.objectWillChange.sink { _ in MainActor.assumeIsolated { note() } }
            let watching = Task { @MainActor in
                while !Task.isCancelled {
                    note()
                    try? await Task.sleep(for: .milliseconds(50))
                }
            }
            await check.value
            watching.cancel()
            saying.cancel()
            XCTAssertNotNil(coordinator.copyMade, "\(named): the page didn't give way")
            XCTAssertFalse(coordinator.calls.failing, "\(named): the label stayed under the copy")
            XCTAssertNil(said.at, "\(named): the label showed before the copy")
        }
    }

    /// A live page with no copy, as a guest's whose owner keeps none for guests, says it can't
    /// reach its computer on its return all the same, and keeps its page.
    func testAPageWithNoCopySaysItCantReachOnReturn() async throws {
        let (coordinator, webView, _) = try await cantReachWithNoCopy()
        XCTAssertNil(coordinator.copyMade, "a page with no copy changed")
        let text = try await run("return document.body.innerText", in: webView)
        XCTAssertEqual(text, "Live", "the label changed the page")
    }

    /// The label goes as the computer first answers, a look of its own on screen finding it,
    /// with Live again.
    func testCantReachClearsWithLiveAgainAtTheFirstReach() async throws {
        let (coordinator, _, node) = try await cantReachWithNoCopy()
        addTeardownBlock { StubProtocol.answers = [:] }
        let back = coordinator.backLive
        computerBack(node)
        // Its looks come every few seconds.
        for _ in 0..<200 where coordinator.calls.failing { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertFalse(coordinator.calls.failing, "the label stayed after the computer answered")
        XCTAssertEqual(coordinator.backLive, back + 1, "no Live again as the label went")
    }

    /// A lock or the app switcher while the return's probe is out: the page has left the
    /// screen, so its miss says nothing, there or over the cover, and isn't kept for later.
    func testALockOrTheAppSwitcherDuringTheProbeSaysNothing() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        defer { overlay.update(isLocked: false, isActive: true) }
        for locked in [true, false] {
            let named = locked ? "under the lock" : "in the app switcher"
            let (app, node) = try await guestApp()
            computerSilent(node)
            let (coordinator, _) = try await livePage(of: app, through: node)
            coordinator.appeared()
            let check = try XCTUnwrap(coordinator.liveCheck, named)
            // The probe goes a second in, and is out for 4 seconds.
            try await Task.sleep(for: .seconds(2))
            overlay.update(isLocked: locked, isActive: locked)
            await check.value
            XCTAssertFalse(coordinator.calls.failing, "the label came \(named)")
            XCTAssertNil(coordinator.calls.missedSince, "the miss \(named) was kept for later")
            XCTAssertNil(coordinator.copyMade, "the copy came \(named)")
            overlay.update(isLocked: false, isActive: true)
        }
    }

    /// A guest's live page back on screen whose node was started again while its computer is
    /// listed online but silent, as one whose connector is paused: the node is up and retrying
    /// with no computer answering it all through the return's check (`nodeRetrying`), at its
    /// look `attempt`. `copy` keeps the app's copy, and `touched` touches the page as it comes
    /// back. With its check, and when it came back.
    private func backWithItsNodeRetrying(copy: Bool = true, touched: Bool = false, attempt: Int = 4) async throws
        -> (coordinator: WebCoordinator, webView: WKWebView, node: MembershipNode, check: Task<Void, Never>, back: ContinuousClock.Instant) {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (app, node) = try await guestApp()
        if !copy { CopyStore.shared.remove(app.dataStoreID) }
        computerSilent(node)
        let (coordinator, webView) = try await livePage(of: app, through: node)
        nodeRetrying(node, attempt: attempt)
        let back = ContinuousClock.now
        coordinator.appeared()
        let check = try XCTUnwrap(coordinator.liveCheck, "the page didn't check on its return")
        if touched {
            try await Task.sleep(for: .milliseconds(300))
            let watcher = try XCTUnwrap(webView.gestureRecognizers?.compactMap { $0 as? TouchWatcher }.first)
            watcher.touchesBegan([], with: UIEvent())
        }
        return (coordinator, webView, node, check, back)
    }

    /// `node` started again and up, retrying at its look `attempt` with no computer answering
    /// it, or at 0 still connecting, until a test moves it.
    private func nodeRetrying(_ node: MembershipNode, attempt: Int) {
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        for _ in 0..<attempt { node.pretend(.unreachable) }
        XCTAssertEqual(node.state, attempt == 0 ? .connecting : .retrying(attempt: attempt), "the node isn't at its look \(attempt)")
    }

    /// A touched page back on screen whose node's second look fails while the check watches
    /// says it can't reach its computer then, well before the node's `AppLoadGate.nodeTimeout`,
    /// as two probes that missed would, and keeps its page. Its first look said nothing. Once
    /// the computer answers the node, the label goes with Live again.
    func testATouchedReturnSaysItCantReachAsTheNodesSecondLookFails() async throws {
        let (coordinator, webView, node, check, _) = try await backWithItsNodeRetrying(touched: true, attempt: 1)
        addTeardownBlock { StubProtocol.answers = [:] }
        try await Task.sleep(for: .seconds(2))
        XCTAssertFalse(coordinator.calls.failing, "the first look said it can't reach")
        let said = try await secondLookFails(node, coordinator)
        await check.value
        XCTAssertLessThan(said, .seconds(2), "the label waited past the check's next step")
        XCTAssertEqual(node.state, .retrying(attempt: 2), "the node moved on")
        XCTAssertNil(coordinator.copyMade, "the touched page gave way to its copy")
        let text = try await run("return document.body.innerText", in: webView)
        XCTAssertEqual(text, "Live", "the label changed the page")
        let live = coordinator.backLive
        computerBack(node)
        for _ in 0..<200 where coordinator.calls.failing { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertFalse(coordinator.calls.failing, "the label stayed after the computer answered")
        XCTAssertEqual(coordinator.backLive, live + 1, "no Live again as the label went")
    }

    /// The node's look after `nodeRetrying`'s fails: how long from then the page took to say it
    /// can't reach the computer, within 5 seconds.
    private func secondLookFails(_ node: MembershipNode, _ coordinator: WebCoordinator) async throws -> Duration {
        let failed = ContinuousClock.now
        node.pretend(.unreachable)
        for _ in 0..<100 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertTrue(coordinator.calls.failing, "the node's failed look didn't say it can't reach the computer")
        return ContinuousClock.now - failed
    }

    /// The same with no copy, as a guest's whose owner keeps none for guests: the page says it
    /// can't reach its computer as the node's second look fails, and keeps its page. A node that
    /// then waits for approval takes the label away without Live again: approval has its own
    /// screen.
    func testAReturnWithNoCopyWhoseNodeIsStillRetryingSaysItCantReach() async throws {
        let (coordinator, webView, node, check, _) = try await backWithItsNodeRetrying(copy: false, attempt: 1)
        try await Task.sleep(for: .seconds(2))
        let said = try await secondLookFails(node, coordinator)
        await check.value
        XCTAssertLessThan(said, .seconds(2), "the label waited past the check's next step")
        XCTAssertNil(coordinator.copyMade, "a page with no copy changed")
        let text = try await run("return document.body.innerText", in: webView)
        XCTAssertEqual(text, "Live", "the label changed the page")
        let live = coordinator.backLive
        node.pretend(.backend(state: "NeedsMachineAuth", authURL: nil))
        for _ in 0..<120 where coordinator.calls != CallWatch() { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertEqual(coordinator.calls, CallWatch(), "approval was called the computer's fault")
        XCTAssertEqual(coordinator.backLive, live, "approval said Live again")
    }

    /// Untouched, with a copy, the page gives way to it as the node's second look fails, with no
    /// label at any point: none shows or is announced as the copy takes over.
    func testAnUntouchedReturnWhoseNodeIsStillRetryingGivesWayToItsCopy() async throws {
        let (coordinator, _, node, check, _) = try await backWithItsNodeRetrying(attempt: 1)
        try await Task.sleep(for: .seconds(2))
        let failed = ContinuousClock.now
        node.pretend(.unreachable)
        var labeled = false
        for _ in 0..<1000 where coordinator.copyMade == nil {
            labeled = labeled || coordinator.calls.failing
            try await Task.sleep(for: .milliseconds(10))
        }
        let took = ContinuousClock.now - failed
        await check.value
        XCTAssertFalse(labeled, "the label showed as the copy took over")
        XCTAssertNotNil(coordinator.copyMade, "the untouched page didn't give way")
        XCTAssertLessThan(took, .seconds(5), "the copy waited past the second look")
        XCTAssertFalse(coordinator.calls.failing, "the label stayed under the copy")
    }

    /// A return whose node is still at its first look as its wait ends blames nothing: the node
    /// came up late, and the first handshake it lost is what the retries are for. Its first look
    /// fails while the check watches.
    func testAReturnWhoseNodeIsAtItsFirstLookBlamesNothing() async throws {
        let (coordinator, _, node, check, _) = try await backWithItsNodeRetrying(copy: false, attempt: 0)
        try await Task.sleep(for: .seconds(2))
        node.pretend(.unreachable)
        await check.value
        XCTAssertEqual(node.state, .retrying(attempt: 1), "the node wasn't at its first look still")
        XCTAssertFalse(coordinator.calls.failing, "a first look blamed the computer")
        XCTAssertNil(coordinator.calls.missedSince, "a first look counted a miss")
    }

    /// A return whose node can't tell whether the computer answers blames nothing as its wait
    /// ends: not with the phone offline, which is the phone's to say, nor with a node waiting for
    /// approval, which has its own screen, nor with a node that's off, starting, connecting or
    /// failed (not stuck), which isn't up to ask.
    func testAReturnWhoseNodeCantSayBlamesNothing() async throws {
        // Five of its six cases wait out the node's 30 seconds: about 157 s, past the default 2 minutes.
        executionTimeAllowance = 300
        for named in ["offline", "approval", "off", "starting", "connecting", "failed"] {
            let (coordinator, _, node, check, _) = try await backWithItsNodeRetrying(copy: false)
            switch named {
            case "offline": NetworkPath.shared.pretend(satisfied: false)
            case "approval": node.pretend(.backend(state: "NeedsMachineAuth", authURL: nil))
            case "starting": node.pretend(.start)
            case "connecting":
                node.pretend(.start)
                node.pretend(.backend(state: "Running", authURL: nil))
            case "failed": node.pretend(.backend(state: "Stopped", authURL: nil))
            default: node.pretend(.stop)
            }
            await check.value
            XCTAssertFalse(node.state.isStuck, "\(named): the node is stuck, which ends the check")
            XCTAssertFalse(coordinator.calls.failing, "\(named): blamed the computer")
            XCTAssertNil(coordinator.calls.missedSince, "\(named): counted a miss")
            NetworkPath.shared.pretend(satisfied: true)
        }
    }

    /// A call that reaches the computer during the node's wait means it isn't gone: the node's
    /// next failed look blames nothing, and with a copy the page stays live.
    func testACallThatReachesTheComputerDuringTheNodesWaitBlamesNothing() async throws {
        for copy in [false, true] {
            let (coordinator, _, node, check, _) = try await backWithItsNodeRetrying(copy: copy, attempt: 1)
            try await Task.sleep(for: .seconds(2))
            coordinator.called(reached: true)
            // The node's second look fails after the call reached the computer.
            node.pretend(.unreachable)
            await check.value
            XCTAssertFalse(coordinator.calls.failing, "the page said it can't reach a computer that answered")
            XCTAssertNil(coordinator.calls.missedSince, "a computer that answered counted a miss")
            if copy { XCTAssertNil(coordinator.copyMade, "a computer that answered gave way to its copy") }
        }
    }

    /// A lock or the app switcher during the node's wait ends the check with nothing said: the
    /// page has left the screen, and the wait would count the time away against the computer.
    func testALockOrTheAppSwitcherDuringTheNodesWaitSaysNothing() async throws {
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        defer { overlay.update(isLocked: false, isActive: true) }
        for locked in [true, false] {
            let named = locked ? "under the lock" : "in the app switcher"
            let (coordinator, _, _, check, _) = try await backWithItsNodeRetrying(copy: false)
            try await Task.sleep(for: .seconds(2))
            overlay.update(isLocked: locked, isActive: locked)
            let left = ContinuousClock.now
            await check.value
            XCTAssertLessThan(ContinuousClock.now - left, .seconds(3), "the check went on \(named)")
            XCTAssertFalse(coordinator.calls.failing, "the label came \(named)")
            XCTAssertNil(coordinator.calls.missedSince, "a miss came \(named)")
            XCTAssertNil(coordinator.copyMade, "the copy came \(named)")
            overlay.update(isLocked: false, isActive: true)
        }
    }

    /// A node whose second look failed before the page showed, as under the lock after a slow
    /// unlock, decides nothing on looks the check didn't watch: the page says it can't reach the
    /// computer once a look fails while it watches.
    func testAReturnWhoseNodeFailedItsLooksBeforeThePageShowedWaitsForTheNext() async throws {
        let (coordinator, _, node, check, _) = try await backWithItsNodeRetrying(copy: false, attempt: 2)
        try await Task.sleep(for: .seconds(4))
        XCTAssertFalse(coordinator.calls.failing, "looks before the page showed said it can't reach")
        node.pretend(.unreachable)
        for _ in 0..<40 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertTrue(coordinator.calls.failing, "a look that failed while the check watched said nothing")
        await check.value
    }

    /// A phone offline at any step since the page came back decides nothing early, since its
    /// node's looks may have failed on the phone's own network: the node's 30 seconds decide, as
    /// before.
    func testAReturnOfflineAtAStepWaitsForTheNodesThirtySeconds() async throws {
        let (coordinator, _, node, check, back) = try await backWithItsNodeRetrying(copy: false, attempt: 1)
        NetworkPath.shared.pretend(satisfied: false)
        try await Task.sleep(for: .milliseconds(1_500))
        NetworkPath.shared.pretend(satisfied: true)
        node.pretend(.unreachable)
        try await Task.sleep(for: .seconds(3))
        XCTAssertFalse(coordinator.calls.failing, "a phone offline at a step decided early")
        await check.value
        XCTAssertTrue(coordinator.calls.failing, "the node's 30 seconds said nothing")
        XCTAssertGreaterThanOrEqual(ContinuousClock.now - back, .seconds(AppLoadGate.nodeTimeout), "the label came before the node's wait was up")
    }

    /// Try Again after the label a node's second look brought takes the node's next failed look
    /// as its answer, rather than the node's 30 seconds. The look that brought the label doesn't
    /// answer it.
    func testTryAgainAfterTheNodesSecondLookTakesItsNextLook() async throws {
        let (coordinator, _, node, check, _) = try await backWithItsNodeRetrying(copy: false, attempt: 1)
        try await Task.sleep(for: .seconds(2))
        node.pretend(.unreachable)
        await check.value
        XCTAssertTrue(coordinator.calls.failing, "the second look said nothing")
        coordinator.tryCallsAgain()
        XCTAssertTrue(coordinator.calls.looking, "Try Again isn't looking")
        try await Task.sleep(for: .seconds(AppLoadGate.quietRetryInterval + 1))
        XCTAssertTrue(coordinator.calls.looking, "a look that failed before the tap answered Try Again")
        let failed = ContinuousClock.now
        node.pretend(.unreachable)
        for _ in 0..<160 where coordinator.calls.looking { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertFalse(coordinator.calls.looking, "Try Again waited past the node's next look")
        XCTAssertLessThan(ContinuousClock.now - failed, .seconds(AppLoadGate.quietRetryInterval + 1), "Try Again waited past its next step")
        XCTAssertTrue(coordinator.calls.failing, "Can't reach went while the computer stayed silent")
    }

    /// Try Again over a copy restarts a ready node that no computer has answered since it
    /// started, as one that came up while its computer slept, once for two quick taps. The copy
    /// stays on screen, looking, while the node starts again.
    func testTryAgainOverACopyRestartsANodeNoComputerHasAnswered() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp(control: Self.refusingControl)
        computerAway(node, answering: [appHost: false], heardNothing: true)
        let (coordinator, _, _) = try await openToItsCopy(app, through: node, within: .seconds(5))
        // The copy's look probes as it opens: its probe goes out before the tap.
        try await Task.sleep(for: .milliseconds(500))
        let refused = RefusedProtocol.refused
        var lookedThroughTheOldNode = false
        let restarted = try await restarts(of: node, aSecondOn: { lookedThroughTheOldNode = RefusedProtocol.refused > refused }) {
            coordinator.reload()
        }
        XCTAssertEqual(restarted, 1, "two quick taps didn't restart the node once")
        XCTAssertFalse(lookedThroughTheOldNode, "the copy looked through the node being closed")
        XCTAssertNotNil(coordinator.copyMade, "the copy went as the node started again")
        XCTAssertEqual(coordinator.gate, .copy)
        XCTAssertTrue(coordinator.lookingForLive, "the copy doesn't say it's looking")
    }

    /// Try Again on Can't Reach, for an app with no copy whose page never loaded, restarts a ready
    /// node that no computer has answered since it started once its look through the node misses,
    /// once for two quick taps.
    func testTryAgainOnCantReachRestartsANodeNoComputerHasAnswered() async throws {
        let (coordinator, node) = try await cantReachBeforeItsFirstPage()
        let restarted = try await restarts(of: node) { coordinator.reload() }
        XCTAssertEqual(restarted, 1, "two quick taps didn't restart the node once")
        XCTAssertFalse(coordinator.hasLoadedOnce)
    }

    /// Try Again on Can't Reach looks through the node first: a computer that answers it, awake
    /// again with its path working, loads the app with no restart.
    func testTryAgainOnCantReachLoadsWithNoRestartWhenTheComputerAnswers() async throws {
        let (coordinator, node) = try await cantReachBeforeItsFirstPage()
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8))]
        node.pretend(readyWith: StubProtocol.session(), heardNothing: true)
        let restarted = try await restarts(of: node) { coordinator.reload() }
        XCTAssertEqual(restarted, 0, "Try Again restarted a node its computer answered")
        XCTAssertEqual(node.state, .ready)
        XCTAssertNotEqual(coordinator.gate, .unreachable, "the app didn't go on to load")
    }

    /// A second Try Again on Can't Reach while the first one's look is still out cuts that look
    /// short, which restarts nothing: with the computer answering by then, the app loads with no
    /// restart.
    func testASecondTryAgainOverALookStillOutRestartsNothingForIt() async throws {
        let (coordinator, node) = try await cantReachBeforeItsFirstPage()
        node.pretend(readyWith: Self.silentSession(), heardNothing: true)
        let stops = stopsCounted(of: node)
        coordinator.reload()
        try await Task.sleep(for: .seconds(1))
        StubProtocol.answers = ["/__ovenlight/whoami": (200, [:], Data("{}".utf8))]
        node.pretend(readyWith: StubProtocol.session(), heardNothing: true)
        coordinator.reload()
        try await Task.sleep(for: .seconds(2))
        XCTAssertEqual(stops.count, 0, "the look the second tap cut short restarted the node")
        XCTAssertNotEqual(coordinator.gate, .unreachable, "the app didn't go on to load")
    }

    /// A page dropped while Try Again's look on Can't Reach is out, as the pool drops one, restarts
    /// no node.
    func testAPageDroppedDuringTryAgainsLookRestartsNoNode() async throws {
        let (coordinator, node) = try await cantReachBeforeItsFirstPage()
        node.pretend(readyWith: Self.silentSession(), heardNothing: true)
        let stops = stopsCounted(of: node)
        coordinator.reload()
        try await Task.sleep(for: .seconds(1))
        coordinator.stop()
        try await Task.sleep(for: .seconds(2))
        XCTAssertEqual(stops.count, 0, "the dropped page's look restarted the node")
    }

    /// A session whose requests never answer, as a node's to a computer that takes the connection
    /// and says nothing.
    private static func silentSession() -> URLSession {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [SilentProtocol.self]
        return URLSession(configuration: configuration)
    }

    /// Counts `node`'s stops from now until the test ends.
    private func stopsCounted(of node: MembershipNode) -> Counter {
        let counter = Counter()
        let watch = node.$state.dropFirst().sink { if $0 == .idle { counter.count += 1 } }
        addTeardownBlock { watch.cancel() }
        return counter
    }

    private final class Counter { var count = 0 }

    /// Reopening an app that shows Can't Reach tries again with its node as it is: a restart at
    /// every open would never let the node settle while its computer sleeps.
    func testReopeningCantReachRestartsNoNode() async throws {
        let (coordinator, node) = try await cantReachBeforeItsFirstPage()
        let restarted = try await restarts(of: node) { coordinator.reload(reopening: true) }
        XCTAssertEqual(restarted, 0, "a reopen restarted the node")
        XCTAssertEqual(node.state, .ready)
    }

    /// Can't Reach for a guest's app with no copy whose page never loaded, through a ready node
    /// that no computer has answered since it started.
    private func cantReachBeforeItsFirstPage() async throws -> (WebCoordinator, MembershipNode) {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (app, node) = try await guestApp(control: Self.refusingControl)
        CopyStore.shared.remove(app.dataStoreID)
        computerAway(node, heardNothing: true)
        let (coordinator, _, _) = page(of: app, through: node)
        addTeardownBlock { @MainActor in coordinator.stop() }
        coordinator.pretend(gate: .unreachable)
        return (coordinator, node)
    }

    /// Try Again under a live page's Can't reach restarts a ready node that no computer has
    /// answered since it started, once for two quick taps. The page stays as it is, looking for
    /// the new node, and no look goes through the node being closed.
    func testTryAgainUnderCantReachRestartsANodeNoComputerHasAnswered() async throws {
        let (coordinator, _, node) = try await cantReachWithNoCopy(heardNothing: true)
        // The calls' look probes as the check ends: its probe goes out before the tap.
        try await Task.sleep(for: .milliseconds(500))
        let refused = RefusedProtocol.refused
        var looking = false, lookedThroughTheOldNode = false
        let restarted = try await restarts(of: node, aSecondOn: {
            looking = coordinator.calls.looking
            lookedThroughTheOldNode = RefusedProtocol.refused > refused
        }) { coordinator.tryCallsAgain() }
        XCTAssertEqual(restarted, 1, "two quick taps didn't restart the node once")
        XCTAssertTrue(looking, "the label didn't say it's looking a second after the tap")
        XCTAssertFalse(lookedThroughTheOldNode, "the look went through the node being closed")
        XCTAssertTrue(coordinator.hasLoadedOnce)
        XCTAssertNil(coordinator.copyMade)
    }

    /// Try Again keeps a ready node that a computer has answered since it started, here by a
    /// page's call: its path works, and a restart would only cut the page's connections.
    func testTryAgainKeepsANodeAComputerHasAnswered() async throws {
        let (coordinator, _, node) = try await cantReachWithNoCopy(heardNothing: true)
        node.front.calls?(UUID(), appHost, true)
        // The call's word reaches the node on the main actor.
        try await Task.sleep(for: .milliseconds(200))
        let restarted = try await restarts(of: node) { coordinator.tryCallsAgain() }
        XCTAssertEqual(restarted, 0, "Try Again restarted a node its computer had answered")
        XCTAssertEqual(node.state, .ready)
    }

    /// A call from a page that reached a host on the public internet, a web font say, isn't the
    /// app's computer answering: Try Again still restarts the node.
    func testTryAgainRestartsANodeOnlyThePublicInternetAnswered() async throws {
        let (coordinator, _, node) = try await cantReachWithNoCopy(heardNothing: true)
        node.front.calls?(UUID(), "fonts.example.com", true)
        try await Task.sleep(for: .milliseconds(200))
        let restarted = try await restarts(of: node) { coordinator.tryCallsAgain() }
        XCTAssertEqual(restarted, 1, "a public host's answer kept the node")
    }

    /// Offline, Try Again restarts nothing: no computer could have answered the node.
    func testTryAgainOfflineRestartsNoNode() async throws {
        let (coordinator, _, node) = try await cantReachWithNoCopy(heardNothing: true)
        NetworkPath.shared.pretend(satisfied: false)
        let restarted = try await restarts(of: node) { coordinator.tryCallsAgain() }
        XCTAssertEqual(restarted, 0, "Try Again restarted the node with the phone offline")
    }

    /// A stop forgets which computers answered: Try Again restarts the node after it, though its
    /// app's computer answered the one before.
    func testAStopForgetsWhichComputersAnswered() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (_, node) = try await guestApp(control: Self.refusingControl)
        computerAway(node, heardNothing: true)
        node.front.calls?(UUID(), appHost, true)
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertFalse(node.restartIfUnheard(appHost), "Try Again restarted a node its app's computer had answered")
        await node.stop()
        computerAway(node, heardNothing: true)
        let restarted = try await restarts(of: node) { _ = node.restartIfUnheard(appHost) }
        XCTAssertEqual(restarted, 1, "the node after a stop kept the computers that answered the one before")
    }

    /// Taps `tap` twice in quick succession, runs `check` a second later, and returns how many
    /// times `node` restarted in the next few seconds, counted by its stops.
    private func restarts(of node: MembershipNode, aSecondOn check: () -> Void = {}, tappingTwice tap: () -> Void) async throws -> Int {
        var stops = 0
        let watch = node.$state.dropFirst().sink { if $0 == .idle { stops += 1 } }
        defer { watch.cancel() }
        tap()
        tap()
        try await Task.sleep(for: .seconds(1))
        check()
        for _ in 0..<20 where stops == 0 { try await Task.sleep(for: .milliseconds(50)) }
        try await Task.sleep(for: .seconds(2))
        return stops
    }

    /// A page touched between two probes that missed, while its copy could still take its place,
    /// says it can't reach the computer at the next miss, and keeps its page.
    func testAPageTouchedBetweenMissesSaysItAtTheNext() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (app, node) = try await guestApp()
        computerSilent(node)
        let taken = ComputerSilent.taken
        let (coordinator, webView) = try await livePage(of: app, through: node)
        coordinator.appeared()
        let check = try XCTUnwrap(coordinator.liveCheck, "the page didn't check on its return")
        // The first probe goes a second in and misses 4 seconds later, and the second goes out.
        for _ in 0..<160 where ComputerSilent.taken < taken + 2 { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertGreaterThanOrEqual(ComputerSilent.taken, taken + 2, "the check didn't probe again")
        XCTAssertFalse(coordinator.calls.failing, "the first miss said it before a copy that could still come")
        let watcher = try XCTUnwrap(webView.gestureRecognizers?.compactMap { $0 as? TouchWatcher }.first)
        watcher.touchesBegan([], with: UIEvent())
        let touched = ContinuousClock.now
        for _ in 0..<160 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertTrue(coordinator.calls.failing, "the touched page didn't say it at the next miss")
        XCTAssertLessThan(ContinuousClock.now - touched, .seconds(ComputerSilent.wait + 1.5), "the label waited past the next miss")
        await check.value
        XCTAssertNil(coordinator.copyMade, "the touched page gave way to its copy")
    }

    /// A page that says it can't reach its computer, back on screen untouched with its copy,
    /// gives way to the copy with no label first: the return's check holds the miss, and nothing
    /// else looks meanwhile.
    func testALabelledPageBackUntouchedGoesToItsCopyWithNoLabelFirst() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (app, node) = try await guestApp()
        computerAway(node)
        let (coordinator, webView) = try await livePage(of: app, through: node)
        let holder = try XCTUnwrap(webView.superview)
        // Touched as it came back, it says it can't reach the computer, and stays.
        coordinator.appeared()
        let first = try XCTUnwrap(coordinator.liveCheck, "the page didn't check on its return")
        try await Task.sleep(for: .milliseconds(300))
        let watcher = try XCTUnwrap(webView.gestureRecognizers?.compactMap { $0 as? TouchWatcher }.first)
        watcher.touchesBegan([], with: UIEvent())
        await first.value
        XCTAssertTrue(coordinator.calls.failing, "the touched page didn't say it can't reach its computer")
        XCTAssertNil(coordinator.copyMade, "the touched page gave way to its copy")
        webView.removeFromSuperview()
        for _ in 0..<50 where coordinator.calls.failing { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNotNil(coordinator.calls.missedSince, "off screen, it forgot the computer didn't answer")
        // Back, untouched.
        holder.addSubview(webView)
        let said = FirstSaid()
        let note = { @MainActor in
            if said.at == nil, coordinator.calls.failing, coordinator.copyMade == nil { said.at = .zero }
        }
        let saying = coordinator.objectWillChange.sink { _ in MainActor.assumeIsolated { note() } }
        coordinator.appeared()
        let check = try XCTUnwrap(coordinator.liveCheck, "the page didn't check on its second return")
        let watching = Task { @MainActor in
            while !Task.isCancelled {
                note()
                try? await Task.sleep(for: .milliseconds(50))
            }
        }
        await check.value
        watching.cancel()
        saying.cancel()
        XCTAssertNotNil(coordinator.copyMade, "the untouched page didn't give way")
        XCTAssertNil(said.at, "the label showed before the copy")
    }

    /// A page that says it can't reach its computer leaves the looking to its return's check,
    /// and still has a look for the computer however that check ends early: back from the lock
    /// or the app switcher, back on screen, under a newer return's check, and after a call that
    /// reached the computer as a probe was out, then one that missed. Each time it says Can't
    /// reach again, and the label goes once the computer answers.
    func testALabelledPageBackStillLooksHoweverItsCheckEnds() async throws {
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        defer { overlay.update(isLocked: false, isActive: true) }
        addTeardownBlock { StubProtocol.answers = [:] }
        for way in ["the lock", "the app switcher", "off screen", "a newer check", "a reach"] {
            let (coordinator, webView, node) = try await cantReachWithNoCopy()
            let holder = try XCTUnwrap(webView.superview)
            computerSilent(node)
            webView.removeFromSuperview()
            for _ in 0..<50 where coordinator.calls.failing { try await Task.sleep(for: .milliseconds(100)) }
            holder.addSubview(webView)
            let taken = ComputerSilent.taken
            coordinator.appeared()
            let check = try XCTUnwrap(coordinator.liveCheck, "\(way): the page didn't check on its return")
            switch way {
            case "the lock", "the app switcher":
                let locked = way == "the lock"
                overlay.update(isLocked: locked, isActive: locked)
                await check.value
                overlay.update(isLocked: false, isActive: true)
                coordinator.appeared()
            case "off screen":
                webView.removeFromSuperview()
                await check.value
                holder.addSubview(webView)
                coordinator.appeared()
            case "a newer check":
                coordinator.appeared()
                await check.value
            default:
                for _ in 0..<60 where ComputerSilent.taken == taken { try await Task.sleep(for: .milliseconds(50)) }
                XCTAssertGreaterThan(ComputerSilent.taken, taken, "the check didn't probe")
                coordinator.called(reached: true)
                let reached = ContinuousClock.now
                await check.value
                XCTAssertNil(coordinator.calls.missedSince, "a computer that answered kept its miss")
                // A miss within `CallWatch.confirm` of a reach doesn't count.
                try await Task.sleep(until: reached + .seconds(CallWatch.confirm + 0.2))
                coordinator.called(reached: false)
            }
            for _ in 0..<240 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(50)) }
            XCTAssertTrue(coordinator.calls.failing, "\(way): nothing looked for the computer")
            computerBack(node)
            for _ in 0..<240 where coordinator.calls.failing { try await Task.sleep(for: .milliseconds(50)) }
            XCTAssertFalse(coordinator.calls.failing, "\(way): the label stayed after the computer answered")
            coordinator.stop()
        }
    }

    /// A live page back on screen with text the person typed still in it says it can't reach
    /// its computer, and keeps its page and their text.
    func testATypedPageSaysItCantReachAndKeepsItsText() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (app, node) = try await guestApp()
        computerAway(node)
        let (coordinator, webView) = try await livePage(of: app, through: node, body: "<input id='note'>")
        try await type("milk", into: "note", in: webView)
        _ = try await run("document.activeElement.blur(); return ''", in: webView)
        coordinator.appeared()
        await (try XCTUnwrap(coordinator.liveCheck)).value
        XCTAssertNil(coordinator.copyMade, "the page typed in gave way to its copy")
        XCTAssertTrue(coordinator.calls.failing, "the page typed in didn't say it can't reach its computer")
        let typed = try await run("return document.getElementById('note').value", in: webView)
        XCTAssertEqual(typed, "milk", "the label touched what they typed")
    }

    /// The phone offline: no probe goes, so nothing blames the computer, and a probe the phone's
    /// own network cut short doesn't either.
    func testThePhoneOfflineBlamesNoComputer() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        NetworkPath.shared.pretend(satisfied: false)
        let (app, node) = try await guestApp()
        computerAway(node)
        let (coordinator, _) = try await livePage(of: app, through: node)
        let before = RefusedProtocol.refused
        coordinator.appeared()
        let check = try XCTUnwrap(coordinator.liveCheck)
        try await Task.sleep(for: .seconds(5))
        XCTAssertEqual(RefusedProtocol.refused, before, "a probe went with the phone offline")
        XCTAssertFalse(coordinator.calls.failing, "the phone offline blamed the computer")
        check.cancel()

        NetworkPath.shared.pretend(satisfied: true)
        let (other, otherNode) = try await guestApp()
        computerSilent(otherNode)
        let (page, _) = try await livePage(of: other, through: otherNode)
        page.appeared()
        let probing = try XCTUnwrap(page.liveCheck)
        // Offline while the probe is out, which misses 4 seconds after it went, a second in.
        try await Task.sleep(for: .seconds(2))
        NetworkPath.shared.pretend(satisfied: false)
        try await Task.sleep(for: .seconds(ComputerSilent.wait))
        XCTAssertFalse(page.calls.failing, "a probe cut short by the phone's own network blamed the computer")
        XCTAssertNil(page.calls.missedSince, "a probe cut short by the phone's own network counted as a miss")
        probing.cancel()
    }

    /// One quick miss on a return, then an answer, says nothing at all: no label and no Live
    /// again, as `CallWatch.confirm` holds the label for a look that still misses.
    func testAQuickMissThenAnAnswerFlashesNothing() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        addTeardownBlock { StubProtocol.answers = [:] }
        let (app, node) = try await guestApp()
        // Known away, so the return makes one probe, which is refused at once.
        computerAway(node, answering: [appHost: false])
        let (coordinator, webView) = try await livePage(of: app, through: node)
        coordinator.appeared()
        let check = try XCTUnwrap(coordinator.liveCheck)
        // Touched, so the page stays live.
        try await Task.sleep(for: .milliseconds(300))
        try XCTUnwrap(webView.gestureRecognizers?.compactMap { $0 as? TouchWatcher }.first).touchesBegan([], with: UIEvent())
        await check.value
        XCTAssertNil(coordinator.copyMade, "the touched page gave way to its copy")
        XCTAssertNotNil(coordinator.calls.missedSince, "the miss wasn't counted")
        XCTAssertFalse(coordinator.calls.failing, "one quick miss said it can't reach")
        let back = coordinator.backLive
        computerBack(node)
        var flashed = false
        for _ in 0..<200 where coordinator.calls.missedSince != nil {
            flashed = flashed || coordinator.calls.failing
            try await Task.sleep(for: .milliseconds(50))
        }
        XCTAssertFalse(flashed || coordinator.calls.failing, "a quick miss then an answer flashed the label")
        XCTAssertNil(coordinator.calls.missedSince, "the answer didn't clear the miss")
        XCTAssertEqual(coordinator.backLive, back, "Live again after a label that never showed")
    }

    /// A return whose computer answers says nothing, and a page with no copy probes once.
    func testAHealthyReturnSaysNothing() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        addTeardownBlock { StubProtocol.answers = [:] }
        let (app, node) = try await guestApp()
        CopyStore.shared.remove(app.dataStoreID)
        computerBack(node)
        let (coordinator, _) = try await livePage(of: app, through: node)
        StubProtocol.seen = []
        let back = coordinator.backLive
        coordinator.appeared()
        await (try XCTUnwrap(coordinator.liveCheck)).value
        XCTAssertFalse(coordinator.calls.failing, "a computer that answered was blamed")
        XCTAssertNil(coordinator.calls.missedSince)
        XCTAssertEqual(coordinator.backLive, back, "Live again with nothing to come back from")
        XCTAssertEqual(StubProtocol.seen.filter { $0.url?.path == "/__ovenlight/whoami" }.count, 1, "a healthy return probed more than once")
    }

    /// The calls' look, after a return that kept the page, with its probe out as the app switcher
    /// comes up: the page has left the screen, so its miss says nothing under the cover, and one
    /// not yet confirmed isn't kept.
    func testTheCallsLookSaysNothingUnderTheAppSwitcher() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        defer { overlay.update(isLocked: false, isActive: true) }
        let (app, node) = try await guestApp()
        // Known away, so the return makes one probe, refused at once: a miss not yet confirmed.
        computerAway(node, answering: [appHost: false])
        let (coordinator, webView) = try await livePage(of: app, through: node)
        coordinator.appeared()
        let check = try XCTUnwrap(coordinator.liveCheck)
        // Touched, so the page stays live and its calls' looks go on.
        try await Task.sleep(for: .milliseconds(300))
        try XCTUnwrap(webView.gestureRecognizers?.compactMap { $0 as? TouchWatcher }.first).touchesBegan([], with: UIEvent())
        await check.value
        XCTAssertNotNil(coordinator.calls.missedSince, "the miss wasn't counted")
        // The next look goes to a computer that takes 4 seconds to miss: the app switcher comes up a second in.
        let taken = ComputerSilent.taken
        computerSilent(node, answering: [appHost: false])
        for _ in 0..<100 where ComputerSilent.taken == taken { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertGreaterThan(ComputerSilent.taken, taken, "no look went out")
        try await Task.sleep(for: .seconds(1))
        overlay.update(isLocked: false, isActive: false)
        try await Task.sleep(for: .seconds(ComputerSilent.wait))
        XCTAssertFalse(coordinator.calls.failing, "the label came under the app switcher")
        XCTAssertNil(coordinator.calls.missedSince, "the miss under the app switcher was kept")
    }

    /// A call that reaches the computer while the return's probe is out: the computer isn't
    /// gone, so the untouched page stays live, though the probe itself misses.
    func testAReachDuringTheReturnsProbeKeepsThePageLive() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (app, node) = try await guestApp()
        computerSilent(node)
        let (coordinator, _) = try await livePage(of: app, through: node)
        coordinator.appeared()
        let check = try XCTUnwrap(coordinator.liveCheck)
        // The probe goes a second in and is out for 4 seconds: one of the page's calls reaches the computer meanwhile.
        try await Task.sleep(for: .seconds(2))
        coordinator.called(reached: true)
        await check.value
        XCTAssertNil(coordinator.copyMade, "the page gave way to its copy though its computer answered")
        XCTAssertFalse(coordinator.calls.failing, "the page said it can't reach a computer that answered")
    }

    /// A share that ends while the return's check probes again, after a miss that said Can't
    /// reach: the computer answers that this iPhone isn't invited, and the check ends the calls
    /// rather than leaving the label up with no look to clear it.
    func testAShareThatEndsDuringTheReturnsCheckClearsCantReach() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        addTeardownBlock { StubProtocol.answers = [:] }
        let (app, node) = try await guestApp()
        CopyStore.shared.remove(app.dataStoreID)
        // Silent, so the first probe's miss says Can't reach and the check probes again a second on.
        computerSilent(node)
        let (coordinator, _) = try await livePage(of: app, through: node)
        coordinator.appeared()
        let check = try XCTUnwrap(coordinator.liveCheck)
        for _ in 0..<160 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertTrue(coordinator.calls.failing, "the first miss didn't say it can't reach the computer")
        // The owner stops sharing it before the next probe.
        StubProtocol.answers = ["/__ovenlight/whoami": (403, [ConnectorError.header: "not_invited"], Data())]
        node.pretend(readyWith: StubProtocol.session())
        await check.value
        XCTAssertFalse(coordinator.calls.failing, "Can't reach stayed up after the share ended")
        XCTAssertNil(coordinator.calls.missedSince, "the check kept a miss after the share ended")
    }

    /// Try Again while the return's check has a probe out: that probe's miss leaves the answer to
    /// Try Again's own look, so Can't reach isn't said again before it.
    func testTryAgainDuringTheReturnsCheckWaitsForItsOwnLook() async throws {
        try await waitOutTheLaunchSweep()
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        let (app, node) = try await guestApp()
        CopyStore.shared.remove(app.dataStoreID)
        let taken = ComputerSilent.taken
        computerSilent(node)
        let (coordinator, _) = try await livePage(of: app, through: node)
        coordinator.appeared()
        let check = try XCTUnwrap(coordinator.liveCheck)
        for _ in 0..<160 where !coordinator.calls.failing { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertTrue(coordinator.calls.failing, "the first miss didn't say it can't reach the computer")
        // The check's second probe goes out a second later: Try Again comes while it's out, late
        // enough that its own look misses after the check has ended.
        for _ in 0..<60 where ComputerSilent.taken < taken + 2 { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertGreaterThanOrEqual(ComputerSilent.taken, taken + 2, "the check didn't probe again")
        try await Task.sleep(for: .milliseconds(1_500))
        coordinator.tryCallsAgain()
        XCTAssertTrue(coordinator.calls.looking, "Try Again isn't looking")
        await check.value
        XCTAssertTrue(coordinator.calls.looking, "the check's miss answered for Try Again before its own look did")
        XCTAssertTrue(coordinator.calls.failing, "Can't reach went while the computer stayed silent")
    }

    /// A touch that comes as the copy gets ready, after the check found the page untouched,
    /// keeps the live page all the same, even one that comes while the page is still answering
    /// whether the person is typing in it.
    func testATouchWhileTheCopyOpensKeepsTheLivePage() async throws {
        try await waitOutTheLaunchSweep()
        let app = WebApp(name: "Recipe Box", startURL: URL(string: "https://\(appHost)/")!, discovered: true)
        try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        defer { CopyStore.shared.remove(app.dataStoreID) }
        let node = MembershipNode(id: "keep-warm-session-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let (coordinator, webView, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        webView.loadHTMLString("<p>Live</p>", baseURL: app.startURL)
        for _ in 0..<50 where !coordinator.hasLoadedOnce { try await Task.sleep(for: .milliseconds(100)) }
        _ = try await run("window.kept = 'yes'; return ''", in: webView)
        coordinator.pretend(gate: .ready)
        // The store's lock, held so the copy's opening waits as it counts its fetch.
        let holding = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        Thread.detachNewThread {
            CopyStore.shared.holdingFetchCount { holding.signal(); _ = release.wait(timeout: .now() + 60) }
        }
        holding.wait()
        coordinator.appeared()
        let check = try XCTUnwrap(coordinator.liveCheck)
        // Its node isn't up, which the check gives 30 seconds.
        while KeepWarmSession.showing[app.dataStoreID] == nil { try await Task.sleep(for: .milliseconds(100)) }
        // Busy past the last check's question to the page, so that's still waiting as the touch comes.
        webView.evaluateJavaScript("{ const end = Date.now() + 2500; while (Date.now() < end); }", completionHandler: nil)
        release.signal()
        try await Task.sleep(for: .seconds(1))
        let watcher = try XCTUnwrap(webView.gestureRecognizers?.compactMap { $0 as? TouchWatcher }.first)
        watcher.touchesBegan([], with: UIEvent())
        await check.value
        XCTAssertNil(coordinator.copyMade, "gave way to the copy under the person's touch")
        let kept = try await run("return String(window.kept)", in: webView)
        XCTAssertEqual(kept, "yes")
    }

    /// The copy's page moved to a document it made itself, at a blob address, then on to a
    /// page of the copy. Once the app is live, Back goes nowhere: WebKit would bring the
    /// document back from its back-forward cache as it was, where what it saves would reach
    /// the computer.
    func testBackDoesntBringTheCopysOwnDocumentToTheLiveApp() async throws {
        let (coordinator, webView, node) = try await downAppsCopy()
        try await openOwnDocument(in: webView)
        _ = try await run("location.href = 'https://\(appHost)/list'; return ''", in: webView)
        try await waitForPage(in: webView) { $0.path == "/list" }
        try await goLive(coordinator, through: node)
        try await stepGoesNowhere(in: webView, { webView.goBack() }, "the copy's document came back from the cache")
        XCTAssertTrue(webView.isLoading, "the live app's first page stopped")
    }

    /// As Back, Forward: the copy's page went Back from its own document to the copy's start
    /// page, where the live app picks up and Forward stays.
    func testForwardDoesntBringTheCopysOwnDocumentToTheLiveApp() async throws {
        let (coordinator, webView, node) = try await downAppsCopy()
        try await openOwnDocument(in: webView)
        webView.goBack()
        try await waitForPage(in: webView) { $0.scheme == "https" }
        try await goLive(coordinator, through: node)
        XCTAssertEqual(webView.backForwardList.forwardItem?.url.scheme, "blob")
        try await stepGoesNowhere(in: webView, { webView.goForward() }, "the copy's document came back from the cache")
    }

    /// A live page at an address the copy doesn't hold, which the copy took the place of at
    /// its start page. Back goes nowhere: WebKit would bring the live page back from its
    /// back-forward cache, still sure it's live, and keep what the copy turns down to send
    /// once live, after the copy said "Not saved". Between the copy's own pages, Back goes.
    func testBackDoesntBringALivePageIntoItsCopy() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        try saveCopy(withList, in: .shared, id: app.dataStoreID)
        let (coordinator, webView, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        webView.loadSimulatedRequest(URLRequest(url: URL(string: "https://\(appHost)/notes")!), responseHTML: "<p>Notes</p>")
        try await waitForPage(in: webView) { $0.path == "/notes" }
        _ = try await run("window.kept = 'yes'; return ''", in: webView)
        try await showDownAppsCopy(coordinator, in: webView)
        XCTAssertEqual(webView.url?.path, "/", "the copy didn't open at its start page")
        try await stepGoesNowhere(in: webView, { webView.goBack() }, "the live page came back into the copy")
        _ = try await run("location.href = 'https://\(appHost)/list'; return ''", in: webView)
        try await waitForPage(in: webView) { $0.path == "/list" }
        webView.goBack()
        try await waitForPage(in: webView) { $0.path == "/" }
    }

    /// The live app went from its start page to /notes, and its copy opened on its own start
    /// page. In the copy, Back from /list goes to the copy's start page, though the live
    /// app's history has one at that address too. Back from there goes nowhere.
    func testBackGoesBetweenTheCopysOwnPages() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        try saveCopy(withList, in: .shared, id: app.dataStoreID)
        let (coordinator, webView, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        try await simulateLive("/", "<p>Home</p>", in: webView)
        try await simulateLive("/notes", "<p>Notes</p>", in: webView)
        _ = try await run("window.kept = 'yes'; return ''", in: webView)
        try await showDownAppsCopy(coordinator, in: webView)
        XCTAssertEqual(webView.url?.path, "/", "the copy didn't open at its start page")
        _ = try await run("location.href = 'https://\(appHost)/list'; return ''", in: webView)
        try await waitForPage(in: webView) { $0.path == "/list" }
        webView.goBack()
        try await waitForPage(in: webView) { $0.path == "/" }
        try await stepGoesNowhere(in: webView, { webView.goBack() }, "the live page came back into the copy")
    }

    /// A notification's tap over the copy, which holds its page: the copy shows the page, and
    /// once the app is live it picks up there from the tapped node alone, named and past the
    /// cache. The copy's page doesn't end the tap.
    func testATapOverACopyNamesItsNodeOnceLive() async throws {
        let (coordinator, webView, node) = try await downAppsCopy()
        coordinator.open(URL(string: "https://\(appHost)/list")!, node: "n1")
        try await waitForPage(in: webView) { $0.path == "/list" }
        let loads = MainFrameRequests(coordinator)
        webView.navigationDelegate = loads
        defer { webView.navigationDelegate = coordinator }
        try await goLive(coordinator, through: node)
        func named() -> Bool {
            loads.requests.contains {
                $0.url?.path == "/list" && $0.value(forHTTPHeaderField: WebCoordinator.nodeHeader) == "n1"
                    && $0.cachePolicy == .reloadIgnoringLocalCacheData
            }
        }
        for _ in 0..<50 where !named() { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(named(), "the live app's page went without its node: \(loads.requests.map { $0.allHTTPHeaderFields ?? [:] })")
    }

    /// The live app picked up at /list after its copy, whose start page stays in the history.
    /// Later, Back from /notes goes to the live start page, at the copy's start page's address.
    func testBackGoesBetweenLivePagesAfterACopy() async throws {
        let (coordinator, webView, node) = try await downAppsCopy()
        _ = try await run("location.href = 'https://\(appHost)/list'; return ''", in: webView)
        try await waitForPage(in: webView) { $0.path == "/list" }
        try await goLive(coordinator, through: node)
        try await simulateLive("/", "<p>Home</p>", in: webView)
        try await simulateLive("/notes", "<p>Notes</p>", in: webView)
        webView.goBack()
        try await waitForPage(in: webView) { $0.path == "/" }
    }

    /// A link the person tapped couldn't reach the computer, so the copy opens over the live
    /// page, and a swipe held across the crossing steps Back as the copy's first page is on
    /// its way. The step is refused, and WebKit stops that page before it asks: it loads again.
    func testTheCopysPageComesAfterABackRefusedAsItOpens() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        try saveCopy(withList, in: .shared, id: app.dataStoreID)
        let (coordinator, webView, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        try await simulateLive("/home", "<p>Home</p>", in: webView)
        try await simulateLive("/notes", "<p>Notes</p><a href='/elsewhere'>Elsewhere</a>", in: webView)
        _ = try await run("document.querySelector('a').click(); return ''", in: webView)
        try await Task.sleep(for: .milliseconds(300))
        coordinator.webView(webView, didFailProvisionalNavigation: nil, withError: URLError(.cannotConnectToHost))
        for _ in 0..<5000 where coordinator.copyMade == nil { try await Task.sleep(for: .milliseconds(1)) }
        XCTAssertNotNil(coordinator.copyMade, "no copy")
        XCTAssertFalse(webView.allowsBackForwardNavigationGestures, "the copy's page had come")
        webView.goBack()
        for _ in 0..<50 where !coordinator.hasLoadedOnce { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(coordinator.hasLoadedOnce, "the copy's page didn't come")
        XCTAssertEqual(webView.url?.path, "/")
    }

    /// A form the person submitted that couldn't reach the computer leaves the page, and what
    /// they typed in it, with No Answer, which says it may not have arrived, to submit again:
    /// the copy would replace both. Back in front and through the lock it stays. A link they
    /// tap there opens the copy, and with no copy to open says Can't Reach.
    func testASubmittedFormThatCantReachTheComputerKeepsItsTextWhereALinkOpensTheCopy() async throws {
        try await waitOutTheLaunchSweep()
        var top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        while let presented = top.presentedViewController {
            await withCheckedContinuation { done in presented.dismiss(animated: false) { done.resume() } }
            top = try XCTUnwrap(OverlayPresenter.pageWindow?.rootViewController)
        }
        let (app, node) = try await guestApp()
        // No copy until the link below has found none.
        CopyStore.shared.remove(app.dataStoreID)
        let (coordinator, webView, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        // In Ovenlight's own window, as an open app's page is: only the screen's top page alerts.
        webView.removeFromSuperview()
        webView.frame = top.view.bounds
        top.view.addSubview(webView)
        func alert() -> UIAlertController? { top.presentedViewController as? UIAlertController }
        addTeardownBlock { @MainActor in
            webView.removeFromSuperview()
            top.presentedViewController?.dismiss(animated: false)
        }
        try await simulateLive("/home", "<p>Home</p>", in: webView)
        try await simulateLive("/notes", "<form method='post' action='/save'><input id='item'><button>Save</button></form>"
                               + "<a id='away' href='/elsewhere'></a>", in: webView)
        _ = try await run("window.kept = 'yes'; document.getElementById('item').value = 'milk'; return ''", in: webView)
        coordinator.pretend(gate: .ready)
        XCTAssertTrue(coordinator.isOnTop, "the page isn't the screen's top, where Can't Reach shows")
        // The person's navigation starts, then fails as the computer can't be reached.
        func fails(_ start: String) async throws {
            _ = try await run("\(start); return ''", in: webView)
            try await Task.sleep(for: .milliseconds(300))
            webView.stopLoading()
            coordinator.webView(webView, didFailProvisionalNavigation: nil, withError: URLError(.cannotConnectToHost))
        }
        func dismissAlert() async {
            for _ in 0..<500 where alert()?.isBeingPresented == true { try? await Task.sleep(for: .milliseconds(10)) }
            if let shown = alert() { await withCheckedContinuation { done in shown.dismiss(animated: false) { done.resume() } } }
        }
        try await fails("document.getElementById('away').click()")
        for _ in 0..<500 where alert() == nil { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(alert()?.title, ConnectionCopy.cantReach(app.name), "a link with no copy")
        await dismissAlert()
        try saveCopy(withList, in: .shared, id: app.dataStoreID)
        try await fails("document.querySelector('button').click()")
        for _ in 0..<500 where alert() == nil && coordinator.copyOpening == nil && coordinator.copyMade == nil {
            try await Task.sleep(for: .milliseconds(10))
        }
        XCTAssertNil(coordinator.copyOpening, "the copy opened over the form")
        XCTAssertNil(coordinator.copyMade, "the copy opened over the form")
        XCTAssertEqual(alert()?.title, ConnectionCopy.noAnswer(app.name))
        XCTAssertEqual(alert()?.message, "Its computer didn’t answer, so what you sent may not have arrived. What you typed is still here if you need to send it again.")
        let kept = try await run("return document.getElementById('item').value + ' ' + String(window.kept)", in: webView)
        XCTAssertEqual(kept, "milk yes", "the page or its text went")
        await dismissAlert()
        // Back in front, then through the lock, with the computer still away: the look for it
        // leaves the kept page alone.
        let satisfied = NetworkPath.shared.isSatisfied
        NetworkPath.shared.pretend(satisfied: true)
        addTeardownBlock { @MainActor in NetworkPath.shared.pretend(satisfied: satisfied) }
        computerAway(node, answering: nil)
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        defer { overlay.update(isLocked: false, isActive: true) }
        for locked in [false, true] {
            let before = coordinator.liveCheck
            let way = locked ? "through the lock" : "back in front"
            if locked {
                overlay.update(isLocked: true, isActive: false)
                overlay.update(isLocked: true, isActive: true)
                overlay.update(isLocked: false, isActive: true)
                // As the pool tells its pages at the unlock, which this one isn't among.
                coordinator.pageAppeared()
            } else {
                coordinator.pageAppeared(cameToFront: true)
            }
            XCTAssertNotEqual(coordinator.liveCheck, before, "no new look for the computer \(way)")
            await (try XCTUnwrap(coordinator.liveCheck, "no look for the computer")).value
            XCTAssertNil(coordinator.copyOpening, "the copy opened over the form \(way)")
            XCTAssertNil(coordinator.copyMade, "the copy opened over the form \(way)")
            let still = try await run("return document.getElementById('item').value + ' ' + String(window.kept)", in: webView)
            XCTAssertEqual(still, "milk yes", "the page or its text went \(way)")
        }
        try await fails("document.getElementById('away').click()")
        for _ in 0..<5000 where coordinator.copyOpening == nil && coordinator.copyMade == nil {
            try await Task.sleep(for: .milliseconds(1))
        }
        let opened = await coordinator.copyOpening?.value ?? (coordinator.copyMade != nil)
        XCTAssertTrue(opened, "a link tapped there didn't open the copy")
    }

    /// A form's answer that comes but breaks off part way, as a connection lost mid-answer
    /// does, opens the copy as a link's would: the page the person typed in is already gone.
    func testAFormsAnswerThatBreaksOffOpensTheCopy() async throws {
        try await waitOutTheLaunchSweep()
        let (app, node) = try await guestApp()
        try saveCopy(withList, in: .shared, id: app.dataStoreID)
        let (coordinator, webView, _) = page(of: app, through: node)
        defer { coordinator.stop() }
        try await simulateLive("/notes", "<form method='post' action='/save'><input id='item'><button>Save</button></form>", in: webView)
        coordinator.pretend(gate: .ready)
        // The person's Save, whose answer commits and then breaks off.
        _ = try await run("document.getElementById('item').value = 'milk'; document.querySelector('button').click(); return ''", in: webView)
        try await Task.sleep(for: .milliseconds(300))
        webView.stopLoading()
        coordinator.webView(webView, didCommit: nil)
        coordinator.webView(webView, didFail: nil, withError: URLError(.networkConnectionLost))
        for _ in 0..<5000 where coordinator.copyOpening == nil && coordinator.copyMade == nil {
            try await Task.sleep(for: .milliseconds(1))
        }
        let opened = await coordinator.copyOpening?.value ?? (coordinator.copyMade != nil)
        XCTAssertTrue(opened, "a form's answer that broke off didn't open the copy")
    }

    /// A step Back as the copy's first page loads, after it commits and before it finishes,
    /// from a swipe held across the crossing or the page's own `history.back()`. The step is
    /// refused, and WebKit stops that page before it asks: it loads again.
    func testTheCopysPageComesAfterAStepBackAsItLoads() async throws {
        let (coordinator, webView) = try await liveBeforeACopy()
        let back = BackAtCommit(1, for: coordinator)
        webView.navigationDelegate = back
        try await showDownAppsCopy(coordinator, in: webView)
        XCTAssertEqual(back.steps, 1)
        let loads = try await run("return name", in: webView)
        XCTAssertEqual(loads, "2", "the page didn't load again")
        webView.navigationDelegate = coordinator
    }

    /// A copy's page that steps Back at every load, as one whose own script calls
    /// `history.back()` can: after its first step it loads again only once, so it can't
    /// loop, and Reload loads it again.
    func testReloadLoadsACopysPageThatStepsBackAtEveryLoad() async throws {
        let (coordinator, webView) = try await liveBeforeACopy()
        let back = BackAtCommit(10, for: coordinator)
        webView.navigationDelegate = back
        coordinator.hasLoadedOnce = false
        for _ in 0..<3 { coordinator.webView(webView, didFailProvisionalNavigation: nil, withError: URLError(.cannotConnectToHost)) }
        for _ in 0..<100 where coordinator.copyMade == nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNotNil(coordinator.copyMade, "no copy")
        try await Task.sleep(for: .seconds(5))
        XCTAssertEqual(back.steps, 2, "the page loaded again other than once")
        XCTAssertFalse(coordinator.hasLoadedOnce)
        coordinator.reload()
        try await Task.sleep(for: .seconds(3))
        XCTAssertEqual(back.steps, 3, "Reload didn't load the page again")
        webView.navigationDelegate = coordinator
    }

    /// As the copy opens over a link the person tapped that couldn't reach the computer, the
    /// live page steps Back (`history.back()`). Across the copy the step would be refused,
    /// and WebKit stops the page's loads before it asks, the copy's page among them.
    func testTheCopysPageComesAfterTheLivePageStepsBackAsItOpens() async throws {
        try await copyOpens(over: "<p>Notes</p>", tapped: true, running: "history.back()")
    }

    /// The placeholder is up before the empty page replaces a live page that its copy opens
    /// over, so the blank page's color is never the band's, nor remembered as the app's tint.
    func testTheCoverIsUpBeforeTheEmptyPageStartsAsTheCopyOpens() async throws {
        var shown: Bool?
        let (_, opened) = try await copyOpens(over: "<p>Notes</p>", tapped: true, running: "''", .started) { coordinator, _ in
            shown = coordinator.pageShows
        }
        XCTAssertTrue(opened, "no copy")
        XCTAssertEqual(shown, false, "the live page showed as the empty page started")
    }

    /// The live page adds an entry to its history (pushState) as its copy opens, and WebKit
    /// keeps the live page under that entry. Back from the copy goes nowhere.
    func testBackDoesntBringALivePageThatMovedAsItsCopyOpened() async throws {
        let (webView, opened) = try await copyOpens(over: "<p>Notes</p>", tapped: false,
                                                    running: "history.pushState(null, '', '/notes?late=1')")
        if opened { try await stepGoesNowhere(in: webView, { webView.goBack() }, "the live page came back into the copy") }
    }

    /// The person taps a link within the live page (`#top`) as its copy opens, and WebKit
    /// drops the load on its way to move to the fragment, with no word to Ovenlight.
    func testTheCopysPageComesAfterAnAnchorTapAsItOpens() async throws {
        try await copyOpens(over: "<p id='top'>Notes</p><a id='up' href='#top'>Top</a>", tapped: true,
                            running: "document.getElementById('up').click()")
    }

    /// As an anchor, a button made of `<a href="#">`.
    func testTheCopysPageComesAfterAnEmptyHashLinkAsItOpens() async throws {
        try await copyOpens(over: "<a id='up' href='#'>Menu</a>", tapped: false, running: "document.getElementById('up').click()")
    }

    /// As an anchor, the live page's own script setting its fragment, as a hash router does.
    func testTheCopysPageComesAfterAHashChangeAsItOpens() async throws {
        try await copyOpens(over: "<p>Notes</p>", tapped: false, running: "location.hash = 'x'")
    }

    /// As a hash change as the copy opens, once WebKit has started the load on its way, by
    /// when the page there can be the empty one already.
    func testTheCopysPageComesAfterAHashChangeOnceItStarted() async throws {
        try await copyOpens(over: "<p>Notes</p>", tapped: false, running: "location.hash = 'x'", .started)
    }

    /// The live page stops loading (`window.stop()`) as its copy opens. WebKit drops the load
    /// on its way and says nothing, not even that it stopped loading.
    func testTheCopysPageComesAfterTheLivePageStopsAsItOpens() async throws {
        try await copyOpens(over: "<p>Notes</p>", tapped: false, running: "window.stop()")
    }

    /// A link the person tapped couldn't reach the computer, and as the copy opens, the live
    /// page posts a form, whose load takes the place of the one on its way with no word to
    /// Ovenlight.
    func testTheCopysPageComesAfterAFormPostAsItOpens() async throws {
        try await copyOpens(over: "<form id='f' method='post' action='/save'><input name='a' value='typed'></form>", tapped: true,
                            running: "document.getElementById('f').submit()")
    }

    /// The live page is busy past `clearingWait` (a long task, or an `alert()` the person
    /// hasn't answered) as its copy opens from a link that couldn't reach the computer. The
    /// copy doesn't open, and the empty page lands later all the same: the page loads again.
    func testALivePageThatGivesWayLateLoadsAgain() async throws {
        let (_, opened) = try await copyOpens(over: "<p>Notes</p>", tapped: true,
                                              running: "const end = Date.now() + 3000; while (Date.now() < end) {}")
        XCTAssertFalse(opened, "the empty page came in time")
    }

    /// The empty page commits within `clearingWait` as the copy opens from a link that
    /// couldn't reach the computer, and WebKit tells of its finish only after the wait gave
    /// up. The copy doesn't open, and the page loads again.
    /// Loading again is no Try Again: the dialogs the person stopped stay stopped, and the
    /// renderer ends counted still count.
    func testAnEmptyPageThatFinishesLateLoadsAgain() async throws {
        var page: WebCoordinator?
        let (_, opened) = try await copyOpens(over: "<p>Notes</p>", tapped: true, running: "''",
                                              holdingFinish: WebCoordinator.clearingWait + .milliseconds(500)) { coordinator, _ in
            coordinator.dialogs.stopped = true
            _ = coordinator.rendererEnds.ended()
            _ = coordinator.rendererEnds.ended()
            page = coordinator
        }
        XCTAssertFalse(opened, "the empty page's finish came in time")
        let coordinator = try XCTUnwrap(page)
        try await Task.sleep(for: .seconds(2))
        XCTAssertTrue(coordinator.dialogs.stopped, "loading again turned the dialogs back on")
        XCTAssertTrue(coordinator.rendererEnds.ended(), "loading again started the count over")
    }

    /// The page's process ends as the live page gives way to the empty one, from a link that
    /// couldn't reach the computer: the page from before is gone, and the copy's page comes.
    func testTheCopysPageComesAfterThePagesProcessEndsAsItOpens() async throws {
        let (_, opened) = try await copyOpens(over: "<p>Notes</p>", tapped: true, running: "''") {
            $0.webViewWebContentProcessDidTerminate($1)
        }
        XCTAssertTrue(opened, "no copy")
    }
}

/// Passes a page's navigation callbacks on to its coordinator, and counts the navigations
/// that start.
@MainActor
final class NavigationStarts: NSObject, WKNavigationDelegate {
    private weak var coordinator: WebCoordinator?
    private(set) var count = 0
    /// The main frame's addresses asked for, in order.
    private(set) var requested: [URL] = []

    init(for coordinator: WebCoordinator) {
        self.coordinator = coordinator
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void) {
        if action.targetFrame?.isMainFrame ?? true, let url = action.request.url { requested.append(url) }
        guard let coordinator else { return decisionHandler(.allow) }
        coordinator.webView(webView, decidePolicyFor: action, decisionHandler: decisionHandler)
    }

    override func responds(to selector: Selector!) -> Bool {
        super.responds(to: selector) || coordinator?.responds(to: selector) == true
    }

    override func forwardingTarget(for selector: Selector!) -> Any? {
        coordinator?.responds(to: selector) == true ? coordinator : super.forwardingTarget(for: selector)
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        count += 1
        coordinator?.webView(webView, didStartProvisionalNavigation: navigation)
    }
}

/// Passes a page's navigation callbacks on to its coordinator. Once `holdNext()` arms it, the
/// next navigation's start reaches the coordinator only as another navigation starts, followed
/// by WebKit's "Frame load interrupted" for it, as a busy page's process can report a load the
/// next one stopped. WebKit's own word of the held navigation goes nowhere.
@MainActor
final class LateStart: NSObject, WKNavigationDelegate {
    private weak var coordinator: WebCoordinator?
    private var armed = false
    private var held: WKNavigation?
    /// When the held start and its failure reached the coordinator.
    private(set) var released: ContinuousClock.Instant?
    /// The main frame's addresses asked for since then with no copy open, in order: the live
    /// app's, not an empty page's.
    private(set) var requested: [URL] = []

    init(for coordinator: WebCoordinator) {
        self.coordinator = coordinator
    }

    func holdNext() { armed = true }

    private func isHeld(_ navigation: WKNavigation?) -> Bool { held != nil && navigation === held }

    override func responds(to selector: Selector!) -> Bool {
        super.responds(to: selector) || coordinator?.responds(to: selector) == true
    }

    override func forwardingTarget(for selector: Selector!) -> Any? {
        coordinator?.responds(to: selector) == true ? coordinator : super.forwardingTarget(for: selector)
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void) {
        if released != nil, coordinator?.copyMade == nil, action.targetFrame?.isMainFrame ?? true, let url = action.request.url {
            requested.append(url)
        }
        guard let coordinator else { return decisionHandler(.allow) }
        coordinator.webView(webView, decidePolicyFor: action, decisionHandler: decisionHandler)
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        if armed, held == nil, let navigation {
            held = navigation
            return
        }
        guard !isHeld(navigation) else { return }
        if let held, released == nil {
            coordinator?.webView(webView, didStartProvisionalNavigation: held)
            let interrupted = NSError(domain: "WebKitErrorDomain", code: WebCoordinator.frameLoadInterrupted)
            coordinator?.webView(webView, didFailProvisionalNavigation: held, withError: interrupted)
            released = .now
        }
        coordinator?.webView(webView, didStartProvisionalNavigation: navigation)
    }

    func webView(_ webView: WKWebView, didReceiveServerRedirectForProvisionalNavigation navigation: WKNavigation!) {
        guard !isHeld(navigation) else { return }
        coordinator?.webView(webView, didReceiveServerRedirectForProvisionalNavigation: navigation)
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        guard !isHeld(navigation) else { return }
        coordinator?.webView(webView, didCommit: navigation)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard !isHeld(navigation) else { return }
        coordinator?.webView(webView, didFinish: navigation)
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        guard !isHeld(navigation) else { return }
        coordinator?.webView(webView, didFailProvisionalNavigation: navigation, withError: error)
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        guard !isHeld(navigation) else { return }
        coordinator?.webView(webView, didFail: navigation, withError: error)
    }
}

/// Passes a page's navigation callbacks on to its coordinator, and steps Back each time the
/// copy's page commits, up to `times` times.
@MainActor
final class BackAtCommit: NSObject, WKNavigationDelegate {
    private weak var coordinator: WebCoordinator?
    private let times: Int
    private(set) var steps = 0

    init(_ times: Int, for coordinator: WebCoordinator) {
        self.times = times
        self.coordinator = coordinator
    }

    override func responds(to selector: Selector!) -> Bool {
        super.responds(to: selector) || coordinator?.responds(to: selector) == true
    }

    override func forwardingTarget(for selector: Selector!) -> Any? {
        coordinator?.responds(to: selector) == true ? coordinator : super.forwardingTarget(for: selector)
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        coordinator?.webView(webView, didCommit: navigation)
        guard coordinator?.copyMade != nil, steps < times else { return }
        steps += 1
        webView.goBack()
    }
}

/// Passes a page's navigation callbacks on to its coordinator, noting each main-frame request.
@MainActor
final class MainFrameRequests: NSObject, WKNavigationDelegate {
    private weak var coordinator: WebCoordinator?
    private(set) var requests: [URLRequest] = []

    init(_ coordinator: WebCoordinator) { self.coordinator = coordinator }

    override func responds(to selector: Selector!) -> Bool {
        super.responds(to: selector) || coordinator?.responds(to: selector) == true
    }

    override func forwardingTarget(for selector: Selector!) -> Any? {
        coordinator?.responds(to: selector) == true ? coordinator : super.forwardingTarget(for: selector)
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void) {
        if action.targetFrame?.isMainFrame != false { requests.append(action.request) }
        guard let coordinator else { return decisionHandler(.allow) }
        coordinator.webView(webView, decidePolicyFor: action, decisionHandler: decisionHandler)
    }
}

/// Passes a page's navigation callbacks on to its coordinator, and runs `script` in the page
/// as WebKit asks about, or starts, the next load, noting whether the copy's pill was up, and
/// `act` with it. With `holdingFinish`, each finish reaches the coordinator that much later.
@MainActor
final class LoadStarts: NSObject, WKNavigationDelegate {
    enum Moment { case asked, started }

    private weak var coordinator: WebCoordinator?
    private var script: String?
    private let moment: Moment
    private let holdingFinish: Duration?
    private let act: @MainActor () -> Void
    private(set) var ranIn: String?
    private(set) var ranUnderPill = false

    init(running script: String, _ moment: Moment, holdingFinish: Duration? = nil, for coordinator: WebCoordinator,
         act: @escaping @MainActor () -> Void = {}) {
        self.script = script
        self.moment = moment
        self.holdingFinish = holdingFinish
        self.coordinator = coordinator
        self.act = act
    }

    override func responds(to selector: Selector!) -> Bool {
        super.responds(to: selector) || coordinator?.responds(to: selector) == true
    }

    override func forwardingTarget(for selector: Selector!) -> Any? {
        coordinator?.responds(to: selector) == true ? coordinator : super.forwardingTarget(for: selector)
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void) {
        if moment == .asked { run(in: webView) }
        guard let coordinator else { return decisionHandler(.allow) }
        coordinator.webView(webView, decidePolicyFor: action, decisionHandler: decisionHandler)
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        if moment == .started { run(in: webView) }
        coordinator?.webView(webView, didStartProvisionalNavigation: navigation)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard let holdingFinish else {
            coordinator?.webView(webView, didFinish: navigation)
            return
        }
        Task { [weak coordinator] in
            try? await Task.sleep(for: holdingFinish)
            coordinator?.webView(webView, didFinish: navigation)
        }
    }

    private func run(in webView: WKWebView) {
        guard let script else { return }
        self.script = nil
        ranUnderPill = coordinator?.copyMade != nil
        webView.evaluateJavaScript(script) { [weak self] result, _ in self?.ranIn = result as? String }
        act()
    }
}

/// A starter copy and the app it becomes.
@MainActor
final class StarterCopyTests: XCTestCase {
    private func invite() -> InviteLink {
        InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "recipes",
                   invite: UUID().uuidString, host: appHost, name: "Recipe Box", to: "Sam")
    }

    /// Two invites for one host, the first with its starter copy open: the second's claim
    /// landing makes the starter the app, and the first's expiry or withdrawal leaves that
    /// app and its copy alone.
    func testAStarterAnotherInviteClaimedKeepsItsCopy() async throws {
        let guests = GuestManager.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let first = invite(), second = invite()
        await guests.accept(first)
        await guests.accept(second)
        let membershipID = try XCTUnwrap(guests.membershipID(for: first))
        XCTAssertEqual(guests.membershipID(for: second), membershipID)
        let storeID = try saveCopy(recipeBox, in: .shared)
        defer { CopyStore.shared.remove(storeID) }
        registry.addShared(name: "Recipe Box", host: appHost, slug: "recipes", membershipID: membershipID, sharedBy: "Riley",
                           dataStoreID: storeID, starterExpires: .now - 1, starterInvite: first.invite)
        XCTAssertEqual(guests.starterApp(for: first)?.dataStoreID, storeID)

        // The second invite's claim lands, as its join adds it, and the app's first live load
        // brings it a copy.
        let app = try XCTUnwrap(registry.addShared(name: "Recipe Box", host: appHost, slug: "recipes", membershipID: membershipID,
                                                   sharedBy: "Riley"))
        XCTAssertNil(guests.starterApp(for: first))
        let liveStore = try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        defer { CopyStore.shared.remove(liveStore) }
        await guests.resumePending()
        XCTAssertNotNil(CopyStore.shared.stamp(for: liveStore), "the first invite's expiry took the app's copy")
        XCTAssertNotNil(guests.membershipID(for: first), "the first invite went before its withdrawal")
        await guests.cancel(first)
        XCTAssertTrue(registry.apps.contains { $0.id == app.id }, "withdrawing the first invite took the app")
        XCTAssertNotNil(CopyStore.shared.stamp(for: liveStore))
        await guests.leave(membershipID)
    }

    /// A starter copy the link's key signed, for a host the node's status doesn't list, doesn't
    /// open: whoever relayed the link could have swapped the host for a made-up one under the
    /// owner's suffix and signed a starter for it. No app is added and the copy isn't kept. The
    /// same starter opens once the status lists the host, offline as a computer that's off is.
    func testAStarterForAHostMissingFromThePeersDoesntOpen() async throws {
        let guests = GuestManager.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        let vectors = try MailboxVectors.load()
        let signer = Curve25519.Signing.PrivateKey()
        var link = invite()
        link.sign = MailboxSeal.name(signer.publicKey.rawRepresentation)
        NetworkPath.shared.pretend(satisfied: false)
        await guests.accept(link)
        NetworkPath.shared.pretend(satisfied: true)
        let membershipID = try XCTUnwrap(guests.membershipID(for: link))
        addTeardownBlock { @MainActor in await guests.leave(membershipID) }
        NodeManager.shared.memberships.update(membershipID) { membership in
            for index in membership.pendingClaims.indices { membership.pendingClaims[index].registeredNode = true }
        }

        // The relay serves the starter, made now and signed with the link's key, and its body.
        var fields = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(vectors.starter.plain.utf8)) as? [String: Any])
        fields["host"] = appHost
        fields["invite"] = link.invite
        fields["made"] = ISO8601DateFormatter().string(from: .now)
        fields["expires"] = ISO8601DateFormatter().string(from: .now + 7 * 24 * 3600)
        let plain = try JSONSerialization.data(withJSONObject: fields)
        let keys = MailboxSeal.Starter(authKey: link.key, host: appHost)
        let sealed = try XCTUnwrap(AES.GCM.seal(try signer.signature(for: plain) + plain, using: keys.key).combined)
        let paths = ["/v1/box/s/\(keys.name)", "/v1/box/c/AAECAwQFBgcICQoLDA0ODw"]
        StubProtocol.answers[paths[0]] = (200, [:], sealed)
        StubProtocol.answers[paths[1]] = (200, [:], try XCTUnwrap(Data(base64Encoded: vectors.body.sealed)))
        let store = temporaryStore(self)
        let root = store.root.deletingLastPathComponent()
        let mailbox = guests.mailbox
        guests.mailbox = Mailbox(relay: URL(string: "https://relay.test/")!, session: StubProtocol.session(), store: store,
                                 ledger: MailboxLedger(file: root.appendingPathComponent("mailbox.json")),
                                 staging: root.appendingPathComponent("staged"))
        addTeardownBlock { @MainActor in
            guests.mailbox = mailbox
            for path in paths { StubProtocol.answers[path] = nil }
        }
        func status(listing peer: String) -> TailnetStatus? {
            TailnetStatus.decode(Data(#"{"BackendState":"Running","CurrentTailnet":{"Name":"riley@","MagicDNSSuffix":"tailabc123.ts.net"},"Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},"Peer":{"p0":{"DNSName":"\#(peer).","OS":"linux","Online":false,"UserID":1,"Tags":["tag:ovenlight-app-recipes"]}}}"#.utf8))
        }

        await guests.openStarter(link.invite, in: membershipID, status: status(listing: "notes.tailabc123.ts.net"))
        XCTAssertFalse(registry.apps.contains { $0.membershipID == membershipID }, "the starter for an unlisted host added its app")
        XCTAssertEqual((try? FileManager.default.contentsOfDirectory(atPath: store.root.path)) ?? [], [], "the starter's copy was kept")

        await guests.openStarter(link.invite, in: membershipID, status: status(listing: appHost))
        let starter = try XCTUnwrap(guests.starterApp(for: link), "the starter for a listed host didn't open")
        XCTAssertNotNil(store.copy(for: starter.dataStoreID))
    }

    /// The claim starts the starter's app in a fresh data store and drops the starter's, copy
    /// and all: whoever relayed the link could have signed what the starter left there.
    func testAClaimStartsTheAppInAFreshDataStore() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let storeID = try saveCopy(recipeBox, in: .shared)
        defer { CopyStore.shared.remove(storeID) }
        let starter = try XCTUnwrap(registry.addShared(name: "Recipe Box", host: appHost, slug: "recipes", membershipID: "m1",
                                                       sharedBy: "Riley", dataStoreID: storeID, starterExpires: .now + 3600,
                                                       starterInvite: "i0"))
        let claimed = try XCTUnwrap(registry.addShared(name: "Recipe Box", host: appHost, slug: "recipes", membershipID: "m1",
                                                       sharedBy: "Riley"))
        XCTAssertEqual(claimed.id, starter.id)
        XCTAssertNotEqual(claimed.dataStoreID, storeID)
        XCTAssertEqual(AppRegistry(directory: dir, session: { _ in nil }).apps.map(\.dataStoreID), [claimed.dataStoreID])
        for _ in 0..<50 where CopyStore.shared.stamp(for: storeID) != nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNil(CopyStore.shared.stamp(for: storeID), "the starter's copy went with its store")
        XCTAssertEqual(registry.addShared(name: "Recipe Box", host: appHost, slug: "recipes", membershipID: "m1",
                                          sharedBy: "Riley")?.dataStoreID, claimed.dataStoreID, "a claim again keeps the app's store")
    }

    /// The record of whom an app's computer takes the phone for outlives its copy's removal, and
    /// goes with the app's data store at once, not at the next launch's sweep.
    func testLeavingAnAppDeletesItsPersonRecord() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let app = try XCTUnwrap(registry.addShared(name: "Recipe Box", host: appHost, slug: "recipes", membershipID: "m1", sharedBy: "Riley"))
        let storeID = try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        CopyStore.shared.remove(storeID)
        XCTAssertEqual(CopyStore.shared.person(of: storeID), "guest:p-sam", "the copy's removal keeps the record")
        await registry.remove([app.id])
        XCTAssertNil(CopyStore.shared.person(of: storeID), "the record outlived the app's data store")
    }

    /// Stopping sharing deletes the app's website data store, and the copy kept with it, at once.
    func testRemovingASharedAppDeletesItsDataStore() async throws {
        // The launch's sweep removes stores no app of the host's own uses: one overlapping this
        // test's removal can leave the store listed until the next launch.
        try await waitOutTheLaunchSweep()
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let app = try XCTUnwrap(registry.addShared(name: "Recipe Box", host: appHost, slug: "recipes", membershipID: "m1", sharedBy: "Riley"))
        let storeID = try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        let cookie = try XCTUnwrap(HTTPCookie(properties: [.domain: appHost, .path: "/", .name: "session", .value: "1"]))
        _ = WKWebsiteDataStore.default()
        await WKWebsiteDataStore(forIdentifier: storeID).httpCookieStore.setCookie(cookie)
        func stores() async -> [UUID] {
            await withCheckedContinuation { continuation in
                WKWebsiteDataStore.fetchAllDataStoreIdentifiers { continuation.resume(returning: $0) }
            }
        }
        let before = await stores()
        XCTAssertTrue(before.contains(storeID))
        await registry.remove([app.id])
        XCTAssertNil(CopyStore.shared.stamp(for: storeID), "the copy outlived its app")
        // A store can come back after its removal reports success (see `removeDataStores`).
        await registry.removalRounds?.value
        let after = await stores()
        XCTAssertFalse(after.contains(storeID), "its data store outlived it: \(webKitFiles(of: storeID))")
    }

    /// What WebKit keeps on disk for a store, by name and size only: whether the store is still
    /// there, or something wrote to it after its removal.
    private func webKitFiles(of storeID: UUID) -> String {
        let library = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask)[0]
        let stores = library.appendingPathComponent("WebKit/\(Bundle.main.bundleIdentifier ?? "")/WebsiteDataStore")
        guard let dir = (try? FileManager.default.contentsOfDirectory(at: stores, includingPropertiesForKeys: nil))?
            .first(where: { $0.lastPathComponent.lowercased() == storeID.uuidString.lowercased() }) else { return "no directory" }
        let files = FileManager.default.enumerator(at: dir, includingPropertiesForKeys: [.fileSizeKey, .isDirectoryKey])?
            .compactMap { $0 as? URL } ?? []
        let entries = files.map { url in
            let values = try? url.resourceValues(forKeys: [.fileSizeKey, .isDirectoryKey])
            let name = url.path.replacingOccurrences(of: dir.path + "/", with: "")
            return values?.isDirectory == true ? name + "/" : "\(name) \(values?.fileSize ?? 0)"
        }
        return "its directory holds \(entries.isEmpty ? "nothing" : entries.joined(separator: ", "))"
    }

    /// Clear App Data keeps the app and its notification key, so the computer takes this
    /// iPhone for the same person: the record moves to the new store, and the old one goes.
    func testClearingAnAppsDataKeepsItsPersonRecord() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let app = try XCTUnwrap(registry.addShared(name: "Recipe Box", host: appHost, slug: "recipes", membershipID: "m1", sharedBy: "Riley"))
        let storeID = try saveCopy(recipeBox, in: .shared, id: app.dataStoreID)
        CopyStore.shared.see("guest:p-annie", for: storeID)
        await registry.clearData(app.id)
        let newID = try XCTUnwrap(registry.apps.first { $0.id == app.id }?.dataStoreID)
        defer { CopyStore.shared.removePerson(of: newID) }
        XCTAssertNotEqual(newID, storeID)
        XCTAssertEqual(CopyStore.shared.person(of: newID), "guest:p-annie", "a mailbox copy for Sam would come in")
        XCTAssertNil(CopyStore.shared.person(of: storeID))
        XCTAssertNil(CopyStore.shared.stamp(for: storeID), "the copy outlived the data it was cleared with")
    }

    /// Removing a starter app withdraws its invite, so its claim can't open it again.
    func testRemovingAStarterWithdrawsItsInvite() async throws {
        let guests = GuestManager.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let waiting = invite()
        await guests.accept(waiting)
        let membershipID = try XCTUnwrap(guests.membershipID(for: waiting))
        let starter = try XCTUnwrap(registry.addShared(name: "Recipe Box", host: appHost, slug: "recipes", membershipID: membershipID,
                                                       sharedBy: "Riley", dataStoreID: UUID(), starterExpires: .now + 3600,
                                                       starterInvite: waiting.invite))
        await guests.remove(starter)
        XCTAssertNil(guests.membershipID(for: waiting), "its claim still waits, to open the starter again")
        await guests.resumePending()
        XCTAssertFalse(registry.apps.contains { $0.membershipID == membershipID })
        await NodeManager.shared.removeGuest(membershipID)
    }
}
