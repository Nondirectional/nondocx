# 第二期 · 稳定寻址、文档比较顺序与批注回复结构

Tier: large

[技术设计与分工](design.md) · [三例复现及脚本](research/baseline.md) · [第一期路线](../archive/2026-12/12-29-docx-edit-fidelity/research/roadmap.md)

## Goal

让 Java 调用者和 Agent 连续编辑已有 DOCX 时能确认每次写入的目标，让审阅者接受修订后看到正确的条款顺序，并让批注回复保留有效的正文锚点和线程关系。

## Requirements

沿用用户选择的 Q1=A，优先避免误改并保留原文结构。A、B 来自第一期路线第 2 项，C 来自第一期实施时发现的 XML 缺陷。下列 Java 位置按 `main@6f2cfc5` 工作区定位，包根为各模块 `src/main/java/io/github/nondirectional/docx/`。

- 范围总览：A1/A2 稳定锚点与预检边界，B 比较连续插段顺序，C 回复正文层级与父锚点校验，D 消费端与规范交付（明细见下表）。

| 编号 | 优先级 | 要求与依据 |
|---|---|---|
| A1 | P0 | **让读取结果决定可编辑的目标。** `read_document` 为每次读取生成一组 `p1@读取标识`、`t0@读取标识`，只允许使用本句柄最近一次成功读取中完整输出的锚点。`edit_document` 按读取时的对象身份校验，旧位置被另一段、另一表或另一单元格占用时整批拒绝。见 `toolkit/compiler/MarkdownView.java:74–112,264–296`、`toolkit/compiler/PatchEngine.java:538–558,1261–1305` |
| A2 | P0 | **守住预检边界。** 预演和执行共用校验。成功写入、潜在部分写入、重新读取、替换或关闭文档后，旧锚点失效。单批中先插段再编辑，仍命中批前选定对象。保留第一期对同段文本操作、超链接和修订的限制。见 `toolkit/CompilerTools.java:169–195,335–388,429–467`、`toolkit/ToolkitToolContext.java:220–248`、`toolkit/SessionTools.java:180–217` |
| B | P0 | **连续新增条款保持原顺序。** `Docx.compare` 的段首、中间、表格之后和文末新增段落按新版顺序进入修订，旧表格、未修改的段落和现有样式规则保留。见 `core/Docx.java:119–159`、`core/internal/compare/DocumentCompareSupport.java:36–84,140–165` |
| C | P1 | **修复新写回复的正文层级。** 父子批注的起点、终点与各自的引用 run 都在同一段下。父锚点缺损、歧义或同批会破坏父位置时，提前拒绝回复。保持 Java 多级回复、编译器只回复根批注及既有线程元数据。见 `core/api/comment/Comments.java:107–161`、`core/internal/poi/CommentNodes.java:512–552,563–717`、`toolkit/compiler/PatchEngine.java:952–995` |
| D | 交付 | **让所有调用方能迁移。** 同步工具注解、示例、能力清单来源、demo 和评测提示、教程及规范。展示读、预演、执行、重读的完整过程。见 `demo/AgentBridge.java:285–312,451–490`、`examples/eval/EvalRunner.java:74–100`、`docs/07-toolkit.md:259–278,333–347` |

**兼容性决策**　使用位置锚点的实验性编译器工具调用方及直接调用 `CompilerTools.editDocument` 的 Java 代码都要迁移。裸 `p1`、`t0` 无法证明来自哪次读取，明确拒绝。保留五参数方法、现有工具集和 `expected_generation`。无位置操作仍可直接执行，若误带非空 `anchor` 则提示移除或明确插入位置。Java 底层 `MarkdownView.render` 与 `PatchEngine.apply` 仍支持单次调用时的位置编号，调用者自行保证数据新鲜。迁移例子见 [设计第 1 节](design.md#contract)。

**范围外**　不引入长期持久 ID、内容版本锁、并发写支持或通用事务。不修改模板替换算法、demo 脏标记与保存时机，不扩展比较支持的文档结构，不实现段落标记修订或自动清理空段，不批量修复历史批注，不新增 Agent 工具、拆模块或升级依赖。失败零写入只覆盖可预见的预检拒绝。

## Acceptance Criteria

- [x] **A1 旧段落与旧表格。** 从真实响应读到“甲、乙”中乙的锚点，在文首插丙后，即使传入正确代次，复用旧值也返回 `stale_ref`，仍是“丙、甲、乙”。重读后删乙恰得“丙、甲”。对两张表、删除行后坐标被另一格占用及相同文字替换对象分别复测，错误目标零改动。
- [x] **A2 生命周期和可见性。** 覆盖新读替换旧读、跨句柄、跨 toolkit 同名句柄、关闭、重开、重新编译、填模板、截断和未展示编号。裸值、伪造编号、越界、类型错误、代次错误按设计返回。消息经 demo 精简后仍能看见失败项、未修改和恢复方法。重读仅淘汰同一文档的旧快照。
- [x] **A3 批次安全。** 合法预演后复用同一份不可变 ops 能执行，批内插入后仍编辑原对象。合法追加后接失效锚点，预演和执行都无部分改动。允许无位置操作单独执行。第一期不支持结构用新锚点进入原校验，原拒绝原因、同段独占与保真断言仍有效。
- [x] **B 比较。** 对“前、后”与“前、甲、乙、后”分别接受、拒绝并保存重开。接受得到“前、甲、乙、后”，拒绝得到“前、空段、空段、后”，两者均无本次待处理修订。覆盖首尾、空文档、多处间隙、重复锚点、表格和跳过复杂段，检查作者、文字样式、旧表相对位置及输入文件未变。
- [x] **C1 成功回复。** 正文与单元格段落都测根批注、多个回复及 Java 二级回复。保存重开后逐 ID 校验正文直接子节点、独立引用 run、批注条目、作者、线程和扩展部件。原文、原 run 引用、后续普通范围替换仍正常。编译器可用 `#N` 回复根批注并重读。
- [x] **C2 拒绝回复。** 对父锚点缺失、重复、跨段、嵌套及同批破坏父位置的输入，Java 单次调用或编译器整批预检按各自契约拒绝。核对原正文、父属性、批注数、部件、关系和已成功的未保存改动均未变。历史文档仍能容错读取。
- [x] **D 交付。** 编译器模式仍为 8 个工具，full 模式仍为 58 个。运行 `mvn -B -ntp verify`，与首期归档的 772 项基线逐模块核对测试数、失败与跳过。记录 JDK、客户端及模型验证的实际覆盖情况。独立评审通过后才提交实施改动。

## Plan

以下预算用于获批后的实施。A、B、C 的初始回归可并行。A 和 C 共享的 `PatchEngine` 由同一人整合。每片运行所列命令并确认目标用例实际执行。标为复现的切片先保留符合预期的失败证据，后续切片复跑至通过。

| 切片 | 预算 | 任务与验证命令 |
|---|---:|---|
| A0 | 30 分钟 | 复现旧锚点误删、错表和混批。`mvn -pl nondocx-toolkit -am -Dtest=CompilerToolsTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| B0 | 20 分钟 | 复现连续插段，分开记录接受与拒绝。`mvn -pl nondocx-core -Dtest=DocxCompareTest test` |
| C0 | 25 分钟 | 复现回复 XML 嵌套和坏锚点写入。`mvn -pl nondocx-core -Dtest=CommentsReplyThreadsTest test` |
| B1 | 40 分钟 | 固定每段差异的后继对象，验证表格、尾部和多间隙。`mvn -pl nondocx-core -Dtest=DocxCompareTest,TrackedAuthoringTest test` |
| A1 | 40 分钟 | 渲染带读取标识的视图，测试截断与旧 Java 渲染。`mvn -pl nondocx-toolkit -am -Dtest=CompilerPipelineTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| A2 | 35 分钟 | 存储、替换和释放读取快照，验证句柄隔离。`mvn -pl nondocx-toolkit -am -Dtest=SessionToolsReopenTest,CompilerPipelineTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| A3 | 45 分钟 | 加入严格解析，检查段落、表格和单元格的对象身份，复用现有计划器。`mvn -pl nondocx-toolkit -am -Dtest=PatchEngineTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| A4 | 45 分钟 | 接通工具的读写、失效与错误回执，迁移工具层测试，复跑 A0。`mvn -pl nondocx-toolkit -am -Dtest=CompilerToolsTest,SessionToolsReopenTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| C1 | 40 分钟 | 在 core 增加共享父锚点检查，验证拒绝路径及零副作用。`mvn -pl nondocx-core -Dtest=CommentsReplyThreadsTest,CommentsTest test` |
| C2 | 45 分钟 | 修复兄弟节点插入，核对线程、引用和重开，复跑 C0。`mvn -pl nondocx-core -Dtest=CommentsReplyThreadsTest,CommentsInfrastructureTest,CommentsAuthoringTest,ParagraphTest test` |
| C3 | 35 分钟 | 合并 A4、C2 后接入回复预检和混批冲突检查。`mvn -pl nondocx-toolkit -am -Dtest=PatchEngineTest,CompilerToolsTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| D1 | 35 分钟 | 同步工具示例、提示词与清单契约。`mvn -pl nondocx-demo,nondocx-examples -am -Dtest=CapabilityContractTest,SurfaceSwitchTest,EvalRunnerTest,EvalTasksTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| D2 | 30 分钟 | 更新教程、规范和迁移说明，校对入口与测试。`git diff --check` 和 `mvn -B -ntp verify` |
| D3 | 30 分钟 | 记录兼容验证与未验证项，核对交付范围。`git status --short` 和 `git diff --stat`。按 large 流程对最终候选另开上下文独立评审，修复后复验复审 |

## Decisions

本稿交给后续实施 Agent。任务名 `12-29-docx-structure-addressing`，当前处于规划阶段。明确批准后按完整名称接续，批准范围为本 PRD 与配套设计及必要的本地提交。第一期路线中其余事项另行安排。
