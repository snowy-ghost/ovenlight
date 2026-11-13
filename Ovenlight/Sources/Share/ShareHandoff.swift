import Foundation
import UniformTypeIdentifiers

/// What a share sheet gave Ovenlight: text and links only.
struct ShareItem: Codable, Equatable {
    var title: String
    var text: String
    var url: String

    /// Each field keeps this much. It's past every size a share can be sent at
    /// (`ShareTarget.maxBody`), so a cut item can't go out as if it were whole: it's too long.
    static let maxFieldBytes = 65 * 1024

    /// A text that is exactly one web URL is that URL, as many apps share a link.
    init(title: String = "", text: String = "", url: String = "") {
        self.title = Self.cleaned(title)
        self.text = Self.cleaned(text)
        self.url = Self.cleaned(url)
        if self.url.isEmpty, Self.isWebURL(self.text) {
            self.url = self.text
            self.text = ""
        }
    }

    /// Whether there's anything to send: a title alone lists no app.
    var hasContent: Bool { !text.isEmpty || !url.isEmpty }

    static func isWebURL(_ text: String) -> Bool {
        guard !text.contains(where: \.isWhitespace), let url = URL(string: text), url.host?.isEmpty == false else { return false }
        return ["http", "https"].contains(url.scheme?.lowercased())
    }

    private static func cleaned(_ field: String) -> String {
        let trimmed = field.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.utf8.count > maxFieldBytes ? String(decoding: trimmed.utf8.prefix(maxFieldBytes), as: UTF8.self) : trimmed
    }
}

extension ShareItem {
    /// The first web URL and the first text a share sheet gives, and whether a link or text
    /// failed to load. A file's URL is not a share's: this version takes no files, and
    /// Ovenlight never sends one on someone's say.
    static func from(_ inputs: [NSExtensionItem]) async -> (item: ShareItem, unread: Bool) {
        var title = "", text = "", url = ""
        var tookText = false, unread = false
        for input in inputs {
            if title.isEmpty { title = input.attributedTitle?.string ?? "" }
            if text.isEmpty { text = input.attributedContentText?.string ?? "" }
            for provider in input.attachments ?? [] {
                if provider.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
                    guard url.isEmpty else { continue }
                    guard let found = await load(URL.self, from: provider) else { unread = true; continue }
                    if ["http", "https"].contains(found.scheme?.lowercased()) { url = found.absoluteString }
                } else if !tookText, provider.hasItemConformingToTypeIdentifier(UTType.plainText.identifier) {
                    guard let found = await self.text(from: provider) else { unread = true; continue }
                    // What the provider holds is what was chosen: the content text is often only a caption.
                    if !found.isEmpty {
                        text = found
                        tookText = true
                    }
                }
            }
        }
        return (ShareItem(title: title, text: text, url: url), unread)
    }

    /// Whether a share brought a file, which this version doesn't take: one named by its URL, or
    /// anything that's neither text nor a link.
    static func holdsAFile(_ inputs: [NSExtensionItem]) -> Bool {
        inputs.contains { input in
            (input.attachments ?? []).contains { provider in
                provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier)
                    || ![UTType.plainText, .url].contains { provider.hasItemConformingToTypeIdentifier($0.identifier) }
            }
        }
    }

    /// A text that comes as a file, read only so far, so a huge one never loads whole. One
    /// longer is cut there only while the cut, trimmed, still fills a field, so the picker says
    /// it's too long; otherwise it's unread (nil), since a cut that ends in white space would
    /// trim to something short enough to go out as if it were whole. One that comes as no file
    /// (an app that hands over a string object) loads whole, and is cut to a field all the same.
    private static let maxTextFileBytes = ShareItem.maxFieldBytes * 16

    private static func text(from provider: NSItemProvider) async -> String? {
        let utf8 = UTType.utf8PlainText.identifier
        guard provider.hasItemConformingToTypeIdentifier(utf8) else { return await load(String.self, from: provider) }
        let read: Data? = await withCheckedContinuation { continuation in
            _ = provider.loadFileRepresentation(forTypeIdentifier: utf8) { file, _ in
                let handle = file.flatMap { try? FileHandle(forReadingFrom: $0) }
                let data = try? handle?.read(upToCount: maxTextFileBytes + 1)
                try? handle?.close()
                continuation.resume(returning: data)
            }
        }
        guard let read else { return await load(String.self, from: provider) }
        let text = String(decoding: read.prefix(maxTextFileBytes), as: UTF8.self)
        guard read.count > maxTextFileBytes else { return text }
        return text.trimmingCharacters(in: .whitespacesAndNewlines).utf8.count > ShareItem.maxFieldBytes ? text : nil
    }

    private static func load<T: _ObjectiveCBridgeable>(_ type: T.Type, from provider: NSItemProvider) async -> T? where T._ObjectiveCType: NSItemProviderReading {
        await withCheckedContinuation { continuation in
            _ = provider.loadObject(ofClass: type) { value, _ in continuation.resume(returning: value) }
        }
    }
}

/// The one file a share rests in between the share sheet and the picker: readable only while
/// the phone is unlocked, and out of backups. Writing replaces it, so one item at most is ever
/// at rest. The app and its share extension share the folder through their App Group.
struct ShareHandoff {
    static let appGroup = "group.com.snowyghost.ovenlight"
    /// The notification that leads back to the picker. It goes with the share it's for.
    static let notification = "share"

    let directory: URL?

    init(directory: URL? = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: Self.appGroup)?
        .appendingPathComponent("Share", isDirectory: true)) {
        self.directory = directory
    }

    var file: URL? { directory?.appendingPathComponent("item.json") }
    static let writeOptions: Data.WritingOptions = [.atomic, .completeFileProtection]

    func write(_ item: ShareItem) throws {
        guard var directory, let file else { throw CocoaError(.fileNoSuchFile) }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        // On the folder, since each write puts a new file in it.
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try directory.setResourceValues(values)
        try JSONEncoder().encode(item).write(to: file, options: Self.writeOptions)
    }

    func read() -> ShareItem? {
        guard let file, let data = try? Data(contentsOf: file) else { return nil }
        return try? JSONDecoder().decode(ShareItem.self, from: data)
    }

    func delete() {
        guard let file else { return }
        try? FileManager.default.removeItem(at: file)
    }
}
