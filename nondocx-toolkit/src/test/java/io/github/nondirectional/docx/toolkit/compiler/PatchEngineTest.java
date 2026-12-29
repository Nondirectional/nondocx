package io.github.nondirectional.docx.toolkit.compiler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.style.Alignment;
import io.github.nondirectional.docx.core.api.style.HeadingLevel;
import io.github.nondirectional.docx.core.api.style.ListKind;
import io.github.nondirectional.docx.core.api.style.RunStyle;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.core.api.text.Run;
import io.github.nondirectional.docx.toolkit.compiler.PatchEngine.PatchException;
import io.github.nondirectional.docx.toolkit.compiler.PatchEngine.PatchResult;
import io.github.nondirectional.docx.toolkit.ref.DocumentRef;
import io.github.nondirectional.docx.toolkit.ref.ElementResolver;
import io.github.nondirectional.docx.toolkit.ref.ReadSnapshot;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTFonts;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRPr;

/**
 * {@link PatchEngine} 契约测试：各 op 的行为 + 原子性 + dry-run。
 *
 * <p>最重的断言是<b>原子性</b>：preflight 失败时文档必须保持原样（零写入）——这是 edit_document 对模型的承诺，坏了就是「部分应用」的静默错目标回归。
 */
class PatchEngineTest {

  private static final StyleProfile REPORT_CN = StyleProfile.builtin("report-cn");

  @Test
  void insertAfterAnchorWithHeadingParagraphAndList() {
    Document doc = sample();
    try {
      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  op(
                      "op", "insert",
                      "anchor", "p0",
                      "position", "after",
                      "block", "## 新小节 {align=center}\n\n- 待办一\n- 待办二")),
              REPORT_CN,
              false);
      assertThat(result.applied()).isEqualTo(1);
      // p0 后插入 3 个块：H2、两个列表项
      assertThat(doc.paragraph(0).text()).isEqualTo("第一段");
      assertThat(doc.paragraph(1).heading()).isEqualTo(HeadingLevel.H2);
      assertThat(doc.paragraph(1).alignment()).isEqualTo(Alignment.CENTER);
      assertThat(doc.paragraph(2).listKind()).isEqualTo(ListKind.BULLET);
      assertThat(doc.paragraph(3).listKind()).isEqualTo(ListKind.BULLET);
      assertThat(doc.paragraph(4).text()).isEqualTo("第二段");
    } finally {
      doc.close();
    }
  }

  @Test
  void insertAtStartAndEnd() {
    Document doc = sample();
    try {
      PatchEngine.apply(
          doc,
          ops(
              op("op", "insert", "position", "start", "block", "# 文首标题"),
              op("op", "insert", "position", "end", "block", "结尾一段。")),
          REPORT_CN,
          false);
      assertThat(doc.paragraph(0).heading()).isEqualTo(HeadingLevel.H1);
      assertThat(doc.paragraph(0).text()).isEqualTo("文首标题");
      assertThat(doc.paragraph(doc.paragraphs().size() - 1).text()).isEqualTo("结尾一段。");
    } finally {
      doc.close();
    }
  }

  @Test
  void insertTableOnlyAtEnd() {
    Document doc = sample();
    try {
      // 非末尾插表格 → preflight 拒绝
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op(
                              "op", "insert",
                              "anchor", "p0",
                              "position", "after",
                              "block", "| a | b |\n|---|---|\n| 1 | 2 |")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("表格")
          .hasMessageContaining("end");
      assertThat(doc.tables()).isEmpty();
      // end 插表格 → 成功
      PatchEngine.apply(
          doc,
          ops(
              op(
                  "op", "insert",
                  "position", "end",
                  "block", "| a | b |\n|---|---|\n| 1 | 2 |")),
          REPORT_CN,
          false);
      assertThat(doc.tables()).hasSize(1);
      assertThat(doc.tables().get(0).rows()).hasSize(2);
    } finally {
      doc.close();
    }
  }

  @Test
  void replaceTextInsideSingleRunKeepsRunStyle() {
    Document doc = sample();
    try {
      doc.paragraph(0).run(0).bold();
      PatchEngine.apply(
          doc,
          ops(op("op", "replace_text", "anchor", "p0", "find", "第一", "text", "首要")),
          REPORT_CN,
          false);
      assertThat(doc.paragraph(0).text()).isEqualTo("首要段");
      assertThat(doc.paragraph(0).run(0).isBold()).isTrue();
    } finally {
      doc.close();
    }
  }

  @Test
  void replaceTextAcrossRunsPreservesNeighborsWithoutWarning() {
    Document doc = sample();
    try {
      Paragraph p = doc.paragraph(0);
      while (p.inlineElements().size() > 0) {
        p.removeInlineElement(0);
      }
      p.addRun("前缀").bold();
      p.addRun("第一").color("C00000");
      p.addRun("段");
      p.addRun("后缀").italic();

      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(op("op", "replace_text", "anchor", "p0", "find", "第一段", "text", "新的整段")),
              REPORT_CN,
              false);
      assertThat(p.text()).isEqualTo("前缀新的整段后缀");
      assertThat(p.runs()).hasSize(3);
      assertThat(p.run(0).isBold()).isTrue();
      assertThat(p.run(1).text()).isEqualTo("新的整段");
      assertThat(p.run(1).color()).isEqualTo("C00000");
      assertThat(p.run(2).isItalic()).isTrue();
      assertThat(result.warnings()).isEmpty();
      assertThat(reopenedText(doc)).isEqualTo("前缀新的整段后缀");
    } finally {
      doc.close();
    }
  }

  @Test
  void deleteRemovesParagraphAndConflictIsRejected() {
    Document doc = sample();
    try {
      // delete p0 后再 replace_text p0 → 前序删除冲突，整体拒绝
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op("op", "delete", "anchor", "p0"),
                          op(
                              "op", "replace_text",
                              "anchor", "p0",
                              "find", "第一",
                              "text", "x")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("已被本 patch 前序 op 删除");
      assertThat(doc.paragraph(0).text()).isEqualTo("第一段");

      PatchEngine.apply(doc, ops(op("op", "delete", "anchor", "p1")), REPORT_CN, false);
      assertThat(doc.paragraphs()).hasSize(1);
      assertThat(doc.paragraph(0).text()).isEqualTo("第一段");
    } finally {
      doc.close();
    }
  }

  @Test
  void setStyleBodyAppliesProfileFontsSpacingIndent() {
    Document doc = sample();
    try {
      PatchEngine.apply(
          doc, ops(op("op", "set_style", "anchor", "p0", "style", "body")), REPORT_CN, false);
      var paragraph = doc.paragraph(0);
      assertThat(paragraph.lineSpacing()).isEqualTo(1.5);
      assertThat(paragraph.indentationFirstLine()).isEqualTo(480);
      assertThat(paragraph.run(0).font()).isEqualTo("Times New Roman");
      assertThat(eastAsia(paragraph.run(0))).isEqualTo("宋体");
      assertThat(paragraph.run(0).fontSize()).isEqualTo(12);
    } finally {
      doc.close();
    }
  }

  @Test
  void setStyleHeadingAndExplicitOverrides() {
    Document doc = sample();
    try {
      doc.paragraph(0).heading(HeadingLevel.H2);
      PatchEngine.apply(
          doc,
          ops(
              op("op", "set_style", "anchor", "p0", "style", "heading"),
              op("op", "set_style", "anchor", "p1", "align", "center", "line_spacing", 2.0)),
          REPORT_CN,
          false);
      assertThat(doc.paragraph(0).run(0).fontSize()).isEqualTo(14);
      assertThat(eastAsia(doc.paragraph(0).run(0))).isEqualTo("黑体");
      assertThat(doc.paragraph(1).alignment()).isEqualTo(Alignment.CENTER);
      assertThat(doc.paragraph(1).lineSpacing()).isEqualTo(2.0);
    } finally {
      doc.close();
    }
  }

  @Test
  void setStyleBoldItalicApplyToAllRunsAndStackOnBody() {
    Document doc = sample();
    try {
      doc.paragraph(0).addRun("追加");
      PatchEngine.apply(
          doc,
          ops(
              op("op", "set_style", "anchor", "p0", "style", "body", "bold", true),
              op("op", "set_style", "anchor", "p1", "italic", "false")),
          REPORT_CN,
          false);
      // bold 与 style=body 叠加：字体/字号来自 profile，bold 作用于全部 run
      assertThat(doc.paragraph(0).run(0).isBold()).isTrue();
      assertThat(doc.paragraph(0).run(1).isBold()).isTrue();
      assertThat(doc.paragraph(0).run(0).font()).isEqualTo("Times New Roman");
      assertThat(eastAsia(doc.paragraph(0).run(0))).isEqualTo("宋体");
      // italic=false 显式关闭
      assertThat(doc.paragraph(1).run(0).isItalic()).isFalse();
      // body 行距等段落属性仍生效
      assertThat(doc.paragraph(0).lineSpacing()).isEqualTo(1.5);
    } finally {
      doc.close();
    }
  }

  @Test
  void setStyleRejectsNonBooleanBoldAtomically() {
    Document doc = sample();
    try {
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(op("op", "set_style", "anchor", "p0", "bold", "yes")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("bold")
          .hasMessageContaining("布尔");
      assertThat(doc.paragraph(0).run(0).isBold()).isFalse();
    } finally {
      doc.close();
    }
  }

  @Test
  void replaceTextWithBoldMarkerSplitsRunPreservingSurroundingStyle() {
    Document doc = sample();
    try {
      var paragraph = doc.paragraph(0); // 「第一段」
      paragraph.run(0).fontSize(14);
      var ctr = paragraph.run(0).raw().getCTR();
      var rpr = ctr.isSetRPr() ? ctr.getRPr() : ctr.addNewRPr();
      var fonts = rpr.sizeOfRFontsArray() > 0 ? rpr.getRFontsArray(0) : rpr.addNewRFonts();
      fonts.setEastAsia("宋体");

      PatchEngine.apply(
          doc,
          ops(op("op", "replace_text", "anchor", "p0", "find", "第一", "text", "**首要**")),
          REPORT_CN,
          false);

      // 源 run 前缀为空已移除；替换片段 + 后缀各成 run，均继承源样式（字号 + eastAsia 槽）
      assertThat(paragraph.text()).isEqualTo("首要段");
      assertThat(paragraph.runs()).hasSize(2);
      assertThat(paragraph.run(0).text()).isEqualTo("首要");
      assertThat(paragraph.run(0).isBold()).isTrue();
      assertThat(paragraph.run(1).text()).isEqualTo("段");
      assertThat(paragraph.run(1).isBold()).isFalse();
      assertThat(paragraph.run(0).fontSize()).isEqualTo(14);
      assertThat(paragraph.run(1).fontSize()).isEqualTo(14);
      assertThat(eastAsia(paragraph.run(0))).isEqualTo("宋体");
      assertThat(eastAsia(paragraph.run(1))).isEqualTo("宋体");
    } finally {
      doc.close();
    }
  }

  @Test
  void replaceTextWithMarkerAcrossRunsAppliesSpanSequenceWithoutWarning() {
    Document doc = sample();
    try {
      Paragraph p = doc.paragraph(0);
      while (p.inlineElements().size() > 0) {
        p.removeInlineElement(0);
      }
      p.addRun("前缀").color("112233");
      p.addRun("第一");
      p.addRun("段");
      p.addRun("后缀");

      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  op(
                      "op", "replace_text",
                      "anchor", "p0",
                      "find", "第一段",
                      "text", "**新的**整段")),
              REPORT_CN,
              false);
      assertThat(p.text()).isEqualTo("前缀新的整段后缀");
      assertThat(p.runs()).hasSize(4);
      assertThat(p.run(0).text()).isEqualTo("前缀");
      assertThat(p.run(0).isBold()).isFalse();
      assertThat(p.run(0).color()).isEqualTo("112233");
      assertThat(p.run(1).text()).isEqualTo("新的");
      assertThat(p.run(1).isBold()).isTrue();
      assertThat(p.run(2).text()).isEqualTo("整段");
      assertThat(p.run(2).isBold()).isFalse();
      assertThat(p.run(3).text()).isEqualTo("后缀");
      assertThat(p.run(3).isBold()).isFalse();
      assertThat(result.warnings()).isEmpty();
      assertThat(reopenedText(doc)).isEqualTo("前缀新的整段后缀");
    } finally {
      doc.close();
    }
  }

  @Test
  void replaceTextFormattedHandlesAllNonOverlappingOccurrences() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("甲乙甲乙甲");
      PatchEngine.apply(
          doc,
          ops(op("op", "replace_text", "anchor", "p0", "find", "甲乙", "text", "**XY**")),
          REPORT_CN,
          false);
      // 与 String.replace 的非重叠语义一致：两处命中 + 尾缀
      assertThat(doc.paragraph(0).text()).isEqualTo("XYXY甲");
      assertThat(doc.paragraph(0).runs()).hasSize(3);
      assertThat(doc.paragraph(0).run(0).isBold()).isTrue();
      assertThat(doc.paragraph(0).run(1).isBold()).isTrue();
      assertThat(doc.paragraph(0).run(2).isBold()).isFalse();
      assertThat(doc.paragraph(0).run(2).text()).isEqualTo("甲");
    } finally {
      doc.close();
    }
  }

  @Test
  void replaceTextUnmatchedMarkerStaysLiteralSingleRun() {
    Document doc = sample();
    try {
      // 未闭合的单个 * 不是标记：按纯文本原位替换
      PatchEngine.apply(
          doc,
          ops(op("op", "replace_text", "anchor", "p0", "find", "第一", "text", "3*4")),
          REPORT_CN,
          false);
      assertThat(doc.paragraph(0).text()).isEqualTo("3*4段");
      assertThat(doc.paragraph(0).runs()).hasSize(1);
      assertThat(doc.paragraph(0).run(0).isItalic()).isFalse();
    } finally {
      doc.close();
    }
  }

  @Test
  void replaceTextFormattedSurvivesSaveAndReopen(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("formatted.docx");
    Document doc = sample();
    try {
      doc.paragraph(0).run(0).fontSize(14);
      PatchEngine.apply(
          doc,
          ops(op("op", "replace_text", "anchor", "p0", "find", "第一", "text", "**首要**")),
          REPORT_CN,
          false);
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document reopened = Docx.open(file)) {
      // save+reopen 才能暴露「拷贝写进了非树对象」这类 POI 缓存陷阱
      assertThat(reopened.paragraph(0).text()).isEqualTo("首要段");
      assertThat(reopened.paragraph(0).run(0).text()).isEqualTo("首要");
      assertThat(reopened.paragraph(0).run(0).isBold()).isTrue();
      assertThat(reopened.paragraph(0).run(0).fontSize()).isEqualTo(14);
      assertThat(reopened.paragraph(0).run(1).text()).isEqualTo("段");
      assertThat(reopened.paragraph(0).run(1).isBold()).isFalse();
    }
  }

  @Test
  void tableOpsSetCellAndAddRow() {
    Document doc = sample();
    try {
      PatchEngine.apply(
          doc,
          ops(
              op(
                  "op", "insert",
                  "position", "end",
                  "block", "| 模块 | 状态 |\n|---|---|\n| core | 进行中 |")),
          REPORT_CN,
          false);
      // t0 短 ID 寻址
      PatchEngine.apply(
          doc,
          ops(
              op(
                  "op", "table.set_cell",
                  "anchor", "t0",
                  "row", 1,
                  "col", 1,
                  "text", "已完成"),
              op("op", "table.add_row", "anchor", "t0", "cells", List.of("toolkit", "进行中"))),
          REPORT_CN,
          false);
      var table = doc.tables().get(0);
      assertThat(table.rows()).hasSize(3);
      assertThat(table.rows().get(1).cells().get(1).text()).isEqualTo("已完成");
      assertThat(table.rows().get(2).cells().get(0).text()).isEqualTo("toolkit");
      assertThat(table.rows().get(2).cantSplit()).isTrue();

      // set_cell 的 text 支持行内标记：**加粗** → 文本剥标记 + 加粗 run
      PatchEngine.apply(
          doc,
          ops(op("op", "table.set_cell", "anchor", "t0", "row", 1, "col", 0, "text", "**核心**")),
          REPORT_CN,
          false);
      var styled = doc.tables().get(0).rows().get(1).cells().get(0);
      assertThat(styled.text()).isEqualTo("核心");
      assertThat(styled.paragraph(0).run(0).isBold()).isTrue();
    } finally {
      doc.close();
    }
  }

  @Test
  void atomicPreflightFailureLeavesDocumentUntouched() {
    Document doc = sample();
    try {
      String before = doc.paragraph(1).text();
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          // op[0] 合法（会被应用）
                          op("op", "insert", "position", "end", "block", "追加段。"),
                          // op[1] 非法：锚点不存在
                          op("op", "set_style", "anchor", "p99", "style", "body"),
                          // op[2] 非法：find 不在段落中
                          op(
                              "op", "replace_text",
                              "anchor", "p0",
                              "find", "不存在的内容",
                              "text", "x")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class);
      // 零写入：段落数与文本保持原样
      assertThat(doc.paragraphs()).hasSize(2);
      assertThat(doc.paragraph(1).text()).isEqualTo(before);
      assertThat(doc.paragraph(0).text()).isEqualTo("第一段");
    } finally {
      doc.close();
    }
  }

  @Test
  void dryRunReturnsPlanWithoutWriting() {
    Document doc = sample();
    try {
      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  op("op", "insert", "position", "end", "block", "追加段。"),
                  op("op", "set_style", "anchor", "p0", "style", "body")),
              REPORT_CN,
              true);
      assertThat(result.dryRun()).isTrue();
      assertThat(result.planned()).hasSize(2);
      assertThat(result.planned().get(0)).contains("insert");
      // 未写入
      assertThat(doc.paragraphs()).hasSize(2);
      assertThat(doc.paragraph(0).lineSpacing()).isLessThanOrEqualTo(0);
      // dry-run 也会做 preflight：非法 op 同样整体报错
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(doc, ops(op("op", "delete", "anchor", "p9")), REPORT_CN, true))
          .isInstanceOf(PatchException.class);
    } finally {
      doc.close();
    }
  }

  @Test
  void emptyOpsAndUnknownOpAreRejected() {
    Document doc = sample();
    try {
      assertThatThrownBy(() -> PatchEngine.apply(doc, List.of(), REPORT_CN, false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("ops 为空");
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(doc, ops(op("op", "rename", "anchor", "p0")), REPORT_CN, false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("未知操作类型");
    } finally {
      doc.close();
    }
  }

  // ==================== tracked.* op（v2） ====================

  @Test
  void trackedReplaceCreatesMinimalDiffRevisions() throws Exception {
    java.nio.file.Path file = java.nio.file.Files.createTempFile("tracked-replace", ".docx");
    Document doc = Docx.create();
    try {
      doc.addParagraph("正文");
      doc.addParagraph("合同金额为一百万元。");
      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  op(
                      "op", "tracked.replace",
                      "anchor", "p1",
                      "find", "一百万元",
                      "text", "两百万元",
                      "author", "审查员")),
              REPORT_CN,
              false);
      assertThat(result.applied()).isEqualTo(1);
      assertThat(result.changed()).containsExactly("p1");
      // 最小 diff：只 del「一百万元」+ ins 紧随其后，两句修订
      assertThat(doc.trackedChanges().list()).hasSize(2);
      assertThat(doc.trackedChanges().list()).allMatch(c -> "审查员".equals(c.author()));
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document opened = Docx.open(file)) {
      // accept 后正文完成替换（accept/reject 改动 POI 缓存之下，按惯例 save+reopen 再读）
      assertThat(opened.trackedChanges().acceptAll()).isEqualTo(2);
      java.nio.file.Path accepted = java.nio.file.Path.of(file + ".accepted.docx");
      opened.save(accepted);
      try (Document result = Docx.open(accepted)) {
        assertThat(result.paragraph(1).text()).isEqualTo("合同金额为两百万元。");
      }
    }
  }

  @Test
  void trackedReplaceWithInlineFormatCreatesOneInsWithStyledRuns() throws Exception {
    java.nio.file.Path file = java.nio.file.Files.createTempFile("tracked-fmt-replace", ".docx");
    Document doc = Docx.create();
    try {
      doc.addParagraph("结论：待定。");
      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  op(
                      "op", "tracked.replace",
                      "anchor", "p0",
                      "find", "待定",
                      "text", "**通过**（修订版）",
                      "author", "审查员")),
              REPORT_CN,
              false);
      assertThat(result.applied()).isEqualTo(1);
      // del + 一条 ins（读侧聚合，多 run 文本拼接）；无字面星号
      var changes = doc.trackedChanges().list();
      assertThat(changes).hasSize(2);
      var ins =
          changes.stream()
              .filter(
                  c ->
                      c.type()
                          == io.github.nondirectional.docx.core.api.track.TrackedChangeType.INS)
              .findFirst()
              .orElseThrow();
      assertThat(
              ((io.github.nondirectional.docx.core.api.track.TextChangeDetails) ins.details())
                  .text())
          .isEqualTo("通过（修订版）");
      // ins 内两个 run：首个粗体，次个无格式（源 run 无 rPr，plain span 不产生 rPr）
      var rList = ins.raw().getRList();
      assertThat(rList).hasSize(2);
      assertThat(rList.get(0).getRPr().sizeOfBArray()).isEqualTo(1);
      assertThat(rList.get(1).isSetRPr() ? rList.get(1).getRPr().sizeOfBArray() : 0).isZero();
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document opened = Docx.open(file)) {
      // save+reopen 后格式落盘；accept 后正文完成带格式替换
      var ins =
          opened.trackedChanges().list().stream()
              .filter(
                  c ->
                      c.type()
                          == io.github.nondirectional.docx.core.api.track.TrackedChangeType.INS)
              .findFirst()
              .orElseThrow();
      assertThat(ins.raw().getRList().get(0).getRPr().sizeOfBArray()).isEqualTo(1);
      assertThat(opened.trackedChanges().acceptAll()).isEqualTo(2);
      java.nio.file.Path accepted = java.nio.file.Path.of(file + ".accepted.docx");
      opened.save(accepted);
      try (Document result = Docx.open(accepted)) {
        assertThat(result.paragraph(0).text()).isEqualTo("结论：通过（修订版）。");
        // accept 拆掉 ins 包装后，加粗 run 进入普通 runs() 视图
        assertThat(result.paragraph(0).run(1).isBold()).isTrue();
        assertThat(result.paragraph(0).run(2).isBold()).isFalse();
      }
    }
  }

  @Test
  void trackedInsertWithInlineFormatStylesRunsInOneRevision() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("正文");
      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  op(
                      "op", "tracked.insert",
                      "anchor", "p0",
                      "text", "**要点**说明",
                      "author", "审查员")),
              REPORT_CN,
              false);
      assertThat(result.applied()).isEqualTo(1);
      // 一条 INS 修订（不是每个 span 一条）
      var changes = doc.trackedChanges().list();
      assertThat(changes).hasSize(1);
      assertThat(changes.get(0).type())
          .isEqualTo(io.github.nondirectional.docx.core.api.track.TrackedChangeType.INS);
      var rList = changes.get(0).raw().getRList();
      assertThat(rList).hasSize(2);
      assertThat(rList.get(0).getRPr().sizeOfBArray()).isEqualTo(1);
      assertThat(rList.get(1).isSetRPr() ? rList.get(1).getRPr().sizeOfBArray() : 0).isZero();
    } finally {
      doc.close();
    }
  }

  @Test
  void trackedReplaceAllOccurrencesAndTrackedInsertDelete() throws Exception {
    java.nio.file.Path file = java.nio.file.Files.createTempFile("tracked-multi", ".docx");
    Document doc = Docx.create();
    try {
      doc.addParagraph("TODO 甲，TODO 乙。");
      PatchEngine.apply(
          doc,
          ops(
              op(
                  "op",
                  "tracked.replace",
                  "anchor",
                  "p0",
                  "find",
                  "TODO",
                  "text",
                  "完成",
                  "author",
                  "a")),
          REPORT_CN,
          false);
      // 两处命中 → 2 del + 2 ins
      assertThat(doc.trackedChanges().list()).hasSize(4);
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document opened = Docx.open(file)) {
      assertThat(opened.trackedChanges().acceptAll()).isEqualTo(4);
      java.nio.file.Path accepted = java.nio.file.Path.of(file + ".accepted.docx");
      opened.save(accepted);
      try (Document result = Docx.open(accepted)) {
        assertThat(result.paragraph(0).text()).isEqualTo("完成 甲，完成 乙。");
      }
    }

    // tracked.insert：段末追加 ins 修订；tracked.delete：find 定位删除
    Document second = Docx.create();
    try {
      second.addParagraph("段落。");
      second.addParagraph("删除我：目标文本。");
      PatchEngine.apply(
          second,
          ops(
              op("op", "tracked.insert", "anchor", "p0", "text", "（补）", "author", "a"),
              op("op", "tracked.delete", "anchor", "p1", "find", "目标文本", "author", "a")),
          REPORT_CN,
          false);
      assertThat(second.trackedChanges().list()).hasSize(2);
      assertThat(second.trackedChanges().list().get(0).author()).isEqualTo("a");
      // del 已从 text() 移除（POI 盲区：ins 不可见、del 移除）
      assertThat(second.paragraph(1).text()).isEqualTo("删除我：。");
    } finally {
      second.close();
    }
  }

  @Test
  void sameAnchorTextOpsAreExclusivelyClaimed() {
    Document doc = sample();
    try {
      // replace_text 与 tracked.replace 同锚点 → 整体拒绝、零写入
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op("op", "replace_text", "anchor", "p0", "find", "第一", "text", "x"),
                          op(
                              "op", "tracked.replace",
                              "anchor", "p0",
                              "find", "第一",
                              "text", "y",
                              "author", "a")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("至多一个改文本 op");
      assertThat(doc.paragraph(0).text()).isEqualTo("第一段");
      assertThat(doc.trackedChanges().list()).isEmpty();
      // 不同锚点的 tracked ops 可同批
      PatchEngine.apply(
          doc,
          ops(
              op(
                  "op",
                  "tracked.replace",
                  "anchor",
                  "p0",
                  "find",
                  "第一",
                  "text",
                  "首要",
                  "author",
                  "a"),
              op("op", "tracked.insert", "anchor", "p1", "text", "尾", "author", "a")),
          REPORT_CN,
          false);
      assertThat(doc.trackedChanges().list()).hasSize(3);
    } finally {
      doc.close();
    }
  }

  @Test
  void trackedPreflightValidatesFindAndAuthorAtomically() {
    Document doc = sample();
    try {
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op(
                              "op",
                              "tracked.replace",
                              "anchor",
                              "p0",
                              "find",
                              "没有的",
                              "text",
                              "x",
                              "author",
                              "a")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("找不到");
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(op("op", "tracked.delete", "anchor", "p0", "find", "第一")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("author");
      assertThat(doc.trackedChanges().list()).isEmpty();
      assertThat(doc.paragraph(0).text()).isEqualTo("第一段");
    } finally {
      doc.close();
    }
  }

  // ==================== tracked.set_style op（v5） ====================

  @Test
  void trackedSetStyleBoldsPhraseInsideSharedRunAndKeepsText() throws Exception {
    java.nio.file.Path file = java.nio.file.Files.createTempFile("tracked-set-style", ".docx");
    Document doc = Docx.create();
    try {
      // 目标词与邻文同 run：必须先拆 run 再只对目标 run 提交 rPrChange
      doc.addParagraph("本月风险指标：逾期率 3.2%，环比上升 0.4 个百分点。");
      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  op(
                      "op",
                      "tracked.set_style",
                      "anchor",
                      "p0",
                      "find",
                      "逾期率",
                      "bold",
                      true,
                      "author",
                      "审查员")),
              REPORT_CN,
              false);
      assertThat(result.applied()).isEqualTo(1);
      assertThat(result.changed()).containsExactly("p0");
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document opened = Docx.open(file)) {
      // save+reopen：恰好 1 条 RPR_CHANGE，author 正确，newSummary 含 b、oldSummary 不含 b
      var changes = opened.trackedChanges().list();
      assertThat(changes).hasSize(1);
      var change = changes.get(0);
      assertThat(change.type())
          .isEqualTo(io.github.nondirectional.docx.core.api.track.TrackedChangeType.RPR_CHANGE);
      assertThat(change.author()).isEqualTo("审查员");
      var details =
          (io.github.nondirectional.docx.core.api.track.PropertyChangeDetails) change.details();
      assertThat(details.newSummary()).contains("b");
      assertThat(details.oldSummary()).doesNotContain("b");
      // 目标词加粗、邻文不加粗（严格子集）、段落文本不变
      io.github.nondirectional.docx.core.api.text.Paragraph p = opened.paragraph(0);
      assertThat(p.text()).isEqualTo("本月风险指标：逾期率 3.2%，环比上升 0.4 个百分点。");
      boolean targetBold = false;
      boolean neighborPlain = false;
      for (var run : p.runs()) {
        if (run.text().contains("逾期率")) {
          targetBold = run.isBold();
        } else if (!run.text().isBlank()) {
          assertThat(run.isBold()).as("run「%s」不应被加粗", run.text()).isFalse();
          neighborPlain = true;
        }
      }
      assertThat(targetBold).as("含「逾期率」的 run 应为粗体").isTrue();
      assertThat(neighborPlain).as("段内应有未加粗的邻文 run（严格子集，防整段加粗退化）").isTrue();
    }
  }

  @Test
  void trackedSetStyleAcceptKeepsBoldAndRejectRestores() throws Exception {
    // accept：样式保留、修订消失；reject：还原旧样式（accept/reject 在 POI 缓存之下改动，一律 save+reopen 再断言）
    java.nio.file.Path file = java.nio.file.Files.createTempFile("tracked-style-accept", ".docx");
    Document doc = Docx.create();
    try {
      doc.addParagraph("本月风险指标：逾期率 3.2%。");
      PatchEngine.apply(
          doc,
          ops(
              op(
                  "op",
                  "tracked.set_style",
                  "anchor",
                  "p0",
                  "find",
                  "逾期率",
                  "bold",
                  true,
                  "author",
                  "审查员")),
          REPORT_CN,
          false);
      doc.save(file);
    } finally {
      doc.close();
    }
    // accept 路径：删 rPrChange 标记，新值（加粗）生效
    try (Document opened = Docx.open(file)) {
      String id = opened.trackedChanges().list().get(0).id();
      opened.trackedChanges().acceptProperty(id);
      java.nio.file.Path accepted = java.nio.file.Path.of(file + ".accepted.docx");
      opened.save(accepted);
      try (Document result = Docx.open(accepted)) {
        assertThat(result.trackedChanges().list()).isEmpty();
        assertThat(boldOfRunContaining(result.paragraph(0), "逾期率")).isTrue();
      }
    }
    // reject 路径：旧值树整树覆盖（reject 后 POI 句柄断连，save+reopen 读）
    try (Document opened = Docx.open(file)) {
      String id = opened.trackedChanges().list().get(0).id();
      opened.trackedChanges().rejectProperty(id);
      java.nio.file.Path rejected = java.nio.file.Path.of(file + ".rejected.docx");
      opened.save(rejected);
      try (Document result = Docx.open(rejected)) {
        assertThat(result.trackedChanges().list()).isEmpty();
        assertThat(boldOfRunContaining(result.paragraph(0), "逾期率")).isFalse();
        assertThat(result.paragraph(0).text()).isEqualTo("本月风险指标：逾期率 3.2%。");
      }
    }
  }

  @Test
  void trackedSetStylePreflightRejectsMissingFormatFindMissAndAnchorConflict() {
    Document doc = sample();
    try {
      // bold/italic 均缺省 → 拒绝并就地教学正确写法
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op(
                              "op",
                              "tracked.set_style",
                              "anchor",
                              "p0",
                              "find",
                              "第一",
                              "author",
                              "a")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("至少提供 bold 或 italic")
          .hasMessageContaining("bold");
      // find 未命中 → 拒绝并教学正确写法
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op(
                              "op",
                              "tracked.set_style",
                              "anchor",
                              "p0",
                              "find",
                              "没有的",
                              "bold",
                              true,
                              "author",
                              "a")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("找不到")
          .hasMessageContaining("正确写法");
      // 同锚点与 replace_text 同批 → 整体拒绝提示拆批（拆 run 重建 run 结构，纳入独占）
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op("op", "replace_text", "anchor", "p0", "find", "第一", "text", "x"),
                          op(
                              "op",
                              "tracked.set_style",
                              "anchor",
                              "p0",
                              "find",
                              "第一",
                              "bold",
                              true,
                              "author",
                              "a")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("至多一个改文本 op");
      // 原子性：零写入（无修订、未拆 run、文本未动）
      assertThat(doc.paragraph(0).text()).isEqualTo("第一段");
      assertThat(doc.paragraph(0).runs()).hasSize(1);
      assertThat(doc.trackedChanges().list()).isEmpty();
    } finally {
      doc.close();
    }
  }

  @Test
  void trackedSetStyleHandlesMultipleOccurrencesAndItalicOff() throws Exception {
    java.nio.file.Path file = java.nio.file.Files.createTempFile("tracked-style-multi", ".docx");
    Document doc = Docx.create();
    try {
      doc.addParagraph("关键 甲，关键 乙。"); // 单 run 两处命中 → 全部处理
      doc.addParagraph("重点倾斜文字。"); // 斜体 run，取消其中「倾斜」的斜体
      doc.paragraph(1).run(0).italic();
      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  op(
                      "op",
                      "tracked.set_style",
                      "anchor",
                      "p0",
                      "find",
                      "关键",
                      "bold",
                      true,
                      "author",
                      "审查员"),
                  op(
                      "op",
                      "tracked.set_style",
                      "anchor",
                      "p1",
                      "find",
                      "倾斜",
                      "italic",
                      false,
                      "author",
                      "审查员")),
              REPORT_CN,
              false);
      assertThat(result.applied()).isEqualTo(2);
      // 本 op 不改文本（拆 run 保持拼接文本不变）
      assertThat(doc.paragraph(0).text()).isEqualTo("关键 甲，关键 乙。");
      assertThat(doc.paragraph(1).text()).isEqualTo("重点倾斜文字。");
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document opened = Docx.open(file)) {
      // 两处命中 → 2 条 + 取消斜体 1 条 = 3 条 RPR_CHANGE（无 DEL/INS——不是文本替换）
      var changes = opened.trackedChanges().list();
      assertThat(changes).hasSize(3);
      assertThat(changes)
          .allMatch(
              c ->
                  c.type()
                      == io.github.nondirectional.docx.core.api.track.TrackedChangeType.RPR_CHANGE);
      int boldHits = 0;
      for (var run : opened.paragraph(0).runs()) {
        if (run.text().contains("关键")) {
          assertThat(run.isBold()).as("run「%s」应为粗体", run.text()).isTrue();
          boldHits++;
        } else if (!run.text().isBlank()) {
          assertThat(run.isBold()).as("run「%s」不应被加粗", run.text()).isFalse();
        }
      }
      assertThat(boldHits).isEqualTo(2);
      // italic=false 写 w:val="off"：目标 run 取消斜体且仍有 RPR_CHANGE；邻文斜体保留
      assertThat(italicOfRunContaining(opened.paragraph(1), "倾斜")).isFalse();
      assertThat(italicOfRunContaining(opened.paragraph(1), "重点")).isTrue();
    }
  }

  private static boolean boldOfRunContaining(
      io.github.nondirectional.docx.core.api.text.Paragraph paragraph, String needle) {
    for (var run : paragraph.runs()) {
      if (run.text().contains(needle)) {
        return run.isBold();
      }
    }
    throw new IllegalStateException("未找到含「" + needle + "」的 run");
  }

  private static boolean italicOfRunContaining(
      io.github.nondirectional.docx.core.api.text.Paragraph paragraph, String needle) {
    for (var run : paragraph.runs()) {
      if (run.text().contains(needle)) {
        return run.isItalic();
      }
    }
    throw new IllegalStateException("未找到含「" + needle + "」的 run");
  }

  // ==================== footer.set_page_number op（v2） ====================

  @Test
  void footerPageNumberAppendsCachedFieldReadableByPoi() {
    Document doc = Docx.create();
    try {
      doc.addParagraph("正文");
      doc.ensureFooter().addParagraph().addRun("页脚");
      int paragraphsBefore = doc.paragraphs().size();
      PatchResult result =
          PatchEngine.apply(doc, ops(op("op", "footer.set_page_number")), REPORT_CN, false);
      assertThat(result.changed()).containsExactly("footer");
      // 正文不动
      assertThat(doc.paragraphs()).hasSize(paragraphsBefore);
      assertThat(doc.paragraph(0).text()).isEqualTo("正文");
      // POI 文本读侧能读到「第 1 页」（带缓存结果的域）
      String footerText = doc.footer().text();
      assertThat(footerText).contains("第").contains("1");
      assertThat(footerText).doesNotContain("{page}");
      // 域指令确实写入（PAGE）
      boolean hasPageInstr = false;
      for (var run : doc.footer().paragraph(1).raw().getRuns()) {
        if (run.getCTR().sizeOfInstrTextArray() > 0
            && run.getCTR().getInstrTextArray(0).getStringValue().contains("PAGE")) {
          hasPageInstr = true;
        }
      }
      assertThat(hasPageInstr).isTrue();
    } finally {
      doc.close();
    }
  }

  @Test
  void footerPageNumberCustomFormatAndValidation() {
    Document doc = Docx.create();
    try {
      // 自定义 format：PAGE + NUMPAGES 双域
      PatchEngine.apply(
          doc,
          ops(op("op", "footer.set_page_number", "format", "第 {page} 页 / 共 {pages} 页")),
          REPORT_CN,
          false);
      assertThat(doc.footer().text()).contains("第 1 页 / 共 1 页");
      // 无占位符 / 未知占位符 → 拒绝且不创建页脚段落
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(op("op", "footer.set_page_number", "format", "第几页")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("{page}");
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(op("op", "footer.set_page_number", "format", "第 {count} 页")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("{count}");
      assertThat(doc.footer().paragraphs()).hasSize(1);
      // 页脚 op 可与正文 op 同批（不占锚点）
      doc.addParagraph("正文段");
      PatchEngine.apply(
          doc,
          ops(
              op("op", "footer.set_page_number"),
              op("op", "replace_text", "anchor", "p0", "find", "正文", "text", "改写")),
          REPORT_CN,
          false);
      assertThat(doc.paragraph(0).text()).isEqualTo("改写段");
      assertThat(doc.footer().paragraphs()).hasSize(2);
    } finally {
      doc.close();
    }
  }

  // ==================== header.set_text op（v4） ====================

  @Test
  void headerSetTextAppendsParagraphWithInlineBoldRun() {
    Document doc = sample();
    try {
      int paragraphsBefore = doc.paragraphs().size();
      PatchResult result =
          PatchEngine.apply(
              doc, ops(op("op", "header.set_text", "text", "**机密** 内部文档")), REPORT_CN, false);
      assertThat(result.changed()).containsExactly("header");
      // 正文完全不动（写入目标在正文之外，不占段落锚点）
      assertThat(doc.paragraphs()).hasSize(paragraphsBefore);
      assertThat(doc.paragraph(0).text()).isEqualTo("第一段");
      // 页眉文本 = 剥标记后的拼接内容（Header.text() 多段落以换行拼接，此处用 contains）
      assertThat(doc.header().text()).contains("机密 内部文档").doesNotContain("**");
      // **粗体** 落 run：首 run 加粗，其余 run 非粗体
      assertThat(doc.header().paragraph(0).run(0).isBold()).isTrue();
      assertThat(doc.header().paragraph(0).run(0).text()).isEqualTo("机密");
      assertThat(doc.header().paragraph(0).run(1).isBold()).isFalse();
      assertThat(doc.header().paragraph(0).run(1).text()).isEqualTo(" 内部文档");
    } finally {
      doc.close();
    }
  }

  @Test
  void headerSetTextValidationAppendSemanticsAndBatchCoexistence() {
    Document doc = sample();
    try {
      // text 缺失 / 空白 → preflight 拒绝且零写入（seed 无页眉，拒绝后仍无页眉）
      assertThatThrownBy(
              () -> PatchEngine.apply(doc, ops(op("op", "header.set_text")), REPORT_CN, false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("text");
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc, ops(op("op", "header.set_text", "text", "   ")), REPORT_CN, false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("空白");
      assertThat(doc.header()).isNull();
      assertThat(doc.paragraphs()).hasSize(2);
      // 追加语义：两次调用页眉追加两段（不替换既有段）
      PatchEngine.apply(doc, ops(op("op", "header.set_text", "text", "第一行")), REPORT_CN, false);
      // 页眉 op 可与正文 op 同批（不占锚点，replace_text 不受影响）
      PatchEngine.apply(
          doc,
          ops(
              op("op", "header.set_text", "text", "第二行"),
              op("op", "replace_text", "anchor", "p0", "find", "第一段", "text", "改写")),
          REPORT_CN,
          false);
      assertThat(doc.header().paragraphs()).hasSize(2);
      assertThat(doc.header().paragraph(0).text()).isEqualTo("第一行");
      assertThat(doc.header().paragraph(1).text()).isEqualTo("第二行");
      assertThat(doc.paragraph(0).text()).isEqualTo("改写");
    } finally {
      doc.close();
    }
  }

  // ==================== comment.add op（v3） ====================

  @Test
  void commentAddCreatesWholeParagraphCommentReadableBack() {
    Document doc = sample();
    try {
      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  op(
                      "op", "comment.add",
                      "anchor", "p1",
                      "text", "这段需要补充依据",
                      "author", "审查员")),
              REPORT_CN,
              false);
      assertThat(result.changed()).containsExactly("p1");
      // 文档级读回：1 条，author/text 正确
      assertThat(doc.comments().list()).hasSize(1);
      assertThat(doc.comments().list().get(0).author()).isEqualTo("审查员");
      assertThat(doc.comments().list().get(0).text()).isEqualTo("这段需要补充依据");
      // comment→paragraph 映射：挂在 p1，不挂 p0
      assertThat(doc.paragraph(0).comments()).isEmpty();
      assertThat(doc.paragraph(1).comments()).hasSize(1);
      // 批注不改正文
      assertThat(doc.paragraph(1).text()).isEqualTo("第二段");
    } finally {
      doc.close();
    }
  }

  @Test
  void commentAddValidatesAnchorTextAuthorAtomically() {
    Document doc = sample();
    try {
      // author/text 必填、锚点必须存在
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(op("op", "comment.add", "anchor", "p0", "text", "批注")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("author");
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(op("op", "comment.add", "anchor", "p0", "author", "甲")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("text");
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(op("op", "comment.add", "anchor", "p9", "text", "批注", "author", "甲")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("p9");
      // 原子性：同批第二条非法 → 第一条也不写入（零批注）
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op("op", "comment.add", "anchor", "p0", "text", "好", "author", "甲"),
                          op("op", "comment.add", "anchor", "p8", "text", "坏", "author", "乙")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("p8");
      assertThat(doc.comments().list()).isEmpty();
    } finally {
      doc.close();
    }
  }

  @Test
  void commentAddSharesBatchWithReplaceTextOnSameAnchor() {
    Document doc = sample();
    try {
      // comment.add 不改段落文本，不受同锚点改文本独占约束
      PatchEngine.apply(
          doc,
          ops(
              op("op", "replace_text", "anchor", "p0", "find", "第一段", "text", "首段"),
              op("op", "comment.add", "anchor", "p0", "text", "已改写", "author", "审查员")),
          REPORT_CN,
          false);
      assertThat(doc.paragraph(0).text()).isEqualTo("首段");
      assertThat(doc.paragraph(0).comments()).hasSize(1);
      assertThat(doc.paragraph(0).comments().get(0).text()).isEqualTo("已改写");
    } finally {
      doc.close();
    }
  }

  // ==================== comment.reply op（v6） ====================

  @Test
  void commentReplyCreatesThreadedReplyOnRootComment(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("comment-reply.docx");
    Document doc = sample();
    try {
      String rootId = doc.paragraph(1).addComment("审查员", "请核实该预算金额的数据来源。").id();
      // comment_id 容忍读侧复制过来的前导「#」
      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  op(
                      "op", "comment.reply",
                      "comment_id", "#" + rootId,
                      "text", "同意，请补充上季度数据。",
                      "author", "复核员")),
              REPORT_CN,
              false);
      assertThat(result.applied()).isEqualTo(1);
      assertThat(result.changed()).containsExactly("comment#" + rootId);
      // 线程关系：回复的 parentId 命中根批注，根批注仍是根（parentId empty）
      assertThat(doc.comments().list()).hasSize(2);
      var reply =
          doc.comments().list().stream()
              .filter(c -> c.parentId().isPresent())
              .findFirst()
              .orElseThrow();
      assertThat(reply.author()).isEqualTo("复核员");
      assertThat(reply.text()).isEqualTo("同意，请补充上季度数据。");
      assertThat(reply.parentId()).contains(rootId);
      assertThat(doc.comments().get(rootId).parentId()).isEmpty();
      // 不改正文，也不改原批注
      assertThat(doc.paragraph(0).text()).isEqualTo("第一段");
      assertThat(doc.paragraph(1).text()).isEqualTo("第二段");
      assertThat(doc.comments().get(rootId).author()).isEqualTo("审查员");
      assertThat(doc.comments().get(rootId).text()).isEqualTo("请核实该预算金额的数据来源。");
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document reopened = Docx.open(file)) {
      // save+reopen：线程字段来自 commentsExtended.xml 的 join，只有落盘后重开才验证真实结构
      assertThat(reopened.comments().list()).hasSize(2);
      var root =
          reopened.comments().list().stream()
              .filter(c -> c.parentId().isEmpty())
              .findFirst()
              .orElseThrow();
      var reply =
          reopened.comments().list().stream()
              .filter(c -> c.parentId().isPresent())
              .findFirst()
              .orElseThrow();
      assertThat(reply.author()).isEqualTo("复核员");
      assertThat(reply.text()).isEqualTo("同意，请补充上季度数据。");
      // 落盘后 parentId 必须精确指向根批注 id（只断言 isPresent 会漏掉「挂错父批注」）
      assertThat(reply.parentId()).contains(root.id());
    }
  }

  @Test
  void commentReplySupportsMultipleRepliesAndMixesWithBodyOps() {
    Document doc = sample();
    try {
      String firstRoot = doc.paragraph(0).addComment("审查员", "首段需要补数据").id();
      String secondRoot = doc.paragraph(1).addComment("编辑", "第二段措辞待定").id();
      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  // 同一根批注两条回复 + 另一根批注一条回复 + 正文改写同批（reply 不占锚点）
                  op(
                      "op",
                      "comment.reply",
                      "comment_id",
                      firstRoot,
                      "text",
                      "同意一",
                      "author",
                      "复核员"),
                  op(
                      "op",
                      "comment.reply",
                      "comment_id",
                      firstRoot,
                      "text",
                      "补充：上季度数据",
                      "author",
                      "复核员"),
                  op(
                      "op",
                      "comment.reply",
                      "comment_id",
                      secondRoot,
                      "text",
                      "已改",
                      "author",
                      "复核员"),
                  op("op", "replace_text", "anchor", "p0", "find", "第一段", "text", "首段")),
              REPORT_CN,
              false);
      assertThat(result.applied()).isEqualTo(4);
      assertThat(result.changed())
          .containsExactly(
              "comment#" + firstRoot, "comment#" + firstRoot, "comment#" + secondRoot, "p0");
      assertThat(doc.paragraph(0).text()).isEqualTo("首段");
      // 根 2 条 + 回复 3 条
      assertThat(doc.comments().list()).hasSize(5);
      long repliesToFirst =
          doc.comments().list().stream()
              .filter(c -> c.parentId().filter(firstRoot::equals).isPresent())
              .count();
      assertThat(repliesToFirst).isEqualTo(2);
      assertThat(
              doc.comments().list().stream()
                  .filter(c -> c.parentId().filter(secondRoot::equals).isPresent())
                  .count())
          .isEqualTo(1);
    } finally {
      doc.close();
    }
  }

  @Test
  void commentReplyPreflightRejectsInvalidTargetsAtomically() {
    Document doc = sample();
    try {
      String rootId = doc.paragraph(1).addComment("审查员", "根批注").id();
      String replyId = doc.comments().reply(rootId, "复核员", "已有回复").id();
      // comment_id 缺失 / 纯空白 / 只有前导 #
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(op("op", "comment.reply", "text", "x", "author", "甲")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("comment_id");
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op(
                              "op", "comment.reply",
                              "comment_id", " # ",
                              "text", "x",
                              "author", "甲")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("comment_id");
      // 批注 id 不存在
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op(
                              "op",
                              "comment.reply",
                              "comment_id",
                              "999",
                              "text",
                              "x",
                              "author",
                              "甲")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("op[0]")
          .hasMessageContaining("#999")
          .hasMessageContaining("不存在");
      // 目标本身是回复 → MVP 只支持一级回复，并提示改回根批注
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op(
                              "op", "comment.reply",
                              "comment_id", replyId,
                              "text", "x",
                              "author", "甲")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("op[0]")
          .hasMessageContaining("只支持回复根批注")
          .hasMessageContaining("#" + rootId);
      // author 空白 / text 缺失
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op(
                              "op",
                              "comment.reply",
                              "comment_id",
                              rootId,
                              "text",
                              "x",
                              "author",
                              "  ")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("author");
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(op("op", "comment.reply", "comment_id", rootId, "author", "甲")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("text");
      // 原子性：同批前一条合法回复 + 后一条非法 → 零写入（批注数不变）
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op(
                              "op",
                              "comment.reply",
                              "comment_id",
                              rootId,
                              "text",
                              "好",
                              "author",
                              "甲"),
                          op(
                              "op",
                              "comment.reply",
                              "comment_id",
                              "999",
                              "text",
                              "坏",
                              "author",
                              "乙")),
                      REPORT_CN,
                      false))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("#999");
      assertThat(doc.comments().list()).hasSize(2);
      assertThat(doc.paragraph(1).text()).isEqualTo("第二段");
    } finally {
      doc.close();
    }
  }

  @Test
  void commentReplyDryRunPlansWithoutWriting() {
    Document doc = sample();
    try {
      String rootId = doc.paragraph(0).addComment("审查员", "根批注").id();
      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  op(
                      "op", "comment.reply",
                      "comment_id", rootId,
                      "text", "同意，请补充上季度数据。",
                      "author", "复核员")),
              REPORT_CN,
              true);
      assertThat(result.dryRun()).isTrue();
      assertThat(result.applied()).isEqualTo(1);
      assertThat(result.planned()).hasSize(1);
      assertThat(result.planned().get(0)).contains("comment.reply #" + rootId);
      assertThat(result.changed()).isEmpty();
      // 未写入：只有根批注
      assertThat(doc.comments().list()).hasSize(1);
      assertThat(doc.comments().list().get(0).parentId()).isEmpty();
      // dry-run 同样做 preflight：非法目标整体报错
      assertThatThrownBy(
              () ->
                  PatchEngine.apply(
                      doc,
                      ops(
                          op(
                              "op",
                              "comment.reply",
                              "comment_id",
                              "999",
                              "text",
                              "x",
                              "author",
                              "甲")),
                      REPORT_CN,
                      true))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("不存在");
    } finally {
      doc.close();
    }
  }

  // ==================== <u> 下划线标记 ====================

  @Test
  void replaceTextWithUnderlineMarkerUnderlinesOnlyMatchedRange(@TempDir Path tmp)
      throws Exception {
    Document doc = sample();
    Path file = tmp.resolve("underline-split.docx");
    try {
      var paragraph = doc.paragraph(0); // 「第一段」
      paragraph.run(0).fontSize(14);
      var ctr = paragraph.run(0).raw().getCTR();
      var rpr = ctr.isSetRPr() ? ctr.getRPr() : ctr.addNewRPr();
      var fonts = rpr.sizeOfRFontsArray() > 0 ? rpr.getRFontsArray(0) : rpr.addNewRFonts();
      fonts.setEastAsia("宋体");

      // 命中段在中间：「第」+「一」+「段」，前缀与后缀都非空——两边的拷贝都不得被顺手加上下划线
      PatchEngine.apply(
          doc,
          ops(op("op", "replace_text", "anchor", "p0", "find", "一", "text", "<u>壹</u>")),
          REPORT_CN,
          false);

      assertThat(paragraph.text()).isEqualTo("第壹段");
      assertThat(paragraph.runs()).hasSize(3);
      assertThat(paragraph.run(0).text()).isEqualTo("第");
      assertThat(paragraph.run(0).isUnderline()).isFalse();
      assertThat(paragraph.run(1).text()).isEqualTo("壹");
      assertThat(paragraph.run(1).isUnderline()).isTrue();
      assertThat(paragraph.run(2).text()).isEqualTo("段");
      assertThat(paragraph.run(2).isUnderline()).isFalse();
      // 拆分出的片段继承源 run 完整样式（字号 + eastAsia 槽）
      for (int i = 0; i < 3; i++) {
        assertThat(paragraph.run(i).fontSize()).isEqualTo(14);
        assertThat(eastAsia(paragraph.run(i))).isEqualTo("宋体");
      }
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document reopened = Docx.open(file)) {
      // save+reopen：拷贝若写进非树对象，内存读正确、落盘原样（poi-bridge §3 的缓存陷阱只有落盘可暴露）
      assertThat(reopened.paragraph(0).text()).isEqualTo("第壹段");
      assertThat(reopened.paragraph(0).run(0).isUnderline()).isFalse();
      assertThat(reopened.paragraph(0).run(1).text()).isEqualTo("壹");
      assertThat(reopened.paragraph(0).run(1).isUnderline()).isTrue();
      assertThat(reopened.paragraph(0).run(2).isUnderline()).isFalse();
      assertThat(reopened.paragraph(0).run(1).fontSize()).isEqualTo(14);
    }
  }

  @Test
  void replaceTextWithUnderlineAcrossRunsPreservesNeighborsWithoutWarning() {
    Document doc = sample();
    try {
      Paragraph p = doc.paragraph(0);
      while (p.inlineElements().size() > 0) {
        p.removeInlineElement(0);
      }
      p.addRun("前缀").color("112233");
      p.addRun("第一");
      p.addRun("段");
      p.addRun("后缀").bold();

      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(
                  op(
                      "op", "replace_text",
                      "anchor", "p0",
                      "find", "第一段",
                      "text", "前<u>新的</u>")),
              REPORT_CN,
              false);
      assertThat(p.text()).isEqualTo("前缀前新的后缀");
      assertThat(p.runs()).hasSize(4);
      assertThat(p.run(0).text()).isEqualTo("前缀");
      assertThat(p.run(0).color()).isEqualTo("112233");
      assertThat(p.run(1).text()).isEqualTo("前");
      assertThat(p.run(1).isUnderline()).isFalse();
      assertThat(p.run(2).text()).isEqualTo("新的");
      assertThat(p.run(2).isUnderline()).isTrue();
      assertThat(p.run(3).text()).isEqualTo("后缀");
      assertThat(p.run(3).isBold()).isTrue();
      assertThat(result.warnings()).isEmpty();
      assertThat(reopenedText(doc)).isEqualTo("前缀前新的后缀");
    } finally {
      doc.close();
    }
  }

  @Test
  void tableSetCellAppliesUnderlineAndPlainPathKeepsSingleRun() {
    Document doc = sample();
    try {
      PatchEngine.apply(
          doc,
          ops(
              op(
                  "op", "insert",
                  "position", "end",
                  "block", "| 模块 | 状态 |\n|---|---|\n| core | 进行中 |")),
          REPORT_CN,
          false);
      // 富文本单元格：`<u>` 落 run
      PatchEngine.apply(
          doc,
          ops(op("op", "table.set_cell", "anchor", "t0", "row", 1, "col", 0, "text", "<u>核心</u>")),
          REPORT_CN,
          false);
      var styled = doc.tables().get(0).rows().get(1).cells().get(0);
      assertThat(styled.text()).isEqualTo("核心");
      assertThat(styled.paragraph(0).run(0).isUnderline()).isTrue();

      // 纯文本路径不变：单 run、无下划线
      PatchEngine.apply(
          doc,
          ops(op("op", "table.set_cell", "anchor", "t0", "row", 1, "col", 1, "text", "已完成")),
          REPORT_CN,
          false);
      var plain = doc.tables().get(0).rows().get(1).cells().get(1);
      assertThat(plain.text()).isEqualTo("已完成");
      assertThat(plain.paragraph(0).runs()).hasSize(1);
      assertThat(plain.paragraph(0).run(0).isUnderline()).isFalse();
    } finally {
      doc.close();
    }
  }

  @Test
  void headerSetTextAppliesUnderlineToMatchedSpan() {
    Document doc = sample();
    try {
      PatchResult result =
          PatchEngine.apply(
              doc, ops(op("op", "header.set_text", "text", "<u>机密</u> 内部文档")), REPORT_CN, false);
      assertThat(result.changed()).containsExactly("header");
      assertThat(doc.header().text()).contains("机密 内部文档").doesNotContain("<u>");
      assertThat(doc.header().paragraph(0).run(0).text()).isEqualTo("机密");
      assertThat(doc.header().paragraph(0).run(0).isUnderline()).isTrue();
      assertThat(doc.header().paragraph(0).run(1).text()).isEqualTo(" 内部文档");
      assertThat(doc.header().paragraph(0).run(1).isUnderline()).isFalse();
    } finally {
      doc.close();
    }
  }

  @Test
  void trackedInsertWithUnderlineKeepsFormatAfterReopen() throws Exception {
    java.nio.file.Path file = java.nio.file.Files.createTempFile("tracked-underline-ins", ".docx");
    Document doc = Docx.create();
    try {
      doc.addParagraph("正文");
      PatchEngine.apply(
          doc,
          ops(
              op(
                  "op", "tracked.insert",
                  "anchor", "p0",
                  "text", "<u>要点</u>说明",
                  "author", "审查员")),
          REPORT_CN,
          false);
      // 一条 INS 修订、两个 run；下划线写在 run 的 rPr 上（live 口径先看原始 rPr）
      var changes = doc.trackedChanges().list();
      assertThat(changes).hasSize(1);
      var rList = changes.get(0).raw().getRList();
      assertThat(rList).hasSize(2);
      assertThat(rList.get(0).getRPr().sizeOfUArray()).isEqualTo(1);
      assertThat(rList.get(1).isSetRPr() ? rList.get(1).getRPr().sizeOfUArray() : 0).isZero();
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document opened = Docx.open(file)) {
      // reopen 口径：ins 内 run 的 rPr 落盘可读
      var ins =
          opened.trackedChanges().list().stream()
              .filter(
                  c ->
                      c.type()
                          == io.github.nondirectional.docx.core.api.track.TrackedChangeType.INS)
              .findFirst()
              .orElseThrow();
      assertThat(ins.raw().getRList().get(0).getRPr().sizeOfUArray()).isEqualTo(1);
      assertThat(opened.trackedChanges().acceptAll()).isEqualTo(1);
      java.nio.file.Path accepted = java.nio.file.Path.of(file + ".accepted.docx");
      opened.save(accepted);
      try (Document result = Docx.open(accepted)) {
        assertThat(result.paragraph(0).text()).isEqualTo("正文要点说明");
        assertThat(result.paragraph(0).run(1).text()).isEqualTo("要点");
        assertThat(result.paragraph(0).run(1).isUnderline()).isTrue();
        assertThat(result.paragraph(0).run(2).isUnderline()).isFalse();
      }
    }
  }

  @Test
  void trackedReplaceWithUnderlineKeepsFormatAfterReopen() throws Exception {
    java.nio.file.Path file = java.nio.file.Files.createTempFile("tracked-underline-rep", ".docx");
    Document doc = Docx.create();
    try {
      doc.addParagraph("结论：待定。");
      PatchEngine.apply(
          doc,
          ops(
              op(
                  "op", "tracked.replace",
                  "anchor", "p0",
                  "find", "待定",
                  "text", "<u>通过</u>",
                  "author", "审查员")),
          REPORT_CN,
          false);
      var changes = doc.trackedChanges().list();
      assertThat(changes).hasSize(2); // del + ins
      var ins =
          changes.stream()
              .filter(
                  c ->
                      c.type()
                          == io.github.nondirectional.docx.core.api.track.TrackedChangeType.INS)
              .findFirst()
              .orElseThrow();
      assertThat(ins.raw().getRList()).hasSize(1);
      assertThat(ins.raw().getRList().get(0).getRPr().sizeOfUArray()).isEqualTo(1);
      doc.save(file);
    } finally {
      doc.close();
    }
    try (Document opened = Docx.open(file)) {
      assertThat(opened.trackedChanges().acceptAll()).isEqualTo(2);
      java.nio.file.Path accepted = java.nio.file.Path.of(file + ".accepted.docx");
      opened.save(accepted);
      try (Document result = Docx.open(accepted)) {
        assertThat(result.paragraph(0).text()).isEqualTo("结论：通过。");
        // accept 拆掉 ins 包装后：前缀 / 下划线片段 / 后缀 三段，只有中段带下划线
        assertThat(result.paragraph(0).run(0).text()).isEqualTo("结论：");
        assertThat(result.paragraph(0).run(0).isUnderline()).isFalse();
        assertThat(result.paragraph(0).run(1).text()).isEqualTo("通过");
        assertThat(result.paragraph(0).run(1).isUnderline()).isTrue();
        assertThat(result.paragraph(0).run(2).isUnderline()).isFalse();
      }
    }
  }

  // ==================== 首期保真回归：F3 / F4 / F5 / F6 与预检零写入 ====================

  /** F3：同一段可见文字无论拆成几个 run，replace_text 命中次数与结果都与 String.replace 一致。 */
  @Test
  void replaceTextMatchResultIsInvariantToRunSplits() {
    // 甲甲 vs 甲|甲
    for (boolean split : new boolean[] {false, true}) {
      Document doc = Docx.create();
      try {
        Paragraph p = doc.addParagraph();
        if (split) {
          p.addRun("甲");
          p.addRun("甲");
        } else {
          p.addRun("甲甲");
        }
        PatchResult r =
            PatchEngine.apply(
                doc,
                ops(op("op", "replace_text", "anchor", "p0", "find", "甲", "text", "乙")),
                REPORT_CN,
                false);
        assertThat(r.warnings()).noneMatch(w -> w.contains("跨 run"));
        assertThat(reopenedText(doc)).isEqualTo("乙乙");
      } finally {
        doc.close();
      }
    }

    // 枚举「甲乙甲乙」的 8 种非空 run 切分方式
    String source = "甲乙甲乙";
    for (int mask = 0; mask < 8; mask++) {
      Document doc = Docx.create();
      try {
        Paragraph p = doc.addParagraph();
        int begin = 0;
        for (int cut = 1; cut < source.length(); cut++) {
          if ((mask & (1 << (cut - 1))) != 0) {
            p.addRun(source.substring(begin, cut));
            begin = cut;
          }
        }
        p.addRun(source.substring(begin));
        PatchEngine.apply(
            doc,
            ops(op("op", "replace_text", "anchor", "p0", "find", "甲乙", "text", "丙")),
            REPORT_CN,
            false);
        assertThat(reopenedText(doc)).as("切分掩码 %s", Integer.toBinaryString(mask)).isEqualTo("丙丙");
      } finally {
        doc.close();
      }
    }

    // 同段同时存在完整命中与跨 run 命中
    Document mixed = Docx.create();
    try {
      Paragraph p = mixed.addParagraph();
      p.addRun("甲乙");
      p.addRun("与");
      p.addRun("甲");
      p.addRun("乙");
      p.addRun("尾");
      PatchEngine.apply(
          mixed,
          ops(op("op", "replace_text", "anchor", "p0", "find", "甲乙", "text", "丙")),
          REPORT_CN,
          false);
      assertThat(reopenedText(mixed)).isEqualTo("丙与丙尾");
    } finally {
      mixed.close();
    }

    // aaa 查找 aa 替换为 b：普通结果 ba（与 Java 字面替换一致）
    Document aaa = Docx.create();
    try {
      aaa.addParagraph("aaa");
      PatchEngine.apply(
          aaa,
          ops(op("op", "replace_text", "anchor", "p0", "find", "aa", "text", "b")),
          REPORT_CN,
          false);
      assertThat(reopenedText(aaa)).isEqualTo("aaa".replace("aa", "b")).isEqualTo("ba");
    } finally {
      aaa.close();
    }
  }

  /** F3 补充：aaa 中非重叠命中一次，普通结果与修订接受均为 ba，拒绝为 aaa。 */
  @Test
  void overlappingFindUsesNonOverlappingLeftToRightOccurrences() {
    Document plain = Docx.create();
    try {
      Paragraph p = plain.addParagraph();
      p.addRun("a");
      p.addRun("a");
      p.addRun("a");
      PatchResult r =
          PatchEngine.apply(
              plain,
              ops(op("op", "replace_text", "anchor", "p0", "find", "aa", "text", "b")),
              REPORT_CN,
              false);
      assertThat(r.applied()).isEqualTo(1);
      assertThat(plain.paragraph(0).text()).isEqualTo("ba");
      assertThat(reopenedText(plain)).isEqualTo("ba");
    } finally {
      plain.close();
    }

    Document tracked = Docx.create();
    try {
      Paragraph p = tracked.addParagraph();
      p.addRun("aa");
      p.addRun("a");
      PatchResult dry =
          PatchEngine.apply(
              tracked,
              ops(
                  op(
                      "op",
                      "tracked.replace",
                      "anchor",
                      "p0",
                      "find",
                      "aa",
                      "text",
                      "b",
                      "author",
                      "审查员")),
              REPORT_CN,
              true);
      assertThat(dry.dryRun()).isTrue();
      assertThat(dry.applied()).isEqualTo(1);
      assertThat(tracked.trackedChanges().list()).isEmpty();

      PatchResult r =
          PatchEngine.apply(
              tracked,
              ops(
                  op(
                      "op",
                      "tracked.replace",
                      "anchor",
                      "p0",
                      "find",
                      "aa",
                      "text",
                      "b",
                      "author",
                      "审查员")),
              REPORT_CN,
              false);
      assertThat(r.applied()).isEqualTo(1);
      assertThat(r.changed()).containsExactly("p0");

      byte[] bytes = saveBytes(tracked);
      assertThat(trackedTextAfter(bytes, true)).isEqualTo("ba");
      assertThat(trackedTextAfter(bytes, false)).isEqualTo("aaa");
    } finally {
      tracked.close();
    }

    // 替换词中再次出现查找词不触发二次替换；tracked.delete 同样非重叠
    Document twice = Docx.create();
    try {
      twice.addParagraph("甲甲");
      PatchEngine.apply(
          twice,
          ops(
              op(
                  "op",
                  "tracked.replace",
                  "anchor",
                  "p0",
                  "find",
                  "甲",
                  "text",
                  "甲甲",
                  "author",
                  "审查员")),
          REPORT_CN,
          false);
      assertThat(trackedTextAfter(saveBytes(twice), true)).isEqualTo("甲甲甲甲");
      assertThat(trackedTextAfter(saveBytes(twice), false)).isEqualTo("甲甲");
    } finally {
      twice.close();
    }

    Document delDoc = Docx.create();
    try {
      delDoc.addParagraph("aaaa");
      PatchResult r =
          PatchEngine.apply(
              delDoc,
              ops(op("op", "tracked.delete", "anchor", "p0", "find", "aa", "author", "审查员")),
              REPORT_CN,
              false);
      assertThat(r.applied()).isEqualTo(1);
      byte[] bytes = saveBytes(delDoc);
      assertThat(trackedTextAfter(bytes, true)).isEmpty();
      assertThat(trackedTextAfter(bytes, false)).isEqualTo("aaaa");
    } finally {
      delDoc.close();
    }
  }

  /** F4：跨 run 普通替换保留未命中样式、段落属性和范围外 run 引用。 */
  @Test
  void replaceTextAcrossRunsPreservesNeighborsStylesAndRefs() {
    Document doc = Docx.create();
    try {
      Paragraph p = doc.addParagraph();
      p.alignment(Alignment.CENTER);
      p.shading("F1F5F9");
      Run prefix = p.addRun("金额为");
      prefix.color("1F4E79").fontSize(14);
      setEastAsia(prefix, "黑体");
      Run hitStart = p.addRun("一");
      hitStart.italic().color("C00000").fontSize(12);
      setEastAsia(hitStart, "宋体");
      Run hitRest = p.addRun("百");
      hitRest.bold();
      setEastAsia(hitRest, "楷体");
      Run suffix = p.addRun("元。");
      suffix.underline().color("2E75B6");
      setEastAsia(suffix, "仿宋");

      ElementResolver resolver = new ElementResolver(new DocumentRef("conv", 1L), doc);
      var prefixRef = resolver.reference(prefix);
      var suffixRef = resolver.reference(suffix);
      Object prefixRaw = prefix.raw();
      Object suffixRaw = suffix.raw();

      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(op("op", "replace_text", "anchor", "p0", "find", "一百", "text", "两百")),
              REPORT_CN,
              false);

      assertThat(result.warnings()).isEmpty();
      assertThat(p.text()).isEqualTo("金额为两百元。");
      assertThat(reopenedText(doc)).isEqualTo("金额为两百元。");

      // 范围外独立 run 的底层 XWPFRun 身份不变，RunRef 仍可解析并读写
      assertThat(p.raw().getRuns()).anyMatch(r -> r == prefixRaw);
      assertThat(p.raw().getRuns()).anyMatch(r -> r == suffixRaw);
      Run resolvedPrefix = resolver.resolve(prefixRef);
      Run resolvedSuffix = resolver.resolve(suffixRef);
      assertThat(resolvedPrefix.raw()).isSameAs(prefixRaw);
      assertThat(resolvedSuffix.raw()).isSameAs(suffixRaw);
      resolvedPrefix.color("333333");
      assertThat(prefix.color()).isEqualTo("333333");

      // 前缀/后缀样式保留（前缀未被命中起点样式覆盖）
      assertThat(prefix.isItalic()).isFalse();
      assertThat(prefix.fontSize()).isEqualTo(14);
      assertThat(fontEastAsia(prefix)).isEqualTo("黑体");
      assertThat(suffix.isUnderline()).isTrue();
      assertThat(suffix.color()).isEqualTo("2E75B6");
      assertThat(fontEastAsia(suffix)).isEqualTo("仿宋");

      // 新文字继承命中起点（一）的完整 rPr
      Run newRun = p.runs().stream().filter(r -> r.text().equals("两百")).findFirst().orElseThrow();
      assertThat(newRun.isItalic()).isTrue();
      assertThat(newRun.isBold()).isFalse();
      assertThat(newRun.color()).isEqualTo("C00000");
      assertThat(fontEastAsia(newRun)).isEqualTo("宋体");
      assertThat(p.alignment()).isEqualTo(Alignment.CENTER);
      assertThat(p.shading().fill()).isEqualTo("F1F5F9");
    } finally {
      doc.close();
    }
  }

  /** F4 补充：带行内标记的跨 run 替换只给新片段叠加格式，不影响前后缀与相邻片段。 */
  @Test
  void replaceTextFormattedAcrossRunsDoesNotBleedIntoNeighbors() {
    Document doc = Docx.create();
    try {
      Paragraph p = doc.addParagraph();
      Run prefix = p.addRun("前");
      prefix.color("112233");
      p.addRun("一");
      p.addRun("百");
      p.addRun("后").italic();

      PatchEngine.apply(
          doc,
          ops(op("op", "replace_text", "anchor", "p0", "find", "一百", "text", "**两**百")),
          REPORT_CN,
          false);

      assertThat(p.text()).isEqualTo("前两百后");
      assertThat(reopenedText(doc)).isEqualTo("前两百后");
      assertThat(p.run(0).text()).isEqualTo("前");
      assertThat(p.run(0).isBold()).isFalse();
      assertThat(p.run(0).color()).isEqualTo("112233");
      assertThat(p.run(1).text()).isEqualTo("两");
      assertThat(p.run(1).isBold()).isTrue();
      assertThat(p.run(2).text()).isEqualTo("百");
      assertThat(p.run(2).isBold()).isFalse();
      assertThat(p.run(3).text()).isEqualTo("后");
      assertThat(p.run(3).isBold()).isFalse();
      assertThat(p.run(3).isItalic()).isTrue();
    } finally {
      doc.close();
    }
  }

  /** F6：含超链接段落前序 insert 成功、后序 tracked.replace 不支持时，dry-run 与执行均零写入拒绝。 */
  @Test
  void hyperlinkParagraphPreflightRejectsWholeBatchInBothModesWithoutWrite() throws Exception {
    for (String kind :
        List.of("tracked.replace", "tracked.delete", "replace_text", "tracked.set_style")) {
      Document doc = Docx.create();
      try {
        Paragraph p = doc.addParagraph();
        p.addRun("前");
        p.addHyperlink("链接", "https://example.com/a");
        Map<String, Object> target = sampleOpForKind(kind, "前", "改");
        List<Object> batch = ops(op("op", "insert", "position", "end", "block", "新增一段"), target);

        assertBatchRejectedWithOpAndAnchor(doc, batch, "op[1]", "p0");
      } finally {
        doc.close();
      }
    }
  }

  /** 图片/域段落、既有 rPrChange 目标、代理对拆开边界均在预检零写入拒绝。 */
  @Test
  void unsupportedStructureAndRangeEdgesAreRejectedAtPreflightWithoutWrite() throws Exception {
    // 图片段落（即使目标在图片旁）
    Document imageDoc = Docx.create();
    try {
      Paragraph p = imageDoc.addParagraph();
      p.addRun("前");
      p.addImage(tinyPng(), io.github.nondirectional.docx.core.api.image.ImageType.PNG, 1, 1);
      assertBatchRejectedWithOpAndAnchor(
          imageDoc,
          ops(op("op", "replace_text", "anchor", "p0", "find", "前", "text", "改")),
          "op[0]",
          "p0");
    } finally {
      imageDoc.close();
    }

    // 域段落
    Document fieldDoc = Docx.create();
    try {
      Paragraph p = fieldDoc.addParagraph();
      p.addSimpleField("PAGE");
      p.addRun("后文");
      assertBatchRejectedWithOpAndAnchor(
          fieldDoc,
          ops(
              op(
                  "op",
                  "tracked.replace",
                  "anchor",
                  "p0",
                  "find",
                  "后文",
                  "text",
                  "改",
                  "author",
                  "甲")),
          "op[0]",
          "p0");
    } finally {
      fieldDoc.close();
    }

    // 既有 rPrChange 目标（replace_text 与 tracked.set_style 都不得复制或叠加）
    for (String kind : List.of("replace_text", "tracked.replace", "tracked.set_style")) {
      Document rprDoc = Docx.create();
      try {
        Paragraph p = rprDoc.addParagraph();
        Run r = p.addRun("目标");
        RunStyle before = r.style();
        r.bold();
        r.commitStyleAsTracked("原修订", before);
        Map<String, Object> targetOp = sampleOpForKind(kind, "目标", "新");
        assertBatchRejectedWithOpAndAnchor(rprDoc, ops(targetOp), "op[0]", "p0");
      } finally {
        rprDoc.close();
      }
    }

    // 代理对边界被 find 拆开
    Document emojiDoc = Docx.create();
    try {
      emojiDoc.addParagraph("A😀B");
      assertBatchRejectedWithOpAndAnchor(
          emojiDoc,
          ops(op("op", "replace_text", "anchor", "p0", "find", "\uD83D", "text", "改")),
          "op[0]",
          "p0");
    } finally {
      emojiDoc.close();
    }

    // 合法预演零写入
    Document okDoc = Docx.create();
    try {
      okDoc.addParagraph("金额一百元");
      String before = okDoc.raw().getDocument().getBody().xmlText();
      PatchResult dry =
          PatchEngine.apply(
              okDoc,
              ops(op("op", "replace_text", "anchor", "p0", "find", "一百", "text", "两百")),
              REPORT_CN,
              true);
      assertThat(dry.dryRun()).isTrue();
      assertThat(dry.planned()).hasSize(1);
      assertThat(okDoc.raw().getDocument().getBody().xmlText()).isEqualTo(before);
    } finally {
      okDoc.close();
    }
  }

  private static Map<String, Object> sampleOpForKind(String kind, String find, String replacement) {
    if ("tracked.replace".equals(kind)) {
      return op(
          "op",
          "tracked.replace",
          "anchor",
          "p0",
          "find",
          find,
          "text",
          replacement,
          "author",
          "甲");
    }
    if ("tracked.delete".equals(kind)) {
      return op("op", "tracked.delete", "anchor", "p0", "find", find, "author", "甲");
    }
    if ("tracked.set_style".equals(kind)) {
      return op(
          "op", "tracked.set_style", "anchor", "p0", "find", find, "bold", true, "author", "甲");
    }
    return op("op", "replace_text", "anchor", "p0", "find", find, "text", replacement);
  }

  private static void assertBatchRejectedWithOpAndAnchor(
      Document doc, List<Object> batch, String expectedOpTag, String expectedAnchor)
      throws Exception {
    String bodyBefore = doc.raw().getDocument().getBody().xmlText();
    int relsBefore = doc.raw().getPackagePart().getRelationships().size();
    int paragraphsBefore = doc.paragraphs().size();

    for (boolean dryRun : new boolean[] {true, false}) {
      assertThatThrownBy(() -> PatchEngine.apply(doc, batch, REPORT_CN, dryRun))
          .as("dryRun=%s 应抛 PatchException", dryRun)
          .isInstanceOf(PatchException.class)
          .hasMessageContaining(expectedOpTag)
          .hasMessageContaining(expectedAnchor);
      assertThat(doc.paragraphs()).hasSize(paragraphsBefore);
      assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(bodyBefore);
      assertThat(doc.raw().getPackagePart().getRelationships().size()).isEqualTo(relsBefore);
    }
  }

  private static byte[] tinyPng() {
    try {
      java.awt.image.BufferedImage img =
          new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB);
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      javax.imageio.ImageIO.write(img, "png", out);
      return out.toByteArray();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void setEastAsia(Run run, String font) {
    CTRPr rpr =
        run.raw().getCTR().isSetRPr()
            ? run.raw().getCTR().getRPr()
            : run.raw().getCTR().addNewRPr();
    CTFonts fonts = rpr.sizeOfRFontsArray() > 0 ? rpr.getRFontsArray(0) : rpr.addNewRFonts();
    fonts.setEastAsia(font);
  }

  private static String fontEastAsia(Run run) {
    CTRPr rpr = run.raw().getCTR().getRPr();
    return rpr == null || rpr.sizeOfRFontsArray() == 0 ? null : rpr.getRFontsArray(0).getEastAsia();
  }

  private static byte[] saveBytes(Document doc) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    doc.save(out);
    return out.toByteArray();
  }

  private static String reopenedText(Document doc) {
    try (Document reopened = Docx.open(new ByteArrayInputStream(saveBytes(doc)))) {
      return reopened.paragraph(0).text();
    }
  }

  private static String trackedTextAfter(byte[] authored, boolean accept) {
    try (Document doc = Docx.open(new ByteArrayInputStream(authored))) {
      if (accept) {
        doc.trackedChanges().acceptAll();
      } else {
        doc.trackedChanges().rejectAll();
      }
      byte[] resolved = saveBytes(doc);
      try (Document reopened = Docx.open(new ByteArrayInputStream(resolved))) {
        return reopened.paragraph(0).text();
      }
    }
  }

  // ==================== 切片 7 跨层验收 ====================

  /** 枚举短字符串的所有合法 run 切分点（不拆代理对），普通与修订接受结果均与 Java String.replace 对照。 */
  @Test
  void legalRunSplitEnumerationMatchesJavaLiteralReplace() {
    String[][] cases = {
      {"aaaa", "aa", "b"},
      {"aaaa", "a", "aa"}, // 替换词含查找词
      {"ababa", "aba", "X"},
      {"ababa", "ab", "aba"},
      {"甲乙甲乙", "甲乙", "丙"},
      {"甲乙甲乙", "甲乙", "甲乙甲"}, // 替换词含查找词且跨 run
    };
    int checkedSplits = 0;
    for (String[] c : cases) {
      String input = c[0];
      String find = c[1];
      String replacement = c[2];
      String expected = input.replace(find, replacement);
      for (int mask = 0; mask < (1 << (input.length() - 1)); mask++) {
        List<Integer> cuts = legalCuts(input, mask);
        try (Document doc = buildSplitParagraph(input, cuts)) {
          PatchEngine.apply(
              doc,
              ops(op("op", "replace_text", "anchor", "p0", "find", find, "text", replacement)),
              REPORT_CN,
              false);
          assertThat(reopenedText(doc))
              .as("普通替换 input=%s mask=%s", input, mask)
              .isEqualTo(expected);
        }
      }
      checkedSplits += (1 << (input.length() - 1));

      // 同一输入再验证修订路径接受后等价于 String.replace、拒绝后还原原文
      for (int mask = 0; mask < (1 << (input.length() - 1)); mask++) {
        List<Integer> cuts = legalCuts(input, mask);
        try (Document doc = buildSplitParagraph(input, cuts)) {
          PatchResult r =
              PatchEngine.apply(
                  doc,
                  ops(
                      op(
                          "op",
                          "tracked.replace",
                          "anchor",
                          "p0",
                          "find",
                          find,
                          "text",
                          replacement,
                          "author",
                          "枚举")),
                  REPORT_CN,
                  false);
          assertThat(r.applied()).isEqualTo(1);
          byte[] authored = saveBytes(doc);
          assertThat(trackedTextAfter(authored, true)).isEqualTo(expected);
          assertThat(trackedTextAfter(authored, false)).isEqualTo(input);
        }
      }
    }
    assertThat(checkedSplits).isEqualTo(8 + 8 + 16 + 16 + 8 + 8);

    // 含代理对字符串：合法切分点不包含代理对中间
    String emojiInput = "a😀a😀a";
    String emojiExpected = emojiInput.replace("😀", "B");
    for (int mask = 0; mask < (1 << (emojiInput.length() - 1)); mask++) {
      List<Integer> cuts = legalCuts(emojiInput, mask);
      try (Document doc = buildSplitParagraph(emojiInput, cuts)) {
        PatchEngine.apply(
            doc,
            ops(op("op", "replace_text", "anchor", "p0", "find", "😀", "text", "B")),
            REPORT_CN,
            false);
        assertThat(reopenedText(doc)).isEqualTo(emojiExpected);
      }
    }
  }

  private static List<Integer> legalCuts(String text, int mask) {
    List<Integer> cuts = new ArrayList<>();
    for (int i = 1; i < text.length(); i++) {
      boolean splitPair =
          Character.isHighSurrogate(text.charAt(i - 1)) && Character.isLowSurrogate(text.charAt(i));
      if ((mask & (1 << (i - 1))) != 0 && !splitPair) {
        cuts.add(i);
      }
    }
    return cuts;
  }

  private static Document buildSplitParagraph(String input, List<Integer> cuts) {
    Document doc = Docx.create();
    Paragraph p = doc.addParagraph();
    int from = 0;
    for (int cut : cuts) {
      p.addRun(input.substring(from, cut));
      from = cut;
    }
    p.addRun(input.substring(from));
    return doc;
  }

  /** 多处命中时，每处新文字继承该处命中起点 run 的样式（而非统一取第一处样式）。 */
  @Test
  void eachOccurrenceInheritsItsOwnHitStartStyle() {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      p.addRun("目标").bold();
      p.addRun("与").color("111111");
      Run secondHit = p.addRun("目");
      secondHit.underline().color("CC0000");
      p.addRun("标").underline().color("CC0000");
      p.addRun("尾");

      PatchEngine.apply(
          doc,
          ops(op("op", "replace_text", "anchor", "p0", "find", "目标", "text", "新")),
          REPORT_CN,
          false);
      assertThat(p.text()).isEqualTo("新与新尾");
      assertThat(reopenedText(doc)).isEqualTo("新与新尾");

      try (Document reopened = Docx.open(new ByteArrayInputStream(saveBytes(doc)))) {
        Paragraph rp = reopened.paragraph(0);
        List<Run> newRuns =
            rp.runs().stream()
                .filter(r -> r.text().equals("新"))
                .collect(java.util.stream.Collectors.toList());
        assertThat(newRuns).hasSize(2);
        assertThat(newRuns.get(0).isBold()).isTrue();
        assertThat(newRuns.get(0).isUnderline()).isFalse();
        assertThat(newRuns.get(1).isBold()).isFalse();
        assertThat(newRuns.get(1).isUnderline()).isTrue();
        assertThat(newRuns.get(1).color()).isEqualTo("CC0000");
      }
    }
  }

  /** comment.add 与 replace_text 正反序组合（含重开后批注引用 run 已入缓存）均保留批注四处 ID 与完整覆盖。 */
  @Test
  void commentAddAndReplaceTextComposeInBothOrdersWithFourIds() throws Exception {
    for (boolean commentFirst : new boolean[] {true, false}) {
      try (Document doc = Docx.create()) {
        Paragraph p = doc.addParagraph();
        p.addRun("金额为").color("123456");
        p.addRun("一");
        p.addRun("百");
        p.addRun("元。").italic();

        Map<String, Object> commentOp =
            op("op", "comment.add", "anchor", "p0", "text", "核对金额", "author", "批注员");
        Map<String, Object> replaceOp =
            op("op", "replace_text", "anchor", "p0", "find", "一百", "text", "**两**百");
        PatchResult r =
            commentFirst
                ? PatchEngine.apply(doc, ops(commentOp, replaceOp), REPORT_CN, false)
                : PatchEngine.apply(doc, ops(replaceOp, commentOp), REPORT_CN, false);
        assertThat(r.applied()).isEqualTo(2);
        assertThat(p.text()).isEqualTo("金额为两百元。");

        byte[] saved = saveBytes(doc);
        assertCommentFourIdsAndCoverage(saved, "金额为两百元。");

        // 重开后（commentReference run 进入 POI 缓存）再替换末尾一次，仍保留批注结构
        try (Document reopened = Docx.open(new ByteArrayInputStream(saved))) {
          Paragraph rp = reopened.paragraph(0);
          PatchEngine.apply(
              reopened,
              ops(op("op", "replace_text", "anchor", "p0", "find", "元。", "text", "圆。")),
              REPORT_CN,
              false);
          assertThat(rp.text()).isEqualTo("金额为两百圆。");
          assertCommentFourIdsAndCoverage(saveBytes(reopened), "金额为两百圆。");
        }
      }
    }

    // comment.add 在前、范围修订 tracked.replace 在后：同批也不应在执行期因引用 run 失败
    try (Document doc = Docx.create()) {
      doc.addParagraph("金额为一百元");
      PatchEngine.apply(
          doc,
          ops(
              op("op", "comment.add", "anchor", "p0", "text", "请审", "author", "甲"),
              op(
                  "op",
                  "tracked.replace",
                  "anchor",
                  "p0",
                  "find",
                  "一百",
                  "text",
                  "两百",
                  "author",
                  "乙")),
          REPORT_CN,
          false);
      assertThat(trackedTextAfter(saveBytes(doc), true)).isEqualTo("金额为两百元");
      assertThat(trackedTextAfter(saveBytes(doc), false)).isEqualTo("金额为一百元");
      // 核对 4 处 ID 一致（未接受修订前不比较正文 r 拼接与全段 text()）
      try (Document check = Docx.open(new ByteArrayInputStream(saveBytes(doc)))) {
        var ctp = check.paragraph(0).raw().getCTP();
        String cid = check.comments().list().get(0).id();
        assertThat(String.valueOf(ctp.getCommentRangeStartArray(0).getId())).isEqualTo(cid);
        assertThat(String.valueOf(ctp.getCommentRangeEndArray(0).getId())).isEqualTo(cid);
      }
    }
  }

  private static void acceptAllPropertyChanges(Document doc) {
    applyAllPropertyChanges(doc, true);
  }

  private static void rejectAllPropertyChanges(Document doc) {
    applyAllPropertyChanges(doc, false);
  }

  private static void applyAllPropertyChanges(Document doc, boolean accept) {
    // N13：accept/reject 后句柄可能断连，按「重算 → 处理一条 → 重算」循环
    while (true) {
      var next =
          doc.trackedChanges().list().stream()
              .filter(
                  c ->
                      c.family()
                          == io.github.nondirectional.docx.core.api.track.TrackedChangeFamily
                              .PROPERTY)
              .findFirst();
      if (next.isEmpty()) {
        break;
      }
      if (accept) {
        doc.trackedChanges().acceptProperty(next.get().id());
      } else {
        doc.trackedChanges().rejectProperty(next.get().id());
      }
    }
  }

  private static void assertCommentFourIdsAndCoverage(byte[] docx, String expectedParagraphText)
      throws Exception {
    try (Document reopened = Docx.open(new ByteArrayInputStream(docx))) {
      Paragraph p = reopened.paragraph(0);
      assertThat(p.text()).isEqualTo(expectedParagraphText);
      assertThat(reopened.comments().list()).hasSize(1);
      String commentId = reopened.comments().list().get(0).id();
      var ctp = p.raw().getCTP();
      assertThat(ctp.sizeOfCommentRangeStartArray()).isEqualTo(1);
      assertThat(ctp.sizeOfCommentRangeEndArray()).isEqualTo(1);
      assertThat(String.valueOf(ctp.getCommentRangeStartArray(0).getId())).isEqualTo(commentId);
      assertThat(String.valueOf(ctp.getCommentRangeEndArray(0).getId())).isEqualTo(commentId);

      org.apache.xmlbeans.XmlCursor cur = ctp.newCursor();
      StringBuilder directCovered = new StringBuilder();
      boolean inRange = false;
      int refCount = 0;
      String refId = null;
      try {
        if (cur.toFirstChild()) {
          do {
            String local = cur.getName().getLocalPart();
            if ("commentRangeStart".equals(local)) {
              inRange = true;
            } else if ("commentRangeEnd".equals(local)) {
              inRange = false;
            } else if ("r".equals(local)) {
              var ctr =
                  (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR) cur.getObject();
              if (ctr.sizeOfCommentReferenceArray() > 0) {
                refCount++;
                refId = String.valueOf(ctr.getCommentReferenceArray(0).getId());
              } else if (inRange) {
                for (int i = 0; i < ctr.sizeOfTArray(); i++) {
                  directCovered.append(ctr.getTArray(i).getStringValue());
                }
              }
            }
          } while (cur.toNextSibling());
        }
      } finally {
        cur.dispose();
      }
      assertThat(refCount).isEqualTo(1);
      assertThat(refId).isEqualTo(commentId);
      assertThat(directCovered.toString()).isEqualTo(expectedParagraphText);
    }
  }

  /** set_style 与普通 replace_text 正反序组合：按顺序生效、新文字从执行期当前 run 读取样式。 */
  @Test
  void setStyleAndReplaceTextComposeInBothOrdersWithFinalStyleAndComment() throws Exception {
    for (boolean styleFirst : new boolean[] {true, false}) {
      try (Document doc = Docx.create()) {
        Paragraph p = doc.addParagraph();
        p.addRun("金额为");
        p.addRun("一");
        p.addRun("百");
        p.addRun("元。");

        Map<String, Object> styleOp =
            op("op", "set_style", "anchor", "p0", "style", "body", "bold", true);
        Map<String, Object> commentOp =
            op("op", "comment.add", "anchor", "p0", "text", "组合批注", "author", "甲");
        Map<String, Object> replaceOp =
            op("op", "replace_text", "anchor", "p0", "find", "一百", "text", "两百");

        if (styleFirst) {
          PatchEngine.apply(doc, ops(styleOp, commentOp, replaceOp), REPORT_CN, false);
        } else {
          PatchEngine.apply(doc, ops(replaceOp, commentOp, styleOp), REPORT_CN, false);
        }
        assertThat(p.text()).isEqualTo("金额为两百元。");
        byte[] bytes = saveBytes(doc);
        assertCommentFourIdsAndCoverage(bytes, "金额为两百元。");
        try (Document reopened = Docx.open(new ByteArrayInputStream(bytes))) {
          Paragraph rp = reopened.paragraph(0);
          for (Run r : rp.runs()) {
            if (r.raw().getCTR().sizeOfCommentReferenceArray() > 0) {
              continue; // 零宽批注引用 run 不是正文文字
            }
            assertThat(r.isBold()).as("所有正文 run 最终均为粗体").isTrue();
            assertThat(fontEastAsia(r)).isEqualTo(REPORT_CN.bodyEastAsia());
          }
          assertThat(rp.runs()).extracting(Run::text).contains("两百");
        }
      }
    }

    // 仅用 set_style bold/italic（不带 style=body）正反序：未命中后缀与命中片段均保留组合后的样式
    for (boolean styleFirst : new boolean[] {true, false}) {
      try (Document doc = Docx.create()) {
        doc.addParagraph("金额为一百元。");
        Map<String, Object> styleOp =
            op("op", "set_style", "anchor", "p0", "bold", true, "italic", true);
        Map<String, Object> replaceOp =
            op("op", "replace_text", "anchor", "p0", "find", "一百", "text", "**两**百");
        if (styleFirst) {
          PatchEngine.apply(doc, ops(styleOp, replaceOp), REPORT_CN, false);
        } else {
          PatchEngine.apply(doc, ops(replaceOp, styleOp), REPORT_CN, false);
        }
        try (Document reopened = Docx.open(new ByteArrayInputStream(saveBytes(doc)))) {
          Paragraph rp = reopened.paragraph(0);
          assertThat(rp.text()).isEqualTo("金额为两百元。");
          assertThat(rp.run(0).isBold()).isTrue();
          assertThat(rp.run(0).isItalic()).isTrue();
        }
      }
    }
  }

  /** 跨 run 的 tracked.set_style 统一匹配：多处非重叠命中都生成属性修订，accept 生效、reject 恢复。 */
  @Test
  void trackedSetStyleAcrossRunSplitsAndMultipleMatches() {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      p.addRun("重").bold();
      p.addRun("点").italic();
      p.addRun("甲");
      p.addRun("重");
      p.addRun("点");
      p.addRun("乙");

      PatchEngine.apply(
          doc,
          ops(
              op(
                  "op",
                  "tracked.set_style",
                  "anchor",
                  "p0",
                  "find",
                  "重点",
                  "italic",
                  true,
                  "author",
                  "审查员")),
          REPORT_CN,
          false);
      assertThat(p.text()).isEqualTo("重点甲重点乙");
      byte[] bytes = saveBytes(doc);

      try (Document acc = Docx.open(new ByteArrayInputStream(bytes))) {
        acceptAllPropertyChanges(acc);
        byte[] accepted = saveBytes(acc);
        try (Document reopened = Docx.open(new ByteArrayInputStream(accepted))) {
          Paragraph rp = reopened.paragraph(0);
          assertThat(rp.text()).isEqualTo("重点甲重点乙");
          assertThat(rp.runs())
              .extracting(Run::isItalic)
              .containsExactly(true, true, false, true, true, false);
          assertThat(rp.runs())
              .extracting(Run::isBold)
              .containsExactly(true, false, false, false, false, false);
        }
      }
      try (Document rej = Docx.open(new ByteArrayInputStream(bytes))) {
        rejectAllPropertyChanges(rej);
        byte[] rejected = saveBytes(rej);
        try (Document reopened = Docx.open(new ByteArrayInputStream(rejected))) {
          Paragraph rp = reopened.paragraph(0);
          assertThat(rp.text()).isEqualTo("重点甲重点乙");
          assertThat(rp.runs())
              .extracting(Run::isItalic)
              .containsExactly(false, true, false, false, false, false);
        }
      }
    }
  }

  /** 用原生 POI XWPFDocument 交叉检查普通替换与修订接受/拒绝结果（非仅自读自）。 */
  @Test
  void poiXwpfCrossReferenceAfterPlainAndTrackedEdits() throws Exception {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      p.addRun("甲甲").bold();
      PatchEngine.apply(
          doc,
          ops(op("op", "replace_text", "anchor", "p0", "find", "甲", "text", "乙")),
          REPORT_CN,
          false);
      try (org.apache.poi.xwpf.usermodel.XWPFDocument poi =
          new org.apache.poi.xwpf.usermodel.XWPFDocument(
              new ByteArrayInputStream(saveBytes(doc)))) {
        assertThat(poi.getParagraphArray(0).getText()).isEqualTo("乙乙");
      }
    }
  }

  // ==================== applyFromRead 严格快照入口（A3） ====================

  @Test
  void legacyApplyKeepsPositionalShortIdsAndDoesNotStripViewIdSuffix() {
    try (Document doc = sample()) {
      PatchResult result =
          PatchEngine.apply(
              doc,
              ops(op("op", "replace_text", "anchor", "p0", "find", "第一", "text", "首要")),
              REPORT_CN,
              false);
      assertThat(result.changed()).containsExactly("p0");
      assertThat(doc.paragraph(0).text()).isEqualTo("首要段");
      // 带 viewId 的值交给旧入口不会被剥后缀兜底
      assertPatchCode(
          ToolResultCode.INVALID_ARGUMENT,
          () ->
              PatchEngine.apply(
                  doc,
                  ops(
                      op(
                          "op", "delete",
                          "anchor", "p0@7cd41a036b29e50f")),
                  REPORT_CN,
                  false));
    }
  }

  @Test
  void strictApplyFromReadNullSnapshotAndErrorCodeMatrix() {
    try (Document doc = sample()) {
      var table = doc.addTable();
      table.addRow().addCell().text("格");
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      String viewId = rs.viewId();

      // null snapshot 严格入口传合法格式 token 也返回 STALE_REF，绝不回退 pN 位置模式
      assertPatchCode(
          ToolResultCode.STALE_REF,
          () ->
              PatchEngine.applyFromRead(
                  doc,
                  List.of(Map.of("op", "delete", "anchor", "p1@7cd41a036b29e50f")),
                  REPORT_CN,
                  false,
                  null,
                  1L));
      assertThat(doc.paragraphs()).hasSize(2);

      // 缺必填 anchor → INVALID_ARGUMENT
      assertPatchCode(
          ToolResultCode.INVALID_ARGUMENT,
          () -> PatchEngine.applyFromRead(doc, ops(op("op", "delete")), REPORT_CN, false, rs, 1L));
      // 裸值、前导零、大写 hex、杂串 → INVALID_REF
      for (String bad :
          new String[] {"p1", "t0", "p01@" + viewId, "{{SECRET_nvgb6wrp}}", "p1@xyz"}) {
        assertPatchCode(
            ToolResultCode.INVALID_REF,
            () ->
                PatchEngine.applyFromRead(
                    doc, ops(op("op", "delete", "anchor", bad)), REPORT_CN, false, rs, 1L));
      }
      // 类型错（即使段/表操作收到对方前缀且格式正确）→ REF_TYPE_MISMATCH（早于快照成员检查）
      String tableToken = "t0@" + viewId;
      assertPatchCode(
          ToolResultCode.REF_TYPE_MISMATCH,
          () ->
              PatchEngine.applyFromRead(
                  doc, ops(op("op", "delete", "anchor", tableToken)), REPORT_CN, false, rs, 1L));
      assertPatchCode(
          ToolResultCode.REF_TYPE_MISMATCH,
          () ->
              PatchEngine.applyFromRead(
                  doc,
                  ops(
                      op(
                          "op",
                          "table.set_cell",
                          "anchor",
                          "p0@" + viewId,
                          "row",
                          0,
                          "col",
                          0,
                          "text",
                          "x")),
                  REPORT_CN,
                  false,
                  rs,
                  1L));
      // 当前 viewId 但未展示/伪造编号 → INVALID_REF
      assertPatchCode(
          ToolResultCode.INVALID_REF,
          () ->
              PatchEngine.applyFromRead(
                  doc,
                  ops(op("op", "delete", "anchor", "p99@" + viewId)),
                  REPORT_CN,
                  false,
                  rs,
                  1L));
      // 代次不匹配 / viewId 不同（旧读）/ 跨文档快照 → STALE_REF
      String p0Token = "p0@" + viewId;
      assertPatchCode(
          ToolResultCode.STALE_REF,
          () ->
              PatchEngine.applyFromRead(
                  doc, ops(op("op", "delete", "anchor", p0Token)), REPORT_CN, false, rs, 2L));
      assertPatchCode(
          ToolResultCode.STALE_REF,
          () ->
              PatchEngine.applyFromRead(
                  doc,
                  ops(op("op", "delete", "anchor", "p0@0000000000000000")),
                  REPORT_CN,
                  false,
                  rs,
                  1L));
      try (Document other = Docx.create()) {
        other.addParagraph("另一文档");
        ReadSnapshot otherSnap = MarkdownView.renderForEdit(other, 0, "doc-2", 1L).snapshot();
        assertPatchCode(
            ToolResultCode.STALE_REF,
            () ->
                PatchEngine.applyFromRead(
                    doc,
                    ops(op("op", "delete", "anchor", p0Token)),
                    REPORT_CN,
                    false,
                    otherSnap,
                    1L));
      }
      // 未知操作 → INVALID_ARGUMENT
      assertPatchCode(
          ToolResultCode.INVALID_ARGUMENT,
          () -> PatchEngine.applyFromRead(doc, ops(op("op", "rename")), REPORT_CN, false, rs, 1L));
    }
  }

  @Test
  void strictReadRejectsSameContentInAnotherDocumentBeforeWriting() {
    try (Document source = sample();
        Document other = sample()) {
      ReadSnapshot read = MarkdownView.renderForEdit(source, 0, "quote", 1L).snapshot();
      var batch = ops(op("op", "delete", "anchor", "p0@" + read.viewId()));
      String before = other.raw().getDocument().getBody().xmlText();

      assertPatchCode(
          ToolResultCode.STALE_REF,
          () -> PatchEngine.applyFromRead(other, batch, REPORT_CN, false, read, 1L));
      assertThat(other.raw().getDocument().getBody().xmlText()).isEqualTo(before);
    }
  }

  @Test
  void strictSecondBareAnchorRejectsEntireBatchBeforeCallback() {
    try (Document doc = sample()) {
      ReadSnapshot read = MarkdownView.renderForEdit(doc, 0, "quote", 1L).snapshot();
      var batch =
          ops(
              op(
                  "op",
                  "replace_text",
                  "anchor",
                  "p0@" + read.viewId(),
                  "find",
                  "第一段",
                  "text",
                  "已改"),
              op("op", "delete", "anchor", "p1"));
      String before = doc.raw().getDocument().getBody().xmlText();
      var calls = new java.util.concurrent.atomic.AtomicInteger();

      for (boolean dryRun : new boolean[] {true, false}) {
        PatchException failure =
            catchPatchException(
                () ->
                    PatchEngine.applyFromRead(
                        doc, batch, REPORT_CN, dryRun, read, 1L, calls::incrementAndGet));
        assertThat(failure.code()).isEqualTo(ToolResultCode.INVALID_REF);
        assertThat(failure).hasMessageContaining("op[1]");
        assertThat(calls.get()).isZero();
        assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(before);
      }
    }
  }

  @Test
  void strictTableSetCellCoordinateIdentityAndProjectionMatrix() {
    try (Document doc = Docx.create()) {
      var table = doc.addTable();
      var r0 = table.addRow();
      r0.addCell().text("h0");
      r0.addCell().text("h1");
      var r1 = table.addRow();
      r1.addCell().text("a0");
      r1.addCell().text("a1");
      r1.addCell().text("extra");
      var r2 = table.addRow();
      r2.addCell().text("b0");

      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      String tToken = "t0@" + rs.viewId();

      // 读时行列越界 → INVALID_ARGUMENT
      for (int[] pos : new int[][] {{-1, 0}, {0, -1}, {3, 0}, {0, 2}, {2, 1}, {5, 0}}) {
        assertPatchCode(
            ToolResultCode.INVALID_ARGUMENT,
            () ->
                PatchEngine.applyFromRead(
                    doc,
                    ops(
                        op(
                            "op",
                            "table.set_cell",
                            "anchor",
                            tToken,
                            "row",
                            pos[0],
                            "col",
                            pos[1],
                            "text",
                            "改")),
                    REPORT_CN,
                    false,
                    rs,
                    1L));
      }
      // 未投影额外列 (row=1, col=2)：真实格存在但读时未展示 → INVALID_ARGUMENT，内容不变
      assertPatchCode(
          ToolResultCode.INVALID_ARGUMENT,
          () ->
              PatchEngine.applyFromRead(
                  doc,
                  ops(
                      op(
                          "op",
                          "table.set_cell",
                          "anchor",
                          tToken,
                          "row",
                          1,
                          "col",
                          2,
                          "text",
                          "改")),
                  REPORT_CN,
                  false,
                  rs,
                  1L));
      assertThat(table.row(1).cell(2).text()).isEqualTo("extra");

      // 读后删除中间行导致旧坐标 (1,0) 被另一格占用 → STALE_REF 零写入
      table.removeRow(1);
      assertPatchCode(
          ToolResultCode.STALE_REF,
          () ->
              PatchEngine.applyFromRead(
                  doc,
                  ops(
                      op(
                          "op",
                          "table.set_cell",
                          "anchor",
                          tToken,
                          "row",
                          1,
                          "col",
                          0,
                          "text",
                          "误改")),
                  REPORT_CN,
                  false,
                  rs,
                  1L));
      assertThat(table.row(1).cell(0).text()).isEqualTo("b0");

      // 新读后删首行使原格消失 → STALE_REF；正常 set_cell 与 add_row 同批可用
      ReadSnapshot rs2 = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      String t2 = "t0@" + rs2.viewId();
      table.removeRow(0);
      assertPatchCode(
          ToolResultCode.STALE_REF,
          () ->
              PatchEngine.applyFromRead(
                  doc,
                  ops(op("op", "table.set_cell", "anchor", t2, "row", 0, "col", 0, "text", "误改")),
                  REPORT_CN,
                  false,
                  rs2,
                  1L));

      // 新读当前剩余表结构后，正常 set_cell 与 add_row 同批可用
      ReadSnapshot rs3 = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      String t3 = "t0@" + rs3.viewId();
      PatchResult ok =
          PatchEngine.applyFromRead(
              doc,
              List.of(
                  Map.of("op", "table.set_cell", "anchor", t3, "row", 0, "col", 0, "text", "首格新值"),
                  Map.of("op", "table.add_row", "anchor", t3, "cells", List.of("新1"))),
              REPORT_CN,
              false,
              rs3,
              1L);
      assertThat(ok.changed()).containsExactly(t3, t3);
      assertThat(table.row(0).cell(0).text()).isEqualTo("首格新值");
      assertThat(table.rows()).hasSize(2);
    }
  }

  @Test
  void strictParagraphIdentityOutOfBandShiftReplaceAndBatchOriginalTargets() {
    // 调用前在文首插段导致原 p1 位移、位置被另一段占用 → STALE_REF
    try (Document doc = Docx.create()) {
      doc.addParagraph("甲");
      doc.addParagraph("乙");
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      String p1Token = "p1@" + rs.viewId();
      doc.insertParagraph(0).addRun("丙");
      assertPatchCode(
          ToolResultCode.STALE_REF,
          () ->
              PatchEngine.applyFromRead(
                  doc, ops(op("op", "delete", "anchor", p1Token)), REPORT_CN, false, rs, 1L));
      assertThat(doc.paragraphs()).extracting(Paragraph::text).containsExactly("丙", "甲", "乙");
    }

    // 删除原段落再在原位置插同文字新段落（raw() 不同）→ 仍 STALE_REF，证明按身份而非文本比对
    try (Document doc = Docx.create()) {
      doc.addParagraph("甲");
      doc.addParagraph("乙");
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      String p1Token = "p1@" + rs.viewId();
      doc.removeParagraph(1);
      doc.insertParagraph(1).addRun("乙");
      assertPatchCode(
          ToolResultCode.STALE_REF,
          () ->
              PatchEngine.applyFromRead(
                  doc, ops(op("op", "delete", "anchor", p1Token)), REPORT_CN, false, rs, 1L));
      assertThat(doc.paragraphs()).extracting(Paragraph::text).containsExactly("甲", "乙");
    }

    // 同批先文首插丙、再改原乙、再删原甲：批内继续按批前活对象定位；List.of/Map.of 不被修改且可预演后执行
    try (Document doc = Docx.create()) {
      doc.addParagraph("甲");
      doc.addParagraph("乙");
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      String a0 = "p0@" + rs.viewId();
      String a1 = "p1@" + rs.viewId();
      Map<String, Object> op0 = Map.of("op", "insert", "position", "start", "block", "丙");
      Map<String, Object> op1 =
          Map.of("op", "replace_text", "anchor", " " + a1 + " ", "find", "乙", "text", "乙改");
      Map<String, Object> op2 = Map.of("op", "delete", "anchor", a0);
      List<Object> ops = List.of(op0, op1, op2);
      String beforeXml = doc.raw().getDocument().getBody().xmlText();

      PatchResult dry = PatchEngine.applyFromRead(doc, ops, REPORT_CN, true, rs, 1L);
      assertThat(dry.dryRun()).isTrue();
      assertThat(dry.planned().toString()).contains(a1).contains(a0);
      assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(beforeXml);

      PatchResult applied = PatchEngine.applyFromRead(doc, ops, REPORT_CN, false, rs, 1L);
      assertThat(applied.applied()).isEqualTo(3);
      assertThat(applied.changed()).containsExactly(a1, a0);
      assertThat(doc.paragraphs()).extracting(Paragraph::text).containsExactly("丙", "乙改");
      assertThat(ops).hasSize(3);
      assertThat(op1.get("anchor")).isEqualTo(" " + a1 + " ");
    }
  }

  @Test
  void strictNoPositionOpsRedundantAnchorAndClaimOrder() {
    try (Document doc = Docx.create()) {
      doc.addParagraph("甲");
      doc.addParagraph("乙");
      String rootId = doc.paragraph(0).addComment("审", "请确认").id();
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      String a0 = "p0@" + rs.viewId();

      // 无快照下无位置 op 单独/同批执行成功，且 start/end/footer/header 不计位置锚点回执
      List<Object> noPos =
          ops(
              op("op", "insert", "position", "start", "block", "头"),
              op("op", "insert", "block", "尾"),
              op("op", "footer.set_page_number"),
              op("op", "header.set_text", "text", "页眉"),
              op("op", "comment.reply", "comment_id", rootId, "text", "同意", "author", "复核"));
      assertThat(PatchEngine.applyFromRead(doc, noPos, REPORT_CN, true, null, 1L).applied())
          .isEqualTo(5);
      PatchResult executed = PatchEngine.applyFromRead(doc, noPos, REPORT_CN, false, null, 1L);
      assertThat(executed.changed()).containsExactly("footer", "header", "comment#" + rootId);
      assertThat(doc.paragraphs().get(0).text()).isEqualTo("头");
      assertThat(doc.paragraphs().get(doc.paragraphs().size() - 1).text()).isEqualTo("尾");

      // 无位置 op 传当前有效非空 anchor → INVALID_ARGUMENT（不是 STALE_REF）；空串/空白视为省略
      for (Map<String, Object> bad :
          List.of(
              op("op", "insert", "position", "start", "block", "x", "anchor", a0),
              op("op", "insert", "position", "end", "block", "x", "anchor", a0),
              op("op", "footer.set_page_number", "anchor", a0),
              op("op", "header.set_text", "text", "x", "anchor", "t0@" + rs.viewId()),
              op(
                  "op",
                  "comment.reply",
                  "comment_id",
                  rootId,
                  "text",
                  "x",
                  "author",
                  "y",
                  "anchor",
                  a0))) {
        assertPatchCode(
            ToolResultCode.INVALID_ARGUMENT,
            () -> PatchEngine.applyFromRead(doc, ops(bad), REPORT_CN, false, rs, 1L));
      }
      assertThat(
              PatchEngine.applyFromRead(
                      doc,
                      ops(op("op", "footer.set_page_number", "anchor", "  ")),
                      REPORT_CN,
                      false,
                      null,
                      1L)
                  .applied())
          .isEqualTo(1);

      try (Document clean = Docx.create()) {
        clean.addParagraph("甲");
        clean.addParagraph("乙");
        ReadSnapshot cleanRs = MarkdownView.renderForEdit(clean, 0, "doc-1", 1L).snapshot();
        String cleanA0 = "p0@" + cleanRs.viewId();

        // 同批两个无效裸值先撞 requireParagraph 返回 INVALID_REF（op[0]），不会被 claimAnchor 独占拦截
        PatchException bareErr =
            catchPatchException(
                () ->
                    PatchEngine.applyFromRead(
                        clean,
                        ops(
                            op("op", "replace_text", "anchor", "p1", "find", "乙", "text", "改1"),
                            op("op", "replace_text", "anchor", "p1", "find", "乙", "text", "改2")),
                        REPORT_CN,
                        false,
                        cleanRs,
                        1L));
        assertThat(bareErr.code()).isEqualTo(ToolResultCode.INVALID_REF);
        assertThat(bareErr.getMessage()).contains("op[0]");

        // 同段两个有效改文本 op 独占拒绝，提示含「拆」与「read_document」重读指引
        PatchException claimErr =
            catchPatchException(
                () ->
                    PatchEngine.applyFromRead(
                        clean,
                        ops(
                            op("op", "replace_text", "anchor", cleanA0, "find", "甲", "text", "甲1"),
                            op("op", "replace_text", "anchor", cleanA0, "find", "甲", "text", "甲2")),
                        REPORT_CN,
                        false,
                        cleanRs,
                        1L));
        assertThat(claimErr.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
        assertThat(claimErr.getMessage())
            .contains("至多一个改文本 op")
            .contains("拆")
            .contains("read_document");

        // 先删后用同一合法锚点 → INVALID_ARGUMENT（已删检查在锚点合法性之后）
        assertPatchCode(
            ToolResultCode.INVALID_ARGUMENT,
            () ->
                PatchEngine.applyFromRead(
                    clean,
                    ops(
                        op("op", "delete", "anchor", cleanA0),
                        op("op", "replace_text", "anchor", cleanA0, "find", "甲", "text", "改")),
                    REPORT_CN,
                    false,
                    cleanRs,
                    1L));
      }
    }
  }

  private static PatchException catchPatchException(Runnable action) {
    try {
      action.run();
    } catch (PatchException e) {
      return e;
    }
    throw new AssertionError("预期抛出 PatchException 但未抛出");
  }

  private static void assertPatchCode(ToolResultCode expected, Runnable action) {
    PatchException e = catchPatchException(action);
    assertThat(e.code()).as("错误码不符，消息：%s", e.getMessage()).isEqualTo(expected);
  }

  // ==================== C3：批注回复父锚点预检与同批冲突（PatchEngine 层） ====================

  private static final String W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
  private static final String W14_NS = "http://schemas.microsoft.com/office/word/2010/wordml";

  @Test
  void c3PatchReplyPlainAndHashIdsOnBodyAndCellWritesSiblingXml(@TempDir Path tmp)
      throws Exception {
    Path file = tmp.resolve("c3-reply.docx");
    String rootBody;
    String rootCell;
    String replyBody;
    String replyCell;
    try (Document doc = Docx.create()) {
      rootBody = doc.addParagraph("正文被评段落").addComment("审", "正文意见").id();
      var cell = doc.addTable().addRow().addCell().text("格内文字");
      rootCell = cell.paragraph(0).addComment("审", "格内意见").id();
      // legacy apply 入口：comment_id 同时验证不带 # 与带 #
      PatchResult r =
          PatchEngine.apply(
              doc,
              ops(
                  op("op", "comment.reply", "comment_id", rootBody, "text", "回复正文根", "author", "甲"),
                  op(
                      "op",
                      "comment.reply",
                      "comment_id",
                      "#" + rootCell,
                      "text",
                      "回复格内根",
                      "author",
                      "乙")),
              REPORT_CN,
              false);
      assertThat(r.changed()).containsExactly("comment#" + rootBody, "comment#" + rootCell);
      doc.save(file);
      replyBody = findReplyIdByParent(doc, rootBody);
      replyCell = findReplyIdByParent(doc, rootCell);
    }
    assertCleanReplyXmlAndThread(file, rootBody, replyBody);
    assertCleanReplyXmlAndThread(file, rootCell, replyCell);
  }

  @Test
  void c3StrictSameRootTwoRepliesInBatchSucceed(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("c3-two-replies.docx");
    String rootId;
    try (Document doc = Docx.create()) {
      rootId = doc.addParagraph("多回复根段落").addComment("审", "根意见").id();
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      List<Object> batch =
          List.of(
              Map.of("op", "comment.reply", "comment_id", rootId, "text", "回复一", "author", "甲"),
              Map.of(
                  "op", "comment.reply", "comment_id", "#" + rootId, "text", "回复二", "author", "乙"));
      assertThat(PatchEngine.applyFromRead(doc, batch, REPORT_CN, true, rs, 1L).dryRun()).isTrue();
      assertThat(doc.comments().list()).hasSize(1);
      PatchResult done = PatchEngine.applyFromRead(doc, batch, REPORT_CN, false, rs, 1L);
      assertThat(done.changed()).containsExactly("comment#" + rootId, "comment#" + rootId);
      doc.save(file);
    }
    try (Document reopened = Docx.open(file)) {
      List<String> replyIds = new ArrayList<>();
      for (var c : reopened.comments().list()) {
        if (rootId.equals(c.parentId().orElse(null))) {
          replyIds.add(c.id());
        }
      }
      assertThat(replyIds).hasSize(2);
      assertCleanReplyDomOnDocument(reopened, rootId, replyIds.get(0), replyIds.get(1));
    }
  }

  @Test
  void c3StrictReplyAndRangeReplaceBothOrdersSucceed(@TempDir Path tmp) throws Exception {
    for (boolean replyFirst : new boolean[] {true, false}) {
      Path file = tmp.resolve("c3-mix-" + replyFirst + ".docx");
      String rootId;
      try (Document doc = Docx.create()) {
        rootId = doc.addParagraph("第一段正文内容").addComment("审", "意见").id();
        ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
        String p0 = "p0@" + rs.viewId();
        Map<String, Object> rep =
            Map.of("op", "replace_text", "anchor", p0, "find", "正文内容", "text", "新正文");
        Map<String, Object> reply =
            Map.of("op", "comment.reply", "comment_id", "#" + rootId, "text", "同意", "author", "复核");
        PatchResult done =
            PatchEngine.applyFromRead(
                doc,
                replyFirst ? List.of(reply, rep) : List.of(rep, reply),
                REPORT_CN,
                false,
                rs,
                1L);
        assertThat(done.applied()).isEqualTo(2);
        assertThat(doc.paragraph(0).text()).isEqualTo("第一段新正文");
        doc.save(file);
      }
      try (Document reopened = Docx.open(file)) {
        assertThat(reopened.paragraph(0).text()).isEqualTo("第一段新正文");
        String replyId = findReplyIdByParent(reopened, rootId);
        assertCleanReplyDomOnDocument(reopened, rootId, replyId);
        assertCleanReplyXmlAndThread(file, rootId, replyId);
      }
    }
  }

  @Test
  void c3BrokenParentAnchorPreflightRejectedWithoutSideEffects(@TempDir Path tmp) {
    for (String mode : new String[] {"missingStart", "nestedStart", "refRunWithText"}) {
      try (Document doc = Docx.create()) {
        doc.addParagraph("别的段");
        var p = doc.addParagraph("带批注段落");
        String rootId = p.addComment("审", "意见").id();
        // 去掉父批注首段 w14:paraId，制造父属性本不具备的条件以验证预检不补写
        org.w3c.dom.Element pDom = (org.w3c.dom.Element) p.raw().getCTP().getDomNode();
        assertThat(pDom).isNotNull();
        pDom.removeAttributeNS(W14_NS, "paraId");

        if ("missingStart".equals(mode)) {
          org.w3c.dom.Element s = uniqueDomById(doc, "commentRangeStart", rootId);
          s.getParentNode().removeChild(s);
        } else if ("nestedStart".equals(mode)) {
          org.w3c.dom.Element s = uniqueDomById(doc, "commentRangeStart", rootId);
          org.w3c.dom.Element nestedR = s.getOwnerDocument().createElementNS(W_NS, "w:r");
          org.w3c.dom.Element t = s.getOwnerDocument().createElementNS(W_NS, "w:t");
          t.appendChild(t.getOwnerDocument().createTextNode("嵌套"));
          nestedR.appendChild(t);
          s.appendChild(nestedR);
        } else {
          org.w3c.dom.Element ref = uniqueDomById(doc, "commentReference", rootId);
          org.w3c.dom.Element r = (org.w3c.dom.Element) ref.getParentNode();
          org.w3c.dom.Element t = r.getOwnerDocument().createElementNS(W_NS, "w:t");
          t.appendChild(t.getOwnerDocument().createTextNode("混入文字"));
          r.appendChild(t);
        }

        ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
        String bodyXmlBefore = doc.raw().getDocument().getBody().xmlText();
        List<String> partsBefore = partsAndRelsSnapshot(doc);
        int commentCountBefore = doc.comments().list().size();
        assertThat(pDom.getAttributeNS(W14_NS, "paraId")).isEmpty();
        // 历史坏文档读侧仍容错可读
        assertThat(doc.comments().get(rootId).id()).isEqualTo(rootId);
        assertThat(doc.comments().list()).isNotEmpty();
        for (boolean dryRun : new boolean[] {true, false}) {
          PatchException legacyErr =
              catchPatchException(
                  () ->
                      PatchEngine.apply(
                          doc,
                          ops(
                              op(
                                  "op",
                                  "comment.reply",
                                  "comment_id",
                                  rootId,
                                  "text",
                                  "回",
                                  "author",
                                  "甲")),
                          REPORT_CN,
                          dryRun));
          assertThat(legacyErr.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
          assertThat(legacyErr.getMessage())
              .contains("op[0]")
              .contains("#" + rootId)
              .contains("不支持回复");
          assertThat(legacyErr.getMessage()).doesNotContain("文档未被修改");

          PatchException strictErr =
              catchPatchException(
                  () ->
                      PatchEngine.applyFromRead(
                          doc,
                          List.of(
                              Map.of(
                                  "op",
                                  "comment.reply",
                                  "comment_id",
                                  "#" + rootId,
                                  "text",
                                  "回",
                                  "author",
                                  "甲")),
                          REPORT_CN,
                          dryRun,
                          rs,
                          1L));
          assertThat(strictErr.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
          assertThat(strictErr.getMessage()).contains("op[0]").contains("#" + rootId);
        }

        assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(bodyXmlBefore);
        assertThat(partsAndRelsSnapshot(doc)).isEqualTo(partsBefore);
        assertThat(partsBefore.stream().noneMatch(s -> s.contains("commentsExtended.xml")))
            .isTrue();
        assertThat(doc.comments().list()).hasSize(commentCountBefore);
        assertThat(pDom.getAttributeNS(W14_NS, "paraId")).isEmpty();
      }
    }
  }

  @Test
  void c3ReplyTargetInvalidIdsReturnInvalidArgumentCode() {
    try (Document doc = sample()) {
      String rootId = doc.paragraph(1).addComment("审", "根").id();
      String replyId = doc.comments().reply(rootId, "甲", "已有回复").id();
      for (String badId : new String[] {"#", " # ", "999", replyId}) {
        PatchException e =
            catchPatchException(
                () ->
                    PatchEngine.apply(
                        doc,
                        ops(
                            op(
                                "op",
                                "comment.reply",
                                "comment_id",
                                badId,
                                "text",
                                "x",
                                "author",
                                "甲")),
                        REPORT_CN,
                        false));
        assertThat(e.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
        assertThat(e.getMessage()).contains("op[0]");
      }
    }
  }

  @Test
  void c3DeleteAndReplyConflictBothOrdersAtomic() {
    for (boolean replyFirst : new boolean[] {true, false}) {
      try (Document doc = Docx.create()) {
        doc.addParagraph("保留段甲");
        String rootId = doc.addParagraph("待删段乙含批注").addComment("审", "根批注").id();
        ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
        String bodyBefore = doc.raw().getDocument().getBody().xmlText();
        List<String> partsBefore = partsAndRelsSnapshot(doc);
        String p1 = "p1@" + rs.viewId();

        Map<String, Object> delLegacy = Map.of("op", "delete", "anchor", "p1");
        Map<String, Object> repLegacy =
            Map.of("op", "comment.reply", "comment_id", rootId, "text", "回", "author", "甲");
        Map<String, Object> delStrict = Map.of("op", "delete", "anchor", p1);
        Map<String, Object> repStrict =
            Map.of("op", "comment.reply", "comment_id", "#" + rootId, "text", "回", "author", "甲");

        for (boolean dryRun : new boolean[] {true, false}) {
          PatchException e1 =
              catchPatchException(
                  () ->
                      PatchEngine.apply(
                          doc,
                          replyFirst
                              ? List.of(repLegacy, delLegacy)
                              : List.of(delLegacy, repLegacy),
                          REPORT_CN,
                          dryRun));
          assertConflictMsg(e1, rootId);
          PatchException e2 =
              catchPatchException(
                  () ->
                      PatchEngine.applyFromRead(
                          doc,
                          replyFirst
                              ? List.of(repStrict, delStrict)
                              : List.of(delStrict, repStrict),
                          REPORT_CN,
                          dryRun,
                          rs,
                          1L));
          assertConflictMsg(e2, rootId);
        }
        assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(bodyBefore);
        assertThat(partsAndRelsSnapshot(doc)).isEqualTo(partsBefore);
        assertThat(doc.comments().list()).hasSize(1);
        assertThat(doc.paragraphs()).hasSize(2);
      }
    }
  }

  @Test
  void c3TableSetCellAndReplyConflictAllFourCombosAndKeepUnsavedChanges() {
    for (String text : new String[] {"新值", "**新值加粗**"}) {
      for (boolean replyFirst : new boolean[] {true, false}) {
        try (Document doc = Docx.create()) {
          doc.addParagraph("预改段原文字");
          doc.paragraph(0).runs().get(0).text("预存未保存修改"); // 调用前已存在的内存未保存改动
          var table = doc.addTable();
          var row = table.addRow();
          row.addCell().text("原格文字");
          row.addCell().text("邻格");
          String rootId = row.cell(0).paragraph(0).addComment("审", "格批注").id();

          List<String> partsBefore = partsAndRelsSnapshot(doc);
          ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
          String t0 = "t0@" + rs.viewId();
          Map<String, Object> setLegacy =
              Map.of("op", "table.set_cell", "anchor", "t0", "row", 0, "col", 0, "text", text);
          Map<String, Object> repLegacy =
              Map.of("op", "comment.reply", "comment_id", rootId, "text", "回", "author", "甲");
          Map<String, Object> setStrict =
              Map.of("op", "table.set_cell", "anchor", t0, "row", 0, "col", 0, "text", text);
          Map<String, Object> repStrict =
              Map.of("op", "comment.reply", "comment_id", "#" + rootId, "text", "回", "author", "甲");

          for (boolean dryRun : new boolean[] {true, false}) {
            PatchException e1 =
                catchPatchException(
                    () ->
                        PatchEngine.apply(
                            doc,
                            replyFirst
                                ? List.of(repLegacy, setLegacy)
                                : List.of(setLegacy, repLegacy),
                            REPORT_CN,
                            dryRun));
            assertConflictMsg(e1, rootId);
            assertThat(e1.getMessage()).contains("table.set_cell");
            PatchException e2 =
                catchPatchException(
                    () ->
                        PatchEngine.applyFromRead(
                            doc,
                            replyFirst
                                ? List.of(repStrict, setStrict)
                                : List.of(setStrict, repStrict),
                            REPORT_CN,
                            dryRun,
                            rs,
                            1L));
            assertConflictMsg(e2, rootId);
          }

          // 预先未保存改动仍在；格文字未变；批注与部件关系未变
          assertThat(doc.paragraph(0).text()).isEqualTo("预存未保存修改");
          assertThat(row.cell(0).text()).contains("原格文字").doesNotContain("新值");
          assertThat(partsAndRelsSnapshot(doc)).isEqualTo(partsBefore);
          assertThat(doc.comments().list()).hasSize(1);
        }
      }
    }
  }

  @Test
  void c3AllowedNonConflictingCombinationsNotOverBlocked() {
    for (boolean replyFirst : new boolean[] {true, false}) {
      // 删段 A + 回复异段 B 根批注（两种顺序）
      try (Document doc = Docx.create()) {
        doc.addParagraph("将被删的段A");
        doc.addParagraph("保留段B");
        String rootB = doc.paragraph(1).addComment("审", "B批注").id();
        Map<String, Object> del = Map.of("op", "delete", "anchor", "p0");
        Map<String, Object> rep =
            Map.of("op", "comment.reply", "comment_id", rootB, "text", "回B", "author", "甲");
        PatchEngine.apply(
            doc, replyFirst ? List.of(rep, del) : List.of(del, rep), REPORT_CN, false);
        assertThat(doc.paragraphs()).hasSize(1);
        assertThat(doc.paragraph(0).text()).isEqualTo("保留段B");
        assertThat(doc.comments().list()).hasSize(2);
      }
    }

    // 改格 C0 + 回复另一格 C1 根批注；以及改首段而回复/批注在同格第二段（strict）
    try (Document doc = Docx.create()) {
      var row = doc.addTable().addRow();
      var c0 = row.addCell().text("C0原");
      var c1 = row.addCell().text("C1原");
      String rootC1 = c1.paragraph(0).addComment("审", "C1批注").id();
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      String t0 = "t0@" + rs.viewId();
      PatchEngine.applyFromRead(
          doc,
          List.of(
              Map.of("op", "table.set_cell", "anchor", t0, "row", 0, "col", 0, "text", "C0改"),
              Map.of("op", "comment.reply", "comment_id", rootC1, "text", "回C1", "author", "甲")),
          REPORT_CN,
          false,
          rs,
          1L);
      assertThat(c0.text()).isEqualTo("C0改");
      assertThat(c1.text()).contains("C1原");
      assertThat(findReplyIdByParent(doc, rootC1)).isNotNull();
    }

    try (Document doc = Docx.create()) {
      var cell = doc.addTable().addRow().addCell().text("首段原文字");
      cell.addParagraph().addRun("第二段带批注");
      String rootSecond = cell.paragraph(1).addComment("审", "二段批注").id();
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      String t0 = "t0@" + rs.viewId();
      PatchResult done =
          PatchEngine.applyFromRead(
              doc,
              List.of(
                  Map.of(
                      "op",
                      "comment.reply",
                      "comment_id",
                      rootSecond,
                      "text",
                      "回二段",
                      "author",
                      "甲"),
                  Map.of(
                      "op", "table.set_cell", "anchor", t0, "row", 0, "col", 0, "text", "首段新文字")),
              REPORT_CN,
              false,
              rs,
              1L);
      assertThat(done.applied()).isEqualTo(2);
      assertThat(cell.paragraph(0).text()).isEqualTo("首段新文字");
      assertThat(cell.paragraphs()).hasSize(2);
      assertThat(cell.paragraph(1).text()).isEqualTo("第二段带批注");
      assertThat(findReplyIdByParent(doc, rootSecond)).isNotNull();
      assertThat(cell.paragraph(1).comments()).isNotEmpty();
    }
  }

  private static void assertConflictMsg(PatchException e, String rootId) {
    assertThat(e.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
    assertThat(e.getMessage())
        .contains("op[0]")
        .contains("op[1]")
        .contains("#" + rootId)
        .contains("comment.reply")
        .contains("read_document")
        .contains("拆");
    assertThat(e.getMessage()).doesNotContain("文档未被修改");
  }

  private static String findReplyIdByParent(Document doc, String parentId) {
    for (var c : doc.comments().list()) {
      if (parentId.equals(c.parentId().orElse(null))) {
        return c.id();
      }
    }
    throw new AssertionError("未找到父批注回复: " + parentId);
  }

  private static void assertCleanReplyXmlAndThread(Path docx, String rootId, String replyId)
      throws Exception {
    org.w3c.dom.Element docRoot = parseZipPart(docx, "word/document.xml");
    org.w3c.dom.Element commentsRoot = parseZipPart(docx, "word/comments.xml");
    assertCleanReplyDom(docRoot, commentsRoot, rootId, replyId);
  }

  private static void assertCleanReplyDomOnDocument(Document doc, String... ids) {
    org.w3c.dom.Node docRoot = doc.raw().getDocument().getDomNode();
    org.w3c.dom.Node commentsRoot = doc.raw().getDocComments().getCtComments().getDomNode();
    assertCleanReplyDom(docRoot, commentsRoot, ids);
  }

  private static void assertCleanReplyDom(
      org.w3c.dom.Node docRoot, org.w3c.dom.Node commentsRoot, String... ids) {
    for (String id : ids) {
      List<org.w3c.dom.Element> starts = collectDomById(docRoot, "commentRangeStart", id);
      List<org.w3c.dom.Element> ends = collectDomById(docRoot, "commentRangeEnd", id);
      List<org.w3c.dom.Element> refs = collectDomById(docRoot, "commentReference", id);
      assertThat(starts).as("start id=%s 唯一", id).hasSize(1);
      assertThat(ends).as("end id=%s 唯一", id).hasSize(1);
      assertThat(refs).as("ref id=%s 唯一", id).hasSize(1);
      assertThat(collectDomById(commentsRoot, "comment", id))
          .as("comments.xml 条目 id=%s 唯一", id)
          .hasSize(1);

      org.w3c.dom.Element s = starts.get(0);
      org.w3c.dom.Element e = ends.get(0);
      org.w3c.dom.Node refRun = refs.get(0).getParentNode();
      org.w3c.dom.Node p = s.getParentNode();
      assertThat(p.getNamespaceURI()).isEqualTo(W_NS);
      assertThat(p.getLocalName()).isEqualTo("p");
      assertThat(e.getParentNode()).isSameAs(p);
      assertThat(refRun.getNamespaceURI()).isEqualTo(W_NS);
      assertThat(refRun.getLocalName()).isEqualTo("r");
      assertThat(refRun.getParentNode()).as("引用 run 是同一 w:p 直接子节点").isSameAs(p);

      // 起点/终点为空标记（无嵌套元素），引用 run 内仅 rPr + 引用无文字
      assertThat(elementChildren(s)).as("start 无嵌套元素").isEmpty();
      assertThat(elementChildren(e)).as("end 无嵌套元素").isEmpty();
      List<org.w3c.dom.Element> refRunChildren = elementChildren(refRun);
      assertThat(refRunChildren).hasSizeBetween(1, 2);
      for (org.w3c.dom.Element child : refRunChildren) {
        assertThat(
                child.getLocalName().equals("rPr")
                    || child.getLocalName().equals("commentReference"))
            .as("引用 run 子元素只允许 rPr/commentReference，实际 %s", child.getLocalName())
            .isTrue();
      }

      // 同段顺序：start < end < refRun
      int si = childIndex(p, s);
      int ei = childIndex(p, e);
      int ri = childIndex(p, refRun);
      assertThat(si).isLessThan(ei);
      assertThat(ei).isLessThan(ri);
    }
  }

  private static int childIndex(org.w3c.dom.Node parent, org.w3c.dom.Node child) {
    org.w3c.dom.NodeList nl = parent.getChildNodes();
    for (int i = 0; i < nl.getLength(); i++) {
      if (nl.item(i) == child) {
        return i;
      }
    }
    return -1;
  }

  private static List<org.w3c.dom.Element> elementChildren(org.w3c.dom.Node node) {
    List<org.w3c.dom.Element> out = new ArrayList<>();
    org.w3c.dom.NodeList nl = node.getChildNodes();
    for (int i = 0; i < nl.getLength(); i++) {
      if (nl.item(i) instanceof org.w3c.dom.Element) {
        out.add((org.w3c.dom.Element) nl.item(i));
      }
    }
    return out;
  }

  private static org.w3c.dom.Element parseZipPart(Path docx, String entry) throws Exception {
    try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(docx.toFile())) {
      java.util.zip.ZipEntry ze = zf.getEntry(entry);
      assertThat(ze).as("docx 内存在 %s", entry).isNotNull();
      javax.xml.parsers.DocumentBuilderFactory f =
          javax.xml.parsers.DocumentBuilderFactory.newInstance();
      f.setNamespaceAware(true);
      try (java.io.InputStream in = zf.getInputStream(ze)) {
        return f.newDocumentBuilder().parse(in).getDocumentElement();
      }
    }
  }

  private static List<org.w3c.dom.Element> collectDomById(
      org.w3c.dom.Node node, String localName, String id) {
    List<org.w3c.dom.Element> out = new ArrayList<>();
    if (node instanceof org.w3c.dom.Element
        && W_NS.equals(node.getNamespaceURI())
        && localName.equals(node.getLocalName())
        && id.equals(((org.w3c.dom.Element) node).getAttributeNS(W_NS, "id"))) {
      out.add((org.w3c.dom.Element) node);
    }
    org.w3c.dom.NodeList nl = node.getChildNodes();
    for (int i = 0; i < nl.getLength(); i++) {
      out.addAll(collectDomById(nl.item(i), localName, id));
    }
    return out;
  }

  private static org.w3c.dom.Element uniqueDomById(Document doc, String localName, String id) {
    List<org.w3c.dom.Element> list =
        collectDomById(doc.raw().getDocument().getDomNode(), localName, id);
    assertThat(list).hasSize(1);
    return list.get(0);
  }

  private static List<String> partsAndRelsSnapshot(Document doc) {
    List<String> out = new ArrayList<>();
    try {
      for (org.apache.poi.openxml4j.opc.PackagePart p :
          doc.raw().getPackagePart().getPackage().getParts()) {
        out.add("part:" + p.getPartName().getName());
      }
      for (org.apache.poi.openxml4j.opc.PackageRelationship r :
          doc.raw().getPackagePart().getRelationships()) {
        out.add("rel:" + r.getRelationshipType() + "->" + r.getTargetURI());
      }
    } catch (org.apache.poi.openxml4j.exceptions.InvalidFormatException e) {
      throw new IllegalStateException("读取部件/关系清单失败", e);
    }
    java.util.Collections.sort(out);
    return out;
  }

  // ==================== 第三期 A1：author 空白预检与执行边界 ====================

  @Test
  void authorPreflightRejectsBlankIncludingIdeographicSpaceAtomically() {
    List<String> badAuthors = List.of("\u3000", " ", "\t", "\u3000 \t");
    for (String badAuthor : badAuthors) {
      for (int kind = 0; kind < 6; kind++) {
        try (Document doc = sample()) {
          String rootId = doc.paragraph(1).addComment("审", "根批注").id();
          ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
          String token = "p0@" + rs.viewId();
          String bodyBefore = doc.raw().getDocument().getBody().xmlText();
          int commentsBefore = doc.comments().list().size();
          int trackedBefore = doc.trackedChanges().list().size();

          Map<String, Object> legacyBad = switchAuthorOp(kind, badAuthor, "p0", rootId);
          Map<String, Object> strictBad = switchAuthorOp(kind, badAuthor, token, rootId);
          List<Object> legacyBatch =
              ops(op("op", "insert", "position", "end", "block", "前置正常段"), legacyBad);
          List<Object> strictBatch =
              ops(op("op", "insert", "position", "end", "block", "前置正常段"), strictBad);

          assertThatThrownBy(() -> PatchEngine.apply(doc, legacyBatch, REPORT_CN, false))
              .as("legacy kind=%s author=%s", kind, badAuthor)
              .isInstanceOf(PatchException.class)
              .hasMessageContaining("op[1]")
              .hasMessageContaining("author");
          assertThatThrownBy(
                  () -> PatchEngine.applyFromRead(doc, strictBatch, REPORT_CN, false, rs, 1L))
              .as("strict kind=%s author=%s", kind, badAuthor)
              .isInstanceOf(PatchException.class)
              .hasMessageContaining("op[1]")
              .hasMessageContaining("author");

          assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(bodyBefore);
          assertThat(doc.comments().list()).hasSize(commentsBefore);
          assertThat(doc.trackedChanges().list()).hasSize(trackedBefore);
        }
      }
    }
  }

  private static Map<String, Object> switchAuthorOp(
      int kind, String author, String anchor, String rootId) {
    switch (kind) {
      case 0:
        return op("op", "comment.add", "anchor", anchor, "text", "批注", "author", author);
      case 1:
        return op("op", "tracked.insert", "anchor", anchor, "text", "补充", "author", author);
      case 2:
        return op("op", "tracked.delete", "anchor", anchor, "find", "第一", "author", author);
      case 3:
        return op(
            "op", "tracked.replace",
            "anchor", anchor,
            "find", "第一",
            "text", "首要",
            "author", author);
      case 4:
        return op(
            "op",
            "tracked.set_style",
            "anchor",
            anchor,
            "find",
            "第一",
            "bold",
            true,
            "author",
            author);
      default:
        return op("op", "comment.reply", "comment_id", rootId, "text", "回复", "author", author);
    }
  }

  @Test
  void beforeExecuteSkippedOnDryRun() {
    try (Document doc = sample()) {
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      java.util.concurrent.atomic.AtomicInteger calls =
          new java.util.concurrent.atomic.AtomicInteger();
      String bodyBefore = doc.raw().getDocument().getBody().xmlText();

      PatchResult result =
          PatchEngine.applyFromRead(
              doc,
              ops(op("op", "insert", "position", "end", "block", "预演段")),
              REPORT_CN,
              true,
              rs,
              1L,
              () -> calls.incrementAndGet());

      assertThat(result.dryRun()).isTrue();
      assertThat(calls.get()).isEqualTo(0);
      assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(bodyBefore);
    }
  }

  @Test
  void beforeExecuteSkippedOnPlanFailureAndReplyConflict() {
    try (Document doc = sample()) {
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      java.util.concurrent.atomic.AtomicInteger calls =
          new java.util.concurrent.atomic.AtomicInteger();
      String bodyBefore = doc.raw().getDocument().getBody().xmlText();

      // 普通 planOp 预检失败（坏 author 在 op[1]）不调用 beforeExecute。
      assertThatThrownBy(
              () ->
                  PatchEngine.applyFromRead(
                      doc,
                      ops(
                          op("op", "insert", "position", "end", "block", "前置正常"),
                          op(
                              "op", "comment.add",
                              "anchor", "p0@" + rs.viewId(),
                              "text", "批注",
                              "author", "\u3000")),
                      REPORT_CN,
                      false,
                      rs,
                      1L,
                      () -> calls.incrementAndGet()))
          .isInstanceOf(PatchException.class);
      assertThat(calls.get()).isEqualTo(0);

      // checkReplyConflicts 冲突（comment.reply 与同段 delete 同批）同样不调用 beforeExecute。
      String rootId = doc.paragraph(1).addComment("审", "根批注").id();
      ReadSnapshot rsWithComment = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      String bodyWithComment = doc.raw().getDocument().getBody().xmlText();
      assertThatThrownBy(
              () ->
                  PatchEngine.applyFromRead(
                      doc,
                      ops(
                          op(
                              "op", "comment.reply",
                              "comment_id", rootId,
                              "text", "回复",
                              "author", "甲"),
                          op("op", "delete", "anchor", "p1@" + rsWithComment.viewId())),
                      REPORT_CN,
                      false,
                      rsWithComment,
                      1L,
                      () -> calls.incrementAndGet()))
          .isInstanceOf(PatchException.class)
          .hasMessageContaining("冲突");

      assertThat(calls.get()).isEqualTo(0);
      assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(bodyWithComment);
      assertThat(bodyWithComment).isNotEqualTo(bodyBefore);
    }
  }

  @Test
  void beforeExecuteCalledExactlyOnceBeforeFirstWriteOnSuccess() {
    try (Document doc = sample()) {
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      java.util.concurrent.atomic.AtomicInteger calls =
          new java.util.concurrent.atomic.AtomicInteger();
      String bodyBefore = doc.raw().getDocument().getBody().xmlText();
      int paragraphsBefore = doc.paragraphs().size();

      PatchResult result =
          PatchEngine.applyFromRead(
              doc,
              ops(
                  op("op", "insert", "position", "end", "block", "追加一"),
                  op("op", "insert", "position", "end", "block", "追加二")),
              REPORT_CN,
              false,
              rs,
              1L,
              () -> {
                calls.incrementAndGet();
                // 回调发生在全部预检之后、第一条写入之前：此刻正文 XML 必须与批前完全一致。
                assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(bodyBefore);
                assertThat(doc.paragraphs()).hasSize(paragraphsBefore);
              });

      assertThat(result.applied()).isEqualTo(2);
      assertThat(calls.get()).isEqualTo(1);
      assertThat(doc.paragraph(doc.paragraphs().size() - 2).text()).isEqualTo("追加一");
      assertThat(doc.paragraph(doc.paragraphs().size() - 1).text()).isEqualTo("追加二");
    }
  }

  @Test
  void beforeExecuteCallbackExceptionPropagatesUnwrapped() {
    try (Document doc = sample()) {
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      IllegalStateException boom = new IllegalStateException("备用文档准备失败（测试注入）");
      java.util.concurrent.atomic.AtomicInteger calls =
          new java.util.concurrent.atomic.AtomicInteger();
      String bodyBefore = doc.raw().getDocument().getBody().xmlText();

      assertThatThrownBy(
              () ->
                  PatchEngine.applyFromRead(
                      doc,
                      ops(op("op", "insert", "position", "end", "block", "不应写入")),
                      REPORT_CN,
                      false,
                      rs,
                      1L,
                      () -> {
                        calls.incrementAndGet();
                        throw boom;
                      }))
          .isSameAs(boom);

      assertThat(calls.get()).isEqualTo(1);
      assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(bodyBefore);
    }
  }

  @Test
  void executionRuntimeExceptionWrappedWithZeroBasedOpIndexAndCause() {
    FailingCreateDocument poi = new FailingCreateDocument();
    Document doc = new Document(poi);
    try {
      doc.addParagraph("初始段");
      IllegalStateException failure = new IllegalStateException("第二条执行中断根因");
      poi.armFailure(2, failure);

      assertPatchExecutionFailure(
          () ->
              PatchEngine.apply(
                  doc,
                  ops(
                      op("op", "insert", "position", "end", "block", "第一条"),
                      op("op", "insert", "position", "end", "block", "第二条"),
                      op("op", "insert", "position", "end", "block", "第三条")),
                  REPORT_CN,
                  false),
          1,
          failure);
    } finally {
      doc.close();
    }
  }

  @Test
  void executionPatchExceptionAlsoWrappedNotTreatedAsPreflight() {
    FailingCreateDocument poi = new FailingCreateDocument();
    Document doc = new Document(poi);
    try {
      doc.addParagraph("初始段");
      PatchException failure = new PatchException("执行期抛出的 PatchException");
      poi.armFailure(2, failure);
      ReadSnapshot rs = MarkdownView.renderForEdit(doc, 0, "doc-1", 1L).snapshot();
      java.util.concurrent.atomic.AtomicInteger backupCalls =
          new java.util.concurrent.atomic.AtomicInteger();

      assertPatchExecutionFailure(
          () ->
              PatchEngine.applyFromRead(
                  doc,
                  ops(
                      op("op", "insert", "position", "end", "block", "第一条"),
                      op("op", "insert", "position", "end", "block", "第二条")),
                  REPORT_CN,
                  false,
                  rs,
                  1L,
                  () -> backupCalls.incrementAndGet()),
          1,
          failure);
      assertThat(backupCalls.get()).isEqualTo(1);
    } finally {
      doc.close();
    }
  }

  private static void assertPatchExecutionFailure(
      Runnable action, int expectedOpIndex, Throwable expectedCause) {
    try {
      action.run();
    } catch (PatchEngine.PatchExecutionException e) {
      assertThat(e).isNotInstanceOf(PatchException.class);
      assertThat(e.opIndex()).isEqualTo(expectedOpIndex);
      assertThat(e.getCause()).isSameAs(expectedCause);
      return;
    }
    org.junit.jupiter.api.Assertions.fail(
        "预期抛出 PatchExecutionException(opIndex=" + expectedOpIndex + ")，实际未抛出");
  }

  /** 测试专用 POI 子类：第 failOnCall 次 createParagraph 在 super 执行后抛指定 RuntimeException。 */
  private static final class FailingCreateDocument
      extends org.apache.poi.xwpf.usermodel.XWPFDocument {
    private int failOnCall;
    private RuntimeException failure;
    private int calls;

    void armFailure(int failOnCall, RuntimeException failure) {
      this.calls = 0;
      this.failOnCall = failOnCall;
      this.failure = failure;
    }

    @Override
    public org.apache.poi.xwpf.usermodel.XWPFParagraph createParagraph() {
      org.apache.poi.xwpf.usermodel.XWPFParagraph created = super.createParagraph();
      calls++;
      if (calls == failOnCall) {
        throw failure;
      }
      return created;
    }
  }

  // ==================== fixture ====================

  private static Document sample() {
    Document doc = Docx.create();
    doc.addParagraph("第一段");
    doc.addParagraph("第二段");
    return doc;
  }

  private static List<Object> ops(Map<String, Object>... items) {
    return new ArrayList<>(List.of(items));
  }

  @SafeVarargs
  private static Map<String, Object> op(Object... pairs) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int i = 0; i + 1 < pairs.length; i += 2) {
      map.put(String.valueOf(pairs[i]), pairs[i + 1]);
    }
    return map;
  }

  private static String eastAsia(io.github.nondirectional.docx.core.api.text.Run run) {
    CTRPr rpr = run.raw().getCTR().getRPr();
    if (rpr == null || rpr.sizeOfRFontsArray() == 0) {
      return null;
    }
    CTFonts fonts = rpr.getRFontsArray(0);
    return fonts.getEastAsia();
  }
}
