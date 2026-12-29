package io.github.nondirectional.docx.demo;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.table.Table;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.toolkit.DocxToolkit;
import io.github.nondirectional.docx.toolkit.ToolkitToolContext;
import io.github.nondirectional.docx.toolkit.result.ToolResult;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import io.github.nondirectional.docx.toolkit.result.ToolResultRenderer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 按设计 §5.1 与 §6.2 驱动与生产 {@code AgentEvent.Complete} / 异常分支共用的 {@link TurnState} 轮末状态机。
 *
 * <p>使用真实 {@link DocxToolkit}、临时 DOCX、可计数保存器/重开器/key 包装器与内存帧接收器；覆盖 noop、取消、
 * saved、rolled_back、保存结果未知、句柄失效、Complete 前异常、重复 Complete、混合成功保存与真实批次恢复后自动保存。
 */
class TurnEndStateMachineTest {

  @Test
  void pureReadAndMissingKeyFillWithoutWritesAreNoop(@TempDir Path temp) throws Exception {
    // 纯只读咨询
    Fixture read = new Fixture(temp.resolve("read"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-read";
      read.bridge.beginTurn(turnId);
      String view = read.toolkit.view.viewStats(read.docId());
      read.bridge.recordToolResult("view_stats", view);

      TurnRun run = new TurnRun(read, turnId);
      TurnState.Result r = run.complete();

      assertNoopTurn(r, run, "none", false);
      assertEquals(0, run.reloads.get(), "纯只读取消/轮末均不应重开");
      assertTrue(run.outcomes().get(0).get("error").equals(""), "writeIssue=none 时 error 为空串");
    } finally {
      read.close();
    }

    // 纯缺键无写入 fill_template（真实模板 {{name}} 传 {"other":1}，compilerWriteCount 增量必须为 0）
    Fixture fill = new Fixture(temp.resolve("fill"), doc -> doc.addParagraph("申请人：{{name}}"));
    try {
      String turnId = "t-fill-missing";
      fill.bridge.beginTurn(turnId);
      String raw = fill.toolkit.compiler.fillTemplate(fill.docId(), Map.of("other", 1), null);
      ToolResultParser.Snapshot parsed = ToolResultParser.parse(raw);
      assertNotNull(parsed);
      assertTrue(parsed.success(), "缺键填充宽容返回成功: " + raw);
      assertEquals(0L, fill.toolkit.session.compilerWriteCount(fill.docId()), "纯缺键未写入计数必须为 0");
      fill.bridge.recordToolResult("fill_template", raw);

      TurnRun run = new TurnRun(fill, turnId);
      TurnState.Result r = run.complete();
      assertNoopTurn(r, run, "none", false);
    } finally {
      fill.close();
    }
  }

  @Test
  void rolledBackOnlyTurnWithoutPriorWritesIsNoopWithFailedIssue(@TempDir Path temp)
      throws Exception {
    Fixture f = new Fixture(temp.resolve("rolled-only"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-rolled-only";
      f.bridge.beginTurn(turnId);
      String rolledRaw =
          ToolResultRenderer.render(
              ToolResult.fail(ToolResultCode.BATCH_ROLLED_BACK, "op[1] 失败，本批已撤销。请重新 read_document。")
                  .mapData(Map.of("docId", f.docId(), "writeApplied", false)));
      f.bridge.recordToolResult("edit_document", rolledRaw);
      assertEquals("failed", f.bridge.turnState().writeIssue());

      TurnRun run = new TurnRun(f, turnId);
      TurnState.Result r = run.complete();
      assertNoopTurn(r, run, "failed", true);
      assertEquals(0, run.reloads.get(), "失败批已恢复且本轮无成功写入时无需重开");
      assertTrue(
          String.valueOf(run.outcomes().get(0).get("error")).contains("未写入文档"),
          String.valueOf(run.outcomes().get(0)));
    } finally {
      f.close();
    }
  }

  @Test
  void compilerOnlyCancelledWithUnknownReceiptReloadsConservatively(@TempDir Path temp)
      throws Exception {
    Fixture f = new Fixture(temp.resolve("cancel-unknown"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-cancel-unknown";
      f.bridge.beginTurn(turnId);
      f.bridge.recordToolResult("edit_document", "非结构化乱码回执");
      f.bridge.cancel();

      TurnRun run = new TurnRun(f, turnId);
      TurnState.Result r = run.complete();

      assertEquals("cancelled", r.status);
      assertEquals(0, run.saves.get());
      assertEquals(1, run.reloads.get(), "writeResultUnknown 取消时保守重开原件");
      assertEquals(1, run.outcomes().size());
      assertEquals("unknown", run.outcomes().get(0).get("writeIssue"));
      assertEquals(Boolean.FALSE, run.outcomes().get(0).get("changed"));
    } finally {
      f.close();
    }
  }

  @Test
  void noPositionInsertAndEmptyListRowRemovalEachSaveOnce(@TempDir Path temp) throws Exception {
    // 无位置插入 position=end（applied=1、changed=[]）也必须触发保存
    Fixture insert = new Fixture(temp.resolve("no-anchor-insert"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-insert-end";
      insert.bridge.beginTurn(turnId);
      long startCount = insert.toolkit.session.compilerWriteCount(insert.docId());
      String raw =
          insert.toolkit.compiler.editDocument(
              insert.docId(),
              List.of(Map.of("op", "insert", "position", "end", "block", "无位置追加")),
              false,
              null,
              null);
      assertTrue(ToolResultParser.parse(raw).success(), raw);
      insert.bridge.recordToolResult("edit_document", raw);
      assertEquals(startCount + 1, insert.toolkit.session.compilerWriteCount(insert.docId()));

      TurnRun run = new TurnRun(insert, turnId);
      TurnState.Result r = run.complete();

      assertSavedOnce(r, run, insert, "none");
      assertTrue(paragraphTexts(insert.file).contains("无位置追加"));
    } finally {
      insert.close();
    }

    // R4：空列表删模板行——表头行 + {{#items}}{{name}} 模板行，传空列表后行数 2→1，三业务计数可为 0 但写计数 +1
    Fixture fill =
        new Fixture(
            temp.resolve("r4-empty-list"),
            doc -> {
              doc.addParagraph("表模板");
              Table table = doc.addTable();
              table.row(row -> row.cell("表头"));
              table.row(row -> row.cell("{{#items}}{{name}}"));
            });
    try {
      String turnId = "t-fill-empty-rows";
      fill.bridge.beginTurn(turnId);
      assertEquals(2, fill.toolkit.session.getDocument(fill.docId()).tables().get(0).rows().size());
      long startCount = fill.toolkit.session.compilerWriteCount(fill.docId());

      String raw =
          fill.toolkit.compiler.fillTemplate(fill.docId(), Map.of("items", List.of()), null);
      ToolResultParser.Snapshot parsed = ToolResultParser.parse(raw);
      assertTrue(parsed.success(), raw);
      fill.bridge.recordToolResult("fill_template", raw);
      assertEquals(
          startCount + 1, fill.toolkit.session.compilerWriteCount(fill.docId()), "删行实际写入必须 +1");

      TurnRun run = new TurnRun(fill, turnId);
      TurnState.Result r = run.complete();

      assertSavedOnce(r, run, fill, "none");
      try (Document reopened = Docx.open(fill.file)) {
        assertEquals(1, reopened.tables().get(0).rows().size(), "落盘重开后模板行已被删除");
      }
    } finally {
      fill.close();
    }
  }

  @Test
  void batchASuccessPlusBatchBRejectedSavesOnlyAOnce(@TempDir Path temp) throws Exception {
    Fixture f = new Fixture(temp.resolve("mixed-a-b"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-mixed-ab";
      f.bridge.beginTurn(turnId);
      String rawA =
          f.toolkit.compiler.editDocument(
              f.docId(),
              List.of(Map.of("op", "insert", "position", "end", "block", "批次甲")),
              false,
              null,
              null);
      assertTrue(ToolResultParser.parse(rawA).success(), rawA);
      f.bridge.recordToolResult("edit_document", rawA);

      // 乙预检拒绝（裸锚点 p0）——不得抹掉甲的保存需求
      String rawB =
          f.toolkit.compiler.editDocument(
              f.docId(),
              List.of(Map.of("op", "replace_text", "anchor", "p0", "find", "初稿", "text", "乙改动")),
              false,
              null,
              null);
      assertFalse(ToolResultParser.parse(rawB).success(), rawB);
      f.bridge.recordToolResult("edit_document", rawB);

      TurnRun run = new TurnRun(f, turnId);
      TurnState.Result r = run.complete();

      assertSavedOnce(r, run, f, "failed");
      List<String> texts = paragraphTexts(f.file);
      assertEquals(List.of("初稿", "批次甲"), texts, "落盘只应有甲，不应有乙");
    } finally {
      f.close();
    }
  }

  @Test
  void a1ThirdLegRealBatchRollbackThenDemoAutoSavesOnlyInitialAndA(@TempDir Path temp)
      throws Exception {
    Fixture f = new Fixture(temp.resolve("a1-third-leg"), doc -> doc.addParagraph("初稿"));
    String docId = f.docId();
    try {
      String turnId = "t-a1-third-leg";
      f.bridge.beginTurn(turnId);

      // 甲批正式成功（内存含“初稿、批次甲”，磁盘仍只有“初稿”）
      String rawA =
          f.toolkit.compiler.editDocument(
              docId,
              List.of(Map.of("op", "insert", "position", "end", "block", "批次甲")),
              false,
              null,
              null);
      assertTrue(ToolResultParser.parse(rawA).success(), rawA);
      f.bridge.recordToolResult("edit_document", rawA);

      // 把 sessions 中该句柄的 Document 换成带可控故障 XWPFDocument 的实例，内容字节与当前内存一致
      Document currentDoc = f.toolkit.session.getDocument(docId);
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      currentDoc.save(bos);
      FaultyXWPFDocument faulty =
          new FaultyXWPFDocument(new ByteArrayInputStream(bos.toByteArray()));
      Document wrapped = new Document(faulty);
      sessionsMap(f.toolkit).put(docId, wrapped);
      currentDoc.close();

      // 武装：乙批第 2 个 insert 在 super.createParagraph() 建出空段之后抛错
      faulty.armed = true;
      String rawB =
          f.toolkit.compiler.editDocument(
              docId,
              List.of(
                  Map.of("op", "insert", "position", "end", "block", "批次乙"),
                  Map.of("op", "insert", "position", "end", "block", "最后一条")),
              false,
              null,
              null);
      ToolResultParser.Snapshot parsedB = ToolResultParser.parse(rawB);
      assertNotNull(parsedB, rawB);
      assertFalse(parsedB.success(), rawB);
      assertEquals(
          ToolResultCode.BATCH_ROLLED_BACK,
          parsedB.code(),
          "乙批执行失败应真实返回 batch_rolled_back: " + rawB);
      assertTrue(
          parsedB.message().contains("read_document"), "message 必须含重读指引: " + parsedB.message());
      assertEquals(2L, generationOf(f.toolkit, docId), "恢复换代一次：generation 1→2");

      f.bridge.recordToolResult("edit_document", rawB);
      assertEquals("failed", f.bridge.turnState().writeIssue());

      TurnRun run = new TurnRun(f, turnId);
      TurnState.Result r = run.complete();

      assertSavedOnce(r, run, f, "failed");
      assertEquals(List.of("初稿", "批次甲"), paragraphTexts(f.file), "重开磁盘文件必须只见初稿与甲，无乙无空段");
      assertEquals("初稿", f.toolkit.session.getDocument(docId).paragraph(0).text());
      assertEquals(2, f.toolkit.session.getDocument(docId).paragraphs().size());
      assertEquals(docId, f.bridge.currentDocId(), "批次恢复句柄 ID 保留，轮末正常保存");
      assertEquals(f.session.currentKey(), run.docChangedKey());
    } finally {
      f.close();
    }
  }

  @Test
  void fullSurfacePartialSuccessSavesAndReviewIsSoftWarning(@TempDir Path temp) throws Exception {
    Fixture partial = new Fixture(temp.resolve("full-partial"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-full-partial";
      partial.bridge.beginTurn(turnId);
      // full 写工具一次部分写入（第 1 条插入成功，第 2 条 body_index 越界失败）
      String rawPartial =
          partial.toolkit.body.insertParagraph(
              partial.docId(),
              List.of(
                  Map.of("body_index", 0, "text", "部分成功插入"),
                  Map.of("body_index", 999, "text", "越界不应写入")),
              "continue",
              null);
      partial.bridge.recordToolResult("insert_paragraph", rawPartial);
      assertTrue(partial.bridge.turnState().dirty(), "full 写工具无论回执码如何均保守置 otherWriteDirty");

      TurnRun run = new TurnRun(partial, turnId);
      TurnState.Result r = run.complete();
      assertSavedOnce(r, run, partial, "failed");
      assertTrue(paragraphTexts(partial.file).contains("部分成功插入"), "部分成功项必须落盘保留");
    } finally {
      partial.close();
    }

    // 复审未达成不阻断保存，qualityReport 携带复审原文
    Fixture reviewFail = new Fixture(temp.resolve("review-unmet"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-review-unmet";
      reviewFail.bridge.beginTurn(turnId);
      reviewFail.toolkit.body.insertParagraph(
          reviewFail.docId(), List.of(Map.of("body_index", 1, "text", "甲修改")), "stop", null);
      reviewFail.bridge.recordToolResult(
          "insert_paragraph", ToolResultRenderer.render(ToolResult.ok("ok", "已插入")));
      String report = "<verdict>未达成</verdict>\n<diff>\n- 缺失/偏差: 用户要求的标题未变\n</diff>";
      reviewFail.bridge.recordToolResult("review_intent", report);

      TurnRun run = new TurnRun(reviewFail, turnId);
      TurnState.Result r = run.complete();
      assertSavedOnce(r, run, reviewFail, "none");
      assertEquals(report, run.outcomes().get(0).get("qualityReport"));
    } finally {
      reviewFail.close();
    }

    // 漏调复审缺席仍保存，qualityReport 为空
    Fixture noReview = new Fixture(temp.resolve("review-absent"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-review-absent";
      noReview.bridge.beginTurn(turnId);
      noReview.toolkit.body.insertParagraph(
          noReview.docId(), List.of(Map.of("body_index", 1, "text", "乙修改")), "stop", null);
      noReview.bridge.recordToolResult(
          "insert_paragraph", ToolResultRenderer.render(ToolResult.ok("ok", "已插入")));
      TurnRun run = new TurnRun(noReview, turnId);
      TurnState.Result r = run.complete();
      assertSavedOnce(r, run, noReview, "none");
      assertEquals("", run.outcomes().get(0).get("qualityReport"));
    } finally {
      noReview.close();
    }
  }

  @Test
  void duplicateCompleteAndPostCompleteFailureAreIdempotent(@TempDir Path temp) throws Exception {
    Fixture f = new Fixture(temp.resolve("idempotent"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-dup";
      f.bridge.beginTurn(turnId);
      writeUnsavedParagraph(f, "需要保存的一次写入");

      TurnRun run = new TurnRun(f, turnId);
      TurnState.Result r1 = run.complete();
      assertSavedOnce(r1, run, f, "none");
      String keyAfterFirst = f.session.currentKey();
      int frameCountAfterFirst = run.events.size();

      // 相同 turnId 重复 Complete，以及换参数再次触发 complete：均返回缓存 Result 且无新副作用
      TurnState.Result r2 = f.bridge.turnState().complete(turnId, run.cb);
      TurnState.Result r3 = f.bridge.turnState().complete(turnId, run.cb);
      assertSame(r1, r2);
      assertSame(r1, r3);
      assertEquals(keyAfterFirst, f.session.currentKey(), "key 最多换 1 次");
      assertEquals(frameCountAfterFirst, run.events.size(), "不产生额外帧");
      assertEquals(1, run.saves.get());
      assertEquals(0, run.reloads.get());

      // Complete 已保存后再触发异常放弃：不二次保存、不重开、不回滚，不发 error/edit_outcome
      TurnState.Result afterError =
          f.bridge
              .turnState()
              .handleIncompleteTurnFailure(turnId, new RuntimeException("SSE 后续异常"), run.cb);
      assertSame(r1, afterError);
      assertEquals(1, run.saves.get());
      assertEquals(0, run.reloads.get());
      assertEquals(0, run.errors().size(), "已保存后不得发 error 把结果刷成失败");
      assertEquals(1, run.outcomes().size());
      assertEquals(1L, run.docChangedCount());
      assertEquals(keyAfterFirst, f.session.currentKey());
      assertTrue(paragraphTexts(f.file).contains("需要保存的一次写入"));
    } finally {
      f.close();
    }
  }

  @Test
  void cancellationMatrixAndLastCancelSamplingBeforeSave(@TempDir Path temp) throws Exception {
    // 首次写入前取消：无需重开、不保存、cancelled 帧
    Fixture beforeWrite = new Fixture(temp.resolve("cancel-before"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-cancel-before";
      beforeWrite.bridge.beginTurn(turnId);
      beforeWrite.bridge.cancel();
      assertTrue(
          beforeWrite
              .bridge
              .beforeToolCall(
                  new com.non.chain.agent.ToolCallContext("c1", "edit_document", "{}", null))
              .blocked());

      TurnRun run = new TurnRun(beforeWrite, turnId);
      TurnState.Result r = run.complete();
      assertEquals("cancelled", r.status);
      assertFalse(r.changed);
      assertEquals(0, run.saves.get());
      assertEquals(0, run.reloads.get(), "无任何写入与 unknown 风险时取消无需重开");
      assertEquals(0L, run.docChangedCount());
      assertEquals("cancelled", run.outcomes().get(0).get("status"));
      assertEquals(beforeWrite.initialKey, beforeWrite.session.currentKey());
    } finally {
      beforeWrite.close();
    }

    // 有成功写入后取消：从磁盘原件恢复内存（初稿），发 cancelled，key 不变
    Fixture afterWrite = new Fixture(temp.resolve("cancel-after"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-cancel-after";
      afterWrite.bridge.beginTurn(turnId);
      writeUnsavedParagraph(afterWrite, "取消前的内存写入");
      assertTrue(
          afterWrite.toolkit.session.getDocument(afterWrite.docId()).paragraphs().size() > 1);
      afterWrite.bridge.cancel();

      TurnRun run = new TurnRun(afterWrite, turnId);
      TurnState.Result r = run.complete();

      assertEquals("cancelled", r.status);
      assertEquals(0, run.saves.get());
      assertEquals(1, run.reloads.get());
      assertEquals(0L, run.docChangedCount());
      assertEquals(afterWrite.initialKey, afterWrite.session.currentKey());
      assertEquals(
          1, afterWrite.toolkit.session.getDocument(afterWrite.docId()).paragraphs().size());
      assertEquals(
          "初稿", afterWrite.toolkit.session.getDocument(afterWrite.docId()).paragraph(0).text());
    } finally {
      afterWrite.close();
    }

    // 保存前最后一次采样取消：saver 内部调 bridge.cancel() 再真实保存 → 结果仍为 saved，不被改报取消
    Fixture duringSave =
        new Fixture(temp.resolve("cancel-in-saver"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-cancel-in-saver";
      duringSave.bridge.beginTurn(turnId);
      writeUnsavedParagraph(duringSave, "保存竞态内容");

      TurnRun run = new TurnRun(duringSave, turnId);
      AtomicInteger cancelReads = new AtomicInteger();
      run.cb.cancelSampler =
          () -> {
            cancelReads.incrementAndGet();
            return false;
          };
      java.util.function.Function<Boolean, DocumentTools.SaveOutcome> realSaver = run.cb.saver;
      run.cb.saver =
          cancelledArg -> {
            duringSave.bridge.cancel();
            assertFalse(cancelledArg, "进入保存后必须固定给 saver 传 false");
            return realSaver.apply(false);
          };

      TurnState.Result r = run.complete();

      assertEquals("saved", r.status);
      assertEquals(1, cancelReads.get(), "轮末只能采样一次取消状态");
      assertEquals(1, run.saves.get());
      assertEquals(1L, run.docChangedCount());
      assertEquals("saved", run.outcomes().get(0).get("status"));
      assertTrue(paragraphTexts(duringSave.file).contains("保存竞态内容"));
    } finally {
      duringSave.close();
    }
  }

  @Test
  void saveFailureUnchangedRollbackAndReloadFailurePaths(@TempDir Path temp) throws Exception {
    // unchanged 失败 + 重开成功 → rolled_back、key 不变、内存恢复、磁盘旧字节逐字节不变
    Fixture okReload =
        new Fixture(temp.resolve("savefail-ok-reload"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-savefail-ok";
      okReload.bridge.beginTurn(turnId);
      writeUnsavedParagraph(okReload, "不应落盘的内存改动");
      byte[] diskBefore = Files.readAllBytes(okReload.file);

      TurnRun run = new TurnRun(okReload, turnId);
      run.cb.saver =
          cancelled -> {
            run.saves.incrementAndGet();
            return DocumentTools.SaveOutcome.failed("模拟保存失败：权限拒绝");
          };
      TurnState.Result r = run.complete();

      assertEquals("rolled_back", r.status);
      assertFalse(r.changed);
      assertEquals(1, run.saves.get());
      assertEquals(1, run.reloads.get());
      assertEquals(0L, run.docChangedCount());
      assertEquals(0, run.errors().size());
      assertEquals(okReload.initialKey, okReload.session.currentKey());
      org.junit.jupiter.api.Assertions.assertArrayEquals(
          diskBefore, Files.readAllBytes(okReload.file));
      assertEquals(1, okReload.toolkit.session.getDocument(okReload.docId()).paragraphs().size());
      String errText = String.valueOf(run.outcomes().get(0).get("error"));
      assertTrue(errText.contains("保存失败") && errText.contains("恢复"), errText);
    } finally {
      okReload.close();
    }

    // unchanged 失败 + 重开失败（返回 false 与抛异常两种）→ 只发 error，docId=null，句柄移除，不谎称已回滚
    for (boolean throwOnReload : List.of(false, true)) {
      Fixture failReload =
          new Fixture(temp.resolve("savefail-bad-" + throwOnReload), doc -> doc.addParagraph("初稿"));
      try {
        String turnId = "t-savefail-bad-" + throwOnReload;
        failReload.bridge.beginTurn(turnId);
        String oldDocId = failReload.docId();
        writeUnsavedParagraph(failReload, "恢复失败的改动");
        String initialKey = failReload.session.currentKey();

        TurnRun run = new TurnRun(failReload, turnId);
        run.cb.saver =
            cancelled -> {
              run.saves.incrementAndGet();
              return DocumentTools.SaveOutcome.failed("目标未替换的写入失败");
            };
        run.cb.reloader =
            () -> {
              run.reloads.incrementAndGet();
              if (throwOnReload) throw new RuntimeException("模拟重开抛错");
              return false;
            };

        TurnState.Result r = run.complete();

        assertEquals("error", r.status);
        assertEquals(1, run.saves.get());
        assertEquals(1, run.reloads.get());
        assertEquals(0, run.outcomes().size(), "重开失败不得发 rolled_back 的 edit_outcome");
        assertEquals(1, run.errors().size());
        assertEquals(0L, run.docChangedCount());
        assertEquals(initialKey, failReload.session.currentKey());
        assertNull(failReload.bridge.currentDocId());
        assertNull(failReload.toolkit.session.getDocument(oldDocId));
        String msg = String.valueOf(run.errors().get(0).get("message"));
        assertFalse(msg.contains("已回滚") || msg.contains("已恢复"), "恢复失败不得含已回滚/已恢复字样: " + msg);
        assertTrue(msg.contains("磁盘") || msg.contains("未保存"), msg);
      } finally {
        failReload.close();
      }
    }
  }

  @Test
  void saveUncertainAndHandleInvalidDisableHandleAndAllowFreshOpen(@TempDir Path temp)
      throws Exception {
    // SaveOutcome.uncertain：0 重试、不重开、不换 key、不发 edit_outcome/doc_changed、不回写磁盘、句柄停用
    Fixture uncertain = new Fixture(temp.resolve("uncertain"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-uncertain";
      uncertain.bridge.beginTurn(turnId);
      String oldDocId = uncertain.docId();
      writeUnsavedParagraph(uncertain, "结果未知前的内存改动");
      byte[] diskBefore = Files.readAllBytes(uncertain.file);

      TurnRun run = new TurnRun(uncertain, turnId);
      run.cb.saver =
          cancelled -> {
            run.saves.incrementAndGet();
            return DocumentTools.SaveOutcome.uncertain("模拟移动结果无法确认");
          };
      TurnState.Result r = run.complete();

      assertEquals("error", r.status);
      assertEquals(1, run.saves.get(), "saver 只能调用 1 次，绝不自动重试");
      assertEquals(0, run.reloads.get(), "结果未知时禁止 reopen 或用旧内存覆盖目标");
      assertEquals(0, run.outcomes().size());
      assertEquals(0L, run.docChangedCount());
      assertEquals(1, run.errors().size());
      assertEquals(uncertain.initialKey, uncertain.session.currentKey());
      org.junit.jupiter.api.Assertions.assertArrayEquals(
          diskBefore, Files.readAllBytes(uncertain.file));
      assertNull(uncertain.bridge.currentDocId());
      assertNull(uncertain.toolkit.session.getDocument(oldDocId));

      assertTrue(uncertain.bridge.ensureCurrentDocumentOpen(), "下一轮前应能从磁盘打开全新有效句柄");
      String newDocId = uncertain.bridge.currentDocId();
      assertNotNull(newDocId);
      assertNotEquals(oldDocId, newDocId);
      assertNotNull(uncertain.toolkit.session.getDocument(newDocId));
      assertEquals(List.of("初稿"), paragraphTexts(uncertain.file));
      assertEquals(1, uncertain.toolkit.session.getDocument(newDocId).paragraphs().size());
    } finally {
      uncertain.close();
    }

    // 句柄失效（Complete 前先 closeDocx）→ 0 保存、error、无 edit_outcome/doc_changed、docId=null → ensure 可重开
    Fixture invalid = new Fixture(temp.resolve("invalid-handle"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-invalid-handle";
      invalid.bridge.beginTurn(turnId);
      String oldDocId = invalid.docId();
      invalid.toolkit.session.closeDocx(oldDocId);

      TurnRun run = new TurnRun(invalid, turnId);
      TurnState.Result r = run.complete();

      assertEquals("error", r.status);
      assertEquals(0, run.saves.get());
      assertEquals(0, run.outcomes().size());
      assertEquals(0L, run.docChangedCount());
      assertEquals(1, run.errors().size());
      assertNull(invalid.bridge.currentDocId());
      assertNull(invalid.toolkit.session.getDocument(oldDocId));
      String msg = String.valueOf(run.errors().get(0).get("message"));
      assertFalse(msg.contains("已回滚") || msg.contains("已恢复"));

      assertTrue(invalid.bridge.ensureCurrentDocumentOpen());
      assertNotEquals(oldDocId, invalid.bridge.currentDocId());
      assertNotNull(invalid.toolkit.session.getDocument(invalid.bridge.currentDocId()));
    } finally {
      invalid.close();
    }

    // 保存返回 handleInvalid=true 也走 error 分支
    Fixture handleInvalidSave =
        new Fixture(temp.resolve("handle-invalid-save"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-handle-invalid-save";
      handleInvalidSave.bridge.beginTurn(turnId);
      writeUnsavedParagraph(handleInvalidSave, "内存改动");
      TurnRun run = new TurnRun(handleInvalidSave, turnId);
      run.cb.saver =
          cancelled -> {
            run.saves.incrementAndGet();
            return DocumentTools.SaveOutcome.invalidHandle("句柄在保存时已失效");
          };
      TurnState.Result r = run.complete();
      assertEquals("error", r.status);
      assertEquals(0, run.outcomes().size());
      assertEquals(1, run.errors().size());
      assertEquals(0L, run.docChangedCount());
      assertNull(handleInvalidSave.bridge.currentDocId());
    } finally {
      handleInvalidSave.close();
    }
  }

  @Test
  void incompleteTurnFailureMatrixAndEmitterFailuresAreNonFatal(@TempDir Path temp)
      throws Exception {
    // Complete 前异常且未写入 → error、0 保存、0 重开、无 edit_outcome/doc_changed
    Fixture noWrite = new Fixture(temp.resolve("inc-nowrite"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-inc-nowrite";
      noWrite.bridge.beginTurn(turnId);
      TurnRun run = new TurnRun(noWrite, turnId);
      TurnState.Result r =
          noWrite
              .bridge
              .turnState()
              .handleIncompleteTurnFailure(turnId, new RuntimeException("模型连接中断"), run.cb);
      assertEquals("error", r.status);
      assertEquals(0, run.saves.get());
      assertEquals(0, run.reloads.get());
      assertEquals(0, run.outcomes().size());
      assertEquals(1, run.errors().size());
      assertEquals(0L, run.docChangedCount());
      assertNotNull(noWrite.toolkit.session.getDocument(noWrite.docId()));
    } finally {
      noWrite.close();
    }

    // 有待保存写入 + 重开成功 → error 说明已从磁盘恢复丢弃，内存回到初稿，不保存不换 key
    Fixture reloadOk = new Fixture(temp.resolve("inc-reload-ok"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-inc-ok";
      reloadOk.bridge.beginTurn(turnId);
      writeUnsavedParagraph(reloadOk, "异常退出前的未保存内容");
      TurnRun run = new TurnRun(reloadOk, turnId);
      TurnState.Result r =
          reloadOk
              .bridge
              .turnState()
              .handleIncompleteTurnFailure(turnId, new RuntimeException("LLM 超时"), run.cb);
      assertEquals("error", r.status);
      assertEquals(0, run.saves.get());
      assertEquals(1, run.reloads.get());
      assertEquals(0, run.outcomes().size());
      assertEquals(1, run.errors().size());
      assertEquals(0L, run.docChangedCount());
      assertEquals(reloadOk.initialKey, reloadOk.session.currentKey());
      assertEquals(
          "初稿", reloadOk.toolkit.session.getDocument(reloadOk.docId()).paragraph(0).text());
      assertEquals(1, reloadOk.toolkit.session.getDocument(reloadOk.docId()).paragraphs().size());
      String msg = String.valueOf(run.errors().get(0).get("message"));
      assertTrue(msg.contains("恢复") && msg.contains("未保存"), msg);
    } finally {
      reloadOk.close();
    }

    // 有待保存写入 + 重开失败 → error 不谎称恢复，docId=null 且旧句柄移除
    Fixture reloadFail =
        new Fixture(temp.resolve("inc-reload-fail"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-inc-fail";
      reloadFail.bridge.beginTurn(turnId);
      String oldDocId = reloadFail.docId();
      writeUnsavedParagraph(reloadFail, "未保存内容");
      TurnRun run = new TurnRun(reloadFail, turnId);
      run.cb.reloader =
          () -> {
            run.reloads.incrementAndGet();
            return false;
          };
      TurnState.Result r =
          reloadFail
              .bridge
              .turnState()
              .handleIncompleteTurnFailure(turnId, new RuntimeException("循环异常"), run.cb);
      assertEquals("error", r.status);
      assertEquals(0, run.saves.get());
      assertEquals(1, run.errors().size());
      assertEquals(0, run.outcomes().size());
      assertEquals(0L, run.docChangedCount());
      assertNull(reloadFail.bridge.currentDocId());
      assertNull(reloadFail.toolkit.session.getDocument(oldDocId));
      String msg = String.valueOf(run.errors().get(0).get("message"));
      assertFalse(msg.contains("已恢复") || msg.contains("已回滚"), msg);
    } finally {
      reloadFail.close();
    }

    // emitter 对 edit_outcome 与 doc_changed 均抛异常：轮末不向上抛，仍维持 saved 且已落盘，done 可继续发送
    Fixture emitFail = new Fixture(temp.resolve("emit-fail"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-emit-fail";
      emitFail.bridge.beginTurn(turnId);
      writeUnsavedParagraph(emitFail, "已保存内容");
      List<String> attemptedTypes = new ArrayList<>();
      TurnState.Callbacks cb =
          emitFail.bridge.buildTurnCallbacks(
              emitFail.session,
              frame -> {
                attemptedTypes.add(String.valueOf(frame.get("type")));
                if ("edit_outcome".equals(frame.get("type"))
                    || "doc_changed".equals(frame.get("type"))) {
                  throw new RuntimeException("客户端断连写 SSE 失败");
                }
              });
      TurnState.Result r = emitFail.bridge.turnState().complete(turnId, cb);
      assertEquals("saved", r.status);
      assertEquals(List.of("edit_outcome", "doc_changed"), attemptedTypes, "两个帧各自独立尝试发送");
      assertTrue(paragraphTexts(emitFail.file).contains("已保存内容"));
      // 后续 done 发送也不受影响（attemptedTypes 记录 done）
      assertFalse(r.saveCalls < 1);
    } finally {
      emitFail.close();
    }
  }

  @Test
  void saverThrowingUnexpectedOrUncertainCauseTreatedAsUnknown(@TempDir Path temp)
      throws Exception {
    // saver 抛出未预期 RuntimeException → 按 unknown 保守处理（不重开覆盖、不 bump key）
    Fixture f = new Fixture(temp.resolve("saver-throw"), doc -> doc.addParagraph("初稿"));
    try {
      String turnId = "t-saver-throw";
      f.bridge.beginTurn(turnId);
      writeUnsavedParagraph(f, "内容");
      TurnRun run = new TurnRun(f, turnId);
      run.cb.saver =
          cancelled -> {
            run.saves.incrementAndGet();
            throw new RuntimeException("回执序列化意外异常", new IllegalStateException("嵌套"));
          };
      TurnState.Result r = run.complete();
      assertEquals("error", r.status);
      assertEquals(1, run.saves.get());
      assertEquals(0, run.reloads.get());
      assertEquals(0L, run.docChangedCount());
      assertEquals(1, run.errors().size());
      assertNull(f.bridge.currentDocId());
      assertEquals(1, paragraphTexts(f.file).size());
    } finally {
      f.close();
    }
  }

  // ============ 测试辅助 ============

  private static void assertNoopTurn(
      TurnState.Result r, TurnRun run, String expectedIssue, boolean errorNonEmpty) {
    assertAll(
        () -> assertEquals("noop", r.status),
        () -> assertFalse(r.changed),
        () -> assertEquals(0, run.saves.get(), "noop 保存次数"),
        () -> assertEquals(0, run.keyBumps.get(), "noop key 更新次数"),
        () -> assertEquals(0L, run.docChangedCount(), "noop doc_changed 次数"),
        () -> assertEquals(0, run.errors().size(), "noop 不发 error 帧"),
        () -> assertEquals(1, run.outcomes().size()),
        () -> assertEquals("noop", run.outcomes().get(0).get("status")),
        () -> assertEquals(Boolean.FALSE, run.outcomes().get(0).get("changed")),
        () -> assertEquals(expectedIssue, run.outcomes().get(0).get("writeIssue")));
    boolean hasErrorText = !String.valueOf(run.outcomes().get(0).get("error")).isEmpty();
    assertEquals(errorNonEmpty, hasErrorText);
  }

  private static void assertSavedOnce(
      TurnState.Result r, TurnRun run, Fixture f, String expectedIssue) {
    assertAll(
        () -> assertEquals("saved", r.status),
        () -> assertTrue(r.changed, "仅 saved 的 changed=true"),
        () -> assertEquals(1, run.saves.get(), "轮末最多保存一次"),
        () -> assertEquals(1, run.keyBumps.get(), "保存成功只换一次 key"),
        () -> assertEquals(1L, run.docChangedCount(), "保存成功只发一次 doc_changed"),
        () -> assertEquals(0, run.reloads.get(), "正常保存成功不重开"),
        () -> assertEquals(0, run.errors().size(), "保存成功不发 error 帧"),
        () -> assertEquals(1, run.outcomes().size(), "只发一个 edit_outcome"),
        () -> assertEquals("saved", run.outcomes().get(0).get("status")),
        () -> assertEquals(Boolean.TRUE, run.outcomes().get(0).get("changed")),
        () -> assertEquals(expectedIssue, run.outcomes().get(0).get("writeIssue")));
    assertEquals(
        f.session.currentKey(), run.docChangedKey(), "doc_changed.key 与 DocSession.currentKey 一致");
    assertNotEquals(f.initialKey, f.session.currentKey(), "key 相对轮前已更新");
  }

  private static void writeUnsavedParagraph(Fixture f, String text) {
    String raw =
        f.toolkit.body.insertParagraph(
            f.docId(),
            List.of(
                Map.of(
                    "body_index",
                    f.toolkit.session.getDocument(f.docId()).paragraphs().size(),
                    "text",
                    text)),
            "stop",
            null);
    assertTrue(ToolResultParser.parse(raw).success(), raw);
    f.bridge.recordToolResult("insert_paragraph", raw);
  }

  private static List<String> paragraphTexts(Path file) throws Exception {
    try (Document doc = Docx.open(file)) {
      return doc.paragraphs().stream().map(Paragraph::text).collect(Collectors.toList());
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Document> sessionsMap(DocxToolkit toolkit) throws Exception {
    Field f = ToolkitToolContext.class.getDeclaredField("sessions");
    f.setAccessible(true);
    return (Map<String, Document>) f.get(toolkit.session);
  }

  private static long generationOf(DocxToolkit toolkit, String docId) throws Exception {
    Field f = ToolkitToolContext.class.getDeclaredField("generations");
    f.setAccessible(true);
    Map<String, Long> generations = (Map<String, Long>) f.get(toolkit.session);
    return generations.get(docId);
  }

  private static final class Fixture {
    final Path dir;
    final Path file;
    final DocxToolkit toolkit;
    final AgentBridge bridge;
    final DocSession session;
    final String initialKey;

    Fixture(Path dir, java.util.function.Consumer<Document> content) throws Exception {
      this.dir = dir;
      Files.createDirectories(dir);
      this.file = dir.resolve("current.docx");
      try (Document doc = Docx.create()) {
        content.accept(doc);
        doc.save(file);
      }
      this.toolkit = new DocxToolkit();
      this.bridge = new AgentBridge(toolkit, file);
      this.session = new DocSession(file, "current.docx");
      this.initialKey = session.currentKey();
    }

    String docId() {
      return bridge.currentDocId();
    }

    void close() {
      try {
        for (String id : new ArrayList<>(sessionsMap(toolkit).keySet())) {
          toolkit.session.closeDocx(id);
        }
      } catch (Exception ignored) {
        // 清理测试句柄尽力执行，不覆盖测试断言结果
      }
    }
  }

  private static final class TurnRun {
    final AgentBridge bridge;
    final String turnId;
    final List<Map<String, Object>> events = new ArrayList<>();
    final AtomicInteger saves = new AtomicInteger();
    final AtomicInteger reloads = new AtomicInteger();
    final AtomicInteger keyBumps = new AtomicInteger();
    final TurnState.Callbacks cb;

    TurnRun(Fixture f, String turnId) {
      this.bridge = f.bridge;
      this.turnId = turnId;
      this.cb = f.bridge.buildTurnCallbacks(f.session, events::add);
      java.util.function.Function<Boolean, DocumentTools.SaveOutcome> realSaver = cb.saver;
      this.cb.saver =
          cancelled -> {
            saves.incrementAndGet();
            return realSaver.apply(cancelled);
          };
      java.util.function.BooleanSupplier realReload = cb.reloader;
      this.cb.reloader =
          () -> {
            reloads.incrementAndGet();
            return realReload.getAsBoolean();
          };
      Supplier<String> realKey = cb.keyBumper;
      this.cb.keyBumper =
          () -> {
            keyBumps.incrementAndGet();
            return realKey.get();
          };
    }

    TurnState.Result complete() {
      return bridge.turnState().complete(turnId, cb);
    }

    List<Map<String, Object>> outcomes() {
      return events.stream()
          .filter(e -> "edit_outcome".equals(e.get("type")))
          .collect(Collectors.toList());
    }

    List<Map<String, Object>> errors() {
      return events.stream()
          .filter(e -> "error".equals(e.get("type")))
          .collect(Collectors.toList());
    }

    long docChangedCount() {
      return events.stream().filter(e -> "doc_changed".equals(e.get("type"))).count();
    }

    String docChangedKey() {
      for (Map<String, Object> e : events) {
        if ("doc_changed".equals(e.get("type"))) return String.valueOf(e.get("key"));
      }
      return null;
    }
  }

  /** 可控故障 XWPFDocument：armed 后第 2 次 createParagraph 在 super 建段之后抛异常。 */
  private static final class FaultyXWPFDocument extends XWPFDocument {
    volatile boolean armed;
    private int createCalls;

    FaultyXWPFDocument(java.io.InputStream in) throws java.io.IOException {
      super(in);
    }

    @Override
    public XWPFParagraph createParagraph() {
      XWPFParagraph p = super.createParagraph();
      if (armed && ++createCalls == 2) {
        throw new IllegalStateException("测试注入：第二条 op 建段后执行中止");
      }
      return p;
    }
  }
}
