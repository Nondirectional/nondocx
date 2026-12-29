# 第四期 · 模板填充保真与表格重试

Tier: large

[技术设计](design.md) · [复现和原始输出](research/baseline.md) · [第一期路线第 4 项](../12-29-docx-edit-fidelity/research/roadmap.md) · [第三期交付](../12-29-docx-batch-recovery/implement.md)

## Goal

让 Java 调用者和 Agent 在同一份合同或报价单中只替换目标占位符，保留其他内容和格式，并能在列表数据补齐后直接重试原模板行。

## Requirements

- **A · 局部填值。** 正文和普通单元格按段识别占位符，支持被 Word 拆到多个 run 的字段、重复字段和空字符串。非空替换继承占位符起点的字符属性，前后文字和无关引用保留。新增普通范围删除能力处理空值和标记。见 `toolkit/compiler/TemplateFiller.java:275–349`、`core/api/text/Paragraph.java:680–737`。
- **B · 保留可重试的模板行。** 列表缺失、类型错误或任一元素必需的占位符经作用域回退仍缺值时，整条模板行保持原样并告警。其他独立段落和行继续填充。完整列表按顺序展开，清除副本的区段标记，保留底纹、边框、行属性和单元格内混合格式。见 `toolkit/compiler/TemplateFiller.java:204–287`、`core/api/table/Table.java:110–152`。
- **C · 避免误改。** 对超链接、域、图片、已有修订等无法安全改写的目标，保留整段并告警。重复行无法安全复制、标记歧义或有待写入的片段无法安全定位时，保留整行。不能将原占位符和新值同时写入。见 `core/internal/poi/ParagraphTextRanges.java:181–311`、`TemplateFillerTest.java:28–45,294–319`。
- **D · 继承前三期契约。** 维持工具签名、批次备份与恢复、读取快照失效规则和真实写入计数。精简后的工具消息仍能告诉 Agent 哪个键缺失、哪里得到保留、该如何补交数据。见 `toolkit/CompilerTools.java:562–570,590–657`、`demo/AgentBridge.java:580–608`、`CompilerToolsTest.java:1857–1900`。

路径基于 `main@89c19a7`，Java 包名从各模块 `src/main/java/io/github/nondirectional/docx/` 起算，测试位于对应 `src/test/java`。

**兼容性变化**　原来整段文字会合并到第一个 run，超链接里的占位符可能在链接外追加填充值，部分缺字段的列表会先展开。本期改为局部替换、跳过不支持的段落、缺字段保留整条模板行。正文普通缺键仍可部分填充。正文条件块缺键仍按假值移除。空列表仍表示明确删除可安全处理的模板行。

**范围外**　不增加嵌套区段、跨段占位符、表达式、图片填充、页眉页脚填充、富文本数据或跨次撤销。保留现有条件块控制流、保存策略及工具数量。第五期拆模块须另评估，不随本期自动开始。

## Acceptance Criteria

- [x] **A1** 在正文和表格中测试粗体“总额”＋普通“{{am｜ount}}”＋斜体“元”。填入 100 后重开得到“总额100元”，粗体和斜体互不污染，金额字体槽、颜色和空格正确。独立未命中 run 与其 `RunRef` 保持可用。
- [x] **A2** 同段相邻、重复、跨 run、空值、金额为 0、布尔 false、首尾空白、代理对、含美元符号或反斜线的值均按字面处理。新值中的占位符不在本次递归展开。纯删除保留段落及单元格，范围外 XML 不变。
- [x] **B1** `{{#items}}`、`{{name}}`、`{{/items}}` 分别独占三格或混排时，展开两行后无控制标记残留，前后固定行及副本样式正确。无闭标记的旧模板、标量 `{{.}}`、多个相邻模板行均正常。
- [x] **B2** 对缺列表、非列表加同名外层字段、第二项缺数量分别运行。首次保留原行、无副本、无该行填值计数，警告有键和位置。保存重开后补交完整列表恰得“甲 1、乙 2”，再次提交相同列表不重复展开。空列表删行时业务计数可全为零，`writeApplied=true`。
- [x] **C** 不支持的段落和不安全的模板行保留原文、关系及标记，未误报填值。安全的独立目标仍可写入。只有告警时不触发 demo 保存。只读校验与实际写入异常分开，异常不能伪装成警告。
- [x] **D** 成功填充仍清除旧读取快照，实际写入才增加一次计数。注入中途故障后工具返回 `batch_rolled_back`，保留上批修改、清除本批副本、代次加一。工具精简消息可指导重试。更新 API、工具说明、规范及测试，通过 `mvn -B -ntp verify` 并完成独立评审。

## Plan

在仓库根执行。先用当前行为证明失败断言确实命中，后续复跑至通过。须核对 Surefire 目标测试已执行。第三期归档基线 977 项，记录本期实际增量和未验证环境。

| 切片 | 预算 | 任务与检查 |
|---|---:|---|
| 1 | 30 分钟 | 将 T1–T5 转成独立回归用例，记录预期失败。`mvn -pl nondocx-toolkit -am -Dtest=TemplateFillerTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| 2 | 40 分钟 | 实现普通范围删除，核对 XML、空段、样式、缓存和引用。`mvn -pl nondocx-core -Dtest=ParagraphTest,TrackedAuthoringTest test` |
| 3 | 40 分钟 | 保护普通模板行的复制和删除，核对行属性与重开。`mvn -pl nondocx-core -Dtest=TableTest,RowTablePaginationTest test` |
| 4 | 40 分钟 | 段落匹配、局部写回和不支持结构告警，迁移旧断言。`mvn -pl nondocx-toolkit -am -Dtest=TemplateFillerTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| 5 | 45 分钟 | 行级数据检查、独立清标记、按序展开，补提交和重开测试。`mvn -pl nondocx-toolkit -am -Dtest=TemplateFillerTest,CompilerToolsTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| 6 | 35 分钟 | 验证写入计数、回滚、锚点与 Agent 提示。`mvn -pl nondocx-demo -am -Dtest=CompilerToolsTest,BatchRecoveryTest,CompilerWriteCountIntegrationTest,DirtyDetectionTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| 7 | 30 分钟 | 核对既有评测模板和工具面，更新使用指南、注解与规范。`mvn -pl nondocx-examples,nondocx-demo -am -Dtest=CapabilityContractTest,EvalRunnerTest,EvalTasksTest,SurfaceSwitchTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| 8 | 40 分钟 | `git diff --check` 与 `mvn -B -ntp verify`，补充不同 JDK、可用客户端及样本验证，检查改动边界并对最终候选独立评审。若有修复，重新验证和评审 |

## Decisions

由本会话负责实施、集成、验收与归档。任务 `12-29-docx-template-fidelity`。批准本稿后启动，授权范围为以上改动及必要本地提交，保留已有迁移改动。
