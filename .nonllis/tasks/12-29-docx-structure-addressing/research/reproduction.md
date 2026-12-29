# 第二期复现证据（A0 / B0 / C0，改生产代码前实测）

记录时间：2026-12-29 · JDK 21.0.12.1（Temurin）· Maven 3.9.16 · 基线 HEAD `6f2cfc5`
任务：`12-29-docx-structure-addressing`（Tier: large）· [PRD](../prd.md) · [设计](../design.md)

## 方法与隔离环境

- 改生产代码前先在主检出跑基线 `mvn -B -ntp verify`：`BUILD SUCCESS`，测试 core **381** + toolkit **325** + examples **19** + demo **47** = **772** 项，0 失败、0 错误、0 跳过（与第一期归档基线一致），Spotless 通过。
- 为让 A、B、C 三条线并行写码与跑 Maven 时互不污染 `target/` 或交叉编译到对方半成品文件，主会话从 HEAD `6f2cfc5` 建三个独立分离 worktree：
  - `/tmp/nondocx-p2-wt-a`（A：toolkit）
  - `/tmp/nondocx-p2-wt-b`（B：core compare）
  - `/tmp/nondocx-p2-wt-c`（C：core comments）
- 各线均在各自 worktree 内先只加测试、不改生产代码运行复现命令，保存日志与 Surefire XML 后才改生产代码。原始日志与 XML 保留在 `/tmp/nondocx-p2-evidence/`，关键数值与失败断言固化如下。
- 所有测试选择命令均核对 Surefire `TEST-*.xml` 根属性 `tests > 0`，排除 `-Dsurefire.failIfNoSpecifiedTests=false` 导致的空跑。

## A0 · 旧锚点误删、裸锚点与混批（toolkit）

- Worktree：`/tmp/nondocx-p2-wt-a`
- 命令：`mvn -B -ntp -pl nondocx-toolkit -am -Dtest=CompilerToolsTest -Dsurefire.failIfNoSpecifiedTests=false test`
- 结果：`Tests run: 19, Failures: 6, Errors: 0, Skipped: 0`（Surefire XML `tests=19 failures=6 errors=0 skipped=0`）。**原 13 项既有测试全部通过**，新增 6 项全部按预期失败。
- 测试从真实 `read_document` 的 `data.markdown` 解析锚点（兼容改前 `p1` 与改后 `p1@<16hex>`，故 A4 后同一测试无需改断言直接复跑）。

| 新增失败测试 | 改前实测行为与失败原因 |
|---|---|
| `staleParagraphAnchorAfterStartInsertRejected` | 文档「甲、乙」，读得乙的旧锚点裸 `p1`；文首插「丙」后复用旧 `p1` 删除，旧代码返回 `success=true`，把位置 1 的「甲」误删成 `[丙,乙]`（断言 `success=false` 处失败：`Expecting value to be false but was true`） |
| `bareParagraphAnchorRejectedAsInvalidRef` | 未读取直接传裸 `"p1"` 删除，旧代码返回 `{"success":true,"code":"ok",...,"changed":["p1"]}`，未报 `invalid_ref` |
| `bareTableAnchorRejectedAsInvalidRef` | 直接传裸 `"t0"` 做 `table.set_cell`，旧代码返回 `success:true` 且 `changed:["t0"]`，未报 `invalid_ref` |
| `staleTableAnchorAfterWriteRejectedAndFreshAnchorHitsCorrectTable` | 正式写入后用旧表锚点 `t0` 做 `table.set_cell`，旧代码仍返回 `success:true`，未报 `stale_ref` |
| `mixedBatchWithStaleReadAnchorRejectedAtomically` | `ops=[insert end 追加, delete 旧乙锚点]`，`dry_run=true` 即返回 `dry-run 通过：将应用 2 个 op`（`planned` 含 `op[1] delete p1`），未整批拒绝 |
| `mixedBatchWithBareAnchorRejectedAtomically` | `ops=[合法追加, delete 裸 "p1"]` 的 `dry_run=true` 同样通过，未按 `invalid_ref` 整批拒绝 |

- 原始证据：`/tmp/nondocx-p2-evidence/A0-repro.log`、`/tmp/nondocx-p2-evidence/A0-repro-TEST.xml`。

## B0 · `Docx.compare` 连续插段顺序（core）

- Worktree：`/tmp/nondocx-p2-wt-b`
- 命令：`mvn -B -ntp -pl nondocx-core -Dtest=DocxCompareTest test`（均经公开 `Docx.compare(Path,Path[,author])` 临时文件入口）
- 结果：`Tests run: 21, Failures: 3, Errors: 0, Skipped: 0`（Surefire XML `tests=21 failures=3 errors=0 skipped=0`）。原 17 项既有测试全过；新增 4 个独立测试方法中 **3 项失败、1 项改前已通过**。

| 新增测试（独立方法，接受/拒绝分开） | 改前状态 | 实测结果 |
|---|---|---|
| `compareConsecutiveInsertionsAcceptKeepsNewOrder` | **FAIL** | `前,后` vs `前,甲,乙,后` 接受并保存重开后为 `["前","乙","甲","后"]`，期望 `["前","甲","乙","后"]` |
| `compareConsecutiveInsertionsAroundTableAcceptKeepsNewOrder` | **FAIL** | 表格场景接受后为 `["前","乙","甲","后"]`（同样逆序） |
| `compareConsecutiveInsertionsXmlKeepsInsTextAuthorAndOrder` | **FAIL** | 命名空间 DOM 检查输出 `document.xml`：第 2 个段落的 `w:ins` 文字期望 `"甲"` 实际 `"乙"`（`w:ins` 顺序 `乙,甲`） |
| `compareConsecutiveInsertionsRejectLeavesEmptyParagraphsWithoutChanges` | **改前已 PASS（如实记录，不算复现失败）** | 拒绝保存重开后即为 `["前","","","后"]` 且无 `w:ins`/`w:del` 与待处理修订；符合既有拒绝口径，B1 后仍通过 |

- 原始证据：`/tmp/nondocx-p2-evidence/B0-repro.log`、`/tmp/nondocx-p2-evidence/B0-repro-TEST.xml`。

## C0 · 批注回复 XML 嵌套与坏父锚点写入（core）

- Worktree：`/tmp/nondocx-p2-wt-c`
- 命令：`mvn -B -ntp -pl nondocx-core -Dtest=CommentsReplyThreadsTest test`
- 结果：`Tests run: 19, Failures: 11, Errors: 0, Skipped: 0`（Surefire XML `tests=19 failures=11 errors=0 skipped=0`）。原 8 项既有测试全过；新增 11 项断言全部失败（0 error）。

| 失败项 | 改前实测 |
|---|---|
| `replyWritesSiblingAnchorsInBodyParagraph` | `endR.getParentNode()` 与段落 `w:p` DOM 不是同一对象（子 `commentRangeEnd` 落进父引用 `w:r` 内） |
| `replyWritesSiblingAnchorsInTableCellParagraph` | 表格单元格段落同样发生嵌套，非 `w:p` 直接子节点 |
| `replyRejectsBadParentAnchorWithZeroSideEffects` 9 个 `@ParameterizedTest` 用例 | 缺失起点、缺失终点、缺失引用、引用 run 混入文字、起点重复、跨段锚点、顺序颠倒、起点内嵌套元素、第一期嵌套错误样本——**9 种全部未抛期望异常**，消息均为 `Expecting code to raise a throwable`，旧 `reply` 全部继续写入 |

- 实测改前错误 XML 片段（命名空间前缀省略重排，结构来自 `C0-bad-fragment.xml`）：

```xml
<w:commentRangeStart w:id="0">
  <w:commentRangeStart w:id="1"/>
</w:commentRangeStart>
<w:r><w:t>正文</w:t></w:r>
<w:commentRangeEnd w:id="0"/>
<w:r w:rsidR="…">
  <w:commentReference w:id="0"/>
  <w:commentRangeEnd w:id="1">
    <w:r w:rsidR="…"><w:commentReference w:id="1"/></w:r>
  </w:commentRangeEnd>
</w:r>
```

- 原始证据：`/tmp/nondocx-p2-evidence/C0-repro.log`、`/tmp/nondocx-p2-evidence/C0-repro-TEST.xml`、`/tmp/nondocx-p2-evidence/C0-bad-fragment.xml`。

## 派发与模型选择记录

- Delegation 状态：`on`（`nonllis delegate status codex` → `codex on`）。子代理均只读任务材料与各自 worktree，禁止再派发、禁止 git 写操作；主会话独占任务生命周期、合并、提交与日志。
- 角色配置均为 `auto/auto`、无 `maxThinking` 上限。按候选清单 `subagent_models list` 以 `balanced` 策略选择 `magpie/mac/workbuddy/kimi-k3.2-flash` + `high`（理由：第一期同配置完成实现与评审；三片均涉及 POI/XmlBeans 状态与 OOXML 结构不变量）。宿主回执均显示按该请求派发并附「宿主实际值未确认」通用提示，如实记录。
- 首轮并行 runId：
  - A 第一阶段（A0–A2）：`del_8apcqo_a5lj`
  - B（B0–B1）：`del_8apcpe_7fi9`
  - C（C0–C2）：`del_8apcqa_viyz`
  - 只读文档/提示同步审计 researcher：`del_8aps95_794e`
