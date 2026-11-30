#!/usr/bin/env node
import { spawnSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { closeSync, cpSync, existsSync, lstatSync, mkdirSync, openSync, readFileSync, readdirSync, readSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const requiredGates = ['pipeline', 'web', 'java', 'hub', 'publication-tools', 'runtime'];
const roots = ['backend-java/', 'web/', 'hub/', 'deploy/', 'scripts/', 'navidrome/'];

export function allowedSource(path) {
  return roots.some(prefix => path.startsWith(prefix))
    && !path.split('/').some(part => ['node_modules', 'target', 'static', '.venv', '__pycache__', 'data', '.pytest_cache'].includes(part))
    && !/(^|\/)(\.env[^/]*|config\.yaml|[^/]*\.(key|pem|p12|jks|bak|log))$/.test(path);
}

export function quote(value) {
  return `'${String(value).replaceAll("'", "'\\''")}'`;
}

function run(command, args, options = {}) {
  const result = spawnSync(command, args, { cwd: root, stdio: 'inherit', ...options });
  if (result.error) throw result.error;
  if (result.status !== 0) throw new Error(`${command} failed (${result.status})`);
  return result.stdout?.toString().trim();
}

function capture(command, args, options = {}) {
  return run(command, args, { stdio: ['ignore', 'pipe', 'inherit'], ...options });
}

function digest(file) {
  const hash = createHash('sha256');
  const handle = openSync(file, 'r');
  try {
    const buffer = Buffer.alloc(1024 * 1024);
    let size;
    while ((size = readSync(handle, buffer)) > 0) hash.update(buffer.subarray(0, size));
    return hash.digest('hex');
  } finally { closeSync(handle); }
}

export function validateManifest(manifest) {
  if (manifest.result !== 'passed' || manifest.platform !== 'linux/amd64'
      || !/^\d{8}T\d{6}Z-[a-f0-9]{7,40}-[a-f0-9]{8}$/.test(manifest.id)
      || requiredGates.some(gate => manifest.gates?.[gate] !== 'passed')
      || !Array.isArray(manifest.images) || manifest.images.length !== 4
      || manifest.images.some(image => !/^sha256:[a-f0-9]{64}$/.test(image.id))) {
    throw new Error('Release has no complete passing test receipt');
  }
}

function build() {
  const commit = capture('git', ['rev-parse', 'HEAD']);
  const stamp = new Date().toISOString().slice(0, 19).replaceAll(/[-:]/g, '') + 'Z';
  const id = `${stamp}-${commit.slice(0, 12)}-${randomBytes(4).toString('hex')}`;
  const work = join(root, '.local/releases', id);
  const source = join(work, 'source');
  const bundle = join(work, 'bundle');
  const reports = join(bundle, 'reports');
  mkdirSync(source, { recursive: true });
  mkdirSync(reports, { recursive: true });
  console.log(`Building isolated release ${id}`);

  const files = capture('git', ['ls-files', '--cached', '--others', '--exclude-standard', '-z'], { encoding: 'utf8' })
    .split('\0').filter(Boolean).filter(allowedSource).sort();
  const sourceHashes = [];
  for (const file of files) {
    const from = join(root, file);
    if (!existsSync(from)) continue;
    if (!lstatSync(from).isFile()) throw new Error(`Only regular source files are allowed: ${file}`);
    mkdirSync(dirname(join(source, file)), { recursive: true });
    cpSync(from, join(source, file));
    sourceHashes.push(`${digest(join(source, file))}  ${file}`);
  }
  writeFileSync(join(source, '.dockerignore'), readFileSync(join(root, '.dockerignore'), 'utf8').replace(/^hub\/app\/static\s*$/m, ''));
  sourceHashes.push(`${digest(join(source, '.dockerignore'))}  .dockerignore`);
  writeFileSync(join(bundle, 'SOURCE_SHA256SUMS'), sourceHashes.join('\n') + '\n');
  run('tar', ['-czf', join(bundle, 'source.tar.gz'), '-C', source, '.']);
  const gates = {};
  const gate = (name, command, args, options) => {
    console.log(`\nGate: ${name}`);
    run(command, args, options);
    gates[name] = 'passed';
  };
  gate('pipeline', 'node', ['--test', 'deploy/tests/release.test.mjs'], { cwd: source });
  run('bash', ['-n', join(source, 'deploy/remote.sh')]);
  run('bash', ['-n', join(source, 'deploy/bootstrap.sh')]);
  run('npm', ['ci', '--no-audit', '--no-fund'], { cwd: join(source, 'web') });
  gate('web', 'npm', ['run', 'build'], { cwd: join(source, 'web') });
  gate('java', './mvnw', ['--batch-mode', 'verify'], { cwd: join(source, 'backend-java') });
  cpSync(join(source, 'backend-java/target/surefire-reports'), join(reports, 'java'), { recursive: true });

  const hubTag = `nomute-hub:${id}`;
  const javaTag = `nomute-java:${id}`;
  run('docker', ['build', '--network=host', '--target', 'release', '-f', 'hub/Dockerfile', '-t', hubTag, '.'], { cwd: source });
  // Dev dependencies live only in this disposable test container, code and runtime image match the release.
  gate('hub', 'docker', ['run', '--rm', '--network=host', '-e', 'UV_PROJECT_ENVIRONMENT=/tmp/test-venv',
    '-v', `${reports}:/reports`, '-v', 'nomute-release-uv-cache:/root/.cache/uv', hubTag,
    'sh', '-ec', 'uv sync --frozen --all-groups && uv run --no-sync pytest -q -n 4 --junitxml=/reports/hub.xml']);
  gate('publication-tools', 'python3', ['-m', 'unittest', 'discover', '-s', join(source, 'scripts/tests'), '-p', 'test_check_public*.py']);

  const javaContext = join(work, 'java-image');
  mkdirSync(javaContext);
  const jars = readdirSync(join(source, 'backend-java/target')).filter(name => name.endsWith('.jar'));
  if (jars.length !== 1) throw new Error('Expected one packaged server JAR');
  cpSync(join(source, 'backend-java/target', jars[0]), join(javaContext, 'server.jar'));
  cpSync(join(source, 'hub/app/static'), join(javaContext, 'static'), { recursive: true });
  cpSync(join(source, 'deploy/Dockerfile'), join(javaContext, 'Dockerfile'));
  run('docker', ['build', '--network=host', '-t', javaTag, '.'], { cwd: javaContext });
  const upstream = ['deluan/navidrome:0.64.2', 'brainicism/bgutil-ytdlp-pot-provider:2.0.2'];
  const dependencies = [`nomute-navidrome:${id}`, `nomute-pot:${id}`];
  for (let index = 0; index < upstream.length; index++) {
    if (spawnSync('docker', ['image', 'inspect', upstream[index]], { stdio: 'ignore' }).status !== 0) {
      run('docker', ['pull', upstream[index]]);
    }
    run('docker', ['tag', upstream[index], dependencies[index]]);
  }
  for (const tag of [javaTag, hubTag, ...dependencies]) {
    if (capture('docker', ['image', 'inspect', tag, '--format', '{{.Os}}/{{.Architecture}}']) !== 'linux/amd64') {
      throw new Error('This VPS requires linux/amd64 images');
    }
  }
  const images = [javaTag, hubTag, ...dependencies].map(tag => ({ tag, id: capture('docker', ['image', 'inspect', tag, '--format', '{{.Id}}']) }));
  writeFileSync(join(bundle, 'release.env'), `JAVA_IMAGE=${javaTag}\nHUB_IMAGE=${hubTag}\nNAVIDROME_IMAGE=${dependencies[0]}\nPOT_IMAGE=${dependencies[1]}\n`);
  for (const file of ['compose.yml', 'remote.sh']) cpSync(join(source, 'deploy', file), join(bundle, file));
  cpSync(join(source, 'navidrome/navidrome.toml'), join(bundle, 'navidrome.toml'));
  const webBuild = readFileSync(join(javaContext, 'static/index.html'), 'utf8').match(/name="hm-build"\s+content="([^"]+)"/)?.[1];
  if (!webBuild) throw new Error('PWA has no build ID');
  gate('runtime', 'node', [join(source, 'deploy/smoke.mjs'), bundle, join(work, 'smoke'), webBuild]);
  const manifest = { id, commit, source_sha256: digest(join(bundle, 'SOURCE_SHA256SUMS')), platform: 'linux/amd64',
    web_build: webBuild,
    created_at: new Date().toISOString(), result: 'passed', gates, images,
    exclusions: ['Android APK and device tests', 'GPU embedder (not deployed)', 'external provider network tests'] };
  validateManifest(manifest);
  writeFileSync(join(bundle, 'manifest.json'), JSON.stringify(manifest, null, 2) + '\n');
  run('docker', ['save', '-o', join(work, 'images.tar'), ...images.map(image => image.tag)]);
  run('gzip', ['-1', join(work, 'images.tar')]);
  cpSync(join(work, 'images.tar.gz'), join(bundle, 'images.tar.gz'));
  const checksumFiles = [];
  function collect(folder, prefix = '') {
    for (const entry of readdirSync(folder, { withFileTypes: true })) {
      const relative = prefix + entry.name;
      if (entry.isDirectory()) collect(join(folder, entry.name), relative + '/');
      else checksumFiles.push(`${digest(join(bundle, relative))}  ${relative}`);
    }
  }
  collect(bundle);
  writeFileSync(join(bundle, 'SHA256SUMS'), checksumFiles.join('\n') + '\n');
  const archive = join(work, `${id}.tar.gz`);
  run('tar', ['-czf', archive, '-C', bundle, '.']);
  writeFileSync(archive + '.sha256', digest(archive) + '\n');
  console.log(`\nPassed release: ${archive}\nDeploy: node scripts/nomute-release.mjs deploy ${archive}`);
}

export function loadDotEnv(envPath = join(root, '.env'), targetEnv = process.env) {
  if (!existsSync(envPath)) return;
  for (const rawLine of readFileSync(envPath, 'utf8').split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith('#')) continue;
    const eq = line.indexOf('=');
    if (eq <= 0) continue;
    const key = line.slice(0, eq).trim();
    if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(key)) continue;
    if (targetEnv[key]) continue;
    let value = line.slice(eq + 1).trim();
    if ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith("'") && value.endsWith("'"))) {
      value = value.slice(1, -1);
    }
    targetEnv[key] = value;
  }
}

export function resolveSshTarget(env = process.env) {
  const host = env.NOMUTE_SSH_TARGET?.trim() || '';
  if (!host) throw new Error('Set NOMUTE_SSH_TARGET in environment or .env (e.g. user@server.example.com or an SSH alias)');
  if (!/^[\w@.:-]+$/.test(host) || host.startsWith('-')) throw new Error('Invalid SSH target');
  return host;
}

function portOverrides(env = process.env) {
  const keys = ['NOMUTE_PUBLIC_WEB_PORT', 'NOMUTE_PUBLIC_MUSIC_PORT', 'NOMUTE_WEB_BIND_PORT', 'NOMUTE_MUSIC_BIND_PORT'];
  const parts = [];
  for (const key of keys) {
    const raw = env[key]?.trim();
    if (!raw) continue;
    const num = Number(raw);
    if (!Number.isInteger(num) || num < 1 || num > 65535) throw new Error(`Invalid port in ${key}`);
    parts.push(`${key}=${num}`);
  }
  return parts.join(' ');
}

function ssh(host, command, input) {
  if (!/^[\w@.:-]+$/.test(host) || host.startsWith('-')) throw new Error('Invalid SSH target');
  run('ssh', ['-o', 'BatchMode=yes', '-o', 'StrictHostKeyChecking=yes', '-o', 'ConnectTimeout=15', host, command],
    input === undefined ? {} : { input, stdio: ['pipe', 'inherit', 'inherit'] });
}

function main() {
  loadDotEnv();
  const [action, value, ...options] = process.argv.slice(2);
  const remoteRoot = process.env.NOMUTE_DEPLOY_ROOT || '/srv/nomute';
  if (!/^\/[\w/-]+$/.test(remoteRoot) || remoteRoot === '/') throw new Error('Invalid deployment root');
  if (action === 'build') return build();
  if (action === 'init') {
    if (!value || options.length) throw new Error('Usage: init HTTPS_HOSTNAME');
    const host = resolveSshTarget();
    const envPrefix = portOverrides();
    const cmd = `${envPrefix ? envPrefix + ' ' : ''}bash -s -- ${quote(remoteRoot)} ${quote(value)}`;
    return ssh(host, cmd, readFileSync(join(root, 'deploy/bootstrap.sh')));
  }
  if (action === 'deploy') {
    if (!value || options.length) throw new Error('Usage: deploy RELEASE.tar.gz');
    const host = resolveSshTarget();
    const archive = resolve(value);
    const expected = readFileSync(archive + '.sha256', 'utf8').trim();
    if (digest(archive) !== expected) throw new Error('Release archive checksum mismatch');
    const raw = capture('tar', ['-xOf', archive, './manifest.json']);
    const manifest = JSON.parse(raw);
    validateManifest(manifest);
    const id = manifest.id;
    ssh(host, `test -f ${quote(remoteRoot + '/shared/server.env')} && test ! -e ${quote(remoteRoot + '/releases/' + id)}`);
    const target = `${remoteRoot}/incoming/${id}.tar.gz`;
    run('rsync', ['--partial', '--append-verify', '--timeout=90', '-e', 'ssh -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=15', archive, `${host}:${target}`]);
    ssh(host, `printf '%s  %s\n' ${quote(expected)} ${quote(target)} | sha256sum --quiet -c - && bash -s -- deploy ${quote(remoteRoot)} ${quote(id)}`,
      capture('tar', ['-xOf', archive, './remote.sh']));
    return;
  }
  if (action === 'status' || action === 'rollback') {
    const host = resolveSshTarget();
    return ssh(host, `bash ${quote(remoteRoot + '/current/remote.sh')} ${action} ${quote(remoteRoot)}`);
  }
  console.log('Usage: NOMUTE_SSH_TARGET=... node scripts/nomute-release.mjs build | init HTTPS_HOSTNAME | deploy RELEASE.tar.gz | status | rollback');
  if (action && action !== '--help') process.exitCode = 2;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try { main(); } catch (error) { console.error(error.message); process.exitCode = 1; }
}
