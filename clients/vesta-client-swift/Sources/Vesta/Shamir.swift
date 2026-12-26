import Foundation

public struct ShamirShare: Sendable, Equatable {
    /// 1 to 255.
    public let index: Int
    public let value: Data

    public init(index: Int, value: Data) throws {
        guard (1...Shamir.maxShares).contains(index), !value.isEmpty else {
            throw VestaError.invalidArgument("A Shamir share has an index of 1 to 255 and at least one byte.")
        }
        self.index = index
        self.value = value
    }

    /// Reads the form ``encoded`` gives.
    public init(encoded: Data) throws {
        guard let first = encoded.first else { throw VestaError.invalidArgument("A Shamir share cannot be empty.") }
        try self.init(index: Int(first), value: Data(encoded.dropFirst()))
    }

    /// The index byte followed by the value.
    public var encoded: Data { Data([UInt8(index)]) + value }
}

/// Splits a secret into shares, of which a chosen number rebuild it and fewer reveal nothing. Compatible with the other SDKs.
public enum Shamir {
    public static let maxShares = 255

    /// Splits `secret` into `shares` shares, any `threshold` of which rebuild it.
    public static func split(_ secret: Data, shares: Int, threshold: Int) throws -> [ShamirShare] {
        guard !secret.isEmpty, threshold >= 1, threshold <= shares, shares <= maxShares else {
            throw VestaError.invalidArgument("Shamir needs a secret and 1 <= threshold <= shares <= \(maxShares).")
        }
        return try split(secret, shares: shares, threshold: threshold, coefficients: randomBytes(secret.count * (threshold - 1)))
    }

    static func split(_ secret: Data, shares: Int, threshold: Int, coefficients: Data) throws -> [ShamirShare] {
        let degree: Int = threshold - 1
        let coefficients = [UInt8](coefficients)
        return try (1...shares).map { x in
            let value: [UInt8] = secret.enumerated().map { index, byte in
                var y: UInt8 = 0
                for power in (0..<degree).reversed() { y = multiply(y, UInt8(x)) ^ coefficients[index * degree + power] }
                return multiply(y, UInt8(x)) ^ byte
            }
            return try ShamirShare(index: x, value: Data(value))
        }
    }

    /// Rebuilds the secret. Too few shares give a wrong secret, not an error, so authenticate what the secret protects.
    public static func combine(_ shares: [ShamirShare]) throws -> Data {
        guard let length = shares.first?.value.count, shares.allSatisfy({ $0.value.count == length }),
            Set(shares.map(\.index)).count == shares.count
        else { throw VestaError.invalidArgument("Shamir shares must have different indexes and the same length.") }
        var secret = [UInt8](repeating: 0, count: length)
        for share in shares {
            // The Lagrange basis at 0. Subtraction is XOR in GF(2^8).
            var numerator: UInt8 = 1
            var denominator: UInt8 = 1
            for other in shares where other.index != share.index {
                numerator = multiply(numerator, UInt8(other.index))
                denominator = multiply(denominator, UInt8(other.index ^ share.index))
            }
            let basis: UInt8 = multiply(numerator, inverse(denominator))
            for (position, byte) in share.value.enumerated() { secret[position] ^= multiply(byte, basis) }
        }
        return Data(secret)
    }

    // GF(2^8) with the AES polynomial, without branches so the time does not depend on the secret.
    static func multiply(_ a: UInt8, _ b: UInt8) -> UInt8 {
        var (x, y, result) = (a, b, UInt8(0))
        for _ in 0..<8 {
            result ^= (0 &- (y & 1)) & x
            x = (x << 1) ^ ((0 &- (x >> 7)) & 0x1B)
            y >>= 1
        }
        return result
    }

    // a^254 = a^-1.
    static func inverse(_ a: UInt8) -> UInt8 {
        var (result, power, exponent) = (UInt8(1), a, 254)
        while exponent != 0 {
            if exponent & 1 != 0 { result = multiply(result, power) }
            power = multiply(power, power)
            exponent >>= 1
        }
        return result
    }
}
