package io.github.nondirectional.docx.core.api.text;

import io.github.nondirectional.docx.core.api.BodyElement;
import io.github.nondirectional.docx.core.api.InlineElement;
import io.github.nondirectional.docx.core.api.comment.Comment;
import io.github.nondirectional.docx.core.api.exception.DocxIOException;
import io.github.nondirectional.docx.core.api.exception.DocxOperationException;
import io.github.nondirectional.docx.core.api.exception.UnsupportedFeatureException;
import io.github.nondirectional.docx.core.api.image.Image;
import io.github.nondirectional.docx.core.api.image.ImageType;
import io.github.nondirectional.docx.core.api.style.Alignment;
import io.github.nondirectional.docx.core.api.style.HeadingLevel;
import io.github.nondirectional.docx.core.api.style.ListKind;
import io.github.nondirectional.docx.core.api.style.Shading;
import io.github.nondirectional.docx.core.internal.poi.Mappers;
import io.github.nondirectional.docx.core.internal.poi.Numbering;
import io.github.nondirectional.docx.core.internal.poi.ParagraphTextRanges;
import io.github.nondirectional.docx.core.internal.poi.Pictures;
import io.github.nondirectional.docx.core.internal.poi.ShadingNodes;
import io.github.nondirectional.docx.core.internal.util.Objects;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import org.apache.poi.ooxml.POIXMLException;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.xwpf.usermodel.IRunElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFHyperlinkRun;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFPicture;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTFldChar;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STFldCharType;

/**
 * A paragraph — a body-level block of inline content.
 *
 * <p>Holds an Apache POI {@code XWPFParagraph} delegate and exposes a live view over it. Reads go
 * straight through to the delegate; there is no cached snapshot. Paragraph-level style mutators
 * (heading, alignment, indentation, line spacing) return {@code this} for chaining.
 *
 * <p>The <em>structural source of truth</em> for a paragraph's content is {@link
 * #inlineElements()}: the ordered sequence of runs, hyperlinks and inline images in reading order.
 * A run that carries an embedded picture is surfaced in that view as an {@link Image} (not a {@link
 * Run}), so images take part in the ordering and in content equality. {@link #runs()} is a
 * type-filtered view that keeps only the plain runs; round-trip equality is based on the full
 * {@code inlineElements()} order, so a run followed by a hyperlink followed by a run stays in that
 * order.
 *
 * <p>Content equality ({@code equals} / {@code hashCode}) compares the ordered inline elements, the
 * paragraph-level style (heading, alignment, indentation, line spacing) and list membership (kind
 * and nesting level), never the delegate reference. This is what makes round-trip assertions work.
 *
 * <p><b>List membership:</b> {@link #list(ListKind, int)} marks this paragraph as a member of a
 * bulleted or numbered list at a 0-based nesting level (0..8); {@link #clearList()} removes that
 * membership. {@link #listKind()} and {@link #listLevel()} read it back and report {@code null} for
 * a paragraph that is not part of any list.
 */
public final class Paragraph implements BodyElement {

  private final XWPFParagraph delegate;

  /**
   * Wraps the given POI paragraph.
   *
   * <p>This constructor is the internal seam by which {@code Document} produces live paragraph
   * wrappers, so it accepts a POI type by design. Users normally obtain paragraphs via {@code
   * Document.paragraph(...)} / {@code Document.addParagraph(...)} rather than constructing them
   * directly.
   *
   * @param delegate the backing POI paragraph (not {@code null})
   * @throws IllegalArgumentException if {@code delegate} is {@code null}
   */
  public Paragraph(XWPFParagraph delegate) {
    this.delegate = Objects.requireNonNull(delegate, "delegate");
  }

  /**
   * Returns the paragraph's concatenated plain-text content.
   *
   * @return the text of this paragraph (possibly empty, never {@code null})
   */
  public String text() {
    return delegate.getText();
  }

  // ---------- inline ordered view (structural source of truth) ----------

  /**
   * Returns a live view of this paragraph's inline content in true reading order.
   *
   * <p>The returned list contains the inline constructs nondocx models — runs, hyperlinks and
   * inline images — preserving their order. A run that carries an embedded picture is surfaced here
   * as an {@link Image} (a hyperlink run is always surfaced as a {@link Hyperlink}). Other inline
   * constructs (for example structured document tags) are excluded; they remain reachable via
   * {@code raw().getIRuns()}. The view is re-read from the delegate on every access, so mutations
   * are reflected live.
   *
   * @return a live, unmodifiable list of inline elements in reading order
   */
  public List<InlineElement> inlineElements() {
    return new AbstractList<InlineElement>() {
      @Override
      public InlineElement get(int index) {
        return wrap(modeledIruns().get(index));
      }

      @Override
      public int size() {
        return modeledIruns().size();
      }
    };
  }

  /**
   * Returns the inline element at the given reading-order index.
   *
   * @param index reading-order index (0-based, into {@link #inlineElements()})
   * @return the inline element at that position
   * @throws IndexOutOfBoundsException if {@code index} is out of range
   */
  public InlineElement inlineElement(int index) {
    return inlineElements().get(index);
  }

  /**
   * Returns a live, type-filtered view of this paragraph's plain runs (in reading order).
   * Hyperlinks are excluded — they are their own inline element type.
   *
   * @return a live, unmodifiable list of runs
   */
  public List<Run> runs() {
    final List<InlineElement> all = inlineElements();
    return new AbstractList<Run>() {
      @Override
      public Run get(int index) {
        int seen = 0;
        for (InlineElement element : all) {
          if (element instanceof Run) {
            if (seen == index) {
              return (Run) element;
            }
            seen++;
          }
        }
        throw new IndexOutOfBoundsException(
            "run index " + index + " out of bounds (paragraph has " + size() + " runs)");
      }

      @Override
      public int size() {
        int count = 0;
        for (InlineElement element : all) {
          if (element instanceof Run) {
            count++;
          }
        }
        return count;
      }
    };
  }

  /**
   * Returns the run at the given filtered run index.
   *
   * @param index run index (0-based, into {@link #runs()})
   * @return the run at that position
   * @throws IndexOutOfBoundsException if {@code index} is out of range
   */
  public Run run(int index) {
    return runs().get(index);
  }

  /**
   * Inserts a deep copy of the run at {@code index} immediately after it and returns a live wrapper
   * for the copy.
   *
   * <p>The copy carries the source run's <b>entire</b> {@code <w:r>} content — direct character
   * formatting ({@code <w:rPr>}, including slots nondocx does not model such as {@code eastAsia}
   * fonts), text and run children. This is the surgical primitive for splitting a formatted run:
   * keep the prefix in the source run, carry the replacement / suffix text in copies that inherit
   * the original formatting.
   *
   * <p><b>POI trap avoided.</b> POI's {@code XWPFTable.addRow(row, pos)} copies content into a new
   * tree element but caches the <em>passed</em> wrapper (writes through the returned row never
   * reach the tree). {@code copyRun} uses the same shadow technique as {@code Table.copyRowTo}: it
   * lets POI's own {@code insertNewRun(pos + 1)} create <b>and register</b> the tree element plus
   * its wrapper, then fills that same element via {@code getCTR().set(copy)} — so the returned
   * wrapper writes into the document tree and survives save/reopen.
   *
   * @param index run index (0-based, into {@link #runs()})
   * @return the newly inserted copy (live; positioned right after the source run)
   * @throws IndexOutOfBoundsException if {@code index} is out of range
   */
  public Run copyRun(int index) {
    Run source = run(index);
    // nondocx run 索引（过滤 hyperlink/图片后的 runs() 视图）与 POI runs 列表索引不同：
    // 按对象身份定位源 run 在 POI 列表中的位置（与 removeInlineElement 同一映射手法）。
    List<XWPFRun> poiRuns = delegate.getRuns();
    int poiIndex = -1;
    for (int i = 0; i < poiRuns.size(); i++) {
      if (poiRuns.get(i) == source.raw()) {
        poiIndex = i;
        break;
      }
    }
    XWPFRun inserted = delegate.insertNewRun(poiIndex + 1);
    inserted.getCTR().set((org.apache.xmlbeans.XmlObject) source.raw().getCTR().copy());
    return new Run(inserted);
  }

  /**
   * Appends a new, empty run to this paragraph and returns a live wrapper for it.
   *
   * @return the newly appended run
   */
  public Run addRun() {
    return new Run(delegate.createRun());
  }

  /**
   * Appends a new run carrying the given text and returns a live wrapper for it.
   *
   * @param text the run's text (not {@code null})
   * @return the newly appended run
   * @throws IllegalArgumentException if {@code text} is {@code null}
   */
  public Run addRun(String text) {
    Objects.requireNonNull(text, "text");
    XWPFRun run = delegate.createRun();
    run.setText(text);
    return new Run(run);
  }

  /**
   * 在段落末尾追加一条 tracked insertion(插入)修订,并返回新插入 run 的活跃包装。
   *
   * <p>与普通 {@link #addRun(String)} 不同:本方法写出的是被追踪的插入——底层生成 {@code <w:ins>} 修订节点(带 author / 自动 date /
   * 自动分配的 {@code w:id}),其内的 run 承载新文本。该修订随后可被 {@code doc.trackedChanges().list()} 读回,也能被
   * accept/reject 子任务按稳定 id 命中。
   *
   * <p>与 {@code <w:trackChanges/>} 开关<b>正交</b>:无论文档是否开启修订记录,本方法都显式写出修订节点(不依赖开关)。新 run 按普通新 run
   * 起步,不复制外部 run 样式。
   *
   * <p><b>OOXML / POI / nondocx 三层。</b> {@code <w:ins>} 是包住 {@code <w:r>} 的包装元素;POI 没有创建 tracked
   * insertion 的高层 API,nondocx 把节点创建下沉到 {@code internal/poi/TrackedChangeNodes};POI 的 {@code
   * XWPFParagraph.getRuns()} <b>不</b>暴露 {@code ins} 内的 run,故这里从底层 {@code CTR} 重新构造 {@code XWPFRun}
   * 以保证返回的 {@link Run} 可继续链式操作。
   *
   * @param author 修订作者(不能为 {@code null} 或空白)
   * @param text 插入的文本(不能为 {@code null})
   * @return 新插入 run 的活跃包装
   * @throws IllegalArgumentException 如果 {@code author} 为 {@code null} 或空白,或 {@code text} 为 {@code
   *     null}
   * @see io.github.nondirectional.docx.core.api.track.TrackedChanges
   */
  public Run addInsertion(String author, String text) {
    return addInsertion(author, List.of(text)).get(0);
  }

  /**
   * 在段落末尾追加一条 tracked insertion(插入)修订,内含<b>每段文本一个 run</b>,并返回全部新 run 的活跃包装。
   *
   * <p>与 {@link #addInsertion(String, String)} 同一形态,只是 {@code <w:ins>} 内有 N 个 {@code
   * <w:r>}(读侧仍聚合为一条 INS 修订)。为带格式插入服务:调用方可对返回的个别 run 链式设样式(粗体段/普通段各持独立 {@code rPr},OOXML 无语义问题——ins
   * 是包装元素)。
   *
   * @param author 修订作者(不能为 {@code null} 或空白)
   * @param texts 每个元素一个 run 的文本(不能为 {@code null},列表非空且元素均非空串)
   * @return 新插入 runs(在 {@code <w:ins>} 内,按段序)的活跃包装
   * @throws IllegalArgumentException 如果 {@code author} 为 {@code null} 或空白,或 {@code texts} 为空列表/含
   *     {@code null} 或空串
   * @see io.github.nondirectional.docx.core.api.track.TrackedChanges
   */
  public List<Run> addInsertion(String author, List<String> texts) {
    requireAuthor(author);
    Objects.requireNonNull(texts, "texts");
    if (texts.isEmpty()) {
      throw new IllegalArgumentException("texts 不能为空列表");
    }
    for (String text : texts) {
      Objects.requireNonNull(text, "texts 元素");
      if (text.isEmpty()) {
        throw new IllegalArgumentException("texts 元素不能为空串(纯删除用 deleteTrackedRange)");
      }
    }
    XWPFDocument doc = delegate.getDocument();
    java.util.Calendar now = java.util.Calendar.getInstance();
    java.math.BigInteger revisionId =
        io.github.nondirectional.docx.core.internal.poi.TrackedChangeNodes.nextRevisionId(doc);
    org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRunTrackChange ins =
        io.github.nondirectional.docx.core.internal.poi.TrackedChangeNodes.addInsertion(
            delegate, texts, author, now, revisionId);
    // ins 内的 run 不被 XWPFParagraph.getRuns() 暴露,从 CTR 重新构造 XWPFRun。
    List<Run> runs = new ArrayList<>(ins.sizeOfRArray());
    for (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR ctr : ins.getRList()) {
      runs.add(new Run(new XWPFRun(ctr, delegate)));
    }
    return runs;
  }

  /**
   * 给本段落(整段)添加一条范围批注(comment),返回新建的批注。
   *
   * <p>与 {@link #addInsertion(String, String)} 同属「显式创作入口」——author 必传,date 与 {@code w:id} 自动分配,
   * POI/XmlBeans 脏活下沉到 {@code internal/poi/CommentNodes}。范围语义为<b>整段</b>:批注的 {@code
   * commentRangeStart} 在段首、{@code commentRangeEnd} 在段末,包住本段全部已有内容。
   *
   * <p><b>OOXML / POI / nondocx 三层。</b>
   *
   * <ul>
   *   <li><b>OOXML</b>:批注在 OOXML 里是「正文锚点 + 批注正文」分离的两 part 结构。本段正文里插 {@code <w:commentRangeStart
   *       w:id=../>}(段首)与 {@code <w:commentRangeEnd w:id=../>}(段末) + 一个 {@code <w:commentReference
   *       w:id=../>} 引用 run(段末);{@code word/comments.xml} 里加 {@code <w:comment w:id=.. w:author=..
   *       w:date=..>} 含批注正文。四处用同一 {@code w:id} 配对。
   *   <li><b>POI</b>:{@code XWPFComments.createComment(id)} 只建 {@code comments.xml} 条目,<b>不</b>动正文;
   *       正文锚点要 nondocx 自己插。且 POI 的 {@code addNewCommentRangeStart} <b>不</b>按 OOXML schema 顺序
   *       排序(会落到段末、范围为空),必须 XmlCursor 手动 move 到段首——这是批注创作区别于 tracked insertion (新建容器包新
   *       run、顺序天然正确)的核心脏活。
   *   <li><b>nondocx</b>:把「建 comments.xml 条目 + 正文三锚点 + XmlCursor 定位」全收进 {@code
   *       internal/poi/CommentNodes.addWholeParagraphComment},对外只暴露本方法,返回 POI-free 的 {@link
   *       Comment}。
   * </ul>
   *
   * <p><b>返回值。</b> 返回新建的 {@link Comment}(holding-wrapper,持底层 {@code XWPFComment} 委托)。调用方可立即 读
   * {@link Comment#id()} / {@link Comment#author()} / {@link Comment#text()} 拿到刚写入的元数据,无需二次查询;
   * 该批注随后也能被 {@code doc.comments().list()} / {@code doc.comments().get(id)} 读回。
   *
   * <p><b>不返回 {@code this}</b>:与 {@link #addDeletion} 返 {@code this}(因 deletion 迁移了 run 结构、需返段落
   * 句柄继续编辑)不同,批注创作不改变段落的"继续编辑"语义,返回批注对象本身价值更高。
   *
   * <p><b>initials。</b> 当前设为空串(不派生)——OOXML 不约束 initials 与 author 的关系,空 initials 不影响 Word 显示;若 AC4
   * 人工验收发现 Word 显示需要 initials 再回退补派生逻辑。
   *
   * @param author 批注作者(不能为 {@code null} 或空白)
   * @param text 批注正文(不能为 {@code null};允许空串,写出空正文批注)
   * @return 新建的批注
   * @throws IllegalArgumentException 如果 {@code author} 为 {@code null} 或空白,或 {@code text} 为 {@code
   *     null}
   * @see io.github.nondirectional.docx.core.api.comment.Comments
   * @see io.github.nondirectional.docx.core.api.comment.Comment
   */
  public Comment addComment(String author, String text) {
    requireAuthor(author);
    Objects.requireNonNull(text, "text");
    XWPFDocument doc = delegate.getDocument();
    java.util.Calendar now = java.util.Calendar.getInstance();
    java.math.BigInteger commentId =
        io.github.nondirectional.docx.core.internal.poi.CommentNodes.nextCommentId(doc);
    org.apache.poi.xwpf.usermodel.XWPFComment created =
        io.github.nondirectional.docx.core.internal.poi.CommentNodes.addWholeParagraphComment(
            delegate, author, text, now, commentId);
    return new Comment(created);
  }

  /**
   * 返回锚定在本段落范围内的全部批注(活跃视图,按出现顺序)。
   *
   * <p>「锚定在本段」= 批注的 {@code commentRangeStart} 出现在本段 {@code CTP} 子树内({@link #addComment}
   * 创作的整段范围批注天然满足;手工用 XmlBeans 插进本段任意层级的锚点也算)。与 {@link #addComment} 读写对称: 创作后立即可读回,是
   * comment→paragraph 映射的唯一公共入口(view 层的「这段挂了哪些批注」、eval 的 「批注锚定在正确段落」都靠它)。
   *
   * <p><b>活对象语义。</b> 每次调用当场重扫子树,不缓存——文档改动实时反映(与 {@code
   * io.github.nondirectional.docx.core.api.comment.Comments#list()} 一致)。
   *
   * <p><b>防御式。</b> 单条批注解析失败跳过该条,不整体抛异常(与 {@code Comments.list()} 同口径)。 文档无任何批注部件时返回空列表。
   *
   * @return 锚定在本段的批注列表(可能为空,从不为 {@code null})
   */
  public List<Comment> comments() {
    return io.github.nondirectional.docx.core.internal.poi.CommentNodes.commentsAnchoredIn(
        delegate.getDocument(), delegate.getCTP());
  }

  /**
   * 将本段落中一个已有的 run 显式标记为 tracked deletion(删除),并返回 {@code this}。
   *
   * <p>目标 run 在<strong>原所在位置</strong>被迁入 {@code <w:del>} 修订节点(其每个 {@code <w:t>} 原地改为 {@code
   * <w:delText>},保留多个文本节点与 {@code w:tab} 的相对顺序及 {@code xml:space}),形成 {@code r(前) → del(r) → r(后)}
   * 结构,不会挪到段末。该修订随后可被 {@code doc.trackedChanges().list()} 读回。
   *
   * <p>本方法<b>不返回</b>原 {@link Run}:迁入 deletion 语义路径后,原 run 已不再是稳定的「普通正文 live
   * wrapper」,继续暴露它会制造误导。要继续在段落上操作,用返回的 {@code this} 链式调用。
   *
   * @param author 修订作者(不能为 {@code null} 或空白)
   * @param target 要标记删除的目标 run(不能为 {@code null},且必须属于本段落)
   * @return 本段落(便于链式)
   * @throws IllegalArgumentException 如果 {@code author} 为 {@code null} 或空白,或 {@code target} 为 {@code
   *     null}
   * @throws java.util.NoSuchElementException 如果 {@code target} 不属于本段落
   * @see io.github.nondirectional.docx.core.api.track.TrackedChanges
   */
  public Paragraph addDeletion(String author, Run target) {
    requireAuthor(author);
    Objects.requireNonNull(target, "target");
    // 校验 target 属于本段落(避免把别的段落的 run 当成本段落的来标记)。
    if (!containsRun(target)) {
      throw new java.util.NoSuchElementException("目标 run 不属于本段落,无法标记为 tracked deletion");
    }
    XWPFDocument doc = delegate.getDocument();
    java.util.Calendar now = java.util.Calendar.getInstance();
    java.math.BigInteger revisionId =
        io.github.nondirectional.docx.core.internal.poi.TrackedChangeNodes.nextRevisionId(doc);
    io.github.nondirectional.docx.core.internal.poi.TrackedChangeNodes.addDeletion(
        delegate, target.raw().getCTR(), author, now, revisionId);
    return this;
  }

  /**
   * 将本段落可见文本的一个范围显式标记为 tracked deletion，并返回 {@code this}。
   *
   * <p>范围使用半开区间 {@code [start, end)}，偏移单位与 Java {@link String} 相同。该方法只支持由普通纯文本 run
   * 构成的目标；超链接、图片、域或其他非文本内联内容不作为可切片目标。
   *
   * <p>目标范围会按 run 边界拆分，前缀和后缀保留原有字符属性，目标片段迁入 {@code <w:del>} 并使用 {@code <w:delText>}。修订不是立即删除，后续仍由
   * {@code TrackedChanges} 的 accept/reject 处理。
   *
   * @param author 修订作者（不能为 {@code null} 或空白）
   * @param start 目标范围起点（包含，不能为负数）
   * @param end 目标范围终点（不包含，必须大于 {@code start}）
   * @return 本段落（便于链式调用）
   * @throws IllegalArgumentException 如果作者、范围无效，或范围落在 Unicode 代理对中间
   * @throws UnsupportedFeatureException 如果段落或目标 run 含有不支持的非普通内联内容
   */
  public Paragraph deleteTrackedRange(String author, int start, int end) {
    requireAuthor(author);
    String paragraphText = text();
    if (start < 0 || end <= start || end > paragraphText.length()) {
      throw new IllegalArgumentException(
          "tracked deletion 范围无效:[" + start + "," + end + "),文本长度=" + paragraphText.length());
    }
    rejectSurrogateBoundary(paragraphText, start, "start");
    rejectSurrogateBoundary(paragraphText, end, "end");
    try {
      DirectRunSpan mapping = mapDirectPlainRuns(paragraphText);
      List<XWPFRun> runs = mapping.runs;
      List<String> runTexts = mapping.runTexts;
      List<Integer> runStarts = mapping.runStarts;

      // 先完整校验所有将被切片的 run，保证任一目标不支持时本次 edit 不会留下半成品。
      for (int i = 0; i < runs.size(); i++) {
        int runStart = runStarts.get(i);
        int runEnd = runStart + runTexts.get(i).length();
        if (Math.max(start, runStart) < Math.min(end, runEnd)) {
          io.github.nondirectional.docx.core.internal.poi.TrackedChangeNodes.validateDeletionSlice(
              runs.get(i).getCTR());
          requireNoRPrChange(runs.get(i).getCTR());
        }
      }

      // 在 detached CTP 副本上完成 XmlCursor 手术，再一次性 set 回原 CTP，避免 moveXml 让 live Paragraph wrapper 失效。
      org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP working =
          (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP) delegate.getCTP().copy();
      if (working.sizeOfRArray() != mapping.totalDirectRCount) {
        throw new UnsupportedFeatureException("段落 run 结构在范围删除前后无法稳定映射");
      }
      java.math.BigInteger revisionId =
          io.github.nondirectional.docx.core.internal.poi.TrackedChangeNodes.nextRevisionId(
              delegate.getDocument());
      java.util.Calendar now = java.util.Calendar.getInstance();
      // 从右到左处理，避免前面范围的 XML 锚点受到后续拆分影响。
      for (int i = runs.size() - 1; i >= 0; i--) {
        int runStart = runStarts.get(i);
        int runEnd = runStart + runTexts.get(i).length();
        int sliceStart = Math.max(start, runStart);
        int sliceEnd = Math.min(end, runEnd);
        if (sliceStart >= sliceEnd) {
          continue;
        }
        io.github.nondirectional.docx.core.internal.poi.TrackedChangeNodes.addDeletionSlice(
            working,
            working.getRArray(mapping.directRIndices.get(i)),
            sliceStart - runStart,
            sliceEnd - runStart,
            author,
            now,
            revisionId);
        revisionId = revisionId.add(java.math.BigInteger.ONE);
      }
      replacePlainTextRunViews(working);
      return this;
    } catch (io.github.nondirectional.docx.core.api.exception.DocxException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new DocxOperationException(
          "创建 tracked deletion 失败", "paragraph text range [" + start + "," + end + ")", e);
    }
  }

  /**
   * 将本段落可见文本的一个范围以修订方式替换为新文本，并返回新插入 run 的活跃包装。
   *
   * <p>语义上是 {@link #deleteTrackedRange(String, int, int)} 与 {@link #addInsertion(String, String)}
   * 的「范围替换」组合：目标范围按 run 边界拆分迁入 {@code <w:del>}（旧文本转 {@code <w:delText>}），随后<b>紧随最后一个 {@code
   * <w:del>} 之后</b>写入一条 {@code <w:ins>}（新文本）——插入位置即被替换范围原位， 不是段落末尾（这正是它不能由现有两 API 直接组合的原因：{@code
   * addInsertion} 只能段末追加， 会把新文本放到句号之后，视觉顺序错误）。
   *
   * <p>新插入 run 复制<b>范围内首个 run</b> 替换前的完整 {@code rPr}（对齐 {@link Run#replaceTracked(String)}
   * 的「替换保留格式」语义）。 与 {@code <w:trackChanges/>} 开关正交；修订随后可被 {@code doc.trackedChanges().list()} 读回为
   * INS + DEL， 被 accept/reject 处理。
   *
   * <p>校验规则与 {@link #deleteTrackedRange(String, int, int)} 完全一致：只支持普通纯文本 run（超链接、图片、域等不支持）， 范围不得拆开
   * Unicode 代理对。方法在内部 detached 副本上完成全部 XML 手术后一次性写回，任一 run 不可切片时<b>整段零改动</b>。
   *
   * <p><b>已知 POI 读侧盲区（live/reopen 语义不同，2026-10-30 实证修正）。</b> del 文本（delText）<b>永不</b>计入 {@link
   * #text()}。ins 内新文本：<b>live 对象</b>的 {@code text()} 不含（POI {@code getText()} 按 iruns 走，XML 手术新增的
   * ins 不入 live iruns）；<b>save+reopen 后</b> iruns 重建自 XML，ins 文本<b>会</b>出现在 {@code text()}。两种状态下
   * {@code runs()} 均不暴露 ins 内 run（poi-bridge.md N14）——样式只能经本方法返回的 run 句柄设置。读修订请用 {@code
   * trackedChanges()}。
   *
   * @param author 修订作者（不能为 {@code null} 或空白）
   * @param start 目标范围起点（包含，不能为负数）
   * @param end 目标范围终点（不包含，必须大于 {@code start}）
   * @param newText 替换后的新文本（不能为 {@code null} 或空串——纯删除用 {@link #deleteTrackedRange(String, int,
   *     int)}）
   * @return 新插入 run（在 {@code <w:ins>} 内）的活跃包装，可继续链式设样式
   * @throws IllegalArgumentException 如果作者、范围无效或 newText 为 {@code null} 或空串，或范围落在 Unicode 代理对中间
   * @throws UnsupportedFeatureException 如果段落或目标 run 含不支持的非普通内联内容
   * @see #deleteTrackedRange(String, int, int)
   * @see Run#replaceTracked(String)
   */
  public Run replaceTrackedRange(String author, int start, int end, String newText) {
    return replaceTrackedRange(author, start, end, List.of(newText)).get(0);
  }

  /**
   * 将本段落可见文本的一个范围以修订方式替换为<b>多段文本</b>(每段一个 run),并返回全部新 run 的活跃包装。
   *
   * <p>与 {@link #replaceTrackedRange(String, int, int, String)} 同一手术(del 范围拆分 + 一条 {@code <w:ins>}
   * 紧随最后一个 del),只是 ins 内有 N 个 {@code <w:r>}——<b>每个</b> run 都复制 范围内首个 run 替换前的完整 {@code rPr},调用方再对个别
   * run 叠加粗/斜等格式。读侧仍是一条 INS 修订(文本按段序拼接)。
   *
   * @param newTexts 每个元素一个 run 的文本(不能为 {@code null},列表非空且元素均非空串)
   * @return 新插入 runs(在 {@code <w:ins>} 内,按段序)的活跃包装
   * @throws IllegalArgumentException 如果作者、范围、{@code newTexts} 无效
   * @see #replaceTrackedRange(String, int, int, String)
   */
  public List<Run> replaceTrackedRange(String author, int start, int end, List<String> newTexts) {
    requireAuthor(author);
    java.util.Objects.requireNonNull(newTexts, "newTexts");
    if (newTexts.isEmpty()) {
      throw new IllegalArgumentException("newTexts 不能为空列表；纯删除请用 deleteTrackedRange");
    }
    for (String text : newTexts) {
      java.util.Objects.requireNonNull(text, "newTexts 元素");
      if (text.isEmpty()) {
        throw new IllegalArgumentException("newTexts 元素不能为空串；纯删除请用 deleteTrackedRange");
      }
    }
    String paragraphText = text();
    if (start < 0 || end <= start || end > paragraphText.length()) {
      throw new IllegalArgumentException(
          "tracked replacement 范围无效:[" + start + "," + end + "),文本长度=" + paragraphText.length());
    }
    rejectSurrogateBoundary(paragraphText, start, "start");
    rejectSurrogateBoundary(paragraphText, end, "end");
    try {
      DirectRunSpan mapping = mapDirectPlainRuns(paragraphText);
      List<XWPFRun> runs = mapping.runs;
      List<String> runTexts = mapping.runTexts;
      List<Integer> runStarts = mapping.runStarts;

      // 先完整校验所有将被切片的 run，并定位「范围内首个 run」作为新文本的样式来源。
      int styleSourceIndex = -1;
      for (int i = 0; i < runs.size(); i++) {
        int runStart = runStarts.get(i);
        int runEnd = runStart + runTexts.get(i).length();
        if (Math.max(start, runStart) < Math.min(end, runEnd)) {
          io.github.nondirectional.docx.core.internal.poi.TrackedChangeNodes.validateDeletionSlice(
              runs.get(i).getCTR());
          requireNoRPrChange(runs.get(i).getCTR());
          if (styleSourceIndex < 0) {
            styleSourceIndex = i;
          }
        }
      }
      final CTRPr styleSource =
          styleSourceIndex < 0 || runs.get(styleSourceIndex).getCTR().getRPr() == null
              ? null
              : (CTRPr) runs.get(styleSourceIndex).getCTR().getRPr().copy();

      org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP working =
          (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP) delegate.getCTP().copy();
      if (working.sizeOfRArray() != mapping.totalDirectRCount) {
        throw new UnsupportedFeatureException("段落 run 结构在范围替换前后无法稳定映射");
      }
      java.math.BigInteger revisionId =
          io.github.nondirectional.docx.core.internal.poi.TrackedChangeNodes.nextRevisionId(
              delegate.getDocument());
      java.util.Calendar now = java.util.Calendar.getInstance();
      // 与范围删除同序：从右到左切片，避免前面范围的 XML 锚点受后续拆分影响。
      // 右到左的首个切片就是范围内最右侧 run 的 del——ins 紧随它之后。
      // 注意：切片内部会用 moveXml 重排节点，方法返回的 del 句柄会断连（XmlBeans 既有行为），
      // 这里只记它的 w:id，之后从 working 重新取活句柄。
      java.math.BigInteger rightmostDelId = null;
      for (int i = runs.size() - 1; i >= 0; i--) {
        int runStart = runStarts.get(i);
        int runEnd = runStart + runTexts.get(i).length();
        int sliceStart = Math.max(start, runStart);
        int sliceEnd = Math.min(end, runEnd);
        if (sliceStart >= sliceEnd) {
          continue;
        }
        io.github.nondirectional.docx.core.internal.poi.TrackedChangeNodes.addDeletionSlice(
            working,
            working.getRArray(mapping.directRIndices.get(i)),
            sliceStart - runStart,
            sliceEnd - runStart,
            author,
            now,
            revisionId);
        if (rightmostDelId == null) {
          rightmostDelId = revisionId;
        }
        revisionId = revisionId.add(java.math.BigInteger.ONE);
      }
      java.math.BigInteger insertionId = revisionId;
      if (rightmostDelId != null) {
        io.github.nondirectional.docx.core.internal.poi.TrackedChangeNodes.addInsertionAfter(
            working,
            delById(working, rightmostDelId),
            styleSource,
            newTexts,
            author,
            now,
            insertionId);
        insertionId = insertionId.add(java.math.BigInteger.ONE);
      }
      replacePlainTextRunViews(working);
      return insertedRunsByRevisionId(insertionId.subtract(java.math.BigInteger.ONE));
    } catch (io.github.nondirectional.docx.core.api.exception.DocxException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new DocxOperationException(
          "创建 tracked replacement 失败", "paragraph text range [" + start + "," + end + ")", e);
    }
  }

  /**
   * 在段落直接子级的 {@code <w:ins>} 列表里按修订 id 找回刚创建的插入修订，取其内部全部 run。
   *
   * <p>{@code replaceTrackedRange} 的 XML 手术在 detached 副本上完成后经 {@code set} 写回—— detached 句柄不再连到 live
   * 文档，必须按 {@code w:id} 在 live CTP 里重新定位。
   */
  private List<Run> insertedRunsByRevisionId(java.math.BigInteger revisionId) {
    for (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRunTrackChange ins :
        delegate.getCTP().getInsList()) {
      if (revisionId.equals(ins.getId())) {
        List<Run> runs = new ArrayList<>(ins.sizeOfRArray());
        for (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR ctr : ins.getRList()) {
          runs.add(new Run(new XWPFRun(ctr, delegate)));
        }
        return runs;
      }
    }
    throw new IllegalStateException("tracked replacement 的插入修订在写回后找不到（不应发生）");
  }

  /**
   * 在 CTP 的 {@code <w:del>} 列表里按修订 id 取活句柄。
   *
   * <p>切片返回的 del 句柄经 moveXml 重排后已断连（XmlBeans 既有行为），重新查询拿到的句柄才是活的。
   */
  private static org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRunTrackChange delById(
      org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP ctp, java.math.BigInteger id) {
    for (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRunTrackChange del :
        ctp.getDelList()) {
      if (id.equals(del.getId())) {
        return del;
      }
    }
    throw new IllegalStateException("tracked replacement 的删除修订在切片后找不到（不应发生）");
  }

  // ---------- 普通文本范围验证与原位局部写回 ----------

  /**
   * 只读校验普通文本范围 {@code [start, end)}（UTF-16 半开区间，基于当前 {@link #text()}）。
   *
   * <p>要求 {@code 0 ≤ start < end ≤ text().length()}，且 {@code start}、{@code end} 均不落在 Unicode
   * 代理对中间；允许首尾空白。 本方法不写入文档、不缓存映射、不分配修订 ID。
   *
   * <p>段落含超链接、图片、域、SDT 或既有 {@code w:ins}/{@code w:del} 修订标记时按段拒绝；目标区间跨越批注锚点边界或命中带 {@code
   * w:rPrChange} 的 run 时同样拒绝。仅含整段批注锚点（{@code commentRangeStart}/{@code commentRangeEnd}）和纯 {@code
   * w:commentReference} 零宽引用 run 的普通段落支持。
   *
   * @param start 范围起点（含）
   * @param end 范围终点（不含）
   * @throws DocxOperationException 如果范围越界、为空区间或拆开 Unicode 代理对
   * @throws UnsupportedFeatureException 如果段落或目标结构不支持安全映射与切片
   */
  public void validateTextRange(int start, int end) {
    ParagraphTextRanges.validate(delegate, start, end);
  }

  /**
   * 删除当前 {@link #text()} 中的 UTF-16 半开区间 {@code [start, end)}，不产生修订。
   *
   * <p>范围与结构约束同 {@link #validateTextRange(int, int)}。单个 run 内部分删除时原位拼接前后文字；跨 run
   * 时两侧剩余文字分别保留原有字符属性。范围外独立 run 的引用保持有效。删除全部正文后仍保留段落、段落属性与批注锚点。
   *
   * @param start 范围起点（含）
   * @param end 范围终点（不含）
   * @return 当前段落
   * @throws DocxOperationException 如果范围越界、为空、拆开 Unicode 代理对或底层写入失败
   * @throws UnsupportedFeatureException 如果段落或目标结构不支持安全映射与切片
   */
  public Paragraph deleteRange(int start, int end) {
    ParagraphTextRanges.delete(delegate, start, end);
    return this;
  }

  /**
   * 普通文本范围替换（纯文字，不解析 Markdown 标记）。
   *
   * <p>使用当前 {@link #text()} 的 UTF-16 半开区间 {@code [start, end)}。命中完全落在一个普通 run 内时原位修改该 run
   * 的文本并返回它（返回值可能包含未命中的前后缀）； 跨 run 时按各被命中 run 原位替换为新文字 run 并返回承载新文字的 run。范围外独立 run 的底层 {@code
   * XWPFRun} 实例保持不变（其 {@code RunRef} 仍可解析读写）。
   *
   * <p>新文字与跨 run 前缀继承命中起点 run 的完整 {@code w:rPr}（含 eastAsia 字体槽），跨 run 后缀保留末个源 run 的完整 {@code
   * rPr}；首尾空白自动写 {@code xml:space="preserve"}。 校验与 {@link #validateTextRange(int, int)}
   * 一致，实际写入前重新检查当前范围；任何校验失败均在写入前抛出。
   *
   * @param start 范围起点（含）
   * @param end 范围终点（不含）
   * @param text 替换后的非空纯文本（不能为 {@code null} 或空串，纯删除请用 {@link #deleteRange(int, int)}）
   * @return 承载结果的活 {@link Run}（跨 run 时承载新文字片段）
   * @throws DocxOperationException 如果参数、范围非法或底层写入失败
   * @throws UnsupportedFeatureException 如果段落或目标结构不支持安全映射与切片
   */
  public Run replaceRange(int start, int end, String text) {
    return ParagraphTextRanges.replacePlain(delegate, start, end, text);
  }

  /**
   * 普通文本范围替换为多片段（每个输入片段独占一个新 run）。
   *
   * <p>每个片段独占一个返回 run，返回顺序即阅读顺序；<b>即使只有一个片段也会隔开前缀和后缀 run</b>，调用方随后对某个返回 run 加粗/设样式不会影响相邻文字。
   * 所有新片段各持有一份命中起点 run 完整 {@code w:rPr} 的独立深拷贝；前缀用首个命中 run 样式，后缀保留末个源 run 样式。
   *
   * <p>与 {@link #replaceRange(int, int, String)} 不同，单元素列表不会简化为字符串路径。
   *
   * @param start 范围起点（含）
   * @param end 范围终点（不含）
   * @param texts 非空列表，每个元素为非空非 {@code null} 字符串
   * @return 与 {@code texts} 一一对应的活 {@link Run} 列表（只读列表视图，元素为活对象）
   * @throws DocxOperationException 如果参数、范围非法（含空列表、空串或 null 元素）或底层写入失败
   * @throws UnsupportedFeatureException 如果段落或目标结构不支持安全映射与切片
   */
  public List<Run> replaceRange(int start, int end, List<String> texts) {
    return ParagraphTextRanges.replacePieces(delegate, start, end, texts);
  }

  /** 校验段落只含可安全参与 tracked 范围映射的 inline 元素（零宽批注引用 run 作为结构保留）。 */
  private void requirePlainTextInlineElements() {
    org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP ctp = delegate.getCTP();
    for (IRunElement element : delegate.getIRuns()) {
      if (!(element instanceof XWPFRun) || element instanceof XWPFHyperlinkRun) {
        throw new UnsupportedFeatureException("tracked deletion 暂只支持正文普通 run，不支持超链接、图片、域或其他内联元素");
      }
      XWPFRun run = (XWPFRun) element;
      org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR ctr = run.getCTR();
      if (ParagraphTextRanges.isPureCommentReferenceRun(ctr)) {
        continue;
      }
      if (!isDirectChildRun(ctp, ctr)) {
        throw new UnsupportedFeatureException("段落 run 视图含修订包装内的文本，暂不支持普通文本范围切片");
      }
      if (ctr.sizeOfInstrTextArray() > 0 || ctr.sizeOfFldCharArray() > 0) {
        throw new UnsupportedFeatureException("tracked deletion 暂不支持域或其他字段 run");
      }
      if (!run.getEmbeddedPictures().isEmpty()) {
        throw new UnsupportedFeatureException("tracked deletion 暂不支持包含图片的 run");
      }
    }
    // 同时核对 XML 直接子结构中的超链接/简单域/SDT（不依赖缓存口径）。
    org.apache.xmlbeans.XmlCursor cur = ctp.newCursor();
    try {
      if (cur.toFirstChild()) {
        do {
          if (cur.getName() == null) {
            continue;
          }
          String local = cur.getName().getLocalPart();
          if ("hyperlink".equals(local) || "fldSimple".equals(local) || "sdt".equals(local)) {
            throw new UnsupportedFeatureException("段落含 <w:" + local + "> 结构，暂不支持普通 run 范围切片");
          }
        } while (cur.toNextSibling());
      }
    } finally {
      cur.dispose();
    }
  }

  private static boolean isDirectChildRun(
      org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP ctp,
      org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR target) {
    for (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR r : ctp.getRList()) {
      if (r == target) {
        return true;
      }
    }
    return false;
  }

  private static void requireNoRPrChange(
      org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR ctr) {
    CTRPr rpr = ctr.getRPr();
    if (rpr != null && rpr.isSetRPrChange()) {
      throw new UnsupportedFeatureException("目标 run 含既有格式修订 w:rPrChange，范围切片会复制历史修订 ID，拒绝执行");
    }
  }

  /**
   * 按 XML 直接子 {@code <w:r>} 顺序构建 tracked 范围映射（跳过零宽 commentReference run），返回每项在 CTP {@code r}
   * 数组中的真实下标。
   */
  private DirectRunSpan mapDirectPlainRuns(String paragraphText) {
    requirePlainTextInlineElements();
    List<org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR> directRs =
        new ArrayList<>(delegate.getCTP().getRList());
    List<XWPFRun> runs = new ArrayList<>();
    List<String> runTexts = new ArrayList<>();
    List<Integer> runStarts = new ArrayList<>();
    List<Integer> directRIndices = new ArrayList<>();
    StringBuilder joined = new StringBuilder();
    for (int rIdx = 0; rIdx < directRs.size(); rIdx++) {
      org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR ctr = directRs.get(rIdx);
      if (ParagraphTextRanges.isPureCommentReferenceRun(ctr)) {
        continue;
      }
      StringBuilder runTextBuilder = new StringBuilder();
      for (int i = 0; i < ctr.sizeOfTArray(); i++) {
        String value = ctr.getTArray(i).getStringValue();
        if (value != null) {
          runTextBuilder.append(value);
        }
      }
      String runText = runTextBuilder.toString();
      XWPFRun wrapper = null;
      for (IRunElement element : delegate.getIRuns()) {
        if (element instanceof XWPFRun && ((XWPFRun) element).getCTR() == ctr) {
          wrapper = (XWPFRun) element;
          break;
        }
      }
      if (wrapper == null) {
        wrapper = new XWPFRun(ctr, delegate);
      }
      runStarts.add(joined.length());
      runTexts.add(runText);
      runs.add(wrapper);
      directRIndices.add(rIdx);
      joined.append(runText);
    }
    if (!paragraphText.equals(joined.toString())) {
      throw new UnsupportedFeatureException("段落文本无法安全映射到普通 run，暂不支持跨越超链接、图片、域或其他未建模内联内容");
    }
    return new DirectRunSpan(runs, runTexts, runStarts, directRIndices, directRs.size());
  }

  private static final class DirectRunSpan {
    final List<XWPFRun> runs;
    final List<String> runTexts;
    final List<Integer> runStarts;
    final List<Integer> directRIndices;
    final int totalDirectRCount;

    DirectRunSpan(
        List<XWPFRun> runs,
        List<String> runTexts,
        List<Integer> runStarts,
        List<Integer> directRIndices,
        int totalDirectRCount) {
      this.runs = runs;
      this.runTexts = runTexts;
      this.runStarts = runStarts;
      this.directRIndices = directRIndices;
      this.totalDirectRCount = totalDirectRCount;
    }
  }

  /**
   * 先通过 POI 的 removeRun 清理旧缓存，再将 detached CTP 写回并注册新的普通 run wrapper。
   *
   * <p>POI 的 {@code XWPFParagraph} 会缓存 {@code XWPFRun} 与 {@code IRunElement}；只改 CTP XML 而不重建 这两个
   * live view，会让后续 {@link #text()} 读取旧的 orphan wrapper。
   */
  private void replacePlainTextRunViews(
      org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP replacement) {
    for (int i = delegate.getRuns().size() - 1; i >= 0; i--) {
      delegate.removeRun(i);
    }
    delegate.getCTP().set(replacement);
    for (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR run :
        delegate.getCTP().getRList()) {
      delegate.addRun(new XWPFRun(run, delegate));
    }
  }

  /** 防止范围把一个 Unicode 代理对拆成两个无效字符。 */
  private static void rejectSurrogateBoundary(String value, int offset, String name) {
    if (offset > 0
        && offset < value.length()
        && Character.isHighSurrogate(value.charAt(offset - 1))
        && Character.isLowSurrogate(value.charAt(offset))) {
      throw new IllegalArgumentException("tracked deletion 的 " + name + " 不能落在 Unicode 代理对中间");
    }
  }

  /**
   * 把一组 run 从<b>源段落</b>移动到<b>本段落</b>(作为 tracked move 修订),并返回新插入到本段落的 run 列表。
   *
   * <p>语义:这是「把源段的这些 run 剪切、粘贴到本段落」的修订版本——产出配对的 moveFrom(源端,文本转 delText)与 moveTo(本段/目标端,文本为 t),两者靠
   * rangeStart 的 {@code w:name} 配对。该修订随后可被 {@code list()} 读回为 {@code MOVE_FROM} + {@code MOVE_TO}
   * 两条,被 {@code accept}/{@code reject} 配对联动处理。
   *
   * <p>接受方是<b>本段落</b>(目标段),与 {@link #addInsertion(String, String)} 住在同一类型——「往本段落追加内容」的语义一致。
   *
   * <p><b>OOXML / POI / nondocx 三层。</b> move 不是单个 OOXML 元素,而是源端 moveFromRangeStart/End +
   * moveFrom、目标端 moveToRangeStart/End + moveTo 的四件配对;POI 无高层 API,节点创建下沉到 {@code
   * internal/poi/TrackedChangeNodes.moveRuns}(探针验证 name 配对与 delText/t
   * 规则,research/authoring-forms.md §2)。与 {@code <w:trackChanges/>} 开关正交。
   *
   * @param author 修订作者(不能为 {@code null} 或空白)
   * @param sourceParagraph 源段落(不能为 {@code null})
   * @param runs 要移动的源 runs(不能为 {@code null} 或空;每个都必须属于 {@code sourceParagraph})
   * @return 新插入到本段落(runTo 内)的 run 列表,按原文本顺序;可继续链式操作
   * @throws IllegalArgumentException 如果 {@code author} 为空白,或 {@code runs} 为空,或有 run 不属于 {@code
   *     sourceParagraph}
   * @see io.github.nondirectional.docx.core.api.track.TrackedChanges
   */
  public List<Run> moveRunsFrom(String author, Paragraph sourceParagraph, List<Run> runs) {
    requireAuthor(author);
    Objects.requireNonNull(sourceParagraph, "sourceParagraph");
    Objects.requireNonNull(runs, "runs");
    if (runs.isEmpty()) {
      throw new IllegalArgumentException("runs 不能为空");
    }
    // 校验所有 run 都属于 sourceParagraph
    for (Run r : runs) {
      if (!sourceParagraph.containsRun(r)) {
        throw new IllegalArgumentException("存在不属于源段落的 run,无法移动");
      }
    }
    XWPFDocument doc = delegate.getDocument();
    java.util.Calendar now = java.util.Calendar.getInstance();
    // 收集源 runs 的底层 CTR
    List<org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR> srcCtrs =
        new java.util.ArrayList<>();
    for (Run r : runs) {
      srcCtrs.add(r.raw().getCTR());
    }
    List<org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR> movedCtrs =
        io.github.nondirectional.docx.core.internal.poi.TrackedChangeNodes.moveRuns(
            doc, sourceParagraph.raw(), delegate, srcCtrs, author, now);
    // 把新建的 moveTo 内 run 包成活跃 Run
    List<Run> moved = new java.util.ArrayList<>();
    for (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR ctr : movedCtrs) {
      moved.add(new Run(new XWPFRun(ctr, delegate)));
    }
    return moved;
  }

  /** 校验 author 参数:非 {@code null} 且非空白,否则抛 {@link IllegalArgumentException}。 */
  private static void requireAuthor(String author) {
    Objects.requireNonNull(author, "author");
    if (author.isBlank()) {
      throw new IllegalArgumentException("author 不能为空白");
    }
  }

  /** 判断给定 run 是否属于本段落(按底层 CTR 引用相等)。 */
  private boolean containsRun(Run run) {
    org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR target = run.raw().getCTR();
    for (XWPFRun r : delegate.getRuns()) {
      if (r.getCTR() == target) {
        return true;
      }
    }
    return false;
  }

  /**
   * Appends a new hyperlink carrying the given display text and target URL, and returns a live
   * wrapper for it.
   *
   * @param text the hyperlink's visible text (not {@code null})
   * @param url the hyperlink's target URL (not {@code null})
   * @return the newly appended hyperlink
   * @throws IllegalArgumentException if {@code text} or {@code url} is {@code null}
   * @throws DocxIOException if the hyperlink run cannot be created (for example a POI relationship
   *     failure)
   */
  public Hyperlink addHyperlink(String text, String url) {
    Objects.requireNonNull(text, "text");
    Objects.requireNonNull(url, "url");
    try {
      XWPFHyperlinkRun hyperlink = delegate.createHyperlinkRun(url);
      hyperlink.setText(text);
      return new Hyperlink(hyperlink);
    } catch (POIXMLException e) {
      throw new DocxIOException("无法创建超链接", e);
    }
  }

  /**
   * Appends a new inline image to this paragraph and returns a live wrapper for it.
   *
   * <p>OOXML embeds an inline picture <em>inside</em> a run (as a drawing). This method creates a
   * fresh run holding only that picture (no text), so it appears as an {@link Image} in {@link
   * #inlineElements()}. The {@code width} and {@code height} are in <em>pixels</em> at 96&nbsp;DPI
   * and are converted to EMU internally (Apache POI's {@code addPicture} stores them as EMU); they
   * survive a save → open round-trip exactly. POI / IO failures while embedding the picture are
   * wrapped into a {@link DocxIOException} on this public surface.
   *
   * @param bytes the raw picture bytes (not {@code null})
   * @param type the image format (not {@code null})
   * @param width the picture width in pixels (96&nbsp;DPI)
   * @param height the picture height in pixels (96&nbsp;DPI)
   * @return the newly appended image
   * @throws IllegalArgumentException if {@code bytes} or {@code type} is {@code null}
   * @throws DocxIOException if the picture cannot be embedded
   */
  public Image addImage(byte[] bytes, ImageType type, int width, int height) {
    Objects.requireNonNull(bytes, "bytes");
    Objects.requireNonNull(type, "type");
    XWPFRun run = delegate.createRun();
    try {
      // Apache POI's addPicture stores width/height verbatim as EMU on the <wp:extent>, so
      // convert pixel inputs (the unit this API exposes) to EMU first for an exact round-trip.
      XWPFPicture picture =
          run.addPicture(
              new ByteArrayInputStream(bytes),
              Mappers.toPoi(type),
              "image",
              Pictures.emuFromPixels(width),
              Pictures.emuFromPixels(height));
      return new Image(picture);
    } catch (IOException | InvalidFormatException | POIXMLException e) {
      throw new DocxIOException("无法添加内联图像", e);
    }
  }

  /**
   * 在此段落末尾追加一个简单域（simple field），并返回承载域指令的 run。
   *
   * <p><b>OOXML。</b> 一个简单域由三个相邻 run 组成：
   *
   * <pre>{@code
   * <w:r><w:fldChar w:fldCharType="begin"/></w:r>   ← 域开始
   * <w:r><w:instrText> PAGE </w:instrText></w:r>     ← 域指令（返回这个 run）
   * <w:r><w:fldChar w:fldCharType="end"/></w:r>      ← 域结束
   * }</pre>
   *
   * 域指令住在 {@code <w:instrText>}，不是普通可见文本 {@code <w:t>}。
   *
   * <p><b>POI。</b> 没有 {@code XWPFField} / {@code addSimpleField} 这类高层 API，本方法直接操纵 {@code
   * CTR}（{@code addNewFldChar} + {@code addNewInstrText}），与 {@code addPicture} / tracked-changes
   * 的下沉路径同型。
   *
   * <p><b>nondocx 为什么放在 {@code Paragraph} 上。</b> Word 标准产出的简单域就是 3 个相邻 run（不是「单 run 三子元素」）；创建新
   * inline 内容的入口是 {@code Paragraph}（同 {@link #addHyperlink} / {@link #addImage}）， 故本方法与之同模式。入口若放在
   * {@code Run} 上，要么违反 {@code Run} mutator 返回 {@code this} 的链式惯例， 要么越权创建兄弟 run。
   *
   * <p><b>域的实际可见值</b>（如 {@code PAGE} 域显示的页码数字）由 Word/WPS 打开时的渲染引擎计算，POI 与 nondocx 都不计算 ——
   * 本方法只写指令结构。简单域不带 {@code separate} 缓存段，打开时由渲染引擎即时填充； 需要 POI/文本抽取器也能读到域值时用 {@link
   * #addSimpleField(String, String)}（带缓存结果的五 run 形态）。
   *
   * <p><b>返回的 run</b> 承载 {@code <w:instrText>}，可对其链式设样式（域可见结果的样式由此 run 决定）。 注意该 run 的 {@link
   * Run#text()} 返回空串 —— 指令不是 {@code <w:t>}。
   *
   * <p><b>读侧。</b> 识别 / 解析已有域不在本方法范围，走 {@code raw()}。
   *
   * @param instruction 域指令（如 {@code "PAGE"}、{@code "NUMPAGES"}、{@code "DATE \\@ yyyy"}； 原样写入 {@code
   *     <w:instrText>}，不做语法校验；不能为 {@code null} 或空白）
   * @return 承载域指令的 run（可继续链式设样式）
   * @throws IllegalArgumentException 如果 {@code instruction} 为 {@code null} 或空白
   */
  public Run addSimpleField(String instruction) {
    Objects.requireNonNull(instruction, "instruction");
    if (instruction.isBlank()) {
      throw new IllegalArgumentException("instruction 不能为空白");
    }
    // run 1：begin
    XWPFRun beginRun = delegate.createRun();
    CTFldChar begin = beginRun.getCTR().addNewFldChar();
    begin.setFldCharType(STFldCharType.BEGIN);
    // run 2：instrText（返回这个）
    XWPFRun instrRun = delegate.createRun();
    instrRun.getCTR().addNewInstrText().setStringValue(instruction);
    // run 3：end
    XWPFRun endRun = delegate.createRun();
    CTFldChar end = endRun.getCTR().addNewFldChar();
    end.setFldCharType(STFldCharType.END);
    return new Run(instrRun);
  }

  /**
   * 在此段落末尾追加一个<b>带缓存结果</b>的简单域，并返回承载可见结果文本的 run。
   *
   * <p>与 {@link #addSimpleField(String)} 的区别只在结果段：无缓存版是三 run（begin / instrText / end），POI 与 nondocx
   * 的纯文本读侧读到的域值是<b>空</b>——渲染引擎（Word/WPS）打开时才即时计算；本重载写五 run 结构：
   *
   * <pre>{@code
   * <w:r><w:fldChar w:fldCharType="begin"/></w:r>     ← 域开始
   * <w:r><w:instrText> PAGE </w:instrText></w:r>       ← 域指令
   * <w:r><w:fldChar w:fldCharType="separate"/></w:r>   ← 指令/结果分隔
   * <w:r><w:t>2</w:t></w:r>                            ← 缓存结果（普通文本 run，返回它）
   * <w:r><w:fldChar w:fldCharType="end"/></w:r>        ← 域结束
   * }</pre>
   *
   * <p><b>为什么需要缓存结果。</b> 这是 Word 自己保存域的标准形态（separate 段是「上次渲染值」）： 非渲染读者（POI {@code
   * getText()}、nondocx {@link #text()}、各种文本抽取器）能读到值，Word/WPS 打开时按当前文档重算覆盖。 纯指令域在「页脚页码」这类场景下会让所有 POI
   * 系读者读出「第 页」（无数字）。缓存的准确性由调用方负责（nondocx 不计算域值——如 PAGE 域在多页文档里只有渲染引擎知道每页的值）。
   *
   * <p>返回<b>结果 run</b>（可链式设样式，域可见结果的格式由此 run 决定）；这与单参版返回指令 run 不同。
   *
   * @param instruction 域指令（如 {@code "PAGE"}；原样写入，不做语法校验；不能为 {@code null} 或空白）
   * @param cachedResult 缓存结果文本（如 {@code "1"}；不能为 {@code null} 或空白——写不进可见值的域没有意义，直接用单参版）
   * @return 承载缓存结果的 run（可继续链式设样式）
   * @throws IllegalArgumentException 如果任一参数为 {@code null} 或空白
   */
  public Run addSimpleField(String instruction, String cachedResult) {
    Objects.requireNonNull(instruction, "instruction");
    if (instruction.isBlank()) {
      throw new IllegalArgumentException("instruction 不能为空白");
    }
    Objects.requireNonNull(cachedResult, "cachedResult");
    if (cachedResult.isBlank()) {
      throw new IllegalArgumentException("cachedResult 不能为空白；无需缓存结果请用单参 addSimpleField");
    }
    // run 1：begin
    XWPFRun beginRun = delegate.createRun();
    CTFldChar begin = beginRun.getCTR().addNewFldChar();
    begin.setFldCharType(STFldCharType.BEGIN);
    // run 2：instrText
    XWPFRun instrRun = delegate.createRun();
    instrRun.getCTR().addNewInstrText().setStringValue(instruction);
    // run 3：separate（指令与缓存结果的边界）
    XWPFRun separateRun = delegate.createRun();
    CTFldChar separate = separateRun.getCTR().addNewFldChar();
    separate.setFldCharType(STFldCharType.SEPARATE);
    // run 4：缓存结果（普通 w:t，POI/文本抽取器可见）
    XWPFRun resultRun = delegate.createRun();
    resultRun.setText(cachedResult);
    // run 5：end
    XWPFRun endRun = delegate.createRun();
    CTFldChar end = endRun.getCTR().addNewFldChar();
    end.setFldCharType(STFldCharType.END);
    return new Run(resultRun);
  }

  /**
   * 在此段落末尾追加一个页码域（{@code PAGE}），并返回承载域指令的 run。
   *
   * <p>等价于 {@link #addSimpleField(String) addSimpleField("PAGE")}。页码域在 Word/WPS 打开时由
   * 渲染引擎填充当前页码。常用于页脚。
   *
   * @return 承载域指令的 run（可继续链式设样式）
   */
  public Run addPageNumberField() {
    return addSimpleField("PAGE");
  }

  /**
   * 在此段落末尾追加一个总页数域（{@code NUMPAGES}），并返回承载域指令的 run。
   *
   * <p>等价于 {@link #addSimpleField(String) addSimpleField("NUMPAGES")}。总页数域在 Word/WPS 打开时
   * 由渲染引擎填充文档总页数。常用于页脚「第 X 页 / 共 Y 页」的「共 Y 页」部分。
   *
   * @return 承载域指令的 run（可继续链式设样式）
   */
  public Run addPageCountField() {
    return addSimpleField("NUMPAGES");
  }

  /**
   * Removes the inline element at the given reading-order index.
   *
   * @param index reading-order index (0-based, into {@link #inlineElements()})
   * @throws IndexOutOfBoundsException if {@code index} is out of range
   */
  public void removeInlineElement(int index) {
    List<IRunElement> modeled = modeledIruns();
    if (index < 0 || index >= modeled.size()) {
      throw new IndexOutOfBoundsException(
          "inline element index "
              + index
              + " out of bounds (paragraph has "
              + modeled.size()
              + " inline elements)");
    }
    IRunElement target = modeled.get(index);
    // POI's removeRun(int) indexes into getRuns(), which holds run + hyperlink-run instances.
    // Locate the target by identity, then drop it at that position.
    List<XWPFRun> poiRuns = delegate.getRuns();
    int pos = -1;
    for (int i = 0; i < poiRuns.size(); i++) {
      if (poiRuns.get(i) == target) {
        pos = i;
        break;
      }
    }
    if (pos < 0) {
      throw new DocxOperationException(
          "Inline element at index " + index + " could not be located for removal", "paragraph");
    }
    delegate.removeRun(pos);
  }

  // ---------- paragraph-level style ----------

  /**
   * Applies a heading level to this paragraph and returns {@code this}. This sets the paragraph's
   * style to the matching built-in heading style ({@code Heading1} … {@code Heading6}).
   *
   * @param level the heading level (not {@code null})
   * @return this paragraph
   * @throws IllegalArgumentException if {@code level} is {@code null}
   */
  public Paragraph heading(HeadingLevel level) {
    Objects.requireNonNull(level, "level");
    delegate.setStyle(Mappers.toStyleId(level));
    return this;
  }

  /**
   * Clears any heading style from this paragraph (restoring it to body/non-heading text) and
   * returns {@code this}.
   *
   * @return this paragraph
   */
  public Paragraph clearHeading() {
    delegate.setStyle(null);
    return this;
  }

  /**
   * Returns this paragraph's heading level, or {@code null} if it is not a heading (including when
   * it carries a non-heading style).
   *
   * @return the heading level, or {@code null} if this is not a heading paragraph
   */
  public HeadingLevel heading() {
    return Mappers.headingFromStyle(delegate.getStyle());
  }

  /**
   * Sets the horizontal alignment and returns {@code this}.
   *
   * @param alignment the alignment (not {@code null})
   * @return this paragraph
   * @throws IllegalArgumentException if {@code alignment} is {@code null}
   */
  public Paragraph alignment(Alignment alignment) {
    Objects.requireNonNull(alignment, "alignment");
    delegate.setAlignment(Mappers.toPoi(alignment));
    return this;
  }

  /**
   * Returns the horizontal alignment. A paragraph with no explicit alignment is reported as {@link
   * Alignment#LEFT} (Word's default).
   *
   * @return the alignment (never {@code null})
   */
  public Alignment alignment() {
    return Mappers.fromPoi(delegate.getAlignment());
  }

  /**
   * 给此段落设置<b>纯色背景填充</b>底纹,并返回 {@code this} 以支持链式调用。
   *
   * <p><b>OOXML</b>:在段落属性 {@code <w:pPr>} 内写 {@code <w:shd w:val="clear" w:fill="...">}。
   *
   * <p><b>WPS/Word 兼容性</b>:本方法<b>强制 {@code w:val="clear"}</b>(纯背景色填充,跨引擎安全), 不暴露 {@code SOLID}(WPS
   * 渲染为黑块,见 {@code renderer-compatibility.md#shading-solid})。若需要其它图案, 使用 {@link
   * #shading(Shading)};若确实需要 SOLID 语义,走 {@link #raw()} 直接操纵 {@code CTShd}。
   *
   * <p>等价于 {@code shading(Shading.of(fill))}。覆盖此段落上已有的底纹。
   *
   * @param fill 背景色(十六进制 RGB 字符串,如 {@code "F1F5F9"},不带 {@code #};不能为 {@code null})
   * @return 此段落(链式)
   * @throws IllegalArgumentException 如果 {@code fill} 为 {@code null}
   */
  public Paragraph shading(String fill) {
    return shading(Shading.of(fill));
  }

  /**
   * 给此段落设置指定的底纹,并返回 {@code this} 以支持链式调用。
   *
   * <p>覆盖此段落上已有的底纹。{@link Shading} 的 {@code ShadingPattern} 枚举已排除 {@code SOLID}, 故本方法永远不产出 WPS
   * 黑块风险。
   *
   * @param shading 底纹值对象(不能为 {@code null})
   * @return 此段落(链式)
   * @throws IllegalArgumentException 如果 {@code shading} 为 {@code null}
   */
  public Paragraph shading(Shading shading) {
    Objects.requireNonNull(shading, "shading");
    ShadingNodes.applyToParagraph(delegate.getCTP(), shading);
    return this;
  }

  /**
   * 返回此段落的底纹。
   *
   * <p>每次访问都从委托重新读取。读取时 OOXML 中未在 nondocx 建模的图案(各种条纹/百分比/SOLID)归并为 {@code NIL};若需保留原始图案细节,走 {@link
   * #raw()} 直接读 {@code CTShd}。
   *
   * @return 底纹值对象;若未设底纹则返回 {@code null}
   */
  public Shading shading() {
    return ShadingNodes.readFromParagraph(delegate.getCTP());
  }

  /**
   * 移除此段落的底纹,并返回 {@code this} 以支持链式调用。
   *
   * <p>若未设底纹则无操作。
   *
   * @return 此段落(链式)
   */
  public Paragraph removeShading() {
    ShadingNodes.removeFromParagraph(delegate.getCTP());
    return this;
  }

  /**
   * Sets the left and first-line indentation (in twips, 1/20 of a point) and returns {@code this}.
   *
   * @param leftTwips the left indentation in twips
   * @param firstLineTwips the first-line indentation in twips (may be negative for a hanging
   *     indent)
   * @return this paragraph
   */
  public Paragraph indent(int leftTwips, int firstLineTwips) {
    delegate.setIndentationLeft(leftTwips);
    delegate.setIndentationFirstLine(firstLineTwips);
    return this;
  }

  /**
   * Returns the left indentation in twips, as stored on this paragraph.
   *
   * @return the left indentation in twips
   */
  public int indentationLeft() {
    return delegate.getIndentationLeft();
  }

  /**
   * Returns the first-line indentation in twips, as stored on this paragraph.
   *
   * @return the first-line indentation in twips
   */
  public int indentationFirstLine() {
    return delegate.getIndentationFirstLine();
  }

  /**
   * Sets the line spacing as a multiple of single-line height and returns {@code this}. For
   * example, {@code 1.0} is single spacing, {@code 1.5} is 1.5 lines, and {@code 2.0} is double.
   *
   * @param multiple the line spacing as a multiple of single-line height
   * @return this paragraph
   */
  public Paragraph lineSpacing(double multiple) {
    delegate.setSpacingBetween(multiple);
    return this;
  }

  /**
   * Returns the line spacing as a multiple of single-line height, or {@code -1.0} if line spacing
   * is not explicitly set on this paragraph.
   *
   * @return the line spacing multiple, or {@code -1.0} if unset
   */
  public double lineSpacing() {
    return delegate.getSpacingBetween();
  }

  // ---------- list membership ----------

  /**
   * Marks this paragraph as a member of a list of the given kind at the given 0-based nesting
   * level, and returns {@code this}. The level must be in the range {@code 0..8}. All paragraphs in
   * the same list kind share one numbering definition on the document; they differ only by nesting
   * level.
   *
   * @param kind the list kind (not {@code null})
   * @param level the 0-based nesting level ({@code 0..8})
   * @return this paragraph
   * @throws IllegalArgumentException if {@code kind} is {@code null} or {@code level} is out of
   *     range
   * @throws DocxOperationException if this paragraph is not attached to a document
   */
  public Paragraph list(ListKind kind, int level) {
    Objects.requireNonNull(kind, "kind");
    Numbering.apply(delegate, kind, level);
    return this;
  }

  /**
   * Removes list membership from this paragraph and returns {@code this}. After this call {@link
   * #listKind()} and {@link #listLevel()} report {@code null}.
   *
   * @return this paragraph
   */
  public Paragraph clearList() {
    Numbering.clear(delegate);
    return this;
  }

  /**
   * Returns the list kind this paragraph belongs to, or {@code null} if it is not part of any list.
   *
   * @return the list kind, or {@code null} if this paragraph is not a list member
   */
  public ListKind listKind() {
    return Numbering.kindOf(delegate);
  }

  /**
   * Returns the 0-based nesting level of this paragraph within its list, or {@code null} if it is
   * not part of any list. A list paragraph with no explicit level is reported as {@code 0}.
   *
   * @return the nesting level, or {@code null} if this paragraph is not a list member
   */
  public Integer listLevel() {
    return Numbering.levelOf(delegate);
  }

  // ---------- escape hatch ----------

  /**
   * Returns the underlying POI paragraph.
   *
   * <p>Modifications to the returned object affect the document immediately. Use with caution.
   *
   * @return the backing {@code XWPFParagraph} instance (same instance for the wrapper's lifetime)
   */
  public XWPFParagraph raw() {
    return delegate;
  }

  // ---------- content equality ----------

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof Paragraph)) {
      return false;
    }
    Paragraph that = (Paragraph) o;
    return java.util.Objects.equals(this.inlineElements(), that.inlineElements())
        && java.util.Objects.equals(this.heading(), that.heading())
        && this.alignment() == that.alignment()
        && this.indentationLeft() == that.indentationLeft()
        && this.indentationFirstLine() == that.indentationFirstLine()
        && Double.doubleToLongBits(this.lineSpacing())
            == Double.doubleToLongBits(that.lineSpacing())
        && java.util.Objects.equals(this.listKind(), that.listKind())
        && java.util.Objects.equals(this.listLevel(), that.listLevel())
        && java.util.Objects.equals(this.shading(), that.shading());
  }

  @Override
  public int hashCode() {
    return java.util.Objects.hash(
        inlineElements(),
        heading(),
        alignment(),
        indentationLeft(),
        indentationFirstLine(),
        lineSpacing(),
        listKind(),
        listLevel(),
        shading());
  }

  // ---------- internals ----------

  /**
   * Returns the modeled inline elements (runs and hyperlink runs) in reading order, excluding
   * inline constructs nondocx does not model (for example structured document tags). Re-derived on
   * each call so the resulting view stays live.
   */
  private List<IRunElement> modeledIruns() {
    List<IRunElement> modeled = new ArrayList<>();
    for (IRunElement element : delegate.getIRuns()) {
      // XWPFHyperlinkRun extends XWPFRun, so this also catches hyperlink runs and field runs.
      if (element instanceof XWPFRun) {
        modeled.add(element);
      }
    }
    return modeled;
  }

  /**
   * Wraps a POI inline element as a nondocx inline element. {@code XWPFHyperlinkRun} is checked
   * before {@code XWPFRun} because the former subclasses the latter. A plain run that carries an
   * embedded picture is surfaced as an {@link Image}; otherwise it is surfaced as a {@link Run}.
   */
  private static InlineElement wrap(IRunElement element) {
    if (element instanceof XWPFHyperlinkRun) {
      return new Hyperlink((XWPFHyperlinkRun) element);
    }
    if (element instanceof XWPFRun) {
      XWPFRun run = (XWPFRun) element;
      if (!run.getEmbeddedPictures().isEmpty()) {
        return new Image(run.getEmbeddedPictures().get(0));
      }
    }
    return new Run((XWPFRun) element);
  }
}
