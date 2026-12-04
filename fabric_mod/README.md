# Luminants Lobby — Minecraft 26.2

Клиентский мод Fabric заменяет главное меню Minecraft на лобби Luminants. Реализованы нативная Java-авторизация, защищённый loopback-bridge, React UI через MCEF Modern, реальные данные Go backend и переподключение WebSocket.

## Сборка

Требуются Minecraft 26.2, JDK 25, Fabric Loader 0.20.1, Fabric API 0.161.0+26.2 и MCEF Modern 0.3.3+mc26.2.jcef146.0.10.

**Запуск и live-тест:** используйте Luminants Launcher и установленный через него Minecraft. Под Linux текущая стандартная игровая директория Launcher находится в `~/.local/share/cc.luminants.launcher/game/`. Launcher самостоятельно выбирает `game/runtime/java25/bin/java` (Temurin 25) и передаёт Ely.by-сессию. Эта Java входит в комплект JRE и не содержит `javac`; для **сборки** Fabric/Gradle потребуется установленный отдельно JDK 25. Не запускайте игровой профиль через PrismLauncher с подставленной учётной записью — это не проверяет передачу сессии из Luminants Launcher.

Из папки fabric_mod:

    pnpm --dir ui install --frozen-lockfile
    JAVA_HOME=/path/to/jdk25 ./gradlew build

Gradle упаковывает React UI, оптимизированное фоновое видео VP9/WebM (1920×1080, 30 FPS), статичный постер и музыку в клиентский JAR в build/libs/. MP4 больше не включён: встроенный MCEF воспроизводит WebM, а при ошибке показывает постер из той же сцены. Скриншоты сторонних игровых интерфейсов из assets/lobby.jpg и assets/settings.jpg остаются только локальными визуальными референсами и не входят в итоговый клиент. В Launcher JAR встроен как проверенный SHA-512 ресурс, а MCEF Modern скачивается как отдельный pinned Fabric-мод. После изменения кода Fabric/React необходимо заново упаковать JAR и обновить его SHA-512 в Launcher manifest, затем пересобрать Launcher.

Для атомарного обновления упаковки:

    JAVA_HOME=/path/to/jdk25 ./scripts/package_launcher.sh
    cd ../launcher/src-tauri
    cargo build --locked --bin luminants-launcher

В режиме разработки Launcher ожидает собственный Vite на `http://127.0.0.1:1420`: запустите из `launcher/` команду `pnpm dev` перед debug-бинарником, иначе Tauri может показать пустое окно. Для обычного пользователя предназначена release-сборка Launcher.

Для изолированного UI-превью:

    cd ui
    pnpm dev

Vite dev-превью не выполняет реальную авторизацию и не создаёт демо-матчи.

## Backend и сессия

Backend по умолчанию — http://127.0.0.1:8080 (только локальная разработка). Удалённому backend обязателен HTTPS: укажите JVM-свойство luminants.backend.url в среде запуска. Инструкция к локальному PostgreSQL/Redis/Go backend находится в ../backend/README.md.

Java отправляет текущий Ely.by игровой access token непосредственно в Ely.by session/join и затем передаёт backend только идентификатор одноразового challenge. Backend вызывает hasJoined. Лишь после подтверждённых WebSocket auth и HTTP /v1/me интерфейс переводится в READY. Access token Ely.by и токен backend не выходят в JavaScript и не сохраняются в настройках. Повторные подключения используют backend session resume; отзыв сессии требует новой проверки Ely.by.

Frontend получает только проверенный профиль, рейтинги, историю, лидерборды, настройки и состояния загрузки. Видеосервер и Purpur не используются. Кнопка FIND MATCH недоступна, вызовов queue.join из интерфейса нет. Скин загружается по Ely.by skin system непосредственно с клиента, без стороннего skin storage.

## Проверки

    JAVA_HOME=/path/to/jdk25 ./gradlew test
    cd ui && pnpm test && pnpm build
    cd ../backend && go test ./... && go vet ./...

После запуска локального backend можно отдельно проверить WebSocket challenge и отклонение недействительной сессии:

    node scripts/smoke_backend.mjs

После запуска настоящего Minecraft из Launcher, успешной Ely.by-проверки и подключения backend определите loopback-порт Java bridge (он случайный при каждом запуске) и запустите из fabric_mod:

    node scripts/smoke_live_lobby.mjs http://127.0.0.1:<port>

Этот тест проверяет `READY`, пять режимов, профиль, историю, лидерборд, реальный Ely.by-скин и отказ команд очереди. Последние выбранные вкладка и режим восстанавливаются. Тест не выводит игровые токены и никнеймы.

Для воспроизводимой проверки WebSocket resume временно остановите только сервис `luminants-api` на локальном Docker Compose, затем запустите его снова. В `/api/state` должно появиться `RECONNECTING`, затем `READY/CONNECTED` и `ratingsStatus: READY`. PostgreSQL/Redis при этом остаются запущенными.

Реальный прогон session/join + hasJoined требует действующей учётной записи Ely.by. Запуск в Minecraft требует графической среды и нативных компонентов MCEF. Непроверенные внешние интеграции остаются ограничениями до отдельного live-теста.

Центральная фигура рендерится библиотекой SkinView3D 3.4.2 с Ely.by-скином, вторым слоем, Classic/Slim, Idle и управлением камерой. При недоступности WebGL показывается статичная текстура лица. WebGL-контекст создаётся только на активной вкладке с доступным скином и освобождается при закрытии. Фоновая сцена — зацикленное WebM-видео, а не интерактивный мир с рендером блоков.

На первом тике после запуска Minecraft мод сохраняет громкость ванильной категории Music равной нулю. После завершения экрана Mojang и открытия лобби Minecraft SoundManager воспроизводит `lobby_bg_matchmaking.ogg` по кругу, в том числе пока идёт авторизация. Это перекодированная в Ogg Vorbis версия оригинального файла `assets/lobby_bg_matchmaking.mp3` (который фактически был AAC в контейнере M4A). Музыка управляется собственной настройкой Luminants и категорией Minecraft Master, поэтому выключенная ванильная музыка не заглушает трек мода. Воспроизведение прекращается при выходе из лобби и закрытии игры. Начальная заставка «АВТОРИЗАЦИЯ» остаётся на экране минимум четыре секунды после завершения её появления, даже при мгновенном подтверждении сессии.

Нынешний backend не отдаёт счёт раундов отдельным полем истории; интерфейс показывает реальные дату, соперника, итог, техническую причину и изменения Elo без выдуманного счёта.
