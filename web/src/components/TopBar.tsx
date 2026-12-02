import { useEffect, useRef, useState } from 'react';
import { api } from '../api/client';
import { STANDALONE } from '../lib/embedded';
import { useAsync } from '../lib/hooks';
import { useActiveDownloads } from '../lib/notify';
import { Link, goBack, navigate } from '../lib/router';
import {
  cycleStylePreset,
  setStylePreset,
  STYLE_META,
  STYLE_PRESETS,
  TAB_GRADIENTS,
  THEME_META,
  toggleTheme,
  useStylePreset,
  useTheme,
} from '../lib/theme';
import { toast } from '../lib/ui';
import { toggleXRay, useXRayState } from '../lib/xray';
import { Icon } from './Icon';
import { ServerConnectCard } from './ServerConnectCard';
import { cx, Sheet } from './ui';
import type { Tab } from './TabBar';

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

export function TopBar({
  wide,
  activeTab,
  routePath,
}: {
  wide?: boolean;
  activeTab: Tab | null;
  routePath: string;
}) {
  const headerRef = useRef<HTMLElement>(null);
  const bellRef = useRef<HTMLDivElement>(null);
  const [serverOpen, setServerOpen] = useState(false);
  const [bellOpen, setBellOpen] = useState(false);
  const [quickQ, setQuickQ] = useState('');

  const stylePreset = useStylePreset();
  const theme = useTheme();
  const activeDownloads = useActiveDownloads();
  const { traces } = useXRayState();
  const statusProbe = useAsync((s) => api.serverConnect(s), []);
  const conn = statusProbe.data;
  const serverHealthy = !conn || (conn.navidrome_up && conn.python_sidecar_up);

  const resolvedKey = routePath.startsWith('/assistant') ? 'assistant' : activeTab ?? 'home';

  useEffect(() => {
    const header = headerRef.current;
    if (!header) return;
    const p = TAB_GRADIENTS[resolvedKey] ?? TAB_GRADIENTS.home;
    header.style.setProperty('--hdr-c1', p.hdr1);
    header.style.setProperty('--hdr-c2', p.hdr2);
  }, [resolvedKey]);

  useEffect(() => {
    setBellOpen(false);
  }, [routePath]);

  useEffect(() => {
    if (!bellOpen) return;
    const onPointerDown = (e: PointerEvent) => {
      if (bellRef.current && !bellRef.current.contains(e.target as Node)) {
        setBellOpen(false);
      }
    };
    const onEsc = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setBellOpen(false);
    };
    window.addEventListener('pointerdown', onPointerDown);
    window.addEventListener('keydown', onEsc);
    return () => {
      window.removeEventListener('pointerdown', onPointerDown);
      window.removeEventListener('keydown', onEsc);
    };
  }, [bellOpen]);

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
        } else if (k === 's') {
          e.preventDefault();
          const next = cycleStylePreset();
          toast(`Стиль: ${STYLE_META[next].name}`);
        }
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, []);

  if (!STANDALONE) return null;

  const onHeaderMove = (e: React.PointerEvent<HTMLElement>) => {
    const header = headerRef.current;
    if (!header) return;
    const rect = header.getBoundingClientRect();
    const hx = Math.max(0, Math.min(e.clientX - rect.left, rect.width));
    const hy = Math.max(0, Math.min(e.clientY - rect.top, rect.height));
    header.style.setProperty('--hx', `${hx}px`);
    header.style.setProperty('--hy', `${hy}px`);
  };

  const showQuickSearch = routePath !== '/search';

  return (
    <>
      <header ref={headerRef} onPointerMove={onHeaderMove} className="nm-topbar pt-safe px-4 md:pl-64 md:pr-4 lg:pl-68">
        <div className="nm-header-glow" aria-hidden="true" />
        <div
          className={cx(
            'nm-topbar-inner relative z-20 mx-auto flex h-11 items-center justify-between gap-3 px-4 md:h-12',
            wide ? 'max-w-7xl' : 'max-w-2xl md:max-w-6xl xl:max-w-7xl',
          )}
        >
          {/* Mobile left: Brand logo (desktop shows logo in DesktopSidebar) */}
          <Link to="/home" className="group inline-flex shrink-0 items-center gap-2.5 md:hidden">
            <span
              className="nm-brand-glyph inline-flex h-6 w-6 shrink-0 items-center justify-center rounded-md font-mono text-xs font-extrabold transition-transform group-hover:scale-105"
              aria-hidden="true"
            >
              N
            </span>
            <span className="text-[15px] font-bold tracking-tight text-fg/95 transition-colors group-hover:text-fg">
              NoMute
            </span>
          </Link>

          {/* Desktop left+center: Back button + Spotify-style Quick Search input */}
          <div className="hidden min-w-0 flex-1 items-center gap-2.5 md:flex">
            <button
              type="button"
              onClick={() => goBack('/home')}
              aria-label="Назад"
              title="Назад"
              className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-full border border-line/60 bg-bg/50 text-muted transition hover:border-accent/50 hover:text-fg"
            >
              <Icon name="back" size={16} />
            </button>
            {showQuickSearch && (
              <form
                className="relative min-w-0 flex-1 max-w-md"
                onSubmit={(e) => {
                  e.preventDefault();
                  const term = quickQ.trim();
                  navigate(term ? `/search?q=${encodeURIComponent(term)}` : '/search');
                }}
              >
                <Icon name="search" size={15} className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-dim" />
                <input
                  type="search"
                  value={quickQ}
                  onChange={(e) => setQuickQ(e.target.value)}
                  placeholder="Что хотите послушать?"
                  aria-label="Быстрый поиск"
                  className="h-8 w-full rounded-full border border-line/70 bg-bg/55 pl-9 pr-3 text-[13px] text-fg placeholder:text-dim focus:border-accent/65 focus:outline-none"
                />
              </form>
            )}
          </div>

          <div className="flex items-center gap-1">
            {/* Hidden Server / Host / Network menu */}
            <button
              type="button"
              onClick={() => {
                setBellOpen(false);
                setServerOpen(true);
              }}
              aria-label="Сервер и сетевые адреса"
              title="Сервер, хосты и ссылки для друзей"
              className="relative inline-flex h-8 w-8 items-center justify-center rounded-full text-muted transition hover:bg-fg/10 hover:text-fg"
            >
              <Icon name="server" size={17} />
              <span
                className={cx(
                  'absolute right-1.5 top-1.5 h-1.5 w-1.5 rounded-full ring-2 ring-surface',
                  serverHealthy ? 'bg-[#50fa7b]' : 'bg-warn',
                )}
              />
            </button>

            {/* Notifications & quick actions bell */}
            <div ref={bellRef} className="relative">
              <button
                type="button"
                onClick={() => setBellOpen((v) => !v)}
                aria-label="Уведомления и быстрые функции"
                aria-expanded={bellOpen}
                title="Уведомления и быстрые функции"
                className={cx(
                  'relative inline-flex h-8 w-8 items-center justify-center rounded-full transition hover:bg-fg/10 hover:text-fg',
                  bellOpen ? 'bg-accent/20 text-accent' : 'text-muted',
                )}
              >
                <Icon name="bell" size={17} />
                {activeDownloads > 0 && (
                  <span className="absolute right-1.5 top-1.5 h-1.5 w-1.5 rounded-full bg-accent ring-2 ring-surface" />
                )}
              </button>

              {bellOpen && (
                <div
                  className="anim-up absolute right-0 top-11 z-50 w-72 overflow-hidden rounded-2xl border border-line/80 bg-surface/95 p-3 shadow-2xl backdrop-blur-2xl sm:w-80"
                  role="dialog"
                  aria-label="Уведомления и быстрые функции"
                >
                  <div className="mb-2 flex items-center justify-between px-1">
                    <span className="text-xs font-bold uppercase tracking-wider text-muted">Центр NoMute</span>
                    <span className="rounded-full bg-accent/15 px-2 py-0.5 font-mono text-[10px] font-semibold text-accent">
                      Java 21
                    </span>
                  </div>

                  {/* Notifications slot */}
                  <button
                    type="button"
                    onClick={() => {
                      setBellOpen(false);
                      navigate('/library?tab=downloads');
                    }}
                    className="mb-2.5 flex w-full items-center gap-2.5 rounded-xl border border-line/60 bg-bg/60 p-2.5 text-left transition hover:border-accent/50 hover:bg-hover/70"
                  >
                    <span className="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-accent/15 text-accent">
                      <Icon name={activeDownloads > 0 ? 'download' : 'bell'} size={16} />
                    </span>
                    <span className="min-w-0 flex-1">
                      <span className="block text-xs font-semibold text-fg">
                        {activeDownloads > 0 ? `Идёт загрузка: ${activeDownloads}` : 'Уведомлений пока нет'}
                      </span>
                      <span className="block truncate text-[11px] text-muted">
                        {activeDownloads > 0 ? 'Открыть очередь в Библиотеке →' : 'Все загрузки и события в норме'}
                      </span>
                    </span>
                  </button>

                  {/* Quick tools moved off Home */}
                  <div className="mb-2.5 grid grid-cols-2 gap-1.5">
                    <QuickChip
                      icon="sparkle"
                      label="ИИ-подбор"
                      onClick={() => {
                        setBellOpen(false);
                        navigate('/assistant');
                      }}
                    />
                    <QuickChip
                      icon="transfer"
                      label="Импорт"
                      onClick={() => {
                        setBellOpen(false);
                        navigate('/import');
                      }}
                    />
                    <QuickChip
                      icon="upload"
                      label="Загрузить"
                      onClick={() => {
                        setBellOpen(false);
                        navigate('/upload');
                      }}
                    />
                    <QuickChip
                      icon="sparkle"
                      label={`Логика${traces.length ? ` (${traces.length})` : ''}`}
                      onClick={() => {
                        setBellOpen(false);
                        toggleXRay();
                      }}
                    />
                  </div>

                  {/* Quick style & theme row */}
                  <div className="border-t border-line/60 pt-2.5">
                    <div className="mb-1.5 flex items-center justify-between px-0.5 text-[11px] text-muted">
                      <span>Стиль: {STYLE_META[stylePreset].shortName}</span>
                      <button
                        type="button"
                        onClick={() => toggleTheme()}
                        className="font-semibold text-accent hover:underline"
                      >
                        Тема: {THEME_META[theme].label}
                      </button>
                    </div>
                    <div className="grid grid-cols-4 gap-1">
                      {STYLE_PRESETS.map((preset) => {
                        const on = preset.id === stylePreset;
                        return (
                          <button
                            key={preset.id}
                            type="button"
                            onClick={() => setStylePreset(preset.id)}
                            className={cx(
                              'rounded-lg px-1.5 py-1.5 text-[11px] font-medium transition',
                              on
                                ? 'bg-accent text-on-accent'
                                : 'bg-raised/80 text-muted hover:bg-hover hover:text-fg',
                            )}
                          >
                            {preset.shortName}
                          </button>
                        );
                      })}
                    </div>
                  </div>
                </div>
              )}
            </div>
          </div>
        </div>
      </header>

      <Sheet open={serverOpen} onClose={() => setServerOpen(false)} title="Сервер и сетевое окружение">
        <div className="-mx-4 -mt-1 pb-2">
          <ServerConnectCard />
        </div>
      </Sheet>
    </>
  );
}

function QuickChip({ icon, label, onClick }: { icon: 'sparkle' | 'transfer' | 'upload'; label: string; onClick: () => void }) {
  return (
    <button
      type="button"
      onClick={onClick}
      className="flex items-center gap-2 rounded-xl border border-line/60 bg-raised/70 px-2.5 py-2 text-left text-xs font-medium text-fg transition hover:border-accent/50 hover:bg-hover"
    >
      <Icon name={icon} size={14} className="shrink-0 text-accent" />
      <span className="truncate">{label}</span>
    </button>
  );
}
