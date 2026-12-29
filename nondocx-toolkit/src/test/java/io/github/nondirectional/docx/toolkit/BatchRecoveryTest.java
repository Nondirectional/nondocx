package io.github.nondirectional.docx.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.table.Table;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.toolkit.ref.ReadSnapshot;
import io.github.nondirectional.docx.toolkit.ref.ReferenceContext;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 第三期批次恢复故障注入、会话隔离、清理幂等与写入计数契约测试。
 *
 * <p>覆盖：写包前失败（backup_failed）、写包开始后/备用重开失败（session_invalidated）、换入 merge 失败隔离与双重关闭去重、
 * 清理异常不掩盖主结果、提交后质检/回执渲染异常不改报失败、各写工具 writeApplied 与 compilerWriteCount 矩阵。
 */
class BatchRecoveryTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void backupFailureBeforeWriteKeepsSessionUsableAndAllowsRetry() throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = "doc-bf1";
    putSimpleSession(tk.session, docId, "初稿");

    try {
      // 前批先成功一次：计数 1、代次 1。
      assertThat(editInsert(tk.compiler, docId, "前批成功")).isTrue();
      assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(1L);
      tk.compiler.readDocument(docId, null);
      ReadSnapshot snap = tk.session.sharedReferences().readSnapshot(docId);
      assertThat(snap).isNotNull();

      AtomicInteger prepareCalls = new AtomicInteger();
      tk.compiler.setBatchRecoveryFactory(
          (ctx, id, original) ->
              new BatchRecovery(ctx, id, original) {
                @Override
                void prepare() {
                  prepareCalls.incrementAndGet();
                  super.prepare();
                }

                @Override
                void beforeSerialize(Document doc) {
                  // 写包前抛错：writeStarted 仍为 false。
                  throw new IllegalStateException("写包前备份准备注入失败");
                }

                @Override
                void serialize(Document doc, OutputStream out) {
                  throw new AssertionError("beforeSerialize 失败后不应进入写包序列化");
                }
              });

      String raw =
          tk.compiler.editDocument(
              docId,
              List.of(Map.of("op", "insert", "position", "end", "block", "不应写入")),
              false,
              null,
              1);
      ToolResultParser.Snapshot parsed = ToolResultParser.parse(raw);
      assertThat(parsed.success()).isFalse();
      assertThat(parsed.code()).isEqualTo(ToolResultCode.BACKUP_FAILED);
      assertThat(parsed.message()).doesNotContain("已回滚").doesNotContain("已撤销");
      JsonNode data = MAPPER.readTree(parsed.dataText());
      assertThat(data.get("generation").asLong()).isEqualTo(1L);
      assertThat(data.get("writeApplied").asBoolean()).isFalse();
      assertThat(data.get("phase").asText()).isEqualTo("backup");

      // 句柄、代次、读取快照、前批计数均不变，正文未变。
      assertThat(tk.session.getDocument(docId)).isNotNull();
      assertThat(tk.session.sharedGenerations().get(docId)).isEqualTo(1L);
      assertThat(tk.session.sharedReferences().readSnapshot(docId)).isSameAs(snap);
      assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(1L);
      assertThat(texts(tk.session.getDocument(docId))).doesNotContain("不应写入");
      assertThat(prepareCalls.get()).isEqualTo(1);

      // 恢复默认工厂后，同一读取快照下的正常编辑可直接成功。
      tk.compiler.setBatchRecoveryFactory(null);
      assertThat(editInsert(tk.compiler, docId, "恢复后重试成功")).isTrue();
      assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(2L);
    } finally {
      tk.compiler.setBatchRecoveryFactory(null);
      tk.session.sharedSessions().remove(docId).close();
    }
  }

  @Test
  void writeStartedFailureInvalidatesSessionAndBlocksFurtherOpsAndSave(@TempDir Path temp)
      throws Exception {
    byte[] seed = seedBytes("初稿");
    Path diskTarget = temp.resolve("target.docx");
    Files.write(diskTarget, seed);
    byte[] diskBefore = Files.readAllBytes(diskTarget);

    SessionTools session = new SessionTools();
    String docId = "doc-bf2";
    CountingPoi poi = new CountingPoi(OPCPackage.open(new ByteArrayInputStream(seed)));
    Document original = new Document(poi);
    session.sharedSessions().put(docId, original);
    session.sharedGenerations().put(docId, 1L);
    CompilerTools tools =
        new CompilerTools(
            session.sharedSessions(),
            new AtomicInteger(1),
            session.sharedReferences(),
            session.sharedGenerations(),
            new QualityCheckTools(
                session.sharedSessions(),
                new AtomicInteger(1),
                session.sharedReferences(),
                session.sharedGenerations()),
            session.sharedWriteTracker());

    AtomicInteger businessAttempt = new AtomicInteger();
    tools.setBatchRecoveryFactory(
        (ctx, id, orig) ->
            new BatchRecovery(ctx, id, orig) {
              @Override
              void serialize(Document doc, OutputStream out) {
                try {
                  out.write(new byte[] {80, 75, 3, 4});
                  out.flush();
                } catch (IOException e) {
                  throw new IllegalStateException(e);
                }
                // 已写部分字节、writeStarted=true 之后抛错。
                throw new IllegalStateException("写包中途注入失败");
              }
            });

    String raw =
        tools.editDocument(
            docId,
            List.of(Map.of("op", "insert", "position", "end", "block", "业务写入不应执行")),
            false,
            null,
            1);
    ToolResultParser.Snapshot parsed = ToolResultParser.parse(raw);
    assertInvalidatedEnvelope(parsed, "backup", false);

    // 句柄已从会话移除，业务 op 未执行，原 POI 树已关闭，计数清理。
    assertThat(session.getDocument(docId)).isNull();
    assertThat(session.sharedGenerations()).doesNotContainKey(docId);
    assertThat(poi.closeCalls).isEqualTo(1);
    assertThat(poiClosed(poi)).isTrue();
    assertThat(session.sharedReferences().readSnapshot(docId)).isNull();
    assertThat(businessAttempt).hasValue(0);

    // 后续 edit/fill/read/save 全部不可用，磁盘目标文件字节逐字节不变。
    assertThat(
            ToolResultParser.parse(
                    tools.editDocument(
                        docId,
                        List.of(Map.of("op", "insert", "position", "end", "block", "x")),
                        false,
                        null,
                        null))
                .success())
        .isFalse();
    assertThat(ToolResultParser.parse(tools.fillTemplate(docId, Map.of("k", "v"), null)).success())
        .isFalse();
    assertThat(ToolResultParser.parse(tools.readDocument(docId, null)).success()).isFalse();
    ToolResultParser.Snapshot saveSnap =
        ToolResultParser.parse(session.saveDocx(docId, diskTarget.toString()));
    assertThat(saveSnap.success()).isFalse();
    assertThat(Files.readAllBytes(diskTarget)).isEqualTo(diskBefore);
  }

  @Test
  void standbyReopenFailureWithCorruptBytesInvalidatesSession() throws Exception {
    byte[] seed = seedBytes("初稿");
    SessionTools session = new SessionTools();
    String docId = "doc-bf3";
    CountingPoi poi = new CountingPoi(OPCPackage.open(new ByteArrayInputStream(seed)));
    session.sharedSessions().put(docId, new Document(poi));
    session.sharedGenerations().put(docId, 1L);
    CompilerTools tools =
        new CompilerTools(
            session.sharedSessions(),
            new AtomicInteger(1),
            session.sharedReferences(),
            session.sharedGenerations(),
            new QualityCheckTools(
                session.sharedSessions(),
                new AtomicInteger(1),
                session.sharedReferences(),
                session.sharedGenerations()),
            session.sharedWriteTracker());

    tools.setBatchRecoveryFactory(
        (ctx, id, orig) ->
            new BatchRecovery(ctx, id, orig) {
              @Override
              Document openStandby(byte[] bytes) {
                // 返回损坏字节交给默认 Docx.open 重开，触发真实重开失败。
                return super.openStandby(new byte[] {1, 2, 3, 4, 5});
              }
            });

    ToolResultParser.Snapshot parsed =
        ToolResultParser.parse(
            tools.editDocument(
                docId,
                List.of(Map.of("op", "insert", "position", "end", "block", "乙")),
                false,
                null,
                1));
    assertInvalidatedEnvelope(parsed, "backup", false);
    assertThat(session.getDocument(docId)).isNull();
    assertThat(poi.closeCalls).isEqualTo(1);
    assertThat(tools.readDocument(docId, null)).isNotBlank();
    assertThat(ToolResultParser.parse(tools.readDocument(docId, null)).success()).isFalse();
  }

  @Test
  void rollbackMergeFailureInvalidatesAndClosesOriginalAndStandbyExactlyOnce() throws Exception {
    byte[] seed = seedBytes("初稿");
    FailingMergeMap gens = new FailingMergeMap();
    Map<String, Document> sessions = new HashMap<>();
    ReferenceContext refs = new ReferenceContext();
    CountingPoi originalPoi = new CountingPoi(OPCPackage.open(new ByteArrayInputStream(seed)));
    sessions.put("doc-m1", new Document(originalPoi));
    gens.put("doc-m1", 1L);

    CompilerTools tools =
        new CompilerTools(
            sessions,
            new AtomicInteger(1),
            refs,
            gens,
            new QualityCheckTools(sessions, new AtomicInteger(1), refs, gens),
            new CompilerWriteTracker());

    RecordingRecoveryFactory factory = new RecordingRecoveryFactory();
    tools.setBatchRecoveryFactory(factory);

    // 先让业务执行在第二条 op 失败，同时令 replaceSessionDocument 的 generations.merge 抛错。
    originalPoi.armCreateFailureOn(2);
    gens.failMerge = true;

    ToolResultParser.Snapshot parsed =
        ToolResultParser.parse(
            tools.editDocument(
                "doc-m1",
                List.of(
                    Map.of("op", "insert", "position", "end", "block", "第一条"),
                    Map.of("op", "insert", "position", "end", "block", "第二条")),
                false,
                null,
                1));

    assertInvalidatedEnvelope(parsed, "recover", true);
    JsonNode data = MAPPER.readTree(parsed.dataText());
    assertThat(data.has("generation")).isFalse();
    assertThat(parsed.message()).doesNotContain("已恢复").doesNotContain("已回滚").doesNotContain("未被修改");

    // sessions 中的半换入树也被隔离移除。
    assertThat(sessions.get("doc-m1")).isNull();
    assertThat(gens).doesNotContainKey("doc-m1");

    // 原树 close 恰好 1 次；备用树 closeQuietly 恰好 1 次且底层 POI 包已关闭。
    assertThat(originalPoi.closeCalls).isEqualTo(1);
    CloseRecordingRecovery probe = factory.last;
    Document standby = probe.standbyDocument();
    assertThat(standby).isNotNull();
    assertThat(probe.closeCallsOf(standby)).isEqualTo(1);
    assertThat(poiClosed(standby.raw())).isTrue();
  }

  @Test
  void cleanupExceptionsDoNotBlockRemainingCleanupOrOverrideMainResult() throws Exception {
    byte[] seed = seedBytes("初稿");
    // 1) 原树 close 抛异常：rollback 换血仍成功返回 batch_rolled_back，且原树 close 只被调 1 次。
    {
      DocxToolkit tk = new DocxToolkit();
      CountingPoi poi = new CountingPoi(OPCPackage.open(new ByteArrayInputStream(seed)));
      poi.closeError = new IllegalStateException("旧树 close 注入异常");
      tk.session.sharedSessions().put("doc-c1", new Document(poi));
      tk.session.sharedGenerations().put("doc-c1", 1L);
      try {
        poi.armCreateFailureOn(2);
        ToolResultParser.Snapshot parsed =
            ToolResultParser.parse(
                tk.compiler.editDocument(
                    "doc-c1",
                    List.of(
                        Map.of("op", "insert", "position", "end", "block", "一"),
                        Map.of("op", "insert", "position", "end", "block", "二")),
                    false,
                    null,
                    1));
        assertThat(parsed.code()).isEqualTo(ToolResultCode.BATCH_ROLLED_BACK);
        assertThat(poi.closeCalls).isEqualTo(1);
        assertThat(poiClosed(tk.session.getDocument("doc-c1").raw())).isFalse();
      } finally {
        tk.session.sharedSessions().remove("doc-c1").close();
      }
    }

    // 2) 恢复换入 merge 失败 + close 抛异常 + generations.remove 抛异常：仍返回 session_invalidated，
    //    且 sessions/writeTracker/references 其余清理照做（ReferenceContext 为 final 不可子类化，故用自定义 Map remove
    // 注入）。
    {
      Map<String, Document> sessions = new HashMap<>();
      FailingRemoveMap gens = new FailingRemoveMap();
      ReferenceContext refs = new ReferenceContext();
      CountingPoi poi = new CountingPoi(OPCPackage.open(new ByteArrayInputStream(seed)));
      poi.closeError = new IllegalStateException("close 必抛异常");
      sessions.put("doc-c2", new Document(poi));
      gens.put("doc-c2", 1L);

      CompilerTools tools =
          new CompilerTools(
              sessions,
              new AtomicInteger(1),
              refs,
              gens,
              new QualityCheckTools(sessions, new AtomicInteger(1), refs, gens),
              new CompilerWriteTracker());
      tools.setBatchRecoveryFactory((ctx, id, orig) -> new BatchRecovery(ctx, id, orig));

      poi.armCreateFailureOn(2);
      gens.failMerge = true;
      gens.failRemove = true;

      String raw =
          tools.editDocument(
              "doc-c2",
              List.of(
                  Map.of("op", "insert", "position", "end", "block", "一"),
                  Map.of("op", "insert", "position", "end", "block", "二")),
              false,
              null,
              1);
      ToolResultParser.Snapshot parsed = ToolResultParser.parse(raw);
      assertThat(parsed.code()).isEqualTo(ToolResultCode.SESSION_INVALIDATED);
      assertThat(sessions.get("doc-c2")).isNull();
      assertThat(poi.closeCalls).isEqualTo(1);
      assertThat(tools.writeTracker.count("doc-c2")).isZero();
      assertThat(refs.readSnapshot("doc-c2")).isNull();
    }
  }

  @Test
  void createSwapFailureIsSessionInvalidatedNotCompileFailureAndOldCloseErrorIgnored()
      throws Exception {
    byte[] seed = seedBytes("旧内容");
    // 1) create 换入 merge 失败 → session_invalidated，原树与候选树各关一次，不含 generation。
    {
      FailingMergeMap gens = new FailingMergeMap();
      RecordingSessionsMap sessions = new RecordingSessionsMap();
      ReferenceContext refs = new ReferenceContext();
      CountingPoi oldPoi = new CountingPoi(OPCPackage.open(new ByteArrayInputStream(seed)));
      sessions.put("doc-cs", new Document(oldPoi));
      gens.put("doc-cs", 1L);
      CompilerTools tools =
          new CompilerTools(
              sessions,
              new AtomicInteger(1),
              refs,
              gens,
              new QualityCheckTools(sessions, new AtomicInteger(1), refs, gens),
              new CompilerWriteTracker());

      gens.failMerge = true;
      ToolResultParser.Snapshot parsed =
          ToolResultParser.parse(tools.createDocument("doc-cs", "# 新标题\n\n正文", "plain"));
      assertThat(parsed.success()).isFalse();
      assertThat(parsed.code()).isEqualTo(ToolResultCode.SESSION_INVALIDATED);
      assertThat(parsed.message()).doesNotContain("编译失败").doesNotContain("未被修改");
      JsonNode data = MAPPER.readTree(parsed.dataText());
      assertThat(data.has("generation")).isFalse();
      assertThat(data.get("writeApplied").asBoolean()).isFalse();
      assertThat(sessions.get("doc-cs")).isNull();
      assertThat(oldPoi.closeCalls).isEqualTo(1);
      assertThat(sessions.lastPut).isNotNull();
      assertThat(poiClosed(sessions.lastPut.raw())).isTrue();
    }

    // 2) create 编译失败 → 原 INVALID_ARGUMENT“编译失败”/参数回执，不换代、不计数、不关原树。
    {
      DocxToolkit tk = new DocxToolkit();
      CountingPoi oldPoi = new CountingPoi(OPCPackage.open(new ByteArrayInputStream(seed)));
      tk.session.sharedSessions().put("doc-cc", new Document(oldPoi));
      tk.session.sharedGenerations().put("doc-cc", 1L);
      try {
        String raw = tk.compiler.createDocument("doc-cc", null, "plain");
        ToolResultParser.Snapshot parsed = ToolResultParser.parse(raw);
        assertThat(parsed.success()).isFalse();
        assertThat(parsed.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
        assertThat(tk.session.sharedGenerations().get("doc-cc")).isEqualTo(1L);
        assertThat(oldPoi.closeCalls).isZero();
        assertThat(tk.session.compilerWriteCount("doc-cc")).isZero();
      } finally {
        tk.session.sharedSessions().remove("doc-cc").close();
      }
    }

    // 3) create 发布时旧树 close 抛错：仍返回成功、generation+1、writeApplied=true、计数 +1。
    {
      DocxToolkit tk = new DocxToolkit();
      CountingPoi oldPoi = new CountingPoi(OPCPackage.open(new ByteArrayInputStream(seed)));
      oldPoi.closeError = new IllegalStateException("旧树 close 失败注入");
      tk.session.sharedSessions().put("doc-cok", new Document(oldPoi));
      tk.session.sharedGenerations().put("doc-cok", 1L);
      try {
        ToolResultParser.Snapshot parsed =
            ToolResultParser.parse(tk.compiler.createDocument("doc-cok", "# 新标题\n\n正文", "plain"));
        assertThat(parsed.success()).isTrue();
        JsonNode data = MAPPER.readTree(parsed.dataText());
        assertThat(data.get("generation").asLong()).isEqualTo(2L);
        assertThat(data.get("writeApplied").asBoolean()).isTrue();
        assertThat(oldPoi.closeCalls).isEqualTo(1);
        assertThat(tk.session.compilerWriteCount("doc-cok")).isEqualTo(1L);
      } finally {
        tk.session.sharedSessions().remove("doc-cok").close();
      }
    }
  }

  @Test
  void postCommitQualityAndReceiptRenderingFailuresNeverReportCommittedWriteAsFailure()
      throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = "doc-pc";
    putSimpleSession(tk.session, docId, "值 {{k}} 与纯文本");

    try {
      // 质检执行器崩溃：非阻断，edit/fill/create 均成功。
      tk.compiler.setQualityRunner(
          doc -> {
            throw new IllegalStateException("质检崩溃注入");
          });
      assertThat(editInsert(tk.compiler, docId, "质检崩溃下成功")).isTrue();
      assertThat(
              MAPPER
                  .readTree(
                      ToolResultParser.parse(
                              tk.compiler.editDocument(
                                  docId,
                                  List.of(
                                      Map.of("op", "insert", "position", "end", "block", "再一段")),
                                  false,
                                  null,
                                  null))
                          .dataText())
                  .get("writeApplied")
                  .asBoolean())
          .isTrue();
      tk.compiler.setQualityRunner(null);

      // 回执渲染器恒抛异常：edit 已提交写入仍返回 success=true、writeApplied=true，计数准确。
      tk.compiler.setResultRenderer(
          r -> {
            throw new IllegalStateException("回执渲染注入异常");
          });
      String editRaw =
          tk.compiler.editDocument(
              docId,
              List.of(Map.of("op", "insert", "position", "end", "block", "渲染崩溃下写入")),
              false,
              null,
              null);
      ToolResultParser.Snapshot editParsed = ToolResultParser.parse(editRaw);
      assertThat(editParsed.success()).isTrue();
      assertThat(MAPPER.readTree(editParsed.dataText()).get("writeApplied").asBoolean()).isTrue();
      long afterEditCount = tk.session.compilerWriteCount(docId);
      assertThat(texts(tk.session.getDocument(docId))).contains("渲染崩溃下写入");

      // fill 在回执渲染崩溃下仍成功且 writeApplied 准确（纯缺键为 false，计数不变）。
      String fillAppliedRaw = tk.compiler.fillTemplate(docId, Map.of("k", "已填"), null);
      ToolResultParser.Snapshot fillApplied = ToolResultParser.parse(fillAppliedRaw);
      assertThat(fillApplied.success()).isTrue();
      assertThat(MAPPER.readTree(fillApplied.dataText()).get("writeApplied").asBoolean()).isTrue();
      assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(afterEditCount + 1);

      String fillMissingRaw = tk.compiler.fillTemplate(docId, Map.of("不存在键", "x"), null);
      ToolResultParser.Snapshot fillMissing = ToolResultParser.parse(fillMissingRaw);
      assertThat(fillMissing.success()).isTrue();
      assertThat(MAPPER.readTree(fillMissing.dataText()).get("writeApplied").asBoolean()).isFalse();
      assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(afterEditCount + 1);

      // create 在回执渲染崩溃下仍成功、代次 +1、计数 +1。
      Long genBefore = tk.session.sharedGenerations().get(docId);
      ToolResultParser.Snapshot createParsed =
          ToolResultParser.parse(tk.compiler.createDocument(docId, "新文档正文", "plain"));
      assertThat(createParsed.success()).isTrue();
      assertThat(MAPPER.readTree(createParsed.dataText()).get("writeApplied").asBoolean()).isTrue();
      assertThat(tk.session.sharedGenerations().get(docId)).isEqualTo(genBefore + 1);
      assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(afterEditCount + 2);
    } finally {
      tk.compiler.setResultRenderer(null);
      tk.compiler.setQualityRunner(null);
      tk.session.sharedSessions().remove(docId).close();
    }
  }

  @Test
  void compilerWriteCountAndWriteAppliedCoverAllBranches() throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = "doc-wc";
    putSimpleSession(tk.session, docId, "原样粗体 {{known}} {{missing}}");

    try {
      assertThat(tk.session.compilerWriteCount(docId)).isZero();

      // 1) 预演成功：writeApplied=false、计数 0、快照保留。
      tk.compiler.readDocument(docId, null);
      ReadSnapshot snap = tk.session.sharedReferences().readSnapshot(docId);
      ToolResultParser.Snapshot dry =
          ToolResultParser.parse(
              tk.compiler.editDocument(
                  docId,
                  List.of(Map.of("op", "insert", "position", "end", "block", "预演")),
                  true,
                  null,
                  1));
      assertThat(dry.success()).isTrue();
      assertThat(MAPPER.readTree(dry.dataText()).get("writeApplied").asBoolean()).isFalse();
      assertThat(tk.session.compilerWriteCount(docId)).isZero();
      assertThat(tk.session.sharedReferences().readSnapshot(docId)).isSameAs(snap);

      // 2) 预检拒绝：计数 0、快照保留。
      // 另用干净句柄统计精确计数。
      String cleanId = "doc-wc-clean";
      putSimpleSession(tk.session, cleanId, "原样文本");
      try {
        assertThat(tk.session.compilerWriteCount(cleanId)).isZero();
        // 预检拒绝（坏 author U+3000）
        assertThat(
                ToolResultParser.parse(
                        tk.compiler.editDocument(
                            cleanId,
                            List.of(
                                Map.of("op", "header.set_text", "text", "页眉"),
                                Map.of(
                                    "op",
                                    "comment.add",
                                    "anchor",
                                    "p0@" + "0".repeat(16),
                                    "text",
                                    "t",
                                    "author",
                                    "\u3000")),
                            false,
                            null,
                            null))
                    .success())
            .isFalse();
        assertThat(tk.session.compilerWriteCount(cleanId)).isZero();

        // 正式 edit 无位置 insert +1。
        assertThat(editInsert(tk.compiler, cleanId, "无位置插入")).isTrue();
        assertThat(tk.session.compilerWriteCount(cleanId)).isEqualTo(1L);

        // 与原值相同的 set_style bold 也 +1。
        tk.compiler.readDocument(cleanId, null);
        ReadSnapshot rs = tk.session.sharedReferences().readSnapshot(cleanId);
        String p0 = tokenOf(rs, 0);
        ToolResultParser.Snapshot style =
            ToolResultParser.parse(
                tk.compiler.editDocument(
                    cleanId,
                    List.of(Map.of("op", "set_style", "anchor", p0, "bold", true)),
                    false,
                    null,
                    1));
        assertThat(style.success()).isTrue();
        assertThat(MAPPER.readTree(style.dataText()).get("writeApplied").asBoolean()).isTrue();
        assertThat(tk.session.compilerWriteCount(cleanId)).isEqualTo(2L);

        // create_document 成功 +1 且换代，编译失败 +0。
        ToolResultParser.Snapshot created =
            ToolResultParser.parse(tk.compiler.createDocument(cleanId, "# 标题\n\n新正文", "plain"));
        assertThat(created.success()).isTrue();
        assertThat(MAPPER.readTree(created.dataText()).get("writeApplied").asBoolean()).isTrue();
        assertThat(tk.session.compilerWriteCount(cleanId)).isEqualTo(3L);
        Long genAfterCreate = tk.session.sharedGenerations().get(cleanId);
        assertThat(
                ToolResultParser.parse(tk.compiler.createDocument(cleanId, "   \n", "plain"))
                    .success())
            .isFalse();
        assertThat(tk.session.compilerWriteCount(cleanId)).isEqualTo(3L);
        assertThat(tk.session.sharedGenerations().get(cleanId)).isEqualTo(genAfterCreate);

        // 甲批成功（+1）后乙批失败恢复：计数保留，代次 +1。
        tk.compiler.readDocument(cleanId, null);
        long beforeA = tk.session.compilerWriteCount(cleanId);
        assertThat(editInsert(tk.compiler, cleanId, "甲批")).isTrue();
        assertThat(tk.session.compilerWriteCount(cleanId)).isEqualTo(beforeA + 1);
      } finally {
        tk.session.sharedSessions().remove(cleanId).close();
      }

      // 独立构造带 XWPFDocument 子类的共享会话验证失败批计数不新增。
      {
        String failId = "doc-wc-fail";
        CountingPoi poi =
            new CountingPoi(OPCPackage.open(new ByteArrayInputStream(seedBytes("初稿"))));
        tk.session.sharedSessions().put(failId, new Document(poi));
        tk.session.sharedGenerations().put(failId, 1L);
        CompilerTools sharedTools =
            new CompilerTools(
                tk.session.sharedSessions(),
                new AtomicInteger(1),
                tk.session.sharedReferences(),
                tk.session.sharedGenerations(),
                new QualityCheckTools(
                    tk.session.sharedSessions(),
                    new AtomicInteger(1),
                    tk.session.sharedReferences(),
                    tk.session.sharedGenerations()),
                tk.session.sharedWriteTracker());
        assertThat(editInsert(sharedTools, failId, "前批甲")).isTrue();
        assertThat(tk.session.compilerWriteCount(failId)).isEqualTo(1L);
        poi.armCreateFailureOn(1);
        ToolResultParser.Snapshot failedB =
            ToolResultParser.parse(
                sharedTools.editDocument(
                    failId,
                    List.of(
                        Map.of("op", "insert", "position", "end", "block", "乙批一"),
                        Map.of("op", "insert", "position", "end", "block", "乙批二")),
                    false,
                    null,
                    1));
        assertThat(failedB.code()).isEqualTo(ToolResultCode.BATCH_ROLLED_BACK);
        assertThat(tk.session.compilerWriteCount(failId)).isEqualTo(1L);
        assertThat(tk.session.sharedGenerations().get(failId)).isEqualTo(2L);
        tk.session.sharedSessions().remove(failId).close();
      }

      // 模板填充计数矩阵：真实改写 +1、空列表删行 +1、纯缺键未写入 +0、零命中 +0（后两者也清快照）。
      String fillId = "doc-wc-fill";
      try (Document doc = Docx.create()) {
        while (!doc.paragraphs().isEmpty()) {
          doc.removeParagraph(0);
        }
        doc.addParagraph("值 {{a}}");
        doc.addParagraph("缺键 {{missing}}");
        Table t = doc.addTable();
        t.addRow().addCell().text("表头");
        t.addRow().addCell().text("{{#items}}{{name}}");
        tk.session.sharedSessions().put(fillId, doc);
        tk.session.sharedGenerations().put(fillId, 1L);

        long baseCount = tk.session.compilerWriteCount(fillId);
        tk.compiler.readDocument(fillId, null);
        ToolResultParser.Snapshot realWrite =
            ToolResultParser.parse(tk.compiler.fillTemplate(fillId, Map.of("a", "已改"), 1));
        assertThat(realWrite.success()).isTrue();
        assertThat(MAPPER.readTree(realWrite.dataText()).get("writeApplied").asBoolean()).isTrue();
        assertThat(tk.session.compilerWriteCount(fillId)).isEqualTo(baseCount + 1);
        assertThat(tk.session.sharedReferences().readSnapshot(fillId)).isNull();

        int rowsBefore = doc.tables().get(0).rows().size();
        tk.compiler.readDocument(fillId, null);
        ToolResultParser.Snapshot dropRow =
            ToolResultParser.parse(tk.compiler.fillTemplate(fillId, Map.of("items", List.of()), 1));
        assertThat(dropRow.success()).isTrue();
        JsonNode dropData = MAPPER.readTree(dropRow.dataText());
        assertThat(dropData.get("writeApplied").asBoolean()).isTrue();
        assertThat(dropData.get("rowsExpanded").asInt()).isZero();
        assertThat(dropData.get("paragraphsDropped").asInt()).isZero();
        assertThat(doc.tables().get(0).rows().size()).isEqualTo(rowsBefore - 1);
        assertThat(tk.session.compilerWriteCount(fillId)).isEqualTo(baseCount + 2);

        // 纯缺键：只有 warning 无写入 → writeApplied=false、计数不变、快照清除。
        tk.compiler.readDocument(fillId, null);
        ReadSnapshot beforeMissing = tk.session.sharedReferences().readSnapshot(fillId);
        assertThat(beforeMissing).isNotNull();
        ToolResultParser.Snapshot missingOnly =
            ToolResultParser.parse(tk.compiler.fillTemplate(fillId, Map.of("other", "v"), 1));
        assertThat(missingOnly.success()).isTrue();
        assertThat(MAPPER.readTree(missingOnly.dataText()).get("writeApplied").asBoolean())
            .isFalse();
        assertThat(tk.session.compilerWriteCount(fillId)).isEqualTo(baseCount + 2);
        assertThat(tk.session.sharedReferences().readSnapshot(fillId)).isNull();

        // 零命中无占位符文档：writeApplied=false、计数不变、快照清除。
        String plainId = "doc-wc-plain";
        putSimpleSession(tk.session, plainId, "完全没有占位符");
        try {
          tk.compiler.readDocument(plainId, null);
          ToolResultParser.Snapshot zeroHit =
              ToolResultParser.parse(tk.compiler.fillTemplate(plainId, Map.of("other", "v"), 1));
          assertThat(zeroHit.success()).isTrue();
          assertThat(MAPPER.readTree(zeroHit.dataText()).get("writeApplied").asBoolean()).isFalse();
          assertThat(tk.session.compilerWriteCount(plainId)).isZero();
          assertThat(tk.session.sharedReferences().readSnapshot(plainId)).isNull();
        } finally {
          tk.session.sharedSessions().remove(plainId).close();
        }
      } finally {
        tk.session.sharedSessions().remove(fillId);
      }
    } finally {
      tk.session.sharedSessions().remove(docId).close();
    }
  }

  @Test
  void editFallbackRuntimeExceptionAndFillPrechecksDoZeroBackupsOrFalseRollback() throws Exception {
    DocxToolkit tk = new DocxToolkit();
    String docId = "doc-fb";
    putSimpleSession(tk.session, docId, "保留内容");
    tk.compiler.readDocument(docId, null);
    ReadSnapshot snap = tk.session.sharedReferences().readSnapshot(docId);

    // 1) edit 兜底分支：prepare 抛未包装普通 RuntimeException（非 BackupFailureException）→ 不谎报回滚，返回
    // INVALID_ARGUMENT，原会话不变。
    // 覆写 prepare 先 super.prepare() 再抛普通 RuntimeException：此时 standby 已就绪，
    // 走 editDocument 兜底 catch → discardStandbyQuietly() 必须把它关闭，且绝不谎报已回滚。
    final Document[] standbyRef = new Document[1];
    tk.compiler.setBatchRecoveryFactory(
        (ctx, id, original) ->
            new BatchRecovery(ctx, id, original) {
              @Override
              void prepare() {
                super.prepare();
                standbyRef[0] = standbyDocument();
                throw new IllegalStateException("未包装准备意外异常");
              }
            });
    ToolResultParser.Snapshot fallback =
        ToolResultParser.parse(
            tk.compiler.editDocument(
                docId,
                List.of(Map.of("op", "insert", "position", "end", "block", "不应写入")),
                false,
                null,
                1));
    assertThat(fallback.success()).isFalse();
    assertThat(fallback.code()).isEqualTo(ToolResultCode.INVALID_ARGUMENT);
    assertThat(fallback.message())
        .doesNotContain("已撤销")
        .doesNotContain("已回滚")
        .doesNotContain("部分修改");
    assertThat(tk.session.getDocument(docId).paragraphs().get(0).text()).isEqualTo("保留内容");
    assertThat(tk.session.sharedReferences().readSnapshot(docId)).isSameAs(snap);
    assertThat(tk.session.compilerWriteCount(docId)).isZero();
    assertThat(standbyRef[0]).isNotNull();
    assertThat(poiClosed(standbyRef[0].raw())).isTrue();

    // 2) fill 前置参数/代次拒绝：0 备份、保留快照与计数。
    AtomicInteger prepares = new AtomicInteger();
    tk.compiler.setBatchRecoveryFactory(
        (ctx, id, original) ->
            new BatchRecovery(ctx, id, original) {
              @Override
              void prepare() {
                prepares.incrementAndGet();
                super.prepare();
              }
            });
    assertThat(ToolResultParser.parse(tk.compiler.fillTemplate(docId, Map.of(), null)).code())
        .isEqualTo(ToolResultCode.INVALID_ARGUMENT);
    assertThat(ToolResultParser.parse(tk.compiler.fillTemplate(docId, null, null)).code())
        .isEqualTo(ToolResultCode.INVALID_ARGUMENT);
    assertThat(ToolResultParser.parse(tk.compiler.fillTemplate(docId, Map.of("a", "b"), 99)).code())
        .isEqualTo(ToolResultCode.GENERATION_MISMATCH);
    assertThat(prepares.get()).isZero();
    assertThat(tk.session.sharedReferences().readSnapshot(docId)).isSameAs(snap);
    assertThat(tk.session.compilerWriteCount(docId)).isZero();

    // 3) fill 恢复换入失败（merge 失败）：session_invalidated（phase=recover、无 generation、无 opIndex）。
    tk.compiler.setBatchRecoveryFactory(null);
    tk.session.sharedGenerations().put(docId, 1L);
    // 使用自定义 gens merge 失败构造独立 CompilerTools 验证 fill 的 session_invalidated 回执。
    Map<String, Document> sessions = new HashMap<>(tk.session.sharedSessions());
    FailingMergeMap gens = new FailingMergeMap();
    gens.put(docId, 1L);
    ReferenceContext refs = new ReferenceContext();
    refs.publishReadSnapshot(snap);
    CompilerTools failFillTools =
        new CompilerTools(
            sessions,
            new AtomicInteger(1),
            refs,
            gens,
            new QualityCheckTools(sessions, new AtomicInteger(1), refs, gens),
            new CompilerWriteTracker());
    Object fault =
        new Object() {
          @Override
          public String toString() {
            throw new IllegalStateException("fill 值异常");
          }
        };
    gens.failMerge = true;
    // 文档里有 {{a}} 才先触发求值抛错；putSimpleSession 的文档含 "保留内容"，改用占位符文档。
    try (Document tpl = Docx.create()) {
      tpl.addParagraph("{{a}}");
      sessions.put(docId, tpl);
      ToolResultParser.Snapshot invalid =
          ToolResultParser.parse(failFillTools.fillTemplate(docId, Map.of("a", fault), 1));
      assertThat(invalid.code()).isEqualTo(ToolResultCode.SESSION_INVALIDATED);
      JsonNode data = MAPPER.readTree(invalid.dataText());
      assertThat(data.get("phase").asText()).isEqualTo("recover");
      assertThat(data.has("generation")).isFalse();
      assertThat(data.has("opIndex")).isFalse();
      assertThat(sessions.get(docId)).isNull();
    } finally {
      tk.compiler.setBatchRecoveryFactory(null);
      tk.session.sharedSessions().remove(docId).close();
    }
  }

  private static boolean poiClosed(org.apache.poi.xwpf.usermodel.XWPFDocument xwpf) {
    return xwpf.getPackage() == null || xwpf.getPackage().isClosed();
  }

  // ==================== helpers ====================

  private static void assertInvalidatedEnvelope(
      ToolResultParser.Snapshot parsed, String phase, boolean allowOpIndex) throws Exception {
    assertThat(parsed.success()).isFalse();
    assertThat(parsed.code()).isEqualTo(ToolResultCode.SESSION_INVALIDATED);
    assertThat(parsed.message())
        .contains("会话已失效")
        .doesNotContain("已恢复")
        .doesNotContain("已回滚")
        .doesNotContain("未被修改");
    JsonNode data = MAPPER.readTree(parsed.dataText());
    assertThat(data.get("writeApplied").asBoolean()).isFalse();
    assertThat(data.get("phase").asText()).isEqualTo(phase);
    assertThat(data.has("generation")).isFalse();
    if (!allowOpIndex) {
      assertThat(data.has("opIndex")).isFalse();
    }
  }

  private static boolean editInsert(CompilerTools tools, String docId, String text) {
    ToolResultParser.Snapshot parsed =
        ToolResultParser.parse(
            tools.editDocument(
                docId,
                List.of(Map.of("op", "insert", "position", "end", "block", text)),
                false,
                null,
                null));
    return parsed != null && parsed.success();
  }

  private static void putSimpleSession(SessionTools session, String docId, String text)
      throws Exception {
    byte[] bytes = seedBytes(text);
    Document doc = Docx.open(new ByteArrayInputStream(bytes));
    session.sharedSessions().put(docId, doc);
    session.sharedGenerations().put(docId, 1L);
  }

  private static byte[] seedBytes(String... texts) throws Exception {
    try (Document doc = Docx.create()) {
      while (!doc.paragraphs().isEmpty()) {
        doc.removeParagraph(0);
      }
      for (String t : texts) {
        doc.addParagraph(t);
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      doc.save(out);
      return out.toByteArray();
    }
  }

  private static List<String> texts(Document doc) {
    List<String> out = new ArrayList<>();
    for (Paragraph p : doc.paragraphs()) {
      out.add(p.text());
    }
    return out;
  }

  private static String tokenOf(ReadSnapshot rs, int index) {
    for (Map.Entry<String, ReadSnapshot.ParagraphAnchor> e : rs.paragraphs().entrySet()) {
      if (e.getValue().index() == index) {
        return e.getKey();
      }
    }
    throw new AssertionError("无段落 token index=" + index);
  }

  // ==================== 测试辅助类 ====================

  private static class CloseRecordingRecovery extends BatchRecovery {
    private final Map<Object, Integer> closeCalls = new IdentityHashMap<>();

    CloseRecordingRecovery(ToolkitToolContext context, String docId, Document original) {
      super(context, docId, original);
    }

    @Override
    void closeQuietly(Document doc) {
      if (doc != null) {
        Object key = doc.raw();
        Integer prev = closeCalls.get(key);
        closeCalls.put(key, prev == null ? 1 : prev + 1);
      }
      super.closeQuietly(doc);
    }

    int closeCallsOf(Document doc) {
      Integer n = closeCalls.get(doc.raw());
      return n == null ? 0 : n;
    }
  }

  private static final class RecordingRecoveryFactory
      implements CompilerTools.BatchRecoveryFactory {
    CloseRecordingRecovery last;

    @Override
    public BatchRecovery create(ToolkitToolContext context, String docId, Document original) {
      last = new CloseRecordingRecovery(context, docId, original);
      return last;
    }
  }

  private static class FailingMergeMap extends HashMap<String, Long> {
    boolean failMerge;

    @Override
    public Long merge(
        String key,
        Long value,
        BiFunction<? super Long, ? super Long, ? extends Long> remappingFunction) {
      if (failMerge) {
        throw new IllegalStateException("generations.merge 注入失败");
      }
      return super.merge(key, value, remappingFunction);
    }
  }

  private static final class FailingRemoveMap extends FailingMergeMap {
    boolean failRemove;

    @Override
    public Long remove(Object key) {
      if (failRemove) {
        throw new IllegalStateException("generations.remove 注入失败");
      }
      return super.remove(key);
    }
  }

  private static final class RecordingSessionsMap extends HashMap<String, Document> {
    Document lastPut;

    @Override
    public Document put(String key, Document value) {
      lastPut = value;
      return super.put(key, value);
    }
  }

  /** 可统计 close 次数与注入建段中断的测试 POI 子类。 */
  private static class CountingPoi extends XWPFDocument {
    int closeCalls;
    RuntimeException closeError;
    private boolean armed;
    private int createsAfterArm;
    private int failAt = -1;

    CountingPoi(OPCPackage pkg) throws IOException {
      super(pkg);
    }

    void armCreateFailureOn(int nthAfterArm) {
      armed = true;
      createsAfterArm = 0;
      failAt = nthAfterArm;
    }

    @Override
    public XWPFParagraph createParagraph() {
      XWPFParagraph p = super.createParagraph();
      if (armed) {
        createsAfterArm++;
        if (createsAfterArm == failAt) {
          throw new IllegalStateException("建段完成后注入异常");
        }
      }
      return p;
    }

    @Override
    public void close() throws IOException {
      closeCalls++;
      if (closeError != null) {
        throw closeError;
      }
      super.close();
    }
  }
}
