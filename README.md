# YaJarvis-2.0

Единая Android-система (arm64-v8a, minSdk 29 / targetSdk 35), объединяющая:
- `android/` — аудированный и оптимизированный `AliceBridge_APP` (Kotlin + Compose, `:app`, `:domain`, `:bridge`, `:station`).
- `yajarvis/` — портируемое Rust-ядро и Svelte 5 веб-панель `YaJarvis` (v0.10.39) для гибридного запуска через JNI (`:jarvis`).

## Лицензия
Проект распространяется под **GNU General Public License v3.0** (`LICENSE`). Оригинальные лицензии и атрибуции сторонних компонентов сохранены в `LICENSES/` и `THIRD_PARTY.md`.