using Vesta;

namespace VestaCore.Tests;

/// <summary>Shared #35 Shamir vectors; pinned identically in <c>test_shamir.py</c>, <c>shamir.test.mjs</c> and <c>ShamirTests.kt</c>.</summary>
public class ShamirTests
{
    private static readonly byte[] Secret = "vesta-shamir-v1!"u8.ToArray();
    private static readonly byte[] Coefficients = Enumerable.Range(0x80, 32).Select(i => (byte)i).ToArray();
    private static readonly string[] SharesHex =
    [
        "0177647275602c7269606c68732c773020",
        "025f404249783872652828382f5403504c",
        "035e414348793973642929392e5502514d",
        "0488b3ddf23f5b7d4ec4e09caf285b645c",
        "0589b2dcf33e5a7c4fc5e19dae295a655d",
    ];

    [Fact]
    public void Mul_MatchesFips197Examples()
    {
        Assert.Equal(0xC1, Shamir.Mul(0x57, 0x83));
        Assert.Equal(0xFE, Shamir.Mul(0x57, 0x13));
        Assert.All(Enumerable.Range(1, 255), a => Assert.Equal(1, Shamir.Mul(a, Shamir.Inverse(a))));
    }

    [Fact]
    public void Split_WithFixedCoefficients_MatchesVector()
    {
        IReadOnlyList<ShamirShare> shares = Shamir.Split(Secret, 5, 3, Coefficients);

        Assert.Equal(SharesHex, shares.Select(s => Convert.ToHexStringLower(s.ToBytes())));
    }

    [Fact]
    public void Combine_AnyThresholdSharesRebuild_AndFewerDoNot()
    {
        ShamirShare[] shares = SharesHex.Select(h => ShamirShare.FromBytes(Convert.FromHexString(h))).ToArray();

        foreach (ShamirShare[] subset in Subsets(shares, 3))
            Assert.Equal(Secret, Shamir.Combine(subset));
        Assert.Equal(Secret, Shamir.Combine(shares));
        foreach (ShamirShare[] subset in Subsets(shares, 2))
            Assert.NotEqual(Secret, Shamir.Combine(subset));
    }

    [Fact]
    public void Split_Random_RoundTripsForEveryThreshold()
    {
        byte[] secret = Enumerable.Range(0, 33).Select(i => (byte)i).ToArray();
        for (int n = 1; n <= 6; n++)
        {
            for (int k = 1; k <= n; k++)
            {
                IReadOnlyList<ShamirShare> shares = Shamir.Split(secret, n, k);
                Assert.Equal(secret, Shamir.Combine(shares.Skip(n - k).ToList()));
            }
        }
    }

    [Fact]
    public void Split_InvalidArguments_Throw()
    {
        Assert.Throws<ArgumentOutOfRangeException>(() => Shamir.Split(Secret, 3, 0));
        Assert.Throws<ArgumentOutOfRangeException>(() => Shamir.Split(Secret, 2, 3));
        Assert.Throws<ArgumentOutOfRangeException>(() => Shamir.Split(Secret, 256, 2));
        Assert.Throws<ArgumentException>(() => Shamir.Split([], 3, 2));
        Assert.Throws<ArgumentException>(() => Shamir.Split(Secret, 3, 2, new byte[] { 1 }));

        ShamirShare share = ShamirShare.FromBytes(Convert.FromHexString(SharesHex[0]));
        Assert.Throws<ArgumentException>(() => Shamir.Combine([share, share]));
        Assert.Throws<ArgumentException>(() => Shamir.Combine([share, new ShamirShare(2, [0])]));
        Assert.Throws<ArgumentException>(() => ShamirShare.FromBytes([0, 1]));
    }

    private static IEnumerable<ShamirShare[]> Subsets(ShamirShare[] items, int size) =>
        size == 0
            ? [[]]
            : Enumerable.Range(0, items.Length - size + 1)
                .SelectMany(i => Subsets(items[(i + 1)..], size - 1).Select(rest => (ShamirShare[])[items[i], .. rest]));
}
