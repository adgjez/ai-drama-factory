# N-4 修复记录：AI 助手项目上下文污染（第十三批 · 真机实测发现）

> 真机冒烟（第十二批 APK）过程中发现：AI 助手把剧本存错项目且**回显谎报成功**。

## 病灶（真机实测复现路径）

1. 用户：「就用当前项目『真机冒烟』的第1集，把剧本存进去」
2. LLM 发 `open_project | id=真机冒烟`（**把项目名当 UUID**——它只知道名字）
3. 旧 `open_project` 不校验：`currentProjectId = "真机冒烟"`（字符串污染上下文）
4. `set_script` 照写：episode_id=`"真机冒烟_ep1"` 幻影行写入，回显「已把剧本存入项目（43字）」
5. 真实项目 ep1 仍「未导入剧本」；AI 还顺手建了垃圾项目「夜风雪」（剧本词提取的名字）
6. 分镜页提示「到资产页粘贴」——资产页根本没有剧本粘贴入口（误导文案）

## 修复（全端）

| 层 | 改动 |
|---|---|
| app `open_project` | 接受 名字/UUID；`resolveProjectRef` 解析到真实项目才切换；找不到→拒绝并列出现有项目 |
| app `set_script` | 写前 `dao.project(pid)` 校验存在；回显带项目名「已存入『雪夜镖局』(p_xxx)」（LLM 可核对） |
| LLM 提示词 | open_project「id 填项目名或 UUID 都行，不要猜 UUID」；硬规则6：先切项目再动作，回显项目名不符立即补切 |
| core envelope | `open_project` 校验接受 `name`/`projectId`/`id` 任一 |
| 分镜页文案 | 改为真实可操作指引（建项目时勾选粘贴 / AI 助手存剧本并核对项目名） |

回归锁：`ActionEnvelopeTest`(N-4×3) + `StreamingAssistantPromptTest`(×2) + `N4ProjectRefTest`(app×4)。

## 真机验证记录（第十二批 APK · 2026-12-02）

| 项 | 结果 |
|---|---|
| 安装/启动/开屏/全五页签 | ✅ 无闪退，空态/按钮可用性正确 |
| Room 持久化（建项目/剧集/删除） | ✅ 经 debug bridge（127.0.0.1:18765）核对 |
| AI 文本通道（真实 Agnes key `cpk***RlP`） | ✅ 有真实回复 |
| AI 助手 ACT（open_project/set_script） | ⚠️ 暴露 N-4（本批修复；旧包未含修复） |
| UI 建项目「使用粘贴内容」开关 | ⚠️ 不点开关则粘贴框内容被忽略、剧集「未导入剧本」（已知 UX 缺口，未修） |
| AI 生成分镜（真实 LLM） | ✅ 3 镜 · 18 秒 · 全过校验（无资产卡→文生视频，锁脸门正确跳过） |
| 真实视频提交（Agnes 2.5 Flash 智能路由 ✓） | ✅ shot1 SUBMITTED→**COMPLETED 2.3MB 真实文件下载**；串行队列 shot2/3 按序推进 |
| 成片合成 + 播放 | ✅ 3 镜全 COMPLETED（2.3/1.25/2.1MB）→ 成片页「可合成」→ 点合成 →「合成完成」→ 预览器播放（字幕/字号控件正常） |

**真机付费闭环全通**：剧本→AI分镜(3镜)→真实Agnes视频×3→串行队列→下载→ffmpeg合成→播放。

## 遗留（诚实记录）

- 幻影数据行：Room `episodes` 表可能残留 `project_id="真机冒烟"`（名字串）的孤儿行（UI 不可见；
  删除真实项目不会级联到它）——不影响功能，下批可加启动清理。
- 「使用粘贴内容」开关未点时静默忽略粘贴文本：应改为「粘贴框非空则默认勾选」或创建后提示。

## N-4b（同批追加修复）：助手上下文热更

**真机复现**（新包）：`new_project` 成功后，同批/次轮的 `set_script` 仍被信封挡下「缺少项目上下文」——
根因：`StreamingAssistant` 被 App 缓存复用，`actionContext` 构建时一次性捕获（当时无项目），
`new_project` 执行虽更新了 `currentProjectId`，但助手实例里的上下文永远是旧值。
修复：`StreamingAssistant.actionContext` 改 var + `updateContext()`（保留幂等键去重集）；
App 每次发消息前热更。回归锁：`N4bContextUpdateTest`（×2：热更后放行+带新 id；幂等键跨上下文保留）。
