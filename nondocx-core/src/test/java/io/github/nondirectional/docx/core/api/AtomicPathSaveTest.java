package io.github.nondirectional.docx.core.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.exception.DocxIOException;
import io.github.nondirectional.docx.core.api.exception.DocxSaveUncertainException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 通过包内 IO 接缝结合真实临时目录验证 {@link AtomicPathSave} 的全部故障分支。 */
class AtomicPathSaveTest {

  private static final String OLD_TEXT = "旧稿内容-必须保留";
  private static final String NEW_TEXT = "新稿内容-应安全落盘";

  @Test
  void partialWriteFailureKeepsOldBytesAndCleansTemp(@TempDir Path dir) throws Exception {
    Path target = writeDocx(dir.resolve("partial.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);
    IOException writeFailure = new IOException("模拟磁盘写入中途失败（仅写出部分字节）");

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public OutputStream openOutputStream(Path temp) throws IOException {
            return partialFailingStream(super.openOutputStream(temp), 128, writeFailure);
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops));

    assertThat(thrown)
        .isInstanceOf(DocxIOException.class)
        .isNotInstanceOf(DocxSaveUncertainException.class);
    assertCauseChainContains(thrown, writeFailure);
    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    assertDirectoryContainsOnly(dir, target.getFileName().toString());
  }

  @Test
  void partialWriteFailureOnFirstSaveLeavesNoTargetAndCleansTemp(@TempDir Path dir)
      throws Exception {
    Path target = dir.resolve("first-save-partial.docx");
    IOException writeFailure = new IOException("首次保存写入中断");

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public OutputStream openOutputStream(Path temp) throws IOException {
            return partialFailingStream(super.openOutputStream(temp), 64, writeFailure);
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops));

    assertThat(thrown)
        .isInstanceOf(DocxIOException.class)
        .isNotInstanceOf(DocxSaveUncertainException.class);
    assertCauseChainContains(thrown, writeFailure);
    assertThat(Files.exists(target)).isFalse();
    assertDirectoryContainsOnly(dir);
  }

  @Test
  void writePackageSeamFailureKeepsOldBytesAndPreservesCause(@TempDir Path dir) throws Exception {
    Path target = writeDocx(dir.resolve("seam-write.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);
    IOException seamFailure = new IOException("接缝 writePackage 直接写入失败");

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public void writePackage(Document document, OutputStream out) throws IOException {
            out.write(new byte[] {1, 2, 3, 4});
            throw seamFailure;
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops));

    assertThat(thrown)
        .isInstanceOf(DocxIOException.class)
        .isNotInstanceOf(DocxSaveUncertainException.class);
    assertThat(thrown.getCause()).isSameAs(seamFailure);
    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    assertDirectoryContainsOnly(dir, target.getFileName().toString());
  }

  @Test
  void closeStreamFailureKeepsOldBytesAndCleansTemp(@TempDir Path dir) throws Exception {
    Path target = writeDocx(dir.resolve("close-fail.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);
    IOException closeFailure = new IOException("模拟关闭输出流失败");

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public OutputStream openOutputStream(Path temp) throws IOException {
            return new FilterOutputStream(super.openOutputStream(temp)) {
              @Override
              public void close() throws IOException {
                super.close();
                throw closeFailure;
              }
            };
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops));

    assertThat(thrown)
        .isInstanceOf(DocxIOException.class)
        .isNotInstanceOf(DocxSaveUncertainException.class);
    assertThat(thrown.getCause()).isSameAs(closeFailure);
    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    assertDirectoryContainsOnly(dir, target.getFileName().toString());
  }

  @Test
  void verificationFailureKeepsOldBytesAndCleansTemp(@TempDir Path dir) throws Exception {
    Path target = writeDocx(dir.resolve("verify-fail.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);
    IOException verifyCause = new IOException("模拟重开读取到损坏 ZIP 目录");

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public void verifyPackage(Path temp) throws IOException {
            throw verifyCause;
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops));

    assertThat(thrown)
        .isInstanceOf(DocxIOException.class)
        .isNotInstanceOf(DocxSaveUncertainException.class);
    assertThat(thrown.getCause()).isSameAs(verifyCause);
    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    assertDirectoryContainsOnly(dir, target.getFileName().toString());
  }

  @Test
  void corruptStagedPackageFailsRealReopenVerificationAndCleansTemp(@TempDir Path dir)
      throws Exception {
    Path target = writeDocx(dir.resolve("corrupt-stage.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public void writePackage(Document document, OutputStream out) throws IOException {
            out.write("not a zip docx package".getBytes(StandardCharsets.UTF_8));
          }
        };

    assertThatThrownBy(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops))
        .isInstanceOf(DocxIOException.class)
        .isNotInstanceOf(DocxSaveUncertainException.class)
        .hasCauseInstanceOf(RuntimeException.class)
        .hasMessageContaining(target.toAbsolutePath().toString());

    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    assertDirectoryContainsOnly(dir, target.getFileName().toString());
  }

  @Test
  void permissionReadFailureStopsBeforeCreatingTempAndThrowsPlainIOException(@TempDir Path dir)
      throws Exception {
    Path target = writeDocx(dir.resolve("perm-read.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);
    IOException readFailure = new IOException("模拟读取 POSIX 权限失败");

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public boolean supportsPosix(Path path) {
            return true;
          }

          @Override
          public Set<PosixFilePermission> getPosixPermissions(Path path) throws IOException {
            throw readFailure;
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops));

    assertThat(thrown)
        .isInstanceOf(DocxIOException.class)
        .isNotInstanceOf(DocxSaveUncertainException.class);
    assertThat(thrown.getCause()).isSameAs(readFailure);
    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    assertDirectoryContainsOnly(dir, target.getFileName().toString());
  }

  @Test
  void permissionCopyFailureStopsBeforeMoveAndThrowsPlainIOException(@TempDir Path dir)
      throws Exception {
    Path target = writeDocx(dir.resolve("perm-copy.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);
    boolean posix =
        Files.getFileStore(target).supportsFileAttributeView(PosixFileAttributeView.class);
    Set<PosixFilePermission> originalPerms =
        posix
            ? PosixFilePermissions.fromString("rw-r-----")
            : Collections.<PosixFilePermission>emptySet();
    if (posix) {
      Files.setPosixFilePermissions(target, originalPerms);
    }
    IOException copyFailure = new IOException("模拟设置暂存文件权限失败");

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public boolean supportsPosix(Path path) {
            return posix;
          }

          @Override
          public void setPosixPermissions(Path path, Set<PosixFilePermission> permissions)
              throws IOException {
            throw copyFailure;
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops));

    assertThat(thrown)
        .isInstanceOf(DocxIOException.class)
        .isNotInstanceOf(DocxSaveUncertainException.class);
    assertThat(thrown.getCause()).isSameAs(copyFailure);
    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    if (posix) {
      assertThat(Files.getPosixFilePermissions(target)).isEqualTo(originalPerms);
    }
    assertDirectoryContainsOnly(dir, target.getFileName().toString());
  }

  @Test
  void atomicMoveNotSupportedThrowsPlainIOExceptionAndKeepsOldBytes(@TempDir Path dir)
      throws Exception {
    Path target = writeDocx(dir.resolve("no-atomic.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);
    AtomicMoveNotSupportedException unsupported =
        new AtomicMoveNotSupportedException("temp", target.toString(), "模拟文件系统不支持 ATOMIC_MOVE");

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public void atomicMove(Path source, Path dest) throws IOException {
            throw unsupported;
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops));

    assertThat(thrown)
        .isInstanceOf(DocxIOException.class)
        .isNotInstanceOf(DocxSaveUncertainException.class);
    assertThat(thrown.getCause()).isSameAs(unsupported);
    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    assertDirectoryContainsOnly(dir, target.getFileName().toString());
  }

  @Test
  void unsupportedOperationFromMoveThrowsPlainIOExceptionAndFirstSaveLeavesNoTarget(
      @TempDir Path dir) throws Exception {
    Path target = dir.resolve("unsupported-first.docx");

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public void atomicMove(Path source, Path dest) {
            throw new UnsupportedOperationException("不支持原子移动选项");
          }
        };

    assertThatThrownBy(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops))
        .isInstanceOf(DocxIOException.class)
        .isNotInstanceOf(DocxSaveUncertainException.class)
        .hasCauseInstanceOf(UnsupportedOperationException.class);

    assertThat(Files.exists(target)).isFalse();
    assertDirectoryContainsOnly(dir);
  }

  @Test
  void moveNotAppliedExceptionMeansUnchangedTargetAndPlainIOException(@TempDir Path dir)
      throws Exception {
    Path target = writeDocx(dir.resolve("move-before-fail.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);
    AccessDeniedException denied = new AccessDeniedException(target.toString());
    AtomicPathSave.MoveNotAppliedException notApplied =
        new AtomicPathSave.MoveNotAppliedException("模拟替换前权限拒绝", denied);

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public void atomicMove(Path source, Path dest) throws IOException {
            throw notApplied;
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops));

    assertThat(thrown)
        .isInstanceOf(DocxIOException.class)
        .isNotInstanceOf(DocxSaveUncertainException.class);
    assertThat(thrown.getCause()).isSameAs(notApplied);
    assertCauseChainContains(thrown, denied);
    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    assertDirectoryContainsOnly(dir, target.getFileName().toString());
  }

  @Test
  void genericMoveIOExceptionWithoutSignalIsReportedAsUncertain(@TempDir Path dir)
      throws Exception {
    Path target = writeDocx(dir.resolve("move-generic-io.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);
    IOException ambiguous = new IOException("模拟文件占用/移动异常但未提供未替换证明");

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public void atomicMove(Path source, Path dest) throws IOException {
            throw ambiguous;
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops));

    assertThat(thrown).isExactlyInstanceOf(DocxSaveUncertainException.class);
    assertThat(thrown.getCause()).isSameAs(ambiguous);
    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    assertDirectoryContainsOnly(dir, target.getFileName().toString());
  }

  @Test
  void moveAppliedThenThrowsReportsUncertainAndNeverOverwritesOrDeletesTarget(@TempDir Path dir)
      throws Exception {
    Path target = writeDocx(dir.resolve("move-applied-then-throw.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);
    IOException postMoveFailure = new IOException("模拟原子移动已生效后抛出异常");
    Document doc = newDoc(NEW_TEXT);

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public void atomicMove(Path source, Path dest) throws IOException {
            Files.move(
                source, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            throw postMoveFailure;
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(doc, target, ops));
    doc.close();

    assertThat(thrown).isExactlyInstanceOf(DocxSaveUncertainException.class);
    assertThat(thrown.getCause()).isSameAs(postMoveFailure);
    assertThat(Files.exists(target)).isTrue();
    assertThat(Files.readAllBytes(target)).isNotEqualTo(oldBytes);
    try (Document reopened = Docx.open(target)) {
      assertThat(reopened.paragraph(0).text()).isEqualTo(NEW_TEXT);
    }
    assertDirectoryContainsOnly(dir, target.getFileName().toString());
  }

  @Test
  void cleanupFailureIsSuppressedOnPlainIOExceptionAndDoesNotReplaceIt(@TempDir Path dir)
      throws Exception {
    Path target = writeDocx(dir.resolve("cleanup-plain.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);
    IOException writeFailure = new IOException("模拟写入失败");
    IOException cleanupFailure = new IOException("模拟清理暂存文件失败");

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public OutputStream openOutputStream(Path temp) throws IOException {
            return partialFailingStream(super.openOutputStream(temp), 64, writeFailure);
          }

          @Override
          public void deleteIfExists(Path temp) throws IOException {
            assertThat(temp).isNotEqualTo(target.toAbsolutePath());
            throw cleanupFailure;
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops));

    assertThat(thrown)
        .isInstanceOf(DocxIOException.class)
        .isNotInstanceOf(DocxSaveUncertainException.class);
    assertCauseChainContains(thrown, writeFailure);
    assertThat(thrown.getSuppressed()).containsExactly(cleanupFailure);
    assertThat(thrown.getMessage()).contains(".tmp");
    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    assertLeftoverTempFileExists(dir, target);
  }

  @Test
  void cleanupFailureNeverWrapsUncertainExceptionIntoPlainIOException(@TempDir Path dir)
      throws Exception {
    Path target = writeDocx(dir.resolve("cleanup-uncertain.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);
    IOException moveFailure = new IOException("模拟移动结果未知");
    IOException cleanupFailure = new IOException("模拟移动失败后清理也失败");

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public void atomicMove(Path source, Path dest) throws IOException {
            throw moveFailure;
          }

          @Override
          public void deleteIfExists(Path temp) throws IOException {
            assertThat(temp).isNotEqualTo(target.toAbsolutePath());
            throw cleanupFailure;
          }
        };

    Throwable thrown = catchThrowable(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops));

    assertThat(thrown).isExactlyInstanceOf(DocxSaveUncertainException.class);
    assertThat(thrown.getCause()).isSameAs(moveFailure);
    assertThat(thrown.getSuppressed()).containsExactly(cleanupFailure);
    assertThat(thrown.getMessage()).contains(".tmp");
    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    assertLeftoverTempFileExists(dir, target);
  }

  @Test
  void nonPosixEnvironmentSkipsPermissionCopyAndPreservesWritableCheck(@TempDir Path dir)
      throws Exception {
    Path target = writeDocx(dir.resolve("non-posix.docx"), OLD_TEXT);

    AtomicPathSave.Operations skipPosix =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public boolean supportsPosix(Path path) {
            return false;
          }
        };
    AtomicPathSave.save(newDoc(NEW_TEXT), target, skipPosix);
    assertThat(readFirstParagraph(target)).isEqualTo(NEW_TEXT);

    // 非 POSIX 环境依赖 Files.isWritable：不可写目标明确拒绝
    Path readOnlyTarget = writeDocx(dir.resolve("non-posix-ro.docx"), OLD_TEXT);
    byte[] readOnlyBytes = Files.readAllBytes(readOnlyTarget);
    AtomicPathSave.Operations nonPosixReadOnly =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public boolean supportsPosix(Path path) {
            return false;
          }

          @Override
          public boolean isWritable(Path path) {
            return !path.equals(readOnlyTarget.toAbsolutePath());
          }
        };
    assertThatThrownBy(
            () -> AtomicPathSave.save(newDoc(NEW_TEXT), readOnlyTarget, nonPosixReadOnly))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(Files.readAllBytes(readOnlyTarget)).isEqualTo(readOnlyBytes);
  }

  @Test
  void nonRegularFileTargetIsRejectedBeforeTempCreation(@TempDir Path dir) throws Exception {
    Path target = writeDocx(dir.resolve("special-target.docx"), OLD_TEXT);
    byte[] oldBytes = Files.readAllBytes(target);

    AtomicPathSave.Operations ops =
        new AtomicPathSave.DefaultOperations() {
          @Override
          public boolean isRegularFile(Path path) {
            return false;
          }
        };

    assertThatThrownBy(() -> AtomicPathSave.save(newDoc(NEW_TEXT), target, ops))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("普通文件");
    assertThat(Files.readAllBytes(target)).isEqualTo(oldBytes);
    assertDirectoryContainsOnly(dir, target.getFileName().toString());
  }

  private static Document newDoc(String text) {
    Document doc = Docx.create();
    doc.addParagraph(text);
    return doc;
  }

  private static Path writeDocx(Path path, String text) throws IOException {
    Document doc = newDoc(text);
    try {
      doc.save(path);
    } finally {
      doc.close();
    }
    return path;
  }

  private static String readFirstParagraph(Path path) throws Exception {
    try (Document opened = Docx.open(path)) {
      return opened.paragraph(0).text();
    }
  }

  private static void assertLeftoverTempFileExists(Path dir, Path target) throws IOException {
    try (Stream<Path> stream = Files.list(dir)) {
      List<String> others =
          stream
              .map(p -> p.getFileName().toString())
              .filter(n -> !n.equals(target.getFileName().toString()))
              .collect(Collectors.toList());
      assertThat(others).hasSize(1);
      assertThat(others.get(0))
          .startsWith(target.getFileName().toString() + ".part")
          .endsWith(".tmp");
      assertThat(Files.exists(dir.resolve(others.get(0)))).isTrue();
    }
  }

  private static void assertDirectoryContainsOnly(Path dir, String... expectedNames)
      throws IOException {
    try (Stream<Path> stream = Files.list(dir)) {
      List<String> actual =
          stream.map(p -> p.getFileName().toString()).collect(Collectors.toList());
      assertThat(actual).containsExactlyInAnyOrder(expectedNames);
    }
  }

  private static void assertCauseChainContains(Throwable thrown, Throwable expected) {
    Throwable current = thrown;
    while (current != null) {
      if (current == expected) {
        return;
      }
      current = current.getCause();
    }
    throw new AssertionError("异常因果链中未找到预期原始异常: " + expected, thrown);
  }

  private static OutputStream partialFailingStream(
      OutputStream delegate, int allowedBytes, IOException failure) {
    return new OutputStream() {
      private int written = 0;

      @Override
      public void write(int b) throws IOException {
        if (written >= allowedBytes) {
          throw failure;
        }
        delegate.write(b);
        written++;
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        if (len == 0) {
          return;
        }
        int remaining = allowedBytes - written;
        if (remaining <= 0) {
          throw failure;
        }
        int n = Math.min(len, remaining);
        delegate.write(b, off, n);
        written += n;
        if (n < len) {
          throw failure;
        }
      }

      @Override
      public void flush() throws IOException {
        delegate.flush();
      }

      @Override
      public void close() throws IOException {
        delegate.close();
      }
    };
  }
}
