package io.github.nondirectional.docx.toolkit.ref;

import io.github.nondirectional.docx.core.api.Document;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** 按逻辑文档维护当前代次 resolver 与最近一次读取快照的轻量上下文。 */
public final class ReferenceContext {

  private final Map<String, Entry> current = new HashMap<>();

  /** 按 docId 保存的最近一次成功读取快照；与 {@link #current} resolver 缓存相互独立。 */
  private final Map<String, ReadSnapshot> readSnapshots = new HashMap<>();

  /** 获取或创建当前文档 resolver。同一 documentKey、generation 和活 Document 复用同一实例， 保证同一会话内重复签发得到相同 opaque id。 */
  public ElementResolver resolver(DocumentRef documentRef, Document document) {
    Objects.requireNonNull(documentRef, "documentRef 不能为空");
    Objects.requireNonNull(document, "document 不能为空");
    Entry existing = current.get(documentRef.documentKey());
    if (existing != null
        && existing.documentRef.equals(documentRef)
        && existing.documentIdentity == document.raw()) {
      return existing.resolver;
    }
    ElementResolver resolver = new ElementResolver(documentRef, document);
    current.put(documentRef.documentKey(), new Entry(documentRef, document.raw(), resolver));
    return resolver;
  }

  /**
   * 发布某文档的最新读取快照，替换该 docId 的旧快照（不影响其他 docId）。
   *
   * @param snapshot 已构造完成的只读快照
   */
  public void publishReadSnapshot(ReadSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot 不能为空");
    readSnapshots.put(snapshot.docId(), snapshot);
  }

  /** 查询某文档当前读取快照；不存在返回 {@code null}。 */
  public ReadSnapshot readSnapshot(String docId) {
    return readSnapshots.get(docId);
  }

  /** 只清除某文档的读取快照，保留当前细粒度 resolver 与已签发的 RunRef 等引用。 */
  public void clearReadSnapshot(String docId) {
    readSnapshots.remove(docId);
  }

  /** 移除逻辑文档的当前 resolver 与读取快照（换文档、关闭或重开时一并释放）。 */
  public void invalidate(String documentKey) {
    current.remove(documentKey);
    readSnapshots.remove(documentKey);
  }

  private static final class Entry {
    private final DocumentRef documentRef;
    private final Object documentIdentity;
    private final ElementResolver resolver;

    private Entry(DocumentRef documentRef, Object documentIdentity, ElementResolver resolver) {
      this.documentRef = documentRef;
      this.documentIdentity = documentIdentity;
      this.resolver = resolver;
    }
  }
}
