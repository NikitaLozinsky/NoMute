"""Listening to catalog tracks before downloading them (see app/listen.py)."""

from __future__ import annotations

from urllib.parse import quote

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import FileResponse, Response, StreamingResponse
from starlette.background import BackgroundTask

from app import listen
from app.api.schemas import ListenOut, ListenPrefetchIn, ListenPrefetchOut
from app.auth import current_user
from app.models import User

router = APIRouter(prefix="/api/listen", tags=["listen"])


async def _choose(ref: str) -> listen.Choice:
    try:
        return await listen.choose(ref)
    except listen.ListenError as e:
        raise HTTPException(e.status, str(e)) from e


@router.get("", response_model=ListenOut)
async def resolve(ref: str, user: User = Depends(current_user)):
    """Picks the file (may take a while: providers are searched), then the client plays `stream_url`."""
    c = await _choose(ref)
    cand = c.candidate
    return ListenOut(
        ref=c.ref,
        kind=c.kind,
        artist=c.artist,
        title=c.title,
        duration_s=c.duration_s,
        provider=cand.provider if cand else None,
        bitrate_kbps=cand.bitrate_kbps if cand else None,
        page_url=cand.page_url if cand else None,
        nd_song_id=c.nd_song_id,
        stream_url=f"/api/listen/stream?ref={quote(c.ref, safe='')}",
    )


@router.post("/prefetch", response_model=ListenPrefetchOut)
async def prefetch(body: ListenPrefetchIn, user: User = Depends(current_user)):
    """The tracks on the user's screen, top first: the Hub picks their files in the background (replaces the
    previous list)."""
    return ListenPrefetchOut(queued=listen.prefetch(user.id, body.refs))


@router.get("/stream")
async def stream(ref: str, request: Request, q: str | None = None, full: bool = False, user: User = Depends(current_user)):
    """Audio of the chosen file (Range → 206): the library file, the server copy of the picked file (read while
    it downloads), the copy of a file of a source without plain HTTP audio, or a preview proxied from its source.
    `q=mobile`: the light variant for a metered network (Opus copy of a heavy file, `app.light`); the answer says
    which variant it is in `X-HomeMusic-Variant`."""
    rng = request.headers.get("range") or ""
    # the app loads the next tracks of its queue ahead (`X-HomeMusic-Prefetch`): that is no listen yet, its
    # `start` event is (app/api/plays.py), and its server copy waits for those of played tracks
    ahead = request.headers.get("x-homemusic-prefetch") == "1"
    try:
        m = await listen.open_media(ref, rng or None, ahead=ahead, quality=q, full_only=full)
    except listen.ListenError as e:
        raise HTTPException(e.status, str(e)) from e
    if m.choice.kind == "full" and not ahead and (not rng or rng.startswith("bytes=0-")):
        from app.imports.core import listened

        await listened(user.id, ref)  # a track of an economy import is downloaded once listened to
    variant = {"X-HomeMusic-Listen-Kind": m.choice.kind}
    if m.variant:
        variant["X-HomeMusic-Variant"] = m.variant
    if m.path is not None:
        return FileResponse(m.path, media_type=m.media_type, headers={"Cache-Control": "no-store", **variant})
    headers = {**m.headers, "accept-ranges": "bytes", "cache-control": "no-store", **variant}
    if m.body is None:
        return Response(status_code=m.status, headers=headers)
    return StreamingResponse(m.body, status_code=m.status, headers=headers, media_type=m.media_type,
                             background=BackgroundTask(m.close) if m.close else None)


@router.get("/file")
async def download_to_device(ref: str, filename: str | None = None, q: str | None = None,
                             user: User = Depends(current_user)):
    """Download an audio track directly onto the user's device without queueing it into server library."""
    try:
        m = await listen.open_media(ref, None, ahead=False, quality=q, full_only=False)
    except listen.ListenError as e:
        raise HTTPException(e.status, str(e)) from e
    ext = ".flac" if "flac" in m.media_type else ".opus" if "opus" in m.media_type else ".m4a" if "mp4" in m.media_type else ".mp3"
    base = (filename or f"{m.choice.artist} - {m.choice.title}".strip(" -") or "track").replace("/", "_").replace('"', "")
    if not any(base.lower().endswith(e) for e in (".mp3", ".flac", ".m4a", ".ogg", ".opus", ".wav")):
        base += ext
    ascii_name = base.encode("ascii", "ignore").decode("ascii").strip() or f"nomute-track{ext}"
    disp = f'attachment; filename="{ascii_name}"; filename*=UTF-8\'\'{quote(base)}'
    if m.path is not None:
        return FileResponse(m.path, media_type=m.media_type, headers={"Content-Disposition": disp, "Cache-Control": "no-store"})
    headers = {**m.headers, "Content-Disposition": disp, "Cache-Control": "no-store"}
    if m.body is None:
        return Response(status_code=m.status, headers=headers)
    return StreamingResponse(m.body, status_code=m.status, headers=headers, media_type=m.media_type,
                             background=BackgroundTask(m.close) if m.close else None)
