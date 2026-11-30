#!/usr/bin/env bash
# One-time preparation of a standalone VPS instance. Run through nomute-release.mjs init.
set -euo pipefail
umask 077
ROOT=${1:?deployment directory}
SITE=${2:?HTTPS hostname}
PUBLIC_WEB_PORT=${NOMUTE_PUBLIC_WEB_PORT:-9445}
PUBLIC_MUSIC_PORT=${NOMUTE_PUBLIC_MUSIC_PORT:-9444}
WEB_BIND_PORT=${NOMUTE_WEB_BIND_PORT:-19080}
MUSIC_BIND_PORT=${NOMUTE_MUSIC_BIND_PORT:-19453}
[[ $ROOT =~ ^/[a-zA-Z0-9/_-]+$ && $ROOT != / ]] || exit 2
[[ $SITE =~ ^[a-zA-Z0-9][a-zA-Z0-9.-]+[a-zA-Z0-9]$ ]] || exit 2
for port in "$PUBLIC_WEB_PORT" "$PUBLIC_MUSIC_PORT" "$WEB_BIND_PORT" "$MUSIC_BIND_PORT"; do
  [[ $port =~ ^[0-9]+$ ]] && (( port >= 1 && port <= 65535 )) || exit 2
done
[[ $(id -u) == 0 ]] || { echo 'Root is required for VPS preparation' >&2; exit 1; }
mkdir -p "$ROOT/shared" "$ROOT/releases" "$ROOT/backups" "$ROOT/incoming"
exec 9>"$ROOT/deploy.lock"
flock -n 9 || { echo 'Another deployment is active' >&2; exit 1; }
if [[ -e $ROOT/shared/server.env ]]; then
  echo 'VPS already initialized. Existing configuration was preserved.'
  exit 0
fi
command -v caddy >/dev/null || { echo 'Install Caddy and configure HTTPS first' >&2; exit 1; }
if ! command -v docker >/dev/null || ! docker compose version >/dev/null 2>&1; then
  export DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l
  apt-get update -qq
  apt-get install -y -qq docker.io docker-compose-v2
fi
for tool in curl jq openssl rsync; do
  command -v "$tool" >/dev/null || { echo "Install $tool before initializing the VPS" >&2; exit 1; }
done
systemctl enable --now docker
mkdir -p "$ROOT/shared/state/"{hub,navidrome,java} "$ROOT/shared/music/"{library,.staging,.trash,.backups}
chmod 755 "$ROOT" "$ROOT/shared"
if [[ ! -e $ROOT/shared/config.yaml ]]; then printf '{}\n' > "$ROOT/shared/config.yaml"; fi
if [[ ! -e $ROOT/shared/secrets.env ]]; then
  {
    printf 'HUB_SECRET_KEY=%s\n' "$(openssl rand -base64 32 | tr '/+' '_-')"
    printf 'ND_PASSWORDENCRYPTIONKEY=%s\n' "$(openssl rand -hex 16)"
    printf 'NAVIDROME_ADMIN_USER=admin\nNAVIDROME_ADMIN_PASSWORD=%s\n' "$(openssl rand -hex 24)"
  } > "$ROOT/shared/secrets.env"
fi
cat > "$ROOT/shared/server.env.next" <<EOF
NOMUTE_ROOT=$ROOT
PUBLIC_HUB_URL=https://$SITE:$PUBLIC_WEB_PORT
PUBLIC_MUSIC_URL=https://$SITE:$PUBLIC_MUSIC_PORT
NOMUTE_PUBLIC_WEB_PORT=$PUBLIC_WEB_PORT
NOMUTE_PUBLIC_MUSIC_PORT=$PUBLIC_MUSIC_PORT
NOMUTE_WEB_BIND_PORT=$WEB_BIND_PORT
NOMUTE_MUSIC_BIND_PORT=$MUSIC_BIND_PORT
EOF
# Activation installs this fragment after the first admin is created and health checks pass.
cat > "$ROOT/shared/Caddyfile" <<EOF
$SITE:$PUBLIC_WEB_PORT {
    encode zstd gzip
    @localTools path /api/server/local-music* /api/server/remote-download
    respond @localTools 403
    @showcaseWrite {
        path /api/showcase*
        not method GET HEAD
    }
    respond @showcaseWrite 403
    reverse_proxy 127.0.0.1:$WEB_BIND_PORT {
        flush_interval -1
    }
}
$SITE:$PUBLIC_MUSIC_PORT {
    encode zstd gzip
    reverse_proxy 127.0.0.1:$MUSIC_BIND_PORT
}
EOF
chmod 600 "$ROOT/shared/"{secrets.env,server.env.next,config.yaml}
chmod 644 "$ROOT/shared/Caddyfile"
mv "$ROOT/shared/server.env.next" "$ROOT/shared/server.env"
echo "VPS prepared in $ROOT. Credentials remain in shared/secrets.env on the VPS."
