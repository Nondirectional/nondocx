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
