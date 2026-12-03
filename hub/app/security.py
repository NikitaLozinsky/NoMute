"""Secrets at rest (Fernet) and session tokens."""

from __future__ import annotations

import hashlib
import hmac
import secrets
from functools import lru_cache

from cryptography.fernet import Fernet, InvalidToken

from app.config import get_settings


@lru_cache
def _fernet() -> Fernet:
    key = get_settings().hub_secret_key
    if not key:
        raise RuntimeError("HUB_SECRET_KEY is not set")
    return Fernet(key.encode())


def encrypt(plain: str) -> str:
    return _fernet().encrypt(plain.encode("utf-8")).decode("ascii")


def decrypt(token: str) -> str:
    try:
        return _fernet().decrypt(token.encode("ascii")).decode("utf-8")
    except InvalidToken as e:
        raise RuntimeError("cannot decrypt stored secret (HUB_SECRET_KEY changed?)") from e


def new_token() -> tuple[str, str]:
    """Returns (token for the cookie, sha256 hex stored in the DB)."""
    token = secrets.token_urlsafe(32)
    return token, hash_token(token)


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("ascii", "ignore")).hexdigest()


def internal_auth_key() -> str:
    """Shared key authenticating internal calls between the Java server and Hub."""
    s = get_settings()
    if s.nomute_internal_secret:
        return s.nomute_internal_secret
    if not s.hub_secret_key:
        raise RuntimeError("HUB_SECRET_KEY is not set")
    return hmac.new(s.hub_secret_key.encode("utf-8"), b"nomute-internal-auth-v1", hashlib.sha256).hexdigest()
