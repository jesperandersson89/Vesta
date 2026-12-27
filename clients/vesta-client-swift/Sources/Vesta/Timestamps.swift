import Foundation

enum Timestamps {
    /// The current instant with millisecond precision.
    static func now() -> String {
        let millis = Int64((Date().timeIntervalSince1970 * 1000).rounded(.down))
        let fraction = String(millis % 1000)
        return format(seconds: millis / 1000).dropLast() + "." + String(repeating: "0", count: 3 - fraction.count) + fraction + "Z"
    }

    /// Whole seconds since 1970 for an ISO 8601 timestamp with a zone, or nil. `ISO8601DateFormatter` rejects the
    /// seven-digit fractions that .NET relays send, so this parses by hand.
    static func parseSeconds(_ text: String) -> Int64? {
        let pattern = /(\d{4})-(\d\d)-(\d\d)[Tt](\d\d):(\d\d)(?::(\d\d)(?:\.\d+)?)?(?:([Zz])|([+-])(\d\d):?(\d\d))/
        guard let match = text.wholeMatch(of: pattern)?.output,
            let year = Int64(match.1), let month = Int64(match.2), let day = Int64(match.3),
            let hour = Int64(match.4), let minute = Int64(match.5),
            let second = Int64(match.6 ?? "0"),
            (1...12).contains(month), (1...31).contains(day), hour < 24, minute < 60, second < 60
        else { return nil }

        var offset: Int64 = 0
        if let sign = match.8, let hours = match.9.flatMap({ Int64($0) }), let minutes = match.10.flatMap({ Int64($0) }) {
            offset = (hours * 3600 + minutes * 60) * (sign == "-" ? -1 : 1)
        }
        return days(year: year, month: month, day: day) * 86400 + hour * 3600 + minute * 60 + second - offset
    }

    static func format(seconds: Int64) -> String {
        let day: Int64 = seconds >= 0 ? seconds / 86400 : (seconds - 86399) / 86400
        let time: Int64 = seconds - day * 86400
        let (year, month, dayOfMonth) = civil(days: day)
        return pad(year, 4) + "-" + pad(month, 2) + "-" + pad(dayOfMonth, 2) + "T"
            + pad(time / 3600, 2) + ":" + pad(time / 60 % 60, 2) + ":" + pad(time % 60, 2) + "Z"
    }

    private static func pad(_ value: Int64, _ width: Int) -> String {
        let text = String(value)
        return String(repeating: "0", count: max(0, width - text.count)) + text
    }

    // Proleptic Gregorian conversions, counting years from March so the leap day comes last.
    private static func days(year: Int64, month: Int64, day: Int64) -> Int64 {
        let y: Int64 = month <= 2 ? year - 1 : year
        let era: Int64 = (y >= 0 ? y : y - 399) / 400
        let yearOfEra: Int64 = y - era * 400
        let dayOfYear: Int64 = (153 * (month + (month > 2 ? -3 : 9)) + 2) / 5 + day - 1
        return era * 146_097 + yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear - 719_468
    }

    private static func civil(days: Int64) -> (Int64, Int64, Int64) {
        let z: Int64 = days + 719_468
        let era: Int64 = (z >= 0 ? z : z - 146_096) / 146_097
        let dayOfEra: Int64 = z - era * 146_097
        let yearOfEra: Int64 = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36524 - dayOfEra / 146_096) / 365
        let dayOfYear: Int64 = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        let shifted: Int64 = (5 * dayOfYear + 2) / 153
        let month: Int64 = shifted < 10 ? shifted + 3 : shifted - 9
        return (yearOfEra + era * 400 + (month <= 2 ? 1 : 0), month, dayOfYear - (153 * shifted + 2) / 5 + 1)
    }
}
