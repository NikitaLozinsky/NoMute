#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAVA_DIR="$ROOT/backend-java"
JAR="$JAVA_DIR/target/nomute-server-0.2.0.jar"
RUN_DIR="$ROOT/.local/java-server"
PID_FILE="$RUN_DIR/server.pid"
LOG_FILE="$RUN_DIR/server.log"

mkdir -p "$RUN_DIR"

if [ -f "$ROOT/.env" ]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT/.env"
  set +a
fi

build_all() {
  echo "[NoMute] Сборка фронтенда (web -> hub/app/static)..."
  npm --prefix "$ROOT/web" run build
  echo "[NoMute] Сборка Java-сервера..."
  (cd "$JAVA_DIR" && ./mvnw -o package -DskipTests -q || ./mvnw package -DskipTests -q)
}

ensure_infra() {
  local nd_port="${ND_PORT:-4533}"
  local hub_port="${HUB_HOST_PORT:-18080}"
  echo "[NoMute] Проверка Docker-сервисов (Navidrome :${nd_port}, Hub sidecar :${hub_port})..."
  (cd "$ROOT" && HUB_HOST_PORT="$hub_port" docker compose up -d)
}

print_urls() {
  local port="${SERVER_PORT:-8080}"
  local nd_port="${ND_PORT:-4533}"
  local lan_ips
  lan_ips=$(ip -4 -o addr show scope global 2>/dev/null | awk '{print $4}' | cut -d/ -f1 | grep -vE '^(172\.(1[6-9]|2[0-9]|3[01])\.|10\.200\.)' || true)

  echo ""
  echo "=== NoMute Java 21 Server запущен ==="
  echo "  Локально (ПК):        http://127.0.0.1:${port}"
  echo "  Navidrome (ПК):       http://127.0.0.1:${nd_port}"
  for ip in $lan_ips; do
    echo "  Wi-Fi / LAN (сайт):   http://${ip}:${port}"
    echo "  Wi-Fi / LAN (музыка): http://${ip}:${nd_port}"
    echo "  Android APK:          http://${ip}:${port}/app/latest.apk"
  done
  if [ -n "${PUBLIC_HUB_URL:-}" ]; then
    echo "  Публичный сайт:       ${PUBLIC_HUB_URL}"
  fi
  if [ -n "${PUBLIC_MUSIC_URL:-}" ]; then
    echo "  Публичный Navidrome:  ${PUBLIC_MUSIC_URL}"
  fi
  echo "  Логи:                 $LOG_FILE"
  echo "====================================="
}

stop_server() {
  if command -v systemctl >/dev/null 2>&1 && systemctl --user is-active --quiet nomute-java 2>/dev/null; then
    systemctl --user stop nomute-java || true
    systemctl --user reset-failed nomute-java 2>/dev/null || true
    echo "[NoMute] Java-сервер (systemd unit nomute-java) остановлен."
  fi
  if [ -f "$PID_FILE" ]; then
    local pid
    pid=$(cat "$PID_FILE" || true)
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill "$pid"
      sleep 1
      kill -9 "$pid" 2>/dev/null || true
    fi
    rm -f "$PID_FILE"
  fi
}

start_server() {
  stop_server
  ensure_infra
  if [ ! -f "$JAR" ]; then
    build_all
  fi

  export NOMUTE_PYTHON_HUB_URL="${NOMUTE_PYTHON_HUB_URL:-http://127.0.0.1:${HUB_HOST_PORT:-18080}}"
  export NOMUTE_NAVIDROME_URL="${NOMUTE_NAVIDROME_URL:-http://127.0.0.1:${ND_PORT:-4533}}"
  export NOMUTE_STATIC_DIR="${NOMUTE_STATIC_DIR:-$ROOT/hub/app/static}"
  export NOMUTE_JAVA_DATA_DIR="${NOMUTE_JAVA_DATA_DIR:-$RUN_DIR}"
  export SERVER_PORT="${SERVER_PORT:-8080}"
  export HUB_SECRET_KEY="${HUB_SECRET_KEY:-}"
  export NOMUTE_INTERNAL_SECRET="${NOMUTE_INTERNAL_SECRET:-}"

  if command -v systemd-run >/dev/null 2>&1 && systemctl --user list-units >/dev/null 2>&1; then
    systemctl --user reset-failed nomute-java 2>/dev/null || true
    systemd-run --user --unit=nomute-java \
      --description="NoMute Java 21 Server" \
      --working-directory="$JAVA_DIR" \
      --setenv="NOMUTE_PYTHON_HUB_URL=$NOMUTE_PYTHON_HUB_URL" \
      --setenv="NOMUTE_NAVIDROME_URL=$NOMUTE_NAVIDROME_URL" \
      --setenv="NOMUTE_STATIC_DIR=$NOMUTE_STATIC_DIR" \
      --setenv="NOMUTE_JAVA_DATA_DIR=$NOMUTE_JAVA_DATA_DIR" \
      --setenv="SERVER_PORT=$SERVER_PORT" \
      --setenv="HUB_SECRET_KEY=$HUB_SECRET_KEY" \
      --setenv="NOMUTE_INTERNAL_SECRET=$NOMUTE_INTERNAL_SECRET" \
      --setenv="PUBLIC_HUB_URL=${PUBLIC_HUB_URL:-}" \
      --setenv="PUBLIC_MUSIC_URL=${PUBLIC_MUSIC_URL:-}" \
      --property="StandardOutput=append:$LOG_FILE" \
      --property="StandardError=append:$LOG_FILE" \
      "$(command -v java)" -jar "$JAR" >/dev/null
    systemctl --user show -p MainPID --value nomute-java >"$PID_FILE" 2>/dev/null || true
  else
    (cd "$JAVA_DIR" && nohup java -jar "$JAR" >"$LOG_FILE" 2>&1 & echo $! >"$PID_FILE")
  fi

  for _ in $(seq 1 30); do
    if curl -sf "http://127.0.0.1:${SERVER_PORT}/healthz" >/dev/null 2>&1; then
      print_urls
      return 0
    fi
    sleep 0.4
  done

  echo "[NoMute] Java-сервер не ответил вовремя, последние строки лога:"
  tail -n 30 "$LOG_FILE" || true
  return 1
}

case "${1:-start}" in
  start)   start_server ;;
  restart) build_all && start_server ;;
  stop)    stop_server ;;
  build)   build_all ;;
  urls)    print_urls ;;
  status)
    if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
      echo "Java server running (PID $(cat "$PID_FILE"))"
      curl -sS "http://127.0.0.1:${SERVER_PORT:-8080}/healthz"; echo ""
    else
      echo "Java server stopped"
      exit 1
    fi
    ;;
  *)
    echo "Usage: $0 {start|restart|stop|build|status|urls}"
    exit 2
    ;;
esac
