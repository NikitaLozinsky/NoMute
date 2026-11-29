import { useRef } from 'react';
import { useActiveDownloads } from '../lib/notify';
import { Link } from '../lib/router';
import { useSession } from '../lib/session';
import { applyAuroraForTab, TAB_GRADIENTS } from '../lib/theme';
import { Icon, type IconName } from './Icon';
import type { Tab } from './TabBar';
import { cx } from './ui';

interface NavEntry {
  id: string;
  to: string;
  label: string;
  icon: IconName;
  tab?: Tab;
  badge?: number;
}

/**
 * Persistent left navigation sidebar on desktop screens (>= 768px), inspired by
 * Yandex Music and Spotify while preserving NoMute's Obsidian & Violet glass aesthetic.
 */
export function DesktopSidebar({
  activeTab,
  routePath,
}: {
  activeTab: Tab | null;
  routePath: string;
}) {
  const { me } = useSession();
  const activeDownloads = useActiveDownloads();
  const asideRef = useRef<HTMLElement>(null);

  const onMove = (e: React.PointerEvent<HTMLElement>) => {
    const el = asideRef.current;
    if (!el) return;
    const r = el.getBoundingClientRect();
    el.style.setProperty('--sx', `${e.clientX - r.left}px`);
    el.style.setProperty('--sy', `${e.clientY - r.top}px`);
  };

  const mainNav: NavEntry[] = [
    { id: 'home', to: '/home', label: 'Главная', icon: 'home', tab: 'home' },
    { id: 'search', to: '/search', label: 'Поиск', icon: 'search', tab: 'search' },
    { id: 'library', to: '/library', label: 'Библиотека', icon: 'library', tab: 'library', badge: activeDownloads || undefined },
  ];

  const quickLib: NavEntry[] = [
    { id: 'liked', to: '/liked', label: 'Понравившиеся', icon: 'heart' },
    { id: 'playlists', to: '/playlists', label: 'Плейлисты', icon: 'playlist' },
    { id: 'artists', to: '/artists', label: 'Исполнители', icon: 'user' },
    { id: 'albums', to: '/lib/albums', label: 'Все альбомы', icon: 'disc' },
    { id: 'downloads', to: '/library?tab=downloads', label: 'Загрузки', icon: 'download', badge: activeDownloads || undefined },
  ];

  const toolsNav: NavEntry[] = [
    { id: 'assistant', to: '/assistant', label: 'ИИ-подбор', icon: 'sparkle', tab: 'assistant' },
    { id: 'import', to: '/import', label: 'Перенести музыку', icon: 'transfer' },
    { id: 'upload', to: '/upload', label: 'Загрузить файлы', icon: 'upload' },
  ];

  const isActive = (item: NavEntry) => {
    if (item.id === 'downloads') return routePath === '/downloads' || (routePath === '/library' && window.location.hash.includes('tab=downloads'));
    if (item.id === 'library') return routePath === '/library' && !window.location.hash.includes('tab=downloads');
    if (item.tab && activeTab === item.tab) return true;
    return routePath === item.to || (item.to !== '/home' && routePath.startsWith(item.to + '/'));
  };

  const renderGroup = (title: string | null, items: NavEntry[]) => (
    <div className="space-y-0.5">
      {title && (
        <div className="px-3 pb-1 pt-3 text-[10px] font-bold uppercase tracking-widest text-dim/90">
          {title}
        </div>
      )}
      {items.map((item) => {
        const on = isActive(item);
        return (
          <Link
            key={item.id}
            to={item.to}
            aria-current={on ? 'page' : undefined}
            onPointerEnter={() => {
              const p = TAB_GRADIENTS[item.tab ?? 'home'];
              if (asideRef.current && p) {
                asideRef.current.style.setProperty('--sh1', p.hdr1);
              }
              if (item.tab) applyAuroraForTab(item.tab);
            }}
            className={cx(
              'nm-sidebar-item group relative flex items-center gap-3 rounded-xl px-3 py-2 text-[13.5px] font-medium transition-all',
              on
                ? 'bg-accent/18 text-fg shadow-[inset_0_1px_0_rgba(255,255,255,0.08)]'
                : 'text-muted hover:bg-fg/6 hover:text-fg',
            )}
          >
            {on && (
              <span
                className="absolute left-0 top-2 bottom-2 w-0.5 rounded-r bg-gradient-to-b from-accent to-accent-pink shadow-[0_0_10px_var(--line-glow)]"
                aria-hidden="true"
              />
            )}
            <Icon
              name={item.icon}
              size={18}
              stroke={on ? 2.3 : 1.9}
              className={cx('shrink-0 transition-colors', on ? 'text-accent' : 'text-dim group-hover:text-fg/85')}
            />
            <span className="min-w-0 flex-1 truncate">{item.label}</span>
            {item.badge && item.badge > 0 && (
              <span className="rounded-full bg-accent px-1.5 py-0.5 text-[10px] font-bold leading-none text-on-accent">
                {item.badge > 99 ? '99+' : item.badge}
              </span>
            )}
          </Link>
        );
      })}
    </div>
  );

  return (
    <aside
      ref={asideRef}
      onPointerMove={onMove}
      aria-label="Боковая навигация"
      className="nm-desktop-sidebar fixed left-0 top-0 bottom-[var(--player-h,0px)] z-40 hidden w-60 flex-col border-r border-line/60 px-3 pb-3 pt-4 md:flex lg:w-64"
    >
      <Link to="/home" className="group mb-4 flex items-center gap-2.5 px-2.5 py-1">
        <span
          className="nm-brand-glyph inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-xl font-mono text-sm font-extrabold transition-transform group-hover:scale-105"
          aria-hidden="true"
        >
          N
        </span>
        <div className="min-w-0 flex-1">
          <span className="block text-[16px] font-bold tracking-tight text-fg">NoMute</span>
          <span className="block text-[10px] font-medium uppercase tracking-wider text-dim">Personal Stream</span>
        </div>
      </Link>

      <nav className="no-scrollbar flex-1 space-y-2 overflow-y-auto pr-0.5">
        {renderGroup(null, mainNav)}
        {renderGroup('Коллекция', quickLib)}
        {renderGroup('Сервисы', toolsNav)}
      </nav>

      <div className="mt-3 space-y-1.5 border-t border-line/60 pt-3">
        {me.is_admin && (
          <Link
            to="/admin"
            className={cx(
              'flex items-center gap-2.5 rounded-xl px-3 py-1.5 text-xs font-medium transition',
              routePath.startsWith('/admin') ? 'bg-accent/18 text-fg' : 'text-muted hover:bg-fg/6 hover:text-fg',
            )}
          >
            <Icon name="user" size={15} className="text-accent" />
            <span className="truncate">Админ-панель и расходы</span>
          </Link>
        )}

        <Link
          to="/more"
          aria-current={routePath === '/more' ? 'page' : undefined}
          className={cx(
            'nm-tile nm-spotlight flex items-center gap-2.5 rounded-2xl p-2.5 transition',
            routePath === '/more' && 'border-accent/60 bg-accent/12',
          )}
        >
          <span className="flex h-9 w-9 shrink-0 items-center justify-center rounded-full bg-gradient-to-br from-accent to-accent-pink text-sm font-bold uppercase text-on-accent shadow-sm">
            {me.username.slice(0, 1)}
          </span>
          <span className="min-w-0 flex-1">
            <span className="block truncate text-sm font-semibold text-fg">{me.username}</span>
            <span className="block truncate text-[11px] text-muted">
              {me.is_admin ? 'Администратор' : 'Настройки и стиль'}
            </span>
          </span>
          <Icon name="more" size={16} className="shrink-0 text-dim" />
        </Link>
      </div>
    </aside>
  );
}
