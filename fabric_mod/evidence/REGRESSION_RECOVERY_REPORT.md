# Luminants Fabric — regression recovery, performance and Superflat MVP

Дата проверки: 4 декабря 2026 г. Компонент: `fabric_mod/`, Minecraft **26.2**. Текущая ветка `main`. Игра, Luminants Launcher, Ely.by и реальное создание миров **не запускались**.

## Причины и исправления

| Регрессия | Причина | Исправленные компоненты |
| --- | --- | --- |
| Настройки открывались во время авторизации | `LobbySettings` записывал `selectedTab`, React восстанавливал его из первого snapshot; `hasShownLobby` устанавливался до завершения zoom | `LobbySettings.java`, `LobbyRuntime.java`, `NativeUiBridge.java`, `bridge.ts`, `startup.ts`, `main.tsx` |
| Основной интерфейс открывался раньше вступления | Логика `offlineUi` показывала вкладки до завершения первой сессии; флаг показа лобби зависел от начала cinematic | FSM `startup.ts`, `main.tsx`; React не разрешает навигацию до `ready`; повторное соединение сохраняет текущую вкладку |
| Настройки выглядели чёрной самостоятельной страницей, либо лобби оставалось под ними | `SettingsScreen` был вынесен из `LobbyShell` отдельной полноэкранной поверхностью; видимость видео отключалась по классу Settings; прежняя композиция с двумя колонками расходилась с reference | `main.tsx`, `settings.css`, `SettingsScreen.tsx`, `settings-primitives.tsx` |
| Видеофон останавливался на вкладке настроек | React передавал `paused=true` при выбранной SETTINGS, отключая WebM между страницами | `main.tsx`, `LobbyVideoBackground.tsx` (использован единый экземпляр) |
| Возможный дорогой raster во время cinematic zoom | `filter:blur(3px)` анимировался вместе с `transform` на 1080p-видеосцене | `video-background.css`: сохранены масштаб 1.00→1.08 и прежний тайминг ~950 мс, удалён анимированный blur |
| FIND MATCH был отключён | Кнопка не имела команды для нативной игры | `main.tsx`, `bridge.ts`, `NativeUiBridge.java`, `LobbyRuntime.java`, новый `TestWorldService.java`, `LuminantsClient.java`, `LuminantsScreen.java` |

До: `persisted selectedTab → settings standalone`, готовность лобби могла устанавливаться до окончания cinematic. После: `Mojang → WebM reveal → LoadingOverlay → подтверждение сессии и минимум времени заставки → выход LoadingOverlay → cinematic zoom → LobbyShell/Play`. Только успешное первое завершение cinematic ставит `hasShownLobby`. При восстановлении backend соединения заставка не проигрывается повторно, активная вкладка текущей сессии остаётся. Legacy `selectedTab` игнорируется, а параметры пользователя сохраняются.

Настройки являются контентом общей навигации и видеофона. На вкладке Settings отсутствуют SkinView3D, панель дисциплин, Elo-сводка и FIND MATCH. Shadcn/Radix `Slider`, `Tabs`, `Select`, `Switch`, `Button`, `AlertDialog` и `ScrollArea` сохранены, как и локальный draft, Apply/Cancel/Reset, проверка revision нативных Minecraft Options и подтверждение fullscreen.

## Снимки всех категорий

Скриншоты сняты из Vite/Playwright, 1280×720, с демонстрационными значениями Minecraft Options (они не читают параметры работающей игры):

- `fabric_mod/evidence/settings-general-1280.png` — «Общие»
- `fabric_mod/evidence/settings-controls-1280.png` — «Управление»
- `fabric_mod/evidence/settings-graphics-1280.png` — «Графика»
- `fabric_mod/evidence/settings-sound-1280.png` — «Звук»
- `fabric_mod/evidence/lobby-browser-after.png` — основное лобби

Композиция сопоставлена с `assets/settings.jpg` и `39b9e22:fabric_mod/evidence/settings-mvp-graphics-mocked-native-preview.png`. Восстановлены горизонтальные категории, одна вертикальная прокрутка, компактные строки, квадратные/малоскруглённые контроли, разнесённые label/value и панель действий. WebM виден по краям и существует в одном экземпляре.

## Производительность и сохранённые оптимизации

Подробная проверка трёх версий и ограничения измерений приведены в `fabric_mod/evidence/REGRESSION_RECOVERY_PERFORMANCE.md`. В **изолированном Chrome/Vite** до исправления (`5165775`) измерены RAF лобби P50/P95/P99 **50.0/133.3/233.4 мс**, после объединения страниц (`72a05ea`) **50.0/100.0/100.0 мс**. У старого reference `5f63d0b` canvas и видео не воспроизводились, поэтому его замеры несопоставимы.

Отдельный браузерный прогон с дополнительными отладочными счётчиками: **49.9/83.4/216.6 мс**, 3 long tasks/809 мс, 28 пропущенных из 76 видеокадров, 4 React commits за измерительный интервал, 647 WebGL draw calls, до 2 одновременно ожидающих RAF (включая тест), JS heap ~11.58 МБ, CDP TaskDuration ~1.731 с. В последнем полном прогоне Playwright (17/17) P50/P95/P99 лобби составили **33.4/66.7/183.4 мс**, 2 long tasks, 30/77 dropped/total video frames, 4 React commits, 685 WebGL draw calls. При отключённом видео и анимации скина — примерно **16.7/16.7/16.8 мс**. Вывод: на данном Chrome видеодекодирование/отрисовка WebM влияет на frame pacing. Это **не доказательство** устранения статтеров в MCEF; повторные прогоны имеют разброс. Нативные JNI, OSR frame latency, Java memory allocations и живой FPS Minecraft не измерялись.

Сохранены `FrameScheduler` SkinView3D с одним RAF/render owner, локальный `useSyncExternalStore` телеметрии, фиксированная частота `Minecraft Options` snapshot, native JCEF IPC с проверкой фрейма и revision, контроль CEF FPS без дополнительных mailbox/copy. Убрана только анимация дорогого blur. WebM остаётся стандартным вариантом 1920×1080/30 FPS, постер показывается при выключении видео, ошибке или до первого кадра.

Продукционная Vite сборка после исправлений: основной JS ~452.72 КБ (gzip ~145.91 КБ), SkinView3D chunk ~512.42 КБ (gzip ~130.17 КБ), CSS ~24.26 КБ (gzip ~6.03 КБ). Это **размеры бандла**, не объём выделений native.

## FIND MATCH: временный мир

При нажатии кнопки фронтенд блокирует следующие нажатия, размонтирует SkinView3D, ставит видео на паузу и показывает состояние подготовки. Команда `lobby.startTestWorld` передаёт только пустые `args` через прежний строго доверенный JCEF router; Java отклоняет любые входные параметры пути, названия, seed или команды. Нативный `TestWorldService` проверяет READY/CONNECTED, подтверждённый профиль и WebSocket, открытый лобби-экран, отсутствие мира и встроенного сервера, отсутствие временного fullscreen-подтверждения. Создание мира откладывается на два client tick и минимум 150 мс **после** успешного `callback.success` IPC, чтобы JS получил ответ до закрытия MCEF.

Каталог сохранения выбирается только Java: `luminants-test-<UUID>`, атомарный `Files.createDirectory`, до 16 попыток, без перезаписи и удаления существующих файлов. Minecraft 26.2 вызывается через штатный `WorldOpenFlows.createFreshLevel`: vanilla `WorldPresets.FLAT`, **Survival**, **Normal**, команды выключены, без hardcore, `WorldDataConfiguration.DEFAULT`, новый seed, генерация структур включена, бонусный сундук выключен. Открытие мира удаляет экран лобби и его ресурсы MCEF/JCEF; LobbyMusic останавливается при отсутствии LuminantsScreen. После штатного выхода из одиночного мира на TitleScreen возвращается новый LuminantsScreen с тем же `LobbyRuntime`. Действующая Ely.by-сессия не проверяется повторно только из-за смены экрана; переподключение выполняется штатной логикой при реальной потере связи.

Тестовые миры **не записываются** в backend, не создают матчей, рейтингов, истории, побед и поражений. Ошибка создания сохраняется в native snapshot и показывается после пересоздания Chromium. Если неудачное создание оставило пустой зарезервированный каталог, сервис не удаляет его автоматически.

## Проверки и ограничения

| Проверка | Результат |
| --- | --- |
| `cd fabric_mod/ui && pnpm build` | PASS, TypeScript и Vite |
| `cd fabric_mod/ui && pnpm test` | **25/25 PASS** (startup, IPC/smoke, FPS scheduler, WebM watchdog) |
| `pnpm exec playwright test e2e/settings.spec.ts` | **12/12 PASS**, категории и снимки |
| `pnpm exec playwright test e2e/world.spec.ts` | **4/4 PASS**, mock IPC и переход |
| `pnpm exec playwright test e2e/performance.spec.ts` | **1/1 PASS** изолированно, browser-only |
| `JAVA_HOME=../.local-toolchains/jdk-25.0.5.1+2 ./gradlew build --offline --no-daemon` | **BUILD SUCCESSFUL**, JDK 25, Minecraft 26.2 mapped classes |
| Java JUnit XML `build/test-results/test/TEST-*.xml` | **34/34 PASS**, 11 suites, без ошибок и пропусков |
| `git diff --check` | PASS |

Один общий Playwright-прогон остановил performance-сценарий при пересоздании execution context из-за live Vite reload; тот же сценарий повторно прошёл отдельно без изменений исходников. Не выполнены по условию запрета: запуск Minecraft/Launcher, реальный Ely.by, создание Superflat-мирa в игровой директории, измерение frame pacing внутри MCEF и фактический возврат из мира. Перед поставкой пользователям потребуется упаковать обновлённый Fabric JAR в Launcher с актуальной хеш-суммой/manifest и выполнить ручной end-to-end тест, соблюдая заданное ограничение на запуск.

Сохранены посторонние пользовательские изменения в `backend/` и неотслеживаемые `hub-preview-*.png`. Переписывания Git-истории и `push` не было.
