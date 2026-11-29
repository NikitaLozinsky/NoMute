import { useSyncExternalStore } from 'react';

export interface SavedRemoteServer {
  id: string;
  label: string;
  url: string;
  username?: string;
  password?: string;
}

export type DownloadTarget =
  | { kind: 'local' }
  | { kind: 'device' }
  | { kind: 'remote'; serverId: string };

const TARGET_KEY = 'nomute.download.target';
const SERVERS_KEY = 'nomute.remote.servers';

let listeners: Array<() => void> = [];
const emit = () => listeners.forEach((fn) => fn());

function loadTarget(): DownloadTarget {
  try {
    const raw = localStorage.getItem(TARGET_KEY);
    if (raw) {
      const parsed = JSON.parse(raw) as DownloadTarget;
      if (parsed.kind === 'device' || parsed.kind === 'local' || (parsed.kind === 'remote' && parsed.serverId)) {
        return parsed;
      }
    }
  } catch {
    /* ignore */
  }
  return { kind: 'local' };
}

function loadServers(): SavedRemoteServer[] {
  try {
    const raw = localStorage.getItem(SERVERS_KEY);
    if (raw) {
      const list = JSON.parse(raw) as SavedRemoteServer[];
      if (Array.isArray(list)) return list;
    }
  } catch {
    /* ignore */
  }
  return [];
}

let state: { target: DownloadTarget; servers: SavedRemoteServer[] } = {
  target: loadTarget(),
  servers: loadServers(),
};

function persist(next: { target: DownloadTarget; servers: SavedRemoteServer[] }) {
  state = next;
  try {
    localStorage.setItem(TARGET_KEY, JSON.stringify(next.target));
    localStorage.setItem(SERVERS_KEY, JSON.stringify(next.servers));
  } catch {
    /* ignore */
  }
  emit();
}

export function setDownloadTarget(target: DownloadTarget): void {
  persist({ ...state, target });
}

export function addRemoteServer(server: Omit<SavedRemoteServer, 'id'> & { id?: string }): SavedRemoteServer {
  const url = server.url.trim().replace(/\/+$/, '');
  const existing = state.servers.find((s) => s.url === url);
  const saved: SavedRemoteServer = {
    id: existing?.id ?? server.id ?? `srv-${Date.now()}`,
    label: server.label.trim() || url,
    url,
    username: server.username?.trim() || undefined,
    password: server.password || undefined,
  };
  const servers = existing
    ? state.servers.map((s) => (s.id === saved.id ? saved : s))
    : [...state.servers, saved];
  persist({ target: { kind: 'remote', serverId: saved.id }, servers });
  return saved;
}

export function removeRemoteServer(id: string): void {
  const servers = state.servers.filter((s) => s.id !== id);
  const target = state.target.kind === 'remote' && state.target.serverId === id ? { kind: 'local' as const } : state.target;
  persist({ target, servers });
}

export function getActiveDownloadTarget(): {
  target: DownloadTarget;
  remote: SavedRemoteServer | null;
} {
  const t = state.target;
  const remote = t.kind === 'remote' ? state.servers.find((s) => s.id === t.serverId) ?? null : null;
  if (t.kind === 'remote' && !remote) return { target: { kind: 'local' }, remote: null };
  return { target: t, remote };
}

export function useDownloadTarget() {
  const snap = useSyncExternalStore(
    (cb) => {
      listeners.push(cb);
      return () => {
        listeners = listeners.filter((x) => x !== cb);
      };
    },
    () => state,
  );
  const t = snap.target;
  const remote = t.kind === 'remote' ? snap.servers.find((s) => s.id === t.serverId) ?? null : null;
  return {
    target: remote || t.kind !== 'remote' ? t : ({ kind: 'local' } as const),
    remote,
    servers: snap.servers,
  };
}
