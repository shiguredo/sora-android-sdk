# libwebrtc を m160.8195.0.1 に更新する

- Created: 2026-12-17
- Completed: 2026-12-17
- Branch: feature/update-libwebrtc-m160
- Polished: 2026-12-17

## 目的

`libwebrtc` を `m156.8078.5.1` から `m160.8195.0.1` に更新する。M160 では Android のログ API が `Logging.enableLogToDebugOutput` などから `LoggingConfig` と `Logging.initialize` に置き換えられ、SDK のログ初期化の移行が必須である。M156 以降の upstream の修正と、M160 で変更された Android Java API に追従する。

更新先: <https://github.com/shiguredo-webrtc-build/webrtc-build/releases/tag/m160.8195.0.1>

## 現状

- `gradle/libs.versions.toml` の `[versions].libwebrtc` は `m156.8078.5.1` で、`[libraries].webrtc-build` は `com.github.shiguredo-webrtc-build:webrtc-build` を `version.ref = "libwebrtc"` で参照している。
- 現行の `m156.8078.5.1` は 2026-10-21 公開で、`WEBRTC_READABLE_VERSION=M156.8078@{#5}`、`WEBRTC_COMMIT=2a990ce0ccd00a3ad449f2201a8e5c2dad53177d` である。
- 更新先の `m160.8195.0.1` は 2026-12-07 公開で、`WEBRTC_VERSION=160.8195.0`、`WEBRTC_READABLE_VERSION=M160.8195@{#0}`、`WEBRTC_COMMIT=af168e84bf68c2224eb4646cb142d0552276cf8e` である。JitPack の POM と AAR が取得できることを確認済みである。
- `sora-android-sdk/build.gradle.kts` は `libs.versions.libwebrtc` から先頭の `m` を除いた値を `BuildConfig.LIBWEBRTC_VERSION` に埋め込み、`SDKInfo.libwebrtcInfo()` は `WebrtcBuildVersion` と組み合わせて connect メッセージの `libwebrtc` フィールドを生成する。更新後は `Shiguredo-build M160 (160.8195.0.1 af168e8)` になる。
- `PeerChannelImpl.initializeIfNeeded` は `SoraLogger.libwebrtcLogEnabled` が true のときに、`PeerConnectionFactory.initialize()` の後に `Logging.enableLogToDebugOutput(Logging.Severity.LS_INFO)` を呼んでいる。M160 の AAR ではこのメソッドが削除されているため、このままではコンパイルできない。`SoraLogger` の KDoc も同メソッドを参照している。
- `PeerConnection.createSender` や `JNILogging` も削除されているが、SDK 内に利用箇所はない。
- M156 で専用の worker thread が廃止された件は Android に影響しない。M155 の [peer_connection_factory.cc](https://webrtc.googlesource.com/src/+/c4f21b1f91386bae6d710540976dff5aae67b3c5/sdk/android/src/jni/pc/peer_connection_factory.cc) は専用の `worker_thread` を生成していたが、M156 と M160 の [peer_connection_factory.cc](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/sdk/android/src/jni/pc/peer_connection_factory.cc) は `worker_thread = nullptr` で factory を生成し、`OwnedFactoryAndThreads::worker_thread()` が network thread を返す。現行の `m156.8078.5.1` と更新先の `m160.8195.0.1` は同じ実装であり、SDK も worker thread を直接参照していない。
- `README.md` の libwebrtc バッジは `156.8078` / `branch-heads/8078`、`skills/sora-android-sdk/SKILL.md` は `156.8078.5.1` / `m156.8078.5.1` のままである。

## 変更点と影響範囲

M156 と M160 の AAR の `classes.jar` の比較、および M160 の [Logging.java](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/rtc_base/java/src/org/webrtc/Logging.java) と [LoggingConfig.java](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/rtc_base/java/src/org/webrtc/LoggingConfig.java) の確認結果を示す。

| 変更 | 該当する SDK の箇所 | 影響 |
| --- | --- | --- |
| Android のログ API の置き換え (M160) | `PeerChannelImpl.initializeIfNeeded`、`SoraLogger` | `Logging.enableLogToDebugOutput`、`Logging.enableLogThreads`、`Logging.enableLogTimeStamps` が削除され、`LoggingConfig` と `Logging.initialize(LoggingConfig)` が追加された。SDK の現在の実装は削除済みメソッドを呼んでおりコンパイルできない |
| `Logging.initialize` のプロセス全体の制約 (M160) | `PeerChannelImpl.initializeIfNeeded`、`SoraLogger.libwebrtcLogEnabled` | `Logging.initialize` はプロセスで 1 回だけ有効で、`PeerConnectionFactory.initialize` より前に呼ぶ契約である。既にログが初期化されている場合は false を返し、設定は反映されない。native ライブラリ読み込み前に呼んだ設定も、読み込み時に native コードが先にログを出力していれば無視され、libwebrtc の `Logging` が警告を出力する |
| sink 注入 API の置き換え (M160) | なし | `PeerConnectionFactory.InitializationOptions.Builder.setInjectableLogger(Loggable, Severity)` が削除された。sink は `LoggingConfig.Builder.addSink(Loggable)` で `Logging.initialize` 時に登録する形になり、プロセス終了まで解除できない。SDK 内に利用箇所はない |
| `PeerConnection.createSender` の削除 (M160) | なし | SDK 内に利用箇所はない |
| 専用 worker thread の廃止 (M156) | なし | Android の `PeerConnectionFactory` は M156 時点で既に network thread を worker thread として使っており、追加対応は不要である |

### 公開 API への影響

- `SoraLogger.libwebrtcLogEnabled` のシグネチャと既定値は変わらない。既存の呼び出しは変更不要である。
- `Logging.initialize` はプロセスで 1 回だけ有効である。アプリや他のライブラリが先に WebRTC のログを初期化している場合、`SoraLogger.libwebrtcLogEnabled = true` を設定しても SDK からはログ設定を反映できない。`Logging.initialize()` が false を返した場合は SDK が `SoraLogger.w` で警告を出力し (`SoraLogger.enabled` が true のときに logcat に出力される)、ネイティブコードが先にログを出力して設定が無視される場合は libwebrtc の `Logging` が警告を出力する。いずれの場合も SDK はクラッシュせず接続処理を継続する。
- SDK が先にログを初期化した場合、同じプロセス内の他のコードが後から `Logging.initialize` を呼んでも設定は反映されない。SDK は `SoraLogger.libwebrtcLogEnabled` が false のときは `Logging.initialize` を呼ばず、他のコードの初期化を妨げない。
- libwebrtc が削除した `Logging.enableLogToDebugOutput`、`Logging.enableLogThreads`、`Logging.enableLogTimeStamps`、`PeerConnectionFactory.InitializationOptions.Builder.setInjectableLogger` をアプリが直接利用している場合は、`LoggingConfig` と `Logging.initialize` へ移行する必要がある。ログ出力先を注入していた場合は `LoggingConfig.Builder.addSink` へ移行する。sink はプロセス終了まで解除できず、ログ出力スレッドから同期されずに呼ばれるため、thread-safe に実装する必要がある。

## 設計方針

- `gradle/libs.versions.toml` の `[versions].libwebrtc` を `m160.8195.0.1` に更新する。依存座標とバージョン参照は変更しない。
- `PeerChannelImpl.initializeIfNeeded` のログ初期化を新しい `LoggingConfig` API に移行する。`Logging.initialize()` は `PeerConnectionFactory.initialize()` より前に呼び、プロセスで一度だけ初期化する既存の経路を維持する。
  - `SoraLogger.libwebrtcLogEnabled` が true のときは、`LoggingConfig.builder().setDebugSeverity(Logging.Severity.LS_INFO).build()` を `Logging.initialize()` に渡す。
  - `Logging.initialize()` が false を返した場合は再試行せず、`SoraLogger.w` で英語の警告を出力したうえで接続処理を継続する。`SoraLogger.w` は `SoraLogger.enabled` が true のときに logcat に出力される。
  - `SoraLogger.libwebrtcLogEnabled` が false のときは `Logging.initialize()` を呼ばない。これにより、release ビルドの libwebrtc の既定動作を維持し、アプリや他のライブラリが独自にログを初期化できる状態を保つ。
- `SoraLogger` の KDoc を新しい API とプロセス全体の制約に合わせて更新する。`Logging.enableLogToDebugOutput` の記述を削除し、`Logging.initialize` がプロセスで 1 回だけ有効であること、他のコードが先に初期化している場合は設定が反映されないこと、`SoraLogger.libwebrtcLogEnabled` が false のときは SDK から `Logging.initialize` を呼ばないことを記載する。
- `skills/sora-android-sdk/SKILL.md` の依存バージョンと JDK 要件の説明を `m160.8195.0.1` / `160.8195.0.1` に更新する。あわせて `SoraLogger.libwebrtcLogEnabled` の説明に新しいログ初期化の制約を追記する。
- `CHANGES.md` の `## develop` に `[UPDATE] libwebrtc を 160.8195.0.1 に上げる` を追加する。libwebrtc のログ API の変更、`SoraLogger.libwebrtcLogEnabled` の既存の呼び出しは変更不要であること、プロセス全体の初期化制約、削除されたログ API を直接利用している場合の移行先を記載する。
- `README.md` のバッジを `libwebrtc-160.8195` / `branch-heads/8195` に更新する。
- 更新先は指定の `m160.8195.0.1` とし、より新しい M161 への更新は本 issue の対象外とする。

## 完了条件

- `gradle/libs.versions.toml` の `[versions].libwebrtc` が `m160.8195.0.1` になっていること。
- JitPack から `com.github.shiguredo-webrtc-build:webrtc-build:m160.8195.0.1` を解決し、JDK 25 で `./gradlew build` が成功すること。
- SDK から `Logging.enableLogToDebugOutput` への参照がなくなり、`Logging.enableLogThreads` と `Logging.enableLogTimeStamps` への参照もないこと。`Logging.initialize` が `PeerConnectionFactory.initialize` より前に呼ばれること。
- `SoraLogger.libwebrtcLogEnabled` が true のとき、SDK がプロセスで最初にログを初期化する場合は libwebrtc のログが logcat に出力され、false のときは SDK から `Logging.initialize` を呼ばず、libwebrtc の既定動作を維持すること。
- `Logging.initialize()` が false を返した場合に、`SoraLogger.libwebrtcLogEnabled` が true でもクラッシュせず、`SoraLogger.enabled` が true のときに設定が反映されない旨の警告が SDK のログに出力されること。ネイティブコードが先にログを出力して設定が無視される場合は libwebrtc の `Logging` が警告を出力することをドキュメントに記載すること。SDK が先に初期化した場合に他のコードの `Logging.initialize` が反映されない制約がドキュメントに記載されていること。
- 既存の単体テストと E2E テスト (`pixelApi35AndroidE2ETest`) が成功すること。
- `SDKInfo.libwebrtcInfo()` が `Shiguredo-build M160 (160.8195.0.1 af168e8)` を返すこと。
- `README.md`、`skills/sora-android-sdk/SKILL.md`、`SoraLogger` の KDoc、`CHANGES.md` が新しいバージョンとログ初期化の制約に更新されていること。

## 変更対象ファイル

- `gradle/libs.versions.toml`
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/rtc/PeerChannel.kt`
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/util/SoraLogger.kt`
- `README.md`
- `skills/sora-android-sdk/SKILL.md`
- `CHANGES.md`

## テスト方針

- JDK 25 で `./gradlew build` を実行し、コンパイルと単体テストが成功することを確認する。
- `./gradlew pixelApi35AndroidE2ETest` を実行し、接続・送受信・切断が成功することを確認する。
- `Logging.initialize` はプロセスで 1 回だけ有効なため、次の組み合わせをそれぞれ別プロセスで確認する。
  - `SoraLogger.libwebrtcLogEnabled` を指定せずに接続したとき、SDK から `Logging.initialize` が呼ばれず、libwebrtc の既定動作 (release ビルドでは logcat への出力なし) のままであること。
  - `SoraLogger.libwebrtcLogEnabled = true` を最初の接続前に指定したとき、logcat に libwebrtc のログが出力されること。
  - 他のコードが先に `Logging.initialize` を呼んだ状態で `SoraLogger.libwebrtcLogEnabled = true` を指定して接続したとき、クラッシュせず、`SoraLogger.enabled = true` の状態で設定が反映されない旨の警告が SDK のログに出力されること。
  - SDK が先にログを初期化した後に他のコードが `Logging.initialize` を呼んだとき、後から呼んだ設定が反映されないこと。
- connect メッセージまたは `SDKInfo.libwebrtcInfo()` の値が `Shiguredo-build M160 (160.8195.0.1 af168e8)` であることを確認する。

## 解決方法

libwebrtc を `m156.8078.5.1` から `m160.8195.0.1` に更新する対応を実施した。

- `gradle/libs.versions.toml` の `[versions].libwebrtc` を `m160.8195.0.1` に更新した。JitPack から `com.github.shiguredo-webrtc-build:webrtc-build:m160.8195.0.1` を解決でき、`BuildConfig.LIBWEBRTC_VERSION` は `160.8195.0.1` になる。
- `PeerChannelImpl.initializeIfNeeded` のログ初期化を `LoggingConfig` と `Logging.initialize` に移行した。`SoraLogger.libwebrtcLogEnabled` を最初の `PeerConnectionFactory` 初期化試行時に評価し、有効な場合は `LoggingConfig.builder().setDebugSeverity(Logging.Severity.LS_INFO).build()` を `PeerConnectionFactory.initialize` より前に `Logging.initialize` へ渡す。`Logging.initialize` が false を返した場合は `SoraLogger.w` で英語の警告を出力し、接続処理を継続する。無効な場合は `Logging.initialize` を呼ばない。
- `SoraLogger` の KDoc を新しいログ API とプロセス全体の制約に合わせて更新した。`README.md` のバッジ、`skills/sora-android-sdk/SKILL.md` のバージョン、ログ初期化の制約、削除されたログ API の移行方法 (`setMinSeverity`、`addSink`、`setDebugSeverity(LS_NONE)` の併用、sink の制約)、`CHANGES.md` の `## develop` を更新した。

検証結果:

- JDK 25 で `./gradlew ktlintCheck build :sora-android-sdk:assembleDebugAndroidTest` が成功した。
- AVD Pixel_7 (sdk_gphone64_arm64、Android 16 / API 36) で別プロセスずつ確認した。
  - `SoraLogger.libwebrtcLogEnabled` の既定値 false では SDK から `Logging.initialize` が呼ばれない。
  - SDK が先に初期化する場合、`SoraLogger.libwebrtcLogEnabled = true` で `Logging.initialize` が先に呼ばれ、後からの `Logging.initialize` は false を返す。logcat に libwebrtc のログが出力される。
  - 他のコードが先に `Logging.initialize` を呼んでいる場合、SDK は `PeerChannelImpl` の警告を logcat に出力し、初期化処理を継続する。
- E2E テスト (`pixelApi35AndroidE2ETest`) は CI で確認する。

## 参考

- [webrtc-build m160.8195.0.1](https://github.com/shiguredo-webrtc-build/webrtc-build/releases/tag/m160.8195.0.1)
- [webrtc-build の VERSION](https://github.com/shiguredo-webrtc-build/webrtc-build/blob/m160.8195.0.1/VERSION)
- [Logging.java (M160)](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/rtc_base/java/src/org/webrtc/Logging.java)
- [LoggingConfig.java (M160)](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/rtc_base/java/src/org/webrtc/LoggingConfig.java)
- [Logging.java (M156)](https://webrtc.googlesource.com/src/+/2a990ce0ccd00a3ad449f2201a8e5c2dad53177d/rtc_base/java/src/org/webrtc/Logging.java)
