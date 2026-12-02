import { useState } from 'react';
import { api, errorMessage } from '../api/client';
import type { PromptMixOut, PromptMixTrackOut, PromptMood } from '../api/types';
import { listenTrack, playAll } from '../components/catalog';
import { Icon } from '../components/Icon';
import { Button, Cover, Empty, ErrorState, IconButton, Notice } from '../components/ui';
import { fmtDuration, plural } from '../lib/format';
import { addToQueue, listen } from '../lib/listen';
import { canPlayAll, playTracks } from '../lib/player';
import { navigate } from '../lib/router';
import { attempt, toast } from '../lib/ui';

const PRESET_PROMPTS = [
  'Спокойная музыка для учёбы из моей библиотеки',
  'Энергичная музыка для тренировки',
  'Ночной синтвейв для дороги',
];

const MOOD_LABELS: Record<PromptMood, string> = {
  calm: 'спокойное',
  focus: 'для фокуса',
  energetic: 'энергичное',
  dark: 'ночное / глубокое',
  bright: 'бодрое / светлое',
  neutral: 'любое',
};

const MODEL_LABELS: Record<PromptMixOut['model_status'], string> = {
  llm: 'ИИ-модель',
  local_fallback: 'локальный разбор',
  unconfigured: 'локальный разбор (модель не настроена)',
  unavailable: 'локальный разбор (модель недоступна)',
};

const tracksWord = (n: number) => `${n} ${plural(n, ['трек', 'трека', 'треков'])}`;

export function AssistantRecommend() {
  const [prompt, setPrompt] = useState('');
  const [busy, setBusy] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<PromptMixOut | null>(null);

  const run = async (textOverride?: string) => {
    const query = (textOverride ?? prompt).trim();
    if (!query || busy) return;
    if (textOverride) setPrompt(textOverride);
    setBusy(true);
    setError(null);
    try {
      const data = await api.recommendByPrompt({ prompt: query, limit: 25, use_llm: true });
      setResult(data);
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  const playOne = (track: PromptMixTrackOut) => {
    if (!result?.tracks.length) return;
    if (canPlayAll()) {
      playTracks(result.tracks, track, 'assistant:recommend');
    } else {
      listen(listenTrack(track), result.tracks.map(listenTrack), 'assistant:recommend');
    }
  };

  const enqueueAll = () => {
    if (!result?.tracks.length) return;
    if (canPlayAll()) {
      playTracks(result.tracks, result.tracks[0], 'assistant:recommend');
      return;
    }
    addToQueue(result.tracks.map(listenTrack));
    toast(`Добавлено в очередь: ${tracksWord(result.tracks.length)}`);
  };

  const savePlaylist = async () => {
    if (!result?.tracks.length || saving) return;
    const songIds = result.tracks.map((t) => t.nd_song_id).filter((id): id is string => !!id);
    if (!songIds.length) {
      toast('Нет треков с привязкой к библиотеке', 'error');
      return;
    }
    const cleanTitle = result.prompt.length > 48 ? `${result.prompt.slice(0, 47).trim()}…` : result.prompt;
    setSaving(true);
    try {
      const pl = await attempt(async () => {
        const created = await api.createPlaylist(`Подборка: ${cleanTitle}`);
        await api.addToPlaylist(created.id, { song_ids: songIds });
        return created;
      }, 'Плейлист сохранён');
      if (pl) navigate(`/playlist/${encodeURIComponent(pl.id)}`);
    } finally {
      setSaving(false);
    }
  };

  return (
    <div className="space-y-4 px-4 pb-8 pt-2">
      <div className="rounded-2xl border border-line bg-surface p-4">
        <div className="mb-2 flex items-center gap-2 text-sm font-semibold">
          <Icon name="sparkle" size={18} className="text-accent" />
          <span>Подбор из вашей библиотеки по запросу и вкусу</span>
        </div>
        <p className="mb-3 text-xs text-muted">
          Опишите настроение, занятие или жанр. Сначала вы увидите список треков и причины выбора, а затем сможете отправить его в плеер или сохранить в плейлист.
        </p>

        <form
          className="flex flex-col gap-2 sm:flex-row"
          onSubmit={(e) => {
            e.preventDefault();
            void run();
          }}
        >
          <input
            type="text"
            value={prompt}
            onChange={(e) => setPrompt(e.target.value)}
            placeholder="Например: спокойная музыка для учёбы из моей библиотеки"
            aria-label="Запрос для подбора музыки"
            className="input min-h-11 flex-1"
            maxLength={500}
          />
          <Button variant="primary" icon="sparkle" type="submit" busy={busy} disabled={!prompt.trim()}>
            Подобрать
          </Button>
        </form>

        <div className="mt-3 flex flex-wrap gap-2">
          {PRESET_PROMPTS.map((preset) => (
            <button
              key={preset}
              type="button"
              disabled={busy}
              onClick={() => void run(preset)}
              className="rounded-full bg-raised px-3 py-1.5 text-left text-xs text-fg transition hover:bg-hover disabled:opacity-50"
            >
              {preset}
            </button>
          ))}
        </div>
      </div>

      {error && <ErrorState text={error} onRetry={() => void run()} />}

      {result && (
        <div className="space-y-3">
          {result.model_note && <Notice kind={result.model_status === 'unavailable' ? 'warn' : 'info'}>{result.model_note}</Notice>}

          <div className="rounded-2xl border border-line bg-surface p-4">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="text-sm font-medium">{result.message}</div>
              <div className="flex flex-wrap items-center gap-2 text-xs text-muted">
                <span className="rounded-full bg-raised px-2.5 py-0.5">{MODEL_LABELS[result.model_status]}</span>
                <span className="rounded-full bg-raised px-2.5 py-0.5">
                  {result.history_status === 'personalized' ? 'персонализировано по истории' : 'без истории прослушиваний'}
                </span>
              </div>
            </div>

            <div className="mt-3 flex flex-wrap gap-1.5 text-xs">
              {result.criteria.mood !== 'neutral' && (
                <span className="rounded-full bg-accent/15 px-2.5 py-0.5 text-accent">
                  настроение: {MOOD_LABELS[result.criteria.mood]}
                </span>
              )}
              {result.criteria.genres.slice(0, 6).map((g) => (
                <span key={g} className="rounded-full bg-raised px-2.5 py-0.5 text-fg">
                  жанр: {g}
                </span>
              ))}
              {result.criteria.avoid_genres.map((g) => (
                <span key={`no-${g}`} className="rounded-full bg-danger/15 px-2.5 py-0.5 text-danger">
                  без: {g}
                </span>
              ))}
              {(result.criteria.year_from || result.criteria.year_to) && (
                <span className="rounded-full bg-raised px-2.5 py-0.5 text-muted">
                  годы: {result.criteria.year_from ?? '…'}–{result.criteria.year_to ?? '…'}
                </span>
              )}
            </div>

            {result.comparison && <p className="mt-3 text-xs text-muted">{result.comparison.summary}</p>}

            {result.tracks.length > 0 && (
              <div className="mt-4 flex flex-wrap gap-2">
                <Button
                  variant="primary"
                  icon="play"
                  onClick={() => playAll(result.tracks, { context: 'assistant:recommend' })}
                >
                  Слушать подборку ({tracksWord(result.tracks.length)})
                </Button>
                {!canPlayAll() && (
                  <Button variant="secondary" icon="queue" onClick={enqueueAll}>
                    Добавить в очередь
                  </Button>
                )}
                <Button variant="secondary" icon="playlist" busy={saving} onClick={() => void savePlaylist()}>
                  Сохранить в плейлист
                </Button>
              </div>
            )}
          </div>

          {result.status !== 'ok' ? (
            <Empty
              icon="note"
              title={result.status === 'empty_library' ? 'Библиотека пуста' : 'Подходящих треков не нашлось'}
              text={result.message}
            />
          ) : (
            <ul className="divide-y divide-line/60 overflow-hidden rounded-2xl border border-line bg-surface">
              {result.tracks.map((track, idx) => (
                <li key={`${track.ref}-${idx}`} className="flex items-center gap-3 px-3 py-2.5 hover:bg-fg/5">
                  <button
                    type="button"
                    onClick={() => playOne(track)}
                    className="flex min-w-0 flex-1 items-center gap-3 text-left"
                  >
                    <Cover src={track.cover_small_url || track.cover_url} alt="" className="h-11 w-11 shrink-0 rounded-lg" />
                    <div className="min-w-0 flex-1">
                      <div className="truncate font-medium">{track.title}</div>
                      <div className="truncate text-xs text-muted">
                        {track.artist}
                        {track.album_title ? ` · ${track.album_title}` : ''}
                        {track.year ? ` (${track.year})` : ''}
                      </div>
                      <div className="mt-0.5 truncate text-[11px] text-accent">{track.reason}</div>
                    </div>
                  </button>
                  {track.duration_s != null && <span className="shrink-0 text-xs text-dim">{fmtDuration(track.duration_s)}</span>}
                  <IconButton icon="play" label={`Послушать «${track.title}»`} onClick={() => playOne(track)} className="!text-accent" />
                </li>
              ))}
            </ul>
          )}
        </div>
      )}
    </div>
  );
}
