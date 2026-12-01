import SwiftUI

/// Shown whenever Ovenlight is locked, and as it fades away after an unlock. Face ID starts
/// on its own when Ovenlight becomes active; the button is for trying again.
struct LockScreen: View {
    @EnvironmentObject private var lock: LockManager
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var failures = 0
    @State private var appeared = false

    var body: some View {
        LockLayout(level: lampLevel) {
            Group {
                if let error = lock.lastError {
                    Label(error, systemImage: "exclamationmark.circle.fill")
                        .labelStyle(ErrorLabelStyle())
                } else {
                    // Over the light, secondary text falls short of 4.5:1.
                    Text("Locked")
                        .font(.subheadline)
                        .foregroundStyle(.primary)
                }
            }
            .transition(.opacity)
            .multilineTextAlignment(.center)
            // As large as the wordmark above it gets.
            .dynamicTypeSize(...DynamicTypeSize.accessibility1)
            .padding(.horizontal, 40)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(lock.lastError ?? "Ovenlight is locked")
            .animation(.easeInOut(duration: 0.2), value: lock.lastError)
            .keyframeAnimator(initialValue: CGFloat.zero, trigger: failures) { content, x in
                content.offset(x: x)
            } keyframes: { _ in
                let amount: CGFloat = reduceMotion ? 0 : 1
                KeyframeTrack {
                    CubicKeyframe(-9 * amount, duration: 0.07)
                    CubicKeyframe(8 * amount, duration: 0.09)
                    CubicKeyframe(-5 * amount, duration: 0.08)
                    CubicKeyframe(3 * amount, duration: 0.07)
                    CubicKeyframe(0, duration: 0.07)
                }
            }
        } controls: {
            unlockButton
                .buttonBorderShape(.capsule)
                .controlSize(.large)
                // Two lines at most, so it stays a capsule.
                .dynamicTypeSize(...DynamicTypeSize.accessibility2)
                // As wide as every other full-width primary.
                .frame(maxWidth: 440)
                .padding(.horizontal, 24)
        }
        .sensoryFeedback(.error, trigger: failures)
        // A light click as Face ID starts looking.
        .sensoryFeedback(.impact(weight: .light, intensity: 0.6), trigger: lock.isAuthenticating) { _, looking in looking }
        .onChange(of: lock.lastError) { _, error in
            if error != nil { failures += 1 }
        }
        .announcing(lock.lastError)
        .onAppear { appeared = true }
    }

    /// Locked, the light is low; Face ID switches it on, the way you turn on an oven light
    /// to look inside. It drops back when Face ID stops looking, and stays on once Ovenlight
    /// unlocks, while the lock screen fades. It starts low even when Face ID is already
    /// looking, so a lock screen that replaces the privacy cover brightens rather than jumps.
    private var lampLevel: Double {
        appeared && (lock.isAuthenticating || !lock.isLocked) ? 1 : restingLampLevel
    }

    @ViewBuilder private var unlockButton: some View {
        if #available(iOS 26.0, *) {
            unlockButton(symbolColor: .ember)
                .foregroundStyle(.primary)
                .buttonStyle(.glass)
        } else {
            unlockButton(symbolColor: .onEmber)
                .buttonStyle(.ovenlightProminent)
        }
    }

    private func unlockButton(symbolColor: Color) -> some View {
        Button {
            Task { await lock.unlock() }
        } label: {
            Label {
                Text("Unlock with \(lock.biometry.name)")
            } icon: {
                Image(systemName: lock.biometry.symbol)
                    .foregroundStyle(symbolColor)
            }
            .font(.headline)
            .frame(maxWidth: .infinity)
        }
    }
}

/// The light's level while the lock screen waits, and behind the privacy cover.
private let restingLampLevel = 0.35

/// Covers Ovenlight in the app switcher. It matches the waiting lock screen's layout and
/// light, so a cover that turns into the lock screen doesn't move or brighten.
struct PrivacyCover: View {
    var body: some View {
        LockLayout(level: restingLampLevel) { EmptyView() } controls: { EmptyView() }
    }
}

/// The wordmark on its rack near the top, clear of the Face ID prompt in the middle of the
/// screen, with any message under it; controls rest above the home indicator. The light is
/// the launcher's.
private struct LockLayout<Message: View, Controls: View>: View {
    let level: Double
    @ViewBuilder let message: Message
    @ViewBuilder let controls: Controls

    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        GeometryReader { geo in
            VStack(spacing: 0) {
                // Scrolls only when the largest text sizes don't fit above the controls.
                ScrollView {
                    VStack(spacing: 16) {
                        // The message speaks for the whole block.
                        Text("Ovenlight")
                            .font(.custom("OvenlightWordmark-Display", size: 44, relativeTo: .largeTitle))
                            .tracking(-0.176)
                            .dynamicTypeSize(...DynamicTypeSize.accessibility1)
                            .modifier(WordmarkStyle(level: level))
                            // As the light animates, so the two keep step.
                            .animation(reduceMotion ? nil : .smooth, value: level)
                            .accessibilityHidden(true)
                        message
                    }
                    .frame(maxWidth: .infinity)
                    // Higher at the largest sizes, so the message stays above Face ID.
                    .padding(.top, geo.size.height * (typeSize.isAccessibilitySize ? 0.06 : 0.16))
                }
                .scrollBounceBehavior(.basedOnSize)
                controls
                    .padding(.vertical, 20)
            }
        }
        .background { HomeWallpaper(lampLevel: level) }
    }
}

/// The name's look at one level of the light: its fill, in sRGB, from the top of the letters
/// (down to 32% of its line) to the bottom (from 79%, the baseline), and the shadow straight
/// below them, its blur a Gaussian's sigma and its drop in points.
struct WordmarkLook: Equatable {
    var top: SIMD3<Double>
    var bottom: SIMD3<Double>
    var shadow: SIMD3<Double>
    var shadowOpacity: Double
    var blur: Double
    var drop: Double
    /// Drawn flat in `.primary`, the system's strongest ink, whose value `top` and `bottom` hold.
    var flat = false

    // At rest, then lit. Light at rest has no shadow: it is the lit one at 0%, so it fades in.
    static let dark = (rest: WordmarkLook(top: srgb(0xF0E2CF), bottom: srgb(0xC6AC90), shadow: srgb(0x000000), shadowOpacity: 0.35, blur: 5, drop: 2),
                       lit: WordmarkLook(top: srgb(0xFFFCF6), bottom: srgb(0xF6DDBA), shadow: srgb(0x341A06), shadowOpacity: 0.7, blur: 7, drop: 3))
    static let light = (rest: WordmarkLook(top: srgb(0x4C3020), bottom: srgb(0x2A170C), shadow: srgb(0x963C0A), shadowOpacity: 0, blur: 5, drop: 2),
                        lit: WordmarkLook(top: srgb(0x93410F), bottom: srgb(0x3A1C0B), shadow: srgb(0x963C0A), shadowOpacity: 0.2, blur: 5, drop: 2))

    /// At the lamp's `level`: the rest look at the resting level and below, the lit look at 1
    /// and above, and each value on a straight line between, as on Android. With `contrast`, for
    /// Increase Contrast, the name is flat and only Dark's black shadow moves, to full when lit.
    static func at(level: Double, dark: Bool, contrast: Bool = false) -> WordmarkLook {
        let (rest, lit) = dark ? Self.dark : Self.light
        let t = min(max((level - restingLampLevel) / (1 - restingLampLevel), 0), 1)
        if contrast {
            let ink = dark ? srgb(0xFFFFFF) : srgb(0x000000)
            return WordmarkLook(top: ink, bottom: ink, shadow: srgb(0x000000), shadowOpacity: dark ? 0.35 + 0.65 * t : 0,
                                blur: 5, drop: 2, flat: true)
        }
        return WordmarkLook(top: rest.top * (1 - t) + lit.top * t, bottom: rest.bottom * (1 - t) + lit.bottom * t,
                            shadow: rest.shadow * (1 - t) + lit.shadow * t,
                            shadowOpacity: rest.shadowOpacity * (1 - t) + lit.shadowOpacity * t,
                            blur: rest.blur * (1 - t) + lit.blur * t, drop: rest.drop * (1 - t) + lit.drop * t)
    }
}

private func srgb(_ hex: Int) -> SIMD3<Double> {
    SIMD3(Double(hex >> 16 & 0xFF), Double(hex >> 8 & 0xFF), Double(hex & 0xFF)) / 255
}

/// The name's fill and shadow at the lamp's level. Animatable on the level, as LightCone is, so
/// each frame of the light's change takes that frame's look.
private struct WordmarkStyle: ViewModifier, Animatable {
    var level: Double

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.colorSchemeContrast) private var contrast

    var animatableData: Double {
        get { level }
        set { level = newValue }
    }

    func body(content: Content) -> some View {
        let look = WordmarkLook.at(level: level, dark: colorScheme == .dark, contrast: contrast == .increased)
        let color = { (rgb: SIMD3<Double>) in Color(.sRGB, red: rgb.x, green: rgb.y, blue: rgb.z) }
        Group {
            if look.flat {
                content.foregroundStyle(.primary)
            } else {
                // A gradient set as the text's style spans a box shorter than the text's frame, so
                // the gradient fills the frame, the font's line from ascender to descender, and the
                // letters cut it out.
                content.hidden().overlay {
                    LinearGradient(stops: [.init(color: color(look.top), location: 0.32),
                                           .init(color: color(look.bottom), location: 0.79)],
                                   startPoint: .top, endPoint: .bottom)
                        .mask { content }
                }
            }
        }
        // The radius is the design's blur, a Gaussian's sigma: about half a CSS box-shadow's blur.
        .shadow(color: color(look.shadow).opacity(look.shadowOpacity), radius: look.blur, y: look.drop)
    }
}

private struct ErrorLabelStyle: LabelStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 6) {
            configuration.icon.foregroundStyle(.red)
            configuration.title.foregroundStyle(.primary)
        }
        .font(.subheadline)
    }
}
