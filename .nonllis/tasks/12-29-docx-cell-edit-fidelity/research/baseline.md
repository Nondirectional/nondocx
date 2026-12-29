# 第六期基线 · 报价格里的批注还在吗

2026-12-29 · `main@e9c3c7d` · JDK 21 · POI 5.2.5 · [需求](../prd.md) · [设计](../design.md)

## 选题和证据

前五期路线已经完成。第一期遗留的回复锚点嵌套已在第二期修复，`CommentNodes.java:809–833` 当前把标记写成段落的直接子节点。本次发现的是后续改写单元格时标记位置和覆盖范围被破坏。第五期校验了命中的格身份，格内改写仍会清空并重建首段内容。优先处理已复现的文档损坏，推迟新增匹配选择器与拆模块。

使用第五期 core、toolkit 主 JAR 和 core 运行依赖，以 JShell 在内存中创建、修改、保存、重开。每项使用独立文档。R2 另在 JDK 11 和 17 上复现。基线只检查正文和 XML，未测桌面渲染。

| 复现 | 旧版观测 | 后续回归 |
| --- | --- | --- |
| R1 原价带颜色 AA0000、斜体和整段批注，直接改成新价 | `Cell.text` 与两种 patch 均丢颜色，新文字位于批注结束与引用之后。只数批注或校验回复目标仍可通过 | 查三标记的 id、次序、覆盖文字及样式 |
| R2 先加一条回复，保存重开再编辑 | 三条旧路径均保留两对范围标记，两个 `commentReference` 全部消失，文字在两对标记之外 | 先重开和直接编辑都测，编辑后再重开、再回复 |
| R3 首段为“原价”加链接“说明” | Java 旧 setter 和普通 patch 重开只剩“新价”，富文本 patch 则为“说明新价”。两种 patch 预演均通过 | 新保真入口与 patch 均应在写前拒绝，原链接及关系不动 |
| R4 `row.addCell()` 后无段落 | 普通 patch 成功，`**新价**` 预演通过后正式执行抛 `PatchExecutionException`，原因是访问不存在的第 0 段 | 预演不建段，正式写入创建一段 |

## 最小复现

下列片段使用公开 API。`Docx` 来自 core，`MarkdownView`、`PatchEngine` 来自 toolkit.compiler，另需 java.io 和 java.util。将“原价”加为首段文字，右侧另有邻格。R2 的重开是触发引用丢失的关键。

```java
var source = new ByteArrayOutputStream();
try (var doc = Docx.create()) {
    var row = doc.addTable().addRow();
    var p = row.addCell().text("原价").paragraph(0);
    row.addCell().text("邻格");
    p.run(0).color("AA0000").italic();
    var id = p.addComment("审", "核价").id();
    doc.comments().reply(id, "陈", "已核");
    doc.save(source);
}
try (var doc = Docx.open(new ByteArrayInputStream(source.toByteArray()))) {
    var read = MarkdownView.renderForEdit(doc, 10000, "quote", 1L).snapshot();
    var anchor = read.tables().keySet().iterator().next();
    var ops = List.<Object>of(Map.of("op", "table.set_cell", "anchor", anchor,
            "row", 0, "col", 0, "text", "**新价**"));
    PatchEngine.applyFromRead(doc, ops, null, true, read, 1L);
    PatchEngine.applyFromRead(doc, ops, null, false, read, 1L);
    var out = new ByteArrayOutputStream();
    doc.save(out);
    try (var copy = Docx.open(new ByteArrayInputStream(out.toByteArray()))) {
        System.out.println(copy.tables().get(0).row(0).cell(0).paragraph(0).raw().getCTP().xmlText());
    }
}
```

把富文本改为“新价”可复现普通写入。对相同输入改用 `paragraph(0).replaceRange(0, 2, "新价")` 后，实测 XML 次序变为“根起、回复起、带原色和斜体的新价、根止、根引用、回复止、回复引用”。因此可复用现有范围写回。旧 `Cell.text` 公开约定是清除首段 run，作为兼容对照保留。

## 分工

只读 acp_researcher 线程 `cell_core` 核实 POI、范围与缓存边界，`cell_toolkit` 追踪入口、冲突顺序和工具层回归。沿用宿主默认模型，具体型号未确认。主会话对照前五期记录、复现 R1–R4，负责选题和设计。
