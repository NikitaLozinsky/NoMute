import { api } from '../api/client';
import type { DownloadBatchOut, DownloadIn } from '../api/types';
import { downloadTrackToDevice } from './deviceDownload';
import { getActiveDownloadTarget } from './downloadTarget';
import { tracksWord } from './format';
import { attempt, toast } from './ui';

/**
 * Starts track/album downloads honoring the active target:
 * - Current NoMute server (`POST /api/downloads`)
 * - Remote NoMute server (`POST /api/server/remote-download`)
 * - Direct browser download onto user's device (`/api/listen/file`)
 */
export async function startDownload(body: DownloadIn): Promise<DownloadBatchOut | undefined> {
  const { target, remote } = getActiveDownloadTarget();

  if (target.kind === 'device') {
    const refs = [
      ...(body.track_refs ?? []),
      ...(body.items ?? []).map((x) => x.catalog_ref).filter((x): x is string => !!x),
    ];
    if (refs.length > 0) {
      refs.slice(0, 10).forEach((ref, idx) => {
        const meta = body.items?.[idx];
        const name = meta ? `${meta.artist} - ${meta.title}` : undefined;
        window.setTimeout(() => downloadTrackToDevice(ref, name), idx * 350);
      });
      toast(`Скачиваем на устройство: ${tracksWord(Math.min(refs.length, 10))}`, 'success');
      return { batch_id: 0, queued: Math.min(refs.length, 10), already_owned: 0, expanding: false };
    }
    toast('Для скачивания альбома целиком на устройство переключите цель на сервер или выберите конкретные треки', 'info');
    return undefined;
  }

  const r = await attempt(() =>
    target.kind === 'remote' && remote
      ? api.remoteDownload({ target_url: remote.url, username: remote.username, password: remote.password, body })
      : api.download(body),
  );
  if (!r) return undefined;
  const suffix = target.kind === 'remote' && remote ? ` (${remote.label})` : '';
  if (r.queued > 0) {
    const owned = r.already_owned ? `, уже есть: ${r.already_owned}` : '';
    toast(`В очереди${suffix}: ${tracksWord(r.queued)}${owned}`, 'success', target.kind === 'local' ? { label: 'Загрузки', to: '/downloads' } : undefined);
  } else if (r.expanding) {
    toast(`Добавлено в загрузки${suffix}`, 'success', target.kind === 'local' ? { label: 'Загрузки', to: '/downloads' } : undefined);
  } else if (r.already_owned > 0) {
    toast(`Уже есть в библиотеке${suffix}`, 'info');
  } else {
    toast('Нечего скачивать', 'info');
  }
  return r;
}
