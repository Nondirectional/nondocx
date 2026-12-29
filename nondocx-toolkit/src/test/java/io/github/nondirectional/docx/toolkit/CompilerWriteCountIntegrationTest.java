package io.github.nondirectional.docx.toolkit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 跨工具编译器写入计数（{@link SessionTools#compilerWriteCount}）与门面共享生命周期的端到端集成测试。
 *
 * <p>验证 {@link DocxToolkit} 注入共享计数器后，{@link CompilerTools}
 * 各工具成功写入、预演、预检拒绝、零写入填充、批次恢复与句柄关闭/重开对计数的精确影响。
 */
class CompilerWriteCountIntegrationTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void sharedCounterReflectsCompilerWritesAcrossHandleLifecycle(@TempDir Path temp)
      throws Exception {
    Path file = temp.resolve("seed.docx");
    try (Document seed = Docx.create()) {
      seed.addParagraph("初稿");
      seed.save(file);
    }

    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(file.toString()));
    String otherId = ToolTestSupport.extractDocId(tk.session.openDocx(file.toString()));
    assertThat(tk.session.compilerWriteCount(docId)).isZero();
    assertThat(tk.session.compilerWriteCount(otherId)).isZero();

    // 纯读取、纯预演、纯预检拒绝均不计写入
    assertThat(ToolTestSupport.parse(tk.compiler.readDocument(docId, null)).success()).isTrue();
    assertThat(tk.session.compilerWriteCount(docId)).isZero();

    String positionless = "positionless-insert";
    List<Map<String, Object>> previewOps =
        List.of(Map.of("op", "insert", "position", "end", "block", "预演"));
    String dryRaw = tk.compiler.editDocument(docId, previewOps, true, null, null);
    assertThat(ToolTestSupport.parse(dryRaw).success()).isTrue();
    assertDataField(dryRaw, "writeApplied", false);
    assertThat(tk.session.compilerWriteCount(docId)).isZero();
    assertThat(tk.session.references.readSnapshot(docId)).isNotNull();

    List<Map<String, Object>> rejectedOps =
        List.of(
            Map.of("op", "insert", "position", "end", "block", "乙"),
            Map.of("op", "comment.add", "anchor", "p0", "text", "批注", "author", "甲"));
    String rejectedRaw = tk.compiler.editDocument(docId, rejectedOps, false, null, null);
    assertThat(ToolTestSupport.parse(rejectedRaw).success()).isFalse();
    assertThat(tk.session.compilerWriteCount(docId)).isZero();

    // 无位置正式插入成功计 1，且保留活对象
    Object rawBefore = tk.session.getDocument(docId).raw();
    List<Map<String, Object>> batchA =
        List.of(Map.of("op", "insert", "position", "end", "block", "甲"));
    String okA = tk.compiler.editDocument(docId, batchA, false, null, null);
    assertThat(ToolTestSupport.parse(okA).success()).isTrue();
    assertDataField(okA, "writeApplied", true);
    assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(1L);
    assertThat(tk.session.getDocument(docId).raw()).isSameAs(rawBefore);
    assertThat(tk.session.compilerWriteCount(otherId)).isZero();

    // 纯缺键 warning 无写入填充：成功返回、writeApplied=false、计数不增，但清快照
    tk.session.getDocument(docId).addParagraph("{{name}}");
    tk.compiler.readDocument(docId, null);
    assertThat(tk.session.references.readSnapshot(docId)).isNotNull();
    String missingFill = tk.compiler.fillTemplate(docId, Map.of("other", "值"), null);
    assertThat(ToolTestSupport.parse(missingFill).success()).isTrue();
    assertDataField(missingFill, "writeApplied", false);
    assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(1L);
    assertThat(tk.session.references.readSnapshot(docId)).isNull();

    // 空列表删模板行（R4）：三项业务计数全 0 但真实删行，计数 +1
    var table = tk.session.getDocument(docId).addTable();
    table.row(r -> r.cell("表头"));
    table.row(r -> r.cell("{{#items}}{{name}}"));
    String emptyListFill = tk.compiler.fillTemplate(docId, Map.of("items", List.of()), null);
    assertThat(ToolTestSupport.parse(emptyListFill).success()).isTrue();
    assertDataField(emptyListFill, "writeApplied", true);
    assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(2L);
    assertThat(tk.session.getDocument(docId).tables().get(0).rows()).hasSize(1);

    // create_document 成功替换：计数 +1、代次 +1、清快照
    tk.compiler.readDocument(docId, null);
    long genBeforeCreate = generationOf(tk.compiler.readDocument(docId, null));
    // 上一步 readDocument 会更新快照；create 成功后快照清空
    String createRaw = tk.compiler.createDocument(docId, "# 新文档\n\n正文", "plain");
    assertThat(ToolTestSupport.parse(createRaw).success()).isTrue();
    assertDataField(createRaw, "writeApplied", true);
    assertThat(generationOf(createRaw)).isEqualTo(genBeforeCreate + 1);
    assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(3L);
    assertThat(tk.session.references.readSnapshot(docId)).isNull();

    // create 失败不增计数、不换代
    long genAfterCreate = generationOf(tk.compiler.readDocument(docId, null));
    String badCreate = tk.compiler.createDocument(docId, "# x", "不存在的profile");
    assertThat(ToolTestSupport.parse(badCreate).success()).isFalse();
    assertThat(generationOf(tk.compiler.readDocument(docId, null))).isEqualTo(genAfterCreate);
    assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(3L);

    // reopen 换代保留写入计数；保存不增计数、不改代次
    tk.session.reopen(docId, file.toString());
    assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(3L);
    assertThat(
            ToolTestSupport.parse(tk.session.saveDocx(docId, temp.resolve("saved.docx").toString()))
                .success())
        .isTrue();
    assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(3L);

    // close 释放计数，其他句柄不受影响
    tk.session.closeDocx(docId);
    assertThatThrownBy(() -> tk.session.compilerWriteCount(docId))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(tk.session.compilerWriteCount(otherId)).isZero();
    assertThat(tk.session.getDocument(docId)).isNull();
    tk.session.closeDocx(otherId);
  }

  @Test
  void rolledBackBatchKeepsPriorWriteCountAndNextEditCountsAgain() throws Exception {
    Map<String, Document> sessions = new HashMap<>();
    Map<String, Long> generations = new HashMap<>();
    generations.put("d", 1L);
    CompilerWriteTracker tracker = new CompilerWriteTracker();
    QualityCheckTools quality = new DocxToolkit().qualityCheck;
    CompilerTools api =
        new CompilerTools(
            sessions,
            new AtomicInteger(),
            new io.github.nondirectional.docx.toolkit.ref.ReferenceContext(),
            generations,
            quality,
            tracker);

    ArmedCreateParagraphXwpf xwpf = new ArmedCreateParagraphXwpf();
    Document doc = new Document(xwpf);
    sessions.put("d", doc);
    doc.addParagraph("初稿");

    List<Map<String, Object>> a = List.of(Map.of("op", "insert", "position", "end", "block", "甲"));
    assertThat(ToolTestSupport.parse(api.editDocument("d", a, false, null, 1)).success()).isTrue();
    assertThat(tracker.count("d")).isEqualTo(1L);
    assertThat(generations.get("d")).isEqualTo(1L);

    xwpf.armed = true;
    xwpf.createCalls = 0;
    List<Map<String, Object>> b =
        List.of(
            Map.of("op", "insert", "position", "end", "block", "乙"),
            Map.of("op", "insert", "position", "end", "block", "不应落盘"));
    String failed = api.editDocument("d", b, false, null, 1);
    ToolResultParser.Snapshot parsed = ToolTestSupport.parse(failed);
    assertThat(parsed.isFailure()).isTrue();
    assertThat(parsed.code()).isEqualTo(ToolResultCode.BATCH_ROLLED_BACK);
    assertThat(tracker.count("d")).isEqualTo(1L);
    assertThat(generations.get("d")).isEqualTo(2L);

    List<String> texts = new ArrayList<>();
    for (var p : sessions.get("d").paragraphs()) {
      texts.add(p.text());
    }
    assertThat(texts).containsExactly("初稿", "甲");

    // 恢复后重读续写成功，计数在保留前批基础上再 +1
    String readRaw = api.readDocument("d", null);
    assertThat(generationOf(readRaw)).isEqualTo(2L);
    assertThat(ToolTestSupport.parse(api.editDocument("d", a, false, null, 2)).success()).isTrue();
    assertThat(tracker.count("d")).isEqualTo(2L);
    assertThat(sessions.get("d").paragraphs()).hasSize(3);
    sessions.get("d").close();
  }

  private static long generationOf(String raw) throws IOException {
    ToolResultParser.Snapshot snap = ToolTestSupport.parse(raw);
    JsonNode node = MAPPER.readTree(snap.dataText());
    return node.get("generation").asLong();
  }

  private static void assertDataField(String raw, String field, boolean expected)
      throws IOException {
    ToolResultParser.Snapshot snap = ToolTestSupport.parse(raw);
    assertThat(snap).as("应解析结构化回执: %s", raw).isNotNull();
    JsonNode node = MAPPER.readTree(snap.dataText());
    assertThat(node.has(field)).as("data 应含 %s: %s", field, raw).isTrue();
    assertThat(node.get(field).asBoolean()).isEqualTo(expected);
  }

  /** 只在显式武装后按本次调用计数，在第二次 createParagraph 已入树后抛错的 POI 子类。 */
  private static final class ArmedCreateParagraphXwpf extends XWPFDocument {
    boolean armed;
    int createCalls;

    @Override
    public XWPFParagraph createParagraph() {
      XWPFParagraph p = super.createParagraph();
      if (armed && ++createCalls == 2) {
        throw new IllegalStateException("模拟批次乙第二条执行中断");
      }
      return p;
    }
  }
}
