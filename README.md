# Luminants

**Luminants** — разрабатываемая фанатская соревновательная PvP-платформа для **Minecraft Java Edition** по принципу FACEIT: собственный лаунчер, аккаунт, виртуальное лобби, матчмейкинг, независимые рейтинги и матчевые серверы. Текущая целевая сборка лаунчера — **Minecraft Java Edition 26.2 / Fabric Loader 0.20.1 / Java 25**.

Экосистема использует **один визуальный язык**. Общая спецификация — [`luminants-design-kit/DESIGN.md`](luminants-design-kit/DESIGN.md), а детальные требования только к лаунчеру — [`LAUNCHER.md`](luminants-design-kit/LAUNCHER.md).

## Структура репозитория

| Каталог | Назначение |
| --- | --- |
| [`launcher/`](launcher/) | Десктопный лаунчер (Tauri 2, Rust, React, TypeScript) для Windows и Linux; установка Minecraft, проверка файлов, вход через Ely.by, запуск игры. |
| [`fabric_mod/`](fabric_mod/) | Нативное игровое лобби на Fabric/owo-ui (Java 25); рендеринг через Minecraft GUI, видеодекодер WebM и модель игрока. |
| [`backend/`](backend/) | Go MVP: HTTP API, Ely.by-проверка сессии, PostgreSQL, Redis, WebSocket, матчмейкинг, рейтинги, история, контракты игровых серверов. |
| [`luminants-design-kit/`](luminants-design-kit/) | Общие брендовые правила, цветовые и motion-токены для **всех** интерфейсов проекта; отдельная спецификация лаунчера. |
| [`temps/`](temps/) | Исходные React/SVG-анимации `LuminantsLoader`, `LoadingOverlay`, `LuminantsEndScreen`, тесты и референсы. |
| [`assets/`](assets/) | Логотип, арт, проектные документы и [рейтинговая система](assets/Luminants_Rating_System.md). |

**Пока отсутствуют:** подтверждённое игровое тестирование нативного Fabric UI, production Purpur Plugin и сквозная проверка реального PvP-матча. Наличие тестов и сборки Fabric-мода не означает, что интеграция с игрой уже проверена вручную.

## Архитектура

```text
Launcher (Ely.by OAuth / Yggdrasil) → Minecraft + native Fabric Mod
                                      │
                                HTTPS / WebSocket
                                      │
                          Luminants Backend (Go)
                                │           │
                           PostgreSQL     Redis
                                │
                       Internal Game API
                                │
                       Будущий Purpur Plugin
```

Лобби **не требует AFK Minecraft-сервера**: клиентский Fabric-мод поддерживает WebSocket-сессию из главного меню. Игровые серверы нужны для матчей. Backend рассчитывает Elo и сохраняет результаты; мод и UI не являются источником окончательных исходов.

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
- [`luminants-design-kit/src/styles/luminants.tokens.css`](luminants-design-kit/src/styles/luminants.tokens.css) — канонические токены. Копия в `launcher/src/styles/` поддерживается синхронно.
- [`AGENTS.md`](AGENTS.md) — правила для кодовых агентов: выбор Skills **по каталогу и задаче**, границы изменений и проверки.

Локальные Agent Skills уже находятся в `launcher/.agents/skills/` и `backend/.agents/skills/`; они не являются отдельными runtime-зависимостями приложения.

---

Luminants — независимый фанатский проект, не аффилированный с Mojang или Microsoft. Ely.by предоставляет альтернативную идентификацию, **не подтверждающую лицензию Minecraft**; соблюдение условий использования Minecraft требует отдельной проверки до публичного релиза.
