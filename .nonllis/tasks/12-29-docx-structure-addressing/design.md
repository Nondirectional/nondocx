# 第二期技术设计 · 编辑目标、比较顺序与批注回复

[PRD](prd.md) · [复现脚本及当前输出](research/baseline.md) · [第一期设计](../archive/2026-12/12-29-docx-edit-fidelity/design.md)

当前为实施前草案。适用于 `main@6f2cfc5` 后的工作区，保持 Java 11、POI 5.2.5 和现有 Maven 模块边界。下文“读取快照”只保存定位需要的对象引用。“批次快照”指 `PatchEngine.Snapshot` 在一次调用开始时收集的段落和表格。两者都不复制整份文档。

| 用户场景 | 本期固定的依据 | 依据失效时 |
|---|---|---|
| Agent 读乙，随后删除乙 | 本次读取签发的完整锚点和目标的 POI 对象身份 | 整批拒绝，重读后重新选目标 |
| 比较两版合同时插入两条条款 | 本次差异区间右边界的原段落，或文末 | 内部定位异常明确失败，避免错位追加 |
| 审阅者回复批注 | 同一段内唯一且有序的父起点、终点、引用 run | 既有批注仍可读，写回复前报告结构问题 |

<a id="contract"></a>

## 1. 工具协议与迁移

### 1.1 一次读取，一组可回传的锚点

保留 `read_document(doc_id, max_chars?)` 和 `edit_document(doc_id, ops, dry_run?, style_profile?, expected_generation?)`。此处 `?` 代表可省略。读结果仍有 `docId / markdown / paragraphCount / tableCount / truncated`。段、表各自从 0 编号，限定为当前正文视图中的顶层元素。示意读取结果如下。

```text
甲 <!-- p0@7cd41a036b29e50f -->
乙 <!-- p1@7cd41a036b29e50f -->
<!-- 批注 p1@7cd41a036b29e50f #3 [审阅者]: 需核对 -->
| 项目 | 金额 |
|---|---|
| 服务费 | 100 |
<!-- t0@7cd41a036b29e50f -->
```

位置字段 `ops[].anchor` 仍为字符串。语法为 `[pt](0|[1-9][0-9]*)@[0-9a-f]{16}`，去两端空白后全串匹配。直接按完整字符串查表，禁止截出数字回退、补全标识、接受前导零别名或从正文推导锚点。读取标识使用实例间独立的 8 字节随机值编码为小写十六进制，每次成功读取换新，至少排除与当前值相同的结果。它用于区分读取，不能代替访问控制。编号和标识均不写回 DOCX。

| 操作 | 寻址规则 |
|---|---|
| `insert` 的 `before/after`、`delete`、`replace_text`、`set_style`、`tracked.insert/delete/replace/set_style`、`comment.add` | 完整段落锚点 |
| `table.set_cell`、`table.add_row` | 完整表格锚点。`set_cell` 另校验从 0 起的行列及原格身份 |
| `insert` 的 `start/end`（省略位置为 `end`）、`footer.set_page_number`、`header.set_text` | 可以不先读取，省略 `anchor` |
| `comment.reply` | 仍按 `comment_id` 查询既有根批注，兼容 `"3"` 和 `"#3"`，不占位置锚点。数字 ID 只在当前文档内解释，不提供跨文档保护 |

严格入口的无位置操作若额外提供非空 `anchor`，以 `invalid_argument` 提醒移除冗余字段或明确 `before/after`，防止漏传位置导致意外追加。`comment_id` 与 `anchor` 分开校验。`expected_generation` 仍可选，传对代次也不能跳过读取校验。

### 1.2 调用顺序

1. 用 `read_document` 查到目标，复制完整标记内部的值。若被截断且目标没有完整标记，调大 `max_chars` 重读，按新结果重新选择所有位置。
2. 先提交下列预演。`planned` 应保留完整的输入锚点。预演通过后直接将 `dry_run` 设为 `false` 提交同一份 ops。两次调用之间若重新读取，须改用最新一组锚点。

```json
{
  "doc_id": "doc-1",
  "dry_run": true,
  "ops": [
    {"op": "insert", "position": "start", "block": "丙"},
    {"op": "replace_text", "anchor": "p1@7cd41a036b29e50f", "find": "乙", "text": "乙方"},
    {"op": "table.set_cell", "anchor": "t0@7cd41a036b29e50f", "row": 1, "col": 1, "text": "120"}
  ]
}
```

3. 正式成功后得到“丙、甲、乙方”，服务费为 120。`applied=3`。沿用现有 `changed` 规则，无位置插入不计锚点，两项历史回执为上述 `p1@…` 和 `t0@…`。不要将回执当成下一批可编辑列表。
4. 若还要删除乙方，重新读取并确认其新标记，如 `p2@139bdcf42ec86075`。复用旧 `p1@7cd41a036b29e50f` 会在写入前失败。程序可重读后重新规划，禁止自动将旧目标的序号拼上新标识或重放失败批次。

### 1.3 兼容边界与选择理由

- 工具注册路径和 Java 直接调用 `CompilerTools.readDocument/editDocument` 遵循同一严格契约。主动接受实验性接口的行为变更。旧业务代码从“自行拼 `p1`”迁移到“读返回的 `data.markdown`，按目标复制完整锚点”。参数数量、返回包装、质量提示、工具数不变。
- 保留 `MarkdownView.render(Document,int)` 和 `PatchEngine.apply(Document,List<Object>,StyleProfile,boolean)` 的位置语义和原有测试。底层 Java 代码每次对当前文档使用 `pN/tN`，不存储历史读取。禁止将带标识的值交给旧入口剥后缀。推荐多轮调用者使用 `CompilerTools`。
- `generation` 描述文档实例替换。同实例修改不会递增它，详见 `ToolkitToolContext.java:220–248`。单独增加可省略的版本参数仍会放过旧客户端。把读取标识放回原 `anchor` 能避免混用不同读取的 ID，代价是每个可见锚点多 17 个字符、再次读取需要重选。
- 长期 `ElementResolver` 适合已有细粒度引用。它可能优先使用 `w14:paraId`，保留已登记的对象，见 `ref/ElementResolver.java:28–62,100–108`。本期无跨重开复用要求，采用每文档只记一次读取的方案，保留原 resolver 的行为。

## 2. 读取快照与预检

### 2.1 组件和数据流

建议增加 `toolkit.ref.ReadSnapshot`，由与会话共享的 `ReferenceContext` 按 `docId` 保管。编译器通过独立的严格入口使用快照。下列为实现约定，内部类型名可随包规范调整。

```text
CompilerTools.readDocument
  → MarkdownView.renderForEdit(doc, maxChars, builder)
  → 构造成功响应后发布 ReadSnapshot
CompilerTools.editDocument
  → 原有 docId、expected_generation、profile 校验
  → PatchEngine.applyFromRead(doc, ops, profile, dryRun, 当前读取上下文)
  → 共用 planOp → 批内冲突检查 → dryRun 返回或执行
```

| 快照字段 | 约束 |
|---|---|
| `docId, generation, documentIdentity, viewId` | 绑定句柄、当时的代次、`document.raw()` 和读取标识。只查当前会话该句柄，禁止跨句柄搜索或静态全局表 |
| `paragraphs` | 完整已输出标记 → 该次段落序号、`paragraph.raw()` 身份 |
| `tables` | 完整已输出标记 → 当时的表序号、`table.raw()`、投影中实际存在的行列坐标及其 `cell.raw()` 身份。空表可登记标记，保留原操作的空表校验 |

所有字段在发布后只读，容器用不可变副本。记录对象身份时保留引用并用 `==` 比较，禁止按文本、内容相等、`identityHashCode` 或 paraId 猜测。不要保留打开的游标、源 Markdown 或历史快照。每个文档额外常驻空间随本次显示的段、表及格数增长。现有工具假设同一会话串行调用，本期不提供多线程隔离。

### 2.2 签发与截断

`MarkdownView.java:74–112,170–210,264–296` 的现有渲染逻辑共用一个锚点格式化入口。严格模式下正文、标题、列表、空段、批注元数据、空表及表尾使用同一读取标识。保留原有页眉、页脚、修订提示，以及 `MarkdownParser` 剥离注释的能力。

1. 生成真正的段尾或表尾注释时记录其起止偏移和目标。批注行只复述所在段的锚点，不另行登记。禁止对最终字符串用正则发现“可写对象”，文档正文可能恰好含类似标记。
2. 用实际输出预算决定最终截断位置，默认 6000，非正参数沿用默认值。仍优先按行截断，硬切落在生成的标记内时退到标记前，避开半个代理对。保留 `truncated` 和截断提示，提示调大 `max_chars`。页眉、页脚与修订追加后也检查严格视图预算。沿用原有截断提示可额外占用字符的约定。
3. 只发布结束偏移未超过最终切点的完整标记。已展示段尾而批注行被截掉时，段落仍有效。表只有部分行且无表尾时，不可对表发起定位编辑。计数沿用既有遍历口径，不能据此补造标记。参差行只登记实际渲染的真实格，补白格和未投影的额外列均不可写。
4. 生成响应失败沿用先前成功读取。截短的成功响应即使没有任何锚点也替换旧快照。

### 2.3 失效规则

| 事件 | 当前句柄读取快照 | 对其他状态的影响 |
|---|---|---|
| 再次成功 `read_document` | 替换，哪怕内容和上限相同 | 其他句柄不变，不更改 DOCX |
| 合法预演、已知预检拒绝、读取失败、`validate_document`、预览、保存 | 保留 | 拒绝不得消耗本来有效的快照，仍须在下次调用时校验身份 |
| 正式 `edit_document` 或 `fill_template` 成功，包括无位置写入、零命中填充 | 清除 | 不增加代次，不清除细粒度引用 |
| 写入阶段意外异常，可能部分写入 | 清除 | 保留现有部分修改警告，禁止声称已回滚 |
| 成功 `create_document`、`reopen` 或 `close_docx` | 由 `ReferenceContext.invalidate(docId)` 一并释放 | 保留现有代次和 resolver 生命周期。替换前构造失败保留旧文档和快照 |
| full 模式、`session.getDocument` 或其他同实例写入 | 不强求每个入口发通知，使用时校验当前对象 | 目标移动、删除、被替换或表格目标格变化时拒绝。对象未变的纯文字变化依赖现有 `find` 等规则 |

`ReferenceContext` 的快照存储与 `current` resolver 分离。不要把清除单次读取实现为使现存 `RunRef` 全部失效。不会把同一对象文字变化识别为并发冲突，也不保证绕过 POI 缓存直接改 CT 树后仍可寻址。

### 2.4 严格解析与错误

沿用 `PatchEngine.java:147–176` 的两阶段处理。一次建立调用前的 `Snapshot`。严格入口即使当前没有读取记录也始终按严格规则处理位置操作，禁止空快照隐式切换为旧入口。

1. 按操作顺序识别是否消费段或表锚点。`requireParagraph/requireTable` 先核格式、类型、当前读取归属和可见集合，再用读取时的序号取批次快照中的当前位置。`raw()` 与记录不同或该位置消失即拒绝。即使原对象移动后仍能找到，本期也要求重读。
2. `table.set_cell` 在执行前核对读取时的坐标确实可写、当前行列仍存在，且该位置的 `cell.raw()` 未变。读时就越界属于参数错误，读后消失或换格属于过期。`table.add_row` 只验证目标表及原来的列数等业务条件。批内不得借新增行或段构造未读锚点。
3. 计划保存批前的活对象，执行中继续按原对象求位置，禁止在每条操作前按变化后的段号重新解析。`deleted`、`textClaims` 与回执使用同一规范化完整键。保留第一期的单批语义，`op[i]` 从 0 起。不要原地修改 `coerceList` 返回的原始 List/Map，也不要对 `find/text/block`、作者或回执做全局字符串替换。
4. 先规划整批，再检查第 4 节的回复冲突，最后才分预演和执行。错误码通过类型或结构化字段传出，例如给现有 `final PatchException` 增加可选原因枚举，旧构造器默认普通参数错误。禁止解析中文消息决定错误码。捕获可预见错误的范围止于预检。

| 条件 | 对外 code | 处理 |
|---|---|---|
| 句柄不存在，或显式代次错误 | `document_closed` 或 `generation_mismatch` | 沿用当前工具检查优先级，早于锚点检查 |
| 缺必填锚点、未知操作、读时坐标越界、普通业务预检、回复结构冲突 | `invalid_argument` | 指出字段或具体原因，保留原可见提示 |
| 裸 ID、格式错误、标识正确但编号未展示或被截断 | `invalid_ref` | 指示复制完整已展示标记，必要时增加读取上限 |
| 段操作传表或相反 | `ref_type_mismatch` | 给出预期类型 |
| 正确格式的标记无当前快照、来自旧读或其他文档、代次或对象已改变 | `stale_ref` | 拒绝整批，提示重读重选。无需维护跨文档历史反查 |

失败消息须能独立解释问题，例如 `op[1] 锚点 p1@7cd41a036b29e50f 已失效，整批拒绝，文档未被修改。请重新 read_document 并按内容选择新锚点。` 只在预检拒绝时承诺文档未被修改。`AgentBridge.slimWriteResult` 只保留 `message`，所以恢复办法需出现在这里。demo 和 eval 继续遵循工具失败后停止说明的规则，下一次规划再重读，避免盲目重试。

## 3. 连续插段的比较算法

### 3.1 每个差异区间只定位一次

`Docx.compare` 克隆旧文档，`DocumentCompareSupport.apply` 对两侧纯文本段落做最长公共子序列对齐，从右向左处理相邻锚点之间的差异。原实现对多次新增都用同一个旧段号重新查结果文档。第一次新增已占了这个段号，第二段就会插到第一段之前。文末也会在第一次追加后误入按段号插入的路径。

保留现有对齐、配对、删除和段内 diff，只改新增部分。建议在 `applySegment` 内按以下步骤处理。

1. 若 `newCount <= common`，不需要插入。否则在本区间首次改变结果文档之前，用 `nextOldAnchorIndex == oldParagraphs.size()` 判断文末哨兵。整个区间沿用这个判断。
2. 非文末时，从 **result** 取原后继段的 `raw()`。旧文档与结果文档是两份不同的 POI 树。沿结果正文按段落和表格计数，以对象身份定位后继，算出 `Document.insertParagraph` 所需的建模正文下标。可一次遍历 `result.raw().getBodyElements()`，只计 `XWPFParagraph` 与 `XWPFTable`，与 `Document.java:80–98,180–203,650–657` 一致。不要用含 SDT 的原始下标直接插入，或按相同段落文字查找。非尾部定位失败沿用 `DocxOperationException`。
3. 按新版从左向右遍历未配对的新增段。沿用 `uniformParagraphStyle` 筛选。每成功插入一个 `w:p`，插入下标加一，下一次仍位于同一个原后继之前。文末始终调用 `result.addParagraph()`。跳过不支持的复杂段不推进下标。受支持的空段占一个位置，仍只给非空文字创建 `w:ins`。
4. 沿用 `copyParagraphProperties`、`addInsertion`、`applyStyle` 和作者传递，保留外层倒序。后面的区间已处理完成，尚未处理的左侧旧段号不受影响。无需反向创建修订或改 LCS。

### 3.2 独立验收

对 `Docx.compare(Path,Path)` 和带作者的重载使用临时文件。先查输出 `document.xml` 的段和表顺序、`w:ins` 文字、作者及既有六种样式，再从同一份输出分别打开两份副本，接受或拒绝、保存、重开。下表 `表` 代表旧文档原有的表格，比较仍只读取新版正文段落。

| 旧正文 | 新版段落 | 接受后实际正文应为 |
|---|---|---|
| 前，后 | 前，甲，乙，后 | 前，甲，乙，后 |
| 后 | 甲，乙，后 | 甲，乙，后 |
| 前，表 | 前，甲，乙 | 前，表，甲，乙 |
| 前，表，后 | 前，甲，乙，后 | 前，表，甲，乙，后 |
| 无段落 | 甲，乙 | 甲，乙 |
| 前，中，后 | 前，甲，乙，中，丙，丁，后 | 前，甲，乙，中，丙，丁，后 |
| 同，同 | 同，甲，乙，同 | 同，甲，乙，同 |
| 前，后 | 前，甲，含链接的复杂段，乙，后 | 前，甲，乙，后 |

补测同一区间先有普通文字替换再连续新增、插入中含空段、旧文档已有空段。拒绝第一行后是 `["前", "", "", "后"]`。现有修订包装只包文字，`TrackedChangeNodes.java:196–205,224–234` 拒绝时保留外层段落。验收时应确认新增文字消失、旧文字保留、原有空段与表格不动。禁止通过批量删空段模拟段落标记修订。

## 4. 回复锚点与混批检查

### 4.1 只读校验与实际写入共用定位器

拟在 `core.api.comment.Comments` 增加一个公共只读方法，沿用第一期 `Paragraph.validateTextRange` 的职责划分，避免 toolkit 依赖 `internal.poi`。既有 `reply` 签名不变。

```java
public void validateReplyTarget(String parentId)
public Comment reply(String parentId, String author, String text)
```

- `validateReplyTarget` 与 `CommentNodes.replyToComment` 共享一个内部父锚点定位器。前者检查后释放临时对象，后者在执行时重新定位。`parentId` 的空值、缺失 ID 及作者、正文的旧参数校验维持原行为。ID 不存在仍抛 `NoSuchElementException`。批注存在但结构不支持时抛 `UnsupportedFeatureException`，消息含批注 ID 和结构原因。
- 按命名空间和 `w:id` 在 `comments.xml` 确认父条目唯一，并在正文树中查齐起点、终点、引用。三个标记各恰好一个。起点和终点均为同一 `w:p` 的直接子节点且不含嵌套元素。引用是同段独立 `w:r` 的直接子元素，仅允许可选 `w:rPr` 和单个 `w:commentReference`，不夹带文字、图形、嵌套 run 或其他标记。顺序为起点在前、终点在后、引用 run 最后，三者之间可有正文或其他合法批注。支持正文和单元格段落，按 XML 身份区分相同文字。
- 缺失、重复、顺序颠倒、跨段、混入正文的引用或旧的嵌套结构均拒绝。不能只查 `Comments.get`，`CommentNodes.collect` 会补回孤儿条目。只读过程不得创建部件、分配 ID、补父 `paraId`、写入作者或 RSID。保留 `list/get` 的容错能力，打开文件不迁移存量 XML。

### 4.2 写为段落直接子节点

父 A 的正文为“正文”，新增回复 B 后应具有以下结构。示例省略属性，`0` 为 A，`1` 为 B。

```xml
<w:p xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:commentRangeStart w:id="0"/>
  <w:commentRangeStart w:id="1"/>
  <w:r><w:t>正文</w:t></w:r>
  <w:commentRangeEnd w:id="0"/>
  <w:r><w:commentReference w:id="0"/></w:r>
  <w:commentRangeEnd w:id="1"/>
  <w:r><w:commentReference w:id="1"/></w:r>
</w:p>
```

1. 验证完成再进入原有 ID 和元数据生成流程。子起点紧跟父起点，子终点和独立引用 run 按此顺序紧跟父引用 run。保留原段落、正文 run 及原有批注对象。不可把新节点统一追加到段尾。
2. 收敛 `CommentNodes.java:563–717` 的多处分支。使用 XmlCursor 越过父元素 END 后在同级插入。仅调用 `toEndToken()` 时仍在元素内部。写完空标记后确保光标已回到段级再写下一个兄弟，`commentReference` 只在新建的 `w:r` 里写。及时释放所有游标，遵循 `poi-bridge.md` 的 N23、N24、N26。避免重建整段和全量刷新原有 XWPFRun。
3. 按紧邻父节点插入，若 A 先收 B、再收 C，随后 B 收 D，起点读取顺序为 `A,C,B,D`，终点与引用按同序成对出现。`B→A`、`C→A`、`D→B` 的直接父关系由扩展部件决定。Java 允许回复 B，编译器继续限制为根批注。存量读接口每次重新调用 `list()` 取结果。

### 4.3 跨操作的预检依赖

`PatchEngine.planCommentReply` 继续归一化可选的 `#`，确认父批注存在且为根，再调用 `validateReplyTarget`。将已知的缺失和结构错误转换为含 `op[i]`、`#id` 与原因的 `PatchException`。不要将未知运行期写入异常包装成预检失败。

| 同批操作 | 同一目标的判断 | 处理 |
|---|---|---|
| `delete` 与 `comment.reply` | 要删的段落包含该父批注起点 | 两种顺序都拒绝 |
| `table.set_cell` 与 `comment.reply` | 目标单元格已有首段包含该父批注起点 | 纯文本或富文本、两种顺序都拒绝 |
| 其他段、其他格或同格第二段的回复 | 被改位置未覆盖父锚点 | 继续应用现有规则 |
| 同根多回复，或回复与普通范围替换 | 父锚点保留且替换符合第一期范围规则 | 允许，执行时再定位父锚点 |

在 `planOp` 期间记录待回复的父 ID 与操作下标，另记被删段落、被改单元格的现有首段及操作下标。只在两类操作并存时检查交集。对目标段调用 `paragraph.comments()` 获得父 ID 集合，利用 core 已验证的唯一同段约束。单元格没有首段时不得为了检查而创建段落。冲突消息写清两个操作下标、位置和父 ID。在全部计划生成后、返回 `dryRun` 前执行该检查，避免结果依赖操作顺序。原有 `deleted` 与 `textClaims` 仍负责位置类操作。这里不扩展成通用孤儿批注清理。

### 4.4 XML 与保真证据

- 对每个 ID，在 `word/document.xml`、`word/comments.xml` 查唯一的起点、终点、引用及批注条目。检查直接父节点和兄弟顺序，排除标记内嵌标记、引用 run 内嵌 run。用命名空间感知的解析器校验，勿依赖前缀或格式化后的字符串。
- 从回复首段 `w14:paraId` 到 `commentsExtended.xml` 找 `paraIdParent`，值应等于直接父批注首段的 paraId。沿 `commentsIds.xml` 的同一 paraId 找 durableId，再核对 `commentsExtensible.xml` 的 durableId 和 dateUtc。核对 `people.xml`、作者、引用 run 的 `rsidR`、关系和重复回复的部件幂等性。
- 立即读取和保存重开均检查 `paragraph.comments()`、`comments().list()`、正文字符和线程。验证原正文 run 仍可使用，连续回复后能在正文范围内 `replaceRange`，零宽引用不参与命中且未丢失。失败用例比较操作前后正文、父属性、批注 XML、部件及关系清单，避免仅比较压缩包字节。

## 5. 实施分工与合并顺序

以 [PRD 切片](prd.md#plan) 为执行单元。每个文件只有一名写入者。包路径从各模块 `src/main/java/io/github/nondirectional/docx/` 起算，同名测试位于 `src/test/java`。先按 [复现脚本](research/baseline.md) 建立失败断言，实施主会话负责合并和验收。

| 负责人 | 独占文件或范围 | 输入与交付 |
|---|---|---|
| A · 读取与会话 | `toolkit/compiler/MarkdownView.java`、`toolkit/ref/ReferenceContext.java`、新增 `toolkit/ref/ReadSnapshot.java`、`CompilerPipelineTest`、`SessionToolsReopenTest` | A1 → A2。先与工具集成负责人约定快照构建、发布、查询、清除接口。复用原有关闭和换文档的 `invalidate` 钩子，避免新增一套会话容器 |
| A · 批次与工具集成 | `toolkit/CompilerTools.java`、`toolkit/compiler/PatchEngine.java`、`CompilerToolsTest`、`PatchEngineTest` | A0 → A3 → A4 → C3。使用上行快照，对接 core 校验。独占工具描述、参数例子、`@ToolCapability.examples` 和预检消息。C 组只交接口与证据，不并行修改此处 |
| B · 比较 | `core/internal/compare/DocumentCompareSupport.java`、`core/Docx.java` 的相关 Javadoc、`DocxCompareTest` | B0 → B1。独立交付，可与 A、C 并行 |
| C · 批注 | `core/api/comment/Comments.java`、`core/internal/poi/CommentNodes.java`、`CommentsReplyThreadsTest`、必要的 `CommentsInfrastructureTest` | C0 → C1 → C2。先交公共校验契约，C2 的 XML 与重开通过后再由工具集成人执行 C3 |
| D · 消费端与集成 | `demo/AgentBridge.java`、`examples/eval/EvalRunner.java`、`SurfaceSwitchTest`、`EvalRunnerTest`、`CapabilityContractTest`、下列教程与规范 | 契约确定后可准备提示词，D1 实测依赖 A4 和 C3。D2、D3 合并所有切片后运行。主会话管理任务、验证证据和独立评审 |

### 5.1 必测场景与防止误判

| 测试入口 | 最小测试集与区别依据 |
|---|---|
| `CompilerPipelineTest` | 保留旧 Markdown 位置编号断言。新视图覆盖标题、列表、空段、批注、空表及表尾，重新送入解析器不产生标记文本。分别截在首行标记内、段尾标记后、表中、元数据中。正文含伪标记不会签发锚点。记录相同 `max_chars` 下可见的段表数变化 |
| `CompilerToolsTest` | 测试从真实 `data.markdown` 取得值，禁止硬编码随机后缀。两次读取内容相同时旧值失效。两份不同 toolkit 同为 `doc-1/1` 也不能交叉引用。校验旧读和新读混批、伪造未展示编号、错类型、错误代次和先合法后非法的整批拒绝。另用当前有效锚点触达原超链接拒绝断言 |
| `SessionToolsReopenTest`、`CompilerToolsTest` | 预演、校验、保存、预检拒绝均能复用有效值。覆盖未传代次、重开、`create_document`、`fill_template`、正式无位置写入、关闭以及可能部分写入异常的失效路径。清除后无快照强引用，其他文档有效值及无关 `RunRef` 仍可用 |
| `PatchEngineTest`、`CompilerToolsTest` | 绕过编译器直接通过活文档在前面插段或移除第一张表，原序号指向另一个同内容对象时拒绝。移除首行或某格，再按旧坐标写入同一表也拒绝。与之对照，同批插段后继续操作原目标能成功。用 `List.of/Map.of` 预演后原样执行，核对 `planned/changed`。覆盖第 4.3 节两种操作顺序及异目标成功 |
| `DocxCompareTest` | 第 3.2 节全部场景，查每个新增条款在 XML 中的顺序。两份输入不变，接受与拒绝必须使用独立副本 |
| `CommentsReplyThreadsTest` | 第 4 节正反例。增加第一期写出的错误层级样本。父条目无 paraId 且正文有缺损时，提前拒绝不能顺便补属性。新增回复后查 XML 结构及线程，保留已有 Java 多级回复用例 |
| `SurfaceSwitchTest`、`EvalRunnerTest`、`EvalTasksTest`、`CapabilityContractTest` | `slimWriteResult` 后仍可识别失效提示。按当前注册表核对 compiler 7 个普通入口加 1 个复审入口、full 57 加 1。保留混批与同段拆批测试，检查拆批提示含重新读取步骤 |

### 5.2 文档、发布与回退边界

- `CompilerTools` 的工具说明和参数示例使用完整锚点，每个正例满足同段文本独占规则。`PatchEngine` 中指导拆批的消息一并更新。`CapabilityDigest.java:55–96` 的摘要包含示例，补充 `@ToolCapability.examples` 并随构建重新生成清单。不要手改 `target` 产物。demo 与 eval 的 compiler 提示同步，复审只读入口保持原状。
- 更新 `docs/03-api-reference.md`、`docs/05-tracked-changes/04-authoring.md`、`docs/06-comments/03-authoring.md`、`docs/07-toolkit.md`、`docs/11-agent-authoring-architecture.md` 的当前契约，以及 `.nonllis/spec/backend/poi-bridge.md` 和 `agent-single.md`。旧评测和归档保留原文。明确编译器拒绝裸锚点、无位置操作省略锚点、底层位置接口的责任、旧批注的写入限制及拒绝比较修订后保留空段。
- 验证使用 PRD 逐片命令和仓库根 `mvn -B -ntp verify`。使用 `-Dsurefire.failIfNoSpecifiedTests=false` 时逐个核对 Surefire 报告，防止选择器拼错而空跑。记录 JDK 11/17/21 实测或 CI 证据，能使用客户端时打开有多条新增和多级回复的产物检查顺序与线程。Word、WPS、LibreOffice 与真实模型的结果逐项区分。无外部评测授权时保留未验证说明。
- 预检失败零写入以会话内文档为边界。`AgentBridge.java:451–490,563–606` 的 dirty 与自动保存行为留给下一期。若发现执行期异常，报告可能部分写入，保留此前未保存内容，禁止自动重开磁盘文件。
- A 的读取与写入、提示与示例应一起交付或一起撤回。不要单独放开裸 ID 兜底。B 独立可验。C 若更改 Java 校验入口，需同步处理 C3 依赖。实施前核对现有迁移改动，尤其 `AgentBridge.java`、`docs/` 和 `.nonllis/spec/`，按本次差异交付，避免混入他人修改。
- 后续实施主会话在明确批准后接续 `12-29-docx-structure-addressing`。交付时列出修改范围、各切片结果、剩余风险与未验证项，按 large 流程由新上下文独立评审最终候选。修复后复验并重新评审。
