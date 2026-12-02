using System.Security.Cryptography;

namespace Vesta;

/// <summary>One Shamir share: its x coordinate <see cref="Index"/> (1..255) and one byte of f(index) per secret byte.</summary>
public sealed record ShamirShare(int Index, byte[] Value)
{
    /// <summary><c>index || value</c>.</summary>
    public byte[] ToBytes()
    {
        byte[] result = new byte[Value.Length + 1];
        result[0] = (byte)Index;
        Value.CopyTo(result, 1);
        return result;
    }

    /// <summary>Parse <see cref="ToBytes"/> output; throws <see cref="ArgumentException"/> if it is malformed.</summary>
    public static ShamirShare FromBytes(ReadOnlySpan<byte> data)
    {
        if (data.Length < 2)
            throw new ArgumentException("A Shamir share has an index byte and at least one value byte.", nameof(data));
        if (data[0] == 0)
            throw new ArgumentException("A Shamir share index must be 1..255.", nameof(data));
        return new ShamirShare(data[0], data[1..].ToArray());
    }
}

/// <summary>
/// Shamir secret sharing over GF(256) (PLANNING #35, Feature K): split a secret into <c>n</c> shares so that any
/// <c>k</c> of them rebuild it and <c>k − 1</c> reveal nothing. Byte-compatible with <c>shamir.py</c>,
/// <c>shamir.ts</c> and the Kotlin <c>Shamir</c>; the shared vectors live in the four test suites.
/// <list type="bullet">
/// <item>Field GF(2^8) with the AES polynomial x^8 + x^4 + x^3 + x + 1 (0x11B).</item>
/// <item>Each secret byte s gets its own polynomial f(x) = s + c1·x + … + c(k−1)·x^(k−1); share x (1..n) holds f(x).</item>
/// <item>A share's byte form is <c>index || value</c>.</item>
/// </list>
/// <see cref="Combine"/> cannot tell whether it got enough shares: fewer than <c>k</c> give a wrong secret, not an
/// error. Authenticate what the secret protects (e.g. AES-GCM under it) to detect that.
/// </summary>
public static class Shamir
{
    public const int MaxShares = 255;

    /// <summary>Split <paramref name="secret"/> into <paramref name="shares"/> shares, any <paramref name="threshold"/> of which rebuild it.</summary>
    public static IReadOnlyList<ShamirShare> Split(ReadOnlySpan<byte> secret, int shares, int threshold)
    {
        ValidateCounts(secret, shares, threshold);
        byte[] coefficients = RandomNumberGenerator.GetBytes(secret.Length * (threshold - 1));
        try
        {
            return Split(secret, shares, threshold, coefficients);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(coefficients);
        }
    }

    /// <summary>
    /// Deterministic variant for tests and vectors: <paramref name="coefficients"/> is <c>secret.Length * (threshold − 1)</c>
    /// bytes, and secret byte i uses <c>coefficients[i*(k−1) .. (i+1)*(k−1))</c> as c1..c(k−1).
    /// </summary>
    public static IReadOnlyList<ShamirShare> Split(ReadOnlySpan<byte> secret, int shares, int threshold, ReadOnlySpan<byte> coefficients)
    {
        ValidateCounts(secret, shares, threshold);
        int degree = threshold - 1;
        if (coefficients.Length != secret.Length * degree)
            throw new ArgumentException($"Coefficients must be {secret.Length * degree} bytes.", nameof(coefficients));

        List<ShamirShare> result = new(shares);
        for (int x = 1; x <= shares; x++)
        {
            byte[] value = new byte[secret.Length];
            for (int i = 0; i < secret.Length; i++)
            {
                // Horner's rule from the highest coefficient down to the secret byte.
                int y = 0;
                for (int j = degree - 1; j >= 0; j--)
                    y = Mul(y, x) ^ coefficients[(i * degree) + j];
                value[i] = (byte)(Mul(y, x) ^ secret[i]);
            }
            result.Add(new ShamirShare(x, value));
        }
        return result;
    }

    /// <summary>Rebuild the secret (Lagrange interpolation at x = 0). Give at least the threshold number of shares.</summary>
    public static byte[] Combine(IReadOnlyList<ShamirShare> shares)
    {
        ArgumentNullException.ThrowIfNull(shares);
        if (shares.Count == 0)
            throw new ArgumentException("Need at least one share.", nameof(shares));
        int length = shares[0].Value.Length;
        HashSet<int> indices = [];
        foreach (ShamirShare share in shares)
        {
            if (share.Index is < 1 or > MaxShares)
                throw new ArgumentException("A Shamir share index must be 1..255.", nameof(shares));
            if (!indices.Add(share.Index))
                throw new ArgumentException($"Duplicate share index {share.Index}.", nameof(shares));
            if (share.Value.Length != length || length == 0)
                throw new ArgumentException("All shares must have the same non-zero length.", nameof(shares));
        }

        byte[] secret = new byte[length];
        foreach (ShamirShare share in shares)
        {
            // Lagrange basis at 0: prod(xj / (xj - xi)); subtraction is XOR in GF(2^8).
            int numerator = 1;
            int denominator = 1;
            foreach (ShamirShare other in shares)
            {
                if (other.Index == share.Index)
                    continue;
                numerator = Mul(numerator, other.Index);
                denominator = Mul(denominator, other.Index ^ share.Index);
            }
            int basis = Mul(numerator, Inverse(denominator));
            for (int i = 0; i < length; i++)
                secret[i] ^= (byte)Mul(share.Value[i], basis);
        }
        return secret;
    }

    private static void ValidateCounts(ReadOnlySpan<byte> secret, int shares, int threshold)
    {
        if (secret.IsEmpty)
            throw new ArgumentException("Secret must not be empty.", nameof(secret));
        if (threshold < 1 || threshold > shares || shares > MaxShares)
            throw new ArgumentOutOfRangeException(nameof(threshold), $"Need 1 <= threshold <= shares <= {MaxShares}, got threshold={threshold}, shares={shares}.");
    }

    // Branch-free shift-and-add, so the time does not depend on the secret bytes.
    internal static int Mul(int a, int b)
    {
        int result = 0;
        for (int i = 0; i < 8; i++)
        {
            result ^= -(b & 1) & a;
            a = ((a << 1) ^ (-(a >> 7) & 0x11B)) & 0xFF;
            b >>= 1;
        }
        return result & 0xFF;
    }

    // a^254 = a^-1 in GF(2^8) (a != 0).
    internal static int Inverse(int a)
    {
        int result = 1;
        int power = a;
        for (int exponent = 254; exponent != 0; exponent >>= 1)
        {
            if ((exponent & 1) != 0)
                result = Mul(result, power);
            power = Mul(power, power);
        }
        return result;
    }
}
