package jp.shiguredo.sora.sdk.channel.rtc

/**
 * libwebrtc のログ初期化を一度だけ試行する状態を管理します.
 *
 * `Logging.initialize` はプロセスで 1 回だけ有効です.
 * `SoraLogger.libwebrtcLogEnabled` が false の状態で `PeerConnectionFactory` の初期化に失敗し、
 * 再試行時に true へ変更する場合にも対応できるよう、初期化処理を実行したときだけ試行済みにします.
 *
 * このクラスはスレッドセーフではありません.
 * `PeerChannelImpl.initializeIfNeeded` の `@Synchronized` ロック内で使用してください.
 */
internal class LibwebrtcLoggingInitializationState {
    private var isAttempted = false

    // 有効で未試行なら initialize を実行し、その結果を返す. 実行しなかった場合は null を返す.
    fun attemptIfNeeded(
        isEnabled: Boolean,
        initialize: () -> Boolean,
    ): Boolean? {
        if (isAttempted || !isEnabled) {
            return null
        }
        return try {
            initialize()
        } finally {
            isAttempted = true
        }
    }
}
