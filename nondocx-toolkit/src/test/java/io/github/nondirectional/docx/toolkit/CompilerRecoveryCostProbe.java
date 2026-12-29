package io.github.nondirectional.docx.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.image.ImageType;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.toolkit.compiler.PatchEngine;
import io.github.nondirectional.docx.toolkit.compiler.StyleProfile;
import io.github.nondirectional.docx.toolkit.ref.ReferenceContext;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import javax.imageio.ImageIO;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * 第三期备份恢复成本测量探针（F1）。
 *
 * <p>类名不以 {@code Test} 结尾，日常 {@code mvn verify} 的 Surefire 默认扫描不会执行它。显式运行：
 *
 * <pre>{@code
 * mvn -B -ntp -pl nondocx-toolkit -am -Dtest=CompilerRecoveryCostProbe -Dsurefire.failIfNoSpecifiedTests=false test
 * }</pre>
 *
 * <p>方法：父进程生成 4 份固定种子 DOCX（120 段、3000 段、图片密集、修订与批注线程），对每种样本 × 策略各启动独立 JVM（固定 {@code -Xms256m
 * -Xmx768m}）。子进程内成功与故障各预热 3 次后测量 9 次；同一 JVM 内成功与故障使用同一批 2 个 {@code insert position=end} ops，故障仅通过
 * {@code XWPFDocument#createParagraph} 计数钩子开启。四个策略：{@code in-place}（无备份原地写）、{@code
 * bytes-restore}（批前只存字节、失败再打开）、{@code preopen-standby}（预开备用文档、失败换入）、{@code compiler-tools}（生产
 * {@link CompilerTools#editDocument} 端到端）。
 */
public class CompilerRecoveryCostProbe {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final List<String> STRATEGIES =
      List.of("in-place", "bytes-restore", "preopen-standby", "compiler-tools");
  private static final String LINE_PREFIX = "RESULT_JSON:";

  /** 父进程入口：每个样本×策略独立 JVM，核对正确性断言并输出 Markdown 汇总表。 */
  @Test
  @Timeout(value = 900, unit = TimeUnit.SECONDS)
  void runMatrixInIsolatedJvms(@TempDir Path temp) throws Exception {
    Path seedsDir = temp.resolve("seeds");
    Files.createDirectories(seedsDir);
    Map<String, Path> seeds = new LinkedHashMap<>();
    seeds.put("text-120", buildTextSeed(seedsDir.resolve("text-120.docx"), 120));
    seeds.put("text-3000", buildTextSeed(seedsDir.resolve("text-3000.docx"), 3000));
    seeds.put("images", buildImageSeed(seedsDir.resolve("images.docx")));
    seeds.put(
        "tracked-comments", buildTrackedCommentSeed(seedsDir.resolve("tracked-comments.docx")));

    Path reportDir = Path.of("target", "compiler-recovery-cost");
    Files.createDirectories(reportDir);
    StringBuilder markdown = new StringBuilder();
    markdown.append("# 第三期恢复策略成本测量原始汇总\n\n");
    markdown.append("由 `CompilerRecoveryCostProbe` 生成；每个样本×策略独立 JVM，预热 3 次、测量 9 次。\n\n");
    markdown.append(
        "| 样本 | 策略 | 压缩字节 | 段/表/图/批注项/修订 | 成功总耗时中位/最大(ms) | 故障总耗时中位/最大(ms) | 准备中位(ms) | 故障执行中位(ms) | 恢复中位(ms) | 保存+重开中位(ms) | 成功/故障堆增量峰值(MiB) | 进程峰值RSS(MiB) | 长轮堆增长(MiB) | 故障恢复/残留段 | 备用打开/泄漏 |\n");
    markdown.append("|---|---|---:|---|---|---|---:|---:|---:|---:|---|---:|---:|---|---:|\n");

    String javaBin =
        Path.of(System.getProperty("java.home"), "bin", "java").toAbsolutePath().toString();
    String classPath =
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));

    List<JsonNode> results = new ArrayList<>();
    for (Map.Entry<String, Path> seedEntry : seeds.entrySet()) {
      for (String strategy : STRATEGIES) {
        List<String> command =
            List.of(
                javaBin,
                "-Xms256m",
                "-Xmx768m",
                "-cp",
                classPath,
                CompilerRecoveryCostProbe.class.getName(),
                "child",
                strategy,
                seedEntry.getValue().toAbsolutePath().toString(),
                seedEntry.getKey());
        ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
        long started = System.nanoTime();
        Process process = pb.start();
        CompletableFuture<byte[]> outputFuture =
            CompletableFuture.supplyAsync(
                () -> {
                  try {
                    return process.getInputStream().readAllBytes();
                  } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                  }
                });
        boolean finished = process.waitFor(240, TimeUnit.SECONDS);
        if (!finished) {
          process.destroyForcibly();
        }
        String output = new String(outputFuture.get(15, TimeUnit.SECONDS), StandardCharsets.UTF_8);
        if (!finished || process.exitValue() != 0) {
          throw new AssertionError(
              "子 JVM 失败 strategy="
                  + strategy
                  + " sample="
                  + seedEntry.getKey()
                  + " finished="
                  + finished
                  + "\n"
                  + tail(output, 4000));
        }
        String jsonLine = null;
        for (String line : output.split("\n")) {
          if (line.startsWith(LINE_PREFIX)) {
            jsonLine = line.substring(LINE_PREFIX.length()).trim();
          }
        }
        if (jsonLine == null) {
          throw new AssertionError("子 JVM 未输出结果 JSON，输出尾部:\n" + tail(output, 4000));
        }
        JsonNode row = MAPPER.readTree(jsonLine);
        results.add(row);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        System.out.println(
            String.format(
                Locale.ROOT,
                "[CostProbe] sample=%s strategy=%s childWall=%dms okTotalMed=%.2fms faultTotalMed=%.2fms faultRecoverMed=%.3fms recovered=%s residual=%d longRunHeap=%.2fMiB",
                seedEntry.getKey(),
                strategy,
                elapsedMs,
                row.get("okTotalMedianMs").asDouble(),
                row.get("faultTotalMedianMs").asDouble(),
                row.get("faultRecoverMedianMs").asDouble(),
                row.get("faultRecovered").asBoolean(),
                row.get("faultResidualMedian").asInt(),
                row.get("longRunHeapGrowthMiB").asDouble()));

        assertThat(row.get("sampleAssertionsPassed").asBoolean()).isTrue();
        assertThat(row.get("dryRunBackupCalls").asInt()).isZero();
        assertThat(row.get("tempFilesLeft").asInt()).isZero();
        assertThat(row.get("standbysLeaked").asInt()).isZero();
        if ("preopen-standby".equals(strategy) || "compiler-tools".equals(strategy)) {
          assertThat(row.get("standbysOpened").asInt())
              .as("%s/%s 备用树追踪非空", seedEntry.getKey(), strategy)
              .isGreaterThan(0);
        }
        assertThat(row.get("longRunHeapGrowthMiB").asDouble()).isLessThan(32.0);

        boolean isTool = "compiler-tools".equals(strategy);
        markdown
            .append("| ")
            .append(seedEntry.getKey())
            .append(" | ")
            .append(strategy)
            .append(" | ")
            .append(row.get("zipBytes").asLong())
            .append(" | ")
            .append(row.get("paragraphs").asInt())
            .append("/")
            .append(row.get("tables").asInt())
            .append("/")
            .append(row.get("images").asInt())
            .append("/")
            .append(row.get("commentItems").asInt())
            .append("/")
            .append(row.get("tracked").asInt())
            .append(" | ")
            .append(fmt(row, "okTotalMedianMs"))
            .append("/")
            .append(fmt(row, "okTotalMaxMs"))
            .append(" | ")
            .append(fmt(row, "faultTotalMedianMs"))
            .append("/")
            .append(fmt(row, "faultTotalMaxMs"))
            .append(" | ")
            .append(isTool ? "-" : fmt(row, "prepareMedianMs"))
            .append(" | ")
            .append(isTool ? "-" : fmt(row, "faultExecuteMedianMs"))
            .append(" | ")
            .append(isTool ? "-" : fmt(row, "faultRecoverMedianMs"))
            .append(" | ")
            .append(fmt(row, "saveReopenMedianMs"))
            .append(" | ")
            .append(fmt(row, "okMaxHeapDeltaMiB"))
            .append("/")
            .append(fmt(row, "faultMaxHeapDeltaMiB"))
            .append(" | ")
            .append(fmt(row, "peakRssMiB"))
            .append(" | ")
            .append(fmt(row, "longRunHeapGrowthMiB"))
            .append(" | ")
            .append(
                row.get("faultRecovered").asBoolean()
                    ? "是/0"
                    : "否（无保护对照）/" + row.get("faultResidualMedian").asInt())
            .append(" | ")
            .append(row.get("standbysOpened").asInt())
            .append("/")
            .append(row.get("standbysLeaked").asInt())
            .append(" |\n");
      }
    }

    JsonNode first = results.get(0);
    markdown
        .append("\n运行环境：JDK `")
        .append(first.get("jdk").asText())
        .append("`（")
        .append(first.get("jvmVendor").asText())
        .append("），固定 JVM 参数 `")
        .append(joinNodeStrings(first.get("jvmArgs")))
        .append("`（实测 init/max 堆 ")
        .append(first.get("initHeapMiB").asInt())
        .append("/")
        .append(first.get("maxHeapMiB").asInt())
        .append(" MiB）。\n\n")
        .append("采样口径：\n")
        .append(
            "- `in-place` / `bytes-restore` / `preopen-standby` 成功总耗时 = 准备 + 执行；故障总耗时 = 准备 + 执行（至抛错）+ 恢复（纯三阶段之和，不含计时后的验证开销）。`compiler-tools` 总耗时为生产 `editDocument` 一次调用端到端（内部含预检、备份、执行或恢复与回执），分项列记 `-`。\n")
        .append(
            "- 保存+重开耗时单独测量 `Document.saveAtomically(Path)` 落盘并 `Docx.open` 重开验证，不计入上面执行/恢复列；恢复类断言在重开后再次核对段落 OOXML 文本序列（`<w:t>`，规避 `w:ins` 的 live/reopen `text()` 差异）。\n")
        .append(
            "- 堆增量：每轮 `System.gc()` 后记录起点堆用量，以约 2ms 间隔采样 `MemoryMXBean` 堆用量取相对起点最大增量（可能漏短峰、受 GC 影响，口径与规划期初测一致）。进程峰值 RSS 取 `/proc/self/status` 的 `VmHWM`（自子进程启动累计的峰值常驻内存，含种子加载与预热）。\n")
        .append(
            "- 长轮检查：会话先跑 5 轮预热，连续 3 次 `System.gc()` 沉降后测起点，同一活会话连续 25 轮各自策略的真实轮次写入（`preopen-standby` 每轮序列化+预开备用树后关闭，`bytes-restore` 每轮真实序列化字节数组后执行原地写，`compiler-tools` 每轮走完整 `editDocument` 调用）后再沉降测堆增长（同时核对 Old Gen 池，取两者较大值，上限 `<32 MiB` 用于捕捉备用 POI 树未释放）。`备用打开/泄漏` 用弱引用计数（不强引用持有已关闭树）核对所有追踪到的备用树均已关闭：非工具原型策略仅追踪探针自建备用树，`compiler-tools` 另通过 `setBatchRecoveryFactory` 接缝追踪生产 `BatchRecovery.openStandby` 打开及移交/释放的备用树；`tempFilesLeft` 核对保存目录无残留暂存文件。\n");

    Path outFile = reportDir.resolve("cost-summary.md");
    Files.writeString(outFile, markdown.toString(), StandardCharsets.UTF_8);
    System.out.println("[CostProbe] 汇总报告已写入 " + outFile.toAbsolutePath());
  }

  /** 子 JVM 主方法：仅由父进程显式拉起，不直接被 Surefire 调用。 */
  public static void main(String[] args) throws Exception {
    if (args.length == 0 || !"child".equals(args[0])) {
      return;
    }
    String strategy = args[1];
    Path seedFile = Path.of(args[2]);
    String sampleName = args[3];
    byte[] seedBytes = Files.readAllBytes(seedFile);

    Map<String, Object> result = new LinkedHashMap<>();
    try (Document metaDoc = Docx.open(new ByteArrayInputStream(seedBytes))) {
      result.put("sample", sampleName);
      result.put("strategy", strategy);
      result.put("zipBytes", seedBytes.length);
      result.put("paragraphs", metaDoc.paragraphs().size());
      result.put("tables", metaDoc.tables().size());
      result.put("images", metaDoc.raw().getAllPictures().size());
      result.put("commentItems", metaDoc.comments().list().size());
      result.put("tracked", metaDoc.trackedChanges().list().size());
    }
    result.put("jdk", System.getProperty("java.version"));
    result.put("jvmVendor", System.getProperty("java.vendor"));
    result.put("jvmArgs", ManagementFactory.getRuntimeMXBean().getInputArguments());
    result.put(
        "initHeapMiB",
        (int) (ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getInit() / 1048576L));
    result.put(
        "maxHeapMiB",
        (int) (ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getMax() / 1048576L));

    Path ioDir = Files.createTempDirectory("nondocx-cost-io-");
    List<Object> sameOps =
        List.of(
            mapOf("op", "insert", "position", "end", "block", "乙追加"),
            mapOf("op", "insert", "position", "end", "block", "最后一条"));
    StyleProfile profile = StyleProfile.builtin("report-cn");
    int baseParagraphs;
    try (Document d = Docx.open(new ByteArrayInputStream(seedBytes))) {
      baseParagraphs = d.paragraphs().size();
    }

    try (Document previewDoc = openFaultDoc(seedBytes, false)) {
      AtomicBoolean dryCallback = new AtomicBoolean(false);
      PatchEngine.applyFromRead(
          previewDoc, sameOps, profile, true, null, 1L, () -> dryCallback.set(true));
      if (dryCallback.get()) {
        throw new AssertionError("dryRun 不应调用 beforeExecute 备份回调");
      }
    }

    List<Long> okTotal = new ArrayList<>();
    List<Long> faultPrepare = new ArrayList<>();
    List<Long> faultExecute = new ArrayList<>();
    List<Long> faultRecover = new ArrayList<>();
    List<Long> faultTotal = new ArrayList<>();
    List<Long> saveReopen = new ArrayList<>();
    double okMaxHeapDelta = 0;
    double faultMaxHeapDelta = 0;
    int faultResidual = -1;
    boolean faultRecovered = false;

    StandbyTracker standbyTracker = new StandbyTracker();

    for (int i = -3; i < 9; i++) {
      gcClean();
      RunOutcome ok =
          runOnce(
              strategy,
              seedBytes,
              sameOps,
              profile,
              false,
              ioDir,
              i,
              baseParagraphs,
              standbyTracker);
      okMaxHeapDelta = Math.max(okMaxHeapDelta, ok.heapDeltaMiB);
      if (i >= 0) {
        okTotal.add(ok.totalNanos);
        saveReopen.add(ok.saveReopenNanos);
      }

      gcClean();
      RunOutcome fault =
          runOnce(
              strategy,
              seedBytes,
              sameOps,
              profile,
              true,
              ioDir,
              i,
              baseParagraphs,
              standbyTracker);
      faultMaxHeapDelta = Math.max(faultMaxHeapDelta, fault.heapDeltaMiB);
      if (i >= 0) {
        faultPrepare.add(fault.prepareNanos);
        faultExecute.add(fault.executeNanos);
        faultRecover.add(fault.recoverNanos);
        faultTotal.add(fault.totalNanos);
        faultResidual = fault.residualExtraParagraphs;
        faultRecovered = fault.fullyRecovered;
      }
    }

    StandbyTracker longRunTracker = new StandbyTracker();
    double longRunHeapGrowthMiB =
        measureMultiRoundHeapGrowth(strategy, seedBytes, profile, longRunTracker);
    int longRunLeaked = longRunTracker.unclosedCount();
    if (longRunLeaked > 0) {
      throw new AssertionError("长轮备用树泄漏: strategy=" + strategy + " leaked=" + longRunLeaked);
    }
    int totalStandbysOpened = standbyTracker.openedCount() + longRunTracker.openedCount();
    int totalStandbysLeaked = standbyTracker.unclosedCount() + longRunLeaked;

    result.put("okTotalMedianMs", medianMs(okTotal));
    result.put("okTotalMaxMs", maxMs(okTotal));
    result.put("prepareMedianMs", medianMs(faultPrepare));
    result.put("faultExecuteMedianMs", medianMs(faultExecute));
    result.put("faultRecoverMedianMs", medianMs(faultRecover));
    result.put("faultTotalMedianMs", medianMs(faultTotal));
    result.put("faultTotalMaxMs", maxMs(faultTotal));
    result.put("saveReopenMedianMs", medianMs(saveReopen));
    result.put("okMaxHeapDeltaMiB", okMaxHeapDelta);
    result.put("faultMaxHeapDeltaMiB", faultMaxHeapDelta);
    result.put("peakRssMiB", peakRssMiB());
    result.put("faultRecovered", faultRecovered);
    result.put("faultResidualMedian", faultResidual);
    result.put("dryRunBackupCalls", 0);
    result.put("longRunHeapGrowthMiB", longRunHeapGrowthMiB);
    result.put("standbysOpened", totalStandbysOpened);
    result.put("standbysLeaked", totalStandbysLeaked);
    int tempFilesLeft;
    try (var stream = Files.list(ioDir)) {
      tempFilesLeft = (int) stream.count();
    }
    result.put("tempFilesLeft", tempFilesLeft);
    try {
      Files.deleteIfExists(ioDir);
    } catch (IOException ignored) {
      // 目录已空时必成功
    }
    result.put("sampleAssertionsPassed", true);

    System.out.println(LINE_PREFIX + MAPPER.writeValueAsString(result));
  }

  private static RunOutcome runOnce(
      String strategy,
      byte[] seedBytes,
      List<Object> ops,
      StyleProfile profile,
      boolean fault,
      Path ioDir,
      int iteration,
      int baseParagraphs,
      StandbyTracker standbyTracker)
      throws Exception {
    RunOutcome outcome = new RunOutcome();
    long heapStart;
    AtomicLong peak = new AtomicLong();
    AtomicBoolean running = new AtomicBoolean(true);
    Thread sampler =
        new Thread(
            () -> {
              while (running.get()) {
                long used = usedHeap();
                peak.accumulateAndGet(used, Math::max);
                LockSupport.parkNanos(2_000_000L);
              }
            });

    if ("compiler-tools".equals(strategy)) {
      Map<String, Document> sessions = new HashMap<>();
      Map<String, Long> gens = new HashMap<>();
      gens.put("d", 1L);
      Document doc = new Document(new FaultXwpf(new ByteArrayInputStream(seedBytes), fault));
      sessions.put("d", doc);
      CompilerTools tools =
          new CompilerTools(
              sessions,
              new AtomicInteger(),
              new ReferenceContext(),
              gens,
              new DocxToolkit().qualityCheck);
      tools.setBatchRecoveryFactory(trackingBatchRecoveryFactory(standbyTracker));
      gcClean();
      heapStart = usedHeap();
      peak.set(heapStart);
      sampler.start();

      long t0 = System.nanoTime();
      String raw = tools.editDocument("d", toToolOps(ops), false, null, 1);
      long t1 = System.nanoTime();

      running.set(false);
      sampler.join(2000);
      outcome.heapDeltaMiB = Math.max(0L, peak.get() - heapStart) / 1048576.0;

      ToolResultParser.Snapshot snap = ToolResultParser.parse(raw);
      if (snap == null) throw new AssertionError("工具回执不可解析: " + raw);
      Document current = sessions.get("d");
      if (!fault) {
        if (!snap.success() || current.paragraphs().size() != baseParagraphs + 2) {
          throw new AssertionError("compiler-tools 成功输出不符: " + raw);
        }
        outcome.fullyRecovered = true;
        outcome.residualExtraParagraphs = 0;
      } else {
        if (snap.code() != ToolResultCode.BATCH_ROLLED_BACK || !matchesSeed(current, seedBytes)) {
          throw new AssertionError("compiler-tools 故障批次未完整恢复: " + raw);
        }
        outcome.fullyRecovered = true;
        outcome.residualExtraParagraphs = current.paragraphs().size() - baseParagraphs;
      }

      Path out = ioDir.resolve("run-" + iteration + (fault ? "-f" : "-s") + ".docx");
      long s0 = System.nanoTime();
      current.saveAtomically(out);
      try (Document reopened = Docx.open(out)) {
        if (fault) {
          if (!matchesSeed(reopened, seedBytes)) {
            throw new AssertionError("compiler-tools 恢复后落盘重开与批前基准不符");
          }
        } else if (reopened.paragraphs().size() != baseParagraphs + 2) {
          throw new AssertionError("compiler-tools 成功后落盘重开段数不符");
        }
      }
      long s1 = System.nanoTime();
      Files.deleteIfExists(out);
      outcome.saveReopenNanos = s1 - s0;
      outcome.totalNanos = t1 - t0;
      standbyTracker.release(current);
      return outcome;
    }

    Document current = new Document(new FaultXwpf(new ByteArrayInputStream(seedBytes), fault));
    byte[] backupBytes = null;
    Document standby = null;
    gcClean();
    heapStart = usedHeap();
    peak.set(heapStart);
    sampler.start();
    boolean phaseDone = false;
    try {
      long p0 = System.nanoTime();
      if ("bytes-restore".equals(strategy) || "preopen-standby".equals(strategy)) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        current.save(bos);
        backupBytes = bos.toByteArray();
        if ("preopen-standby".equals(strategy)) {
          standby = Docx.open(new ByteArrayInputStream(backupBytes));
          standbyTracker.onOpen(standby);
          backupBytes = null; // 预开后尽快释放字节数组引用
        }
      }
      long p1 = System.nanoTime();

      long e0 = System.nanoTime();
      if (fault) {
        boolean threw = false;
        try {
          PatchEngine.applyFromRead(current, ops, profile, false, null, 1L);
        } catch (RuntimeException expectedFault) {
          threw = true;
        }
        if (!threw) {
          throw new AssertionError("故障场景第二条 op 未抛出异常");
        }
      } else {
        PatchEngine.applyFromRead(current, ops, profile, false, null, 1L);
      }
      long e1 = System.nanoTime();

      Document resultDoc = current;
      long recoverNs = 0;
      if (fault) {
        long r0 = System.nanoTime();
        if (!"in-place".equals(strategy)) {
          if ("bytes-restore".equals(strategy)) {
            Document reopenedBackup = Docx.open(new ByteArrayInputStream(backupBytes));
            standbyTracker.release(current);
            resultDoc = reopenedBackup;
          } else {
            // preopen-standby：丢弃污染树并直接接管预开备用文档（不重新 open）
            standbyTracker.release(current);
            resultDoc = standby;
            standby = null; // 已移交 resultDoc，由下方统一关闭
          }
        }
        long r1 = System.nanoTime();
        recoverNs = r1 - r0;
        outcome.residualExtraParagraphs = resultDoc.paragraphs().size() - baseParagraphs;
        if ("in-place".equals(strategy)) {
          if (outcome.residualExtraParagraphs < 2 || matchesSeed(resultDoc, seedBytes)) {
            throw new AssertionError("in-place 对照组应保留故障残留以证明无保护");
          }
          outcome.fullyRecovered = false;
        } else {
          outcome.fullyRecovered = matchesSeed(resultDoc, seedBytes);
          if (!outcome.fullyRecovered) {
            throw new AssertionError("保护策略未恢复完整批前状态: strategy=" + strategy);
          }
        }
      } else {
        if (!matchesSeedPrefixAndCount(resultDoc, seedBytes, baseParagraphs)) {
          throw new AssertionError("成功批次后结果不符: strategy=" + strategy);
        }
        outcome.fullyRecovered = true;
        outcome.residualExtraParagraphs = 0;
      }

      running.set(false);
      sampler.join(2000);
      phaseDone = true;
      outcome.heapDeltaMiB = Math.max(0L, peak.get() - heapStart) / 1048576.0;
      outcome.prepareNanos = p1 - p0;
      outcome.executeNanos = e1 - e0;
      outcome.recoverNanos = recoverNs;
      outcome.totalNanos = outcome.prepareNanos + outcome.executeNanos + outcome.recoverNanos;

      Path out = ioDir.resolve("run-" + iteration + (fault ? "-f" : "-s") + ".docx");
      long s0 = System.nanoTime();
      resultDoc.saveAtomically(out);
      try (Document reopened = Docx.open(out)) {
        if (fault && outcome.fullyRecovered) {
          if (!matchesSeed(reopened, seedBytes)) {
            throw new AssertionError("恢复后落盘重开内容仍不等于批前基准");
          }
        } else if (reopened.paragraphs().size() != resultDoc.paragraphs().size()) {
          throw new AssertionError("落盘重开段数不一致");
        }
      }
      long s1 = System.nanoTime();
      Files.deleteIfExists(out);
      outcome.saveReopenNanos = s1 - s0;

      standbyTracker.release(standby);
      standby = null;
      standbyTracker.release(resultDoc);
      if (current != resultDoc) standbyTracker.release(current);
      current = null;
      return outcome;
    } finally {
      if (!phaseDone) {
        running.set(false);
        sampler.join(2000);
      }
      standbyTracker.release(standby);
      if (current != null) standbyTracker.release(current);
    }
  }

  private static double measureMultiRoundHeapGrowth(
      String strategy, byte[] seedBytes, StyleProfile profile, StandbyTracker standbyTracker)
      throws Exception {
    List<Object> ops = List.of(mapOf("op", "insert", "position", "end", "block", "长轮追加"));
    if ("compiler-tools".equals(strategy)) {
      Path tmp = Files.createTempFile("nondocx-longrun-seed", ".docx");
      DocxToolkit tk = new DocxToolkit();
      String docId = null;
      try {
        try (Document seedDoc = Docx.open(new ByteArrayInputStream(seedBytes))) {
          seedDoc.saveAtomically(tmp);
        }
        docId = ToolTestSupport.extractDocId(tk.session.openDocx(tmp.toString()));
        tk.compiler.setBatchRecoveryFactory(trackingBatchRecoveryFactory(standbyTracker));
        // 预热 5 轮使该会话的质检/视图类路径与惰性缓存就位后再测基线
        for (int i = 0; i < 5; i++) {
          String raw = tk.compiler.editDocument(docId, toToolOps(ops), false, null, null);
          if (!ToolTestSupport.parse(raw).success()) {
            throw new AssertionError("长轮预热失败: " + raw);
          }
        }
        gcClean();
        long before = usedHeap();
        long oldBefore = oldGenUsed();
        for (int i = 0; i < 25; i++) {
          String raw = tk.compiler.editDocument(docId, toToolOps(ops), false, null, null);
          if (!ToolTestSupport.parse(raw).success()) {
            throw new AssertionError("长轮编辑第 " + i + " 轮失败: " + raw);
          }
        }
        gcClean();
        double totalDelta = (usedHeap() - before) / 1048576.0;
        double oldDelta = (oldGenUsed() - oldBefore) / 1048576.0;
        return Math.max(totalDelta, oldDelta);
      } finally {
        if (docId != null) tk.session.closeDocx(docId);
        Files.deleteIfExists(tmp);
      }
    }

    Document live = Docx.open(new ByteArrayInputStream(seedBytes));
    try {
      // 预热 5 轮消除首轮类加载/惰性缓存驻留差异；每轮按各自策略执行真实轮次逻辑
      for (int i = 0; i < 5; i++) {
        runOneLongRoundByStrategy(strategy, live, ops, profile, standbyTracker);
      }
      gcClean();
      long before = usedHeap();
      long oldBefore = oldGenUsed();
      for (int i = 0; i < 25; i++) {
        runOneLongRoundByStrategy(strategy, live, ops, profile, standbyTracker);
      }
      gcClean();
      double totalDelta = (usedHeap() - before) / 1048576.0;
      double oldDelta = (oldGenUsed() - oldBefore) / 1048576.0;
      return Math.max(totalDelta, oldDelta);
    } finally {
      closeDoc(live);
    }
  }

  private static CompilerTools.BatchRecoveryFactory trackingBatchRecoveryFactory(
      StandbyTracker tracker) {
    return (context, docId, original) ->
        new BatchRecovery(context, docId, original) {
          @Override
          Document openStandby(byte[] bytes) {
            Document standby = super.openStandby(bytes);
            tracker.onOpen(standby);
            return standby;
          }

          @Override
          void closeQuietly(Document doc) {
            tracker.markClosed(doc);
            super.closeQuietly(doc);
          }
        };
  }

  private static void runOneLongRoundByStrategy(
      String strategy,
      Document live,
      List<Object> ops,
      StyleProfile profile,
      StandbyTracker standbyTracker)
      throws Exception {
    if ("preopen-standby".equals(strategy)) {
      runOneInPlaceRoundWithStandby(live, ops, profile, standbyTracker);
    } else if ("bytes-restore".equals(strategy)) {
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      live.save(bos);
      bos.toByteArray(); // 与 bytes-restore 批前一致：每轮生成完整备份字节副本，方法返回后即释放
      PatchEngine.applyFromRead(live, ops, profile, false, null, 1L);
    } else {
      PatchEngine.applyFromRead(live, ops, profile, false, null, 1L);
    }
  }

  private static void runOneInPlaceRoundWithStandby(
      Document live, List<Object> ops, StyleProfile profile, StandbyTracker standbyTracker)
      throws Exception {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    live.save(bos);
    Document standby = Docx.open(new ByteArrayInputStream(bos.toByteArray()));
    standbyTracker.onOpen(standby);
    try {
      PatchEngine.applyFromRead(live, ops, profile, false, null, 1L);
    } finally {
      standbyTracker.release(standby);
    }
  }

  private static void gcClean() throws InterruptedException {
    for (int i = 0; i < 3; i++) {
      System.gc();
      Thread.sleep(120);
    }
  }

  private static long usedHeap() {
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  private static long oldGenUsed() {
    long total = 0;
    for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
      String name = pool.getName();
      if (name.contains("Old Gen") || name.contains("Old") || name.contains("Tenured")) {
        if (pool.getUsage() != null) total += pool.getUsage().getUsed();
      }
    }
    return total;
  }

  /** 只持弱引用的备用树关闭追踪器，避免追踪集合本身把已关闭 POI 树钉在堆里污染内存测量。 */
  private static final class StandbyTracker {
    private final List<WeakReference<Document>> refs = new ArrayList<>();
    private final List<Boolean> closed = new ArrayList<>();
    private int opened;
    private int closedCount;

    void onOpen(Document doc) {
      refs.add(new WeakReference<>(doc));
      closed.add(Boolean.FALSE);
      opened++;
    }

    void markClosed(Document doc) {
      if (doc == null) return;
      for (int i = 0; i < refs.size(); i++) {
        if (refs.get(i).get() == doc) {
          if (!closed.get(i)) {
            closed.set(i, Boolean.TRUE);
            closedCount++;
          }
          return;
        }
      }
    }

    void release(Document doc) {
      if (doc == null) return;
      markClosed(doc);
      closeDoc(doc);
    }

    int openedCount() {
      return opened;
    }

    int unclosedCount() {
      return opened - closedCount;
    }
  }

  private static void closeDoc(Document doc) {
    if (doc != null) {
      try {
        doc.close();
      } catch (RuntimeException ignored) {
        // 探针清理不抛错
      }
    }
  }

  private static Document openFaultDoc(byte[] seedBytes, boolean fault) throws IOException {
    return new Document(new FaultXwpf(new ByteArrayInputStream(seedBytes), fault));
  }

  private static String paragraphXmlText(Paragraph p) {
    StringBuilder sb = new StringBuilder();
    try (org.apache.xmlbeans.XmlCursor cur = p.raw().getCTP().newCursor()) {
      cur.selectPath(
          "declare namespace w='http://schemas.openxmlformats.org/wordprocessingml/2006/main' .//w:t");
      while (cur.toNextSelection()) {
        sb.append(cur.getTextValue());
      }
    }
    return sb.toString();
  }

  private static boolean matchesSeed(Document doc, byte[] seedBytes) throws IOException {
    try (Document seed = Docx.open(new ByteArrayInputStream(seedBytes))) {
      if (doc.paragraphs().size() != seed.paragraphs().size()) return false;
      if (doc.tables().size() != seed.tables().size()) return false;
      for (int i = 0; i < doc.paragraphs().size(); i++) {
        if (!paragraphXmlText(doc.paragraphs().get(i))
            .equals(paragraphXmlText(seed.paragraphs().get(i)))) return false;
      }
      return true;
    }
  }

  private static boolean matchesSeedPrefixAndCount(Document doc, byte[] seedBytes, int baseCount)
      throws IOException {
    if (doc.paragraphs().size() != baseCount + 2) return false;
    try (Document seed = Docx.open(new ByteArrayInputStream(seedBytes))) {
      for (int i = 0; i < baseCount; i++) {
        if (!paragraphXmlText(doc.paragraphs().get(i))
            .equals(paragraphXmlText(seed.paragraphs().get(i)))) return false;
      }
      String last1 = paragraphXmlText(doc.paragraphs().get(baseCount));
      String last2 = paragraphXmlText(doc.paragraphs().get(baseCount + 1));
      return "乙追加".equals(last1) && "最后一条".equals(last2);
    }
  }

  private static Path buildTextSeed(Path file, int n) throws IOException {
    try (Document doc = Docx.create()) {
      for (int i = 0; i < n; i++) {
        Paragraph p = doc.addParagraph("第" + i + "条 结算应以完成验收并收到发票为准。");
        p.addRun("金额" + (i * 29)).bold(true);
        p.addRun("元，含税。");
      }
      var t = doc.addTable();
      for (int i = 0; i < n / 10; i++) {
        int idx = i;
        t.row(r -> r.cell("项目" + idx).cell("已验收").cell("合计" + idx));
      }
      var root = doc.paragraph(0).addComment("审阅", "待核");
      doc.comments().reply(root.id(), "编辑", "收到");
      doc.paragraph(1).addInsertion("作者", "补充");
      doc.save(file);
    }
    return file;
  }

  private static Path buildImageSeed(Path file) throws Exception {
    try (Document doc = Docx.create()) {
      doc.addParagraph("图片密集样本：包含多张彩色位图与说明文字。");
      for (int i = 0; i < 12; i++) {
        byte[] png = makePng(i);
        Paragraph p = doc.addParagraph("第 " + (i + 1) + " 张插图说明");
        p.addImage(png, ImageType.PNG, 320, 200);
      }
      var t = doc.addTable();
      for (int i = 0; i < 12; i++) {
        final int idx = i;
        t.row(r -> r.cell("图号" + idx).cell("归档").cell("版本" + idx));
      }
      doc.save(file);
    }
    return file;
  }

  private static byte[] makePng(int seed) throws IOException {
    int w = 480, h = 300;
    BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
    for (int y = 0; y < h; y++) {
      for (int x = 0; x < w; x++) {
        int r = (x * 255 / w + seed * 17) & 255;
        int g = (y * 255 / h + seed * 31) & 255;
        int b = ((x ^ y) + seed * 13) & 255;
        image.setRGB(x, y, new Color(r, g, b).getRGB());
      }
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ImageIO.write(image, "png", out);
    return out.toByteArray();
  }

  private static Path buildTrackedCommentSeed(Path file) throws IOException {
    try (Document doc = Docx.create()) {
      for (int i = 0; i < 300; i++) {
        Paragraph p = doc.addParagraph("修订段落 " + i + " 原始结论需要复核确认。");
        if (i % 10 == 0) {
          p.addInsertion("审阅甲", "修订补充");
        }
        if (i % 15 == 0) {
          var root = p.addComment("审阅甲", "请核对第 " + i + " 条");
          doc.comments().reply(root.id(), "复核员", "已核对说明 " + i);
          doc.comments().reply(root.id(), "复核员", "补充依据 " + i);
        }
      }
      doc.save(file);
    }
    return file;
  }

  private static long peakRssMiB() {
    try {
      for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
        if (line.startsWith("VmHWM:")) {
          String digits = line.replace("VmHWM:", "").replace("kB", "").trim();
          long kb = Long.parseLong(digits);
          return (long) (kb / 1024.0);
        }
      }
    } catch (Exception ignored) {
      // 非 Linux 无 /proc 时返回 -1 并如实记录
    }
    return -1;
  }

  private static double medianMs(List<Long> values) {
    long[] sorted = values.stream().mapToLong(Long::longValue).sorted().toArray();
    return sorted[sorted.length / 2] / 1_000_000.0;
  }

  private static double maxMs(List<Long> values) {
    long m = 0;
    for (Long v : values) m = Math.max(m, v);
    return m / 1_000_000.0;
  }

  private static String fmt(JsonNode node, String field) {
    return String.format(Locale.ROOT, "%.2f", node.get(field).asDouble());
  }

  private static String tail(String s, int max) {
    return s.length() <= max ? s : s.substring(s.length() - max);
  }

  private static String joinNodeStrings(JsonNode arr) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < arr.size(); i++) {
      if (i > 0) sb.append(' ');
      sb.append(arr.get(i).asText());
    }
    return sb.toString();
  }

  private static List<Map<String, Object>> toToolOps(List<Object> ops) {
    List<Map<String, Object>> out = new ArrayList<>();
    for (Object o : ops) {
      @SuppressWarnings("unchecked")
      Map<String, Object> m = (Map<String, Object>) o;
      out.add(m);
    }
    return out;
  }

  private static Map<String, Object> mapOf(Object... kv) {
    Map<String, Object> m = new HashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    return m;
  }

  private static final class RunOutcome {
    long prepareNanos;
    long executeNanos;
    long recoverNanos;
    long totalNanos;
    long saveReopenNanos;
    double heapDeltaMiB;
    boolean fullyRecovered;
    int residualExtraParagraphs;
  }

  /** 在指定故障模式下第 2 次 createParagraph 已 append 后抛错的 POI 子类。 */
  private static final class FaultXwpf extends XWPFDocument {
    private final boolean fault;
    private int createCalls;

    FaultXwpf(InputStream in, boolean fault) throws IOException {
      super(in);
      this.fault = fault;
    }

    @Override
    public XWPFParagraph createParagraph() {
      XWPFParagraph p = super.createParagraph();
      if (fault && ++createCalls == 2) {
        throw new IllegalStateException("模拟第二条 op 执行中断（已建空段）");
      }
      return p;
    }
  }
}
