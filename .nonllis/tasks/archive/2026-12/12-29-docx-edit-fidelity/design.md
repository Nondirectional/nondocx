# 首期实施设计 · 保留段落中的文字位置和格式

[首期需求](prd.md) · [迭代路线](research/roadmap.md) · [复现记录](research/baseline.md)

## 接手范围和顺序

任务 `12-29-docx-edit-fidelity`，基线 `e286ed6`、POI 5.2.5、编译目标 Java 11。先核实任务状态与审批记录。当前为规划稿，用户批准首期 [PRD](prd.md) 后由实施主会话按完整目录名接续。保留工作区已有修改，尤其留意 `docs/07-toolkit.md` 和 `.nonllis/spec/` 的工作流迁移。

**只做段内编辑。** 后续的文档比较、跨调用锚点、批次回滚、模板引擎和模块拆分均不在首期范围内。保留既有工具参数和入口数量。此次两项行为变化是段内全部非重叠命中统一替换，以及无法保真的复杂结构提前拒绝。

**第一步先跑失败用例。** 按 PRD 切片 1，用当前接口复现 F1–F6。先拿到“金额为元。两百”和“乙甲”等错误输出，再改代码。F7 记录的是现有范围修订的身份变化，只用它约束新增的普通替换，避免扩大修订路径的兼容承诺。

下面按文件划分写入责任，可由同一人依次完成。core、toolkit 的相对路径分别从 `nondocx-core/src/main/java/io/github/nondirectional/docx/core/` 和 `nondocx-toolkit/src/main/java/io/github/nondirectional/docx/toolkit/` 起算。测试使用同模块 `src/test/java/` 下的对应包。

| 责任与依赖 | 生产代码 | 验证文件 |
|---|---|---|
| A · 整 run 修订，切片 2 | core 的 `api/text/Run.java`、`internal/poi/TrackedChangeNodes.java` | core 的 `api/track/TrackedAuthoringTest.java`，回归 `DocxCompareTest.java` |
| B · 范围映射与写回，切片 3–4 | core 的 `api/text/Paragraph.java`，可新增 `internal/poi/ParagraphTextRanges.java`。`addDeletion` 入口如需调整也由 B 负责 | core 的 `api/text/ParagraphTest.java`、`api/comment/CommentsAuthoringTest.java` |
| C · 匹配和预检，切片 5–6，依赖 B | toolkit 的 `compiler/PatchEngine.java`、`CompilerTools.java`。匹配计划可作为包内类或私有嵌套类 | toolkit 的 `compiler/PatchEngineTest.java`、`CompilerToolsTest.java` |
| D · 跨层验收，切片 7，依赖 A、B、C | 默认只补集成测试。若旧批次的目标失效，先由 A 修正底层行为，再判断是否须调整 toolkit 的 `TrackedChangeAuthoringTools.java` | toolkit 的 `DocxToolkitBatchTest.java`、`DocxToolkitTrackedChangesTest.java`、`ref/ElementResolverTest.java` |
| 集成 · 切片 8–9 | 同步文档和规范，见文末。构建生成的能力清单不手改 | 全量 `verify`、改动范围、独立评审 |

A、B 可以先各自准备测试，双方共用的 `TrackedChangeNodes.java` 由 A 维护。C 可并行准备现有入口的失败测试，生产调用等 B 的签名确定后再接。切片 1 的测试由表中对应文件负责人继续维护。

## 取舍

调用者选择要改的文字，core 负责把范围映射到 Word 文档节点并保留其余内容。Markdown、工具参数和匹配策略都留在 toolkit。

| 方案 | 能直接解决什么 | 代价与结论 |
|---|---|---|
| **局部重构 core，先接通编译器** | Java 与 Agent 共用范围语义，保持原位修改和已有工具入口 | 增加少量公开方法，要验证 POI 缓存及引用。首期采用 |
| 先把编译器拆成 Maven 模块 | 纯 Java 业务只引入生成编辑依赖 | `nondocx-toolkit/pom.xml:23–36` 同时引入 core 和 chain，`compiler/` 现有 8 个类没有直接导入 chain。拆分可行，仍需另做内容保真修复。出现独立使用方再验证 |
| 重写独立文档模型 | 容易在内存中表示多个编辑版本 | 需要协调 `raw()` 外部改动、未知 XML、图文关系和旧引用，影响所有消费者。现阶段缺少足以抵消迁移成本的需求 |

## 首期接口

拟在 `Paragraph` 上增加以下签名，名称与 `replaceTrackedRange` 对齐。Java 调用者给出一个明确范围。UI、模板和 Agent 各自决定查找策略。core 没有 Markdown、工具参数或模型依赖。

```java
public void validateTextRange(int start, int end)
public Run replaceRange(int start, int end, String text)
public List<Run> replaceRange(int start, int end, List<String> texts)
```

- 使用当前段落文本的 Java UTF-16 半开区间 `[start, end)`。要求 `0 ≤ start < end ≤ text().length()`，起止点不能拆开代理对。允许空白，零长度插入和纯删除不在新增 API 范围内。
- 新接口遇到非法参数抛 `DocxOperationException`，不支持的结构抛 `UnsupportedFeatureException`。保留中文上下文和底层异常原因，签名不泄露 POI。校验不锁定后续 `raw()` 改动，实际写入前重新检查当前范围。
- 每处新文字继承该处命中起点的完整 `w:rPr`。行内格式由 toolkit 在对应片段上单独叠加。前后缀各用其原样式。
- 返回值是活对象。被拆分或移除的目标 run 需重新获取。普通替换范围外的独立 run 仍可通过原引用读写。修订沿用既有引用边界及 `text()` 的即时读取语义，见 `TrackedAuthoringTest.java:118–146`。

### 两种替换重载的边界

| 调用 | 返回和写入规则 | 调用方 |
|---|---|---|
| `validateTextRange(start, end)` | 验证坐标和当前文档是否支持切片。无写入、不缓存、不分配修订 ID。它无法校验未来要写的内容 | Java、编译器预检 |
| `replaceRange(start, end, String)` | 纯文字。命中完全落在一个普通 run 时原位改文字并返回这个 run，可能含未命中前后缀。跨 run 时返回承载新字的 run | Java、无格式的 `replace_text` |
| `replaceRange(start, end, List<String>)` | 每个输入片段独占一个返回 run，返回顺序即阅读顺序。即使只有一个片段也隔开前后缀，防止加粗时影响邻文 | Java 需要单独设样式、编译器有行内标记 |

两个重载均拒绝 `null`、空串、空列表及含空值或空串的列表，先验证全部入参再写。单字符串入口保留 `PatchEngineTest.replaceTextUnmatchedMarkerStaysLiteralSingleRun` 的行为。列表入口不能把单元素列表简化成字符串调用。既有修订接口的参数异常类型与整 run 空文本兼容行为保持不变。

例如原文为“金额为一百元。”，仅将“两”加粗。以下为拟新增 API 的用法，当前版本尚不能编译这一调用。

```java
int start = paragraph.text().indexOf("一百");
if (start >= 0) {
    List<Run> pieces = paragraph.replaceRange(start, start + "一百".length(), List.of("两", "百"));
    pieces.get(0).bold();
}
```

## 从调用到写入

### 统一确定目标

`PatchEngine.Snapshot` 在单次调用内解析 `pN`。同锚点独占规则不变。`replace_text`、`tracked.replace`、`tracked.delete`、`tracked.set_style` 从左到右按字面精确匹配，区分大小写。`find` 非空，每次从命中终点继续查找。

core 对照段落文本、普通 run 拼接结果和 XML 子节点，避免零宽标记、域或隐藏结构造成误判。可复用 `Paragraph.java:426–469,552–606` 的代理对与节点校验。不要在活对象中缓存映射。

多处修订先对原文完成预检。每次执行只重新定位尚未修改的左侧区间。前一步在右侧新生成的 `ins/del` 不能让本次计划的下一个区间失效。不得复用上一次写回前的 run 句柄。`applied` 仍统计操作数，`changed` 沿用锚点语义。

### 匹配计划与错误边界

| 阶段 | 保存的数据 | 约束 |
|---|---|---|
| `planOp` | 操作序号、锚点、当前段落、原文、按起点升序的 `[start,end)`、解析后的行内片段和作者等参数 | 只在本次 `apply` 内存在。区间是数值，不保存待写 run、游标或整段 XML 副本 |
| 预检 | 对每个区间调用 core 的只读校验，先校验全部片段，再构造 `PlannedOp` | 无匹配、参数错误、确定不支持的结构转为 `PatchException`。预演到此结束。失败时后续与前序 op 都不执行 |
| 执行 | 按批次输入顺序执行各 op，同一 op 的命中从右向左应用，按当前节点重取样式和位置 | 每个命中只处理一次。写入开始后的异常走已有执行异常分支，不能包装为“文档未被修改” |

例子为 `甲乙｜甲｜乙`，查找 `甲乙`。原始命中为 `[0,2)` 和 `[2,4)`。先改第二处，再改第一处。查找 `aa` 于 `aaa` 时仅有 `[0,2)`。替换词中再次出现原词也不会触发新的替换。

- 在 `PatchEngine` 内收敛到 `occurrencesOf` 的非重叠逻辑，删除 `forEachOccurrenceRightToLeft` 的独立搜索、首个 `runContaining` 选择和 `replace_text` 的整段重建分支。保留 `applySpanFormat`、`spanTexts` 及其他操作使用的工具方法。
- `tracked.delete` 和 `tracked.replace` 继续调用对应的 core 修订范围方法。`tracked.set_style` 仅复用匹配和检查，延续按源 run 分别生成属性修订的行为。`tracked.insert` 仍按原规则独占锚点，不走 `find`。
- `CompilerTools.editDocument` 继续先检查文档、代次与样式配置。预检错误走 `INVALID_ARGUMENT`，如“op[1] p0 含超链接，无法安全替换，请选择普通文本段落”。保留 `dryRun/planned`、`applied/changed`、`warnings`、`qualityIssues` 的既有含义。质量检查只在实际成功写入后触发。

### 操作顺序与 XML 边界

**普通范围写回。** 按每个普通文本 run 的 XML 身份、起止偏移及切片所需属性定位。交集条件为 `runStart < end && start < runEnd`，跳过零长度文字。过滤后的 `runs()` 下标不等于 `getRuns()`、`getIRuns()` 或 `getRArray()` 的下标。按委托身份定位，避免选中内容相同的另一个 run。`ElementResolver.java:64–68,227–240` 以 POI 对象身份解析 `RunRef`，不能套用 `Paragraph.java:724–734` 重建整个段落。

拆分时可在首个命中正文 run 仍连接时，以它为锚点，在它之前按阅读顺序放置前缀、各片段及必要的后缀，再移除被消费的原节点。跨 run 时保留末个源 run 的后缀属性。每个片段独立复制原始样式，防止前一片段加粗后把样式带到下一段。首尾空白检查 `xml:space="preserve"`。使用 POI 同步增删路径，保留范围外 `raw()` 的身份。不要清空整段。

**整 run 修订。** 保存目标的原位置和样式。参考 `TrackedChangeNodes.addDeletionSlice` 定位兄弟节点，保留含制表符或空内容的整 run 路径。段中替换应得到 `r(前) → del(旧) → ins(新) → r(后)`。删除省略 `ins`。多 `w:t` 与 `w:tab` 的相对顺序在写入和拒绝恢复时都应保持，注意 `restoreDelTextToT`。插入可复用 `addInsertionAfter`，在 `moveXml` 后按 ID 重取节点，保留按需修复断连缓存的逻辑。`TrackedChangeAuthoringTools.java:476–527` 预存了多个目标，不能简单转调使整段旧句柄失效的范围接口。

**范围修订。** 沿用现有删除切片和定位插入方法。跨 run 时允许多条删除记录。接受和拒绝均在输出文档的独立副本上验证。

**批注和文字混排。** `CommentNodes.java:462–489` 把批注引用直接写入 XML。刚调用 `addComment` 后 `runs()` 可能没有这个引用 run，重开后则可能有。遇到只承载 `w:commentReference` 的 run，将其作为零宽结构保留，不能加入文本、复制到替换片段或仅因缓存数量不同而拒绝普通替换。单条整段批注的结构应保持为 `commentRangeStart → 全部正文 → commentRangeEnd → 引用 run`。核对起点、终点、引用和 `comments.xml` 条目的同一 ID。末个正文 run 后直接追加可能落在批注范围之外。

针对 `comment.add` 在前、范围修订在后的组合，预检须考虑前序操作会引入引用 run。`Paragraph.java:468–469,611–612` 的计数比较不能单独判断能否映射。普通替换与整段批注正反序都要支持。修订若不能证明可安全映射，在预检时拒绝该组合，避免先建批注再失败。已有 `set_style` 先执行时，从修改后的正文 run 读取样式，防止用旧快照覆盖刚设置的字体。

### 明确拒绝范围

| 结构 | 首期行为 |
|---|---|
| 普通文字与多套字符属性 | 支持跨 run。连续空 run 不计入字符偏移，未命中内容保持 |
| 含超链接、图片、域，或文本不能一一映射的段落 | 本期按段保守拒绝上述范围操作，即使目标在链接旁。保留链接、关系和原有内容。后续再考虑只允许修改隔离的纯文本片段 |
| 目标带 `w:rPrChange`，或切片会越过现有修订、批注边界和非文本控制节点 | 预检拒绝，不复制历史修订 ID，不删除标记。可独立保存的整段批注标记与普通文字分开处理 |
| `comment.add` 或 `set_style` 与普通替换同段 | 保持可组合，按操作顺序生效。正反顺序均验收，批注范围、引用和样式在重开后仍正确 |
| 旧 `run_index` 整 run 删除和替换 | 继续使用原选择、去重及 `on_error` 语义。已有空 run 和含制表符的用例必须保留 |
| 不可预见的 POI 或 I/O 故障 | 沿用执行异常提示，不能宣称文档未变。整批回滚和磁盘容错见下一阶段 |

## 实施验收清单

选取 [F1–F7 原始样例](research/baseline.md) 和以下用例。命令及每片预算见 [PRD 的 Plan](prd.md#plan)。测试报告须能定位到实际执行的测试方法，尤其要核实带 `-Dsurefire.failIfNoSpecifiedTests=false` 的筛选命令没有跳过目标测试。

| 场景 | 最小输入与断言 | 主要测试类 |
|---|---|---|
| F1、F2 · 整 run 位置 | “金额为｜一百｜元。”替换为“两百”，接受后“金额为两百元。”，拒绝后原句。整 run 删除拒绝也恢复原文。另测空 run、多个文字节点和制表符 | `TrackedAuthoringTest`、`DocxToolkitTrackedChangesTest` |
| F3、F5 · 全部非重叠匹配 | 枚举“甲乙甲乙”的 8 种非空 run 切分方式，将“甲乙”换为“丙”，均得“丙丙”。`aaa` 中用 `b` 换 `aa` 得 `ba`。另测替换词包含查找词。普通结果和接受修订后的结果对照 `String.replace`，拒绝后恢复原文 | `PatchEngineTest` |
| F4、F7 · 范围与格式 | 粗体“前”＋“一｜百”＋斜体“后”，跨 run 替换。检查两侧委托身份、原 `RunRef` 读写、东亚和西文字体、颜色及段落属性。列表只返回新片段，单项列表加粗不扩散 | `ParagraphTest`、`ElementResolverTest`、`PatchEngineTest` |
| F6 · 预演与执行一致 | 先追加，后对含超链接段执行 `tracked.replace`。两种模式均拒绝，错误含 `op[1]` 和锚点，段落、链接关系、修订 ID 不变。补合法预演零写入、非法代理对边界、旧 `rPrChange` 和空列表 | `ParagraphTest`、`PatchEngineTest`、`CompilerToolsTest` |
| 同批多处写入 | 旧工具按正反序分别替换“旧A｜B｜旧C”的首尾 run，接受后“新AB新C”，拒绝后“旧AB旧C”。检查去重、`on_error` 和结果计数。编译器分开测试一个普通 op 命中两处、一个修订 op 命中两处 | `DocxToolkitBatchTest`、`PatchEngineTest` |
| 批注与样式 | `comment.add` 和 `replace_text` 两种顺序、已有批注重开后替换末尾或跨 run，均核对四处 ID 和覆盖范围。`set_style` 与替换正反序检查最终样式 | `CommentsAuthoringTest`、`PatchEngineTest` |

将 `PatchEngineTest.java:135–148,302–321,1678–1699` 原本期望格式丢失警告的断言改成保真断言。保留单 run 格式、未闭合标记和替换后重开测试。`DocxToolkitBatchTest.java:720` 现有测试只核对返回串和修订数量，须补齐接受、拒绝后的文字验证。

## 集成与交付

- 先运行 `mvn -pl nondocx-core test` 和 `mvn -pl nondocx-toolkit -am test`，整合后运行 `git diff --check` 与 `mvn -B -ntp verify`。记录本次 JDK、结果和跳过项。744 项是改前基线，不代表实现验收通过。
- 对拒绝用例比较执行前后的段落 XML、链接关系、修订列表与正文顺序。对成功用例在内存、保存重开和底层 POI 三个视角检查。在 Word/WPS 中检查中文字体、链接和修订接受/拒绝。缺少客户端时列为未验证，结构断言单独记录。
- 按 `docs/03-api-reference.md`、`docs/05-tracked-changes/04-authoring.md`、`docs/07-toolkit.md` 说明新增签名与两项兼容变化。更新 `.nonllis/spec/backend/poi-bridge.md` 和 `agent-single.md` 的相应规则。工具描述变更由构建生成能力清单，核对改动中没有新增工具或参数。
- 交接时附修改路径、用例结果、兼容变化和未验证项。若无法保持未命中引用，暂停该路径并单独保留已验证的顺序修正，重新评估设计。按 large 流程完成独立评审，修复后复验复审。
