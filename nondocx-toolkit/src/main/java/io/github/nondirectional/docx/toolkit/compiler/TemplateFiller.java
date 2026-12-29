package io.github.nondirectional.docx.toolkit.compiler;

import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.exception.UnsupportedFeatureException;
import io.github.nondirectional.docx.core.api.table.Cell;
import io.github.nondirectional.docx.core.api.table.Row;
import io.github.nondirectional.docx.core.api.table.Table;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.core.internal.poi.ParagraphTextSnapshots;
import io.github.nondirectional.docx.core.internal.poi.PlainTextStructures;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模板填充引擎：把「mustache 子集」数据填进当前文档的占位符（docs/11 §3.6 模板优先路线）。
 *
 * <p><b>语法（v1 子集，不支嵌套）：</b>
 *
 * <ul>
 *   <li>{@code {{key}}}——值替换（String/Number/Boolean）。Word 常把占位符拆进多个 run （拼写检查/rsid 边界），本引擎按 {@code
 *       paragraph.text()} 定位并倒序局部替换，空值字符串删除范围，未命中字符保留原有格式。
 *   <li>{@code {{#key}}…{{/key}}} 整段标记——<b>段落级条件块</b>：key 为 falsy（false/缺失/空列表/空串） 时删除块内全部段落，truthy
 *       时保留内容（标记行总是删除）。
 *   <li><b>表格行级重复</b>：任一单元格文本含 {@code {{#key}}} 的行是模板行；data[key] 为列表时 按元素复制（core {@code
 *       Table.copyRepeatableRowTo} XML 深拷贝，保留单元格底纹/边框/行属性）， 行内 {@code {{field}}} 优先取元素字段、回退外层
 *       data，标量元素用 {@code {{.}}}； 空列表删行；key 缺失/非列表保留原样并记 warning。
 * </ul>
 *
 * <p>普通缺键仅保留该字段。列表有缺项则保留整行。无法安全写入的段落或重复行保留并给出警告。 页眉页脚、跨段字段、嵌套区段不在支持范围内。执行异常向调用方传播，工具层负责批次恢复。
 */
public final class TemplateFiller {

  /** 整段起始标记：{{#key}}。 */
  private static final Pattern SECTION_START =
      Pattern.compile("^\\{\\{\\s*#\\s*([\\w.-]+)\\s*\\}\\}$");

  /** 整段结束标记：{{/key}}。 */
  private static final Pattern SECTION_END =
      Pattern.compile("^\\{\\{\\s*/\\s*([\\w.-]+)\\s*\\}\\}$");

  /** 一次扫描取得标记和字段在同一段原文中的位置。 */
  private static final Pattern TOKEN =
      Pattern.compile("\\{\\{\\s*(?:([#/])\\s*)?([\\w.-]+)\\s*\\}\\}");

  private TemplateFiller() {}

  /** 填充结果计数。 */
  public static final class FillResult {

    private final int placeholdersFilled;
    private final int rowsExpanded;
    private final int paragraphsDropped;
    private final List<String> warnings;
    private final boolean writeApplied;
    private final String retryHint;

    FillResult(
        int placeholdersFilled, int rowsExpanded, int paragraphsDropped, List<String> warnings) {
      this(
          placeholdersFilled,
          rowsExpanded,
          paragraphsDropped,
          warnings,
          placeholdersFilled > 0 || rowsExpanded > 0 || paragraphsDropped > 0);
    }

    FillResult(
        int placeholdersFilled,
        int rowsExpanded,
        int paragraphsDropped,
        List<String> warnings,
        boolean writeApplied) {
      this(placeholdersFilled, rowsExpanded, paragraphsDropped, warnings, writeApplied, "");
    }

    private FillResult(
        int placeholdersFilled,
        int rowsExpanded,
        int paragraphsDropped,
        List<String> warnings,
        boolean writeApplied,
        String retryHint) {
      this.retryHint = retryHint;
      this.placeholdersFilled = placeholdersFilled;
      this.rowsExpanded = rowsExpanded;
      this.paragraphsDropped = paragraphsDropped;
      this.warnings = List.copyOf(warnings);
      this.writeApplied = writeApplied;
    }

    /**
     * 本次填充是否实际触发了文档写入（段落改写、删段、复制行或删行）。
     *
     * <p>独立于上述三项业务计数：空列表删模板行时计数可以全为 0，但本字段仍为 true； 仅缺键警告且未发生任何写调用时为 false。
     */
    public boolean writeApplied() {
      return writeApplied;
    }

    /** 完成值替换的占位符个数。 */
    public int placeholdersFilled() {
      return placeholdersFilled;
    }

    /** 表格模板行复制出的行数。 */
    public int rowsExpanded() {
      return rowsExpanded;
    }

    /** 条件块删除的段落数（含标记行）。 */
    public int paragraphsDropped() {
      return paragraphsDropped;
    }

    /** 首条需要补交数据或调整模板的提示。正常删除空列表不触发此提示。 */
    public String retryHint() {
      return retryHint;
    }

    /** 宽容降级警告（缺 key / 非列表 / 无结束标记等）。 */
    public List<String> warnings() {
      return warnings;
    }
  }

  /** 填充过程中的可变计数。 */
  private static final class Counters {

    int filled;
    int rows;
    int dropped;
    boolean writeApplied;
    String retryHint = "";
    final List<String> warnings = new ArrayList<>();

    void warn(String message) {
      if (retryHint.isEmpty()) {
        retryHint = message;
      }
      notice(message);
    }

    void notice(String message) {
      if (warnings.size() < 50) {
        warnings.add(message);
      }
    }
  }

  /**
   * 对文档应用模板数据。
   *
   * @param doc 活文档（原地修改）
   * @param data 键值数据（String/Number/Boolean 值；列表值驱动条件块与表格模板行）
   * @return 填充结果计数与警告
   */
  public static FillResult fill(Document doc, Map<String, Object> data) {
    Counters c = new Counters();
    fillBody(doc, data, c);
    fillTables(doc, data, c);
    return new FillResult(c.filled, c.rows, c.dropped, c.warnings, c.writeApplied, c.retryHint);
  }

  // ==================== 正文：条件块 + 值替换 ====================

  private static void fillBody(Document doc, Map<String, Object> data, Counters c) {
    List<Paragraph> paras = doc.paragraphs();
    TreeSet<Integer> drop = new TreeSet<>();
    int i = 0;
    while (i < paras.size()) {
      Paragraph paragraph = paras.get(i);
      String text = paragraph.text();
      String actual = ParagraphTextSnapshots.read(paragraph);
      // 优先按 XML 中完整的键配对。活视图可能缺失全部标记或只显示键的一部分。
      String key = openingKey(actual);
      if (key == null && !actual.equals(text)) {
        key = openingKey(text);
      }
      if (key != null) {
        int end = findSectionEnd(paras, i + 1, key);
        if (end < 0) {
          c.warn("正文段落[" + i + "] 条件块 {{#" + key + "}} 缺结束标记 {{/" + key + "}}，保留标记，请调整模板结构");
          i++;
          continue;
        }
        // 匹配到的标记段会被整段删除，必须先确认两个边界在 XML 中也独占普通段落。
        if (!safeMarker(paras.get(i), i, key, c) || !safeMarker(paras.get(end), end, key, c)) {
          i = end + 1;
          continue;
        }
        boolean keep = truthy(data.get(key));
        drop.add(i);
        drop.add(end);
        if (keep) {
          for (int k = i + 1; k < end; k++) {
            Paragraph inner = paras.get(k);
            fillBodyParagraph(inner, inner.text(), ParagraphTextSnapshots.read(inner), k, data, c);
          }
        } else {
          for (int k = i + 1; k < end; k++) {
            drop.add(k);
          }
        }
        c.dropped += keep ? 2 : (end - i + 1);
        i = end + 1;
        continue;
      }
      fillBodyParagraph(paragraph, text, actual, i, data, c);
      i++;
    }
    // 自底向上删除，低索引不受影响
    for (Integer index : drop.descendingSet()) {
      doc.removeParagraph(index);
      c.writeApplied = true;
    }
  }

  private static String openingKey(String text) {
    Matcher start = SECTION_START.matcher(text.trim());
    return start.matches() ? start.group(1) : null;
  }

  private static boolean safeMarker(Paragraph p, int index, String key, Counters c) {
    String text = p.text();
    String warning = "正文段落[" + index + "] 条件块 " + key + " 整块保留，需调整模板结构。";
    if (!text.equals(ParagraphTextSnapshots.read(p))) {
      c.warn(warning + "标记与文档内容不一致，请保存并重开后核对");
      return false;
    }
    try {
      PlainTextStructures.validateRemovable(p);
      p.validateTextRange(0, text.length());
      return true;
    } catch (UnsupportedFeatureException ex) {
      c.warn(warning + ex.getMessage());
      return false;
    }
  }

  private static boolean closesSection(String text, String key) {
    Matcher end = SECTION_END.matcher(text.trim());
    return end.matches() && end.group(1).equals(key);
  }

  /** 任一视图出现结束标记即停止，避免越过隐藏的结束标记误删下一个同名区段。 */
  private static int findSectionEnd(List<Paragraph> paras, int from, String key) {
    for (int j = from; j < paras.size(); j++) {
      Paragraph paragraph = paras.get(j);
      if (closesSection(paragraph.text(), key)
          || closesSection(ParagraphTextSnapshots.read(paragraph), key)) {
        return j;
      }
    }
    return -1;
  }

  // ==================== 段落计划 ====================

  /** 匹配坐标始终指向本轮原文。marker 为 null 表示普通字段。 */
  private static final class Slot {
    final int start;
    final int end;
    final String marker;
    final String key;

    Slot(Matcher match) {
      start = match.start();
      end = match.end();
      marker = match.group(1);
      key = match.group(2);
    }
  }

  private static final class ParagraphPlan {
    final int cell;
    final int paragraph;
    final String original;
    final List<Slot> slots = new ArrayList<>();
    final List<String[]> copyValues = new ArrayList<>();

    ParagraphPlan(int cell, int paragraph, String text) {
      this.cell = cell;
      this.paragraph = paragraph;
      original = text;
      Matcher matcher = TOKEN.matcher(text);
      while (matcher.find()) {
        slots.add(new Slot(matcher));
      }
    }

    Paragraph in(Row row) {
      return row.cell(cell).paragraph(paragraph);
    }

    /** 每个副本保留一组按原文顺序排列的值。若有未解析字段，整条源行的计划都会丢弃。 */
    String resolveItem(Map<String, Object> data, Object item) {
      String[] fields = new String[slots.size()];
      for (int i = 0; i < fields.length; i++) {
        Slot slot = slots.get(i);
        if (slot.marker != null) {
          fields[i] = "";
          continue;
        }
        Object field = lookup(data, item, slot.key);
        if (field == null) {
          return slot.key;
        }
        fields[i] = scalarToString(field);
      }
      copyValues.add(fields);
      return null;
    }

    // null 表示未解析，空串表示真实删除。倒序写入，右边的长度变化不会移动左边的范围。
    void apply(Paragraph target, String[] values, Counters c) {
      for (int i = slots.size() - 1; i >= 0; i--) {
        String value = values[i];
        if (value == null) {
          continue;
        }
        Slot slot = slots.get(i);
        if (value.isEmpty()) {
          target.deleteRange(slot.start, slot.end);
        } else {
          target.replaceRange(slot.start, slot.end, value);
        }
        c.writeApplied = true;
        if (slot.marker == null) {
          c.filled++;
        }
      }
    }
  }

  /** 修订等结构可能让活视图漏掉字段或读到错误的键。补查只产生提示，不用于定位写入。 */
  private static boolean hasUnmappedField(String actual, String text, String where, Counters c) {
    if (!actual.equals(text)) {
      Matcher token = TOKEN.matcher(actual);
      if (token.find()) {
        c.warn(where + " 字段 " + token.group(2) + " 无法安全定位，整段保留，需调整模板结构");
        return true;
      }
    }
    return false;
  }

  private static void fillBodyParagraph(
      Paragraph p, String text, String actual, int index, Map<String, Object> data, Counters c) {
    String where = "正文段落[" + index + "]";
    if (hasUnmappedField(actual, text, where, c) || !text.contains("{{")) {
      return;
    }
    ParagraphPlan plan = new ParagraphPlan(-1, index, text);
    for (Slot slot : plan.slots) {
      if (slot.marker != null) {
        c.warn(where + " 含行内区段标记 {{" + slot.marker + slot.key + "}}，保留标记，请调整为整段条件块");
      }
    }
    fillOrdinary(p, plan, data, where, c);
  }

  /** 仅将只读检查中的结构限制降为警告。求值、范围计算和实际写入异常由调用方处理。 */
  private static void fillOrdinary(
      Paragraph p, ParagraphPlan plan, Map<String, Object> data, String where, Counters c) {
    if (plan.slots.isEmpty()) {
      return;
    }
    try {
      PlainTextStructures.validateUnrevisedContext(p);
    } catch (UnsupportedFeatureException ex) {
      c.warn(where + " {{" + plan.slots.get(0).key + "}} 整段保留，需调整模板结构。" + ex.getMessage());
      return;
    }
    String[] values = new String[plan.slots.size()];
    for (int i = 0; i < values.length; i++) {
      Slot slot = plan.slots.get(i);
      if (slot.marker != null) {
        continue;
      }
      Object value = data.get(slot.key);
      if (value == null) {
        c.warn(where + " 占位符 {{" + slot.key + "}} 无对应数据，保留原样，补齐后重新 fill_template");
        continue;
      }
      try {
        p.validateTextRange(slot.start, slot.end);
      } catch (UnsupportedFeatureException ex) {
        c.warn(where + " {{" + slot.key + "}} 整段保留，需调整模板结构。" + ex.getMessage());
        return;
      }
      values[i] = scalarToString(value);
    }
    plan.apply(p, values, c);
  }

  // ==================== 表格 ====================

  private static void fillTables(Document doc, Map<String, Object> data, Counters c) {
    int tableIndex = 0;
    for (Table table : doc.tables()) {
      int index = 0;
      while (index < table.rows().size()) {
        String where = "表格[" + tableIndex + "]行[" + index + "]";
        index += fillRow(table, index, data, where, c);
      }
      tableIndex++;
    }
  }

  /** 新插入的修订可能尚未进入 POI 段落缓存。只用真实段落文本确认区段，不将其下标用作写入坐标。 */
  private static String firstSectionKey(List<String> paragraphs) {
    for (String text : paragraphs) {
      Matcher token = TOKEN.matcher(text);
      while (token.find()) {
        if (token.group(1) != null) {
          return token.group(2);
        }
      }
    }
    return null;
  }

  /** 返回处理后占用的行数。删行后继续处理原索引，展开后跳过副本。 */
  private static int fillRow(
      Table table, int index, Map<String, Object> data, String where, Counters c) {
    Row row = table.row(index);
    List<String> original = ParagraphTextSnapshots.read(row);
    String originalKey = firstSectionKey(original);
    if (originalKey != null) {
      try {
        row.validateRepeatable();
      } catch (UnsupportedFeatureException ex) {
        c.warn(where + " 区段 " + originalKey + " 整行保留，需调整模板结构。" + ex.getMessage());
        return 1;
      }
    }

    // 接受插入修订后 XML 已恢复为普通 run，活视图却仍可能少一整个字段。
    // 对重复行比对每一段，包括看似空白、没有进入写入计划的段落。
    List<String> visible = new ArrayList<>();
    List<ParagraphPlan> plans = new ArrayList<>();
    String key = null;
    boolean closed = false;
    int cellIndex = 0;
    for (Cell cell : row.cells()) {
      int pIndex = 0;
      for (Paragraph p : cell.paragraphs()) {
        String text = p.text();
        int paragraphIndex = pIndex++;
        if (originalKey != null) {
          visible.add(text);
        } else if (hasUnmappedField(
            ParagraphTextSnapshots.read(p),
            text,
            where + "格[" + cellIndex + "]段落[" + paragraphIndex + "]",
            c)) {
          continue;
        }
        ParagraphPlan plan = new ParagraphPlan(cellIndex, paragraphIndex, text);
        if (!plan.slots.isEmpty()) {
          plans.add(plan);
        }
        for (Slot slot : plan.slots) {
          if (slot.marker == null) {
            continue;
          }
          if ("#".equals(slot.marker) && key == null) {
            key = slot.key;
          } else if ("/".equals(slot.marker) && slot.key.equals(key) && !closed) {
            closed = true;
          } else {
            c.warn(where + " 区段标记不匹配 {{" + slot.marker + slot.key + "}}，整行保留，需调整模板结构");
            return 1;
          }
        }
      }
      cellIndex++;
    }
    if (originalKey != null && !original.equals(visible)) {
      c.warn(where + " 区段 " + originalKey + " 段落与文档内容不一致，整行保留，请保存并重开后重新 fill_template");
      return 1;
    }
    if (!Objects.equals(key, originalKey)) {
      c.warn(where + " 区段 " + (originalKey == null ? key : originalKey) + " 无法安全定位，整行保留，需调整模板结构");
      return 1;
    }
    if (key == null) {
      for (ParagraphPlan plan : plans) {
        fillOrdinary(
            plan.in(row), plan, data, where + "格[" + plan.cell + "]段落[" + plan.paragraph + "]", c);
      }
      return 1;
    }

    return expandRow(table, index, plans, data.get(key), data, where + " 区段 {{#" + key + "}}", c);
  }

  private static int expandRow(
      Table table,
      int index,
      List<ParagraphPlan> plans,
      Object value,
      Map<String, Object> data,
      String section,
      Counters c) {
    if (!(value instanceof List)) {
      c.warn(section + " 的数据不是列表（实际 " + typeName(value) + "），模板行保留原样，补齐列表后重新 fill_template");
      return 1;
    }
    Row row = table.row(index);
    try {
      for (ParagraphPlan plan : plans) {
        Paragraph p = plan.in(row);
        for (Slot slot : plan.slots) {
          p.validateTextRange(slot.start, slot.end);
        }
      }
    } catch (UnsupportedFeatureException ex) {
      c.warn(section + " 整行保留，需调整模板结构。" + ex.getMessage());
      return 1;
    }

    int count = 0;
    for (Object item : (List<?>) value) {
      for (ParagraphPlan plan : plans) {
        String missing = plan.resolveItem(data, item);
        if (missing != null) {
          c.warn(section + " 元素[" + count + "] 缺少 {{" + missing + "}}，整行保留，补齐列表后重新 fill_template");
          return 1;
        }
      }
      count++;
    }
    for (int i = 0; i < count; i++) {
      Row copy = table.copyRepeatableRowTo(index, index + 1 + i);
      for (ParagraphPlan plan : plans) {
        Paragraph target = plan.in(copy);
        if (!plan.original.equals(target.text())) {
          throw new IllegalStateException(section + " 副本段落与源行不一致");
        }
        plan.apply(target, plan.copyValues.get(i), c);
      }
      c.rows++;
    }
    table.removeRow(index);
    c.writeApplied = true;
    if (count == 0) {
      c.notice(section + " 为空列表，模板行已删除");
    }
    return count;
  }

  /** 显式 null 遮蔽外层同名值，标量只绑定到 "."。 */
  private static Object lookup(Map<String, Object> data, Object item, String key) {
    if (item instanceof Map) {
      Map<?, ?> fields = (Map<?, ?>) item;
      if (fields.containsKey(key)) {
        return fields.get(key);
      }
    } else if (".".equals(key)) {
      return item;
    }
    return data.get(key);
  }

  // ==================== 值语义 ====================

  /** falsy：null / false / 空列表 / 空白串；其余 truthy。 */
  static boolean truthy(Object value) {
    if (value == null || Boolean.FALSE.equals(value)) {
      return false;
    }
    if (value instanceof List && ((List<?>) value).isEmpty()) {
      return false;
    }
    if (value instanceof String && ((String) value).isBlank()) {
      return false;
    }
    return true;
  }

  private static String scalarToString(Object value) {
    return Objects.requireNonNull(String.valueOf(value), "模板值 toString() 返回了 null");
  }

  private static String typeName(Object value) {
    return value == null ? "缺失" : value.getClass().getSimpleName();
  }
}
