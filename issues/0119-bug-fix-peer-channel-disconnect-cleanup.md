# 切断通知の例外で PeerChannel の解放処理が中断されないようにする

- Created: 2026-12-25
- Completed: {YYYY-MM-DD}
- Branch: feature/fix-peer-channel-disconnect-cleanup
- Polished: 2026-12-28

## 目的

切断通知の利用者コールバックが例外を投げても、PeerChannel が保持する DataChannel、PeerConnection、PeerConnectionFactory、Executor を確実に解放する。

## 現状（着手時）

- `PeerChannelImpl.closeInternal()` は `closing = true` と `receivedDataChannels` の回収をした後、DataChannel の解放ループより前に `listener?.onDisconnect(disconnectReason)` を呼ぶ。
- `SoraMediaChannel` の `peerListener.onDisconnect()` は `internalDisconnect()` を呼び、そこから利用者の `Listener.onClose` まで同期的に到達する。利用者の `onClose` が例外を投げると、例外は `closeInternal()` に伝播する。
- `closeInternal()` に `try` / `finally` がないため、例外時は回収済みの DataChannel の `unregisterObserver()` / `close()` / `dispose()`、`conn?.dispose()`、ローカルマネージャ、Factory、Executor の解放がすべて省略される。`closing` は既に true で回収リストも消えているため、後から再試行できない。
- この呼び出し順序は以前から存在するが、DataChannel の解放処理が `onDisconnect()` の後に追加されたため、利用者コールバックの例外で今回のリーク修正も成立しなくなる。
- `dataChannelLock` は closing 判定、受信登録、一覧への追加、回収対象の取り出しまでしか保護しておらず、実際の `unregisterObserver()` / `close()` / `dispose()` はロック外である。`handleIncomingDataChannel()` について「呼び出し元で DataChannel を解放する」と書いたコメントも、実際の解放処理が同じ関数内にある実装と食い違っている。

## 0117 の磨き上げでの対応状況

- `closeInternal()` の `onDisconnect()` を `try` / `finally` で囲み、例外時も `disposeResources()` で DataChannel、`conn`、ローカルマネージャ、`factory`、`executor`、`executorDispatcher` を解放するようにした。
- DataChannel ごとの `unregisterObserver()` / `close()` / `dispose()` は個別に例外を捕捉して後続へ進むようにした。
- `onDisconnect` が例外を投げるテストで DataChannel の解放、例外の伝播、`onDisconnect` 回数、executor の終了を確認した。
- 残り: 実 `PeerConnection` を接続した状態で `onDisconnect` に例外を投げさせ、`conn` / factory / ローカルマネージャの解放まで確認するテスト。完了までは open のままにする。

## 設計方針

- `closing` の設定と回収対象の取り出しは先に完了させ、その後の `onDisconnect()` と全リソースの解放を `try` / `finally` で保護する。通知の順序は保ち、通知の例外があっても DataChannel と各ネイティブリソースを必ず解放する。
- 通知の例外は握りつぶさず、既存どおり呼び出し元へ再スローして解放完了後に伝播させる。少なくとも解放完了前に例外で関数を抜けない構造にする。
- 実 `PeerConnection` を接続した状態で listener が例外を投げる回帰テストを追加し、DataChannel が dispose 済みになること、`conn` / `factory` / ローカルマネージャ / `executor` の解放まで確認する。
- `closeInternal()` をテストから直接呼べる状態にする場合はテスト専用であることと単一 Executor 上の処理であることを明記する。ロック範囲、回収、`handleIncomingDataChannel()` の解放位置に関するコメントを実装に合わせる。

## 完了条件

- `listener.onDisconnect()` が例外を投げても、回収済みの DataChannel、`conn`、ローカルマネージャ、`factory`、`executor`、`executorDispatcher` が解放される。
- 通常の切断経路では、既存の通知順序と例外伝播が維持される。
- 実 `PeerConnection` を接続した状態で `onDisconnect` に例外を投げさせ、DataChannel、`conn`、ローカルマネージャ、`factory`、`executor` の解放まで確認するテストが追加され、成功する。
- 関連するテスト用境界とロック範囲のコメントが実装と一致している。

## 関連 issue

- `0117`: DataChannel の Observer リークを修正した元の issue。
