<div align="center">

# NoMute

**Личный музыкальный сервис с собственной библиотекой, AI-рекомендациями, потоковым стримингом и Android-клиентом**

[![Java 21](https://img.shields.io/badge/Java-21%20%2B%20Spring%20Boot%203.3-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](backend-java/)
[![Python Hub](https://img.shields.io/badge/Python-FastAPI%20Hub-3776AB?style=flat-square&logo=python&logoColor=white)](hub/)
[![Web PWA](https://img.shields.io/badge/Web-React%20%2B%20Vite%20PWA-7C3AED?style=flat-square&logo=react&logoColor=white)](web/)
[![Navidrome](https://img.shields.io/badge/Media-Navidrome%20Subsonic-0EA5E9?style=flat-square)](navidrome/navidrome.toml)
[![Android](https://img.shields.io/badge/Android-Kotlin%20(GPL%20v3)-3DDC84?style=flat-square&logo=android&logoColor=white)](android/)
[![Docker](https://img.shields.io/badge/Deploy-Docker%20%26%20Caddy-2496ED?style=flat-square&logo=docker&logoColor=white)](deploy/README.md)

[Архитектура](#-архитектура) · [Как это работает](#-как-работают-запросы) · [Возможности](#-ключевые-возможности) · [Быстрый старт](#-быстрый-старт) · [Runbook](RUNBOOK.md) · [Релиз на VPS](#-релиз-на-vps) · [Карта проекта](PROJECT_MAP.md)

</div>

---

**NoMute** — это эволюция проекта HomeMusic в сторону модульной архитектуры на **Java 21**, современного тёмного интерфейса (**Obsidian + Violet Aurora**) и воспроизводимого деплоя на собственный сервер.

Вы сами владеете библиотекой, метаданными и сервером: музыка хранится на вашем диске, индексируется через **Navidrome**, обогащается и скачивается через **Python Hub**, а единой точкой входа, прокси и локальным шлюзом выступает **Java-сервер**.

---

## 🏛 Архитектура

Сервис построен по паттерну **Strangler Fig**: **Java 21 (Spring Boot)** обслуживает PWA-фронтенд и собственные системные маршруты, постепенно забирая функциональность у **Python Hub**, пока тот отвечает за тяжёлый медиа-пайплайн, импорт и фоновые задачи.

```mermaid
flowchart LR
    subgraph Clients["Клиенты"]
        PWA["Веб-браузер / PWA"]
        AND["Android-приложение (Tempus + WebView)"]
    end

    subgraph Edge["Доступ"]
        CADDY["HTTPS-шлюз Caddy (опционально VPS)"]
    end

    subgraph Core["Серверный стек NoMute"]
        JAVA["Java 21 Gateway (Spring Boot :8080)"]
        HUB["Python Hub Sidecar (FastAPI)"]
        ND["Navidrome (Subsonic API :4533)"]
        POT["youtube-pot (PO Tokens :4416)"]
        OPT["Опционально: embedder GPU :8090 / slskd"]
    end

    subgraph Storage["Хранилище"]
        FS["Библиотека и кэш (MUSIC_ROOT)"]
        DB["SQLite (nomute.db / hub / navidrome)"]
    end

    PWA --> CADDY
    AND --> CADDY
    CADDY --> JAVA
    CADDY --> ND
    PWA -. "Локальная сеть (LAN)" .-> JAVA
    AND -. "Subsonic API (LAN)" .-> ND

    JAVA -- "Статика PWA, /healthz, /api/server/*, /api/showcase/*" --> DB
    JAVA -- "Strangler Fig Proxy (/api/**, SSE, multipart)" --> HUB
    HUB -- "Сканирование и аккаунты" --> ND
    HUB -- "PO-токены" --> POT
    HUB -. "Векторы / FLAC" .-> OPT
    HUB --> FS
    ND --> FS
```

---

## ⚡ Как работают запросы

```mermaid
sequenceDiagram
    autonumber
    actor User as Пользователь (PWA / Android)
    participant Java as Java 21 Gateway
    participant Hub as Python Hub
    participant ND as Navidrome

    User->>Java: GET / или /api/server/connect
    Java-->>User: PWA (Obsidian UI) + адреса LAN / VPS

    User->>Java: POST /api/uploads (аудиофайлы, потоково)
    Java->>Hub: Streaming InputStream (без буферизации в RAM)
    Hub->>ND: Сохранение в библиотеку + startScan
    Hub-->>Java: Прогресс по SSE (/api/events)
    Java-->>User: Мгновенный flush SSE-событий

    User->>ND: Subsonic stream / GET /api/listen/stream?q=mobile
    ND-->>User: Аудиопоток (или Opus 160 kbps от Hub для экономии трафика)
```

---

## ✨ Ключевые возможности

| Направление | Что умеет NoMute |
| --- | --- |
| **Java 21 Gateway** | Единая точка входа: отдача PWA, `/healthz`, обнаружение LAN/VPS-адресов (`/api/server/connect`), витрина (`/api/showcase`), импорт музыки из папок ОС, ретрансляция загрузок на удалённый сервер и потоковый прокси без буферизации тела запроса. |
| **Obsidian + Violet UI** | Адаптивный интерфейс для ПК (боковая панель, мини-плеер, X-Ray инспектор маршрутов) и мобильного экрана / WebView. |
| **Импорт и источники** | Перенос медиатеки из **Яндекс Музыки** (избирательная синхронизация, режимы «Экономно» / «Скачать всё») и экспорта **Spotify**; поиск и загрузка через YouTube (`yt-dlp` + `youtube-pot`), SoundCloud и опциональный **Soulseek** (FLAC). |
| **ИИ и «Микс дня»** | Ежедневный персональный плейлист на 50 треков, «Моя волна», умное перемешивание, ИИ-ассистент по текстовым запросам и скриншотам, опциональный GPU-сервис аудиоэмбеддингов `MuQ-MuLan` (`embedder/`). |
| **Android-клиент** | Нативный плеер на базе Tempus (GPL v3.0) + встроенный WebView Хаба, офлайн-загрузка «Микса дня» на зарядке в Wi-Fi и умная экономия мобильного трафика (`Ogg Opus 160 kbps`, предзагрузка первых 40 с). |
| **Надёжный релиз на VPS** | Изолированная сборка артефакта со всеми автотестами, smoke-стеком с реальным mp3/`Range`-стримингом, SHA-256 проверкой образов, блокировкой через `flock` и автоматическим откатом БД и музыки при сбое активации. |

---

## 🧩 Из чего состоит проект

| Модуль | Стек | Назначение | Подробнее |
| --- | --- | --- | --- |
| `backend-java/` | Java 21, Spring Boot 3.3, SQLite | Шлюз, PWA, LAN/VPS discovery, showcase, потоковый прокси | [PROJECT_MAP.md](PROJECT_MAP.md) |
| `web/` | TypeScript, React, Vite, Tailwind | PWA-интерфейс (собирается в `hub/app/static/`) | [PROJECT_MAP.md](PROJECT_MAP.md) |
| `hub/` | Python 3.12, FastAPI, uv, ffmpeg | Поиск, загрузки, импорты, ИИ-ассистент, миксы, аккаунты | [hub/API.md](hub/API.md) |
| `android/` | Kotlin / Java, Gradle | Android-клиент (Subsonic + WebView мост к Хабу) | [android/README.md](android/README.md) |
| `deploy/` & `scripts/` | Node.js, Bash, Docker Compose, Caddy | Сборка проверяемых релизов и деплой на свой VPS | [deploy/README.md](deploy/README.md) |
| `embedder/` | Python, PyTorch (CUDA) | Опциональные аудио/текстовые векторы для рекомендаций | [docker-compose.yml](docker-compose.yml) |
| `tasks/` | Markdown | Пул архитектурных и продуктовых карточек (`NM-01`…`NM-08`) | [tasks/README.md](tasks/README.md) |

---

## 🚀 Быстрый старт

### 1. Подготовка локальной конфигурации

Скопируйте шаблоны конфигурации (`.env` и `config.yaml` не отслеживаются Git):

```bash
cp .env.example .env
cp config.example.yaml config.yaml
```

Заполните в `.env`:
- `MUSIC_ROOT` — каталог с подпапками `library/`, `staging/`, `.trash/`, `.backups/`;
- `ND_PASSWORDENCRYPTIONKEY` и `HUB_SECRET_KEY` — постоянные случайные ключи (инструкция по генерации внутри `.env.example`);
- `NAVIDROME_ADMIN_USER` / `NAVIDROME_ADMIN_PASSWORD` — учётная запись администратора;
- по желанию: `LLM_API_KEY`, `LASTFM_API_KEY`, `SMTP_*`, `GOOGLE_CLIENT_ID`.

### 2. Запуск локального стека

**Базовый стек (Docker Compose: Navidrome + Python Hub + `youtube-pot`):**

```bash
docker compose up -d --build
```

**С Java 21 Gateway (сборка PWA + JAR и запуск поверх стека):**

```bash
./scripts/nomute-java.sh restart
```

После запуска сервис доступен локально:
- **NoMute Web / Java Gateway:** `http://127.0.0.1:8080`
- **Python Hub sidecar:** `http://127.0.0.1:18080` (поднимается через `nomute-java.sh` с `HUB_HOST_PORT=18080`; при запуске только `docker compose up -d` без Java Hub слушает `:8080`)
- **Navidrome (Subsonic):** `http://127.0.0.1:4533`
- **Healthcheck:** `curl http://127.0.0.1:8080/healthz`

> Подробное пошаговое руководство (чистое окружение, диагностика сбоев, остановка/перезапуск с сохранением библиотеки, туннель, HTTPS и откат) — в [RUNBOOK.md](RUNBOOK.md).

<details>
<summary>⚙️ Опциональные профили Docker Compose и сервисные команды</summary>

- **GPU-эмбеддер (`embedder`):** задайте `COMPOSE_PROFILES=embedder` и `EMBEDDER_URL=http://embedder:8090` в `.env`.
- **Soulseek (`slskd`):** задайте `COMPOSE_PROFILES=soulseek`, `SLSKD_API_KEY`, `SLSKD_SLSK_USERNAME`, `SLSKD_SLSK_PASSWORD` в `.env`.
- **Туннель к VPS (`gateway`):** задайте `COMPOSE_PROFILES=gateway` и `VPS_HOST` в `.env` (или используйте `scripts/nomute-vps.sh`).
- Несколько профилей перечисляются через запятую: `COMPOSE_PROFILES=gateway,embedder`.

```bash
docker compose ps
docker logs --tail 50 homemusic_hub
docker image prune -f
```

</details>

---

## 🌐 Релиз на VPS

Пайплайн релиза в [`scripts/nomute-release.mjs`](scripts/nomute-release.mjs) собирает изолированный снимок кода, прогоняет тесты PWA, Java, Python Hub, публикации и smoke-стек с тестовым аудио, а затем доставляет проверенный архив на ваш VPS по SSH.

Все адреса, SSH-цели и секреты передаются **только через переменные окружения или локальный `.env`** — ничего не зашито в репозитории:

```bash
# 1. Собрать и проверить релиз (создаст .local/releases/<RELEASE_ID>/<RELEASE_ID>.tar.gz)
node scripts/nomute-release.mjs build

# 2. Разовая подготовка чистого VPS (Ubuntu + Docker + Caddy)
NOMUTE_SSH_TARGET=root@server.example.com \
  node scripts/nomute-release.mjs init music.example.com

# 3. Выкат проверенного релиза и проверка состояния
NOMUTE_SSH_TARGET=root@server.example.com \
  node scripts/nomute-release.mjs deploy .local/releases/RELEASE_ID/RELEASE_ID.tar.gz

node scripts/nomute-release.mjs status
node scripts/nomute-release.mjs rollback   # мгновенный откат на предыдущий релиз и снимок БД
```

> Подробное руководство по подготовке сервера, портам, Caddy и диагностике — в [deploy/README.md](deploy/README.md).
> Вариант с обратным SSH-туннелем с домашнего ПК на VPS описан в [gateway/vps/setup-vps.sh](gateway/vps/setup-vps.sh) и [scripts/nomute-vps.sh](scripts/nomute-vps.sh).

<details>
<summary>📱 Сборка Android-приложения и локальные тесты</summary>

**Android (JDK 21, Android SDK 37):**
```bash
cd android
./gradlew testHomemusicDebugUnitTest assembleHomemusicDebug
```
Готовый APK появится в `android/app/build/outputs/apk/homemusic/debug/`. Подробнее о подписи и проверках — [android/README.md](android/README.md).

**Тесты модулей:**
```bash
# Java
cd backend-java && ./mvnw --batch-mode verify

# Web
cd web && npm run build

# Release pipeline & публичная безопасность
node --test deploy/tests/release.test.mjs
python3 -m unittest discover -s scripts/tests -p 'test_check_public*.py'
```

</details>

<details>
<summary>🛠 Диагностика YouTube (PO-токены, cookies, исходящий прокси)</summary>

- Для YouTube используется `yt-dlp` (`mweb`) + контейнер `youtube-pot` ([bgutil-ytdlp-pot-provider](https://github.com/Brainicism/bgutil-ytdlp-pot-provider)).
- При необходимости можно подключить экспортированный файл cookies через `YTDLP_COOKIES_FILE=/music/.youtube-cookies.txt` (файл должен быть вне Git) или маршрутизировать отдельные домены через `OUTBOUND_PROXY` и `OUTBOUND_PROXY_HOSTS` в `.env`.

</details>

---

## 📄 Происхождение кода и лицензии

- **Android-клиент (`android/`):** форк Tempus, распространяется под лицензией [GNU GPL v3.0](android/LICENSE); атрибуция — [android/SOURCE.md](android/SOURCE.md).
- **Исходные компоненты HomeMusic (`hub/`, `web/`):** Copyright (c) 2026 justman-1 (оригинальный репозиторий: [HomeMusic-public](https://github.com/justman-1/HomeMusic-public)). Вопросы состава и прав компонентов для публичного распространения отслеживаются в карточке [NM-08](tasks/NM-08-release-rights.md).
