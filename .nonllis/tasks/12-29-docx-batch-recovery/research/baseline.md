# 第三期现场复现和备份成本

[PRD](../prd.md) · [技术设计](../design.md) · 2026-12-29 · `main@2a1d4e4` · POI 5.2.5 · Temurin 21.0.12.1

使用当前工作区第二期构建留下的 Surefire 类路径和 Java 单文件启动器。DOCX 全部在内存创建，未修改产品或测试源文件，也未重新构建。第二期 [归档验证](../../archive/2026-12/12-29-docx-structure-addressing/implement.md) 记录 JDK 11 和 21 各通过 874 项，分布为 core 432、toolkit 373、examples 20、demo 49。归档明确将执行期注入及预演误触发保存留给后续。

## 1. 实测

| 编号 | 输入 | 当前结果 | 第三期回归断言 |
|---|---|---|---|
| R1 | “初稿”上成功追加“批次甲”，尚未保存。下一批依次追加“批次乙”和“最后一条”。用测试专用 POI 子类在第二条已创建段落后抛异常 | `invalid_argument`，代次仍为 1，活会话是“初稿 / 批次甲 / 批次乙 / 空段” | 只保留初稿和甲。失败回执明确恢复成功，代次为 2，乙和空段都消失。此例不依赖非法输入，适合长期测试 |
| R2 | 批次甲后重新读取，接着在同批追加乙与 `comment.add`，作者只含一个全角空格 U+3000 | 预演通过，正式调用第二条报错。读取快照被清除，内存及保存重开后均有乙 | 统一作者空白判断。预演和执行均在预检拒绝，不制作备份，代次和读取快照保留。覆盖修订和批注共同的作者校验 |
| R3 | 两段 `{{first}}`、`{{last}}`。给后者传入 `toString()` 抛异常的 Java 值 | 填充失败，第一段已变为“已改”，第二段仍为占位符 | 恢复到填充前两段，调用前已有的其他内容不丢。这里用 Java 值注入故障，普通 JSON 不含此对象 |
| R4 | 给含表头和 `{{#items}}{{name}}` 模板行的表传空列表 | 行数从 2 降到 1，`placeholdersFilled / rowsExpanded / paragraphsDropped` 均为 0。另在 R1 成功追加时 `applied=1` 且 `changed=[]` | 两例都应触发保存。只有缺键警告且没有任何写操作的填充不触发保存 |

R1 与 R2 使用独立文档。脚本为节省准备步骤，在 R2 后继续做 R3 和 R4，每例比较操作前后差异。实施时拆成独立测试。R1 的真实异常发生在 `PatchEngine.java:240–243` 的执行循环里。R2 的工具侧 `PatchEngine.java:1471–1476` 使用 `trim().isEmpty()`，core 侧 `Paragraph.java:952–957` 使用 `isBlank()`。

## 2. 备份成本初测

每组独立 JVM。文档含三 run 段落、三列表、一条根批注、一条回复和一笔插入修订。对同一文档预热 3 次、测 9 次。逐次验证原段对象身份和副本段行数、批注数、修订数。下表为一次本机实测，脚本在末尾。

| 正文段数 / 表格行数 | 压缩字节 | 序列化中位耗时 | 序列化加重开中位耗时 | 采样堆增量最大值 |
|---|---:|---:|---:|---:|
| 120 / 12 | 5,520 | 5.0 ms | 11.6 ms | 4.0 MiB |
| 3,000 / 300 | 27,961 | 13.8 ms | 33.0 ms | 32.0 MiB |

序列化含输出流拷贝，重开含 `Docx.open(InputStream)`。计时不含编辑、关闭、验证、落盘。约每 2 ms 读取一次堆用量，报告相对每轮起点的最大观测增量，可能漏掉短峰，受 GC 影响。该数值不能代替进程峰值或生产容量上限。两个样例的文本重复度高，未覆盖图片密集或接近堆上限的大包。设计暂选执行前打开备用文档，实施时按设计补测端到端结果。

## 3. 重放 R1–R4

下方两段脚本已在仓库根目录用 Linux、zsh 和 JDK 21 重放。请在 zsh 中执行，Java 单文件启动器读取 `/dev/stdin` 需要可定位的输入文件，某些 Bash 版本以管道提供短 here-document 会报 `Illegal seek`。报告缺失或代码已更新时，实施阶段先完成 `mvn -B -ntp verify`。留意本地 Log4j 简单日志回退提示，与批次失败原因分开判断。

```sh
report=$(find nondocx-toolkit/target/surefire-reports -name 'TEST-*.xml' | head -1)
cp_test=$(sed -n 's/.*name="java.class.path" value="\([^"]*\)".*/\1/p' "$report")
java -Xmx512m --class-path "$cp_test" --source 11 /dev/stdin <<'JAVA'
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.toolkit.*;
import io.github.nondirectional.docx.toolkit.ref.ReferenceContext;
import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
class Proof {
  static String show(Document x) {
    return x.paragraphs().stream().map(p->p.text()).collect(Collectors.joining(" / "));
  }
  static void print(String raw) {
    var r=ToolResultParser.parse(raw);
    System.out.println(r.code()+" "+r.message()+" "+r.dataText());
  }
  static class StopOnFourth extends org.apache.poi.xwpf.usermodel.XWPFDocument {
    private int calls;
    public org.apache.poi.xwpf.usermodel.XWPFParagraph createParagraph() {
      var result=super.createParagraph();
      if (++calls==4) throw new IllegalStateException("第二条执行中止");
      return result;
    }
  }
  static void midOp(){
    var sessions=new HashMap<String,Document>();
    try {
      var doc=new Document(new StopOnFourth());
      sessions.put("d",doc);
      var gens=new HashMap<>(Map.of("d",1L));
      var api=new CompilerTools(sessions,new AtomicInteger(),new ReferenceContext(),gens,new DocxToolkit().qualityCheck);
      doc.addParagraph("初稿");
      var a=Map.<String,Object>of("op","insert","block","批次甲");
      var b=Map.<String,Object>of("op","insert","block","批次乙");
      var c=Map.<String,Object>of("op","insert","block","最后一条");
      print(api.editDocument("d",List.of(a),false,null,1));
      print(api.editDocument("d",List.of(b,c),false,null,1));
      System.out.println("fault gen="+gens.get("d")+" "+show(sessions.get("d")));
    } finally {
      if(sessions.get("d")!=null) sessions.get("d").close();
    }
  }
  public static void main(String[] args) {
    midOp();
    try (var doc=Docx.create()) {
      var sessions=new HashMap<String,Document>();
      sessions.put("d",doc);
      var ref=new ReferenceContext();
      var gens=new HashMap<>(Map.of("d",1L));
      var api=new CompilerTools(sessions,new AtomicInteger(),ref,gens,new DocxToolkit().qualityCheck);
      doc.addParagraph("初稿");
      var a=Map.<String,Object>of("op","insert","position","end","block","批次甲");
      var b=Map.<String,Object>of("op","insert","position","end","block","批次乙");
      print(api.editDocument("d",List.of(a),false,null,1));
      String read=ToolResultParser.parse(api.readDocument("d",null)).dataText();
      String id=java.util.regex.Pattern.compile("p0@[0-9a-f]{16}").matcher(read).results().findFirst().get().group();
      var bad=Map.<String,Object>of("op","comment.add","anchor",id,"text","批注","author","\u3000");
      for (boolean dry : List.of(true,false)) {
        print(api.editDocument("d",List.of(b,bad),dry,null,1));
        System.out.println("view="+(ref.readSnapshot("d")!=null)+" gen="+gens.get("d")+" "+show(sessions.get("d")));
      }
      var out=new ByteArrayOutputStream();
      sessions.get("d").save(out);
      try (var copy=Docx.open(new ByteArrayInputStream(out.toByteArray()))) {
        System.out.println("reopen="+show(copy));
      }
      var live=sessions.get("d");
      live.addParagraph("{{first}}");
      live.addParagraph("{{last}}");
      Object fault=new Object(){public String toString(){throw new IllegalStateException("模拟异常");}};
      print(api.fillTemplate("d",Map.of("first","已改","last",fault),null));
      System.out.println("fill="+show(sessions.get("d")));
      var table=sessions.get("d").addTable();
      table.row(r->r.cell("表头"));
      table.row(r->r.cell("{{#items}}{{name}}"));
      System.out.println("rows before="+table.rows().size());
      print(api.fillTemplate("d",Map.of("items",List.of()),null));
      System.out.println("rows after="+sessions.get("d").tables().get(0).rows().size());
    }
  }
}
JAVA
```

## 4. 重放成本初测

从本页提取脚本再次执行，120 段和 3,000 段的序列化加重开中位耗时分别为 14.3 ms 和 34.2 ms，堆增量分别为 5.0 MiB 和 32.0 MiB。耗时会波动，文档随机元数据也会让压缩大小略有差异。

```sh
report=$(find nondocx-toolkit/target/surefire-reports -name 'TEST-*.xml' | head -1)
cp_test=$(sed -n 's/.*name="java.class.path" value="\([^"]*\)".*/\1/p' "$report")
for n in 120 3000; do
java -Xms256m -Xmx768m --class-path "$cp_test" --source 11 /dev/stdin "$n" <<'JAVA'
import io.github.nondirectional.docx.core.Docx;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.lang.management.*;
class Cost {
  static long used(){return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();}
  static double median(long[] t){return Arrays.stream(t).sorted().toArray()[t.length/2]/1e6;}
  public static void main(String[] args) throws Exception {
    int n=Integer.parseInt(args[0]);
    try(var src=Docx.create()){
      for (int i=0;i<n;i++){
        var p=src.addParagraph("第"+i+"条 结算应以完成验收并收到发票为准。");
        p.addRun("金额"+(i*29)).bold(true);
        p.addRun("元，含税。");
      }
      var t=src.addTable();
      for(int i=0;i<n/10;i++){int idx=i;t.row(r->r.cell("项目"+idx).cell("已验收").cell("合计"+idx));}
      var root=src.paragraph(0).addComment("审阅","待核");
      src.comments().reply(root.id(),"编辑","收到");
      src.paragraph(1).addInsertion("作者","补充");
      var first=src.paragraph(0).raw();
      int reps=9, size=0;
      long[] save=new long[reps],both=new long[reps];
      long maxBytes=0;
      for(int i=-3;i<reps;i++){
        System.gc(); Thread.sleep(45);
        AtomicBoolean run=new AtomicBoolean(true);
        long base=used();
        AtomicLong peak=new AtomicLong(base);
        Thread monitor=new Thread(()->{
          while(run.get()){
            peak.accumulateAndGet(used(), Math::max);
            java.util.concurrent.locks.LockSupport.parkNanos(2000000);
          }
        });
        monitor.setDaemon(true);monitor.start();
        long a=System.nanoTime();
        var out=new ByteArrayOutputStream();
        src.save(out);
        byte[] b=out.toByteArray();
        long mid=System.nanoTime();
        try(var copy=Docx.open(new ByteArrayInputStream(b))){
          long end=System.nanoTime();
          run.set(false);monitor.join();
          if(i>=0){
            save[i]=mid-a;both[i]=end-a;size=b.length;
            maxBytes=Math.max(maxBytes,peak.get()-base);
          }
          if(copy.paragraphs().size()!=n || copy.tables().get(0).rows().size()!=n/10
              || copy.comments().list().size()!=2 || copy.trackedChanges().list().size()!=1
              || src.paragraph(0).raw()!=first)throw new AssertionError();
        }
      }
      System.out.printf(Locale.ROOT,"p=%d rows=%d zip=%d B save=%.1f ms save+open=%.1f ms sampleDelta=%.1f MiB%n",
        n,n/10,size,median(save),median(both),maxBytes/1048576.0);
    }
  }
}
JAVA
done
```

## 5. 调研责任与证据范围

两条 `acp_researcher` 线程分别追踪 compiler 批次和 demo 轮末保存，`acp_oracle` 比较内存恢复方案，`acp_planner` 核对恢复失败及重开失败的依赖。各角色只读，配置为自动选择、均衡策略、无思考上限，按宿主权限沿用默认，具体模型和推理等级未确认。主会话核实归档与调用链，执行本页探针并形成方案。

磁盘目标截断风险来自 `Document.save(Path)` 的直接开流顺序，demo 行为来自调用链和现有测试。本次没有对磁盘文件注入故障，没有启动 demo、OnlyOffice、真实模型或客户端，也未对第三期方案做产品实现验证。
