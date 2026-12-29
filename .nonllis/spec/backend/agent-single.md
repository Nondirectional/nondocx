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
- **保存代码强制（软警告，第三期改为按成功写入事实判定）**：`AgentEvent.Complete` 是正常保存的唯一入口。轮末先确认当前会话有效（当前 `docId` 与轮首一致且 `session.getDocument(docId) != null`），未取消时仅当「其他写工具曾置保守 `otherWriteDirty` **或** 当前 `session.compilerWriteCount(docId) > 轮首计数`」才调用 `DocumentTools.saveCurrentDocument(false)` 落盘一次——**无质检门控**，复审未达成不拦截保存，复审结论随 `edit_outcome.qualityReport` 回传。保存走原子路径替换（见下文「原子保存」），禁止回退到截断覆盖。预演、预检拒绝、已恢复失败批次、纯缺键无写入填充、纯只读均不单独触发保存；前批成功写入的事实不被后续失败清除。
- **dirty 检测与 `writeIssue`**：只读判定（`isReadonly`）按工具名前缀：`view_`/`read_`/`get_`/`list_`/`search_`/`check_`/`validate_`/`review_`/`render_` 及精确集合 `current_document`/`describe_capabilities`/`get_subagent_result`/`steer_subagent` 为只读；**未知工具视为写**。`isReadonly` 同时服务于 `beforeToolCall` 取消拦截（取消后 block 一切非只读写工具，含 `edit_document`）与结果瘦身。`afterToolCall` 中 `create_document`/`edit_document`/`fill_template` 三个 compiler 写工具**不再**无条件置 `otherWriteDirty`，改看会话 `compilerWriteCount` 增量；其余非只写工具（full 细粒度写、未知工具）仍保守置 `otherWriteDirty=true`（full 可能部分成功）。同时从**精简前**的 compiler 原始回执解析记录 `writeIssue`：解析失败累计为 `unknown`（`unknown` 优先于 `failed`），解析出失败置 `failed`，后续成功/预演不清除。禁止用 `generation`、`changed.size()`、模板业务计数、`ToolEnd` 文案或瘦身后的字符串决定保存。
- **只读复审 SubAgent 构造**：`registerSubAgent("review_intent", ...)` 的 `toolRegistry` 必须**仅 `scan(toolkit.view)`**——不 scan 任何写工具、不 scan 任何含 save 的类、不注册嵌套 SubAgent。这是 spec 允许例外的物理保证，须有测试断言。
- 无"漏调 check 兜底"：复审为软警告，不拦截保存，故判定本轮需保存时无论是否调过 `review_intent` 都直接落盘；复审结论缺失只是 `qualityReport` 为空。
- SSE 使用 `edit_outcome` 帧返回权威成败状态（`status`: `noop`/`saved`/`rolled_back`/`cancelled`）；`doc_changed` 仅在服务端保存成功后发送。
- `trace` 保留 Agent 的工具 `tool_start`/`tool_end`（单 Agent 下写工具事件直接可见，可观测性优于 SubAgent 模式）。

### 4. Validation & Error Matrix

| 本轮事实（服务端结构化状态，禁止按 `error` 中文关键词分支） | 文件、会话与帧行为 |
|---|---|
| 纯只读、纯预演、纯预检拒绝、已恢复的纯失败批次、纯缺键无写入填充（本轮无成功写入且会话有效） | 保存 0 次、不重开、不换 key：发 `edit_outcome`（`status=noop`, `changed=false`, `writeIssue` 按回执记录） |
| 有成功写入（含前批成功 + 后批拒绝/已撤销；含无位置插入、空列表删行）+ 复审达成/未达成/缺席 | `Complete` 保存 1 次（软警告门控不存在），原子替换成功后先更新 `currentKey` 再发一个 `edit_outcome`（`status=saved`, `changed=true`, `writeIssue`）和一次 `doc_changed`；混合结果 `writeIssue=failed` 提示仅成功部分已保存 |
| 句柄失效（`docId` 变化/为空、`getDocument` 为 null、计数读取失败） | 禁止保存，清理失效句柄并置 `docId=null`，发 `error`（说明会话不可用与未保存风险），随后 `done`；**不发 `edit_outcome` 或 `doc_changed`**，下轮须重新 `openCurrentDocument` 后才运行 Agent |
| 保存决定前已取消（含首次写入前取消） | 后续写工具被 `BeforeToolCall` block；已有写入/未确认写入则从磁盘原件重开，重开成功发 `edit_outcome`（`status=cancelled`, `changed=false`），无刷新；无需重开时直接发 `cancelled`；重开失败则清理句柄发 `error`（不得声称已回滚） |
| 已知未替换保存失败（`DocxIOException`/`SaveOutcome` 非 uncertain 失败） | 尝试从磁盘重开丢弃本轮未保存写入：重开成功 → `edit_outcome`（`status=rolled_back`, `changed=false`）、旧 key 不变、无 `doc_changed`；重开失败 → 清理句柄发 `error`，不谎称已回滚 |
| 移动结果未知（`DocxSaveUncertainException` / `SaveOutcome.uncertain` / 保存器未预期异常） | 标为结果未知、停用当前内存句柄（`closeDocx` 内存对象、`docId=null`），禁止自动重试或用旧内存覆盖目标，发 `error` 提醒核对磁盘与预览版本，不发 `doc_changed` |
| Agent 在 `Complete` 前异常退出 | **不在 `finally` 保存**：未写入直接发 `error`；有待保存/未知写入则尝试重开原件（成功说明已恢复，失败清理句柄说明恢复失败），随后尽力发 `done` |
| 文件已替换后发生 key/日志/SSE/`agent.run` 返回异常或重复 Complete | 维持已确认保存事实，以 `turnId`+完成标记幂等，不二次保存、不重开回滚，尽力提示刷新方式；`finally` 只清理本轮上下文并尽力发 `done` |

> 进入轮末时采样一次取消状态；一旦决定进入保存，`saver` 收到 `cancelled=false`，此后迟到的取消不能撤销已开始保存或把 `saved` 覆盖成 `cancelled`。
>
> `edit_outcome` 兼容字段为 `turnId / status / changed / qualityReport / error`，另增可选 `writeIssue`（`none`/`failed`/`unknown`，老回放缺省按 `status` 与 `changed` 理解）。**仅 `status=saved` 的 `changed=true`**。`status` 仍只有 `noop`/`saved`/`rolled_back`/`cancelled` 四值；结果未知/恢复失败/句柄失效使用 `error` 帧而非伪造四值状态。一次完成最多一个 `edit_outcome`、最多一次保存、最多一次 `doc_changed`。

### 5. Good / Base / Bad Cases

- Good：用户请求"在文档开头添加居中标题"，Agent 调 `current_document` → `insert_paragraph(body_index=0, heading_level=H1, alignment=CENTER)` → `review_intent`（复审 SubAgent 读文档对比请求）；循环结束，应用层 flush 落盘，复审结论随 `edit_outcome` 回传。
- Base：用户询问文档有几段，Agent 只调用 `view_stats`，本轮无成功写入，不触发落盘、不触发复审。
- Bad：给 Agent 注册 `save_docx`/`save_current_document` 工具；给 `review_intent` 的 toolRegistry scan 任何写工具；恢复会编辑/保存的 SubAgent 委派层、计划/分派/提交。

### 6. Tests Required

- 单元测试：`saveCurrentDocument` 被轮末调用时无质检门控走原子保存；取消拒绝保存；重新打开后未保存改动不存在；save 不暴露为工具。
- 保存判定测试：只读前缀（含 `review_`）只读；compiler 三写工具不直接置 `otherWriteDirty`（看 `compilerWriteCount` 增量）；full/未知写工具置 `otherWriteDirty`（安全默认）。
- 结果瘦身测试：写工具结果瘦身为一行确认（不回显 data）；复审结论摘要截断 + note 存档提示；`parseVerdict`/`summarizeReview` 三态解析。
- **只读复审 SubAgent 不变量测试**：断言 `review_intent` 的 ToolRegistry 仅含 `view_*`（不含任何写/保存工具）——这是 spec 允许例外的物理保证。
- `edit_outcome` status 派生测试：noop/saved/rolled_back/cancelled 矩阵；取消优先（仅在进入保存前采样生效）；复审未达成不进 rolled_back。
- 批次隔离与恢复测试（第三期）：R1 第二条已建空段后中断（保留甲、无乙/空段/新批注/修订/关系残留，`batch_rolled_back`、代次 +1）、R2 U+3000/空格/制表符 author 预演与正式均预检拒绝且备份 0 次快照保留、R3 模板 `toString()` 异常恢复、R4 空列表删行 `writeApplied=true` 而纯缺键 false 且清快照；复杂正文 `rPr`/修订类型与作者/接受拒绝投影/关系目标/批注正文与线程扩展 ID 对比独立基准副本。
- 故障注入与生命周期测试：写包前 `backup_failed`（会话可用）、写包开始后与备用 `open` 失败 `session_invalidated`（禁止保存不可信文档）、恢复换入 `merge`/`invalidate` 抛错时去重各关一次并隔离、`close` 清理异常不推翻已确认结果、回执/质检异常不改报已提交写入失败；`read_document.data.generation` 一致，恢复后旧 SESSION ref 代次拒绝、PERSISTENT 段落按 paraId、另一句柄不受影响。
- 安全路径保存测试：`saveAtomically` 写入部分字节/关流/重开验证/权限复制/不支持原子移动/移动前未替换失败均保留原字节且首次目标不出现、暂存清理（清理失败进 suppressed）；模拟移动已生效后抛错抛 `DocxSaveUncertainException` 且不回写旧内存；同路径覆盖与首次保存可重开、旧 `save` 流所有权不变。
- 轮末与并发/前端测试：覆盖轮末状态表全部行与重复 Complete 幂等（真实 toolkit + 临时 DOCX + 计数保存器 + 内存帧接收器）、门闩验证上传/重置与聊天互斥且 `cancel` 免锁、A1 真实批次恢复后 demo 自动保存重开只见初稿+甲；Node `vm` 伪造 SSE 回放核对 noop、混合成功、unknown、取消、回滚与保存后异常在实时与回放文案一致。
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
// documentTools.saveCurrentDocument() 是普通方法（无 @ToolDef），由 AgentEvent.Complete 轮末写入事实判定触发，内部原子保存、无质检门控。
```

## Convention: 保存不是 LLM 职责

`save_current_document` **不是** `@ToolDef`。它是 `DocumentTools` 的应用层方法，由 `AgentBridge` 在 `AgentEvent.Complete` 时调用。这从源头消灭"LLM 漏调 save / 谎报成功"，无需 SubAgent + 真相纠正编排层。一旦把 save 暴露为工具，"自述 ≠ 真相"的鸿沟立刻回归。

## Convention: 记忆污染治理（α 瘦身 + β note）

单 Agent 持久记忆窗口（`MessageWindowChatMemory`，按条数淘汰不按 token）会被写工具结果/复审结论撑爆。SubAgent 的"无记忆"曾是天然 GC 边界，回归后必须手动重建等价机制：

- **α 写工具瘦身**：写工具（insert/replace/delete body、table、修订等）的 `AfterToolCall` 把结果改写为一行确认（"✓ insert_paragraph：已插入"）。LLM 刚写完，不需回显全文。**精确边界（`AgentBridge.slimWriteResult`）**：它只输出 `✓/✗ + tool + "：" + parsed.message()`，**丢弃 `code`、`data` 与 `suggestion`**（`ToolResultRenderer` 的 `message` 字段不含尾附的 `[code]` 也不含 `suggestion`）。因此编译器严格入口（`edit_document` 等）所有**预检拒绝**的 `message` 本身必须自含：`op[i]` 与失败锚点/批注 `#id`、原因、「文档未被修改」承诺以及恢复办法（如「重新 `read_document` 按内容选完整锚点」），**禁止**把恢复指引只放进 `suggestion` 或 `data`。会话保护入口执行期失败若已成功恢复，`batch_rolled_back` 的 `message` 必须自含「本批已撤销」「之前成功的修改仍在会话中」与「重新 `read_document`」指引（**不得**写「可能部分修改」）；`session_invalidated` 的 `message` 必须说明会话已失效不可继续读写保存、此前未保存修改可能丢失、需重新打开文件（不得谎报已恢复或原句柄可用）。底层无会话保护路径（直接 `PatchEngine.apply` 等）的执行期异常才仍按「可能部分修改」口径处理。
- **β note 隔离**：`review_intent` 复审结论原文挂 `Message.note("review_report", 全文)`（`llmVisible=false`：不占窗口、不喂 LLM），紧凑摘要（`summarizeReview`：三态 + 截断 diff）作真工具结果喂 LLM。
- **读工具保持全量**：`view_*`/`current_document` 的输出是 LLM 推理的必要输入，不瘦身。

`Message.note` 的约束：`llmVisible=false` 意味着 LLM 看不到它，只能用于"给 UI/应用层重放但不喂 LLM"的数据。LLM 要据之推理的内容**必须**是真 tool result。

## Convention: 编译器批次恢复、写入计数与安全路径保存

### 1. 三个完成时点不可混同

① **批次进入会话**（`edit_document`/`fill_template` 成功或 `create_document` 发布成功，内存已改但未落盘）→ ② **本轮决定保存**（`AgentEvent.Complete` 时确认句柄有效、未取消且 `otherWriteDirty || compilerWriteCount > 轮首计数`）→ ③ **磁盘目标已替换**（同目录 `ATOMIC_MOVE` 返回）。`generation`（活实例代次）、`viewId`（读取标识）、`compilerWriteCount`（会话成功写入计数）、OnlyOffice `currentKey`（磁盘版本）各自演进：正常 `edit`/`fill` 成功不增 `generation`；恢复换入增 `generation` 不增 `compilerWriteCount`；保存不增 `generation` 也不增 `compilerWriteCount`。

### 2. `CompilerTools` 保护边界与 `BatchRecovery` 所有权

- 保护 `DocxToolkit.compiler` 及直接 `new CompilerTools(...)` 的 `editDocument`（5 参）/`fillTemplate`（3 参）/`createDocument`。工具参数与入口数不变（compiler 8、full 58），`editDocument`/`fillTemplate` **不加事务开关参数**。
- 预检通过且非 `dryRun` 才调 `beforeExecute`（正式 `edit` 备份至多 1 次；预演/预检拒绝备份 0 次，`dryRun` 连回调都不传）。`fill_template` 在调 `TemplateFiller.fill` 前 `prepare()` 一次（不预跑填充、不二次求值 `toString()`）。
- 备用树来自批前内存 `save(OutputStream) → Docx.open(InputStream)` 完整包往返（不写磁盘文件、不占新句柄、打开后尽快释放字节数组），不是只读主文档 XML，也不从磁盘原文件重开（否则会丢甲批未保存成功修改）。恢复基准是内存 DOCX 语义，**禁止**只比 `text()` 或 ZIP 字节相等。
- `BatchRecovery` 每次工具调用最多一个实例，跟踪 `standby`/`handedOff`/`writeStarted`：成功后 `discardStandby` 只关未移交备用树（不碰会话活树）；恢复成功经 `replaceSessionDocument` 移交所有权（此后 `BatchRecovery` 绝不再关 `standby` 或已被 `replaceSessionDocument` 关闭的 `original`）。`replaceSessionDocument` 只在最后一步关旧树并吞 `close` 异常，前序 `sessions`/`generations`/`references` 异常向外抛——因此其抛错意味着旧树尚未由它关闭，调用方可在 `invalidateSession` 隔离时按身份去重各关一次。
- 异常三分支（均 `writeApplied=false`）：写包前失败 `backup_failed`（`phase="backup"`，保留句柄/代次/快照/计数）；写包已开始或备用 `open` 失败 `session_invalidated`（`phase="backup"`，不执行业务写、隔离句柄）；备用就绪后业务失败恢复成功 `batch_rolled_back`（edit `phase="execute"` 带 `opIndex`，fill `phase="fill"` 不带 `opIndex`，`generation` 原值 +1，`writeTracker` 保留前批计数），换入/关键更新失败 `session_invalidated`（`phase="recover"`，data **不含 `generation`**）。
- `create_document` 先完整编译候选文档，成功后只调一次 `replaceSessionDocument`、计一次写入；候选未发布由创建方关闭。编译失败不改代次/快照/计数；发布后的回执/质检/旧树关闭失败不得改报「编译失败」——三个写工具都把提交后回执构造放在已确认写入与计数之后并做简短已确认结果兜底，避免客户端重试已写入批次。

### 3. Java 与工具的安全路径保存

- `Document.saveAtomically(Path)`：父目录须已存在（不替调用方建目录）；拒绝符号链接/目录/非普通文件/只读目标（POSIX 检查写权限位）；同目录 `createTempFile` → 写并关闭本方法流（`TrackingOutputStream` 捕获 POI 可能吞掉的首次流 `IOException`）→ `Docx.open(temp)` 重开验证并关闭 → POSIX 覆盖复制原权限位 → `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)`。移动成功后不再做任何会让保存改报失败的操作。
- 移动前故障、明确未替换（`MoveNotAppliedException`）和 `AtomicMoveNotSupportedException` 抛普通 `DocxIOException`；移动抛其他异常且无法确认目标状态抛 `DocxSaveUncertainException`（继承 `DocxIOException`，catch 先子类）。暂存清理异常以 `addSuppressed` 附在主异常上（主异常类型不变）；绝不删除 `target`、绝不先删后写或退回截断复制。
- `SessionTools.saveAtomically(String, Path)`（Java 公共方法、无 `@ToolDef`）负责建父目录并返回已确认绝对 `Path`；`SessionTools.saveDocx` 默认调它并保留原参数与成功 `已保存到 <绝对路径>` 回执，失败返回 `save_failed`：`unknown` 带 `data.targetState="unknown"`，其余带 `"unchanged"`。demo `DocumentTools.saveCurrentDocument` 直接调 Java 方法构建 `SaveOutcome`（不按回执字符串判保存成败）；`EvalRunner` 仍走 `save_docx` 生成结果文件（不套用 demo 的 dirty 决策）。
- 文件系统限制必须写进 Javadoc/文档：原子替换改变文件身份（inode），硬链接仍指旧 inode；不通用保证 ACL/所有者/扩展属性（POSIX 权限位保留）；不支持原子移动明确失败；不承诺断电刷盘持久性、多进程并发争用或磁盘替换与客户端通知原子完成。

### 4. demo 会话与锁纪律

- 放弃整轮/取消/已知失败回滚必须确认从磁盘恢复成功（`reloadCurrentDocumentFromDisk` 返回 true）才发 `cancelled`/`rolled_back` 或说明已恢复；`SessionTools.reopen` 失败时 demo 额外 `closeDocx` 并置 `docId=null`，下轮经 `openCurrentDocument` 开全新 ID，**禁止**在已删除代次的旧 ID 上重建或保留半重开树。`current_document` 同时检查 `docId != null` 与 `getDocument(docId) != null`。
- `DemoServer.documentMutex()`（即聊天 `CHAT_LOCK`）同时保护 `/api/chat` 与上传/重置的「`replaceWith` → 换 key → `clearMemory`（关旧句柄+开新句柄）」；`/api/cancel` **绝不**获取该锁。`runStream` 自身也在该锁内执行（可重入），开头发现无有效句柄时先打开全新句柄，失败发 `error`+`done` 停止本轮。
- 保存成功先记下 `finalized`/`savedToDisk` 事实，并在任何 `emit` 之前调 `session.bumpKeySafely()` 更新 `DocSession.currentKey`（指纹读取失败用版本号+唯一短后缀并记 SLF4J warn，不抛异常沿用旧 key）。之后的发送异常单独吞掉记录日志，不触发二次保存或回滚。
- `app.js` 的 `isReadonlyTool` 与后端 `AgentBridge.isReadonly` 保持一致；`edit_outcome` 权威文案由纯函数按 `status`+`writeIssue` 派生，实时 `handleSseFrame` 与回放 `replayTrace` 共用 `reduceTimelineEvent`。

## Convention: 取消真相（prompt 诚实 + SSE 系统帧）

单 Agent 文本流式、不可事后改写。取消竞态下 Agent 可能流式输出"已完成"。应对分两层：

- **① prompt 诚实**：`BeforeToolCall` block 消息含强指令"禁止声称已完成/已保存"（概率性改善）。
- **② SSE 系统帧**：`edit_outcome` 帧由服务端轮末结构化事实钉死 `status` 与 `writeIssue`，前端**以帧为准**渲染成败口径，Agent 文本仅作辅助（确定性）。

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
（`create_document` / `read_document` / `validate_document` / `edit_document` / `fill_template` /
`render_preview` 共 6 个 `@ToolDef` 工具，能力清单 EXPERIMENTAL 级）。工具面约定：

- **会话换血不换柄**：`create_document` 经 `ToolkitToolContext.replaceSessionDocument`
  替换 docId 背后的 Document（与 `SessionTools.reopen` 同一路径）：句柄不变、generation+1、
  旧元素引用失效（同时经 `ReferenceContext.invalidate(docId)` 释放位置读取快照）。失败路径（解析/编译/profile 错误）**不触碰会话与快照**。
- **demo/eval 的 full 面不 scan `compiler`**（保持 full 58 = 57 regular + 1 review 基线可对比）；compiler 面由
  应用层显式组装：`current_document` + `toolkit.compiler` 6 个普通工具 = **7 个普通入口**，
  + 只读 `review_intent` SubAgent = **8 入口**（`SurfaceSwitchTest#compilerSurfaceExposesExactlyEightEntries` 与 `EvalRunnerTest#compilerSurfaceExposesEightEntriesOnly` 锁定；早期「6 入口」为未加 fill/render 时的旧计数，已废弃）。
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
  `EvalRunnerTest#compilerSurfaceExposesEightEntriesOnly` 锁死 compiler **8 入口**数（早期 5 入口测试名已废弃）。
- **read/write 同构与完整锚点格式**（2026-12-29 第二期更新）：工具层 `read_document` 输出紧凑 Markdown，
  段尾/表尾为 `<!-- pN@viewId -->` / `<!-- tN@viewId -->`（`viewId` 为每次成功读取新生成的 8 字节随机小写 hex 16 字符，
  同一视图共享同一 `viewId`；批注行 `<!-- 批注 pN@viewId #id [作者]: … -->`，回复行带 `回复#父id`）。
  `ops[].anchor` 位置值是**注释内的完整 token**（如 `p1@7cd41a036b29e50f`，不带 `<!-- -->`）。所有锚点都是 HTML 注释，
  视图可原样作为 `create_document` 输入（`MarkdownParser` 剥注释 round-trip 不产生脏块）。**列表项锚点行尾内联**：
  `MarkdownParser` 列表分支必须对剥掉 `TRAILING_COMMENT` 后的 `lines[i]`（不是未剥注释原行，也不是已 `trim()` 丢缩进的 `line`）
  匹配 `LIST_BULLET`/`LIST_NUMBER`，否则行尾 `<!-- pN@… -->` 会残留进列表项正文或丢嵌套缩进 `level`（`MarkdownParser` 两行修正 +
  `CompilerPipelineTest` 锁定）。底层 Java `MarkdownView.render(Document,int)` 仍输出裸 `<!-- pN -->`/`<!-- tN -->` 供旧调用方使用。
- **读取快照（`ReadSnapshot`）与严格寻址**（第二期核心契约）：
  - `CompilerTools.readDocument` 调 `MarkdownView.renderForEdit(doc, maxChars, docId, generation)`，先把正文+页眉+页脚+修订行
    **全部渲染完**再统一按预算（默认 6000，`maxChars<=0` 取默认）截断：优先 `lastIndexOf('\n', limit)` 按行切，避开代理对；
    切点若落在已登记真注释区间 `(start, end)` 内部则退到该行行首。只发布注释区间 `end <= cut` 的完整标记进 `ReadSnapshot`；
    表尾标记未完整展示时该表不登记（表中截断不可定位）；段尾已展示而批注行被截掉时段仍有效。token 与目标引用在**生成注释时当场记录**，
    **禁止**用正则扫最终字符串反推（正文可能含伪造 `<!-- p1@… -->`）。`paragraphs` 记 `{index, paragraph.raw()}`，`tables` 记
    `{index, table.raw(), rowCount, 各行真实格数, 投影真实可写格的 cell.raw()}`（补白格与超出首行投影列数的多余格不可写；空表登记标记但保留原空表业务拒绝）。
  - `ReadSnapshot` 在发布后不可变，字段绑定 `docId/generation/documentIdentity(=doc.raw())/viewId`，存于会话共享的 `ReferenceContext`
    按 `docId` 隔离的独立 map 中——与 `ElementResolver`/`RunRef` 完全分开：`clearReadSnapshot` 只清读取快照，`invalidate(docId)`
    同时清 resolver 与快照。不存源 Markdown、不持游标、无静态全局表。`readDocument` 先完整构造好返回字符串再 `publishReadSnapshot`：
    响应构造失败沿用旧快照；成功响应（哪怕截到零锚点）替换旧快照且排除与旧 `viewId` 相同。
  - `CompilerTools.editDocument`（五参数签名与 `expected_generation` 保留；注册工具与 Java 直调同一严格路径）调
    `PatchEngine.applyFromRead(doc, ops, profile, dryRun, references.readSnapshot(docId), currentGeneration)`。
    严格模式 `ReadContext` 非 null **即使 `readSnapshot` 为 null 也绝不回退裸 `pN`**。位置解析顺序：
    ① 缺/空白 `anchor` → `invalid_argument`；② 正则 `[pt](0|[1-9][0-9]*)@[0-9a-f]{16}` 全串不匹配（裸 `p1`、前导零、大写 hex）→ `invalid_ref`；
    ③ `p`/`t` 前缀与期望类型不符 → `ref_type_mismatch`（**先于**快照存在性与成员判断）；④ 无快照、`documentIdentity != doc.raw()`、
    快照代次不符或 token 的 viewId 不等于当前快照 viewId → `stale_ref`；⑤ viewId 正确但 token 不在已发布 map（未展示/被截断/伪造编号）→ `invalid_ref`；
    ⑥ 用 `entry.index()` 到**批前** `Snapshot`（按 `bodyElements` 的 `Paragraph`/`Table` 顺序）取当前位置，`raw()` 与记录 `!=`（`==` 引用比，
    不按文本/`equals`/`identityHashCode`/paraId）→ `stale_ref`（即使原对象移动后仍存在于别处也拒绝）。计划保存批前活对象，执行期按原对象/`raw()` 求位置，
    故同批先插段后改/删原目标命中批前对象；`table.set_cell` 另核读时行列（读时越界 `invalid_argument`）、投影可写格非 null（补白/额外列 `invalid_argument`）
    与当前 `cell.raw() == expectedRaw`（读后删行/换格 `stale_ref`）。
  - 快照失效矩阵：再次成功 `read_document` 替换（其它句柄不变）；`dry_run=true` 成功、已知预检拒绝（`PatchException`）、读失败、
    `validate_document`、预览、保存、`create_document` 编译/发布前失败、写包前 `backup_failed` **保留**；正式 `edit_document` 成功（含仅无位置 op）与正式 `fill_template` 成功
    （含零写入纯缺键填充）**清除**位置快照（正常成功不清 generation 与无关 `RunRef`）；业务执行失败且已恢复（`batch_rolled_back`）经恢复换入 `replaceSessionDocument` **清除**快照、旧 resolver 并将代次 +1；
    会话隔离失效（`session_invalidated`）随 `invalidateSession` 清理整个句柄快照/引用/代次/写入计数；成功 `create_document`/`reopen`/`close_docx` 经既有 `references.invalidate(docId)` 钩子释放。
    `expected_generation` 传对不能跳过快照与身份校验；句柄不存在 `document_closed` 与显式代次错误 `generation_mismatch` 优先于锚点检查。
  - **错误码结构化**：`PatchException` 携带 `ToolResultCode code()`（默认旧构造器 `INVALID_ARGUMENT`，`CompilerTools` 用 `e.code()` 组包，
    **禁止解析中文消息判码**）：缺必填锚点/未知 op/读时坐标越界/普通业务预检（含 `author` 经 `trim()` 整理后 `isBlank()` 拒绝全角空格 U+3000）/无位置误带非空 `anchor`/回复结构或同批冲突 → `invalid_argument`；
    裸值/格式错/当前 viewId 未展示 → `invalid_ref`；段表类型错 → `ref_type_mismatch`；无快照/旧读/跨句柄/跨独立 toolkit 同名 `docId` 或身份/代次变 → `stale_ref`。
    预检失败 `CompilerTools` 返回 `ToolResult.fail(e.code(), msg + "（已拒绝，文档未被修改）")` 且保留快照（`beforeExecute` 未运行、备份 0 次）；`PatchEngine` 执行循环内的业务 `RuntimeException` 包装为 `PatchEngine.PatchExecutionException`（携带 0 起始 `opIndex` 与 cause，`PatchException` 只代表预检），由 `CompilerTools` 捕获后走备用恢复返回 `batch_rolled_back`（或换入失败 `session_invalidated`），不再向会话调用者返回「文档可能被部分修改」。
  - **无位置操作**：`insert` 的 `position=start/end`（省略 `position` 为 `end`；显式传 `position=""` 属未知位置报 `invalid_argument` 以防误追加）、
    `footer.set_page_number`、`header.set_text`、`comment.reply` 可不先读单独执行，省略 `anchor`（null 或 trim 后空白视为省略）；
    严格入口误带非空 `anchor` 报 `invalid_argument`（提示移除或用 `before/after`）。但正式写入成功后仍清除位置快照。
  - **底层 Java 位置入口保留**：`MarkdownView.render(Document,int)` 与 `PatchEngine.apply(Document,List<Object>,StyleProfile,boolean)`
    仍按 `pN/tN` 位置编号单次调用语义工作（`PatchEngine.apply` 对 `p1@hex` 也不剥后缀兜底），调用方自行保证新鲜；严禁把裸 `pN` 传给工具层
    `editDocument` 或把带 `@` 锚点交给旧入口。调用者迁移顺序：`read_document` 复制完整 token → `dry_run=true`（`planned` 含完整输入锚点）→
    **中间不重读**，同一不可变 `ops` 以 `dry_run=false` 执行（`changed` 用规范化完整 token，`insert start/end` 不带 anchor 不计位置回执）→ 重读后重新选锚点；
    `slimWriteResult` 后仍见 `op[i]`/锚点、「未被修改」与重读提示。工具失败后停止说明，下一轮规划再重读，禁止把旧序号拼新 viewId 或自动重放失败批。
- **edit_document 原子性与范围结构预检**（P2，2026-12-29 首期强化；第二期锚点按上条扩展）：`PatchEngine` 先 preflight
  全部 op（严格锚点身份与表格格身份/参数合法/find 非空且在文中（非重叠命中非空）/行列在界/表格块仅 end/前序删除的锚点
  不得复用/`comment.reply` 批注存在且是根批注且过 `validateReplyTarget` 父锚点结构预检），且对 `replace_text`/`tracked.delete`/`tracked.replace`/
  `tracked.set_style` 的**每个非重叠命中区间**调用 core `Paragraph.validateTextRange` 只读预检
  （超链接、图片、域、既有 ins/del 修订标记段落按段保守拒绝即使目标在链接旁；目标带 `rPrChange`、
  越界、拆代理对、跨批注锚点边界或非纯 `w:t` 切片节点也拒绝）。任一可预见失败转抛 `PatchException`
  （消息含 `op[i]`、锚点与中文原因；结构化 code 见上条）且**零写入**，`dry_run=true` 与正式调用共用同一预检。前序合法 op（如先 insert 段落后改超链接段）也
  不会执行。**会话层（`CompilerTools`）**对预检通过后的执行期意外异常以批前预开备用文档恢复（`batch_rolled_back`，承诺的是「本批已撤销恢复且前批成功修改仍在」而非原树未动）或会话隔离（`session_invalidated`）；**底层直接调用** `PatchEngine.apply` / 6 参 `applyFromRead`（`beforeExecute` 为 null）因无法替换会话树，仍保留原预检零写入但执行期异常可能在调用方原树留下部分写入的边界——
  `PatchEngineTest#atomicPreflightFailureLeavesDocumentUntouched` 及超链接零写入回归测试锁死预检层。
- **同锚点改文本独占与非重叠统一匹配**（P2 续，2026-12-29 更新）：`replace_text` 与 `tracked.*`
  （含 `tracked.set_style`）每批 ops 里对同一段落锚点至多一个改文本/格式独占 op（第二个认领者整体拒绝，
  提示拆两次 `edit_document`，且因第一次正式写入会使读取快照失效，**两次正式写入之间必须重新 `read_document` 并改用新完整锚点**；`tracked.insert` 也独占）。
  严格模式 `deleted` 已删检查与独占 `claimAnchor` 放在 `requireParagraph` 成功之后执行，避免两个无效裸锚点先撞独占而掩盖 `invalid_ref`；
  `deleted`/`textClaims`/`planned`/`changed` 统一用 trim 后规范化完整 token，不修改调用方传入的 `List`/`Map`。但**单个 op 的 `find` 多处命中不再要求模型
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
  **不占段落锚点**、可与正文 op 同批（严格入口省略 `anchor`，误带非空报 `invalid_argument`；正式成功仍清位置快照）。`text` 必填非空（trim 后空白即 preflight 拒绝，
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
- **comment.add 与批注观测**（v3，2026-10-30；第二期 `anchor` 用完整段落锚点）：`comment.add`（`anchor+text+author` 必传，`anchor` 为完整段落锚点）
  委托 core `Paragraph.addComment` 整段范围批注。批注**不改段落文本**，不参与同锚点
  改文本独占（`claimAnchor` 只管 tracked.\*/`replace_text`）——可与 `replace_text` 同批
  作用于同段。comment→paragraph 映射的唯一公共入口是 core `Paragraph.comments()`
  （活对象语义；POI CTP 子树扫描下沉 `CommentNodes.commentsAnchoredIn`）。已知读侧语义：
  `addComment` 把 `commentRangeStart` 插在段首，同段多条按 XML 出现序读取是**后写先出**
  （LIFO）——断言顺序时注意。新增「作者署名标记」类能力时写读必须同批落地：只有写侧
  op 没有读侧观测，复审会把已正确的文档误报「未达成」（§6.6 同族教训）。
- **read_document 的批注元数据行**（v3；v6 起带 id 与线程关系；第二期带完整段锚点）：严格视图 `renderForEdit`（工具 `read_document`）在被评段落行后输出整行
  `<!-- 批注 pN@viewId #id [作者]: 内容 -->`（旧 Java `MarkdownView.render` 保留 `pN` 裸位置格式）（每条一行），**标题段落同样输出**（早期标题分支提前 return，
  把挂在标题上的批注吞掉了——观测盲区已修）。`#id` 是 `comment.reply` 的寻址键（不占位置锚点）；回复批注在 `#id`
  之后、`[作者]` 之前插 `回复#父id`，父行在前、回复行紧随（正文中回复的子 start 紧跟父 start、子 end 与独立引用 run 依次紧跟父引用 run，同为该 `w:p` 直接子节点兄弟，不再嵌套——见 poi-bridge N23）。**`MarkdownView` 只为顶层正文段落输出批注行**，不输出表格单元格内段落的批注观测行（但已知 `comment_id` 的单元格根批注仍可回复）。round-trip 由
  「解析器跳过整行注释」保证（`CompilerPipelineTest` 既有 round-trip 用例保留 `<!-- pN` 断言并新增严格 `pN@viewId` 断言）。
- **comment.reply 批注回复 op**（v6；2026-12-29 第二期预检与冲突强化）：按**批注 id** 寻址（`comment_id` = 读侧批注行的 `#N`，
  兼容 `"3"` 与 `"#3"` 一个前导 `#` 归一化），`text`/`author` 必传；与 `footer.set_page_number`/`header.set_text` 同型——严格入口**省略
  `anchor`**（误带非空报 `invalid_argument`，`comment_id` 与 `anchor` 分开校验）、不占段落锚点、可与正文 op 同批**，也不改正文、不受同锚点改文本独占约束；正式回复成功同样清除本句柄位置读取快照。`comment_id` 数字只在当前文档内解释。
  preflight（零写入，`dry_run=true` 与正式共用；消息含 `op[i]`、`#id` 与原因、code `invalid_argument`）：
  ① `comment_id` 归一化后为空、`Comments.get(id)` 未命中、目标本身是回复（**编译器只支持回复根批注**，拒绝时给出根批注 id）；
  ② 调 core `doc.comments().validateReplyTarget(rawId)` 校验父锚点结构（缺失/重复/跨段/嵌套/引用 run 混文字或乱序等抛 `UnsupportedFeatureException`，
  以及纯只读定位包装的 `DocxOperationException` 一并转 `INVALID_ARGUMENT`；拒绝不补父 `paraId`、不建 part、不动正文）；
  ③ **同批冲突检查**（`planOp` 全规划后、`dryRun` 返回与执行前统一跑，**与操作顺序无关**，legacy `PatchEngine.apply` 与 strict 都生效）：
  同批 `delete` 目标段含父批注起点，或 `table.set_cell`（纯文本/富文本同规则）目标单元格**已有首段**含父批注起点（`cell.paragraphs()` 只读取，无首段不创建段落），
  两种顺序均整批 `INVALID_ARGUMENT` 拒绝，消息同时含两个 `op[i]`、`#id`、位置与拆批间重读指引。
  **允许同批**：同根多回复（`"3"` 与 `"#3"` 可同批回同一根）、异段/异格 `delete` 或 `set_cell`、同格**第二段**父批注的回复（首段不含父起点）、
  父锚点保留且符合第一期范围规则的 `replace_text` 普通范围替换（执行时再定位父锚点）。
  执行期调 core `Comments.reply`（`Comments.reply` 本身支持多级回复与单元格段落，编译器层只限制根批注；`read_document` 不观测单元格批注行但已知 `comment_id` 可回），
  `changed` 记 `comment#<id>`。未知运行期异常不包装成预检失败，在 `CompilerTools` 会话入口走执行期备用恢复（`batch_rolled_back`）或隔离（`session_invalidated`）分支；底层直接调用路径保留原执行期异常边界。
- **fill_template 的会话与回执**（第四期，2026-12-29）。`CompilerTools` 在句柄、`expected_generation` 与非空 `data` 检查通过后准备一次备用文档，直接调用 `TemplateFiller.fill`。预检失败保留快照且不备份。正常返回即清除该句柄的位置快照，含纯告警与零命中，代次不变。只有实际写入才使 `compilerWriteCount` 增加一次。执行期异常恢复为 `batch_rolled_back`（`phase="fill"`、无 `opIndex`、代次加一、清快照）或隔离为 `session_invalidated`。Java 直接调用引擎需自行管理异常恢复。
- **按段局部填值**。以段落原文的 UTF-16 下标一次匹配。普通缺键或 `null` 保留该字段。预检所有待写范围，通过后按起点倒序调用字符串 `replaceRange` 或 `deleteRange`，绝不把整段并到首 run。值按字面写入，不递归、不解析 Markdown。只有成功写入的值字段计数，控制标记不计数。结构不安全保留整段。仅在只读结构检查中将 `UnsupportedFeatureException` 降为告警，求值和写入异常必须向上传播。
- **先确认结构再处理控制标记**。`ParagraphTextSnapshots` 补查 XML，覆盖新插入和刚接受的修订，快照偏移不可直接写入。正文条件标记须配对、独占普通段落且两个边界均可安全删除。无法确认时保留该块并告警。正常配对时仍按原真假值删除标记或整块，缺键为假。普通表格段落还应检查当前段、格及行的结构修订，保护待删除格的原字段，保留独立安全格的填值能力。
- **表格以一条源行为重试单位**。一个开标记和可选的同键闭标记，按单元格内各段识别，不能跨段拼接。先查整行 XML（含待删除格）并比对所有段落，再查全部元素的字段。元素优先，未提供才回退外层，显式 `null` 不回退，标量用 `{{.}}`。`{{#items}}{{name}}` 若收到非列表或任一元素仍有缺项，不得先按外层数据填值或复制部分行。结构安全且数据齐备才用 `copyRepeatableRowTo` 按序复制、清除标记并最终移除源行。空列表明确删除安全行，即使三个业务计数全零，`writeApplied` 仍为真。
- **提示与防回归**。`warnings` 最多 50 条，键和位置使用处理时下标（从 0 开始）。`retryHint()` 取首条需要处理的提示并进入工具 `message`，确保 demo 精简后仍可指导重试。空列表删除本身不要求补交。`TemplateFillerTest` 核对原 XML、重开补交、`rejectCell(id)` 撤销单元格删除后的内容。`CompilerToolsTest` 核对后一行失败时恢复前批、清除本批副本，`SurfaceSwitchTest` 核对精简消息。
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
