"""Shared #35 sealed-box vectors; identical to SealingTests.cs, sealing.test.mjs and SealingTests.kt."""

from __future__ import annotations

import unittest
from dataclasses import replace

from vesta_client import ChannelCryptoError, ChannelKeyPair, SealedBox, open_sealed, seal
from vesta_client.identity import b64url_decode, b64url_encode

SEED_B = bytes(range(32, 64))
X25519_PUB_B = "N1z9KAjpCNOuEulV1jAnYyChQxyuXMaA5ILsIluV7ms"
EPH_PRIV = bytes([0x07]) * 32
EPH_PUB = "E75P6uryBMf9M1j8nAByGIHRdCeBKCJ-xnTzf3_pe20"
NONCE = bytes(range(16, 28))
PLAINTEXT = b"hello sealed box"
AAD = b"vesta-test-aad"
EXPECTED_CT = "13B0KwaQSZ5UepiXNTWyWQkBk2llnhNFcvfmehOtOcQ"


class SealingTests(unittest.TestCase):
    def test_seal_with_fixed_ephemeral_and_nonce_matches_vector(self) -> None:
        box = seal(PLAINTEXT, b64url_decode(X25519_PUB_B), AAD,
                   ephemeral=ChannelKeyPair.from_private_key(EPH_PRIV), nonce=NONCE)
        self.assertEqual(SealedBox(EPH_PUB, b64url_encode(NONCE), EXPECTED_CT), box)
        self.assertEqual(PLAINTEXT, open_sealed(box, ChannelKeyPair.from_seed(SEED_B), AAD))

    def test_random_box_round_trips_through_dict(self) -> None:
        recipient = ChannelKeyPair.generate()
        box = SealedBox.from_dict(seal(b"", recipient.public_key, b"").to_dict())
        self.assertEqual(b"", open_sealed(box, recipient, b""))

    def test_wrong_recipient_aad_or_tampering_fails(self) -> None:
        box = SealedBox(EPH_PUB, b64url_encode(NONCE), EXPECTED_CT)
        recipient = ChannelKeyPair.from_seed(SEED_B)
        with self.assertRaises(ChannelCryptoError):
            open_sealed(box, ChannelKeyPair.generate(), AAD)
        with self.assertRaises(ChannelCryptoError):
            open_sealed(box, recipient, b"other-aad")
        flipped = bytearray(b64url_decode(EXPECTED_CT))
        flipped[0] ^= 1
        with self.assertRaises(ChannelCryptoError):
            open_sealed(replace(box, ct=b64url_encode(bytes(flipped))), recipient, AAD)
        with self.assertRaises(ChannelCryptoError):
            open_sealed(replace(box, n="AAAA"), recipient, AAD)
        with self.assertRaises(ChannelCryptoError):
            SealedBox.from_dict({"epk": EPH_PUB})


if __name__ == "__main__":
    unittest.main()
