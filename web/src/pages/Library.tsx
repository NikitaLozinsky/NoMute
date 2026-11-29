import { useEffect, useState } from 'react';
import { api, libraryCoverUrl, withQuery } from '../api/client';
import type { LibAlbumOut, ReleaseType } from '../api/types';
import { Icon, type IconName } from '../components/Icon';
import { OsMusicCard } from '../components/OsMusicCard';
import { Button, Cover, Empty, ErrorState, Field, IconButton, SectionTitle, Segmented, Sheet, SkeletonRows } from '../components/ui';
import { STANDALONE } from '../lib/embedded';
import { useHubEvent } from '../lib/events';
import { recordTypeLabel, toIntOrNull, tracksWord } from '../lib/format';
import { useAsync, useDebounced } from '../lib/hooks';
import { useActiveDownloads } from '../lib/notify';
import { Link, navigate } from '../lib/router';
import { attempt } from '../lib/ui';
import { DownloadsContent } from './Downloads';

const PAGE = 50;
type LibraryTab = 'media' | 'downloads';

export function LibraryPage({
  initialQuery,
  initialTab = 'media',
}: {
  initialQuery: string;
  initialTab?: LibraryTab;
}) {
  const [section, setSection] = useState<LibraryTab>(initialTab);
  const [q, setQ] = useState(initialQuery);
  const dq = useDebounced(q.trim(), 350);
  const [extra, setExtra] = useState<LibAlbumOut[]>([]);
  const [more, setMore] = useState<{ busy: boolean; done: boolean }>({ busy: false, done: false });
  const [createOpen, setCreateOpen] = useState(false);
  const activeDownloads = useActiveDownloads();
  const res = useAsync((s) => api.libAlbums(dq, 0, PAGE, s), [dq]);
  // «Перенести музыку» lives here too: the app has no «Ещё»; the banner shows until the first import
  const imports = useAsync((s) => api.imports(s), []);
  const offerImport = imports.data?.length === 0 && !dq;

  useEffect(() => {
    setSection(initialTab);
  }, [initialTab]);

  useEffect(() => {
    setExtra([]);
    setMore({ busy: false, done: false });
    const target = withQuery('/library', {
      q: section === 'media' ? dq : undefined,
      tab: section === 'downloads' ? 'downloads' : undefined,
    });
    if (window.location.hash !== '#' + target) navigate(target, { replace: true });
  }, [dq, section]);

  useHubEvent('library', () => res.reload(true));

  const albums = [...(res.data ?? []), ...extra];
  const canMore = !more.done && (res.data?.length ?? 0) >= PAGE;

  const loadMore = async () => {
    setMore({ busy: true, done: false });
    const next = await attempt(() => api.libAlbums(dq, albums.length, PAGE));
    setExtra((x) => [...x, ...(next ?? [])]);
    setMore({ busy: false, done: !next || next.length < PAGE });
  };

  return (
    <div className="pb-4">
      <header className="pt-safe nm-subhdr px-4 pb-3">
        <div className="flex items-center justify-between pb-3 pt-4">
          <h1 className="text-2xl font-bold">Библиотека</h1>
          <div className="flex gap-1">
            <IconButton icon="transfer" label="Перенести музыку из другого сервиса" onClick={() => navigate('/import')} />
            <IconButton icon="upload" label="Загрузить файлы" onClick={() => navigate('/upload')} />
            <IconButton icon="plus" label="Создать свой альбом" onClick={() => setCreateOpen(true)} />
          </div>
        </div>

        <div className="mb-3">
          <Segmented<LibraryTab>
            label="Разделы библиотеки"
            value={section}
            onChange={setSection}
            options={[
              { value: 'media', label: 'Медиатека' },
              {
                value: 'downloads',
                label: activeDownloads > 0 ? `Загрузки (${activeDownloads})` : 'Загрузки',
              },
            ]}
          />
        </div>

        {section === 'media' && (
          <div className="relative">
            <Icon name="search" size={18} className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-dim" />
            <input className="input pl-10" type="search" placeholder="Поиск по альбомам" aria-label="Поиск по альбомам" value={q} onChange={(e) => setQ(e.target.value)} />
          </div>
        )}
      </header>

      {section === 'downloads' ? (
        <DownloadsContent />
      ) : (
        <>
          {STANDALONE && !dq && (
            <>
              <div className="grid grid-cols-2 gap-2.5 px-4 pt-1 md:grid-cols-4">
                <LibraryShortcut to="/liked" icon="heart" title="Понравившиеся" />
                <LibraryShortcut to="/playlists" icon="playlist" title="Плейлисты" />
                <LibraryShortcut to="/artists" icon="user" title="Исполнители" />
                <LibraryShortcut to="/lib/albums" icon="disc" title="Все альбомы" />
              </div>
              <SectionTitle>Мои файлы и папка ОС</SectionTitle>
              <OsMusicCard compact />
            </>
          )}
          {offerImport && (
            <Link to="/import" className="nm-tile nm-spotlight mx-4 mb-4 flex items-center gap-3 p-3">
              <Icon name="transfer" size={22} className="shrink-0 text-accent" />
              <span className="min-w-0 flex-1">
                <span className="block text-sm font-semibold">Перенести музыку из Яндекс и Spotify</span>
                <span className="block text-xs text-muted">♥, плейлисты, любимые альбомы и исполнители</span>
              </span>
              <Icon name="chevron" size={18} className="shrink-0 text-dim" />
            </Link>
          )}
          {res.loading ? (
            <SkeletonRows />
          ) : res.error ? (
            <ErrorState text={res.error} onRetry={() => res.reload()} />
          ) : albums.length === 0 ? (
            dq ? (
              <Empty icon="search" title="Ничего не найдено" />
            ) : (
              <Empty icon="library" title="Медиатека пуста" text="Скачайте музыку через поиск или загрузите свои файлы.">
                <div className="mt-2 flex gap-2">
                  <Button small variant="primary" icon="search" onClick={() => navigate('/search')}>
                    Поиск
                  </Button>
                  <Button small icon="upload" onClick={() => navigate('/upload')}>
                    Загрузить
                  </Button>
                </div>
              </Empty>
            )
          ) : (
            <>
              <div className="grid grid-cols-2 gap-x-4 gap-y-5 px-4 pt-1 min-[520px]:grid-cols-3 md:grid-cols-4 lg:grid-cols-5">
                {albums.map((a) => (
                  <Link key={a.id} to={`/library/album/${a.id}`} className="min-w-0">
                    <Cover src={a.has_cover ? libraryCoverUrl(a.id, 300) : null} alt={a.title} className="aspect-square w-full" icon="disc" />
                    <div className="mt-2 truncate text-sm font-medium">{a.title}</div>
                    <div className="truncate text-xs text-muted">{[a.album_artist, a.year].filter(Boolean).join(' · ')}</div>
                    <div className="truncate text-xs text-dim">{[recordTypeLabel(a.release_type), tracksWord(a.track_count)].filter(Boolean).join(' · ')}</div>
                  </Link>
                ))}
              </div>
              {canMore && (
                <div className="flex justify-center py-5">
                  <Button busy={more.busy} onClick={loadMore}>
                    Показать ещё
                  </Button>
                </div>
              )}
            </>
          )}
        </>
      )}

      <CreateAlbumSheet open={createOpen} onClose={() => setCreateOpen(false)} />
    </div>
  );
}

function LibraryShortcut({ to, icon, title }: { to: string; icon: IconName; title: string }) {
  return (
    <Link to={to} className="nm-spotlight nm-tile flex min-h-12 items-center gap-2.5 px-3 py-2 text-sm font-semibold">
      <Icon name={icon} size={18} className="shrink-0 text-accent" />
      <span className="truncate">{title}</span>
    </Link>
  );
}

function CreateAlbumSheet({ open, onClose }: { open: boolean; onClose: () => void }) {
  const [title, setTitle] = useState('');
  const [artist, setArtist] = useState('');
  const [year, setYear] = useState('');
  const [genre, setGenre] = useState('');
  const [type, setType] = useState<ReleaseType>('compilation');
  const [busy, setBusy] = useState(false);

  const create = async () => {
    setBusy(true);
    const a = await attempt(
      () => api.createAlbum({ title: title.trim(), album_artist: artist.trim() || 'Various Artists', year: toIntOrNull(year), genre: genre.trim() || null, release_type: type }),
      'Альбом создан',
    );
    setBusy(false);
    if (a) {
      onClose();
      navigate(`/library/album/${a.id}`);
    }
  };

  return (
    <Sheet
      open={open}
      onClose={onClose}
      title="Создать свой альбом"
      footer={
        <Button variant="primary" block busy={busy} disabled={!title.trim()} onClick={create}>
          Создать
        </Button>
      }
    >
      <p className="mb-4 text-sm text-muted">Пустой альбом или подборка: потом перенесите в него треки из других альбомов.</p>
      <div className="space-y-4">
        <Field label="Название">
          <input className="input" value={title} onChange={(e) => setTitle(e.target.value)} autoFocus />
        </Field>
        <Field label="Исполнитель альбома">
          <input className="input" value={artist} onChange={(e) => setArtist(e.target.value)} placeholder="Various Artists" />
        </Field>
        <div className="grid grid-cols-2 gap-3">
          <Field label="Год">
            <input className="input" inputMode="numeric" value={year} onChange={(e) => setYear(e.target.value.replace(/\D/g, '').slice(0, 4))} />
          </Field>
          <Field label="Жанр">
            <input className="input" value={genre} onChange={(e) => setGenre(e.target.value)} />
          </Field>
        </div>
        <Field label="Тип">
          <ReleaseTypeSelect value={type} onChange={setType} />
        </Field>
      </div>
    </Sheet>
  );
}

export function ReleaseTypeSelect({ value, onChange }: { value: ReleaseType; onChange: (v: ReleaseType) => void }) {
  return (
    <select className="input" value={value} onChange={(e) => onChange(e.target.value as ReleaseType)}>
      <option value="album">Альбом</option>
      <option value="single">Сингл</option>
      <option value="ep">EP</option>
      <option value="compilation">Сборник</option>
    </select>
  );
}
