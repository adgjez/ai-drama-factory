# F6 真实接线记录（第十一批）

> 上游：`docs/HANDOVER.md` §4.1 F6（四闸门恒 true 且无生产调用点）→ P0-6 曾改 fail-closed 桩（诚实化）。
> 本批把桩变成**真实接线**：数据通道注入 + 三条付费入口共闸 + 回归锁。

## 机制

1. **数据通道**（core，只读、零付费调用）：
   - `model/GateState`：`assetsReviewPending`（项目内 audit_state=pending 资产数）/
     `shotsStoryboardErrors`（范围内 sb_check 含 error 分镜数）/ `videoKeyVerified` / `budgetWithinLimit`。
   - `model/GateBlockers(blocks, warnings)`：分级语义——
     - **blocks（硬阻断）**：未评审资产（PRD S4_REVIEW→S6_RENDER 花钱前人工闸门）、六铁律 error 分镜；
     - **warnings（仅提示）**：Key 未验证、预算超限——队列内部 401 暂停 / 预算暂停+确认弹窗是既有兜底，
       入口硬拦反而走不到预算确认流（N-1 语义），故只提前可见、不拦。
   - `DefaultPipelineOrchestrator.gateStateProvider`（可注入 λ，默认 null）：
     - 未接线 → `evaluateGates` 保持 P0-6 fail-closed（四闸全 false，绝不假通过）；
     - 接线后 → `evaluateGates` 产出真实 `GateReport`，`gateBlockers()` 产出可读判定。
2. **生产接线点**（`RenderRuntime`）：
   - `orchestrator()` 构造时注入 `gateStateProvider = { pid, ep -> gateState(pid, ep) }`（读 Room：
     `assetsAllOf` pending 计数 / `shotsOf` sb_check error 计数（集或项目范围）/ `verifiedConfig("video")` /
     `budgetGuard.canSubmit`）。
   - `gateBlockersForEpisode(episodeId)` = 三条入口共用的闸判定。
3. **三条付费入口共闸**：
   | 入口 | 位置 | 行为 |
   |---|---|---|
   | 手动入队 | `QueueLogic.enqueue`（经 `gateBlockersProvider`，QueueViewModel 注入 `RenderRuntime::gateBlockersForEpisode`） | blocks → 不入队，`enqueueError` 展示「闸门未过：…」 |
   | AI 管线 | `AiOrchestratorFactory.enqueueRender` | blocks → 抛可读错误 → 编排器 catch 转 ERROR 事件交给 AI 助手（0 付费） |
   | 开机自动恢复 | `RenderRuntime.recoverOnBoot` → `recoverOnBootAll(episodeGate)` | 每集过闸，命中 blocks 的集不自动恢复（logcat 留痕），闸过后走手动入队 |
   - 闸数据源读取失败 → 按 blocks 处理（fail-closed：宁可不自动恢复，不可未过闸烧钱）。
4. **与既有机制的边界**（不重复造轮子）：
   - 镜级预检（`RenderPreflight`，第七批）仍管「本集哪些镜会被拦/降级」的展示；
   - 队列内部闸门（storyboardBlocked 六铁律暂停 / 401 暂停 / 预算暂停 / 保真闸 / 空白止损）仍是兜底防线；
   - F6 闸是**入口级预检 + 非 UI 路径（AI/自动恢复）的补位**——这两条路径原先完全没有评审闸门。

## 诚实边界（未验证项）

- 真机端到端（Room 实读 + 三条入口实拦）未做（需设备 + 真实 Agnes Key）；
  JVM 回归锁：`GateWiringTest`（core 4 条）+ `QueueLogicGateTest`（app 3 条）。
- `evaluateGates`（机器可读 GateReport）目前无 UI 消费点，留作 S1-S7 阶段推进/
  未来仪表盘用；生产消费点以 `gateBlockers` 三条入口为准。

## 回归锁

- `GateWiringTest`：未接线 fail-closed / 接线真实判定（全绿+逐项红）/ gateBlockers 可读性
  （数量进文案、Key/预算不得升级为硬阻断）/ recoverOnBoot 集级闸过滤（被阻集不自动恢复、无闸旧行为）。
- `QueueLogicGateTest`：blocks 拒入队且原因可读 / 仅 warnings 放行（预算确认流不被误杀）/ 未注入旧行为。
