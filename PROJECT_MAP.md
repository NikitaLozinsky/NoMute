# Карта NoMute

NoMute — музыкальный сервис для собственной библиотеки. Navidrome индексирует аудио и отдаёт его по Subsonic, Python Hub ищет, импортирует и обрабатывает музыку, а Java-сервер обслуживает PWA и проксирует маршруты Hub. Android-клиент обращается к Navidrome через Subsonic и открывает часть PWA в WebView.

Задачи по развитию проекта собраны в [пуле карточек](tasks/README.md).

[Пайплайн релизов](deploy/README.md) собирает проверенный серверный архив и разворачивает самостоятельный экземпляр на VPS по SSH (целевой адрес задаётся через `NOMUTE_SSH_TARGET` в окружении или `.env`). Точка входа — `scripts/nomute-release.mjs`.

| Что меняем | Где начинать |
| --- | --- |
| Веб-экраны, стили, плеер | [`web/src/App.tsx`](web/src/App.tsx), [`web/src/pages/`](web/src/pages/), [`web/src/components/`](web/src/components/), [`web/src/lib/player.ts`](web/src/lib/player.ts). Два режима PWA описаны в [`embedded.ts`](web/src/lib/embedded.ts). |
| Нативный Android, офлайн-режим, интеграция с PWA | [`android/app/src/main/`](android/app/src/main/) для общего кода и ресурсов, [`android/app/src/homemusic/`](android/app/src/homemusic/) для flavor приложения. Мост с PWA — [`HubWebHolder.kt`](android/app/src/main/java/com/eddyizm/tempus/homemusic/HubWebHolder.kt), HTTP-клиент Hub — [`HubClient.kt`](android/app/src/main/java/com/eddyizm/tempus/homemusic/HubClient.kt). |
| Java-сервер, локальная музыка, подключение к серверу, витрина | [`backend-java/`](backend-java/). [`SpaController.java`](backend-java/src/main/java/ru/nomute/server/controller/SpaController.java) обслуживает PWA и резервный `POST /share-target`. [`SystemController.java`](backend-java/src/main/java/ru/nomute/server/controller/SystemController.java) обслуживает системные маршруты. [`MediaLibController.java`](backend-java/src/main/java/ru/nomute/server/controller/MediaLibController.java) обслуживает перенесённые маршруты библиотеки Navidrome (`GET /api/nd/artists`) с проверкой сессии через [`HubSessionService.java`](backend-java/src/main/java/ru/nomute/server/service/HubSessionService.java). [`HubProxyController.java`](backend-java/src/main/java/ru/nomute/server/controller/HubProxyController.java) передаёт остальные API в Python Hub. |
| Поиск, скачивание, импорт, аккаунты и фоновые задачи | [`hub/app/main.py`](hub/app/main.py) регистрирует API и запускает фоновые задачи. Дальше — [`hub/app/api/`](hub/app/api/), [`catalog/`](hub/app/catalog/), [`imports/`](hub/app/imports/) и [`jobs/`](hub/app/jobs/). Для изменения контракта сверяйте [`hub/API.md`](hub/API.md), [`web/src/api/`](web/src/api/) и Android `HubClient`. |
| ИИ и рекомендации | [`hub/app/ai/`](hub/app/ai/) — ассистент и клиент модели, [`hub/app/mixes/`](hub/app/mixes/) — «Микс дня», волна, умное перемешивание и [подбор по запросу](hub/app/mixes/prompt_mix.py), [`embedder/`](embedder/) — опциональный сервис аудиоэмбеддингов. |
| Стриминг, контейнеры, LAN и VPS | [`navidrome/navidrome.toml`](navidrome/navidrome.toml) — настройки медиасервера, [`docker-compose.yml`](docker-compose.yml) — Hub, Navidrome и профили дополнительных сервисов, [`scripts/nomute-java.sh`](scripts/nomute-java.sh) — запуск Java, [`gateway/`](gateway/) и [`scripts/nomute-vps.sh`](scripts/nomute-vps.sh) — HTTPS и туннель. |

Тесты лежат в [`hub/tests/`](hub/tests/), [`backend-java/src/test/`](backend-java/src/test/), [`android/app/src/test/`](android/app/src/test/) и [`scripts/tests/`](scripts/tests/). Сценарии оценки распознавания скриншотов описаны в [`eval/README.md`](eval/README.md).

Исходники PWA находятся в `web/src/`. Vite собирает их в `hub/app/static/`. `backend-java/target/`, `android/app/build/`, `.local/` и `graphify-out/` содержат сборки, локальное состояние и результаты индексации.

## Навигация через graphify

Запускайте из корня репозитория. Для запроса используйте имя класса, файла или функции из таблицы. Если совпадений много, передайте `--seed` с путём к файлу или укажите `путь::символ`. Для обзора связей откройте `graphify-out/wiki/index.md` после запроса.

```bash
graphify query "Selective Yandex download" --seed 'hub/app/api/imports.py::download_selected()' --depth 1 --budget 1200
graphify explain "proxyToPythonSidecar"
```

После изменений кода обновите граф. Если используете wiki, обновите и её.

```bash
graphify update .
graphify export wiki
```

В свежем клоне локальный граф нужно создать командой `graphify update .`. Пока граф или CLI недоступны, начните с файлов из таблицы. Если результат запроса неполный, проверьте целевой каталог напрямую. Это особенно важно для XML-ресурсов Android и файлов сборки. Общее описание стека приведено в [README.md](README.md) и [RUNBOOK.md](RUNBOOK.md), а ключевые точки входа — здесь.
