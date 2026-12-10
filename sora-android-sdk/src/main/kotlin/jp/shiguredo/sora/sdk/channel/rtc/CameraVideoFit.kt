package jp.shiguredo.sora.sdk.channel.rtc

import jp.shiguredo.sora.sdk.channel.option.SoraMediaOption.SoraVideoFit
import jp.shiguredo.sora.sdk.util.SoraLogger
import org.webrtc.CapturerObserver
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoFrame
import org.webrtc.YuvHelper
import java.nio.ByteBuffer

/**
 * カメラ映像を指定された出力サイズへ変換するオブジェクト.
 *
 * 変換の計算は [plan] に切り出し、[convert] で実際のフレーム変換を行う.
 * 入力フレームの所有権は呼び出し側にあり、このクラスは入力フレームを release しない.
 */
internal object CameraVideoFit {
    private val TAG = CameraVideoFit::class.simpleName
    private const val ALIGNMENT = 2
    private const val BLACK_Y = 16
    private const val BLACK_UV = 128
    private val blackY = ByteArray(4096) { BLACK_Y.toByte() }
    private val blackUv = ByteArray(4096) { BLACK_UV.toByte() }

    /**
     * 変換の計画.
     */
    internal sealed interface Plan {
        /**
         * cover の変換計画. crop と scale は回転前の buffer 座標系の値.
         */
        data class Cover(
            val cropX: Int,
            val cropY: Int,
            val cropWidth: Int,
            val cropHeight: Int,
            val scaleWidth: Int,
            val scaleHeight: Int,
        ) : Plan

        /**
         * contain の変換計画. 値は回転適用後の表示座標系の値.
         */
        data class Contain(
            val fitWidth: Int,
            val fitHeight: Int,
            val offsetX: Int,
            val offsetY: Int,
            val outputWidth: Int,
            val outputHeight: Int,
        ) : Plan
    }

    /**
     * 出力サイズが変換に利用できる値かどうかを返す.
     *
     * 出力サイズは幅と高さの両方が 2 以上の偶数である必要がある.
     */
    fun isValid(videoFit: SoraVideoFit): Boolean =
        videoFit.width >= 2 &&
            videoFit.height >= 2 &&
            videoFit.width % ALIGNMENT == 0 &&
            videoFit.height % ALIGNMENT == 0

    /**
     * 変換設定を適用するかどうかを返す.
     *
     * 画面共有と無効な出力サイズには適用しない.
     */
    fun shouldApply(
        videoFit: SoraVideoFit?,
        isScreencast: Boolean,
    ): Boolean = videoFit != null && !isScreencast && isValid(videoFit)

    /**
     * 入力フレームの buffer サイズと回転、出力設定から変換計画を求める.
     *
     * 変換が不要な場合や入力が不正な場合は null を返す.
     */
    fun plan(
        bufferWidth: Int,
        bufferHeight: Int,
        rotation: Int,
        videoFit: SoraVideoFit,
    ): Plan? {
        if (!isValid(videoFit)) {
            return null
        }
        if (bufferWidth < 2 || bufferHeight < 2) {
            return null
        }
        val normalizedRotation = normalizeRotation(rotation) ?: return null
        val displayWidth = displayWidth(bufferWidth, bufferHeight, normalizedRotation)
        val displayHeight = displayHeight(bufferWidth, bufferHeight, normalizedRotation)
        // 入力と出力の表示サイズが同じ場合は変換しない
        if (displayWidth == videoFit.width && displayHeight == videoFit.height) {
            return null
        }
        return when (videoFit.mode) {
            SoraVideoFit.FitMode.COVER ->
                coverPlan(
                    bufferWidth = bufferWidth,
                    bufferHeight = bufferHeight,
                    rotation = normalizedRotation,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    videoFit = videoFit,
                )
            SoraVideoFit.FitMode.CONTAIN ->
                containPlan(
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    videoFit = videoFit,
                )
        }
    }

    /**
     * フレームを出力設定に合わせて変換する.
     *
     * 変換が不要な場合と変換に失敗した場合は null を返す. 入力フレームは release しない.
     * 返された [VideoFrame] は呼び出し側が release する.
     */
    fun convert(
        frame: VideoFrame,
        videoFit: SoraVideoFit,
    ): VideoFrame? {
        return try {
            val conversionPlan =
                plan(frame.buffer.width, frame.buffer.height, frame.rotation, videoFit) ?: return null
            when (conversionPlan) {
                is Plan.Cover -> convertCover(frame, conversionPlan)
                is Plan.Contain -> convertContain(frame, conversionPlan)
            }
        } catch (e: Exception) {
            SoraLogger.w(TAG, "failed to convert frame", e)
            null
        }
    }

    /**
     * cover の変換を行う.
     */
    private fun convertCover(
        frame: VideoFrame,
        plan: Plan.Cover,
    ): VideoFrame? {
        val rotation = normalizeRotation(frame.rotation) ?: return null
        val cropped =
            frame.buffer.cropAndScale(
                plan.cropX,
                plan.cropY,
                plan.cropWidth,
                plan.cropHeight,
                plan.scaleWidth,
                plan.scaleHeight,
            )
        if (cropped.width != plan.scaleWidth || cropped.height != plan.scaleHeight) {
            SoraLogger.w(
                TAG,
                "failed to convert frame: unexpected cropped size " +
                    "${cropped.width}x${cropped.height}, expected ${plan.scaleWidth}x${plan.scaleHeight}",
            )
            cropped.release()
            return null
        }
        return try {
            VideoFrame(cropped, rotation, frame.timestampNs)
        } catch (e: Exception) {
            cropped.release()
            throw e
        }
    }

    /**
     * contain の変換を行う.
     */
    private fun convertContain(
        frame: VideoFrame,
        plan: Plan.Contain,
    ): VideoFrame? {
        val source =
            frame.buffer.toI420() ?: run {
                SoraLogger.w(TAG, "failed to convert frame: toI420 returned null")
                return null
            }
        var rotated: VideoFrame.I420Buffer? = null
        var scaled: VideoFrame.I420Buffer? = null
        var output: JavaI420Buffer? = null
        try {
            val rotation = normalizeRotation(frame.rotation) ?: return null
            val display =
                if (rotation == 0) {
                    source
                } else {
                    rotateI420(source, rotation).also { rotated = it }
                }
            val fit =
                JavaI420Buffer.cropAndScaleI420(
                    display,
                    0,
                    0,
                    display.width,
                    display.height,
                    plan.fitWidth,
                    plan.fitHeight,
                ) as VideoFrame.I420Buffer
            scaled = fit
            output = JavaI420Buffer.allocate(plan.outputWidth, plan.outputHeight)
            fillBlack(output)
            copyPlane(
                source = fit.dataY,
                sourceStride = fit.strideY,
                destination = output.dataY,
                destinationStride = output.strideY,
                width = plan.fitWidth,
                height = plan.fitHeight,
                offsetX = plan.offsetX,
                offsetY = plan.offsetY,
            )
            copyPlane(
                source = fit.dataU,
                sourceStride = fit.strideU,
                destination = output.dataU,
                destinationStride = output.strideU,
                width = plan.fitWidth / 2,
                height = plan.fitHeight / 2,
                offsetX = plan.offsetX / 2,
                offsetY = plan.offsetY / 2,
            )
            copyPlane(
                source = fit.dataV,
                sourceStride = fit.strideV,
                destination = output.dataV,
                destinationStride = output.strideV,
                width = plan.fitWidth / 2,
                height = plan.fitHeight / 2,
                offsetX = plan.offsetX / 2,
                offsetY = plan.offsetY / 2,
            )
            // VideoFrame に buffer の所有権を移すため、ここで output を null にして finally の release を防ぐ
            val result = VideoFrame(output, 0, frame.timestampNs)
            output = null
            return result
        } finally {
            source.release()
            rotated?.release()
            scaled?.release()
            output?.release()
        }
    }

    /**
     * 表示向きへ回転した I420 buffer を返す.
     */
    private fun rotateI420(
        source: VideoFrame.I420Buffer,
        rotation: Int,
    ): VideoFrame.I420Buffer {
        val destinationWidth = if (rotation % 180 == 0) source.width else source.height
        val destinationHeight = if (rotation % 180 == 0) source.height else source.width
        val destination = JavaI420Buffer.allocate(destinationWidth, destinationHeight)
        try {
            YuvHelper.I420Rotate(
                source.dataY,
                source.strideY,
                source.dataU,
                source.strideU,
                source.dataV,
                source.strideV,
                destination.dataY,
                destination.strideY,
                destination.dataU,
                destination.strideU,
                destination.dataV,
                destination.strideV,
                source.width,
                source.height,
                rotation,
            )
            return destination
        } catch (e: Exception) {
            destination.release()
            throw e
        }
    }

    /**
     * contain の余白を黒で塗る.
     *
     * I420 の limited range の黒は Y=16、U=V=128 である.
     */
    private fun fillBlack(buffer: JavaI420Buffer) {
        fillPlane(buffer.dataY, blackY)
        fillPlane(buffer.dataU, blackUv)
        fillPlane(buffer.dataV, blackUv)
    }

    /**
     * ByteBuffer を指定したパターンで埋める.
     */
    private fun fillPlane(
        buffer: ByteBuffer,
        pattern: ByteArray,
    ) {
        buffer.clear()
        while (buffer.hasRemaining()) {
            buffer.put(pattern, 0, minOf(pattern.size, buffer.remaining()))
        }
        buffer.rewind()
    }

    /**
     * プレーンの指定領域へ画素をコピーする.
     */
    private fun copyPlane(
        source: ByteBuffer,
        sourceStride: Int,
        destination: ByteBuffer,
        destinationStride: Int,
        width: Int,
        height: Int,
        offsetX: Int,
        offsetY: Int,
    ) {
        val sourceCursor = source.duplicate()
        val destinationCursor = destination.duplicate()
        for (row in 0 until height) {
            val rowStart = row * sourceStride
            // limit を先に広げないと、padded stride では次行の position が前行の limit を超える
            sourceCursor.limit(rowStart + width)
            sourceCursor.position(rowStart)
            destinationCursor.position((offsetY + row) * destinationStride + offsetX)
            destinationCursor.put(sourceCursor)
        }
    }

    /**
     * cover の変換計画を求める.
     */
    private fun coverPlan(
        bufferWidth: Int,
        bufferHeight: Int,
        rotation: Int,
        displayWidth: Int,
        displayHeight: Int,
        videoFit: SoraVideoFit,
    ): Plan.Cover {
        val cropDisplayWidth: Int
        val cropDisplayHeight: Int
        if (displayWidth.toLong() * videoFit.height > videoFit.width.toLong() * displayHeight) {
            cropDisplayWidth = (displayHeight.toLong() * videoFit.width / videoFit.height).toInt()
            cropDisplayHeight = displayHeight
        } else {
            cropDisplayWidth = displayWidth
            cropDisplayHeight = (displayWidth.toLong() * videoFit.height / videoFit.width).toInt()
        }
        val rawCropWidth = if (rotation % 180 == 0) cropDisplayWidth else cropDisplayHeight
        val rawCropHeight = if (rotation % 180 == 0) cropDisplayHeight else cropDisplayWidth
        val cropWidth = alignSize(rawCropWidth, bufferWidth)
        val cropHeight = alignSize(rawCropHeight, bufferHeight)
        val cropX = evenOffset((bufferWidth - cropWidth) / 2, bufferWidth - cropWidth)
        val cropY = evenOffset((bufferHeight - cropHeight) / 2, bufferHeight - cropHeight)
        val scaleWidth = if (rotation % 180 == 0) videoFit.width else videoFit.height
        val scaleHeight = if (rotation % 180 == 0) videoFit.height else videoFit.width
        return Plan.Cover(
            cropX = cropX,
            cropY = cropY,
            cropWidth = cropWidth,
            cropHeight = cropHeight,
            scaleWidth = scaleWidth,
            scaleHeight = scaleHeight,
        )
    }

    /**
     * contain の変換計画を求める.
     */
    private fun containPlan(
        displayWidth: Int,
        displayHeight: Int,
        videoFit: SoraVideoFit,
    ): Plan.Contain {
        val fitWidth: Int
        val fitHeight: Int
        if (displayWidth.toLong() * videoFit.height >= videoFit.width.toLong() * displayHeight) {
            fitWidth = videoFit.width
            fitHeight = (displayHeight.toLong() * videoFit.width / displayWidth).toInt()
        } else {
            fitHeight = videoFit.height
            fitWidth = (displayWidth.toLong() * videoFit.height / displayHeight).toInt()
        }
        val alignedFitWidth = alignSize(fitWidth, videoFit.width)
        val alignedFitHeight = alignSize(fitHeight, videoFit.height)
        val offsetX = evenOffset((videoFit.width - alignedFitWidth) / 2, videoFit.width - alignedFitWidth)
        val offsetY = evenOffset((videoFit.height - alignedFitHeight) / 2, videoFit.height - alignedFitHeight)
        return Plan.Contain(
            fitWidth = alignedFitWidth,
            fitHeight = alignedFitHeight,
            offsetX = offsetX,
            offsetY = offsetY,
            outputWidth = videoFit.width,
            outputHeight = videoFit.height,
        )
    }

    /**
     * 値を 2 の倍数に丸め、指定された最大値以下かつ 2 以上にする.
     */
    private fun alignSize(
        value: Int,
        maximum: Int,
    ): Int {
        val clamped = value.coerceIn(2, maximum)
        return clamped - (clamped % ALIGNMENT)
    }

    /**
     * 中央寄せの開始位置を 2 の倍数に丸める.
     */
    private fun evenOffset(
        value: Int,
        maximum: Int,
    ): Int {
        val clamped = value.coerceIn(0, maximum)
        return clamped - (clamped % ALIGNMENT)
    }

    /**
     * 回転角を 0 / 90 / 180 / 270 のいずれかに正規化する.
     */
    private fun normalizeRotation(rotation: Int): Int? {
        if (rotation % 90 != 0) {
            return null
        }
        return ((rotation % 360) + 360) % 360
    }

    /**
     * 回転適用後の表示幅を返す.
     */
    private fun displayWidth(
        bufferWidth: Int,
        bufferHeight: Int,
        rotation: Int,
    ): Int = if (rotation % 180 == 0) bufferWidth else bufferHeight

    /**
     * 回転適用後の表示高さを返す.
     */
    private fun displayHeight(
        bufferWidth: Int,
        bufferHeight: Int,
        rotation: Int,
    ): Int = if (rotation % 180 == 0) bufferHeight else bufferWidth
}

/**
 * フレーム変換を [CapturerObserver] の前段に挿入するラッパー.
 *
 * @param downstream 変換後のフレームを渡す [CapturerObserver]
 * @param videoFit 変換設定
 */
internal class CameraVideoFitCapturerObserver(
    private val downstream: CapturerObserver,
    private val videoFit: SoraVideoFit,
) : CapturerObserver {
    override fun onCapturerStarted(success: Boolean) {
        downstream.onCapturerStarted(success)
    }

    override fun onCapturerStopped() {
        downstream.onCapturerStopped()
    }

    override fun onFrameCaptured(frame: VideoFrame) {
        val converted = CameraVideoFit.convert(frame, videoFit)
        if (converted == null) {
            // 変換できないフレームは破棄せず、そのまま下流へ流す
            downstream.onFrameCaptured(frame)
            return
        }
        try {
            downstream.onFrameCaptured(converted)
        } finally {
            // VideoSource 側が必要に応じて retain するため、ここで変換後のフレームを解放する
            converted.release()
        }
    }
}
