package io.github.nondirectional.docx.core.internal.poi;

import static java.util.Map.entry;

import io.github.nondirectional.docx.core.api.exception.UnsupportedFeatureException;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import java.util.Map;
import java.util.Set;
import javax.xml.namespace.QName;
import org.apache.xmlbeans.XmlCursor;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRow;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * Internal API — subject to change without notice.
 *
 * <p>整段删除与表格重复行的普通文本结构检查和副本段落标识清理。POI 的行、单元格及段落视图可能跳过标记，检查直接遍历底层 XML。
 */
public final class PlainTextStructures {

  private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
  private static final QName PARA_ID =
      QName.valueOf("{http://schemas.microsoft.com/office/word/2010/wordml}paraId");

  // 属性树也可能含有修订（如 trPr/ins、tcPr/cellMerge、pPr/rPr/del）。逐层限定子元素，未列出的节点只能是叶子。
  private static final Map<String, Set<String>> CHILDREN =
      Map.ofEntries(
          entry("tr", Set.of("tblPrEx", "trPr", "tc")),
          entry("tc", Set.of("tcPr", "p")),
          entry("p", Set.of("pPr", "r")),
          entry("r", Set.of("rPr", "t")),
          entry(
              "tblPrEx",
              names("tblW jc tblCellSpacing tblInd tblBorders shd tblLayout tblCellMar tblLook")),
          entry(
              "trPr",
              names(
                  "cnfStyle divId gridBefore gridAfter wBefore wAfter cantSplit trHeight tblHeader tblCellSpacing jc hidden")),
          entry(
              "tcPr",
              names(
                  "cnfStyle tcW gridSpan hMerge tcBorders shd noWrap tcMar textDirection tcFitText vAlign hideMark")),
          entry("tblBorders", names("top left start bottom right end insideH insideV")),
          entry("tcBorders", names("top left start bottom right end insideH insideV tl2br tr2bl")),
          entry("tblCellMar", names("top left start bottom right end")),
          entry("tcMar", names("top left start bottom right end")),
          entry(
              "pPr",
              names(
                  "pStyle keepNext keepLines pageBreakBefore framePr widowControl numPr suppressLineNumbers pBdr shd tabs "
                      + "suppressAutoHyphens kinsoku wordWrap overflowPunct topLinePunct autoSpaceDE autoSpaceDN bidi adjustRightInd "
                      + "snapToGrid spacing ind contextualSpacing mirrorIndents suppressOverlap jc textDirection textAlignment "
                      + "textboxTightWrap outlineLvl divId cnfStyle rPr")),
          entry("numPr", Set.of("ilvl", "numId")),
          entry("pBdr", names("top left bottom right between bar")),
          entry("tabs", Set.of("tab")),
          entry(
              "rPr",
              names(
                  "rStyle rFonts b bCs i iCs caps smallCaps strike dstrike outline shadow emboss imprint noProof snapToGrid "
                      + "vanish webHidden color spacing w kern position sz szCs highlight u effect bdr shd fitText vertAlign rtl cs em "
                      + "lang eastAsianLayout specVanish oMath")));

  private PlainTextStructures() {}

  private static Set<String> names(String names) {
    return Set.of(names.split(" "));
  }

  private static final Set<String> REVISIONS =
      names(
          "ins del moveFrom moveTo cellIns cellDel cellMerge pPrChange rPrChange tcPrChange trPrChange numberingChange");

  /** 段内范围校验看不到外层存亡修订。只检查当前段、格、行的属性，不连带拒绝旁边的独立单元格。 */
  public static void validateUnrevisedContext(Paragraph paragraph) {
    Node node = paragraph.raw().getCTP().getDomNode();
    while (node != null && W.equals(node.getNamespaceURI())) {
      String name = node.getLocalName();
      if (!"p".equals(name) && !"tc".equals(name) && !"tr".equals(name)) {
        break;
      }
      String properties = name + "Pr";
      for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
        if (properties.equals(child.getLocalName()) && W.equals(child.getNamespaceURI())) {
          rejectRevisions(child);
        }
      }
      node = node.getParentNode();
    }
  }

  private static void rejectRevisions(Node properties) {
    for (Node child = properties.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (!W.equals(child.getNamespaceURI())) {
        continue;
      }
      String name = child.getLocalName();
      if (REVISIONS.contains(name)) {
        throw new UnsupportedFeatureException("段落或所属单元格、表格行存在修订 w:" + name + "，请先处理修订");
      }
      if ("rPr".equals(name) || "numPr".equals(name)) {
        rejectRevisions(child);
      }
    }
  }

  /** 整段移除会连同段落属性和锚点一起丢弃，必须检查整个子树。 */
  public static void validateRemovable(Paragraph paragraph) {
    validateChildren(paragraph.raw().getCTP().getDomNode(), "p");
  }

  /** 只读检查整行，包含没有待编辑文字的段落。 */
  public static void validate(CTRow row) {
    validateChildren(row.getDomNode(), "tr");
  }

  private static void validateChildren(Node parent, String name) {
    Set<String> allowed = CHILDREN.getOrDefault(name, Set.of());
    for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (child.getNodeType() != Node.ELEMENT_NODE) {
        continue;
      }
      String local = child.getLocalName();
      if (!W.equals(child.getNamespaceURI()) || !allowed.contains(local)) {
        throw new UnsupportedFeatureException(
            "普通结构不支持 " + name + " 中的 " + child.getNodeName() + " 节点，请调整行结构或使用 raw() 处理");
      }
      if ("tc".equals(local) && ((Element) child).hasAttributeNS(W, "id")) {
        throw new UnsupportedFeatureException("重复行含带标识 w:id 的单元格，请使用 raw() 处理单元格引用");
      }
      validateChildren(child, local);
    }
  }

  /** 仅对已通过检查的副本调用，所有段落都在直接子单元格中。 */
  public static void removeParagraphIds(CTRow copy) {
    for (var cell : copy.getTcList()) {
      for (var paragraph : cell.getPList()) {
        try (XmlCursor cursor = paragraph.newCursor()) {
          cursor.removeAttribute(PARA_ID);
        }
      }
    }
  }
}
