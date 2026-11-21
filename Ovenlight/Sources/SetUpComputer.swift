import SwiftUI

/// Something to open or run on a computer, handed across from the phone: the text, large and
/// selectable, then Send to My Computer, which shares it (AirDrop, Messages, Mail), and Copy. An
/// https address shows without its scheme in the title's size and goes as a link. Anything else
/// is a command, in monospace, and goes as text.
struct ComputerHandoff: View {
    let text: String
    @State private var copied = false

    private var address: URL? { text.hasPrefix("https://") ? URL(string: text) : nil }

    var body: some View {
        VStack(spacing: 12) {
            shown
                .textSelection(.enabled)
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)
            send
                .buttonStyle(.ovenlightProminent)
                .buttonBorderShape(.capsule)
                .controlSize(.large)
            Button(action: copy) {
                Label(copied ? "Copied" : address == nil ? "Copy Command" : "Copy Address",
                      systemImage: copied ? "checkmark" : "doc.on.doc")
                    .minimumHitArea()
            }
            .buttonStyle(.borderless)
            .sensoryFeedback(.success, trigger: copied) { _, new in new }
            // Back to the button after two seconds, as the site's Copy does.
            .task(id: copied) {
                guard copied else { return }
                try? await Task.sleep(for: .seconds(2))
                copied = false
            }
        }
    }

    /// The address on one line, shrinking rather than breaking inside a word. A command wraps.
    @ViewBuilder
    private var shown: some View {
        if address != nil {
            Text(verbatim: String(text.dropFirst("https://".count)))
                .font(.title.weight(.semibold))
                .lineLimit(1)
                .minimumScaleFactor(0.3)
        } else {
            Text(verbatim: text)
                .font(.title3.monospaced())
        }
    }

    @ViewBuilder
    private var send: some View {
        let label = Label("Send to My Computer", systemImage: "square.and.arrow.up")
            .font(.headline)
            .frame(maxWidth: .infinity)
        if let address {
            ShareLink(item: address, subject: Text("Set up Ovenlight")) { label }
        } else {
            ShareLink(item: text) { label }
        }
    }

    private func copy() {
        if let address { UIPasteboard.general.url = address } else { UIPasteboard.general.string = text }
        copied = true
        AccessibilityNotification.Announcement("Copied").post()
    }
}
