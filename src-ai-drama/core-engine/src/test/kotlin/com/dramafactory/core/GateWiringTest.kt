// 第十一批（F6 真实接线）回归锁。
// F6 旧态：evaluateGates 恒 true 且全仓库无生产调用点（假通过风险）→ P0-6 曾改 fail-closed 桩。
// 本批真实接线：gateStateProvider 注入 Room 数据源 → evaluateGates 真实判定 + gateBlockers 可读阻断/提示
// + 三条付费入口（手动/AI/开机自动恢复）共用一闸。
// 本锁验证：
//  1) 未接线保持 fail-closed（四闸全 false，绝不假通过）；
//  2) 接线后真实判定（全绿/逐项红）；
//  3) gateBlockers 可读性（缺口数量进文案）与未接线 fail-closed；
//  4) recoverOnBoot 集级闸过滤：被阻集合不自动恢复。
package com.dramafactory.core

import com.dramafactory.core.model.ConnectionInfo
import com.dramafactory.core.model.GateBlockers
import com.dramafactory.core.model.GateState
import com.dramafactory.core.model.ModelSpec
import com.dramafactory.core.model.PollResult
import com.dramafactory.core.model.ShotMeta
import com.dramafactory.core.model.VideoSubmitRequest
import com.dramafactory.core.pipeline.DefaultBudgetGuard
import com.dramafactory.core.pipeline.DefaultPipelineOrchestrator
import com.dramafactory.core.pipeline.DefaultRenderQueue
import com.dramafactory.core.provider.VideoProvider
import com.dramafactory.core.storage.InMemoryCheckpointStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.*

class GateWiringTest {

    private class OkVideo : VideoProvider {
        override val id = "ok"
        override suspend fun validateKey(key: String) = Result.success(ConnectionInfo(true))
        override fun listModels() = emptyList<ModelSpec>()
        override suspend fun submitVideo(req: VideoSubmitRequest): String = "vid-${req.shotId}"
        override suspend fun pollResult(taskId: String): PollResult = PollResult.Completed("http://x/$taskId.mp4")
    }

    private fun orchestrator(store: InMemoryCheckpointStore): DefaultPipelineOrchestrator =
        DefaultPipelineOrchestrator(store, null, null)

    @Test
    fun `F6回归_未接线evaluateGates保持fail_closed四闸全false`() = runBlocking {
        val o = orchestrator(InMemoryCheckpointStore())
        val r = o.evaluateGates("p1")
        assertFalse(r.renderAllowed, "未接线绝不允许假通过")
        assertFalse(r.budgetOk)
        assertFalse(r.keyValid)
        assertFalse(r.reviewPassed)
        assertFalse(r.storyboardPassed)
    }

    @Test
    fun `F6_接线后evaluateGates产出真实判定`() = runBlocking {
        val o = orchestrator(InMemoryCheckpointStore())
        o.gateStateProvider = { _, _ ->
            GateState(assetsReviewPending = 0, shotsStoryboardErrors = 0,
                videoKeyVerified = true, budgetWithinLimit = true)
        }
        val green = o.evaluateGates("p1")
        assertTrue(green.renderAllowed, "四闸全绿必须放行")

        o.gateStateProvider = { _, _ ->
            GateState(assetsReviewPending = 2, shotsStoryboardErrors = 1,
                videoKeyVerified = false, budgetWithinLimit = false)
        }
        val red = o.evaluateGates("p1")
        assertFalse(red.renderAllowed)
        assertFalse(red.reviewPassed, "2 个未评审资产 → reviewPassed=false")
        assertFalse(red.storyboardPassed, "1 镜六铁律 error → storyboardPassed=false")
        assertFalse(red.keyValid)
        assertFalse(red.budgetOk)
    }

    @Test
    fun `F6_gateBlockers可读_缺口数量进文案_未接线fail_closed`() = runBlocking {
        // 未接线 → 唯一 block（fail-closed）
        val o0 = orchestrator(InMemoryCheckpointStore())
        val g0 = o0.gateBlockers("p1", "p1_ep1")
        assertTrue(g0.blocked)
        assertTrue(g0.blocks.any { it.contains("fail-closed") }, "未接线必须 fail-closed，实际=${g0.blocks}")

        // 接线：3 未评审 + 2 镜 error + Key/预算两项 warn
        val o = orchestrator(InMemoryCheckpointStore())
        o.gateStateProvider = { _, _ ->
            GateState(assetsReviewPending = 3, shotsStoryboardErrors = 2,
                videoKeyVerified = false, budgetWithinLimit = false)
        }
        val g = o.gateBlockers("p1", "p1_ep1")
        val text = g.summary()
        assertTrue(g.blocked, "存在 blocks 必须拦")
        assertTrue(text.contains("3"), "未评审数量须进文案，实际=$text")
        assertTrue(text.contains("2"), "六铁律 error 镜数须进文案，实际=$text")
        assertTrue(g.warnings.size == 2, "Key/预算两项应为 warnings（队列内部兜底），实际=${g.warnings}")
        assertFalse(g.blocks.any { it.contains("Key") || it.contains("预算") },
            "Key/预算不得升级为硬阻断（会误杀预算确认流），实际=${g.blocks}")

        // 全绿
        o.gateStateProvider = { _, _ ->
            GateState(0, 0, videoKeyVerified = true, budgetWithinLimit = true)
        }
        val ok = o.gateBlockers("p1", "p1_ep1")
        assertFalse(ok.blocked, "全绿不得拦截")
        assertEquals("", ok.summary(), "全绿摘要应为空")
    }

    @Test
    fun `F6_recoverOnBoot集级闸过滤_被阻集合不自动恢复`() = runBlocking {
        withTimeout(10_000) {
            val scope = CoroutineScope(Dispatchers.Default)
            try {
                val store = InMemoryCheckpointStore()
                store.loadOrMerge("p1_ep1", listOf(ShotMeta("p1_ep1_shot1", "p1_ep1", "台词")))
                store.loadOrMerge("p1_ep2", listOf(ShotMeta("p1_ep2_shot1", "p1_ep2", "台词")))
                val enqueued = ConcurrentLinkedQueue<String>()
                val o = DefaultPipelineOrchestrator(store, null, { ep ->
                    enqueued += ep
                    DefaultRenderQueue(
                        scope = scope,
                        videoProvider = OkVideo(),
                        checkpointStore = store,
                        budgetGuard = DefaultBudgetGuard(mapOf("p1" to 100)),
                        downloader = { _, _ -> "clip" to 1L },
                        pollIntervalMs = { 0L },
                        projectIdOf = { it.substringBeforeLast("_ep") },
                    )
                })
                // 集级闸：p1_ep2 命中阻断项 → 跳过；p1_ep1 放行
                o.recoverOnBootAll { ep -> ep != "p1_ep2" }
                withTimeout(5_000) { while (enqueued.size < 1) kotlinx.coroutines.delay(20) }
                assertEquals(listOf("p1_ep1"), enqueued.map { it },
                    "被阻集不得自动恢复，实际=$enqueued")

                // 无闸（episodeGate=null）= 旧行为：两集都自动恢复
                val enqueuedAll = ConcurrentLinkedQueue<String>()
                val o2 = DefaultPipelineOrchestrator(store, null, { ep ->
                    enqueuedAll += ep
                    DefaultRenderQueue(
                        scope = scope,
                        videoProvider = OkVideo(),
                        checkpointStore = store,
                        budgetGuard = DefaultBudgetGuard(mapOf("p1" to 100)),
                        downloader = { _, _ -> "clip" to 1L },
                        pollIntervalMs = { 0L },
                        projectIdOf = { it.substringBeforeLast("_ep") },
                    )
                })
                o2.recoverOnBoot()
                withTimeout(5_000) { while (enqueuedAll.size < 2) kotlinx.coroutines.delay(20) }
                assertEquals(listOf("p1_ep1", "p1_ep2"), enqueuedAll.map { it },
                    "无闸 = 旧行为：全部集自动恢复")
            } finally {
                scope.cancel()
            }
        }
    }
}
