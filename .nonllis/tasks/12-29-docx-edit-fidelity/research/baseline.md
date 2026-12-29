# 0.1.0 编辑问题复现记录

2026-12-29 · 以 `e286ed6` 为 HEAD 的当前工作区 · OpenJDK 21.0.12.1 · Maven 编译目标 11 · POI 5.2.5

把根 POM 与四模块的 POM、`src` 复制到临时目录，执行 `mvn -B -ntp -Dstyle.color=never test`。core 368、toolkit 310、examples 19、demo 47，共 744 项通过，失败、错误、跳过均为 0。下列为**额外诊断样例**，使用该构建生成的 toolkit 测试类路径在 JShell 调用现有 API。未计入 744 项，未修改产品或测试源码。未运行 `verify`、其他 JDK、真模型评测或 Word/WPS 客户端。

## 实际观察

竖线表示相邻 run 的边界。除注明即时观察的情况外，普通编辑均保存后重开，修订的接受与拒绝在同一份输出的两个独立副本上执行，再保存重开核对。

| 编号 | 输入和动作 | 当前结果 | 追踪位置 |
|---|---|---|---|
| F1 | `金额为｜一百｜元。`，对中间 run 调用 `replaceTracked("审阅者", "两百")` | 接受为“金额为元。两百”，拒绝为“金额为元。一百”。同一输入改用 `replaceTrackedRange("审阅者", 3, 5, "两百")`，两项均正确 | `Run.java:258–291`、`TrackedChangeNodes.java:428–437,485–509`、`Paragraph.java:618–657` |
| F2 | 同上，改用 `addDeletion` 删除中间 run | 拒绝后为“金额为元。一百”，未恢复原顺序 | `Paragraph.java:394–407` |
| F3 | `replace_text` 将甲换成乙 | 单 run“甲甲”得到“乙乙”，双 run“甲｜甲”得到“乙甲” | `PatchEngine.java:341–347,1203–1211` |
| F4 | 粗体“金额为”＋“一｜百”＋斜体“元。”，跨 run 替换一百为两百。另测紧邻超链接“元” | 前后样式全部丢失，只余一个普通 run。含链接的版本保留文字但失去链接元素 | `PatchEngine.java:348–371,454–459` |
| F5 | `tracked.replace` 在 `aaa` 中将 `aa` 换成 `b` | 抛范围越界，已产生两条修订。接受后得到 `ab`，按从左到右非重叠替换应为 `ba` | `PatchEngine.java:741–802,1161–1176` |
| F6 | “前”后接超链接“链接”。同批先在文末插入“新增”，再 `tracked.replace` 修改首段“前” | 预演通过。执行时抛 `UnsupportedFeatureException`，内存中已多出“新增”段 | `PatchEngine.java:144–168,759–762`、`Paragraph.java:703–716` |
| F7 | “前｜旧｜后”，保留左右两侧 run 引用，用 `replaceTrackedRange` 改中间字 | 即时读取左右两侧 `raw()` 身份均变化。现有路径会重建全部 run。新普通替换若照搬会影响引用解析 | `Paragraph.java:724–734`、`ElementResolver.java:64–68,227–240` |
| L1 | `Docx.compare` 比较“前、后”和“前、甲、乙、后” | 接受后为“前、乙、甲、后”，拒绝后中间有两个空段。顺序与拒绝后的空段需分开定义验收 | `DocumentCompareSupport.java:70–73,155–164` |
| L2 | “甲、乙”中读到 `p1` 为乙，文首插丙后用旧 `p1` 删除 | 得到“丙、乙”，甲被删。短 ID 已注明需要重读，缺少跨批次误用防护 | `MarkdownView.java:11–15,74–86`、`PatchEngine.java:1292–1302`、`ToolkitToolContext.java:220–248` |
| L3 | 粗体“总额”＋“{{am｜ount}}”＋斜体“元”，填入 100 | “总额100元”合并到粗体首 run，“元”不再显示斜体 | `TemplateFiller.java:276–316` |
| L4 | `{{#items}}` 单占第一格，第二格 `{{name}}`。另测 `{{#items}}{{name}}` 和非列表数据后重试 | 第一种重开后第一格仍有标记。第二种初次填充用外层 name 替掉整格，补交列表时展开 0 行 | `TemplateFiller.java:189–212,245–255,276–296` |

## 复现入口

在仓库根目录运行以下命令，进入使用当前构建产物的 JShell。诊断时使用的临时目录已脱离开发检出。

```sh
mvn -B -ntp test
report=$(find nondocx-toolkit/target/surefire-reports -name 'TEST-*.xml' | head -1)
cp_test=$(sed -n 's/.*name="java.class.path" value="\([^"]*\)".*/\1/p' "$report")
jshell --class-path "$cp_test"
```

以 F1 和 F3 为例。其余行按上表建立输入并替换对应调用。每次创建新文档，避免其他操作干扰。

```java
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.toolkit.compiler.*;
import java.io.*;
import java.util.*;
Document reopen(Document source) {
    var bytes = new ByteArrayOutputStream();
    source.save(bytes);
    return Docx.open(new ByteArrayInputStream(bytes.toByteArray()));
}
try (var doc = Docx.create()) {
    var p = doc.addParagraph();
    p.addRun("金额为");
    var amount = p.addRun("一百");
    p.addRun("元。");
    amount.replaceTracked("审阅者", "两百");
    for (boolean accept : List.of(true, false)) {
        try (var copy = reopen(doc)) {
            if (accept) copy.trackedChanges().acceptAll();
            else copy.trackedChanges().rejectAll();
            try (var result = reopen(copy)) {
                System.out.println(result.paragraph(0).text());
            }
        }
    }
}
try (var doc = Docx.create()) {
    var p = doc.addParagraph();
    p.addRun("甲");
    p.addRun("甲");
    PatchEngine.apply(doc, List.<Object>of(Map.of(
        "op", "replace_text", "anchor", "p0", "find", "甲", "text", "乙")), null, false);
    try (var result = reopen(doc)) {
        System.out.println(result.paragraph(0).text());
    }
}
```

## 证据边界与分工

`core_research` 和 `toolkit_research` 只读追踪实现与测试，`architecture_options` 比较模块方案，`plan_dependencies` 检查同段多操作和引用依赖。主会话运行基线与上表样例并制定范围。客户端实际显示、底层 I/O 异常回滚、模型调用行为没有通过这些样例验证。

调研使用两条 `acp_researcher` 线程及各一条 `acp_oracle`、`acp_planner` 线程。角色配置为自动选择，未单独授权覆盖模型，沿用宿主默认。宿主未回传实际模型和思考等级，均未确认。
