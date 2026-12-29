# 切片 1 改前复现记录

- 时间：2026-12-29
- JDK：OpenJDK 21.0.12.1（Maven compiler release 11）· POI 5.2.5
- 状态：生产代码零改动；仅修改 `TrackedAuthoringTest`、`PatchEngineTest`、`CompilerToolsTest` 新增回归测试（含 `-` 列表项的 `prd.md` 启动门禁格式调整）。
- 注：新增用例最初误用 Java 14+ switch 表达式与漏声明 `InvalidFormatException` 各修正一次，随后编译通过并进入测试执行。

## 基线确认（改测试前）

- `mvn -B -ntp -pl nondocx-core -Dtest=TrackedAuthoringTest test`：23 项通过，0 失败。
- `mvn -B -ntp -pl nondocx-toolkit -am -Dtest=PatchEngineTest -Dsurefire.failIfNoSpecifiedTests=false test`：46 项执行通过（`nondocx-toolkit` 模块确认执行 PatchEngineTest 46 项，非跳过）。

## 新增回归后改前运行（预期失败）

1. `mvn -B -ntp -pl nondocx-core -Dtest=TrackedAuthoringTest test`
   - 结果：`Tests run: 27, Failures: 4, Errors: 0, Skipped: 0`（实际执行 `TrackedAuthoringTest` 27 项）。
   - 失败明细（4 个新用例全部失败）：
     - `wholeRunReplaceTrackedKeepsPositionAuthorAndFullStyle`（F1）：期望子节点 `[r, del, ins, r]`，实际 index1=`r`、index2=`del`、index3=`ins`（del/ins 落到段末）。
     - `wholeRunAddDeletionKeepsPositionOnAcceptAndReject`（F2）：期望 `[r, del, r]`，实际 index1=`r`、index2=`del`。
     - `wholeRunDeletionPreservesMultiTextTabAndEmptyRunsOnReject`：期望拒绝恢复 `"前 甲\t乙 后"`，实际 `"前后\t 甲乙 "`（`t→delText` 逆序移到尾部、`restoreDelTextToT` 再逆序追加到 `tab` 之后）。
     - `multipleWholeRunCallsOnSameParagraphDoNotInvalidateSiblings`：期望接受后 `"新AB新C"`，实际 `"B新A新C"`。
2. `mvn -B -ntp -pl nondocx-toolkit -am -Dtest=PatchEngineTest -Dsurefire.failIfNoSpecifiedTests=false test`
   - 结果：`Tests run: 52, Failures: 5, Errors: 1, Skipped: 0`（报告 `Running io.github.nondirectional.docx.toolkit.compiler.PatchEngineTest`，52 = 原 46 + 新 6，确认未跳过）。
   - 失败明细（6 个新用例全部失败/报错）：
     - `replaceTextMatchResultIsInvariantToRunSplits`（F3）：`"甲|甲"` 期望 `"乙乙"`，实际 `"乙甲"`。
     - `replaceTextAcrossRunsPreservesNeighborsStylesAndRefs`（F4）：warnings 非空，含 `"replace_text p0 跨 run 命中，段落已重建为单 run（段内直接格式丢失，段落属性保留）"`。
     - `replaceTextFormattedAcrossRunsDoesNotBleedIntoNeighbors`（F4 格式）：前缀 color 期望 `"112233"`，实际 `null`（被整段重建洗掉）。
     - `overlappingFindUsesNonOverlappingLeftToRightOccurrences`（F5）：ERROR `IllegalArgumentException: tracked replacement 范围无效:[0,2),文本长度=1`（已先写入右侧重叠修订）。
     - `hyperlinkParagraphPreflightRejectsWholeBatchInBothModesWithoutWrite`（F6）：`Expecting code to raise a throwable`（dryRun=true 直接通过，未抛 PatchException）。
     - `unsupportedStructureAndRangeEdgesAreRejectedAtPreflightWithoutWrite`：图片段 `replace_text` 预检 `Expecting code to raise a throwable`。
3. 补充 `mvn -B -ntp -pl nondocx-toolkit -am -Dtest=CompilerToolsTest -Dsurefire.failIfNoSpecifiedTests=false test`
   - 结果：`Tests run: 13, Failures: 1, Errors: 0, Skipped: 0`。
   - `editDocumentUnsupportedParagraphFailsInDryRunAndExecuteWithoutWrite`（F6 工具层）：`dryRun=true 应返回失败` 期望 true 实际 false（预演成功而非 INVALID_ARGUMENT 拒绝）。

## 根因探针补充（POI 5.2.5 字节码与 JShell 实测）

- `XWPFParagraph.getText()` 遍历 `iruns`：对 `XWPFRun` 仅当 `getDelTextArray().length == 0` 时拼接 `xRun.toString()`（`XWPFRun.text()` 会拼接 `CTText`，只排除 `instrText`）。POI 5.2.5 `getRuns()`/`getIRuns()` 在 reopen 或 `XWPFParagraphCacheBridge` 重建后包含 `<w:ins>`/`<w:del>` 内的 run。
- 刚 `addComment` 后 `CTP` 末尾的 `commentReference` run 不在 `getRuns()`/`getIRuns()` 缓存中，reopen 后在缓存中——故 `deleteTrackedRange`/`replaceTrackedRange` 的 `working.sizeOfRArray() != runs.size()` 在 `comment.add` 后执行期必误报，不能用作映射校验。
- `XmlCursor.setName(QName)` 可将 `w:t` ↔ `w:delText` 原地改名：保持子元素相对位置（含 `w:tab` 夹在中间）、保留 `xml:space="preserve"`、不 `moveXml` 断连，typed `getTList()`/`getDelTextList()` 立即正确。
- 在锚点 `CTR` 的 cursor（START token）上 `insertElement(r)` + `toPrevSibling()` + `getObject()` 可按正向循环把多个新 `<w:r>` 依次插入锚点之前且不产生断连句柄（无需 `moveXml`）；配合 `XWPFParagraphCacheBridge` 对 `runs`/`iruns` 仅替换被消费区间的 `XWPFRun` 条目，可保留范围外 `XWPFRun` 实例身份（`RunRef` 可解析）并让 live `text()` 立即正确。
