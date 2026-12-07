# ZapretDroid

[![Build APK](https://github.com/Evgeniy04/zapretdroid/actions/workflows/build.yml/badge.svg)](https://github.com/Evgeniy04/zapretdroid/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-brightgreen)
![No root](https://img.shields.io/badge/root-не%20нужен-blue)

> **EN:** Rootless Android app that brings [zapret-discord-youtube](https://github.com/Flowseal/zapret-discord-youtube)
> and [tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy) to phones: a local VPN with DPI-desync
> (byedpi) for YouTube/Discord and a built-in WebSocket bridge for Telegram. No telemetry.

Android-приложение, которое переносит на телефон то, что на Windows и macOS делают
[zapret-discord-youtube](https://github.com/Flowseal/zapret-discord-youtube) (2.0.0) и
[tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy) (v1.12.0). Root не нужен.
Приложение работает само: его включают один раз, дальше вмешиваться не требуется.

## Что работает

- **YouTube**: сайт, приложение, видео с `googlevideo.com`, превью, аватарки. Используются
  списки `list-google.txt` и `list-general.txt`.
- **Discord**: сайт и приложение, CDN, gateway, медиа на портах 2053–8443, голосовые каналы
  (UDP 19294–19344 и 50000–50100, фейковые STUN-пакеты).
- **Telegram**: ускорение через WebSocket, как в tg-ws-proxy. Настраивать прокси в самом
  Telegram не нужно: приложение само перехватывает соединения к серверам Telegram.
  При желании можно включить классический локальный MTProto-прокси (ссылка `tg://proxy`).
- **Остальные домены** из `list-general.txt` (Cloudflare, сервисы DoH и т.д.) и ваши
  собственные домены.

## Как это устроено

```
Приложения ──► локальный VPN (tun) ──► hev-socks5-tunnel ──► byedpi ──► интернет
                                                              │
                                     IP-адреса Telegram ──────┴──► порт tg-ws-proxy (Kotlin)
                                                                     └─► WebSocket kwsN.web.telegram.org
```

- **Локальный VPN.** `VpnService` ничего никуда не отправляет: весь трафик обрабатывается
  на самом телефоне и уходит в интернет напрямую, с вашего IP. Российские сервисы
  (банки, Госуслуги) видят обычное подключение из России.
- **byedpi** выполняет «запутывание» (desync) для доменов из списков. Стратегии zapret 2.0.0
  (`general*.bat`) построены на подмене пакетов через WinDivert, а без root это на Android
  невозможно. Поэтому каждый профиль заменён ближайшим аналогом, который byedpi делает на
  уровне сокетов: split, disorder, OOB, разбиение TLS-записи, фейки с низким TTL.
- **Telegram.** Kotlin-порт ядра tg-ws-proxy: разбирает obfuscated2-рукопожатие, определяет
  DC, заново шифрует поток и передаёт его через WebSocket (DC2/DC4 → 149.154.167.220, как в
  оригинале). Если WebSocket недоступен, используются те же резервные домены Cloudflare, что
  и в tg-ws-proxy, а затем прямое TCP-соединение.

## Автоматика

- **Другой VPN.** Если включается другой VPN, ZapretDroid встаёт на паузу. Когда тот VPN
  выключают, приложение возобновляет работу само. Если Android требует подтверждения,
  придёт уведомление, и хватит одного нажатия.
- **Автозапуск** после перезагрузки и после обновления приложения.
- **Постоянный VPN (Always-on).** Поддерживается. Если вы пользуетесь и другими VPN, лучше
  не включать: тогда пауза и возобновление работают автоматически.
- **Подбор стратегии.** Приложение проверяет стратегии на реальных адресах Discord и YouTube,
  как `service.bat → Run Tests`, и выбирает лучшую. Если стратегия перестаёт работать,
  byedpi сам переключается на следующую (`--auto=torst,ssl_err`). Периодическая проверка
  доступности при необходимости запускает подбор заново.
- **Смена сети** (Wi-Fi или мобильная): соединения Telegram пересоздаются, доступность
  проверяется заново.
- **Обновление списков** доменов из репозитория Flowseal на GitHub, как `Update IPSet/Lists`.
- **Оптимизация батареи.** Приложение предложит исключить себя из неё, чтобы система не
  останавливала его в фоне.

## Приватность

- Никакой телеметрии, аналитики, рекламы и трекеров.
- Приложение само устанавливает только такие соединения:
  - к серверам Telegram (WebSocket `kwsN.web.telegram.org`) и, если они недоступны, к
    резервным доменам Cloudflare из tg-ws-proxy. Содержимое MTProto остаётся зашифрованным
    end-to-end между Telegram и его серверами, промежуточные узлы его не видят;
  - к `raw.githubusercontent.com`, чтобы обновить списки доменов и резервных доменов
    (это можно выключить);
  - к самим проверяемым сервисам (discord.com, youtube.com и т.п.) во время подбора стратегии.
- Не записываются ни адреса сайтов, ни IP-адреса, ни содержимое трафика. Журнал в приложении
  хранит только служебные события и только в памяти.
- Резервное копирование данных приложения отключено.

### DNS

DNS-запросы приложений из туннеля шифруются: они уходят по DNS-over-HTTPS на `8.8.8.8`, `8.8.4.4`,
`1.1.1.1` (адреса меняются в настройках). Провайдер не видит и не может подменить имена сайтов.
Запросы не записываются. Если DoH недоступен, используется обычный DNS, чтобы интернет не пропал
(в журнале появится предупреждение).

### Локальные порты

Все служебные порты слушают только `127.0.0.1`. Порт моста Telegram принимает соединения только от
самого приложения (проверка UID, Android 10+). Порт byedpi авторизацию не поддерживает: другое
приложение на телефоне теоретически может выйти через него в интернет напрямую, но чужой трафик
через него не виден.

## Ограничения

- Без root нельзя подделывать сырые пакеты, поэтому стратегии приблизительные. На некоторых
  провайдерах может не подойти ни одна. Тогда можно задать собственные аргументы byedpi в
  настройках.
- Для QUIC (UDP 443) отправляются фейковые Initial-пакеты. Если QUIC не проходит, приложения
  обычно сами переходят на TCP, где работает основная стратегия.
- В Android одновременно может работать только один VPN. Поэтому при включении другого VPN
  ZapretDroid встаёт на паузу.
- Файл hosts без root изменить нельзя. На Windows он нужен для веб-версии Telegram, а на
  Android используется обычное приложение Telegram.

## Установка

Скачайте APK из **Releases** или из артефактов последней сборки во вкладке **Actions** и
установите его, разрешив установку из этого источника.

Все официальные сборки подписаны одним ключом, поэтому новые версии ставятся поверх старых.
Скачивайте APK только из этого репозитория.

> Для форков: без секретов подписи CI подписывает APK временным ключом. Свой ключ задаётся
> секретами `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`,
> `ANDROID_KEY_PASSWORD` в окружении GitHub, указанном в `.github/workflows/build.yml`.

## Сборка

Нужны JDK 17, Android SDK (platform 35) и NDK `27.2.12479018`.

```bash
git clone --recursive https://github.com/Evgeniy04/zapretdroid
cd zapretdroid
./gradlew :app:assembleRelease
# только тесты ядра, без Android SDK:
ZD_CORE_ONLY=1 ./gradlew :core:test
```

byedpi собирается задачей Gradle `:app:buildByedpi` как исполняемый файл `libbyedpi.so`
для каждой ABI. hev-socks5-tunnel собирается через `ndk-build` (`app/src/main/jni`).

## Участие и поддержка

- Сообщить о проблеме или предложить идею: [Issues](https://github.com/Evgeniy04/zapretdroid/issues)
- Как участвовать: [CONTRIBUTING.md](CONTRIBUTING.md), правила общения: [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)
- Уязвимости: [SECURITY.md](SECURITY.md)
- История изменений: [CHANGELOG.md](CHANGELOG.md)
- Перенос новых версий zapret и tg-ws-proxy: [UPDATING.md](UPDATING.md)

## Отказ от ответственности

Проект предназначен для восстановления доступа к легальным сервисам и распространяется «как есть»,
без гарантий. Соблюдайте законы своей страны. Проект не связан с авторами zapret, byedpi,
tg-ws-proxy, а также с Telegram, Discord и Google.

## Лицензии

Код приложения распространяется по лицензии MIT (см. [LICENSE](LICENSE)). Сторонние
компоненты (byedpi, hev-socks5-tunnel, lwIP, списки и бинарные файлы zapret-discord-youtube,
логика tg-ws-proxy) остаются под своими лицензиями: см.
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
