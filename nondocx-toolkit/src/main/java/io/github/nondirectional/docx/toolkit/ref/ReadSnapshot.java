package io.github.nondirectional.docx.toolkit.ref;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 一次成功 {@code read_document} 签发的只读定位快照。
 *
 * <p>快照绑定逻辑句柄 {@code docId}、当时的会话代次 {@code generation}、文档底层对象身份（{@code document.raw()}）与本次读取标识
 * {@code viewId}。段落/表格的 key 是完整锚点 token（如 {@code p1@7cd41a036b29e50f}，不含注释定界符）。
 * 所有集合在构造时复制为不可变副本，发布后只读；不持有打开的游标或源 Markdown 文本。
 *
 * <p>对象身份一律以 {@code raw()} 返回值用 {@code ==} 比较，禁止按文本、{@code equals} 或哈希值猜测目标。
 */
public final class ReadSnapshot {

  private final String docId;
  private final long generation;
  private final Object documentIdentity;
  private final String viewId;
  private final Map<String, ParagraphAnchor> paragraphs;
  private final Map<String, TableAnchor> tables;

  /**
   * 构造只读快照。
   *
   * @param docId 文档句柄（不能为空）
   * @param generation 签发时的会话代次
   * @param documentIdentity 文档底层对象身份，即 {@code document.raw()}（不能为空）
   * @param viewId 16 位小写十六进制读取标识（不能为空）
   * @param paragraphs 完整段落 token → 段落锚点（不能为空）
   * @param tables 完整表格 token → 表格锚点（不能为空）
   */
  public ReadSnapshot(
      String docId,
      long generation,
      Object documentIdentity,
      String viewId,
      Map<String, ParagraphAnchor> paragraphs,
      Map<String, TableAnchor> tables) {
    this.docId = Objects.requireNonNull(docId, "docId 不能为空");
    this.generation = generation;
    this.documentIdentity = Objects.requireNonNull(documentIdentity, "documentIdentity 不能为空");
    this.viewId = Objects.requireNonNull(viewId, "viewId 不能为空");
    this.paragraphs =
        Collections.unmodifiableMap(
            new LinkedHashMap<>(Objects.requireNonNull(paragraphs, "paragraphs 不能为空")));
    this.tables =
        Collections.unmodifiableMap(
            new LinkedHashMap<>(Objects.requireNonNull(tables, "tables 不能为空")));
  }

  /** 文档句柄。 */
  public String docId() {
    return docId;
  }

  /** 签发时的会话代次。 */
  public long generation() {
    return generation;
  }

  /** 签发时的文档底层对象身份（仅用于与当前 {@code document.raw()} 做 {@code ==} 比较）。 */
  public Object documentIdentity() {
    return documentIdentity;
  }

  /** 16 位小写十六进制读取标识。 */
  public String viewId() {
    return viewId;
  }

  /** 完整已输出段落 token → 段落锚点的不可变映射。 */
  public Map<String, ParagraphAnchor> paragraphs() {
    return paragraphs;
  }

  /** 完整已输出表尾 token → 表格锚点的不可变映射。 */
  public Map<String, TableAnchor> tables() {
    return tables;
  }

  /** 按完整段落 token 精确查询（不截断、不补全、不去两端空白以外的猜测回退）；未签发返回 {@code null}。 */
  public ParagraphAnchor paragraph(String fullAnchor) {
    return fullAnchor == null ? null : paragraphs.get(fullAnchor);
  }

  /** 按完整表格 token 精确查询；未签发返回 {@code null}。 */
  public TableAnchor table(String fullAnchor) {
    return fullAnchor == null ? null : tables.get(fullAnchor);
  }

  /** 已签发段落的位置与 POI 对象身份。 */
  public static final class ParagraphAnchor {

    private final int index;
    private final Object raw;

    /**
     * @param index 签发时正文建模段序号（与 {@code bodyElements()} 过滤 {@code Paragraph} 的序号一致）
     * @param raw 签发时 {@code paragraph.raw()} 的底层对象引用
     */
    public ParagraphAnchor(int index, Object raw) {
      this.index = index;
      this.raw = Objects.requireNonNull(raw, "段落 raw 身份不能为空");
    }

    /** 签发时的正文段落序号。 */
    public int index() {
      return index;
    }

    /** 签发时的底层对象引用；仅用于 {@code ==} 身份比较，修改它会直接改动文档。 */
    public Object raw() {
      return raw;
    }
  }

  /** 已签发表格的位置、行列规模与投影可写真实格身份。 */
  public static final class TableAnchor {

    private final int index;
    private final Object raw;
    private final int rowCount;
    private final List<Integer> rowCellCounts;
    private final List<List<Object>> writableCells;

    /**
     * 构造表格锚点。
     *
     * <p>{@code writableCells} 按行组织：第 {@code r} 个内层列表长度必须等于第 {@code r} 行真实格数； 其中投影实际存在的真实格位置存
     * {@code cell.raw()}，补白格及未投影的额外列位置存 {@code null}（空表标记无投影格时全部位置为 {@code null}）。
     *
     * @param index 签发时正文建模表序号
     * @param raw 签发时 {@code table.raw()} 的底层对象引用
     * @param rowCount 读取时表格真实行数
     * @param rowCellCounts 读取时各行真实格数
     * @param writableCells 各行投影可写真实格身份矩阵
     */
    public TableAnchor(
        int index,
        Object raw,
        int rowCount,
        List<Integer> rowCellCounts,
        List<List<Object>> writableCells) {
      this.index = index;
      this.raw = Objects.requireNonNull(raw, "表格 raw 身份不能为空");
      if (rowCount < 0 || rowCellCounts.size() != rowCount || writableCells.size() != rowCount) {
        throw new IllegalArgumentException("表格行数与行列身份信息不一致");
      }
      this.rowCount = rowCount;
      List<Integer> counts = new ArrayList<>(rowCount);
      List<List<Object>> cellsCopy = new ArrayList<>(rowCount);
      for (int r = 0; r < rowCount; r++) {
        int realCols = rowCellCounts.get(r);
        List<Object> rowCells = writableCells.get(r);
        if (realCols < 0 || rowCells.size() != realCols) {
          throw new IllegalArgumentException("第 " + r + " 行真实格数与可写格列表长度不一致");
        }
        counts.add(realCols);
        cellsCopy.add(Collections.unmodifiableList(new ArrayList<>(rowCells)));
      }
      this.rowCellCounts = Collections.unmodifiableList(counts);
      this.writableCells = Collections.unmodifiableList(cellsCopy);
    }

    /** 签发时的正文表格序号。 */
    public int index() {
      return index;
    }

    /** 签发时的底层表格对象引用；仅用于 {@code ==} 身份比较，修改它会直接改动文档。 */
    public Object raw() {
      return raw;
    }

    /** 读取时的真实行数。 */
    public int rowCount() {
      return rowCount;
    }

    /** 读取时各行真实格数的不可变列表。 */
    public List<Integer> rowCellCounts() {
      return rowCellCounts;
    }

    /**
     * 查询投影中实际存在的可写真实格身份。
     *
     * @param row 行号（从 0 起）
     * @param col 列号（从 0 起）
     * @return 该格读取时的 {@code cell.raw()}；越界、补白格、未投影额外列或未投影格均返回 {@code null}
     */
    public Object cellRaw(int row, int col) {
      if (row < 0 || row >= rowCount) {
        return null;
      }
      List<Object> rowCells = writableCells.get(row);
      if (col < 0 || col >= rowCells.size()) {
        return null;
      }
      return rowCells.get(col);
    }
  }
}
