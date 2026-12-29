package io.github.nondirectional.docx.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.toolkit.DocxToolkit;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证文档切换与聊天临界区的互斥边界、取消免锁可达性，以及 {@link AgentBridge#clearMemory()} 的句柄生命周期。
 *
 * <p>所有时序同步均使用 {@link CountDownLatch} + 超时断言，不使用裸 {@code Thread.sleep} 猜测。
 */
class DocumentSwitchConcurrencyTest {

  @Test
  void switchBlocksOnDocumentMutexWhileCancelNeverWaitsForLock(@TempDir Path temp)
      throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("初稿");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    AgentBridge bridge = new AgentBridge(toolkit, file);
    DocSession session = new DocSession(file, "旧.docx");
    String initialKey = session.currentKey();
    String oldDocId = bridge.currentDocId();
    assertNotNull(toolkit.session.getDocument(oldDocId));

    CountDownLatch chatHoldingLock = new CountDownLatch(1);
    CountDownLatch releaseChat = new CountDownLatch(1);
    CountDownLatch switchAttempting = new CountDownLatch(1);
    CountDownLatch switchEnteredMutex = new CountDownLatch(1);
    CountDownLatch switchFinished = new CountDownLatch(1);
    AtomicReference<Throwable> threadFailure = new AtomicReference<>();

    Thread chatThread =
        new Thread(
            () -> {
              try {
                bridge.runWithDocumentMutex(
                    () -> {
                      chatHoldingLock.countDown();
                      awaitUninterruptibly(releaseChat);
                    });
              } catch (Throwable t) {
                threadFailure.compareAndSet(null, t);
              }
            },
            "test-chat-mutex-holder");
    chatThread.setDaemon(true);

    Thread switchThread =
        new Thread(
            () -> {
              try {
                switchAttempting.countDown();
                bridge.runWithDocumentMutex(
                    () -> {
                      switchEnteredMutex.countDown();
                      try {
                        session.replaceWith(docxBytes(temp, "上传后的正文"), "新.docx");
                        bridge.clearMemory();
                        session.bumpKeySafely();
                      } catch (IOException e) {
                        throw new UncheckedIOException(e);
                      }
                    });
              } catch (Throwable t) {
                threadFailure.compareAndSet(null, t);
              } finally {
                switchFinished.countDown();
              }
            },
            "test-doc-switch");
    switchThread.setDaemon(true);

    chatThread.start();
    assertTrue(chatHoldingLock.await(5, TimeUnit.SECONDS), "聊天模拟任务应已进入互斥锁");

    switchThread.start();
    assertTrue(switchAttempting.await(5, TimeUnit.SECONDS));
    assertFalse(switchEnteredMutex.await(300, TimeUnit.MILLISECONDS), "持锁长任务未结束时，另一个线程的切换不得进入互斥区");

    // 取消绝不获取文档互斥锁：放到独立线程 + 超时 Future 中执行，若误加锁测试将因超时失败而非挂死
    ExecutorService cancelExecutor = Executors.newSingleThreadExecutor();
    try {
      Future<?> cancelFuture = cancelExecutor.submit(bridge::cancel);
      cancelFuture.get(1, TimeUnit.SECONDS);
    } finally {
      cancelExecutor.shutdownNow();
    }
    assertEquals(1L, switchEnteredMutex.getCount(), "取消完成后长任务仍持锁时，切换依然必须阻塞在互斥锁外");

    releaseChat.countDown();
    assertTrue(switchFinished.await(5, TimeUnit.SECONDS), "释放锁后切换操作应在超时内完成");
    chatThread.join(5000);
    switchThread.join(5000);
    assertFalse(chatThread.isAlive());
    assertFalse(switchThread.isAlive());
    assertNull(threadFailure.get(), "工作线程异常: " + threadFailure.get());

    // 切换完成后：旧句柄被关闭移除、新句柄有效、磁盘/key/文件名一致
    assertEquals(0L, switchEnteredMutex.getCount());
    assertNull(toolkit.session.getDocument(oldDocId), "旧句柄必须从会话移除并关闭，不再泄漏");
    String newDocId = bridge.currentDocId();
    assertNotNull(newDocId);
    assertNotEquals(oldDocId, newDocId);
    assertNotNull(toolkit.session.getDocument(newDocId), "切换后必须使用全新有效句柄");
    assertEquals("新.docx", session.filename());
    assertNotEquals(initialKey, session.currentKey());
    try (Document reopened = Docx.open(file)) {
      assertEquals("上传后的正文", reopened.paragraph(0).text());
    }
    assertEquals("上传后的正文", toolkit.session.getDocument(newDocId).paragraph(0).text());
  }

  @Test
  void clearMemoryClosesOldHandleAndReloadsFromDisk(@TempDir Path temp) throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("磁盘原文");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    AgentBridge bridge = new AgentBridge(toolkit, file);
    String oldDocId = bridge.currentDocId();

    // 内存内写入但未落盘
    toolkit.body.insertParagraph(
        oldDocId,
        java.util.List.of(java.util.Map.of("body_index", 1, "text", "未落盘内存改动")),
        "stop",
        null);

    bridge.clearMemory();

    String newDocId = bridge.currentDocId();
    assertNotNull(newDocId);
    assertNotEquals(oldDocId, newDocId);
    assertNull(toolkit.session.getDocument(oldDocId), "clearMemory 必须关闭并移除旧 docId");
    assertNotNull(toolkit.session.getDocument(newDocId));
    assertEquals("磁盘原文", toolkit.session.getDocument(newDocId).paragraph(0).text());
    assertEquals(1, toolkit.session.getDocument(newDocId).paragraphs().size(), "未落盘内存改动应被丢弃");

    // 再次 clearMemory 幂等可用，继续换到下一个有效句柄
    bridge.clearMemory();
    assertNull(toolkit.session.getDocument(newDocId));
    assertNotNull(toolkit.session.getDocument(bridge.currentDocId()));
  }

  @Test
  void clearMemoryOpenFailureLeavesDocIdNullAndClosesOldHandle(@TempDir Path temp)
      throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("正文");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    AgentBridge bridge = new AgentBridge(toolkit, file);
    String oldDocId = bridge.currentDocId();

    Files.delete(file);
    assertThrows(RuntimeException.class, bridge::clearMemory);

    assertNull(bridge.currentDocId(), "打开新句柄失败时不得残留旧 docId");
    assertNull(toolkit.session.getDocument(oldDocId), "旧句柄在重开前已关闭移除，不会成为泄漏句柄");
    assertNotNull(bridge.documentTools());
  }

  @Test
  void demoServerMutexIsSameObjectUsedByBridge() {
    Object mutex = DemoServer.documentMutex();
    assertNotNull(mutex);
    AtomicReference<Object> acquired = new AtomicReference<>();
    new AgentBridge(null, "ignored.docx").runWithDocumentMutex(() -> acquired.set(mutex));
    assertEquals(mutex, acquired.get());
  }

  @Test
  void cancelArrivingDuringTurnStartHandleReopenIsNotSwallowedBySecondReset(@TempDir Path temp)
      throws Exception {
    Path file = temp.resolve("current.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph("初稿");
      doc.save(file);
    }
    DocxToolkit toolkit = new DocxToolkit();
    ExecutorService executor = Executors.newSingleThreadExecutor();
    CountDownLatch hookEntered = new CountDownLatch(1);
    CountDownLatch cancelDelivered = new CountDownLatch(1);
    String reopenedDocId = null;
    try {
      AgentBridge bridge = new AgentBridge(toolkit, file);
      toolkit.session.closeDocx(bridge.currentDocId());
      // 用门闩精确投递取消到「runStream 首次清零之后、句柄重开 IO 与 beginTurn 之前」窗口，不用裸 sleep。
      bridge.beforeEnsureOpenHook =
          () -> {
            hookEntered.countDown();
            awaitUninterruptibly(cancelDelivered);
          };
      DocSession docSession = new DocSession(file, "当前.docx");
      Future<?> future = executor.submit(() -> bridge.runStream("重开窗口内请求取消", null, docSession));
      assertTrue(hookEntered.await(3, TimeUnit.SECONDS), "runStream 应进入轮首句柄准备钩子");
      bridge.cancel();
      cancelDelivered.countDown();
      future.get(5, TimeUnit.SECONDS);
      reopenedDocId = bridge.currentDocId();

      assertTrue(
          bridge
              .beforeToolCall(
                  new com.non.chain.agent.ToolCallContext("tc-p3", "edit_document", "{}", null))
              .blocked(),
          "句柄重开窗口内收到的取消不得被 beginTurn 二次清零吞掉（取消后写工具必须仍被拦截）");
    } finally {
      cancelDelivered.countDown();
      executor.shutdownNow();
      if (reopenedDocId != null && toolkit.session.getDocument(reopenedDocId) != null) {
        toolkit.session.closeDocx(reopenedDocId);
      }
    }
  }

  private static byte[] docxBytes(Path workDir, String text) throws IOException {
    Path p = workDir.resolve("upload-fixture.docx");
    try (Document doc = Docx.create()) {
      doc.addParagraph(text);
      doc.save(p);
    }
    try {
      return Files.readAllBytes(p);
    } finally {
      Files.deleteIfExists(p);
    }
  }

  private static void awaitUninterruptibly(CountDownLatch latch) {
    boolean interrupted = false;
    while (true) {
      try {
        latch.await();
        break;
      } catch (InterruptedException e) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
