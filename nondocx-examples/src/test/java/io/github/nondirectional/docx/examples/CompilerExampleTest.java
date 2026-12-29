package io.github.nondirectional.docx.examples;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.toolkit.compiler.MarkdownView;
import org.junit.jupiter.api.Test;

final class CompilerExampleTest {

  @Test
  void editsOnlyThePriceAndFillsTheAmountBeforeReopening() {
    assertThat(CompilerExample.createQuote()).containsExactly("含税价 100 元", "备注：原价以报价单为准");
  }

  @Test
  void selectsTheIssuedAnchorByWholeParagraphText() {
    try (Document doc = Docx.create()) {
      doc.addParagraph("备注：原价");
      doc.addParagraph("原价");
      var view = MarkdownView.renderForEdit(doc, 10000, "quote", 1L);
      String anchor = CompilerExample.uniqueAnchor(doc, view, "原价");
      assertThat(view.snapshot().paragraph(anchor).index()).isEqualTo(1);
      assertThatIllegalStateException()
          .isThrownBy(() -> CompilerExample.uniqueAnchor(doc, view, "备注"))
          .withMessageContaining("未找到");
    }
  }

  @Test
  void rejectsDuplicateMatchesAndTruncatedViews() {
    try (Document doc = Docx.create()) {
      doc.addParagraph("原价");
      doc.addParagraph("原价");
      var full = MarkdownView.renderForEdit(doc, 10000, "quote", 1L);
      assertThatIllegalStateException()
          .isThrownBy(() -> CompilerExample.uniqueAnchor(doc, full, "原价"))
          .withMessageContaining("多个段落");

      int firstLine = full.markdown().indexOf('\n') + 1;
      var partial = MarkdownView.renderForEdit(doc, firstLine, "quote", 1L);
      assertThat(partial.snapshot().paragraphs()).hasSize(1);
      assertThatIllegalStateException()
          .isThrownBy(() -> CompilerExample.uniqueAnchor(doc, partial, "原价"))
          .withMessageContaining("截断");
    }
  }
}
