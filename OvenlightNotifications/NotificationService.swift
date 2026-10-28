import UserNotifications

/// Opens each Pilot Light notification before it shows: its connector sealed it for this
/// iPhone, and Apple and Pilot Light's relay carried only the sealed form and a generic
/// alert, which stays if the message can't be opened (see PushRendering). A computer's
/// all-clear takes its alert's place.
final class NotificationService: UNNotificationServiceExtension {
    override func didReceive(_ request: UNNotificationRequest, withContentHandler contentHandler: @escaping (UNNotificationContent) -> Void) {
        let content = PushRendering.content(for: request.content, keys: PushKeys.all(), seen: PushSeen(defaults: .standard), now: .now)
        PushRendering.replace(with: content, identifier: request.identifier, center: .current()) { contentHandler(content) }
    }
}
