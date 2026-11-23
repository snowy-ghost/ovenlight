import notify
import Network
import os
import XCTest

/// The open app's way home, end to end, on iOS 26 without Reduce Motion, where the cover
/// follows the finger: an app in the launcher, served from this test, opens with its chrome
/// tucked away. Pulling down on the page brings the chrome out and stays in the app, a tap on
/// the handle brings it out, and pulling down on All Apps or the handle goes back to the
/// launcher (`PullsDown`), a flick included. While the placeholder covers a page that hasn't
/// finished loading, VoiceOver can't reach the page.
final class PullHomeTests: XCTestCase {
    private let appName = "Pull Home"
    private var server: NWListener?
    /// With `holding`, the page's answer stays open after its first words, so the page has
    /// committed but not finished until `release`.
    private let answers = OSAllocatedUnfairLock(initialState: (holding: false, open: [NWConnection]()))
    private var app: XCUIApplication!

    override func setUp() async throws {
        continueAfterFailure = false
        let port = try await serve()
        try await MainActor.run {
            app = XCUIApplication()
            try seed(port: port)
        }
        // Face ID, enrolled, so the lock a launch over saved apps brings takes a match.
        var token: Int32 = 0
        notify_register_check("com.apple.BiometricKit.enrollmentChanged", &token)
        notify_set_state(token, 1)
        notify_post("com.apple.BiometricKit.enrollmentChanged")
        notify_cancel(token)
    }

    override func tearDown() async throws {
        release()
        server?.cancel()
        await MainActor.run { app?.terminate() }
    }

    @MainActor
    func testThePageKeepsItsPullsAndTheChromeGoesHome() throws {
        // The cover's own pull, with nothing to catch one it lets go (`PullsDown.LetGo`). Its
        // pulls go slowly, so the first move the app sees stays short of a flick's even on a
        // busy simulator.
        app.launchArguments = ["-withoutLetGo", "YES"]
        unlock()
        let icon = self.icon, handle = app.buttons["Show App Menu"], allApps = app.buttons["All Apps"]
        let page = app.webViews.firstMatch

        open(icon)
        XCTAssert(handle.waitForExistence(timeout: 10), "the chrome didn't stay tucked away")
        // The first open's tip points at the handle, on a new install, with the chrome tucked.
        // Its close button closes it for good.
        if app.staticTexts["Your Apps Are Up Here"].waitForExistence(timeout: 5) {
            XCTAssertTrue(handle.exists, "the tip brought the chrome out")
            app.buttons["Close"].firstMatch.tap()
            XCTAssertTrue(app.staticTexts["Your Apps Are Up Here"].waitForNonExistence(timeout: 5), "the tip's close button didn't close it")
        }
        pullDown(page)
        XCTAssert(allApps.waitForExistence(timeout: 5), "a pull at the top of the page didn't bring the chrome out")
        XCTAssertFalse(icon.isHittable, "a pull on the page went home")
        pullDown(allApps, velocity: .slow)
        XCTAssert(isHome(), "pulling down on All Apps didn't go home")

        open(icon)
        XCTAssert(handle.waitForExistence(timeout: 10), "the chrome didn't tuck away")
        handle.tap()
        XCTAssert(allApps.waitForExistence(timeout: 5), "a tap on the handle didn't bring the chrome out")
        // A touch below the middle: XCUITest's tap on the web view element doesn't reach the page.
        page.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.6)).tap()
        XCTAssert(handle.waitForExistence(timeout: 5), "a touch on the page didn't tuck the chrome away")
        pullDown(handle, velocity: .slow)
        XCTAssert(isHome(), "pulling down on the handle didn't go home")

        // A flick goes too far by the first move the app sees for the cover's own pull to start,
        // and `LetGo` takes it home.
        app.terminate()
        app.launchArguments = []
        unlock()
        open(icon)
        XCTAssert(handle.waitForExistence(timeout: 10), "the chrome didn't tuck away")
        pullDown(handle, velocity: 3000)
        XCTAssert(isHome(), "a flick down on the handle didn't go home")
    }

    /// A page that has committed but not finished loading sits under the opaque placeholder:
    /// VoiceOver, which reads the accessibility tree whatever covers it, must not reach it.
    @MainActor
    func testACoveredPageIsHiddenFromAccessibility() throws {
        answers.withLock { $0.holding = true }
        unlock()
        icon.tap()
        let placeholder = app.descendants(matching: .any)["Connecting to \(appName)…"]
        XCTAssert(placeholder.waitForExistence(timeout: 10), "the placeholder didn't show")
        // Long enough for the page's first words to commit under it.
        XCTAssertTrue(waitUntil(5) { self.answers.withLock { $0.open.count } > 0 }, "the page wasn't asked for")
        Thread.sleep(forTimeInterval: 1)
        XCTAssertFalse(app.webViews.firstMatch.exists, "VoiceOver reaches the page under the placeholder")
        release()
        XCTAssert(app.webViews.firstMatch.waitForExistence(timeout: 10), "the page isn't reachable once it shows")
        XCTAssert(placeholder.waitForNonExistence(timeout: 5), "the placeholder stayed")
    }

    /// The warning under the invite field is about the text it was shown for: it goes as the
    /// text changes, not when Continue succeeds.
    @MainActor
    func testTheWarningGoesWhenTheLinkChanges() throws {
        unlock()
        app.buttons["More"].tap()
        app.buttons["Join with Invite"].tap()
        let field = app.textFields["Invite Link"]
        XCTAssert(field.waitForExistence(timeout: 10), "the invite sheet didn't open")
        let next = app.navigationBars.buttons["Continue"]
        XCTAssertTrue(next.exists && !next.isEnabled, "Continue isn't the bar's verb, waiting for a link")
        XCTAssertTrue(app.navigationBars.buttons["Cancel"].exists, "no Cancel at the bar's start")
        field.tap()
        field.typeText("https://ovenlight.app/support")
        XCTAssertTrue(next.isEnabled, "Continue stayed off with a link typed")
        next.tap()
        let warning = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'This isn'")).firstMatch
        XCTAssert(warning.waitForExistence(timeout: 5), "no warning for a link that isn't an invite")
        field.tap()
        field.typeText("/more")
        XCTAssert(warning.waitForNonExistence(timeout: 5), "the warning stayed under a changed link")
        // Return submits too.
        field.typeText("\n")
        XCTAssert(warning.waitForExistence(timeout: 5), "Return didn't submit the link")
    }

    private func waitUntil(_ seconds: TimeInterval, _ done: () -> Bool) -> Bool {
        let end = Date.now.addingTimeInterval(seconds)
        while !done() { if Date.now > end { return false }; Thread.sleep(forTimeInterval: 0.1) }
        return true
    }

    /// Ends the answers held open, which finishes the page.
    private func release() {
        answers.withLock { state in
            state.open.forEach { $0.cancel() }
            state.open = []
            state.holding = false
        }
    }

    private var icon: XCUIElement { app.buttons[appName] }

    /// Launches Ovenlight and gets past its lock, to the launcher.
    @MainActor
    private func unlock() {
        app.launch()
        let locked = app.otherElements["Ovenlight is locked"]
        let icon = self.icon
        let asks = XCUIApplication(bundleIdentifier: "com.apple.springboard").alerts
        // The lock comes up as the launch settles: until then, neither it nor the launcher shows.
        // A new install's ask to send notifications can come first, and covers both.
        let opened = waitUntil(10) {
            if asks.firstMatch.exists { asks.firstMatch.buttons["Allow"].tap() }
            return locked.exists || icon.isHittable
        }
        XCTAssertTrue(opened, "Ovenlight didn't open")
        for _ in 0..<10 where locked.exists {
            notify_post("com.apple.BiometricKit_Sim.pearl.match")
            if locked.waitForNonExistence(timeout: 2) { break }
            // A new install asks to send notifications as it opens, which takes the launch's
            // Face ID away: once the ask is answered, the lock's button asks for Face ID again.
            if asks.firstMatch.exists { asks.firstMatch.buttons["Allow"].tap() } else { app.buttons["Unlock with Face ID"].tap() }
        }
        XCTAssertFalse(locked.exists, "Face ID didn't unlock Ovenlight")
    }

    @MainActor
    private func open(_ icon: XCUIElement) {
        XCTAssert(icon.waitForExistence(timeout: 10), "the app isn't in the launcher")
        icon.tap()
        XCTAssert(app.webViews.firstMatch.waitForExistence(timeout: 10), "the app didn't open")
    }

    @MainActor
    private func pullDown(_ element: XCUIElement, velocity: XCUIGestureVelocity = .fast) {
        let start = element.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: 400)),
                    withVelocity: velocity, thenHoldForDuration: 0)
    }

    /// Whether the open app's chrome goes, leaving the launcher.
    @MainActor
    private func isHome() -> Bool {
        let chrome = ["Show App Menu", "All Apps"].map {
            XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: app.buttons[$0])
        }
        return XCTWaiter().wait(for: chrome, timeout: 5) == .completed && app.buttons[appName].isHittable
    }

    /// A page on this Mac's loopback, which debug builds open directly.
    private func serve() async throws -> UInt16 {
        let listener = try NWListener(using: .tcp, on: .any)
        let answers = self.answers
        let page = Data("""
            HTTP/1.1 200 OK\r
            Content-Type: text/html\r
            Connection: close\r
            \r
            <!doctype html><meta name="viewport" content="width=device-width"><title>Pull Home</title><p>Pull Home</p>
            """.utf8)
        listener.newConnectionHandler = { connection in
            connection.start(queue: .global())
            connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { _, _, _, _ in
                let holding = answers.withLock { state in
                    if state.holding { state.open.append(connection) }
                    return state.holding
                }
                if holding {
                    connection.send(content: page, isComplete: false, completion: .contentProcessed { _ in })
                } else {
                    connection.send(content: page, completion: .contentProcessed { _ in connection.cancel() })
                }
            }
        }
        server = listener
        return try await withCheckedThrowingContinuation { done in
            listener.stateUpdateHandler = { state in
                switch state {
                case .ready: done.resume(returning: listener.port!.rawValue)
                case .failed(let error): done.resume(throwing: error)
                default: break
                }
            }
            listener.start(queue: .global())
        }
    }

    /// Writes the launcher's one app into Ovenlight's container, beside this runner's own in
    /// the simulator. xcodebuild installs Ovenlight at its first launch, which then finds no
    /// saved apps, so this launches it once first if need be.
    @MainActor
    private func seed(port: UInt16) throws {
        try saveApps([[
            "id": UUID().uuidString, "name": appName, "startURL": "http://localhost:\(port)/",
            "dataStoreID": UUID().uuidString, "discovered": false, "isNew": false,
        ]], for: app)
    }
}

/// Writes the launcher's apps into Ovenlight's container, beside this runner's own in the
/// simulator, with no guest memberships, and with `signedIn` the owner's node's saved state
/// as a login leaves it, else none. xcodebuild installs Ovenlight at its first launch, which
/// then finds no saved apps, so this launches it once first if need be.
@MainActor
private func saveApps(_ apps: [[String: Any]], for app: XCUIApplication, signedIn: Bool = false) throws {
    let files = FileManager.default
    func container() throws -> URL? {
        let containers = URL(fileURLWithPath: NSHomeDirectory()).deletingLastPathComponent()
        return try files.contentsOfDirectory(at: containers, includingPropertiesForKeys: nil).first {
            let metadata = NSDictionary(contentsOf: $0.appendingPathComponent(".com.apple.mobile_container_manager.metadata.plist"))
            return metadata?["MCMMetadataIdentifier"] as? String == "com.snowyghost.ovenlight"
        }
    }
    if try container() == nil {
        app.launch()
        app.terminate()
    }
    let saved = try XCTUnwrap(try container(), "Ovenlight isn't installed")
        .appendingPathComponent("Library/Application Support/Ovenlight")
    try files.createDirectory(at: saved, withIntermediateDirectories: true)
    try JSONSerialization.data(withJSONObject: apps).write(to: saved.appendingPathComponent("apps.json"))
    try Data("[]".utf8).write(to: saved.appendingPathComponent("memberships.json"))
    let owner = saved.appendingPathComponent("tailscale/owner")
    try? files.removeItem(at: owner)
    guard signedIn else { return }
    try files.createDirectory(at: owner, withIntermediateDirectories: true)
    // Tailscale's profiles, none of them current: past the machine key, so a login.
    try Data(#"{"_profiles":"e30="}"#.utf8).write(to: owner.appendingPathComponent("tailscaled.state"))
}

/// Set Up My Computer, end to end: from the welcome screen, below Join with Invite, the sheet
/// opens, Copy says it copied (what it puts there is a unit test's), and Close comes back to the
/// welcome screen as it was. With owner mode on, an app found while the sheet is open turns row 3 into Open.
final class SetUpComputerUITests: XCTestCase {
    private var app: XCUIApplication!
    private let ownerOn = ["-ownTailnetEnabled", "YES", "-controlURL", "http://127.0.0.1:9"]

    override func setUp() async throws {
        continueAfterFailure = false
        await MainActor.run { app = XCUIApplication() }
        // Face ID, enrolled, so the lock a launch over saved apps brings takes a match.
        var token: Int32 = 0
        notify_register_check("com.apple.BiometricKit.enrollmentChanged", &token)
        notify_set_state(token, 1)
        notify_post("com.apple.BiometricKit.enrollmentChanged")
        notify_cancel(token)
    }

    override func tearDown() async throws {
        await MainActor.run { app?.terminate() }
    }

    /// Launches Ovenlight over `apps`, past a new install's ask to send notifications and the
    /// lock, until `shown` shows. `ownerOn` launches over a saved sign-in, without which a
    /// launch turns owner mode off (`NodeManager.savedOwnerMode`).
    @MainActor
    private func launch(_ arguments: [String], apps: [[String: Any]] = [], until shown: XCUIElement) throws {
        try saveApps(apps, for: app, signedIn: arguments.starts(with: ownerOn))
        app.launchArguments = arguments
        app.launch()
        let asks = XCUIApplication(bundleIdentifier: "com.apple.springboard").alerts
        let locked = app.otherElements["Ovenlight is locked"]
        for _ in 0..<40 where !shown.exists {
            if asks.firstMatch.exists {
                asks.firstMatch.buttons["Allow"].tap()
            } else if locked.exists {
                notify_post("com.apple.BiometricKit_Sim.pearl.match")
                // An ask answered meanwhile took the launch's Face ID away: the button asks again.
                if !locked.waitForNonExistence(timeout: 2), app.buttons["Unlock with Face ID"].exists {
                    app.buttons["Unlock with Face ID"].tap()
                }
            }
            _ = shown.waitForExistence(timeout: 0.5)
        }
        XCTAssert(shown.exists, "\(shown) didn't show")
    }

    @MainActor
    func testSetUpMyComputerOpensFromTheWelcomeAndCloses() throws {
        let title = app.staticTexts["Welcome to Ovenlight"]
        try launch(["-ownTailnetEnabled", "NO"], until: title)
        let join = app.buttons["Join with Invite"], setUp = app.buttons["How to set up your computer"]
        XCTAssertLessThan(join.frame.minY, app.buttons["Connect My Computer"].frame.minY)
        XCTAssertLessThan(app.buttons["Connect My Computer"].frame.minY, setUp.frame.minY, "Join with Invite isn't first")
        XCTAssertFalse(app.buttons["Use My Own Computers"].exists, "the welcome names the step, not the mode")

        setUp.tap()
        XCTAssert(app.staticTexts["Set Up Your Computer"].waitForExistence(timeout: 5), "the sheet didn't open")
        app.buttons["Copy Address"].tap()
        XCTAssert(app.buttons["Copied"].waitForExistence(timeout: 2), "Copy didn't say so")
        app.buttons["Done"].tap()
        XCTAssert(title.waitForExistence(timeout: 5), "Done didn't come back to the welcome screen")
        XCTAssertLessThan(join.frame.minY, setUp.frame.minY)
    }

    /// Connect My Computer in one tap: it works in place on the welcome screen, with Join with
    /// Invite still live and Cancel where the link was, then gives up with Try Again; Cancel
    /// puts the screen back as it was. The refused control address keeps Tailscale's page away
    /// (the page itself shows only against real control).
    @MainActor
    func testConnectMyComputerWorksInPlaceAndCancelGoesBack() throws {
        let title = app.staticTexts["Welcome to Ovenlight"]
        try launch(["-ownTailnetEnabled", "NO", "-controlURL", "http://127.0.0.1:9"], until: title)
        let connect = app.buttons["Connect My Computer"], join = app.buttons["Join with Invite"], how = app.buttons["How to set up your computer"]
        let working = app.buttons["Opening Tailscale…"], tryAgain = app.buttons["Try Again"], cancel = app.buttons["Cancel"]
        connect.tap()
        XCTAssert(working.waitForExistence(timeout: 3) || tryAgain.exists, "the button didn't start working")
        XCTAssert(cancel.exists, "Cancel didn't take the link's place")
        XCTAssertFalse(how.exists)
        XCTAssert(title.exists && join.isHittable, "the welcome left, or Join with Invite went dead")
        XCTAssert(tryAgain.waitForExistence(timeout: 40), "it never gave up")
        XCTAssert(app.staticTexts["Couldn’t reach Tailscale. Check your connection."].exists)
        cancel.tap()
        XCTAssert(connect.waitForExistence(timeout: 5) && how.waitForExistence(timeout: 5), "Cancel didn't put the screen back")
        XCTAssertFalse(cancel.exists)
        XCTAssert(title.exists, "Cancel left owner mode on")
    }

    /// The moment row 3 turns: the sheet is open when discovery finds Chores (DEBUG's `-arriveApp`,
    /// two seconds in, through the same merge), and all three steps read as done. The node isn't
    /// signed in, and can't be asked to: a sign-in or approval comes only as an answer from the
    /// control server, and `ownerOn`'s address refuses every connection. So the node gets no
    /// further than starting or failing, both of which an arrival ranks ahead of (`SetUpStatus.of`).
    @MainActor
    func testSetUpMyComputerShowsTheAppThatArrived() throws {
        let sheet = app.staticTexts["Set Up Your Computer"]
        try launch(ownerOn + ["-setUpComputer", "YES", "-arriveApp", "Chores"], until: sheet)
        // Words only: Open Chores sits below the steps, so the row holds no button.
        let row = app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH %@ AND label ENDSWITH %@", "Step 3, done",
                                                                       "Chores is on your phone")).firstMatch
        XCTAssert(row.waitForExistence(timeout: 10), "row 3 didn't turn to the app that arrived")
        XCTAssert(app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH %@", "Step 1, done")).firstMatch.exists,
                  "row 1 doesn't read as done")
        app.buttons["Open Chores"].tap()
        XCTAssert(app.descendants(matching: .any)["Connecting to Chores…"].waitForExistence(timeout: 5), "Open Chores didn't open it")
        XCTAssertFalse(sheet.exists, "the sheet stayed over the app")
    }

    /// A tile's menu keeps its order: Open, Rename, Refresh Icon, then sharing, then Edit
    /// Apps, then Clear App Data and Remove App.
    @MainActor
    func testATilesMenuKeepsItsOrder() throws {
        func found(_ name: String, _ host: String) -> [String: Any] {
            ["id": UUID().uuidString, "name": name, "startURL": "https://\(host).tail0000.ts.net/",
             "dataStoreID": UUID().uuidString, "discovered": true, "isNew": false]
        }
        // The sharing fixture's computer: Book Club shareable, with people.
        let book = app.buttons["Book Club"]
        try launch(ownerOn + ["-sharingFixture", "YES"], apps: [found("Book Club", "book-club"), found("Budget", "budget")], until: book)
        book.press(forDuration: 1.2)
        XCTAssert(app.buttons["Remove App"].waitForExistence(timeout: 5), "no menu")
        let order = ["Open", "Rename", "Refresh Icon", "Share…", "People", "Edit Apps", "Clear App Data", "Remove App"]
        let items = order.map { app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", $0)).firstMatch }
        for (label, item) in zip(order, items) { XCTAssertTrue(item.waitForExistence(timeout: 5), "no \(label)") }
        let tops = zip(order, items).filter { $0.1.exists }.map { ($0.0, $0.1.frame.minY) }
        for (above, below) in zip(tops, tops.dropFirst()) {
            XCTAssertLessThan(above.1, below.1, "\(above.0) isn't above \(below.0)")
        }
    }

    /// Budget, which the sharing fixture's computer reports as not shareable: its Share is
    /// enabled and opens the one command, and Copy Command says it copied.
    @MainActor
    func testShareOnAnAppThatIsntShareableOpensTheCommand() throws {
        func found(_ name: String, _ host: String) -> [String: Any] {
            ["id": UUID().uuidString, "name": name, "startURL": "https://\(host).tail0000.ts.net/",
             "dataStoreID": UUID().uuidString, "discovered": true, "isNew": false]
        }
        let budget = app.buttons["Budget"]
        try launch(ownerOn + ["-sharingFixture", "YES"], apps: [found("Book Club", "book-club"), found("Budget", "budget")], until: budget)
        budget.press(forDuration: 1.2)
        let share = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Share…")).firstMatch
        XCTAssert(share.waitForExistence(timeout: 5), "no Share in Budget's menu")
        XCTAssert(share.isEnabled, "Share is disabled")
        share.tap()
        XCTAssert(app.descendants(matching: .any)["Share Budget"].waitForExistence(timeout: 5), "the share sheet didn't open")
        XCTAssert(app.staticTexts["ovenlight share budget"].exists, "the sheet doesn't name the command")
        app.buttons["Copy Command"].tap()
        // At once: the label turns back two seconds after the tap, and a wait checks once a second.
        XCTAssert(app.buttons["Copied"].exists, "Copy Command didn't say so")
    }
}
