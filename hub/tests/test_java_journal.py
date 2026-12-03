"""Cross-language migration vectors; generated from Hub behavior, no service/network required."""
from __future__ import annotations

import json
from datetime import datetime, timedelta
from pathlib import Path
from random import Random

from app.favorites import fold
from app.models import FavoriteSubject, PlayEvent

FIXTURE = Path(__file__).parent / "fixtures" / "medialib" / "journal.json"
NOW = datetime(2026, 10, 26, 12)


def resolve(case):
    rows = []
    for raw in case["events"]:
        raw = dict(raw)
        for field in ("ts", "received_at"):
            raw[field] = datetime.fromisoformat(raw[field])
        rows.append(PlayEvent(**raw))
    subjects = [FavoriteSubject(**raw) for raw in case["subjects"]]
    states = fold(rows, subjects, datetime.fromisoformat(case["now"]))
    return sorted([{
        "target_type": st.target_type, "key": st.key, "liked": st.liked,
        "since": st.since.isoformat() if st.since else None, "event_id": st.event.event_id,
        "received_at": st.received_at.isoformat(), "ref": st.ref, "nd_id": st.nd_id,
        "data": st.data, "aliases": st.aliases,
    } for st in states.values()], key=lambda st: (st["target_type"], st["key"]))


def test_java_journal_vectors_match_hub():
    for case in json.loads(FIXTURE.read_text()):
        assert resolve(case) == case["expected"], case["name"]


def vectors():
    """Deterministic graph generation; expected values always come from the production Hub fold."""
    rng = Random(5)
    cases = []
    for number in range(24):
        typ = ("track", "album", "artist")[number % 3]
        field = {"track": "nd_song_id", "album": "nd_album_id", "artist": "nd_artist_id"}[typ]
        subjects = [{"target_type": typ, "canonical_key": "ref:dz:1", "ref": "dz:1", "nd_id": "new",
                     "aliases": ["ref:dz:1", "nd:old", "nd:new"], "data": {"name": "stored"}}]
        events = []
        for i in range(12):
            at = NOW + timedelta(seconds=rng.randrange(-10, 3))
            event = {"id": i + 1, "user_id": 1, "event_id": str(i),
                     "kind": rng.choice(["like", "unlike", "like", "start"]), "target_type": typ,
                     "ref": rng.choice(["dz:1", "dz:2", None]), field: rng.choice(["old", "new", None]),
                     "ts": at.isoformat(), "received_at": (NOW + timedelta(seconds=i)).isoformat(),
                     "target_data": {"title": f"title-{i}"} if i % 3 == 0 else None,
                     "reverts_event_id": rng.choice([None, None, str(rng.randrange(12)), "missing"])}
            if not event["ref"] and not event[field]:
                event["ref"] = "dz:1"
            events.append(event)
        rng.shuffle(events)
        case = {"name": f"causal-graph-{number}", "now": NOW.isoformat(), "events": events, "subjects": subjects}
        case["expected"] = resolve(case)
        cases.append(case)
    for microseconds in (0, 1000, 123456):
        at = (NOW - timedelta(seconds=1) + timedelta(microseconds=microseconds)).isoformat()
        events = [{"id": 0, "user_id": 1, "event_id": eid, "kind": kind, "target_type": "track",
                   "ref": "dz:1", "nd_song_id": nd, "ts": at, "received_at": at}
                  for eid, kind, nd in (("\ue000", "like", "\ue000"), ("\U00010000", "unlike", "\U00010000"))]
        case = {"name": f"unicode-order-and-fractions-{microseconds}", "now": NOW.isoformat(),
                "events": events, "subjects": [{"target_type": "track", "canonical_key": "ref:dz:1",
                    "ref": "dz:1", "nd_id": "\U00010000", "aliases": ["ref:dz:1", "nd:\ue000", "nd:\U00010000"], "data": {}}]}
        case["expected"] = resolve(case)
        cases.append(case)
    return cases


if __name__ == "__main__":
    FIXTURE.write_text("[\n" + ",\n".join(json.dumps(case, ensure_ascii=False) for case in vectors()) + "\n]\n")
