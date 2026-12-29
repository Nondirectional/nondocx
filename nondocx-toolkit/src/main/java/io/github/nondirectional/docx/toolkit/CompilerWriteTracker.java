package io.github.nondirectional.docx.toolkit;

import java.util.HashMap;
import java.util.Map;

/**
 * 内部 API — 如有变更，恕不另行通知。
 *
 * <p>按会话句柄记录编译器成功写入次数；不保存任何 POI 对象。句柄换代不重置，关闭或隔离时移除。
 */
final class CompilerWriteTracker {

  private final Map<String, Long> counts = new HashMap<>();

  void record(String docId) {
    counts.merge(docId, 1L, Long::sum);
  }

  long count(String docId) {
    return counts.getOrDefault(docId, 0L);
  }

  void remove(String docId) {
    counts.remove(docId);
  }
}
