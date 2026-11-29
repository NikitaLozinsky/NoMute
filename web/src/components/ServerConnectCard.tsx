import { useState } from 'react';
import { api } from '../api/client';
import { useAsync } from '../lib/hooks';
import { canShare, copyText, shareText } from '../lib/share';
import { toast } from '../lib/ui';
import { Icon } from './Icon';
import { TargetPicker } from './TargetPicker';
import { Button, Spinner } from './ui';

/**
 * Displays shareable PC / LAN / VPS URLs, APK download link, and Android setup instructions
 * discovered by the Java server (`GET /api/server/connect`).
 */
export function ServerConnectCard({ compact = false }: { compact?: boolean }) {
  const res = useAsync((s) => api.serverConnect(s), []);
  const [showAndroid, setShowAndroid] = useState(!compact);
  const d = res.data;

  const copy = async (value: string, msg: string) => {
    toast((await copyText(value)) ? msg : 'Не удалось скопировать', 'success');
  };

  if (res.loading) {
    return (
      <div className="nm-tile mx-4 mt-3 flex items-center justify-center p-5">
        <Spinner className="text-accent" />
      </div>
    );
  }

  if (res.error || !d) {
    return (
      <div className="nm-tile mx-4 mt-3 p-4 text-sm text-muted">
        Не удалось получить адреса Java-сервера. Убедитесь, что запущен <code className="font-mono text-fg">backend-java</code> на порту 8080.
      </div>
    );
  }

  return (
    <section className="nm-tile nm-spotlight mx-4 mt-3 space-y-3 p-4" aria-label="Адреса и ссылки сервера">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="min-w-0">
          <div className="flex items-center gap-2">
            <span className="font-bold text-fg">{d.node_name}</span>
            <span className="rounded-full bg-accent/15 px-2 py-0.5 font-mono text-[10px] font-semibold text-accent">
              Java {d.java_version}
            </span>
          </div>
          <p className="mt-0.5 text-xs text-muted">
            Скопируйте адрес ниже и отправьте друзьям для входа с телефона или ноутбука
          </p>
        </div>
        <div className="flex items-center gap-1.5 text-[11px] font-mono">
          <StatusPill ok={d.navidrome_up} label="Navidrome" />
          <StatusPill ok={d.python_sidecar_up} label="Sidecar" />
        </div>
      </div>

      <div className="space-y-2">
        {d.endpoints.map((ep) => (
          <div key={ep.kind + ep.web_url} className="rounded-xl border border-line/60 bg-bg/55 p-3">
            <div className="flex items-start justify-between gap-2">
              <div className="min-w-0 flex-1">
                <div className="text-xs font-semibold text-accent">{ep.label}</div>
                <div className="mt-0.5 break-all font-mono text-[13px] font-semibold text-fg">{ep.web_url}</div>
                <div className="mt-0.5 text-[11px] text-muted">{ep.hint}</div>
              </div>
              <div className="flex shrink-0 items-center gap-1">
                <Button small icon="paste" onClick={() => void copy(ep.web_url, 'Ссылка на сайт скопирована')}>
                  Сайт
                </Button>
                {canShare() && (
                  <Button
                    small
                    icon="send"
                    onClick={() => void shareText(`NoMute (${ep.label}): ${ep.web_url}`)}
                    aria-label="Поделиться ссылкой"
                  />
                )}
              </div>
            </div>
            {ep.music_url !== ep.web_url && (
              <div className="mt-2 flex flex-wrap items-center justify-between gap-2 border-t border-line/40 pt-2 text-[11px]">
                <span className="truncate font-mono text-muted">Subsonic / Android: {ep.music_url}</span>
                <button
                  type="button"
                  onClick={() => void copy(ep.music_url, 'Адрес Navidrome скопирован')}
                  className="font-semibold text-accent hover:underline"
                >
                  Копировать адрес музыки
                </button>
              </div>
            )}
          </div>
        ))}
      </div>

      <div className="border-t border-line/50 pt-2.5">
        <TargetPicker />
      </div>

      <div className="flex flex-wrap items-center gap-2 pt-0.5">
        <a
          href="/app/latest.apk"
          download="NoMute.apk"
          className="inline-flex h-8 items-center gap-1.5 rounded-xl bg-accent px-3 text-xs font-semibold text-on-accent shadow-sm transition hover:brightness-110"
        >
          <Icon name="install" size={14} />
          Скачать APK
        </a>
        <Button small icon="paste" onClick={() => void copy(d.apk_url, 'Ссылка на APK скопирована')}>
          Копировать ссылку ({d.apk_url})
        </Button>
        <Button small icon="chevron" onClick={() => setShowAndroid((v) => !v)}>
          {showAndroid ? 'Скрыть шаги для Android' : 'Как подключиться с Android'}
        </Button>
      </div>

      {showAndroid && (
        <div className="rounded-xl border border-accent/20 bg-accent/8 p-3 text-xs leading-relaxed text-fg/90">
          <div className="mb-1.5 flex items-center gap-1.5 font-semibold text-accent">
            <Icon name="link" size={14} />
            <span>Подключение приложения NoMute на телефоне</span>
          </div>
          <ol className="list-inside list-decimal space-y-1 text-muted">
            {d.android.steps.map((step, i) => (
              <li key={i} className="break-all">
                {step}
              </li>
            ))}
          </ol>
        </div>
      )}
    </section>
  );
}

function StatusPill({ ok, label }: { ok: boolean; label: string }) {
  return (
    <span
      className={`inline-flex items-center gap-1 rounded-full px-2 py-0.5 ${
        ok ? 'bg-[#50fa7b]/15 text-[#50fa7b]' : 'bg-warn/15 text-warn'
      }`}
    >
      <span className={`h-1.5 w-1.5 rounded-full ${ok ? 'bg-[#50fa7b]' : 'bg-warn'}`} />
      {label}
    </span>
  );
}
