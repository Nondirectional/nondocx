package io.github.nondirectional.docx.core.internal.poi;

import io.github.nondirectional.docx.core.api.exception.DocxException;
import io.github.nondirectional.docx.core.api.exception.DocxOperationException;
import io.github.nondirectional.docx.core.api.exception.UnsupportedFeatureException;
import io.github.nondirectional.docx.core.api.text.Run;
import java.util.ArrayList;
import java.util.List;
import javax.xml.namespace.QName;
import org.apache.poi.xwpf.usermodel.IRunElement;
import org.apache.poi.xwpf.usermodel.XWPFHyperlinkRun;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFParagraphCacheBridge;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.xmlbeans.XmlCursor;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTText;

/**
 * Internal API — subject to change without notice.
 *
 * <p>普通文本范围（{@code [start, end)}，UTF-16 半开区间）的只读映射校验与原位局部写回。
 *
 * <p><b>为什么独立于 tracked 范围删除：</b>普通替换不能重建整段或整树复制 run——范围外独立 run 的 {@code XWPFRun} 包装实例必须保持（{@code
 * RunRef} 按对象身份解析），被命中 run 拆出的前后缀与片段各自持有独立深拷贝的 {@code rPr}。本类只在内存映射与 XML 节点上操作，不缓存任何段落状态，也不产生修订 ID。
 */
public final class ParagraphTextRanges {

  private static final String W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
  private static final QName R_QNAME = new QName(W_NS, "r");

  private ParagraphTextRanges() {}

  /** 只读校验当前范围与段落结构；不写入、不缓存、不分配修订 ID。 */
  public static void validate(XWPFParagraph paragraph, int start, int end) {
    map(paragraph, start, end);
  }

  /** 纯文字普通范围替换：命中完全落在一个普通 run 时原位改文字并返回该 run；跨 run 时在原位置写入「前缀 + 新文字 + 后缀」并返回承载新文字的 run。 */
  public static Run replacePlain(XWPFParagraph paragraph, int start, int end, String text) {
    requireText(text, "text");
    try {
      Mapping m = map(paragraph, start, end);
      int firstIndex = m.consumedIndices.get(0);
      int lastIndex = m.consumedIndices.get(m.consumedIndices.size() - 1);
      String prefix = prefixOf(m, firstIndex, start);
      String suffix = suffixOf(m, lastIndex, end);

      if (m.consumedIndices.size() == 1) {
        CTR ctr = m.plainCtrs.get(firstIndex);
        // 单 run 原位改 w:t：保留同一 XWPFRun 实例与完整 rPr，前后缀与新文字共享原 run 样式。
        for (int i = ctr.sizeOfTArray() - 1; i >= 0; i--) {
          ctr.removeT(i);
        }
        setTextValue(ctr.addNewT(), prefix + text + suffix);
        XWPFRun cached = findIrunWrapper(paragraph, ctr);
        return new Run(cached != null ? cached : new XWPFRun(ctr, paragraph));
      }

      CTRPr rprFirst = copyRpr(m.plainCtrs.get(firstIndex));
      CTRPr rprLast = copyRpr(m.plainCtrs.get(lastIndex));
      List<NodeSpec> specs = new ArrayList<>();
      if (!prefix.isEmpty()) {
        specs.add(new NodeSpec(prefix, rprFirst));
      }
      int pieceSlot = specs.size();
      specs.add(new NodeSpec(text, rprFirst));
      if (!suffix.isEmpty()) {
        specs.add(new NodeSpec(suffix, rprLast));
      }
      List<XWPFRun> wrappers = writeSpan(paragraph, m, specs);
      return new Run(wrappers.get(pieceSlot));
    } catch (DocxException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new DocxOperationException(
          "普通文本范围替换失败", "[" + start + "," + end + ") " + e.getMessage(), e);
    }
  }

  /** 多片段普通范围替换：每个输入片段独占一个新 run（即使只有一个片段也隔开前后缀），返回顺序即阅读顺序；所有片段继承命中起点 run 的完整 {@code rPr}。 */
  public static List<Run> replacePieces(
      XWPFParagraph paragraph, int start, int end, List<String> texts) {
    requireTexts(texts);
    try {
      Mapping m = map(paragraph, start, end);
      int firstIndex = m.consumedIndices.get(0);
      int lastIndex = m.consumedIndices.get(m.consumedIndices.size() - 1);
      String prefix = prefixOf(m, firstIndex, start);
      String suffix = suffixOf(m, lastIndex, end);

      CTRPr rprFirst = copyRpr(m.plainCtrs.get(firstIndex));
      CTRPr rprLast = copyRpr(m.plainCtrs.get(lastIndex));
      List<NodeSpec> specs = new ArrayList<>();
      if (!prefix.isEmpty()) {
        specs.add(new NodeSpec(prefix, rprFirst));
      }
      int firstPieceSlot = specs.size();
      for (String piece : texts) {
        // 每个片段单独复制 rPr（在写入时逐份 copy），前一片段加粗不会传染下一片段
        specs.add(new NodeSpec(piece, rprFirst));
      }
      if (!suffix.isEmpty()) {
        specs.add(new NodeSpec(suffix, rprLast));
      }

      List<XWPFRun> wrappers = writeSpan(paragraph, m, specs);
      List<Run> result = new ArrayList<>(texts.size());
      for (int i = 0; i < texts.size(); i++) {
        result.add(new Run(wrappers.get(firstPieceSlot + i)));
      }
      return java.util.Collections.unmodifiableList(result);
    } catch (DocxException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new DocxOperationException(
          "普通文本范围替换失败", "[" + start + "," + end + ") " + e.getMessage(), e);
    }
  }

  // ==================== 内部实现 ====================

  private static String prefixOf(Mapping m, int firstIndex, int start) {
    int runStart = m.plainRunStarts.get(firstIndex);
    return m.plainRunTexts.get(firstIndex).substring(0, start - runStart);
  }

  private static String suffixOf(Mapping m, int lastIndex, int end) {
    int runStart = m.plainRunStarts.get(lastIndex);
    String runText = m.plainRunTexts.get(lastIndex);
    return runText.substring(end - runStart);
  }

  /** 在首个被消费 run 之前按序插入所有新 run、移除全部被消费 run，并局部同步 POI 缓存。 */
  private static List<XWPFRun> writeSpan(XWPFParagraph paragraph, Mapping m, List<NodeSpec> specs) {
    CTR anchorCtr = m.plainCtrs.get(m.consumedIndices.get(0));
    List<CTR> insertedCtrs = new ArrayList<>(specs.size());
    for (NodeSpec spec : specs) {
      CTR created = insertPlainRunBefore(anchorCtr, spec.style, spec.text);
      insertedCtrs.add(created);
    }

    List<CTR> consumedCtrs = new ArrayList<>(m.consumedIndices.size());
    for (int index : m.consumedIndices) {
      CTR consumed = m.plainCtrs.get(index);
      consumedCtrs.add(consumed);
      XmlCursor rc = consumed.newCursor();
      try {
        rc.removeXml();
      } finally {
        rc.dispose();
      }
    }

    return XWPFParagraphCacheBridge.replacePlainTextRunSpan(paragraph, consumedCtrs, insertedCtrs);
  }

  /** 在锚点 CTR 紧前插入一个新普通 run（无 moveXml、不断连），复制 rPr 模板并设置带 xml:space 的文本。 */
  private static CTR insertPlainRunBefore(CTR anchorCtr, CTRPr rprTemplate, String text) {
    XmlCursor cur = anchorCtr.newCursor();
    CTR created;
    try {
      cur.insertElement(R_QNAME);
      if (!cur.toPrevSibling()) {
        throw new IllegalStateException("插入新 run 后定位失败");
      }
      created = (CTR) cur.getObject();
    } finally {
      cur.dispose();
    }
    if (rprTemplate != null) {
      created.setRPr((CTRPr) rprTemplate.copy());
    }
    setTextValue(created.addNewT(), text);
    return created;
  }

  /** 只读构建范围映射并做全部预检。 */
  private static Mapping map(XWPFParagraph paragraph, int start, int end) {
    String paragraphText = paragraph.getText();
    if (start < 0 || end <= start || end > paragraphText.length()) {
      throw new DocxOperationException(
          "普通文本范围无效:[" + start + "," + end + "),当前文本长度=" + paragraphText.length(), "paragraph");
    }
    rejectSurrogateSplit(paragraphText, start, "start");
    rejectSurrogateSplit(paragraphText, end, "end");

    CTP ctp = paragraph.getCTP();
    List<CTR> plainCtrs = new ArrayList<>();
    List<String> plainRunTexts = new ArrayList<>();
    List<Integer> plainRunStarts = new ArrayList<>();
    List<Integer> commentMarkerOffsets = new ArrayList<>();
    java.util.IdentityHashMap<CTR, Boolean> directRunCtrs = new java.util.IdentityHashMap<>();
    StringBuilder joined = new StringBuilder();

    XmlCursor child = ctp.newCursor();
    try {
      if (child.toFirstChild()) {
        do {
          if (child.getName() == null || !W_NS.equals(child.getName().getNamespaceURI())) {
            throw new UnsupportedFeatureException("段落包含非正文命名空间的子节点，无法安全映射普通文本范围；请改用 raw()");
          }
          String local = child.getName().getLocalPart();
          switch (local) {
            case "pPr":
              break;
            case "commentRangeStart":
            case "commentRangeEnd":
              commentMarkerOffsets.add(joined.length());
              break;
            case "r":
              CTR ctr = (CTR) child.getObject();
              directRunCtrs.put(ctr, Boolean.TRUE);
              if (isPureCommentReferenceRun(ctr)) {
                // 零宽批注引用 run：保留在 XML 原处，不进文本映射、不复制进替换片段
                break;
              }
              requirePureTextRunChildren(ctr, local);
              String runText = textOfRun(ctr);
              plainRunStarts.add(joined.length());
              plainRunTexts.add(runText);
              plainCtrs.add(ctr);
              joined.append(runText);
              break;
            case "hyperlink":
              throw new UnsupportedFeatureException(
                  "段落含超链接（w:hyperlink），普通文本范围操作不支持修改链接所在段落；请改用 raw() 或选择普通文本段落");
            case "fldSimple":
              throw new UnsupportedFeatureException("段落含域（w:fldSimple），普通文本范围操作不支持；请改用 raw()");
            case "ins":
            case "del":
            case "moveFrom":
            case "moveTo":
              throw new UnsupportedFeatureException(
                  "段落含既有修订标记（w:" + local + "），普通文本范围操作不跨越现有修订；请先在修订上操作或选择普通文本段落");
            default:
              throw new UnsupportedFeatureException(
                  "段落含不支持的内联或控制节点 <w:" + local + ">，普通文本范围操作仅支持普通文本 run 与整段批注标记");
          }
        } while (child.toNextSibling());
      }
    } finally {
      child.dispose();
    }

    for (Integer markerOffset : commentMarkerOffsets) {
      if (start < markerOffset && markerOffset < end) {
        throw new UnsupportedFeatureException("目标范围跨越批注锚点边界，普通文本范围操作拒绝跨越批注边界");
      }
    }

    if (!paragraphText.contentEquals(joined)) {
      throw new UnsupportedFeatureException("段落文本无法一一映射到普通文本 run（可能含图片、域、隐藏文本或未建模内联内容），拒绝执行普通范围替换");
    }

    // 缓存一致性核对：iruns 只能包含本段直接子 <w:r> 的普通 XWPFRun（不能是超链接 run、SDT 或修订包装内 run）。
    for (IRunElement element : paragraph.getIRuns()) {
      if (!(element instanceof XWPFRun) || element instanceof XWPFHyperlinkRun) {
        throw new UnsupportedFeatureException("段落含超链接、SDT 等非普通 run 内联元素，无法安全映射普通文本范围；请改用 raw()");
      }
      if (!directRunCtrs.containsKey(((XWPFRun) element).getCTR())) {
        throw new UnsupportedFeatureException("段落 run 缓存含修订包装内的 run 或非直接子级 run，无法安全映射普通文本范围");
      }
    }

    List<Integer> consumedIndices = new ArrayList<>();
    for (int i = 0; i < plainCtrs.size(); i++) {
      int runStart = plainRunStarts.get(i);
      int runEnd = runStart + plainRunTexts.get(i).length();
      if (runEnd <= runStart) {
        continue; // 空 run 不计入字符偏移，未命中内容保持
      }
      if (runStart < end && start < runEnd) {
        CTRPr rpr = plainCtrs.get(i).getRPr();
        if (rpr != null && rpr.isSetRPrChange()) {
          throw new UnsupportedFeatureException(
              "目标范围包含带既有格式修订（w:rPrChange）的 run，为避免复制修订 ID 拒绝普通范围操作");
        }
        consumedIndices.add(i);
      }
    }
    if (consumedIndices.isEmpty()) {
      throw new DocxOperationException(
          "普通文本范围未映射到任何非空正文 run:[" + start + "," + end + ")", "paragraph");
    }
    return new Mapping(plainCtrs, plainRunTexts, plainRunStarts, consumedIndices);
  }

  private static void requirePureTextRunChildren(CTR ctr, String local) {
    XmlCursor c = ctr.newCursor();
    try {
      if (c.toFirstChild()) {
        do {
          if (c.getName() == null || !W_NS.equals(c.getName().getNamespaceURI())) {
            throw new UnsupportedFeatureException("普通 run 含非正文命名空间子节点，无法安全切片");
          }
          String childLocal = c.getName().getLocalPart();
          if (!"rPr".equals(childLocal) && !"t".equals(childLocal)) {
            throw new UnsupportedFeatureException(
                "普通文本范围操作不支持含 <w:"
                    + childLocal
                    + "> 的 run（仅支持纯文本 w:t run；图片、域、制表符或特殊控制节点请用 raw()）");
          }
        } while (c.toNextSibling());
      }
    } finally {
      c.dispose();
    }
  }

  /**
   * 是否为不承载正文的零宽批注引用 run（含 commentReference 且无 w:t/delText）。
   *
   * <p>这类 run 作为零宽结构原样保留（不删、不改、不复制进替换片段）；若它因内部嵌套标记而在段落 {@code text()} 中贡献非零文本， 后续 {@code
   * paragraphText == joined} 比对会安全拒绝映射。
   */
  public static boolean isPureCommentReferenceRun(CTR ctr) {
    return ctr.sizeOfCommentReferenceArray() > 0
        && ctr.sizeOfTArray() == 0
        && ctr.sizeOfDelTextArray() == 0;
  }

  private static XWPFRun findIrunWrapper(XWPFParagraph paragraph, CTR target) {
    for (IRunElement element : paragraph.getIRuns()) {
      if (element instanceof XWPFRun && ((XWPFRun) element).getCTR() == target) {
        return (XWPFRun) element;
      }
    }
    return null;
  }

  private static String textOfRun(CTR ctr) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < ctr.sizeOfTArray(); i++) {
      String value = ctr.getTArray(i).getStringValue();
      if (value != null) {
        sb.append(value);
      }
    }
    return sb.toString();
  }

  private static CTRPr copyRpr(CTR ctr) {
    CTRPr rpr = ctr.getRPr();
    return rpr == null ? null : (CTRPr) rpr.copy();
  }

  private static void setTextValue(CTText text, String value) {
    text.setStringValue(value);
    if (!value.isEmpty()
        && (Character.isWhitespace(value.charAt(0))
            || Character.isWhitespace(value.charAt(value.length() - 1)))) {
      text.setSpace(org.apache.xmlbeans.impl.xb.xmlschema.SpaceAttribute.Space.PRESERVE);
    }
  }

  private static void rejectSurrogateSplit(String value, int offset, String name) {
    if (offset > 0
        && offset < value.length()
        && Character.isHighSurrogate(value.charAt(offset - 1))
        && Character.isLowSurrogate(value.charAt(offset))) {
      throw new DocxOperationException(
          "普通文本范围的 " + name + " 不能落在 Unicode 代理对中间（偏移 " + offset + "）", "paragraph");
    }
  }

  private static void requireText(String text, String name) {
    if (text == null) {
      throw new DocxOperationException(name + " 不能为 null", "paragraph");
    }
    if (text.isEmpty()) {
      throw new DocxOperationException(name + " 不能为空串（纯删除请用 deleteTrackedRange）", "paragraph");
    }
  }

  private static void requireTexts(List<String> texts) {
    if (texts == null) {
      throw new DocxOperationException("texts 不能为 null", "paragraph");
    }
    if (texts.isEmpty()) {
      throw new DocxOperationException("texts 不能为空列表", "paragraph");
    }
    for (String text : texts) {
      requireText(text, "texts 元素");
    }
  }

  private static final class Mapping {

    final List<CTR> plainCtrs;
    final List<String> plainRunTexts;
    final List<Integer> plainRunStarts;
    final List<Integer> consumedIndices;

    Mapping(
        List<CTR> plainCtrs,
        List<String> plainRunTexts,
        List<Integer> plainRunStarts,
        List<Integer> consumedIndices) {
      this.plainCtrs = plainCtrs;
      this.plainRunTexts = plainRunTexts;
      this.plainRunStarts = plainRunStarts;
      this.consumedIndices = consumedIndices;
    }
  }

  private static final class NodeSpec {

    final String text;
    final CTRPr style;

    NodeSpec(String text, CTRPr style) {
      this.text = text;
      this.style = style;
    }
  }
}
