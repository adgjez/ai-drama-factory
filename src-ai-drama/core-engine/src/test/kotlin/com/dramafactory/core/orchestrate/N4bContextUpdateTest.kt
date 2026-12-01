package com.dramafactory.core.orchestrate

import com.dramafactory.core.model.ChatRequest
import com.dramafactory.core.model.ChatResponse
import com.dramafactory.core.provider.TextProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ★N-4b（真机实测回归）：StreamingAssistant 被 App 缓存复用，旧 actionContext（构建时捕获）
 * 会一直挡死 set_script 等 CONTEXT_REQUIRED 动作——即使 new_project 已执行、项目已就位。
 * 回归锁：updateContext 热更后，同实例的 set_script 必须按新上下文通过。
 */
class N4bContextUpdateTest {

    private fun fakeProvider(reply: String): TextProvider = object : TextProvider {
        override val id: String = "fake"
        override suspend fun chat(req: ChatRequest) = ChatResponse("unused", "")
        override fun streamChat(req: ChatRequest): Flow<String> = flowOf(reply)
    }

    // ★[ACT] 标记必须独立成行（parseActions 按行匹配 startsWith(MARK)）——正文后另起一行
    private val scriptAct = "好的\n[ACT] set_script | text=${"x".repeat(120)}"

    @Test
    fun `无项目上下文时 set_script 被挡；updateContext 后同实例放行且带上新项目（N-4b）`() = runBlocking {
        var seenEnvs = mutableListOf<ActionEnvelope>()
        val sa = StreamingAssistant(
            fakeProvider(scriptAct), "fake",
            envelopeHandler = { env -> seenEnvs += env; ActionResult(env.actionId, ActionStatus.SUCCEEDED, "ok") },
        )
        // 初始：无项目上下文 → 信封 fail-closed 拒绝（不触达 envelopeHandler）
        val first = sa.sayStreaming("存剧本").first { it is StreamChunk.Done } as StreamChunk.Done
        assertTrue(first.fullText.contains("缺少项目上下文"), "应被挡：${first.fullText}")
        assertEquals(0, seenEnvs.size)

        // 热更上下文（模拟 new_project 后 App 调 updateContext）
        sa.updateContext(ActionContext(projectId = "p_1", episodeId = "p_1_ep1"))
        val second = sa.sayStreaming("再存一次").first { it is StreamChunk.Done } as StreamChunk.Done
        assertEquals(1, seenEnvs.size, "updateContext 后 set_script 必须解码通过")
        assertEquals("p_1", seenEnvs.single().projectId)
        assertEquals("p_1_ep1", seenEnvs.single().episodeId)
        assertTrue(second.fullText.contains("ok"), "应执行成功：${second.fullText}")
    }

    @Test
    fun `updateContext 保留幂等键去重集合（只换项目与集）（N-4b）`() = runBlocking {
        var blockedCount = 0
        val sa = StreamingAssistant(
            fakeProvider("x\n[ACT] gen_shots | idempotencyKey=K1"),
            "fake",
            envelopeHandler = { env -> ActionResult(env.actionId, ActionStatus.SUCCEEDED, "ok") },
            idempotencyStore = FakeIdempotencyStore(),
        )
        sa.updateContext(ActionContext(projectId = "p_a", episodeId = "p_a_ep1"))
        sa.sayStreaming("一次").collect {}
        sa.updateContext(ActionContext(projectId = "p_b", episodeId = "p_b_ep1"))
        val second = sa.sayStreaming("换项目再来").first { it is StreamChunk.Done } as StreamChunk.Done
        // 同一幂等键 K1 已见过 → 第二个被挡（证明去重集合没被 updateContext 清掉）
        assertTrue(second.fullText.contains("未完成") || second.fullText.contains("已处理过"),
            "幂等键应跨项目上下文保留：${second.fullText}")
    }

    private class FakeIdempotencyStore : ActionIdempotencyStore {
        private val seen = mutableSetOf<String>()
        override suspend fun reserve(key: String) = seen.add(key)
        override suspend fun complete(key: String) {}
        override suspend fun release(key: String) { seen.remove(key) }
    }
}
