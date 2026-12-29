package io.github.nondirectional.docx.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.toolkit.ref.ElementResolver;
import io.github.nondirectional.docx.toolkit.ref.ReadSnapshot;
import io.github.nondirectional.docx.toolkit.ref.ReferenceContext;
import io.github.nondirectional.docx.toolkit.ref.RunRef;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 编译器工具组契约测试：create/read/validate_document 的会话语义与错误路径。
 *
 * <p>锁定三条硬契约：
 *
 * <ol>
 *   <li><b>create_document 换血不换柄</b>——docId 不变、generation+1、旧文档内容被替换 （与 {@code SessionTools.reopen}
 *       同一条 {@code replaceSessionDocument} 路径）；
 *   <li><b>失败不触碰会话</b>——markdown 为空 / profile 未知时返回 INVALID_ARGUMENT， 会话里旧文档原样保留；
 *   <li><b>read_document 与写侧同构</b>——create 后读回的 Markdown 含短 ID 锚点， 可直接再作为 create_document 的输入。
 * </ol>
 */
class CompilerToolsTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static final String MARKDOWN =
      "# 会议纪要 {align=center}\n"
          + "\n"
          + "本周完成了编译器 spike。\n"
          + "\n"
          + "| 议题 | 结论 |\n"
          + "|---|---|\n"
          + "| 工具面 | 5 个入口 |\n";

  @Test
  void createDocumentReplacesSessionDocumentAndKeepsDocId(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed(temp)));

    String raw = tk.compiler.createDocument(docId, MARKDOWN, "report-cn");
    ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
    assertThat(parsed).isNotNull();
    assertThat(parsed.success()).isTrue();
    JsonNode data = MAPPER.readTree(parsed.dataText());

    // docId 不变，旧内容已被编译产物替换
    Document after = tk.session.getDocument(docId);
    assertThat(after.paragraph(0).text()).isEqualTo("会议纪要");
    assertThat(after.paragraph(1).text()).isEqualTo("本周完成了编译器 spike。");
    assertThat(after.tables()).hasSize(1);

    // generation 递增：openDocx 时为 1，create 后为 2
    assertThat(data.get("generation").asLong()).isEqualTo(2L);
    assertThat(data.get("styleProfile").asText()).isEqualTo("report-cn");
    assertThat(data.get("paragraphCount").asInt()).isEqualTo(2);
    assertThat(data.get("tableCount").asInt()).isEqualTo(1);

    tk.session.closeDocx(docId);
  }

  @Test
  void failedCreateLeavesSessionUntouched(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed(temp)));

    // 空 markdown：失败且不换文档
    String empty = tk.compiler.createDocument(docId, "   \n", "report-cn");
    assertThat(ToolTestSupport.isFailure(empty)).isTrue();
    assertThat(tk.session.getDocument(docId).paragraph(0).text()).isEqualTo("旧内容");

    // 未知 profile：失败且不换文档，错误信息列出可选项
    String badProfile = tk.compiler.createDocument(docId, MARKDOWN, "fancy");
    assertThat(ToolTestSupport.isFailure(badProfile)).isTrue();
    assertThat(ToolTestSupport.parse(badProfile).message()).contains("report-cn");
    assertThat(tk.session.getDocument(docId).paragraph(0).text()).isEqualTo("旧内容");

    // docId 不存在
    assertThat(ToolTestSupport.isFailure(tk.compiler.createDocument("doc-99", MARKDOWN, null)))
        .isTrue();

    tk.session.closeDocx(docId);
  }

  @Test
  void readDocumentReturnsMarkdownWithFullViewAnchors(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed(temp)));
    tk.compiler.createDocument(docId, MARKDOWN, "report-cn");

    String raw = tk.compiler.readDocument(docId, null);
    ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
    assertThat(parsed).isNotNull();
    assertThat(parsed.success()).isTrue();
    JsonNode data = MAPPER.readTree(parsed.dataText());
    String md = data.get("markdown").asText();
    String p0 = anchorToken(md, 'p', 0);
    String t0 = anchorToken(md, 't', 0);
    assertThat(p0).matches("p0@[0-9a-f]{16}");
    assertThat(t0).matches("t0@[0-9a-f]{16}");
    assertThat(p0.split("@")[1]).isEqualTo(t0.split("@")[1]);
    assertThat(md)
        .contains("# 会议纪要 {align=center} <!-- " + p0 + " -->")
        .contains("<!-- " + t0 + " -->");
    assertThat(data.get("paragraphCount").asInt()).isEqualTo(2);
    assertThat(data.get("tableCount").asInt()).isEqualTo(1);
    assertThat(data.get("truncated").asBoolean()).isFalse();

    assertThat(ToolTestSupport.isFailure(tk.compiler.readDocument("doc-99", null))).isTrue();
    tk.session.closeDocx(docId);
  }

  @Test
  void validateDocumentReportsIssuesWithIds(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed(temp)));
    tk.compiler.createDocument(docId, MARKDOWN, "report-cn");

    String raw = tk.compiler.validateDocument(docId);
    ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
    assertThat(parsed).isNotNull();
    assertThat(parsed.success()).isTrue();
    JsonNode data = MAPPER.readTree(parsed.dataText());
    assertThat(data.get("totalChecks").asInt()).isPositive();
    // issues 恒为数组；编译产物不触发结构/版式类问题（toc「建议插目录」是允许的提醒项）
    assertThat(data.get("issues").isArray()).isTrue();
    for (JsonNode issue : data.get("issues")) {
      assertThat(issue.get("check").asText()).as("非预期问题: %s", issue).isEqualTo("toc");
    }

    assertThat(ToolTestSupport.isFailure(tk.compiler.validateDocument("doc-99"))).isTrue();
    tk.session.closeDocx(docId);
  }

  // ---------- 质量 post-condition：写结果自带质检反馈（P2 收尾） ----------

  @Test
  void createDocumentAttachesQualityIssuesForPlainProfile(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed(temp)));
    // plain + CJK 正文：无首行缩进 → cjk-indent。表分页控制编译器全 profile 默认写入，
    // table-pagination 不会触发（docs/11 §6.4 修正过的事实）
    String raw =
        tk.compiler.createDocument(
            docId, "# 报告\n\n这是中文正文段落。\n\n| 模块 | 状态 |\n|---|---|\n| core | 完成 |", "plain");
    JsonNode data = MAPPER.readTree(ToolTestSupport.parse(raw).dataText());
    JsonNode issues = data.get("qualityIssues");
    assertThat(issues).isNotNull();
    java.util.List<String> names = new java.util.ArrayList<>();
    for (JsonNode issue : issues) {
      names.add(issue.get("name").asText());
    }
    assertThat(names).contains("cjk-indent");
    // toc 建议项不进 post-condition（内容完整性建议，非写质量信号）
    assertThat(names).doesNotContain("toc");
    tk.session.closeDocx(docId);
  }

  @Test
  void editDocumentQualityPostConditionAndDryRunSkipsIt(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed(temp)));

    // dry-run：未写入，无 post-condition
    java.util.Map<String, Object> insert =
        new java.util.LinkedHashMap<>(
            java.util.Map.of("op", "insert", "position", "end", "block", "追加段落"));
    JsonNode dry =
        MAPPER.readTree(
            ToolTestSupport.parse(
                    tk.compiler.editDocument(docId, List.of(insert), true, null, null))
                .dataText());
    assertThat(dry.get("dryRun").asBoolean()).isTrue();
    assertThat(dry.has("qualityIssues")).isFalse();

    // 真写入：seed 的 CJK 段无首行缩进 → cjk-indent 提示；消息含质量检查摘要
    String raw = tk.compiler.editDocument(docId, List.of(insert), null, null, null);
    ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
    assertThat(parsed.message()).contains("质量检查");
    JsonNode issues = MAPPER.readTree(parsed.dataText()).get("qualityIssues");
    assertThat(issues).isNotNull();
    boolean hasCjkIndent = false;
    for (JsonNode issue : issues) {
      if ("cjk-indent".equals(issue.get("name").asText())) {
        hasCjkIndent = true;
      }
    }
    assertThat(hasCjkIndent).as("seed 未排版段落应触发 cjk-indent 提示").isTrue();
    tk.session.closeDocx(docId);
  }

  @Test
  void editDocumentAppliesAtomicPatchAndRejectsOnPreflightFailure(@TempDir Path temp)
      throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed(temp)));

    // 合法 patch：从真实读取取完整锚点，插入 + 套样式一次调用
    String p0 = anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 'p', 0);
    java.util.Map<String, Object> insert =
        new java.util.LinkedHashMap<>(
            java.util.Map.of("op", "insert", "position", "end", "block", "追加的一段。"));
    java.util.Map<String, Object> style =
        new java.util.LinkedHashMap<>(
            java.util.Map.of("op", "set_style", "anchor", p0, "style", "body"));
    String raw = tk.compiler.editDocument(docId, List.of(insert, style), null, null, null);
    ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
    assertThat(parsed).isNotNull();
    assertThat(parsed.success()).isTrue();
    JsonNode data = MAPPER.readTree(parsed.dataText());
    assertThat(data.get("applied").asInt()).isEqualTo(2);
    assertThat(data.get("changed").toString()).contains(p0);
    Document after = tk.session.getDocument(docId);
    assertThat(after.paragraphs()).hasSize(2);
    assertThat(after.paragraph(0).lineSpacing()).isEqualTo(1.5);

    // preflight 失败（find 找不到）：零写入 + 明确消息；generation 不匹配：拒绝
    String a0Again = anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 'p', 0);
    java.util.Map<String, Object> badFind =
        new java.util.LinkedHashMap<>(
            java.util.Map.of(
                "op", "replace_text", "anchor", a0Again, "find", "绝不存在的词", "text", "x"));
    String failed = tk.compiler.editDocument(docId, List.of(badFind), null, null, null);
    assertThat(ToolTestSupport.isFailure(failed)).isTrue();
    assertThat(ToolTestSupport.parse(failed).code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
    assertThat(ToolTestSupport.parse(failed).message()).contains("未被修改");
    assertThat(tk.session.getDocument(docId).paragraphs()).hasSize(2);

    // 当前 viewId 但未展示编号 p99 拒绝（INVALID_REF）
    String viewId = a0Again.split("@")[1];
    String unshown =
        tk.compiler.editDocument(
            docId, List.of(Map.of("op", "delete", "anchor", "p99@" + viewId)), null, null, null);
    assertThat(ToolTestSupport.parse(unshown).code()).isEqualTo(ToolResultCode.INVALID_REF);
    assertThat(tk.session.getDocument(docId).paragraphs()).hasSize(2);

    String stale = tk.compiler.editDocument(docId, List.of(insert), null, null, 99);
    assertThat(ToolTestSupport.isFailure(stale)).isTrue();
    assertThat(ToolTestSupport.parse(stale).message()).contains("generation");

    assertThat(
            ToolTestSupport.isFailure(
                tk.compiler.editDocument("doc-99", List.of(insert), null, null, null)))
        .isTrue();
    tk.session.closeDocx(docId);
  }

  @Test
  void editDocumentSupportsTrackedAndFooterOps(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed(temp)));

    // 修订替换 + 页脚页码一次表达；read_document 能读回页脚核对
    String p0 = anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 'p', 0);
    java.util.Map<String, Object> tracked =
        new java.util.LinkedHashMap<>(
            java.util.Map.of(
                "op", "tracked.replace",
                "anchor", p0,
                "find", "旧内容",
                "text", "新内容",
                "author", "审查员"));
    java.util.Map<String, Object> footer =
        new java.util.LinkedHashMap<>(java.util.Map.of("op", "footer.set_page_number"));
    String raw = tk.compiler.editDocument(docId, List.of(tracked, footer), null, null, null);
    ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
    assertThat(parsed).isNotNull();
    assertThat(parsed.success()).isTrue();

    Document after = tk.session.getDocument(docId);
    assertThat(after.trackedChanges().list()).hasSize(2);
    assertThat(after.trackedChanges().list().get(0).author()).isEqualTo("审查员");
    assertThat(after.footer().text()).contains("第").contains("1");
    assertThat(after.paragraph(0).text()).isEmpty(); // POI 盲区：del 已从 text() 移除、ins 不可见

    // read_document 的 Markdown 视图带页脚元数据行
    String readBack = tk.compiler.readDocument(docId, null);
    assertThat(ToolTestSupport.parse(readBack).dataText()).contains("<!-- 页脚: 第 1 页 -->");
    tk.session.closeDocx(docId);
  }

  @Test
  void editDocumentSupportsHeaderOpWithReadBackMetadataLine(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed(temp)));

    // seed 无页眉：读视图无页眉元数据行
    String before = tk.compiler.readDocument(docId, null);
    assertThat(ToolTestSupport.parse(before).dataText()).doesNotContain("<!-- 页眉:");

    // 页眉写文本一次表达；text 支持行内标记（**机密** → 加粗 run），正文不受影响
    java.util.Map<String, Object> header =
        new java.util.LinkedHashMap<>(
            java.util.Map.of("op", "header.set_text", "text", "**机密** 内部文档"));
    String raw = tk.compiler.editDocument(docId, List.of(header), null, null, null);
    ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
    assertThat(parsed).isNotNull();
    assertThat(parsed.success()).isTrue();

    Document after = tk.session.getDocument(docId);
    assertThat(after.header()).isNotNull();
    assertThat(after.header().paragraph(0).run(0).isBold()).isTrue();
    assertThat(after.paragraph(0).text()).isEqualTo("旧内容");

    // read_document 的 Markdown 视图带页眉元数据行（写读同批落地）
    String readBack = tk.compiler.readDocument(docId, null);
    assertThat(ToolTestSupport.parse(readBack).dataText()).contains("<!-- 页眉: 机密 内部文档 -->");
    tk.session.closeDocx(docId);
  }

  @Test
  void editDocumentSupportsTrackedSetStyleWithReadBackRevisionLine(@TempDir Path temp)
      throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed(temp)));

    // seed 无修订：读视图无修订元数据行（零噪声）
    String before = tk.compiler.readDocument(docId, null);
    assertThat(ToolTestSupport.parse(before).dataText()).doesNotContain("<!-- 修订");

    // 以修订方式加粗既有词（目标词与邻文同 run，op 内部拆 run）；不改文本
    String p0 = anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 'p', 0);
    java.util.Map<String, Object> style =
        new java.util.LinkedHashMap<>(
            java.util.Map.of(
                "op", "tracked.set_style",
                "anchor", p0,
                "find", "内容",
                "bold", true,
                "author", "审查员"));
    String raw = tk.compiler.editDocument(docId, List.of(style), null, null, null);
    ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
    assertThat(parsed).isNotNull();
    assertThat(parsed.success()).isTrue();

    Document after = tk.session.getDocument(docId);
    assertThat(after.trackedChanges().list()).hasSize(1);
    assertThat(after.trackedChanges().list().get(0).type())
        .isEqualTo(io.github.nondirectional.docx.core.api.track.TrackedChangeType.RPR_CHANGE);
    assertThat(after.paragraph(0).text()).isEqualTo("旧内容");

    // read_document 的 Markdown 视图带修订元数据行（写读同批：属性摘要可见）
    String readBack = tk.compiler.readDocument(docId, null);
    assertThat(ToolTestSupport.parse(readBack).dataText())
        .contains("<!-- 修订 1 条 -->")
        .contains("RPR_CHANGE author=审查员 属性=RUN_PROPERTIES 新[b] 旧[]");
    tk.session.closeDocx(docId);
  }

  @Test
  void fillTemplateFillsPlaceholdersInSessionDocument(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    Path template = temp.resolve("template.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("甲方：{{party_a}}");
      doc.addParagraph("{{#urgent}}");
      doc.addParagraph("加急：{{deadline}}");
      doc.addParagraph("{{/urgent}}");
      doc.save(template);
    }
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(template.toString()));

    java.util.Map<String, Object> data =
        new java.util.LinkedHashMap<>(
            java.util.Map.of("party_a", "甲公司", "urgent", true, "deadline", "周五"));
    String raw = tk.compiler.fillTemplate(docId, data, null);
    ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
    assertThat(parsed).isNotNull();
    assertThat(parsed.success()).isTrue();
    JsonNode result = MAPPER.readTree(parsed.dataText());
    assertThat(result.get("placeholdersFilled").asInt()).isEqualTo(2); // party_a + deadline
    Document after = tk.session.getDocument(docId);
    assertThat(after.paragraph(0).text()).isEqualTo("甲方：甲公司");
    assertThat(after.paragraph(1).text()).isEqualTo("加急：周五"); // 标记行已删、内容保留

    // 空 data 拒绝；不存在的 docId 拒绝
    assertThat(ToolTestSupport.isFailure(tk.compiler.fillTemplate(docId, java.util.Map.of(), null)))
        .isTrue();
    assertThat(ToolTestSupport.isFailure(tk.compiler.fillTemplate("doc-99", data, null))).isTrue();
    tk.session.closeDocx(docId);
  }

  @Test
  void renderPreviewRejectsBadFormatWithoutTouchingDocument(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed(temp)));
    Document before = tk.session.getDocument(docId);

    String raw = tk.compiler.renderPreview(docId, "gif");
    assertThat(ToolTestSupport.isFailure(raw)).isTrue();
    assertThat(ToolTestSupport.parse(raw).message()).contains("渲染失败");
    // 只读：文档句柄与内容不变
    assertThat(tk.session.getDocument(docId)).isSameAs(before);
    assertThat(tk.session.getDocument(docId).paragraph(0).text()).isEqualTo("旧内容");
    tk.session.closeDocx(docId);
  }

  @Test
  void editDocumentUnsupportedParagraphFailsInDryRunAndExecuteWithoutWrite(@TempDir Path temp)
      throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed(temp)));
    Document doc = tk.session.getDocument(docId);
    var p0 = doc.paragraph(0);
    while (p0.inlineElements().size() > 0) {
      p0.removeInlineElement(0);
    }
    p0.addRun("前");
    p0.addHyperlink("链接", "https://example.com/link");

    String p0Anchor = anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 'p', 0);
    java.util.Map<String, Object> insert =
        new java.util.LinkedHashMap<>(
            java.util.Map.of("op", "insert", "position", "end", "block", "不应写入的新增段"));
    java.util.Map<String, Object> replace =
        new java.util.LinkedHashMap<>(
            java.util.Map.of(
                "op", "tracked.replace",
                "anchor", p0Anchor,
                "find", "前",
                "text", "改",
                "author", "审查员"));
    List<java.util.Map<String, Object>> batch = List.of(insert, replace);

    String beforeXml = doc.raw().getDocument().getBody().xmlText();
    int beforeRels = doc.raw().getPackagePart().getRelationships().size();

    for (boolean dryRun : new boolean[] {true, false}) {
      String raw = tk.compiler.editDocument(docId, batch, dryRun, null, null);
      assertThat(ToolTestSupport.isFailure(raw)).as("dryRun=%s 应返回失败", dryRun).isTrue();
      ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
      assertThat(parsed.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
      assertThat(parsed.message()).contains("op[1]").contains(p0Anchor).contains("未被修改");
      assertThat(doc.paragraphs()).hasSize(1);
      assertThat(p0.text()).isEqualTo("前链接");
      assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(beforeXml);
      assertThat(doc.raw().getPackagePart().getRelationships().size()).isEqualTo(beforeRels);
      assertThat(doc.trackedChanges().list()).isEmpty();
    }

    // 合法 dry_run 零写入且返回计划（预检拒绝保留快照，普通段落有效锚点可直接预演）
    doc.addParagraph("普通文本");
    String p1Anchor = anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 'p', 1);
    java.util.Map<String, Object> okOp =
        new java.util.LinkedHashMap<>(
            java.util.Map.of("op", "replace_text", "anchor", p1Anchor, "find", "普通", "text", "一般"));
    String beforeOk = doc.raw().getDocument().getBody().xmlText();
    String okDry = tk.compiler.editDocument(docId, List.of(okOp), true, null, null);
    assertThat(ToolTestSupport.parse(okDry).success()).isTrue();
    assertThat(MAPPER.readTree(ToolTestSupport.parse(okDry).dataText()).get("dryRun").asBoolean())
        .isTrue();
    assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(beforeOk);

    tk.session.closeDocx(docId);
  }

  @Test
  void linkedCellRejectsWholeBatchBeforeBackupAndAllowsSameSnapshotRetry(@TempDir Path temp)
      throws Exception {
    Path file = temp.resolve("报价.docx");
    try (Document doc = Docx.create()) {
      var row = doc.addTable().addRow();
      row.addCell().text("原价").paragraph(0).addHyperlink("说明", "https://example.com/price");
      row.addCell().text("100");
      row.addCell().text("待核");
      doc.save(file);
    }
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(file.toString()));
    try {
      String prior =
          tk.compiler.editDocument(
              docId,
              List.of(Map.of("op", "insert", "position", "end", "block", "上批未保存")),
              false,
              null,
              1);
      assertThat(ToolTestSupport.parse(prior).success()).isTrue();
      assertThat(tk.session.compilerWriteCount(docId)).isOne();
      String anchor = anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 't', 0);
      ReferenceContext refs = tk.session.sharedReferences();
      ReadSnapshot snapshot = refs.readSnapshot(docId);
      assertThat(snapshot).isNotNull();
      Document live = tk.session.getDocument(docId);
      String beforeXml = live.raw().getDocument().getBody().xmlText();
      List<String> beforeParts = toolPartsAndRels(live);

      AtomicInteger backups = new AtomicInteger();
      tk.compiler.setBatchRecoveryFactory(
          (ctx, id, original) ->
              new BatchRecovery(ctx, id, original) {
                @Override
                void prepare() {
                  backups.incrementAndGet();
                  super.prepare();
                }
              });
      Map<String, Object> price =
          Map.of("op", "table.set_cell", "anchor", anchor, "row", 0, "col", 1, "text", "120");
      for (String text : List.of("新价", "**新价**")) {
        Map<String, Object> linked =
            Map.of("op", "table.set_cell", "anchor", anchor, "row", 0, "col", 0, "text", text);
        for (boolean dryRun : new boolean[] {true, false}) {
          String raw = tk.compiler.editDocument(docId, List.of(price, linked), dryRun, null, 1);
          ToolResultParser.Snapshot failure = assertToolCode(raw, ToolResultCode.INVALID_ARGUMENT);
          assertThat(failure.message()).contains("op[1]", anchor, "r0c0", "超链接", "文档未被修改");
          assertThat(backups.get()).isZero();
          assertThat(tk.session.compilerWriteCount(docId)).isOne();
          assertThat(tk.session.sharedGenerations().get(docId)).isEqualTo(1L);
          assertThat(refs.readSnapshot(docId)).isSameAs(snapshot);
          assertThat(tk.session.getDocument(docId)).isSameAs(live);
          assertThat(live.raw().getDocument().getBody().xmlText()).isEqualTo(beforeXml);
          assertThat(toolPartsAndRels(live)).isEqualTo(beforeParts);
          assertThat(textsOf(live)).contains("上批未保存");
        }
      }

      // 沿用同一次读取的锚点，只把第二项改到安全的旁格，两项合计备份和写入各一次。
      Map<String, Object> status =
          Map.of("op", "table.set_cell", "anchor", anchor, "row", 0, "col", 2, "text", "**已核**");
      String retry = tk.compiler.editDocument(docId, List.of(price, status), false, null, 1);
      assertThat(ToolTestSupport.parse(retry).success()).as("同快照重试：%s", retry).isTrue();
      assertThat(backups.get()).isOne();
      assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(2L);
      assertThat(refs.readSnapshot(docId)).isNull();
      Document current = tk.session.getDocument(docId);
      assertThat(textsOf(current)).contains("上批未保存");
      var row = current.tables().get(0).row(0);
      assertThat(row.cell(0).text()).isEqualTo("原价说明");
      assertThat(row.cell(1).text()).isEqualTo("120");
      assertThat(row.cell(2).text()).isEqualTo("已核");
    } finally {
      tk.compiler.setBatchRecoveryFactory(null);
      tk.session.closeDocx(docId);
    }
  }

  // ---------- A0 复现：旧锚点误删、裸 ID 误接受、旧表锚点误写与混批部分写入 ----------

  @Test
  void staleParagraphAnchorAfterStartInsertRejected(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId =
        ToolTestSupport.extractDocId(tk.session.openDocx(seedParagraphs(temp, "甲", "乙")));
    try {
      String read1 = tk.compiler.readDocument(docId, null);
      String oldYi = paragraphAnchorWithText(markdownOf(read1), "乙");

      // 文首插入「丙」成功（无位置操作不带 anchor，传正确 expected_generation）
      String inserted =
          tk.compiler.editDocument(
              docId,
              List.of(java.util.Map.of("op", "insert", "position", "start", "block", "丙")),
              false,
              null,
              1);
      assertThat(ToolTestSupport.parse(inserted).success()).isTrue();
      assertThat(paragraphTexts(tk.session.getDocument(docId))).containsExactly("丙", "甲", "乙");

      // 复用同一次旧读里乙的锚点删乙：旧位置已被「甲」占用，必须整批拒绝且零改动
      String staleDelete =
          tk.compiler.editDocument(
              docId, List.of(java.util.Map.of("op", "delete", "anchor", oldYi)), false, null, 1);
      ToolResultParser.Snapshot staleSnap = ToolTestSupport.parse(staleDelete);
      assertThat(staleSnap.success()).isFalse();
      assertThat(staleSnap.code().value()).isEqualTo("stale_ref");
      assertThat(paragraphTexts(tk.session.getDocument(docId))).containsExactly("丙", "甲", "乙");

      // 重读后取乙的新锚点删乙 → 恰得 [丙, 甲]
      String read2 = tk.compiler.readDocument(docId, null);
      String freshYi = paragraphAnchorWithText(markdownOf(read2), "乙");
      String freshDelete =
          tk.compiler.editDocument(
              docId, List.of(java.util.Map.of("op", "delete", "anchor", freshYi)), false, null, 1);
      assertThat(ToolTestSupport.parse(freshDelete).success()).isTrue();
      assertThat(paragraphTexts(tk.session.getDocument(docId))).containsExactly("丙", "甲");
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void bareParagraphAnchorRejectedAsInvalidRef(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId =
        ToolTestSupport.extractDocId(tk.session.openDocx(seedParagraphs(temp, "甲", "乙")));
    try {
      java.util.Map<String, Object> bareDelete = java.util.Map.of("op", "delete", "anchor", "p1");
      // 未经任何读取直接使用裸 p1
      String beforeRead = tk.compiler.editDocument(docId, List.of(bareDelete), false, null, 1);
      assertFailureCode(beforeRead, "invalid_ref");
      assertThat(paragraphTexts(tk.session.getDocument(docId))).containsExactly("甲", "乙");

      // 即使读过文档，裸 p1 不能证明来自哪次读取，同样拒绝
      markdownOf(tk.compiler.readDocument(docId, null));
      String afterRead = tk.compiler.editDocument(docId, List.of(bareDelete), false, null, 1);
      assertFailureCode(afterRead, "invalid_ref");
      assertThat(paragraphTexts(tk.session.getDocument(docId))).containsExactly("甲", "乙");
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void bareTableAnchorRejectedAsInvalidRef(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seedTwoTables(temp)));
    try {
      java.util.Map<String, Object> bareSetCell =
          java.util.Map.of(
              "op", "table.set_cell", "anchor", "t0", "row", 1, "col", 0, "text", "误改");
      String beforeRead = tk.compiler.editDocument(docId, List.of(bareSetCell), false, null, 1);
      assertFailureCode(beforeRead, "invalid_ref");
      assertThat(tk.session.getDocument(docId).tables().get(0).row(1).cell(0).text())
          .isEqualTo("A00");

      markdownOf(tk.compiler.readDocument(docId, null));
      String afterRead = tk.compiler.editDocument(docId, List.of(bareSetCell), false, null, 1);
      assertFailureCode(afterRead, "invalid_ref");
      assertThat(tk.session.getDocument(docId).tables().get(0).row(1).cell(0).text())
          .isEqualTo("A00");
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void staleTableAnchorAfterWriteRejectedAndFreshAnchorHitsCorrectTable(@TempDir Path temp)
      throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seedTwoTables(temp)));
    try {
      String read1 = tk.compiler.readDocument(docId, null);
      String oldT0 = anchorToken(markdownOf(read1), 't', 0);

      // 前序正式写入成功（文首插段），使旧读快照失效
      String inserted =
          tk.compiler.editDocument(
              docId,
              List.of(java.util.Map.of("op", "insert", "position", "start", "block", "丙")),
              false,
              null,
              1);
      assertThat(ToolTestSupport.parse(inserted).success()).isTrue();

      // 用旧表锚点改第 2 行第 1 格：必须拒绝且两张表都不受影响
      String staleCell =
          tk.compiler.editDocument(
              docId,
              List.of(
                  java.util.Map.of(
                      "op", "table.set_cell", "anchor", oldT0, "row", 1, "col", 0, "text", "误改")),
              false,
              null,
              1);
      assertFailureCode(staleCell, "stale_ref");
      Document unchanged = tk.session.getDocument(docId);
      assertThat(unchanged.tables().get(0).row(1).cell(0).text()).isEqualTo("A00");
      assertThat(unchanged.tables().get(1).row(1).cell(0).text()).isEqualTo("B00");

      // 新读后同批用当前 t0 / t1 完整锚点各命中正确表（或两次写入之间重读，此处验证同批两表互不串扰）
      String read2 = tk.compiler.readDocument(docId, null);
      String md2 = markdownOf(read2);
      String newT0 = anchorToken(md2, 't', 0);
      String newT1 = anchorToken(md2, 't', 1);
      String both =
          tk.compiler.editDocument(
              docId,
              List.of(
                  java.util.Map.of(
                      "op", "table.set_cell", "anchor", newT0, "row", 1, "col", 0, "text", "A00新"),
                  java.util.Map.of(
                      "op", "table.set_cell", "anchor", newT1, "row", 1, "col", 0, "text", "B00新")),
              false,
              null,
              1);
      assertThat(ToolTestSupport.parse(both).success()).isTrue();
      Document after = tk.session.getDocument(docId);
      assertThat(after.tables().get(0).row(1).cell(0).text()).isEqualTo("A00新");
      assertThat(after.tables().get(1).row(1).cell(0).text()).isEqualTo("B00新");
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void mixedBatchWithStaleReadAnchorRejectedAtomically(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId =
        ToolTestSupport.extractDocId(tk.session.openDocx(seedParagraphs(temp, "甲", "乙")));
    try {
      String read1 = tk.compiler.readDocument(docId, null);
      String staleYi = anchorToken(markdownOf(read1), 'p', 1);
      // 第二次成功读取替换当前快照，第一次读取的锚点随之失效
      String read2 = tk.compiler.readDocument(docId, null);
      assertThat(ToolTestSupport.parse(read2).success()).isTrue();

      List<java.util.Map<String, Object>> batch =
          List.of(
              java.util.Map.of("op", "insert", "position", "end", "block", "追加"),
              java.util.Map.of("op", "delete", "anchor", staleYi));
      for (boolean dryRun : new boolean[] {true, false}) {
        String raw = tk.compiler.editDocument(docId, batch, dryRun, null, 1);
        assertFailureCode(raw, "stale_ref");
        assertThat(paragraphTexts(tk.session.getDocument(docId))).containsExactly("甲", "乙");
      }
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void mixedBatchWithBareAnchorRejectedAtomically(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId =
        ToolTestSupport.extractDocId(tk.session.openDocx(seedParagraphs(temp, "甲", "乙")));
    try {
      markdownOf(tk.compiler.readDocument(docId, null));
      List<java.util.Map<String, Object>> batch =
          List.of(
              java.util.Map.of("op", "insert", "position", "end", "block", "追加"),
              java.util.Map.of("op", "delete", "anchor", "p1"));
      for (boolean dryRun : new boolean[] {true, false}) {
        String raw = tk.compiler.editDocument(docId, batch, dryRun, null, 1);
        assertFailureCode(raw, "invalid_ref");
        assertThat(paragraphTexts(tk.session.getDocument(docId))).containsExactly("甲", "乙");
      }
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  private static String seedParagraphs(Path temp, String... texts) throws Exception {
    java.nio.file.Path file = temp.resolve("seed-" + System.nanoTime() + ".docx");
    try (Document doc = Docx.create()) {
      for (String text : texts) {
        doc.addParagraph(text);
      }
      doc.save(file);
    }
    return file.toString();
  }

  private static String seedTwoTables(Path temp) throws Exception {
    java.nio.file.Path file = temp.resolve("two-tables.docx");
    try (Document doc = Docx.create()) {
      String[][][] grids = {
        {{"A0头", "A1头"}, {"A00", "A01"}},
        {{"B0头", "B1头"}, {"B00", "B01"}}
      };
      for (String[][] grid : grids) {
        var table = doc.addTable();
        for (String[] rowCells : grid) {
          var row = table.addRow();
          for (String cellText : rowCells) {
            row.addCell().text(cellText);
          }
        }
      }
      doc.save(file);
    }
    return file.toString();
  }

  private static String markdownOf(String readRaw) throws Exception {
    ToolResultParser.Snapshot snap = ToolTestSupport.parse(readRaw);
    assertThat(snap).isNotNull();
    assertThat(snap.success()).isTrue();
    return MAPPER.readTree(snap.dataText()).get("markdown").asText();
  }

  /** 按段落文本所在行从真实 read_document 提取完整段落锚点（避免插段后手算序号出错）。 */
  private static String paragraphAnchorWithText(String markdown, String textFragment) {
    for (String line : markdown.split("\n")) {
      if (line.contains(textFragment)) {
        java.util.regex.Matcher m =
            java.util.regex.Pattern.compile("p\\d+@[0-9a-f]{16}").matcher(line);
        if (m.find()) {
          return m.group();
        }
      }
    }
    throw new AssertionError("read_document 未找到含「" + textFragment + "」的段落锚点：\n" + markdown);
  }

  /** 从真实 read_document 视图提取指定序号的完整锚点 token（兼容改前裸值与改后带读取标识值）。 */
  private static String anchorToken(String markdown, char kind, int seq) {
    java.util.regex.Matcher matcher =
        java.util.regex.Pattern.compile("<!--\\s+([pt]\\d+(?:@[0-9a-f]{16})?)(?=\\s|-->)")
            .matcher(markdown);
    String base = "" + kind + seq;
    while (matcher.find()) {
      String token = matcher.group(1);
      if (token.equals(base) || token.startsWith(base + "@")) {
        return token;
      }
    }
    throw new AssertionError("read_document 视图未找到锚点 " + base + "，实际视图：\n" + markdown);
  }

  private static List<String> paragraphTexts(Document doc) {
    List<String> out = new java.util.ArrayList<>();
    for (io.github.nondirectional.docx.core.api.text.Paragraph p : doc.paragraphs()) {
      out.add(p.text());
    }
    return out;
  }

  private static void assertFailureCode(String raw, String expectedCode) {
    ToolResultParser.Snapshot snap = ToolTestSupport.parse(raw);
    assertThat(snap).as("返回应含结构化 envelope：%s", raw).isNotNull();
    assertThat(snap.success()).as("应拒绝写入，实际返回：%s", raw).isFalse();
    assertThat(snap.code()).as("错误码不符合预期：%s", raw).isNotNull();
    assertThat(snap.code().value()).as("错误码不符，完整返回：%s", raw).isEqualTo(expectedCode);
  }

  // ---------- A4：PRD A1/A2/A3 验收全量补齐与工具层错误码矩阵 ----------

  @Test
  void a1OldParagraphDryAndExecStaleAndTableShiftIdentityRejected(@TempDir Path temp)
      throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId =
        ToolTestSupport.extractDocId(tk.session.openDocx(seedParagraphs(temp, "甲", "乙")));
    try {
      String oldYi = anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 'p', 1);
      String ins =
          tk.compiler.editDocument(
              docId,
              List.of(Map.of("op", "insert", "position", "start", "block", "丙")),
              false,
              null,
              1);
      assertThat(ToolTestSupport.parse(ins).success()).isTrue();

      for (boolean dryRun : new boolean[] {true, false}) {
        String raw =
            tk.compiler.editDocument(
                docId, List.of(Map.of("op", "delete", "anchor", oldYi)), dryRun, null, 1);
        ToolResultParser.Snapshot snap = assertToolCode(raw, ToolResultCode.STALE_REF);
        assertThat(snap.message()).contains("read_document").contains("未被修改");
        assertThat(paragraphTexts(tk.session.getDocument(docId))).containsExactly("丙", "甲", "乙");
      }

      // 表格漂移：删去第一张表后旧 t0 位置被原第二张表占据 → 身份不符 STALE_REF 零写入
      String tDocId = ToolTestSupport.extractDocId(tk.session.openDocx(seedTwoTables(temp)));
      try {
        String oldT0 = anchorToken(markdownOf(tk.compiler.readDocument(tDocId, null)), 't', 0);
        Document d = tk.session.getDocument(tDocId);
        Object secondTableRaw = d.tables().get(1).raw();
        d.raw().removeBodyElement(d.raw().getPosOfTable(d.tables().get(0).raw()));
        assertThat(d.tables()).hasSize(1);
        assertThat(d.tables().get(0).raw()).isSameAs(secondTableRaw);

        for (boolean dryRun : new boolean[] {true, false}) {
          String cellRaw =
              tk.compiler.editDocument(
                  tDocId,
                  List.of(
                      Map.of(
                          "op",
                          "table.set_cell",
                          "anchor",
                          oldT0,
                          "row",
                          1,
                          "col",
                          0,
                          "text",
                          "误改")),
                  dryRun,
                  null,
                  1);
          assertToolCode(cellRaw, ToolResultCode.STALE_REF);
          assertThat(d.tables().get(0).row(1).cell(0).text()).isEqualTo("B00");
        }
      } finally {
        tk.session.closeDocx(tDocId);
      }
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void a2RepeatedReadCrossHandleAndCrossToolkitIsolation(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId1 =
        ToolTestSupport.extractDocId(tk.session.openDocx(seedParagraphs(temp, "甲", "乙")));
    String docId2 =
        ToolTestSupport.extractDocId(tk.session.openDocx(seedParagraphs(temp, "丙", "丁")));
    try {
      ReferenceContext refs = tk.session.sharedReferences();
      String md1 = markdownOf(tk.compiler.readDocument(docId1, null));
      ReadSnapshot rs1 = refs.readSnapshot(docId1);
      String oldA1 = anchorToken(md1, 'p', 1);

      // 同内容同 max_chars 再读 → viewId 必换，旧值失效新值可用
      String md2 = markdownOf(tk.compiler.readDocument(docId1, null));
      ReadSnapshot rs2 = refs.readSnapshot(docId1);
      assertThat(rs2.viewId()).isNotEqualTo(rs1.viewId());
      String newA1 = anchorToken(md2, 'p', 1);
      assertToolCode(
          tk.compiler.editDocument(
              docId1, List.of(Map.of("op", "delete", "anchor", oldA1)), true, null, 1),
          ToolResultCode.STALE_REF);
      assertThat(
              ToolTestSupport.parse(
                      tk.compiler.editDocument(
                          docId1,
                          List.of(
                              Map.of(
                                  "op",
                                  "replace_text",
                                  "anchor",
                                  newA1,
                                  "find",
                                  "乙",
                                  "text",
                                  "乙改")),
                          true,
                          null,
                          1))
                  .success())
          .isTrue();

      // 同会话跨句柄：doc-2 也读过且有自己的快照，用 doc-1 锚点仍 STALE_REF
      tk.compiler.readDocument(docId2, null);
      assertToolCode(
          tk.compiler.editDocument(
              docId2,
              List.of(Map.of("op", "set_style", "anchor", newA1, "bold", true)),
              false,
              null,
              1),
          ToolResultCode.STALE_REF);
      assertThat(paragraphTexts(tk.session.getDocument(docId2))).containsExactly("丙", "丁");

      // 跨独立 toolkit 同名句柄 doc-1、同 generation=1 也不交叉
      DocxToolkit otherTk = new DocxToolkit();
      String otherDocId =
          ToolTestSupport.extractDocId(
              otherTk.session.openDocx(seedParagraphs(temp, "外部甲", "外部乙")));
      assertThat(otherDocId).isEqualTo(docId1);
      try {
        String otherAnchor =
            anchorToken(markdownOf(otherTk.compiler.readDocument(otherDocId, null)), 'p', 1);
        String localAnchor =
            anchorToken(markdownOf(tk.compiler.readDocument(docId1, null)), 'p', 1);
        assertToolCode(
            otherTk.compiler.editDocument(
                otherDocId, List.of(Map.of("op", "delete", "anchor", localAnchor)), false, null, 1),
            ToolResultCode.STALE_REF);
        assertThat(otherAnchor).isNotEqualTo(localAnchor);
        assertThat(paragraphTexts(otherTk.session.getDocument(otherDocId)))
            .containsExactly("外部甲", "外部乙");

        // 优先级：显式代次错误 + 裸锚点 → generation_mismatch；句柄不存在 + 裸锚点 → document_closed
        assertToolCode(
            tk.compiler.editDocument(
                docId1, List.of(Map.of("op", "delete", "anchor", "p1")), false, null, 99),
            ToolResultCode.GENERATION_MISMATCH);
        assertToolCode(
            tk.compiler.editDocument(
                "doc-99", List.of(Map.of("op", "delete", "anchor", "p1")), false, null, null),
            ToolResultCode.DOCUMENT_CLOSED);
      } finally {
        otherTk.session.closeDocx(otherDocId);
      }
    } finally {
      tk.session.closeDocx(docId1);
      tk.session.closeDocx(docId2);
    }
  }

  @Test
  void a2CloseReopenAndCreateDocumentSnapshotLifecycle(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String path = seedParagraphs(temp, "原始甲", "原始乙");
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(path));
    try {
      ReferenceContext refs = tk.session.sharedReferences();
      String anchor = anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 'p', 1);
      assertThat(refs.readSnapshot(docId)).isNotNull();

      // close_docx 释放快照，后续读写句柄不存在 document_closed 优先
      tk.session.closeDocx(docId);
      assertThat(refs.readSnapshot(docId)).isNull();
      assertToolCode(tk.compiler.readDocument(docId, null), ToolResultCode.DOCUMENT_CLOSED);
      assertToolCode(
          tk.compiler.editDocument(
              docId, List.of(Map.of("op", "delete", "anchor", anchor)), false, null, null),
          ToolResultCode.DOCUMENT_CLOSED);

      // reopen：句柄不变、generation+1、旧快照为 null，传正确新代次也不能用旧锚点
      String docId2 = ToolTestSupport.extractDocId(tk.session.openDocx(path));
      assertThat(docId2).isNotEqualTo(docId);
      String reopenAnchor = anchorToken(markdownOf(tk.compiler.readDocument(docId2, null)), 'p', 1);
      tk.session.reopen(docId2, path);
      int genAfterReopen = tk.session.sharedGenerations().get(docId2).intValue();
      assertThat(genAfterReopen).isEqualTo(2);
      assertThat(refs.readSnapshot(docId2)).isNull();
      assertToolCode(
          tk.compiler.editDocument(
              docId2,
              List.of(Map.of("op", "delete", "anchor", reopenAnchor)),
              false,
              null,
              genAfterReopen),
          ToolResultCode.STALE_REF);

      // create_document 失败（未知 profile / 空白 markdown）保留旧文档与旧快照锚点
      String okAnchor = anchorToken(markdownOf(tk.compiler.readDocument(docId2, null)), 'p', 1);
      ReadSnapshot snapBeforeFail = refs.readSnapshot(docId2);
      assertToolCode(
          tk.compiler.createDocument(docId2, "# 新标题\n", "fancy"), ToolResultCode.INVALID_ARGUMENT);
      assertToolCode(
          tk.compiler.createDocument(docId2, "   \n", "plain"), ToolResultCode.INVALID_ARGUMENT);
      assertThat(refs.readSnapshot(docId2)).isSameAs(snapBeforeFail);
      assertThat(
              ToolTestSupport.parse(
                      tk.compiler.editDocument(
                          docId2,
                          List.of(Map.of("op", "set_style", "anchor", okAnchor, "bold", true)),
                          true,
                          null,
                          null))
                  .success())
          .isTrue();

      // create_document 成功替换文档 → 释放快照，旧锚点传新代次仍 STALE_REF
      assertThat(
              ToolTestSupport.parse(tk.compiler.createDocument(docId2, "# 全新\n\n新段\n", "plain"))
                  .success())
          .isTrue();
      int genAfterCreate = tk.session.sharedGenerations().get(docId2).intValue();
      assertThat(genAfterCreate).isEqualTo(3);
      assertThat(refs.readSnapshot(docId2)).isNull();
      assertToolCode(
          tk.compiler.editDocument(
              docId2,
              List.of(Map.of("op", "set_style", "anchor", okAnchor, "bold", true)),
              false,
              null,
              genAfterCreate),
          ToolResultCode.STALE_REF);
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void a2FillTemplateAndNoPositionInvalidationAndReadFreeOps(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    Path tpl = temp.resolve("tpl.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("甲方：{{party_a}}");
      doc.addParagraph("普通条款文字");
      doc.save(tpl);
    }
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(tpl.toString()));
    try {
      ReferenceContext refs = tk.session.sharedReferences();

      // 零命中 fill_template 成功也清快照
      String p1 = anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 'p', 1);
      String zeroFill = tk.compiler.fillTemplate(docId, Map.of("不存在的key", "值"), null);
      ToolResultParser.Snapshot zf = ToolTestSupport.parse(zeroFill);
      assertThat(zf.success()).isTrue();
      assertThat(MAPPER.readTree(zf.dataText()).get("placeholdersFilled").asInt()).isZero();
      assertThat(refs.readSnapshot(docId)).isNull();
      assertToolCode(
          tk.compiler.editDocument(
              docId,
              List.of(Map.of("op", "set_style", "anchor", p1, "bold", true)),
              false,
              null,
              1),
          ToolResultCode.STALE_REF);

      // fill_template 预检失败（空 data）保留快照
      String p1Again = anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 'p', 1);
      assertToolCode(
          tk.compiler.fillTemplate(docId, Map.of(), null), ToolResultCode.INVALID_ARGUMENT);
      assertThat(
              ToolTestSupport.parse(
                      tk.compiler.editDocument(
                          docId,
                          List.of(Map.of("op", "set_style", "anchor", p1Again, "bold", true)),
                          true,
                          null,
                          null))
                  .success())
          .isTrue();

      // 正式无位置写入清快照：之后旧位置锚点 STALE_REF
      String beforeFooterAnchor =
          anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 'p', 1);
      String footerWrite =
          tk.compiler.editDocument(
              docId, List.of(Map.of("op", "footer.set_page_number")), false, null, 1);
      assertThat(ToolTestSupport.parse(footerWrite).success()).isTrue();
      assertThat(refs.readSnapshot(docId)).isNull();
      assertToolCode(
          tk.compiler.editDocument(
              docId,
              List.of(Map.of("op", "set_style", "anchor", beforeFooterAnchor, "bold", true)),
              false,
              null,
              1),
          ToolResultCode.STALE_REF);
    } finally {
      tk.session.closeDocx(docId);
    }

    // 从未读取的新句柄：位置操作（合法格式 token）STALE_REF，无位置操作（含默认 end、空白 anchor）直接成功
    String freshId = ToolTestSupport.extractDocId(tk.session.openDocx(seedParagraphs(temp, "正文")));
    try {
      assertThat(tk.session.sharedReferences().readSnapshot(freshId)).isNull();
      assertToolCode(
          tk.compiler.editDocument(
              freshId,
              List.of(Map.of("op", "set_style", "anchor", "p0@7cd41a036b29e50f", "bold", true)),
              false,
              null,
              1),
          ToolResultCode.STALE_REF);

      List<Map<String, Object>> noPos =
          List.of(
              Map.of("op", "insert", "block", "默认追加尾段"),
              Map.of("op", "insert", "position", "start", "block", "文首段", "anchor", ""),
              Map.of("op", "footer.set_page_number", "anchor", "  "),
              Map.of("op", "header.set_text", "text", "无位置页眉", "anchor", ""));
      String raw = tk.compiler.editDocument(freshId, noPos, false, null, 1);
      ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
      assertThat(parsed.success()).as("无位置批次应成功：%s", raw).isTrue();
      JsonNode changed = MAPPER.readTree(parsed.dataText()).get("changed");
      assertThat(changed).hasSize(2);
      assertThat(changed.get(0).asText()).isEqualTo("footer");
      assertThat(changed.get(1).asText()).isEqualTo("header");
      assertThat(paragraphTexts(tk.session.getDocument(freshId)))
          .containsExactly("文首段", "正文", "默认追加尾段");
    } finally {
      tk.session.closeDocx(freshId);
    }
  }

  @Test
  void a2NoPositionOpsRejectCurrentValidAnchorWithInvalidArgument(@TempDir Path temp)
      throws Exception {
    Path file = temp.resolve("with-comment.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("带批注段落").addComment("审查员", "根批注");
      doc.save(file);
    }
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(file.toString()));
    try {
      String md = markdownOf(tk.compiler.readDocument(docId, null));
      String a0 = anchorToken(md, 'p', 0);
      ReadSnapshot currentSnap = tk.session.sharedReferences().readSnapshot(docId);
      // 批注行中的 comment_id
      java.util.regex.Matcher m =
          java.util.regex.Pattern.compile("批注 p0@[0-9a-f]{16} #(\\d+)").matcher(md);
      assertThat(m.find()).isTrue();
      String commentId = m.group(1);

      List<Map<String, Object>> badOps =
          List.of(
              Map.of("op", "insert", "position", "start", "block", "x", "anchor", a0),
              Map.of("op", "insert", "position", "end", "block", "x", "anchor", a0),
              Map.of("op", "footer.set_page_number", "anchor", a0),
              Map.of("op", "header.set_text", "text", "x", "anchor", a0),
              Map.of(
                  "op",
                  "comment.reply",
                  "comment_id",
                  commentId,
                  "text",
                  "同意",
                  "author",
                  "复核",
                  "anchor",
                  a0));
      for (Map<String, Object> bad : badOps) {
        assertToolCode(
            tk.compiler.editDocument(docId, List.of(bad), false, null, 1),
            ToolResultCode.INVALID_ARGUMENT);
      }
      // 预检拒绝全部保留快照，且内容未变
      assertThat(tk.session.sharedReferences().readSnapshot(docId)).isSameAs(currentSnap);
      assertThat(paragraphTexts(tk.session.getDocument(docId))).containsExactly("带批注段落");
      assertThat(
              ToolTestSupport.parse(
                      tk.compiler.editDocument(
                          docId,
                          List.of(Map.of("op", "set_style", "anchor", a0, "bold", true)),
                          true,
                          null,
                          1))
                  .success())
          .isTrue();
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void a2IsolationRunRefSurvivalAndOtherHandleSnapshotKept(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docA =
        ToolTestSupport.extractDocId(tk.session.openDocx(seedParagraphs(temp, "甲段", "乙段")));
    String docB =
        ToolTestSupport.extractDocId(tk.session.openDocx(seedParagraphs(temp, "丙段", "丁段")));
    try {
      ReferenceContext refs = tk.session.sharedReferences();
      String aAnchor = anchorToken(markdownOf(tk.compiler.readDocument(docA, null)), 'p', 0);
      String bAnchor = anchorToken(markdownOf(tk.compiler.readDocument(docB, null)), 'p', 0);
      ReadSnapshot snapB = refs.readSnapshot(docB);

      ElementResolver resolver = tk.session.getElementResolver(docA);
      Object runRaw = tk.session.getDocument(docA).paragraph(0).run(0).raw();
      RunRef runRef = resolver.reference(tk.session.getDocument(docA).paragraph(0).run(0));

      // docA 正式写入：只清 docA 读取快照，不动 RunRef，也不动 docB 快照
      assertThat(
              ToolTestSupport.parse(
                      tk.compiler.editDocument(
                          docA,
                          List.of(Map.of("op", "set_style", "anchor", aAnchor, "bold", true)),
                          false,
                          null,
                          1))
                  .success())
          .isTrue();
      assertThat(refs.readSnapshot(docA)).isNull();
      assertThat(refs.readSnapshot(docB)).isSameAs(snapB);
      assertThat(resolver.resolve(runRef).raw()).isSameAs(runRaw);

      // docB 上次读取锚点无需重读即可直接正式使用
      assertThat(
              ToolTestSupport.parse(
                      tk.compiler.editDocument(
                          docB,
                          List.of(
                              Map.of(
                                  "op",
                                  "replace_text",
                                  "anchor",
                                  bAnchor,
                                  "find",
                                  "丙",
                                  "text",
                                  "己")),
                          false,
                          null,
                          1))
                  .success())
          .isTrue();
      assertThat(paragraphTexts(tk.session.getDocument(docB))).containsExactly("己段", "丁段");
      assertThat(refs.readSnapshot(docB)).isNull();
    } finally {
      tk.session.closeDocx(docA);
      tk.session.closeDocx(docB);
    }
  }

  @Test
  void a2TruncatedReadOnlyIssuesFullyShownTokens(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId =
        ToolTestSupport.extractDocId(
            tk.session.openDocx(
                seedParagraphs(temp, "第0段".concat("长".repeat(80)), "第1段内容乙", "第2段内容丙")));
    try {
      ReferenceContext refs = tk.session.sharedReferences();
      String fullMd = markdownOf(tk.compiler.readDocument(docId, null));
      int p0LineEnd = fullMd.indexOf("\n", fullMd.indexOf("<!-- p0@"));
      String shortRaw = tk.compiler.readDocument(docId, p0LineEnd);
      ToolResultParser.Snapshot parsed = ToolTestSupport.parse(shortRaw);
      assertThat(parsed.success()).isTrue();
      assertThat(parsed.message()).contains("请调大 max_chars");
      JsonNode data = MAPPER.readTree(parsed.dataText());
      assertThat(data.get("truncated").asBoolean()).isTrue();
      String shortMd = data.get("markdown").asText();
      assertThat(shortMd).contains("<!-- p0@").doesNotContain("<!-- p1@");

      String viewId = refs.readSnapshot(docId).viewId();
      // viewId 正确但 p1/t0 未完整展示 → INVALID_REF；p0 完整展示仍有效（且预检拒绝保留快照）
      assertToolCode(
          tk.compiler.editDocument(
              docId, List.of(Map.of("op", "delete", "anchor", "p1@" + viewId)), false, null, 1),
          ToolResultCode.INVALID_REF);
      String p0Shown = anchorToken(shortMd, 'p', 0);
      assertThat(
              ToolTestSupport.parse(
                      tk.compiler.editDocument(
                          docId,
                          List.of(Map.of("op", "set_style", "anchor", p0Shown, "bold", true)),
                          true,
                          null,
                          1))
                  .success())
          .isTrue();
      assertThat(paragraphTexts(tk.session.getDocument(docId))).hasSize(3);
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void a2ValidateSaveDryRunAndPreflightRejectKeepSnapshot(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId =
        ToolTestSupport.extractDocId(tk.session.openDocx(seedParagraphs(temp, "甲一", "乙二")));
    try {
      String md = markdownOf(tk.compiler.readDocument(docId, null));
      String a0 = anchorToken(md, 'p', 0);
      String a1 = anchorToken(md, 'p', 1);

      // List.of/Map.of 不可变 ops 先 dry_run 后同一批正式执行
      List<Map<String, Object>> immutableOps =
          List.of(Map.of("op", "replace_text", "anchor", a0, "find", "甲", "text", "丙"));
      String dry = tk.compiler.editDocument(docId, immutableOps, true, null, 1);
      assertThat(ToolTestSupport.parse(dry).success()).isTrue();
      assertThat(
              MAPPER.readTree(ToolTestSupport.parse(dry).dataText()).get("planned").get(0).asText())
          .contains(a0);
      String exec = tk.compiler.editDocument(docId, immutableOps, false, null, 1);
      assertThat(ToolTestSupport.parse(exec).success()).isTrue();
      JsonNode changed = MAPPER.readTree(ToolTestSupport.parse(exec).dataText()).get("changed");
      assertThat(changed).hasSize(1);
      assertThat(changed.get(0).asText()).isEqualTo(a0);

      // 混批一个非法 op 整批拒绝后，另一本来有效的锚点不重读仍可正式写入
      String md2 = markdownOf(tk.compiler.readDocument(docId, null));
      String b0 = anchorToken(md2, 'p', 0);
      String b1 = anchorToken(md2, 'p', 1);
      String mixed =
          tk.compiler.editDocument(
              docId,
              List.of(
                  Map.of("op", "set_style", "anchor", b0, "bold", true),
                  Map.of("op", "replace_text", "anchor", b1, "find", "找不到的词", "text", "x")),
              false,
              null,
              1);
      assertToolCode(mixed, ToolResultCode.INVALID_ARGUMENT);
      String useB1 =
          tk.compiler.editDocument(
              docId,
              List.of(Map.of("op", "set_style", "anchor", b1, "italic", true)),
              false,
              null,
              1);
      assertThat(ToolTestSupport.parse(useB1).success())
          .as("预检拒绝不消耗快照，当前读取的 b1 应仍可直接正式写入：%s", useB1)
          .isTrue();

      // validate_document 与 doc.save 不使锚点失效
      String afterKeep = anchorToken(markdownOf(tk.compiler.readDocument(docId, null)), 'p', 0);
      assertThat(ToolTestSupport.parse(tk.compiler.validateDocument(docId)).success()).isTrue();
      tk.session.getDocument(docId).save(temp.resolve("keep.docx"));
      assertThat(
              ToolTestSupport.parse(
                      tk.compiler.editDocument(
                          docId,
                          List.of(Map.of("op", "set_style", "anchor", afterKeep, "bold", true)),
                          true,
                          null,
                          1))
                  .success())
          .isTrue();
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void a4ToolErrorCodeMatrixExclusivityAndInsertReceipts(@TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    Path file = temp.resolve("matrix.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("段落甲文字");
      doc.addParagraph("段落乙文字");
      var t = doc.addTable();
      t.addRow().addCell().text("格");
      doc.save(file);
    }
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(file.toString()));
    try {
      String md = markdownOf(tk.compiler.readDocument(docId, null));
      String p0 = anchorToken(md, 'p', 0);
      String t0 = anchorToken(md, 't', 0);
      String viewId = tk.session.sharedReferences().readSnapshot(docId).viewId();

      // 所有以下用例都是预检失败，共享当前快照且每次失败后快照保留
      assertToolCode(
          tk.compiler.editDocument(docId, List.of(Map.of("op", "delete")), false, null, 1),
          ToolResultCode.INVALID_ARGUMENT);
      assertToolCode(
          tk.compiler.editDocument(
              docId, List.of(Map.of("op", "not_an_op", "anchor", p0)), false, null, 1),
          ToolResultCode.INVALID_ARGUMENT);
      for (String bad :
          List.of("p1", "t0", "p01@" + viewId, "p1@ABCDEF0123456789", "p99@" + viewId)) {
        assertToolCode(
            tk.compiler.editDocument(
                docId, List.of(Map.of("op", "delete", "anchor", bad)), false, null, 1),
            ToolResultCode.INVALID_REF);
      }
      assertToolCode(
          tk.compiler.editDocument(
              docId, List.of(Map.of("op", "delete", "anchor", t0)), false, null, 1),
          ToolResultCode.REF_TYPE_MISMATCH);
      for (String opKind : List.of("table.set_cell", "table.add_row")) {
        Map<String, Object> op =
            opKind.equals("table.set_cell")
                ? Map.of("op", opKind, "anchor", p0, "row", 0, "col", 0, "text", "x")
                : Map.of("op", opKind, "anchor", p0, "cells", List.of("x"));
        assertToolCode(
            tk.compiler.editDocument(docId, List.of(op), false, null, 1),
            ToolResultCode.REF_TYPE_MISMATCH);
      }

      // 同段两个改文本 op 独占拒绝：含「拆」与「read_document」
      String twice =
          tk.compiler.editDocument(
              docId,
              List.of(
                  Map.of("op", "replace_text", "anchor", p0, "find", "甲", "text", "A"),
                  Map.of(
                      "op",
                      "tracked.replace",
                      "anchor",
                      p0,
                      "find",
                      "甲",
                      "text",
                      "B",
                      "author",
                      "审")),
              false,
              null,
              1);
      assertToolCode(twice, ToolResultCode.INVALID_ARGUMENT);
      assertThat(ToolTestSupport.parse(twice).message()).contains("拆").contains("read_document");

      // 无快照合法格式 token → STALE_REF：先正式写入一次无位置 op 清空快照，再用当前 viewId 拼出的合法 token
      assertThat(
              ToolTestSupport.parse(
                      tk.compiler.editDocument(
                          docId,
                          List.of(Map.of("op", "insert", "position", "end", "block", "尾")),
                          false,
                          null,
                          1))
                  .success())
          .isTrue();
      assertThat(tk.session.sharedReferences().readSnapshot(docId)).isNull();
      assertToolCode(
          tk.compiler.editDocument(
              docId, List.of(Map.of("op", "delete", "anchor", "p0@" + viewId)), false, null, 1),
          ToolResultCode.STALE_REF);

      // 无快照时位置操作报错不写入；随后重读 insert before 带位置回执、insert end 不带位置回执
      String md2 = markdownOf(tk.compiler.readDocument(docId, null));
      String anchor0 = anchorToken(md2, 'p', 0);
      List<Map<String, Object>> batch =
          List.of(
              Map.of("op", "insert", "position", "before", "anchor", anchor0, "block", "前插"),
              Map.of("op", "insert", "position", "end", "block", "后插"));
      String dry = tk.compiler.editDocument(docId, batch, true, null, 1);
      assertThat(ToolTestSupport.parse(dry).success()).isTrue();
      String exec = tk.compiler.editDocument(docId, batch, false, null, 1);
      assertThat(ToolTestSupport.parse(exec).success()).isTrue();
      JsonNode changed = MAPPER.readTree(ToolTestSupport.parse(exec).dataText()).get("changed");
      assertThat(changed).hasSize(1);
      assertThat(changed.get(0).asText()).isEqualTo(anchor0);
      assertThat(paragraphTexts(tk.session.getDocument(docId)))
          .containsExactly("前插", "段落甲文字", "段落乙文字", "尾", "后插");
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  private static ToolResultParser.Snapshot assertToolCode(String raw, ToolResultCode expected) {
    ToolResultParser.Snapshot snap = ToolTestSupport.parse(raw);
    assertThat(snap).as("应返回结构化 envelope：%s", raw).isNotNull();
    assertThat(snap.success()).as("应失败但返回成功：%s", raw).isFalse();
    assertThat(snap.code()).as("code 为 null：%s", raw).isEqualTo(expected);
    return snap;
  }

  // ---------- C3：edit_document 批注回复预检与同批冲突（工具层契约） ----------

  private static final String W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
  private static final String W14_NS = "http://schemas.microsoft.com/office/word/2010/wordml";

  @Test
  void c3ReplyViaRealReadHashIdAndReReadAndReopenXml(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("c3-tool-reply.docx");
    String rootId;
    try (Document doc = Docx.create()) {
      rootId = doc.addParagraph("条款正文需确认").addComment("审查员", "请核对金额").id();
      doc.save(file);
    }
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(file.toString()));
    try {
      String md = markdownOf(tk.compiler.readDocument(docId, null));
      java.util.regex.Matcher m =
          java.util.regex.Pattern.compile("批注 p0@[0-9a-f]{16} #(\\d+)").matcher(md);
      assertThat(m.find()).as("read_document 批注行应含 #N").isTrue();
      String hashId = "#" + m.group(1);
      assertThat(hashId).isEqualTo("#" + rootId);

      String replyRaw =
          tk.compiler.editDocument(
              docId,
              List.of(
                  Map.of(
                      "op",
                      "comment.reply",
                      "comment_id",
                      hashId,
                      "text",
                      "金额无误",
                      "author",
                      "复核员")),
              false,
              null,
              1);
      assertThat(ToolTestSupport.parse(replyRaw).success()).isTrue();

      // 重读可见回复行「回复#父id」与正文锚点新 viewId
      String md2 = markdownOf(tk.compiler.readDocument(docId, null));
      assertThat(md2).contains("回复#" + rootId).contains("金额无误").contains("<!-- p0@");

      // save + reopen 核对 XML 层级与线程
      Path out = temp.resolve("c3-tool-reply-saved.docx");
      assertThat(ToolTestSupport.parse(tk.session.saveDocx(docId, out.toString())).success())
          .isTrue();
      try (Document reopened = Docx.open(out)) {
        assertThat(reopened.comments().list()).hasSize(2);
        String replyId = null;
        for (var c : reopened.comments().list()) {
          if (rootId.equals(c.parentId().orElse(null))) {
            replyId = c.id();
            assertThat(c.author()).isEqualTo("复核员");
            assertThat(c.text()).isEqualTo("金额无误");
          }
        }
        assertThat(replyId).isNotNull();
        assertCleanToolReplyDom(out, rootId, replyId);
      }
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void c3ToolReplyAndReplaceTextBothOrdersSucceed(@TempDir Path temp) throws Exception {
    for (boolean replyFirst : new boolean[] {true, false}) {
      Path file = temp.resolve("c3-tool-mix-" + replyFirst + ".docx");
      String rootId;
      try (Document doc = Docx.create()) {
        rootId = doc.addParagraph("正文内容待修订").addComment("审", "意见").id();
        doc.save(file);
      }
      DocxToolkit tk = new DocxToolkit();
      String docId = ToolTestSupport.extractDocId(tk.session.openDocx(file.toString()));
      try {
        String md = markdownOf(tk.compiler.readDocument(docId, null));
        String p0 = anchorToken(md, 'p', 0);
        Map<String, Object> rep =
            Map.of("op", "replace_text", "anchor", p0, "find", "正文内容", "text", "新正文");
        Map<String, Object> reply =
            Map.of("op", "comment.reply", "comment_id", "#" + rootId, "text", "同意", "author", "甲");
        String raw =
            tk.compiler.editDocument(
                docId, replyFirst ? List.of(reply, rep) : List.of(rep, reply), false, null, 1);
        assertThat(ToolTestSupport.parse(raw).success()).isTrue();
        JsonNode data = MAPPER.readTree(ToolTestSupport.parse(raw).dataText());
        List<String> changedList = new ArrayList<>();
        for (JsonNode n : data.get("changed")) {
          changedList.add(n.asText());
        }
        assertThat(changedList).contains(p0).contains("comment#" + rootId);

        Path out = temp.resolve("c3-tool-mix-out-" + replyFirst + ".docx");
        assertThat(ToolTestSupport.parse(tk.session.saveDocx(docId, out.toString())).success())
            .isTrue();
        try (Document reopened = Docx.open(out)) {
          assertThat(reopened.paragraph(0).text()).isEqualTo("新正文待修订");
          String replyId = null;
          for (var c : reopened.comments().list()) {
            if (rootId.equals(c.parentId().orElse(null))) {
              replyId = c.id();
            }
          }
          assertThat(replyId).isNotNull();
          assertCleanToolReplyDom(out, rootId, replyId);
        }
      } finally {
        tk.session.closeDocx(docId);
      }
    }
  }

  @Test
  void c3ToolBrokenParentAnchorRejectedWithoutParaIdOrPartCreation(@TempDir Path temp)
      throws Exception {
    Path file = temp.resolve("c3-broken-tool.docx");
    String rootId;
    try (Document doc = Docx.create()) {
      rootId = doc.addParagraph("损坏锚点宿主段").addComment("审查员", "原始意见").id();
      doc.save(file);
    }
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(file.toString()));
    try {
      Document live = tk.session.getDocument(docId);
      org.w3c.dom.Element pDom =
          (org.w3c.dom.Element) live.paragraph(0).raw().getCTP().getDomNode();
      pDom.removeAttributeNS(W14_NS, "paraId");
      org.w3c.dom.Element start = findToolDom(live, "commentRangeStart", rootId);
      start.getParentNode().removeChild(start);

      // 读视图仍可容错读到批注行，建立读取快照
      markdownOf(tk.compiler.readDocument(docId, null));
      String bodyBefore = live.raw().getDocument().getBody().xmlText();
      List<String> partsBefore = toolPartsAndRels(live);
      assertThat(partsBefore.stream().noneMatch(s -> s.contains("commentsExtended.xml"))).isTrue();

      for (boolean dryRun : new boolean[] {true, false}) {
        String raw =
            tk.compiler.editDocument(
                docId,
                List.of(
                    Map.of(
                        "op", "comment.reply", "comment_id", rootId, "text", "回复", "author", "甲")),
                dryRun,
                null,
                1);
        ToolResultParser.Snapshot snap = assertToolCode(raw, ToolResultCode.INVALID_ARGUMENT);
        assertThat(snap.message())
            .contains("op[0]")
            .contains("#" + rootId)
            .contains("文档未被修改")
            .contains("read_document");
      }

      assertThat(live.raw().getDocument().getBody().xmlText()).isEqualTo(bodyBefore);
      assertThat(toolPartsAndRels(live)).isEqualTo(partsBefore);
      assertThat(pDom.getAttributeNS(W14_NS, "paraId")).isEmpty();
      assertThat(live.comments().list()).hasSize(1);
      assertThat(live.comments().get(rootId).text()).isEqualTo("原始意见");
      // 预检拒绝保留读取快照
      assertThat(tk.session.sharedReferences().readSnapshot(docId)).isNotNull();
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void c3ToolDeleteReplyAndTableConflictBothOrdersAndKeepUnsavedEdit(@TempDir Path temp)
      throws Exception {
    Path file = temp.resolve("c3-conflict-tool.docx");
    String rootBody;
    String rootCell;
    try (Document doc = Docx.create()) {
      doc.addParagraph("普通段零");
      rootBody = doc.addParagraph("乙段带批注").addComment("审", "乙批注").id();
      var cell = doc.addTable().addRow().addCell().text("原格文本");
      rootCell = cell.paragraph(0).addComment("审", "格批注").id();
      doc.save(file);
    }
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(file.toString()));
    try {
      Document live = tk.session.getDocument(docId);
      // 预先内存修改未落盘
      live.paragraph(0).runs().get(0).text("工具调用前未保存改动");
      List<String> partsBefore = toolPartsAndRels(live);

      String md = markdownOf(tk.compiler.readDocument(docId, null));
      String p1 = anchorToken(md, 'p', 1);
      String t0 = anchorToken(md, 't', 0);

      for (boolean replyFirst : new boolean[] {true, false}) {
        Map<String, Object> del = Map.of("op", "delete", "anchor", p1);
        Map<String, Object> rep =
            Map.of("op", "comment.reply", "comment_id", "#" + rootBody, "text", "回", "author", "甲");
        for (boolean dryRun : new boolean[] {true, false}) {
          String raw =
              tk.compiler.editDocument(
                  docId, replyFirst ? List.of(rep, del) : List.of(del, rep), dryRun, null, 1);
          ToolResultParser.Snapshot s = assertToolCode(raw, ToolResultCode.INVALID_ARGUMENT);
          assertThat(s.message())
              .contains("op[0]")
              .contains("op[1]")
              .contains("#" + rootBody)
              .contains("文档未被修改")
              .contains("read_document");
        }
      }

      for (String cellText : new String[] {"改格纯文本", "**改格粗体**"}) {
        for (boolean replyFirst : new boolean[] {true, false}) {
          Map<String, Object> setCell =
              Map.of("op", "table.set_cell", "anchor", t0, "row", 0, "col", 0, "text", cellText);
          Map<String, Object> rep =
              Map.of("op", "comment.reply", "comment_id", rootCell, "text", "回格", "author", "乙");
          String raw =
              tk.compiler.editDocument(
                  docId,
                  replyFirst ? List.of(rep, setCell) : List.of(setCell, rep),
                  false,
                  null,
                  1);
          ToolResultParser.Snapshot s = assertToolCode(raw, ToolResultCode.INVALID_ARGUMENT);
          assertThat(s.message())
              .contains("op[0]")
              .contains("op[1]")
              .contains("#" + rootCell)
              .contains("文档未被修改");
        }
      }

      assertThat(live.paragraph(0).text()).isEqualTo("工具调用前未保存改动");
      assertThat(live.paragraph(1).text()).isEqualTo("乙段带批注");
      assertThat(live.tables().get(0).row(0).cell(0).text()).isEqualTo("原格文本");
      assertThat(live.comments().list()).hasSize(2);
      assertThat(toolPartsAndRels(live)).isEqualTo(partsBefore);

      // 允许对照：delete 普通段（重读后新锚点）+ comment.reply 其他段批注 → 成功
      String mdFresh = markdownOf(tk.compiler.readDocument(docId, null));
      String p0 = anchorToken(mdFresh, 'p', 0);
      String okAllowed =
          tk.compiler.editDocument(
              docId,
              List.of(
                  Map.of("op", "delete", "anchor", p0),
                  Map.of(
                      "op",
                      "comment.reply",
                      "comment_id",
                      rootBody,
                      "text",
                      "允许回复",
                      "author",
                      "甲")),
              false,
              null,
              1);
      assertThat(ToolTestSupport.parse(okAllowed).success()).as("允许对照应成功：%s", okAllowed).isTrue();
      assertThat(live.paragraphs()).hasSize(1);
      assertThat(live.paragraph(0).text()).isEqualTo("乙段带批注");
      assertThat(live.comments().list()).hasSize(3);
      assertThat(
              live.comments().list().stream()
                  .anyMatch(
                      c ->
                          "允许回复".equals(c.text())
                              && c.parentId().filter(rootBody::equals).isPresent()))
          .isTrue();
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  // ==================== 第三期批次恢复复现（A0：R1–R3 目标契约） ====================

  @Test
  void r1EditExecutionFailureRollsBackBatchAndKeepsPriorSuccessfulEdit() throws Exception {
    DocxToolkit tk = new DocxToolkit();
    Map<String, Document> sessions = tk.session.sharedSessions();
    Map<String, Long> generations = tk.session.sharedGenerations();
    ReferenceContext ref = tk.session.sharedReferences();
    String docId = "doc-r1";

    ArmedInsertDocument poi = new ArmedInsertDocument();
    Document initial = new Document(poi);
    while (!initial.paragraphs().isEmpty()) {
      initial.removeParagraph(0);
    }
    initial.addParagraph("初稿");
    sessions.put(docId, initial);
    generations.put(docId, 1L);

    try {
      // 批次甲正式成功但不落盘：会话里是“初稿、批次甲”，代次仍为 1。
      String first =
          tk.compiler.editDocument(
              docId,
              List.of(Map.of("op", "insert", "position", "end", "block", "批次甲")),
              false,
              null,
              1);
      ToolResultParser.Snapshot firstParsed = ToolResultParser.parse(first);
      assertThat(firstParsed).isNotNull();
      assertThat(firstParsed.success()).isTrue();
      assertThat(generations.get(docId)).isEqualTo(1L);

      // 批次乙执行前有一次有效读取快照，用于验证失败恢复后旧读取快照失效。
      tk.compiler.readDocument(docId, null);
      ReadSnapshot snapshotBeforeFailure = ref.readSnapshot(docId);
      assertThat(snapshotBeforeFailure).isNotNull();

      // 武装子类：批次乙第一条 op 建段成功，第二条 op 在 super.createParagraph() 已建出空段后中断。
      poi.armSecondCreateFailure();
      List<Map<String, Object>> batchB =
          List.of(
              Map.of("op", "insert", "position", "end", "block", "批次乙"),
              Map.of("op", "insert", "position", "end", "block", "第二条末尾段"));
      String raw = tk.compiler.editDocument(docId, batchB, false, null, 1);

      ToolResultParser.Snapshot parsed = ToolResultParser.parse(raw);
      assertThat(parsed).isNotNull();
      assertThat(parsed.success()).isFalse();
      assertThat(parsed.code()).isEqualTo(ToolResultCode.BATCH_ROLLED_BACK);
      assertThat(parsed.message()).contains("read_document").doesNotContain("可能部分修改");
      assertThat(parsed.dataText()).isNotNull();
      JsonNode data = MAPPER.readTree(parsed.dataText());
      assertThat(data.get("writeApplied").asBoolean()).isFalse();
      assertThat(data.get("generation").asLong()).isEqualTo(2L);
      assertThat(data.get("opIndex").asInt()).isEqualTo(1);
      assertThat(data.get("phase").asText()).isEqualTo("execute");

      // 必须经会话重新取当前文档，不查已被替换的旧 Document 变量。
      Document current = tk.session.getDocument(docId);
      assertThat(current).isNotNull();
      assertThat(textsOf(current)).containsExactly("初稿", "批次甲");
      assertThat(generations.get(docId)).isEqualTo(2L);
      assertThat(ref.readSnapshot(docId)).isNull();
    } finally {
      Document current = sessions.get(docId);
      if (current != null) {
        current.close();
      }
    }
  }

  @Test
  void r2BlankAuthorRejectedInDryRunAndExecuteKeepingSnapshot() throws Exception {
    DocxToolkit tk = new DocxToolkit();
    Map<String, Document> sessions = tk.session.sharedSessions();
    Map<String, Long> generations = tk.session.sharedGenerations();
    ReferenceContext ref = tk.session.sharedReferences();
    String docId = "doc-r2";

    try (Document seedDoc = Docx.create()) {
      seedDoc.addParagraph("初稿");
      sessions.put(docId, seedDoc);
      generations.put(docId, 1L);

      String readRaw = tk.compiler.readDocument(docId, null);
      ReadSnapshot snapshotBefore = ref.readSnapshot(docId);
      assertThat(snapshotBefore).isNotNull();
      String markdown =
          MAPPER.readTree(ToolResultParser.parse(readRaw).dataText()).get("markdown").asText();
      ReadSnapshot latestSnapshot = snapshotBefore;
      var matcher = Pattern.compile("p[0-9]+@[0-9a-f]{16}").matcher(markdown);
      assertThat(matcher.find()).isTrue();
      String token = matcher.group();

      for (String badAuthor : List.of("\u3000", " ", "\t")) {
        Map<String, Object> insertYi = Map.of("op", "insert", "position", "end", "block", "乙");
        List<Map<String, Object>> commentBatch =
            List.of(
                insertYi,
                Map.of("op", "comment.add", "anchor", token, "text", "批注内容", "author", badAuthor));
        List<Map<String, Object>> trackedBatch =
            List.of(
                insertYi,
                Map.of(
                    "op", "tracked.replace",
                    "anchor", token,
                    "find", "初",
                    "text", "终",
                    "author", badAuthor));

        for (List<Map<String, Object>> batch : List.of(commentBatch, trackedBatch)) {
          for (boolean dryRun : List.of(true, false)) {
            String raw = tk.compiler.editDocument(docId, batch, dryRun, null, 1);
            ToolResultParser.Snapshot parsed = ToolResultParser.parse(raw);
            assertThat(parsed).isNotNull();
            assertThat(parsed.success())
                .as("dryRun=%s author=%s", dryRun, escapeForLabel(badAuthor))
                .isFalse();
            assertThat(parsed.code())
                .as("dryRun=%s author=%s", dryRun, escapeForLabel(badAuthor))
                .isEqualTo(ToolResultCode.INVALID_ARGUMENT);
            assertThat(generations.get(docId)).isEqualTo(1L);
            assertThat(ref.readSnapshot(docId)).isSameAs(latestSnapshot);
            assertThat(textsOf(tk.session.getDocument(docId))).containsExactly("初稿");
          }
        }
      }

      // 有效读取未被预检拒绝消耗：同一 token 可直接做合法正式写入。
      String valid =
          tk.compiler.editDocument(
              docId,
              List.of(
                  Map.of(
                      "op", "comment.add",
                      "anchor", token,
                      "text", "合法批注",
                      "author", "审阅员")),
              false,
              null,
              1);
      assertThat(ToolResultParser.parse(valid).success()).isTrue();
    } finally {
      sessions.remove(docId);
    }
  }

  @Test
  void deferredRowInvalidatesReadWithoutWritingAndCanBeRetried(@TempDir Path temp)
      throws Exception {
    Path path = temp.resolve("报价.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("报价");
      doc.addTable().row(r -> r.cell("{{#items}}{{name}}").cell("{{qty}}"));
      doc.save(path);
    }
    DocxToolkit tk = new DocxToolkit();
    String id = ToolTestSupport.extractDocId(tk.session.openDocx(path.toString()));
    try {
      tk.compiler.readDocument(id, null);
      assertThat(tk.session.sharedReferences().readSnapshot(id)).isNotNull();
      ToolResultParser.Snapshot deferred =
          ToolTestSupport.parse(
              tk.compiler.fillTemplate(id, Map.of("items", "待确认", "name", "外层"), 1));
      assertThat(deferred.success()).isTrue();
      assertThat(deferred.message())
          .contains("items", "表格[0]行[0]", "不是列表", "重新 fill_template")
          .doesNotContain("待确认", "外层");
      JsonNode data = MAPPER.readTree(deferred.dataText());
      assertThat(data.get("writeApplied").asBoolean()).isFalse();
      assertThat(data.get("warnings").get(0).asText()).contains("items");
      assertThat(tk.session.compilerWriteCount(id)).isZero();
      assertThat(tk.session.sharedReferences().readSnapshot(id)).isNull();
      assertThat(tk.session.getDocument(id).tables().get(0).row(0).cell(0).text())
          .isEqualTo("{{#items}}{{name}}");

      Map<String, Object> complete =
          Map.of("items", List.of(Map.of("name", "甲", "qty", 1), Map.of("name", "乙", "qty", 2)));
      ToolResultParser.Snapshot retry =
          ToolTestSupport.parse(tk.compiler.fillTemplate(id, complete, 1));
      assertThat(retry.success()).isTrue();
      assertThat(MAPPER.readTree(retry.dataText()).get("rowsExpanded").asInt()).isEqualTo(2);
      assertThat(tk.session.compilerWriteCount(id)).isOne();
      assertThat(tk.session.getDocument(id).tables().get(0).row(1).cell(0).text()).isEqualTo("乙");
      assertThat(ToolTestSupport.parse(tk.compiler.fillTemplate(id, complete, 1)).success())
          .isTrue();
      assertThat(tk.session.compilerWriteCount(id)).isOne();
    } finally {
      tk.session.closeDocx(id);
    }
  }

  @Test
  void laterRowFailureRemovesCopiesButKeepsPreviousBatch(@TempDir Path temp) throws Exception {
    Path path = temp.resolve("多行.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("{{title}}");
      doc.addTable().row(r -> r.cell("{{#first}}{{.}}")).row(r -> r.cell("{{#last}}{{.}}"));
      doc.save(path);
    }
    DocxToolkit tk = new DocxToolkit();
    String id = ToolTestSupport.extractDocId(tk.session.openDocx(path.toString()));
    try {
      ToolResultParser.Snapshot prior =
          ToolTestSupport.parse(tk.compiler.fillTemplate(id, Map.of("title", "报价"), 1));
      assertThat(prior.success()).isTrue();
      assertThat(prior.message()).contains("first", "重新 fill_template");
      assertThat(tk.session.compilerWriteCount(id)).isOne();
      tk.compiler.readDocument(id, null);
      Document before = tk.session.getDocument(id);
      Object failure =
          new Object() {
            @Override
            public String toString() {
              assertThat(before.tables().get(0).rows()).hasSize(3);
              assertThat(before.tables().get(0).row(1).cell(0).text()).isEqualTo("乙");
              throw new IllegalStateException("第二条模板行求值失败");
            }
          };
      ToolResultParser.Snapshot rollback =
          ToolTestSupport.parse(
              tk.compiler.fillTemplate(
                  id, Map.of("first", List.of("甲", "乙"), "last", List.of(failure)), 1));
      assertThat(rollback.code()).isEqualTo(ToolResultCode.BATCH_ROLLED_BACK);
      JsonNode data = MAPPER.readTree(rollback.dataText());
      assertThat(data.get("generation").asLong()).isEqualTo(2);
      assertThat(data.get("writeApplied").asBoolean()).isFalse();
      assertThat(tk.session.compilerWriteCount(id)).isOne();
      assertThat(tk.session.sharedReferences().readSnapshot(id)).isNull();
      Document restored = tk.session.getDocument(id);
      assertThat(restored).isNotSameAs(before);
      assertThat(textsOf(restored)).containsExactly("报价");
      assertThat(restored.tables().get(0).rows())
          .extracting(row -> row.cell(0).text())
          .containsExactly("{{#first}}{{.}}", "{{#last}}{{.}}");
    } finally {
      tk.session.closeDocx(id);
    }
  }

  @Test
  void r3FillTemplateFailureRollsBackPartialWrites() throws Exception {
    DocxToolkit tk = new DocxToolkit();
    Map<String, Document> sessions = tk.session.sharedSessions();
    Map<String, Long> generations = tk.session.sharedGenerations();
    String docId = "doc-r3";

    Document doc = Docx.create();
    while (!doc.paragraphs().isEmpty()) {
      doc.removeParagraph(0);
    }
    doc.addParagraph("前文保留");
    doc.addParagraph("{{first}}");
    doc.addParagraph("{{last}}");
    sessions.put(docId, doc);
    generations.put(docId, 1L);

    try {
      Object failingValue =
          new Object() {
            @Override
            public String toString() {
              throw new IllegalStateException("模拟模板值求值异常");
            }
          };
      Map<String, Object> data = new LinkedHashMap<>();
      data.put("first", "已改");
      data.put("last", failingValue);

      String raw = tk.compiler.fillTemplate(docId, data, 1);
      ToolResultParser.Snapshot parsed = ToolResultParser.parse(raw);
      assertThat(parsed).isNotNull();
      assertThat(parsed.success()).isFalse();
      assertThat(parsed.code()).isEqualTo(ToolResultCode.BATCH_ROLLED_BACK);
      assertThat(parsed.dataText()).isNotNull();
      JsonNode resultData = MAPPER.readTree(parsed.dataText());
      assertThat(resultData.get("writeApplied").asBoolean()).isFalse();
      assertThat(resultData.get("generation").asLong()).isEqualTo(2L);
      assertThat(resultData.get("phase").asText()).isEqualTo("fill");
      assertThat(resultData.has("opIndex")).isFalse();
      assertThat(parsed.message()).doesNotContain("可能部分修改");
      assertThat(generations.get(docId)).isEqualTo(2L);

      Document current = tk.session.getDocument(docId);
      assertThat(textsOf(current)).containsExactly("前文保留", "{{first}}", "{{last}}");
    } finally {
      Document current = sessions.remove(docId);
      if (current != null) {
        current.close();
      }
    }
  }

  private static List<String> textsOf(Document doc) {
    List<String> out = new ArrayList<>();
    for (io.github.nondirectional.docx.core.api.text.Paragraph p : doc.paragraphs()) {
      out.add(p.text());
    }
    return out;
  }

  private static String escapeForLabel(String s) {
    return s.replace("\u3000", "<U+3000>").replace("\t", "<TAB>");
  }

  /** 测试专用 POI 子类：武装后第 2 次 createParagraph 在 super 已建出空段后抛异常。 */
  private static final class ArmedInsertDocument extends XWPFDocument {
    private boolean armed;
    private int createsSinceArmed;

    void armSecondCreateFailure() {
      this.armed = true;
      this.createsSinceArmed = 0;
    }

    @Override
    public XWPFParagraph createParagraph() {
      XWPFParagraph created = super.createParagraph();
      if (armed) {
        createsSinceArmed++;
        if (createsSinceArmed == 2) {
          throw new IllegalStateException("第二条执行中止（测试注入）");
        }
      }
      return created;
    }
  }

  private static void assertCleanToolReplyDom(Path docx, String... ids) throws Exception {
    org.w3c.dom.Element docRoot = readToolZipXml(docx, "word/document.xml");
    org.w3c.dom.Element commentsRoot = readToolZipXml(docx, "word/comments.xml");
    for (String id : ids) {
      List<org.w3c.dom.Element> starts = collectToolDom(docRoot, "commentRangeStart", id);
      List<org.w3c.dom.Element> ends = collectToolDom(docRoot, "commentRangeEnd", id);
      List<org.w3c.dom.Element> refs = collectToolDom(docRoot, "commentReference", id);
      assertThat(starts).hasSize(1);
      assertThat(ends).hasSize(1);
      assertThat(refs).hasSize(1);
      assertThat(collectToolDom(commentsRoot, "comment", id)).hasSize(1);
      org.w3c.dom.Node p = starts.get(0).getParentNode();
      assertThat(p.getNamespaceURI()).isEqualTo(W_NS);
      assertThat(p.getLocalName()).isEqualTo("p");
      assertThat(ends.get(0).getParentNode()).isSameAs(p);
      org.w3c.dom.Node refRun = refs.get(0).getParentNode();
      assertThat(refRun.getLocalName()).isEqualTo("r");
      assertThat(refRun.getNamespaceURI()).isEqualTo(W_NS);
      assertThat(refRun.getParentNode()).isSameAs(p);
      assertThat(hasElementChild(starts.get(0))).isFalse();
      assertThat(hasElementChild(ends.get(0))).isFalse();
      // 引用 run 内不得有 w:t 或嵌套 w:r
      for (org.w3c.dom.Node child = refRun.getFirstChild();
          child != null;
          child = child.getNextSibling()) {
        if (child instanceof org.w3c.dom.Element) {
          String ln = child.getLocalName();
          assertThat(ln.equals("rPr") || ln.equals("commentReference"))
              .as("引用 run 子元素只允许 rPr/commentReference，实际 %s", ln)
              .isTrue();
        }
      }
    }
  }

  private static boolean hasElementChild(org.w3c.dom.Node node) {
    for (org.w3c.dom.Node c = node.getFirstChild(); c != null; c = c.getNextSibling()) {
      if (c instanceof org.w3c.dom.Element) {
        return true;
      }
    }
    return false;
  }

  private static org.w3c.dom.Element readToolZipXml(Path file, String entry) throws Exception {
    try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(file.toFile())) {
      javax.xml.parsers.DocumentBuilderFactory f =
          javax.xml.parsers.DocumentBuilderFactory.newInstance();
      f.setNamespaceAware(true);
      try (java.io.InputStream in = zf.getInputStream(zf.getEntry(entry))) {
        return f.newDocumentBuilder().parse(in).getDocumentElement();
      }
    }
  }

  private static List<org.w3c.dom.Element> collectToolDom(
      org.w3c.dom.Node node, String local, String id) {
    List<org.w3c.dom.Element> out = new ArrayList<>();
    if (node.getNamespaceURI() != null
        && W_NS.equals(node.getNamespaceURI())
        && local.equals(node.getLocalName())
        && (id == null || id.equals(((org.w3c.dom.Element) node).getAttributeNS(W_NS, "id")))) {
      out.add((org.w3c.dom.Element) node);
    }
    org.w3c.dom.NodeList nl = node.getChildNodes();
    for (int i = 0; i < nl.getLength(); i++) {
      out.addAll(collectToolDom(nl.item(i), local, id));
    }
    return out;
  }

  private static org.w3c.dom.Element findToolDom(Document doc, String local, String id) {
    List<org.w3c.dom.Element> all = collectToolDom(doc.raw().getDocument().getDomNode(), local, id);
    assertThat(all).hasSize(1);
    return all.get(0);
  }

  private static List<String> toolPartsAndRels(Document doc) {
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

  private static String seed(Path temp) throws Exception {
    java.nio.file.Path file = temp.resolve("seed.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("旧内容");
      doc.save(file);
    }
    return file.toString();
  }
}
