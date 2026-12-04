"""Java owns dislikes; Hub retains audit history and its best-effort catalog cache."""

from __future__ import annotations

import json
from datetime import UTC, datetime
from unittest.mock import AsyncMock

import httpx
import pytest
import respx
from fastapi import FastAPI, HTTPException
from sqlalchemy import delete, func, select
from sqlalchemy.ext.asyncio import AsyncSession

from app import plays
from app.api import internal
from app.api.plays import router as plays_router
from app.auth import current_user
from app.catalog.cache import cache_get, cache_set, cache_set_many
from app.config import get_settings
from app.db import dispose, init_engine, session_scope
from app.mixes.taste import build_profile
from app.mixes.taste_snapshot import load_snapshot
from app.models import Dislike, PlayEvent, Track, User
from app.security import encrypt, internal_auth_key

JAVA = "http://java.test"
NOW = datetime(2026, 6, 1, 12)
ROW = dict(id=10, ref="dz:1", nd_song_id="song1", artist_ref=None, artist="Artist", title="Song",
           source="app", created_at="2026-06-01T15:00:00+03:00")


@pytest.fixture
async def env(hub_env, db_file, monkeypatch):
    monkeypatch.setenv("JAVA_INTERNAL_URL", JAVA)
    await dispose()
    init_engine(db_file)
    async with session_scope() as s:
        user = User(id=1, nd_username="Listener", nd_password_enc=encrypt("test-password"), is_admin=False)
        s.add(user)
        await s.flush()
        s.add(Track(uid="track1", path="a/song.mp3", artist="Artist", title="Song", nd_song_id="song1",
                    deezer_track_id="1", fingerprint="artist|song"))
    app = FastAPI()
    app.include_router(plays_router)
    app.include_router(internal.router)
    app.dependency_overrides[current_user] = lambda: user
    with respx.mock(assert_all_called=False) as mock:
        routes = {
            "list": mock.get(f"{JAVA}/internal/dislikes").mock(return_value=httpx.Response(200, json=[ROW])),
            "add": mock.post(f"{JAVA}/internal/dislikes/add").mock(return_value=httpx.Response(200, json=ROW)),
            "remove": mock.post(f"{JAVA}/internal/dislikes/remove").mock(return_value=httpx.Response(200, json={"removed": 1})),
            "delete": mock.delete(f"{JAVA}/internal/dislikes/10").mock(return_value=httpx.Response(200, json={"removed": 1})),
        }
        mock.get(f"{JAVA}/internal/favorites/snapshot").mock(return_value=httpx.Response(200, json=[]))
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://hub.test") as client:
            yield user, client, mock, routes
    await dispose()


def sent(route):
    request = route.calls.last.request
    assert request.headers["x-nomute-internal-key"] == internal_auth_key()
    return json.loads(request.content)


async def test_cache_filtering_pushes_only_selected_dict_values_after_local_commit(env):
    _, _, mock, _ = env
    route = mock.post(f"{JAVA}/internal/favorites/catalog-cache")

    async def inspect(request):
        assert request.headers["x-nomute-internal-key"] == internal_auth_key()
        entries = json.loads(request.content)["entries"]
        for key, value in entries.items():
            assert await cache_get(key) == value
        return httpx.Response(200, json={"ok": True})

    route.mock(side_effect=inspect)
    await cache_set("search:query", {"name": "Search"}, 60)
    await cache_set("listen:empty", ["not a dictionary"], 60)
    assert route.call_count == 0
    await cache_set("listen:dz:1", {"title": "Song"}, 60)
    assert sent(route) == {"entries": {"listen:dz:1": {"title": "Song"}}}
    values = {"mix:track:dz:1": {"artist": "Artist"}, "dz:track:1": {}, "listen:dz:2": {"id": "2"},
              "dz:album:1": {"title": "Album"}, "dz:track:bad": 42, "listen:null": None}
    await cache_set_many(values, 60)
    assert sent(route) == {"entries": {key: values[key] for key in ("mix:track:dz:1", "dz:track:1", "listen:dz:2")}}
    assert route.call_count == 2
    assert await cache_get("dz:album:1") == {"title": "Album"}
    await cache_set_many({}, 60)
    assert route.call_count == 2


@pytest.mark.parametrize("failure", [500, "network"])
async def test_cache_java_failure_is_best_effort_and_sqlite_value_survives(env, caplog, failure):
    _, _, mock, _ = env
    route = mock.post(f"{JAVA}/internal/favorites/catalog-cache")
    if failure == "network":
        route.mock(side_effect=httpx.ConnectError("offline"))
    else:
        route.mock(return_value=httpx.Response(failure))
    await cache_set("dz:track:1", {"title": "Single"}, 60)
    await cache_set_many({"mix:track:dz:1": {"title": "Bulk"}}, 60)
    assert await cache_get("dz:track:1") == {"title": "Single"}
    assert await cache_get("mix:track:dz:1") == {"title": "Bulk"}
    assert route.call_count == 2 and "Java catalog cache sync failed" in caplog.text


async def test_internal_audit_key_validation_and_committed_rows(env):
    user, client, mock, _ = env
    path = "/internal/plays/dislike-event"
    payload = dict(user_id=user.id, kind="dislike", ref="dz:1", nd_song_id="song1", client="app/1", context="mix")
    for headers in ({}, {"X-NoMute-Internal-Key": "wrong"}):
        assert (await client.post(path, json=payload, headers=headers)).status_code == 403
    headers = {"X-NoMute-Internal-Key": internal_auth_key()}
    for invalid in ({**payload, "user_id": 0}, {**payload, "kind": "like"}, {**payload, "ref": "a" * 65},
                    {**payload, "nd_song_id": "a" * 65}, {**payload, "client": ""}, {**payload, "client": "a" * 33},
                    {**payload, "context": "a" * 129}, {**payload, "target_type": "album"}):
        assert (await client.post(path, json=invalid, headers=headers)).status_code == 422
    client.cookies.set("hm_session", "test-session")
    mock.get(f"{JAVA}/internal/session").mock(return_value=httpx.Response(200, json=dict(
        id=user.id, username=user.nd_username, password="test-password", is_admin=False)))
    response = await client.post(path, json=payload, headers=headers)
    assert response.status_code == 200 and response.json() == {"ok": True}
    assert response.headers["cache-control"] == "no-store"
    response = await client.post(path, json=dict(user_id=user.id, kind="undislike", ref="dz:artist", target_type="artist"), headers=headers)
    assert response.status_code == 200
    async with session_scope() as s:
        events = list(await s.scalars(select(PlayEvent).order_by(PlayEvent.id)))
        assert len(events) == 2
        assert (events[0].user_id, events[0].kind, events[0].ref, events[0].nd_song_id, events[0].client, events[0].context) == (1, "dislike", "dz:1", "song1", "app/1", "mix")
        assert events[1].kind == "undislike" and events[1].target_type == "artist" and events[1].client == "pwa"
        assert await s.scalar(select(func.count()).select_from(Dislike)) == 0
    assert mock.calls.call_count == 2


async def test_dislike_helpers_use_java_contracts_and_never_touch_local_dislikes(env):
    user, _, mock, routes = env
    s = AsyncMock(spec=AsyncSession)
    rows = await plays.list_dislikes(s, user.id, datetime(2026, 6, 1, 13, tzinfo=UTC))
    assert len(rows) == 1 and isinstance(rows[0], Dislike)
    row = rows[0]
    assert (row.id, row.user_id, row.ref, row.nd_song_id, row.artist, row.title, row.source) == (10, 1, "dz:1", "song1", "Artist", "Song", "app")
    assert row.created_at == NOW and row.created_at.tzinfo is None
    request = routes["list"].calls.last.request
    assert dict(request.url.params) == {"user_id": "1", "before": "2026-06-01T13:00:00"}
    assert request.headers["x-nomute-internal-key"] == internal_auth_key()
    added = await plays.add_dislike(s, user.id, ref="dz:1", artist="Artist", title="Song", source="app", complete=False)
    assert added.ref == "dz:1" and added.created_at == NOW
    assert sent(routes["add"]) == dict(user_id=1, ref="dz:1", nd_song_id=None, artist_ref=None,
                                      artist="Artist", title="Song", source="app", complete=False)
    routes["add"].mock(return_value=httpx.Response(200, content=b"null"))
    assert await plays.add_dislike(s, user.id, source="app") is None
    assert await plays.remove_dislikes(s, user.id, artist_ref="dz:artist", complete=False) == 1
    assert sent(routes["remove"]) == dict(user_id=1, ref=None, nd_song_id=None, artist_ref="dz:artist", complete=False)
    assert await plays.delete_dislike_by_id(s, user.id, 10)
    assert routes["delete"].calls.last.request.url.params["user_id"] == "1"
    assert routes["delete"].calls.last.request.headers["x-nomute-internal-key"] == internal_auth_key()
    mock.delete(f"{JAVA}/internal/dislikes/999").mock(return_value=httpx.Response(404, json={"detail": "Не найдено"}))
    assert not await plays.delete_dislike_by_id(s, user.id, 999)
    s.execute.assert_not_awaited()
    s.scalars.assert_not_awaited()
    s.add.assert_not_called()


async def test_dislike_api_crud_preserves_local_audit_with_java_owned_rows(env):
    _, client, _, routes = env
    response = await client.get("/api/dislikes")
    assert response.status_code == 200 and response.json()[0]["id"] == 10
    response = await client.post("/api/dislikes", json=dict(ref="dz:1", client="app/1", context="mix"))
    assert response.status_code == 200 and response.json()["nd_song_id"] == "song1"
    assert sent(routes["add"])["complete"] and sent(routes["add"])["source"] == "app"
    response = await client.delete("/api/dislikes", params={"ref": "dz:1", "client": "app/1"})
    assert response.status_code == 200 and response.json() == {"removed": 1}
    assert sent(routes["remove"])["ref"] == "dz:1"
    response = await client.delete("/api/dislikes/10")
    assert response.status_code == 200 and response.json() == {"removed": 1}
    assert (await client.delete("/api/dislikes/999")).status_code == 404
    assert (await client.delete("/api/dislikes")).status_code == 400
    routes["add"].mock(return_value=httpx.Response(200, json={**ROW, "ref": None, "nd_song_id": None, "artist_ref": "dz:artist"}))
    assert (await client.post("/api/dislikes", json={"artist_ref": "dz:artist"})).status_code == 200
    async with session_scope() as s:
        events = list(await s.scalars(select(PlayEvent).order_by(PlayEvent.id)))
        assert [e.kind for e in events] == ["dislike", "undislike", "undislike", "dislike"]
        assert events[2].ref == "dz:1" and events[2].nd_song_id == "song1"
        assert events[3].ref == "dz:artist" and events[3].target_type == "artist"
        assert await s.scalar(select(func.count()).select_from(Dislike)) == 0


async def test_record_events_dislike_and_undislike_still_forward_decisions(env):
    user, _, _, routes = env
    async with session_scope() as s:
        result = await plays.record_events(s, user.id, [dict(event_id="dislike", ts=NOW, kind="dislike", ref="dz:1", client="pwa"),
                                                       dict(event_id="undislike", ts=NOW, kind="undislike", ref="dz:1", client="pwa")])
        assert result.accepted == 2
        duplicate = await plays.record_events(s, user.id, [dict(event_id="dislike", ts=NOW, kind="dislike", ref="dz:1", client="pwa")])
        assert duplicate.duplicates == 1
        assert sent(routes["add"])["complete"] is False
        assert sent(routes["remove"])["complete"] is False
        assert routes["add"].call_count == 1 and routes["remove"].call_count == 1
        assert await s.scalar(select(func.count()).select_from(Dislike)) == 0


async def test_taste_and_snapshot_use_remote_dislikes_with_utc_cutoff(env):
    user, _, _, routes = env
    artist = {**ROW, "id": 11, "ref": None, "nd_song_id": None, "artist_ref": "dz:artist", "artist": "Other"}
    routes["list"].mock(return_value=httpx.Response(200, json=[ROW, artist]))
    async with session_scope() as s:
        # A stale local dislike must not be merged into Java-owned current state.
        s.add(Dislike(user_id=user.id, ref="dz:local", source="pwa"))
        await s.flush()
        snapshot = await load_snapshot(s, user.id, now=NOW)
        assert {d.ref for d in snapshot.dislikes} == {"dz:1", None}
        assert snapshot.dislikes[0].at == NOW
        assert routes["list"].calls.last.request.url.params["before"] == NOW.isoformat()
        profile = await build_profile(s, user, now=NOW)
        assert "dz:1" in profile.disliked_ids and "nd:song1" in profile.disliked_ids
        assert "dz:local" not in profile.disliked_ids and "dz:artist" in profile.disliked_artist_refs
        assert "before" not in routes["list"].calls.last.request.url.params


@pytest.mark.parametrize("status", [401, 403, 500])
@pytest.mark.parametrize("operation", ["list", "add", "remove", "delete"])
async def test_java_status_errors_fail_closed_for_all_dislike_operations(env, status, operation):
    user, _, _, routes = env
    routes[operation].mock(return_value=httpx.Response(status))
    s = AsyncMock(spec=AsyncSession)
    methods = dict(list=lambda: plays.list_dislikes(s, user.id),
                   add=lambda: plays.add_dislike(s, user.id, ref="dz:1", source="pwa"),
                   remove=lambda: plays.remove_dislikes(s, user.id, ref="dz:1"),
                   delete=lambda: plays.delete_dislike_by_id(s, user.id, 10))
    with pytest.raises(HTTPException) as error:
        await methods[operation]()
    assert error.value.status_code == 502 and error.value.detail == "Сервис дизлайков недоступен"
    s.execute.assert_not_awaited()
    s.scalars.assert_not_awaited()
    s.add.assert_not_called()


async def test_java_network_and_malformed_response_fail_closed_in_api_and_taste(env):
    user, client, _, routes = env
    routes["list"].mock(side_effect=httpx.ConnectError("offline"))
    response = await client.get("/api/dislikes")
    assert response.status_code == 502 and response.json() == {"detail": "Сервис дизлайков недоступен"}
    async with session_scope() as s:
        with pytest.raises(HTTPException):
            await load_snapshot(s, user.id, now=NOW)
        with pytest.raises(HTTPException):
            await build_profile(s, user, now=NOW)
    routes["list"].mock(return_value=httpx.Response(200, json=[{}]), side_effect=None)
    assert (await client.get("/api/dislikes")).status_code == 502
    routes["add"].mock(return_value=httpx.Response(500))
    response = await client.post("/api/dislikes", json={"ref": "dz:1"})
    assert response.status_code == 502
    async with session_scope() as s:
        assert await s.scalar(select(func.count()).select_from(PlayEvent)) == 0
        assert await s.scalar(select(func.count()).select_from(Dislike)) == 0


async def test_delete_race_404_rolls_back_audit_row(env):
    _, client, _, routes = env
    routes["delete"].mock(return_value=httpx.Response(404, json={"detail": "Не найдено"}))
    response = await client.delete("/api/dislikes/10")
    assert response.status_code == 404
    async with session_scope() as s:
        assert await s.scalar(select(func.count()).select_from(PlayEvent)) == 0


async def test_empty_java_url_keeps_sqlite_dislikes_cache_and_audit_paths(env, monkeypatch):
    user, client, mock, _ = env
    monkeypatch.setenv("JAVA_INTERNAL_URL", "")
    get_settings.cache_clear()
    await cache_set("dz:track:1", {"title": "Local"}, 60)
    await cache_set_many({"listen:dz:1": {"title": "Local"}}, 60)
    assert await cache_get("listen:dz:1") == {"title": "Local"}
    response = await client.post("/api/dislikes", json={"ref": "dz:1"})
    assert response.status_code == 200
    row_id = response.json()["id"]
    response = await client.get("/api/dislikes")
    assert response.status_code == 200 and response.json()[0]["nd_song_id"] == "song1"
    assert (await client.delete(f"/api/dislikes/{row_id}")).status_code == 200
    assert (await client.delete(f"/api/dislikes/{row_id}")).status_code == 404
    async with session_scope() as s:
        assert not await plays.delete_dislike_by_id(s, 999, row_id)
        row = await plays.add_dislike(s, user.id, artist_ref="dz:artist", source="pwa")
        assert await plays.list_dislikes(s, user.id) == [row]
        assert await plays.list_dislikes(s, user.id, before=NOW) == []
        assert await plays.remove_dislikes(s, user.id, artist_ref="dz:artist") == 1
        assert await s.scalar(select(func.count()).select_from(PlayEvent)) == 2
    assert not mock.calls


async def test_first_java_dislike_creates_shadow_and_checks_identity(env):
    _, client, mock, _ = env
    async with session_scope() as s:
        await s.execute(delete(User))
    path = "/internal/plays/dislike-event"
    headers = {"X-NoMute-Internal-Key": internal_auth_key()}
    payload = dict(user_id=42, kind="dislike", ref="dz:1")
    assert (await client.post(path, headers=headers, json=payload)).status_code == 401
    client.cookies.set("hm_session", "test-session")
    route = mock.get(f"{JAVA}/internal/session").mock(return_value=httpx.Response(401))
    assert (await client.post(path, headers=headers, json=payload)).status_code == 401
    route.mock(return_value=httpx.Response(200, json=dict(
        id=42, username="NewListener", password="test-password", is_admin=False)))
    assert (await client.post(path, headers=headers, json=payload)).status_code == 200
    assert route.calls.last.request.headers["cookie"] == "hm_session=test-session"
    assert (await client.post(path, headers=headers, json={**payload, "kind": "undislike"})).status_code == 200
    assert (await client.post(path, headers=headers, json={**payload, "user_id": 43})).status_code == 403
    async with session_scope() as s:
        assert (await s.get(User, 42)).nd_username == "NewListener"
        rows = list(await s.scalars(select(PlayEvent).order_by(PlayEvent.id)))
        assert [(r.user_id, r.kind) for r in rows] == [(42, "dislike"), (42, "undislike")]
    route.mock(return_value=httpx.Response(200, json=dict(
        id=43, username="newlistener", password="test-password", is_admin=False)))
    assert (await client.post(path, headers=headers, json={**payload, "user_id": 43})).status_code == 502
    async with session_scope() as s:
        assert await s.get(User, 43) is None
        assert await s.scalar(select(func.count()).select_from(PlayEvent)) == 2
