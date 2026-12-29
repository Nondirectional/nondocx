package io.github.nondirectional.docx.toolkit;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * 单次正式写调用的批次恢复协作者（包内 API，不暴露给模型）。
 *
 * <p>职责：在业务写入开始前于内存中序列化当前活文档并预开备用 {@link Document}（不写磁盘临时文件、不登记新用户句柄、不消耗原会话快照）； 若业务执行失败，用备用文档调用
 * {@link ToolkitToolContext#replaceSessionDocument} 换入会话，保留句柄、代次只加 1、保留前批成功写入计数；
 * 若备份写包已开始后的准备失败、备用打开失败或换入失败无法确认会话安全，则隔离句柄并尽力清理对象。
 *
 * <p>所有权红线：备用文档一旦 {@code handedOff=true} 交给会话，本实例与后续收尾绝不再关闭它；原对象在换血成功时由 {@code
 * replaceSessionDocument} 关闭，本实例也不再关闭。本实例自行关闭对象一律走 {@link
 * #closeOnce(Document)}（按引用身份去重，每个实例最多关闭一次）。
 */
class BatchRecovery {

  /** 预开备用文档失败异常：{@code sessionUsable=true} 表示尚未开始写包、原会话可继续使用；false 表示已执行会话隔离。 */
  static final class BackupFailureException extends RuntimeException {

    private final boolean sessionUsable;
    private final String phase;

    BackupFailureException(boolean sessionUsable, String phase, String message, Throwable cause) {
      super(message, cause);
      this.sessionUsable = sessionUsable;
      this.phase = phase == null ? "backup" : phase;
    }

    /** 原会话句柄与代次是否仍然可用（仅尚未开始写包时为 true）。 */
    boolean sessionUsable() {
      return sessionUsable;
    }

    /** 失败阶段标识（固定为 {@code "backup"}）。 */
    String phase() {
      return phase;
    }
  }

  private final ToolkitToolContext context;
  private final String docId;
  private final Document original;
  private final Map<Document, Boolean> closedByThis = new IdentityHashMap<>();

  private Document standby;
  private boolean writeStarted;
  private boolean handedOff;

  BatchRecovery(ToolkitToolContext context, String docId, Document original) {
    if (context == null || original == null) {
      throw new IllegalArgumentException("context 与 original 不能为空");
    }
    this.context = context;
    this.docId = docId;
    this.original = original;
  }

  /**
   * 准备备用文档：{@code beforeSerialize} 在 {@code writeStarted=true} 之前调用；随后置 {@code writeStarted=true}
   * 并紧邻执行写包序列化。
   *
   * <p>仅在全部预检通过后、正式写入前调用一次；预检拒绝与 dry-run 绝不调用。
   */
  void prepare() {
    if (standby != null || handedOff) {
      return;
    }
    try {
      beforeSerialize(original);
    } catch (RuntimeException e) {
      // 尚未开始写包：可确定未触碰 POI 包提交，保留原会话、代次与读取快照。
      discardStandbyQuietly();
      throw new BackupFailureException(true, "backup", "批次写包前准备失败", e);
    }

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeStarted = true; // 紧邻写包序列化之前置位：此后 POI 可能提交部件，失败不可假报原会话可用
    try {
      serialize(original, out);
      byte[] bytes = out.toByteArray();
      // 预开备用树成功后即可释放局部字节数组引用（不额外拷贝、不落盘）
      Document opened = openStandby(bytes);
      bytes = null;
      this.standby = opened;
    } catch (RuntimeException e) {
      invalidateAndCloseAll(e);
      throw new BackupFailureException(false, "backup", "备份写包或备用文档打开失败", e);
    }
  }

  /**
   * 用已备好的备用文档恢复会话。
   *
   * @return 成功时返回换入后的新代次（原代次 +1）；若换入或关键会话更新失败，已完成会话隔离与清理并返回 {@code null}
   */
  Long rollback() {
    if (handedOff) {
      return context.generations.getOrDefault(docId, 1L);
    }
    if (standby == null) {
      IllegalStateException missing = new IllegalStateException("备用文档未就绪，无法执行批次恢复");
      invalidateAndCloseAll(missing);
      return null;
    }
    try {
      context.replaceSessionDocument(docId, standby);
    } catch (RuntimeException e) {
      // replaceSessionDocument 在 old.close() 之前抛出时原树尚未关闭；隔离清理按身份去重关闭 original 与 standby 各一次。
      invalidateAndCloseAll(e);
      return null;
    }
    handedOff = true;
    // writeTracker 计数保持不动：前批成功计数保留，本批失败不新增。
    return context.generations.getOrDefault(docId, 1L);
  }

  /** 释放未发布的备用文档；已移交给会话或已释放时幂等无副作用，绝不影响会话内活树。 */
  void discardStandbyQuietly() {
    if (standby != null && !handedOff) {
      closeOnce(standby);
    }
  }

  // ==================== 包内可注入接缝（默认真实内存往返，测试可覆写注入故障或统计） ====================

  /** 写包开始前的准备钩子（默认空实现；此处抛异常时 {@code writeStarted} 仍为 false）。 */
  void beforeSerialize(Document doc) {}

  /** 序列化原文档到内存输出流（默认 {@link Document#save(OutputStream)}，不关闭流）。 */
  void serialize(Document doc, OutputStream out) {
    doc.save(out);
  }

  /** 从内存字节打开预开备用文档（默认 {@link Docx#open(java.io.InputStream)}，不注册新句柄）。 */
  Document openStandby(byte[] bytes) {
    return Docx.open(new ByteArrayInputStream(bytes));
  }

  /** 尽力关闭单个文档并吞掉 {@link RuntimeException}（测试可覆写统计调用后调用 {@code super}）。 */
  void closeQuietly(Document doc) {
    if (doc == null) {
      return;
    }
    try {
      doc.close();
    } catch (RuntimeException ignored) {
      // 清理异常不覆盖主结果
    }
  }

  // ==================== 包内状态观测（供同包测试断言） ====================

  boolean isWriteStarted() {
    return writeStarted;
  }

  boolean isHandedOff() {
    return handedOff;
  }

  Document standbyDocument() {
    return standby;
  }

  Document originalDocument() {
    return original;
  }

  private void invalidateAndCloseAll(Throwable cause) {
    context.invalidateSession(docId, cause);
    closeOnce(original);
    if (!handedOff) {
      closeOnce(standby);
    }
  }

  private void closeOnce(Document doc) {
    if (doc == null || closedByThis.containsKey(doc)) {
      return;
    }
    closedByThis.put(doc, Boolean.TRUE);
    try {
      closeQuietly(doc);
    } catch (RuntimeException ignored) {
      // 即便测试覆写或清理钩子抛错也不外溢
    }
  }
}
