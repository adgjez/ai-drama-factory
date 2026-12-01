// 第九批 N-3/N-1 回归测试（对应 reports/ai-drama-review-r2.md 登记项）
// N-3：completed 但 url 为空 → 旧链路保持 SUBMITTED 无限空转（已付费镜头永久僵尸）；
//      现给少量重轮机会，超上限转 FAILED 终态（可读原因），且绝不把空 url 交给 downloader。
// N-1：budgetConfirmed 一次性放行位的消费点收紧——旧实现在过预算闸门后立即复位，
//      即使该镜随后提交失败/被闸拦下，用户的确认也被白白吃掉；
//      现仅在提交真正成功（markSubmitted）后消费，一次确认恰好对应一笔成功付费提交。
package com.dramafactory.core

import com.dramafactory.core.model.ConnectionInfo
import com.dramafactory.core.model.ModelSpec
import com.dramafactory.core.model.PollResult
import com.dramafactory.core.model.ProviderError
import com.dramafactory.core.model.ShotMeta
import com.dramafactory.core.model.ShotState
import com.dramafactory.core.model.VideoSubmitRequest
import com.dramafactory.core.pipeline.DefaultBudgetGuard
import com.dramafactory.core.pipeline.DefaultRenderQueue
import com.dramafactory.core.provider.VideoProvider
import com.dramafactory.core.storage.InMemoryCheckpointStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class N3N1RegressionTest {

    private fun shots(vararg ids: String, ep: String = "ep1") = ids.map { ShotMeta(it, ep, "台词") }

    /** 恒返回 completed 但 url 为空的假 Provider（复刻 AgnesProvider pollResult 的 `?: ""` 路径） */
    private class NoUrlProvider : VideoProvider {
        override val id = "nourl"
        val pollCount = AtomicInteger(0)
        override suspend fun validateKey(key: String) = Result.success(ConnectionInfo(true))
        override fun listModels() = emptyList<ModelSpec>()
        override suspend fun submitVideo(req: VideoSubmitRequest): String = "vid-${req.shotId}"
        override suspend fun pollResult(taskId: String): PollResult {
            pollCount.incrementAndGet()
            return PollResult.Completed("")
        }
    }

    /** 仅对 s2 首次 submit 瞬断（TransientError），其余成功——复刻「提交结果未知」窗口 */
    private class FlakySubmitProvider : VideoProvider {
        override val id = "flaky"
        private val failedOnce = AtomicBoolean(false)
        val submitted = ConcurrentLinkedQueue<String>()
        override suspend fun validateKey(key: String) = Result.success(ConnectionInfo(true))
        override fun listModels() = emptyList<ModelSpec>()
        override suspend fun submitVideo(req: VideoSubmitRequest): String {
            if (req.shotId == "s2" && !failedOnce.getAndSet(true)) {
                throw ProviderError.TransientError("net blip", retryable = true)
            }
            submitted += req.shotId
            return "vid-${req.shotId}"
        }
        override suspend fun pollResult(taskId: String): PollResult = PollResult.Completed("http://x/$taskId.mp4")
    }

    private suspend fun awaitState(timeoutMs: Long = 8_000, cond: suspend () -> Boolean) {
        withTimeout(timeoutMs) { while (!cond()) delay(20) }
    }

    // ==================== N-3：completed 但 url 为空 → 终态 FAILED，不再永久空转 ====================

    @Test
    fun `N3回归_completed但url为空转FAILED终态且不把空url交给downloader`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val store = InMemoryCheckpointStore()
            val provider = NoUrlProvider()
            val downloaderCalls = AtomicInteger(0)
            val queue = DefaultRenderQueue(
                scope = scope,
                videoProvider = provider,
                checkpointStore = store,
                budgetGuard = DefaultBudgetGuard(),
                downloader = { url, _ ->
                    if (url.isBlank()) error("N-3回归：空url被交给downloader（旧链路永久空转的根源）")
                    downloaderCalls.incrementAndGet()
                    "clip" to 1L
                },
                pollIntervalMs = { 0L },
                projectIdOf = { "p1" },
            )
            queue.enqueueEpisode("ep1", shots("s1"))
            awaitState { store.getEpisode("ep1")?.byId("s1")?.state == ShotState.FAILED }
            val entry = store.getEpisode("ep1")!!.byId("s1")!!
            assertEquals(ShotState.FAILED, entry.state, "空url超轮询上限必须转FAILED终态")
            assertTrue(entry.failReason?.contains("completed_no_url") == true,
                "FAILED 原因需可读（completed_no_url），实际=${entry.failReason}")
            assertEquals(0, downloaderCalls.get(), "空url绝不能进下载器")
            assertTrue(provider.pollCount.get() >= 3, "应给服务端至少 URL_MISS_MAX 次重轮机会，实际=${provider.pollCount.get()}")
        } finally {
            scope.cancel()
        }
    }

    // ==================== N-1：确认位只在提交成功时消费 ====================

    @Test
    fun `N1回归_提交失败不消耗确认位且一次确认恰放行一笔付费提交`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val store = InMemoryCheckpointStore()
            val provider = FlakySubmitProvider()
            val budget = DefaultBudgetGuard(mapOf("p1" to 1))
            val queue = DefaultRenderQueue(
                scope = scope,
                videoProvider = provider,
                checkpointStore = store,
                budgetGuard = budget,
                downloader = { url, _ -> "clip-$url" to 1L },
                pollIntervalMs = { 0L },
                shotPromptResolver = { Triple("他说：站住", "", "他冲上前") },
                projectIdOf = { "p1" },
            )
            queue.enqueueEpisode("ep1", shots("s1", "s2", "s3", "s4"))

            // s1 正常提交成功（预算内）→ COMPLETED；s2 触发预算暂停
            awaitState { queue.isPaused && queue.pauseReason == "budget_exceeded" }
            assertEquals(1, budget.used("p1"), "s1 提交成功后预算应为1")

            // 用户确认放行 → s2 过闸，但提交瞬断（TransientError）→ RECONCILE；
            // ★N-1 关键：确认位未被消耗（旧实现此时已复位）
            queue.resume(confirmedByUser = true)
            awaitState { store.getEpisode("ep1")?.byId("s2")?.state == ShotState.RECONCILE }

            // s3 凭未消耗的确认位继续放行并提交成功（旧实现：s3 会被再次暂停等确认）
            awaitState { store.getEpisode("ep1")?.byId("s3")?.state == ShotState.COMPLETED }

            // s3 成功后确认位被消费 → s4 再次暂停（一次确认恰好一笔付费提交，方向 fail-safe）
            awaitState {
                store.getEpisode("ep1")?.byId("s4")?.state == ShotState.PENDING &&
                    queue.isPaused && queue.pauseReason == "budget_exceeded"
            }

            val ep = store.getEpisode("ep1")!!
            assertEquals(ShotState.COMPLETED, ep.byId("s1")!!.state)
            assertEquals(ShotState.RECONCILE, ep.byId("s2")!!.state, "瞬断镜保持RECONCILE待对账，绝不静默重提")
            assertEquals(ShotState.COMPLETED, ep.byId("s3")!!.state, "未消耗的确认位应放行下一镜")
            assertEquals(2, budget.used("p1"), "恰好两笔付费提交（s1/s3）")
            assertEquals(listOf("s1", "s3"), provider.submitted.map { it.removePrefix("vid-") },
                "s2 绝不重复/盲目提交，s4 未被放行")
        } finally {
            scope.cancel()
        }
    }
}
