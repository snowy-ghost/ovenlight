import SwiftUI

/// Shared look: icon shapes, glass surfaces and small reusable pieces. Everything here is
/// presentation only.
enum Design {
    /// The corner radius Apple's icon grid uses, as a fraction of the icon's side.
    static let iconCornerFraction: CGFloat = 0.2237

    static func iconShape(size: CGFloat) -> RoundedRectangle {
        RoundedRectangle(cornerRadius: size * iconCornerFraction, style: .continuous)
    }
}

extension Font {
    /// Ovenlight's own voice: New York, for titles and monograms. Anything
    /// tappable stays SF Pro, so the app still reads as iOS.
    static func display(_ style: TextStyle, weight: Weight = .semibold) -> Font {
        .system(style, design: .serif, weight: weight)
    }
}

/// A small badge on the icon corner of an app that can't be reached and opens as its Keep Warm
/// copy: the copy's clock, ringed so it reads on any icon.
struct OfflineBadge: View {
    var body: some View {
        Image(systemName: CopyLabel.copySymbol)
            .font(.system(size: 10, weight: .bold))
            .foregroundStyle(.white)
            .frame(width: 17, height: 17)
            .background(Circle().fill(Color(.systemGray)))
            .padding(2.5)
        .background(Circle().fill(Color(.systemBackground)))
        .accessibilityHidden(true)
    }
}

/// An app's icon: its cached image, or a monogram on its theme color.
struct AppIconView: View {
    let app: WebApp
    let image: UIImage?
    var size: CGFloat = 64
    @Environment(\.self) private var environment

    /// The monogram's letter on a theme color: white, unless the gradient's top, its palest, is
    /// too pale for white to reach 3:1 there, the bar for text this large. Then dark.
    static let darkLetter = Color.black.opacity(0.7)
    static func letter(on base: Color, in environment: EnvironmentValues) -> Color {
        let top = topColor(base).resolve(in: environment)
        let luminance = 0.2126 * top.linearRed + 0.7152 * top.linearGreen + 0.0722 * top.linearBlue
        return 1.05 / (luminance + 0.05) >= 3 ? .white : darkLetter
    }

    /// The top of the monogram's gradient, which runs from this down to the theme color.
    static func topColor(_ base: Color) -> Color { base.mix(with: .white, by: 0.18) }

    var body: some View {
        let shape = Design.iconShape(size: size)
        Group {
            if let image {
                Image(uiImage: image).resizable().scaledToFill()
            } else {
                let base = Color(hex: app.themeColorHex) ?? .ember
                ZStack {
                    LinearGradient(colors: [Self.topColor(base), base],
                                   startPoint: .top, endPoint: .bottom)
                    Text(String(app.name.prefix(1)).uppercased())
                        .font(.system(size: size * 0.5, weight: .semibold, design: .serif))
                        .foregroundStyle(Self.letter(on: base, in: environment))
                }
            }
        }
        .frame(width: size, height: size)
        .clipShape(shape)
        .overlay(shape.strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.5))
        .accessibilityHidden(true)
    }
}

/// The oven light: the Dynamic Island is the lamp, so nothing is drawn for it. A cone of
/// warm light starts behind the island and falls across the screen, with a soft halo where
/// it leaves. The lock screen, the privacy cover and the launcher are the same room lit to
/// different levels, so moving between them only brightens or dims the light.
///
/// iOS doesn't say where the island is, but the island, like the notch before it, sits at
/// the center of the top edge. The light starts there and is soft at its source, so it
/// needs no island measurements, and screenshots, which leave the island out, show only
/// warm light. The light always falls from the top. On a phone on its side it leaves from
/// above the screen, so the short screen sits further down the cone. A screen whose status bar
/// runs down one side (the iPhone Duo's, its cover and open) isn't on its side: its light
/// leaves from the middle of the rest of the top and stops at the bar.
struct LampLight: View {
    /// 0 is off, 1 is the lock screen asking for Face ID.
    var level: Double

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// The side insets, while a status bar runs down one of them.
    @State private var sideBarInsets: EdgeInsets?

    var body: some View {
        // Drawn on a square as long as the screen, so turning the phone never changes the
        // canvas's shape: one that did would be drawn for the new orientation but cropped to
        // the old shape, a hard edge of light, until the turn ends.
        GeometryReader { geo in
            let side = max(geo.size.width, geo.size.height)
            // The reader ignores the safe area, so no bar down a side reads as no insets.
            LightCone(level: level, visible: geo.size, raised: onItsSide(geo.size, sideBarInsets ?? EdgeInsets()),
                      sideBar: sideBarInsets)
                .frame(width: side, height: side)
        }
        .ignoresSafeArea()
        .onGeometryChange(for: EdgeInsets?.self) { geo in
            geo.safeAreaInsets.statusBarEdge.map { _ in geo.safeAreaInsets }
        } action: { sideBarInsets = $0 }
        // The square hangs off the screen's right or bottom edge; right to left, it would hang
        // off the left instead and take the light with it, and the insets' sides would swap.
        .environment(\.layoutDirection, .leftToRight)
        .animation(reduceMotion ? nil : .smooth, value: level)
        .lampWarmUp()
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

extension EdgeInsets {
    /// With no top inset and a wider one at one side, the status bar runs down that side (the
    /// iPhone Duo's).
    var statusBarEdge: Edge? {
        guard top == 0, leading != trailing else { return nil }
        return trailing > leading ? .trailing : .leading
    }
}

/// A phone on its side: wider than tall, with no status bar down one side, so not the iPhone
/// Duo, cover or open, which keeps its upright layout.
func onItsSide(_ size: CGSize, _ insets: EdgeInsets) -> Bool { size.width > size.height && insets.statusBarEdge == nil }

/// Where the light falls across a screen `across` wide. With no status bar down one side it
/// falls across the whole width and nothing fades. Beside such a bar (`sideBar`) it falls across
/// the rest of the width and stops at the bar: on the open iPhone Duo it spreads past both edges
/// and fades over its last 100 pt to nothing at the bar, and on the Duo's narrower cover it lands
/// 25 pt inside both edges, so it is even, with a 1 pt cut at the bar.
struct LightSpread {
    /// Where the light leaves.
    let origin: CGFloat
    /// The cone's far corners.
    let corners: (left: CGFloat, right: CGFloat)
    /// Each fade, from where it starts to where the light is gone.
    let fades: [(from: CGFloat, to: CGFloat)]

    /// Beside a side bar, content narrower than this is the Duo's cover: 382 pt upright and 594 on
    /// its side, where a fade on one side and a cone past the other edge lean. The open Duo's is 867.
    static let narrow: CGFloat = 700

    init(across: CGFloat, sideBar: EdgeInsets?) {
        let lo = sideBar?.leading ?? 0, hi = sideBar.map { max($0.leading, across - $0.trailing) } ?? across
        origin = (lo + hi) / 2
        if sideBar != nil, hi - lo < Self.narrow {
            // Short of both edges, it needs no fade: the cut takes the blur's last level at the bar.
            corners = (lo + 25, hi - 25)
            fades = (hi < across ? [(hi - 1, hi)] : []) + (lo > 0 ? [(lo + 1, lo)] : [])
        } else {
            let spread = (hi - lo) * 0.22
            let fade = 100.0
            corners = (lo - spread, hi + spread)
            // Each only on the side whose bar it is.
            fades = (hi < across ? [(hi - fade, hi)] : []) + (lo > 0 ? [(lo + fade, lo)] : [])
        }
    }
}

/// The cone and its halo. Animatable, so a change of level brightens or dims it smoothly.
struct LightCone: View, Animatable {
    var level: Double
    /// The screen's size, at the canvas's top left corner.
    let visible: CGSize
    /// Leaving 150 pt above where it would, above the screen.
    let raised: Bool
    /// The side insets, while a status bar runs down one of them: the light falls across the
    /// rest of the screen's width and stops at the bar.
    var sideBar: EdgeInsets? = nil

    @Environment(\.colorScheme) private var colorScheme

    var animatableData: Double {
        get { level }
        set { level = newValue }
    }

    var body: some View {
        let dark = colorScheme == .dark
        // The light's core where it leaves the island, amber as it falls. Opacities are set
        // per appearance at the launcher's level of 0.6, and scale with the level.
        let lit = level / 0.6
        // Raised, the canvas grows this far up past the screen, so the blur isn't cut at its top.
        let above: CGFloat = raised ? 200 : 0
        Canvas { context, size in
            let spread = LightSpread(across: visible.width, sideBar: sideBar)
            let along = above + visible.height
            // The island's middle, which the light leaves from.
            let origin = CGPoint(x: spread.origin, y: above + (raised ? 30 - 150 : 30))
            // The cone: about the island's width where it starts, out to the corners at the far end.
            let start = 96.0
            var cone = Path()
            cone.move(to: CGPoint(x: origin.x - start / 2, y: origin.y))
            cone.addLine(to: CGPoint(x: origin.x + start / 2, y: origin.y))
            cone.addLine(to: CGPoint(x: spread.corners.right, y: along))
            cone.addLine(to: CGPoint(x: spread.corners.left, y: along))
            cone.closeSubpath()
            var beam = context
            beam.addFilter(.blur(radius: 26))
            beam.fill(cone, with: .linearGradient(
                Gradient(stops: [.init(color: Color.lampCore.opacity(min((dark ? 0.62 : 0.8) * lit, 1)), location: 0),
                                 .init(color: Color.lampGlow.opacity((dark ? 0.30 : 0.34) * lit), location: 0.48),
                                 .init(color: Color.lampGlow.opacity(0), location: 1)]),
                startPoint: origin, endPoint: CGPoint(x: origin.x, y: along)))
            // A soft halo where it leaves.
            let halo = 150.0
            context.fill(Path(ellipseIn: CGRect(x: origin.x - halo, y: origin.y - halo, width: 2 * halo, height: 2 * halo)),
                         with: .radialGradient(
                            Gradient(stops: [.init(color: Color.lampCore.opacity((dark ? 0.55 : 0.42) * lit), location: 0),
                                             .init(color: Color.lampGlow.opacity(0.18 * lit), location: 0.4),
                                             .init(color: Color.lampGlow.opacity(0), location: 1)]),
                            center: origin, startRadius: 0, endRadius: halo))
            // Beside a status bar the light stops at it, eased out over each fade. A linear gradient
            // holds its end past its end point, so each rect erases the bar's whole strip.
            let eased = Gradient(stops: zip([0, 0.156, 0.5, 0.844, 1], [0, 0.25, 0.5, 0.75, 1]).map {
                .init(color: .black.opacity($0), location: $1)
            })
            context.blendMode = .destinationOut
            for (from, to) in spread.fades {
                let strip = from < to ? CGRect(x: from, y: 0, width: size.width - from, height: size.height)
                                      : CGRect(x: 0, y: 0, width: from, height: size.height)
                context.fill(Path(strip), with: .linearGradient(eased, startPoint: CGPoint(x: from, y: 0), endPoint: CGPoint(x: to, y: 0)))
            }
        }
        .padding(.top, -above)
    }
}

/// Where `announcing` says its words; tests replace it.
@MainActor enum Announcer {
    static var post: (AttributedString) -> Void = { AccessibilityNotification.Announcement($0).post() }
}

/// A change under way, in place of the control that started it, which had VoiceOver's focus:
/// `label` names the spinner and is said as the change starts, unless the page says it
/// (`announces: false`, for a row that isn't built while scrolled off).
struct WorkingIndicator: View {
    let label: String
    let announces: Bool
    init(_ label: String, announces: Bool = true) {
        self.label = label
        self.announces = announces
    }

    var body: some View {
        ProgressView()
            .accessibilityLabel(label)
            .announcing(announces ? label : nil, initially: true)
    }
}

extension View {
    /// Under a pinned bottom bar. On iOS 26 its soft scroll edge lets the page show through,
    /// whatever the bar's background: a hard edge covers it.
    @ViewBuilder
    func opaqueBottomEdge() -> some View {
        if #available(iOS 26.0, *) {
            scrollEdgeEffectStyle(.hard, for: .bottom)
        } else {
            self
        }
    }

    /// A card on the launcher, between its side margins: `TailnetBanner`'s and Pilot Light's.
    func launcherCard() -> some View {
        padding(18)
            .ovenlightGlass(in: RoundedRectangle(cornerRadius: 26, style: .continuous))
            .padding(.horizontal, 26)
    }

    /// At least 44 points tall, all of it taking the tap: for a plain text button's label.
    func minimumHitArea() -> some View {
        frame(minHeight: 44).contentShape(Rectangle())
    }

    /// Says a status to VoiceOver as it appears or changes, since VoiceOver otherwise reads
    /// only what has focus. With `initially`, also one already there as the view appears, which
    /// VoiceOver's reading of the new screen mustn't cut off. Nil says nothing, and so does a
    /// change while not `shown`: the lock covers the view, or a screen over it says its own.
    func announcing(_ status: String?, initially: Bool = false, shown: Bool = true) -> some View {
        onChange(of: status, initial: initially) { old, status in
            guard let status, shown else { return }
            var words = AttributedString(status)
            if initially, old == status { words.accessibilitySpeechAnnouncementPriority = .high }
            Announcer.post(words)
        }
    }

    /// Fades the lamp's light in once per launch, like an oven light coming on over the
    /// plain launch screen. Every glow shares that one fade, so the privacy cover, lock
    /// screen and launcher can swap without the light dimming.
    func lampWarmUp() -> some View { modifier(LampWarmUp()) }
}

private struct LampWarmUp: ViewModifier {
    private static let duration: TimeInterval = 0.9
    /// When the lamp came on. A glow that shows later, say in the lock screen's own window,
    /// joins the fade where it is rather than starting over.
    @MainActor private static var litAt: TimeInterval?

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var level = LampWarmUp.progress

    @MainActor private static var progress: Double {
        guard let litAt else { return 0 }
        return min(1, (ProcessInfo.processInfo.systemUptime - litAt) / duration)
    }

    func body(content: Content) -> some View {
        content
            .opacity(level)
            .onAppear {
                if Self.litAt == nil { Self.litAt = ProcessInfo.processInfo.systemUptime }
                let remaining = (1 - Self.progress) * Self.duration
                withAnimation(reduceMotion || remaining <= 0 ? nil : .linear(duration: remaining)) { level = 1 }
            }
    }
}

/// A rounded, colored symbol like the ones beside rows in Settings.
struct SettingsSymbol: View {
    let systemName: String
    let color: Color

    var body: some View {
        Image(systemName: systemName)
            .font(.system(size: 15, weight: .semibold))
            .foregroundStyle(.white)
            .frame(width: 29, height: 29)
            .background(color.gradient, in: RoundedRectangle(cornerRadius: 7, style: .continuous))
            .accessibilityHidden(true)
    }
}

extension View {
    /// Liquid Glass on iOS 26, a material with a hairline and soft shadow before it.
    /// `interactive` is for controls: the glass reacts to touch. Its text is `.primary`, never a
    /// fixed secondary color: the glass lightens or darkens with what's under it, and over the
    /// lamp's light no secondary value stays 4.5:1 on both.
    @ViewBuilder
    func ovenlightGlass<S: Shape>(in shape: S, interactive: Bool = false) -> some View {
        if #available(iOS 26.0, *) {
            self.glassEffect(interactive ? .regular.interactive() : .regular, in: shape)
        } else {
            self
                .background(.regularMaterial, in: shape)
                .overlay(shape.stroke(Color.primary.opacity(0.08), lineWidth: 0.5))
                .shadow(color: .black.opacity(0.15), radius: 10, y: 4)
        }
    }
}

extension View {
    /// Grouped lists and forms on `Color.groupedBackground`, their rows' values in
    /// `Color.secondaryText`.
    func ovenlightGroupedBackground() -> some View {
        scrollContentBackground(.hidden).background(Color.groupedBackground)
            .labeledContentStyle(SecondaryValueStyle())
    }

    /// The rows to match, for each section (or loose row) of a list that uses
    /// `ovenlightGroupedBackground()`. Not on a section whose row sets its own background.
    func ovenlightRows() -> some View {
        listRowBackground(Color.groupedRow)
    }
}

/// A row's label and its value, the value in `Color.secondaryText`: the system's style
/// fades it below 4.5:1 on the warm rows. Beside the label while it fits, under it after,
/// and always under it at the accessibility sizes, where a row with an icon is measured
/// as fitting and squeezes its label mid-word.
private struct SecondaryValueStyle: LabeledContentStyle {
    @Environment(\.dynamicTypeSize) private var typeSize

    func makeBody(configuration: Configuration) -> some View {
        let stacked = VStack(alignment: .leading, spacing: 2) {
            configuration.label
            configuration.content.foregroundStyle(Color.secondaryText)
        }
        Group {
            if typeSize.isAccessibilitySize {
                stacked
            } else {
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .firstTextBaseline) {
                        configuration.label
                        Spacer(minLength: 12)
                        configuration.content.foregroundStyle(Color.secondaryText)
                    }
                    stacked
                }
            }
        }
        .accessibilityElement(children: .combine)
    }
}

/// `.borderedProminent`, its label in `onEmber` while enabled. A disabled one keeps the
/// system's label, which reads on the gray it turns.
struct OvenlightProminentButtonStyle: PrimitiveButtonStyle {
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        let button = Button(configuration).buttonStyle(.borderedProminent)
        if isEnabled { button.foregroundStyle(Color.onEmber) } else { button }
    }
}

extension PrimitiveButtonStyle where Self == OvenlightProminentButtonStyle {
    static var ovenlightProminent: OvenlightProminentButtonStyle { OvenlightProminentButtonStyle() }
}

/// A section's footer or header, or an empty state's description, in `Color.footerText`: the
/// system's is 3.2:1 on the warm paper. Not set on the form, where it would take the row
/// text's color too.
struct FormFooter<Content: View>: View {
    @ViewBuilder let content: Content

    var body: some View { WholePoints { content.foregroundStyle(Color.footerText) } }
}

typealias FormHeader<Content: View> = FormFooter<Content>

/// Its content, a whole number of points tall: a list lays a section's first row out under a
/// header a fraction of a point tall at a rounded offset and the later rows at the exact one,
/// which leaves a pixel's gap between two rows that shows the paper through.
struct WholePoints: Layout {
    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let size = subviews.first?.sizeThatFits(proposal) ?? .zero
        return CGSize(width: size.width, height: size.height.rounded(.up))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: bounds.origin, proposal: ProposedViewSize(bounds.size))
    }
}

/// A warning: the symbol in orange, the words in `Color.footerText`, since orange text is too
/// faint to read on a light background. Not `.secondary`, which in a form footer, already
/// secondary, would fade the words a level further.
struct WarningLabelStyle: LabelStyle {
    func makeBody(configuration: Configuration) -> some View {
        Label {
            configuration.title.foregroundStyle(Color.footerText)
        } icon: {
            configuration.icon.foregroundStyle(.orange)
        }
    }
}

extension LabelStyle where Self == WarningLabelStyle {
    static var warning: WarningLabelStyle { WarningLabelStyle() }
}

/// Dims on press, the way Home Screen icons do.
struct TilePressStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .opacity(configuration.isPressed ? 0.55 : 1)
            .animation(.easeOut(duration: configuration.isPressed ? 0.05 : 0.2), value: configuration.isPressed)
    }
}
