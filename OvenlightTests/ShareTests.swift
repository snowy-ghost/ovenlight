import UniformTypeIdentifiers
import XCTest
@testable import Ovenlight

/// Sharing into an app: what a manifest declares, what an item becomes, which rows the picker
/// shows, and the one file a share rests in.
@MainActor
final class ShareTests: XCTestCase {
    private let manifestURL = URL(string: "https://notes.tail1.ts.net/app/manifest.webmanifest")!
    private let all = ShareTarget.Params(title: "title", text: "text", url: "url")

    private func app(_ name: String = "Recipe Box", shareTarget: ShareTarget? = nil, sharedBy: String? = nil) -> WebApp {
        var app = WebApp(name: name, startURL: URL(string: "https://\(name.lowercased().filter(\.isLetter)).tail1.ts.net/")!)
        app.shareTarget = shareTarget
        if let sharedBy {
            app.membershipID = "m-\(sharedBy)"
            app.sharedBy = sharedBy
        }
        return app
    }

    private func target(_ action: String = "/share", method: String = "GET", enctype: String = ShareTarget.urlencoded,
                        params: ShareTarget.Params? = nil) -> ShareTarget {
        ShareTarget(action: action, method: method, enctype: enctype, params: params ?? all)
    }

    private func request(_ send: ShareTarget.Send, file: StaticString = #filePath, line: UInt = #line) throws -> URLRequest {
        guard case .request(let request) = send else {
            XCTFail("no request: \(send)", file: file, line: line)
            throw URLError(.badURL)
        }
        return request
    }

    private func parsed(_ declared: String) -> ShareTarget? {
        let json = try? JSONSerialization.jsonObject(with: Data(declared.utf8)) as? [String: Any]
        return json.flatMap { ShareTarget(manifest: $0, manifestURL: manifestURL) }
    }

    // MARK: What a manifest declares

    func testAConnectorsShareTargetIsRead() throws {
        let manifest = try XCTUnwrap(OvenlightManifest.parse(Data("""
            {"name": "Recipe Box", "slug": "recipes", "icon": null, "themeColor": null, "version": 1,
             "shareTarget": {"action": "/share", "method": "POST", "enctype": "application/x-www-form-urlencoded",
                             "params": {"title": "t", "text": "x", "url": "u"}}}
            """.utf8)))
        XCTAssertEqual(manifest.shareTarget, target(method: "POST", params: .init(title: "t", text: "x", url: "u")))
        let without = try XCTUnwrap(OvenlightManifest.parse(Data(#"{"name": "Plain", "shareTarget": null, "version": 1}"#.utf8)))
        XCTAssertNil(without.shareTarget)
    }

    /// An app without a connector: its action resolves against its manifest, as the connector's does.
    func testAManifestsShareTargetIsReadWithoutAConnector() throws {
        let meta = ManifestParser.metadata(fromManifest: Data(#"{"share_target": {"action": "share?from=phone#x", "params": {"url": "link"}}}"#.utf8),
                                           manifestURL: manifestURL)
        XCTAssertEqual(meta.shareTarget, target("/app/share?from=phone", params: .init(url: "link")))
        XCTAssertNil(ManifestParser.metadata(fromManifest: Data("{}".utf8), manifestURL: manifestURL).shareTarget)
    }

    /// Whether the picker lists an app whose manifest declares `declared`, for an item with all three fields.
    private func listed(_ declared: String) -> Bool {
        let item = ShareItem(title: "Soup", text: "Leek and potato", url: "https://example.com/soup")
        return !ShareRows(apps: [app(shareTarget: parsed(declared))], item: item, unreachable: []).isEmpty
    }

    func testAShareTargetAPhoneCantUseIsNone() {
        XCTAssertFalse(listed(#"{"action": "https://elsewhere.example/share", "params": {"url": "url"}}"#), "off origin")
        XCTAssertFalse(listed(#"{"action": "//elsewhere.example/share", "params": {"url": "url"}}"#), "another host as a path")
        XCTAssertFalse(listed(#"{"params": {"url": "url"}}"#), "no action")
        XCTAssertFalse(listed(#"{"action": "/share", "method": "PUT", "params": {"url": "url"}}"#), "another method")
        XCTAssertFalse(listed(#"{"action": "/share", "params": {}}"#), "no params")
        XCTAssertFalse(listed(#"{"action": "/share", "params": {"files": []}}"#), "only files")
        XCTAssertTrue(listed(#"{"action": "/share", "params": {"url": "url"}}"#))
    }

    /// The connector's reading is the one to agree with: a field that's there with another type
    /// makes the target unusable, an empty method is no method, keys go by their case, and spaces
    /// around the action aren't part of it.
    func testAShareTargetReadsAsTheConnectorReadsIt() {
        XCTAssertFalse(listed(#"{"action": "/share", "method": "", "params": {"url": "url"}}"#), "empty method")
        XCTAssertFalse(listed(#"{"action": "/share", "method": 5, "params": {"url": "url"}}"#), "numeric method")
        XCTAssertFalse(listed(#"{"action": "/share", "enctype": 5, "params": {"url": "url"}}"#), "numeric enctype")
        XCTAssertFalse(listed(#"{"action": "/share", "params": {"url": 1, "text": "text"}}"#), "numeric param")
        XCTAssertFalse(listed(#"{"action": "/share", "params": "url"}"#), "params not an object")
        XCTAssertFalse(listed(#"{"ACTION": "/share", "Params": {"URL": "url"}}"#), "upper-case keys")
        XCTAssertEqual(parsed(#"{"action": " share ", "params": {"url": "url"}}"#)?.action, "/app/share", "padded action")
        XCTAssertTrue(listed(#"{"action": " /share ", "params": {"url": "url"}}"#), "padded action")
        XCTAssertTrue(listed(#"{"action": "/share", "method": null, "params": {"url": "url", "text": null}}"#), "a null member is none")
    }

    /// Multipart stays as declared, for a later version, and this one sends nothing to it.
    func testAMultipartTargetIsKeptAndSkipped() throws {
        let kept = try XCTUnwrap(parsed(#"{"action": "/share", "method": "POST", "enctype": "multipart/form-data", "params": {"text": "body"}}"#))
        XCTAssertEqual(kept.enctype, "multipart/form-data")
        XCTAssertFalse(kept.canSend(to: app()))
        XCTAssertEqual(kept.send(ShareItem(text: "Soup"), to: app()), .unusable)
    }

    /// Only the app's own origin, whatever a saved target says: the action is checked as it's sent.
    func testAnActionOffTheAppsOriginCantBeSent() {
        for action in ["https://elsewhere.example/share", "//elsewhere.example/share", "share", "/\\elsewhere.example", ""] {
            XCTAssertFalse(target(action).canSend(to: app()), action)
            XCTAssertEqual(target(action).send(ShareItem(text: "Soup"), to: app()), .unusable, action)
        }
        XCTAssertTrue(target().canSend(to: app()))
    }

    // MARK: Old data

    /// 1.0.x's apps.json opens, and a field that doesn't read costs only that field.
    func testAppsFromBeforeShareTargetsStillOpen() throws {
        let id = UUID(), store = UUID()
        let old = #"{"id": "\#(id)", "name": "Notes", "startURL": "https://notes.tail1.ts.net/", "dataStoreID": "\#(store)", "discovered": true, "isNew": false}"#
        let app = try JSONDecoder().decode(WebApp.self, from: Data(old.utf8))
        XCTAssertEqual(app.name, "Notes")
        XCTAssertNil(app.shareTarget)
        let wrong = old.replacingOccurrences(of: #""isNew": false"#, with: #""isNew": false, "shareTarget": "soon""#)
        XCTAssertNil(try JSONDecoder().decode(WebApp.self, from: Data(wrong.utf8)).shareTarget)
    }

    func testAShareTargetIsSavedWithItsApp() throws {
        let saved = app(shareTarget: target(method: "POST"))
        XCTAssertEqual(try JSONDecoder().decode(WebApp.self, from: JSONEncoder().encode(saved)).shareTarget, target(method: "POST"))
    }

    func testDiscoveryBringsAnAppsShareTarget() {
        let found = DiscoveredApp(host: "notes.tail1.ts.net", manifest: OvenlightManifest(name: "Notes", shareTarget: target(), version: 1))
        let added = DiscoveryMerge.merge([found], into: [], dismissedHosts: [])
        XCTAssertEqual(added.first?.shareTarget, target())
        var gone = found
        gone.manifest.shareTarget = nil
        XCTAssertNil(DiscoveryMerge.merge([gone], into: added, dismissedHosts: []).first?.shareTarget, "the app stopped taking shares")
    }

    // MARK: What an item becomes

    func testALoneWebURLInTheTextMovesToTheURL() {
        XCTAssertEqual(ShareItem(text: " https://example.com/a?b=c\n"), ShareItem(url: "https://example.com/a?b=c"))
        XCTAssertEqual(ShareItem(text: "HTTP://example.com").url, "HTTP://example.com")
    }

    func testOtherTextStaysText() {
        for text in ["see https://example.com/a", "https://example.com/a https://example.com/b", "ftp://example.com/a", "mailto:sam@example.com", "file:///etc/hosts", "https://"] {
            XCTAssertEqual(ShareItem(text: text).text, text)
            XCTAssertEqual(ShareItem(text: text).url, "", text)
        }
        XCTAssertEqual(ShareItem(text: "https://example.com/b", url: "https://example.com/a").text, "https://example.com/b", "a URL it has already")
    }

    /// The share sheet's first text is the one kept, over the caption.
    func testTheExtensionKeepsTheFirstTextItsGiven() async {
        let input = NSExtensionItem()
        input.attributedContentText = NSAttributedString(string: "caption")
        input.attachments = [NSItemProvider(object: "a" as NSString), NSItemProvider(object: "b" as NSString)]
        let item = await ShareItem.from([input]).item
        XCTAssertEqual(item.text, "a")
    }

    /// Done waits for the outcome, since ending the extension sooner could end it before the
    /// share is saved. Until then a spinner shows it's at work.
    func testTheExtensionsDoneWaitsForTheOutcome() async throws {
        let controller = ShareViewController()
        controller.loadViewIfNeeded()
        let stack = try XCTUnwrap(controller.view.subviews.first as? UIStackView)
        let message = try XCTUnwrap(stack.arrangedSubviews.first { $0 is UILabel } as? UILabel)
        let done = try XCTUnwrap(stack.arrangedSubviews.last as? UIButton)
        let loading = try XCTUnwrap(stack.arrangedSubviews.first { $0 is UIActivityIndicatorView } as? UIActivityIndicatorView,
                                    "nothing shows while the share loads")
        XCTAssertFalse(done.isEnabled)
        XCTAssertTrue(loading.isAnimating)
        for _ in 0..<200 where message.text == nil { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(message.text, "Ovenlight found no link or text in this share.", "with no extension context, nothing came")
        XCTAssertTrue(done.isEnabled)
        XCTAssertFalse(loading.isAnimating)
        XCTAssertTrue(loading.isHidden)
    }

    /// A share with no link or text in it isn't told it's a file: only a file is. One whose text
    /// didn't load is told Ovenlight couldn't take it, as a failed hand-off is, and keeps nothing,
    /// not even its caption.
    func testAnEmptyTextShareIsNotCalledAFile() async throws {
        let empty = NSExtensionItem()
        empty.attributedTitle = NSAttributedString(string: "Empty note")
        empty.attachments = [NSItemProvider(object: "  " as NSString)]
        let file = NSExtensionItem(), image = NSExtensionItem()
        file.attachments = [NSItemProvider(object: URL(fileURLWithPath: "/tmp/March export.csv") as NSURL)]
        image.attachments = [NSItemProvider(item: Data([1, 2]) as NSData, typeIdentifier: UTType.png.identifier)]
        func failing() -> NSItemProvider {
            let failing = NSItemProvider()
            failing.registerDataRepresentation(forTypeIdentifier: UTType.utf8PlainText.identifier, visibility: .all) {
                $0(nil, CocoaError(.fileReadUnknown))
                return nil
            }
            return failing
        }
        let unreadable = NSExtensionItem(), captioned = NSExtensionItem()
        unreadable.attachments = [failing()]
        // The caption alone isn't the share.
        captioned.attributedContentText = NSAttributedString(string: "Look at this")
        captioned.attachments = [failing()]
        let handoff = handoff()
        defer { handoff.delete() }
        let files = "Ovenlight accepts links and text, not files."
        for (items, words) in [([empty], "Ovenlight found no link or text in this share."), ([file], files), ([image], files),
                               ([unreadable], "Ovenlight couldn’t receive this. Try sharing it again."),
                               ([captioned], "Ovenlight couldn’t receive this. Try sharing it again.")] {
            let controller = ShareViewController()
            await controller.take(items, handoff: handoff) {}
            XCTAssertEqual(controller.message.text, words)
            XCTAssertNil(handoff.read())
        }
    }

    /// Done waits for the way back too: once the extension ends, the system can end it before
    /// the notification is queued.
    func testTheExtensionsDoneWaitsForTheWayBack() async throws {
        let controller = ShareViewController()
        let input = NSExtensionItem()
        input.attachments = [NSItemProvider(object: "Soup" as NSString)]
        let handoff = handoff()
        defer { handoff.delete() }
        var queued: CheckedContinuation<Void, Never>?
        let taking = Task { await controller.take([input], handoff: handoff) { await withCheckedContinuation { queued = $0 } } }
        for _ in 0..<200 where queued == nil { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(handoff.read()?.text, "Soup")
        XCTAssertFalse(controller.done.isEnabled, "Done before the way back was queued")
        queued?.resume()
        await taking.value
        XCTAssertTrue(controller.done.isEnabled)
        XCTAssertEqual(controller.message.text, "Open Ovenlight to choose an app")
    }

    func testOnlyDeclaredParamsAreSent() {
        let item = ShareItem(title: "Soup", text: "Good soup", url: "https://example.com/soup")
        let fields = target(params: .init(title: "name", url: "link")).fields(for: item)
        XCTAssertEqual(fields.map(\.name), ["name", "link"])
        XCTAssertEqual(fields.map(\.value), ["Soup", "https://example.com/soup"])
    }

    func testEmptyFieldsAreLeftOut() {
        XCTAssertEqual(target().fields(for: ShareItem(url: "https://example.com/soup")).map(\.name), ["url"])
    }

    func testAURLWithNoParamGoesAtTheEndOfTheText() {
        let declared = target(params: .init(text: "body"))
        XCTAssertEqual(declared.fields(for: ShareItem(text: "Good soup", url: "https://example.com/soup")).first?.value, "Good soup https://example.com/soup")
        XCTAssertEqual(declared.fields(for: ShareItem(url: "https://example.com/soup")).first?.value, "https://example.com/soup")
    }

    // MARK: The request

    func testAGETOpensTheActionWithTheFormInItsQuery() throws {
        let request = try request(target(params: .init(title: "t", text: "x", url: "u")).send(
            ShareItem(title: "Soup & bread", text: "1 + 1 = é", url: "https://example.com/?a=b"), to: app()))
        XCTAssertEqual(request.url?.absoluteString,
                       "https://recipebox.tail1.ts.net/share?t=Soup+%26+bread&x=1+%2B+1+%3D+%C3%A9&u=https%3A%2F%2Fexample.com%2F%3Fa%3Db")
        XCTAssertEqual(request.httpMethod, "GET")
        XCTAssertNil(request.httpBody)
    }

    /// The connector keeps no copy of a request that says it's a share, whichever way it goes.
    func testAShareSaysItsAShare() throws {
        for method in ["GET", "POST"] {
            let request = try request(target(method: method).send(ShareItem(text: "Soup"), to: app()))
            XCTAssertEqual(request.value(forHTTPHeaderField: "Ovenlight-Share"), "1", method)
        }
    }

    func testAFragmentInTheActionIsLeftOut() throws {
        let get = try request(target("/share?from=phone#top").send(ShareItem(text: "Soup"), to: app()))
        XCTAssertEqual(get.url?.absoluteString, "https://recipebox.tail1.ts.net/share?from=phone&text=Soup")
        let post = try request(target("/share#top", method: "POST").send(ShareItem(text: "Soup"), to: app()))
        XCTAssertEqual(post.url?.absoluteString, "https://recipebox.tail1.ts.net/share")
    }

    func testAGETKeepsTheActionsOwnQuery() throws {
        let request = try request(target("/share?from=phone").send(ShareItem(text: "Soup"), to: app()))
        XCTAssertEqual(request.url?.absoluteString, "https://recipebox.tail1.ts.net/share?from=phone&text=Soup")
    }

    func testAPOSTCarriesTheFormAsItsBody() throws {
        let request = try request(target(method: "POST", params: .init(text: "x")).send(ShareItem(text: "Soup & bread"), to: app()))
        XCTAssertEqual(request.url?.absoluteString, "https://recipebox.tail1.ts.net/share")
        XCTAssertEqual(request.httpMethod, "POST")
        XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/x-www-form-urlencoded")
        XCTAssertEqual(request.httpBody, Data("x=Soup+%26+bread".utf8))
        XCTAssertNil(request.httpBodyStream)
    }

    func testAGETPast8KBIsTooLong() throws {
        let start = "https://recipebox.tail1.ts.net/share?text=".utf8.count
        let fits = String(repeating: "a", count: ShareTarget.maxURL - start)
        XCTAssertEqual(try request(target().send(ShareItem(text: fits), to: app())).url?.absoluteString.utf8.count, 8192)
        XCTAssertEqual(target().send(ShareItem(text: fits + "a"), to: app()), .tooLong)
    }

    func testAPOSTPast64KBIsTooLong() throws {
        let post = target(method: "POST", params: .init(text: "t"))
        let fits = String(repeating: "a", count: ShareTarget.maxBody - "t=".utf8.count)
        XCTAssertEqual(try request(post.send(ShareItem(text: fits), to: app())).httpBody?.count, 65536)
        XCTAssertEqual(post.send(ShareItem(text: fits + "a"), to: app()), .tooLong)
    }

    /// What the extension cuts can't go out as if it were whole.
    func testAnItemCutToSizeIsTooLong() {
        let huge = ShareItem(text: String(repeating: "a", count: 1_000_000))
        XCTAssertEqual(huge.text.utf8.count, ShareItem.maxFieldBytes)
        XCTAssertEqual(target(method: "POST").send(huge, to: app()), .tooLong)
        XCTAssertEqual(target().send(huge, to: app()), .tooLong)
    }

    /// A cut that ends in white space stays too long once the hand-off reads it back.
    func testAnItemCutToSizeIsStillTooLongOnceReadBack() throws {
        let handoff = handoff()
        let cut = ShareItem(text: String(repeating: "a", count: 65_000) + String(repeating: " ", count: 2_000) + String(repeating: "b", count: 1_000))
        XCTAssertEqual(cut.text.utf8.count, ShareItem.maxFieldBytes)
        try handoff.write(cut)
        XCTAssertEqual(handoff.read(), cut)
        XCTAssertEqual(target(method: "POST").send(try XCTUnwrap(handoff.read()), to: app()), .tooLong)
    }

    /// A text file too long to read whole is unread, not cut: cut after a long run of white
    /// space, it would trim to its first word and go out as if it were whole.
    func testATextFileTooLongToReadWholeIsUnread() async throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".txt")
        try Data(("hello" + String(repeating: " ", count: 1_100_000) + "more words").utf8).write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let provider = NSItemProvider()
        provider.registerFileRepresentation(forTypeIdentifier: UTType.utf8PlainText.identifier, visibility: .all) {
            $0(file, false, nil)
            return nil
        }
        let input = NSExtensionItem()
        input.attachments = [provider]
        let (item, unread) = await ShareItem.from([input])
        XCTAssertTrue(unread, "a text past the read went out as \(item.text.prefix(20).debugDescription)")
        XCTAssertNotEqual(item.text, "hello")
    }

    /// A text file too long to read whole, whose start alone fills a field, comes to the picker
    /// cut, where it's too long to send, rather than as a share to try again.
    func testATextFileTooLongToReadWholeIsTooLongToSend() async throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".txt")
        try Data(String(repeating: "a", count: 1_100_000).utf8).write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let provider = NSItemProvider()
        provider.registerFileRepresentation(forTypeIdentifier: UTType.utf8PlainText.identifier, visibility: .all) {
            $0(file, false, nil)
            return nil
        }
        let input = NSExtensionItem()
        input.attachments = [provider]
        let (item, unread) = await ShareItem.from([input])
        XCTAssertFalse(unread)
        XCTAssertEqual(item.text.utf8.count, ShareItem.maxFieldBytes)
        XCTAssertEqual(target(method: "POST").send(item, to: app()), .tooLong)
        XCTAssertEqual(target().send(item, to: app()), .tooLong)
    }

    // MARK: The picker's rows

    func testRowsGroupByWhoseComputer() {
        let mine = app("Notes", shareTarget: target()), rileys = app("Recipe Box", shareTarget: target(), sharedBy: "Riley")
        let rows = ShareRows(apps: [rileys, mine], item: ShareItem(text: "Soup"), unreachable: [])
        XCTAssertEqual(rows.own.map(\.app.name), ["Notes"])
        XCTAssertEqual(rows.shared.map(\.app.name), ["Recipe Box"])
        XCTAssertEqual(ShareCopy.ownGroup, "Your Computers")
        XCTAssertEqual(ShareCopy.sharedGroup, "Shared with You", "as Settings names the group")
        XCTAssertEqual(ShareCopy.whose(mine), "Your computer")
        XCTAssertEqual(ShareCopy.whose(rileys), "Riley’s computer")
    }

    func testAnAppWhoseComputerCantBeReachedStaysAndCantBeTapped() {
        let asleep = app("Notes", shareTarget: target()), awake = app("Recipe Box", shareTarget: target())
        let rows = ShareRows(apps: [asleep, awake], item: ShareItem(text: "Soup"), unreachable: [asleep.id])
        XCTAssertEqual(rows.own.map(\.app.name), ["Notes", "Recipe Box"])
        XCTAssertEqual(rows.own.map(\.isUnreachable), [true, false])
    }

    func testOnlyAppsThatTakeTheItemAreListed() {
        var starter = app("Starter", shareTarget: target())
        starter.starterExpires = .now.addingTimeInterval(60)
        let apps = [app("No Target"), starter, app("Multipart", shareTarget: target(enctype: "multipart/form-data")),
                    app("Off Origin", shareTarget: target("https://elsewhere.example/share")),
                    app("Only Titles", shareTarget: target(params: .init(title: "t")))]
        XCTAssertEqual(ShareRows(apps: apps, item: ShareItem(text: "Soup"), unreachable: []), ShareRows(apps: [], item: ShareItem(), unreachable: []))
        XCTAssertTrue(ShareRows(apps: apps, item: ShareItem(text: "Soup"), unreachable: []).isEmpty)
        XCTAssertEqual(ShareCopy.empty, "None of your apps accepts this yet.")
    }

    /// A title alone is no share: an app that takes only a title and a link isn't listed for
    /// text with no link.
    func testATitleAloneListsNoApp() {
        let apps = [app("Bookmarks", shareTarget: target(params: .init(title: "title", url: "url")))]
        XCTAssertTrue(ShareRows(apps: apps, item: ShareItem(title: "Groceries", text: "milk"), unreachable: []).isEmpty)
        XCTAssertEqual(ShareRows(apps: apps, item: ShareItem(title: "Groceries", text: "milk", url: "https://a.example/"), unreachable: []).own.map(\.app), apps)
    }

    func testAShareToSomeonesAppSaysWhoCanReadIt() {
        let rileys = app("Recipe Box", sharedBy: "Riley")
        XCTAssertEqual(ShareCopy.confirmTitle(rileys), "Send to Riley’s Computer?")
        XCTAssertEqual(ShareCopy.confirmMessage(rileys), "Riley runs Recipe Box and can read what you send.")
        var unnamed = app("Recipe Box")
        unnamed.membershipID = "m-unnamed"
        XCTAssertEqual(ShareCopy.confirmTitle(unnamed), "Send to Its Owner’s Computer?")
        XCTAssertEqual(ShareCopy.confirmMessage(unnamed), "The person who runs Recipe Box can read what you send.")
        XCTAssertEqual(ShareCopy.whose(unnamed), "Its owner’s computer")
        XCTAssertEqual(ShareCopy.cantReach(unnamed), "Its owner’s computer can’t be reached, so nothing was sent. Share it again when it’s back.")
        XCTAssertEqual(ShareCopy.dontSend, "Don’t Send")
        XCTAssertEqual(ShareCopy.send, "Send")
    }

    func testAFailedSendSaysNothingWasSent() {
        XCTAssertEqual(ShareCopy.cantReach(app(sharedBy: "Riley")), "Riley’s computer can’t be reached, so nothing was sent. Share it again when it’s back.")
        XCTAssertEqual(ShareCopy.cantReach(app()), "Your computer can’t be reached, so nothing was sent. Share it again when it’s back.")
        XCTAssertEqual(ShareCopy.tooLong("Recipe Box"), "This is too long for Recipe Box.")
    }

    /// With the phone offline the picker says so, on its rows and when a send fails, rather
    /// than blaming a computer it couldn't have reached, and so does a share whose page went
    /// before it was sent.
    func testTheSharePickerSaysOfflineWhenThePhoneIs() async throws {
        XCTAssertEqual(ShareCopy.unreachable(offline: true), "Offline")
        XCTAssertEqual(ShareCopy.unreachable(offline: false), "Can’t be reached")
        for shared in [app(), app(sharedBy: "Riley")] {
            XCTAssertEqual(ShareCopy.cantReach(shared, offline: true),
                           "This \(ConnectionCopy.device) is offline, so nothing was sent. Share it again once it’s back online.")
        }
        let server = try await PageServer(["/": .init(body: "<h1>Notes</h1>")])
        defer { server.stop() }
        let probe = WebApp(name: "Probe", startURL: URL(string: "http://localhost:\(server.port)/")!)
        let pool = WebViewPool.shared
        NetworkPath.shared.pretend(satisfied: false)
        addTeardownBlock { @MainActor in
            NetworkPath.shared.pretend(satisfied: true)
            pool.discard(probe.id)
        }
        _ = pool.webView(for: probe)
        pool.share(URLRequest(url: try XCTUnwrap(URL(string: "http://localhost:\(server.port)/share?text=Soup"))), to: probe)
        pool.discard(probe.id)
        let (_, next) = pool.webView(for: probe)
        XCTAssertEqual(next.shareFailureOwed, ShareCopy.cantReach(probe, offline: true))
    }

    // MARK: The hand-off

    private func handoff() -> ShareHandoff {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
        return ShareHandoff(directory: directory)
    }

    func testANewShareReplacesTheOneAtRest() throws {
        let handoff = handoff()
        try handoff.write(ShareItem(text: "Soup"))
        try handoff.write(ShareItem(text: "Bread"))
        XCTAssertEqual(handoff.read()?.text, "Bread")
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: XCTUnwrap(handoff.directory).path).count, 1, "one item at most at rest")
        handoff.delete()
        XCTAssertNil(handoff.read())
    }

    func testAHandoffStaysOutOfBackups() throws {
        let handoff = handoff()
        try handoff.write(ShareItem(text: "Soup"))
        let values = try XCTUnwrap(handoff.directory).resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(values.isExcludedFromBackup, true)
    }

    /// A share waiting for its app can be read only while the iPhone is unlocked. The simulator
    /// reports no file protection, so this reads the options the hand-off is written with.
    func testAWaitingShareIsUnreadableWhileLocked() {
        XCTAssertTrue(ShareHandoff.writeOptions.contains(.completeFileProtection))
    }

    func testAShareGoesAfter24Hours() throws {
        let handoff = handoff()
        try handoff.write(ShareItem(text: "Soup"))
        let written = try XCTUnwrap(FileManager.default.attributesOfItem(atPath: XCTUnwrap(handoff.file).path)[.modificationDate] as? Date)
        handoff.sweep(now: written.addingTimeInterval(24 * 60 * 60 - 1))
        XCTAssertNotNil(handoff.read(), "not yet")
        handoff.sweep(now: written.addingTimeInterval(24 * 60 * 60))
        XCTAssertNil(handoff.read())
    }

    /// A share past its time never shows, and one in time shows only as the root asks, past the lock.
    func testAStaleShareNeverShowsItsPicker() throws {
        let handoff = handoff()
        try handoff.write(ShareItem(text: "Soup"))
        try FileManager.default.setAttributes([.modificationDate: Date.now.addingTimeInterval(-25 * 60 * 60)], ofItemAtPath: XCTUnwrap(handoff.file).path)
        let router = Router()
        router.shareMayShow(handoff)
        XCTAssertNil(router.shareItem)
        XCTAssertNil(router.sheet)
    }

    /// A picker left up past its share's time closes as Ovenlight comes back, rather than staying
    /// with rows that send nothing.
    func testAPickerLeftPastItsTimeCloses() throws {
        let handoff = handoff()
        try handoff.write(ShareItem(text: "Soup"))
        let router = Router()
        router.shareMayShow(handoff)
        XCTAssertEqual(router.sheet?.id, "share")
        try FileManager.default.setAttributes([.modificationDate: Date.now.addingTimeInterval(-25 * 60 * 60)], ofItemAtPath: XCTUnwrap(handoff.file).path)
        router.shareMayShow(handoff)
        XCTAssertNil(handoff.read())
        XCTAssertNil(router.sheet)
    }

    /// A share past its time goes as Ovenlight comes back, before the lock: what UIKit posts
    /// first on a return sweeps the app's own hand-off, and nothing on the way reads the lock.
    func testADayOldShareGoesAsOvenlightComesBack() throws {
        let handoff = ShareHandoff()
        addTeardownBlock { handoff.delete() }
        try handoff.write(ShareItem(text: "Soup"))
        try FileManager.default.setAttributes([.modificationDate: Date.now.addingTimeInterval(-25 * 60 * 60)], ofItemAtPath: XCTUnwrap(handoff.file).path)
        NotificationCenter.default.post(name: UIScene.willEnterForegroundNotification, object: nil)
        XCTAssertNil(handoff.read())
    }

    func testAShareWaitingOpensThePicker() throws {
        let handoff = handoff()
        try handoff.write(ShareItem(text: "Soup"))
        let router = Router()
        router.shareMayShow(handoff)
        XCTAssertEqual(router.shareItem?.text, "Soup")
        XCTAssertEqual(router.sheet?.id, "share")
    }

    /// A new share with the picker up takes the old one's place there, and closing deletes it.
    func testANewShareTakesThePlaceOfTheOneInThePicker() throws {
        let handoff = handoff()
        try handoff.write(ShareItem(text: "Soup"))
        let router = Router()
        router.shareMayShow(handoff)
        try handoff.write(ShareItem(text: "Bread"))
        router.shareMayShow(handoff)
        XCTAssertEqual(router.shareItem?.text, "Bread")
        XCTAssertEqual(router.sheet?.id, "share")
        router.shareClosed(handoff)
        XCTAssertNil(router.shareItem)
        XCTAssertNil(handoff.read(), "closing the picker deletes the item, sent or not")
    }

    func testAShareWaitsForASheetWithWorkInIt() throws {
        let handoff = handoff()
        try handoff.write(ShareItem(text: "Soup"))
        let router = Router()
        let hold = UUID()
        router.hold(hold, true)
        router.shareMayShow(handoff)
        XCTAssertNil(router.sheet)
        router.hold(hold, false)
        XCTAssertEqual(router.sheet?.id, "share")
    }

    /// A link held for a sheet with work in it still goes when the sheet closes. The share's
    /// file stays, for the next look.
    func testAShareWaitingLeavesAHeldInviteAlone() throws {
        let handoff = handoff()
        try handoff.write(ShareItem(text: "Soup"))
        let router = Router()
        let hold = UUID()
        router.hold(hold, true)
        router.handle(try XCTUnwrap(URL(string: "ovenlight://join?invite=1")))
        router.shareMayShow(handoff)
        router.hold(hold, false)
        XCTAssertEqual(router.sheet?.id.hasPrefix("join"), true)
        XCTAssertEqual(handoff.read()?.text, "Soup")
    }

    /// Cancel takes the picker off the screen over a moment, with `shareItem` still set: an
    /// answer from the computer arriving then sends nothing.
    func testASharePickerClosingMeanwhileSendsNothing() throws {
        let item = ShareItem(text: "Soup")
        let handoff = handoff()
        try handoff.write(item)
        let router = Router()
        router.shareItem = item
        router.present(.share)
        let app = app()
        XCTAssertNotNil(router.mayStillSend(item, to: app, among: [app], handoff: handoff))
        XCTAssertNil(router.mayStillSend(ShareItem(text: "Bread"), to: app, among: [app], handoff: handoff))
        router.sheet = nil
        XCTAssertEqual(router.shareItem, item)
        XCTAssertNil(router.mayStillSend(item, to: app, among: [app], handoff: handoff))
    }

    /// An app that leaves the list while its computer is asked (access ended, the owner
    /// forgotten) gets nothing: no page, which would make its data store again, and no cover.
    /// One still listed goes as it's listed now.
    func testAnAppGoneWhileItsComputerIsAskedGetsNothing() throws {
        let item = ShareItem(text: "Soup")
        let handoff = handoff()
        try handoff.write(item)
        let router = Router()
        router.shareItem = item
        router.present(.share)
        let asked = app(shareTarget: target())
        var renamed = asked
        renamed.name = "Recipes"
        XCTAssertEqual(router.mayStillSend(item, to: asked, among: [renamed], handoff: handoff), renamed)
        XCTAssertNil(router.mayStillSend(item, to: asked, among: [app("Notes")], handoff: handoff))
    }

    /// A newer share lands while the first's computer is being asked, with Ovenlight in the
    /// background: sending the first would delete the second's file unseen.
    func testASecondShareLandingMeanwhileIsNotDeletedBySending() throws {
        let item = ShareItem(text: "Soup")
        let handoff = handoff()
        try handoff.write(item)
        let router = Router()
        router.shareItem = item
        router.present(.share)
        try handoff.write(ShareItem(text: "Bread"))
        let app = app()
        XCTAssertNil(router.mayStillSend(item, to: app, among: [app], handoff: handoff))
    }

    /// An alert and a cover released together both fail to show, so a notice queued under the
    /// picker comes up after the app a send opens closes, not with it.
    func testAnAppTheSendOpensComesBeforeANoticeQueuedUnderThePicker() {
        let router = Router()
        let app = app()
        addTeardownBlock { @MainActor in WebViewPool.shared.discard(app.id) }
        router.present(.share)
        router.sheetAppeared()
        var noticeShown = false
        router.afterClear { noticeShown = true }
        router.open(app)
        router.sheetDismissed()
        XCTAssertEqual(router.openApp?.id, app.id)
        XCTAssertFalse(noticeShown, "the notice came up with the app")
        router.openApp = nil
        router.appDismissed()
        XCTAssertTrue(noticeShown)
    }

    /// A share that arrives with an app open asks for its picker twice, and the picker shows once.
    func testASharePresentedTwiceOverAClosingAppShowsOnce() {
        let router = Router()
        let app = app()
        router.open(app)
        router.appAppeared(app)
        router.present(.share)
        router.present(.share)
        router.appDismissed()
        XCTAssertEqual(router.sheet?.id, RootSheet.share.id)
        router.sheetAppeared()
        router.sheet = nil
        router.sheetDismissed()
        XCTAssertNil(router.sheet, "a second picker came up with nothing to send")
    }

    func testTheLastOpenUnderAClosingSheetWins() {
        let router = Router()
        let first = app("Recipe Box"), second = app("Notes")
        addTeardownBlock { @MainActor in
            WebViewPool.shared.discard(first.id)
            WebViewPool.shared.discard(second.id)
        }
        router.present(.settings)
        router.sheetAppeared()
        router.open(first)
        router.open(second)
        router.sheetDismissed()
        XCTAssertEqual(router.openApp?.id, second.id)
        router.appAppeared(second)
        router.openApp = nil
        router.appDismissed()
        XCTAssertNil(router.openApp, "the first app opened as the second closed")
    }

    func testANoticeWaitsForASheetQueuedWithIt() {
        let router = Router()
        let app = app()
        router.open(app)
        router.appAppeared(app)
        var noticeShown = false
        router.afterClear { noticeShown = true }
        router.present(.settings)
        router.appDismissed()
        XCTAssertEqual(router.sheet?.id, RootSheet.settings.id)
        XCTAssertFalse(noticeShown, "the notice came up with the sheet")
        router.sheetAppeared()
        router.sheet = nil
        router.sheetDismissed()
        XCTAssertTrue(noticeShown)
    }
}
