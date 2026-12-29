package io.github.nondirectional.docx.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.nondirectional.docx.core.api.BodyElement;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.table.Table;
import io.github.nondirectional.docx.core.api.text.Hyperlink;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import io.github.nondirectional.docx.core.api.text.Run;
import io.github.nondirectional.docx.core.api.track.TextChangeDetails;
import io.github.nondirectional.docx.core.api.track.TrackedChange;
import io.github.nondirectional.docx.core.api.track.TrackedChangeType;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.zip.ZipFile;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/** compare MVP 的回归测试。 */
class DocxCompareTest {

  @Test
  void compareNoDiffReturnsEquivalentOldBaseline(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      oldDoc.addParagraph("第一段");
      oldDoc.addParagraph("第二段");
      oldDoc.save(oldFile);
      oldDoc.save(newFile);
    }

    try (Document result = Docx.compare(oldFile, newFile);
        Document reopenedOld = Docx.open(oldFile)) {
      assertThat(result).isEqualTo(reopenedOld);
      assertThat(result.trackedChanges().list()).isEmpty();
    }
  }

  @Test
  void compareUsesDefaultAuthorWhenNotProvided(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeSingleParagraph(oldFile, "甲");
    writeSingleParagraph(newFile, "甲乙");

    try (Document result = Docx.compare(oldFile, newFile)) {
      List<TrackedChange> changes = result.trackedChanges().list();
      assertThat(changes).hasSize(1);
      assertThat(changes.get(0).author()).isEqualTo(Docx.DEFAULT_COMPARE_AUTHOR);
    }
  }

  @Test
  void compareUsesExplicitAuthorWhenProvided(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeSingleParagraph(oldFile, "甲");
    writeSingleParagraph(newFile, "乙");

    try (Document result = Docx.compare(oldFile, newFile, "业务用户")) {
      assertThat(result.trackedChanges().list())
          .extracting(TrackedChange::author)
          .containsOnly("业务用户");
    }
  }

  @Test
  void compareProducesDelAndInsForReplacement(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeSingleParagraph(oldFile, "中文A");
    writeSingleParagraph(newFile, "中文B");

    try (Document result = Docx.compare(oldFile, newFile, "比较器")) {
      List<TrackedChange> changes = result.trackedChanges().list();
      assertThat(changes).hasSize(2);
      assertThat(changes)
          .extracting(TrackedChange::type)
          .containsExactlyInAnyOrder(TrackedChangeType.DEL, TrackedChangeType.INS);
      assertThat(changes)
          .extracting(c -> ((TextChangeDetails) c.details()).text())
          .containsExactlyInAnyOrder("A", "B");
    }
  }

  @Test
  void compareInsertsParagraphBeforeBodyAnchorAfterTable(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      oldDoc.addParagraph("段1");
      oldDoc.addTable().row(r -> r.cell("表格单元格"));
      oldDoc.addParagraph("段2");
      oldDoc.save(oldFile);
    }
    try (Document newDoc = Docx.create()) {
      newDoc.addParagraph("段1");
      newDoc.addParagraph("新增段");
      newDoc.addParagraph("段2");
      newDoc.save(newFile);
    }

    try (Document result = Docx.compare(oldFile, newFile)) {
      List<BodyElement> body = result.bodyElements();
      assertThat(body).hasSize(4);
      assertThat(((Paragraph) body.get(0)).text()).isEqualTo("段1");
      assertThat(body.get(1)).isInstanceOf(Table.class);
      Paragraph inserted = (Paragraph) body.get(2);
      assertThat(inserted.inlineElements()).hasSize(1);
      assertThat(result.trackedChanges().list()).hasSize(1);
      TrackedChange change = result.trackedChanges().list().get(0);
      assertThat(change.type()).isEqualTo(TrackedChangeType.INS);
      assertThat(((TextChangeDetails) change.details()).text()).isEqualTo("新增段");
      assertThat(((Paragraph) body.get(3)).text()).isEqualTo("段2");
    }
  }

  @Test
  void compareKeepsOldTableUntouched(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      oldDoc.addParagraph("前");
      oldDoc.addTable().row(r -> r.cell("旧表格"));
      oldDoc.addParagraph("后");
      oldDoc.save(oldFile);
    }
    try (Document newDoc = Docx.create()) {
      newDoc.addParagraph("前");
      newDoc.addParagraph("后修改");
      newDoc.save(newFile);
    }

    try (Document result = Docx.compare(oldFile, newFile)) {
      assertThat(result.tables()).hasSize(1);
      assertThat(result.tables().get(0).row(0).cell(0).text()).isEqualTo("旧表格");
    }
  }

  @Test
  void compareSkipsChangedHyperlinkParagraph(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      oldDoc.addParagraph().addHyperlink("旧链接", "https://old.example");
      oldDoc.save(oldFile);
    }
    try (Document newDoc = Docx.create()) {
      newDoc.addParagraph().addHyperlink("新链接", "https://new.example");
      newDoc.save(newFile);
    }

    try (Document result = Docx.compare(oldFile, newFile)) {
      assertThat(result.paragraph(0).inlineElement(0)).isInstanceOf(Hyperlink.class);
      Hyperlink link = (Hyperlink) result.paragraph(0).inlineElement(0);
      assertThat(link.text()).isEqualTo("旧链接");
      assertThat(link.url()).isEqualTo("https://old.example");
      assertThat(result.trackedChanges().list()).isEmpty();
    }
  }

  @Test
  void compareRejectsBlankAuthor(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeSingleParagraph(oldFile, "甲");
    writeSingleParagraph(newFile, "乙");

    assertThatThrownBy(() -> Docx.compare(oldFile, newFile, "  "))
        .isInstanceOf(java.lang.IllegalArgumentException.class)
        .hasMessageContaining("author");
  }

  @Test
  void comparePreservesNewStyleForInsertedTextInUniformParagraph(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      oldDoc.addParagraph().addRun("甲").bold();
      oldDoc.save(oldFile);
    }
    try (Document newDoc = Docx.create()) {
      newDoc.addParagraph().addRun("甲乙").italic().color("FF0000");
      newDoc.save(newFile);
    }

    Path resultFile = tmp.resolve("result.docx");
    try (Document result = Docx.compare(oldFile, newFile, "比较器")) {
      assertThat(result.trackedChanges().list())
          .extracting(TrackedChange::type)
          .containsExactly(TrackedChangeType.INS);
      result.save(resultFile);
    }
    try (Document reopened = Docx.open(resultFile)) {
      Run equal = reopened.paragraph(0).run(0);
      assertThat(equal.text()).isEqualTo("甲");
      assertThat(equal.isBold()).isTrue();

      String insId = reopened.trackedChanges().list().get(0).id();
      reopened.trackedChanges().accept(insId);
      reopened.save(resultFile);
    }
    try (Document accepted = Docx.open(resultFile)) {
      assertThat(accepted.paragraph(0).text()).isEqualTo("甲乙");
      assertThat(accepted.paragraph(0).run(0).text()).isEqualTo("甲");
      assertThat(accepted.paragraph(0).run(0).isBold()).isTrue();
      assertThat(accepted.paragraph(0).run(1).text()).isEqualTo("乙");
      assertThat(accepted.paragraph(0).run(1).isItalic()).isTrue();
      assertThat(accepted.paragraph(0).run(1).color()).isEqualTo("FF0000");
    }
  }

  @Test
  void comparePreservesOldStyleForDeletedTextInUniformParagraph(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      oldDoc.addParagraph().addRun("甲乙").bold().fontSize(16);
      oldDoc.save(oldFile);
    }
    try (Document newDoc = Docx.create()) {
      newDoc.addParagraph().addRun("甲").italic();
      newDoc.save(newFile);
    }

    Path resultFile = tmp.resolve("result.docx");
    try (Document result = Docx.compare(oldFile, newFile, "比较器")) {
      assertThat(result.trackedChanges().list())
          .extracting(TrackedChange::type)
          .containsExactly(TrackedChangeType.DEL);
      result.save(resultFile);
    }
    try (Document reopened = Docx.open(resultFile)) {
      Run equal = reopened.paragraph(0).run(0);
      assertThat(equal.text()).isEqualTo("甲");
      assertThat(equal.isBold()).isTrue();
      assertThat(equal.fontSize()).isEqualTo(16);

      String delId = reopened.trackedChanges().list().get(0).id();
      reopened.trackedChanges().reject(delId);
      reopened.save(resultFile);
    }
    try (Document restored = Docx.open(resultFile)) {
      assertThat(restored.paragraph(0).text()).isEqualTo("甲乙");
      assertThat(restored.paragraph(0).runs()).allMatch(r -> r.isBold() && r.fontSize() == 16);
    }
  }

  @Test
  void compareReplacementUsesOldStyleForDelAndNewStyleForIns(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      oldDoc.addParagraph().addRun("甲").bold();
      oldDoc.save(oldFile);
    }
    try (Document newDoc = Docx.create()) {
      newDoc.addParagraph().addRun("乙").italic().color("0000FF");
      newDoc.save(newFile);
    }

    Path resultFile = tmp.resolve("result.docx");
    try (Document result = Docx.compare(oldFile, newFile, "比较器")) {
      assertThat(result.trackedChanges().list())
          .extracting(TrackedChange::type)
          .containsExactlyInAnyOrder(TrackedChangeType.DEL, TrackedChangeType.INS);
      result.save(resultFile);
    }
    try (Document reopened = Docx.open(resultFile)) {
      List<TrackedChange> changes = reopened.trackedChanges().list();
      String delId =
          changes.stream()
              .filter(c -> c.type() == TrackedChangeType.DEL)
              .findFirst()
              .orElseThrow()
              .id();
      reopened.trackedChanges().reject(delId);
      reopened.save(resultFile);
    }
    try (Document restored = Docx.open(resultFile)) {
      assertThat(restored.paragraph(0).text()).isEqualTo("甲乙");
      assertThat(restored.paragraph(0).run(0).text()).isEqualTo("甲");
      assertThat(restored.paragraph(0).run(0).isBold()).isTrue();
    }

    try (Document reopened = Docx.open(resultFile)) {
      String insId =
          reopened.trackedChanges().list().stream()
              .filter(c -> c.type() == TrackedChangeType.INS)
              .findFirst()
              .orElseThrow()
              .id();
      reopened.trackedChanges().accept(insId);
      reopened.save(resultFile);
    }
    try (Document accepted = Docx.open(resultFile)) {
      assertThat(accepted.paragraph(0).text()).isEqualTo("甲乙");
      assertThat(accepted.paragraph(0).runs()).anyMatch(r -> r.text().contains("乙"));
      assertThat(accepted.paragraph(0).runs()).anyMatch(r -> r.isItalic());
      assertThat(accepted.paragraph(0).runs()).extracting(Run::color).contains("0000FF");
    }
  }

  @Test
  void compareInsertedParagraphUsesNewUniformStyle(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      oldDoc.addParagraph("前");
      oldDoc.addParagraph("后");
      oldDoc.save(oldFile);
    }
    try (Document newDoc = Docx.create()) {
      newDoc.addParagraph("前");
      Paragraph inserted = newDoc.addParagraph();
      inserted.addRun("新").italic();
      inserted.addRun("增").italic();
      newDoc.addParagraph("后");
      newDoc.save(newFile);
    }

    Path resultFile = tmp.resolve("result.docx");
    try (Document result = Docx.compare(oldFile, newFile, "比较器")) {
      result.save(resultFile);
    }
    try (Document reopened = Docx.open(resultFile)) {
      String insId = reopened.trackedChanges().list().get(0).id();
      reopened.trackedChanges().accept(insId);
      reopened.save(resultFile);
    }
    try (Document accepted = Docx.open(resultFile)) {
      assertThat(accepted.paragraph(1).text()).isEqualTo("新增");
      assertThat(accepted.paragraph(1).runs()).allMatch(Run::isItalic);
    }
  }

  @Test
  void compareDeletedParagraphUsesOldUniformStyle(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      oldDoc.addParagraph("前");
      Paragraph removed = oldDoc.addParagraph();
      removed.addRun("删").bold();
      removed.addRun("除").bold();
      oldDoc.addParagraph("后");
      oldDoc.save(oldFile);
    }
    try (Document newDoc = Docx.create()) {
      newDoc.addParagraph("前");
      newDoc.addParagraph("后");
      newDoc.save(newFile);
    }

    Path resultFile = tmp.resolve("result.docx");
    try (Document result = Docx.compare(oldFile, newFile, "比较器")) {
      result.save(resultFile);
    }
    try (Document reopened = Docx.open(resultFile)) {
      String delId = reopened.trackedChanges().list().get(0).id();
      reopened.trackedChanges().reject(delId);
      reopened.save(resultFile);
    }
    try (Document restored = Docx.open(resultFile)) {
      assertThat(restored.paragraph(1).text()).isEqualTo("删除");
      assertThat(restored.paragraph(1).runs()).allMatch(Run::isBold);
    }
  }

  @Test
  void compareUniformParagraphMayContainMultipleEquivalentRuns(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      Paragraph paragraph = oldDoc.addParagraph();
      paragraph.addRun("甲").bold();
      paragraph.addRun("乙").bold();
      oldDoc.save(oldFile);
    }
    try (Document newDoc = Docx.create()) {
      Paragraph paragraph = newDoc.addParagraph();
      paragraph.addRun("甲").bold();
      paragraph.addRun("乙").bold();
      paragraph.addRun("丙").bold();
      newDoc.save(newFile);
    }

    Path resultFile = tmp.resolve("result.docx");
    try (Document result = Docx.compare(oldFile, newFile, "比较器")) {
      result.save(resultFile);
    }
    try (Document reopened = Docx.open(resultFile)) {
      String insId = reopened.trackedChanges().list().get(0).id();
      reopened.trackedChanges().accept(insId);
      reopened.save(resultFile);
    }
    try (Document accepted = Docx.open(resultFile)) {
      assertThat(accepted.paragraph(0).text()).isEqualTo("甲乙丙");
      assertThat(accepted.paragraph(0).runs()).allMatch(Run::isBold);
    }
  }

  @Test
  void compareMixedStyleParagraphStillSkipsRewrite(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      Paragraph paragraph = oldDoc.addParagraph();
      paragraph.addRun("甲").bold();
      paragraph.addRun("乙").italic();
      oldDoc.save(oldFile);
    }
    try (Document newDoc = Docx.create()) {
      Paragraph paragraph = newDoc.addParagraph();
      paragraph.addRun("甲").bold();
      paragraph.addRun("丙").italic();
      newDoc.save(newFile);
    }

    try (Document result = Docx.compare(oldFile, newFile, "比较器")) {
      assertThat(result.trackedChanges().list()).isEmpty();
      assertThat(result.paragraph(0).runs()).hasSize(2);
      assertThat(result.paragraph(0).run(0).text()).isEqualTo("甲");
      assertThat(result.paragraph(0).run(0).isBold()).isTrue();
      assertThat(result.paragraph(0).run(1).text()).isEqualTo("乙");
      assertThat(result.paragraph(0).run(1).isItalic()).isTrue();
    }
  }

  @Test
  void compareStyleOnlyChangeStillProducesNoDiff(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      oldDoc.addParagraph().addRun("相同文本").bold();
      oldDoc.save(oldFile);
    }
    try (Document newDoc = Docx.create()) {
      newDoc.addParagraph().addRun("相同文本").italic().color("FF0000");
      newDoc.save(newFile);
    }

    try (Document result = Docx.compare(oldFile, newFile, "比较器");
        Document reopenedOld = Docx.open(oldFile)) {
      assertThat(result.trackedChanges().list()).isEmpty();
      assertThat(result).isEqualTo(reopenedOld);
    }
  }

  @Test
  void compareResultMayCoalesceRunBoundariesButKeepsVisualStyle(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      Paragraph paragraph = oldDoc.addParagraph();
      paragraph.addRun("甲").bold();
      paragraph.addRun("乙").bold();
      oldDoc.save(oldFile);
    }
    try (Document newDoc = Docx.create()) {
      Paragraph paragraph = newDoc.addParagraph();
      paragraph.addRun("甲乙丙").bold();
      newDoc.save(newFile);
    }

    Path resultFile = tmp.resolve("result.docx");
    try (Document result = Docx.compare(oldFile, newFile, "比较器")) {
      result.save(resultFile);
    }
    try (Document reopened = Docx.open(resultFile)) {
      String insId = reopened.trackedChanges().list().get(0).id();
      reopened.trackedChanges().accept(insId);
      reopened.save(resultFile);
    }
    try (Document accepted = Docx.open(resultFile)) {
      List<Run> runs = accepted.paragraph(0).runs();
      assertThat(runs).isNotEmpty();
      assertThat(accepted.paragraph(0).text()).isEqualTo("甲乙丙");
      assertThat(runs).allMatch(Run::isBold);
    }
  }

  @Test
  void compareConsecutiveInsertionsAcceptKeepsNewOrder(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeParagraphs(oldFile, "前", "后");
    writeParagraphs(newFile, "前", "甲", "乙", "后");

    Path output = tmp.resolve("compare.docx");
    try (Document result = Docx.compare(oldFile, newFile)) {
      result.save(output);
    }

    Path acceptedFile = tmp.resolve("accepted.docx");
    try (Document acceptedCopy = Docx.open(output)) {
      assertThat(acceptedCopy.trackedChanges().acceptAll()).isEqualTo(2);
      acceptedCopy.save(acceptedFile);
    }
    try (Document reopened = Docx.open(acceptedFile)) {
      assertThat(paragraphTexts(reopened)).containsExactly("前", "甲", "乙", "后");
      assertThat(reopened.trackedChanges().list()).isEmpty();
    }
  }

  @Test
  void compareConsecutiveInsertionsAroundTableAcceptKeepsNewOrder(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    try (Document oldDoc = Docx.create()) {
      oldDoc.addParagraph("前");
      oldDoc.addTable().row(r -> r.cell("旧表格"));
      oldDoc.addParagraph("后");
      oldDoc.save(oldFile);
    }
    writeParagraphs(newFile, "前", "甲", "乙", "后");

    Path output = tmp.resolve("compare.docx");
    try (Document result = Docx.compare(oldFile, newFile)) {
      result.save(output);
    }

    Path acceptedFile = tmp.resolve("accepted.docx");
    try (Document acceptedCopy = Docx.open(output)) {
      assertThat(acceptedCopy.trackedChanges().acceptAll()).isEqualTo(2);
      acceptedCopy.save(acceptedFile);
    }
    try (Document reopened = Docx.open(acceptedFile)) {
      assertThat(paragraphTexts(reopened)).containsExactly("前", "甲", "乙", "后");
      List<BodyElement> body = reopened.bodyElements();
      assertThat(body).hasSize(5);
      assertThat(body.get(0)).isInstanceOf(Paragraph.class);
      assertThat(body.get(1)).isInstanceOf(Table.class);
      assertThat(((Table) body.get(1)).row(0).cell(0).text()).isEqualTo("旧表格");
      assertThat(body.get(2)).isInstanceOf(Paragraph.class);
      assertThat(body.get(3)).isInstanceOf(Paragraph.class);
      assertThat(body.get(4)).isInstanceOf(Paragraph.class);
      assertThat(reopened.trackedChanges().list()).isEmpty();
    }
  }

  @Test
  void compareConsecutiveInsertionsRejectLeavesEmptyParagraphsWithoutChanges(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeParagraphs(oldFile, "前", "后");
    writeParagraphs(newFile, "前", "甲", "乙", "后");

    Path output = tmp.resolve("compare.docx");
    try (Document result = Docx.compare(oldFile, newFile, "审阅者")) {
      result.save(output);
    }

    Path rejectedFile = tmp.resolve("rejected.docx");
    try (Document rejectedCopy = Docx.open(output)) {
      assertThat(rejectedCopy.trackedChanges().rejectAll()).isEqualTo(2);
      rejectedCopy.save(rejectedFile);
    }
    try (Document reopened = Docx.open(rejectedFile)) {
      assertThat(paragraphTexts(reopened)).containsExactly("前", "", "", "后");
      assertThat(reopened.trackedChanges().list()).isEmpty();
    }
    org.w3c.dom.Document xml = readDocumentXml(rejectedFile);
    assertThat(xml.getElementsByTagNameNS(W_NS, "ins").getLength()).isZero();
    assertThat(xml.getElementsByTagNameNS(W_NS, "del").getLength()).isZero();
  }

  @Test
  void compareConsecutiveInsertionsXmlKeepsInsTextAuthorAndOrder(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeParagraphs(oldFile, "前", "后");
    writeParagraphs(newFile, "前", "甲", "乙", "后");

    Path output = tmp.resolve("compare.docx");
    try (Document result = Docx.compare(oldFile, newFile, "审阅者B")) {
      result.save(output);
    }

    org.w3c.dom.Document xml = readDocumentXml(output);
    List<Element> bodyParagraphs = modeledBodyChildren(xml, "p");
    assertThat(bodyParagraphs).hasSize(4);
    assertInsParagraph(bodyParagraphs.get(1), "甲", "审阅者B");
    assertInsParagraph(bodyParagraphs.get(2), "乙", "审阅者B");
  }

  @Test
  void compareMultipleInsertionsAtBeginningKeepsOrder(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeParagraphs(oldFile, "后");
    writeParagraphs(newFile, "甲", "乙", "后");
    Path output = tmp.resolve("compare.docx");
    compareAndSave(oldFile, newFile, output, "首插作者");

    org.w3c.dom.Document xml = readDocumentXml(output);
    assertThat(bodyModeledLocalNames(xml)).containsExactly("p", "p", "p");
    assertThat(allInsTexts(xml)).containsExactly("甲", "乙");
    assertAllInsAuthors(xml, "首插作者");

    assertThat(acceptSaveReopenParagraphs(output, tmp.resolve("accepted.docx")))
        .containsExactly("甲", "乙", "后");
    assertThat(rejectSaveReopenParagraphs(output, tmp.resolve("rejected.docx")))
        .containsExactly("", "", "后");
  }

  @Test
  void compareMultipleInsertionsAtEndAfterParagraphKeepsOrderWithDefaultAuthor(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeParagraphs(oldFile, "前");
    writeParagraphs(newFile, "前", "甲", "乙");
    Path output = tmp.resolve("compare.docx");
    compareAndSave(oldFile, newFile, output, null);

    org.w3c.dom.Document xml = readDocumentXml(output);
    assertThat(bodyModeledLocalNames(xml)).containsExactly("p", "p", "p");
    assertThat(allInsTexts(xml)).containsExactly("甲", "乙");
    assertAllInsAuthors(xml, Docx.DEFAULT_COMPARE_AUTHOR);

    assertThat(acceptSaveReopenParagraphs(output, tmp.resolve("accepted.docx")))
        .containsExactly("前", "甲", "乙");
    assertThat(rejectSaveReopenParagraphs(output, tmp.resolve("rejected.docx")))
        .containsExactly("前", "", "");
  }

  @Test
  void compareMultipleInsertionsOnEmptyDocumentKeepsOrder(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeDocument(oldFile, doc -> {});
    writeParagraphs(newFile, "甲", "乙");
    Path output = tmp.resolve("compare.docx");
    compareAndSave(oldFile, newFile, output, null);

    org.w3c.dom.Document xml = readDocumentXml(output);
    assertThat(bodyModeledLocalNames(xml)).containsExactly("p", "p");
    assertThat(allInsTexts(xml)).containsExactly("甲", "乙");
    assertAllInsAuthors(xml, Docx.DEFAULT_COMPARE_AUTHOR);

    assertThat(acceptSaveReopenParagraphs(output, tmp.resolve("accepted.docx")))
        .containsExactly("甲", "乙");
    assertThat(rejectSaveReopenParagraphs(output, tmp.resolve("rejected.docx")))
        .containsExactly("", "");
  }

  @Test
  void compareMultipleInsertionsAfterTableAtEndKeepsTableBeforeInserted(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeDocument(
        oldFile,
        doc -> {
          doc.addParagraph("前");
          doc.addTable().row(r -> r.cell("旧表格"));
        });
    writeParagraphs(newFile, "前", "甲", "乙");
    Path output = tmp.resolve("compare.docx");
    compareAndSave(oldFile, newFile, output, "表尾作者");

    org.w3c.dom.Document xml = readDocumentXml(output);
    assertThat(bodyModeledLocalNames(xml)).containsExactly("p", "tbl", "p", "p");
    assertThat(allInsTexts(xml)).containsExactly("甲", "乙");
    assertAllInsAuthors(xml, "表尾作者");

    assertThat(acceptSaveReopenParagraphs(output, tmp.resolve("accepted.docx")))
        .containsExactly("前", "甲", "乙");
    try (Document accepted = Docx.open(tmp.resolve("accepted.docx"))) {
      assertTableFollowedByParagraphs(accepted, new String[] {"前", "甲", "乙"});
    }

    assertThat(rejectSaveReopenParagraphs(output, tmp.resolve("rejected.docx")))
        .containsExactly("前", "", "");
    try (Document rejected = Docx.open(tmp.resolve("rejected.docx"))) {
      assertTableFollowedByParagraphs(rejected, new String[] {"前", "", ""});
    }
  }

  @Test
  void compareMultipleInsertionsBeforeFollowingParagraphAfterTableKeepsBodyOrder(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeDocument(
        oldFile,
        doc -> {
          doc.addParagraph("前");
          doc.addTable().row(r -> r.cell("旧表格"));
          doc.addParagraph("后");
        });
    writeParagraphs(newFile, "前", "甲", "乙", "后");
    Path output = tmp.resolve("compare.docx");
    compareAndSave(oldFile, newFile, output, "表中作者");

    org.w3c.dom.Document xml = readDocumentXml(output);
    assertThat(bodyModeledLocalNames(xml)).containsExactly("p", "tbl", "p", "p", "p");
    assertThat(allInsTexts(xml)).containsExactly("甲", "乙");
    assertAllInsAuthors(xml, "表中作者");

    assertThat(acceptSaveReopenParagraphs(output, tmp.resolve("accepted.docx")))
        .containsExactly("前", "甲", "乙", "后");
    try (Document accepted = Docx.open(tmp.resolve("accepted.docx"))) {
      assertTableBetweenParagraphs(accepted, new String[] {"前", "甲", "乙", "后"});
    }

    assertThat(rejectSaveReopenParagraphs(output, tmp.resolve("rejected.docx")))
        .containsExactly("前", "", "", "后");
    try (Document rejected = Docx.open(tmp.resolve("rejected.docx"))) {
      assertTableBetweenParagraphs(rejected, new String[] {"前", "", "", "后"});
    }
  }

  @Test
  void compareMultipleInsertionsInMultipleGapsKeepsOrder(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeParagraphs(oldFile, "前", "中", "后");
    writeParagraphs(newFile, "前", "甲", "乙", "中", "丙", "丁", "后");
    Path output = tmp.resolve("compare.docx");
    compareAndSave(oldFile, newFile, output, "多隙作者");

    org.w3c.dom.Document xml = readDocumentXml(output);
    assertThat(bodyModeledLocalNames(xml)).containsExactly("p", "p", "p", "p", "p", "p", "p");
    assertThat(allInsTexts(xml)).containsExactly("甲", "乙", "丙", "丁");
    assertAllInsAuthors(xml, "多隙作者");
    List<Element> ps = modeledBodyChildren(xml, "p");
    assertInsParagraph(ps.get(1), "甲", "多隙作者");
    assertInsParagraph(ps.get(2), "乙", "多隙作者");
    assertThat(directChildren(ps.get(3), "ins")).isEmpty();
    assertInsParagraph(ps.get(4), "丙", "多隙作者");
    assertInsParagraph(ps.get(5), "丁", "多隙作者");

    assertThat(acceptSaveReopenParagraphs(output, tmp.resolve("accepted.docx")))
        .containsExactly("前", "甲", "乙", "中", "丙", "丁", "后");
    assertThat(rejectSaveReopenParagraphs(output, tmp.resolve("rejected.docx")))
        .containsExactly("前", "", "", "中", "", "", "后");
  }

  @Test
  void compareMultipleInsertionsWithDuplicateAnchorsKeepsOrder(@TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeParagraphs(oldFile, "同", "同");
    writeParagraphs(newFile, "同", "甲", "乙", "同");
    Path output = tmp.resolve("compare.docx");
    compareAndSave(oldFile, newFile, output, "重锚作者");

    org.w3c.dom.Document xml = readDocumentXml(output);
    assertThat(allInsTexts(xml)).containsExactly("甲", "乙");
    assertAllInsAuthors(xml, "重锚作者");

    assertThat(acceptSaveReopenParagraphs(output, tmp.resolve("accepted.docx")))
        .containsExactly("同", "甲", "乙", "同");
    assertThat(rejectSaveReopenParagraphs(output, tmp.resolve("rejected.docx")))
        .containsExactly("同", "", "", "同");
  }

  @Test
  void compareMultipleInsertionsSkipsComplexHyperlinkParagraphWithoutShiftingRest(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeParagraphs(oldFile, "前", "后");
    writeDocument(
        newFile,
        doc -> {
          doc.addParagraph("前");
          doc.addParagraph("甲");
          doc.addParagraph().addHyperlink("含链接的复杂段", "https://example.com/clause");
          doc.addParagraph("乙");
          doc.addParagraph("后");
        });
    Path output = tmp.resolve("compare.docx");
    compareAndSave(oldFile, newFile, output, "跳过作者");

    org.w3c.dom.Document xml = readDocumentXml(output);
    assertThat(bodyModeledLocalNames(xml)).containsExactly("p", "p", "p", "p");
    assertThat(allInsTexts(xml)).containsExactly("甲", "乙");
    assertThat(xml.getElementsByTagNameNS(W_NS, "hyperlink").getLength()).isZero();
    assertAllInsAuthors(xml, "跳过作者");

    assertThat(acceptSaveReopenParagraphs(output, tmp.resolve("accepted.docx")))
        .containsExactly("前", "甲", "乙", "后");
    assertThat(rejectSaveReopenParagraphs(output, tmp.resolve("rejected.docx")))
        .containsExactly("前", "", "", "后");
  }

  @Test
  void compareTextReplacementFollowedByConsecutiveInsertionsKeepsParagraphAlignment(
      @TempDir Path tmp) throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeParagraphs(oldFile, "前", "甲", "后");
    writeParagraphs(newFile, "前", "替换文本", "新增一", "新增二", "后");
    Path output = tmp.resolve("compare.docx");
    compareAndSave(oldFile, newFile, output, "混合作者");

    org.w3c.dom.Document xml = readDocumentXml(output);
    assertThat(bodyModeledLocalNames(xml)).containsExactly("p", "p", "p", "p", "p");
    assertThat(allInsTexts(xml)).containsExactly("替换文本", "新增一", "新增二");
    assertAllInsAuthors(xml, "混合作者");
    assertThat(xml.getElementsByTagNameNS(W_NS, "del").getLength()).isEqualTo(1);

    assertThat(acceptSaveReopenParagraphs(output, tmp.resolve("accepted.docx")))
        .containsExactly("前", "替换文本", "新增一", "新增二", "后");
    assertThat(rejectSaveReopenParagraphs(output, tmp.resolve("rejected.docx")))
        .containsExactly("前", "甲", "", "", "后");
  }

  @Test
  void compareConsecutiveInsertionsIncludingSupportedEmptyParagraph(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeParagraphs(oldFile, "前", "后");
    writeParagraphs(newFile, "前", "甲", "", "乙", "后");
    Path output = tmp.resolve("compare.docx");
    compareAndSave(oldFile, newFile, output, "空段作者");

    org.w3c.dom.Document xml = readDocumentXml(output);
    assertThat(bodyModeledLocalNames(xml)).containsExactly("p", "p", "p", "p", "p");
    List<Element> ps = modeledBodyChildren(xml, "p");
    assertInsParagraph(ps.get(1), "甲", "空段作者");
    assertThat(directChildren(ps.get(2), "ins")).isEmpty();
    assertThat(directChildren(ps.get(2), "r")).isEmpty();
    assertInsParagraph(ps.get(3), "乙", "空段作者");
    assertThat(allInsTexts(xml)).containsExactly("甲", "乙");

    assertThat(acceptSaveReopenParagraphs(output, tmp.resolve("accepted.docx")))
        .containsExactly("前", "甲", "", "乙", "后");
    assertThat(rejectSaveReopenParagraphs(output, tmp.resolve("rejected.docx")))
        .containsExactly("前", "", "", "", "后");
  }

  @Test
  void compareConsecutiveInsertionsWithExistingEmptyParagraphInOldDocument(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeParagraphs(oldFile, "前", "", "后");
    writeParagraphs(newFile, "前", "甲", "乙", "", "后");
    Path output = tmp.resolve("compare.docx");
    compareAndSave(oldFile, newFile, output, null);

    org.w3c.dom.Document xml = readDocumentXml(output);
    assertThat(allInsTexts(xml)).containsExactly("甲", "乙");
    assertAllInsAuthors(xml, Docx.DEFAULT_COMPARE_AUTHOR);

    assertThat(acceptSaveReopenParagraphs(output, tmp.resolve("accepted.docx")))
        .containsExactly("前", "甲", "乙", "", "后");
    assertThat(rejectSaveReopenParagraphs(output, tmp.resolve("rejected.docx")))
        .containsExactly("前", "", "", "", "后");
  }

  @Test
  void compareInsertedParagraphsPreserveSixStylesUntouchedContentAndInputBytes(@TempDir Path tmp)
      throws Exception {
    Path oldFile = tmp.resolve("old.docx");
    Path newFile = tmp.resolve("new.docx");
    writeDocument(
        oldFile,
        doc -> {
          doc.addParagraph().addRun("前").bold().color("112233");
          doc.addTable().row(r -> r.cell("旧表格"));
          doc.addParagraph().addRun("后").italic();
        });
    writeDocument(
        newFile,
        doc -> {
          doc.addParagraph("前");
          doc.addParagraph()
              .addRun("甲")
              .bold()
              .italic()
              .underline()
              .font("宋体")
              .fontSize(14)
              .color("FF0000");
          doc.addParagraph()
              .addRun("乙")
              .bold()
              .italic()
              .underline()
              .font("黑体")
              .fontSize(18)
              .color("00AA00");
          doc.addParagraph("后");
        });
    byte[] oldBytesBefore = Files.readAllBytes(oldFile);
    byte[] newBytesBefore = Files.readAllBytes(newFile);

    Path output = tmp.resolve("compare.docx");
    compareAndSave(oldFile, newFile, output, "六样式作者");

    org.w3c.dom.Document xml = readDocumentXml(output);
    assertThat(bodyModeledLocalNames(xml)).containsExactly("p", "tbl", "p", "p", "p");
    assertThat(allInsTexts(xml)).containsExactly("甲", "乙");
    assertAllInsAuthors(xml, "六样式作者");
    List<Element> insList = elements(xml.getElementsByTagNameNS(W_NS, "ins"));
    assertInsSixStyleTags(insList.get(0));
    assertInsSixStyleTags(insList.get(1));

    Path acceptedFile = tmp.resolve("accepted.docx");
    assertThat(acceptSaveReopenParagraphs(output, acceptedFile))
        .containsExactly("前", "甲", "乙", "后");
    try (Document accepted = Docx.open(acceptedFile)) {
      assertTableBetweenParagraphs(accepted, new String[] {"前", "甲", "乙", "后"});
      Paragraph first = (Paragraph) accepted.bodyElements().get(0);
      assertThat(first.run(0).isBold()).isTrue();
      assertThat(first.run(0).color()).isEqualTo("112233");
      Paragraph jia = (Paragraph) accepted.bodyElements().get(2);
      assertSingleRunSixStyles(jia.run(0), "宋体", 14, "FF0000");
      Paragraph yi = (Paragraph) accepted.bodyElements().get(3);
      assertSingleRunSixStyles(yi.run(0), "黑体", 18, "00AA00");
      Paragraph last = (Paragraph) accepted.bodyElements().get(4);
      assertThat(last.run(0).isItalic()).isTrue();
    }

    assertThat(rejectSaveReopenParagraphs(output, tmp.resolve("rejected.docx")))
        .containsExactly("前", "", "", "后");
    assertThat(Files.readAllBytes(oldFile)).isEqualTo(oldBytesBefore);
    assertThat(Files.readAllBytes(newFile)).isEqualTo(newBytesBefore);
  }

  private static void assertSingleRunSixStyles(Run run, String font, int fontSize, String color) {
    assertThat(run.text()).isNotEmpty();
    assertThat(run.isBold()).isTrue();
    assertThat(run.isItalic()).isTrue();
    assertThat(run.isUnderline()).isTrue();
    assertThat(run.font()).isEqualTo(font);
    assertThat(run.fontSize()).isEqualTo(fontSize);
    assertThat(run.color()).isEqualTo(color);
  }

  private static void assertInsSixStyleTags(Element ins) {
    List<Element> runs = directChildren(ins, "r");
    assertThat(runs).hasSize(1);
    List<Element> rPrList = directChildren(runs.get(0), "rPr");
    assertThat(rPrList).hasSize(1);
    Element rPr = rPrList.get(0);
    assertThat(directChildren(rPr, "b")).hasSize(1);
    assertThat(directChildren(rPr, "i")).hasSize(1);
    assertThat(directChildren(rPr, "u")).hasSize(1);
    assertThat(directChildren(rPr, "rFonts")).hasSize(1);
    assertThat(directChildren(rPr, "sz")).hasSize(1);
    assertThat(directChildren(rPr, "color")).hasSize(1);
  }

  private static void assertTableFollowedByParagraphs(Document doc, String[] expectedTexts) {
    List<BodyElement> body = doc.bodyElements();
    assertThat(body).hasSize(expectedTexts.length + 1);
    assertThat(body.get(1)).isInstanceOf(Table.class);
    assertThat(((Table) body.get(1)).row(0).cell(0).text()).isEqualTo("旧表格");
    for (int i = 0; i < expectedTexts.length; i++) {
      BodyElement element = body.get(i == 0 ? 0 : i + 1);
      assertThat(element).isInstanceOf(Paragraph.class);
      assertThat(((Paragraph) element).text()).isEqualTo(expectedTexts[i]);
    }
  }

  private static void assertTableBetweenParagraphs(Document doc, String[] expectedTexts) {
    List<BodyElement> body = doc.bodyElements();
    assertThat(body).hasSize(expectedTexts.length + 1);
    for (int i = 0; i < expectedTexts.length; i++) {
      int bodyIndex = i < 1 ? i : i + 1;
      BodyElement element = body.get(bodyIndex);
      assertThat(element).isInstanceOf(Paragraph.class);
      assertThat(((Paragraph) element).text()).isEqualTo(expectedTexts[i]);
    }
    assertThat(body.get(1)).isInstanceOf(Table.class);
    assertThat(((Table) body.get(1)).row(0).cell(0).text()).isEqualTo("旧表格");
  }

  private static final String W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

  private static void writeParagraphs(Path file, String... texts) throws Exception {
    try (Document doc = Docx.create()) {
      for (String text : texts) {
        doc.addParagraph(text);
      }
      doc.save(file);
    }
  }

  private static List<String> paragraphTexts(Document doc) {
    List<String> texts = new ArrayList<>();
    for (Paragraph paragraph : doc.paragraphs()) {
      texts.add(paragraph.text());
    }
    return texts;
  }

  private static org.w3c.dom.Document readDocumentXml(Path docx) throws Exception {
    try (ZipFile zf = new ZipFile(docx.toFile())) {
      InputStream in = zf.getInputStream(zf.getEntry("word/document.xml"));
      try {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://javax.xml.XMLConstants/feature/secure-processing", true);
        return factory.newDocumentBuilder().parse(in);
      } finally {
        in.close();
      }
    }
  }

  private static List<Element> modeledBodyChildren(org.w3c.dom.Document xml, String localName) {
    List<Element> result = new ArrayList<>();
    Element body = (Element) xml.getElementsByTagNameNS(W_NS, "body").item(0);
    NodeList children = body.getChildNodes();
    for (int i = 0; i < children.getLength(); i++) {
      Node node = children.item(i);
      if (node.getNodeType() == Node.ELEMENT_NODE
          && W_NS.equals(node.getNamespaceURI())
          && ("p".equals(node.getLocalName()) || "tbl".equals(node.getLocalName()))) {
        if (localName == null || localName.equals(node.getLocalName())) {
          result.add((Element) node);
        }
      }
    }
    return result;
  }

  private static void assertInsParagraph(
      Element paragraph, String expectedText, String expectedAuthor) {
    List<Element> insElements = directChildren(paragraph, "ins");
    assertThat(insElements).hasSize(1);
    Element ins = insElements.get(0);
    assertThat(ins.getAttributeNS(W_NS, "author")).isEqualTo(expectedAuthor);
    NodeList texts = ins.getElementsByTagNameNS(W_NS, "t");
    StringBuilder text = new StringBuilder();
    for (int i = 0; i < texts.getLength(); i++) {
      text.append(texts.item(i).getTextContent());
    }
    assertThat(text.toString()).isEqualTo(expectedText);
  }

  private static List<Element> directChildren(Element parent, String localName) {
    List<Element> result = new ArrayList<>();
    NodeList children = parent.getChildNodes();
    for (int i = 0; i < children.getLength(); i++) {
      Node node = children.item(i);
      if (node.getNodeType() == Node.ELEMENT_NODE
          && W_NS.equals(node.getNamespaceURI())
          && localName.equals(node.getLocalName())) {
        result.add((Element) node);
      }
    }
    return result;
  }

  private static void writeDocument(Path file, Consumer<Document> bodyWriter) throws Exception {
    try (Document doc = Docx.create()) {
      bodyWriter.accept(doc);
      doc.save(file);
    }
  }

  private static void compareAndSave(Path oldFile, Path newFile, Path output, String author)
      throws Exception {
    byte[] oldBefore = Files.readAllBytes(oldFile);
    byte[] newBefore = Files.readAllBytes(newFile);
    try (Document result =
        author == null ? Docx.compare(oldFile, newFile) : Docx.compare(oldFile, newFile, author)) {
      result.save(output);
    }
    assertThat(Files.readAllBytes(oldFile)).isEqualTo(oldBefore);
    assertThat(Files.readAllBytes(newFile)).isEqualTo(newBefore);
  }

  private static List<String> acceptSaveReopenParagraphs(Path output, Path acceptedFile)
      throws Exception {
    try (Document copy = Docx.open(output)) {
      copy.trackedChanges().acceptAll();
      copy.save(acceptedFile);
    }
    try (Document reopened = Docx.open(acceptedFile)) {
      assertThat(reopened.trackedChanges().list()).isEmpty();
      assertNoPendingRevisionElements(acceptedFile);
      return paragraphTexts(reopened);
    }
  }

  private static List<String> rejectSaveReopenParagraphs(Path output, Path rejectedFile)
      throws Exception {
    try (Document copy = Docx.open(output)) {
      copy.trackedChanges().rejectAll();
      copy.save(rejectedFile);
    }
    try (Document reopened = Docx.open(rejectedFile)) {
      assertThat(reopened.trackedChanges().list()).isEmpty();
      assertNoPendingRevisionElements(rejectedFile);
      return paragraphTexts(reopened);
    }
  }

  private static void assertNoPendingRevisionElements(Path docx) throws Exception {
    org.w3c.dom.Document xml = readDocumentXml(docx);
    assertThat(xml.getElementsByTagNameNS(W_NS, "ins").getLength()).isZero();
    assertThat(xml.getElementsByTagNameNS(W_NS, "del").getLength()).isZero();
  }

  private static List<String> bodyModeledLocalNames(org.w3c.dom.Document xml) {
    List<String> names = new ArrayList<>();
    for (Element element : modeledBodyChildren(xml, null)) {
      names.add(element.getLocalName());
    }
    return names;
  }

  private static List<String> allInsTexts(org.w3c.dom.Document xml) {
    List<String> texts = new ArrayList<>();
    for (Element ins : elements(xml.getElementsByTagNameNS(W_NS, "ins"))) {
      NodeList tNodes = ins.getElementsByTagNameNS(W_NS, "t");
      StringBuilder text = new StringBuilder();
      for (int i = 0; i < tNodes.getLength(); i++) {
        text.append(tNodes.item(i).getTextContent());
      }
      texts.add(text.toString());
    }
    return texts;
  }

  private static void assertAllInsAuthors(org.w3c.dom.Document xml, String expectedAuthor) {
    List<Element> insElements = elements(xml.getElementsByTagNameNS(W_NS, "ins"));
    assertThat(insElements).isNotEmpty();
    for (Element ins : insElements) {
      assertThat(ins.getAttributeNS(W_NS, "author")).isEqualTo(expectedAuthor);
    }
    for (Element del : elements(xml.getElementsByTagNameNS(W_NS, "del"))) {
      assertThat(del.getAttributeNS(W_NS, "author")).isEqualTo(expectedAuthor);
    }
  }

  private static List<Element> elements(NodeList nodeList) {
    List<Element> result = new ArrayList<>();
    for (int i = 0; i < nodeList.getLength(); i++) {
      result.add((Element) nodeList.item(i));
    }
    return result;
  }

  private static void writeSingleParagraph(Path file, String text) throws Exception {
    try (Document doc = Docx.create()) {
      doc.addParagraph(text);
      doc.save(file);
    }
  }
}
