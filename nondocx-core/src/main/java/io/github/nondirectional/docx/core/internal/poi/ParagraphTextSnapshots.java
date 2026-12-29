package io.github.nondirectional.docx.core.internal.poi;

import io.github.nondirectional.docx.core.api.table.Row;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.xmlbeans.XmlCursor;

/**
 * Internal API — subject to change without notice.
 *
 * <p>从 XML 读取段落正文，包含 POI 活视图可能遗漏的插入修订和内容控件。只用于检查内容，不修改缓存。 快照与活视图的段落数和文字偏移可能不同，不能用作写入坐标。
 */
public final class ParagraphTextSnapshots {

  private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

  // 只下钻正文容器。跳过删除、移出、属性历史、嵌套表格和文本框。
  private static final Set<String> TEXT_CONTAINERS =
      Set.of(
          "sdt",
          "sdtContent",
          "customXml",
          "smartTag",
          "ins",
          "moveTo",
          "hyperlink",
          "fldSimple",
          "r");

  private ParagraphTextSnapshots() {}

  /** 读取单段正文，包括尚未进入活视图的文字。 */
  public static String read(Paragraph paragraph) {
    try (XmlCursor cursor = paragraph.raw().getCTP().newCursor()) {
      StringBuilder text = new StringBuilder();
      collectTexts(cursor, List.of(), text);
      return text.toString();
    }
  }

  /** 按 XML 顺序读取行内各段。行或单元格的删除修订仍可撤销，检查标记时必须包含这些格中的正文。 */
  public static List<String> read(Row row) {
    List<String> texts = new ArrayList<>();
    try (XmlCursor cursor = row.raw().getCtRow().newCursor()) {
      collectTexts(cursor, texts, null);
    }
    return List.copyOf(texts);
  }

  private static void collectTexts(XmlCursor cursor, List<String> texts, StringBuilder paragraph) {
    if (!cursor.toFirstChild()) {
      return;
    }
    do {
      if (!W.equals(cursor.getName().getNamespaceURI())) {
        continue;
      }
      String name = cursor.getName().getLocalPart();
      cursor.push();
      if ("p".equals(name) && paragraph == null) {
        StringBuilder text = new StringBuilder();
        collectTexts(cursor, texts, text);
        texts.add(text.toString());
      } else if (TEXT_CONTAINERS.contains(name) || ("tc".equals(name) && paragraph == null)) {
        collectTexts(cursor, texts, paragraph);
      } else if (paragraph != null) {
        switch (name) {
          case "t":
            paragraph.append(cursor.getTextValue());
            break;
          case "br":
          case "cr":
            paragraph.append('\n');
            break;
          case "tab":
          case "ptab":
            paragraph.append('\t');
            break;
          default:
            break;
        }
      }
      cursor.pop();
    } while (cursor.toNextSibling());
  }
}
