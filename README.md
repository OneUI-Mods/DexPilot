# DexPilot

**日本語** · [English](README.en.md) · [한국어](docs/README.ko.md) · [简体中文](docs/README.zh-CN.md) · [繁體中文](docs/README.zh-TW.md) · [Русский](docs/README.ru.md) · [Português (Brasil)](docs/README.pt-BR.md) · [Bahasa Indonesia](docs/README.id.md) · [Türkçe](docs/README.tr.md) · [Español](docs/README.es.md)

DexPilot は Android 17（API 37）以降の Galaxy 向け Vector モジュールです。アプリのインストール時の DEX 最適化やバックグラウンドコンパイルを柔軟に制御し、インストール速度と実行性能のバランスを調整できます。安定版は [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) または [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) から導入・更新できます。

## 導入

Vector（libxposed API 102）でモジュールを有効にして Android システムを対象に選び、初回はフレームワークを読み込み直します。以降はアプリの「モード」画面から設定を切り替えられます。

## 主な機能

- **高速** — 通常のインストール時の DEX 最適化を省き、インストール後は Android 標準の最適化に任せます。Google Play、他のストア、手動の APK、ADB が対象です。初回起動が長くなる場合があります。
- **事前コンパイルなし** — インストール時の DEX 最適化と定期自動コンパイルを省きます。
- **完了後にコンパイル** — インストール時の DEX 最適化を省き、インストールの成功通知後に主 DEX をバックグラウンドでコンパイルします。並行処理中に次のインストールが始まると、片方を中断し、インストール終了後に再試行します。コードのない APK はコンパイル対象から外します。CPU の空きが多く温度に余裕がある場合は最大 2 件を並行処理し、完了後コンパイルの CPU 上限は両方に適用されます。Vector の自動ホット更新を宣言したモジュールと、手動ホット更新が可能な API 102 以降の単一 Java エントリのモジュールは、このキューの対象外です。
- **アプリ一覧** — インストール済みアプリの主 ABI の DEX 状態を表示します。アプリ名・パッケージ名で検索し、コンパイル状態で絞り込めます。「コンパイル」は該当アプリの主 DEX に `speed` を要求します。「一部・未コンパイルのアプリをコンパイル」は、検索や絞り込みに関わらず、一部コンパイル済みと未コンパイルのアプリを対象にします。一括処理は現在のアプリが完了した時点で停止でき、Android の実行時間上限で中断された場合はアプリ一覧から残りの処理を再開できます。
- **コンパイル通知** — 処理中の進捗を通知に表示します。一括手動コンパイルは完了件数と現在のアプリを表示し、通知から現在のアプリの完了後に停止できます。インストール後の自動コンパイル中も進行中の通知を表示します。通知の表示には Android の通知権限が必要です。
- **低負荷時の登録高速化** — 直近の CPU 使用率に余裕がある場合に、パッケージ登録スレッドが使えるコアを登録中だけ増やします。「モード」から有効にできます。
- **発熱時のインストール待機を省く** — 端末が高温のときに Samsung がインストール前に入れる最長 10 秒の待機を省きます。既定はオフです。
- **パッケージ設定の保存を高速化** — 予約済みの全件保存を登録時の保存とまとめ、登録時の Intent フィルター索引をまとめてコピーします。保存中の共有 UID のグループ ID 再利用に加え、対象実装の構造が確認できた環境では権限情報が同じ場合に直前の保存結果も再利用します。既定はオフです。
- **CPU 制限** — インストール時、完了後、一括コンパイルごとに、既定またはオンライン CPU コア数まで選べます。ART の優先度別プロファイルを使うため、同じプロファイルを使う Android の処理にも反映されます。全項目を「既定」に戻すと元のプロパティを復元します。設定は保存され、モジュールが有効なら再起動後に復元されます。旧版から更新した場合は、以前の CPU 上限を移行するため、更新後にアプリを一度開いてください。
- **Material You** — スイッチで Material 3 の配色を壁紙に連動する Dynamic Color（オン）と標準のブルーテーマ（オフ）の間で即座に切り替えられます。
- **オープンソースライセンス** — アプリ本体と使用しているオープンソースライブラリを全画面の一覧にまとめて表示します。名前・ライセンス・ID で検索し、ライセンス本文をコピーできます。

## 互換性とブートループ保護

DexKit で機能ごとにフック対象を動的に解決し、想定した構造を確認できた機能だけを有効にします。固定の機種チェックやフレームワークのハッシュ値による制限はありません。通常起動時は永続キャッシュを使い、OS やファームウェアの更新時だけ再解析します。共通ランタイム（`xposed-runtime-kit`）によるクラッシュ保護と最適化対策も備えています。

**ブートループ保護**（`SystemServerCrashGuard`）は、`system_server` の起動が 600 秒以内に 3 回連続で完了しなかった場合、全 7 系統のフックを自動で抑止します。モジュールまたは OS ビルドの更新時に保護状態は自動でリセットされます。アプリの **ブートループ保護** で **保護状態をリセット** を選ぶと、次回の再起動またはリロード時にフックが再開されます。

## 対応言語

アプリの UI は以下の 10 言語に対応しています。

- 日本語 / English / 한국어 / 简体中文 / 繁體中文 / Русский / Português (Brasil) / Bahasa Indonesia / Türkçe / Español

Android 13 以降の OS「アプリの言語」設定（**設定 → アプリ → DexPilot → 言語**）からアプリ単位で言語を切り替えられます。

## 対応環境・ビルド・軽量化

- **対応環境** — Android 17（API 37）以降の 64 ビット Galaxy 端末（`arm64-v8a`、`minSdk 37` / `targetSdk 37`）、Vector（libxposed API 102）
- **root 権限** — アプリ一覧と CPU 制限には root 権限が必要で、CPU 制限では `resetprop` を使います。
- **開発環境** — Android SDK 37.2、Build Tools 37.0.0、JDK 17 以上
- **軽量化** — リリース APK は R8 によるコード圧縮とリソース縮小に加え、対応 ABI を `arm64-v8a` に、収録言語を対応する 10 言語に絞って軽量化しています。

## ライセンス・関連リンク

[MIT License](LICENSE) · [OneUI Mods](https://github.com/OneUI-Mods) · [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) · [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) · [Issues](https://github.com/OneUI-Mods/DexPilot/issues)

## 開発を応援する

このプロジェクトが役に立ったら、[GitHub Sponsors](https://github.com/sponsors/ryuya0124) で開発を応援していただけるとうれしいです。

[![開発を応援する](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
