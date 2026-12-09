package jp.shiguredo.sora.sdk.channel.rtc

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.shiguredo.sora.sdk.channel.option.SoraMediaOption.SoraVideoFit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.JavaI420Buffer
import org.webrtc.PeerConnectionFactory
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 実 JavaI420Buffer と実 VideoSource を使った [CameraVideoFit] の画素変換テスト.
 *
 * JVM の unit test では libwebrtc の native library を利用できないため、このクラスは androidTest に置く.
 * モックやスタブは使わず、実際のバッファと VideoSource / VideoTrack / VideoSink を使う.
 */
@RunWith(AndroidJUnit4::class)
class CameraVideoFitConversionTest {
    companion object {
        private const val TAG = "CameraVideoFitConversionTest"
        private const val TIMEOUT_SECONDS = 5L
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var factory: PeerConnectionFactory? = null

    @Before
    fun setUp() {
        assumeTrue(Build.SUPPORTED_ABIS.any { it == "arm64-v8a" })
        Log.d(TAG, "setUp: PeerConnectionFactory を初期化します")
        PeerChannelImpl.initializeIfNeeded(context, false)
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    @After
    fun tearDown() {
        Log.d(TAG, "tearDown: PeerConnectionFactory を解放します")
        factory?.dispose()
    }

    @Test
    fun `余白を黒で塗って中央に映像を配置すること`() {
        Log.d(TAG, "contain の画素変換を開始します")
        val input = createFrame(width = 4, height = 2, rotation = 0, y = 100, u = 50, v = 150)
        val output =
            checkNotNull(
                CameraVideoFit.convert(
                    input,
                    SoraVideoFit(width = 4, height = 8, mode = SoraVideoFit.FitMode.CONTAIN),
                ),
            ) { "contain の変換結果が null です" }
        try {
            assertEquals(4, output.buffer.width)
            assertEquals(8, output.buffer.height)
            assertEquals(0, output.rotation)
            // 入力 4x2 を 4x8 へ contain すると、フィットサイズは 4x2、中央位置は y=2 になる
            assertEquals(16, yPixel(output, 0, 0))
            assertEquals(16, yPixel(output, 0, 1))
            assertEquals(100, yPixel(output, 0, 2))
            assertEquals(100, yPixel(output, 0, 3))
            assertEquals(16, yPixel(output, 0, 7))
            assertEquals(128, uPixel(output, 0, 0))
            assertEquals(50, uPixel(output, 0, 2))
            assertEquals(128, vPixel(output, 0, 0))
            assertEquals(150, vPixel(output, 0, 2))
        } finally {
            output.release()
            input.release()
        }
    }

    @Test
    fun `回転九十度の表示向きで余白を塗ること`() {
        Log.d(TAG, "回転 90 度の contain 変換を開始します")
        val input = createFrame(width = 4, height = 2, rotation = 90, y = 100, u = 50, v = 150)
        val output =
            checkNotNull(
                CameraVideoFit.convert(
                    input,
                    SoraVideoFit(width = 4, height = 4, mode = SoraVideoFit.FitMode.CONTAIN),
                ),
            ) { "回転 contain の変換結果が null です" }
        try {
            // buffer 4x2、rotation 90 の表示サイズは 2x4、出力 4x4 では右側に余白が入る
            assertEquals(4, output.buffer.width)
            assertEquals(4, output.buffer.height)
            assertEquals(0, output.rotation)
            assertEquals(100, yPixel(output, 0, 0))
            assertEquals(16, yPixel(output, 3, 0))
            assertEquals(50, uPixel(output, 0, 0))
            assertEquals(128, uPixel(output, 3, 0))
            assertEquals(150, vPixel(output, 0, 0))
            assertEquals(128, vPixel(output, 3, 0))
        } finally {
            output.release()
            input.release()
        }
    }

    @Test
    fun `回転ゼロ度から二百七十度で画素の向きを維持すること`() {
        Log.d(TAG, "回転ごとの contain の画素を検証します")
        val sourceRows =
            arrayOf(
                intArrayOf(10, 20, 30, 40),
                intArrayOf(50, 60, 70, 80),
            )
        assertContainPattern(
            rotation = 0,
            sourceRows = sourceRows,
            expectedRows =
                arrayOf(
                    intArrayOf(10, 20, 30, 40),
                    intArrayOf(50, 60, 70, 80),
                ),
            videoLeft = 0,
            videoTop = 0,
            blackX = 0,
            blackY = 2,
        )
        assertContainPattern(
            rotation = 90,
            sourceRows = sourceRows,
            expectedRows =
                arrayOf(
                    intArrayOf(50, 10),
                    intArrayOf(60, 20),
                    intArrayOf(70, 30),
                    intArrayOf(80, 40),
                ),
            videoLeft = 0,
            videoTop = 0,
            blackX = 2,
            blackY = 0,
        )
        assertContainPattern(
            rotation = 180,
            sourceRows = sourceRows,
            expectedRows =
                arrayOf(
                    intArrayOf(80, 70, 60, 50),
                    intArrayOf(40, 30, 20, 10),
                ),
            videoLeft = 0,
            videoTop = 0,
            blackX = 0,
            blackY = 2,
        )
        assertContainPattern(
            rotation = 270,
            sourceRows = sourceRows,
            expectedRows =
                arrayOf(
                    intArrayOf(40, 80),
                    intArrayOf(30, 70),
                    intArrayOf(20, 60),
                    intArrayOf(10, 50),
                ),
            videoLeft = 0,
            videoTop = 0,
            blackX = 2,
            blackY = 0,
        )
    }

    @Test
    fun `パディングされたプレーンのストライドでも映像を収めること`() {
        Log.d(TAG, "パディングされたストライドの contain 変換を開始します")
        val input = createPaddedFrame(width = 6, height = 4, stride = 8, y = 100, u = 50, v = 150)
        val output =
            checkNotNull(
                CameraVideoFit.convert(
                    input,
                    SoraVideoFit(width = 6, height = 8, mode = SoraVideoFit.FitMode.CONTAIN),
                ),
            ) { "パディングされたストライドの contain 変換結果が null です" }
        try {
            assertEquals(6, output.buffer.width)
            assertEquals(8, output.buffer.height)
            assertEquals(0, output.rotation)
            // 映像は y=2..5、上下の余白は黒になる
            assertEquals(16, yPixel(output, 0, 0))
            assertEquals(16, yPixel(output, 0, 1))
            assertEquals(100, yPixel(output, 0, 2))
            assertEquals(100, yPixel(output, 5, 2))
            assertEquals(100, yPixel(output, 0, 5))
            assertEquals(16, yPixel(output, 0, 6))
            assertEquals(16, yPixel(output, 0, 7))
            // 色差は 2 画素単位なので、映像部分は U / V の y=1..2 に入る
            assertEquals(128, uPixel(output, 0, 0))
            assertEquals(50, uPixel(output, 0, 2))
            assertEquals(50, uPixel(output, 4, 2))
            assertEquals(50, uPixel(output, 0, 4))
            assertEquals(128, uPixel(output, 0, 6))
            assertEquals(128, vPixel(output, 0, 0))
            assertEquals(150, vPixel(output, 0, 2))
            assertEquals(150, vPixel(output, 4, 2))
            assertEquals(150, vPixel(output, 0, 4))
            assertEquals(128, vPixel(output, 0, 6))
        } finally {
            output.release()
            input.release()
        }
    }

    @Test
    fun `パディングされた色差プレーンのストライドでも映像を収めること`() {
        Log.d(TAG, "パディングされた色差プレーンの contain 変換を開始します")
        val input = createPaddedFrame(width = 8, height = 4, stride = 8, y = 100, u = 50, v = 150)
        val output =
            checkNotNull(
                CameraVideoFit.convert(
                    input,
                    SoraVideoFit(width = 8, height = 8, mode = SoraVideoFit.FitMode.CONTAIN),
                ),
            ) { "パディングされた色差プレーンの contain 変換結果が null です" }
        try {
            assertEquals(8, output.buffer.width)
            assertEquals(8, output.buffer.height)
            assertEquals(0, output.rotation)
            // Y はパディングなし、U / V だけがパディングされたストライドのケース
            assertEquals(16, yPixel(output, 0, 0))
            assertEquals(100, yPixel(output, 0, 2))
            assertEquals(100, yPixel(output, 7, 2))
            assertEquals(100, yPixel(output, 0, 5))
            assertEquals(16, yPixel(output, 0, 6))
            assertEquals(128, uPixel(output, 0, 0))
            assertEquals(50, uPixel(output, 0, 2))
            assertEquals(50, uPixel(output, 6, 2))
            assertEquals(50, uPixel(output, 0, 4))
            assertEquals(128, uPixel(output, 0, 6))
            assertEquals(128, vPixel(output, 0, 0))
            assertEquals(150, vPixel(output, 0, 2))
            assertEquals(150, vPixel(output, 6, 2))
            assertEquals(150, vPixel(output, 0, 4))
            assertEquals(128, vPixel(output, 0, 6))
        } finally {
            output.release()
            input.release()
        }
    }

    @Test
    fun `パディングされたフレームの入力は一度だけ解放されること`() {
        Log.d(TAG, "パディングされたフレームの入力解放回数を確認します")
        val releaseCount = AtomicInteger()
        val input =
            createPaddedFrame(
                width = 6,
                height = 4,
                stride = 8,
                y = 100,
                u = 50,
                v = 150,
                releaseCallback = Runnable { releaseCount.incrementAndGet() },
            )
        val output =
            checkNotNull(
                CameraVideoFit.convert(
                    input,
                    SoraVideoFit(width = 6, height = 8, mode = SoraVideoFit.FitMode.CONTAIN),
                ),
            ) { "パディングされたフレームの変換結果が null です" }
        try {
            assertEquals(0, releaseCount.get())
        } finally {
            output.release()
            input.release()
        }
        assertEquals(1, releaseCount.get())
    }

    @Test
    fun `映像を縮小して余白を塗ること`() {
        Log.d(TAG, "縮小を伴う contain の画素変換を開始します")
        val input = createFrame(width = 8, height = 4, rotation = 0, y = 100, u = 50, v = 150)
        val output =
            checkNotNull(
                CameraVideoFit.convert(
                    input,
                    SoraVideoFit(width = 4, height = 8, mode = SoraVideoFit.FitMode.CONTAIN),
                ),
            ) { "縮小 contain の変換結果が null です" }
        try {
            assertEquals(4, output.buffer.width)
            assertEquals(8, output.buffer.height)
            assertEquals(16, yPixel(output, 0, 0))
            assertEquals(100, yPixel(output, 0, 2))
            assertEquals(100, yPixel(output, 3, 3))
            assertEquals(16, yPixel(output, 0, 7))
            assertEquals(128, uPixel(output, 0, 0))
            assertEquals(50, uPixel(output, 0, 2))
            assertEquals(128, vPixel(output, 0, 0))
            assertEquals(150, vPixel(output, 0, 2))
        } finally {
            output.release()
            input.release()
        }
    }

    @Test
    fun `映像を拡大して切り取ること`() {
        Log.d(TAG, "拡大を伴う cover の画素変換を開始します")
        val input = createFrame(width = 8, height = 4, rotation = 0, y = 100, u = 50, v = 150)
        val output =
            checkNotNull(
                CameraVideoFit.convert(
                    input,
                    SoraVideoFit(width = 8, height = 8, mode = SoraVideoFit.FitMode.COVER),
                ),
            ) { "拡大 cover の変換結果が null です" }
        try {
            assertEquals(8, output.buffer.width)
            assertEquals(8, output.buffer.height)
            assertEquals(100, yPixel(output, 0, 0))
            assertEquals(100, yPixel(output, 7, 7))
            assertEquals(50, uPixel(output, 0, 0))
            assertEquals(150, vPixel(output, 0, 0))
        } finally {
            output.release()
            input.release()
        }
    }

    @Test
    fun `中央を切り取って出力サイズに拡大縮小すること`() {
        Log.d(TAG, "cover の画素変換を開始します")
        val input = createHorizontalGradientFrame(width = 8, height = 4)
        val output =
            checkNotNull(
                CameraVideoFit.convert(
                    input,
                    SoraVideoFit(width = 4, height = 4, mode = SoraVideoFit.FitMode.COVER),
                ),
            ) { "cover の変換結果が null です" }
        try {
            assertEquals(4, output.buffer.width)
            assertEquals(4, output.buffer.height)
            assertEquals(0, output.rotation)
            // 入力 8x4 の中央 4x4 を切り取るため、出力の x=0 は入力の x=2 になる
            assertEquals(2, yPixel(output, 0, 0))
            assertEquals(5, yPixel(output, 3, 0))
        } finally {
            output.release()
            input.release()
        }
    }

    @Test
    fun `回転九十度でバッファ座標と表示サイズを入れ替えること`() {
        Log.d(TAG, "回転 90 度の cover 変換を開始します")
        val input = createFrame(width = 4, height = 2, rotation = 90, y = 100, u = 128, v = 128)
        val output =
            checkNotNull(
                CameraVideoFit.convert(
                    input,
                    SoraVideoFit(width = 4, height = 4, mode = SoraVideoFit.FitMode.COVER),
                ),
            ) { "回転 cover の変換結果が null です" }
        try {
            assertEquals(4, output.buffer.width)
            assertEquals(4, output.buffer.height)
            assertEquals(90, output.rotation)
            assertEquals(4, output.rotatedWidth)
            assertEquals(4, output.rotatedHeight)
            assertEquals(100, yPixel(output, 0, 0))
        } finally {
            output.release()
            input.release()
        }
    }

    @Test
    fun `映像を切り取る向きを回転九十度から二百七十度で維持すること`() {
        Log.d(TAG, "非正方形出力の cover 回転を開始します")
        val cases =
            listOf(
                Triple(90, 4, 2),
                Triple(180, 2, 4),
                Triple(270, 4, 2),
            )
        cases.forEach { (rotation, expectedRotatedWidth, expectedRotatedHeight) ->
            val input = createFrame(width = 4, height = 2, rotation = rotation, y = 100, u = 128, v = 128)
            val output =
                checkNotNull(
                    CameraVideoFit.convert(
                        input,
                        SoraVideoFit(
                            width = if (rotation == 180) 2 else 4,
                            height = if (rotation == 180) 4 else 2,
                            mode = SoraVideoFit.FitMode.COVER,
                        ),
                    ),
                ) { "回転 $rotation 度の cover 変換結果が null です" }
            try {
                // 90 / 270 は buffer の幅と高さが入れ替わり、180 はそのままになる
                assertEquals(2, output.buffer.width)
                assertEquals(4, output.buffer.height)
                assertEquals(rotation, output.rotation)
                assertEquals(expectedRotatedWidth, output.rotatedWidth)
                assertEquals(expectedRotatedHeight, output.rotatedHeight)
                assertEquals(100, yPixel(output, 0, 0))
            } finally {
                output.release()
                input.release()
            }
        }
    }

    @Test
    fun `複数フレームの出力バッファが共有されないこと`() {
        Log.d(TAG, "出力バッファの非共有を確認します")
        val firstInput = createFrame(width = 4, height = 2, rotation = 0, y = 10, u = 128, v = 128)
        val secondInput = createFrame(width = 4, height = 2, rotation = 0, y = 20, u = 128, v = 128)
        val first =
            checkNotNull(
                CameraVideoFit.convert(
                    firstInput,
                    SoraVideoFit(width = 4, height = 8, mode = SoraVideoFit.FitMode.CONTAIN),
                ),
            ) { "1 フレーム目の変換結果が null です" }
        val second =
            checkNotNull(
                CameraVideoFit.convert(
                    secondInput,
                    SoraVideoFit(width = 4, height = 8, mode = SoraVideoFit.FitMode.CONTAIN),
                ),
            ) { "2 フレーム目の変換結果が null です" }
        try {
            assertEquals(10, yPixel(first, 0, 2))
            assertEquals(20, yPixel(second, 0, 2))
            // second を変換した後も first の画素が上書きされていないことを確認する
            assertEquals(10, yPixel(first, 0, 2))
        } finally {
            first.release()
            second.release()
            firstInput.release()
            secondInput.release()
        }
    }

    @Test
    fun `フレーム変換ラッパーが変換後のフレームを映像ソースへ渡すこと`() {
        Log.d(TAG, "VideoSource 経由のフレーム変換を開始します")
        val currentFactory = checkNotNull(factory)
        val source: VideoSource = currentFactory.createVideoSource(false)
        val track: VideoTrack = currentFactory.createVideoTrack("camera-video-fit-test", source)
        val latch = CountDownLatch(1)
        val sink = CapturedFrameSink(latch)
        val observer =
            CameraVideoFitCapturerObserver(
                downstream = source.capturerObserver,
                videoFit = SoraVideoFit(width = 4, height = 8, mode = SoraVideoFit.FitMode.CONTAIN),
            )
        try {
            track.setEnabled(true)
            track.addSink(sink)
            observer.onCapturerStarted(true)
            val input = createFrame(width = 4, height = 2, rotation = 0, y = 100, u = 128, v = 128)
            try {
                observer.onFrameCaptured(input)
            } finally {
                input.release()
            }
            assertTrue("VideoSink にフレームが届きませんでした", latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(4, sink.width)
            assertEquals(8, sink.height)
            assertEquals(0, sink.rotation)
            assertEquals(100, sink.y)
        } finally {
            track.removeSink(sink)
            track.dispose()
            source.dispose()
        }
    }

    @Test
    fun `変換が不要なフレームは元のサイズで映像ソースへ渡すこと`() {
        Log.d(TAG, "変換不要フレームのフォールバックを開始します")
        val currentFactory = checkNotNull(factory)
        val source: VideoSource = currentFactory.createVideoSource(false)
        val track: VideoTrack = currentFactory.createVideoTrack("camera-video-fit-fallback-test", source)
        val latch = CountDownLatch(1)
        val sink = CapturedFrameSink(latch)
        val observer =
            CameraVideoFitCapturerObserver(
                downstream = source.capturerObserver,
                videoFit = SoraVideoFit(width = 4, height = 2, mode = SoraVideoFit.FitMode.CONTAIN),
            )
        try {
            track.setEnabled(true)
            track.addSink(sink)
            observer.onCapturerStarted(true)
            val input = createFrame(width = 4, height = 2, rotation = 0, y = 100, u = 128, v = 128)
            try {
                observer.onFrameCaptured(input)
            } finally {
                input.release()
            }
            assertTrue("VideoSink にフォールバックフレームが届きませんでした", latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(4, sink.width)
            assertEquals(2, sink.height)
            assertEquals(0, sink.rotation)
            assertEquals(100, sink.y)
        } finally {
            track.removeSink(sink)
            track.dispose()
            source.dispose()
        }
    }

    @Test
    fun `停止通知が映像ソースの状態へ反映されること`() {
        Log.d(TAG, "停止通知の転送を開始します")
        val currentFactory = checkNotNull(factory)
        val source: VideoSource = currentFactory.createVideoSource(false)
        val observer =
            CameraVideoFitCapturerObserver(
                downstream = source.capturerObserver,
                videoFit = SoraVideoFit(width = 4, height = 8, mode = SoraVideoFit.FitMode.CONTAIN),
            )
        try {
            val runningField =
                VideoSource::class.java.getDeclaredField("isCapturerRunning").apply {
                    isAccessible = true
                }
            observer.onCapturerStarted(true)
            assertTrue(runningField.getBoolean(source))
            observer.onCapturerStopped()
            assertFalse(runningField.getBoolean(source))
        } finally {
            source.dispose()
        }
    }

    /**
     * Y プレーンに指定した行の値を持つ I420 フレームを生成する.
     */
    private fun createYPatternFrame(
        width: Int,
        height: Int,
        rotation: Int,
        rows: Array<IntArray>,
    ): VideoFrame {
        val buffer = JavaI420Buffer.allocate(width, height)
        for (row in 0 until height) {
            for (column in 0 until width) {
                buffer.dataY.put(row * buffer.strideY + column, rows[row][column].toByte())
            }
        }
        fillPlane(buffer.dataU, buffer.strideU, width / 2, height / 2, 128)
        fillPlane(buffer.dataV, buffer.strideV, width / 2, height / 2, 128)
        return VideoFrame(buffer, rotation, System.nanoTime())
    }

    /**
     * contain の変換結果の映像部分と黒余白を検証する.
     *
     * 入力フレームは回転ごとに生成し、入力の rotation と変換結果を対応させる.
     */
    private fun assertContainPattern(
        rotation: Int,
        sourceRows: Array<IntArray>,
        expectedRows: Array<IntArray>,
        videoLeft: Int,
        videoTop: Int,
        blackX: Int,
        blackY: Int,
    ) {
        val input = createYPatternFrame(width = 4, height = 2, rotation = rotation, rows = sourceRows)
        try {
            val output =
                checkNotNull(
                    CameraVideoFit.convert(
                        input,
                        SoraVideoFit(width = 4, height = 4, mode = SoraVideoFit.FitMode.CONTAIN),
                    ),
                ) { "contain の変換結果が null です" }
            try {
                assertEquals(4, output.buffer.width)
                assertEquals(4, output.buffer.height)
                assertEquals(0, output.rotation)
                expectedRows.forEachIndexed { y, row ->
                    row.forEachIndexed { x, expected ->
                        assertEquals(expected, yPixel(output, videoLeft + x, videoTop + y))
                    }
                }
                // 0 / 180 度は下、90 / 270 度は右に余白が入る
                assertEquals(16, yPixel(output, blackX, blackY))
            } finally {
                output.release()
            }
        } finally {
            input.release()
        }
    }

    /**
     * YuvConverter と同じく Y / U / V に同じ stride を持つ I420 フレームを生成する.
     */
    private fun createPaddedFrame(
        width: Int,
        height: Int,
        stride: Int,
        y: Int,
        u: Int,
        v: Int,
        releaseCallback: Runnable = Runnable {},
    ): VideoFrame {
        val chromaWidth = width / 2
        val chromaHeight = height / 2
        val dataY = ByteBuffer.allocateDirect(stride * height)
        val dataU = ByteBuffer.allocateDirect(stride * chromaHeight)
        val dataV = ByteBuffer.allocateDirect(stride * chromaHeight)
        fillPlane(dataY, stride, width, height, y)
        fillPlane(dataU, stride, chromaWidth, chromaHeight, u)
        fillPlane(dataV, stride, chromaWidth, chromaHeight, v)
        val buffer =
            JavaI420Buffer.wrap(
                width,
                height,
                dataY,
                stride,
                dataU,
                stride,
                dataV,
                stride,
                releaseCallback,
            )
        return VideoFrame(buffer, 0, System.nanoTime())
    }

    /**
     * 指定した Y / U / V の値で塗った I420 フレームを生成する.
     */
    private fun createFrame(
        width: Int,
        height: Int,
        rotation: Int,
        y: Int,
        u: Int,
        v: Int,
    ): VideoFrame {
        val buffer = JavaI420Buffer.allocate(width, height)
        fillPlane(buffer.dataY, buffer.strideY, width, height, y)
        fillPlane(buffer.dataU, buffer.strideU, width / 2, height / 2, u)
        fillPlane(buffer.dataV, buffer.strideV, width / 2, height / 2, v)
        return VideoFrame(buffer, rotation, System.nanoTime())
    }

    /**
     * 横方向に x 座標を Y 値として持つ I420 フレームを生成する.
     */
    private fun createHorizontalGradientFrame(
        width: Int,
        height: Int,
    ): VideoFrame {
        val buffer = JavaI420Buffer.allocate(width, height)
        for (row in 0 until height) {
            for (column in 0 until width) {
                buffer.dataY.put(row * buffer.strideY + column, column.toByte())
            }
        }
        fillPlane(buffer.dataU, buffer.strideU, width / 2, height / 2, 128)
        fillPlane(buffer.dataV, buffer.strideV, width / 2, height / 2, 128)
        return VideoFrame(buffer, 0, System.nanoTime())
    }

    /**
     * プレーンを指定した値で塗る.
     */
    private fun fillPlane(
        buffer: ByteBuffer,
        stride: Int,
        width: Int,
        height: Int,
        value: Int,
    ) {
        val row = ByteArray(width) { value.toByte() }
        for (line in 0 until height) {
            buffer.position(line * stride)
            buffer.put(row)
        }
        buffer.rewind()
    }

    /**
     * Y プレーンの画素値を取得する.
     */
    private fun yPixel(
        frame: VideoFrame,
        x: Int,
        y: Int,
    ): Int {
        val i420 = frame.buffer.toI420() ?: error("I420 buffer を取得できませんでした")
        return try {
            i420.dataY.get(y * i420.strideY + x).toInt() and 0xFF
        } finally {
            i420.release()
        }
    }

    /**
     * U プレーンの画素値を取得する.
     */
    private fun uPixel(
        frame: VideoFrame,
        x: Int,
        y: Int,
    ): Int {
        val i420 = frame.buffer.toI420() ?: error("I420 buffer を取得できませんでした")
        return try {
            i420.dataU.get(y / 2 * i420.strideU + x / 2).toInt() and 0xFF
        } finally {
            i420.release()
        }
    }

    /**
     * V プレーンの画素値を取得する.
     */
    private fun vPixel(
        frame: VideoFrame,
        x: Int,
        y: Int,
    ): Int {
        val i420 = frame.buffer.toI420() ?: error("I420 buffer を取得できませんでした")
        return try {
            i420.dataV.get(y / 2 * i420.strideV + x / 2).toInt() and 0xFF
        } finally {
            i420.release()
        }
    }

    /**
     * VideoSink で受け取ったフレームの情報を保持するクラス.
     *
     * JUnit のテストメソッド名に空白を含むため、匿名クラスをテストメソッド内で生成すると
     * DEX のクラス名に空白が入り、DEX version 040 未満でビルドできない.
     * そのため、VideoSink の実装は名前付きのクラスとして定義する.
     */
    private class CapturedFrameSink(
        private val latch: CountDownLatch,
    ) : VideoSink {
        @Volatile
        var width: Int = 0

        @Volatile
        var height: Int = 0

        @Volatile
        var rotation: Int = -1

        @Volatile
        var y: Int = -1

        override fun onFrame(frame: VideoFrame) {
            width = frame.buffer.width
            height = frame.buffer.height
            rotation = frame.rotation
            val i420 = frame.buffer.toI420() ?: error("I420 buffer を取得できませんでした")
            try {
                val row = minOf(2, i420.height - 1)
                y = i420.dataY.get(row * i420.strideY).toInt() and 0xFF
            } finally {
                i420.release()
            }
            latch.countDown()
        }
    }
}
