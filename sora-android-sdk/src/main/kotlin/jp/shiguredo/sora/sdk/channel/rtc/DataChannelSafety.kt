package jp.shiguredo.sora.sdk.channel.rtc

import org.webrtc.DataChannel

// PeerChannelImpl.closeInternal() は切断時に DataChannel を dispose() する。
// dispose 済みの DataChannel への label() / state() / send() は、libwebrtc の
// NativeLifecycleLock が IllegalStateException を送出する。
// 切断と並行する送信や状態確認、バッファ量のログ取得がこの状態に陥っても、
// 呼び出し側が既存のエラー値またはスキップで処理できるよう、例外を捕捉して null を返す。

internal fun DataChannel.labelOrNull(): String? =
    try {
        label()
    } catch (_: IllegalStateException) {
        null
    }

internal fun DataChannel.stateOrNull(): DataChannel.State? =
    try {
        state()
    } catch (_: IllegalStateException) {
        null
    }

internal fun DataChannel.bufferedAmountOrNull(): Long? =
    try {
        bufferedAmount()
    } catch (_: IllegalStateException) {
        null
    }

internal fun DataChannel.sendOrNull(buffer: DataChannel.Buffer): Boolean? =
    try {
        send(buffer)
    } catch (_: IllegalStateException) {
        null
    }
