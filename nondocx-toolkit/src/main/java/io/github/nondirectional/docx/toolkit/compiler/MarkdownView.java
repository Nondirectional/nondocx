package io.github.nondirectional.docx.toolkit.compiler;

import io.github.nondirectional.docx.core.api.BodyElement;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.comment.Comment;
import io.github.nondirectional.docx.core.api.style.Alignment;
import io.github.nondirectional.docx.core.api.table.Cell;
import io.github.nondirectional.docx.core.api.table.Row;
import io.github.nondirectional.docx.core.api.table.Table;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.core.api.text.Run;
import io.github.nondirectional.docx.toolkit.ref.ReadSnapshot;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 文档 → Markdown 视图：把正文元素按顺序投影成带短 ID 的 Markdown 文本。
 *
 * <p>它是「文档 IR + 编译器」路线的读侧：{@code read_document} 工具用它把整份文档压缩成 一段 LLM 友好的文本——标题层级、粗斜体、下划线（{@code
 * <u>…</u>}）、列表、表格都保留，每个段落/表格带 {@code <!-- pN -->}/{@code <!-- tN -->} 短 ID 锚点。短 ID 按当前文档顺序编号 （p 序号
 * = 正文段落序，t 序号 = 表格序），<b>文档结构变化后需重新读取</b>——spike 阶段 没有跨版本锚点承诺。
 *
 * <p>与 {@code DocumentViewService} 的分工：视图服务输出结构化 DTO（stats/outline/…）， 本类输出<b>可 round-trip 的
 * Markdown</b>——模型读到什么，就能照着写什么给 {@code create_document}。两者共享「只读、不改文档」的边界。
 *
 * <p>已知取舍（v1）：超链接/图片折叠为其文本；表格单元格输出纯文本；正文之外的容器只有页眉/页脚以元数据注释行进视图 （{@code <!-- 页眉: … -->}/{@code <!--
 * 页脚: … -->}，页眉行在页脚行之前——与页面物理顺序一致；写入后供模型核对），表格内段落不在本视图内。批注以整行元数据注释紧跟被评段落（{@code <!-- 批注 pN #id
 * 回复#父id [作者]: 内容 -->}，v6——{@code #id} 是 {@code comment.reply} 的寻址键，{@code 回复#父id} 只在回复批注上出现；
 * 标题段落同样输出，无 id 的旧格式已废弃）。修订以文档尾整行元数据注释呈现（{@code <!-- 修订#N: TYPE author=… … -->}，v5——tracked 修订族与
 * tracked.set_style 写入后的读侧证据，无修订零输出）。
 */
public final class MarkdownView {

  /** 默认输出上限（字符）；超过按行边界截断。 */
  public static final int DEFAULT_MAX_CHARS = 6000;

  /** 修订元数据片段截断上限（字符），超长以「…」结尾。 */
  private static final int REVISION_SNIPPET_MAX = 20;

  private static final SecureRandom RANDOM = new SecureRandom();

  private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

  private MarkdownView() {}

  /** 渲染结果：Markdown 文本 + 是否截断 + 段落/表格总数；严格视图另附读取快照。 */
  public static final class Rendered {

    private final String markdown;
    private final boolean truncated;
    private final int paragraphs;
    private final int tables;
    private final ReadSnapshot snapshot;

    /** 构造旧位置编号视图的渲染结果（不带读取快照，{@link #snapshot()} 为 {@code null}）。 */
    public Rendered(String markdown, boolean truncated, int paragraphs, int tables) {
      this(markdown, truncated, paragraphs, tables, null);
    }

    /** 构造渲染结果，可同时携带严格视图签发的读取快照。 */
    public Rendered(
        String markdown, boolean truncated, int paragraphs, int tables, ReadSnapshot snapshot) {
      this.markdown = markdown;
      this.truncated = truncated;
      this.paragraphs = paragraphs;
      this.tables = tables;
      this.snapshot = snapshot;
    }

    public String markdown() {
      return markdown;
    }

    public boolean truncated() {
      return truncated;
    }

    public int paragraphs() {
      return paragraphs;
    }

    public int tables() {
      return tables;
    }

    /** 严格视图签发的读取快照；旧 {@link #render(Document, int)} 产出为 {@code null}。 */
    public ReadSnapshot snapshot() {
      return snapshot;
    }
  }

  /**
   * 投影整份文档正文。
   *
   * @param doc 活文档（只读遍历，不修改）
   * @param maxChars 输出上限；{@code <=0} 用 {@link #DEFAULT_MAX_CHARS}
   */
  public static Rendered render(Document doc, int maxChars) {
    int limit = maxChars <= 0 ? DEFAULT_MAX_CHARS : maxChars;
    StringBuilder sb = new StringBuilder();
    int paragraphSeq = 0;
    int tableSeq = 0;
    for (BodyElement element : doc.bodyElements()) {
      if (element instanceof Paragraph) {
        renderParagraph(sb, (Paragraph) element, paragraphSeq++);
      } else if (element instanceof Table) {
        renderTable(sb, (Table) element, tableSeq++);
      }
      if (sb.length() > limit) {
        return truncate(sb, limit, paragraphSeq, tableSeq);
      }
    }
    // 页眉元数据行：在页脚行之前输出（与页面物理顺序一致，页眉在上）——header.set_text 写入后
    // 模型能读到页眉文本核对。读侧用 header() 只读入口（null=不存在，绝不因读视图创建页眉 part）；
    // 注释形态，round-trip 时被解析器当元数据剥掉，不产生脏块。格式与页脚行同族。
    io.github.nondirectional.docx.core.api.header.Header header = doc.header();
    if (header != null) {
      String headerText = header.text();
      if (headerText != null && !headerText.isBlank()) {
        sb.append("<!-- 页眉: ").append(headerText.trim().replace("\n", " / ")).append(" -->\n");
      }
    }
    // 页脚元数据（v2）：正文外容器里只有页脚进视图——页码写入后模型能读到「第 1 页」核对；
    // 注释形态，round-trip 时被解析器当元数据剥掉，不产生脏块。
    io.github.nondirectional.docx.core.api.header.Footer footer = doc.footer();
    if (footer != null) {
      String footerText = footer.text();
      if (footerText != null && !footerText.isBlank()) {
        sb.append("<!-- 页脚: ").append(footerText.trim().replace("\n", " / ")).append(" -->\n");
      }
    }
    // 修订元数据行（v5）：文档级修订概览，每条一行整行注释——tracked 修订族与 tracked.set_style 写入后
    // 模型/复审核对「改了什么、作者是谁、格式变更方向」的读侧证据（写读同批，§6.6/§6.13 教训：
    // 只有写侧没有读侧观测，复审会把已正确的文档误报「未达成」）。无修订零输出（零噪声）。
    appendRevisionLines(sb, doc);
    return new Rendered(sb.toString(), false, paragraphSeq, tableSeq);
  }

  /**
   * 严格视图：为每次读取生成独立 16 位十六进制 {@code viewId}，段尾与表尾标记写作 {@code <!-- pN@viewId -->}/{@code <!--
   * tN@viewId -->}，批注行复述完整段锚点。
   *
   * <p>与旧 {@link #render(Document, int)} 不同，本入口先把正文、页眉、页脚与修订行<b>全部渲染完</b>再统一按 {@code maxChars}
   * 预算截断， 并且只在追加真实标记时当场登记其注释区间与目标 POI 对象身份（绝不用正则从最终字符串反推可写锚点，正文里的伪造标记不会被签发）。
   * 截断点若落在代理对中间或已登记标记注释内部，会退到 代理对边界或标记所在行首；最终只把结束偏移不超过切点的完整标记放进 {@link
   * ReadSnapshot}（表只展示部分行而无表尾时不登记该表）。
   *
   * @param doc 活文档（只读遍历，不修改）
   * @param maxChars 输出上限；{@code <=0} 用 {@link #DEFAULT_MAX_CHARS}
   * @param docId 文档句柄
   * @param generation 当前会话代次
   */
  public static Rendered renderForEdit(Document doc, int maxChars, String docId, long generation) {
    String viewId = newViewId();
    StringBuilder sb = new StringBuilder();
    List<StrictMark> paragraphMarks = new ArrayList<>();
    List<StrictMark> tableMarks = new ArrayList<>();
    int paragraphSeq = 0;
    int tableSeq = 0;
    for (BodyElement element : doc.bodyElements()) {
      if (element instanceof Paragraph) {
        renderStrictParagraph(sb, (Paragraph) element, paragraphSeq++, viewId, paragraphMarks);
      } else if (element instanceof Table) {
        renderStrictTable(sb, (Table) element, tableSeq++, viewId, tableMarks);
      }
    }
    // 元数据区与旧视图保持同一格式与顺序：页眉在页脚前、修订在最后，全部追加后再统一做预算截断。
    io.github.nondirectional.docx.core.api.header.Header header = doc.header();
    if (header != null) {
      String headerText = header.text();
      if (headerText != null && !headerText.isBlank()) {
        sb.append("<!-- 页眉: ").append(headerText.trim().replace("\n", " / ")).append(" -->\n");
      }
    }
    io.github.nondirectional.docx.core.api.header.Footer footer = doc.footer();
    if (footer != null) {
      String footerText = footer.text();
      if (footerText != null && !footerText.isBlank()) {
        sb.append("<!-- 页脚: ").append(footerText.trim().replace("\n", " / ")).append(" -->\n");
      }
    }
    appendRevisionLines(sb, doc);

    int limit = maxChars <= 0 ? DEFAULT_MAX_CHARS : maxChars;
    boolean truncated = sb.length() > limit;
    int cut = sb.length();
    if (truncated) {
      cut = sb.lastIndexOf("\n", limit);
      if (cut <= 0) {
        cut = limit;
      }
      cut = adjustCutOutsideTokens(sb, cut, paragraphMarks, tableMarks);
    }

    Map<String, ReadSnapshot.ParagraphAnchor> publishedParagraphs = new java.util.LinkedHashMap<>();
    for (StrictMark mark : paragraphMarks) {
      if (mark.end <= cut) {
        publishedParagraphs.put(mark.token, new ReadSnapshot.ParagraphAnchor(mark.index, mark.raw));
      }
    }
    Map<String, ReadSnapshot.TableAnchor> publishedTables = new java.util.LinkedHashMap<>();
    for (StrictMark mark : tableMarks) {
      if (mark.end <= cut) {
        publishedTables.put(
            mark.token,
            new ReadSnapshot.TableAnchor(
                mark.index, mark.raw, mark.rowCount, mark.rowCellCounts, mark.writableCells));
      }
    }
    String markdown = truncated ? sb.substring(0, cut) + "\n<!-- 已截断 -->\n" : sb.toString();
    ReadSnapshot snapshot =
        new ReadSnapshot(
            docId, generation, doc.raw(), viewId, publishedParagraphs, publishedTables);
    return new Rendered(markdown, truncated, paragraphSeq, tableSeq, snapshot);
  }

  /** 生成 8 字节随机数编码的 16 位小写十六进制读取标识。 */
  private static String newViewId() {
    byte[] bytes = new byte[8];
    RANDOM.nextBytes(bytes);
    StringBuilder out = new StringBuilder(16);
    for (byte b : bytes) {
      out.append(HEX_CHARS[(b >> 4) & 0x0f]).append(HEX_CHARS[b & 0x0f]);
    }
    return out.toString();
  }

  /** 把截断点调整到不切开代理对、也不落在任一已登记真标记注释内部。 */
  private static int adjustCutOutsideTokens(
      StringBuilder sb, int initialCut, List<StrictMark> pMarks, List<StrictMark> tMarks) {
    int cut = avoidHalfSurrogate(sb, initialCut);
    boolean moved = true;
    while (moved) {
      moved = false;
      int tokenStart = insideTokenStart(pMarks, cut);
      if (tokenStart < 0) {
        tokenStart = insideTokenStart(tMarks, cut);
      }
      if (tokenStart >= 0) {
        int prevNewline = sb.lastIndexOf("\n", tokenStart);
        cut = avoidHalfSurrogate(sb, prevNewline < 0 ? 0 : prevNewline + 1);
        moved = true;
      }
    }
    return cut;
  }

  /** 若切点恰在高代理项与低代理项之间，向前退一格避免半个代理对。 */
  private static int avoidHalfSurrogate(StringBuilder sb, int rawCut) {
    int cut = Math.max(0, Math.min(rawCut, sb.length()));
    if (cut > 0
        && cut < sb.length()
        && Character.isHighSurrogate(sb.charAt(cut - 1))
        && Character.isLowSurrogate(sb.charAt(cut))) {
      cut--;
    }
    return cut;
  }

  /** 返回 {@code cut} 严格落在内部区间的标记注释起点；不在任何标记内部返回 {@code -1}。 */
  private static int insideTokenStart(List<StrictMark> marks, int cut) {
    for (StrictMark mark : marks) {
      if (mark.start < cut && cut < mark.end) {
        return mark.start;
      }
    }
    return -1;
  }

  /** 严格视图段落渲染：段尾登记完整注释区间与段落身份，批注行只复述 token 不另行登记。 */
  private static void renderStrictParagraph(
      StringBuilder sb, Paragraph paragraph, int seq, String viewId, List<StrictMark> marks) {
    String token = "p" + seq + "@" + viewId;
    Alignment alignment = paragraph.alignment();
    String attr =
        alignment != null && alignment != Alignment.LEFT
            ? " {align=" + attrName(alignment) + "}"
            : "";
    String marker = listMarker(paragraph);
    if (paragraph.heading() != null) {
      String hashes = "#".repeat(Math.max(1, Math.min(paragraph.heading().ordinal() + 1, 6)));
      sb.append(hashes).append(' ').append(escapeText(paragraph.text())).append(attr).append(' ');
    } else {
      String body = renderRuns(paragraph);
      if (marker.isEmpty()) {
        sb.append(body.isEmpty() ? "" : body).append(attr).append(' ');
      } else {
        // 与旧 render 列表分支一致：marker + body 后内联行尾锚点（MarkdownParser 列表分支已剥行尾注释）
        sb.append(marker).append(body).append(' ');
      }
    }
    appendStrictParagraphToken(sb, token, seq, paragraph, marks);
    appendStrictCommentLines(sb, paragraph, token);
  }

  private static void appendStrictParagraphToken(
      StringBuilder sb, String token, int seq, Paragraph paragraph, List<StrictMark> marks) {
    int start = sb.length();
    sb.append("<!-- ").append(token).append(" -->");
    int end = sb.length();
    sb.append('\n');
    marks.add(new StrictMark(token, start, end, seq, paragraph.raw(), -1, List.of(), List.of()));
  }

  private static void appendStrictCommentLines(
      StringBuilder sb, Paragraph paragraph, String token) {

    for (Comment c : paragraph.comments()) {
      sb.append("<!-- 批注 ").append(token).append(" #").append(c.id());
      if (c.parentId().isPresent()) {
        sb.append(" 回复#").append(c.parentId().get());
      }
      sb.append(" [")
          .append(c.author())
          .append("]: ")
          .append(escapeText(c.text()))
          .append(" -->\n");
    }
  }

  /** 严格视图表格渲染：记录读取时行列规模与投影可写真实格身份，完整表尾注释（或空表注释）登记偏移。 */
  private static void renderStrictTable(
      StringBuilder sb, Table table, int seq, String viewId, List<StrictMark> marks) {
    String token = "t" + seq + "@" + viewId;
    List<Row> rows = table.rows();
    int rowCount = rows.size();
    int columnCount = rowCount == 0 ? 0 : rows.get(0).cells().size();
    List<Integer> rowCellCounts = new ArrayList<>(rowCount);
    List<List<Object>> writableCells = new ArrayList<>(rowCount);
    for (int r = 0; r < rowCount; r++) {
      List<Cell> cells = rows.get(r).cells();
      rowCellCounts.add(cells.size());
      List<Object> rowWritable = new ArrayList<>(cells.size());
      for (int c = 0; c < cells.size(); c++) {
        // 只有网格实际投影（columnCount>0 且 c<columnCount）的真实格才可写；补白与额外列不可写。
        rowWritable.add(columnCount > 0 && c < columnCount ? cells.get(c).raw() : null);
      }
      writableCells.add(rowWritable);
    }

    if (columnCount == 0) {
      int start = sb.length();
      sb.append("<!-- ").append(token).append(" 空表格 -->");
      int end = sb.length();
      sb.append('\n');
      marks.add(
          new StrictMark(
              token, start, end, seq, table.raw(), rowCount, rowCellCounts, writableCells));
      return;
    }

    for (int r = 0; r < rowCount; r++) {
      Row row = rows.get(r);
      sb.append('|');
      for (int c = 0; c < columnCount; c++) {
        String text = c < row.cells().size() ? row.cells().get(c).text() : "";
        sb.append(' ').append(escapeCell(text)).append(" |");
      }
      sb.append('\n');
      if (r == 0) {
        sb.append('|');
        for (int c = 0; c < columnCount; c++) {
          sb.append("---|");
        }
        sb.append('\n');
      }
    }
    int start = sb.length();
    sb.append("<!-- ").append(token).append(" -->");
    int end = sb.length();
    sb.append('\n');
    marks.add(
        new StrictMark(
            token, start, end, seq, table.raw(), rowCount, rowCellCounts, writableCells));
  }

  /** 严格视图已登记真标记的注释区间与目标身份信息（仅构造期临时使用，不放进 ReadSnapshot）。 */
  private static final class StrictMark {
    private final String token;
    private final int start;
    private final int end;
    private final int index;
    private final Object raw;
    private final int rowCount;
    private final List<Integer> rowCellCounts;
    private final List<List<Object>> writableCells;

    private StrictMark(
        String token,
        int start,
        int end,
        int index,
        Object raw,
        int rowCount,
        List<Integer> rowCellCounts,
        List<List<Object>> writableCells) {
      this.token = token;
      this.start = start;
      this.end = end;
      this.index = index;
      this.raw = raw;
      this.rowCount = rowCount;
      this.rowCellCounts = rowCellCounts;
      this.writableCells = writableCells;
    }
  }

  /**
   * 追加文档级修订元数据行：条数行 + 每条一行（{@code <!-- 修订#N: TYPE author=… … -->}）。 TEXT/移动类给文本片段「…」，PROPERTY
   * 类给新旧属性摘要（{@code 属性=RUN_PROPERTIES 新[b] 旧[]}），CELL 类只给 type+author。 无修订零输出；整行注释在 round-trip
   * 时被解析器跳过，不产生脏块。{@code trackedChanges()} 走 CT 树遍历，live 语义可读（rPrChange 不依赖 reopen）。
   */
  private static void appendRevisionLines(StringBuilder sb, Document doc) {
    java.util.List<io.github.nondirectional.docx.core.api.track.TrackedChange> changes;
    try {
      changes = doc.trackedChanges().list();
    } catch (RuntimeException e) {
      return; // 修订枚举失败只丢观测行，不拖垮整个读视图
    }
    if (changes.isEmpty()) {
      return;
    }
    sb.append("<!-- 修订 ").append(changes.size()).append(" 条 -->\n");
    for (int i = 0; i < changes.size(); i++) {
      io.github.nondirectional.docx.core.api.track.TrackedChange change = changes.get(i);
      sb.append("<!-- 修订#")
          .append(i)
          .append(": ")
          .append(change.type())
          .append(" author=")
          .append(change.author());
      io.github.nondirectional.docx.core.api.track.ChangeDetails details = change.details();
      if (details instanceof io.github.nondirectional.docx.core.api.track.TextChangeDetails) {
        sb.append(" 「")
            .append(
                shorten(
                    escapeText(
                        ((io.github.nondirectional.docx.core.api.track.TextChangeDetails) details)
                            .text())))
            .append("」");
      } else if (details
          instanceof io.github.nondirectional.docx.core.api.track.PropertyChangeDetails) {
        io.github.nondirectional.docx.core.api.track.PropertyChangeDetails property =
            (io.github.nondirectional.docx.core.api.track.PropertyChangeDetails) details;
        sb.append(" 属性=")
            .append(property.kind())
            .append(" 新")
            .append(property.newSummary())
            .append(" 旧")
            .append(property.oldSummary());
      }
      sb.append(" -->\n");
    }
  }

  /** 截断到上限（超长以「…」结尾），供修订片段展示。 */
  private static String shorten(String text) {
    return text.length() <= REVISION_SNIPPET_MAX
        ? text
        : text.substring(0, REVISION_SNIPPET_MAX - 1) + "…";
  }

  private static void renderParagraph(StringBuilder sb, Paragraph paragraph, int seq) {
    String anchor = "<!-- p" + seq + " -->";
    Alignment alignment = paragraph.alignment();
    String attr =
        alignment != null && alignment != Alignment.LEFT
            ? " {align=" + attrName(alignment) + "}"
            : "";
    String marker = listMarker(paragraph);
    if (paragraph.heading() != null) {
      String hashes = "#".repeat(Math.max(1, Math.min(paragraph.heading().ordinal() + 1, 6)));
      sb.append(hashes)
          .append(' ')
          .append(escapeText(paragraph.text()))
          .append(attr)
          .append(' ')
          .append(anchor)
          .append('\n');
    } else {
      String body = renderRuns(paragraph);
      if (marker.isEmpty()) {
        sb.append(body.isEmpty() ? "" : body).append(attr).append(' ').append(anchor).append('\n');
      } else {
        sb.append(marker).append(body).append(' ').append(anchor).append('\n');
      }
    }
    // 批注元数据行（整行注释）在标题/普通段落上统一输出——标题分支早期曾直接 return，
    // 导致挂在标题上的批注（含回复）在 read_document 里完全不可见（观测盲区）。
    appendCommentLines(sb, paragraph, seq);
  }

  /**
   * 追加段落的批注元数据行：每条一行 {@code <!-- 批注 pN #id 回复#父id [作者]: 内容 -->}。
   *
   * <p>{@code #id} 是 {@code comment.reply} 的寻址键（写侧按批注 id 回复，读侧不暴露就无从寻址）；{@code 回复#父id} 只在
   * 回复批注上输出——回复的锚点紧贴父批注的 {@code commentRangeStart}，故父行在前、回复行紧随（同段多条根批注仍可能是
   * LIFO，属既有语义）。整行注释被解析器跳过，round-trip 不产生脏块（与页眉/页脚/修订行同族）。
   */
  private static void appendCommentLines(StringBuilder sb, Paragraph paragraph, int seq) {
    for (io.github.nondirectional.docx.core.api.comment.Comment c : paragraph.comments()) {
      sb.append("<!-- 批注 p").append(seq).append(" #").append(c.id());
      if (c.parentId().isPresent()) {
        sb.append(" 回复#").append(c.parentId().get());
      }
      sb.append(" [")
          .append(c.author())
          .append("]: ")
          .append(escapeText(c.text()))
          .append(" -->\n");
    }
  }

  /**
   * 段落 run → 行内标记文本。
   *
   * <p>下划线在最内层包 {@code <u>…</u>}，粗/斜再包外层（{@code **<u>x</u>**}、{@code *<u>x</u>*}）——与 {@link
   * MarkdownParser} 的递归解析互逆，保证「写 → 读 → 再写」的粗体/斜体/下划线组合可还原。文本先 {@link #escapeText} 再拼标签，标签不会被二次转义。
   */
  private static String renderRuns(Paragraph paragraph) {
    StringBuilder sb = new StringBuilder();
    for (io.github.nondirectional.docx.core.api.InlineElement inline : paragraph.inlineElements()) {
      if (inline instanceof Run) {
        Run run = (Run) inline;
        String text = escapeText(run.text());
        if (!text.isEmpty()) {
          String inner = run.isUnderline() ? "<u>" + text + "</u>" : text;
          if (run.isBold()) {
            sb.append("**").append(inner).append("**");
          } else if (run.isItalic()) {
            sb.append('*').append(inner).append('*');
          } else {
            sb.append(inner);
          }
        }
      }
      // 超链接/图片：无独立 Markdown 表示（v1 取舍），文本经 paragraph.text() 之外不保留。
    }
    if (sb.length() == 0) {
      // 无可渲染 run（空段落或仅超链接/图片）：回退整段纯文本，保证内容不丢。
      return escapeText(paragraph.text());
    }
    return sb.toString();
  }

  private static String listMarker(Paragraph paragraph) {
    if (paragraph.listKind() == null) {
      return "";
    }
    String indent = "  ".repeat(paragraph.listLevel() == null ? 0 : paragraph.listLevel());
    return indent
        + (paragraph.listKind() == io.github.nondirectional.docx.core.api.style.ListKind.NUMBERED
            ? "1. "
            : "- ");
  }

  private static void renderTable(StringBuilder sb, Table table, int seq) {
    int columnCount = table.rows().isEmpty() ? 0 : table.rows().get(0).cells().size();
    if (columnCount == 0) {
      sb.append("<!-- t").append(seq).append(" 空表格 -->\n");
      return;
    }
    for (int r = 0; r < table.rows().size(); r++) {
      var row = table.rows().get(r);
      sb.append('|');
      for (int c = 0; c < columnCount; c++) {
        String text = c < row.cells().size() ? row.cells().get(c).text() : "";
        sb.append(' ').append(escapeCell(text)).append(" |");
      }
      sb.append('\n');
      if (r == 0) {
        sb.append('|');
        for (int c = 0; c < columnCount; c++) {
          sb.append("---|");
        }
        sb.append('\n');
      }
    }
    // 锚点放表格后独立注释行：不放表头行内（会污染最后一列）、不放分隔行（会破坏表格识别）。
    sb.append("<!-- t").append(seq).append(" -->\n");
  }

  private static Rendered truncate(StringBuilder sb, int limit, int paragraphs, int tables) {
    String text = sb.toString();
    int cut = text.lastIndexOf('\n', limit);
    if (cut <= 0) {
      cut = limit;
    }
    return new Rendered(text.substring(0, cut) + "\n<!-- 已截断 -->\n", true, paragraphs, tables);
  }

  private static String escapeText(String text) {
    return text == null ? "" : text.replace("\n", " ");
  }

  private static String escapeCell(String text) {
    return escapeText(text).replace("|", "\\|");
  }

  private static String attrName(Alignment alignment) {
    switch (alignment) {
      case CENTER:
        return "center";
      case RIGHT:
        return "right";
      case JUSTIFY:
        return "both";
      case LEFT:
      default:
        return "left";
    }
  }
}
