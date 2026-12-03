# NM-05 · Миграция бэкенда на Java

**Проблема.** Java уже обслуживает PWA и часть API, а поиск, импорт, фоновые задания и рекомендации живут в Hub. Для следующего шага нужен участок с понятным владельцем данных и проверяемой пользой от переноса.

**Переходный этап.** Переносить в Spring Boot целые группы функций по мере готовности тестов. Python Hub обслуживает оставшиеся маршруты через прокси. Сессиями и БД пока управляет Hub. Java проверяет существующую cookie через защищённый внутренний API и обращается к Navidrome от имени пользователя. Базой сессий управляет один сервис.

**Цель.** Собственный бэкенд NoMute работает без FastAPI Hub и Python-сервиса аудиоэмбеддингов. Собственные Python-скрипты сборки и выпуска заменяются средствами существующего стека. `yt-dlp` допускается как внешняя утилита. Аудиоэмбеддинги отключаются или переходят на внешний сервис после проверки влияния на рекомендации. Для перенесённых функций сохраняются API клиентов, возможность переноса существующих данных и проверяемый сценарий запуска.

**Первый перенос.** Java обслуживает резервный `POST /share-target` для PWA без обращения в Hub. Выбрали его раньше библиотеки, так как он использует только наличие сессионной cookie для выбора адреса перенаправления. Если убрать обработчик из `SpaController`, запрос снова попадёт в прокси и в существующий обработчик Hub.

**Второй перенос (авторизация и `GET /api/nd/artists`).** Выполнено:
- Добавлен защищённый внутренний эндпоинт Hub `GET /internal/session` (ключ `X-NoMute-Internal-Key`, деривированный HMAC-SHA256 от `HUB_SECRET_KEY` или `NOMUTE_INTERNAL_SECRET`; закрыт от внешнего трафика в `HubProxyController` и `SpaController`). Базой сессий по-прежнему управляет один сервис (Hub).
- Реализованы `HubSessionService`, `NavidromeSubsonicClient`, `ApiExceptionHandler` (`{"detail": "..."}`) и `MediaLibController` с `GET /api/nd/artists`, обращающийся напрямую к Navidrome по Subsonic API от имени текущего пользователя.
- Прокинут секрет в `scripts/nomute-java.sh` и `deploy/compose.yml`; добавлены тесты в `ServerApplicationTests` и `hub/tests/test_accounts.py`.

**Третий перенос (чтение Subsonic).** Java обслуживает `GET /api/nd/artists/{id}`, `/api/nd/albums`, `/api/nd/home` и `/api/nd/cover/{id}`. Сохранены поля и nullable-значения, сортировка альбомов и радио, проверка сессии, параметры и ошибки валидации, бинарные обложки с `Content-Type` и `Cache-Control: private, max-age=86400`. Ошибки Subsonic 40/41 выровнены с Hub (`502`). Таблица исключений Unicode casefold сохраняет сортировку имён с лигатурами и другими отличиями от lower-case.

Проверки этапа: `cd backend-java && ./mvnw test` — 28 тестов; `uv run --project hub --no-sync pytest hub/tests/test_medialib.py hub/tests/test_accounts.py -q` — 49 тестов; проверки публикации — 15 Python-тестов и 7 Node-тестов, без пропусков.

**Четвёртый перенос (альбомы и избранное).** Java обслуживает `GET /api/nd/albums/{id}` и `/api/nd/liked` через `MediaLibraryService`: сопоставляет ND-треки с Hub/Deezer ref, сохраняет полный `NdSongOut`, объединяет собственные решения и ожидающие импорты, устраняет дубликаты по алиасам, применяет отменённые лайки и сортирует по дате. Навигация/чтение не запускают скачивание или запросы каталогов.

Hub остаётся единственным владельцем сессий и БД: защищённый `POST /internal/library-context` возвращает только метаданные треков, актуальный `favorites.snapshot`, ожидающие импорты текущего пользователя и сохранённый кэш. Java не открывает SQLite и не хранит копию данных. Ключ и сессия обязательны, выбор пользователя по cookie, ответ `no-store`, SQL-чтение пакетами по 500. При сбое этой границы Java возвращает ошибку, а не частичное/устаревшее избранное. Бизнес-логика разрешения журнала событий (`favorites.snapshot`) пока остаётся в Hub и должна мигрировать вместе с записью избранного.

Контрактный эталон `hub/tests/fixtures/medialib/liked.json` проверяется целиком и Python, и Java (альбом и сложное избранное). Проверки этапа: `cd backend-java && ./mvnw test` — 30 тестов; `uv run --project hub --no-sync pytest hub/tests/test_medialib.py hub/tests/test_accounts.py hub/tests/test_favorites.py -q` — 102 теста, без пропусков. `ruff check` затронутых Python-файлов проходит.

**Пятый перенос (чтение плейлистов).** `PlaylistController` обслуживает `GET /api/playlists` и `/api/playlists/{id}`. Список фильтруется по владельцу; страница сохраняет порядок и повторения треков, Hub ref и nullable-поля. Для списка сохранена существующая общая ошибка Hub (`500`), для страницы — `404/403/502` и «Плейлист не найден». Создание, добавление/удаление треков и удаление плейлиста остаются на прокси; это отдельно проверено для POST/DELETE. `/internal/library-context` недоступен через Java с GET и POST.

Общий эталон находится в `hub/tests/fixtures/medialib/`, чтобы работать и в Hub release-контейнере; Maven подключает его как тестовый ресурс. Финальные проверки: после `cd backend-java && ./mvnw clean` выполнен `cd backend-java && ./mvnw test` — **34 теста**, без ошибок и пропусков. `uv run --project hub --no-sync pytest hub/tests/test_medialib.py hub/tests/test_accounts.py hub/tests/test_favorites.py hub/tests/test_download_playlists.py -q` — **111 тестов**, без пропусков. `uv run --project hub --no-sync ruff check hub/app/api/internal.py hub/tests/test_medialib.py` проходит. Перед каждым коммитом просмотрен staged diff и выполнены `python3 -m unittest discover -s scripts/tests -p 'test_check_public*.py'` (**15 тестов**) и `node --test deploy/tests/release.test.mjs` (**7 тестов**).

**Продолжение p2 — этап A (запись плейлистов), выполнено.**

- `PlaylistController` / `MediaLibraryService` обслуживают `POST /api/playlists`, `POST /api/playlists/{id}/add`, `POST /api/playlists/{id}/remove`, `DELETE /api/playlists/{id}`. Публичные операции записи больше не попадают в `HubProxyController`. Переименования в `hub/app/api/playlists.py` нет; переименование ассистентом остаётся отдельной функцией Hub.
- Java выполняет команды Navidrome от имени текущего пользователя. Повторы и порядок добавления сохранены; удаление использует отсортированные уникальные позиции. Команды используют form POST с повторяющимися Subsonic-параметрами, чтобы большие списки не зависели от длины URL и не повторялись как идемпотентные GET. Фоновые `PendingPlaylistAdd` и их синхронизация остаются в Hub.
- Временные `POST /internal/playlist-input/{create,add,remove}` требуют внутренний ключ и текущую сессию, возвращают `no-store`. Они переиспользуют существующие Pydantic-схемы (включая точные 422 для некорректного JSON/типов), а `add` читает только сопоставления `Track.id → nd_song_id` пакетами по 500. Java передаёт исходное тело и Content-Type; готовый ввод не кэшируется. Helper не изменяет библиотеку и не обращается к Navidrome; стандартная проверка сессии может обновлять активность аккаунта. Внешние GET/POST к этим путям через Java получают 404. При ошибке helper-а Java не применяет даже уже известную часть списка.
- Сохранены существующие ответы `400`, `401`, `403`, `404`, `422`, `502` и особенность standalone Hub: ошибки Navidrome при create/add дают общий `500`. Проверка владельца остаётся у Navidrome, с действительными пользовательскими credentials, без отдельной потенциально устаревшей проверки Java.
- Общий эталон `hub/tests/fixtures/medialib/playlist-writes.json` проверяет полные публичные ответы и внутренние ответы обоими языками. Дополнительно проверяются 1200 песен одним POST, повторяющиеся ID, Unicode/URL-символы, предел 500 удаляемых позиций, ключ/сессия, отсутствующие и ещё не просканированные треки, недоступный/повреждённый helper и транспортные ошибки.

Проверки p2:

- `cd backend-java && ./mvnw test` — **38 тестов**, без ошибок и пропусков.
- `cd hub && .venv/bin/pytest tests/test_accounts.py tests/test_medialib.py tests/test_favorites.py tests/test_download_playlists.py -q` — **114 passed**, без пропусков.
- `cd hub && .venv/bin/pytest -q -rs` — **1166 passed, 2 skipped**, 378 предупреждений существующего datetime-адаптера aiosqlite. Пропуски — штатные сетевые тесты `tests/test_ytdlp.py:663` и `:682`, требующие `HUB_NETWORK_TESTS=1`; условия пропуска не менялись.
- `cd hub && .venv/bin/ruff check app/api/internal.py tests/test_medialib.py` — проходит.
- `python3 -m unittest discover -s scripts/tests -p 'test_check_public*.py'` — **15 тестов**; `node --test deploy/tests/release.test.mjs` — **7 тестов**, без пропусков. Staged diff проверен перед коммитом.
- `python3 scripts/check-public-android.py` — проходит (1165 tracked Android files).
- `graphify update .` — завершено: 16624 nodes, 53390 edges; 5 предупреждений AST-парсера в существующих Android/web-файлах, которые не менялись. Локальные результаты графа игнорируются Git.

Промежуточные прогоны Java выявили ошибки UTF-8-декодирования и выбора эталона в новой заглушке; они исправлены с сохранением полного сравнения JSON. В production-валидации используется существующая схема Hub, а не новая копия её правил.

**Следующие итерации (этап B ещё не реализован, NM-05 остаётся в работе).**

- Перенести владение сессиями/аккаунтами и запись избранного вместе с журналом, причинными отменами, алиасами, импортами и `favorites.snapshot`; определить безопасный перенос существующей БД и единый момент переключения всех писателей. Java пока не открывает SQLite Hub. Сначала нужны тесты совместимости существующей БД, шифрования credentials, сохранения действующих cookie, идемпотентности событий и гонок с импортами/фоновым reconciliation.
- После полного этапа B убрать `/internal/session`, `/internal/library-context` и временную `/internal/playlist-input/*`, перенести валидацию ввода вместе с владельцем схем. Частичное переключение отдельных таблиц или чтение устаревшей копии БД не внедрялись.
- Этап C не начинался: поиск/каталоги, события прослушивания/дизлайки, SSE, импорт/скачивание, очередь, фоновые задания и рекомендации продолжают работать через `HubProxyController`. Дублирующие маршруты Python нужны standalone Hub и его тестам; они не удалены.
- Проверить весь стек на целевом окружении и release-контейнеры. Развёртывание и сетевые проверки с настоящим Navidrome в этой итерации не выполнялись.

**Где смотреть.** [NM-03](NM-03-api-contract.md), [SpaController](../backend-java/src/main/java/ru/nomute/server/controller/SpaController.java), [MediaLibController](../backend-java/src/main/java/ru/nomute/server/controller/MediaLibController.java), [HubSessionService](../backend-java/src/main/java/ru/nomute/server/service/HubSessionService.java), [NavidromeSubsonicClient](../backend-java/src/main/java/ru/nomute/server/service/NavidromeSubsonicClient.java), [internal.py](../hub/app/api/internal.py), [системный API Hub](../hub/app/api/system.py), [сессии Hub](../hub/app/auth.py).
