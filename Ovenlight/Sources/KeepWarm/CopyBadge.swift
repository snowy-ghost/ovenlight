import SwiftUI

/// Over a page that shows its app's Keep Warm copy: says so, and when the copy was made.
/// Tapping it says what that means and offers to try the computer again.
struct CopyBadge: View {
    let made: Date
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Label(ConnectionCopy.copyFrom(made), systemImage: "clock.arrow.circlepath")
                .font(.footnote.weight(.semibold))
                .lineLimit(1)
                .padding(.horizontal, 14)
                .frame(minHeight: 34)
                .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .foregroundStyle(.primary)
        .ovenlightGlass(in: Capsule(), interactive: true)
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .accessibilityHint("Explains the copy, and tries the computer again.")
        .padding(.bottom, 8)
    }
}
