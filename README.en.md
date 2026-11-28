# DexPilot

[日本語](README.md) · [Signed APK](https://github.com/OneUI-Mods/DexPilot/releases)

A Vector module for Galaxy devices running Android 17. Scope it to Android System and reload the framework once. Subsequent changes are made in the app.

- **Fast** uses the ART `verify` filter when an ordinary install would use the default `speed-profile` filter. It applies across stores, local APKs and ADB. First launch can take longer.
- **No ahead-of-time compilation** omits installation-time dexopt and regular background compilation.
- **Compile after installation** queues the app's primary DEX after a successful install and compiles it in the background once active installs finish.
- **Apps** shows primary-ABI dexopt status for installed apps. Manual compilation requests `speed` for primary DEX. A batch can stop after the current app.
- **Registration boost** is optional. On supported Galaxy firmware, it widens CPU eligibility only for the registration thread and only when recent CPU samples show spare capacity.
- **Skip thermal install standby** skips the wait of up to 10 seconds that Samsung adds before installation when the device is warm. It is off by default.
- **Speed up package settings writes** merges queued full saves and reuses Linux group IDs for shared UIDs within a single package list write on compatible firmware. On the SM-S948Q BZI9 build, it also reuses the previous write’s results when the relevant permission data matches and copies the intent filter index in bulk during registration. It is off by default.
- **CPU limits** are independent for installation, deferred compilation and batch compilation, from the default up to the online core count. Other Android operations using the same ART profiles share the limits. Set every limit back to Default to restore the previous properties. Limits last across restarts while the module is enabled. After updating from an older build, open the app once to migrate existing CPU limits.

The app list and CPU control require root. CPU control uses `resetprop`. The installation hook loads when it finds a matching Samsung ART implementation. Build with JDK 27, Android SDK 37.2 and Build Tools 37.0.0.
