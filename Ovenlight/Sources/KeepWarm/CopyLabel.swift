import SwiftUI

/// What the chrome says while a page shows its app's Keep Warm copy: when the copy was
/// made, or that Ovenlight is looking for the computer, or that a change wasn't saved, or that
/// the app can go live. Or,
/// over a live page, that its calls can't reach its computer. The capsule says it in full,
/// and its handle in short, so it shows as one whether the capsule is out or tucked away,
/// and nothing covers the app's own controls. As either goes because the app is live again,
/// Live again shows in the same spot for a moment.
struct CopyLabel: Equatable {
    var text: String
    var tag: String
    var symbol = CopyLabel.copySymbol
    /// What tapping it does, for VoiceOver.
    var hint = "Says what the copy is, and offers Try Again."
    /// Whether tapping it does anything: a button in the capsule, or plain text.
    var isButton = true
    /// The handle says it in full, as a copy first shows (`WebCoordinator.spellsOutCopy`).
    var spelledOut = false
    /// Tapping it offers to go live (`WebCoordinator.offersLive`).
    var goesLive = false

    static let copySymbol = "clock.arrow.circlepath"

    /// What the handle says: the tag, or the label in full while `spelledOut`.
    var handleTag: String { spelledOut ? text : tag }

    /// `downApp` names the app when the computer answers and the app on it is what doesn't.
    /// `canGoLive` names it while the copy offers to go live. `spelledOut` holds only for the
    /// copy's time: the others already say more.
    init(made: Date, owner: String?, looking: Bool, notSaved: Bool, downApp: String? = nil, canGoLive: String? = nil, spelledOut: Bool = false,
         now: Date = .now) {
        if looking {
            (text, tag) = (downApp.map(ConnectionCopy.tryingAgain) ?? ConnectionCopy.lookingFor(owner: owner), ConnectionCopy.lookingTag)
        } else if notSaved {
            // Above the offer: it answers what the person just did. Tapped, it still offers to
            // go live, since the computer is back.
            (text, tag) = (ConnectionCopy.notSaved, ConnectionCopy.notSavedTag)
            if canGoLive != nil { (hint, goesLive) = (ConnectionCopy.aboutGoLive, true) }
        } else if let canGoLive {
            (text, tag, symbol, hint, goesLive) = (ConnectionCopy.canGoLive(canGoLive), ConnectionCopy.canGoLiveTag, Self.goLiveSymbol,
                                                   ConnectionCopy.aboutGoLive, true)
        } else {
            (text, tag) = (ConnectionCopy.copyFrom(made, now: now), ConnectionCopy.copyTag(made, now: now))
            self.spelledOut = spelledOut
        }
    }

    static let goLiveSymbol = "arrow.clockwise.circle"

    private init(text: String, tag: String, symbol: String) {
        (self.text, self.tag, self.symbol, hint, isButton) = (text, tag, symbol, "", false)
    }

    /// The app is live again, for the moment `WebCoordinator.liveAgain` lasts: plain text, as
    /// `wentLive` announces it.
    static let liveAgain = CopyLabel(text: ConnectionCopy.liveAgainTag, tag: ConnectionCopy.liveAgainTag, symbol: "checkmark.circle")

    /// The chrome's label: the copy's, else the calls', else Live again while it lasts.
    static func shown(copy: CopyLabel?, calls: CopyLabel?, liveAgain: Bool) -> CopyLabel? {
        copy ?? calls ?? (liveAgain ? .liveAgain : nil)
    }

    /// A live page whose calls can't reach its computer, or whose Try Again is looking for it.
    init(cantReach owner: String?, looking: Bool) {
        (text, tag) = looking ? (ConnectionCopy.lookingFor(owner: owner), ConnectionCopy.lookingTag)
            : (ConnectionCopy.cantReachComputer(owner: owner), ConnectionCopy.cantReachTag)
        symbol = "desktopcomputer.trianglebadge.exclamationmark"
        hint = ConnectionCopy.aboutCantReach
    }
}

/// The capsule's part for its label. Tapping it says what the label means and offers Try Again,
/// where it's a button (`CopyLabel.isButton`).
struct CopyLabelButton: View {
    let label: CopyLabel
    let action: () -> Void

    var body: some View {
        Group {
            if label.isButton {
                Button(action: action) { content.contentShape(Rectangle()) }
            } else {
                content.accessibilityElement(children: .ignore)
            }
        }
        .layoutPriority(1)
        .accessibilityLabel(label.text)
        .accessibilityHint(label.hint)
        .accessibilityShowsLargeContentViewer { Label(label.text, systemImage: label.symbol) }
    }

    private var content: some View {
        HStack(spacing: 6) {
            // In full when the capsule has room, else as the handle says it.
            ViewThatFits(in: .horizontal) {
                Label(label.text, systemImage: label.symbol)
                Label(label.tag, systemImage: label.symbol)
            }
            .font(.footnote.weight(.semibold))
            .lineLimit(1)
            // A button's label shows it opens more, as the app's chevron beside it does. Outside
            // the fit, so the words give way and the chevron stays.
            if label.isButton {
                Image(systemName: "chevron.right")
                    .font(.system(size: 11, weight: .bold))
                    .foregroundStyle(.secondary)
                    .accessibilityHidden(true)
            }
        }
        .padding(.leading, 10)
        .padding(.trailing, label.isButton ? 12 : 14)
        .frame(minHeight: 44)
    }
}

/// The handle's tag for the label, in the strip the handle already takes. It keeps to the
/// strip at any text size, out of the way of the app's own controls: at the largest sizes,
/// holding it shows it larger.
struct CopyTag: View {
    let tag: String
    var symbol = CopyLabel.copySymbol

    var body: some View {
        Label(tag, systemImage: symbol)
            .labelStyle(TagLabelStyle())
            .font(.caption2.weight(.semibold))
            .lineLimit(1)
            .padding(.horizontal, 6)
            .frame(height: 20)
            .ovenlightGlass(in: Capsule())
            .dynamicTypeSize(...DynamicTypeSize.large)
    }
}

/// The tag's symbol and words, 6 points apart rather than a label's usual 8, so the widest tag
/// keeps to the strip.
private struct TagLabelStyle: LabelStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 6) {
            configuration.icon
            configuration.title
        }
    }
}
