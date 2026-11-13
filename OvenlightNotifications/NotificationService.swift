import os
import UserNotifications

/// Opens each Pilot Light notification before it shows: its connector sealed it for this
/// iPhone, and Apple and Pilot Light's relay carried only the sealed form and a generic
/// alert, which stays if the message can't be opened (see PushRendering). A computer's
/// all-clear takes its alert's place.
final class NotificationService: UNNotificationServiceExtension {
    /// What arrived and what was made of it, and where to hand the result: taken by whichever
    /// of the work's end and iOS's deadline comes first, so the content goes once.
    private let waiting = OSAllocatedUnfairLock<(handoff: PushHandoff, hand: (UNNotificationContent) -> Void)?>(initialState: nil)

    private func finish(with content: UNNotificationContent) {
        let state = waiting.withLock { state in
            defer { state = nil }
            return state
        }
        state?.hand(content)
    }

    override func didReceive(_ request: UNNotificationRequest, withContentHandler contentHandler: @escaping (UNNotificationContent) -> Void) {
        waiting.withLock { $0 = (PushHandoff(arrived: request.content), contentHandler) }
        let content = PushRendering.content(for: request.content, keys: PushKeys.all() ?? [], seen: PushSeen(defaults: .standard), now: .now,
                                                 node: { PushRendering.pinnedNode(of: $0, in: PushRendering.pinStore) })
        waiting.withLock { $0?.handoff.computed = content }
        PushRendering.replace(with: content, identifier: request.identifier, center: .current()) { [self] in finish(with: content) }
    }

    /// Out of time before the key or Notification Center answered: iOS would show the relay's
    /// text with its sound, so what was opened goes, or before that a quiet form of what arrived.
    override func serviceExtensionTimeWillExpire() {
        guard let content = waiting.withLock({ $0?.handoff.onExpiry }) else { return }
        finish(with: content)
    }
}
