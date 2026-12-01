package com.dramafactory.app.ui

import com.dramafactory.core.model.BudgetUsage
import com.dramafactory.core.model.GateBlockers
import com.dramafactory.core.model.QueueSnapshot
import com.dramafactory.core.model.ShotMeta
import com.dramafactory.core.provider.BudgetGuard
import com.dramafactory.core.provider.RenderQueue
import com.dramafactory.core.quality.RenderPreflight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * 渲染队列页ViewModel逻辑——与Android解耦，JVM可单测。
 *
 * 职责：
 * - 展示每集渲染进度（queue.state快照 + 本地镜状态列表轮询刷新）；
 * - 暂停/恢复/取消按钮 → RenderQueue对应方法；
 * - 预算确认弹窗：enqueueEpisode后若队列因budget_exceeded暂停 → 弹确认框，
 *   用户点「继续渲染」→ resume(confirmedByUser=true)，对齐DefaultRenderQueue
 *   的budgetConfirmed一次性放行语义（P1-5）；
 * - RECONCILE镜人工处置：重试（重置为PENDING续跑）/放弃（标BLOCKED终态）。
 */
class QueueLogic(
    private val queue: RenderQueue,
    private val budgetGuard: BudgetGuard,
) {

    /** 队列页状态 */
    data class UiState(
        val snapshot: QueueSnapshot = QueueSnapshot(),
        val usage: BudgetUsage = BudgetUsage(0, 50),
        /** 镜状态机实时刷新：shotId → 状态名 */
        val shotStates: Map<String, String> = emptyMap(),
        /** 失败/放弃/对账原因：shotId → 原因文本（仅 FAILED/BLOCKED/RECONCILE 有意义） */
        val shotReasons: Map<String, String?> = emptyMap(),
        /** 待用户确认预算超限（弹窗可见位） */
        val showBudgetConfirm: Boolean = false,
        /** 待人工处置的RECONCILE镜头（对话框数据）：shotId → 原因 */
        val reconcileShot: Pair<String, String>? = null,
        val enqueueError: String? = null,
        /** v1.9.18：待确认删除的镜头（删除是不可逆操作，需二次确认） */
        val pendingDelete: String? = null,
        /** v1.9.18：待确认清空本集队列 */
        val showClearConfirm: Boolean = false,
        /** v1.9.20：storyboard_gate 暂停时，列出哪几镜 sb_check 报 error 及原因（根因直显，省去抓 logcat） */
        val storyboardBlockDetail: List<Pair<String, String>> = emptyList(),
        /** 第七批：渲染前预检结果（零付费；null = 尚未刷新或读取失败） */
        val preflight: RenderPreflight.Report? = null,
    ) {
        /** 第七批：预检摘要扁平投影（可渲镜数 / 阻断镜数 / 警告数 / issue 列表） */
        val preflightRenderable: Int get() = preflight?.renderable ?: 0
        val preflightBlocked: Int get() = preflight?.blockedShots ?: 0
        val preflightWarnings: Int get() = preflight?.warningShots ?: 0
        val preflightIssues: List<RenderPreflight.Issue> get() = preflight?.issues.orEmpty()
    }

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> get() = _state

    private var watchJob: Job? = null
    /** RECONCILE处置回调：retry=true重置PENDING / false标BLOCKED。由App层注入Room写实现 */
    var onReconcileResolve: suspend (shotId: String, retry: Boolean) -> Unit = { _, _ -> }
    /** 镜状态读取器：App层注入Room查询（shotId→(状态名, 原因)），供轮询刷新 */
    var shotStateReader: suspend () -> Map<String, Pair<String, String?>> = { emptyMap() }
    /** v1.9.18：删除单镜（shots + render_tasks 全清，彻底移除该镜） */
    var onDeleteShot: suspend (shotId: String) -> Unit = { }
    /** v1.9.18：重试失败/已放弃的镜——重置为 PENDING 并清失败原因，队列续跑 */
    var onRetryShot: suspend (shotId: String) -> Unit = { }
    /** v1.9.18：清空本集队列（仅清 render_tasks，保留 shots 分镜数据） */
    var onClearQueue: suspend (episodeId: String) -> Unit = { }
    /** v1.9.20：storyboard_gate 详情读取器——App层注入（查 shots.sb_check 含 error 的镜 → (shotId, 原因码)） */
    var storyboardBlockReader: suspend (episodeId: String) -> List<Pair<String, String>> = { emptyList() }
    /** 第七批：渲染前预检读取器——App层注入（本集分镜 + 项目资产 + 预算剩余 → RenderPreflight.Report） */
    var preflightReader: suspend () -> RenderPreflight.Report? = { null }
    /**
     * ★第十一批（F6）：付费入口四闸门判定器——App层注入（读 Room 的 RenderRuntime.gateBlockersForEpisode）。
     * 默认「全放行」保持既有单测/未接线行为（与 preflightReader 同款可注入设计）；
     * enqueue 前调用：blocks 非空 → 不入队，enqueueError 展示可读阻断原因；warnings 不拦。
     */
    var gateBlockersProvider: suspend (episodeId: String) -> GateBlockers =
        { GateBlockers(emptyList(), emptyList()) }

    /** 订阅队列快照+预算用量，并启动镜状态轮询（2s一次，页面离开时stopWatching） */
    fun startWatching(scope: CoroutineScope) {
        stopWatching()
        watchJob = scope.launch {
            while (true) {
                val base = _state.value
                val read = runCatching { shotStateReader() }.getOrDefault(emptyMap())
                // v1.9.20：storyboard_gate 暂停时拉取失败镜详情（仅该暂停态需查库，避免无谓 IO）
                val paused = queue.state.value.pausedReason
                val blockDetail = if (paused == "storyboard_gate") {
                    val epId = queue.state.value.episodeId ?: ""
                    runCatching { storyboardBlockReader(epId) }.getOrDefault(emptyList())
                } else emptyList()
                _state.value = base.copy(
                    snapshot = queue.state.value,
                    usage = budgetGuard.usage.value,
                    shotStates = read.mapValues { it.value.first },
                    shotReasons = read.mapValues { it.value.second },
                    storyboardBlockDetail = blockDetail,
                )
                // budget_exceeded暂停且尚未确认 → 触发预算确认弹窗（对齐resume(confirmed)放行位）
                if (queue.state.value.pausedReason == "budget_exceeded" && !_state.value.showBudgetConfirm) {
                    _state.value = _state.value.copy(showBudgetConfirm = true)
                }
                delay(2000)
            }
        }
    }

    fun stopWatching() { watchJob?.cancel(); watchJob = null }

    /** 入队一集。shots由分镜层供给 */
    suspend fun enqueue(episodeId: String, shots: List<ShotMeta>) {
        // ★第十一批（F6）：付费入口先过四闸门（blocks 非空 → 不入队，可读原因进 enqueueError；
        // warnings 不拦——预算/Key 的既有队列内 401/预算暂停兜底仍生效）。判定器读取异常按阻断处理（fail-closed）。
        val gate = runCatching { gateBlockersProvider(episodeId) }
            .getOrElse { GateBlockers(listOf("闸门检查失败（${it.message}）：fail-closed 不入队"), emptyList()) }
        if (gate.blocked) {
            _state.value = _state.value.copy(enqueueError = "闸门未过：" + gate.summary())
            return
        }
        runCatching { queue.enqueueEpisode(episodeId, shots) }
            .onFailure { _state.value = _state.value.copy(enqueueError = it.message ?: "入队失败") }
    }

    /** 手动暂停 */
    suspend fun pause() = queue.pause()

    /** 普通恢复（非预算原因） */
    suspend fun resume() = queue.resume(confirmedByUser = false)

    /** 取消单镜 */
    fun cancelShot(shotId: String) = queue.cancelShot(shotId)

    /**
     * 第六轮：注入分镜关键帧（图生视频）解析器到渲染队列。
     * shotId → (firstImageUri, lastImageUri)；两者齐备则走 AgnesVideoAdapter keyframes 模式。
     */
    fun setKeyframeResolver(resolver: suspend (shotId: String) -> Pair<String?, String?>) {
        (queue as? com.dramafactory.core.pipeline.DefaultRenderQueue)?.shotKeyframeResolver = resolver
    }

    /**
     * 第六轮：注入视频参考（video reference）解析器到渲染队列。
     * 仅当供应商模型标记 supportsVideoReference=true 时上游才填充此值。
     */
    fun setReferenceVideoResolver(resolver: suspend (shotId: String) -> String?) {
        (queue as? com.dramafactory.core.pipeline.DefaultRenderQueue)?.shotReferenceVideoResolver = resolver
    }

    /**
     * v1.7.2：注入「角色/场景资产参考图」解析器（套用 pavo 锁脸逻辑）。
     * shotId → 该镜应注入视频生成的资产参考图 URI 列表；空列表=不注入。
     */
    fun setAssetImageResolver(resolver: suspend (shotId: String) -> List<String>) {
        (queue as? com.dramafactory.core.pipeline.DefaultRenderQueue)?.shotAssetImageResolver = resolver
    }

    /** 预算确认弹窗：「继续渲染」（确认放行，越过预算门提交一镜） */
    suspend fun confirmBudget() {
        _state.value = _state.value.copy(showBudgetConfirm = false)
        queue.resume(confirmedByUser = true)
    }

    /** 预算确认弹窗：「暂不渲染」（保持暂停） */
    fun dismissBudgetConfirm() {
        _state.value = _state.value.copy(showBudgetConfirm = false)
    }

    /** 打开某RECONCILE镜的人工处置对话框 */
    fun openReconcileDialog(shotId: String, reason: String) {
        _state.value = _state.value.copy(reconcileShot = shotId to reason)
    }

    /** 处置：retry=true → 重置PENDING续跑；false → 放弃（BLOCKED终态，绝不自动翻转） */
    suspend fun resolveReconcile(retry: Boolean) {
        val shot = _state.value.reconcileShot?.first ?: return
        onReconcileResolve(shot, retry)
        _state.value = _state.value.copy(reconcileShot = null)
        if (retry) queue.resume(confirmedByUser = true)   // 续跑队列剩余镜
    }

    fun dismissReconcileDialog() {
        _state.value = _state.value.copy(reconcileShot = null)
    }

    // ---------------- v1.9.18：队列管理（删除 / 重试 / 清空） ----------------

    /** 请求删除某镜——打开二次确认（删除不可逆，不直接执行） */
    fun requestDeleteShot(shotId: String) {
        _state.value = _state.value.copy(pendingDelete = shotId)
    }

    fun dismissDeleteShot() {
        _state.value = _state.value.copy(pendingDelete = null)
    }

    /** 确认删除：先取消该镜（防 worker 正在跑），再清 shots + render_tasks */
    suspend fun confirmDeleteShot() {
        val shot = _state.value.pendingDelete ?: return
        queue.cancelShot(shot)
        onDeleteShot(shot)
        _state.value = _state.value.copy(pendingDelete = null)
    }

    /** 重试失败/已放弃的镜：重置为 PENDING 并清失败原因，随后续跑队列 */
    suspend fun retryShot(shotId: String) {
        onRetryShot(shotId)
        queue.resume(confirmedByUser = true)
    }

    /** 请求清空本集队列——打开二次确认 */
    fun requestClearQueue() {
        _state.value = _state.value.copy(showClearConfirm = true)
    }

    fun dismissClearQueue() {
        _state.value = _state.value.copy(showClearConfirm = false)
    }

    /** 确认清空：仅清 render_tasks，shots 分镜数据保留（可重新入队渲染） */
    suspend fun confirmClearQueue(episodeId: String) {
        onClearQueue(episodeId)
        _state.value = _state.value.copy(showClearConfirm = false)
    }

    fun clearEnqueueError() {
        _state.value = _state.value.copy(enqueueError = null)
    }

    // ---------------- 第七批：渲染前预检 ----------------

    /** 刷新预检结果；读取失败保留上一次结果（不把 UI 打成空白） */
    suspend fun refreshPreflight() {
        val report = runCatching { preflightReader() }.getOrNull() ?: return
        _state.value = _state.value.copy(preflight = report)
    }
}

/**
 * 暂停原因码 → 用户可读中文（第五批：队列页不再直出内部码）。
 *
 * 纯 Kotlin、不依赖 Android，可被 JVM 单测覆盖；未知原因码保留在括号内，避免吞掉排障信息。
 * 返回 null 表示未暂停（reason 为空白）。
 */
internal fun pausedReasonText(reason: String?): String? {
    val code = reason?.trim().orEmpty()
    if (code.isEmpty()) return null
    return when {
        code == "budget_exceeded" -> "预算已到上限，可调整上限或确认后继续"
        code == "auth_401" -> "密钥失效，请到设置页更新后恢复"
        code == "storyboard_gate" -> "分镜未过审，需回分镜页修复后重新入队"
        code == "manual" -> "手动暂停"
        // ★第十批：接线审计拦截——缺口明细直接展示给用户（不再静默降级）
        code.startsWith("wiring_incomplete") -> {
            val detail = code.removePrefix("wiring_incomplete").removePrefix(":").trim()
            "接线不完整，渲染已拦截（不会发起任何付费提交）" + if (detail.isEmpty()) "" else "：$detail"
        }
        else -> "未知原因（$code）"
    }
}
