package io.github.nondirectional.docx.core.api.table;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.exception.DocxOperationException;
import io.github.nondirectional.docx.core.api.exception.UnsupportedFeatureException;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.core.internal.poi.ParagraphTextSnapshots;
import java.nio.file.Path;
import java.util.List;
import javax.xml.namespace.QName;
import org.apache.xmlbeans.XmlCursor;
import org.apache.xmlbeans.XmlObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STBorder;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge;
import org.w3c.dom.Element;

/** 验证 {@link Table}、{@link Row} 和 {@link Cell} 的表格往返、 活动行/单元格变更、越界处理和内容相等性。 */
class TableTest {

  private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
  private static final String W14 = "http://schemas.microsoft.com/office/word/2010/wordml";

  private static final String[][] GRID = {
    {"A1", "B1", "C1"},
    {"A2", "B2", "C2"}
  };

  /** 构建一个填充了 {@link #GRID} 值的新 2×3 表格。 */
  private static Table buildGridTable(Document doc) {
    Table table = doc.addTable();
    for (String[] rowValues : GRID) {
      Row row = table.addRow();
      for (String value : rowValues) {
        row.addCell().text(value);
      }
    }
    return table;
  }

  @Test
  void roundTripsCellsTextAndCounts(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("table.docx");

    Document original = Docx.create();
    buildGridTable(original);
    original.save(file);

    try (Document opened = Docx.open(file)) {
      assertThat(opened.tables()).hasSize(1);
      Table table = opened.tables().get(0);

      assertThat(table.rows()).hasSize(GRID.length);
      for (int r = 0; r < GRID.length; r++) {
        Row row = table.row(r);
        assertThat(row.cells()).as("row %d cell count", r).hasSize(GRID[r].length);
        for (int c = 0; c < GRID[r].length; c++) {
          assertThat(row.cell(c).text()).as("cell [%d][%d] text", r, c).isEqualTo(GRID[r][c]);
          assertThat(row.cell(c).paragraphs())
              .as("cell [%d][%d] has one paragraph", r, c)
              .hasSize(1);
        }
      }
    }
  }

  @Test
  void addRowAndRemoveRowMutateLive() {
    Document doc = Docx.create();
    Table table = buildGridTable(doc);

    assertThat(table.rows()).hasSize(2);
    table.addRow(); // 实时追加
    assertThat(table.rows()).hasSize(3);
    table.removeRow(0); // 实时移除第一行
    assertThat(table.rows()).hasSize(2);
    // 原本是第二行（现在是第一行）的行携带 A2
    assertThat(table.row(0).cell(0).text()).isEqualTo("A2");
  }

  @Test
  void removeRowOutOfBoundsThrows() {
    Table table = buildGridTable(Docx.create());
    assertThatThrownBy(() -> table.removeRow(5))
        .isInstanceOf(IndexOutOfBoundsException.class)
        .hasMessageContaining("行索引 5");
    assertThatThrownBy(() -> table.removeRow(-1)).isInstanceOf(IndexOutOfBoundsException.class);
  }

  @Test
  void addCellAndRemoveCellMutateLive() {
    Document doc = Docx.create();
    Row row = doc.addTable().addRow();
    row.addCell().text("x");
    row.addCell().text("y");

    assertThat(row.cells()).hasSize(2);
    row.removeCell(0);
    assertThat(row.cells()).hasSize(1);
    assertThat(row.cell(0).text()).isEqualTo("y");
  }

  @Test
  void removeCellOutOfBoundsThrows() {
    Row row = buildGridTable(Docx.create()).row(0);
    assertThatThrownBy(() -> row.removeCell(99))
        .isInstanceOf(IndexOutOfBoundsException.class)
        .hasMessageContaining("单元格索引 99");
    assertThatThrownBy(() -> row.removeCell(-1)).isInstanceOf(IndexOutOfBoundsException.class);
  }

  @Test
  void textSetterOnEmptyCellCreatesSingleParagraph() {
    Cell cell = Docx.create().addTable().addRow().addCell();

    Cell returned = cell.text("solo");

    assertThat(returned).isSameAs(cell);
    assertThat(cell.paragraphs()).hasSize(1);
    assertThat(cell.text()).isEqualTo("solo");
  }

  @Test
  void textSetterWritesFirstParagraphAndLeavesOthers() {
    Cell cell = Docx.create().addTable().addRow().addCell();
    cell.addParagraph().addRun("first");
    cell.addParagraph().addRun("second");
    assertThat(cell.paragraphs()).hasSize(2);

    cell.text("replaced");

    // text(String) 针对第一个段落：清除其 run 并写入新文本。
    // 第一个之后的段落保持不变（镜像了 POI 的 setText）。
    assertThat(cell.paragraphs()).hasSize(2);
    assertThat(cell.paragraph(0).text()).isEqualTo("replaced");
    assertThat(cell.paragraph(1).text()).isEqualTo("second");
  }

  @Test
  void tablesBuiltIdenticallyAreContentEqual() {
    Document a = Docx.create();
    Document b = Docx.create();
    Table t1 = buildGridTable(a);
    Table t2 = buildGridTable(b);

    // 不同的委托实例，但在每个级别上内容相等
    assertThat(t1.raw()).isNotSameAs(t2.raw());
    assertThat(t1).isEqualTo(t2);
    assertThat(t1.hashCode()).isEqualTo(t2.hashCode());
    assertThat(t1.row(0)).isEqualTo(t2.row(0));
    assertThat(t1.row(0).cell(0)).isEqualTo(t2.row(0).cell(0));
  }

  @Test
  void tablesNotEqualWhenCellContentDiffers() {
    Document a = Docx.create();
    Document b = Docx.create();

    Table t1 = a.addTable();
    t1.addRow().addCell().text("A1");

    Table same = b.addTable();
    same.addRow().addCell().text("A1");

    Table diff = b.addTable();
    diff.addRow().addCell().text("DIFFERENT");

    assertThat(t1).isEqualTo(same);
    assertThat(t1).isNotEqualTo(diff);
  }

  @Test
  void cellParagraphsAreLiveParagraphWrappers() {
    Cell cell = Docx.create().addTable().addRow().addCell();
    cell.text("hello");

    Paragraph paragraph = cell.paragraph(0);
    assertThat(paragraph.text()).isEqualTo("hello");

    // 实时：修改段落包装器会在重新读取单元格时反映出来
    paragraph.addRun(" world");
    assertThat(cell.text()).isEqualTo("hello world");
  }

  @Test
  void noBordersWritesNilTableBorders() {
    Table table = buildGridTable(Docx.create());

    table.noBorders();

    var borders = table.raw().getCTTbl().getTblPr().getTblBorders();
    assertThat(borders.getTop().getVal()).isEqualTo(STBorder.NIL);
    assertThat(borders.getLeft().getVal()).isEqualTo(STBorder.NIL);
    assertThat(borders.getBottom().getVal()).isEqualTo(STBorder.NIL);
    assertThat(borders.getRight().getVal()).isEqualTo(STBorder.NIL);
    assertThat(borders.getInsideH().getVal()).isEqualTo(STBorder.NIL);
    assertThat(borders.getInsideV().getVal()).isEqualTo(STBorder.NIL);
  }

  @Test
  void mergeCellsHorizontalWritesGridSpanAndRemovesCoveredCells() {
    Table table = buildGridTable(Docx.create());

    table.mergeCellsHorizontal(0, 0, 2);

    assertThat(table.row(0).cells()).hasSize(1);
    assertThat(table.row(0).cell(0).text()).isEqualTo("A1");
    assertThat(table.row(0).cell(0).raw().getCTTc().getTcPr().getGridSpan().getVal())
        .isEqualTo(java.math.BigInteger.valueOf(3));
  }

  @Test
  void mergeCellsVerticalWritesRestartAndContinue() {
    Table table = buildGridTable(Docx.create());

    table.mergeCellsVertical(1, 0, 1);

    assertThat(table.row(0).cell(1).raw().getCTTc().getTcPr().getVMerge().getVal())
        .isEqualTo(STMerge.RESTART);
    assertThat(table.row(1).cell(1).raw().getCTTc().getTcPr().getVMerge().getVal())
        .isEqualTo(STMerge.CONTINUE);
  }

  @Test
  void mergeCellsRejectsInvalidRanges() {
    Table table = buildGridTable(Docx.create());

    assertThatThrownBy(() -> table.mergeCellsHorizontal(0, 1, 1))
        .isInstanceOf(IndexOutOfBoundsException.class)
        .hasMessageContaining("横向合并范围无效");
    assertThatThrownBy(() -> table.mergeCellsVertical(9, 0, 1))
        .isInstanceOf(IndexOutOfBoundsException.class)
        .hasMessageContaining("列索引 9");
  }

  // ---------- copyRowTo：定位深拷贝（fill_template 的重复行基建） ----------

  @Test
  void copyRowToInsertsDeepCopyAtPositionAndPreservesSource() {
    Document doc = Docx.create();
    try {
      Table table = buildGridTable(doc);
      // 拷贝第 0 行（A1/B1/C1）插到位置 1：新行在源行之后、原第 1 行之前
      Row copied = table.copyRowTo(0, 1);
      assertThat(table.rows()).hasSize(3);
      assertThat(copied.cell(0).text()).isEqualTo("A1");
      assertThat(table.row(0).cell(0).text()).isEqualTo("A1");
      assertThat(table.row(1).cell(0).text()).isEqualTo("A1");
      assertThat(table.row(2).cell(0).text()).isEqualTo("A2");
      // 改拷贝行不影响源行（深拷贝）
      copied.cell(0).text("改");
      assertThat(table.row(0).cell(0).text()).isEqualTo("A1");
    } finally {
      doc.close();
    }
  }

  @Test
  void copyRowToSupportsAppendPositionAndKeepsCantSplit(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("copy.docx");
    Document doc = Docx.create();
    try {
      Table table = buildGridTable(doc);
      table.row(1).cantSplit(true);
      // targetIndex == size：末尾追加
      Row appended = table.copyRowTo(1, table.rows().size());
      assertThat(table.rows()).hasSize(3);
      // 行属性随 XML 深拷贝保留
      assertThat(appended.cantSplit()).isTrue();
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document reopened = Docx.open(file)) {
      // POI 行缓存同步正确：reopen 后行数与文本稳定
      Table table = reopened.tables().get(0);
      assertThat(table.rows()).hasSize(3);
      assertThat(table.row(2).cell(0).text()).isEqualTo("A2");
      assertThat(table.row(2).cantSplit()).isTrue();
    }
  }

  @Test
  void copyRowToRejectsOutOfBounds() {
    Table table = buildGridTable(Docx.create());
    assertThatThrownBy(() -> table.copyRowTo(9, 0)).isInstanceOf(IndexOutOfBoundsException.class);
    assertThatThrownBy(() -> table.copyRowTo(0, 9)).isInstanceOf(IndexOutOfBoundsException.class);
    assertThatThrownBy(() -> table.copyRowTo(-1, 0)).isInstanceOf(IndexOutOfBoundsException.class);
  }

  /**
   * 经返回值写入必须真正落进文档树：POI 的 addRow(row,pos) 把内容拷进自建 CTRow、不复用传入 wrapper——若 copyRowTo 返回传入
   * wrapper，写入会落在脱链对象上（内存读正确、落盘原样）。 fill_template 首版 eval 踩中，本用例锁死修复。
   */
  @Test
  void copyRowToReturnedRowWritesIntoDocumentTree(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("persist.docx");
    Document doc = Docx.create();
    try {
      Table table = buildGridTable(doc);
      Row copied = table.copyRowTo(0, 1);
      copied.cell(0).text("经返回值改写");
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document reopened = Docx.open(file)) {
      assertThat(reopened.tables().get(0).row(1).cell(0).text()).isEqualTo("经返回值改写");
    }
  }

  @Test
  void repeatableCopyKeepsFormattingAndDropsOnlyCopiedParagraphIds(@TempDir Path tmp) {
    Path file = tmp.resolve("repeat.docx");
    try (Document doc = Docx.create()) {
      Table table = doc.addTable();
      Row source = table.addRow().headerRow(true).cantSplit(true);
      Cell cell = source.addCell().shading("CCDDFF");
      cell.raw().setWidth("2000");
      cell.raw().getCTTc().getTcPr().addNewTcBorders().addNewBottom().setVal(STBorder.DOUBLE);
      Paragraph p = cell.addParagraph();
      p.addRun("总额").bold();
      p.addRun("金额").color("112233");
      p.addRun("元").italic();
      paragraphXml(p).setAttributeNS(W14, "w14:paraId", "12345678");
      paragraphXml(p).setAttributeNS(W14, "w14:textId", "11223344");
      paragraphXml(cell.addParagraph()).setAttributeNS(W14, "w14:paraId", "23456789");
      source.cell("固定");
      paragraphXml(source.cell(1).paragraph(0)).setAttributeNS(W14, "w14:paraId", "34567890");
      Row other = table.addRow().cell("尾行");
      paragraphXml(other.cell(0).paragraph(0)).setAttributeNS(W14, "w14:paraId", "45678901");

      String before = table.raw().getCTTbl().xmlText();
      source.validateRepeatable();
      assertThat(table.raw().getCTTbl().xmlText()).isEqualTo(before);
      Row copy = table.copyRepeatableRowTo(0, 0);
      assertThat(copy.raw()).isSameAs(table.raw().getRow(0));
      assertThat(copy.raw().getCtRow()).isSameAs(table.raw().getCTTbl().getTrArray(0));
      assertThat(source.raw()).isSameAs(table.row(1).raw());
      assertThat(other.raw()).isSameAs(table.row(2).raw());
      assertThat(copy).isEqualTo(source);
      copy.cell(0).paragraph(0).replaceRange(2, 4, "100");
      assertRepeatableCopy(table);
      doc.save(file);
    }
    try (Document reopened = Docx.open(file)) {
      assertRepeatableCopy(reopened.tables().get(0));
    }
  }

  private static Element paragraphXml(Paragraph paragraph) {
    return (Element) paragraph.raw().getCTP().getDomNode();
  }

  private static void assertRepeatableCopy(Table table) {
    assertThat(table.rows()).hasSize(3);
    Row copy = table.row(0);
    assertThat(copy.cantSplit()).isTrue();
    assertThat(copy.headerRow()).isTrue();
    Cell cell = copy.cell(0);
    assertThat(cell.paragraphs()).hasSize(2);
    assertThat(cell.paragraph(1).text()).isEmpty();
    var pr = cell.raw().getCTTc().getTcPr();
    assertThat(pr.getTcBorders().getBottom().getVal()).isEqualTo(STBorder.DOUBLE);
    assertThat(cell.raw().getWidth()).isEqualTo(2000);
    assertThat(cell.shading().fill()).isEqualTo("CCDDFF");
    Paragraph p = cell.paragraph(0);
    assertThat(p.text()).isEqualTo("总额100元");
    assertThat(p.run(0).isBold()).isTrue();
    assertThat(p.run(1).color()).isEqualTo("112233");
    assertThat(p.run(2).isItalic()).isTrue();
    assertThat(paragraphXml(p).getAttributeNS(W14, "textId")).isEqualTo("11223344");
    for (Cell copiedCell : copy.cells()) {
      for (Paragraph paragraph : copiedCell.paragraphs()) {
        assertThat(paragraphXml(paragraph).hasAttributeNS(W14, "paraId")).isFalse();
      }
    }
    Row source = table.row(1);
    assertThat(source.cell(0).paragraph(0).text()).isEqualTo("总额金额元");
    assertThat(paragraphXml(source.cell(0).paragraph(0)).getAttributeNS(W14, "paraId"))
        .isEqualTo("12345678");
    assertThat(paragraphXml(source.cell(0).paragraph(1)).getAttributeNS(W14, "paraId"))
        .isEqualTo("23456789");
    assertThat(paragraphXml(source.cell(1).paragraph(0)).getAttributeNS(W14, "paraId"))
        .isEqualTo("34567890");
    assertThat(paragraphXml(table.row(2).cell(0).paragraph(0)).getAttributeNS(W14, "paraId"))
        .isEqualTo("45678901");
  }

  @ParameterizedTest
  @CsvSource({
    "tr, trPr/ins",
    "tr, trPr/trPrChange",
    "tr, sdt",
    "tr, bookmarkStart",
    "tc, tcPr/vMerge",
    "tc, tcPr/cellIns",
    "tc, tcPr/cellDel",
    "tc, tcPr/cellMerge",
    "tc, tcPr/tcPrChange",
    "tc, tbl",
    "tc, sdt",
    "tc, commentRangeEnd",
    "p, pPr/pPrChange",
    "p, pPr/rPr/del",
    "p, pPr/sectPr",
    "p, commentRangeStart",
    "p, bookmarkEnd",
    "p, hyperlink",
    "p, fldSimple",
    "p, moveTo",
    "p, del",
    "p, sdt",
    "r, rPr/rPrChange",
    "r, commentReference",
    "r, fldChar",
    "r, instrText",
    "r, drawing",
    "r, pict"
  })
  void repeatableCopyRejectsUnsafeXmlEvenOutsidePlaceholders(String level, String path) {
    try (Document doc = Docx.create()) {
      Table table = doc.addTable();
      Row row = table.addRow().cell("{{#items}}{{name}}").cell("说明");
      Cell cell = row.cell(1);
      Paragraph paragraph = cell.addParagraph();
      var run = paragraph.addRun("无字段");
      XmlObject parent =
          java.util.Map.of(
                  "tr",
                  row.raw().getCtRow(),
                  "tc",
                  cell.raw().getCTTc(),
                  "p",
                  paragraph.raw().getCTP(),
                  "r",
                  run.raw().getCTR())
              .get(level);
      // 直接在 XML 中追加风险节点，不经 POI 缓存。
      try (XmlCursor cursor = parent.newCursor()) {
        cursor.toEndToken();
        for (String name : path.split("/")) {
          cursor.beginElement(new QName(W, name));
        }
      }
      String before = table.raw().getCTTbl().xmlText();
      String reason = path.substring(path.lastIndexOf('/') + 1);
      assertThatThrownBy(row::validateRepeatable)
          .isInstanceOf(UnsupportedFeatureException.class)
          .hasMessageContaining(reason);
      assertThatThrownBy(() -> table.copyRepeatableRowTo(0, 1))
          .isInstanceOf(UnsupportedFeatureException.class)
          .hasMessageContaining(reason);
      assertThat(table.raw().getCTTbl().xmlText()).isEqualTo(before);
      assertThat(table.rows()).hasSize(1);
      assertThat(table.row(0).raw()).isSameAs(row.raw());
    }
  }

  @Test
  void repeatableCopyRejectsCellIdsAndLeavesGeneralCopyUnchanged() {
    try (Document doc = Docx.create()) {
      Table table = buildGridTable(doc);
      Cell cell = table.row(0).cell(1);
      cell.raw().getCTTc().setId("header");
      paragraphXml(cell.paragraph(0)).setAttributeNS(W14, "w14:paraId", "12345678");
      assertThatThrownBy(() -> table.copyRepeatableRowTo(0, 1))
          .isInstanceOf(UnsupportedFeatureException.class)
          .hasMessageContaining("w:id");
      assertThat(table.rows()).hasSize(2);
      Cell copy = table.copyRowTo(0, 1).cell(1);
      assertThat(copy.raw().getCTTc().getId()).isEqualTo("header");
      assertThat(paragraphXml(copy.paragraph(0)).getAttributeNS(W14, "paraId"))
          .isEqualTo("12345678");
    }
  }

  @Test
  void repeatableCopyChecksIndicesAndDoesNotTreatDetachedRowsAsUnsupported() {
    try (Document doc = Docx.create()) {
      Table table = buildGridTable(doc);
      String before = table.raw().getCTTbl().xmlText();
      assertThatThrownBy(() -> table.copyRepeatableRowTo(-1, 0))
          .isInstanceOf(IndexOutOfBoundsException.class)
          .hasMessageContaining("源行索引 -1");
      assertThatThrownBy(() -> table.copyRepeatableRowTo(0, 3))
          .isInstanceOf(IndexOutOfBoundsException.class)
          .hasMessageContaining("目标位置 3");
      assertThat(table.raw().getCTTbl().xmlText()).isEqualTo(before);
      Row removed = table.row(0);
      table.removeRow(0);
      assertThatThrownBy(removed::validateRepeatable)
          .isInstanceOf(DocxOperationException.class)
          .hasCauseInstanceOf(RuntimeException.class);
    }
  }

  @Test
  void paragraphTextsIncludesHiddenInsertedRunsWithoutChangingLiveViews(@TempDir Path tmp) {
    Path file = tmp.resolve("inserted.docx");
    try (Document doc = Docx.create()) {
      Row row = doc.addTable().addRow();
      Cell cell = row.addCell();
      Paragraph p = cell.addParagraph();
      var prefix = p.addRun("清单");
      p.addInsertion("审", List.of("{{#it", "ems}}"));
      cell.addParagraph().addRun("{{#半");
      cell.addParagraph().addRun("段}}");
      cell.addParagraph();
      row.cell("{{name}}");
      String before = row.raw().getCtRow().xmlText();
      assertThat(p.text()).isEqualTo("清单");
      assertThat(ParagraphTextSnapshots.read(p)).isEqualTo("清单{{#items}}");
      List<String> texts = ParagraphTextSnapshots.read(row);
      assertThat(texts).containsExactly("清单{{#items}}", "{{#半", "段}}", "", "{{name}}");
      assertThat(row.raw().getCtRow().xmlText()).isEqualTo(before);
      assertThat(p.text()).isEqualTo("清单");
      assertThat(p.runs()).hasSize(1);
      assertThat(p.run(0).raw()).isSameAs(prefix.raw());
      doc.save(file);
      prefix.text("新");
      assertThat(texts.get(0)).isEqualTo("清单{{#items}}");
    }
    try (Document doc = Docx.open(file)) {
      assertThat(ParagraphTextSnapshots.read(doc.tables().get(0).row(0)))
          .containsExactly("清单{{#items}}", "{{#半", "段}}", "", "{{name}}");
    }
  }

  @Test
  void paragraphTextsSkipsDeletedTextButKeepsCellsWithPendingStructuralRevisions() {
    try (Document doc = Docx.create()) {
      Row row = doc.addTable().addRow();
      Paragraph p = row.addCell().addParagraph();
      p.addRun("原");
      p.addDeletion("审", p.addRun("删"));
      appendTextPath(p.raw().getCTP(), "del/r/t", "旧");
      appendTextPath(p.raw().getCTP(), "moveFrom/r/t", "移出");
      appendTextPath(p.raw().getCTP(), "moveTo/r/t", "移入");
      row.addCell().text("删除格").markDeleted("审");
      row.cell("正常格");
      assertThat(ParagraphTextSnapshots.read(p)).isEqualTo("原移入");
      assertThat(ParagraphTextSnapshots.read(row)).containsExactly("原移入", "删除格", "正常格");
      row.raw().getCtRow().addNewTrPr().addNewDel();
      assertThat(ParagraphTextSnapshots.read(row)).containsExactly("原移入", "删除格", "正常格");
    }
  }

  @Test
  void paragraphTextsReadsWrappedCellsAndSeparatorsButSkipsNestedStories() {
    try (Document doc = Docx.create()) {
      Row row = doc.addTable().addRow().cell("正文");
      var tc = row.cell(0).raw().getCTTc();
      var p = tc.getPArray(0);
      appendTextPath(p, "sdt/sdtContent/r/t", "内联");
      appendTextPath(p, "r/pict/txbxContent/p/r/t", "文本框");
      appendTextPath(tc, "tbl/tr/tc/p/r/t", "嵌套表");
      appendTextPath(tc, "sdt/sdtContent/p/r/t", "段落");
      var r = tc.addNewP().addNewR();
      r.addNewT().setStringValue("甲");
      r.addNewTab();
      r.addNewT().setStringValue("乙");
      r.addNewBr();
      r.addNewT().setStringValue("丙");
      r.addNewCr();
      r.addNewT().setStringValue("丁");
      appendTextPath(row.raw().getCtRow(), "sdt/sdtContent/tc/p/r/t", "包装格");
      String before = row.raw().getCtRow().xmlText();
      assertThat(ParagraphTextSnapshots.read(row.cell(0).paragraph(0))).isEqualTo("正文内联");
      assertThat(ParagraphTextSnapshots.read(row))
          .containsExactly("正文内联", "段落", "甲\t乙\n丙\n丁", "包装格");
      assertThat(row.raw().getCtRow().xmlText()).isEqualTo(before);
      assertThat(row.cells()).hasSize(1);
    }
  }

  private static void appendTextPath(XmlObject parent, String path, String text) {
    try (XmlCursor cursor = parent.newCursor()) {
      cursor.toEndToken();
      for (String name : path.split("/")) {
        cursor.beginElement(new QName(W, name));
      }
      cursor.insertChars(text);
    }
  }
}
