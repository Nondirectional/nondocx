package io.github.nondirectional.docx.core.internal.poi;

import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.exception.UnsupportedFeatureException;
import io.github.nondirectional.docx.core.api.table.Cell;
import io.github.nondirectional.docx.core.api.table.Table;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.core.api.text.Run;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.Function;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFHeaderFooter;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.apache.xmlbeans.impl.values.XmlValueDisconnectedException;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTbl;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/** 内部桥接。只改写单元格的第一个正文段落，预检和执行共用同一套结构检查。 */
public final class CellTextEdits {

  private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

  private CellTextEdits() {}

  /** 预检时按调用方指定的坐标核对，不能仅从取出的格反推位置。 */
  public static void validateAt(Document doc, Table table, int row, int col, Cell cell) {
    checkAddress(doc, table, row, col, cell);
    checkedFirstParagraph(cell);
  }

  /** 只读取可定位的首段。脱节的目标留给随后的逐格预检报告，避免遮蔽其他批注冲突。 */
  public static Paragraph firstParagraphForConflict(
      Document doc, Table table, int row, int col, Cell cell) {
    try {
      checkAddress(doc, table, row, col, cell);
      return firstParagraph(cell);
    } catch (UnsupportedFeatureException e) {
      return null;
    }
  }

  private static void checkAddress(Document doc, Table table, int row, int col, Cell cell) {
    var poiRow = cell.raw().getTableRow();
    if (table.raw().getBody() != doc.raw()
        || poiRow.getTable() != table.raw()
        || table.row(row).raw() != poiRow
        || poiRow.getTableCells().get(col) != cell.raw()) {
      throw mismatch();
    }
  }

  /** 字面文本替换，单个普通 run 可原位保留。 */
  public static void replacePlain(Cell cell, String text) {
    requireText(text);
    Paragraph p = checkedFirstParagraph(cell);
    if (p == null) {
      cell.addParagraph().addRun(text);
    } else if (p.text().isEmpty()) {
      p.addRun(text);
    } else {
      p.replaceRange(0, p.text().length(), text);
    }
  }

  /** 每个格式片段单独占一个 run，调用方只在返回的 run 上叠加样式。 */
  public static List<Run> replacePieces(Cell cell, List<String> pieces) {
    if (pieces == null || pieces.isEmpty()) {
      throw new IllegalArgumentException("单元格的替换片段不能为空");
    }
    pieces.forEach(CellTextEdits::requireText);
    Paragraph p = checkedFirstParagraph(cell);
    if (p == null) {
      p = cell.addParagraph();
    }
    if (!p.text().isEmpty()) {
      return p.replaceRange(0, p.text().length(), pieces);
    }
    List<Run> runs = new ArrayList<>();
    for (String piece : pieces) {
      runs.add(p.addRun(piece));
    }
    return runs;
  }

  private static void requireText(String text) {
    if (text == null || text.isEmpty()) {
      throw new IllegalArgumentException("单元格首段文字不能为 null 或空串");
    }
  }

  // 同一 XML 节点可能被重复包装。按节点排除别名，同时要求命中的包装正是调用方持有的对象。
  private static <T> int uniqueIndex(List<?> items, T target, Class<T> type, Function<T, ?> xml) {
    Object node = xml.apply(target);
    int found = -1;
    int index = 0;
    for (Object item : items) {
      if (item == null) {
        throw mismatch();
      }
      // 正文列表混有段落、表等块，坐标按类型分别计数。
      if (!type.isInstance(item)) {
        continue;
      }
      if (xml.apply(type.cast(item)) == node) {
        if (item != target || found >= 0) {
          throw mismatch();
        }
        found = index;
      }
      index++;
    }
    if (found < 0) {
      throw mismatch();
    }
    return found;
  }

  private static void checkTable(XWPFTable table) {
    var body = table.getBody();
    List<CTTbl> tables;
    if (body instanceof XWPFDocument) {
      tables = ((XWPFDocument) body).getDocument().getBody().getTblList();
    } else if (body instanceof XWPFHeaderFooter) {
      tables = ((XWPFHeaderFooter) body)._getHdrFtr().getTblList();
    } else {
      throw new UnsupportedFeatureException("仅支持正文、页眉或页脚的直接表格");
    }
    // 工具按正文顺序签发表锚点，Java 也可通过独立表列表取表。
    int index = uniqueIndex(body.getTables(), table, XWPFTable.class, XWPFTable::getCTTbl);
    if (index != uniqueIndex(body.getBodyElements(), table, XWPFTable.class, XWPFTable::getCTTbl)
        || index >= tables.size()
        || tables.get(index) != table.getCTTbl()) {
      throw mismatch();
    }
  }

  /** 只核对表、行、格和首段身份。冲突检查也必须先确认首段仍在原位，避免访问已脱节的批注。 */
  private static Paragraph firstParagraph(Cell cell) {
    try {
      var poi = cell.raw();
      var row = poi.getTableRow();
      var table = row.getTable();
      int rowIndex = uniqueIndex(table.getRows(), row, XWPFTableRow.class, XWPFTableRow::getCtRow);
      int col = uniqueIndex(row.getTableCells(), poi, XWPFTableCell.class, XWPFTableCell::getCTTc);
      var tbl = table.getCTTbl();
      var tr = row.getCtRow();
      var tc = poi.getCTTc();
      // raw() 插入兄弟节点不会刷新 POI 的位置列表。比较实际节点身份，不能只比文字。
      if (rowIndex >= tbl.sizeOfTrArray()
          || tbl.getTrArray(rowIndex) != tr
          || col >= tr.sizeOfTcArray()
          || tr.getTcArray(col) != tc) {
        throw mismatch();
      }
      checkTable(table);
      if (poi.getXWPFDocument() != table.getBody().getXWPFDocument()) {
        throw mismatch();
      }
      if (tc.sizeOfPArray() == 0 && poi.getParagraphs().isEmpty()) {
        return null;
      }
      if (tc.sizeOfPArray() == 0 || poi.getParagraphs().isEmpty()) {
        throw mismatch();
      }
      var first = poi.getParagraphs().get(0);
      if (first.getBody() != poi
          || first.getDocument() != poi.getXWPFDocument()
          || tc.getPArray(0) != first.getCTP()
          || uniqueIndex(poi.getParagraphs(), first, XWPFParagraph.class, XWPFParagraph::getCTP)
              != 0
          || uniqueIndex(poi.getBodyElements(), first, XWPFParagraph.class, XWPFParagraph::getCTP)
              != 0) {
        throw mismatch();
      }
      return cell.paragraph(0);
    } catch (XmlValueDisconnectedException e) {
      var failure = mismatch();
      failure.initCause(e);
      throw failure;
    }
  }

  private static Paragraph checkedFirstParagraph(Cell cell) {
    Paragraph p = firstParagraph(cell);
    Node root = cell.raw().getCTTc().getDomNode();
    // POI 的段落列表会跳过嵌套表格、内容控件等块，不能直接把列表第一项当作首段。
    for (Node child = root.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (child.getNodeType() != Node.ELEMENT_NODE || isWord(child, "tcPr")) {
        continue;
      }
      if (!isWord(child, "p")) {
        throw new UnsupportedFeatureException("单元格首个内容块不是普通段落：" + child.getNodeName());
      }
      break;
    }
    PlainTextStructures.validateCellContext(p == null ? root : p.raw().getCTP().getDomNode());
    if (p == null) {
      return null;
    }
    if (p.raw().getCTP().sizeOfHyperlinkArray() > 0) {
      throw new UnsupportedFeatureException("单元格首段含超链接，无法安全改写");
    }
    checkRunViews(p.raw());
    String text = ParagraphTextSnapshots.read(p);
    if (!text.equals(p.text())) {
      throw mismatch();
    }
    if (text.isEmpty()) {
      // 仅有域、图片或批注等零宽结构的段落也可能读到空串。
      PlainTextStructures.validateRemovable(p);
    } else {
      p.validateTextRange(0, text.length());
      checkWholeComments(p.raw());
    }
    return p;
  }

  /** 即使文字相同也可能发生重排。核对两份 POI 缓存和 XML 顺序，允许新写入的纯批注引用尚未进入缓存。 */
  private static void checkRunViews(XWPFParagraph p) {
    var runs = p.getRuns();
    var inline = p.getIRuns();
    int index = 0;
    for (CTR ctr : p.getCTP().getRList()) {
      PlainTextStructures.validateCellRun(ctr);
      if (index < runs.size() && runs.get(index).getCTR() == ctr) {
        if (index >= inline.size() || inline.get(index) != runs.get(index)) {
          throw mismatch();
        }
        index++;
      } else if (!ParagraphTextRanges.isPureCommentReferenceRun(ctr)) {
        throw mismatch();
      }
    }
    if (index != runs.size() || index != inline.size()) {
      throw mismatch();
    }
  }

  private static UnsupportedFeatureException mismatch() {
    return new UnsupportedFeatureException("单元格位置或首段 XML 与活视图不一致，请核对文档后重读");
  }

  // 仅检查范围内部的标记还不够。落在同一端的空批注也不能扩展为整段批注。
  private static void checkWholeComments(XWPFParagraph p) {
    Set<String> ids = new LinkedHashSet<>();
    boolean seenText = false;
    boolean seenEnd = false;
    Node paragraph = p.getCTP().getDomNode();
    for (Node n = paragraph.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (isWord(n, "commentRangeStart")) {
        if (seenText) {
          throw new UnsupportedFeatureException("单元格首段含未覆盖整段的批注起点");
        }
        ids.add(commentId(n));
      } else if (isWord(n, "commentRangeEnd")) {
        seenEnd = true;
        ids.add(commentId(n));
      } else if (isWord(n, "r")) {
        for (Node part = n.getFirstChild(); part != null; part = part.getNextSibling()) {
          if (isWord(part, "commentReference")) {
            ids.add(commentId(part));
          } else if (isWord(part, "t") && part.hasChildNodes()) {
            if (seenEnd) {
              throw new UnsupportedFeatureException("单元格首段含未覆盖整段的批注终点");
            }
            seenText = true;
          }
        }
      }
    }
    for (String id : ids) {
      try {
        CommentNodes.validateAnchorInParagraph(p, id);
      } catch (NoSuchElementException e) {
        var failure = new UnsupportedFeatureException("单元格首段缺少批注条目 " + id);
        failure.initCause(e);
        throw failure;
      }
    }
  }

  private static boolean isWord(Node node, String name) {
    return W.equals(node.getNamespaceURI()) && name.equals(node.getLocalName());
  }

  private static String commentId(Node node) {
    String id = ((Element) node).getAttributeNS(W, "id");
    if (id == null || id.isBlank()) {
      throw new UnsupportedFeatureException("单元格首段的批注标记缺少 ID");
    }
    return id;
  }
}
