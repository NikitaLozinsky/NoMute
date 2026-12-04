"""Internal gateway endpoints for Java Strangler Fig migration (never exposed by the Java proxy)."""

from __future__ import annotations

import hmac
from typing import Literal

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field
from sqlalchemy.ext.asyncio import AsyncSession

from app import auth, plays
from app.api.schemas import PlaylistAddIn, PlaylistCreateIn, PlaylistRemoveIn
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


class LibraryContextIn(BaseModel):
    song_ids: list[str] = Field(default_factory=list)
    include_likes: bool = False


@router.post("/library-context", dependencies=[Depends(_require_internal_key)])
async def library_context(body: LibraryContextIn, request: Request,
                          s: AsyncSession = Depends(get_session, scope="function")):
    """Read Hub-owned data for Java projections; the caller's session selects the user, never an input id."""
    from fastapi.encoders import jsonable_encoder
    from sqlalchemy import select

    from app.favorites import snapshot
    from app.imports.apply import _user_likes
    from app.models import CatalogCache, ImportItem, Track

    user = await auth.current_user(request, s)
    tracks = {}
    ids = list(dict.fromkeys(body.song_ids))
    for start in range(0, len(ids), 500):
        for t in (await s.scalars(select(Track).where(Track.nd_song_id.in_(ids[start:start + 500])))):
            tracks[t.nd_song_id] = {"id": t.id, "deezer_track_id": t.deezer_track_id, "explicit": t.explicit}
    states, pending, cached = [], [], {}
    if body.include_likes:
        states = [{"target_type": st.target_type, "liked": st.liked, "since": st.since, "ref": st.ref,
                   "nd_id": st.nd_id, "data": st.data, "aliases": st.aliases}
                  for st in (await snapshot(s, user.id)).values()]
        pending = [{"ref": item.ref, "data": item.raw_json or {}} for item in
                   (await s.scalars(_user_likes(user.id).where(ImportItem.status.in_(("waiting", "queued")))))]
        refs = {item["ref"] for item in pending}
        refs.update(st["ref"] or f"nd:{st['nd_id']}" for st in states
                    if st["target_type"] == "track" and st["liked"] and (st["ref"] or st["nd_id"]))
        keys = sorted({key for ref in refs for key in (f"listen:{ref}", f"mix:track:{ref}",
                      f"dz:track:{ref[3:]}" if ref.startswith("dz:") else "") if key})
        for start in range(0, len(keys), 500):
            for row in (await s.scalars(select(CatalogCache).where(CatalogCache.key.in_(keys[start:start + 500])))):
                cached[row.key] = row.payload_json.get("v") or {}
    return JSONResponse(jsonable_encoder({"tracks": tracks, "states": states, "pending": pending, "cached": cached}),
                        headers={"Cache-Control": "no-store"})


@router.post("/playlist-input/create", dependencies=[Depends(_require_internal_key)])
async def playlist_create_input(body: PlaylistCreateIn, _user=Depends(auth.current_user)):
    """Reuse the standalone API's validation while Hub owns session and schema compatibility."""
    return JSONResponse(body.model_dump(), headers={"Cache-Control": "no-store"})


@router.post("/playlist-input/remove", dependencies=[Depends(_require_internal_key)])
async def playlist_remove_input(body: PlaylistRemoveIn, _user=Depends(auth.current_user)):
    return JSONResponse(body.model_dump(), headers={"Cache-Control": "no-store"})


@router.post("/playlist-input/add", dependencies=[Depends(_require_internal_key)])
async def playlist_add_input(body: PlaylistAddIn, _user=Depends(auth.current_user),
                             s: AsyncSession = Depends(get_session, scope="function")):
    """Resolve shared library ids without exposing SQLite; retain the request's order and duplicates."""
    from sqlalchemy import select

    from app.models import Track

    ids = list(dict.fromkeys(body.library_track_ids))
    by_id = {}
    for start in range(0, len(ids), 500):
        by_id.update((await s.execute(select(Track.id, Track.nd_song_id).where(Track.id.in_(ids[start:start + 500])))).all())
    return JSONResponse({"song_ids": [*body.song_ids, *(by_id[i] for i in body.library_track_ids if by_id.get(i))]},
                        headers={"Cache-Control": "no-store"})


class DislikeEventIn(BaseModel):
    user_id: int = Field(ge=1)
    kind: Literal["dislike", "undislike"]
    ref: str | None = Field(default=None, max_length=64)
    nd_song_id: str | None = Field(default=None, max_length=64)
    client: str = Field(default="pwa", min_length=1, max_length=32)
    context: str | None = Field(default=None, max_length=128)
    target_type: Literal["track", "artist"] = "track"


@router.post("/plays/dislike-event", dependencies=[Depends(_require_internal_key)])
async def dislike_event(body: DislikeEventIn, request: Request, s: AsyncSession = Depends(get_session, scope="function")):
    session_user = await auth.current_user(request, s)
    if session_user.id != body.user_id:
        raise HTTPException(403, "Сессия не соответствует пользователю")
    await plays.dislike_event(s, body.user_id, body.kind, ref=body.ref, nd_song_id=body.nd_song_id,
                              client=body.client, context=body.context, target_type=body.target_type)
    await s.commit()
    return JSONResponse({"ok": True}, headers={"Cache-Control": "no-store"})
