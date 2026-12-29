# 第五期 · 编译器依赖边界与架构重构评估

2026-12-29 · 已批准 · [架构评估](research/architecture.md) · [技术设计](design.md)

## Goal

让 Java 开发者能照着一个可运行的示例完成文档创建、精确编辑和模板填充，同时让 Java 与 Agent 共用的补丁引擎在重构后仍只修改读取时选定的目标。

## Decisions

**Q1 已确认选 A。** 暂无明确的无 Agent 消费方。第五期保留现有四个 Maven 模块，先验证纯 Java 调用链并固定编译器依赖边界，在 `nondocx-toolkit` 内分离补丁目标解析。

第四期产物已在隔离类路径下跑通编辑流程。默认 Maven 依赖树仍包含 `chain`。后续若有业务项目要求只声明一个无 Agent 依赖的构件，再评估独立发布 `nondocx-compiler`。

## Requirements

行号基于 `main@5b3e327`。下文 `toolkit/` 从 `nondocx-toolkit/src/main/java/io/github/nondirectional/docx/` 起算，测试从相应 `src/test/java` 起算。

- **Java 示例可直接运行。** 为报价单提供不需要 Agent、密钥、网络服务或 Office 进程的示例。从读取视图取得有效锚点，预演与执行相同的编辑，再填金额、保存并重开。说明直接调用方负责最新快照和失败处理。沿用 `toolkit/compiler/MarkdownView.java:155`、`PatchEngine.java:217–274` 和 `TemplateFiller.java:101–126,162`。
- **目标解析只有一处实现。** 从 `toolkit/compiler/PatchEngine.java:89–90,829–846,1053–1108,1681–1862` 分离批前位置索引、严格锚点与单元格身份核对。保留 Java 短位置入口、严格读取入口、现有错误优先级和零写入预检。批内冲突、计划与执行留在引擎，见同文件 `277–333,399–490`。
- **保护工具契约。** `toolkit/CompilerTools.java:267–292,439–529,590–657` 继续持有会话代次、读取快照、写入追踪和批次恢复职责。保持工具签名、结果码、能力摘要以及前三期编辑保真与第四期模板重试行为。
- **验证依赖边界。** 在 `.github/workflows/ci.yml:16–32` 的现有 JDK 矩阵上增加独立检查。编译器源码只允许依赖 JDK、core 及其运行依赖、ReadSnapshot 与 ToolResultCode。另用实际产物独立运行示例。保持 `pom.xml:40–52` 和 `nondocx-toolkit/pom.xml:23–36,53–75` 的模块、依赖和能力清单生成方式。
- **纠正接入说明。** 从 `README.md:27–33,153` 链到示例，修正 `docs/07-toolkit.md:639` 关于 nonchain 需自行引入的描述，说明默认 Maven 依赖和隔离验证各自能保证什么。

**范围外**　本期不新增构件，不迁包，不将 chain 改为 optional，不承诺排除传递依赖后的完整 toolkit 可用。不增加公共编辑接口、补丁操作、回滚能力、模板语法或工具。保留 core、demo、渲染和发布流程，不进行部署。

## Acceptance Criteria

- [x] **A1** 同一份示例在常规 examples 测试和隔离 JVM 中均能运行。预演返回一项计划，原文仍为“原价 {{amount}} 元”。正式编辑只命中目标，填值一次，重开后得到“含税价 100 元”，旁段保持原样。
- [x] **A2** 跨文档套用旧锚点，即使位置和内容相同也返回 `STALE_REF`。合法首项后跟非法目标的批次在预演与正式模式均不写入，回调次数为零。测试同时检查原始目标和旁段。
- [x] **B1** 目标解析器包内可见，每批只建一次索引。短位置入口接受 `p0`，拒绝把完整 token 降级使用。严格入口对空快照、错误类型、截断、旧代次、移位、同位置换对象、未投影格和坐标越界保留既有结果码及检查顺序。批内先插入再修改仍命中批前对象。
- [x] **B2** 全批预检含回复冲突先于预演返回与回调。成功正式执行仅回调一次。回调异常原样传播，执行异常保留零基操作序号和原因。现有工具恢复、计数、模板重试以及能力契约测试通过，摘要与同基线构建相同。
- [x] **C1** 隔离编译覆盖整个 compiler 目录及两个共享类型。临时加入指向工具层的未执行方法签名时检查会失败。运行实际 JAR 时确认 `ToolDef`、`ObjectMapper`、`OpenAIClient` 均不可加载。检查失败使 CI 失败。
- [x] **C2** 现有四模块、公开签名、包名、默认传递依赖均不变。两处文档指向同一示例，说明调用方如何重读和处理失败。JDK 11、17、21 的全量验证与隔离检查均有结果。

独立评审通过后才可提交，结论记录在任务日志。

## Plan

每片从仓库根目录执行。验证结果见[实施记录](implement.md)。第 2、3 片可在第 1 片后独立进行，第 4 片依赖第 2 片，第 5 片汇合全部改动。

| 片 | 工作与产出 | 预计 | 验证命令 |
| --- | --- | --- | --- |
| 1 | 记录重构前摘要，补跨文档、混合批次和回调的公共入口测试，覆盖 A2 | 30 分钟 | `mvn -B -ntp -pl nondocx-toolkit -am -Dtest=PatchEngineTest -Dsurefire.failIfNoSpecifiedTests=false test && cat nondocx-toolkit/target/classes/capabilities.digest` |
| 2 | 在 examples 加报价单主程序和自动化断言，覆盖 A1 | 30 分钟 | `mvn -B -ntp -pl nondocx-examples -am -Dtest=CompilerExampleTest -Dsurefire.failIfNoSpecifiedTests=false test` |
| 3 | 提取目标解析器，保留错误顺序与执行边界，覆盖 B1、B2 | 45 分钟 | `mvn -B -ntp -pl nondocx-toolkit -am verify` |
| 4 | 增加隔离编译、负向对照、产物运行和 CI 步骤，覆盖 C1 | 40 分钟 | `mvn -B -ntp -pl nondocx-toolkit -am package && bash scripts/check-compiler-boundary.sh` |
| 5 | 修正依赖说明，串联回归、对照摘要及依赖树，整理评审证据，覆盖 C2 | 30 分钟 | `mvn -B -ntp clean verify && bash scripts/check-compiler-boundary.sh && git diff --check` |

## Planned Paths

- `nondocx-toolkit/src/main/java/io/github/nondirectional/docx/toolkit/compiler/PatchEngine.java`
- `nondocx-toolkit/src/main/java/io/github/nondirectional/docx/toolkit/compiler/PatchTargets.java`
- `nondocx-toolkit/src/test/java/io/github/nondirectional/docx/toolkit/compiler/PatchEngineTest.java`
- `nondocx-examples/src/main/java/io/github/nondirectional/docx/examples/CompilerExample.java`
- `nondocx-examples/src/test/java/io/github/nondirectional/docx/examples/CompilerExampleTest.java`
- `scripts/check-compiler-boundary.sh`
- `.github/workflows/ci.yml`
- `README.md`
- `docs/07-toolkit.md`
