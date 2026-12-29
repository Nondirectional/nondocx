# 第五期架构评估 · 何时值得独立发布编译器

2026-12-29 · main / `5b3e327` · [需求](../prd.md) · [设计](../design.md)

## 判断

用户已确认 Q1 选 A，暂无明确的无 Agent 消费方。本期保留四个 Maven 模块，在 toolkit 内分离补丁目标解析，并用隔离编译与独立进程验证纯 Java 调用链。若业务方要求默认依赖树排除 `chain`，再评估独立构件。

第一期路线（`.nonllis/tasks/archive/2026-12/12-29-docx-edit-fidelity/research/roadmap.md:21`）把消费需求列为拆分前提。仓库的 `StableSemanticReferenceExample.java:34–47` 演示 Java 直接解析引用。`nondocx-examples/pom.xml:26–33` 仍依赖 toolkit，`eval/EvalRunner.java:465` 和 demo 的 `AgentBridge.java:278` 走工具注册。它们能证明现有调用方式，不能证明外部项目的依赖限制。

## 三项实测

以下都基于已有的第四期 0.1.0 产物，没有重新打包、安装或发布。

| 问题 | 方法与观察 | 可下的结论 |
| --- | --- | --- |
| 默认消费要下载哪些运行依赖 | Maven runtime 树中 core 有 13 个依赖节点，toolkit 有 41 个，含 core 本身。toolkit 直接依赖 `chain:0.11.0`，该分支有 `openai-java:4.43.0` 和 `jackson-databind:2.22.1` | 除 core 及其依赖外多出 27 个节点。数字用于比较当前树，不能换算成启动时间或内存 |
| 编译器静态依赖哪些类型 | 用 `jdeps` 过滤 `toolkit.compiler.*` 以及 `ReadSnapshot`、`ToolResultCode` 及其内部类，检查出边 | 范围之外只见 JDK、core、POI 和 OOXML schema 类型。没有会话、工具注册、chain 或 Jackson。静态分析覆盖不到反射调用 |
| 缺少 Agent 类时能否编辑 | JDK 11 和 21 分别以 JShell 加载 core 与 toolkit JAR 加 core 的 13 个运行依赖。确认 `ToolDef`、`ObjectMapper`、`OpenAIClient` 均不可加载。以 `plain` 编译“原价 {{amount}} 元”，取签发锚点，预演后检查原文，正式替换“原价”，填入 100，内存保存重开 | 两次均得到“含税价 100 元”。出现 Log4j2 回退 SimpleLogger 的提示。仅验证这条路径，未运行预览、Agent、完整测试或 JDK 17 |

复核命令在仓库根目录执行。离线选项适用于依赖已经缓存的环境。

```sh
mvn -B -ntp -o -pl nondocx-toolkit -am org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree -Dscope=runtime
jdeps --multi-release 11 -verbose:class -filter:none nondocx-toolkit/target/nondocx-toolkit-0.1.0.jar
```

本次 JShell 的依赖路径取自 core 已有测试报告中的 JAR，剔除测试库后与 Maven `dependency:build-classpath -DincludeScope=runtime` 的 13 项逐一比对，集合相同。后续自动化直接向 core POM 请求运行类路径。`docs/07-toolkit.md:639` 写着需自行引入 nonchain，与 `nondocx-toolkit/pom.xml:23–36` 和实测不符。

在两套 JDK 上又各做了一次对照。增加同含“原价”的旁段后，正式编辑的 changed 只含目标 token，填值一次，重开后旁段保持“备注：原价以报价单为准”。跨文档复用快照得到 `STALE_REF`。合法首项后接裸 `p1`，预演和正式执行均得到 `INVALID_REF`，回调没有执行。随后合法批次的预演仍不触发回调，正式执行只触发一次。这些结果是提取目标解析器前的行为基线。

## 方案比较

| 方案 | Java 用户实际收益 | 既有 Agent 与发布影响 | 结论 |
| --- | --- | --- | --- |
| 仅修说明、补示例 | 能找到入口，未来误引工具层时示例仍可能因完整类路径而通过 | 最小 | 不能持续验证独立调用 |
| 模块内分离目标解析，隔离验证 | 同一份样例在两种类路径下可用。段落、表格和单元格的目标规则可单独检查 | 保持现有坐标与传递关系，新增一次 CI 检查 | 推荐，默认依赖数量保持原状 |
| 新增 `nondocx-compiler`，toolkit 传递依赖它 | 业务方可只声明 compiler，默认依赖树可去掉 chain 分支 | 要迁类型与测试、处理跨 JAR 同包、发布及版本对齐 | 有明确依赖约束时最有价值 |
| 把 `chain` 改为 optional 或推荐全局排除 | 可减少下载 | 依赖传递的工具调用方需补依赖，反射注册和结果编解码可能在运行时失败 | 与现有消费约定冲突 |
| 编译器整体进入 core | core 消费方能直接调用 | 基础读写库承担 Markdown、工具错误码、预览等职责，后续演进绑定 | 影响所有基础用户，收益集中在部分用户 |

## 物理拆分的实际边界

以下路径以 `nondocx-toolkit/src/main/java/io/github/nondirectional/docx/toolkit/` 为根。

- `compiler/` 的 8 个文件是 MarkdownDoc、MarkdownParser、DocumentCompiler、StyleProfile、MarkdownView、PatchEngine、TemplateFiller、RenderPreview。`PatchEngine.java:594–607,789,854` 等处使用包内协作，按单个功能搬迁容易迫使内部方法公开。
- 只搬这 8 个文件会留下回边。`MarkdownView.java:89,155` 和 `PatchEngine.java:105–116,237–244` 的对外契约使用 `ref/ReadSnapshot`、`result/ToolResultCode`。这两个类型只需 JDK。按当前最小集合迁移会使 ref 与 result 跨 JAR 同包，还需处理 `ToolResultCode.java:9–10` 的反向 Javadoc 链接。
- 迁整个 ref 并只迁 ToolResultCode 能消除 ref 同包问题，代价是带入 ReferenceContext 等会话相关类型。连 result 整包一起搬共 32 个文件，`result/ToolResultParser.java:3–4` 和 `ToolResultRenderer.java:3–5` 又引入 Jackson。复制同名类会造成类路径顺序依赖。
- `compiler/TemplateFiller.java:9–10` 使用 core 内部 POI 桥，`DocumentCompiler.java:260` 等处涉及底层对象。独立发布仍需要处理 core 版本配套。`PatchEngineTest.java:2138`、`TemplateFillerTest.java:68` 用到了 ElementResolver，按最小集合拆分时应把这些集成断言留在 toolkit，避免测试反向依赖。

## 再评估条件与迁移顺序

拿到最小业务 POM、使用的 Java 入口、被禁止的传递依赖和 classpath 或 module-path 要求后再决策。若要求只声明一个无 chain 的构件，建议先用隔离本地仓库验证 `toolkit → compiler → core`，保留 toolkit 对 core、chain 的直接依赖及能力清单生成。保持原包名和唯一类归属。若要求 JPMS，先解决同包冲突并单独评估兼容性。

试验需用仓库外两个消费项目验证。一个仅依赖 compiler，检查 runtime 树和编辑重开。另一个仅依赖 toolkit，分别复编旧源码与运行旧字节码，检查工具注册、能力摘要、源码包和 Javadoc。再核对根 `pom.xml` 的 release 选择与父子版本。上述迁移、安装和发布均在本期范围外。

## 调研分工

三个原生只读线程分别负责依赖追踪（`compiler_edges`，acp_researcher）、方案取舍（`architecture_tradeoffs`，acp_oracle）、拆分顺序与验证（`phase5_slices`，acp_planner）。沿用默认模型，未核实具体运行型号。主会话复核 Maven 树、字节码与双 JDK 探针，综合最小迁移和整包迁移两种建议，负责选型与文档。
