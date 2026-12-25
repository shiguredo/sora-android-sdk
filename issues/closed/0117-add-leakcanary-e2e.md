# E2E テストに LeakCanary を導入してメモリリークを検出する

- Created: 2026-12-24
- Completed: 2026-12-25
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
- `SoraE2ETestBase` に `@get:Rule val leakCanaryRule = DetectLeaksAfterTestSuccess()` を追加する。`@After` の `tearDown()` もルールの内側で実行される。
- `createChannel()` で生成した `SoraMediaChannel` をテストインスタンスのリストに追加して追跡し、`tearDown()` で次を行う。
  - 現在の `capturer?.dispose()` と `channel?.disconnect()` の後に、追跡している全チャンネルを `disconnect()` する (切断済みなら `closing` ガードで何もしない)。
  - 追跡している全チャンネルを `AppWatcher.objectWatcher.expectWeaklyReachable(channel, "SoraMediaChannel disconnected")` で監視対象にする。
  - リストと `channel` フィールドの強い参照を null にしてから `tearDown()` を抜ける。
- `PeerChannel.closeInternal()` の完了は待たない。issue 0116 の実証は接続を伴わないチャンネルでの確認であり、`connect()` 後の非同期解放中のオブジェクトを検査した場合の挙動は未確認である。実装後にシークレットを設定した CI の E2E テストを実行し、リーク検査が偽陽性を出さないことを確認する。偽陽性が出た場合は本 issue 内で `SoraMediaChannel` / `PeerChannel` に解放完了を待つ仕組みを追加して解消する。
- CI で DataChannel の Observer が解放されないリークが確認されたため、`PeerChannelImpl` で受信した DataChannel を保持し、`closeInternal()` で `unregisterObserver()` / `close()` / `dispose()` を実行してから `conn?.dispose()` する。
- `CameraVideoFitConversionTest` は今回の検査対象にしない。Sora の接続ライフサイクルを扱わないためである。
- `.github/workflows/e2e-test.yml` は変更しない。issue 0116 の実証で、`NoLeakAssertionFailedError` とリークトレースは既存の `TEST-pixelApi35-_sora-android-sdk-.xml` に含まれ、`Upload E2E diagnostics` が保存対象にしているレポートと `TEST-*.xml` から参照できた。
- `CHANGES.md` の `## develop` の `### misc` に、E2E テストで LeakCanary によるメモリリーク検出を有効にする旨を追記する。
- `CHANGES.md` の `## develop` に、DataChannel の Observer の解放漏れを修正する `[FIX]` エントリを追記する。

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
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/SoraMediaChannel.kt` (偽陽性が出た場合に解放完了を待つ仕組みを追加する)
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/rtc/PeerChannel.kt` (DataChannel の Observer と DataChannel を解放する処理を追加する)

## 関連 issue

- `0116`: CI に LeakCanary を導入することを検討する。本 issue は 0116 の検証結果に基づく実装 issue である。

## 解決方法

### 実装

- `gradle/libs.versions.toml` に `leakcanary = "2.14"` と `leakcanary-android` / `leakcanary-android-instrumentation` を追加した。
- `sora-android-sdk/build.gradle.kts` に `androidTestImplementation(libs.leakcanary.android)` と `androidTestImplementation(libs.leakcanary.android.instrumentation)` を追加した。`debugImplementation` にはしていない。
- `SoraE2ETestBase` に `DetectLeaksAfterTestSuccess` のルールを追加し、`createChannel()` で生成した `SoraMediaChannel` をテストインスタンスのリストで追跡するようにした。
- `SoraE2ETestBase.tearDown()` で追跡しているすべての `SoraMediaChannel` を `disconnect()` し、`AppWatcher.objectWatcher.expectWeaklyReachable(channel, "SoraMediaChannel disconnected")` で監視対象にしてから、リストと `channel` フィールドの強い参照を手放すようにした。
- `CHANGES.md` の `## develop` の `### misc` に追記した。

### 検証

- `:sora-android-sdk:compileDebugAndroidTestKotlin` と `:sora-android-sdk:ktlintCheck` が成功した。
- GMD の `pixelApi35` で、`SoraE2ETestBase` を継承する一時テストを追加して確認した。`createChannel()` で生成して保持した `SoraMediaChannel` はテスト終了後に `NoLeakAssertionFailedError` で失敗し、リークトレースがテスト結果 XML に残った。計測値は totalDurationMillis 20560 ms、waitForRetainedDurationMillis 5115 ms、Heap dump duration 1567 ms、Analysis duration 9868 ms だった。
- 同じ一時テストで、保持しない `SoraMediaChannel` は失敗せず、意図的に失敗させたテストは `AssertionError` のままで `NoLeakAssertionFailedError` にならなかった。一時テストは検証後に削除した。
- 一時テストを削除した後の `:sora-android-sdk:pixelApi35AndroidE2ETest` は 25 テスト中 15 テストが成功し、10 テストがシークレット未設定でスキップされ、失敗 0 件だった。
- 実 E2E テストでの偽陽性の有無と 45 分のタイムアウト内の実行時間は、シークレットが未設定で実行できなかった。CI で確認する。

### reopened 後の修正

- CI の E2E Test で DataChannel の Observer が解放されないリークが検出されたため、`PeerChannelImpl` で受信した DataChannel を保持し、`closeInternal()` で `unregisterObserver()` / `close()` / `dispose()` を実行してから `conn?.dispose()` するようにした。
- `onDataChannel()` と `closeInternal()` の間は `dataChannelLock` で直列化し、`closing` 後に届いた DataChannel もその場で `dispose()` するようにした。
- CI の E2E Test (run 51714156928、job 159865072093) で 25 テストが失敗 0 で完了し、Build (run 51714156907) も成功した。E2E job の実行時間は約 2 分 51 秒で、`timeout-minutes: 45` 以内だった。

## reopened 理由

CI の E2E Test (run 51709302938、job 159849376467) で、DataChannel を使用する 9 テストが `leakcanary.NoLeakAssertionFailedError` で失敗した。リークトレースは GC root が `Global variable in native code` で、`DataChannel.Observer` → `PeerChannelImpl` → `RTCComponentFactory` → `SoraMediaChannel` の経路だった。`PeerChannelImpl.connectionObserver.onDataChannel` が `DataChannel.registerObserver()` で登録した Observer を解除せず、DataChannel も `dispose()` していないため、切断後もネイティブの参照が残っている。完了条件「通常の E2E テストがリーク検出で失敗せず、CI の E2E テストが成功する」を満たしていないため reopened にし、本 issue 内で `PeerChannelImpl` の DataChannel 解放処理を修正した。修正後の CI (run 51714156928) で E2E Test が成功したため closed にした。
