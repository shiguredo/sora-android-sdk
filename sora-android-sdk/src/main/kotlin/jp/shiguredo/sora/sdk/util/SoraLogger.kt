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
        var enabled = false

        /**
         * libwebrtc のネイティブログを logcat に出力するかどうか.
         *
         * `true` を指定すると、`LoggingConfig` のデバッグ出力の閾値を
         * `Logging.Severity.LS_INFO` として `Logging.initialize` が呼ばれ、
         * `RTC_LOG` マクロの出力が logcat に出力されます.
         * `RTC_LOG` のログのタグは出力元のファイル名になります.
         * ネイティブライブラリの読み込み後は、Java の `Logging` API から出力されるログも
         * ネイティブログへ転送され、この設定に従います.
         * Java の `Logging` API から出力されるログのタグは、呼び出し元が指定した値になります.
         * `false` の場合は SDK から `Logging.initialize` を呼ばず、
         * libwebrtc の既定動作を維持します.
         * `SoraLogger.enabled` は SDK 自身のログを制御する別のスイッチです.
         * デフォルト値は false です.
         *
         * `Logging.initialize` はプロセスで 1 回だけ有効です.
         * すでにログが初期化されている場合、`true` を指定しても設定は反映されず、
         * `SoraLogger.enabled` が true のときは SDK が警告を出力します.
         * ネイティブライブラリの読み込み前に呼んだ設定が、読み込み時にネイティブコードによって
         * 無視された場合は、libwebrtc の `Logging` が警告を出力します.
         * SDK が先にログを初期化した場合、同じプロセス内の他のコードが後から
         * `Logging.initialize` を呼んでも設定は反映されません.
         *
         * この値は最初の `PeerConnectionFactory` 初期化試行時にのみ参照されるため、
         * 最初の接続前に指定してください.
         * 最初の `PeerConnectionFactory` 初期化が失敗して再試行する場合も、
         * 値は再評価されません.
         */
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
