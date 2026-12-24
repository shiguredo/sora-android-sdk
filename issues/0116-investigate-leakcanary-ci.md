# CI に LeakCanary を導入することを検討する

- Created: 2026-12-24
- Completed: {YYYY-MM-DD}
- Branch: feature/investigate-leakcanary-ci
- Polished: {YYYY-MM-DD}

## 目的

E2E テストで Sora Android SDK のメモリリークを CI 上で自動検出できるようにするため、LeakCanary を instrumented test に組み込む方法と、CI で安定して動かすための設定を調査する。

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
- `AndroidDetectLeaksInterceptor.waitUntilReadyForHeapAnalysis()` は、監視対象のオブジェクトがなければヒープダンプを行わずに終了する。監視対象がある場合は idle sync と明示的な GC を行い、それでも残っていれば 2 秒の待機を 2 回行い、`AppWatcher.retainedDelayMillis` (既定 5 秒) に達するまで待って再度 GC する。それでも保持されていればヒープダンプと解析を行う。
- `AppWatcher` のデフォルトの監視対象は Activity、Fragment、Fragment View、ViewModel、Root View、Service である。E2E テストが生成する `SoraMediaChannel` などの独自クラスは自動では監視されない。`AppWatcher.objectWatcher.expectWeaklyReachable()` で明示的に監視対象にするか、`LeakCanary.Config.leakingObjectFinder` に独自の `LeakingObjectFinder` を設定する必要がある。
- LeakCanary が解析するのは Java ヒープである。ネイティブメモリのリークそのものは検出対象外である。

## 設計方針

### 導入先

CI で実機またはエミュレータのテストを実行している `.github/workflows/e2e-test.yml` の `pixelApi35AndroidE2ETest` に組み込む。`build.yml` はデバイスを持たないため、LeakCanary の導入先にはしない。新しい workflow や job は追加しない。

### 依存ライブラリ

- `gradle/libs.versions.toml` に `leakcanary = "2.14"` と `leakcanary-android` / `leakcanary-android-instrumentation` を追加する。
- `sora-android-sdk/build.gradle.kts` に `androidTestImplementation(libs.leakcanary.android.instrumentation)` を追加する。
- `leakcanary-android` は公式手順に従い `debugImplementation` に置く案を第一候補とする。ただし、ローカルで SDK の debug variant を利用するアプリにも依存が伝播するため、ライブラリモジュールでは `androidTestImplementation` に限定できないかも検証する。release variant には含めない (公開設定は `singleVariant("release")` のまま)。

### 検出方法

- `SoraE2ETestBase` に `DetectLeaksAfterTestSuccess` の JUnit ルールを追加する。`@After` の `tearDown()` もルールの内側で実行されるため、切断処理の後にリーク検査が走る。
- `CameraVideoFitConversionTest` も検査対象にするかを決める。対象にする場合は共通のルール設定を同じ形で追加する。
- `SoraMediaChannel` は自動監視の対象外であるため、テストで生成したチャンネルを切断後に `AppWatcher.objectWatcher.expectWeaklyReachable()` へ渡す。テストメソッド内で生成するローカル変数のチャンネルも漏れなく監視できるよう、共通ヘルパーで生成・登録するか、`LeakCanary.Config.leakingObjectFinder` を `FilteringLeakingObjectFinder` と `SoraMediaChannel` 向けの `LeakingObjectFilter` で置き換えるかを比較検討する。
- `PeerChannel.disconnect()` の非同期処理が終わる前に検査すると、まだ解放中のオブジェクトをリークと誤検出する可能性がある。`SoraMediaChannel.Listener.onClose` は `SoraMediaChannel.internalDisconnect()` から同期的に呼ばれ、`PeerChannel.closeInternal()` の完了は待たない。非同期の解放完了をテストからどう待つか、または LeakCanary の待機時間内で完了するかを検討する。
- リーク検出時の例外 `NoLeakAssertionFailedError` にはヒープ解析結果が含まれ、既存の `TEST-*.xml` とレポートの artifact に含まれる想定である。artifact にリークトレースが実際に含まれることと、資格情報や内部 URL が新たに保存されないことを確認する。

### 検証項目

- LeakCanary 2.14 が本リポジトリの AGP 9.2.1 / Kotlin 2.2.10 / JDK 25 / compileSdk 36 でビルドできること。
- GMD の API 35 arm64 エミュレータで、instrumented test からのヒープダンプと解析が完了すること。
- クリーンな E2E テストではリーク検査が失敗せず、追加時間が 45 分のタイムアウトに収まること。監視対象がある場合の待機時間 (GC、2 秒の待機 2 回、`retainedDelayMillis` 5 秒) と、リーク検出時のヒープダンプ・解析時間を実測する。
- 意図的に `SoraMediaChannel` を保持したテストで `assertNoLeaks()` が失敗し、`NoLeakAssertionFailedError` とリークトレースがテストレポートに残ること。
- テスト失敗時に `DetectLeaksAfterTestSuccess` がリーク検査を行わず、元の失敗が維持されること。

## 完了条件

- CI (E2E テスト) に LeakCanary を導入するかどうか、導入する場合の依存関係・検査対象・監視方法・切断待ちの扱いを決定していること。
- 導入する場合、変更対象ファイルと検証結果を本 issue に記載し、実装に着手できる状態になっていること。

## 変更対象ファイル

- `gradle/libs.versions.toml`
- `sora-android-sdk/build.gradle.kts`
- `sora-android-sdk/src/androidTest/kotlin/jp/shiguredo/sora/sdk/SoraE2ETestBase.kt`
- `sora-android-sdk/src/androidTest/kotlin/jp/shiguredo/sora/sdk/channel/rtc/CameraVideoFitConversionTest.kt` (検査対象にする場合)
- テスト内のチャンネル生成・切断箇所

## 関連 issue

- `0040`: 複数の `PeerConnectionFactory` を同時に利用した場合のスレッド・メモリ挙動を調査する pending issue。本 issue はテスト基盤に LeakCanary を導入するものであり、個別のリーク調査とは目的が異なる。
