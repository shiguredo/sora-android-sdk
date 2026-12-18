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

M156 と M160 の AAR の `classes.jar` の比較、および M160 の [Logging.java](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/rtc_base/java/src/org/webrtc/Logging.java)、[LoggingConfig.java](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/rtc_base/java/src/org/webrtc/LoggingConfig.java)、[PeerConnection.java](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/sdk/android/api/org/webrtc/PeerConnection.java)、[RtpTransceiver.java](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/sdk/android/api/org/webrtc/RtpTransceiver.java)、[RtpSender.java](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/sdk/android/api/org/webrtc/RtpSender.java) の確認結果を示す。

| 変更 | 該当する SDK の箇所 | 影響 |
| --- | --- | --- |
| Android のログ API の置き換え (M160) | `PeerChannelImpl.initializeIfNeeded`、`SoraLogger` | `Logging.enableLogToDebugOutput`、`Logging.enableLogThreads`、`Logging.enableLogTimeStamps` が削除され、`LoggingConfig` と `Logging.initialize(LoggingConfig)` が追加された。対応前の SDK の実装は削除済みメソッドを呼んでおりコンパイルできなかった |
| `Logging.initialize` のプロセス全体の制約 (M160) | `PeerChannelImpl.initializeIfNeeded`、`LibwebrtcLoggingInitializationState`、`SoraLogger.libwebrtcLogEnabled` | `Logging.initialize` はプロセスで 1 回だけ有効で、`PeerConnectionFactory.initialize` より前に呼ぶ契約である。既にログが初期化されている場合は false を返し、設定は反映されない。ネイティブライブラリ読み込み前に呼んだ設定も、読み込み時にネイティブコードが先にログを出力していれば無視され、libwebrtc の `Logging` が警告を出力する |
| ログの出力先を登録する API の置き換え (M160) | なし | `PeerConnectionFactory.InitializationOptions.Builder.setInjectableLogger(Loggable, Severity)` が削除された。`setInjectableLogger` から移行する場合は `LoggingConfig.Builder.addSink(Loggable)` と `setMinSeverity(Severity)` を設定し、logcat へのデバッグ出力を抑止する場合は `setDebugSeverity(Logging.Severity.LS_NONE)` を併用する。ログの出力先は Java とネイティブ双方のメッセージを受け取り、プロセス終了まで解除できない。SDK 内に利用箇所はない |
| `PeerConnection.createSender` の削除 (M160) | なし | SDK 内に利用箇所はない |
| 専用 worker thread の廃止 (M156) | なし | Android の `PeerConnectionFactory` は M156 時点で既に network thread を worker thread として使っており、追加対応は不要である |

### 公開 API への影響

- `SoraLogger.libwebrtcLogEnabled` のシグネチャと既定値は変わらない。既存の呼び出しは変更不要である。
- `Logging.initialize` はプロセスで 1 回だけ有効である。
  - アプリや他のライブラリが先に WebRTC のログを初期化している場合、`SoraLogger.libwebrtcLogEnabled = true` を設定しても SDK からはログ設定を反映できない
  - SDK が呼んだ `Logging.initialize` が false を返した場合は、`SoraLogger.enabled` が true のときに `SoraLogger.w` で警告を出力する
  - ネイティブコードが先にログを出力して設定が無視される場合は、libwebrtc の `Logging` が警告を出力する
  - いずれの場合も SDK はクラッシュせず接続処理を継続する
- SDK が先にログを初期化した場合、同じプロセス内の他のコードが後から `Logging.initialize` を呼んでも設定は反映されない。SDK は `SoraLogger.libwebrtcLogEnabled` が false のときは `Logging.initialize` を呼ばない。ただし SDK の `PeerConnectionFactory` 初期化時にネイティブログが出力されると、libwebrtc 側でログが暗黙に初期化される場合がある。独自のログ設定を適用する場合は、SDK の初期化より前にアプリ側で `Logging.initialize` を呼ぶ必要がある。
- libwebrtc が削除した `Logging.enableLogToDebugOutput`、`Logging.enableLogThreads`、`Logging.enableLogTimeStamps`、`PeerConnectionFactory.InitializationOptions.Builder.setInjectableLogger` をアプリが直接利用している場合は、`LoggingConfig` と `Logging.initialize` へ移行する必要がある。ログの出力先を注入していた場合は `LoggingConfig.Builder.addSink` と `setMinSeverity` へ移行し、logcat へのデバッグ出力を抑止する場合は `setDebugSeverity(Logging.Severity.LS_NONE)` を併用する。ログの出力先は Java とネイティブ双方のメッセージを受け取り、プロセス終了まで解除できない。ログ出力スレッドから同期されずに呼ばれるため、スレッドセーフに実装する必要がある。
- M160 で `PeerConnection.createSender` が削除された。アプリが直接利用している場合は、送信するトラックがあるときは `PeerConnection.addTrack`、トラックを関連付けずに送信側を準備するときは `PeerConnection.addTransceiver` と `RtpTransceiver.getSender` へ移行する。`createSender` の `kind` は `MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO` / `MEDIA_TYPE_VIDEO`、`stream_id` は `streamIds` に対応する。`createSender` は `SdpSemantics.PLAN_B` でのみ利用できたため、`addTransceiver` を使う場合は `SdpSemantics.UNIFIED_PLAN` へ変更する必要がある。失敗時は `IllegalStateException` を投げる。

## 設計方針

- `gradle/libs.versions.toml` の `[versions].libwebrtc` を `m160.8195.0.1` に更新する。依存座標とバージョン参照は変更しない。
- `PeerChannelImpl.initializeIfNeeded` のログ初期化を新しい `LoggingConfig` API に移行する。`Logging.initialize()` は `PeerConnectionFactory.initialize()` より前に呼び、プロセスで一度だけ初期化する。
  - `SoraLogger.libwebrtcLogEnabled` が true のときは、`LoggingConfig.builder().setDebugSeverity(Logging.Severity.LS_INFO).build()` を `Logging.initialize()` に渡す。
  - `Logging.initialize()` が false を返した場合は再試行せず、`SoraLogger.w` で英語の警告を出力したうえで接続処理を継続する。`SoraLogger.w` は `SoraLogger.enabled` が true のときに logcat に出力される。
  - `SoraLogger.libwebrtcLogEnabled` が false の状態で `PeerConnectionFactory.initialize()` が失敗した場合は、再試行時に true へ変更すれば `Logging.initialize()` を呼ぶ。一度 `Logging.initialize()` を呼んだ後、または `PeerConnectionFactory.initialize()` に成功した後は、値を変更しても反映しない。
  - `SoraLogger.libwebrtcLogEnabled` が false のときは `Logging.initialize()` を呼ばない。これにより、release ビルドの libwebrtc の既定動作を維持する。SDK の `PeerConnectionFactory` 初期化時にネイティブログが出力されると libwebrtc 側でログが暗黙に初期化される場合があるため、独自のログ設定を適用する場合は SDK の初期化より前に `Logging.initialize()` を呼ぶ。
- `SoraLogger` の KDoc を新しい API とプロセス全体の制約に合わせて更新する。`Logging.enableLogToDebugOutput` の記述を削除し、`Logging.initialize` がプロセスで 1 回だけ有効であること、他のコードが先に初期化している場合は設定が反映されないこと、`SoraLogger.libwebrtcLogEnabled` が false のときは SDK から `Logging.initialize` を呼ばないことを記載する。
- `skills/sora-android-sdk/SKILL.md` の依存バージョンと JDK 要件の説明を `m160.8195.0.1` / `160.8195.0.1` に更新する。あわせて `SoraLogger.libwebrtcLogEnabled` の説明に新しいログ初期化の制約を追記する。
- `CHANGES.md` の `## develop` に `[UPDATE] libwebrtc を 160.8195.0.1 に上げる` を追加する。libwebrtc のログ API の変更、`SoraLogger.libwebrtcLogEnabled` の既存の呼び出しは変更不要であること、プロセス全体の初期化制約、削除されたログ API と `PeerConnection.createSender` を直接利用している場合の移行先、logcat タグと読み込み前の Java ログの挙動を記載する。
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
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/rtc/LibwebrtcLoggingInitializationState.kt`
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/rtc/PeerChannel.kt`
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/util/SoraLogger.kt`
- `sora-android-sdk/src/test/kotlin/jp/shiguredo/sora/sdk/channel/rtc/LibwebrtcLoggingInitializationStateTest.kt`
- `sora-android-sdk/src/test/kotlin/jp/shiguredo/sora/sdk/util/SDKInfoTest.kt`
- `sora-android-sdk/src/test/kotlin/jp/shiguredo/sora/sdk/util/SoraLoggerTest.kt`
- `README.md`
- `skills/sora-android-sdk/SKILL.md`
- `CHANGES.md`

## テスト方針

- JDK 25 で `./gradlew build` を実行し、コンパイルと単体テストが成功することを確認する。
- `LibwebrtcLoggingInitializationStateTest` で、無効時は初期化処理を実行せず、有効時は一度だけ実行し、例外発生時も再試行しないことを確認する。
- `./gradlew pixelApi35AndroidE2ETest` を実行し、接続、送受信、切断が成功することを確認する。
- `Logging.initialize` はプロセスで 1 回だけ有効なため、次の組み合わせをそれぞれ別プロセスで確認する。
  - `SoraLogger.libwebrtcLogEnabled` を指定せずに接続したとき、SDK から `Logging.initialize` が呼ばれず、libwebrtc の既定動作 (release ビルドでは logcat への出力なし) のままであること。
  - `SoraLogger.libwebrtcLogEnabled = true` を最初の接続前に指定したとき、logcat に libwebrtc のログが出力されること。
  - 他のコードが先に `Logging.initialize` を呼んだ状態で `SoraLogger.libwebrtcLogEnabled = true` を指定して接続したとき、クラッシュせず、`SoraLogger.enabled = true` の状態で設定が反映されない旨の警告が SDK のログに出力されること。
  - SDK が先にログを初期化した後に他のコードが `Logging.initialize` を呼んだとき、後から呼んだ設定が反映されないこと。
- connect メッセージまたは `SDKInfo.libwebrtcInfo()` の値が `Shiguredo-build M160 (160.8195.0.1 af168e8)` であることを確認する。`SDKInfoTest` でもこの値を検証する。

## 解決方法

libwebrtc を `m156.8078.5.1` から `m160.8195.0.1` に更新する対応を実施した。

- `gradle/libs.versions.toml` の `[versions].libwebrtc` を `m160.8195.0.1` に更新した。JitPack から `com.github.shiguredo-webrtc-build:webrtc-build:m160.8195.0.1` を解決でき、`BuildConfig.LIBWEBRTC_VERSION` は `160.8195.0.1` になる。
- `PeerChannelImpl.initializeIfNeeded` のログ初期化を `LoggingConfig` と `Logging.initialize` に移行した。`LibwebrtcLoggingInitializationState` でログ初期化の試行を管理し、有効で未試行の場合だけ初期化処理を実行する。初期化処理が例外を投げた場合も試行済みにする。初回の `PeerConnectionFactory` 初期化時に `SoraLogger.libwebrtcLogEnabled` が true の場合は `LoggingConfig.builder().setDebugSeverity(Logging.Severity.LS_INFO).build()` を `PeerConnectionFactory.initialize` より前に `Logging.initialize` へ渡す。`SoraLogger.libwebrtcLogEnabled` が false の場合は呼ばない。`SoraLogger.libwebrtcLogEnabled` が false の状態で初回の `PeerConnectionFactory` 初期化に失敗した場合に限り、再試行時に true へ変更すると `Logging.initialize` を呼ぶ。一度呼び出しを試みた後、または `PeerConnectionFactory` 初期化に成功した後は再評価しない。
- `SoraLogger` の KDoc を新しいログ API とプロセス全体の制約に合わせて更新した。`README.md` のバッジ、`skills/sora-android-sdk/SKILL.md` のバージョン、ログ初期化の制約、削除されたログ API と `PeerConnection.createSender` の移行方法、`CHANGES.md` の `## develop` を更新した。

検証結果:

- JDK 25 で `./gradlew ktlintCheck build :sora-android-sdk:assembleDebugAndroidTest` が成功し、`SDKInfoTest` で `SDKInfo.libwebrtcInfo()` が `Shiguredo-build M160 (160.8195.0.1 af168e8)` を返すこと、`LibwebrtcLoggingInitializationStateTest` で状態遷移と例外時の非再試行を確認した。
- AVD Pixel_7 (sdk_gphone64_arm64、Android 16 / API 36) で一時的な instrumentation test を作成し、別プロセスずつ確認した。確認後に一時テストは削除した。
  - `SoraLogger.libwebrtcLogEnabled` の既定値 false では SDK から `Logging.initialize` が呼ばれない。
  - SDK が先に初期化する場合、`SoraLogger.libwebrtcLogEnabled = true` で `Logging.initialize` が先に呼ばれ、後からの `Logging.initialize` は false を返す。ネイティブライブラリの読み込み前に設定した `LoggingConfig` が pending として保持され、読み込み後に適用される。logcat に libwebrtc のログが出力される。
  - 他のコードが先に `Logging.initialize` を呼び、`SoraLogger.enabled = true` と `SoraLogger.libwebrtcLogEnabled = true` を設定した状態で SDK を初期化すると、SDK は `PeerChannelImpl` の警告を logcat に出力し、初期化処理を継続する。
- Pixel 7a でアプリの手動確認を一通り実施した。
  - `SoraLogger.libwebrtcLogEnabled = false` の場合、libwebrtc の `peer_connection.cc` の INFO ログは出力されなかった。
  - `SoraLogger.libwebrtcLogEnabled = true` の場合、`peer_connection.cc` の INFO ログ (`Tearing down data channel transport for mid=data`) が logcat に出力された。
- E2E テスト (`pixelApi35AndroidE2ETest`) は未実行である。ブランチの push 後に CI で実行し、結果を追記する。

## 参考

- [webrtc-build m160.8195.0.1](https://github.com/shiguredo-webrtc-build/webrtc-build/releases/tag/m160.8195.0.1)
- [webrtc-build の VERSION](https://github.com/shiguredo-webrtc-build/webrtc-build/blob/m160.8195.0.1/VERSION)
- [Logging.java (M160)](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/rtc_base/java/src/org/webrtc/Logging.java)
- [LoggingConfig.java (M160)](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/rtc_base/java/src/org/webrtc/LoggingConfig.java)
- [Logging.java (M156)](https://webrtc.googlesource.com/src/+/2a990ce0ccd00a3ad449f2201a8e5c2dad53177d/rtc_base/java/src/org/webrtc/Logging.java)
- [PeerConnection.java (M156)](https://webrtc.googlesource.com/src/+/2a990ce0ccd00a3ad449f2201a8e5c2dad53177d/sdk/android/api/org/webrtc/PeerConnection.java)
- [PeerConnection.java (M160)](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/sdk/android/api/org/webrtc/PeerConnection.java)
- [RtpTransceiver.java (M160)](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/sdk/android/api/org/webrtc/RtpTransceiver.java)
- [RtpSender.java (M160)](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/sdk/android/api/org/webrtc/RtpSender.java)
- [logging.cc (M160)](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/rtc_base/logging.cc)
- [logging.h (M160)](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/rtc_base/logging.h)
- [logging.cc (JNI, M160)](https://webrtc.googlesource.com/src/+/af168e84bf68c2224eb4646cb142d0552276cf8e/sdk/android/src/jni/pc/logging.cc)
