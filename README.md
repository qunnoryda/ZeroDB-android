<div align="center">

<img src="docs/images/icon.png" width="112" alt="Иконка ZeroDB">

# ZeroDB для Android

**Музыкальный плеер для телефона: своя музыка, музыка из сети, офлайн-плейлисты и «Моя волна».**<br>
Коллекция, миксы и очередь — общие с компьютером.

[![Версия](https://img.shields.io/github/v/release/qunnoryda/ZeroDB-android?label=%D0%B2%D0%B5%D1%80%D1%81%D0%B8%D1%8F&color=F0A48D&style=flat-square)](https://github.com/qunnoryda/ZeroDB-android/releases/latest)
![Android 8.0 и новее](https://img.shields.io/badge/Android-8.0%2B-1D1D1F?style=flat-square&logo=android&logoColor=white)
[![Windows](https://img.shields.io/badge/Windows-10%20%7C%2011-1D1D1F?style=flat-square)](https://github.com/qunnoryda/ZeroDB)
![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-1D1D1F?style=flat-square&logo=kotlin&logoColor=white)
[![Лицензия GPL-3.0](https://img.shields.io/badge/%D0%BB%D0%B8%D1%86%D0%B5%D0%BD%D0%B7%D0%B8%D1%8F-GPL--3.0-1D1D1F?style=flat-square)](LICENSE)

[**Скачать APK**](https://github.com/qunnoryda/ZeroDB-android/releases/latest) · [**ZeroDB для Windows**](https://github.com/qunnoryda/ZeroDB) · [Что нового](CHANGELOG.md) · [Сборка из исходников](#сборка-из-исходников)

</div>

## Возможности

### Слушать

- **«Моя волна»** — бесконечный поток под ваш вкус. Можно выбрать занятие, настроение, знакомое или новое; лайки, пропуски и дослушанные песни меняют его на ходу.
- **Миксы для вас** — микс дня, по исполнителям и песням, для времени суток, «Открытия» и «Из прошлого».
- **Тексты песен** — идут за голосом по словам там, где слова размечены по времени.
- **Звук** — эквалайзер, ReplayGain, плавный переход между треками, скорость и таймер сна.

### Собирать

- **Музыка с телефона** — треки, альбомы и исполнители из памяти устройства.
- **Музыка из сети** — YouTube, SoundCloud, каталог Deezer, Jamendo, Audius, Internet Archive и свой сервер Navidrome/Subsonic. Звук для треков Deezer подбирается на вашем сервере или на YouTube.
- **Офлайн** — плейлист скачивается целиком одной кнопкой. Временный кеш хранится отдельно, его размер можно ограничить.
- **Плейлисты** — обычные и умные, импорт из M3U/M3U8, XSPF, CSV и по ссылке, экспорт в M3U8.
- **История и профиль** — что, когда и сколько вы слушали, с отбором по дням и времени суток. Есть отправка в ListenBrainz.

Интерфейс — на русском и английском, в светлой и тёмной теме.

## Вместе с компьютером

У ZeroDB есть версия для Windows — **[ZeroDB](https://github.com/qunnoryda/ZeroDB)**. Войдите в один аккаунт на обоих устройствах, и общими станут:

| | |
|---|---|
| **Коллекция** | плейлисты, избранное, сохранённые альбомы и история |
| **Подборки** | «Моя волна», миксы и отметки «Не нравится» |
| **Воспроизведение** | пульт для другого устройства и перенос музыки вместе с очередью |

Сами музыкальные файлы в облако не отправляются: каждое устройство берёт трек у себя или в сети. Комнаты «Слушать вместе» пока есть только на компьютере.

## Установка

Нужен телефон с Android 8.0 или новее и 64-битным процессором ARM (`arm64-v8a`).

1. Скачайте файл `.apk` со страницы [Releases](https://github.com/qunnoryda/ZeroDB-android/releases/latest).
2. Откройте его на телефоне и разрешите установку из этого источника, если Android спросит.
3. Чтобы слушать музыку из памяти телефона, откройте «Библиотеку» → «Треки» и дайте доступ к аудио.

Аккаунт нужен для общей коллекции, но необязателен: музыка с телефона и поиск работают и без него. Новую версию ставьте поверх старой, тогда вход и скачанная музыка сохранятся.

<details>
<summary><b>Как подключить свой сервер Navidrome</b></summary>

<br>

1. Откройте «Настройки» → «Источники музыки».
2. Введите HTTPS-адрес сервера, логин и пароль. Адреса HTTP без шифрования не поддерживаются.
3. Если тот же сервер подключён на компьютере, укажите такой же ID сервера — тогда треки совпадут.

Домашний сервер без своего домена можно открыть телефону через Tailscale Serve.

</details>

## Сборка из исходников

Нужны JDK 25 и Android SDK: Platform 37.2 и Build Tools 36.0.0. Путь к SDK укажите в `ANDROID_HOME`.

```powershell
git clone https://github.com/qunnoryda/ZeroDB-android.git
cd ZeroDB-android
.\gradlew.bat assembleDebug test lintDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Release-сборка только для `arm64-v8a` — `.\gradlew.bat assembleRelease "-PzerodbArm64=true"`. Без параметра APK получится для всех архитектур. Готовый файл не подписан: подпишите его своим ключом через `apksigner`.

При первой сборке Gradle скачивает yt-dlp из официального релиза на GitHub и сверяет SHA-256.

<details>
<summary><b>Как устроен проект</b></summary>

<br>

Один модуль `:app` на Kotlin: Jetpack Compose, Media3, Room, OkHttp. Файлы лежат в пакете `app.zerodb.player` и различаются именами.

| Часть | Где смотреть |
|---|---|
| Запуск и навигация | `MainActivity.kt`, `FloatingDock.kt`, `PageBack.kt` |
| Плеер | `PlaybackService.kt`, `Playback.kt`, `NowPlaying.kt`, `SoundProcessor.kt` |
| Волна и миксы | `Wave*.kt`, `Mixes.kt`, `MixPicker.kt`, `SharedState.kt` |
| Источники | `OnlineCatalog.kt`, `StreamResolver.kt`, `*Search.kt` |
| Кеш и офлайн | `MusicCache.kt`, `MusicStorage.kt` |
| Аккаунт и синхронизация | `Supabase.kt`, `CollectionSync.kt`, `Sync*.kt` |
| Связь устройств | `Realtime.kt`, `DeviceLink.kt`, `Transfer.kt` |
| Оформление | `UiKit.kt`, `GlassSurfaces.kt`, `ui/theme/` |

Схема облачной базы общая с компьютером и лежит в [репозитории ZeroDB для Windows](https://github.com/qunnoryda/ZeroDB/tree/main/server/supabase/migrations).

</details>

## Конфиденциальность

Приложение не собирает статистику и не показывает рекламу. Что хранится на телефоне и что уходит в сеть — в [Политике конфиденциальности](PRIVACY.md) ([English](PRIVACY.md#zerodb-for-android-privacy-policy)). Для аккаунта действуют общие [Условия использования](https://github.com/qunnoryda/ZeroDB/blob/main/TERMS.md).

## Авторы

- **[qunnoryda](https://github.com/qunnoryda)** — автор идеи, владелец проекта, решения по функциям и дизайну.
- **[Claude](https://claude.ai)** (Anthropic) — соавтор: код, тесты, документация.

## Лицензия

[GNU GPL v3.0 или новее](LICENSE). Стекло нижней панели основано на коде [liquid-glass](https://github.com/bilalgursen/liquid-glass) ([MIT](app/src/main/res/raw/liquid_glass_mit.txt)), шрифт Inter — под [OFL](app/src/main/res/raw/inter_ofl.txt).

Для музыки из YouTube и SoundCloud используется [yt-dlp](https://github.com/yt-dlp/yt-dlp). Ответственность за соблюдение условий сервисов лежит на пользователе.
