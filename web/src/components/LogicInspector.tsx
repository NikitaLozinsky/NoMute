import { useEffect, useMemo, useRef, useState } from 'react';
import {
  applyXRayWidth,
  clearXRayTraces,
  getXRayWidth,
  setXRayOpen,
  setXRayPaused,
  useXRayState,
  type XRayMethod,
  type XRayTrace,
} from '../lib/xray';

type Filter = 'all' | 'api' | 'sse' | 'cache' | 'err';

const METHOD_STYLE: Record<XRayMethod, string> = {
  GET: 'bg-info/15 text-info',
  POST: 'bg-[#50fa7b]/15 text-[#50fa7b]',
  PUT: 'bg-warn/15 text-warn',
  PATCH: 'bg-warn/15 text-warn',
  DELETE: 'bg-danger/20 text-danger',
  SSE: 'bg-accent/20 text-accent',
};

function fmtBytes(bytes: number | null): string | null {
  if (bytes === null || bytes < 0) return null;
  if (bytes < 1024) return `${bytes} B`;
  return `${(bytes / 1024).toFixed(1)} KB`;
}

export function LogicInspector() {
  const { traces, open, paused } = useXRayState();
  const [filter, setFilter] = useState<Filter>('all');
  const drawerRef = useRef<HTMLElement>(null);
  const dragRef = useRef<{ active: boolean; startX: number; startW: number }>({
    active: false,
    startX: 0,
    startW: 440,
  });

  useEffect(() => {
    document.body.classList.toggle('xray-open', open);
    if (open) applyXRayWidth(getXRayWidth());
    const onResize = () => {
      if (open) applyXRayWidth(getXRayWidth());
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && open) setXRayOpen(false);
    };
    window.addEventListener('resize', onResize);
    window.addEventListener('keydown', onKey);
    return () => {
      window.removeEventListener('resize', onResize);
      window.removeEventListener('keydown', onKey);
    };
  }, [open]);

  const filtered = useMemo(() => {
    return traces.filter((t) => {
      if (filter === 'api') return t.source === 'network';
      if (filter === 'sse') return t.source === 'sse';
      if (filter === 'cache') return t.source === 'cache';
      if (filter === 'err') return t.status === 0 || t.status >= 400 || !!t.error;
      return true;
    });
  }, [traces, filter]);

  const startResize = (e: React.PointerEvent<HTMLDivElement>) => {
    e.preventDefault();
    const w = drawerRef.current?.getBoundingClientRect().width ?? getXRayWidth();
    dragRef.current = { active: true, startX: e.clientX, startW: w };
    document.body.classList.add('xray-resizing');
    e.currentTarget.setPointerCapture(e.pointerId);
  };

  const moveResize = (e: React.PointerEvent<HTMLDivElement>) => {
    if (!dragRef.current.active) return;
    const delta = dragRef.current.startX - e.clientX;
    applyXRayWidth(dragRef.current.startW + delta);
  };

  const stopResize = (e: React.PointerEvent<HTMLDivElement>) => {
    if (!dragRef.current.active) return;
    dragRef.current.active = false;
    document.body.classList.remove('xray-resizing');
    try {
      e.currentTarget.releasePointerCapture(e.pointerId);
    } catch {
      /* ignore */
    }
  };

  return (
    <aside
      ref={drawerRef}
      id="xray-drawer"
      className="xray-drawer"
      aria-label="Рентген внутренней логики и трафика"
      aria-hidden={!open}
    >
      <div
        className="xray-resizer"
        title="Потяните для изменения ширины панели"
        onPointerDown={startResize}
        onPointerMove={moveResize}
        onPointerUp={stopResize}
        onPointerCancel={stopResize}
      />

      <div className="flex items-center justify-between gap-2 border-b border-line px-4 py-3.5">
        <div className="min-w-0">
          <div className="flex items-center gap-1.5 text-sm font-bold text-accent">
            <svg className="h-4 w-4 shrink-0" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
              <polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2" />
            </svg>
            <span className="truncate">Рентген логики и трафика</span>
          </div>
          <div className="truncate text-[11px] text-muted">
            Client → Java 21 Gateway → Controller / Sidecar → Storage
          </div>
        </div>
        <div className="flex shrink-0 items-center gap-1.5">
          <button
            type="button"
            onClick={() => setXRayPaused(!paused)}
            className={`rounded-md border px-2 py-1 text-[11px] font-semibold transition ${
              paused
                ? 'border-warn/50 bg-warn/15 text-warn'
                : 'border-line bg-raised text-fg hover:border-accent/60'
            }`}
            title={paused ? 'Возобновить захват трафика' : 'Приостановить захват'}
          >
            {paused ? 'Пауза' : 'Live'}
          </button>
          <button
            type="button"
            onClick={clearXRayTraces}
            className="rounded-md border border-line bg-raised px-2 py-1 text-[11px] font-semibold text-muted transition hover:border-accent/60 hover:text-fg"
            title="Очистить журнал"
          >
            Очистить
          </button>
          <button
            type="button"
            onClick={() => setXRayOpen(false)}
            className="rounded-md border border-line bg-raised px-2 py-1 text-xs font-semibold text-muted transition hover:border-danger/60 hover:text-danger"
            title="Закрыть панель (Alt+L / Esc)"
          >
            ✕
          </button>
        </div>
      </div>

      <div className="flex gap-1.5 overflow-x-auto border-b border-line/70 px-3.5 py-2 no-scrollbar">
        {(
          [
            ['all', 'Все'],
            ['api', 'API'],
            ['sse', 'SSE'],
            ['cache', 'Кэш'],
            ['err', 'Ошибки'],
          ] as const
        ).map(([id, label]) => (
          <button
            key={id}
            type="button"
            onClick={() => setFilter(id)}
            className={`shrink-0 rounded-full px-2.5 py-1 text-[11px] font-semibold transition ${
              filter === id
                ? 'bg-accent text-on-accent'
                : 'bg-raised text-muted hover:bg-hover hover:text-fg'
            }`}
          >
            {label}
          </button>
        ))}
      </div>

      <div className="flex-1 space-y-2.5 overflow-y-auto p-3.5">
        {filtered.length === 0 ? (
          <div className="px-4 py-10 text-center text-xs leading-relaxed text-muted">
            Выполните любое действие (поиск, запуск волны, переключение вкладки, загрузку), чтобы увидеть цепочку методов, время ответа и сетевой трафик.
          </div>
        ) : (
          filtered.map((t) => <TraceCard key={t.id} trace={t} />)
        )}
      </div>
    </aside>
  );
}

function TraceCard({ trace }: { trace: XRayTrace }) {
  const bytes = fmtBytes(trace.responseBytes);
  const bad = trace.status === 0 || trace.status >= 400 || !!trace.error;

  return (
    <div
      className={`anim-up rounded-xl border bg-bg/90 p-3 text-xs ${
        bad ? 'border-danger/50 border-l-3 border-l-danger' : 'border-line border-l-3 border-l-accent'
      }`}
    >
      <div className="mb-2 flex items-center gap-2 font-mono">
        <span className={`shrink-0 rounded px-1.5 py-0.5 text-[10px] font-bold ${METHOD_STYLE[trace.method]}`}>
          {trace.method}
        </span>
        <span className="min-w-0 flex-1 break-all font-semibold text-fg">{trace.url}</span>
        <span className="shrink-0 text-[10px] text-muted">{trace.time}</span>
      </div>

      <div className="mb-2 flex flex-wrap items-center gap-1.5 font-mono text-[10px]">
        <span className={`rounded px-1.5 py-0.5 font-semibold ${bad ? 'bg-danger/15 text-danger' : 'bg-raised text-fg'}`}>
          {trace.source === 'cache' ? 'CACHE HIT' : `HTTP ${trace.status || 'ERR'}`}
        </span>
        {trace.serverMs !== null && (
          <span className="rounded bg-accent/15 px-1.5 py-0.5 text-accent">
            server {trace.serverMs.toFixed(1)} ms
          </span>
        )}
        {trace.pipeline.handler.startsWith('Java ::') && (
          <span className="rounded bg-[#50fa7b]/15 px-1.5 py-0.5 font-semibold text-[#50fa7b]">
            Java 21
          </span>
        )}
        <span className="rounded bg-raised px-1.5 py-0.5 text-muted">
          rtt {trace.clientMs} ms
        </span>
        {bytes && <span className="rounded bg-raised px-1.5 py-0.5 text-muted">{bytes}</span>}
      </div>

      {trace.payload && (
        <div className="mb-2 break-all rounded-md border border-line/60 bg-surface px-2 py-1.5 font-mono text-[11px] text-[#ff79c6]">
          <span className="mr-1 text-[10px] uppercase text-muted">payload:</span>
          {trace.payload}
        </div>
      )}

      {trace.error && (
        <div className="mb-2 rounded-md border border-danger/40 bg-danger/10 px-2 py-1 text-[11px] text-danger">
          {trace.error}
        </div>
      )}

      <div className="space-y-1 rounded-md border border-line/60 bg-surface p-2">
        <StepRow tag="Client" value={trace.pipeline.clientCall} />
        <StepRow tag="Handler" value={trace.pipeline.handler} />
        <StepRow tag="Service" value={trace.pipeline.service} />
        <StepRow tag="Storage" value={trace.pipeline.storage} accent />
      </div>
    </div>
  );
}

function StepRow({ tag, value, accent }: { tag: string; value: string; accent?: boolean }) {
  return (
    <div className="flex items-start gap-2 text-[11px]">
      <span className="w-14 shrink-0 rounded bg-accent/15 px-1.5 py-0.5 text-center font-mono text-[9px] font-bold uppercase text-accent">
        {tag}
      </span>
      <code className={`min-w-0 flex-1 break-words font-mono text-[11px] ${accent ? 'text-info' : 'text-fg'}`}>
        {value}
      </code>
    </div>
  );
}
