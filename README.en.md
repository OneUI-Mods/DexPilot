# DexPilot

[日本語](README.md) · [English](README.en.md) · [Signed APK](https://github.com/OneUI-Mods/DexPilot/releases)

A Vector module for Galaxy devices running Android 17 (API 37) or later. Scope it to Android System and reload the framework once. Subsequent changes are made in the app.

- **Fast** skips install-time dexopt for ordinary installs and leaves later optimization to Android. It applies across stores, local APKs, and ADB. First launch can take longer.
- **No ahead-of-time compilation** omits installation-time dexopt and regular background compilation.
- **Compile after installation** compiles primary DEX in the background after a successful install. A new install interrupts one compilation when two are running. The interrupted compilation retries once installs finish. APKs without code are skipped. When CPU load and thermal conditions allow, up to two apps compile at once within the configured after-install CPU limit. Modules that declare automatic Vector hot reload, and API 102 or later modules with one Java entry point that can be reloaded manually, are exempt.
- **Apps** shows primary-ABI dexopt status for installed apps. Search by app or package name and filter by compilation status. Manual compilation requests `speed` for primary DEX. The batch for partially compiled and uncompiled apps includes every app in those two states. A batch can stop after the current app.
- **Compilation notifications** show live progress. Manual batches display the completed count and current app, with a Stop action that takes effect after the current app. Automatic post-install compilation also shows an in-progress notification. Android notification permission is required to display it.
- **Registration boost** is optional. It widens CPU eligibility only for the registration thread and only when recent CPU samples show spare capacity.
- **Skip thermal install standby** skips the wait of up to 10 seconds that Samsung adds before installation when the device is warm. It is off by default.
- **Speed up package settings writes** coalesces queued full writes and copies the intent filter index in bulk at registration. It also reuses group IDs for shared UIDs within one write, and reuses prior permission write results when the permission implementation matches and permission data is unchanged. It is off by default.
- **CPU limits** are independent for installation, deferred compilation, and batch compilation, from the default up to the online core count. Other Android operations using the same ART profiles share the limits. Set every limit back to Default to restore the previous properties. Limits last across restarts while the module is enabled. After updating from an older build, open the app once to migrate existing CPU limits.

Every feature is resolved independently via DexKit with persistent caching, without relying on hardcoded device checks or fixed framework hash locks. Only features whose expected structure is verified are enabled, and re-analysis runs only after OS or firmware updates so normal boots stay lightweight.

The app list and CPU control require root. CPU control uses `resetprop`. Build with Android SDK 37.2 and Build Tools 37.0.0.
