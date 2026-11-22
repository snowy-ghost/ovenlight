import UIKit
import UserNotifications
#if OVENLIGHT_TESTS
// The tests build this file beside the app's, where the share item and hand-off are.
@testable import Ovenlight
#endif

/// Ovenlight's row in the share sheet. It saves what it's given for the picker, which shows past
/// the lock when the person next opens Ovenlight, and names no app, so the lock holds with
/// nothing to ask here. An extension may not open its app, so the person does.
final class ShareViewController: UIViewController {
    let message = UILabel()
    /// While the share sheet's items load, until the outcome takes its place.
    let loading = UIActivityIndicatorView(style: .large)
    lazy var done: UIButton = {
        let done = UIButton(configuration: .filled(), primaryAction: UIAction(title: "Done") { [weak self] _ in
            self?.extensionContext?.completeRequest(returningItems: nil)
        })
        // Until the outcome shows: ending the extension sooner could end it before the share is saved.
        done.isEnabled = false
        return done
    }()

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground

        message.font = .preferredFont(forTextStyle: .title3)
        message.adjustsFontForContentSizeCategory = true
        message.numberOfLines = 0
        message.textAlignment = .center
        loading.startAnimating()
        let stack = UIStackView(arrangedSubviews: [loading, message, done])
        stack.axis = .vertical
        stack.spacing = 24
        stack.alignment = .center
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.centerYAnchor.constraint(equalTo: view.safeAreaLayoutGuide.centerYAnchor),
            stack.leadingAnchor.constraint(equalTo: view.layoutMarginsGuide.leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: view.layoutMarginsGuide.trailingAnchor),
        ])

        Task { @MainActor in
            await take(extensionContext?.inputItems as? [NSExtensionItem] ?? [])
        }
    }

    /// Saves what the share sheet gave for the picker, and shows the outcome.
    func take(_ items: [NSExtensionItem], handoff: ShareHandoff = ShareHandoff(),
              notify: () async -> Void = ShareViewController.notify) async {
        let (item, unread) = await ShareItem.from(items)
        let couldntTake = "Ovenlight couldn’t receive this. Try sharing it again."
        // A part that didn't load may be what the share was for, so none of it is kept.
        guard !unread, item.hasContent else {
            return say(unread ? couldntTake
                       : ShareItem.holdsAFile(items) ? "Ovenlight accepts links and text, not files." : "Ovenlight found no link or text in this share.")
        }
        guard (try? handoff.write(item)) != nil else { return say(couldntTake) }
        // Before Done: once the extension ends, the system can end it before the way back is queued.
        await notify()
        say("Open Ovenlight to choose an app")
    }

    /// The outcome, where VoiceOver goes as it shows.
    private func say(_ words: String) {
        loading.stopAnimating()
        message.text = words
        done.isEnabled = true
        UIAccessibility.post(notification: .screenChanged, argument: message)
    }

    /// A way back, only if notifications are already allowed: this never asks, and says nothing
    /// of what was shared. A new share's takes the old one's place.
    static func notify() async {
        let center = UNUserNotificationCenter.current()
        guard await center.notificationSettings().authorizationStatus == .authorized else { return }
        let content = UNMutableNotificationContent()
        content.body = "Tap to choose where it goes"
        try? await center.add(UNNotificationRequest(identifier: ShareHandoff.notification, content: content, trigger: nil))
    }
}
