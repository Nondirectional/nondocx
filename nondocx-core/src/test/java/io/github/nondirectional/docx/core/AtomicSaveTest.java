package io.github.nondirectional.docx.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.exception.DocxIOException;
import io.github.nondirectional.docx.core.api.exception.DocxSaveUncertainException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 公开门面 {@link Document#saveAtomically(java.nio.file.Path)} 的真实文件系统端到端测试。 */
class AtomicSaveTest {

  @Test
  void firstSaveAndOverwriteSamePathCanBeReopened(@TempDir Path dir) throws Exception {
    Path target = dir.resolve("atomic-end-to-end.docx");

    try (Document first = Docx.create()) {
      first.addParagraph("第一版");
      first.saveAtomically(target);
    }
    assertThat(readSingleParagraph(target)).isEqualTo("第一版");

    try (Document second = Docx.create()) {
      second.addParagraph("覆盖后的第二版");
      second.saveAtomically(target);
    }
    assertThat(readSingleParagraph(target)).isEqualTo("覆盖后的第二版");
    assertDirectoryEntries(dir, "atomic-end-to-end.docx");

    Path brandNew = dir.resolve("brand-new.docx");
    try (Document third = Docx.create()) {
      third.addParagraph("首次直接保存");
      third.saveAtomically(brandNew);
    }
    assertThat(readSingleParagraph(brandNew)).isEqualTo("首次直接保存");
    assertDirectoryEntries(dir, "atomic-end-to-end.docx", "brand-new.docx");
  }

  @Test
  void relativePathTargetSavesToResolvedAbsoluteFile(@TempDir Path dir) throws Exception {
    Path base = Path.of("").toAbsolutePath();
    Path absTarget = dir.resolve("relative-target.docx");
    Path relative = base.relativize(absTarget);
    assertThat(relative.isAbsolute()).isFalse();

    try (Document doc = Docx.create()) {
      doc.addParagraph("相对路径目标");
      doc.saveAtomically(relative);
    }

    assertThat(absTarget).exists().isRegularFile();
    assertThat(readSingleParagraph(relative)).isEqualTo("相对路径目标");
  }

  @Test
  void posixPermissionsArePreservedWhenOverwritingExistingFile(@TempDir Path dir) throws Exception {
    assumePosix(dir);
    Path target = dir.resolve("perms-preserved.docx");
    try (Document old = Docx.create()) {
      old.addParagraph("旧权限文件");
      old.saveAtomically(target);
    }
    Set<PosixFilePermission> expected = PosixFilePermissions.fromString("rw-r-----");
    Files.setPosixFilePermissions(target, expected);

    try (Document doc = Docx.create()) {
      doc.addParagraph("权限保留验证");
      doc.saveAtomically(target);
    }

    assertThat(Files.getPosixFilePermissions(target)).isEqualTo(expected);
    assertThat(readSingleParagraph(target)).isEqualTo("权限保留验证");
    assertDirectoryEntries(dir, "perms-preserved.docx");
  }

  @Test
  void posixReadOnlyTargetRejectedDespiteDirectoryWritableAndBytesUnchanged(@TempDir Path dir)
      throws Exception {
    assumePosix(dir);
    Path target = dir.resolve("readonly-target.docx");
    byte[] oldBytes = createDocxBytes("只读原件");
    Files.write(target, oldBytes);
    Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("r--r--r--"));
    try {
      assertThat(Files.isWritable(dir)).isTrue();

      try (Document doc = Docx.create()) {
        doc.addParagraph("尝试覆盖");
        assertThatThrownBy(() -> doc.saveAtomically(target))
            .isInstanceOf(IllegalArgumentException.class)
            .isNotInstanceOf(DocxSaveUncertainException.class);
      }

      assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
      assertThat(Files.getPosixFilePermissions(target))
          .isEqualTo(PosixFilePermissions.fromString("r--r--r--"));
      assertDirectoryEntries(dir, "readonly-target.docx");
    } finally {
      Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r--r--"));
    }
  }

  @Test
  void symlinkTargetRejectedAndLinkAndOriginalUnaffected(@TempDir Path dir) throws Exception {
    Path real = dir.resolve("real.docx");
    byte[] realBytes = createDocxBytes("被链接的原件");
    Files.write(real, realBytes);
    Path link = dir.resolve("link.docx");
    Files.createSymbolicLink(link, real.getFileName());
    Path brokenLink = dir.resolve("broken-link.docx");
    Files.createSymbolicLink(brokenLink, Path.of("missing-target.docx"));

    try (Document doc = Docx.create()) {
      doc.addParagraph("试图穿过链接");
      assertThatThrownBy(() -> doc.saveAtomically(link))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("符号链接");
      assertThatThrownBy(() -> doc.saveAtomically(brokenLink))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("符号链接");
    }

    assertThat(Files.isSymbolicLink(link)).isTrue();
    assertThat(Files.isSymbolicLink(brokenLink)).isTrue();
    assertThat(Files.readAllBytes(real)).isEqualTo(realBytes);
    assertDirectoryEntries(dir, "real.docx", "link.docx", "broken-link.docx");
  }

  @Test
  void directoryTargetRejectedAndUnchanged(@TempDir Path dir) throws Exception {
    Path subDir = Files.createDirectory(dir.resolve("target-dir"));
    Path marker = subDir.resolve("keep.txt");
    Files.write(marker, "keep".getBytes(StandardCharsets.UTF_8));

    try (Document doc = Docx.create()) {
      doc.addParagraph("不能覆盖目录");
      assertThatThrownBy(() -> doc.saveAtomically(subDir))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("普通文件");
    }

    assertThat(subDir).exists().isDirectory();
    assertThat(marker).exists();
    assertDirectoryEntries(dir, "target-dir");
  }

  @Test
  void missingOrNonDirectoryParentRejectedWithoutCreatingDirectories(@TempDir Path dir)
      throws Exception {
    Path missingParent = dir.resolve("not-created");
    Path targetUnderMissing = missingParent.resolve("out.docx");

    try (Document doc = Docx.create()) {
      doc.addParagraph("父目录不存在");
      assertThatThrownBy(() -> doc.saveAtomically(targetUnderMissing))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("父目录");
    }

    assertThat(missingParent).doesNotExist();
    assertThat(targetUnderMissing).doesNotExist();

    Path fileAsParent = dir.resolve("plain-file");
    Files.write(fileAsParent, "parent is file".getBytes(StandardCharsets.UTF_8));
    try (Document doc = Docx.create()) {
      doc.addParagraph("父路径非目录");
      assertThatThrownBy(() -> doc.saveAtomically(fileAsParent.resolve("out.docx")))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("父目录");
    }
    assertThat(fileAsParent).isRegularFile();
  }

  @Test
  void nullTargetThrowsIllegalArgumentException() {
    try (Document doc = Docx.create()) {
      assertThatThrownBy(() -> doc.saveAtomically(null))
          .isInstanceOf(IllegalArgumentException.class)
          .isNotInstanceOf(NullPointerException.class);
    }
  }

  @Test
  void uncertainExceptionRemainsSubclassOfDocxIOExceptionForCatchCompatibility() {
    assertThat(DocxIOException.class.isAssignableFrom(DocxSaveUncertainException.class)).isTrue();
  }

  private static void assumePosix(Path dir) throws IOException {
    assumeTrue(
        Files.getFileStore(dir).supportsFileAttributeView(PosixFileAttributeView.class),
        "当前文件系统不支持 POSIX 权限位");
  }

  private static byte[] createDocxBytes(String text) throws IOException {
    try (Document doc = Docx.create()) {
      doc.addParagraph(text);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      doc.save(out);
      return out.toByteArray();
    }
  }

  private static String readSingleParagraph(Path path) throws Exception {
    try (Document opened = Docx.open(path)) {
      assertThat(opened.paragraphs()).hasSize(1);
      return opened.paragraph(0).text();
    }
  }

  private static void assertDirectoryEntries(Path dir, String... expectedNames) throws IOException {
    try (Stream<Path> stream = Files.list(dir)) {
      List<String> actual =
          stream.map(p -> p.getFileName().toString()).sorted().collect(Collectors.toList());
      assertThat(actual).containsExactlyInAnyOrder(expectedNames);
    }
  }
}
