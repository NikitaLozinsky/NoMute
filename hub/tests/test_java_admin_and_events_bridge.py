"""Hub admin projections and best-effort SSE forwarding to the Java gateway."""

from __future__ import annotations

import asyncio
import hashlib
import json
from datetime import timedelta

import httpx
import pytest
import respx
from fastapi import FastAPI

from app.api import admin
from app.auth import admin_user
from app.config import get_settings
from app.db import dispose, init_engine, session_scope
from app.events import EventBus
from app.favorites import sync_track_link
from app.models import AiUsage, DownloadBatch, DownloadItem, Invite, Track, Upload, User, utcnow
from app.security import encrypt, internal_auth_key
from tests.support import ND

JAVA = "http://java.test"
ALICE = dict(id=7, username="Alice", is_admin=False, created_at="2026-01-01T00:00:00+03:00",
             last_seen_at="2026-01-02T00:00:00Z", google_email="google@example.com", email="alice@example.com",
             invite_note="Java note")
NEW = dict(id=42, username="New", is_admin=True, created_at="2026-02-01T00:00:00",
           last_seen_at=None, google_email=None, email="new@example.com", invite_note="No shadow needed")


async def drain(bus):
    pending = tuple(bus._tasks)
    if pending:
        await asyncio.wait_for(asyncio.gather(*pending), timeout=2)
    await asyncio.sleep(0)
    assert not bus._tasks


async def test_event_publish_delivers_locally_and_remotely_without_waiting(hub_env, monkeypatch):
    monkeypatch.setenv("JAVA_INTERNAL_URL", JAVA + "/")
    bus = EventBus()
    own, other = bus.subscribe(7), bus.subscribe(42)
    with respx.mock as mock:
        sent = mock.post(f"{JAVA}/internal/events/publish").mock(return_value=httpx.Response(200, json={"ok": True}))
        data = {"kind": "download", "items": ["one"]}
        assert bus.publish(7, "library", data) is None
        assert not sent.called and len(bus._tasks) == 1
        data["items"].append("mutated after publish")
        local = json.loads(own.get_nowait())
        assert local == {"event": "library", "data": {"kind": "download", "items": ["one"]}}
        assert other.empty()
        await drain(bus)
        request = sent.calls.last.request
        assert request.headers["x-nomute-internal-key"] == internal_auth_key()
        assert json.loads(request.content) == {"user_id": 7, **local}
    bus.unsubscribe(7, own)
    bus.unsubscribe(42, other)


@pytest.mark.parametrize("failure", [500, "network", "unexpected"])
async def test_event_remote_failure_is_logged_and_does_not_break_local_delivery(hub_env, monkeypatch, caplog, failure):
    monkeypatch.setenv("JAVA_INTERNAL_URL", JAVA)
    bus = EventBus()
    queue = bus.subscribe(7)
    with respx.mock as mock:
        route = mock.post(f"{JAVA}/internal/events/publish")
        if failure == "network":
            route.mock(side_effect=httpx.ConnectError("offline"))
        elif failure == "unexpected":
            route.mock(side_effect=RuntimeError("unavailable"))
        else:
            route.mock(return_value=httpx.Response(failure))
        bus.publish(7, "download", {"status": "done"})
        assert json.loads(queue.get_nowait())["data"]["status"] == "done"
        await drain(bus)
        assert route.call_count == 1
        assert "Java event delivery failed" in caplog.text


def test_event_publish_without_running_loop_keeps_local_delivery(hub_env, monkeypatch):
    monkeypatch.setenv("JAVA_INTERNAL_URL", JAVA)
    bus = EventBus()
    queue = bus.subscribe(7)
    with respx.mock(assert_all_called=False) as mock:
        bus.publish(7, "library", {"kind": "changed"})
        assert not bus._tasks and not mock.calls
        assert json.loads(queue.get_nowait())["event"] == "library"


async def test_standalone_event_bus_never_schedules_http_and_still_drops_slow_subscribers(hub_env, monkeypatch):
    monkeypatch.setenv("JAVA_INTERNAL_URL", "")
    bus = EventBus()
    queue = bus.subscribe(7)
    with respx.mock(assert_all_called=False) as mock:
        for i in range(501):
            bus.publish(7, "download", {"i": i})
        assert queue.qsize() == 500 and not bus._tasks and not mock.calls
    bus.unsubscribe(7, queue)
    assert not bus._subs


@pytest.fixture
async def bridge(hub_env, db_file, monkeypatch):
    monkeypatch.setenv("JAVA_INTERNAL_URL", JAVA)
    await dispose()
    init_engine(db_file)
    async with session_scope() as s:
        owner = User(id=1, nd_username="Admin", nd_password_enc=encrypt("admin-password"), is_admin=True)
        shadow = User(id=7, nd_username="stale-name", nd_password_enc=encrypt("alice-password"),
                      is_admin=True, email="old@example.com")
        s.add_all([owner, shadow])
        await s.flush()
        s.add_all([AiUsage(user_id=7, kind="chat", cost_usd=.25),
                   AiUsage(user_id=7, kind="images", cost_usd=.75, created_at=utcnow() - timedelta(days=45)),
                   Track(uid="t1", path="a/song.mp3", artist="Artist", title="Song", fingerprint="artist|song", added_by=7),
                   Upload(user_id=7, staging_path="upload.mp3", orig_name="song.mp3", status="imported"),
                   Invite(code="ABCDEFGH", note="Stale Hub note", created_by=1, used_by=7,
                          expires_at=utcnow() + timedelta(days=1), used_at=utcnow())])
        batch = DownloadBatch(user_id=7, origin="search")
        s.add(batch)
        await s.flush()
        for status in ("done", "failed", "queued"):
            s.add(DownloadItem(batch_id=batch.id, user_id=7, status=status, query_json={"query": {"artist": "Artist", "title": "Song"}}))
    app = FastAPI()
    app.include_router(admin.router)
    app.dependency_overrides[admin_user] = lambda: owner
    with respx.mock(assert_all_called=False) as mock:
        users = mock.get(f"{JAVA}/internal/admin/users").mock(return_value=httpx.Response(200, json=[ALICE, NEW]))
        detail = mock.get(f"{JAVA}/internal/admin/users/7").mock(return_value=httpx.Response(200, json=ALICE))
        missing = mock.get(f"{JAVA}/internal/admin/users/404").mock(return_value=httpx.Response(404, json={"detail": "Нет такого пользователя"}))
        mock.post(f"{ND}/auth/login").mock(return_value=httpx.Response(200, json={"token": "admin-jwt"}))
        nd_users = mock.get(f"{ND}/api/user").mock(return_value=httpx.Response(200, json=[
            {"userName": "Alice", "name": "Alice ND", "isAdmin": False, "lastAccessAt": "2026-01-03T12:00:00Z"},
            {"userName": "New", "name": "New ND", "isAdmin": True},
            {"userName": "PlayerOnly", "name": "Player", "isAdmin": False}]))

        def counts(request):
            p = request.url.params
            assert p["u"] == "Alice"
            assert p["t"] == hashlib.md5(("alice-password" + p["s"]).encode()).hexdigest()
            field = ({"starred2": {"song": [{"id": "one"}, {"id": "two"}]}}
                     if request.url.path.endswith("getStarred2") else {"playlists": {"playlist": [{"id": "pl"}]}})
            return httpx.Response(200, json={"subsonic-response": {"status": "ok", **field}})

        starred = mock.get(f"{ND}/rest/getStarred2").mock(side_effect=counts)
        playlists = mock.get(f"{ND}/rest/getPlaylists").mock(side_effect=counts)
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://hub.test") as client:
            yield client, users, detail, missing, nd_users, starred, playlists
    await dispose()


async def test_admin_list_combines_java_identities_shadow_credentials_and_hub_stats(bridge):
    client, users, *_ = bridge
    response = await client.get("/api/admin/users")
    assert response.status_code == 200, response.text
    out = response.json()
    by = {row["username"]: row for row in out["users"]}
    assert set(by) == {"Alice", "New", "PlayerOnly"}
    alice = by["Alice"]
    assert alice["id"] == 7 and alice["invite_note"] == "Java note"
    assert not alice["is_admin"] and alice["email"] == "alice@example.com" and alice["google_email"] == "google@example.com"
    assert alice["name"] == "Alice ND" and alice["player_seen_at"] == "2026-01-03T12:00:00"
    assert alice["created_at"] == "2025-12-31T21:00:00" and alice["last_seen_at"] == "2026-01-02T00:00:00"
    assert (alice["starred_songs"], alice["playlists"]) == (2, 1)
    assert (alice["ai_cost_usd"], alice["ai_cost_30d_usd"], alice["ai_requests"]) == (1, .25, 2)
    assert (alice["downloads_done"], alice["downloads_failed"], alice["downloads_active"], alice["tracks_added"], alice["uploads"]) == (1, 1, 1, 1, 1)
    new = by["New"]
    assert new["id"] == 42 and new["in_hub"] and new["invite_note"] == "No shadow needed"
    assert new["starred_songs"] is None and new["playlists"] is None and new["last_seen_at"] is None
    assert by["PlayerOnly"]["id"] is None and not by["PlayerOnly"]["in_hub"]
    assert out["ai_cost_usd"] == 1 and out["ai_cost_30d_usd"] == .25 and out["library_tracks"] == 1
    assert users.calls.last.request.headers["x-nomute-internal-key"] == internal_auth_key()
    async with session_scope() as s:
        assert await s.get(User, 42) is None
        assert (await s.get(User, 7)).nd_username == "stale-name"


async def test_admin_detail_has_java_note_and_local_usage_history(bridge):
    client, _, detail, *_ = bridge
    response = await client.get("/api/admin/users/7")
    assert response.status_code == 200, response.text
    row = response.json()
    assert row["username"] == "Alice" and row["invite_note"] == "Java note"
    assert row["ai_cost_usd"] == 1 and sum(m["requests"] for m in row["ai_months"]) == 2
    assert [entry["kind"] for entry in row["ai_recent"]] == ["images", "chat"]
    assert len(row["recent_downloads"]) == 3 and row["recent_downloads"][0]["title"] == "Song"
    assert detail.calls.last.request.headers["x-nomute-internal-key"] == internal_auth_key()


async def test_admin_detail_without_shadow_is_safe(bridge):
    client, *_ = bridge
    with respx.mock(assert_all_called=False) as mock:
        mock.get(f"{JAVA}/internal/admin/users/42").mock(return_value=httpx.Response(200, json=NEW))
        mock.post(f"{ND}/auth/login").mock(return_value=httpx.Response(401))
        response = await client.get("/api/admin/users/42")
    assert response.status_code == 200, response.text
    row = response.json()
    assert row["id"] == 42 and row["invite_note"] == "No shadow needed"
    assert row["starred_songs"] is None and row["playlists"] is None
    assert row["ai_months"] == [] and row["ai_recent"] == [] and row["recent_downloads"] == []


async def test_unknown_java_user_is_404_even_when_local_user_exists(bridge):
    client, _, detail, missing, *_ = bridge
    assert (await client.get("/api/admin/users/404")).status_code == 404
    detail.mock(return_value=httpx.Response(404, json={"detail": "Нет такого пользователя"}))
    response = await client.get("/api/admin/users/7")
    assert response.status_code == 404 and response.json() == {"detail": "Нет такого пользователя"}
    assert missing.calls.last.request.headers["x-nomute-internal-key"] == internal_auth_key()


@pytest.mark.parametrize("status", [401, 403, 404, 500])
@pytest.mark.parametrize("path", ["/api/admin/users", "/api/admin/users/7"])
async def test_admin_java_error_is_502_except_detail_404(bridge, status, path):
    client, users, detail, *_ = bridge
    route = users if path.endswith("users") else detail
    route.mock(return_value=httpx.Response(status))
    response = await client.get(path)
    expected = 404 if status == 404 and path.endswith("/7") else 502
    assert response.status_code == expected
    assert response.json()["detail"] == ("Нет такого пользователя" if expected == 404 else "Сервис авторизации недоступен")


async def test_admin_network_and_invalid_java_data_are_502(bridge):
    client, users, detail, *_ = bridge
    users.mock(side_effect=httpx.ConnectError("offline"))
    assert (await client.get("/api/admin/users")).status_code == 502
    detail.mock(return_value=httpx.Response(200, json={**ALICE, "id": 99}))
    assert (await client.get("/api/admin/users/7")).status_code == 502
    detail.mock(return_value=httpx.Response(200, json={**ALICE, "created_at": 123}))
    assert (await client.get("/api/admin/users/7")).status_code == 502


async def test_null_java_note_does_not_restore_stale_hub_invite(bridge):
    client, users, detail, *_ = bridge
    users.mock(return_value=httpx.Response(200, json=[{**ALICE, "invite_note": None}]))
    detail.mock(return_value=httpx.Response(200, json={**ALICE, "invite_note": None}))
    assert (await client.get("/api/admin/users")).json()["users"][0]["invite_note"] is None
    assert (await client.get("/api/admin/users/7")).json()["invite_note"] is None


async def test_standalone_admin_users_never_calls_java(bridge, monkeypatch):
    client, users, detail, _, _, starred, playlists = bridge
    monkeypatch.setenv("JAVA_INTERNAL_URL", "")
    get_settings.cache_clear()
    # This case exercises local metadata/provenance; no live player credentials are needed.
    starred.mock(return_value=httpx.Response(503))
    playlists.mock(return_value=httpx.Response(503))
    async with session_scope() as s:
        (await s.get(User, 7)).nd_username = "Alice"
    response = await client.get("/api/admin/users")
    assert response.status_code == 200, response.text
    row = next(u for u in response.json()["users"] if u["id"] == 7)
    assert row["invite_note"] == "Stale Hub note" and row["email"] == "old@example.com" and row["is_admin"]
    response = await client.get("/api/admin/users/7")
    assert response.status_code == 200 and response.json()["invite_note"] == "Stale Hub note"
    assert users.call_count == 0 and detail.call_count == 0


async def test_track_link_metadata_keeps_false_and_omits_unspecified_optional_fields(hub_env, monkeypatch):
    monkeypatch.setenv("JAVA_INTERNAL_URL", JAVA)
    with respx.mock as mock:
        route = mock.post(f"{JAVA}/internal/favorites/track-link").mock(return_value=httpx.Response(200, json={"ok": True}))
        await sync_track_link("dz:1", "song1", "album1", track_id=5, deezer_track_id="1", explicit=False)
        assert route.calls.last.request.headers["x-nomute-internal-key"] == internal_auth_key()
        assert json.loads(route.calls.last.request.content) == dict(ref="dz:1", nd_song_id="song1", deezer_album_id="album1",
                                                                   track_id=5, deezer_track_id="1", explicit=False)
        await sync_track_link(None, "song2")
        assert json.loads(route.calls.last.request.content) == dict(ref=None, nd_song_id="song2", deezer_album_id=None)
