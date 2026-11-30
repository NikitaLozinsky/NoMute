import { spawnSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import assert from 'node:assert/strict';

const [bundle, root, expectedBuild] = process.argv.slice(2);
if (!bundle || !root || !expectedBuild) throw new Error('Usage: smoke.mjs BUNDLE TEMP_ROOT WEB_BUILD');
const envFile = join(root, 'server.env');
const project = `nomute-test-${randomBytes(6).toString('hex')}`;
const password = randomBytes(24).toString('hex');
for (const folder of ['state/hub', 'state/java', 'state/navidrome', 'music/library']) mkdirSync(join(root, 'shared', folder), { recursive: true });
mkdirSync(join(root, 'fixture'));
writeFileSync(join(root, 'shared/config.yaml'), '{}\n');
writeFileSync(join(root, 'shared/secrets.env'), `HUB_SECRET_KEY=${randomBytes(32).toString('base64url')}=\nND_PASSWORDENCRYPTIONKEY=${randomBytes(16).toString('hex')}\nNAVIDROME_ADMIN_USER=admin\nNAVIDROME_ADMIN_PASSWORD=${password}\n`, { mode: 0o600 });
writeFileSync(envFile, `NOMUTE_ROOT=${root}\nNOMUTE_WEB_BIND_PORT=0\nNOMUTE_MUSIC_BIND_PORT=0\nPUBLIC_HUB_URL=https://nomute.invalid\nPUBLIC_MUSIC_URL=https://music.nomute.invalid\n`);
const base = ['compose', '-p', project, '--env-file', envFile, '--env-file', join(bundle, 'release.env'), '-f', join(bundle, 'compose.yml')];
function compose(args, capture = false) {
  const result = spawnSync('docker', [...base, ...args], { stdio: capture ? ['ignore', 'pipe', 'inherit'] : 'inherit', encoding: 'utf8' });
  if (result.status !== 0) throw new Error(`Compose smoke step failed (${result.status})`);
  return result.stdout?.trim();
}
try {
  const images = Object.fromEntries(readFileSync(join(bundle, 'release.env'), 'utf8').trim().split('\n').map(line => line.split('=')));
  const fixture = spawnSync('docker', ['run', '--rm', '--network=none', '-v', `${root}/fixture:/fixture`, images.HUB_IMAGE,
    'ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', 'sine=frequency=440:duration=3', '-metadata', 'title=Release Check',
    '-metadata', 'artist=NoMute Test', '-metadata', 'album=Pipeline', '-y', '/fixture/release-check.mp3'], { stdio: 'inherit' });
  assert.equal(fixture.status, 0);
  compose(['up', '-d', '--pull', 'never', '--wait', '--wait-timeout', '180', 'navidrome', 'youtube-pot']);
  const music = `http://${compose(['port', 'navidrome', '4533'], true)}`;
  const admin = await fetch(`${music}/auth/createAdmin`, { method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: 'admin', password }), signal: AbortSignal.timeout(15000) });
  assert.equal(admin.status, 200);
  compose(['up', '-d', '--pull', 'never', '--wait', '--wait-timeout', '240']);
  const url = `http://${compose(['port', 'java', '8080'], true)}`;
  const health = await (await fetch(`${url}/healthz`)).json();
  assert.equal(health.engine, 'java');
  assert.equal(health.python_hub, true);
  assert.equal(health.navidrome, true);
  assert.equal(health.web_build, expectedBuild);
  assert.match(await (await fetch(url)).text(), /hm-build/);
  assert.equal((await fetch(`${url}/api/nd/artists`)).status, 401);
  const login = await fetch(`${url}/api/auth/login`, { method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: 'admin', password }) });
  assert.equal(login.status, 200);
  const cookie = login.headers.get('set-cookie')?.split(';')[0];
  assert.ok(cookie?.startsWith('hm_session='));
  const uploadForm = new FormData();
  uploadForm.append('files', new Blob([readFileSync(join(root, 'fixture/release-check.mp3'))], { type: 'audio/mpeg' }), 'release-check.mp3');
  const upload = await fetch(`${url}/api/uploads`, { method: 'POST', headers: { Cookie: cookie }, body: uploadForm });
  assert.equal(upload.status, 200, await upload.clone().text());
  const [uploaded] = await upload.json();
  const commitForm = new FormData();
  commitForm.append('payload', JSON.stringify({ album: { mode: 'new', title: 'Pipeline', album_artist: 'NoMute Test' },
    tracks: [{ upload_id: uploaded.id, title: 'Release Check', artist: 'NoMute Test' }] }));
  const commit = await fetch(`${url}/api/uploads/commit`, { method: 'POST', headers: { Cookie: cookie }, body: commitForm });
  assert.equal(commit.status, 200, await commit.clone().text());
  const imported = await commit.json();
  assert.equal(imported.imported, 1);
  let libraryAlbum;
  for (let attempt = 0; attempt < 60; attempt++) {
    libraryAlbum = await (await fetch(`${url}/api/library/albums/${imported.album_id}`, { headers: { Cookie: cookie } })).json();
    if (libraryAlbum.tracks?.[0]?.nd_song_id) break;
    await new Promise(resolve => setTimeout(resolve, 1000));
  }
  assert.ok(libraryAlbum.tracks?.[0]?.nd_song_id, 'Imported audio must be indexed by Navidrome');
  let artists;
  for (let attempt = 0; attempt < 30; attempt++) {
    artists = await fetch(`${url}/api/nd/artists`, { headers: { Cookie: cookie } });
    if (artists.status === 200) break;
    await new Promise(resolve => setTimeout(resolve, 1000));
  }
  const artistBody = await artists.text();
  assert.equal(artists.status, 200, artistBody);
  assert.ok(JSON.parse(artistBody).some(artist => artist.name === 'NoMute Test'));
  const albums = await (await fetch(`${url}/api/nd/albums`, { headers: { Cookie: cookie } })).json();
  assert.ok(albums.length > 0);
  const album = await (await fetch(`${url}/api/nd/albums/${albums[0].id}`, { headers: { Cookie: cookie } })).json();
  const stream = await fetch(`${url}/api/listen/stream?ref=${encodeURIComponent(album.tracks[0].ref)}`,
    { headers: { Cookie: cookie, Range: 'bytes=0-31' }, signal: AbortSignal.timeout(15000) });
  assert.equal(stream.status, 206, await stream.clone().text());
  assert.equal((await stream.arrayBuffer()).byteLength, 32);
  writeFileSync(join(bundle, 'reports/runtime.json'), JSON.stringify({ result: 'passed', web_build: expectedBuild,
    checks: ['container health', 'PWA identity', 'anonymous request denied', 'admin login', 'Navidrome library via Java and Hub', 'audio range playback'] }, null, 2));
  console.log('Release images passed the independent stack smoke test');
} finally {
  // This project has disposable databases and random host ports, distinct from development and production.
  compose(['down', '--volumes', '--remove-orphans']);
}
