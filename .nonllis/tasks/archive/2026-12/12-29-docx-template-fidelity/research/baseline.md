# 第四期基线 · 模板最小复现

[PRD](../prd.md) · [技术设计](../design.md) · `main@89c19a7` · 2026-12-29 · JDK 21.0.12.1 · POI 5.2.5

使用第三期构建留下的 toolkit Surefire 类路径，DOCX 均在内存中创建和重开。第三期 [归档记录](../../12-29-docx-batch-recovery/implement.md) 记载 JDK 11 和 21 各通过 977 项。本次规划没有重新构建或运行全量测试。

| 编号 | 当前实测 | 应有结果 |
|---|---|---|
| T1 | 重开后“总额100元”全部进入粗体首 run，斜体末 run 为空 | “总额”粗体，“100”普通，“元”斜体 |
| T2 | 首末两格仍含 `{{#items}}` 和 `{{/items}}` | 两格为空，单元格结构保留 |
| T3 | 非列表输入提示保留模板行，实际写成“外层、9”，重开补交列表展开 0 行 | 首次零写入，补交后两行正确 |
| T4 | 超链接 `{{link}}` 仍在，末尾追加“新值”，计数 1 | 链接与原文保留，告警，计数 0 |
| T5 | 第二项缺数量时先展开两行，保存重开后补交完整列表仍留下 `{{qty}}` | 缺值时暂不展开，补齐后一次展开完整两行 |

## 重放

在仓库根目录执行。若测试报告过期，实施阶段先运行 `mvn -B -ntp verify`。JShell 脚本需核对实际输出，不能只判断退出状态。

```sh
report=$(find nondocx-toolkit/target/surefire-reports -name 'TEST-*.xml' | head -1)
cp_test=$(sed -n 's/.*name="java.class.path" value="\([^"]*\)".*/\1/p' "$report")
jshell --class-path "$cp_test" - <<'JAVA'
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.toolkit.compiler.TemplateFiller;
import java.util.*;
import java.io.*;
Document reopen(Document src) {
  var out=new ByteArrayOutputStream();
  src.save(out);
  return Docx.open(new ByteArrayInputStream(out.toByteArray()));
}
void show(Document d) {
  for (var p:d.paragraphs()) {
    System.out.println("paragraph="+p.text());
    for(var r:p.runs()) System.out.println("["+r.text()+"] bold="+r.isBold()+" italic="+r.isItalic());
  }
  for (var t:d.tables()) for (var row:t.rows()) {
    System.out.println(row.cells().stream().map(c->"["+c.text()+"]").collect(java.util.stream.Collectors.joining()));
  }
}
void fill(Document d,Map<String,Object> data) {
  var r=TemplateFiller.fill(d,data);
  System.out.println("filled="+r.placeholdersFilled()+" rows="+r.rowsExpanded()+" write="+r.writeApplied()+" "+r.warnings());
}
try (var d=Docx.create()) {
  var p=d.addParagraph();
  p.addRun("总额").bold(true);
  p.addRun("{{am");
  p.addRun("ount}}");
  p.addRun("元").italic(true);
  d.addTable().row(r->r.cell("{{#items}}").cell("{{name}}").cell("{{/items}}"));
  fill(d,Map.of("amount",100,"items",List.of(Map.of("name","甲"))));
  try(var copy=reopen(d)){show(copy);}
}
try (var d=Docx.create()){
  d.addTable().row(r->r.cell("{{#items}}{{name}}").cell("{{qty}}"));
  fill(d,Map.of("items","非列表","name","外层","qty",9));
  try(var copy=reopen(d)){
    show(copy);
    fill(copy,Map.of("items",List.of(Map.of("name","甲","qty",1), Map.of("name","乙","qty",2))));
    try(var result=reopen(copy)){show(result);}
  }
}
try (var d=Docx.create()){
  d.addParagraph().addHyperlink("{{link}}","https://example.com");
  fill(d,Map.of("link","新值"));
  try(var copy=reopen(d)){show(copy);}
}
try (var d=Docx.create()){
  d.addTable().row(r->r.cell("{{#items}}{{name}}").cell("{{qty}}"));
  fill(d,Map.of("items",List.of(Map.of("name","甲","qty",1), Map.of("name","乙"))));
  try(var copy=reopen(d)){
    show(copy);
    fill(copy,Map.of("items",List.of(Map.of("name","甲","qty",1), Map.of("name","乙","qty",2))));
    show(copy);
  }
}
JAVA
```

## 原始输出

略去 Log4j 简单日志回退提示。

```text
filled=2 rows=1 write=true []
paragraph=总额100元
[总额100元] bold=true italic=false
[] bold=false italic=false
[] bold=false italic=false
[] bold=false italic=true
[{{#items}}][甲][{{/items}}]
filled=2 rows=0 write=true [表格行区段 {{items}} 的数据不是列表（实际 String），模板行保留原样]
[外层][9]
filled=0 rows=0 write=false []
[外层][9]
filled=1 rows=0 write=true []
paragraph={{link}}新值
[新值] bold=false italic=false
filled=3 rows=2 write=true [表格单元格 占位符 {{qty}} 无对应数据，保留原样]
[甲][1]
[乙][{{qty}}]
filled=0 rows=0 write=false [表格单元格 占位符 {{qty}} 无对应数据，保留原样]
[甲][1]
[乙][{{qty}}]
```

## 调研分工

两个只读 `acp_researcher` 分别核对 core 范围、复制行与缓存，以及模板调用链、旧测试、第三期恢复和保存契约。遵守角色设置，沿用宿主默认，实际模型与推理等级未确认。主会话运行上述探针并确定第四期方案。此处只证明改前行为，尚未验证改后格式、客户端或模型结果。
