// 第十批：接线审计（WiringAudit）回归锁。
// 病灶背景：引擎层 20+ 个 λ 注入点默认值全是「放行/空/恒等」，生产侧忘接线时静默降级
// （F1 prompt 恒空、F3 时代写死、F10 自适应轮询死代码均属此类）。
// 本锁验证：
//  1) 未接线队列 wiringAudit() 能报出全部 critical 缺口（含 F1 复发信号 shotPromptResolver）；
//  2) 全量接线队列审计零缺口；
//  3) enforceWiringAudit=true 时 critical 缺口 → enqueueEpisode 直接拦截（wiring_incomplete），
//     不碰 checkpoint、不发生任何付费提交；
//  4) enforceWiringAudit=true 且接线完整 → 正常提交，审计不误伤。
package com.dramafactory.core

import com.dramafactory.core.model.ConnectionInfo
import com.dramafactory.core.model.ModelSpec
import com.dramafactory.core.model.PollResult
import com.dramafactory.core.model.ShotMeta
import com.dramafactory.core.model.ShotState
import com.dramafactory.core.model.VideoSubmitRequest
import com.dramafactory.core.pipeline.DefaultBudgetGuard
import com.dramafactory.core.pipeline.DefaultRenderQueue
import com.dramafactory.core.pipeline.WiringAudit
import com.dramafactory.core.provider.VideoProvider
import com.dramafactory.core.storage.InMemoryCheckpointStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.*

class WiringAuditTest {

    private class CountingVideo : VideoProvider {
        override val id = "counting"
        @Volatile var submits = 0
        override suspend fun validateKey(key: String) = Result.success(ConnectionInfo(true))
        override fun listModels() = emptyList<ModelSpec>()
        override suspend fun submitVideo(req: VideoSubmitRequest): String {
            submits++
            return "vid-${req.shotId}"
        }
        override suspend fun pollResult(taskId: String): PollResult = PollResult.Completed("http://x/$taskId.mp4")
    }

    private fun bareQueue(scope: CoroutineScope, provider: VideoProvider, store: InMemoryCheckpointStore) =
        DefaultRenderQueue(
            scope = scope,
            videoProvider = provider,
            checkpointStore = store,
            budgetGuard = DefaultBudgetGuard(),
            downloader = { _, _ -> "clip" to 1L },
        )

    /** 复刻 RenderRuntime.queueFor 的生产接线形状：全部注入点显式赋值（实例 ≠ 默认哨兵） */
    private fun wireAll(q: DefaultRenderQueue) {
        q.blockEmptyPrompt = true
        q.catalogStrict = true
        q.shotPromptResolver = { _ -> Triple("他说：站住！", "", "他拔剑冲上前。") }
        q.shotKeyframeResolver = { _ -> "first.mp4" to "last.mp4" }
        q.shotAssetImageResolver = { _ -> listOf("char_a.mp4") }
        q.shotReferenceVideoResolver = { _ -> null }
        q.fidelityGateEntryProvider = { _ -> null }
        q.catalogApprovedIdsProvider = { _ -> setOf("asset_a") }
        q.catalogRejectedIdsProvider = { _ -> emptySet() }
        q.catalogKnownIdsProvider = { _ -> setOf("asset_a") }
        q.storyboardBlockedProvider = { _ -> null }
        q.openingFrameProvider = { _ -> "opening.mp4" }
        q.videoParamsProvider = { _ -> null }
        q.shotSceneContextProvider = { "夜，内" }
        q.shotCinematicProvider = { "中景，缓推" }
        q.shotDurationProvider = { 5.0 }
        q.recordedRemoteUrlOf = { _ -> "http://x/re.mp4" }
        q.remoteUrlRecorder = { _, _ -> }
        q.clipFileChecker = { _, _ -> true }
        q.pollIntervalMs = { 0L }
        // 图床：非恒等透传即「已接线」（测试里直接返回公网 URL）
        q.mediaUrlResolver = com.dramafactory.core.provider.MediaUrlResolver { "https://cdn.test/$it" }
    }

    @Test
    fun `未接线队列_审计报出全部critical缺口`() {
        val q = bareQueue(CoroutineScope(Dispatchers.Default), CountingVideo(), InMemoryCheckpointStore())
        val audit = q.wiringAudit()
        val criticals = audit.criticalItems.map { it.code }.toSet()
        // F1 复发信号（prompt源未接+空白止损关）与全部付费止损/质量闸缺口必须在列
        assertEquals(
            setOf(
                "blockEmptyPrompt", "shotPromptResolver", "fidelityGateEntry",
                "catalogApproved", "catalogStrict", "storyboardBlocked", "remoteUrlTrace",
            ),
            criticals,
            "critical 缺口集合与审计实现不一致"
        )
        assertFalse(audit.ok, "未接线队列绝不允许审计通过")
    }

    @Test
    fun `全量接线队列_审计零缺口`() {
        val q = bareQueue(CoroutineScope(Dispatchers.Default), CountingVideo(), InMemoryCheckpointStore())
        wireAll(q)
        val audit = q.wiringAudit()
        assertTrue(audit.ok, "全量接线应零缺口，实际=${audit.items}")
        assertTrue(audit.criticalItems.isEmpty())
        assertTrue(audit.warnItems.isEmpty())
    }

    @Test
    fun `enforce开启_有critical缺口时enqueue被拦截且不发生付费提交`() = runBlocking {
        withTimeout(10_000) {
            val scope = CoroutineScope(Dispatchers.Default)
            val store = InMemoryCheckpointStore()
            try {
                val fake = CountingVideo()
                val q = bareQueue(scope, fake, store)
                q.enforceWiringAudit = true
                q.enqueueEpisode("ep1", listOf(ShotMeta("s1", "ep1", "台词"), ShotMeta("s2", "ep1", "台词")))

                assertTrue(q.isPaused, "critical 缺口必须暂停队列")
                assertEquals(true, q.pauseReason?.startsWith("wiring_incomplete") == true,
                    "暂停原因必须是可读的 wiring_incomplete，实际=${q.pauseReason}")
                assertEquals(0, fake.submits, "拦截后绝不发生任何付费提交")
                // 守卫发生在 loadOrMerge 之前——checkpoint 根本未被触碰（无幽灵任务可恢复）
                assertEquals(null, store.getEpisode("ep1"), "拦截后不应触碰 checkpoint")
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun `enforce开启_接线完整时正常提交且审计不误伤`() = runBlocking {
        withTimeout(15_000) {
            val scope = CoroutineScope(Dispatchers.Default)
            val store = InMemoryCheckpointStore()
            try {
                val fake = CountingVideo()
                val q = bareQueue(scope, fake, store)
                wireAll(q)
                q.enforceWiringAudit = true
                val audit: WiringAudit = q.wiringAudit()
                assertTrue(audit.ok, "接线完整的队列审计必须通过，实际=${audit.items}")

                q.enqueueEpisode("ep1", listOf(ShotMeta("s1", "ep1", "台词"), ShotMeta("s2", "ep1", "台词")))
                // 等待两镜都提交并下载完成（pollInterval=0 + 立即 Completed）
                while (fake.submits < 2) delay(20)
                assertEquals(2, fake.submits, "接线完整且 enforce 开启时，审计不得误拦付费路径")
                val states = store.getEpisode("ep1")?.shots?.map { it.state } ?: emptyList()
                assertTrue(states.count { it == ShotState.COMPLETED } >= 1,
                    "接线完整应正常走到下载完成，实际态=$states")
                assertFalse(q.pauseReason?.startsWith("wiring_incomplete") == true,
                    "正常提交后不应有 wiring 暂停")
            } finally {
                scope.cancel()
            }
        }
    }
}
