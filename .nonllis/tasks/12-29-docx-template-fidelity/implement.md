# 第四期实施与验收

[需求](prd.md) · [技术设计](design.md) · [改前输出与重放脚本](research/baseline.md)

基于 `main@89c19a7`，保留 Java 11 目标和 POI 5.2.5 依赖。未改变工具签名、批次恢复路径或保存策略。

## 行为与回归证据

| 验收 | 实际操作及结果 |
|---|---|
| A1、A2 | T1 重开后有三个 run，粗体“总额”、普通“100”、斜体“元”。`TemplateFillerTest` 对正文和单元格查字体槽、颜色、外部 `RunRef`、重复字段全部切分位置、空串及字面值。`ParagraphTest` 验证完整删除可写回零个 run，保留空段、段属性、零宽引用、未命中包装器和两份 POI 缓存。 |
| B1 | T2 独占三格的控制标记展开后变为 `[][甲][]`，保存重开成立。测试另覆盖两项列表、连续模板行、同段开闭标记、标量、固定行和样式。`TableTest` 核对树内写回、只去除副本 `w14:paraId` 及 28 类风险 XML。 |
| B2 | T3 非列表加外层同名字段、T5 第二项缺数量均返回零写入，保留 `{{#items}}{{name}}` 和 `{{qty}}`。重开补齐后各填 4 处，恰得“甲 1”和“乙 2”。再提交不增加副本或写入计数。空列表删除安全行，业务计数可全零。 |
| C | T4 超链接保持 `{{link}}`，无追加、零写入。测试检查链接关系、图片数据、域指令、批注、修订及同格独立安全目标。只读结构检查的 `UnsupportedFeatureException` 转提示，求值抛同类异常仍向上传播。 |
| D | `CompilerToolsTest` 验证纯警告清快照且写入计数不增加。第二条源行求值时断言第一条已复制两行，再注入失败，当前会话换代为 2、两条源行恢复、上批“报价”和一次写入计数保留。`SurfaceSwitchTest` 验证空列表提示之后的首条补交建议经 demo 精简仍可见。 |

## 计划切片与验证

执行 [Plan](prd.md#plan) 的各项 Maven 命令，定向运行可附加 `-B -ntp`。按 Surefire 测试类及总数核对，各行测试有交集，不累加。

| 切片 | 验证及结果 |
|---|---|
| 1 | 隔离保存的改前源码，`TemplateFillerTest` 初测 20 项失败 7 项。首轮完整矩阵 37 项移回旧实现失败 24 项，均 0 错误、0 跳过，覆盖 T1–T5。 |
| 2 | `ParagraphTest,TrackedAuthoringTest` 25 + 27 项通过。 |
| 3 | `TableTest,RowTablePaginationTest` 52 + 9 项通过。 |
| 4 | `TemplateFillerTest` 66 项全绿，含评审后新增的 28 项反例和 1 项对照。 |
| 5 | `TemplateFillerTest,CompilerToolsTest` 103 项通过。 |
| 6 | `CompilerToolsTest,BatchRecoveryTest,CompilerWriteCountIntegrationTest,DirtyDetectionTest` 61 项通过。 |
| 7 | `CapabilityContractTest,EvalRunnerTest,EvalTasksTest,SurfaceSwitchTest` 27 项通过。另使用 `EvalTasks.byId` 构造两份评测模板，按提示数据调用引擎、保存重开并逐个执行 `NamedCheck`。`fill-template` 4 项、`fill-template-conditional-false` 3 项通过。 |
| 8 | `git diff --check`、`git diff --cached --check` 通过。Maven 3.9.16，Temurin 21.0.12.1 主检出与 Temurin 11.0.32.1 暂存树独立副本各执行 `mvn -B -ntp verify`。Spotless 通过，每次 core 499、toolkit 465、examples 20、demo 86，共 1,070 项，失败、错误、跳过均为 0。 |

首次并行构建时 core 删除接口未齐，待接口与实现就位后复跑。首次集成测试把 `addSimpleField` 的五个 run 误当作 `fldSimple`，已修正夹具断言，核对实际指令、缓存值和原文。打包过程中曾并行启动 JShell，读到不完整的旧构件。已等两份构建完成，再运行同一脚本，逐行检查输出。上述结果均取修正、打包后的复验。

LibreOffice 24.2.7.2 headless 分别导出两份结果为 PDF。`pdftotext -layout` 核对第一份两行“调研 3、开发 5”和交付日期，第二份保留项目名、保密段与表头，草稿和空审批行消失。未实测 Word、WPS、OnlyOffice 或真实大模型调用，未做像素级版式比对。

## 分工与边界

两名只读调研线程见基线。`acp_worker` 的 `/root/range_delete` 负责范围删除，`/root/safe_row` 负责受保护行复制，`/root/proof_tests` 负责模板回归。主会话实现引擎、工具回执、集成测试、文档并负责验证和提交。按角色偏好沿用宿主默认，实际模型及推理等级未确认。交付只含本期变更。两份使用指南中原有三行迁移差异保留在工作区。

当前行的已解析字段在复制之前暂存在内存中。复杂结构和未知扩展保守保留，不解析跨段字段。重试面向仍有标记的源行，不会重新计算已展开列表。直接调用 `TemplateFiller.fill` 时由调用者管理异常恢复。

## 独立评审与修复

`/root/review_code` 评审首版 `16117fcfa2926d6102f813b75d48777af8ba0845`，结论为 `DONE FAIL`。新插入的修订文字未进入 POI 当前文档的读取缓存。原测试能证明检测到模板行后会检查整行，却没有覆盖检测标记本身的遗漏。

主会话用下列代码复现。旧版将第二格改为“外层”，提示为空，重开后才看到第一格的标记。

```java
try (Document doc = Docx.create()) {
  Row row = doc.addTable().addRow().cell("").cell("{{name}}");
  row.cell(0).paragraph(0).addInsertion("审", "{{#items}}");
  TemplateFiller.fill(doc, Map.of("name", "外层"));
}
```

补测新增 4 个修订标记变体，修复前 42 项中 4 项失败。`/root/safe_row` 为 core 增加只读 XML 段落快照并测试，`/root/proof_tests` 补回归矩阵。主会话在引擎识别行之前用该快照查标记，只以正常段落视图的偏移写入。修复后同样输入为零写入，警告指向表格 0、行 0、items 和修订结构。重开后两格仍为 `{{#items}}` 和 `{{name}}`。无标记的普通修订行仍可填独立的普通段落。

`/root/review_fix` 评审 `ce201556443f0927b58bc3ff1fab0fa2bdab8c37`，结论为 `DONE FAIL`。行标记已安全，普通段落与普通格内本轮插入修订中的值字段仍可能原样保留却没有提示。主会话在正文插入 `{{name}}`，在表格内插入 `{{qty}}`，确认保存前零写入且提示为空，重开可见原字段。将新用例放回该候选，43 项中 1 项失败。`/root/safe_row` 将只读检查提取为内部 `ParagraphTextSnapshots.read(Paragraph)` 和 `read(Row)`，主会话补齐段落及普通格对比和警告。新用例同时验证重开时修订仍在，旁边的独立安全格正常写入。

`/root/review_fields` 评审 `5638a274c760d9a892383ffeaaa014d4f8d787f7`，结论为 `DONE FAIL`。接受修订可能只更新 XML，未刷新读取缓存。主会话在模板行第二格插入 `{{qty}}` 并执行 `acceptAll()`，确认第一格的区段仍可见，第二格在内存显示为空。只检查有计划的段落会导致误展开。补测空列表、缺数量两个分支，改前 45 项中 2 项失败。修复后比对模板行全部段落，包括空段。读到的段落与 XML 不一致时不删行、不复制，提示保存重开后重试。测试核对重开补齐后的“甲 1”。

`/root/review_rows` 评审 `325b1356b857e18834bde1385f4f6671ec4fe985`，结论为 `DONE FAIL`。原条件块只根据活视图判定独占一段，早于普通字段校验。主会话在开标记、闭标记分别追加含普通字段的插入修订，在接受前后各执行一次假值条件，复现 4 次误删。另补链接标记和同名相邻条件块，共 6 项由失败转绿。现先验证两个边界能安全定位，任一视图发现闭标记即停止查找。普通条件块的真假值、计数与删除顺序保持不变。

`/root/review_guards` 评审 `002172b9cea0ffa2dd846691386d2c06dd94f543`，结论为 `DONE FAIL`。完全隐藏的开标记没有参与配对，可能使块内字段被误填。文字范围可编辑也不足以证明能删除段落属性或批注。主会话复现未接受和已接受的隐藏开标记误填，新增的 8 项测试改前均失败。现按 XML 中完整键识别开标记，再用两种视图核对边界。`PlainTextStructures` 复用整棵子树的检查，保护段落修订、分节属性和批注。覆盖活视图键短于 XML 中的键、相邻同名块、两种真假值以及重开后批注仍在。正常条件块仍按原约定处理内部段落。

`/root/review_templates` 评审 `0608641d304c482f703419c4b52a98004dc5fcc2`，结论为 `DONE FAIL`。普通段落范围检查没有覆盖行和单元格的存亡修订，POI 仍会枚举待删除的单元格。主会话用 `markDeleted` 和行删除标记复现误填。新增 6 项测试原先均失败，现检查普通字段所在段落、单元格与行的属性，跳过受修订影响的目标，保留同一行独立安全格的填充。最初的对照只验证了带修订的单元格仍然可读，后续补验实际撤销删除。

`/root/review_context` 评审 `b69aada3e1f4df0730ab53cbf69a2e99e72b3d97`，结论为 `DONE FAIL`。在首格插入区段标记、接受插入、再标记该格为删除时，原整行检查未读待删除格，误把第二格写为外层值。改前 66 项失败 1 项。现行快照保留待删除行和格中的普通文字，用于检测区段，仍跳过文本删除和移出内容。原对照使用的 `rejectAll()` 只处理文本与移动，改为 `rejectCell(id)` 并核对当前及重开后修订数均为零。普通行重开得到“{{name}}、2”，模板行两个标记均保留，补交后正确展开。

`/root/review_combined` 对 `d75e5bd6d49992ba712dc32f4d7510a31e206b74` 的 16 份代码、测试与使用文档给出 `DONE PASS`。核对两套 JDK、切片与样本后更新 `agent-single.md` 和 `poi-bridge.md`。完整候选树与最终独立评审结论记录在工作提交和归档记录。此前任务的链接按归档目录解析。

本期只验证进入正文与单元格段落视图的值字段，以及重复行的结构保护。整段或整格包在内容控件中、未进入段落视图的普通值字段，未验证逐字段提示。条件块只在配对标记通过检查后执行既有控制流，假值仍会移除块内段落。
