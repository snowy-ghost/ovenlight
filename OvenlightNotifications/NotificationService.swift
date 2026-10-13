import UserNotifications

/// Opens each Pilot Light notification before it shows: its connector sealed it for this
/// iPhone, and Apple and Pilot Light's relay carried only the sealed form and a generic
/// alert, which stays if the message can't be opened (see PushRendering).
final class NotificationService: UNNotificationServiceExtension {
    override func didReceive(_ request: UNNotificationRequest, withContentHandler contentHandler: @escaping (UNNotificationContent) -> Void) {
        contentHandler(PushRendering.content(for: request.content, key: PushKeys.key(create: false),
                                             seen: PushSeen(defaults: .standard), now: .now))
    }
}
