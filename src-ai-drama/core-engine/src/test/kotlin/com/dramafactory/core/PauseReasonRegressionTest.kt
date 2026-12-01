// 暂停语义回归锁：手动 pause() 不得降级既有暂停原因。
// 病灶（已核实）：AiAssistant.render_pause 调 queue.pause()，旧实现无条件 pausedReason="manual"——
// 队列正停在 budget_exceeded 时会被踩成 manual，随后 render_resume 的 resume(confirmedByUser=false)
// 不再命中「预算需确认」分支 → 绕过预算确认流（P1-5 语义被 AI 路径踩掉）。
// 修复语义：pause() 对已暂停队列是 no-op（保持既有原因）；仅运行态（reason=null）才置 manual。
package com.dramafactory.core

import com.dramafactory.core.model.ConnectionInfo
import com.dramafactory.core.model.ModelSpec
import com.dramafactory.core.model.PollResult
import com.dramafactory.core.model.ShotMeta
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
import kotlin.test.*

class PauseReasonRegressionTest {

    private class OkVideo : VideoProvider {
        override val id = "ok"
        override suspend fun validateKey(key: String) = Result.success(ConnectionInfo(true))
        override fun listModels() = emptyList<ModelSpec>()
        override suspend fun submitVideo(req: VideoSubmitRequest): String = "vid-${req.shotId}"
        override suspend fun pollResult(taskId: String): PollResult = PollResult.Completed("http://x/$taskId.mp4")
    }

    private suspend fun await(timeoutMs: Long = 8_000, cond: suspend () -> Boolean) {
        withTimeout(timeoutMs) { while (!cond()) delay(20) }
    }

    @Test
    fun `手动pause不得降级budget_exceeded_确认流不可被绕过`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val store = InMemoryCheckpointStore()
            val queue = DefaultRenderQueue(
                scope = scope,
                videoProvider = OkVideo(),
                checkpointStore = store,
                budgetGuard = DefaultBudgetGuard(mapOf("p1" to 1)),
                downloader = { _, _ -> "clip" to 1L },
                pollIntervalMs = { 0L },
                shotPromptResolver = { _ -> Triple("台词", "", "动作") },
                projectIdOf = { "p1" },
            )
            queue.enqueueEpisode("ep1", listOf(ShotMeta("s1", "ep1", "台词"), ShotMeta("s2", "ep1", "台词")))
            // s1 提交成功（used=1=上限）→ s2 触发预算暂停
            await { queue.isPaused && queue.pauseReason == "budget_exceeded" }

            // ★回归锁：手动 pause 不得把 budget_exceeded 踩成 manual
            queue.pause()
            assertEquals("budget_exceeded", queue.pauseReason, "手动 pause 必须保持更严重的既有原因")

            // 未确认不得恢复（旧行为在此被 AI 路径踩掉）
            queue.resume(confirmedByUser = false)
            assertTrue(queue.isPaused, "budget_exceeded 下 resume(false) 必须拒绝")
            assertEquals("budget_exceeded", queue.pauseReason)

            // 用户确认后放行（P1-5 一次性）
            queue.resume(confirmedByUser = true)
            await { !queue.isPaused }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `运行态手动pause仍置manual且可普通恢复`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val store = InMemoryCheckpointStore()
            val queue = DefaultRenderQueue(
                scope = scope,
                videoProvider = OkVideo(),
                checkpointStore = store,
                budgetGuard = DefaultBudgetGuard(),
                downloader = { _, _ -> "clip" to 1L },
                pollIntervalMs = { 0L },
                projectIdOf = { "p1" },
            )
            assertFalse(queue.isPaused)
            queue.pause()
            assertEquals("manual", queue.pauseReason, "运行态手动 pause 仍须置 manual（旧行为保持）")
            queue.resume(confirmedByUser = false)
            assertFalse(queue.isPaused, "manual 暂停可普通恢复")
        } finally {
            scope.cancel()
        }
    }
}
