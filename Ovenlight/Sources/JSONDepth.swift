import Foundation

extension Data {
    /// The deepest JSON from outside the app may nest. Foundation stops only at 512, and
    /// JSONSerialization runs out of a 512 KB stack, as a task's thread has, before that,
    /// which ends the app. No format Ovenlight reads nests past about 6.
    static let maxJSONDepth = 64

    /// These bytes, for a decoder to read as JSON that came from outside the app: past
    /// `limit`, or with brackets that don't balance, they are malformed, as a decoder says. A
    /// count of brackets outside strings, which also refuses a NUL, as UTF-16 or UTF-32 JSON
    /// holds and the count would misread.
    func shallowJSON(limit: Int = maxJSONDepth) throws -> Data {
        let malformed = DecodingError.dataCorrupted(.init(codingPath: [], debugDescription: "JSON nested past \(limit)"))
        try withUnsafeBytes { bytes in
            var depth = 0
            var inString = false
            var escaped = false
            for byte in bytes {
                guard byte != 0 else { throw malformed }
                if inString {
                    if escaped {
                        escaped = false
                    } else if byte == UInt8(ascii: "\\") {
                        escaped = true
                    } else if byte == UInt8(ascii: "\"") {
                        inString = false
                    }
                    continue
                }
                switch byte {
                case UInt8(ascii: "\""): inString = true
                case UInt8(ascii: "{"), UInt8(ascii: "["): depth += 1
                case UInt8(ascii: "}"), UInt8(ascii: "]"): depth -= 1
                default: continue
                }
                guard (0...limit).contains(depth) else { throw malformed }
            }
            guard depth == 0 else { throw malformed }
        }
        return self
    }
}
