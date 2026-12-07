# Участие в разработке

Спасибо за интерес к проекту. Issues и pull requests можно писать на русском или английском.

## Перед тем как создать issue

1. Обновитесь до последней версии и нажмите «Подобрать стратегию».
2. Поищите похожий issue.
3. Заполните шаблон: версия, устройство, провайдер, журнал событий.

Уязвимости — только приватно, см. [SECURITY.md](SECURITY.md).

## Сборка

Нужны JDK 17, Android SDK (platform 35) и NDK `27.2.12479018`.

```bash
git clone --recursive https://github.com/Evgeniy04/zapretdroid
cd zapretdroid
./gradlew :core:test :app:assembleDebug
# только ядро, без Android SDK:
ZD_CORE_ONLY=1 ./gradlew :core:test
```

## Структура

- `core/` — чистый Kotlin/JVM: порт tg-ws-proxy (`tg/`), сборка аргументов byedpi и стратегии (`dpi/`), DoH (`net/`). Покрыт тестами.
- `app/` — Android: VPN-сервис, сторож, UI. Только API платформы, без AndroidX.
- `third_party/` — byedpi и hev-socks5-tunnel (git submodules).
- [UPDATING.md](UPDATING.md) — как переносить новые релизы zapret-discord-youtube и tg-ws-proxy.

## Правила для pull request

- Один PR — одна задача; опишите, как проверяли (устройство, Android, провайдер).
- Никакой телеметрии, аналитики, рекламных и сторонних SDK.
- Новые сетевые обращения допустимы только к самим сервисам и источникам, которые использует оригинальный проект; опишите их в README («Приватность»).
- Не логируйте адреса, имена хостов и содержимое трафика.
- Новые стратегии добавляйте в `core/.../dpi/Strategies.kt` с указанием профиля zapret, на котором они основаны.
- Стиль: официальный стиль Kotlin, отступ 4 пробела (см. `.editorconfig`).

Отправляя PR, вы соглашаетесь с публикацией вклада под лицензией MIT.
