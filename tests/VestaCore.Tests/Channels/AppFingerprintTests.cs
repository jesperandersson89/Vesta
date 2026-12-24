using Vesta;

namespace VestaCore.Tests.Channels;

public class AppFingerprintTests
{
    // Computed with Python's hashlib and cryptography; every SDK checks the same value.
    [Fact]
    public void Compute_KnownOwnerKey_MatchesTheSharedVector()
    {
        using VestaIdentity owner = VestaIdentity.FromPrivateKey(new byte[32]);

        Assert.Equal("ocY-ai3Vs0FkgrL_yxRv8q", AppFingerprint.Compute("todo", owner.ClientId));
    }

    [Theory]
    [InlineData("ocY-ai3Vs0FkgrL_yxRv8q", true)]
    [InlineData("ocY-ai3Vs0FkgrL_yxRv8", false)]
    [InlineData("ocY+ai3Vs0FkgrL/yxRv8q", false)]
    [InlineData(null, false)]
    public void IsValid_ChecksTheShape(string? value, bool expected) => Assert.Equal(expected, AppFingerprint.IsValid(value));
}
