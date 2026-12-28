package jp.shiguredo.sora.sdk.channel

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import jp.shiguredo.sora.sdk.channel.option.SoraMediaOption
import jp.shiguredo.sora.sdk.channel.rpc.SoraRpcErrorReason
import jp.shiguredo.sora.sdk.channel.rpc.SoraRpcException
import jp.shiguredo.sora.sdk.channel.rtc.PeerChannel
import jp.shiguredo.sora.sdk.channel.rtc.PeerChannelImpl
import jp.shiguredo.sora.sdk.channel.rtc.PeerNetworkConfig
import jp.shiguredo.sora.sdk.error.SoraMessagingError
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// DataChannel の状態管理を検証する.
// onDataChannelOpen は libwebrtc の DataChannel オブザーバから呼ばれる private な実装であり、
// 実サーバや実機を使わないと通常は到達できない.
// ただし org.webrtc.DataChannel にはネイティブポインターを受け取る public なコンストラクターがあり、
// JNI に触れずにインスタンスを生成できるため、Robolectric 上で状態遷移だけを検証できる.
//
// DataChannel(0L) はネイティブポインターを持たないプレースホルダーであり, disposed 時の
// state() の例外を stateOrNull() 経由で再現できる. ここでは登録・通知の bookkeeping と
// disposed 時のエラー値への変換を検証し, 実際の送受信の挙動は実 libwebrtc を使うテストで担保する.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SoraMediaChannelDataChannelStateTest {
    private val appContext: Context = ApplicationProvider.getApplicationContext()

    // 通知されたイベントを発生順に記録する Listener.
    // 必要なコールバックだけを実装し、モックライブラリは使わない.
    private class RecordingListener : SoraMediaChannel.Listener {
        val events: MutableList<String> = mutableListOf()

        // onDataChannelOpened を通知した時点の onDataChannelNotified の値.
        // 最後のメッセージング用ラベルの通知時点で送信可能になっているかを確認するために記録する.
        var notifiedAtOpened: Boolean? = null

        override fun onDataChannelOpened(
            mediaChannel: SoraMediaChannel,
            label: String,
        ) {
            events.add("opened:$label")
            notifiedAtOpened = readField(mediaChannel, "onDataChannelNotified") as Boolean
        }

        override fun onDataChannel(
            mediaChannel: SoraMediaChannel,
            dataChannels: List<Map<String, Any>>?,
        ) {
            events.add("available")
        }
    }

    // デフォルト値で SoraMediaChannel を生成するヘルパー
    private fun createChannel(listener: SoraMediaChannel.Listener): SoraMediaChannel =
        SoraMediaChannel(
            context = appContext,
            signalingEndpoint = "wss://sora.example.com/signaling",
            channelId = "sora",
            mediaOption = SoraMediaOption(),
            listener = listener,
        )

    // libwebrtc のコールバックを模して onDataChannelOpen を呼び出す.
    // peerListener は private なためリフレクションで取得する.
    private fun peerListenerOf(channel: SoraMediaChannel): PeerChannel.Listener = readField(channel, "peerListener") as PeerChannel.Listener

    // 切断処理が始まった後に届いた OPEN 通知は状態を更新しないこと.
    // 切断済みの PeerConnection に属する DataChannel を登録し直さないための前提となる.
    @Test
    fun `closing のときに届いた OPEN 通知は状態を更新しないこと`() {
        val listener = RecordingListener()
        val channel = createChannel(listener)
        writeField(channel, "closing", true)

        peerListenerOf(channel).onDataChannelOpen("#messaging", DataChannel(0L))

        @Suppress("UNCHECKED_CAST")
        val dataChannels = readField(channel, "dataChannels") as Map<String, DataChannel>

        @Suppress("UNCHECKED_CAST")
        val openedMessagingLabels = readField(channel, "openedMessagingLabels") as Set<String>

        @Suppress("UNCHECKED_CAST")
        val openedDataChannelLabels = readField(channel, "openedDataChannelLabels") as Set<String>

        // マップにもラベル集合にも登録されていないこと
        assertEquals(0, dataChannels.size)
        assertEquals(0, openedMessagingLabels.size)
        assertEquals(0, openedDataChannelLabels.size)
        // 送信準備完了フラグも立っていないこと
        assertFalse(readField(channel, "onDataChannelNotified") as Boolean)
        // 利用者への通知も行われていないこと
        assertEquals(emptyList(), listener.events)
    }

    // メッセージング用ラベルがすべて OPEN になったときに,
    // onDataChannelOpened のあとに onDataChannel が一度だけ通知されること.
    @Test
    fun `すべてのメッセージング用ラベルが OPEN になると onDataChannelOpened のあとに onDataChannel が一度だけ通知されること`() {
        val listener = RecordingListener()
        val channel = createChannel(listener)
        // offer メッセージに含まれるメッセージング用ラベルを再現する
        writeField(
            channel,
            "dataChannelsForMessaging",
            listOf(mapOf("label" to "#a"), mapOf("label" to "#b")),
        )
        val peerListener = peerListenerOf(channel)

        // 1 つ目のラベルでは onDataChannelOpened だけが通知されること
        peerListener.onDataChannelOpen("#a", DataChannel(0L))
        assertEquals(listOf("opened:#a"), listener.events)
        // まだすべてのラベルが OPEN になっていないため送信可能になっていないこと
        assertFalse(listener.notifiedAtOpened!!)

        // 最後のラベルでは onDataChannelOpened のあとに onDataChannel が通知されること
        peerListener.onDataChannelOpen("#b", DataChannel(0L))
        assertEquals(listOf("opened:#a", "opened:#b", "available"), listener.events)
        // sendDataChannelMessage は onDataChannelNotified を見て送信可否を決めるため,
        // 最後のラベルの onDataChannelOpened を通知する時点で送信可能になっていることを固定する.
        // このフラグの判定条件を変える場合はこのテストも更新すること.
        assertEquals(true, listener.notifiedAtOpened)

        // 同じラベルが再度 OPEN になっても通知は重複しないこと
        peerListener.onDataChannelOpen("#b", DataChannel(0L))
        peerListener.onDataChannelOpen("#a", DataChannel(0L))
        assertEquals(listOf("opened:#a", "opened:#b", "available"), listener.events)
    }

    // メッセージング用でないラベルが OPEN になっても onDataChannel を通知しないこと
    @Test
    fun `メッセージング用でないラベルが OPEN になっても onDataChannel を通知しないこと`() {
        val listener = RecordingListener()
        val channel = createChannel(listener)
        val peerListener = peerListenerOf(channel)

        // メッセージング用ラベル以外の DataChannel は onDataChannelOpened のみ通知する
        peerListener.onDataChannelOpen("signaling", DataChannel(0L))

        assertEquals(listOf("opened:signaling"), listener.events)
        assertFalse(readField(channel, "onDataChannelNotified") as Boolean)
    }

    // 切断処理の完了後に DataChannel の状態が残らないこと.
    // 完了条件「切断処理の完了後に旧セッションの状態が残らないこと」に対応する.
    @Test
    fun `切断処理の完了後は DataChannel の状態が残らないこと`() {
        val listener = RecordingListener()
        val channel = createChannel(listener)
        // メッセージング用ラベルを 1 つだけ持つ接続を再現する
        writeField(channel, "dataChannelsForMessaging", listOf(mapOf("label" to "#a")))
        val peerListener = peerListenerOf(channel)

        // 接続中の状態を作る
        peerListener.onDataChannelOpen("#a", DataChannel(0L))
        assertEquals(1, (readField(channel, "dataChannels") as Map<*, *>).size)
        assertEquals(true, readField(channel, "onDataChannelNotified"))

        // 未接続でも切断処理は安全に実行できる
        channel.disconnect()

        assertEquals(0, (readField(channel, "dataChannels") as Map<*, *>).size)
        assertEquals(0, (readField(channel, "openedMessagingLabels") as Set<*>).size)
        assertEquals(0, (readField(channel, "openedDataChannelLabels") as Set<*>).size)
        assertFalse(readField(channel, "onDataChannelNotified") as Boolean)

        // 切断後に届いた OPEN 通知でも状態が復活しないこと
        // (closing ガードとリセットの両方が効いていることを同じ経路で確認する)
        peerListener.onDataChannelOpen("#a", DataChannel(0L))
        assertEquals(0, (readField(channel, "dataChannels") as Map<*, *>).size)
        assertEquals(0, (readField(channel, "openedMessagingLabels") as Set<*>).size)
        assertEquals(0, (readField(channel, "openedDataChannelLabels") as Set<*>).size)
        assertFalse(readField(channel, "onDataChannelNotified") as Boolean)
    }

    // dispose 済みの DataChannel へメッセージを送信しても例外を出さず,
    // sendDataChannelMessage の既存のエラー値で返ること.
    // DataChannel(0L) はネイティブポインターが 0 のインスタンスであり,
    // dispose 済みと同じ NativeLifecycleLock の checkNotDisposed() を通る.
    @Test
    fun `dispose 済みの DataChannel への sendDataChannelMessage が INVALID_STATE を返すこと`() {
        val channel = createChannel(RecordingListener())
        writeField(channel, "onDataChannelNotified", true)
        @Suppress("UNCHECKED_CAST")
        val dataChannels = readField(channel, "dataChannels") as MutableMap<String, DataChannel>
        dataChannels["#a"] = DataChannel(0L)

        assertEquals(
            SoraMessagingError.INVALID_STATE,
            channel.sendDataChannelMessage("#a", "hello"),
        )
    }

    // dispose 済みの DataChannel 経由で RPC を呼ぼうとしても IllegalStateException を出さず,
    // SoraRpcException の DATA_CHANNEL_CLOSED を送出すること.
    @Test
    fun `dispose 済みの DataChannel への rpc が DATA_CHANNEL_CLOSED の SoraRpcException を送出すること`() {
        val channel = createChannel(RecordingListener())
        writeField(channel, "rpcEnabled", true)
        writeField(channel, "peer", createPeerChannel())
        @Suppress("UNCHECKED_CAST")
        val dataChannels = readField(channel, "dataChannels") as MutableMap<String, DataChannel>
        dataChannels["rpc"] = DataChannel(0L)

        val exception =
            runBlocking {
                try {
                    channel.rpc("test", null)
                    null
                } catch (e: SoraRpcException) {
                    e
                }
            }

        assertNotNull(exception)
        assertEquals(SoraRpcErrorReason.DATA_CHANNEL_CLOSED, exception.reason)
    }

    // 切断処理と競合しても, closing 中に pending RPC を登録しないこと.
    @Test
    fun `closing 中の rpc は pending を登録せず DATA_CHANNEL_CLOSED を送出すること`() {
        val channel = createChannel(RecordingListener())
        writeField(channel, "closing", true)

        val exception = runCatching { channel.registerPendingRpc(1L) }.exceptionOrNull()

        assertTrue(exception is SoraRpcException, "closing 中は SoraRpcException になること")
        assertEquals(SoraRpcErrorReason.DATA_CHANNEL_CLOSED, (exception as SoraRpcException).reason)
        assertTrue((readField(channel, "rpcPendingResponses") as Map<*, *>).isEmpty(), "pending が登録されないこと")
    }

    // RPC が無効な状態で pending を登録しようとしても, NOT_AVAILABLE で失敗すること.
    @Test
    fun `RPC 無効時は pending を登録せず NOT_AVAILABLE を送出すること`() {
        val channel = createChannel(RecordingListener())

        val exception = runCatching { channel.registerPendingRpc(2L) }.exceptionOrNull()

        assertTrue(exception is SoraRpcException, "RPC 無効時は SoraRpcException になること")
        assertEquals(SoraRpcErrorReason.NOT_AVAILABLE, (exception as SoraRpcException).reason)
        assertTrue((readField(channel, "rpcPendingResponses") as Map<*, *>).isEmpty(), "pending が登録されないこと")
    }

    // pending を登録した後の切断で、待機側が TIMEOUT ではなく切断理由で完了すること.
    @Test
    fun `pending RPC 登録後に切断すると DATA_CHANNEL_CLOSED で完了すること`() {
        val channel = createChannel(RecordingListener())
        writeField(channel, "rpcEnabled", true)
        val deferred = channel.registerPendingRpc(3L)
        assertEquals(
            1,
            (readField(channel, "rpcPendingResponses") as Map<*, *>).size,
            "pending が登録されていること",
        )

        channel.disconnect()

        val failure =
            runBlocking {
                runCatching { deferred.await() }.exceptionOrNull()
            }
        assertTrue(failure is SoraRpcException, "待機側が SoraRpcException で完了すること")
        assertEquals(SoraRpcErrorReason.DATA_CHANNEL_CLOSED, (failure as SoraRpcException).reason)
        assertTrue(
            (readField(channel, "rpcPendingResponses") as Map<*, *>).isEmpty(),
            "切断後に pending が残らないこと",
        )
    }

    @Test
    fun `RPC の送信失敗理由が dispose と送信失敗で正しく分かれること`() {
        val channel = createChannel(RecordingListener())

        assertEquals(
            SoraRpcErrorReason.DATA_CHANNEL_CLOSED,
            channel.rpcSendFailureReason(null, DataChannel.State.OPEN),
        )
        assertEquals(
            SoraRpcErrorReason.DATA_CHANNEL_CLOSED,
            channel.rpcSendFailureReason(false, DataChannel.State.CLOSED),
        )
        assertEquals(
            SoraRpcErrorReason.SEND_FAILED,
            channel.rpcSendFailureReason(false, DataChannel.State.OPEN),
        )
        assertEquals(
            SoraRpcErrorReason.DATA_CHANNEL_CLOSED,
            channel.rpcSendFailureReason(false, DataChannel.State.CONNECTING),
        )
        assertEquals(
            SoraRpcErrorReason.DATA_CHANNEL_CLOSED,
            channel.rpcSendFailureReason(false, DataChannel.State.CLOSING),
        )
    }

    @Test
    fun `メッセージ送信結果が成功と失敗と dispose に分かれること`() {
        val channel = createChannel(RecordingListener())

        assertEquals(SoraMessagingError.OK, channel.dataChannelMessageError(true, DataChannel.State.OPEN))
        assertEquals(SoraMessagingError.OK, channel.dataChannelMessageError(true, DataChannel.State.CLOSED))
        assertEquals(SoraMessagingError.SEND_FAILED, channel.dataChannelMessageError(false, DataChannel.State.OPEN))
        assertEquals(SoraMessagingError.INVALID_STATE, channel.dataChannelMessageError(false, DataChannel.State.CLOSED))
        assertEquals(SoraMessagingError.INVALID_STATE, channel.dataChannelMessageError(false, DataChannel.State.CONNECTING))
        assertEquals(SoraMessagingError.INVALID_STATE, channel.dataChannelMessageError(false, DataChannel.State.CLOSING))
        assertEquals(SoraMessagingError.INVALID_STATE, channel.dataChannelMessageError(null, DataChannel.State.OPEN))
    }

    // state 確認を通った後のメッセージ送信処理が, dispose 済み DataChannel を同じエラー値に変換すること.
    @Test
    fun `事前確認後のメッセージ送信で dispose 済み DataChannel に触れても INVALID_STATE を返すこと`() {
        val channel = createChannel(RecordingListener())
        val peer = createPeerChannel()

        val result =
            channel.sendDataChannelMessageBuffer(
                "#a",
                DataChannel(0L),
                peer,
                ByteBuffer.wrap(byteArrayOf(1)),
            )

        assertEquals(SoraMessagingError.INVALID_STATE, result)
    }

    // state 確認を通った後の RPC 送信処理が, dispose 済み DataChannel で pending を残さず失敗すること.
    @Test
    fun `事前確認後の RPC 送信で dispose 済み DataChannel に触れても pending を残さないこと`() {
        val channel = createChannel(RecordingListener())
        writeField(channel, "rpcEnabled", true)

        val exception =
            runCatching {
                channel.sendRpcRequestBuffer(
                    7L,
                    DataChannel(0L),
                    ByteBuffer.wrap(byteArrayOf(1)),
                )
            }.exceptionOrNull()

        assertTrue(exception is SoraRpcException, "RPC は SoraRpcException で失敗すること")
        assertEquals(SoraRpcErrorReason.DATA_CHANNEL_CLOSED, (exception as SoraRpcException).reason)
        assertTrue(
            (readField(channel, "rpcPendingResponses") as Map<*, *>).isEmpty(),
            "pending が残らないこと",
        )
    }

    // タイムアウトを取った側が pending を削除し、TIMEOUT の SoraRpcException を送出すること.
    @Test
    fun `RPC 応答がタイムアウトすると pending を削除して TIMEOUT を送出すること`() {
        val channel = createChannel(RecordingListener())
        writeField(channel, "rpcEnabled", true)
        val deferred = channel.registerPendingRpc(8L)

        val exception =
            runCatching {
                runBlocking {
                    channel.awaitRpcResponse(8L, deferred, 10L)
                }
            }.exceptionOrNull()

        assertTrue(exception is SoraRpcException, "TIMEOUT の SoraRpcException になること")
        assertEquals(SoraRpcErrorReason.TIMEOUT, (exception as SoraRpcException).reason)
        assertTrue(deferred.isCompleted, "タイムアウト時に Deferred も完了すること")
        assertTrue(
            (readField(channel, "rpcPendingResponses") as Map<*, *>).isEmpty(),
            "タイムアウト後に pending が残らないこと",
        )
    }

    // タイムアウト処理で別の所有者が pending を削除済みなら、TIMEOUT にせずその完了結果を受け取ること.
    @Test
    fun `タイムアウト処理で別の所有者が pending を削除済みなら完了した Deferred の結果を受け取ること`() {
        val channel = createChannel(RecordingListener())
        writeField(channel, "rpcEnabled", true)
        val deferred = channel.registerPendingRpc(9L)

        @Suppress("UNCHECKED_CAST")
        val pending = readField(channel, "rpcPendingResponses") as MutableMap<Long, Any?>
        pending.remove(9L)
        deferred.completeExceptionally(
            SoraRpcException(
                SoraRpcErrorReason.DATA_CHANNEL_CLOSED,
                SoraRpcErrorReason.DATA_CHANNEL_CLOSED.message,
            ),
        )

        val exception =
            runCatching {
                runBlocking {
                    channel.handleRpcTimeout(9L, deferred)
                }
            }.exceptionOrNull()

        assertTrue(exception is SoraRpcException, "所有者が完了した SoraRpcException になること")
        assertEquals(SoraRpcErrorReason.DATA_CHANNEL_CLOSED, (exception as SoraRpcException).reason)
    }

    // 呼び出し元のキャンセル時も pending と待機中の Deferred を解放すること.
    @Test
    fun `RPC 待機がキャンセルされると pending を削除して Deferred をキャンセルすること`() {
        runBlocking {
            val channel = createChannel(RecordingListener())
            writeField(channel, "rpcEnabled", true)
            val deferred = channel.registerPendingRpc(10L)

            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    channel.awaitRpcResponse(10L, deferred, 60000L)
                }
            job.cancelAndJoin()

            assertTrue(
                (readField(channel, "rpcPendingResponses") as Map<*, *>).isEmpty(),
                "キャンセル後に pending が残らないこと",
            )
            assertTrue(deferred.isCancelled, "待機中の Deferred がキャンセルされること")
        }
    }

    // PeerChannelImpl を未接続のまま生成する.
    // rpc() が peer の存在を確認するため, dispose 済み DataChannel のエラー経路を検証するには
    // PeerChannelImpl が必要になる.
    private fun createPeerChannel(): PeerChannelImpl {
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
            appContext = appContext,
            networkConfig = networkConfig,
            mediaOption = mediaOption,
            insecure = false,
            listener = null,
        )
    }

    companion object {
        // リフレクションで private フィールドの値を読み取る
        private fun readField(
            target: Any,
            name: String,
        ): Any? {
            val field = target.javaClass.getDeclaredField(name)
            field.isAccessible = true
            return field.get(target)
        }

        // リフレクションで private フィールドの値を書き換える.
        // 切断処理の開始や offer メッセージの内容など、外部から直接作れない状態を再現するために使う.
        private fun writeField(
            target: Any,
            name: String,
            value: Any?,
        ) {
            val field = target.javaClass.getDeclaredField(name)
            field.isAccessible = true
            field.set(target, value)
        }
    }
}
