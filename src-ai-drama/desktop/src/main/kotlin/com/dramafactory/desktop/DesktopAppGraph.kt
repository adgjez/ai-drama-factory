package com.dramafactory.desktop

import com.dramafactory.core.assemble.MovieAssembler
import com.dramafactory.core.assemble.MovieAssemblerImpl
import com.dramafactory.core.model.ImageGenRequest
import com.dramafactory.core.model.PollResult
import com.dramafactory.core.model.ProviderError
import com.dramafactory.core.model.VideoSubmitRequest
import com.dramafactory.core.orchestrate.DefaultAiOrchestrator
import com.dramafactory.core.orchestrate.DefaultAiOrchestrator.AiAsset
import com.dramafactory.core.orchestrate.DefaultAiOrchestrator.AiShot
import com.dramafactory.core.orchestrate.DefaultAiOrchestrator.AuditResult
import com.dramafactory.core.pipeline.DefaultRenderQueue
import com.dramafactory.core.provider.AgnesProvider
import com.dramafactory.core.provider.ChineseAudioInjector
import com.dramafactory.core.provider.KeyVault
import com.dramafactory.core.provider.TextModelRouter
import com.dramafactory.core.quality.AiStoryboardDirector
import com.dramafactory.core.quality.AssetPromptBuilder
import com.dramafactory.core.quality.EraDetector
import com.dramafactory.core.quality.LlmAssetExtractor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * 桌面端内存数据底座（无 Android Room 依赖）。
 * 单例持有项目、集、分镜等状态，并提供类似 AppGraph 的单例依赖。
 */
object DesktopAppGraph {

    lateinit var keyVault: KeyVault
        private set
    lateinit var textModelRouter: TextModelRouter
        private set
    lateinit var movieAssembler: MovieAssembler
        private set
    lateinit var aiOrchestrator: DefaultAiOrchestrator
        private set
    /** ★F7：Agnes 实例提升为对象属性——轮询/下载成员函数（pollTask/downloadClip）与 AI 五阶段共用 */
    lateinit var agnes: AgnesProvider
        private set

    // 内存数据表
    val projects = ConcurrentHashMap<String, String>() // id -> name
    val episodes = ConcurrentHashMap<String, String>() // epId -> scriptText
    val renderTasks = ConcurrentHashMap<String, RenderTaskRow>()
    val finishedFilms = ConcurrentHashMap<String, String>() // epId -> filePath

    data class RenderTaskRow(
        val taskId: String,
        val episodeId: String,
        val shotNo: Int,
        /** SUBMITTED（已付费·生成中）/ COMPLETED（已下载）/ FAILED（可读原因）——★F7：不再有 0 字节假 COMPLETED */
        var state: String,
        var localFileUri: String? = null,
        /** Agnes video_id（含可选的 |model 后缀，pollResult 原样回传） */
        var providerTaskId: String? = null,
        var failReason: String? = null,
    )

    // ★F7（真实渲染闭环）：后台轮询作用域 + 任务级互斥（同任务绝不双轮询 → 防重复下载/重复状态写）
    val pollScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val polling = ConcurrentHashMap.newKeySet<String>()
    /** 任务状态落盘文件（重启恢复：SUBMITTED 继续轮询，已付费不丢） */
    private val tasksFile: File get() = File(homeDir(), "tasks.json")
    /** 任务状态落盘 DTO（与 RenderTaskRow 字段对齐，序列化稳定） */
    @Serializable
    private data class TaskFileRow(
        val taskId: String,
        val episodeId: String,
        val shotNo: Int,
        val state: String,
        val localFileUri: String? = null,
        val providerTaskId: String? = null,
        val failReason: String? = null,
    )

    /** ★F7：任务状态同步到磁盘（小文件；提交/终态各写一次，重启可恢复已付费任务） */
    private fun saveTasks() {
        runCatching {
            val rows = renderTasks.values.map {
                TaskFileRow(it.taskId, it.episodeId, it.shotNo, it.state, it.localFileUri, it.providerTaskId, it.failReason)
            }
            tasksFile.writeText(Json.encodeToString(ListSerializer(TaskFileRow.serializer()), rows))
        }
        // 落盘失败不阻塞渲染（状态仍在内存，下一次终态再写）
    }

    /** ★F7：启动时从磁盘恢复任务表（SUBMITTED 交 [startTaskPolling] 续轮询——已付费任务不丢不重提） */
    fun loadTasks() {
        runCatching {
            val rows = Json.decodeFromString(ListSerializer(TaskFileRow.serializer()), tasksFile.readText())
            rows.forEach { r ->
                renderTasks[r.taskId] = RenderTaskRow(
                    r.taskId, r.episodeId, r.shotNo, r.state, r.localFileUri, r.providerTaskId, r.failReason)
            }
        }
    }

    fun init() {
        if (::aiOrchestrator.isInitialized) return
        keyVault = FileKeyVault(homeDir())
        agnes = AgnesProvider(apiKeyProvider = { keyVault.load("agnes-video") })
        textModelRouter = com.dramafactory.core.provider.DefaultTextModelRouter
        movieAssembler = MovieAssemblerImpl(executor = ProcessFfmpegExecutor())
        aiOrchestrator = DefaultAiOrchestrator(
            createProject = { name ->
                val id = "p_" + System.currentTimeMillis()
                projects[id] = name
                id
            },
            createEpisode = { projectId, scriptText ->
                val epId = "${projectId}_ep1"
                episodes[epId] = scriptText
                epId
            },
            checkModel = { modelId ->
                if (modelId.isBlank()) Result.success(Unit)
                else runCatching { textModelRouter.validate(modelId).getOrThrow() }
            },
            extractAssets = { text, _ ->
                runCatching {
                    val tp = textModelRouter.resolve(textModelRouter.activeTextModelId())
                    val r = LlmAssetExtractor.extract(text) { req -> tp.chat(req) }
                    r.assets.map { a ->
                        AiAsset(assetId = "a_${System.nanoTime()}", kind = a.kind, name = a.name,
                            prompt = LlmAssetExtractor.cardPrompt(a))
                    }
                }
            },
            generateImage = { asset ->
                runCatching {
                    val preset = EraDetector.presetFor("neutral")
                    // v1.7.17：与 app 共用 core 的组装规则。
                    // 原实现给图像接口传 negativePrompt，Agnes 图像端不支持（400）。
                    agnes.generateImage(
                        ImageGenRequest(
                            prompt = AssetPromptBuilder.finalPrompt(preset, asset.kind, asset.prompt),
                            size = AssetPromptBuilder.sizeFor(preset, asset.kind),
                            negativePrompt = null
                        )
                    )
                }
            },
            auditAsset = { _ -> Result.success(AuditResult(passed = true)) },
            generateShots = { _, script, _ ->
                runCatching {
                    val tp = textModelRouter.resolve(textModelRouter.activeTextModelId())
                    val r = AiStoryboardDirector.generate(script, chat = { req -> tp.chat(req) })
                    r.shots.map { s -> AiShot(s.shotNo, s.action ?: "", s.dialogue) }
                }
            },
            enqueueRender = { episodeId, shots ->
                // ★F7（真实渲染闭环）：提交 Agnes 视频通道（真实付费任务）→ SUBMITTED 落盘 →
                // 后台轮询下载真实 clip。不再写 0 字节 mock 冒充 COMPLETED。
                var enqueued = 0
                shots.forEach { shot ->
                    val taskId = "rt_${episodeId}_${shot.shotNo}"
                    val prompt = ChineseAudioInjector.buildShotPrompt(
                        dialogue = shot.dialogue ?: "",
                        narration = shot.narration ?: "",
                        action = shot.action,
                        sceneContext = shot.sceneContext ?: "",
                        cinematic = shot.visualPrompt ?: "",
                    )
                    try {
                        // 与 app 端一致：锁脸负向模板 + 竖屏 720x1280 默认 + 按真实时长换算帧数
                        val providerTaskId = agnes.submitVideo(VideoSubmitRequest(
                            shotId = "${episodeId}_shot${shot.shotNo}",
                            prompt = prompt,
                            negativePrompt = "face drift, identity change, inconsistent character, deformed face, " +
                                "deformed hands, extra fingers, severe shaking, motion blur overshoot, blurry, watermark, text",
                            width = 720, height = 1280,
                            numFrames = DefaultRenderQueue.numFramesForDuration(shot.durationSeconds)
                                ?: VideoSubmitRequest.DEFAULT_NUM_FRAMES,
                        ))
                        renderTasks[taskId] = RenderTaskRow(
                            taskId, episodeId, shot.shotNo, "SUBMITTED",
                            providerTaskId = providerTaskId)
                        enqueued++
                    } catch (e: ProviderError.AuthError) {
                        renderTasks[taskId] = RenderTaskRow(
                            taskId, episodeId, shot.shotNo, "FAILED",
                            failReason = "视频 Key 缺失或失效（401）：${e.message} — 请在 ~/.ai-drama-factory/keys 配置 agnes-video")
                    } catch (e: Exception) {
                        renderTasks[taskId] = RenderTaskRow(
                            taskId, episodeId, shot.shotNo, "FAILED",
                            failReason = "提交失败：${e.message}")
                    }
                }
                saveTasks()
                startTaskPolling()
                // 全部提交失败（如 Key 问题）→ 诚实返回 failed（流水线报告失败，不冒报成功）。
                // 注意：enqueueRender 是非内联 lambda，禁用 return@label——用 if/else 表达式收尾。
                if (enqueued == 0 && shots.isNotEmpty()) {
                    val reason = renderTasks.values.filter { it.state == "FAILED" }.firstOrNull()?.failReason ?: "未知"
                    Result.failure(IllegalStateException("渲染提交全部失败：$reason"))
                } else {
                    Result.success(enqueued)
                }
            },
            persistAssets = { _, _ -> },
            persistShots = { _, _ -> },
            writeCheckpoint = { _, _, _, _, _, _ -> },
            readCheckpoint = { null },
        )
        // ★F7：启动恢复——磁盘任务表载入，SUBMITTED（已付费·生成中）任务续轮询（绝不重提/不丢）
        loadTasks()
        startTaskPolling()
    }

    // ==================== ★F7：真实渲染轮询（Agnes video 提交 → 轮询 → 下载 → COMPLETED）====================

    /** 启动/恢复所有 SUBMITTED 任务的后台轮询（同任务互斥，绝不双轮询 → 不重复下载/重复写状态） */
    fun startTaskPolling() {
        renderTasks.values
            .filter { it.state == "SUBMITTED" && !it.providerTaskId.isNullOrBlank() }
            .forEach { task ->
                if (polling.add(task.taskId)) {
                    pollScope.launch {
                        try { pollTask(task) } finally { polling.remove(task.taskId) }
                    }
                }
            }
    }

    /** 单任务轮询至终态。瞬断退避重轮（同一 providerTaskId，绝不重新 submit）；
     *  completed 但 url 为空 → 3 次重轮机会后 FAILED（对齐 N-3 语义：不永久僵尸）；
     *  下载失败（网络瞬断）退避重试，3 次仍败 → FAILED（可读原因，clip 可由 remote url 追溯）。 */
    private suspend fun pollTask(task: RenderTaskRow) {
        val providerTaskId = task.providerTaskId ?: return
        val submittedAt = System.currentTimeMillis()
        var urlMisses = 0
        var fetchFails = 0
        var backoffMs = 30_000L
        while (true) {
            val r = try {
                agnes.pollResult(providerTaskId)
            } catch (e: ProviderError.AuthError) {
                failTask(task, "视频 Key 失效（401）：${e.message} — 请更新 key 后手动重提该镜"); return
            } catch (e: Exception) {
                // 瞬断：退避后继续轮询同一任务（任务仍在远端生成，绝不重提）
                delay(backoffMs); backoffMs = minOf(backoffMs * 2, 60_000L); continue
            }
            when (r) {
                is PollResult.Completed -> {
                    if (r.videoUrl.isBlank()) {
                        urlMisses++
                        if (urlMisses >= 3) {
                            failTask(task, "任务已完成（已计费）但 3 次轮询仍无成片 URL，无法取回 — 请联系支持")
                            return
                        }
                        delay(30_000); continue
                    }
                    val clip = downloadClip(r.videoUrl, task)
                    if (clip != null) {
                        task.state = "COMPLETED"
                        task.localFileUri = clip
                        saveTasks()
                        return
                    }
                    fetchFails++
                    if (fetchFails >= 3) {
                        failTask(task, "成片 URL 下载失败 3 次：${r.videoUrl.take(120)}")
                        return
                    }
                    delay(backoffMs); backoffMs = minOf(backoffMs * 2, 60_000L); continue
                }
                is PollResult.Failed -> {
                    failTask(task, "远端生成失败：${r.reason}")
                    return
                }
                is PollResult.InProgress -> {
                    backoffMs = 30_000L
                    // 自适应轮询（对齐 F10）：提交初期 30s，10 分钟后 60s
                    delay(agnes.adaptivePollInterval(submittedAt))
                }
            }
        }
    }

    private fun failTask(task: RenderTaskRow, reason: String) {
        task.state = "FAILED"
        task.failReason = reason
        saveTasks()
        println("桌面渲染任务失败 ${task.taskId}: $reason")
    }

    /** 下载成片到 ~/.ai-drama-factory/clips/。用 java.net.URL（任意 JVM 可用，不依赖 java.net.http 模块/Java 版本）；
     *  size>0 才算成功，失败删残留返回 null（由调用方退避重试）。 */
    private fun downloadClip(url: String, task: RenderTaskRow): String? = runCatching {
        val dir = File(homeDir(), "clips").apply { mkdirs() }
        val f = File(dir, "${task.episodeId}_${task.shotNo}.mp4")
        URL(url).openStream().use { input ->
            f.outputStream().use { output -> input.copyTo(output) }
        }
        if (f.length() > 0) f.absolutePath else { f.delete(); null }
    }.getOrNull()

    fun renderTasksOf(episodeId: String): List<RenderTaskRow> =
        renderTasks.values.filter { it.episodeId == episodeId }

    /** 自动合成成片（复用 MovieAssembler） */
    suspend fun composeFilmIfReady(episodeId: String): File? = withContext(Dispatchers.IO) {
        val tasks = renderTasksOf(episodeId).filter { it.state == "COMPLETED" && it.localFileUri != null }
        if (tasks.isEmpty()) return@withContext null
        val outDir = File(homeDir(), "movies").apply { if (!exists()) mkdirs() }
        val out = File(outDir, "$episodeId.mp4")
        val clips = tasks.mapNotNull { it.localFileUri }.map { File(it) }
        val res = runCatching { movieAssembler.assemble(clips, out) }.getOrNull()
        if (res is MovieAssembler.AssembleResult.Success) {
            finishedFilms[episodeId] = out.absolutePath
            out
        } else {
            null
        }
    }

    fun homeDir(): File {
        val d = File(System.getProperty("user.home"), ".ai-drama-factory")
        if (!d.exists()) d.mkdirs()
        return d
    }
}
