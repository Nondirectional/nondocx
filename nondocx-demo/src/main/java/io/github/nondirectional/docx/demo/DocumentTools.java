package io.github.nondirectional.docx.demo;

import com.non.chain.tool.ToolDef;
import io.github.nondirectional.docx.core.api.exception.DocxIOException;
import io.github.nondirectional.docx.core.api.exception.DocxSaveUncertainException;
import io.github.nondirectional.docx.toolkit.DocxToolkit;
import io.github.nondirectional.docx.toolkit.result.ToolResult;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import io.github.nondirectional.docx.toolkit.result.ToolResultRenderer;
import java.nio.file.Path;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * 文档会话工具：只读句柄查询 + 应用层强制保存。
 *
 * <p>单 Agent 回归后，本类合并了原 {@code CurrentDocumentTools}（只读 {@code current_document}）与 {@code
 * DocumentSessionTools}（保存）。关键变化：
 *
 * <ul>
 *   <li>{@code current_document} 仍是 {@code @ToolDef}——单 Agent 需要它定位文档。
 *   <li>{@code saveCurrentDocument} <b>不再是工具</b>（无 {@code @ToolDef}）。它是应用层方法，由 {@link AgentBridge}
 *       在 agent 主循环结束（{@code AgentEvent.Complete}）时强制调用，避免 LLM "漏调 save / 谎报成功"带来的自述与磁盘真相鸿沟。见
 *       {@code agent-single.md} spec。
 * </ul>
 *
 * <p>原 {@code CurrentDocumentTools} 为隔离 {@code save_current_document} 而独立成类——因为 {@code
 * ToolRegistry.scan} 全量扫描无选择性，主 Agent 一旦 scan 含 save 的类就会获得保存能力。 单 Agent 模式下"主 Agent
 * 无写工具"的约束不复存在，拆分理由消失，故合并。
 */
final class DocumentTools {

  private final DocxToolkit toolkit;
  private final Supplier<String> docId;
  private final Supplier<Path> outputPath;
  private final BiFunction<String, Path, Path> atomicSaver;

  DocumentTools(DocxToolkit toolkit, Supplier<String> docId, Supplier<Path> outputPath) {
    this(toolkit, docId, outputPath, null);
  }

  /**
   * 测试可注入原子保存接缝（生产默认 {@code toolkit.session::saveAtomically}）。
   *
   * <p>用于在不依赖文件系统移动故障的条件下验证 {@link DocxSaveUncertainException} 子类优先捕获与普通 {@link DocxIOException}
   * 的区分。
   */
  DocumentTools(
      DocxToolkit toolkit,
      Supplier<String> docId,
      Supplier<Path> outputPath,
      BiFunction<String, Path, Path> atomicSaver) {
    this.toolkit = toolkit;
    this.docId = docId;
    this.outputPath = outputPath;
    this.atomicSaver = atomicSaver != null ? atomicSaver : toolkit.session::saveAtomically;
  }

  /**
   * 返回当前文档句柄 {@code doc_id}。单 Agent 调用 view/body 等工具前先用它获取 doc_id。
   *
   * <p>{@code doc_id} 由服务端注入（{@link AgentBridge#docId}），模型不接触文件路径。除字段非空外，还会校验会话中确有
   * 对应活文档；句柄已关闭或失效时返回 {@code document_closed}，不会把失效句柄交给后续读写工具。
   */
  @ToolDef(
      name = "current_document",
      description = "返回当前文档句柄 doc_id（如 doc-1），供 view/body 等工具定位文档。先调用它获取 doc_id。")
  public String currentDocument() {
    String id = docId.get();
    if (id == null || id.isBlank() || toolkit.session.getDocument(id) == null) {
      return ToolResultRenderer.render(
          ToolResult.fail(ToolResultCode.DOCUMENT_CLOSED, "当前没有可用的打开文档句柄，请重新打开文档"));
    }
    return ToolResultRenderer.render(ToolResult.ok(id, "当前文档句柄 " + id));
  }

  /**
   * 应用层强制保存：通过 {@code SessionTools.saveAtomically} Java 安全路径原子替换目标，无质检门控。
   *
   * <p>直接消费 {@code saveAtomically} 的返回值与异常类型（不解析 {@code save_docx} 中文回执串）：成功返回 {@code saved=true,
   * changed=true}；移动前失败/参数非法返回 {@link SaveOutcome#failed(String)}；{@link
   * DocxSaveUncertainException} 返回 {@link SaveOutcome#uncertain(String)}；句柄不存在或失效返回 {@link
   * SaveOutcome#invalidHandle(String)}。
   *
   * <p>由 {@link AgentBridge} 的 {@code Complete} flush 调用，<b>不是</b> LLM 工具。
   *
   * <p><b>质检语义变更（2026-07-17）</b>：原实现保存前跑全量规则质检，按 error 拒绝落盘。现质检改为「只读复审
   * SubAgent」复审意图达成度，且复审为<b>软警告</b>（不拦截保存）——故本方法不再做任何质检门控，dirty 即落盘。 复审结论由 {@link AgentBridge} 在
   * flush 时另行收集，随 {@code edit_outcome} 回传，不在此产出。
   *
   * @param cancelled 本轮是否已取消（取消则拒绝保存）
   * @return 保存结果（成功 / 失败原因）；{@link SaveOutcome#qualityReport} 始终为空——复审结论由 AgentBridge 填充
   */
  SaveOutcome saveCurrentDocument(boolean cancelled) {
    if (cancelled) {
      return SaveOutcome.cancelled();
    }
    String currentDocId = docId.get();
    if (currentDocId == null
        || currentDocId.isBlank()
        || toolkit.session.getDocument(currentDocId) == null) {
      return SaveOutcome.invalidHandle("当前文档句柄不存在或已失效，无法保存");
    }
    try {
      atomicSaver.apply(currentDocId, outputPath.get());
      return SaveOutcome.of(true, true, "", "");
    } catch (DocxSaveUncertainException e) {
      // 必须先捕获子类：移动阶段结果未知，目标可能已替换，严禁按普通失败回写旧内存。
      return SaveOutcome.uncertain("保存结果无法确认，请核对磁盘文件：" + exceptionMessage(e));
    } catch (DocxIOException | IllegalArgumentException e) {
      boolean stillInvalid = toolkit.session.getDocument(currentDocId) == null;
      String reason = "保存失败（原文件未替换）：" + exceptionMessage(e);
      return stillInvalid ? SaveOutcome.invalidHandle(reason) : SaveOutcome.failed(reason);
    }
  }

  private static String exceptionMessage(Throwable e) {
    return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
  }

  /**
   * 保存结果：携带成败、变更标记、质检报告与原因，供 {@link AgentBridge} 组装 {@code edit_outcome} 帧。
   *
   * <p>除原有四个字段外，补充两个结构化事实标记（均不影响原有工厂与字段语义）：
   *
   * <ul>
   *   <li>{@link #uncertain}：原子移动结果未知，磁盘目标状态待核对，<b>不得</b>当作普通失败重开回滚或用旧内存覆盖。
   *   <li>{@link #handleInvalid}：句柄不存在或已失效，上层应停用该句柄并要求重新打开，而非按普通保存失败处理。
   * </ul>
   */
  static final class SaveOutcome {
    final boolean saved;
    final boolean changed;
    final String qualityReport;
    final String error;
    final boolean uncertain;
    final boolean handleInvalid;

    private SaveOutcome(
        boolean saved,
        boolean changed,
        String qualityReport,
        String error,
        boolean uncertain,
        boolean handleInvalid) {
      this.saved = saved;
      this.changed = changed;
      this.qualityReport = qualityReport;
      this.error = error;
      this.uncertain = uncertain;
      this.handleInvalid = handleInvalid;
    }

    private SaveOutcome(boolean saved, boolean changed, String qualityReport, String error) {
      this(saved, changed, qualityReport, error, false, false);
    }

    static SaveOutcome cancelled() {
      return new SaveOutcome(false, false, "", "用户已取消，未保存");
    }

    /** 普通未替换失败：目标文件保持原样（{@code uncertain=false, handleInvalid=false}）。 */
    static SaveOutcome failed(String reason) {
      return new SaveOutcome(false, false, "", reason);
    }

    /**
     * 移动结果未知：目标可能已替换也可能未替换（{@code saved=false, uncertain=true, handleInvalid=false}）。
     *
     * <p>调用方收到本结果必须停用当前内存句柄并提示核对磁盘文件，禁止自动重试保存或回写旧内容。
     */
    static SaveOutcome uncertain(String reason) {
      return new SaveOutcome(false, false, "", reason, true, false);
    }

    /** 句柄失效/不存在（{@code saved=false, handleInvalid=true}），供上层判会话无效而非普通回滚。 */
    static SaveOutcome invalidHandle(String reason) {
      return new SaveOutcome(false, false, "", reason, false, true);
    }

    /** 兼容工厂：构造普通保存结果（{@code uncertain=false, handleInvalid=false}）。 */
    static SaveOutcome of(boolean saved, boolean changed, String qualityReport, String error) {
      return new SaveOutcome(saved, changed, qualityReport, error);
    }

    /** 完整工厂：显式指定结果未知与句柄失效标记。 */
    static SaveOutcome of(
        boolean saved,
        boolean changed,
        String qualityReport,
        String error,
        boolean uncertain,
        boolean handleInvalid) {
      return new SaveOutcome(saved, changed, qualityReport, error, uncertain, handleInvalid);
    }
  }
}
