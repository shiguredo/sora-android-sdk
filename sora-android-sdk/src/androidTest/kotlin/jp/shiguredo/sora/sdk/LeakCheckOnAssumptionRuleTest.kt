package jp.shiguredo.sora.sdk

import androidx.test.ext.junit.runners.AndroidJUnit4
import leakcanary.AppWatcher
import leakcanary.NoLeakAssertionFailedError
import org.junit.After
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.AssumptionViolatedException
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement

// LeakCheckOnAssumptionRule と SoraE2ETestBase.leakCanaryRule の組み合わせを検証する.
@RunWith(AndroidJUnit4::class)
class LeakCheckOnAssumptionRuleTest {
    private var retainedObject: Any? = null

    @After
    fun clearWatchedObjects() {
        AppWatcher.objectWatcher.clearWatchedObjects()
        retainedObject = null
    }

    // assumption による skip でも、監視対象のリークがテスト失敗として検出されること.
    @Test
    fun `assumptionでskipしても監視対象のリークがテスト失敗になること`() {
        val target = Any()
        retainedObject = target
        AppWatcher.objectWatcher.expectWeaklyReachable(
            target,
            "LeakCheckOnAssumptionRuleTest が意図的に保持するオブジェクト",
        )

        val failure = evaluateRule { throw AssumptionViolatedException("テストをスキップします") }

        assertTrue(
            "skip 時にリークが検出されて NoLeakAssertionFailedError になること",
            failure is NoLeakAssertionFailedError,
        )
    }

    // 監視対象がない場合は、assumption による skip が維持されること.
    @Test
    fun `assumptionでskipした場合に監視対象がなければassumptionのままになること`() {
        val expected = AssumptionViolatedException("テストをスキップします")
        val failure = evaluateRule { throw expected }

        assertTrue(
            "監視対象がない場合は AssumptionViolatedException のままになること",
            failure is AssumptionViolatedException,
        )
        assertSame("元の AssumptionViolatedException が再スローされること", expected, failure)
    }

    // 通常の assertion failure では、リーク検査を実行せず元の失敗を維持すること.
    @Test
    fun `assertionFailureは元の失敗のままになること`() {
        val target = Any()
        retainedObject = target
        AppWatcher.objectWatcher.expectWeaklyReachable(
            target,
            "LeakCheckOnAssumptionRuleTest が意図的に保持するオブジェクト",
        )

        val failure = evaluateRule { throw AssertionError("元のテスト失敗") }

        assertTrue(
            "元の AssertionError のままであること",
            failure is AssertionError && failure !is NoLeakAssertionFailedError,
        )
        assertTrue(
            "元のエラーメッセージが維持されること",
            failure?.message == "元のテスト失敗",
        )
    }

    // SoraE2ETestBase の実際の RuleChain を、任意のテスト本体に適用して評価する.
    private fun evaluateRule(baseBlock: () -> Unit): Throwable? {
        val ruleStatement =
            SoraE2ETestBaseTestHarness().leakCanaryRule.apply(
                object : Statement() {
                    override fun evaluate() {
                        baseBlock()
                    }
                },
                Description.createTestDescription(javaClass, "LeakCheckOnAssumptionRuleTest"),
            )
        return try {
            ruleStatement.evaluate()
            null
        } catch (e: Throwable) {
            e
        }
    }

    private class SoraE2ETestBaseTestHarness : SoraE2ETestBase()
}
