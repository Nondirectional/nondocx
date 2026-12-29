package io.github.nondirectional.docx.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.exception.DocxFormatException;
import io.github.nondirectional.docx.core.api.exception.DocxIOException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证 {@link Docx} 工厂和 {@link Document} 打开/保存往返的基本功能。
 *
 * <p>阶段 2 冒烟测试：创建→保存→打开不抛出异常，添加的段落能在往返后存活， 且错误映射能区分缺失文件（IO）与无效字节（格式）。
 */
class DocumentOpenSaveTest {

  @Test
  void createSaveOpenRoundTripsEmptyDoc(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("empty.docx");

    Document original = Docx.create();
    original.save(file);

    try (Document opened = Docx.open(file)) {
      assertThat(opened.bodyElements()).isEmpty();
    }
  }

  @Test
  void addParagraphPersistsAcrossRoundTrip(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("hello.docx");

    Document original = Docx.create();
    original.addParagraph("Hello");
    original.save(file);

    try (Document opened = Docx.open(file)) {
      assertThat(opened.paragraphs()).hasSize(1);
      assertThat(opened.paragraph(0).text()).isEqualTo("Hello");
    }
  }

  @Test
  void openInvalidBytesThrowsFormatException() {
    assertThatThrownBy(() -> Docx.open(new ByteArrayInputStream("not a docx".getBytes())))
        .isInstanceOf(DocxFormatException.class)
        .hasMessageContaining("Not a valid docx file");
  }

  @Test
  void openMissingFileThrowsIOException(@TempDir Path tmp) {
    Path missing = tmp.resolve("does-not-exist.docx");
    assertThatThrownBy(() -> Docx.open(missing))
        .isInstanceOf(DocxIOException.class)
        .hasMessageContaining("Failed to open document");
  }

  @Test
  void saveAtomicallyFirstSaveAndOverwriteReopenWithExpectedContent(@TempDir Path tmp)
      throws Exception {
    Path target = tmp.resolve("atomic.docx");

    try (Document first = Docx.create()) {
      first.addParagraph("初稿");
      first.saveAtomically(target);
    }
    try (Document opened = Docx.open(target)) {
      assertThat(opened.paragraph(0).text()).isEqualTo("初稿");
    }

    try (Document second = Docx.create()) {
      second.addParagraph("安全覆盖");
      second.saveAtomically(target);
    }
    try (Document opened = Docx.open(target)) {
      assertThat(opened.paragraph(0).text()).isEqualTo("安全覆盖");
    }
  }

  @Test
  void saveAtomicallyRejectsSymlinkAndMissingParentWithoutTouchingOriginal(@TempDir Path tmp)
      throws Exception {
    Path original = tmp.resolve("original.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("原件");
      doc.save(original);
    }
    byte[] before = Files.readAllBytes(original);
    Path link = tmp.resolve("alias.docx");
    Files.createSymbolicLink(link, original.getFileName());

    try (Document doc = Docx.create()) {
      assertThatThrownBy(() -> doc.saveAtomically(link))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> doc.saveAtomically(tmp.resolve("missing-dir").resolve("x.docx")))
          .isInstanceOf(IllegalArgumentException.class);
    }

    assertThat(Files.isSymbolicLink(link)).isTrue();
    assertThat(Files.readAllBytes(original)).isEqualTo(before);
  }

  @Test
  void legacySaveMethodsKeepStreamOwnershipAndDirectPathBehavior(@TempDir Path tmp)
      throws Exception {
    Path plain = tmp.resolve("legacy-direct.docx");
    Path base = Path.of("").toAbsolutePath();
    Path relative = base.relativize(plain);

    try (Document doc = Docx.create()) {
      doc.addParagraph("旧契约");
      TrackingOutputStream tracking = new TrackingOutputStream();
      doc.save(tracking);
      assertThat(tracking.closed).isFalse();
      try (Document fromStream = Docx.open(new ByteArrayInputStream(tracking.toByteArray()))) {
        assertThat(fromStream.paragraph(0).text()).isEqualTo("旧契约");
      }

      doc.save(relative);
      try (Document reopened = Docx.open(plain)) {
        assertThat(reopened.paragraph(0).text()).isEqualTo("旧契约");
      }

      Path fileTarget = tmp.resolve("legacy-file.docx");
      doc.save(fileTarget.toFile());
      try (Document reopened = Docx.open(fileTarget)) {
        assertThat(reopened.paragraph(0).text()).isEqualTo("旧契约");
      }
    }
  }

  private static final class TrackingOutputStream extends ByteArrayOutputStream {
    private boolean closed;

    @Override
    public void close() throws IOException {
      closed = true;
      super.close();
    }
  }
}
