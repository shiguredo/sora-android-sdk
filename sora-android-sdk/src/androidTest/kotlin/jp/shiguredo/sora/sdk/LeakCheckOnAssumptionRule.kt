package jp.shiguredo.sora.sdk

import leakcanary.LeakAssertions
import org.junit.AssumptionViolatedException
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * テストが前提条件により skip された場合にも、tearDown() までに登録された
 * LeakCanary の監視対象を検査する Rule.
 *
 * [leakcanary.DetectLeaksAfterTestSuccess] の内側で使うこと.
 * 外側の Rule がテスト成功時のリーク検査と、例外発生時の watcher の清理を担当するため,
 * この Rule は assumption による skip 時の検査だけを追加する.
 */
internal class LeakCheckOnAssumptionRule : TestRule {
    override fun apply(
        base: Statement,
        description: Description,
    ): Statement =
        object : Statement() {
            override fun evaluate() {
                try {
                    base.evaluate()
                } catch (e: AssumptionViolatedException) {
                    LeakAssertions.assertNoLeaks()
                    throw e
                }
            }
        }
}
