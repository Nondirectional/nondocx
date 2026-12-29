package io.github.nondirectional.docx.core.api;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.exception.DocxIOException;
import io.github.nondirectional.docx.core.api.exception.DocxSaveUncertainException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;

/**
 * Internal API — subject to change without notice.
 *
 * <p>同目录暂存、重开验证、POSIX 权限保留与单次原子替换的实现辅助类（包内私有，不扩大公开 API）。
 *
 * <p>替换契约：进入移动前的一切失败（参数、目标校验、暂存创建、写入/关闭、重开验证、权限读取/复制、明确不支持原子移动、 明确声明未替换的移动失败）均抛普通 {@link
 * DocxIOException}（或参数/目标非法时的 {@link IllegalArgumentException}）， 保证目标未被替换；进入移动调用后抛出其他异常时，
 * 无法确认目标状态，抛 {@link DocxSaveUncertainException}。
 */
final class AtomicPathSave {

  private static final Set<PosixFilePermission> WRITE_PERMISSIONS =
      EnumSet.of(
          PosixFilePermission.OWNER_WRITE,
          PosixFilePermission.GROUP_WRITE,
          PosixFilePermission.OTHERS_WRITE);

  private static final Operations DEFAULT_OPERATIONS = new DefaultOperations();

  private AtomicPathSave() {}

  /** 原子保存的可注入 IO 接缝。生产默认实现为 {@link DefaultOperations}，测试可覆写单个方法注入故障。 */
  interface Operations {

    /**
     * 判断路径是否存在（不跟随最终符号链接）。
     *
     * @param path 待检查路径
     * @return 是否存在
     */
    boolean exists(Path path);

    /**
     * 判断路径是否为目录。
     *
     * @param path 待检查路径
     * @return 是否为目录
     */
    boolean isDirectory(Path path);

    /**
     * 判断路径本身是否为符号链接。
     *
     * @param path 待检查路径
     * @return 是否为符号链接
     */
    boolean isSymbolicLink(Path path);

    /**
     * 判断路径是否为普通文件（不跟随最终符号链接）。
     *
     * @param path 待检查路径
     * @return 是否为普通文件
     */
    boolean isRegularFile(Path path);

    /**
     * 判断当前进程是否可写该路径。
     *
     * @param path 待检查路径
     * @return 是否可写
     */
    boolean isWritable(Path path);

    /**
     * 判断文件系统是否支持 POSIX 文件属性视图。
     *
     * @param path 用于探测的文件路径
     * @return 是否支持 POSIX 权限位
     */
    boolean supportsPosix(Path path);

    /**
     * 读取路径的 POSIX 权限位集合。
     *
     * @param path 目标路径
     * @return POSIX 权限位集合
     * @throws IOException 读取失败时抛出
     */
    Set<PosixFilePermission> getPosixPermissions(Path path) throws IOException;

    /**
     * 设置路径的 POSIX 权限位集合。
     *
     * @param path 目标路径
     * @param permissions POSIX 权限位集合
     * @throws IOException 设置失败时抛出
     */
    void setPosixPermissions(Path path, Set<PosixFilePermission> permissions) throws IOException;

    /**
     * 在父目录下创建唯一暂存文件。
     *
     * @param parent 父目录
     * @param prefix 文件名前缀
     * @param suffix 文件名后缀
     * @return 创建的暂存文件路径
     * @throws IOException 创建失败时抛出
     */
    Path createTempFile(Path parent, String prefix, String suffix) throws IOException;

    /**
     * 打开暂存文件输出流。返回的流由调用方负责关闭。
     *
     * @param temp 暂存文件路径
     * @return 输出流
     * @throws IOException 打开失败时抛出
     */
    OutputStream openOutputStream(Path temp) throws IOException;

    /**
     * 将完整文档包写入暂存输出流（不负责关闭该流）。
     *
     * @param document 待保存文档
     * @param out 暂存输出流
     * @throws IOException 写入失败时抛出原始 IO 异常
     */
    void writePackage(Document document, OutputStream out) throws IOException;

    /**
     * 重新打开并关闭暂存文档以验证基本包结构可读。
     *
     * @param temp 暂存文件路径
     * @throws IOException 读取失败时抛出
     */
    void verifyPackage(Path temp) throws IOException;

    /**
     * 以原子移动加覆盖方式将暂存文件移动到目标路径。
     *
     * <p>异常契约：未执行替换时抛 {@link MoveNotAppliedException}（或 {@link AtomicMoveNotSupportedException} /
     * 表示不支持原子移动的 {@link UnsupportedOperationException}）；除此之外的任何异常均视为移动结果无法确认。绝不先删除目标再移动。
     *
     * @param source 暂存文件路径
     * @param target 目标路径
     * @throws IOException 移动失败或不支持原子移动时抛出
     */
    void atomicMove(Path source, Path target) throws IOException;

    /**
     * 删除指定暂存路径（仅限本次创建的暂存路径，绝不传目标路径）。
     *
     * @param temp 暂存路径
     * @throws IOException 删除失败时抛出
     */
    void deleteIfExists(Path temp) throws IOException;
  }

  /** 默认基于 {@link Files} 的实现，方法均可由同包测试覆写。 */
  static class DefaultOperations implements Operations {

    @Override
    public boolean exists(Path path) {
      return Files.exists(path, LinkOption.NOFOLLOW_LINKS);
    }

    @Override
    public boolean isDirectory(Path path) {
      return Files.isDirectory(path);
    }

    @Override
    public boolean isSymbolicLink(Path path) {
      return Files.isSymbolicLink(path);
    }

    @Override
    public boolean isRegularFile(Path path) {
      return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    @Override
    public boolean isWritable(Path path) {
      return Files.isWritable(path);
    }

    @Override
    public boolean supportsPosix(Path path) {
      return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    @Override
    public Set<PosixFilePermission> getPosixPermissions(Path path) throws IOException {
      return Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
    }

    @Override
    public void setPosixPermissions(Path path, Set<PosixFilePermission> permissions)
        throws IOException {
      Files.setPosixFilePermissions(path, permissions);
    }

    @Override
    public Path createTempFile(Path parent, String prefix, String suffix) throws IOException {
      return Files.createTempFile(parent, prefix, suffix);
    }

    @Override
    public OutputStream openOutputStream(Path temp) throws IOException {
      return Files.newOutputStream(temp);
    }

    @Override
    public void writePackage(Document document, OutputStream out) throws IOException {
      document.raw().write(out);
    }

    @Override
    public void verifyPackage(Path temp) throws IOException {
      try (Document ignored = Docx.open(temp)) {
        // 仅确认基本包结构可读，随即关闭
      }
    }

    @Override
    public void atomicMove(Path source, Path target) throws IOException {
      Files.move(
          source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    public void deleteIfExists(Path temp) throws IOException {
      Files.deleteIfExists(temp);
    }
  }

  /**
   * 明确表示原子移动在替换目标前失败、目标确定未被替换的内部异常信号。
   *
   * <p>仅当实现方能保证目标未被修改（未发生替换）时才可抛出；无法保证时必须抛普通异常以走结果未知分支。
   */
  static final class MoveNotAppliedException extends IOException {

    private static final long serialVersionUID = 1L;

    MoveNotAppliedException(String message) {
      super(message);
    }

    MoveNotAppliedException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * 使用默认文件系统操作安全保存文档到目标路径。
   *
   * @param document 待保存文档
   * @param target 目标路径
   */
  static void save(Document document, Path target) {
    save(document, target, DEFAULT_OPERATIONS);
  }

  /**
   * 使用指定 IO 接缝安全保存文档到目标路径。
   *
   * @param document 待保存文档
   * @param target 目标路径
   * @param ops 可注入的文件操作接缝
   */
  static void save(Document document, Path target, Operations ops) {
    if (document == null) {
      throw new IllegalArgumentException("待保存文档 document 不能为 null");
    }
    if (ops == null) {
      throw new IllegalArgumentException("保存操作接缝 ops 不能为 null");
    }
    if (target == null) {
      throw new IllegalArgumentException("保存目标路径 target 不能为 null");
    }

    Path abs = target.toAbsolutePath();
    Path parent = abs.getParent();
    if (parent == null || !ops.isDirectory(parent)) {
      throw new IllegalArgumentException("保存目标父目录不存在或不是目录（本方法不创建父目录）: " + abs);
    }
    if (ops.isSymbolicLink(abs)) {
      throw new IllegalArgumentException("保存目标不能是符号链接: " + abs);
    }

    boolean targetExists = ops.exists(abs);
    Set<PosixFilePermission> originalPermissions = null;
    if (targetExists) {
      if (!ops.isRegularFile(abs)) {
        throw new IllegalArgumentException("保存目标不是普通文件（拒绝目录或特殊文件）: " + abs);
      }
      if (!ops.isWritable(abs)) {
        throw new IllegalArgumentException("保存目标文件不可写（只读或权限不足）: " + abs);
      }
      if (ops.supportsPosix(abs)) {
        originalPermissions = readPermissions(ops, abs);
        Set<PosixFilePermission> writeBits = EnumSet.copyOf(originalPermissions);
        writeBits.retainAll(WRITE_PERMISSIONS);
        if (writeBits.isEmpty()) {
          throw new IllegalArgumentException("保存目标是只读文件（无任何 POSIX 写权限位）: " + abs);
        }
      }
    } else if (!ops.isWritable(parent)) {
      throw new IllegalArgumentException("保存目标父目录不可写: " + parent);
    }

    Path temp = null;
    boolean moved = false;
    RuntimeException failure = null;
    try {
      temp = ops.createTempFile(parent, abs.getFileName().toString() + ".part", ".tmp");
      TrackingOutputStream trackingOut = null;
      try {
        trackingOut = new TrackingOutputStream(ops.openOutputStream(temp));
        try (OutputStream out = trackingOut) {
          ops.writePackage(document, out);
        }
        if (trackingOut.firstFailure != null) {
          // POI 的 ZipContentTypeManager 可能吞掉流写入异常只打日志，必须显式检查并补抛
          throw trackingOut.firstFailure;
        }
      } catch (IOException | RuntimeException e) {
        Throwable cause = e;
        if (trackingOut != null
            && trackingOut.firstFailure != null
            && trackingOut.firstFailure != e) {
          // POI 可能把流异常包装成丢失原始 cause 的异常，这里优先保留首次捕获的原始流异常
          trackingOut.firstFailure.addSuppressed(e);
          cause = trackingOut.firstFailure;
        }
        throw new DocxIOException(writeFailureMessage(abs, temp, "写入或关闭暂存文档失败"), cause);
      }

      try {
        ops.verifyPackage(temp);
      } catch (IOException | RuntimeException e) {
        throw new DocxIOException(writeFailureMessage(abs, temp, "暂存文档重开验证失败"), e);
      }

      if (originalPermissions != null) {
        try {
          ops.setPosixPermissions(temp, originalPermissions);
        } catch (IOException | RuntimeException e) {
          throw new DocxIOException(writeFailureMessage(abs, temp, "复制原目标 POSIX 权限位到暂存文件失败"), e);
        }
      }

      try {
        ops.atomicMove(temp, abs);
        moved = true;
      } catch (AtomicMoveNotSupportedException | UnsupportedOperationException e) {
        throw new DocxIOException(writeFailureMessage(abs, temp, "文件系统不支持原子替换，未修改原文件"), e);
      } catch (MoveNotAppliedException e) {
        throw new DocxIOException(writeFailureMessage(abs, temp, "原子替换在替换前失败，原文件未修改"), e);
      } catch (IOException | RuntimeException e) {
        throw new DocxSaveUncertainException(
            writeFailureMessage(abs, temp, "原子移动结果无法确认，请核对磁盘目标文件实际内容，切勿假定已回滚"), e);
      }
    } catch (RuntimeException e) {
      failure = e;
      throw e;
    } catch (IOException e) {
      DocxIOException wrapped =
          new DocxIOException(writeFailureMessage(abs, temp, "创建或访问暂存文件失败，原文件未修改"), e);
      failure = wrapped;
      throw wrapped;
    } finally {
      // 移动成功后绝不清理或触碰目标/暂存；未移动时只清理本次创建的暂存路径
      if (!moved && temp != null) {
        try {
          ops.deleteIfExists(temp);
        } catch (IOException | RuntimeException cleanupEx) {
          if (failure != null) {
            // 保留主异常类型（尤其不能把 DocxSaveUncertainException 包成普通 DocxIOException），附清理异常
            failure.addSuppressed(cleanupEx);
          } else {
            throw new DocxIOException("未移动但清理暂存文件失败: " + temp, cleanupEx);
          }
        }
      }
    }
  }

  /** 记录底层流首次抛出的 IO 异常，防止上游库内部捕获后丢失原始 cause 或静默继续。 */
  private static final class TrackingOutputStream extends OutputStream {
    private final OutputStream delegate;
    private IOException firstFailure;

    TrackingOutputStream(OutputStream delegate) {
      this.delegate = delegate;
    }

    @Override
    public void write(int b) throws IOException {
      try {
        delegate.write(b);
      } catch (IOException e) {
        recordFailure(e);
        throw e;
      }
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      try {
        delegate.write(b, off, len);
      } catch (IOException e) {
        recordFailure(e);
        throw e;
      }
    }

    @Override
    public void flush() throws IOException {
      try {
        delegate.flush();
      } catch (IOException e) {
        recordFailure(e);
        throw e;
      }
    }

    @Override
    public void close() throws IOException {
      try {
        delegate.close();
      } catch (IOException e) {
        recordFailure(e);
        throw e;
      }
    }

    private void recordFailure(IOException e) {
      if (firstFailure == null) {
        firstFailure = e;
      }
    }
  }

  private static Set<PosixFilePermission> readPermissions(Operations ops, Path abs) {
    try {
      Set<PosixFilePermission> permissions = ops.getPosixPermissions(abs);
      if (permissions == null) {
        throw new IOException("权限位读取返回 null");
      }
      EnumSet<PosixFilePermission> copy = EnumSet.noneOf(PosixFilePermission.class);
      copy.addAll(permissions);
      return copy;
    } catch (IOException | RuntimeException e) {
      throw new DocxIOException("读取原目标 POSIX 权限位失败，未执行替换: " + abs, e);
    }
  }

  private static String writeFailureMessage(Path abs, Path temp, String reason) {
    return reason + "（目标: " + abs + "，暂存文件: " + temp + "）";
  }
}
