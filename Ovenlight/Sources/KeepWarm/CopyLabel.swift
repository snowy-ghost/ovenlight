import SwiftUI

/// What the chrome says while a page shows its app's Keep Warm copy: when the copy was
/// made, or that Ovenlight is looking for the computer, or that a change wasn't saved. The
/// capsule says it in full, and its handle in short, so the copy shows as one whether the
/// capsule is out or tucked away, and nothing covers the app's own controls.
struct CopyLabel: Equatable {
    var text: String
    var tag: String

    static let symbol = "clock.arrow.circlepath"

    /// `downApp` names the app when the computer answers and the app on it is what doesn't.
    init(made: Date, owner: String?, looking: Bool, notSaved: Bool, downApp: String? = nil, now: Date = .now) {
        switch true {
        case looking: (text, tag) = (downApp.map(ConnectionCopy.tryingAgain) ?? ConnectionCopy.lookingFor(owner: owner), ConnectionCopy.lookingTag)
        case notSaved: (text, tag) = (ConnectionCopy.notSaved, ConnectionCopy.notSavedTag)
        default: (text, tag) = (ConnectionCopy.copyFrom(made, now: now), ConnectionCopy.copyTag(made, now: now))
        }
    }
}

/// The capsule's part for a copy. Tapping it says what the copy is and offers Try Again.
struct CopyLabelButton: View {
    let label: CopyLabel
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            // In full when the capsule has room, else as the handle says it.
            ViewThatFits(in: .horizontal) {
                Label(label.text, systemImage: CopyLabel.symbol)
                Label(label.tag, systemImage: CopyLabel.symbol)
            }
            .font(.footnote.weight(.semibold))
            .lineLimit(1)
            .padding(.leading, 10)
            .padding(.trailing, 14)
            .frame(minHeight: 44)
            .contentShape(Rectangle())
        }
        .layoutPriority(1)
        .accessibilityLabel(label.text)
        .accessibilityHint("Says what the copy is, and offers Try Again.")
        .accessibilityShowsLargeContentViewer { Label(label.text, systemImage: CopyLabel.symbol) }
    }
}

/// The handle's tag for a copy, in the strip the handle already takes. It keeps to the
/// strip at any text size, out of the way of the app's own controls: at the largest sizes,
/// holding it shows it larger.
struct CopyTag: View {
    let tag: String

    var body: some View {
        Label(tag, systemImage: CopyLabel.symbol)
            .font(.caption2.weight(.semibold))
            .lineLimit(1)
            .padding(.horizontal, 8)
            .frame(height: 20)
            .ovenlightGlass(in: Capsule())
            .dynamicTypeSize(...DynamicTypeSize.large)
    }
}
