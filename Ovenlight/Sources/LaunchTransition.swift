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

/// What an app shows over its page until the page first finishes loading: its icon in the
/// middle, the way a Home Screen web app opens.
struct LaunchPlaceholder: View {
    let app: WebApp
    let icon: UIImage?

    @State private var showsSpinner = false

    var body: some View {
        VStack(spacing: 0) {
            Spacer()
            AppIconView(app: app, image: icon, size: 96)
            VStack(spacing: 10) {
                ProgressView()
                Text(ConnectionCopy.connecting)
                    .font(.subheadline)
                    .foregroundStyle(Color.secondaryText)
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
