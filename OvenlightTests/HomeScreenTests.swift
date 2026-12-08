import StoreKitTest
import SwiftUI
import TipKit
import WebKit
import XCTest
@testable import Ovenlight

final class HomeGridLayoutTests: XCTestCase {
    /// The width of an iPhone 17 Pro Max.
    private let proMax = HomeGridLayout(width: 440, labelHeight: 15, largeText: false)

    func testFourColumnsInsideTheMargins() {
        XCTAssertEqual(proMax.columns, 4)
        XCTAssertEqual(proMax.iconSize, 64)
        XCTAssertEqual(HomeGridLayout(width: 375, labelHeight: 15, largeText: false).iconSize, 60)
        XCTAssertGreaterThan(proMax.tileCenter(of: 0).x - proMax.tileSize.width / 2, 0)
        XCTAssertLessThan(proMax.tileCenter(of: 3).x + proMax.tileSize.width / 2, 440)
        // The first row sits a little below the top controls, and rows follow one pitch.
        XCTAssertEqual(proMax.tileCenter(of: 0).y - proMax.tileHeight / 2, HomeGridLayout.topMargin, accuracy: 0.001)
        XCTAssertEqual(proMax.tileCenter(of: 9).y - proMax.tileCenter(of: 1).y, 2 * proMax.rowPitch, accuracy: 0.001)
    }

    func testLargeTextGetsThreeColumnsAndBiggerIcons() {
        let large = HomeGridLayout(width: 440, labelHeight: 2 * 30, largeText: true)
        XCTAssertEqual(large.columns, 3)
        XCTAssertEqual(large.iconSize, 72)
        XCTAssertGreaterThanOrEqual(large.tileSize.width, 72)
        XCTAssertLessThanOrEqual(large.tileCenter(of: 2).x + large.tileSize.width / 2, 440)
        XCTAssertEqual(large.tileCenter(of: 3).x, large.tileCenter(of: 0).x, accuracy: 0.001, "the fourth app starts the next row")
    }

    func testLandscapeFitsMoreColumns() {
        // An iPhone 17 Pro on its side, inside the safe area.
        XCTAssertEqual(HomeGridLayout(width: 750, labelHeight: 15, largeText: false).columns, 7)
        XCTAssertEqual(HomeGridLayout(width: 750, labelHeight: 2 * 30, largeText: true).columns, 4)
    }

    func testEverySlotIsFoundFromItsOwnCenterAndNearIt() {
        for index in 0..<60 {
            let center = proMax.tileCenter(of: index)
            XCTAssertEqual(proMax.slot(near: center), index)
            let nudged = CGPoint(x: center.x + proMax.columnWidth * 0.4, y: center.y - proMax.rowPitch * 0.4)
            XCTAssertEqual(proMax.slot(near: nudged), index)
        }
    }

    func testPointsOutsideTheGridClampToTheNearestSlot() {
        XCTAssertEqual(proMax.slot(near: CGPoint(x: -30, y: -50)), 0)
        XCTAssertEqual(proMax.slot(near: CGPoint(x: 470, y: 2)), 3)
        XCTAssertEqual(proMax.slot(near: CGPoint(x: 470, y: proMax.tileCenter(of: 20).y)), 23)
    }
}

final class HomeReorderTests: XCTestCase {
    private struct Item: Identifiable, Equatable { let id: String }
    private let items = ["a", "b", "c", "d", "e"].map(Item.init)

    private func order(_ id: String, _ index: Int) -> String {
        HomeReorder.moving(items, id: id, to: index).map(\.id).joined()
    }

    func testMovesForwardAndBackToTheDroppedIndex() {
        XCTAssertEqual(order("a", 2), "bcade")
        XCTAssertEqual(order("e", 1), "aebcd")
        XCTAssertEqual(order("c", 2), "abcde")
    }

    func testClampsToTheEndsAndIgnoresUnknownIDs() {
        XCTAssertEqual(order("b", 99), "acdeb")
        XCTAssertEqual(order("d", -3), "dabce")
        XCTAssertEqual(order("z", 0), "abcde")
    }

    @MainActor
    func testRegistryMoveSavesTheOrder() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let apps = ["one", "two", "three", "four"].map { registry.add(url: URL(string: "https://\($0).example.com/")!) }

        registry.move(apps[0].id, to: 2)
        XCTAssertEqual(registry.apps.map(\.id), [apps[1], apps[2], apps[0], apps[3]].map(\.id))
        registry.move(apps[3].id, to: 0)

        let reopened = AppRegistry(directory: dir, session: { _ in nil })
        XCTAssertEqual(reopened.apps.map(\.id), [apps[3], apps[1], apps[2], apps[0]].map(\.id))
    }
}

/// The blue dot on apps that arrived on their own and haven't been opened.
@MainActor
final class NewAppDotTests: XCTestCase {
    private var dir: URL!

    override func setUp() {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: dir)
    }

    private func registry() -> AppRegistry { AppRegistry(directory: dir, session: { _ in nil }) }

    func testSharedAndDiscoveredAppsAreNewUntilOpened() async throws {
        let registry = registry()
        let added = registry.add(url: URL(string: "https://typed.example.com/")!)
        let shared = try XCTUnwrap(registry.addShared(name: "Echo Board", host: "echo-board.taildef456.ts.net", slug: "echo-board",
                                                      membershipID: "m1", sharedBy: "Riley"))
        await registry.mergeDiscovered([DiscoveredApp(host: "notes.tailabc123.ts.net", manifest: OvenlightManifest(name: "Notes", version: 1))])
        let notes = registry.apps.first { $0.name == "Notes" }!
        XCTAssertEqual(registry.apps.map(\.isNew), [false, true, true], "an app the user added by address isn't new")

        registry.markOpened(shared.id)
        XCTAssertEqual(registry.apps.map(\.isNew), [false, false, true])

        // Persisted per app: a relaunch keeps both the cleared dot and the remaining one.
        let reopened = self.registry()
        XCTAssertEqual(reopened.apps.map(\.id), [added.id, shared.id, notes.id])
        XCTAssertEqual(reopened.apps.map(\.isNew), [false, false, true])

        // Discovery finding it again, or opening it twice, never brings the dot back.
        await reopened.mergeDiscovered([DiscoveredApp(host: "notes.tailabc123.ts.net", manifest: OvenlightManifest(name: "Notes", version: 1))])
        XCTAssertTrue(reopened.apps[2].isNew)
        reopened.markOpened(notes.id)
        reopened.markOpened(notes.id)
        await reopened.mergeDiscovered([DiscoveredApp(host: "notes.tailabc123.ts.net", manifest: OvenlightManifest(name: "Notes 2", version: 1))])
        XCTAssertFalse(self.registry().apps.contains(where: \.isNew))
    }
}

/// A form's footers and warnings read at 4.5:1 on the warm paper in light mode.
@MainActor
final class FooterContrastTests: XCTestCase {
    /// An app icon's monogram is dark on a light theme color and white on a dark one.
    func testAMonogramIsDarkOnALightThemeColor() throws {
        let environment = EnvironmentValues()
        XCTAssertEqual(AppIconView.letter(on: try XCTUnwrap(Color(hex: "#FFD60A")), in: environment), AppIconView.darkLetter)
        XCTAssertEqual(AppIconView.letter(on: try XCTUnwrap(Color(hex: "#1C3D5A")), in: environment), .white)
        XCTAssertEqual(AppIconView.letter(on: try XCTUnwrap(Color(hex: "#E91E63")), in: environment), .white, "white reads at 3:1 on it")
    }

    /// The Pilot Light store's white labels read at 4.5:1 on its tint in dark mode too, as in light.
    func testTheStoresWhiteLabelReadsOnItsTintInDarkMode() {
        for style in [UIUserInterfaceStyle.light, .dark] {
            for contrast in [UIAccessibilityContrast.normal, .high] {
                let traits = UITraitCollection { $0.userInterfaceStyle = style; $0.accessibilityContrast = contrast }
                var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
                UIColor(PilotLightView.storeTint).resolvedColor(with: traits).getRed(&r, green: &g, blue: &b, alpha: &a)
                let ratio = 1.05 / (luminance(r, g, b) + 0.05)
                XCTAssertGreaterThanOrEqual(ratio, 4.5, "\(style.rawValue) \(contrast.rawValue)")            }
        }
    }

    private func luminance(_ r: CGFloat, _ g: CGFloat, _ b: CGFloat) -> CGFloat {
        func lin(_ c: CGFloat) -> CGFloat { c <= 0.03928 ? c / 12.92 : pow((c + 0.055) / 1.055, 2.4) }
        return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
    }

    /// The darkest pixel in the top `fraction` of the window against the paper behind it, which
    /// is the words' own color wherever a stroke covers a pixel whole.
    private func contrast<Root: View>(of root: Root, style: UIUserInterfaceStyle, scanning fraction: Int, file: StaticString = #filePath, line: UInt = #line) throws -> CGFloat {
        let (pixels, w, h) = try render(root, style: style, file: file, line: line)
        func at(_ x: Int, _ y: Int) -> (CGFloat, CGFloat, CGFloat) {
            let i = (y * w + x) * 4
            return (CGFloat(pixels[i]) / 255, CGFloat(pixels[i + 1]) / 255, CGFloat(pixels[i + 2]) / 255)
        }
        // The paper, in the bottom corner; the words are in the top part, under the one row.
        let paper = luminance(at: at(w - 2, h - 2))
        var extreme = paper
        for y in 0..<(h / fraction) {
            for x in 0..<w {
                let value = luminance(at: at(x, y))
                if abs(value - paper) > abs(extreme - paper) { extreme = value }
            }
        }
        let (hi, lo) = (max(paper, extreme), min(paper, extreme))
        return (hi + 0.05) / (lo + 0.05)
    }

    /// `root` in a window, as RGBA pixels with the image's width and height.
    private func render<Root: View>(_ root: Root, style: UIUserInterfaceStyle, file: StaticString = #filePath, line: UInt = #line) throws -> ([UInt8], Int, Int) {
        let host = UIHostingController(rootView: root)
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene, file: file, line: line)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        window.overrideUserInterfaceStyle = style
        window.rootViewController = host
        window.makeKeyAndVisible()
        host.view.layoutIfNeeded()
        try await_(0.5)
        let image = UIGraphicsImageRenderer(size: window.bounds.size).image { _ in
            window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
        }
        let cg = try XCTUnwrap(image.cgImage, file: file, line: line)
        let (w, h) = (cg.width, cg.height)
        var pixels = [UInt8](repeating: 0, count: w * h * 4)
        let space = CGColorSpace(name: CGColorSpace.sRGB)!
        let context = try XCTUnwrap(CGContext(data: &pixels, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4, space: space,
                                              bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue), file: file, line: line)
        context.draw(cg, in: CGRect(x: 0, y: 0, width: w, height: h))
        window.isHidden = true
        return (pixels, w, h)
    }

    /// A form's one empty row with `words` for its footer.
    private func footerContrast<Content: View>(_ footer: Content, style: UIUserInterfaceStyle, file: StaticString = #filePath, line: UInt = #line) throws -> CGFloat {
        try contrast(of: Form {
            Section {
                Color.clear.frame(height: 1)
            } footer: {
                FormFooter { footer }
            }
            .ovenlightRows()
        }
        .ovenlightGroupedBackground(), style: style, scanning: 4, file: file, line: line)
    }

    /// A form's one empty row with `words` for its header.
    private func headerContrast<Content: View>(_ header: Content, style: UIUserInterfaceStyle, file: StaticString = #filePath, line: UInt = #line) throws -> CGFloat {
        try contrast(of: Form {
            Section {
                Color.clear.frame(height: 1)
            } header: {
                FormHeader { header }
            }
            .ovenlightRows()
        }
        .ovenlightGroupedBackground(), style: style, scanning: 4, file: file, line: line)
    }

    /// An empty state on the paper whose title and icon are blank, so its description is all there is.
    private func descriptionContrast<Content: View>(_ description: Content, style: UIUserInterfaceStyle, file: StaticString = #filePath, line: UInt = #line) throws -> CGFloat {
        try contrast(of: ContentUnavailableView {
            Color.clear.frame(width: 1, height: 1)
        } description: {
            FormFooter { description }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color.groupedBackground), style: style, scanning: 1, file: file, line: line)
    }

    private func luminance(at c: (CGFloat, CGFloat, CGFloat)) -> CGFloat { luminance(c.0, c.1, c.2) }

    private func await_(_ seconds: TimeInterval) throws {
        RunLoop.current.run(until: Date(timeIntervalSinceNow: seconds))
    }

    func testFootersAndWarningsReadAtFourPointFiveToOneInLightMode() throws {
        let words = "Anyone with the link can join, so share it only in a chat you trust. It works once, on one phone, for seven days."
        let footer = try footerContrast(Text(words).font(.footnote), style: .light)
        let warning = try footerContrast(Label(words, systemImage: "").labelStyle(.warning).font(.footnote), style: .light)
        XCTAssertGreaterThanOrEqual(footer, 4.5, "a footer")
        XCTAssertGreaterThanOrEqual(warning, 4.5, "a warning")
    }

    /// A disabled Join keeps the system's disabled label, which reads on the gray it turns:
    /// `onEmber` is for the ember fill alone.
    func testADisabledProminentButtonKeepsTheSystemsLabel() throws {
        func button(_ style: some PrimitiveButtonStyle, enabled: Bool, _ mode: UIUserInterfaceStyle) throws -> [UInt8] {
            try render(Button("Join Chores") {}.buttonStyle(style).disabled(!enabled), style: mode).0
        }
        XCTAssertFalse(try button(.ovenlightProminent, enabled: true, .dark) == button(.borderedProminent, enabled: true, .dark),
                       "an enabled one's label is onEmber, brown in dark mode")
        for mode in [UIUserInterfaceStyle.light, .dark] {
            XCTAssertTrue(try button(.ovenlightProminent, enabled: false, mode) == button(.borderedProminent, enabled: false, mode),
                          "a disabled one's is the system's, in \(mode == .dark ? "dark" : "light") mode")
        }
    }

    func testSectionHeadersAndEmptyStateDescriptionsReadAtFourPointFiveToOneInLightMode() throws {
        let words = "People you share apps with appear here, and Ovenlight needs to be connected to your computers to manage sharing."
        let header = try headerContrast(Text(words), style: .light)
        let description = try descriptionContrast(Text(words), style: .light)
        XCTAssertGreaterThanOrEqual(header, 4.5, "a section header")
        XCTAssertGreaterThanOrEqual(description, 4.5, "an empty state's description")
    }

    /// Every section header is a `FormHeader`: a title handed to `Section` takes the system's
    /// color, 3.2:1 on the paper. This reads the app's source.
    func testNoSectionTakesABareTitle() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        let bare = try NSRegularExpression(pattern: #"\bSection\(\s*[^)\s]"#)
        let files = try XCTUnwrap(FileManager.default.enumerator(at: root.appendingPathComponent("Ovenlight"), includingPropertiesForKeys: nil))
        for case let file as URL in files where file.pathExtension == "swift" {
            for line in try String(contentsOf: file, encoding: .utf8).components(separatedBy: .newlines) {
                let code = line.trimmingCharacters(in: .whitespaces)
                guard !code.hasPrefix("//") else { continue }
                XCTAssertFalse(bare.firstMatch(in: code, range: NSRange(code.startIndex..., in: code)) != nil, "\(file.lastPathComponent): \(code)")
            }
        }
    }

    /// No text takes the system's secondary style, about 3.4:1 on the rows in light mode: it
    /// takes `Color.secondaryText`. Only these glyphs do, each file's count of them with why.
    /// This reads the app's source.
    private static let secondaryGlyphs: [String: (count: Int, why: String)] = [
        "AppChrome.swift": (1, "the pill's chevron beside the app's name"),
        "AppHostView.swift": (2, "the symbols over Can’t Open and the node's screen, hidden from VoiceOver under words that say the same"),
        "CopyLabel.swift": (1, "the label's chevron when it opens more, as the pill's, hidden from VoiceOver"),
        "HomeScreenChrome.swift": (1, "the empty slot's plus, hidden from VoiceOver"),
    ]

    func testNoTextTakesTheSystemsSecondaryStyle() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        let secondary = try NSRegularExpression(pattern: #"\.foregroundStyle\(\s*\.secondary\s*\)|AnyShapeStyle\(\s*\.secondary\s*\)"#)
        var found: [String: Int] = [:]
        let files = try XCTUnwrap(FileManager.default.enumerator(at: root.appendingPathComponent("Ovenlight"), includingPropertiesForKeys: nil))
        for case let file as URL in files where file.pathExtension == "swift" {
            for line in try String(contentsOf: file, encoding: .utf8).components(separatedBy: .newlines) {
                let code = line.trimmingCharacters(in: .whitespaces)
                guard !code.hasPrefix("//") else { continue }
                found[file.lastPathComponent, default: 0] += secondary.numberOfMatches(in: code, range: NSRange(code.startIndex..., in: code))
            }
        }
        XCTAssertEqual(found.filter { $0.value > 0 }, Self.secondaryGlyphs.mapValues { $0.count },
                       "the system's secondary style past the glyphs allowed: \(Self.secondaryGlyphs.mapValues { $0.why })")
    }

    /// The share picker's lines under an app's name, and its "Can’t be reached", on the rows.
    func testTheSharePickersRowDetailsReadAtFourPointFiveToOneInLightMode() throws {
        let row = Text("Can’t be reached. Your own computer, shared with Sam.").font(.footnote).foregroundStyle(SharePicker.detail)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            .background(Color.groupedRow)
        XCTAssertGreaterThanOrEqual(try contrast(of: row, style: .light, scanning: 1), 4.5)
    }
}

/// Shared by the tests of the owner's screens.
fileprivate extension XCTestCase {
    /// Owner mode on with no account (`MembershipNode.pretend(status:)` then signs one in),
    /// all put back after the test.
    @MainActor
    func pretendOwner() throws -> MembershipNode {
        let nodes = NodeManager.shared, node = nodes.owner
        try XCTSkipIf(node.isRunning || node.state != .idle, "the owner's node runs")
        try XCTSkipIf(UserDefaults.standard.string(forKey: MembershipNode.ownerSuffixKey) != nil, "this run remembers a tailnet")
        let enabled = nodes.ownerEnabled
        addTeardownBlock { @MainActor in
            nodes.pretend(ownerEnabled: enabled)
            node.pretend(status: nil)
            node.pretend(.stop)
        }
        nodes.pretend(ownerEnabled: true)
        return node
    }

    static let owen = TailnetStatus.decode(Data(#"{"BackendState":"Running","CurrentTailnet":{"Name":"owen@example.com","MagicDNSSuffix":"tailabc123.ts.net"},"Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},"User":{"1":{"LoginName":"owen@example.com","DisplayName":"Owen"}}}"#.utf8))
}

/// What VoiceOver and a finger find on a screen, from its accessibility elements as laid out
/// in a window.
@MainActor
final class TapAndVoiceOverTests: XCTestCase {
    private var windows: [UIWindow] = []

    override func setUp() async throws {
        try await super.setUp()
        await awaitStoreKitRead()
    }

    override func tearDown() async throws {
        await MainActor.run {
            windows.forEach { $0.isHidden = true }
            windows = []
        }
    }

    private func show<Root: View>(_ root: Root) throws -> UIHostingController<Root> {
        let host = UIHostingController(rootView: root)
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        window.rootViewController = host
        window.makeKeyAndVisible()
        windows.append(window)
        host.view.layoutIfNeeded()
        settle()
        return host
    }

    private func settle() { RunLoop.current.run(until: Date(timeIntervalSinceNow: 0.5)) }

    /// The element VoiceOver reads as `label`.
    private func element<Root: View>(_ label: String, in root: Root, file: StaticString = #filePath, line: UInt = #line) throws -> NSObject {
        try XCTUnwrap(find(label, in: root), "no \(label)", file: file, line: line)
    }

    /// The same, or nil when the screen has none.
    private func find<Root: View>(_ label: String, in root: Root) throws -> NSObject? {
        func find(_ element: NSObject) -> NSObject? {
            if element.isAccessibilityElement, element.accessibilityLabel == label { return element }
            let count = element.accessibilityElementCount()
            let children = count == NSNotFound || count == 0 ? element.accessibilityElements ?? []
                : (0..<count).compactMap { element.accessibilityElement(at: $0) }
            for case let child as NSObject in children { if let found = find(child) { return found } }
            for child in (element as? UIView)?.subviews ?? [] { if let found = find(child) { return found } }
            return nil
        }
        return find(try show(root).view)
    }

    private func frame<Root: View>(of label: String, in root: Root, file: StaticString = #filePath, line: UInt = #line) throws -> CGRect {
        try element(label, in: root, file: file, line: line).accessibilityFrame
    }

    /// These screens' titles are headings, as every other screen's are, for VoiceOver's headings rotor.
    func testTitlesAreHeadings() throws {
        let titles: [(String, AnyView)] = [
            ("Can’t Use This Invite", AnyView(JoinFlowView(request: JoinRequest(invite: .failure(.notAnInvite))))),
            (ConnectionCopy.signIn(toOpen: "Book Club"),
             AnyView(NodeActionOverlay(appName: "Book Club", action: .signIn, connect: {}, retry: {}, close: {}))),
            (PilotLightPitch.headline, AnyView(PilotLightPitch())),
            ("What if I don’t subscribe?", AnyView(PilotLightHowItWorks())),
            ("Pilot Light Is On", AnyView(PilotLightOnTitle())),
            ("You’re Subscribed", AnyView(PilotLightOnTitle(on: false))),
        ]
        for (title, screen) in titles {
            XCTAssertTrue(try element(title, in: screen).accessibilityTraits.contains(.header), title)
        }
    }

    /// The approval over an open app leaves the way out to Back to Apps: Use a Different
    /// Account stays on the launcher's card.
    func testTheApprovalOverAnAppOffersNoDifferentAccount() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let overlay = NodeActionOverlay(appName: "Book Club", action: .ownerApproval, connect: {}, retry: {}, close: {})
            .environmentObject(NodeManager.shared).environmentObject(registry)
        XCTAssertNotNil(try find("Back to Apps", in: overlay))
        XCTAssertNil(try find(OwnerApprovalPrompt.differentAccount, in: overlay))
        let card = OwnerApprovalPrompt(approve: {}).environmentObject(NodeManager.shared).environmentObject(registry)
        XCTAssertNotNil(try find(OwnerApprovalPrompt.differentAccount, in: card), "gone from the launcher's card too")
    }

    /// Settings' lock row is one control named for the lock, its choice the value, as the
    /// system's picker read: VoiceOver says both, and Voice Control takes the name alone.
    func testTheLockRowIsNamedWithItsChoiceAsTheValue() throws {
        let lock = LockManager()
        let previous = lock.lockAfterSeconds
        defer { lock.lockAfterSeconds = previous }
        lock.lockAfterSeconds = 300
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let settings = SettingsView()
            .environmentObject(NodeManager.shared)
            .environmentObject(AppRegistry(directory: dir, session: { _ in nil }))
            .environmentObject(Router())
            .environmentObject(lock)
        let row = try element("Require \(lock.biometry.name)", in: settings)
        XCTAssertEqual(row.accessibilityValue, "After 5 Minutes")
    }

    /// Shared with You has a section for each person, in order: their apps, an invite still
    /// joining, and Leave, named for the person whose apps all go with it.
    func testSharedWithYouListsEachPersonsAppsAndTheirLeave() async throws {
        func invite(_ owner: String, _ name: String, _ host: String) -> InviteLink {
            InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: owner, app: name.lowercased(),
                       invite: UUID().uuidString, host: host, name: name, to: "Lee")
        }
        let riley = Membership(invite: invite("Riley", "Book Club", "book-club.tailr1.ts.net"))
        var sam = Membership(invite: invite("Sam", "Recipe Box", "recipe-box.tails2.ts.net"))
        sam.pendingClaims = [PendingClaim(invite: invite("Sam", "Recipe Box", "recipe-box.tails2.ts.net"))]
        let apps = [("Book Club", "book-club.tailr1.ts.net"), ("Budget", "budget.tailr1.ts.net")].map { name, host in
            var app = WebApp(name: name, startURL: URL(string: "https://\(host)/")!)
            (app.membershipID, app.sharedBy) = (riley.id, "Riley")
            return app
        }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try SavedJSON.encode(apps, keeping: []).write(to: dir.appendingPathComponent("apps.json"))
        // The manager holds its registry weakly.
        let guests = GuestManager.shared, launcher = guests.registry, registry = AppRegistry(directory: dir, session: { _ in nil })
        guests.registry = registry
        let nodes = NodeManager.shared
        for membership in [riley, sam] { nodes.memberships.upsert(membership) }
        addTeardownBlock { @MainActor in
            withExtendedLifetime(registry) { guests.registry = launcher }
            for membership in [riley, sam] { await nodes.removeGuest(membership.id) }
        }

        let host = try show(NavigationStack { SharedWithYouView() }.environmentObject(nodes).environmentObject(registry))
        let expected = ["Riley", "Book Club", "Budget", ConnectionCopy.leaveApps("Riley"),
                        "Sam", "Recipe Box, Joining…", ConnectionCopy.leaveApps("Sam")]
        let labels = elements(in: host.view).compactMap(\.accessibilityLabel)
        XCTAssertEqual(labels.filter(expected.contains), expected, "\(labels)")
        XCTAssertEqual(labels.filter { $0.hasPrefix("Leave ") }, [ConnectionCopy.leaveApps("Riley"), ConnectionCopy.leaveApps("Sam")])
    }

    /// What VoiceOver finds in `view`, top to bottom, each element once though the walk
    /// reaches it more than one way.
    private func elements(in view: UIView) -> [NSObject] {
        var found: [NSObject] = []
        var seen = Set<ObjectIdentifier>()
        func walk(_ element: NSObject) {
            guard seen.insert(ObjectIdentifier(element)).inserted else { return }
            if element.isAccessibilityElement, element.accessibilityLabel != nil { found.append(element) }
            let count = element.accessibilityElementCount()
            let children = count == NSNotFound || count == 0 ? element.accessibilityElements ?? []
                : (0..<count).compactMap { element.accessibilityElement(at: $0) }
            for case let child as NSObject in children { walk(child) }
            for child in (element as? UIView)?.subviews ?? [] { walk(child) }
        }
        walk(view)
        return found.sorted { $0.accessibilityFrame.minY < $1.accessibilityFrame.minY }
    }

    private func settings(_ dir: URL) -> some View {
        SettingsView()
            .environmentObject(NodeManager.shared)
            .environmentObject(AppRegistry(directory: dir, session: { _ in nil }))
            .environmentObject(Router())
            .environmentObject(LockManager())
    }

    /// The row's words as VoiceOver says them: its name, then its value.
    private func said(_ element: NSObject) -> String {
        [element.accessibilityLabel, element.accessibilityValue].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: ", ")
    }

    /// A signed-in owner's computers are one row on Settings, saying how the connection is in
    /// a word or two, that opens their page: nothing else of theirs is on Settings itself.
    func testASignedInOwnersComputersAreOneRow() throws {
        let node = try pretendOwner()
        node.pretend(status: Self.owen)
        node.pretend(.backend(state: "Running", authURL: nil))
        node.pretend(.reachable)
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let found = elements(in: try show(settings(dir)).view)
        let labels = found.compactMap(\.accessibilityLabel)
        let row = try XCTUnwrap(found.first { $0.accessibilityLabel?.hasPrefix("Your Computers") == true }, "\(labels)")
        XCTAssertTrue(row.accessibilityTraits.contains(.button), "the row opens the page")
        XCTAssertEqual(said(row), "Your Computers, Connected")
        for gone in ["Reconnect", "Sign Out", "Advanced", "Status", "Tailnet", "Stop Using My Own Computers"] {
            XCTAssertFalse(labels.contains { $0.hasPrefix(gone) }, "\(gone) in \(labels)")
        }
        // Only for an error and a lockout do the longer words wait on the page, where Status says them whole.
        node.pretend(.backend(state: "NeedsMachineAuth", authURL: nil))
        XCTAssertEqual(SettingsView.computersSummary(node), "Needs Approval")
        node.pretend(.error(ConnectionCopy.couldNotStart))
        XCTAssertEqual(SettingsView.computersSummary(node), "Not Connected")
    }

    /// Settings' Pilot Light row says what's wrong before it says On: a payment that didn't go
    /// through, once the computers have been read, in Apple's grace period or in billing retry
    /// with nothing covering, or the phone's notifications turned off while it's on. In billing
    /// retry while another purchase covers, nothing needs fixing, so On, as Android's row says.
    /// Nothing without it, as before.
    func testSettingsPilotLightRowSaysWhatIsWrong() throws {
        typealias Row = (active: Bool, lapse: PilotLightStore.Lapse?, notificationsOff: Bool, value: String?)
        let rows: [Row] = [
            (false, nil, false, nil), (false, nil, true, nil),
            (false, .retry, false, "Payment Problem"), (false, .retry, true, "Payment Problem"),
            (true, nil, false, "On"), (true, .grace, false, "Payment Problem"),
            (true, nil, true, "Notifications Off"), (true, .grace, true, "Payment Problem"),
            (true, .retry, false, "On"), (true, .retry, true, "Notifications Off"),
        ]
        for row in rows {
            XCTAssertEqual(PilotLightCopy.settingsRow(active: row.active, lapse: row.lapse, notificationsOff: row.notificationsOff,
                                                      computerHasIt: true),
                           row.value, "\(row)")
        }

        // On Settings itself, as each changes.
        let store = PilotLightStore.shared, push = PushRegistration.shared
        try XCTSkipIf(store.transaction != nil || store.isLapsing || store.coverage != .none, "this run holds a purchase")
        _ = try pretendOwner()
        let denied = push.denied
        addTeardownBlock { @MainActor in
            store.pretend(purchase: nil, lapsing: false)
            store.pretend(awaitingApproval: false, looking: false)
            store.ownerForgotten()
            push.authorizationRead(denied ? .denied : .authorized)
        }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let host = try show(settings(dir))
        func row(_ name: String) throws -> String {
            settle()
            let found = elements(in: host.view)
            let row = try XCTUnwrap(found.first { $0.accessibilityLabel?.hasPrefix("Pilot Light") == true }, "\(found.compactMap(\.accessibilityLabel))")
            let shot = XCTAttachment(image: UIGraphicsImageRenderer(bounds: host.view.bounds).image { _ in
                host.view.drawHierarchy(in: host.view.bounds, afterScreenUpdates: true)
            })
            shot.name = "settings-pilot-light-\(name)"
            shot.lifetime = .keepAlways
            add(shot)
            return said(row)
        }
        push.authorizationRead(.authorized)
        XCTAssertEqual(try row("none"), "Pilot Light")
        store.pretend(purchase: nil, lapsing: true)
        store.pretend(awaitingApproval: false, looking: true)
        XCTAssertEqual(try row("payment-problem-looking"), "Pilot Light", "a computer being read may cover")
        store.pretend(awaitingApproval: false, looking: false)
        XCTAssertEqual(try row("payment-problem"), "Pilot Light, Payment Problem")
        // Another purchase covering, as a computer answers.
        let on = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": true, "apps": []]))
        store.took(["mac.tail1.ts.net": .status(on)], proof: "play:token", asked: store.alertAnswers)
        XCTAssertEqual(try row("retry-covered"), "Pilot Light, On", "in billing retry, another purchase covering")
        store.ownerForgotten()
        store.pretend(purchase: "apple:test", lapsing: true)
        XCTAssertEqual(try row("payment-problem-covered"), "Pilot Light, Payment Problem", "in Apple's grace period")
        store.pretend(purchase: "apple:test", lapsing: false)
        push.authorizationRead(.denied)
        XCTAssertEqual(try row("notifications-off"), "Pilot Light, Notifications Off")
    }

    /// Settings' Pilot Light row says Subscribed while this iPhone's purchase covers and no
    /// computer has Pilot Light, as the page's title one tap away does, and On once one has it.
    /// What's wrong still comes first.
    func testTheSettingsRowSaysSubscribedUntilAComputerHasThePurchase() throws {
        typealias Row = (active: Bool, lapse: PilotLightStore.Lapse?, notificationsOff: Bool, computerHasIt: Bool, value: String?)
        let rows: [Row] = [
            (true, nil, false, false, "Subscribed"), (true, nil, false, true, "On"),
            (true, nil, true, false, "Notifications Off"), (false, .retry, false, false, "Payment Problem"),
        ]
        for row in rows {
            XCTAssertEqual(PilotLightCopy.settingsRow(active: row.active, lapse: row.lapse, notificationsOff: row.notificationsOff,
                                                      computerHasIt: row.computerHasIt), row.value, "\(row)")
        }

        // On Settings itself, as a computer takes the purchase.
        let store = PilotLightStore.shared, push = PushRegistration.shared
        try XCTSkipIf(store.transaction != nil || store.isLapsing || store.coverage != .none, "this run holds a purchase")
        _ = try pretendOwner()
        let denied = push.denied
        addTeardownBlock { @MainActor in
            store.pretend(purchase: nil, lapsing: false)
            store.ownerForgotten()
            push.authorizationRead(denied ? .denied : .authorized)
        }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let host = try show(settings(dir))
        func row() throws -> String {
            settle()
            let found = elements(in: host.view)
            return said(try XCTUnwrap(found.first { $0.accessibilityLabel?.hasPrefix("Pilot Light") == true }, "\(found.compactMap(\.accessibilityLabel))"))
        }
        push.authorizationRead(.authorized)
        store.pretend(purchase: "apple:test", lapsing: false)
        XCTAssertEqual(try row(), "Pilot Light, Subscribed")
        let on = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": true, "apps": []]))
        store.took(["mac.tail1.ts.net": .status(on)], proof: "apple:test", asked: store.alertAnswers)
        XCTAssertEqual(try row(), "Pilot Light, On")
    }

    /// Signed out, Settings keeps Pilot Light while Apple still tries to charge (billing retry,
    /// which StoreKit lists with no purchase), saying Payment Problem, so the page that fixes it
    /// is a tap away. With no purchase and no payment failing, the row goes.
    func testASignedOutOwnerKeepsPilotLightWhileItsPaymentFails() throws {
        let store = PilotLightStore.shared, push = PushRegistration.shared, nodes = NodeManager.shared
        try XCTSkipIf(store.transaction != nil || store.isLapsing || store.coverage != .none, "this run holds a purchase")
        let enabled = nodes.ownerEnabled, denied = push.denied
        addTeardownBlock { @MainActor in
            store.pretend(purchase: nil, lapsing: false)
            store.pretend(awaitingApproval: false, looking: false)
            nodes.pretend(ownerEnabled: enabled)
            push.authorizationRead(denied ? .denied : .authorized)
        }
        nodes.pretend(ownerEnabled: false)
        push.authorizationRead(.authorized)
        store.pretend(purchase: nil, lapsing: true)
        store.pretend(awaitingApproval: false, looking: false)
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        // Each state on a Settings of its own: a row the list removed can linger in its views.
        func row() throws -> NSObject? {
            elements(in: try show(settings(dir)).view).first { $0.accessibilityLabel?.hasPrefix("Pilot Light") == true }
        }
        XCTAssertEqual(try said(XCTUnwrap(row(), "signed out, its payment failing")), "Pilot Light, Payment Problem")
        store.pretend(purchase: nil, lapsing: false)
        XCTAssertNil(try row(), "signed out, nothing to manage")
    }

    /// The Your Computers page, top to bottom: the connection's details, Approve while the
    /// iPhone waits for it, Reconnect with what it's for, and Sign Out last. Signed out, it
    /// goes back by itself.
    func testTheComputersPageHoldsItsDetailsReconnectAndSignOut() throws {
        let nodes = NodeManager.shared, node = try pretendOwner()
        node.pretend(status: Self.owen)
        node.pretend(.backend(state: "Running", authURL: nil))
        node.pretend(.reachable)
        let footer = "Restarts this \(ConnectionCopy.device)’s connection to your computers. Try it if an app won’t open and its computer is awake and online."
        func labels(_ host: UIViewController) -> [String] { elements(in: host.view).compactMap(\.accessibilityLabel) }
        func assertOrder(_ labels: [String], _ expected: [String], line: UInt = #line) {
            let at = expected.map { name in labels.firstIndex { $0.hasPrefix(name) } }
            XCTAssertFalse(at.contains(nil), "\(expected) in \(labels)", line: line)
            XCTAssertEqual(at.compactMap { $0 }, at.compactMap { $0 }.sorted(), "\(labels)", line: line)
        }
        let ready = labels(try show(OpenedComputersPage().environmentObject(nodes).environmentObject(Router())))
        assertOrder(ready, ["Status", "Tailscale Account", "Tailnet", "This \(ConnectionCopy.device)", "Reconnect", footer, "Sign Out"])
        XCTAssertFalse(ready.contains(ConnectionCopy.approveDevice), "\(ready)")

        node.pretend(.backend(state: "NeedsMachineAuth", authURL: nil))
        let awaiting = try show(OpenedComputersPage().environmentObject(nodes).environmentObject(Router()))
        assertOrder(labels(awaiting), ["Status", "This \(ConnectionCopy.device)", ConnectionCopy.approveDevice, "Sign Out"])
        XCTAssertFalse(labels(awaiting).contains("Reconnect"), "nothing to restart while it waits")

        nodes.pretend(ownerEnabled: false)
        // The way back takes a moment.
        for _ in 0..<10 where labels(awaiting).contains("Sign Out") { settle() }
        XCTAssertFalse(labels(awaiting).contains { $0 == "Sign Out" || $0.hasPrefix("Status") }, "\(labels(awaiting))")
    }

    /// Sign Out asks in an alert, in the middle of the screen with Cancel beside it, not in an
    /// action sheet's bubble. Every way to remove the owner's apps asks through the same modifier.
    /// In Apple's grace period, still covered, it says the last payment failed.
    func testSigningOutAsksInAnAlert() throws {
        let node = try pretendOwner()
        node.pretend(status: Self.owen)
        node.pretend(.backend(state: "Running", authURL: nil))
        func ask() throws -> UIAlertController {
            let host = try show(OpenedComputersPage().environmentObject(NodeManager.shared).environmentObject(Router()))
            let signOut = try XCTUnwrap(elements(in: host.view).first { $0.accessibilityLabel == "Sign Out" }, "no Sign Out")
            XCTAssertTrue(signOut.accessibilityActivate())
            func asking() -> UIAlertController? {
                var top: UIViewController = host
                while let next = top.presentedViewController { top = next }
                return top as? UIAlertController
            }
            for _ in 0..<20 where asking() == nil { settle() }
            let ask = try XCTUnwrap(asking(), "Sign Out asked nothing")
            addTeardownBlock { @MainActor in ask.presentingViewController?.dismiss(animated: false) }
            return ask
        }
        let store = PilotLightStore.shared
        let asked = try ask()
        let words = OwnerRemoval.words(signedIn: true, transaction: store.transaction, willAutoRenew: store.willAutoRenew, lapsing: store.isLapsing)
        XCTAssertEqual(asked.preferredStyle, .alert)
        XCTAssertEqual(asked.title, words.title)
        XCTAssertEqual(asked.message, words.message)
        XCTAssertEqual(Set(asked.actions.map { "\($0.title ?? ""), \($0.style == .cancel ? "cancel" : $0.style == .destructive ? "destructive" : "default")" }),
                       ["Cancel, cancel", "Sign Out, destructive"])
        asked.presentingViewController?.dismiss(animated: false)

        try XCTSkipIf(store.transaction != nil || store.isLapsing, "this run holds a purchase")
        addTeardownBlock { @MainActor in store.pretend(purchase: nil, lapsing: false) }
        store.pretend(purchase: "apple:test", lapsing: true)
        let removes = OwnerRemoval.words(signedIn: true, transaction: nil, willAutoRenew: true, lapsing: false).message
        XCTAssertEqual(try ask().message, removes + " Your last Pilot Light payment didn\u{2019}t go through. The App Store keeps trying, and your subscription renews if a try goes through. Pilot Light stays in Settings, so you can fix the payment or cancel there.")
    }

    /// An ask writes its binding at once, unless one of these alerts went just now: then it
    /// writes once `OwnerRemoval.reaskGap` has passed.
    func testAnAskRightAfterAnAlertWentWaits() async throws {
        let closed = OwnerRemoval.closed
        addTeardownBlock { @MainActor in OwnerRemoval.closed = closed }
        final class Asked { var value = false }
        let asked = Asked()
        let binding = Binding(get: { asked.value }, set: { asked.value = $0 })
        OwnerRemoval.closed = nil
        OwnerRemoval.ask(binding)
        XCTAssertTrue(asked.value, "with no alert gone just now, the ask writes in the same turn")
        asked.value = false
        // Sign Out's alert, closed by Cancel the way a tap on it closes it.
        let node = try pretendOwner()
        node.pretend(status: Self.owen)
        node.pretend(.backend(state: "Running", authURL: nil))
        let host = try show(OpenedComputersPage().environmentObject(NodeManager.shared).environmentObject(Router()))
        addTeardownBlock { @MainActor in host.presentedViewController?.dismiss(animated: false) }
        func asking() -> UIAlertController? {
            var top: UIViewController = host
            while let next = top.presentedViewController { top = next }
            return top as? UIAlertController
        }
        func until(seconds: Double, _ done: () -> Bool) async -> Bool {
            let end = Date().addingTimeInterval(seconds)
            while !done(), Date() < end { try? await Task.sleep(for: .milliseconds(20)) }
            return done()
        }
        let signOut = try XCTUnwrap(elements(in: host.view).first { $0.accessibilityLabel == "Sign Out" }, "no Sign Out")
        XCTAssertTrue(signOut.accessibilityActivate())
        guard await until(seconds: 5, { asking() != nil }), let alert = asking() else { return XCTFail("Sign Out asked nothing") }
        let dismiss = NSSelectorFromString("_dismissWithAction:")
        guard alert.responds(to: dismiss), let cancel = alert.actions.first(where: { $0.style == .cancel }) else {
            return XCTFail("UIKit's alert has no _dismissWithAction: or no Cancel, so this test can't close it as a tap on Cancel does")
        }
        alert.perform(dismiss, with: cancel)
        guard await until(seconds: 5, { asking() == nil }) else { return XCTFail("Cancel didn't close the alert") }
        OwnerRemoval.ask(binding)
        XCTAssertFalse(asked.value, "right after an alert went, the ask waits")
        let end = Date().addingTimeInterval(2)
        while !asked.value, Date() < end { try await Task.sleep(for: .milliseconds(20)) }
        XCTAssertTrue(asked.value, "and writes once the wait is out")
    }

    /// An ask waiting out `OwnerRemoval.reaskGap` shows nothing once its screen has gone: not
    /// when the sheet it was asked in closes, and not when a sheet opens over the screen it was
    /// asked on, which then asks again once it's back in front.
    func testAWaitingAskLandsOnlyOnTheScreenItWasAskedOn() async throws {
        let closed = OwnerRemoval.closed
        addTeardownBlock { @MainActor in OwnerRemoval.closed = closed }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        await registry.mergeDiscovered([DiscoveredApp(host: "recipe-box.tailabc123.ts.net",
                                                      manifest: OvenlightManifest(name: "Recipe Box", version: 1))])
        let screen = AskingScreen()
        let host = try show(ScreenWithASheet(screen: screen, registry: registry))
        addTeardownBlock { @MainActor in host.presentedViewController?.dismiss(animated: false) }
        func asking() -> UIAlertController? {
            var top: UIViewController = host
            while let next = top.presentedViewController { top = next }
            return top as? UIAlertController
        }
        func until(seconds: Double, _ done: () -> Bool) async -> Bool {
            let end = Date().addingTimeInterval(seconds)
            while !done(), Date() < end { try? await Task.sleep(for: .milliseconds(20)) }
            return done()
        }
        let gap = OwnerRemoval.reaskGap.components, pastTheWait = Double(gap.seconds) + Double(gap.attoseconds) / 1e18 + 1

        // Asked in the Set Up sheet's Use a Different Account, which closes in the wait.
        screen.sheet = true
        guard await until(seconds: 5, { host.presentedViewController?.isBeingPresented == false }),
              let sheet = host.presentedViewController else { return XCTFail("no sheet") }
        let button = try XCTUnwrap(elements(in: sheet.view).first { $0.accessibilityLabel == OwnerApprovalPrompt.differentAccount },
                                   "no \(OwnerApprovalPrompt.differentAccount) in the sheet")
        OwnerRemoval.closed = .now
        XCTAssertTrue(button.accessibilityActivate())
        screen.sheet = false
        _ = await until(seconds: pastTheWait) { asking() != nil }
        XCTAssertNil(host.presentedViewController, "the ask landed over the screen beneath the sheet it was asked in")

        // Asked on the screen, with a sheet opening over it in the wait.
        OwnerRemoval.closed = .now
        OwnerRemoval.ask(Binding(get: { screen.asking }, set: { screen.asking = $0 }))
        screen.sheet = true
        _ = await until(seconds: pastTheWait) { asking() != nil }
        XCTAssertNil(asking(), "the ask landed over the sheet that opened over its screen")
        screen.sheet = false
        guard await until(seconds: 5, { host.presentedViewController == nil }) else { return XCTFail("the sheet didn't close") }
        OwnerRemoval.closed = nil
        OwnerRemoval.ask(Binding(get: { screen.asking }, set: { screen.asking = $0 }))
        let shown = await until(seconds: 3) { asking() != nil }
        XCTAssertTrue(shown, "back in front, the screen's ask showed nothing")
    }

    private final class AskingScreen: ObservableObject {
        @Published var asking = false
        @Published var sheet = false
    }

    /// A screen that asks, under a sheet holding Use a Different Account, as the Set Up sheet does.
    private struct ScreenWithASheet: View {
        @ObservedObject var screen: AskingScreen
        let registry: AppRegistry
        var body: some View {
            Color.clear
                .ownerRemovalConfirmation($screen.asking, signedIn: true) {}
                .sheet(isPresented: $screen.sheet) {
                    DifferentAccountButton().environmentObject(NodeManager.shared).environmentObject(registry)
                }
        }
    }

    #if OVENLIGHT_REASK_SCENE
    /// A scene kept out of the suite: Use a Different Account on the approval card asks again the
    /// moment Cancel has closed its alert, twenty times in a row. Cancel closes it the way a tap on
    /// it does, through UIKit's `_dismissWithAction:`, since the alert's buttons take no
    /// accessibility activation. Counted on simulators with `OwnerRemoval.reaskGap`, in runs of
    /// ten: 1 re-ask stuck in 597 on iOS 27.0, against about 1 in 4 without the gap, and 1 in 386
    /// on iOS 26.5, against about 1 in 6. Run it from the repo root with:
    ///
    ///     xcodebuild test -project Ovenlight.xcodeproj -scheme Ovenlight -destination 'platform=iOS Simulator,name=iPhone 17,OS=26.5' -only-testing:OvenlightTests/TapAndVoiceOverTests/testUseADifferentAccountAsksAgainRightAfterCancel -test-iterations 10 'OTHER_SWIFT_FLAGS=$(inherited) -D OVENLIGHT_REASK_SCENE'
    func testUseADifferentAccountAsksAgainRightAfterCancel() async throws {
        let node = try pretendOwner()
        node.pretend(.backend(state: "NeedsMachineAuth", authURL: nil))
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        await registry.mergeDiscovered([DiscoveredApp(host: "recipe-box.tailabc123.ts.net",
                                                      manifest: OvenlightManifest(name: "Recipe Box", version: 1))])
        XCTAssertTrue(OwnerApprovalPrompt.asksFirst(registry.apps), "no apps found on the computers, so nothing to ask")
        let host = try show(OwnerApprovalPrompt(approve: {}).environmentObject(NodeManager.shared).environmentObject(registry))
        func asking() -> UIAlertController? {
            var top: UIViewController = host
            while let next = top.presentedViewController { top = next }
            return top as? UIAlertController
        }
        func still() -> Bool {
            var at: UIViewController? = host
            while let controller = at {
                if controller.isBeingPresented || controller.isBeingDismissed || controller.transitionCoordinator != nil { return false }
                at = controller.presentedViewController
            }
            return true
        }
        func until(seconds: Double, _ done: () -> Bool) async -> Bool {
            let end = Date().addingTimeInterval(seconds)
            while !done(), Date() < end { try? await Task.sleep(for: .milliseconds(20)) }
            return done()
        }
        func ask() throws {
            let button = try XCTUnwrap(elements(in: host.view).first { $0.accessibilityLabel == OwnerApprovalPrompt.differentAccount },
                                       "no \(OwnerApprovalPrompt.differentAccount) on the card")
            XCTAssertTrue(button.accessibilityActivate())
        }
        let dismiss = NSSelectorFromString("_dismissWithAction:")
        func cancel(_ alert: UIAlertController) async throws {
            guard alert.responds(to: dismiss), let cancel = alert.actions.first(where: { $0.style == .cancel }) else {
                XCTFail("UIKit's alert has no _dismissWithAction: or no Cancel, so this test can't close it as a tap on Cancel does")
                throw CancellationError()
            }
            alert.perform(dismiss, with: cancel)
            guard await until(seconds: 10, { asking() == nil && still() }) else {
                XCTFail("Cancel didn't close the alert")
                throw CancellationError()
            }
        }
        addTeardownBlock { @MainActor in host.presentedViewController?.dismiss(animated: false) }
        try ask()
        guard await until(seconds: 10, { asking() != nil && still() }), var shown = asking() else {
            return XCTFail("Use a Different Account asked nothing")
        }
        for trial in 1...20 {
            try await cancel(shown)
            try ask()
            guard await until(seconds: 3, { asking() != nil }), let again = asking() else {
                return XCTFail("trial \(trial): asked again right after Cancel, and no alert showed")
            }
            _ = await until(seconds: 10, still)
            shown = again
        }
        try await cancel(shown)
    }
    #endif

    /// The page as Settings' row opens it, over a stand-in for Settings.
    private struct OpenedComputersPage: View {
        @State private var opened = true
        var body: some View {
            NavigationStack {
                Text("Settings").navigationDestination(isPresented: $opened) { YourComputersView(signOut: {}) }
            }
        }
    }

    /// Before an account is signed in there's no page: Settings shows the computers' state, or
    /// the way to sign in, with Reconnect while off and Stop Using My Own Computers.
    func testBeforeAnAccountTheComputersStayOnSettings() throws {
        let node = try pretendOwner()
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let off = elements(in: try show(settings(dir)).view)
        let labels = off.compactMap(\.accessibilityLabel)
        let row = try XCTUnwrap(off.first { $0.accessibilityLabel?.hasPrefix("Your Computers") == true }, "\(labels)")
        XCTAssertFalse(row.accessibilityTraits.contains(.button), "the row opens nothing")
        XCTAssertEqual(said(row), "Your Computers, Off")
        XCTAssertTrue(labels.contains("Reconnect"), "\(labels)")
        XCTAssertTrue(labels.contains("Stop Using My Own Computers"), "\(labels)")
        XCTAssertFalse(labels.contains("Sign Out"), "\(labels)")

        node.pretend(.backend(state: "NeedsLogin", authURL: URL(string: "https://login.tailscale.com/a/test")))
        let signIn = elements(in: try show(settings(dir)).view).compactMap(\.accessibilityLabel)
        XCTAssertTrue(signIn.contains("Sign In to Your Computers"), "\(signIn)")
        XCTAssertTrue(signIn.contains("Stop Using My Own Computers"), "\(signIn)")
        XCTAssertFalse(signIn.contains { $0.hasPrefix("Your Computers") || $0 == "Sign Out" }, "\(signIn)")
    }

    /// Settings' rows meet with no pixel between them under a section's header, which shows
    /// the paper through as a hairline (`WholePoints`). The Pro's width puts Support's header a
    /// fraction of a point tall where it opened that gap.
    func testSettingsRowsMeetUnderTheirHeaders() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let host = try show(SettingsView()
            .environmentObject(NodeManager.shared)
            .environmentObject(AppRegistry(directory: dir, session: { _ in nil }))
            .environmentObject(Router())
            .environmentObject(LockManager()))
        host.view.window?.frame = CGRect(x: 0, y: 0, width: 402, height: 874)
        host.view.layoutIfNeeded()
        settle()
        var rows: [CGRect] = []
        func walk(_ view: UIView) {
            if view is UICollectionViewCell { rows.append(view.convert(view.bounds, to: nil)) }
            view.subviews.forEach(walk)
        }
        walk(host.view)
        rows.sort { $0.minY < $1.minY }
        XCTAssertGreaterThan(rows.count, 4)
        for (above, below) in zip(rows, rows.dropFirst()) {
            let gap = below.minY - above.maxY
            XCTAssertFalse(gap > 0.01 && gap < 1, "a \(gap) point gap under the row at \(above.minY)")
        }
    }

    /// The top bar's failure is said as it shows, and not while something covers the launcher.
    func testAFailedPillIsSaidWhileTheLauncherShows() throws {
        var said: [String] = []
        let post = Announcer.post
        Announcer.post = { said.append(String($0.characters)) }
        defer { Announcer.post = post }
        let host = try show(TailnetStatusPill(state: .connecting, retry: {}))
        host.rootView = TailnetStatusPill(state: .failed("Can’t connect."), retry: {})
        settle()
        XCTAssertEqual(said, ["Can’t connect."])

        said = []
        host.rootView = TailnetStatusPill(state: .connecting, shown: false, retry: {})
        settle()
        host.rootView = TailnetStatusPill(state: .failed("Can’t connect."), shown: false, retry: {})
        settle()
        XCTAssertEqual(said, [])
    }

    /// VoiceOver reads each Pilot Light pitch row's title first, not its symbol's name.
    func testThePitchRowsReadTitleFirst() throws {
        let found = elements(in: try show(PilotLightPitch()).view).compactMap(\.accessibilityLabel)
        for row in PilotLightPitch.rows {
            let label = try XCTUnwrap(found.first { $0.contains(row.detail) }, "\(found)")
            XCTAssertTrue(label.hasPrefix(row.title), label)
        }
    }

    /// The Pilot Light page's title is said as it changes, from subscribed to on, and not as the
    /// page opens.
    func testThePilotLightTitleIsSaidAsItChanges() throws {
        var said: [String] = []
        let post = Announcer.post
        Announcer.post = { said.append(String($0.characters)) }
        defer { Announcer.post = post }
        let host = try show(PilotLightOnTitle(on: false))
        settle()
        XCTAssertEqual(said, [], "said as the page opens")
        host.rootView = PilotLightOnTitle(on: true)
        settle()
        XCTAssertEqual(said, [PilotLightCopy.isOn])
    }

    /// The top bar's failure and the invites banner's go unsaid under Settings, People & Sharing,
    /// an app's People, Share and a Join screen, as under an open app. Once the launcher shows,
    /// their later changes are said, but not a failure that began under the screen.
    func testTheLauncherIsQuietUnderAScreen() {
        XCTAssertTrue(LauncherView.statusSaid(locked: false, openApp: nil, sheet: nil))
        XCTAssertFalse(LauncherView.statusSaid(locked: true, openApp: nil, sheet: nil))
        XCTAssertFalse(LauncherView.statusSaid(locked: false, openApp: WebApp(name: "Notes", startURL: URL(string: "https://notes.tailabc123.ts.net/")!), sheet: nil))
        let screens: [RootSheet] = [.settings, .sharing, .people(machineID: "m1", slug: "notes"), .share, .join(JoinRequest())]
        for screen in screens {
            XCTAssertFalse(LauncherView.statusSaid(locked: false, openApp: nil, sheet: screen), "said under \(screen.id)")
        }
    }

    /// The invite scanner's Cancel, its only way out, takes a tap 44 points tall, not only one
    /// on its word.
    func testTheScannersCancelTakesAWholeTap() throws {
        let cancel = try frame(of: "Cancel", in: InviteScannerView(found: { _ in }, cancel: {}))
        XCTAssertGreaterThanOrEqual(cancel.height, 44)
    }

    /// A ready node Tailnet Lock keeps out isn't shown as connected: the pill says so, and the
    /// empty grid says how to let this iPhone in rather than pointing at the computers.
    func testALockedOutOwnerIsToldOnTheLauncher() throws {
        let locked = try frame(of: "Locked Out by Tailnet Lock", in: TailnetStatusPill(state: .ready, lockedOut: true) {})
        XCTAssertGreaterThan(locked.height, 0)
        XCTAssertEqual(UIHostingController(rootView: TailnetStatusPill(state: .ready) {}).sizeThatFits(in: CGSize(width: 400, height: 1000)), .zero, "connected: nothing")
        XCTAssertEqual(ConnectionCopy.lockedOutDetail,
                       "Your Tailscale network uses Tailnet Lock, so this \(ConnectionCopy.device) can’t reach your apps until you sign it. Find it marked Locked out on the Machines page and sign it from one of your signing devices, then try again.")
        var retried = 0
        let banner = TailnetBanner(card: .lockedOut, signedInBefore: true, connect: { _ in }, approve: {}, retry: { retried += 1 })
        let card = try frame(of: ConnectionCopy.lockedOutDetail, in: banner)
        XCTAssertGreaterThan(card.height, 0, "the empty launcher's card says it")
        XCTAssertTrue(try element(ConnectionCopy.lockedOut, in: banner).accessibilityTraits.contains(.header),
                      "under a heading, as every other card is")
        // Its words end "then try again", and the card has the button for it.
        let tryAgain = try element(TailnetBanner.couldNotConnect.button, in: banner)
        XCTAssertTrue(tryAgain.accessibilityActivate())
        XCTAssertEqual(retried, 1)
    }

    /// The Connect card with no sign-in page yet shows its tap taken, as the welcome does: the
    /// starting words beside a spinner, the slow line under them, and Try Again with why once
    /// it gives up. With a page, Connect opens it at once, so it stays a plain button.
    func testTheConnectCardShowsASignInInProgress() throws {
        func said(_ url: URL?, _ signIn: SignInShown) throws -> [String] {
            let card = TailnetBanner(card: .connect(url), signedInBefore: false, connect: { _ in }, approve: {}, signIn: signIn)
            return elements(in: try show(card).view).compactMap(\.accessibilityLabel)
        }
        let connect = TailnetBanner.signIn(before: false).button
        XCTAssertTrue(try said(nil, .idle).contains(connect))
        let starting = try said(nil, .starting)
        XCTAssertTrue(starting.contains { $0.contains(SignInCopy.starting) }, "\(starting)")
        XCTAssertFalse(starting.contains(connect), "\(starting)")
        let slow = try said(nil, .slow)
        XCTAssertTrue(slow.contains { $0.contains(SignInCopy.slow) }, "\(slow)")
        let failed = try said(nil, .failed)
        XCTAssertTrue(failed.contains(SignInCopy.tryAgain), "\(failed)")
        XCTAssertTrue(failed.contains { $0.contains(SignInCopy.failed) }, "\(failed)")
        let page = try said(URL(string: "https://login.tailscale.com/a/test"), .starting)
        XCTAssertTrue(page.contains(connect), "\(page)")
        XCTAssertFalse(page.contains { $0.contains(SignInCopy.starting) }, "\(page)")
    }

    /// While a removal runs on a person's page, their rows offer nothing more, as the app's
    /// page does: no second removal or move can start beside the first. A touch and hold is
    /// what a hosted list shows; the swipe actions sit behind the same check.
    func testAPersonsRowsWaitWhileARemovalRuns() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let apps = ["Book Club", "Budget"].map { WebApp(name: $0, startURL: URL(string: "https://\($0.lowercased().replacingOccurrences(of: " ", with: "-")).tailabc123.ts.net/")!, discovered: true) }
        let sharing = OwnerSharing.shared
        sharing.useFixture(SharingFixture.machines(for: apps))
        defer { sharing.forget() }
        let machine = try XCTUnwrap(sharing.machines.first)
        // The rows that open a menu on a touch and hold.
        func menus(working: Bool) throws -> Int {
            let page = SharingPersonView(machineID: machine.id, personID: "p1", working: working)
                .environmentObject(AppRegistry(directory: dir, session: { _ in nil }))
            let host = try show(NavigationStack { page })
            settle()
            func list(in view: UIView) -> UICollectionView? {
                view as? UICollectionView ?? view.subviews.lazy.compactMap { list(in: $0) }.first
            }
            let rows = try XCTUnwrap(list(in: host.view)), delegate = try XCTUnwrap(rows.delegate)
            return (0..<rows.numberOfSections).flatMap { section in
                (0..<rows.numberOfItems(inSection: section)).map { IndexPath(item: $0, section: section) }
            }.filter { delegate.collectionView?(rows, contextMenuConfigurationForItemsAt: [$0], point: .zero) != nil }.count
        }
        XCTAssertGreaterThan(try menus(working: false), 0, "Remove from Book Club")
        XCTAssertEqual(try menus(working: true), 0)
    }

    /// With no network the pill says the phone is offline, though the node still reads ready, a
    /// guest's launcher passes it idle, or a failure's Try Again couldn't help.
    func testThePillSaysOfflineWhateverTheNodeLastSaid() throws {
        for state: NodeState in [.ready, .idle, .connecting, .failed("Can’t connect.")] {
            let pill = try frame(of: ConnectionCopy.offlineStatus, in: TailnetStatusPill(state: state, offline: true) {})
            XCTAssertGreaterThan(pill.height, 0, "\(state)")
        }
        XCTAssertNil(TailnetStatusPill.failure(.failed("Can’t connect."), offline: true), "a failure said under Offline")
        XCTAssertEqual(TailnetStatusPill.failure(.failed("Can’t connect."), offline: false), "Can’t connect.")
    }

    /// The failed pill's Try Again takes a tap 44 points tall, though the pill draws smaller.
    func testTheFailedPillsTryAgainTakesAWholeTap() throws {
        let retry = try frame(of: "Can’t connect. Try Again", in: TailnetStatusPill(state: .failed("Can’t connect."), retry: {}))
        XCTAssertGreaterThanOrEqual(retry.height, 44)
    }

    /// Why a typed name waits is said to VoiceOver as it shows, as the errors beside it are.
    func testANameProblemIsSaidAsItShows() throws {
        var said: [String] = []
        let post = Announcer.post
        Announcer.post = { said.append(String($0.characters)) }
        defer { Announcer.post = post }
        let host = try show(NameProblemLabel(name: "Sam"))
        host.rootView = NameProblemLabel(name: " -Sam")
        settle()
        XCTAssertEqual(said, [ConnectionCopy.nameStartsWithDash])
    }

    /// A change under way is said as it starts and named on its spinner, since the control
    /// that had VoiceOver's focus went with it.
    func testAChangeUnderWayIsSaidAndNamed() throws {
        var said: [String] = []
        let post = Announcer.post
        Announcer.post = { said.append(String($0.characters)) }
        defer { Announcer.post = post }
        XCTAssertNoThrow(try frame(of: "Removing", in: WorkingIndicator("Removing")))
        XCTAssertEqual(said, ["Removing"])

        // In a row, which isn't built while scrolled off, the page says it instead.
        said = []
        XCTAssertNoThrow(try frame(of: "Removing", in: WorkingIndicator("Removing", announces: false)))
        XCTAssertEqual(said, [])
    }
}

@MainActor
final class PrivacyCoverTests: XCTestCase {
    /// A passkey's sheet over Tailscale's sign-in page puts the cover up on UIKit's notice. When
    /// the sheet goes with no phase change SwiftUI reports, UIKit's notice that Ovenlight is
    /// active again takes it down, so the launcher isn't left under the wordmark alone.
    func testTheCoverComesDownWhenOvenlightIsActiveAgain() async throws {
        for _ in 0..<300 where OverlayPresenter.installed == nil { try await Task.sleep(for: .milliseconds(100)) }
        let overlay = try XCTUnwrap(OverlayPresenter.installed, "no lock window")
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first { $0 is UIWindowScene })
        overlay.update(isLocked: false, isActive: true)
        defer { overlay.update(isLocked: false, isActive: true) }
        NotificationCenter.default.post(name: UIScene.willDeactivateNotification, object: scene)
        XCTAssertFalse(overlay.isActive, "the cover goes up")
        NotificationCenter.default.post(name: UIScene.didActivateNotification, object: scene)
        XCTAssertTrue(overlay.isActive, "the cover stayed up with Ovenlight active")
        XCTAssertTrue(OverlayPresenter.showsPages)
    }
}

/// On a small phone at the default text size, each screen's one thing to do shows without a
/// scroll: hosted in a window that size, with its safe insets, and read from what VoiceOver finds.
@MainActor
final class FitTests: XCTestCase {
    private var windows: [UIWindow] = []

    override func setUp() async throws {
        try await super.setUp()
        await awaitStoreKitRead()
    }

    override func tearDown() async throws {
        await MainActor.run {
            windows.forEach { $0.isHidden = true }
            windows = []
        }
    }

    /// The fit's insets (`show`).
    private static let statusBar: CGFloat = 47, slack: CGFloat = 62
    private static let insets = UIEdgeInsets(top: statusBar + slack, left: 0, bottom: 34, right: 0)

    /// `root` in a window `size` big, its insets exactly `insets` whatever the test phone's own
    /// are: 34 below for the home indicator, and above, 47 for a small phone's status bar and 62
    /// more. The 62 is deliberate slack: these screens open as sheets, which have less room than
    /// a full screen, and they were fitted against it.
    private func show<Root: View>(_ root: Root, size: CGSize) throws -> UIWindow {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        let host = UIHostingController(rootView: root)
        window.rootViewController = host
        window.frame = CGRect(origin: .zero, size: size)
        window.makeKeyAndVisible()
        windows.append(window)
        window.layoutIfNeeded()
        // The window takes the test phone's insets wherever it sits: the host makes up the rest.
        let insets = Self.insets, screen = host.view.safeAreaInsets
        host.additionalSafeAreaInsets = UIEdgeInsets(top: insets.top - screen.top, left: insets.left - screen.left,
                                                     bottom: insets.bottom - screen.bottom, right: insets.right - screen.right)
        host.view.layoutIfNeeded()
        XCTAssertEqual(host.view.safeAreaInsets, insets, "the screen's insets are the fit's")
        return window
    }

    /// What VoiceOver finds in `window`: each element's words and where it is on the screen.
    private func elements(in window: UIWindow) -> [(label: String, frame: CGRect, element: NSObject)] {
        var found: [(label: String, frame: CGRect, element: NSObject)] = []
        func walk(_ element: NSObject) {
            if element.isAccessibilityElement, let label = element.accessibilityLabel { found.append((label, element.accessibilityFrame, element)) }
            let count = element.accessibilityElementCount()
            let children = count == NSNotFound || count == 0 ? element.accessibilityElements ?? []
                : (0..<count).compactMap { element.accessibilityElement(at: $0) }
            for case let child as NSObject in children { walk(child) }
            for child in (element as? UIView)?.subviews ?? [] { walk(child) }
        }
        walk(window)
        return found
    }

    /// The frames of the elements whose words contain `words`, once one shows, up to 15 s.
    private func frames(_ words: String, in window: UIWindow, file: StaticString = #filePath, line: UInt = #line) async throws -> [CGRect] {
        for _ in 0..<150 {
            // The docs address's word joiners (`linkingDocs`) aside.
            let found = elements(in: window).filter { $0.label.replacingOccurrences(of: "\u{2060}", with: "").contains(words) }.map(\.frame)
            if !found.isEmpty { return found }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTFail("no \(words) in \(elements(in: window).map(\.label))", file: file, line: line)
        return []
    }

    /// The scroll views in `view` and under it.
    private func scrollViews(_ view: UIView) -> [UIScrollView] {
        ((view as? UIScrollView).map { [$0] } ?? []) + view.subviews.flatMap(scrollViews)
    }

    /// `words` show inside the window's insets (`show`).
    private func assertInside(_ words: String, _ window: UIWindow, file: StaticString = #filePath, line: UInt = #line) async throws {
        let clear = window.frame.inset(by: Self.insets)
        for frame in try await frames(words, in: window, file: file, line: line) {
            XCTAssertTrue(clear.contains(frame), "\(words) at \(frame), outside \(clear)", file: file, line: line)
        }
    }

    /// On a screen on its side too short for "Locked" under the name, VoiceOver still hears that
    /// Ovenlight is locked. With the fit's insets, a 900 by 500 window puts the Face ID box's top
    /// 63.5 below the layout's, where only the name fits (LockBlockOnItsSide).
    func testOnAShortScreenOnItsSideTheLockStillSaysItIsLocked() async throws {
        let lock = try show(LockScreen().environmentObject(LockManager()), size: CGSize(width: 900, height: 500))
        _ = try await frames("Ovenlight is locked", in: lock)
    }

    /// The paid screen's terms, plans and Try It Free in view, Monthly first, the terms in five
    /// lines at most, with a free month's dates and the refund policy, ending 16 above the plans.
    /// A computer's line sits after the last benefit, where the page scrolls to it.
    private func assertPlansFit(_ paid: UIWindow, computerLine: String? = nil, file: StaticString = #filePath, line: UInt = #line) async throws {
        if let computerLine {
            let benefit = try await frames(PilotLightPitch.rows[PilotLightPitch.rows.count - 1].title, in: paid, file: file, line: line).map(\.maxY).max() ?? .infinity
            for frame in try await frames(computerLine, in: paid, file: file, line: line) {
                XCTAssertLessThan(benefit, frame.minY, "\(computerLine) after the last benefit", file: file, line: line)
                XCTAssertTrue(scrollViews(paid).contains { $0.convert(CGRect(origin: .zero, size: $0.contentSize), to: nil).contains(frame) },
                              "\(computerLine) at \(frame), where no scroll reaches", file: file, line: line)
            }
        }
        try await assertInside("Terms of Use", paid, file: file, line: line)
        try await assertInside("Try It Free", paid, file: file, line: line)
        try await assertInside("$39.99", paid, file: file, line: line)
        try await assertInside("$4.99", paid, file: file, line: line)
        let yearly = try await frames("$39.99", in: paid), monthly = try await frames("$4.99", in: paid)
        XCTAssertLessThan(monthly.map(\.minX).min() ?? .infinity, yearly.map(\.minX).min() ?? 0, "Monthly first", file: file, line: line)
        let picker = (yearly + monthly).map(\.minY).min() ?? 0
        let terms = try await frames("Terms of Use", in: paid)
        // To a thousandth of a point: the layout's sums land a rounding error past an exact 16.
        XCTAssertLessThanOrEqual((terms.map(\.maxY).max() ?? .infinity) + 16, picker + 0.001, "the terms end 16 above the plans", file: file, line: line)
        // The text's lines sit farther apart than the font's line height: five fill a little
        // more than 5.5 of them, and six 6.8.
        XCTAssertLessThan(terms.map(\.height).max() ?? .infinity, UIFont.preferredFont(forTextStyle: .footnote).lineHeight * 6,
                          "the terms in five lines at most", file: file, line: line)
    }

    /// The plans scroll to their end and back without a stall, the bar pinned over them
    /// included (`PilotLightControls`): in the best of three passes, no main run loop pass
    /// holds a frame for two. A stall comes back on every pass, a busy computer on one.
    func testThePlansScrollToTheirEndWithoutAStall() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        addTeardownBlock { session.clearTransactions() }
        let store = PilotLightStore.shared
        try XCTSkipIf(store.transaction != nil || store.coverage != .none, "this run holds a purchase")
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        let root = UIViewController()
        window.rootViewController = root
        window.frame = scene.screen.bounds
        window.makeKeyAndVisible()
        windows.append(window)
        let sheet = UIHostingController(rootView: NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })))
        root.present(sheet, animated: false)
        defer { root.dismiss(animated: false) }
        try await Task.sleep(for: .seconds(1))
        for _ in 0..<50 where store.looking { try await Task.sleep(for: .milliseconds(100)) }
        try await Task.sleep(for: .seconds(1))
        // The plans as they show once StoreKit's products are in, as `assertPlansFit` waits for
        // them, or a page without the pinned bar would be timed.
        _ = try await frames("Try It Free", in: window)
        let scroll = try XCTUnwrap(scrollViews(sheet.view).max { $0.contentSize.height < $1.contentSize.height })
        let top = -scroll.adjustedContentInset.top
        let end = scroll.contentSize.height + scroll.adjustedContentInset.bottom - scroll.bounds.height
        XCTAssertGreaterThan(end, top + 50, "the plans scroll")
        var best = CFTimeInterval.infinity
        for pass in 1...3 {
            let longest = await ScrollTimer(scroll, from: top, to: end).run()
            print("FIT plans scroll \(pass): the longest main run loop pass \(Int(longest * 1000)) ms")
            best = min(best, longest)
            scroll.contentOffset.y = top
            try await Task.sleep(for: .milliseconds(500))
        }
        XCTAssertLessThan(best, 0.03, "the plans' scroll stalls at its end on every pass")
    }

    /// Scrolls down to `to` and back over two seconds, a step each frame, and times each pass of
    /// the main run loop meanwhile.
    private final class ScrollTimer: NSObject {
        let scroll: UIScrollView, from: CGFloat, to: CGFloat
        var start: CFTimeInterval = 0, woke: CFTimeInterval = 0, longest: CFTimeInterval = 0
        var done: CheckedContinuation<CFTimeInterval, Never>?
        var link: CADisplayLink?, observer: CFRunLoopObserver?
        init(_ scroll: UIScrollView, from: CGFloat, to: CGFloat) { self.scroll = scroll; self.from = from; self.to = to }
        func run() async -> CFTimeInterval {
            await withCheckedContinuation { done in
                self.done = done
                let observer = CFRunLoopObserverCreateWithHandler(nil, CFRunLoopActivity.afterWaiting.rawValue | CFRunLoopActivity.beforeWaiting.rawValue, true, 0) { [unowned self] _, activity in
                    let now = CACurrentMediaTime()
                    if activity == .afterWaiting { woke = now } else if woke > 0 { longest = max(longest, now - woke) }
                }
                CFRunLoopAddObserver(CFRunLoopGetMain(), observer, .commonModes)
                self.observer = observer
                let link = CADisplayLink(target: self, selector: #selector(step))
                link.add(to: .main, forMode: .common)
                self.link = link
            }
        }
        @objc func step(_ link: CADisplayLink) {
            if start == 0 { start = link.timestamp }
            let t = link.timestamp - start
            guard t < 2 else {
                link.invalidate()
                if let observer { CFRunLoopRemoveObserver(CFRunLoopGetMain(), observer, .commonModes) }
                done?.resume(returning: longest)
                return
            }
            let phase = t < 1 ? t : 2 - t
            scroll.contentOffset.y = from + (to - from) * (0.5 - 0.5 * cos(.pi * phase))
        }
    }

    /// Held past either end of their scroll, the plans show their paper where the pull opens a
    /// band, never the store's white: under the title past the top, and past the end above the
    /// bar pinned over the plans, or at the largest text sizes, where the plans end the scroll,
    /// above the screen's edge. At rest, the pinned bar keeps the store's own white, set apart
    /// from the page. Read from the window's own render, with no accessibility tree.
    func testThePlansShowTheirPaperPastEitherEndOfTheirScroll() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        addTeardownBlock { session.clearTransactions() }
        let store = PilotLightStore.shared
        try XCTSkipIf(store.transaction != nil || store.coverage != .none, "this run holds a purchase")
        let light = UITraitCollection(userInterfaceStyle: .light)
        let paper = try XCTUnwrap(UIColor(named: "GroupedBackground")).resolvedColor(with: light)
        let ember = try XCTUnwrap(UIColor(named: "AccentColor")).resolvedColor(with: light)
        let pull: CGFloat = 120
        for size in [DynamicTypeSize.large, .accessibility2] {
            let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
            let window = UIWindow(windowScene: scene)
            window.overrideUserInterfaceStyle = .light
            let root = UIViewController()
            window.rootViewController = root
            window.frame = scene.screen.bounds
            window.makeKeyAndVisible()
            windows.append(window)
            let sheet = UIHostingController(rootView: NavigationStack { PilotLightView() }.environment(\.dynamicTypeSize, size)
                .environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })))
            root.present(sheet, animated: false)
            try await Task.sleep(for: .seconds(1))
            for _ in 0..<50 where store.looking { try await Task.sleep(for: .milliseconds(100)) }
            // The page once StoreKit's plans are in: its scroll unchanged for a second.
            var scroll: UIScrollView?, content: CGSize?, insets: UIEdgeInsets?, still = 0, tries = 0
            while still < 10, tries < 150 {
                tries += 1
                try await Task.sleep(for: .milliseconds(100))
                let now = scrollViews(sheet.view).max { $0.contentSize.height < $1.contentSize.height }
                still = now != nil && now?.contentSize == content && now?.adjustedContentInset == insets ? still + 1 : 0
                (scroll, content, insets) = (now, now?.contentSize, now?.adjustedContentInset)
            }
            let page = try XCTUnwrap(scroll, "no scroll at \(size)")
            let top = -page.adjustedContentInset.top
            let end = page.contentSize.height + page.adjustedContentInset.bottom - page.bounds.height
            let shown = page.convert(page.bounds, to: window), sheetFrame = sheet.view.convert(sheet.view.bounds, to: window)
            print("FIT plans at \(size): the sheet at \(sheetFrame), its scroll showing \(shown), insets \(page.adjustedContentInset), content \(page.contentSize.height) tall, offsets \(top)...\(end)")
            // Down the left of the page, clear of the title, Done and the sheet's corners: under
            // the title past the top, and past the end in the band the pull opens above the bar's
            // edge, or the screen's. Past the top, the sheet's own edges too, beside the page's
            // margins, below the corners.
            let xs = Array(stride(from: sheetFrame.minX + sheetFrame.width * 0.08, through: sheetFrame.minX + sheetFrame.width * 0.2, by: 8))
            let underTitle = xs.flatMap { x in stride(from: sheetFrame.minY + 16, through: sheetFrame.minY + 48, by: 8).map { CGPoint(x: x, y: $0) } }
                + [sheetFrame.minX + 4, sheetFrame.maxX - 10].flatMap { x in stride(from: sheetFrame.minY + 60, through: sheetFrame.minY + 100, by: 8).map { CGPoint(x: x, y: $0) } }
            let edge = shown.maxY - page.adjustedContentInset.bottom
            let pastEnd = xs.flatMap { x in stride(from: edge - pull * 0.8, through: edge - pull * 0.3, by: 8).map { CGPoint(x: x, y: $0) } }
            let atRest = try await render(window, holding: page, at: top)
            let pastTop = try await render(window, holding: page, at: top - pull)
            let pastBottom = try await render(window, holding: page, at: end + pull)
            page.contentOffset.y = top
            // At rest, the bar pinned over the plans down its left margin, clear of the terms and
            // the plan cards: the store's own near-white, [254, 253, 252] as the store draws it
            // with nothing behind it, not the paper. At the largest sizes the plans end the
            // scroll and no bar is pinned.
            let bar: [CGPoint] = size.isAccessibilitySize ? [] : [4.0, 8, 12].flatMap { x in
                stride(from: edge + 12, through: edge + 192, by: 12).map { CGPoint(x: sheetFrame.minX + x, y: $0) }
            }
            let tinted = bar.filter { point in zip(atRest.color(at: point), [254, 253, 252]).contains { abs($0 - $1) > 3 } }
            XCTAssertTrue(tinted.isEmpty, "the bar at rest at \(size): \(tinted.count) of \(bar.count) points aren't its white, \(tinted.first.map { "\($0) is \(atRest.color(at: $0))" } ?? "")")
            for (shot, points, name) in [(atRest, underTitle, "at rest"), (pastTop, underTitle, "past the top"), (pastBottom, pastEnd, "past the end")] {
                let off = points.filter { !shot.shows(paper, at: $0) }
                XCTAssertTrue(!points.isEmpty && off.isEmpty, "\(name) at \(size): \(off.count) of \(points.count) points aren't the paper, \(off.first.map { "\($0) is \(shot.color(at: $0))" } ?? "")")
            }
            // Try It Free's ember, so the page held is the store's with its plans in.
            XCTAssertGreaterThan(max(atRest.count(near: ember), pastBottom.count(near: ember)), 2000, "no Try It Free drawn at \(size)")
            root.dismiss(animated: false)
            try await Task.sleep(for: .milliseconds(500))
        }
    }

    /// `window` drawn by its own render, a point to a pixel, with `scroll` held at `offset`.
    private func render(_ window: UIWindow, holding scroll: UIScrollView, at offset: CGFloat) async throws -> Render {
        scroll.contentOffset.y = offset
        window.layoutIfNeeded()
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertEqual(scroll.contentOffset.y, offset, accuracy: 0.5, "the scroll held at \(offset)")
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let image = UIGraphicsImageRenderer(size: window.bounds.size, format: format).image { _ in
            _ = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
        }
        return try Render(XCTUnwrap(image.cgImage))
    }

    /// A render's pixels in 8-bit sRGB, the top row first.
    private struct Render {
        let width: Int, pixels: [UInt8]

        init(_ image: CGImage) throws {
            width = image.width
            var pixels = [UInt8](repeating: 0, count: image.width * image.height * 4)
            try pixels.withUnsafeMutableBytes { bytes in
                let context = try XCTUnwrap(CGContext(data: bytes.baseAddress, width: image.width, height: image.height, bitsPerComponent: 8,
                                                      bytesPerRow: image.width * 4, space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
                context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
            }
            self.pixels = pixels
        }

        func color(at point: CGPoint) -> [Int] {
            let i = (Int(point.y) * width + Int(point.x)) * 4
            return (0..<3).map { Int(pixels[i + $0]) }
        }

        /// `color` at `point`, give or take rounding.
        func shows(_ color: UIColor, at point: CGPoint) -> Bool {
            zip(self.color(at: point), Self.components(color)).allSatisfy { abs($0 - $1) <= 6 }
        }

        /// The pixels showing `color`, give or take antialiasing's edges.
        func count(near color: UIColor) -> Int {
            let want = Self.components(color)
            return stride(from: 0, to: pixels.count, by: 4).filter { i in (0..<3).allSatisfy { abs(Int(pixels[i + $0]) - want[$0]) <= 12 } }.count
        }

        static func components(_ color: UIColor) -> [Int] {
            var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
            color.getRed(&r, green: &g, blue: &b, alpha: &a)
            return [r, g, b].map { Int(($0 * 255).rounded()) }
        }
    }

    /// Who pays shows above the pinned terms, and the free month's end, in those terms, above the
    /// plans, as the page opens in its sheet: a real sheet on the test phone, and on a 390 x 844
    /// phone a window where that sheet would sit, the same gap under its 47-point status bar. The
    /// fit's own 62 points of slack (`show`) would leave them no room. Ask to Buy's wait hides
    /// what the free month says.
    func testWhoPaysAndTheFreeMonthShowAboveThePlans() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        addTeardownBlock { session.clearTransactions() }
        try XCTSkipIf(PilotLightStore.shared.transaction != nil || PilotLightStore.shared.coverage != .none, "this run holds a purchase")
        let offered = await PilotLightStore.freeMonth()
        let period = try XCTUnwrap(offered, "the session offers a free month")
        let free = try XCTUnwrap(PilotLightStore.freeMonthEnds(period))
        func page() -> some View { NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })) }
        func assertAbove(_ window: UIWindow, _ name: String) async throws {
            let dated = try await frames(PilotLightCopy.freeMonth(ends: free), in: window)
            let edge = (try await (frames("$39.99", in: window) + frames("$4.99", in: window)).map(\.minY).min() ?? 0) - 16
            let end = dated.map(\.maxY).max() ?? .infinity
            // The bar's hard edge sits above the terms it pins.
            let bar = (dated.map(\.minY).min() ?? 0) - 16
            let pays = try await frames(PilotLightCopy.youPay, in: window).map(\.maxY).max() ?? .infinity
            print("FIT \(name): who pays ends \(pays), the terms' edge \(bar), the terms end \(end), the plans' edge \(edge)")
            XCTAssertLessThanOrEqual(end, edge + 0.001, "the free month's end above the plans at \(name)")
            XCTAssertLessThanOrEqual(pays, bar, "who pays above the pinned terms at \(name)")
        }
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        let root = UIViewController()
        window.rootViewController = root
        window.frame = scene.screen.bounds
        window.makeKeyAndVisible()
        windows.append(window)
        let sheet = UIHostingController(rootView: page())
        root.present(sheet, animated: false)
        defer { root.dismiss(animated: false) }
        try await assertAbove(window, "\(Int(window.bounds.width))x\(Int(window.bounds.height))")
        let gap = sheet.view.convert(CGPoint.zero, to: nil).y - window.safeAreaInsets.top
        window.isHidden = true
        let small = UIWindow(windowScene: scene)
        let host = UIHostingController(rootView: page())
        small.rootViewController = host
        small.frame = CGRect(x: 0, y: 47 + gap, width: 390, height: 844 - 47 - gap)
        small.makeKeyAndVisible()
        windows.append(small)
        small.layoutIfNeeded()
        let screen = host.view.safeAreaInsets
        host.additionalSafeAreaInsets = UIEdgeInsets(top: -screen.top, left: 0, bottom: 34 - screen.bottom, right: 0)
        try await assertAbove(small, "390x844")

        // While Ask to Buy waits for approval, neither the free month's line nor How It Works'
        // way to avoid its charge shows, and both come back once it no longer waits.
        let store = PilotLightStore.shared
        addTeardownBlock { @MainActor in store.pretend(awaitingApproval: false, looking: false) }
        func settles(_ words: String, showing: Bool) async throws {
            func shows() -> Bool { elements(in: small).contains { $0.label.contains(words) } }
            for _ in 0..<50 where shows() != showing { try await Task.sleep(for: .milliseconds(100)) }
            XCTAssertEqual(shows(), showing, "\(words) while approval \(showing ? "isn’t" : "is") awaited")
        }
        for waiting in [true, false] {
            store.pretend(awaitingApproval: waiting, looking: false)
            try await settles(PilotLightCopy.freeMonth(ends: free), showing: !waiting)
        }
        _ = try await frames(PilotLightHowItWorks.title, in: small)
        XCTAssertTrue(try XCTUnwrap(elements(in: small).first { $0.label == PilotLightHowItWorks.title }).element.accessibilityActivate())
        _ = try await frames("When am I charged?", in: small)
        for waiting in [false, true, false] {
            store.pretend(awaitingApproval: waiting, looking: false)
            try await settles("To avoid a charge", showing: !waiting)
        }
    }

    /// This iPhone's subscription in billing retry, with no computer covering: the line that
    /// Pilot Light is off and how to fix the payment, beside Manage Subscription, in place of
    /// the plans. In Apple's grace period, the line that the payment failed. With another purchase
    /// covering in billing retry, the line that this one can be canceled, which fits with Manage
    /// Subscription on an iPhone SE's 375 x 667 too.
    func testAHeldSubscriptionAsksToFixThePaymentInPlaceOfThePlans() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let store = PilotLightStore.shared
        try XCTSkipIf(store.transaction != nil || store.isLapsing || store.coverage != .none, "this run holds a purchase")
        addTeardownBlock { @MainActor in store.pretend(purchase: nil, lapsing: false); store.ownerForgotten() }
        let held = try show(NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })),
                            size: CGSize(width: 390, height: 844))
        // Once the screen's own look is over, so the read doesn't put the plans back.
        for _ in 0..<50 where store.looking { try await Task.sleep(for: .milliseconds(100)) }
        store.pretend(purchase: nil, lapsing: true)
        _ = try await frames(PilotLightCopy.lapsing, in: held)
        _ = try await frames(PilotLightCopy.manage, in: held)
        let words = elements(in: held).map(\.label)
        XCTAssertFalse(words.contains { $0.contains("Try It Free") || $0.contains(PilotLightCopy.isOn) }, "\(words)")
        store.pretend(purchase: "apple:test", lapsing: true)
        _ = try await frames(PilotLightCopy.paymentFailed, in: held)
        held.isHidden = true
        store.pretend(purchase: nil, lapsing: true)

        let on = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": true, "apps": []]))
        for size in [CGSize(width: 390, height: 844), CGSize(width: 375, height: 667)] {
            let covered = try show(NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared)
                                       .environmentObject(LockManager(hasSavedData: { false })), size: size)
            for _ in 0..<50 where store.looking { try await Task.sleep(for: .milliseconds(100)) }
            store.took(["mac.tail1.ts.net": .status(on)], proof: "play:token", asked: store.alertAnswers)
            try await assertInside(PilotLightCopy.paymentFailedCovered, covered)
            try await assertInside(PilotLightCopy.manage, covered)
            XCTAssertFalse(elements(in: covered).contains { $0.label.contains(PilotLightCopy.lapsing) }, "another purchase covers, at \(size)")
            covered.isHidden = true
        }
    }

    func testEachScreensActionFitsASmallPhone() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let phone = CGSize(width: 390, height: 844)

        // The paid screen: the plans, Try It Free and the terms with the free month's dates above
        // them, on an iPhone SE's 375 x 667 too, the window an iPad gives Ovenlight.
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        addTeardownBlock { session.clearTransactions() }
        XCTAssertTrue(PilotLightView.showsStore(PilotLightStore.shared.offer(), purchasing: false), "no purchase in this run")
        let offered = await PilotLightStore.freeMonth()
        let dated = PilotLightCopy.freeMonth(ends: try XCTUnwrap(PilotLightStore.freeMonthEnds(XCTUnwrap(offered, "the session offers a free month"))))
        for size in [phone, CGSize(width: 402, height: 874), CGSize(width: 375, height: 667)] {
            let paid = try show(NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })), size: size)
            // The terms ride in the bar with the plans, so `assertPlansFit` holds them 16 above.
            try await assertPlansFit(paid)
            let plans = try await (frames("$39.99", in: paid) + frames("$4.99", in: paid)).map(\.minY).min() ?? 0
            let terms = try await (frames(dated, in: paid) + frames("Terms of Use", in: paid)).map(\.maxY).max() ?? .infinity
            let tall = try await frames("Terms of Use", in: paid).map(\.height).max() ?? 0
            print("FIT \(Int(size.width))x\(Int(size.height)): terms end \(terms), \(tall) tall, plans \(plans)")
            paid.isHidden = true
        }

        // The same while the computers are read, and with a purchase waiting for approval.
        let store = PilotLightStore.shared
        addTeardownBlock { @MainActor in store.pretend(awaitingApproval: false, looking: false) }
        let looking = try show(NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })), size: phone)
        _ = try await frames("Try It Free", in: looking)
        // Once the screen's own look is over, so the line stays.
        for _ in 0..<50 where store.looking { try await Task.sleep(for: .milliseconds(100)) }
        store.pretend(awaitingApproval: false, looking: true)
        _ = try await frames(ConnectionCopy.lookingFor(owner: nil), in: looking)
        try await Task.sleep(for: .milliseconds(300))
        try await assertPlansFit(looking)
        looking.isHidden = true
        store.pretend(awaitingApproval: true, looking: true)
        let awaiting = try show(NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })), size: phone)
        _ = try await frames(PilotLightCopy.awaitingApproval, in: awaiting)
        try await Task.sleep(for: .milliseconds(300))
        try await assertPlansFit(awaiting)
        awaiting.isHidden = true
        store.pretend(awaitingApproval: false, looking: false)

        // The set-up sheet with the owner's first app arrived: Open it.
        let nodes = NodeManager.shared, enabled = nodes.ownerEnabled
        addTeardownBlock { @MainActor in nodes.pretend(ownerEnabled: enabled) }
        nodes.pretend(ownerEnabled: true)
        await registry.mergeDiscovered([DiscoveredApp(host: "chores.tail0000.ts.net", manifest: OvenlightManifest(name: "Chores", version: 1))])
        let sheet = try show(SetUpComputerSheet().environmentObject(nodes).environmentObject(registry)
            .environmentObject(Router()).environmentObject(LockManager()), size: phone)
        try await assertInside("Open Chores", sheet)
        sheet.isHidden = true
        nodes.pretend(ownerEnabled: enabled)

        // Join with Invite on a phone that can scan: Paste and Scan Invite Code on one row,
        // inside the margins.
        let scan = JoinFlowView.canScan
        addTeardownBlock { @MainActor in JoinFlowView.canScan = scan }
        JoinFlowView.canScan = true
        let join = try show(JoinFlowView(request: JoinRequest()).environmentObject(LockManager()), size: phone)
        let scanner = try await frames("Scan Invite Code", in: join).first ?? .null
        // The button, not the prompt above it that starts with the same word.
        let paste = try XCTUnwrap(elements(in: join).first { $0.label == "Paste" }?.frame, "no Paste")
        XCTAssertEqual(paste.midY, scanner.midY, accuracy: 1, "Paste and Scan Invite Code aren't on one row")
        XCTAssertLessThan(paste.maxX, scanner.minX, "Paste isn't first")
        XCTAssertGreaterThanOrEqual(paste.minX, 16, "Paste is past the margin")
        XCTAssertLessThanOrEqual(scanner.maxX, phone.width - 16, "Scan Invite Code is past the margin")
        let image = XCTAttachment(image: UIGraphicsImageRenderer(bounds: join.bounds).image { _ in
            join.drawHierarchy(in: join.bounds, afterScreenUpdates: true)
        })
        image.name = "join-entry-390x844"
        image.lifetime = .keepAlways
        add(image)
        join.isHidden = true

        // The welcome, on the smallest screen Ovenlight runs on.
        let welcome = try show(LauncherWelcome(join: {}, setUp: {}).environmentObject(nodes), size: CGSize(width: 375, height: 667))
        try await assertInside(SignInCopy.connect, welcome)
    }

    /// The handle's tip at the largest text, on a phone on its side: none of its message is lost.
    /// Its message ends on the screen at the height it takes with room to spare, or the tip
    /// scrolls to it.
    func testTheHandleTipFitsTheLargestTextOnItsSide() async throws {
        try XCTSkipUnless(ChromeTip().shouldDisplay, "the handle's tip was closed on this simulator: it's due again on a fresh install")
        // A 393-point-tall phone on its side, the status bar hidden.
        let side = UIEdgeInsets(top: 0, left: 59, bottom: 21, right: 59)
        let edges = EdgeInsets(top: side.top, leading: side.left, bottom: side.bottom, trailing: side.right)
        let webView = WKWebView()
        let chrome = AppChrome(app: WebApp(name: "Chores", startURL: URL(string: "https://chores.tail0000.ts.net/")!), icon: nil,
                               webView: webView, isLoaded: true, isCovered: false, header: .white,
                               actions: AppChromeActions(home: {}, reload: {}, reportProblem: {}, lock: {}),
                               band: AppChrome.bandBelowSafeArea(edges, isCopy: false, voiceOver: false),
                               belowStatusBarTaps: AppChrome.belowStatusBarTaps(edges), teachesHandle: true)
            .environment(\.dynamicTypeSize, .accessibility5)
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        func open(_ size: CGSize) throws -> UIWindow {
            let window = UIWindow(windowScene: scene)
            let host = UIHostingController(rootView: chrome)
            window.rootViewController = host
            window.frame = CGRect(origin: .zero, size: size)
            window.makeKeyAndVisible()
            windows.append(window)
            window.layoutIfNeeded()
            let screen = host.view.safeAreaInsets
            host.additionalSafeAreaInsets = UIEdgeInsets(top: side.top - screen.top, left: side.left - screen.left,
                                                         bottom: side.bottom - screen.bottom, right: side.right - screen.right)
            host.view.layoutIfNeeded()
            XCTAssertEqual(host.view.safeAreaInsets, side, "the phone's insets on its side")
            return window
        }
        let words = "Tap here to switch apps"
        // With room to spare, the message's whole height.
        let tall = try open(CGSize(width: 852, height: 2000))
        let natural = try await frames(words, in: tall).map(\.height).max() ?? 0
        tall.isHidden = true

        let window = try open(CGSize(width: 852, height: 393))
        let clear = window.bounds.inset(by: side)
        for frame in try await frames(words, in: window) {
            print("FIT 852x393 accessibility5: the tip's message \(frame), \(natural) with room, the screen ends \(clear.maxY)")
            XCTAssertGreaterThanOrEqual(frame.height, natural - 1, "the tip's message lost lines")
            guard frame.maxY > clear.maxY else { continue }
            let scrolls = scrollViews(window).contains { scroll in
                let shown = scroll.convert(scroll.bounds, to: nil)
                return !scroll.isDescendant(of: webView) && scroll.contentSize.height > scroll.bounds.height
                    && (shown.minX...shown.maxX).contains(frame.midX) && shown.maxY <= clear.maxY + 1
            }
            XCTAssertTrue(scrolls, "the tip's message ends at \(frame.maxY), past the screen's \(clear.maxY), with no scroll to it")
        }
    }

    /// The plans with a computer that turned the owner's purchase down and a week's misses: the
    /// terms, the plans and Try It Free fit at both sizes, the stopped line after the last
    /// benefit, where the page scrolls to it (`assertPlansFit`), and
    /// the Missed This Week row has its fact, which the plans pick from what Pilot Light fixes.
    /// The stopped line, landing after the page opened, is said to VoiceOver. The lines for a
    /// computer past its subscription's limit, and for one support closed the subscription to,
    /// fit the same way.
    func testThePlansFitWithAStoppedComputerAndMisses() async throws {
        var said: [String] = []
        let post = Announcer.post
        Announcer.post = { said.append(String($0.characters)) }
        defer { Announcer.post = post }
        let stoppedLine = PilotLightCopy.stopped(apps: [], only: true) + " " + PilotLightCopy.stoppedRest(several: false, bought: false)
        let limitLine = PilotLightCopy.stopped(apps: [], only: true) + " " + PilotLightCopy.noPlace(several: false)
        let closedLine = PilotLightCopy.stopped(apps: [], only: true) + " " + PilotLightCopy.closed(several: false)
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        addTeardownBlock { session.clearTransactions() }
        let store = PilotLightStore.shared, sharing = OwnerSharing.shared, host = "riley-mac.tail1.ts.net"
        try XCTSkipIf(store.transaction != nil || store.isLapsing || store.coverage != .none, "this run holds a purchase")
        addTeardownBlock { @MainActor in store.ownerForgotten(); sharing.forget() }
        sharing.useFixture([OwnerSharing.Machine(adminHost: host, apps: ["Budget", "Chores", "Recipes"].map {
            AdminApp(slug: $0.lowercased(), name: $0, url: "https://\($0.lowercased()).tail1.ts.net", online: true, shareable: true, guests: 0)
        })])
        let status = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: [
            "active": false, "refused": true, "proof": "apple:2000000123456789", "computer": "Riley’s MacBook",
            "apps": [["slug": "budget", "old": 2], ["slug": "chores", "waits": [["name": "Sam", "seconds": 720]]], ["slug": "recipes", "refused": 3]],
        ] as [String: Any]))
        // A phone that never bought: the stopped line at its longest, with the other-phone question.
        await store.refresh(handingOff: false)
        XCTAssertEqual(store.everBought, false)
        for size in [CGSize(width: 390, height: 844), CGSize(width: 402, height: 874)] {
            let paid = try show(NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })), size: size)
            // Once the screen's own look is over, so the read doesn't replace the computer.
            try await Task.sleep(for: .milliseconds(500))
            for _ in 0..<50 where store.looking { try await Task.sleep(for: .milliseconds(100)) }
            store.took([host: .status(status)], proof: "apple:2000000123456789", asked: store.alertAnswers)
            // Four lines at 358 points, under what Pilot Light does.
            try await assertPlansFit(paid, computerLine: stoppedLine)
            let missed = try await frames("Sam waited 12 minutes to join Chores.", in: paid)
            let bar = (try await (frames("$39.99", in: paid) + frames("$4.99", in: paid)).map(\.minY).min() ?? 0) - 16
            print("FIT \(Int(size.width))x\(Int(size.height)) stopped: Missed row \(missed), bar \(bar)")
            var full = status
            full.refusedFor = .tooManyConnectors
            store.took([host: .status(full)], proof: "apple:2000000123456789", asked: store.alertAnswers)
            try await assertPlansFit(paid, computerLine: limitLine)
            print("FIT \(Int(size.width))x\(Int(size.height)) past the limit: \(try await frames(limitLine, in: paid))")
            full.refusedFor = .closed
            store.took([host: .status(full)], proof: "apple:2000000123456789", asked: store.alertAnswers)
            try await assertPlansFit(paid, computerLine: closedLine)
            print("FIT \(Int(size.width))x\(Int(size.height)) closed: \(try await frames(closedLine, in: paid))")
            paid.isHidden = true
        }
        XCTAssertTrue(said.contains(stoppedLine), "\(said)")
    }

    /// The plans for computers that need an Ovenlight update: each of the eight lines, and the
    /// second of two that opens with another, holds three lines at 358 and 343 points (a 390 and
    /// a 375 phone's text width). While a free month is offered and every computer is too old,
    /// the free month's sentence ends the line in two lines more at most. With the longest, the
    /// page's top fits at both sizes as with no line (`assertPlansFit`).
    func testThePlansFitWithAComputerThatNeedsTheUpdate() async throws {
        // Halfway from n lines in the line's font to a line more: Text sets its lines farther
        // apart than the font's line height.
        func atMost(_ count: Int) -> CGFloat {
            func height(_ count: Int) -> CGFloat {
                UIHostingController(rootView: Text(Array(repeating: "A", count: count).joined(separator: "\n")).font(.subheadline))
                    .sizeThatFits(in: CGSize(width: 358, height: CGFloat.greatestFiniteMagnitude)).height
            }
            return (height(count) + height(count + 1)) / 2
        }
        let three = atMost(3), four = atMost(4), five = atMost(5), six = atMost(6)
        let lines = [PilotLightStore.Update.itself, .install].flatMap { update in
            [(1, 1), (1, 3), (2, 3), (3, 3)].map { PilotLightCopy.update(update, computers: $0, owned: $1) }
        }
        // Both kinds at once take a line more, in place of two lines' paragraphs.
        let bothKinds = [(2, 3), (3, 3)].map { PilotLightCopy.updateBothKinds(computers: $0, owned: $1) }
        // The free month's sentence, where every computer is too old (`PilotLightComputers.warnings`).
        let starts = " " + PilotLightCopy.freeMonthStarts
        let free = [PilotLightStore.Update.itself, .install].flatMap { update in
            [(1, 1), (3, 3)].map { PilotLightCopy.update(update, computers: $0, owned: $1) + starts }
        }
        let freeBothKinds = [PilotLightCopy.updateBothKinds(computers: 3, owned: 3) + starts]
        let limits = [(lines, three), (bothKinds, four), (free, five), (freeBothKinds, six)]
        for (forms, limit) in limits {
            for line in forms {
                for width: CGFloat in [358, 343] {
                    let height = UIHostingController(rootView: Text(PilotLightCopy.linkingDocs(line)).font(.subheadline)).sizeThatFits(in: CGSize(width: width, height: .greatestFiniteMagnitude)).height
                    XCTAssertLessThanOrEqual(height, limit, "a line too many at \(width): \(line)")
                }
            }
        }
        let longest = freeBothKinds[0]
        XCTAssertEqual(longest.count, limits.flatMap { $0.0 }.map(\.count).max())

        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        addTeardownBlock { session.clearTransactions() }
        let store = PilotLightStore.shared, sharing = OwnerSharing.shared
        try XCTSkipIf(store.transaction != nil || store.isLapsing || store.coverage != .none, "this run holds a purchase")
        addTeardownBlock { @MainActor in store.ownerForgotten(); sharing.forget() }
        sharing.useFixture(["riley-mac", "riley-pc", "riley-mini"].map { OwnerSharing.Machine(adminHost: $0 + ".tail1.ts.net", apps: []) })
        for size in [CGSize(width: 390, height: 844), CGSize(width: 402, height: 874)] {
            let paid = try show(NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })), size: size)
            // Once the screen's own look is over, so the read doesn't replace the computer.
            try await Task.sleep(for: .milliseconds(500))
            for _ in 0..<50 where store.looking { try await Task.sleep(for: .milliseconds(100)) }
            // Every computer too old, of both kinds, with the session's free month offered.
            store.took(["riley-mac.tail1.ts.net": .tooOld(.itself), "riley-pc.tail1.ts.net": .tooOld(.install),
                        "riley-mini.tail1.ts.net": .tooOld(.itself)],
                       proof: "apple:2000000123456789", asked: store.alertAnswers)
            let line = try await frames(longest, in: paid)
            XCTAssertLessThanOrEqual(line.map(\.height).max() ?? .infinity, six, "the line in six lines at \(size)")
            // Where the line eases in to.
            try await Task.sleep(for: .milliseconds(600))
            try await assertPlansFit(paid)
            paid.isHidden = true
        }
    }

    /// On the plans, the headline, then what Pilot Light does, then the stopped line, with the
    /// read under way after it. The terms are pinned with the plans (`assertPlansFit`).
    func testComputerLinesSitUnderTheHeadline() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        addTeardownBlock { session.clearTransactions() }
        let store = PilotLightStore.shared, sharing = OwnerSharing.shared, host = "riley-mac.tail1.ts.net"
        try XCTSkipIf(store.transaction != nil || store.isLapsing || store.coverage != .none, "this run holds a purchase")
        addTeardownBlock { @MainActor in store.pretend(awaitingApproval: false, looking: false); store.ownerForgotten(); sharing.forget() }
        sharing.useFixture([OwnerSharing.Machine(adminHost: host, apps: [
            AdminApp(slug: "budget", name: "Budget", url: "https://budget.tail1.ts.net", online: true, shareable: true, guests: 0),
        ])])
        var refused = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": false, "apps": []]))
        refused.refused = true
        let page = try show(NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })),
                            size: CGSize(width: 402, height: 874))
        try await Task.sleep(for: .milliseconds(500))
        for _ in 0..<50 where store.looking { try await Task.sleep(for: .milliseconds(100)) }
        func top(_ words: String) async throws -> CGFloat { try await frames(words, in: page).map(\.minY).min() ?? .infinity }
        store.took([host: .status(refused)], proof: "apple:2000000123456789", asked: store.alertAnswers)
        let line = try await top("Pilot Light is off for your computer.")
        // Where the line eases in to.
        try await Task.sleep(for: .milliseconds(600))
        let headline = try await top(PilotLightPitch.headline), reason = try await top(PilotLightPitch.rows[0].title)
        let last = try await frames(PilotLightPitch.rows[PilotLightPitch.rows.count - 1].title, in: page).map(\.maxY).max() ?? .infinity
        XCTAssertLessThan(headline, reason)
        XCTAssertLessThan(last, line)
        store.pretend(awaitingApproval: false, looking: true)
        let looking = try await top(ConnectionCopy.lookingFor(owner: nil))
        XCTAssertGreaterThan(looking, line)
    }

    /// The plans for computers `computers` at 402 x 874, once the screen's own look is over and
    /// the lines have eased in: where each of `words` starts and ends.
    private func plansPlaces(_ computers: [String: PilotLightStore.Computer], machines: [OwnerSharing.Machine],
                             _ words: [String]) async throws -> [String: (top: CGFloat, bottom: CGFloat)] {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        addTeardownBlock { session.clearTransactions() }
        let store = PilotLightStore.shared, sharing = OwnerSharing.shared
        try XCTSkipIf(store.transaction != nil || store.isLapsing || store.coverage != .none, "this run holds a purchase")
        addTeardownBlock { @MainActor in store.ownerForgotten(); sharing.forget() }
        await store.refresh(handingOff: false)
        sharing.useFixture(machines)
        let page = try show(NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })),
                            size: CGSize(width: 402, height: 874))
        defer { page.isHidden = true }
        try await Task.sleep(for: .milliseconds(500))
        for _ in 0..<50 where store.looking { try await Task.sleep(for: .milliseconds(100)) }
        store.took(computers, proof: "apple:2000000123456789", asked: store.alertAnswers)
        _ = try await frames(words[0], in: page)
        try await Task.sleep(for: .milliseconds(600))
        var places: [String: (top: CGFloat, bottom: CGFloat)] = [:]
        for word in words {
            let found = try await frames(word, in: page)
            places[word] = (found.map(\.minY).min() ?? .nan, found.map(\.maxY).max() ?? .nan)
        }
        return places
    }

    private static func plansApp(_ name: String) -> AdminApp {
        AdminApp(slug: name.lowercased(), name: name, url: "https://\(name.lowercased()).tail1.ts.net", online: true, shareable: true, guests: 0)
    }

    /// On the plans, a week's misses and a computer that needs an Ovenlight update: the update
    /// line sits under the card that holds Missed This Week and How It Works, above the small print.
    func testThePlansUpdateLineSitsUnderMissedThisWeek() async throws {
        let mac = "riley-mac.tail1.ts.net", pc = "riley-pc.tail1.ts.net"
        let missing = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: [
            "active": false, "apps": [["slug": "chores", "waits": [["name": "Sam", "seconds": 720]]]],
        ] as [String: Any]))
        let update = String(PilotLightCopy.update(.itself, computers: 1, owned: 2).prefix(40))
        let missed = "Sam waited 12 minutes to join Chores.", rows = PilotLightHowItWorks.title, small = PilotLightPitch.footnote
        let places = try await plansPlaces([mac: .status(missing), pc: .tooOld(.itself)],
                                           machines: [OwnerSharing.Machine(adminHost: mac, apps: [Self.plansApp("Chores")]),
                                                      OwnerSharing.Machine(adminHost: pc, apps: [Self.plansApp("Recipes")])],
                                           [update, PilotLightPitch.rows[0].title, missed, rows, small])
        let line = try XCTUnwrap(places[update])
        XCTAssertLessThan(try XCTUnwrap(places[PilotLightPitch.rows[0].title]).top, line.top, "not under the headline")
        XCTAssertLessThan(try XCTUnwrap(places[missed]).bottom, line.top)
        XCTAssertLessThan(try XCTUnwrap(places[rows]).bottom, line.top)
        XCTAssertLessThan(line.bottom, try XCTUnwrap(places[small]).top)
    }

    /// On the plans, a computer that stopped and one that needs an Ovenlight update: each line
    /// keeps its own place, the stopped line under what Pilot Light does and the update under the
    /// rows.
    func testAStoppedLineAndAnUpdateLineEachKeepTheirPlace() async throws {
        let mac = "riley-mac.tail1.ts.net", pc = "riley-pc.tail1.ts.net"
        var refused = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": false, "apps": []]))
        refused.refused = true
        let stopped = "Pilot Light is off for the computer with Budget."
        let update = String(PilotLightCopy.update(.install, computers: 1, owned: 2).prefix(40))
        let last = PilotLightPitch.rows[PilotLightPitch.rows.count - 1].title, rows = PilotLightHowItWorks.title, small = PilotLightPitch.footnote
        let places = try await plansPlaces([mac: .status(refused), pc: .tooOld(.install)],
                                           machines: [OwnerSharing.Machine(adminHost: mac, apps: [Self.plansApp("Budget")]),
                                                      OwnerSharing.Machine(adminHost: pc, apps: [Self.plansApp("Recipes")])],
                                           [stopped, update, last, rows, small])
        let line = try XCTUnwrap(places[stopped]), below = try XCTUnwrap(places[update])
        XCTAssertLessThan(try XCTUnwrap(places[last]).bottom, line.top)
        XCTAssertLessThan(line.bottom, try XCTUnwrap(places[rows]).top)
        XCTAssertLessThan(try XCTUnwrap(places[rows]).bottom, below.top)
        XCTAssertLessThan(below.bottom, try XCTUnwrap(places[small]).top)
    }

    /// When every one of the owner's computers needs an Ovenlight update, the subscriber's page
    /// says so for each right under You’re Subscribed, before managing the subscription. Once
    /// one no longer needs it, the other's line goes back to that computer's place, and the line
    /// saying when Pilot Light starts takes the place under the title.
    func testUpdateLinesSitUnderTheHeaderWhenEveryComputerNeedsOne() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let store = PilotLightStore.shared, sharing = OwnerSharing.shared
        let mac = "riley-mac.tail1.ts.net", pc = "riley-pc.tail1.ts.net"
        try XCTSkipIf(store.transaction != nil || store.isLapsing || store.coverage != .none, "this run holds a purchase")
        addTeardownBlock { @MainActor in store.pretend(purchase: nil, lapsing: false); store.ownerForgotten(); sharing.forget() }
        // Signed in: signed out, the page says so in place of when Pilot Light starts.
        try pretendOwner().pretend(status: Self.owen)
        func app(_ name: String) -> AdminApp {
            AdminApp(slug: name.lowercased(), name: name, url: "https://\(name.lowercased()).tail1.ts.net", online: true, shareable: true, guests: 0)
        }
        sharing.useFixture([OwnerSharing.Machine(adminHost: mac, apps: [app("Budget"), app("Chores")]), OwnerSharing.Machine(adminHost: pc, apps: [app("Recipes")])])
        let page = try show(NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })),
                            size: CGSize(width: 402, height: 874))
        try await Task.sleep(for: .milliseconds(500))
        for _ in 0..<50 where store.looking { try await Task.sleep(for: .milliseconds(100)) }
        // A purchase as the App Store signs it, as far as its original transaction, handed on
        // (with nothing to hand) as a purchase is.
        store.pretend(purchase: "eyJhbGciOiJFUzI1NiJ9.eyJvcmlnaW5hbFRyYW5zYWN0aW9uSWQiOiIyMDAwMDAwMTIzNDU2Nzg5In0.c2ln", lapsing: false)
        await store.forward()
        store.took([mac: .tooOld(.itself), pc: .tooOld(.install)], proof: "apple:2000000123456789", asked: store.alertAnswers)
        func top(_ words: String) async throws -> CGFloat { try await frames(words, in: page).map(\.minY).min() ?? .infinity }
        let budget = "Pilot Light starts on the computer with Budget and Chores after Ovenlight updates there"
        let recipes = "Pilot Light starts on the computer with Recipes after you install the latest Ovenlight there"
        let on = try await top(PilotLightCopy.subscribed), mine = try await top(budget), other = try await top(recipes)
        let manage = try await top(PilotLightCopy.manage)
        XCTAssertFalse(elements(in: page).contains { $0.label.contains(PilotLightCopy.isOn) }, "no computer has Pilot Light")
        XCTAssertLessThan(on, mine)
        XCTAssertLessThan(mine, other)
        XCTAssertLessThan(other, manage)
        let off = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": false, "apps": []]))
        store.took([pc: .status(off)], proof: "apple:2000000123456789", asked: store.alertAnswers)
        // A page opened afresh: the list's accessibility keeps a moved line's old frame.
        page.isHidden = true
        let after = try show(NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })),
                             size: CGSize(width: 402, height: 874))
        try await Task.sleep(for: .milliseconds(500))
        for _ in 0..<50 where store.looking { try await Task.sleep(for: .milliseconds(100)) }
        store.took([mac: .tooOld(.itself), pc: .status(off)], proof: "apple:2000000123456789", asked: store.alertAnswers)
        let line = try await frames(budget, in: after).map(\.minY).min() ?? 0
        let below = try await frames(PilotLightCopy.manage, in: after).map(\.minY).min() ?? .infinity
        XCTAssertGreaterThan(line, below, "in its computer's place")
        let title = try await frames(PilotLightCopy.subscribed, in: after).map(\.minY).min() ?? .infinity
        let coming = try await frames(PilotLightCopy.startsOnceReached(only: false), in: after).map(\.minY).min() ?? 0
        XCTAssertLessThan(title, coming)
        XCTAssertLessThan(coming, below, "under the title")
    }

    /// Off, what Pilot Light does comes first, then the week's misses, then the small print. On,
    /// Pilot Light Is On comes first, then each computer's offline alert, Missed This Week and
    /// How It Works.
    func testASubscriberSeesStatusBeforeThePitch() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        addTeardownBlock { session.clearTransactions() }
        let store = PilotLightStore.shared, host = "recipes.tail1.ts.net"
        try XCTSkipIf(store.transaction != nil || store.isLapsing || store.coverage != .none, "this run holds a purchase")
        addTeardownBlock { @MainActor in store.ownerForgotten() }
        func status(active: Bool) throws -> PilotLightStore.Computer {
            .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: [
                "active": active, "alerts": true, "apps": [["slug": "recipes", "missing": 2]],
            ] as [String: Any])))
        }
        let page = try show(NavigationStack { PilotLightView() }.environmentObject(registry).environmentObject(NodeManager.shared).environmentObject(LockManager(hasSavedData: { false })),
                            size: CGSize(width: 402, height: 874))
        // Once the screen's own look is over, so the read doesn't replace the computer.
        try await Task.sleep(for: .milliseconds(500))
        for _ in 0..<50 where store.looking { try await Task.sleep(for: .milliseconds(100)) }
        func top(_ words: String) async throws -> CGFloat { try await frames(words, in: page).map(\.minY).min() ?? .infinity }
        store.took([host: try status(active: false)], proof: "play:token", asked: store.alertAnswers)
        let headline = try await top(PilotLightPitch.headline), offMissed = try await top(PilotLightCopy.missedHeading)
        let footnote = try await top(PilotLightPitch.footnote)
        XCTAssertLessThan(headline, offMissed)
        XCTAssertLessThan(offMissed, footnote)
        store.took([host: try status(active: true)], proof: "play:token", asked: store.alertAnswers)
        let on = try await top(PilotLightCopy.isOn)
        try await Task.sleep(for: .milliseconds(500))
        let alert = try await top(PilotLightCopy.sleepAlert), missed = try await top(PilotLightCopy.missedHeading)
        let how = try await top(PilotLightHowItWorks.title)
        XCTAssertLessThan(on, alert)
        XCTAssertLessThan(alert, missed)
        XCTAssertLessThan(missed, how)
    }

    /// A copy's handle spelling its label out as the copy first shows, in its widest forms (a
    /// two-digit hour yesterday, or a day with its year), fits the smallest screen Ovenlight runs
    /// on, inside the margins. The tag keeps to the default text size at any larger one.
    func testACopysLabelSpelledOutFitsASmallPhone() throws {
        let calendar = Calendar.current
        let now = try XCTUnwrap(calendar.date(bySettingHour: 12, minute: 0, second: 0, of: .now))
        let yesterday = try XCTUnwrap(calendar.date(byAdding: .day, value: -1, to: now))
        let late = try XCTUnwrap(calendar.date(bySettingHour: 22, minute: 47, second: 0, of: yesterday))
        // The time's space is a narrow one.
        XCTAssertEqual(ConnectionCopy.copyFrom(late, now: now).replacingOccurrences(of: "\u{202F}", with: " "),
                       "Saved copy from yesterday, 10:47 PM")
        let lastYear = calendar.component(.year, from: now) - 1
        let days = try (1...12).map { try XCTUnwrap(calendar.date(from: DateComponents(year: lastYear, month: $0, day: 28))) }
        for size in [DynamicTypeSize.large, .accessibility5] {
            let tags = ([late] + days).map { made in
                let words = ConnectionCopy.copyFrom(made, now: now)
                return (words, UIHostingController(rootView: CopyTag(tag: words).environment(\.dynamicTypeSize, size))
                    .sizeThatFits(in: CGSize(width: 1000, height: 1000)))
            }
            let (words, tag) = try XCTUnwrap(tags.max { $0.1.width < $1.1.width })
            print("widest, \(words) at \(size): \(tag.width) by \(tag.height)")
            XCTAssertLessThanOrEqual(tag.width, 375 - 2 * 16, "\(words) at \(size)")
            XCTAssertLessThanOrEqual(tag.height, AppChrome.handleHeight, "\(words) at \(size)")
        }
    }
}

/// The launcher's corner controls, hosted in a window with a phone's safe insets and read from
/// what VoiceOver finds.
@MainActor
final class TopBarInsetTests: XCTestCase {
    /// The iPhone Duo's screens with their safe areas, as the simulator reports them.
    private let cover = CGSize(width: 466, height: 678)
    private let open = CGSize(width: 951, height: 669)
    private let barOnTheRight = UIEdgeInsets(top: 0, left: 0, bottom: 34, right: 84)
    private let island = UIEdgeInsets(top: 62, left: 0, bottom: 34, right: 0)

    /// Where the elements VoiceOver reads as `labels` sit in `content`, hosted in a view `size`
    /// big whose safe insets are exactly `insets`, relative to its corner. A control's is its
    /// 44 point circle. With `keyboard`, a text field beside the content takes the focus, and its
    /// keyboard has to come up over the hosted view's foot.
    private func frames(of labels: Set<String>, in content: some View, insets: UIEdgeInsets, size: CGSize, keyboard: Bool = false,
                        then inspect: (UIWindow, CGPoint) -> Void = { _, _ in }) async throws -> [String: CGRect] {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        let root = UIViewController()
        window.rootViewController = root
        window.frame = CGRect(origin: .zero, size: size)
        window.makeKeyAndVisible()
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        // A window's root view takes the screen's top inset wherever the window is: the content
        // goes in below it, as a child, and takes only `insets`.
        let own = root.view.safeAreaInsets
        window.frame = CGRect(x: 0, y: 0, width: size.width + own.left + own.right, height: size.height + own.top + own.bottom)
        window.layoutIfNeeded()
        let host = UIHostingController(rootView: content)
        root.addChild(host)
        root.view.addSubview(host.view)
        host.view.frame = root.view.bounds.inset(by: root.view.safeAreaInsets)
        host.didMove(toParent: root)
        host.additionalSafeAreaInsets = insets
        host.view.layoutIfNeeded()
        XCTAssertEqual(host.view.bounds.size, size)
        XCTAssertEqual(host.view.safeAreaInsets, insets)
        let field = UITextField(), keys = KeyboardFrame()
        if keyboard {
            // A view of its own in the keyboard's place, which UIKit brings up even where the
            // simulator keeps a hardware keyboard attached and hides its own.
            field.inputView = UIView(frame: CGRect(x: 0, y: 0, width: 0, height: size.height / 2))
            root.view.addSubview(field)
            XCTAssertTrue(field.becomeFirstResponder())
        }
        defer { field.resignFirstResponder() }
        let corner = host.view.convert(CGPoint.zero, to: nil)
        var found: [String: CGRect] = [:]
        // Let the content settle.
        for _ in 0..<20 {
            try await Task.sleep(for: .milliseconds(100))
            found = [:]
            func walk(_ element: NSObject) {
                if element.isAccessibilityElement, let label = element.accessibilityLabel, labels.contains(label), found[label]?.width != 44 {
                    found[label] = element.accessibilityFrame.offsetBy(dx: -corner.x, dy: -corner.y)
                }
                let count = element.accessibilityElementCount()
                let children = count == NSNotFound || count == 0 ? element.accessibilityElements ?? []
                    : (0..<count).compactMap { element.accessibilityElement(at: $0) }
                for case let child as NSObject in children { walk(child) }
                for child in (element as? UIView)?.subviews ?? [] { walk(child) }
            }
            walk(window)
        }
        if keyboard {
            // The window stands at the screen's corner, so the keyboard's frame on the screen is
            // in the window's own coordinates.
            XCTAssertLessThan(keys.frame.minY - corner.y, size.height - insets.bottom,
                              "no keyboard came up over the hosted view: \(keys.frame)")
        }
        inspect(window, corner)
        return found
    }

    /// The bar's controls, and "Below" where what follows it starts, stacked and placed as the
    /// launcher does.
    private struct Stack: View {
        let editing: Bool, showsLock: Bool, showsAddApp: Bool
        @State private var sideBar: SideBarPlace?

        var body: some View {
            VStack(spacing: 0) {
                HomeTopBar(isEditing: .constant(editing), showsLock: showsLock, showsAddApp: showsAddApp, showsEditApps: false,
                           sideBar: sideBar, lock: {}, addApp: {}, settings: {}) { EmptyView() } menuItems: { EmptyView() }
                Text("Below")
                // As the grid's, it reaches into the bar beside it.
                ScrollView { Color.clear.frame(height: 1) }
            }
            .readingSideBar($sideBar)
        }
    }

    private func controls(_ insets: UIEdgeInsets, size: CGSize, editing: Bool = false, showsLock: Bool = true,
                          showsAddApp: Bool = false, heightClass: UserInterfaceSizeClass = .regular,
                          typeSize: DynamicTypeSize = .large, direction: LayoutDirection = .leftToRight,
                          keyboard: Bool = false) async throws -> [String: CGRect] {
        try await frames(of: ["Lock Ovenlight", "More", "Add App", "Done", "Below"],
                         in: Stack(editing: editing, showsLock: showsLock, showsAddApp: showsAddApp)
                            .environment(\.verticalSizeClass, heightClass).dynamicTypeSize(typeSize).environment(\.layoutDirection, direction),
                         insets: insets, size: size, keyboard: keyboard)
    }

    private func circle(x: CGFloat, y: CGFloat) -> CGRect { CGRect(x: x, y: y, width: 44, height: 44) }

    /// Beside a status bar down one side (the iPhone Duo's cover), with no top safe area, Lock
    /// and More sit at the bar's foot, centred 36 in from its inner edge on the system's glyphs,
    /// More 8 above the bottom safe area and Lock 16 above More. What follows starts below the
    /// top iOS keeps for the status bar's taps, so the grid's first row is 40 from the top. Under
    /// an island they stay 4 below the safe area, and what follows starts below their row.
    func testTheCornerControlsStartBelowTheTopTheStatusBarKeeps() async throws {
        let duo = try await controls(barOnTheRight, size: cover)
        XCTAssertEqual(duo["Lock Ovenlight"], circle(x: 396, y: 532))
        XCTAssertEqual(duo["More"], circle(x: 396, y: 592))
        XCTAssertEqual(try XCTUnwrap(duo["Below"]).minY + HomeGridLayout.topMargin, 40)
        let iPhone = try await controls(island, size: CGSize(width: 380, height: 338))
        XCTAssertEqual(iPhone["Lock Ovenlight"]?.minY, 66)
        XCTAssertEqual(iPhone["More"]?.minY, 66)
        XCTAssertEqual(iPhone["Below"]?.minY, 62 + 52, "below the row, as on every phone with the bar across the top")
    }

    /// Open, the controls are at the foot of the bar too.
    func testOpenTheControlsSitAtTheFootToo() async throws {
        let duo = try await controls(barOnTheRight, size: open)
        XCTAssertEqual(duo["Lock Ovenlight"], circle(x: 881, y: 523))
        XCTAssertEqual(duo["More"], circle(x: 881, y: 583))
        XCTAssertEqual(try XCTUnwrap(duo["Below"]).minY + HomeGridLayout.topMargin, 40)
    }

    /// With the bar on the left, the controls go in it, mirrored.
    func testABarOnTheLeftMirrorsTheControls() async throws {
        let duo = try await controls(UIEdgeInsets(top: 0, left: 84, bottom: 34, right: 0), size: cover)
        XCTAssertEqual(duo["Lock Ovenlight"], circle(x: 26, y: 532))
        XCTAssertEqual(duo["More"], circle(x: 26, y: 592))
    }

    /// The cover on its side, where iOS hides the glyphs: Lock is level with the grid's first row
    /// of icons, at their size, and with the bar on the left, where the camera sits at its top,
    /// 21 under the camera. The camera is where the bar is in either direction of writing.
    func testOnItsSideTheControlsRiseToTheFirstRow() async throws {
        let sideways = CGSize(width: 678, height: 466)
        let onTheRight = UIEdgeInsets(top: 0, left: 0, bottom: 21, right: 84), onTheLeft = UIEdgeInsets(top: 0, left: 84, bottom: 21, right: 0)
        let right = try await controls(onTheRight, size: sideways, heightClass: .compact)
        XCTAssertEqual(right["Lock Ovenlight"], circle(x: 608, y: 50))
        XCTAssertEqual(right["More"], circle(x: 608, y: 110))
        let large = try await controls(onTheRight, size: sideways, heightClass: .compact, typeSize: .accessibility1)
        XCTAssertEqual(large["Lock Ovenlight"]?.minY, 54)
        let left = try await controls(onTheLeft, size: sideways, heightClass: .compact)
        XCTAssertEqual(left["Lock Ovenlight"], circle(x: 26, y: 87))
        XCTAssertEqual(left["More"], circle(x: 26, y: 147))
        let rightToLeft = try await controls(onTheLeft, size: sideways, heightClass: .compact, direction: .rightToLeft)
        XCTAssertEqual(rightToLeft["Lock Ovenlight"], circle(x: 26, y: 87))
    }

    /// The scroll view under the bar's controls doesn't take their taps.
    func testTheControlsInTheBarTakeTheirTaps() async throws {
        var under: [String: Bool] = [:]
        _ = try await frames(of: ["Lock Ovenlight", "More"], in: Stack(editing: false, showsLock: true, showsAddApp: false),
                                     insets: barOnTheRight, size: cover) { window, corner in
            // Each circle's centre.
            for (label, y) in [("Lock Ovenlight", 554.0), ("More", 614.0)] {
                var view = window.hitTest(CGPoint(x: 418 + corner.x, y: y + corner.y), with: nil)
                var scrolls = false
                while let v = view { if v is UIScrollView { scrolls = true }; view = v.superview }
                under[label] = scrolls
            }
        }
        XCTAssertEqual(under, ["Lock Ovenlight": false, "More": false], "a tap there goes to the scroll view")
    }

    /// While editing in the bar, Add App takes Lock's place and Done, a checkmark there, takes More's.
    func testEditingPutsAddAppAndDoneInTheBar() async throws {
        let duo = try await controls(barOnTheRight, size: cover, editing: true, showsAddApp: true)
        XCTAssertEqual(duo["Add App"], circle(x: 396, y: 532))
        XCTAssertEqual(duo["Done"], circle(x: 396, y: 592))
        XCTAssertNil(duo["Lock Ovenlight"])
        XCTAssertNil(duo["More"])
    }

    /// One control alone stands at the foot: More on the welcome, with nothing to lock, and Done
    /// editing a guest's apps, with no Add App.
    func testAControlAloneStandsAtTheFoot() async throws {
        let welcome = try await controls(barOnTheRight, size: cover, showsLock: false)
        XCTAssertEqual(welcome["More"], circle(x: 396, y: 592))
        XCTAssertNil(welcome["Lock Ovenlight"])
        let guest = try await controls(barOnTheRight, size: cover, editing: true)
        XCTAssertEqual(guest["Done"], circle(x: 396, y: 592))
        XCTAssertNil(guest["Add App"])
    }

    /// A keyboard, such as Rename's in its alert, leaves Lock and More where they stand: their foot
    /// is the screen's bottom safe area, not the keyboard's top. The same keyboard does lift what
    /// keeps to the safe area's foot.
    func testAKeyboardLeavesTheControlsInPlace() async throws {
        let duo = try await controls(barOnTheRight, size: cover, keyboard: true)
        XCTAssertEqual(duo["Lock Ovenlight"], circle(x: 396, y: 532))
        XCTAssertEqual(duo["More"], circle(x: 396, y: 592))
        let foot = try await frames(of: ["Foot"], in: Color.clear.overlay(alignment: .bottom) { Text("Foot") },
                                    insets: barOnTheRight, size: cover, keyboard: true)
        XCTAssertLessThan(try XCTUnwrap(foot["Foot"]).maxY, cover.height - barOnTheRight.bottom, "the keyboard lifts the safe area's foot")
    }

    /// Upright, the controls never reach into the status bar's glyphs, which iOS draws down from
    /// the bar's top and says nowhere where they end. On a Duo's cover with navigation running,
    /// the glyphs reach 199.0 pt down (the foot of the battery ring, under a taller island and a
    /// location arrow), and iOS starts its own bar buttons 19.0 pt under them: Lock's top is at
    /// least 218 on the cover and open, at every text size and while editing.
    func testTheControlsStayClearOfTheLongestGlyphs() async throws {
        let reach: CGFloat = 199 + 19
        for (size, typeSize, editing) in [(cover, DynamicTypeSize.large, false), (open, .large, false),
                                          (cover, .accessibility5, false), (open, .accessibility5, false),
                                          (cover, .large, true), (open, .large, true)] {
            let duo = try await controls(barOnTheRight, size: size, editing: editing, showsAddApp: true, typeSize: typeSize)
            let first = try XCTUnwrap(duo[editing ? "Add App" : "Lock Ovenlight"])
            XCTAssertGreaterThanOrEqual(first.minY, reach, "\(size) \(typeSize) \(editing)")
            XCTAssertLessThanOrEqual(try XCTUnwrap(duo[editing ? "Done" : "More"]).maxY, size.height - barOnTheRight.bottom, "\(size) \(typeSize) \(editing)")
        }
    }

    /// The status at the foot of the apps hides while editing, as the row's does.
    func testTheStatusAtTheFootHidesWhileEditing() async throws {
        let registry = AppRegistry(directory: FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString),
                                   session: { _ in nil })
        func foot(editing: Bool) async throws -> CGRect? {
            let grid = HomeScreenGrid(apps: [], ownerEnabled: false, isEditing: .constant(editing), isOffline: { _ in false },
                                      copyMade: { _ in nil }, open: { _ in }, move: { _, _ in }, remove: { _ in }, addApp: {},
                                      refresh: {}) { _ in EmptyView() } preview: { _ in EmptyView() } header: { EmptyView() } footer: { Text("Offline") }
            return try await frames(of: ["Offline"], in: grid.environmentObject(registry), insets: barOnTheRight, size: cover)["Offline"]
        }
        let shown = try await foot(editing: false), editing = try await foot(editing: true)
        XCTAssertNotNil(shown)
        XCTAssertNil(editing)
    }

    /// The status at the foot of the apps pads itself: it insets them by nothing while it shows
    /// nothing, and by the pill and the 8 under it while it shows.
    func testTheStatusAtTheFootInsetsNothingWhileItShowsNothing() async throws {
        let size = CGSize(width: 380, height: 338)
        func foot(_ pill: TailnetStatusPill) async throws -> CGFloat? {
            let content = VStack {
                Spacer()
                Text("Foot")
            }
            .statusAtFoot { pill }
            return try await frames(of: ["Foot"], in: content, insets: .zero, size: size)["Foot"]?.maxY
        }
        let nothing = try await foot(TailnetStatusPill(state: .ready, footing: 8) {})
        XCTAssertEqual(nothing, size.height)
        let offline = try await foot(TailnetStatusPill(state: .ready, offline: true, footing: 8) {})
        XCTAssertEqual(offline, size.height - 34 - 8)
    }
}
