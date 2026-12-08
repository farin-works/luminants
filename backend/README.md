# Luminants Backend

Go API рейтинговых дуэлей Minecraft Java Edition. PostgreSQL хранит игроков, сессии, матчи, арены, рейтинг и журнал событий; Redis — одноразовые challenges, очередь, presence и лимиты запросов. Связанный Purpur plugin находится в `../server/plugin/`, контракт будущего Fabric-клиента — в `docs/fabric-contract.md`. Реальный сквозной матч с Ely.by пока требует отдельной live-проверки.

## Запуск

Требуются Docker Engine и Docker Compose v2. Выполняйте команды из каталога `backend`. Примеры рассчитаны на POSIX shell (в fish можно открыть `bash`).

```sh
cp .env.example .env
# Задайте уникальные POSTGRES_PASSWORD и SERVER_API_KEY в .env.
# Для ключа можно использовать:
openssl rand -hex 32
# Сохраните полученный ключ в .env.
docker compose --env-file .env -f deployments/compose.yaml up -d --build
docker compose -f deployments/compose.yaml ps
docker compose -f deployments/compose.yaml logs -f luminants-api
```

API автоматически применяет миграции Goose при запуске. Начальные режимы: `vanilla_end_game`, `sumo`, `boxing`, `uhc`, `pot_nodebuff`; активный сезон — Preseason. По умолчанию API доступен на localhost:8080, PostgreSQL на localhost:5432, Redis на localhost:6379. Порты задаются через HTTP_PORT, POSTGRES_PORT, REDIS_PORT.

```sh
curl -fsS http://127.0.0.1:8080/health/live
curl -fsS http://127.0.0.1:8080/health/ready
curl -fsS http://127.0.0.1:8080/v1/modes
curl -fsS http://127.0.0.1:8080/metrics
docker compose -f deployments/compose.yaml exec postgres pg_isready -U luminants
docker compose -f deployments/compose.yaml exec redis redis-cli ping
```

Ожидается live status ok, ready status ready, пять режимов и PONG от Redis. Compose healthcheck API проверяет /health/ready (PostgreSQL и Redis); отдельно проверяйте этот endpoint при диагностике. Остановка: `docker compose -f deployments/compose.yaml down` (PostgreSQL volume сохраняется; очередь Redis не сохраняется).

## Конфигурация и тесты

Для запуска Go вне Docker необходимы Go версии из go.mod, доступные PostgreSQL/Redis и экспортированные DATABASE_URL, REDIS_URL. Запуск `go run ./cmd/api` из backend. Конфигурация из .env автоматически читается Compose, но не самим Go-приложением.

```sh
go test ./...
go test -race ./...
go vet ./...
go build ./...
# Только для локальной тестовой БД/Redis:
DATABASE_URL='postgres://luminants:local-development-only@127.0.0.1:5432/luminants?sslmode=disable' REDIS_URL='redis://127.0.0.1:6379/0' go test -count=1 -race ./...
```

Замените пароль/порты на свои. Интеграционные и E2E-тесты пропускаются без соответствующих URL. Используйте отдельную тестовую инфраструктуру; не запускайте тесты против production.

MATCH_QUEUE_TTL (по умолчанию 5m) задаёт срок жизни записи в очереди; MATCH_REMATCH_COOLDOWN (60s) запрещает повторную встречу той же пары в том же режиме и регионе после завершённого матча. Значение 0s отключает cooldown.

SERVER_API_KEY — bootstrap-секрет оператора длиной не менее 32 байт. Без него регистрация серверов отключена. В production обязательны этот ключ, HTTPS для Ely.by и проверяемый TLS к PostgreSQL/Redis. См. [security requirements](docs/security.md). Для внешнего доступа требуется TLS-прокси и ограничение /internal, /metrics доверенной сетью; HTTP Compose предназначен для локальной разработки.

После первоначальной регистрации арена остаётся недоступной, пока игровой сервер не подтвердит её готовность через `POST /internal/v1/servers/arenas/{arenaId}/readiness`. После завершения матча подтверждение требуется заново, поскольку плагин обязан выгрузить, сбросить и проверить мир. Это предотвращает отправку новых игроков в ещё очищаемую арену.

Для изолированной разработки предусмотрен отдельный [API тестовых ботов и тестовой очереди](docs/dev-test-bots.md). Он доступен исключительно при `APP_ENV=test`, `HTTP_ADDR=127.0.0.1:<port>`, `DEV_BOTS_ENABLED=true` и отдельном `DEV_BOT_TOKEN`. В production endpoint отсутствует. Тестовые матчи используют отдельные игровые слоты, не меняют обычный Elo и не попадают в публичную статистику.

## Метрики

Метрики /metrics: luminants_http_requests_total и luminants_http_errors_total (ответы HTTP со статусом >=400). Это общие счётчики процесса, без разбивки по статусам и без учёта ошибок WebSocket-сообщений.

## Контракты

- [OpenAPI 3.1](api/openapi.yaml) — HTTP и внутренние HTTP endpoints.
- [Fabric / WebSocket](docs/fabric-contract.md) — вход, сессии, очередь и события.
- [Purpur](docs/purpur-contract.md) — регистрация, heartbeat, арены, callbacks и ручной тест матча без Minecraft.
- [Изолированные тестовые боты](docs/dev-test-bots.md) — dev endpoint, test queue, TTL, безопасность, запуск и очистка.
- [Архитектура и ограничения](docs/architecture.md).
- [Проверка Ely.by](docs/elyby-verification.md) — обязательный live-тест до релиза.

Ely.by access token остаётся у клиента. Реальная проверка join/hasJoined с авторизованной учётной записью пока не подтверждена; тесты используют имитацию HTTP-провайдера. Не считать MVP готовым для публичного рейтингового сезона до прохождения этой проверки и интеграции игровых модов.

### Опциональная проверка реального Ely.by

Сначала самостоятельно выполните Ely.by session/join с действующим access token, выбранным профилем и свежим serverId. Для проверки предположения MVP используйте идентификатор формата challenge бэкенда. Сразу после join запустите из backend:

```sh
ELYBY_LIVE_USERNAME='<nickname>' \
ELYBY_LIVE_SERVER_ID='<тот же serverId>' \
ELYBY_LIVE_EXPECTED_UUID='<UUID выбранного Ely.by профиля>' \
go test -count=1 -v ./tests/integration -run '^TestLiveElyHasJoined$'
```

Опционально ELYBY_LIVE_HASJOINED_URL задаёт полный URL hasJoined. Для подтверждения реального провайдера оставьте его незаданным. Access token не передаётся тесту или бэкенду. Без трёх обязательных переменных тест пропускается. Этот тест проверяет hasJoined после внешнего join, а не весь Fabric login flow; успешный реальный прогон пока не подтверждён.

## Security

[Модель угроз и инвентаризация API](docs/threat-model.md), [требования и локальные проверки](docs/security.md), [политика раскрытия](../SECURITY.md).
