#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TUN_DIR="$ROOT/.local/tunnel"
KEY="$TUN_DIR/tunnel_key"
KNOWN_HOSTS="$TUN_DIR/known_hosts"
PID_FILE="$TUN_DIR/tunnel.pid"
LOG_FILE="$TUN_DIR/tunnel.log"
ENV_FILE="$ROOT/.env"

load_env() {
  if [ -f "$ENV_FILE" ]; then
    set -a
    # shellcheck disable=SC1090
    source "$ENV_FILE"
    set +a
  fi
}

load_env
VPS_ALIAS="${VPS_SSH_ALIAS:-}"
MUSIC_PORT="${MUSIC_PORT:-8444}"
HUB_PORT="${HUB_PORT:-8445}"

mkdir -p "$TUN_DIR"

ensure_keys() {
  if [ ! -f "$KEY" ]; then
    ssh-keygen -t ed25519 -N "" -C "nomute-tunnel" -f "$KEY" >/dev/null
    chmod 600 "$KEY"
    chmod 644 "${KEY}.pub"
    echo "[NoMute VPS] Создан SSH-ключ туннеля: $KEY"
  fi
}

resolve_vps_host() {
  local alias_name="${1:-$VPS_ALIAS}"
  ssh -G "$alias_name" 2>/dev/null | awk '/^hostname /{print $2; exit}'
}

update_env_var() {
  local name="$1" val="$2"
  [ -f "$ENV_FILE" ] || return 0
  if grep -qE "^${name}=" "$ENV_FILE"; then
    python3 -c "
import sys
p, k, v = sys.argv[1], sys.argv[2], sys.argv[3]
lines = open(p, encoding='utf-8').read().splitlines()
out = [f'{k}={v}' if l.startswith(k + '=') else l for l in lines]
open(p, 'w', encoding='utf-8').write('\n'.join(out) + '\n')
" "$ENV_FILE" "$name" "$val"
  else
    printf '%s=%s\n' "$name" "$val" >> "$ENV_FILE"
  fi
}

setup_vps() {
  local alias_name="${1:-$VPS_ALIAS}"
  local custom_host="${2:-}"
  if [ -z "$alias_name" ]; then
    echo "Не задан SSH-адрес VPS. Передайте его аргументом ($0 setup <ssh-alias>) или задайте VPS_SSH_ALIAS в .env." >&2
    return 1
  fi
  ensure_keys

  echo "[NoMute VPS] Получаем внешний IPv4 сервера '${alias_name}'..."
  local vps_ip ssh_port
  vps_ip=$(ssh -o BatchMode=yes -o ConnectTimeout=8 "$alias_name" "curl -sS --max-time 5 https://api.ipify.org 2>/dev/null || hostname -I | awk '{print \$1}'")
  if [ -z "$vps_ip" ]; then
    vps_ip=$(resolve_vps_host "$alias_name")
  fi
  ssh_port=$(ssh -G "$alias_name" 2>/dev/null | awk '/^port /{print $2; exit}')
  ssh_port="${ssh_port:-22}"

  local connect_host
  connect_host=$(resolve_vps_host "$alias_name")
  connect_host="${connect_host:-$vps_ip}"

  echo "[NoMute VPS] Обновляем known_hosts для ${connect_host}:${ssh_port}..."
  ssh-keyscan -p "$ssh_port" -H "$connect_host" 2>/dev/null > "$KNOWN_HOSTS" || true
  chmod 644 "$KNOWN_HOSTS"

  local site_host="${custom_host:-$(echo "$vps_ip" | tr '.' '-').sslip.io}"
  local pubkey
  pubkey=$(cat "${KEY}.pub")

  echo "[NoMute VPS] Настраиваем VPS ($vps_ip -> https://${site_host}:${HUB_PORT})..."
  ssh -o BatchMode=yes "$alias_name" "MUSIC_PORT=$MUSIC_PORT HUB_PORT=$HUB_PORT bash -s -- '$vps_ip' '$pubkey' '$site_host'" < "$ROOT/gateway/vps/setup-vps.sh"

  if [ -f "$ENV_FILE" ] && [ ! -f "${ENV_FILE}.pre-vps.bak" ]; then
    cp -a "$ENV_FILE" "${ENV_FILE}.pre-vps.bak"
  fi
  update_env_var "VPS_HOST" "$connect_host"
  update_env_var "VPS_PORT" "$ssh_port"
  update_env_var "VPS_SITE_HOST" "$site_host"
  update_env_var "PUBLIC_HUB_URL" "https://${site_host}:${HUB_PORT}"
  update_env_var "PUBLIC_MUSIC_URL" "https://${site_host}:${MUSIC_PORT}"

  start_tunnel
  echo "[NoMute VPS] Перезапускаем локальный стек с новыми публичными адресами..."
  "$ROOT/scripts/nomute-java.sh" start
  (cd "$ROOT" && docker compose up -d hub >/dev/null)
  print_urls
}

stop_tunnel() {
  if command -v systemctl >/dev/null 2>&1 && systemctl --user is-active --quiet nomute-tunnel 2>/dev/null; then
    systemctl --user stop nomute-tunnel || true
    systemctl --user reset-failed nomute-tunnel 2>/dev/null || true
    echo "[NoMute VPS] Туннель (nomute-tunnel.service) остановлен."
  fi
  if [ -f "$PID_FILE" ]; then
    local pid
    pid=$(cat "$PID_FILE" || true)
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill "$pid" || true
    fi
    rm -f "$PID_FILE"
  fi
}

start_tunnel() {
  load_env
  ensure_keys
  stop_tunnel

  local host="${VPS_HOST:-}"
  if [ -z "$host" ] && [ -n "$VPS_ALIAS" ]; then
    host=$(resolve_vps_host "$VPS_ALIAS")
  fi
  local port="${VPS_PORT:-22}"
  if [ -z "$host" ]; then
    echo "Не задан VPS_HOST или VPS_SSH_ALIAS. Задайте в .env или запустите: $0 setup <ssh-alias>" >&2
    return 1
  fi
  [ -f "$KNOWN_HOSTS" ] || ssh-keyscan -p "$port" -H "$host" 2>/dev/null > "$KNOWN_HOSTS"

  local ssh_bin
  ssh_bin=$(command -v ssh)

  if command -v systemd-run >/dev/null 2>&1 && systemctl --user list-units >/dev/null 2>&1; then
    systemctl --user reset-failed nomute-tunnel 2>/dev/null || true
    systemd-run --user --unit=nomute-tunnel \
      --description="NoMute Reverse SSH Tunnel to VPS" \
      --property="Restart=always" \
      --property="RestartSec=5" \
      --property="StandardOutput=append:$LOG_FILE" \
      --property="StandardError=append:$LOG_FILE" \
      "$ssh_bin" -N -T \
      -i "$KEY" -p "$port" \
      -o IdentitiesOnly=yes \
      -o BatchMode=yes \
      -o StrictHostKeyChecking=yes \
      -o UserKnownHostsFile="$KNOWN_HOSTS" \
      -o ConnectTimeout=15 \
      -o ServerAliveInterval=15 \
      -o ServerAliveCountMax=3 \
      -o TCPKeepAlive=yes \
      -o ExitOnForwardFailure=yes \
      -R "127.0.0.1:4533:127.0.0.1:4533" \
      -R "127.0.0.1:8080:127.0.0.1:8080" \
      "homemusic-tunnel@${host}" >/dev/null
    systemctl --user show -p MainPID --value nomute-tunnel > "$PID_FILE" 2>/dev/null || true
  else
    nohup "$ssh_bin" -N -T -i "$KEY" -p "$port" -o IdentitiesOnly=yes -o BatchMode=yes \
      -o StrictHostKeyChecking=yes -o UserKnownHostsFile="$KNOWN_HOSTS" \
      -o ServerAliveInterval=15 -o ServerAliveCountMax=3 -o ExitOnForwardFailure=yes \
      -R "127.0.0.1:4533:127.0.0.1:4533" -R "127.0.0.1:8080:127.0.0.1:8080" \
      "homemusic-tunnel@${host}" >"$LOG_FILE" 2>&1 &
    echo $! > "$PID_FILE"
  fi
  sleep 1.5
  status_tunnel
}

status_tunnel() {
  load_env
  if command -v systemctl >/dev/null 2>&1 && systemctl --user is-active --quiet nomute-tunnel 2>/dev/null; then
    echo "[NoMute VPS] Туннель активен (systemd unit nomute-tunnel, host=${VPS_HOST:-?})."
  elif [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
    echo "[NoMute VPS] Туннель активен (PID $(cat "$PID_FILE"))."
  else
    echo "[NoMute VPS] Туннель не запущен."
    return 1
  fi
}

print_urls() {
  load_env
  echo ""
  echo "=== Внешние адреса NoMute (через VPS) ==="
  echo "  Веб-приложение (HTTPS): ${PUBLIC_HUB_URL:-не настроен}"
  echo "  Navidrome / Android:    ${PUBLIC_MUSIC_URL:-не настроен}"
  echo "  Скачать APK:            ${PUBLIC_HUB_URL:-}/app/latest.apk"
  echo "  Логи туннеля:           $LOG_FILE"
  echo "========================================="
}

case "${1:-status}" in
  setup)  shift; setup_vps "$@" ;;
  start)  start_tunnel ;;
  stop)   stop_tunnel ;;
  restart) start_tunnel ;;
  status) status_tunnel && print_urls ;;
  urls)   print_urls ;;
  *)
    echo "Usage: $0 {setup [ssh-alias] [site-host]|start|stop|restart|status|urls}"
    exit 2
    ;;
esac
