package io.github.nondirectional.docx.toolkit.compiler;

import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.table.Table;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.toolkit.compiler.PatchEngine.PatchException;
import io.github.nondirectional.docx.toolkit.ref.ReadSnapshot;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** 单批补丁的目标索引。按正文顺序分别编号段落和表格，保留批前的活对象，避免前序插入或删除改变后续操作的目标。 严格模式还须核对读取时签发的锚点与底层对象身份。 */
final class PatchTargets {

  private static final Pattern FULL_ANCHOR_PATTERN =
      Pattern.compile("[pt](0|[1-9][0-9]*)@[0-9a-f]{16}");

  private final Document doc;
  private final boolean strict;
  private final ReadSnapshot readSnapshot;
  private final long currentGeneration;
  private final Map<String, Paragraph> paragraphs = new HashMap<>();
  private final Map<String, Table> tables = new HashMap<>();

  static PatchTargets positional(Document doc) {
    return new PatchTargets(doc, false, null, 0L);
  }

  // 严格入口允许尚无读取快照，不能据此回退到短位置模式。
  static PatchTargets strict(Document doc, ReadSnapshot readSnapshot, long currentGeneration) {
    return new PatchTargets(doc, true, readSnapshot, currentGeneration);
  }

  boolean isStrict() {
    return strict;
  }

  private PatchTargets(
      Document doc, boolean strict, ReadSnapshot readSnapshot, long currentGeneration) {
    this.doc = doc;
    this.strict = strict;
    this.readSnapshot = readSnapshot;
    this.currentGeneration = currentGeneration;
    int p = 0;
    int t = 0;
    for (var element : doc.bodyElements()) {
      if (element instanceof Paragraph) {
        paragraphs.put("p" + p++, (Paragraph) element);
      } else if (element instanceof Table) {
        tables.put("t" + t++, (Table) element);
      }
    }
  }

  Paragraph requireParagraph(String anchor, int index) {
    if (strict) {
      return requireStrictParagraph(anchor, index);
    }
    Paragraph paragraph = anchor == null ? null : paragraphs.get(anchor);
    if (paragraph == null) {
      throw new PatchException(
          "op["
              + index
              + "] 段落锚点 "
              + anchor
              + " 不存在（read_document 后再引用，共 "
              + paragraphs.size()
              + " 段）");
    }
    return paragraph;
  }

  Table requireTable(String anchor, int index) {
    if (strict) {
      return requireStrictTable(anchor, index);
    }
    Table table = anchor == null ? null : tables.get(anchor);
    if (table == null) {
      throw new PatchException(
          "op[" + index + "] 表格锚点 " + anchor + " 不存在（共 " + tables.size() + " 个表格）");
    }
    return table;
  }

  private Paragraph requireStrictParagraph(String anchor, int index) {
    String token = anchor == null ? null : anchor.trim();
    ReadSnapshot rs = checkStrictAnchor(token, index, 'p');
    ReadSnapshot.ParagraphAnchor entry = rs.paragraph(token);
    if (entry == null) {
      throw new PatchException(
          ToolResultCode.INVALID_REF,
          "op["
              + index
              + "] 锚点 "
              + token
              + " 未在本次 read_document 视图中完整展示（可能被截断或未签发），"
              + "请复制完整已展示锚点，必要时调大 max_chars 重新 read_document");
    }
    Paragraph paragraph = paragraphs.get("p" + entry.index());
    if (paragraph == null || paragraph.raw() != entry.raw()) {
      throw new PatchException(
          ToolResultCode.STALE_REF,
          "op["
              + index
              + "] 锚点 "
              + token
              + " 指向的段落位置或对象在读取后已变化（位置被占用或原对象已移动/删除），"
              + "请重新 read_document 并按内容选择新锚点");
    }
    return paragraph;
  }

  private Table requireStrictTable(String anchor, int index) {
    String token = anchor == null ? null : anchor.trim();
    ReadSnapshot rs = checkStrictAnchor(token, index, 't');
    ReadSnapshot.TableAnchor entry = rs.table(token);
    if (entry == null) {
      throw new PatchException(
          ToolResultCode.INVALID_REF,
          "op["
              + index
              + "] 表格锚点 "
              + token
              + " 未在本次 read_document 视图中完整展示（可能被截断或表格未完整展示），"
              + "请复制完整已展示锚点，必要时调大 max_chars 重新 read_document");
    }
    Table table = tables.get("t" + entry.index());
    if (table == null || table.raw() != entry.raw()) {
      throw new PatchException(
          ToolResultCode.STALE_REF,
          "op["
              + index
              + "] 表格锚点 "
              + token
              + " 指向的表格位置或对象在读取后已变化（原表移动/删除或位置被另一表占用），"
              + "请重新 read_document 并按内容选择新锚点");
    }
    return table;
  }

  /** 严格锚点依次核对缺参（INVALID_ARGUMENT）→ 格式（INVALID_REF）→ 类型（REF_TYPE_MISMATCH）→ 快照归属（STALE_REF）。 */
  private ReadSnapshot checkStrictAnchor(String token, int index, char expectedType) {
    String label = expectedType == 'p' ? "段落" : "表格";
    if (token == null || token.isEmpty()) {
      throw new PatchException(
          ToolResultCode.INVALID_ARGUMENT,
          "op["
              + index
              + "] 缺少必填"
              + label
              + "锚点 anchor，请从 read_document 视图复制完整锚点（如 "
              + (expectedType == 'p' ? "p0@7cd41a036b29e50f" : "t0@7cd41a036b29e50f")
              + "）");
    }
    if (!FULL_ANCHOR_PATTERN.matcher(token).matches()) {
      throw new PatchException(
          ToolResultCode.INVALID_REF,
          "op["
              + index
              + "] 锚点 \""
              + token
              + "\" 格式非法，不是完整锚点（语法 [pt](0|[1-9][0-9]*)@[0-9a-f]{16}）；"
              + "请从 read_document 视图复制完整 token（如 p0@7cd41a036b29e50f），截断时调大 max_chars 重读");
    }
    if (token.charAt(0) != expectedType) {
      throw new PatchException(
          ToolResultCode.REF_TYPE_MISMATCH,
          "op["
              + index
              + "] 锚点 "
              + token
              + " 是"
              + (token.charAt(0) == 't' ? "表格" : "段落")
              + "锚点，当前操作需要"
              + label
              + "锚点；请从 read_document 复制对应类型的完整锚点");
    }
    ReadSnapshot rs = readSnapshot;
    if (rs == null
        || rs.documentIdentity() != doc.raw()
        || rs.generation() != currentGeneration
        || !token.substring(token.indexOf('@') + 1).equals(rs.viewId())) {
      throw new PatchException(
          ToolResultCode.STALE_REF,
          "op["
              + index
              + "] 锚点 "
              + token
              + " 已失效或不属于当前句柄本次读取（未读、旧读、跨句柄或正式写入/换文档后失效），"
              + "请重新 read_document 并按内容选择新锚点");
    }
    return rs;
  }

  /** 严格模式 table.set_cell 读时坐标、投影可写性、批前当前格身份三重核对。 */
  void checkStrictTableCell(Table table, String anchor, int row, int col, int index) {
    ReadSnapshot.TableAnchor entry = readSnapshot.table(anchor);
    if (entry == null) {
      throw new PatchException(
          ToolResultCode.STALE_REF,
          "op[" + index + "] 表格锚点 " + anchor + " 无有效表格记录，请重新 read_document 并按内容选择新锚点");
    }
    if (row < 0 || row >= entry.rowCount() || col < 0 || col >= entry.rowCellCounts().get(row)) {
      throw new PatchException(
          ToolResultCode.INVALID_ARGUMENT,
          "op["
              + index
              + "] "
              + anchor
              + " 单元格坐标 ("
              + row
              + ","
              + col
              + ") 在读取时已越界（读取时共 "
              + entry.rowCount()
              + " 行，各行真实格数 "
              + entry.rowCellCounts()
              + "）");
    }
    Object expectedRaw = entry.cellRaw(row, col);
    if (expectedRaw == null) {
      throw new PatchException(
          ToolResultCode.INVALID_ARGUMENT,
          "op["
              + index
              + "] "
              + anchor
              + " 的单元格 ("
              + row
              + ","
              + col
              + ") 未在 read_document 视图中完整投影（补白格或未投影额外列），不可写");
    }
    if (row >= table.rows().size()
        || col >= table.rows().get(row).cells().size()
        || table.rows().get(row).cells().get(col).raw() != expectedRaw) {
      throw new PatchException(
          ToolResultCode.STALE_REF,
          "op["
              + index
              + "] 表格锚点 "
              + anchor
              + " 的单元格 ("
              + row
              + ","
              + col
              + ") 在读取后已消失或被其他格占用，请重新 read_document 并按内容选择新锚点");
    }
  }
}
