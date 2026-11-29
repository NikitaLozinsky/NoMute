import { listenFileUrl } from '../api/client';

/** Triggers direct browser download onto the user's local device without queueing into server library. */
export function downloadTrackToDevice(ref: string, filename?: string): void {
  const a = document.createElement('a');
  a.href = listenFileUrl(ref, filename);
  if (filename) a.download = filename;
  a.style.display = 'none';
  document.body.appendChild(a);
  a.click();
  a.remove();
}
