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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * 実 libwebrtc の DataChannel を使った PeerChannelImpl のライフサイクルテスト.
 *
 * 受信登録と切断時の回収、closing 中の到着、closeInternal の二重呼び出し、
 * 登録と回収の同時実行を、ネイティブライブラリを初期化した androidTest で確認する.
 */
@RunWith(AndroidJUnit4::class)
class PeerChannelDataChannelLifecycleTest {
    companion object {
        private const val TAG = "PeerChannelDataChannelLifecycleTest"
        private const val TIMEOUT_SECONDS = 10L
        private const val SHUTDOWN_NOW_TIMEOUT_SECONDS = 2L
        private const val RACE_ITERATIONS = 20
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var factory: PeerConnectionFactory? = null
    private var connection: PeerConnection? = null
    private val dataChannels = mutableListOf<DataChannel>()
    private val peerChannels = mutableListOf<PeerChannelImpl>()

    @Before
    fun setUp() {
        assumeTrue(Build.SUPPORTED_ABIS.any { it == "arm64-v8a" })
        Log.d(TAG, "setUp: PeerConnectionFactory を初期化します")
        PeerChannelImpl.initializeIfNeeded(context, false)
        val createdFactory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        factory = createdFactory
        connection =
            checkNotNull(
                createdFactory.createPeerConnection(
                    PeerConnection.RTCConfiguration(emptyList()),
                    TestPeerConnectionObserver(),
                ),
            ) {
                "PeerConnection の生成に失敗しました"
            }
    }

    @After
    fun tearDown() {
        Log.d(TAG, "tearDown: PeerConnection と PeerConnectionFactory を解放します")
        val failures = mutableListOf<Throwable>()
        try {
            for (peer in peerChannels) {
                try {
                    peer.disconnect(SoraDisconnectReason.NO_ERROR)
                } catch (t: Throwable) {
                    failures += t
                }
                try {
                    if (!awaitExecutorTerminated(peer)) {
                        failures +=
                            AssertionError(
                                "PeerChannelImpl の解放処理が ${TIMEOUT_SECONDS} 秒以内に完了しませんでした",
                            )
                        val executor = executorOf(peer)
                        try {
                            executor.shutdownNow()
                        } catch (t: Throwable) {
                            failures += t
                        }
                        try {
                            if (!executor.awaitTermination(SHUTDOWN_NOW_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                                failures +=
                                    AssertionError(
                                        "shutdownNow 後も PeerChannelImpl の executor が終了しませんでした",
                                    )
                            }
                        } catch (t: Throwable) {
                            failures += t
                        }
                    }
                } catch (t: Throwable) {
                    failures += t
                }
            }
            peerChannels.clear()
        } finally {
            for (dataChannel in dataChannels) {
                try {
                    if (!isDisposed(dataChannel)) {
                        dataChannel.dispose()
                    }
                } catch (t: Throwable) {
                    failures += t
                }
            }
            dataChannels.clear()
            try {
                connection?.dispose()
            } catch (t: Throwable) {
                failures += t
            }
            connection = null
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

    /**
     * handleIncomingDataChannel() で登録した DataChannel が、切断時の回収で解放されることを確認する.
     */
    @Test
    fun `登録したDataChannelが切断時に解放されること`() {
        Log.d(TAG, "テスト開始: 登録した DataChannel が切断時に解放されることを確認します")
        val disconnectEntered = CountDownLatch(1)
        val listener = RecordingListener(disconnectEntered = disconnectEntered)
        val peer = createPeerChannel(listener)
        val dataChannel = createDataChannel("registered")

        peer.handleIncomingDataChannel(dataChannel)
        assertTrue("DataChannel が回収対象に登録されていること", receivedDataChannelsOf(peer).contains(dataChannel))
        assertFalse("登録直後はまだ解放されていないこと", isDisposed(dataChannel))

        peer.disconnect(SoraDisconnectReason.NO_ERROR)
        assertTrue(
            "切断時の onDisconnect が呼ばれること",
            disconnectEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
        awaitDisposed(dataChannel)
        assertEquals("onDisconnect は 1 回だけ呼ばれること", 1, listener.disconnectCount.get())
        Log.d(TAG, "テスト完了: 登録した DataChannel が切断時に解放されました")
    }

    /**
     * closeInternal が closing を立てた後、接続を破棄する前に到着した DataChannel が
     * 登録されずに即座に解放されることを確認する.
     */
    @Test
    fun `closing中に到着したDataChannelが即座に解放されること`() {
        Log.d(TAG, "テスト開始: closing 中に到着した DataChannel が解放されることを確認します")
        val disconnectEntered = CountDownLatch(1)
        val disconnectRelease = CountDownLatch(1)
        val listener = RecordingListener(disconnectEntered, disconnectRelease)
        val peer = createPeerChannel(listener)
        val registeredChannel = createDataChannel("registered-before-close")
        val lateChannel = createDataChannel("arrived-while-closing")

        peer.handleIncomingDataChannel(registeredChannel)
        assertTrue(
            "回収対象の DataChannel が登録されていること",
            receivedDataChannelsOf(peer).contains(registeredChannel),
        )

        // onDisconnect は closing を立て、回収対象を抜き出した後に呼ばれる.
        // ここで closeInternal を止めたまま新しい DataChannel を渡すと、closing 中の到着を再現できる.
        try {
            peer.disconnect(SoraDisconnectReason.NO_ERROR)
            assertTrue(
                "closeInternal が onDisconnect まで進むこと",
                disconnectEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
            )
            peer.handleIncomingDataChannel(lateChannel)
            assertFalse(
                "closing 中に到着した DataChannel が回収対象に登録されないこと",
                receivedDataChannelsOf(peer).contains(lateChannel),
            )
            assertTrue("closing 中に到着した DataChannel が即座に解放されること", isDisposed(lateChannel))
        } finally {
            disconnectRelease.countDown()
        }

        awaitDisposed(registeredChannel)
        assertEquals("onDisconnect は 1 回だけ呼ばれること", 1, listener.disconnectCount.get())
        assertFalse("onDisconnect がタイムアウトしていないこと", listener.disconnectWaitTimedOut.get())
        Log.d(TAG, "テスト完了: closing 中に到着した DataChannel が解放されました")
    }

    /**
     * closeInternal を続けて 2 回呼んでも、onDisconnect が 1 回だけ呼ばれ、DataChannel が解放されることを確認する.
     */
    @Test
    fun `closeInternalを二重に呼んでもonDisconnectは1回だけ呼ばれること`() {
        Log.d(TAG, "テスト開始: closeInternal の二重呼び出しを確認します")
        val listener = RecordingListener()
        val peer = createPeerChannel(listener)
        val dataChannel = createDataChannel("double-close")

        peer.handleIncomingDataChannel(dataChannel)
        peer.closeInternal(SoraDisconnectReason.NO_ERROR)
        assertTrue("1 回目の closeInternal で DataChannel が解放されること", isDisposed(dataChannel))

        // closing は最初の呼び出しで立っているため、2 回目は先頭のガードで return する.
        peer.closeInternal(SoraDisconnectReason.NO_ERROR)
        assertEquals("onDisconnect は 1 回だけ呼ばれること", 1, listener.disconnectCount.get())
        Log.d(TAG, "テスト完了: closeInternal を二重に呼んでも解放処理は 1 回でした")
    }

    /**
     * 受信登録と closeInternal を同時に開始しても例外なく完了し、最終的に DataChannel が
     * dispose されることを確認する.
     */
    @Test
    fun `DataChannelの登録と回収を同時に実行しても例外なく解放されること`() {
        Log.d(TAG, "テスト開始: DataChannel の登録と回収の競合を確認します")
        repeat(RACE_ITERATIONS) { index ->
            val listener = RecordingListener()
            val peer = createPeerChannel(listener)
            val dataChannel = createDataChannel("race-$index")
            val start = CountDownLatch(1)
            val finished = CountDownLatch(2)
            val failures = Collections.synchronizedList(mutableListOf<Throwable>())

            val registerThread =
                thread(isDaemon = true, name = "register-$index") {
                    start.await()
                    try {
                        peer.handleIncomingDataChannel(dataChannel)
                    } catch (t: Throwable) {
                        failures += t
                    } finally {
                        finished.countDown()
                    }
                }
            val closeThread =
                thread(isDaemon = true, name = "close-$index") {
                    start.await()
                    try {
                        peer.closeInternal(SoraDisconnectReason.NO_ERROR)
                    } catch (t: Throwable) {
                        failures += t
                    } finally {
                        finished.countDown()
                    }
                }

            start.countDown()
            val completed = finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            try {
                assertTrue(
                    "登録と回収が ${TIMEOUT_SECONDS} 秒以内に終了すること (index=$index)",
                    completed,
                )
            } finally {
                registerThread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
                closeThread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
            }
            assertFalse("登録スレッドが終了していること (index=$index)", registerThread.isAlive)
            assertFalse("回収スレッドが終了していること (index=$index)", closeThread.isAlive)
            assertTrue("登録と回収のスレッドが例外なく終了すること: ${failures.toList()}", failures.isEmpty())
            assertTrue("登録と回収の競合後も DataChannel が解放されていること (index=$index)", isDisposed(dataChannel))
            assertEquals("onDisconnect は 1 回だけ呼ばれること", 1, listener.disconnectCount.get())
        }
        Log.d(TAG, "テスト完了: 登録と回収を競合させても DataChannel が解放されました")
    }

    /**
     * onDisconnect が例外を投げても、回収済みの DataChannel が解放されることを確認する.
     */
    @Test
    fun `onDisconnectが例外を投げてもDataChannelを解放すること`() {
        Log.d(TAG, "テスト開始: onDisconnect の例外時にも DataChannel が解放されることを確認します")
        val failure = IllegalStateException("切断通知で例外が発生しました")
        val listener = RecordingListener(disconnectException = failure)
        val peer = createPeerChannel(listener)
        val dataChannel = createDataChannel("disconnect-throws")

        peer.handleIncomingDataChannel(dataChannel)
        val thrown = runCatching { peer.closeInternal(SoraDisconnectReason.NO_ERROR) }.exceptionOrNull()
        assertSame("onDisconnect 例外が伝播すること", failure, thrown)
        assertTrue("例外後も DataChannel が解放されること", isDisposed(dataChannel))
        assertEquals("onDisconnect は 1 回だけ呼ばれること", 1, listener.disconnectCount.get())
        assertTrue(
            "例外後も解放処理の最後まで進み executor が終了していること",
            awaitExecutorTerminated(peer),
        )
        Log.d(TAG, "テスト完了: onDisconnect の例外時にも DataChannel が解放されました")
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
            peerChannels += it
        }
    }

    private fun createDataChannel(label: String): DataChannel =
        checkNotNull(connection?.createDataChannel(label, DataChannel.Init())) {
            "DataChannel の生成に失敗しました: label=$label"
        }.also {
            dataChannels += it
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

    // dispose 済みの DataChannel は状態を取得しようとすると IllegalStateException を投げる.
    private fun isDisposed(dataChannel: DataChannel): Boolean =
        try {
            dataChannel.state()
            false
        } catch (e: IllegalStateException) {
            true
        }

    private fun receivedDataChannelsOf(peer: PeerChannelImpl): Collection<*> {
        val field = PeerChannelImpl::class.java.getDeclaredField("receivedDataChannels")
        field.isAccessible = true
        return field.get(peer) as Collection<*>
    }

    private fun executorOf(peer: PeerChannelImpl): ExecutorService {
        val field = PeerChannelImpl::class.java.getDeclaredField("executor")
        field.isAccessible = true
        return field.get(peer) as ExecutorService
    }

    // closeInternal() が終わって executor が終了するまで待つ.
    private fun awaitExecutorTerminated(peer: PeerChannelImpl): Boolean {
        val executor = executorOf(peer)
        return try {
            executor.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    // closeInternal が onDisconnect まで進んだことを検知し、必要に応じてその場で停止する.
    private class RecordingListener(
        private val disconnectEntered: CountDownLatch? = null,
        private val disconnectRelease: CountDownLatch? = null,
        private val disconnectException: RuntimeException? = null,
    ) : PeerChannel.Listener {
        val disconnectCount = AtomicInteger()
        val disconnectWaitTimedOut = AtomicBoolean()

        override fun onDisconnect(disconnectReason: SoraDisconnectReason?) {
            disconnectCount.incrementAndGet()
            disconnectEntered?.countDown()
            disconnectException?.let { throw it }
            val release = disconnectRelease ?: return
            if (!release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                disconnectWaitTimedOut.set(true)
            }
        }

        override fun onRemoveRemoteStream(label: String) = Unit

        override fun onAddRemoteStream(ms: MediaStream) = Unit

        override fun onAddLocalStream(ms: MediaStream) = Unit

        override fun onLocalIceCandidateFound(candidate: IceCandidate) = Unit

        override fun onConnect() = Unit

        override fun onDataChannelOpen(
            label: String,
            dataChannel: DataChannel,
        ) = Unit

        override fun onDataChannelMessage(
            label: String,
            dataChannel: DataChannel,
            dataChannelBuffer: DataChannel.Buffer,
        ) = Unit

        override fun onDataChannelClosed(
            label: String,
            dataChannel: DataChannel,
        ) = Unit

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

    // DataChannel の生成だけに使う PeerConnection の通知は使わない.
    private class TestPeerConnectionObserver : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit

        override fun onIceCandidate(candidate: IceCandidate?) = Unit

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit

        override fun onDataChannel(dataChannel: DataChannel) = Unit

        override fun onRenegotiationNeeded() = Unit
    }
}
