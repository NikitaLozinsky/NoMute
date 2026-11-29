import { useState } from 'react';
import { api } from '../api/client';
import { tracksWord } from '../lib/format';
import { useAsync } from '../lib/hooks';
import { navigate } from '../lib/router';
import { useSession } from '../lib/session';
import { attempt, toast } from '../lib/ui';
import { Icon } from './Icon';
import { Button, Spinner, cx } from './ui';

export function detectClientOs(): { label: string; defaultMusicHint: string } {
  const nav = navigator as Navigator & { userAgentData?: { platform?: string } };
  const raw = `${nav.userAgentData?.platform ?? ''} ${navigator.userAgent}`.toLowerCase();
  if (raw.includes('android')) return { label: 'Android', defaultMusicHint: 'Память устройства / Music' };
  if (raw.includes('iphone') || raw.includes('ipad') || raw.includes('ios')) {
    return { label: 'iOS', defaultMusicHint: 'Файлы / На iPhone / Музыка' };
  }
  if (raw.includes('win')) return { label: 'Windows', defaultMusicHint: 'C:\\Users\\<Имя>\\Music' };
  if (raw.includes('mac')) return { label: 'macOS', defaultMusicHint: '~/Music' };
  return { label: 'Linux', defaultMusicHint: '~/Music (XDG_MUSIC_DIR)' };
}

/**
 * Displays native OS Music directory discovered by the Java 21 server (`~/Music`, `%USERPROFILE%\Music`, etc.)
 * and lets admins link tracks directly into NoMute's Navidrome library with zero extra disk usage.
 */
export function OsMusicCard({
  onPickDeviceFolder,
  compact = false,
}: {
  onPickDeviceFolder?: () => void;
  compact?: boolean;
}) {
  const { me } = useSession();
  const res = useAsync((s) => api.localMusic(s), []);
  const [selected, setSelected] = useState<Set<string>>(() => new Set());
  const [busy, setBusy] = useState(false);
  const clientOs = detectClientOs();
  const info = res.data;

  const toggleFolder = (name: string) => {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(name)) next.delete(name);
      else next.add(name);
      return next;
    });
  };

  const sync = async () => {
    if (busy) return;
    setBusy(true);
    const list = selected.size > 0 ? [...selected] : undefined;
    const out = await attempt(() => api.importLocalMusic(list));
    setBusy(false);
    if (!out) return;
    if (out.imported_count > 0) {
      toast(`Подключено ${tracksWord(out.imported_count)} из папки ОС — Navidrome сканирует библиотеку`, 'success');
      res.reload(true);
    } else {
      toast('Все выбранные треки из этой папки уже подключены в NoMute', 'success');
    }
  };

  const pendingCount = info ? Math.max(0, info.total_tracks - info.synced_tracks) : 0;

  return (
    <section className="nm-tile nm-spotlight mx-4 mb-4 space-y-2.5 p-3.5" aria-label="Нативная папка музыки ОС">
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="min-w-0 flex-1">
          <div className="flex flex-wrap items-center gap-2">
            <Icon name="disc" size={18} className="shrink-0 text-accent" />
            <span className="text-sm font-semibold">Локальная папка музыки ({clientOs.label})</span>
            {info && (
              <span className="rounded-full bg-accent/15 px-2 py-0.5 font-mono text-[10px] font-semibold text-accent">
                Сервер: {info.os_family.toUpperCase()}
              </span>
            )}
          </div>
          <p className="mt-0.5 text-xs text-muted">
            {info?.exists
              ? `Найдена папка сервера: ${info.detected_path} · ${tracksWord(info.total_tracks)} (${info.total_mb} МБ)`
              : `Стандартный путь для ${clientOs.label}: ${clientOs.defaultMusicHint}`}
          </p>
        </div>
        {res.loading && <Spinner size={16} className="text-accent" />}
      </div>

      {info?.exists && info.folders.length > 0 && (
        <div className="flex flex-wrap gap-1.5">
          {(compact ? info.folders.slice(0, 8) : info.folders).map((f) => {
            const on = selected.has(f.name);
            const allSynced = f.synced_count >= f.track_count;
            return (
              <button
                key={f.name}
                type="button"
                onClick={() => toggleFolder(f.name)}
                className={cx(
                  'inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-xs transition',
                  on
                    ? 'border-accent bg-accent/20 text-fg font-semibold'
                    : allSynced
                      ? 'border-accent/35 bg-accent/10 text-accent'
                      : 'border-line/70 bg-bg/55 text-muted hover:border-accent/50 hover:text-fg',
                )}
              >
                <span className="truncate max-w-40">{f.name}</span>
                <span className="font-mono text-[10px] opacity-80">
                  {allSynced ? `✓ ${f.track_count}` : f.track_count}
                </span>
              </button>
            );
          })}
        </div>
      )}

      <div className="flex flex-wrap items-center gap-2 pt-0.5">
        {me.is_admin && info?.exists && info.total_tracks > 0 && (
          <Button small variant="primary" icon="link" busy={busy} onClick={() => void sync()}>
            {selected.size > 0
              ? `Подключить выбранные (${selected.size})`
              : pendingCount > 0
                ? `Подключить в NoMute (${pendingCount})`
                : `Синхронизировать (${info.total_tracks})`}
          </Button>
        )}
        {onPickDeviceFolder ? (
          <Button small icon="upload" onClick={onPickDeviceFolder}>
            Выбрать папку с этого устройства
          </Button>
        ) : (
          <Button small icon="upload" onClick={() => navigate('/upload')}>
            Выбрать папку / файлы с устройства
          </Button>
        )}
      </div>
    </section>
  );
}
