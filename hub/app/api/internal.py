"""Internal gateway endpoints for Java Strangler Fig migration (never exposed by the Java proxy)."""

from __future__ import annotations

import hmac

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import JSONResponse
from sqlalchemy.ext.asyncio import AsyncSession

from app import auth
from app.db import get_session
from app.security import decrypt, internal_auth_key

router = APIRouter(prefix="/internal", include_in_schema=False, tags=["internal"])

INTERNAL_KEY_HEADER = "x-nomute-internal-key"


def _require_internal_key(request: Request) -> None:
    provided = request.headers.get(INTERNAL_KEY_HEADER, "")
    expected = internal_auth_key()
    if not provided or not hmac.compare_digest(provided, expected):
        raise HTTPException(403, "Forbidden")


@router.get("/session")
async def resolve_session(request: Request, s: AsyncSession = Depends(get_session, scope="function")):
    """Validates `hm_session` and returns decrypted Navidrome credentials for a trusted Java gateway call."""
    _require_internal_key(request)
    user = await auth.current_user(request, s)
    return JSONResponse(
        {
            "id": user.id,
            "username": user.nd_username,
            "password": decrypt(user.nd_password_enc),
            "is_admin": user.is_admin,
        },
        headers={"Cache-Control": "no-store"},
    )
