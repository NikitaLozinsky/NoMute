"""Prompt + taste recommendations from the user's library (NM-07)."""

from __future__ import annotations

import hashlib
import json
import uuid
from datetime import timedelta

import httpx
import pytest
import respx

from app.models import Album, Track, utcnow
from tests.support import app_client


@pytest.fixture
async def env(hub_env):
    from app.main import create_app

    nd = {"users": {"admin": {"password": "adminpw", "isAdmin": True, "name": "Admin"}}}

    def subsonic(request: httpx.Request) -> httpx.Response:
        p = request.url.params
        u = nd["users"].get(p.get("u", ""))
        if u is None or hashlib.md5((u["password"] + p.get("s", "")).encode()).hexdigest() != p.get("t"):
            return httpx.Response(200, json={"subsonic-response": {"status": "failed", "error": {"code": 40, "message": "bad auth"}}})
        ep = request.url.path.rsplit("/", 1)[-1]
        ok = {"status": "ok", "version": "1.16.1"}
        if ep == "getUser":
            return httpx.Response(200, json={"subsonic-response": {**ok, "user": {"username": p.get("u"), "adminRole": u["isAdmin"]}}})
        if ep == "getStarred2":
            return httpx.Response(200, json={"subsonic-response": {**ok, "starred2": {"song": []}}})
        return httpx.Response(200, json={"subsonic-response": ok})

    app = create_app()
    async with app.router.lifespan_context(app):
        with respx.mock(assert_all_called=False) as mock:
            mock.route(host="navidrome.test", path__startswith="/rest/").mock(side_effect=subsonic)
            transport = httpx.ASGITransport(app=app)

            def client(cookies: dict[str, str] | None = None) -> httpx.AsyncClient:
                return httpx.AsyncClient(transport=transport, base_url="http://hub.test", cookies=cookies)

            async with app_client(app) as admin:
                yield {"admin": admin, "client": client, "nd": nd, "mock": mock}


async def _seed_library() -> list[Track]:
    from app.db import session_scope

    specs = [
        ("Nils Frahm", "Says", "Spaces", "Ambient", 2013, 480, "nd-s1"),
        ("Lofi Girl", "Rainy Desk", "Study Beats", "Lo-Fi", 2022, 165, "nd-s2"),
        ("Ludovico Einaudi", "Nuvole Bianche", "Una Mattina", "Classical", 2004, 357, "nd-s3"),
        ("Carpenter Brut", "Turbo Killer", "Trilogy", "Synthwave", 2015, 208, "nd-e1"),
        ("The Prodigy", "Omen", "Invaders Must Die", "Electronic", 2009, 216, "nd-e2"),
        ("Metallica", "Master of Puppets", "Master of Puppets", "Metal", 1986, 515, "nd-e3"),
        ("Perturbator", "Future Club", "Dangerous Days", "Synthwave", 1988, 288, "nd-d1"),
        ("Dua Lipa", "Levitating", "Future Nostalgia", "Pop", 2020, 203, "nd-b1"),
    ]
    created: list[Track] = []
    async with session_scope() as s:
        for idx, (artist, title, album_title, genre, year, dur, nd_id) in enumerate(specs, start=1):
            alb = Album(uid=str(uuid.uuid4()), title=album_title, album_artist=artist, genre=genre, year=year)
            s.add(alb)
            await s.flush()
            t = Track(
                uid=str(uuid.uuid4()),
                album_id=alb.id,
                path=f"{artist}/{album_title}/{idx:02d} {title}.flac",
                nd_song_id=nd_id,
                artist=artist,
                title=title,
                album=album_title,
                album_artist=artist,
                year=year,
                genre=genre,
                duration_s=dur,
                fingerprint=f"{artist.casefold()}|{title.casefold()}",
            )
            s.add(t)
            created.append(t)
    return created


async def _create_user_client(env, username: str):
    from app.auth import COOKIE, login
    from app.db import session_scope

    env["nd"]["users"][username] = {"password": "pw", "isAdmin": False, "name": username}
    async with session_scope() as s:
        user, token = await login(s, username, "pw")
    c = env["client"](cookies={COOKIE: token})
    return user, c


async def test_different_prompts_produce_distinct_available_selections(env):
    await _seed_library()
    c = env["admin"]

    study = (await c.post("/api/assistant/recommend", json={"prompt": "спокойная музыка для учёбы из моей библиотеки"})).json()
    workout = (await c.post("/api/assistant/recommend", json={"prompt": "энергичная музыка для тренировки"})).json()
    night80 = (await c.post("/api/assistant/recommend", json={"prompt": "ночной синтвейв 80-х для дороги"})).json()

    assert study["status"] == "ok" and workout["status"] == "ok" and night80["status"] == "ok"
    assert study["model_status"] == "unconfigured"  # LLM_API_KEY is empty in hub_env
    assert study["history_status"] == "empty"
    assert study["comparison"] is not None

    study_ids = {t["nd_song_id"] for t in study["tracks"]}
    workout_ids = {t["nd_song_id"] for t in workout["tracks"]}
    night80_ids = {t["nd_song_id"] for t in night80["tracks"]}

    assert {"nd-s1", "nd-s2", "nd-s3"} <= study_ids
    assert "nd-e3" not in study_ids  # metal excluded from calm/focus study selection
    assert {"nd-e1", "nd-e2", "nd-e3"} <= workout_ids
    assert "nd-s1" not in workout_ids  # ambient excluded from workout
    assert night80_ids == {"nd-d1"}  # 1980s synthwave constraint filters strictly
    assert study_ids != workout_ids != night80_ids
    assert all(t["owned"] and t["nd_song_id"] for t in study["tracks"])


async def test_listening_history_changes_ranking_for_identical_prompt(env):
    await _seed_library()

    _, c1 = await _create_user_client(env, "listener_one")
    _, c2 = await _create_user_client(env, "listener_two")
    now = utcnow()
    t5 = (now - timedelta(days=5)).isoformat() + "Z"
    t4 = (now - timedelta(days=4)).isoformat() + "Z"

    async with c1, c2:
        # User 1 finishes and likes Einaudi (nd-s3) and skips Nils Frahm early (nd-s1)
        ev1 = await c1.post("/api/plays/events", json={"events": [
            {"event_id": "u1-1", "ts": t5, "kind": "finish", "nd_song_id": "nd-s3", "position_s": 357, "duration_s": 357, "client": "pwa"},
            {"event_id": "u1-2", "ts": t5, "kind": "like", "nd_song_id": "nd-s3", "client": "pwa"},
            {"event_id": "u1-3", "ts": t4, "kind": "skip", "nd_song_id": "nd-s1", "position_s": 8, "duration_s": 480, "client": "pwa"},
            {"event_id": "u1-4", "ts": t4, "kind": "skip", "nd_song_id": "nd-s1", "position_s": 10, "duration_s": 480, "client": "pwa"},
        ]})
        assert ev1.status_code == 200 and ev1.json()["accepted"] == 4

        # User 2 finishes and likes Nils Frahm (nd-s1) and dislikes Einaudi (nd-s3)
        ev2 = await c2.post("/api/plays/events", json={"events": [
            {"event_id": "u2-1", "ts": t5, "kind": "finish", "nd_song_id": "nd-s1", "position_s": 480, "duration_s": 480, "client": "pwa"},
            {"event_id": "u2-2", "ts": t5, "kind": "like", "nd_song_id": "nd-s1", "client": "pwa"},
        ]})
        assert ev2.status_code == 200 and ev2.json()["accepted"] == 2
        assert (await c2.post("/api/dislikes", json={
            "nd_song_id": "nd-s3", "artist": "Ludovico Einaudi", "title": "Nuvole Bianche",
        })).status_code == 200

        r1 = (await c1.post("/api/assistant/recommend", json={"prompt": "спокойная музыка для учёбы"})).json()
        r2 = (await c2.post("/api/assistant/recommend", json={"prompt": "спокойная музыка для учёбы"})).json()

    assert r1["history_status"] == "personalized" and r2["history_status"] == "personalized"
    r1_order = [t["nd_song_id"] for t in r1["tracks"]]
    r2_order = [t["nd_song_id"] for t in r2["tracks"]]
    assert r1_order[0] == "nd-s3"
    assert r1_order.index("nd-s3") < r1_order.index("nd-s1")
    assert r2_order[0] == "nd-s1"
    assert "nd-s3" not in r2_order  # disliked track dropped


async def test_edge_cases_empty_library_no_matches_and_llm_failure_and_success(env, monkeypatch):
    from app import config

    # 1. Empty library -> clear status and Russian explanation
    r_empty = await env["admin"].post("/api/assistant/recommend", json={"prompt": "спокойная музыка для учёбы"})
    assert r_empty.status_code == 200
    d_empty = r_empty.json()
    assert d_empty["status"] == "empty_library"
    assert d_empty["tracks"] == []
    assert "библиотеке пока нет" in d_empty["message"].lower()

    # 2. Populated library, query with zero matching genres -> no_matches
    await _seed_library()
    r_none = await env["admin"].post("/api/assistant/recommend", json={"prompt": "блюз 1960-х"})
    assert r_none.status_code == 200
    assert r_none.json()["status"] == "no_matches"
    assert r_none.json()["tracks"] == []

    # 3. Model configured but returns 503 -> graceful unavailable fallback with working selection
    monkeypatch.setenv("LLM_API_KEY", "test-key")
    monkeypatch.setenv("LLM_BASE_URL", "https://openrouter.ai/api/v1")
    config.get_settings.cache_clear()
    env["mock"].post("https://openrouter.ai/api/v1/chat/completions").mock(
        return_value=httpx.Response(503, json={"error": {"message": "upstream down"}})
    )
    r_down = await env["admin"].post("/api/assistant/recommend", json={"prompt": "спокойная музыка для учёбы"})
    assert r_down.status_code == 200
    d_down = r_down.json()
    assert d_down["status"] == "ok"
    assert d_down["model_status"] == "unavailable"
    assert "недоступна" in (d_down["model_note"] or "").lower()
    assert len(d_down["tracks"]) >= 3

    # 4. Model configured and returns structured criteria via tool call
    env["mock"].post("https://openrouter.ai/api/v1/chat/completions").mock(
        return_value=httpx.Response(200, json={
            "id": "cmp-1",
            "object": "chat.completion",
            "created": 0,
            "model": "m",
            "choices": [{
                "index": 0,
                "finish_reason": "tool_calls",
                "message": {
                    "role": "assistant",
                    "content": None,
                    "tool_calls": [{
                        "id": "tc-1",
                        "type": "function",
                        "function": {
                            "name": "extract_prompt_criteria",
                            "arguments": json.dumps({
                                "genres": ["pop"],
                                "avoid_genres": ["metal"],
                                "artists": ["Dua Lipa"],
                                "keywords": ["party"],
                                "mood": "bright",
                            }),
                        },
                    }],
                },
            }],
            "usage": {"prompt_tokens": 120, "completion_tokens": 45, "total_tokens": 165, "cost": 0.00025},
        })
    )
    r_llm = await env["admin"].post("/api/assistant/recommend", json={"prompt": "хочу лёгкий танцевальный поп"})
    assert r_llm.status_code == 200, r_llm.text
    d_llm = r_llm.json()
    assert d_llm["status"] == "ok"
    assert d_llm["model_status"] == "llm"
    assert d_llm["cost_usd"] == pytest.approx(0.00025)
    assert d_llm["tracks"][0]["nd_song_id"] == "nd-b1"
