"""Shared #35 Shamir vectors; identical to ShamirTests.cs, shamir.test.mjs and ShamirTests.kt."""

from __future__ import annotations

import unittest
from itertools import combinations

from vesta_client import ShamirShare, combine_shares, split_secret

SECRET = b"vesta-shamir-v1!"
COEFFICIENTS = bytes(range(0x80, 0xA0))
# split_secret(SECRET, 5, 3, coefficients=COEFFICIENTS), each as index || value in hex.
SHARES_HEX = [
    "0177647275602c7269606c68732c773020",
    "025f404249783872652828382f5403504c",
    "035e414348793973642929392e5502514d",
    "0488b3ddf23f5b7d4ec4e09caf285b645c",
    "0589b2dcf33e5a7c4fc5e19dae295a655d",
]


class ShamirTests(unittest.TestCase):
    def test_split_with_fixed_coefficients_matches_vector(self) -> None:
        shares = split_secret(SECRET, 5, 3, coefficients=COEFFICIENTS)
        self.assertEqual(SHARES_HEX, [s.to_bytes().hex() for s in shares])

    def test_any_threshold_shares_combine_and_fewer_do_not(self) -> None:
        shares = [ShamirShare.from_bytes(bytes.fromhex(h)) for h in SHARES_HEX]
        for subset in combinations(shares, 3):
            self.assertEqual(SECRET, combine_shares(list(subset)))
        self.assertEqual(SECRET, combine_shares(shares))
        for subset in combinations(shares, 2):
            self.assertNotEqual(SECRET, combine_shares(list(subset)))

    def test_random_split_round_trips_for_every_threshold(self) -> None:
        secret = bytes(range(33))
        for n in range(1, 7):
            for k in range(1, n + 1):
                shares = split_secret(secret, n, k)
                self.assertEqual(secret, combine_shares(shares[n - k:]))

    def test_threshold_one_gives_the_secret_in_every_share(self) -> None:
        self.assertTrue(all(s.value == SECRET for s in split_secret(SECRET, 3, 1)))

    def test_invalid_arguments_are_rejected(self) -> None:
        for n, k in [(3, 0), (2, 3), (256, 2)]:
            with self.assertRaises(ValueError):
                split_secret(SECRET, n, k)
        with self.assertRaises(ValueError):
            split_secret(b"", 3, 2)
        with self.assertRaises(ValueError):
            split_secret(SECRET, 3, 2, coefficients=b"\x01")
        share = ShamirShare.from_bytes(bytes.fromhex(SHARES_HEX[0]))
        with self.assertRaises(ValueError):
            combine_shares([share, share])
        with self.assertRaises(ValueError):
            combine_shares([share, ShamirShare(2, b"\x00")])
        with self.assertRaises(ValueError):
            ShamirShare.from_bytes(b"\x00\x01")


if __name__ == "__main__":
    unittest.main()
