package com.dramafactory.core.orchestrate

import kotlin.test.Test
import kotlin.test.assertTrue

/** ★N-4 回归锁：提示词必须教会 LLM「open_project 可用项目名」+ 写前核对项目名（防幻影写入） */
class StreamingAssistantPromptTest {

    @Test
    fun `open_project 文档说明名字可用且不要猜 UUID（N-4）`() {
        val p = StreamingAssistant.SYSTEM_PROMPT
        assertTrue(p.contains("id 填项目名或 UUID 都行"), "提示词必须说明 open_project 的 id 可用项目名")
        assertTrue(p.contains("不要猜 UUID"), "提示词必须禁止 LLM 猜 UUID")
    }

    @Test
    fun `硬规则含写前核对项目名（N-4：set_script 只写当前打开项目）`() {
        val p = StreamingAssistant.SYSTEM_PROMPT
        assertTrue(p.contains("set_script 只写「当前打开的项目」"), "必须声明 set_script 的目标项目语义")
        assertTrue(p.contains("先 open_project(id=项目名)"), "必须先切项目再动作的顺序规则")
    }
}
