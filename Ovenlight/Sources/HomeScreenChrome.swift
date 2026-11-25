import SwiftUI

/// The launcher's only controls, small and in the top corners so the icons stay the
/// point: Lock and a menu (Add App, Edit Apps, Settings) normally; Add App and Done
/// while editing, where the Home Screen puts its own. Ovenlight's connection state sits
/// between them while it matters.
struct HomeTopBar<Status: View, MenuItems: View>: View {
    @Binding var isEditing: Bool
    /// Not while the welcome shows, with nothing set up to lock away.
    let showsLock: Bool
    /// Add App once the owner uses their own computers, the only place apps are added from.
    let showsAddApp: Bool
    /// Edit Apps while there are apps to edit.
    let showsEditApps: Bool
    let lock: () -> Void
    let addApp: () -> Void
    let settings: () -> Void
    @ViewBuilder let status: Status
    /// More menu entries, above Settings.
    @ViewBuilder let menuItems: MenuItems

    /// `AppChrome.belowStatusBarTaps`, read from the screen's safe area.
    @State private var belowStatusBarTaps: CGFloat = 0

    var body: some View {
        HStack(spacing: 8) {
            if isEditing {
                if showsAddApp { GlassIconButton(systemName: "plus", label: "Add App", action: addApp) }
            } else if showsLock {
                GlassIconButton(systemName: "lock", label: "Lock Ovenlight", action: lock)
            }
            Spacer(minLength: 0)
            if !isEditing { status }
            Spacer(minLength: 0)
            if isEditing {
                Button { withAnimation { isEditing = false } } label: {
                    Text("Done")
                        .font(.body.weight(.semibold))
                        .padding(.horizontal, 16)
                        .frame(minHeight: 44)
                        .ovenlightGlass(in: Capsule(), interactive: true)
                }
                .buttonStyle(.plain)
                .accessibilityShowsLargeContentViewer()
            } else {
                Menu {
                    if showsAddApp {
                        Button(action: addApp) { Label("Add App", systemImage: "plus") }
                    }
                    if showsEditApps {
                        Button { withAnimation { isEditing = true } } label: {
                            Label("Edit Apps", systemImage: "apps.iphone")
                        }
                    }
                    menuItems
                    Divider()
                    Button(action: settings) { Label("Settings", systemImage: "gearshape") }
                } label: {
                    GlassIconLabel(systemName: "ellipsis", glass: false)
                }
                // A menu tints its label with the accent; match the Lock button beside it.
                .tint(.primary)
                // On the menu, not its label: iOS lifts the label into the menu as it opens and
                // puts it back clipped to its square frame, cutting the glass's round edge.
                .glassIcon()
                .accessibilityLabel("More")
                .accessibilityShowsLargeContentViewer { Label("More", systemImage: "ellipsis") }
            }
        }
        .padding(.horizontal, 16)
        .frame(minHeight: 52)
        // Beside a status bar down one side, as far from the top as from the side.
        .padding(.top, belowStatusBarTaps)
        .background {
            Color.clear.ignoresSafeArea()
                .onGeometryChange(for: CGFloat.self) { AppChrome.belowStatusBarTaps($0.safeAreaInsets) } action: { belowStatusBarTaps = $0 }
        }
        .animation(.smooth(duration: 0.25), value: isEditing)
    }
}

struct GlassIconButton: View {
    let systemName: String
    let label: String
    let action: () -> Void

    var body: some View {
        Button(action: action) { GlassIconLabel(systemName: systemName) }
            .buttonStyle(.plain)
            .accessibilityLabel(label)
            // The bars stop growing at the largest text sizes; a long press shows it large.
            .accessibilityShowsLargeContentViewer { Label(label, systemImage: systemName) }
    }
}

struct GlassIconLabel: View {
    let systemName: String
    /// Off where the glass goes on the control around the label instead (`glassIcon`).
    var glass = true

    var body: some View {
        let icon = Image(systemName: systemName)
            .font(.system(size: 16, weight: .semibold))
            .foregroundStyle(.primary)
            .frame(width: 44, height: 44)
        if glass { icon.glassIcon() } else { icon }
    }
}

extension View {
    /// A corner control's round glass, which takes the taps across its whole circle.
    func glassIcon() -> some View {
        ovenlightGlass(in: Circle(), interactive: true).contentShape(Circle())
    }
}

/// Connecting, a failure with a retry, or that the phone is offline, in a small capsule between
/// the corner controls. Nothing when connected or off; signing in and approval have a card instead.
struct TailnetStatusPill: View {
    let state: NodeState
    /// Ready, and Tailnet Lock keeps the node out (`TailnetStatus.isLockedOut`): not connected.
    var lockedOut = false
    /// The phone has no network: the pill says so, over anything but a stuck node.
    var offline = false
    /// False while something covers the launcher (`announcing`).
    var shown = true
    let retry: () -> Void

    /// Busy for a beat: a quick reconnect, coming back after a minute away, shows nothing.
    @State private var busyAWhile = false

    var body: some View {
        // A container that's always there, for the task.
        ZStack { pill }
            .task(id: state.isBusy) {
                busyAWhile = false
                guard state.isBusy else { return }
                try? await Task.sleep(for: .milliseconds(700))
                if !Task.isCancelled { withAnimation(.smooth) { busyAWhile = true } }
            }
            // A failure is said as it shows. Connecting stays quiet.
            .announcing(Self.failure(state, offline: offline), shown: shown)
    }

    /// The failure the pill shows, said as it shows: none while it says Offline in its place.
    static func failure(_ state: NodeState, offline: Bool) -> String? {
        guard !offline || state.isStuck, case .failed(let message) = state else { return nil }
        return message
    }

    @ViewBuilder private var pill: some View {
        // With no network the phone is what can't reach anything, whatever the node last said:
        // a node that still reads ready, a failure Try Again can't fix, or a guest's apps.
        if offline && !state.isStuck {
            status(ConnectionCopy.offlineStatus, busy: false, symbol: "wifi.slash")
        } else {
            switch state {
            case .starting, .connecting, .retrying:
                if busyAWhile { status(ConnectionCopy.connecting, busy: true) }
            default:
                settled
            }
        }
    }

    private func status(_ text: String, busy: Bool, symbol: String? = nil) -> some View {
        HStack(spacing: 7) {
            if busy { ProgressView().controlSize(.small) }
            // The word says it: VoiceOver reads only that.
            if let symbol { Image(systemName: symbol).font(.footnote.weight(.medium)).accessibilityHidden(true) }
            Text(text)
                .font(.footnote.weight(.medium))
                .lineLimit(1)
        }
        .padding(.horizontal, 14)
        .frame(minHeight: 34)
        .ovenlightGlass(in: Capsule())
        .accessibilityElement(children: .combine)
        .transition(.opacity.combined(with: .scale(scale: 0.9)))
    }

    @ViewBuilder private var settled: some View {
        switch state {
        case .failed(let message) where state.isStuck:
            notice(message)
        case .ready where lockedOut:
            notice(ConnectionCopy.lockedOut)
        case .failed(let message):
            Button(action: retry) {
                HStack(spacing: 6) {
                    Image(systemName: "exclamationmark.triangle").foregroundStyle(.orange)
                    Text("\(message) \(Text("Try Again").bold().foregroundStyle(Color.overLightLink))").fixedSize(horizontal: false, vertical: true)
                }
                .font(.footnote.weight(.medium))
                .padding(.horizontal, 14)
                .padding(.vertical, 6)
                .frame(minHeight: 34)
                .ovenlightGlass(in: RoundedRectangle(cornerRadius: 17, style: .continuous), interactive: true)
                // The pill draws 34 points tall, and 44 take the tap.
                .minimumHitArea()
            }
            .buttonStyle(.plain)
            .accessibilityLabel("\(message) Try Again")
            .accessibilityHint("Tries to connect again")
        case .idle, .ready, .needsLogin, .awaitingApproval, .starting, .connecting, .retrying:
            EmptyView()
        }
    }

    /// Nothing to try, and the message is the instruction: it takes the lines it needs.
    private func notice(_ message: String) -> some View {
        HStack(spacing: 6) {
            Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.orange)
            Text(message).fixedSize(horizontal: false, vertical: true)
        }
        .font(.footnote.weight(.medium))
        .padding(.horizontal, 14)
        .padding(.vertical, 6)
        .frame(minHeight: 34)
        .ovenlightGlass(in: RoundedRectangle(cornerRadius: 17, style: .continuous))
        .accessibilityElement(children: .combine)
    }
}

/// The Home Screen's edit-mode wiggle: a small, quick rotation with a slight bob, a little
/// out of step from icon to icon.
struct Jiggle: ViewModifier {
    let seed: Int
    let active: Bool

    private struct Pose {
        var angle: Double = 0
        var lift: CGFloat = 0
    }

    func body(content: Content) -> some View {
        // Each icon gets its own tempo and starting direction, so the grid doesn't move in step.
        let beat = 0.12 + Double(abs(seed) % 5) * 0.006
        let sign: Double = seed % 2 == 0 ? 1 : -1
        content.keyframeAnimator(initialValue: Pose(), repeating: active) { view, pose in
            view
                .rotationEffect(.degrees(pose.angle))
                .offset(y: pose.lift)
        } keyframes: { _ in
            KeyframeTrack(\.angle) {
                CubicKeyframe(1.6 * sign, duration: beat / 2)
                CubicKeyframe(-1.6 * sign, duration: beat)
                CubicKeyframe(0, duration: beat / 2)
            }
            KeyframeTrack(\.lift) {
                CubicKeyframe(-0.6, duration: beat)
                CubicKeyframe(0.4, duration: beat)
            }
        }
    }
}

/// With Reduce Motion on, editing icons stay still and get a quiet outline instead.
struct EditOutline: View {
    let iconSize: CGFloat

    var body: some View {
        let size = iconSize + 8
        Design.iconShape(size: size)
            .strokeBorder(Color.primary.opacity(0.28), style: StrokeStyle(lineWidth: 1.5, dash: [5, 4]))
            .frame(width: size, height: size)
            .offset(y: -4)
            .accessibilityHidden(true)
    }
}

/// The minus badge on an icon's corner while editing.
struct RemoveBadge: View {
    let name: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: "minus")
                .font(.system(size: 12, weight: .heavy))
                .foregroundStyle(.primary)
                .frame(width: 24, height: 24)
                .background(Circle().fill(.regularMaterial))
                .overlay(Circle().strokeBorder(Color.primary.opacity(0.1), lineWidth: 0.5))
                .shadow(color: .black.opacity(0.15), radius: 2, y: 1)
                // 44 points to tap, the badge in its middle.
                .padding(10)
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .padding(-10)
        .accessibilityLabel("Remove \(name)")
        .transition(.scale.combined(with: .opacity))
    }
}

/// The empty Home Screen's first slot: an outlined space to add an app into.
struct EmptyHomeSlot: View {
    let size: CGFloat
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(spacing: HomeGridLayout.labelGap) {
                Design.iconShape(size: size)
                    .strokeBorder(Color.primary.opacity(0.25), style: StrokeStyle(lineWidth: 1.5, dash: [6, 5]))
                    .frame(width: size, height: size)
                    .overlay {
                        Image(systemName: "plus")
                            .font(.system(size: size * 0.36, weight: .medium))
                            .foregroundStyle(.secondary)
                            .accessibilityHidden(true)
                    }
                // As a tile's label, legible over the light.
                Text("Add App")
                    .font(.caption)
                    .foregroundStyle(.primary)
                    .lineLimit(1)
            }
        }
        .buttonStyle(TilePressStyle())
        .accessibilityHint("Adds an app by its address. Apps published with the Ovenlight connector on your computers show up on their own.")
    }
}

/// Behind the icons, the launcher's wallpaper: the oven's interior with its light on.
struct HomeWallpaper: View {
    var lampLevel = 0.6

    var body: some View {
        ZStack {
            Color.ovenInterior.ignoresSafeArea()
            LampLight(level: lampLevel)
        }
    }
}
