# Journal - non (Part 1)

> AI development session journal
> Started: 2026-12-29

---



## Session 1: nondocx 迭代路线与首期文本编辑保真重构
<!-- nonllis:session 1 -->

- **Date**: 2026-12-29 · **Task**: 12-29-docx-edit-fidelity · **Branch**: `main`
- 摘要　完成首期段内文本编辑保真重构：整 run 修订原位与完整 rPr、core 普通范围局部替换、四个 find 类 op 非重叠统一匹配与写入前结构预检、文档规范与回归测试同步
- 提交　`959f4bb46cca06e9d0c541fca640393471d9c498` feat(core,toolkit): 首期段内文本编辑保真重构与修订原位修复
- 验证　mvn -B -ntp verify（JDK 21.0.12.1）通过：BUILD SUCCESS，Spotless 通过，772 项用例全部通过（core 381、toolkit 325、examples 19、demo 47）
- 验证　mvn -B -ntp verify（JDK 11.0.32）通过：BUILD SUCCESS，Spotless 通过，772 项用例全部通过
- 验证　git diff --check 通过：候选源码、测试与文档无空白问题，提交范围核对一致
- 验证　LibreOffice Writer 渲染验收通过：修订稿在原位呈现删除与插入标记，接受副本 PDF 文本为「金额为两百元。」、拒绝副本 PDF 文本为「金额为一百元。」、普通范围替换 PDF 文本为「金额为两百元。」
- 验证　工具与能力边界核验通过：edit_document 参数保持 5 个、14 种 op 与 8 个编译器入口数量不变，CapabilityContractTest、EvalRunnerTest、SurfaceSwitchTest 均通过
- 复核　independent review (del_88cb56_jy9p（/tmp/acp-delegate/del_88cb56_jy9p.out，最终候选确认报告）；另两轮 del_886wvo_5g8o、del_87xkof_zmzk（/tmp/acp-delegate/ 下同名 .out 与 .session.jsonl）): 三个新上下文独立只读 reviewer 依次核验首期 PRD 与设计范围并全部返回 DONE PASS 结论：整 run 修订原位与完整 rPr、replaceRange 局部写回与 RunRef 身份保持、非重叠统一匹配与预检零写入、文档与 poi-bridge/agent-single 规范同步均核对通过，独立复跑 JDK 11 与 JDK 21 全量 verify 772 项全部通过，最终候选经第三轮确认回执核验与提交 959f4bb46cca06e9d0c541fca640393471d9c498 的工作内容一致。
- 记录　采用局部重构方案：保留 POI 活对象与分层，core 负责范围映射与局部写回，toolkit 负责 Markdown 行内片段与匹配策略
- 记录　两项显式兼容变化：同段重复文本按非重叠规则全部替换；含超链接/图片/域/既有修订或目标 rPrChange 的结构在写入前预检拒绝（预演与正式一致）
- 记录　批注引用 run 按零宽结构保留以兼容普通替换与范围修订；CommentNodes.insertReplyAnchors 嵌套锚点属范围外既有问题，留后续单独立项
- 待办　按 research/roadmap.md 另行审批后续迭代（Docx.compare 连续插段与旧锚点、批次失败回滚与保存策略、TemplateFiller 局部范围写入、按需模块拆分）
- 待办　在具备 Word/WPS 桌面端与 JDK 17 的环境补做桌面客户端与 JDK 17 运行时验收，按需单独授权真模型 EvalMain 回归
- 待办　单独评估并修复 CommentNodes.insertReplyAnchors 回复锚点嵌套问题（当前作为零宽引用 run 保留不影响首期普通替换）


## Session 2: 第二期 · 稳定寻址、文档比较顺序与批注回复结构
<!-- nonllis:session 2 -->

- **Date**: 2026-12-29 · **Task**: 12-29-docx-structure-addressing · **Branch**: `main`
- 摘要　完成第二期稳定读取锚点（ReadSnapshot + 完整 viewId 锚点 + 对象身份与生命周期预检）、Docx.compare 连续新增按新版顺序与批注回复同段兄弟锚点修复及预检冲突保护，同步工具注解、提示词、文档与规范并通过双 JDK 全量验证和独立评审。
- 提交　`cebc3f0fe68ce02c89e1a0e3cdbe5bfe639f96ed` feat(core,toolkit): 第二期稳定读取锚点、比较连续插段顺序与批注回复结构重构
- 验证　改动前基线 JDK 21.0.12.1 mvn -B -ntp verify：BUILD SUCCESS，772 项（381+325+19+47）全部通过，Spotless 检查通过
- 验证　A0 改前复现 CompilerToolsTest 新增 6 个回归断言在旧代码上全部触发预期断言（证实旧实现按位置误匹配与裸值放行缺陷），A4 后 CompilerToolsTest 28 项全部通过
- 验证　B0 改前复现 DocxCompareTest：21 项中 3 个新增接受与 XML 顺序回归断言触发预期断言（证实旧实现倒序缺陷），B1 后 DocxCompareTest 33 项全部通过
- 验证　C0 改前复现 CommentsReplyThreadsTest：19 项中 11 个新增层级与父锚点回归断言触发预期断言（证实嵌套层级缺陷与坏父锚点旧代码全放行），C1/C2 后 43 项全部通过
- 验证　C3 指定命令 mvn -B -ntp -pl nondocx-toolkit -am -Dtest=PatchEngineTest,CompilerToolsTest -Dsurefire.failIfNoSpecifiedTests=false test：103 项（PatchEngineTest 71 + CompilerToolsTest 32）全部通过
- 验证　JDK 21.0.12.1 仓库根 mvn -B -ntp verify（规范写入后与独立评审各自复跑）：BUILD SUCCESS，Spotless 检查通过，core 432 + toolkit 373 + examples 20 + demo 49 = 874 项全部执行并通过（较首期 772 基线净增 102 项）
- 验证　JDK 11.0.32（~/.sdkman/candidates/java/11.0.32+1.1-tem）仓库根 mvn -B -ntp verify（规范写入后与独立评审各自复跑）：BUILD SUCCESS，Spotless 检查通过，874 项全部执行并通过
- 验证　工具面契约测试 SurfaceSwitchTest、EvalRunnerTest、CapabilityContractTest 全部通过：compiler 8（7 regular+1 review）、full 58（57 regular+1 review）、edit_document 五参数与 examples 完整锚点断言全部通过
- 验证　LibreOffice Writer headless 客户端交叉验证通过：比较留痕、接受、拒绝与多级回复产物均正常打开并导出 PDF，接受顺序与留痕版 PNG（修订竖线及下划线顺序）目视核对符合预期
- 验证　独立评审员 EndToEndProbe（以 --release 11 编译）在 JDK 21 与 JDK 11 运行时执行均返回 ALL_PROBE_OK 全部断言通过
- 复核　independent review (del_8ckka4_a8ey (/tmp/acp-delegate/del_8ckka4_a8ey.out, session /tmp/acp-delegate/del_8ckka4_a8ey.session.jsonl)；前轮 del_8cdft3_cl74 (/tmp/acp-delegate/del_8cdft3_cl74.out)): 经全新上下文只读 reviewer 独立评审，最终候选范围（core/toolkit 生产与测试代码、工具注解、demo/eval prompt、5 份指定 docs，以及 poi-bridge N23/N24/N26/N27 与 agent-single 更新规范）全部检查通过并给出 DONE PASS：双 JDK 全量 verify 共 874 项测试全部通过、规范与代码逐行核对一致、端到端探针在双 JDK 下全部通过、PRD 各验收项均有充分证据、用户迁移改动完整保留，详实记录见 implement.md。


## Session 3: 第三期 · 批次失败恢复与文档安全保存
<!-- nonllis:session 3 -->

- **Date**: 2026-12-29 · **Task**: 12-29-docx-batch-recovery · **Branch**: `main`
- 摘要　完成第三期批次失败恢复与文档安全保存重构：编译器批次预开备用树回滚与句柄失效隔离、writeApplied 与 compilerWriteCount 真实写入计数、Document.saveAtomically 原子替换与 DocxSaveUncertainException、demo 轮末按实际写入驱动保存与文档切换互斥及前端一致渲染，同步成本实测、文档规范与回归测试并通过双 JDK 全量验证和两轮独立评审。
- 提交　`414e181aac8ef85043acc34c3658ed53b03aaf12` feat(core,toolkit,demo): 第三期批次失败恢复与安全路径原子保存重构
- 验证　mvn -B -ntp clean verify（JDK 21.0.12.1）通过：BUILD SUCCESS，Spotless 检查通过，977 项用例全部通过（core 461、toolkit 411、examples 20、demo 85）
- 验证　mvn -B -ntp clean verify（JDK 11.0.32 真实运行时）通过：BUILD SUCCESS，Spotless 检查通过，977 项用例全部通过（core 461、toolkit 411、examples 20、demo 85）
- 验证　PRD 切片验证 A0 至 E4 全部命令执行通过：BUILD SUCCESS，CapabilityContractTest 通过，SurfaceSwitchTest 通过，EvalRunnerTest 通过，ReviewSubAgentTest 通过
- 验证　CompilerRecoveryCostProbe 成本探针原样命令通过：BUILD SUCCESS，Surefire 记录 1 项用例通过，16 组样本与策略组合的正确性和内存断言全部通过
- 验证　改前复现证据核对通过：A0 改前 XML 35 项中 3 项触发预期断言核对通过，E0 改前 2 项误保存复现核对通过，P3-1 门闩测试改前预期断言核对通过且改后全部通过
- 验证　LibreOffice Writer 24.2.7.2 客户端交叉验证通过：恢复后保存的 DOCX 导出 PDF 通过，PDF 文本提取核对通过且只包含预期正文与页眉
- 复核　independent review (independent review (del_8gxwlv_9c8l (/tmp/acp-delegate/del_8gxwlv_9c8l.out, session /tmp/acp-delegate/del_8gxwlv_9c8l.session.jsonl, PI_SESSION_ID=01a2c100-f3d4-7540-8fde-2efab8119673); 前轮 del_8g139l_swfh (/tmp/acp-delegate/del_8g139l_swfh.out, PI_SESSION_ID=01a2c0e9-9739-772c-a706-2cbe7d061f40))): 经两轮全新上下文只读 reviewer 独立评审，最终候选树 4271810b456d25093ebbfc215e1488b28b952b50（51 个文件，含部分暂存选中行）范围全部检查通过并给出 DONE PASS，覆盖批次备份回滚与句柄隔离、writeApplied 与 compilerWriteCount 写入计数、Document.saveAtomically 原子路径保存与 DocxSaveUncertainException、demo 轮末写入判定与文档切换互斥和前端渲染、成本探针与文档规范同步；复审员在独立目录自行运行 JDK 21.0.12.1 与 JDK 11.0.32 全量 clean verify 共 977 项用例全部执行并通过、Spotless 检查通过，核准的候选树与提交树完全一致，用户迁移改动完整保留，详实记录见 implement.md。
- 记录　方案采用内存预开备用 Document 换入回滚（preopen-standby），预检与 dry_run 零备份，写包前失败报 backup_failed、写包后或恢复失败报 session_invalidated 诚实隔离，代码不设按文档大小静默关闭保护的开关
- 记录　安全保存采用同目录临时文件+写出校验+Docx.open 重开+POSIX 权限复制+单次 ATOMIC_MOVE 原子替换，不支持原子移动明确报错不退回普通覆盖，结果未知抛 DocxSaveUncertainException 且不删目标
- 记录　取消策略按 PRD 与 Design 采用无写入风险直接终态、有写入或 unknown 风险从磁盘重开恢复成功才发 cancelled，保存开始后迟到取消不推翻；runStream 在句柄重开前单次清零取消标记
- 记录　规范沉淀（nonllis-check spec 判断）在工作提交前完成：已跟踪规范 agent-single.md 与 poi-bridge.md（N28）随工作提交纳入并经两轮独立评审核对与代码一致；error-handling.md 属用户预存未跟踪迁移规范，已在工作区同步但未混入本任务提交
- 记录　部分暂存与提交完整性：仅暂存本任务 51 个文件，4 个重叠文件中 5 行用户预存 .trellis→.nonllis 链接替换行及用户其余迁移脏文件全部保留在工作区未暂存；真实索引 write-tree 与提交树均为已核准候选树 4271810b456d25093ebbfc215e1488b28b952b50
- 记录　独立评审与修复链：首轮 del_8g139l_swfh DONE PASS（976 项双 JDK 独立复跑）附 3 项非阻断 P3，主会话全部修复并复验（含 P3-1 先行为红后转绿与探针重跑 401.9s），候选树变更后未复用旧结论，另开第二轮全新上下文 del_8gxwlv_9c8l 独立复跑 JDK 21/11 clean verify 各 977 项通过后 DONE PASS
- 记录　dispatch 统计：worker 派发共 6 次（Wave 1 新派 4 个并行 worker，Wave 2 resumeFrom 续跑 2 个 worker 实现 B1/B2/C2 与 E1–E4），reviewer 新上下文派发共 2 次（每轮均独立复核通过）
- 待办　后续维护可顺手将 research/cost-measurement.md §4.1 长轮堆增长区间文字 0.09–0.16 MiB 与同节表格最大值统一为 0.09–0.17 MiB（第二轮复审 P3 纯文字笔误，复审员明确不影响原候选提交与验收）
- 待办　如需桌面/模型端额外确信，可在具备 JDK 17、Word/WPS、OnlyOffice Document Server 与真实模型 API 的环境单独授权补做客户端渲染与端到端模型评测


## Session 4: 第四期 · 模板填充保真与表格重试
<!-- nonllis:session 4 -->

- **Date**: 2026-12-29 · **Task**: 12-29-docx-template-fidelity · **Branch**: `main`
- 摘要　第四期完成按范围保真填值、表格整行预检与补交重试，保护修订和未同步文字，保留工具恢复和写入计数契约。
- 提交　`4b8968d551435db2cc91efae0495d564ce16ec5e` feat(core,toolkit): 第四期模板填充保真与表格重试
- 验证　在 JDK 21 主检出与 JDK 11 暂存树独立副本执行 mvn -B -ntp verify，各 1070 项通过，0 失败、0 错误、0 跳过，Spotless 通过。
- 验证　Maven Surefire 按 PRD 切片 2 至 7 定向执行，分别通过 52、61、66、103、61、27 项测试，全部通过。
- 验证　JShell 重放 T1–T5 与修订反例通过。两个 EvalTasks 模板保存重开 7 项断言通过。LibreOffice 24.2.7.2 headless 导出 PDF，经 pdftotext -layout 核对内容通过。
- 验证　git diff --check、git diff --cached --check 及候选 23 份文件逐一核对通过。
- 复核　independent review (/root/review_delivery (249d029e2465359b5aaa3ddfc7d604f8342d2cca), /root/review_combined (d75e5bd6d49992ba712dc32f4d7510a31e206b74)): 独立评审核对 23 个文件的范围删除、行复制、修订保护、重试与批次恢复、回执计数、测试证据、指南规范和任务材料，验收 A1、A2、B1、B2、C、D 全部通过。工作提交树与评审候选一致。
- 记录　按段倒序局部写入，整行扫描与所有元素数据预检先于复制。控制标记检查同时读取 XML 和活视图，真实撤销单元格删除使用 rejectCell(id)。保留已有工作区迁移差异。
- 记录　派发只读调研 2 个线程、实施 3 个线程（含 3 次原线程补充）、独立评审 9 个新线程。获批后实施与评审约 42 分钟。前 7 轮缺陷均已复现修复并重新验证，代码及完整候选分别通过独立评审。实际模型及推理等级未确认。
- 记录　旧实现 37 项中 24 项失败，后续新增 28 项反例均由红转绿。
- 待办　未验证 Word、WPS、OnlyOffice、真实模型、像素级版式以及未进入普通段落视图的内容控件内逐字段提示。第五期另行评估。


## Session 5: 第五期 · 编译器依赖边界与架构重构评估
<!-- nonllis:session 5 -->

- **Date**: 2026-12-29 · **Task**: 12-29-docx-compiler-boundary · **Branch**: `main`
- 摘要　保留四模块，提取补丁目标解析器 PatchTargets，加入纯 Java 报价单示例与隔离编译及产物运行检查。
- 提交　`28e5d1c1c59917009cd3ba2ff5a450fe19571a9c` refactor(toolkit): 分离补丁目标解析并验证纯 Java 编译器边界
- 验证　JDK 11、17、21 分别执行 mvn -B -ntp clean verify，各 1075 项通过，零失败、错误及跳过，Spotless 通过。
- 验证　三套 JDK 执行 bash scripts/check-compiler-boundary.sh，11 源文件编译、拒绝工具层引用、无 Agent 依赖的报价单重开均通过。
- 验证　JDK 21 导出暂存版本复验全量和隔离通过，临时反向依赖按预期被拦截。重构前后 80 项引擎测试均通过，26 个公开类型 javap -public -s 对照及能力摘要一致，git diff --cached --check 通过。
- 复核　independent review (/root/phase5_review): DONE PASS。独立只读核对 A1–C2、14 文件、目标解析与回调、隔离负向对照、三 JDK 回归、公开 API 和能力摘要。候选树 1e8c953d06bf16819ab21865f1cdde6cb4132c3d 与提交完全一致，未包含既有迁移改动。
- 记录　Q1A 保留现有 Maven 坐标和 chain 传递关系，独立消费需求明确后再评估拆分。边界由 CI 和接入文档维护，未改公开契约。
- 记录　实施阶段并行派发两项，独立评审一次通过，复验一次导出版本，无返工。实施及评审约 6 分钟。


## Session 6: 第六期 · 表格单元格改写保真与批注保护
<!-- nonllis:session 6 -->

- **Date**: 2026-12-29 · **Task**: 12-29-docx-cell-edit-fidelity · **Branch**: `main`
- 摘要　Java 增加单元格首段保真改写，table.set_cell 共用预检和安全写回，保留样式、批注与回复并在目标不安全时整批拒绝。
- 提交　`649a89a3111f0a535a9257c8780fb874e5493d5b` fix(core,toolkit): 保真改写表格首段并保护批注引用
- 验证　mvn -B -ntp -pl nondocx-toolkit -am verify passed (1077 tests)
- 验证　JDK 11/17/21 mvn -B -ntp clean verify passed (1186 tests per JDK, Spotless included)
- 验证　bash scripts/check-compiler-boundary.sh passed on JDK 11/17/21
- 验证　git diff --cached --check passed
- 验证　DOCX XML and LibreOffice PDF smoke tests passed
- 验证　Tool capability comparison passed (68 tools)
- 复核　independent review (/root/cell6_final_review): DONE PASS。产品树 425c9080 经 /root/cell6_integrity_review 独立评审通过。最终树 68c34242 全部 22 文件、A1–D1、N30、任务记录和三套导出及验证证据经 /root/cell6_final_review 独立复核通过，提交树一致。
- 记录　dispatch: researcher=2，worker=3，reviewer=9。实施至归档约 48 分钟，独立评审含修复复验约 40 分钟。三类测试由 worker 分文件完成，主会话实施、集成并复验，宿主默认模型。
- 记录　前七轮评审未通过，依次补齐 XML 错位与断连、重复格、行表和跨文档来源、段落及页眉页脚、批注父段及行修订、活列表与代码字体、重复属性与分节修订。复现后修复，产品和完整候选再经两轮独立评审通过。
- 记录　旧 Cell.text(String) 保持兼容。页眉页脚仅支持无批注普通首段。并发校验曾在既有测试遇到共享临时文件冲突，隔离临时目录后全量通过。未测真实模型、Word、WPS、OnlyOffice、远端 CI 或发布。
