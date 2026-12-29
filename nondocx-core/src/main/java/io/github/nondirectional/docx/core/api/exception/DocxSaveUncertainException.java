package io.github.nondirectional.docx.core.api.exception;

/**
 * 原子保存进入移动目标阶段后抛出异常、且无法确认目标文件最终状态时抛出。
 *
 * <p>与进入移动前即可确认原文件未被改动的普通 {@link DocxIOException} 不同，调用方收到本异常时不得假定已回滚，
 * 也不得用旧内存内容覆盖目标文件；应核对磁盘实际内容或重新加载后再决定后续操作。
 */
public class DocxSaveUncertainException extends DocxIOException {

  private static final long serialVersionUID = 1L;

  /**
   * 使用指定的详细信息和原因构造异常。
   *
   * @param message 中文失败上下文说明
   * @param cause 底层异常，可为 {@code null}
   */
  public DocxSaveUncertainException(String message, Throwable cause) {
    super(message, cause);
  }

  /**
   * 使用指定的详细信息构造异常。
   *
   * @param message 中文失败上下文说明
   */
  public DocxSaveUncertainException(String message) {
    super(message, null);
  }
}
