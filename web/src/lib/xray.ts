import { useSyncExternalStore } from 'react';

export type XRayMethod = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE' | 'SSE';
export type XRaySource = 'network' | 'cache' | 'sse';

export interface XRayPipeline {
  clientCall: string;
  handler: string;
  service: string;
  storage: string;
}

export interface XRayTrace {
  id: number;
  time: string;
  method: XRayMethod;
  url: string;
  status: number;
  source: XRaySource;
  clientMs: number;
  serverMs: number | null;
  responseBytes: number | null;
  payload: string | null;
  error?: string;
  pipeline: XRayPipeline;
}

const MAX_TRACES = 80;
const OPEN_KEY = 'nomute_xray_open';
const WIDTH_KEY = 'nomute_xray_width';
const SENSITIVE_KEYS = /password|token|secret|code|api_key|key/i;

let seq = 1;
let traces: XRayTrace[] = [];
let paused = false;
let pulseSeq = 0;
let openState = (() => {
  try {
    return sessionStorage.getItem(OPEN_KEY) === 'true';
  } catch {
    return false;
  }
})();

const listeners = new Set<() => void>();
let snapshot = { traces, open: openState, paused, pulseSeq };

function notify() {
  snapshot = { traces, open: openState, paused, pulseSeq };
  listeners.forEach((fn) => fn());
}

export function getXRayWidth(): number {
  try {
    const n = parseInt(localStorage.getItem(WIDTH_KEY) ?? '', 10);
    if (Number.isFinite(n) && n >= 280) return n;
  } catch {
    /* ignore */
  }
  return 440;
}

export function applyXRayWidth(widthPx: number): number {
  const minW = 280;
  const maxW = Math.max(320, Math.round(window.innerWidth * 0.82));
  const clamped = Math.max(minW, Math.min(Math.round(widthPx), maxW));
  document.documentElement.style.setProperty('--xray-width', `${clamped}px`);
  try {
    localStorage.setItem(WIDTH_KEY, String(clamped));
  } catch {
    /* ignore */
  }
  return clamped;
}

export function setXRayOpen(next: boolean) {
  openState = next;
  document.body.classList.toggle('xray-open', next);
  try {
    sessionStorage.setItem(OPEN_KEY, String(next));
  } catch {
    /* ignore */
  }
  if (next) applyXRayWidth(getXRayWidth());
  notify();
}

export function toggleXRay() {
  setXRayOpen(!openState);
}

export function setXRayPaused(next: boolean) {
  paused = next;
  notify();
}

export function clearXRayTraces() {
  traces = [];
  notify();
}

export function sanitizePayload(raw: unknown): string | null {
  if (raw === undefined || raw === null) return null;
  if (raw instanceof FormData) {
    const parts: string[] = [];
    raw.forEach((v, k) => {
      parts.push(v instanceof File ? `${k}=File(${v.name}, ${v.size} B)` : `${k}=${SENSITIVE_KEYS.test(k) ? '***' : String(v)}`);
    });
    return parts.join(', ');
  }
  try {
    const json = JSON.stringify(raw, (k, v) => (k && SENSITIVE_KEYS.test(k) ? '***' : v));
    return json.length > 360 ? `${json.slice(0, 360)}…` : json;
  } catch {
    return String(raw);
  }
}

function describePipeline(method: XRayMethod, url: string, source: XRaySource, handlerHeader: string | null): XRayPipeline {
  const clean = url.split('?')[0];
  const fallbackHandler = (def: string) => handlerHeader || def;

  if (source === 'sse' || clean === '/api/events') {
    return {
      clientCall: 'hubEvents (EventSource)',
      handler: fallbackHandler('app.api.events.stream()'),
      service: 'app.events.bus (In-memory Pub/Sub)',
      storage: 'Live SSE Stream → React State',
    };
  }

  let clientCall = `api.request(${method})`;
  let handler = 'FastAPI Router';
  let service = 'Hub Service';
  let storage = 'SQLite (SQLAlchemy Async)';

  if (clean.startsWith('/api/auth/')) {
    clientCall = `api.auth (${clean.split('/').pop()})`;
    handler = fallbackHandler('app.api.auth.*');
    service = 'app.accounts + app.auth + app.mailer';
    storage = 'SQLite (users, sessions) + Navidrome :4533';
  } else if (clean.startsWith('/api/search') || clean.startsWith('/api/catalog/')) {
    clientCall = clean.startsWith('/api/search') ? 'api.search()' : 'api.catalog()';
    handler = fallbackHandler(clean.startsWith('/api/search') ? 'app.api.search.*' : 'app.api.catalog.*');
    service = 'app.catalog (Deezer / MusicBrainz / Hitmoz)';
    storage = source === 'cache' ? 'Browser Memory Cache (TTL 3m)' : 'SQLite CatalogCache + External API';
  } else if (clean.startsWith('/api/listen/')) {
    clientCall = 'listen.audio / api.listen()';
    handler = fallbackHandler('app.api.listen.*');
    service = 'app.listen + providers (Hitmoz / SoundCloud / yt-dlp)';
    storage = 'youtube-pot :4416 + Staging Cache + ffmpeg';
  } else if (clean.startsWith('/api/mixes/') || clean.startsWith('/api/taste/')) {
    clientCall = 'api.mixes()';
    handler = fallbackHandler('app.api.mixes.*');
    service = 'app.mixes.core + app.mixes.build + taste_math';
    storage = 'SQLite (mixes, play_events) + Embedder :8090 + Navidrome';
  } else if (clean.startsWith('/api/wave/')) {
    clientCall = 'wave.session / api.wave()';
    handler = fallbackHandler('app.api.wave.*');
    service = 'app.mixes.wave + embedder geometry';
    storage = 'SQLite + Embedder :8090 (MuQ-MuLan) + Navidrome';
  } else if (clean.startsWith('/api/smart/')) {
    clientCall = 'smartShuffle.next()';
    handler = fallbackHandler('app.api.smart_shuffle.*');
    service = 'app.mixes.smart';
    storage = 'SQLite + Embedder :8090 + Navidrome';
  } else if (clean.startsWith('/api/downloads')) {
    clientCall = 'api.downloads()';
    handler = fallbackHandler('app.api.downloads.*');
    service = 'app.jobs.downloads + WorkerPool';
    storage = 'SQLite (download_items, jobs) + Library Importer';
  } else if (clean.startsWith('/api/assistant')) {
    clientCall = 'api.assistant()';
    handler = fallbackHandler('app.api.assistant.*');
    service = 'app.ai.agent + app.ai.pipeline + app.ai.llm';
    storage = 'LLM Gateway + SQLite (chats, ai_usage) + Navidrome';
  } else if (clean.startsWith('/api/import')) {
    clientCall = 'api.imports()';
    handler = fallbackHandler('app.api.imports.*');
    service = 'app.imports.core + yandex / spotify';
    storage = 'SQLite (imports) + Matching Engine + Navidrome';
  } else if (clean.startsWith('/api/medialib') || clean.startsWith('/api/playlists') || clean.startsWith('/api/library') || clean.startsWith('/api/uploads')) {
    clientCall = 'api.library / medialib()';
    handler = fallbackHandler('app.api.medialib / library.*');
    service = 'app.library.navidrome + tagger + importer';
    storage = 'Navidrome :4533 (Subsonic API) + MusicFS';
  } else if (clean.startsWith('/api/plays')) {
    clientCall = 'plays.flush()';
    handler = fallbackHandler('app.api.plays.*');
    service = 'app.plays + app.favorites';
    storage = 'SQLite (play_events) + Navidrome Scrobble';
  } else if (clean.startsWith('/api/server/') || clean.startsWith('/api/showcase') || clean === '/healthz') {
    clientCall = clean.includes('showcase') ? 'api.showcase()' : 'api.serverConnect()';
    handler = fallbackHandler('Java :: SystemController');
    service = 'NoMute Java 21 Core (NetworkDiscovery / ShowcaseService)';
    storage = clean.includes('showcase') ? 'SQLite (nomute.db :: showcase_items)' : 'Host NetworkInterface + Sidecar Probes';
  } else if (clean.startsWith('/api/admin') || clean.startsWith('/api/insights') || clean.startsWith('/api/system')) {
    clientCall = 'api.admin / insights()';
    handler = fallbackHandler('app.api.admin / insights.*');
    service = 'app.insights.analytics + taste_view';
    storage = 'SQLite Analytics + System State';
  }

  if (source === 'cache') {
    storage = 'Browser Memory Cache (instant hit, 0 network)';
  }

  return { clientCall, handler, service, storage };
}

export function recordXRayTrace(input: {
  method: XRayMethod;
  url: string;
  status: number;
  source: XRaySource;
  clientMs: number;
  serverMs?: number | null;
  handlerHeader?: string | null;
  responseBytes?: number | null;
  payload?: unknown;
  error?: string;
}) {
  if (paused) return;
  const trace: XRayTrace = {
    id: seq++,
    time: new Date().toLocaleTimeString('ru-RU', { hour12: false }),
    method: input.method,
    url: input.url,
    status: input.status,
    source: input.source,
    clientMs: Math.round(input.clientMs * 10) / 10,
    serverMs: input.serverMs ?? null,
    responseBytes: input.responseBytes ?? null,
    payload: sanitizePayload(input.payload),
    error: input.error,
    pipeline: describePipeline(input.method, input.url, input.source, input.handlerHeader ?? null),
  };
  traces = [trace, ...traces].slice(0, MAX_TRACES);
  pulseSeq += 1;
  notify();
}

export function useXRayState() {
  return useSyncExternalStore(
    (fn) => {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },
    () => snapshot,
    () => snapshot,
  );
}
