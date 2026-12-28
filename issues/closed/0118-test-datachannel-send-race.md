# DataChannel の送信競合経路をテストする

- Created: 2026-12-25
- Completed: 2026-12-28
- Branch: feature/fix-datachannel-send-race-tests
- Polished: 2026-12-28

## 目的

切断と並行する DataChannel 送信で dispose 済みのチャネルに触れても、未処理の例外を出さずに既存のエラー値またはスキップへ変換する防衛処理を、テストで固定する。

## 現状（着手時）

- `PeerChannelImplTest` の送信テストは `DataChannel(0L)` を `sendReAnswer()` / `sendDisconnect()` / `sendStats()` に渡すが、各メソッドは `labelOrNull()` が null を返した時点で終了する。`sendOrNull()` には到達しない。
- `SoraMediaChannelDataChannelStateTest` の `sendDataChannelMessage()` と `rpc()` のテストも、`stateOrNull()` が OPEN でないため送信前に終了する。事前の状態確認後に切断された場合の `sendOrNull()` の戻り値 `null` や、その後のエラー分類は検証されていない。
- `DataChannelSafety.kt` の `sendOrNull()` が `IllegalStateException` を捕捉して null を返す経路と、`SoraMediaChannel.rpc()` の送信失敗後の `DATA_CHANNEL_CLOSED` / `SEND_FAILED` の分岐、`sendDataChannelMessage()` の送信失敗後の `INVALID_STATE` / `SEND_FAILED` の分岐は一度も実行されていない（送信前の `stateOrNull()` による `INVALID_STATE` / `DATA_CHANNEL_CLOSED` の分岐は実行済み）。着手時点のテストは `sendOrNull()` の catch を削除しても通る。
- `PeerChannelImpl.sendStats()` の失敗ログは `sendOrNull()` が null を返した場合だけ出力され、送信結果が false の場合は失敗として記録されない。
- `DataChannelSafety.kt` のコメントは非同期コールバックも保護するように読めるが、このファイルのヘルパーは送信経路でしか使われていない。`SoraMediaChannelDataChannelStateTest` のクラスコメントも「state() は検証しない」と書いているが、dispose 済みの `state()` が投げる例外は `stateOrNull()` 経由で検証している。

## 0117 の磨き上げでの対応状況

- `sendStats()` の失敗ログ条件を `sendOrNull() != true` に変更し、`false` の場合も失敗として記録するようにした。
- state 確認後の送信処理を `sendDataChannelMessageBuffer()` と `sendRpcRequestBuffer()` として切り出し、`DataChannel(0L)` を使ったテストで `sendOrNull()` の例外捕捉とエラー分類を確認した。
- `sendDataChannelMessage()` は、送信結果が `false` で状態が OPEN でない場合も `INVALID_STATE` として扱うようにした。
- `DataChannelSafety.kt` のコメントを実際の保護範囲（送信、状態確認、バッファ量のログ取得）に合わせ、`SoraMediaChannelDataChannelStateTest` のクラスコメントも検証内容に合わせて更新した。
- この時点で残っていた項目: 実 libwebrtc の DataChannel を dispose した後に `sendOrNull()` が null を返すことのテスト。OPEN の実 DataChannel を使い、事前確認の通過後に dispose される競合を、公開 API または既存の internal なテスト境界（`sendDataChannelMessageBuffer()` / `sendRpcRequestBuffer()`）経由で決定的に再現し、null / false の分岐を固定するテスト。`sendReAnswer()` / `sendStats()` / `sendDisconnect()` の `sendOrNull()` 呼び出し経路と失敗ログのテスト。

## 設計方針

- 実 libwebrtc の DataChannel を直接 dispose した後に `sendOrNull()` を呼び、`IllegalStateException` を捕捉して null になることを確認する。
- 事前チェック通過後に DataChannel が dispose される競合を決定的に再現し、少なくとも次の分岐を固定する。
  - `sendOrNull()` が null: `sendDataChannelMessage()` は `INVALID_STATE`、`rpc()` は `DATA_CHANNEL_CLOSED` とする。`sendReAnswer()` / `sendStats()` / `sendDisconnect()` は `labelOrNull()` が null ならスキップし、`labelOrNull()` 通過後の `sendOrNull()` が null または false なら失敗ログを出して例外を出さない。
  - `sendOrNull()` が false かつ状態が OPEN: `rpc()` は `SEND_FAILED`、`sendDataChannelMessage()` は `SEND_FAILED` とする。`sendReAnswer()` / `sendStats()` / `sendDisconnect()` は失敗ログを出す。
  - `sendOrNull()` が false かつ状態が OPEN でない: `rpc()` は `DATA_CHANNEL_CLOSED`、`sendDataChannelMessage()` は `INVALID_STATE` として切断済みに扱う。`sendReAnswer()` / `sendStats()` / `sendDisconnect()` は失敗ログを出す。
- 競合を再現するために内部の分類処理をテスト境界として切り出す場合は、公開 API を増やさず、production の実際の戻り値分類と同じ関数を使う。
- `sendStats()` の失敗ログの条件を他の送信メソッドと揃え、`sendOrNull()` の null と false を両方失敗として残す。コメントの実際の保護範囲も合わせて修正する。

## 完了条件

- 実 libwebrtc の DataChannel を dispose した後に `sendOrNull()` が null を返すことと、事前チェック後の dispose 競合による null / false の分岐を、公開 API または既存の internal なテスト境界（`sendDataChannelMessageBuffer()` / `sendRpcRequestBuffer()`）で検証するテストが追加されている。
- テストを実行すると、`sendOrNull()` の catch を削除した場合、または null / false の分岐を誤った場合に失敗する。
- `sendDataChannelMessage()` と `rpc()` のエラー分類（`INVALID_STATE` / `SEND_FAILED` / `DATA_CHANNEL_CLOSED`）と、`sendReAnswer()` / `sendStats()` / `sendDisconnect()` のスキップと失敗ログの扱いがテストで確認されている。
- `sendStats()` の false 戻り値も失敗ログに記録されることをテストで確認し、関連するコメントが実装と一致している。

## 関連 issue

- `0117`: 切断と並行する DataChannel 送信の防衛処理を追加した元の issue。

## 解決方法

### 実装

- `PeerChannelImpl` の `sendReAnswer()` / `sendStats()` / `sendDisconnect()` から、ラベル取得後の送信処理を `sendReAnswerWithLabel()` / `sendStatsWithLabel()` / `sendDisconnectWithLabel()` として internal に切り出した。公開 API を増やさず、`labelOrNull()` 成功後に DataChannel が dispose される競合を実 DataChannel で再現できるようにした。
- `PeerChannelDataChannelLoopbackTest` に実 libwebrtc の DataChannel を使うテストを追加・更新した。
  - OPEN の DataChannel からラベルを取得して dispose した後に `sendOrNull()` が null を返し、`sendDataChannelMessageBuffer()` が `INVALID_STATE`、`sendRpcRequestBuffer()` が `DATA_CHANNEL_CLOSED` を返すこと
  - dispose 後にラベルを渡して `sendReAnswerWithLabel()` / `sendStatsWithLabel()` / `sendDisconnectWithLabel()` を呼ぶと、3 メソッドとも失敗ログを出して例外を出さないこと
  - OPEN の DataChannel に最大メッセージサイズを超えるバッファを `sendDataChannelMessageBuffer()` へ渡すと `INVALID_STATE` を返し、`sendRpcRequestBuffer()` へ non-null ID で渡すと `DATA_CHANNEL_CLOSED` を返して `rpcPendingResponses` が空になること。通常のメッセージ送信が `OK` を返すこと
  - close した DataChannel への `sendOrNull()` が false を返し、`sendDataChannelMessageBuffer()` が `INVALID_STATE`、`sendRpcRequestBuffer()` が `DATA_CHANNEL_CLOSED` を返すこと
  - `sendReAnswer()` / `sendStats()` / `sendDisconnect()` が、dispose 済みの DataChannel ではスキップログを出し、OPEN でない DataChannel で `sendOrNull()` が false を返す場合は失敗ログを出すこと
- `SoraMediaChannelDataChannelStateTest` に、`sendOrNull()` が false を返した場合の `CONNECTING` / `CLOSING` の分類ケースを追加し、`state != OPEN` の判定を固定した。
- ログ検証は logcat 全体を消去せず、テスト前後で `PeerChannelImpl` の警告ログの出現回数を比較する方式にした。loopback 接続処理は `connectLoopback()` へ切り出し、close 後の待機は `LoopbackListener.dataChannelClosed` を使うようにした。
- `CHANGES.md` の `## develop` の `### misc` にテスト追加のエントリを追記した。

### 検証

- `./gradlew :sora-android-sdk:ktlintCheck` が成功した。
- `./gradlew :sora-android-sdk:testDebugUnitTest` が成功した。
- GMD の `pixelApi35DebugAndroidTest` で `PeerChannelDataChannelLoopbackTest` の 7 テストが成功した（failures=0、errors=0、skipped=0）。
- `git diff --check` が問題なかった。
- 上記は未コミットの作業ツリーでのローカル検証であり、CI は未実行である。
