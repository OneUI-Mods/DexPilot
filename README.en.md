# DexPilot

[日本語](README.md) · [Signed APK](https://github.com/OneUI-Mods/DexPilot/releases)

A Vector module for Galaxy devices running Android 17. Scope it to Android System and reload the framework once. Subsequent changes are made in the app.

- **Fast** skips install-time dexopt for ordinary installs and leaves later optimization to Android. It applies across stores, local APKs and ADB. First launch can take longer.
- **No ahead-of-time compilation** omits installation-time dexopt and regular background compilation.
- **Compile after installation** compiles primary DEX in the background after a successful install. A new install interrupts one compilation when two are running. The interrupted compilation retries once installs finish. APKs without code are skipped. When CPU load and thermal conditions allow, up to two apps compile at once within the configured after-install CPU limit. Modules that declare automatic Vector hot reload, and API 102 or later modules with one Java entry point that can be reloaded manually, are exempt.
- **Apps** shows primary-ABI dexopt status for installed apps. Search by app or package name and filter by compilation status. Manual compilation requests `speed` for primary DEX. The batch for partially compiled and uncompiled apps includes every app in those two states. A batch can stop after the current app.
- Compilation progress appears in a notification. Manual batches show the completed count and current app, with a Stop action that takes effect after the current app. Automatic post-install compilation also shows an in-progress notification. Android notification permission is required to display it.
- **Registration boost** is optional. On supported Galaxy firmware, it widens CPU eligibility only for the registration thread and only when recent CPU samples show spare capacity.
- **Skip thermal install standby** skips the wait of up to 10 seconds that Samsung adds before installation when the device is warm. It is off by default.
- **Speed up package settings writes** coalesces queued full writes and copies the intent filter index in bulk at registration on reviewed framework builds. It also reuses group IDs for shared UIDs within one write. Reusing results across writes requires a reviewed permission implementation and unchanged permission data. It is off by default.
- **CPU limits** are independent for installation, deferred compilation and batch compilation, from the default up to the online core count. Other Android operations using the same ART profiles share the limits. Set every limit back to Default to restore the previous properties. Limits last across restarts while the module is enabled. After updating from an older build, open the app once to migrate existing CPU limits.

The app list and CPU control require root. CPU control uses `resetprop`. The installation hook loads when it finds a matching Samsung ART implementation. Build with JDK 27, Android SDK 37.2 and Build Tools 37.0.0.
