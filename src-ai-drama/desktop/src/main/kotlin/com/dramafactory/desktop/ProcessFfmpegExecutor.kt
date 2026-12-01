package com.dramafactory.desktop

import com.dramafactory.core.assemble.MovieAssemblerExecutor
import java.io.File

/**
 * 桌面端 ffmpeg 执行器：调系统 ffmpeg 二进制（Process）。
 * 实现 MovieAssemblerExecutor：收 ffmpeg 参数列表，返回 (exitCode, outputText)。
 * 本机已确认 /usr/local/bin/ffmpeg 7.0.2 存在。
 */
class ProcessFfmpegExecutor(
    /** ★P2-2：单条 ffmpeg 命令执行超时（默认30分钟，与端上 MovieAssembler latch 同量级） */
    private val timeoutMs: Long = 30 * 60_000L,
) : MovieAssemblerExecutor {
    private val bin = detectFfmpeg()

    private fun detectFfmpeg(): String {
        for (c in listOf("ffmpeg", "/usr/local/bin/ffmpeg", "/usr/bin/ffmpeg")) {
            runCatching {
                if (ProcessBuilder(c, "-version").start().waitFor() == 0) return c
            }
        }
        return "ffmpeg"
    }

    override fun execute(args: List<String>): Pair<Int, String> {
        val cmd = listOf(bin) + args
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        // ★P2-2 修复：输出在独立守护线程读取（否则 readText 先于 waitFor 挂死），等待带超时。
        // 旧实现 waitFor() 无界：ffmpeg 卡死（坏源/编码挂起）→ 桌面端永久挂起。
        val outRef = java.util.concurrent.atomic.AtomicReference("")
        val reader = Thread {
            try { outRef.set(p.inputStream.bufferedReader().readText()) } catch (e: Exception) { /* 进程被杀/流关闭 */ }
        }.apply { isDaemon = true; start() }
        val finished = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!finished) {
            p.destroyForcibly()
            reader.join(2_000)
            return -1 to "ffmpeg timeout: ${timeoutMs}ms 内未结束，已强杀。stderr尾部=${outRef.get().takeLast(500)}"
        }
        reader.join()
        return p.exitValue() to outRef.get()
    }
}
