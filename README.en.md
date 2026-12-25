# DexPilot

[日本語](README.md) · [English](README.en.md) · [Signed APK](https://github.com/OneUI-Mods/DexPilot/releases/latest)

DexPilot v0.1.63 is a Vector module for Galaxy devices running Android 17 (API 37) or later. Install or update the stable release through [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) or [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest).

In Vector, scope the module to Android System and reload the framework once. After that, switch modes on the app’s Mode screen.

- **Fast** skips install-time dexopt for ordinary installs and leaves later optimization to Android. It applies to Google Play, other stores, local APKs, and ADB. First launch can take longer.
- **No ahead-of-time compilation** omits installation-time dexopt and regular background compilation.
- **Compile after installation** skips install-time dexopt and compiles primary DEX in the background once Android reports a successful install. A new install interrupts one compilation when two are running. The interrupted compilation retries once installs finish. APKs without code are skipped. When CPU load and temperature allow, up to two apps compile at once. The after-install CPU limit applies to both. The queue excludes modules that declare automatic Vector hot reload and API 102 or later modules with a single Java entry point that support manual hot reload.
- **Apps** shows primary-ABI dexopt status for installed apps. Search by app or package name and filter by compilation status. “Compile” requests `speed` for the selected app’s primary DEX. “Compile partial and uncompiled apps” includes all partially compiled and uncompiled apps regardless of the current search or filters. You can stop a batch after the current app finishes. If Android stops compilation at the time limit, open Apps to resume the remaining work.
- **Compilation notifications** show live progress. Manual batches display the completed count and current app, with a Stop action that takes effect after the current app. Automatic post-install compilation also shows an in-progress notification. Android notification permission is required to display it.
- **Registration boost** lets the package registration thread use more cores during registration when recent CPU samples show spare capacity. Enable it on the Mode screen.
- **Skip thermal install standby** skips the wait of up to 10 seconds that Samsung adds before installation when the device is warm. It is off by default.
- **Speed up package settings writes** combines queued full writes with the registration write and copies the intent filter index in bulk during registration. It also reuses group IDs for shared UIDs within one write and reuses the previous permission write results when the implementation matches the expected structure and the permission data is unchanged. It is off by default.
- **CPU limits** are independent for installation, post-install compilation, and batch compilation. For each, choose Default or set a limit up to the number of online CPU cores. Other Android operations using the same priority-based ART profiles share the limits. Set every limit back to Default to restore the previous properties. Saved limits are restored after reboot while the module is enabled. After updating from an older build, open the app once to migrate existing CPU limits.
- **Material You** is a switch in the app that instantly changes the Material 3 color scheme between wallpaper-based Dynamic Color (on) and the default blue theme (off).
- **Open-source licenses** lists the app itself and its open-source libraries in one full-screen view. Search by name, license, or ID and copy the full license text.

DexKit dynamically resolves hook targets for each feature. DexPilot enables only features whose expected structure it can verify, without hardcoded device checks or fixed framework hashes. Normal boots use a persistent cache. Analysis runs again only after OS or firmware updates.

**Bootloop protection** (`SystemServerCrashGuard`) automatically pauses all seven groups of hooks if `system_server` fails to complete startup three times in a row within 600 seconds. Updating the module or the OS build automatically resets protection. To reset it manually, select **Reset crash protection** under **Bootloop protection** in the app. Hooks resume on the next reboot or reload.

The app list and CPU limits require root. CPU limits use `resetprop`. Build with Android SDK 37.2 and Build Tools 37.0.0.

To reduce APK size, the release build uses R8 code shrinking and resource shrinking, targets only `arm64-v8a`, and includes only Japanese and English resources.
