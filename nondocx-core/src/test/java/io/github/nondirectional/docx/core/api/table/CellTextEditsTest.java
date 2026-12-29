package io.github.nondirectional.docx.core.api.table;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.comment.Comment;
import io.github.nondirectional.docx.core.api.exception.UnsupportedFeatureException;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.core.api.text.Run;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import javax.xml.namespace.QName;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.apache.xmlbeans.XmlCursor;
import org.apache.xmlbeans.impl.xb.xmlschema.SpaceAttribute;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/** 保真改写只消费首段正文；批注引用在新建和重开时可能处于不同的 POI 缓存状态。 */
class CellTextEditsTest {
  private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

  @Test
  void inheritsFirstTextRunAndKeepsOtherReferencesLive(@TempDir Path tmp) {
    Path out = tmp.resolve("quote.docx");
    String price = " **新价**😀 ";
    try (Document doc = Docx.create()) {
      Table table = doc.addTable().noBorders();
      Row row = table.addRow();
      Cell cell = row.addCell().shading("CCDDFF");
      Paragraph p = cell.addParagraph().indent(240, 120);
      p.addRun().bold();
      Run start = p.addRun("原😀").color("AA0000").italic().font("Arial").fontSize(14);
      start.raw().getCTR().getRPr().getRFontsArray(0).setEastAsia("宋体");
      p.addRun("价").bold().color("0000AA");
      Run tail = cell.addParagraph().addRun("备注");
      Run neighbor = row.addCell().addParagraph().addRun("邻格");
      String tableStyle = table.raw().getCTTbl().getTblPr().xmlText();
      String paragraphStyle = p.raw().getCTP().getPPr().xmlText();
      String runStyle = start.raw().getCTR().getRPr().xmlText();
      List<Run> live = p.runs();

      assertThat(cell.replaceFirstParagraphText(price)).isSameAs(cell);
      assertThat(live).extracting(Run::text).containsExactly("", price);
      assertThat(live.get(1).raw().getCTR().getRPr().xmlText()).isEqualTo(runStyle);
      assertThat(p.raw().getCTP().getPPr().xmlText()).isEqualTo(paragraphStyle);
      assertThat(table.raw().getCTTbl().getTblPr().xmlText()).isEqualTo(tableStyle);
      assertThat(cell.paragraph(1).run(0).raw()).isSameAs(tail.raw());
      assertThat(row.cell(1).paragraph(0).run(0).raw()).isSameAs(neighbor.raw());
      assertThat(cell.text()).isEqualTo(price + "备注");
      assertThat(neighbor.text()).isEqualTo("邻格");
      tail.text("保留备注");
      neighbor.text("保留邻格");
      doc.save(out);
    }
    try (Document doc = Docx.open(out)) {
      Row row = doc.tables().get(0).row(0);
      Cell cell = row.cell(0);
      assertThat(cell.paragraphs()).extracting(Paragraph::text).containsExactly(price, "保留备注");
      assertThat(row.cell(1).text()).isEqualTo("保留邻格");
      assertThat(cell.shading().fill()).isEqualTo("CCDDFF");
      assertThat(cell.paragraph(0).indentationLeft()).isEqualTo(240);
      Run run = cell.paragraph(0).run(1);
      assertThat(run.font()).isEqualTo("Arial");
      assertThat(run.fontEastAsia()).isEqualTo("宋体");
      assertThat(run.fontSize()).isEqualTo(14);
      assertThat(run.color()).isEqualTo("AA0000");
      assertThat(run.isItalic()).isTrue();
      assertThat(run.isBold()).isFalse();
      assertThat(run.raw().getCTR().getTArray(0).getSpace())
          .isEqualTo(SpaceAttribute.Space.PRESERVE);
    }
  }

  @Test
  void commentsCoverEveryReplacementBeforeAndAfterReopen(@TempDir Path tmp) throws Exception {
    Path first = tmp.resolve("first.docx");
    Path second = tmp.resolve("second.docx");
    List<String> ids;
    try (Document doc = Docx.create()) {
      Cell cell = doc.addTable().addRow().addCell().text("原");
      Paragraph p = cell.paragraph(0);
      p.addRun("价").bold();
      String root = p.addComment("甲", "核价").id();
      String a = doc.comments().reply(root, "乙", "已核").id();
      String b = doc.comments().reply(root, "丙", "同意").id();
      ids = List.of(root, b, a); // 新回复紧跟父起点
      cell.replaceFirstParagraphText("**新价**");
      assertThread(doc, ids, "**新价**");
      doc.save(first);
    }
    try (Document doc = Docx.open(first)) {
      assertThread(doc, ids, "**新价**");
      Cell cell = doc.tables().get(0).row(0).cell(0);
      Run original = cell.paragraph(0).run(0);
      cell.replaceFirstParagraphText("降");
      assertThat(original.text()).isEqualTo("降");
      assertThread(doc, ids, "降");
      doc.save(second);
    }
    try (var input = Files.newInputStream(second);
        XWPFDocument poi = new XWPFDocument(input)) {
      var p = poi.getTables().get(0).getRow(0).getCell(0).getParagraphs().get(0);
      assertThat(p.getText()).isEqualTo("降");
      assertThat(p.getRuns()).hasSize(1 + ids.size());
      assertThat(p.getIRuns()).containsExactlyElementsOf(p.getRuns());
      assertAnchors(p.getCTP().getDomNode(), ids, "降");
    }
    try (Document doc = Docx.open(second)) {
      assertThread(doc, ids, "降");
      String parent = ids.get(1);
      assertThat(doc.comments().reply(parent, "丁", "再核").parentId()).hasValue(parent);
    }
  }

  private static void assertThread(Document doc, List<String> ids, String text) {
    Paragraph p = doc.tables().get(0).row(0).cell(0).paragraph(0);
    assertThat(p.text()).isEqualTo(text);
    assertThat(p.comments()).extracting(Comment::id).containsExactlyElementsOf(ids);
    assertThat(doc.comments().get(ids.get(0)).parentId()).isEmpty();
    for (String id : ids.subList(1, ids.size())) {
      assertThat(doc.comments().get(id).parentId()).hasValue(ids.get(0));
    }
    assertAnchors(p.raw().getCTP().getDomNode(), ids, text);
  }

  // 逐个比较段内 XML 事件，单查批注列表无法发现正文落在范围外或引用丢失。
  private static void assertAnchors(Node paragraph, List<String> ids, String text) {
    List<String> expected = new ArrayList<>();
    ids.forEach(id -> expected.add("commentRangeStart" + id));
    expected.add(text);
    for (String id : ids) {
      expected.add("commentRangeEnd" + id);
      expected.add("commentReference" + id);
    }
    List<String> actual = new ArrayList<>();
    collectEvents(paragraph, actual);
    assertThat(actual).containsExactlyElementsOf(expected);
  }

  private static void collectEvents(Node node, List<String> events) {
    for (Node n = node.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (!W.equals(n.getNamespaceURI())) {
        continue;
      }
      String name = n.getLocalName();
      if ("r".equals(name)) {
        collectEvents(n, events);
      } else if ("t".equals(name)) {
        events.add(n.getFirstChild().getNodeValue());
      } else if (name.startsWith("comment")) {
        events.add(name + ((Element) n).getAttributeNS(W, "id"));
      }
    }
  }

  @ParameterizedTest
  @NullAndEmptySource
  void invalidTextDoesNotCreateParagraph(String text) {
    try (Document doc = Docx.create()) {
      Cell cell = doc.addTable().addRow().addCell();
      String before = cell.raw().getCTTc().xmlText();
      assertThatThrownBy(() -> cell.replaceFirstParagraphText(text))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(cell.raw().getCTTc().xmlText()).isEqualTo(before);
      assertThat(cell.paragraphs()).isEmpty();
    }
  }

  @Test
  void createsOnlyMissingParagraphAndPreservesWhitespace(@TempDir Path tmp) {
    Path out = tmp.resolve("spaces.docx");
    try (Document doc = Docx.create()) {
      Row row = doc.addTable().addRow();
      Cell missing = row.addCell().shading("CCDDFF");
      List<Paragraph> live = missing.paragraphs();
      assertThat(live).isEmpty();
      missing.replaceFirstParagraphText("   ");
      assertThat(live).hasSize(1);
      Cell empty = row.addCell();
      Paragraph p = empty.addParagraph().indent(240, 120);
      Run blank = p.addRun().italic();
      empty.replaceFirstParagraphText("长文本😀").replaceFirstParagraphText("短");
      assertThat(empty.paragraph(0).raw()).isSameAs(p.raw());
      assertThat(p.run(0).raw()).isSameAs(blank.raw());
      assertThat(p.indentationLeft()).isEqualTo(240);
      doc.save(out);
    }
    try (Document doc = Docx.open(out)) {
      Row row = doc.tables().get(0).row(0);
      assertThat(row.cell(0).paragraphs()).extracting(Paragraph::text).containsExactly("   ");
      assertThat(row.cell(1).paragraphs()).extracting(Paragraph::text).containsExactly("短");
    }
  }

  @Test
  void rejectsHyperlinkWithoutChangingRelationship() {
    try (Document doc = Docx.create()) {
      Cell cell = doc.addTable().addRow().addCell().text("原价");
      var link = cell.paragraph(0).addHyperlink("说明", "https://example.com/price");
      assertRejected(doc, cell);
      assertThat(link.url()).isEqualTo("https://example.com/price");
      assertThat(cell.text()).isEqualTo("原价说明");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"tbl", "sdt", "customXml"})
  void neverSkipsFirstBlock(String block) {
    try (Document doc = Docx.create()) {
      Cell cell = doc.addTable().addRow().addCell();
      try (XmlCursor cursor = cell.raw().getCTTc().newCursor()) {
        cursor.toEndToken();
        cursor.beginElement(new QName(W, block));
      }
      cell.addParagraph().addRun("后段");
      assertRejected(doc, cell);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void rejectsBorrowedCellFromAnotherPosition(boolean otherRow) {
    try (Document doc = Docx.create()) {
      Table table = doc.addTable();
      Row row = table.addRow().cell("甲").cell("乙");
      Row source = otherRow ? table.addRow().cell("丙").cell("丁") : row;
      row.raw().getTableCells().set(1, source.cell(0).raw());
      assertRejected(doc, row.cell(1));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void refusesBorrowedOrDuplicatedRow(boolean otherTable) {
    try (Document doc = Docx.create()) {
      Table table = doc.addTable();
      Row row = table.addRow().cell("原价");
      Table target = otherTable ? doc.addTable() : table;
      target.raw().addRow(row.raw());
      assertRejected(doc, target.row(otherTable ? 0 : 1).cell(0));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void refusesBorrowedOrDuplicatedTableInBothViews(boolean otherDocument) {
    try (Document doc = Docx.create();
        Document other = Docx.create()) {
      Document owner = otherDocument ? other : doc;
      Table table = owner.addTable();
      table.addRow().cell("原价");
      doc.raw().insertTable(0, table.raw());
      String before = owner.raw().getDocument().xmlText();
      assertRejected(doc, doc.tables().get(0).row(0).cell(0));
      assertRejected(doc, ((Table) doc.bodyElement(0)).row(0).cell(0));
      assertThat(owner.raw().getDocument().xmlText()).isEqualTo(before);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"paragraph", "sameXml", "cell", "row", "table"})
  void refusesMultipleViewsOfOneXmlNode(String alias) {
    try (Document doc = Docx.create()) {
      Table table = doc.addTable();
      Row row = table.addRow().cell("原价");
      Cell cell = row.cell(0);
      var p = cell.paragraph(0).raw();
      switch (alias) {
        case "paragraph":
          cell.raw().addParagraph(p);
          break;
        case "sameXml":
          cell.raw().addParagraph(new XWPFParagraph(p.getCTP(), cell.raw()));
          break;
        case "cell":
          row.raw()
              .getTableCells()
              .add(new XWPFTableCell(cell.raw().getCTTc(), row.raw(), doc.raw()));
          break;
        case "row":
          table.raw().addRow(new XWPFTableRow(row.raw().getCtRow(), table.raw()));
          break;
        case "table":
          doc.raw().insertTable(1, new XWPFTable(table.raw().getCTTbl(), doc.raw()));
          break;
        default:
          throw new AssertionError(alias);
      }
      assertRejected(doc, cell);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void refusesForeignBodyTableInHeaderOrFooter(boolean header) {
    try (Document doc = Docx.create();
        Document other = Docx.create()) {
      Table foreign = other.addTable();
      foreign.addRow().cell("原价");
      var body = header ? doc.ensureHeader().raw() : doc.ensureFooter().raw();
      body.insertTable(0, foreign.raw());
      String before = other.raw().getDocument().xmlText();
      String part = body._getHdrFtr().xmlText();
      Table target = (header ? doc.header().tables() : doc.footer().tables()).get(0);
      assertRejected(doc, target.row(0).cell(0));
      assertThat(body._getHdrFtr().xmlText()).isEqualTo(part);
      assertThat(other.raw().getDocument().xmlText()).isEqualTo(before);
    }
  }

  @Test
  void keepsNativeHeaderAndFooterTablesEditable(@TempDir Path tmp) {
    Path out = tmp.resolve("parts.docx");
    try (Document doc = Docx.create()) {
      doc.ensureHeader().addTable().addRow().cell("甲").cell(0).replaceFirstParagraphText("页眉价格");
      doc.ensureFooter().addTable().addRow().cell("乙").cell(0).replaceFirstParagraphText("页脚价格");
      doc.save(out);
    }
    try (Document doc = Docx.open(out)) {
      assertThat(doc.header().tables().get(0).row(0).cell(0).text()).isEqualTo("页眉价格");
      assertThat(doc.footer().tables().get(0).row(0).cell(0).text()).isEqualTo("页脚价格");
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void cannotBorrowBodyCommentForOrphanEnd(boolean header) {
    try (Document doc = Docx.create()) {
      var id = new BigInteger(doc.addParagraph("正文").addComment("甲", "核价").id());
      var table = header ? doc.ensureHeader().addTable() : doc.ensureFooter().addTable();
      var cell = table.addRow().cell("原价").cell(0);
      cell.paragraph(0).raw().getCTP().addNewCommentRangeEnd().setId(id);
      String before = table.raw().getCTTbl().xmlText();
      assertRejected(doc, cell);
      assertThat(table.raw().getCTTbl().xmlText()).isEqualTo(before);
    }
  }

  @Test
  void cannotBorrowCommentFromDifferentDocumentWithSameCellXml() {
    try (Document doc = Docx.create();
        Document other = Docx.create()) {
      var id = new BigInteger(other.addParagraph("正文").addComment("甲", "核价").id());
      var row = doc.addTable().addRow().cell("原价");
      var tc = row.cell(0).raw().getCTTc();
      tc.getPArray(0).addNewCommentRangeEnd().setId(id);
      row.raw().getTableCells().set(0, new XWPFTableCell(tc, row.raw(), other.raw()));
      assertRejected(doc, row.cell(0));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void rejectsRowPropertyExceptionChanges(boolean empty) {
    try (Document doc = Docx.create()) {
      var cell = doc.addTable().addRow().addCell();
      if (!empty) cell.text("原价");
      try (var cursor = cell.raw().getCTTc().newCursor()) {
        cursor.beginElement(new QName(W, "tblPrEx"));
        cursor.insertElement(new QName(W, "tblPrExChange"));
      }
      assertThat(doc.raw().getDocument().xmlText()).contains("tblPrExChange");
      assertRejected(doc, cell);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"missing", "duplicate", "foreign"})
  void requiresTheSameLiveCommentEntry(String change) {
    try (Document doc = Docx.create();
        Document other = Docx.create()) {
      var cell = doc.addTable().addRow().cell("原价").cell(0);
      var id = cell.paragraph(0).addComment("甲", "核价").id();
      var live = doc.raw().getDocComments().getComments();
      switch (change) {
        case "missing":
          live.clear();
          break;
        case "duplicate":
          live.add(live.get(0));
          break;
        case "foreign":
          assertThat(other.addParagraph("其他").addComment("乙", "异文").id()).isEqualTo(id);
          live.set(0, other.raw().getDocComments().getComments().get(0));
          break;
        default:
          throw new AssertionError(change);
      }
      assertRejected(doc, cell);
    }
  }

  @ParameterizedTest
  @MethodSource("unsafeCells")
  void refusesUnsafeStructuresBeforeWriting(Consumer<Cell> setup) {
    try (Document doc = Docx.create()) {
      Cell cell = doc.addTable().addRow().addCell();
      setup.accept(cell);
      assertRejected(doc, cell);
    }
  }

  private static Stream<Named<Consumer<Cell>>> unsafeCells() {
    return Stream.of(
        named(
            "重复运行属性内的修订",
            c -> {
              var p = c.addParagraph();
              p.addRun("原").italic().raw().getCTR().addNewRPr().addNewRPrChange();
              p.addRun("价");
            }),
        named(
            "段内分节修订",
            c -> {
              var p = c.text("原价").paragraph(0);
              try (var cursor = p.raw().getCTP().getRArray(0).newCursor()) {
                cursor.beginElement(new QName(W, "pPr"));
                cursor.beginElement(new QName(W, "sectPr"));
                cursor.insertElement(new QName(W, "sectPrChange"));
              }
            }),
        named("格已移除", c -> c.raw().getTableRow().getCtRow().removeTc(0)),
        named("格已移位", c -> c.raw().getTableRow().getCtRow().insertNewTc(0).addNewP()),
        named("行已移位", c -> c.raw().getTableRow().getTable().getCTTbl().insertNewTr(0)),
        named("无段格修订", c -> c.markInserted("甲")),
        named("有段格修订", c -> c.text("原价").markDeleted("甲")),
        named("无段行修订", c -> c.raw().getTableRow().getCtRow().addNewTrPr().addNewDel()),
        named(
            "段落标记修订",
            c -> {
              try (XmlCursor cur = c.text("原价").paragraph(0).raw().getCTP().newCursor()) {
                cur.toFirstChild();
                for (String name : List.of("pPr", "rPr", "del")) {
                  cur.beginElement(new QName(W, name));
                }
              }
            }),
        named("空段隐藏修订", c -> c.addParagraph().addInsertion("甲", "不可覆盖")),
        named(
            "字符格式修订",
            c -> c.addParagraph().addRun("原价").raw().getCTR().addNewRPr().addNewRPrChange()),
        named("空段域", c -> c.addParagraph().raw().getCTP().addNewFldSimple()),
        named("空段图形", c -> c.addParagraph().addRun().raw().getCTR().addNewDrawing()),
        named("已有正文的域", c -> c.addParagraph().addRun("原价").raw().getCTR().addNewFldChar()),
        named("段落未缓存", c -> c.raw().getCTTc().addNewP()),
        named("首段错位", c -> c.text("原价").raw().getCTTc().insertNewP(0)),
        named("空段多出未缓存运行", c -> c.addParagraph().raw().getCTP().addNewR()),
        named("正文多出未缓存空运行", c -> c.text("原价").paragraph(0).raw().getCTP().addNewR()),
        named("正文运行已脱节", c -> c.text("原价").paragraph(0).raw().getCTP().removeR(0)),
        named(
            "孤立引用",
            c ->
                c.text("原价")
                    .paragraph(0)
                    .raw()
                    .getCTP()
                    .addNewR()
                    .addNewCommentReference()
                    .setId(BigInteger.TEN)),
        named("缺失标记编号", c -> c.text("原价").paragraph(0).raw().getCTP().addNewCommentRangeStart()),
        named("空段带批注", c -> c.text("").paragraph(0).addComment("甲", "核价")),
        named(
            "起止均在正文之前",
            c -> {
              Paragraph p = c.text("").paragraph(0);
              p.addComment("甲", "核价");
              p.addRun("范围外");
            }));
  }

  @ParameterizedTest
  @MethodSource("brokenComments")
  void refusesBrokenOrPartialComment(Consumer<Paragraph> breakComment) {
    try (Document doc = Docx.create()) {
      Cell cell = doc.addTable().addRow().addCell().text("原价");
      Paragraph p = cell.paragraph(0);
      p.addComment("甲", "核价");
      breakComment.accept(p);
      assertRejected(doc, cell);
    }
  }

  private static Stream<Named<Consumer<Paragraph>>> brokenComments() {
    return Stream.of(
        named("部分覆盖", p -> p.addRun("范围外")),
        named("缺失终点", p -> p.raw().getCTP().removeCommentRangeEnd(0)),
        named(
            "跨段终点",
            p -> {
              var xml = p.raw().getCTP();
              var id = xml.getCommentRangeEndArray(0).getId();
              xml.removeCommentRangeEnd(0);
              p.raw().getDocument().createParagraph().getCTP().addNewCommentRangeEnd().setId(id);
            }),
        named("丢失引用", p -> p.raw().getCTP().removeR(1)),
        named("引用混有文字", p -> p.raw().getCTP().getRArray(1).addNewT().setStringValue("混入")),
        named(
            "批注条目丢失",
            p -> p.raw().getDocument().getDocComments().getCtComments().removeComment(0)));
  }

  private static void assertRejected(Document doc, Cell cell) {
    var poi = doc.raw();
    String body = poi.getDocument().xmlText();
    var comments = poi.getDocComments();
    String entries = comments == null ? null : comments.getCtComments().xmlText();
    assertThatThrownBy(() -> cell.replaceFirstParagraphText("新价"))
        .isInstanceOf(UnsupportedFeatureException.class);
    assertThat(poi.getDocument().xmlText()).isEqualTo(body);
    assertThat(poi.getDocComments()).isSameAs(comments);
    if (comments != null) {
      assertThat(comments.getCtComments().xmlText()).isEqualTo(entries);
    }
  }
}
