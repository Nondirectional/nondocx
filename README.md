# nondocx

面向 Java 的流畅、领域友好的 **docx 读写库**，基于
[Apache POI](https://poi.apache.org/) 构建。

nondocx 将 POI 冗长的 `XWPF*` API 封装为直观的领域模型
（`Document`、`Paragraph`、`Run`、`Table`、`Section`…），让你用
几行代码就能读取、构建和修改 `.docx` 文件 —— 同时保留 `raw()` 逃生舱
在高级场景下直接操作底层 POI 对象。

> **状态：** 正在开发中（MVP）。API 尚不稳定，`1.0.0` 之前可能变更。

## 特性

- **流畅、可链式调用的活对象** — 原地修改文档：`run.text("Hi").bold()`
- **完整的读 *和* 写往返保真** — 文档、段落、run、表格、图片、
  超链接、列表、分节、页眉和页脚，均通过深度内容相等性测试验证
- **修订(tracked changes)读取、应用与创作** — `doc.trackedChanges()` 读取开关
  状态、枚举修订、按稳定 id 获取单条；对文本类修订（插入 / 删除）与移动类修订
  （成对 move）做 accept / reject；读取运行属性变更（rPrChange）并支持其 accept /
  reject；`Paragraph` / `Run` 上可显式写出被追踪的插入、删除与替换。段落属性、
  单元格等更高级修订由后续子任务补齐
- **批注(comments)读取、创作与回复线程** — `doc.comments()` 按文档顺序枚举批注、
  按 id 查、读 author/text/date/initials + 线程字段（parentId/paraId）；
  `Paragraph.addComment` 给整段加范围批注，`Comments.reply` 对已有批注回复形成
  线程。创作出的批注自动注入现代 Word 兼容元数据（people.xml / paraId / RSID）
- **面向 LLM Agent 的工具集与文档编译器（nondocx-toolkit）** — 把 core 能力封装为
  Agent 可调用的工具：细粒度 API 包装面之外，新增实验性「文档编译器」——以
  Markdown + 样式 profile 描述整份文档，经 `create_document` / `read_document` /
  `edit_document`（patch 引擎）/ `validate_document` / `fill_template` /
  `render_preview` 六个入口编译为 docx，排版与兼容性由确定性样式表负责；
  24 任务 Agent 评测基线 compiler 面 24/24 通过（详见
  [docs/07](./docs/07-toolkit.md)、[docs/11](./docs/11-agent-authoring-architecture.md)）
- **可变活对象 + 构建器轨道** — 既可编辑现有文档，也可用 `DocumentBuilder`
  从零构建
- **页眉页脚创建自带兼容性兜底** — 首次通过 `Section.header()` / `Section.footer()` 创建默认页眉页脚时，若该节尚未显式写入页面设置，库会按需补齐 `A4 + 1 英寸边距`，降低 WPS 对极简 `sectPr` 的显示敏感性
- **自包含的全 unchecked `DocxException` 层级** — `catch` 子句中永远不会
  泄露 `org.apache.poi.*` 异常
- **每个核心类型都提供 `raw()` 逃生舱** — 可下探到底层 `XWPF*` 对象，
  处理深度封装范围外的特性（字段、OLE、公式、形状…）
- **公开 API 零 POI 泄露** — POI 类型 *仅* 出现在 `raw()` 返回类型中
- **目标 JDK 11+**，已在 CI 上通过 11 / 17 / 21 验证
- **Apache License 2.0**
- **全中文编写** — 代码注释、Javadoc、异常消息均为中文

## 快速开始

### 打开、修改并保存

```java
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import java.nio.file.Path;

// 打开现有文档并实时编辑。
try (Document doc = Docx.open(Path.of("input.docx"))) {
    // 编辑现有内容：流式修改器直接写入 POI。
    doc.paragraph(0).run(0).text("Hello, nondocx!").bold();

    // 追加带样式的新段落。
    doc.addParagraph().addRun("New paragraph").italic().color("FF0000");

    doc.save(Path.of("output.docx"));
}
```

### 从零构建

```java
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.style.HeadingLevel;
import io.github.nondirectional.docx.core.builder.DocumentBuilder;
import java.nio.file.Path;

// 声明式组装文档。配置器 lambda 接收活对象
// Paragraph / Table，因此可内联使用完整的 run / cell / 样式 API。
Document doc = DocumentBuilder.start()
    .heading(HeadingLevel.H1, "Quarterly Report")
    .paragraph(p -> p.addRun("Summary").bold().fontSize(14))
    .table(t -> t
        .row(r -> r.cell("Metric").cell("Value"))
        .row(r -> r.cell("Revenue").cell("$1.2M")))
    .build();

doc.save(Path.of("report.docx"));
```

`build()` 返回的 `Document` 与 `Docx.open` / `Docx.create` 获取的是同一种
活的、可变的文档 —— 可继续修改，或用完关闭。

### 页眉页脚与兼容性默认值

```java
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import java.nio.file.Path;

try (Document doc = Docx.create()) {
    // 首次创建默认页眉/页脚时，若当前节还没有显式页面设置，
    // nondocx 会补齐一个兼容性最小值：A4 + 四边 1 英寸边距。
    doc.header().addParagraph().addRun("nondocx 示例文档");
    doc.footer().addParagraph().addRun("第 1 页");

    // 如果你有明确的版式要求，仍然推荐显式设置。
    // doc.section(0).paperSize(PaperSize.A4).margins(1440, 1440, 1440, 1440);

    doc.save(Path.of("header-footer.docx"));
}
```

> 这个兼容性默认值是“只补缺失，不覆盖已有设置”。如果你已经显式调用了
> `paperSize(...)` / `margins(...)`，nondocx 不会改写你的页面属性。

### 使用逃生舱

对于深度封装范围之外的 docx 特性，使用 `raw()`：

```java
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import org.apache.poi.xwpf.usermodel.XWPFDocument;

try (Document doc = Docx.open(Path.of("in.docx"))) {
    XWPFDocument raw = doc.raw(); // 底层 POI 对象，谨慎修改
    // ... 使用 nondocx 未封装的任意 POI 能力 ...
}
```

> 通过 `raw()` 路径抛出的 POI 异常原样传播 —— `raw()` 是 POI 的领地。

## Maven 坐标

```xml
<dependency>
    <groupId>io.github.nondirectional</groupId>
    <artifactId>nondocx-core</artifactId>
    <version>0.1.0</version>
</dependency>
```

Apache POI 被传递引入（`compile` 作用域）；消费方无需额外配置。

### 用纯 Java 编译和编辑文档

[报价单示例](./nondocx-examples/src/main/java/io/github/nondirectional/docx/examples/CompilerExample.java)演示如何从 Markdown 创建文档，在两处“原价”中只改报价段，填入金额后保存并重开。
直接调用编译器无需启动 Agent 或配置模型密钥。[引入 nondocx-toolkit](./docs/07-toolkit.md#8-maven-坐标) 时，Maven 默认会传递引入 `nondocx-core` 和 `chain`。

在仓库根目录用 Bash 运行以下命令，构建完成后会在没有 Agent 依赖的类路径上运行同一份示例。

```bash
mvn -B -ntp verify && bash scripts/check-compiler-boundary.sh
```

## 要求

- **Java 11 或以上**
- 兼容 Maven 的构建（项目以 Maven 构件形式发布）

## 仓库结构

| 模块 | 定位 |
|---|---|
| [`nondocx-core`](./nondocx-core) | 面向人类的 docx 读写库 —— 本 README 的主角 |
| [`nondocx-toolkit`](./nondocx-toolkit) | Agent × docx：core 封装为 LLM 工具集 + 文档编译器 |
| [`nondocx-demo`](./nondocx-demo) | 可交互 Web demo：OnlyOffice 实时预览 + 自然语言驱动 Agent 编辑 |
| [`nondocx-examples`](./nondocx-examples) | 可运行示例 + Agent 评测基线（24 任务评测 CLI 与报告） |

## 文档

除了本 README，更深入的使用文档在 [`docs/`](./docs/README.md) 目录：

- [快速开始](./docs/01-quick-start.md) · [架构与核心契约](./docs/02-architecture.md) · [API 速查](./docs/03-api-reference.md)
- [往返保真与相等性](./docs/04-round-trip-and-equality.md) · [修订（tracked changes）教程](./docs/05-tracked-changes/README.md) · [批注（comments）教程](./docs/06-comments/README.md)
- [构建器轨道](./docs/06-builder-track.md) · [nondocx-toolkit](./docs/07-toolkit.md) · [异常与 raw 领地](./docs/08-exceptions-and-raw.md) · [FAQ](./docs/09-faq-and-boundaries.md)
- [OfficeCLI 对比学习清单](./docs/10-officecli-docx-learning-todolist.md) · [Agent 写作架构：从 61 个工具到文档编译器](./docs/11-agent-authoring-architecture.md)

## 许可

依据 [Apache License, Version 2.0](./LICENSE) 授权。
