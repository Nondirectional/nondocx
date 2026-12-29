# 单 Agent 文档编辑

> `nondocx-toolkit` 只提供工具与共享文档会话；Agent 拓扑属于应用层。demo 使用**单 Agent**：一个 agent 持有全部只读 + 写工具，但**不持有保存工具**——保存由应用层在 agent 循环结束时强制执行。**禁止恢复会执行编辑/保存的 SubAgent 委派层**、RouterAgent、Dispatcher、操作计划或提交协调器。唯一允许的 SubAgent 是**只读复审 SubAgent**（见 §只读复审 SubAgent 例外）。

## 历史：为何从 SubAgent 回归单 Agent

2026-07-13 曾引入"主 Agent + 无状态 SubAgent"双层拓扑（commit `dbae09f`），用一等 SubAgent 工具 `invoke_subagent` 替换旧编排层。但它随即引入了它本想消灭的复杂度：SubAgent 的 LLM 自述（漏调 `save_current_document` / 谎报成功）与磁盘真相之间存在鸿沟，逼出 `attemptFallbackSave` + `correctSubAgentResult` + `DocumentExecutionState` 三件套"真相弥合"逻辑（commit `0e2bca7`）。

2026-07-15 回归单 Agent（本 spec）。核心洞察：**鸿沟的根因不是"有两个 agent"，而是"保存是 LLM 显式触发的动作"**。把保存从 LLM 职责移到应用层代码强制（`AgentEvent.Complete` 时 flush），"漏调 / 谎报"在源头消失，整层真相弥合逻辑删除。

2026-07-17 引入**只读复审 SubAgent** `review_intent`：质检目标从「客观版式规则自检」改为「复审用户本轮期望的修改是否达成」。该 SubAgent 仅持有 `view_*` 只读工具，不持有写工具、不接触保存，因此**物理上无法触发**历史 SubAgent 的真相鸿沟——这是本 spec 允许的唯一 SubAgent 例外。复审为软警告（不拦截保存）。

## Convention: 只读复审 SubAgent 例外

上述 SubAgent 禁令针对的是**会执行编辑/保存的委派层**——它们的根因问题是"SubAgent 自述保存成功 ≠ 磁盘真相"。判断一个 SubAgent 是否被允许，只看一条：

> **该 SubAgent 的 ToolRegistry 是否包含任何写工具或保存能力？**

- 含写/保存工具 → **禁止**。它会在 SubAgent 内触发"漏调 save / 谎报成功"，真相鸿沟回归。
- 仅含 `view_*` 等只读工具 → **允许**。它无法改文档、无法保存，自述与真相之间没有可错配的写入动作。

`review_intent` 属于后者：仅 `scan(toolkit.view)`，做意图达成度的只读复审，输出三态结论（达成/部分达成/未达成）+ 差异说明，作为软警告诊断信号。新增其它 SubAgent 必须满足"ToolRegistry 仅只读"且通过测试断言（见 §Tests Required）。

### Gotcha: SubAgent 的 contextSelector 必须注入 doc_id

只读复审 SubAgent 用 `view_*` 工具读文档，而 `view_*` 需要 `doc_id` 参数。主 Agent 通过 `current_document` 拿到的句柄**不在 SubAgent 上下文里**——框架默认从父消息链裁剪的上下文只含 user/assistant/tool 消息，不含主 Agent 私有的 `docId` 字段。

若 `contextSelector` 只注入「用户本轮请求」而漏掉 doc_id，复审 SubAgent 调 `view_*` 会因缺句柄读不到文档，把**正常完成的修改误判为「未达成」**（实测回归点：2026-07-17）。修复：`selectReviewContext` 必须在注入的 prompt 里显式带上当前 `docId`（它在 `openCurrentDocument()` 构造期已设置，复审发生时必然非空）。

`ReviewSubAgentTest#reviewContextInjectsDocIdAndRequest` 锁定此契约：断言注入的 prompt 同时含 doc_id 与本轮请求。任何重写 contextSelector 的改动都不得丢掉 doc_id。

## Scenario: 当前文档的单 Agent 编辑

### 1. Scope / Trigger

demo 或应用需要根据自然语言直接编辑当前 docx 时，单个 Agent 同时承担咨询（只读）与编辑（写 + 质检）。Agent 没有保存工具；保存由应用层在 agent 主循环结束（`AgentEvent.Complete`）时强制执行。

### 2. Signatures

```java
ToolRegistry tools =
    new ToolRegistry()
        .scan(documentTools)      // current_document（只读句柄）；不含 save
        .scan(toolkit.view)
        .scan(toolkit.body)
        .scan(toolkit.table)
        .scan(toolkit.headerFooterToc)
        .scan(toolkit.trackedChangeQuery)
        .scan(toolkit.trackedChangeAuthoring)
        .registerSubAgent("review_intent", "...")  // 只读复审 SubAgent
            .systemPrompt(REVIEW_PROMPT)
            .toolRegistry(new ToolRegistry().scan(toolkit.view))  // 仅只读
            .llm(llm).maxIterations(6).contextSelector(...).build();

Agent agent =
    Agent.builder(llm, tools)
        .memory(memory)
        .maxIterations(24)
        .addBeforeToolCall(this::beforeToolCall)   // 取消拦截
        .addAfterToolCall(this::afterToolCall)     // dirty 检测 + 结果瘦身 + note
        .systemPrompt("...")
        .build();
```

- `POST /api/chat`：`{"message":"..."}`；咨询与编辑均在此请求内完成。
- `POST /api/cancel`：协作式取消当前编辑（block 后续写工具）。
- `GET /api/trace`：返回 JSONL trace。
- 不存在 `/api/execute`、授权 token、SubAgent 委派、计划或提交端点。

### 3. Contracts

- Agent registry 含 `view_*`/`read_*`/写工具/`review_intent`（只读复审 SubAgent）/`current_document`。**不含** `save_current_document`/`save_docx`/`open_docx`/`close_docx`——保存是应用层方法，不是 LLM 工具。**不含** toolkit 的规则 `check_quality`（demo 不再 scan 它；toolkit 的 10 项规则作为通用能力保留，供 `view_issues` 等复用）。
- Agent 先调用 `current_document` 取得当前 `doc_id`，不能猜测路径。
- **保存代码强制（软警告）**：`AgentEvent.Complete` 时，若本轮 `dirty`，应用层调 `DocumentTools.saveCurrentDocument(cancelled)`——**dirty 即落盘，无质检门控**。意图复审（`review_intent`）为软警告：复审判「未达成」**不拦截保存**，复审结论随 `edit_outcome.qualityReport` 回传供用户判断。
- **dirty 检测**：写工具的 `AfterToolCall` 把 `dirty` 置 true。只读判定（`isReadonly`）按工具名前缀：`view_`/`read_`/`get_`/`list_`/`search_`/`check_`/`review_` 及精确集合 `current_document`/`describe_capabilities`/`get_subagent_result`/`steer_subagent` 为只读；**未知工具视为写**（安全默认：漏标 dirty 会丢编辑，多标只是浪费一次 flush）。`review_intent` 归只读——复审 SubAgent 不改文档。
- **只读复审 SubAgent 构造**：`registerSubAgent("review_intent", ...)` 的 `toolRegistry` 必须**仅 `scan(toolkit.view)`**——不 scan 任何写工具、不 scan 任何含 save 的类、不注册嵌套 SubAgent。这是 spec 允许例外的物理保证，须有测试断言。
- 无"漏调 check 兜底"：复审为软警告，不拦截保存，故 `dirty` 时无论是否调过 `review_intent` 都直接落盘；复审结论缺失只是 `qualityReport` 为空。
- SSE 使用 `edit_outcome` 帧返回权威成败状态（`status`: `noop`/`saved`/`rolled_back`/`cancelled`）；`doc_changed` 仅在服务端保存成功后发送。
- `trace` 保留 Agent 的工具 `tool_start`/`tool_end`（单 Agent 下写工具事件直接可见，可观测性优于 SubAgent 模式）。

### 4. Validation & Error Matrix

| 条件 | 服务端行为 |
|---|---|
| Agent 只调只读工具（咨询） | `dirty=false`，`Complete` 发 `edit_outcome.status=noop`，零写入 |
| 写工具成功 + 复审达成 | `Complete` flush 落盘，`status=saved`，发 `doc_changed`，复审结论随 `qualityReport` 回传 |
| 写工具成功 + 复审判未达成 | **仍落盘**（软警告），`status=saved`，复审结论（未达成 + 差异）随 `qualityReport` 回传供用户判断 |
| 写工具成功 + 漏调 `review_intent` | 仍落盘（无门控），`status=saved`，`qualityReport` 为空 |
| 收到取消 | `BeforeToolCall` block 后续写工具，`Complete` 时 `reopen` 回滚，`status=cancelled` |
| 保存失败（IO 等） | `reopen` 回滚，`status=rolled_back` |

> 复审不产生 `rolled_back`：复审为软警告，无论结论如何都落盘。`rolled_back` 仅由取消或保存失败触发。

### 5. Good / Base / Bad Cases

- Good：用户请求"在文档开头添加居中标题"，Agent 调 `current_document` → `insert_paragraph(body_index=0, heading_level=H1, alignment=CENTER)` → `review_intent`（复审 SubAgent 读文档对比请求）；循环结束，应用层 flush 落盘，复审结论随 `edit_outcome` 回传。
- Base：用户询问文档有几段，Agent 只调用 `view_stats`，`dirty=false`，不触发 flush、不触发复审。
- Bad：给 Agent 注册 `save_docx`/`save_current_document` 工具；给 `review_intent` 的 toolRegistry scan 任何写工具；恢复会编辑/保存的 SubAgent 委派层、计划/分派/提交。

### 6. Tests Required

- 单元测试：`saveCurrentDocument` dirty 即落盘（无质检门控）；取消拒绝保存；重新打开后未保存改动不存在；save 不暴露为工具。
- dirty 检测测试：只读前缀（含 `review_`）不置 dirty；写工具置 dirty；未知工具视为写（安全默认）。
- 结果瘦身测试：写工具结果瘦身为一行确认（不回显 data）；复审结论摘要截断 + note 存档提示；`parseVerdict`/`summarizeReview` 三态解析。
- **只读复审 SubAgent 不变量测试**：断言 `review_intent` 的 ToolRegistry 仅含 `view_*`（不含任何写/保存工具）——这是 spec 允许例外的物理保证。
- `edit_outcome` status 派生测试：noop/saved/rolled_back/cancelled 矩阵；取消优先；复审未达成不进 rolled_back。
- 集成测试：真实 VLLM 单 Agent 直接调写工具 + `review_intent`（不再有 `invoke_subagent`），临时 docx 第一段为"项目周汇报"且居中。

### 7. Wrong vs Correct

```java
// Wrong：给 Agent 保存工具；给复审 SubAgent 写工具；恢复会编辑/保存的 SubAgent 委派层。
ToolRegistry tools = toolkit.scanAll(new ToolRegistry());  // 含 save_docx
registry.registerSubAgent("review_intent", "...")
    .toolRegistry(new ToolRegistry().scan(toolkit.body))   // ✗ 复审 SubAgent 含写工具！真相鸿沟回归
    .build();
primaryTools.registerSubAgent("invoke_subagent", ...).toolRegistry(childTools).build();

// Correct：单 Agent 持有写工具但不持有保存；保存由 Complete 时应用层强制。
ToolRegistry tools = new ToolRegistry().scan(documentTools).scan(toolkit.view)
    .scan(toolkit.body).scan(toolkit.table)...;
// 复审 SubAgent：toolRegistry 仅 scan(toolkit.view)，绝不 scan 写工具。
tools.registerSubAgent("review_intent", "...")
    .toolRegistry(new ToolRegistry().scan(toolkit.view))  // ✓ 只读
    .systemPrompt(REVIEW_PROMPT).llm(llm).build();
// documentTools.saveCurrentDocument() 是普通方法（无 @ToolDef），由 AgentEvent.Complete 触发，dirty 即落盘。
```

## Convention: 保存不是 LLM 职责

`save_current_document` **不是** `@ToolDef`。它是 `DocumentTools` 的应用层方法，由 `AgentBridge` 在 `AgentEvent.Complete` 时调用。这从源头消灭"LLM 漏调 save / 谎报成功"，无需 SubAgent + 真相纠正编排层。一旦把 save 暴露为工具，"自述 ≠ 真相"的鸿沟立刻回归。

## Convention: 记忆污染治理（α 瘦身 + β note）

单 Agent 持久记忆窗口（`MessageWindowChatMemory`，按条数淘汰不按 token）会被写工具结果/复审结论撑爆。SubAgent 的"无记忆"曾是天然 GC 边界，回归后必须手动重建等价机制：

- **α 写工具瘦身**：写工具（insert/replace/delete body、table、修订等）的 `AfterToolCall` 把结果改写为一行确认（"✓ insert_paragraph：已插入"）。LLM 刚写完，不需回显全文。
- **β note 隔离**：`review_intent` 复审结论原文挂 `Message.note("review_report", 全文)`（`llmVisible=false`：不占窗口、不喂 LLM），紧凑摘要（`summarizeReview`：三态 + 截断 diff）作真工具结果喂 LLM。
- **读工具保持全量**：`view_*`/`current_document` 的输出是 LLM 推理的必要输入，不瘦身。

`Message.note` 的约束：`llmVisible=false` 意味着 LLM 看不到它，只能用于"给 UI/应用层重放但不喂 LLM"的数据。LLM 要据之推理的内容**必须**是真 tool result。

## Convention: 取消真相（prompt 诚实 + SSE 系统帧）

单 Agent 文本流式、不可事后改写。取消竞态下 Agent 可能流式输出"已完成"。应对分两层：

- **① prompt 诚实**：`BeforeToolCall` block 消息含强指令"禁止声称已完成/已保存"（概率性改善）。
- **② SSE 系统帧**：`edit_outcome` 帧由服务端状态（`dirty/saved/cancelled`）钉死 `status`，前端**以帧为准**渲染成败口径，Agent 文本仅作辅助（确定性）。

这是原 `correctSubAgentResult`（JSON 矩阵改写）的合理下沉：从"事后改写工具结果"→"前端按系统帧渲染口径"。净简化。

## Gotcha: VLLM 工具调用解析

`VLLM` provider 通过 `chat_template_kwargs.enable_thinking` 传递思考开关，并从 `reasoning` 字段读取思考文本。真实集成测试必须禁用思考。若响应是 `finish_reason=tool_calls` 但 `tool_calls=[]`，问题在 VLLM 服务的 tool-call parser 配置，客户端不得伪造工具调用或把集成测试改为跳过；测试应失败并显示此诊断。

## Gotcha: AgentEvent.Complete 是唯一的循环结束钩子

nonchain `Agent.Builder` 无 `onComplete`/`afterLoop`/`finally` 方法；`ChainCallback` 只有单次 LLM/工具调用粒度回调，无循环结束事件。唯一能拿到"agent 循环结束"信号的是 `run(msg, Consumer<AgentEvent>)` 流式重载里的 `AgentEvent.Complete`。`maxIterations` 耗尽（默认 `graceTurns=3`）也会发 `Complete`，因此 flush 天然覆盖超时路径。**非流式 `run(msg)` 重载不发 Complete**——demo 必须用流式重载。

## Convention: Agent 评测基线（headless）

`nondocx-examples/.../examples/eval/` 是当前工具面的 headless 评测基线，不是生产代码：

- baseline 28 条（12 初版 + 12 条 P3 扩展：列表/删除/歧义指代/范围限定替换/带格式替换/
  加行/多步组合/模板假值条件/同段双修订/多锚点行距/既有词加粗/修订带格式替换 + 页眉写
  文本 + 修订格式变更 + 既有词加下划线 + 批注回复），seed 由
  `Docx.create()` 构造，check 只读最终 docx；另有 create 组 5 条（工具面 A/B）；
- 工具面与 demo 对齐（`current_document` + view/body/table/header/tracker + 只读 `review_intent`），
  但**不加载 6 条 Skill**，以隔离工具面本身；
- 保存仍由应用层强制（`EvalRunner` 在 `Agent.run` 返回后调用 `save_docx`），不暴露给模型；
- `EvalTasksTest#everyTaskFailsAtLeastOneCheckOnUnmodifiedSeed` 是防恒真 check 的硬约束：
  每条任务在未修改 seed 上必须至少失败一次；
- **check 还要防退化通过**（2026-10-30 教训）：通过条件必须排除「能力弱的面用退化方式
  满足字面断言」——bold-existing-phrase 曾被 full 面「整段唯一 run 全加粗」空洞通过
  （「其余未误加粗」找不到非目标 run 可检）。修法是严格子集断言（存在目标词以外的
  文字 ⇒ 必须存在非粗体 run）。写跨面任务的 check 时问一句：**能力不够的面会用什么
  退化解满足这条断言？**
- full 面静态缺口任务 flag `capabilityGap=true`（13 条，`EvalTasksTest#
  marksKnownCapabilityGapTasks` 锁定）：页脚写/批注创建/批注回复/列表/段落删除/真空单元格表格行/
  模板填充×2/run 拆分/页眉写/修订格式变更/既有词加下划线（run 拆分同根因，full 面
  `update_run_style` 与 `mark_style_change_tracked` 都按 run 定位、无 run 拆分）。flag 只影响
  报告分类列，compiler 面全过时 inert；
- 运行：`mvn -q -pl nondocx-examples -Dexec.mainClass=...EvalMain exec:java`；
  产物在 `target/eval/<runId>/`。

**已知限制**：当前 `chain 0.11.0` 的 VLLM streaming provider 未返回 usage，报告 token 记为 0；
这是 provider 限制，不是评测回归。升级 provider 后自动恢复。

**2026-10-29 v1 结果**：8/10 通过，平均 6.8 次工具调用；2 条失败均为已知能力缺口
（正文行距无工具、页脚只读）。同日修复正文行距工具 + header/footer 只读 ref 解析后，
`body-font-line-spacing` 复跑通过；页脚 PAGE 域写入仍为缺口。
详见任务 `10-29-agent-eval-baseline/baseline-summary.md`。

**2026-10-30 compiler 面（8 工具）**：22/22，平均 4.68（runId `20261030-113314-518`）。
P3 扩展 10 条首跑全过；歧义指代/范围限定各 4 次，同段双修订（独占拒绝→拆分）6 次。
**2026-10-30 行内格式补齐后**：23/23，平均 4.26（runId `20261030-124819-241`）；
replace-with-format 9→4 次（`text=**…**` 一步命中），`validate_document` 全程 0 调用。
**2026-10-30 tracked 行内格式后（终版）**：24/24，平均 4.21（runId `20261030-152310-495`）；
tracked-replace-format 首个 op 即正确，复审引用修订条目的 bold 证据判「达成」。
**2026-10-30 full 面对齐复跑**：14/23，平均 11.83（runId `20261030-125616-728`，
bold check 加严口径）——8 个失败全部是静态能力缺口（页脚写/批注/列表/段落删除/
真空单元格/模板/run 拆分），零「任务可做但做砸」；4 任务撞 24 轮上限。原十任务
9/10、平均 7.0（612 时 6.2）：观测面富化不改变 full 面 baseline。已知边界（2026-10-31
更新）：页眉写 compiler 面已补 `header.set_text`（本条记录时为「两面皆无」）；full 面
写工具 ref 仍只解析正文，页眉写仍为 full 面缺口。
**2026-10-30 full 面 24 任务口径**：14/24，平均 9.88（runId `20261030-220341-436`）——
9 条缺口 flag 任务如期失败（通过集与 728 完全一致，零回归）；tracked-replace-format
是全链首个「可过而未过」：模型走「target_text 外科 del + 段尾 bold ins」（ins 无位置
参数），复审与 live 读侧都看不到位置错误（可观测性缺口伪装成能力缺口，docs/11 §6.14）；
整 run 替换 workaround（update_run_style 加粗源 run → replace_run_tracked 继承 rPr）
由 toolkit `TrackedReplaceFormatWorkaroundTest` 实证可过全部 check——行为失败，不 flag。
另踩实：move 对按 id accept 后 live view 抛 XmlValueDisconnectedException（落盘完好，
TODO #009）。**评测任务考察工具选择本身——prompt 不得提示用哪个工具。**
**2026-10-31 页眉写 op 后**：25/25，平均 4.28（runId `20261031-021426-557` @80aa220，
compiler 面 8 工具）——header-write-text 首个 op 一步命中（行内标记直入 text）；
review_intent 复审一次「未达成」误报后模型经 read_document 页眉元数据行自证收尾、
零重复写入（写读同批读侧观测把复审误报闭环，docs/11 §6.15）。full 面对照
（runId `20261031-021922-108`）：11/25 受模型服务 502 干扰（8 任务 calls=0 未调通），
通过集与 §6.14 完全兼容、零能力回归；header-write-text 干净归因 check_failed 撞
24 轮（页眉写物理不可达），capabilityGap flag 成立（第 10 条 gap 任务）。
**2026-10-31 格式变更修订 op 后**：26/26，平均 4.23（runId `20261031-092431-976` @0c5de5f，
compiler 面 8 工具）——tracked-bold-phrase 首个 op 一步命中（`tracked.set_style
find=逾期率 bold=true`），review_intent 复审直接引用 rpr_change 证据（作者+RUN_PROPERTIES
新[b]/旧[]）判「达成」、无误报（PROPERTY 修订证据进复审查看面，比 §6.15 自证回路进一步，
docs/11 §6.16）；bold-existing-phrase 5 次、tracked-replace-format 4 次不变，零回归。
full 面本批未复跑：tracked-bold-phrase 的 gap flag 依据 bold-existing-phrase 同根因结构性
归因（mark_style_change_tracked 按 run_index 定位、无 run 拆分）。
**2026-10-31 批注回复 op 后**：28/28，平均 4.18（runId `20261031-235355-433`，compiler 面
8 工具）——comment-reply 首跑即过（current_document → read_document → `comment.reply
comment_id=0` → review 达成，4 次调用），27 条既有任务零退化；模型把读侧 `#0` 原样用作
`comment_id`，寻址链一次命中。token 列仍 0（chain provider 已知限制）。

## Convention: ref 的容器边界（读/写分离）

`ElementResolver` 有两个段落解析入口，**不得混用**：

- `resolve(ParagraphRef)`：只扫正文 `document.paragraphs()`，是写工具的唯一边界。
- `resolveAny(ParagraphRef)`：扫正文 + 表格单元格 + 页眉 + 页脚，**只允许只读路径**
  （`view_element` / `read_paragraph`）使用。

`read_run` 的 `ref` 路径可解析页眉/页脚/表格 run（只读）；`paragraph_index + run_index`
仍只解释为正文。写工具（`replace_run_text` / `update_run_style` /
`update_paragraph_alignment` / `update_paragraph_spacing`）遇到页眉/页脚/表格 ref 时
必须返回明确「仅支持正文」错误，不能静默按正文索引写入。

**为什么**：页脚 ref 若被写工具当成正文，会出现「工具返回成功、实际改了正文」的静默
错目标。2026-10-29 的页脚评测复跑观察到：页脚 ref 被拒绝后，模型退回
`replace_run_text(paragraph_index=0)`，把正文改成「第 页」；评测的「正文不被误改」
check 捕获了它。仅靠 ref 校验无法阻止模型主动选正文索引，后续需要显式 `scope`/容器
校验或 IR patch。

`view_element` 的 paragraph 详情输出 `location`（如 `页脚 section=0 variant=default 段落 0`）、
`alignment`（**恒出现**，未设置=left；命名与 `{align=…}` 写侧记号一致 left/center/right/both）
和 `lineSpacing`（>0 时），供复审确认目标容器、对齐与行距。run 详情（`view_element` 与
`view_annotated` expandRuns）输出 `font`（ascii/西文槽）**和** `fontEastAsia`（中文槽，core
`Run.fontEastAsia()`）——编译器写的是「西文 TNR/Arial + 中文宋体/黑体」双槽，只暴露 ascii
槽会把已正确的中文字体误判成「未设置」（heading-font 曾 24 次空转）。run 详情同时输出
`underline`（`Run.isUnderline()`）——`<u>…</u>` 写进去后只读复审只剩 `view_*` 一条观测面，
缺这一项会把已正确的下划线判「未达成」（与 fontEastAsia 同族）。

**复审盲区已补齐**（2026-10-30 第二批，同日评测三任务复审全部「达成」且给出具体证据）：
表格详情含 `cellTexts` 矩阵预览（≤6 行、每格截断）+ CELL/REVISION 详情实现；
`view_outline` 修订概览带 `countByAuthor` 与 `recent` 明细（ref/type/author/片段，ref 可直通
`view_element`）；`view_stats` 带 `footerText` 预览（截断 120，无页脚为 null）。
**只富化既有工具输出，不增工具数**——full 58 / compiler 6 基线不动。
第三批（同日，随 `comment.add`）补批注观测：段落详情 `comments` 数组（恒出现，空=无）、
`view_stats` `commentCount`、`view_outline` 批注概览
`CommentOverview{total,countByAuthor,recent[{paragraph,author,snippet}]}`（与修订概览同型）。

> **属性可见性是复审的地基**（2026-10-30 教训）：复审 SubAgent 只能依据工具**可见**的属性下结论，
> 「详情里没有 alignment」会被它解读成「未设置对齐」——`insert-centered-title` 曾因此空转 24 次
> （主模型第 2 次调用就已正确，8 次 review 全部误报「未居中」）。给复审需要核对的属性
> （对齐/行距/标题级别/中文字体/单元格内容/修订作者/页脚文本）加观测面时，**恒出现**优于
> 「设置才出现」：不给「属性缺失=？」留推断空间。

## Convention: 编译器工具面（compiler surface，实验性）

「文档 IR + 编译器」路线（`docs/11` §5 P1）落成了第 9 组工具 `CompilerTools`
（`create_document` / `read_document` / `validate_document`，能力清单 EXPERIMENTAL 级）。
工具面约定：

- **会话换血不换柄**：`create_document` 经 `ToolkitToolContext.replaceSessionDocument`
  替换 docId 背后的 Document（与 `SessionTools.reopen` 同一路径）：句柄不变、generation+1、
  旧元素引用失效。失败路径（解析/编译/profile 错误）**不触碰会话**。
- **demo/eval 的 full 面不 scan `compiler`**（保持 58 入口基线可对比）；compiler 面由
  应用层显式组装：`current_document` + `compiler` 四工具（create/read/validate/edit）
  + 只读 `review_intent` = 6 入口。
- **demo 默认 compiler 面**（2026-10-30 起）：`AgentBridge.buildToolRegistry(surface,…)`
  按面装配（compiler = documentTools + `toolkit.compiler`；full = 原六组 scan），
  `NONDOCX_AGENT_SURFACE=full` 回退。**配套必须随面切换**：system prompt
  （`systemPromptFor`）与 Skill 策略（`skillRegistryFor`——full 面 Skill 教的是
  compiler 面不存在的工具，compiler 面必须空 `SkillRegistry`）。复审 SubAgent 两面共用
  （仅 `toolkit.view`，物理保证不变）。`validate_document` 归只读前缀（质量检查不置
  dirty，纯咨询轮不触发落盘）。测试 `SurfaceSwitchTest` 锁定双面装配。
- **eastAsia 字体槽分离是编译器独有兜底**：core 公开 API `font()` 走 POI 四槽同写
  （ascii/hAnsi/cs/eastAsia 同名）；规范的中文排版需要「西文 TNR + 中文宋体」分离。
  编译器经 `raw()` 只覆写 eastAsia 槽（`DocumentCompiler.applyRunFonts` 是唯一用点，
  core 提供公开分离 API 前不要在其它工具类复制此逻辑）。
- **评测 A/B**：`EvalMain --surface full|compiler --group baseline|create`；create 组
  （5 条从零建文档任务）两面通用，是「调用数 10+ → 2~3」假设的判定口径。
  `EvalRunnerTest#compilerSurfaceExposesFiveEntriesOnly` 锁死 5 入口数。
- **read/write 同构**：`read_document` 输出的 Markdown（短 ID 锚点是 HTML 注释）可原样
  再作为 `create_document` 输入——解析器把 `<!-- … -->` 当元数据剥掉，round-trip 不产生
  脏块。改输出格式时保持这一性质（`CompilerPipelineTest#markdownViewRoundTripsCompiledDocument`）。
- **edit_document 原子性与范围结构预检**（P2，2026-12-29 首期强化）：`PatchEngine` 先 preflight
  全部 op（锚点存在/参数合法/find 非空且在文中（非重叠命中非空）/行列在界/表格块仅 end/前序删除的锚点
  不得复用/批注 id 存在且是根批注），且对 `replace_text`/`tracked.delete`/`tracked.replace`/
  `tracked.set_style` 的**每个非重叠命中区间**调用 core `Paragraph.validateTextRange` 只读预检
  （超链接、图片、域、既有 ins/del 修订标记段落按段保守拒绝即使目标在链接旁；目标带 `rPrChange`、
  越界、拆代理对、跨批注锚点边界或非纯 `w:t` 切片节点也拒绝）。任一可预见失败转抛 `PatchException`
  （消息含 `op[i]`、锚点与中文原因）且**零写入**，`dry_run=true` 与正式调用共用同一预检；工具层走
  `INVALID_ARGUMENT` 并附「（已拒绝，文档未被修改）」。前序合法 op（如先 insert 段落后改超链接段）也
  不会执行。执行期不可预见异常仍按「文档可能被部分修改」上报，**不得**伪装成「未被修改」——
  `PatchEngineTest#atomicPreflightFailureLeavesDocumentUntouched` 及超链接零写入回归测试锁死。
- **同锚点改文本独占与非重叠统一匹配**（P2 续，2026-12-29 更新）：`replace_text` 与 `tracked.*`
  （含 `tracked.set_style`）每批 ops 里对同一段落锚点至多一个改文本/格式独占 op（第二个认领者整体拒绝，
  提示拆两次 `edit_document`；`tracked.insert` 也独占）。但**单个 op 的 `find` 多处命中不再要求模型
  拆批**：`replace_text`、`tracked.delete`、`tracked.replace`、`tracked.set_style` 统一对同一份原文
  从左到右精确（大小写敏感）匹配全部**非重叠**区间（`occurrencesOf` 从 `found + find.length()` 继续，
  `aaa` 找 `aa` 只命中 `[0,2)`；替换词含查找词也不二次触发），预检后存数值 `[start,end)`，执行时
  **同一 op 的命中从右向左应用**——前一步在右侧生成的 `ins/del` 不改变左侧剩余区间的当前偏移（右侧
  del 文本不入 `text()`、新建 ins 不入 live `iruns`），左侧偏移无需按变化后的全文重算。同段重复文本
  会全部替换是首期的显式兼容调整。`tracked.insert` 仍段末插入、独占锚点、不走 `find`。
- **tracked.replace 是最小 diff**（P2 续）：core `Paragraph.replaceTrackedRange` 逐 run 切片
  del「find」范围 + ins 紧随其后（core 唯一的「定位 ins」下沉点在
  `TrackedChangeNodes.addInsertionAfter`——`addInsertion` 只能段末追加，直接组合会把 ins
  放到句号后）。XmlBeans 陷阱：`moveXml` 移动过的节点句柄会断连，靠 id 重查活句柄
  （`delById`/`insertedRunByRevisionId`）；accept/reject 在 POI 缓存之下改动，测试断言
  文本必须 save+reopen 再读（同批 tracked op 断言修订本身不受影响）。
- **页脚页码域必须带缓存结果**（P2 续）：纯指令域（begin/instr/end 三 run）的
  `footer.text()` 读出「第  页」无数字——所有 POI 系读者都看不到域值。core
  `Paragraph.addSimpleField(instruction, cachedResult)` 写五 run 形态
  （begin/instr/**separate/result**/end），result 是普通 `w:t` run（返回它，可链式设样式），
  Word/WPS 打开时重算。`footer.set_page_number` op 的 format 支持 `{page}`/`{pages}` 占位符，
  缓存值固定 "1"（多页文档里每页真值只有渲染引擎知道）。
- **read_document 的页脚元数据行**（P2 续）：`MarkdownView` 在正文后输出
  `<!-- 页脚: … -->`（存在且非空才输出）——页码写入后模型能读到核对；注释形态保
  round-trip（`CompilerPipelineTest#markdownViewShowsFooterAsMetadataAndKeepsRoundTrip`）。
- **header.set_text 页眉写 op**（v4，2026-10-31）：与 `footer.set_page_number` 同型——
  dispatch 不认领锚点、plan 签名无 anchor/snapshot、`changed` 报 `"header"` 字面量，
  **不占段落锚点**、可与正文 op 同批。`text` 必填非空（trim 后空白即 preflight 拒绝，
  零写入），行内标记复用 `MarkdownParser.parseInline` 全标记集 + `applySpanFormat`
  （逐 span `addRun`，内容语言与正文统一）。**追加语义**：`ensureHeader().addParagraph()`
  向默认 section 页眉追加一段，重复调用追加新段、不替换既有内容（替换语义留 future）；
  core 零新增（N5：写侧 `ensureHeader` 创建入口既有，`addParagraph` 返回普通 `Paragraph`）。
  已知边界：只写默认 section（多 section/变体留 future），无页码占位符（页码进页眉留
  future）。
- **read_document 的页眉元数据行**（v4，2026-10-31）：与页脚行同族惯例——
  `<!-- 页眉: … -->` 输出在**页脚行之前**（与页面物理顺序一致），存在且非空才输出、
  多行转 `" / "`、截断时不输出；读侧走 `doc.header()` 只读**绝不创建**（N5 读写分离，
  读视图不得触碰创建路径）；round-trip 由
  `CompilerPipelineTest#markdownViewShowsHeaderAsMetadataAndKeepsRoundTrip` 锁定。
  写读同批落地（§6.6/§6.13 教训：只有写侧 op 没有读侧观测，复审会误报「未达成」）。
- **tracked.set_style 格式变更修订 op**（v5，2026-10-31；2026-12-29 预检与匹配对齐）：对既有文字的**格式变更本身算
  修订**（rPrChange 属性修订，非 tracked.replace 的 del+ins）——`find` 精确子串从左到右非重叠定位
  （全部非重叠命中统一处理、倒序应用；预检同样走 `validateTextRange`，超链接/既有修订段落与目标
  已有 `rPrChange` 在预检即拒绝零写入；同一 op 拆出的目标区间互不重叠，不会对刚 commit 的 run 二次
  commit），`bold`/`italic` 三态显式（true 设置/false 取消
  `w:val="off"`/缺省不动，至少给一个），`author` 必传。core 走 `Run
  .commitStyleAsTracked` 两步式契约：**快照必须在 run 拆分后取**（`copyRun` 拷贝
  继承源 run 完整 rPr，拆分后快照=源样式）→ 改格式 → commit。拆 run 沿用自身
  的 `copyRun` 倒序插入技法（顺序拷贝「上一份拷贝」格式逐份累积）。**参与**
  同锚点独占（虽不改 `text()`，但拆 run 重建段落 run 结构，同批改文本 op 的定位可能失效
  ——保守与 tracked 族同列；comment.add 的「不改文本不独占」先例不适用于会重建结构的 op）。
  读侧三处写读同批：MarkdownView 文档尾 `<!-- 修订#N: … -->` 元数据行（全修订类型，
  PROPERTY 类带新旧属性摘要，无修订零输出）、view REVISION 详情 property 摘要（口径与
  `TrackedChangeQueryTools.appendDetails` 一致）、outline recent[] 对 RPR_CHANGE 的
  bold/italic/snippet 取证（从 newSummary 按 token 精确匹配派生，`bCs` 不误中 `b`）。
  已知边界：`PropertyChangeDetails.summarize` 只记属性名不记方向（取消加粗的新摘要同为
  `[b]`），方向证据看 run 实际格式；同一 run 重复 commit 会追加新 rPrChange（core 语义，
  op 不去重）。
- **read_document 的修订元数据行**（v5，2026-10-31）：与页眉/页脚/批注元数据行同族——
  文档尾（页脚行之后）输出 `<!-- 修订 N 条 -->` + 每条 `<!-- 修订#id: TYPE author=… -->`
  （TEXT 类带截断 snippet、PROPERTY 类带 `属性=RUN_PROPERTIES 新[b] 旧[]`），无修订
  **零输出**（零噪声）；round-trip 整行注释剥离；枚举失败防御性只丢观测行（与
  SnapshotBuilder 既有 catch 手法一致）。
- **comment.add 与批注观测**（v3，2026-10-30）：`comment.add`（`anchor+text+author` 必传）
  委托 core `Paragraph.addComment` 整段范围批注。批注**不改段落文本**，不参与同锚点
  改文本独占（`claimAnchor` 只管 tracked.\*/`replace_text`）——可与 `replace_text` 同批
  作用于同段。comment→paragraph 映射的唯一公共入口是 core `Paragraph.comments()`
  （活对象语义；POI CTP 子树扫描下沉 `CommentNodes.commentsAnchoredIn`）。已知读侧语义：
  `addComment` 把 `commentRangeStart` 插在段首，同段多条按 XML 出现序读取是**后写先出**
  （LIFO）——断言顺序时注意。新增「作者署名标记」类能力时写读必须同批落地：只有写侧
  op 没有读侧观测，复审会把已正确的文档误报「未达成」（§6.6 同族教训）。
- **read_document 的批注元数据行**（v3；v6 起带 id 与线程关系）：`MarkdownView` 在被评段落行后输出整行
  `<!-- 批注 pN #id [作者]: 内容 -->`（每条一行），**标题段落同样输出**（早期标题分支提前 return，
  把挂在标题上的批注吞掉了——观测盲区已修）。`#id` 是 `comment.reply` 的寻址键；回复批注在 `#id`
  之后、`[作者]` 之前插 `回复#父id`，父行在前、回复行紧随（回复锚点紧贴父批注 start）。round-trip 由
  「解析器跳过整行注释」保证（`CompilerPipelineTest#markdownViewShowsCommentAsMetadataAndKeepsRoundTrip`、
  `#markdownViewShowsReplyThreadWithParentIdAndKeepsRoundTrip`、`#markdownViewShowsCommentOnHeadingParagraph`）。
- **comment.reply 批注回复 op**（v6，2026-10-31）：按**批注 id** 寻址（`comment_id` = 读侧批注行的 `#N`，
  容忍前导 `#`），`text`/`author` 必传；与 `footer.set_page_number`/`header.set_text` 同型——**不需要
  anchor、不占段落锚点、可与正文 op 同批**，也不改正文、不受同锚点改文本独占约束。preflight（零写入）：
  id 归一化后为空、`Comments.get(id)` 未命中、目标本身是回复（**MVP 只允许一级回复**，拒绝时给出根批注 id）
  都整体拒绝。执行期调 core `Comments.reply`，`changed` 记 `comment#<id>`。理由：core 早有 reply 能力，只加
  写侧不补读侧观测，复审会把已写入的回复误判「没回复」（§6.6 同族）。多级回复与表格单元格内批注通道留 future。
- **fill_template 的重写策略**（P2 收尾，2026-10-30）：跨 run 占位符按 `paragraph.text()`
  合并命中后，重写用「首 run 承载全文、其余 run 清空」——**不要**删光重建单 run：重建要克隆
  样式，而 `Run.font()` 写侧是四槽同写，会把西文字体名写进 eastAsia 槽污染中文。表格模板行
  复制必须走 core `Table.copyRowTo`。缺 key 的占位符**保留原样 + warning**（模型可补数据
  重试），不做 preflight 拒绝——宽容降级优于静默清空。
- **POI 5.3 表行缓存的脱链陷阱**（P2 收尾，字节码验证）：`XWPFTable.addRow(row,pos)` 把传入
  wrapper 塞进 `tableRows` 缓存，却把内容**复制**进自建的新 tr——传入脱链 copy 时，经返回行的
  写入落进不在文档树里的对象，**内存读正确、落盘 XML 原样**（fill_template 首版 eval 踩中；
  `getRows()` 无缓存重建路径）。`copyRowTo` 用**影子行技法**破局：手动 `insertNewTr` 得到树内
  元素并填充 → 传包树内元素的 wrapper 给 `addRow`（缓存正确、XML 多出一行复制内容）→
  `removeTr` 删掉影子行。测试必须 **save+reopen 断言**——纯内存断言测不出这类陷阱
  （`TableTest#copyRowToReturnedRowWritesIntoDocumentTree` 锁死）。
- **replace_text 的内容语言与局部范围写回**（P3，2026-10-30；2026-12-29 首期改为 core 局部替换）：
  `replace_text` 的 `text` 解析 Markdown 行内标记（`**粗**`/`*斜*`/`` `代码` ``/`<u>下划线</u>`，未闭合原样
  保留），与 create_document 正文、table.set_cell 同一内容语言——**全链路唯一按字面处理文本的路径就是
  bug**。给既有文字加粗 = 身份替换 `find=X text=**X**`（加下划线同形：`text=<u>X</u>`）；整段加粗用
  `set_style` 的 `bold`/`italic` 布尔。所有非重叠命中统一走 core `Paragraph.replaceRange` 局部写回：
  无行内标记调 `replaceRange(start, end, text)`（单 run 命中原位改文字；跨 run 返回新文字 run）；带格式
  调 `replaceRange(start, end, spanTexts)` 再对返回 run 逐片 `applySpanFormat`（core 已让每个片段独占 run
  并独立深拷贝命中起点完整 `rPr`，前后缀隔开——**不要再**走 `copyRun` 自管拆分或整段重建，也不再产生
  「跨 run 重建丢格式」warning）。每处命中继承**各自命中起点**完整 `rPr`（含 eastAsia 槽，切勿用
  `RunStyle`/`font()` 四槽同写重建污染中文槽），跨 run 后缀保留末个源 run `rPr`；范围外独立 run 的
  `XWPFRun` 身份不变（`RunRef` 可读写）。`applied` 仍按 op 数计，`changed` 每 op 记锚点一次。
- **批注/样式与文本替换组合顺序**（2026-12-29 首期）：`comment.add` 与 `set_style`（普通非 tracked
  `set_style`）不占改文本锚点独占，可与 `replace_text` 正反序同批：`comment.add` 引入的零宽
  `commentReference` run 被 core 范围映射跳过并原样保留，新内容插在被消费 run 原位置而不落到
  `commentRangeEnd` 之外（四处批注 ID 与覆盖范围重开后不变）；`set_style` 先执行时 core 执行期重取当前
  run 的 `rPr`（不用预检快照覆盖刚设置的字体/粗斜），`replace_text` 先执行时后续 `set_style` 作用于
  更新后的 `paragraph.runs()`——按操作顺序生效。`tracked.replace`/`tracked.delete` 同样跳过零宽引用
  run，支持前序 `comment.add` 后同批执行。
- **tracked 行内格式与修订观测**（P3，2026-10-30）：`tracked.insert`/`tracked.replace` 的
  `text` 同样解析行内标记（`**粗**`/`*斜*`/`` `代码` ``/`<u>下划线</u>`，内容语言统一，无字面路径残留）。多 span 走 core 多 run 变体
  （`addInsertion(author, texts)` / `replaceTrackedRange(..., texts)`）：**一条 `<w:ins>`
  内每段一个 run**（读侧聚合一条 INS），样式经返回 run 句柄设置。三个坑：①
  `unwrapRunsAndRemove` 的「child.moveXml + toNextSibling」循环在首个 moveXml 后游标
  失效——多 run ins 的后续 run 随 wrapper 被删（accept 丢文本），修法是 run 引用快照 +
  逐 run 独立 cursor；② **`text()` 的 live/reopen 语义不同**：del 文本永不进 `text()`，
  ins 文本 live 不可见（iruns 构造于段落创建，手术新增 ins 不入列）、save+reopen 后进入
  （iruns 重建自 XML）——eval 断言按 reopen 口径，agent 会话内 read_document 是 live 口径；
  ③ **修订内 run 不被 `runs()` 暴露（N14）→ 修订条目必须自带字符格式证据**：
  outline `recent[]` 与 REVISION 详情恒带 `bold`/`italic`（经 `raw()` 聚合，false 也是
  证据）——复审查不到修订格式就会把已正确的带格式修订误报「未达成」（§6.6 同族教训）。
- **`<u>` 行内下划线（P3，2026-10-31）**：内容语言补上最后一种缺形态——`<u>…</u>` 在
  create_document 正文/列表、`replace_text`、`table.set_cell`、`header.set_text`、
  `tracked.insert`/`tracked.replace` 全路径生效（`MarkdownDoc.Span.underline` + 两处 sink：
  `DocumentCompiler.fillPara`/`fillListItem` 与 `PatchEngine.applySpanFormat`，`table.set_cell`
  自带的 span 循环也要同改）。**写读必须同批**：`MarkdownView.renderRuns` 回显 `<u>…</u>`
  （下划线在内、粗/斜在外 → `**<u>x</u>**`），否则写进去的下划线在 `read_document` 里不可见、
  复审必然误判「没做」（§6.6/§6.13 同族）。解析契约：内层可再写粗/斜/代码（`withUnderline()`
  取并集）；未闭合/孤立/空标签原样保留字面；同名嵌套不解析；标题内不生效；create_document 的
  表格单元格是纯文本通道（`**` 与 `<u>` 同为剥标记，富文本单元格走 `table.set_cell`）。
  **加行内标记时 `formatted` 判定（`replace_text`/`tracked.insert`/`tracked.replace` 三处 +
  `table.set_cell` 的 `plain` 判定）必须同步加字段**——漏一处就会把标签当字面写进正文。
- **render_preview 只读且防环境坑**（P2 收尾）：渲染不改文档、不置 dirty（demo
  `READONLY_TOOL_PREFIXES` 含 `render_`）。soffice 路径经 `NONDOCX_SOFFICE`（默认
  `soffice`）；每次调用独立 `-env:UserInstallation` profile（LibreOffice 同 profile 单实例
  锁，并发静默失败）；超时销毁进程。集成测试用 `assumeTrue(soffice 存在)`——无
  LibreOffice 的 CI 跳过而不是红。
- **compiler 面是 8 入口**（P2 收尾起）：current_document + create/read/validate/edit +
  fill_template + render_preview + review_intent。eval（`EvalRunnerTest`）与 demo
  （`SurfaceSwitchTest`）双锁死；full 面 58 不变（不 scan compiler，A/B 基线保持）。
- **质量 post-condition（P2 收尾）**：create/edit/fill 三个写工具的成功路径自动跑 10 项
  检查，失败项放 `data.qualityIssues`、message 追加摘要；非阻塞（写入已发生，检查纯读）；
  dry_run 不跑；检查异常按「无信号」吞掉。**`toc` 建议项不进 post-condition**（内容完整性
  建议非写质量信号，恒触发即噪音）。seed 未排版的 cjk-indent 类警告保留但摘要标「提示性」，
  提示词同步声明「无需为 qualityIssues 追加修改」——防警告修复循环（模型看到警告就修
  用户没要的排版）。新增写工具时同样接 post-condition。
