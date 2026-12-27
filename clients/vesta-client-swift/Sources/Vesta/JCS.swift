import Foundation

/// RFC 8785 JSON Canonicalization Scheme. Every Vesta SDK produces the same bytes, which is what makes event
/// signatures portable between them.
public enum JCS {
    public enum CanonicalizationError: Error, Equatable {
        case nonFiniteNumber
    }

    public static func canonicalize(_ value: JSONValue) throws -> String {
        var out = ""
        try write(value, to: &out)
        return out
    }

    private static func write(_ value: JSONValue, to out: inout String) throws {
        switch value {
        case .null: out += "null"
        case .bool(let flag): out += flag ? "true" : "false"
        case .number(let number): out += try formatNumber(number)
        case .string(let text): writeString(text, to: &out)
        case .array(let elements):
            out += "["
            for (index, element) in elements.enumerated() {
                if index > 0 { out += "," }
                try write(element, to: &out)
            }
            out += "]"
        case .object(let members):
            out += "{"
            // Swift compares strings by Unicode scalar; the RFC wants UTF-16 code units.
            let keys: [String] = members.keys.sorted { $0.utf16.lexicographicallyPrecedes($1.utf16) }
            for (index, key) in keys.enumerated() {
                if index > 0 { out += "," }
                writeString(key, to: &out)
                out += ":"
                try write(members[key] ?? .null, to: &out)
            }
            out += "}"
        }
    }

    private static func writeString(_ text: String, to out: inout String) {
        out += "\""
        for scalar in text.unicodeScalars {
            switch scalar {
            case "\"": out += "\\\""
            case "\\": out += "\\\\"
            case "\u{08}": out += "\\b"
            case "\t": out += "\\t"
            case "\n": out += "\\n"
            case "\u{0C}": out += "\\f"
            case "\r": out += "\\r"
            case _ where scalar.value < 0x20:
                let hex = String(scalar.value, radix: 16)
                out += "\\u" + String(repeating: "0", count: 4 - hex.count) + hex
            default: out.unicodeScalars.append(scalar)
            }
        }
        out += "\""
    }

    /// ECMAScript `Number::toString`, as section 3.2.2.3 requires.
    static func formatNumber(_ value: Double) throws -> String {
        guard value.isFinite else { throw CanonicalizationError.nonFiniteNumber }
        if value == 0 { return "0" }

        // `description` already has the shortest digits that round-trip; only the layout differs from ECMAScript.
        let parts = value.magnitude.description.lowercased().split(separator: "e")
        let mantissa = parts[0].split(separator: ".", omittingEmptySubsequences: false)
        let fraction: Substring = mantissa.count > 1 ? mantissa[1] : ""
        let exponent: Int = parts.count > 1 ? Int(parts[1]) ?? 0 : 0
        let allDigits = String(mantissa[0]) + fraction
        let leadingZeros: Int = allDigits.prefix { $0 == "0" }.count
        var digits = String(allDigits.dropFirst(leadingZeros))
        while digits.hasSuffix("0") { digits.removeLast() }

        let k: Int = digits.count
        let n: Int = mantissa[0].count + exponent - leadingZeros
        let body: String
        switch n {
        case k...max(k, 21) where n <= 21:
            body = digits + String(repeating: "0", count: n - k)
        case 1...21:
            body = digits.prefix(n) + "." + digits.dropFirst(n)
        case -5...0:
            body = "0." + String(repeating: "0", count: -n) + digits
        default:
            let scientific: String = k == 1 ? digits : digits.prefix(1) + "." + digits.dropFirst()
            body = scientific + "e" + (n > 0 ? "+" : "-") + String(abs(n - 1))
        }
        return (value < 0 ? "-" : "") + body
    }
}
