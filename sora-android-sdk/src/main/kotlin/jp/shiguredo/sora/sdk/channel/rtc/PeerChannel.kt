package jp.shiguredo.sora.sdk.channel.rtc

import android.content.Context
import io.reactivex.Single
import io.reactivex.SingleOnSubscribe
import io.reactivex.schedulers.Schedulers
import jp.shiguredo.sora.sdk.channel.option.SoraMediaOption
import jp.shiguredo.sora.sdk.channel.signaling.message.Encoding
import jp.shiguredo.sora.sdk.channel.signaling.message.MessageConverter
import jp.shiguredo.sora.sdk.error.SoraDisconnectReason
import jp.shiguredo.sora.sdk.error.SoraErrorReason
import jp.shiguredo.sora.sdk.util.SoraLogger
import jp.shiguredo.sora.sdk.util.ZipHelper
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.IceCandidateErrorEvent
import org.webrtc.Logging
import org.webrtc.LoggingConfig
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionDependencies
import org.webrtc.PeerConnectionFactory
import org.webrtc.Priority
import org.webrtc.ProxyType
import org.webrtc.RTCStatsCollectorCallback
import org.webrtc.RTCStatsReport
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.DeflaterInputStream

interface PeerChannel {
    // SoraMediaChannel からアクセスするためのプロパティ
    val localVideoManager: RTCLocalVideoManager?

    fun handleInitialRemoteOffer(
        offer: String,
        mid: Map<String, String>?,
        encodings: List<Encoding>?,
    ): Single<SessionDescription>

    fun handleUpdatedRemoteOffer(offer: String): Single<SessionDescription>

    // 失敗しても問題のない処理が含まれる (client offer SDP は生成に失敗しても問題ない) ので、
    // その場合に Result 型でエラーを含めて返す
    fun requestClientOfferSdp(): Single<Result<SessionDescription>>

    fun disconnect(disconnectReason: SoraDisconnectReason?)

    fun connectionState(): PeerConnection.PeerConnectionState?

    fun getStats(statsCollectorCallback: RTCStatsCollectorCallback)

    fun getStats(handler: (RTCStatsReport?) -> Unit)

    fun sendReAnswer(
        dataChannel: DataChannel,
        description: String,
    )

    fun sendStats(
        dataChannel: DataChannel,
        report: RTCStatsReport,
    )

    fun sendDisconnect(
        dataChannel: DataChannel,
        disconnectReason: SoraDisconnectReason,
    )

    fun zipBufferIfNeeded(
        label: String,
        buffer: ByteBuffer,
    ): ByteBuffer

    fun unzipBufferIfNeeded(
        label: String,
        buffer: ByteBuffer,
    ): ByteBuffer

    suspend fun setAudioRecordingPaused(paused: Boolean): Boolean

    fun isAudioRecordingPaused(): Boolean

    interface Listener {
        fun onRemoveRemoteStream(label: String)

        fun onAddRemoteStream(ms: MediaStream)

        fun onAddLocalStream(ms: MediaStream)

        fun onLocalIceCandidateFound(candidate: IceCandidate)

        fun onConnect()

        fun onDisconnect(disconnectReason: SoraDisconnectReason?)

        fun onDataChannelOpen(
            label: String,
            dataChannel: DataChannel,
        )

        fun onDataChannelMessage(
            label: String,
            dataChannel: DataChannel,
            dataChannelBuffer: DataChannel.Buffer,
        )

        fun onDataChannelClosed(
            label: String,
            dataChannel: DataChannel,
        )

        fun onDataChannelSignalingMessageSent(
            label: String,
            rawMessage: String,
            signalingType: String,
        ) {}

        fun onSenderEncodings(encodings: List<RtpParameters.Encoding>)

        fun onError(reason: SoraErrorReason)

        fun onError(
            reason: SoraErrorReason,
            message: String,
        )

        fun onWarning(reason: SoraErrorReason)

        fun onWarning(
            reason: SoraErrorReason,
            message: String,
        )

        /**
         * リモートトラックが追加されたときに呼び出されるコールバック.
         *
         * PeerConnection.Observer.onAddTrack は PeerChannelImpl 内部に閉じており
         * SDK 利用者が直接アクセスできないため、このコールバックを通じて
         * トラックとストリーム ID を上位レイヤーに通知する.
         *
         * @param track 追加されたメディアトラック
         * @param streamId トラックが所属するストリーム ID
         */
        fun onAddRemoteTrack(
            track: MediaStreamTrack,
            streamId: String,
        ) {}

        /**
         * リモートトラックが削除されたときに呼び出されるコールバック.
         *
         * PeerConnection.Observer.onRemoveTrack と onRemoveStream は PeerChannelImpl 内部に閉じており
         * SDK 利用者が直接アクセスできないため、このコールバックを通じて
         * トラック ID とストリーム ID を上位レイヤーに通知する.
         *
         * onRemoveTrack ではトラック単位の削除を、onRemoveStream では削除された
         * ストリームに属する各トラックの削除を通知する.
         *
         * 削除時点で MediaStreamTrack が JNI 側で dispose 済みの可能性があるため、
         * トラックオブジェクトではなく ID とストリーム ID で通知する.
         *
         * @param trackId 削除されたメディアトラックの ID
         * @param streamId トラックが所属していたストリーム ID
         */
        fun onRemoveRemoteTrack(
            trackId: String,
            streamId: String,
        ) {}
    }
}

class PeerChannelImpl(
    private val appContext: Context,
    private val networkConfig: PeerNetworkConfig,
    private val mediaOption: SoraMediaOption,
    private val insecure: Boolean = false,
    private val caCertificate: X509Certificate? = null,
    private val simulcastEnabled: Boolean = false,
    dataChannelConfigs: List<Map<String, Any>>? = null,
    private var listener: PeerChannel.Listener?,
    private var useTracer: Boolean = false,
) : PeerChannel {
    companion object {
        private val TAG = PeerChannelImpl::class.simpleName

        private var isInitialized = false

        // libwebrtc のログ初期化を試行済みかどうかを管理する。
        // 初回の PeerConnectionFactory 初期化時に SoraLogger.libwebrtcLogEnabled が false で
        // 初期化に失敗した後に true へ変更して再試行する場合に、ログを初期化できるようにする。
        private val libwebrtcLoggingInitializationState = LibwebrtcLoggingInitializationState()

        // 2 回目以降の呼び出しで異なる useTracer 値が指定されたことを検知するために初回の値を保持する
        private var initialUseTracer: Boolean? = null

        // PeerConnectionFactory の初期化はプロセス全体で一度だけ行う必要がある。
        // 複数チャネルを同時に接続すると setupInternal がチャネルごとの executor スレッドで
        // 並行実行され、isInitialized のチェックとセットの間に競合が発生して
        // PeerConnectionFactory.initialize() が 2 回呼ばれるとネイティブクラッシュする。
        // companion object のメソッドに付けた @Synchronized は Companion インスタンスを
        // ロックするため、全チャネルで直列化される。
        @Synchronized
        fun initializeIfNeeded(
            context: Context,
            useTracer: Boolean,
        ) {
            if (!isInitialized) {
                initializeLibwebrtcLoggingIfNeeded()
                val options =
                    PeerConnectionFactory.InitializationOptions
                        .builder(context)
                        .setEnableInternalTracer(useTracer)
                        .setFieldTrials("")
                        .createInitializationOptions()
                PeerConnectionFactory.initialize(options)
                isInitialized = true
                initialUseTracer = useTracer
            } else if (useTracer != initialUseTracer) {
                SoraLogger.w(
                    TAG,
                    "PeerConnectionFactory.initialize() already called with useTracer=$initialUseTracer. useTracer=$useTracer is ignored.",
                )
            }
        }

        // initializeIfNeeded のロック内で呼ばれる前提.
        private fun initializeLibwebrtcLoggingIfNeeded() {
            val initialized =
                libwebrtcLoggingInitializationState.attemptIfNeeded(SoraLogger.libwebrtcLogEnabled) {
                    // libwebrtc のログ初期化は PeerConnectionFactory の初期化より前に行う必要がある。
                    // Logging.initialize はプロセスで 1 回だけ有効なので、他のコードが先に
                    // 初期化している場合は false が返る。
                    val logConfig =
                        LoggingConfig
                            .builder()
                            .setDebugSeverity(Logging.Severity.LS_INFO)
                            .build()
                    Logging.initialize(logConfig)
                }
            if (initialized == false) {
                SoraLogger.w(
                    TAG,
                    "libwebrtc logging is already initialized. SoraLogger.libwebrtcLogEnabled=true is ignored.",
                )
            }
        }

        /**
         * answer SDP の Opus fmtp 行へステレオ受信のためのパラメータを追記する.
         *
         * libwebrtc の WebRTC API では受信側の Opus fmtp に stereo を付与する手段が無いため、
         * answer SDP を直接書き換える.
         *
         * sprop-stereo は送信側がステレオ送信できることの宣言であり、
         * stereo は受信側がステレオ受信を希望することの宣言である.
         * 両方を付与することでステレオ受信のネゴシエーションが成立する.
         *
         * enabled が false の場合、または書き換え対象が無い場合は入力をそのまま返す.
         *
         * @param answer 書き換え対象の answer SDP
         * @param enabled true の場合のみ書き換えを行う
         * @return 書き換え後の answer SDP. 書き換えが無い場合は入力と同じインスタンスを返す.
         */
        internal fun appendStereoParamsToOpusFmtp(
            answer: SessionDescription,
            enabled: Boolean,
        ): SessionDescription {
            if (!enabled) {
                return answer
            }
            val rewritten = rewriteOpusFmtp(answer.description)
            if (rewritten == answer.description) {
                return answer
            }
            return SessionDescription(answer.type, rewritten)
        }

        // Opus の payload type に対応する a=fmtp 行に stereo=1;sprop-stereo=1 を追記する.
        //
        // 対象は audio の m= 行以下にある fmtp のみとし、 m= 行を跨いだ書き換えは行わない.
        // Opus 以外の codec の fmtp は変更しない.
        // 既に付与されているパラメータは重複して追記しない.
        private fun rewriteOpusFmtp(sdp: String): String {
            val lineBreak = if (sdp.contains("\r\n")) "\r\n" else "\n"
            val lines = sdp.split(lineBreak).toMutableList()

            // 1 パス目: audio セクション内の Opus の payload type を収集する
            val opusPayloadTypes = mutableSetOf<String>()
            var inAudioSection = false
            for (line in lines) {
                if (line.startsWith("m=")) {
                    inAudioSection = line.startsWith("m=audio ")
                } else if (inAudioSection && line.startsWith("a=rtpmap:")) {
                    val rest = line.removePrefix("a=rtpmap:")
                    val payloadType = rest.substringBefore(" ")
                    val codec = rest.substringAfter(" ", "").substringBefore("/")
                    if (codec.equals("opus", ignoreCase = true)) {
                        opusPayloadTypes.add(payloadType)
                    }
                }
            }
            if (opusPayloadTypes.isEmpty()) {
                return sdp
            }

            // 2 パス目: Opus の fmtp 行にステレオ受信パラメータを追記する
            inAudioSection = false
            for (index in lines.indices) {
                val line = lines[index]
                if (line.startsWith("m=")) {
                    inAudioSection = line.startsWith("m=audio ")
                } else if (inAudioSection && line.startsWith("a=fmtp:")) {
                    val rest = line.removePrefix("a=fmtp:")
                    val payloadType = rest.substringBefore(" ")
                    if (payloadType in opusPayloadTypes) {
                        lines[index] = appendStereoParamsToFmtpLine(line)
                    }
                }
            }
            return lines.joinToString(lineBreak)
        }

        // 単一の a=fmtp 行に不足しているステレオ受信パラメータのみを追記する.
        // 既に付与されているパラメータは重複して追記しない.
        // 値が 0 のパラメータ (stereo=0 など) も付与済みとして扱い、置換は行わない.
        // 追記のみが本処理の責務であり、既存値の書き換えは対象外とする.
        private fun appendStereoParamsToFmtpLine(fmtpLine: String): String {
            val rest = fmtpLine.removePrefix("a=fmtp:")
            val payloadType = rest.substringBefore(" ")
            val params = rest.substringAfter(" ", "").trimEnd(';', ' ', '\t')
            val paramNames =
                params
                    .split(";")
                    .map { it.trim().substringBefore("=").trim() }
                    .filter { it.isNotEmpty() }
            val missing = mutableListOf<String>()
            if (paramNames.none { it.equals("stereo", ignoreCase = true) }) {
                missing.add("stereo=1")
            }
            if (paramNames.none { it.equals("sprop-stereo", ignoreCase = true) }) {
                missing.add("sprop-stereo=1")
            }
            if (missing.isEmpty()) {
                return fmtpLine
            }
            return if (params.isEmpty()) {
                "a=fmtp:$payloadType ${missing.joinToString(";")}"
            } else {
                "a=fmtp:$payloadType $params;${missing.joinToString(";")}"
            }
        }

        /**
         * libwebrtc が匿名化したローカルアドレスがループバック由来かどうかを判定する。
         *
         * `onIceCandidateError` の `address` は libwebrtc の
         * `SocketAddress::HostAsSensitiveURIString()` が返す匿名化済みのローカルアドレスであり、
         * 実際の IP アドレスではない。IPv4 は先頭 3 オクテットを残して最終オクテットを `.x` に置換し
         * (ループバックは `127.0.0.x`)、IPv6 は先頭 48 bit を残して残りを `x` に置換する
         * (ループバックは `[0:0:0:x:x:x:x:x]`)。IPv6 はブラケットで囲まれる。
         * 匿名化された文字列は IP リテラルとして解析できないため、文字列で判定する。
         *
         * IPv6 は先頭 48 bit しか残らないため、先頭 48 bit が 0 のアドレス
         * (`::` や IPv4-mapped など) はループバックと同じ表現になり区別できない。
         * 本判定はログのノイズ除去のための近似であり、アドレスの同一性判定には使わないこと。
         * ローカルの ICE サーバーを指定する構成は対象外とする。
         */
        internal fun isLoopbackSensitiveAddress(address: String): Boolean {
            // IPv6 は HostAsSensitiveURIString() がブラケットで囲むため取り除く
            val host = address.removePrefix("[").removeSuffix("]")
            // 127.0.0.0/8 は匿名化後も先頭オクテットが残る
            if (host.startsWith("127.")) {
                return true
            }
            // ::1 の匿名化表現。先頭 48 bit が 0 のアドレスとは区別できない
            return host == "0:0:0:x:x:x:x:x"
        }

        /**
         * `onIceCandidateError` のイベントをログ出力するかどうかを判定する。
         *
         * プロキシ未使用時は、匿名化されたループバック表現のイベントを除外する。
         * プロキシ設定時は TURN/TCP のローカルソケットが localhost に束縛されることがある。
         * その場合の address は匿名化されたループバック表現（127.0.0.x / [0:0:0:x:x:x:x:x]）になる。
         * libwebrtc の TurnPort::OnSocketConnect はこのループバック束縛を許容する。
         * そのため、この失敗は診断に必要なので除外しない。
         */
        internal fun shouldLogIceCandidateError(
            proxyType: ProxyType,
            address: String,
        ): Boolean = proxyType != ProxyType.NONE || !isLoopbackSensitiveAddress(address)

        /**
         * `onIceCandidateError` のログ 1 行分を組み立てる。
         *
         * `IceCandidateErrorEvent` は `toString()` をオーバーライドしていないため、
         * フィールドを個別に文字列化する。`errorText` は空白やカンマを含み得るため末尾に置く。
         * `errorText` はサーバー由来の自由文字列であり、改行を含むと 1 行のログが崩れるため
         * 空白に置換する。
         */
        internal fun formatIceCandidateError(event: IceCandidateErrorEvent): String {
            val errorText =
                event.errorText
                    .replace("\r\n", " ")
                    .replace('\r', ' ')
                    .replace('\n', ' ')
            return "[rtc] @onIceCandidateError address=${event.address}, port=${event.port}," +
                " url=${event.url}, errorCode=${event.errorCode}, errorText=$errorText"
        }
    }

    private val componentFactory =
        RTCComponentFactory(
            mediaOption = mediaOption,
            simulcastEnabled = simulcastEnabled,
            insecure = insecure,
            caCertificate = caCertificate,
            listener = listener,
        )

    private var conn: PeerConnection? = null

    private var factory: PeerConnectionFactory? = null

    private val executor = Executors.newSingleThreadExecutor()
    private val executorDispatcher = executor.asCoroutineDispatcher()
    private val disconnectRequested = AtomicBoolean(false)

    private val sdpConstraints = componentFactory.createSDPConstraints()
    private val localAudioManager = componentFactory.createAudioManager()
    override val localVideoManager = componentFactory.createVideoManager(appContext)

    private var videoSender: RtpSender? = null
    private var audioSender: RtpSender? = null
    private var audioMid: String? = null

    @Volatile
    private var audioRecordingPaused: Boolean = false
    private val localStreamId: String = UUID.randomUUID().toString()

    // トラック ID → ストリーム ID のマッピング
    private val trackToStreamId = ConcurrentHashMap<String, String>()

    // onDataChannel() で受け取った DataChannel を保持する。
    // DataChannel は PeerConnection.dispose() では解放されず、registerObserver() した
    // Observer も解放されないため、closeInternal() で明示的に解放する。
    private val receivedDataChannels = mutableListOf<DataChannel>()

    // onDataChannel() と closeInternal() の間で closing の確認、受信登録、
    // 回収対象の取り出しを直列化する。実際の解放は closeInternal() のロック外で行う。
    private val dataChannelLock = Any()

    // offer.data_channels の {label:..., compress:...} から compress が true の label リストを作る
    private var compressLabels: List<String> = emptyList()

    // PeerChannel は再利用されないため、
    // connected が一度 true になった後、再度 false になることはない
    private var connected = false

    @Volatile
    private var closing = false

    // offer 時に受け取った encodings を保持しておく
    // sender に encodings をセット後、
    // setRemoteDescription() を実行すると encodings が変更前に戻ってしまう
    // そのため re-offer, update 時に再度 encodings をセットする
    private var offerEncodings: List<Encoding>? = null

    /**
     * resumeAudioRecording() 実行時に、PeerConnection の
     * setAudioRecording(true) を実行する必要があるかどうかを示す変数。
     * この変数は Sora 接続時に音声のハードミュートが有効な場合に利用する。
     */
    private var needsPeerConnectionAudioRecordingStart: Boolean = mediaOption.audioOption.initialAudioHardMute

    init {
        val compressedDataChannels =
            (dataChannelConfigs ?: emptyList())
                .filter { (it["compress"] ?: false) == true }
        compressLabels = compressedDataChannels.map { it["label"] as String }
        SoraLogger.d(TAG, "[rtc] compressedLabels=$compressLabels, dataChannelConfigs=$dataChannelConfigs")
    }

    private val connectionObserver =
        object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {
                SoraLogger.d(TAG, "[rtc] @onSignalingChange: $state")
            }

            override fun onIceCandidate(candidate: IceCandidate?) {
                SoraLogger.d(TAG, "[rtc] @onIceCandidate")
                // In this project, server-side always plays a role of WebRTC-initiator,
                // and signaling-channel is must be live while this session.
                // So, we don't need to consider buffering candidates or something like that,
                // pass the candidate to signaling-channel directly.
                candidate?.let { listener?.onLocalIceCandidateFound(candidate) }
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {
                SoraLogger.d(TAG, "[rtc] @onIceCandidatesRemoved")
            }

            // ICE candidate の収集失敗を通知するコールバック。
            // 個々の ICE サーバー試行の失敗は正常な接続でも発生するため、診断用の debug ログとして出力する。
            // address は libwebrtc が匿名化した、ICE サーバーとの通信に使ったローカルアドレスであり、
            // ループバックを経由する試行は通常の構成では接続に寄与しないため、
            // プロキシ未使用時に限り除外する。ローカルの ICE サーバーを指定する構成は対象外とする。
            override fun onIceCandidateError(event: IceCandidateErrorEvent) {
                // プロキシ設定時は TURN/TCP のローカルソケットが localhost に束縛されることがある。
                // ループバックの失敗も診断に必要となる。
                if (!shouldLogIceCandidateError(mediaOption.proxy.type, event.address)) {
                    return
                }
                SoraLogger.d(TAG, formatIceCandidateError(event))
            }

            override fun onAddStream(ms: MediaStream?) {
                SoraLogger.d(TAG, "[rtc] @onAddStream msid=${ms?.id}")
                ms?.let { listener?.onAddRemoteStream(ms) }
            }

            override fun onAddTrack(
                receiver: RtpReceiver?,
                ms: Array<out MediaStream>?,
            ) {
                if (closing) {
                    SoraLogger.d(TAG, "[rtc] @onAddTrack ignored because closing=true")
                    return
                }
                SoraLogger.d(TAG, "[rtc] @onAddTrack")

                val track =
                    receiver?.track() ?: run {
                        SoraLogger.d(TAG, "[rtc] @onAddTrack: track is null")
                        return
                    }

                // onAddTrack は Plan B と Unified Plan の両方で呼ばれる後方互換用の API であり、
                // Unified Plan では onTrack が推奨される。
                // ただし onTrack の RtpTransceiver からはストリーム ID を取得できず、
                // RtpReceiver.getStreams() も libwebrtc 151 以降は利用できないため、
                // onAddTrack の MediaStream 引数からストリーム ID を取得する。
                // Sora の SDP では 1 つの受信トラックが属する MediaStream は 1 つ (配信者の connection ID) のため、
                // 先頭要素の streamId を採用する。
                val streamId =
                    ms?.firstOrNull()?.id ?: run {
                        SoraLogger.d(TAG, "[rtc] @onAddTrack: stream id not found for trackId=${track.id()}")
                        return
                    }

                // ストリーム削除時に onRemoveRemoteTrack を発火するためにマッピングを保持する。
                trackToStreamId[track.id()] = streamId

                // 既存の onAddRemoteStream は MediaStream 単位の通知であり、
                // MediaStreamTrack を起点に所属する stream_id を直接参照する経路にはならない。
                // そのため、track と streamId を対で通知する onAddRemoteTrack を追加している。
                listener?.onAddRemoteTrack(track, streamId)
            }

            override fun onRemoveTrack(receiver: RtpReceiver?) {
                if (closing) {
                    SoraLogger.d(TAG, "[rtc] @onRemoveTrack ignored because closing=true")
                    return
                }
                SoraLogger.d(TAG, "[rtc] @onRemoveTrack")

                val trackId =
                    receiver?.track()?.id() ?: run {
                        SoraLogger.d(TAG, "[rtc] @onRemoveTrack: trackId is null")
                        return
                    }
                val streamId = trackToStreamId.remove(trackId)
                if (streamId != null) {
                    // onRemoveRemoteTrack は onAddRemoteTrack と対称性を保つため、
                    // track 単位の削除を trackId と streamId で通知する。
                    // onRemoveTrack 発火時点で track が JNI 側で dispose 済みの可能性があるため、
                    // String で通知している。
                    listener?.onRemoveRemoteTrack(trackId, streamId)
                } else {
                    SoraLogger.d(
                        TAG,
                        "[rtc] @onRemoveTrack: mapping not found for trackId=$trackId",
                    )
                }
            }

            override fun onTrack(transceiver: RtpTransceiver) {
                // onTrack は通知処理を持たないため、closing 中はログを出さずに return する。
                if (closing) {
                    return
                }
                SoraLogger.d(TAG, "[rtc] @onTrack direction=${transceiver.direction}")
                SoraLogger.d(TAG, "[rtc] @onTrack currentDirection=${transceiver.currentDirection}")
                SoraLogger.d(TAG, "[rtc] @onTrack sender.track=${transceiver.sender.track()}")
                SoraLogger.d(TAG, "[rtc] @onTrack receiver.track=${transceiver.receiver.track()}")
            }

            override fun onDataChannel(dataChannel: DataChannel) {
                handleIncomingDataChannel(dataChannel)
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                SoraLogger.d(TAG, "[rtc] @onIceConnectionChange:$state")
            }

            override fun onIceConnectionReceivingChange(received: Boolean) {
                SoraLogger.d(TAG, "[rtc] @onIceConnectionReceivingChange:$received")
            }

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                SoraLogger.d(TAG, "[rtc] @onIceGatheringChange:$state")
            }

            override fun onStandardizedIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                super.onStandardizedIceConnectionChange(newState)
                SoraLogger.d(TAG, "[rtc] @onStandardizedIceConnectionChange:$newState")
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                super.onConnectionChange(newState)
                SoraLogger.d(TAG, "[rtc] @onConnectionChange:$newState")
                newState?.let {
                    when (it) {
                        PeerConnection.PeerConnectionState.CONNECTED -> {
                            // PeerConnectionState が複数回 CONNECTED に遷移する可能性があるが、
                            // 初回の CONNECTED のみで onConnect を実行したい
                            if (closing) return
                            if (connected) return

                            connected = true
                            listener?.onConnect()
                        }
                        PeerConnection.PeerConnectionState.FAILED -> {
                            listener?.onError(SoraErrorReason.PEER_CONNECTION_FAILED)
                            disconnect(SoraDisconnectReason.PEER_CONNECTION_STATE_FAILED)
                        }
                        PeerConnection.PeerConnectionState.DISCONNECTED -> {
                            if (closing) return

                            // disconnected はなにもしない、ネットワークが不安定な場合は
                            // failed に遷移して上の節で捕まえられるため、listener 通知のみ行う。
                            listener?.onWarning(SoraErrorReason.PEER_CONNECTION_DISCONNECTED)
                        }
                        PeerConnection.PeerConnectionState.CLOSED -> {
                            if (!closing) {
                                listener?.onError(SoraErrorReason.PEER_CONNECTION_CLOSED)
                            }
                            disconnect(null)
                        }
                        else -> {}
                    }
                }
            }

            override fun onRemoveStream(ms: MediaStream?) {
                if (closing) {
                    SoraLogger.d(TAG, "[rtc] @onRemoveStream ignored because closing=true")
                    return
                }
                SoraLogger.d(TAG, "[rtc] @onRemoveStream")
                // JNI 側の MediaStream は既に無効化されている可能性があるため、
                // ms.audioTracks / ms.videoTracks による列挙は使用せず、
                // trackToStreamId を走査して該当ストリームのエントリを削除する。
                ms?.let { stream ->
                    val trackIdsToRemove = mutableSetOf<String>()
                    for (entry in trackToStreamId.entries) {
                        if (entry.value == stream.id) {
                            trackIdsToRemove.add(entry.key)
                        }
                    }
                    for (trackId in trackIdsToRemove) {
                        val streamId = trackToStreamId.remove(trackId)
                        if (streamId != null) {
                            listener?.onRemoveRemoteTrack(trackId, streamId)
                        }
                    }
                }
                // When this thread's loop finished, this media-stream object is dead on JNI(C++) side.
                // but in most case, this callback is handled in UI-thread's next loop.
                // So, we need to pick up the label-string beforehand.
                ms?.let { listener?.onRemoveRemoteStream(it.id) }
            }

            override fun onRenegotiationNeeded() {
                SoraLogger.d(TAG, "[rtc] @onRenegotiationNeeded")
            }
        }

    // PeerConnection.Observer.onDataChannel から受け取った DataChannel を登録する。
    // production では signaling thread 上で呼ばれる。登録と回収の各分岐を
    // テストから直接検証できるように internal にしている。
    internal fun handleIncomingDataChannel(dataChannel: DataChannel) {
        val dataChannelLabel = dataChannel.label()
        val dataChannelId = dataChannel.id()
        SoraLogger.d(
            TAG,
            "[rtc] @onDataChannel label=$dataChannelLabel, id=$dataChannelId" +
                " state=${dataChannel.stateOrNull()}, bufferedAmount=${dataChannel.bufferedAmountOrNull()}",
        )

        val observer =
            object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) {
                    val state = dataChannel.stateOrNull() ?: return
                    SoraLogger.d(
                        TAG,
                        "[rtc] @dataChannel.onBufferedAmountChange" +
                            " label=$dataChannelLabel, id=$dataChannelId, state=$state" +
                            " bufferedAmount=${dataChannel.bufferedAmountOrNull()}," +
                            " previousAmount=$previousAmount)",
                    )
                }

                override fun onStateChange() {
                    val state = dataChannel.stateOrNull()
                    SoraLogger.d(
                        TAG,
                        "[rtc] @dataChannel.onStateChange" +
                            " label=$dataChannelLabel, id=$dataChannelId, state=$state",
                    )
                    when (state) {
                        // DataChannel がクライアント側で OPEN になったタイミングで通知する。
                        // これにより onDataChannelOpen は「DataChannel オブジェクトが作成された時」ではなく
                        // 「クライアント側で DataChannel が実際に利用可能になった時」の通知となる。
                        DataChannel.State.OPEN -> {
                            listener?.onDataChannelOpen(dataChannelLabel, dataChannel)
                        }
                        DataChannel.State.CLOSED -> {
                            listener?.onDataChannelClosed(dataChannelLabel, dataChannel)
                        }
                        else -> Unit
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    val state = dataChannel.stateOrNull()
                    SoraLogger.d(
                        TAG,
                        "[rtc] @dataChannel.onMessage" +
                            " label=$dataChannelLabel, state=$state, binary=${buffer.binary}",
                    )
                    if (state == null) {
                        return
                    }
                    listener?.onDataChannelMessage(dataChannelLabel, dataChannel, buffer)
                }
            }

        // onDataChannel() と closeInternal() が並行して呼ばれる場合に備えて、
        // Observer の登録と receivedDataChannels への追加を同じロックで直列化する。
        // closeInternal() が先に closing を立てていた場合は null を返し、
        // この関数内で DataChannel を解放する。
        val isOpen =
            synchronized(dataChannelLock) {
                if (closing) {
                    null
                } else {
                    dataChannel.registerObserver(observer)
                    receivedDataChannels += dataChannel
                    dataChannel.state() == DataChannel.State.OPEN
                }
            }

        if (isOpen == null) {
            // closing 後に受け取った DataChannel も PeerConnection.dispose() だけでは
            // 解放されないため、ここで明示的に解放する。
            dataChannel.dispose()
            return
        }

        // NOTE: libwebrtc の DataChannel.RegisterObserver は登録時に現在の state を
        //       onStateChange で通知しない。登録時点で既に OPEN の場合は、上の isOpen の
        //       確認結果から onDataChannelOpen を通知する。登録後の OPEN への遷移は
        //       onStateChange で通知される。
        if (isOpen) {
            listener?.onDataChannelOpen(dataChannelLabel, dataChannel)
        }
    }

    private fun setup(): Single<Boolean> =
        Single
            .create(
                SingleOnSubscribe<Boolean> {
                    try {
                        setupInternal()
                        it.onSuccess(true)
                    } catch (e: Exception) {
                        SoraLogger.w(TAG, e.toString())
                        it.onError(e)
                    }
                },
            ).subscribeOn(Schedulers.from(executor))

    override fun handleUpdatedRemoteOffer(offer: String): Single<SessionDescription> {
        val offerSDP =
            SessionDescription(SessionDescription.Type.OFFER, offer)

        return setRemoteDescription(offerSDP)
            .flatMap {
                // active: false が無効化されてしまう問題に対応
                if (simulcastEnabled && mediaOption.videoUpstreamEnabled) {
                    videoSender?.let { updateSenderOfferEncodings(it) }
                } else {
                    // setRemoteDescription により RtpSender の
                    // parameters.degradationPreference がリセットされる可能性があるため再設定する
                    videoSender?.let { configureSenderDegradationPreference(it) }
                }
                return@flatMap createAnswer()
            }.flatMap { answer ->
                return@flatMap setLocalDescription(applyStereoRewriteIfNeeded(answer))
            }
    }

    private fun setTrack(
        mid: String,
        track: MediaStreamTrack,
    ): RtpSender {
        val transceiver = this.conn?.transceivers?.find { it.mid == mid }
        val sender = transceiver!!.sender
        transceiver!!.direction = RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
        sender!!.streams = listOf(localStreamId)
        sender!!.setTrack(track, false)

        // degradationPreference を設定（video の場合のみ）
        if (track.kind() == "video") {
            configureSenderDegradationPreference(sender)
        }

        SoraLogger.d(TAG, "set ${track.kind()} sender: mid=$mid, transceiver=$transceiver")
        return sender
    }

    override fun handleInitialRemoteOffer(
        offer: String,
        mid: Map<String, String>?,
        encodings: List<Encoding>?,
    ): Single<SessionDescription> {
        val offerSDP = SessionDescription(SessionDescription.Type.OFFER, offer)
        offerEncodings = encodings

        return setup()
            .flatMap {
                SoraLogger.d(TAG, "setRemoteDescription")
                return@flatMap setRemoteDescription(offerSDP)
            }.flatMap {
                // libwebrtc のバグにより simulcast の場合 setRD -> addTrack の順序を取る必要がある。
                // simulcast can not reuse transceiver when setRemoteDescription is called after addTrack
                // https://bugs.chromium.org/p/chromium/issues/detail?id=944821

                // 問題が発生したら reactivex の onError で捕まえられるので、 force unwrap している
                // setTrack 内も同様
                mid?.get("audio")?.let { mid ->
                    localAudioManager.track?.let { track ->
                        audioMid = mid
                        audioSender = setTrack(mid, track)
                    }
                } ?: SoraLogger.d(TAG, "mid for audio not found")

                mid?.get("video")?.let { mid ->
                    localVideoManager?.track?.let { track ->
                        videoSender = setTrack(mid, track)
                    }
                } ?: SoraLogger.d(TAG, "mid for video not found")

                if (simulcastEnabled && mediaOption.videoUpstreamEnabled) {
                    videoSender?.let { updateSenderOfferEncodings(it) }
                }

                SoraLogger.d(TAG, "createAnswer")
                return@flatMap createAnswer()
            }.flatMap { answer ->
                SoraLogger.d(TAG, "setLocalDescription")
                return@flatMap setLocalDescription(applyStereoRewriteIfNeeded(answer))
            }
    }

    /**
     * Sora シグナリングの encodings に含まれる networkPriority 文字列を
     * libwebrtc の Priority 定数に変換する。
     *
     * 変換できなかった場合（未知の値、空文字列など）は null を返す。
     * 呼び出し元では null の場合に代入をスキップし、既存の networkPriority を上書きしない。
     *
     * Priority 型は @interface アノテーションだが、VERY_LOW / LOW / MEDIUM / HIGH は
     * int 定数として定義されており、RtpParameters.Encoding.networkPriority (int) にそのまま代入できる。
     *
     * 参考: W3C WebRTC Priority Control API
     * https://www.w3.org/TR/webrtc-priority/#dom-rtcrtpencodingparameters-networkpriority
     */
    private fun mapNetworkPriority(value: String): Int? =
        when (value) {
            "very-low" -> Priority.VERY_LOW
            "low" -> Priority.LOW
            "medium" -> Priority.MEDIUM
            "high" -> Priority.HIGH
            else -> {
                SoraLogger.w(TAG, "unknown networkPriority value: $value, skipping update")
                null
            }
        }

    private fun updateSenderOfferEncodings(sender: RtpSender) {
        if (offerEncodings == null) {
            return
        }

        SoraLogger.d(TAG, "updateSenderOfferEncodings")
        // RtpSender#getParameters はフィールド参照ではなく native から Java インスタンスに
        // 変換するのでここで参照を保持しておく。
        val parameters = sender.parameters
        parameters.encodings.zip(offerEncodings!!).forEach { (senderEncoding, offerEncoding) ->
            offerEncoding.active?.also { senderEncoding.active = it }
            offerEncoding.maxBitrate?.also { senderEncoding.maxBitrateBps = it }
            offerEncoding.maxFramerate?.also { senderEncoding.maxFramerate = it.toInt() }
            offerEncoding.scaleResolutionDownBy?.also { senderEncoding.scaleResolutionDownBy = it }
            offerEncoding.scaleResolutionDownTo?.also { senderEncoding.scaleResolutionDownTo = it }
            offerEncoding.scalabilityMode?.also { senderEncoding.scalabilityMode = it }
            offerEncoding.networkPriority?.let { value ->
                mapNetworkPriority(value)?.let { priority ->
                    senderEncoding.networkPriority = priority
                }
            }
        }

        // degradationPreference を再設定（setRemoteDescription でリセットされる可能性があるため）
        mediaOption.degradationPreference?.let { pref ->
            parameters.degradationPreference = pref.nativeValue
            SoraLogger.i(TAG, "re-set DegradationPreference in updateSenderOfferEncodings: ${pref.name}")
        }

        // アプリケーションに一旦渡す, encodings は final なので参照渡しで変更してもらう
        listener?.onSenderEncodings(parameters.encodings)
        parameters.encodings.forEach {
            with(it) {
                val scaleResolutionDownTo = scaleResolutionDownTo
                val scaleResolutionDownToMessage =
                    if (scaleResolutionDownTo != null) {
                        "(maxWidth: ${scaleResolutionDownTo.maxWidth}, maxHeight: ${scaleResolutionDownTo.maxHeight})"
                    } else {
                        "null"
                    }
                val networkPriorityLabel =
                    when (networkPriority) {
                        Priority.VERY_LOW -> "very-low"
                        Priority.LOW -> "low"
                        Priority.MEDIUM -> "medium"
                        Priority.HIGH -> "high"
                        else -> "unknown"
                    }
                SoraLogger.d(
                    TAG,
                    "update sender encoding: " +
                        "id=${sender.id()}, " +
                        "rid=$rid, " +
                        "active=$active, " +
                        "scaleResolutionDownBy=$scaleResolutionDownBy, " +
                        "scaleResolutionDownTo=$scaleResolutionDownToMessage, " +
                        "scalabilityMode=$scalabilityMode, " +
                        "maxFramerate=$maxFramerate, " +
                        "maxBitrateBps=$maxBitrateBps, " +
                        "networkPriority=$networkPriority ($networkPriorityLabel), " +
                        "ssrc=$ssrc",
                )
            }
        }

        // Java オブジェクト参照先を変更し終えたので RtpSender#setParameters() から JNI 経由で C++ 層に渡す
        sender.parameters = parameters
    }

    private fun configureSenderDegradationPreference(sender: RtpSender) {
        mediaOption.degradationPreference?.let { pref ->
            try {
                val parameters = sender.parameters
                parameters.degradationPreference = pref.nativeValue
                sender.parameters = parameters
                SoraLogger.d(TAG, "set DegradationPreference: ${pref.name}")
            } catch (e: Exception) {
                // 例外が発生しても接続は継続
                SoraLogger.w(TAG, "Failed to set DegradationPreference: ${e.message}")
            }
        }
    }

    override fun requestClientOfferSdp(): Single<Result<SessionDescription>> {
        // NOTE: setup() は 2 箇所 (requestClientOfferSdp(), handleInitialRemoteOffer()) から呼ばれるため、
        // onAddLocalStream() が二重に呼ばれる可能性があるように見えるが、実際には
        // SoraMediaChannel では requestClientOfferSdp を呼ぶ場合に listener を持たない PeerChannelImpl を
        // 使っているため、 このメソッド呼び出し経由で setupInternal() が呼ばれても listener.onAddLocalStream() は呼ばれない。
        return setup().flatMap {
            SoraLogger.d(TAG, "requestClientOfferSdp")
            return@flatMap createClientOfferSdp()
        }
    }

    private fun createClientOfferSdp(): Single<Result<SessionDescription>> =
        Single
            .create(
                SingleOnSubscribe<Result<SessionDescription>> {
                    val directionRecvOnly =
                        RtpTransceiver.RtpTransceiverInit(
                            RtpTransceiver.RtpTransceiverDirection.RECV_ONLY,
                        )

                    conn?.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, directionRecvOnly)
                    conn?.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, directionRecvOnly)

                    conn?.createOffer(
                        object : SdpObserver {
                            override fun onCreateSuccess(sdp: SessionDescription?) {
                                SoraLogger.d(TAG, "createOffer:onCreateSuccess: ${sdp?.type}")
                                it.onSuccess(Result.success(sdp!!))
                            }

                            override fun onCreateFailure(error: String) {
                                SoraLogger.d(TAG, "createOffer:onCreateFailure: $error")
                                // Offer SDP は生成に失敗しても問題ないので、エラーメッセージを onSuccess で渡す
                                it.onSuccess(Result.failure(Error(error)))
                            }

                            override fun onSetSuccess() {
                                it.onError(Error("must not come here"))
                            }

                            override fun onSetFailure(s: String?) {
                                it.onError(Error("must not come here"))
                            }
                        },
                        sdpConstraints,
                    )
                },
            ).subscribeOn(Schedulers.from(executor))

    private fun setupInternal() {
        SoraLogger.d(TAG, "setupInternal")

        initializeIfNeeded(appContext, useTracer)
        factory = componentFactory.createPeerConnectionFactory(appContext)

        SoraLogger.d(TAG, "createPeerConnection")
        val dependenciesBuilder = PeerConnectionDependencies.builder(connectionObserver)
        dependenciesBuilder.setSSLCertificateVerifier(componentFactory.createSSLCertificateVerifier())

        if (mediaOption.proxy.type != ProxyType.NONE) {
            dependenciesBuilder.setProxy(
                mediaOption.proxy.type,
                mediaOption.proxy.agent,
                mediaOption.proxy.hostname,
                mediaOption.proxy.port,
                mediaOption.proxy.username,
                mediaOption.proxy.password,
            )
        }
        val dependencies = dependenciesBuilder.createPeerConnectionDependencies()
        conn =
            factory!!.createPeerConnection(
                networkConfig.createConfiguration(),
                dependencies,
            )

        val localStream = factory!!.createLocalMediaStream(localStreamId)

        SoraLogger.d(TAG, "local managers' initTrack: audio")
        localAudioManager.initTrack(factory!!, mediaOption.audioOption)
        localAudioManager.track?.let {
            localStream.addTrack(it)
        }
        if (mediaOption.audioOption.initialAudioHardMute && mediaOption.audioOption.audioDeviceModule == null) {
            // Sora 接続時に音声のハードミュートを有効化するフラグが立っている場合、ミュート状態にする
            audioRecordingPaused = true
            // 録音を開始しないために setAudioRecording(false) を呼ぶ
            conn?.setAudioRecording(false)
        }

        SoraLogger.d(TAG, "local managers' initTrack: video => ${mediaOption.videoUpstreamContext}")
        localVideoManager?.initTrack(factory!!, mediaOption.videoUpstreamContext, appContext)
        localVideoManager?.track?.let {
            localStream.addTrack(it)
        }
        // CameraVideoCapturer を SDK 内で生成している場合はここでキャプチャを開始する
        localVideoManager?.startOwnedCapture()

        SoraLogger.d(TAG, "localStream.audioTracks.size = ${localStream.audioTracks.size}")
        SoraLogger.d(TAG, "localStream.videoTracks.size = ${localStream.videoTracks.size}")

        listener?.onAddLocalStream(localStream!!)
    }

    override fun disconnect(disconnectReason: SoraDisconnectReason?) {
        // disconnect() の受付と executor への投入を 1 回に限定する。
        // closeInternal() 側の closing ガードだけでは、受付確認後に別の呼び出しが
        // executor を終了させて RejectedExecutionException になる競合を防げない。
        if (!disconnectRequested.compareAndSet(false, true)) {
            return
        }
        try {
            executor.execute {
                closeInternal(disconnectReason)
            }
        } catch (e: RejectedExecutionException) {
            SoraLogger.d(TAG, "disconnect ignored because executor is already shut down")
        }
    }

    override fun sendReAnswer(
        dataChannel: DataChannel,
        description: String,
    ) {
        val label = dataChannel.labelOrNull()
        if (label == null) {
            SoraLogger.w(TAG, "peer: sendReAnswer skipped because DataChannel is disposed")
            return
        }
        sendReAnswerWithLabel(dataChannel, label, description)
    }

    // labelOrNull() の確認後に DataChannel が dispose される競合をテストから再現できるよう、
    // ラベル取得後の送信処理を internal にしている.
    internal fun sendReAnswerWithLabel(
        dataChannel: DataChannel,
        label: String,
        description: String,
    ) {
        val reAnswerMessage = MessageConverter.buildReAnswerMessage(description)
        val sent = dataChannel.sendOrNull(stringToDataChannelBuffer(label, reAnswerMessage))
        if (sent == true) {
            listener?.onDataChannelSignalingMessageSent(
                label,
                reAnswerMessage,
                "re-answer",
            )
        } else {
            SoraLogger.w(TAG, "peer: sendReAnswer failed, label=$label, message_size=${reAnswerMessage.length}")
        }
    }

    override fun sendStats(
        dataChannel: DataChannel,
        report: RTCStatsReport,
    ) {
        val label = dataChannel.labelOrNull()
        if (label == null) {
            SoraLogger.w(TAG, "peer: sendStats skipped because DataChannel is disposed")
            return
        }
        sendStatsWithLabel(dataChannel, label, report)
    }

    // labelOrNull() の確認後に DataChannel が dispose される競合をテストから再現できるよう、
    // ラベル取得後の送信処理を internal にしている.
    internal fun sendStatsWithLabel(
        dataChannel: DataChannel,
        label: String,
        report: RTCStatsReport,
    ) {
        val statsMessage = MessageConverter.buildStatsMessage(report)
        SoraLogger.d(TAG, "peer: sendStats, label=$label, message_size=${statsMessage.length}")
        if (dataChannel.sendOrNull(stringToDataChannelBuffer(label, statsMessage)) != true) {
            SoraLogger.w(TAG, "peer: sendStats failed, label=$label, message_size=${statsMessage.length}")
        }
    }

    override fun sendDisconnect(
        dataChannel: DataChannel,
        disconnectReason: SoraDisconnectReason,
    ) {
        val label = dataChannel.labelOrNull()
        if (label == null) {
            SoraLogger.w(TAG, "peer: sendDisconnect skipped because DataChannel is disposed")
            return
        }
        sendDisconnectWithLabel(dataChannel, label, disconnectReason)
    }

    // labelOrNull() の確認後に DataChannel が dispose される競合をテストから再現できるよう、
    // ラベル取得後の送信処理を internal にしている.
    internal fun sendDisconnectWithLabel(
        dataChannel: DataChannel,
        label: String,
        disconnectReason: SoraDisconnectReason,
    ) {
        SoraLogger.d(TAG, "peer: sendDisconnectMessage, label=$label")
        val disconnectMessage = MessageConverter.buildDisconnectMessage(disconnectReason)
        SoraLogger.d(TAG, "peer: disconnectMessage=$disconnectMessage")
        val sent = dataChannel.sendOrNull(stringToDataChannelBuffer(label, disconnectMessage))
        if (sent == true) {
            listener?.onDataChannelSignalingMessageSent(
                label,
                disconnectMessage,
                "disconnect",
            )
        } else {
            SoraLogger.w(TAG, "peer: sendDisconnect failed, label=$label, message_size=${disconnectMessage.length}")
        }
    }

    override fun zipBufferIfNeeded(
        label: String,
        buffer: ByteBuffer,
    ): ByteBuffer {
        val compress = compressLabels.contains(label)
        SoraLogger.d(TAG, "peer: zipBufferIfNeeded, label=$label, compress=$compress")
        return when (compress) {
            true -> ZipHelper.zip(buffer)
            false -> buffer
        }
    }

    override fun unzipBufferIfNeeded(
        label: String,
        buffer: ByteBuffer,
    ): ByteBuffer {
        val compress = compressLabels.contains(label)
        SoraLogger.d(TAG, "peer: unzipBufferIfNeeded, label=$label, compress=$compress")
        return when (compress) {
            true -> ZipHelper.unzip(buffer)
            false -> {
                // WebRTC 由来の direct ByteBuffer はコールバックを抜けると再利用・解放される可能性があるため、
                // コピーバックでないと非同期利用時に寿命未保証のネイティブバッファへアクセスする危険がある
                val copy = ByteBuffer.allocate(buffer.remaining())
                copy.put(buffer.duplicate())
                copy.flip()
                copy
            }
        }
    }

    private fun stringToDataChannelBuffer(
        label: String,
        data: String,
    ): DataChannel.Buffer {
        val inStream =
            when (compressLabels.contains(label)) {
                true ->
                    DeflaterInputStream(ByteArrayInputStream(data.toByteArray()))
                false ->
                    ByteArrayInputStream(data.toByteArray())
            }
        val byteBuffer = inStream.use { stream -> ByteBuffer.wrap(stream.readBytes()) }
        return DataChannel.Buffer(byteBuffer, true)
    }

    // useStereoOutput が有効な場合に answer SDP の Opus fmtp へステレオ受信パラメータを追記する.
    private fun applyStereoRewriteIfNeeded(answer: SessionDescription): SessionDescription {
        if (!mediaOption.audioOption.useStereoOutput) {
            return answer
        }
        return try {
            val rewritten = appendStereoParamsToOpusFmtp(answer, enabled = true)
            if (rewritten.description != answer.description) {
                SoraLogger.d(TAG, "applied stereo params to Opus fmtp in answer SDP")
            } else {
                SoraLogger.d(TAG, "stereo params not applied to answer SDP")
            }
            rewritten
        } catch (e: Exception) {
            // 書き換えは best-effort のため、失敗時は元の answer で接続を継続する
            SoraLogger.w(TAG, "failed to apply stereo params, using original answer: ${e.message}", e)
            answer
        }
    }

    private fun createAnswer(): Single<SessionDescription> =
        Single
            .create(
                SingleOnSubscribe<SessionDescription> {
                    conn?.createAnswer(
                        object : SdpObserver {
                            override fun onCreateSuccess(sdp: SessionDescription?) {
                                SoraLogger.d(
                                    TAG,
                                    """createAnswer:onCreateSuccess: ${sdp!!.type}
                        |${sdp.description}
                                    """.trimMargin(),
                                )
                                it.onSuccess(sdp)
                            }

                            override fun onCreateFailure(s: String?) {
                                SoraLogger.w(TAG, "createAnswer:onCreateFailure: reason=$s")
                                it.onError(Error(s))
                            }

                            override fun onSetSuccess() {
                                it.onError(Error("must not come here"))
                            }

                            override fun onSetFailure(s: String?) {
                                it.onError(Error("must not come here"))
                            }
                        },
                        sdpConstraints,
                    )
                },
            ).subscribeOn(Schedulers.from(executor))

    private fun setLocalDescription(sdp: SessionDescription): Single<SessionDescription> =
        Single
            .create(
                SingleOnSubscribe<SessionDescription> {
                    conn?.setLocalDescription(
                        object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) {
                                it.onError(Error("must not come here"))
                            }

                            override fun onCreateFailure(p0: String?) {
                                it.onError(Error("must not come here"))
                            }

                            override fun onSetSuccess() {
                                SoraLogger.d(TAG, "setLocalDescription.onSetSuccess ${this@PeerChannelImpl}")
                                it.onSuccess(sdp)
                            }

                            override fun onSetFailure(s: String?) {
                                SoraLogger.d(TAG, "setLocalDescription.onSetFailure reason=$s ${this@PeerChannelImpl}")
                                it.onError(Error(s))
                            }
                        },
                        sdp,
                    )
                },
            ).subscribeOn(Schedulers.from(executor))

    private fun setRemoteDescription(sdp: SessionDescription): Single<SessionDescription> =
        Single
            .create(
                SingleOnSubscribe<SessionDescription> {
                    conn?.setRemoteDescription(
                        object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) {
                                it.onError(Error("must not come here"))
                            }

                            override fun onCreateFailure(p0: String?) {
                                it.onError(Error("must not come here"))
                            }

                            override fun onSetSuccess() {
                                SoraLogger.d(TAG, "setRemoteDescription.onSetSuccess ${this@PeerChannelImpl}")
                                it.onSuccess(sdp)
                            }

                            override fun onSetFailure(s: String?) {
                                SoraLogger.w(TAG, "setRemoteDescription.onSetFailures reason=$s ${this@PeerChannelImpl}")
                                it.onError(Error(s))
                            }
                        },
                        sdp,
                    )
                },
            ).subscribeOn(Schedulers.from(executor))

    // 二重呼び出しと回収の競合をテストから直接検証できるように internal にしている。
    // production では disconnect() から単一 executor 上で呼ばれる。
    internal fun closeInternal(disconnectReason: SoraDisconnectReason?) {
        // handleIncomingDataChannel() と closing の確認および DataChannel の回収を直列化する。
        val channelsToDispose =
            synchronized(dataChannelLock) {
                if (closing) {
                    return
                }
                closing = true
                receivedDataChannels.toList().also { receivedDataChannels.clear() }
            }
        SoraLogger.d(TAG, "disconnect")
        // 切断時にマッピングをクリアする
        trackToStreamId.clear()
        // listener の例外で後続の DataChannel とネイティブリソースの解放が止まらないよう、
        // 通知と解放を分離する。
        try {
            listener?.onDisconnect(disconnectReason)
        } finally {
            listener = null
            disposeResources(channelsToDispose)
        }
    }

    private fun disposeResources(channelsToDispose: List<DataChannel>) {
        SoraLogger.d(TAG, "dispose peer connection")
        // DataChannel は PeerConnection.dispose() では解放されない。登録した Observer も
        // 残るため、PeerConnection を破棄する前に unregisterObserver() で解除してから
        // DataChannel を dispose する。
        channelsToDispose.forEach { dataChannel ->
            try {
                dataChannel.unregisterObserver()
            } catch (e: RuntimeException) {
                SoraLogger.w(TAG, "unregisterObserver failed because DataChannel is already disposed: ${e.message}")
            }
            try {
                dataChannel.close()
            } catch (e: RuntimeException) {
                SoraLogger.w(TAG, "close failed because DataChannel is already disposed: ${e.message}")
            }
            try {
                dataChannel.dispose()
            } catch (e: RuntimeException) {
                SoraLogger.w(TAG, "dispose failed because DataChannel is already disposed: ${e.message}")
            }
        }
        conn?.dispose()
        conn = null
        localAudioManager.dispose()
        localVideoManager?.dispose()
        SoraLogger.d(TAG, "dispose peer connection factory")
        factory?.dispose()
        factory = null
        // 内部生成の ADM を解放
        componentFactory.releaseOwnedAudioDeviceModule()

        executorDispatcher.close()
        executor.shutdown()

        if (useTracer) {
            PeerConnectionFactory.stopInternalTracingCapture()
            PeerConnectionFactory.shutdownInternalTracer()
        }
    }

    override fun connectionState(): PeerConnection.PeerConnectionState? = conn?.connectionState()

    override fun getStats(statsCollectorCallback: RTCStatsCollectorCallback) {
        conn?.getStats(statsCollectorCallback)
    }

    override fun getStats(handler: (RTCStatsReport?) -> Unit) {
        if (conn != null) {
            conn!!.getStats(handler)
        } else {
            handler(null)
        }
    }

    /** 録音の一時停止/復帰を非同期で実行する */
    override suspend fun setAudioRecordingPaused(paused: Boolean): Boolean {
        // 接続設定として音声送出をしていなければ処理不要のため即終了
        if (!mediaOption.audioUpstreamEnabled) {
            SoraLogger.d(TAG, "[audio_recording_pause] audioUpstreamEnabled is false; nothing to do")
            return true // 「処理不要だが正常」として true を返す
        }
        if (executor.isShutdown) {
            SoraLogger.w(TAG, "[audio_recording_pause] executor already shut down; ignore setAudioRecordingPaused")
            return false
        }
        return withContext(executorDispatcher) {
            when {
                paused && audioRecordingPaused -> true
                !paused && !audioRecordingPaused -> true
                paused -> pauseAudioRecording()
                else -> resumeAudioRecording()
            }
        }
    }

    /** ADM の録音を停止（マイクインジケータ消灯狙い） */
    private suspend fun pauseAudioRecording(): Boolean {
        SoraLogger.d(TAG, "[audio_recording_pause] pausing ADM audio recording")
        if (!componentFactory.hasControllableAdm()) {
            SoraLogger.w(TAG, "[audio_recording_pause] controllableAdm is NULL (Are you using a custom ADM?)")
        }
        // 既に停止中の場合でも true が返る
        val paused = componentFactory.pauseControllableAdm()
        SoraLogger.d(TAG, "[audio_recording_pause] pauseRecording result=$paused")
        if (!paused) {
            SoraLogger.w(TAG, "[audio_recording_pause] pauseRecording failed; keep current state")
            return false
        }

        // libwebrtc の実装によっては ADM pause 後も RTP パケットが送信される可能性があるためトラックも無効化する
        // トラックが存在している、かつ無効化に失敗する場合(dispose済み等)はロールバックする
        // (通常フローでは dispose 済みにはならない。防御的なフォールバック機構)
        var trackDisableFailed = false
        val localTrack = localAudioManager.track
        if (localTrack != null) {
            trackDisableFailed = !setLocalAudioTrackEnabled(localTrack, false)
        } else {
            // ローカルトラックが存在しないが resumeAudioRecording() 時に再生成されるため何もしない
            // -> resumeWithReinitializedAudioTrack() にて再生成される
            SoraLogger.d(TAG, "[audio_recording_pause] local audio track is null; skip disabling")
        }

        // ローカルトラックの無効化に失敗した場合は ADM の pause を取り消す
        if (trackDisableFailed) {
            SoraLogger.w(TAG, "[audio_recording_pause] track disable failed; rolling back")
            val rollback = componentFactory.resumeControllableAdm()
            SoraLogger.d(TAG, "[audio_recording_pause] rollback resume result=$rollback")
            return false
        }

        audioRecordingPaused = true
        return true
    }

    private suspend fun resumeAudioRecording(): Boolean {
        // Sora 接続時の音声ハードミュートが有効である場合は PeerConnection の録音を開始する
        if (needsPeerConnectionAudioRecordingStart) {
            // false に更新する、この変数はこれ以降更新されない
            needsPeerConnectionAudioRecordingStart = false
            // 録音を開始する
            conn?.setAudioRecording(true)
        }
        // ADM の録音を再開
        SoraLogger.d(TAG, "[audio_recording_pause] resume ADM audio recording")
        // 既に録音中の場合でも true が返る
        val resumed = componentFactory.resumeControllableAdm()
        SoraLogger.d(TAG, "[audio_recording_pause] resumeRecording result=$resumed")
        if (!resumed) {
            SoraLogger.w(TAG, "[audio_recording_pause] resumeRecording failed; keep current state")
            return false
        }

        // ローカルトラックを有効化する
        // ローカルトラックが dispose 済みの場合は再度生成しアタッチする
        // (通常フローでは dispose 済みにはならない。防御的なフォールバック機構)
        val existing = resumeWithExistingAudioTrack()
        val trackResumeResult =
            when (existing) {
                AudioTrackResumeResult.SUCCESS -> existing
                AudioTrackResumeResult.FAILURE -> existing
                AudioTrackResumeResult.NEEDS_REINITIALIZATION -> resumeWithReinitializedAudioTrack()
            }

        // ローカルトラックの再開に失敗した場合は ADM の resume を取り消す
        if (trackResumeResult != AudioTrackResumeResult.SUCCESS) {
            SoraLogger.w(TAG, "[audio_recording_pause] resume failed; rolling back")
            val rollback = componentFactory.pauseControllableAdm()
            SoraLogger.d(TAG, "[audio_recording_pause] rollback pause result=$rollback")
            return false
        }

        audioRecordingPaused = false
        return true
    }

    private fun resumeWithExistingAudioTrack(): AudioTrackResumeResult {
        // 既存のAudioトラックを再有効化する
        // 1. 既存トラックの取得
        //     localAudioManager.track が null なら NeedsReinitialization を返し、呼び出し元で再初期化ルートへフォールバックする
        // 2. トラック再有効化の成否判定
        //     setLocalAudioTrackEnabled(track, true) が成功すれば処理を継続し、失敗した場合は Failure を返してロールバック判定へ
        // 3. sender への直付け
        //     attachAudioTrackToSender() が成功したら Success を返し、ここで処理終了。失敗時は次のフォールバックへ
        // 4. sender のトラック張り替え
        //     updateAudioSenderTrack(track) を試し、ここでも成功すれば Success、失敗なら Failure を返す
        val track = localAudioManager.track ?: return AudioTrackResumeResult.NEEDS_REINITIALIZATION
        return try {
            if (!setLocalAudioTrackEnabled(track, true)) {
                AudioTrackResumeResult.FAILURE
            } else if (attachOrUpdateAudioTrack(track, "[audio_recording_pause] existing")) {
                AudioTrackResumeResult.SUCCESS
            } else {
                AudioTrackResumeResult.FAILURE
            }
        } catch (e: Exception) {
            SoraLogger.w(TAG, "[audio_recording_pause] failed while resuming existing audio track: ${e.message}", e)
            AudioTrackResumeResult.FAILURE
        }
    }

    private fun resumeWithReinitializedAudioTrack(): AudioTrackResumeResult {
        // Audio トラックを初期化し直した上で録音 resume する
        // 基本的に既存トラックを利用するため、フォールバックとして呼び出される
        val currentFactory = factory
        if (currentFactory == null) {
            SoraLogger.w(TAG, "[audio_recording_pause] factory is null; cannot resume audio")
            return AudioTrackResumeResult.FAILURE
        }

        SoraLogger.d(TAG, "[audio_recording_pause] local audio track missing; reinitializing")
        return try {
            localAudioManager.initTrack(currentFactory, mediaOption.audioOption)
            val track = localAudioManager.track
            // audioUpstreamEnabled が false の場合 track は生成されない
            // AudioRecordingPausedAsync で対応済みだが、その他理由で track が生成されなかった場合用にチェックしている
            if (track == null) {
                SoraLogger.w(TAG, "[audio_recording_pause] localTrack is null after reinit; cannot resume audio")
                AudioTrackResumeResult.FAILURE
            } else if (attachOrUpdateAudioTrack(track, "[audio_recording_pause] recreated")) {
                AudioTrackResumeResult.SUCCESS
            } else {
                AudioTrackResumeResult.FAILURE
            }
        } catch (e: Exception) {
            SoraLogger.w(TAG, "[audio_recording_pause] failed while reinitializing local audio track: ${e.message}")
            AudioTrackResumeResult.FAILURE
        }
    }

    // libwebrtc は AudioDeviceModule 側の pause/resume だけでは送信状態が即座に反映されないことがあるため、
    // メディアトラックの enabled 状態も併せて制御する
    // pauseAudioRecording()/resumeAudioRecording() 内の処理で使用される
    private fun setLocalAudioTrackEnabled(
        track: MediaStreamTrack,
        enabled: Boolean,
    ): Boolean =
        try {
            track.setEnabled(enabled)
            val state = if (enabled) "re-enabled" else "disabled"
            SoraLogger.d(TAG, "[audio_recording_pause] local audio track $state")
            true
        } catch (e: Exception) {
            // トラックが dispose 済み等
            val action = if (enabled) "enable" else "disable"
            SoraLogger.w(TAG, "[audio_recording_pause] failed to $action local audio track: ${e.message}")
            false
        }

    // Audio resume 処理における、トラック有効化 → sender へのアタッチまたは更新、を行うヘルパー関数
    private fun attachOrUpdateAudioTrack(
        track: MediaStreamTrack,
        resumeLogPrefix: String,
    ): Boolean {
        if (attachAudioTrackToSender(
                track,
                "$resumeLogPrefix: reattached audio track to existing sender",
                "$resumeLogPrefix: failed to reattach audio track",
            )
        ) {
            return true
        }
        if (updateAudioSenderTrack(track)) {
            SoraLogger.d(TAG, "$resumeLogPrefix: updated sender with track")
            return true
        }
        SoraLogger.w(TAG, "$resumeLogPrefix: failed to update sender track")
        return false
    }

    // 既存の audioSender を再利用してトラックを張り替える。 sender が dispose 済みなら false を返す
    private fun attachAudioTrackToSender(
        track: MediaStreamTrack,
        successLog: String,
        failureLog: String,
    ): Boolean {
        val sender = audioSender
        if (sender == null) {
            SoraLogger.w(TAG, "[audio_recording_pause] audioSender is null; cannot attach track")
            return false
        }
        return try {
            sender.setTrack(track, false)
            SoraLogger.d(TAG, successLog)
            true
        } catch (e: Exception) {
            // トラックが dispose 済み等
            SoraLogger.w(TAG, "$failureLog: ${e.message}")
            false
        }
    }

    // トラックを張り替える必要がある場合に mid から transceiver を再取得して sender を更新する
    private fun updateAudioSenderTrack(track: MediaStreamTrack): Boolean {
        val mid = audioMid
        if (mid == null) {
            SoraLogger.w(TAG, "[audio_recording_pause] audioMid is null; cannot update sender track")
            return false
        }
        return try {
            audioSender = setTrack(mid, track)
            SoraLogger.d(TAG, "[audio_recording_pause] updated audio sender with track (mid=$mid)")
            true
        } catch (e: Exception) {
            // トラックが dispose 済み等
            SoraLogger.w(TAG, "[audio_recording_pause] failed to update audio sender track: ${e.message}")
            false
        }
    }

    // トラック Resume 時の戻り値用 Enum
    private enum class AudioTrackResumeResult {
        SUCCESS,
        FAILURE,
        NEEDS_REINITIALIZATION,
    }

    override fun isAudioRecordingPaused(): Boolean = audioRecordingPaused
}
