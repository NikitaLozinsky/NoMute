import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { EMBEDDED } from '../lib/embedded';
import { useActiveDownloads } from '../lib/notify';
import { Link } from '../lib/router';
import { applyAuroraForTab, TAB_GRADIENTS, useStylePreset } from '../lib/theme';
import { Icon, type IconName } from './Icon';
import { cx } from './ui';

export type Tab = 'home' | 'search' | 'downloads' | 'library' | 'assistant' | 'more';

/** Bottom navigation: 4 balanced tabs (Downloads lives cleanly inside Library). */
const TABS: Array<{ id: Tab; to: string; label: string; icon: IconName }> = [
  { id: 'home', to: '/home', label: 'Главная', icon: 'home' },
  { id: 'search', to: '/search', label: 'Поиск', icon: 'search' },
  { id: 'library', to: '/library', label: 'Библиотека', icon: 'library' },
  { id: 'more', to: '/more', label: 'Ещё', icon: 'more' },
];

const shownTab = (t: Tab | null): Tab | null => (t && !TABS.some((x) => x.id === t) ? 'more' : t);

export function TabBar({ active: routeTab, last }: { active: Tab | null; last: Partial<Record<Tab, string>> }) {
  const activeDownloads = useActiveDownloads();
  const stylePreset = useStylePreset();
  const listRef = useRef<HTMLUListElement>(null);
  const navRef = useRef<HTMLElement>(null);
  const [glider, setGlider] = useState<{ left: number; width: number; ready: boolean }>({
    left: 0,
    width: 0,
    ready: false,
  });

  const active = shownTab(routeTab);
  const activeKey = active ?? 'home';

  const applyDockPalette = useCallback((key: string) => {
    const nav = navRef.current;
    if (!nav) return;
    const p = TAB_GRADIENTS[key] ?? TAB_GRADIENTS.home;
    nav.style.setProperty('--bh1', p.hdr1);
    nav.style.setProperty('--bh2', p.hdr2);
  }, []);

  useEffect(() => {
    applyDockPalette(activeKey);
  }, [activeKey, applyDockPalette]);

  const measureGlider = useCallback(() => {
    const list = listRef.current;
    if (!list) return;
    const activeEl = list.querySelector<HTMLElement>('a[aria-current="page"]');
    if (!activeEl) {
      setGlider((g) => (g.ready ? { ...g, ready: false } : g));
      return;
    }
    const listRect = list.getBoundingClientRect();
    const elRect = activeEl.getBoundingClientRect();
    if (elRect.width <= 0) return;
    setGlider({ left: elRect.left - listRect.left + 4, width: Math.max(24, elRect.width - 8), ready: true });
  }, []);

  useLayoutEffect(() => {
    measureGlider();
    const timer = window.setTimeout(measureGlider, 260);
    return () => window.clearTimeout(timer);
  }, [active, stylePreset, measureGlider]);

  useEffect(() => {
    const list = listRef.current;
    if (!list) return;
    const ro = new ResizeObserver(measureGlider);
    ro.observe(list);
    window.addEventListener('resize', measureGlider);
    return () => {
      ro.disconnect();
      window.removeEventListener('resize', measureGlider);
    };
  }, [measureGlider]);

  if (EMBEDDED) return null;

  const onNavMove = (e: React.PointerEvent<HTMLElement>) => {
    const nav = navRef.current;
    if (!nav) return;
    const r = nav.getBoundingClientRect();
    nav.style.setProperty('--bx', `${Math.max(0, Math.min(e.clientX - r.left, r.width))}px`);
    nav.style.setProperty('--by', `${Math.max(0, Math.min(e.clientY - r.top, r.height))}px`);
  };

  return (
    <div className="nm-dock-wrap pb-safe md:hidden">
      <div className="nm-dock-backdrop" aria-hidden="true" />

      {/* Tapered luminous horizon beam: thick & bright above the navigation buttons, fading into air toward the edges */}
      <div className="nm-dock-beam" aria-hidden="true">
        <svg viewBox="0 0 1200 20" preserveAspectRatio="none" className="h-full w-full overflow-visible">
          <defs>
            <linearGradient id="nm-beam-grad" x1="0%" y1="0%" x2="100%" y2="0%">
              <stop offset="0%" stopColor="#bd93f9" stopOpacity="0" />
              <stop offset="18%" stopColor="#8b5cf6" stopOpacity="0.14" />
              <stop offset="32%" stopColor="#bd93f9" stopOpacity="0.88" />
              <stop offset="50%" stopColor="#ff79c6" stopOpacity="1" />
              <stop offset="68%" stopColor="#bd93f9" stopOpacity="0.88" />
              <stop offset="82%" stopColor="#8b5cf6" stopOpacity="0.14" />
              <stop offset="100%" stopColor="#bd93f9" stopOpacity="0" />
            </linearGradient>
            <filter id="nm-beam-glow" x="-10%" y="-250%" width="120%" height="600%">
              <feGaussianBlur stdDeviation="3.2" result="blur" />
              <feMerge>
                <feMergeNode in="blur" />
                <feMergeNode in="SourceGraphic" />
              </feMerge>
            </filter>
          </defs>
          {/* Tapered lens ribbon: ~3.6px thick over the button bar in the middle, tapering cleanly to 0px outward */}
          <path
            d="M 60,10 C 240,10 340,8.2 600,8.2 C 860,8.2 960,10 1140,10 C 960,10 860,11.8 600,11.8 C 340,11.8 240,10 60,10 Z"
            fill="url(#nm-beam-grad)"
            filter="url(#nm-beam-glow)"
          />
        </svg>
      </div>

      <nav ref={navRef} onPointerMove={onNavMove} className="nm-dock-nav" aria-label="Разделы">
        <ul ref={listRef} className="relative mx-auto flex max-w-2xl px-1">
          <span
            className="nm-dock-glider"
            aria-hidden="true"
            style={{
              width: `${glider.width}px`,
              transform: `translateX(${glider.left}px)`,
              opacity: glider.ready ? 1 : 0,
            }}
          />
          {TABS.map((t) => {
            const on = active === t.id;
            return (
              <li key={t.id} className="flex-1">
                <Link
                  to={on ? t.to : (last[t.id] ?? t.to)}
                  aria-current={on ? 'page' : undefined}
                  onPointerEnter={() => {
                    applyDockPalette(t.id);
                    applyAuroraForTab(t.id);
                  }}
                  onPointerLeave={() => {
                    applyDockPalette(activeKey);
                    applyAuroraForTab(activeKey);
                  }}
                  className={cx(
                    'nm-dock-item flex h-[66px] flex-col items-center justify-center gap-1 rounded-2xl text-[11px] transition-colors',
                    on ? 'text-fg' : 'text-dim hover:text-fg/90',
                  )}
                >
                  <span className={cx('relative transition-transform duration-200', on && 'scale-105 text-accent')}>
                    <Icon name={t.icon} size={23} stroke={on ? 2.4 : 1.9} />
                    {t.id === 'library' && activeDownloads > 0 && (
                      <span className="absolute -right-2.5 -top-1.5 min-w-4 rounded-full bg-accent px-1 text-center text-[10px] font-bold leading-4 text-on-accent">
                        {activeDownloads > 99 ? '99+' : activeDownloads}
                      </span>
                    )}
                  </span>
                  <span className={on ? 'font-semibold text-fg' : ''}>{t.label}</span>
                </Link>
              </li>
            );
          })}
        </ul>
      </nav>
    </div>
  );
}
