# NekoBoxForAndroid — Бэклог находок и улучшений (декабрь 2026)

Сводный список всех находок из технического аудита (28 субагентов, 303 находки), актуальный после завершения веток `fix/p0-hardening-and-modernization` и `feat/core-v1.14-and-battery-4x`.

---

## 0. Уже выполнено (для контекста)

- **Ветка `fix/p0-hardening-and-modernization` (9 коммитов):**
  - SnakeYAML `2.3` + `SafeConstructor` / `LoaderOptions` лимиты; лимит `zlibDecompress` + `Inflater.end()` + валидация deep-link подписок.
  - Удаление загрузки `ca.pem` с внешнего хранилища и `//go:linkname crypto/x509.systemRoots`; закрытие Zip Slip в `libcore/io.go` и path traversal в `AssetsActivity.kt`.
  - Fail-closed `strictSocks5`, IPv6 sinkhole + `route.rules` reject rule при `IPv6Mode.DISABLE`, проверка возврата `VpnService.protect(fd)`.
  - 16 KB ELF page alignment (NDK `28.2.13676358`, `-androidapi 24`, `-Wl,-z,max-page-size=16384`, динамический `useLegacyPackaging`, `llvm-readelf` + `zipalign -c -P 16`).
  - AGP `8.10.1`, Gradle `8.11.1`, `compileSdk`/`targetSdk = 36`, `minSdk = 24`, удаление мёртвых зависимостей (`Roomigrant`, `guava`, `navigation-*-ktx`), `nonTransitiveRClass`, `ci.yml`, `upload-artifact@v4`.
  - Android 14–16 FGS compliance (`ProxyService` -> `specialUse`, `VpnService` -> `systemExempted|specialUse` fallback, удаление FGS с `TileService`, `CATEGORY_CONNECTIVITY`, синхронный `startForeground()`).
  - Исправление `BaseService` (`connectingJob`, `reload()` return, `ProxyService.onDestroy`, `Binder.callbackIdMap`), `ProxyInstance.closeAsync()`, `TrafficLooper` busy-spin, `onPageSelected`, `Dialogs.tryToShow()`, `KeyValuePair` UTF-8, `SingBoxOptionsUtil`, `RouteFragment` drag-up, `TypeMap` `shadowtls`, `SubscriptionUpdater`, Clash/TUIC парсеры и батч-вставка профилей.
- **Ветка `feat/core-v1.14-and-battery-4x` (7 коммитов):**
  - Переезд с архивного форка `MatsuriDayo/sing-box` на ванильный upstream **`github.com/sagernet/sing-box v1.14.9`** (Go 1.27.4), схема конфига v1.14.9 (типизированные DNS-серверы, `default_domain_resolver`, rule actions `sniff`/`resolve`/`predefined`, `tun.address`, `endpoints[]` для WireGuard), удаление `protocol/tor`, однократное кэширование `geoip.db`, lock-free `boxapi` и `QueryStatsBatch`.
  - 3-слойный бенчмарк батареи (`scripts/battery_bench.py`, `libcore/battery_bench_test.go`, `BatteryBenchmarkTest.kt`) и **снижение энергопотребления в 5.34×** (`40.52 mW → 7.59 mW`): пауза `TrafficLooper` в Doze/screen-off + `box.sleep()`/`wake()`, zero-delta подавление уведомлений и 2с коалесинг, дельта-Binder, ленивый `Libcore` в UI, TUN `MIXED` по умолчанию, lock-free read-through кэш `RoomPreferenceDataStore` + Room WAL, `GOMEMLIMIT`/`GOGC`.

---

## Блок A — Быстрые и заметные фиксы багов (P1a, высокий эффект / низкий риск)

### UI и жизненный цикл экранов
- [ ] **Сломанная анимация остановки `ServiceButton`:** в `app/src/main/java/io/nekohasekai/sagernet/ui/MainActivity.kt` (~365–367) `DataStore.serviceState` мутируется *до* передачи `previousState` в `ServiceButton`, из-за чего анимация перехода в «Остановлено» никогда не проигрывается.
- [ ] **Потеря пароля Trojan и dirty-флага при повороте экрана:** в `ProfileSettingsActivity.kt` (~102) и `StandardV2RaySettingsActivity.kt` (~55–63) `init()` и подписка на `profileCacheStore` вызываются только при `savedInstanceState == null`.
- [ ] **Потеря несохранённых правок при закрытии крестиком `X`** в редакторах профилей/групп/маршрутов (нет диалога подтверждения выхода).
- [ ] **Сломанный контраст в тёмных темах:**
  - В теме `Theme.SagerNet.Black` в `ConfigEditActivity` (`app/src/main/java/moe/matsuri/nb4a/ui/ExtendedKeyboard.kt:94`) белый текст рисуется на белом фоне (контраст 1:1 — клавиши невидимы).
  - В `SimpleMenuPreference.kt:74` в тёмной теме выбранный пункт подсвечивается пастельным светлым цветом (`colorMaterial100`) под светлым текстом.
  - В JSON-клавиатуре `ExtendedKeyboard` отсутствуют `[` и `]`, сломан скроллер.
  - Цвет пинга `#4CAF50` на белом фоне не проходит WCAG AA (`2.78:1`), любая задержка (даже 4000 мс) красится одинаково зелёным — нужен 3-уровневый контрастный бейдж (`<150ms / 150–400ms / >400ms`).
- [ ] **Смена цвета темы перезапускает VPN** в глобальных настройках — отвязать смену UI-темы от `needReload()`.
- [ ] **QR-сканер теряет результат импорта:** `ScannerActivity.kt` (~118–153) вызывает `finish()` *до* завершения асинхронного импорта и глотает уведомление об ошибке/успехе.
- [ ] **Падение экспорта бэкапа в локалях со слешем `/` в дате:** `BackupFragment.kt` использует `Date.toLocaleString()` в имени файла — заменить на ISO-8601 (`yyyy-MM-dd_HH-mm-ss`).

### Парсеры, сериализация и подписки
- [ ] **Гонка в `AbstractBean.equals()` / `hashCode()`:** `app/src/main/java/io/nekohasekai/sagernet/fmt/AbstractBean.java` (~119–140) мутирует `transient serializeWithoutName = true` на живом объекте во время Kryo-сериализации — опасно при параллельной записи.
- [ ] **Регрессия сохранения пользовательских переопределений при обновлении подписки** (коммит `01bf49f`): обновление подписки сбрасывает uTLS, ECH, Hysteria bandwidth, `allowInsecure`, сохраняя только raw JSON.
- [ ] **Баги парсинга URI:**
  - `V2RayFmt.kt`: обрезает пароли, содержащие `:`, и пишет `packetEncoding=packetaddr` при парсинге `"packet"`.
  - `SOCKSFmt.kt`: портит `username` при пустом пароле.
  - `HysteriaFmt.kt` (`hopPortsToSingboxList`, ~359–368): теряет одиночные порты в строках вида `443,20000-30000`.
- [ ] **Нестандартные заголовки подписок:** добавить поддержку `Profile-Update-Interval`, `Profile-Web-Page-Url`, `sing-box://`.

### Локализация и доступность (a11y)
- [ ] **Чистка недопереведённых локалей:** `generateLocaleConfig = true` выставляет 9 заброшенных локалей с покрытием 1.7%–21.7% (`it`, `nl`, `ko`, `pt-rBR`, `de`, `zh-rHK`, `ja`, `be`, `in`) — ограничить `resourceConfigurations` реально поддерживаемыми языками.
- [ ] **Чистка `values-ru/strings.xml`:** удалить 55 попавших туда системных ключей AndroidX (`abc_*`, `bottomsheet_*`) и доперевести 51 недостающую строку приложения.
- [ ] **RTL и a11y:** заменить 31 физический атрибут `Left`/`Right` на `Start`/`End`, увеличить кнопки `< 48dp` (36dp в редакторе), добавить `contentDescription` в 10 элементов, починить TV D-pad фокус.

---

## Блок B — Оставшаяся производительность, память и сеть (P1b)

### UI-поток и рендеринг
- [ ] **`QRCodeDialog.kt` (~47–96):** заменить ~1.33 млн вызовов `Bitmap.setPixel(x, y)` на Main-потоке на `IntArray` + единичный `Bitmap.setPixels()` в `Dispatchers.Default` (ускорение >50×).
- [ ] **`AppManagerActivity.kt` (~67–84):** `val icon: Drawable get() = appInfo.loadIcon(pm)` декодирует иконки APK синхронно на главном потоке при каждом бинде; перевести на асинхронную загрузку + `LruCache`, а клик по чекбоксу перевести с полной перезаписи списка и `notifyDataSetChanged()` на батч-сохранение и точечный `notifyItemChanged()`.
- [ ] **Список профилей (`ConfigurationFragment.kt` ~1619–1667, `layout_profile.xml`):**
  - Заменить `GlobalScope`-корутины в `onBindViewHolder` (2 SQLite-запроса на карточку без отмены при ресайклинге) на предзагруженный state + `DiffUtil` вместо `notifyDataSetChanged()`.
  - Уменьшить `offscreenPageLimit = 2` (сейчас 5 вкладок в памяти).
  - Сплющить 6-уровневую вложенность `LinearLayout` с весами в `layout_profile.xml` в плоский `ConstraintLayout`.
  - В `FixedLinearLayoutManager.scrollVerticallyBy()` (`ktx/Layouts.kt:26-53`) убрать аллокации 2 `Rect` на каждом кадре скролла.
- [ ] **`BaseService.canReloadSelector()` (`BaseService.kt:211-220`):** собирает полный временный конфиг (`tmpBox.buildConfigTmp()`) синхронно на Main-потоке — вынести или сравнивать `selectorGroupId` напрямую без полной сборки JSON.
- [ ] **`SingBoxOptionSerializer` (`SingBoxOptions.java:69-96`):** создаёт анонимную `TypeAdapterFactory` на каждый вложенный узел и перегоняет JSON в 4–5 проходов — заменить на прямой потоковый сериализатор.
- [ ] **Массовое удаление профилей (`GroupManager.rearrange`):** при удалении `K` профилей делает `O(K*N)` перезаписей таблицы — перевести на единую транзакцию.
- [ ] **Отменяемый массовый URL-тест (`TestInstance.kt:20-53`):** заменить неотменяемый `suspendCoroutine` на `suspendCancellableCoroutine` с закрытием `box` при отмене, вынести тесты из `Dispatchers.Default` в `Dispatchers.IO`.
- [ ] **Logcat (`LogcatFragment.kt`):** читает 50 КБ синхронно и может резать UTF-8 посередине символа; перевести на потоковое чтение с поиском и фильтрами уровней.

### Память, батарея и сеть
- [ ] **Убрать глобальный `android:largeHeap="true"`** из `AndroidManifest.xml:62` (высокий риск убийства `:bg` по Android 17 `REASON_MEMORY_LIMITER`).
- [ ] **Убрать бессрочный `PARTIAL_WAKE_LOCK`** (`@SuppressLint("WakelockTimeout")` в `VpnService.kt` / `ProxyService.kt`) или ограничить/предупредить пользователя о расходе батареи.
- [ ] **Реальный `DefaultInterfaceMonitor` и `NetworkInterfaces()` в `libcore`:** сейчас используется синтетический `defaultAndroidInterface` в `libcore/interface_monitor.go` и `UsePlatformNetworkInterfaces() = false` в `libcore/platform_box.go`. Подключение реальных коллбеков `ConnectivityManager` (имя/индекс интерфейса, `isExpensive`, `isConstrained`, адреса интерфейсов) включит автоматический `Router.ResetNetwork()` при Wi-Fi ↔ 5G и мобильные правила sing-box 1.14 (`network_type`, `network_is_expensive`, `network_is_constrained`).
- [ ] **`VpnService.kt` модернизация (API 33+):**
  - Использовать `VpnService.Builder.excludeRoute(IpPrefix)` вместо 156 статических IPv4 CIDR в `arrays.xml` (где к тому же вырезаны из VPN публичные сети `112.124.47.0/24` и `114.114.114.0/24`).
  - Парсить `tunOptionsJson` как единый источник правды (устранить рассинхрон `/30` в `VpnService` vs `/28` в `ConfigBuilder`).
  - Учитывать `isAlwaysOn` / `isLockdownEnabled` и Android 15–16 Private Space.
- [ ] **Дефолтный `directDns` и DNS в цепочках:**
  - `DataStore.directDns` по умолчанию `https://223.5.5.5/dns-query` (Alibaba DNS) — пересмотреть нейтральный дефолт (например `local` или настраиваемый по региону).
  - В цепочках прокси (`ChainBean`) домен выходного узла резолвится через локальный DNS — резолвить только входной узел напрямую.
- [ ] **Размер APK и R8:**
  - Заменить `okhttp:4.12.0` (используется в основном ради `HttpUrl`) или убрать лишние либы (`ini4j`, `material-about-library`, 733 КБ устаревший `yacd.zip`, 188 КБ растровых PNG иконок лаунчера).
  - После ухода от рефлексии `PreferenceBinding` убрать глобальные `-keep class io.nekohasekai.sagernet.**` и `-keep class moe.matsuri.nb4a.**` из `app/proguard-rules.pro`, разблокировав реальный R8-шринкинг.

---

## Блок C — Современные протоколы 2025–2026 и возможности `sing-box v1.14.9` (P1c)

Ядро уже обновлено до `sing-box v1.14.9`, поэтому серверная/клиентская база готова для включения новых фич в UI и `ConfigBuilder.kt`:

- [ ] **Бинарные `.srs` Rule-Sets (v3/v4) и Rule-Set Manager:** сейчас UI (`AssetsActivity.kt`) прибит к `.db`, а `geoip.db`/`geosite.db` эмулируются через `inline` rule-set. Добавить нативный менеджер `.srs` (автообновление, пресеты РФ/Китай/Иран/AdBlock/LAN), снизив RAM и время старта.
- [ ] **XHTTP (SplitHTTP):** поддержка транспорта Xray-core 2025–2026 (сейчас `StandardV2RayBean.java:124-146` молча теряет `host`/`path` при импорте `type=xhttp`).
- [ ] **Постквантовый TLS / REALITY (`X25519MLKEM768`) и VLESS Encryption + `spiderX`:** развести перегруженное поле `encryption` в `VMessBean` (сейчас используется под VLESS `flow`), добавить `spiderX` и PQ-настройки.
- [ ] **Полноценный ECH:** добавить поддержку `query_server_name` (sing-box 1.13+), парсинг/экспорт `ech=` в URI, ECH для QUIC (Hysteria2/TUIC) и AnyTLS; убрать резолв ECH-ключей по открытому системному DNS в `libcore/ech/ech.go`.
- [ ] **TLS Fragment / Record Fragment и Pinning:** пробросить `tls_fragment`, `tls_fragment_fallback_delay`, `tls_record_fragment` (уже есть в `sing-box v1.14.9` `route-options`) в UI и конфиг; реализовать `pinSHA256` для Hysteria2 (`HysteriaFmt.kt:98-100`).
- [ ] **AnyTLS:** добавить параметры пула сессий (`idle_session_check_interval`, `idle_session_timeout`, `min_idle_session`), починить учёт `globalAllowInsecure` и `forceResolve`.
- [ ] **Hysteria 2 / WireGuard / Новые протоколы v1.14.9:**
  - Встроенный **NaiveProxy** (`with_naive_outbound` в sing-box 1.13+) вместо внешнего APK-плагина.
  - **URLTest-группы** (уже скомпилированы в `box_include.go`, нужен только UI-выбор).
  - **Tailscale** (`with_tailscale`), **Direct**-профиль, multi-peer WireGuard, удаление мёртвых `TrojanGoBean` / `NekoBean` / TUIC v4.
  - Использование кэша DNS `experimental.cache_file` (`store_dns: true`) для главного VPN-инстанса (с отдельным путём, не конфликтующим с `TestInstance`) и `evaluate`/`match_response` в DNS-правилах.
- [ ] **Автогенерация `SingBoxOptions`:** починить/заменить сломанный 4644-строчный `SingBoxOptions.java` на чистые `@Serializable` Kotlin-модели (`kotlinx.serialization`) под схему sing-box 1.14.

---

## Блок D — Архитектура, слой данных и подготовка к Android 17 (P2a)

- [ ] **Уход от 17 разреженных Kryo-колонок в Room:** перевести `ProxyEntity` на нормализованный JSON/Protobuf (`kotlinx.serialization`) с одноразовой миграцией `LegacyKryoImporter`; убрать `TempDatabase` и рефлексию `PreferenceBinding`.
- [ ] **Убрать `allowMainThreadQueries()` и ~161 неуправляемый вызов `GlobalScope`:** перевести Room/UI на `ViewModel` + `StateFlow` + lifecycle-aware `viewModelScope`/`lifecycleScope`.
- [ ] **Рефакторинг 4 God-файлов (~25% кодовой базы):** разбить `ConfigurationFragment.kt` (1742 LOC), `RawUpdater.kt` (810 LOC), `ConfigBuilder.kt` (760+ LOC), `SingBoxOptions.java` (4700+ LOC) на модульные компоненты с golden-тестами.
- [ ] **Подготовка к Android 17 (API 37) и AGP 9:**
  - Runtime-разрешение `ACCESS_LOCAL_NETWORK` для Allow LAN и локальных подсетей.
  - Адаптивные layout-ресурсы (`sw600dp`/`w600dp`) для планшетов, складных экранов и split-screen (API 36–37 убирают opt-out ресайза).
  - Переход на AGP 9.x + Gradle 9.x + `libs.versions.toml` + KSP2.
- [ ] **Регистрация ключей под Google Android Developer Verification** (глобальный запуск sideloading verification с января 2027) и согласование подписи для GitHub / F-Droid релизов.

---

## Блок E — UI/UX и дизайн-система (P2b)

- [ ] **Material 3 (Expressive) + Dynamic Color (Monet):** заменить 42 статичные темы в `themes.xml` (MDC 1.8.0) на M3 + честный AMOLED Black + `values-night` + `<monochrome>` слой адаптивной иконки (Android 13+).
- [ ] **Новый главный экран (Dashboard) и Empty State:**
  - Кнопка подключения, активный сервер + пинг, быстрый переключатель режима (`Rule / Global / Direct`), подсказка на первом запуске («Импорт из буфера / QR / Подписка»).
  - Адаптивная навигация (`NavigationBar` на телефоне, `NavigationRail` на планшете/TV) вместо Drawer 2019 года.
- [ ] **Улучшение экранов:**
  - **Профили:** неблокирующий верхний progress-баннер URL-теста с `X / N` и отменой, живое обновление задержек, чип протокола, меню действий вместо открытой кнопки Delete, устойчивый поиск без потери фокуса и порядка.
  - **Группы/подписки:** progress-бар квоты трафика, бейдж срока действия, относительное время обновления (`5 мин назад`), баннер последней ошибки с Retry, единая точка импорта.
  - **Роутинг:** переведённые поля с валидацией и примерами (`route_preferences.xml`), актуализация списка приложений 2018 года (`proxy_packagename.txt`), встроенный **Route Match Tester** («куда пойдёт `example.com`?»).
  - **Настройки:** группировка по категориям + строка поиска + явный переключатель **Базовый / Экспертный** (вместо китайской пасхалки `"喵要打开隐藏功能"` в `NaiveSettingsActivity.kt:60-65`), предупреждения перед `globalAllowInsecure` и `Allow LAN`.
  - **Инспектор и сканер:** нативный инспектор соединений/правил вместо YACD 2023 в WebView; замена устаревшего `zxing-lite:2.1.1` (2021) на CameraX + MLKit/ZXing-cpp + `PhotoPicker`; шифрованный AES-256-GCM JSON/ZIP бэкап + WebDAV.

---

## Блок F — Осознанно пропущенные пункты P0 (зафиксировано, чтобы не забыть)

Эти 7 пунктов из исходного P0-списка были осознанно оставлены без изменений по решению владельца проекта:
1. **`#2` `release.keystore` в Git / `signingConfig`:** ключ закоммичен в публичный репозиторий и используется для debug-сборок.
2. **`#3` Логирование секретов в релизе:** `ProxyInstance.kt` пишет полный JSON-конфиг в `neko.log`, `CrashHandler.kt` дампит `PublicDatabase`, `cache_paths.xml` открывает `cacheDir`.
3. **`#4` Облачный бэкап:** `allowBackup="true"` + `backup_rules.xml` без `clientSideEncryption`; временные файлы бэкапа в `cacheDir`.
4. **`#7` Exported шорткаты и `BootReceiver`:** `Quick*Shortcut` оставлены `exported="true"` намеренно для управления из внешних приложений.
5. **`#8` Clash API / WebView / cleartext:** `127.0.0.1:9090` без `secret`, `WebviewFragment` и глобальный `cleartextTrafficPermitted="true"`.
6. **`#10` Подписи плагинов / маскирование паролей / буфер обмена:** нет проверки подписи APK плагинов в `Plugins.kt`, открытые приватные ключи в UI (`ssh_preferences.xml`), нет флага `EXTRA_IS_SENSITIVE` для буфера обмена.
7. **`#15` Predictive Back и Edge-to-Edge на Android 16 (API 36):** 5 Activity на deprecated `onBackPressed()` (`ProfileSettings`, `ConfigEdit`, `GroupSettings`, `RouteSettings`, `Assets`) и частичный костыль инсетов в `ThemedActivity.kt`. *(Стоит вернуться к этому при реальном тестировании на Android 16, так как `onBackPressed()` на `targetSdk 36` перестаёт вызываться при жесте «Назад».)*
