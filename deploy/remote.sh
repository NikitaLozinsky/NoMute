#!/usr/bin/env bash
set -euo pipefail
umask 077
ACTION=${1:?action}
ROOT=${2:?deployment directory}
ID=${3:-}
[[ $ROOT =~ ^/[a-zA-Z0-9/_-]+$ && $ROOT != / ]] || exit 2
[[ -z $ID || $ID =~ ^[0-9]{8}T[0-9]{6}Z-[0-9a-f]{7,40}-[0-9a-f]{8}$ ]] || exit 2
exec 9>"$ROOT/deploy.lock"
flock -n 9 || { echo 'Another deployment is active' >&2; exit 1; }
[[ -f $ROOT/shared/server.env ]] || { echo 'Run init first' >&2; exit 1; }
set -a
# shellcheck disable=SC1091
source "$ROOT/shared/server.env"
set +a

compose() {
  local release=$1
  shift
  docker compose --project-name nomute-vps --env-file "$ROOT/shared/server.env" \
    --env-file "$ROOT/releases/$release/release.env" -f "$ROOT/releases/$release/compose.yml" "$@"
}

check_health() {
  local release=$1 health
  health=$(curl -fsS --max-time 15 "http://127.0.0.1:$NOMUTE_WEB_BIND_PORT/healthz")
  jq -e '.ok == true and .engine == "java" and .navidrome == true and .python_hub == true' <<< "$health" >/dev/null
  curl -fsS --max-time 10 "http://127.0.0.1:$NOMUTE_WEB_BIND_PORT/" | grep 'hm-build' >/dev/null
  [[ $(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "http://127.0.0.1:$NOMUTE_WEB_BIND_PORT/api/nd/artists") == 401 ]]
  local expected
  expected=$(jq -r '.web_build' "$ROOT/releases/$release/manifest.json")
  [[ $(jq -r '.web_build' <<< "$health") == "$expected" ]]
}

switch_link() {
  ln -sfn "releases/$1" "$ROOT/current.next"
  mv -Tf "$ROOT/current.next" "$ROOT/current"
}

case "$ACTION" in
  status)
    if [[ ! -L $ROOT/current ]]; then echo 'No active release'; exit 0; fi
    ID=$(basename "$(readlink "$ROOT/current")")
    echo "Active release: $ID"
    compose "$ID" ps
    check_health "$ID"
    printf 'PWA: %s\nNavidrome: %s\n' "$PUBLIC_HUB_URL" "$PUBLIC_MUSIC_URL"
    exit 0
    ;;
  deploy)
    [[ -n $ID && -f $ROOT/incoming/$ID.tar.gz ]] || exit 2
    [[ ! -e $ROOT/releases/$ID ]] || { echo 'Release already exists. Use a new build ID.' >&2; exit 1; }
    mkdir "$ROOT/releases/$ID"
    tar -xzf "$ROOT/incoming/$ID.tar.gz" -C "$ROOT/releases/$ID" --no-same-owner
    cd "$ROOT/releases/$ID"
    sha256sum --quiet -c SHA256SUMS
    jq -e --arg id "$ID" '.id == $id and .result == "passed" and .platform == "linux/amd64"' manifest.json >/dev/null
    docker load -i images.tar.gz >/dev/null
    while IFS=$'\t' read -r image expected; do
      [[ $(docker image inspect "$image" --format '{{.Id}}') == "$expected" ]] || { echo 'Image checksum mismatch' >&2; exit 1; }
    done < <(jq -r '.images[] | [.tag,.id] | @tsv' manifest.json)
    compose "$ID" config --quiet
    ;;
  rollback)
    [[ -f $ROOT/previous.json ]] || { echo 'No rollback checkpoint' >&2; exit 1; }
    ID=$(jq -r '.release' "$ROOT/previous.json")
    CHECKPOINT=$(jq -r '.checkpoint' "$ROOT/previous.json")
    [[ -d $ROOT/releases/$ID && -f $ROOT/backups/$CHECKPOINT/state.tar.gz ]] || exit 1
    ;;
  *) echo 'Usage: remote.sh {deploy|status|rollback} ROOT [ID]' >&2; exit 2 ;;
esac

OLD=''
[[ ! -L $ROOT/current ]] || OLD=$(basename "$(readlink "$ROOT/current")")
[[ $ID != "$OLD" ]] || { echo 'Release is already active'; exit 0; }
SNAPSHOT=$(date -u +%Y%m%dT%H%M%SZ)-$ID
mkdir "$ROOT/backups/$SNAPSHOT"
SIZE=$(du -sb "$ROOT/shared/state" "$ROOT/shared/music" | awk '{sum+=$1} END{print sum}')
AVAILABLE=$(df -PB1 "$ROOT" | awk 'NR==2{print $4}')
(( AVAILABLE > SIZE * 3 + 268435456 )) || { echo 'Insufficient disk space for backup and safe recovery' >&2; exit 1; }
RECOVER=0
if [[ -f $ROOT/previous.json ]]; then cp -a "$ROOT/previous.json" "$ROOT/backups/$SNAPSHOT/previous.json"; fi
STAGING="$ROOT/backups/$SNAPSHOT/rollback-staging"
recover() {
  local code=$?
  trap - EXIT
  if [[ $RECOVER == 1 ]]; then
    echo 'Activation failed. Restoring the pre-deployment state.' >&2
    compose "$ID" stop >/dev/null 2>&1 || true
    if [[ -f $ROOT/backups/$SNAPSHOT/state.tar.gz ]]; then
      for item in state music config.yaml secrets.env; do
        if [[ -e $ROOT/shared/$item ]]; then
          mv "$ROOT/shared/$item" "$ROOT/backups/$SNAPSHOT/failed-$item"
        fi
      done
      tar -xzf "$ROOT/backups/$SNAPSHOT/state.tar.gz" -C "$ROOT/shared"
    fi
    if [[ -f $ROOT/backups/$SNAPSHOT/previous.json ]]; then
      cp -a "$ROOT/backups/$SNAPSHOT/previous.json" "$ROOT/previous.json"
    else
      rm -f "$ROOT/previous.json"
    fi
    if [[ -n $OLD ]]; then
      switch_link "$OLD"
      compose "$OLD" up -d --pull never --wait --wait-timeout 180 && check_health "$OLD" \
        || echo 'Previous release needs manual recovery. Check the preserved checkpoint.' >&2
    fi
    if [[ -f $ROOT/backups/$SNAPSHOT/Caddyfile ]]; then
      cp -a "$ROOT/backups/$SNAPSHOT/Caddyfile" /etc/caddy/Caddyfile
      systemctl reload caddy || echo 'Caddy configuration recovery needs attention' >&2
    fi
  fi
  rm -rf "$STAGING"
  exit "$code"
}
trap recover EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP

if [[ $ACTION == rollback ]]; then
  # Uncompressed archive size reserves space even for a checkpoint larger than live data.
  CHECKPOINT_SIZE=$(gzip -dc "$ROOT/backups/$CHECKPOINT/state.tar.gz" | wc -c)
  (( AVAILABLE > SIZE * 3 + CHECKPOINT_SIZE + 268435456 )) || { echo 'Insufficient staging space' >&2; exit 1; }
  mkdir "$STAGING"
  tar -xzf "$ROOT/backups/$CHECKPOINT/state.tar.gz" -C "$STAGING" --no-same-owner
  [[ -d $STAGING/state && -d $STAGING/music && -f $STAGING/config.yaml && -f $STAGING/secrets.env ]]
fi
RECOVER=1
# Stop every writer before copying SQLite databases and their WAL files.
if [[ -n $OLD ]]; then compose "$OLD" stop; fi
tar --exclude='music/.backups' -czf "$ROOT/backups/$SNAPSHOT/state.tar.gz.partial" -C "$ROOT/shared" state music secrets.env config.yaml
mv "$ROOT/backups/$SNAPSHOT/state.tar.gz.partial" "$ROOT/backups/$SNAPSHOT/state.tar.gz"
if [[ $ACTION == rollback ]]; then
  for item in state music config.yaml secrets.env; do
    mv "$ROOT/shared/$item" "$ROOT/backups/$SNAPSHOT/before-$item"
    mv "$STAGING/$item" "$ROOT/shared/$item"
  done
fi
if [[ -z $OLD ]]; then
  compose "$ID" up -d --pull never --wait --wait-timeout 180 navidrome youtube-pot
  # Claim the first admin before exposing Navidrome to the Internet.
  ADMIN_JSON=$(awk -F= '/^NAVIDROME_ADMIN_PASSWORD=/{print $2}' "$ROOT/shared/secrets.env" | jq -Rs '{username:"admin",password:rtrimstr("\n")}')
  STATUS=$(printf '%s' "$ADMIN_JSON" | curl -s -o /dev/null -w '%{http_code}' --max-time 15 \
    -H 'Content-Type: application/json' --data-binary @- "http://127.0.0.1:$NOMUTE_MUSIC_BIND_PORT/auth/createAdmin")
  [[ $STATUS == 200 || $STATUS == 201 ]] || { echo "Admin bootstrap failed (HTTP $STATUS)" >&2; exit 1; }
  unset ADMIN_JSON
fi
compose "$ID" up -d --pull never --wait --wait-timeout 240
check_health "$ID"

if ! grep -Fxq "import $ROOT/shared/Caddyfile" /etc/caddy/Caddyfile; then
  cp -a /etc/caddy/Caddyfile "$ROOT/backups/$SNAPSHOT/Caddyfile"
  cp /etc/caddy/Caddyfile "$ROOT/shared/caddy-candidate"
  printf '\nimport %s/shared/Caddyfile\n' "$ROOT" >> "$ROOT/shared/caddy-candidate"
  caddy validate --config "$ROOT/shared/caddy-candidate" --adapter caddyfile >/dev/null
  cp "$ROOT/shared/caddy-candidate" /etc/caddy/Caddyfile
  if ! systemctl reload caddy; then
    cp -a "$ROOT/backups/$SNAPSHOT/Caddyfile" /etc/caddy/Caddyfile
    systemctl reload caddy
    exit 1
  fi
fi
if command -v ufw >/dev/null && ufw status | grep 'Status: active' >/dev/null; then
  ufw allow "${NOMUTE_PUBLIC_MUSIC_PORT:-9444}/tcp" comment 'NoMute standalone music' >/dev/null
  ufw allow "${NOMUTE_PUBLIC_WEB_PORT:-9445}/tcp" comment 'NoMute standalone web' >/dev/null
fi
curl -fsS --retry 6 --retry-delay 5 --retry-all-errors --max-time 20 "$PUBLIC_HUB_URL/healthz" \
  | jq -e '.ok and .navidrome and .python_hub' >/dev/null
curl -fsS --max-time 15 "$PUBLIC_MUSIC_URL/ping" >/dev/null
if [[ -n $OLD ]]; then
  jq -n --arg release "$OLD" --arg checkpoint "$SNAPSHOT" '{release:$release,checkpoint:$checkpoint}' > "$ROOT/previous.json.next"
  mv "$ROOT/previous.json.next" "$ROOT/previous.json"
fi
switch_link "$ID"
RECOVER=0
echo "Activated $ID"
printf 'PWA: %s\nNavidrome: %s\n' "$PUBLIC_HUB_URL" "$PUBLIC_MUSIC_URL"
