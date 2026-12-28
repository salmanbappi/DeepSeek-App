# Архитектура Android-слоя Antigravity (`app/`)

Модуль `app/` представляет собой нативный Android-хост (Native Host Shell) для среды **Antigravity v2.4+ (Android ARM64, Bionic + Glibc userspace, targetSdk 28 / minSdk 24)**. 

Хост отвечает за запуск и супервизию Go-ядра `language_server`, предоставление защищенного UI-контейнера на базе Chromium WebView, локальный HTTP-шлюз системных функций (System Gateway Server) и интеграцию с платформой Android (уведомления, энергосбережение, буфер обмена, хранилище, Shizuku/rish).

---

## 1. Общая архитектура компонентов

```mermaid
graph TD
    subgraph UI_Layer ["Слой представления (UI Layer)"]
        LDA["LauncherDarkActivity / LauncherLightActivity"] --> MA["MainActivity"]
        MA --> SC["SplashController (NativeSplashDotsView / Lazy WebView)"]
        MA --> WVH["WebViewHost (Chromium WebView)"]
        WVH --> AWVC["AgyWebViewClient (OAuth & Asset Interceptor)"]
        WVH --> AWCC["AgyWebChromeClient (Console, Files, Popups)"]
        WVH --> LAS["LocalAssetServer (Внутрипроцессная раздача files/web/)"]
        WVH --> AHI["AppHtmlInjector (Инжекция __APP_CONFIG__ и токенов)"]
    end

    subgraph Bridge_Layer ["Bridge & Security"]
        MA --> AB["AndroidBridge (JavascriptInterface 'Android')"]
        AB --> UB["UiBridge (onUiReady, fatal errors, desktop mode)"]
        AB --> TB["ThemeBridge (Синхронизация тем)"]
        AB --> EB["EngineBridge (Статус и параметры ядра)"]
        AB --> ECJ["EngineConfigJson (Сериализация конфигурации)"]
    end

    subgraph Core_Layer ["Фоновые сервисы и супервизия (Core Layer)"]
        CSS["CoreServerService (Foreground Service + WakeLock)"]
        CSS --> CPS["CoreProcessSupervisor (Управление жизненным циклом ядра)"]
        CPS --> CL["CoreLauncher (Установка фазы 1 и запуск процесса)"]
        CPS --> CRP["CoreReadyProbe (Зондирование http://127.0.0.1:port + tokenized URL)"]
        CPS --> OUW["OpenUrlWatcher (Перехват URL ядра и OAuth из stdout)"]
        CPS --> LS["Процесс DeepSeek Web CLI (Glibc / ARM64)"]
        CSS --> AGD["Фоновый демон dsh-daemon (CLI Task Engine, python3)"]
    end

    subgraph Gateway_Layer ["Системный шлюз (System Gateway)"]
        CSS --> SGS["SystemGatewayServer (HTTP Server на 127.0.0.1:45260 + Bearer Token)"]
        SGS --> GD["GatewayDispatcher"]
        GD --> NH["NotificationHandler (Каналы задач и алертов)"]
        GD --> BH["BrowserHandler (Открытие системного браузера)"]
        GD --> PH["PowerHandler (Управление частичными WakeLock)"]
        GD --> CH["ClipboardHandler (Чтение/запись системного буфера)"]
        GD --> DH["DeviceHandler (Батарея, сеть, вибро, тосты)"]
        GD --> EH["ExecHandler (Локальное выполнение команд и rish)"]
    end

    subgraph Platform_Layer ["Интеграция с Android"]
        AFP["AppFileProvider (${applicationId}.fileprovider)"]
        DCH["DocumentsContractHelper (Преобразование SAF в /storage/...)"]
        SHB["ShizukuBridge / RishExecutor (ADB Shell uid=2000)"]
        LIS["LauncherIconSwitcher (Динамическая смена иконки)"]
    end

    WVH -.->|JS Call| AB
    LS -.->|Stdout Stream| OUW
    AGD -.->|JSON over HTTP| SGS
    NH -.->|Android Notifications| Platform_Layer
    EH -.->|Elevated Shell| SHB
```

---

## 2. Ключевые подсистемы

### 2.1. Фоновые сервисы и управление ядром (`com.agy.core`)

Ядро системы (`language_server`) компилируется под Linux/Glibc и выполняется в окружении Android через кастомный загрузчик `libloader.so` с эмуляцией инструкций LSE (`liblse_compat.so`).

- **`CoreServerService`**: 
  - Запускается как `ForegroundService` с типом `dataSync` и кликабельной иконкой в трее (`ForegroundNotification` с `PendingIntent` на `MainActivity`).
  - Удерживает CPU WakeLock (`WakeLockHolder`) с флагом `PARTIAL_WAKE_LOCK` и проверкой `isHeld()`, гарантируя непрерывную работу агента при выключенном экране.
  - Управляет жизненным циклом супервизора ядра и HTTP Gateway; фоновый демон `dsh-daemon` (fallback `agy-daemon`) запускается через `$PREFIX/bin/python3` только после готовности ядра (`onCoreReady`) и пропускается, если `python3` не установлен.
- **`BootMetrics` & `BootStateStamp`**:
  - Собирает сквозную телеметрию запуска (`[boot_metrics]` от `MainActivity`/`CoreServerService` до `dsh_boot.mjs` и первой отрисовки WebView) и хранит составной маркер `noBackupFilesDir/boot_state.stamp` для мгновенного пропуска проверок на теплом старте.
- **`CoreEnvironment` & `DeviceProfile`**:
  - Определяет профиль устройства (ABI 32/64-бит, наличие ARMv8 crypto/atomics/LSE, семейство SoC, legacy ARMv8.0-ядра вроде Cortex-A53/A57, объем RAM) и выставляет `GODEBUG`, `NODE_OPTIONS`, `UV_THREADPOOL_SIZE`, `NODE_COMPILE_CACHE` (в `noBackupFilesDir`), `DSH_DEVICE_TIER` и политику фоновых sidecar-задач.
  - Метод `buildSafePath(...)` формирует `PATH` (`runtime/bin`, `$PREFIX/bin`, `/system/bin` и доступные каталоги из унаследованного `PATH`), отфильтровывая недоступные для поиска (`X_OK`) директории вроде `/system/xbin`, чтобы отсутствующие команды завершались `ENOENT`, а не `EACCES`.
- **`CoreLauncher`**:
  - Управляет установкой фазы 1 (`CoreInstaller`: ключ кэша по `manifestHash` и проверка `bin.js`, без лишней перераспаковки при обновлении APK; `TermuxPrefixRewriter` с маркером `length:mtime` для `bash`; `ShellBridgeInstaller` v4 с TLS-переменными) и запуском нативного процесса.
  - Содержит `killOrphanCoreProcesses()`: сканирует `/proc` и принудительно завершает (`SIGKILL`) зависшие orphan-процессы (`runtime/dsh` / `apps/cli/lib/bin.js` с `--profile`) от предыдущих сессий перед стартом.
- **`CoreProcessSupervisor`**:
  - Запускает ядро в выделенном рабочем потоке (`CoreServerThread`) с отдельным потоком `CoreStderrThread` для `core_stderr.log`.
  - Непрерывно стримит редактированный вывод в ротируемые логи `files/logs/core.log` (`1.5 МБ`) и `files/logs/core_stderr.log` (`512 КБ`) через `CoreLogWriter` и кольцевой буфер `LogRingBuffer`.
  - После открытия TCP-порта дожидается появления токенизированного URL в `OpenUrlWatcher.detectedWebUrl` (с таймаутом fallback 2000 мс), затем уведомляет `readyListener` и запускает фоновую доустановку `EnvInstaller`.
  - Реализует политику самовосстановления (`CoreRestartPolicy`) и фиксирует дампы падений в `CrashRecorder` (включая `MemoryInfo` и ротацию до 10 последних файлов).
- **`CoreReadyProbe` / `CoreUrl`**:
  - Выполняет зондирование локального HTTP-порта (`http://127.0.0.1:<port>`, `CoreUrl.baseUrl`) с учетом обнаруженного токенизированного URL от `dsh web`.
- **`OpenUrlWatcher`**:
  - Перехватывает URL локального веб-сервера (`dsh web:` / `http://127.0.0.1:<port>`) в `CoreRuntimeState.detectedWebUrl` (не перебивая его посторонними localhost-ссылками) и внешние OAuth-ссылки для открытия в браузере.

### 2.2. WebView, UI и загрузка приложения (`com.dsh.ui`)

- **Двухфазная схема запуска (Splash & Ready Flow)**:
  1. `MainActivity` включает `FLAG_HARDWARE_ACCELERATED` и стартует с нативным Canvas-экраном (`NativeSplashDotsView`), не создавая второй `WebView` для анимации трех точек. Оверлейный `WebView` создается лениво только при ошибках/перезапуске и уничтожается после скрытия.
  2. `SplashController` отслеживает `splashWatchdog` (отменяется при `dismissSplash()` и `onDestroy()`), а `AgyWebViewClient` хранит `mainFrameError`, предотвращая преждевременное скрытие сплэша при ошибках загрузки.
  3. `WebViewFactory` и `WebSettingsFactory` используют `AgyWebView` с `LAYER_TYPE_NONE` и отключенным `setOffscreenPreRaster(false)`.
  4. На доверенных origin (`TrustedCoreOrigin`) `AgyWebViewClient` инжектирует обработчик вставки изображений из буфера/IME (`ClipboardImageReader` + `window.__agPasteImage`), а `NetworkMonitor.RecoveryListener` уведомляет `MainActivity.notifyNetworkOnline()` при восстановлении сети.
- **`AppHtmlInjector`**:
  - Внедряет в `<head>` веб-бандла строгую директиву Content-Security-Policy (CSP), `__APP_CONFIG__`, `__AG_ENDPOINTS__`, CSRF-метаданные и одноразовый `blobBridgeToken`.
- **Файловый пикер и загрузки (`FileDownloader`)**:
  - Обрабатывает загрузки обычных файлов и Base64 Blobs (`saveBlob`), сбрасывая ожидающие blob-данные во временный файл при запросе разрешений (`clearPendingTask()` и `pruneStalePendingBlobsAsync()` при завершении активити).

### 2.3. Системный шлюз (`com.dsh.gateway`)

Встроенный HTTP-сервер (`SystemGatewayServer`), слушающий на `127.0.0.1:45260` (порт берется из `BuildConfig.GATEWAY_PORT`, fallback `+1`), с пулом из 6 потоков. Порт и случайный per-boot токен (`0600`) сохраняются в `files/logs/gateway.port` и `files/logs/gateway.token`; запросы авторизуются в constant-time по заголовкам `Authorization: Bearer`, `X-DSH-Token` или `X-AGY-Token` (ответы `400`/`401`/`404`/`413`).

Шлюз обеспечивает мост между окружением Linux (`dsh-notify`, `dsh-daemon`) и нативными Android API:

| Команда | Обработчик | Описание |
| :--- | :--- | :--- |
| `notify` | `NotificationHandler` | Публикация (`BigTextStyle`, кликабельный `PendingIntent` на `MainActivity`), `postAgentAlert` и отмена уведомлений в каналах `dsh_tasks` и `dsh_alerts`. |
| `open_url` | `BrowserHandler` | Открытие внешних ссылок и системных документов через `UriDispatcher`. |
| `wakelock` | `PowerHandler` | Захват и освобождение именованных частичных WakeLock'ов для длительных скриптов. |
| `clipboard` / `clipboard_set` | `ClipboardHandler` | Асинхронное чтение и запись в системный буфер обмена на UI-потоке. |
| `system_info` | `DeviceHandler` | Сбор телеметрии: уровень заряда батареи, статус зарядки, тип сети, свободная память и диск. |
| `vibrate` | `DeviceHandler` | Тактильный отклик (Haptic Feedback) заданной длительности. |
| `toast` | `DeviceHandler` | Отображение нативных всплывающих сообщений (Toast). |
| `exec` | `ExecHandler` | Выполнение команд с ограничением параллелизма (`Semaphore(2)`), зажатием таймаута `100..300000` мс, лимитом вывода 256 КБ, `destroyForcibly()`, `TMPDIR`/`GIT_*_NOSYSTEM=1` и префлайтом `RishLocator.hasDex()` для `rish`. |
| `/gateway/status` | `SystemGatewayServer` | Проверка состояния шлюза (health check). |
| `/gateway/logs` | `SystemGatewayServer` | Чтение последних строк системного лога из кольцевого буфера памяти. |
| `/gateway/commands` | `SystemGatewayServer` | История выполненных шлюзом команд и их статусов. |
| `/gateway/crash` | `SystemGatewayServer` | Диагностический снимок последнего падения ядра. |

### 2.4. Безопасность и JavaScript Bridge (`com.agy.bridge`)

Класс `AndroidBridge` предоставляет минимальный, жестко изолированный интерфейс для фронтенда (`@JavascriptInterface`).

- **Защита от сторонних фреймов:** Опасные операции (`onUiReady`, `onUiError`, `saveBlob`) требуют передачи криптографического токена `blobBridgeToken`, известного только доверенному верхнеуровневому документу. Сравнение токенов производится через `MessageDigest.isEqual` во избежание timing-атак.
- **Изоляция:** Из интерфейса `AndroidBridge` исключен доступ к выполнению шелла, отправке произвольных нотификаций и прямому доступу к Shizuku. Все привилегированные операции вынесены в локальный шлюз `SystemGatewayServer`.

### 2.5. Динамические иконки и темы (`com.agy.theme`)

- **Архитектурный паттерн Duolingo-style Launcher:**
  Вместо `activity-alias` в манифесте объявлены два реальных Activity:
  - `LauncherDarkActivity extends MainActivity` (тема `@style/SplashThemeDark`)
  - `LauncherLightActivity extends MainActivity` (тема `@style/SplashThemeLight`)
  Это необходимо для того, чтобы системный Window Splash на Android 12+ (API 31) отображал правильный цвет фона и логотип в соответствии с выбранной темой приложения, а не системной темой дня/ночи.
- **`LauncherIconSwitcher`**:
  Переключает включенное состояние (`setComponentEnabledSetting`) между активностями с флагом `DONT_KILL_APP` строго в момент ухода приложения в фон (`onStop`), предотвращая сброс сессии пользователя.

---

## 3. Результаты аудита и рекомендации

### 3.1. Утечки памяти (Memory Leaks)
1. **Утечка `MainActivity` через `UiBridge` (ИСПРАВЛЕНО):** В `MainActivity.onDestroy()` добавлен вызов `androidBridge.setActivity(null)`. В `UiBridge` и `AndroidBridge` ссылки на `MainActivity` заменены на `WeakReference<MainActivity>`, что предотвращает утечку активити при смене ориентации и пересоздании.
2. **Утечка WebView в `PopupWindowHandler` (ИСПРАВЛЕНО):** При срабатывании `window.open` после передачи URL во внешний браузер через `oauth.openInBrowser()` вызывается `popup.destroy()`, освобождая нативные ресурсы WebView всплывающего окна.
3. **Статическая ссылка на Base64 в `FileDownloader`:** Поле `private static DownloadTask pendingTask` удерживает до 64 МБ Base64 данных при ожидании диалога разрешений. Если пользователь нажимает "Отмена", память не освобождается.
   - *Рекомендация:* Сохранять временный файл на диск вместо удержания строки в памяти, либо сбрасывать задачу по таймауту.
4. **Накопление объектов `WakeLock` в `PowerHandler` (ИСПРАВЛЕНО):** Реализована автоматическая очистка неактивных или отпущенных блокировок (`!lock.isHeld()`) через метод `cleanupUnheld()`, а также удаление блокировок из `ConcurrentHashMap` при проверке `status` и после `acquire`, что устраняет утечку памяти при истечении таймаута (`timeout_ms`).
5. **Защита от OOM в `SystemGatewayServer` (ИСПРАВЛЕНО):** В методе `readHeaderLine` добавлен лимит максимальной длины строки заголовка (8192 байта), предотвращающий DoS/OOM при отправке бесконечных заголовков.

### 3.2. Мертвый код (Dead Code)
Следующие классы удалены из проекта (не использовались ни одним компонентом):
- `com.agy.bridge.ShellBridge` (удален)
- `com.agy.bridge.ExternalUrlBridge` (удален)
- `com.agy.bridge.NotificationBridge` (удален)
- `com.agy.install.ChmodRunner` (удален)
- `com.agy.oauth.AuthReloader` (удален)
- `com.agy.oauth.AuthTokenPoller` (удален)
- `com.agy.ui.lifecycle.DeepLinkForwarder` (удален)
- `com.agy.ui.splash.SplashLoadingHtml` (удален)
- `com.agy.util.LoopbackHost` (удален)
- `com.agy.util.PackageInspector` (удален)

### 3.3. Костыли с путями и IPC
- **Интеграция `ExecHandler` с `rish` (ИСПРАВЛЕНО):** В `ExecHandler` реализован автоматический поиск пути к бинарнику `rish` (проверка `$PREFIX/bin/rish`, `files/runtime/bin/rish`), обязательная передача `RISH_APPLICATION_ID` (`context.getPackageName()`) для авторизации Shizuku и сброс потенциально конфликтующего `LD_LIBRARY_PATH`.
- **Хардкод `/storage/emulated/0/` (ИСПРАВЛЕНО):** В `DocumentsContractHelper` и `LogExporter` жестко прописанный путь первичного пользователя заменен на `Environment.getExternalStorageDirectory().getAbsolutePath()`, гарантируя корректную работу в рабочих профилях (Work Profile) и для мультипользовательских окружений (`/storage/emulated/<userId>/`).
- **Уязвимость `AppFileProvider` (ИСПРАВЛЕНО):** В `getFileForUri` добавлена проверка канонического пути (`file.getCanonicalPath()`) против разрешенных каталогов песочницы (`filesDir`, `cacheDir`, `dataDir`, `getExternalStorageDirectory()`, `getExternalFilesDir()`), защищающая от атак типа Path Traversal (`../`).
