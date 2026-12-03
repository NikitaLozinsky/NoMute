"""Java-owned sessions keep Hub identity IDs and media foreign keys intact."""

from __future__ import annotations

from datetime import timedelta

import httpx
import pytest
import respx
from fastapi import Depends, FastAPI
from sqlalchemy import func, select, text
from sqlalchemy.ext.asyncio import AsyncSession

from app import auth
from app.api.internal import router as internal_router
from app.db import dispose, get_session, init_engine, session_scope
from app.models import DownloadBatch, Import, PlayEvent, Session, User, utcnow
from app.security import decrypt, encrypt, hash_token, internal_auth_key

JAVA = "http://java.test"
IDENTITY = {"id": 42, "username": "Alice", "password": "navidrome-password", "is_admin": False}


@pytest.fixture
async def bridge(hub_env, db_file, monkeypatch):
    monkeypatch.setenv("JAVA_INTERNAL_URL", JAVA)
    await dispose()
    init_engine(db_file)
    app = FastAPI()
    app.include_router(internal_router)

    @app.get("/user")
    async def user(current=Depends(auth.current_user)):
        return {"id": current.id, "username": current.nd_username, "is_admin": current.is_admin}

    @app.get("/admin")
    async def admin(current=Depends(auth.admin_user)):
        return {"id": current.id}

    @app.post("/write")
    async def write(current=Depends(auth.current_user), s: AsyncSession = Depends(get_session, scope="function")):
        assert await s.scalar(text("PRAGMA foreign_keys")) == 1
        s.add_all([PlayEvent(user_id=current.id, event_id="event-1", ts=utcnow(), kind="start", client="pwa"),
                   Import(user_id=current.id, source="yandex", method="profile"),
                   DownloadBatch(user_id=current.id, origin="search")])
        return {"id": current.id}

    with respx.mock(assert_all_called=False) as mock:
        java = mock.get(f"{JAVA}/internal/session").mock(return_value=httpx.Response(200, json=IDENTITY))
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://hub.test",
                                    cookies={auth.COOKIE: "java-cookie"}) as client:
            yield client, java
    await dispose()


async def test_java_creates_shadow_user_and_stage_c_foreign_keys(bridge):
    client, java = bridge
    response = await client.post("/write")
    assert response.status_code == 200, response.text
    assert response.json() == {"id": 42}
    request = java.calls.last.request
    assert request.headers["x-nomute-internal-key"] == internal_auth_key()
    assert request.headers["cookie"] == "hm_session=java-cookie"
    async with session_scope() as s:
        user = await s.get(User, 42)
        assert user.nd_username == "Alice" and not user.is_admin
        assert decrypt(user.nd_password_enc) == IDENTITY["password"]
        assert user.last_seen_at is not None
        nd = auth.user_navidrome(user)
        assert nd.username == "Alice" and nd._password == IDENTITY["password"]
        await nd.aclose()
        assert await s.scalar(select(func.count()).select_from(Session)) == 0
        for model in (PlayEvent, Import, DownloadBatch):
            assert await s.scalar(select(model.user_id)) == 42


async def test_updates_same_id_without_replacing_row_or_losing_fk_and_metadata(bridge):
    client, java = bridge
    assert (await client.post("/write")).status_code == 200
    async with session_scope() as s:
        user = await s.get(User, 42)
        user.email, user.google_sub, user.google_email = "alice@example.com", "google-sub", "alice@example.com"
        user.last_seen_at = utcnow() - timedelta(hours=1)
        created = user.created_at
        old_seen = user.last_seen_at
    java.mock(return_value=httpx.Response(200, json={**IDENTITY, "username": "ALICE", "password": "changed", "is_admin": True}))
    assert (await client.get("/admin")).json() == {"id": 42}
    async with session_scope() as s:
        user = await s.get(User, 42)
        assert user.nd_username == "ALICE" and user.is_admin
        assert decrypt(user.nd_password_enc) == "changed"
        assert user.created_at == created and user.last_seen_at > old_seen
        assert (user.email, user.google_sub, user.google_email) == ("alice@example.com", "google-sub", "alice@example.com")
        seen = user.last_seen_at
        for model in (PlayEvent, Import, DownloadBatch):
            assert await s.scalar(select(model.user_id)) == 42
    assert (await client.get("/user")).status_code == 200
    async with session_scope() as s:
        assert (await s.get(User, 42)).last_seen_at == seen
        # Clock skew or overlapping requests must not move last_seen_at backwards.
        (await s.get(User, 42)).last_seen_at = utcnow() + timedelta(minutes=1)
    assert (await client.get("/user")).status_code == 200
    async with session_scope() as s:
        assert (await s.get(User, 42)).last_seen_at > utcnow()


@pytest.mark.parametrize("existing_id", [7, 42])
async def test_nocase_collision_does_not_reassign_or_delete_users(bridge, existing_id):
    client, _ = bridge
    async with session_scope() as s:
        s.add(User(id=7, nd_username="ALICE", nd_password_enc=encrypt("original"), is_admin=False))
        if existing_id == 42:
            s.add(User(id=42, nd_username="Other", nd_password_enc=encrypt("other"), is_admin=True))
    response = await client.get("/user")
    assert response.status_code == 502
    assert response.json() == {"detail": "Сервис авторизации недоступен"}
    async with session_scope() as s:
        assert decrypt((await s.get(User, 7)).nd_password_enc) == "original"
        other = await s.get(User, 42)
        assert other is None if existing_id == 7 else other.nd_username == "Other" and other.is_admin


async def test_parallel_shadow_upserts_keep_one_identity_and_id(bridge):
    import asyncio

    client, _ = bridge
    responses = await asyncio.gather(*(client.get("/user") for _ in range(6)))
    assert all(r.status_code == 200 and r.json()["id"] == 42 for r in responses)
    async with session_scope() as s:
        assert await s.scalar(select(func.count()).select_from(User)) == 1


async def test_java_401_is_forwarded_without_using_local_session(bridge):
    client, java = bridge
    async with session_scope() as s:
        s.add(User(id=1, nd_username="Local", nd_password_enc=encrypt("local"), is_admin=True))
        await s.flush()
        s.add(Session(id=hash_token("java-cookie"), user_id=1, expires_at=utcnow() + timedelta(days=1)))
    java.mock(return_value=httpx.Response(401, json={"detail": "Сессия истекла, войдите снова"}))
    response = await client.get("/user")
    assert response.status_code == 401
    assert response.json() == {"detail": "Сессия истекла, войдите снова"}
    async with session_scope() as s:
        assert await s.get(User, 42) is None


@pytest.mark.parametrize("status", [302, 403, 404, 429, 500, 503])
async def test_unexpected_java_status_is_502(bridge, status):
    client, java = bridge
    java.mock(return_value=httpx.Response(status, json={"detail": "upstream error"}, headers={"Location": "https://server.example.com"}))
    response = await client.get("/user")
    assert response.status_code == 502
    assert response.json() == {"detail": "Сервис авторизации недоступен"}
    assert java.call_count == 1


@pytest.mark.parametrize("error", [httpx.ConnectError, httpx.ReadTimeout])
async def test_network_failure_is_502(bridge, error):
    client, java = bridge
    java.mock(side_effect=error("unavailable"))
    response = await client.get("/user")
    assert response.status_code == 502
    assert response.json() == {"detail": "Сервис авторизации недоступен"}
    async with session_scope() as s:
        assert await s.scalar(select(func.count()).select_from(User)) == 0


@pytest.mark.parametrize("payload", [[], {}, {**IDENTITY, "id": True}, {**IDENTITY, "id": -1},
                                     {**IDENTITY, "id": 2**63}, {**IDENTITY, "username": ""},
                                     {**IDENTITY, "password": None}, {**IDENTITY, "is_admin": "false"}])
async def test_malformed_identity_cannot_create_shadow_or_grant_privileges(bridge, payload):
    client, java = bridge
    java.mock(return_value=httpx.Response(200, json=payload))
    response = await client.get("/user")
    assert response.status_code == 502
    async with session_scope() as s:
        assert await s.scalar(select(func.count()).select_from(User)) == 0


async def test_non_json_and_missing_cookie_and_admin_requirement(bridge):
    client, java = bridge
    assert (await client.get("/admin")).status_code == 403
    java.mock(return_value=httpx.Response(200, text="not json"))
    assert (await client.get("/user")).status_code == 502
    calls = java.call_count
    client.cookies.clear()
    assert (await client.get("/user")).status_code == 401
    assert java.call_count == calls


async def test_legacy_sessions_and_internal_session_are_unchanged_when_java_url_empty(bridge, monkeypatch):
    from app.config import get_settings

    client, java = bridge
    monkeypatch.setenv("JAVA_INTERNAL_URL", "")
    get_settings.cache_clear()
    async with session_scope() as s:
        s.add(User(id=7, nd_username="Local", nd_password_enc=encrypt("legacy-password"), is_admin=True))
        await s.flush()
        s.add(Session(id=hash_token("java-cookie"), user_id=7, expires_at=utcnow() + timedelta(days=1)))
    assert (await client.get("/user")).json() == {"id": 7, "username": "Local", "is_admin": True}
    response = await client.get("/internal/session", headers={"X-NoMute-Internal-Key": internal_auth_key()})
    assert response.status_code == 200
    assert response.headers["cache-control"] == "no-store"
    assert response.json() == {"id": 7, "username": "Local", "password": "legacy-password", "is_admin": True}
    assert (await client.get("/internal/session")).status_code == 403
    assert java.call_count == 0
