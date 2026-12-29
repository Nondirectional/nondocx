# 第五期实施与验收

[需求](prd.md) · [设计](design.md) · [重构前调研](research/architecture.md)

基于 `main@5b3e327`。用户选择保留四模块，未改 POM、公开接口、模板语义和工具会话。新增的 `PatchTargets` 包内可见，构造时按批前正文建立一次段落和表格索引。引擎仍先做逐项计划与整批冲突检查，通过后才调用备份回调和执行计划。

## 可重放的验收

| 项目 | 结果 |
| --- | --- |
| A1 | `CompilerExampleTest` 通过 3 项。报价单重开后为“含税价 100 元”和“备注：原价以报价单为准”。未匹配、重复匹配与截断视图均拒绝选择。 |
| A2、B1 | 提取前先加入跨文档和第二项裸锚点两个反例，`PatchEngineTest` 前后均通过 80 项。文档正文 XML 保持一致，非法批次没有调用备份回调。两项是行为基线，未复现既有缺陷。 |
| B2 | `mvn -B -ntp -pl nondocx-toolkit -am verify` 通过 966 项。能力、冲突、异常、恢复、计数和模板重试用例通过。 |
| C1 | 脚本隔离编译 11 个源文件，负向对照拒绝 DocxToolkit。新 JVM 无法加载 ToolDef、ObjectMapper 或 OpenAIClient，使用实际主 JAR 成功运行示例。另在暂存版本的临时副本内向 compiler 子包添加工具类型返回值，脚本报找不到 DocxToolkit 并非零退出。 |
| C2 | 重构前 JAR 与三份新 JAR 的编译器及两项共享类型共 26 个公开类型，逐一比较 `javap -public -s` 输出一致。能力摘要均与设计中基线相同。runtime 树仍为 core 13、toolkit 41 个依赖节点，含 chain 0.11.0。 |

在仓库根目录分别设置 JDK 11、17、21 的 JAVA_HOME 和 PATH，运行以下命令。

```bash
mvn -B -ntp clean verify && bash scripts/check-compiler-boundary.sh
```

每个 JDK 均通过 core 499、toolkit 467、examples 23、demo 86 项，共 1075 项，失败、错误和跳过均为零。Spotless 检查通过。JDK 21 在单独导出的暂存版本上也通过全量验证和隔离检查。POI 日志回退 SimpleLogger 的提示未影响结果。未运行远端 CI 或发布。独立调用保证限于示例路径。

## 分工

原生 acp_worker 线程 `java_example` 负责示例与测试，`compiler_ci` 负责脚本与 CI。主会话负责特征测试、引擎提取、接入说明、集成与验收。角色按本机 balanced 自动偏好沿用宿主默认，未指定模型或推理等级，运行型号未确认。独立评审线程与结论见收尾日志。
