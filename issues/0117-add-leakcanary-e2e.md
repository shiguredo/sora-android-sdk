# E2E テストに LeakCanary を導入してメモリリークを検出する

- Created: 2026-12-24
- Completed: {YYYY-MM-DD}
- Branch: feature/add-leakcanary-e2e
- Polished: 2026-12-25

## 目的

E2E テストの終了後に LeakCanary でリーク検査を行い、Sora Android SDK が生成する `SoraMediaChannel` の解放漏れを CI で検出できるようにする。issue 0116 の調査と実証で、LeakCanary 2.14 が本リポジトリのビルド環境と GMD の API 35 arm64 エミュレータで動作し、意図的に保持した `SoraMediaChannel` をテスト失敗にできることを確認済みである。

今回の監視対象は `SoraE2ETestBase.createChannel()` で生成した `SoraMediaChannel` のみとする。`PeerChannel`、`PeerConnectionFactory`、`VideoSource` などの解放漏れは対象外である。

## 現状

- `sora-android-sdk/build.gradle.kts` の `androidTest` は JUnit 4 で実行しており、リーク検査のルールは入っていない。
- `SoraE2ETestBase.tearDown()` は `capturer?.dispose()` と `channel?.disconnect()` を呼ぶ。切断したチャンネルを LeakCanary の監視対象にはしていない。
- テストが生成する `SoraMediaChannel` はすべて `SoraE2ETestBase.createChannel()` 経由である。テストメソッド内のローカル変数で生成したチャンネルも含まれる。
- `SoraE2ETestBase.tearDown()` はテストごとに `channel` フィールドだけを切断して null にする。テスト内で生成した別のチャンネルは各テストの `finally` で切断される。
- `PeerChannel.disconnect()` は `executor.execute` で `closeInternal` を非同期に実行する。
- `CameraVideoFitConversionTest` は `SoraE2ETestBase` を継承せず、`PeerConnectionFactory` と `VideoSource` を使って画素変換を検証する。Sora の接続ライフサイクルは扱わない。

## 設計方針

- `gradle/libs.versions.toml` に `leakcanary = "2.14"` と `leakcanary-android` / `leakcanary-android-instrumentation` を追加する。
- `sora-android-sdk/build.gradle.kts` の `dependencies` に `androidTestImplementation(libs.leakcanary.android)` と `androidTestImplementation(libs.leakcanary.android.instrumentation)` を追加する。issue 0116 の実証でこの配置で動作した。`debugImplementation` にはしない (SDK の debug variant を利用するアプリへ依存を伝播させない)。
- `SoraE2ETestBase` に `@get:Rule val leakCanaryRule: TestRule` を追加し、`DetectLeaksAfterTestSuccess` を外側、`LeakCheckOnAssumptionRule` を内側にした `RuleChain` を使う。`@After` の `tearDown()` もルールの内側で実行される。
- `LeakCheckOnAssumptionRule` は、テスト途中の `assumeTrue` による skip で `AssumptionViolatedException` が送出された場合にだけ `LeakAssertions.assertNoLeaks()` を呼び、元の例外を再スローする。通常のテスト失敗では検査を実行せず、元の失敗を維持する。`DetectLeaksAfterTestSuccess` を外側に置き、検査後の watcher の清理とテスト説明の設定を維持する。
- `createChannel()` で生成した `SoraMediaChannel` をテストインスタンスのリストに追加して追跡し、`tearDown()` で次を行う。
  - 現在の `capturer?.dispose()` と `channel?.disconnect()` の後に、追跡している全チャンネルを `disconnect()` する (切断済みなら `closing` ガードで何もしない)。
  - 追跡している全チャンネルを `AppWatcher.objectWatcher.expectWeaklyReachable(channel, "SoraMediaChannel disconnected")` で監視対象にする。
  - リストと `channel` フィールドの強い参照を null にしてから `tearDown()` を抜ける。
- `PeerChannel.closeInternal()` の完了は待たない。issue 0116 の実証は接続を伴わないチャンネルでの確認であり、`connect()` 後の非同期解放中のオブジェクトを検査した場合の挙動は未確認である。実装後にシークレットを設定した CI の E2E テストを実行し、リーク検査が偽陽性を出さないことを確認する。偽陽性が出た場合は本 issue 内で `SoraMediaChannel` / `PeerChannel` に解放完了を待つ仕組みを追加して解消する。
- CI で DataChannel の Observer が解放されないリークが確認されたため、`PeerChannelImpl` で受信した DataChannel を保持し、`closeInternal()` で `unregisterObserver()` / `close()` / `dispose()` を実行してから `conn?.dispose()` する。
- 切断と並行する DataChannel の送信で、dispose 済みの DataChannel に触れても未処理例外にしない。公開 API は既存のエラー値を返し、内部送信はスキップする。
- `CameraVideoFitConversionTest` は今回の検査対象にしない。Sora の接続ライフサイクルを扱わないためである。
- `.github/workflows/e2e-test.yml` は変更しない。issue 0116 の実証で、`NoLeakAssertionFailedError` とリークトレースは既存の `TEST-pixelApi35-_sora-android-sdk-.xml` に含まれ、`Upload E2E diagnostics` が保存対象にしているレポートと `TEST-*.xml` から参照できた。
- `CHANGES.md` の `## develop` の `### misc` に、E2E テストで LeakCanary によるメモリリーク検出を有効にする旨を追記する。
- `CHANGES.md` の `## develop` に、DataChannel の解放と送信に関する `[FIX]` エントリを追記する。

## 完了条件

- `SoraE2ETestBase` を継承する E2E テストで `DetectLeaksAfterTestSuccess` のルールが有効になり、`createChannel()` 経由の `SoraMediaChannel` のリーク検出時にテストが `NoLeakAssertionFailedError` で失敗すること。
- 実装後にシークレットを設定した CI の E2E テストを実行し、リーク検査が偽陽性を出さず、通常の E2E テストが成功して実行時間が `timeout-minutes: 45` 以内に収まること。
- テストが失敗した場合はリーク検査を実行せず、元の失敗が維持されること。
- `CHANGES.md` に追記されていること。

## 変更対象ファイル

- `gradle/libs.versions.toml`
- `sora-android-sdk/build.gradle.kts`
- `sora-android-sdk/src/androidTest/kotlin/jp/shiguredo/sora/sdk/SoraE2ETestBase.kt`
- `CHANGES.md`
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/SoraMediaChannel.kt`
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/rtc/PeerChannel.kt`
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/rtc/DataChannelSafety.kt`
- `sora-android-sdk/src/test/kotlin/jp/shiguredo/sora/sdk/channel/SoraMediaChannelDataChannelStateTest.kt`
- `sora-android-sdk/src/test/kotlin/jp/shiguredo/sora/sdk/channel/rtc/PeerChannelImplTest.kt`
- `sora-android-sdk/src/androidTest/kotlin/jp/shiguredo/sora/sdk/LeakCheckOnAssumptionRule.kt`
- `sora-android-sdk/src/androidTest/kotlin/jp/shiguredo/sora/sdk/LeakCheckOnAssumptionRuleTest.kt`
- `sora-android-sdk/src/androidTest/kotlin/jp/shiguredo/sora/sdk/channel/rtc/PeerChannelDataChannelLifecycleTest.kt`

## 関連 issue

- `0116`: CI に LeakCanary を導入することを検討する。本 issue は 0116 の検証結果に基づく実装 issue である。

## 解決方法

### 実装

- `gradle/libs.versions.toml` に `leakcanary = "2.14"` と `leakcanary-android` / `leakcanary-android-instrumentation` を追加した。
- `sora-android-sdk/build.gradle.kts` に `androidTestImplementation(libs.leakcanary.android)` と `androidTestImplementation(libs.leakcanary.android.instrumentation)` を追加した。`debugImplementation` にはしていない。
- `SoraE2ETestBase` に `DetectLeaksAfterTestSuccess` のルールを追加し、`createChannel()` で生成した `SoraMediaChannel` をテストインスタンスのリストで追跡するようにした。
- `SoraE2ETestBase.tearDown()` で追跡しているすべての `SoraMediaChannel` を `disconnect()` し、`AppWatcher.objectWatcher.expectWeaklyReachable(channel, "SoraMediaChannel disconnected")` で監視対象にしてから、リストと `channel` フィールドの強い参照を手放すようにした。
- `CHANGES.md` の `## develop` の `### misc` に追記した。
- CI で DataChannel.Observer が解放されないリークが検出されたため、`PeerChannelImpl` で受信した DataChannel を保持し、`closeInternal()` で `unregisterObserver()` / `close()` / `dispose()` を実行してから `conn?.dispose()` するようにした。
- `onDataChannel()` と `closeInternal()` の間は `dataChannelLock` で直列化し、`closing` 後に届いた DataChannel もその場で `dispose()` するようにした。
- 切断と並行する送信が dispose 済みの DataChannel に触れた場合に未処理例外にならないよう、`DataChannelSafety.kt` に `labelOrNull()` / `stateOrNull()` / `sendOrNull()` を追加した。`sendDataChannelMessage()` は `INVALID_STATE`、`rpc()` は `DATA_CHANNEL_CLOSED` の `SoraRpcException` を返し、`sendReAnswer()` / `sendStats()` / `sendDisconnect()` は送信をスキップする。
- `PeerChannelImplTest` と `SoraMediaChannelDataChannelStateTest` に、dispose 済み DataChannel 相当の `DataChannel(0L)` を使う回帰テストを追加した。
- `SoraE2ETestBase` の `leakCanaryRule` を `RuleChain.outerRule(DetectLeaksAfterTestSuccess()).around(LeakCheckOnAssumptionRule())` に変更した。
- `LeakCheckOnAssumptionRule` を追加し、`AssumptionViolatedException` を捕捉した場合に `LeakAssertions.assertNoLeaks()` を実行してから元の例外を再スローするようにした。テストが通常の失敗で終わった場合は検査を実行しない。
- `LeakCheckOnAssumptionRuleTest` を追加し、実 LeakCanary を使って、skip 時に監視対象のリークがあれば `NoLeakAssertionFailedError` になること、監視対象がなければ `AssumptionViolatedException` のままになること、通常の assertion failure では元の失敗が維持されることを検証した。
- `PeerChannelImpl` の `onDataChannel` の実処理を `handleIncomingDataChannel()` に切り出し、`handleIncomingDataChannel()` と `closeInternal()` をテストから直接呼べるよう `internal` にした。公開 API と動作は変更していない。
- `PeerChannelDataChannelLifecycleTest` を追加し、実 libwebrtc の `PeerConnection` で生成した `DataChannel` を使って、受信登録と切断時の回収、`closing` 中のデータチャネル到着時の即時解放、`closeInternal()` の二重呼び出し、登録と回収を同時に実行した場合の解放を検証した。`closing` 中の到着は、`closing` を立てた `closeInternal()` が `onDisconnect` で停止している間に新しい DataChannel を渡すことで再現している。登録と回収の競合は 20 回、2 スレッドを同時に開始して確認した。

### 検証

- `:sora-android-sdk:compileDebugAndroidTestKotlin` と `:sora-android-sdk:ktlintCheck` が成功した。
- GMD の `pixelApi35` で、`SoraE2ETestBase` を継承する一時テストを追加して確認した。`createChannel()` で生成して保持した `SoraMediaChannel` はテスト終了後に `NoLeakAssertionFailedError` で失敗し、リークトレースがテスト結果 XML に残った。計測値は totalDurationMillis 20560 ms、waitForRetainedDurationMillis 5115 ms、Heap dump duration 1567 ms、Analysis duration 9868 ms だった。
- 同じ一時テストで、保持しない `SoraMediaChannel` は失敗せず、意図的に失敗させたテストは `AssertionError` のままで `NoLeakAssertionFailedError` にならなかった。一時テストは検証後に削除した。
- 一時テストを削除した後の `:sora-android-sdk:pixelApi35AndroidE2ETest` は 25 テスト中 15 テストが成功し、10 テストがシークレット未設定でスキップされ、失敗 0 件だった。
- 実 E2E テストでの偽陽性の有無と 45 分のタイムアウト内の実行時間は、シークレット未設定のローカルでは実行できなかったため CI で確認した。
- CI の E2E Test (run 51709302938、job 159849376467) で、DataChannel を使用する 9 テストが `leakcanary.NoLeakAssertionFailedError` で失敗した。リークトレースは GC root が `Global variable in native code` で、`DataChannel.Observer` → `PeerChannelImpl` → `RTCComponentFactory` → `SoraMediaChannel` の経路だった。`PeerChannelImpl.connectionObserver.onDataChannel` が `DataChannel.registerObserver()` で登録した Observer を解除せず、DataChannel も `dispose()` していないため、切断後もネイティブの参照が残っていた。
- 修正後の CI の E2E Test (run 51714156928、job 159865072093) で 25 テストが失敗 0 で完了し、Build (run 51714156907) も成功した。E2E job の実行時間は約 2 分 51 秒で、`timeout-minutes: 45` 以内だった。
- 切断と並行する送信の修正後、`:sora-android-sdk:testDebugUnitTest`、`:sora-android-sdk:compileDebugAndroidTestKotlin`、`:sora-android-sdk:ktlintCheck`、`:sora-android-sdk:build` が成功した。`PeerChannelImplTest` は 4 テスト、`SoraMediaChannelDataChannelStateTest` は 6 テストが成功した。`DataChannel(0L)` を使い、`sendDataChannelMessage()` が `INVALID_STATE`、`rpc()` が `DATA_CHANNEL_CLOSED` の `SoraRpcException` になることを確認した。
- 切断と並行する送信の修正後の実 E2E テストは CI で未実行である。
- カスタム Rule の追加後、`:sora-android-sdk:compileDebugAndroidTestKotlin`、`:sora-android-sdk:testDebugUnitTest`、`:sora-android-sdk:ktlintCheck`、`:sora-android-sdk:build` が成功した。
- カスタム Rule の追加後、GMD の `pixelApi35AndroidE2ETest` は 28 テスト中、新規の `LeakCheckOnAssumptionRuleTest` 3 テストを含めて失敗 0 件だった。10 テストはシークレット未設定でスキップされた。新規 3 テストは skip されずに成功した。
- A-2 のテスト追加後、`:sora-android-sdk:compileDebugAndroidTestKotlin`、`:sora-android-sdk:ktlintCheck`、`:sora-android-sdk:build` が成功した。
- A-2 のテスト追加後、GMD の `pixelApi35AndroidE2ETest` は 32 テスト中 10 テストがシークレット未設定でスキップされ、失敗 0 件だった。新規の `PeerChannelDataChannelLifecycleTest` 4 テストはすべて skip されずに成功した。

## LeakCanary の選定

2026-12-25 時点で、CI のリーク検査には Android CLI の `android profiler leakcanary` ではなく、OSS の `com.squareup.leakcanary:leakcanary-android` と `com.squareup.leakcanary:leakcanary-android-instrumentation` 2.14 を `androidTestImplementation` に限定して使う構成を採用する。ライセンス、実行の手間、挙動を比較した結果、今回の目的である CI のテスト単位のリグレッション検出にはこの構成が適していると判断した。

### ライセンス

- 現在の 2 artifact は Apache-2.0 である。`androidTestImplementation` に限定しているため、SDK の release AAR と、SDK の debug variant を利用するアプリへ依存を伝播させない。
- `shark-cli` 2.14 は runtime 依存に `org.neo4j:neo4j:4.4.6` (GPL-3.0) を持つが、本構成では `shark-cli` を使わない。アプリに追加する Studio LeakCanary ライブラリの POM にも `shark-cli` への依存はない。
- Android CLI で使う [Studio LeakCanary ライブラリ 1.1.0](https://dl.google.com/dl/android/maven2/com/android/tools/studio/leakcanary/leakcanary/1.1.0/leakcanary-1.1.0.pom) は Apache-2.0 で、Neo4j には依存しない。ただし runtime 依存に `leakcanary-android` 2.14 と `protobuf-javalite` 3.25.9 を持ち、アプリ本体に追加して使う。ライセンス面で OSS 版が一方的に優位というわけではないが、テスト専用で完結する現在の構成の方が依存と配布物の管理範囲が小さい。

### 実行の手間

- 現在は既存の GMD の E2E テストタスク内で、JUnit のルールとしてテストごとに自動検査する。`DetectLeaksAfterTestSuccess` がテスト終了後に検査し、リークがあれば `NoLeakAssertionFailedError` がそのテストの失敗として `TEST-*.xml` に残る。CI に追加するデーモンやセッション管理はない。
- Android CLI を使う場合は、Studio LeakCanary ライブラリを追加したアプリが必要で、API 29 以降のデバイスで監視セッションを開始し、バックグラウンドのデーモンを維持し、アプリを操作して `dump` / `stop` し、レポートフォルダを回収して CI の合否へ変換する組み込みが別途必要になる。既存の JUnit の失敗としてはそのまま扱えない。
- 現在の OSS 構成は、CI の E2E Test (run 51709302938) で DataChannel.Observer のリークを実際に検出し、修正後の run 51714156928 で 25 テストが失敗 0 で成功した実績がある。Android CLI は本リポジトリで実行しておらず、比較はドキュメント、POM、AAR の manifest とクラスの確認に基づく。

### 挙動

- Android CLI 版も OSS の `leakcanary-android` 2.14 を内部で使い、オブジェクト監視とヒープダンプのコアは共通である。
- ただし Studio LeakCanary は、OSS の `MainProcessAppWatcherInstaller` より後に初期化される `HelperInitializer` の `ContentProvider` を持ち、リフレクションでイベントリスナー、`OnObjectRetainedListener`、`dumpHeap` の設定を変更する。さらに署名権限付きの BroadcastReceiver と、プロファイラへイベントを送る protobuf の仕組みを持つ。検出のタイミングや結果の通知先は OSS 単体と同じではない。
- Android CLI は、アプリが破棄したオブジェクトを保持しているときにデーモンがヒープダンプを取得し、[ドキュメント](https://developer.android.com/tools/agents/android-cli/commands/profiler_leakcanary?hl=ja)上はホスト側で Shark 解析をしてレポートフォルダを更新する。実行中のアプリを監視する用途であり、テストごとの合否を返す仕組みではない。
- 今回必要なのは、各 E2E テストの終了後に検査してそのテストを失敗させることである。テストプロセス内で完結する現在の OSS の instrumentation ライブラリの方が、この目的に直接対応する。

### 結論

CI のテスト単位のリーク検出には、引き続き OSS の `leakcanary-android-instrumentation` と `DetectLeaksAfterTestSuccess` を使う。アプリ実行中の対話的な調査や、テストとは別の監視を主目的にする場合に、Android CLI の `profiler leakcanary` を別途検討する。
