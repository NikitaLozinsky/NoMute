# Руководство по запуску и эксплуатации NoMute (Runbook)

Это пошаговое руководство по воспроизводимому локальному запуску, проверке работоспособности, перезапуску с сохранением данных, публикации через VPS/HTTPS и откату. Все примеры используют тестовые значения и нейтральные адреса.

---

## 1. Какие процессы запущены и кто отдаёт PWA

При полном запуске NoMute работают 4 компонента:

| Компонент | Где запускается | Порт по умолчанию | Роль |
| --- | --- | --- | --- |
| **Java 21 Gateway** | Хост (`scripts/nomute-java.sh`) | `:8080` | **Единая точка входа:** отдаёт собранную PWA из `hub/app/static/`, обслуживает `/healthz`, `/api/server/*`, `/api/showcase*` и потоково проксирует остальные `/api/**`, `/app/**`, `/share-target` в Python Hub. |
| **Python Hub Sidecar** | Docker (`hub`) | `:18080` (с Java) / `:8080` (без Java) | Импорт, загрузки, поиск, миксы, ИИ-ассистент, аккаунты, SSE (`/api/events`). |
| **Navidrome** | Docker (`navidrome`) | `:4533` | Индексация `MUSIC_ROOT/library` и Subsonic API для нативного Android-клиента и веб-плеера. |
| **youtube-pot** | Docker (`youtube-pot`) | `:4416` (внутри Compose) | Генерация PO-токенов для `yt-dlp`. |

> **Важно про порт `:8080`:** если вы поднимаете Docker Compose отдельно без Java (`docker compose up -d`), порт `:8080` занимает сам Python Hub и он же отдаёт PWA. При запуске через `./scripts/nomute-java.sh` скрипт автоматически передаёт `HUB_HOST_PORT=18080`, чтобы порт `:8080` занял Java Gateway, а Hub работал как sidecar на `127.0.0.1:18080`.

---

## 2. Подготовка чистого локального окружения

### Требования
- **Docker** и **Docker Compose v2** (`docker compose version`)
- **JDK 21** (`java -version`)
- **Node.js + npm** (`node -v`, `npm -v`)
- **Python 3** (для генерации тестовых ключей и локальных скриптов)

### Конфигурация и каталоги библиотеки

Из корня репозитория создайте локальные конфиги (они не отслеживаются Git) и структуру каталогов для тестовой библиотеки:

```bash
cp .env.example .env
cp config.example.yaml config.yaml
mkdir -p .local/music/library .local/music/staging .local/music/.trash .local/music/.backups
```

Сгенерируйте тестовые ключи и пропишите минимальные переменные в `.env`:

```bash
ND_KEY=$(openssl rand -hex 16)
HUB_KEY=$(python3 -c "import base64, os; print(base64.urlsafe_b64encode(os.urandom(32)).decode())")
```

В файле `.env` задайте (пример для локального тестового стенда):

```dotenv
MUSIC_ROOT=./.local/music
ND_PASSWORDENCRYPTIONKEY=<значение ND_KEY>
NAVIDROME_ADMIN_USER=admin
NAVIDROME_ADMIN_PASSWORD=<надёжный-пароль-администратора>
HUB_SECRET_KEY=<значение HUB_KEY>
```

> Не меняйте `ND_PASSWORDENCRYPTIONKEY` и `HUB_SECRET_KEY` после создания пользователей и базы данных.

---

## 3. Сборка PWA, запуск стека и проверка сервисов

### Шаг 1. Установка зависимостей фронтенда и сборка PWA

```bash
npm --prefix web ci
npm --prefix web run build
```

Команда проверит типы TypeScript и соберёт статику PWA в `hub/app/static/`.

### Шаг 2. Поднятие Docker-стека и Java 21 Gateway

Выполните единую команду:

```bash
./scripts/nomute-java.sh restart
```

Что она делает по шагам:
1. Пересобирает `web/` в `hub/app/static/` и упаковывает JAR в `backend-java/target/nomute-server-0.2.0.jar`.
2. Поднимает `navidrome`, `youtube-pot` и `hub` (`HUB_HOST_PORT=18080 docker compose up -d`).
3. Запускает Java Gateway на `:8080` (через `systemd-run --user` или `nohup`) и ждёт ответа `/healthz`.

*(Если Docker-образ `hub` нужно пересобрать с нуля после изменений в `hub/`, предварительно выполните `HUB_HOST_PORT=18080 docker compose up -d --build`.)*

### Шаг 3. Проверка всех трёх сервисов (Java, Hub, Navidrome)

```bash
# 1. Java Gateway (должен вернуть ok: true, engine: "java", python_hub: true, navidrome: true и непустой web_build)
curl -fsS http://127.0.0.1:8080/healthz

# 2. PWA раздаётся из Java Gateway
curl -fsSI http://127.0.0.1:8080/ | grep -iE 'HTTP/|content-type'

# 3. Python Hub sidecar отвечает на внутреннем порту
curl -fsS http://127.0.0.1:18080/healthz

# 4. Navidrome отвечает на Subsonic ping
curl -fsS http://127.0.0.1:4533/ping
```

После первого запуска откройте `http://127.0.0.1:4533` и создайте первого администратора Navidrome с логином и паролем из `.env` (`NAVIDROME_ADMIN_USER` / `NAVIDROME_ADMIN_PASSWORD`), затем откройте веб-интерфейс NoMute на `http://127.0.0.1:8080`.

### Диагностика сбоев

```bash
# Статус и healthcheck Java-сервера
./scripts/nomute-java.sh status

# Логи Java Gateway
tail -n 100 .local/java-server/server.log

# Состояние и логи контейнеров
docker compose ps
docker compose logs --tail 100 hub navidrome youtube-pot
```

Типовые причины сбоев:
- `python_hub: false` в `/healthz` — контейнер `hub` ещё запускается или порт sidecar не совпадает с `NOMUTE_PYTHON_HUB_URL` (`18080`). Проверьте `docker compose ps` и `docker compose logs hub`.
- `navidrome: false` в `/healthz` — `navidrome` не запущен или не смонтирован `MUSIC_ROOT/library`. Проверьте `MUSIC_ROOT` в `.env`.
- Порт `8080` занят — остановите старый контейнер `hub`, если он был поднят без `HUB_HOST_PORT=18080`, и перезапустите `./scripts/nomute-java.sh restart`.
- Для трассировки конкретного API-запроса проверяйте заголовки ответа `X-Server-Engine`, `X-Hub-Handler` и `X-Exec-Time-Ms`.

---

## 4. Остановка и повторный запуск с сохранением библиотеки

Базы данных хранятся в именованных томах Docker (`navidrome-data`, `hub-data`) и в `.local/java-server/`, а аудиофайлы — в `MUSIC_ROOT/library/`.

**Корректная остановка:**

```bash
./scripts/nomute-java.sh stop
docker compose down
```

> **Внимание:** не добавляйте флаг `-v` (`docker compose down -v`), иначе Docker удалит тома `navidrome-data` и `hub-data` вместе с базой библиотеки и аккаунтами.

**Повторный запуск (без пересборки):**

```bash
./scripts/nomute-java.sh start
```

После повторного запуска проверьте `/healthz` и убедитесь, что созданная учётная запись и импортированные треки в `MUSIC_ROOT/library/` остались на месте в `http://127.0.0.1:8080` и `http://127.0.0.1:4533`.

---

## 5. Роль VPS, обратный туннель, проверка HTTPS и откат

У NoMute есть два сценария внешнего HTTPS-доступа через собственный VPS:

1. **Обратный SSH-туннель (`scripts/nomute-vps.sh` + `gateway/vps/setup-vps.sh`)** — музыка и сервер продолжают работать на вашем ПК. На VPS настраивается ограниченный пользователь `homemusic-tunnel` (`PermitListen` только для `127.0.0.1:4533` и `127.0.0.1:8080`), firewall-защита `nftables` (`homemusic-guard-firewall.service`), сторож зависших сессий (`homemusic-tunnel-watchdog.service`) и **Caddy** как HTTPS-прокси:
   - `https://<SITE_HOST>:8445` → `127.0.0.1:8080` (Java Gateway / PWA);
   - `https://<SITE_HOST>:8444` → `127.0.0.1:4533` (Navidrome / Android Subsonic).
2. **Самостоятельный серверный релиз (`scripts/nomute-release.mjs` + [deploy/README.md](deploy/README.md))** — полный стек в Docker-образах разворачивается непосредственно на VPS за Caddy на портах `9445` (PWA) и `9444` (Navidrome).

### Настройка и проверка HTTPS (на тестовом примере `music.example.com`)

В `.env` (или через `~/.ssh/config`) задаётся SSH-цель без хардкода в репозитории:

```bash
# Настройка VPS для туннеля и запуск туннеля
VPS_SSH_ALIAS=my-vps ./scripts/nomute-vps.sh setup my-vps music.example.com

# Проверка локального состояния туннеля и адресов
./scripts/nomute-vps.sh status
```

Проверка HTTPS снаружи:

```bash
# 1. Проверка сертификата и ответа Java/PWA через Caddy
curl -fsS https://music.example.com:8445/healthz

# 2. Проверка Navidrome через Caddy
curl -fsS https://music.example.com:8444/ping

# 3. Проверка TLS-рукопожатия
openssl s_client -connect music.example.com:8445 -servername music.example.com </dev/null 2>/dev/null | grep -E "Verify return code|subject="
```

При самоподписанном/внутреннем TLS-сертификате (когда Caddy запущен без домена, напрямую по IP вроде `192.0.2.10`) добавляйте `-k` только для отладочной проверки `curl -kfsS https://192.0.2.10:8445/healthz`.

### Способ отката

**Откат режима туннеля (`scripts/nomute-vps.sh`):**
1. На ПК немедленно закройте внешний доступ и верните прежний `.env`:
   ```bash
   ./scripts/nomute-vps.sh stop
   cp -a .env.pre-vps.bak .env   # если нужно убрать PUBLIC_HUB_URL / PUBLIC_MUSIC_URL
   ./scripts/nomute-java.sh start
   ```
2. На VPS `setup-vps.sh` перед каждым изменением сохраняет резервные копии в `/root/homemusic-gateway-backup/<TIMESTAMP>/`. Для полного отката на VPS:
   ```bash
   systemctl disable --now homemusic-guard-firewall.service homemusic-tunnel-watchdog.service
   rm -f /etc/ssh/sshd_config.d/61-homemusic-tunnel.conf
   systemctl reload ssh
   # Восстановите /etc/caddy/Caddyfile из /root/homemusic-gateway-backup/<TIMESTAMP>/etc/caddy/Caddyfile и выполните:
   systemctl reload caddy
   ```

**Откат самостоятельного релиза на VPS (`scripts/nomute-release.mjs`):**
- Мгновенный откат на предыдущий проверенный релиз и checkpoint баз/музыки:
  ```bash
  NOMUTE_SSH_TARGET=root@server.example.com node scripts/nomute-release.mjs rollback
  ```
- Подробнее об автоматическом откате при сбое активации и диагностике на VPS — в [deploy/README.md](deploy/README.md#обновление-и-откат).
