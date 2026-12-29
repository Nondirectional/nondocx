# 首期实施记录 · 段内文本编辑保真重构

- 任务：`12-29-docx-edit-fidelity`（Tier: large）· 基线 `e286ed6` · POI 5.2.5 · 编译 release 11
- 工作区保护：全程未 stash / checkout / 清理工作区；用户既有的 trellis→nonllis 迁移改动（`.codebuddy`/`.trellis` 删除、`AGENTS.md`、`.nonllis/` 未跟踪目录、`docs/07-toolkit.md` 第 183 行链接等）全部保留。

## 审批与任务生命周期

- 用户在本轮明确指示：「接续 nonllis 任务 12-29-docx-edit-fidelity……按照设计落实第一期文本编辑保真重构。先复现问题并补充回归测试，再实施重构。」——视为对首期 `prd.md` 与 `design.md` 的批准授权（审批仅覆盖首期范围）。
- 启动门禁小修：`prd.md` `## Requirements` 原为 `1.`–`5.` 有序列表，nonllis start gate 只统计 `- ` 列表项；改为 `- 1.`–`- 5.` 后 `nonllis_task start` 成功进入 `in_progress`。未改需求文字或范围。

## 切片结果与验证命令

| 切片 | 内容 | 验证命令与实测结果 |
|---|---|---|
| 1 | 仅用现有接口新增 F1–F6 及预检零写入回归测试，生产代码未改先跑失败（详见 `research/slice1-reproduction.md`） | `TrackedAuthoringTest` 27 项（4 新全失败，如 `r,r,del,ins`、`"前后\t 甲乙 "`、`"B新A新C"`）；`PatchEngineTest` 52 项执行（6 新全失败/报错，含 `"乙甲"`、丢色 warning、`tracked replacement 范围无效:[0,2),文本长度=1`、dryRun 未拒绝）；`CompilerToolsTest` 13 项（新用例 dryRun=true 返回成功失败断言） |
| 2 (A) | `TrackedChangeNodes.addDeletion` 整 run 原位包裹 `<w:del>`，`t↔delText` 原地 `XmlCursor.setName` 改名（保序、保 tab 相对位置、保 `xml:space`），`restoreDelTextToT` 原地还原；`Run.replaceTracked` 用原位 del + `addInsertionAfter` 定位 ins，按 id 重取活句柄，新 run 深拷贝完整 `CTRPr`（不再用六样式 `font()` 四槽同写污染 eastAsia） | `mvn -B -ntp -pl nondocx-core -Dtest=TrackedAuthoringTest,DocxCompareTest test`：44 项（27+17）全绿 |
| 3–4 (B) | 新增 `internal/poi/ParagraphTextRanges.java`（只读 `validate` 与 `replacePlain`/`replacePieces` 共享同一映射校验）；`Paragraph` 新增 `validateTextRange(int,int)`、`replaceRange(int,int,String)`、`replaceRange(int,int,List<String>)`（非法参数 `DocxOperationException`，不支持结构 `UnsupportedFeatureException`）；`XWPFParagraphCacheBridge.replacePlainTextRunSpan` 仅替换被消费区间缓存条目、保留范围外 `XWPFRun` 实例；tracked 范围方法改按直接子 `<w:r>` 索引映射、跳过零宽批注引用 run、拒绝目标 `rPrChange` | `ParagraphTest,TrackedAuthoringTest,CommentsAuthoringTest` 62 项绿；`mvn -B -ntp -pl nondocx-core test`：381 项全绿 |
| 5–6 (C) | `PatchEngine` 四个 find 类 op 共用 `occurrencesOf` 非重叠匹配（删除 `from = found + 1` 的 `forEachOccurrenceRightToLeft`、`runContaining`、`removeAllInline`、`replaceFormattedInRun` 与整段重建/告警分支）；预检逐区间调 `validateTextRange` 并转 `PatchException`（含 `op[i]`、锚点与中文原因）；数值区间倒序执行；普通替换无格式走 `replaceRange(String)`、带格式走 `replaceRange(List)` + `applySpanFormat`；更新 `edit_document` 工具描述（仅 description 字符串，未动任何 `@ToolParam`/`@NestedParamCapability`/方法签名，14 种 op 与 8 编译器入口数不变） | `PatchEngineTest`（52）+ `CompilerToolsTest`（13）65 项绿；3 处旧跨 run warning 断言改为保真断言 |
| 7 (D) | 旧工具多 run 正反序替换/删除接受与拒绝文字、空 run/tab run 整 run 删除；合法切分点全枚举对照 `String.replace`（普通与修订接受/拒绝，含替换词含查找词与代理对）；每处命中继承各自起点样式；`RunRef` 范围外身份保持与被消费句柄 `ELEMENT_REMOVED` 边界；批注/样式/替换正反序组合（含重开后引用 run 与 4 ID 覆盖）；`tracked.set_style` 跨 run 多命中；POI 交叉检查 | `mvn -B -ntp -pl nondocx-toolkit -am test`：core 381、toolkit 325 全绿 |
| 8 | 同步 `docs/03-api-reference.md`、`docs/05-tracked-changes/04-authoring.md`、`docs/07-toolkit.md`、相关 Javadoc；全量 `verify` 与 `git diff --check` | 见下节 |

## 集成验证汇总

- `git diff --check`：通过（任务涉及源码与文档范围）。
- **JDK 21.0.12.1** `mvn -B -ntp verify`：BUILD SUCCESS，Spotless check 全绿；测试 core 381 + toolkit 325 + examples 19 + demo 47 = **772 项**（基线 744，净增 28），0 失败、0 错误、0 跳过。
- **JDK 11.0.32**（`~/.sdkman/candidates/java/11.0.32+1.1-tem`）`mvn -B -ntp verify`：BUILD SUCCESS，同样 **772 项全绿**、Spotless 通过。
- 能力清单：构建生成 `capabilities.json`（gitignored）toolCount=68；`edit_document` 参数仍为 `doc_id, ops, dry_run, style_profile, expected_generation` 5 个，`git diff CompilerTools.java` 确认仅 `@ToolDef` description 字符串变更。`.github/workflows/ci.yml`（JDK 11/17/21 matrix）未改动。`EvalRunnerTest`、`SurfaceSwitchTest`、`CapabilityContractTest` 均通过。
- 最小 DOCX + LibreOffice 真实客户端渲染验证（LibreOffice headless 转 PDF → `pdftotext` + `pdftoppm` PNG 目视检查，产物在 `/tmp/nondocx-phase1-evidence/`）：
  - `f1-tracked.docx`（`金额为｜一百｜元。` 中段 `replaceTracked` 为 `两百`）：XML/zip 完整，LibreOffice 直接打开无修复；PDF 审阅模式文本 `金额为一百两百元。`，PNG 目视可见左侧修订竖线、原位置删除线斜体「一百」与插入斜体「两百」紧邻，「金额为」粗体与「元。」位置正确。
  - `accepted.docx`（接受后保存）：PDF 文本 `金额为两百元。`。
  - `rejected.docx`（拒绝后保存）：PDF 文本 `金额为一百元。`。
  - `plain-range.docx`（`replaceRange(List.of("两","百"))` 且首片下划线）：PDF 文本 `金额为两百元。`，PNG 目视前缀粗体「金额为」、粗体+下划线「两」、仅粗体「百」、非粗体后缀「元。」逐段独立正确。

## 兼容行为变化（PRD 明示）

1. 段内多处命中从「首个 run 内命中/重叠查找」统一改为从左到右非重叠全部命中、倒序应用（同段重复文本会全部替换，`aaa` 找 `aa` 只命中一次得 `ba`）。
2. `replace_text` 跨 run 不再整段重建丢格式，不再产生跨 run 格式丢失 warning（`warnings` 字段与返回结构保留）。
3. `replace_text` / `tracked.delete` / `tracked.replace` / `tracked.set_style` 对含超链接、图片、域、既有修订标记段落（按段保守拒绝，即使目标在链接旁）、目标 `rPrChange`、跨批注边界/拆代理对等结构在预检统一拒绝，`dry_run` 与正式调用一致，工具层走 `INVALID_ARGUMENT` + 「文档未被修改」。执行期不可预见异常仍保留「文档可能被部分修改」提示，不伪装零写入。

## 未验证项与范围外发现（如实记录）

- **未验证 JDK 17 本地运行**：本机仅安装 JDK 11 与 JDK 21（及 `/usr/lib/jvm` 的 21），JDK 17 未在本地跑 `verify`；CI matrix `[11,17,21]` 配置原样保留。
- **未验证 Word / WPS 桌面客户端**：本机未安装 Microsoft Word 与 WPS（`wps`/`wpp` 不存在），未做 Word/WPS UI 人工检查；已用 LibreOffice Writer 渲染验证 + OOXML/POI 交叉断言替代结构证据。
- **未运行真实模型回归（`EvalMain`）**：真模型调用需要外部凭据与额度，本轮未授权外部 LLM 评测开销；本地 772 项确定性测试、能力清单契约测试（`EvalRunnerTest` 等）与 LibreOffice 渲染结果单独报告，不冒充模型成绩。
- **范围外既有问题（未修，遵守首期范围）**：
  - `CommentNodes.insertReplyAnchors` 用 `beginElement` 在 `toEndToken()` 后插入，产出的回复 `commentRangeEnd` / 引用 `<w:r>` 嵌套在父引用 `<w:r>` 或 `<w:commentRangeStart>` 内部（非平级兄弟），与 N23 注释描述的目标结构不一致。`replaceRange` 已将「含 `commentReference` 且无 `w:t`/`delText`」的引用 run 作为零宽结构原样保留（不删不改不复制），因此普通替换在该结构下安全通过；修订范围删除/接受后嵌套层级是否被 Word 严格校验未验证。建议后续单独立项修正 `insertReplyAnchors` 的锚点插入位置（`insertElement` 而非 `beginElement` 或正确移动 cursor 到兄弟层）。
  - `Docx.compare` 连续插段顺序（L1）、跨调用短锚点（L2）、`TemplateFiller` 跨 run 样式合并（L3）与表格标记展开（L4）、整批执行异常回滚均按 PRD 范围外留后续迭代。

## 独立评审记录（第一轮）

- 工具与角色：`acp_delegate` `agent=reviewer`（只读、新上下文、同步）。
- runId / 会话文件：`del_87xkof_zmzk`（`/tmp/acp-delegate/del_87xkof_zmzk.out`、`.session.jsonl`）。
- 模型请求/选择：角色配置 `auto/auto`；按候选清单 `selection` 填 `magpie/mac/workbuddy/kimi-k3.2-flash` + `high`（balanced 策略）。宿主回执首行显示已按该 model/level 派发（其后附「宿主实际值未确认」通用提示，如实记录）。
- 结论：**`DONE PASS`**（无 P0/P1 或阻断问题）。评审独立重跑 JDK 21 与 JDK 11 `mvn verify`（均 772 项全绿）、`git diff --check`、CI diff 核对，并在 `/tmp/review-probe/` 独立跑 232 例合法切分穷举、同段多命中修订、批注/回复嵌套组合、整 run 多 `w:t`/`tab`/`xml:space` 与表格内段落、`set_style` 正反序等探针，全部符合预期；目视核对 LibreOffice 渲染 PNG 一致。评审特别确认：单次范围切片调用内 `working.getRArray(directRIndices.get(i))` 因右向左切片只在右侧新增节点而不会错位（已实测验证）。
- 评审非阻断提醒：提交前必须完成 `.nonllis/spec/backend/poi-bridge.md` 与 `agent-single.md` 规范同步（原文件仍写旧六样式/活文本偏移/跨 run 重建描述）。

## 规范沉淀（独立评审通过后、工作提交前执行）

按 `nonllis-check spec` 门禁由主会话完成：
- `.nonllis/spec/backend/poi-bridge.md`：
  - 修正 N13 第 2 坑（`delText→t` 改为原地 `XmlCursor.setName`，明确废止 `removeDelText`+`addNewT` 尾追加导致逆序/移到 tab 后的写法）。
  - 更新 N14（整 run 删除原位 `<w:del>`、原地 `t→delText`、del 先移至目标前按 `w:id` 重取活句柄再迁入；`replaceTracked` 用 `addInsertionAfter` 原位插入并深拷贝完整 `CTRPr`；修正 POI 5.2.5 `getRuns()`/`getIRuns()` 在 reopen/缓存重建后包含 ins/del 内 run 的事实；跨 run tracked 删除契约补充跳过零宽引用 run、拒绝 `rPrChange` 与 `directRIndices` 映射规则）。
  - 新增 N26（`validateTextRange`/`replaceRange` 签名、参数/结构异常矩阵、完整 `rPr` 与片段隔离/前后缀样式规则、按段与按目标拒绝矩阵、批注兼容、`insertElement`+`toPrevSibling` 原位无断连插入、`replacePlainTextRunSpan`+`IdentityHashMap` 局部缓存同步保 `RunRef`、正反例与测试要求）。
- `.nonllis/spec/backend/agent-single.md`：更新 `edit_document` 原子性与范围结构预检、同锚点独占与非重叠统一匹配数值区间规则、`tracked.set_style` 非重叠与预检、`replace_text` 走 core `replaceRange` 局部写回（删除旧 `copyRun`/跨 run 重建描述）及批注/样式组合顺序规则。
- 规范写入后复验：`mvn -B -ntp verify` 再次 BUILD SUCCESS（core 381、toolkit 325、examples 19、demo 47 共 772 项全绿，Spotless 全绿）。

## 独立评审记录（第二轮：含规范沉淀全量复审）

- runId / 会话文件：`del_886wvo_5g8o`（`/tmp/acp-delegate/del_886wvo_5g8o.out`、`.session.jsonl`；新上下文只读 `reviewer`，未用 `resumeFrom`）。
- 模型选择：同第一轮（候选清单 `magpie/mac/workbuddy/kimi-k3.2-flash` + `high`，理由已附；宿主回执注明实际值未确认）。
- 结论：**`DONE PASS`**。评审独立重跑 JDK 21 与 JDK 11 `mvn verify`（均 772 项全绿）、`git diff --check`、能力清单/工具参数/CI 边界核对与 LibreOffice 证据复核，确认 PRD 5 个 `[x]` 勾选均属实、N13/N14/N26 与 `agent-single.md` 主体和代码契约一致。
- 评审给出 2 条非阻断 P3 文字精度建议，主会话已全部落实（仅改 Markdown 文字，零代码/测试改动）：
  1. `poi-bridge.md` N26 异常描述改为与实现精确一致（越界含 `[start,end)`，参数/结构消息指明具体原因，运行期包装才有 `getCause()`）。
  2. `poi-bridge.md` N26 与 `docs/03-api-reference.md:87` 明确「段落内普通 `<w:r>` 含 `w:t`/`w:rPr` 以外子节点（如 `w:tab`）按段保守拒绝（先于区间相交判断）」，与 `requirePureTextRunChildren` 遍历所有普通 run 的实际行为一致；同时删去 N26 第 3 点残留的自问句式。
- P3 润色后复验：`git diff --check` 通过，`mvn -B -ntp verify` BUILD SUCCESS（772 项全绿，0 跳过）。最终提交前由第三个新上下文只读 reviewer（runId `del_88cb56_jy9p`，会话 `/tmp/acp-delegate/del_88cb56_jy9p.session.jsonl`）对含 P3 润色的最终候选做确认：结论 **`DONE PASS`**——独立复跑 `mvn -B -ntp verify`（772 项全绿、Spotless 通过）、`git diff --check` 通过，逐行核对四处新措辞与 `ParagraphTextRanges.java` 行为完全一致，确认源码/测试范围无额外改动、既有迁移脏文件未混入。三轮评审报告分别为 `/tmp/acp-delegate/del_87xkof_zmzk.out`、`del_886wvo_5g8o.out`、`del_88cb56_jy9p.out`。
