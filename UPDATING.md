# Как перенести новый релиз zapret-discord-youtube или tg-ws-proxy

Приложение разделено так, чтобы обновления в основном были правкой данных, а не логики.

## Что обновляется само, без новой версии приложения

| Что | Откуда | Как часто | Где в коде |
|---|---|---|---|
| `list-general.txt`, `list-google.txt`, `list-exclude.txt` | `raw.githubusercontent.com/Flowseal/zapret-discord-youtube/main/lists/` | раз в неделю или кнопкой «Обновить списки» | `core/.../dpi/HostLists.kt`, `app/.../engine/ListUpdater.kt` |
| Домены CF-прокси для Telegram | `raw.githubusercontent.com/Flowseal/tg-ws-proxy/main/.github/cfproxy-domains.txt` | там же | `core/.../tg/CfProxy.kt` |

Скачанные файлы проверяются (не HTML, достаточно записей); при ошибке остаются старые.

## Новый релиз zapret-discord-youtube

1. Скопируйте `lists/*.txt` в `app/src/main/assets/lists/` (это встроенные списки «из коробки»).
2. Если появились новые фейковые блобы, которые используются в UDP-профилях (QUIC, Discord voice),
   положите их в `app/src/main/assets/bin/` и поправьте имена в `app/.../engine/EngineFiles.kt`.
3. Стратегии. Профили `general*.bat` используют WinDivert и подделку пакетов (seqovl, fake с плохим
   seq/ack/ts), что на Android без root невозможно. Поэтому каждая стратегия переводится в аналог byedpi
   в `core/.../dpi/Strategies.kt` — это просто список `Strategy(id, title, basedOn, args)`.
   Соответствие приёмов:
   - `multisplit pos=N` → `--split N` (позиции: `+s` — от SNI, `+sm` — середина SNI);
   - `multidisorder` → `--disorder`;
   - `fake ... repeats=K` → `--fake -1 --ttl 4..8` (фейк с низким TTL вместо плохого seq);
   - `hostfakesplit host=X` → `--split 1 --fake 1+s --fake-sni X`;
   - `seqovl` → ближайший аналог `--tlsrec 1+s` (разбиение TLS-записи);
   - UDP `fake blob=quic_*` → группа `--proto udp --pf 443 --udp-fake N --fake-data <bin>` (`ByedpiConfig.kt`).
   Справка по параметрам: `third_party/byedpi/README.md`.
4. Новые порты/группы (как «Discord Voice») добавляются в `core/.../dpi/ByedpiConfig.kt`.
5. `ZD_CORE_ONLY=1 ./gradlew :core:test`, затем push — APK соберётся в Actions.

Порядок стратегий не важен для пользователя: встроенный тест («Подобрать стратегию» и автопроверки)
сам выбирает работающие в текущей сети.

## Новый релиз tg-ws-proxy

Сравните `proxy/*.py` между тегами (`git diff v1.12.0 vX.Y.Z -- proxy`). Карта модулей:

| tg-ws-proxy | ZapretDroid |
|---|---|
| `utils.py` (константы, `DC_DEFAULT_IPS`, `ws_domains`) | `core/.../tg/TelegramNet.kt`, `Obfs.kt` |
| `config.py` (DC→IP по умолчанию, CF-домены) | `core/.../tg/TgConfig.kt`, `CfProxy.kt` |
| `tg_ws_proxy.py` (handshake, relay init) | `core/.../tg/Obfs.kt`, `TgBridge.kt` |
| `bridge.py` (`MsgSplitter`, fallback-цепочка) | `core/.../tg/MsgSplitter.kt`, `TgBridge.kt` |
| `raw_websocket.py` | `core/.../tg/RawWebSocket.kt` |
| `pool.py` (пул WS, domain fronting SNI) | `core/.../tg/WsPool.kt` |
| `cf_websocket.py`, `balancer.py` | `core/.../tg/CfProxy.kt` |

Не перенесены (пока): `cf_h2.py` (HTTP/2 для медиа через CF), `fake_tls.py` (маскировка серверной
стороны — на телефоне не нужна), CF Worker. Частые изменения — новые IP/домены DC, SNI для fronting,
значения по умолчанию `dc_redirects`: это константы в перечисленных файлах.

Тесты протокола: `core/src/test/.../CoreTest.kt` (раундтрип obfuscated2, сплиттер, декодер доменов).

## Движки

`third_party/byedpi` и `third_party/hev-socks5-tunnel` — git submodules. Обновление:
`git -C third_party/byedpi fetch && git -C third_party/byedpi checkout <commit>`, затем commit.

### Наши правки byedpi

При обновлении подмодуля byedpi перенесите шесть правок. Сборка сама остановится с понятной
ошибкой, если строка для правок 2–6 пропала из исходников.

1. `app/src/main/byedpi/proxy.c` — наша копия `proxy.c` с пятью вставками (помечены
   `zapretdroid`). Три из них: UDP-запросы на виртуальный DNS-адрес туннеля уходят во встроенный
   DoH-резолвер. Четвёртая, в `on_connect`: при ошибке соединения (адрес не ответил, отказал)
   не вызывается `on_connerr`. В оригинале byedpi в этом случае перебирает остальные группы и
   запоминает результат для адреса; у нас групп много, и одна потерянная попытка соединения
   оставляла для адреса неверную память. Пятая, там же ниже (вместе с `#define ZD_REPLIED` перед
   функцией): после ответа клиенту «соединено» это запоминается в `conn_state` клиента, и при
   повторном соединении в поток клиента больше ничего не пишется. В оригинале туда попадает
   ошибка SOCKS, если повторное соединение не удалось, или второй ответ «соединено», если
   удалось до первых байт клиента, и клиент получает их вместо ответа сайта. При переносе
   проверьте, что `conn_state` у клиентских событий по-прежнему нигде не используется. Скопируйте новый `proxy.c` и перенесите вставки.
2. `main.c`: убирается `params.delay_conn = 1;` у `--connect-to`. Иначе byedpi ждёт первых байт
   клиента перед каждым соединением, и протоколы, где первым говорит сервер (SMTP, IMAP, POP3,
   FTP), зависают. Наша группа с `--connect-to` выбирается по адресу, задержка ей не нужна.
3. `extend.c`: диапазон `--pf` сравнивается через `ntohs`. В оригинале порты сравниваются в
   сетевом порядке байт, и диапазон совпадает с посторонними портами.

4. `extend.c`: `setup_conn` не взводит `--tcp-timeout` заново, если он уже снят для соединения
   (`to_count < 0`). Иначе у протоколов, где первым говорит сервер, короткий таймаут остаётся
   на всё время соединения, и оно рвётся при секундной потере связи.

5. `extend.c`: `setup_conn` помечает соединение для `--tls-timeout`, только если сразу за его
   группой идёт группа с условием `--auto torst`. Параметр глобальный, и в оригинале следит за
   любым TLS-соединением, в том числе в группах, которым не на что перейти (сайты-исключения,
   группа по умолчанию, адреса Telegram, последний способ цепочки): там срабатывание может
   только оборвать соединение, а для последнего способа ещё и стирает память об адресе
   (ветка «unreach ip» в `on_trigger`).
6. `extend.c`: когда байты сервера оказались не записями TLS, слежка прекращается, но в
   оригинале таймер остаётся взведённым и позже обрывает соединение. Вместе со снятием пометки
   снимается и таймер (`remove_timer`).

Правки 2–6 заданы в `app/build.gradle.kts` (`byedpiEdits`) и применяются при сборке к копии
исходников, сам подмодуль не меняется.

Особенности byedpi, на которые опирается `ByedpiConfig.kt`: `--conn-ip` и `--cache-ttl` действуют
на одну группу, `--no-ipv6`, `--tcp-timeout` и `--tls-timeout` глобальные (`--tls-timeout s:c:b`:
счётчик срабатываний после снятия `--tcp-timeout` начинается с −1, поэтому посреди ответа нужно
два периода; при обновлении byedpi перечитайте `on_timeout` и `try_set_tls_timer` в `extend.c` и
сверьте с `ByedpiConfig.TLS_TIMEOUT` и `STALL_SEEN_MS`); для UDP выбирается первая группа без
`--auto`-условия, у которой совпали адрес и порт (списки доменов не проверяются); группа с `--rst`
обрывает только TCP.
