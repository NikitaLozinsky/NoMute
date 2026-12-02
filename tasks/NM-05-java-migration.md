# NM-05 · Миграция бэкенда на Java

**Проблема.** Java уже обслуживает PWA и часть API, а поиск, импорт, фоновые задания и рекомендации живут в Hub. Для следующего шага нужен участок с понятным владельцем данных и проверяемой пользой от переноса.

**Переходный этап.** Переносить в Spring Boot целые группы функций по мере готовности тестов. Python Hub обслуживает оставшиеся маршруты через прокси. Сессии и доступ к Navidrome пока остаются у Hub. Перед переносом закрытых маршрутов библиотеки нужно определить, как Java будет проверять существующие сессии и обращаться к Navidrome от имени пользователя. Базой сессий управляет один сервис.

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

Контрактный эталон `backend-java/src/test/resources/medialib/liked.json` проверяется целиком и Python, и Java (альбом и сложное избранное). Проверки этапа: `cd backend-java && ./mvnw test` — 30 тестов; `uv run --project hub --no-sync pytest hub/tests/test_medialib.py hub/tests/test_accounts.py hub/tests/test_favorites.py -q` — 102 теста, без пропусков. `ruff check` затронутых Python-файлов проходит.

**Следующий шаг.** Чтение плейлистов с повторным использованием обогащения треков; затем запись плейлистов и перенос владельца данных избранного/сессий. Поиск, импорт и фоновые задачи продолжают работать через `HubProxyController`.

**Где смотреть.** [NM-03](NM-03-api-contract.md), [SpaController](../backend-java/src/main/java/ru/nomute/server/controller/SpaController.java), [MediaLibController](../backend-java/src/main/java/ru/nomute/server/controller/MediaLibController.java), [HubSessionService](../backend-java/src/main/java/ru/nomute/server/service/HubSessionService.java), [NavidromeSubsonicClient](../backend-java/src/main/java/ru/nomute/server/service/NavidromeSubsonicClient.java), [internal.py](../hub/app/api/internal.py), [системный API Hub](../hub/app/api/system.py), [сессии Hub](../hub/app/auth.py).
