package io.github.nondirectional.docx.demo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.non.chain.tool.ToolRegistry;
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.exception.DocxIOException;
import io.github.nondirectional.docx.core.api.exception.DocxSaveUncertainException;
import io.github.nondirectional.docx.toolkit.DocxToolkit;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证 {@link DocumentTools}：{@code current_document} 只读句柄 + {@code saveCurrentDocument} 应用层保存。
 *
 * <p>2026-07-17 重构后，{@code saveCurrentDocument} <b>无质检门控</b>——dirty 即落盘（复审改为软警告，不拦截保存）。 覆盖：dirty
 * 落盘、取消拒绝、save 不暴露为工具。
 */
class DocumentToolsTest {

  @Test
  void currentDocumentReturnsHandle(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("正文");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    String docId = data(toolkit.session.openDocx(file.toString()));
    DocumentTools tools = new DocumentTools(toolkit, () -> docId, () -> file);

    ToolResultParser.Snapshot snapshot = ToolResultParser.parse(tools.currentDocument());
    assertTrue(snapshot.success());
    assertEquals(docId, snapshot.dataText());
  }

  @Test
  void saveCurrentDocumentPersistsDirtyNoGate(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("正文");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    String docId = data(toolkit.session.openDocx(file.toString()));
    DocumentTools tools = new DocumentTools(toolkit, () -> docId, () -> file);

    // 内存写入标题
    toolkit.body.insertParagraph(
        docId,
        List.of(
            Map.of(
                "body_index", 0,
                "text", "项目周汇报",
                "heading_level", "H1",
                "alignment", "CENTER")),
        "stop",
        null);

    // dirty 即落盘，无质检门控；qualityReport 由 AgentBridge 复审结论填充，save 内部产空
    DocumentTools.SaveOutcome outcome = tools.saveCurrentDocument(false);
    assertTrue(outcome.saved, "dirty 应直接落盘（无门控）");
    assertEquals("", outcome.qualityReport, "save 内部不再产出质检报告");
    try (Document reopened = Docx.open(file)) {
      assertEquals("项目周汇报", reopened.paragraph(0).text());
    }
  }

  @Test
  void saveRefusedWhenCancelled(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("正文");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    String docId = data(toolkit.session.openDocx(file.toString()));
    DocumentTools tools = new DocumentTools(toolkit, () -> docId, () -> file);

    DocumentTools.SaveOutcome outcome = tools.saveCurrentDocument(true);
    assertFalse(outcome.saved);
    assertTrue(outcome.error.contains("取消"), "取消应说明原因: " + outcome.error);
  }

  /** save_current_document 已从工具表移除——注册表里只剩 current_document。 */
  @Test
  void saveIsNotExposedAsTool(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("正文");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    String docId = data(toolkit.session.openDocx(file.toString()));
    DocumentTools tools = new DocumentTools(toolkit, () -> docId, () -> file);

    ToolRegistry registry = new ToolRegistry().scan(tools);
    assertTrue(registry.hasTool("current_document"), "current_document 应注册");
    assertFalse(registry.hasTool("save_current_document"), "save 不应是 LLM 工具");
    assertFalse(registry.hasTool("save_docx"), "save_docx 不应注册");
    assertTrue(registry.subAgentNames().isEmpty(), "单 Agent 模式不应注册任何 SubAgent");
  }

  @Test
  void currentDocumentRejectsClosedBlankAndMissingHandle(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("正文");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    String docId = data(toolkit.session.openDocx(file.toString()));

    DocumentTools closedTools = new DocumentTools(toolkit, () -> docId, () -> file);
    toolkit.session.closeDocx(docId);
    assertCurrentDocumentClosed(closedTools.currentDocument());

    DocumentTools blankTools = new DocumentTools(toolkit, () -> "  ", () -> file);
    assertCurrentDocumentClosed(blankTools.currentDocument());
    DocumentTools nullTools = new DocumentTools(toolkit, () -> null, () -> file);
    assertCurrentDocumentClosed(nullTools.currentDocument());
    DocumentTools missingTools = new DocumentTools(toolkit, () -> "doc-不存在", () -> file);
    assertCurrentDocumentClosed(missingTools.currentDocument());
  }

  @Test
  void saveCurrentDocumentAtomicallyWritesNewTargetWithParents(@TempDir Path temp)
      throws Exception {
    Path source = temp.resolve("source.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("初稿");
      doc.save(source);
    }
    DocxToolkit toolkit = new DocxToolkit();
    String docId = data(toolkit.session.openDocx(source.toString()));
    Path target = temp.resolve("子目录").resolve("保存结果.docx");
    DocumentTools tools = new DocumentTools(toolkit, () -> docId, () -> target);

    toolkit.body.insertParagraph(
        docId, List.of(Map.of("body_index", 1, "text", "第二批追加")), "stop", null);

    DocumentTools.SaveOutcome outcome = tools.saveCurrentDocument(false);
    assertTrue(outcome.saved);
    assertTrue(outcome.changed);
    assertFalse(outcome.uncertain);
    assertFalse(outcome.handleInvalid);
    assertEquals("", outcome.error);
    try (Document reopened = Docx.open(target)) {
      assertEquals("初稿", reopened.paragraph(0).text());
      assertEquals("第二批追加", reopened.paragraph(1).text());
    }
    // 源文件（非 target）未被改动
    try (Document sourceDoc = Docx.open(source)) {
      assertEquals(1, sourceDoc.paragraphs().size());
    }
  }

  @Test
  void saveFailureKeepsOriginalUntouchedAndReportsOrdinaryFailure(@TempDir Path temp)
      throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("原样");
      doc.save(file);
    }
    byte[] before = Files.readAllBytes(file);
    DocxToolkit toolkit = new DocxToolkit();
    String docId = data(toolkit.session.openDocx(file.toString()));
    // 目标路径设为已存在的目录，触发 Document.saveAtomically 的 IllegalArgumentException 拒绝分支
    DocumentTools tools = new DocumentTools(toolkit, () -> docId, () -> temp);

    toolkit.body.insertParagraph(
        docId, List.of(Map.of("body_index", 1, "text", "不应落盘")), "stop", null);

    DocumentTools.SaveOutcome outcome = tools.saveCurrentDocument(false);
    assertFalse(outcome.saved);
    assertFalse(outcome.changed);
    assertFalse(outcome.uncertain, "移动前拒绝应属普通失败而非结果未知");
    assertFalse(outcome.handleInvalid, "句柄仍有效，不应误标句柄失效");
    assertTrue(outcome.error.contains("保存失败"), outcome.error);
    assertArrayEquals(before, Files.readAllBytes(file), "保存失败时原文件字节必须完全不变");
  }

  @Test
  void saveWithClosedHandleReportsHandleInvalid(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("正文");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    String docId = data(toolkit.session.openDocx(file.toString()));
    toolkit.session.closeDocx(docId);
    DocumentTools tools = new DocumentTools(toolkit, () -> docId, () -> file);

    DocumentTools.SaveOutcome outcome = tools.saveCurrentDocument(false);
    assertFalse(outcome.saved);
    assertFalse(outcome.changed);
    assertTrue(outcome.handleInvalid, "已关闭句柄应返回 handleInvalid=true");
    assertFalse(outcome.uncertain);

    DocumentTools nullIdTools = new DocumentTools(toolkit, () -> null, () -> file);
    assertTrue(nullIdTools.saveCurrentDocument(false).handleInvalid);
  }

  @Test
  void saveOutcomeUncertainFactoryIsStructured() {
    DocumentTools.SaveOutcome uncertain = DocumentTools.SaveOutcome.uncertain("移动结果待核对");
    assertFalse(uncertain.saved);
    assertFalse(uncertain.changed);
    assertTrue(uncertain.uncertain);
    assertFalse(uncertain.handleInvalid);
    assertEquals("移动结果待核对", uncertain.error);

    DocumentTools.SaveOutcome full =
        DocumentTools.SaveOutcome.of(false, false, "", "x", true, true);
    assertTrue(full.uncertain);
    assertTrue(full.handleInvalid);

    // 兼容旧四参工厂：新增标记默认 false
    DocumentTools.SaveOutcome legacy = DocumentTools.SaveOutcome.failed("普通失败");
    assertFalse(legacy.uncertain);
    assertFalse(legacy.handleInvalid);
  }

  @Test
  void saveAtomicallyMapsExceptionsByTypeNotMessage(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("正文");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    String docId = data(toolkit.session.openDocx(file.toString()));

    // 子类异常消息刻意不含「无法确认」等提示词，证明按类型而非消息判断；必须优先于父类 DocxIOException 捕获
    DocumentTools uncertainTools =
        new DocumentTools(
            toolkit,
            () -> docId,
            () -> file,
            (id, path) -> {
              throw new DocxSaveUncertainException("xyz-code-991", new IOException("底层异常"));
            });
    DocumentTools.SaveOutcome uncertain = uncertainTools.saveCurrentDocument(false);
    assertFalse(uncertain.saved);
    assertTrue(uncertain.uncertain, "DocxSaveUncertainException 必须映射为 uncertain=true");
    assertFalse(uncertain.handleInvalid);

    // 父类异常消息故意包含英文 unknown 字样，也不应被误判为 uncertain
    DocumentTools ordinaryFailTools =
        new DocumentTools(
            toolkit,
            () -> docId,
            () -> file,
            (id, path) -> {
              throw new DocxIOException(
                  "unknown targetState 字样但类型为 DocxIOException", new IOException("io"));
            });
    DocumentTools.SaveOutcome ordinary = ordinaryFailTools.saveCurrentDocument(false);
    assertFalse(ordinary.saved);
    assertFalse(ordinary.uncertain, "普通 DocxIOException 必须映射为 uncertain=false");
    assertFalse(ordinary.handleInvalid);

    // 参数异常 IllegalArgumentException 也属移动前普通失败
    DocumentTools illegalArgTools =
        new DocumentTools(
            toolkit,
            () -> docId,
            () -> file,
            (id, path) -> {
              throw new IllegalArgumentException("非法目标");
            });
    assertFalse(illegalArgTools.saveCurrentDocument(false).uncertain);
    toolkit.session.closeDocx(docId);
  }

  private static void assertCurrentDocumentClosed(String raw) {
    ToolResultParser.Snapshot snapshot = ToolResultParser.parse(raw);
    assertFalse(snapshot.success(), raw);
    assertEquals(ToolResultCode.DOCUMENT_CLOSED, snapshot.code(), raw);
    assertTrue(snapshot.message().contains("重新打开文档"), snapshot.message());
  }

  private static String data(String raw) {
    ToolResultParser.Snapshot result = ToolResultParser.parse(raw);
    if (result == null || !result.success() || result.dataText() == null) {
      throw new AssertionError("工具调用失败: " + raw);
    }
    return result.dataText();
  }
}
