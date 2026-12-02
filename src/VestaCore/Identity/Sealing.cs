using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Vesta;

/// <summary>Bytes sealed to one recipient: ephemeral public key, nonce and AES-256-GCM ciphertext (all base64url).</summary>
public sealed record SealedBox(string Epk, string N, string Ct)
{
    public JsonObject ToJson() => new()
    {
        ["epk"] = Epk,
        ["n"] = N,
        ["ct"] = Ct,
    };

    public static SealedBox FromJson(JsonElement json)
    {
        if (json.ValueKind != JsonValueKind.Object
            || !json.TryGetProperty("epk", out JsonElement epk) || epk.ValueKind != JsonValueKind.String
            || !json.TryGetProperty("n", out JsonElement n) || n.ValueKind != JsonValueKind.String
            || !json.TryGetProperty("ct", out JsonElement ct) || ct.ValueKind != JsonValueKind.String)
            throw new FormatException("Malformed sealed box.");
        return new SealedBox(epk.GetString()!, n.GetString()!, ct.GetString()!);
    }
}

/// <summary>
/// Generic sealed box (PLANNING #35): encrypt arbitrary bytes to one recipient's X25519 public key. The same ECIES
/// construction as <see cref="ChannelCrypto.SealKey(ChannelKey, string, string, ReadOnlySpan{byte})"/>, generalised to any
/// plaintext and a caller-chosen AAD, with its own HKDF label so a sealed box and a sealed channel key can never be
/// confused: ephemeral X25519 × recipient X25519 → HKDF-SHA256(salt = epk ‖ recipientPub, info = "vesta-seal-v1")
/// → AES-256-GCM(plaintext, aad). Byte-compatible with <c>sealing.py</c>, <c>sealing.ts</c> and the Kotlin
/// <c>Sealing</c>. The AAD is not carried in the box: bind the context (ids, purpose, recipient) into it.
/// </summary>
public static class Sealing
{
    private const int TagBytes = 16;
    private const string SealInfo = "vesta-seal-v1";

    /// <summary>Seal <paramref name="plaintext"/> to <paramref name="recipientPublicKey"/> under <paramref name="aad"/>.</summary>
    public static SealedBox Seal(ReadOnlySpan<byte> plaintext, ReadOnlySpan<byte> recipientPublicKey, ReadOnlySpan<byte> aad)
    {
        using ChannelKeyPair ephemeral = ChannelKeyPair.Generate();
        return Seal(plaintext, recipientPublicKey, aad, ephemeral, RandomNumberGenerator.GetBytes(EncryptedPayload.NonceBytes));
    }

    /// <summary>Deterministic variant for tests and vectors.</summary>
    public static SealedBox Seal(ReadOnlySpan<byte> plaintext, ReadOnlySpan<byte> recipientPublicKey, ReadOnlySpan<byte> aad, ChannelKeyPair ephemeral, ReadOnlySpan<byte> nonce)
    {
        ArgumentNullException.ThrowIfNull(ephemeral);
        if (recipientPublicKey.Length != 32)
            throw new ArgumentException("Recipient X25519 public key must be 32 bytes.", nameof(recipientPublicKey));
        if (nonce.Length != EncryptedPayload.NonceBytes)
            throw new ArgumentException($"Nonce must be {EncryptedPayload.NonceBytes} bytes.", nameof(nonce));

        byte[] key = WrapKey(ephemeral.Agree(recipientPublicKey), ephemeral.PublicKey, recipientPublicKey);
        byte[] sealedBytes = new byte[plaintext.Length + TagBytes];
        try
        {
            using AesGcm aes = new(key, TagBytes);
            aes.Encrypt(nonce, plaintext, sealedBytes.AsSpan(0, plaintext.Length), sealedBytes.AsSpan(plaintext.Length), aad);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(key);
        }
        return new SealedBox(Base64Url.Encode(ephemeral.PublicKey), Base64Url.Encode(nonce), Base64Url.Encode(sealedBytes));
    }

    /// <summary>Open a box with the recipient's pair. Throws <see cref="CryptographicException"/> on a wrong recipient, AAD or tampering.</summary>
    public static byte[] Open(SealedBox box, ChannelKeyPair recipient, ReadOnlySpan<byte> aad)
    {
        ArgumentNullException.ThrowIfNull(box);
        ArgumentNullException.ThrowIfNull(recipient);

        byte[] epk;
        byte[] nonce;
        byte[] sealedBytes;
        try
        {
            epk = Base64Url.Decode(box.Epk);
            nonce = Base64Url.Decode(box.N);
            sealedBytes = Base64Url.Decode(box.Ct);
        }
        catch (FormatException e)
        {
            throw new CryptographicException("Malformed sealed box.", e);
        }
        if (epk.Length != 32 || nonce.Length != EncryptedPayload.NonceBytes || sealedBytes.Length < TagBytes)
            throw new CryptographicException("Malformed sealed box.");

        byte[] key = WrapKey(recipient.Agree(epk), epk, recipient.PublicKey);
        int length = sealedBytes.Length - TagBytes;
        byte[] plaintext = new byte[length];
        try
        {
            using AesGcm aes = new(key, TagBytes);
            aes.Decrypt(nonce, sealedBytes.AsSpan(0, length), sealedBytes.AsSpan(length), plaintext, aad);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(key);
        }
        return plaintext;
    }

    private static byte[] WrapKey(byte[] sharedSecret, ReadOnlySpan<byte> ephemeralPublicKey, ReadOnlySpan<byte> recipientPublicKey)
    {
        byte[] salt = new byte[ephemeralPublicKey.Length + recipientPublicKey.Length];
        ephemeralPublicKey.CopyTo(salt);
        recipientPublicKey.CopyTo(salt.AsSpan(ephemeralPublicKey.Length));
        try
        {
            return HKDF.DeriveKey(HashAlgorithmName.SHA256, sharedSecret, 32, salt, Encoding.UTF8.GetBytes(SealInfo));
        }
        finally
        {
            CryptographicOperations.ZeroMemory(sharedSecret);
        }
    }
}
