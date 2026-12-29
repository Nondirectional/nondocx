package io.github.nondirectional.docx.core.api.comment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP;

/**
 * 批注(comments)创作侧的验收测试。
 *
 * <p>覆盖单条整段范围批注的显式创作:{@link Paragraph#addComment}。验证创作出的批注能被 {@link Comments#list()} 读回、round-trip
 * 结构完整、参数校验、id 自增、空段边界,以及不污染普通写 API。
 *
 * <p>测试用 XmlBeans 手搓 fixture(确定性、不依赖 Word) + nondocx {@link Docx#open} round-trip,覆盖 prd
 * AC1–AC3、AC5。AC4(Word/WPS 人工验收)留作 review gate 的人工项。
 */
class CommentsAuthoringTest {

  // ---------- AC1 + AC2: 创作后返回 Comment,list() 能读回 ----------

  @Test
  void addCommentReturnsCreatedCommentAndListReadsItBack(@TempDir Path tmp) throws Exception {
    Path file = writeDocxWithContent(tmp, "段A内容", "段B内容");
    try (Document doc = Docx.open(file)) {
      Comment created = doc.paragraph(0).addComment("审阅者甲", "这段需要补充背景");

      // AC1: 返回的 Comment 元数据正确
      assertThat(created.author()).isEqualTo("审阅者甲");
      assertThat(created.text()).isEqualTo("这段需要补充背景");
      assertThat(created.id()).isNotEmpty();

      // AC2: doc.comments().list() 能读回该批注
      List<Comment> list = doc.comments().list();
      assertThat(list).hasSize(1);
      assertThat(list.get(0).author()).isEqualTo("审阅者甲");
      assertThat(list.get(0).text()).isEqualTo("这段需要补充背景");
    }
  }

  // ---------- AC3: round-trip 结构完整 + 可读 ----------

  @Test
  void roundTripPreservesCommentAndStructure(@TempDir Path tmp) throws Exception {
    Path file = writeDocxWithContent(tmp, "已有文本A", "已有文本B");
    try (Document doc = Docx.open(file)) {
      doc.paragraph(0).addComment("non", "round-trip 测试批注");
      doc.save(file.resolveSibling("round-trip-out.docx"));
    }

    Path out = file.resolveSibling("round-trip-out.docx");
    try (Document doc = Docx.open(out)) {
      // AC3: reopen 后 list() 仍读到,author/text 正确
      List<Comment> list = doc.comments().list();
      assertThat(list).hasSize(1);
      Comment c = list.get(0);
      assertThat(c.author()).isEqualTo("non");
      assertThat(c.text()).isEqualTo("round-trip 测试批注");
    }

    // 结构断言:document.xml 里 commentRangeStart 在段首、commentRangeEnd 在 run 之后、引用 run 段末
    try (XWPFDocument poi = new XWPFDocument(Files.newInputStream(out))) {
      XWPFParagraph p = poi.getParagraphs().get(0);
      List<String> childLocals = childLocalNames(p.getCTP());
      // paragraph(0) 只含"已有文本A"一个 run;期望: start, r(已有文本A), end, r(引用)
      assertThat(childLocals).containsExactly("commentRangeStart", "r", "commentRangeEnd", "r");
      // 锚点 id 一致
      assertThat(p.getCTP().getCommentRangeStartArray(0).getId())
          .isEqualTo(p.getCTP().getCommentRangeEndArray(0).getId());
    }
  }

  // ---------- AC5: 参数校验 ----------

  @Test
  void addCommentRejectsNullOrBlankAuthor(@TempDir Path tmp) throws Exception {
    Path file = writeDocxWithContent(tmp, "内容");
    try (Document doc = Docx.open(file)) {
      assertThatThrownBy(() -> doc.paragraph(0).addComment(null, "批注"))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> doc.paragraph(0).addComment("   ", "批注"))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> doc.paragraph(0).addComment("", "批注"))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void addCommentRejectsNullText(@TempDir Path tmp) throws Exception {
    Path file = writeDocxWithContent(tmp, "内容");
    try (Document doc = Docx.open(file)) {
      assertThatThrownBy(() -> doc.paragraph(0).addComment("作者", null))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  // ---------- 3.4: 多条批注 id 自增 ----------

  @Test
  void multipleCommentsGetIncrementingIds(@TempDir Path tmp) throws Exception {
    Path file = writeDocxWithContent(tmp, "段A", "段B");
    try (Document doc = Docx.open(file)) {
      Comment first = doc.paragraph(0).addComment("甲", "第一条");
      Comment second = doc.paragraph(1).addComment("乙", "第二条");

      long firstId = Long.parseLong(first.id());
      long secondId = Long.parseLong(second.id());
      assertThat(secondId).isEqualTo(firstId + 1);
    }
  }

  // ---------- 3.5: 空段批注边界 ----------

  @Test
  void addCommentOnEmptyParagraph(@TempDir Path tmp) throws Exception {
    // 构造一个无 run 的空段
    Path file = tmp.resolve("empty-para.docx");
    try (XWPFDocument poi = new XWPFDocument();
        java.io.OutputStream out = Files.newOutputStream(file)) {
      poi.createParagraph(); // 空段,无任何 run
      poi.write(out);
    }
    Path out = file.resolveSibling("empty-para-out.docx");
    try (Document doc = Docx.open(file)) {
      Comment created = doc.paragraph(0).addComment("non", "空段批注");
      assertThat(created.text()).isEqualTo("空段批注");

      List<Comment> list = doc.comments().list();
      assertThat(list).hasSize(1);
      doc.save(out);
    }
    // round-trip 结构断言:空段无子,toFirstChild 返 false 不 move,start 已在首位
    try (XWPFDocument poi = new XWPFDocument(Files.newInputStream(out))) {
      XWPFParagraph p = poi.getParagraphs().get(0);
      List<String> locals = childLocalNames(p.getCTP());
      assertThat(locals).containsExactly("commentRangeStart", "commentRangeEnd", "r");
    }
  }

  // ---------- 3.6: 不污染普通写 API ----------

  @Test
  void addCommentDoesNotPolluteRunsView(@TempDir Path tmp) throws Exception {
    Path file = writeDocxWithContent(tmp, "原有文本");
    try (Document doc = Docx.open(file)) {
      doc.paragraph(0).addComment("non", "批注");
      // addComment 不改变 paragraph.runs() —— 批注锚点/引用 run 不进入普通 runs 视图
      // 原有 1 个文本 run 仍是 1 个
      assertThat(doc.paragraph(0).runs()).hasSize(1);
    }
  }

  // ---------- Paragraph.comments(): comment→paragraph 映射 ----------

  @Test
  void paragraphCommentsEmptyWhenDocumentHasNoComments(@TempDir Path tmp) throws Exception {
    Path file = writeDocxWithContent(tmp, "内容");
    try (Document doc = Docx.open(file)) {
      assertThat(doc.paragraph(0).comments()).isEmpty();
    }
  }

  @Test
  void paragraphCommentsReturnsOnlyCommentsAnchoredInThisParagraph(@TempDir Path tmp)
      throws Exception {
    Path file = writeDocxWithContent(tmp, "段A", "段B");
    try (Document doc = Docx.open(file)) {
      doc.paragraph(0).addComment("甲", "第一段的问题");
      doc.paragraph(0).addComment("乙", "补充意见");
      doc.paragraph(1).addComment("丙", "第二段的问题");

      // comment→paragraph 映射:每段只看到自己的批注,按 XML 出现顺序。
      // addComment 把 commentRangeStart 插在段首,同段第二条在第一条之前 → 同段内后写的先出现(LIFO)。
      assertThat(doc.paragraph(0).comments()).hasSize(2);
      assertThat(doc.paragraph(0).comments().get(0).author()).isEqualTo("乙");
      assertThat(doc.paragraph(0).comments().get(0).text()).isEqualTo("补充意见");
      assertThat(doc.paragraph(0).comments().get(1).author()).isEqualTo("甲");
      assertThat(doc.paragraph(0).comments().get(1).text()).isEqualTo("第一段的问题");
      assertThat(doc.paragraph(1).comments()).hasSize(1);
      assertThat(doc.paragraph(1).comments().get(0).author()).isEqualTo("丙");
      assertThat(doc.paragraph(1).comments().get(0).text()).isEqualTo("第二段的问题");
    }
  }

  @Test
  void paragraphCommentsIsLiveAcrossCreation(@TempDir Path tmp) throws Exception {
    Path file = writeDocxWithContent(tmp, "内容");
    try (Document doc = Docx.open(file)) {
      Paragraph p = doc.paragraph(0);
      assertThat(p.comments()).isEmpty();
      p.addComment("甲", "刚写的");
      // 活对象语义:创作后立即读回,无需重开文档
      assertThat(p.comments()).hasSize(1);
      assertThat(p.comments().get(0).text()).isEqualTo("刚写的");
    }
  }

  @Test
  void paragraphCommentsSurvivesRoundTrip(@TempDir Path tmp) throws Exception {
    Path file = writeDocxWithContent(tmp, "段A", "段B");
    try (Document doc = Docx.open(file)) {
      doc.paragraph(1).addComment("审查员", "这段的依据要标注");
      doc.save(file.resolveSibling("mapped-out.docx"));
    }
    try (Document doc = Docx.open(file.resolveSibling("mapped-out.docx"))) {
      assertThat(doc.paragraph(0).comments()).isEmpty();
      assertThat(doc.paragraph(1).comments()).hasSize(1);
      assertThat(doc.paragraph(1).comments().get(0).author()).isEqualTo("审查员");
      assertThat(doc.paragraph(1).comments().get(0).text()).isEqualTo("这段的依据要标注");
    }
  }

  // ---------- 首期：整段批注与普通范围替换共存 ----------

  @Test
  void replaceRangeAfterAddCommentPreservesFourIdsAndFullCoverage() throws Exception {
    byte[] bytes;
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      p.addRun("前段");
      p.addRun("文本");
      p.addRun("后缀");
      Comment c = p.addComment("批注作者", "整段批注");
      // 替换末尾（跨 run：从「文本」中的「本」到「后缀」尾）
      p.replaceRange(3, 6, "结尾");
      assertThat(p.text()).isEqualTo("前段文结尾");
      bytes = saveBytes(doc);
      assertFourIdsAndFullCoverage(c.id(), bytes);
    }
  }

  @Test
  void addCommentAfterReplaceRangePreservesFourIdsAndFullCoverage() throws Exception {
    byte[] bytes;
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      p.addRun("前段");
      p.addRun("文本后缀");
      // 先替换末尾，再添加整段批注
      p.replaceRange(4, 6, "末尾新");
      assertThat(p.text()).isEqualTo("前段文本末尾新");
      Comment c = p.addComment("批注作者", "后加批注");
      bytes = saveBytes(doc);
      assertFourIdsAndFullCoverage(c.id(), bytes);
    }
  }

  @Test
  void replaceRangeOnReopenedCommentedParagraphPreservesReferenceAndCoverage() throws Exception {
    Path tmp = Files.createTempFile("comment-replace-", ".docx");
    String commentId;
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph();
      p.addRun("甲部分");
      p.addRun("乙丙丁");
      Comment c = p.addComment("批注作者", "原有批注");
      commentId = c.id();
      doc.save(tmp);
    }
    try (Document reopened = Docx.open(tmp)) {
      Paragraph p = reopened.paragraph(0);
      // 重开后 commentReference run 已在 POI runs/iruns 缓存中
      assertThat(p.runs()).hasSize(3);
      p.replaceRange(1, 4, "中间改"); // 跨 run：覆盖「部分」+「乙」
      assertThat(p.text()).isEqualTo("甲中间改丙丁");
      Path out = tmp.resolveSibling("comment-replace-out.docx");
      reopened.save(out);
      assertFourIdsAndFullCoverage(commentId, Files.readAllBytes(out));
    } finally {
      Files.deleteIfExists(tmp);
      Files.deleteIfExists(tmp.resolveSibling("comment-replace-out.docx"));
    }
  }

  private static byte[] saveBytes(Document doc) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    doc.save(out);
    return out.toByteArray();
  }

  /** 核对 commentRangeStart、commentRangeEnd、commentReference 与 comments.xml 四处同一 ID，且范围包住全部正文。 */
  private static void assertFourIdsAndFullCoverage(String expectedId, byte[] docxBytes)
      throws Exception {
    try (Document check = Docx.open(new java.io.ByteArrayInputStream(docxBytes))) {
      CTP ctp = check.paragraph(0).raw().getCTP();
      assertThat(ctp.sizeOfCommentRangeStartArray()).isEqualTo(1);
      assertThat(ctp.sizeOfCommentRangeEndArray()).isEqualTo(1);
      assertThat(check.comments().list()).hasSize(1);
      String id = check.comments().list().get(0).id();
      assertThat(id).isEqualTo(expectedId);
      assertThat(String.valueOf(ctp.getCommentRangeStartArray(0).getId())).isEqualTo(expectedId);
      assertThat(String.valueOf(ctp.getCommentRangeEndArray(0).getId())).isEqualTo(expectedId);

      List<String> names = childLocalNames(ctp);
      assertThat(names.get(0)).isEqualTo("commentRangeStart");
      assertThat(names.get(names.size() - 2)).isEqualTo("commentRangeEnd");
      assertThat(names.get(names.size() - 1)).isEqualTo("r");

      // commentRangeStart..commentRangeEnd 之间包住全部正文 run，之后只有引用 run
      org.apache.xmlbeans.XmlCursor cur = ctp.newCursor();
      StringBuilder coveredText = new StringBuilder();
      boolean inRange = false;
      boolean sawRangeEnd = false;
      boolean seenRef = false;
      try {
        if (cur.toFirstChild()) {
          do {
            String local = cur.getName().getLocalPart();
            if ("commentRangeStart".equals(local)) {
              inRange = true;
            } else if ("commentRangeEnd".equals(local)) {
              inRange = false;
              sawRangeEnd = true;
            } else if ("r".equals(local)) {
              var ctr =
                  (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR) cur.getObject();
              if (ctr.sizeOfCommentReferenceArray() > 0) {
                assertThat(sawRangeEnd).isTrue();
                seenRef = true;
                assertThat(String.valueOf(ctr.getCommentReferenceArray(0).getId()))
                    .isEqualTo(expectedId);
              } else {
                assertThat(sawRangeEnd).as("正文 run 必须在 commentRangeEnd 之前").isFalse();
                if (inRange) {
                  for (int t = 0; t < ctr.sizeOfTArray(); t++) {
                    coveredText.append(ctr.getTArray(t).getStringValue());
                  }
                }
              }
            }
          } while (cur.toNextSibling());
        }
      } finally {
        cur.dispose();
      }
      assertThat(sawRangeEnd).isTrue();
      assertThat(seenRef).isTrue();
      assertThat(coveredText.toString()).isEqualTo(check.paragraph(0).text());
    }
  }

  // ---------- helpers ----------

  /** 用 XmlBeans 手搓一个含若干带内容段落的 docx(确定性,不依赖 Word)。 */
  private Path writeDocxWithContent(Path tmp, String... paragraphTexts) throws Exception {
    Path file = tmp.resolve("with-content.docx");
    try (XWPFDocument poi = new XWPFDocument();
        java.io.OutputStream out = Files.newOutputStream(file)) {
      for (String text : paragraphTexts) {
        poi.createParagraph().createRun().setText(text);
      }
      poi.write(out);
    }
    return file;
  }

  /** dump 一个 CTP 的直接子元素的 local name 序列(用于结构断言)。 */
  private static List<String> childLocalNames(CTP ctp) {
    java.util.List<String> names = new java.util.ArrayList<>();
    org.apache.xmlbeans.XmlCursor cur = ctp.newCursor();
    try {
      if (cur.toFirstChild()) {
        do {
          names.add(cur.getName().getLocalPart());
        } while (cur.toNextSibling());
      }
    } finally {
      cur.dispose();
    }
    return names;
  }
}
