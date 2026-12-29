package io.github.nondirectional.docx.demo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 覆盖 {@link DocSession} 的安全换 key 降级与唯一暂存原子替换。 */
class DocSessionTest {

  @Test
  void bumpKeySafelyUsesSha256OnNormalPath(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    Files.writeString(file, "第一版内容", StandardCharsets.UTF_8);
    DocSession session = new DocSession(file, "a.docx");
    String key1 = session.currentKey();

    String key2 = session.bumpKeySafely();
    assertTrue(key2.startsWith("demo-v2-"), key2);
    assertTrue(key2.matches("demo-v2-[0-9a-f]{12}"), key2);
    assertNotEquals(key1, key2);
    assertEquals(key2, session.currentKey());
  }

  @Test
  void bumpKeySafelyFallsBackToUniqueSuffixWhenFileUnreadableAndRecovers(@TempDir Path temp)
      throws Exception {
    Path file = temp.resolve("current.docx");
    byte[] content = "原始字节".getBytes(StandardCharsets.UTF_8);
    Files.write(file, content);
    DocSession session = new DocSession(file, "a.docx");
    String initialKey = session.currentKey();
    String initialSuffix = initialKey.substring(initialKey.lastIndexOf('-'));

    Files.delete(file);
    String fallback1 = session.bumpKeySafely();
    assertTrue(fallback1.startsWith("demo-v"), fallback1);
    assertNotEquals(initialKey, fallback1);
    assertEquals(fallback1, session.currentKey(), "降级时也必须更新 session.currentKey，绝不沿用旧预览");

    String fallback2 = session.bumpKeySafely();
    assertTrue(fallback2.startsWith("demo-v"), fallback2);
    assertNotEquals(fallback1, fallback2, "连续降级也应生成互不相同的 key");

    // 严格 bumpKey 保留原抛异常契约
    assertThrows(UncheckedIOException.class, session::bumpKey);

    // 文件恢复后重新走内容指纹分支
    Files.write(file, content);
    String restored = session.bumpKeySafely();
    assertTrue(restored.endsWith(initialSuffix), "恢复后应重新包含相同内容指纹后缀: " + restored);
  }

  @Test
  void replaceWithAtomicallyReplacesWithoutLeftoverTempFiles(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    Files.writeString(file, "旧内容", StandardCharsets.UTF_8);
    DocSession session = new DocSession(file, "旧名.docx");
    String oldKey = session.currentKey();

    byte[] next = "新完整内容".getBytes(StandardCharsets.UTF_8);
    session.replaceWith(next, "新上传.docx");

    assertArrayEquals(next, session.readBytes());
    assertEquals("新上传.docx", session.filename());
    assertEquals(oldKey, session.currentKey(), "replaceWith 本身不应 bump key（由调用方决定）");
    assertOnlyCurrentDocxIn(temp);
  }

  @Test
  void replaceWithFailureCleansStagingAndKeepsOldFilename(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    Files.writeString(file, "旧内容", StandardCharsets.UTF_8);
    DocSession session = new DocSession(file, "原显示名.docx");
    String oldKey = session.currentKey();

    // 把目标位置换成「非空目录」，使 ATOMIC_MOVE 覆盖目标失败（真实文件系统故障，无需 mock）
    Files.delete(file);
    Files.createDirectory(file);
    Files.writeString(file.resolve("inside.txt"), "占位子文件", StandardCharsets.UTF_8);

    assertThrows(
        IOException.class,
        () -> session.replaceWith("新内容".getBytes(StandardCharsets.UTF_8), "不应生效的新名.docx"));

    assertEquals("原显示名.docx", session.filename(), "移动失败时不应更新 filename");
    assertEquals(oldKey, session.currentKey());
    assertTrue(Files.isDirectory(file));
    assertTrue(Files.exists(file.resolve("inside.txt")));
    try (Stream<Path> entries = Files.list(temp)) {
      List<Path> names = entries.collect(Collectors.toList());
      assertEquals(1, names.size(), "失败后不得残留 .part 暂存文件: " + names);
      assertEquals(file, names.get(0));
      assertFalse(Files.exists(temp.resolve("current.docx.part")), "不再使用固定名 current.docx.part");
    }
  }

  private static void assertOnlyCurrentDocxIn(Path dir) throws IOException {
    try (Stream<Path> entries = Files.list(dir)) {
      List<Path> names = entries.collect(Collectors.toList());
      assertEquals(1, names.size(), "成功后目录里只应有目标文件: " + names);
      assertEquals(dir.resolve("current.docx"), names.get(0));
    }
  }
}
