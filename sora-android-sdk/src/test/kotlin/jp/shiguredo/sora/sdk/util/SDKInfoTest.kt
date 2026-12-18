package jp.shiguredo.sora.sdk.util

import org.junit.Test
import kotlin.test.assertEquals

class SDKInfoTest {
    @Test
    fun `libwebrtcInfo が想定する M160 のバージョンと commit を返すこと`() {
        // libwebrtc を更新するときは、この期待値も同じコミットで更新する
        assertEquals("Shiguredo-build M160 (160.8195.0.1 af168e8)", SDKInfo.libwebrtcInfo())
    }
}
