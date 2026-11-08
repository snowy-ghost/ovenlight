import SwiftUI
import WebKit

/// What Ovenlight posts to the app's connector at `/__ovenlight/feedback`: a note, the page
/// it's about, and a screenshot of the web view.
struct FeedbackPayload: Encodable, Equatable {
    var note: String
    var pageUrl: String
    var screenshotPngBase64: String?

    /// The connector's limits (connector/feedback.go).
    static let maxNote = 4000
    static let maxScreenshot = 5 << 20
    static let maxPageURL = 2048

    enum Problem: Error, Equatable {
        case empty
        case noteTooLong
        case screenshotTooLarge
    }

    /// The note as the connector reads it (push.Clean): without control characters other than
    /// newlines and tabs, or bidi embeddings and isolates, and trimmed.
    static func cleaned(_ note: String) -> String {
        let kept = note.unicodeScalars.filter { scalar in
            !(scalar.properties.generalCategory == .control && scalar != "\n" && scalar != "\t"
              || (0x202A...0x202E).contains(scalar.value) || (0x2066...0x2069).contains(scalar.value))
        }
        return String(String.UnicodeScalarView(kept)).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func make(note: String, pageURL: URL?, png: Data?) throws(Problem) -> FeedbackPayload {
        let note = cleaned(note)
        guard !note.isEmpty || png != nil else { throw .empty }
        // The connector counts code points, not what the eye sees as characters.
        guard note.unicodeScalars.count <= maxNote else { throw .noteTooLong }
        if let png, png.count > maxScreenshot { throw .screenshotTooLarge }
        // Without the fragment: a page can keep what its server mustn't see there, such as a share link's key.
        // Without the query too, which the connector drops, so a long one can't cost the page its address.
        var address = pageURL.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) }
        address?.fragment = nil
        address?.query = nil
        let page = address?.string ?? ""
        return FeedbackPayload(note: note, pageUrl: page.count <= maxPageURL ? page : "",
                               screenshotPngBase64: png?.base64EncodedString())
    }

    /// A PNG of the snapshot under the connector's limit, smaller if it has to be.
    static func png(from image: UIImage, limit: Int = maxScreenshot - 256 << 10) -> Data? {
        for scale in [image.scale, 2, 1] where scale <= image.scale {
            let format = UIGraphicsImageRendererFormat()
            format.scale = scale
            let data = UIGraphicsImageRenderer(size: image.size, format: format).pngData { _ in
                image.draw(in: CGRect(origin: .zero, size: image.size))
            }
            if data.count <= limit { return data }
        }
        return nil
    }
}

enum FeedbackResult: Equatable {
    case sent
    case failed(String)

    static func interpret(status: Int, body: Data) -> FeedbackResult {
        switch status {
        case 200: return .sent
        case 429: return .failed(ConnectionCopy.feedbackTooMany)
        default:
            let message = AdminAPI.errorMessage(body).map { $0.prefix(1).uppercased() + $0.dropFirst() + "." }
            return .failed(message ?? ConnectionCopy.feedbackNetwork)
        }
    }
}

enum FeedbackSender {
    @MainActor
    static func send(_ payload: FeedbackPayload, about app: WebApp) async -> FeedbackResult {
        // Read as it fails: the phone may have gone offline while it tried.
        let network = { FeedbackResult.failed(NetworkPath.shared.isSatisfied ? ConnectionCopy.feedbackNetwork : ConnectionCopy.feedbackOffline) }
        guard let session = NodeManager.shared.uploadSession(for: app, timeout: 30),
              let url = URL(string: "https://\(app.host)/__ovenlight/feedback") else {
            return network()
        }
        defer { session.finishTasksAndInvalidate() }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try? JSONEncoder().encode(payload)
        guard let (data, response) = try? await session.cappedData(for: request),
              let status = (response as? HTTPURLResponse)?.statusCode else {
            return network()
        }
        if status == 403, app.isShared { await GuestManager.shared.verifyAccess(to: app) }
        return FeedbackResult.interpret(status: status, body: data)
    }
}

/// Send Feedback from the app menu: a note and, unless left out, what the screen shows.
struct FeedbackSheet: View {
    let app: WebApp
    let screenshot: UIImage?
    let pageURL: URL?

    @Environment(\.dismiss) private var dismiss
    @State private var note = ""
    @State private var includeScreenshot = true
    @State private var sending = false
    @State private var result: FeedbackResult?
    @State private var confirmingDiscard = false
    @FocusState private var focused: Bool

    /// A note that Cancel or a swipe down would lose.
    private var hasDraft: Bool {
        result != .sent && !note.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    /// Not while Feedback Sent shows, which a second Send would hide by sending it again.
    private var canSend: Bool {
        !sending && result != .sent && (!FeedbackPayload.cleaned(note).isEmpty || (includeScreenshot && screenshot != nil))
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("What’s working, or what isn’t?", text: $note, axis: .vertical)
                        // Once a note is typed, VoiceOver would read only the note.
                        .accessibilityLabel("Note")
                        .lineLimit(4...10)
                        .focused($focused)
                } footer: {
                    FormFooter {
                        // A failure takes the footer's place, where it shows above the keyboard.
                        if case .failed(let message) = result {
                            ProblemLabel(message)
                        } else {
                            Text(app.sharedBy.map { "Goes to \($0), who runs \(app.name)." } ?? "Goes to your feedback in People & Sharing.")
                        }
                    }
                }
                .ovenlightRows()
                if let screenshot {
                    Section {
                        Toggle("Include Screenshot", isOn: $includeScreenshot.animation())
                        if includeScreenshot {
                            Image(uiImage: screenshot)
                                .resizable()
                                .scaledToFit()
                                .frame(maxHeight: 260)
                                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                                .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous)
                                    .strokeBorder(Color.primary.opacity(0.1), lineWidth: 0.5))
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 4)
                                .accessibilityLabel("Screenshot of \(app.name)")
                        }
                    }
                    .ovenlightRows()
                    // The switch is the row's own control, read once by VoiceOver, not as a value beside a label.
                    .labeledContentStyle(.automatic)
                }
            }
            .ovenlightGroupedBackground()
            .navigationTitle("Send Feedback")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { if hasDraft { confirmingDiscard = true } else { dismiss() } }
                }
                ToolbarItem(placement: .confirmationAction) {
                    if sending {
                        WorkingIndicator("Sending")
                    } else {
                        Button("Send") { Task { await send() } }.disabled(!canSend)
                    }
                }
            }
            .overlay {
                if result == .sent {
                    ContentUnavailableView {
                        Label {
                            Text(ConnectionCopy.feedbackSent)
                        } icon: {
                            Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
                        }
                    } description: {
                        FormFooter { Text(ConnectionCopy.feedbackSentDetail(to: app.sharedBy)) }
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(Color.groupedBackground)
                    .transition(.opacity)
                }
            }
            .interactiveDismissDisabled(sending || hasDraft)
            .holdingLinks(sending || hasDraft)
            .background(DismissAttempt { if hasDraft, !sending { confirmingDiscard = true } })
            .alert("Discard Feedback?", isPresented: $confirmingDiscard) {
                Button("Keep Editing", role: .cancel) {}
                Button("Discard", role: .destructive) { dismiss() }
            }
            .onAppear { if screenshot == nil { focused = true } }
        }
        .sensoryFeedback(trigger: result) { _, new in
            switch new {
            case .sent: .success
            case .failed: .error
            case nil: nil
            }
        }
        .announcing(announcement)
    }

    private var announcement: String? {
        switch result {
        case .sent: sentAnnouncement
        case .failed(let message): message
        case nil: nil
        }
    }

    private var sentAnnouncement: String { "\(ConnectionCopy.feedbackSent). \(ConnectionCopy.feedbackSentDetail(to: app.sharedBy))" }

    private func send() async {
        let png = includeScreenshot ? screenshot.flatMap { FeedbackPayload.png(from: $0) } : nil
        let payload: FeedbackPayload
        do {
            payload = try FeedbackPayload.make(note: note, pageURL: pageURL, png: png)
        } catch .noteTooLong {
            result = .failed("Keep the note under \(FeedbackPayload.maxNote.formatted()) characters.")
            return
        } catch {
            result = .failed(ConnectionCopy.feedbackFailed)
            return
        }
        sending = true
        result = nil
        let outcome = await FeedbackSender.send(payload, about: app)
        sending = false
        // Listening starts before the result lands, so the announcement it triggers can't be missed.
        let spoken = outcome == .sent && UIAccessibility.isVoiceOverRunning ? Self.announcementEnds(of: sentAnnouncement) : nil
        withAnimation { result = outcome }
        if outcome == .sent {
            if let spoken { await spoken.value } else { try? await Task.sleep(for: Self.sentShows) }
            dismiss()
        }
    }

    /// How long Sent shows without VoiceOver, or after VoiceOver was cut off saying it.
    static let sentShows: Duration = .seconds(1.4)

    /// Done once VoiceOver finishes saying `text`, `sentShows` after it was cut off saying it,
    /// or after `cap`. It listens from the call, so the sheet doesn't close on the words it's
    /// saying, and another announcement's end isn't this one's.
    static func announcementEnds(of text: String, cap: Duration = .seconds(10)) -> Task<Void, Never> {
        let (ended, end) = AsyncStream<Bool>.makeStream()
        let observer = NotificationCenter.default.addObserver(
            forName: UIAccessibility.announcementDidFinishNotification, object: nil, queue: .main) { note in
            guard note.userInfo?[UIAccessibility.announcementStringValueUserInfoKey] as? String == text else { return }
            end.yield(note.userInfo?[UIAccessibility.announcementWasSuccessfulUserInfoKey] as? Bool ?? false)
        }
        let shows = sentShows
        return Task {
            defer { NotificationCenter.default.removeObserver(observer) }
            await withTaskGroup(of: Void.self) { group in
                group.addTask {
                    for await said in ended {
                        if !said { try? await Task.sleep(for: shows) }
                        return
                    }
                }
                group.addTask { try? await Task.sleep(for: cap) }
                await group.next()
                group.cancelAll()
            }
        }
    }
}

/// Runs `attempt` when a swipe tries to close the sheet it's in while
/// `interactiveDismissDisabled` holds it, so the sheet can ask first: SwiftUI only blocks the
/// swipe. It answers the sheet's presentation as SwiftUI's own delegate, which still gets
/// everything.
struct DismissAttempt: UIViewControllerRepresentable {
    let attempt: () -> Void

    func makeUIViewController(context: Context) -> Hook { Hook() }

    func updateUIViewController(_ hook: Hook, context: Context) {
        hook.attempt = attempt
        hook.install()
    }

    final class Hook: UIViewController, UIAdaptivePresentationControllerDelegate {
        var attempt: () -> Void = {}
        private weak var swiftUI: UIAdaptivePresentationControllerDelegate?

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            install()
        }

        /// On the presented controller this sits in, again whenever SwiftUI sets its own.
        func install() {
            var sheet: UIViewController? = self
            while let candidate = sheet, candidate.presentingViewController?.presentedViewController !== candidate {
                sheet = candidate.parent
            }
            guard let controller = sheet?.presentationController, controller.delegate !== self else { return }
            swiftUI = controller.delegate
            controller.delegate = self
        }

        func presentationControllerDidAttemptToDismiss(_ controller: UIPresentationController) {
            swiftUI?.presentationControllerDidAttemptToDismiss?(controller)
            attempt()
        }

        override func responds(to selector: Selector!) -> Bool {
            super.responds(to: selector) || swiftUI?.responds(to: selector) == true
        }

        override func forwardingTarget(for selector: Selector!) -> Any? {
            swiftUI?.responds(to: selector) == true ? swiftUI : super.forwardingTarget(for: selector)
        }
    }
}
