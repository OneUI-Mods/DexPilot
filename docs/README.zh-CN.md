# DexPilot

[日本語](../README.md) · [English](../README.en.md) · [한국어](README.ko.md) · **简体中文** · [繁體中文](README.zh-TW.md) · [Русский](README.ru.md) · [Português (Brasil)](README.pt-BR.md) · [Bahasa Indonesia](README.id.md) · [Türkçe](README.tr.md) · [Español](README.es.md)

DexPilot 是面向 Android 17（API 37）及以上 Galaxy 设备的 Vector 模块，可灵活控制应用安装时的 DEX 优化与后台编译，兼顾安装速度与运行性能。可通过 [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) 或 [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) 安装和更新稳定版。

## 安装与启用

在 Vector（libxposed API 102）中启用本模块，将作用域选为 Android 系统，并在首次启用时重载框架。此后即可在应用的**模式**页面中自由切换。

## 主要功能

- **极速** — 跳过常规安装时的 DEX 优化，将后续优化交由 Android 系统默认机制处理。适用于 Google Play、其他应用商店、本地 APK 与 ADB 安装；首次启动可能稍慢。
- **无预先编译** — 同时跳过安装时 DEX 优化与定期后台自动编译。
- **安装完成后编译** — 跳过安装时 DEX 优化，在系统通知安装成功后于后台编译主 DEX。双任务并行期间若开始新安装，会暂停其中一项并在安装完成后重试；无代码 APK 自动跳过。当 CPU 与温度充裕时最多并行编译 2 项，且安装后 CPU 上限同时作用于两者。声明了 Vector 自动热重载的模块，以及支持手动热重载的 API 102+ 单 Java 入口模块不进入此队列。
- **应用列表** — 显示已安装应用主 ABI 的 DEX 编译状态，支持按应用名/包名搜索及按编译状态筛选。点击**编译**可为单个应用主 DEX 请求 `speed`；**编译部分编译与未编译应用**不受当前搜索筛选限制，支持当前应用完成后停止，若因 Android 执行时长限制中断也可回到应用列表继续。
- **编译通知** — 实时展示编译进度。手动批量编译显示已完成数量与当前应用，并支持从通知栏在当前应用完成后停止；安装后自动编译同样显示进行中通知（需授予通知权限）。
- **低负载注册加速** — 当近期 CPU 使用率有富余时，在包注册阶段临时增加注册线程可用核心（可在**模式**中开启）。
- **跳过发热安装等待** — 跳过设备温度较高时 Samsung 在安装前加入的最长 10 秒等待（默认关闭）。
- **加速包配置保存** — 将排队中的全量保存与注册保存合并，并在注册时批量复制 Intent 过滤器索引；除在同一次保存中复用共享 UID 的组 ID 外，在结构已验证的环境下若权限信息未变还会复用上次保存结果（默认关闭）。
- **CPU 限制** — 可分别针对安装时、安装后编译、批量编译设置“默认”或不超过在线核心数的上限。由于使用 ART 优先级配置文件，同样会影响共享该配置的其他 Android 操作；全部恢复“默认”即还原原属性。模块启用时重启会自动恢复已保存限制；从旧版升级后请先打开一次应用以迁移旧 CPU 上限。
- **Material You** — 通过开关在跟随壁纸的动态配色（开）与默认蓝色主题（关）之间即时切换 Material 3 配色。
- **开源许可** — 全屏统一展示应用本体与开源库列表，支持按名称、协议或 ID 搜索并复制全文。

## 兼容性与防无限重启保护

使用 DexKit 按功能动态解析 Hook 目标，仅启用已确认结构相符的功能，无硬编码机型校验或固定框架哈希限制。常规启动直接使用持久化缓存，仅在系统或固件更新时重新分析；同时集成公共运行时（`xposed-runtime-kit`）提供崩溃保护与方法去优化。

**防无限重启保护**（`SystemServerCrashGuard`）会在 600 秒内连续 3 次 `system_server` 启动未完成时，自动暂停全部 7 组 Hook。更新模块或系统构建时会自动重置保护状态；也可在应用的**防无限重启保护 → 重置保护状态**中手动重置，下次重启或重载时恢复生效。

## 支持语言

应用界面支持以下 10 种语言：

- 日本語 / English / 한국어 / 简体中文 / 繁體中文 / Русский / Português (Brasil) / Bahasa Indonesia / Türkçe / Español

支持通过 Android 13 及以上系统的应用独立语言设置（**设置 → 应用程序 → DexPilot → 语言**）按应用切换语言。

## 运行环境、构建与轻量化

- **支持环境** — 运行 Android 17（API 37）及以上的 64 位 Galaxy 设备（`arm64-v8a`，`minSdk 37` / `targetSdk 37`）与 Vector（libxposed API 102）
- **Root 权限** — 应用列表与 CPU 限制需要 Root 权限，其中 CPU 限制使用 `resetprop`。
- **开发环境** — Android SDK 37.2、Build Tools 37.0.0、JDK 17 及以上
- **轻量化** — 正式版 APK 启用 R8 代码与资源压缩，仅包含 `arm64-v8a` ABI 以及支持的 10 种语言资源。

## 许可协议与相关链接

[MIT License](../LICENSE) · [OneUI Mods](https://github.com/OneUI-Mods) · [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) · [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) · [Issues](https://github.com/OneUI-Mods/DexPilot/issues)

## 支持开发

如果这个项目对你有帮助，欢迎通过 [GitHub Sponsors](https://github.com/sponsors/ryuya0124) 支持我的开发工作。

[![支持开发](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
