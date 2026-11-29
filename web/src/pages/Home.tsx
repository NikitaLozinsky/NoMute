import { useState } from 'react';
import { api } from '../api/client';
import { Icon } from '../components/Icon';
import { WaveCard } from '../components/Wave';
import { WaveHero } from '../components/WaveHero';
import { SectionTitle, Spinner, cx } from '../components/ui';
import { useDesktop } from '../lib/desktop';
import { useHubEvent } from '../lib/events';
import { useAsync } from '../lib/hooks';
import { Link } from '../lib/router';
import { useSession } from '../lib/session';
import { AlbumRow, ArtistRow } from './MediaLibrary';
import { MixCard } from './Mix';
import { InlineSearch } from './Search';

/**
 * Calm, minimal Home screen focused on «Моя волна», today's mix, inline search right on Home,
 * and personal listening shelves.
 */
export function HomePage() {
  const { me } = useSession();
  const res = useAsync((s) => api.ndHome(s), []);
  useHubEvent('library', () => res.reload(true));
  const [searchOpen, setSearchOpen] = useState(false);
  const d = res.data;
  const desktop = useDesktop();

  const hasLibraryMedia =
    !!d && (d.radio.length > 0 || d.recent.length > 0 || d.frequent.length > 0 || d.starred.length > 0 || d.newest.length > 0);

  return (
    <div className="pb-4">
      <header className="pt-safe px-4 pb-1 pt-5">
        <h1 className="text-2xl font-bold tracking-tight">{greeting()}, {me.username}</h1>
      </header>

      {desktop ? (
        <div className="mt-2 grid grid-cols-12 items-center gap-5 px-4">
          <div className="col-span-12 lg:col-span-7">
            <WaveHero />
          </div>
          <div className="col-span-12 space-y-3 lg:col-span-5">
            <div className="[&>*]:mx-0">
              <MixCard />
            </div>
            <div className="grid grid-cols-2 gap-2">
              <Link to="/liked" className="nm-tile nm-spotlight flex items-center gap-2.5 p-3 text-sm font-medium transition hover:border-accent/50">
                <Icon name="heart" size={18} className="shrink-0 text-accent" />
                <span className="truncate">Понравившиеся</span>
              </Link>
              <Link to="/playlists" className="nm-tile nm-spotlight flex items-center gap-2.5 p-3 text-sm font-medium transition hover:border-accent/50">
                <Icon name="playlist" size={18} className="shrink-0 text-accent" />
                <span className="truncate">Плейлисты</span>
              </Link>
              <Link to="/import" className="nm-tile nm-spotlight flex items-center gap-2.5 p-3 text-sm font-medium transition hover:border-accent/50">
                <Icon name="transfer" size={18} className="shrink-0 text-accent" />
                <span className="truncate">Импорт</span>
              </Link>
              <Link to="/assistant" className="nm-tile nm-spotlight flex items-center gap-2.5 p-3 text-sm font-medium transition hover:border-accent/50">
                <Icon name="sparkle" size={18} className="shrink-0 text-accent" />
                <span className="truncate">ИИ-подбор</span>
              </Link>
            </div>
          </div>
        </div>
      ) : (
        <div className="space-y-1">
          <MixCard />
          <WaveCard />
        </div>
      )}

      {/* Search button opens live inline search directly underneath on Home instead of teleporting */}
      <div className="mt-5 px-4">
        <div className="flex justify-center md:justify-start">
          <button
            type="button"
            onClick={() => setSearchOpen((v) => !v)}
            aria-expanded={searchOpen}
            className={cx(
              'nm-tile inline-flex items-center gap-2 rounded-full px-4 py-2 text-xs font-medium transition',
              searchOpen ? 'border-accent/60 bg-accent/15 text-fg' : 'text-muted hover:text-fg',
            )}
          >
            <Icon name="search" size={14} className="text-accent" />
            <span>
              {hasLibraryMedia
                ? 'Найти трек или исполнителя прямо здесь'
                : 'Медиатека пока пуста — найти треки или перенести плейлисты'}
            </span>
          </button>
        </div>

        {searchOpen && <InlineSearch onClose={() => setSearchOpen(false)} />}
      </div>

      {res.loading ? (
        <div className="flex justify-center py-8">
          <Spinner className="text-accent" />
        </div>
      ) : hasLibraryMedia && d ? (
        <div className="mt-4">
          {d.radio.length > 0 && (
            <section aria-label="Радиостанции">
              <SectionTitle right={<Link to="/artists" className="text-sm text-muted hover:text-fg">Все</Link>}>Радиостанции</SectionTitle>
              <ArtistRow artists={d.radio} rowKey="home:radio" radio />
            </section>
          )}
          <AlbumRow title="Недавно слушали" albums={d.recent} rowKey="home:recent" />
          <AlbumRow title="Часто слушаете" albums={d.frequent} rowKey="home:frequent" />
          <AlbumRow title="Понравившиеся альбомы" albums={d.starred} rowKey="home:starred" more="/liked" />
          <AlbumRow title="Новое в библиотеке" albums={d.newest} rowKey="home:newest" more="/lib/albums" />
        </div>
      ) : null}
    </div>
  );
}

function greeting(): string {
  const h = new Date().getHours();
  return h < 5 ? 'Доброй ночи' : h < 12 ? 'Доброе утро' : h < 18 ? 'Добрый день' : 'Добрый вечер';
}
