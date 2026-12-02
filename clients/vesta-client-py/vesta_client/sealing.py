"""
Generic sealed box (PLANNING #35): encrypt arbitrary bytes to one recipient's X25519 public key.

The same ECIES construction as :func:`vesta_client.channel_crypto.seal_key`, generalised to any plaintext and a
caller-chosen AAD, with its own HKDF label so a sealed box and a sealed channel key can never be confused:
ephemeral X25519 x recipient X25519 -> HKDF-SHA256(salt = epk || recipient_pub, info = "vesta-seal-v1") ->
AES-256-GCM(plaintext, aad). Carried as ``{"epk", "n", "ct"}`` (base64url). Byte-compatible with the C#
``Sealing``, the TypeScript ``sealing.ts`` and the Kotlin ``Sealing``; vectors in ``tests/test_sealing.py``.

The AAD is not encrypted or carried in the box: bind the context (ids, purpose, recipient) into it so a box
cannot be replayed somewhere else.
"""

from __future__ import annotations

import os
from dataclasses import dataclass
from typing import Any

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from vesta_client.channel_crypto import NONCE_BYTES, ChannelCryptoError, ChannelKeyPair
from vesta_client.identity import b64url_decode, b64url_encode

_SEAL_INFO = b"vesta-seal-v1"
_TAG_BYTES = 16


@dataclass(frozen=True)
class SealedBox:
    """Bytes sealed to one recipient: ephemeral public key, nonce and AES-256-GCM ciphertext (all base64url)."""

    epk: str
    n: str
    ct: str

    def to_dict(self) -> dict[str, Any]:
        return {"epk": self.epk, "n": self.n, "ct": self.ct}

    @staticmethod
    def from_dict(data: dict[str, Any]) -> "SealedBox":
        try:
            epk, n, ct = data["epk"], data["n"], data["ct"]
        except (KeyError, TypeError) as exc:
            raise ChannelCryptoError("Malformed sealed box.") from exc
        if not all(isinstance(v, str) for v in (epk, n, ct)):
            raise ChannelCryptoError("Malformed sealed box.")
        return SealedBox(epk, n, ct)


def seal(
    plaintext: bytes,
    recipient_public_key: bytes,
    aad: bytes,
    *,
    ephemeral: ChannelKeyPair | None = None,
    nonce: bytes | None = None,
) -> SealedBox:
    """Seal ``plaintext`` to ``recipient_public_key`` under ``aad``. ``ephemeral``/``nonce`` are random unless pinned."""
    if len(recipient_public_key) != 32:
        raise ValueError("Recipient X25519 public key must be 32 bytes.")
    ephemeral = ChannelKeyPair.generate() if ephemeral is None else ephemeral
    nonce = os.urandom(NONCE_BYTES) if nonce is None else nonce
    if len(nonce) != NONCE_BYTES:
        raise ValueError(f"Nonce must be {NONCE_BYTES} bytes.")
    key = _wrap_key(ephemeral.agree(recipient_public_key), ephemeral.public_key, recipient_public_key)
    ct = AESGCM(key).encrypt(nonce, bytes(plaintext), bytes(aad))
    return SealedBox(b64url_encode(ephemeral.public_key), b64url_encode(nonce), b64url_encode(ct))


def open_sealed(box: SealedBox, recipient: ChannelKeyPair, aad: bytes) -> bytes:
    """Open a box with the recipient's pair; raises :class:`ChannelCryptoError` on a wrong recipient, AAD or tampering."""
    try:
        epk, nonce, ct = b64url_decode(box.epk), b64url_decode(box.n), b64url_decode(box.ct)
    except Exception as exc:  # noqa: BLE001
        raise ChannelCryptoError("Malformed sealed box.") from exc
    if len(epk) != 32 or len(nonce) != NONCE_BYTES or len(ct) < _TAG_BYTES:
        raise ChannelCryptoError("Malformed sealed box.")
    try:
        key = _wrap_key(recipient.agree(epk), epk, recipient.public_key)
        return AESGCM(key).decrypt(nonce, ct, bytes(aad))
    except (InvalidTag, ValueError) as exc:
        raise ChannelCryptoError("Sealed box was not sealed to this recipient or AAD.") from exc


def _wrap_key(shared_secret: bytes, ephemeral_public_key: bytes, recipient_public_key: bytes) -> bytes:
    return HKDF(
        algorithm=hashes.SHA256(), length=32, salt=ephemeral_public_key + recipient_public_key, info=_SEAL_INFO
    ).derive(shared_secret)
