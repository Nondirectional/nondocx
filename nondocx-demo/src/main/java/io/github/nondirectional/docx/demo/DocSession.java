package io.github.nondirectional.docx.demo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * demo 的单文档会话状态:跟踪当前磁盘 docx + OnlyOffice 缓存 key + 文档显示名。
 *
 * <p><b>它管什么 / 不管什么。</b> 本类串起三个独立的「文档状态」概念:
 *
 * <ul>
 *   <li><b>磁盘文件</b>{@code current.docx} —— OnlyOffice 拉取的物理文件,也是 Agent {@code open_docx} 的路径。
 *       本类持有它的 {@link Path}。
 *   <li><b>OnlyOffice 缓存 key</b> —— OO 按 key 缓存转换结果;换 key = 强制 OO 重新拉文件。 本类用「自增版本 + 文件内容指纹」 管理。
 *   <li><b>文档显示名</b> —— 样例叫「nondocx 样例.docx」,上传时记录用户文件名。前端展示用。
 * </ul>
 *
 * <p>本类<b>不</b>持有 POI 活文档({@code Document})—— 那是 {@code DocxToolkit.sessions} map 的事,Agent 在对话里 自己
 * {@code open_docx}。这里只管「磁盘上现在摆着哪个文件、OO 该用哪个 key」。
 *
 * <p><b>刷新机制核心:换 key。</b> OnlyOffice 不能直接 reload 同一实例。每次文档改动(Agent 编辑后的代码强制保存或用户上传),后端调 {@link
 * #bumpKey()} 让 key 变成「新版本 + 当前落盘内容指纹」,前端收到新 key 后 {@code destroyEditor()} + {@code new
 * DocsAPI.DocEditor(新key)},OO 因 key 变化而重新拉文件、重新转换。详见 design.md §3。
 *
 * <p><b>原子写。</b> {@link #replaceWith(byte[], String)} 用同目录唯一暂存文件 + {@code Files.move(ATOMIC_MOVE)}
 * 替换磁盘文件，避免 OnlyOffice 在文件写到一半时拉取到损坏 docx。聊天保存走 {@code SessionTools.saveAtomically}
 * （同样采用同目录暂存、重开验证与原子移动），不再直接覆盖写目标文件。
 *
 * <p><b>线程模型。</b> key 版本用 {@link AtomicInteger} 保证自增原子;{@link #replaceWith(byte[], String)}
 * 的文件替换本身原子。 但「换文件 + 重开句柄 + bump key」这一组操作<b>不是</b>原子的——由路由层统一放在 {@code DemoServer.documentMutex()}
 * 临界区内执行。
 */
final class DocSession {

  private static final Logger log = LoggerFactory.getLogger(DocSession.class);

  /** 当前磁盘 docx 路径(给 OnlyOffice 拉 + 给 Agent open)。 */
  private final Path currentFile;

  /** OnlyOffice 缓存版本号,从 1 开始单调递增。每次文档改动 bump 一次。 */
  private final AtomicInteger keyVersion = new AtomicInteger(1);

  /** 当前 OnlyOffice key,形如 {@code demo-v3-a1b2c3d4e5f6}。 */
  private volatile String currentKey;

  /** 当前文档显示名(样例或上传文件名)。 */
  private String filename;

  /**
   * @param currentFile 工作目录下的 current.docx 路径(由 SampleDocSeeder 落地)
   */
  DocSession(Path currentFile, String filename) throws IOException {
    this.currentFile = currentFile;
    this.filename = filename;
    this.currentKey = buildKey(keyVersion.get());
  }

  /** 当前磁盘 docx 的 OnlyOffice key,形如 {@code "demo-v3-a1b2c3d4e5f6"}。 */
  String currentKey() {
    return currentKey;
  }

  /** 版本号自增并重新读取已落盘文件内容指纹,返回新 key。每次文档改动(保存/上传/重置)调用。 */
  String bumpKey() {
    int nextVersion = keyVersion.incrementAndGet();
    try {
      currentKey = buildKey(nextVersion);
      return currentKey;
    } catch (IOException e) {
      throw new UncheckedIOException("生成 OnlyOffice key 失败:" + currentFile, e);
    }
  }

  /**
   * 版本号自增并安全生成新 key：优先用当前文件 SHA-256 前 12 位，指纹读取失败（如瞬时 IO 异常）时降级为唯一随机后缀。
   *
   * <p>无论是否读到指纹都会发布一个与旧值不同的新 key（{@code demo-v<版本>-<后缀>}），绝不因指纹失败抛出而沿用旧预览。
   *
   * @return 更新后的 {@code currentKey}
   */
  String bumpKeySafely() {
    int nextVersion = keyVersion.incrementAndGet();
    try {
      currentKey = buildKey(nextVersion);
    } catch (IOException e) {
      String uniqueSuffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
      currentKey = "demo-v" + nextVersion + "-" + uniqueSuffix;
      log.warn("读取文档指纹失败，使用随机后缀生成新预览 key (version={}): {}", nextVersion, currentKey, e);
    }
    return currentKey;
  }

  /** 当前磁盘文件路径(给 /api/doc/file 读取、给 Agent open_docx)。 */
  Path currentFile() {
    return currentFile;
  }

  /** 当前文档显示名。 */
  String filename() {
    return filename;
  }

  /** 读取当前 docx 的字节(给 /api/doc/file 返回给 OnlyOffice)。 */
  byte[] readBytes() throws IOException {
    return Files.readAllBytes(currentFile);
  }

  /**
   * 用给定字节原子替换磁盘文档,并记录新文件名。<b>不</b> bump key(由调用方决定何时 bump,通常紧跟)。
   *
   * <p>原子替换:在目标同目录用 {@link Files#createTempFile} 创建唯一暂存文件写完整字节，再 {@code Files.move(ATOMIC_MOVE,
   * REPLACE_EXISTING)} 覆盖。移动失败时尽力删除暂存文件，不留半截 {@code current.docx} 或固定名残留；只有移动成功才更新显示名。
   *
   * @param bytes 新文档字节(用户上传的 docx)
   * @param filename 新文档显示名
   * @throws IOException 写入或原子移动失败（原目标保持不变）
   */
  void replaceWith(byte[] bytes, String filename) throws IOException {
    Path target = currentFile.toAbsolutePath();
    Path parent = target.getParent();
    if (parent == null) {
      throw new IOException("无法确定文档所在目录: " + target);
    }
    Files.createDirectories(parent);
    Path tmp = Files.createTempFile(parent, currentFile.getFileName().toString() + ".", ".part");
    boolean moved = false;
    try {
      Files.write(tmp, bytes);
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      moved = true;
    } finally {
      if (!moved) {
        try {
          Files.deleteIfExists(tmp);
        } catch (IOException cleanupError) {
          log.warn("清理文档替换暂存文件失败: {}", tmp, cleanupError);
        }
      }
    }
    this.filename = filename;
  }

  private String buildKey(int version) throws IOException {
    byte[] bytes = readBytes();
    return "demo-v" + version + "-" + shortSha256(bytes);
  }

  private static String shortSha256(byte[] bytes) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
      StringBuilder sb = new StringBuilder(12);
      for (int i = 0; i < 6; i++) {
        sb.append(String.format("%02x", digest[i]));
      }
      return sb.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("当前 JDK 不支持 SHA-256", e);
    }
  }
}
