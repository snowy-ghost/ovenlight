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
    private let message = UILabel()
    private lazy var done = UIButton(configuration: .filled(), primaryAction: UIAction(title: "Done") { [weak self] _ in
        self?.extensionContext?.completeRequest(returningItems: nil)
    })

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground

        message.font = .preferredFont(forTextStyle: .title3)
        message.adjustsFontForContentSizeCategory = true
        message.numberOfLines = 0
        message.textAlignment = .center
        // Until the outcome shows: ending the extension sooner could end it before the share is saved.
        done.isEnabled = false
        let stack = UIStackView(arrangedSubviews: [message, done])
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
            let item = await ShareItem.from(extensionContext?.inputItems as? [NSExtensionItem] ?? [])
            if !item.hasContent {
                say("Ovenlight takes links and text, not files.")
            } else if (try? ShareHandoff().write(item)) != nil {
                say("Open Ovenlight to choose an app")
                Self.notify()
            } else {
                say("Ovenlight couldn’t take this. Share it again.")
            }
        }
    }

    /// The outcome, where VoiceOver goes as it shows.
    private func say(_ words: String) {
        message.text = words
        done.isEnabled = true
        UIAccessibility.post(notification: .screenChanged, argument: message)
    }

    /// A way back, only if notifications are already allowed: this never asks, and says nothing
    /// of what was shared. A new share's takes the old one's place.
    private static func notify() {
        let center = UNUserNotificationCenter.current()
        center.getNotificationSettings { settings in
            guard settings.authorizationStatus == .authorized else { return }
            let content = UNMutableNotificationContent()
            content.body = "Tap to choose where it goes"
            center.add(UNNotificationRequest(identifier: ShareHandoff.notification, content: content, trigger: nil))
        }
    }
}
