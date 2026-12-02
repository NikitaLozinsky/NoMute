"""Prompt-driven music selection from the user's library combined with personal taste history (NM-07)."""

from __future__ import annotations

import logging
import re
from datetime import timedelta
from typing import Any, Literal

from pydantic import ValidationError
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.ai import llm
from app.api.schemas import (
    PromptCriteria,
    PromptMixComparisonOut,
    PromptMixOut,
    PromptMixTrackOut,
)
from app.catalog.models import CatalogTrack
from app.matching.normalize import fingerprint
from app.mixes.build import Cand, artist_key
from app.mixes.resolve import library_track
from app.mixes.taste import Profile, build_profile
from app.models import AiUsage, Album, CatalogCache, Track, User, utcnow

log = logging.getLogger(__name__)

SMALL_COVER = 300
BIG_COVER = 1000
RECENT_COOLDOWN_DAYS = 3

MoodKind = Literal["calm", "focus", "energetic", "dark", "bright", "neutral"]

_MOOD_GENRES: dict[MoodKind, tuple[str, ...]] = {
    "calm": ("ambient", "lo-fi", "lofi", "chill", "chillout", "downtempo", "acoustic", "piano", "jazz", "classical", "instrumental", "new age"),
    "focus": ("ambient", "lo-fi", "lofi", "classical", "instrumental", "downtempo", "chill", "chillout", "piano", "jazz", "soundtrack", "acoustic"),
    "energetic": ("electronic", "synthwave", "rock", "metal", "dance", "hip-hop", "hiphop", "rap", "techno", "house", "drum and bass", "dnb", "phonk", "punk", "pop"),
    "dark": ("synthwave", "retrowave", "darkwave", "post-punk", "electronic", "indie", "trip-hop", "blues", "r&b", "rock"),
    "bright": ("pop", "funk", "disco", "dance", "soul", "house", "indie pop", "indie"),
    "neutral": (),
}

_MOOD_AVOID: dict[MoodKind, tuple[str, ...]] = {
    "calm": ("metal", "hardcore", "punk", "phonk", "dubstep", "thrash", "death metal"),
    "focus": ("metal", "hardcore", "punk", "phonk", "dubstep", "thrash", "death metal"),
    "energetic": ("lullaby", "meditation", "ambient", "sleep"),
    "dark": ("children", "lullaby"),
    "bright": ("death metal", "black metal", "doom", "funeral"),
    "neutral": (),
}

# Maps trigger roots (RU + EN) -> (genre tags, mood hint, expanded keywords)
_INTENT_RULES: list[tuple[tuple[str, ...], list[str], MoodKind | None, list[str]]] = [
    (("учёб", "учеб", "фокус", "концентр", "работ", "чита", "кодинг", "study", "focus", "coding", "work"),
     ["ambient", "lo-fi", "lofi", "classical", "instrumental", "downtempo", "piano", "chillout"], "focus",
     ["study", "focus", "calm", "instrumental", "piano", "lofi"]),
    (("спокой", "тих", "чилл", "релакс", "отдых", "сон", "медитац", "calm", "chill", "relax", "sleep", "soft"),
     ["ambient", "chill", "chillout", "lo-fi", "lofi", "acoustic", "jazz", "piano", "downtempo"], "calm",
     ["calm", "chill", "soft", "sleep", "rain", "acoustic"]),
    (("трениров", "бег", "спорт", "зал", "кардио", "энерги", "бодр", "драйв", "workout", "gym", "run", "cardio", "energetic", "upbeat", "fitness"),
     ["electronic", "rock", "metal", "dance", "hip-hop", "rap", "techno", "drum and bass", "phonk", "punk"], "energetic",
     ["energy", "power", "drive", "run", "fast", "pump"]),
    (("ноч", "дорог", "машин", "поездк", "трасс", "поздн", "night", "drive", "highway", "midnight"),
     ["synthwave", "retrowave", "electronic", "post-punk", "trip-hop", "indie", "darkwave"], "dark",
     ["night", "neon", "drive", "midnight", "rain"]),
    (("груст", "меланх", "тоск", "печал", "осен", "sad", "melanchol"),
     ["indie", "post-punk", "blues", "acoustic", "ambient", "trip-hop", "soul"], "dark",
     ["sad", "blue", "autumn", "rain", "lonely"]),
    (("утр", "весел", "радост", "солн", "лет", "танц", "вечерин", "happy", "morning", "party", "dance", "summer"),
     ["pop", "funk", "disco", "dance", "house", "soul", "indie pop"], "bright",
     ["sun", "summer", "dance", "bright", "morning"]),
]

_GENRE_TOKENS: list[tuple[tuple[str, ...], str]] = [
    (("эмбиент", "ambient"), "ambient"),
    (("лоуфай", "лоу-фай", "lo-fi", "lofi"), "lo-fi"),
    (("классик", "classical"), "classical"),
    (("инструментал", "instrumental"), "instrumental"),
    (("джаз", "jazz"), "jazz"),
    (("блюз", "blues"), "blues"),
    (("рок", "rock"), "rock"),
    (("инди", "indie"), "indie"),
    (("метал", "metal"), "metal"),
    (("панк", "punk"), "punk"),
    (("пост-панк", "постпанк", "post-punk"), "post-punk"),
    (("синтвейв", "синтвэйв", "synthwave", "retrowave"), "synthwave"),
    (("электрон", "electronic", "edm"), "electronic"),
    (("техно", "techno"), "techno"),
    (("хаус", "house"), "house"),
    (("драм-н-бэйс", "drum and bass", "dnb"), "drum and bass"),
    (("рэп", "хип-хоп", "хипхоп", "hip-hop", "hiphop", "rap"), "hip-hop"),
    (("поп", "pop"), "pop"),
    (("фанк", "funk"), "funk"),
    (("соул", "soul"), "soul"),
    (("фолк", "folk"), "folk"),
    (("акуст", "acoustic"), "acoustic"),
    (("фонк", "phonk"), "phonk"),
    (("трип-хоп", "trip-hop"), "trip-hop"),
    (("шансон", "chanson"), "chanson"),
]

_STOPWORDS = {
    "музыка", "музыку", "музыки", "песня", "песни", "песен", "трек", "треки", "треков",
    "подборка", "подборку", "микс", "плейлист", "хочу", "включи", "подбери", "найди", "собери",
    "моя", "моей", "мою", "мое", "библиотека", "библиотеки", "библиотеке", "для", "про", "или", "чтобы",
    "без", "кроме", "из", "под", "на", "по", "очень", "немного", "более", "и", "в", "с", "к",
    "music", "songs", "tracks", "playlist", "mix", "library", "my", "for", "with", "without", "and", "the", "from",
}

_NEGATED_GENRE_RE = re.compile(r"(?:без|кроме|не|without|no|exclude)\s+([a-zа-яё0-9-]+)", re.IGNORECASE)
_DECADE_RE = re.compile(r"\b(19\d0|20\d0|\d0)(?:-?[хx]|s)\b", re.IGNORECASE)
_AFTER_YEAR_RE = re.compile(r"(?:после|от|с|after|since|from)\s+(19\d{2}|20\d{2})\b", re.IGNORECASE)
_BEFORE_YEAR_RE = re.compile(r"(?:до|раньше|before|until|to)\s+(19\d{2}|20\d{2})\b", re.IGNORECASE)

_CRITERIA_SCHEMA: dict[str, Any] = PromptCriteria.model_json_schema()
_SYSTEM_PROMPT = """You convert a user's natural-language music request into structured filter attributes for their personal library.
Return standard English ID3 genre tags (for example: ambient, lo-fi, classical, instrumental, jazz, rock, indie, metal,
punk, synthwave, electronic, techno, house, hip-hop, pop, acoustic, blues, folk, soul, funk, trip-hop) alongside any
explicitly requested artist names, years, duration limits, genres to avoid, and mood.
Do NOT invent tracks; output only verifiable search/ranking criteria."""


def _dedupe(items: list[str]) -> list[str]:
    seen: set[str] = set()
    out: list[str] = []
    for raw in items:
        clean = " ".join(str(raw).split()).strip()
        key = clean.casefold()
        if clean and key not in seen:
            seen.add(key)
            out.append(clean)
    return out


def local_parse_criteria(prompt: str) -> PromptCriteria:
    """Deterministic fallback extracting genres, mood, exclusions, decades and keywords."""
    text = prompt.strip()
    lower = text.casefold()

    avoid_genres: list[str] = []
    negated_spans: list[str] = []
    for m in _NEGATED_GENRE_RE.finditer(lower):
        word = m.group(1)
        negated_spans.append(word)
        for roots, canonical in _GENRE_TOKENS:
            if any(word.startswith(r) or r in word for r in roots):
                avoid_genres.append(canonical)

    genres: list[str] = []
    keywords: list[str] = []
    mood: MoodKind = "neutral"

    for roots, g_list, m_kind, kw_list in _INTENT_RULES:
        if any(r in lower for r in roots):
            genres.extend(g_list)
            keywords.extend(kw_list)
            if mood == "neutral" and m_kind is not None:
                mood = m_kind

    for roots, canonical in _GENRE_TOKENS:
        if canonical in avoid_genres:
            continue
        if any(r in lower for r in roots):
            genres.insert(0, canonical)  # explicit genre comes first

    year_from: int | None = None
    year_to: int | None = None
    if dm := _DECADE_RE.search(lower):
        raw_d = int(dm.group(1))
        decade = raw_d if raw_d >= 1900 else (2000 + raw_d if raw_d < 30 else 1900 + raw_d)
        year_from, year_to = decade, decade + 9
    if am := _AFTER_YEAR_RE.search(lower):
        year_from = int(am.group(1))
    if bm := _BEFORE_YEAR_RE.search(lower):
        year_to = int(bm.group(1))

    # Keep informative words from the user prompt for title/album/artist matching
    for token in re.findall(r"[a-zа-яё0-9-]{3,}", lower):
        if token in _STOPWORDS or token in negated_spans or re.fullmatch(r"\d+", token):
            continue
        keywords.append(token)

    return PromptCriteria(
        genres=_dedupe(genres),
        avoid_genres=_dedupe(avoid_genres),
        artists=[],
        keywords=_dedupe(keywords),
        mood=mood,
        year_from=year_from,
        year_to=year_to,
    )


async def extract_prompt_criteria(
    s: AsyncSession,
    user: User,
    prompt: str,
    *,
    use_llm: bool = True,
) -> tuple[PromptCriteria, Literal["llm", "local_fallback", "unconfigured", "unavailable"], str | None, float]:
    """Parses the prompt via LLMClient when enabled and available, falling back to local rules cleanly."""
    if not use_llm:
        return local_parse_criteria(prompt), "local_fallback", "Использован локальный разбор запроса", 0.0
    if not llm.configured():
        return (
            local_parse_criteria(prompt),
            "unconfigured",
            "ИИ-модель не настроена (LLM_API_KEY пуст) — использован локальный разбор запроса",
            0.0,
        )
    try:
        async with llm.LLMClient() as client:
            raw, usage = await client.call_tool(
                system=_SYSTEM_PROMPT,
                user_content=prompt,
                tool_name="extract_prompt_criteria",
                tool_description="Extract verifiable genres, mood, artists, year range and keywords for library filtering.",
                parameters=_CRITERIA_SCHEMA,
                max_tokens=700,
            )
        if usage.tokens_in or usage.tokens_out or usage.cost_usd:
            s.add(AiUsage(
                user_id=user.id,
                kind="prompt_mix",
                tokens_in=usage.tokens_in,
                tokens_out=usage.tokens_out,
                cost_usd=usage.cost_usd,
            ))
        criteria = PromptCriteria.model_validate(raw)
        # Merge local constraints so explicit Russian decades or "без <жанр>" are never lost
        local = local_parse_criteria(prompt)
        merged = PromptCriteria(
            genres=_dedupe([*criteria.genres, *local.genres]),
            avoid_genres=_dedupe([*criteria.avoid_genres, *local.avoid_genres]),
            artists=_dedupe(criteria.artists),
            keywords=_dedupe([*criteria.keywords, *local.keywords]),
            mood=criteria.mood if criteria.mood != "neutral" else local.mood,
            min_duration_s=criteria.min_duration_s,
            max_duration_s=criteria.max_duration_s,
            year_from=criteria.year_from if criteria.year_from is not None else local.year_from,
            year_to=criteria.year_to if criteria.year_to is not None else local.year_to,
        )
        return merged, "llm", None, round(usage.cost_usd, 6)
    except (llm.LLMError, ValidationError, Exception) as e:
        log.warning("prompt_mix llm unavailable, using local fallback: %s", e)
        return (
            local_parse_criteria(prompt),
            "unavailable",
            f"Модель сейчас недоступна ({e}) — применён локальный подбор по правилам",
            0.0,
        )


def _norm_genre(value: str | None) -> str:
    return (value or "").casefold().replace("—", "-").strip()


def _matches_any(haystack: str, needles: list[str] | tuple[str, ...]) -> list[str]:
    if not haystack:
        return []
    hits: list[str] = []
    for n in needles:
        needle = n.casefold().strip()
        if needle and needle in haystack:
            hits.append(n)
    return hits


def _has_constraints(c: PromptCriteria) -> bool:
    return bool(
        c.genres
        or c.avoid_genres
        or c.artists
        or c.keywords
        or c.mood != "neutral"
        or c.min_duration_s is not None
        or c.max_duration_s is not None
        or c.year_from is not None
        or c.year_to is not None
    )


def _evaluate_prompt(
    track: Track,
    album_genre: str | None,
    album_year: int | None,
    criteria: PromptCriteria,
) -> tuple[bool, float, list[str]]:
    """Returns (keep, prompt_score, human-readable match reasons)."""
    genre = _norm_genre(track.genre or album_genre)
    year = track.year or album_year
    artist_low = track.artist.casefold()
    title_low = track.title.casefold()
    album_low = (track.album or "").casefold()
    searchable = f"{artist_low} {title_low} {album_low} {genre}".strip()

    if criteria.min_duration_s is not None and track.duration_s is not None and track.duration_s < criteria.min_duration_s:
        return False, 0.0, []
    if criteria.max_duration_s is not None and track.duration_s is not None and track.duration_s > criteria.max_duration_s:
        return False, 0.0, []
    if criteria.year_from is not None and (year is None or year < criteria.year_from):
        return False, 0.0, []
    if criteria.year_to is not None and (year is None or year > criteria.year_to):
        return False, 0.0, []

    avoid = _dedupe([*criteria.avoid_genres, *(_MOOD_AVOID.get(criteria.mood, ()))])
    # Explicitly requested genres override mood-level exclusions
    requested_low = {g.casefold() for g in criteria.genres}
    effective_avoid = [a for a in avoid if a.casefold() not in requested_low]
    if genre and _matches_any(genre, effective_avoid):
        return False, 0.0, []

    score = 0.0
    reasons: list[str] = []

    matched_artists = _matches_any(artist_low, criteria.artists)
    if matched_artists:
        score += 2.4
        reasons.append(f"исполнитель {track.artist}")

    matched_genres = _matches_any(genre, criteria.genres)
    if matched_genres:
        best_idx = min(criteria.genres.index(g) for g in matched_genres)
        score += max(1.4, 2.3 - best_idx * 0.12) + 0.15 * min(len(matched_genres) - 1, 2)
        reasons.append(f"жанр {track.genre or album_genre}")
    elif criteria.mood != "neutral" and genre:
        mood_hits = _matches_any(genre, _MOOD_GENRES.get(criteria.mood, ()))
        if mood_hits:
            score += 1.2
            reasons.append(f"подходит по настроению ({track.genre or album_genre})")

    if criteria.keywords:
        kw_hits = _matches_any(searchable, criteria.keywords)
        if kw_hits:
            score += min(1.8, 0.55 * len(kw_hits))
            if not matched_genres:
                reasons.append(f"совпадение: {', '.join(kw_hits[:2])}")

    year_filter_active = criteria.year_from is not None or criteria.year_to is not None
    content_required = bool(criteria.genres or criteria.artists)
    if year and year_filter_active and (score > 0.0 or not content_required):
        score += 0.8
        reasons.append(f"{year} г.")

    if not _has_constraints(criteria):
        score = 0.5

    if _has_constraints(criteria) and score <= 0.0:
        return False, 0.0, []

    return True, round(score, 4), reasons


def _taste_component(c: Cand, profile: Profile) -> tuple[float, list[str]]:
    """Uses Mixes Profile (`build_profile`) to rank candidates personally."""
    t = c.track
    known = profile.find(ref=t.ref if t.source == "dz" else None, nd_song_id=c.nd_song_id, fp=fingerprint(t.artist, t.title))
    a_score = profile.artists.get(artist_key(t.artist), 0.0)
    score = 0.0
    reasons: list[str] = []

    if known is not None:
        c.familiar = known.familiar
        score += max(-2.5, min(2.5, known.score * 0.45))
        if known.liked:
            score += 0.5
            reasons.append("в ваших ♥")
        elif known.score > 0.5:
            reasons.append("часто слушаете")
        elif known.score < -0.2:
            reasons.append("раньше пропускали")
        if known.last_played and (profile.now - known.last_played) < timedelta(days=RECENT_COOLDOWN_DAYS):
            score -= 0.7

    if abs(a_score) > 0.1:
        score += max(-1.2, min(1.5, a_score * 0.25))
        if a_score > 1.0 and "в ваших ♥" not in reasons:
            reasons.append("любимый артист")

    return round(score, 4), reasons


def _diversify(items: list[tuple[Any, float]], limit: int, max_per_artist: int = 2) -> list[Any]:
    """Selects top-scored items while limiting consecutive/total repetition per artist (mirroring `build.py`)."""
    ordered = sorted(items, key=lambda pair: -pair[1])
    chosen: list[Any] = []
    counts: dict[str, int] = {}
    deferred: list[Any] = []
    for obj, _ in ordered:
        ak = artist_key(obj[0].track.artist)
        if counts.get(ak, 0) < max_per_artist:
            chosen.append(obj)
            counts[ak] = counts.get(ak, 0) + 1
            if len(chosen) >= limit:
                return chosen
        else:
            deferred.append(obj)
    for obj in deferred:
        chosen.append(obj)
        if len(chosen) >= limit:
            break
    return chosen[:limit]


async def _cover_map(s: AsyncSession, tracks: list[Track]) -> dict[str, tuple[str | None, str | None]]:
    keys: set[str] = set()
    for t in tracks:
        if t.deezer_track_id:
            keys.add(f"dz:track:{t.deezer_track_id}")
            keys.add(f"mix:track:dz:{t.deezer_track_id}")
            keys.add(f"listen:dz:{t.deezer_track_id}")
        elif t.nd_song_id:
            keys.add(f"listen:nd:{t.nd_song_id}")
    cached: dict[str, dict[str, Any]] = {}
    sorted_keys = sorted(keys)
    for i in range(0, len(sorted_keys), 500):
        q = select(CatalogCache).where(CatalogCache.key.in_(sorted_keys[i:i + 500]))
        for row in (await s.execute(q)).scalars():
            cached[row.key] = row.payload_json.get("v") or {}

    out: dict[str, tuple[str | None, str | None]] = {}
    for t in tracks:
        ref = f"dz:{t.deezer_track_id}" if t.deezer_track_id else f"nd:{t.nd_song_id}"
        meta = (cached.get(f"mix:track:{ref}") or cached.get(f"dz:track:{t.deezer_track_id}")
                or cached.get(f"listen:{ref}") or {})
        big = meta.get("cover_url") or (f"/api/nd/cover/{t.nd_song_id}?size={BIG_COVER}" if t.nd_song_id else None)
        small = meta.get("cover_small_url") or meta.get("cover_url") or (
            f"/api/nd/cover/{t.nd_song_id}?size={SMALL_COVER}" if t.nd_song_id else None
        )
        out[ref] = (big, small)
    return out


async def build_prompt_mix(
    s: AsyncSession,
    user: User,
    prompt: str,
    *,
    limit: int = 20,
    use_llm: bool = True,
) -> PromptMixOut:
    """Builds a personalized preview selection from the user's library for a natural-language prompt."""
    clean_prompt = " ".join(prompt.split()).strip()
    criteria, model_status, model_note, cost_usd = await extract_prompt_criteria(s, user, clean_prompt, use_llm=use_llm)

    lib_rows = (
        await s.execute(
            select(Track, Album.genre, Album.year)
            .outerjoin(Album, Track.album_id == Album.id)
            .where(Track.nd_song_id.is_not(None))
            .order_by(Track.id.asc())
        )
    ).all()

    profile = await build_profile(s, user)
    history_status: Literal["personalized", "empty"] = "empty" if profile.empty else "personalized"

    if not lib_rows:
        return PromptMixOut(
            prompt=clean_prompt,
            status="empty_library",
            message="В вашей библиотеке пока нет доступных треков. Добавьте или скачайте музыку, чтобы собрать подборку.",
            model_status=model_status,
            model_note=model_note,
            history_status=history_status,
            criteria=criteria,
            tracks=[],
            comparison=None,
            cost_usd=cost_usd,
        )

    all_tracks = [row[0] for row in lib_rows]
    covers = await _cover_map(s, all_tracks)

    # Evaluate candidates for prompt mix AND baseline taste mix on identical data
    prompt_candidates: list[tuple[tuple[Cand, Track, str | None, int | None, float, float, list[str]], float]] = []
    baseline_candidates: list[tuple[tuple[Cand, Track], float]] = []

    for track, alb_genre, alb_year in lib_rows:
        ct: CatalogTrack = library_track(track)
        if profile.disliked(ref=ct.ref if ct.source == "dz" else None, nd_song_id=track.nd_song_id,
                            artist=track.artist, artist_ref=ct.artist_ref):
            continue
        big_cover, small_cover = covers.get(ct.ref, (None, None))
        ct = ct.model_copy(update={"cover_url": big_cover, "cover_small_url": small_cover})
        cand = Cand(track=ct, gens={"library": 0}, nd_song_id=track.nd_song_id, library_track_id=track.id)

        taste_s, taste_reasons = _taste_component(cand, profile)
        # Baseline mix score (pure taste + gentle library fallback order when history is empty)
        baseline_candidates.append(((cand, track), taste_s))

        keep, prompt_s, prompt_reasons = _evaluate_prompt(track, alb_genre, alb_year, criteria)
        if keep:
            total = round(prompt_s + taste_s, 4)
            combined_reasons = prompt_reasons + taste_reasons
            prompt_candidates.append(((cand, track, track.genre or alb_genre, track.year or alb_year,
                                       prompt_s, taste_s, combined_reasons), total))

    if not prompt_candidates:
        return PromptMixOut(
            prompt=clean_prompt,
            status="no_matches",
            message="В библиотеке не нашлось треков под этот запрос. Попробуйте изменить формулировку или загрузить подходящую музыку.",
            model_status=model_status,
            model_note=model_note,
            history_status=history_status,
            criteria=criteria,
            tracks=[],
            comparison=PromptMixComparisonOut(
                baseline_count=min(limit, len(baseline_candidates)),
                overlap_count=0,
                unique_to_prompt=0,
                baseline_top_refs=[],
                summary="Недостаточно совпадений в библиотеке для сравнения с обычным миксом.",
            ),
            cost_usd=cost_usd,
        )

    chosen_prompt = _diversify(prompt_candidates, limit)
    target_n = len(chosen_prompt)
    # Sort baseline consistently when scores tie
    chosen_baseline = _diversify(baseline_candidates, target_n)

    prompt_refs = [entry[0].track.ref for entry in chosen_prompt]
    baseline_refs = [entry[0].track.ref for entry in chosen_baseline]
    overlap = len(set(prompt_refs) & set(baseline_refs))
    unique_count = len(set(prompt_refs) - set(baseline_refs))
    diff_pct = round(100 * unique_count / max(1, len(prompt_refs)))
    comparison = PromptMixComparisonOut(
        baseline_count=len(baseline_refs),
        overlap_count=overlap,
        unique_to_prompt=unique_count,
        baseline_top_refs=baseline_refs[:10],
        summary=f"С обычным миксом по библиотеке совпало {overlap} из {len(prompt_refs)} треков ({diff_pct}% под запрос).",
    )

    out_tracks: list[PromptMixTrackOut] = []
    for cand, track, genre, year, p_score, t_score, reasons in chosen_prompt:
        ct = cand.track
        out_tracks.append(PromptMixTrackOut(
            **ct.model_dump(),
            owned=True,
            library_track_id=track.id,
            nd_song_id=track.nd_song_id,
            genre=genre,
            year=year,
            score=round(p_score + t_score, 3),
            prompt_score=round(p_score, 3),
            taste_score=round(t_score, 3),
            familiar=cand.familiar,
            reason=" · ".join(reasons) if reasons else "из вашей библиотеки",
        ))

    if history_status == "empty":
        msg = f"Подобрано {len(out_tracks)} треков из библиотеки по запросу. Истории прослушиваний пока нет — отметьте ♥ или послушайте треки для учета вкуса."
    else:
        msg = f"Подобрано {len(out_tracks)} треков из вашей библиотеки с учётом вкуса и истории прослушиваний."

    return PromptMixOut(
        prompt=clean_prompt,
        status="ok",
        message=msg,
        model_status=model_status,
        model_note=model_note,
        history_status=history_status,
        criteria=criteria,
        tracks=out_tracks,
        comparison=comparison,
        cost_usd=cost_usd,
    )
