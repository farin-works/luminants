# Luminants

**Luminants** — разрабатываемая фанатская соревновательная PvP-платформа для **Minecraft Java Edition** по принципу FACEIT: собственный лаунчер, аккаунт, виртуальное лобби, матчмейкинг, независимые рейтинги и матчевые серверы. Текущая целевая сборка лаунчера — **Minecraft Java Edition 26.2 / Fabric Loader 0.20.1 / Java 25**.

Экосистема использует **один визуальный язык**. Общая спецификация — [`luminants-design-kit/DESIGN.md`](luminants-design-kit/DESIGN.md), правила лаунчера — [`LAUNCHER.md`](luminants-design-kit/LAUNCHER.md), нативного клиента — [`INGAME.md`](luminants-design-kit/INGAME.md).

## Структура репозитория

| Каталог | Назначение |
| --- | --- |
| [`launcher/`](launcher/) | Десктопный лаунчер (Tauri 2, Rust, React, TypeScript) для Windows и Linux; установка Minecraft, проверка файлов, вход через Ely.by, запуск игры. |
| [`fabric_mod/`](fabric_mod/) | Нативный клиент Minecraft 26.2 / Fabric: лобби, модель игрока, связь с backend и матчевый HUD. |
| [`backend/`](backend/) | Go MVP: HTTP API, Ely.by-проверка сессии, PostgreSQL, Redis, WebSocket, матчмейкинг, рейтинги, история, контракты игровых серверов. |
| [`server/`](server/) | Purpur-плагин Colosseum: приём разрешений, арены, судейство матчей и события счёта. |
| [`luminants-design-kit/`](luminants-design-kit/) | Общие брендовые правила, цветовые и motion-токены для **всех** интерфейсов проекта; отдельная спецификация лаунчера. |
| [`temps/`](temps/) | Исходные React/SVG-анимации `LuminantsLoader`, `LoadingOverlay`, `LuminantsEndScreen`, тесты и референсы. |
| [`assets/`](assets/) | Логотип, арт, проектные документы и [рейтинговая система](assets/Luminants_Rating_System.md). |

**Состояние проверки:** нативный Fabric-клиент, Purpur-плагин и интеграция с лаунчером находятся в разработке. Для подтверждения готовности потребуются сборка всех компонентов, автоматические проверки, реальный сквозной матч с Ely.by и Purpur, просмотр состояний в игре и измерения производительности. Наличие исходников и макетов само по себе не подтверждает эти сценарии.

## Архитектура

```text
Launcher (Ely.by OAuth / Yggdrasil) → Minecraft + Fabric Mod
                                      │
                                HTTPS / WebSocket
                                      │
                          Luminants Backend (Go)
                                │           │
                           PostgreSQL     Redis
                                │
                       Internal Game API
                                │
                         Purpur Colosseum
```

Лобби **не требует AFK Minecraft-сервера**: Fabric-клиент поддерживает WebSocket-сессию из главного меню. Игровые серверы нужны для матчей. Backend рассчитывает Elo и сохраняет результаты; клиент не является источником окончательных исходов. Команды сборки и схема поставки клиента описаны в [`fabric_mod/README.md`](fabric_mod/README.md).

### Локальный Docker Compose (единый стек)

Корневой [`compose.yaml`](compose.yaml) по умолчанию запускает **Go API, PostgreSQL 18 и Redis 8** в Docker. API доступен только на `127.0.0.1:8080`; PostgreSQL и Redis не публикуют порты наружу. Нативный Tauri-лаунчер запускается отдельно и использует `127.0.0.1:1420` для Vite. Опциональный браузерный preview запускается только с профилем `preview` и занимает `127.0.0.1:1421`. Данные PostgreSQL хранятся в отдельном томе `luminants-local_postgres18-data` и не пересекаются со старым томом из `backend/deployments/compose.yaml`.

```sh
# Один раз в корне репозитория (для нового окружения):
cp .env.example .env
# Заполните POSTGRES_PASSWORD и SERVER_API_KEY двумя разными значениями:
# openssl rand -hex 32
chmod 600 .env

# Контейнеры собираются и запускаются из корня репозитория:
docker compose up -d --build
docker compose ps
curl -fsS http://127.0.0.1:8080/health/ready

# В отдельном терминале — полноценный Tauri launcher:
cd launcher && pnpm tauri dev

# Необязательный браузерный preview (из корня репозитория):
docker compose --profile preview up -d --build launcher-preview
# http://127.0.0.1:1421

# Логи и остановка (без удаления данных):
docker compose logs -f api
docker compose down
```

**Порт 1420 зарезервирован за нативным Tauri dev launcher.** Preview на 1421 — только браузерная визуализация React: Ely.by OAuth, хранение учётных данных, установка и запуск Minecraft зависят от системного окружения и остаются нативными. Для проверки этих функций используйте `pnpm tauri dev`, а не браузерный preview. Сервер Purpur тоже отдельный процесс и не входит в этот Compose. Старый Compose для разработки backend можно продолжать использовать отдельно, но нельзя одновременно привязывать его API к порту 8080. Не запускайте `docker compose down -v`, если необходимо сохранить данные.

### Лаунчер

Лаунчер устанавливает управляемую игровую сборку, проверяет целостность файлов и использует **Ely.by OAuth 2.0 / Yggdrasil + authlib-injector**. Учётные данные хранятся в секретном хранилище ОС; пароль не сохраняется. Лаунчер не требует Luminants Backend для установки и входа в Ely.by.

Инструкция, локальный запуск и проверка: [`launcher/README.md`](launcher/README.md). **Реальные сквозные тесты Ely.by + Minecraft на Windows/Linux пока не подтверждены.**

### Backend

В [`backend/`](backend/) уже находится Go MVP с Docker Compose, миграциями, пятью режимами, REST/WebSocket-контрактами и документацией. Состояние разработки и ограничения описаны в [`backend/README.md`](backend/README.md) и [`backend/docs/architecture.md`](backend/docs/architecture.md).

Ключевые направления: авторизация Ely.by по challenge, временные сессии Luminants, виртуальное лобби, подбор 1v1, рейтинги по режимам, лидерборды, 30 последних матчей по каждому режиму, финализация и технические исходы.

**Ограничение MVP:** использование Ely.by `join`/`hasJoined` вне стандартного игрового подключения пока подтверждено только имитационными тестами; живой тест с Ely.by необходим до публичного запуска.

### Рейтинги

[Рейтинговый документ](assets/Luminants_Rating_System.md) задаёт пять независимых режимов: Vanilla End Game, Sumo, Boxing, UHC, Pot / NoDebuff. Начальное значение — **1000 Elo**, первые **10 матчей** в каждом режиме — калибровка. Тиры: Курсант → Дебютант → Аспирант → Претендент → Дуэлянт → Комбатант → Резонант → Радиант; Люминант — статус лидеров режима с 2000+ Elo. Значения K и форматы матчей подлежат тестированию.

## Разработка

Работайте из соответствующего каталога:

```sh
# Launcher
cd launcher
pnpm install --frozen-lockfile
pnpm test
pnpm build

# Fabric, с локальным JDK 25 для компиляции
cd ../fabric_mod
./gradlew clean test build
# Проверенная упаковка клиента в launcher и пересчёт SHA-512/размера/ревизии
./scripts/package_launcher.sh

# Backend (из корня репозитория)
cd backend
cp .env.example .env
# В .env задать индивидуальные POSTGRES_PASSWORD и SERVER_API_KEY
docker compose --env-file .env -f deployments/compose.yaml up -d --build
go test ./...
```

Подробные команды, требования и предостережения — в README каждого компонента. В репозитории нет настроенных CI workflow; тесты нужно запускать вручную до объединения изменений.

## Design system и инструкции для агентов

- [`luminants-design-kit/DESIGN.md`](luminants-design-kit/DESIGN.md) — общий дизайн-контракт для лаунчера, внутриигрового интерфейса, сайта и админки.
- [`luminants-design-kit/LAUNCHER.md`](luminants-design-kit/LAUNCHER.md) — детали композиции и состояний лаунчера.
- [`luminants-design-kit/INGAME.md`](luminants-design-kit/INGAME.md) — сетка, 3D-сцена, управление и HUD нативного клиента.
- [`luminants-design-kit/src/styles/luminants.tokens.css`](luminants-design-kit/src/styles/luminants.tokens.css) — канонические токены. Копия в `launcher/src/styles/` поддерживается синхронно.
- [`AGENTS.md`](AGENTS.md) — правила для кодовых агентов: выбор Skills **по каталогу и задаче**, границы изменений и проверки.

Локальные Agent Skills находятся в `launcher/.agents/skills/`, `backend/.agents/skills/` и `fabric_mod/.agents/skills/`; шесть навыков клиента закреплены в `fabric_mod/skills-lock.json`. Они не являются runtime-зависимостями приложения.

---

Luminants — независимый фанатский проект, не аффилированный с Mojang или Microsoft. Ely.by предоставляет альтернативную идентификацию, **не подтверждающую лицензию Minecraft**; соблюдение условий использования Minecraft требует отдельной проверки до публичного релиза.
