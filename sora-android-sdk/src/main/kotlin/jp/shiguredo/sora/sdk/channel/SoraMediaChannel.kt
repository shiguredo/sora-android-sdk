package jp.shiguredo.sora.sdk.channel

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import io.reactivex.rxkotlin.subscribeBy
import io.reactivex.schedulers.Schedulers
import jp.shiguredo.sora.sdk.BuildConfig
import jp.shiguredo.sora.sdk.channel.data.ChannelAttendeesCount
import jp.shiguredo.sora.sdk.channel.option.PeerConnectionOption
import jp.shiguredo.sora.sdk.channel.option.SoraForwardingFilterOption
import jp.shiguredo.sora.sdk.channel.option.SoraMediaOption
import jp.shiguredo.sora.sdk.channel.rpc.SoraRpcError
import jp.shiguredo.sora.sdk.channel.rpc.SoraRpcErrorReason
import jp.shiguredo.sora.sdk.channel.rpc.SoraRpcException
import jp.shiguredo.sora.sdk.channel.rpc.SoraRpcMessage
import jp.shiguredo.sora.sdk.channel.rpc.SoraRpcParser
import jp.shiguredo.sora.sdk.channel.rpc.SoraRpcResult
import jp.shiguredo.sora.sdk.channel.rtc.PeerChannel
import jp.shiguredo.sora.sdk.channel.rtc.PeerChannelImpl
import jp.shiguredo.sora.sdk.channel.rtc.PeerNetworkConfig
import jp.shiguredo.sora.sdk.channel.rtc.sendOrNull
import jp.shiguredo.sora.sdk.channel.rtc.stateOrNull
import jp.shiguredo.sora.sdk.channel.signaling.SignalingChannel
import jp.shiguredo.sora.sdk.channel.signaling.SignalingChannelCloseEvent
import jp.shiguredo.sora.sdk.channel.signaling.SignalingChannelImpl
import jp.shiguredo.sora.sdk.channel.signaling.message.MessageConverter
import jp.shiguredo.sora.sdk.channel.signaling.message.NotificationMessage
import jp.shiguredo.sora.sdk.channel.signaling.message.OfferConfig
import jp.shiguredo.sora.sdk.channel.signaling.message.OfferMessage
import jp.shiguredo.sora.sdk.channel.signaling.message.PushMessage
import jp.shiguredo.sora.sdk.channel.signaling.message.SwitchedMessage
import jp.shiguredo.sora.sdk.channel.tls.PemDecoder
import jp.shiguredo.sora.sdk.error.SoraDisconnectReason
import jp.shiguredo.sora.sdk.error.SoraErrorReason
import jp.shiguredo.sora.sdk.error.SoraMessagingError
import jp.shiguredo.sora.sdk.util.ReusableCompositeDisposable
import jp.shiguredo.sora.sdk.util.SoraLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RTCStatsCollectorCallback
import org.webrtc.RTCStatsReport
import org.webrtc.RtpParameters
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.schedule
import kotlin.coroutines.resume

/**
 * Sora への接続を行うクラスです.
 *
 * [SignalingChannel] と [PeerChannel] の管理、協調動作制御を行っています.
 * このクラスを利用することでシグナリングの詳細が隠蔽され、単一の [Listener] でイベントを受けることができます.
 *
 * シグナリングの手順とデータに関しては下記の Sora のドキュメントを参照ください.
 *  - [WebSocket 経由のシグナリング](https://sora.shiguredo.jp/doc/SIGNALING)
 *  - [DataChannel 経由のシグナリング](https://sora-doc.shiguredo.jp/DATA_CHANNEL_SIGNALING)
 *
 * @constructor
 * SoraMediaChannel インスタンスを生成します.
 *
 * @param context `android.content.Context`
 * @param signalingEndpoint シグナリングの URL
 * @param signalingEndpointCandidates シグナリングの URL (クラスター機能で複数の URL を利用したい場合はこちらを指定する)
 * @param signalingMetadata デフォルト値は `null` であり、`signalingMetadata` は未指定時 (`null`) と `JsonNull` を指定した場合は connect メッセージに `metadata` を含めない。それ以外の値 (空文字を含む) はそのまま送信する
 * @param channelId Sora に接続するためのチャネル ID
 * @param mediaOption 映像、音声に関するオプション
 * @param timeoutSeconds WebSocket の接続タイムアウト (秒)
 * @param listener イベントリスナー
 * @param clientId connect メッセージに含める `client_id`
 * @param signalingNotifyMetadata `signalingNotifyMetadata` は、未指定時 (`null`) と `JsonNull` を指定した場合は connect メッセージに `signaling_notify_metadata` を含めない。それ以外の値 (空文字を含む) はそのまま送信する
 * @param dataChannelSignaling connect メッセージに含める `data_channel_signaling`
 * @param ignoreDisconnectWebSocket connect メッセージに含める `ignore_disconnect_websocket`
 * @param dataChannels connect メッセージに含める `data_channels`
 * @param bundleId connect メッセージに含める `bundle_id`
 * @param forwardingFilterOption 転送フィルター機能の設定
 * @param forwardingFiltersOption リスト形式の転送フィルター機能の設定
 * @param insecure WebSocket と TURN-TLS のサーバー証明書検証をスキップするかどうか
 * @param caCertificate WebSocket と TURN-TLS の接続で使用する CA 証明書を PEM 文字列で指定。証明書はちょうど 1 個だけを含む PEM を指定します（複数証明書を連結した PEM を指定した場合は `IllegalArgumentException` を送出します）。システムの信頼ストアを使用せず、指定された CA 証明書のみを使用します。不正な PEM 文字列を指定した場合は `IllegalArgumentException` を送出します。
 * @param clientCertificate mTLS で使用するクライアント証明書を PEM 文字列で指定。証明書チェーンの場合は複数の証明書を連結した PEM を指定します。WebSocket と TURN-TLS の両方に適用されます。不正な PEM 文字列を指定した場合は `IllegalArgumentException` を送出します。
 * @param clientPrivateKey mTLS で使用するクライアント証明書に対応する秘密鍵を PKCS#8 PEM 文字列で指定。WebSocket と TURN-TLS の両方に適用されます。PKCS#8 以外の形式や不正な PEM 文字列を指定した場合は `IllegalArgumentException` を送出します。
 */
class SoraMediaChannel
    @JvmOverloads
    constructor(
        private val context: Context,
        private val signalingEndpoint: String? = null,
        private val signalingEndpointCandidates: List<String> = emptyList(),
        private val channelId: String,
        private val signalingMetadata: Any? = null,
        private val mediaOption: SoraMediaOption,
        private val timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
        private var listener: Listener?,
        private val clientId: String? = null,
        private val signalingNotifyMetadata: Any? = null,
        private val peerConnectionOption: PeerConnectionOption = PeerConnectionOption(),
        dataChannelSignaling: Boolean? = null,
        ignoreDisconnectWebSocket: Boolean? = null,
        dataChannels: List<Map<String, Any>>? = null,
        private var bundleId: String? = null,
        @Deprecated(
            "この項目は 2025 年 12 月リリースの Sora にて廃止されました。forwardingFiltersOption を利用してください",
            ReplaceWith("forwardingFiltersOption"),
            DeprecationLevel.WARNING,
        )
        private val forwardingFilterOption: SoraForwardingFilterOption? = null,
        private val forwardingFiltersOption: List<SoraForwardingFilterOption>? = null,
        private val insecure: Boolean = false,
        caCertificate: String? = null,
        clientCertificate: String? = null,
        clientPrivateKey: String? = null,
    ) {
        companion object {
            private val TAG = SoraMediaChannel::class.simpleName

            const val DEFAULT_TIMEOUT_SECONDS = 10L

            // RPC のデフォルトタイムアウト (5 秒)
            // この定数を使用する withTimeout がミリ秒指定のためミリ秒表現になっている
            private const val DEFAULT_RPC_TIMEOUT_MILLIS = 5_000L
            private const val WEBSOCKET_DISCONNECT_DELAY_SECONDS = 10L

            private val WEBSOCKET_RECEIVED_NOTIFY_TYPES =
                setOf("offer", "update", "re-offer", "switched", "redirect")
            private val WEBSOCKET_SENT_NOTIFY_TYPES =
                setOf("connect", "answer", "candidate", "update", "re-answer", "disconnect")
            private val DATA_CHANNEL_RECEIVED_NOTIFY_TYPES = setOf("re-offer", "close")
            private val DATA_CHANNEL_SENT_NOTIFY_TYPES = setOf("re-answer", "disconnect")
        }

        // connect メッセージに含める `data_channel_signaling`
        private val connectDataChannelSignaling: Boolean?

        // connect メッセージに含める `ignore_disconnect_websocket`
        private val connectIgnoreDisconnectWebSocket: Boolean?

        // connect メッセージに含める `data_channels`
        private val connectDataChannels: List<Map<String, Any>>?

        // メッセージング機能で利用する DataChannel
        // offer メッセージに含まれる `data_channels` のうち、 label が # から始まるもの
        private var dataChannelsForMessaging: List<Map<String, Any>>? = null

        // クライアント側で OPEN になったメッセージング用 DataChannel のラベル集合
        // onDataChannel の通知条件（全メッセージング用ラベルが OPEN になること）の判定に使う。
        // ConcurrentHashMap.newKeySet() は Android API 24 以降でしか提供されないため、
        // minSdk 21 で動作する Collections.newSetFromMap を利用する
        private val openedMessagingLabels: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

        // クライアント側で OPEN になった DataChannel のラベル集合（全ラベル対象）
        // onDataChannelOpened の重複通知防止に使う
        private val openedDataChannelLabels: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

        // DataChannel の状態を保護するロック
        // dataChannels と 2 つのラベル集合、 onDataChannelNotified は互いに整合していなければならないため、
        // 状態の確認から更新までをこのロックで直列化する
        private val dataChannelStateLock = Any()

        // SoraMediaChannel.Listener.onDataChannel を通知すると決定済みかどうか
        // 全メッセージング用ラベルが OPEN になった時点で一度だけ通知するためのフラグ。
        // sendDataChannelMessage の送信準備完了判定にも使う。
        // 通知の直前に切断が始まった場合は true のまま通知されないことがある (切断処理で false に戻す)。
        // 送信 API はロックを取らずに参照するため、可視性を保証する目的で @Volatile を付ける
        @Volatile
        private var onDataChannelNotified: Boolean = false

        // RPC 機能が Sora 側で有効化されているかを示すフラグ
        // true の場合でも、実際に RPC を呼び出せるかは DataChannel の状態に依存する
        // rpc() メソッド内で DataChannel の状態をチェックしている
        @Volatile
        private var rpcEnabled: Boolean = false

        // JSON-RPC 2.0 のリクエストとレスポンスを紐付けるためのマップ
        private val rpcPendingResponses: MutableMap<Long, RpcPendingRequest> = mutableMapOf()
        private val rpcRequestIdCounter = AtomicLong(0L)

        // DataChannel 経由のシグナリングが有効なら true
        // Sora から渡された値 (= offer メッセージ) を参照して更新している
        private var offerDataChannelSignaling: Boolean = false

        // DataChannel 経由のシグナリング利用時に WebSocket の切断を無視するなら true
        // 同じく switched メッセージを参照して更新している
        private var switchedIgnoreDisconnectWebSocket: Boolean = false

        // DataChannel メッセージの ByteBuffer を String に変換するための CharsetDecoder
        // CharsetDecoder はスレッドセーフではないため注意
        private val utf8Decoder =
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)

        /**
         * メッセージングで受信したデータを UTF-8 の文字列に変換します.
         *
         * CharsetDecoder がスレッド・セーフでないため、 Synchronized を付与しています.
         * アプリケーションで大量のメッセージを処理してパフォーマンスの問題が生じた場合、独自の関数を定義して利用することを推奨します.
         *
         * @param data 受信したメッセージ
         * @return UTF-8 の文字列
         */
        @Synchronized
        fun dataToString(data: ByteBuffer): String = utf8Decoder.decode(data).toString()

        // ログ出力時に token / secret / password 系の値を再帰的にマスクする
        private fun maskSensitiveLogValue(value: Any?): Any? =
            when (value) {
                is Map<*, *> ->
                    value.mapValues { (key, nestedValue) ->
                        if (isSensitiveKey(key)) {
                            "***"
                        } else {
                            maskSensitiveLogValue(nestedValue)
                        }
                    }
                is List<*> -> value.map { maskSensitiveLogValue(it) }
                is JsonObject -> {
                    // Map と同様に、キー名が token / secret / password 系の場合は値をマスクする
                    val masked = JsonObject()
                    value.entrySet().forEach { (key, nestedValue) ->
                        if (isSensitiveKey(key)) {
                            masked.add(key, JsonPrimitive("***"))
                        } else {
                            masked.add(key, maskSensitiveLogValue(nestedValue) as JsonElement)
                        }
                    }
                    masked
                }
                is JsonArray -> {
                    val masked = JsonArray()
                    value.forEach { masked.add(maskSensitiveLogValue(it) as JsonElement) }
                    masked
                }
                else -> value
            }

        // キー名が token / secret / password 系かどうかを判定する
        private fun isSensitiveKey(key: Any?): Boolean {
            val keyString = key?.toString()?.lowercase().orEmpty()
            return (
                keyString.contains("token") ||
                    keyString.contains("secret") ||
                    keyString.contains("password") ||
                    keyString.contains("authorization") ||
                    keyString.contains("credential")
            )
        }

        // PEM 文字列から変換した CA 証明書 (未指定の場合は null)
        // WebSocket と TURN-TLS のサーバー証明書検証に利用する
        private val caCertificateX509: X509Certificate?

        // PEM 文字列から変換したクライアント証明書チェーン (未指定の場合は null)
        // 単一証明書・証明書チェーンのいずれも要素数 1 以上のリストになる
        private val clientCertificateChain: List<X509Certificate>?

        // PKCS#8 PEM 文字列から変換したクライアント秘密鍵 (未指定の場合は null)
        private val clientPrivateKeyObject: PrivateKey?

        init {
            if ((signalingEndpoint == null && signalingEndpointCandidates.isEmpty()) ||
                (signalingEndpoint != null && signalingEndpointCandidates.isNotEmpty())
            ) {
                throw IllegalArgumentException("Either signalingEndpoint or signalingEndpointCandidates must be specified")
            }

            // クライアント証明書と秘密鍵は対で指定する必要がある
            require((clientCertificate != null) == (clientPrivateKey != null)) {
                "clientCertificate and clientPrivateKey must be specified together"
            }
            // PEM 文字列を指定する場合は空文字列や空白文字列を禁止する。
            // null の場合はシステムの CA 証明書を使用するか、クライアント証明書認証を行わない。
            require(caCertificate == null || caCertificate.isNotBlank()) {
                "caCertificate must not be blank"
            }
            require(clientCertificate == null || clientCertificate.isNotBlank()) {
                "clientCertificate must not be blank"
            }
            require(clientPrivateKey == null || clientPrivateKey.isNotBlank()) {
                "clientPrivateKey must not be blank"
            }

            // 公開 API で受け取った PEM 文字列を型オブジェクトへ変換する。
            // 変換はこの 1 か所でのみ行い、変換後の値を内部コンポーネントへ引き渡す。
            // 不正な PEM の場合は PemDecoder が IllegalArgumentException を送出する。
            caCertificateX509 = caCertificate?.let { PemDecoder.decodeCertificate(it) }
            clientCertificateChain = clientCertificate?.let { PemDecoder.decodeCertificateChain(it) }
            clientPrivateKeyObject = clientPrivateKey?.let { PemDecoder.decodePkcs8PrivateKey(it) }

            // コンストラクタ以外で dataChannelSignaling, ignoreDisconnectWebSocket を参照すべきではない
            // 各種ロジックの判定には Sora のメッセージに含まれる値を参照する必要があるため、以下を利用するのが正しい
            // - offerDataChannelSignaling
            // - switchedIgnoreDisconnectWebSocket
            connectDataChannelSignaling = dataChannelSignaling
            connectIgnoreDisconnectWebSocket = ignoreDisconnectWebSocket
            connectDataChannels = dataChannels
        }

        /**
         * ロール
         */
        val role = mediaOption.role ?: mediaOption.requiredRole

        private var getStatsTimer: Timer? = null

        // sendDataChannelMessage / rpc / sendDisconnectOverDataChannel は
        // ロックを取らずに参照するため、スレッドセーフなマップを使う
        private val dataChannels = ConcurrentHashMap<String, DataChannel>()

        /**
         * [SoraMediaChannel] からコールバックイベントを受けるリスナー
         */
        interface Listener {
            /**
             * ローカルストリームが追加されたときに呼び出されるコールバック.
             *
             * cf.
             * - `org.webrtc.MediaStream`
             * - `org.webrtc.MediaStream.videoTracks`
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param ms 追加されたメディアストリーム
             */
            fun onAddLocalStream(
                mediaChannel: SoraMediaChannel,
                ms: MediaStream,
            ) {}

            /**
             * リモートストリームが追加されたときに呼び出されるコールバック.
             *
             * cf.
             * - `org.webrtc.MediaStream`
             * - `org.webrtc.MediaStream.videoTracks`
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param ms 追加されたメディアストリーム
             */
            fun onAddRemoteStream(
                mediaChannel: SoraMediaChannel,
                ms: MediaStream,
            ) {}

            /**
             * リモートストリームが削除されたときに呼び出されるコールバック.
             *
             * cf.
             * - `org.webrtc.MediaStream.label()`
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param label メディアストリームのラベル (`ms.id`)
             */
            fun onRemoveRemoteStream(
                mediaChannel: SoraMediaChannel,
                label: String,
            ) {}

            /**
             * Sora との接続が確立されたときに呼び出されるコールバック.
             *
             * cf.
             * - [PeerChannel]
             *
             * @param mediaChannel イベントが発生したチャネル
             */
            fun onConnect(mediaChannel: SoraMediaChannel) {}

            /**
             * Sora との接続が切断されたときに呼び出されるコールバック.
             *
             * cf.
             * - [PeerChannel]
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param closeEvent 切断イベント
             */
            fun onClose(
                mediaChannel: SoraMediaChannel,
                closeEvent: SoraCloseEvent,
            ) {}

            /**
             * Sora との接続が切断されたときに呼び出されるコールバック.
             *
             * cf.
             * - [PeerChannel]
             *
             * @param mediaChannel イベントが発生したチャネル
             */
            @Deprecated(
                "onClose(mediaChannel: SoraMediaChannel) は非推奨です " +
                    "onClose(mediaChannel: SoraMediaChannel, closeEvent: SoraCloseEvent) を利用してください." +
                    " このコールバックは 2027 年中に廃止予定です.",
                ReplaceWith("onClose(SoraMediaChannel, SoraCloseEvent)"),
                DeprecationLevel.WARNING,
            )
            fun onClose(mediaChannel: SoraMediaChannel) {}

            /**
             * Sora との通信やメディアでエラーが発生したときに呼び出されるコールバック.
             * message の内容がない場合は、空文字列が渡されます.
             *
             * cf.
             * - `org.webrtc.PeerConnection`
             * - `org.webrtc.PeerConnection.Observer`
             * - [PeerChannel]
             *
             * @param reason エラーの理由
             * @param message エラーの情報
             */
            fun onError(
                mediaChannel: SoraMediaChannel,
                reason: SoraErrorReason,
                message: String,
            ) {}

            /**
             * Sora との通信やメディアで警告が発生したときに呼び出されるコールバック.
             *
             * cf.
             * - `org.webrtc.PeerConnection`
             * - `org.webrtc.PeerConnection.Observer`
             * - [PeerChannel]
             *
             * @param reason 警告の理由
             */
            fun onWarning(
                mediaChannel: SoraMediaChannel,
                reason: SoraErrorReason,
            ) {}

            /**
             * Sora との通信やメディアで警告が発生したときに呼び出されるコールバック.
             *
             * cf.
             * - `org.webrtc.PeerConnection`
             * - `org.webrtc.PeerConnection.Observer`
             * - [PeerChannel]
             *
             * @param reason 警告の理由
             * @param message 警告の情報
             */
            fun onWarning(
                mediaChannel: SoraMediaChannel,
                reason: SoraErrorReason,
                message: String,
            ) {}

            /**
             * 接続しているチャネルの参加者が増減したときに呼び出されるコールバック.
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param attendees 配信者数と視聴者数を含むオブジェクト
             */
            fun onAttendeesCountUpdated(
                mediaChannel: SoraMediaChannel,
                attendees: ChannelAttendeesCount,
            ) {}

            /**
             * Sora から type: offer メッセージを受信した際に呼び出されるコールバック.
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param offer Sora から受信した type: offer メッセージ
             */
            fun onOfferMessage(
                mediaChannel: SoraMediaChannel,
                offer: OfferMessage,
            ) {}

            /**
             * シグナリングメッセージを送受信したときに呼び出されるコールバック.
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param direction 送受信方向
             * @param transportType シグナリング経路種別
             * @param rawMessage シグナリングメッセージの JSON 文字列
             */
            fun onSignalingMessage(
                mediaChannel: SoraMediaChannel,
                direction: SoraSignalingDirection,
                transportType: SoraSignalingTransportType,
                rawMessage: String,
            ) {}

            /**
             * Sora のシグナリング通知機能の通知を受信したときに呼び出されるコールバック.
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param notification Sora の通知機能により受信したメッセージ
             */
            fun onNotificationMessage(
                mediaChannel: SoraMediaChannel,
                notification: NotificationMessage,
            ) {}

            /**
             * Sora のプッシュ API によりメッセージを受信したときに呼び出されるコールバック.
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param push プッシュ API により受信したメッセージ
             */
            fun onPushMessage(
                mediaChannel: SoraMediaChannel,
                push: PushMessage,
            ) {}

            /**
             * PeerConnection の getStats() 統計情報を取得したときに呼び出されるコールバック.
             *
             * cf.
             * - https://w3c.github.io/webrtc-stats/
             * - https://developer.mozilla.org/en-US/docs/Web/API/RTCPeerConnection/getStats
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param statsReport 統計レポート
             */
            fun onPeerConnectionStatsReady(
                mediaChannel: SoraMediaChannel,
                statsReport: RTCStatsReport,
            ) {}

            /**
             * サイマルキャスト配信のエンコーダー設定を変更するためのコールバック.
             *
             * 引数の encodings は Sora が送ってきた設定を反映した RtpParameters.Encoding のリストです.
             * デフォルトの実装ではなにも行いません.
             * このコールバックを実装し、引数のオブジェクトを変更することで、アプリケーションの要件に従った
             * 設定をエンコーダーにわたすことができます.
             *
             * cf. Web 標準の対応 API は次のとおりです. libwebrtc の native(C++) と android の実装は
             * 異なりますので注意してください.
             * - https://w3c.github.io/webrtc-pc/#dom-rtcrtpencodingparameters
             * - https://w3c.github.io/webrtc-pc/#dom-rtcrtpsender-setparameters
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param encodings Sora から送信された encodings
             */
            fun onSenderEncodings(
                mediaChannel: SoraMediaChannel,
                encodings: List<RtpParameters.Encoding>,
            ) {}

            /**
             * データチャネルが利用可能になったときに呼び出されるコールバック
             *
             * 切断処理が開始済みの場合は呼び出されない。切断処理の開始と競合した場合は呼び出されることがある。
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param dataChannels Sora の offer メッセージに含まれる data_channels のうち label が # から始まるもの
             */
            fun onDataChannel(
                mediaChannel: SoraMediaChannel,
                dataChannels: List<Map<String, Any>>?,
            ) {}

            /**
             * DataChannel がラベルごとにクライアント側で OPEN になったときに呼び出されるコールバック
             *
             * [onDataChannel] がメッセージング用ラベル（# で始まるラベル）の OPEN をまとめて通知するのに対し、
             * 本コールバックはラベルを限定せず、受け取ったすべての DataChannel を対象にラベルごとに 1 回ずつ通知する。
             * C++ SDK の OnDataChannel と同様のタイミング（OPEN 遷移時）・粒度（ラベル個別）で通知する。
             * 切断処理が開始済みの場合は呼び出されない。切断処理の開始と競合した場合は呼び出されることがある。
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param label OPEN になった DataChannel のラベル
             */
            fun onDataChannelOpened(
                mediaChannel: SoraMediaChannel,
                label: String,
            ) {}

            /**
             * メッセージング機能のメッセージを受信したときに呼び出されるコールバック
             * ラベルが # から始まるメッセージのみが通知されます
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param label ラベル
             * @param data 受信したメッセージ
             */
            fun onDataChannelMessage(
                mediaChannel: SoraMediaChannel,
                label: String,
                data: ByteBuffer,
            ) {}

            /**
             * リモートトラックが追加されたときに呼び出されるコールバック.
             *
             * PeerConnection.Observer.onAddTrack は PeerChannelImpl 内部に閉じており
             * SDK 利用者が直接アクセスできないため、このコールバックを通じて
             * トラックとストリーム ID を通知する.
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param track 追加されたメディアトラック
             * @param streamId トラックが所属するストリーム ID
             */
            fun onAddRemoteTrack(
                mediaChannel: SoraMediaChannel,
                track: MediaStreamTrack,
                streamId: String,
            ) {}

            /**
             * リモートトラックが削除されたときに呼び出されるコールバック.
             *
             * PeerConnection.Observer.onRemoveTrack と onRemoveStream は PeerChannelImpl 内部に閉じており
             * SDK 利用者が直接アクセスできないため、このコールバックを通じて
             * トラック ID とストリーム ID を通知する.
             *
             * onRemoveTrack ではトラック単位の削除を、onRemoveStream では削除された
             * ストリームに属する各トラックの削除を通知する.
             *
             * 削除時点で MediaStreamTrack が JNI 側で dispose 済みの可能性があるため、
             * トラックオブジェクトではなく ID とストリーム ID で通知する.
             *
             * @param mediaChannel イベントが発生したチャネル
             * @param trackId 削除されたメディアトラックの ID
             * @param streamId トラックが所属していたストリーム ID
             */
            fun onRemoveRemoteTrack(
                mediaChannel: SoraMediaChannel,
                trackId: String,
                streamId: String,
            ) {}
        }

        // Sora とのメディア通信に使用する PeerConnection
        private var peer: PeerChannel? = null

        // Sora に送信する client offer SDP を生成するための PeerConnection
        // internalDisconnect() から到達可能にするためにフィールドとして保持する
        private var clientOfferPeer: PeerChannel? = null

        // Sora とのシグナリング通信 (WebSocket / DataChannel) を管理する
        private var signaling: SignalingChannel? = null

        // DataChennal に切り替わり済みかを示すフラグ
        private var switchedToDataChannel = false

        // 切断処理を開始したことを示すフラグ
        @Volatile
        private var closing = false

        // type: redirect で再利用するために、初回接続時の clientOffer を保持する
        private var clientOffer: SessionDescription? = null

        // DataChannel のみのシグナリングで signaling label の type: close を受信したときに取得する code と reason を保持する
        private var dataChannelSignalingCloseEvent: SoraCloseEvent? = null

        // WebSocket 切断の遅延処理用の CoroutineJob
        private var delayedWebSocketDisconnectJob: Job? = null
        private val coroutineScope = CoroutineScope(Dispatchers.IO)

        /**
         * ローカルストリームを保持する変数。
         *
         * onAddLocalStream コールバックで必ずセットされる。
         */
        private var localStream: MediaStream? = null

        /**
         * JavaAudioDeviceModule の録音処理を一時停止または再開する
         * 内部で生成した AudioDeviceModule のみ制御可能であり、外部から差し込んだ AudioDeviceModule は対象外
         */
        @Deprecated(
            "setAudioHardMute が同じ機能を提供します。こちらのメソッドは将来のリリースで削除される予定です。",
            ReplaceWith("setAudioHardMute"),
            DeprecationLevel.WARNING,
        )
        suspend fun setAudioRecordingPaused(paused: Boolean): Boolean = peer?.setAudioRecordingPaused(paused) ?: false

        /**
         * 音声のハードミュートの有効化 / 無効化を行う
         *
         * @param muted 有効化する場合は true、無効化する場合は false を指定する
         * @return 成功した場合は true、失敗した場合は false
         */
        suspend fun setAudioHardMute(muted: Boolean): Boolean = peer?.setAudioRecordingPaused(muted) ?: false

        /**
         * 音声のソフトミュートの有効化 / 無効化を行う
         *
         * @param muted 有効化する場合は true、無効化する場合は false を指定する
         * @return 成功した場合は true、失敗した場合は false
         */
        fun setAudioSoftMute(muted: Boolean): Boolean {
            val localStream =
                localStream ?: run {
                    SoraLogger.w(TAG, "Cannot call setAudioSoftMute: Local MediaStream not initialized")
                    return false
                }
            val audioTrack =
                localStream.audioTracks.firstOrNull() ?: run {
                    SoraLogger.w(TAG, "Cannot call setAudioSoftMute: Local MediaStream has no AudioTrack")
                    return false
                }
            return try {
                audioTrack.setEnabled(!muted)
                true
            } catch (e: Exception) {
                SoraLogger.w(TAG, "Failed to setAudioSoftMute: ${e.message}")
                false
            }
        }

        /**
         * 録音停止中かどうかを返す
         */
        fun isAudioRecordingPaused(): Boolean = peer?.isAudioRecordingPaused() ?: false

        /**
         * 映像のハードミュートの有効化 / 無効化を行う
         *
         * このメソッドは映像のソフトミュートを併用します。
         * ハードミュートを有効化する際は、先にソフトミュートで VideoTrack を無効化してから
         * カメラキャプチャーを停止します。
         *
         * ハードミュートを無効化する際は、カメラキャプチャーを開始してから VideoTrack を有効化します。
         *
         * IMPORTANT: このメソッドを利用するには SoraMediaOption.enableVideoUpstream で cameraConfig 引数を指定している必要があります。
         *
         * @param muted 有効化する場合は true、無効化する場合は false を指定する
         * @return 成功した場合は true、失敗した場合は false
         */
        fun setVideoHardMute(muted: Boolean): Boolean {
            if (!mediaOption.canVideoCapturerControllable) {
                SoraLogger.w(TAG, "Cannot call setVideoHardMute: videoCapturer is not controllable")
                return false
            }
            if (muted) {
                // ハードミュートを有効化する場合は先にソフトミュートを行う
                if (!setVideoSoftMute(true)) {
                    SoraLogger.w(TAG, "Failed to setVideoHardMute: setVideoSoftMute failed")
                    return false
                }
            }
            return try {
                if (muted) {
                    peer?.localVideoManager?.stopVideoCapture()
                } else {
                    peer?.localVideoManager?.startVideoCapture()
                }
                if (!muted) {
                    // ハードミュートを無効化する場合はハードミュート無効化後にソフトミュートを無効化する
                    if (!setVideoSoftMute(false)) {
                        SoraLogger.w(TAG, "Failed to setVideoHardMute: setVideoSoftMute failed")
                        return false
                    }
                }
                true
            } catch (e: Exception) {
                SoraLogger.w(TAG, "Failed to setVideoHardMute: ${e.message}")
                false
            }
        }

        /**
         * 映像のソフトミュートの有効化 / 無効化を行う
         *
         * @param muted 有効化する場合は true、無効化する場合は false を指定する
         * @return 成功した場合は true、失敗した場合は false
         */
        fun setVideoSoftMute(muted: Boolean): Boolean =
            try {
                peer?.localVideoManager?.setTrackEnabled(!muted)
                true
            } catch (e: Exception) {
                SoraLogger.w(TAG, "Failed to setVideoSoftMute: ${e.message}")
                false
            }

        /**
         * デバイスのカメラを利用している場合にフロントカメラとリアカメラを切り替える
         */
        fun switchCamera(handler: CameraVideoCapturer.CameraSwitchHandler?) {
            peer?.localVideoManager?.switchCamera(handler)
        }

        /**
         * キャプチャフォーマットを変更する
         */
        fun changeCaptureFormat(
            width: Int,
            height: Int,
            frameRate: Int,
        ) {
            peer?.localVideoManager?.changeCaptureFormat(
                width,
                height,
                frameRate,
            )
        }

        /**
         * W3C 準拠の WebRTC 統計情報を取得する
         *
         * 接続中の PeerConnection の統計情報を非同期で取得する。
         * 接続していない場合や統計情報の取得に失敗した場合は null が返される。
         *
         * cf.
         * - https://www.w3.org/TR/webrtc-stats/
         *
         * @return RTCStatsReport のインスタンス、取得失敗や Sora との WebRTC 接続が確率していない場合は null を返す。
         */
        suspend fun getStats(): RTCStatsReport? =
            // コルーチンを中断可能にしながら getStats の結果を待機
            suspendCancellableCoroutine { continuation ->
                // 現在の PeerChannel インスタンスを取得
                val currentPeer = peer
                // PeerChannel 存在しない場合のガード
                if (currentPeer == null) {
                    // 取得できないので null を返す
                    continuation.resume(null)
                    // 処理終了
                    return@suspendCancellableCoroutine
                }

                currentPeer.getStats { report ->
                    // コルーチンがまだアクティブな場合に結果を返却
                    // そうでない場合は何もしない
                    if (continuation.isActive) {
                        continuation.resume(report)
                    }
                }
            }

        /**
         * コネクション ID.
         */
        var connectionId: String? = null
            private set

        /**
         * 最初に type: connect を最初に送信したエンドポイント.
         *
         * Sora から type: redirect メッセージを受信した場合、 contactSignalingEndpoint と connectedSignalingEndpoint の値は異なります
         * type: redirect メッセージを受信しなかった場合、 contactSignalingEndpoint と connectedSignalingEndpoint は同じ値です
         */
        var contactSignalingEndpoint: String? = null
            private set

        /**
         * 接続中のエンドポイント.
         */
        var connectedSignalingEndpoint: String? = null
            private set

        private val compositeDisposable = ReusableCompositeDisposable()

        /*
         * onSignalingMessage の通知対象は sora-js-sdk と合わせる。
         * 参照: sora-js-sdk 2025.2.0 (commit: 9b76c0757cb213cc76a2e7387b24f4cd5eb73764)
         */
        private fun shouldNotifySignalingMessage(
            direction: SoraSignalingDirection,
            transportType: SoraSignalingTransportType,
            signalingType: String,
        ): Boolean =
            when (transportType) {
                SoraSignalingTransportType.WEBSOCKET ->
                    when (direction) {
                        SoraSignalingDirection.RECEIVED ->
                            signalingType in WEBSOCKET_RECEIVED_NOTIFY_TYPES
                        SoraSignalingDirection.SENT ->
                            signalingType in WEBSOCKET_SENT_NOTIFY_TYPES
                    }
                SoraSignalingTransportType.DATA_CHANNEL ->
                    when (direction) {
                        SoraSignalingDirection.RECEIVED ->
                            signalingType in DATA_CHANNEL_RECEIVED_NOTIFY_TYPES
                        SoraSignalingDirection.SENT ->
                            signalingType in DATA_CHANNEL_SENT_NOTIFY_TYPES
                    }
            }

        private fun notifySignalingMessageIfNeeded(
            direction: SoraSignalingDirection,
            transportType: SoraSignalingTransportType,
            rawMessage: String,
            signalingType: String,
        ) {
            if (!shouldNotifySignalingMessage(direction, transportType, signalingType)) {
                return
            }
            listener?.onSignalingMessage(this@SoraMediaChannel, direction, transportType, rawMessage)
        }

        private val signalingListener =
            object : SignalingChannel.Listener {
                override fun onDisconnect(
                    disconnectReason: SoraDisconnectReason?,
                    event: SignalingChannelCloseEvent?,
                ) {
                    SoraLogger.d(
                        TAG,
                        "[channel:$role] @signaling:onDisconnect " +
                            "switchedToDataChannel=$switchedToDataChannel, " +
                            "switchedIgnoreDisconnectWebSocket=$switchedIgnoreDisconnectWebSocket",
                    )
                    if (switchedToDataChannel && switchedIgnoreDisconnectWebSocket) {
                        // なにもしない
                        SoraLogger.d(TAG, "[channel:$role] @signaling:onDisconnect: IGNORE")
                    } else {
                        if (event != null) {
                            internalDisconnect(disconnectReason, SoraCloseEvent(event.code, event.reason))
                            return
                        }
                        internalDisconnect(disconnectReason)
                    }
                }

                override fun onConnect(endpoint: String) {
                    SoraLogger.d(TAG, "[channel:$role] @signaling:onOpen")

                    // SignalingChannel の初回接続時のみ contactSignalingEndpoint を設定する
                    // Sora から type: redirect を受信した場合、このコールバックは複数回実行される可能性がある
                    if (contactSignalingEndpoint == null) {
                        contactSignalingEndpoint = endpoint
                    }
                }

                override fun onInitialOffer(
                    offerMessage: OfferMessage,
                    endpoint: String,
                ) {
                    SoraLogger.d(TAG, "[channel:$role] @signaling:onInitialOffer")
                    this@SoraMediaChannel.connectionId = offerMessage.connectionId
                    handleInitialOffer(offerMessage)
                    connectedSignalingEndpoint = endpoint
                    listener?.onOfferMessage(this@SoraMediaChannel, offerMessage)
                }

                override fun onSwitched(switchedMessage: SwitchedMessage) {
                    SoraLogger.d(TAG, "[channel:$role] @signaling:onSwitched")
                    switchedIgnoreDisconnectWebSocket = switchedMessage.ignoreDisconnectWebsocket ?: false
                    handleSwitched(switchedMessage)
                }

                override fun onUpdatedOffer(sdp: String) {
                    SoraLogger.d(TAG, "[channel:$role] @signaling:onUpdatedOffer")
                    handleUpdateOffer(sdp)
                }

                override fun onReOffer(sdp: String) {
                    SoraLogger.d(TAG, "[channel:$role] @signaling:onReOffer")
                    handleReOffer(sdp)
                }

                override fun onNotificationMessage(notification: NotificationMessage) {
                    SoraLogger.d(TAG, "[channel:$role] @signaling:onNotificationMessage")
                    handleNotificationMessage(notification)
                }

                override fun onPushMessage(push: PushMessage) {
                    SoraLogger.d(TAG, "[channel:$role] @signaling:onPushMessage")
                    listener?.onPushMessage(this@SoraMediaChannel, push)
                }

                override fun onError(reason: SoraErrorReason) {
                    SoraLogger.d(TAG, "[channel:$role] @signaling:onError:$reason")
                    val ignoreError = switchedIgnoreDisconnectWebSocket
                    if (switchedToDataChannel && ignoreError) {
                        // なにもしない
                        SoraLogger.d(TAG, "[channel:$role] @signaling:onError: IGNORE reason=$reason")
                    } else {
                        // エラーをリスナーに通知
                        listener?.onError(this@SoraMediaChannel, reason, "")
                    }
                }

                override fun onError(
                    reason: SoraErrorReason,
                    message: String,
                ) {
                    SoraLogger.d(TAG, "[channel:$role] @signaling:onError:$reason:$message")
                    val ignoreError = switchedIgnoreDisconnectWebSocket
                    if (switchedToDataChannel && ignoreError) {
                        // なにもしない
                        SoraLogger.d(TAG, "[channel:$role] @signaling:onError: IGNORE reason=$reason")
                    } else {
                        // エラーをリスナーに通知
                        listener?.onError(this@SoraMediaChannel, reason, message)
                    }
                }

                override fun getStats(handler: (RTCStatsReport?) -> Unit) {
                    if (peer != null) {
                        peer!!.getStats(handler)
                    } else {
                        handler(null)
                    }
                }

                override fun onRedirect(location: String) {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onRedirect")

                    SoraLogger.i(TAG, "[channel:$role] closing old SignalingChannel")
                    signaling?.disconnect(null)

                    SoraLogger.i(TAG, "[channel:$role] opening new SignalingChannel")
                    val handler = Handler(Looper.getMainLooper())
                    handler.post {
                        connectSignalingChannel(clientOffer, location)
                    }
                }

                override fun onSignalingMessage(
                    direction: SoraSignalingDirection,
                    transportType: SoraSignalingTransportType,
                    rawMessage: String,
                    signalingType: String,
                ) {
                    notifySignalingMessageIfNeeded(direction, transportType, rawMessage, signalingType)
                }
            }

        private val peerListener =
            object : PeerChannel.Listener {
                override fun onLocalIceCandidateFound(candidate: IceCandidate) {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onLocalIceCandidateFound")
                    signaling?.sendCandidate(candidate.sdp)
                }

                override fun onRemoveRemoteStream(label: String) {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onRemoveRemoteStream:$label")
                    if (isSelfStreamId(label)) {
                        SoraLogger.d(TAG, "[channel:$role] this stream is mine, ignore")
                        return
                    }
                    listener?.onRemoveRemoteStream(this@SoraMediaChannel, label)
                }

                override fun onAddRemoteStream(ms: MediaStream) {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onAddRemoteStream msid=${ms.id}, connectionId=$connectionId")
                    if (isSelfStreamId(ms.id)) {
                        SoraLogger.d(TAG, "[channel:$role] this stream is mine, ignore: ${ms.id}")
                        return
                    }
                    listener?.onAddRemoteStream(this@SoraMediaChannel, ms)
                }

                override fun onAddRemoteTrack(
                    track: MediaStreamTrack,
                    streamId: String,
                ) {
                    SoraLogger.d(
                        TAG,
                        "[channel:$role] @peer:onAddRemoteTrack trackId=${track.id()}, streamId=$streamId, connectionId=$connectionId",
                    )
                    if (isSelfStreamId(streamId)) {
                        SoraLogger.d(TAG, "[channel:$role] this track is mine, ignore: ${track.id()}")
                        return
                    }
                    listener?.onAddRemoteTrack(this@SoraMediaChannel, track, streamId)
                }

                override fun onRemoveRemoteTrack(
                    trackId: String,
                    streamId: String,
                ) {
                    SoraLogger.d(
                        TAG,
                        "[channel:$role] @peer:onRemoveRemoteTrack trackId=$trackId, streamId=$streamId",
                    )
                    if (isSelfStreamId(streamId)) {
                        SoraLogger.d(TAG, "[channel:$role] this track is mine, ignore: $trackId")
                        return
                    }
                    listener?.onRemoveRemoteTrack(this@SoraMediaChannel, trackId, streamId)
                }

                override fun onAddLocalStream(ms: MediaStream) {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onAddLocalStream")
                    localStream = ms
                    listener?.onAddLocalStream(this@SoraMediaChannel, ms)
                }

                override fun onConnect() {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onConnect")
                    stopTimer()
                    listener?.onConnect(this@SoraMediaChannel)
                }

                override fun onDataChannelOpen(
                    label: String,
                    dataChannel: DataChannel,
                ) {
                    // 切断開始後に届いた OPEN 通知で旧セッションの DataChannel を登録し直さないよう、
                    // closing の確認から状態の更新までを同じロックで直列化する。
                    // Listener の通知はロックを保持したまま呼ばないため、通知の要否だけをここで決める。
                    // 通知順と一度だけの通知は、この関数が libwebrtc のシグナリングスレッドから
                    // 直列に呼ばれることを前提にしている
                    var shouldNotifyDataChannelOpened = false
                    var shouldNotifyDataChannel = false
                    synchronized(dataChannelStateLock) {
                        if (closing) {
                            SoraLogger.d(
                                TAG,
                                "[channel:$role] @peer:onDataChannelOpen ignored because closing=true, label=$label",
                            )
                            return@synchronized
                        }
                        // SoraMediaChannel のコンストラクタ引数 dataChannels と区別するため修飾する
                        this@SoraMediaChannel.dataChannels[label] = dataChannel
                        shouldNotifyDataChannelOpened = openedDataChannelLabels.add(label)
                        // メッセージング用ラベル（# で始まるラベル）がすべて OPEN になった時点で
                        // onDataChannel を通知する。このタイミングが「クライアント側で DataChannel が
                        // 利用可能になった」瞬間であり、サーバからの switched 受信時とは区別する。
                        if (label.startsWith("#")) {
                            openedMessagingLabels.add(label)
                            shouldNotifyDataChannel = tryMarkDataChannelNotifiedLocked()
                        }
                    }
                    // onDataChannelOpened を onDataChannel より先に通知する。
                    // ロックを解放した後に切断が始まる場合までは防げないため、通知直前に確認する
                    if (shouldNotifyDataChannelOpened && !closing) {
                        listener?.onDataChannelOpened(this@SoraMediaChannel, label)
                    }
                    if (shouldNotifyDataChannel && !closing) {
                        listener?.onDataChannel(this@SoraMediaChannel, dataChannelsForMessaging)
                    }
                }

                /**
                 * 全メッセージング用ラベルが OPEN になった時点で onDataChannelNotified を立てる.
                 *
                 * dataChannelStateLock を保持した状態で呼び出すこと.
                 *
                 * @return true の場合は onDataChannel を通知する必要がある
                 */
                private fun tryMarkDataChannelNotifiedLocked(): Boolean {
                    if (onDataChannelNotified) {
                        return false
                    }
                    val expectedLabels =
                        dataChannelsForMessaging
                            ?.mapNotNull { it["label"] as? String }
                            ?: return false
                    // メッセージング用ラベルが存在しない場合は通知しない
                    if (expectedLabels.isEmpty()) {
                        return false
                    }
                    // 未 OPEN のメッセージング用ラベルが残っている場合は通知しない
                    if (expectedLabels.any { it !in openedMessagingLabels }) {
                        return false
                    }
                    onDataChannelNotified = true
                    return true
                }

                override fun onDataChannelMessage(
                    label: String,
                    dataChannel: DataChannel,
                    dataChannelBuffer: DataChannel.Buffer,
                ) {
                    if (peer == null) {
                        return
                    }

                    SoraLogger.d(TAG, "[channel:$role] @peer:onDataChannelMessage label=$label")
                    val buffer = peer!!.unzipBufferIfNeeded(label, dataChannelBuffer.data)

                    if (label.startsWith("#")) {
                        listener?.onDataChannelMessage(this@SoraMediaChannel, label, buffer)
                    } else {
                        try {
                            val message = dataToString(buffer)

                            if (label == "rpc") {
                                handleRpcViaDataChannel(message)
                                return
                            }
                            MessageConverter.parseType(message)?.let { type ->
                                if (label == "signaling") {
                                    notifySignalingMessageIfNeeded(
                                        direction = SoraSignalingDirection.RECEIVED,
                                        transportType = SoraSignalingTransportType.DATA_CHANNEL,
                                        rawMessage = message,
                                        signalingType = type,
                                    )
                                }
                                when (label) {
                                    "signaling" -> handleSignalingViaDataChannel(dataChannel, type, message)
                                    "notify" -> handleNotifyViaDataChannel(type, message)
                                    "push" -> handlePushViaDataChannel(type, message)
                                    "stats" -> handleStatsViaDataChannel(dataChannel, type, message)
                                    "e2ee" -> {
                                        SoraLogger.i(TAG, "NOT IMPLEMENTED: label=$label, type=$type, message=$message")
                                    }
                                    else -> {
                                        SoraLogger.i(TAG, "Unknown label: label=$label, type=$type, message=$message")
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            SoraLogger.e(TAG, "failed to process DataChannel message", e)
                            // DataChannel 経由のシグナリングでメッセージ処理に失敗した場合、
                            // 例外情報を message としてリスナーに通知する
                            listener?.onError(
                                this@SoraMediaChannel,
                                SoraErrorReason.SIGNALING_FAILURE,
                                e.toString(),
                            )
                        }
                    }
                }

                override fun onDataChannelClosed(
                    label: String,
                    dataChannel: DataChannel,
                ) {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onDataChannelClosed label=$label")
                    if (label == "rpc") {
                        failPendingRpc(SoraRpcErrorReason.DATA_CHANNEL_CLOSED)
                    }

                    dataChannelSignalingCloseEvent?.let { event ->
                        internalDisconnect(SoraDisconnectReason.DATACHANNEL_ONCLOSE, event)
                        return
                    }

                    // dataChannelSignalingCloseEvent が null の場合、DataChannel が閉じられた理由を知る方法がないため reason は null にする
                    internalDisconnect(null)
                }

                override fun onSenderEncodings(encodings: List<RtpParameters.Encoding>) {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onSenderEncodings")
                    listener?.onSenderEncodings(this@SoraMediaChannel, encodings)
                }

                override fun onError(reason: SoraErrorReason) {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onError:$reason")
                    listener?.onError(this@SoraMediaChannel, reason, "")
                }

                override fun onError(
                    reason: SoraErrorReason,
                    message: String,
                ) {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onError:$reason:$message")
                    listener?.onError(this@SoraMediaChannel, reason, message)
                }

                override fun onWarning(reason: SoraErrorReason) {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onWarning:$reason")
                    listener?.onWarning(this@SoraMediaChannel, reason)
                }

                override fun onWarning(
                    reason: SoraErrorReason,
                    message: String,
                ) {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onWarning:$reason:$message")
                    listener?.onWarning(this@SoraMediaChannel, reason, message)
                }

                override fun onDisconnect(disconnectReason: SoraDisconnectReason?) {
                    SoraLogger.d(TAG, "[channel:$role] @peer:onDisconnect:$disconnectReason")

                    internalDisconnect(disconnectReason)
                }

                override fun onDataChannelSignalingMessageSent(
                    label: String,
                    rawMessage: String,
                    signalingType: String,
                ) {
                    if (label != "signaling") {
                        return
                    }
                    notifySignalingMessageIfNeeded(
                        direction = SoraSignalingDirection.SENT,
                        transportType = SoraSignalingTransportType.DATA_CHANNEL,
                        rawMessage = rawMessage,
                        signalingType = signalingType,
                    )
                }
            }

        // マルチストリーム時に自己ストリームをフィルタリングする。
        // multistreamEnabled は通常 true（enableMultistream() で設定）だが、
        // デフォルト（null）や非推奨の enableLegacyStream()（false）の場合もあるため、
        // != false で判定する。非マルチストリーム時（null）は id が
        // connectionId と一致しないため、実質的にフィルタされない。
        private fun isSelfStreamId(id: String): Boolean =
            mediaOption.multistreamEnabled != false && connectionId != null && id == connectionId

        /**
         * Sora に接続します.
         *
         * アプリケーションで接続後の処理が必要な場合は [Listener.onConnect] で行います.
         */
        @Suppress("DEPRECATION")
        fun connect() {
            try {
                val kClass = Class.forName("org.webrtc.WebrtcBuildVersion")
                val webrtcBranch = kClass.getField("webrtc_branch").get(null)
                val webrtcCommit = kClass.getField("webrtc_commit").get(null)
                val maintVersion = kClass.getField("maint_version").get(null)
                val webrtcRevision = kClass.getField("webrtc_revision").get(null)
                val webrtcBuildVersion =
                    listOf(webrtcBranch, webrtcCommit, maintVersion)
                        .joinToString(separator = ".")
                SoraLogger.d(TAG, "libwebrtc version = $webrtcBuildVersion @ $webrtcRevision")
            } catch (e: ClassNotFoundException) {
                SoraLogger.d(TAG, "connect: libwebrtc other than Shiguredo build is used.")
            }

            // ステレオ受信のための answer SDP 書き換えが有効かどうか
            val stereoAnswerSdpRewrite = if (mediaOption.audioOption.useStereoOutput) "enabled" else "disabled"
            // 旧 API の設定値をログへ出力するため、この参照の非推奨警告は connect() に付与した @Suppress で抑制している
            SoraLogger.d(
                TAG,
                """connect: SoraMediaOption
            |requiredRole               = ${mediaOption.requiredRole}
            |upstreamIsRequired         = ${mediaOption.upstreamIsRequired}
            |downstreamIsRequired       = ${mediaOption.downstreamIsRequired}
            |multistreamEnabled         = ${mediaOption.multistreamEnabled}
            |audioIsRequired            = ${mediaOption.audioIsRequired}
            |audioUpstreamEnabled       = ${mediaOption.audioUpstreamEnabled}
            |audioDownstreamEnabled     = ${mediaOption.audioDownstreamEnabled}
            |audioCodec                 = ${mediaOption.audioCodec}
            |audioBitRate               = ${mediaOption.audioBitrate}
            |audioSource                = ${mediaOption.audioOption.audioSource}
            |useStereoInput             = ${mediaOption.audioOption.useStereoInput}
            |useStereoOutput            = ${mediaOption.audioOption.useStereoOutput}
            |audioAttributes            = ${mediaOption.audioOption.audioAttributes}
            |stereoAnswerSdpRewrite     = $stereoAnswerSdpRewrite
            |videoIsRequired            = ${mediaOption.videoIsRequired}
            |videoUpstreamEnabled       = ${mediaOption.videoUpstreamEnabled}
            |videoUpstreamContext       = ${mediaOption.videoUpstreamContext}
            |videoDownstreamEnabled     = ${mediaOption.videoDownstreamEnabled}
            |videoDownstreamContext     = ${mediaOption.videoDownstreamContext}
            |videoEncoderFactory        = ${mediaOption.videoEncoderFactory}
            |videoDecoderFactory        = ${mediaOption.videoDecoderFactory}
            |videoCodec                 = ${mediaOption.videoCodec}
            |videoBitRate               = ${mediaOption.videoBitrate}
            |videoVp9Params             = ${mediaOption.videoVp9Params}
            |videoAv1Params             = ${mediaOption.videoAv1Params}
            |videoH264Params            = ${mediaOption.videoH264Params}
            |videoH265Params            = ${mediaOption.videoH265Params}
            |videoCapturer              = ${mediaOption.userSettingVideoCapturer()}
            |simulcastEnabled           = ${mediaOption.simulcastEnabled}
            |simulcastRid               = ${mediaOption.simulcastRid}
            |simulcastRequestRid        = ${mediaOption.simulcastRequestRid}
            |spotlightEnabled           = ${mediaOption.spotlightEnabled}
            |spotlightNumber            = ${mediaOption.spotlightOption?.spotlightNumber}
            |audioStreamingLanguageCode = ${mediaOption.audioStreamingLanguageCode}
            |signalingMetadata          = ${maskSensitiveLogValue(this.signalingMetadata)}
            |clientId                   = ${this.clientId}
            |bundleId                   = ${this.bundleId}
            |signalingNotifyMetadata    = ${maskSensitiveLogValue(this.signalingNotifyMetadata)}
            |forwardingFilter           = ${this.forwardingFilterOption}
            |forwardingFilters           = ${this.forwardingFiltersOption}
                """.trimMargin(),
            )

            if (closing) {
                return
            }
            startTimer()
            requestClientOfferSdp()
        }

        private var timer: Timer? = null

        private fun startTimer() {
            stopTimer()
            timer = Timer()
            timer!!.schedule(
                object : TimerTask() {
                    override fun run() {
                        timer = null
                        onTimeout()
                    }
                },
                timeoutSeconds * 1000,
            )
        }

        private fun stopTimer() {
            timer?.cancel()
            timer = null
        }

        private fun onTimeout() {
            SoraLogger.d(TAG, "[channel:$role] @peer:onTimeout")
            listener?.onError(this, SoraErrorReason.TIMEOUT, "")

            // ここに来た場合、 Sora に接続出来ていない = disconnect メッセージを送信する必要がない
            // そのため、 reason は null で良い
            internalDisconnect(null)
        }

        private fun requestClientOfferSdp() {
            val mediaOption =
                SoraMediaOption().apply {
                    enableVideoDownstream(null)
                    enableAudioDownstream()
                }
            val clientPeer =
                PeerChannelImpl(
                    appContext = context,
                    networkConfig =
                        PeerNetworkConfig(
                            serverConfig =
                                OfferConfig(
                                    iceServers = emptyList(),
                                    iceTransportPolicy = "",
                                ),
                            mediaOption = mediaOption,
                            insecure = insecure,
                            clientCertificate = clientCertificateChain,
                            clientPrivateKey = clientPrivateKeyObject,
                        ),
                    mediaOption = mediaOption,
                    insecure = insecure,
                    caCertificate = caCertificateX509,
                    listener = null,
                )
            clientOfferPeer = clientPeer
            clientPeer.run {
                val subscription =
                    requestClientOfferSdp()
                        .observeOn(Schedulers.io())
                        .subscribeBy(
                            onSuccess = {
                                SoraLogger.d(TAG, "[channel:$role] @peer:clientOfferSdp")
                                disconnect(null)
                                clientOfferPeer = null

                                if (it.isFailure) {
                                    SoraLogger.d(TAG, "[channel:$role] failed to create client offer SDP: ${it.exceptionOrNull()?.message}")
                                }
                                val handler = Handler(Looper.getMainLooper())
                                clientOffer = it.getOrNull()
                                handler.post {
                                    connectSignalingChannel(clientOffer)
                                }
                            },
                            onError = {
                                SoraLogger.w(
                                    TAG,
                                    "[channel:$role] failed request client offer SDP: ${it.message}",
                                )
                                disconnect(SoraDisconnectReason.SIGNALING_FAILURE)
                                clientOfferPeer = null
                            },
                        )
                compositeDisposable.add(subscription)
            }
        }

        // 旧 API の設定値を SignalingChannelImpl へ引き渡すため、非推奨警告を抑制する
        @Suppress("DEPRECATION")
        private fun connectSignalingChannel(
            clientOfferSdp: SessionDescription?,
            redirectLocation: String? = null,
        ) {
            // 切断処理に入っている場合は抜ける
            if (closing) {
                return
            }
            val endpoints =
                when {
                    redirectLocation != null -> listOf(redirectLocation)
                    signalingEndpointCandidates.isNotEmpty() -> signalingEndpointCandidates
                    else -> listOf(signalingEndpoint!!)
                }

            signaling =
                SignalingChannelImpl(
                    endpoints = endpoints,
                    role = role,
                    channelId = channelId,
                    connectDataChannelSignaling = connectDataChannelSignaling,
                    connectIgnoreDisconnectWebSocket = connectIgnoreDisconnectWebSocket,
                    mediaOption = mediaOption,
                    connectMetadata = signalingMetadata,
                    listener = signalingListener,
                    clientOfferSdp = clientOfferSdp,
                    clientId = clientId,
                    bundleId = bundleId,
                    signalingNotifyMetadata = signalingNotifyMetadata,
                    insecure = insecure,
                    connectDataChannels = connectDataChannels,
                    redirect = redirectLocation != null,
                    forwardingFilterOption = forwardingFilterOption,
                    forwardingFiltersOption = forwardingFiltersOption,
                    caCertificate = caCertificateX509,
                    clientCertificate = clientCertificateChain,
                    clientPrivateKey = clientPrivateKeyObject,
                )
            signaling!!.connect()
        }

        private fun handleInitialOffer(offerMessage: OfferMessage) {
            SoraLogger.d(TAG, "[channel:$role] initial offer")

            SoraLogger.d(TAG, "[channel:$role] @peer:starting")
            peer =
                PeerChannelImpl(
                    appContext = context,
                    networkConfig =
                        PeerNetworkConfig(
                            serverConfig = offerMessage.config,
                            mediaOption = mediaOption,
                            insecure = insecure,
                            clientCertificate = clientCertificateChain,
                            clientPrivateKey = clientPrivateKeyObject,
                        ),
                    mediaOption = mediaOption,
                    insecure = insecure,
                    caCertificate = caCertificateX509,
                    simulcastEnabled = offerMessage.simulcast,
                    dataChannelConfigs = offerMessage.dataChannels,
                    listener = peerListener,
                )

            if (offerMessage.dataChannels?.isNotEmpty() == true) {
                offerDataChannelSignaling = true
                dataChannelsForMessaging =
                    offerMessage.dataChannels.filter {
                        it.containsKey("label") && (it["label"] as? String)?.startsWith("#") ?: false
                    }
            }
            // リダイレクト等で offer が再送された場合に備えて、 onDataChannel 系の通知状態をリセットする。
            // dataChannels はここではクリアしない。redirect では切断処理を通らないため旧セッションの
            // DataChannel が残るが、その扱いはこのリセットの対象外とする
            synchronized(dataChannelStateLock) {
                resetDataChannelNotificationStateLocked()
            }
            configureRpc(offerMessage)

            if (0 < peerConnectionOption.getStatsIntervalMSec) {
                getStatsTimer = Timer()
                SoraLogger.d(TAG, "Schedule getStats with interval ${peerConnectionOption.getStatsIntervalMSec} [msec]")
                getStatsTimer?.schedule(0L, peerConnectionOption.getStatsIntervalMSec) {
                    val currentPeer = peer ?: return@schedule
                    currentPeer.getStats(
                        RTCStatsCollectorCallback {
                            listener?.onPeerConnectionStatsReady(this@SoraMediaChannel, it)
                        },
                    )
                }
            }
            peer?.run {
                val subscription =
                    handleInitialRemoteOffer(offerMessage.sdp, offerMessage.mid, offerMessage.encodings)
                        .observeOn(Schedulers.io())
                        .subscribeBy(
                            onSuccess = {
                                SoraLogger.d(TAG, "[channel:$role] @peer:answer")
                                signaling?.sendAnswer(it.description)
                            },
                            onError = {
                                val msg = "[channel:$role] failure in handleInitialOffer: ${it.message}"
                                SoraLogger.w(TAG, msg, it)
                                disconnect(SoraDisconnectReason.SIGNALING_FAILURE)
                            },
                        )
                compositeDisposable.add(subscription)
            }
        }

        private fun handleSwitched(switchedMessage: SwitchedMessage) {
            switchedToDataChannel = true
            switchedIgnoreDisconnectWebSocket = switchedMessage.ignoreDisconnectWebsocket ?: false
            val earlyCloseWebSocket = switchedIgnoreDisconnectWebSocket
            // ignore_disconnect_websocket が true の場合は、 WebSocket の接続は不要となるので切断する
            // WebSocket 経由でシグナリングメッセージを送信する際、
            // WebSocket 切断とのレースコンディションを最小限に抑えるため WebSocket の切断までに遅延を入れる。
            // TODO: WebSocket 切断の遅延より長く DataChannel の確立が遅延した場合、 WebSocket 切断と
            //       type: disconnect のレースコンディションは存在するため
            //       DataChannel の signaling ラベルがオープンしてることを確認してから WebSocket の切断を行う必要がある
            //       ただし現在の実装でも実用上はほぼ問題ないと想定されるため、対応優先度は低い
            if (earlyCloseWebSocket) {
                delayedWebSocketDisconnectJob =
                    coroutineScope.launch {
                        // delay はミリ秒
                        delay(WEBSOCKET_DISCONNECT_DELAY_SECONDS * 1000)
                        // WebSocket の切断を行う
                        signaling?.disconnect(null)
                    }
            }
            // NOTE: onDataChannel はここでは通知しない。
            //       クライアント側ですべてのメッセージング用 DataChannel が OPEN になった時点で
            //       onDataChannelOpen から通知する。
        }

        // onDataChannel 系の通知状態を初期状態に戻す.
        // 3 つの状態は互いに整合していなければならないため、必ず dataChannelStateLock を保持して呼び出す.
        private fun resetDataChannelNotificationStateLocked() {
            openedMessagingLabels.clear()
            openedDataChannelLabels.clear()
            onDataChannelNotified = false
        }

        private fun handleUpdateOffer(sdp: String) {
            peer?.run {
                val subscription =
                    handleUpdatedRemoteOffer(sdp)
                        .observeOn(Schedulers.io())
                        .subscribeBy(
                            onSuccess = {
                                SoraLogger.d(TAG, "[channel:$role] @peer:about to send updated answer")
                                signaling?.sendUpdateAnswer(it.description)
                            },
                            onError = {
                                val msg = "[channel:$role] failed handle updated offer: ${it.message}"
                                SoraLogger.w(TAG, msg)
                                disconnect(SoraDisconnectReason.SIGNALING_FAILURE)
                            },
                        )
                compositeDisposable.add(subscription)
            }
        }

        private fun handleReOffer(sdp: String) {
            peer?.run {
                val subscription =
                    handleUpdatedRemoteOffer(sdp)
                        .observeOn(Schedulers.io())
                        .subscribeBy(
                            onSuccess = {
                                SoraLogger.d(TAG, "[channel:$role] @peer:about to send re-answer")
                                signaling?.sendReAnswer(it.description)
                            },
                            onError = {
                                val msg = "[channel:$role] failed handle re-offer: ${it.message}"
                                SoraLogger.w(TAG, msg)
                                disconnect(SoraDisconnectReason.SIGNALING_FAILURE)
                            },
                        )
                compositeDisposable.add(subscription)
            }
        }

        /**
         * DataChannel 経由のシグナリングの signaling ラベルで受信したメッセージを処理します.
         */
        private fun handleSignalingViaDataChannel(
            dataChannel: DataChannel,
            type: String,
            message: String,
        ) {
            when (type) {
                "re-offer" -> {
                    val reOfferMessage = MessageConverter.parseReOfferMessage(message)
                    handleReOfferViaDataChannel(dataChannel, reOfferMessage.sdp)
                }
                "close" -> {
                    val closeMessage = MessageConverter.parseCloseMessage(message)
                    // DataChannel のみのシグナリング かつ Sora の設定で `data_channel_signaling_close_message` が有効な場合に
                    // Sora から切断が発生した際、DataChannel を閉じる前に `type: close` メッセージが送られてくるため、
                    // dataChannelSignalingCloseEvent に code と reason を設定する
                    dataChannelSignalingCloseEvent = SoraCloseEvent(closeMessage.code, closeMessage.reason)
                }
                else -> {
                    SoraLogger.i(TAG, "Unknown signaling type: type=$type, message=$message")
                }
            }
        }

        private fun handleReOfferViaDataChannel(
            dataChannel: DataChannel,
            sdp: String,
        ) {
            peer?.run {
                val subscription =
                    handleUpdatedRemoteOffer(sdp)
                        .observeOn(Schedulers.io())
                        .subscribeBy(
                            onSuccess = {
                                SoraLogger.d(TAG, "[channel:$role] @peer:about to send re-answer")
                                peer?.sendReAnswer(dataChannel, it.description)
                            },
                            onError = {
                                val msg = "[channel:$role] failed handle re-offer: ${it.message}"
                                SoraLogger.w(TAG, msg)
                                disconnect(SoraDisconnectReason.SIGNALING_FAILURE)
                            },
                        )
                compositeDisposable.add(subscription)
            }
        }

        /**
         * DataChannel 経由のシグナリングの notify ラベルで受信したメッセージを処理します.
         */
        private fun handleNotifyViaDataChannel(
            type: String,
            message: String,
        ) {
            when (type) {
                "notify" -> {
                    val notificationMessage = MessageConverter.parseNotificationMessage(message)
                    handleNotificationMessage(notificationMessage)
                }
                else -> {
                    SoraLogger.i(TAG, "Unknown notify type: type=$type, message=$message")
                }
            }
        }

        /**
         * DataChannel 経由のシグナリングの push ラベルで受信したメッセージを処理します.
         */
        private fun handlePushViaDataChannel(
            type: String,
            message: String,
        ) {
            when (type) {
                "push" -> {
                    val pushMessage = MessageConverter.parsePushMessage(message)
                    listener?.onPushMessage(this@SoraMediaChannel, pushMessage)
                }
                else -> {
                    SoraLogger.i(TAG, "Unknown push type: type=$type, message=$message")
                }
            }
        }

        /**
         * DataChannel 経由のシグナリングの stats ラベルで受信したメッセージを処理します.
         */
        private fun handleStatsViaDataChannel(
            dataChannel: DataChannel,
            type: String,
            message: String,
        ) {
            when (type) {
                "req-stats" -> {
                    // req-stats は type しかないので parse しない
                    handleReqStats(dataChannel)
                }
                else -> {
                    SoraLogger.i(TAG, "Unknown stats type: type=$type, message=$message")
                }
            }
        }

        private fun handleReqStats(dataChannel: DataChannel) {
            val currentPeer = peer ?: return
            currentPeer.getStats { reports ->
                if (reports != null) {
                    currentPeer.sendStats(dataChannel, reports)
                }
            }
        }

        /**
         * RPC ラベルで受信したメッセージを処理します.
         */
        private fun handleRpcViaDataChannel(message: String) {
            if (!rpcEnabled) {
                SoraLogger.w(TAG, "[channel:$role] RPC 無効のため受信メッセージを破棄します")
                return
            }
            val parsed =
                try {
                    SoraRpcParser.parse(message)
                } catch (e: SoraRpcException) {
                    SoraLogger.w(
                        TAG,
                        "[channel:$role] RPC メッセージの解析に失敗しました message=$message error=${e.message}",
                    )
                    return
                }

            when (parsed) {
                is SoraRpcMessage.Response -> {
                    val pending = completeRpcPending(parsed.id, parsed)
                    if (pending == null) {
                        SoraLogger.w(TAG, "[channel:$role] RPC 応答の待機中エントリが存在しません id=${parsed.id}")
                    }
                }

                is SoraRpcMessage.Error -> {
                    val pending = parsed.id?.let { completeRpcPending(it, parsed) }
                    if (pending == null) {
                        SoraLogger.w(TAG, "[channel:$role] RPC エラーの待機中エントリが存在しません id=${parsed.id}")
                    }
                }
            }
        }

        private fun configureRpc(offerMessage: OfferMessage) {
            val rpcMethodsFromOffer = offerMessage.rpcMethods ?: emptyList()
            val hasRpcLabel =
                offerMessage.dataChannels?.any { (it["label"] as? String) == "rpc" } ?: false
            val newRpcEnabled = hasRpcLabel && rpcMethodsFromOffer.isNotEmpty()
            // 既に RPC が有効で、新しい設定で無効になる場合のみ pending リクエストを失敗させる
            if (rpcEnabled && !newRpcEnabled) {
                // 先に rpcEnabled を false にしてから pending を失敗させる。
                // 逆順にすると、失敗処理の後に pending が登録される競合が生じる。
                rpcEnabled = false
                failPendingRpc(SoraRpcErrorReason.NOT_AVAILABLE)
            } else {
                rpcEnabled = newRpcEnabled
            }
        }

        private fun completeRpcPending(
            key: Long,
            message: SoraRpcMessage,
        ): RpcPendingRequest? {
            // pending の削除で待機結果の所有者を決め、Deferred の完了はロック外で行う。
            // ロック内で完了すると、利用者側のコルーチンがロックを保持したまま再開し得る。
            val pending =
                synchronized(rpcPendingResponses) {
                    rpcPendingResponses.remove(key)
                } ?: return null
            // complete() が false を返した場合は既に完了済み
            if (!pending.deferred.complete(message)) {
                SoraLogger.w(TAG, "[channel:$role] RPC レスポンスは既に完了しています key=$key")
            }
            return pending
        }

        private fun failPendingRpc(reason: SoraRpcErrorReason) {
            val pending =
                synchronized(rpcPendingResponses) {
                    val values = rpcPendingResponses.values.toList()
                    rpcPendingResponses.clear()
                    values
                }
            // 削除で所有者を決めた後、Deferred の完了はロック外で行う。
            pending.forEach { pendingRequest ->
                val exception = SoraRpcException(reason, reason.message)
                pendingRequest.deferred.completeExceptionally(exception)
            }
        }

        // pending の登録は rpcPendingResponses のロックで行う。
        // 切断処理は closing を立てた後に同じロックで待機中の RPC を失敗させるため、
        // 登録済みの pending は必ず失敗し、失敗処理の後に新しい pending が残ることもない。
        internal fun registerPendingRpc(id: Long): CompletableDeferred<SoraRpcMessage> {
            val deferred = CompletableDeferred<SoraRpcMessage>()
            synchronized(rpcPendingResponses) {
                if (closing) {
                    throw SoraRpcException(
                        SoraRpcErrorReason.DATA_CHANNEL_CLOSED,
                        SoraRpcErrorReason.DATA_CHANNEL_CLOSED.message,
                    )
                }
                if (!rpcEnabled) {
                    throw SoraRpcException(
                        SoraRpcErrorReason.NOT_AVAILABLE,
                        SoraRpcErrorReason.NOT_AVAILABLE.message,
                    )
                }
                rpcPendingResponses[id] = RpcPendingRequest(deferred = deferred)
            }
            return deferred
        }

        // RPC の送信失敗を, dispose と送信失敗で分類する.
        internal fun rpcSendFailureReason(
            succeeded: Boolean?,
            state: DataChannel.State?,
        ): SoraRpcErrorReason =
            if (succeeded == null || state != DataChannel.State.OPEN) {
                SoraRpcErrorReason.DATA_CHANNEL_CLOSED
            } else {
                SoraRpcErrorReason.SEND_FAILED
            }

        // メッセージング送信の結果を既存のエラー値へ変換する.
        internal fun dataChannelMessageError(
            succeeded: Boolean?,
            state: DataChannel.State?,
        ): SoraMessagingError =
            when {
                succeeded == true -> SoraMessagingError.OK
                succeeded == null || state != DataChannel.State.OPEN -> SoraMessagingError.INVALID_STATE
                else -> SoraMessagingError.SEND_FAILED
            }

        // state 確認後の RPC 送信をテストから同じ経路で検証できるように internal にしている.
        internal fun sendRpcRequestBuffer(
            id: Long?,
            dataChannel: DataChannel,
            buffer: ByteBuffer,
        ): CompletableDeferred<SoraRpcMessage>? {
            val deferred = id?.let { registerPendingRpc(it) }
            val succeeded = dataChannel.sendOrNull(DataChannel.Buffer(buffer, true))
            if (succeeded != true) {
                val reason = rpcSendFailureReason(succeeded, dataChannel.stateOrNull())
                val exception = SoraRpcException(reason, reason.message)
                id?.let {
                    synchronized(rpcPendingResponses) {
                        rpcPendingResponses.remove(it)
                    }
                    deferred?.completeExceptionally(exception)
                }
                throw exception
            }
            return deferred
        }

        // state 確認後のメッセージ送信をテストから同じ経路で検証できるように internal にしている.
        internal fun sendDataChannelMessageBuffer(
            label: String,
            dataChannel: DataChannel,
            currentPeer: PeerChannel,
            data: ByteBuffer,
        ): SoraMessagingError {
            val buffer = currentPeer.zipBufferIfNeeded(label, data)
            val succeeded = dataChannel.sendOrNull(DataChannel.Buffer(buffer, true))
            val state = dataChannel.stateOrNull()
            val result = dataChannelMessageError(succeeded, state)
            if (succeeded == null) {
                return result
            }
            SoraLogger.d(TAG, "state=$state  succeeded=$succeeded")
            return result
        }

        // RPC 応答の待機とタイムアウトをテストから同じ経路で検証できるように internal にしている.
        internal suspend fun awaitRpcResponse(
            id: Long,
            deferred: CompletableDeferred<SoraRpcMessage>,
            timeoutMillis: Long,
        ): SoraRpcMessage =
            try {
                withTimeout(timeoutMillis) { deferred.await() }
            } catch (e: TimeoutCancellationException) {
                handleRpcTimeout(id, deferred, e)
            } catch (e: CancellationException) {
                // 呼び出し元のキャンセル時は pending を解放してリークを防ぐ
                synchronized(rpcPendingResponses) {
                    rpcPendingResponses.remove(id)
                }
                // await 中の deferred をキャンセルして待機が残らないようにする
                deferred.cancel(e)
                throw e
            }

        // タイムアウト時の pending の所有者判定と結果の待機を行う.
        internal suspend fun handleRpcTimeout(
            id: Long,
            deferred: CompletableDeferred<SoraRpcMessage>,
            cause: Throwable? = null,
        ): SoraRpcMessage {
            // 応答の完了・切断による失敗・タイムアウトのどれを採用するかを
            // pending の削除で決める。削除できた場合はこのスレッドがタイムアウトを
            // 確定できる。他者が削除済みの場合は、その所有者がロック外で行う
            // Deferred の完了を待って、応答または切断理由の結果を受け取る。
            val removed =
                synchronized(rpcPendingResponses) {
                    rpcPendingResponses.remove(id)
                }
            if (removed != null) {
                val exception =
                    SoraRpcException(SoraRpcErrorReason.TIMEOUT, SoraRpcErrorReason.TIMEOUT.message, cause)
                deferred.completeExceptionally(exception)
                throw exception
            }
            return deferred.await()
        }

        private fun handleNotificationMessage(notification: NotificationMessage) {
            when (notification.eventType) {
                "connection.created", "connection.destroyed" -> {
                    val attendees =
                        ChannelAttendeesCount(
                            numberOfSendrecvConnections = notification.numberOfSendrecvConnections ?: 0,
                            numberOfSendonlyConnections = notification.numberOfSendonlyConnections ?: 0,
                            numberOfRecvonlyConnections = notification.numberOfRecvonlyConnections ?: 0,
                        )
                    listener?.onAttendeesCountUpdated(this@SoraMediaChannel, attendees)
                }
            }
            listener?.onNotificationMessage(this@SoraMediaChannel, notification)
        }

        /**
         * Sora への接続を切断します.
         *
         * アプリケーションとして切断後の処理が必要な場合は [Listener.onClose] で行います.
         */
        fun disconnect() {
            // SoraMediaChannel.disconnect() 起因で internalDisconnect() を呼んだ場合、
            // SoraCloseEvent は固定値として code: 1000, reason: "NO-ERROR" を設定する
            internalDisconnect(SoraDisconnectReason.NO_ERROR, SoraCloseEvent.createClientDisconnectEvent())
        }

        private fun internalDisconnect(
            disconnectReason: SoraDisconnectReason?,
            closeEvent: SoraCloseEvent? = null,
        ) {
            if (closing) {
                return
            }
            closing = true
            SoraLogger.d(TAG, "[channel:$role] internalDisconnect: $disconnectReason")
            // 切断により DataChannel が使用不可能になるため、待機中の RPC リクエストをすべてエラーにする
            failPendingRpc(SoraRpcErrorReason.DATA_CHANNEL_CLOSED)
            rpcEnabled = false

            stopTimer()
            delayedWebSocketDisconnectJob?.cancel()
            delayedWebSocketDisconnectJob = null
            disconnectReason?.let {
                sendDisconnectIfNeeded(it)
            }
            compositeDisposable.dispose()

            // 既に type: disconnect を送信しているので、 disconnectReason は null で良い
            signaling?.disconnect(null)
            signaling = null

            getStatsTimer?.cancel()
            getStatsTimer = null

            // 既に type: disconnect を送信しているので、 disconnectReason は null で良い
            clientOfferPeer?.disconnect(null)
            clientOfferPeer = null
            peer?.disconnect(null)
            peer = null
            localStream = null
            // 切断処理と並行する onDataChannelOpen が旧セッションの状態を登録し直さないよう、
            // closing を立てた後に同じロックでリセットする
            synchronized(dataChannelStateLock) {
                dataChannels.clear()
                resetDataChannelNotificationStateLocked()
            }

            try {
                listener?.onClose(this)
                if (closeEvent != null) {
                    listener?.onClose(this, closeEvent)
                } else {
                    listener?.onClose(this, SoraCloseEvent.createClientDisconnectEvent())
                }
            } finally {
                listener = null

                // onClose によってアプリケーションで定義された切断処理を実行した後に contactSignalingEndpoint と connectedSignalingEndpoint を null にする
                contactSignalingEndpoint = null
                connectedSignalingEndpoint = null
            }
        }

        private fun sendDisconnectOverWebSocket(disconnectReason: SoraDisconnectReason) {
            signaling?.sendDisconnect(disconnectReason)
        }

        private fun sendDisconnectOverDataChannel(disconnectReason: SoraDisconnectReason) {
            dataChannels["signaling"]?.let {
                peer?.sendDisconnect(it, disconnectReason)
            }
        }

        private fun sendDisconnectIfNeeded(disconnectReason: SoraDisconnectReason) {
            val state = peer?.connectionState()
            SoraLogger.d(
                TAG,
                "[channel:$role] sendDisconnectIfNeeded switched=$switchedToDataChannel, " +
                    "switchedIgnoreDisconnectWebSocket=$switchedIgnoreDisconnectWebSocket, " +
                    "reason=$disconnectReason, PeerConnectionState=$state",
            )

            if (state == PeerConnection.PeerConnectionState.FAILED) {
                // この関数に到達した時点で PeerConnectionState が FAILED なのでメッセージの送信は不要
                return
            }

            when (disconnectReason) {
                SoraDisconnectReason.NO_ERROR -> {
                    if (!offerDataChannelSignaling) {
                        // WebSocket のみ
                        sendDisconnectOverWebSocket(disconnectReason)
                    } else {
                        // WebSocket と DataChannel / DataChannel のみ
                        if (!switchedToDataChannel) {
                            // type: switched 未受信
                            sendDisconnectOverWebSocket(disconnectReason)
                        } else {
                            // type: switched 受信済
                            sendDisconnectOverDataChannel(disconnectReason)
                        }
                    }
                }

                SoraDisconnectReason.WEBSOCKET_ONCLOSE, SoraDisconnectReason.WEBSOCKET_ONERROR -> {
                    // DataChannel シグナリング利用かつ、WebSocket 切断を無視しない場合
                    if (switchedToDataChannel && !switchedIgnoreDisconnectWebSocket) {
                        sendDisconnectOverDataChannel(disconnectReason)
                    }
                }

                SoraDisconnectReason.SIGNALING_FAILURE, SoraDisconnectReason.PEER_CONNECTION_STATE_FAILED -> {
                    // メッセージの送信は不要
                }

                SoraDisconnectReason.DATACHANNEL_ONCLOSE -> {
                    // DataChannel のみのシグナリング利用時に Sora から type: close を受信した場合、メッセージの送信は不要
                }

                else -> {
                    // SoraDisconnectReason のすべての条件が網羅されていて欲しい
                    if (BuildConfig.DEBUG) {
                        throw Exception("when statement should be exhaustive.")
                    }
                    SoraLogger.i(TAG, "when statement should be exhaustive.")
                }
            }
        }

        /**
         * RPC を呼び出します.
         *
         * @param method 呼び出すメソッド
         * @param paramsJson パラメータの JSON 文字列。無効な JSON の場合は PARSE_ERROR
         * @param isNotificationRequest Notification として送信する場合は true
         * @param timeoutMillis タイムアウト時間
         * @return 呼び出し結果。 Notification の場合は null
         * @throws SoraRpcException RPC を利用できない場合や送信に失敗した場合
         */
        suspend fun rpc(
            method: String,
            paramsJson: String?,
            isNotificationRequest: Boolean = false,
            timeoutMillis: Long = DEFAULT_RPC_TIMEOUT_MILLIS,
        ): SoraRpcResult? {
            if (!rpcEnabled) {
                throw SoraRpcException(SoraRpcErrorReason.NOT_AVAILABLE, SoraRpcErrorReason.NOT_AVAILABLE.message)
            }
            val peerChannel =
                peer
                    ?: throw SoraRpcException(
                        SoraRpcErrorReason.PEER_UNAVAILABLE,
                        SoraRpcErrorReason.PEER_UNAVAILABLE.message,
                    )
            val dataChannel =
                dataChannels["rpc"]
                    ?: throw SoraRpcException(
                        SoraRpcErrorReason.DATA_CHANNEL_UNAVAILABLE,
                        SoraRpcErrorReason.DATA_CHANNEL_UNAVAILABLE.message,
                    )

            if (dataChannel.stateOrNull() != DataChannel.State.OPEN) {
                throw SoraRpcException(SoraRpcErrorReason.DATA_CHANNEL_CLOSED, SoraRpcErrorReason.DATA_CHANNEL_CLOSED.message)
            }

            // サーバに送信するリクエストオブジェクトと受信するレスポンスオブジェクトの対応付けを ID で管理しているため、
            // ID の一意性を保つために SoraMediaChannel 内で採番する。
            // そのため SDK 利用者側からは ID を指定させない。
            val id =
                if (isNotificationRequest) {
                    null
                } else {
                    rpcRequestIdCounter.incrementAndGet()
                }
            val paramsElement: JsonElement? =
                if (paramsJson == null) {
                    null
                } else {
                    try {
                        JsonParser.parseString(paramsJson)
                    } catch (e: Exception) {
                        throw SoraRpcException(SoraRpcErrorReason.PARSE_ERROR, SoraRpcErrorReason.PARSE_ERROR.message, e)
                    }
                }
            val requestJson =
                JsonObject().apply {
                    addProperty("jsonrpc", "2.0")
                    addProperty("method", method)
                    paramsElement?.let { add("params", it) }
                    id?.let { addProperty("id", it) }
                }
            val json = MessageConverter.gson.toJson(requestJson)
            val buffer = peerChannel.zipBufferIfNeeded("rpc", StandardCharsets.UTF_8.encode(json))

            val deferred = sendRpcRequestBuffer(id, dataChannel, buffer)

            if (id == null) {
                // この場合、リクエストは Notification なので null (返り値なし) を返す
                return null
            }

            val response = awaitRpcResponse(id, deferred!!, timeoutMillis)
            return processRpcResponse(response)
        }

        private fun processRpcResponse(response: SoraRpcMessage): SoraRpcResult =
            when (response) {
                is SoraRpcMessage.Response -> {
                    val result =
                        response.result?.let { element ->
                            if (element.isJsonNull) {
                                null
                            } else {
                                element.toString()
                            }
                        }
                    SoraRpcResult.Success(
                        id = response.id,
                        result = result,
                    )
                }
                is SoraRpcMessage.Error ->
                    SoraRpcResult.Error(
                        id = response.id,
                        error = response.error,
                    )
            }

        private data class RpcPendingRequest(
            val deferred: CompletableDeferred<SoraRpcMessage>,
        )

        /**
         * メッセージを送信します.
         *
         * @param label ラベル
         * @param data 送信する文字列
         * @return エラー
         */
        fun sendDataChannelMessage(
            label: String,
            data: String,
        ): SoraMessagingError = sendDataChannelMessage(label, ByteBuffer.wrap(data.toByteArray()))

        /**
         * メッセージを送信します.
         *
         * @param label ラベル
         * @param data 送信するデータ
         * @return エラー
         */
        fun sendDataChannelMessage(
            label: String,
            data: ByteBuffer,
        ): SoraMessagingError {
            // メッセージング用 DataChannel がすべて OPEN になるまでは送信できない。
            // switchedToDataChannel は DataChannel シグナリングへの切替完了を表すものであり、
            // メッセージング用 DataChannel の OPEN とは独立している。切替完了より先に
            // onDataChannel が通知されることがあるため、送信可否は onDataChannel の通知条件と
            // 同じ onDataChannelNotified で判定する。
            if (!onDataChannelNotified) {
                return SoraMessagingError.NOT_READY
            }

            if (!label.startsWith("#")) {
                SoraLogger.w(TAG, "label must start with \"#\"")
                return SoraMessagingError.INVALID_LABEL
            }

            val dataChannel = dataChannels[label]

            if (dataChannel == null) {
                SoraLogger.w(TAG, "data channel for label: $label not found")
                return SoraMessagingError.LABEL_NOT_FOUND
            }

            if (dataChannel.stateOrNull() != DataChannel.State.OPEN) {
                return SoraMessagingError.INVALID_STATE
            }

            val currentPeer = peer ?: return SoraMessagingError.PEER_CHANNEL_UNAVAILABLE
            return sendDataChannelMessageBuffer(label, dataChannel, currentPeer, data)
        }
    }
