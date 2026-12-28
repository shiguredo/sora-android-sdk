package jp.shiguredo.sora.sdk.channel.rtc

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.shiguredo.sora.sdk.channel.SoraMediaChannel
import jp.shiguredo.sora.sdk.channel.option.SoraMediaOption
import jp.shiguredo.sora.sdk.channel.rpc.SoraRpcErrorReason
import jp.shiguredo.sora.sdk.channel.rpc.SoraRpcException
import jp.shiguredo.sora.sdk.error.SoraDisconnectReason
import jp.shiguredo.sora.sdk.error.SoraErrorReason
import jp.shiguredo.sora.sdk.error.SoraMessagingError
import jp.shiguredo.sora.sdk.util.SoraLogger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpParameters
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 実 libwebrtc の DataChannel を使った受信経路と送信経路のテスト.
 *
 * offer 側の PeerConnection が作成した DataChannel を PeerChannelImpl が
 * PeerConnection.Observer.onDataChannel で受信し、OPEN、メッセージ、切断時の解放まで
 * production と同じ経路で確認する. OPEN 後に dispose または close した DataChannel への
 * 送信結果の分類と、送信失敗時の警告ログも確認する.
 */
@RunWith(AndroidJUnit4::class)
class PeerChannelDataChannelLoopbackTest {
    companion object {
        private const val TAG = "PeerChannelDataChannelLoopbackTest"
        private const val TIMEOUT_SECONDS = 15L
        private const val SHUTDOWN_NOW_TIMEOUT_SECONDS = 2L
        private const val DATA_CHANNEL_LABEL = "loopback"
        private const val SEND_TOO_LARGE_BYTES = 1_048_576
        private const val LOG_TIMEOUT_SECONDS = 5L
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var factory: PeerConnectionFactory? = null
    private var offerer: PeerConnection? = null
    private var peerChannel: PeerChannelImpl? = null
    private val offererObserver = OffererObserver()
    private val offererChannels = mutableListOf<DataChannel>()

    @Before
    fun setUp() {
        assumeTrue(Build.SUPPORTED_ABIS.any { it == "arm64-v8a" })
        Log.d(TAG, "setUp: PeerConnectionFactory を初期化します")
        PeerChannelImpl.initializeIfNeeded(context, false)
        val createdFactory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        factory = createdFactory
        offerer =
            checkNotNull(
                createdFactory.createPeerConnection(
                    PeerConnection.RTCConfiguration(emptyList()),
                    offererObserver,
                ),
            ) {
                "offer 側の PeerConnection の生成に失敗しました"
            }
    }

    @After
    fun tearDown() {
        Log.d(TAG, "tearDown: PeerConnection と PeerConnectionFactory を解放します")
        val failures = mutableListOf<Throwable>()
        try {
            peerChannel?.let { peer ->
                try {
                    peer.disconnect(SoraDisconnectReason.NO_ERROR)
                } catch (t: Throwable) {
                    failures += t
                }
                try {
                    awaitPeerChannelClosed(peer)
                } catch (t: Throwable) {
                    failures += t
                    val executor = executorOf(peer)
                    try {
                        executor.shutdownNow()
                    } catch (t2: Throwable) {
                        t.addSuppressed(t2)
                    }
                    try {
                        if (!executor.awaitTermination(SHUTDOWN_NOW_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                            failures +=
                                AssertionError(
                                    "shutdownNow 後も PeerChannelImpl の executor が終了しませんでした",
                                )
                        }
                    } catch (t2: Throwable) {
                        failures += t2
                    }
                }
            }
        } finally {
            peerChannel = null
            for (dataChannel in offererChannels) {
                try {
                    if (!isDisposed(dataChannel)) {
                        dataChannel.dispose()
                    }
                } catch (t: Throwable) {
                    failures += t
                }
            }
            offererChannels.clear()
            try {
                offerer?.dispose()
            } catch (t: Throwable) {
                failures += t
            }
            offerer = null
            try {
                factory?.dispose()
            } catch (t: Throwable) {
                failures += t
            }
            factory = null
        }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach { first.addSuppressed(it) }
            throw first
        }
    }

    @Test
    fun `実PeerConnectionのonDataChannelから受信して通知と解放を確認すること`() {
        Log.d(TAG, "テスト開始: 実受信経路の DataChannel 通知と解放を確認します")
        val listener = LoopbackListener()
        val peer = createPeerChannel(listener)
        val offererDataChannel = createOffererDataChannel(DATA_CHANNEL_LABEL)
        val receivedChannel = connectLoopback(listener, peer, offererDataChannel)

        val message = "loopback message"
        assertTrue(
            "offer 側の DataChannel からメッセージを送信できること",
            offererDataChannel.send(DataChannel.Buffer(ByteBuffer.wrap(message.toByteArray()), true)),
        )
        assertTrue(
            "onDataChannelMessage が呼ばれること",
            listener.messageReceived.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
        assertEquals("通知されたメッセージのラベルが一致すること", DATA_CHANNEL_LABEL, listener.messageLabel)
        assertEquals(
            "通知されたメッセージの内容が一致すること",
            message,
            listener.messageBytes?.let { String(it, Charsets.UTF_8) },
        )
        assertTrue("通知されたメッセージがバイナリであること", listener.messageBinary == true)

        offererDataChannel.close()
        assertTrue(
            "DataChannel が閉じられた通知を受け取ること",
            listener.dataChannelClosed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
        assertEquals("受信した DataChannel の close 通知が 1 回であること", 1, listener.closeCount.get())

        peer.disconnect(SoraDisconnectReason.NO_ERROR)
        assertTrue(
            "onDisconnect が呼ばれること",
            listener.disconnectEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
        awaitDisposed(receivedChannel)
        awaitPeerChannelClosed(peer)
        // 解放後に遅れて届く通知がないことを確認するための待機.
        // 200 ms を超えて遅延した通知まで検出できる保証ではない.
        Thread.sleep(200)
        assertEquals("切断後に open 通知が追加されないこと", 1, listener.openCount.get())
        assertEquals("切断後に message 通知が追加されないこと", 1, listener.messageCount.get())
        assertEquals("切断後に close 通知が追加されないこと", 1, listener.closeCount.get())
        Log.d(TAG, "テスト完了: 実受信経路の通知と解放を確認しました")
    }

    // dispose 済みの実 DataChannel では sendOrNull() が例外を出さずに null を返し、
    // 事前確認後のメッセージ送信と RPC 送信が切断として分類されることを確認する。
    // labelOrNull() が成功した後に dispose される競合の失敗ログも確認する。
    @Test
    fun `dispose済みの実DataChannelの送信結果がnullと分類されること`() {
        Log.d(TAG, "テスト開始: dispose 済みの実 DataChannel の送信結果と分類を確認します")
        val listener = LoopbackListener()
        val peer = createPeerChannel(listener)
        val label = "disposed-send"
        val offererDataChannel = createOffererDataChannel(label)
        val dataChannel = connectLoopback(listener, peer, offererDataChannel)
        val labelBeforeDispose =
            checkNotNull(dataChannel.labelOrNull()) {
                "dispose 前の DataChannel からラベルを取得できない状態です"
            }
        dataChannel.dispose()

        assertTrue("send 前に対象の DataChannel が dispose されていること", isDisposed(dataChannel))
        assertNull(
            "dispose 済みの DataChannel への sendOrNull が null を返すこと",
            dataChannel.sendOrNull(DataChannel.Buffer(ByteBuffer.wrap(byteArrayOf(1)), true)),
        )

        val mediaChannel = createMediaChannel()
        assertEquals(
            "事前確認後のメッセージ送信が INVALID_STATE を返すこと",
            SoraMessagingError.INVALID_STATE,
            mediaChannel.sendDataChannelMessageBuffer(
                labelBeforeDispose,
                dataChannel,
                peer,
                ByteBuffer.wrap(byteArrayOf(1)),
            ),
        )
        val exception =
            runCatching {
                mediaChannel.sendRpcRequestBuffer(
                    null,
                    dataChannel,
                    ByteBuffer.wrap(byteArrayOf(1)),
                )
            }.exceptionOrNull()
        assertTrue("RPC 送信が SoraRpcException で失敗すること", exception is SoraRpcException)
        assertEquals(
            "事前確認後の RPC 送信が DATA_CHANNEL_CLOSED で失敗すること",
            SoraRpcErrorReason.DATA_CHANNEL_CLOSED,
            (exception as SoraRpcException).reason,
        )

        assertPeerChannelWarnings(
            listOf(
                "peer: sendReAnswer failed, label=$labelBeforeDispose",
                "peer: sendStats failed, label=$labelBeforeDispose",
                "peer: sendDisconnect failed, label=$labelBeforeDispose",
            ),
        ) {
            peer.sendReAnswerWithLabel(dataChannel, labelBeforeDispose, "v=0")
            peer.sendStatsWithLabel(dataChannel, labelBeforeDispose, RTCStatsReport(0L, emptyMap()))
            peer.sendDisconnectWithLabel(dataChannel, labelBeforeDispose, SoraDisconnectReason.NO_ERROR)
        }
        Log.d(TAG, "テスト完了: dispose 済みの実 DataChannel の送信結果と分類を確認しました")
    }

    // OPEN の実 DataChannel に最大メッセージサイズを超えるメッセージを送信し、
    // sendDataChannelMessageBuffer() 内の送信結果と送信後の状態から切断と分類されることを確認する。
    // 実 libwebrtc は送信エラー時に DataChannel を closed にするため、false と OPEN の組み合わせは
    // 実チャネルでは作れない。その分類は SoraMediaChannelDataChannelStateTest の分類関数テストで確認する。
    @Test
    fun `OPENの実DataChannelへの最大サイズ超過メッセージ送信が切断として分類されること`() {
        Log.d(TAG, "テスト開始: OPEN の実 DataChannel への最大サイズ超過メッセージ送信の分類を確認します")
        val listener = LoopbackListener()
        val peer = createPeerChannel(listener)
        val label = "open-send-failure-message"
        val offererDataChannel = createOffererDataChannel(label)
        val dataChannel = connectLoopback(listener, peer, offererDataChannel)
        val mediaChannel = createMediaChannel()
        assertEquals(
            "OPEN の DataChannel への通常のメッセージ送信が OK を返すこと",
            SoraMessagingError.OK,
            mediaChannel.sendDataChannelMessageBuffer(
                label,
                dataChannel,
                peer,
                ByteBuffer.wrap(byteArrayOf(1)),
            ),
        )
        assertEquals(
            "OPEN の DataChannel への最大サイズ超過メッセージ送信が INVALID_STATE を返すこと",
            SoraMessagingError.INVALID_STATE,
            mediaChannel.sendDataChannelMessageBuffer(
                label,
                dataChannel,
                peer,
                ByteBuffer.allocate(SEND_TOO_LARGE_BYTES),
            ),
        )
        assertEquals(
            "送信失敗後に DataChannel が CLOSED であること",
            DataChannel.State.CLOSED,
            dataChannel.stateOrNull(),
        )
        Log.d(TAG, "テスト完了: OPEN の実 DataChannel への最大サイズ超過メッセージ送信の分類を確認しました")
    }

    // OPEN の実 DataChannel に最大メッセージサイズを超える RPC リクエストを送信し、
    // sendRpcRequestBuffer() が pending を解放して切断として失敗することを確認する。
    @Test
    fun `OPENの実DataChannelへの最大サイズ超過RPC送信がpendingを残さず切断として失敗すること`() {
        Log.d(TAG, "テスト開始: OPEN の実 DataChannel への最大サイズ超過 RPC 送信の分類を確認します")
        val listener = LoopbackListener()
        val peer = createPeerChannel(listener)
        val label = "open-send-failure-rpc"
        val offererDataChannel = createOffererDataChannel(label)
        val dataChannel = connectLoopback(listener, peer, offererDataChannel)
        val mediaChannel = createMediaChannel()
        writeField(mediaChannel, "rpcEnabled", true)
        val exception =
            runCatching {
                mediaChannel.sendRpcRequestBuffer(
                    7L,
                    dataChannel,
                    ByteBuffer.allocate(SEND_TOO_LARGE_BYTES),
                )
            }.exceptionOrNull()
        assertTrue("RPC 送信が SoraRpcException で失敗すること", exception is SoraRpcException)
        assertEquals(
            "OPEN の DataChannel への最大サイズ超過 RPC 送信が DATA_CHANNEL_CLOSED で失敗すること",
            SoraRpcErrorReason.DATA_CHANNEL_CLOSED,
            (exception as SoraRpcException).reason,
        )
        assertTrue(
            "RPC 送信失敗後に pending が残らないこと",
            (readField(mediaChannel, "rpcPendingResponses") as Map<*, *>).isEmpty(),
        )
        assertEquals(
            "送信失敗後に DataChannel が CLOSED であること",
            DataChannel.State.CLOSED,
            dataChannel.stateOrNull(),
        )
        Log.d(TAG, "テスト完了: OPEN の実 DataChannel への最大サイズ超過 RPC 送信の分類を確認しました")
    }

    // OPEN だった実 DataChannel を close した後に送信し、sendOrNull() が false を返した場合は
    // 状態が OPEN でないため切断として分類されることを確認する。
    @Test
    fun `closeした実DataChannelの送信結果falseが切断として分類されること`() {
        Log.d(TAG, "テスト開始: close した実 DataChannel の送信失敗の分類を確認します")
        val listener = LoopbackListener()
        val peer = createPeerChannel(listener)
        val label = "closed-send-failure"
        val offererDataChannel = createOffererDataChannel(label)
        val dataChannel = connectLoopback(listener, peer, offererDataChannel)

        dataChannel.close()
        assertTrue(
            "DataChannel が閉じられた通知を受け取ること",
            listener.dataChannelClosed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
        assertEquals(
            "OPEN でない DataChannel への sendOrNull が false を返すこと",
            false,
            dataChannel.sendOrNull(DataChannel.Buffer(ByteBuffer.wrap(byteArrayOf(1)), true)),
        )

        val mediaChannel = createMediaChannel()
        assertEquals(
            "OPEN でない DataChannel へのメッセージ送信が INVALID_STATE を返すこと",
            SoraMessagingError.INVALID_STATE,
            mediaChannel.sendDataChannelMessageBuffer(
                label,
                dataChannel,
                peer,
                ByteBuffer.wrap(byteArrayOf(1)),
            ),
        )
        val exception =
            runCatching {
                mediaChannel.sendRpcRequestBuffer(
                    null,
                    dataChannel,
                    ByteBuffer.wrap(byteArrayOf(1)),
                )
            }.exceptionOrNull()
        assertTrue("RPC 送信が SoraRpcException で失敗すること", exception is SoraRpcException)
        assertEquals(
            "OPEN でない DataChannel への RPC 送信が DATA_CHANNEL_CLOSED で失敗すること",
            SoraRpcErrorReason.DATA_CHANNEL_CLOSED,
            (exception as SoraRpcException).reason,
        )
        Log.d(TAG, "テスト完了: close した実 DataChannel の送信失敗の分類を確認しました")
    }

    // OPEN でない実 DataChannel への送信は false になる. このとき sendReAnswer() / sendStats() /
    // sendDisconnect() が sendOrNull() の false を失敗としてログに残すことを確認する.
    @Test
    fun `OPENでない実DataChannelへの内部送信が失敗ログを出すこと`() {
        Log.d(TAG, "テスト開始: OPEN でない実 DataChannel への内部送信の失敗ログを確認します")
        val listener = LoopbackListener()
        val peer = createPeerChannel(listener)
        val label = "signaling-send-failure"
        val dataChannel = createOffererDataChannel(label)
        assertTrue(
            "送信前の DataChannel が OPEN でないこと",
            dataChannel.stateOrNull() != DataChannel.State.OPEN,
        )
        assertEquals(
            "OPEN でない DataChannel への sendOrNull が false を返すこと",
            false,
            dataChannel.sendOrNull(DataChannel.Buffer(ByteBuffer.wrap(byteArrayOf(1)), true)),
        )

        assertPeerChannelWarnings(
            listOf(
                "peer: sendReAnswer failed, label=$label",
                "peer: sendStats failed, label=$label",
                "peer: sendDisconnect failed, label=$label",
            ),
        ) {
            peer.sendReAnswer(dataChannel, "v=0")
            peer.sendStats(dataChannel, RTCStatsReport(0L, emptyMap()))
            peer.sendDisconnect(dataChannel, SoraDisconnectReason.NO_ERROR)
        }
        Log.d(TAG, "テスト完了: OPEN でない実 DataChannel への内部送信の失敗ログを確認しました")
    }

    // dispose 済みの実 DataChannel では labelOrNull() が null を返すため、
    // sendReAnswer() / sendStats() / sendDisconnect() が送信せずにスキップログを出すことを確認する。
    @Test
    fun `dispose済みの実DataChannelへの内部送信がスキップされること`() {
        Log.d(TAG, "テスト開始: dispose 済みの実 DataChannel への内部送信のスキップを確認します")
        val listener = LoopbackListener()
        val peer = createPeerChannel(listener)
        val dataChannel = createOffererDataChannel("signaling-send-skip")
        dataChannel.dispose()
        assertTrue("send 前に対象の DataChannel が dispose されていること", isDisposed(dataChannel))

        assertPeerChannelWarnings(
            listOf(
                "peer: sendReAnswer skipped because DataChannel is disposed",
                "peer: sendStats skipped because DataChannel is disposed",
                "peer: sendDisconnect skipped because DataChannel is disposed",
            ),
        ) {
            peer.sendReAnswer(dataChannel, "v=0")
            peer.sendStats(dataChannel, RTCStatsReport(0L, emptyMap()))
            peer.sendDisconnect(dataChannel, SoraDisconnectReason.NO_ERROR)
        }
        Log.d(TAG, "テスト完了: dispose 済みの実 DataChannel への内部送信のスキップを確認しました")
    }

    // offer / answer と ICE 候補を交換して, offer 側と PeerChannelImpl 側の DataChannel を OPEN にする.
    // 戻り値は PeerConnection.Observer.onDataChannel から受け取り, onDataChannelOpen で通知された DataChannel.
    private fun connectLoopback(
        listener: LoopbackListener,
        peer: PeerChannelImpl,
        offererDataChannel: DataChannel,
    ): DataChannel {
        val offer = createOffer()
        setLocalDescription(offer)
        assertTrue(
            "offer 側の ICE 候補の収集が完了すること",
            offererObserver.iceGatheringComplete.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )

        val answer =
            peer
                .handleInitialRemoteOffer(offer.description, null, null)
                .timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .blockingGet()
        setRemoteDescription(answer)

        val answererConnection = peerConnectionOf(peer)
        offererObserver.iceCandidates.forEach { candidate ->
            assertTrue(
                "offer 側の ICE 候補を answer 側へ追加できること",
                answererConnection.addIceCandidate(candidate),
            )
        }
        exchangeAnswererCandidates(offerer = offerer(), listener = listener)

        assertTrue(
            "実受信経路で onDataChannelOpen が呼ばれること",
            listener.dataChannelOpened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
        val receivedChannel =
            checkNotNull(listener.receivedDataChannel) {
                "onDataChannelOpen で受け取った DataChannel が保持されていません"
            }
        assertEquals(
            "受信した DataChannel のラベルが一致すること",
            offererDataChannel.label(),
            receivedChannel.label(),
        )
        awaitDataChannelOpen(offererDataChannel)
        return receivedChannel
    }

    private fun createMediaChannel(): SoraMediaChannel =
        SoraMediaChannel(
            context = context,
            signalingEndpoint = "wss://sora.example.com/signaling",
            channelId = "sora",
            mediaOption = SoraMediaOption(),
            listener = null,
        )

    private fun createPeerChannel(listener: PeerChannel.Listener): PeerChannelImpl {
        val mediaOption =
            SoraMediaOption().apply {
                enableVideoDownstream(null)
                enableAudioDownstream()
            }
        val networkConfig =
            PeerNetworkConfig(
                serverConfig = null,
                mediaOption = mediaOption,
                insecure = false,
            )
        return PeerChannelImpl(
            appContext = context,
            networkConfig = networkConfig,
            mediaOption = mediaOption,
            insecure = false,
            listener = listener,
        ).also {
            peerChannel = it
        }
    }

    private fun offerer(): PeerConnection =
        checkNotNull(offerer) {
            "offer 側の PeerConnection が初期化されていません"
        }

    private fun createOffererDataChannel(label: String): DataChannel =
        checkNotNull(offerer().createDataChannel(label, DataChannel.Init())) {
            "offer 側の DataChannel の生成に失敗しました: label=$label"
        }.also {
            offererChannels += it
        }

    private fun createOffer(): SessionDescription {
        val observer = SdpLatchObserver()
        offerer().createOffer(observer, MediaConstraints())
        return observer.awaitCreated()
    }

    private fun setLocalDescription(offer: SessionDescription) {
        val observer = SdpLatchObserver()
        offerer().setLocalDescription(observer, offer)
        observer.awaitSetDescription()
    }

    private fun setRemoteDescription(answer: SessionDescription) {
        val observer = SdpLatchObserver()
        offerer().setRemoteDescription(observer, answer)
        observer.awaitSetDescription()
    }

    // answer 側で収集された ICE 候補を offer 側へ追加し、DataChannel が OPEN になるまで待つ.
    private fun exchangeAnswererCandidates(
        offerer: PeerConnection,
        listener: LoopbackListener,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        var delivered = 0
        while (System.nanoTime() < deadline) {
            val candidates =
                synchronized(listener.localIceCandidates) {
                    listener.localIceCandidates.toList()
                }
            for (index in delivered until candidates.size) {
                assertTrue(
                    "answer 側の ICE 候補を offer 側へ追加できること",
                    offerer.addIceCandidate(candidates[index]),
                )
            }
            delivered = candidates.size
            if (listener.dataChannelOpened.count == 0L) {
                return
            }
            Thread.sleep(20)
        }
        fail("answer 側の ICE 候補を offer 側へ追加して DataChannel が OPEN になるまで待てませんでした")
    }

    private fun awaitDataChannelOpen(dataChannel: DataChannel) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (dataChannel.stateOrNull() == DataChannel.State.OPEN) {
                return
            }
            Thread.sleep(10)
        }
        assertEquals(
            "offer 側の DataChannel が ${TIMEOUT_SECONDS} 秒以内に OPEN になること",
            DataChannel.State.OPEN,
            dataChannel.stateOrNull(),
        )
    }

    private fun awaitPeerChannelClosed(peer: PeerChannelImpl) {
        val executor = executorOf(peer)
        try {
            if (executor.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AssertionError("PeerChannelImpl の解放待ちが中断されました", e)
        }
        assertTrue(
            "PeerChannelImpl の解放処理が ${TIMEOUT_SECONDS} 秒以内に完了すること",
            executor.isTerminated,
        )
    }

    private fun executorOf(peer: PeerChannelImpl): ExecutorService = readField(peer, "executor") as ExecutorService

    private fun peerConnectionOf(peer: PeerChannelImpl): PeerConnection =
        checkNotNull(readField(peer, "conn") as? PeerConnection) {
            "PeerChannelImpl の PeerConnection が初期化されていません"
        }

    // リフレクションで private フィールドの値を読み取る.
    private fun readField(
        target: Any,
        name: String,
    ): Any? {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target)
    }

    // リフレクションで private フィールドの値を書き換える.
    private fun writeField(
        target: Any,
        name: String,
        value: Any?,
    ) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    private fun awaitDisposed(dataChannel: DataChannel) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (isDisposed(dataChannel)) {
                return
            }
            Thread.sleep(10)
        }
        assertTrue("DataChannel が ${TIMEOUT_SECONDS} 秒以内に解放されること", isDisposed(dataChannel))
    }

    private fun isDisposed(dataChannel: DataChannel): Boolean =
        try {
            dataChannel.state()
            false
        } catch (e: IllegalStateException) {
            true
        }

    // SoraLogger の警告ログが block() の実行中に新たに出力されることを logcat から確認する.
    // テスト終了時に SoraLogger.enabled を元の値へ戻す.
    private fun assertPeerChannelWarnings(
        expectedMessages: List<String>,
        block: () -> Unit,
    ) {
        val previousEnabled = SoraLogger.enabled
        SoraLogger.enabled = true
        try {
            val tag = PeerChannelImpl::class.java.simpleName
            val before = executeShellCommand("logcat -d -v brief -s $tag:W")
            block()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOG_TIMEOUT_SECONDS)
            var after = before
            while (System.nanoTime() < deadline) {
                after = executeShellCommand("logcat -d -v brief -s $tag:W")
                if (expectedMessages.all { countOccurrences(after, it) > countOccurrences(before, it) }) {
                    return
                }
                Thread.sleep(100)
            }
            expectedMessages.forEach { message ->
                assertTrue(
                    "logcat に \"$message\" がテスト中に新たに含まれること. before=$before after=$after",
                    countOccurrences(after, message) > countOccurrences(before, message),
                )
            }
        } finally {
            SoraLogger.enabled = previousEnabled
        }
    }

    // 文字列中に部分文字列が出現する回数を数える.
    private fun countOccurrences(
        text: String,
        pattern: String,
    ): Int {
        var count = 0
        var index = text.indexOf(pattern)
        while (index >= 0) {
            count++
            index = text.indexOf(pattern, index + pattern.length)
        }
        return count
    }

    // UiAutomation の shell 権限で logcat コマンドを実行し, 標準出力を読み取る.
    private fun executeShellCommand(command: String): String {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { inputStream ->
            inputStream.readBytes().toString(Charsets.UTF_8)
        }
    }

    // offer 側 PeerConnection で必要な ICE 候補と収集完了だけを記録する.
    private class OffererObserver : PeerConnection.Observer {
        val iceCandidates = Collections.synchronizedList(mutableListOf<IceCandidate>())
        val iceGatheringComplete = CountDownLatch(1)

        override fun onIceCandidate(candidate: IceCandidate?) {
            candidate?.let { iceCandidates += it }
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) {
                iceGatheringComplete.countDown()
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit

        override fun onDataChannel(dataChannel: DataChannel) = Unit

        override fun onRenegotiationNeeded() = Unit
    }

    // PeerChannelImpl が production の受信経路で呼ぶコールバックを記録する.
    private class LoopbackListener : PeerChannel.Listener {
        val localIceCandidates = Collections.synchronizedList(mutableListOf<IceCandidate>())
        val dataChannelOpened = CountDownLatch(1)
        val messageReceived = CountDownLatch(1)
        val dataChannelClosed = CountDownLatch(1)
        val disconnectEntered = CountDownLatch(1)
        val openCount = AtomicInteger()
        val messageCount = AtomicInteger()
        val closeCount = AtomicInteger()

        @Volatile
        var receivedDataChannel: DataChannel? = null

        @Volatile
        var messageLabel: String? = null

        @Volatile
        var messageBytes: ByteArray? = null

        @Volatile
        var messageBinary: Boolean? = null

        override fun onLocalIceCandidateFound(candidate: IceCandidate) {
            localIceCandidates += candidate
        }

        override fun onDataChannelOpen(
            label: String,
            dataChannel: DataChannel,
        ) {
            receivedDataChannel = dataChannel
            openCount.incrementAndGet()
            dataChannelOpened.countDown()
        }

        override fun onDataChannelMessage(
            label: String,
            dataChannel: DataChannel,
            dataChannelBuffer: DataChannel.Buffer,
        ) {
            val bytes = ByteArray(dataChannelBuffer.data.remaining())
            dataChannelBuffer.data.duplicate().get(bytes)
            messageLabel = label
            messageBytes = bytes
            messageBinary = dataChannelBuffer.binary
            messageCount.incrementAndGet()
            messageReceived.countDown()
        }

        override fun onDataChannelClosed(
            label: String,
            dataChannel: DataChannel,
        ) {
            closeCount.incrementAndGet()
            dataChannelClosed.countDown()
        }

        override fun onDisconnect(disconnectReason: SoraDisconnectReason?) {
            disconnectEntered.countDown()
        }

        override fun onRemoveRemoteStream(label: String) = Unit

        override fun onAddRemoteStream(ms: MediaStream) = Unit

        override fun onAddLocalStream(ms: MediaStream) = Unit

        override fun onConnect() = Unit

        override fun onSenderEncodings(encodings: List<RtpParameters.Encoding>) = Unit

        override fun onError(reason: SoraErrorReason) = Unit

        override fun onError(
            reason: SoraErrorReason,
            message: String,
        ) = Unit

        override fun onWarning(reason: SoraErrorReason) = Unit

        override fun onWarning(
            reason: SoraErrorReason,
            message: String,
        ) = Unit
    }

    // SDP の生成または設定の完了を待ち、失敗理由を保持する.
    private class SdpLatchObserver : SdpObserver {
        private val completed = CountDownLatch(1)

        @Volatile
        private var created: SessionDescription? = null

        @Volatile
        private var failure: String? = null

        override fun onCreateSuccess(sdp: SessionDescription?) {
            created = sdp
            completed.countDown()
        }

        override fun onCreateFailure(error: String?) {
            failure = error
            completed.countDown()
        }

        override fun onSetSuccess() {
            completed.countDown()
        }

        override fun onSetFailure(error: String?) {
            failure = error
            completed.countDown()
        }

        fun awaitCreated(): SessionDescription {
            assertTrue(
                "SDP の生成が ${TIMEOUT_SECONDS} 秒以内に完了すること",
                completed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
            )
            assertNull("SDP の生成に失敗しないこと: $failure", failure)
            return checkNotNull(created) {
                "SDP が生成されませんでした"
            }
        }

        fun awaitSetDescription() {
            assertTrue(
                "SDP の設定が ${TIMEOUT_SECONDS} 秒以内に完了すること",
                completed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
            )
            assertNull("SDP の設定に失敗しないこと: $failure", failure)
        }
    }
}
