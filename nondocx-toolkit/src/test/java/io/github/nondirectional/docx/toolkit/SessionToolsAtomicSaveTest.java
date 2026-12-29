package io.github.nondirectional.docx.toolkit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.exception.DocxIOException;
import io.github.nondirectional.docx.core.api.exception.DocxSaveUncertainException;
import io.github.nondirectional.docx.toolkit.ref.ReadSnapshot;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 会话安全保存与 compiler 写入计数在保存、失败路径上的行为契约。 */
class SessionToolsAtomicSaveTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void javaSaveAndToolSaveOverwriteSafelyWithoutTouchingGenerationCountOrSnapshot(
      @TempDir Path temp) throws Exception {
    Path seed = seed(temp.resolve("seed.docx"), "初稿");
    DocxToolkit tk = new DocxToolkit();
    String docId = ToolTestSupport.extractDocId(tk.session.openDocx(seed.toString()));
    try {
      assertThat(tk.session.compilerWriteCount(docId)).isZero();
      tk.compiler.readDocument(docId, null);
      ReadSnapshot snapshot = tk.session.sharedReferences().readSnapshot(docId);
      assertThat(snapshot).isNotNull();
      Long generation = tk.session.sharedGenerations().get(docId);

      // 模拟前一批编译器已成功写入（跨工具写入计数联调在第二波由 A 负责人接入后验证）
      tk.session.sharedWriteTracker().record(docId);

      Path target = temp.resolve("尚未/存在的目录/out.docx");
      Path saved = tk.session.saveAtomically(docId, target);
      assertThat(saved).isAbsolute().isEqualTo(target.toAbsolutePath());
      assertThat(target).exists();
      try (Document reopened = Docx.open(target)) {
        assertThat(paragraphTexts(reopened)).containsExactly("初稿");
      }

      // 保存不增加代次或编译器写入计数，也不消耗读取快照
      assertThat(tk.session.sharedGenerations().get(docId)).isEqualTo(generation);
      assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(1L);
      assertThat(tk.session.sharedReferences().readSnapshot(docId)).isSameAs(snapshot);

      tk.session.getDocument(docId).addParagraph("第二次修改");
      String raw = tk.session.saveDocx(docId, target.toString());
      ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
      assertThat(parsed).isNotNull();
      assertThat(parsed.success()).isTrue();
      assertThat(parsed.code()).isEqualTo(ToolResultCode.OK);
      assertThat(parsed.dataText()).isEqualTo(target.toAbsolutePath().toString());
      assertThat(parsed.message()).contains("已保存到").contains(target.toAbsolutePath().toString());
      try (Document reopened = Docx.open(target)) {
        assertThat(paragraphTexts(reopened)).containsExactly("初稿", "第二次修改");
      }
      assertThat(tk.session.sharedGenerations().get(docId)).isEqualTo(generation);
      assertThat(tk.session.compilerWriteCount(docId)).isEqualTo(1L);
      assertThat(tk.session.sharedReferences().readSnapshot(docId)).isSameAs(snapshot);
    } finally {
      tk.session.closeDocx(docId);
    }
  }

  @Test
  void saveAtomicallyValidatesArgumentsAndWrapsParentCreationFailure(@TempDir Path temp)
      throws Exception {
    Path seed = seed(temp.resolve("seed.docx"), "内容");
    SessionTools session = new SessionTools();
    String docId = ToolTestSupport.extractDocId(session.openDocx(seed.toString()));
    try {
      assertThatThrownBy(() -> session.saveAtomically(docId, null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("路径");
      assertThatThrownBy(() -> session.saveAtomically("不存在的句柄", temp.resolve("out.docx")))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("句柄");

      Path blocker = temp.resolve("普通文件");
      Files.write(blocker, new byte[] {1, 2, 3});
      Path impossibleTarget = blocker.resolve("child/out.docx");
      assertThatThrownBy(() -> session.saveAtomically(docId, impossibleTarget))
          .isInstanceOf(DocxIOException.class)
          .hasMessageContaining("无法创建保存目录");

      String raw = session.saveDocx(docId, impossibleTarget.toString());
      assertUnchangedFailure(raw, docId);
    } finally {
      session.closeDocx(docId);
    }
  }

  @Test
  void saveDocxRejectsSymlinkTargetWithoutChangingBytesOrLeavingTempFiles(@TempDir Path temp)
      throws Exception {
    Path seed = seed(temp.resolve("session.docx"), "会话初稿");
    Path targetFile = seed(temp.resolve("target.docx"), "磁盘原件");
    Path link = temp.resolve("link.docx");
    Files.createSymbolicLink(link, targetFile.getFileName());

    byte[] targetBytes = Files.readAllBytes(targetFile);
    Set<String> entriesBefore = entryNames(temp);

    SessionTools session = new SessionTools();
    String docId = ToolTestSupport.extractDocId(session.openDocx(seed.toString()));
    try {
      session.getDocument(docId).addParagraph("内存新改动");
      String raw = session.saveDocx(docId, link.toString());

      assertUnchangedFailure(raw, docId);
      assertThat(Files.isSymbolicLink(link)).isTrue();
      assertThat(Files.readAllBytes(targetFile)).isEqualTo(targetBytes);
      assertThat(entryNames(temp)).isEqualTo(entriesBefore);
    } finally {
      session.closeDocx(docId);
    }
  }

  @Test
  void saveDocxRejectsDirectoryTargetWithoutLeavingTempFiles(@TempDir Path temp) throws Exception {
    Path seed = seed(temp.resolve("session.docx"), "会话初稿");
    Path dirTarget = Files.createDirectory(temp.resolve("目标目录"));
    Set<String> entriesBefore = entryNames(temp);

    SessionTools session = new SessionTools();
    String docId = ToolTestSupport.extractDocId(session.openDocx(seed.toString()));
    try {
      session.getDocument(docId).addParagraph("内存新改动");
      String raw = session.saveDocx(docId, dirTarget.toString());

      assertUnchangedFailure(raw, docId);
      assertThat(Files.isDirectory(dirTarget)).isTrue();
      assertThat(entryNames(dirTarget)).isEmpty();
      assertThat(entryNames(temp)).isEqualTo(entriesBefore);
    } finally {
      session.closeDocx(docId);
    }
  }

  @Test
  void saveDocxRejectsPosixReadOnlyTargetAndKeepsOriginalBytes(@TempDir Path temp)
      throws Exception {
    assumeTrue(
        Files.getFileStore(temp).supportsFileAttributeView(PosixFileAttributeView.class),
        "当前文件系统不支持 POSIX 权限位");
    Path seed = seed(temp.resolve("session.docx"), "会话初稿");
    Path readOnly = seed(temp.resolve("readonly.docx"), "只读原件");
    Set<PosixFilePermission> originalPerms = Files.getPosixFilePermissions(readOnly);
    Set<PosixFilePermission> readOnlyPerms =
        EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.GROUP_READ,
            PosixFilePermission.OTHERS_READ);
    Files.setPosixFilePermissions(readOnly, readOnlyPerms);
    try {
      assumeFalse(Files.isWritable(readOnly), "root 等特权用户下只读位不阻止写入");
      byte[] originalBytes = Files.readAllBytes(readOnly);
      Set<String> entriesBefore = entryNames(temp);

      SessionTools session = new SessionTools();
      String docId = ToolTestSupport.extractDocId(session.openDocx(seed.toString()));
      try {
        session.getDocument(docId).addParagraph("内存新改动");
        String raw = session.saveDocx(docId, readOnly.toString());

        assertUnchangedFailure(raw, docId);
        assertThat(Files.readAllBytes(readOnly)).isEqualTo(originalBytes);
        assertThat(entryNames(temp)).isEqualTo(entriesBefore);
      } finally {
        session.closeDocx(docId);
      }
    } finally {
      Files.setPosixFilePermissions(readOnly, originalPerms);
    }
  }

  @Test
  void saveDocxHandlesNullOrBlankOutputPathAndClosedHandleWithoutThrowing(@TempDir Path temp)
      throws Exception {
    Path seed = seed(temp.resolve("seed.docx"), "内容");
    SessionTools session = new SessionTools();
    String docId = ToolTestSupport.extractDocId(session.openDocx(seed.toString()));

    for (String badPath : new String[] {null, "", "   "}) {
      String raw = session.saveDocx(docId, badPath);
      assertUnchangedFailure(raw, docId);
      ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
      assertThat(parsed.message()).contains("保存目标路径不能为空");
    }

    ToolResultParser.Snapshot closed = ToolTestSupport.parse(session.saveDocx("不存在的句柄", null));
    assertThat(closed.success()).isFalse();
    assertThat(closed.code()).isEqualTo(ToolResultCode.DOCUMENT_CLOSED);

    session.closeDocx(docId);
    ToolResultParser.Snapshot afterClose =
        ToolTestSupport.parse(session.saveDocx(docId, temp.resolve("after.docx").toString()));
    assertThat(afterClose.code()).isEqualTo(ToolResultCode.DOCUMENT_CLOSED);
    assertThatThrownBy(() -> session.saveAtomically(docId, temp.resolve("after.docx")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void saveDocxMapsSaveUncertainExceptionToUnknownWithoutClaimingRollback(@TempDir Path temp)
      throws Exception {
    // core 的 Document 是 final，不能按初稿设想用子类覆写；此处覆写会话 Java 保存接缝驱动工具回执分支。
    Path original = seed(temp.resolve("original.docx"), "原件内容");
    byte[] originalBytes = Files.readAllBytes(original);
    SessionTools session =
        new SessionTools() {
          @Override
          public Path saveAtomically(String docId, Path target) {
            throw new DocxSaveUncertainException("模拟移动后结果无法确认");
          }
        };
    String docId = ToolTestSupport.extractDocId(session.openDocx(original.toString()));
    try {
      String raw = session.saveDocx(docId, original.toString());
      ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
      assertThat(parsed).isNotNull();
      assertThat(parsed.success()).isFalse();
      assertThat(parsed.code()).isEqualTo(ToolResultCode.SAVE_FAILED);
      assertThat(parsed.message())
          .contains("无法确认")
          .contains("核对")
          .doesNotContain("原文件未被替换")
          .doesNotContain("已回滚");
      JsonNode data = MAPPER.readTree(parsed.dataText());
      assertThat(data.get("docId").asText()).isEqualTo(docId);
      assertThat(data.get("targetState").asText()).isEqualTo("unknown");
      assertThat(Files.readAllBytes(original)).isEqualTo(originalBytes);
    } finally {
      session.closeDocx(docId);
    }
  }

  private static void assertUnchangedFailure(String raw, String docId) throws IOException {
    ToolResultParser.Snapshot parsed = ToolTestSupport.parse(raw);
    assertThat(parsed).isNotNull();
    assertThat(parsed.success()).isFalse();
    assertThat(parsed.code()).isEqualTo(ToolResultCode.SAVE_FAILED);
    assertThat(parsed.message()).contains("保存").doesNotContain("已回滚");
    JsonNode data = MAPPER.readTree(parsed.dataText());
    assertThat(data.get("docId").asText()).isEqualTo(docId);
    assertThat(data.get("targetState").asText()).isEqualTo("unchanged");
  }

  private static Path seed(Path path, String... texts) throws IOException {
    try (Document doc = Docx.create()) {
      for (String text : texts) {
        doc.addParagraph(text);
      }
      doc.save(path);
    }
    return path;
  }

  private static Set<String> entryNames(Path dir) throws IOException {
    try (Stream<Path> entries = Files.list(dir)) {
      return entries
          .map(p -> p.getFileName().toString())
          .collect(Collectors.toCollection(TreeSet::new));
    }
  }

  private static java.util.List<String> paragraphTexts(Document doc) {
    return doc.paragraphs().stream().map(p -> p.text()).collect(Collectors.toList());
  }
}
