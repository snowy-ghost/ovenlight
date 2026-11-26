import SwiftUI

/// The namespace that links a launcher tile to the app it opens, so the app zooms out of
/// its icon and back into it on close.
extension EnvironmentValues {
    @Entry var launchNamespace: Namespace.ID?
}

extension View {
    /// Marks this view as the icon an app zooms out of.
    @ViewBuilder
    func launchSource(for app: WebApp, in namespace: Namespace.ID?, iconSize: CGFloat) -> some View {
        if let namespace {
            matchedTransitionSource(id: app.id, in: namespace) { source in
                source.clipShape(Design.iconShape(size: iconSize))
            }
        } else {
            self
        }
    }

    /// Zooms this presented view out of the app's launcher icon.
    func launchDestination(for app: WebApp, in namespace: Namespace.ID) -> some View {
        navigationTransition(.zoom(sourceID: app.id, in: namespace))
    }
}

/// The colors each app paints, remembered per appearance from its last load: the header behind
/// the status bar, and the page's background. A later launch starts in them. A first launch
/// starts plain, so the manifest's theme color never stands in.
enum StatusBarTint {
    /// The header from the page's last load in `scheme`.
    static func color(for app: WebApp, in scheme: ColorScheme) -> Color? {
        UserDefaults.standard.string(forKey: key(app, scheme)).flatMap { Color(hex: $0) }
    }

    /// Remembers the header and the background a page painted as it showed in `scheme`. One
    /// that is nil, painted but not in one color, removes what was remembered: the next launch
    /// there starts plain, as a first one does.
    static func remember(header: UIColor?, background: UIColor?, for app: WebApp, in scheme: ColorScheme) {
        for (color, key) in [(header, key(app, scheme)), (background, backgroundKey(app, scheme))] {
            if let hex = hex(color) { UserDefaults.standard.set(hex, forKey: key) } else { UserDefaults.standard.removeObject(forKey: key) }
        }
    }

    /// The page's background from its last load in `scheme`.
    static func background(for app: WebApp, in scheme: ColorScheme) -> Painted? {
        UserDefaults.standard.string(forKey: backgroundKey(app, scheme)).flatMap(Painted.init)
    }

    /// What the placeholder over the page is in: the page's background and header from its last
    /// load in `scheme`, the band plain where no header is remembered, or nothing before a load
    /// has been seen. Can't Reach and Can't Open, and the card the node's screen sits on, stay on
    /// the system background.
    static func launchColors(for app: WebApp, in scheme: ColorScheme) -> (page: Painted, band: Color)? {
        guard let page = background(for: app, in: scheme) else { return nil }
        // No header beside a background is a top that answered "plain": the system background,
        // in `scheme`, since the placeholder is in the page's tone.
        let plain = UIColor.systemBackground.resolvedColor(with: UITraitCollection(userInterfaceStyle: scheme == .dark ? .dark : .light))
        return (page, color(for: app, in: scheme) ?? Color(uiColor: plain))
    }

    static func forget(_ app: WebApp) {
        for scheme in [ColorScheme.light, .dark] {
            UserDefaults.standard.removeObject(forKey: key(app, scheme))
            UserDefaults.standard.removeObject(forKey: backgroundKey(app, scheme))
        }
    }

    /// An sRGB color as `#rrggbb`. A wide-gamut color reads past 0...1 in sRGB: its nearest
    /// sRGB color stands in. Nil for a color mostly transparent.
    private static func hex(_ color: UIColor?) -> String? {
        var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
        guard let color, color.getRed(&r, green: &g, blue: &b, alpha: &a), a > 0.5 else { return nil }
        func byte(_ component: CGFloat) -> Int { Int((min(max(component, 0), 1) * 255).rounded()) }
        return String(format: "#%02x%02x%02x", byte(r), byte(g), byte(b))
    }

    private static func key(_ app: WebApp, _ scheme: ColorScheme) -> String {
        "statusBarTint.\(app.id.uuidString).\(scheme == .dark ? "dark" : "light")"
    }

    private static func backgroundKey(_ app: WebApp, _ scheme: ColorScheme) -> String {
        "pageBackground.\(app.id.uuidString).\(scheme == .dark ? "dark" : "light")"
    }

    /// A remembered `#rrggbb`.
    struct Painted {
        let rgb: [Int]

        init?(_ hex: String) {
            guard hex.count == 7, hex.first == "#", let value = Int(hex.dropFirst(), radix: 16) else { return nil }
            rgb = [value >> 16 & 0xff, value >> 8 & 0xff, value & 0xff]
        }

        var color: Color { Color(.sRGB, red: Double(rgb[0]) / 255, green: Double(rgb[1]) / 255, blue: Double(rgb[2]) / 255) }
        var isLight: Bool { color.isLight(in: EnvironmentValues()) }
    }
}

/// The screen over an app's page: lifted as the page shows (`revealed`), its fade over
/// (`faded`), and the colors it starts in, in each appearance. They are read as it goes up and
/// as it lifts, and kept until it has gone, so what the page paints as it shows doesn't repaint
/// it as it fades, and it comes back in what was remembered last.
@MainActor
final class LaunchCover: ObservableObject {
    @Published private(set) var revealed: Bool
    @Published private(set) var faded: Bool
    private(set) var colors: [ColorScheme: (page: StatusBarTint.Painted, band: Color)] = [:]
    private let app: WebApp
    /// Counts the lifts, so the fade of one the page went back under can't end a later one's.
    private var fades = 0

    /// A warm reopen, its page already showing, starts lifted.
    init(app: WebApp, pageShows: Bool) {
        self.app = app
        revealed = pageShows
        faded = pageShows
        readColors()
    }

    /// Back up at once, as the page goes under it.
    func cover() {
        revealed = false
        faded = false
        readColors()
    }

    /// Lifts it, and returns the fade to pass to `fadeEnded`. It fades in what is remembered by
    /// now: the page's reading as it showed, or, where the page showed with no answer
    /// (`unanswered`), what the last load left, as the reading comes in after.
    func lift() -> Int {
        fades += 1
        revealed = true
        readColors()
        return fades
    }

    func fadeEnded(_ fade: Int) {
        if fade == fades, revealed { faded = true }
    }

    private func readColors() {
        for scheme in [ColorScheme.light, .dark] { colors[scheme] = StatusBarTint.launchColors(for: app, in: scheme) }
    }
}

/// What an app shows over its page until the page first shows: its icon in the middle, the
/// way a Home Screen web app opens.
struct LaunchPlaceholder: View {
    let app: WebApp
    let icon: UIImage?
    /// In the colors the app painted last time, where the secondary text color and the system
    /// gray may not read: the words and the spinner are in the primary color, which the
    /// appearance chosen for that color keeps legible.
    var inAppsColors = false

    @State private var showsSpinner = false

    var body: some View {
        VStack(spacing: 0) {
            Spacer()
            AppIconView(app: app, image: icon, size: 96)
            VStack(spacing: 10) {
                ProgressView()
                    .tint(inAppsColors ? Color.primary : nil)
                Text(ConnectionCopy.connecting)
                    .font(.subheadline)
                    .foregroundStyle(inAppsColors ? Color.primary : Color.secondaryText)
            }
            .padding(.top, 28)
            .opacity(showsSpinner ? 1 : 0)
            Spacer()
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        // Fast loads never show a spinner; slow ones get one after a beat.
        .task {
            try? await Task.sleep(for: .milliseconds(700))
            withAnimation(.easeIn(duration: 0.25)) { showsSpinner = true }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(ConnectionCopy.connecting(to: app.name))
    }
}
