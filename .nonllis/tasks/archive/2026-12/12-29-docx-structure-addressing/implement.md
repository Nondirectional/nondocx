# 第二期实施记录 · 稳定寻址、文档比较顺序与批注回复结构

- 任务：`12-29-docx-structure-addressing`（Tier: large）· 基线 `main@6f2cfc5` · POI 5.2.5 · 编译 release 11
- 关联：[PRD](prd.md) · [设计](design.md) · [复现证据](research/reproduction.md) · [第一期归档](../archive/2026-12/12-29-docx-edit-fidelity/implement.md)
- 工作区保护：全程不 stash、不 clean、不回退用户既有改动。主检出原有 trellis→nonllis 迁移脏文件（`.codebuddy`/`.trellis` 删除、`.gitattributes` 删除、`AGENTS.md`、`docs/*` 与 `AgentBridge.java` 等链接替换、`.nonllis/` 未跟踪目录等）全部保留；对同时含迁移链接改动与本任务改动的文件（如 `docs/06-comments/03-authoring.md`、`docs/07-toolkit.md`、`docs/11-agent-authoring-architecture.md`、`AgentBridge.java`），保留 `.nonllis` 链接不动，仅改本任务契约段落；提交时只暂存本任务差异，不混入他人迁移改动。

## 审批与任务生命周期

- 用户明确批准：「批准第二期 PRD 和 Design，接续 nonllis 任务 `12-29-docx-structure-addressing`。按照设计中的分工和实施计划完成重构，先复现问题并补充回归测试，再实施修改。保留第一期成果及工作区已有改动，完成全量验证和独立评审。」批准范围含 PRD + 设计及 PRD Decisions 约定的必要本地提交（实施改动须独立评审通过后才提交）。
- 启动门禁小修：`prd.md` `## Requirements` 原只有表格与说明段落，`nonllis_task start` 只统计 `- ` 列表项。在表格上方补一行 `- 范围总览：…（明细见下表）`（不改任何需求文字或范围），随后 `nonllis_task start`（完整任务名 `12-29-docx-structure-addressing`，tier `large`）成功进入 `in_progress`。

## 基线核对

- JDK 21.0.12.1（`~/.sdkman/candidates/java/21.0.12+1.1-tem` 为默认）跑仓库根 `mvn -B -ntp verify`：BUILD SUCCESS，Spotless 通过，core 381 + toolkit 325 + examples 19 + demo 47 = **772 项全绿**（与首期归档基线 772 完全一致），日志 `/tmp/phase2-baseline-verify.log`。

## 切片进度（随实施更新）

| 切片 | 状态 | 证据 / 说明 |
|---|---|---|
| A0 复现 | 完成 | `CompilerToolsTest` 19 项（既有 13 全过，新 6 全失败复现旧锚点误删甲、裸 `p1`/`t0` 接受、混批 dry-run 通过），见 `research/reproduction.md`；A4 后复跑待 A 第二阶段 |
| B0 复现 | 完成 | `DocxCompareTest` 21 项（3 失败：两处 accept 为 `前乙甲后` 与 XML `w:ins` 为 `乙甲`；拒绝保留空段用例改前已 PASS，如实记录） |
| C0 复现 | 完成 | `CommentsReplyThreadsTest` 19 项（既有 8 全过，新 11 全失败：2 项兄弟层级失败、9 项坏锚点全部未拒绝写入） |
| B1 比较修复 | 完成（待集成评审） | `DocumentCompareSupport` 按区间固定后继 CTP 身份 + 建模 body 下标递增插入、文末 `addParagraph()`；`Docx` Javadoc 同步；B 分支 core 397 项绿；并入主检出与 C 同树后 core **432** 项全绿 |
| C1 父锚点校验 | 完成（待集成评审） | `Comments.validateReplyTarget(String)` 公共只读入口，与 `reply` 共用 `CommentNodes` 定位器；失败抛 `UnsupportedFeatureException` / `NoSuchElementException` / `IllegalArgumentException`，零副作用（含不补父 `paraId`） |
| C2 兄弟锚点写入 | 完成（待集成评审） | `insertReplyAnchors` 改为同段 `w:p` 直接子节点兄弟插入（子 start 紧跟父 start；子 end 与独立引用 `w:r` 依次紧跟父 ref run），C1/C2 指定测试及 core 416 项（单 C 分支）全绿 |
| A1 严格视图与签发 | 完成（待 A4 整体验证） | `MarkdownView.renderForEdit` + `ReadSnapshot` + `rendered.snapshot()`；旧 `MarkdownView.render` 不变；`CompilerPipelineTest` 27 项全绿 |
| A2 快照生命周期 | 完成（待 A4 整体验证） | `ReferenceContext` 快照存储/`publish`/`read`/`clearReadSnapshot` 与 `invalidate` 联动；`CompilerTools.readDocument` 构造响应后发布；`SessionToolsReopenTest`（6）+ `CompilerPipelineTest`（27）全绿 |
| MarkdownParser 列表剥注释 | 完成 | `MarkdownParser.java` 列表分支改为对 `lines[i]` 剥 `TRAILING_COMMENT`（保留前导缩进——`line` 已 trim 会丢 `level`，worker 实测拦截并修正），严格列表锚点恢复行尾内联与旧 `render` 一致；新增无缩进丢失回归测试 |
| A3 严格解析与对象身份 | 完成（已并入主检出） | `PatchEngine.applyFromRead(doc, ops, profile, dryRun, readSnapshot, currentGeneration)` + `PatchException.code()`（`ToolResultCode`）；严格 6 步顺序（缺参 `invalid_argument`→格式 `invalid_ref`→类型 `ref_type_mismatch`→快照归属/代次 `stale_ref`→未展示 `invalid_ref`→批前位置 `raw()` `==` `stale_ref`）；`table.set_cell` 读时越界/补白格 `invalid_argument`、读后换格 `stale_ref`；`preResolveParagraphOp` 先核锚点再查已删与独占；独占消息含拆批间重读；`PatchEngineTest` 63 项全绿 |
| A4 工具接通与测试迁移 | 完成（已并入主检出） | `editDocument` 调 `applyFromRead`；正式成功（含无位置）及执行期异常清位置快照、dry-run 与预检拒绝保留；`fillTemplate` 成功含零命中及异常清快照；`ToolResult.fail(e.code(), msg)` 预检后缀统一为「（已拒绝，文档未被修改）」（主会话收敛冗余文案并对齐 `SurfaceSwitchTest` 断言）；`@ToolDef`/`@ToolParam`/`@ToolCapability.examples`（3 条完整锚点示例且同段独占）更新，五参数与 17 个 `@NestedParamCapability` 不变；`CompilerToolsTest` 28 项、`SessionToolsReopenTest` 6 项全绿；A 分支 `-am test` core 432 + toolkit 360 = 792 项全绿；A0 六测试复跑全 PASS（`A0-rerun-CompilerToolsTest.xml`） |
| C3 | 完成 | `planCommentReply` 在存在且为根后调 `validateReplyTarget`，`NoSuchElementException` 与 `UnsupportedFeatureException`/`DocxOperationException` 转 `PatchException(INVALID_ARGUMENT)`（含 `op[i]`、`#id`、原因与恢复提示，不 catch 泛化 RuntimeException）；冲突记录挂在单次 `Snapshot`（`replies`/`deletes`/`cellEdits`），在 `applyInternal` 全部规划后、`dryRun` 返回前统一 `checkReplyConflicts`（两种模式、与顺序无关，含两 `op[i]`、`#id`、位置与拆批重读提示；`cell.paragraphs()` 只读取首段不建段）。C3 命令 `PatchEngineTest` 71 + `CompilerToolsTest` 32 = 103 全绿；主会话格式化 `SurfaceSwitchTest` 后全反应堆 `verify` BUILD SUCCESS |
| D1 / D2（提示词与非 spec 文档） | 完成（已实跑验证） | `AgentBridge`/`EvalRunner` compiler 提示同步完整锚点、读→预演→执行→重读、无位置省略 `anchor`、独占拆批重读、回复预检（顺带修正 `EvalRunner` 两处过时入口数注释）；`SurfaceSwitchTest`（9 项，含真实工具拒绝回执过 `slimWriteResult`）、`EvalRunnerTest`、`CapabilityContractTest`（完整锚点 examples + 五参数断言）全部实跑通过；5 份指定 docs 已更新（`docs/11` §6 历史评测 trace 保留原文，§3 加提案注记并新增 §6.19 现行契约节） |

## 全量验证与客户端交叉验证（提交前、规范沉淀前）

- **JDK 21.0.12.1** `mvn -B -ntp verify`：**BUILD SUCCESS**，Spotless check 全绿；Surefire XML 逐模块聚合：core **432**、toolkit **373**、examples **20**、demo **49**，合计 **874** 项（较首期 772 基线净增 **102**），0 失败、0 错误、**0 跳过**。日志 `/tmp/nondocx-p2-evidence/jdk21-verify-full.log`。
- **JDK 11.0.32**（`JAVA_HOME=~/.sdkman/candidates/java/11.0.32+1.1-tem`）`mvn -B -ntp verify`：**BUILD SUCCESS**，同样 **874 / 0 / 0 / 0**，Spotless 全绿。日志 `/tmp/nondocx-p2-evidence/jdk11-verify-full.log`。
- 工具数与签名：compiler 面 8 工具（7 regular + 1 review）、full 面 58（57 regular + 1 review）由 `SurfaceSwitchTest`/`EvalRunnerTest` 锁死通过；`edit_document` 五参数与 17 个 `@NestedParamCapability` 不变由 `CapabilityContractTest` 断言；能力清单 `capabilities.json` 由构建 `process-classes` 自动生成（未手改 `target`）。CI `.github/workflows/ci.yml` 未改。
- **LibreOffice Writer 客户端实测**（本机 `soffice` headless，隔离 profile；产物在 `/tmp/nondocx-phase2-evidence/`）：
  - `Docx.compare`（`前(第一章 总则),后(末条 附则)` vs 中间新增「第二条 适用范围」「第三条 定义解释」）生成 `compare-tracked.docx`，分别 `acceptAll`/`rejectAll` 保存：接受重开段落为 `[第一章 总则, 第二条 适用范围, 第三条 定义解释, 末条 附则]`，拒绝重开为 `["第一章 总则","","","末条 附则"]`（4 段含两空段）。LibreOffice 全部无报错打开并导出 PDF：`compare-accepted.pdf` 文本顺序正确；`compare-tracked.pdf` PNG 目视核对「第二条」「第三条」按新版顺序显示、带修订下划线与左侧修订竖线。
  - 多级回复 `comments-multilevel.docx`（A 收 B、C，B 收 D，共 4 条批注）：Java 原文件核对 `B.parent=0, C.parent=0, D.parent=1`、四个扩展部件与 `commentsExtended.xml` `paraIdParent` 完整；LibreOffice 无报错打开并导出 PDF（正文文字完整），另存 docx 后 4 条批注文本与作者均保留、正文 `commentRangeStart` 全为同段平级兄弟（不嵌套）。**LibreOffice 限制记录**：LO 的 DOCX 导出未保留 `commentsExtended.xml`/`commentsIds.xml`/`commentsExtensible.xml`（另存 zip 只剩 `word/comments.xml` 且重排了 `w:id`），因此经 LO 另存往返后线程 `parentId` 被压平——这是 LO 导出侧对现代线程扩展部件的处理限制，本库原始产物 XML 与线程断言完整正确。
  - Word / WPS 桌面客户端未安装（`wps`/`wpp` 不存在），未做 Word/WPS UI 实测。

## 规范沉淀（首轮代码+docs 独立评审通过后执行）

按 `nonllis-check spec` 门禁，由主会话完成：
- `.nonllis/spec/backend/poi-bridge.md`：
  - 更新 **N23**：`Comments.validateReplyTarget(String)` 公共只读入口、共享 `locateParentAnchor`（命名空间 URI/localName/`getAttributeNS`、DOM `==` 身份）、完整异常矩阵（`IllegalArgumentException`/`NoSuchElementException`/`UnsupportedFeatureException`/`DocxOperationException`）、DOM `createElementNS` + `insertBefore` 同段直接子节点兄弟插入规则（取代旧 XmlCursor 定位句）、仅成功路径补父 paraId、`A,C,B,D` 邻接顺序；保留原 8 用例历史测试数标注并补第二期根因（`toEndToken()` 停在元素内部 + `beginElement` 插入导致整族嵌套）、XmlBeans DOM 两个实测坑（`getObject()` 强转非类型化 DOM 抛 `ClassCastException`、`getTextContent()` 抛 `DomLevel3NotImplemented` → 用 `getNodeValue()`）、零副作用与容错读纪律、LO 另存丢线程部件提醒及当前测试规模（43 / 432）。
  - 更新 **N24** 第 3 点交叉警示（禁「`toEndToken()` 后直接 `beginElement`」写同级兄弟）与 **N26** 整段批注组合条（新回复独立直接子级零宽引用 run 与 `replaceRange`/同批组合验证）。
  - 新增 **N27**：`Docx.compare` LCS/区间倒序/区间首次改动前固定 `atEnd` 与 `result` 树后继 CTP `==` 建模正文下标（只计 `XWPFParagraph`/`XWPFTable`，跳过 SDT 非建模元素，禁按文字或含 SDT 原始下标）/从左到右递增 `insertAt` 或文末 `addParagraph()`/复杂段跳过不推进下标/空段占位置不写 `w:ins`/旧段下标不受影响原因，及不做段落标记修订、拒绝保留空段（`["前","","","后"]`）与命名空间 XML + 独立副本重开测试要求。
- `.nonllis/spec/backend/agent-single.md`：
  - 更新「α 写工具瘦身」边界（`slimWriteResult` 只保留 `parsed.message()`，不含 `[code]`/`suggestion`/`data`，预检失败恢复指引必须在 `message` 内）。
  - 修正 compiler surface 工具列表（6 个 `@ToolDef`）、compiler **7 regular + 1 review = 8** 与 full **57 regular + 1 review = 58** 计数及现行锁定测试名（废弃旧 6/5 入口现在时描述，历史有日期批次原文不动）。
  - 重写/扩充 `read/write 同构`（完整 `pN@viewId`/`tN@viewId` 与批注行、`MarkdownParser` 列表剥尾注释表达式须保缩进）、新增 `读取快照与严格寻址` 专条（`renderForEdit` 预算与截断/真标记登记/`ReadSnapshot` 与 `ReferenceContext` 分离及 `invalidate` 联动/严格 6 步解析与顺序/`table.set_cell` 三分支/失效矩阵/错误码结构化 `PatchException.code()`/无位置 op 规则/底层 `apply` 与 `render` 位置入口保留/迁移调用顺序），同步 `edit_document 原子性与范围结构预检`、`同锚点改文本独占`（拆批间重读与先核锚点后查重）、`header.set_text`、`comment.add`（完整段 anchor）、`read_document 批注元数据行`（严格 `pN@viewId`、单元格批注行不输出但已知 id 可回）、`comment.reply`（预检 `validateReplyTarget` + 与顺序无关的 `delete`/`table.set_cell` 首段冲突检查与允许同批对照、只回根批注）与 `fill_template`（零命中也清位置快照）。
- 规范写入后复验：`git diff --check` 通过；**JDK 21** 与 **JDK 11.0.32** 各跑一次仓库根 `mvn -B -ntp verify` 均 **BUILD SUCCESS**（core 432 + toolkit 373 + examples 20 + demo 49 = **874**，0 失败/0 错误/0 跳过，Spotless 全绿），日志 `/tmp/nondocx-p2-evidence/jdk21-verify-after-spec.log`、`jdk11-verify-after-spec.log`。

## 独立评审记录（全部 `agent=reviewer` 只读、新上下文、未用 `resumeFrom`，禁止再派发与 git 写）

模型选择说明：评审角色配置均为 `auto/auto` 无 `maxThinking`，主会话按 `subagent_models list` 候选以 `balanced` 策略选 `magpie/mac/workbuddy/kimi-k3.2-flash` + `thinkingLevel=high`（理由：第一期同配置评审已验证有效，本任务跨 core/toolkit 且含 OOXML/DOM 细节）；宿主回执均确认按该请求 model/level 派发并附通用「宿主实际值未确认」提示，如实记录。

1. **第一轮（代码/测试/注解/prompt/非 spec docs 候选，规范未写）**
   - runId：`del_8c0lcv_1bs3`；会话文件：`/tmp/acp-delegate/del_8c0lcv_1bs3.session.jsonl`；报告：`/tmp/acp-delegate/del_8c0lcv_1bs3.out`。
   - 结论：**`DONE FAIL`**（无 P0/P1 功能缺陷；代码本身经其独立对抗探针通过）。报 1 条 P2（`docs/07-toolkit.md` 误写单元格批注不能在 compiler 回复，实际按已知 `comment_id` 可回、仅批注观测行不在 `read_document`）和 1 条 P3（`docs/06-comments/03-authoring.md` 写 XmlCursor 机制而实现为 DOM `insertBefore`）。
   - 评审独立贡献：亲自跑 JDK 21 与 JDK 11 `mvn verify`（874 全绿）；在 `/tmp/review-p2-r1/` 自写探针实测弱引用 GC 可回收已清快照、含 `<w:sdt>` 文档比较后继定位正确、重复 `w:id` 批注条目工具层 `INVALID_ARGUMENT` 零写入、回复 XML `CTP.validate()=true`、`A,C,B,D` 兄弟结构与原 `XWPFRun` 身份保留；核实用户迁移链接全部未丢。
   - 主会话修复：按评审建议精确改上述 2 处 Markdown 文字（另全局 grep 确认 `docs/11` 命中仅在 §6.18 历史评测段内，按 PRD 保留原文），`git diff --check` 通过，JDK 21 `mvn -B -ntp verify` BUILD SUCCESS（874 全绿，`/tmp/nondocx-p2-evidence/jdk21-verify-after-r1-docfix.log`）。
2. **第一轮复审（修复后的代码 + 非 spec docs 候选，放行规范门禁）**
   - runId：`del_8cdft3_cl74`；会话文件：`/tmp/acp-delegate/del_8cdft3_cl74.session.jsonl`；报告：`/tmp/acp-delegate/del_8cdft3_cl74.out`。
   - 结论：**`DONE PASS`**（无 P0/P1/P2 缺陷，无新增 P3）。评审独立重跑 JDK 21 `mvn verify`（874 全绿，日志 `/tmp/review-p2-r1b/jdk21-verify.log`），自写 `ProbeCellReply.java` 实测单元格根批注经 `edit_document` `comment_id="#…"` 回复成功而 `read_document` 不输出其批注行，逐段核对相邻 docs 契约无新增错误。
3. **规范沉淀与复验**：见上节「规范沉淀」，两份规范均在 `del_8cdft3_cl74` PASS 后由主会话写入，并在写后完成双 JDK 全量 `verify`。
4. **最终全量独立评审（含两份规范的最终候选）**
   - runId：`del_8ckka4_a8ey`；会话文件：`/tmp/acp-delegate/del_8ckka4_a8ey.session.jsonl`；报告：`/tmp/acp-delegate/del_8ckka4_a8ey.out`。
   - 结论：**`DONE PASS`**（无 P0/P1/P2，无阻断问题；明确认可 `prd.md` A1/A2/A3、B、C1/C2、D 均可据实勾选，`D` 的提交动作在本次 PASS 后执行）。
   - 评审独立贡献：亲自跑 JDK 21 与 JDK 11 `mvn verify`（均 874 全绿，日志 `/tmp/review-p2-jdk21-verify.log`、`/tmp/review-p2-jdk11-verify.log`）；逐行核对 N23/N24/N26/N27 与 `agent-single.md` 各新增/修改段与代码一致（含自写探针复核 XmlBeans `DomLevel3NotImplemented`、`ElementXobj` 非 `XmlObject`、full regular=57/sub=1）；自写 `/tmp/review-p2-final/` 下 `EndToEndProbe.java`（`--release 11` 编译）在 JDK 21 与 JDK 11 运行均输出 `ALL_PROBE_OK`（完整覆盖读→不可变 ops 预演→正式执行→`stale_ref` 经 `slimWriteResult` 自含恢复→重读回复→XML 兄弟序与 `CTP.validate()`→`Docx.compare` accept/reject）；确认无现在时规范残留矛盾（`:265` 旧 6 入口属带日期历史批次且 `:287` 已声明废弃）。
   - 评审所列 3 条**非阻断 P3** 与处置（评审明确写明「主会话可选择原样保留并记录，无需因这些 P3 修改或复审」；为保持已验证通过候选字节不变、避免 PASS 证据失效，选择原样保留并在此记录）：
     1. `agent-single.md:346` 与 `docs/07-toolkit.md:265`「`planned` 含/保留完整输入锚点」对 `replace_text` 等含锚点描述成立；`insert` 的 `PlannedOp.describe()` 为 `"insert " + position + " " + describeBlocks`（不含 anchor，`start/end` 本身无锚点），执行与 `changed` 逻辑均正确。
     2. `agent-single.md:137` α 瘦身段写「所有预检拒绝」实指 op 级 `PatchException` 预检拒绝；`editDocument` 进入 `try` 前的工具级检查（`expected_generation` 不符走 `generationMismatchResult`、未知 `style_profile`）沿用原有 message（前者恢复建议在 `suggestion`），不影响零写入安全与严格寻址表。
     3. `CommentNodes.java:796` 一处行内旧注释残留「该 run 由 XmlCursor 创建」（公开 Javadoc/教程/N23 均已正确写 DOM），`poi-bridge.md` N27 一处用 `/replace` 简写段内修改（类内方法实名 `applyParagraphModification`）——均不影响行为。

## 未验证项与范围外记录（如实交付）

- **JDK 17 未本机实测**：本机仅安装 Temurin JDK 11.0.32 与 JDK 21.0.12.1（JDK 11/21 均已全量 `verify` 通过 874 项）；`.github/workflows/ci.yml` 的 `['11','17','21']` matrix 原样未改（`git diff` 为空）。
- **Word / WPS 桌面客户端未验证**：本机无 `wps`/`wpp`/Word，未做桌面 UI 人工检查。已用 LibreOffice Writer headless（打开、导出 PDF 文本与 PNG 目视、另存 docx）做交叉验证；LO 另存导出会丢现代线程扩展部件并压平 `parentId` 为 LO 导出侧限制（详见上文客户端节与 N23），原文件 XML 与四扩展部件由命名空间断言、schema `validate()` 与双 JDK 测试锁定。
- **未运行真实模型评测（`EvalMain`）**：真模型调用需外部凭据与额度授权，本轮未获授权；已验证确定性测试、compiler prompt 契约断言（`SurfaceSwitchTest`、`EvalRunnerTest`）、能力清单/示例契约（`CapabilityContractTest`）与 `comment-reply` 既有评测 seed/check 静态兼容性（`EvalTasksTest` 通过），不冒充模型成绩。
- **执行期故障注入未做**：执行期意外 `RuntimeException` 分支（清位置快照、返回「文档可能被部分修改」且不声称未修改）经代码审查确认，未在测试中注入中途写盘/POI 崩溃验证实际部分写入现场。
- **PRD 范围外事项按约未动**：demo `AgentBridge` 的 dirty 置位与自动保存时机（含 dry-run/预检失败置 dirty）未改；比较拒绝后的空段保留且不批量删空段；历史坏批注 XML 打开时不迁移；未引入长期持久 ID、内容版本锁、并发写支持或通用事务回滚；`MarkdownView.render`/`PatchEngine.apply` 底层位置入口原样保留。
- **用户迁移改动保护**：工作区 `.trellis`/`.codebuddy` 删除、`AGENTS.md`、`TODO.md`、`.gitattributes` 删除、`ShadingPattern.java`/`VerticalAlign.java` 注释链接、`.nonllis/spec/` 其它未跟踪迁移规范文件以及 4 个混合文件（`AgentBridge.java`、`docs/06-comments/03-authoring.md`、`docs/07-toolkit.md`、`docs/11-agent-authoring-architecture.md`）里的 `.trellis`→`.nonllis` 链接行均留在工作区未暂存；工作提交只含本任务文件与混合文件中仅属于本任务的 hunks（提交前用 `git diff --cached` 逐行核验）。
