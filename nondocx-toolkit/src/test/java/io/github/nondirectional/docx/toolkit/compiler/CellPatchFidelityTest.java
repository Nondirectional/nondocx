package io.github.nondirectional.docx.toolkit.compiler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.comment.Comment;
import io.github.nondirectional.docx.core.api.style.Alignment;
import io.github.nondirectional.docx.core.api.text.Hyperlink;
import io.github.nondirectional.docx.toolkit.compiler.PatchEngine.PatchException;
import io.github.nondirectional.docx.toolkit.ref.ReadSnapshot;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/** 单元格首段改写。新建批注的引用可能仅在 XML 中，重开后引用也会进入 POI 的 run 列表。 */
class CellPatchFidelityTest {
  private static final StyleProfile PROFILE = StyleProfile.builtin("report-cn");
  private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

  @TempDir Path dir;

  @ParameterizedTest(name = "R1 直接改写，严格={0}，富文本={1}")
  @CsvSource({"true,false", "false,false", "true,true", "false,true"})
  void editsFreshCommentedPrice(boolean strict, boolean rich) throws Exception {
    try (var doc = Docx.create()) {
      String root = quote(doc);
      editAndCheck(doc, strict, rich, List.of(root));
    }
  }

  @ParameterizedTest(name = "R2 重开后改写，严格={0}，富文本={1}")
  @CsvSource({"true,false", "false,false", "true,true", "false,true"})
  void editsReopenedThread(boolean strict, boolean rich) throws Exception {
    Path original = dir.resolve("原报价.docx");
    String root;
    String reply;
    try (var doc = Docx.create()) {
      root = quote(doc);
      reply = doc.comments().reply(root, "陈", "已核").id();
      doc.save(original);
    }
    try (var doc = Docx.open(original)) {
      editAndCheck(doc, strict, rich, List.of(root, reply));
    }
  }

  private static String quote(Document doc) {
    var row = doc.addTable().columnWidths(new int[] {3000, 2000}).addRow();
    var cell = row.addCell();
    var p = cell.addParagraph().alignment(Alignment.RIGHT);
    var first = p.addRun("原").color("AA0000").italic().fontSize(17);
    DocumentCompiler.applyRunFonts(first, "Georgia", "楷体");
    var fonts = first.raw().getCTR().getRPr().getRFontsArray(0);
    fonts.setAsciiTheme(org.openxmlformats.schemas.wordprocessingml.x2006.main.STTheme.MAJOR_ASCII);
    p.addRun("价").color("0000AA").bold();
    cell.addParagraph().addRun("含税");
    row.addCell().text("邻格");
    return p.addComment("审", "核价").id();
  }

  private void editAndCheck(Document doc, boolean strict, boolean rich, List<String> ids)
      throws Exception {
    var row = doc.tables().get(0).row(0);
    var tail = row.cell(0).paragraph(1).run(0);
    var neighbor = row.cell(1).paragraph(0).run(0);
    var batch = new Batch(doc, strict);
    batch.set(0, rich ? " 新**价**<u>含税</u>`CNY` " : " 新价📦 ");
    batch.previewAndApply();
    assertThat(row.cell(0).paragraph(1).run(0).raw()).isSameAs(tail.raw());
    assertThat(row.cell(1).paragraph(0).run(0).raw()).isSameAs(neighbor.raw());

    List<String> pieces = rich ? List.of(" 新", "价", "含税", "CNY", " ") : List.of(" 新价📦 ");
    Path result = dir.resolve("新报价.docx");
    doc.save(result);
    assertAll(
        () -> checkQuote(doc, ids, pieces),
        () -> {
          try (var zip = new ZipFile(result.toFile());
              var xml = zip.getInputStream(zip.getEntry("word/document.xml"))) {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            checkRange(
                factory.newDocumentBuilder().parse(xml).getElementsByTagNameNS(W, "p").item(0),
                ids,
                pieces);
          }
        },
        () -> {
          try (var copy = Docx.open(result)) {
            checkQuote(copy, ids, pieces);
            String root = ids.get(0);
            var reply = copy.comments().reply(root, "李", "确认");
            assertThat(copy.comments().get(reply.id()).parentId()).contains(root);
          }
        });
  }

  private static void checkQuote(Document doc, List<String> ids, List<String> pieces) {
    var table = doc.tables().get(0);
    assertThat(table.columnWidths()).containsExactly(3000, 2000);
    var cell = table.row(0).cell(0);
    assertThat(cell.paragraphs()).hasSize(2);
    assertThat(cell.paragraph(1).text()).isEqualTo("含税");
    assertThat(table.row(0).cell(1).text()).isEqualTo("邻格");
    var p = cell.paragraph(0);
    assertThat(p.alignment()).isEqualTo(Alignment.RIGHT);
    assertThat(p.text()).isEqualTo(String.join("", pieces));
    assertThat(p.comments()).extracting(Comment::id).containsExactlyElementsOf(ids);
    assertThat(doc.comments().get(ids.get(0)).parentId()).isEmpty();
    for (String id : ids.subList(1, ids.size())) {
      assertThat(doc.comments().get(id).parentId()).contains(ids.get(0));
    }
    for (int i = 0; i < pieces.size(); i++) {
      var run = p.run(i);
      assertThat(run.text()).isEqualTo(pieces.get(i));
      assertThat(run.color()).isEqualTo("AA0000");
      assertThat(run.isItalic()).isTrue();
      assertThat(run.fontSize()).isEqualTo(17);
      assertThat(run.isBold()).isEqualTo(i == 1);
      assertThat(run.isUnderline()).isEqualTo(i == 2);
      assertThat(run.font()).isEqualTo(i == 3 ? PROFILE.codeFont() : "Georgia");
      assertThat(run.fontEastAsia()).isEqualTo(i == 3 ? PROFILE.codeFont() : "楷体");
      var fonts = run.raw().getCTR().getRPr().getRFontsArray(0);
      assertThat(fonts.getHAnsi()).isEqualTo(i == 3 ? PROFILE.codeFont() : "Georgia");
      assertThat(fonts.getCs()).isEqualTo(i == 3 ? PROFILE.codeFont() : "Georgia");
      assertThat(fonts.isSetAsciiTheme()).isEqualTo(i != 3);
    }
    checkRange(p.raw().getCTP().getDomNode(), ids, pieces);
  }

  // 逐个核对起点、文字、终点和引用。只数批注无法发现文字被追加到范围之外的情况。
  private static void checkRange(Node paragraph, List<String> ids, List<String> pieces) {
    List<String> expected = new ArrayList<>();
    ids.forEach(id -> expected.add("commentRangeStart#" + id));
    expected.addAll(pieces);
    for (String id : ids) {
      expected.add("commentRangeEnd#" + id);
      expected.add("commentReference#" + id);
    }
    List<String> actual = new ArrayList<>();
    for (Node n = paragraph.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (!W.equals(n.getNamespaceURI())) {
        continue;
      }
      if ("r".equals(n.getLocalName())) {
        for (Node field = n.getFirstChild(); field != null; field = field.getNextSibling()) {
          if (!W.equals(field.getNamespaceURI())) {
            continue;
          }
          if ("t".equals(field.getLocalName())) {
            actual.add(field.getFirstChild().getNodeValue());
          } else if ("commentReference".equals(field.getLocalName())) {
            actual.add("commentReference#" + ((Element) field).getAttributeNS(W, "id"));
          }
        }
      } else if (n.getLocalName().startsWith("commentRange")) {
        actual.add(n.getLocalName() + "#" + ((Element) n).getAttributeNS(W, "id"));
      }
    }
    assertThat(actual).containsExactlyElementsOf(expected);
  }

  @ParameterizedTest(name = "R3 后项含链接，严格={0}，富文本={1}")
  @CsvSource({"true,false", "false,false", "true,true", "false,true"})
  void rejectsLinkedCellBeforeAnyWrite(boolean strict, boolean rich) {
    Path file = dir.resolve("含链接.docx");
    try (var doc = Docx.create()) {
      var row = doc.addTable().addRow();
      row.addCell().text("首项");
      row.addCell().text("原价").paragraph(0).addHyperlink("说明", "https://example.org/price");
      checkRejected(doc, strict, rich ? "**新价**" : "新价");
      doc.save(file);
    }
    try (var doc = Docx.open(file)) {
      var p = doc.tables().get(0).row(0).cell(1).paragraph(0);
      assertThat(p.text()).isEqualTo("原价说明");
      assertThat(((Hyperlink) p.inlineElement(1)).url()).isEqualTo("https://example.org/price");
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void rejectsBrokenCommentAndRevisedCell(boolean strict) {
    try (var doc = Docx.create()) {
      var row = doc.addTable().addRow();
      row.addCell().text("首项");
      var p = row.addCell().text("原价").paragraph(0);
      p.addComment("审", "核价");
      p.raw().getCTP().removeR(1);
      checkRejected(doc, strict, "新价");
    }
    try (var doc = Docx.create()) {
      var row = doc.addTable().addRow();
      row.addCell().text("首项");
      row.addCell().text("原价").markInserted("审");
      checkRejected(doc, strict, "**新价**");
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void rejectsDisconnectedTargetEvenWhenReplyNeedsConflictCheck(boolean strict) {
    for (String change : List.of("移除段", "移除格", "移除行", "移除表", "插入格", "插入行", "插入表")) {
      try (Document doc = Docx.create()) {
        var root = doc.addParagraph("正文").addComment("甲", "批注");
        var table = doc.addTable();
        var row = table.addRow();
        var target = row.addCell().text("原价");
        var batch = new Batch(doc, strict);
        batch.ops.add(
            Map.of("op", "comment.reply", "comment_id", root.id(), "author", "乙", "text", "回复"));
        batch.set(0, "新价");
        // 读取后底层结构变化，POI 的原包装仍在原位置。
        switch (change) {
          case "移除段":
            target.raw().getCTTc().removeP(0);
            break;
          case "移除格":
            row.raw().getCtRow().removeTc(0);
            break;
          case "移除行":
            table.raw().getCTTbl().removeTr(0);
            break;
          case "移除表":
            doc.raw().getDocument().getBody().removeTbl(0);
            break;
          case "插入格":
            row.raw().getCtRow().insertNewTc(0).addNewP();
            break;
          case "插入行":
            table.raw().getCTTbl().insertNewTr(0).addNewTc().addNewP();
            break;
          case "插入表":
            doc.raw().getDocument().getBody().insertNewTbl(0);
            break;
          default:
            throw new AssertionError(change);
        }
        String before = doc.raw().getDocument().xmlText();
        for (boolean dry : new boolean[] {true, false}) {
          var e = assertThrows(PatchException.class, () -> batch.apply(dry), change);
          assertThat(e.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
          assertThat(e.getMessage()).contains("op[1]", batch.anchor, "r0c0");
          assertThat(doc.raw().getDocument().xmlText()).isEqualTo(before);
          assertThat(doc.comments().list()).hasSize(1);
          assertThat(batch.backups).isZero();
        }
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"true,false", "false,false", "true,true", "false,true"})
  void rejectsAliasedCellEvenWhenAlreadyPresentAtRead(boolean strict, boolean otherRow) {
    try (Document doc = Docx.create()) {
      var table = doc.addTable();
      var row = table.addRow().cell("甲").cell("乙");
      var source = otherRow ? table.addRow().cell("丙").cell("丁") : row;
      row.raw().getTableCells().set(1, source.cell(0).raw());
      var batch = new Batch(doc, strict);
      batch.set(1, "**错误目标**");
      String before = doc.raw().getDocument().xmlText();
      for (boolean dry : new boolean[] {true, false}) {
        var e = assertThrows(PatchException.class, () -> batch.apply(dry));
        assertThat(e.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
        assertThat(e.getMessage()).contains("op[0]", batch.anchor, "r0c1");
        assertThat(doc.raw().getDocument().xmlText()).isEqualTo(before);
        assertThat(batch.backups).isZero();
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
    "true,row",
    "false,row",
    "true,foreignRow",
    "false,foreignRow",
    "true,table",
    "false,table",
    "true,foreignTable",
    "false,foreignTable",
    "true,paragraph",
    "false,paragraph",
    "true,sameXml",
    "false,sameXml"
  })
  void rejectsAmbiguousOwnersBeforeBackup(boolean strict, String alias) {
    try (Document doc = Docx.create();
        Document other = Docx.create()) {
      var table = doc.addTable();
      int row = 0;
      switch (alias) {
        case "paragraph":
        case "sameXml":
          var cell = table.addRow().cell("原价").cell(0);
          var first = cell.paragraph(0).raw();
          cell.raw()
              .addParagraph(
                  alias.equals("paragraph")
                      ? first
                      : new org.apache.poi.xwpf.usermodel.XWPFParagraph(
                          first.getCTP(), cell.raw()));
          break;
        case "row":
          table.raw().addRow(table.addRow().cell("原价").raw());
          row = 1;
          break;
        case "foreignRow":
          table.raw().addRow(doc.addTable().addRow().cell("原价").raw());
          break;
        case "table":
          table.addRow().cell("原价");
          doc.raw().insertTable(0, table.raw());
          break;
        case "foreignTable":
          var foreign = other.addTable();
          foreign.addRow().cell("原价");
          doc.raw().insertTable(0, foreign.raw());
          break;
        default:
          throw new AssertionError(alias);
      }
      var batch = new Batch(doc, strict);
      batch.ops.add(
          Map.of(
              "op",
              "table.set_cell",
              "anchor",
              batch.anchor,
              "row",
              row,
              "col",
              0,
              "text",
              "**新价**"));
      String before = doc.raw().getDocument().xmlText();
      String otherBefore = other.raw().getDocument().xmlText();
      for (boolean dry : new boolean[] {true, false}) {
        var e = assertThrows(PatchException.class, () -> batch.apply(dry));
        assertThat(e.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
        assertThat(e.getMessage()).contains("op[0]", batch.anchor, "r" + row + "c0");
        assertThat(doc.raw().getDocument().xmlText()).isEqualTo(before);
        assertThat(other.raw().getDocument().xmlText()).isEqualTo(otherBefore);
        assertThat(batch.backups).isZero();
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
    "true,empty",
    "false,empty",
    "true,text",
    "false,text",
    "true,foreign",
    "false,foreign",
    "true,run",
    "false,run",
    "true,section",
    "false,section"
  })
  void rejectsUnsafeSecondRowBeforeWritingFirst(boolean strict, String scenario) {
    try (Document doc = Docx.create();
        Document other = Docx.create()) {
      var table = doc.addTable();
      table.addRow().cell("首项");
      var row = table.addRow();
      var cell = row.addCell();
      if (!scenario.equals("empty")) cell.text("原价");
      var tc = cell.raw().getCTTc();
      if (scenario.equals("foreign")) {
        var id = new java.math.BigInteger(other.addParagraph("外部").addComment("甲", "核价").id());
        tc.getPArray(0).addNewCommentRangeEnd().setId(id);
        row.raw()
            .getTableCells()
            .set(0, new org.apache.poi.xwpf.usermodel.XWPFTableCell(tc, row.raw(), other.raw()));
      } else if (scenario.equals("run")) {
        var p = cell.paragraph(0);
        p.run(0).italic().raw().getCTR().addNewRPr().addNewRPrChange();
        p.addRun("含税");
      } else if (scenario.equals("section")) {
        try (var cursor = tc.getPArray(0).getRArray(0).newCursor()) {
          cursor.beginElement(new javax.xml.namespace.QName(W, "pPr"));
          cursor.beginElement(new javax.xml.namespace.QName(W, "sectPr"));
          cursor.insertElement(new javax.xml.namespace.QName(W, "sectPrChange"));
        }
      } else {
        try (var cursor = tc.newCursor()) {
          cursor.beginElement(new javax.xml.namespace.QName(W, "tblPrEx"));
          cursor.insertElement(new javax.xml.namespace.QName(W, "tblPrExChange"));
        }
      }
      var batch = new Batch(doc, strict);
      batch.set(0, "不能先写");
      batch.ops.add(
          Map.of(
              "op",
              "table.set_cell",
              "anchor",
              batch.anchor,
              "row",
              1,
              "col",
              0,
              "text",
              "**新价**"));
      String before = doc.raw().getDocument().xmlText();
      String otherBefore = other.raw().getDocument().xmlText();
      for (boolean dry : new boolean[] {true, false}) {
        var e = assertThrows(PatchException.class, () -> batch.apply(dry));
        assertThat(e.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
        assertThat(e.getMessage()).contains("op[1]", batch.anchor, "r1c0");
        assertThat(batch.backups).isZero();
        assertThat(doc.raw().getDocument().xmlText()).isEqualTo(before);
        assertThat(other.raw().getDocument().xmlText()).isEqualTo(otherBefore);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void missingLiveCellCommentCannotLetAnotherReplyReuseItsId(boolean strict) {
    try (Document doc = Docx.create()) {
      var root = doc.addParagraph("正文").addComment("甲", "其他批注");
      var cell = doc.addTable().addRow().cell("原价").cell(0);
      var id = cell.paragraph(0).addComment("甲", "核价").id();
      var batch = new Batch(doc, strict);
      batch.set(0, "**新价**");
      batch.ops.add(
          Map.of("op", "comment.reply", "comment_id", root.id(), "author", "乙", "text", "回复"));
      var part = doc.raw().getDocComments();
      assertThat(part.getComments().remove(1).getId()).isEqualTo(id);
      String body = doc.raw().getDocument().xmlText();
      String entries = part.getCtComments().xmlText();
      for (boolean dry : new boolean[] {true, false}) {
        var e = assertThrows(PatchException.class, () -> batch.apply(dry));
        assertThat(e.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
        assertThat(e.getMessage()).contains("op[0]", batch.anchor, "r0c0");
        assertThat(batch.backups).isZero();
        assertThat(doc.raw().getDocument().xmlText()).isEqualTo(body);
        assertThat(part.getCtComments().xmlText()).isEqualTo(entries);
        assertThat(part.getComments()).hasSize(1);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void emptyCellTextReportsPosition(boolean strict) {
    try (Document doc = Docx.create()) {
      doc.addTable().addRow().cell("首项").cell("原价");
      checkRejected(doc, strict, "");
      checkRejected(doc, strict, null);
    }
  }

  private static void checkRejected(Document doc, boolean strict, String text) {
    var batch = new Batch(doc, strict);
    batch.set(0, "不能先写");
    batch.set(1, text);
    var body = doc.raw().getDocument().getBody();
    String before = body.xmlText();
    for (boolean dryRun : new boolean[] {true, false}) {
      var e = assertThrows(PatchException.class, () -> batch.apply(dryRun));
      assertThat(e.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
      assertThat(e.getMessage()).contains("op[1]", batch.anchor, "r0c1");
      assertThat(batch.backups).isZero();
      assertThat(body.xmlText()).isEqualTo(before);
    }
  }

  @ParameterizedTest(name = "R4 无段格和普通空段，严格={0}")
  @ValueSource(booleans = {true, false})
  void createsOnlyMissingParagraphsAtExecution(boolean strict) {
    try (var doc = Docx.create()) {
      var row = doc.addTable().addRow();
      var plain = row.addCell();
      var rich = row.addCell();
      var empty = row.addCell();
      var p = empty.addParagraph().alignment(Alignment.CENTER);
      var blank = p.addRun().italic();
      var batch = new Batch(doc, strict);
      batch.set(0, "新价");
      batch.set(1, "**新价**");
      batch.set(2, "<u>含税</u>");
      batch.previewAndApply();
      assertThat(plain.paragraphs()).hasSize(1);
      assertThat(plain.text()).isEqualTo("新价");
      assertThat(rich.paragraphs()).hasSize(1);
      assertThat(rich.text()).isEqualTo("新价");
      assertThat(rich.paragraph(0).run(0).isBold()).isTrue();
      assertThat(rich.paragraph(0).run(0).fontEastAsia()).isEqualTo(PROFILE.bodyEastAsia());
      assertThat(empty.paragraphs()).hasSize(1);
      assertThat(p.alignment()).isEqualTo(Alignment.CENTER);
      assertThat(p.run(0).raw()).isSameAs(blank.raw());
      assertThat(p.run(1).isUnderline()).isTrue();
      assertThat(p.text()).isEqualTo("含税");
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void repeatedEditsUseCurrentLengthAndStyle(boolean strict) {
    try (var doc = Docx.create()) {
      var row = doc.addTable().addRow();
      var priced = row.addCell().text("原价");
      var blank = row.addCell();
      var batch = new Batch(doc, strict);
      batch.set(0, "**含税**报价📦");
      batch.set(0, "短");
      batch.set(1, "短");
      batch.set(1, "较长的<u>报价</u>");
      batch.previewAndApply();
      assertThat(priced.text()).isEqualTo("短");
      assertThat(priced.paragraph(0).run(0).isBold()).isTrue();
      assertThat(blank.paragraphs()).hasSize(1);
      assertThat(blank.text()).isEqualTo("较长的报价");
      assertThat(blank.paragraph(0).run(1).isUnderline()).isTrue();
    }
  }

  private static final class Batch {
    final Document doc;
    final ReadSnapshot read;
    final String anchor;
    final List<Object> ops = new ArrayList<>();
    int backups;

    Batch(Document doc, boolean strict) {
      this.doc = doc;
      read = strict ? MarkdownView.renderForEdit(doc, 10000, "报价", 1L).snapshot() : null;
      anchor = strict ? read.tables().keySet().iterator().next() : "t0";
    }

    void set(int col, String text) {
      Map<String, Object> op =
          new java.util.HashMap<>(
              Map.of("op", "table.set_cell", "anchor", anchor, "row", 0, "col", col));
      op.put("text", text);
      ops.add(op);
    }

    PatchEngine.PatchResult apply(boolean dryRun) {
      return read == null
          ? PatchEngine.apply(doc, ops, PROFILE, dryRun)
          : PatchEngine.applyFromRead(doc, ops, PROFILE, dryRun, read, 1L, () -> backups++);
    }

    void previewAndApply() {
      var body = doc.raw().getDocument().getBody();
      String before = body.xmlText();
      assertThat(apply(true).planned()).hasSize(ops.size());
      assertThat(backups).isZero();
      assertThat(body.xmlText()).isEqualTo(before);
      assertThat(apply(false).applied()).isEqualTo(ops.size());
      assertThat(backups).isEqualTo(read == null ? 0 : 1);
    }
  }
}
