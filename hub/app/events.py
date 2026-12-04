"""In-process pub/sub for Server-Sent Events. Each user gets only their own events."""

from __future__ import annotations

import asyncio
import json
import logging
from collections import defaultdict
from typing import Any

import httpx

from app.config import get_settings
from app.security import internal_auth_key

log = logging.getLogger(__name__)


class EventBus:
    def __init__(self) -> None:
        self._subs: dict[int, set[asyncio.Queue[str]]] = defaultdict(set)
        self._tasks: set[asyncio.Task[None]] = set()

    def subscribe(self, user_id: int) -> asyncio.Queue[str]:
        q: asyncio.Queue[str] = asyncio.Queue(maxsize=500)
        self._subs[user_id].add(q)
        return q

    def unsubscribe(self, user_id: int, q: asyncio.Queue[str]) -> None:
        self._subs[user_id].discard(q)
        if not self._subs[user_id]:
            self._subs.pop(user_id, None)

    def publish(self, user_id: int, event: str, data: dict[str, Any]) -> None:
        msg = json.dumps({"event": event, "data": data}, ensure_ascii=False, default=str)
        for q in list(self._subs.get(user_id, ())):
            try:
                q.put_nowait(msg)
            except asyncio.QueueFull:
                pass  # slow client: drop, it will refetch state on reconnect

        if get_settings().java_internal_url:
            try:
                loop = asyncio.get_running_loop()
            except RuntimeError:
                return
            task = loop.create_task(self.publish_remote(user_id, event, json.loads(msg)["data"]))
            self._tasks.add(task)
            task.add_done_callback(self._tasks.discard)

    async def publish_remote(self, user_id: int, event: str, data: dict[str, Any]) -> None:
        """Best-effort notification; reconnecting clients refetch authoritative state."""
        try:
            async with httpx.AsyncClient(timeout=5, trust_env=False) as client:
                response = await client.post(f"{get_settings().java_internal_url.rstrip('/')}/internal/events/publish",
                                             headers={"X-NoMute-Internal-Key": internal_auth_key()},
                                             json={"user_id": user_id, "event": event, "data": data})
            if response.status_code != 200:
                log.warning("Java event delivery failed: HTTP %s", response.status_code)
        except Exception as exc:
            log.warning("Java event delivery failed: %s", type(exc).__name__)


bus = EventBus()
