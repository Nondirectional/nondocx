package io.github.nondirectional.docx.examples;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.toolkit.compiler.DocumentCompiler;
import io.github.nondirectional.docx.toolkit.compiler.MarkdownParser;
import io.github.nondirectional.docx.toolkit.compiler.MarkdownView;
import io.github.nondirectional.docx.toolkit.compiler.PatchEngine;
import io.github.nondirectional.docx.toolkit.compiler.StyleProfile;
import io.github.nondirectional.docx.toolkit.compiler.TemplateFiller;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 用纯 Java 从 Markdown 创建报价单，按读取快照修改价格说明，再填入金额。 */
public final class CompilerExample {

  private static final String PRICE = "原价 {{amount}} 元";
  private static final String NOTE = "备注：原价以报价单为准";

  private CompilerExample() {}

  /** 在内存中保存、重开并核对报价单，打印重开后的正文。 */
  public static void main(String[] args) {
    createQuote().forEach(System.out::println);
  }

  static List<String> createQuote() {
    var markdown = MarkdownParser.parse(PRICE + "\n\n" + NOTE);
    var profile = StyleProfile.builtin("plain");
    var output = new ByteArrayOutputStream();
    // 直接调用补丁引擎时没有自动回滚。执行失败可能已有部分写入，此处让异常向外传播并丢弃工作文档。
    try (Document doc = DocumentCompiler.compile(markdown, profile).document()) {
      checkQuote(doc, PRICE);
      editPrice(doc, profile);
      var fill = TemplateFiller.fill(doc, Map.of("amount", 100));
      if (!fill.writeApplied() || fill.placeholdersFilled() != 1) {
        throw new IllegalStateException("报价单应恰好填入一次金额，警告信息为 " + fill.warnings());
      }
      doc.save(output);
    }
    try (Document reopened = Docx.open(new ByteArrayInputStream(output.toByteArray()))) {
      return checkQuote(reopened, "含税价 100 元");
    }
  }

  private static void editPrice(Document doc, StyleProfile profile) {
    long generation = 1L;
    var view = MarkdownView.renderForEdit(doc, 10000, "quote", generation);
    String anchor = uniqueAnchor(doc, view, PRICE);
    List<Object> ops =
        List.of(Map.of("op", "replace_text", "anchor", anchor, "find", "原价", "text", "含税价"));

    var preview = PatchEngine.applyFromRead(doc, ops, profile, true, view.snapshot(), generation);
    if (preview.planned().size() != 1 || !preview.changed().isEmpty()) {
      throw new IllegalStateException("预演应只生成一项计划且不改动文档");
    }
    checkQuote(doc, PRICE);

    // 此间没有改动或重新读取文档，可复用同一快照。写入后丢弃快照，下次编辑须重新读取。
    var result = PatchEngine.applyFromRead(doc, ops, profile, false, view.snapshot(), generation);
    if (result.applied() != 1 || !result.changed().equals(List.of(anchor))) {
      throw new IllegalStateException("正式执行应只修改报价段落 " + anchor);
    }
    checkQuote(doc, "含税价 {{amount}} 元");
  }

  static String uniqueAnchor(Document doc, MarkdownView.Rendered view, String target) {
    if (view.truncated()) {
      throw new IllegalStateException("读取视图已截断，无法确认目标段落唯一");
    }
    String anchor = null;
    for (var entry : view.snapshot().paragraphs().entrySet()) {
      if (target.equals(doc.paragraph(entry.getValue().index()).text())) {
        if (anchor != null) {
          throw new IllegalStateException("多个段落完全匹配「" + target + "」");
        }
        anchor = entry.getKey();
      }
    }
    if (anchor == null) {
      throw new IllegalStateException("未找到完全匹配「" + target + "」的段落");
    }
    return anchor;
  }

  private static List<String> checkQuote(Document doc, String expectedPrice) {
    var lines = doc.paragraphs().stream().map(Paragraph::text).collect(Collectors.toList());
    if (!lines.equals(List.of(expectedPrice, NOTE))) {
      throw new IllegalStateException("报价单应包含「" + expectedPrice + "」和原备注，实际为 " + lines);
    }
    return lines;
  }
}
