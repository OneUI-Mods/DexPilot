# DexPilot

[日本語](README.md) · **English** · [한국어](docs/README.ko.md) · [简体中文](docs/README.zh-CN.md) · [繁體中文](docs/README.zh-TW.md) · [Русский](docs/README.ru.md) · [Português (Brasil)](docs/README.pt-BR.md) · [Bahasa Indonesia](docs/README.id.md) · [Türkçe](docs/README.tr.md) · [Español](docs/README.es.md)

DexPilot is a Vector module for Galaxy devices running Android 17 (API 37) or later. It gives you fine-grained control over install-time DEX optimization and background compilation to balance install speed and runtime performance. Install or update the stable release through [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) or [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest).

## Setup

In Vector (libxposed API 102), enable the module, scope it to Android System, and reload the framework once. After that, switch modes on the app’s **Mode** screen.

## Features

- **Fast** — Skips install-time dexopt for ordinary installs and leaves later optimization to Android. Applies to Google Play, other stores, local APKs, and ADB. First launch can take longer.
- **No ahead-of-time compilation** — Omits installation-time dexopt and regular background compilation.
- **Compile after installation** — Skips install-time dexopt and compiles primary DEX in the background once Android reports a successful install. A new install interrupts one compilation when two are running, and the interrupted compilation retries once installs finish. APKs without code are skipped. When CPU load and temperature allow, up to two apps compile at once, and the after-install CPU limit applies to both. The queue excludes modules that declare automatic Vector hot reload and API 102 or later modules with a single Java entry point that support manual hot reload.
- **Apps** — Shows primary-ABI dexopt status for installed apps. Search by app or package name and filter by compilation status. **Compile** requests `speed` for the selected app’s primary DEX. **Compile partial and uncompiled apps** includes all partially compiled and uncompiled apps regardless of the current search or filters. You can stop a batch after the current app finishes; if Android stops compilation at the time limit, open **Apps** to resume the remaining work.
- **Compilation notifications** — Show live progress. Manual batches display the completed count and current app, with a Stop action that takes effect after the current app. Automatic post-install compilation also shows an in-progress notification. Android notification permission is required to display it.
- **Registration boost** — Lets the package registration thread use more cores during registration when recent CPU samples show spare capacity. Enable it on the **Mode** screen.
- **Skip thermal install standby** — Skips the wait of up to 10 seconds that Samsung adds before installation when the device is warm. Off by default.
- **Speed up package settings writes** — Combines queued full writes with the registration write and copies the intent filter index in bulk during registration. Also reuses group IDs for shared UIDs within one write and reuses previous permission write results when the implementation matches the expected structure and permission data is unchanged. Off by default.
- **CPU limits** — Independent limits for installation, post-install compilation, and batch compilation. For each, choose Default or set a limit up to the number of online CPU cores. Other Android operations using the same priority-based ART profiles share the limits. Set every limit back to Default to restore the previous properties. Saved limits are restored after reboot while the module is enabled. After updating from an older build, open the app once to migrate existing CPU limits.
- **Material You** — Instantly toggles the Material 3 color scheme between wallpaper-based Dynamic Color (on) and the default blue theme (off).
- **Open-source licenses** — Lists the app itself and its open-source libraries in one full-screen view. Search by name, license, or ID and copy the full license text.

## Compatibility and bootloop protection

DexKit dynamically resolves hook targets for each feature. DexPilot enables only features whose expected structure it can verify, without hardcoded device checks or fixed framework hashes. Normal boots use a persistent cache, and analysis runs again only after OS or firmware updates. Shared runtime utilities (`xposed-runtime-kit`) provide crash protection and deoptimization.

**Bootloop protection** (`SystemServerCrashGuard`) automatically pauses all seven groups of hooks if `system_server` fails to complete startup three times in a row within 600 seconds. Updating the module or the OS build automatically resets protection. To reset it manually, select **Reset crash protection** under **Bootloop protection** in the app; hooks resume on the next reboot or reload.

## Supported languages

The app UI supports 10 languages:

- 日本語 / English / 한국어 / 简体中文 / 繁體中文 / Русский / Português (Brasil) / Bahasa Indonesia / Türkçe / Español

You can choose a language per app using Android 13+ system settings (**Settings → Apps → DexPilot → Language**).

## Requirements, build, and size optimization

- **Requirements** — 64-bit Galaxy device (`arm64-v8a`) running Android 17 (API 37) or later (`minSdk 37` / `targetSdk 37`) with Vector (libxposed API 102)
- **Root access** — The app list and CPU limits require root; CPU limits use `resetprop`.
- **Build environment** — Android SDK 37.2, Build Tools 37.0.0, and JDK 17 or later
- **APK optimization** — To reduce APK size, the release build uses R8 code shrinking and resource shrinking, targets only `arm64-v8a`, and includes only the 10 supported language resources.

## License and links

[MIT License](LICENSE) · [OneUI Mods](https://github.com/OneUI-Mods) · [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) · [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) · [Issues](https://github.com/OneUI-Mods/DexPilot/issues)

## Support development

If this project helps you, consider supporting my work on [GitHub Sponsors](https://github.com/sponsors/ryuya0124).

[![Support development](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
