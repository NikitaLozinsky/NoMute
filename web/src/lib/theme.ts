import { useSyncExternalStore } from 'react';
import { EMBEDDED } from './embedded';

export type ThemeMode = 'dark' | 'oled' | 'light';

const STORAGE_KEY = 'nomute_theme';
const ORDER: ThemeMode[] = ['dark', 'oled', 'light'];

export const THEME_META: Record<ThemeMode, { label: string; nextHint: string }> = {
  dark: { label: 'Obsidian', nextHint: 'Включить OLED Pitch Black (Alt+T)' },
  oled: { label: 'OLED Black', nextHint: 'Включить светлую тему Alabaster (Alt+T)' },
  light: { label: 'Alabaster', nextHint: 'Включить тему Obsidian Violet (Alt+T)' },
};

export const TAB_GRADIENTS: Record<string, { x1: string; y1: string; x2: string; y2: string; c1: string; c2: string; hdr1: string; hdr2: string }> = {
  home:      { x1: '22%', y1: '14%', x2: '80%', y2: '72%', c1: 'rgba(189, 147, 249, 0.24)', c2: 'rgba(255, 121, 198, 0.14)', hdr1: 'rgba(189, 147, 249, 0.28)', hdr2: 'rgba(255, 121, 198, 0.14)' },
  search:    { x1: '72%', y1: '16%', x2: '24%', y2: '66%', c1: 'rgba(167, 139, 250, 0.24)', c2: 'rgba(139, 233, 253, 0.14)', hdr1: 'rgba(167, 139, 250, 0.28)', hdr2: 'rgba(139, 233, 253, 0.15)' },
  library:   { x1: '48%', y1: '12%', x2: '20%', y2: '74%', c1: 'rgba(192, 132, 252, 0.24)', c2: 'rgba(244, 114, 182, 0.15)', hdr1: 'rgba(192, 132, 252, 0.28)', hdr2: 'rgba(244, 114, 182, 0.16)' },
  downloads: { x1: '82%', y1: '22%', x2: '28%', y2: '68%', c1: 'rgba(139, 92, 246, 0.26)',  c2: 'rgba(129, 140, 248, 0.15)', hdr1: 'rgba(139, 92, 246, 0.30)', hdr2: 'rgba(139, 233, 253, 0.15)' },
  assistant: { x1: '36%', y1: '18%', x2: '76%', y2: '62%', c1: 'rgba(217, 70, 239, 0.24)',  c2: 'rgba(189, 147, 249, 0.16)', hdr1: 'rgba(217, 70, 239, 0.28)', hdr2: 'rgba(189, 147, 249, 0.16)' },
  more:      { x1: '16%', y1: '24%', x2: '78%', y2: '56%', c1: 'rgba(255, 121, 198, 0.22)', c2: 'rgba(189, 147, 249, 0.15)', hdr1: 'rgba(255, 121, 198, 0.26)', hdr2: 'rgba(189, 147, 249, 0.14)' },
  player:    { x1: '50%', y1: '20%', x2: '50%', y2: '78%', c1: 'rgba(189, 147, 249, 0.28)', c2: 'rgba(255, 121, 198, 0.18)', hdr1: 'rgba(189, 147, 249, 0.30)', hdr2: 'rgba(255, 121, 198, 0.16)' },
};

const listeners = new Set<() => void>();

function readInitialTheme(): ThemeMode {
  const attr = document.documentElement.getAttribute('data-theme');
  if (attr === 'dark' || attr === 'oled' || attr === 'light') return attr;
  try {
    const saved = localStorage.getItem(STORAGE_KEY);
    if (saved === 'dark' || saved === 'oled' || saved === 'light') return saved;
  } catch {
    /* ignore */
  }
  return 'dark';
}

let currentTheme: ThemeMode = readInitialTheme();

function applyThemeColorMeta(theme: ThemeMode) {
  const meta = document.querySelector('meta[name="theme-color"]');
  if (meta) {
    meta.setAttribute('content', theme === 'oled' ? '#000000' : theme === 'light' ? '#f8f7fc' : '#08070d');
  }
}

export function setTheme(theme: ThemeMode): ThemeMode {
  currentTheme = theme;
  if (!EMBEDDED) {
    document.documentElement.setAttribute('data-theme', theme);
    applyThemeColorMeta(theme);
    try {
      localStorage.setItem(STORAGE_KEY, theme);
    } catch {
      /* ignore */
    }
  }
  listeners.forEach((fn) => fn());
  return theme;
}

export function toggleTheme(): ThemeMode {
  const next = ORDER[(ORDER.indexOf(currentTheme) + 1) % ORDER.length];
  return setTheme(next);
}

export function useTheme(): ThemeMode {
  return useSyncExternalStore(
    (fn) => {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },
    () => currentTheme,
    () => 'dark',
  );
}

export function applyAuroraForTab(key: string) {
  const state = TAB_GRADIENTS[key] ?? TAB_GRADIENTS.home;
  const root = document.documentElement.style;
  root.setProperty('--aurora-x1', state.x1);
  root.setProperty('--aurora-y1', state.y1);
  root.setProperty('--aurora-x2', state.x2);
  root.setProperty('--aurora-y2', state.y2);
  root.setProperty('--aurora-c1', state.c1);
  root.setProperty('--aurora-c2', state.c2);
}

export function applyAuroraForRoute(routePath: string, tab: string | null) {
  const key = routePath === '/player' ? 'player' : routePath.startsWith('/assistant') ? 'assistant' : tab || 'home';
  applyAuroraForTab(key);
}
