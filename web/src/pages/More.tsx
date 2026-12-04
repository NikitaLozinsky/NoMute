import { useEffect, useState, type ReactNode } from 'react';
import { api } from '../api/client';
import type { SoulseekStatusOut } from '../api/types';
import { STANDALONE } from '../lib/embedded';
import { useSession } from '../lib/session';
import { Icon, type IconName } from '../components/Icon';
import { PageHeader, Spinner, cx } from '../components/ui';
import { useAsync } from '../lib/hooks';
import { notifyPermission, requestNotifyPermission, type NotifyPermission } from '../lib/notify';
import { Link } from '../lib/router';
import { setSmartEnabled, useSmartEnabled } from '../lib/smartShuffle';
import { setStylePreset, STYLE_META, STYLE_PRESETS, THEME_META, toggleTheme, useStylePreset, useTheme } from '../lib/theme';
import { attempt, confirmDialog, toast } from '../lib/ui';
import { toggleXRay, useXRayState } from '../lib/xray';

interface InstallPromptEvent extends Event {
  prompt: () => Promise<void>;
  userChoice: Promise<{ outcome: 'accepted' | 'dismissed' }>;
}

// beforeinstallprompt fires early, possibly before this page mounts: keep it globally.
let deferredInstall: InstallPromptEvent | null = null;
window.addEventListener('beforeinstallprompt', (e) => {
  e.preventDefault();
  deferredInstall = e as InstallPromptEvent;
});

export function MorePage() {
  const { me, logout } = useSession();
  const [perm, setPerm] = useState<NotifyPermission>(notifyPermission);
  const [canInstall, setCanInstall] = useState(!!deferredInstall);
  const [loggingOut, setLoggingOut] = useState(false);
  const [logoutFailed, setLogoutFailed] = useState(false);
  const smart = useSmartEnabled();
  const theme = useTheme();
  const stylePreset = useStylePreset();
  const { traces } = useXRayState();
  const standalone = window.matchMedia('(display-mode: standalone)').matches;

  useEffect(() => {
    const on = () => setCanInstall(!!deferredInstall);
    window.addEventListener('beforeinstallprompt', on);
    window.addEventListener('appinstalled', on);
    return () => {
      window.removeEventListener('beforeinstallprompt', on);
      window.removeEventListener('appinstalled', on);
    };
  }, []);

  const enableNotifications = async () => {
    const p = await requestNotifyPermission();
    setPerm(p);
    if (p === 'granted') toast('Уведомления включены', 'success');
    else if (p === 'denied') toast('Уведомления запрещены. Разрешите их в настройках сайта в браузере.', 'error');
  };

  const install = async () => {
    if (!deferredInstall) return;
    await deferredInstall.prompt();
    await deferredInstall.userChoice.catch(() => undefined);
    deferredInstall = null;
    setCanInstall(false);
  };

  const runLogout = async () => {
    if (loggingOut) return;
    setLoggingOut(true);
    setLogoutFailed(false);
    try {
      const ok = await logout();
      if (!ok) setLogoutFailed(true);
    } finally {
      setLoggingOut(false);
    }
  };

  const doLogout = async () => {
    if (loggingOut) return;
    if (await confirmDialog({ title: 'Выйти из аккаунта?', okLabel: 'Выйти' })) {
      await runLogout();
    }
  };

  const permText: Record<NotifyPermission, string> = {
    granted: 'Включены',
    denied: 'Запрещены в настройках браузера',
    default: 'Нажмите, чтобы включить',
    unsupported: 'Не поддерживаются этим браузером',
  };

  return (
    <div>
      <PageHeader title="Ещё" />
      <div className="mx-4 mb-4 flex items-center gap-3 rounded-xl bg-surface p-4">
        <span className="flex h-12 w-12 items-center justify-center rounded-full bg-accent text-lg font-bold uppercase text-on-accent">{me.username.slice(0, 1)}</span>
        <div className="min-w-0 flex-1">
          <div className="truncate font-semibold">{me.username}</div>
          <div className="truncate text-xs text-muted">
            {me.is_admin ? 'Администратор' : 'Пользователь'}
            {me.email ? ` · ${me.email}` : ''}
            {me.google_email ? ` · Google: ${me.google_email}` : ''}
          </div>
        </div>
      </div>

      <ul className="nm-tile mx-4 overflow-hidden">
        {STANDALONE && <Item icon="sparkle" to="/assistant" title="Ассистент" sub="Скриншот, список или просьба — найдёт и скачает" />}
        {STANDALONE && (
          <Item
            icon="shuffleSmart"
            title="Умное перемешивание в режимах"
            sub="Кнопка перемешивания в плейлисте и «Понравившихся» добавляет рекомендации"
            onClick={() => setSmartEnabled(!smart)}
            right={<Switch on={smart} />}
          />
        )}
        <Item icon="upload" to="/upload" title="Загрузить файлы" sub="Свои аудиофайлы с телефона" />
        <Item icon="playlist" to="/playlists" title="Плейлисты" sub="Ваши плейлисты в Navidrome" />
        <Item icon="transfer" to="/import" title="Перенести музыку" sub="Из Яндекс Музыки и Spotify: ♥, плейлисты, альбомы" />
        {me.is_admin && <Item icon="user" to="/admin" title="Пользователи и приглашения" sub="Расходы на ИИ, песни, коды для новых людей" />}
        {me.is_admin && <SoulseekSettings />}
        {/* the player is here: in the browser, and the app's own on Android */}
        <Item icon="install" href="/app/latest.apk" download="NoMute.apk" title="Скачать приложение для Android (APK)" sub="NoMute APK · также сохраняется в папке releases/ проекта" />
        {STANDALONE && (
          <>
            <Item
              icon="sun"
              title="Тема оформления"
              sub={`Сейчас: ${THEME_META[theme].label} · переключить (Alt+T)`}
              onClick={() => toggleTheme()}
              right={<span className="rounded-full bg-accent/15 px-2 py-0.5 font-mono text-[11px] font-semibold text-accent">{THEME_META[theme].label}</span>}
            />
            <li className="border-t border-line/60 px-4 py-3.5">
              <div className="mb-2.5 flex items-center justify-between">
                <div>
                  <div className="text-[15px] font-medium">Стиль интерфейса</div>
                  <div className="text-xs text-muted">Переключение в реальном времени (Alt+S · сейчас: {STYLE_META[stylePreset].name})</div>
                </div>
              </div>
              <div className="grid grid-cols-2 gap-2">
                {STYLE_PRESETS.map((preset) => {
                  const selected = preset.id === stylePreset;
                  return (
                    <button
                      key={preset.id}
                      type="button"
                      onClick={() => setStylePreset(preset.id)}
                      className={cx(
                        'nm-spotlight flex flex-col items-start gap-1.5 rounded-xl border p-3 text-left transition-all',
                        selected
                          ? 'border-accent bg-accent/12 shadow-[0_0_20px_var(--brand-soft)]'
                          : 'border-line/70 bg-raised/70 hover:border-accent/40 hover:bg-hover/70',
                      )}
                    >
                      <div className="flex w-full items-center justify-between gap-2">
                        <span className="text-[13px] font-semibold text-fg">{preset.name}</span>
                        <span className="flex items-center gap-1" aria-hidden="true">
                          {preset.swatches.map((hex, idx) => (
                            <span
                              key={hex + idx}
                              className="h-2.5 w-2.5 rounded-full border border-white/15"
                              style={{ backgroundColor: hex }}
                            />
                          ))}
                        </span>
                      </div>
                      <span className="text-[11px] leading-snug text-muted">{preset.subtitle}</span>
                    </button>
                  );
                })}
              </div>
            </li>
          </>
        )}
        <Item
          icon="sparkle"
          title="Рентген логики и трафика"
          sub="Трассировка запросов, сервисов и времени ответа (Alt+L)"
          onClick={() => toggleXRay()}
          right={traces.length > 0 ? <span className="rounded-full bg-accent/15 px-2 py-0.5 font-mono text-[11px] font-semibold text-accent">{traces.length}</span> : undefined}
        />
        {me.public_music_url && <Item icon="external" href={me.public_music_url} title="Navidrome" sub="Веб-интерфейс библиотеки" />}
        <Item
          icon="bell"
          title="Уведомления"
          sub={permText[perm]}
          onClick={perm === 'default' ? enableNotifications : undefined}
          right={perm === 'granted' ? <Icon name="check" size={20} className="text-accent" /> : undefined}
        />
        {canInstall && !standalone && <Item icon="install" title="Установить приложение" sub="На домашний экран, с «Поделиться» → NoMute" onClick={install} />}
        <Item
          icon="logout"
          title={loggingOut ? 'Выходим…' : 'Выйти'}
          sub={logoutFailed ? 'Не удалось завершить сессию на сервере — нажмите, чтобы повторить' : undefined}
          onClick={logoutFailed ? runLogout : doLogout}
          danger
        />
      </ul>
      {logoutFailed && (
        <div className="mx-4 mt-3 flex items-center justify-between gap-3 rounded-xl border border-danger/30 bg-danger/10 px-4 py-3 text-sm text-fg">
          <span>Выход не завершён: сервер не ответил. Сессия остаётся активной.</span>
          <button
            type="button"
            onClick={() => void runLogout()}
            disabled={loggingOut}
            className="shrink-0 rounded-lg bg-danger px-3 py-1.5 text-xs font-semibold text-white disabled:opacity-50"
          >
            Повторить
          </button>
        </div>
      )}

      <p className="px-6 py-6 text-center text-xs text-dim">NoMute · личный музыкальный сервис</p>
    </div>
  );
}

const SOULSEEK_STATE: Record<SoulseekStatusOut['state'], string> = {
  disabled: 'Источник выключен',
  unreachable: 'slskd недоступен',
  auth_error: 'Ошибка ключа API',
  connecting: 'Вход в сеть Soulseek',
  disconnected: 'Нет подключения к сети Soulseek',
  ready: 'Подключён к сети Soulseek',
};

function SoulseekSettings() {
  const res = useAsync((signal) => api.soulseekStatus(false, signal), []);
  const [busy, setBusy] = useState(false);
  const run = async () => {
    if (busy) return;
    setBusy(true);
    const result = await attempt(() => api.soulseekStatus(true));
    if (result) res.setData(result);
    setBusy(false);
  };
  const status = res.data;
  // Soulseek is off unless its account is configured: nothing to check then
  if (!status || status.state === 'disabled') return null;
  const summary = status?.search_error ? 'Пробный поиск не ответил'
    : status?.search_matches != null ? `Поиск ответил: ${status.search_matches} файлов`
    : status ? SOULSEEK_STATE[status.state] : 'Проверить подключение и поиск';
  return (
    <Item icon="search" title="Проверить Soulseek" onClick={run}
      sub={busy ? 'Проверяем…' : summary}
      right={busy ? <Spinner size={18} /> : undefined} />
  );
}

function Switch({ on }: { on: boolean }) {
  return (
    <span role="switch" aria-checked={on} className={cx('relative h-6 w-10 shrink-0 rounded-full transition-colors', on ? 'bg-accent' : 'bg-line')}>
      <span className={cx('absolute top-0.5 h-5 w-5 rounded-full bg-white shadow transition-all', on ? 'left-[18px]' : 'left-0.5')} />
    </span>
  );
}

function Item({
  icon,
  title,
  sub,
  to,
  href,
  download,
  onClick,
  right,
  danger,
}: {
  icon: IconName;
  title: string;
  sub?: string;
  to?: string;
  href?: string;
  download?: string;
  onClick?: () => void;
  right?: ReactNode;
  danger?: boolean;
}) {
  const inner = (
    <>
      <Icon name={icon} size={22} className={danger ? 'text-danger' : 'text-muted'} />
      <span className="min-w-0 flex-1">
        <span className={cx('block', danger && 'text-danger')}>{title}</span>
        {sub && <span className="block truncate text-xs text-muted">{sub}</span>}
      </span>
      {right ?? ((to || href || onClick) && <Icon name={download ? 'install' : href ? 'external' : 'chevron'} size={18} className="text-dim" />)}
    </>
  );
  const cls = 'flex min-h-16 w-full items-center gap-4 px-4 py-2 text-left hover:bg-fg/5';
  return (
    <li className="border-b border-line/60 last:border-0">
      {to ? (
        <Link to={to} className={cls}>
          {inner}
        </Link>
      ) : href ? (
        <a
          href={href}
          download={download}
          target={download ? undefined : '_blank'}
          rel={download ? undefined : 'noopener noreferrer'}
          className={cls}
        >
          {inner}
        </a>
      ) : onClick ? (
        <button type="button" onClick={onClick} className={cls}>
          {inner}
        </button>
      ) : (
        <div className={cls}>{inner}</div>
      )}
    </li>
  );
}
