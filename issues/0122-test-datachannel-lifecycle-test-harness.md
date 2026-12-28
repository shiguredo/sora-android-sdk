# PeerChannelDataChannelLifecycleTest の skip 時と失敗時の後始末を修正する

- Created: 2026-12-25
- Completed: {YYYY-MM-DD}
- Branch: feature/fix-datachannel-lifecycle-test-harness
- Polished: {YYYY-MM-DD}

## 目的

`PeerChannelDataChannelLifecycleTest` が、対応外 ABI や `setUp()` の失敗時にテストエラーにならず、失敗時にもレース用スレッドや待ち合わせを残さず、assert とテスト名が実際に確認している内容と一致するようにする。

## 現状（着手時）

- `setUp()` は arm64 の `assumeTrue` を `factory` / `connection` の初期化前に実行するが、`tearDown()` は両方を無条件に dispose する。JUnit 4 は `@Before` の assumption 失敗でも `@After` を実行するため、非 arm64 環境や `setUp()` の途中失敗では `UninitializedPropertyAccessException` が発生し、skip や元の例外が失われる。
- `closing中に到着した...` のテストは、`disconnectEntered.await()` の後に `try` を開始し、その中でだけ `disconnectRelease.countDown()` を呼ぶ。待ち合わせが失敗すると executor のスレッドが release 待ちで最大 10 秒停止したままになる。
- 競合テストは `finished.await()` が false のとき `join()` に進まない。`join()` の戻り値も確認していないため、失敗時にバックグラウンドスレッドが残ったまま `tearDown()` がテスト用 PeerConnection を破棄する可能性がある。
- `RecordingListener.disconnectWaitTimedOut` は release latch が非 null のときだけ設定されるが、release latch を渡さないテスト 1・3・4 でも `assertFalse(disconnectWaitTimedOut.get())` を実行している。この assert は常に成功する。テスト 1 の `disconnectEntered` も `CountDownLatch(0)` なので、`await()` は即座に true を返す。
- テスト名と KDoc は「解放処理が 1 回だけ」「二重に解放されない」「登録されたまま残らない」と書くが、実際に確認しているのは最終的な dispose 状態と `onDisconnect` の回数だけである。`DataChannel.dispose()` は既に disposed なら早期 return するため、二重 dispose 自体をこの oracle で判別できない。
- `lateChannel` の「到着直後はまだ解放されていない」assert は、まだ `handleIncomingDataChannel()` に渡していないインスタンスに対する自明な確認になっている。

## 0117 の磨き上げでの対応状況

- `factory` と `connection` を nullable にし、`tearDown()` では初期化済みのものだけを解放するようにした。
- `closing` 中到着テストの latch 解放を `finally` に置き、登録と回収の競合テストでは `finished.await()` の結果を確認したうえでスレッドを join し、`isAlive` で終了を確認するようにした。
- 空振りする timeout assert と既定の `CountDownLatch(0)` を見直した。登録中の DataChannel は `receivedDataChannels` を直接確認し、`closeInternal()` 二重呼び出しのテスト名と KDoc を実測に合わせた。
- テストが生成した `PeerChannelImpl` を追跡し、`tearDown()` で未終了なら `disconnect()` して executor の終了まで待つようにした。LoopbackTest も peer を追跡し、後始末を `try` / `finally` で分離した。
- 残り: 競合テストのスレッドがハングした場合に `Future` のキャンセルや `shutdownNow()` まで行う仕組み。完了までは open のままにする。

## 設計方針

- `factory` と `connection` を nullable にするか初期化済みフラグで管理し、`tearDown()` で初期化済みのものだけを解放する。ABI assumption 失敗時は skip のまま、`setUp()` 失敗時は元の例外が維持されるようにする。
- latch の解放とスレッドの終了待ちを `try` / `finally` に置くか、`ExecutorService` と `Future.get()` でタイムアウトまで管理する。待ち合わせ失敗時もスレッドが終了してから `tearDown()` へ進むようにする。
- 空振りする timeout assert と既定の `CountDownLatch(0)` を見直し、テストの保証として意味のある assert だけを残す。後続の `awaitDisposed()` で検証できるものは、その旨が分かるコメントに改める。
- テスト名と KDoc を、実際に観測している「最終的に dispose されること」「`onDisconnect` が 1 回であること」などに合わせる。二重 dispose の回数や登録解除を保証するなら、テスト専用の観測点を追加したうえで表現を維持する。自明な assert は削除するか、closing 中であることを直接示す確認に置き換える。

## 完了条件

- arm64 以外の環境で ABI assumption により skip され、`tearDown()` 由来の例外で失敗しない。
- `setUp()` の途中失敗時も、元の例外を後始末の例外で隠さない。
- latch 待ちやスレッド join の失敗時に、executor やテスト用スレッドを残さない。
- timeout の否定 assert と latch の既定値が空振りせず、テスト名・KDoc が実際の assert と一致している。
- GMD の arm64 環境で既存の 5 テストが成功する。

## 関連 issue

- `0117`: DataChannel ライフサイクルテストを追加した元の issue。
