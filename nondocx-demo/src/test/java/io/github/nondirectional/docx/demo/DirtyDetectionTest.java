package io.github.nondirectional.docx.demo;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.non.chain.agent.AfterResult;
import com.non.chain.agent.BeforeResult;
import com.non.chain.agent.ToolCallContext;
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.toolkit.DocxToolkit;
import io.github.nondirectional.docx.toolkit.result.ToolResult;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import io.github.nondirectional.docx.toolkit.result.ToolResultRenderer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证单 Agent 的 dirty 检测与结果瘦身（α/β 污染治理）。
 *
 * <p>覆盖 {@link AgentBridge#isReadonly}（决定是否置 dirty）、{@link AgentBridge#slimWriteResult}（写工具瘦身）、
 * {@link AgentBridge#summarizeReview}（复审结论摘要 + note 隔离的 LLM 可见部分）。
 */
class DirtyDetectionTest {

  // ---- isReadonly：dirty 检测的根 ----

  @Test
  void readonlyPrefixesAreNotDirty() {
    assertTrue(AgentBridge.isReadonly("view_stats"));
    assertTrue(AgentBridge.isReadonly("view_text"));
    assertTrue(AgentBridge.isReadonly("read_paragraph"));
    assertTrue(AgentBridge.isReadonly("get_document_overview"));
    assertTrue(AgentBridge.isReadonly("list_tracked_changes"));
    assertTrue(AgentBridge.isReadonly("search_text"));
    assertTrue(AgentBridge.isReadonly("check_quality"));
    assertTrue(AgentBridge.isReadonly("review_intent"));
    assertTrue(AgentBridge.isReadonly("current_document"));
    assertTrue(AgentBridge.isReadonly("describe_capabilities"));
    assertTrue(AgentBridge.isReadonly("get_subagent_result"));
    assertTrue(AgentBridge.isReadonly("steer_subagent"));
  }

  @Test
  void writeToolsAreDirty() {
    assertFalse(AgentBridge.isReadonly("insert_paragraph"));
    assertFalse(AgentBridge.isReadonly("replace_run_text"));
    assertFalse(AgentBridge.isReadonly("create_table"));
    assertFalse(AgentBridge.isReadonly("update_paragraph_alignment"));
    assertFalse(AgentBridge.isReadonly("insert_tracked_run"));
    assertFalse(AgentBridge.isReadonly("apply_tracked_changes"));
    assertFalse(AgentBridge.isReadonly("delete_run_tracked"));
  }

  /** 安全默认：未知工具视为写（漏标 dirty 会丢编辑；多标只是浪费一次 flush）。 */
  @Test
  void unknownToolDefaultsToWrite() {
    assertFalse(AgentBridge.isReadonly("some_future_write_tool"));
    assertFalse(AgentBridge.isReadonly(null));
    assertFalse(AgentBridge.isReadonly(""));
  }

  // ---- slimWriteResult：α 瘦身 ----

  @Test
  void slimWriteResultKeepsStatusDropsData() {
    String bulky =
        ToolResultRenderer.render(
            ToolResult.ok(
                "{\"body_index\":0,\"text\":\"很长很长的段落内容...\",\"heading_level\":\"H1\"}", "已插入"));
    String slim = AgentBridge.slimWriteResult("insert_paragraph", bulky);
    assertTrue(slim.startsWith("✓ insert_paragraph"), "应保留成败与工具名: " + slim);
    assertFalse(slim.contains("很长很长的段落内容"), "不应回显 data 全文: " + slim);
  }

  @Test
  void slimWriteResultHandlesFailure() {
    String fail =
        ToolResultRenderer.render(ToolResult.fail(ToolResultCode.INVALID_ARGUMENT, "索引越界"));
    String slim = AgentBridge.slimWriteResult("insert_paragraph", fail);
    assertTrue(slim.startsWith("✗ insert_paragraph"));
    assertTrue(slim.contains("索引越界"), "失败应保留原因: " + slim);
  }

  // ---- summarizeReview：β 摘要（复审结论原文 note 隔离的 LLM 可见部分） ----

  /** 复审 SubAgent 输出形如 {@code <verdict>达成</verdict><diff>...</diff>}，summarizeReview 解析三态。 */
  private static String reviewText(String verdict, String diff) {
    return "<verdict>" + verdict + "</verdict>\n<diff>\n" + diff + "\n</diff>";
  }

  @Test
  void summarizeReviewAchieved() {
    String summary = AgentBridge.summarizeReview(reviewText("达成", "- 已完成: 标题居中\n- 缺失/偏差: 无"));
    assertTrue(summary.contains("✓"), "达成应有 ✓: " + summary);
    assertTrue(summary.contains("达成"), summary);
    assertTrue(summary.contains("已存档"), "应提示原文已 note 存档: " + summary);
  }

  @Test
  void summarizeReviewPartialAndUnmet() {
    String partial = AgentBridge.summarizeReview(reviewText("部分达成", "- 已完成: 标题\n- 缺失/偏差: 副标题遗漏"));
    assertTrue(partial.contains("⚠"), "部分达成应有 ⚠: " + partial);
    assertTrue(partial.contains("副标题遗漏"), "差异应进摘要: " + partial);

    String unmet = AgentBridge.summarizeReview(reviewText("未达成", "- 已完成: 无\n- 缺失/偏差: 全部未做"));
    assertTrue(unmet.contains("✗"), "未达成应有 ✗: " + unmet);
  }

  @Test
  void summarizeReviewTruncatesLongDiff() {
    String longDiff = "- 缺失/偏差: " + "很长".repeat(200);
    String summary = AgentBridge.summarizeReview(reviewText("部分达成", longDiff));
    assertTrue(summary.length() < 320, "摘要应远短于原文: " + summary.length());
    assertTrue(summary.contains("…"), "超长 diff 应截断: " + summary);
  }

  @Test
  void summarizeReviewHandlesUnparseable() {
    assertEquals("复审无结论", AgentBridge.summarizeReview(""));
    assertTrue(AgentBridge.summarizeReview("乱码无标签").contains("无法解析"));
  }

  // ---- E0 回归锁：纯预演轮不得保存（旧 dirty 规则下曾按预期失败，E1 后必须全绿） ----

  /**
   * 纯 {@code edit_document} 预演（{@code dry_run=true}）成功后必须为 0 次保存、key 不变、无 {@code doc_changed}、状态
   * {@code noop}。
   *
   * <p>回执由真实 {@link DocxToolkit#compiler} 与临时 DOCX 生成，经生产 {@link AgentBridge#afterToolCall} 记录，再进入与
   * {@code AgentEvent.Complete} 共用的 {@link TurnState#complete}。
   */
  @Test
  void dryRunTurnShouldNotSaveOrRefreshPreview(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("初稿");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    AgentBridge bridge = new AgentBridge(toolkit, file);
    String turnId = "turn-e0-dry-run";
    bridge.beginTurn(turnId);
    String docId = bridge.currentDocId();
    String anchor = firstParagraphAnchor(toolkit, docId);
    List<Map<String, Object>> ops =
        List.of(Map.of("op", "replace_text", "anchor", anchor, "find", "初稿", "text", "预演稿"));

    String receipt = toolkit.compiler.editDocument(docId, ops, true, null, null);
    ToolResultParser.Snapshot parsed = ToolResultParser.parse(receipt);
    assertNotNull(parsed, "编译器回执应为结构化结果: " + receipt);
    assertTrue(parsed.success(), "dry_run 预演应成功: " + parsed.message());

    bridge.afterToolCall(
        new ToolCallContext("call-dry-run", "edit_document", "{}", null, receipt, false));

    DocSession session = new DocSession(file, "current.docx");
    String initialKey = session.currentKey();
    AtomicInteger saveCalls = new AtomicInteger();
    List<Map<String, Object>> events = new ArrayList<>();

    TurnState.Callbacks cb = bridge.buildTurnCallbacks(session, events::add);
    cb.saver =
        cancelled -> {
          saveCalls.incrementAndGet();
          return bridge.documentTools().saveCurrentDocument(cancelled);
        };
    cb.keyBumper = session::bumpKey;
    TurnState.Result result = bridge.turnState().complete(turnId, cb);

    long docChangedCount = events.stream().filter(e -> "doc_changed".equals(e.get("type"))).count();
    List<Map<String, Object>> outcomes =
        events.stream()
            .filter(e -> "edit_outcome".equals(e.get("type")))
            .collect(Collectors.toList());
    assertAll(
        "第三期期望纯预演轮 noop（0 次保存、key 不变、无 doc_changed）",
        () ->
            assertEquals(0, saveCalls.get(), "保存器调用次数（result.saveCalls=" + result.saveCalls + "）"),
        () -> assertEquals(initialKey, session.currentKey(), "OnlyOffice key 不应刷新"),
        () -> assertEquals(0L, docChangedCount, "doc_changed 事件次数"),
        () -> assertEquals("noop", result.status, "edit_outcome.status"),
        () -> assertEquals(1, outcomes.size(), "edit_outcome 帧数量"),
        () -> assertEquals("noop", outcomes.get(0).get("status"), "edit_outcome 帧 status"),
        () -> assertEquals(Boolean.FALSE, outcomes.get(0).get("changed"), "edit_outcome 帧 changed"),
        () -> assertEquals("none", outcomes.get(0).get("writeIssue"), "edit_outcome 帧 writeIssue"));
    assertTrue(bridge.turnState().isFinalized(turnId));
    toolkit.session.closeDocx(docId);
  }

  @Test
  void compilerWriteToolsRemainNonReadonlyAndCancelledBlocksThem() {
    for (String tool : List.of("edit_document", "create_document", "fill_template")) {
      assertFalse(AgentBridge.isReadonly(tool), tool + " 仍归非只读集合");
      assertTrue(AgentBridge.COMPILER_WRITE_TOOLS.contains(tool));
    }
    assertEquals(3, AgentBridge.COMPILER_WRITE_TOOLS.size());

    AgentBridge bridge = new AgentBridge(null, "ignored.docx");
    assertFalse(bridge.beforeToolCall(callCtx("edit_document")).blocked(), "未取消时写工具放行");
    bridge.cancel();
    for (String writeTool :
        List.of(
            "edit_document",
            "create_document",
            "fill_template",
            "insert_paragraph",
            "unknown_future_write")) {
      BeforeResult before = bridge.beforeToolCall(callCtx(writeTool));
      assertTrue(before.blocked(), "取消后应 block 写工具: " + writeTool);
      assertTrue(before.reason().contains("取消"));
    }
    for (String readTool :
        List.of(
            "current_document",
            "read_document",
            "view_stats",
            "validate_document",
            "render_preview",
            "review_intent",
            "get_subagent_result",
            "steer_subagent")) {
      assertFalse(bridge.beforeToolCall(callCtx(readTool)).blocked(), "取消后只读工具仍放行: " + readTool);
    }
  }

  @Test
  void slimWriteResultPassesBatchRolledBackGuidanceWithoutData() {
    String raw =
        ToolResultRenderer.render(
            ToolResult.fail(
                    ToolResultCode.BATCH_ROLLED_BACK,
                    "op[1] 执行失败，本批已撤销，之前成功的修改仍在会话中。请重新 read_document 后再编辑。")
                .mapData(Map.of("writeApplied", false, "generation", 2, "opIndex", 1)));
    String slim = AgentBridge.slimWriteResult("edit_document", raw);
    assertTrue(slim.startsWith("✗ edit_document"), slim);
    assertTrue(slim.contains("本批已撤销"), slim);
    assertTrue(slim.contains("请重新 read_document"), "恢复指引必须在精简后保留: " + slim);
    assertFalse(slim.contains("writeApplied"), slim);
    assertFalse(slim.contains("opIndex"), slim);
  }

  @Test
  void writeIssueLifecycleIsStickyUntilNextTurnAndUnknownWins(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("初稿");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    AgentBridge bridge = new AgentBridge(toolkit, file);
    String docId = bridge.currentDocId();
    String anchor = firstParagraphAnchor(toolkit, docId);
    List<Map<String, Object>> validOps =
        List.of(Map.of("op", "replace_text", "anchor", anchor, "find", "初稿", "text", "新稿"));
    List<Map<String, Object>> badOps =
        List.of(Map.of("op", "replace_text", "anchor", "p0", "find", "初稿", "text", "坏"));

    bridge.beginTurn("turn-w1");
    assertEquals("none", bridge.turnState().writeIssue());

    String dryRunRaw = toolkit.compiler.editDocument(docId, validOps, true, null, null);
    AfterResult dryAfter = bridge.recordToolResult("edit_document", dryRunRaw);
    assertTrue(dryAfter.content().contains("dry-run"), dryAfter.content());
    assertEquals("none", bridge.turnState().writeIssue(), "成功预演 writeIssue 应为 none");
    assertFalse(bridge.turnState().dirty(), "compiler 预演不应置 otherWriteDirty");

    String rejectRaw = toolkit.compiler.editDocument(docId, badOps, false, null, null);
    bridge.recordToolResult("edit_document", rejectRaw);
    assertEquals("failed", bridge.turnState().writeIssue(), "预检拒绝 writeIssue 应为 failed");
    assertFalse(bridge.turnState().dirty(), "compiler 预检拒绝也不应置 otherWriteDirty");

    bridge.recordToolResult(
        "edit_document", toolkit.compiler.editDocument(docId, validOps, true, null, null));
    assertEquals("failed", bridge.turnState().writeIssue(), "后续成功预演不能清除 failed");

    bridge.beginTurn("turn-w2");
    assertEquals("none", bridge.turnState().writeIssue(), "新轮 begin 后 writeIssue 重置为 none");

    bridge.recordToolResult("fill_template", "乱码回执不是JSON");
    assertEquals("unknown", bridge.turnState().writeIssue(), "不可解析写回执应为 unknown");
    bridge.recordToolResult(
        "edit_document", toolkit.compiler.editDocument(docId, validOps, true, null, null));
    assertEquals("unknown", bridge.turnState().writeIssue(), "unknown 不被后续成功清除");

    bridge.beginTurn("turn-w3");
    assertEquals("none", bridge.turnState().writeIssue());
    bridge.recordToolResult(
        "some_unknown_write", ToolResultRenderer.render(ToolResult.ok("x", "ok")));
    assertTrue(bridge.turnState().dirty());
    toolkit.session.closeDocx(docId);
  }

  private static ToolCallContext callCtx(String tool) {
    return new ToolCallContext("tc-" + tool, tool, "{}", null);
  }

  /** 从真实 {@code read_document} 回执的 Markdown 注释中提取 p0 完整锚点 token（形如 {@code p0@16位hex}）。 */
  static String firstParagraphAnchor(DocxToolkit toolkit, String docId) throws Exception {
    String readRaw = toolkit.compiler.readDocument(docId, null);
    ToolResultParser.Snapshot read = ToolResultParser.parse(readRaw);
    assertNotNull(read);
    assertTrue(read.success(), "read_document 应成功: " + read.message());
    JsonNode data = new ObjectMapper().readTree(read.dataText());
    String markdown = data.get("markdown").asText();
    Matcher matcher = Pattern.compile("<!--\\s*(p0@[0-9a-f]{16})\\s*-->").matcher(markdown);
    assertTrue(matcher.find(), "read_document 应包含 p0 完整锚点: " + markdown);
    return matcher.group(1);
  }
}
