import assert from 'node:assert/strict';
import test from 'node:test';
import { execFileSync } from 'node:child_process';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, writeFileSync, readFileSync, symlinkSync, readlinkSync, readdirSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';
import { allowedSource, loadDotEnv, quote, resolveSshTarget, validateManifest } from '../../scripts/nomute-release.mjs';

test('release sources exclude credentials, build outputs and local state', () => {
  for (const path of ['.env', 'config.yaml', 'hub/.env.production', 'hub/.venv/lib/secret.py', 'web/node_modules/x.js',
    'hub/data/hub.sqlite3', 'backend-java/target/app.jar', 'hub/app/static/index.html', 'scripts/key.pem']) {
    assert.equal(allowedSource(path), false, path);
  }
  for (const path of ['hub/app/main.py', 'web/src/App.tsx', 'backend-java/pom.xml', 'deploy/remote.sh']) {
    assert.equal(allowedSource(path), true, path);
  }
});

test('passing receipt requires every server gate and exact image identities', () => {
  const manifest = { id: '20261130T120000Z-50c9429-abcd1234', platform: 'linux/amd64', result: 'passed',
    gates: Object.fromEntries(['pipeline', 'web', 'java', 'hub', 'publication-tools', 'runtime'].map(name => [name, 'passed'])),
    images: Array.from({ length: 4 }, () => ({ id: `sha256:${'a'.repeat(64)}` })) };
  assert.doesNotThrow(() => validateManifest(manifest));
  for (const field of ['result', 'platform', 'id']) {
    assert.throws(() => validateManifest({ ...manifest, [field]: 'invalid' }));
  }
  assert.throws(() => validateManifest({ ...manifest, gates: { ...manifest.gates, hub: 'failed' } }));
  assert.throws(() => validateManifest({ ...manifest, images: [] }));
});

test('SSH arguments remain literal shell data', () => {
  const value = "space ' $(printf hacked) `printf hacked` ; $HOME";
  assert.equal(execFileSync('bash', ['-c', `printf '%s' ${quote(value)}`], { encoding: 'utf8' }), value);
});

test('SSH target must come from environment or .env without a hardcoded host', () => {
  assert.throws(() => resolveSshTarget({}), /NOMUTE_SSH_TARGET/);
  assert.throws(() => resolveSshTarget({ NOMUTE_SSH_TARGET: '-oProxyCommand=bad' }), /Invalid SSH target/);
  assert.equal(resolveSshTarget({ NOMUTE_SSH_TARGET: 'deploy@server.example.com' }), 'deploy@server.example.com');

  const dir = mkdtempSync(join(tmpdir(), 'nomute-env-test-'));
  try {
    const envFile = join(dir, '.env');
    writeFileSync(envFile, '# comment\nNOMUTE_SSH_TARGET="ops@server.example.com"\nEXISTING=from-file\n');
    const env = { EXISTING: 'from-env' };
    loadDotEnv(envFile, env);
    assert.equal(env.NOMUTE_SSH_TARGET, 'ops@server.example.com');
    assert.equal(env.EXISTING, 'from-env');
  } finally { rmSync(dir, { recursive: true, force: true }); }
});

function remoteFixture() {
  const root = mkdtempSync(join(tmpdir(), 'nomute-release-test-'));
  const old = '20261129T120000Z-50c9429-abcd1234';
  const next = '20261130T120000Z-50c9429-abcd1234';
  for (const path of ['shared/state/hub', 'shared/music/library', 'backups', 'incoming', `releases/${old}`, 'payload', 'bin']) mkdirSync(join(root, path), { recursive: true });
  writeFileSync(join(root, 'shared/state/hub/database'), 'original data');
  writeFileSync(join(root, 'shared/music/library/song.mp3'), 'original audio');
  writeFileSync(join(root, 'shared/secrets.env'), 'TEST_SECRET=preserved\n');
  writeFileSync(join(root, 'shared/config.yaml'), '{}\n');
  writeFileSync(join(root, 'shared/server.env'), 'NOMUTE_WEB_BIND_PORT=19080\n');
  writeFileSync(join(root, `releases/${old}/manifest.json`), '{"web_build":"old-build"}');
  symlinkSync(`releases/${old}`, join(root, 'current'));
  const imageId = `sha256:${'a'.repeat(64)}`;
  for (const [name, content] of Object.entries({
    'manifest.json': JSON.stringify({ id: next, result: 'passed', platform: 'linux/amd64', images: [{ tag: 'fixture', id: imageId }] }),
    'images.tar.gz': 'fixture', 'release.env': '', 'compose.yml': '',
  })) writeFileSync(join(root, 'payload', name), content);
  const sums = ['manifest.json', 'images.tar.gz', 'release.env', 'compose.yml'].map(name => `${createHash('sha256').update(readFileSync(join(root, 'payload', name))).digest('hex')}  ${name}`).join('\n');
  writeFileSync(join(root, 'payload/SHA256SUMS'), sums + '\n');
  execFileSync('tar', ['-czf', join(root, `incoming/${next}.tar.gz`), '-C', join(root, 'payload'), '.']);
  const docker = `#!/bin/bash\nset -eu\nprintf '%s\\n' "$*" >> "$FIXTURE_ROOT/docker-calls"\nif [[ $* == 'image inspect '* ]]; then echo '${imageId}'; fi\nif [[ $* == *'up -d'* && $* == *'${next}'* ]]; then\n  echo 'new incompatible state' > "$FIXTURE_ROOT/shared/state/hub/database"\n  exit 1\nfi\n`;
  writeFileSync(join(root, 'bin/docker'), docker, { mode: 0o755 });
  writeFileSync(join(root, 'bin/curl'), '#!/bin/bash\ncase "$*" in\n */healthz) echo \'{"ok":true,"engine":"java","navidrome":true,"python_hub":true,"web_build":"old-build"}\';;\n */api/nd/artists) printf 401;;\n *) echo hm-build;;\nesac\n', { mode: 0o755 });
  const remote = fileURLToPath(new URL('../remote.sh', import.meta.url));
  return { root, old, next, run: () => spawnSync('bash', [remote, 'deploy', root, next], {
    env: { ...process.env, FIXTURE_ROOT: root, PATH: `${root}/bin:${process.env.PATH}` }, encoding: 'utf8' }) };
}

test('failed activation restores the previous database and restarts the previous release', () => {
  const fixture = remoteFixture();
  try {
    const result = fixture.run();
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /Restoring the pre-deployment state/);
    assert.equal(readFileSync(join(fixture.root, 'shared/state/hub/database'), 'utf8'), 'original data');
    assert.equal(readFileSync(join(fixture.root, 'shared/music/library/song.mp3'), 'utf8'), 'original audio');
    assert.equal(readlinkSync(join(fixture.root, 'current')), `releases/${fixture.old}`);
    assert.match(readFileSync(join(fixture.root, 'docker-calls'), 'utf8'), new RegExp(`${fixture.old}.*up -d`));
  } finally { rmSync(fixture.root, { recursive: true, force: true }); }
});

test('another deployment holding the lock prevents service changes', () => {
  const fixture = remoteFixture();
  try {
    const remote = fileURLToPath(new URL('../remote.sh', import.meta.url));
    const result = spawnSync('flock', [join(fixture.root, 'deploy.lock'), 'bash', remote, 'deploy', fixture.root, fixture.next], { encoding: 'utf8' });
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /Another deployment is active/);
    assert.equal(readFileSync(join(fixture.root, 'shared/state/hub/database'), 'utf8'), 'original data');
  } finally { rmSync(fixture.root, { recursive: true, force: true }); }
});

test('corrupted payload fails verification before stopping any running service', () => {
  const fixture = remoteFixture();
  try {
    writeFileSync(join(fixture.root, 'payload/images.tar.gz'), 'corrupted');
    execFileSync('tar', ['-czf', join(fixture.root, `incoming/${fixture.next}.tar.gz`), '-C', join(fixture.root, 'payload'), '.']);
    const result = fixture.run();
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /checksum did NOT match/);
    assert.equal(readFileSync(join(fixture.root, 'shared/state/hub/database'), 'utf8'), 'original data');
  } finally { rmSync(fixture.root, { recursive: true, force: true }); }
});

function rollbackFixture() {
  const fixture = remoteFixture();
  const { root, old, next } = fixture;
  mkdirSync(join(root, 'checkpoint/state/hub'), { recursive: true });
  mkdirSync(join(root, 'checkpoint/music/library'), { recursive: true });
  for (const [path, value] of Object.entries({
    'state/hub/database': 'checkpoint data', 'music/library/song.mp3': 'checkpoint audio',
    'config.yaml': 'checkpoint config', 'secrets.env': 'TEST_SECRET=checkpoint\n',
  })) writeFileSync(join(root, 'checkpoint', path), value);
  mkdirSync(join(root, 'backups/checkpoint'));
  mkdirSync(join(root, 'releases', next));
  writeFileSync(join(root, 'releases', next, 'manifest.json'), '{"web_build":"old-build"}');
  execFileSync('tar', ['-czf', join(root, 'backups/checkpoint/state.tar.gz'), '-C', join(root, 'checkpoint'), '.']);
  const curlPath = join(root, 'bin/curl');
  writeFileSync(curlPath, readFileSync(curlPath, 'utf8').replace('#!/bin/bash\n',
    '#!/bin/bash\nprintf "%s\\n" "$*" >> "$FIXTURE_ROOT/health-calls"\n'));
  const receipt = JSON.stringify({ release: next, checkpoint: 'checkpoint' });
  writeFileSync(join(root, 'previous.json'), receipt);
  writeFileSync(join(root, 'bin/docker'), '#!/bin/bash\nprintf "%s\\n" "$*" >> "$FIXTURE_ROOT/docker-calls"\n');
  writeFileSync(join(root, 'bin/grep'), '#!/bin/sh\nif [ "$1" = "-Fxq" ]; then exit 0; fi\nexec /usr/bin/grep "$@"\n', { mode: 0o755 });
  writeFileSync(join(root, 'bin/ufw'), '#!/bin/sh\nexit 0\n', { mode: 0o755 });
  writeFileSync(join(root, 'shared/server.env'), 'NOMUTE_WEB_BIND_PORT=19080\nPUBLIC_HUB_URL=https://web.example.com\nPUBLIC_MUSIC_URL=https://music.example.com\n');
  const remote = fileURLToPath(new URL('../remote.sh', import.meta.url));
  return { ...fixture, receipt, run: () => spawnSync('bash', [remote, 'rollback', root], {
    env: { ...process.env, FIXTURE_ROOT: root, PATH: `${root}/bin:${process.env.PATH}` }, encoding: 'utf8' }) };
}

function assertOriginal(fixture) {
  assert.equal(readFileSync(join(fixture.root, 'shared/state/hub/database'), 'utf8'), 'original data');
  assert.equal(readFileSync(join(fixture.root, 'shared/music/library/song.mp3'), 'utf8'), 'original audio');
  assert.equal(readFileSync(join(fixture.root, 'shared/config.yaml'), 'utf8'), '{}\n');
  assert.equal(readFileSync(join(fixture.root, 'shared/secrets.env'), 'utf8'), 'TEST_SECRET=preserved\n');
  assert.equal(readlinkSync(join(fixture.root, 'current')), `releases/${fixture.old}`);
  assert.equal(readFileSync(join(fixture.root, 'previous.json'), 'utf8'), fixture.receipt);
}

test('corrupt rollback checkpoint fails before stopping writers', () => {
  const fixture = rollbackFixture();
  try {
    writeFileSync(join(fixture.root, 'backups/checkpoint/state.tar.gz'), 'broken gzip');
    const result = fixture.run();
    assert.notEqual(result.status, 0);
    assertOriginal(fixture);
    assert.throws(() => readFileSync(join(fixture.root, 'docker-calls')));
  } finally { rmSync(fixture.root, { recursive: true, force: true }); }
});

for (const item of ['music', 'secrets.env']) test(`partial rollback at ${item} restores all data and restarts original release`, () => {
  const fixture = rollbackFixture();
  try {
    writeFileSync(join(fixture.root, 'bin/mv'), `#!/bin/bash\nif [[ $1 == */rollback-staging/${item} ]]; then exit 1; fi\nexec /usr/bin/mv "$@"\n`, { mode: 0o755 });
    const result = fixture.run();
    assert.notEqual(result.status, 0);
    assertOriginal(fixture);
    assert.match(readFileSync(join(fixture.root, 'docker-calls'), 'utf8'), new RegExp(`${fixture.old}.*up -d`));
    assert.doesNotMatch(result.stderr, /manual recovery|cannot stat/);
    assert.match(readFileSync(join(fixture.root, 'health-calls'), 'utf8'), /healthz/);
    for (const dir of readdirSync(join(fixture.root, 'backups'))) {
      assert.throws(() => readFileSync(join(fixture.root, 'backups', dir, 'rollback-staging', 'config.yaml')));
    }
  } finally { rmSync(fixture.root, { recursive: true, force: true }); }
});

test('successful rollback drains a large health response and switches data and receipt together', () => {
  const fixture = rollbackFixture();
  try {
    const curlPath = join(fixture.root, 'bin/curl');
    writeFileSync(join(fixture.root, 'web-response'), 'hm-build\n' + 'x'.repeat(256 * 1024));
    writeFileSync(curlPath, readFileSync(curlPath, 'utf8').replace('#!/bin/bash\n',
      '#!/bin/bash\ncase "$*" in */) printf "hm-build\\n"; sleep 0.05; cat "$FIXTURE_ROOT/web-response"; exit $?;; esac\n'));
    const result = fixture.run();
    assert.equal(result.status, 0, result.stderr);
    assert.equal(readlinkSync(join(fixture.root, 'current')), `releases/${fixture.next}`);
    assert.equal(readFileSync(join(fixture.root, 'shared/state/hub/database'), 'utf8'), 'checkpoint data');
    assert.equal(readFileSync(join(fixture.root, 'shared/music/library/song.mp3'), 'utf8'), 'checkpoint audio');
    assert.equal(readFileSync(join(fixture.root, 'shared/config.yaml'), 'utf8'), 'checkpoint config');
    assert.equal(readFileSync(join(fixture.root, 'shared/secrets.env'), 'utf8'), 'TEST_SECRET=checkpoint\n');
    const receipt = JSON.parse(readFileSync(join(fixture.root, 'previous.json')));
    assert.equal(receipt.release, fixture.old);
    execFileSync('tar', ['-tzf', join(fixture.root, 'backups', receipt.checkpoint, 'state.tar.gz')]);
  } finally { rmSync(fixture.root, { recursive: true, force: true }); }
});

test('incomplete checkpoint is rejected before stopping writers', () => {
  const fixture = rollbackFixture();
  try {
    rmSync(join(fixture.root, 'checkpoint/config.yaml'));
    execFileSync('tar', ['-czf', join(fixture.root, 'backups/checkpoint/state.tar.gz'),
      '-C', join(fixture.root, 'checkpoint'), '.']);
    assert.notEqual(fixture.run().status, 0);
    assertOriginal(fixture);
    assert.throws(() => readFileSync(join(fixture.root, 'docker-calls')));
  } finally { rmSync(fixture.root, { recursive: true, force: true }); }
});
