package jp.shiguredo.sora.sdk.util

import android.util.Log

/**
 * ログ機能を提供します.
 *
 * cf.
 * - `android.util.Log`
 */
class SoraLogger {
    companion object {
        @Volatile
        var enabled = false

        /**
         * SDK から libwebrtc のログを logcat に出力するかどうか.
         *
         * `true` を指定すると、`LoggingConfig.Builder.setDebugSeverity(Logging.Severity.LS_INFO)` を
         * 設定した `LoggingConfig` を `Logging.initialize` に渡します.
         * ネイティブライブラリの読み込み前は、Java の `Logging` API からのログが
         * `java.util.logging` に出力され、この設定の対象外です.
         * `false` の場合は SDK から `Logging.initialize` を呼ばず、
         * libwebrtc の既定動作を維持します.
         * `SoraLogger.enabled` は SDK 自身のログを制御する別のスイッチです.
         * デフォルト値は false です.
         *
         * `Logging.initialize` はプロセスで 1 回だけ有効です.
         * SDK が `Logging.initialize` を呼んだとき、すでにログが初期化されていれば false が返り、
         * `SoraLogger.enabled` が true の場合は SDK が警告を出力します.
         * ネイティブライブラリの読み込み前に渡した設定が、読み込み時にネイティブコードによって
         * 無視された場合は、libwebrtc の `Logging` が警告を出力します.
         *
         * この値は初回の `PeerConnectionFactory` 初期化時に参照します.
         * `SoraLogger.libwebrtcLogEnabled` が false の状態で初回の `PeerConnectionFactory` 初期化が
         * 失敗した場合に限り、再試行時に true へ変更すると `Logging.initialize` が呼ばれます.
         * 初回の `PeerConnectionFactory` 初期化が成功した後や、一度 `Logging.initialize` を
         * 呼んだ後は、この値を変更しても反映されません.
         * 最初の接続前に指定してください.
         */
        @Volatile
        var libwebrtcLogEnabled = false

        /**
         * [libwebrtcLogEnabled] の旧名です.
         */
        @Deprecated(
            message =
                "libjingleEnabled は非推奨です。libwebrtcLogEnabled を利用してください。" +
                    "このプロパティは将来のリリースで削除される予定です。",
            replaceWith = ReplaceWith("SoraLogger.libwebrtcLogEnabled"),
            level = DeprecationLevel.WARNING,
        )
        var libjingleEnabled: Boolean
            get() = libwebrtcLogEnabled
            set(value) {
                libwebrtcLogEnabled = value
            }

        fun v(
            tag: String?,
            msg: String,
            tr: Throwable? = null,
        ) {
            if (enabled) {
                Log.v(tag, msg, tr)
            }
        }

        fun d(
            tag: String?,
            msg: String,
            tr: Throwable? = null,
        ) {
            if (enabled) {
                Log.d(tag, msg, tr)
            }
        }

        fun i(
            tag: String?,
            msg: String,
            tr: Throwable? = null,
        ) {
            if (enabled) {
                Log.i(tag, msg, tr)
            }
        }

        fun w(
            tag: String?,
            msg: String,
            tr: Throwable? = null,
        ) {
            if (enabled) {
                Log.w(tag, msg, tr)
            }
        }

        fun e(
            tag: String?,
            msg: String,
            tr: Throwable? = null,
        ) {
            if (enabled) {
                Log.e(tag, msg, tr)
            }
        }
    }
}
