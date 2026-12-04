"""The Java favorites owner is authoritative; worker objects remain Python-compatible."""

from __future__ import annotations

import asyncio
import json
from datetime import datetime, timedelta
from unittest.mock import AsyncMock

import httpx
import pytest
import respx
from fastapi import HTTPException
from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession

from app import favorites
from app.api.schemas import FavoriteTarget
from app.config import get_settings
from app.db import dispose, init_engine, session_scope
from app.models import (
    Album,
    DownloadBatch,
    DownloadItem,
    FavoriteSubject,
    Import,
    ImportCollection,
    ImportItem,
    PlayEvent,
    Track,
    User,
)
from app.security import encrypt, internal_auth_key

JAVA = "http://java.test/internal/favorites"
NOW = datetime(2026, 6, 1, 12)
STATE = dict(target_type="track", key="ref:dz:1", liked=True, since="2026-05-01T12:00:00Z",
             event_id="java-event", event_ts="2026-05-01T12:00:00Z", received_at="2026-06-01T12:00:00Z",
             ref="dz:1", nd_id="song1", data={"artist": "Artist", "title": "Song"},
             aliases=["ref:dz:1", "nd:old", "nd:song1"], mirror_pending=True)
SUBJECT = dict(id=91, target_type="track", canonical_key="ref:dz:1", ref="dz:1", nd_id="song1",
               aliases=STATE["aliases"], data=STATE["data"])


@pytest.fixture
async def bridge(hub_env, db_file, monkeypatch):
    monkeypatch.setenv("JAVA_INTERNAL_URL", "http://java.test")
    await dispose()
    init_engine(db_file)
    async with session_scope() as s:
        user = User(nd_username="Listener", nd_password_enc=encrypt("test-password"), is_admin=False)
        s.add(user)
        await s.flush()
    with respx.mock(assert_all_called=False) as mock:
        mock.post("http://java.test/internal/events/publish").mock(return_value=httpx.Response(200, json={"ok": True}))
        yield user, mock
        from app.events import bus
        if bus._tasks:
            await asyncio.gather(*tuple(bus._tasks))
    await dispose()


def body(route):
    request = route.calls.last.request
    assert request.headers["x-nomute-internal-key"] == internal_auth_key()
    return json.loads(request.content)


async def test_snapshot_builds_states_without_reading_local_journal(bridge):
    user, mock = bridge
    route = mock.get(f"{JAVA}/snapshot").mock(return_value=httpx.Response(200, json=[STATE]))
    s = AsyncMock(spec=AsyncSession)
    states = await favorites.snapshot(s, user.id, NOW)
    state = states[("track", "ref:dz:1")]
    assert state.target_type == "track" and state.key == "ref:dz:1" and state.liked
    assert state.since == datetime(2026, 5, 1, 12)
    assert state.received_at == NOW and state.ref == "dz:1" and state.nd_id == "song1"
    assert state.event.event_id == "java-event" and state.event.ts == state.since
    assert state.event.nd_song_id == "song1" and state.event.mirror_pending
    assert state.data == STATE["data"] and state.aliases == STATE["aliases"]
    request = route.calls.last.request
    assert request.url.params["user_id"] == str(user.id)
    assert request.url.params["now"] == NOW.isoformat()
    assert request.headers["x-nomute-internal-key"] == internal_auth_key()
    s.execute.assert_not_awaited()


async def test_remember_and_record_send_full_contract_and_return_transient_objects(bridge):
    user, mock = bridge
    remember = mock.post(f"{JAVA}/remember").mock(return_value=httpx.Response(200, json=SUBJECT))
    record = mock.post(f"{JAVA}/record").mock(return_value=httpx.Response(200, json={"event_id": "server-id"}))
    target = FavoriteTarget(ref="dz:1", nd_song_id="song1", target_data={"title": "Song"})
    s = AsyncMock(spec=AsyncSession)
    subject = await favorites.remember(s, target, extra_aliases=(x for x in ["nd:old"]))
    assert isinstance(subject, FavoriteSubject) and subject.id == 91
    assert subject.canonical_key == "ref:dz:1" and subject.ref == "dz:1" and subject.nd_id == "song1"
    assert subject.aliases == STATE["aliases"] and subject.data == STATE["data"]
    assert body(remember) == {"target": target.model_dump(), "extra_aliases": ["nd:old"]}
    event = await favorites.record(s, user.id, target, False, operation="operation", ts=NOW,
                                   client="assistant", context="context", reverts_event_id="original",
                                   mirror_pending=True, normalize=False, event_id="explicit")
    assert isinstance(event, PlayEvent) and event.event_id == "server-id"
    assert event.ref == "dz:1" and event.nd_song_id == "song1" and event.ts == NOW
    assert body(record) == dict(user_id=user.id, target=target.model_dump(), liked=False, operation="operation",
                                ts=NOW.isoformat(), client="assistant", context="context", reverts_event_id="original",
                                mirror_pending=True, normalize=False, event_id="explicit")
    s.execute.assert_not_awaited()
    s.add.assert_not_called()


async def test_command_and_reconcile_are_owned_by_java_and_do_not_use_python_nd(bridge):
    user, mock = bridge
    target = FavoriteTarget(ref="dz:1", nd_song_id="song1")
    command = mock.post(f"{JAVA}/command").mock(return_value=httpx.Response(200, json={"event_ids": ["operation"]}))
    reconcile = mock.post(f"{JAVA}/reconcile").mock(return_value=httpx.Response(200, json={"changed": 3}))
    s, nd = AsyncMock(spec=AsyncSession), AsyncMock()
    events = await favorites.command(s, user, [target], liked=True, operation="operation", ts=NOW,
                                     client="assistant", context="assistant:bulk", nd=nd)
    assert [(x.event_id, x.ref, x.nd_song_id) for x in events] == [("operation", "dz:1", "song1")]
    assert body(command) == dict(user_id=user.id, username=user.nd_username, password="test-password", is_admin=False,
                                 targets=[target.model_dump()], liked=True, operation="operation", ts=NOW.isoformat(),
                                 client="assistant", context="assistant:bulk")
    starred = {"song": [{"id": "song1"}], "album": []}
    assert await favorites.reconcile(s, user, starred, now=NOW, nd=nd) == 3
    assert body(reconcile) == dict(user_id=user.id, username=user.nd_username, password="test-password", is_admin=False,
                                   starred2=starred, now=NOW.isoformat())
    nd.star.assert_not_awaited()
    nd.unstar.assert_not_awaited()
    nd.aclose.assert_not_awaited()
    s.execute.assert_not_awaited()


async def test_clear_pending_also_cancels_hub_only_jobs_and_import_rows(bridge):
    user, mock = bridge
    route = mock.post(f"{JAVA}/clear-pending").mock(return_value=httpx.Response(200, json={"ok": True}))
    async with session_scope() as s:
        imp = Import(user_id=user.id, source="yandex", method="profile", status="running")
        batch = DownloadBatch(user_id=user.id, origin="catalog")
        s.add_all([imp, batch])
        await s.flush()
        collection = ImportCollection(import_id=imp.id, kind="likes", external_id="likes", title="Likes", selected=True)
        s.add(collection)
        await s.flush()
        item = DownloadItem(user_id=user.id, batch_id=batch.id, status="queued",
                            query_json={"star": True, "meta": {"track_ref": "dz:1"}})
        imported = ImportItem(import_id=imp.id, collection_id=collection.id, external_id="one", ref="dz:1", status="waiting")
        s.add_all([item, imported])
        await s.flush()
        await favorites.clear_pending(s, user.id, "dz:1")
        assert item.status == "cancelled" and not item.query_json["star"] and item.query_json["star_cancelled"]
        assert imported.status == "skipped"
        assert body(route) == dict(user_id=user.id, ref="dz:1")


async def test_unlike_command_cleans_hub_pending_state(bridge):
    user, mock = bridge
    mock.post(f"{JAVA}/command").mock(return_value=httpx.Response(200, json={"event_ids": ["unlike"]}))
    mock.get(f"{JAVA}/snapshot").mock(return_value=httpx.Response(200, json=[{**STATE, "liked": False, "since": None}]))
    clear = mock.post(f"{JAVA}/clear-pending").mock(return_value=httpx.Response(200, json={"ok": True}))
    async with session_scope() as s:
        await favorites.command(s, user, [FavoriteTarget(ref="dz:1")], liked=False, operation="unlike")
    assert body(clear) == dict(user_id=user.id, ref="dz:1")


async def test_download_compensation_keeps_original_ref_after_metadata_changes(bridge):
    user, mock = bridge
    route = mock.post(f"{JAVA}/record").mock(return_value=httpx.Response(200, json={"event_id": "original"}))
    item = DownloadItem(id=8, user_id=user.id, query_json={"star": True, "meta": {"track_ref": "dz:1"},
                                                        "query": {"title": "Song"}})
    s = AsyncMock(spec=AsyncSession)
    await favorites.download_requested(s, item)
    assert item.query_json["star_event_id"] == "original" and item.query_json["star_ref"] == "dz:1"
    item.query_json = {**item.query_json, "meta": {"track_ref": "dz:changed"}}
    route.mock(return_value=httpx.Response(200, json={"event_id": "compensation"}))
    await favorites.download_failed(s, item)
    sent = body(route)
    assert sent["reverts_event_id"] == "original" and not sent["liked"]
    assert sent["target"]["ref"] == "dz:1" and sent["operation"] == "failed:original"
    assert item.query_json["star_failed"]
    s.execute.assert_not_awaited()


async def test_helpers_publish_track_links_and_import_provenance_only_in_bridge_mode(bridge, monkeypatch):
    user, mock = bridge
    track = mock.post(f"{JAVA}/track-link").mock(return_value=httpx.Response(200, json={"ok": True}))
    provenance = mock.post(f"{JAVA}/import-provenance").mock(return_value=httpx.Response(200, json={"ok": True}))
    clear = mock.post(f"{JAVA}/clear-pending").mock(return_value=httpx.Response(200, json={"ok": True}))
    await favorites.sync_track_link("dz:1", "song1", "album1")
    assert body(track) == dict(ref="dz:1", nd_song_id="song1", deezer_album_id="album1")
    await favorites.sync_import_provenance(user.id, "track", "ref:dz:1", "dz:1", True)
    assert body(provenance) == dict(user_id=user.id, target_type="track", target_key="ref:dz:1", ref="dz:1", pending_like=True)
    assert clear.call_count == 0
    await favorites.sync_import_provenance(user.id, "track", "nd:song1", "dz:1")
    assert body(clear) == dict(user_id=user.id, ref="dz:1")
    calls = len(mock.calls)
    monkeypatch.setenv("JAVA_INTERNAL_URL", "")
    get_settings.cache_clear()
    await favorites.sync_track_link("dz:1", "song1")
    await favorites.sync_import_provenance(user.id, "track", "ref:dz:1", "dz:1", True)
    assert len(mock.calls) == calls


@pytest.mark.parametrize("status", [401, 403, 422, 500])
@pytest.mark.parametrize("operation", ["snapshot", "remember", "record", "command", "clear", "reconcile", "link", "provenance"])
async def test_java_errors_fail_closed_for_every_operation(bridge, status, operation):
    user, mock = bridge
    mock.route(url__startswith=JAVA).mock(return_value=httpx.Response(status, json={"detail": "down"}))
    s = AsyncMock(spec=AsyncSession)
    target = FavoriteTarget(ref="dz:1")
    calls = dict(snapshot=lambda: favorites.snapshot(s, user.id), remember=lambda: favorites.remember(s, target),
                 record=lambda: favorites.record(s, user.id, target, True),
                 command=lambda: favorites.command(s, user, [target], liked=True),
                 clear=lambda: favorites.clear_pending(s, user.id, "dz:1"),
                 reconcile=lambda: favorites.reconcile(s, user, {}),
                 link=lambda: favorites.sync_track_link("dz:1", "song1"),
                 provenance=lambda: favorites.sync_import_provenance(user.id, "track", "ref:dz:1"))
    with pytest.raises(HTTPException) as error:
        await calls[operation]()
    assert error.value.status_code == 502
    s.execute.assert_not_awaited()
    s.add.assert_not_called()


async def test_network_and_invalid_json_fail_closed_and_leave_real_local_journal_untouched(bridge):
    user, mock = bridge
    async with session_scope() as s:
        s.add(PlayEvent(user_id=user.id, event_id="local", ts=NOW, kind="like", ref="dz:local", target_type="track",
                        client="hub", received_at=NOW, mirror_pending=False))
    route = mock.get(f"{JAVA}/snapshot").mock(side_effect=httpx.ConnectError("offline"))
    async with session_scope() as s:
        with pytest.raises(HTTPException) as error:
            await favorites.snapshot(s, user.id)
        assert error.value.status_code == 502
        for response in (httpx.Response(200, text="invalid"), httpx.Response(200, json=[{}])):
            route.mock(return_value=response, side_effect=None)
            with pytest.raises(HTTPException):
                await favorites.snapshot(s, user.id)
        assert await s.scalar(select(func.count()).select_from(PlayEvent)) == 1


async def test_empty_java_url_uses_original_local_ledger(bridge, monkeypatch):
    user, mock = bridge
    monkeypatch.setenv("JAVA_INTERNAL_URL", "")
    get_settings.cache_clear()
    async with session_scope() as s:
        target = FavoriteTarget(ref="dz:local")
        event = await favorites.record(s, user.id, target, True, ts=NOW, normalize=False)
        state = next(iter((await favorites.snapshot(s, user.id, NOW + timedelta(seconds=1))).values()))
        assert state.event.event_id == event.event_id and state.since == NOW and state.liked
        assert await s.scalar(select(func.count()).select_from(PlayEvent)) == 1
    assert not mock.calls


async def test_pipeline_link_and_import_decision_publish_to_java(bridge):
    user, mock = bridge
    from app.imports.apply import decide
    from app.jobs.downloads import link_unlinked

    link = mock.post(f"{JAVA}/track-link").mock(return_value=httpx.Response(200, json={"ok": True}))
    provenance = mock.post(f"{JAVA}/import-provenance").mock(return_value=httpx.Response(200, json={"ok": True}))
    async with session_scope() as s:
        album = Album(uid="album-1", title="Album", album_artist="Artist", deezer_album_id="9")
        s.add(album)
        await s.flush()
        s.add(Track(uid="track-1", path="a/song.mp3", title="Song", artist="Artist", album="Album", album_id=album.id,
                    fingerprint="artist|song", deezer_track_id="1", duration_s=120))
        imp = Import(user_id=user.id, source="yandex", method="profile", status="running", mode="economy")
        s.add(imp)
        await s.flush()
        collection = ImportCollection(import_id=imp.id, kind="likes", external_id="likes", title="Likes", selected=True)
        s.add(collection)
        await s.flush()
        item = ImportItem(import_id=imp.id, collection_id=collection.id, external_id="one", ref="dz:1", match="matched")
        s.add(item)
        await s.flush()
        await decide(s, imp, item, "likes", None)
        assert item.status == "waiting" and body(provenance)["pending_like"]
    nd = AsyncMock()
    nd.search3.return_value = {"song": [{"id": "song1", "path": "a/song.mp3"}]}
    assert await link_unlinked(nd) == 1
    assert body(link) == dict(ref="dz:1", nd_song_id="song1", deezer_album_id="9", track_id=1, deezer_track_id="1")


async def test_late_album_binding_uses_java_subjects_and_does_not_swallow_owner_failure(bridge):
    user, mock = bridge
    state = {**STATE, "target_type": "album", "key": "ref:dz:9", "ref": "dz:9", "nd_id": None,
             "aliases": ["ref:dz:9"]}
    mock.get(f"{JAVA}/snapshot").mock(return_value=httpx.Response(200, json=[state]))
    remember = mock.post(f"{JAVA}/remember").mock(return_value=httpx.Response(500))
    async with session_scope() as s:
        album = Album(uid="album9", title="Album", album_artist="Artist", deezer_album_id="9")
        s.add(album)
        await s.flush()
        s.add(Track(uid="t9", path="a/t.mp3", album_id=album.id, artist="Artist", title="Song",
                    fingerprint="artist|song", nd_song_id="song9"))
        await s.flush()
        nd = AsyncMock()
        nd.get_song.return_value = {"id": "song9", "albumId": "nd-album9"}
        with pytest.raises(HTTPException) as error:
            await favorites.enrich_pending_subjects(s, nd, user.id)
        assert error.value.status_code == 502
        sent = body(remember)
        assert sent["target"]["ref"] == "dz:9" and sent["target"]["nd_album_id"] == "nd-album9"


async def test_stale_unlike_does_not_cancel_a_newer_like(bridge):
    user, mock = bridge
    mock.post(f"{JAVA}/command").mock(return_value=httpx.Response(200, json={"event_ids": ["old-unlike"]}))
    mock.get(f"{JAVA}/snapshot").mock(return_value=httpx.Response(200, json=[STATE]))
    clear = mock.post(f"{JAVA}/clear-pending").mock(return_value=httpx.Response(200, json={"ok": True}))
    s = AsyncMock(spec=AsyncSession)
    await favorites.command(s, user, [FavoriteTarget(ref="dz:1")], liked=False, operation="old-unlike")
    assert clear.call_count == 0
    s.execute.assert_not_awaited()


async def test_stale_worker_metadata_cannot_replace_compensation_ref(bridge):
    user, _ = bridge
    from app.jobs.downloads import update_item

    async with session_scope() as s:
        batch = DownloadBatch(user_id=user.id, origin="catalog")
        s.add(batch)
        await s.flush()
        item = DownloadItem(user_id=user.id, batch_id=batch.id, status="queued",
                            query_json={"star": True, "star_ref": "dz:original", "star_event_id": "event",
                                        "meta": {"track_ref": "dz:current"}})
        s.add(item)
        await s.flush()
        item_id = item.id
    item = await update_item(item_id, query_json={"star_ref": "dz:obsolete", "meta": {"track_ref": "dz:current"}})
    assert item.query_json["star_ref"] == "dz:original" and item.query_json["star_event_id"] == "event"
