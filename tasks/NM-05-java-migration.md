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

**Следующий шаг.** Перенос остальных чистых Subsonic-маршрутов чтения (`GET /api/nd/artists/{id}`, `GET /api/nd/albums`, `GET /api/nd/home`, `GET /api/nd/cover/{id}`), а затем маршрутов альбомов с привязкой к трекам/избранному (`albums/{id}`, `liked`) и фоновых задач.

**Где смотреть.** [NM-03](NM-03-api-contract.md), [SpaController](../backend-java/src/main/java/ru/nomute/server/controller/SpaController.java), [MediaLibController](../backend-java/src/main/java/ru/nomute/server/controller/MediaLibController.java), [HubSessionService](../backend-java/src/main/java/ru/nomute/server/service/HubSessionService.java), [NavidromeSubsonicClient](../backend-java/src/main/java/ru/nomute/server/service/NavidromeSubsonicClient.java), [internal.py](../hub/app/api/internal.py), [системный API Hub](../hub/app/api/system.py), [сессии Hub](../hub/app/auth.py).
