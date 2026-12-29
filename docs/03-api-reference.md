# 03 · API 速查

按类型分组的常用方法表 + 一段代码。**速查优先，不展开原理** —— 原理见 [02 架构](./02-architecture.md) 与各专题页。

> 约定：
> - 🔄 = 返回 `this`，可链式
> - 👁 = 只读 / 不修改文档
> - ✏️ = 破坏性写（改文档）
> - 修订（tracked changes）/ 批注（comments）相关方法只列名 + 指 [05](./05-tracked-changes/README.md) / [06 教程](./06-comments/README.md)，不在这里展开

---

## 入口：`Docx`（静态工厂）

创建或打开 `Document` 的静态入口。无状态。

| 方法 | 说明 |
|---|---|
| `Docx.open(Path/File/InputStream)` 👁 | 打开现有 docx；流会被完全缓冲且不关闭 |
| `Docx.create()` 👁 | 创建空文档 |
| `Docx.compare(oldPath, newPath)` / `Docx.compare(oldPath, newPath, author)` | 比较两份 docx，返回一份新的带修订 `Document`（以旧文档为基线，两个输入文件不变；默认作者 `Docx.DEFAULT_COMPARE_AUTHOR`） |

`Docx.compare` 规则与边界：

- 只比较**新版正文纯文本段落**（LCS 对齐后重放修订）；旧表格保留在原相对位置、未修改段落保留；含超链接 / 图片 / field / 多样式混排等复杂段落跳过并保留旧段落；单一样式段落保留粗体/斜体/下划线/字体/字号/颜色六种 run 级属性（不比较纯样式变化），不写段落标记修订。
- **连续新增保持新版顺序**：同一差异区间新增的多个段落（段首、中间、表格之后或文末）按新版从左到右顺序生成 `<w:ins>`；受支持空段占一个新增段位置但只写空 `<w:p>`、不写空文字 `w:ins`；被跳过的复杂新增段不占插入位置。
- **接受与拒绝**：对同一份 compare 输出分别用独立副本 `acceptAll()`/`rejectAll()` 后保存重开：接受得到新版顺序的正文；**拒绝新增文字修订后保留空段**（修订只包文字，不做段落标记修订，也不自动删空段，如 `前,后` → `前,甲,乙,后` 拒绝后为 `["前","","","后"]`，无本次待处理修订）。不比较页眉页脚、批注、图片或分节。

```java
try (Document doc = Docx.open(Path.of("a.docx"))) { ... }
Document fresh = Docx.create();
try (Document diff = Docx.compare(oldPath, newPath, "审阅者")) {
    diff.save(outPath);
}
```

异常：`DocxIOException`（读失败）/ `DocxFormatException`（不是有效 docx）。详见 [08 异常](./08-exceptions-and-raw.md)。比较细节见 [05 · 修订创作](./05-tracked-changes/04-authoring.md)。

---

## `Document`

文档根。`AutoCloseable`。所有集合都是**活视图**（每次访问重读委托）。

| 方法 | 说明 |
|---|---|
| `bodyElements()` 👁 | **结构真相**：按真实 Word 正文顺序返回段落+表格 |
| `bodyElement(int i)` 👁 | body 顺序索引取一个 |
| `paragraphs()` / `paragraph(int i)` 👁 | 段落**筛选**视图（不连续，跳过表格） |
| `addParagraph()` / `addParagraph(text)` ✏️🔄 | 末尾追加空段 / 带文本段 |
| `insertParagraph(int bodyIndex)` ✏️🔄 | 按 **body 顺序**插入（不歧义） |
| `removeParagraph(int paragraphIndex)` ✏️ | 按**筛选段落索引**删 |
| `tables()` / `table(int i)` 👁 | 表格筛选视图 |
| `addTable()` ✏️🔄 | 末尾追加空表（剥离 POI 预填默认行） |
| `sections()` / `section(int i)` 👁 | 分节视图（永远 ≥ 1 个） |
| `header()` / `footer()` 👁 | 第一节默认页眉/页脚，**不存在返回 null，不创建** |
| `ensureHeader()` / `ensureFooter()` ✏️🔄 | 不存在则**创建**（首次创建补 A4+1inch 兜底） |
| `toc()` 👁 | 首个目录，无则 null（详见 [09 FAQ](./09-faq-and-boundaries.md#toc)） |
| `trackedChanges()` 👁 | 修订能力门面（详见 [05 教程](./05-tracked-changes/README.md)） |
| `comments()` 👁 | 批注能力门面（详见 [06 教程](./06-comments/README.md)） |
| `save(File/Path/OutputStream)` ✏️ | 直接覆盖保存（原行为不变）。`OutputStream` 重载**不关流** |
| `saveAtomically(Path)` ✏️ | 同目录暂存 → 关闭 → 重开验证 → `ATOMIC_MOVE` 原子替换；失败不改旧文件，不支持原子移动明确报错 |
| `close()` ✏️ | 释放 POI 资源（try-with-resources 推荐） |
| `raw()` | 逃生舱 → `XWPFDocument` |

> **`paragraphs()` vs `bodyElements()` 的索引**：`paragraph(i)` 跳过表格；`insertParagraph(i)` 按 body 顺序。混用时注意区分，详见各方法 Javadoc。

**安全路径保存 `saveAtomically(Path target)`**（2026-12-29 第三期新增）：

- 面向本地普通 `.docx` 文件：解析 `target.toAbsolutePath()`，要求父目录已存在且可写（**本方法不创建父目录**），拒绝目录、符号链接、非普通文件和只读目标（POSIX 上检查写权限位）。
- 在目标同目录用 `Files.createTempFile` 创建唯一暂存文件，完整写出并关闭本方法打开的流后用 `Docx.open(temp)` 重开验证，再执行 `Files.move(temp, abs, ATOMIC_MOVE, REPLACE_EXISTING)`。覆盖已有文件时若文件系统支持 POSIX，会把原目标权限位复制到暂存文件（复制失败即停止）。
- 异常契约（全部非受检）：写包/关闭/验证/权限复制失败、原子移动不支持（`AtomicMoveNotSupportedException`）或明确未替换的移动失败抛 `DocxIOException`（含普通 `IllegalArgumentException` 参数异常，均发生在替换前，**原目标字节不变**、新建目标不出现、尽力清理暂存）；移动调用抛异常且无法确认目标状态时抛 `DocxSaveUncertainException`（继承 `DocxIOException`，必须单独先 catch），**绝不回写旧内容、绝不删目标、绝不声称已回滚**。未替换失败若清理暂存也失败，清理异常通过 `mainException.addSuppressed(...)` 附上，主异常类型不变。
- 明确限制：不支持原子移动的文件系统直接失败，**不退回截断原件或非原子复制**；原子替换改变文件身份（inode），其他硬链接仍指向旧文件；不通用保证所有者/ACL/扩展属性保留（POSIX 权限位保留）；不承诺断电刷盘持久性、多进程并发争用安全或磁盘替换与外部通知同时完成。
- 原 `save(File)`、`save(Path)`、`save(OutputStream)` 保持直接写目标与流所有权契约，未改为原子替换；需要防半截覆盖时请显式调用 `saveAtomically`（toolkit `SessionTools.saveAtomically` / `save_docx` 与 demo 默认保存已切换为它）。

---

## `Paragraph`（段落，`<w:p>`）

正文块容器，装内联元素（run / 超链接 / 图片）。

### 内容访问

| 方法 | 说明 |
|---|---|
| `inlineElements()` 👁 | **结构真相**：按阅读顺序返回 run/超链接/图片（图片算 `Image` 不算 `Run`） |
| `runs()` / `run(int i)` 👁 | 纯 run 的筛选视图 |
| `addRun()` / `addRun(text)` ✏️🔄 | 末尾追加空 run / 带文本 run |
| `copyRun(int i)` ✏️🔄 | 在第 i 个 run 紧后插入其**深拷贝**（完整 `<w:r>` 含 rPr 与未建模槽如 eastAsia 字体）；拆分带格式 run 的外科手术原语，返回活对象 |
| `addHyperlink(text, url)` ✏️🔄 | 追加超链接 |
| `addImage(bytes, type, wPx, hPx)` ✏️🔄 | 追加内联图片（像素 → EMU 内部转换） |
| `removeInlineElement(int i)` ✏️ | 删第 i 个内联元素 |
| `text()` 👁 | 全段纯文本 |

### 普通文本范围验证、替换与删除（段内保真）

区间均为当前 `text()` 的 **Java UTF-16 半开区间 `[start, end)`**，要求 `0 ≤ start < end ≤ text().length()` 且起止点不拆开 Unicode 代理对（允许首尾空白，不支持零长度插入）。非法范围/参数抛 `DocxOperationException`；不支持的段落或目标结构抛 `UnsupportedFeatureException`。

| 方法 | 说明 |
|---|---|
| `validateTextRange(start, end)` 👁 | **只读**预检坐标与段落结构可映射性：不写入、不缓存映射、不分配修订 ID。替换和删除前会重新校验当前范围 |
| `deleteRange(start, end)` ✏️🔄 | 普通删除，返回当前 `Paragraph`。保留两侧样式，全删后保留空段，不产生修订。两个 `replaceRange` 重载仍拒绝空串 |
| `replaceRange(start, end, text)` ✏️🔄 | **纯文字**替换（不解析 Markdown 标记）。命中完全落在一个普通 run 内时原位改文字并返回**这个 run**（文本含未命中前后缀）；跨 run 时返回承载新文字的 run。新文字与前缀继承命中起点完整 `w:rPr`（含 eastAsia 槽），后缀保留末个源 run 完整 `rPr` |
| `replaceRange(start, end, texts)` ✏️🔄 | 多片段替换：`texts` 每个片段独占一个返回 run（返回顺序即阅读顺序），**即使只有一个片段也隔开前后缀 run**，防止单独加粗片段影响邻文；每片独立深拷贝命中起点 `rPr`。拒绝 `null`、空列表、空串及含 null/空串元素的列表 |

- **范围外引用保持**：被拆分或移除的目标 run 需重新获取；范围外独立 run 的底层 `XWPFRun` 包装实例不变（基于对象身份的 `RunRef` 仍可解析、读写）。首尾空白自动写 `xml:space="preserve"`。
- **明确拒绝的结构（写入前抛异常、零改动）**：段落含超链接（`w:hyperlink`）、图片（drawing/pict）、域（fldChar/instrText/fldSimple）、SDT 或既有 `w:ins`/`w:del` 修订标记（按段保守拒绝，即使目标在链接旁）；段落内普通 `<w:r>` 含 `w:t`/`w:rPr` 以外子节点（如 `w:tab`）按段保守拒绝；目标区间跨越批注锚点边界或命中带 `w:rPrChange` 的 run。
- **整段批注兼容**：段落带整段批注锚点（`commentRangeStart`/`commentRangeEnd` 及零宽 `commentReference` 引用 run）时可正常替换——引用 run 作为零宽结构原样保留，新内容插在原被消费 run 位置，不会落到 `commentRangeEnd` 之外。

```java
// 原文为「金额为一百元。」，仅把「一百」替换为「两百」并加粗「两」，不影响前后缀
int start = p.text().indexOf("一百");
List<Run> pieces = p.replaceRange(start, start + "一百".length(), List.of("两", "百"));
pieces.get(0).bold();
// 依据更新后的原文删除句号，保留段落和原有字符格式
int period = p.text().lastIndexOf("。");
p.deleteRange(period, period + 1);
```

### 段落级样式

| 方法 | 说明 |
|---|---|
| `heading(level)` / `clearHeading()` / `heading()` ✏️🔄 / 👁 | 标题级别 `H1`–`H6` |
| `alignment(a)` / `alignment()` ✏️🔄 / 👁 | `LEFT/CENTER/RIGHT/JUSTIFY` |
| `indent(leftTwips, firstLineTwips)` / `indentationLeft()` / `indentationFirstLine()` ✏️🔄 / 👁 | 缩进（twips，1 inch = 1440 twips） |
| `lineSpacing(multiple)` / `lineSpacing()` ✏️🔄 / 👁 | 行距倍数（1.0/1.5/2.0） |
| `list(kind, level)` / `clearList()` / `listKind()` / `listLevel()` ✏️🔄 / 👁 | 列表成员：`BULLET/NUMBERED`，level 0–8 |

### 修订（tracked changes）创作

| 方法 | 教程位置 |
|---|---|
| `addInsertion(author, text)` ✏️🔄 | [05/04](./05-tracked-changes/04-authoring.md) |
| `addInsertion(author, texts)` ✏️🔄 | 多 run 变体：一条 `<w:ins>` 内每段文本一个 run（读侧仍一条 INS），返回全部 run 可逐个设样式 |
| `addDeletion(author, targetRun)` ✏️🔄 | 在**原 run 位置**包裹 `<w:del>`（`r(前)→del→r(后)`），`<w:t>` 原地转 `<w:delText>` 保留多节点/tab 顺序与 `xml:space` |
| `moveRunsFrom(author, sourceParagraph, runs)` ✏️ | 同上 |
| `deleteTrackedRange(author, start, end)` / `replaceTrackedRange(author, start, end, text)` / `replaceTrackedRange(author, start, end, texts)` ✏️🔄 | 范围删除 / 范围替换（ins 紧随最后一个 del，样式取范围内首个 run）；多段文本变体每个 run 继承源 rPr |

### 批注（comments）创作

| 方法 | 教程位置 |
|---|---|
| `addComment(author, text)` ✏️ | [06/03](./06-comments/03-authoring.md)（整段范围批注，返回 `Comment`） |
| `comments()` 👁 | 锚定在本段的批注列表（comment→paragraph 映射，活对象语义） |

> 长度单位：twips（`indent`、Section 的 `margins`）。1 inch = 1440 twips。字号 `fontSize` 用磅。

---

## `Run`（run，`<w:r>`）

段落内连续文本片段 + 内联字符样式。链式核心。

### 文本

| 方法 | 说明 |
|---|---|
| `text(t)` 🔄 / `text()` | 设 / 读文本（设时**清空旧 `<w:t>` 再写**，绕过 POI 追加陷阱，详见 spec N9） |

### 内联样式（六属性）

| 方法 | 说明 |
|---|---|
| `bold(b)` / `bold()` / `isBold()` 🔄 / 👁 | 粗体 |
| `italic(b)` / `italic()` / `isItalic()` 🔄 / 👁 | 斜体 |
| `underline(b)` / `underline()` / `isUnderline()` 🔄 / 👁 | 下划线（SINGLE / NONE） |
| `fontSize(pts)` / `fontSize()` 🔄 / 👁 | 字号（磅；未设返回 null） |
| `font(name)` / `font()` 🔄 / 👁 | 字体名 |
| `color(hex)` / `color()` 🔄 / 👁 | 6 位十六进制 RGB，如 `"FF0000"` |
| `style()` 👁 | 一次取六属性快照 → `RunStyle` |

### 修订（tracked changes）

| 方法 | 教程位置 |
|---|---|
| `replaceTracked(author, newText)` ✏️🔄 | [05/04](./05-tracked-changes/04-authoring.md)：原位置生成 `del(旧)` 紧跟 `ins(新)`，新 run 深拷贝源 run **完整 `rPr`**（含 eastAsia 等槽位） |
| `commitStyleAsTracked(author, previousStyle)` ✏️🔄 | 同上（rPrChange 创作） |

---

## `Table` / `Row` / `Cell`（表格）

### `Table`（`<w:tbl>`）

| 方法 | 说明 |
|---|---|
| `rows()` / `row(int i)` 👁 | 行视图 |
| `addRow()` ✏️🔄 | 追加空行 |
| `copyRowTo(int src, int target)` ✏️🔄 | 定位插入源行深拷贝，保留原标识，不检查是否适合重复 |
| `copyRepeatableRowTo(int src, int target)` ✏️🔄 | 先检查整行，再深拷贝到指定位置。仅移除副本段落的 `w14:paraId`，保留底纹、边框、行属性和字符样式。返回可继续编辑的树内行 |
| `removeRow(int i)` ✏️ | 删行 |
| `row(Consumer<Row> config)` ✏️🔄 | 声明式追加行（builder 风格） |

### `Row`（`<w:tr>`）

| 方法 | 说明 |
|---|---|
| `validateRepeatable()` 👁 | 只读检查整行，含未填值的格和段落。支持普通文本、空段、多段和常用样式。遇批注、书签、域、链接、图片、修订、嵌套表格、纵向合并或未知扩展等抛 `UnsupportedFeatureException`。重复模板行在空列表删行前也执行此检查 |
| `cells()` / `cell(int i)` 👁 | 单元格视图 |
| `addCell()` ✏️🔄 | 追加空 cell |
| `removeCell(int i)` ✏️ | 删 cell |
| `cell(text)` / `cell(Consumer<Cell> config)` ✏️🔄 | 快速文本 cell / 声明式 |

### `Cell`（`<w:tc>`）

| 方法 | 说明 |
|---|---|
| `paragraphs()` / `paragraph(int i)` 👁 | 单元格内的段落。用 `Row.addCell()` 新建的空格可以没有段落 |
| `addParagraph()` ✏️🔄 | cell 内追加段 |
| `text(t)` / `text()` ✏️🔄 / 👁 | 读取时拼接各段文字。写入时清空并重建首段的运行，可能丢失原样式、链接或批注引用，适合初始化新格 |
| `replaceFirstParagraphText(text)` ✏️🔄 | 改写首段，返回当前单元格。保留整段批注、回复引用、后续段落和邻格，无段时创建一段 |
| `markInserted(author)` / `markDeleted(author)` ✏️🔄 | 修订：cell 结构存亡（[05/04](./05-tracked-changes/04-authoring.md)） |

正文、页眉和页脚的直接表格支持保真改写。仅正文支持带整段批注的首段，页眉和页脚中含批注标记的首段会被拒绝。编辑已有报价单时，可用 `cell.replaceFirstParagraphText("含税价 100 元")`。新文字按字面写入，继承首段第一个有文字的运行的字符属性。空段保留段落格式。首尾空白有效，空串或 `null` 会抛出 `IllegalArgumentException`。

首段含超链接、域、图片、局部批注或修订，以及不能确认首段和批注结构时，保真入口会在写入前抛出 `UnsupportedFeatureException`。先核对目标或处理修订，避免回退到清空首段的写法。只改首段中的一部分时，可对该段调用 `replaceRange`。

> **创建语义**：`addTable()`/`addRow()`/`addCell()` 都**剥离 POI 预填的默认子元素**，保证「addX = 恰好一个 X」。详见 spec N2。

---

## `Section`（分节，`<w:sectPr>`）

页面属性 + 节内页眉页脚入口。一个文档至少一个节。

| 方法 | 说明 |
|---|---|
| `paperSize(size)` / `paperSize()` ✏️🔄 / 👁 | `A4/LETTER/LEGAL/A5/B5/A3` |
| `orientation(o)` / `orientation()` ✏️🔄 / 👁 | `PORTRAIT/LANDSCAPE` |
| `margins(top, right, bottom, left)` ✏️🔄 | 边距（twips） |
| `marginTop/Right/Bottom/Left()` 👁 | 各边距（twips） |
| `header()` / `footer()` 👁 | 本节默认页眉/页脚，**不存在返回 null，不创建** |
| `ensureHeader()` / `ensureFooter()` ✏️🔄 | 不存在则**创建**（首次创建补 A4+1inch 兜底） |

> 节的边界：节中断存在段落 `<w:pPr><w:sectPr>` 上；body 末尾的 `<w:sectPr>` 是最后一节。

---

## `Header` / `Footer`

页眉/页脚容器，只支持默认（奇数页）一份。

| 方法 | 说明 |
|---|---|
| `paragraphs()` / `paragraph(int i)` 👁 | 内部段落 |
| `addParagraph()` ✏️🔄 | 追加段 |
| `text()` 👁 | 全部纯文本 |
| `raw()` | → `XWPFHeader` / `XWPFFooter` |

> 读/写分离：`Section.header()` 只读、`Section.ensureHeader()` 创建。详见 [02 架构 §raw](./02-architecture.md#3-raw-逃生舱--唯一的-poi-出口)。

---

## `Hyperlink` / `Image`（内联元素）

### `Hyperlink`（`<w:hyperlink>`）

| 方法 | 说明 |
|---|---|
| `text(t)` 🔄 / `text()` | 显示文本 |
| `url(u)` 🔄 / `url()` | 目标 URL（设时重建 OPC 关系，详见 spec N10） |
| `raw()` | → `XWPFHyperlinkRun` |

### `Image`（drawing/`<wp:inline>`）

| 方法 | 说明 |
|---|---|
| `type()` 👁 | `PNG/JPEG/GIF/TIFF` |
| `width()` / `height()` 👁 | 宽/高（**像素**，内部 EMU↔像素） |
| `bytes()` 👁 | 原始图片字节 |
| `raw()` | → `XWPFPicture` |

> 图片挂在 run 内部（`<w:r><w:drawing>`），在 `inlineElements()` 里以 `Image` 形态出现，不是 `Run`。详见 spec N6。

---

## `TableOfContents` / `TocEntry`（目录，**只读**）

| 方法 | 说明 |
|---|---|
| `toc.entries()` 👁 | 条目列表 |
| `toc.dirty()` 👁 | 是否标记需刷新 |
| `entry.title()` / `level()` / `pageNumber()` / `anchor()` 👁 | 标题/层级(1–9)/页码/锚点 |

> **只读、只取首个 TOC**。创建/刷新目录需 Word 分页引擎，属 `raw()`。详见 [09 FAQ](./09-faq-and-boundaries.md#toc)。

---

## `TrackedChanges` / `TrackedChange`（修订）

入口 `doc.trackedChanges()`。完整 API 与语义见 [05 教程](./05-tracked-changes/README.md)，下面只给入口速记。

| 方法 | 类别 |
|---|---|
| `enabled()` / `enable()` / `disable()` | 开关 |
| `list()` / `get(id)` | 只读枚举 |
| `acceptAll/rejectAll`、`acceptByAuthor/rejectByAuthor`、`accept(id)/reject(id)` | 文本/移动类 accept/reject |
| `acceptProperty(id)` / `rejectProperty(id)` | 属性类（rPrChange）accept/reject |
| `acceptCell(id)` / `rejectCell(id)` | 单元格类（cellIns/cellDel）accept/reject |

---

## `Comments` / `Comment`（批注）

入口 `doc.comments()`（批注门面，含回复/校验）+ `paragraph.addComment(...)`（创作）。完整 API 与语义见 [06 教程](./06-comments/README.md)，下面只给入口速记。

| 方法 | 类别 |
|---|---|
| `doc.comments().list()` / `get(id)` 👁 | 只读枚举（body 顺序）/ 按 id 命中（对历史坏锚点文档容错） |
| `doc.comments().validateReplyTarget(parentId)` 👁 | 只读校验回复父锚点结构（与 `reply` 共用定位器）；不建部件、不补父 `paraId`、零副作用 |
| `doc.comments().reply(parentId, author, text)` ✏️ | 回复根批注或子批注（Java 支持多级回复），返回 `Comment`；正文写为同段直接子节点兄弟锚点，前置校验失败零副作用 |
| `paragraph.addComment(author, text)` ✏️ | 创作（整段范围），返回 `Comment` |
| `paragraph.comments()` 👁 | 锚定在本段的批注（与 `addComment` 读写对称） |
| `comment.id()` / `author()` / `text()` 👁 | 基础元数据（id 跨会话稳定） |
| `comment.date()` / `initials()` 👁 | 时间 / 缩写（可能 null / 空串） |
| `comment.parentId()` 👁 | `Optional<String>`，回复批注指向直接父 id |
| `comment.paraId()` 👁 | 线程 key（可能 null） |

`reply` 与 `validateReplyTarget` 契约：

- **正文锚点结构**：支持正文段落与表格单元格内段落。父条目在 `comments.xml` 唯一；正文起点、终点、`w:commentReference` 各恰好一个，均为同一 `w:p` 直接子节点（起点/终点无嵌套子元素，引用位于独立 `w:r` 内且该 `w:r` 仅含可选 `w:rPr` 与单个 `w:commentReference`，不夹文字/图形/嵌套 run），顺序 `start → end → refRun`。新回复的子 `commentRangeStart` 紧跟父 start，子 `commentRangeEnd` 与新建独立引用 `w:r` 依次紧跟父引用 run，均为同级兄弟（不嵌套、不重建整段、不统一塞段尾）。
- **异常矩阵**：`parentId == null`（及 `author` null/空白、`text` null）→ `IllegalArgumentException`；`comments.xml` 中无该 `parentId` → `java.util.NoSuchElementException`；批注存在但父锚点结构不满足上述要求（缺失/重复/跨段/顺序颠倒/引用 run 混入文字或嵌套/第一期旧嵌套结构）→ `UnsupportedFeatureException`（中文消息含批注 ID 与结构原因）。
- **零副作用与只读边界**：校验或回复因父锚点不合格而失败时，正文 XML、父批注属性（原本缺 `w14:paraId` 也不补）、批注条目数、part 与关系、同文档此前未保存的改动全部不变。只有成功回复流程在结构校验通过后才补缺失的父 `paraId` 并追加四扩展 part。历史坏文档打开后 `list()`/`get(id)` 仍容错读取，不自动迁移存量 XML。
- **Java 多级回复顺序**：A 先收 B 再收 C、随后 B 收 D 时，起点在段内出现顺序为 `A,C,B,D`，终点与引用按同序成对；直接父子关系（`B→A`、`C→A`、`D→B`）由 `commentsExtended.xml` 的 `paraIdParent` 表达。「只可回复根批注」只是编译器 `comment.reply` op 的限制，Java API 不受此限。

---

## 速查：长度单位

| 单位 | 用在 | 换算 |
|---|---|---|
| **twips** | `indent`、`margins` | 1 inch = 1440 twips |
| **磅 (points)** | `Run.fontSize` | — |
| **像素 (px)** | `Paragraph.addImage`、`Image.width/height` | 库内部按 9525 EMU/px 换算 |
| **倍数** | `Paragraph.lineSpacing` | 1.0 = 单倍 |

---

## 下一步

- 想知道为什么 `save→reopen` 后 `equals` 仍相等 → [04 · 往返保真与内容相等性](./04-round-trip-and-equality.md)
- 想用声明式构建 → [06 · 构建器轨道](./06-builder-track.md)
- 遇到异常或要下探 POI → [08 · 异常与 raw 领地](./08-exceptions-and-raw.md)
