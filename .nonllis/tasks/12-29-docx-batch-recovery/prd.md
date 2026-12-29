# 第三期 · 批次失败恢复与文档安全保存

Tier: large

[技术设计与实施分工](design.md) · [复现脚本与成本初测](research/baseline.md) · [路线图第 3 项](../archive/2026-12/12-29-docx-edit-fidelity/research/roadmap.md) · [第二期交付记录](../archive/2026-12/12-29-docx-structure-addressing/implement.md)

## Goal

让 Java 调用者和 Agent 在同一份文档上连续编辑时，失败批次不留下半成品，之前成功的修改仍可保存，用户能确认哪些内容已经落盘。

## Requirements

- **P0 · A 保护每次编译器写入。** `edit_document` 预检通过后，若第二条操作写到一半抛出可捕获的执行异常，恢复到本批开始前的内存内容。`fill_template` 提供相同保护。`create_document` 继续先编译新文档，成功后才替换。修复作者为全角空格时预演通过、正式执行失败的缺口。见 `toolkit/CompilerTools.java:122–149,381–428,479–509`、`toolkit/compiler/PatchEngine.java:211–243,1200–1215,1471–1476`、`core/api/text/Paragraph.java:952–957`。
- **P0 · B 保持第二期的寻址保证。** 预演和预检拒绝不制作备份，不消耗有效读取。正常原地写入保留活文档和无关引用。仅在执行失败需要恢复时替换实例，保留句柄，更新代次，要求重读。若无法确认会话完整性，阻止它继续写入或保存，明确告知可能丢失未保存内容。见 `toolkit/ToolkitToolContext.java:242–255`、`toolkit/ref/ReferenceContext.java:16–55`、`toolkit/SessionTools.java:77–104,180–217`。
- **P0 · C 按本轮成功的写入决定保存。** 预演、拒绝、已恢复的失败批次、只有缺键警告且未写入的填充均不单独触发保存。前一批已成功时，后续失败不得抹掉保存需求。覆盖无锚点插入和空列表删行。保留 full 模式部分成功、未知写工具和只读复审的既有规则。见 `toolkit/compiler/TemplateFiller.java:124–162,178–211,276–316`、`toolkit/BodyTools.java:647–671`、`demo/AgentBridge.java:401–429,446–503,576–626`。
- **P0 · D 保住磁盘原件。** 提供 Java 安全路径保存入口，`SessionTools.saveDocx` 与 demo 默认采用同目录暂存、关闭、验证可重开、原子替换。无法安全替换时明确失败，禁止退回截断原件的写法。区分批次恢复、整轮取消、保存失败与落盘后的通知失败。见 `core/api/Document.java:523–563`、`toolkit/SessionTools.java:142–169`、`demo/DocumentTools.java:70–82`、`demo/DocSession.java:67–74,101–111`。
- **P1 · E 让界面和文件结果一致。** 轮末最多保存一次。只在落盘成功后更新预览 key 并发送 `doc_changed`。预演、未写入、仅部分批次成功、取消和恢复失败均有准确提示。文档切换与聊天保存互斥，取消请求保持可达。见 `demo/AgentBridge.java:576–626,651–708`、`demo/DemoServer.java:166–180,220–223,261–265`、`nondocx-demo/src/main/resources/static/app.js:288–361,395–413`。
- **交付 · F 量化代价并提供迁移说明。** 比较原地执行、只留序列化字节和预开备用文档的成本。说明恢复后如何获取新对象、重读代次以及安全保存的文件系统限制。保留编译器模式 8 个入口、full 模式 58 个入口和现有工具参数。Java 路径按 `main@2a1d4e4` 定位，省略各模块的 `src/main/java/io/github/nondirectional/docx/` 前缀。

**范围外**　不增加模型可调用的保存工具，不引入跨工具通用事务、撤销栈、协同写入、崩溃恢复或断电持久性保证。保留底层 `PatchEngine.apply/applyFromRead`、`TemplateFiller.fill` 直接调用及旧细粒度工具的原有边界。保留 `Document.save(Path/File/OutputStream)` 的旧行为和流所有权。模板格式保真、通用大文件流式处理、模块拆分和模型调优另行安排。

## Acceptance Criteria

- [x] **A1 批次隔离。** 初始磁盘只有“初稿”。批次甲成功追加“甲”但不保存。批次乙第一条追加“乙”，第二条在创建空段后故障。经会话重取、手动保存重开、demo 正常结束自动保存重开，分别只见“初稿、甲”。乙、空段及故障批次新产生的批注、修订、关系均无残留。另测模板第二个值抛异常。
- [x] **A2 预检。** 对 R2 全角空格作者、旧锚点、同段冲突和不支持结构，预演与正式提交都拒绝，执行次数和备份次数均为 0。合法预演后可复用不可变 ops。第一期的格式与修订、第二期的回复结构与比较顺序继续通过。
- [x] **B 句柄与失败信息。** 成功编辑保留原 `Document.raw()` 和无关 `RunRef`。执行恢复后 `docId` 不变、`generation` 只加 1，旧位置锚点失效，新 resolver 拒绝旧会话引用，另一句柄不受影响。重读后可继续写。对备份失败、恢复失败和重开失败分别注入故障，不得保存不可信文档或谎报已恢复。
- [x] **C 轮末保存。** 纯读取、纯预演、纯拒绝、只有恢复成功的失败批次、纯缺键且无写入时，保存调用和刷新事件均为 0。无锚点插入、空列表删模板行、甲成功后乙被拒或恢复时，正常结束只保存一次，且可确认失败项未保存。full 部分成功仍保存，复审结论不阻断保存。
- [x] **D 原件保护。** 用临时目录中的有效旧 DOCX 测试写入中断、关闭失败、验证失败、替换失败、文件系统不支持原子移动。确认未替换时原文件字节不变，新目标不存在，暂存文件清理。成功覆盖同路径和首次保存均能重开。取消或整轮放弃不落盘，只有磁盘恢复成功才报告已回滚。
- [x] **E 结果一致。** 正常流中每轮仅有一个权威结果，保存成功只换一次 key、发一次 `doc_changed`。重复完成、保存后通知失败不再保存或误报回滚。上传或重置与聊天交错时文件、句柄、key 一致。前端回放与实时显示使用同一结果。
- [x] **F 验证交付。** 对常规、较大文字表格、图片密集、批注修订样本记录端到端耗时、内存峰值和恢复结果。运行 `mvn -B -ntp verify` 并核对第二期 874 项基线，注明各 JDK、客户端及模型的实际覆盖。按 large 要求对最终实施候选独立评审通过后再提交。

## Plan

以下为获批后的实施切片。每片从仓库根目录运行所列命令，检查 Surefire 报告确认目标用例实际执行。前两片先记录现状下的预期失败，后续按对应验收条件复跑。文件分工、依赖及测试样本见 [设计第 6 节](design.md#handoff)。

| 切片 | 预算 | 交付与验证 |
|---|---:|---|
| A0 | 35 分钟 | 先复现 R1–R4，加入确定性执行中断及全角空格测试。`mvn -pl nondocx-toolkit -am -Dtest=CompilerToolsTest,TemplateFillerTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| E0 | 30 分钟 | 用记录保存次数、key 和事件的测试复现纯预演及拒绝轮误保存。`mvn -pl nondocx-demo -am -Dtest=DirtyDetectionTest,OutcomeFrameTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| A1 | 35 分钟 | 对齐作者校验，分离预检与首条执行的边界，保留旧入口。`mvn -pl nondocx-toolkit -am -Dtest=PatchEngineTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| B1 | 40 分钟 | 建立备用文档、移交与释放逻辑，验证带线程、关系、修订的重开。`mvn -pl nondocx-toolkit -am -Dtest=SessionToolsReopenTest,CompilerToolsTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| B2 | 45 分钟 | 接入正式 edit、执行故障换代、异常隔离及新错误回执，复跑 R1/R2。`mvn -pl nondocx-toolkit -am -Dtest=CompilerToolsTest,ToolResultCodeTest,ToolResultParserTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| C1 | 35 分钟 | 填充实际写入标记与全路径测试，覆盖零计数删行。`mvn -pl nondocx-toolkit -am -Dtest=TemplateFillerTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| C2 | 40 分钟 | 接入 fill 恢复、create 发布、会话写入记录与回执，复跑 A0。`mvn -pl nondocx-toolkit -am -Dtest=CompilerToolsTest,SessionToolsReopenTest,ElementResolverTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| D1 | 40 分钟 | core 新增安全路径保存与同目录暂存，验证同路径覆盖和旧流契约。`mvn -pl nondocx-core -Dtest=DocumentOpenSaveTest,RoundTripTest test` |
| D2 | 40 分钟 | 注入写入、验证、移动、清理故障并接通会话保存。`mvn -pl nondocx-toolkit -am -Dtest=DocumentOpenSaveTest,SessionToolsReopenTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| E1 | 40 分钟 | 以成功写入记录判定本轮是否保存，覆盖 full 兼容与只读复审。`mvn -pl nondocx-demo -am -Dtest=DirtyDetectionTest,DocumentToolsTest,ReviewSubAgentTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| E2 | 45 分钟 | 收敛轮末处理、取消、恢复失败、重复完成与保存后异常。`mvn -pl nondocx-demo -am -Dtest=OutcomeFrameTest,DocumentToolsTest,DirtyDetectionTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| E3 | 35 分钟 | 处理文档切换互斥、key 发布与通知失败。`mvn -pl nondocx-demo -am -Dtest=DocumentToolsTest,OutcomeFrameTest,TraceJournalTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| E4 | 30 分钟 | 对齐实时与回放展示。`node --check nondocx-demo/src/main/resources/static/app.js` 和 `mvn -pl nondocx-demo -am -Dtest=MessageRenderingContractTest,SurfaceSwitchTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| F1 | 40 分钟 | 补充多样本成本测量，记录各策略与未验证项。`mvn -pl nondocx-toolkit -am -Dtest=CompilerToolsTest,SessionToolsReopenTest -Dsurefire.failIfNoSpecifiedTests=false test`，再执行设计第 6 节测量命令 |
| F2 | 35 分钟 | 完成 API、教程、规范与交接证据，运行 `git diff --check` 和 `mvn -B -ntp verify` |
| F3 | 30 分钟 | 以 `git status --short` 和 `git diff --stat` 核对改动边界，另开独立上下文评审。修复后复验复审 |

## Decisions

本稿建议正式编辑前打开内存备用文档，成功仍在原对象上工作，失败才恢复。磁盘保存另走原子替换。首轮成本数据支持先按此方案实施并补测，禁止因文档较大而静默关闭保护。当前任务 `12-29-docx-batch-recovery` 处于规划阶段，明确批准后才启动实施，范围包含配套设计和必要的本地提交。
