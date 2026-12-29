package io.github.nondirectional.docx.toolkit.compiler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.exception.UnsupportedFeatureException;
import io.github.nondirectional.docx.core.api.image.ImageType;
import io.github.nondirectional.docx.core.api.table.Cell;
import io.github.nondirectional.docx.core.api.table.Row;
import io.github.nondirectional.docx.core.api.table.Table;
import io.github.nondirectional.docx.core.api.text.Hyperlink;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.core.api.text.Run;
import io.github.nondirectional.docx.toolkit.ref.DocumentRef;
import io.github.nondirectional.docx.toolkit.ref.ElementResolver;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STBorder;

/**
 * {@link TemplateFiller} 契约测试：mustache 子集的值替换 / 条件块 / 表格模板行 + 宽容降级。
 *
 * <p>重点覆盖 Word 将占位符拆进多个 run、表格行复制保留格式，以及数据不全时重开原文档继续填充。
 */
class TemplateFillerTest {

  private static Document reopen(Document doc) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    doc.save(out);
    return Docx.open(new ByteArrayInputStream(out.toByteArray()));
  }

  private static void assertNoWrite(TemplateFiller.FillResult result) {
    assertThat(result.placeholdersFilled()).isZero();
    assertThat(result.rowsExpanded()).isZero();
    assertThat(result.paragraphsDropped()).isZero();
    assertThat(result.writeApplied()).isFalse();
  }

  // ==================== 值替换 ====================

  @Test
  void splitAmountPreservesAdjacentRunsAndFirstCharacterStyleInBodyAndCell() {
    try (Document doc = Docx.create()) {
      Paragraph body = doc.addParagraph();
      Paragraph cell = doc.addTable().addRow().addCell().addParagraph();
      for (Paragraph p : List.of(body, cell)) {
        p.addRun("总额").bold();
        Run start = p.addRun("{{am").font("Arial").color("123456");
        start.raw().getCTR().getRPr().getRFontsArray(0).setEastAsia("宋体");
        p.addRun("ount}}").underline();
        p.addRun("元").italic();
      }
      ElementResolver resolver = new ElementResolver(new DocumentRef("conv", 1L), doc);
      Run suffix = body.run(3);
      var ref = resolver.reference(suffix);

      TemplateFiller.FillResult result = TemplateFiller.fill(doc, Map.of("amount", 100));

      assertThat(result.placeholdersFilled()).isEqualTo(2);
      assertThat(result.warnings()).isEmpty();
      assertAmount(body);
      assertAmount(cell);
      assertThat(resolver.resolve(ref).raw()).isSameAs(suffix.raw());
      resolver.resolve(ref).color("AABBCC");
      assertThat(body.run(2).color()).isEqualTo("AABBCC");
      try (Document copy = reopen(doc)) {
        assertAmount(copy.paragraph(0));
        assertThat(copy.paragraph(0).run(2).color()).isEqualTo("AABBCC");
        assertAmount(copy.tables().get(0).row(0).cell(0).paragraph(0));
      }
    }
  }

  private static void assertAmount(Paragraph p) {
    assertThat(p.text()).isEqualTo("总额100元");
    assertThat(p.runs()).extracting(Run::text).containsExactly("总额", "100", "元");
    assertThat(p.runs()).extracting(Run::isBold).containsExactly(true, false, false);
    assertThat(p.runs()).extracting(Run::isItalic).containsExactly(false, false, true);
    assertThat(p.run(1).isUnderline()).isFalse();
    assertThat(p.run(1).color()).isEqualTo("123456");
    var fonts = p.run(1).raw().getCTR().getRPr().getRFontsArray(0);
    assertThat(fonts.getAscii()).isEqualTo("Arial");
    assertThat(fonts.getEastAsia()).isEqualTo("宋体");
  }

  @Test
  void fillsPlaceholdersIncludingSplitRuns() {
    Document doc = Docx.create();
    try {
      // 占位符拆进两个 run——Word 模板的常态
      Paragraph split = doc.addParagraph();
      split.addRun("总额：{{");
      split.addRun("amount}} 元");
      doc.addParagraph("客户：{{client}}");

      TemplateFiller.FillResult result =
          TemplateFiller.fill(doc, Map.of("amount", 1000, "client", "非方向科技"));

      assertThat(result.placeholdersFilled()).isEqualTo(2);
      assertThat(doc.paragraph(0).text()).isEqualTo("总额：1000 元");
      assertThat(doc.paragraph(1).text()).isEqualTo("客户：非方向科技");
      assertThat(split.runs()).extracting(Run::text).containsExactly("总额：", "1000", " 元");
      assertThat(result.warnings()).isEmpty();
      assertThat(result.writeApplied()).isTrue();
    } finally {
      doc.close();
    }
  }

  @Test
  void missingKeyWarnsAndKeepsPlaceholder() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("甲方：{{party_a}}，乙方：{{party_b}}");
      TemplateFiller.FillResult result = TemplateFiller.fill(doc, Map.of("party_a", "甲公司"));

      assertThat(result.placeholdersFilled()).isEqualTo(1);
      assertThat(doc.paragraph(0).text()).isEqualTo("甲方：甲公司，乙方：{{party_b}}");
      assertThat(result.warnings()).anyMatch(w -> w.contains("party_b"));
      assertThat(result.writeApplied()).isTrue();
    } finally {
      doc.close();
    }
  }

  @Test
  void everySplitOfAnAdjacentRepeatedFieldUsesOriginalOffsetsAndLiteralValues() {
    String token = "{{amount}}";
    String value = " $1\\**甲**😀{{zero}} ";
    String expected = "😀" + value + value + "0false元";
    try (Document doc = Docx.create()) {
      for (int i = 1; i < token.length(); i++) {
        Paragraph p = doc.addParagraph();
        p.addRun("😀" + token.substring(0, i)).bold();
        p.addRun(token.substring(i) + token + "{{empty}}{{zero}}{{flag}}元").italic();
      }
      TemplateFiller.FillResult result =
          TemplateFiller.fill(doc, Map.of("amount", value, "empty", "", "zero", 0, "flag", false));

      assertThat(result.placeholdersFilled()).isEqualTo(5 * (token.length() - 1));
      assertThat(result.warnings()).isEmpty();
      assertThat(doc.paragraphs()).allSatisfy(p -> assertThat(p.text()).isEqualTo(expected));
      try (Document copy = reopen(doc)) {
        for (Paragraph p : copy.paragraphs()) {
          assertThat(p.text()).isEqualTo(expected);
          assertThat(p.run(1).text()).isEqualTo(value);
          assertThat(p.run(1).isBold()).isTrue();
          assertThat(p.run(1).raw().getCTR().getTArray(0).getSpace().toString())
              .isEqualTo("preserve");
          assertThat(p.run(2).text()).isEqualTo(value + "0false元");
          assertThat(p.run(2).isItalic()).isTrue();
        }
      }
    }
  }

  @Test
  void emptyReplacementInCommentedCellKeepsAnchorAndUnrelatedRuns() {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addTable().addRow().addCell().addParagraph();
      Run prefix = p.addRun("前").bold();
      p.addRun("{{em");
      p.addRun("pty}}");
      Run suffix = p.addRun("后").italic();
      String id = p.addComment("审", "核对").id();
      String before = prefix.raw().getCTR().xmlText();
      String after = suffix.raw().getCTR().xmlText();

      TemplateFiller.FillResult result = TemplateFiller.fill(doc, Map.of("empty", ""));

      assertThat(result.placeholdersFilled()).isOne();
      assertThat(result.writeApplied()).isTrue();
      assertThat(result.warnings()).isEmpty();
      assertThat(p.text()).isEqualTo("前后");
      assertThat(prefix.raw().getCTR().xmlText()).isEqualTo(before);
      assertThat(suffix.raw().getCTR().xmlText()).isEqualTo(after);
      try (Document copy = reopen(doc)) {
        Paragraph saved = copy.tables().get(0).row(0).cell(0).paragraph(0);
        assertThat(saved.text()).isEqualTo("前后");
        assertThat(saved.comments())
            .singleElement()
            .satisfies(c -> assertThat(c.id()).isEqualTo(id));
        copy.comments().validateReplyTarget(id);
      }
    }
  }

  @Test
  void unsupportedParagraphsRemainIntactWhileAnotherParagraphInSameCellFills() throws IOException {
    try (Document doc = Docx.create()) {
      ByteArrayOutputStream png = new ByteArrayOutputStream();
      ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", png);
      Paragraph image = doc.addParagraph("{{picture}}");
      image.addImage(png.toByteArray(), ImageType.PNG, 1, 1);
      Paragraph insertion = doc.addParagraph("{{revision}}");
      insertion.addInsertion("审", "补");
      Cell cell = doc.addTable().addRow().addCell();
      Paragraph field = cell.addParagraph();
      field.addRun("{{field}}");
      field.addSimpleField("PAGE", "1");
      cell.addParagraph().addRun("{{ok}}");
      String fieldXml = field.raw().getCTP().xmlText();
      String insertionXml = insertion.raw().getCTP().xmlText();
      String imageXml = image.raw().getCTP().xmlText();

      TemplateFiller.FillResult result =
          TemplateFiller.fill(
              doc, Map.of("picture", "图", "revision", "改", "field", "域", "ok", "安全"));

      assertThat(result.placeholdersFilled()).isOne();
      assertThat(result.writeApplied()).isTrue();
      assertThat(result.warnings()).anySatisfy(w -> assertThat(w).contains("picture", "0"));
      assertThat(result.warnings()).anySatisfy(w -> assertThat(w).contains("revision", "1"));
      assertThat(result.warnings()).anySatisfy(w -> assertThat(w).contains("field", "0"));
      assertThat(field.raw().getCTP().xmlText()).isEqualTo(fieldXml);
      assertThat(insertion.raw().getCTP().xmlText()).isEqualTo(insertionXml);
      assertThat(image.raw().getCTP().xmlText()).isEqualTo(imageXml);
      try (Document copy = reopen(doc)) {
        assertThat(copy.raw().getAllPictures())
            .singleElement()
            .satisfies(pic -> assertThat(pic.getData()).isEqualTo(png.toByteArray()));
        assertThat(copy.trackedChanges().list()).hasSize(1);
        Cell saved = copy.tables().get(0).row(0).cell(0);
        // addSimpleField 带缓存的五个 run 位于占位符之后，指令和缓存值均须保留。
        Paragraph savedField = saved.paragraph(0);
        assertThat(savedField.runs()).hasSize(6);
        assertThat(savedField.run(0).text()).isEqualTo("{{field}}");
        assertThat(savedField.run(2).raw().getCTR().getInstrTextArray(0).getStringValue())
            .isEqualTo("PAGE");
        assertThat(savedField.run(4).text()).isEqualTo("1");
        assertThat(saved.paragraph(1).text()).isEqualTo("安全");
      }
    }
  }

  @Test
  void unsupportedMiddleRangePreventsEarlierAndLaterWritesInSameParagraph() {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph("{{first}}");
      Run revised = p.addRun("{{changed}}");
      var oldStyle = revised.style();
      revised.bold().commitStyleAsTracked("审", oldStyle);
      p.addRun("{{last}}");
      String original = p.raw().getCTP().xmlText();

      TemplateFiller.FillResult result =
          TemplateFiller.fill(doc, Map.of("first", "甲", "changed", "乙", "last", ""));

      assertNoWrite(result);
      assertThat(result.warnings()).anySatisfy(w -> assertThat(w).contains("changed", "0"));
      assertThat(p.raw().getCTP().xmlText()).isEqualTo(original);
    }
  }

  // ==================== 条件块 ====================

  @ParameterizedTest
  @CsvSource({"0,false", "0,true", "2,false", "2,true"})
  void conditionMarkersMustOccupyWholeParagraphInBothViews(int marker, boolean accept) {
    try (Document doc = Docx.create()) {
      doc.addParagraph("{{#show}}");
      doc.addParagraph("合同条款");
      doc.addParagraph("{{/show}}");
      doc.paragraph(marker).addInsertion("审", "保留{{name}}");
      if (accept) {
        doc.trackedChanges().acceptAll();
      }
      String before = doc.raw().getDocument().xmlText();
      var result = TemplateFiller.fill(doc, Map.of("show", false, "name", "甲"));
      assertNoWrite(result);
      assertThat(result.retryHint()).contains("show", "正文段落[" + marker + "]");
      assertThat(doc.raw().getDocument().xmlText()).isEqualTo(before);
      try (Document copy = reopen(doc)) {
        assertThat(copy.paragraphs()).hasSize(3);
        assertThat(copy.paragraph(1).text()).isEqualTo("合同条款");
        assertThat(copy.paragraph(marker).text()).endsWith("保留{{name}}");
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void hiddenOpeningMarkerProtectsInnerFields(boolean accept, boolean show) {
    try (Document doc = Docx.create()) {
      doc.addParagraph().addInsertion("审", "{{#show}}");
      doc.addParagraph("{{name}}");
      doc.addParagraph("{{/show}}");
      if (accept) {
        doc.trackedChanges().acceptAll();
      }
      String original = doc.raw().getDocument().xmlText();
      var result = TemplateFiller.fill(doc, Map.of("show", show, "name", "甲"));
      assertNoWrite(result);
      assertThat(result.retryHint()).contains("正文段落[0]", "show", "整块保留");
      assertThat(doc.raw().getDocument().xmlText()).isEqualTo(original);
      try (Document copy = reopen(doc)) {
        assertThat(copy.paragraphs())
            .extracting(Paragraph::text)
            .containsExactly("{{#show}}", "{{name}}", "{{/show}}");
      }
    }
  }

  @Test
  void openingKeyFromXmlProtectsFirstBlockWithoutBlockingAdjacentOne() {
    try (Document doc = Docx.create()) {
      Paragraph marker = doc.addParagraph("{{#s");
      marker.addInsertion("审", "how");
      marker.addRun("}}");
      doc.addParagraph("{{name}}");
      doc.addParagraph("{{/show}}");
      doc.addParagraph("{{#show}}");
      doc.addParagraph("删除");
      doc.addParagraph("{{/show}}");
      var result = TemplateFiller.fill(doc, Map.of("show", false, "name", "甲"));
      assertThat(result.retryHint()).contains("show", "整块保留");
      assertThat(result.placeholdersFilled()).isZero();
      assertThat(result.paragraphsDropped()).isEqualTo(3);
      try (Document copy = reopen(doc)) {
        assertThat(copy.paragraphs())
            .extracting(Paragraph::text)
            .containsExactly("{{#show}}", "{{name}}", "{{/show}}");
      }
    }
  }

  @Test
  void unsafeClosingMarkerDoesNotConsumeFollowingBlockWithSameKey() {
    try (Document doc = Docx.create()) {
      doc.addParagraph("{{#show}}");
      doc.addParagraph("保留");
      doc.addParagraph().addInsertion("审", "{{/show}}");
      doc.addParagraph("{{#show}}");
      doc.addParagraph("删除");
      doc.addParagraph("{{/show}}");
      var result = TemplateFiller.fill(doc, Map.of("show", false));
      assertThat(result.paragraphsDropped()).isEqualTo(3);
      assertThat(result.retryHint()).contains("show", "正文段落[2]");
      try (Document copy = reopen(doc)) {
        assertThat(copy.paragraphs())
            .extracting(Paragraph::text)
            .containsExactly("{{#show}}", "保留", "{{/show}}");
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"comment", "pPr/rPr/del", "pPr/sectPr"})
  void deletingMarkersRequiresMoreThanEditableText(String structure) {
    try (Document doc = Docx.create()) {
      doc.addParagraph("{{#show}}");
      doc.addParagraph("合同条款");
      Paragraph end = doc.addParagraph("{{/show}}");
      if ("comment".equals(structure)) {
        end.addComment("审", "保留");
      } else {
        try (var cursor = end.raw().getCTP().newCursor()) {
          cursor.toFirstChild();
          for (String name : structure.split("/")) {
            cursor.beginElement(
                new javax.xml.namespace.QName(
                    "http://schemas.openxmlformats.org/wordprocessingml/2006/main", name));
          }
        }
      }
      end.validateTextRange(0, end.text().length());
      String original = doc.raw().getDocument().xmlText();

      var result = TemplateFiller.fill(doc, Map.of("show", false));

      assertNoWrite(result);
      assertThat(result.retryHint()).contains("正文段落[2]", "show", "结构");
      assertThat(doc.raw().getDocument().xmlText()).isEqualTo(original);
      try (Document copy = reopen(doc)) {
        assertThat(copy.paragraphs()).hasSize(3);
        if ("comment".equals(structure)) {
          assertThat(copy.paragraph(2).comments()).hasSize(1);
        } else {
          assertThat(copy.paragraph(2).raw().getCTP().xmlText())
              .contains(structure.substring(structure.lastIndexOf('/') + 1));
        }
      }
    }
  }

  @Test
  void linkedStandaloneMarkerIsNotDeleted() {
    try (Document doc = Docx.create()) {
      doc.addParagraph().addHyperlink("{{#show}}", "https://example.com");
      doc.addParagraph("保留");
      doc.addParagraph("{{/show}}");
      var result = TemplateFiller.fill(doc, Map.of("show", false));
      assertNoWrite(result);
      assertThat(result.retryHint()).contains("show", "结构");
      assertThat(doc.paragraphs()).hasSize(3);
    }
  }

  @Test
  void conditionalBlockKeptWhenTruthyDroppedWhenFalsy() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("常规段 {{title}}");
      doc.addParagraph("{{#urgent}}");
      doc.addParagraph("加急处理：{{deadline}}");
      doc.addParagraph("{{/urgent}}");
      doc.addParagraph("{{#draft}}");
      doc.addParagraph("草稿段落不应出现");
      doc.addParagraph("{{/draft}}");

      TemplateFiller.FillResult result =
          TemplateFiller.fill(doc, Map.of("title", "项目周报", "urgent", true, "deadline", "本周五"));

      assertThat(doc.paragraph(0).text()).isEqualTo("常规段 项目周报");
      // truthy 块：内容保留并填充，标记行删除
      assertThat(doc.paragraph(1).text()).isEqualTo("加急处理：本周五");
      // falsy 块（draft 缺失）：整块删除
      assertThat(doc.paragraphs()).hasSize(2);
      assertThat(result.paragraphsDropped()).isEqualTo(5); // urgent 2 标记行 + draft 标记/内容/标记 3 段
      assertThat(result.writeApplied()).isTrue();
    } finally {
      doc.close();
    }
  }

  @Test
  void emptyListAndBlankStringAreFalsy() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("{{#items}}");
      doc.addParagraph("不应出现（空列表）");
      doc.addParagraph("{{/items}}");
      doc.addParagraph("{{#note}}");
      doc.addParagraph("不应出现（空白串）");
      doc.addParagraph("{{/note}}");

      TemplateFiller.fill(doc, Map.of("items", List.of(), "note", "  "));

      assertThat(doc.paragraphs()).isEmpty();
    } finally {
      doc.close();
    }
  }

  @Test
  void unterminatedBlockWarnsAndKeepsMarkerAsText() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("{{#lost}}");
      doc.addParagraph("内容 {{x}}");
      TemplateFiller.FillResult result = TemplateFiller.fill(doc, Map.of("x", 1));

      // 无结束标记：标记行保留，内容按普通段落填充
      assertThat(doc.paragraphs()).hasSize(2);
      assertThat(doc.paragraph(1).text()).isEqualTo("内容 1");
      assertThat(result.warnings()).anyMatch(w -> w.contains("lost"));
    } finally {
      doc.close();
    }
  }

  // ==================== 表格模板行 ====================

  @Test
  void removesStandaloneSectionMarkersWithoutRemovingCellsOrParagraphs() {
    try (Document doc = Docx.create()) {
      Table table = doc.addTable();
      table.row(r -> r.cell("{{#items}}").cell("{{name}}").cell("{{/items}}"));
      TemplateFiller.FillResult result =
          TemplateFiller.fill(
              doc, Map.of("items", List.of(Map.of("name", "甲"), Map.of("name", "乙"))));

      assertThat(result.rowsExpanded()).isEqualTo(2);
      assertThat(result.placeholdersFilled()).isEqualTo(2);
      assertThat(result.warnings()).isEmpty();
      assertMarkerCellsCleared(table);
      try (Document copy = reopen(doc)) {
        assertMarkerCellsCleared(copy.tables().get(0));
      }
    }
  }

  private static void assertMarkerCellsCleared(Table table) {
    assertThat(table.rows()).hasSize(2);
    assertThat(table.row(0).cells()).extracting(Cell::text).containsExactly("", "甲", "");
    assertThat(table.row(1).cells()).extracting(Cell::text).containsExactly("", "乙", "");
    for (Row row : table.rows()) {
      assertThat(row.cell(0).paragraphs()).hasSize(1);
      assertThat(row.cell(2).paragraphs()).hasSize(1);
    }
  }

  @Test
  void nonListCannotConsumeTemplateFieldsFromOuterScopeBeforeRetry() {
    assertRetryable(Map.of("items", "非列表", "name", "外层", "qty", 9), "items");
  }

  @Test
  void missingOrNullListPreservesTemplateForRetry() {
    Map<String, Object> data = new HashMap<>(Map.of("name", "外层", "qty", 9));
    assertRetryable(data, "items");
    data.put("items", null);
    assertRetryable(data, "items");
  }

  @Test
  void missingQuantityInSecondItemDefersEntireRowUntilRetry() {
    assertRetryable(
        Map.of("items", List.of(Map.of("name", "甲", "qty", 1), Map.of("name", "乙"))), "qty", "1");
  }

  @Test
  void explicitNullInItemShadowsOuterQuantity() {
    Map<String, Object> item = new HashMap<>();
    item.put("name", "甲");
    item.put("qty", null);
    assertRetryable(Map.of("items", List.of(item), "qty", 9), "qty");
  }

  private static void assertRetryable(Map<String, Object> incomplete, String... warningParts) {
    try (Document doc = Docx.create()) {
      Table table = doc.addTable();
      table.row(r -> r.cell("{{#items}}{{name}}").cell("{{qty}}"));
      String original = table.row(0).raw().getCtRow().xmlText();

      TemplateFiller.FillResult result = TemplateFiller.fill(doc, incomplete);

      assertNoWrite(result);
      assertThat(result.warnings())
          .anySatisfy(w -> assertThat(w).contains("0").contains(warningParts));
      assertThat(table.rows()).hasSize(1);
      assertThat(table.row(0).raw().getCtRow().xmlText()).isEqualTo(original);
      try (Document retry = reopen(doc)) {
        Map<String, Object> complete =
            Map.of("items", List.of(Map.of("name", "甲", "qty", 1), Map.of("name", "乙", "qty", 2)));
        TemplateFiller.FillResult filled = TemplateFiller.fill(retry, complete);
        assertThat(filled.rowsExpanded()).isEqualTo(2);
        assertThat(filled.placeholdersFilled()).isEqualTo(4);
        assertThat(filled.writeApplied()).isTrue();
        assertThat(filled.warnings()).isEmpty();
        assertNoWrite(TemplateFiller.fill(retry, complete));
        try (Document copy = reopen(retry)) {
          Table expanded = copy.tables().get(0);
          assertThat(expanded.rows()).hasSize(2);
          assertThat(expanded.row(0).cells()).extracting(Cell::text).containsExactly("甲", "1");
          assertThat(expanded.row(1).cells()).extracting(Cell::text).containsExactly("乙", "2");
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{{#items}}{{#items}}{{name}}",
        "{{#items}}{{name}}{{#other}}",
        "{{name}}{{/items}}",
        "{{/items}}{{name}}{{#items}}",
        "{{#items}}{{name}}{{/other}}",
        "{{#items}}{{name}}{{/items}}{{/items}}"
      })
  void ambiguousMarkersPreserveEntireRowWhileOtherTargetsFill(String template) {
    try (Document doc = Docx.create()) {
      doc.addParagraph("{{name}}");
      Table table = doc.addTable();
      table.row(r -> r.cell("固定"));
      table.row(r -> r.cell(template).cell("{{name}}"));
      table.row(r -> r.cell("{{#other}}{{.}}"));
      String original = table.row(1).raw().getCtRow().xmlText();

      TemplateFiller.FillResult result =
          TemplateFiller.fill(
              doc, Map.of("items", List.of("甲"), "other", List.of("乙"), "name", "外层"));

      assertThat(result.rowsExpanded()).isOne();
      assertThat(result.placeholdersFilled()).isEqualTo(2);
      assertThat(result.warnings())
          .anySatisfy(w -> assertThat(w).contains("0", "1").containsAnyOf("items", "other"));
      assertThat(table.row(1).raw().getCtRow().xmlText()).isEqualTo(original);
      try (Document copy = reopen(doc)) {
        assertThat(copy.paragraph(0).text()).isEqualTo("外层");
        Table saved = copy.tables().get(0);
        assertThat(saved.rows()).hasSize(3);
        assertThat(saved.row(1).cells())
            .extracting(Cell::text)
            .containsExactly(template, "{{name}}");
        assertThat(saved.row(2).cell(0).text()).isEqualTo("乙");
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
    "'', '{{#items}}', '', ''",
    "'', '{{#it', 'ems}}', ''",
    "'{{#it', 'ems}}', '', ''",
    "'{{#', 'it', 'em', 's}}'"
  })
  void newlyInsertedSectionMarkerProtectsWholeRowBeforeReopen(
      String prefix, String inserted, String continuation, String suffix) {
    try (Document doc = Docx.create()) {
      Row row = doc.addTable().addRow().cell(prefix).cell("{{name}}");
      Paragraph marker = row.cell(0).paragraph(0);
      if (continuation.isEmpty()) {
        marker.addInsertion("审", inserted);
      } else {
        marker.addInsertion("审", List.of(inserted, continuation));
      }
      if (!suffix.isEmpty()) {
        marker.addRun(suffix);
      }
      String original = row.raw().getCtRow().xmlText();

      // 新增修订尚未进入 POI 的段落文本缓存，不能在首次填充前保存重开。
      TemplateFiller.FillResult result = TemplateFiller.fill(doc, Map.of("name", "外层"));

      assertNoWrite(result);
      assertThat(result.warnings())
          .anySatisfy(w -> assertThat(w).contains("items", "0", "结构").doesNotContain("补齐"));
      assertThat(result.retryHint()).contains("items", "结构").doesNotContain("补齐");
      assertThat(row.raw().getCtRow().xmlText()).isEqualTo(original);
      try (Document copy = reopen(doc)) {
        Row saved = copy.tables().get(0).row(0);
        assertThat(saved.cells()).extracting(Cell::text).containsExactly("{{#items}}", "{{name}}");
        var revisions = saved.cell(0).paragraph(0).raw().getCTP().getInsList();
        assertThat(revisions)
            .singleElement()
            .satisfies(
                ins -> {
                  assertThat(ins.getAuthor()).isEqualTo("审");
                  assertThat(ins.sizeOfRArray()).isEqualTo(continuation.isEmpty() ? 1 : 2);
                });
      }
    }
  }

  @Test
  void newlyInsertedFieldsWarnBeforeReopenInBodyAndOrdinaryCell() {
    try (Document doc = Docx.create()) {
      Paragraph body = doc.addParagraph();
      body.addInsertion("审", "{{name}}");
      Row row = doc.addTable().addRow().cell("");
      Paragraph cell = row.cell(0).paragraph(0);
      cell.addInsertion("审", List.of("{{q", "ty}}"));
      String before = doc.raw().getDocument().xmlText();
      Map<String, Object> data = Map.of("name", "甲", "qty", 2, "safe", "可填");

      TemplateFiller.FillResult result = TemplateFiller.fill(doc, data);

      assertNoWrite(result);
      assertThat(result.retryHint()).contains("正文段落[0]", "name", "结构");
      assertThat(result.warnings())
          .anySatisfy(w -> assertThat(w).contains("表格[0]行[0]", "qty", "结构"));
      assertThat(doc.raw().getDocument().xmlText()).isEqualTo(before);

      row.cell("{{safe}}");
      assertThat(TemplateFiller.fill(doc, data).placeholdersFilled()).isOne();
      try (Document copy = reopen(doc)) {
        assertThat(copy.paragraphs().get(0).text()).isEqualTo("{{name}}");
        assertThat(copy.tables().get(0).row(0).cells())
            .extracting(Cell::text)
            .containsExactly("{{qty}}", "可填");
        assertThat(copy.trackedChanges().list()).hasSize(2);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void acceptedInsertionMissingFromLiveViewCannotConsumeTemplateRow(boolean delete) {
    try (Document doc = Docx.create()) {
      Row row = doc.addTable().addRow().cell("{{#items}}{{name}}").cell("");
      row.cell(1).paragraph(0).addInsertion("审", "{{qty}}");
      doc.trackedChanges().acceptAll();
      assertThat(row.cell(1).paragraph(0).text()).isEmpty();
      String original = row.raw().getCtRow().xmlText();

      var result =
          TemplateFiller.fill(
              doc, Map.of("items", delete ? List.of() : List.of(Map.of("name", "甲"))));

      assertNoWrite(result);
      assertThat(result.retryHint()).contains("表格[0]行[0]", "items", "重开");
      assertThat(doc.tables().get(0).rows()).hasSize(1);
      assertThat(row.raw().getCtRow().xmlText()).isEqualTo(original);
      try (Document retry = reopen(doc)) {
        Table table = retry.tables().get(0);
        assertThat(table.row(0).cells())
            .extracting(Cell::text)
            .containsExactly("{{#items}}{{name}}", "{{qty}}");
        var complete = Map.of("name", "甲", "qty", 1);
        var filled = TemplateFiller.fill(retry, Map.of("items", List.of(complete)));
        assertThat(filled.rowsExpanded()).isOne();
        assertThat(filled.placeholdersFilled()).isEqualTo(2);
        assertThat(table.row(0).cells()).extracting(Cell::text).containsExactly("甲", "1");
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"cellDel", "cellIns", "rowDel", "rowIns", "paragraphDel"})
  void ordinaryFieldsRespectStructuralRevisions(String change) {
    try (Document doc = Docx.create()) {
      Row row = doc.addTable().addRow().cell("{{name}}");
      Cell cell = row.cell(0);
      if ("cellDel".equals(change)) {
        cell.markDeleted("审");
      } else if ("cellIns".equals(change)) {
        cell.markInserted("审");
      } else if ("paragraphDel".equals(change)) {
        cell.paragraph(0).raw().getCTP().addNewPPr().addNewRPr().addNewDel();
      } else if ("rowDel".equals(change)) {
        row.raw().getCtRow().addNewTrPr().addNewDel();
      } else {
        row.raw().getCtRow().addNewTrPr().addNewIns();
      }
      String original = row.raw().getCtRow().xmlText();
      var result = TemplateFiller.fill(doc, Map.of("name", "甲"));
      assertNoWrite(result);
      assertThat(result.retryHint()).contains("name", "表格[0]行[0]", "修订");
      assertThat(row.raw().getCtRow().xmlText()).isEqualTo(original);
      try (Document saved = reopen(doc)) {
        assertThat(saved.tables().get(0).row(0).cell(0).text()).isEqualTo("{{name}}");
      }
    }
  }

  @Test
  void pendingCellDeletionCannotHideAnAcceptedRowMarker() {
    try (Document doc = Docx.create()) {
      Row row = doc.addTable().addRow().cell("").cell("{{name}}");
      row.cell(0).paragraph(0).addInsertion("审", "{{#items}}");
      doc.trackedChanges().acceptAll();
      row.cell(0).markDeleted("审");
      String original = row.raw().getCtRow().xmlText();

      var result = TemplateFiller.fill(doc, Map.of("name", "外层"));

      assertNoWrite(result);
      assertThat(result.retryHint()).contains("items", "整行保留");
      assertThat(row.raw().getCtRow().xmlText()).isEqualTo(original);
      doc.trackedChanges().rejectCell(doc.trackedChanges().list().get(0).id());
      assertThat(doc.trackedChanges().list()).isEmpty();
      try (Document saved = reopen(doc)) {
        assertThat(saved.trackedChanges().list()).isEmpty();
        Row source = saved.tables().get(0).row(0);
        assertThat(source.cells()).extracting(Cell::text).containsExactly("{{#items}}", "{{name}}");
        var retry = TemplateFiller.fill(saved, Map.of("items", List.of(Map.of("name", "甲"))));
        assertThat(retry.rowsExpanded()).isOne();
        assertThat(saved.tables().get(0).row(0).cell(1).text()).isEqualTo("甲");
      }
    }
  }

  @Test
  void rejectedCellDeletionRestoresUnfilledFieldAndKeepsNeighbourFilled() {
    try (Document doc = Docx.create()) {
      Row row = doc.addTable().addRow().cell("{{name}}").cell("{{qty}}");
      row.cell(0).markDeleted("审");
      var result = TemplateFiller.fill(doc, Map.of("name", "甲", "qty", 2));
      assertThat(result.placeholdersFilled()).isOne();
      assertThat(result.retryHint()).contains("name", "修订");
      doc.trackedChanges().rejectCell(doc.trackedChanges().list().get(0).id());
      assertThat(doc.trackedChanges().list()).isEmpty();
      try (Document saved = reopen(doc)) {
        assertThat(saved.trackedChanges().list()).isEmpty();
        assertThat(saved.tables().get(0).row(0).cells())
            .extracting(Cell::text)
            .containsExactly("{{name}}", "2");
      }
    }
  }

  @Test
  void ordinaryInsertionDoesNotBlockAnIndependentCell() {
    try (Document doc = Docx.create()) {
      Row row = doc.addTable().addRow().cell("").cell("{{name}}");
      row.cell(0).paragraph(0).addInsertion("审", "修订内容");

      TemplateFiller.FillResult result = TemplateFiller.fill(doc, Map.of("name", "外层"));

      assertThat(result.placeholdersFilled()).isOne();
      assertThat(result.writeApplied()).isTrue();
      assertThat(result.warnings()).isEmpty();
      try (Document copy = reopen(doc)) {
        Row saved = copy.tables().get(0).row(0);
        assertThat(saved.cells()).extracting(Cell::text).containsExactly("修订内容", "外层");
        assertThat(saved.cell(0).paragraph(0).raw().getCTP().getInsList()).hasSize(1);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void untargetedCommentInLaterCellPreventsBothCopyAndRemoval(boolean empty) {
    try (Document doc = Docx.create()) {
      Table table = doc.addTable();
      Row source = table.addRow().cell("{{#items}}{{name}}").cell("固定");
      String id = source.cell(1).paragraph(0).addComment("审", "保留").id();
      String original = table.raw().getCTTbl().xmlText();

      TemplateFiller.FillResult result =
          TemplateFiller.fill(
              doc, Map.of("items", empty ? List.of() : List.of(Map.of("name", "甲"))));

      assertNoWrite(result);
      assertThat(result.warnings()).anySatisfy(w -> assertThat(w).contains("items", "0"));
      assertThat(table.raw().getCTTbl().xmlText()).isEqualTo(original);
      try (Document copy = reopen(doc)) {
        Table saved = copy.tables().get(0);
        assertThat(saved.rows()).hasSize(1);
        assertThat(saved.row(0).cell(0).text()).isEqualTo("{{#items}}{{name}}");
        copy.comments().validateReplyTarget(id);
      }
    }
  }

  @Test
  void markersAndFieldsNeverSpanCellParagraphs() {
    try (Document doc = Docx.create()) {
      Cell cell = doc.addTable().addRow().addCell();
      cell.addParagraph().addRun("{{#it");
      cell.addParagraph().addRun("ems}}{{na");
      cell.addParagraph().addRun("me}}{{name}}");

      TemplateFiller.FillResult result =
          TemplateFiller.fill(doc, Map.of("items", List.of("甲", "乙"), "name", "外层"));

      assertThat(result.placeholdersFilled()).isOne();
      assertThat(result.rowsExpanded()).isZero();
      assertThat(result.warnings()).isEmpty();
      assertThat(cell.paragraphs())
          .extracting(Paragraph::text)
          .containsExactly("{{#it", "ems}}{{na", "me}}外层");
    }
  }

  @Test
  void adjacentTemplateRowsAdvanceAfterDeletionAndSkipAlreadyFilledCopies() {
    try (Document doc = Docx.create()) {
      Table table = doc.addTable();
      table.row(r -> r.cell("{{#empty}}{{.}}"));
      table.row(r -> r.cell("{{#tags}}{{.}}"));
      table.row(r -> r.cell("{{#items}}{{name}}/{{qty}}{{/items}}"));
      table.row(r -> r.cell("{{name}}"));

      TemplateFiller.FillResult result =
          TemplateFiller.fill(
              doc,
              Map.of(
                  "empty",
                  List.of(),
                  "tags",
                  List.of("{{name}}", "乙"),
                  "items",
                  List.of(Map.of("name", "甲"), Map.of("name", "乙", "qty", 0)),
                  "name",
                  "外层",
                  "qty",
                  9));

      assertThat(result.rowsExpanded()).isEqualTo(4);
      assertThat(result.placeholdersFilled()).isEqualTo(7);
      try (Document copy = reopen(doc)) {
        assertThat(copy.tables().get(0).rows())
            .extracting(r -> r.cell(0).text())
            .containsExactly("{{name}}", "乙", "甲/9", "乙/0", "外层");
      }
    }
  }

  @Test
  void valueEvaluationFailurePropagatesBeforeAnyRowIsCopied() {
    try (Document doc = Docx.create()) {
      Table table = doc.addTable();
      table.row(r -> r.cell("{{#items}}{{.}}"));
      String original = table.raw().getCTTbl().xmlText();
      // 故意与结构检查抛出同类异常，区分只读校验失败与数据求值失败。
      UnsupportedFeatureException failure = new UnsupportedFeatureException("求值失败");
      Object broken =
          new Object() {
            @Override
            public String toString() {
              throw failure;
            }
          };
      assertThatThrownBy(() -> TemplateFiller.fill(doc, Map.of("items", List.of("甲", broken))))
          .isSameAs(failure);
      assertThat(table.raw().getCTTbl().xmlText()).isEqualTo(original);
    }
  }

  @Test
  void tableTemplateRowExpandsPerElementAndStripsMarkers(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("expanded.docx");
    Document doc = Docx.create();
    try {
      Table table = doc.addTable();
      table.row(r -> r.cell("模块").cell("数量"));
      // 模板行：区段标记嵌在单元格文本里
      table.row(r -> r.cell("{{#items}}{{name}}").cell("{{qty}}"));
      table.row(r -> r.cell("合计").cell("{{total}}"));

      TemplateFiller.FillResult result =
          TemplateFiller.fill(
              doc,
              Map.of(
                  "items",
                  List.of(Map.of("name", "解析器", "qty", 2), Map.of("name", "编译器", "qty", 3)),
                  "total",
                  5));

      // 表头 + 2 条复制行 + 合计行
      assertThat(table.rows()).hasSize(4);
      assertThat(result.rowsExpanded()).isEqualTo(2);
      assertThat(result.placeholdersFilled()).isEqualTo(5); // 2×(name+qty) + total
      assertThat(result.writeApplied()).isTrue();
      doc.save(file);
    } finally {
      doc.close();
    }
    // 落盘断言（防 POI 行缓存/脱链 wrapper 一族陷阱：内存对、XML 错）
    try (Document reopened = Docx.open(file)) {
      Table table = reopened.tables().get(0);
      assertThat(table.rows()).hasSize(4);
      assertThat(table.row(0).cell(0).text()).isEqualTo("模块");
      assertThat(table.row(1).cell(0).text()).isEqualTo("解析器");
      assertThat(table.row(1).cell(1).text()).isEqualTo("2");
      assertThat(table.row(2).cell(0).text()).isEqualTo("编译器");
      assertThat(table.row(2).cell(1).text()).isEqualTo("3");
      // 复制行插在模板行位置（表头后、合计前）
      assertThat(table.row(3).cell(0).text()).isEqualTo("合计");
      assertThat(table.row(3).cell(1).text()).isEqualTo("5");
    }
  }

  @Test
  void splitMarkersAndMixedFormattingSurviveRowExpansionAndReopen() {
    try (Document doc = Docx.create()) {
      Table table = doc.addTable();
      table.row(r -> r.cell("名称"));
      Cell cell = table.addRow().cantSplit(true).addCell().shading("F2F2F2");
      cell.raw().getCTTc().getTcPr().addNewTcBorders().addNewBottom().setVal(STBorder.DOUBLE);
      Paragraph p = cell.addParagraph();
      p.addRun("名称{{#it").bold();
      p.addRun("ems}}{{na").color("123456");
      p.addRun("me}}{{/it");
      p.addRun("ems}}。").italic();
      table.row(r -> r.cell("尾行"));
      try (Document template = reopen(doc)) {
        TemplateFiller.FillResult result =
            TemplateFiller.fill(
                template, Map.of("items", List.of(Map.of("name", "甲"), Map.of("name", "乙"))));
        assertThat(result.warnings()).isEmpty();
        assertThat(result.rowsExpanded()).isEqualTo(2);
        assertThat(result.placeholdersFilled()).isEqualTo(2);
        assertFormattedCopies(template.tables().get(0));
        try (Document copy = reopen(template)) {
          assertFormattedCopies(copy.tables().get(0));
        }
      }
    }
  }

  private static void assertFormattedCopies(Table table) {
    assertThat(table.rows())
        .extracting(r -> r.cell(0).text())
        .containsExactly("名称", "名称甲。", "名称乙。", "尾行");
    for (int i = 1; i <= 2; i++) {
      assertThat(table.row(i).cantSplit()).isTrue();
      Cell cell = table.row(i).cell(0);
      assertThat(cell.shading().fill()).isEqualTo("F2F2F2");
      assertThat(cell.raw().getCTTc().getTcPr().getTcBorders().getBottom().getVal())
          .isEqualTo(STBorder.DOUBLE);
      Paragraph p = cell.paragraph(0);
      assertThat(p.run(0).isBold()).isTrue();
      assertThat(p.run(1).color()).isEqualTo("123456");
      assertThat(p.run(2).isItalic()).isTrue();
    }
  }

  @Test
  void emptyListDropsTemplateRowAndNonListKeepsItWithWarning() {
    Document doc = Docx.create();
    try {
      Table t1 = doc.addTable();
      t1.row(r -> r.cell("{{#empty}}{{name}}"));
      Table t2 = doc.addTable();
      t2.row(r -> r.cell("{{#broken}}{{name}}"));

      TemplateFiller.FillResult result =
          TemplateFiller.fill(doc, Map.of("empty", List.of(), "broken", "不是列表"));

      assertThat(t1.rows()).isEmpty();
      assertThat(t2.rows()).hasSize(1);
      assertThat(t2.row(0).cell(0).text()).contains("{{#broken}}");
      assertThat(result.warnings()).anyMatch(w -> w.contains("broken"));
      assertThat(result.writeApplied()).isTrue();
    } finally {
      doc.close();
    }
  }

  @Test
  void emptyListRowRemovalSetsWriteAppliedWithZeroBusinessCountsAndSurvivesReopen(@TempDir Path tmp)
      throws Exception {
    Path file = tmp.resolve("empty-row.docx");
    Document doc = Docx.create();
    try {
      Table table = doc.addTable();
      table.row(r -> r.cell("表头"));
      table.row(r -> r.cell("{{#items}}{{name}}"));

      TemplateFiller.FillResult result = TemplateFiller.fill(doc, Map.of("items", List.of()));

      // 空列表删行不增加 rows/filled/dropped 三项业务计数，但确实删除了 XML 行
      assertThat(result.placeholdersFilled()).isZero();
      assertThat(result.rowsExpanded()).isZero();
      assertThat(result.paragraphsDropped()).isZero();
      assertThat(result.writeApplied()).isTrue();
      assertThat(table.rows()).hasSize(1);
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document reopened = Docx.open(file)) {
      assertThat(reopened.tables().get(0).rows()).hasSize(1);
      assertThat(reopened.tables().get(0).row(0).cell(0).text()).isEqualTo("表头");
    }
  }

  @Test
  void pureMissingKeyAndKeptNonListRowDoNotReportWriteApplied() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("甲方：{{name}}");
      Table table = doc.addTable();
      table.row(r -> r.cell("{{#broken}}{{missingField}}"));

      TemplateFiller.FillResult result =
          TemplateFiller.fill(doc, Map.of("broken", "不是列表", "other", 1));

      assertThat(result.placeholdersFilled()).isZero();
      assertThat(result.rowsExpanded()).isZero();
      assertThat(result.paragraphsDropped()).isZero();
      assertThat(result.writeApplied()).isFalse();
      assertThat(result.warnings()).isNotEmpty();
      assertThat(doc.paragraph(0).text()).isEqualTo("甲方：{{name}}");
      assertThat(table.row(0).cell(0).text()).contains("{{#broken}}").contains("{{missingField}}");
    } finally {
      doc.close();
    }
  }

  @Test
  void missingSectionKeyStillDropsParagraphsAndReportsWriteApplied() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("{{#missingSection}}");
      doc.addParagraph("块内容");
      doc.addParagraph("{{/missingSection}}");

      TemplateFiller.FillResult result = TemplateFiller.fill(doc, Map.of("other", 1));

      assertThat(result.paragraphsDropped()).isEqualTo(3);
      assertThat(result.writeApplied()).isTrue();
      assertThat(doc.paragraphs()).isEmpty();
    } finally {
      doc.close();
    }
  }

  @Test
  void emptyStringRemovesPlaceholderAndKeepsParagraph() {
    try (Document doc = Docx.create()) {
      doc.addParagraph("{{k}}");
      TemplateFiller.FillResult result = TemplateFiller.fill(doc, Map.of("k", ""));
      assertThat(result.placeholdersFilled()).isEqualTo(1);
      assertThat(result.writeApplied()).isTrue();
      assertThat(doc.paragraph(0).text()).isEmpty();
      try (Document copy = reopen(doc)) {
        assertThat(copy.paragraphs()).extracting(Paragraph::text).containsExactly("");
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"新值", ""})
  void hyperlinkPlaceholderKeepsTextAndRelationshipWithoutAppendingARun(String value) {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      Hyperlink link = p.addHyperlink("{{link}}", "https://example.com");
      String id = link.raw().getHyperlinkId();

      TemplateFiller.FillResult result = TemplateFiller.fill(doc, Map.of("link", value));

      assertThat(p.text()).isEqualTo("{{link}}");
      assertNoWrite(result);
      assertThat(result.warnings()).anySatisfy(w -> assertThat(w).contains("link", "0"));
      try (Document copy = reopen(doc)) {
        Paragraph saved = copy.paragraph(0);
        assertThat(saved.text()).isEqualTo("{{link}}");
        assertThat(saved.inlineElements()).hasSize(1);
        Hyperlink savedLink = (Hyperlink) saved.inlineElements().get(0);
        assertThat(savedLink.raw().getHyperlinkId()).isEqualTo(id);
        assertThat(savedLink.url()).isEqualTo("https://example.com");
      }
    }
  }

  @Test
  void documentWithoutPlaceholdersDoesNotReportWriteApplied() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("纯文本段落");
      doc.addTable().row(r -> r.cell("普通单元格"));

      TemplateFiller.FillResult result = TemplateFiller.fill(doc, Map.of("name", "甲"));

      assertThat(result.placeholdersFilled()).isZero();
      assertThat(result.rowsExpanded()).isZero();
      assertThat(result.paragraphsDropped()).isZero();
      assertThat(result.warnings()).isEmpty();
      assertThat(result.writeApplied()).isFalse();
    } finally {
      doc.close();
    }
  }

  @Test
  void scalarElementBindsToDotPlaceholder() {
    Document doc = Docx.create();
    try {
      Table table = doc.addTable();
      table.row(r -> r.cell("{{#tags}}{{.}}"));
      TemplateFiller.fill(doc, Map.of("tags", List.of("alpha", "beta")));

      assertThat(table.rows()).hasSize(2);
      assertThat(table.row(0).cell(0).text()).isEqualTo("alpha");
      assertThat(table.row(1).cell(0).text()).isEqualTo("beta");
    } finally {
      doc.close();
    }
  }
}
