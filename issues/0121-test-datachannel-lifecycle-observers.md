# DataChannel ライフサイクルテストを実受信経路で検証する

- Created: 2026-12-25
- Completed: {YYYY-MM-DD}
- Branch: feature/fix-datachannel-lifecycle-receive-test
- Polished: 2026-12-28

## 目的

PeerChannelImpl の DataChannel 登録・通知・解放を、実 libwebrtc の `PeerConnection.Observer.onDataChannel` から始まる production の受信経路で検証する。

## 現状（着手時）

- `PeerChannelDataChannelLifecycleTest` は、テスト専用の独立した `PeerConnection` で作った DataChannel を、`PeerChannelImpl.handleIncomingDataChannel()` にテストスレッドから直接渡している。
- `PeerChannelImpl` は `setup()` を実行しておらず `conn` と `factory` は null のままである。`connectionObserver` を実 PeerConnection に登録しておらず、`TestPeerConnectionObserver.onDataChannel` も no-op である。
- 作成する DataChannel は offer / answer を伴わないローカルチャネルで、OPEN にならない。そのため `onDataChannelOpen()`、`onStateChange()` の OPEN / CLOSED 通知、`onMessage()`、`onDataChannelClosed()` は実行されない。
- `isDisposed()` で確認しているのは Java ラッパーが dispose されたことだけであり、`PeerConnection.Observer.onDataChannel` の委譲、実際の Observer 登録、登録解除後のコールバック停止、`PeerChannelImpl` の GC 回収は確認していない。`registerObserver()` や `connectionObserver.onDataChannel()` の委譲を削除しても着手時点の 4 テストは通る。
- m160 の `DataChannel.dispose()` は内部で `unregisterObserver()` を呼ぶため、dispose 漏れの検出にはなる。ただし、production の受信経路を直接検証していることにはならない。

## 0117 の磨き上げでの対応状況

- `PeerChannelDataChannelLoopbackTest` を追加し、実 libwebrtc の `PeerConnection` 2 個と offer / answer / ICE 候補の交換で DataChannel を OPEN にした。
- 実 `PeerConnection.Observer.onDataChannel` から始まる受信経路で、`onDataChannelOpen`、メッセージのラベル・本文・binary、`onDataChannelClosed`、切断時の解放を確認した。解放後は 200 ms の観測窓で通知回数が増えないことを確認した。
- `PeerChannelImpl.handleIncomingDataChannel()` と `closeInternal()` はテスト用に `internal` であり、production では signaling thread または単一 executor 上で動くことをコメントに明記した。ロック範囲と `RegisterObserver()` の NOTE も修正した。
- 残り: `WeakReference` を使った GC 回収の確認。完了までは open のままにする。

## 設計方針

- 実 libwebrtc の PeerConnection を 2 つ用意し、offer / answer と ICE candidate を交換して OPEN まで進める。PeerChannelImpl 側は実際の `PeerConnection.Observer.onDataChannel` から受信する経路を通す。
- `onDataChannelOpen()`、メッセージ受信、`onDataChannelClosed()` などの通知を確認した後、切断して DataChannel が dispose され、Observer コールバックがそれ以上呼ばれないことを確認する。
- 実 libwebrtc の PeerConnection と DataChannel を接続したテストで、切断後に PeerChannelImpl と関連オブジェクトが GC 回収可能であることを `WeakReference` で確認する。`WeakReference` がクリアされるまで GC を実行し、タイムアウト内に回収されることを確認する。モックやスタブは使わず、テスト用の PeerConnection と実 DataChannel を使う。
- 現在の直接呼び出しのテストは bookkeeping の補助テストとして残してよいが、production の受信経路を検証するテストと区別する。テストから呼ぶ internal メソッドがテスト専用であることと、production では signaling thread 上で実行される前提をコメントに明記する。
- handleIncomingDataChannel() とロック範囲のコメントについて、登録と回収対象の取り出しまでがロックの対象で、実際の dispose はロック外であることを実装に合わせる。`registerObserver()` が登録時に現在の state を onStateChange で即時通知するという NOTE も m160 の実装に照らして見直す。

## 完了条件

- 実 PeerConnection の `onDataChannel` から PeerChannelImpl の受信処理へ到達するテストが追加されている。
- OPEN、メッセージ受信、切断時の DataChannel 解放と通知停止を確認でき、`connectionObserver.onDataChannel()` の委譲や `registerObserver()` をなくすとテストが失敗する。
- GMD の arm64 環境で、追加したテストが skip されずに成功する。
- 実 libwebrtc の PeerConnection と DataChannel を接続したテストで、切断後に `WeakReference` がクリアされるまで GC を実行し、`PeerChannelImpl` と関連オブジェクトが回収されることを確認できる。
- テスト用の直接呼び出しと production の実行スレッド条件、ロック範囲、`RegisterObserver()` の挙動に関するコメントが実装と一致している。

## 関連 issue

- `0117`: DataChannel ライフサイクルテストを追加した元の issue。
