package io.github.nondirectional.docx.toolkit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.table.Table;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.core.api.text.Run;
import io.github.nondirectional.docx.toolkit.ref.ElementResolver;
import io.github.nondirectional.docx.toolkit.ref.ParagraphRef;
import io.github.nondirectional.docx.toolkit.ref.ReadSnapshot;
import io.github.nondirectional.docx.toolkit.ref.RefResolutionCode;
import io.github.nondirectional.docx.toolkit.ref.RefResolutionException;
import io.github.nondirectional.docx.toolkit.ref.RefStability;
import io.github.nondirectional.docx.toolkit.ref.RunRef;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.xml.namespace.QName;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 第三期 B1/B2 验收测试：复杂内容批次隔离（A1）、预检零备份（A2）、句柄/引用/代次与重读续写（B）。
 *
 * <p>故障注入通过测试专用 {@link XWPFDocument} 子类实现，会话恢复断言一律从 {@code session.getDocument(docId)} 重取当前文档。
 */
class CompilerBatchIsolationTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final QName PARA_ID =
      new QName("http://schemas.microsoft.com/office/word/2010/wordml", "paraId");

  @Test
  void a1ComplexBatchFailureRollsBackToPostBatchAStateIncludingPartsRelsAndTracked(
      @TempDir Path temp) throws Exception {
    DocxToolkit tk = new DocxToolkit();
    byte[] seedBytes = complexSeedBytes();

    // 会话初始活树使用可统计关闭次数的 XWPFDocument 子类。
    TrackingPoi originalPoi = new TrackingPoi(OPCPackage.open(new ByteArrayInputStream(seedBytes)));
    Document originalDoc = new Document(originalPoi);
    String docId = "doc-complex";
    tk.session.sharedSessions().put(docId, originalDoc);
    tk.session.sharedGenerations().put(docId, 1L);

    Document baselineAfterA = null;
    try {
      // 甲批：追加“甲”段 + 对既有根批注回复（新建线程扩展部件/关系），正式成功但不落盘。
      List<Map<String, Object>> batchA =
          List.of(
              Map.of("op", "insert", "position", "end", "block", "甲"),
              Map.of(
                  "op", "comment.reply",
                  "comment_id", rootCommentId(originalDoc),
                  "text", "甲批回复",
                  "author", "甲批审阅者"));
      ToolResultParser.Snapshot aResult =
          ToolResultParser.parse(tk.compiler.editDocument(docId, batchA, false, null, 1));
      assertThat(aResult.success()).isTrue();
      assertThat(originalPoi.closeCalls).isZero();
      assertThat(tk.session.getDocument(docId)).isSameAs(originalDoc);

      // 独立基准副本：直接取甲批后当前内存状态的独立打开副本（含已生成的 paraId 与新增部件关系）。
      ByteArrayOutputStream afterABuffer = new ByteArrayOutputStream();
      tk.session.getDocument(docId).save(afterABuffer);
      baselineAfterA = Docx.open(new ByteArrayInputStream(afterABuffer.toByteArray()));

      // 乙批前读取一次，拿到 p0 完整 token（供乙批 op[0] comment.add 使用）。
      String readRaw = tk.compiler.readDocument(docId, null);
      ReadSnapshot snapBeforeB = tk.session.sharedReferences().readSnapshot(docId);
      assertThat(snapBeforeB).isNotNull();
      String p0Token = tokenAtIndex(snapBeforeB, 0);

      // 武装目标为第 2 次 XWPFDocument.createParagraph：op[0] insert（第 1 次建段成功）与后续 comment.add、
      // header.set_text 均先完整成功；页眉建段走 XWPFHeader 不计数；最后 op[3] insert 在 super.createParagraph()
      // 已 append 空段后抛错（opIndex=3），从而同时验证前序 op 与当前 op 局部副作用都被撤销。
      originalPoi.armCreateFailureOn(2);
      List<Map<String, Object>> batchB =
          List.of(
              Map.of("op", "insert", "position", "end", "block", "乙批第一条正文"),
              Map.of("op", "comment.add", "anchor", p0Token, "text", "乙批残留批注", "author", "乙批作者"),
              Map.of("op", "header.set_text", "text", "乙批页眉残留"),
              Map.of("op", "insert", "position", "end", "block", "乙批末条正文"));

      // 前两条 op（insert 正文 + comment.add）成功；header.set_text 追加页眉段；末条 insert 建空段后抛错。
      // 预期 XWPFDocument.createParagraph 顺序：op0 insert（第1次）、op3 insert（第2次，抛错）。
      ToolResultParser.Snapshot failed =
          ToolResultParser.parse(tk.compiler.editDocument(docId, batchB, false, null, 1));
      assertThat(failed.success()).isFalse();
      assertThat(failed.code()).isEqualTo(ToolResultCode.BATCH_ROLLED_BACK);
      assertThat(failed.message())
          .contains("op[3]")
          .contains("本批已撤销")
          .contains("之前成功的修改仍在会话中")
          .contains("read_document")
          .doesNotContain("可能部分修改");
      JsonNode data = MAPPER.readTree(failed.dataText());
      assertThat(data.get("generation").asLong()).isEqualTo(2L);
      assertThat(data.get("opIndex").asInt()).isEqualTo(3);
      assertThat(data.get("phase").asText()).isEqualTo("execute");
      assertThat(data.get("writeApplied").asBoolean()).isFalse();

      // 句柄不变、代次只加 1、旧活树已关闭（且只关闭一次），当前会话重取为新树且未被误关。
      Document current = tk.session.getDocument(docId);
      assertThat(current).isNotNull().isNotSameAs(originalDoc);
      assertThat(tk.session.sharedGenerations().get(docId)).isEqualTo(2L);
      assertThat(originalPoi.closeCalls).isEqualTo(1);
      assertThat(poiClosed(originalPoi)).isTrue();
      assertThat(poiClosed(current.raw())).isFalse();

      // 内容、结构、关系、批注与页眉页脚均与乙批前独立基准一致（无乙批批注、页眉段或空段，且保留甲批未保存的回复和部件关系）。
      assertComplexStateEquals(current, baselineAfterA);
      assertThat(relationsOf(current)).anyMatch(s -> s.contains("commentsExtended"));
      assertThat(textsOf(current)).doesNotContain("乙批第一条正文", "乙批末条正文");
      assertThat(headerText(current)).doesNotContain("乙批页眉残留");
      assertThat(tk.session.sharedReferences().readSnapshot(docId)).isNull();

      // 手动保存到临时文件再重开：与基准副本的保存重开结果一致（含接受/拒绝修订投影一致）。
      Path saved = temp.resolve("after-rollback.docx");
      ToolResultParser.Snapshot saveSnap =
          ToolResultParser.parse(tk.session.saveDocx(docId, saved.toString()));
      assertThat(saveSnap.success()).isTrue();
      try (Document reopened = Docx.open(saved)) {
        assertComplexStateEquals(reopened, saveReopen(baselineAfterA));
      }
    } finally {
      if (baselineAfterA != null) {
        baselineAfterA.close();
      }
      Document live = tk.session.sharedSessions().get(docId);
      if (live != null) {
        live.close();
      }
    }
  }

  @Test
  void a2PreflightRejectionsAndDryRunMakeZeroBackupsAndKeepSnapshot() throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = "doc-a2";
    AtomicInteger prepareCalls = new AtomicInteger();
    tk.compiler.setBatchRecoveryFactory(
        (ctx, id, original) ->
            new BatchRecovery(ctx, id, original) {
              @Override
              void prepare() {
                prepareCalls.incrementAndGet();
                super.prepare();
              }
            });

    try (Document doc = Docx.create()) {
      while (!doc.paragraphs().isEmpty()) {
        doc.removeParagraph(0);
      }
      doc.addParagraph("初稿文本");
      Paragraph linkPara = doc.addParagraph("");
      linkPara.addHyperlink("超链接文字", "https://example.com");
      String rootId = doc.paragraph(0).addComment("审", "根批注").id();

      tk.session.sharedSessions().put(docId, doc);
      tk.session.sharedGenerations().put(docId, 1L);
      tk.compiler.readDocument(docId, null);
      ReadSnapshot rs = tk.session.sharedReferences().readSnapshot(docId);
      String p0 = tokenAtIndex(rs, 0);

      for (String badAuthor : List.of("\u3000", " ", "\t")) {
        List<Map<String, Object>> batch =
            List.of(
                Map.of("op", "insert", "position", "end", "block", "不应写入"),
                Map.of("op", "comment.add", "anchor", p0, "text", "批注", "author", badAuthor));
        assertZeroBackupRejection(
            tk, docId, doc, batch, true, ToolResultCode.INVALID_ARGUMENT, prepareCalls);
        assertZeroBackupRejection(
            tk, docId, doc, batch, false, ToolResultCode.INVALID_ARGUMENT, prepareCalls);
      }

      // 同段冲突：replace_text 与 tracked.replace 同段。
      List<Map<String, Object>> conflictBatch =
          List.of(
              Map.of("op", "replace_text", "anchor", p0, "find", "初稿", "text", "替换"),
              Map.of(
                  "op", "tracked.replace",
                  "anchor", p0,
                  "find", "文本",
                  "text", "修订",
                  "author", "甲"));
      assertZeroBackupRejection(
          tk, docId, doc, conflictBatch, true, ToolResultCode.INVALID_ARGUMENT, prepareCalls);
      assertZeroBackupRejection(
          tk, docId, doc, conflictBatch, false, ToolResultCode.INVALID_ARGUMENT, prepareCalls);

      // 不支持结构：超链接段 replace_text。
      String linkToken = tokenAtIndex(tk.session.sharedReferences().readSnapshot(docId), 1);
      List<Map<String, Object>> linkBatch =
          List.of(Map.of("op", "replace_text", "anchor", linkToken, "find", "超链接", "text", "普通"));
      assertZeroBackupRejection(
          tk, docId, doc, linkBatch, true, ToolResultCode.INVALID_ARGUMENT, prepareCalls);
      assertZeroBackupRejection(
          tk, docId, doc, linkBatch, false, ToolResultCode.INVALID_ARGUMENT, prepareCalls);

      // 同批回复与删除冲突。
      List<Map<String, Object>> replyDelete =
          List.of(
              Map.of("op", "comment.reply", "comment_id", rootId, "text", "回", "author", "甲"),
              Map.of("op", "delete", "anchor", p0));
      assertZeroBackupRejection(
          tk, docId, doc, replyDelete, true, ToolResultCode.INVALID_ARGUMENT, prepareCalls);
      assertZeroBackupRejection(
          tk, docId, doc, replyDelete, false, ToolResultCode.INVALID_ARGUMENT, prepareCalls);

      // 合法 dry_run：备份 0 次、writeApplied=false，不改动 ops 即可正式提交。
      List<Map<String, Object>> reusableOps =
          List.of(Map.of("op", "insert", "position", "end", "block", "复用段"));
      int before = prepareCalls.get();
      long countBefore = tk.session.compilerWriteCount(docId);
      ToolResultParser.Snapshot dry =
          ToolResultParser.parse(tk.compiler.editDocument(docId, reusableOps, true, null, 1));
      assertThat(dry.success()).isTrue();
      assertThat(MAPPER.readTree(dry.dataText()).get("writeApplied").asBoolean()).isFalse();
      assertThat(prepareCalls.get()).isEqualTo(before);
      assertThat(tk.session.sharedReferences().readSnapshot(docId)).isSameAs(rs);

      ToolResultParser.Snapshot commit =
          ToolResultParser.parse(tk.compiler.editDocument(docId, reusableOps, false, null, 1));
      assertThat(commit.success()).isTrue();
      assertThat(MAPPER.readTree(commit.dataText()).get("writeApplied").asBoolean()).isTrue();
      assertThat(prepareCalls.get()).isEqualTo(before + 1);
      assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(countBefore + 1);

      // 旧位置锚点：正式写入后不重读再 edit 旧 token → stale_ref，零备份。
      int prepBeforeStale = prepareCalls.get();
      long countBeforeStale = tk.session.compilerWriteCount(docId);
      ReadSnapshot snapAtStaleCall = tk.session.sharedReferences().readSnapshot(docId);
      String staleXml = doc.raw().getDocument().getBody().xmlText();
      ToolResultParser.Snapshot stale =
          ToolResultParser.parse(
              tk.compiler.editDocument(
                  docId,
                  List.of(Map.of("op", "replace_text", "anchor", p0, "find", "初稿", "text", "改")),
                  false,
                  null,
                  1));
      assertThat(stale.success()).isFalse();
      assertThat(stale.code()).isEqualTo(ToolResultCode.STALE_REF);
      assertThat(prepareCalls.get()).isEqualTo(prepBeforeStale);
      assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(countBeforeStale);
      assertThat(tk.session.getDocument(docId).raw().getDocument().getBody().xmlText())
          .isEqualTo(staleXml);
      assertThat(tk.session.sharedReferences().readSnapshot(docId)).isSameAs(snapAtStaleCall);

      // 成功 fill_template 备份至多 1 次（此处 1 次）。
      try (Document tplDoc = Docx.create()) {
        tplDoc.addParagraph("值 {{k}}");
        String tplId = "doc-a2-fill";
        tk.session.sharedSessions().put(tplId, tplDoc);
        tk.session.sharedGenerations().put(tplId, 1L);
        int prepBeforeFill = prepareCalls.get();
        ToolResultParser.Snapshot fill =
            ToolResultParser.parse(tk.compiler.fillTemplate(tplId, Map.of("k", "新值"), 1));
        assertThat(fill.success()).isTrue();
        assertThat(prepareCalls.get()).isEqualTo(prepBeforeFill + 1);
      }
    } finally {
      tk.compiler.setBatchRecoveryFactory(null);
      tk.session.sharedSessions().remove(docId);
    }
  }

  @Test
  void bHandleRefsGenerationAndRereadContinuationAcrossRollback() throws Exception {
    DocxToolkit tk = new DocxToolkit();
    byte[] seedBytes = simpleParaIdSeedBytes();
    TrackingPoi poi = new TrackingPoi(OPCPackage.open(new ByteArrayInputStream(seedBytes)));
    Document initial = new Document(poi);
    String docId = "doc-b";
    String otherId = "doc-other";

    try (Document otherDoc = Docx.create()) {
      otherDoc.addParagraph("另一句柄内容");
      tk.session.sharedSessions().put(docId, initial);
      tk.session.sharedGenerations().put(docId, 1L);
      tk.session.sharedSessions().put(otherId, otherDoc);
      tk.session.sharedGenerations().put(otherId, 5L);

      // 另一句柄也做一次成功写入与读取，建立独立计数与快照。
      assertThat(
              ToolResultParser.parse(
                      tk.compiler.editDocument(
                          otherId,
                          List.of(Map.of("op", "insert", "position", "end", "block", "他句柄写入")),
                          false,
                          null,
                          5))
                  .success())
          .isTrue();
      tk.compiler.readDocument(otherId, null);
      ReadSnapshot otherSnap = tk.session.sharedReferences().readSnapshot(otherId);
      long otherCount = tk.session.compilerWriteCount(otherId);

      // 句柄 resolver 与引用：PERSISTENT 段落引用 + 无关 SESSION RunRef。
      ElementResolver resolverBefore = tk.session.getElementResolver(docId);
      ParagraphRef persistentParaRef = resolverBefore.reference(initial.paragraph(0));
      assertThat(persistentParaRef.stability()).isEqualTo(RefStability.PERSISTENT);
      RunRef unrelatedRunRef = resolverBefore.reference(initial.paragraph(1).runs().get(0));

      // 先做一次成功的无位置 edit 证明 doc.raw() 身份不变，再重读拿新快照供失败批使用。
      Object rawBeforeSuccess = initial.raw();
      ToolResultParser.Snapshot okEdit =
          ToolResultParser.parse(
              tk.compiler.editDocument(
                  docId,
                  List.of(Map.of("op", "insert", "position", "end", "block", "甲")),
                  false,
                  null,
                  1));
      assertThat(okEdit.success()).isTrue();
      assertThat(MAPPER.readTree(okEdit.dataText()).get("writeApplied").asBoolean()).isTrue();
      assertThat(initial.raw()).isSameAs(rawBeforeSuccess);
      assertThat(tk.session.getElementResolver(docId)).isSameAs(resolverBefore);
      assertThat(tk.session.getElementResolver(docId).resolve(unrelatedRunRef).raw())
          .isSameAs(initial.paragraph(1).runs().get(0).raw());

      tk.compiler.readDocument(docId, null);
      String validOldToken = tokenAtIndex(tk.session.sharedReferences().readSnapshot(docId), 0);

      // 失败批恢复：第一条 op 用 tracked.replace 改 p0 文字（在独立字段或正文上写入），第二条 insert 建段后抛异常。
      poi.armCreateFailureOn(1);
      List<Map<String, Object>> failingBatch =
          List.of(
              Map.of("op", "insert", "position", "end", "block", "失败批第一条"),
              Map.of("op", "insert", "position", "end", "block", "失败批第二条"));
      ToolResultParser.Snapshot rolled =
          ToolResultParser.parse(tk.compiler.editDocument(docId, failingBatch, false, null, 1));
      assertThat(rolled.code()).isEqualTo(ToolResultCode.BATCH_ROLLED_BACK);
      assertThat(tk.session.sharedGenerations().get(docId)).isEqualTo(2L);

      // 旧位置 token（乙批前读取签发）提交返回 stale_ref；带旧 expected_generation=1 优先返回 generation_mismatch。
      ToolResultParser.Snapshot staleSubmit =
          ToolResultParser.parse(
              tk.compiler.editDocument(
                  docId,
                  List.of(
                      Map.of(
                          "op",
                          "replace_text",
                          "anchor",
                          validOldToken,
                          "find",
                          "初稿",
                          "text",
                          "改")),
                  false,
                  null,
                  null));
      assertThat(staleSubmit.code()).isEqualTo(ToolResultCode.STALE_REF);
      ToolResultParser.Snapshot genMismatch =
          ToolResultParser.parse(
              tk.compiler.editDocument(
                  docId,
                  List.of(
                      Map.of(
                          "op",
                          "replace_text",
                          "anchor",
                          validOldToken,
                          "find",
                          "初稿",
                          "text",
                          "改")),
                  false,
                  null,
                  1));
      assertThat(genMismatch.code()).isEqualTo(ToolResultCode.GENERATION_MISMATCH);

      // 新 resolver：旧 SESSION RunRef 拒绝（GENERATION_MISMATCH），PERSISTENT 段落引用按 paraId 在新树解析成功。
      ElementResolver newResolver = tk.session.getElementResolver(docId);
      Document current = tk.session.getDocument(docId);
      assertThat(current).isNotSameAs(initial);
      assertThatThrownBy(() -> newResolver.resolve(unrelatedRunRef))
          .isInstanceOfSatisfying(
              RefResolutionException.class,
              e -> assertThat(e.code()).isEqualTo(RefResolutionCode.GENERATION_MISMATCH));
      Paragraph resolvedPersistent = newResolver.resolve(persistentParaRef);
      assertThat(resolvedPersistent.text()).contains("初稿");
      assertThat(resolvedPersistent.raw()).isNotSameAs(initial.paragraph(0).raw());

      // 另一句柄完全不受影响。
      assertThat(tk.session.getDocument(otherId)).isSameAs(otherDoc);
      assertThat(tk.session.sharedGenerations().get(otherId)).isEqualTo(5L);
      assertThat(tk.session.sharedReferences().readSnapshot(otherId)).isSameAs(otherSnap);
      assertThat(tk.session.compilerWriteCount(otherId)).isEqualTo(otherCount);

      // 恢复后重新 read_document：data.generation 与快照代次一致，使用新 token 可继续写入。
      String reread = tk.compiler.readDocument(docId, null);
      ToolResultParser.Snapshot rereadParsed = ToolResultParser.parse(reread);
      JsonNode rereadData = MAPPER.readTree(rereadParsed.dataText());
      assertThat(rereadData.get("generation").asLong()).isEqualTo(2L);
      ReadSnapshot newSnap = tk.session.sharedReferences().readSnapshot(docId);
      assertThat(newSnap.generation()).isEqualTo(2L);
      assertThat(newSnap.documentIdentity()).isSameAs(current.raw());

      String newToken = tokenAtIndex(newSnap, 0);
      ToolResultParser.Snapshot continueEdit =
          ToolResultParser.parse(
              tk.compiler.editDocument(
                  docId,
                  List.of(
                      Map.of("op", "replace_text", "anchor", newToken, "find", "初稿", "text", "改后")),
                  false,
                  null,
                  2));
      assertThat(continueEdit.success()).isTrue();
      assertThat(tk.session.getDocument(docId).raw()).isSameAs(current.raw());
    } finally {
      Document live = tk.session.sharedSessions().remove(docId);
      if (live != null) {
        live.close();
      }
      tk.session.sharedSessions().remove(otherId);
    }
  }

  private static boolean poiClosed(org.apache.poi.xwpf.usermodel.XWPFDocument xwpf) {
    return xwpf.getPackage() == null || xwpf.getPackage().isClosed();
  }

  // ==================== helpers ====================

  private static void assertZeroBackupRejection(
      DocxToolkit tk,
      String docId,
      Document doc,
      List<Map<String, Object>> batch,
      boolean dryRun,
      ToolResultCode expectedCode,
      AtomicInteger prepareCalls)
      throws Exception {
    int prepBefore = prepareCalls.get();
    long countBefore = tk.session.compilerWriteCount(docId);
    Long genBefore = tk.session.sharedGenerations().get(docId);
    ReadSnapshot snapBefore = tk.session.sharedReferences().readSnapshot(docId);
    Object rawBefore = doc.raw();
    String bodyXmlBefore = doc.raw().getDocument().getBody().xmlText();

    ToolResultParser.Snapshot parsed =
        ToolResultParser.parse(tk.compiler.editDocument(docId, batch, dryRun, null, 1));
    assertThat(parsed.success()).isFalse();
    assertThat(parsed.code()).isEqualTo(expectedCode);
    assertThat(parsed.message()).contains("未被修改");
    assertThat(prepareCalls.get()).isEqualTo(prepBefore);
    assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(countBefore);
    assertThat(tk.session.sharedGenerations().get(docId)).isEqualTo(genBefore);
    assertThat(tk.session.sharedReferences().readSnapshot(docId)).isSameAs(snapBefore);
    assertThat(doc.raw()).isSameAs(rawBefore);
    assertThat(doc.raw().getDocument().getBody().xmlText()).isEqualTo(bodyXmlBefore);
  }

  private static void assertComplexStateEquals(Document actual, Document expected)
      throws Exception {
    assertThat(structureSignature(actual)).isEqualTo(structureSignature(expected));
    assertThat(trackedSignature(actual)).isEqualTo(trackedSignature(expected));
    assertThat(trackedProjection(actual, true)).isEqualTo(trackedProjection(expected, true));
    assertThat(trackedProjection(actual, false)).isEqualTo(trackedProjection(expected, false));
    assertThat(relationsOf(actual)).isEqualTo(relationsOf(expected));
    assertThat(commentSignature(actual)).isEqualTo(commentSignature(expected));
    assertThat(headerText(actual)).isEqualTo(headerText(expected));
    assertThat(footerText(actual)).isEqualTo(footerText(expected));
  }

  private static Document saveReopen(Document doc) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    doc.save(out);
    return Docx.open(new ByteArrayInputStream(out.toByteArray()));
  }

  private static List<String> trackedProjection(Document doc, boolean accept) throws Exception {
    try (Document copy = saveReopen(doc)) {
      if (accept) {
        copy.trackedChanges().acceptAll();
      } else {
        copy.trackedChanges().rejectAll();
      }
      try (Document reopened = saveReopen(copy)) {
        return textsOf(reopened);
      }
    }
  }

  private static List<String> structureSignature(Document doc) {
    List<String> out = new ArrayList<>();
    for (Object el : doc.bodyElements()) {
      if (el instanceof Paragraph) {
        Paragraph p = (Paragraph) el;
        StringBuilder sb =
            new StringBuilder("P|text=")
                .append(p.text())
                .append("|align=")
                .append(p.alignment())
                .append("|heading=")
                .append(p.heading())
                .append("|pPr=")
                .append(p.raw().getCTP().isSetPPr() ? p.raw().getCTP().getPPr().xmlText() : "")
                .append("|runs=");
        for (Run r : p.runs()) {
          sb.append('[')
              .append(r.text())
              .append('/')
              .append(r.raw().getCTR().isSetRPr() ? r.raw().getCTR().getRPr().xmlText() : "")
              .append(']');
        }
        out.add(sb.toString());
      } else if (el instanceof Table) {
        Table t = (Table) el;
        StringBuilder sb = new StringBuilder("T|");
        t.rows()
            .forEach(
                r ->
                    sb.append(
                            r.cells().stream()
                                .map(c -> c.text())
                                .reduce((a, b) -> a + "," + b)
                                .orElse(""))
                        .append(';'));
        out.add(sb.toString());
      } else {
        out.add("E|" + el.getClass().getSimpleName());
      }
    }
    return out;
  }

  private static List<String> trackedSignature(Document doc) {
    List<String> out = new ArrayList<>();
    doc.trackedChanges()
        .list()
        .forEach(tc -> out.add(tc.type() + "|" + tc.author() + "|" + tc.id()));
    return out;
  }

  private static List<String> relationsOf(Document doc) throws Exception {
    List<String> out = new ArrayList<>();
    for (org.apache.poi.openxml4j.opc.PackageRelationship r :
        doc.raw().getPackagePart().getRelationships()) {
      out.add(r.getRelationshipType() + "->" + r.getTargetURI());
    }
    Collections.sort(out);
    return out;
  }

  private static List<String> commentSignature(Document doc) {
    List<String> out = new ArrayList<>();
    for (io.github.nondirectional.docx.core.api.comment.Comment c : doc.comments().list()) {
      out.add(
          c.id()
              + "|"
              + c.author()
              + "|"
              + c.text()
              + "|parent="
              + c.parentId().orElse("")
              + "|paraId="
              + c.paraId());
    }
    return out;
  }

  private static String headerText(Document doc) {
    return doc.header() == null ? "<null>" : doc.header().text();
  }

  private static String footerText(Document doc) {
    return doc.footer() == null ? "<null>" : doc.footer().text();
  }

  private static List<String> textsOf(Document doc) {
    List<String> out = new ArrayList<>();
    for (Paragraph p : doc.paragraphs()) {
      out.add(p.text());
    }
    return out;
  }

  private static String tokenAtIndex(ReadSnapshot rs, int index) {
    for (Map.Entry<String, ReadSnapshot.ParagraphAnchor> e : rs.paragraphs().entrySet()) {
      if (e.getValue().index() == index) {
        return e.getKey();
      }
    }
    throw new AssertionError("快照中找不到段落序号 " + index);
  }

  private static String rootCommentId(Document doc) {
    return doc.comments().list().get(0).id();
  }

  private static byte[] complexSeedBytes() throws Exception {
    try (Document seed = Docx.create()) {
      while (!seed.paragraphs().isEmpty()) {
        seed.removeParagraph(0);
      }
      Paragraph p0 = seed.addParagraph("粗体起始");
      Run extra = p0.addRun("粗体强调");
      extra.bold(true);
      extra.italic(true);
      seed.addParagraph("第二段含修订前缀");
      seed.paragraph(1).addInsertion("既有作者", "既有插入");
      seed.addParagraph("第三段保持纯文本");
      setParaId(seed.paragraph(0), "0A0B0C0D");
      seed.ensureHeader().addParagraph().addRun("基线页眉");
      seed.ensureFooter().addParagraph().addRun("基线页脚");
      String rootId = seed.paragraph(0).addComment("根审阅者", "根批注内容").id();
      // 用初始回复固定批注部件结构，再为根批注补固定 paraId 以避免随机值干扰对比。
      seed.comments().reply(rootId, "初始回复者", "初始回复内容");
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      seed.save(out);
      return out.toByteArray();
    }
  }

  private static byte[] simpleParaIdSeedBytes() throws Exception {
    try (Document seed = Docx.create()) {
      while (!seed.paragraphs().isEmpty()) {
        seed.removeParagraph(0);
      }
      seed.addParagraph("初稿段落甲");
      Paragraph p1 = seed.addParagraph("第二段无关文字");
      p1.addRun(" 尾 run");
      setParaId(seed.paragraph(0), "1A2B3C4D");
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      seed.save(out);
      return out.toByteArray();
    }
  }

  private static void setParaId(Paragraph p, String paraId) {
    org.apache.xmlbeans.XmlCursor cur = p.raw().getCTP().newCursor();
    try {
      cur.setAttributeText(PARA_ID, paraId);
    } finally {
      cur.dispose();
    }
  }

  /** 测试专用 POI 子类：可统计 close 次数、注入 close 异常，并在武装后指定第 N 次 createParagraph 中断。 */
  static class TrackingPoi extends XWPFDocument {
    int closeCalls;
    RuntimeException closeError;
    private boolean armed;
    private int createsAfterArm;
    private int failAt = -1;

    TrackingPoi(OPCPackage pkg) throws java.io.IOException {
      super(pkg);
    }

    void armCreateFailureOn(int nthAfterArm) {
      this.armed = true;
      this.createsAfterArm = 0;
      this.failAt = nthAfterArm;
    }

    @Override
    public XWPFParagraph createParagraph() {
      XWPFParagraph created = super.createParagraph();
      if (armed) {
        createsAfterArm++;
        if (createsAfterArm == failAt) {
          throw new IllegalStateException("注入：第 " + failAt + " 次建段完成后中断");
        }
      }
      return created;
    }

    @Override
    public void close() throws java.io.IOException {
      closeCalls++;
      if (closeError != null) {
        throw closeError;
      }
      super.close();
    }
  }
}
