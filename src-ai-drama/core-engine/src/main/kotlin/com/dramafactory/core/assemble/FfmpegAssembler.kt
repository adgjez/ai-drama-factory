package com.dramafactory.core.assemble

import java.io.File

/**
 * FFmpeg拼接管理器 —— 三级策略（架构§1.3 / 决议Q5+S2冒烟）：
 *   1. 快路径：所有片段编码参数一致 → concat -c copy，秒级完成；
 *   2. 归一化路径：混合分辨率/帧率 → scale+pad 到448x832 + 硬编(h264_mediacodec，端侧)/libx264(JVM)；
 *   3. 降级路径：耗时>10分钟或OOM → 分段导出（每8镜一段），云端组装接口预留。
 *
 * **连续剧禁去头（pavo head_trim 教训，v1.8.0 固化）**：拼接阶段绝不对任意镜（含首镜）
 * 开头做 `-ss` 裁剪——首句台词常落开场 0.5s，裁头必切对白。本管理器只做整体 concat/
 * 归一化，不带任何裁头逻辑；如需去黑场/静音，由上游在每镜内部（尾部 pad）处理，不在此裁。
 *
 * 执行器抽象：端侧为FFmpegKit调用器；JVM测试用命令行ffmpeg桩。
 */
class FfmpegAssembler(
    /** ffmpeg可执行器；JVM默认命令行ffmpeg。返回(exitCode, stderr尾部) */
    private val executor: (args: List<String>) -> Pair<Int, String> = ::execFfmpeg,
    private val isAndroid: Boolean = false,
    private val timeoutWarnMs: Long = 10 * 60_000L,
    /** ★P2-1 修复：同规格探测（ffprobe）。返回 (width,height,fps)，null=探测不可用/失败。
     *  旧版 allSameSpec 是「文件非空即同规格」的失真桩：混合规格走快路径 concat copy
     *  必然失败再回落归一化，白烧一次失败。接入 prober 后：任一镜探测不到 → 不走快路径（安全侧偏慢，
     *  绝不把混合规格当同规格）；全部探到且一致 → 快路径。 */
    private val specProber: (File) -> Triple<Int, Int, Int>? = { null },
) {

    enum class Strategy(val label: String) {
        CONCAT_COPY("concat-copy"),
        NORMALIZE("mediacodec归一化"),
        SEGMENTED("分段导出");
    }

    sealed class AssembleResult {
        data class Success(val output: File, val strategy: Strategy, val elapsedMs: Long) : AssembleResult()
        data class Segmented(val parts: List<File>, val elapsedMs: Long) : AssembleResult()
        data class Failure(val strategy: Strategy, val message: String) : AssembleResult()
    }

    /**
     * 主入口：自动选级。segments全部存在且非空才尝试。
     */
    fun assemble(clips: List<File>, output: File): AssembleResult {
        require(clips.isNotEmpty()) { "无镜片段可拼接" }
        val t0 = System.currentTimeMillis()

        // 一级快路径：同规格 → concat copy
        if (allSameSpec(clips)) {
            val listFile = File.createTempFile("concat", ".txt").apply { writeText(
                clips.joinToString("\n") { "file '${it.absolutePath}'" }) }
            val r = executor(listOf("-y", "-f", "concat", "-safe", "0", "-i", listFile.absolutePath,
                "-c", "copy", output.absolutePath))
            if (r.first == 0 && output.length() > 0)
                return AssembleResult.Success(output, Strategy.CONCAT_COPY, System.currentTimeMillis() - t0)
        }

        // 二级归一化路径：scale+pad 到448x832 + 硬编（端侧h264_mediacodec / JVM libx264）
        // 先拼成一段临时归一化中间产物再concat（简化实现）
        val vcodec = if (isAndroid) "h264_mediacodec" else "libx264"
        val normOut = File(output.parentFile, "${output.nameWithoutExtension}_norm.mp4")
        val filter = clips.indices.joinToString(";") { i ->
            "[$i:v]scale=448:832:force_original_aspect_ratio=decrease,pad=448:832:(ow-iw)/2:(oh-ih)/2,setsar=1[v$i]"
        } + ";" + clips.indices.joinToString("") { "[v$it]" } + "concat=n=${clips.size}:v=1:a=0[vout]"
        val args = mutableListOf("-y")
        clips.forEach { args += listOf("-i", it.absolutePath) }
        args += listOf("-filter_complex", filter, "-map", "[vout]", "-c:v", vcodec,
            "-b:v", "2M", "-r", "24", normOut.absolutePath)
        val r2 = executor(args)
        if (r2.first == 0 && normOut.length() > 0 && System.currentTimeMillis() - t0 < timeoutWarnMs)
            return AssembleResult.Success(normOut, Strategy.NORMALIZE, System.currentTimeMillis() - t0)

        // 三级降级路径：分段导出（每8镜一段）——云端组装预留接口 Assembler.cloud()
        val parts = clips.chunked(8).mapIndexedNotNull { idx, chunk ->
            val part = File(output.parentFile, "${output.nameWithoutExtension}_part$idx.mp4")
            val pf = File.createTempFile("part$idx", ".txt").apply {
                writeText(chunk.joinToString("\n") { "file '${it.absolutePath}'" })
            }
            val pr = executor(listOf("-y", "-f", "concat", "-safe", "0", "-i", pf.absolutePath,
                "-c", "copy", part.absolutePath))
            if (pr.first == 0 && part.length() > 0) part else null
        }
        return if (parts.isNotEmpty()) AssembleResult.Segmented(parts, System.currentTimeMillis() - t0)
        else AssembleResult.Failure(Strategy.SEGMENTED, "三级策略均失败：${r2.second.take(200)}")
    }

    /** ★P2-1 修复：同规格判定诚实化。
     *  - 有任一镜非空但探测不可用（specProber 返回 null）→ 判「非同规格」，走归一化（宁可慢不可错）；
     *  - 全部探测成功且 (width,height,fps) 一致 → 快路径 concat copy；
     *  - 旧实现「只要非空就判同规格」的失真桩已删除。 */
    private fun allSameSpec(clips: List<File>): Boolean {
        if (clips.any { !it.exists() || it.length() <= 0 }) return false
        val specs = clips.map { specProber(it) }
        if (specs.any { it == null }) return false
        return specs.all { it == specs.first() }
    }

    // ============ 成片色彩统一（对齐 pavo color_grade：统一色彩分级）============
    // G 子模块：对所有镜应用统一色彩分级，保证全片光照/色调一致。
    // 复用已有拼接管理器：assemble 前先对每镜 grade，再走 assemble 三级策略。

    /**
     * 对单镜应用统一色彩分级（纯滤镜，快速）。
     * @param input 镜片段
     * @param output 分级后输出
     * @param grade 分级配方（见 [ColorGradePreset]）
     * @return (exitCode, stderr尾部)；exitCode==0 且 output>0 视为成功。
     */
    fun gradeClip(input: File, output: File, grade: ColorGradePreset = ColorGradePreset.CINEMA): Pair<Int, String> {
        if (!input.exists() || input.length() == 0L) return 1 to "input missing/empty"
        val filter = grade.filter
        val args = listOf("-y", "-i", input.absolutePath, "-vf", filter, "-c:v", "libx264", "-crf", "18", "-preset", "veryfast", "-c:a", "copy", output.absolutePath)
        val r = executor(args)
        return if (r.first == 0 && output.length() > 0) 0 to r.second else r
    }

    /**
     * 对整集镜片段批量分级（每镜落新文件，返回有序分级后列表）。
     * 任一镜失败则整体失败（整集色彩不统一不如不做）。
     */
    fun gradeBatch(clips: List<File>, outDir: File, grade: ColorGradePreset = ColorGradePreset.CINEMA): AssembleResult {
        if (clips.isEmpty()) return AssembleResult.Failure(Strategy.NORMALIZE, "无镜片段可分级")
        outDir.mkdirs()
        val graded = clips.mapIndexedNotNull { idx, clip ->
            val out = File(outDir, "graded_%03d.mp4".format(idx))
            val r = gradeClip(clip, out, grade)
            if (r.first == 0 && out.length() > 0) out else null
        }
        return if (graded.size == clips.size) {
            // 复用主入口将这些分级后片段拼接成片
            assemble(graded, File(outDir, "graded_assembled.mp4"))
        } else {
            AssembleResult.Failure(Strategy.NORMALIZE, "色彩分级有 ${clips.size - graded.size} 镜失败")
        }
    }

    /** 统一色彩分级配方（对齐 pavo color_grade：cinematic 统一调色）。 */
    enum class ColorGradePreset(val filter: String) {
        /** 电影感：轻微提对比+暖调+色彩统一（pavo 默认） */
        CINEMA("eq=contrast=1.08:brightness=-0.02:saturation=1.06,colortemperature=warm=0.06,format=yuv420p"),
        /** 冷调（夜戏/冷兵器） */
        COOL("eq=contrast=1.06:saturation=1.04,colortemperature=warm=-0.08,format=yuv420p"),
        /** 暖调（日戏/火烛） */
        WARM("eq=contrast=1.06:saturation=1.08,colortemperature=warm=0.12,format=yuv420p"),
        /** 中性（仅统一色彩空间，不改观感） */
        NEUTRAL("format=yuv420p"),
    }

    companion object {
        /** ★P2-2 修复：JVM 命令行 ffmpeg 单条命令默认执行超时（与端上 MovieAssembler 30 分钟 latch 同量级）。
         *  旧实现 waitFor() 无界：ffmpeg 卡死（坏源/编码挂起）→ 整个 JVM 永久挂起。 */
        const val EXEC_TIMEOUT_MS = 30 * 60_000L

        /** JVM命令行ffmpeg执行器（测试桩/服务器调试用）。★P2-2：输出读取与等待均有界。 */
        fun execFfmpeg(args: List<String>, timeoutMs: Long = EXEC_TIMEOUT_MS): Pair<Int, String> {
            val proc = ProcessBuilder(listOf("ffmpeg") + args)
                .redirectErrorStream(true).start()
            // P2-2：输出在独立守护线程读取（否则 readText 本身会先于 waitFor 挂死），主线程带超时等待
            val outRef = java.util.concurrent.atomic.AtomicReference("")
            val reader = Thread {
                try { outRef.set(proc.inputStream.bufferedReader().readText()) } catch (e: Exception) { /* 进程被杀/流关闭 */ }
            }.apply { isDaemon = true; start() }
            val finished = proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                reader.join(2_000)
                return -1 to "ffmpeg timeout: ${timeoutMs}ms 内未结束，已强杀。stderr尾部=${outRef.get().takeLast(500)}"
            }
            reader.join()
            return proc.exitValue() to outRef.get().takeLast(2000)
        }
    }
}
