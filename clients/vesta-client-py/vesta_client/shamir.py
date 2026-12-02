"""
Shamir secret sharing over GF(256) (PLANNING #35, Feature K): split a secret into ``n`` shares so that any
``k`` of them rebuild it and ``k - 1`` reveal nothing.

Byte-compatible with the C# ``Shamir``, the TypeScript ``shamir.ts`` and the Kotlin ``Shamir``; the shared
vectors live in ``tests/test_shamir.py``.

* Field: GF(2^8) with the AES polynomial ``x^8 + x^4 + x^3 + x + 1`` (0x11B).
* Each secret byte ``s`` gets its own polynomial ``f(x) = s + c1*x + ... + c(k-1)*x^(k-1)`` with random
  coefficients; share ``x`` (1..n) holds ``f(x)`` for every byte.
* A share's byte form is ``index || value`` (one index byte, then one byte per secret byte).

:func:`combine_shares` cannot tell whether it was given enough shares: fewer than ``k`` give a wrong secret, not an
error. Authenticate what the secret protects (e.g. AES-GCM under it) to detect that.
"""

from __future__ import annotations

import os
from dataclasses import dataclass

MAX_SHARES = 255


@dataclass(frozen=True)
class ShamirShare:
    """One share: its x coordinate ``index`` (1..255) and one byte of ``f(index)`` per secret byte."""

    index: int
    value: bytes

    def to_bytes(self) -> bytes:
        """``index || value``."""
        return bytes([self.index]) + self.value

    @staticmethod
    def from_bytes(data: bytes) -> "ShamirShare":
        """Parse :meth:`to_bytes` output; raises :class:`ValueError` if it is malformed."""
        if len(data) < 2:
            raise ValueError("A Shamir share has an index byte and at least one value byte.")
        if data[0] == 0:
            raise ValueError("A Shamir share index must be 1..255.")
        return ShamirShare(data[0], bytes(data[1:]))


def split_secret(secret: bytes, shares: int, threshold: int, *, coefficients: bytes | None = None) -> list[ShamirShare]:
    """
    Split ``secret`` into ``shares`` shares (indices 1..shares), any ``threshold`` of which rebuild it.

    ``coefficients`` is random unless pinned (tests, vectors): ``len(secret) * (threshold - 1)`` bytes, where the
    polynomial of secret byte ``i`` uses ``coefficients[i*(threshold-1) : (i+1)*(threshold-1)]`` as ``c1..c(k-1)``.
    """
    if len(secret) == 0:
        raise ValueError("Secret must not be empty.")
    if not 1 <= threshold <= shares <= MAX_SHARES:
        raise ValueError(f"Need 1 <= threshold <= shares <= {MAX_SHARES}, got threshold={threshold}, shares={shares}.")
    degree = threshold - 1
    coefficients = os.urandom(len(secret) * degree) if coefficients is None else coefficients
    if len(coefficients) != len(secret) * degree:
        raise ValueError(f"Coefficients must be {len(secret) * degree} bytes.")
    result: list[ShamirShare] = []
    for x in range(1, shares + 1):
        value = bytearray(len(secret))
        for i, s in enumerate(secret):
            # Horner's rule from the highest coefficient down to the secret byte.
            y = 0
            for j in range(degree - 1, -1, -1):
                y = _mul(y, x) ^ coefficients[i * degree + j]
            value[i] = _mul(y, x) ^ s
        result.append(ShamirShare(x, bytes(value)))
    return result


def combine_shares(shares: list[ShamirShare]) -> bytes:
    """Rebuild the secret from shares (Lagrange interpolation at x = 0). Give at least ``threshold`` of them."""
    if not shares:
        raise ValueError("Need at least one share.")
    length = len(shares[0].value)
    indices: set[int] = set()
    for share in shares:
        if not 1 <= share.index <= MAX_SHARES:
            raise ValueError("A Shamir share index must be 1..255.")
        if share.index in indices:
            raise ValueError(f"Duplicate share index {share.index}.")
        if len(share.value) != length or length == 0:
            raise ValueError("All shares must have the same non-zero length.")
        indices.add(share.index)
    secret = bytearray(length)
    for share in shares:
        # Lagrange basis at 0: prod(xj / (xj - xi)); subtraction is XOR in GF(2^8).
        numerator, denominator = 1, 1
        for other in shares:
            if other.index != share.index:
                numerator = _mul(numerator, other.index)
                denominator = _mul(denominator, other.index ^ share.index)
        basis = _mul(numerator, _inverse(denominator))
        for i in range(length):
            secret[i] ^= _mul(share.value[i], basis)
    return bytes(secret)


def _mul(a: int, b: int) -> int:
    # Branch-free shift-and-add, so the time does not depend on the secret bytes.
    result = 0
    for _ in range(8):
        result ^= -(b & 1) & a
        a = ((a << 1) ^ (-(a >> 7) & 0x11B)) & 0xFF
        b >>= 1
    return result & 0xFF


def _inverse(a: int) -> int:
    # a^254 = a^-1 in GF(2^8) (a != 0).
    result, power, exponent = 1, a, 254
    while exponent:
        if exponent & 1:
            result = _mul(result, power)
        power = _mul(power, power)
        exponent >>= 1
    return result
