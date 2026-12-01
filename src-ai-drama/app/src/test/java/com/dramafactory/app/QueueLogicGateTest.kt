// 第十一批（F6 真实接线）：手动入队入口的闸门回归锁（app 层，JVM 可跑）。
// 验证 QueueLogic.gateBlockersProvider 的三条语义：
//  1) blocks 非空 → 不入队（queue.enqueueEpisode 绝不被调），enqueueError 展示可读阻断原因；
//  2) 仅 warnings（Key/预算提示项）→ 不拦，正常入队（既有预算确认流不被误杀）；
//  3) 未注入（默认全放行）→ 旧行为保持（既有单测/降级路径零影响）。
package com.dramafactory.app

import com.dramafactory.core.model.BudgetUsage
import com.dramafactory.core.model.GateBlockers
import com.dramafactory.core.model.QueueSnapshot
import com.dramafactory.core.model.ShotMeta
import com.dramafactory.core.pipeline.DefaultBudgetGuard
import com.dramafactory.core.provider.BudgetGuard
import com.dramafactory.core.provider.RenderQueue
import com.dramafactory.app.ui.QueueLogic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class QueueLogicGateTest {

    /** 记录型假队列：仅记录 enqueue 调用 */
    private class RecordingQueue : RenderQueue {
        val enqueuedEpisodes = mutableListOf<String>()
        override val state: StateFlow<QueueSnapshot> = MutableStateFlow(QueueSnapshot())
        override suspend fun enqueueEpisode(episodeId: String, shots: List<ShotMeta>) {
            enqueuedEpisodes += episodeId
        }
        override suspend fun pause() {}
        override suspend fun resume(confirmedByUser: Boolean) {}
        override fun cancelShot(shotId: String) {}
    }

    private fun logicFor(gate: suspend (String) -> GateBlockers = { GateBlockers(emptyList(), emptyList()) }):
        Pair<QueueLogic, RecordingQueue> {
        val rec = RecordingQueue()
        val logic = QueueLogic(rec, DefaultBudgetGuard() as BudgetGuard)
        logic.gateBlockersProvider = gate
        return logic to rec
    }

    private val shots = listOf(ShotMeta("s1", "ep1", "台词"))

    @Test
    fun `F6_闸门blocks非空_手动入队被拒且原因可读`() = runBlocking {
        val (logic, rec) = logicFor {
            GateBlockers(
                blocks = listOf("有 3 个资产未评审，请到资产页完成保留/重生成（花钱前人工闸门）"),
                warnings = listOf("预算已到上限（可调整上限或确认后继续）"),
            )
        }
        logic.enqueue("ep1", shots)
        assertTrue(rec.enqueuedEpisodes.isEmpty(), "blocks 非空绝不调 queue.enqueueEpisode")
        val err = logic.state.value.enqueueError
        assertEquals(true, err?.startsWith("闸门未过：") == true, "阻断原因须进 enqueueError，实际=$err")
        assertEquals(true, err?.contains("3 个资产未评审") == true, "阻断明细须可读，实际=$err")
    }

    @Test
    fun `F6_仅warnings不拦_预算确认流不被误杀`() = runBlocking {
        val (logic, rec) = logicFor {
            GateBlockers(
                blocks = emptyList(),
                warnings = listOf("视频通道 Key 未验证（提交若 401 队列将自动暂停）",
                    "预算已到上限（可调整上限或确认后继续）"),
            )
        }
        logic.enqueue("ep1", shots)
        assertEquals(listOf("ep1"), rec.enqueuedEpisodes, "仅 warning 必须放行（既有 401/预算暂停兜底仍在队列内）")
        assertNull(logic.state.value.enqueueError)
    }

    @Test
    fun `F6_未注入判定器_旧行为保持放行`() = runBlocking {
        val rec = RecordingQueue()
        val logic = QueueLogic(rec, DefaultBudgetGuard() as BudgetGuard)
        // 不注入 gateBlockersProvider → 默认全放行
        logic.enqueue("ep1", shots)
        assertEquals(listOf("ep1"), rec.enqueuedEpisodes, "未接线 = 旧行为（零影响）")
    }
}
