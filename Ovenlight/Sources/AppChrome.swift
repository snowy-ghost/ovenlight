import SwiftUI
import TipKit
import WebKit

/// What the chrome can do for the open app.
struct AppChromeActions {
    var home: () -> Void
    var reload: () -> Void
    /// The owner's own shareable apps only: invite someone to this app.
    var share: (() -> Void)?
    /// Apps served by an Ovenlight connector: a note and a screenshot to whoever runs it.
    var sendFeedback: (() -> Void)?
    /// Why Send Feedback can't be sent now, shown in its place, as over a copy.
    var sendFeedbackUnavailable: String? = nil
    /// Every app: an email to the team behind Ovenlight.
    var reportProblem: () -> Void
    /// Apps someone shared: leave all of that person's apps.
    var leave: (owner: String, action: () -> Void)?
    var lock: () -> Void
    /// While the chrome has a label (`AppChrome.label`): what it means, and Try Again.
    var aboutLabel: () -> Void = {}
    /// Apps served by an Ovenlight connector: whether this iPhone takes the app's
    /// notifications (Pilot Light), whether iOS Settings has them off for all of Ovenlight,
    /// and the switch.
    var notifications: (isOn: Bool, offInSettings: Bool, set: (Bool) -> Void)? = nil
}

/// The open app's only native chrome: a small glass capsule at the top with the way home
/// and the app's menu. An app opens with it tucked up under the status bar, leaving a small
/// handle in the band at the top. Tapping the handle or pulling down at the top of the page
/// brings it back; scrolling down or touching the page hides it again. Pulling down on the
/// handle or All Apps goes back to the launcher. With VoiceOver on it stays put. Once a page
/// has loaded, a one-time tip points at the tucked handle (`showsTip`).
struct AppChrome: View {
    /// The handle's height, where the band at the top of the open app (`AppPage`) holds it
    /// below the top safe area.
    static let handleHeight: CGFloat = 20
    /// How far the handle's touch target reaches into the page below the band (`ChromeHandle`).
    static let handleReach: CGFloat = 28
    /// The classic status bar's height. iOS keeps this much of the screen's top for the status
    /// bar's taps, which scroll the page to the top, even where the bar runs down a side (the
    /// iPhone Duo's), so the handle can't sit there.
    static let statusBarTaps: CGFloat = 20

    /// How far below the top safe area a control at the top of the screen starts. Where the
    /// status bar runs down a side, the screen has no top safe area, but iOS still takes the
    /// taps in its top `statusBarTaps`, so the control starts below them; anywhere else, nothing.
    static func belowStatusBarTaps(_ insets: EdgeInsets) -> CGFloat {
        insets.statusBarEdge != nil ? statusBarTaps : 0
    }
    /// How far below the top the status bar keeps the handle starts beside a bar down one side,
    /// with no top safe area to keep it from the screen's edge: a pull on the handle starts
    /// clear of the system's own pull from that edge.
    static let handleClearance: CGFloat = 16

    /// How far the band reaches below the top safe area. Under a status bar with an island or
    /// a notch, the handle fits in the bar's area below it, so the page starts right under the
    /// bar. A copy's tag doesn't fit there, and the band grows as the copy opens (`isCopy`),
    /// behind the placeholder, so the copy's page loads at its height.
    /// A live page never moves: its calls' tag hangs in the strip the handle reaches into
    /// (`ChromeHandle`). Beside a status bar down one side, the band holds the handle below
    /// the top the status bar keeps and `handleClearance`. With VoiceOver on, the pill is
    /// always out over the page's top, so the band holds the handle's height there too, and
    /// the page starts below it.
    static func bandBelowSafeArea(_ insets: EdgeInsets, isCopy: Bool, voiceOver: Bool) -> CGFloat {
        if insets.statusBarEdge != nil { return belowStatusBarTaps(insets) + handleClearance + handleHeight }
        return insets.top > statusBarTaps && !isCopy && !voiceOver ? 0 : handleHeight
    }

    let app: WebApp
    let icon: UIImage?
    let webView: WKWebView
    /// The page shows, and the screen over it has finished fading (`LaunchCover.faded`): the tip
    /// comes in over the page it points at, not over the screen leaving it.
    let isLoaded: Bool
    /// Can't Open or the node's screen is over the loaded page.
    let isCovered: Bool
    /// The color under the handle, which takes the tone that reads on it.
    let header: Color
    let actions: AppChromeActions
    /// What the chrome says of a copy on screen, or of a live page's calls that can't reach
    /// its computer.
    var label: CopyLabel?
    /// `bandBelowSafeArea`, for the handle.
    let band: CGFloat
    /// `belowStatusBarTaps`, for the pill.
    let belowStatusBarTaps: CGFloat
    /// Whether the one-time tip about the handle may show over this app. Off over a trial
    /// server's, whose page the tip would cover as it opens: the tip stays due for the next app.
    let teachesHandle: Bool

    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// Tucked away from the start, and never out on its own.
    @State private var isShown = false
    @State private var tipDue = ChromeTip().shouldDisplay
    /// A touch on the page put the tip away for this open: it stays due for the next.
    @State private var tipAway = false
    @State private var revealCount = 0
    private let tip = ChromeTip()

    var body: some View {
        VStack {
            if isShown || voiceOver {
                pill
                    // Under an island, level with the launcher's corner controls. Beside a status
                    // bar down one side, just below the top it keeps.
                    .padding(.top, 4 + belowStatusBarTaps)
                    .transition(reduceMotion
                                ? .opacity
                                : .move(edge: .top).combined(with: .opacity).combined(with: .scale(scale: 0.6, anchor: .top)))
            }
            Spacer(minLength: 0)
        }
        .frame(maxWidth: .infinity)
        .overlay(alignment: .top) {
            ZStack(alignment: .top) {
                if !isShown && !voiceOver {
                    ChromeHandle(header: header, band: band, tag: label) { reveal() }
                        .transition(.opacity)
                        .modifier(PullsDown(back: actions.home))
                        // Over the tip, whose top reaches into the strip the handle takes
                        // touches in: a tap there is still the handle's.
                        .zIndex(1)
                }
                // Inline under the handle, not a popover: a popover would take the tap meant for
                // the handle. Centered as the handle is, its arrow points up at the handle's middle.
                if Self.showsTip(due: tipDue, away: tipAway, teaches: teachesHandle, loaded: isLoaded, covered: isCovered,
                                tucked: !isShown, voiceOver: voiceOver) {
                    // It doesn't scroll on its own: at the largest sizes, in landscape, the tip
                    // would lose its last lines.
                    ViewThatFits(in: .vertical) {
                        TipView(tip, arrowEdge: .top)
                        ScrollView { TipView(tip, arrowEdge: .top) }
                    }
                    // Raised off any page, light or dark, its arrow included.
                    .tipBackground(Color(uiColor: .tertiarySystemBackground))
                    .compositingGroup()
                    .shadow(color: .black.opacity(0.18), radius: 12, y: 4)
                    .frame(maxWidth: 360)
                    .padding(.horizontal, 16)
                    .padding(.top, Self.tipTop(band: band, tagged: label != nil))
                    .transition(.opacity)
                }
            }
        }
        // The cover's pull starts only on the chrome (`PullsDown`). Where it fades instead, the
        // cover's own pulls stay off.
        .interactiveDismissDisabled(PullsDown.fades(reduceMotion: reduceMotion))
        .background(
            WebViewObserver(webView: webView,
                            gates: !PullsDown.fades(reduceMotion: reduceMotion),
                            onPull: { reveal(haptic: false) },
                            onScrollDown: { hide() },
                            onTouch: { hide() },
                            onTouchDown: { tipAway = true })
        )
        .sensoryFeedback(.impact(weight: .light), trigger: revealCount)
        .task {
            for await status in tip.statusUpdates { tipDue = Self.isDue(status) }
        }
    }

    /// The handle's tip shows over an app that teaches it, only over its loaded page itself,
    /// not Can't Open or the node's screen, while the chrome is tucked and VoiceOver is off, so
    /// there's a handle to point at, until a touch on the page puts it away for this open.
    static func showsTip(due: Bool, away: Bool, teaches: Bool, loaded: Bool, covered: Bool, tucked: Bool, voiceOver: Bool) -> Bool {
        due && !away && teaches && loaded && !covered && tucked && !voiceOver
    }

    /// How far the tip's arrow points below the bottom of what the handle shows.
    static let tipGap: CGFloat = 4

    /// Where the tip's arrow points, below the top safe area: `tipGap` under what the handle
    /// shows (`ChromeHandle`). That's its mark, 5 tall, 3 above the foot of the island's or
    /// notch's area or centered in the band, or its 20 tall tag, hanging below that area or
    /// filling the band's foot.
    static func tipTop(band: CGFloat, tagged: Bool) -> CGFloat {
        let shown: CGFloat = switch (band == 0, tagged) {
        case (true, false): -3
        case (true, true): handleHeight
        case (false, false): band - handleHeight / 2 + 2.5
        case (false, true): band
        }
        return shown + tipGap
    }

    /// What the status bar and the handle's mark sit on: the band, or the opaque screen over the
    /// page (Can't Open, Can't Reach, the connecting screen), which covers the band too.
    static func underBar(band: Color, opaqueCover: Bool) -> Color {
        opaqueCover ? Color(.systemBackground) : band
    }

    /// The band's or the side's color: the page's once the page shows, and before that the system
    /// background, whatever WebKit reports for a view with no page yet, as under the node's card.
    static func bandColor(page: UIColor?, pageShows: Bool) -> Color {
        Color(uiColor: (pageShows ? page : nil) ?? .systemBackground)
    }

    /// The handle's mark on what it sits on (`underBar`).
    static func mark(on color: Color, in environment: EnvironmentValues) -> Color {
        color.isLight(in: environment) ? .black : .white
    }

    static func isDue(_ status: Tips.Status) -> Bool {
        if case .available = status { true } else { false }
    }

    /// What closes the tip for good as the chrome comes out: the handle's tap, which is what
    /// it teaches. A pull takes it away with the chrome out and leaves it due. Its own close
    /// button closes it too (`TipView`).
    static func closesTip(handleTap: Bool) -> Tips.InvalidationReason? {
        handleTap ? .actionPerformed : nil
    }

    private var pill: some View {
        HStack(spacing: 0) {
            Button(action: actions.home) {
                Image(systemName: "square.grid.2x2")
                    .font(.system(size: 16, weight: .semibold))
                    .frame(width: 46, height: 44)
                    .contentShape(Rectangle())
            }
            .accessibilityLabel("All Apps")
            .accessibilityShowsLargeContentViewer { Label("All Apps", systemImage: "square.grid.2x2") }
            .modifier(PullsDown(back: actions.home))

            Divider().frame(height: 18)

            Menu {
                Section {
                    Button(action: actions.reload) { Label("Reload", systemImage: "arrow.clockwise") }
                }
                Section {
                    if let share = actions.share {
                        Button(action: share) { Label("Share…", systemImage: "square.and.arrow.up") }
                    }
                    let feedback = app.sharedBy.map { "Send Feedback to \($0)" } ?? "Send Feedback"
                    if let sendFeedback = actions.sendFeedback {
                        // A guest's feedback goes to the owner; Report a Problem goes to Ovenlight.
                        Button(action: sendFeedback) { Label(feedback, systemImage: "exclamationmark.bubble") }
                    } else if let why = actions.sendFeedbackUnavailable {
                        Button {} label: {
                            Label { Text(feedback); Text(why) } icon: { Image(systemName: "exclamationmark.bubble") }
                        }
                        .disabled(true)
                    }
                    if let notifications = actions.notifications {
                        if notifications.offInSettings {
                            // Off for all of Ovenlight in iOS Settings, which alone turns it on: the row opens them.
                            Button {
                                if let url = URL(string: UIApplication.openNotificationSettingsURLString) { UIApplication.shared.open(url) }
                            } label: {
                                Label { Text("Notifications"); Text(PilotLightCopy.offInSettings) } icon: { Image(systemName: "bell") }
                            }
                        } else {
                            Toggle(isOn: Binding(get: { notifications.isOn }, set: notifications.set)) {
                                Label("Notifications", systemImage: "bell")
                            }
                        }
                    }
                    Button(action: actions.reportProblem) { Label(ConnectionCopy.reportProblem, systemImage: "flag") }
                    if let leave = actions.leave {
                        Button(role: .destructive, action: leave.action) {
                            Label(ConnectionCopy.leaveApps(leave.owner), systemImage: "rectangle.portrait.and.arrow.right")
                        }
                    }
                }
                Section {
                    Button(action: actions.lock) { Label("Lock Ovenlight", systemImage: "lock") }
                }
            } label: {
                // Beside a label, the icon alone: the capsule has no room for the name.
                HStack(spacing: 7) {
                    AppIconView(app: app, image: icon, size: 22)
                    if label == nil {
                        Text(app.name)
                            .font(.subheadline.weight(.semibold))
                            .lineLimit(1)
                    }
                    Image(systemName: "chevron.down")
                        .font(.system(size: 11, weight: .bold))
                        .foregroundStyle(.secondary)
                }
                .padding(.leading, 10)
                .padding(.trailing, 14)
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
            .accessibilityLabel("\(app.name) options")
            // The name alone: the viewer would draw the app's icon as a flat silhouette.
            .accessibilityShowsLargeContentViewer { Text(app.name) }

            if let label {
                Divider().frame(height: 18)
                CopyLabelButton(label: label, action: actions.aboutLabel)
            }
        }
        .foregroundStyle(.primary)
        .ovenlightGlass(in: Capsule(), interactive: true)
        // Stops growing where the system's bars do.
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .frame(maxWidth: 320)
    }

    /// `haptic` for the handle's tap, not a pull.
    private func reveal(haptic: Bool = true) {
        if !isShown {
            withAnimation(.spring(duration: 0.35, bounce: 0.2)) { isShown = true }
            if haptic { revealCount += 1 }
        }
        if teachesHandle, let reason = Self.closesTip(handleTap: haptic) { tip.invalidate(reason: reason) }
    }

    private func hide() {
        guard isShown else { return }
        withAnimation(.spring(duration: 0.3, bounce: 0)) { isShown = false }
    }
}

/// Teaches, once, what the tucked handle does. Never with VoiceOver on, where the bar stays put.
struct ChromeTip: Tip {
    var title: Text { Text("Your Apps Are Up Here") }
    var message: Text? { Text("Tap here to switch apps or open this app’s menu.") }
    var image: Image? { Image(systemName: "hand.tap") }
}

/// What stays of the chrome while it's tucked away: a small handle at the top center, at the
/// foot of the band, its whole width taking the tap. It works on any page, however the page
/// scrolls. With a label, the handle is the label's tag.
///
/// The status bar takes the taps on it (to scroll the page to the top), up to the handle's
/// mark under an island, and a pull from the screen's top edge opens Notification Center, so
/// the handle also takes touches a little way into the page, 120 wide, leaving the rest of the
/// page's top row its own (`AppChrome.handleReach`). That strip always shows, so the handle
/// takes a touch at least 44 points tall.
private struct ChromeHandle: View {
    let header: Color
    /// The band's height below the top safe area (`AppChrome.bandBelowSafeArea`). With none,
    /// the mark sits at the foot of the status bar's area, under the island or notch, and a
    /// tag hangs below it, in the strip that reaches into the page.
    let band: CGFloat
    let tag: CopyLabel?
    let reveal: () -> Void

    @Environment(\.self) private var environment

    var body: some View {
        Button(action: reveal) {
            VStack(spacing: 0) {
                ZStack(alignment: band == 0 ? .bottom : .center) {
                    Color.clear
                    if let tag, band > 0 {
                        CopyTag(tag: tag.handleTag, symbol: tag.symbol)
                    } else if tag == nil {
                        // 3:1 or more against any band, at its worst a mid grey: the threshold
                        // where dark and light marks contrast equally.
                        Capsule()
                            .fill(AppChrome.mark(on: header, in: environment).opacity(0.7))
                            .frame(width: 36, height: 5)
                            .padding(.bottom, band == 0 ? 3 : 0)
                    }
                }
                // The band's whole width takes the tap.
                .frame(maxWidth: .infinity)
                .frame(height: AppChrome.handleHeight)
                .contentShape(Rectangle())
                ZStack(alignment: .top) {
                    Color.clear
                    if let tag, band == 0 { CopyTag(tag: tag.handleTag, symbol: tag.symbol) }
                }
                .frame(width: 120, height: AppChrome.handleReach)
                .contentShape(Rectangle())
            }
        }
        .buttonStyle(.plain)
        .offset(y: band - AppChrome.handleHeight)
        .accessibilityLabel(tag.map { "\($0.handleTag). Show App Menu" } ?? "Show App Menu")
        .accessibilityShowsLargeContentViewer {
            if let tag { Label(tag.handleTag, systemImage: tag.symbol) } else { Text("Show App Menu") }
        }
    }
}

extension Color {
    /// Whether dark marks read better than light ones on the color: lighter than where black
    /// and white contrast with it equally.
    func isLight(in environment: EnvironmentValues) -> Bool {
        let c = resolve(in: environment)
        return 0.2126 * c.linearRed + 0.7152 * c.linearGreen + 0.0722 * c.linearBlue > 0.179
    }
}

/// Pulling down from this view goes back to the launcher, the app following the finger and
/// shrinking into its icon: the cover's own pulls wait to see which way the finger goes, and
/// start only when it goes down. With Reduce Motion on, or before iOS 26, a swipe down calls
/// `back` instead, and the app leaves without following the finger. That swipe takes the
/// touch from the view's own tap, so a flick never does both. There the cover's own pulls
/// are off, so neither `Downward` nor the gate is installed.
struct PullsDown: ViewModifier {
    let back: () -> Void

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    /// Whether going back skips following the finger. The cover's pull follows it
    /// only where its recognizers are known to sit as `mayPull` expects: iOS 26 and later.
    static func fades(reduceMotion: Bool) -> Bool {
        if #available(iOS 26, *) { return reduceMotion }
        return true
    }

    /// Whether `LetGo` goes back: a UI test turns it off (`-withoutLetGo YES`, in Debug builds
    /// only) to see the cover's own pull go home.
    #if DEBUG
    static var letsGo: Bool { !UserDefaults.standard.bool(forKey: "withoutLetGo") }
    #else
    static let letsGo = true
    #endif

    func body(content: Content) -> some View {
        Group {
            if Self.fades(reduceMotion: reduceMotion) {
                content
            } else {
                content.gesture(Downward()).gesture(LetGo(back: Self.letsGo ? back : {}))
            }
        }
        .highPriorityGesture(DragGesture(minimumDistance: Downward.slop).onEnded { drag in
            // Far enough, or flicked: where the finger would come to rest.
            let rest = drag.predictedEndTranslation
            if rest.height > abs(rest.width), rest.height > 120 { back() }
        }, including: Self.fades(reduceMotion: reduceMotion) ? .all : .subviews)
    }

    /// Whether `other` could start the cover's pull from a touch on `view`: it sits on a view
    /// that holds `view`, short of the window. Rather than naming the pull's recognizers, it
    /// counts every one there but SwiftUI's own, which run the views' gestures, this file's,
    /// and long presses, which hold still (the Large Content Viewer's among them), so a pull
    /// iOS adds or renames stays off the page too.
    static func mayPull(_ other: UIGestureRecognizer, over view: UIView) -> Bool {
        guard let holder = other.view, !(holder is UIWindow), view.isDescendant(of: holder),
              !(other is Bystander), !(other is UILongPressGestureRecognizer),
              !holder.interactions.contains(where: {
                  ($0 as? UILargeContentViewerInteraction)?.gestureRecognizerForExclusionRelationship === other
              }) else { return false }
        return Bundle(for: type(of: other)) != swiftUI
    }

    private static let swiftUI = Bundle(for: UIHostingController<EmptyView>.self)

    /// A recognizer that never takes a touch from anything: it only fails or succeeds, which
    /// frees or fails the recognizers that wait on it. A touch that ends fails it.
    class Bystander: UIGestureRecognizer {
        override init(target: Any?, action: Selector?) {
            super.init(target: target, action: action)
            cancelsTouchesInView = false
            delaysTouchesEnded = false
        }

        override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent) {
            state = .failed
        }

        override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent) {
            state = .failed
        }

        override func canPrevent(_ other: UIGestureRecognizer) -> Bool { false }
        override func canBePrevented(by other: UIGestureRecognizer) -> Bool { false }
    }

    /// Fails once one finger has gone down, freeing the cover's pulls that wait on it, and
    /// succeeds once it has gone any other way, or a second finger lands, which fails them.
    struct Downward: UIGestureRecognizerRepresentable {
        /// Points the finger travels before its way counts.
        static let slop: CGFloat = 10

        func makeUIGestureRecognizer(context: Context) -> Recognizer { Recognizer() }

        final class Recognizer: Bystander {
            private var start: CGPoint?

            override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
                if start == nil, numberOfTouches == 1 { start = location(in: nil) } else { state = .ended }
            }

            override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent) {
                guard let start else { return }
                let now = location(in: nil)
                let dx = now.x - start.x, dy = now.y - start.y
                guard dx * dx + dy * dy >= Downward.slop * Downward.slop else { return }
                state = dy > abs(dx) ? .failed : .ended
            }

            override func reset() { start = nil }

            override func shouldBeRequiredToFail(by other: UIGestureRecognizer) -> Bool {
                guard let view else { return false }
                return PullsDown.mayPull(other, over: view)
            }
        }
    }

    /// Goes `back` on a swipe down the cover's pull let go, as the swipe does where it fades:
    /// the pull doesn't start when the finger has already gone far by the first move the app
    /// sees (a quick flick, or a busy main thread). On the simulator it never started at 30
    /// points or more and always did at 19 or less. One the pull took is still under way as
    /// the finger lifts. A hold before the finger sets off is a long press's, as the Large
    /// Content Viewer's, and fails it.
    struct LetGo: UIGestureRecognizerRepresentable {
        let back: () -> Void

        /// A long press's default `minimumPressDuration`.
        static let hold: TimeInterval = 0.5

        func makeUIGestureRecognizer(context: Context) -> Recognizer { Recognizer() }

        func updateUIGestureRecognizer(_ recognizer: Recognizer, context: Context) { recognizer.back = back }

        final class Recognizer: Bystander {
            var back: () -> Void = {}
            private var start: CGPoint?
            private var last: (at: CGPoint, time: TimeInterval)?
            private var setOff = false
            private var velocity = CGVector.zero

            override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
                guard start == nil, numberOfTouches == 1, let touch = touches.first else {
                    state = .failed
                    return
                }
                start = touch.location(in: nil)
                last = (touch.location(in: nil), touch.timestamp)
            }

            override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent) {
                guard let start, let last, let touch = touches.first else { return }
                let now = touch.location(in: nil)
                if !setOff {
                    guard hypot(now.x - start.x, now.y - start.y) >= Downward.slop else {
                        if touch.timestamp - last.time > LetGo.hold { state = .failed }
                        return
                    }
                    setOff = true
                }
                if touch.timestamp > last.time {
                    let dt = touch.timestamp - last.time
                    velocity = CGVector(dx: (now.x - last.at.x) / dt, dy: (now.y - last.at.y) / dt)
                }
                self.last = (now, touch.timestamp)
            }

            override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent) {
                defer { super.touchesEnded(touches, with: event) }
                guard let start, let last, let touch = touches.first, let view else { return }
                let now = touch.location(in: nil)
                // Where the finger would come to rest, as a scroll view projects a flick. One
                // that stopped before it lifted flicks nothing.
                let flick = touch.timestamp - last.time > 0.05 ? .zero : velocity
                let rate = UIScrollView.DecelerationRate.normal.rawValue, glide = rate / (1 - rate) / 1000
                let dx = now.x - start.x + flick.dx * glide, dy = now.y - start.y + flick.dy * glide
                let holder = sequence(first: view as UIResponder, next: \.next).lazy.compactMap { $0 as? UIViewController }.first
                if dy > abs(dx), dy > 120, holder?.transitionCoordinator == nil { back() }
            }

            override func reset() {
                start = nil
                last = nil
                setOff = false
                velocity = .zero
            }
        }
    }

    /// Sees every touch in the window the page is in, and succeeds at once on any that misses
    /// the views pulling down goes back from, which fails the cover's pulls: the page keeps its
    /// own gestures. On those views it fails, leaving the touch to their `Downward`.
    final class Gate: Bystander {
        weak var page: UIView?

        override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
            let pullsDown = touches.allSatisfy { $0.gestureRecognizers?.contains { $0 is Downward.Recognizer } == true }
            state = pullsDown ? .failed : .ended
        }

        override func shouldBeRequiredToFail(by other: UIGestureRecognizer) -> Bool {
            // The page's own recognizers, and those in it, are the page's.
            guard let holding = page?.superview else { return false }
            return PullsDown.mayPull(other, over: holding)
        }
    }
}

/// Watches the web view without taking it over: scrolling through key-value observation,
/// and touches, as they start and as taps, through a recognizer that never claims them. Scrolling up leaves the chrome
/// as it is. While the cover's pulls are on (`gates`), it also keeps them off the page
/// (`PullsDown.Gate`).
struct WebViewObserver: UIViewRepresentable {
    let webView: WKWebView
    let gates: Bool
    let onPull: () -> Void
    let onScrollDown: () -> Void
    let onTouch: () -> Void
    let onTouchDown: () -> Void

    func makeUIView(context: Context) -> GateHolder {
        let view = GateHolder()
        view.isUserInteractionEnabled = false
        view.gate.page = webView
        view.gates = gates
        context.coordinator.attach(to: webView)
        return view
    }

    /// Puts the gate on the window it is in, while `gates`.
    final class GateHolder: UIView {
        let gate = PullsDown.Gate()
        var gates = false {
            didSet { if gates != oldValue { place() } }
        }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            place()
        }

        private func place() {
            gate.view?.removeGestureRecognizer(gate)
            if gates { window?.addGestureRecognizer(gate) }
        }
    }

    func updateUIView(_ uiView: GateHolder, context: Context) {
        uiView.gates = gates
        context.coordinator.onPull = onPull
        context.coordinator.onScrollDown = onScrollDown
        context.coordinator.onTouch = onTouch
        context.coordinator.onTouchDown = onTouchDown
    }

    static func dismantleUIView(_ uiView: GateHolder, coordinator: Coordinator) {
        coordinator.detach()
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(onPull: onPull, onScrollDown: onScrollDown, onTouch: onTouch, onTouchDown: onTouchDown)
    }

    @MainActor
    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        var onPull: () -> Void
        var onScrollDown: () -> Void
        var onTouch: () -> Void
        var onTouchDown: () -> Void
        private weak var webView: WKWebView?
        private var observation: NSKeyValueObservation?
        private var recognizer: UITapGestureRecognizer?
        private var travel: CGFloat = 0

        /// Points of steady scrolling down before the chrome hides.
        private let downThreshold: CGFloat = 12
        /// Points of pulling down past the top of the page that bring the chrome back.
        private let pullThreshold: CGFloat = 40

        init(onPull: @escaping () -> Void, onScrollDown: @escaping () -> Void, onTouch: @escaping () -> Void,
             onTouchDown: @escaping () -> Void) {
            self.onPull = onPull
            self.onScrollDown = onScrollDown
            self.onTouch = onTouch
            self.onTouchDown = onTouchDown
        }

        func attach(to webView: WKWebView) {
            self.webView = webView
            let tap = UITapGestureRecognizer(target: self, action: #selector(tapped))
            tap.cancelsTouchesInView = false
            tap.delaysTouchesEnded = false
            tap.delegate = self
            webView.addGestureRecognizer(tap)
            recognizer = tap
            observation = webView.scrollView.observe(\.contentOffset, options: [.old, .new]) { [weak self] scrollView, change in
                guard let old = change.oldValue?.y, let new = change.newValue?.y else { return }
                MainActor.assumeIsolated { self?.scrolled(scrollView, from: old, to: new) }
            }
        }

        func detach() {
            observation?.invalidate()
            observation = nil
            if let recognizer { webView?.removeGestureRecognizer(recognizer) }
            recognizer = nil
        }

        private func scrolled(_ scrollView: UIScrollView, from old: CGFloat, to new: CGFloat) {
            // Only the user's own scrolling counts, and not the rubber band past either end.
            guard scrollView.isTracking || scrollView.isDecelerating else { travel = 0; return }
            if scrollView.isTracking, new < -pullThreshold, old >= -pullThreshold {
                onPull()
                travel = 0
                return
            }
            let maxY = scrollView.contentSize.height - scrollView.bounds.height
            guard new > 0, new < maxY else { return }
            let delta = new - old
            // Scrolling up starts the count again.
            travel = delta > 0 ? travel + delta : 0
            if travel > downThreshold {
                onScrollDown()
                travel = 0
            }
        }

        @objc private func tapped() { onTouch() }

        /// Every touch on the page as it starts, a scroll's or a pull's too. The page keeps it.
        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
            onTouchDown()
            return true
        }

        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                               shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool { true }
    }
}
