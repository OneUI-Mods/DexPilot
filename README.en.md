# DexPilot

[日本語](README.md) · [Signed APK](https://github.com/OneUI-Mods/DexPilot/releases)

A Vector module for Galaxy devices running Android 17. Scope it to Android System and reload the framework once. Subsequent changes are made in the app.

- **Fast** uses the ART `verify` filter when an ordinary install would use the default `speed-profile` filter. It applies across stores, local APKs and ADB. First launch can take longer.
- **No ahead-of-time compilation** omits installation-time dexopt and regular background compilation.
- **Compile after installation** compiles the app's primary DEX in the background after a successful installation.
- **Apps** shows primary-ABI dexopt status for installed apps. Manual compilation requests `speed` for primary DEX. A batch can stop after the current app.
- **CPU limits** are independent for installation, deferred compilation and batch compilation, from the default up to the online core count. Other Android operations using the same ART profiles share the limits. Set every limit back to Default to restore the previous properties. Limits last until restart.

The app list and CPU control require root. CPU control uses `resetprop`. The installation hook loads when it finds a matching Samsung ART implementation. Build with JDK 27, Android SDK 37.2 and Build Tools 37.0.0.
