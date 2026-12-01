package com.dramafactory.app

import com.dramafactory.app.data.ProjectEntity
import com.dramafactory.app.ui.resolveProjectRef
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * ★N-4（真机实测回归）：AI 助手把项目名当 UUID 直灌上下文 → set_script 写幻影 episode 还报"已保存"。
 * 回归锁：resolveProjectRef 只接受真实 UUID 或真实项目名；垃圾字符串一律 null（app 端拒绝切换/写入）。
 */
class N4ProjectRefTest {

    private val p1 = ProjectEntity(project_id = "p_1", name = "雪夜镖局", created_at = 1L)
    private val p2 = ProjectEntity(project_id = "p_2", name = "真机冒烟", created_at = 2L)
    private val list = listOf(p1, p2)

    private val byId: suspend (String) -> ProjectEntity? = { id -> list.firstOrNull { it.project_id == id } }

    @Test
    fun `UUID 直接命中`() = runBlocking {
        assertEquals(p1, resolveProjectRef("p_1", byId, list))
    }

    @Test
    fun `项目名命中（含首尾空白）`() = runBlocking {
        assertEquals(p2, resolveProjectRef("  真机冒烟 ", byId, list))
    }

    @Test
    fun `垃圾字符串（名字+下划线拼接/不存在）返回 null —— 绝不接受`() = runBlocking {
        assertNull(resolveProjectRef("真机冒烟_ep1", byId, list))
        assertNull(resolveProjectRef("不存在的项目", byId, list))
    }

    @Test
    fun `null 与空串返回 null`() = runBlocking {
        assertNull(resolveProjectRef(null, byId, list))
        assertNull(resolveProjectRef("   ", byId, list))
    }
}
