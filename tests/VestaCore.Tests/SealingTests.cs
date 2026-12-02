using System.Security.Cryptography;
using System.Text.Json;
using Vesta;

namespace VestaCore.Tests;

/// <summary>Shared #35 sealed-box vectors; pinned identically in <c>test_sealing.py</c>, <c>sealing.test.mjs</c> and <c>SealingTests.kt</c>.</summary>
public class SealingTests
{
    private static readonly byte[] SeedB = Enumerable.Range(32, 32).Select(i => (byte)i).ToArray();
    private const string X25519PubB = "N1z9KAjpCNOuEulV1jAnYyChQxyuXMaA5ILsIluV7ms";
    private static readonly byte[] EphPriv = Enumerable.Repeat((byte)0x07, 32).ToArray();
    private const string EphPub = "E75P6uryBMf9M1j8nAByGIHRdCeBKCJ-xnTzf3_pe20";
    private static readonly byte[] Nonce = Enumerable.Range(16, 12).Select(i => (byte)i).ToArray();
    private static readonly byte[] Plaintext = "hello sealed box"u8.ToArray();
    private static readonly byte[] Aad = "vesta-test-aad"u8.ToArray();
    private const string ExpectedCt = "13B0KwaQSZ5UepiXNTWyWQkBk2llnhNFcvfmehOtOcQ";

    [Fact]
    public void Seal_WithFixedEphemeralAndNonce_MatchesVector()
    {
        using ChannelKeyPair ephemeral = ChannelKeyPair.FromPrivateKey(EphPriv);
        using ChannelKeyPair recipient = ChannelKeyPair.FromSeed(SeedB);

        SealedBox box = Sealing.Seal(Plaintext, Base64Url.Decode(X25519PubB), Aad, ephemeral, Nonce);

        Assert.Equal(new SealedBox(EphPub, Base64Url.Encode(Nonce), ExpectedCt), box);
        Assert.Equal(Plaintext, Sealing.Open(box, recipient, Aad));
    }

    [Fact]
    public void Seal_RandomEphemeral_RoundTripsThroughJson()
    {
        using ChannelKeyPair recipient = ChannelKeyPair.Generate();

        SealedBox box = SealedBox.FromJson(JsonSerializer.SerializeToElement(Sealing.Seal([], recipient.PublicKey, []).ToJson()));

        Assert.Empty(Sealing.Open(box, recipient, []));
    }

    [Fact]
    public void Open_WrongRecipientAadOrTampering_Throws()
    {
        SealedBox box = new(EphPub, Base64Url.Encode(Nonce), ExpectedCt);
        using ChannelKeyPair recipient = ChannelKeyPair.FromSeed(SeedB);
        using ChannelKeyPair stranger = ChannelKeyPair.Generate();
        byte[] flipped = Base64Url.Decode(ExpectedCt);
        flipped[0] ^= 1;

        Assert.ThrowsAny<CryptographicException>(() => Sealing.Open(box, stranger, Aad));
        Assert.ThrowsAny<CryptographicException>(() => Sealing.Open(box, recipient, "other-aad"u8));
        Assert.ThrowsAny<CryptographicException>(() => Sealing.Open(box with { Ct = Base64Url.Encode(flipped) }, recipient, Aad));
        Assert.ThrowsAny<CryptographicException>(() => Sealing.Open(box with { N = "AAAA" }, recipient, Aad));
        Assert.Throws<FormatException>(() => SealedBox.FromJson(JsonDocument.Parse("""{"epk":"x"}""").RootElement));
    }
}
