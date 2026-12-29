# 首期 · 段内编辑只改命中内容，修订可正确接受和拒绝

Tier: large

[完整迭代路线](research/roadmap.md) · [技术设计](design.md) · [现状和复现步骤](research/baseline.md)

## Goal

让 Java 调用者和 Agent 在普通文本段落中替换、修订文字时，命中结果不受 Word 拆分 run 的方式影响，未选内容保留原样，接受与拒绝修订都能得到正确语序。

## Requirements

**优先级**　按用户选择 Q1=A，Java 和 Agent 共用的编辑正确性与保真优先。本次只覆盖路线第 1 项。以下定位均相对根目录两个模块的 `src/main/java/io/github/nondirectional/docx/`，`core` 属于 `nondocx-core`，`toolkit` 属于 `nondocx-toolkit`。

- 1. **修订留在原位置。** 修正 `Run.replaceTracked` 和 `Paragraph.addDeletion` 的整 run 路径，保留未改动文字顺序、字符属性和修订作者。范围替换已有正确定位样例。重点见 `core/api/text/Run.java:258–291`、`core/internal/poi/TrackedChangeNodes.java:485–509`、`core/api/text/Paragraph.java:618–657`。
- 2. **提供共用的普通文本范围替换。** core 负责验证范围、映射到普通 run、保留前后缀和完整字符属性。公开签名见设计。toolkit 只解析操作与行内格式。移除 `replace_text` 清空整段的退路。见 `core/api/text/Paragraph.java:197–211,426–469,552–613` 与 `toolkit/compiler/PatchEngine.java:317–375,454–474`。
- 3. **按段落统一匹配。** `replace_text`、`tracked.replace`、`tracked.delete`、`tracked.set_style` 依据同一份原文从左到右精确匹配全部非重叠区间，倒序应用。保留同锚点独占和旧细粒度工具的选择、去重、逐条失败规则。见 `toolkit/compiler/PatchEngine.java:231–249,749–805,866–879,1161–1176,1203–1212`、`toolkit/TrackedChangeAuthoringTools.java:476–527`。
- 4. **可预见的失败必须发生在写入前。** 在上述操作中，超链接、图片、域等无法安全映射的段落和会复制既有格式修订的目标均应拒绝。预演与正式调用使用相同校验，返回操作序号、锚点和原因。见 `toolkit/compiler/PatchEngine.java:138–168`、`toolkit/CompilerTools.java:355–388`。保留对执行期意外异常可能部分写入的真实提示。
- 5. **同步可见契约。** 更新 Java 用法、修订教程、工具描述和对应规范。说明同段重复文本会全部替换、遇到不支持结构会拒绝、跨 run 不再因整段重建告警。更新过去断言该告警的测试，见 `PatchEngineTest.java:135–148,302–321,1678–1699` 和 `docs/07-toolkit.md:222,286–314`。不改 8 个编译器模式入口的数量和已有工具参数。

**范围外**　暂缓 `Docx.compare` 连续插段、跨调用锚点、模板引擎迁移、整批执行异常回滚、磁盘保存策略、拆分 Maven 模块、升级依赖及增加工具。不修改 `Paragraph.text()` 的现有即时读取语义，不把重开后的文本等同于内存读数。后续事项见路线图，不随本次批准自动开工。

## Acceptance Criteria

- [x] **整 run 修订。** 以“金额为｜一百｜元。”为输入，将中间 run 修订为“两百”。分别接受、拒绝并重开，得到“金额为两百元。”和“金额为一百元。”。删除后拒绝也能恢复原句。核对 XML 顺序、作者和样式，验证同段多笔旧工具调用不会失效。
- [x] **拆分等价。** “甲甲”与“甲｜甲”替换甲为乙均得“乙乙”。同段同时存在完整命中和跨 run 命中时全部改对。`aaa` 查找 `aa` 替换为 `b` 仅命中一次，普通结果和修订接受结果均为 `ba`，拒绝为 `aaa`。用短字符串枚举合法切分点并与 Java 字面替换结果对照。
- [x] **未命中内容保真。** 粗体前缀、斜体后缀、中文与西文字体槽、颜色、段落属性和空格在保存重开后保持。新文字继承每个命中起点的样式，叠加指定行内标记时不影响相邻文字。普通替换前持有的范围外独立 run 及其 `RunRef` 仍可读写。用 POI 或 OOXML 交叉检查。
- [x] **拒绝零写入。** 覆盖越界、拆开代理对、无匹配、不支持的内联结构及已有 `rPrChange`。对“先追加一段，后在含链接段落执行不支持的修订”这批操作，预演和执行均拒绝，段落、链接关系和修订 ID 均不变。合法预演零写入。整段批注、样式和文本替换的合法组合按两种顺序测试。
- [x] **集成与交付。** 通过 `mvn -B -ntp verify`，保留 JDK 11/17/21 CI 和现有能力清单测试。现有 744 项测试为改前基线，新增用例逐项覆盖上述验收条件。记录客户端验证和模型回归的实际结果或未验证项。按 large 流程完成新上下文独立评审后才能提交。

## Plan

以下切片均为实施获批后的单次工作预算，超时先记录结果再细分。每片给出独立检查，首片用预期失败证明回归测试有效。

| 切片 | 预算 | 工作与检查 |
|---|---:|---|
| 1 | 30 分钟 | 复现 F1–F6 并锁定正确期望，分别运行 `mvn -pl nondocx-core -Dtest=TrackedAuthoringTest test` 和 `mvn -pl nondocx-toolkit -am -Dtest=PatchEngineTest -Dsurefire.failIfNoSpecifiedTests=false test`，确认各组用例实际执行并记录预期失败 |
| 2 | 40 分钟 | 整 run 删除与替换原位写入，核对 XML 和接受、拒绝。运行 `mvn -pl nondocx-core -Dtest=TrackedAuthoringTest,DocxCompareTest test` |
| 3 | 35 分钟 | 实现普通范围验证与 run 映射。运行 `mvn -pl nondocx-core -Dtest=ParagraphTest,TrackedAuthoringTest test` |
| 4 | 45 分钟 | 局部写回并验证格式和未命中引用。运行 `mvn -pl nondocx-core test` |
| 5 | 40 分钟 | 编译器共用非重叠区间、支持结构预检与拒绝信息。运行 `mvn -pl nondocx-toolkit -am -Dtest=PatchEngineTest,CompilerToolsTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| 6 | 40 分钟 | 普通替换走 core，删除整段重建逻辑，更新旧告警断言。运行 `mvn -pl nondocx-toolkit -am test` |
| 7 | 35 分钟 | 核对混合批次、旧工具多 run 顺序、引用和新旧修订共存。运行 `mvn -pl nondocx-toolkit -am test` |
| 8 | 30 分钟 | 同步 `docs/03`、`docs/05`、`docs/07`、工具说明和 POI、Agent 规范。运行 `git diff --check`、`mvn -B -ntp verify` |
| 9 | 30 分钟 | 复核最小 DOCX、可用的客户端与评测证据，执行 `git diff --stat` 核对改动边界。提交前独立评审，修复后复验复审 |

## Decisions

本次建议采用局部重构。保留 POI 活对象、`raw()` 与既有分层，在 core 增加小范围强类型接口。显式调整两处兼容行为，多处命中按段落全部处理，不能保证保真的复杂段落提前拒绝。审批只覆盖本 PRD 和配套设计中的首期工作。
