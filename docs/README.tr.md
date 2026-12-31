# DexPilot

[日本語](../README.md) · [English](../README.en.md) · [한국어](README.ko.md) · [简体中文](README.zh-CN.md) · [繁體中文](README.zh-TW.md) · [Русский](README.ru.md) · [Português (Brasil)](README.pt-BR.md) · [Bahasa Indonesia](README.id.md) · **Türkçe** · [Español](README.es.md)

DexPilot, Android 17 (API 37) ve üzeri Galaxy cihazlar için geliştirilmiş bir Vector modülüdür. Kurulum hızı ile çalışma performansı arasında denge kurmak için kurulum sırasındaki DEX optimizasyonunu ve arka plan derlemesini ayrıntılı olarak yönetir. Kararlı sürümü [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) veya [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) üzerinden kurup güncelleyebilirsiniz.

## Kurulum

Vector (libxposed API 102) içinde modülü etkinleştirip Android Sistemi hedefini seçin ve çerçeveyi bir kez yeniden yükleyin. Ardından uygulamanın **Mod** ekranından ayarları değiştirebilirsiniz.

## Özellikler

- **Hızlı** — Normal kurulumlarda kurulum anı dexopt işlemini atlar ve sonraki optimizasyonu Android’e bırakır. Google Play, diğer mağazalar, yerel APK’lar ve ADB için geçerlidir; ilk açılış biraz daha uzun sürebilir.
- **Ön derleme yok** — Kurulum anı dexopt ile düzenli arka plan derlemesini devre dışı bırakır.
- **Kurulum sonrası derle** — Kurulum anı dexopt’u atlar ve Android başarılı kurulumu bildirdiğinde ana DEX’i arka planda derler. İki derleme paralel çalışırken yeni kurulum başlarsa biri duraklatılıp kurulum sonrası yeniden denenir; kod içermeyen APK’lar atlanır. CPU ve sıcaklık uygunsa en fazla iki uygulama aynı anda derlenir ve kurulum sonrası CPU sınırı ikisine de uygulanır. Otomatik Vector sıcak yeniden yükleme bildiren modüller ile manuel sıcak yeniden yüklemeyi destekleyen tek Java girişli API 102+ modüller kuyruğa alınmaz.
- **Uygulamalar** — Yüklü uygulamaların ana ABI dexopt durumunu gösterir; ad/paket araması ve derleme durumu filtresi sunar. **Derle** seçili uygulamanın ana DEX’i için `speed` ister; **Kısmi ve derlenmemiş uygulamaları derle** mevcut arama veya filtreden bağımsız olarak ilgili tüm uygulamaları işler. Toplu işlem mevcut uygulama bittikten sonra durdurulabilir veya Android süre sınırında kesilirse kaldığı yerden sürdürülebilir.
- **Derleme bildirimleri** — Canlı ilerleme gösterir. Manuel toplu derlemede tamamlanan sayı, geçerli uygulama ve ardından durdurma eylemi görünür; otomatik kurulum sonrası derleme de ilerleme bildirimi gösterir (bildirim izni gerekir).
- **Düşük yükte kayıt hızlandırma** — Yakın CPU kullanımı düşükken paket kayıt iş parçacığına kayıt sırasında daha fazla çekirdek açar (**Mod** ekranından etkinleştirilir).
- **Termal kurulum beklemesini atla** — Cihaz sıcakken Samsung’un kurulum öncesi eklediği 10 saniyeye varan beklemeyi atlar (varsayılan kapalı).
- **Paket ayarları yazımını hızlandır** — Kuyruktaki tam yazımları kayıt yazımıyla birleştirir ve intent filtresi dizinini toplu kopyalar; tek yazımda paylaşılan UID grup kimliklerini ve yapı doğrulanıp izin verisi değişmediyse önceki yazım sonucunu yeniden kullanır (varsayılan kapalı).
- **CPU sınırları** — Kurulum, kurulum sonrası ve toplu derleme için bağımsız olarak Varsayılan veya çevrimiçi çekirdek sayısına kadar sınır seçilebilir. ART öncelik profillerini kullandığından aynı profili kullanan diğer Android işlemlerini de etkiler. Hepsi Varsayılan yapıldığında özgün özellikler geri yüklenir; modül etkinken kayıtlı sınırlar yeniden başlatma sonrası geri yüklenir. Eski sürümden güncellediyseniz eski sınırları taşımak için uygulamayı bir kez açın.
- **Material You** — Material 3 renk düzenini duvar kağıdına bağlı Dynamic Color (açık) ile standart mavi tema (kapalı) arasında anında değiştirir.
- **Açık kaynak lisansları** — Uygulama ve kitaplık lisanslarını tam ekran listede sunar; ad, lisans veya kimlikle arama ve tam metin kopyalama sağlar.

## Uyumluluk ve açılış döngüsü koruması

DexKit her özellik için hook hedeflerini dinamik olarak bulur ve yalnızca beklenen yapısı doğrulanan özellikleri etkinleştirir; sabit cihaz kontrolü veya sabit çerçeve karması içermez. Normal açılışlarda kalıcı önbellek kullanılır, yalnızca OS veya donanım yazılımı güncellendiğinde yeniden analiz yapılır. Ortak `xposed-runtime-kit` kitaplığı çökme koruması ve deoptimizasyon sağlar.

**Açılış döngüsü koruması** (`SystemServerCrashGuard`), `system_server` 600 saniye içinde art arda 3 kez açılışı tamamlayamazsa 7 hook grubunun tamamını otomatik duraklatır. Modül veya OS yapısı güncellendiğinde otomatik sıfırlanır; uygulamada **Açılış döngüsü koruması → Çökme korumasını sıfırla** seçilerek sonraki yeniden başlatmada hook’lar yeniden etkinleştirilebilir.

## Desteklenen diller

Uygulama arayüzü şu 10 dili destekler:

- 日本語 / English / 한국어 / 简体中文 / 繁體中文 / Русский / Português (Brasil) / Bahasa Indonesia / Türkçe / Español

Android 13+ uygulama bazlı dil ayarları (**Ayarlar → Uygulamalar → DexPilot → Dil**) üzerinden uygulama dilini ayrı olarak seçebilirsiniz.

## Gereksinimler, derleme ve boyut optimizasyonu

- **Gereksinimler** — Android 17 (API 37) veya üzeri (`minSdk 37` / `targetSdk 37`) 64 bit Galaxy cihaz (`arm64-v8a`) ve Vector (libxposed API 102)
- **Root erişimi** — Uygulama listesi ve CPU sınırları root gerektirir; CPU sınırları `resetprop` kullanır.
- **Derleme ortamı** — Android SDK 37.2, Build Tools 37.0.0 ve JDK 17+
- **APK optimizasyonu** — Sürüm derlemesi R8 kod/kaynak küçültme uygular, yalnızca `arm64-v8a` hedefler ve yalnızca desteklenen 10 dil kaynağını içerir.

## Lisans ve bağlantılar

[MIT License](../LICENSE) · [OneUI Mods](https://github.com/OneUI-Mods) · [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) · [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) · [Issues](https://github.com/OneUI-Mods/DexPilot/issues)

## Geliştirmeye destek olun

Bu projeyi yararlı bulduysanız çalışmalarıma [GitHub Sponsors](https://github.com/sponsors/ryuya0124) üzerinden destek olabilirsiniz.

[![Geliştirmeye destek olun](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
