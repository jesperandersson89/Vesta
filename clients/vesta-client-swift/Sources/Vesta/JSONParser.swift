import Foundation

/// A strict JSON parser.
///
/// Foundation refuses a whole document over one number that does not fit a double, such as `1e999`. A page of history must not
/// become unreadable because one stranger published that, so here it becomes infinity and only that event is left out.
struct JSONParser {
    struct SyntaxError: Error, Equatable {
        var offset: Int
    }

    // Deeper than any relay accepts, and shallow enough for the stack.
    private static let maxDepth = 128

    private let bytes: [UInt8]
    private var index = 0
    private var depth = 0

    static func parse(_ data: some Sequence<UInt8>) throws -> JSONValue {
        var parser = JSONParser(bytes: Array(data))
        let value: JSONValue = try parser.value()
        parser.skipSpace()
        guard parser.index == parser.bytes.count else { throw parser.failure }
        return value
    }

    private init(bytes: [UInt8]) { self.bytes = bytes }

    private var failure: SyntaxError { SyntaxError(offset: index) }

    private var next: UInt8? { index < bytes.count ? bytes[index] : nil }

    private mutating func skipSpace() {
        while let byte = next, byte == 0x20 || byte == 0x0A || byte == 0x0D || byte == 0x09 { index += 1 }
    }

    private mutating func take(_ byte: UInt8) -> Bool {
        guard next == byte else { return false }
        index += 1
        return true
    }

    private mutating func expect(_ text: StaticString) throws {
        for offset in 0..<text.utf8CodeUnitCount where !take(text.utf8Start[offset]) { throw failure }
    }

    private mutating func value() throws -> JSONValue {
        skipSpace()
        switch next {
        case UInt8(ascii: "{"): return try nested { try $0.object() }
        case UInt8(ascii: "["): return try nested { try $0.array() }
        case UInt8(ascii: "\""): return .string(try string())
        case UInt8(ascii: "t"):
            try expect("true")
            return .bool(true)
        case UInt8(ascii: "f"):
            try expect("false")
            return .bool(false)
        case UInt8(ascii: "n"):
            try expect("null")
            return .null
        default: return .number(try number())
        }
    }

    private mutating func nested(_ body: (inout JSONParser) throws -> JSONValue) throws -> JSONValue {
        index += 1
        depth += 1
        defer { depth -= 1 }
        guard depth <= Self.maxDepth else { throw failure }
        return try body(&self)
    }

    private mutating func object() throws -> JSONValue {
        var members: [String: JSONValue] = [:]
        skipSpace()
        if take(UInt8(ascii: "}")) { return .object(members) }
        repeat {
            skipSpace()
            let key: String = try string()
            skipSpace()
            guard take(UInt8(ascii: ":")) else { throw failure }
            members[key] = try value()
            skipSpace()
        } while take(UInt8(ascii: ","))
        guard take(UInt8(ascii: "}")) else { throw failure }
        return .object(members)
    }

    private mutating func array() throws -> JSONValue {
        var elements: [JSONValue] = []
        skipSpace()
        if take(UInt8(ascii: "]")) { return .array(elements) }
        repeat {
            elements.append(try value())
            skipSpace()
        } while take(UInt8(ascii: ","))
        guard take(UInt8(ascii: "]")) else { throw failure }
        return .array(elements)
    }

    private mutating func digits() throws {
        let start: Int = index
        while let byte = next, (0x30...0x39).contains(byte) { index += 1 }
        if index == start { throw failure }
    }

    private mutating func number() throws -> Double {
        let start: Int = index
        _ = take(UInt8(ascii: "-"))
        if !take(UInt8(ascii: "0")) { try digits() }
        if take(UInt8(ascii: ".")) { try digits() }
        if take(UInt8(ascii: "e")) || take(UInt8(ascii: "E")) {
            if !take(UInt8(ascii: "+")) { _ = take(UInt8(ascii: "-")) }
            try digits()
        }
        guard let value = Double(String(decoding: bytes[start..<index], as: UTF8.self)) else { throw failure }
        return value
    }

    private mutating func string() throws -> String {
        guard take(UInt8(ascii: "\"")) else { throw failure }
        var text = ""
        var start: Int = index
        while let byte = next {
            switch byte {
            case UInt8(ascii: "\""):
                text += String(decoding: bytes[start..<index], as: UTF8.self)
                index += 1
                return text
            case UInt8(ascii: "\\"):
                text += String(decoding: bytes[start..<index], as: UTF8.self)
                index += 1
                text.unicodeScalars.append(try escape())
                start = index
            case 0..<0x20: throw failure
            default: index += 1
            }
        }
        throw failure
    }

    private mutating func escape() throws -> Unicode.Scalar {
        guard let byte = next else { throw failure }
        index += 1
        switch byte {
        case UInt8(ascii: "\""): return "\""
        case UInt8(ascii: "\\"): return "\\"
        case UInt8(ascii: "/"): return "/"
        case UInt8(ascii: "b"): return "\u{08}"
        case UInt8(ascii: "f"): return "\u{0C}"
        case UInt8(ascii: "n"): return "\n"
        case UInt8(ascii: "r"): return "\r"
        case UInt8(ascii: "t"): return "\t"
        case UInt8(ascii: "u"): break
        default: throw failure
        }
        let unit: UInt32 = try hexUnit()
        if let scalar = Unicode.Scalar(unit) { return scalar }
        // Half of a surrogate pair. Without its other half it stands for nothing.
        let afterHigh: Int = index
        if unit < 0xDC00, take(UInt8(ascii: "\\")), take(UInt8(ascii: "u")) {
            let low: UInt32 = try hexUnit()
            if (0xDC00...0xDFFF).contains(low), let scalar = Unicode.Scalar(0x10000 + (unit - 0xD800) << 10 + (low - 0xDC00)) { return scalar }
        }
        index = afterHigh
        return "\u{FFFD}"
    }

    private mutating func hexUnit() throws -> UInt32 {
        var unit: UInt32 = 0
        for _ in 0..<4 {
            guard let byte = next, let digit = Character(Unicode.Scalar(byte)).hexDigitValue else { throw failure }
            unit = unit << 4 | UInt32(digit)
            index += 1
        }
        return unit
    }
}
