# DexPilot

[日本語](../README.md) · [English](../README.en.md) · [한국어](README.ko.md) · [简体中文](README.zh-CN.md) · **繁體中文** · [Русский](README.ru.md) · [Português (Brasil)](README.pt-BR.md) · [Bahasa Indonesia](README.id.md) · [Türkçe](README.tr.md) · [Español](README.es.md)

DexPilot 是適用於 Android 17（API 37）以上 Galaxy 裝置的 Vector 模組，可彈性控制應用程式安裝時的 DEX 最佳化與背景編譯，兼顧安裝速度與執行效能。穩定版可透過 [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) 或 [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) 安裝與更新。

## 導入方式

於 Vector（libxposed API 102）啟用模組並勾選 Android 系統，初次導入請重新載入框架。之後即可在應用程式的**模式**畫面隨時切換。

## 主要功能

- **高速** — 略過一般安裝時的 DEX 最佳化，後續交由 Android 預設最佳化處理。適用於 Google Play、其他商店、手動 APK 與 ADB；首次啟動可能稍慢。
- **無預先編譯** — 同時略過安裝時 DEX 最佳化與定期背景自動編譯。
- **安裝完成後編譯** — 略過安裝時 DEX 最佳化，於系統回報安裝成功後在背景編譯主 DEX。雙工編譯期間若有新安裝開始，會暫停其中一項並於安裝結束後重試；無程式碼 APK 自動排除。CPU 與溫度條件允許時最多並行 2 項，且安裝後 CPU 上限同時套用於兩者。宣告 Vector 自動熱重載的模組與支援手動熱重載的 API 102+ 單一 Java 進入點模組不列入佇列。
- **應用程式清單** — 顯示已安裝應用程式主 ABI 的 DEX 狀態，支援以名稱／套件名搜尋並依編譯狀態篩選。**編譯**會對選定應用程式的主 DEX 請求 `speed`；**編譯部分與未編譯的應用程式**不受搜尋篩選限制，可於目前項目完成後停止，若因 Android 執行時間上限中斷亦可回到清單接續處理。
- **編譯通知** — 即時顯示編譯進度。手動批次編譯會顯示完成數與目前應用程式，並可由通知於目前項目完成後停止；安裝後自動編譯亦會顯示進行中通知（需授權通知權限）。
- **低負載註冊加速** — 近期 CPU 使用率尚有餘裕時，僅於套件註冊期間增加註冊執行緒可用核心（於**模式**啟用）。
- **略過發熱安裝等待** — 略過裝置偏熱時 Samsung 於安裝前加入的最長 10 秒等待（預設關閉）。
- **加速套件設定儲存** — 合併排程中的全量寫入與註冊寫入，並於註冊時批次複製 Intent 篩選器索引；除於同一次寫入重用共享 UID 群組 ID 外，在結構已驗證環境下若權限資料未變更亦重用上次儲存結果（預設關閉）。
- **CPU 限制** — 可分別為安裝時、安裝後編譯與批次編譯設定「預設」或至多線上 CPU 核心數。因套用於 ART 優先權設定檔，共用該設定檔的其他 Android 作業也會受影響；全部調回「預設」即可還原原屬性。模組啟用時重新開機後會自動還原；自舊版更新後請先開啟一次應用程式以移轉舊 CPU 上限。
- **Material You** — 透過開關即時在隨桌布變化的動態色彩（開）與預設藍色主題（關）間切換 Material 3 配色。
- **開源授權** — 以全螢幕清單呈現應用程式本體與開源函式庫，支援依名稱、授權或 ID 搜尋並複製全文。

## 相容性與開機循環保護

使用 DexKit 依功能動態解析 Hook 目標，僅啟用已確認結構相符的功能，不含固定機型檢查或框架雜湊限制。一般開機採用永久快取，僅於 OS 或韌體更新時重新解析；並整合共用執行階段（`xposed-runtime-kit`）提供當機保護與方法反最佳化。

**開機循環保護**（`SystemServerCrashGuard`）在 `system_server` 於 600 秒內連續 3 次未能完成啟動時，會自動停用全部 7 類 Hook。更新模組或 OS 版本時會自動重設；亦可在應用程式的**開機循環保護 → 重設保護狀態**手動重設，並於下次重新開機或重載時恢復。

## 支援語言

應用程式 UI 支援以下 10 種語言：

- 日本語 / English / 한국어 / 简体中文 / 繁體中文 / Русский / Português (Brasil) / Bahasa Indonesia / Türkçe / Español

可透過 Android 13 以上系統的個別應用程式語言設定（**設定 → 應用程式 → DexPilot → 語言**）獨立切換語言。

## 支援環境、建置與輕量化

- **支援環境** — 執行 Android 17（API 37）以上的 64 位元 Galaxy 裝置（`arm64-v8a`，`minSdk 37` / `targetSdk 37`）與 Vector（libxposed API 102）
- **Root 權限** — 應用程式清單與 CPU 限制需要 Root 權限，CPU 限制使用 `resetprop`。
- **開發環境** — Android SDK 37.2、Build Tools 37.0.0、JDK 17 以上
- **輕量化** — 正式版 APK 啟用 R8 程式碼與資源縮減，僅鎖定 `arm64-v8a` 並僅收錄支援的 10 種語言資源。

## 授權與相關連結

[MIT License](../LICENSE) · [OneUI Mods](https://github.com/OneUI-Mods) · [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) · [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) · [Issues](https://github.com/OneUI-Mods/DexPilot/issues)

## 支持開發

如果這個專案對你有幫助，歡迎透過 [GitHub Sponsors](https://github.com/sponsors/ryuya0124) 支持我的開發工作。

[![支持開發](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
