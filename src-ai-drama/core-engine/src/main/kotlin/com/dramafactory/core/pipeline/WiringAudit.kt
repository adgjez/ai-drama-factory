package com.dramafactory.core.pipeline

import com.dramafactory.core.model.VideoParams
import com.dramafactory.core.quality.StoryboardGate

/**
 * 第十批：接线审计（Wiring Audit）。
 *
 * 本项目家族的头号病灶是「假完成」——引擎层 20+ 个 λ 注入点默认值全是「放行/空/恒等」，
 * 生产侧（RenderRuntime/AppGraph）忘接线时不报错、不告警、静默降级：
 * F1（prompt 恒空烧钱出随机画面）、F3（时代红线写死）、F10（自适应轮询是死代码）都属此类。
 *
 * 本模块提供两层防线：
 * 1. [WiringDefaults] —— 各注入点的「未接线默认实例」哨兵。DefaultRenderQueue 构造器默认值
 *    统一指向这些稳定实例，使「该属性是否仍为默认值」可用引用相等（===）判定；
 * 2. [WiringAudit] —— 只读审计报告（critical=付费止损/质量闸门缺失，warn=静默降级信号）。
 *
 * 审计本身不改任何行为（纯读取）；是否硬拦由队列的 enforceWiringAudit 开关决定
 * （生产接线置 true，单测保持默认 false，零行为变化）。
 */

/** 审计项：code 稳定标识（测试/UI 用它判定），message 为可读原因 */
data class WiringAuditItem(val code: String, val critical: Boolean, val message: String)

data class WiringAudit(val items: List<WiringAuditItem>) {
    /** 付费止损/质量闸门缺失——生产侧必须为 0，否则拒绝启动付费路径 */
    val criticalItems: List<WiringAuditItem> get() = items.filter { it.critical }
    /** 静默降级信号——允许运行但应可见（日志/UI 提示） */
    val warnItems: List<WiringAuditItem> get() = items.filter { !it.critical }
    val ok: Boolean get() = items.isEmpty()
}

/**
 * 「未接线」判定哨兵：DefaultRenderQueue 各 var 注入点的默认值统一引用这些稳定实例。
 * 全部 lambda 无捕获（无 this 引用），可安全共享为单实例。
 */
object WiringDefaults {
    val POLL_INTERVAL: suspend (Long) -> Long = { _ -> 30_000L }
    val SHOT_PROMPT_RESOLVER: suspend (String) -> Triple<String, String, String> = { _ -> Triple("", "", "") }
    val SHOT_KEYFRAME_RESOLVER: suspend (String) -> Pair<String?, String?> = { _ -> null to null }
    val SHOT_ASSET_IMAGE_RESOLVER: suspend (String) -> List<String> = { _ -> emptyList() }
    val SHOT_REFERENCE_VIDEO_RESOLVER: suspend (String) -> String? = { _ -> null }
    val FIDELITY_GATE_ENTRY: suspend (String) -> StoryboardGate.Entry? = { _ -> null }
    val CATALOG_APPROVED_IDS: suspend (String) -> Set<String> = { _ -> emptySet() }
    val CATALOG_REJECTED_IDS: suspend (String) -> Set<String> = { _ -> emptySet() }
    val CATALOG_KNOWN_IDS: suspend (String) -> Set<String>? = { _ -> null }
    val STORYBOARD_BLOCKED: suspend (String) -> Boolean? = { _ -> null }
    val OPENING_FRAME: suspend (String) -> String? = { _ -> null }
    val VIDEO_PARAMS: suspend (String) -> VideoParams? = { _ -> null }
    val SHOT_SCENE_CONTEXT: suspend (String) -> String = { "" }
    val SHOT_CINEMATIC: suspend (String) -> String = { "" }
    val SHOT_DURATION: suspend (String) -> Double = { 0.0 }
    val RECORDED_REMOTE_URL_OF: suspend (String) -> String? = { _ -> null }
    val REMOTE_URL_RECORDER: suspend (String, String) -> Unit = { _, _ -> }
    val CLIP_FILE_CHECKER: (String, Long) -> Boolean = { _, _ -> true }
}
