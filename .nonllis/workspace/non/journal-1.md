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
