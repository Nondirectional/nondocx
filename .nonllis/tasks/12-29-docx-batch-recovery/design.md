# 第三期技术设计 · 批次失败恢复与文档安全保存

[需求和切片](prd.md) · [实测与可重放脚本](research/baseline.md) · [第二期设计](../archive/2026-12/12-29-docx-structure-addressing/design.md)

实施前草案。基线为 `main@2a1d4e4`，Java 11，POI 5.2.5。保留现有四个 Maven 模块、工具签名和 Agent 无保存权限的约束。

## 1. 先区分三个完成时点

| 完成时点 | 事实依据 | 如果下一步失败 |
|---|---|---|
| 编译器批次成功 | 这次 `create_document`、`edit_document` 或 `fill_template` 的修改已经完整进入当前会话 | 下一批可恢复到这里，磁盘仍是原文件 |
| 本轮决定保存 | 收到首次 `AgentEvent.Complete`，确认当前会话可信、未被取消且本轮有成功写入 | 保存前失败时原件保留，demo 放弃本轮未保存内容并尝试从原件重开 |
| 目标文件已替换 | 同目录原子移动成功返回 | 更新 key、记录结果并通知客户端。之后的通知错误不得导致重复保存、重新回滚或声称未保存 |

**贯穿样例**　磁盘为“初稿”。甲批追加“甲”后活文档是“初稿、甲”。乙批先追加“乙”，再写批注时失败。若乙已开始执行，从内存备用文档恢复到“初稿、甲”，重新签发代次。此时磁盘仍为“初稿”。用户可以重读继续操作。若 Agent 正常完成，demo 将“初稿、甲”保存一次。若用户在保存决定前取消，demo 从磁盘恢复“初稿”。若 Agent 循环自身在完成前异常，按整轮放弃处理。

这三个时点各有自己的状态。`generation` 表示文档实例代次，`viewId` 表示一次成功读取，编译器成功写入次数决定应用是否需要保存，OnlyOffice key 表示磁盘版本。四者不能互相替代。

### 1.1 方案取舍

| 方案 | 正常批次 | 故障发生后 | 取舍 |
|---|---|---|---|
| 在新副本上执行，成功后换入 | 每批更换活文档，原计划捕获的段、表与格要重新绑定 | 丢弃副本即可 | 会改变第二期对正常写入后 `RunRef` 和代次的承诺 |
| 原地执行，批前仅保存 DOCX 字节 | 保留活对象，日常成本较低 | 此时才发现字节是否能打开 | 保留为性能对照，恢复时还可能无法构造新树 |
| **预先序列化并打开备用文档，原树执行** | 保留活对象，需同时容纳两份 POI 树 | 直接换入已打开的备用文档 | **本期推荐默认方案**。仅在恢复时更换实例，明确承担内存与时间成本 |
| 从磁盘重开或只复制正文 XML | 前者可用于整轮放弃，后者只覆盖主部件 | 会丢失未保存甲批，或遗留批注、页眉、样式及关系 | 不用于单批恢复 |

[初测](research/baseline.md)中，120 段与 3,000 段两组的序列化加重开中位耗时为 11.6 ms 与 33.0 ms，观测到的堆增量分别约 4 MiB 与 32 MiB。样本均为压缩率很高的文字文档。实施时补测图片、修订和完整端到端流程。若无法在目标环境中安全承担成本，在批次开始前拒绝或单独调整设计，禁止自动退回无保护执行。

## 2. toolkit 的批次保护

### 2.1 对外边界

- 覆盖 `DocxToolkit.compiler` 及直接调用 `CompilerTools` 相同方法的 Java 使用者。保留现有公开构造器和工具参数。`editDocument` 的五参数、`fillTemplate` 的三个参数均不增加事务开关。
- 继续要求同一会话串行访问。恢复保证针对通过会话重新取得的当前文档。已交给调用方的旧 `Document`、`Paragraph`、`Run`、`raw()` 和 resolver 无法撤回。恢复后丢弃旧对象，重新从 `session.getDocument(docId)`、`session.getElementResolver(docId)` 或 `read_document` 取得新对象和锚点。
- 底层位置入口和现有 `PatchEngine.applyFromRead` 重载没有替换会话的能力，保持原预检保证。直接修改 POI、旧 full 面的逐项执行、并发外部写入、进程崩溃和 `OutOfMemoryError` 等 JVM 致命错误不在恢复承诺内。
- 恢复基准是批前内存文档经 `save(OutputStream) → Docx.open(InputStream)` 的 DOCX 语义。比较 OOXML 顺序、结构和重开效果。带 `w:ins` 的段落在重开后可能有不同的 `text()`，沿用 `TrackedAuthoringTest.java:132–145` 与 `agent-single.md` 的现有说明。

### 2.2 一次预检，只在即将写入时备份

`PatchEngine.java:211–243` 已将所有操作规划、批注冲突检查和预演返回放在执行循环之前。建议给严格入口增加接受 `Runnable beforeExecute` 的内部协作用重载，旧签名委托空回调。`CompilerTools` 与 `compiler` 是不同 Java 包，跨包接缝需可访问，不加 `@ToolDef`。回调只有一个职责，在全部预检通过且首次写入前准备备用文档。原 `Snapshot` 和 `PlannedOp` 继续绑定原树。禁止先以 dry-run 调用、再从头规划一遍。

```text
句柄、代次、profile 和输入检查
  → 一次性 planOp + checkReplyConflicts
  → dry_run 在此返回
  → beforeExecute 准备备用文档
  → 顺序执行同一份 plannedOps
  → 全部成功后确认写入，清读取快照，释放备用文档
  → 质检及成功回执
```

- `author` 保留已有字符串整理行为，空白判断与 core 的 `isBlank()` 对齐。普通空格、制表符及 U+3000 在预检拒绝。R2 由此转为预检回归，R1 继续覆盖真正的执行期故障。
- `fill_template` 完成句柄、代次和非空 data 检查后，在调用 `TemplateFiller.fill` 之前准备一次备用文档。不要为预测写入而预跑填充或二次求值。保留缺键等 warning。填充成功即按第二期清除本句柄的读取快照，包括零命中。
- `create_document` 复用候选文档机制。先编译并准备候选对象，成功后只调用一次 `replaceSessionDocument`，记录一次成功写入。候选未发布时由创建方负责关闭。编译失败不得换代或破坏旧快照。发布后回执、质检和关闭旧文档的失败不得改报“编译失败”。
- `qualityPostCondition` 仍为非阻断提示。压缩业务异常捕获区间，执行成功和写入记录都完成后再构造回执。回执构造异常应退回仅含已确认状态的简短结果，避免客户端重试已完成的操作。

### 2.3 恢复对象的所有权与异常分支

建议新增包内 `BatchRecovery`，每次工具调用只创建一个，持有本次 `docId`、原文档、当前阶段及备用 `Document`。参考 `core/Docx.java:185–190` 的私有克隆实现，使用内存流做完整包往返，打开后尽快释放字节数组。禁止使用磁盘输入路径制作备份，或者将备用文档登记为新用户句柄。

| 阶段 | 动作和清理 | 对用户的结果 |
|---|---|---|
| 尚未进入序列化 | 参数错误、预检拒绝、预演均直接返回。可确定未触碰 POI 的准备失败也保留原会话 | 保留原代次、读取快照、之前成功的写入记录。预检继续返回第二期错误码 |
| 序列化或重开备用文档失败 | 不执行任何业务写入。POI 写包可能已提交、清理或替换内存部件。若无法确认包和后续保存安全，隔离该句柄 | 告知本批未执行、会话不可继续、此前未保存修改可能丢失。禁止假报恢复成功 |
| 备用就绪，业务执行抛出 `RuntimeException` | 使用 `replaceSessionDocument(docId, standby)`，将备用所有权交给会话。关闭被替换的污染文档，当前失败不新增写入记录 | `batch_rolled_back`，句柄保留、代次只加 1、旧读取和 resolver 失效。前批成功记录保留 |
| 业务执行成功 | 显式标记完成，记录写入效果，清读取快照。释放未发布的备用文档，正常编辑及填充不换代 | 正常成功回执，既有文档和未受影响的引用仍可用 |
| 恢复换入或关键会话更新失败 | 逐项移除该 ID 的 sessions、代次、引用与写入记录，按对象身份去重并尽力关闭本次原件及备用件 | `session_invalidated`，后续读、写、保存都不可使用旧 ID。给出重新打开文件的指引 |

实现时显式区分“开始写包前的错误”和“写包已经开始”。POI 5.2.5 的 `POIXMLDocument.write` 会进入部件提交，故预检和纯预演绝不能调用 `save`。备用就绪后即使异常类型恰好是 `PatchException`，仍按执行失败处理。可在执行循环附带从 0 开始的操作下标并保留 cause。`fill_template` 使用填充阶段名，无虚构的 op 下标。

现有 `ToolkitToolContext.java:242–255` 依次换 Map、增加代次、清引用和关闭旧树。恢复与创建均需防止换入一半后继续服务。只在关键状态更新失败时隔离。旧树或未使用备用树的清理异常不得推翻已经确认的结果，存在主异常时附为 suppressed。只关闭当前调用拥有的对象，绝不能在 `finally` 关闭已经交给会话的树。保持其他句柄不变。

### 2.4 回执与重新寻址

`ToolResultCode` 增加 `batch_rolled_back`、`session_invalidated` 和 `save_failed`。均不允许无条件重放。没有进入写入且会话仍可用的准备错误可用独立 `backup_failed`。普通参数和严格寻址错误沿用第二期代码。`read_document.data` 增加 `generation`，与读取快照一致。成功写工具和预演在原有 `data` 基础上补充 `writeApplied`。失败可用 `ToolResult.fail(...).mapData(...)` 返回明确的阶段、代次与失败项。

```json
{
  "success": false,
  "code": "batch_rolled_back",
  "message": "op[1] 执行失败，本批已撤销，之前成功的修改仍在会话中。请重新 read_document 后再编辑。",
  "data": {
    "docId": "doc-1",
    "generation": 2,
    "writeApplied": false,
    "phase": "execute",
    "opIndex": 1
  }
}
```

`writeApplied` 仅描述本次调用进入会话的写入，不代表已保存。失效句柄不报告可用的新代次，消息直接说明未保存内容风险。`AgentBridge.slimWriteResult` 只透传 `message`，重要恢复指引必须出现在该字段。按第二期校验顺序，旧 `expected_generation` 返回 `generation_mismatch`，省略该参数而提交旧位置标记返回 `stale_ref`。新 resolver 对 SESSION 旧引用执行代次校验，PERSISTENT 段落保持原有按 paraId 解析的规则。

## 3. 判定本轮是否需要保存

### 3.1 记录已成功写入的调用

建议由 `SessionTools` 持有按句柄隔离的计数，公开一个 Java 只读方法 `long compilerWriteCount(String docId)`，不加工具注解。由 `DocxToolkit.java:127–134` 创建共享的包内记录器，注入 `CompilerTools`。原公开构造器仍可直接调用，使用独立记录器或不登记外部计数，恢复与工具回执保证相同。计数不依赖 POI 实例，不保存 POI 对象。打开句柄从 0 开始，换代不重置，关闭或隔离后释放。只在有效句柄上读取，失效状态优先处理。

| 调用结果 | 成功写入次数增量 | 读取快照 |
|---|---:|---|
| 完整发布新文档 | 1 | 由换代统一清除 |
| 正式 edit 全批成功，包括无位置插入、写入与原值相同的样式 | 1 | 清除 |
| 填充确实执行了段落写回、删段、复制或删除表格行 | 1 | 清除 |
| 填充正常返回但只有缺键警告，未触发任何写入 | 0 | 仍按第二期约定清除 |
| 读取、预览、验证、预演、预检拒绝 | 0 | 照第二期处理，重新读取会替换旧快照 |
| 执行失败且已换代恢复 | 0 | 清除 |
| 会话不可用 | 不再读取计数 | 隔离该句柄 |

给 `TemplateFiller.Counters` 和 `FillResult` 增加 `writeApplied`。从实际写入分支记录，覆盖 `removeParagraph`、`removeRow`、`copyRowTo` 和 `rewriteParagraphText` 中对 run 的创建、赋值与清空。没有触发写操作的缺键或警告路径保持 false。保留原三项计数及宽容填充规则。`CompilerTools` 只在整次成功返回后使用该标志。正式 edit 以完成计划为写入单位，无需全包字节对比或基于文本的相等判断。

### 3.2 demo 只消费会话事实

`runStream` 在确认文档可用后记录当前句柄和起始计数。`isReadonly` 继续服务于取消拦截、只读复审和结果精简。在 `afterToolCall` 将三个 compiler 写工具从无条件 `dirty.set(true)` 分支剥离，其余写工具维持原有保守标记。`Complete` 的判定如下。

```text
会话有效且仍为轮首句柄
    本轮需要保存 = 其他写工具曾置 dirty
                或 当前 compilerWriteCount > 本轮起始计数
```

禁止使用 `generation`、`changed.size()`、模板业务计数、`ToolEnd` 的自然语言或精简后的确认串决定落盘。`ToolResultRenderer.java:97–115` 在序列化异常时可以省略 data。`BodyTools.java:647–671` 中的 full 工具可能已经写入部分成功项，不能用 `success=false` 一概取消保存。

另外从精简前的 compiler 原始回执记录本轮是否有写工具失败，用于界面提示。解析失败时记录“结果未确认”，不推断数据已写或已撤销。无论后续多少次失败或预演，都不能清除之前的成功记录。沿用工具失败后停止并说明的提示，不让模型自行保存、自动补做已撤销的批次或重放整轮。

## 4. Java 和会话的安全路径保存

### 4.1 接口与兼容

新增 `public void Document.saveAtomically(Path target)`，复用 core 的 `DocxIOException` 和中文上下文。原 `save(File)`、`save(Path)` 和 `save(OutputStream)` 行为保持不变。新方法服务于本地普通 DOCX 文件，父目录须存在。`SessionTools.saveDocx` 保留原参数、父目录创建和成功路径回执，默认调用新方法。`DocumentTools`、demo 与评测写出因而使用同一份安全保存逻辑。评测仍可为只读任务生成结果文件，不套用 demo 的 dirty 决策。

`Document.java:535–541` 直接打开目标输出流，序列化中途失败可能已截断原文件。`DocSession.replaceWith` 的原子移动只用于上传和重置，无法保护聊天保存。建议将新算法放入 core 内部文件辅助类，`Document` 仅提供公开门面。使用包内可替换的写入、校验、移动与清理接缝做故障测试，禁止增加可由 Agent 传入的故障参数。

### 4.2 单一替换点

1. 解析绝对目标路径，拒绝目录、最终路径是符号链接或非普通文件的目标。由会话入口保留原有建目录逻辑。新方法不代替调用方创建目录。记录原目标是否存在，显式处理只读文件与权限限制，避免用目录写权限绕开已有只读意图。
2. 使用 `Files.createTempFile` 在目标同一目录创建唯一暂存文件。不复用 `current.docx.part`。写出完整 DOCX 并关闭本方法拥有的输出流，随后用 `Docx.open(temp)` 打开并关闭以确认可读。该检查覆盖基本包结构，内容保真由回归样本验证。
3. 支持 POSIX 的文件系统覆盖已有文件时保留其权限位，权限复制失败则停止。明确告知用户原子替换会改变文件身份，其他硬链接仍指向旧文件。跨平台所有者、ACL、扩展属性及网络文件系统行为不作通用保证。
4. 最后调用 `Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)`。只以本地支持原子替换的提供者为成功路径。遇到不支持原子移动、禁止覆盖、文件占用等失败时，禁止先删除旧文件、直接写目标或改做非原子复制。替换前的失败保留原件，首次保存失败不出现目标文件。
5. 对未发布的暂存文件执行 `deleteIfExists`。有主异常时保留它及清理异常，无法清理时给出可诊断提示。不得删除目标路径。移动成功后不再执行能让该次保存改报失败的校验或清理。对底层提供者结果无法确认的异常，明确报告结果未知，禁止推断已回滚。

该方案保护单次文件替换与读取完整性，不承诺断电后刷盘持久性、多进程争用或磁盘与客户端通知同时完成。若使用环境不能满足原子替换，`save_docx` 返回 `save_failed` 并给出换用可支持目录的提示。保留原始异常 cause。Java 主动调用保存失败和 demo 放弃整轮是两层策略，常规目标路径失败不应由 toolkit 擅自从磁盘覆盖内存文档。

为区分未发布与结果未知，建议为后者新增 `DocxSaveUncertainException extends DocxIOException`。开始移动前的故障和明确的原子移动不支持走普通失败。移动调用抛出异常且无法确认目标状态时走该子类。向工具返回 `save_failed` 时分别带 `data.targetState=unchanged` 或 `unknown`。demo 通过异常类型构造明确的 `SaveOutcome`，禁止按异常消息猜测。测试须包含模拟移动已生效后抛异常的情形，验证不会用旧内容回写。

### 4.3 将保存事实与返回字符串分开

建议将 `SessionTools.saveDocx` 里的路径保存抽成 Java 普通方法 `public Path saveAtomically(String docId, Path target)`，返回已确认的绝对路径或抛出带上下文的异常。`save_docx` 负责句柄错误和原格式的工具回执。`DocumentTools.saveCurrentDocument` 使用同一 Java 方法直接构建 `SaveOutcome`，避免文件已经替换却因解析回执失败被当作未保存。普通 Java 方法不暴露给模型。保存成功不增加代次或 compiler 计数，不消耗可用读取快照。

## 5. demo 的轮末状态与界面

### 5.1 轮末只处理一次

将 `runStream`、`onAgentComplete` 与异常分支共用的处理抽成可独立测试的轮末逻辑，以 `turnId` 和本轮状态防止重复保存。`AgentEvent.Complete` 是正常保存入口。先固定结果再发送通知，`finally` 只释放本轮上下文及尽力发送 `done`。下表按实际状态判定，移除 `outcome.error.contains(...)` 之类的中文关键词判断。

| 本轮事实 | 文件及会话行为 | 正常连接上的结果 |
|---|---|---|
| 句柄失效，或要求恢复时重开也失败 | 禁止保存，清理失效 ID，下一轮必须重新打开有效文件才可运行 Agent | `error` 说明会话不可用及未保存风险，随后 `done`。不得声称已回滚 |
| 保存决定前收到取消，含首次写入前取消 | 后续写工具被拦截。已有写入则从轮首磁盘文件重开，否则无需重开 | `edit_outcome.cancelled`，无刷新 |
| 纯只读、预演、拒绝或失败批次已成功恢复，未留下本轮成功写入 | 不保存，不重开，不换 key | `edit_outcome.noop`，可附失败原因 |
| 有成功写入，包含前批成功、后批拒绝或已撤销 | 保存一次，原子替换完成后更新 key 一次 | `edit_outcome.saved` 后发一次 `doc_changed`，混合结果提示仅成功的修改已保存 |
| 明确保存失败，磁盘仍为旧文件且重开成功 | 放弃本轮所有未保存内容，旧 key 保留 | `edit_outcome.rolled_back`，无刷新 |
| 移动结果无法确认 | 将本轮标为结果未知，停用当前内存句柄，禁止自动重试或用旧内存覆盖目标。重新加载前核对实际文件和预览版本 | `error` 提醒核对磁盘文件，不发送成功或回滚结论 |
| Agent 在 Complete 前异常退出 | 未写入时直接报错，有待保存写入时尝试重开原件。不得在 finally 保存 | `error` 说明是否已恢复，随后 `done` |
| 文件已替换，后续 key 计算、日志、SSE 或 Agent 返回异常 | 维持保存成功结果，禁止二次落盘或重新回滚 | 尽力提示通知失败和刷新方式，续连查当前 key。不承诺断线客户端收到事件 |

一次完成最多一次保存、一个 `edit_outcome` 和一次 `doc_changed`。仅 `saved` 的 `changed=true`。异常导致最终状态无法确认时使用 `error` 帧，保留现有四个 `status`。正常保存与取消采用一次确定的分界，在进入保存前最后一次采样取消状态，此后迟到的取消不能撤销已开始的保存或将成功结果覆盖为取消。复审缺席或未通过不改变保存决策。

### 5.2 消除跨轮污染

- `SessionTools.reopen` 的 Java 公共契约维持“先加载新文件，失败仍保留原会话”。demo 要放弃整轮时必须额外处理重开失败。清除旧句柄并关闭残留对象，将 `docId` 置空。下轮通过 `openCurrentDocument` 取得全新句柄，禁止在已经删除代次的 ID 上直接重建。`current_document` 同时检查句柄和实际文档。打开失败时停止本轮并报告，禁止带着上轮未保存数据继续。
- `DemoServer` 让上传、重置的替换、清记忆、重新打开与更新 key 共用聊天的互斥区。取消路由保持独立。此项只防本进程的文档切换与聊天交错，保留现有上传校验范围。工具执行保持串行，复审只读且同步，避免在替换或关闭文档时仍有后台复审持有旧树。
- 替换成功后先记下已保存事实，并在 `emit` 之前更新 `DocSession.currentKey`。常规路径继续使用文件内容生成 key。若重读指纹失败，用本次版本号和唯一后缀发布可区分的新 key 并记录告警，避免沿用旧预览。后续日志、通知错误单独处理，原件已替换的事实不变。`/api/doc/file` 继续只读取最终文件。

### 5.3 界面与事件

继续兼容 `edit_outcome` 的 `turnId / status / changed / qualityReport / error`。可加可选字段 `writeIssue`，取值 `none / failed / unknown`，由精简前的结果记录驱动。老回放缺该值时以 `status` 和 `changed` 为准。示例为甲成功、乙已撤销、轮末保存成功。

```json
{"type":"edit_outcome","turnId":"turn-8","status":"saved","changed":true,"writeIssue":"failed","qualityReport":"","error":""}
```

`static/app.js` 仍可在 `tool_start` 显示正在尝试编辑，最终保存状态只用服务端结果。`noop` 显示“本轮未写入文档”，拒绝或已恢复的纯失败轮补充“编辑未生效”，不显示“保存失败”。`saved + failed` 显示“已保存成功的修改，另有操作失败”，`unknown` 标注有工具结果待核对。取消和回滚明确说明未保存。实时流与历史回放走同一渲染逻辑，避免将复审意见或模型自述当成落盘证据。

<a id="handoff"></a>

## 6. 实施交接和验证

### 6.1 单文件单写者

各 Java 包从模块的 `src/main/java/io/github/nondirectional/docx/` 起算，测试类从对应 `src/test/java` 起算。下表中的新增名称为建议。A0、E0、C1、D1 可并行，先对齐错误码、计数查询与安全保存方法签名。由实施主会话整合，不并行改同一个文件。

| 负责人 | 独占范围 | 先后关系 |
|---|---|---|
| 编译器恢复 | `toolkit/CompilerTools.java`、`toolkit/compiler/PatchEngine.java`、`toolkit/ToolkitToolContext.java`、新增 `BatchRecovery.java`、`toolkit/result/ToolResultCode.java`、`CompilerToolsTest`、`PatchEngineTest` 和相关结果码测试 | A0 → A1 → B1 → B2。与会话负责人约定写入记录接口，C1 后对接 C2。负责工具回执、注解、成功与隔离路径 |
| 模板与会话 | `toolkit/compiler/TemplateFiller.java`、`toolkit/DocxToolkit.java`、`toolkit/SessionTools.java`、新增包内写入记录器、`TemplateFillerTest`、`SessionToolsReopenTest` | C1 → C2。与上一行按文件分工。D1 后接入 D2 会话保存，覆盖 close、reopen 和跨句柄场景 |
| core 文件保存 | `core/api/Document.java`、新增 `core/api/exception/DocxSaveUncertainException.java` 与内部路径保存辅助类、`DocumentOpenSaveTest` 及必要的包内故障测试 | D1 → D2。测试辅助类与真实文件系统分别验证，交付 Java 方法契约 |
| demo | `demo/AgentBridge.java`、`DocumentTools.java`、`DocSession.java`、`DemoServer.java`、必要的轮末处理类、`src/main/resources/static/app.js` 及相应 demo 测试 | E0 → E1 → E2 → E3 → E4。E1 依赖 C2，E2 依赖 B2 和 D2。测试不请求真实模型 |
| 集成 | 拟新增 `nondocx-toolkit/src/test/java/io/github/nondirectional/docx/toolkit/CompilerRecoveryCostProbe.java`，维护教程、规范与交付记录 | F1 → F2 → F3。若性能或客户端暴露问题，回到负责该文件的实施者修复并复验 |

### 6.2 验收证据

| 验证组 | 实施要求 |
|---|---|
| R1–R4 | 从 [复现脚本](research/baseline.md) 提取独立测试。R1 让测试专用 `XWPFDocument` 在创建第 4 个段落之后抛异常，证明既清除前一 op、又清除当前 op 的局部副作用。使用会话返回的当前文档断言，勿继续查旧变量。R2 与 R1 分开，防止只修作者校验就误判恢复已完成 |
| 复杂内容 | 在甲批写入带格式替换、修订、页眉页脚和根批注回复。乙批先产生新部件或关系，再在后续 op 抛错。对批前独立基准副本、恢复后重开结果比较正文顺序、`w:rPr`、修订类型和作者、接受/拒绝投影、关系目标、批注正文和线程扩展 ID。禁止只查 `text()` 或以 ZIP 字节相等判断重开保真 |
| 会话与清理 | 预演及预检拒绝验证备份次数为 0。正式调用备份至多一次。覆盖两句柄、恢复后再写、连续成功与失败、备用打开失败、代次更新失败、清理异常、回执渲染失败。确认恢复后只换代一次、原对象关闭且备用未被误关。对 `CompilerToolsTest.java:1139–1193,1242–1309,1597–1665` 的成功路径与前批未保存内容重点复核 |
| 安全保存 | 用 JUnit `@TempDir` 和可控 IO 接缝制造写入部分字节后异常、关闭异常、损坏包、原子移动不支持及清理失败。失败时逐字节比较旧文件，并验证新建目标未出现、临时文件清理或清理错误可诊断。成功时用 `Docx.open` 重开。检查同路径覆盖、相对路径、父目录、符号链接和受支持的权限位 |
| 轮末与界面 | 用真实 toolkit、临时 DOCX、可计数保存器与内存帧接收器驱动轮末逻辑，覆盖第 5 节全部行和重复 Complete。用门闩验证上传/重置互斥及取消无需等锁。对比保存次数、实际字节、重开内容、key、事件顺序和下一轮状态。至少用伪造 SSE 数据回放 noop、混合成功、取消、保存失败，核对实时与回放文案 |
| 兼容性 | 检查 `CapabilityContractTest`、`SurfaceSwitchTest`、`EvalRunnerTest` 的工具数量、参数和只读复审限制。compiler 为 7 个普通工具加 1 个复审，full 为 57 加 1。保留第二期严格锚点及第一期文本保真回归。按实际运行记录 JDK、客户端和外部评测，避免复用旧成绩作为本期结果 |

### 6.3 成本与默认策略复核

先用 [基线第 4 节](research/baseline.md) 重放两组样本。F1 建立仅显式运行的 JUnit 测量类 `CompilerRecoveryCostProbe`，类名避开日常测试扫描，使用项目已有依赖。下列为新增测量类后的命令。

```sh
mvn -B -ntp -pl nondocx-toolkit -am -Dtest=CompilerRecoveryCostProbe -Dsurefire.failIfNoSpecifiedTests=false test
```

- 固定同一 JVM 参数、同一种样本和同一批 ops，各策略用独立进程，预热后至少取 9 次。每轮从同一份种子重建，避免越测越多段。记录样本压缩字节、段/表/图片/批注/修订数、JDK、堆上限、成功和第二条故障的总耗时中位数及最大值、峰值堆和进程峰值内存。标注采样方法和时间范围，区分准备、执行、恢复及保存耗时。
- 三组对照分别为无备份原地写入、只保存字节且失败再打开、预开备用文档。对照实现仅用于测量，不构成无保护生产开关。样本包括基线两档、含多张图片的 DOCX、带修订与批注线程的 DOCX。对每组都确认实际输出，不能省略失败场景的正确性。对无法恢复的对照组记录残留。
- 额外覆盖连续多轮编辑后的堆回落、临时文件与可关闭对象释放。无预演备份、无方案降级、未出现资源泄漏、正常和故障均满足恢复断言后，依据实际成本确认默认方案。若目标场景不可承受，报告测量结果与备选代价，涉及改变恢复承诺时另行确认。

### 6.4 文档、集成与回退

更新 `docs/03-api-reference.md`、`docs/07-toolkit.md`、`docs/08-exceptions-and-raw.md`、`docs/11-agent-authoring-architecture.md` 和 `.nonllis/spec/backend/agent-single.md`、`.nonllis/spec/backend/poi-bridge.md` 的当前契约。同步更新实际涉及的错误处理规范、工具例子和引导语。保留历史评测记录。明确 `docs/07-toolkit.md:222,331–333` 的旧部分写入描述仅适用于没有会话保护的底层路径，并区分 `save` 和 `saveAtomically`。

B、C、E 须作为相容的一组交付。若只改变 dirty 判定，原有执行期残留仍可能随甲批被保存。D 的 Java 入口可单独验证，切换会话默认保存策略后禁止回退到截断式覆盖。实施前核实用户工作区的迁移差异，尤其是 `AgentBridge.java`、`docs/`、`.nonllis/spec/`。只交付任务范围内的改动，保留现有改动。

按完整任务名 `12-29-docx-batch-recovery` 接续。先明确批准 PRD 和设计，再由实施主会话启动。完成后附各切片的实际命令与证据、测试数变化、兼容性说明和未验证项。按 large 流程对最终候选做独立评审，修复后复验复审。
