# 第三期改前失败复现与改后转绿记录

[PRD](../prd.md) · [设计](../design.md) · [基线](baseline.md) · 基线提交 `main@2a1d4e4`（基线全量 `mvn -B -ntp verify`：core 432 + toolkit 373 + examples 20 + demo 49 = **874** 项全绿、0 跳过，Spotless 通过）。

## 1. A0 编译器批次与空白 author（真实缺陷，改前 3 失败 → 改后全绿）

改前在基线生产代码未改动的情况下新增回归测试并执行 `CompilerToolsTest`（新增 3 个方法、其余既有 32 项）：

- 命令：`mvn -B -ntp -pl nondocx-toolkit -am -Dtest=CompilerToolsTest -Dsurefire.failIfNoSpecifiedTests=false test`
- 改前 Surefire XML：`tests=35, failures=3, errors=0, skipped=0`（原始 XML 留档于本会话 `/tmp/a0-before-surefire/TEST-io.github.nondirectional.docx.toolkit.CompilerToolsTest.xml`）。
- 三项失败及断言原文：
  1. `r1EditExecutionFailureRollsBackBatchAndKeepsPriorSuccessfulEdit`：`expected: BATCH_ROLLED_BACK but was: INVALID_ARGUMENT`（甲批成功未落盘，乙批第 2 个 op 在运行期因无 paraId 锚点被拒后，整批直接报 `INVALID_ARGUMENT` 且未回滚已执行的局部 op）。随后 A1 先补 `PatchEngine` 接缝并移除该测试中的临时错误定位，改后稳定注入故障并最终转绿。
  2. `r2BlankAuthorRejectedInDryRunAndExecuteKeepingSnapshot`：`[dryRun=true author=<U+3000>] Expecting value to be false but was true`（U+3000 全角空格在 `author(...)` 的 `trim()` 下不被裁剪，预演/正式路径接受空白作者）。
  3. `r3FillTemplateFailureRollsBackPartialWrites`：`expected: BATCH_ROLLED_BACK but was: INVALID_ARGUMENT`（`fill_template` 替换第一个占位后空段处理抛错，直接返回 `INVALID_ARGUMENT` 且文档已被部分写入）。

改后证据：`A0` PRD 原样切片命令复核 `CompilerToolsTest` 35/35、`TemplateFillerTest` 14/14 通过（另新增 R1/R2/R3 等 `CompilerToolsTest` 用例共 35 项，基线为 32 项）。

## 2. E0 demo 纯预演/预检拒绝误保存（真实缺陷，改前 2 失败 → 改后全绿）

改前旧 `AgentBridge` 按只读工具名白名单判定 `dirty`：`edit_document(dry_run=true)` 与预检拒绝 `edit_document(dry_run=false)` 均使 `dirty=true`，流结束按 dirty 自动保存、刷预览 key 并发 `doc_changed`、发 `status=saved`。

- 命令：`mvn -B -ntp -pl nondocx-demo -am -Dtest=DirtyDetectionTest,OutcomeFrameTest -Dsurefire.failIfNoSpecifiedTests=false test`
- 改前结果：`Tests run: 19, Failures: 2, Errors: 0, Skipped: 0`：
  1. `DirtyDetectionTest.dryRunTurnShouldNotSaveOrRefreshPreview`：`expected: <noop> but was: <saved>`（同时保存调用 1 次、key bump 1 次、`doc_changed` 1 次）。
  2. `OutcomeFrameTest.preflightRejectedTurnShouldNotSaveOrRefreshPreview`：`expected: <noop> but was: <saved>`（同上）。
- 改后证据：E0 PRD 原样切片命令 `DirtyDetectionTest` 13/13、`OutcomeFrameTest` 6/6 通过；E1 接通实际写入状态后两测试仍通过。

## 3. C1 `fill_template` `writeApplied` 真实写入标记（2 项真实缺陷改前失败，另 1 项为测试期望笔误已修正）

改前给 `TemplateFiller.FillResult` 增加 `writeApplied()`（起初由测试先行驱动实现），首轮运行 `TemplateFillerTest`（14 项）得到 3 个失败，经核对测试期望后分类如下（如实区分，不混报）：

1. 真实缺陷 `emptyListDropsTemplateRowAndNonListKeepsItWithWarning`：空列表展开移除模板行时 `rows` 业务计数为 0，旧派生 `writeApplied = filled>0 || rows>0 || dropped>0` 返回 `false`（断言 `Expecting value to be true but was false`）。
2. 真实缺陷 `emptyListRowRemovalSetsWriteAppliedWithZeroBusinessCountsAndSurvivesReopen`：同上，`expecting value to be true but was false`。
3. 测试期望笔误（非产品缺陷）`scalarEmptyStringAndParagraphWithoutRunsHandleWriteFlagAccurately`：测试期望超链接 `{{link}}` 被替换后文本为 `"替换超链接文本"`，实际业务预期应为 `"{{link}}替换超链接文本"`（`{...}` 花括号模板语法中的 `{{link}}` 未被列入替换键，测试写错了期望字符串）；修正测试期望后通过。

改后证据：`TemplateFillerTest` 14/14 通过，写入分支由 `TemplateFiller` 内部真实写入位置（`writeApplied` 计数器）置位，空列表删行/无 run 段清空等 `counts=0` 的实际写入也能准确置位；缺键告警但不写入为 `false`。

## 4. D1 安全路径原子保存与 D2 会话封装

`Document.saveAtomically(Path)`、`AtomicPathSave` 接缝与 `SessionTools.saveAtomically`/`save_docx` 新封装与测试同步落地，新增 `AtomicPathSaveTest`（17 项）、`AtomicSaveTest`（9 项）、`SessionToolsAtomicSaveTest`（7 项）并在全量 `clean verify` 中通过（另在核心原子替换测试中验证普通覆盖保留、只读/符号链接/目录目标拒绝、不支持 `ATOMIC_MOVE` 明确失败不改覆盖、move 结果未知抛 `DocxSaveUncertainException` 且不删除目标、写入中失败原目标字节不变）。规划阶段已在 `research/baseline.md` 记录现有 `save(...)` 覆盖写直接写目标路径、异常类型未区分的基线行为。

## 5. 评审 P3 修复：轮首句柄重开窗口取消被二次清零（行为性改前失败 → 改后通过）

首轮独立评审 `del_8g139l_swfh` 的非阻断观察项 P3-1：`AgentBridge.runStream` 在进入 `ensureCurrentDocumentOpen()` 前执行了一次 `cancelRequested.set(false)`，随后 `beginTurn(turnId)` 又执行第二次清零。当句柄失效需要重新打开文件时，重开 IO 窗口内用户点击 `/api/cancel` 设置的取消标志会被随后的 `beginTurn` 二次清零吞掉。

先仅加入包内测试门闩接缝 `beforeEnsureOpenHook`（不修改清零逻辑）并新增测试 `DocumentSwitchConcurrencyTest.cancelArrivingDuringTurnStartHandleReopenIsNotSwallowedBySecondReset`（`CountDownLatch` 精确把 `bridge.cancel()` 投递到首次清零后、句柄重开与 `beginTurn` 前，不用裸 `Thread.sleep`）：

- 改前运行 `mvn -B -ntp -pl nondocx-demo -am -Dtest=DocumentSwitchConcurrencyTest -Dsurefire.failIfNoSpecifiedTests=false test`：`Tests run: 5, Failures: 1, Errors: 0`，失败断言原文：`句柄重开窗口内收到的取消不得被 beginTurn 二次清零吞掉（取消后写工具必须仍被拦截） ==> expected: <true> but was: <false>`。改前 Surefire XML 归档于 `/tmp/p3-cancel-before-xml/`，完整日志 `/tmp/p3-cancel-window-red.log`。
- 修复：`runStream` 保留轮首句柄准备前的**唯一一次**清零，改为调用 `beginTurn(turnId, false)` 不再二次清零；新增包内重载 `beginTurn(String, boolean)`，原 `beginTurn(String)` 委托 `beginTurn(turnId, true)` 保持测试直调用例的原有重置语义。
- 改后同测试类 5/5 通过，且 JDK 21 与 JDK 11 两轮全量 `clean verify` 通过（demo 由 84 增至 85，全量由 976 增至 977）。
