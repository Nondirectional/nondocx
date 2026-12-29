# 第六期 · 表格单元格改写保真与批注保护

2026-12-29 · 已批准 · [技术设计](design.md) · [已复现问题](research/baseline.md)

## Goal

让 Java 和 Agent 改写报价单中的单元格首段时保留批注覆盖、回复引用和原有格式，对无法安全改写的目标在写入前明确拒绝。

## Requirements

行号基于 `main@e9c3c7d`。Java 路径从各模块 `src/main/java/io/github/nondirectional/docx/` 起算。

- **A 直接调用。** 新增链式 `Cell.replaceFirstParagraphText(String)`，写入非空字面文本，保留 `Cell.text(String)` 原有首段重建行为。更新两者的适用场景及 getter 的多段读取语义。见 `core/api/table/Cell.java:51–109`、`docs/03-api-reference.md:205–214`。
- **B 改写保真。** 普通首段复用 `core/api/text/Paragraph.java:681–758` 的范围能力。保留首个有文字的 run 的完整字符属性、段属性、后续段、邻格和批注引用。`table.set_cell` 的 Markdown 标记只覆盖显式指定的样式，见 `toolkit/compiler/PatchEngine.java:665–679,828–899`。
- **C 预检。** 安全处理无段空格、普通空段。对链接、域、图形、修订、无法确定的首段或不完整批注等结构在写入前报错。保留 `toolkit/compiler/PatchTargets.java:114–249` 的身份检查、`PatchEngine.java:273–319,323–388` 的批次和回复冲突优先级。
- **D 工具与兼容。** 说明只改首段和失败后的处理方式。保持现有操作名、参数、结果码、回滚及快照语义，见 `toolkit/CompilerTools.java:345–409,439–529`、`docs/07-toolkit.md:319,471–488`。维持第五期编译器依赖隔离。

**范围外**　不改造旧 setter，不改变 `read_document` 的多段投影，不扩展任意段寻址、清空操作、跨段批注修复、合并格语义、模板填充、细粒度工具或修订创作。不新增模块，不发布或推送。

## Decisions

旧 setter 明确承诺清除首段 run，沿用它会破坏部分已有文档。建议给 Java 增加显式保真入口，旧调用方可逐处迁移。现有 `table.set_cell` 直接采用安全路径，复杂目标会从可能静默损坏改为整批预检拒绝。对已有正文不再用 profile 重置字体和字号。对没有可继承文字的普通空格沿用已有建格样式策略。

## Acceptance Criteria

- [x] **A1** 覆盖新建与保存重开两条输入路径，Java、短位置 patch、严格 patch 均只改首段。Java 的 `**新价**` 按字面写入。空串、null 在任何写入前拒绝，空白和代理对可往返。旧 setter 回归通过。
- [x] **B1** 原价格跨两种样式，起始字符带颜色、斜体及中西文字体。普通与富文本重开后均继承起始属性，只有指定部分叠加粗体、下划线或代码字体。后续段、旁格、表格属性、非目标引用保持有效。
- [x] **B2** 根批注与至少一条回复在改写后及重开后，每个 ID 的起止标记和引用各一个，覆盖全文且顺序正确。父子链可读，能再次回复。检查原始 XML、活视图及 POI 重开读数，禁止只比较批注数。
- [x] **C1** 无段格预演不建段，正式纯文本和富文本写入均只建一段。空段不多建段。同格两次写入覆盖长短量变化及富文本组合，后一次结果正确。
- [x] **C2** 不安全结构、坏批注和 XML 与活视图失配时 Java 拒绝且零写入。任意合法首项加非法第二项，两种 patch 模式预检均不写入、不备份。返回 `invalid_argument` 并指明 op、表锚点和行列，保留上批未保存更改及读取快照。
- [x] **D1** 原有过期格、未投影格和回复冲突的错误优先级不变。成功批次仍计一次写入，执行期故障仍由工具恢复。工具签名不变，说明变更可追溯。三套 JDK 的全量验证、隔离脚本及独立评审通过。

## Plan

每片在仓库根目录执行。先做第 1 片，再完成 core 两片并接入 patch。工具验证和接入说明随后汇合。

| 片 | 内容 | 预计 | 验证命令 |
| --- | --- | --- | --- |
| 1 | 固定 R1–R4 反例，记录旧版实际失败 | 30 分钟 | `mvn -B -ntp -pl nondocx-toolkit -am -Dtest=CellPatchFidelityTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| 2 | 首段及批注结构检查，空格和修订边界 | 40 分钟 | `mvn -B -ntp -pl nondocx-core -Dtest=CellTextEditsTest,CommentsReplyThreadsTest test` |
| 3 | Java 入口、纯文本与多片段写回、往返和引用 | 40 分钟 | `mvn -B -ntp -pl nondocx-core -Dtest=CellTextEditsTest,TableTest,ParagraphTest test` |
| 4 | 接入两种 patch、整批预检和重复同格改写 | 40 分钟 | `mvn -B -ntp -pl nondocx-toolkit -am -Dtest=CellPatchFidelityTest,PatchEngineTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| 5 | 会话计数、冲突、恢复、能力说明及使用文档 | 35 分钟 | `mvn -B -ntp -pl nondocx-toolkit -am verify` |
| 6 | JDK 11、17、21 逐套回归、校验候选与交审 | 35 分钟 | `mvn -B -ntp clean verify && bash scripts/check-compiler-boundary.sh && git diff --check` |

## Planned Paths

- `nondocx-core/src/main/java/io/github/nondirectional/docx/core/api/table/Cell.java`
- `nondocx-core/src/main/java/io/github/nondirectional/docx/core/internal/poi/CellTextEdits.java`
- `nondocx-core/src/main/java/io/github/nondirectional/docx/core/internal/poi/PlainTextStructures.java`
- `nondocx-core/src/test/java/io/github/nondirectional/docx/core/api/table/CellTextEditsTest.java`
- `nondocx-toolkit/src/main/java/io/github/nondirectional/docx/toolkit/compiler/PatchEngine.java`
- `nondocx-toolkit/src/main/java/io/github/nondirectional/docx/toolkit/CompilerTools.java`
- `nondocx-toolkit/src/test/java/io/github/nondirectional/docx/toolkit/compiler/CellPatchFidelityTest.java`
- `nondocx-toolkit/src/test/java/io/github/nondirectional/docx/toolkit/CompilerToolsTest.java`
- `docs/03-api-reference.md`
- `docs/07-toolkit.md`

### 实施时补充的 C2 核对路径

底层 POI 可复用其他部件或行的包装器，单从目标反推无法验证调用位置。为实现既定的失配拒绝条件，`core/api/Document.java`、`core/api/header/{Header,Footer}.java`、`core/api/table/{Table,Row}.java` 在生成活视图时传递来源。`core/internal/poi/CommentNodes.java` 复用父锚点定位结果以核对实际段落。原有构造器、读取行为和旧 setter 保持兼容。详见[实施记录](implement.md)。
