# 接线审计台账（Wiring Audit，第十批）

> 目的：根治「假完成」的结构性病根——引擎层 λ 注入点默认值全是「放行/空/恒等」，
> 生产侧忘接线时**不报错、不告警、静默降级**（F1 prompt 恒空、F3 时代写死、F10 自适应轮询死代码均属此类）。
> 本机制把「忘接线」从静默降级变成：**启动付费路径前被拦 + 日志报错 + UI 可读原因**。

## 机制

1. **哨兵默认实例**（`WiringDefaults`，`core-engine/.../pipeline/WiringAudit.kt`）：
   `DefaultRenderQueue` 各注入点的构造器默认值统一指向这些稳定实例，
   「是否仍为默认值」用引用相等（`===`）判定，不靠行为探测。
2. **只读审计**（`DefaultRenderQueue.wiringAudit()`）：逐注入点输出缺口清单，
   分两级——`critical`（付费止损/质量闸门缺失，生产必须为 0）与 `warn`（静默降级信号）。
   审计本身不改任何行为。
3. **强制开关**（`DefaultRenderQueue.enforceWiringAudit`，默认 `false`）：
   置 `true` 后 `enqueueEpisode` 在启动 worker 前跑审计，任一 critical 缺口 →
   `pause("wiring_incomplete: …")` 直接返回，**不碰 checkpoint、不发生任何付费提交**。
   三条付费入口（手动渲染 / AI 管线 `enqueueRender` / 开机恢复 `recoverOnBoot`）全部经
   `enqueueEpisode`，一闸管住。单测保持默认 `false`，零行为变化。
4. **生产接线点**（`app/.../ui/RenderRuntime.kt` 的 `queueFor`）：
   构造完成后置 `enforceWiringAudit = true`，并输出审计日志
   （critical=ERROR 级、warn=WARN 级，缺口明细进 logcat）。
5. **UI 呈现**（`QueueLogic.pausedReasonText`）：`wiring_incomplete` 前缀映射为
   「接线不完整，渲染已拦截（不会发起任何付费提交）：…缺口明细」。

## 判定台账（新增注入点时：加哨兵 + 加判定 + 在此加一行）

| code | 注入点 | 未接线的后果 | 级别 | 生产接线位置 |
|---|---|---|---|---|
| `blockEmptyPrompt` | 空白分镜止损开关 | 孤儿镜可能提交付费任务 | critical | RenderRuntime `queueFor`（置 true） |
| `shotPromptResolver` | prompt 组装（台词/旁白/动作） | 每镜 prompt 恒为固定配音指令（F1 病灶） | critical* | RenderRuntime `queueFor`（读 shots 表） |
| `fidelityGateEntry` | 提交前保真闸数据 | 资产真实/台词逐字等 7 项校验全跳过 | critical | RenderRuntime `queueFor` |
| `catalogApproved` | 已批准资产目录 | A.1 资产真实校验无数据源 | critical | RenderRuntime `queueFor` |
| `catalogStrict` | 严格目录开关 | 批准集合为空时资产校验被短路（fail-open） | critical | RenderRuntime `queueFor`（置 true） |
| `storyboardBlocked` | 整集六铁律闸 | 含 error 的分镜整集仍可提交 | critical | RenderRuntime `queueFor`（读 sb_check） |
| `remoteUrlTrace` | 远端成片 URL 落库/回读 | 付费资产不可追溯/不可重取/不可对账 | critical | RenderRuntime `queueFor` |
| `catalogRejected` | 已拒绝资产集合 | QC 拒绝的差图可能混入参考图 | warn | RenderRuntime `queueFor` |
| `catalogKnown` | 资产全集 | LLM 编造资产 ID 无法识别 | warn | RenderRuntime `queueFor` |
| `shotAssetImage` | 锁脸参考图 | 角色长相跨镜漂移 | warn | RenderRuntime `queueFor` |
| `shotKeyframe` | 首尾关键帧 | 全走文生视频 | warn | RenderRuntime `queueFor` |
| `openingFrame` | 开场帧重渲染 | 直接用原始首帧（逃生开关） | warn | RenderRuntime `queueFor` |
| `shotReferenceVideo` | 视频参考 | 无视频参考（仅模型支持时有意义） | warn | RenderRuntime `queueFor` |
| `videoParams` | 视频参数（分辨率/帧数） | 设置页调整不生效 | warn | RenderRuntime `queueFor` |
| `sceneCinematic` | 场景锚点/镜头语言 | prompt 只剩台词+动作 | warn | RenderRuntime `queueFor` |
| `shotDuration` | 镜头时长 | 帧数回落默认值 | warn | RenderRuntime `queueFor` |
| `clipFileChecker` | clip 存在性检查 | COMPLETED 自愈（本地丢失重取）失效 | warn | RenderRuntime `queueFor` |
| `mediaUrlResolver` | 图床上传 | 本地 URI 直传远端（提交 400，不烧钱但出片失败） | warn | RenderRuntime `queueFor` |
| `pollInterval` | 自适应轮询 | 恒定 30s（F10 回退信号） | warn | RenderRuntime `queueFor` |

\* `shotPromptResolver` 仅在「未接线 且 `blockEmptyPrompt` 未开」时判 critical
（`blockEmptyPrompt=true` 时默认 resolver 最坏情况 = 全镜被空白止损拦下，已付费安全）。

## 验收

- `WiringAuditTest`（core-engine）：未接线全量 critical 锁定 / 全量接线零缺口 /
  enforce 拦截不发生付费提交 / 接线完整不误伤。
- CI「声明 @Test 数 == 执行数」止血门覆盖新测试。
- 生产回归观察点：`adb logcat` 中 `RenderRuntime` 的接线审计日志应为 0 critical；
  若某次重构漏接线，logcat ERROR + 队列页「接线不完整，渲染已拦截」即现形。
