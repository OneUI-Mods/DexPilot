# DexPilot

[日本語](../README.md) · [English](../README.en.md) · [한국어](README.ko.md) · [简体中文](README.zh-CN.md) · [繁體中文](README.zh-TW.md) · [Русский](README.ru.md) · [Português (Brasil)](README.pt-BR.md) · **Bahasa Indonesia** · [Türkçe](README.tr.md) · [Español](README.es.md)

DexPilot adalah modul Vector untuk perangkat Galaxy dengan Android 17 (API 37) atau lebih baru. Modul ini memberi kendali terperinci atas optimasi DEX saat instalasi dan kompilasi latar belakang untuk menyeimbangkan kecepatan instalasi dan performa runtime. Instal atau perbarui rilis stabil melalui [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) atau [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest).

## Pengaturan awal

Di Vector (libxposed API 102), aktifkan modul, pilih Android System sebagai cakupan, lalu muat ulang framework sekali. Setelah itu, ganti mode langsung dari layar **Mode** di aplikasi.

## Fitur utama

- **Cepat** — Melewati dexopt saat instalasi biasa dan menyerahkan optimasi berikutnya ke Android. Berlaku untuk Google Play, toko lain, APK lokal, dan ADB. Pembukaan pertama mungkin sedikit lebih lama.
- **Tanpa kompilasi awal** — Melewati dexopt saat instalasi maupun kompilasi latar belakang berkala.
- **Kompilasi setelah instalasi** — Melewati dexopt saat instalasi lalu mengompilasi DEX utama di latar belakang setelah Android melaporkan instalasi berhasil. Jika instalasi baru masuk saat dua kompilasi berjalan, salah satunya dijeda dan dicoba ulang setelah instalasi selesai. APK tanpa kode dilewati. Saat beban CPU dan suhu memungkinkan, hingga dua aplikasi dikompilasi bersamaan dengan batas CPU pasca-instalasi berlaku untuk keduanya. Modul dengan hot reload otomatis Vector dan modul API 102+ ber-entry Java tunggal yang mendukung hot reload manual dikecualikan dari antrean.
- **Aplikasi** — Menampilkan status dexopt ABI utama aplikasi terpasang dengan pencarian nama/paket dan filter status. **Kompilasi** meminta `speed` untuk DEX utama aplikasi terpilih; **Kompilasi aplikasi parsial & belum dikompilasi** memproses seluruh aplikasi terkait tanpa terpengaruh filter. Proses massal dapat dihentikan setelah aplikasi saat ini atau dilanjutkan kembali jika terhenti oleh batas waktu Android.
- **Notifikasi kompilasi** — Menampilkan progres secara langsung. Kompilasi massal manual menunjukkan jumlah selesai, aplikasi saat ini, dan tombol hentikan setelah selesai; kompilasi otomatis pasca-instalasi juga menampilkan notifikasi progres (memerlukan izin notifikasi).
- **Percepatan pendaftaran saat beban rendah** — Menambah inti CPU yang tersedia untuk thread pendaftaran paket selama pendaftaran ketika sampel CPU terbaru masih longgar (aktifkan di layar **Mode**).
- **Lewati jeda instalasi termal** — Melewati tunggu hingga 10 detik yang ditambahkan Samsung sebelum instalasi saat perangkat hangat (nonaktif secara default).
- **Percepat penulisan pengaturan paket** — Menggabungkan penulisan penuh yang tertunda dengan penulisan pendaftaran dan menyalin indeks intent filter sekaligus; juga memakai ulang ID grup untuk shared UID serta hasil penulisan izin sebelumnya bila struktur sesuai dan data izin tidak berubah (nonaktif secara default).
- **Batas CPU** — Batas terpisah untuk instalasi, kompilasi pasca-instalasi, dan kompilasi massal (Default atau hingga jumlah inti CPU aktif). Karena memakai profil prioritas ART, batas ini juga memengaruhi proses Android lain dengan profil yang sama. Mengembalikan semua ke Default memulihkan properti asli. Batas tersimpan dipulihkan setelah reboot selama modul aktif; setelah memperbarui dari versi lama, buka aplikasi sekali untuk migrasi batas lama.
- **Material You** — Mengganti skema Material 3 secara instan antara Dynamic Color dari wallpaper (aktif) dan tema biru standar (nonaktif).
- **Lisensi sumber terbuka** — Menampilkan aplikasi dan pustaka sumber terbuka dalam daftar layar penuh dengan pencarian dan salin teks lengkap.

## Kompatibilitas dan perlindungan bootloop

DexKit mendeteksi target hook secara dinamis untuk setiap fitur dan hanya mengaktifkan fitur yang strukturnya terverifikasi, tanpa pemeriksaan model keras atau hash framework tetap. Boot normal memakai cache permanen dan pemindaian ulang hanya berjalan setelah pembaruan OS atau firmware. Pustaka bersama `xposed-runtime-kit` menyediakan perlindungan crash dan deoptimisasi.

**Perlindungan bootloop** (`SystemServerCrashGuard`) otomatis menjeda seluruh tujuh grup hook jika `system_server` gagal menyelesaikan startup tiga kali berturut-turut dalam 600 detik. Pembaruan modul atau build OS otomatis mereset perlindungan; Anda juga dapat meresetnya secara manual melalui **Perlindungan bootloop → Reset perlindungan crash** di aplikasi agar hook aktif lagi pada reboot atau muat ulang berikutnya.

## Bahasa yang didukung

Antarmuka aplikasi mendukung 10 bahasa:

- 日本語 / English / 한국어 / 简体中文 / 繁體中文 / Русский / Português (Brasil) / Bahasa Indonesia / Türkçe / Español

Anda dapat mengganti bahasa khusus aplikasi melalui pengaturan bahasa per aplikasi Android 13+ (**Pengaturan → Aplikasi → DexPilot → Bahasa**).

## Persyaratan, build, dan efisiensi ukuran

- **Persyaratan** — Perangkat Galaxy 64-bit (`arm64-v8a`) dengan Android 17 (API 37) atau lebih baru (`minSdk 37` / `targetSdk 37`) dan Vector (libxposed API 102)
- **Akses root** — Daftar aplikasi dan batas CPU memerlukan root; batas CPU menggunakan `resetprop`.
- **Lingkungan build** — Android SDK 37.2, Build Tools 37.0.0, dan JDK 17+
- **Optimasi APK** — Build rilis memakai R8 code & resource shrinking, menargetkan `arm64-v8a` saja, dan hanya menyertakan 10 bahasa yang didukung.

## Lisensi dan tautan

[MIT License](../LICENSE) · [OneUI Mods](https://github.com/OneUI-Mods) · [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) · [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) · [Issues](https://github.com/OneUI-Mods/DexPilot/issues)

## Dukung pengembangan

Jika proyek ini bermanfaat bagi Anda, Anda bisa mendukung pengembangannya melalui [GitHub Sponsors](https://github.com/sponsors/ryuya0124).

[![Dukung pengembangan](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
