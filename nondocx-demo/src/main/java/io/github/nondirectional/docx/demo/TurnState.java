package io.github.nondirectional.docx.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.nondirectional.docx.core.api.exception.DocxSaveUncertainException;
import io.github.nondirectional.docx.demo.DocumentTools.SaveOutcome;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 单轮对话的轮次事实记录与权威轮末状态机（设计 §3.2、§5）。
 *
 * <p>只消费会话与原始回执事实决定是否保存：{@code otherWriteDirty || compilerWriteCount 增量}，并在句柄有效且仍为轮首句柄时成立。
 * 预演、预检拒绝、已恢复失败批次、纯缺键无写入填充都不单独触发保存；full 面及未知写工具维持保守 {@code otherWriteDirty}。
 *
 * <p>{@link #complete(String, Callbacks)} 同时供生产 {@code AgentEvent.Complete} 与测试驱动，以 {@code
 * finalized} 保证一轮最多保存一次、 最多一个 {@code edit_outcome}、最多一次 key 更新和一个 {@code doc_changed}；重复调用直接返回缓存
 * {@link Result}。进入方法只采样一次取消状态， 决定保存后固定传 {@code false} 给保存器，迟到的取消不会推翻已开始的保存。
 */
final class TurnState {

  private static final Logger log = LoggerFactory.getLogger(TurnState.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** 三个编译器写工具：不无条件置 dirty，改由会话写入计数与 writeIssue 记录。 */
  static final Set<String> COMPILER_WRITE_TOOLS =
      Set.of("edit_document", "create_document", "fill_template");

  /** 只读复审与结果精简以外的轮内状态。 */
  private boolean otherWriteDirty;

  private boolean writeFailedSeen;
  private boolean writeResultUnknown;
  private boolean mayHaveUnsavedMemoryChanges;
  private boolean reviewed;
  private String lastReviewReport = "";

  private String turnId;
  private String turnStartDocId;
  private long startCompilerWriteCount;

  private boolean finalized;
  private Result lastResult;

  /** 重置本轮全部状态（等价于新一轮开始前的清理）。 */
  synchronized void reset() {
    clearTurnFacts();
    turnId = null;
    turnStartDocId = null;
    startCompilerWriteCount = 0L;
  }

  /**
   * 开始一轮：清理上一轮工具事实并绑定轮首句柄与起始编译器写入计数。
   *
   * @param turnId 本轮编号
   * @param turnStartDocId 轮首句柄
   * @param startCompilerWriteCount 轮首 {@code compilerWriteCount}
   */
  synchronized void begin(String turnId, String turnStartDocId, long startCompilerWriteCount) {
    clearTurnFacts();
    this.turnId = turnId;
    this.turnStartDocId = turnStartDocId;
    this.startCompilerWriteCount = startCompilerWriteCount;
  }

  private void clearTurnFacts() {
    otherWriteDirty = false;
    writeFailedSeen = false;
    writeResultUnknown = false;
    mayHaveUnsavedMemoryChanges = false;
    reviewed = false;
    lastReviewReport = "";
    finalized = false;
    lastResult = null;
  }

  /**
   * 记录三个 compiler 写工具的原始回执（在瘦身前调用）。
   *
   * <p>仅成功且有实际写入（非 {@code writeApplied=false}、非 {@code dryRun=true}）时置 {@code
   * mayHaveUnsavedMemoryChanges}； 失败设置不可清除的 {@code writeFailedSeen}（{@code partial_failure} 或显式
   * {@code writeApplied=true} 例外保留内存改动风险）， 解析失败设置不可清除的 {@code writeResultUnknown}。
   */
  synchronized void recordCompilerWriteResult(String tool, String rawResult) {
    ToolResultParser.Snapshot parsed = ToolResultParser.parse(rawResult);
    if (parsed == null) {
      writeResultUnknown = true;
      mayHaveUnsavedMemoryChanges = true;
      log.warn("compiler 写工具 {} 回执解析失败，标记 writeResultUnknown 并保守处理未保存风险", tool);
      return;
    }
    if (parsed.success()) {
      if (!isNonWritingData(parsed.dataText())) {
        mayHaveUnsavedMemoryChanges = true;
      }
      return;
    }
    writeFailedSeen = true;
    if (parsed.code() == ToolResultCode.PARTIAL_FAILURE || hasWriteAppliedTrue(parsed.dataText())) {
      mayHaveUnsavedMemoryChanges = true;
    }
  }

  /** 记录 full 面或未知写工具的回执：维持保守 {@code otherWriteDirty=true}（部分成功也触发轮末保存），同时记录 writeIssue。 */
  synchronized void markOtherWriteResult(String tool, String rawResult) {
    otherWriteDirty = true;
    mayHaveUnsavedMemoryChanges = true;
    ToolResultParser.Snapshot parsed = ToolResultParser.parse(rawResult);
    if (parsed == null) {
      writeResultUnknown = true;
      log.warn("其他写工具 {} 回执解析失败，标记 writeResultUnknown", tool);
    } else if (!parsed.success()) {
      writeFailedSeen = true;
    }
  }

  /** 标记非编译器写工具 dirty（兼容测试直调；等价保守写入）。 */
  synchronized void markDirty() {
    otherWriteDirty = true;
    mayHaveUnsavedMemoryChanges = true;
  }

  /** 记录只读复审结论原文。 */
  synchronized void markReviewed(String report) {
    reviewed = true;
    lastReviewReport = report == null ? "" : report;
  }

  /** 返回本轮“其他写工具”是否置 dirty（不再包含 compiler 三写工具的预演/拒绝）。 */
  synchronized boolean dirty() {
    return otherWriteDirty;
  }

  synchronized boolean reviewed() {
    return reviewed;
  }

  synchronized String lastReviewReport() {
    return lastReviewReport;
  }

  synchronized String writeIssue() {
    if (writeResultUnknown) return "unknown";
    return writeFailedSeen ? "failed" : "none";
  }

  synchronized String turnStartDocId() {
    return turnStartDocId;
  }

  synchronized boolean isFinalized() {
    return finalized;
  }

  synchronized boolean isFinalized(String candidateTurnId) {
    return finalized && Objects.equals(turnId, candidateTurnId);
  }

  /**
   * 轮末统一处理入口：生产 {@code onAgentComplete} 与测试共用。
   *
   * <p>首次调用完成本轮权威结果并缓存；相同轮次后续重复 Complete 或 Complete 后异常进入本方法均直接返回缓存 {@link Result}， 不产生额外保存、重开、key
   * 更新或帧。
   */
  synchronized Result complete(String currentTurnId, Callbacks cb) {
    if (finalized) {
      return lastResult;
    }
    if (this.turnId == null) {
      this.turnId = currentTurnId;
    }
    // 只在这里采样一次取消；后续所有分支与 saver 入参都用 cancelled，保存时传 false。
    final boolean cancelled = cb.cancelSampler != null && cb.cancelSampler.getAsBoolean();

    long currentCount = 0L;
    boolean countReadable = true;
    try {
      if (cb.currentCompilerWriteCount == null) {
        countReadable = false;
      } else {
        currentCount = cb.currentCompilerWriteCount.getAsLong();
      }
    } catch (IllegalArgumentException e) {
      countReadable = false;
      log.warn("读取轮首句柄的 compilerWriteCount 失败，按句柄失效处理: {}", e.toString());
    }

    String currentDocId = cb.currentDocIdSupplier != null ? cb.currentDocIdSupplier.get() : null;
    boolean handlePresent = cb.handlePresent == null || cb.handlePresent.getAsBoolean();
    boolean sessionValid =
        turnStartDocId != null
            && !turnStartDocId.isBlank()
            && currentDocId != null
            && currentDocId.equals(turnStartDocId)
            && handlePresent
            && countReadable;

    if (!sessionValid) {
      // 行 1：句柄失效或已变化——禁止保存，清理句柄，只发 error。
      return finishWithError(turnId, "当前文档会话句柄不可用或已变化，本轮未执行保存，未保存的内存内容可能丢失；请重新打开有效文档后继续。", 0, cb);
    }

    boolean hasNewCompilerWrites = currentCount > startCompilerWriteCount;
    boolean needsSave = otherWriteDirty || hasNewCompilerWrites;
    String issue = writeIssue();

    if (cancelled) {
      // 行 2：保存决定前收到取消——有写入或风险才需要重开磁盘原件，重开失败改发 error。
      boolean needReload = needsSave || mayHaveUnsavedMemoryChanges || "unknown".equals(issue);
      if (needReload && !safeReload(cb.reloader)) {
        return finishWithError(turnId, "用户取消，但从磁盘重开原件失败，会话已停用；当前内存内容未确认丢弃，请核对磁盘文件后重新打开。", 0, cb);
      }
      return finishOutcome("cancelled", false, issue, lastReviewReport, "用户已取消，未保存修改", 0, 0, 0, cb);
    }

    if (!needsSave) {
      // 行 3：纯只读/纯预演/纯拒绝/已撤销失败且无遗留成功写入——不保存、不重开、不换 key。
      String error =
          "none".equals(issue)
              ? ""
              : ("unknown".equals(issue) ? "有写工具结果未能确认，本轮未触发保存" : "本轮编辑未生效，未写入文档");
      return finishOutcome("noop", false, issue, lastReviewReport, error, 0, 0, 0, cb);
    }

    // 行 4：有成功写入需保存——本轮固定以 cancelled=false 调一次 saver。
    int saveCalls = 1;
    SaveOutcome outcome;
    try {
      outcome = cb.saver.apply(false);
    } catch (RuntimeException e) {
      if (hasCause(e, DocxSaveUncertainException.class)) {
        outcome = SaveOutcome.uncertain("保存移动结果异常且无法确认：" + rootMessage(e));
      } else {
        outcome = SaveOutcome.uncertain("保存过程出现异常，结果无法确认：" + rootMessage(e));
      }
      log.warn("保存器抛出未预期异常，按结果未知保守处理: {}", e.toString());
    }
    if (outcome == null) {
      outcome = SaveOutcome.uncertain("保存器返回空结果，保存结果无法确认");
    }

    if (outcome.saved) {
      // 落盘已替换：先固定 saved 事实与 finalized，再换 key 和发通知；之后任何 emit/key 异常都不能改报失败或回滚。
      String newKey = bumpKeyAfterSave(cb);
      finalized = true;
      Result r = new Result("saved", true, issue, saveCalls, 1, 1);
      lastResult = r;
      Map<String, Object> outcomeFrame =
          frame(
              "edit_outcome",
              "turnId",
              turnId,
              "status",
              "saved",
              "changed",
              true,
              "writeIssue",
              issue,
              "qualityReport",
              lastReviewReport,
              "error",
              "");
      safeEmit(cb.emitter, outcomeFrame);
      safeEmit(cb.emitter, frame("doc_changed", "key", newKey));
      return r;
    }

    if (outcome.handleInvalid) {
      return finishWithError(
          turnId, "保存时发现文档句柄已失效，未确认落盘；请核对磁盘文件后重新打开有效文档，本轮内存改动状态以磁盘为准。", saveCalls, cb);
    }

    if (outcome.uncertain) {
      // 移动结果未知：禁止重试、禁止 reopen 覆盖、禁止换 key/doc_changed，停用当前内存句柄后只发 error。
      String msg =
          outcome.error != null && !outcome.error.isBlank()
              ? outcome.error + "；已停用当前内存句柄，请核对磁盘文件与预览版本后重新打开。"
              : "保存结果无法确认；已停用当前内存句柄，请核对磁盘文件与预览版本后重新打开。";
      return finishWithError(turnId, msg, saveCalls, cb);
    }

    // 已知未替换保存失败（targetState=unchanged）：放弃本轮未保存改动，尝试从磁盘原件重开。
    if (safeReload(cb.reloader)) {
      String reason = outcome.error == null || outcome.error.isBlank() ? "保存未成功" : outcome.error;
      return finishOutcome(
          "rolled_back",
          false,
          issue,
          lastReviewReport,
          reason + "；本轮未保存改动已从磁盘原件恢复",
          saveCalls,
          0,
          0,
          cb);
    }
    return finishWithError(
        turnId, "保存失败（原文件未替换）且从磁盘重开原件也未成功，会话已停用；请以磁盘文件实际内容为准并重新打开文档。", saveCalls, cb);
  }

  /**
   * Complete 之前 Agent 异常退出的整轮放弃处理（与 {@link #complete} 共用 {@link Callbacks} 与本类轮内事实）。
   *
   * <p>若本轮已 finalized（例如保存成功后 SSE 通知异常或 agent.run 返回时抛错），维持已确认结果，绝不二次保存或重开回滚， 仅对已保存成功的轮次尽力发非 {@code
   * error} 的 {@code notice} 提示。未 finalized 时：无写入风险直接报错，有写入/未知风险尝试从磁盘恢复， 恢复失败停用句柄并如实报告。
   */
  synchronized Result handleIncompleteTurnFailure(
      String failedTurnId, RuntimeException cause, Callbacks cb) {
    if (finalized) {
      log.warn("本轮轮末已处理完成（status={}），忽略后续异常不重复保存或回滚: {}", lastResult.status, rootMessage(cause));
      if ("saved".equals(lastResult.status)) {
        safeEmit(
            cb.emitter,
            frame(
                "notice",
                "turnId",
                failedTurnId,
                "message",
                "文档已保存成功，后续返回或通知出现异常，请刷新预览确认；异常信息：" + rootMessage(cause)));
      }
      return lastResult;
    }

    this.turnId = failedTurnId;
    String issue = writeIssue();
    boolean countIncreased = false;
    try {
      countIncreased =
          cb.currentCompilerWriteCount != null
              && cb.currentCompilerWriteCount.getAsLong() > startCompilerWriteCount;
    } catch (RuntimeException e) {
      log.warn("异常退出后读取 compilerWriteCount 失败，按存在风险处理: {}", e.toString());
      countIncreased = true;
    }

    if (!otherWriteDirty
        && !mayHaveUnsavedMemoryChanges
        && !"unknown".equals(issue)
        && !countIncreased) {
      Result r = new Result("error", false, issue, 0, 0, 0);
      finalized = true;
      lastResult = r;
      safeEmit(
          cb.emitter,
          frame(
              "error",
              "turnId",
              failedTurnId,
              "message",
              "Agent 执行异常退出，本轮未产生已确认的文档写入，未执行保存：" + rootMessage(cause)));
      return r;
    }

    if (safeReload(cb.reloader)) {
      Result r = new Result("error", false, issue, 0, 0, 0);
      finalized = true;
      lastResult = r;
      safeEmit(
          cb.emitter,
          frame(
              "error",
              "turnId",
              failedTurnId,
              "message",
              "Agent 执行异常退出，本轮未保存改动已从磁盘原件恢复丢弃：" + rootMessage(cause)));
      return r;
    }

    Result r = new Result("error", false, issue, 0, 0, 0);
    finalized = true;
    lastResult = r;
    safeInvalidate(cb.invalidateHandle);
    safeEmit(
        cb.emitter,
        frame(
            "error",
            "turnId",
            failedTurnId,
            "message",
            "Agent 执行异常退出且从磁盘恢复原件失败，会话已停用；请以磁盘文件实际内容为准并重新打开文档：" + rootMessage(cause)));
    return r;
  }

  private Result finishOutcome(
      String status,
      boolean changed,
      String issue,
      String qualityReport,
      String error,
      int saveCalls,
      int keyBumps,
      int docChangedEvents,
      Callbacks cb) {
    Result r = new Result(status, changed, issue, saveCalls, keyBumps, docChangedEvents);
    finalized = true;
    lastResult = r;
    safeEmit(
        cb.emitter,
        frame(
            "edit_outcome",
            "turnId",
            turnId,
            "status",
            status,
            "changed",
            changed,
            "writeIssue",
            issue,
            "qualityReport",
            qualityReport == null ? "" : qualityReport,
            "error",
            error == null ? "" : error));
    return r;
  }

  private Result finishWithError(String errorTurnId, String message, int saveCalls, Callbacks cb) {
    String issue = writeIssue();
    Result r = new Result("error", false, issue, saveCalls, 0, 0);
    finalized = true;
    lastResult = r;
    safeInvalidate(cb.invalidateHandle);
    safeEmit(
        cb.emitter,
        frame("error", "turnId", errorTurnId == null ? turnId : errorTurnId, "message", message));
    return r;
  }

  private String bumpKeyAfterSave(Callbacks cb) {
    String newKey = null;
    try {
      newKey = cb.keyBumper != null ? cb.keyBumper.get() : null;
    } catch (RuntimeException e) {
      log.warn("保存成功后计算预览 key 异常，尝试兜底 key: {}", e.toString());
    }
    if (newKey == null || newKey.isBlank()) {
      try {
        newKey = cb.fallbackKeyBumper != null ? cb.fallbackKeyBumper.get() : null;
      } catch (RuntimeException e) {
        log.warn("兜底预览 key 也异常，使用唯一标识: {}", e.toString());
      }
    }
    if (newKey == null || newKey.isBlank()) {
      newKey = "demo-saved-fallback-" + UUID.randomUUID().toString();
    }
    return newKey;
  }

  private static boolean safeReload(BooleanSupplier reloader) {
    if (reloader == null) return false;
    try {
      return reloader.getAsBoolean();
    } catch (RuntimeException e) {
      log.warn("从磁盘重开当前文档抛出异常，按重开失败处理: {}", e.toString());
      return false;
    }
  }

  private static void safeInvalidate(Runnable invalidateHandle) {
    if (invalidateHandle == null) return;
    try {
      invalidateHandle.run();
    } catch (RuntimeException e) {
      log.warn("清理失效句柄时抛出异常: {}", e.toString());
    }
  }

  private static void safeEmit(Consumer<Map<String, Object>> emitter, Map<String, Object> frame) {
    if (emitter == null) return;
    try {
      emitter.accept(frame);
    } catch (RuntimeException e) {
      log.warn("发送轮末帧 {} 失败（保留已确认轮末结果，不向上抛出）: {}", frame.get("type"), e.toString());
    }
  }

  private static boolean isNonWritingData(String dataText) {
    if (dataText == null || dataText.isBlank()) {
      return false;
    }
    try {
      JsonNode node = MAPPER.readTree(dataText);
      if (node == null || !node.isObject()) {
        return false;
      }
      JsonNode writeApplied = node.get("writeApplied");
      if (writeApplied != null && writeApplied.isBoolean() && !writeApplied.asBoolean()) {
        return true;
      }
      JsonNode dryRun = node.get("dryRun");
      return dryRun != null && dryRun.isBoolean() && dryRun.asBoolean();
    } catch (Exception e) {
      log.warn("解析写工具 data 字段失败，按可能已修改保守处理: {}", e.getMessage());
      return false;
    }
  }

  private static boolean hasWriteAppliedTrue(String dataText) {
    if (dataText == null || dataText.isBlank()) return false;
    try {
      JsonNode node = MAPPER.readTree(dataText);
      JsonNode writeApplied = node != null && node.isObject() ? node.get("writeApplied") : null;
      return writeApplied != null && writeApplied.isBoolean() && writeApplied.asBoolean();
    } catch (Exception e) {
      log.warn("解析失败回执的 writeApplied 字段失败: {}", e.getMessage());
      return false;
    }
  }

  private static boolean hasCause(Throwable e, Class<? extends Throwable> type) {
    Throwable cur = e;
    while (cur != null) {
      if (type.isInstance(cur)) return true;
      cur = cur.getCause() == cur ? null : cur.getCause();
    }
    return false;
  }

  private static String rootMessage(Throwable e) {
    Throwable cur = e;
    while (cur.getCause() != null && cur.getCause() != cur) cur = cur.getCause();
    return cur.getMessage() == null ? cur.getClass().getSimpleName() : cur.getMessage();
  }

  private static Map<String, Object> frame(String type, Object... pairs) {
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("type", type);
    for (int i = 0; i < pairs.length; i += 2) {
      data.put((String) pairs[i], pairs[i + 1]);
    }
    return data;
  }

  /** 轮末处理的外部副作用与实时会话回调集合。字段包内可见便于测试逐项覆盖（如替换 saver/reloader/keyBumper）。 */
  static final class Callbacks {
    BooleanSupplier cancelSampler;
    Supplier<String> currentDocIdSupplier;
    BooleanSupplier handlePresent;
    LongSupplier currentCompilerWriteCount;
    Function<Boolean, SaveOutcome> saver;
    BooleanSupplier reloader;
    Runnable invalidateHandle;
    Supplier<String> keyBumper;
    Supplier<String> fallbackKeyBumper;
    Consumer<Map<String, Object>> emitter;

    Callbacks() {}
  }

  /** 一次轮末处理的权威状态摘要；重复触发返回同一缓存实例。 */
  static final class Result {
    final String status;
    final boolean changed;
    final String writeIssue;
    final int saveCalls;
    final int keyBumps;
    final int docChangedEvents;

    Result(
        String status,
        boolean changed,
        String writeIssue,
        int saveCalls,
        int keyBumps,
        int docChangedEvents) {
      this.status = status;
      this.changed = changed;
      this.writeIssue = writeIssue;
      this.saveCalls = saveCalls;
      this.keyBumps = keyBumps;
      this.docChangedEvents = docChangedEvents;
    }
  }
}
