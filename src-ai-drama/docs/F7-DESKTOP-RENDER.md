# F7 修复记录：桌面端真实渲染闭环（第十二批）

> 上游：`docs/HANDOVER.md` §4.1 F7——「桌面版成片闭环是假的」：`mockClip` 写 0 字节文件标 COMPLETED，
> `MovieAssemblerImpl.assemble` 要求 clip>0 字节必抛 → 被 `runCatching` 吞掉 → 桌面端「成品成片已生成」永远出不来。

## 修复内容

| 项 | 旧（Phase A mock） | 新（Phase B 真链路） |
|---|---|---|
| 提交 | 不提交，直接标 COMPLETED | `AgnesProvider.submitVideo`（真实付费任务，锁脸负向模板 + 竖屏 720x1280 + 按真实时长换帧，与 app 端一致） |
| 任务态 | 假 COMPLETED + 0 字节文件 | SUBMITTED（providerTaskId 落盘）→ 后台轮询 → 下载真实 clip（size>0 校验）→ COMPLETED；失败 → FAILED + 可读原因 |
| 轮询 | 无 | 后台 `pollScope`，同任务互斥（绝不双轮询）；自适应间隔 30s→60s（对齐 F10/N-3 语义：completed 无 URL 3 次后 FAILED，不僵尸） |
| 重启 | 内存全丢 | `tasks.json` 落盘（`~/.ai-drama-factory/`），启动自动 `loadTasks` + SUBMITTED 续轮询（**已付费不重提不丢**） |
| 合成 | 必失败（0 字节） | `composeFilmIfReady` 用真实 clip 走 `MovieAssemblerImpl` 三级策略（ffmpeg 执行器已带 30 分钟超时，P2-2） |
| UI | 流水线结束即报「完成」（实为假完成） | 每 30s 进度行（渲染 x/y · n 进行中 · m 失败）；全失败/超时（4h）诚实报告原因 |

## 诚实边界（未验证 / 未做的）

- **真密钥端到端未跑**（需桌面环境 + 真实 Agnes 视频 key + 付费额度）；JVM 冒烟（`DesktopPipelineSmokeTest`）
  仍用假 provider 验证编排框架，验证的是接线形状不是真渲染。
- `auditAsset` 桌面端仍是 demo 级直通（`passed=true`）——G1/G2 真实审计只在 app 端接了（F2）；桌面资产图不评审。
- `persistAssets/persistShots/writeCheckpoint` 仍为空实现（AI 五阶段的资产/分镜不落盘，重启只恢复渲染任务表）——
  桌面端定位是「开发辅助终端」，资产/分镜持久化属 app 端 Room 职责。
- 4 小时超时后任务后台继续，但进程退出后靠「重启桌面端」续轮询（无独立守护进程）。

## CI 补门

`:desktop:compileKotlinJvm + :desktop:test` 已进 core-engine-tests job——桌面端代码损坏从此进不了主干（此前假绿盲区）。
