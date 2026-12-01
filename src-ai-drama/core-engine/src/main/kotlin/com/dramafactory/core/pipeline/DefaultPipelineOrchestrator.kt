package com.dramafactory.core.pipeline

import com.dramafactory.core.model.GateBlockers
import com.dramafactory.core.model.GateReport
import com.dramafactory.core.model.GateState
import com.dramafactory.core.model.PipelineStage
import com.dramafactory.core.provider.CheckpointStore
import com.dramafactory.core.provider.PipelineOrchestrator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 管线编排器 —— 七阶段状态机 + Gate判定 + 恢复总入口（架构§2/§3）。
 * 恢复语义：读checkpoint → SUBMITTED有video_id的镜全部先进re-poll队头（零重复付费）
 * → COMPLETED文件缺失重置 → 续跑队列。
 */
class DefaultPipelineOrchestrator(
    private val checkpointStore: CheckpointStore,
    private val queue: DefaultRenderQueue?,
    /** 可选：按集取队列（队列实例为单episode单worker，多集并行恢复时由App层提供各自队列） */
    private val queueFor: ((episodeId: String) -> DefaultRenderQueue?)? = null,
) : PipelineOrchestrator {

    private val _stage = MutableStateFlow(PipelineStage.S1_PROJECT)
    override val stage: StateFlow<PipelineStage> get() = _stage

    /**
     * ★第十一批（F6 真实接线）：闸门数据源，由 App 层注入（读 Room，零付费调用）。
     * - 默认 null = 未接线 → [evaluateGates] 保持 P0-6 fail-closed 语义（四闸全 false，绝不假通过）；
     * - 接线后 [evaluateGates] / [gateBlockers] 产出真实判定。
     * 参数 episodeId=null 表示项目范围（聚合全部剧集的六铁律）。
     */
    var gateStateProvider: (suspend (projectId: String, episodeId: String?) -> GateState?)? = null

    override suspend fun evaluateGates(projectId: String): GateReport {
        val gs = gateStateProvider?.let { runCatching { it(projectId, null) }.getOrNull() }
        if (gs == null) {
            // ★P0-6 fail-closed（保留）：数据通道未接线/读取失败 → 四闸一律 false，绝不谎报通行。
            return GateReport(stage = _stage.value)
        }
        // ★第十一批（F6）：真实判定（数据来自 App 层 Room 读取，见 RenderRuntime.gateStateProvider）
        return GateReport(
            stage = _stage.value,
            budgetOk = gs.budgetWithinLimit,
            keyValid = gs.videoKeyVerified,
            reviewPassed = gs.assetsReviewPending == 0,
            storyboardPassed = gs.shotsStoryboardErrors == 0,
        )
    }

    /**
     * ★第十一批（F6）：可读闸门阻断项 + 提示项——三条付费入口（手动入队 / AI 管线 / 开机自动恢复）共用判定。
     * 分级语义见 [GateBlockers]：blocks 命中即不得进入付费路径；warnings 仅提前可见（队列内部兜底仍在）。
     * 数据源未接线/读取失败 → 按 blocks 处理（fail-closed）。
     */
    suspend fun gateBlockers(projectId: String, episodeId: String?): GateBlockers {
        val gs = gateStateProvider?.let { runCatching { it(projectId, episodeId) }.getOrNull() }
        if (gs == null) {
            return GateBlockers(
                blocks = listOf("闸门数据源未接线或不可读（fail-closed：不允许进入付费路径）"),
                warnings = emptyList(),
            )
        }
        val blocks = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        if (gs.assetsReviewPending > 0) {
            blocks += "有 ${gs.assetsReviewPending} 个资产未评审，请到资产页完成保留/重生成（花钱前人工闸门）"
        }
        if (gs.shotsStoryboardErrors > 0) {
            blocks += "有 ${gs.shotsStoryboardErrors} 镜六铁律校验未过，请回分镜页修复"
        }
        if (!gs.videoKeyVerified) {
            warnings += "视频通道 Key 未验证（提交若 401 队列将自动暂停）"
        }
        if (!gs.budgetWithinLimit) {
            warnings += "预算已到上限（可调整上限或确认后继续）"
        }
        return GateBlockers(blocks, warnings)
    }

    override suspend fun advanceTo(stage: PipelineStage) { _stage.value = stage }

    /**
     * P1-6：进程重启恢复总入口（无闸版，保持接口语义）。
     * App 生产路径请走 [recoverOnBootAll]（第十一批 F6：自动恢复也是付费入口，需过闸）。
     */
    override suspend fun recoverOnBoot() = recoverOnBootAll()

    /**
     * P1-6 + ★第十一批（F6）：可带「集级闸」的恢复总入口。
     * 遍历checkpointStore全部episodeId逐个enqueueEpisode——
     * 队列恢复路径（pendingRepoll队头 + SUBMITTING→RECONCILE）保证已付费镜绝不重提。
     * @param episodeGate 集级闸门过滤器：返回 false = 跳过该集的自动恢复（付费入口留给手动路径，
     *   待闸过后再入队）；null = 全部恢复（旧行为）。
     */
    suspend fun recoverOnBootAll(episodeGate: (suspend (episodeId: String) -> Boolean)? = null) {
        val fallback = queue
        // P1-6修复：queue为null但提供了queueFor时（多集并行恢复）不得提前返回——
        // 恢复入口必须覆盖App层按集取队列的形态；两者皆无才无事可做。
        if (fallback == null && queueFor == null) return
        val ids = checkpointStore.allEpisodeIds()
        for (episodeId in ids) {
            if (episodeGate != null && !episodeGate(episodeId)) continue
            val cp = checkpointStore.getEpisode(episodeId) ?: continue
            val q = queueFor?.invoke(episodeId) ?: fallback ?: continue
            q.enqueueEpisode(episodeId, cp.shots.map {
                com.dramafactory.core.model.ShotMeta(it.shotId, episodeId, "")
            })
        }
    }
}
