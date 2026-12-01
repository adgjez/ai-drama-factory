package com.dramafactory.core.model

/**
 * 第十一批（F6 真实接线）：四闸门判定数据源。
 *
 * App 层从 Room 读取（零付费调用），引擎层只消费：
 * - assetsReviewPending：项目内 audit_state=pending 的资产数（>0 = 评审未完成，PRD S4_REVIEW→S6_RENDER 放行条件）
 * - shotsStoryboardErrors：范围内 sb_check 含 error 的分镜数（>0 = 六铁律未过）
 * - videoKeyVerified：视频通道 Key is_verified（false = 提交将 401，队列内部暂停兜底，不烧钱）
 * - budgetWithinLimit：预算未超限（canSubmit 语义：used < limit）
 *
 * episodeId=null 时由提供方按「项目范围」聚合（全部剧集的六铁律）。
 */
data class GateState(
    val assetsReviewPending: Int = 0,
    val shotsStoryboardErrors: Int = 0,
    val videoKeyVerified: Boolean = false,
    val budgetWithinLimit: Boolean = true,
)

/**
 * 第十一批（F6）：闸门判定结果（三条付费入口共用：手动入队 / AI 管线 / 开机自动恢复）。
 *
 * 分级语义（诚实设计，避免误伤既有预算确认流）：
 * - blocks = 硬阻断项（未评审资产 / 六铁律 error）——命中则不得进入付费路径；
 * - warnings = 仅提示项（Key 未验证 / 预算超限）——队列内部 401 暂停 / 预算暂停+确认弹窗
 *   是既有兜底，此处提前可见但不拦入口（拦了反而走不到预算确认流）。
 *
 * 数据源未接线/读取失败时按 blocks 处理（fail-closed，宁可多拦不可假放行）。
 */
data class GateBlockers(val blocks: List<String>, val warnings: List<String>) {
    val blocked: Boolean get() = blocks.isNotEmpty()

    /** 一行可读摘要（UI / AI 助手直接展示） */
    fun summary(): String = (blocks + warnings).joinToString("；")
}
