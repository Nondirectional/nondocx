# 第二期复现记录

2026-12-29 · main · HEAD `6f2cfc5` · [PRD](../prd.md) · [技术设计](../design.md)

在第一期归档后的工作区，用 OpenJDK 21.0.12.1 和已有 Surefire 类路径执行下方 JShell 脚本。全部 DOCX 只在内存中创建和重开。源码定位按当前检出核对，未为本次规划重建 jar 或重新跑全量测试。第一期归档的 [验证记录](../../archive/2026-12/12-29-docx-edit-fidelity/implement.md) 记载 772 项通过，供实施前比对。

## 实测结果

| 场景 | 当前行为 | 应补的断言 |
|---|---|---|
| A · 使用旧锚点 | `readDocument` 返回 `乙 <!-- p1 -->`。指定 `expectedGeneration=1`，文首插丙得到 `[丙][甲][乙]`。继续用 `p1` 删除也返回 `ok`，`changed=["p1"]`，剩下 `[丙][乙]`。两次回执都是 `generation=1` | 实施时从真实响应提取乙的完整锚点。旧值预演和正式提交均须拒绝且保留甲乙。重读后用乙的新值删除只剩丙甲。另测裸 ID，防止测试仅命中格式错误 |
| B · 连续插段 | 调用 `Docx.compare` 所用的 `DocumentCompareSupport.apply`。分别接受、拒绝并重开，依次打印 `[前][乙][甲][后]` 和 `[前][][][后]` | 经公开 `Docx.compare(Path,Path,author)` 在临时目录复测。接受应得 `[前][甲][乙][后]`。拒绝保留两个新空段。另见第一期 [L1](../../archive/2026-12/12-29-docx-edit-fidelity/research/baseline.md) 的路径入口实测 |
| C · 回复批注 | 重开后 `comments().list().size()` 为 2，但子起点在父起点内，子终点在父引用 run 内，子引用 run 又落入子终点内 | 逐个按命名空间、ID、直接父节点及兄弟顺序核对，另查线程元数据和原文字。不要仅断言条目数或 `parentId` |

C 的重开后片段如下，省略命名空间和随机 RSID，仅为阅读增加缩进。

```xml
<w:commentRangeStart w:id="0">
  <w:commentRangeStart w:id="1"/>
</w:commentRangeStart>
<w:r><w:t>正文</w:t></w:r>
<w:commentRangeEnd w:id="0"/>
<w:r>
  <w:commentReference w:id="0"/>
  <w:commentRangeEnd w:id="1">
    <w:r><w:commentReference w:id="1"/></w:r>
  </w:commentRangeEnd>
</w:r>
```

## 重放

从仓库根目录运行。若缺少测试报告或产物已过期，实施阶段先执行 `mvn -B -ntp verify`。脚本固定使用旧接口输入，修复后 A 的裸 `p1` 只验证兼容性拒绝。脚本中的 `jshell` 需要注意检查输出有无编译错误。

```sh
report=$(find nondocx-toolkit/target/surefire-reports -name 'TEST-*.xml' | head -1)
cp_test=$(sed -n 's/.*name="java.class.path" value="\([^"]*\)".*/\1/p' "$report")
jshell --class-path "$cp_test" - <<'JAVA'
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.internal.compare.DocumentCompareSupport;
import io.github.nondirectional.docx.toolkit.*;
import io.github.nondirectional.docx.toolkit.ref.ReferenceContext;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
Document reopen(Document source) {
    var out = new ByteArrayOutputStream();
    source.save(out);
    return Docx.open(new ByteArrayInputStream(out.toByteArray()));
}
void show(Document d) {
    System.out.println(d.paragraphs().stream().map(p -> "[" + p.text() + "]").collect(java.util.stream.Collectors.joining()));
}
try (var d = Docx.create()) {
    d.addParagraph("甲");
    d.addParagraph("乙");
    var api = new CompilerTools(Map.of("doc-1", d), new AtomicInteger(), new ReferenceContext(), Map.of("doc-1", 1L), new DocxToolkit().qualityCheck);
    System.out.println(api.readDocument("doc-1", null));
    System.out.println(api.editDocument("doc-1", List.of(Map.of("op","insert","position","start","block","丙")), false, null, 1));
    show(d);
    System.out.println(api.editDocument("doc-1", List.of(Map.of("op","delete","anchor","p1")), false, null, 1));
    show(d);
}
try (var a = Docx.create(); var b = Docx.create()) {
    for (String s : List.of("前","后")) a.addParagraph(s);
    for (String s : List.of("前","甲","乙","后")) b.addParagraph(s);
    try (var working = reopen(a)) {
        DocumentCompareSupport.apply(a,b,working,"审阅");
        for (boolean accept : List.of(true, false)) {
            try (var copy = reopen(working)) {
                if (accept) copy.trackedChanges().acceptAll();
                else copy.trackedChanges().rejectAll();
                try (var result = reopen(copy)) { show(result); }
            }
        }
    }
}
try (var d = Docx.create()) {
    var p = d.addParagraph("正文");
    var root = p.addComment("甲", "意见");
    d.comments().reply(root.id(), "乙", "同意");
    try (var copy = reopen(d)) {
        System.out.println(copy.comments().list().size());
        System.out.println(copy.paragraph(0).raw().getCTP().xmlText());
    }
}
JAVA
```

## 证据边界与分工

- 两个 `acp_researcher` 线程分别追踪 core 的比较、回复实现与 toolkit 的消费端、截断和错误提示。`acp_oracle` 比较读取快照、长期引用和独立版本参数。`acp_planner` 负责检查回复与破坏性操作在同批执行时的依赖。以上分工均只读。角色配置为自动选择，沿用宿主默认以遵守模型覆盖权限，实际模型与推理等级未确认。
- 主会话运行上述三个探针，核对取舍并编写任务材料。表格漂移、畸形输入拒绝、混批冲突、客户端及真实模型均列为后续验证项。本次没有修改产品代码、测试、规范或历史归档。
