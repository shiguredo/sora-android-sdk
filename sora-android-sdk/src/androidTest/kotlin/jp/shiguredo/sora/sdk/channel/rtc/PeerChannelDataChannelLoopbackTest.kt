package jp.shiguredo.sora.sdk.channel.rtc

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.shiguredo.sora.sdk.channel.option.SoraMediaOption
import jp.shiguredo.sora.sdk.error.SoraDisconnectReason
import jp.shiguredo.sora.sdk.error.SoraErrorReason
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
 * 実 libwebrtc の PeerConnection を 2 つ使った DataChannel の受信経路テスト.
 *
 * offer 側の PeerConnection が作成した DataChannel を PeerChannelImpl が
 * PeerConnection.Observer.onDataChannel で受信し、OPEN、メッセージ、切断時の解放まで
 * production と同じ経路で確認する.
 */
@RunWith(AndroidJUnit4::class)
class PeerChannelDataChannelLoopbackTest {
    companion object {
        private const val TAG = "PeerChannelDataChannelLoopbackTest"
        private const val TIMEOUT_SECONDS = 15L
        private const val SHUTDOWN_NOW_TIMEOUT_SECONDS = 2L
        private const val DATA_CHANNEL_LABEL = "loopback"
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
        assertEquals("受信した DataChannel のラベルが一致すること", DATA_CHANNEL_LABEL, receivedChannel.label())
        awaitDataChannelOpen(offererDataChannel)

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

    private fun executorOf(peer: PeerChannelImpl): ExecutorService {
        val field = PeerChannelImpl::class.java.getDeclaredField("executor")
        field.isAccessible = true
        return field.get(peer) as ExecutorService
    }

    private fun peerConnectionOf(peer: PeerChannelImpl): PeerConnection {
        val field = PeerChannelImpl::class.java.getDeclaredField("conn")
        field.isAccessible = true
        return checkNotNull(field.get(peer) as? PeerConnection) {
            "PeerChannelImpl の PeerConnection が初期化されていません"
        }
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
