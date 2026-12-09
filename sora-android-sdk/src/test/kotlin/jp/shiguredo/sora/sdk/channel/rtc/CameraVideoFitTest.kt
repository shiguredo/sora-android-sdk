package jp.shiguredo.sora.sdk.channel.rtc

import jp.shiguredo.sora.sdk.channel.option.SoraMediaOption.SoraVideoFit
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [CameraVideoFit.plan] の切り取り矩形とフィット矩形を検証する.
 *
 * このテストは WebRTC のフレームや JavaI420Buffer を生成しない.
 * JVM の unit test では libwebrtc の native library を利用できないため、画素変換は androidTest で検証する.
 */
class CameraVideoFitTest {
    @Test
    fun `出力サイズは両方が 2 以上の偶数の場合だけ有効であること`() {
        assertTrue(CameraVideoFit.isValid(SoraVideoFit(width = 640, height = 480)))
        assertFalse(CameraVideoFit.isValid(SoraVideoFit(width = 641, height = 480)))
        assertFalse(CameraVideoFit.isValid(SoraVideoFit(width = 640, height = 479)))
        assertFalse(CameraVideoFit.isValid(SoraVideoFit(width = 2, height = 1)))
        assertFalse(CameraVideoFit.isValid(SoraVideoFit(width = 0, height = 480)))
        assertFalse(CameraVideoFit.isValid(SoraVideoFit(width = 640, height = -2)))
    }

    @Test
    fun `入力の表示サイズと出力サイズが同じ場合は変換計画を作らないこと`() {
        assertNull(
            CameraVideoFit.plan(
                bufferWidth = 640,
                bufferHeight = 480,
                rotation = 0,
                videoFit = SoraVideoFit(width = 640, height = 480),
            ),
        )
        // buffer 480x640、rotation 90 の表示サイズは 640x480 である
        assertNull(
            CameraVideoFit.plan(
                bufferWidth = 480,
                bufferHeight = 640,
                rotation = 90,
                videoFit = SoraVideoFit(width = 640, height = 480),
            ),
        )
    }

    @Test
    fun `cover は横長入力を縦長出力へ中央基準で切り取ること`() {
        val plan =
            CameraVideoFit.plan(
                bufferWidth = 640,
                bufferHeight = 480,
                rotation = 0,
                videoFit = SoraVideoFit(width = 720, height = 1280),
            )
        assertNotNull(plan)
        assertTrue(plan is CameraVideoFit.Plan.Cover)
        plan as CameraVideoFit.Plan.Cover
        // 480 * 720 / 1280 = 270、横方向だけを中央で切り取る
        assertEquals(184, plan.cropX)
        assertEquals(0, plan.cropY)
        assertEquals(270, plan.cropWidth)
        assertEquals(480, plan.cropHeight)
        assertEquals(720, plan.scaleWidth)
        assertEquals(1280, plan.scaleHeight)
    }

    @Test
    fun `cover は回転 90 度と 270 度でバッファ座標の幅と高さを入れ替えること`() {
        val expected =
            CameraVideoFit.Plan.Cover(
                cropX = 0,
                cropY = 0,
                cropWidth = 640,
                cropHeight = 480,
                scaleWidth = 320,
                scaleHeight = 240,
            )
        listOf(90, 270).forEach { rotation ->
            val plan =
                CameraVideoFit.plan(
                    bufferWidth = 640,
                    bufferHeight = 480,
                    rotation = rotation,
                    videoFit = SoraVideoFit(width = 240, height = 320),
                )
            assertEquals(expected, plan)
        }
    }

    @Test
    fun `contain は横長入力を縦長出力の中央に収めること`() {
        val plan =
            CameraVideoFit.plan(
                bufferWidth = 1920,
                bufferHeight = 1080,
                rotation = 0,
                videoFit = SoraVideoFit(width = 720, height = 1280, mode = SoraVideoFit.FitMode.CONTAIN),
            )
        assertNotNull(plan)
        assertTrue(plan is CameraVideoFit.Plan.Contain)
        plan as CameraVideoFit.Plan.Contain
        // 1080 * 720 / 1920 = 405 を 2 の倍数へ丸めて 404 にする
        assertEquals(720, plan.fitWidth)
        assertEquals(404, plan.fitHeight)
        assertEquals(0, plan.offsetX)
        assertEquals(438, plan.offsetY)
    }

    @Test
    fun `contain は入力が出力より小さい場合も拡大して収めること`() {
        val plan =
            CameraVideoFit.plan(
                bufferWidth = 320,
                bufferHeight = 240,
                rotation = 0,
                videoFit = SoraVideoFit(width = 1280, height = 720, mode = SoraVideoFit.FitMode.CONTAIN),
            )
        assertNotNull(plan)
        assertTrue(plan is CameraVideoFit.Plan.Contain)
        plan as CameraVideoFit.Plan.Contain
        assertEquals(960, plan.fitWidth)
        assertEquals(720, plan.fitHeight)
        assertEquals(160, plan.offsetX)
        assertEquals(0, plan.offsetY)
    }

    @Test
    fun `contain は回転 90 度の表示サイズを使ってフィット矩形を求めること`() {
        val plan =
            CameraVideoFit.plan(
                bufferWidth = 640,
                bufferHeight = 480,
                rotation = 90,
                videoFit = SoraVideoFit(width = 360, height = 640, mode = SoraVideoFit.FitMode.CONTAIN),
            )
        assertNotNull(plan)
        assertTrue(plan is CameraVideoFit.Plan.Contain)
        plan as CameraVideoFit.Plan.Contain
        assertEquals(360, plan.fitWidth)
        assertEquals(480, plan.fitHeight)
        assertEquals(0, plan.offsetX)
        assertEquals(80, plan.offsetY)
    }

    @Test
    fun `cover の切り取り矩形はバッファ内に収まり偶数であること`() {
        listOf(0, 90, 180, 270).forEach { rotation ->
            val bufferWidth = 641
            val bufferHeight = 481
            val plan =
                CameraVideoFit.plan(
                    bufferWidth = bufferWidth,
                    bufferHeight = bufferHeight,
                    rotation = rotation,
                    videoFit = SoraVideoFit(width = 320, height = 240),
                )
            assertNotNull(plan)
            assertTrue(plan is CameraVideoFit.Plan.Cover)
            plan as CameraVideoFit.Plan.Cover
            assertTrue(plan.cropX >= 0)
            assertTrue(plan.cropY >= 0)
            assertTrue(plan.cropWidth >= 2)
            assertTrue(plan.cropHeight >= 2)
            assertTrue(plan.cropX + plan.cropWidth <= bufferWidth)
            assertTrue(plan.cropY + plan.cropHeight <= bufferHeight)
            assertEquals(0, plan.cropX % 2)
            assertEquals(0, plan.cropY % 2)
            assertEquals(0, plan.cropWidth % 2)
            assertEquals(0, plan.cropHeight % 2)
        }
    }

    @Test
    fun `contain のフィット矩形と中央位置は出力内に収まり偶数であること`() {
        val plan =
            CameraVideoFit.plan(
                bufferWidth = 641,
                bufferHeight = 481,
                rotation = 90,
                videoFit = SoraVideoFit(width = 320, height = 240, mode = SoraVideoFit.FitMode.CONTAIN),
            )
        assertNotNull(plan)
        assertTrue(plan is CameraVideoFit.Plan.Contain)
        plan as CameraVideoFit.Plan.Contain
        assertTrue(plan.fitWidth >= 2)
        assertTrue(plan.fitHeight >= 2)
        assertTrue(plan.offsetX >= 0)
        assertTrue(plan.offsetY >= 0)
        assertTrue(plan.offsetX + plan.fitWidth <= plan.outputWidth)
        assertTrue(plan.offsetY + plan.fitHeight <= plan.outputHeight)
        assertEquals(0, plan.offsetX % 2)
        assertEquals(0, plan.offsetY % 2)
        assertEquals(0, plan.fitWidth % 2)
        assertEquals(0, plan.fitHeight % 2)
    }

    @Test
    fun `変換設定を適用する条件を判定すること`() {
        val valid = SoraVideoFit(width = 640, height = 480)
        assertFalse(CameraVideoFit.shouldApply(null, false))
        assertFalse(CameraVideoFit.shouldApply(valid, true))
        assertFalse(CameraVideoFit.shouldApply(SoraVideoFit(width = 641, height = 480), false))
        assertTrue(CameraVideoFit.shouldApply(valid, false))
    }

    @Test
    fun `cover は縦長 buffer の rotation 0 でも中央基準で切り取ること`() {
        val plan =
            CameraVideoFit.plan(
                bufferWidth = 480,
                bufferHeight = 640,
                rotation = 0,
                videoFit = SoraVideoFit(width = 640, height = 480),
            )
        assertNotNull(plan)
        assertTrue(plan is CameraVideoFit.Plan.Cover)
        plan as CameraVideoFit.Plan.Cover
        // 480 * 480 / 640 = 360、上下を 140 ずつ切り取る
        assertEquals(0, plan.cropX)
        assertEquals(140, plan.cropY)
        assertEquals(480, plan.cropWidth)
        assertEquals(360, plan.cropHeight)
        assertEquals(640, plan.scaleWidth)
        assertEquals(480, plan.scaleHeight)
    }

    @Test
    fun `contain は縦長 buffer の rotation 0 でも中央に収めること`() {
        val plan =
            CameraVideoFit.plan(
                bufferWidth = 480,
                bufferHeight = 640,
                rotation = 0,
                videoFit = SoraVideoFit(width = 1280, height = 720, mode = SoraVideoFit.FitMode.CONTAIN),
            )
        assertNotNull(plan)
        assertTrue(plan is CameraVideoFit.Plan.Contain)
        plan as CameraVideoFit.Plan.Contain
        assertEquals(540, plan.fitWidth)
        assertEquals(720, plan.fitHeight)
        assertEquals(370, plan.offsetX)
        assertEquals(0, plan.offsetY)
    }

    @Test
    fun `cover は回転 180 度と 270 度でも切り取り矩形を正しく求めること`() {
        val rotation180 =
            CameraVideoFit.plan(
                bufferWidth = 640,
                bufferHeight = 480,
                rotation = 180,
                videoFit = SoraVideoFit(width = 1280, height = 720),
            )
        assertNotNull(rotation180)
        assertTrue(rotation180 is CameraVideoFit.Plan.Cover)
        rotation180 as CameraVideoFit.Plan.Cover
        assertEquals(0, rotation180.cropX)
        assertEquals(60, rotation180.cropY)
        assertEquals(640, rotation180.cropWidth)
        assertEquals(360, rotation180.cropHeight)
        assertEquals(1280, rotation180.scaleWidth)
        assertEquals(720, rotation180.scaleHeight)

        val rotation270 =
            CameraVideoFit.plan(
                bufferWidth = 640,
                bufferHeight = 480,
                rotation = 270,
                videoFit = SoraVideoFit(width = 1280, height = 720),
            )
        assertNotNull(rotation270)
        assertTrue(rotation270 is CameraVideoFit.Plan.Cover)
        rotation270 as CameraVideoFit.Plan.Cover
        assertEquals(184, rotation270.cropX)
        assertEquals(0, rotation270.cropY)
        assertEquals(270, rotation270.cropWidth)
        assertEquals(480, rotation270.cropHeight)
        assertEquals(720, rotation270.scaleWidth)
        assertEquals(1280, rotation270.scaleHeight)
    }

    @Test
    fun `出力サイズが無効な場合と回転が 90 度の倍数でない場合は変換計画を作らないこと`() {
        assertNull(
            CameraVideoFit.plan(
                bufferWidth = 640,
                bufferHeight = 480,
                rotation = 0,
                videoFit = SoraVideoFit(width = 641, height = 480),
            ),
        )
        assertNull(
            CameraVideoFit.plan(
                bufferWidth = 640,
                bufferHeight = 480,
                rotation = 45,
                videoFit = SoraVideoFit(width = 320, height = 240),
            ),
        )
    }
}
