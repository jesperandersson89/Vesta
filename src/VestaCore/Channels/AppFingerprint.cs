using System.Security.Cryptography;
using System.Text;

namespace Vesta;

/// <summary>
/// Names an app independently of where it is hosted: a hash of its id and its owner's client id. Two apps called
/// <c>todo</c> have different fingerprints, and one app has the same fingerprint on every relay.
/// It is public and proves nothing; it keeps clients off a relay that hosts a different app under the same name.
/// </summary>
public static class AppFingerprint
{
    public const int Length = 22;

    /// <summary><c>base64url(sha256("vesta-app-v1\n{appId}\n{ownerClientId}"))[:22]</c></summary>
    public static string Compute(string appId, string ownerClientId)
    {
        byte[] hash = SHA256.HashData(Encoding.UTF8.GetBytes($"vesta-app-v1\n{appId}\n{ownerClientId}"));
        return Base64Url.Encode(hash)[..Length];
    }

    /// <summary>Returns true if the value has the shape of a fingerprint.</summary>
    public static bool IsValid(string? fingerprint) =>
        fingerprint?.Length == Length && fingerprint.All(c => char.IsAsciiLetterOrDigit(c) || c is '-' or '_');
}
