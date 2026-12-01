package com.dramafactory.desktop

import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.Key
import java.awt.event.KeyEvent as AwtKeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.dramafactory.core.orchestrate.AiAgent
import com.dramafactory.core.orchestrate.DefaultAiOrchestrator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

data class Turn(val side: String, val text: String)

@Composable
fun App() {
    val scope = rememberCoroutineScope()
    var history by remember { mutableStateOf(listOf<Turn>()) }
    var input by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("初始化中…") }
    var running by remember { mutableStateOf(false) }
    var filmPath by remember { mutableStateOf<String?>(null) }
    var agent by remember { mutableStateOf<AiAgent?>(null) }

    LaunchedEffect(Unit) {
        DesktopAppGraph.init()
        val router = DesktopAppGraph.textModelRouter
        val modelId = router.activeTextModelId()
        val provider = runBlocking { router.resolve(modelId) }
        agent = AiAgent(textProvider = provider, modelId = modelId)
        history = history + Turn("ai", "你好，我是 AI 短剧工厂智能体。把剧本粘进来，或聊聊想法，准备好就说「开工」🎬")
        status = "就绪"
    }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("🤖 AI 短剧工厂 · 桌面版", style = MaterialTheme.typography.titleLarge)
        Surface(tonalElevation = 1.dp, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
            Text(status, Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall)
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(history) { turn ->
                val isAi = turn.side == "ai"
                Row(Modifier.fillMaxWidth(), horizontalArrangement = if (isAi) Arrangement.Start else Arrangement.End) {
                    Surface(
                        color = if (isAi) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(0.85f),
                    ) { Text(turn.text, Modifier.padding(12.dp)) }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text("粘剧本或聊想法…（回车发送）") },
                modifier = Modifier.weight(1f).onKeyEvent { ev: KeyEvent ->
                    if (ev.key == Key.Enter) {
                        if (input.isNotBlank() && !running) {
                            val u = input; input = ""
                            scope.launch(Dispatchers.IO) {
                                agent?.let { a ->
                                    history = history + Turn("user", u)
                                    val reply = a.say(u)
                                    history = history + Turn("ai", reply)
                                    if (a.lastAiWantsGenerate()) {
                                        running = true; status = "流水线运行中…"
                                        runPipeline(a.resolveScript(), { p -> status = p }, { _, path, err ->
                                            if (err != null) status = "❌ $err" else { filmPath = path; status = "成片已生成" }
                                            running = false
                                        })
                                    }
                                }
                            }
                        }
                        true
                    } else false
                },
            )
            Button(onClick = {
                if (input.isNotBlank() && !running) {
                    val u = input; input = ""
                    scope.launch(Dispatchers.IO) {
                        agent?.let { a ->
                            history = history + Turn("user", u)
                            val reply = a.say(u)
                            history = history + Turn("ai", reply)
                        }
                    }
                }
            }) { Text("发送") }
            Button(enabled = !running, onClick = {
                scope.launch(Dispatchers.IO) {
                    agent?.resolveScript()?.let { script ->
                        if (script.length >= 100) {
                            running = true; status = "流水线运行中…"
                            runPipeline(script, { p -> status = p }, { _, path, err ->
                                if (err != null) status = "❌ $err" else { filmPath = path; status = "成片已生成" }
                                running = false
                            })
                        } else status = "❌ 剧本太短（需≥100字）"
                    }
                }
            }) { Text("🎬 开工") }
        }
        filmPath?.let { p ->
            Surface(tonalElevation = 2.dp, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("🎬 成品成片已生成", style = MaterialTheme.typography.titleMedium)
                    Text(p, style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { java.awt.Desktop.getDesktop().open(File(p)) }) { Text("▶ 打开成片") }
                }
            }
        }
    }
}

/**
 * ★F7（真实渲染闭环）：流水线五阶段（含真实 Agnes 视频提交）完成后，渲染在后台进行
 * （轮询→下载→合成，DesktopAppGraph.startTaskPolling）。本函数每 30s 刷新进度状态，
 * 直到成片合成成功 / 全部任务终态（诚实报告失败）/ 4 小时超时（任务后台继续，重启桌面端续轮询）。
 * @param onProgress 进度行（渲染 x/y 完成 · n 进行中 · m 失败）
 * @param onDone (episodeId, 成片路径|null, 失败/超时可读原因|null)
 */
private fun runPipeline(
    script: String,
    onProgress: (String) -> Unit,
    onDone: (String?, String?, String?) -> Unit,
) {
    val orch: DefaultAiOrchestrator = DesktopAppGraph.aiOrchestrator
    runBlocking {
        val res = orch.run(script, brief = null)
        res.onFailure { e ->
            onDone(null, null, "流水线失败：${e.message}")
            return@runBlocking
        }
        val ep = res.getOrThrow().episodeId
        val deadline = System.currentTimeMillis() + 4 * 60 * 60_000L
        var film: File? = null
        while (film == null) {
            val tasks = DesktopAppGraph.renderTasksOf(ep)
            if (tasks.isEmpty()) {
                onDone(ep, null, "无渲染任务（分镜为空）")
                return@runBlocking
            }
            val pending = tasks.count { it.state == "SUBMITTED" }
            val done = tasks.count { it.state == "COMPLETED" }
            val failed = tasks.count { it.state == "FAILED" }
            if (pending == 0) {
                // 全部终态：合成（仅 COMPLETED 真实 clip）；失败/空则诚实报告
                film = DesktopAppGraph.composeFilmIfReady(ep)
                if (film == null) {
                    val reasons = tasks.filter { it.state == "FAILED" }
                        .map { it.failReason ?: "unknown" }.distinct()
                    val msg = if (failed > 0)
                        "渲染未完成：$failed/${tasks.size} 镜失败（${reasons.joinToString("；")}），未合成成片；可修复后重跑流水线重提失败镜"
                    else "合成失败：无可用 COMPLETED clip（$done/$tasks.size 完成）"
                    onDone(ep, null, msg)
                    return@runBlocking
                }
            }
            if (System.currentTimeMillis() > deadline) {
                onDone(ep, null, "渲染超时（4小时）：$pending 镜仍在生成。任务后台继续，重启桌面端自动续轮询（已付费不重提）")
                return@runBlocking
            }
            onProgress("渲染 ${done}/${tasks.size} 完成 · $pending 进行中 · $failed 失败（全部完成后自动合成成片）")
            kotlinx.coroutines.delay(30_000)
        }
        onDone(ep, film.absolutePath, null)
    }
}

@Preview
@Composable
fun AppPreview() = MaterialTheme { App() }

fun main() = application {
    Window(onCloseRequest = ::exitApplication, title = "AI 短剧工厂 · 桌面版") {
        MaterialTheme { App() }
    }
}
