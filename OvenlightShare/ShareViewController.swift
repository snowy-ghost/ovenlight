import UIKit
import UniformTypeIdentifiers
import UserNotifications

/// Ovenlight's row in the share sheet. It saves what it's given for the picker, which shows past
/// the lock when the person next opens Ovenlight, and names no app, so the lock holds with
/// nothing to ask here. An extension may not open its app, so the person does.
final class ShareViewController: UIViewController {
    private let message = UILabel()

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground

        message.font = .preferredFont(forTextStyle: .title3)
        message.adjustsFontForContentSizeCategory = true
        message.numberOfLines = 0
        message.textAlignment = .center
        let done = UIButton(configuration: .filled(), primaryAction: UIAction(title: "Done") { [weak self] _ in
            self?.extensionContext?.completeRequest(returningItems: nil)
        })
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
            let item = await Self.item(from: extensionContext?.inputItems as? [NSExtensionItem] ?? [])
            guard !item.isEmpty else {
                message.text = "Ovenlight takes links and text, not files."
                return
            }
            do {
                try ShareHandoff().write(item)
                message.text = "Open Ovenlight to choose an app"
                Self.notify()
            } catch {
                message.text = "Ovenlight couldn’t take this. Share it again."
            }
        }
    }

    /// The first web URL and the first text it's given. A file's URL is not a share's: this
    /// version takes no files, and Ovenlight never sends one on someone's say.
    private static func item(from inputs: [NSExtensionItem]) async -> ShareItem {
        var title = "", text = "", url = ""
        for input in inputs {
            if title.isEmpty { title = input.attributedTitle?.string ?? "" }
            if text.isEmpty { text = input.attributedContentText?.string ?? "" }
            for provider in input.attachments ?? [] {
                if url.isEmpty, provider.hasItemConformingToTypeIdentifier(UTType.url.identifier),
                   let found = await load(URL.self, from: provider), ["http", "https"].contains(found.scheme?.lowercased()) {
                    url = found.absoluteString
                } else if provider.hasItemConformingToTypeIdentifier(UTType.plainText.identifier),
                          !provider.hasItemConformingToTypeIdentifier(UTType.url.identifier),
                          let found = await load(String.self, from: provider), !found.isEmpty {
                    // What the provider holds is what was chosen; the content text is often only a caption.
                    text = found
                }
            }
        }
        return ShareItem(title: title, text: text, url: url)
    }

    private static func load<T: _ObjectiveCBridgeable>(_ type: T.Type, from provider: NSItemProvider) async -> T? where T._ObjectiveCType: NSItemProviderReading {
        await withCheckedContinuation { continuation in
            _ = provider.loadObject(ofClass: type) { value, _ in continuation.resume(returning: value) }
        }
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
