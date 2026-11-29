import { useState } from 'react';
import { api } from '../api/client';
import { useAsync } from '../lib/hooks';
import {
  addRemoteServer,
  removeRemoteServer,
  setDownloadTarget,
  useDownloadTarget,
} from '../lib/downloadTarget';
import { toast } from '../lib/ui';
import { Icon } from './Icon';
import { Button, Field, Sheet, cx } from './ui';

/**
 * Lets the user choose WHERE downloads go:
 * - Current NoMute server (`local`)
 * - Directly onto this device as audio file (`device`)
 * - A remote NoMute server such as a remote VPS or another host (`remote`)
 */
export function TargetPicker({ compact = false }: { compact?: boolean }) {
  const { target, remote, servers } = useDownloadTarget();
  const conn = useAsync((s) => api.serverConnect(s), []);
  const [manageOpen, setManageOpen] = useState(false);
  const [label, setLabel] = useState('');
  const [url, setUrl] = useState('');
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');

  const suggestedPublic = conn.data?.endpoints.find((e) => e.kind === 'public');

  const activeTitle =
    target.kind === 'device'
      ? 'На устройство (.mp3)'
      : target.kind === 'remote' && remote
        ? `Сервер: ${remote.label}`
        : 'Этот сервер';

  const onAdd = (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = url.trim().replace(/\/+$/, '');
    if (!trimmed.startsWith('http://') && !trimmed.startsWith('https://')) {
      toast('Введите адрес вида https://... или http://...', 'error');
      return;
    }
    addRemoteServer({ label: label.trim() || trimmed, url: trimmed, username, password });
    setLabel('');
    setUrl('');
    setUsername('');
    setPassword('');
    setManageOpen(false);
    toast('Удалённый сервер выбран для загрузок', 'success');
  };

  return (
    <>
      <div className={cx('flex flex-wrap items-center gap-1.5', compact ? 'text-xs' : 'text-xs sm:text-sm')}>
        <span className="mr-1 text-dim">Куда качать:</span>
        <button
          type="button"
          onClick={() => setDownloadTarget({ kind: 'local' })}
          className={cx(
            'inline-flex items-center gap-1 rounded-full border px-2.5 py-1 font-medium transition',
            target.kind === 'local'
              ? 'border-accent bg-accent/18 text-fg'
              : 'border-line/70 bg-bg/50 text-muted hover:text-fg',
          )}
        >
          <Icon name="server" size={13} className="text-accent" />
          Этот сервер
        </button>

        <button
          type="button"
          onClick={() => setDownloadTarget({ kind: 'device' })}
          className={cx(
            'inline-flex items-center gap-1 rounded-full border px-2.5 py-1 font-medium transition',
            target.kind === 'device'
              ? 'border-accent bg-accent/18 text-fg'
              : 'border-line/70 bg-bg/50 text-muted hover:text-fg',
          )}
        >
          <Icon name="install" size={13} className="text-accent" />
          На устройство
        </button>

        {servers.map((srv) => {
          const on = target.kind === 'remote' && remote?.id === srv.id;
          return (
            <button
              key={srv.id}
              type="button"
              onClick={() => setDownloadTarget({ kind: 'remote', serverId: srv.id })}
              className={cx(
                'inline-flex items-center gap-1 rounded-full border px-2.5 py-1 font-medium transition',
                on
                  ? 'border-accent bg-accent/18 text-fg'
                  : 'border-line/70 bg-bg/50 text-muted hover:text-fg',
              )}
            >
              <Icon name="link" size={12} className="text-accent" />
              <span className="max-w-36 truncate">{srv.label}</span>
            </button>
          );
        })}

        <button
          type="button"
          onClick={() => {
            if (suggestedPublic && !servers.some((s) => s.url === suggestedPublic.web_url)) {
              setLabel('Удалённый VPS');
              setUrl(suggestedPublic.web_url);
            }
            setManageOpen(true);
          }}
          className="inline-flex items-center gap-1 rounded-full border border-dashed border-line/80 px-2.5 py-1 text-muted transition hover:border-accent/60 hover:text-fg"
          title="Добавить или настроить сервер NoMute"
        >
          <Icon name="plus" size={12} />
          {compact ? 'Сервер' : `Серверы (${activeTitle})`}
        </button>
      </div>

      <Sheet open={manageOpen} onClose={() => setManageOpen(false)} title="Серверы для скачивания">
        <div className="space-y-4">
          <p className="text-xs leading-relaxed text-muted">
            Выберите, куда отправлять треки: в библиотеку текущего сервера, на другой сервер NoMute (например, ваш VPS или ПК друга), или скачивать файлы напрямую на устройство.
          </p>

          {servers.length > 0 && (
            <ul className="space-y-2">
              {servers.map((srv) => (
                <li key={srv.id} className="flex items-center gap-2 rounded-xl border border-line/70 bg-bg/55 p-2.5">
                  <button
                    type="button"
                    onClick={() => {
                      setDownloadTarget({ kind: 'remote', serverId: srv.id });
                      setManageOpen(false);
                    }}
                    className="min-w-0 flex-1 text-left"
                  >
                    <div className="truncate text-sm font-semibold text-fg">{srv.label}</div>
                    <div className="truncate font-mono text-xs text-muted">{srv.url}</div>
                  </button>
                  <Button small icon="trash" onClick={() => removeRemoteServer(srv.id)} aria-label="Удалить сервер" />
                </li>
              ))}
            </ul>
          )}

          <form onSubmit={onAdd} className="space-y-3 rounded-xl border border-line/70 bg-surface p-3">
            <div className="text-sm font-semibold">Добавить сервер NoMute</div>
            <Field label="Название">
              <input className="input" value={label} onChange={(e) => setLabel(e.target.value)} placeholder="Например: Мой VPS" />
            </Field>
            <Field label="URL сервера">
              <input className="input" value={url} onChange={(e) => setUrl(e.target.value)} placeholder="https://music.example.com:8445" inputMode="url" />
            </Field>
            <div className="grid grid-cols-2 gap-2">
              <Field label="Логин (если отличается)">
                <input className="input" value={username} onChange={(e) => setUsername(e.target.value)} placeholder="username" autoComplete="off" />
              </Field>
              <Field label="Пароль">
                <input className="input" type="password" value={password} onChange={(e) => setPassword(e.target.value)} placeholder="••••••" autoComplete="off" />
              </Field>
            </div>
            <Button type="submit" variant="primary" block icon="plus">
              Сохранить и выбрать
            </Button>
          </form>
        </div>
      </Sheet>
    </>
  );
}
