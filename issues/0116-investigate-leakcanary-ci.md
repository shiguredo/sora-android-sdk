# CI に LeakCanary を導入することを検討する

- Created: 2026-12-24
- Completed: 2026-12-24
- Branch: feature/investigate-leakcanary-ci
- Polished: 2026-12-24

## 目的

E2E テストで Sora Android SDK のメモリリークを CI 上で自動検出できるようにするため、LeakCanary を instrumented test に組み込む方法と、CI で安定して動かすための設定を調査する。

本 issue は調査と実証までを対象とし、本リポジトリへの本実装は別 issue で行う。検証用の一時変更は残さず、結果だけを本 issue に記録する。

## 現状

### CI とテストの構成

- `.github/workflows/build.yml` は `ubuntu-24.04` で `ktlintCheck`、`build`、`:sora-android-sdk:assembleDebugAndroidTest` を実行する。実機またはエミュレータでのテストは実行しない。
- `.github/workflows/e2e-test.yml` は self-hosted の macOS ARM64 runner 上で `./gradlew :sora-android-sdk:pixelApi35AndroidE2ETest --stacktrace` を実行する。ジョブのタイムアウトは 45 分である。
- `pixelApi35AndroidE2ETest` は Gradle Managed Device の `pixelApi35DebugAndroidTest` に依存し、Pixel 7 / API 35 / `google` の 64 bit イメージで実行する。`androidTest` 配下のテストは、`SoraE2ETestBase` を継承する 9 クラス 10 テストと、`CameraVideoFitConversionTest` の 15 テストである。
- `sora-android-sdk/build.gradle.kts` の `defaultConfig.testInstrumentationRunner` は `androidx.test.runner.AndroidJUnitRunner` で、テストは JUnit 4 (`@RunWith(AndroidJUnit4::class)`) である。
- `CameraVideoFitConversionTest` は `SoraE2ETestBase` を継承しない。`SoraE2ETestBase` 側だけにリーク検査を入れると、この 15 テストは検査対象にならない。
- `SoraE2ETestBase.tearDown()` は `DummyVideoCapturer` を破棄してから `channel?.disconnect()` を呼ぶ。`SoraMediaChannel.disconnect()` は `PeerChannel.disconnect()` を呼び、`PeerChannel.disconnect()` は `executor.execute` で `closeInternal` を非同期に実行する。そのため、`tearDown()` が戻った直後は切断処理が完了していないことがある。
- E2E テストは `channel` フィールド以外にも、テストメソッド内のローカル変数として複数の `SoraMediaChannel` を生成する (`SoraMessagingE2ETest` の `channelA` / `channelB` など)。
- `.github/workflows/e2e-test.yml` の `Upload E2E diagnostics` は失敗時に `sora-android-sdk/build/reports/androidTests/` と `sora-android-sdk/build/outputs/androidTest-results/**/TEST-*.xml` を既に artifact に保存している。

### LeakCanary の状況 (2026-12-24 時点)

- 最新安定版は [2.14](https://github.com/square/leakcanary/releases/tag/v2.14) (2024-04-18 リリース) である。3.0 系は [3.0-alpha-9](https://github.com/square/leakcanary/releases/tag/v3.0-alpha-9) が最新 (2026-06-25 リリース) で、安定版はない。
- `com.squareup.leakcanary:leakcanary-android-instrumentation:2.14` は `androidx.test:runner:1.4.0` に依存する。本リポジトリは `androidx-test-runner = 1.6.2` を利用しており、バージョン競合は解消される見込みである。AAR の `minSdkVersion` は 14 であり、本 SDK の minSdk 21 と矛盾しない。
- 公式ドキュメントの [Leak detection in UI tests](https://square.github.io/leakcanary/ui-tests/) では、`androidTestImplementation` に `leakcanary-android-instrumentation`、アプリ側の `debugImplementation` に `leakcanary-android` を追加し、`LeakAssertions.assertNoLeaks()` または `DetectLeaksAfterTestSuccess` ルールでリークを検査するとしている。
- `HeapDumpControl.iCanHasHeap()` は、既定では `org.junit.Test` または `leakcanary.LeakAssertions` がクラスパスにあると自動のヒープダンプを無効にする。instrumented test では `LeakAssertions.assertNoLeaks()` による明示的な検査が必要である。
- `DetectLeaksAfterTestSuccess` はテスト成功時にのみ `assertNoLeaks()` を呼ぶ。テスト失敗時はリーク検査を実行せず、テストの失敗を覆い隠さない。
- `AndroidDetectLeaksInterceptor.waitUntilReadyForHeapAnalysis()` は、監視対象のオブジェクトがなければヒープダンプを行わずに終了する。監視対象がある場合は idle sync を行い、監視対象が残っていれば明示的な GC を行い、それでも残っていれば 2 秒待機して再度確認し、さらに 2 秒待機した後、`AppWatcher.retainedDelayMillis` (既定 5 秒) に達するまで待って再度 GC する。それでも保持されていればヒープダンプと解析を行う。
- `AppWatcher` のデフォルトの監視対象は Activity、Fragment、Fragment View、ViewModel、Root View、Service である。E2E テストが生成する `SoraMediaChannel` などの独自クラスは自動では監視されない。`AppWatcher.objectWatcher.expectWeaklyReachable()` で明示的に監視対象にする必要がある。`LeakCanary.Config.leakingObjectFinder` に `FilteringLeakingObjectFinder` を設定する場合も、監視対象が 0 件だと `AndroidDetectLeaksInterceptor` がヒープダンプを行わずに終了するため、別途 1 件以上の監視対象が必要である。また、`FilteringLeakingObjectFinder` は既定の `KeyedWeakReferenceFinder` を置き換えるため、監視対象にしたいすべてのクラスを `LeakingObjectFilter` に含める必要がある。
- LeakCanary が解析するのは Java ヒープである。ネイティブメモリのリークそのものは検出対象外である。

## 設計方針

導入する場合の設計方針は次のとおり。

### 導入先

CI で実機またはエミュレータのテストを実行している `.github/workflows/e2e-test.yml` の `pixelApi35AndroidE2ETest` に組み込む。`build.yml` はデバイスを持たないため、LeakCanary の導入先にはしない。新しい workflow や job は追加しない。

### 依存ライブラリ

- `gradle/libs.versions.toml` に `leakcanary = "2.14"` と `leakcanary-android` / `leakcanary-android-instrumentation` を追加する。
- `sora-android-sdk/build.gradle.kts` に `androidTestImplementation(libs.leakcanary.android.instrumentation)` を追加する。
- `leakcanary-android` は公式手順に従い `debugImplementation` に置く案を第一候補とする。ただし、ローカルで SDK の debug variant を利用するアプリにも依存が伝播するため、ライブラリモジュールでは `androidTestImplementation` に限定できないかも検証する。release variant には含めない (公開設定は `singleVariant("release")` のまま)。

### 検出方法

- `SoraE2ETestBase` に `DetectLeaksAfterTestSuccess` の JUnit ルールを追加する。`@After` の `tearDown()` もルールの内側で実行されるため、切断処理の後にリーク検査が走る。
- `CameraVideoFitConversionTest` も検査対象にするかを決める。対象にする場合は、`PeerConnectionFactory` など検査対象を `AppWatcher.objectWatcher.expectWeaklyReachable()` で監視したうえで、共通のルール設定を同じ形で追加する。
- `SoraMediaChannel` は自動監視の対象外であるため、`SoraE2ETestBase.tearDown()` と各テストの切断箇所（`finally` を含む）で、テストで生成したチャンネルを切断後に `AppWatcher.objectWatcher.expectWeaklyReachable()` へ渡す。テストメソッド内で生成するローカル変数のチャンネルも漏れなく監視できるよう、共通ヘルパーで生成・登録する方法を基本とし、`FilteringLeakingObjectFinder` は見落としを補う併用案として比較検討する。`FilteringLeakingObjectFinder` を使う場合は、監視対象にしたいすべてのクラスを `LeakingObjectFilter` に含める。
- `PeerChannel.disconnect()` の非同期処理が終わる前に検査すると、まだ解放中のオブジェクトをリークと誤検出する可能性がある。`SoraMediaChannel.Listener.onClose` は `SoraMediaChannel.internalDisconnect()` から同期的に呼ばれ、`PeerChannel.closeInternal()` の完了は待たない。非同期の解放完了をテストから待てるか、または LeakCanary の待機時間内に完了するかを検証し、待てない場合は SDK 側の変更方法と変更対象ファイルを本 issue に記載する。
- リーク検出時の例外 `NoLeakAssertionFailedError` にはヒープ解析結果が含まれ、既存の `TEST-*.xml` とレポートの artifact に含まれる想定である。artifact にリークトレースが実際に含まれることを確認し、資格情報や内部 URL が新たに保存される場合は、保存前にマスクするか出力対象から外す。

### 検証項目

- LeakCanary 2.14 が本リポジトリの AGP 9.2.1 / Kotlin 2.2.10 / JDK 25 / compileSdk 36 でビルドできること。
- GMD の API 35 arm64 エミュレータで、意図的に保持した一時テストからヒープダンプと解析が完了すること。
- クリーンな E2E テストではリーク検査が失敗せず、追加時間が 45 分のタイムアウトに収まること。監視対象がある場合の最大待機時間 (GC、2 秒の待機 2 回、`retainedDelayMillis` 5 秒) と、リーク検出時のヒープダンプ・解析時間を実測する。
- 検証用に意図的に `SoraMediaChannel` を保持した一時テストで `assertNoLeaks()` が失敗し、`NoLeakAssertionFailedError` とリークトレースがテストレポートに残ること。検証後は一時テストを削除し、通常の E2E テストが失敗しないことを確認する。
- 検証用に意図的に失敗する一時テストで、`DetectLeaksAfterTestSuccess` がリーク検査を行わず、元の失敗が維持されること。検証後は一時テストを削除する。

## 検証結果

2026-12-24 に macOS arm64 上で、JDK 25 (Homebrew 25.0.1)、Gradle 9.5.0、AGP 9.2.1、Kotlin 2.2.10、compileSdk 36 の環境で一時変更を使って実証した。E2E 用のシークレット (`TEST_SORA_SIGNALING_URL` / `TEST_SECRET_KEY` / `TEST_CHANNEL_ID_PREFIX` / `TEST_CHANNEL_ID_SUFFIX`) が未設定だったため、Sora へ接続する E2E テスト 10 件はすべて `assumeTrue` でスキップされた。以下の GMD の結果は `pixelApi35` (Pixel 7 / API 35 / `google_apis` / arm64-v8a) で取得した。

### ビルドと依存解決

- `leakcanary = "2.14"`、`leakcanary-android`、`leakcanary-android-instrumentation` を一時追加し、`:sora-android-sdk:compileDebugAndroidTestKotlin` が成功した。
- `debugAndroidTestRuntimeClasspath` では `leakcanary-android-instrumentation:2.14` が依存する `androidx.test:runner:1.4.0` が本リポジトリの `1.6.2` に解決された。
- `leakcanary-android` は `debugImplementation` と `androidTestImplementation` の両方で GMD テストが動作した。`androidTestImplementation` に限定すると SDK の debug variant を利用するアプリへ依存が伝播しないため、実装ではこちらを採用する。

### GMD でのリーク検出

一時テスト `LeakCanaryProbeTest` を追加し、`-Pandroid.testInstrumentationRunnerArguments.class=jp.shiguredo.sora.sdk.LeakCanaryProbeTest` で 4 テストだけを実行した。

- `SoraMediaChannel` を static なリストに保持して `AppWatcher.objectWatcher.expectWeaklyReachable()` で監視したテストは、テスト成功後に `DetectLeaksAfterTestSuccess` が `leakcanary.NoLeakAssertionFailedError` を送出し、失敗した。ヒープ解析結果には `LeakCanaryProbeTest.retainedChannels` から `SoraMediaChannel` への経路が `1 APPLICATION LEAKS` として出力された。
  - `androidTestImplementation` 構成の計測値: `totalDurationMillis` 23170 ms、`waitForRetainedDurationMillis` 5121 ms、`Heap dump duration` 1388 ms、`Analysis duration` 11819 ms。
  - `debugImplementation` 構成でも同じ結果で、計測値は 26021 ms、5117 ms、2121 ms、15208 ms だった。
- 監視した `SoraMediaChannel` の参照をテスト内で手放したテストは失敗しなかった。`assertNoLeaks()` の所要時間は 216 ms (`debugImplementation` 構成では 158 ms) で、ログに `No watched objects after triggering an explicit GC.` が出た。
- 監視対象を登録しないテストは失敗せず、テスト全体の時間は 0.008 秒 (同 0.007 秒) だった。
- 意図的に監視対象を残して `AssertionError` を投げたテストは、`java.lang.AssertionError: 意図的なテスト失敗` のままで失敗し、`NoLeakAssertionFailedError` は出なかった。テスト失敗時にリーク検査は実行されなかった。
- 一時テストを削除し、LeakCanary の依存だけを残した状態で `:sora-android-sdk:pixelApi35AndroidE2ETest` を実行すると、25 テスト中 15 テスト (`CameraVideoFitConversionTest`) が成功し、10 テストがシークレット未設定でスキップされ、失敗は 0 件だった。
- リーク検出時の `NoLeakAssertionFailedError` とリークトレースは、既存の `TEST-pixelApi35-_sora-android-sdk-.xml` の failure に含まれた。`.github/workflows/e2e-test.yml` の `Upload E2E diagnostics` が保存するレポートと `TEST-*.xml` から参照できるため、workflow の変更は不要と判断した。
- 実 E2E テストでチャンネルが解放されること、リーク検査を含めた実行時間が 45 分のタイムアウトに収まることは、シークレットがなく実行できなかった。実装後に CI で確認する。
- 検証用の一時変更 (依存の追加と `LeakCanaryProbeTest`) はすべて元に戻した。

## 完了条件

- CI (E2E テスト) に LeakCanary を導入するかどうか、導入する場合の依存関係・検査対象・監視方法・切断待ちの扱いを決定していること。
- 導入する場合、`CHANGES.md` を含む変更対象ファイルと検証結果を本 issue に記載し、実装用の issue を起票して実装に着手できる状態になっていること。導入しない場合は、その判断理由と検証結果を本 issue に記載すること。
- 検証用に追加した一時的な変更や意図的に失敗させるテストは残さず、本 issue には検証結果だけを記録していること。

## 変更対象ファイル

導入する場合に本実装で変更するファイルは次のとおり。

- `gradle/libs.versions.toml`
- `sora-android-sdk/build.gradle.kts`
- `sora-android-sdk/src/androidTest/kotlin/jp/shiguredo/sora/sdk/SoraE2ETestBase.kt`
- `sora-android-sdk/src/androidTest/kotlin/jp/shiguredo/sora/sdk/channel/rtc/CameraVideoFitConversionTest.kt` (検査対象にする場合)
- テスト内のチャンネル生成・切断箇所
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/SoraMediaChannel.kt` (非同期の解放完了をテストから待てない場合)
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/rtc/PeerChannel.kt` (非同期の解放完了をテストから待てない場合)
- `CHANGES.md` (`## develop` の `### misc` に追記)

## 関連 issue

- `0040`: 複数の `PeerConnectionFactory` を同時に利用した場合のスレッド・メモリ挙動を調査する pending issue。本 issue はテスト基盤に LeakCanary を導入するものであり、個別のリーク調査とは目的が異なる。
- `0117`: E2E テストに LeakCanary を導入してメモリリークを検出する。本 issue の検証結果に基づく実装 issue。

## 解決方法

調査と実証の結果、E2E テストに LeakCanary 2.14 を導入する。実装は issue 0117 で行う。

- 依存は `androidTestImplementation` に `leakcanary-android` と `leakcanary-android-instrumentation` を追加する。`androidTestImplementation` に限定しても GMD で動作することを確認済みであり、SDK の debug variant へ依存を伝播させない。
- `SoraE2ETestBase` に `DetectLeaksAfterTestSuccess` のルールを追加し、`createChannel()` で生成したチャンネルを `tearDown()` で監視対象にする。テストメソッド内のローカル変数で生成したチャンネルも追跡する。
- `CameraVideoFitConversionTest` は今回の検査対象にしない。
- `PeerChannel.disconnect()` は非同期だが、LeakCanary の待機中に解放されることを前提にし、初回実装では SDK 本体に変更を加えない。実 E2E で誤検出が出た場合に別 issue で完了通知を検討する。
- `CHANGES.md` を含む変更対象ファイルと実装内容は issue 0117 に記載する。
