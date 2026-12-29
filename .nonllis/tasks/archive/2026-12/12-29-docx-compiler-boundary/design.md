# 第五期技术设计 · 编译器边界与补丁目标解析

2026-12-29 · 已批准 · [PRD](prd.md) · [方案比较与实测](research/architecture.md)

## 1. 选定的边界

根据已确认的 Q1 选项 A，本期保留四个 Maven 模块。通过隔离编译检查源码依赖，再用独立 JVM 验证实际 JAR 的纯 Java 调用链。toolkit 的默认 Maven 依赖仍包含 `chain`。

当前的 Java 调用者和 Agent 在 `PatchEngine` 汇合。引擎既要认出“读取时的第二段”，又要安排“先插入一段，再改原来的第二段”。前者只依赖读取快照和批前文档，后者还需要批次内的操作和冲突信息。把两者分开，才能独立核对哪些情况必须拒绝写入。

```text
Java 示例 ──────────────────────────┐
Agent → CompilerTools ──────────────┤
                                    ↓
               MarkdownParser / DocumentCompiler
               MarkdownView / PatchEngine → PatchTargets
               TemplateFiller / StyleProfile
                       ↓                  ↓
               core 与 POI          ReadSnapshot、ToolResultCode
```

图中箭头表示调用或类型依赖。`PatchTargets` 位于 `io.github.nondirectional.docx.toolkit.compiler` 包内，可复用 `PatchEngine.PatchException`。现有对外名称保持不变。`compiler/` 全目录进入隔离编译，包括不在示例里调用的 RenderPreview。工具注册、JSON 编解码、能力清单、会话状态和恢复实现均在边界外。

选择这一切分点有两个理由。第一，段落与表格都需要同一套签发和身份判断，代码分散在引擎首尾及 `table.set_cell` 中。第二，已有完整的公共入口回归测试，可以逐项验证移动前后行为。暂不分拆各个 op 的计划类，避免同时改动执行闭包、批注冲突和修改次序。

## 2. 重构步骤和内部契约

### 2.1 只移动目标判断

新增包内 `final class PatchTargets`，每次 `applyInternal` 独占，构建后索引只读。不开公共构造器，不持有跨批缓存，不修改 POI 对象。内部方法草案如下。

```java
static PatchTargets positional(Document doc)
static PatchTargets strict(Document doc, ReadSnapshot read, long generation)
boolean isStrict()
Paragraph requireParagraph(String anchor, int opIndex)
Table requireTable(String anchor, int opIndex)
void checkStrictTableCell(Table table, String anchor, int row, int col, int opIndex)
```

- `apply` 和两个 `applyFromRead` 的公开签名保持原样。在 `applyInternal` 入口保留显式的模式信息，可沿用私有 `ReadContext` 作为传参对象。空 ops 的拒绝和默认样式选择仍早于建索引。`ctx == null` 走 positional，存在 ctx 时即使其 read 为 null 也走 strict。
- 将 `FULL_ANCHOR_PATTERN`、段落和表格映射、`checkStrictAnchor`、两种 require 路径及 `checkStrictTableCell` 整体移入新类。单次遍历 `doc.bodyElements()`，段落和表格各自从 0 编号，保存批前活对象。禁止每条 op 重扫或执行中按新位置查找。
- 原私有 `Snapshot` 留下 doc、targets 与 replies、deletes、cellEdits。`planOp` 仍先 trim，后续用 `snapshot.targets.isStrict()` 判模式，定位都经 targets。`preResolveParagraphOp` 中严格模式先核目标、再查前序删除、最后声明文本独占。保留短位置模式原有次序。`comment.reply` 仍按批注 id 查 doc。
- `planTableSetCell` 保留“取表 → 解析行列 → 严格格校验 → 取 text → 现表范围检查 → 记录首段”的顺序。只读预检不创建空格首段。执行阶段处理原有计划对象。删除重复的旧定位代码，避免出现两套错误消息。

### 2.2 必须保留的判断顺序

以下为目标解析层的判断。工具层仍在调用引擎前检查句柄和 expected_generation。沿用既有异常类型、字段、操作序号和面向调用者的修正提示。

| 顺序 | 输入或条件 | 预期 |
| --- | --- | --- |
| 1 | 严格模式缺少必需锚点或为空 | `INVALID_ARGUMENT` |
| 2 | 裸位置、非法格式、前导零或不完整 token | `INVALID_REF` |
| 3 | 合法格式但段落与表格类型不符 | `REF_TYPE_MISMATCH` |
| 4 | 无快照、文档 raw 身份不同、generation 或 viewId 不同 | `STALE_REF` |
| 5 | 当前视图没有完整签发该项，含截断 | `INVALID_REF` |
| 6 | 批前原位置缺失、移位或 raw 对象被替换，哪怕文本相同 | `STALE_REF` |
| 7 | 读时格坐标越界、补白格或未投影格 | `INVALID_ARGUMENT` |
| 8 | 原本投影的格在批前已消失或换成别的对象 | `STALE_REF` |

短位置入口仅匹配原位置键，保留原错误语义。无位置操作按既有规则校验冗余 anchor。跨文档检查比较对象身份，避免按文本、哈希或 docId 猜测。Java 严格入口没有当前 docId 参数，由调用方选择对应快照。相同对象与代次下，若调用者把旧快照与旧 token 成对传回，引擎无法自行得知有更新的读取。

### 2.3 保持执行和恢复职责

```text
校验 ops → 建一次批前索引 → 逐项计划 → 检查整批回复冲突
                                     ├─ dryRun → 返回 planned
                                     └─ 正式 → beforeExecute 一次 → 逐项执行
```

预检抛 `PatchException`，文档零写入。提供回调时，只有全部预检通过且正式执行才调用。回调失败保留原异常。进入执行循环后运行时异常包装为 `PatchExecutionException`，保留零基 opIndex 与原因。直接调用可能已写入部分内容，示例遇错丢弃工作文档。工具端沿用 `CompilerTools` 与 `BatchRecovery` 备份和恢复，保留上一批未保存修改。代次、读取失效和真实写入计数不下沉到编译器。

## 3. 同一份 Java 示例，两种运行环境

`CompilerExample` 仅用公开 API。主程序调用可测试的示例方法，显式校验结果，失败抛异常使进程非零退出。测试复用该方法。无需下载模型、启动 Office 或写入用户的文件。

| 步骤 | 输入与动作 | 断言 |
| --- | --- | --- |
| 创建 | `MarkdownParser.parse` 解析“原价 {{amount}} 元”和“备注：原价以报价单为准”，中间留一个空行。用 `StyleProfile.builtin("plain")` 和 `DocumentCompiler.compile` 建文档 | 两段均包含“原价” |
| 选择 | `MarkdownView.renderForEdit(doc, 10000, "quote", 1L)`。从 `snapshot().paragraphs()` 按 entry 的 index 找到正文与目标全文相等的唯一一项 | 未找到、多项或视图不完整即停止。取签发的 key，禁止拼接或选第一个近似值 |
| 预演 | 构造一条 `replace_text`，传入所选 anchor、`find=原价`、`text=含税价`。调用 `applyFromRead`，dryRun 为 true | planned 一项，changed 为空，两段原文不变 |
| 执行 | 保持文档与快照不变，将相同操作正式执行 | changed 仅含选中的 token，应用一项。调用方丢弃旧快照，再编辑须重新读取 |
| 填充重开 | `TemplateFiller.fill(doc, Map.of("amount", 100))`。内存保存并用 `Docx.open` 重开，在 try-with-resources 中关闭两份文档 | `writeApplied()` 为 true，`placeholdersFilled()` 为 1。第一段“含税价 100 元”，第二段逐字不变 |

失败对照放在 `PatchEngineTest`，复用已有测试夹具。把第一份文档的合法 token 与快照用于内容相同的另一文档，期望 `STALE_REF`。再把合法首项与使用裸 `p1` 的第二项放入同一个严格批次，两种执行模式均报 `INVALID_REF`，指出 `op[1]`，回调零次，两个段落都没改动。已覆盖的矩阵沿用 `PatchEngineTest.java:2862–3307,3545–3660,3965–4165`，仅补缺失组合。

## 4. 依赖检查

现有 examples Maven 测试拥有整个 toolkit 类路径。为检测误引入的工具依赖，新增 `scripts/check-compiler-boundary.sh`，由现有 Ubuntu CI 各 JDK 在 `verify` 后调用。用 Bash 严格错误处理、独立临时目录和退出清理。只读当前构建的 JAR，不使用 `install`、用户已安装的同版项目包或测试报告。

1. **准备类路径。** 从本次构建分别定位 core、toolkit 主 JAR，排除 sources、javadoc、tests 和 original，缺失或匹配多个则失败。对 core 单独调用以下命令，`work` 是绝对路径。只读输出中的 runtime JAR，显式指定 classpath 和空 sourcepath，拒绝空路径项、项目 classes 和测试目录。

```sh
mvn -B -ntp -pl nondocx-core org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
  -DincludeScope=runtime -Dmdep.outputFile="$work/core.cp"
```

2. **隔离编译。** 递归列举 `compiler/**/*.java`，追加 `ref/ReadSnapshot.java` 与 `result/ToolResultCode.java`。以 `javac --release 11 -encoding UTF-8 -proc:none -sourcepath "$work/empty"` 编译，classpath 仅有 core 主 JAR 和上一步的 runtime 依赖，输出到全新目录。禁止将 toolkit 主 JAR、完整源码树、测试类路径或当前目录加入。新增文件自动纳入。若出现新的反向依赖，修复调用方向或重新评审边界。
3. **验证检查有效。** 正向编译成功后，在临时目录放一份相同包的对照源文件，方法返回类型引用完整限定的 `io.github.nondirectional.docx.toolkit.DocxToolkit`，方法体只返回 null。用相同隔离参数单独编译，必须失败且诊断点名 DocxToolkit。禁止修改仓库源码来模拟故障。
4. **验证交付产物。** 另建空输出目录，用 core 主 JAR、core runtime、toolkit 主 JAR 编译同一份 CompilerExample，启动新 JVM。严禁混入第 2 步的临时 class、Maven 测试类路径或 examples 的其他类。用临时启动器在同一 JVM 中检查 `com.non.chain.tool.ToolDef`、`com.fasterxml.jackson.databind.ObjectMapper`、`com.openai.client.OpenAIClient` 逐个加载均抛 `ClassNotFoundException`，接着调用示例主程序。其他错误一律向外传播。避免把“缺失依赖”的断言写进常规示例。
5. **界定证明范围。** 编译证明静态引用在允许范围内，隔离进程证明这一条调用链。反射、动态插件、其他工具以及 LibreOffice 预览不在该运行保证内。README 和工具文档给出从仓库根目录运行 `mvn -B -ntp verify && bash scripts/check-compiler-boundary.sh` 的步骤，同时说明标准 Maven 消费仍传递 core 和 chain。

## 5. 验收与回退

| 证据 | 通过条件 |
| --- | --- |
| `PatchEngineTest` 与 `CompilerExampleTest` | 第 2、3 节矩阵通过，新增特征测试在移动前后结果相同 |
| `CompilerBatchIsolationTest`、`CompilerWriteCountIntegrationTest`、`BatchRecoveryTest`、`CompilerToolsTest`、`TemplateFillerTest` | 回滚、快照、计数与模板缺字段重试没有回归 |
| `CapabilityContractTest` 和 `capabilities.digest` | 比较同一 JDK、同一输入下重构前后摘要。现有产物为 `d22cb4466edbb00e2f1e8de19dfb6aeabfe055ebe79f409fe0b4f2f0730de579`。不逐字比较带时间戳的 JSON |
| 公开 API 与依赖 | 对已有公开 compiler 类型及公开嵌套类型对照 `javap -public -s`。用[评估中的命令](research/architecture.md)复核 runtime 树。模块、坐标、传递关系、公开描述符不变 |
| JDK 矩阵 | 11、17、21 各执行全量 verify 和脚本。留存环境、结果、失败原因与独立评审结论 |

若身份判断、错误顺序或回调次数发生偏差，先撤回本期解析器提取，保留能复现偏差的用例。若隔离编译失败，先区分生产依赖回边和脚本类路径污染，禁止用完整 toolkit 类路径让编译通过。没有持久化数据迁移。`docs/07-toolkit.md` 已有其他工作区改动，实施时仅纳入本期依赖说明相关差异。
