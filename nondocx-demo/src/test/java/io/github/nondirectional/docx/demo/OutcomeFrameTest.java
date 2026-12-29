package io.github.nondirectional.docx.demo;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.non.chain.agent.ToolCallContext;
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.demo.DocumentTools.SaveOutcome;
import io.github.nondirectional.docx.toolkit.DocxToolkit;
import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证 {@code edit_outcome} SSE 帧的 status 派生逻辑（{@link AgentBridge#deriveStatus}）。
 *
 * <p>这是取消真相机制（② SSE 系统帧）的核心：服务端按 dirty/saved/cancelled 真相钉死 status， 前端以此为准渲染成败口径， 不依赖 agent
 * 流式文本（文本不可事后改写）。
 */
class OutcomeFrameTest {

  @Test
  void cancelledStatusWhenCancelled() {
    assertEquals("cancelled", AgentBridge.deriveStatus(true, SaveOutcome.cancelled()));
  }

  @Test
  void savedStatusWhenSaved() {
    assertEquals(
        "saved", AgentBridge.deriveStatus(false, SaveOutcome.of(true, true, "report", "")));
  }

  @Test
  void rolledBackStatusWhenSaveFailed() {
    // 2026-07-17 重构：复审为软警告不拦截保存，故 rolled_back 仅由保存失败（IO 等）触发，不再由质检 error 触发。
    assertEquals("rolled_back", AgentBridge.deriveStatus(false, SaveOutcome.failed("保存失败：磁盘错误")));
    assertEquals(
        "rolled_back",
        AgentBridge.deriveStatus(false, SaveOutcome.of(false, false, "", "保存失败：句柄不存在")));
  }

  /** 取消优先于其它——即使 outcome 恰好 saved，cancelled 仍应胜出（实际不会发生，但语义明确）。 */
  @Test
  void cancelledTakesPrecedence() {
    assertEquals("cancelled", AgentBridge.deriveStatus(true, SaveOutcome.of(true, true, "", "")));
  }

  // ---- E0 回归锁：edit_document 预检拒绝轮不得保存（旧 dirty 规则下曾按预期失败，E1 后必须全绿） ----

  /**
   * 正式 {@code edit_document} 被预检拒绝（裸锚点 {@code p0}，返回 {@code success=false} 且承诺文档未修改）时， 第三期期望仍为 0
   * 次保存、0 次 key 刷新、无 {@code doc_changed}、状态 {@code noop}。
   *
   * <p>回执由真实 {@code CompilerTools.editDocument(docId, ops, false, null, null)} 产生，经生产 {@code
   * afterToolCall} 与轮末入口驱动；E0 波次保留旧 dirty 规则，因此改前应断言失败。
   */
  @Test
  void preflightRejectedTurnShouldNotSaveOrRefreshPreview(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("初稿");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    AgentBridge bridge = new AgentBridge(toolkit, file);
    String turnId = "turn-e0-rejected";
    bridge.beginTurn(turnId);
    String docId = bridge.currentDocId();
    List<Map<String, Object>> ops =
        List.of(Map.of("op", "replace_text", "anchor", "p0", "find", "初稿", "text", "不应落盘"));

    String receipt = toolkit.compiler.editDocument(docId, ops, false, null, null);
    ToolResultParser.Snapshot parsed = ToolResultParser.parse(receipt);
    assertNotNull(parsed, "编译器回执应为结构化结果: " + receipt);
    assertFalse(parsed.success(), "裸锚点 p0 必须被预检拒绝: " + receipt);
    assertTrue(parsed.message().contains("未被修改"), "预检拒绝应承诺文档未被修改: " + parsed.message());

    bridge.afterToolCall(
        new ToolCallContext("call-reject", "edit_document", "{}", null, receipt, false));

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
    assertAll(
        "第三期期望纯预检拒绝轮 noop（0 次保存、key 不变、无 doc_changed）",
        () ->
            assertEquals(0, saveCalls.get(), "保存器调用次数（result.saveCalls=" + result.saveCalls + "）"),
        () -> assertEquals(initialKey, session.currentKey(), "OnlyOffice key 不应刷新"),
        () -> assertEquals(0L, docChangedCount, "doc_changed 事件次数"),
        () -> assertEquals("noop", result.status, "edit_outcome.status"));
    assertEquals(1L, events.stream().filter(e -> "edit_outcome".equals(e.get("type"))).count());
    assertEquals(
        "failed",
        events.stream()
            .filter(e -> "edit_outcome".equals(e.get("type")))
            .findFirst()
            .orElseThrow()
            .get("writeIssue"));
    toolkit.session.closeDocx(docId);
  }

  /** 静态防回归：轮末源码不得再出现按中文消息关键词决定是否回滚的逻辑。 */
  @Test
  void turnEndSourceHasNoChineseKeywordRollbackMatching() throws Exception {
    Path demoDir = Path.of("src", "main", "java", "io", "github", "nondirectional", "docx", "demo");
    String turnSource = Files.readString(demoDir.resolve("TurnState.java"));
    String bridgeSource = Files.readString(demoDir.resolve("AgentBridge.java"));
    for (String src : List.of(turnSource, bridgeSource)) {
      assertFalse(src.contains("containsLegacyRollbackKeyword"));
      assertFalse(src.contains("outcome.error.contains"));
      assertFalse(src.contains("error.contains(\""));
    }
    // finally 不得触发保存，done 必须尽力发送
    int finallyIdx = bridgeSource.indexOf("} finally {", bridgeSource.indexOf("void runStream("));
    assertTrue(finallyIdx > 0);
    String finallyBlock =
        bridgeSource.substring(finallyIdx, bridgeSource.indexOf("void cancel()", finallyIdx));
    assertFalse(finallyBlock.contains("saveCurrentDocument"));
    assertTrue(finallyBlock.contains("safeEmitContext(ctx, frame(\"done\"))"));
  }
}
