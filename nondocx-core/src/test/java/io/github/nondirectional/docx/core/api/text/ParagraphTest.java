package io.github.nondirectional.docx.core.api.text;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.exception.DocxOperationException;
import io.github.nondirectional.docx.core.api.exception.UnsupportedFeatureException;
import io.github.nondirectional.docx.core.api.style.Alignment;
import io.github.nondirectional.docx.core.api.style.HeadingLevel;
import io.github.nondirectional.docx.core.api.style.RunStyle;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 验证 {@link Paragraph} 的 run 添加/移除、对齐方式往返、标题级别（H1–H6）往返、 run 排序以及段落内容相等性。 */
class ParagraphTest {

  @Test
  void addRunAppendsAndRunsIsOrdered() {
    Paragraph p = Docx.create().addParagraph();

    p.addRun("first");
    p.addRun("second");
    p.addRun("third");

    assertThat(p.runs()).hasSize(3);
    assertThat(p.run(0).text()).isEqualTo("first");
    assertThat(p.run(1).text()).isEqualTo("second");
    assertThat(p.run(2).text()).isEqualTo("third");
  }

  @Test
  void addRunTextConvenienceSetsText() {
    Run run = Docx.create().addParagraph().addRun("hello");
    assertThat(run.text()).isEqualTo("hello");
  }

  @Test
  void removeInlineElementDropsTheRunAtGivenIndex() {
    Paragraph p = Docx.create().addParagraph();
    p.addRun("a");
    p.addRun("b");
    p.addRun("c");

    p.removeInlineElement(1); // drop "b"

    assertThat(p.runs()).hasSize(2);
    assertThat(p.run(0).text()).isEqualTo("a");
    assertThat(p.run(1).text()).isEqualTo("c");
  }

  @Test
  void removeInlineElementOutOfBoundsThrows() {
    Paragraph p = Docx.create().addParagraph();
    p.addRun("only");

    assertThatThrownBy(() -> p.removeInlineElement(5))
        .isInstanceOf(IndexOutOfBoundsException.class)
        .hasMessageContaining("inline element index 5");
    assertThatThrownBy(() -> p.removeInlineElement(-1))
        .isInstanceOf(IndexOutOfBoundsException.class);
  }

  @Test
  void alignmentRoundTripsForAllValues(@TempDir Path tmp) throws Exception {
    for (Alignment alignment : Alignment.values()) {
      Path file = tmp.resolve("align-" + alignment + ".docx");

      Document original = Docx.create();
      Paragraph para = original.addParagraph();
      para.alignment(alignment);
      para.addRun("x");
      original.save(file);

      try (Document opened = Docx.open(file)) {
        assertThat(opened.paragraph(0).alignment())
            .as("alignment %s round-trips", alignment)
            .isEqualTo(alignment);
      }
    }
  }

  @Test
  void alignmentDefaultsToLeftWhenUnset() {
    Paragraph p = Docx.create().addParagraph();
    assertThat(p.alignment()).isEqualTo(Alignment.LEFT);
  }

  @Test
  void headingRoundTripsForAllLevels(@TempDir Path tmp) throws Exception {
    for (HeadingLevel level : HeadingLevel.values()) {
      Path file = tmp.resolve("heading-" + level + ".docx");

      Document original = Docx.create();
      Paragraph heading = original.addParagraph().heading(level);
      heading.addRun("Title " + level);
      original.save(file);

      try (Document opened = Docx.open(file)) {
        Paragraph back = opened.paragraph(0);
        assertThat(back.heading()).as("heading %s round-trips", level).isEqualTo(level);
        assertThat(back.text()).isEqualTo("Title " + level);
      }
    }
  }

  @Test
  void clearHeadingRestoresNonHeading() {
    Paragraph p = Docx.create().addParagraph();
    p.addRun("t");
    p.heading(HeadingLevel.H2);
    assertThat(p.heading()).isEqualTo(HeadingLevel.H2);

    p.clearHeading();
    assertThat(p.heading()).isNull();
  }

  @Test
  void nonHeadingStyleReadsBackAsNull() {
    Paragraph p = Docx.create().addParagraph();
    p.addRun("body");
    assertThat(p.heading()).isNull();
  }

  @Test
  void indentRoundTrips(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("indent.docx");

    Document original = Docx.create();
    Paragraph para = original.addParagraph();
    para.indent(720, 360);
    para.addRun("indented");
    original.save(file);

    try (Document opened = Docx.open(file)) {
      Paragraph back = opened.paragraph(0);
      assertThat(back.indentationLeft()).isEqualTo(720);
      assertThat(back.indentationFirstLine()).isEqualTo(360);
    }
  }

  @Test
  void paragraphsEqualByInlineContentAndStyle() {
    Document a = Docx.create();
    Document b = Docx.create();

    Paragraph p1 = a.addParagraph().alignment(Alignment.CENTER);
    p1.addRun("hi").bold();
    Paragraph p2 = b.addParagraph().alignment(Alignment.CENTER);
    p2.addRun("hi").bold();

    assertThat(p1).isEqualTo(p2);
    assertThat(p1.hashCode()).isEqualTo(p2.hashCode());
  }

  @Test
  void paragraphsNotEqualWhenStyleOrContentDiffers() {
    Document a = Docx.create();
    Document b = Docx.create();

    Paragraph base = a.addParagraph();
    base.addRun("hi");
    Paragraph same = b.addParagraph();
    same.addRun("hi");

    Paragraph diffText = b.addParagraph();
    diffText.addRun("ho");
    Paragraph diffAlign = b.addParagraph().alignment(Alignment.RIGHT);
    diffAlign.addRun("hi");

    assertThat(base).isEqualTo(same);
    assertThat(base).isNotEqualTo(diffText);
    assertThat(base).isNotEqualTo(diffAlign);
  }

  @Test
  void copyRunInsertsDeepCopyRightAfterSourceCarryingFullRPr() {
    Document doc = Docx.create();
    Paragraph p = doc.addParagraph();
    p.addRun("before");
    Run source = p.addRun("source").bold();
    // 槽分离写法（编译器 applyRunFonts 同款）：eastAsia 槽不经公开 API 设置，拷贝必须原样携带
    var ctr = source.raw().getCTR();
    var rpr = ctr.isSetRPr() ? ctr.getRPr() : ctr.addNewRPr();
    var fonts = rpr.sizeOfRFontsArray() > 0 ? rpr.getRFontsArray(0) : rpr.addNewRFonts();
    fonts.setEastAsia("宋体");
    p.addRun("after");

    Run copy = p.copyRun(1);

    assertThat(p.runs()).hasSize(4);
    assertThat(p.run(0).text()).isEqualTo("before");
    // run() 视图每次访问重建 Run 包装，经底层 XWPFRun 判同
    assertThat(p.run(1).raw()).isSameAs(source.raw());
    assertThat(p.run(2).raw()).isSameAs(copy.raw());
    assertThat(p.run(3).text()).isEqualTo("after");
    assertThat(copy.text()).isEqualTo("source");
    assertThat(copy.isBold()).isTrue();
    assertThat(copy.fontEastAsia()).isEqualTo("宋体");

    // 拷贝独立于源：改拷贝不影响源 run
    copy.text("copy").italic();
    assertThat(source.text()).isEqualTo("source");
    assertThat(source.isItalic()).isFalse();
  }

  @Test
  void copyRunReturnedWrapperWritesIntoDocumentTree(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("persist.docx");
    Document doc = Docx.create();
    try {
      Paragraph p = doc.addParagraph();
      p.addRun("原").bold();
      Run copy = p.copyRun(0);
      copy.text("经返回值改写");
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document reopened = Docx.open(file)) {
      assertThat(reopened.paragraph(0).runs()).hasSize(2);
      assertThat(reopened.paragraph(0).run(0).text()).isEqualTo("原");
      assertThat(reopened.paragraph(0).run(1).text()).isEqualTo("经返回值改写");
      assertThat(reopened.paragraph(0).run(1).isBold()).isTrue();
    }
  }

  @Test
  void copyRunRejectsOutOfRangeIndex() {
    Paragraph p = Docx.create().addParagraph();
    p.addRun("only");
    assertThatThrownBy(() -> p.copyRun(1)).isInstanceOf(IndexOutOfBoundsException.class);
    assertThatThrownBy(() -> p.copyRun(-1)).isInstanceOf(IndexOutOfBoundsException.class);
  }

  // ---------- 普通文本范围校验、替换与删除 ----------

  @Test
  void validateTextRangeIsReadOnlyAndValidatesBoundsAndSurrogates() {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph("A😀 B"); // A=0, 高代理=1, 低代理=2, 空格=3, B=4
      String beforeXml = p.raw().getCTP().xmlText();

      p.validateTextRange(1, 3); // 完整 emoji
      p.validateTextRange(0, 5);
      assertThat(p.raw().getCTP().xmlText()).isEqualTo(beforeXml);
      assertThat(doc.trackedChanges().list()).isEmpty();

      int[][] bad = {{-1, 2}, {0, 0}, {3, 2}, {0, 6}, {1, 2}, {2, 4}};
      for (int[] range : bad) {
        assertThatThrownBy(() -> p.validateTextRange(range[0], range[1]))
            .isInstanceOf(DocxOperationException.class);
        assertThatThrownBy(() -> p.replaceRange(range[0], range[1], "x"))
            .isInstanceOf(DocxOperationException.class);
        assertThatThrownBy(() -> p.replaceRange(range[0], range[1], List.of("x")))
            .isInstanceOf(DocxOperationException.class);
        assertThatThrownBy(() -> p.deleteRange(range[0], range[1]))
            .isInstanceOf(DocxOperationException.class);
        assertThat(p.raw().getCTP().xmlText()).isEqualTo(beforeXml);
      }

      // 参数先校验、零写入
      assertThatThrownBy(() -> p.replaceRange(0, 1, (String) null))
          .isInstanceOf(DocxOperationException.class);
      assertThatThrownBy(() -> p.replaceRange(0, 1, ""))
          .isInstanceOf(DocxOperationException.class)
          .hasMessageContaining("deleteRange");
      assertThatThrownBy(() -> p.replaceRange(0, 1, (List<String>) null))
          .isInstanceOf(DocxOperationException.class);
      assertThatThrownBy(() -> p.replaceRange(0, 1, List.of()))
          .isInstanceOf(DocxOperationException.class);
      assertThatThrownBy(() -> p.replaceRange(0, 1, Arrays.asList("a", null)))
          .isInstanceOf(DocxOperationException.class);
      assertThatThrownBy(() -> p.replaceRange(0, 1, List.of("a", "")))
          .isInstanceOf(DocxOperationException.class)
          .hasMessageContaining("deleteRange");
      assertThat(p.text()).isEqualTo("A😀 B");
      assertThat(p.raw().getCTP().xmlText()).isEqualTo(beforeXml);
    }
  }

  @Test
  void deleteRangeJoinsSingleRunInPlaceAndSupportsFurtherEdits() {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      Run run = p.addRun("甲😀乙").bold().color("135790");
      setEastAsia(run, "宋体");
      String style = run.raw().getCTR().getRPr().xmlText();

      assertThat(p.deleteRange(1, 3)).isSameAs(p);
      assertThat(p.text()).isEqualTo("甲乙");
      assertThat(p.run(0).raw()).isSameAs(run.raw());
      assertThat(run.raw().getCTR().getRPr().xmlText()).isEqualTo(style);
      p.deleteRange(0, 1).replaceRange(0, 1, "丙");
      assertThat(run.text()).isEqualTo("丙");
      assertThat(reopenText(doc)).isEqualTo("丙");
    }
  }

  @Test
  void deleteRangeAcrossRunsKeepsEdgeStylesSpacesAndOutsideReferences() {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      Run before = p.addRun("前");
      Run left = p.addRun("总额 {{").bold().color("112233");
      setEastAsia(left, "黑体");
      p.addRun("amount").underline();
      Run right = p.addRun("}} 元").italic().color("334455");
      setEastAsia(right, "楷体");
      Run after = p.addRun("后");
      String beforeXml = before.raw().getCTR().xmlText();
      String afterXml = after.raw().getCTR().xmlText();
      String leftStyle = left.raw().getCTR().getRPr().xmlText();
      String rightStyle = right.raw().getCTR().getRPr().xmlText();

      p.deleteRange(4, 4 + "{{amount}}".length());
      assertThat(p.text()).isEqualTo("前总额  元后");
      assertThat(p.raw().getRuns()).hasSize(4);
      assertThat(p.raw().getIRuns()).containsExactlyElementsOf(p.raw().getRuns());
      assertThat(p.run(0).raw()).isSameAs(before.raw());
      assertThat(p.run(3).raw()).isSameAs(after.raw());
      assertThat(before.raw().getCTR().xmlText()).isEqualTo(beforeXml);
      assertThat(after.raw().getCTR().xmlText()).isEqualTo(afterXml);
      assertThat(p.run(1).raw().getCTR().getRPr().xmlText()).isEqualTo(leftStyle);
      assertThat(p.run(2).raw().getCTR().getRPr().xmlText()).isEqualTo(rightStyle);
      after.text("尾");
      assertThat(p.text()).isEqualTo("前总额  元尾");
      try (Document reopened = Docx.open(new ByteArrayInputStream(toBytes(doc)))) {
        Paragraph back = reopened.paragraph(0);
        assertThat(back.runs()).extracting(Run::text).containsExactly("前", "总额 ", " 元", "尾");
        assertThat(back.run(1).isBold()).isTrue();
        assertThat(back.run(1).fontEastAsia()).isEqualTo("黑体");
        assertThat(back.run(2).isItalic()).isTrue();
        assertThat(back.run(2).fontEastAsia()).isEqualTo("楷体");
        for (int i : List.of(1, 2)) {
          assertThat(back.run(i).raw().getCTR().getTArray(0).getSpace())
              .isEqualTo(org.apache.xmlbeans.impl.xb.xmlschema.SpaceAttribute.Space.PRESERVE);
        }
        assertThat(reopened.trackedChanges().list()).isEmpty();
      }
    }
  }

  @Test
  void deleteRangeEmptiesBodyAndCellParagraphsWithoutRemovingProperties() {
    try (Document doc = Docx.create()) {
      Paragraph body = doc.addParagraph("{{name}}").alignment(Alignment.CENTER);
      Paragraph cell = doc.addTable().addRow().addCell().addParagraph().alignment(Alignment.RIGHT);
      cell.addRun("{{#");
      cell.addRun("items}}");
      for (Paragraph p : List.of(body, cell)) {
        String properties = p.raw().getCTP().getPPr().xmlText();
        p.deleteRange(0, p.text().length());
        assertThat(p.text()).isEmpty();
        assertThat(p.raw().getCTP().getPPr().xmlText()).isEqualTo(properties);
        assertThat(p.raw().getCTP().sizeOfRArray()).isZero();
        assertThat(p.raw().getRuns()).isEmpty();
        assertThat(p.raw().getIRuns()).isEmpty();
      }
      assertThat(doc.trackedChanges().list()).isEmpty();
      try (Document reopened = Docx.open(new ByteArrayInputStream(toBytes(doc)))) {
        assertThat(reopened.paragraph(0)).isEqualTo(body);
        assertThat(reopened.tables().get(0).row(0).cell(0).paragraph(0)).isEqualTo(cell);
        assertThat(reopened.trackedChanges().list()).isEmpty();
      }
      body.addRun("新正文");
      assertThat(body.text()).isEqualTo("新正文");
    }
  }

  @Test
  void deleteRangePreservesCommentAnchorsAndCachedZeroWidthReference() {
    try (Document source = Docx.create()) {
      Paragraph original = source.addParagraph("目标");
      String id = original.addComment("作者", "保留").id();
      try (Document doc = Docx.open(new ByteArrayInputStream(toBytes(source)))) {
        Paragraph p = doc.paragraph(0);
        var reference = p.run(1).raw();
        p.deleteRange(0, p.text().length());
        assertThat(p.text()).isEmpty();
        assertThat(p.raw().getRuns()).containsExactly(reference);
        assertThat(p.raw().getIRuns()).containsExactly(reference);
        try (Document reopened = Docx.open(new ByteArrayInputStream(toBytes(doc)))) {
          var ctp = reopened.paragraph(0).raw().getCTP();
          assertThat(ctp.getCommentRangeStartArray(0).getId()).hasToString(id);
          assertThat(ctp.getCommentRangeEndArray(0).getId()).hasToString(id);
          assertThat(ctp.getRArray(0).getCommentReferenceArray(0).getId()).hasToString(id);
          assertThat(reopened.comments().list().get(0).id()).isEqualTo(id);
        }
      }
    }
  }

  @Test
  void replaceRangeSingleRunInPlaceKeepsWrapperAndStyle() {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      Run r = p.addRun("金额为一百元。").italic().color("123456");
      setEastAsia(r, "宋体");
      Object rawBefore = r.raw();

      Run returned = p.replaceRange(3, 5, "两百");
      assertThat(returned.raw()).isSameAs(rawBefore);
      assertThat(returned.text()).isEqualTo("金额为两百元。"); // 可能含未命中前后缀
      assertThat(p.runs()).hasSize(1);
      assertThat(p.text()).isEqualTo("金额为两百元。");
      assertThat(returned.isItalic()).isTrue();
      assertThat(returned.color()).isEqualTo("123456");
      assertThat(returned.fontEastAsia()).isEqualTo("宋体");
      assertThat(reopenText(doc)).isEqualTo("金额为两百元。");
    }
  }

  @Test
  void replaceRangeCrossRunListSeparatesPiecesAndPreservesOutsideRefs() {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      Run prefix = p.addRun("前").bold();
      prefix.color("112233");
      setEastAsia(prefix, "黑体");
      Run hitStart = p.addRun("一").italic().underline().color("C00000").fontSize(13);
      setEastAsia(hitStart, "宋体");
      Run hitEnd = p.addRun("百").bold();
      setEastAsia(hitEnd, "楷体");
      Run suffix = p.addRun("后").italic();

      Object prefixRaw = prefix.raw();
      Object suffixRaw = suffix.raw();
      int start = p.text().indexOf("一百");
      List<Run> pieces = p.replaceRange(start, start + 2, List.of("两", "百"));

      assertThat(pieces).hasSize(2);
      assertThat(p.text()).isEqualTo("前两百后");
      assertThat(pieces.get(0).text()).isEqualTo("两");
      assertThat(pieces.get(1).text()).isEqualTo("百");
      assertThat(pieces.get(0).raw()).isNotSameAs(pieces.get(1).raw());

      // 每片继承命中起点（一）的完整 rPr，不受前缀粗体或末片加粗影响
      for (Run piece : pieces) {
        assertThat(piece.isItalic()).isTrue();
        assertThat(piece.isUnderline()).isTrue();
        assertThat(piece.isBold()).isFalse();
        assertThat(piece.color()).isEqualTo("C00000");
        assertThat(piece.fontSize()).isEqualTo(13);
        assertThat(piece.fontEastAsia()).isEqualTo("宋体");
      }

      // 给第一片加粗改色不影响第二片与前后缀
      pieces.get(0).bold().color("00AA00");
      assertThat(pieces.get(1).isBold()).isFalse();
      assertThat(pieces.get(1).color()).isEqualTo("C00000");
      assertThat(prefix.isBold()).isTrue();
      assertThat(prefix.color()).isEqualTo("112233");
      assertThat(suffix.isItalic()).isTrue();
      assertThat(suffix.isBold()).isFalse();

      // 范围外独立 run 的底层 XWPFRun 与既有 Run 句柄身份保持，仍可读写
      assertThat(prefix.raw()).isSameAs(prefixRaw);
      assertThat(suffix.raw()).isSameAs(suffixRaw);
      assertThat(p.raw().getRuns()).anyMatch(x -> x == prefixRaw);
      assertThat(p.raw().getRuns()).anyMatch(x -> x == suffixRaw);
      suffix.text("尾");
      assertThat(p.text()).isEqualTo("前两百尾");

      assertThat(reopenText(doc)).isEqualTo("前两百尾");
      try (Document reopened = Docx.open(new ByteArrayInputStream(toBytes(doc)))) {
        Paragraph rp = reopened.paragraph(0);
        assertThat(rp.runs()).extracting(Run::text).containsExactly("前", "两", "百", "尾");
        assertThat(rp.run(0).isBold()).isTrue();
        assertThat(rp.run(1).isBold()).isTrue();
        assertThat(rp.run(2).isBold()).isFalse();
        assertThat(rp.run(2).fontEastAsia()).isEqualTo("宋体");
      }
    }
  }

  @Test
  void replaceRangeSingleElementListStillSeparatesPrefixAndSuffix() {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      p.addRun("甲目标乙").fontSize(12);
      List<Run> pieces = p.replaceRange(1, 3, List.of("X"));
      assertThat(pieces).hasSize(1);
      assertThat(p.runs()).hasSize(3);
      pieces.get(0).bold();
      assertThat(p.run(0).isBold()).isFalse();
      assertThat(p.run(1).isBold()).isTrue();
      assertThat(p.run(2).isBold()).isFalse();
      assertThat(reopenText(doc)).isEqualTo("甲X乙");
    }
  }

  @Test
  void replaceRangePreservesSpacesEmptyRunsAndCrossRunSuffixStyle() {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      p.addRun("  ");
      p.addRun("");
      p.addRun("甲").fontSize(10);
      p.addRun().italic(); // 连续空 run 不计偏移
      p.addRun("乙").fontSize(16);
      p.addRun("  ").italic();

      int start = p.text().indexOf("甲乙");
      assertThat(start).isEqualTo(2);
      Run replaced = p.replaceRange(start, start + 2, " 丙 ");
      assertThat(replaced.text()).isEqualTo(" 丙 ");
      assertThat(p.text()).isEqualTo("   丙   ");
      assertThat(replaced.fontSize()).isEqualTo(10); // 跨 run 新文字继承起点样式

      // 后缀属性来自末个源 run
      Paragraph p2 = doc.addParagraph();
      p2.addRun("aa");
      p2.addRun("bb").italic().color("0000FF");
      p2.addRun("cc").underline();
      p2.replaceRange(1, 5, "X"); // 跨 run：前缀 a（run0 样式），新 X（run0 样式），后缀 c（run2 underline 样式）
      assertThat(p2.text()).isEqualTo("aXc");
      List<Run> p2Runs = p2.runs();
      assertThat(p2Runs.get(0).text()).isEqualTo("a");
      assertThat(p2Runs.get(1).text()).isEqualTo("X");
      assertThat(p2Runs.get(1).isItalic()).isFalse();
      assertThat(p2Runs.get(2).text()).isEqualTo("c");
      assertThat(p2Runs.get(2).isUnderline()).isTrue();

      assertThat(reopenText(doc)).isEqualTo("   丙   ");
      // 验证 xml:space 在落盘 XML 中保留
      try (Document reopened = Docx.open(new ByteArrayInputStream(toBytes(doc)))) {
        assertThat(reopened.paragraph(0).text()).isEqualTo("   丙   ");
        boolean foundPreserve = false;
        for (var ctr : reopened.paragraph(0).raw().getCTP().getRList()) {
          for (int i = 0; i < ctr.sizeOfTArray(); i++) {
            var t = ctr.getTArray(i);
            if (t.getStringValue() != null && t.getStringValue().contains("丙")) {
              foundPreserve =
                  t.getSpace()
                      == org.apache.xmlbeans.impl.xb.xmlschema.SpaceAttribute.Space.PRESERVE;
            }
          }
        }
        assertThat(foundPreserve).isTrue();
      }
    }
  }

  @Test
  void plainTextRangeOperationsRejectUnsupportedStructuresWithoutWrite() {
    // 区间内部的批注锚点不能跨越
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph("甲");
      p.addComment("作者", "批注");
      p.addRun("乙");
      assertUnsupportedRangeWithoutWrite(p, 0, 2);
    }
    // 超链接
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      p.addRun("前");
      p.addHyperlink("链", "https://example.com");
      assertUnsupportedRangeWithoutWrite(p, 0, 1);
    }
    // 图片
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      p.addRun("前");
      p.addImage(onePixelPng(), io.github.nondirectional.docx.core.api.image.ImageType.PNG, 1, 1);
      assertUnsupportedRangeWithoutWrite(p, 0, 1);
    }
    // 域
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      p.addSimpleField("PAGE");
      p.addRun("尾");
      assertUnsupportedRangeWithoutWrite(p, 0, 1);
    }
    // 既有 ins/del 修订标记
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      p.addRun("前");
      p.addRun("旧").replaceTracked("甲", "新");
      p.addRun("后");
      String before = p.raw().getCTP().xmlText();
      assertUnsupportedRangeWithoutWrite(p, 0, 1);
      assertThat(p.raw().getCTP().xmlText()).isEqualTo(before);
    }
    // rPrChange：目标含则拒绝；非目标带 rPrChange 而区间不越过它则允许且其 rPrChange 不变
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      Run r0 = p.addRun("前");
      RunStyle beforeStyle = r0.style();
      r0.bold();
      r0.commitStyleAsTracked("甲", beforeStyle);
      p.addRun("目标");
      assertUnsupportedRangeWithoutWrite(p, 0, 1);
      assertThat(doc.trackedChanges().list()).hasSize(1);
    }

    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      Run r0 = p.addRun("前");
      RunStyle beforeStyle = r0.style();
      r0.bold();
      r0.commitStyleAsTracked("甲", beforeStyle);
      p.addRun("目标");
      // 只替换不带的 rPrChange 的后段 run 文本：支持且保留 r0 的 rPrChange
      p.replaceRange(1, 3, "新字");
      assertThat(p.text()).isEqualTo("前新字");
      assertThat(p.run(0).raw().getCTR().getRPr().isSetRPrChange()).isTrue();
      assertThat(doc.trackedChanges().list()).hasSize(1);
    }
  }

  private static void assertUnsupportedRangeWithoutWrite(Paragraph p, int start, int end) {
    String beforeXml = p.raw().getCTP().xmlText();
    assertThatThrownBy(() -> p.validateTextRange(start, end))
        .isInstanceOf(UnsupportedFeatureException.class);
    assertThatThrownBy(() -> p.replaceRange(start, end, "新"))
        .isInstanceOf(UnsupportedFeatureException.class);
    assertThatThrownBy(() -> p.deleteRange(start, end))
        .isInstanceOf(UnsupportedFeatureException.class);
    assertThat(p.raw().getCTP().xmlText()).isEqualTo(beforeXml);
  }

  private static void setEastAsia(Run run, String font) {
    var ctr = run.raw().getCTR();
    var rpr = ctr.getRPr() == null ? ctr.addNewRPr() : ctr.getRPr();
    var fonts = rpr.sizeOfRFontsArray() > 0 ? rpr.getRFontsArray(0) : rpr.addNewRFonts();
    fonts.setEastAsia(font);
  }

  private static byte[] toBytes(Document doc) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    doc.save(out);
    return out.toByteArray();
  }

  private static String reopenText(Document doc) {
    try (Document reopened = Docx.open(new ByteArrayInputStream(toBytes(doc)))) {
      return reopened.paragraph(0).text();
    }
  }

  private static byte[] onePixelPng() {
    try {
      var img = new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB);
      var out = new ByteArrayOutputStream();
      javax.imageio.ImageIO.write(img, "png", out);
      return out.toByteArray();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
