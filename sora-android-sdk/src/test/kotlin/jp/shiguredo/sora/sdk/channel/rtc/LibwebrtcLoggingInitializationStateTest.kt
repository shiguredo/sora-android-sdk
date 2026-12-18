package jp.shiguredo.sora.sdk.channel.rtc

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class LibwebrtcLoggingInitializationStateTest {
    @Test
    fun `有効なら一度だけログ初期化を実行し、false の結果を返すこと`() {
        val state = LibwebrtcLoggingInitializationState()
        var attempts = 0

        // 最初の有効な呼び出しでは初期化処理を実行し、その結果を返す
        val first =
            state.attemptIfNeeded(true) {
                attempts++
                false
            }
        assertEquals(false, first)
        assertEquals(1, attempts)

        // 一度試行した後は、初期化処理を再実行しない
        val second =
            state.attemptIfNeeded(true) {
                attempts++
                true
            }
        assertNull(second)
        assertEquals(1, attempts)
    }

    @Test
    fun `無効ならログ初期化を実行せず、後から有効にすると実行すること`() {
        val state = LibwebrtcLoggingInitializationState()
        var attempts = 0

        // false の間は初期化処理を実行しない
        val disabled =
            state.attemptIfNeeded(false) {
                attempts++
                true
            }
        assertNull(disabled)
        assertEquals(0, attempts)

        // true へ変更すると初期化処理を実行する
        val enabled =
            state.attemptIfNeeded(true) {
                attempts++
                true
            }
        assertEquals(true, enabled)
        assertEquals(1, attempts)
    }

    @Test
    fun `ログ初期化が例外を投げた場合も再試行しないこと`() {
        val state = LibwebrtcLoggingInitializationState()
        var attempts = 0

        // 初期化処理が例外を投げた場合も、試行済みにする
        assertFailsWith<IllegalStateException> {
            state.attemptIfNeeded(true) {
                attempts++
                throw IllegalStateException("テスト用の例外")
            }
        }
        assertEquals(1, attempts)

        // 再度有効な状態で呼び出しても、初期化処理を再実行しない
        val retried =
            state.attemptIfNeeded(true) {
                attempts++
                true
            }
        assertNull(retried)
        assertEquals(1, attempts)
    }
}
