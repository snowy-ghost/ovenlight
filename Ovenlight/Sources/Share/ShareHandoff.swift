import Foundation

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

    var isEmpty: Bool { title.isEmpty && text.isEmpty && url.isEmpty }

    static func isWebURL(_ text: String) -> Bool {
        guard !text.contains(where: \.isWhitespace), let url = URL(string: text), url.host?.isEmpty == false else { return false }
        return ["http", "https"].contains(url.scheme?.lowercased())
    }

    private static func cleaned(_ field: String) -> String {
        let trimmed = field.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.utf8.count > maxFieldBytes ? String(decoding: trimmed.utf8.prefix(maxFieldBytes), as: UTF8.self) : trimmed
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

    func write(_ item: ShareItem) throws {
        guard var directory, let file else { throw CocoaError(.fileNoSuchFile) }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        // On the folder, since each write puts a new file in it.
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try directory.setResourceValues(values)
        try JSONEncoder().encode(item).write(to: file, options: [.atomic, .completeFileProtection])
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
