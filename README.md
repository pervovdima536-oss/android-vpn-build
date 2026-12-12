# VPN Aggregator — Android (VpnService + Xray-core / libv2ray)

Лёгкое Android VPN-приложение (Kotlin) на базе **VpnService** и **Xray-core (libv2ray)**.  
Подключается к подписке вашего сервиса, парсит узлы (`vless/vmess/trojan/ss`), поднимает TUN-туннель и стабильно удерживает соединение (без автоперезапусков по кругу и без самопроизвольной смены сервера).

## Как быстро получить APK (без Android Studio)

В проект уже добавлен workflow: `.github/workflows/build-apk.yml` (он сам скачает `libv2ray.aar` и соберёт APK).

1. Создайте репозиторий на GitHub и загрузите туда содержимое папки `android-vpn` (можно через веб-интерфейс "Upload files").
2. Откройте вкладку **Actions** → выберите **Build Android APK** → **Run workflow**.
3. Дождитесь завершения сборки и скачайте артефакт **VPN-Aggregator-debug-apk** (внутри будет `app-debug.apk`).

Это самый простой способ получить готовый APK.

## Что реализовано

- **Подписка**: загрузка по URL (по умолчанию base64), поддержка JSON (`/api/v1/subscription?format=json&limit=50`) с метаданными (пинг/задержка).
- **Кэш**: список узлов сохраняется локально (`files/nodes_cache.json`) и доступен при временных сбоях сайта.
- **TUN/VpnService**: `VpnService.Builder` с маршрутом `0.0.0.0/0`, DNS `1.1.1.1`/`8.8.8.8`, MTU 1500.
- **Xray-core**: конфиг строится в приложении, `tunFd` передаётся в `tun` inbound (`settings.fd`).
- **DNS через туннель**: в конфиге Xray настроены `dns` + перехват/маршрутизация DNS (`port 53 -> dns-out`, DNS-серверы идут через proxy), чтобы DNS-запросы не утекали в обход туннеля.
- **Проверка трафика**: одноразовая проверка после подключения (`https://www.gstatic.com/generate_204`). Без бесконечных циклов перезапуска.
- **Стабильность**: нет автоперезапуска ядра «Core stopped» по кругу и нет авто-смены сервера. Переподключение/смена узла — только вручную.
- **UI**: Подключить/Отключить, Быстрый старт (топ-3 по пингу, первый рабочий), текущий узел, статус, счётчик трафика ↑/↓, список серверов, поле URL подписки, журнал диагностики.

## Важно: где менять URL подписки

URL по умолчанию (демо-песочница, временный):

```text
https://8000-izcgdjmgtbl1gbrwkijq7.e2b.app/api/v1/subscription?format=base64
```

Поменять на свой постоянный домен можно двумя способами:

1. **В приложении (рекомендуется для пользователя):** поле «Подписка» на главном экране → вставить URL → «Сохранить URL» → «Обновить список».
2. **В коде (константа по умолчанию):** файл  
   `app/src/main/java/com/vpnaggregator/client/util/Prefs.kt`

   ```kotlin
   const val DEFAULT_SUBSCRIPTION_URL =
       "https://ВАШ-ДОМЕН/api/v1/subscription?format=base64"

   // Опционально (JSON с метаданными пинга):
   const val DEFAULT_SUBSCRIPTION_JSON_URL =
       "https://ВАШ-ДОМЕН/api/v1/subscription?format=json&limit=50"
   ```

Приложение умеет парсить оба формата:
- `.../api/v1/subscription?format=base64` — стандартная base64-подписка;
- `.../api/v1/subscription?format=json&limit=50` — JSON с метаданными (`latency_ms`, `name`, `raw_uri` и т.д.).

## Структура проекта

```text
android-vpn/
  app/
    build.gradle.kts
    libs/                          # сюда положить libv2ray.aar
    src/main/
      AndroidManifest.xml
      java/com/vpnaggregator/client/
        App.kt
        MainActivity.kt
        data/
          ServerNode.kt            # модель узла
          SubscriptionParser.kt    # парсинг base64/JSON/URI (vless/vmess/trojan/ss)
          SubscriptionRepository.kt# загрузка подписки + fallback в кэш
          NodeCache.kt             # локальный кэш
        vpn/
          AggregatorVpnService.kt  # VpnService + TUN + lifecycle
          XrayConfigBuilder.kt     # сборка Xray JSON (DNS через туннель, routing)
          XrayCoreManager.kt       # обёртка над libv2ray
        ui/
          NodeAdapter.kt
        util/
          Prefs.kt                 # URL по умолчанию / настройки
          LogStore.kt              # журнал диагностики
          PingUtil.kt              # TCP ping для быстрого старта
      res/layout/activity_main.xml
  README.md
```

## Требования для сборки

- Android Studio (Hedgehog+ / Koala+ / Ladybug+)
- Android SDK Platform 35
- JDK 17
- Gradle 8.7 (Android Studio подтянет автоматически)
- `libv2ray.aar` (Xray-core gomobile bind) — **нужно добавить вручную**

## Шаг 1. Добавить libv2ray.aar

Проект использует AAR с биндингами Xray-core (`libv2ray`). Его нужно положить в:

```text
app/libs/libv2ray.aar
```

### Где взять AAR
Рекомендуемый источник: **AndroidLibXrayLite** (используется v2rayNG):

- Репозиторий: https://github.com/2dust/AndroidLibXrayLite
- Releases: https://github.com/2dust/AndroidLibXrayLite/releases

Скачайте `libv2ray.aar` из релиза и положите в `app/libs/libv2ray.aar`.

> Примечание: API libv2ray между версиями иногда меняется. Проект написан под распространённый API (`Libv2ray.newCoreController`, `CoreController.startLoop/stopLoop/isRunning`, `CoreCallbackHandler.startup/shutdown/onEmitStatus/protect`). Если ваша версия AAR отличается по сигнатурам, править нужно **только** `app/src/main/java/com/vpnaggregator/client/vpn/XrayCoreManager.kt`.

## Шаг 2. Сборка (Android Studio)

1. Откройте папку `android-vpn` в Android Studio.
2. Дождитесь Gradle Sync.
3. Убедитесь, что `app/libs/libv2ray.aar` на месте.
4. Выберите устройство/эмулятор (arm64-v8a).
5. Нажмите **Run** (или `Build > Build APK(s)`).

## Шаг 3. Сборка из командной строки

```bash
# из папки android-vpn
# (если нужен wrapper jar, откройте проект в Android Studio или выполните: gradle wrapper)

./gradlew :app:assembleDebug
```

APK будет в:

```text
app/build/outputs/apk/debug/app-debug.apk
```

## Сборка под arm64-v8a

В `app/build.gradle.kts` уже задан фильтр ABI:

```kotlin
ndk {
    abiFilters += listOf("arm64-v8a")
}
```

Это уменьшает размер и соответствует требованию.  
Если нужен ещё 32-bit ARM, добавьте `"armeabi-v7a"`.

## Как работает приложение (важные детали)

### TUN и Xray-core
- `AggregatorVpnService` создаёт TUN через `VpnService.Builder`:
  - адрес: `10.10.12.1/30`
  - маршрут: `0.0.0.0/0`
  - DNS: `1.1.1.1`, `8.8.8.8`
  - MTU: `1500`
- `tunFd` передаётся в Xray-конфиг (`inbounds[0].settings.fd`).
- Исходящие сокеты Xray защищаются через `CoreCallbackHandler.protect(fd)`, чтобы избежать петли трафика.

### DNS через туннель (без утечек)
В `XrayConfigBuilder` настроено:
- блок `dns` с серверами `1.1.1.1`, `8.8.8.8`;
- перехват DNS (`sniffing` + правило `port 53 -> dns-out`);
- исходящие DNS-серверы (`1.1.1.1/8.8.8.8`) маршрутизируются в `proxy`.

Это обеспечивает прохождение DNS-запросов через туннель.

### Проверка соединения
После успешного старта ядра выполняется **одна** проверка:
- `https://www.gstatic.com/generate_204`

Результат пишется в журнал.  
Если проверка не прошла — приложение **не** перезапускает ядро по кругу и **не** переключает сервер само. Пользователь может выбрать другой узел вручную или нажать «Подключить» повторно.

### Быстрый старт
Кнопка «Быстрый старт»:
1. Берёт кандидатов по пингу (из метаданных JSON подписки или измеряет TCP-пинг).
2. Проверяет топ-3.
3. Подключается к первому рабочему.
4. Останавливается (без циклов и автопереключений).

## Форматы подписки

Поддерживаются:
- Base64-подписка (список URI в base64)
- Plain text список URI
- JSON ответа сервиса (`nodes[]` / `raw_uri` + `latency_ms`)

Поддерживаемые URI:
- `vless://`
- `vmess://`
- `trojan://`
- `ss://` (Shadowsocks)

## Диагностика

На главном экране есть журнал диагностики (без спама):
- загрузка подписки / использование кэша;
- выбор узла;
- старт/остановка ядра;
- одноразовая проверка generate_204;
- ошибки подключения.

## Ограничения

- Для сборки обязателен `libv2ray.aar` (не включён в репозиторий).
- Качество «рабочести» публичных узлов зависит от самих узлов; приложение честно показывает ошибки и не маскирует их автоперезапуском.
- Для production рекомендуется использовать свой постоянный HTTPS-домен подписки (вместо временного sandbox URL).

## Быстрая проверка после установки

1. Открыть приложение.
2. Убедиться, что URL подписки указан (или вставить свой).
3. Нажать «Обновить список».
4. Выбрать узел или нажать «Быстрый старт».
5. Разрешить VPN.
6. Проверить статус, счётчик трафика и запись в журнале о `generate_204`.
