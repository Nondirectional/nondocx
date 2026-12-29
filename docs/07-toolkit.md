# 07 · nondocx-toolkit

`nondocx-toolkit` 把 nondocx 的 docx 读写能力**封装成 LLM Agent 可调用的工具集**。它不是给人类用的 API（人类直接用 `nondocx-core`），而是给 **Agent × docx** 场景：让 LLM 像操作「文档编辑器」那样读取、编辑、保存 `.docx`。

> 底层基于 nonchain 的 `ToolRegistry` + `@ToolDef`。工具方法调的是 `nondocx-core` 的活对象 API，不重新实现任何 docx 语义。

---

## 1. 它解决什么问题

直接给 Agent 用 `nondocx-core` 不顺手 —— LLM 工具调用需要：

1. **粗粒度、自描述**的操作（不是 `run(0).bold()` 这种细粒度链式）
2. **字符串句柄**定位文档（Agent 不持有 Java 对象引用，靠 `docId`）
3. **错误以字符串返回**（不是抛异常，让 LLM 看到错误消息自己重试）
4. **批量操作**（一次调用处理多个目标，减少 LLM 往返）

`nondocx-toolkit` 把 `Document`/`Paragraph`/`Run` 的活对象 API 包装成满足以上四点的工具方法。

---

## 2. 一个最小可用例子

```java
import com.non.chain.agent.Agent;
import com.non.chain.tool.ToolRegistry;
import io.github.nondirectional.docx.toolkit.DocxToolkit;

// 1) 装上工具集
DocxToolkit toolkit = new DocxToolkit();
ToolRegistry registry = toolkit.scanAll(new ToolRegistry());

// 2) 组装 Agent
Agent agent = Agent.builder(llm, registry)
    .systemPrompt("你是 docx 文档编辑助手……")
    .build();

// 3) 跑起来 —— Agent 会自己调 open_docx / read_paragraph / save_docx 等工具
agent.run("把 /tmp/a.docx 第一段第一个 run 的文本改成 'Hello'");
```

> 取自 [`DocxAgentExample.java`](../nondocx-examples/src/main/java/io/github/nondirectional/docx/examples/agent/DocxAgentExample.java)，可运行（需 `DASHSCOPE_API_KEY`）。

非 Agent 场景也可直接持有 toolkit 的字段逐个调工具方法（见 §6）。

---

## 3. 工具组 + 一个门面

工具按功能域分成**九个类**，由 `DocxToolkit` 门面统一装配：

| 字段 | 类型 | 职责 |
|---|---|---|
| `session` | `SessionTools` | open/save/close + 文档结构概览（**会话状态的源头**） |
| `body` | `BodyTools` | 正文 run / 超链接 / 文本搜索 |
| `table` | `TableTools` | 单元格读 / 单元格内 run 读改 |
| `headerFooterToc` | `HeaderFooterTocTools` | 页眉页脚 + 目录（只读） |
| `trackedChangeQuery` | `TrackedChangeQueryTools` | 修订查询 / accept / reject |
| `trackedChangeAuthoring` | `TrackedChangeAuthoringTools` | 修订创作：insert/delete/replace/move/mark |
| `qualityCheck` | `QualityCheckTools` | 版式/兼容性自检（10 项检查，报告不修复） |
| `view` | `ViewTools` | 语义视图（outline/text/annotated/stats/issues/element） |
| `compiler` | `CompilerTools` | 文档编译器（实验性）：Markdown → docx + patch 编辑，create/read/validate/edit_document |

### 为什么需要门面（会话状态共享）

七个工具类必须**共享同一份** `sessions`/`seq`：

> Agent 在一轮对话里 `open_docx`（SessionTools）打开的文档，紧接着 `read_paragraph`（BodyTools）、`list_tracked_changes`（TrackedChangeQueryTools）都要能按 `docId` 取回。

门面负责把 `SessionTools` 自建的会话状态**注入**给其它六个类：

```java
// DocxToolkit 构造函数内部
this.session = new SessionTools();                          // 自建 sessions/seq
this.body = new BodyTools(session.sharedSessions(), session.sharedSeq());   // 注入
this.table = new TableTools(session.sharedSessions(), session.sharedSeq());
// ... 其余五类同样注入
```

`scanAll(registry)` 把七个类逐一 scan 进同一个 registry，让 Agent 一次会话能调任意一组工具。

> **线程模型**：为单 Agent 实例设计，内部状态未做并发保护，**不要跨 Agent 共享**同一个 `DocxToolkit`。

---

## 4. 工具清单（按组）

### SessionTools（会话）

| 工具 | 作用 |
|---|---|
| `open_docx` | 打开文件，返回 `docId` 句柄 |
| `save_docx` | 按 `docId` 安全保存到 `output_path`（同目录暂存+重开验证+原子替换覆盖；失败返回 `save_failed` 且 `data.targetState` 区分 `unchanged`/`unknown`） |
| `close_docx` | 关闭并释放会话（幂等；同时释放该句柄写入计数与引用快照） |
| `get_document_overview` | 文档结构概览：正文段落数、正文表格数、body 元素数、section 数 |

**`SessionTools` 的 Java 公共方法（不加 `@ToolDef`，模型不可直接调用）**：

- `public Path saveAtomically(String docId, Path target)`：校验有效句柄后自动创建不存在的父目录（`Files.createDirectories`），调用 core `Document.saveAtomically` 安全落盘并返回绝对 `Path`。保存成功不增加 `generation`、不增加编译器写入计数、不清除可用位置读取快照。失败抛 `DocxIOException`（移动前失败，目标未替换）或 `DocxSaveUncertainException`（移动后结果无法确认，先子类 catch）。
- `public long compilerWriteCount(String docId)`：只读返回该有效句柄自打开以来的编译器成功写入次数（按句柄隔离、不保存 POI 对象；换代不重置，`closeDocx` 或会话隔离后移除）。句柄不存在或已失效时抛 `IllegalArgumentException`。计数规则见下文「批次恢复与本轮保存事实」。
- `save_docx` 工具回执：成功 `data` 为绝对路径字符串，message 为 `已保存到 <绝对路径>`（保留原契约）；句柄无效返回 `document_closed`；路径保存失败统一返回 `save_failed`（`retryable=false`），`data` 含 `docId` 与 `targetState`——`DocxSaveUncertainException` 对应 `unknown`（message 提示核对磁盘文件，绝不声称已回滚或原文件未替换），其他未替换失败对应 `unchanged`（附换用支持原子移动目录的建议）。`SessionTools.reopen` 的 Java 契约不变：先从磁盘加载成功再替换，加载失败保留原会话。

### BodyTools（正文）

| 工具 | 作用 | 批量 |
|---|---|---|
| `read_paragraph` | 读段落（索引或 `ParagraphRef`；ref 可指向页眉/页脚） | ✅ `paragraph_indexes` 数组 |
| `update_paragraph_alignment` | 改段落对齐（`ParagraphRef` 或旧索引） | ✅ `edits` 数组 |
| `update_paragraph_spacing` | 批量改正文段落行距（`ParagraphRef` 或索引） | ✅ `edits` 数组 |
| `read_run` | 读 run（`RunRef` 或旧索引；`RunRef` 可指向页眉/页脚） | ✅ `runs` 数组 |
| `replace_run_text` | 改 run 文本（`RunRef` 或旧索引） | ✅ `edits` 数组 |
| `update_run_style` | 改 run 样式（`RunRef` 或旧索引） | ✅ `edits` 数组 |
| `insert_paragraph` | 按 body 顺序插入段（开头/中间/末尾） | ✅ `paragraphs` 对象数组 |
| `read_hyperlink` | 读超链接 | 单条 |
| `update_hyperlink` | 改超链接 text/url（都可选） | 单条 |
| `search_text` | 跨容器文本搜索（页眉页脚也命中） | 返回多结果 |

### TableTools（表格）

| 工具 | 作用 | 批量 |
|---|---|---|
| `create_table` | 末尾创建表格并按二维数组填充单元格 | `rows` 二维数组 |
| `set_table_borders` | 设置表格边框（当前支持 NONE 无边框） | 单条 |
| `merge_table_cells` | 合并单元格（HORIZONTAL / VERTICAL） | ✅ `merges` 对象数组 |
| `read_table_cell` | 读单元格（`CellRef` 或旧坐标） | ✅ `cells` 数组 |
| `read_table_cell_run` | 读单元格内 run（`RunRef` 或旧五级坐标） | 单条 |
| `replace_table_cell_run_text` | 改单元格 run 文本（`RunRef` 或旧五级坐标） | ✅ `edits` 数组 |

### HeaderFooterTocTools（页眉页脚 + 目录，只读）

| 工具 | 作用 |
|---|---|
| `read_header_footer` | 按 section/paragraph 索引读页眉/页脚，返回 part ref、paragraph ref 与每个 run 的 run ref |
| `read_header_footer_ref` | 按 `HeaderFooterRef` 读整个页眉/页脚及内部段落/run ref |
| `read_toc` | 读首个目录的条目 |

> 页眉/页脚 ref 现在可被 `view_element`（段落/run/part）与 `read_run`（run）解析，
> 返回结果带 `location`（如 `页脚 section=0 variant=default 段落 0`）。
> 写工具仍只接受正文 ref；对页脚段落/run 调用会返回明确的「仅支持正文」错误，
> 不会按正文索引静默修改。本面（full）页眉/页脚写入不在范围内——页眉/页脚写入由
> compiler 面的 `header.set_text`/`footer.set_page_number` op 提供。

### TrackedChangeQueryTools（修订查询 + 处理）

| 工具 | 作用 | 批量 |
|---|---|---|
| `get_tracked_changes_enabled` | 查修订开关 | — |
| `set_tracked_changes_enabled` | 改修订开关 | — |
| `list_tracked_changes` | 枚举修订，同时返回 `RevisionRef` 与兼容 stable id | — |
| `get_tracked_change` | 按 `RevisionRef` 或兼容 stable id 取单条 | — |
| `apply_tracked_changes` | 按 `action=ACCEPT/REJECT`、`target=TEXT_OR_MOVE/PROPERTY/CELL` 处理指定 refs/ids | ✅ `ids` |
| `apply_text_revisions` | 按 `action=ACCEPT/REJECT`、`scope=ALL/AUTHOR` 批量处理文本/移动类修订 | — |

> 修订的 family gate / 异常契约 与 core 一致，详见 [05/03 accept-reject](./05-tracked-changes/03-accept-reject.md)。

### TrackedChangeAuthoringTools（修订创作）

| 工具 | 作用 | 批量 |
|---|---|---|
| `insert_tracked_run` | tracked 插入 | ✅ `edits`（共享 author） |
| `delete_run_tracked` | tracked 删除（支持整 run 或跨 run 精确文本） | ✅ `edits` |
| `replace_run_tracked` | tracked 替换 | ✅ `edits` |
| `mark_style_change_tracked` | rPrChange 创作（bold/italic/color） | 单条 |
| `mark_tracked_cells` | 按 `change_type=INSERTED/DELETED` 标记 cell 存亡 | ✅ `cells` |
| `move_run_tracked` | 移动 run | 单条 |


`delete_run_tracked` 的每条 `edit` 二选一：旧模式传 `paragraph_index + run_index` 删除整个普通 run；新模式传 `paragraph_index + target_text` 删除段落中的精确可见文本，目标可以跨多个普通 run 或只占 run 的一部分。`target_text` 大小写敏感；未传 `occurrence` 时必须唯一命中，重复文本要传从 0 开始的 `occurrence`。第一版只覆盖正文普通 run，改完仍需调用方按现有流程 `save_docx` 落盘。

### QualityCheckTools（文档质量自检）

对内存中的文档跑版式/兼容性自检，返回 ❌/⚠️/✅ 报告。让 Agent 写完文档后能自查「版式有没有问题」，而不必肉眼排查或反复打开 Word/WPS 验证。

| 工具 | 作用 |
|---|---|
| `check_quality` | 跑版式/兼容性自检，返回结构化报告（可选 `checks` 数组过滤） |

**10 项内置检查**（借鉴 docx skill 的 `postcheck.py`，但走 nondocx 内存活对象 API 而非解包读 XML）：

| 检查项 | 报警条件 | 级别 |
|---|---|---|
| `blank-pages` | 连续 ≥3 个空段（可能产生空白页） | ⚠️ |
| `line-spacing` | 正文存在 ≥2 种行距 | ⚠️ |
| `table-pagination` | 多行表格首行未设 `headerRow` 或数据行未设 `cantSplit` | ⚠️ |
| `image-overflow` | 图片宽度超过页面可用区 | ❌ |
| `font-fallback` | 使用了白名单外的罕见字体（目标系统可能缺失） | ⚠️ |
| `cjk-indent` | CJK 正文段落无首行缩进 | ⚠️ |
| `heading-levels` | 标题层级跳级（如 H1→H3） | ⚠️ |
| `shading-solid` | 误用 SOLID 底纹（WPS 渲染为黑块，见 [renderer-compatibility.md](../.trellis/spec/backend/renderer-compatibility.md#shading-solid) `#shading-solid`） | ❌ |
| `toc` | 有标题无 TOC 域，或有 TOC 域但无 Heading 标题 | ⚠️ |
| `cleanliness` | 占位符（TODO/待填写）/ Markdown 残留（`**bold**`/`[link](url)`） | ⚠️ |

**只报告不修复**——检查发现问题后，Agent 调用其它工具方法修复（如 `table.row(0).headerRow(true)` 修表格分页、`section.cleanEmptyPageNumbering()` 清空页码元素）。

**调用示例**：

```json
check_quality({
  "doc_id": "d1",
  "checks": ["shading-solid", "table-pagination"]  // 可选；空则全量
})
```

返回示例：

```
📋 文档质量自检报告: d1
  ❌ [shading-solid] 误用 SOLID 底纹（WPS 显示黑块）：单元格（表格1,行2,列1）。见 renderer-compatibility.md#shading-solid
  ⚠️ [table-pagination] 表格 1 首行未设 headerRow（跨页时表头不重复）
  ───
  通过 0/2 | ❌ 1 errors | ⚠️ 1 warnings
```

---

### CompilerTools（编译器，实验性）

「文档 IR + 编译器」路线（[11 · Agent 写作架构建议](11-agent-authoring-architecture.md)）的 Agent 入口：
把「写整份文档」从几十次细粒度 API 调用收敛为**一次 Markdown 提交**。模型只表达结构与内容，
排版脏活（CJK 双字体槽、行距换算、首行缩进、表头样式、WPS 安全列宽、表格分页控制）由
编译器 + 样式 profile 兜底。

| 工具 | 作用 |
|---|---|
| `create_document` | Markdown 子集 + 样式 profile 一次性编译整份 docx，编译成功后才替换 doc_id 会话文档（句柄不变、generation+1，`writeApplied=true`）；编译失败不碰会话/快照/写入计数，发布成功即计一次写入 |
| `read_document` | 整篇文档的紧凑 Markdown 视图，行内格式按 `**粗**`/`*斜*`/`<u>下划线</u>` 回显（粗+下划线为 `**<u>…</u>**`，读回可还原），段落/表格带完整锚点 `<!-- pN@16位小写hex -->`/`<!-- tN@16位小写hex -->`（如 `<!-- p1@7cd41a036b29e50f -->`，同一次读取共享同一读取标识），批注以 `<!-- 批注 pN@… #id [作者]: 内容 -->` 元数据行紧跟被评段落（回复行带 `回复#父id`，标题段落同样输出），页眉/页脚以 `<!-- 页眉: … -->`/`<!-- 页脚: … -->` 元数据行呈现，修订以文档尾 `<!-- 修订 … -->` 元数据行呈现（无修订不输出），与写侧同构（round-trip）；`data` 额外返回当前 `generation`（与快照一致） |
| `validate_document` | 复用 10 项质量检查，输出带 `v1/v2` 编号的问题清单（只读，不失效位置锚点） |
| `edit_document` | 对既有文档应用一批编辑 ops（insert/replace_text/delete/set_style/table.set_cell/table.add_row/tracked.*/footer.set_page_number/header.set_text/comment.add/comment.reply）。位置锚点只接受**本句柄最近一次成功 `read_document` 完整展示**的完整锚点；可预见错误在预检整批拒绝、零写入（`dry_run=true` 与正式调用同一预检，0 备份）；会话入口正式写入前预开内存备用文档，执行期意外失败自动撤销本批返回 `batch_rolled_back`（保留前批成功修改），备份/恢复不可信时隔离会话返回 `session_invalidated`。支持 `dry_run`（`data.writeApplied=false`）；`replace_text`/`tracked.delete`/`tracked.replace`/`tracked.set_style` 按段内从左到右全部非重叠命中统一处理 |
| `fill_template` | mustache 子集数据填充：`{{key}}` 值替换（跨 run 命中）、`{{#key}}…{{/key}}` 条件块、表格模板行按列表复制（保留格式）；正式填充前预开一次备用文档，执行异常撤销本次填充返回 `batch_rolled_back`；正式填充成功（含零命中）清除位置读取快照，`data.writeApplied` 标识是否真实写入（仅真实写入计一次 compiler 写入） |
| `render_preview` | LibreOffice headless 渲染 PDF/PNG（只读；soffice 路径经 `NONDOCX_SOFFICE` 配置，png 为首页） |

**Markdown 子集**：`#`~`######` 标题（可带 `{align=center|left|right|both}` 行尾属性）、段落、
`**粗体**`/`*斜体*`/`` `代码` ``/`<u>下划线</u>`、`- `/`1. ` 列表（缩进 2 空格一级）、`|…|` 表格
（首行为表头，支持 `\|` 转义）、围栏代码块（降级为等宽段落）。未知语法**宽容降级**为段落
并记 warnings，不拒绝。

`<u>…</u>` 的边界（与 `**` 同姿态）：内层可再写粗/斜/代码（下划线取并集）；未闭合或孤立的
`<u>`/`</u>`、空的 `<u></u>` 一律原样保留为文本（`****` 同规则）；不解析同名嵌套
（`<u><u>x</u></u>` 按最左闭合匹配、第二个 `</u>` 原样留字面）；标题（`#` 行）内不生效——
标题是单 run 扁平文本，标签被剥掉但不下划线；表格单元格在 `create_document` 里是**纯文本
通道**（`**` 与 `<u>` 同为剥标记），富文本单元格走 `edit_document` 的 `table.set_cell`。
字面量 `<u>` 无转义方式（与「字面 `*` 无法转义」同类限制）。

**样式 profile**（v1 内置两个）：

| profile | 策略 |
|---|---|
| `report-cn` | 黑体标题（H1 16pt 居中/H2 14pt/H3 12pt）、宋体+Times New Roman 正文小四（12pt）、1.5 倍行距、首行缩进 2 字符、表头加粗灰底（F2F2F2）、等宽百分比列宽、表头行跨页重复 + 数据行不拆分 |
| `plain` | 只做结构，不设任何排版属性 |

**CJK 关键兜底**：core 公开 API 的 `font()` 走 POI 四槽同写（ascii/hAnsi/cs/eastAsia 同一
字体名），而中文报告的规范排版是「西文 Times New Roman + 中文宋体」的**分离**双槽——
编译器经 `raw()` 只覆写 eastAsia 槽实现分离，这是公开 API 做不到的。

**调用示例**：

```json
create_document({
  "doc_id": "d1",
  "markdown": "# 项目周报 {align=center}\n\n本周完成了 **表格封装**。\n\n| 模块 | 状态 |\n|---|---|\n| core | 完成 |",
  "style_profile": "report-cn"
})
```

#### 完整锚点与调用顺序（v7，第二期严格契约）

- `ops[].anchor` 的完整锚点语法为 `[pt](0|[1-9][0-9]*)@[0-9a-f]{16}`（去两端空白后全串匹配；段、表各自从 0 编号）。必须**原样复制本句柄最近一次成功 `read_document` 完整输出中的注释内 token**（不带 `<!-- -->`）。直接按完整字符串查读取快照，不接受前导零别名，禁止截数字、补全后缀或从正文推导锚点。
- **严格归属**：只认本句柄当前这次读取。旧读锚点（即使 `expected_generation` 正确）、其他句柄/其他 toolkit 同名 `doc_id` 的锚点、被截断未完整输出的编号一律拒绝。句柄检查（`document_closed`）与显式代次检查（`generation_mismatch`）优先级早于锚点检查，但 `expected_generation` 传对**不能**跳过读取快照与对象身份校验。
- **读 → 预演 → 执行 → 重读**：
  1. `read_document` 读目标；若 `truncated=true` 且目标没有完整锚点，调大 `max_chars` 重读后按新结果重新选择**所有**位置。
  2. 先 `dry_run=true` 预演（`planned` 保留完整输入锚点）；通过后**中间不要 `read_document`**，直接把同一份不可变 `ops` 设 `dry_run=false` 提交。
  3. 正式成功（含只含无位置 op 的写入）或 `fill_template` 正式成功（含零命中填充）后，本句柄全部旧位置锚点失效；再次编辑前必须重新 `read_document` 选新锚点。
  4. 失败处理：预检失败返回的 `message` 自带失败项（`op[i]`/锚点或批注 ID）、「文档未被修改」承诺与恢复办法；demo `slimWriteResult` 精简后仍保留这些 `message` 内容。工具失败后按规则停止说明，下一轮规划再重读，禁止把旧序号拼新后缀或自动重放失败批。

```jsonc
// 第一次 read_document 返回（示意 viewId=7cd41a036b29e50f）：
// 甲 <!-- p0@7cd41a036b29e50f -->
// 乙 <!-- p1@7cd41a036b29e50f -->
// <!-- 批注 p1@7cd41a036b29e50f #3 [审阅者]: 需核对 -->
// | 项目 | 金额 | ... <!-- t0@7cd41a036b29e50f -->
// 第 1 步预演（位置操作只用完整锚点，无位置插入省略 anchor）：
{"doc_id":"doc-1","dry_run":true,"ops":[
  {"op":"insert","position":"start","block":"丙"},
  {"op":"replace_text","anchor":"p1@7cd41a036b29e50f","find":"乙","text":"乙方"},
  {"op":"table.set_cell","anchor":"t0@7cd41a036b29e50f","row":1,"col":1,"text":"120"}
]}
// 第 2 步正式执行：把上面同一份 ops 以 dry_run=false 提交 → 正文「丙、甲、乙方」，服务费 120。
// 预演到正式执行之间不要再 read_document。
// 第 3 步若要继续删除「乙方」：重新 read_document，假设乙新锚点为 p2@139bdcf42ec86075，再用它提交。
```

**edit_document 的 op 集**（v7；下面每行是独立 op 形态示意，**同一 `7cd41a036b29e50f` 后缀代表同一次读取**，同批组合时须满足同段改文本独占）：

```json
{"op":"insert","anchor":"p3@7cd41a036b29e50f","position":"after","block":"# 小节 {align=center}\n\n正文。"}
{"op":"replace_text","anchor":"p8@7cd41a036b29e50f","find":"旧文本","text":"新文本"}
{"op":"replace_text","anchor":"p8@7cd41a036b29e50f","find":"待定","text":"**通过**"}
{"op":"replace_text","anchor":"p8@7cd41a036b29e50f","find":"逾期率","text":"<u>逾期率</u>"}
{"op":"delete","anchor":"p5@7cd41a036b29e50f"}
{"op":"set_style","anchor":"p8@7cd41a036b29e50f","style":"body"}
{"op":"set_style","anchor":"p8@7cd41a036b29e50f","bold":true}
{"op":"table.set_cell","anchor":"t0@7cd41a036b29e50f","row":1,"col":2,"text":"完成"}
{"op":"table.add_row","anchor":"t0@7cd41a036b29e50f","cells":["a","b"]}
{"op":"tracked.replace","anchor":"p1@7cd41a036b29e50f","find":"一百万元","text":"两百万元","author":"审查员"}
{"op":"tracked.insert","anchor":"p4@7cd41a036b29e50f","text":"补充说明。","author":"审查员"}
{"op":"tracked.delete","anchor":"p6@7cd41a036b29e50f","find":"过期内容","author":"审查员"}
{"op":"tracked.set_style","anchor":"p2@7cd41a036b29e50f","find":"逾期率","bold":true,"author":"审查员"}
{"op":"footer.set_page_number"}
{"op":"header.set_text","text":"**机密** 内部文档"}
{"op":"comment.add","anchor":"p7@7cd41a036b29e50f","text":"金额需复核","author":"审查员"}
{"op":"comment.reply","comment_id":"3","text":"同意，请补充上季度数据。","author":"复核员"}
```

无位置插入补充示例（省略 `anchor`）：`{"op":"insert","position":"start","block":"文首段"}`、`{"op":"insert","position":"end","block":"文末段"}`（省略 `position` 时默认 `end`）。

各 op 寻址规则：

- **完整段落锚点**（`p…@…`）：`insert` 的 `before/after`、`delete`、`replace_text`、`set_style`、`tracked.insert/delete/replace/set_style`、`comment.add`。
- **完整表格锚点**（`t…@…`）：`table.set_cell`（另校验 0 起行列及原格 `cell.raw()` 身份：读时坐标越界报 `invalid_argument`，读后行/格消失或换格报 `stale_ref`；参差行补白格与未投影额外列不可写）、`table.add_row`（校验表身份与原表业务条件）。空表可带标记，但保留原空表业务校验。
- **无位置操作（省略 `anchor`，误带非空 `anchor` 报 `invalid_argument`）**：`insert` 的 `start/end`（省略 `position` 为 `end`）、`footer.set_page_number`、`header.set_text`、`comment.reply`（用 `comment_id`，兼容 `"3"` 和 `"#3"`，与 `anchor` 分开校验）。无位置操作**可以不先 `read_document` 单独执行**，但一旦正式写入成功同样使本句柄旧位置锚点失效。`comment_id` 数字只在当前文档内解释，不提供跨文档保护。

**单元格改写范围**　`read_document` 显示单元格拼接后的文字，`table.set_cell` 只改首段。不要把后续段落的内容也放进 `text`，否则会重复。没有段落时，正式执行会创建一段。

- 例如首段为带整段批注的红色“原价”，第二段为“含运费”。传入 `"text":"**含税价** 100 元"` 后，首段整段仍为红色，只有“含税价”新增粗体，原批注及回复仍覆盖整段，第二段不变。
- 首段已有正文时，全部片段继承首个有文字的运行的格式，再按行内标记叠加样式。代码标记切换代码字体。若原文已有粗体，普通文字也会继承粗体。
- 链接、图片、域、局部或残缺批注、未处理的修订等会使整批在预检阶段返回 `invalid_argument`。按消息中的操作序号、表锚点和行列核对目标。预检失败不消耗读取快照，文档未变化时可改选安全目标重试。处理修订或修改文档后须重新读取。

**预检与错误码**（预演与正式共用同一预检；除列明外的句柄/代次检查外，预检失败整批拒绝、零写入并注明「文档未被修改」，错误消息带 `op[i]`、相关锚点/ID 与原因）：

| 条件 | 工具返回 `code` |
|---|---|
| 句柄不存在 / 显式 `expected_generation` 不符 | `document_closed` / `generation_mismatch`（沿用原检查优先级） |
| 缺必填锚点、未知 op、读时坐标越界、普通业务预检失败、无位置 op 误带非空 `anchor`、回复父锚点结构冲突或同批破坏父位置、同锚点多个改文本 op | `invalid_argument` |
| 裸 `p1`/`t0`、格式错误（如 `p01@…`、大写 hex）、当前 viewId 下编号未展示或被截断 | `invalid_ref` |
| 段操作传 `t…@…` 或表操作传 `p…@…` | `ref_type_mismatch` |
| 正确格式但当前句柄无读取快照、来自旧读/其他文档、`viewId`/代次/文档实例或目标位置 `raw()` 对象身份已改变（如读后位置被另一段/另一格占用） | `stale_ref` |

**读取快照失效矩阵**（`ReferenceContext` 按 `docId` 保管快照，与细粒度 `ElementResolver`/`RunRef` 分离——清读取快照不会使 `RunRef` 失效）：

| 事件 | 当前句柄位置读取快照 |
|---|---|
| 再次成功 `read_document`（即使内容、`max_chars` 相同） | 替换为新 `viewId` 快照，旧值全部失效（其他句柄不受影响） |
| `dry_run=true` 成功预演、已知预检拒绝、`read_document` 失败、`validate_document`、预览、保存 | 保留（拒绝不消耗快照；下次使用仍校验对象身份） |
| 正式 `edit_document` 成功（含无位置写入）、正式 `fill_template` 成功（含零写入的纯缺键填充） | 清除（正常 edit/fill 不增加 generation、不清除无关 `RunRef`；fill 是否计写入看 `data.writeApplied`） |
| 执行期失败且已恢复（`batch_rolled_back`） | 清除（随恢复换代 `invalidate` 一并释放快照与旧 resolver；代次 +1，句柄不变） |
| 写包开始前备份失败（`backup_failed`） | 保留（本批未写入、代次不变；句柄仍可继续使用） |
| 会话隔离失效（`session_invalidated`） | 随会话条目移除一并清理（`generation` 移除、写入计数移除，旧句柄不可再读写保存） |
| 成功 `create_document`、`reopen`、`close_docx`（句柄换文档/关闭） | 随 `ReferenceContext.invalidate(docId)` 一并释放；替换前构造失败保留旧文档与旧快照 |
| full 模式细粒度写、`session.getDocument` 绕过工具直接改 POI | 不强求各入口通知；使用时按当前批次对象身份核对（目标移动/删除/换对象/换格即拒绝） |

**底层 Java 位置入口（兼容保留）**：`MarkdownView.render(Document, int)` 仍输出 `<!-- pN -->`/`<!-- tN -->` 位置编号，`PatchEngine.apply(Document, List<Object>, StyleProfile, boolean)` 仍按位置编号 `pN`/`tN` 解析——二者供**单次调用内自己保证新鲜**的 Java 代码使用，保留原有测试。**禁止**把底层 `render` 出的裸 `pN` 喂给 `CompilerTools.editDocument`（严格入口必拒 `invalid_ref`），也禁止对带 `@` 后缀的锚点走旧入口剥后缀。工具注册路径与 Java 直接调用 `CompilerTools.readDocument`/`editDocument` 都走同一严格契约。

#### 批次失败恢复与本轮保存事实（第三期）

`DocxToolkit.compiler`（`CompilerTools`）的三个写工具（`create_document`、`edit_document`、`fill_template`）对工具调用与 Java 直接调用同一方法提供会话级保护，**不新增工具参数或事务开关**，编译器模式仍为 8 入口（7 普通工具 + 1 只读复审），full 模式仍为 58 入口。

- **边界（哪些路径受保护、哪些保持原边界）**：会话保护只在 `CompilerTools` 层提供，通过把备用/候选 `Document` 换进会话 Map 实现。底层 `PatchEngine.apply`、`PatchEngine.applyFromRead` 六参入口（内部传 `beforeExecute=null`）以及 `TemplateFiller.fill` 直接调用、旧 full 面逐项细粒度工具、调用方直接改 POI `raw()` 都**没有**替换会话树的能力——它们的原有预检仍保证可预见错误零写入，但执行期不可预见的异常仍可能在原树上留下部分写入（本文及历史设计中的旧「可能部分写入」表述仅适用于这些无会话保护的底层路径）。进程崩溃、`OutOfMemoryError` 等 JVM 致命错误、并发外部写入也不在恢复承诺内。
- **一次预检，只在即将写入时备份**：`PatchEngine` 先一次性规划全部 op + `checkReplyConflicts` 预检；`dry_run=true` 或任一预检失败直接返回（**0 次备份、0 次执行**，`author` 空白判断已与 core 的 `isBlank()` 对齐，全角空格 U+3000 也在预检拒绝）。预检通过后、首次业务写入前才经 `beforeExecute` 回调预开备用文档（内存 `save(OutputStream) → Docx.open(InputStream)` 完整包往返，不写磁盘临时文件、不登记新句柄、预开后尽快释放字节数组）。正式 `edit_document` 全批成功在**原活树上**工作：`doc.raw()` 不变、代次不变、无关 `RunRef` 仍可解析，只清除位置读取快照并关闭未发布的备用树。`author` 返回值保留 `trim()` 整理行为。
- **成功回执的 `writeApplied`**：`read_document.data` 新增 `generation`；`create_document`/`edit_document` 正式成功与 `fill_template` 成功回执 `data` 均含 `writeApplied`。预演 `writeApplied=false`；正式 `create_document`/`edit_document` 全批成功（含无位置插入、与原值相同样式）为 `true`；`fill_template` 按 `TemplateFiller.FillResult.writeApplied()` 给出——只有确实执行了段落写回（run 创建/赋值/清空）、条件块删段、模板行复制或删行（含空列表删行这种三业务计数为 0 的情况）才为 `true`，纯缺键 warning 无写入时为 `false`（但正式返回成功仍按上表清位置快照）。
- **`SessionTools.compilerWriteCount` 计数规则**（按句柄隔离，计数不依赖 POI 实例；不通过 `@ToolDef` 暴露）：

| 调用结果 | `compilerWriteCount` 增量 | 位置读取快照 |
|---|---:|---|
| `create_document` 完整发布新文档 | +1 | 由换代清除 |
| 正式 `edit_document` 全批成功 | +1 | 清除 |
| `fill_template` 成功且 `writeApplied=true` | +1 | 清除 |
| `fill_template` 成功但只有缺键 warning / 无实际写入 | +0 | 仍清除 |
| 读取、`validate_document`、预览、`dry_run` 预演、预检拒绝 | +0 | 照上表（预演与预检拒绝保留） |
| 执行失败且已恢复（`batch_rolled_back`） | +0（前批成功计数保留） | 清除 |
| 句柄关闭或隔离失效 | 计数移除（`compilerWriteCount` 对该 ID 抛 `IllegalArgumentException`） | 清除 |

**失败回执与阶段（`code` / `data`）**：

| code（`success=false`，均不可无条件重放） | 触发条件与文件/会话状态 | `data` 字段与 message 要点 |
|---|---|---|
| `batch_rolled_back`（`retryable=false`） | 备用就绪后业务执行抛 `RuntimeException`（含执行期的 `PatchException` 也按执行失败处理），已成功换入批前内存基准备用树 | `writeApplied=false`、`docId`、`generation`（只 +1）、`phase`（edit 为 `"execute"`、fill 为 `"fill"`），edit 另含 `opIndex`（从 0 计），fill 无 `opIndex`；message 自含 `op[i]`（edit）、「本批已撤销」「之前成功的修改仍在会话中」与「重新 `read_document`」指引（`slimWriteResult` 只透传 `message`），不再写「可能部分修改」 |
| `backup_failed`（`retryable=true`） | **写包尚未开始**的可确认准备失败，未触碰业务写入，会话与快照仍可安全使用 | `writeApplied=false`、`phase="backup"`、`docId`、当前不变 `generation`；句柄、旧读取快照与前批写入计数保留 |
| `session_invalidated`（`retryable=false`） | 写包已开始后备份序列化或备用重开失败（POI 写包可能已提交部件，无法确认原内存包安全），或恢复换入/关键会话更新失败 | `writeApplied=false`、`phase`（`"backup"` 或 `"recover"`）、`docId`，**不含可用 `generation`**；句柄从 sessions/代次/引用/写入计数中逐项尽力移除并去重关闭本次相关树，后续读、写、`save_docx` 均不能再用旧 ID。message 明确告知未保存修改可能丢失、需重新打开文件，绝不假报已恢复/已回滚 |

`batch_rolled_back` 示例（`read_document` 后可在 `data` 读到相同新代次）：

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

恢复后的寻址规则：`docId` 不变、`generation` 只加 1；旧位置锚点报 `stale_ref`，旧 `expected_generation` 按检查优先级先报 `generation_mismatch`；新 `session.getElementResolver(docId)` 对 SESSION 旧 `RunRef`/段落引用做代次校验（报代次不匹配），`PERSISTENT` 段落引用保持原有按 `w14:paraId` 解析规则；其他句柄完全不受影响。调用方已持有的旧 `Document`/`Paragraph`/`Run`/`raw()` 在恢复后属于已关闭旧树，必须重取。

提交后的质检与回执构造均在写入确认、`writeTracker` 记录和快照清理之后：`qualityPostCondition` 仍为非阻断提示；发布/提交后即使回执渲染或旧树关闭异常，也只退回已确认状态的简短结果，绝不把已落内存/已发布的写入改报「编译失败」或普通失败诱导客户端重试。

**迁移说明（Java 调用方升级指南）**：

- **Java 保存**：原来调用 `tk.session.saveDocx(docId, path)` 的代码签名不变，现在默认走原子路径替换——失败改抛/返回 `save_failed`（工具回执）或 `DocxIOException`/`DocxSaveUncertainException`（Java 方法 `tk.session.saveAtomically(docId, Path)`）。若 Java 业务代码原来直接调用 `doc.save(path)` 且希望保留磁盘原件，改用 `doc.saveAtomically(path)`（要求父目录已存在；流式输出仍需保留 `save(OutputStream)` 的流所有权）。捕获顺序必须先 `DocxSaveUncertainException` 后 `DocxIOException`；前者表示目标状态未知，先核对磁盘不要重试或回写旧内存。
- **处理 `batch_rolled_back` / `backup_failed`**：收到 `batch_rolled_back` 后，`docId` 不变、`data.generation` 为原值 +1，但旧 `Document` 实例（`raw()` 对应的 POI 树）已关闭并被备用实例替换。Java 调用方必须丢弃持有的旧 `Document`/`Paragraph`/`Run`/`raw()` 引用，通过 `tk.session.getDocument(docId)` 取当前活文档，通过 `tk.session.getElementResolver(docId)` 取新 resolver，调用 `tk.compiler.readDocument(docId, null)` 重新读取（`data.generation` 与新 `viewId` 一致）后再选择新锚点编辑。SESSION 旧 `RunRef`/段落引用在新 resolver 上会因代次不符被拒绝，`PERSISTENT` 段落引用按 `w14:paraId` 解析（若原段无 paraId 仍是 SESSION ref，需重新 `read_document`/`reference`）。`backup_failed` 则句柄与代次不变、无需重读快照即可重试或重读核对。
- **处理 `session_invalidated`**：旧 `docId` 已从会话移除，`tk.session.getDocument(docId)` 为 `null`，`compilerWriteCount(docId)` 抛 `IllegalArgumentException`，读写保存工具均不可用。不要复用旧 ID 或尝试用内存里残留的旧 `Document` 覆盖磁盘文件；从用户确认过的磁盘文件重新 `openDocx` 获取新句柄，并明确告知用户此前未落盘修改可能已丢失。
- **safe 保存的文件系统限制**：`saveAtomically` / `save_docx` 需要本地支持 `ATOMIC_MOVE` 且同目录可写的目录；不支持原子移动、跨文件系统挂载、符号链接目标、只读目标会明确失败并保留原文件，不会自动改回普通覆盖。覆盖会替换 inode（硬链接仍指旧 inode，POSIX 权限位保留）；不承诺断电刷盘持久性或多进程并发写安全。

第一期范围预检不变：`replace_text`/`tracked.delete`/`tracked.replace`/`tracked.set_style` 仍按统一非重叠匹配 + core `Paragraph.validateTextRange` 预检（超链接/图片/域/既有修订按段保守拒绝、`rPrChange`、代理对与批注边界限制），整段批注与普通替换组合规则不变。**但同锚点改文本独占拆批规则更新**：同段多个改文本 op 仍提示拆两次 `edit_document`，且因为第一次正式写入会使旧读取快照失效，**两次写入之间必须重新 `read_document`** 并改用新锚点。

**统一匹配与范围结构预检**：`replace_text`、`tracked.delete`、`tracked.replace`、`tracked.set_style`
都对同一份段落原文从左到右精确（区分大小写、字面匹配）计算全部**非重叠**区间（每次从命中终点继续查找：`aaa` 找 `aa` 只命中 `[0,2)`，结果 `ba` 而非重叠/越界），再按区间从右向左应用。预检对**每个**区间调用 core `Paragraph.validateTextRange` 只读校验：**含超链接、图片、域、既有 `w:ins`/`w:del` 修订标记的段落按段保守拒绝（即使目标在超链接旁）**，目标带 `w:rPrChange` 或跨越批注锚点边界/非纯文本切片节点也拒绝——都在写入前失败，不会先写前序 op 再报错。整段批注标记（`comment.add` 引入的 `commentRangeStart`/`commentRangeEnd` 与零宽 `commentReference` run）与普通替换可正反序同批组合；`set_style` 与普通替换也可正反序同批，按操作顺序生效（`set_style` 先执行时新文字继承修改后的当前 run 样式）。

**replace_text 的行内格式**：`text` 与 create_document 正文、table.set_cell 同一内容语言，
支持 `**粗体**`/`*斜体*`/`` `代码` ``/`<u>下划线</u>`（未闭合标记原样保留字面）。给既有文字加粗 = 身份替换
`find=逾期率 text=**逾期率**`；加下划线同理 `text=<u>逾期率</u>`。所有非重叠命中统一走 core
`Paragraph.replaceRange` **局部写回**：纯文本（无标记）调字符串重载（单 run 命中原位改文字；跨 run 返回新文字 run，均保留前后缀与段落属性）；带格式调 `List<String>` 重载为每个片段单独建 run 再逐片叠加格式——**不再整段重建、不再产生「跨 run 丢格式」warning**。每处新文字继承**该处命中起点 run 的完整 `rPr`**（含 eastAsia 槽），前缀用首 run 样式、后缀保留末个源 run 样式；范围外独立 run 的底层 `XWPFRun` 身份不变（`RunRef` 仍可解析读写），`warnings` 与 `applied/changed` 语义不变（`applied` 按 op 计，`changed` 按锚点记一次）。

**tracked.\*（修订模式）**：产出 Word 可审阅的 ins/del 修订（`author` 必传）。`tracked.replace`
是**最小 diff**——只 del「find」命中范围、ins 紧随其后（core `Paragraph.replaceTrackedRange`），
不是整段重建。`find` 按上述非重叠规则全部命中统一处理，执行时按预检数值区间从右向左应用（右侧新产生的 `ins/del` 不会让左侧剩余区间失效）。`tracked.insert` 仍为段末插入、独占锚点，不走 `find`。`tracked.insert`/`tracked.replace` 的 `text`
支持行内标记（`**粗**`/`*斜*`/`` `代码` ``/`<u>下划线</u>`，与 replace_text 同一内容语言）：多 span 生成
**同一 `<w:ins>` 内的多 run**（读侧仍一条 INS、文本拼接），每个 run 继承被替换范围首
run 的 rPr 再按 span 叠加格式。已知语义边界（**live/reopen 不同**，2026-10-30 实证修正）：
del 文本（delText）**永不**进入 `text()`；ins 文本在 **live 对象**（agent 会话内的
`read_document`）不可见，但 **save+reopen 后**会进入 `text()`（POI `getText()` 按 iruns
走，reopen 时 iruns 重建自 XML）——eval 读落盘文档按 reopen 口径。两种状态下 `runs()`
均不暴露 ins 内 run（run 级工具够不着，样式只能经创作 op 内部完成）——读修订用
`trackedChanges()`。

**tracked.set_style（格式变更修订）**：对既有文字的**格式变更本身算修订**（rPrChange 属性
修订，区别于 tracked.replace 的 del+ins 文本修订）。`find` 定位段内既有文字（精确子串，
多处命中全部处理）；`bold`/`italic` 三态显式设置——`true` 设置、`false` 取消
（`w:val="off"`）、缺省不动，**至少给一个**；`author` 必传。命中片段与邻文同 run 时按
`copyRun` 外科拆分（与 replace_text 同技法）后对目标 run 走两步式
`commitStyleAsTracked`：拆分后快照 → 改格式 → 提交，旧值树进 `<w:rPrChange>`（accept
保留新格式 / reject 还原旧格式）。段落 `text()` 不变；拆 run 重建段落结构，**参与**同锚点
改文本独占。读侧三处可见：`read_document` 文档尾 `<!-- 修订#N: RPR_CHANGE author=… 属
性=RUN_PROPERTIES 新[b] 旧[] -->` 元数据行、view REVISION 详情的 property 摘要、outline
recent[] 的 bold/italic 取证。已知边界：属性摘要只记属性名不记方向（「取消加粗」的新摘要
同为 `[b]`），方向以 run 实际格式呈现为准。

**footer.set_page_number**：页脚**追加**页码段落（不触碰正文），`format` 支持 `{page}`/`{pages}`
占位符（PAGE/NUMPAGES 域）。域带**缓存结果** "1"（五 run 形态：begin/instr/separate/result/end）
——POI/文本抽取器能读到「第 1 页」，Word/WPS 打开时按当前文档重算。严格入口**省略 `anchor`**
（误带非空 `anchor` 报 `invalid_argument`），可不先读就调用、不占段落锚点；但它正式执行成功同样
属于「写入」，会清除当前句柄旧位置锚点。

**header.set_text（页眉写文本）**：页眉**追加**一个文本段落（不触碰正文），`text` 必填非空，
支持行内标记（`**粗体**`/`*斜体*`/`` `代码` ``/`<u>下划线</u>`，与 replace_text 同一内容语言）。写默认
section 的默认页眉（core `ensureHeader`，不存在则创建）；重复调用追加新段、**不替换**
既有页眉内容（替换语义留 future）。与页脚 op 同型：严格入口省略 `anchor`（误带非空 `anchor` 报
`invalid_argument`）、可与正文 op 同批，但正式成功后同样清除旧位置快照。
读侧 `read_document` 以 `<!-- 页眉: … -->` 元数据行呈现（页脚行之前，存在且非空才输出）。

**comment.add（批注）**：给锚点段落加**整段范围**批注（core `Paragraph.addComment`），
`anchor` 为完整段落锚点，`text`/`author` 必传（`author` 是 Word 批注窗格显示的作者名）。批注不改
段落文本，不受同锚点改文本独占约束（可与 `replace_text` 同批作用于同段；正式写入成功后仍须
重读再做下一批位置编辑）。读侧三处可见：`read_document` 的
`<!-- 批注 pN@16位hex #id [作者]: 内容 -->` 元数据行（标题段落同样输出）、view 层段落详情
`comments` 数组（core `Paragraph.comments()` 映射）与 outline 批注概览。

**comment.reply（批注回复）**：回复一条**既有根批注**（core `Comments.reply`），
`comment_id`/`text`/`author` 必传——`comment_id` 就是 `read_document` 批注行里的 `#N`
（兼容 `"3"` 和 `"#3"`）。回复挂在批注上而不是段落上，因此**省略 `anchor`**、不占段落
锚点（误带非空 `anchor` 报 `invalid_argument`；`comment_id` 与 `anchor` 分开校验），
可与正文 op 同批；同样不改正文，不受同锚点改文本独占约束。

compiler 预检（零写入，`dry_run=true` 与正式一致）在原有「`comment_id` 归一化后为空、批注不存在、
目标是**一条回复**（只回根批注，会提示根批注 ID）」之外新增两类检查：

1. **父锚点结构校验**：调用 core `Comments.validateReplyTarget`（与 `Comments.reply` 共用定位器）。
   父条目在 `comments.xml` 不唯一、正文起点/终点/引用缺失或重复、跨段、非同一 `w:p` 直接子节点、
   顺序颠倒、引用 run 混入文字/图形/嵌套 run 或旧的嵌套层级结构，均以 `invalid_argument` 整批拒绝，
   消息含 `op[i]`、`#id` 与原因；拒绝路径**零副作用**（不改父属性、不补父 `paraId`、不建部件/关系）。
2. **同批破坏父位置冲突（与操作顺序无关，整批规划后统一检查）**：
   - 同批 `delete` 的目标段包含该父批注起点（父 `commentRangeStart` 在该段）→ **两种顺序都拒绝**。
   - 同批 `table.set_cell` 目标单元格已有首段包含该父批注起点（纯文本或富文本 set_cell）→ **两种顺序都拒绝**。
   - 冲突消息写明两个操作下标、位置与父批注 ID。
   - **允许同批**：同根多回复（多个 `comment.reply` 回同一根批注）、与其他段的 `delete`/`table.set_cell`、
     同一单元格非首段批注的回复（首段不含父起点）、以及父锚点保留且符合第一期范围规则的 `replace_text`
     普通范围替换（执行时再定位父锚点）。

读侧写读同批：回复行在 `#id` 之后、`[作者]` 之前多一段 `回复#父id`，父行在前、回复行紧随；
正文里新回复锚点是同段 `w:p` 的**直接子节点兄弟**（子 start 紧跟父 start，子 end 与独立 `w:r`
引用 run 依次紧跟父引用 run），不再嵌套：

```markdown
<!-- 批注 p1@7cd41a036b29e50f #3 [审查员]: 请核实该预算金额的数据来源。 -->
<!-- 批注 p1@7cd41a036b29e50f #4 回复#3 [复核员]: 同意，请补充上季度数据。 -->
```

边界区分（core Java 与编译器 op 不同）：
- **编译器 `comment.reply` op**：只允许回复根批注。它按 `comment_id` 查询批注，因此只要已知 `comment_id`，
  **表格单元格内段落的根批注同样可以回复**（并同样受上述同批 `table.set_cell` 首段冲突限制）。不在 compiler
  读侧观测通道内的是**单元格内段落的批注元数据行**：`MarkdownView` 只为顶层正文段落输出批注行，单元格批注
  不会出现在 `read_document` 的 `<!-- 批注 … -->` 注释里，需通过其它只读途径先取得其 `comment_id`。
  正式回复成功也清除位置快照。
- **Java core `Comments.reply` / `validateReplyTarget`**：支持正文段落与表格单元格内段落、支持多级回复
  （回复子批注 `B→A` 等，`parentId`/`paraIdParent` 指向直接父批注）；父锚点损坏的历史文档仍可用
  `list()`/`get(id)` 容错读取，但对其写回复会被提前拒绝。
- 同段多条根批注仍按 XML 出现序读取（`addComment` 的 start 插段首，可能是 LIFO）。

**fill_template（模板填充）** 以当前文档为模板。支持正文和表格单元格，不处理页眉页脚、跨段字段或嵌套区段。成功返回后旧位置快照失效，即使零命中也要重新 `read_document` 才能继续按位置编辑。

- `{{key}}` 可跨多个 run。按原文倒序局部写入，继承字段起点的字符样式，保留前后文字和格式。空字符串仅删除字段，`0` 和 `false` 照常写入。新值按字面写入，当次不再解析。缺键或 `null` 只保留该字段。遇超链接、域、段落或所属单元格及行的修订，整段保留并提示调整模板。
- 正文条件块的 `{{#key}}` 和 `{{/key}}` 各占一段。缺失、`null`、`false`、空列表和空白串会删除整个块，其他值保留内容。普通、独占整段且配对的标记段会删除。若配对的标记段含链接、批注、修订、分节属性或与 XML 内容不符，整块保留并告警。
- 表格行使用一个 `{{#items}}`，可在同一行加同键的 `{{/items}}`。标记可独占一格。完整列表按顺序展开，副本清除标记并保留单元格和行样式。`{{field}}` 先取元素字段，未提供才回退外层，显式 `null` 不回退。标量元素用 `{{.}}`。
- 缺列表、类型不符或任一元素缺必需值时，**整条模板行保留**。标记冲突、批注、纵向合并等不安全结构也会保留整行。若接受修订后内存读到的段落与 XML 不一致，先保存重开再重试。明确的空列表会删除通过结构检查的源行，即使三个业务计数全为零，`writeApplied` 仍为 `true`。

例如模板行 `{{#items}}{{name}} | {{qty}}` 收到 `{"items":"待确认","name":"外层"}` 时仍可保存重开。补交 `{"items":[{"name":"甲","qty":1},{"name":"乙","qty":2}]}` 后得到“甲 1”和“乙 2”。重试只处理仍在文档中的标记，已填好的字段和已展开的行不会自动更新。

`data.warnings` 最多列出 50 条，表、行、段和元素下标从 0 开始，位置以处理时为准。`message` 保留首条需处理的提示，Java 侧可用 `FillResult.retryHint()` 读取。纯告警不触发保存。执行异常由工具按批次恢复，直接调用 `TemplateFiller.fill` 的 Java 代码自行管理异常和备份。

**render_preview（渲染预览）**：当前文档 → LibreOffice headless → PDF 或 PNG（首页）。只读
（不改文档、不置 dirty），产物落临时目录。soffice 路径经环境变量 `NONDOCX_SOFFICE`（默认
`soffice`）；每次调用用独立 user profile 规避 LibreOffice 实例锁；超时 60s。结构检查看不见的
视觉缺陷（分页/溢出/表格断行）靠它。

**质量 post-condition**：`create_document`/`edit_document`/`fill_template` 的成功结果自动附带
10 项质量检查反馈（失败项 `qualityIssues` + message 摘要）——写完即见质量信号，无需单独
`validate_document`（后者保留给全量编号报告）。非阻塞；`toc` 建议项不进反馈（防恒定噪音）；
摘要标注「提示性」，seed 未排版段落的 cjk-indent 类警告无需模型主动修复。

**位置约定**：本组在 `DocxToolkit.scanAll` 里（能力清单第 9 组，EXPERIMENTAL 级），但
**默认不进 demo/eval 的 full 工具面**——是否成为默认面由评测数据决定（见 doc 11 §P1/P2）。

---

## 5. 稳定寻址与批量调用

### 5.1 稳定语义引用（P0-01）

toolkit 现在用强类型 ref 表达元素身份：`ParagraphRef`、`RunRef`、`TableRef`、`CellRef`、
`HeaderFooterRef`、`RevisionRef`。规范化字符串只用于工具 payload、日志和传输；内部由
`ElementRefs.parse(...)` 统一解析，不把位置索引当身份。

> **与 compiler 完整锚点的区别**：`CompilerTools` 的 `pN@<16hex>`/`tN@<16hex>` 是「本次读取签发、按预批次位置 + `raw()` 对象身份核对、写入后即失效」的短期读取快照锚点（见 §4 `CompilerTools`），不是可跨写入漂移的长期 ref；底层 `MarkdownView.render`/`PatchEngine.apply` 的 `pN`/`tN` 又是单次调用内的位置编号。三者适用边界不同，不要混用。

- **SESSION**：只在当前 `sessionGeneration` 内有效。close/reopen 后解析旧 ref 返回
  `generation_mismatch`。
- **PERSISTENT**：第一版支持“原本已有 `w14:paraId`”的正文段落。save/reopen 后仍可按 paraId
  定位；纯读取和签发 ref 不会自动补写 paraId。
- **位置变化不漂移**：在目标前插入段落后，旧 ref 仍解析到原对象。
- **删除明确失效**：段落、run、表格、单元格或修订被删除后，旧 ref 返回
  `element_removed`，不会返回已脱离文档树的旧 wrapper。
- **双入口校验**：ref 与旧索引/坐标同时提供时必须指向同一元素，否则返回
  `stale_ref` 并拒绝写入。

旧索引暂时保留兼容，但新调用方应保存读操作返回的 canonical ref，并在后续 plan/review/commit
持续复用。索引只用于显示和迁移期兼容，不再承担稳定身份。

```json
replace_run_text({
  "doc_id": "doc-1",
  "edits": [
    {"ref": "doc:.../run:session:r-3", "text": "新文本"}
  ]
})
```

稳定错误码包括：`stale_ref`、`element_removed`、`generation_mismatch`、
`document_mismatch`、`ref_type_mismatch`、`invalid_ref`。

### 5.2 单次 vs 批量调用（v2 升级）

核心工具支持**一次操作多个目标**。单次调用时传长度 1 的数组即可，调用方不用区分两套 API。

**批量示例**（一次改三个 run）：

```json
replace_run_text({
  "doc_id": "d1",
  "edits": [
    {"paragraph_index": 0, "run_index": 0, "text": "新文本1"},
    {"paragraph_index": 0, "run_index": 2, "text": "新文本2"},
    {"paragraph_index": 1, "run_index": 0, "text": "新文本3"}
  ]
})
```


跨 run 精确删除示例：

```json
 delete_run_tracked({
  "doc_id": "d1",
  "author": "甲",
  "edits": [{
    "paragraph_index": 0,
    "target_text": "言简意赅地说明通过本文件要达到的期望目标。"
  }]
})
```

重复文本时显式指定 `"occurrence": 1`；未指定且命中多次会返回歧义错误，不会修改文档。

- **部分失败不中断**：批量操作中某条失败不影响其它条，返回每条的成功/失败明细
- **同段删/换多个 run 不索引漂移**：旧 `delete_run_tracked` run 模式自动去重；跨 run 文本模式按段落精确文本定位，重复目标必须显式指定 occurrence
- **减少 LLM 往返**：要同时改/读多处时优先用批量

> 这套批量能力是 toolkit 相对于直接用 core 活对象 API 的主要价值之一 —— LLM 一轮思考能处理多个目标，不必为每个 run 单独发起一次工具调用。

---

## 6. 两套工作方式：直接编辑 vs 修订模式

`DocxAgentExample` 的 SYSTEM_PROMPT 把 Agent 工作方式显式分成两套：

| | 直接编辑 | 修订模式（tracked changes） |
|---|---|---|
| 工具 | `replace_run_text` / `replace_table_cell_run_text` / `update_*` | `insert_tracked_run` / `replace_run_tracked` / `delete_run_tracked` / `mark_*` |
| 效果 | 改动立即生效、不留痕 | 改动以修订标记写入，可审阅后定稿 |
| 适用 | 用户要「直接改好」 | 用户要审阅改动、可选接受/拒绝 |

Agent 按用户意图选择。配合 `search_text` 先定位再改，能显著降低 LLM 越界率（避免逐段 `read_paragraph` 盲读）。

---

## 7. 非 Agent 用法（直接持有字段）

测试或非 Agent 场景可直接调工具方法：

```java
DocxToolkit tk = new DocxToolkit();
String docId = tk.session.openDocx("/path/to/a.docx");
System.out.println(tk.body.readParagraph(docId, List.of(0)));  // 读第 0 段
System.out.println(tk.trackedChangeQuery.listTrackedChanges(docId));  // 枚举修订
tk.session.closeDocx(docId);
```

工具方法的 Java 签名就是带 `@ToolDef` 注解的 public 方法，参数对应工具 schema 的字段。

---

## 8. Maven 坐标

```xml
<dependency>
  <groupId>io.github.nondirectional</groupId>
  <artifactId>nondocx-toolkit</artifactId>
  <version>0.1.0</version>
</dependency>
```

Maven 默认传递引入 `nondocx-core` 和 Agent 框架 `io.github.nondirectional:chain`。使用工具注册或结果编解码时请保留默认依赖。

### 直接调用编译器

[纯 Java 报价单示例](../nondocx-examples/src/main/java/io/github/nondirectional/docx/examples/CompilerExample.java)不需要模型密钥。报价和备注都含有“原价”，程序按完整段落文本选中唯一目标，只把报价改为“含税价 100 元”。备注保持原样。

1. 用 `MarkdownView.renderForEdit` 读取文档，从返回的快照中取出完整锚点。视图截断或匹配不唯一时停止编辑，扩大读取范围或重新选择目标。
2. 用 `PatchEngine.applyFromRead` 预演。若文档、快照和代次均未变化，可用相同参数把 `dryRun` 改为 `false` 正式写入。调用方负责保管最新快照，写入或换文档后应丢弃旧快照，下次编辑前重读。
3. 预检失败不会写入。直接调用时，执行中途失败可能已写入部分内容。示例会丢弃工作文档，业务程序可预先保留副本。工具层的批次恢复由 `CompilerTools` 管理。

在仓库根目录执行隔离检查和示例。

```bash
mvn -B -ntp verify && bash scripts/check-compiler-boundary.sh
```

脚本先单独编译编译器源码和两个共享类型，再使用本次构建的 core、toolkit 主 JAR 和 core 的运行依赖重开报价单。该验证只覆盖示例调用链，不保证排除 `chain` 后所有工具都能运行。

---

## 9. Agent + SubAgent

toolkit 提供共享会话的文档工具；调用方决定 Agent 拓扑。推荐把只读工具给主 Agent，把写入工具给无状态 SubAgent，并由主 Agent 的工具调用触发实施。

```text
主 Agent（view_*）
  └─ invoke_subagent(task)
       └─ SubAgent（读、写、质量检查、受限保存）
            └─ DocxToolkit -> nondocx-core -> Apache POI
```

SubAgent 应只获得当前文档的句柄和受限保存工具，不能打开、关闭或切换任意路径文档。保存前由应用层运行质量检查：错误阻止保存，警告随结果返回。失败或取消时，应用层重开磁盘文档，丢弃未保存的内存修改。

---

## 10. 可运行示例

| 示例 | 演示 |
|---|---|
| [`StableSemanticReferenceExample.java`](../nondocx-examples/src/main/java/io/github/nondirectional/docx/examples/StableSemanticReferenceExample.java) | P0-01：前插不漂移、删除 `element_removed`、SESSION 跨代失效、PERSISTENT reopen 后仍命中 |
| [`DocxAgentExample.java`](../nondocx-examples/src/main/java/io/github/nondirectional/docx/examples/agent/DocxAgentExample.java) | LLM 直连工具的两段流程：读结构 → 执行编辑（直接编辑 + 修订模式） |
| [`InteractiveDocxAgentExample.java`](../nondocx-examples/src/main/java/io/github/nondirectional/docx/examples/agent/InteractiveDocxAgentExample.java) | LLM 交互式对话，不限迭代次数 |

`DocxAgentExample` / `InteractiveDocxAgentExample` 需 `DASHSCOPE_API_KEY` 环境变量。

稳定语义引用示例无需 API key：

```bash
rtk mvn -q -pl nondocx-examples -am -DskipTests install
rtk mvn -q -pl nondocx-examples \
  -Dexec.mainClass=io.github.nondirectional.docx.examples.StableSemanticReferenceExample exec:java
```

---

## 下一步

- 想知道 Agent 调工具时 docx 失败怎么呈现给 LLM → [08 · 异常与 raw 领地](./08-exceptions-and-raw.md)
- 想了解工具背后的修订语义 → [05 · tracked changes 教程](./05-tracked-changes/README.md)
- 查具体方法 → [03 · API 速查](./03-api-reference.md)
