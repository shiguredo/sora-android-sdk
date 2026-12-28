# RPC の pending 登録と切断が競合すると TIMEOUT になる問題を修正する

- Created: 2026-12-25
- Completed: {YYYY-MM-DD}
- Branch: feature/fix-rpc-pending-disconnect-race
- Polished: 2026-12-28

## 目的

RPC の送信準備と切断が同時に進んだ場合に、応答待ちのエントリを登録したままにせず、呼び出し元へ `DATA_CHANNEL_CLOSED` を返す。

## 現状（着手時）

- `SoraMediaChannel.rpc()` は `dataChannel.stateOrNull()` で OPEN を確認した後、リクエストを組み立て、`synchronized(rpcPendingResponses)` の中で pending を登録し、その後に `sendOrNull()` を呼ぶ。
- その間に `internalDisconnect()` が `closing = true`、`failPendingRpc(DATA_CHANNEL_CLOSED)`、`rpcEnabled = false` を実行すると、切断側の pending クリアは RPC の登録より先に終わる。RPC 側はその後も pending を登録でき、`sendOrNull()` が切断完了前に true を返すことがある。
- `PeerChannelImpl.closeInternal()` は `listener = null` と `unregisterObserver()` を DataChannel の `close()` より前に実行するため、`onDataChannelClosed()` から `failPendingRpc()` が再度呼ばれることも期待できない。
- その結果、RPC は送信に成功したものの応答を受け取れず、既定のタイムアウト（5 秒）まで待って `TIMEOUT` を返す。`DATA_CHANNEL_CLOSED` を返すという切断時の期待と異なる。
- この競合は `develop` にも存在するが、今回の送信競合修正で `rpc()` の状態確認と送信処理を変更した経路に残っている。

## 0117 の磨き上げでの対応状況

- `registerPendingRpc()` で `closing` と `rpcEnabled` を `rpcPendingResponses` のロック内で確認し、`internalDisconnect()` は `closing` を立てた後に同ロックで pending を失敗させるようにした。`rpcEnabled` は `@Volatile` にし、`configureRpc()` で無効化する場合は `rpcEnabled = false` を先に反映する。
- pending の削除で待機結果の所有者を決め、Deferred の完了はロック外で行う。タイムアウト処理が pending を削除できなかった場合は、削除済みの待機側が完了する結果を待つ。これにより、切断の失敗処理とタイムアウトの競合で `TIMEOUT` になるのを防いだ。
- pending 登録後に `disconnect()` すると `DATA_CHANNEL_CLOSED` で完了すること、`closing` や RPC 無効時に登録しないことをテストした。
- 応答待機とタイムアウト処理を `awaitRpcResponse()` / `handleRpcTimeout()` に切り出し、タイムアウトを取った側が pending を削除して `Deferred` も `TIMEOUT` の例外で完了すること、別の所有者が pending を削除済みならその完了結果を受け取ること、呼び出し元のキャンセルで pending と Deferred を解放することをテストした。
- 残り: 実 `rpc()` を並行実行し、`rpc()` が初期の `rpcEnabled` / DataChannel 状態確認を通過した後に、登録先行・切断先行の両順序を latch で固定したテスト。`configureRpc()` の無効化で待機中の RPC が `NOT_AVAILABLE` になる経路のテスト。完了までは open のままにする。

## 設計方針

- `registerPendingRpc()` は `rpcPendingResponses` のロック内で `closing` と `rpcEnabled` を確認し、`internalDisconnect()` は `closing = true` を立てた後に同じロックの `failPendingRpc()` で pending を失敗させる。これにより pending 登録と `failPendingRpc()` による pending の失敗を直列化し、登録済みの pending が切断後も残らないようにする。
- `closing` が true の状態で `registerPendingRpc()` が呼ばれた場合は pending を登録せず `DATA_CHANNEL_CLOSED` を投げる。登録後に切断された場合は `failPendingRpc()` が pending を削除し、対応する `CompletableDeferred` を `DATA_CHANNEL_CLOSED` で完了させる。送信に成功した場合、呼び出し元は `awaitRpcResponse()` で同じ例外を受け取る。
- RPC が初期チェックを通過した後、pending を登録する前に切断が完了する順序と、pending を登録した後に切断が完了する順序の両方を latch で固定するテストを追加する。前者は pending が登録されず `DATA_CHANNEL_CLOSED` が返ること、後者は呼び出しがタイムアウトせず `DATA_CHANNEL_CLOSED`（送信結果が false かつ状態が OPEN の場合は `SEND_FAILED`）が返り pending が残らないことを確認する。
- `sendOrNull()` が null を返す場合は、既存どおり `DATA_CHANNEL_CLOSED` として扱い、送信結果が false の場合は事後の状態に応じて `SEND_FAILED` と `DATA_CHANNEL_CLOSED` を分ける。

## 完了条件

- `rpc()` の pending 登録と切断処理が任意の順序で競合しても、タイムアウトや pending の残留が発生しない。
- pending の登録または応答待ちの RPC が切断と競合してもタイムアウトや pending の残留は発生せず、呼び出し元へは `DATA_CHANNEL_CLOSED` の `SoraRpcException` が返る（送信結果が false かつ状態が OPEN の場合は `SEND_FAILED`）。待機中の呼び出しも切断理由の `DATA_CHANNEL_CLOSED` で完了し、切断完了後に新規に呼び出した RPC は既存どおり `NOT_AVAILABLE` になる。
- 両方の競合順序を再現する回帰テストが追加され、成功する。
- 通常の RPC と通知 RPC の既存の動作が変わらない。

## 関連 issue

- `0117`: 切断と並行する送信の競合を修正した元の issue。
