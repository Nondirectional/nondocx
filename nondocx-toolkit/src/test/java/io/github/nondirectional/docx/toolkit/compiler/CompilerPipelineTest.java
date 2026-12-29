package io.github.nondirectional.docx.toolkit.compiler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.style.Alignment;
import io.github.nondirectional.docx.core.api.style.HeadingLevel;
import io.github.nondirectional.docx.core.api.style.ListKind;
import io.github.nondirectional.docx.toolkit.compiler.DocumentCompiler.CompiledDocument;
import io.github.nondirectional.docx.toolkit.ref.ReadSnapshot;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTFonts;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRPr;

/**
 * 编译管线端到端测试：Markdown → IR → report-cn profile 编译 → docx 断言 → 落盘重开仍成立。
 *
 * <p>重点锁定三类契约：
 *
 * <ol>
 *   <li><b>CJK 双字体槽</b>——ascii 槽（宋体→Times New Roman）与 eastAsia 槽（宋体/黑体） 必须同时写入，这是编译器存在的核心理由之一（core
 *       公开 API 只有单槽）；
 *   <li><b>排版兜底</b>——行距 1.5、首行缩进 2 字符（480 缇）、H1 居中、表头加粗+灰底、 等宽百分比列宽；
 *   <li><b>往返保真</b>——save 后重新 open，上述断言全部保持。
 * </ol>
 */
class CompilerPipelineTest {

  private static final String WEEKLY_REPORT =
      "# 项目周报 {align=center}\n"
          + "\n"
          + "本周完成了 nondocx 的表格封装，整体进度符合预期。\n"
          + "\n"
          + "关键进展是 **双字体槽** 与 `行距换算`。\n"
          + "\n"
          + "## 下周计划\n"
          + "\n"
          + "- 完成编译器 spike\n"
          + "  - 补充文档\n"
          + "1. 评审\n"
          + "\n"
          + "| 模块 | 状态 | 负责人 |\n"
          + "|---|---|---|\n"
          + "| nondocx-core | 已完成 | non |\n"
          + "| nondocx-toolkit | 进行中 | non |\n";

  @Test
  void reportCnProfileCompilesStructureStyleAndFonts() {
    MarkdownDoc parsed = MarkdownParser.parse(WEEKLY_REPORT);
    assertThat(parsed.warnings()).isEmpty();
    // 1 标题 + 2 段落 + 1 H2 + 3 列表项 = 7 段落块 + 1 表格块
    assertThat(parsed.blocks()).hasSize(8);

    CompiledDocument compiled = DocumentCompiler.compile(parsed, StyleProfile.builtin("report-cn"));
    Document doc = compiled.document();
    try {
      assertThat(compiled.paragraphCount()).isEqualTo(7);
      assertThat(compiled.tableCount()).isEqualTo(1);

      // H1：标题级别 + 居中 + 黑体（eastAsia）/Arial（ascii）+ 16pt
      var h1 = doc.paragraph(0);
      assertThat(h1.heading()).isEqualTo(HeadingLevel.H1);
      assertThat(h1.alignment()).isEqualTo(Alignment.CENTER);
      assertThat(h1.run(0).text()).isEqualTo("项目周报");
      assertThat(h1.run(0).font()).isEqualTo("Arial");
      assertThat(eastAsia(h1.run(0))).isEqualTo("黑体");
      assertThat(h1.run(0).fontSize()).isEqualTo(16);

      // 正文段 1：宋体双槽 + 小四 + 1.5 行距 + 首行缩进 2 字符（480 缇）
      var p1 = doc.paragraph(1);
      assertThat(p1.lineSpacing()).isEqualTo(1.5);
      assertThat(p1.indentationFirstLine()).isEqualTo(480);
      assertThat(p1.run(0).font()).isEqualTo("Times New Roman");
      assertThat(eastAsia(p1.run(0))).isEqualTo("宋体");
      assertThat(p1.run(0).fontSize()).isEqualTo(12);

      // 正文段 2：行内粗体与代码 span 各自成 run（前后文字各占一段 span）
      var p2 = doc.paragraph(2);
      assertThat(p2.runs()).hasSize(5);
      assertThat(p2.run(1).text()).isEqualTo("双字体槽");
      assertThat(p2.run(1).isBold()).isTrue();
      assertThat(p2.run(3).text()).isEqualTo("行距换算");
      assertThat(p2.run(4).text()).isEqualTo("。");
      assertThat(p2.run(3).font()).isEqualTo("Consolas");

      // H2 标题：黑体 14pt，默认不居中
      var h2 = doc.paragraph(3);
      assertThat(h2.heading()).isEqualTo(HeadingLevel.H2);
      assertThat(h2.alignment()).isEqualTo(Alignment.LEFT);
      assertThat(h2.run(0).fontSize()).isEqualTo(14);

      // 列表：无序 level0 / 嵌套无序 level1 / 有序 level0
      assertThat(doc.paragraph(4).listKind()).isEqualTo(ListKind.BULLET);
      assertThat(doc.paragraph(4).listLevel()).isZero();
      assertThat(doc.paragraph(5).listKind()).isEqualTo(ListKind.BULLET);
      assertThat(doc.paragraph(5).listLevel()).isEqualTo(1);
      assertThat(doc.paragraph(6).listKind()).isEqualTo(ListKind.NUMBERED);

      // 表格：3 行 3 列，表头加粗 + 灰底 + 跨页重复，数据行不跨页拆分
      var table = doc.tables().get(0);
      assertThat(table.rows()).hasSize(3);
      assertThat(table.rows().get(0).headerRow()).isTrue();
      assertThat(table.rows().get(1).cantSplit()).isTrue();
      assertThat(table.rows().get(0).cells().get(1).text()).isEqualTo("状态");
      assertThat(table.rows().get(0).cells().get(0).paragraph(0).run(0).isBold()).isTrue();
      assertThat(table.rows().get(0).cells().get(0).shading().fill()).isEqualTo("F2F2F2");
      assertThat(table.rows().get(1).cells().get(0).paragraph(0).run(0).isBold()).isFalse();
      assertThat(table.rows().get(2).cells().get(1).text()).isEqualTo("进行中");
    } finally {
      doc.close();
    }
  }

  @Test
  void compiledDocumentSurvivesSaveAndReopen(@TempDir Path temp) throws Exception {
    MarkdownDoc parsed = MarkdownParser.parse(WEEKLY_REPORT);
    Path file = temp.resolve("out.docx");
    try (Document doc =
        DocumentCompiler.compile(parsed, StyleProfile.builtin("report-cn")).document()) {
      doc.save(file);
    }
    assertThat(Files.exists(file)).isTrue();
    try (Document reopened = io.github.nondirectional.docx.core.Docx.open(file)) {
      assertThat(reopened.paragraph(0).heading()).isEqualTo(HeadingLevel.H1);
      assertThat(reopened.paragraph(0).alignment()).isEqualTo(Alignment.CENTER);
      assertThat(eastAsia(reopened.paragraph(0).run(0))).isEqualTo("黑体");
      assertThat(reopened.paragraph(1).lineSpacing()).isEqualTo(1.5);
      assertThat(reopened.paragraph(1).indentationFirstLine()).isEqualTo(480);
      assertThat(eastAsia(reopened.paragraph(1).run(0))).isEqualTo("宋体");
      assertThat(reopened.tables().get(0).rows().get(0).cells().get(0).shading().fill())
          .isEqualTo("F2F2F2");
    }
  }

  @Test
  void plainProfileOnlyBuildsStructureWithoutStyling() {
    MarkdownDoc parsed = MarkdownParser.parse("# 标题\n\n正文一段。\n");
    CompiledDocument compiled = DocumentCompiler.compile(parsed, StyleProfile.builtin("plain"));
    Document doc = compiled.document();
    try {
      assertThat(doc.paragraph(0).heading()).isEqualTo(HeadingLevel.H1);
      // plain 不设字体/字号/行距/缩进（未显式设置时 POI 读回 -1 或 null）
      assertThat(doc.paragraph(0).run(0).fontSize()).isNull();
      assertThat(doc.paragraph(1).lineSpacing()).isLessThanOrEqualTo(0);
      assertThat(doc.paragraph(1).indentationFirstLine()).isNegative();
      assertThat(doc.paragraph(1).run(0).font()).isNull();
    } finally {
      doc.close();
    }
  }

  @Test
  void lenientParsingDegradesUnknownSyntaxToParagraphsWithWarnings() {
    // 单行管道行 → 降级为段落 + warning；未闭合粗体 → 原样保留
    MarkdownDoc parsed = MarkdownParser.parse("| A | B |\n\n这是 **未闭合 粗体\n");
    assertThat(parsed.warnings()).isNotEmpty();
    assertThat(parsed.warnings().get(0)).contains("分隔行");
    assertThat(parsed.blocks()).hasSize(2);
    var last = (MarkdownDoc.Para) parsed.blocks().get(1);
    assertThat(last.spans().get(0).text()).contains("**");
  }

  @Test
  void separatorlessMultiRowPipeBlockStillParsesAsTable() {
    // LLM 常漏写 |---|：两行以上管道块按表格解析（首行为表头），不再倒进段落
    MarkdownDoc parsed = MarkdownParser.parse("| **任务** | 状态 |\n| 联调 | 完成 |\n");
    assertThat(parsed.warnings()).anyMatch(w -> w.contains("分隔行"));
    var table = (MarkdownDoc.Table) parsed.blocks().get(0);
    assertThat(table.header()).containsExactly("任务", "状态");
    assertThat(table.rows()).hasSize(1);
  }

  @Test
  void escapedPipeAndRaggedRowsAreHandled() {
    MarkdownDoc parsed =
        MarkdownParser.parse("| a\\|b | c |\n|---|---|\n| only-one-cell |\n| x | y | extra |\n");
    var table = (MarkdownDoc.Table) parsed.blocks().get(0);
    assertThat(table.header()).containsExactly("a|b", "c");
    // 单元格内的行内标记剥掉：LLM 常给表头写 **加粗**，字面星号是文本污染
    MarkdownDoc boldCell = MarkdownParser.parse("| **任务** | `状态` |\n|---|---|\n| 联调 | 完成 |\n");
    var boldTable = (MarkdownDoc.Table) boldCell.blocks().get(0);
    assertThat(boldTable.header()).containsExactly("任务", "状态");
    // 行列数不齐：补空/截断，且有 warning
    assertThat(parsed.warnings()).hasSize(2);
    assertThat(table.rows().get(0)).containsExactly("only-one-cell", "");
    assertThat(table.rows().get(1)).containsExactly("x", "y");
  }

  @Test
  void markdownViewRoundTripsCompiledDocument() {
    MarkdownDoc parsed = MarkdownParser.parse(WEEKLY_REPORT);
    Document doc = DocumentCompiler.compile(parsed, StyleProfile.builtin("report-cn")).document();
    MarkdownView.Rendered rendered;
    try {
      rendered = MarkdownView.render(doc, 0);
    } finally {
      doc.close();
    }
    String markdown = rendered.markdown();
    assertThat(markdown)
        .contains("# 项目周报 {align=center} <!-- p0 -->")
        .contains("**双字体槽**")
        .contains("- 完成编译器 spike <!-- p4 -->")
        .contains("  - 补充文档 <!-- p5 -->")
        .contains("1. 评审 <!-- p6 -->")
        .contains("| 模块 | 状态 | 负责人 |\n|---|---|---|")
        .contains("| nondocx-toolkit | 进行中 | non |\n<!-- t0 -->");
    assertThat(rendered.truncated()).isFalse();
    assertThat(rendered.paragraphs()).isEqualTo(7);
    assertThat(rendered.tables()).isEqualTo(1);

    // round-trip：视图再解析 → 编译，结构与数量等价
    MarkdownDoc reparsed = MarkdownParser.parse(markdown);
    assertThat(reparsed.blocks()).hasSize(8);
    assertThat(reparsed.warnings()).isEmpty();
  }

  @Test
  void markdownViewShowsFooterAsMetadataAndKeepsRoundTrip() {
    MarkdownDoc parsed = MarkdownParser.parse("正文一段。");
    Document doc = DocumentCompiler.compile(parsed, StyleProfile.builtin("plain")).document();
    try {
      // 页脚不存在/为空：视图不出现页脚行
      assertThat(MarkdownView.render(doc, 0).markdown()).doesNotContain("页脚");
      // 页脚有内容：以元数据注释行呈现，round-trip 时被解析器剥掉
      io.github.nondirectional.docx.core.api.text.Paragraph footerParagraph =
          doc.ensureFooter().addParagraph();
      footerParagraph.addRun("第 ");
      footerParagraph.addSimpleField("PAGE", "1");
      footerParagraph.addRun(" 页");
      String markdown = MarkdownView.render(doc, 0).markdown();
      assertThat(markdown).contains("<!-- 页脚: 第 1 页 -->");
      MarkdownDoc reparsed = MarkdownParser.parse(markdown);
      assertThat(reparsed.blocks()).hasSize(1);
      assertThat(reparsed.warnings()).isEmpty();
    } finally {
      doc.close();
    }
  }

  @Test
  void markdownViewShowsHeaderAsMetadataAndKeepsRoundTrip() {
    MarkdownDoc parsed = MarkdownParser.parse("正文一段。");
    Document doc = DocumentCompiler.compile(parsed, StyleProfile.builtin("plain")).document();
    try {
      // 页眉不存在/为空：视图不出现页眉行（读侧 header() 只读，不创建 part）
      assertThat(MarkdownView.render(doc, 0).markdown()).doesNotContain("页眉");
      // 页眉有内容：以元数据注释行呈现，在页脚行之前（与页面物理顺序一致）；round-trip 时被解析器剥掉
      doc.ensureHeader().addParagraph().addRun("内部文档");
      doc.ensureFooter().addParagraph().addRun("第 1 页");
      String markdown = MarkdownView.render(doc, 0).markdown();
      assertThat(markdown).contains("<!-- 页眉: 内部文档 -->").contains("<!-- 页脚: 第 1 页 -->");
      assertThat(markdown.indexOf("<!-- 页眉: ")).isLessThan(markdown.indexOf("<!-- 页脚: "));
      MarkdownDoc reparsed = MarkdownParser.parse(markdown);
      assertThat(reparsed.blocks()).hasSize(1);
      assertThat(reparsed.warnings()).isEmpty();
    } finally {
      doc.close();
    }
  }

  @Test
  void markdownViewShowsCommentAsMetadataAndKeepsRoundTrip() {
    MarkdownDoc parsed = MarkdownParser.parse("第一段。\n\n第二段。");
    Document doc = DocumentCompiler.compile(parsed, StyleProfile.builtin("plain")).document();
    try {
      // 无批注：视图不出现批注行
      assertThat(MarkdownView.render(doc, 0).markdown()).doesNotContain("批注");
      // 有批注：整行元数据注释紧跟被评段落，带 #id（comment.reply 的寻址键），round-trip 时被解析器跳过
      String commentId = doc.paragraph(1).addComment("审查员", "这段需要补充依据").id();
      String markdown = MarkdownView.render(doc, 0).markdown();
      assertThat(markdown)
          .contains("第二段。 <!-- p1 -->\n<!-- 批注 p1 #" + commentId + " [审查员]: 这段需要补充依据 -->");
      MarkdownDoc reparsed = MarkdownParser.parse(markdown);
      assertThat(reparsed.blocks()).hasSize(2);
      assertThat(reparsed.warnings()).isEmpty();
    } finally {
      doc.close();
    }
  }

  @Test
  void markdownViewShowsReplyThreadWithParentIdAndKeepsRoundTrip() {
    MarkdownDoc parsed = MarkdownParser.parse("第一段。\n\n第二段。");
    Document doc = DocumentCompiler.compile(parsed, StyleProfile.builtin("plain")).document();
    try {
      String rootId = doc.paragraph(1).addComment("审查员", "请核实该预算金额的数据来源。").id();
      String replyId = doc.comments().reply(rootId, "复核员", "同意，请补充上季度数据。").id();

      String markdown = MarkdownView.render(doc, 0).markdown();
      // 根批注行只有 #id；回复行在 #id 之后、[作者] 之前插「回复#父id」
      String rootLine = "<!-- 批注 p1 #" + rootId + " [审查员]: 请核实该预算金额的数据来源。 -->";
      String replyLine = "<!-- 批注 p1 #" + replyId + " 回复#" + rootId + " [复核员]: 同意，请补充上季度数据。 -->";
      assertThat(markdown).contains(rootLine).contains(replyLine);
      // 父行在前、回复行紧随（回复锚点紧贴父批注 start）
      assertThat(markdown.indexOf(rootLine)).isLessThan(markdown.indexOf(replyLine));
      assertThat(markdown.indexOf(rootLine) + rootLine.length() + 1)
          .isEqualTo(markdown.indexOf(replyLine));
      // 整行注释 round-trip 被解析器跳过，不产生脏块
      MarkdownDoc reparsed = MarkdownParser.parse(markdown);
      assertThat(reparsed.blocks()).hasSize(2);
      assertThat(reparsed.warnings()).isEmpty();
    } finally {
      doc.close();
    }
  }

  @Test
  void markdownViewShowsCommentOnHeadingParagraph() {
    MarkdownDoc parsed = MarkdownParser.parse("# 项目周报\n\n正文一段。");
    Document doc = DocumentCompiler.compile(parsed, StyleProfile.builtin("plain")).document();
    try {
      String commentId = doc.paragraph(0).addComment("审查员", "标题需要更具体").id();
      String markdown = MarkdownView.render(doc, 0).markdown();
      // 标题段落曾因早期 return 吞掉批注行（观测盲区）——回复挂在标题上时同样不可见
      assertThat(markdown)
          .contains("# 项目周报 <!-- p0 -->\n<!-- 批注 p0 #" + commentId + " [审查员]: 标题需要更具体 -->");
      MarkdownDoc reparsed = MarkdownParser.parse(markdown);
      assertThat(reparsed.blocks()).hasSize(2);
      assertThat(reparsed.warnings()).isEmpty();
    } finally {
      doc.close();
    }
  }

  @Test
  void markdownViewShowsRevisionsAsMetadataAndKeepsRoundTrip() {
    MarkdownDoc parsed = MarkdownParser.parse("正文一段。");
    Document doc = DocumentCompiler.compile(parsed, StyleProfile.builtin("plain")).document();
    try {
      // 无修订：视图不出现修订行（零噪声）
      assertThat(MarkdownView.render(doc, 0).markdown()).doesNotContain("修订");
      // 写入文本类 + 属性类修订后：文档尾输出条数行 + 每条一行（trackedChanges 走 CT 树遍历，live 可读）
      io.github.nondirectional.docx.core.api.text.Run run = doc.paragraph(0).run(0);
      io.github.nondirectional.docx.core.api.style.RunStyle before = run.style();
      run.bold();
      run.commitStyleAsTracked("审查员", before);
      doc.paragraph(0).addInsertion("审查员", "（补）");
      String markdown = MarkdownView.render(doc, 0).markdown();
      assertThat(markdown).contains("<!-- 修订 2 条 -->");
      // 属性类：新旧属性摘要可见（rPrChange 的格式变更证据）
      assertThat(markdown).contains("RPR_CHANGE author=审查员 属性=RUN_PROPERTIES 新[b] 旧[]");
      // 文本类：插入文本片段
      assertThat(markdown).contains("INS author=审查员 「（补）」");
      // 修订行在文档尾（不打断正文阅读）
      assertThat(markdown.indexOf("<!-- 修订 2 条 -->"))
          .isGreaterThan(markdown.indexOf("<!-- p0 -->"));
      // 整行注释 round-trip 被解析器跳过，不产生脏块
      MarkdownDoc reparsed = MarkdownParser.parse(markdown);
      assertThat(reparsed.blocks()).hasSize(1);
      assertThat(reparsed.warnings()).isEmpty();
    } finally {
      doc.close();
    }
  }

  @Test
  void markdownViewTruncatesAtLineBoundary() {
    StringBuilder big = new StringBuilder();
    for (int i = 0; i < 200; i++) {
      big.append("第 ").append(i).append(" 段，内容内容内容内容内容内容。\n");
    }
    MarkdownDoc parsed = MarkdownParser.parse(big.toString());
    Document doc = DocumentCompiler.compile(parsed, StyleProfile.builtin("plain")).document();
    try {
      MarkdownView.Rendered rendered = MarkdownView.render(doc, 200);
      assertThat(rendered.truncated()).isTrue();
      assertThat(rendered.markdown()).contains("<!-- 已截断 -->");
    } finally {
      doc.close();
    }
  }

  @Test
  void emptyMarkdownIsRejectedByCompiler() {
    MarkdownDoc parsed = MarkdownParser.parse("   \n");
    assertThat(parsed.blocks()).isEmpty();
    try {
      DocumentCompiler.compile(parsed, StyleProfile.builtin("plain"));
      throw new AssertionError("空 IR 应抛 IllegalArgumentException");
    } catch (IllegalArgumentException expected) {
      assertThat(expected.getMessage()).contains("空");
    }
  }

  @Test
  void createDocumentAppliesUnderlineInBodyAndListAndSurvivesReopen(@TempDir Path temp)
      throws Exception {
    String markdown =
        "正文含<u>下划线</u>词。\n"
            + "\n"
            + "- 列表<u>项</u>\n"
            + "\n"
            + "| **表头** | 备注 |\n"
            + "|---|---|\n"
            + "| <u>格</u> | 纯文本 |\n";
    MarkdownDoc parsed = MarkdownParser.parse(markdown);
    Path file = temp.resolve("underline.docx");
    try (Document doc =
        DocumentCompiler.compile(parsed, StyleProfile.builtin("plain")).document()) {
      // 正文：命中片段独立成 run 且带下划线，前后缀不受牵连
      var body = doc.paragraph(0);
      assertThat(body.text()).isEqualTo("正文含下划线词。");
      assertThat(body.runs()).hasSize(3);
      assertThat(body.run(1).text()).isEqualTo("下划线");
      assertThat(body.run(1).isUnderline()).isTrue();
      assertThat(body.run(0).isUnderline()).isFalse();
      assertThat(body.run(2).isUnderline()).isFalse();

      // 列表项：与正文同一内容语言
      var listItem = doc.paragraph(1);
      assertThat(listItem.listKind()).isEqualTo(ListKind.BULLET);
      assertThat(listItem.text()).isEqualTo("列表项");
      assertThat(listItem.run(1).isUnderline()).isTrue();
      assertThat(listItem.run(0).isUnderline()).isFalse();

      // 表格单元格（create 路径是纯文本通道）：`<u>` 与 `**` 同为「剥标记」，不留字面标签、
      // 也不产生下划线；富文本单元格走 edit_document 的 table.set_cell
      var cell = doc.tables().get(0).rows().get(1).cells().get(0);
      assertThat(cell.text()).isEqualTo("格");
      assertThat(cell.paragraph(0).run(0).isUnderline()).isFalse();
      doc.save(file);
    }
    try (Document reopened = io.github.nondirectional.docx.core.Docx.open(file)) {
      assertThat(reopened.paragraph(0).run(1).isUnderline()).isTrue();
      assertThat(reopened.paragraph(0).run(0).isUnderline()).isFalse();
      assertThat(reopened.paragraph(1).run(1).isUnderline()).isTrue();
      assertThat(reopened.tables().get(0).rows().get(1).cells().get(0).text()).isEqualTo("格");
    }
  }

  @Test
  void markdownViewRendersUnderlineAndRoundTripsThroughReparse() {
    // 粗体+下划线 / 斜体+下划线 / 纯下划线三种组合，读侧都必须能表达出来
    MarkdownDoc parsed = MarkdownParser.parse("**<u>粗下</u>**与*<u>斜下</u>*和<u>纯下</u>");
    Document doc = DocumentCompiler.compile(parsed, StyleProfile.builtin("plain")).document();
    String markdown;
    try {
      var paragraph = doc.paragraph(0);
      assertThat(paragraph.runs()).hasSize(5);
      assertThat(paragraph.run(0).isBold()).isTrue();
      assertThat(paragraph.run(0).isUnderline()).isTrue();
      assertThat(paragraph.run(2).isItalic()).isTrue();
      assertThat(paragraph.run(2).isUnderline()).isTrue();
      assertThat(paragraph.run(4).isUnderline()).isTrue();
      assertThat(paragraph.run(4).isBold()).isFalse();

      markdown = MarkdownView.render(doc, 0).markdown();
      // 下划线在最内层、粗/斜在外层——读回可还原
      assertThat(markdown).contains("**<u>粗下</u>**与*<u>斜下</u>*和<u>纯下</u>");
    } finally {
      doc.close();
    }

    // round-trip：视图再解析 → 三个片段的下划线都还在，粗/斜标记也都在
    MarkdownDoc reparsed = MarkdownParser.parse(markdown);
    var spans = ((MarkdownDoc.Para) reparsed.blocks().get(0)).spans();
    assertThat(spans)
        .filteredOn(MarkdownDoc.Span::underline)
        .extracting(MarkdownDoc.Span::text)
        .containsExactly("粗下", "斜下", "纯下");
    assertThat(
            spans.stream()
                .filter(MarkdownDoc.Span::underline)
                .filter(MarkdownDoc.Span::bold)
                .count())
        .isEqualTo(1);
    assertThat(
            spans.stream()
                .filter(MarkdownDoc.Span::underline)
                .filter(MarkdownDoc.Span::italic)
                .count())
        .isEqualTo(1);

    // 再编译一次：属性闭环（写 → 读 → 再写）
    try (Document recompiled =
        DocumentCompiler.compile(reparsed, StyleProfile.builtin("plain")).document()) {
      var paragraph = recompiled.paragraph(0);
      assertThat(paragraph.run(0).isBold()).isTrue();
      assertThat(paragraph.run(0).isUnderline()).isTrue();
      assertThat(paragraph.run(2).isItalic()).isTrue();
      assertThat(paragraph.run(2).isUnderline()).isTrue();
      assertThat(paragraph.run(4).isUnderline()).isTrue();
    }
  }

  @Test
  void markdownParserStripsInlineListAnchorWithoutLosingIndentLevel() {
    MarkdownDoc parsed =
        MarkdownParser.parse(
            "- 待办 <!-- p2@0123456789abcdef -->\n  - 子项 <!-- p3@0123456789abcdef -->\n1. 有序 <!-- t0@0123456789abcdef -->");
    assertThat(parsed.warnings()).isEmpty();
    assertThat(parsed.blocks()).hasSize(3);
    MarkdownDoc.ListItem bullet = (MarkdownDoc.ListItem) parsed.blocks().get(0);
    assertThat(bullet.level()).isZero();
    assertThat(bullet.spans()).extracting(MarkdownDoc.Span::text).containsExactly("待办");
    MarkdownDoc.ListItem nested = (MarkdownDoc.ListItem) parsed.blocks().get(1);
    assertThat(nested.level()).isEqualTo(1);
    assertThat(nested.spans()).extracting(MarkdownDoc.Span::text).containsExactly("子项");
    MarkdownDoc.ListItem numbered = (MarkdownDoc.ListItem) parsed.blocks().get(2);
    assertThat(numbered.kind()).isEqualTo(ListKind.NUMBERED);
    assertThat(numbered.spans()).extracting(MarkdownDoc.Span::text).containsExactly("有序");
  }

  // ---------- A1 严格视图（带 viewId 的锚点、截断边界、伪造标记与快照核对） ----------

  @Test
  void renderForEditIssuesScopedTokensAndPreservesLegacyRender() {
    Document doc = Docx.create();
    try {
      var heading = doc.addParagraph("项目标题");
      heading.heading(HeadingLevel.H1);
      heading.alignment(Alignment.CENTER);
      String headingRoot = heading.addComment("审查员", "标题需要更具体").id();
      doc.comments().reply(headingRoot, "复核员", "同意修改标题");

      var body = doc.addParagraph("正文段落");
      body.addRun("粗体").bold();
      String bodyComment = body.addComment("审查员", "核对正文").id();
      String bodyReply = doc.comments().reply(bodyComment, "复核员", "已核对").id();

      var listItem = doc.addParagraph("待办事项");
      listItem.list(ListKind.BULLET, 0);
      var numberedItem = doc.addParagraph("有序事项");
      numberedItem.list(ListKind.NUMBERED, 0);
      doc.addParagraph(); // 空段（p4）
      var emptyTable = doc.addTable(); // 空表（t0）
      assertThat(emptyTable.rows()).isEmpty();
      var table = doc.addTable(); // 非空表（t1）
      for (String[] rowTexts : new String[][] {{"列一", "列二"}, {"值一", "值二"}}) {
        var row = table.addRow();
        for (String text : rowTexts) {
          row.addCell().text(text);
        }
      }
      doc.ensureHeader().addParagraph().addRun("内部资料");
      doc.ensureFooter().addParagraph().addRun("第 1 页");
      body.addInsertion("审查员", "（补）");

      ReadSnapshot legacyCheck = MarkdownView.render(doc, 0).snapshot();
      assertThat(legacyCheck).isNull();
      MarkdownView.Rendered legacy = MarkdownView.render(doc, 0);
      assertThat(legacy.markdown())
          .contains("<!-- p0 -->")
          .contains("<!-- t0 空表格 -->")
          .contains("<!-- t1 -->");

      MarkdownView.Rendered rendered = MarkdownView.renderForEdit(doc, 0, "doc-9", 7L);
      String viewId = rendered.snapshot().viewId();
      assertThat(viewId).matches("[0-9a-f]{16}");
      assertThat(rendered.truncated()).isFalse();
      int expectedParagraphs = doc.paragraphs().size();
      assertThat(expectedParagraphs).isEqualTo(5);
      assertThat(rendered.paragraphs()).isEqualTo(expectedParagraphs);
      assertThat(rendered.tables()).isEqualTo(2);

      ReadSnapshot snapshot = rendered.snapshot();
      assertThat(snapshot.docId()).isEqualTo("doc-9");
      assertThat(snapshot.generation()).isEqualTo(7L);
      assertThat(snapshot.documentIdentity()).isSameAs(doc.raw());
      assertThat(snapshot.viewId()).isEqualTo(viewId);
      // 批注行只复述锚点，不额外增加登记条目；空段也有完整段尾标记
      assertThat(snapshot.paragraphs()).hasSize(expectedParagraphs);
      assertThat(snapshot.tables()).hasSize(2);
      String markdown = rendered.markdown();
      for (int i = 0; i < expectedParagraphs; i++) {
        String token = "p" + i + "@" + viewId;
        assertThat(markdown).contains("<!-- " + token + " -->");
        assertThat(snapshot.paragraph(token)).isNotNull();
        assertThat(snapshot.paragraph(token).index()).isEqualTo(i);
        assertThat(snapshot.paragraph(token).raw()).isSameAs(doc.paragraph(i).raw());
      }
      assertThat(snapshot.paragraph("p0@" + viewId.toUpperCase(java.util.Locale.ROOT))).isNull();

      // 批注行格式：带完整段 token，标题批注同样输出，回复行保留「回复#父id」
      String headingRootLine = "<!-- 批注 p0@" + viewId + " #" + headingRoot + " [审查员]: 标题需要更具体 -->";
      String headingReplyLine =
          "<!-- 批注 p0@"
              + viewId
              + " #"
              + findReplyId(doc, headingRoot)
              + " 回复#"
              + headingRoot
              + " [复核员]: 同意修改标题 -->";
      assertThat(markdown).contains(headingRootLine).contains(headingReplyLine);
      assertThat(markdown.indexOf(headingRootLine)).isLessThan(markdown.indexOf(headingReplyLine));
      String bodyReplyLine =
          "<!-- 批注 p1@" + viewId + " #" + bodyReply + " 回复#" + bodyComment + " [复核员]: 已核对 -->";
      assertThat(markdown).contains(bodyReplyLine);

      // 列表锚点内联行尾（MarkdownParser 已剥注释）、空表与非空表表尾
      assertThat(markdown).contains("- 待办事项 <!-- p2@" + viewId + " -->");
      assertThat(markdown).contains("1. 有序事项 <!-- p3@" + viewId + " -->");
      assertThat(markdown).contains("<!-- t0@" + viewId + " 空表格 -->");
      assertThat(markdown).contains("<!-- t1@" + viewId + " -->");
      assertThat(markdown).contains("| 值一 | 值二 |\n<!-- t1@" + viewId + " -->");
      ReadSnapshot.TableAnchor emptyAnchor = snapshot.table("t0@" + viewId);
      assertThat(emptyAnchor).isNotNull();
      assertThat(emptyAnchor.index()).isZero();
      assertThat(emptyAnchor.rowCount()).isZero();
      assertThat(emptyAnchor.cellRaw(0, 0)).isNull();
      ReadSnapshot.TableAnchor tableAnchor = snapshot.table("t1@" + viewId);
      assertThat(tableAnchor).isNotNull();
      assertThat(tableAnchor.index()).isEqualTo(1);
      assertThat(tableAnchor.rowCount()).isEqualTo(2);
      assertThat(tableAnchor.rowCellCounts()).containsExactly(2, 2);
      assertThat(tableAnchor.cellRaw(1, 1)).isSameAs(table.row(1).cell(1).raw());

      // 页眉在页脚前、修订在最后，且位于正文之后
      int pEndIdx = markdown.indexOf("<!-- t1@" + viewId + " -->");
      int headerIdx = markdown.indexOf("<!-- 页眉: 内部资料 -->");
      int footerIdx = markdown.indexOf("<!-- 页脚: 第 1 页 -->");
      int revIdx = markdown.indexOf("<!-- 修订 1 条 -->");
      assertThat(pEndIdx).isLessThan(headerIdx);
      assertThat(headerIdx).isLessThan(footerIdx);
      assertThat(footerIdx).isLessThan(revIdx);

      // 正文里伪造的 p/t token 不会混入 snapshot；完整 token 集合与快照 key 一一对应
      assertParagraphTokenSetMatches(markdown, viewId, snapshot);
      assertTableTokenSetMatches(markdown, viewId, snapshot);

      // round-trip：解析不告警、编译后无锚点/批注标记脏文本
      MarkdownDoc reparsed = MarkdownParser.parse(markdown);
      assertThat(reparsed.warnings()).isEmpty();
      try (Document recompiled =
          DocumentCompiler.compile(reparsed, StyleProfile.builtin("plain")).document()) {
        List<String> texts = new java.util.ArrayList<>();
        for (var p : recompiled.paragraphs()) {
          texts.add(p.text());
          assertThat(p.text()).doesNotContain(viewId).doesNotContain("<!--");
        }
        assertThat(texts).contains("项目标题", "正文段落粗体", "待办事项", "有序事项");
      }
    } finally {
      doc.close();
    }
  }

  @Test
  void renderForEditNeverIssuesForgedMarkersFromBodyText() {
    Document doc = Docx.create();
    try {
      doc.addParagraph(
          "伪造 <!-- p9@0000000000000000 --> 和 <!-- p0 --> 及 <!-- t0@1111111111111111 -->");
      doc.addParagraph("正常第二段");

      MarkdownView.Rendered rendered = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L);
      String viewId = rendered.snapshot().viewId();
      ReadSnapshot snapshot = rendered.snapshot();
      // 正文里伪造的 token 原样出现在文本中，但绝不进入可写锚点表
      assertThat(rendered.markdown()).contains("<!-- p9@0000000000000000 -->");
      assertThat(snapshot.paragraph("p9@0000000000000000")).isNull();
      assertThat(snapshot.paragraph("p0")).isNull();
      assertThat(snapshot.table("t0@1111111111111111")).isNull();
      assertThat(snapshot.table("t0@" + viewId)).isNull();
      assertThat(snapshot.paragraph("p00@" + viewId)).isNull(); // 前导零别名不识别
      assertThat(snapshot.paragraphs()).hasSize(2).containsOnlyKeys("p0@" + viewId, "p1@" + viewId);
      assertParagraphTokenSetMatches(rendered.markdown(), viewId, snapshot);
    } finally {
      doc.close();
    }
  }

  @Test
  void renderForEditRecordsOnlyProjectedWritableCellsInRaggedTable() {
    Document doc = Docx.create();
    try {
      var table = doc.addTable();
      var r0 = table.addRow();
      r0.addCell().text("h0");
      r0.addCell().text("h1");
      var r1 = table.addRow();
      r1.addCell().text("a0");
      r1.addCell().text("a1");
      r1.addCell().text("extra"); // 首行只有 2 列，第 2 行第 3 格不投影
      var r2 = table.addRow();
      r2.addCell().text("b0"); // 该行只有 1 格，第 2 格是补白格

      MarkdownView.Rendered rendered = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L);
      String viewId = rendered.snapshot().viewId();
      assertThat(rendered.markdown())
          .contains("| a0 | a1 |")
          .contains("| b0 |  |")
          .doesNotContain("extra");

      ReadSnapshot.TableAnchor anchor = rendered.snapshot().table("t0@" + viewId);
      assertThat(anchor).isNotNull();
      assertThat(anchor.raw()).isSameAs(table.raw());
      assertThat(anchor.rowCount()).isEqualTo(3);
      assertThat(anchor.rowCellCounts()).containsExactly(2, 3, 1);
      assertThat(anchor.cellRaw(0, 0)).isSameAs(table.row(0).cell(0).raw());
      assertThat(anchor.cellRaw(1, 1)).isSameAs(table.row(1).cell(1).raw());
      assertThat(anchor.cellRaw(2, 0)).isSameAs(table.row(2).cell(0).raw());
      // 未投影额外列、补白格、越界坐标均不可写
      assertThat(anchor.cellRaw(1, 2)).isNull();
      assertThat(anchor.cellRaw(2, 1)).isNull();
      assertThat(anchor.cellRaw(-1, 0)).isNull();
      assertThat(anchor.cellRaw(3, 0)).isNull();
      assertThat(anchor.cellRaw(0, 2)).isNull();
      assertThatThrownBy(() -> anchor.rowCellCounts().add(4))
          .isInstanceOf(UnsupportedOperationException.class);
      assertThatThrownBy(() -> rendered.snapshot().tables().clear())
          .isInstanceOf(UnsupportedOperationException.class);
      assertThatThrownBy(() -> rendered.snapshot().paragraphs().put("x", null))
          .isInstanceOf(UnsupportedOperationException.class);
    } finally {
      doc.close();
    }
  }

  @Test
  void renderForEditHardCutInsideFirstTokenRetreatsToLineStart() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("甲".repeat(200));
      String full = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).markdown();
      int commentStart = full.indexOf("<!-- p0@");
      assertThat(commentStart).isPositive();

      // 首行超长无换行：硬切点落在段尾标记注释内部 → 退到行首（0），不留下半截标记
      MarkdownView.Rendered cutInToken =
          MarkdownView.renderForEdit(doc, commentStart + 10, "doc-1", 1L);
      assertThat(cutInToken.truncated()).isTrue();
      assertThat(cutInToken.markdown()).isEqualTo("\n<!-- 已截断 -->\n");
      assertThat(cutInToken.snapshot()).isNotNull();
      assertThat(cutInToken.snapshot().paragraphs()).isEmpty();
      assertThat(cutInToken.snapshot().paragraph("p0@" + cutInToken.snapshot().viewId())).isNull();

      // 硬切在正文文本中（标记前）：只保留正文前缀，不签发段落锚点
      MarkdownView.Rendered cutInText = MarkdownView.renderForEdit(doc, 30, "doc-1", 1L);
      assertThat(cutInText.truncated()).isTrue();
      assertThat(cutInText.markdown()).isEqualTo("甲".repeat(30) + "\n<!-- 已截断 -->\n");
      assertThat(cutInText.snapshot().paragraphs()).isEmpty();

      // 切点恰在注释起点（start == cut）：整段标记不输出、不签发
      MarkdownView.Rendered cutAtStart = MarkdownView.renderForEdit(doc, commentStart, "doc-1", 1L);
      assertThat(cutAtStart.truncated()).isTrue();
      assertThat(cutAtStart.markdown()).doesNotContain("<!-- p0");
      assertThat(cutAtStart.snapshot().paragraphs()).isEmpty();
    } finally {
      doc.close();
    }
  }

  @Test
  void renderForEditCutBetweenParagraphAndCommentKeepsParagraphValid() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("第一段").addComment("审查员", "这条批注元数据足够长会被截在段落标记之后");
      doc.addParagraph("第二段");
      String full = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).markdown();
      int p0CommentEnd = full.indexOf(" -->", full.indexOf("<!-- p0@")) + " -->".length();

      MarkdownView.Rendered rendered =
          MarkdownView.renderForEdit(doc, p0CommentEnd + 5, "doc-1", 1L);
      assertThat(rendered.truncated()).isTrue();
      String viewId = rendered.snapshot().viewId();
      assertThat(rendered.markdown()).contains("<!-- p0@" + viewId + " -->").doesNotContain("批注");
      assertThat(rendered.markdown()).endsWith("\n<!-- 已截断 -->\n");
      assertThat(rendered.snapshot().paragraphs()).containsOnlyKeys("p0@" + viewId);
      assertThat(rendered.snapshot().paragraph("p0@" + viewId).index()).isZero();
      assertThat(rendered.snapshot().paragraph("p0@" + viewId).raw())
          .isSameAs(doc.paragraph(0).raw());
      assertParagraphTokenSetMatches(rendered.markdown(), viewId, rendered.snapshot());
    } finally {
      doc.close();
    }
  }

  @Test
  void renderForEditCutInsideTableDoesNotPublishTable() {
    Document doc = Docx.create();
    try {
      var table = doc.addTable();
      for (int r = 0; r < 8; r++) {
        var row = table.addRow();
        for (int c = 0; c < 3; c++) {
          row.addCell().text("r" + r + "c" + c);
        }
      }
      String full = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).markdown();
      int row4Start = full.indexOf("| r4c0");
      assertThat(row4Start).isPositive();

      MarkdownView.Rendered rendered = MarkdownView.renderForEdit(doc, row4Start + 3, "doc-1", 1L);
      assertThat(rendered.truncated()).isTrue();
      String viewId = rendered.snapshot().viewId();
      assertThat(rendered.markdown()).contains("r0c0").contains("r3c0").doesNotContain("t0@");
      // 表只展示了部分行、无完整表尾 → 不对表签发可写锚点；计数仍是正文遍历总口径
      assertThat(rendered.tables()).isEqualTo(1);
      assertThat(rendered.snapshot().tables()).isEmpty();
      assertThat(rendered.snapshot().table("t0@" + viewId)).isNull();
      assertTableTokenSetMatches(rendered.markdown(), viewId, rendered.snapshot());
    } finally {
      doc.close();
    }
  }

  @Test
  void renderForEditChecksBudgetAfterHeaderFooterAndRevisionLines() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("正文一段");
      doc.ensureHeader().addParagraph().addRun("页眉" + "长文本".repeat(80));
      doc.ensureFooter().addParagraph().addRun("页脚" + "长文本".repeat(80));
      doc.paragraph(0).addInsertion("审查员", "修订补充内容");

      String full = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).markdown();
      assertThat(full).contains("<!-- 页眉: ").contains("<!-- 页脚: ").contains("<!-- 修订 1 条 -->");
      assertThat(full.indexOf("<!-- 页眉: ")).isLessThan(full.indexOf("<!-- 页脚: "));
      assertThat(full.indexOf("<!-- 页脚: ")).isLessThan(full.indexOf("<!-- 修订 1 条 -->"));

      // 预算落在页眉元数据行中：严格视图在元数据追加后统一判截断，正文段锚点仍完整可见
      int p0End = full.indexOf(" -->", full.indexOf("<!-- p0@")) + " -->".length();
      String p0TextPrefix = full.substring(0, full.indexOf(" <!-- p0@"));
      MarkdownView.Rendered rendered = MarkdownView.renderForEdit(doc, p0End + 20, "doc-1", 1L);
      assertThat(rendered.truncated()).isTrue();
      String viewId = rendered.snapshot().viewId();
      assertThat(rendered.markdown())
          .isEqualTo(p0TextPrefix + " <!-- p0@" + viewId + " -->\n<!-- 已截断 -->\n");
      assertThat(rendered.snapshot().paragraph("p0@" + viewId)).isNotNull();
      assertThat(rendered.snapshot().paragraphs()).hasSize(1);
    } finally {
      doc.close();
    }
  }

  @Test
  void renderForEditAvoidsSplittingSurrogatePairsOnHardCut() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("😀".repeat(40));
      // maxChars=3 落在第 2 个 emoji 的高代理(2)与低代理(3)之间 → 退到 2，只留 1 个完整 emoji
      MarkdownView.Rendered r3 = MarkdownView.renderForEdit(doc, 3, "doc-1", 1L);
      assertThat(r3.truncated()).isTrue();
      assertThat(r3.markdown()).isEqualTo("😀\n<!-- 已截断 -->\n");
      assertThat(r3.snapshot().paragraphs()).isEmpty();
      assertNoUnpairedSurrogates(r3.markdown());

      // maxChars=1 落在第 1 个 emoji 内部 → 退到 0
      MarkdownView.Rendered r1 = MarkdownView.renderForEdit(doc, 1, "doc-1", 1L);
      assertThat(r1.markdown()).isEqualTo("\n<!-- 已截断 -->\n");
      assertNoUnpairedSurrogates(r1.markdown());
    } finally {
      doc.close();
    }
  }

  @Test
  void renderForEditReflectsVisibleAnchorChangesAtSameMaxChars() {
    Document doc = Docx.create();
    try {
      for (int i = 0; i < 6; i++) {
        doc.addParagraph("第" + i + "段" + "内容".repeat(20));
      }
      int maxChars = 300;
      MarkdownView.Rendered first = MarkdownView.renderForEdit(doc, maxChars, "doc-1", 1L);
      int visibleBefore = first.snapshot().paragraphs().size();
      assertThat(first.truncated()).isTrue();
      assertThat(visibleBefore).isPositive().isLessThan(6);
      assertThat(first.paragraphs()).isEqualTo(6); // 总数口径不因截断缩减
      assertParagraphTokenSetMatches(first.markdown(), first.snapshot().viewId(), first.snapshot());

      // 同一 max_chars 下给前段加更长内容 → 可见段落锚点减少，且与最终 markdown 中完整标记一致
      doc.paragraph(0).addRun("追加更多内容".repeat(30));
      MarkdownView.Rendered second = MarkdownView.renderForEdit(doc, maxChars, "doc-1", 1L);
      assertThat(second.truncated()).isTrue();
      assertThat(second.snapshot().paragraphs().size()).isLessThan(visibleBefore);
      assertThat(second.snapshot().viewId()).isNotEqualTo(first.snapshot().viewId());
      assertThat(second.paragraphs()).isEqualTo(6);
      assertParagraphTokenSetMatches(
          second.markdown(), second.snapshot().viewId(), second.snapshot());
      assertTableTokenSetMatches(second.markdown(), second.snapshot().viewId(), second.snapshot());
    } finally {
      doc.close();
    }
  }

  @Test
  void renderForEditEmptyDocumentProducesEmptyReadOnlySnapshot() {
    Document doc = Docx.create();
    try {
      MarkdownView.Rendered rendered = MarkdownView.renderForEdit(doc, 0, "doc-empty", 3L);
      assertThat(rendered.markdown()).isEmpty();
      assertThat(rendered.truncated()).isFalse();
      assertThat(rendered.paragraphs()).isZero();
      assertThat(rendered.tables()).isZero();
      ReadSnapshot snapshot = rendered.snapshot();
      assertThat(snapshot).isNotNull();
      assertThat(snapshot.docId()).isEqualTo("doc-empty");
      assertThat(snapshot.generation()).isEqualTo(3L);
      assertThat(snapshot.paragraphs()).isEmpty();
      assertThat(snapshot.tables()).isEmpty();
      assertThat(snapshot.paragraph(null)).isNull();
      assertThat(snapshot.table(null)).isNull();
      assertThat(snapshot.paragraph("p0@0000000000000000")).isNull();
    } finally {
      doc.close();
    }
  }

  private static String findReplyId(Document doc, String parentId) {
    for (var c : doc.comments().list()) {
      if (parentId.equals(c.parentId().orElse(null))) {
        return c.id();
      }
    }
    throw new AssertionError("未找到父批注回复: " + parentId);
  }

  private static void assertParagraphTokenSetMatches(
      String markdown, String viewId, ReadSnapshot snapshot) {
    Set<String> tokens = new HashSet<>();
    Matcher m = Pattern.compile("p\\d+@" + viewId).matcher(markdown);
    while (m.find()) {
      tokens.add(m.group());
    }
    assertThat(snapshot.paragraphs().keySet()).isEqualTo(tokens);
  }

  private static void assertTableTokenSetMatches(
      String markdown, String viewId, ReadSnapshot snapshot) {
    Set<String> tokens = new HashSet<>();
    Matcher m = Pattern.compile("t\\d+@" + viewId).matcher(markdown);
    while (m.find()) {
      tokens.add(m.group());
    }
    assertThat(snapshot.tables().keySet()).isEqualTo(tokens);
  }

  private static void assertNoUnpairedSurrogates(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (Character.isHighSurrogate(c)) {
        assertThat(i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1)))
            .as("位置 %d 高代理未配对", i)
            .isTrue();
        i++;
      } else {
        assertThat(Character.isLowSurrogate(c)).as("位置 %d 低代理孤立", i).isFalse();
      }
    }
  }

  /** 读 run 的 eastAsia 字体槽（core 公开 API 无此入口，测试经 raw 断言编译器兜底写入）。 */
  private static String eastAsia(io.github.nondirectional.docx.core.api.text.Run run) {
    CTRPr rpr = run.raw().getCTR().getRPr();
    if (rpr == null || rpr.sizeOfRFontsArray() == 0) {
      return null;
    }
    CTFonts fonts = rpr.getRFontsArray(0);
    return fonts.getEastAsia();
  }
}
