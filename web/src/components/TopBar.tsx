import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { STANDALONE } from '../lib/embedded';
import { useActiveDownloads } from '../lib/notify';
import { Link } from '../lib/router';
import { applyAuroraForTab, TAB_GRADIENTS, THEME_META, toggleTheme, useTheme } from '../lib/theme';
import { toggleXRay, useXRayState } from '../lib/xray';
import type { Tab } from './TabBar';

const HEADER_NAV: Array<{ id: Tab; to: string; label: string }> = [
  { id: 'home', to: '/home', label: 'Главная' },
  { id: 'search', to: '/search', label: 'Поиск' },
  { id: 'library', to: '/library', label: 'Библиотека' },
  { id: 'downloads', to: '/downloads', label: 'Загрузки' },
  { id: 'assistant', to: '/assistant', label: 'Ассистент' },
  { id: 'more', to: '/more', label: 'Ещё' },
];

export function AuroraBackdrop() {
  useEffect(() => {
    let raf = 0;
    const onMove = (e: PointerEvent) => {
      if (raf) return;
      raf = requestAnimationFrame(() => {
        raf = 0;
        const mx = e.clientX;
        const my = e.clientY;
        const root = document.documentElement.style;
        root.setProperty('--cx', `${mx}px`);
        root.setProperty('--cy', `${my}px`);

        const cards = document.querySelectorAll<HTMLElement>('.card, .nm-spotlight');
        cards.forEach((el) => {
          const r = el.getBoundingClientRect();
          if (mx >= r.left - 80 && mx <= r.right + 80 && my >= r.top - 80 && my <= r.bottom + 80) {
            el.style.setProperty('--mx', `${mx - r.left}px`);
            el.style.setProperty('--my', `${my - r.top}px`);
          }
        });
      });
    };
    window.addEventListener('pointermove', onMove, { passive: true });
    return () => {
      window.removeEventListener('pointermove', onMove);
      if (raf) cancelAnimationFrame(raf);
    };
  }, []);

  return (
    <>
      <div className="nm-aurora" aria-hidden="true">
        <div className="nm-aurora-blob blob-1" />
        <div className="nm-aurora-blob blob-2" />
      </div>
      <div className="nm-cursor-glow" aria-hidden="true" />
    </>
  );
}

function ThemeIcon({ mode }: { mode: 'dark' | 'oled' | 'light' }) {
  if (mode === 'oled') {
    return (
      <svg className="h-4 w-4 text-accent" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <circle cx="12" cy="12" r="10" />
        <path d="M12 2a10 10 0 0 1 0 20z" fill="currentColor" />
      </svg>
    );
  }
  if (mode === 'light') {
    return (
      <svg className="h-4 w-4 text-accent" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <circle cx="12" cy="12" r="5" />
        <line x1="12" y1="1" x2="12" y2="3" />
        <line x1="12" y1="21" x2="12" y2="23" />
        <line x1="4.22" y1="4.22" x2="5.64" y2="5.64" />
        <line x1="18.36" y1="18.36" x2="19.78" y2="19.78" />
        <line x1="1" y1="12" x2="3" y2="12" />
        <line x1="21" y1="12" x2="23" y2="12" />
        <line x1="4.22" y1="19.78" x2="5.64" y2="18.36" />
        <line x1="18.36" y1="5.64" x2="19.78" y2="4.22" />
      </svg>
    );
  }
  return (
    <svg className="h-4 w-4 text-accent" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z" />
    </svg>
  );
}

export function TopBar({
  wide,
  activeTab,
  routePath,
  last,
}: {
  wide?: boolean;
  activeTab: Tab | null;
  routePath: string;
  last: Partial<Record<Tab, string>>;
}) {
  const theme = useTheme();
  const activeDownloads = useActiveDownloads();
  const { traces, open, pulseSeq } = useXRayState();
  const [flashing, setFlashing] = useState(false);
  const headerRef = useRef<HTMLElement>(null);
  const navRef = useRef<HTMLElement>(null);
  const [glider, setGlider] = useState<{ left: number; width: number; ready: boolean }>({
    left: 0,
    width: 0,
    ready: false,
  });

  const resolvedTab: Tab = routePath.startsWith('/assistant') ? 'assistant' : activeTab ?? 'home';

  const applyHeaderPalette = useCallback((key: string) => {
    const header = headerRef.current;
    if (!header) return;
    const p = TAB_GRADIENTS[key] ?? TAB_GRADIENTS.home;
    header.style.setProperty('--hdr-c1', p.hdr1);
    header.style.setProperty('--hdr-c2', p.hdr2);
  }, []);

  useEffect(() => {
    applyHeaderPalette(resolvedTab);
  }, [resolvedTab, applyHeaderPalette]);

  const measureGlider = useCallback(() => {
    const nav = navRef.current;
    if (!nav) return;
    const activeEl = nav.querySelector<HTMLElement>('a[aria-current="page"]');
    if (!activeEl) {
      setGlider((g) => (g.ready ? { ...g, ready: false } : g));
      return;
    }
    const navRect = nav.getBoundingClientRect();
    const rect = activeEl.getBoundingClientRect();
    if (rect.width <= 0) return;
    setGlider({ left: rect.left - navRect.left, width: rect.width, ready: true });
  }, []);

  useLayoutEffect(() => {
    measureGlider();
  }, [resolvedTab, wide, measureGlider]);

  useEffect(() => {
    const nav = navRef.current;
    if (!nav) return;
    const ro = new ResizeObserver(measureGlider);
    ro.observe(nav);
    window.addEventListener('resize', measureGlider);
    return () => {
      ro.disconnect();
      window.removeEventListener('resize', measureGlider);
    };
  }, [measureGlider]);

  useEffect(() => {
    if (!pulseSeq) return;
    setFlashing(true);
    const t = window.setTimeout(() => setFlashing(false), 420);
    return () => window.clearTimeout(t);
  }, [pulseSeq]);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.altKey && !e.ctrlKey && !e.metaKey) {
        const k = e.key.toLowerCase();
        if (k === 't') {
          e.preventDefault();
          toggleTheme();
        } else if (k === 'l') {
          e.preventDefault();
          toggleXRay();
        }
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, []);

  if (!STANDALONE) return null;

  const meta = THEME_META[theme];

  const onHeaderMove = (e: React.PointerEvent<HTMLElement>) => {
    const header = headerRef.current;
    if (!header) return;
    const rect = header.getBoundingClientRect();
    const hx = Math.max(0, Math.min(e.clientX - rect.left, rect.width));
    const hy = Math.max(0, Math.min(e.clientY - rect.top, rect.height));
    header.style.setProperty('--hx', `${hx}px`);
    header.style.setProperty('--hy', `${hy}px`);
  };

  return (
    <header ref={headerRef} onPointerMove={onHeaderMove} className={`nm-topbar pt-safe ${flashing ? 'laser-flash' : ''}`}>
      <div className="nm-header-glow" aria-hidden="true" />
      <div className={`relative z-10 mx-auto px-4 ${wide ? 'max-w-6xl' : 'max-w-2xl'}`}>
        <div className="flex h-12 items-center justify-between gap-2">
          <Link to="/home" className="flex min-w-0 items-center gap-2.5">
            <span
              className={`nm-brand-glyph inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-lg font-mono text-sm font-extrabold ${flashing ? 'pulse-active' : ''}`}
              aria-hidden="true"
            >
              N
            </span>
            <span className="truncate text-[15px] font-bold tracking-tight text-fg">NoMute</span>
            <span className="hidden rounded-full border border-accent/35 bg-accent/12 px-2 py-0.5 font-mono text-[10px] font-semibold text-accent sm:inline-block">
              audio::hub
            </span>
          </Link>

          <div className="flex items-center gap-2">
            <button
              type="button"
              onClick={toggleXRay}
              aria-expanded={open}
              title="Открыть инспектор логики и трафика (Alt+L)"
              className={`inline-flex min-h-8 items-center gap-1.5 rounded-lg border px-2.5 text-xs font-semibold transition ${
                open
                  ? 'border-accent bg-accent/18 text-fg shadow-[0_0_14px_var(--brand-soft)]'
                  : 'border-line bg-surface/90 text-fg hover:border-accent/60 hover:shadow-[0_0_12px_var(--brand-soft)]'
              }`}
            >
              <span className="h-2 w-2 rounded-full bg-[#ff79c6] shadow-[0_0_8px_#ff79c6]" />
              <svg className="h-3.5 w-3.5 text-accent" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2" />
              </svg>
              <span>Логика</span>
              <span className="rounded-full bg-accent/15 px-1.5 py-0.2 font-mono text-[11px] text-accent">
                {traces.length}
              </span>
            </button>

            <button
              type="button"
              onClick={() => toggleTheme()}
              title={meta.nextHint}
              aria-label={meta.nextHint}
              className="inline-flex min-h-8 items-center gap-1.5 rounded-lg border border-line bg-surface/90 px-2.5 text-xs font-semibold text-fg transition hover:border-accent/60 hover:shadow-[0_0_12px_var(--brand-soft)]"
            >
              <ThemeIcon mode={theme} />
              <span className="hidden sm:inline">{meta.label}</span>
            </button>
          </div>
        </div>

        <nav ref={navRef} className="nm-nav -ml-1 hidden overflow-x-auto pb-1.5 sm:inline-flex" aria-label="Навигация в шапке">
          <span
            className="nm-nav-glider"
            aria-hidden="true"
            style={{
              width: `${glider.width}px`,
              transform: `translateX(${glider.left}px)`,
              opacity: glider.ready ? 1 : 0,
            }}
          />
          {HEADER_NAV.map((item) => {
            const on = resolvedTab === item.id;
            return (
              <Link
                key={item.id}
                to={on ? item.to : (last[item.id] ?? item.to)}
                aria-current={on ? 'page' : undefined}
                onPointerEnter={() => {
                  applyHeaderPalette(item.id);
                  applyAuroraForTab(item.id);
                }}
                onPointerLeave={() => {
                  applyHeaderPalette(resolvedTab);
                  applyAuroraForTab(resolvedTab);
                }}
              >
                <span>{item.label}</span>
                {item.id === 'downloads' && activeDownloads > 0 && (
                  <span className="ml-1.5 inline-block rounded-full bg-accent px-1.5 text-[10px] font-bold leading-4 text-on-accent">
                    {activeDownloads > 99 ? '99+' : activeDownloads}
                  </span>
                )}
              </Link>
            );
          })}
        </nav>
      </div>
    </header>
  );
}
