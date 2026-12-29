package io.github.nondirectional.docx.core.api.comment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.nondirectional.docx.core.Docx;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.core.api.exception.UnsupportedFeatureException;
import io.github.nondirectional.docx.core.api.table.Cell;
import io.github.nondirectional.docx.core.api.table.Row;
import io.github.nondirectional.docx.core.api.table.Table;
import io.github.nondirectional.docx.core.api.text.Paragraph;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.openxml4j.opc.PackageRelationship;
import org.apache.poi.xwpf.usermodel.XWPFComment;
import org.apache.poi.xwpf.usermodel.XWPFComments;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.xmlbeans.XmlCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * 批注回复 + 线程(commentsExtended 四 part 自维护)的验收测试。
 *
 * <p>覆盖 {@link Comments#reply} 的回复创作、{@link Comment#parentId()}/{@link Comment#paraId()} 的线程读侧、 四
 * part 的幂等/round-trip、参数校验、兼容性(无 commentsExtended 的旧文档)。
 *
 * <p>测试用 nondocx {@link Docx#open} round-trip + XmlBeans/unzip 结构断言(确定性,不依赖 Word)。AC4(Word 线程 显示)留作
 * review gate 人工项。
 */
class CommentsReplyThreadsTest {

  // ---------- AC1 + AC2: reply 返回 Comment,parentId 命中 ----------

  @Test
  void replyReturnsCommentWithParentId(@TempDir Path tmp) throws Exception {
    Path file = writeDocWithRootComment(tmp);
    try (Document doc = Docx.open(file)) {
      Comment parent = doc.comments().list().get(0);
      Comment reply = doc.comments().reply(parent.id(), "回复者", "同意,但需补充数据");

      // AC1: 返回了 Comment
      assertThat(reply).isNotNull();
      // AC2: parentId 命中父 id
      assertThat(reply.parentId()).hasValue(parent.id());
      assertThat(reply.author()).isEqualTo("回复者");
      assertThat(reply.text()).isEqualTo("同意,但需补充数据");
    }
  }

  // ---------- AC3: round-trip 后 list() 还原线程 ----------

  @Test
  void roundTripPreservesThreadRelation(@TempDir Path tmp) throws Exception {
    Path file = writeDocWithRootComment(tmp);
    Path out = file.resolveSibling("reply-out.docx");
    String parentId;
    try (Document doc = Docx.open(file)) {
      parentId = doc.comments().list().get(0).id();
      doc.comments().reply(parentId, "乙", "第一条回复");
      doc.save(out);
    }
    try (Document doc = Docx.open(out)) {
      List<Comment> list = doc.comments().list();
      // 至少 2 条:根 + 回复
      assertThat(list).hasSizeGreaterThanOrEqualTo(2);
      // 找到回复批注,验证 parentId 链完整
      Comment reply = list.stream().filter(c -> c.parentId().isPresent()).findFirst().orElseThrow();
      assertThat(reply.parentId()).hasValue(parentId);
      assertThat(reply.text()).isEqualTo("第一条回复");
      // 根批注 parentId 仍为 empty
      Comment root = list.stream().filter(c -> c.parentId().isEmpty()).findFirst().orElseThrow();
      assertThat(root.id()).isEqualTo(parentId);
    }
  }

  // ---------- AC5: 幂等——多次 reply 不重复注册 part/relationship ----------

  @Test
  void multipleRepliesDoNotDuplicateParts(@TempDir Path tmp) throws Exception {
    Path file = writeDocWithRootComment(tmp);
    Path out = file.resolveSibling("multi-reply.docx");
    try (Document doc = Docx.open(file)) {
      String pid = doc.comments().list().get(0).id();
      doc.comments().reply(pid, "甲", "回复1");
      doc.comments().reply(pid, "乙", "回复2");
      doc.comments().reply(pid, "丙", "回复3");
      doc.save(out);
    }
    // unzip 检查:四 part 各只 1 个文件,Content_Types 各只 1 个 Override
    try (ZipFile zf = new ZipFile(out.toFile())) {
      // 三个 part 文件各存在(且只 1 个)
      assertThat(zf.getEntry("word/commentsExtended.xml")).isNotNull();
      assertThat(zf.getEntry("word/commentsIds.xml")).isNotNull();
      assertThat(zf.getEntry("word/commentsExtensible.xml")).isNotNull();
      String contentTypes =
          new String(zf.getInputStream(zf.getEntry("[Content_Types].xml")).readAllBytes());
      // 每个 Override 只出现一次(幂等:不重复注册)
      assertThat(countOccurrences(contentTypes, "commentsExtended+xml")).isEqualTo(1);
      assertThat(countOccurrences(contentTypes, "commentsIds+xml")).isEqualTo(1);
      assertThat(countOccurrences(contentTypes, "commentsExtensible+xml")).isEqualTo(1);
      // rels 每个 relationship 只 1 个(Target 用相对路径,无前导斜杠)
      String rels =
          new String(zf.getInputStream(zf.getEntry("word/_rels/document.xml.rels")).readAllBytes());
      assertThat(countOccurrences(rels, "commentsExtended.xml")).isEqualTo(1);
      assertThat(countOccurrences(rels, "commentsIds.xml")).isEqualTo(1);
      assertThat(countOccurrences(rels, "commentsExtensible.xml")).isEqualTo(1);
      // commentsExtended 内有 3 条 commentEx(3 次回复)
      String extended =
          new String(zf.getInputStream(zf.getEntry("word/commentsExtended.xml")).readAllBytes());
      assertThat(countOccurrences(extended, "commentEx")).isEqualTo(3);
    }
    // 功能验证:reopen 后 3 条回复都能读回且 parentId 都指向根
    try (Document doc = Docx.open(out)) {
      List<Comment> replies =
          doc.comments().list().stream()
              .filter(c -> c.parentId().isPresent())
              .collect(java.util.stream.Collectors.toList());
      assertThat(replies).hasSize(3);
      assertThat(replies).allSatisfy(c -> assertThat(c.parentId()).isPresent());
    }
  }

  // ---------- AC6: parentId 未命中抛 NoSuchElementException ----------

  @Test
  void replyRejectsUnknownParentId(@TempDir Path tmp) throws Exception {
    Path file = writeDocWithRootComment(tmp);
    try (Document doc = Docx.open(file)) {
      assertThatThrownBy(() -> doc.comments().reply("999", "甲", "回复"))
          .isInstanceOf(java.util.NoSuchElementException.class);
    }
  }

  @Test
  void replyRejectsNullOrBlankAuthor(@TempDir Path tmp) throws Exception {
    Path file = writeDocWithRootComment(tmp);
    try (Document doc = Docx.open(file)) {
      String pid = doc.comments().list().get(0).id();
      assertThatThrownBy(() -> doc.comments().reply(pid, null, "回复"))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> doc.comments().reply(pid, "  ", "回复"))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> doc.comments().reply(pid, "", "回复"))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void replyRejectsNullParentId(@TempDir Path tmp) throws Exception {
    Path file = writeDocWithRootComment(tmp);
    try (Document doc = Docx.open(file)) {
      assertThatThrownBy(() -> doc.comments().reply(null, "甲", "回复"))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> doc.comments().reply("0", "甲", null))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  // ---------- 兼容性:无 commentsExtended 的文档(authoring 产出) ----------

  @Test
  void documentWithoutExtendedHasAllRootComments(@TempDir Path tmp) throws Exception {
    // authoring 产出:有 comments.xml,无 commentsExtended
    Path file = writeDocWithRootComment(tmp);
    try (Document doc = Docx.open(file)) {
      for (Comment c : doc.comments().list()) {
        // 无线程信息:parentId 全 empty, paraId 可能为 null(authoring 未补)或补后的值
        assertThat(c.parentId()).isEmpty();
      }
    }
    // unzip 确认无 commentsExtended
    try (ZipFile zf = new ZipFile(file.toFile())) {
      assertThat(zf.getEntry("word/commentsExtended.xml")).isNull();
    }
  }

  // ---------- 多级回复:A → B → C ----------

  @Test
  void multiLevelReplyChain(@TempDir Path tmp) throws Exception {
    Path file = writeDocWithRootComment(tmp);
    Path out = file.resolveSibling("chain.docx");
    try (Document doc = Docx.open(file)) {
      String aId = doc.comments().list().get(0).id();
      Comment b = doc.comments().reply(aId, "B", "回复A");
      doc.comments().reply(b.id(), "C", "回复B");
      doc.save(out);
    }
    try (Document doc = Docx.open(out)) {
      List<Comment> list = doc.comments().list();
      // 找 A、B、C
      Comment a = findById(list, "0").orElseThrow();
      Comment c = list.stream().filter(x -> "回复B".equals(x.text())).findFirst().orElseThrow();
      Comment b = list.stream().filter(x -> "回复A".equals(x.text())).findFirst().orElseThrow();
      // 链:A←B←C
      assertThat(a.parentId()).isEmpty();
      assertThat(b.parentId()).hasValue(a.id());
      assertThat(c.parentId()).hasValue(b.id());
    }
  }

  // ---------- C2 完整验收：多级邻接、线程元数据、幂等、replaceRange 与错误样本容错 ----------

  @Test
  void multiReplyAndSecondLevelKeepSiblingOrderAndMetadataInBodyParagraph(@TempDir Path tmp)
      throws Exception {
    String bodyText = "一段被批注的正文甲乙丙";
    Path out = tmp.resolve("c2-body-threads.docx");
    String aId;
    String bId;
    String cId;
    String dId;

    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph(bodyText);
      io.github.nondirectional.docx.core.api.text.Run bodyRun = p.runs().get(0);
      org.apache.poi.xwpf.usermodel.XWPFRun rawBodyRun = bodyRun.raw();

      Comment a = p.addComment("作者甲", "根批注A");
      aId = a.id();
      Comment b = doc.comments().reply(aId, "作者乙", "回复B");
      bId = b.id();
      Comment c = doc.comments().reply(aId, "作者丙", "回复C");
      cId = c.id();
      Comment d = doc.comments().reply(bId, "作者丁", "回复D");
      dId = d.id();

      assertThreadTreeStructureLive(
          doc.raw(), p, bodyText, new String[] {aId, bId, cId, dId}, aId, bId, cId, dId);
      assertParentLinks(doc, aId, bId, cId, dId);
      assertThat(doc.comments().get(bId).author()).isEqualTo("作者乙");
      assertThat(doc.comments().get(cId).author()).isEqualTo("作者丙");
      assertThat(doc.comments().get(dId).author()).isEqualTo("作者丁");
      assertParagraphAndListContain(doc, p, new String[] {aId, bId, cId, dId});
      assertThat(bodyRun.raw()).isSameAs(rawBodyRun);
      assertThat(bodyRun.text()).isEqualTo(bodyText);
      assertThat(p.text()).isEqualTo(bodyText);

      doc.save(out);
    }

    try (Document doc = Docx.open(out)) {
      Paragraph p = doc.paragraph(0);
      assertThreadTreeStructureInZip(out, p, bodyText, aId, bId, cId, dId);
      assertParentLinks(doc, aId, bId, cId, dId);
      assertParagraphAndListContain(doc, p, new String[] {aId, bId, cId, dId});
      assertExtendedMetadata(doc, out, new String[] {aId, bId, cId, dId}, aId);
      assertPartAndRelationshipIdempotency(out);

      // 连续回复后对正文子串做 replaceRange：不跨批注标记边界、零宽引用 run 不丢不参与命中
      int s = p.text().indexOf("正文");
      assertThat(s).isGreaterThan(0);
      p.replaceRange(s, s + 2, "文字");
      assertThat(p.text()).isEqualTo("一段被批注的文字甲乙丙");
      for (String id : new String[] {aId, bId, cId, dId}) {
        assertThat(uniqueIn(doc.raw().getDocument().getBody().getDomNode(), "commentReference", id))
            .as("replaceRange 后引用 run 不丢 id=%s", id);
      }
    }

    Path replaced = tmp.resolve("c2-body-replaced.docx");
    try (Document doc = Docx.open(out)) {
      doc.paragraph(0).replaceRange(2, 4, "修改");
      doc.save(replaced);
      try (Document again = Docx.open(replaced)) {
        assertThat(again.paragraph(0).text()).contains("修改");
        for (String id : new String[] {aId, bId, cId, dId}) {
          uniqueIn(again.raw().getDocument().getBody().getDomNode(), "commentReference", id);
          assertThat(again.comments().get(id)).isNotNull();
        }
        assertThat(again.comments().get(bId).parentId()).hasValue(aId);
        assertThat(again.comments().get(dId).parentId()).hasValue(bId);
      }
    }
  }

  @Test
  void multiReplyAndSecondLevelInTableCellKeepStructureAndMetadata(@TempDir Path tmp)
      throws Exception {
    String bodyText = "单元格被批注内容XYZ";
    Path out = tmp.resolve("c2-cell-threads.docx");
    String aId;
    String bId;
    String cId;
    String dId;
    Paragraph cellParaRef;

    try (Document doc = Docx.create()) {
      Table t = doc.addTable();
      Row r = t.addRow();
      Cell cell = r.addCell();
      cell.text(bodyText);
      Paragraph cellPara = cell.paragraph(0);
      cellParaRef = cellPara;

      Comment a = cellPara.addComment("格甲", "格根批注");
      aId = a.id();
      Comment b = doc.comments().reply(aId, "格乙", "格回复B");
      bId = b.id();
      Comment c = doc.comments().reply(aId, "格丙", "格回复C");
      cId = c.id();
      Comment d = doc.comments().reply(bId, "格丁", "格回复D");
      dId = d.id();

      assertThreadTreeStructureLive(
          doc.raw(), cellPara, bodyText, new String[] {aId, bId, cId, dId}, aId, bId, cId, dId);
      assertParagraphAndListContain(doc, cellPara, new String[] {aId, bId, cId, dId});
      assertThat(cellPara.text()).isEqualTo(bodyText);
      assertThat(cellParaRef.text()).isEqualTo(bodyText);
      doc.save(out);
    }

    try (Document doc = Docx.open(out)) {
      Paragraph reopenedCellPara = doc.tables().get(0).row(0).cell(0).paragraph(0);
      assertThreadTreeStructureInZip(out, reopenedCellPara, bodyText, aId, bId, cId, dId);
      assertParentLinks(doc, aId, bId, cId, dId);
      assertParagraphAndListContain(doc, reopenedCellPara, new String[] {aId, bId, cId, dId});
      assertExtendedMetadata(doc, out, new String[] {aId, bId, cId, dId}, aId);
      assertPartAndRelationshipIdempotency(out);

      int idx = reopenedCellPara.text().indexOf("被批注");
      reopenedCellPara.replaceRange(idx, idx + 3, "做批注");
      assertThat(reopenedCellPara.text()).isEqualTo("单元格做批注内容XYZ");
      for (String id : new String[] {aId, bId, cId, dId}) {
        uniqueIn(reopenedCellPara.raw().getCTP().getDomNode(), "commentReference", id);
      }
    }
  }

  @Test
  void phase1BadNestedSampleRejectedButReadable(@TempDir Path tmp) throws Exception {
    // 先用正确层级写一个含 id=0 与 id=1 的批注文档，再改造成 baseline.md 第一期错误嵌套结构
    Path baseFile = tmp.resolve("c2-bad-base.docx");
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph("被批注的正文");
      p.addComment("甲", "根批注内容");
      doc.save(baseFile);
    }
    // 用 core Document 打开并改造，保存历史坏文档样本
    Path badFile = tmp.resolve("c2-phase1-bad.docx");
    try (Document doc = Docx.open(baseFile)) {
      XWPFDocument poi = doc.raw();
      Element bodyDom = (Element) poi.getDocument().getBody().getDomNode();
      Element pDom = (Element) bodyDom.getFirstChild();
      while (pDom != null
          && !(W_NS.equals(pDom.getNamespaceURI()) && "p".equals(pDom.getLocalName()))) {
        pDom = (Element) pDom.getNextSibling();
      }
      assertThat(pDom).isNotNull();
      List<Element> markersToRemove = new ArrayList<>();
      for (int i = 0; i < pDom.getChildNodes().getLength(); i++) {
        Node n = pDom.getChildNodes().item(i);
        if (n instanceof Element
            && W_NS.equals(n.getNamespaceURI())
            && ("commentRangeStart".equals(n.getLocalName())
                || "commentRangeEnd".equals(n.getLocalName())
                || ("r".equals(n.getLocalName()) && directElements((Element) n, "t").isEmpty()))) {
          markersToRemove.add((Element) n);
        }
      }
      for (Element e : markersToRemove) {
        pDom.removeChild(e);
      }

      Element s0 = pDom.getOwnerDocument().createElementNS(W_NS, "w:commentRangeStart");
      s0.setAttributeNS(W_NS, "w:id", "0");
      Element s1 = pDom.getOwnerDocument().createElementNS(W_NS, "w:commentRangeStart");
      s1.setAttributeNS(W_NS, "w:id", "1");
      s0.appendChild(s1);

      Element e0 = pDom.getOwnerDocument().createElementNS(W_NS, "w:commentRangeEnd");
      e0.setAttributeNS(W_NS, "w:id", "0");
      Element refRun0 = pDom.getOwnerDocument().createElementNS(W_NS, "w:r");
      Element ref0 = pDom.getOwnerDocument().createElementNS(W_NS, "w:commentReference");
      ref0.setAttributeNS(W_NS, "w:id", "0");
      refRun0.appendChild(ref0);

      Element e1 = pDom.getOwnerDocument().createElementNS(W_NS, "w:commentRangeEnd");
      e1.setAttributeNS(W_NS, "w:id", "1");
      Element refRun1 = pDom.getOwnerDocument().createElementNS(W_NS, "w:r");
      Element ref1 = pDom.getOwnerDocument().createElementNS(W_NS, "w:commentReference");
      ref1.setAttributeNS(W_NS, "w:id", "1");
      refRun1.appendChild(ref1);
      e1.appendChild(refRun1);
      refRun0.appendChild(e1);

      pDom.insertBefore(s0, pDom.getFirstChild());
      pDom.appendChild(e0);
      pDom.appendChild(refRun0);

      XWPFComment c1 = poi.getDocComments().createComment(java.math.BigInteger.ONE);
      c1.setAuthor("旧回复作者");
      c1.createParagraph().createRun().setText("第一期旧回复正文");
      doc.save(badFile);
    }

    try (Document doc = Docx.open(badFile)) {
      // 历史坏文档打开后 list/get 容错读取且不迁移 XML
      String bodyBeforeRead = toXml(doc.raw().getDocument().getBody().getDomNode());
      List<Comment> list = doc.comments().list();
      assertThat(list).hasSize(2);
      assertThat(doc.comments().get("0").text()).isEqualTo("根批注内容");
      assertThat(doc.comments().get("1").text()).isEqualTo("第一期旧回复正文");
      assertThat(doc.paragraph(0).text()).isEqualTo("被批注的正文");
      assertThat(toXml(doc.raw().getDocument().getBody().getDomNode()))
          .as("容错读取不迁移历史 XML")
          .isEqualTo(bodyBeforeRead);

      // 对 id=0 和 id=1 的回复/预检都拒绝，且零副作用
      Snapshot before = Snapshot.take(doc.raw());
      for (String target : new String[] {"0", "1"}) {
        assertThatThrownBy(() -> doc.comments().validateReplyTarget(target))
            .isInstanceOf(UnsupportedFeatureException.class)
            .hasMessageContaining(target);
        assertThatThrownBy(() -> doc.comments().reply(target, "乙", "再回复"))
            .isInstanceOf(UnsupportedFeatureException.class)
            .hasMessageContaining(target);
        before.assertUnchanged(doc.raw());
      }
    }
  }

  @Test
  void orphanCommentEntryWithoutBodyAnchorsRejectedAsStructureIssue(@TempDir Path tmp)
      throws Exception {
    // 父条目在 comments.xml 中（唯一），但正文完全没有锚点 → 属结构不支持（UnsupportedFeatureException），不是
    // NoSuchElementException
    Path file = tmp.resolve("orphan-parent.docx");
    try (XWPFDocument poi = new XWPFDocument()) {
      poi.createParagraph().createRun().setText("正文无锚点");
      XWPFComment c = poi.createComments().createComment(java.math.BigInteger.valueOf(7));
      c.setAuthor("孤儿作者");
      c.createParagraph().createRun().setText("孤儿批注");
      try (java.io.OutputStream os = java.nio.file.Files.newOutputStream(file)) {
        poi.write(os);
      }
    }
    try (Document doc = Docx.open(file)) {
      assertThat(doc.comments().get("7").text()).isEqualTo("孤儿批注");
      Snapshot before = Snapshot.take(doc.raw());
      assertThatThrownBy(() -> doc.comments().validateReplyTarget("7"))
          .isInstanceOf(UnsupportedFeatureException.class)
          .hasMessageContaining("7");
      assertThatThrownBy(() -> doc.comments().reply("7", "乙", "回复"))
          .isInstanceOf(UnsupportedFeatureException.class)
          .hasMessageContaining("7");
      before.assertUnchanged(doc.raw());
    }
  }

  // ---------- C2 校验辅助方法 ----------

  private static void assertParentLinks(
      Document doc, String aId, String bId, String cId, String dId) {
    assertThat(doc.comments().get(aId).parentId()).isEmpty();
    assertThat(doc.comments().get(bId).parentId()).hasValue(aId);
    assertThat(doc.comments().get(cId).parentId()).hasValue(aId);
    assertThat(doc.comments().get(dId).parentId()).hasValue(bId);
    assertThat(doc.comments().get(aId).author()).isNotBlank();
    assertThat(doc.comments().get(bId).author()).isNotBlank();
    assertThat(doc.comments().get(cId).author()).isNotBlank();
    assertThat(doc.comments().get(dId).author()).isNotBlank();
  }

  private static void assertParagraphAndListContain(
      Document doc, Paragraph paragraph, String[] expectedIds) {
    List<String> paraCommentIds =
        paragraph.comments().stream().map(Comment::id).collect(Collectors.toList());
    assertThat(paraCommentIds).containsAll(java.util.Arrays.asList(expectedIds));
    List<String> listIds =
        doc.comments().list().stream().map(Comment::id).collect(Collectors.toList());
    assertThat(listIds).containsAll(java.util.Arrays.asList(expectedIds));
    // 该段落内起点顺序即 list 中这些 ID 的出现顺序（A,C,B,D）
    List<String> inParaOrdered = new ArrayList<>();
    Node pDom = paragraph.raw().getCTP().getDomNode();
    for (int i = 0; i < pDom.getChildNodes().getLength(); i++) {
      Node n = pDom.getChildNodes().item(i);
      if (n.getNodeType() == Node.ELEMENT_NODE
          && W_NS.equals(n.getNamespaceURI())
          && "commentRangeStart".equals(n.getLocalName())) {
        inParaOrdered.add(((Element) n).getAttributeNS(W_NS, "id"));
      }
    }
    assertThat(inParaOrdered)
        .containsExactly(expectedIds[0], expectedIds[2], expectedIds[1], expectedIds[3]);
  }

  private static void assertThreadTreeStructureLive(
      XWPFDocument poi,
      Paragraph paragraph,
      String bodyText,
      String[] idsInStartOrder,
      String aId,
      String bId,
      String cId,
      String dId) {
    assertMultiAnchorStructure(
        poi.getDocument().getBody().getDomNode(),
        poi.getDocComments().getCtComments().getDomNode(),
        paragraph,
        bodyText,
        aId,
        bId,
        cId,
        dId);
  }

  private static void assertThreadTreeStructureInZip(
      Path zipPath,
      Paragraph paragraph,
      String bodyText,
      String aId,
      String bId,
      String cId,
      String dId)
      throws Exception {
    try (ZipFile zf = new ZipFile(zipPath.toFile())) {
      Element docRoot =
          parseXml(zf.getInputStream(zf.getEntry("word/document.xml")).readAllBytes());
      Element commentsRoot =
          parseXml(zf.getInputStream(zf.getEntry("word/comments.xml")).readAllBytes());
      assertMultiAnchorStructure(docRoot, commentsRoot, paragraph, bodyText, aId, bId, cId, dId);
    }
  }

  /**
   * 对 A、B、C、D（B、C 回 A，D 回 B）核对唯一起点/终点/引用/条目、同段直接子节点纯度、起点顺序 A,C,B,D 与成对终点/引用顺序。 同时校验正文段落 ID
   * 与调用方传入段落一致（不依赖前缀字符串）。
   */
  private static void assertMultiAnchorStructure(
      Node documentRoot,
      Node commentsRoot,
      Paragraph paragraph,
      String bodyText,
      String aId,
      String bId,
      String cId,
      String dId) {
    String[] ids = {aId, bId, cId, dId};
    for (String id : ids) {
      uniqueIn(documentRoot, "commentRangeStart", id);
      uniqueIn(documentRoot, "commentRangeEnd", id);
      uniqueIn(documentRoot, "commentReference", id);
      int count = 0;
      for (Element c : descendants(commentsRoot, "comment")) {
        if (id.equals(c.getAttributeNS(W_NS, "id"))) {
          count++;
        }
      }
      assertThat(count).as("comments.xml id=%s 条目唯一", id).isEqualTo(1);
    }

    Element startA = uniqueIn(documentRoot, "commentRangeStart", aId);
    Node pNode = startA.getParentNode();
    assertElementNamed(pNode, "p");
    // 起点 A 与段落正文必须在同一段落（ZIP 树与活 POI 树不跨树比引用）
    assertThat(paragraphTextOf(pNode)).isEqualTo(bodyText);

    for (String id : ids) {
      Element s = uniqueIn(documentRoot, "commentRangeStart", id);
      Element e = uniqueIn(documentRoot, "commentRangeEnd", id);
      Element ref = uniqueIn(documentRoot, "commentReference", id);
      assertThat(s.getParentNode()).as("start id=%s 同段直接子节点", id).isSameAs(pNode);
      assertThat(e.getParentNode()).as("end id=%s 同段直接子节点", id).isSameAs(pNode);
      assertEmptyMarker(s);
      assertEmptyMarker(e);
      assertPureReferenceRun(ref, pNode);
    }

    // 起点顺序 A, C, B, D；终点与引用 run 按同序成对出现
    assertThat(directIdsInOrder(pNode, "commentRangeStart"))
        .isEqualTo(java.util.Arrays.asList(aId, cId, bId, dId));
    assertThat(directIdsInOrder(pNode, "commentRangeEnd"))
        .isEqualTo(java.util.Arrays.asList(aId, cId, bId, dId));
    List<String> refRunOrder = new ArrayList<>();
    NodeList ch = pNode.getChildNodes();
    for (int i = 0; i < ch.getLength(); i++) {
      Node n = ch.item(i);
      if (n.getNodeType() == Node.ELEMENT_NODE
          && W_NS.equals(n.getNamespaceURI())
          && "r".equals(n.getLocalName())) {
        List<Element> refs = directElements((Element) n, "commentReference");
        if (!refs.isEmpty()) {
          refRunOrder.add(refs.get(0).getAttributeNS(W_NS, "id"));
          // 紧邻前一个元素兄弟应是对应 commentRangeEnd
          Node prev = n.getPreviousSibling();
          while (prev != null && prev.getNodeType() != Node.ELEMENT_NODE) {
            prev = prev.getPreviousSibling();
          }
          assertElementNamed(prev, "commentRangeEnd");
          assertThat(((Element) prev).getAttributeNS(W_NS, "id"))
              .isEqualTo(refs.get(0).getAttributeNS(W_NS, "id"));
        }
      }
    }
    assertThat(refRunOrder).isEqualTo(java.util.Arrays.asList(aId, cId, bId, dId));
    assertThat(paragraphTextOf(pNode)).isEqualTo(bodyText);
  }

  private static List<String> directIdsInOrder(Node pNode, String local) {
    List<String> out = new ArrayList<>();
    for (Element e : directElements(pNode, local)) {
      out.add(e.getAttributeNS(W_NS, "id"));
    }
    return out;
  }

  private static void assertExtendedMetadata(Document doc, Path zipPath, String[] ids, String aId)
      throws Exception {
    try (ZipFile zf = new ZipFile(zipPath.toFile())) {
      Element comments =
          parseXml(zf.getInputStream(zf.getEntry("word/comments.xml")).readAllBytes());
      Element extended =
          parseXml(zf.getInputStream(zf.getEntry("word/commentsExtended.xml")).readAllBytes());
      Element idsXml =
          parseXml(zf.getInputStream(zf.getEntry("word/commentsIds.xml")).readAllBytes());
      Element extensible =
          parseXml(zf.getInputStream(zf.getEntry("word/commentsExtensible.xml")).readAllBytes());
      Element people = parseXml(zf.getInputStream(zf.getEntry("word/people.xml")).readAllBytes());
      Element settings =
          parseXml(zf.getInputStream(zf.getEntry("word/settings.xml")).readAllBytes());

      Set<String> knownRsids = new HashSet<>();
      for (Element rsid : descendants(settings, "rsid")) {
        String val = rsid.getAttributeNS(W_NS, "val");
        if (!val.isEmpty()) {
          knownRsids.add(val);
        }
      }
      assertThat(knownRsids).as("settings.xml w:rsids 应登记 RSID").isNotEmpty();

      for (String id : ids) {
        Element comment = null;
        for (Element c : descendants(comments, "comment")) {
          if (id.equals(c.getAttributeNS(W_NS, "id"))) {
            comment = c;
            break;
          }
        }
        assertThat(comment).as("批注条目存在 id=" + id).isNotNull();
        Element firstP = descendants(comment, "p").get(0);
        String paraId = firstP.getAttributeNS(W14_NS, "paraId");
        assertThat(paraId).as("批注首段 w14:paraId 非空 id=" + id).isNotEmpty();

        List<Element> exList = new ArrayList<>();
        for (Element ex : descendantsNs(extended, W15_NS, "commentEx")) {
          if (paraId.equals(ex.getAttributeNS(W15_NS, "paraId"))) {
            exList.add(ex);
          }
        }
        if (id.equals(aId)) {
          // 根批注自身不要求写 commentEx；若存在则不得有 paraIdParent
          for (Element ex : exList) {
            assertThat(ex.getAttributeNS(W15_NS, "paraIdParent")).isEmpty();
          }
        } else {
          // 回复批注：commentsExtended 按本批注 paraId 唯一条目，paraIdParent == 直接父批注首段 paraId
          assertThat(exList).hasSize(1);
          String parentParaId = exList.get(0).getAttributeNS(W15_NS, "paraIdParent");
          assertThat(parentParaId).isNotEmpty();
          String linkedParentId = commentIdByParaId(comments, parentParaId);
          assertThat(linkedParentId)
              .as("commentEx.paraIdParent 指向直接父批注首段 paraId")
              .isEqualTo(doc.comments().get(id).parentId().orElse(null));

          // commentsIds: 同 paraId → durableId
          List<Element> idNodes = new ArrayList<>();
          for (Element cid : descendantsNs(idsXml, W16CID_NS, "commentId")) {
            if (paraId.equals(cid.getAttributeNS(W16CID_NS, "paraId"))) {
              idNodes.add(cid);
            }
          }
          assertThat(idNodes).hasSize(1);
          String durableId = idNodes.get(0).getAttributeNS(W16CID_NS, "durableId");
          assertThat(durableId).isNotEmpty();

          // commentsExtensible: 同 durableId → dateUtc 非空
          List<Element> cexList = new ArrayList<>();
          for (Element cex : descendantsNs(extensible, W16CEX_NS, "commentExtensible")) {
            if (durableId.equals(cex.getAttributeNS(W16CEX_NS, "durableId"))) {
              cexList.add(cex);
            }
          }
          assertThat(cexList).hasSize(1);
          assertThat(cexList.get(0).getAttributeNS(W16DU_NS, "dateUtc")).isNotEmpty();
        }

        // 正文引用 run 的 rsidR 非空且在 settings.xml w:rsids 中
        Element ref =
            uniqueIn(doc.raw().getDocument().getBody().getDomNode(), "commentReference", id);
        Element refRun = (Element) ref.getParentNode();
        String rsidR = refRun.getAttributeNS(W_NS, "rsidR");
        assertThat(rsidR).isNotEmpty();
        assertThat(knownRsids).contains(rsidR);
      }

      Set<String> authors = new HashSet<>();
      for (Element person : descendantsNs(people, W15_NS, "person")) {
        authors.add(person.getAttributeNS(W15_NS, "author"));
      }
      assertThat(authors)
          .containsAll(
              doc.comments().list().stream().map(Comment::author).collect(Collectors.toSet()));
    }
  }

  private static String commentIdByParaId(Node commentsRoot, String paraId) {
    for (Element c : descendants(commentsRoot, "comment")) {
      List<Element> ps = descendants(c, "p");
      if (!ps.isEmpty() && paraId.equals(ps.get(0).getAttributeNS(W14_NS, "paraId"))) {
        return c.getAttributeNS(W_NS, "id");
      }
    }
    return null;
  }

  private static void assertPartAndRelationshipIdempotency(Path zipPath) throws Exception {
    String[] expectedParts = {
      "word/comments.xml",
      "word/commentsExtended.xml",
      "word/commentsIds.xml",
      "word/commentsExtensible.xml",
      "word/people.xml"
    };
    try (ZipFile zf = new ZipFile(zipPath.toFile())) {
      List<String> entryNames = new ArrayList<>();
      java.util.Enumeration<? extends ZipEntry> en = zf.entries();
      while (en.hasMoreElements()) {
        entryNames.add(en.nextElement().getName());
      }
      for (String part : expectedParts) {
        long cnt = entryNames.stream().filter(n -> n.equals(part)).count();
        assertThat(cnt).as("zip 中 %s 应恰好 1 个", part).isEqualTo(1L);
      }

      Element rels =
          parseXml(zf.getInputStream(zf.getEntry("word/_rels/document.xml.rels")).readAllBytes());
      for (String part : expectedParts) {
        String fileName = part.substring("word/".length());
        long cnt = 0;
        NodeList ch = rels.getChildNodes();
        for (int i = 0; i < ch.getLength(); i++) {
          Node n = ch.item(i);
          if (n.getNodeType() == Node.ELEMENT_NODE) {
            String target = ((Element) n).getAttribute("Target");
            if (fileName.equals(target)) {
              cnt++;
            }
          }
        }
        assertThat(cnt).as("document.xml.rels 中 %s 关系应不重复", fileName).isEqualTo(1L);
      }

      Element ct = parseXml(zf.getInputStream(zf.getEntry("[Content_Types].xml")).readAllBytes());
      for (String part : expectedParts) {
        String pn = "/" + part;
        long cnt = 0;
        for (Element ov : descendantsAnyNs(ct, "Override")) {
          if (pn.equals(ov.getAttribute("PartName"))) {
            cnt++;
          }
        }
        assertThat(cnt).as("[Content_Types].xml 中 %s Override 应不重复", pn).isEqualTo(1L);
      }
    }
  }

  private static List<Element> descendantsAnyNs(Node root, String local) {
    List<Element> out = new ArrayList<>();
    NodeList ch = root.getChildNodes();
    for (int i = 0; i < ch.getLength(); i++) {
      Node n = ch.item(i);
      if (n.getNodeType() == Node.ELEMENT_NODE) {
        if (local.equals(n.getLocalName())) {
          out.add((Element) n);
        }
        out.addAll(descendantsAnyNs(n, local));
      }
    }
    return out;
  }

  // ---------- C0/C1/C2：回复正文锚点层级与坏父锚点零副作用拒绝 ----------

  private static final String W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
  private static final String W14_NS = "http://schemas.microsoft.com/office/word/2010/wordml";
  private static final String W15_NS = "http://schemas.microsoft.com/office/word/2012/wordml";
  private static final String W16CID_NS =
      "http://schemas.microsoft.com/office/word/2016/wordml/cid";
  private static final String W16CEX_NS =
      "http://schemas.microsoft.com/office/word/2018/wordml/cex";
  private static final String W16DU_NS =
      "http://schemas.microsoft.com/office/word/2023/wordml/word16du";

  @Test
  void replyWritesSiblingAnchorsInBodyParagraph(@TempDir Path tmp) throws Exception {
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph("正文内容甲");
      Comment root = p.addComment("甲", "根批注意见");
      Comment reply = doc.comments().reply(root.id(), "乙", "同意");

      assertReplyAnchorStructureLive(doc.raw(), root.id(), reply.id(), "正文内容甲");
      assertThreadAndText(doc, root.id(), reply.id(), "根批注意见", "同意", "正文内容甲");

      Path out = tmp.resolve("body-sibling.docx");
      doc.save(out);
      try (Document reopened = Docx.open(out)) {
        assertReplyAnchorStructureInZip(out, root.id(), reply.id(), "正文内容甲");
        assertThreadAndText(reopened, root.id(), reply.id(), "根批注意见", "同意", "正文内容甲");
      }
    }
  }

  @Test
  void replyWritesSiblingAnchorsInTableCellParagraph(@TempDir Path tmp) throws Exception {
    try (Document doc = Docx.create()) {
      Table table = doc.addTable();
      Row row = table.addRow();
      Cell cell = row.addCell();
      cell.text("单元格正文甲");
      Paragraph cellPara = cell.paragraph(0);
      Comment root = cellPara.addComment("甲", "单元格批注");
      Comment reply = doc.comments().reply(root.id(), "乙", "同意");

      assertReplyAnchorStructureLive(doc.raw(), root.id(), reply.id(), "单元格正文甲");
      assertThreadAndText(doc, root.id(), reply.id(), "单元格批注", "同意", "单元格正文甲");

      Path out = tmp.resolve("cell-sibling.docx");
      doc.save(out);
      try (Document reopened = Docx.open(out)) {
        assertReplyAnchorStructureInZip(out, root.id(), reply.id(), "单元格正文甲");
        assertThreadAndText(reopened, root.id(), reply.id(), "单元格批注", "同意", "单元格正文甲");
      }
    }
  }

  private static Stream<Arguments> badParentAnchorCases() {
    return java.util.Arrays.stream(
            new Object[][] {
              {
                "缺失起点",
                (Consumer<XWPFDocument>)
                    d -> {
                      Element p = findCommentParagraphByMarker(d, "commentRangeStart", "0");
                      for (Element e : directElements(p, "commentRangeStart")) {
                        if ("0".equals(e.getAttributeNS(W_NS, "id"))) {
                          p.removeChild(e);
                        }
                      }
                    }
              },
              {
                "缺失终点",
                (Consumer<XWPFDocument>)
                    d -> {
                      Element p = findCommentParagraphByMarker(d, "commentRangeEnd", "0");
                      for (Element e : directElements(p, "commentRangeEnd")) {
                        if ("0".equals(e.getAttributeNS(W_NS, "id"))) {
                          p.removeChild(e);
                        }
                      }
                    }
              },
              {
                "缺失引用",
                (Consumer<XWPFDocument>)
                    d -> {
                      Element ref = uniqueMarker(d, "commentReference", "0");
                      Element run = (Element) ref.getParentNode();
                      run.getParentNode().removeChild(run);
                    }
              },
              {
                "引用run混入文字",
                (Consumer<XWPFDocument>)
                    d -> {
                      Element ref = uniqueMarker(d, "commentReference", "0");
                      Element run = (Element) ref.getParentNode();
                      Element t = run.getOwnerDocument().createElementNS(W_NS, "w:t");
                      t.appendChild(t.getOwnerDocument().createTextNode("混入"));
                      run.appendChild(t);
                    }
              },
              {
                "起点重复",
                (Consumer<XWPFDocument>)
                    d -> {
                      Element start = uniqueMarker(d, "commentRangeStart", "0");
                      Element dup = (Element) start.cloneNode(true);
                      start.getParentNode().insertBefore(dup, start.getNextSibling());
                    }
              },
              {
                "跨段锚点",
                (Consumer<XWPFDocument>)
                    d -> {
                      Element start = uniqueMarker(d, "commentRangeStart", "0");
                      org.apache.poi.xwpf.usermodel.XWPFParagraph other = d.getParagraphs().get(1);
                      Node otherDom = other.getCTP().getDomNode();
                      start.getParentNode().removeChild(start);
                      otherDom.appendChild(start);
                    }
              },
              {
                "顺序颠倒",
                (Consumer<XWPFDocument>)
                    d -> {
                      Element start = uniqueMarker(d, "commentRangeStart", "0");
                      Element end = uniqueMarker(d, "commentRangeEnd", "0");
                      Node p = start.getParentNode();
                      p.removeChild(end);
                      p.insertBefore(end, start);
                    }
              },
              {
                "起点内嵌套元素",
                (Consumer<XWPFDocument>)
                    d -> {
                      Element start = uniqueMarker(d, "commentRangeStart", "0");
                      Element inner =
                          start.getOwnerDocument().createElementNS(W_NS, "w:bookmarkStart");
                      start.appendChild(inner);
                    }
              },
              {
                "第一期错误嵌套样本",
                (Consumer<XWPFDocument>)
                    d -> {
                      // 复刻 baseline.md 中第一期写出的错误层级：子 start 在父 start 内、
                      // 子 end 在父引用 run 内、子引用 run 在子 end 内。
                      Element p = findCommentParagraphByMarker(d, "commentRangeStart", "0");
                      Element start = uniqueMarker(d, "commentRangeStart", "0");
                      List<Element> toRemove = new ArrayList<>();
                      for (int i = 0; i < p.getChildNodes().getLength(); i++) {
                        Node n = p.getChildNodes().item(i);
                        if (n instanceof Element
                            && W_NS.equals(n.getNamespaceURI())
                            && ("commentRangeStart".equals(n.getLocalName())
                                || "commentRangeEnd".equals(n.getLocalName())
                                || ("r".equals(n.getLocalName()) && !hasTextDescendant(n)))) {
                          toRemove.add((Element) n);
                        }
                      }
                      for (Element e : toRemove) {
                        p.removeChild(e);
                      }
                      Element s0 =
                          start.getOwnerDocument().createElementNS(W_NS, "w:commentRangeStart");
                      s0.setAttributeNS(W_NS, "w:id", "0");
                      Element s1 =
                          start.getOwnerDocument().createElementNS(W_NS, "w:commentRangeStart");
                      s1.setAttributeNS(W_NS, "w:id", "1");
                      s0.appendChild(s1);
                      Element rText = start.getOwnerDocument().createElementNS(W_NS, "w:r");
                      Element t = start.getOwnerDocument().createElementNS(W_NS, "w:t");
                      t.appendChild(t.getOwnerDocument().createTextNode("被批注的正文"));
                      rText.appendChild(t);
                      Element e0 =
                          start.getOwnerDocument().createElementNS(W_NS, "w:commentRangeEnd");
                      e0.setAttributeNS(W_NS, "w:id", "0");
                      Element rRef = start.getOwnerDocument().createElementNS(W_NS, "w:r");
                      Element ref0 =
                          start.getOwnerDocument().createElementNS(W_NS, "w:commentReference");
                      ref0.setAttributeNS(W_NS, "w:id", "0");
                      rRef.appendChild(ref0);
                      Element e1 =
                          start.getOwnerDocument().createElementNS(W_NS, "w:commentRangeEnd");
                      e1.setAttributeNS(W_NS, "w:id", "1");
                      Element rRef1 = start.getOwnerDocument().createElementNS(W_NS, "w:r");
                      Element ref1 =
                          start.getOwnerDocument().createElementNS(W_NS, "w:commentReference");
                      ref1.setAttributeNS(W_NS, "w:id", "1");
                      rRef1.appendChild(ref1);
                      e1.appendChild(rRef1);
                      rRef.appendChild(e1);

                      p.appendChild(s0);
                      p.appendChild(rText);
                      p.appendChild(e0);
                      p.appendChild(rRef);

                      // 补 comments.xml 中 id=1 的子批注条目
                      XWPFComment c1 = d.getDocComments().createComment(java.math.BigInteger.ONE);
                      c1.setAuthor("旧作者");
                      c1.createParagraph().createRun().setText("旧回复");
                    }
              }
            })
        .map(row -> Arguments.of(row[0], row[1]));
  }

  private static Stream<Arguments> extraBadParentAnchorCases() {
    List<Arguments> all = new ArrayList<>();
    // 复用前 9 项坏锚点构造，再追加更多结构反例
    badParentAnchorCases().forEach(all::add);
    all.add(
        Arguments.of(
            "终点重复",
            (Consumer<XWPFDocument>)
                d -> {
                  Element end = uniqueMarker(d, "commentRangeEnd", "0");
                  end.getParentNode().insertBefore(end.cloneNode(true), end.getNextSibling());
                }));
    all.add(
        Arguments.of(
            "引用重复",
            (Consumer<XWPFDocument>)
                d -> {
                  Element ref = uniqueMarker(d, "commentReference", "0");
                  Element run = (Element) ref.getParentNode();
                  Element extraRun = run.getOwnerDocument().createElementNS(W_NS, "w:r");
                  extraRun.appendChild(ref.cloneNode(true));
                  run.getParentNode().insertBefore(extraRun, run.getNextSibling());
                }));
    all.add(
        Arguments.of(
            "comments条目重复",
            (Consumer<XWPFDocument>)
                d -> {
                  org.w3c.dom.Element cDom =
                      (org.w3c.dom.Element) d.getDocComments().getCtComments().getDomNode();
                  // 找 w:comment 子元素克隆，确保 comments.xml 里出现两个 w:id=0 的 w:comment
                  for (int i = 0; i < cDom.getChildNodes().getLength(); i++) {
                    Node n = cDom.getChildNodes().item(i);
                    if (n.getNodeType() == Node.ELEMENT_NODE
                        && W_NS.equals(n.getNamespaceURI())
                        && "comment".equals(n.getLocalName())) {
                      cDom.appendChild(n.cloneNode(true));
                      return;
                    }
                  }
                }));
    all.add(
        Arguments.of(
            "引用直接挂在段落",
            (Consumer<XWPFDocument>)
                d -> {
                  Element ref = uniqueMarker(d, "commentReference", "0");
                  Element run = (Element) ref.getParentNode();
                  Node p = run.getParentNode();
                  p.removeChild(run);
                  p.appendChild(ref);
                }));
    all.add(
        Arguments.of(
            "引用run嵌套在其它容器",
            (Consumer<XWPFDocument>)
                d -> {
                  Element ref = uniqueMarker(d, "commentReference", "0");
                  Element run = (Element) ref.getParentNode();
                  Element ins = run.getOwnerDocument().createElementNS(W_NS, "w:ins");
                  run.getParentNode().replaceChild(ins, run);
                  ins.appendChild(run);
                }));
    all.add(
        Arguments.of(
            "引用run混嵌套run",
            (Consumer<XWPFDocument>)
                d -> {
                  Element ref = uniqueMarker(d, "commentReference", "0");
                  Element run = (Element) ref.getParentNode();
                  run.appendChild(run.getOwnerDocument().createElementNS(W_NS, "w:r"));
                }));
    all.add(
        Arguments.of(
            "引用run内rPr不在首位",
            (Consumer<XWPFDocument>)
                d -> {
                  Element ref = uniqueMarker(d, "commentReference", "0");
                  Element run = (Element) ref.getParentNode();
                  run.appendChild(run.getOwnerDocument().createElementNS(W_NS, "w:rPr"));
                }));
    all.add(
        Arguments.of(
            "终点内嵌套元素",
            (Consumer<XWPFDocument>)
                d -> {
                  Element end = uniqueMarker(d, "commentRangeEnd", "0");
                  end.appendChild(end.getOwnerDocument().createElementNS(W_NS, "w:r"));
                }));
    all.add(
        Arguments.of(
            "引用run有嵌套rPr之后元素乱序",
            (Consumer<XWPFDocument>)
                d -> {
                  Element ref = uniqueMarker(d, "commentReference", "0");
                  Element run = (Element) ref.getParentNode();
                  // 在 ref 之后再加第二个 rPr（重复 rPr）
                  run.appendChild(run.getOwnerDocument().createElementNS(W_NS, "w:rPr"));
                }));
    return all.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("extraBadParentAnchorCases")
  void validateReplyTargetRejectsBadAnchorsWithZeroSideEffects(
      String caseName, Consumer<XWPFDocument> mutator, @TempDir Path tmp) throws Exception {
    Path file = writeBareRootCommentDoc(tmp, caseName);
    try (Document doc = Docx.open(file)) {
      doc.addParagraph("未保存的先行修改");
      mutator.accept(doc.raw());

      assertThat(paraIdOfCommentZero(doc.raw())).as("前置：父批注原本无 paraId").isNull();
      Snapshot before = Snapshot.take(doc.raw());
      assertThatThrownBy(() -> doc.comments().validateReplyTarget("0"))
          .as(caseName)
          .isInstanceOf(UnsupportedFeatureException.class)
          .hasMessageContaining("0");
      before.assertUnchanged(doc.raw());
      assertThat(paraIdOfCommentZero(doc.raw())).isNull();

      // reply 同样提前拒绝、同样零副作用
      assertThatThrownBy(() -> doc.comments().reply("0", "乙", "回复"))
          .as(caseName + " reply")
          .isInstanceOf(UnsupportedFeatureException.class)
          .hasMessageContaining("0");
      before.assertUnchanged(doc.raw());
      assertThat(paraIdOfCommentZero(doc.raw())).isNull();

      // 容错读取保持可用：list/get 仍能读出该父批注（不迁移、不抛）
      assertThat(doc.comments().get("0").id()).isEqualTo("0");
      assertThat(doc.comments().list()).anySatisfy(c -> assertThat(c.id()).isEqualTo("0"));
    }
  }

  @Test
  void validateReplyTargetPassesValidTargetsWithZeroSideEffects(@TempDir Path tmp)
      throws Exception {
    // 1) 正文无 paraId 的父批注 + 表格单元格批注
    Path file = writeBareRootCommentDoc(tmp, "valid-body");
    Path cellFile = tmp.resolve("valid-cell.docx");
    try (XWPFDocument poi = new XWPFDocument()) {
      org.apache.poi.xwpf.usermodel.XWPFTable t = poi.createTable(1, 1);
      t.getRow(0).getCell(0).setText("单元格文字");
      org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP ctp =
          t.getRow(0).getCell(0).getParagraphArray(0).getCTP();
      var s = ctp.addNewCommentRangeStart();
      s.setId(java.math.BigInteger.valueOf(5));
      var e = ctp.addNewCommentRangeEnd();
      e.setId(java.math.BigInteger.valueOf(5));
      var r = ctp.addNewR();
      r.addNewCommentReference().setId(java.math.BigInteger.valueOf(5));
      org.apache.poi.xwpf.usermodel.XWPFComment c =
          poi.createComments().createComment(java.math.BigInteger.valueOf(5));
      c.setAuthor("格作者");
      c.createParagraph().createRun().setText("格批注");
      try (java.io.OutputStream os = java.nio.file.Files.newOutputStream(cellFile)) {
        poi.write(os);
      }
    }

    try (Document doc = Docx.open(file)) {
      Snapshot before = Snapshot.take(doc.raw());
      doc.comments().validateReplyTarget("0");
      before.assertUnchanged(doc.raw());
      assertThat(paraIdOfCommentZero(doc.raw())).isNull();

      // 回复后：多级回复目标（回复也可作父）同样通过且校验本身零副作用
      Comment b = doc.comments().reply("0", "乙", "一级回复");
      doc.comments().validateReplyTarget("0");
      doc.comments().validateReplyTarget(b.id());
      assertThat(paraIdOfCommentZero(doc.raw())).isNotNull(); // reply 正常流程允许补父 paraId

      Snapshot afterReplySnapshot = Snapshot.take(doc.raw());
      doc.comments().validateReplyTarget(b.id());
      afterReplySnapshot.assertUnchanged(doc.raw());
    }

    try (Document doc = Docx.open(cellFile)) {
      Snapshot before = Snapshot.take(doc.raw());
      doc.comments().validateReplyTarget("5");
      before.assertUnchanged(doc.raw());
    }
  }

  @Test
  void validateReplyTargetExceptionMatrixForMissingAndNull(@TempDir Path tmp) throws Exception {
    // 无 comments part 的文档：不抛 createComments 副作用
    try (Document doc = Docx.create()) {
      doc.addParagraph("没有批注的正文");
      assertThat(doc.raw().getDocComments()).isNull();
      Snapshot before = Snapshot.take(doc.raw());
      assertThatThrownBy(() -> doc.comments().validateReplyTarget("0"))
          .isInstanceOf(NoSuchElementException.class)
          .hasMessageContaining("0");
      assertThatThrownBy(() -> doc.comments().reply("0", "甲", "回复"))
          .isInstanceOf(NoSuchElementException.class);
      assertThat(doc.raw().getDocComments()).as("校验失败不得创建 comments 部件").isNull();
      before.assertUnchanged(doc.raw());
    }

    Path file = writeBareRootCommentDoc(tmp, "matrix");
    try (Document doc = Docx.open(file)) {
      Snapshot before = Snapshot.take(doc.raw());
      assertThatThrownBy(() -> doc.comments().validateReplyTarget("999"))
          .isInstanceOf(NoSuchElementException.class)
          .hasMessageContaining("999");
      assertThatThrownBy(() -> doc.comments().validateReplyTarget(null))
          .isInstanceOf(IllegalArgumentException.class);
      before.assertUnchanged(doc.raw());
    }
  }

  private static String paraIdOfCommentZero(XWPFDocument doc) {
    for (Element c : descendants(doc.getDocComments().getCtComments().getDomNode(), "comment")) {
      if ("0".equals(c.getAttributeNS(W_NS, "id"))) {
        for (Element p : descendants(c, "p")) {
          String v = p.getAttributeNS(W14_NS, "paraId");
          return v.isEmpty() ? null : v;
        }
      }
    }
    return null;
  }

  private static Path writeBareRootCommentDoc(Path tmp, String name) throws Exception {
    String safe = name.replaceAll("[^a-zA-Z0-9一-龥-]", "_");
    Path file = tmp.resolve("bare-" + safe + "-" + System.nanoTime() + ".docx");
    try (XWPFDocument poi = new XWPFDocument()) {
      poi.createParagraph().createRun().setText("被批注的正文");
      poi.createParagraph().createRun().setText("另一段");
      org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP ctp =
          poi.getParagraphArray(0).getCTP();
      var start = ctp.addNewCommentRangeStart();
      start.setId(java.math.BigInteger.ZERO);
      var end = ctp.addNewCommentRangeEnd();
      end.setId(java.math.BigInteger.ZERO);
      var rr = ctp.addNewR();
      rr.addNewCommentReference().setId(java.math.BigInteger.ZERO);
      org.apache.xmlbeans.XmlCursor pCur = ctp.newCursor();
      try {
        if (pCur.toFirstChild()) {
          XmlCursor startCur = start.newCursor();
          try {
            startCur.moveXml(pCur);
          } finally {
            startCur.dispose();
          }
        }
      } finally {
        pCur.dispose();
      }
      org.apache.poi.xwpf.usermodel.XWPFComments xc = poi.createComments();
      org.apache.poi.xwpf.usermodel.XWPFComment c0 = xc.createComment(java.math.BigInteger.ZERO);
      c0.setAuthor("原父作者");
      c0.createParagraph().createRun().setText("父批注");
      try (java.io.OutputStream os = java.nio.file.Files.newOutputStream(file)) {
        poi.write(os);
      }
    }
    return file;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("badParentAnchorCases")
  void replyRejectsBadParentAnchorWithZeroSideEffects(
      String caseName, Consumer<XWPFDocument> mutator, @TempDir Path tmp) throws Exception {
    Path file = writeBareRootCommentDoc(tmp, caseName);

    try (Document doc = Docx.open(file)) {
      // 构造前先做一处未保存的合法修改，验证拒绝后它保持原样
      Paragraph added = doc.addParagraph("未保存的先行修改");
      mutator.accept(doc.raw());

      Snapshot before = Snapshot.take(doc.raw());
      assertThatThrownBy(() -> doc.comments().reply("0", "乙", "回复"))
          .isInstanceOf(UnsupportedFeatureException.class)
          .hasMessageContaining("0");
      before.assertUnchanged(doc.raw());
      assertThat(added.text()).isEqualTo("未保存的先行修改");
    }
  }

  private static boolean hasTextDescendant(Node n) {
    if (n.getNodeType() == Node.ELEMENT_NODE
        && W_NS.equals(n.getNamespaceURI())
        && "t".equals(n.getLocalName())) {
      return true;
    }
    NodeList ch = n.getChildNodes();
    for (int i = 0; i < ch.getLength(); i++) {
      if (hasTextDescendant(ch.item(i))) {
        return true;
      }
    }
    return false;
  }

  // ---------- helpers ----------

  private static final class Snapshot {
    final String bodyXml;
    final String parentCommentXml;
    final String commentsXml;
    final String settingsXml;
    final int commentCount;
    final List<String> partNames;
    final List<String> docRelationships;

    private Snapshot(
        String bodyXml,
        String parentCommentXml,
        String commentsXml,
        String settingsXml,
        int commentCount,
        List<String> partNames,
        List<String> docRelationships) {
      this.bodyXml = bodyXml;
      this.parentCommentXml = parentCommentXml;
      this.commentsXml = commentsXml;
      this.settingsXml = settingsXml;
      this.commentCount = commentCount;
      this.partNames = partNames;
      this.docRelationships = docRelationships;
    }

    static Snapshot take(XWPFDocument doc) throws Exception {
      String parentXml = null;
      List<Element> allComments = new ArrayList<>();
      XWPFComments xc = doc.getDocComments();
      Node commentsDom = xc == null ? null : xc.getCtComments().getDomNode();
      String commentsXml = commentsDom == null ? "<无comments部件>" : toXml(commentsDom);
      if (commentsDom != null) {
        allComments = descendants(commentsDom, "comment");
        for (Element c : allComments) {
          if ("0".equals(c.getAttributeNS(W_NS, "id"))) {
            parentXml = toXml(c);
            break;
          }
        }
      }
      List<String> partNames = new ArrayList<>();
      for (PackagePart p : doc.getPackage().getParts()) {
        partNames.add(p.getPartName().getName());
      }
      partNames.sort(Comparator.naturalOrder());
      List<String> rels = new ArrayList<>();
      for (PackageRelationship r : doc.getPackagePart().getRelationships()) {
        rels.add(r.getId() + "|" + r.getRelationshipType() + "|" + r.getTargetURI());
      }
      rels.sort(Comparator.naturalOrder());
      String settingsXml = null;
      if (doc.getSettings() != null && doc.getSettings().getCTSettings() != null) {
        settingsXml = toXml(doc.getSettings().getCTSettings().getDomNode());
      }
      return new Snapshot(
          toXml(doc.getDocument().getBody().getDomNode()),
          parentXml,
          commentsXml,
          settingsXml,
          allComments.size(),
          partNames,
          rels);
    }

    void assertUnchanged(XWPFDocument doc) throws Exception {
      Snapshot after = take(doc);
      assertThat(after.bodyXml).as("正文 document.xml 不应变化").isEqualTo(bodyXml);
      assertThat(after.parentCommentXml).as("父批注属性/内容不应变化").isEqualTo(parentCommentXml);
      assertThat(after.commentsXml).as("comments.xml 不应变化").isEqualTo(commentsXml);
      assertThat(after.settingsXml).as("settings.xml（含 RSID）不应被只读校验改动").isEqualTo(settingsXml);
      assertThat(after.commentCount).isEqualTo(commentCount);
      assertThat(after.partNames).isEqualTo(partNames);
      assertThat(after.docRelationships).isEqualTo(docRelationships);
    }
  }

  private static List<Element> directElements(Node parent, String local) {
    List<Element> out = new ArrayList<>();
    NodeList ch = parent.getChildNodes();
    for (int i = 0; i < ch.getLength(); i++) {
      Node n = ch.item(i);
      if (n instanceof Element
          && W_NS.equals(n.getNamespaceURI())
          && local.equals(n.getLocalName())) {
        out.add((Element) n);
      }
    }
    return out;
  }

  private static Element findCommentParagraphByMarker(
      XWPFDocument doc, String markerLocal, String id) {
    for (Element e : descendants(doc.getDocument().getBody().getDomNode(), markerLocal)) {
      if (id.equals(e.getAttributeNS(W_NS, "id"))) {
        Node p = e.getParentNode();
        while (p instanceof Element
            && !(W_NS.equals(p.getNamespaceURI()) && "p".equals(p.getLocalName()))) {
          p = p.getParentNode();
        }
        return (Element) p;
      }
    }
    throw new IllegalStateException("找不到标记所在段落: " + markerLocal + " id=" + id);
  }

  private static Element uniqueMarker(XWPFDocument doc, String local, String id) {
    List<Element> found = new ArrayList<>();
    for (Element e : descendants(doc.getDocument().getBody().getDomNode(), local)) {
      if (id.equals(e.getAttributeNS(W_NS, "id"))) {
        found.add(e);
      }
    }
    assertThat(found).as(local + " id=" + id + " 应唯一").hasSize(1);
    return found.get(0);
  }

  private static List<Element> descendantsNs(Node root, String nsUri, String local) {
    List<Element> out = new ArrayList<>();
    NodeList ch = root.getChildNodes();
    for (int i = 0; i < ch.getLength(); i++) {
      Node n = ch.item(i);
      if (n.getNodeType() == Node.ELEMENT_NODE) {
        if (nsUri.equals(n.getNamespaceURI()) && local.equals(n.getLocalName())) {
          out.add((Element) n);
        }
        out.addAll(descendantsNs(n, nsUri, local));
      }
    }
    return out;
  }

  private static List<Element> descendants(Node root, String local) {
    List<Element> out = new ArrayList<>();
    collectByLocal(root, local, out);
    return out;
  }

  private static void collectByLocal(Node n, String local, List<Element> out) {
    if (n.getNodeType() == Node.ELEMENT_NODE
        && W_NS.equals(n.getNamespaceURI())
        && local.equals(n.getLocalName())) {
      out.add((Element) n);
    }
    NodeList ch = n.getChildNodes();
    for (int i = 0; i < ch.getLength(); i++) {
      collectByLocal(ch.item(i), local, out);
    }
  }

  private static String toXml(Node node) {
    try {
      TransformerFactory tf = TransformerFactory.newInstance();
      tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      Transformer t = tf.newTransformer();
      t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      t.transform(new DOMSource(node), new StreamResult(bos));
      return bos.toString(StandardCharsets.UTF_8.name());
    } catch (Exception e) {
      throw new IllegalStateException("DOM 序列化失败", e);
    }
  }

  private static void assertReplyAnchorStructureLive(
      XWPFDocument poi, String parentId, String replyId, String expectedBodyText) {
    assertReplyAnchorStructure(
        poi.getDocument().getBody().getDomNode(),
        poi.getDocComments().getCtComments().getDomNode(),
        parentId,
        replyId,
        expectedBodyText);
  }

  private static void assertReplyAnchorStructureInZip(
      Path zipPath, String parentId, String replyId, String expectedBodyText) throws Exception {
    Element docRoot;
    Element commentsRoot;
    try (ZipFile zf = new ZipFile(zipPath.toFile())) {
      docRoot = parseXml(zf.getInputStream(zf.getEntry("word/document.xml")).readAllBytes());
      commentsRoot = parseXml(zf.getInputStream(zf.getEntry("word/comments.xml")).readAllBytes());
    }
    assertReplyAnchorStructure(docRoot, commentsRoot, parentId, replyId, expectedBodyText);
  }

  private static Element parseXml(byte[] bytes) throws Exception {
    DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
    f.setNamespaceAware(true);
    f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    return f.newDocumentBuilder().parse(new ByteArrayInputStream(bytes)).getDocumentElement();
  }

  /** 命名空间感知的兄弟层级断言：直接父节点、子元素纯度、引用 run 纯度与同段顺序。 */
  private static void assertReplyAnchorStructure(
      Node documentRoot,
      Node commentsRoot,
      String parentId,
      String replyId,
      String expectedBodyText) {
    for (String id : new String[] {parentId, replyId}) {
      List<Element> entries = new ArrayList<>();
      for (Element e : descendants(commentsRoot, "comment")) {
        if (id.equals(e.getAttributeNS(W_NS, "id"))) {
          entries.add(e);
        }
      }
      assertThat(entries).as("comments.xml 中 id=%s 条目唯一", id).hasSize(1);
    }

    Element startP = uniqueIn(documentRoot, "commentRangeStart", parentId);
    Element startR = uniqueIn(documentRoot, "commentRangeStart", replyId);
    Element endP = uniqueIn(documentRoot, "commentRangeEnd", parentId);
    Element endR = uniqueIn(documentRoot, "commentRangeEnd", replyId);
    Element refP = uniqueIn(documentRoot, "commentReference", parentId);
    Element refR = uniqueIn(documentRoot, "commentReference", replyId);

    Node p = startP.getParentNode();
    assertElementNamed(p, "p");
    assertThat(endP.getParentNode()).as("父终点直接父节点应为同一段落").isSameAs(p);
    assertThat(startR.getParentNode()).as("子起点直接父节点应为同一段落").isSameAs(p);
    assertThat(endR.getParentNode()).as("子终点直接父节点应为同一段落").isSameAs(p);

    assertEmptyMarker(startP);
    assertEmptyMarker(startR);
    assertEmptyMarker(endP);
    assertEmptyMarker(endR);

    Element refRunP = assertPureReferenceRun(refP, p);
    Element refRunR = assertPureReferenceRun(refR, p);

    int iStartP = childNodeIndex(p, startP);
    int iStartR = childNodeIndex(p, startR);
    int iEndP = childNodeIndex(p, endP);
    int iRefRunP = childNodeIndex(p, refRunP);
    int iEndR = childNodeIndex(p, endR);
    int iRefRunR = childNodeIndex(p, refRunR);

    // 找正文 run（含非空 w:t 的直接子 w:r）
    List<Element> textRuns = new ArrayList<>();
    for (Element r : directElements(p, "r")) {
      if (!directElements(r, "t").isEmpty()) {
        textRuns.add(r);
      }
    }
    assertThat(textRuns).isNotEmpty();
    int iBodyRun = childNodeIndex(p, textRuns.get(0));

    assertThat(iStartP).isLessThan(iStartR);
    assertThat(iStartR).isLessThan(iBodyRun);
    assertThat(iBodyRun).isLessThan(iEndP);
    assertThat(iEndP).isLessThan(iRefRunP);
    assertThat(iRefRunP).isLessThan(iEndR);
    assertThat(iEndR).isLessThan(iRefRunR);

    // 单个回复时紧邻关系：子 start 紧跟父 start；子 end 紧跟父引用 run；子引用 run 紧跟子 end
    assertNextElement(p, startP, startR);
    assertNextElement(p, refRunP, endR);
    assertNextElement(p, endR, refRunR);

    assertThat(paragraphTextOf(p)).isEqualTo(expectedBodyText);
  }

  private static void assertNextElement(Node p, Element prev, Element next) {
    Node sibling = prev.getNextSibling();
    while (sibling != null && !(sibling instanceof Element)) {
      sibling = sibling.getNextSibling();
    }
    assertThat(sibling).isSameAs(next);
  }

  private static String paragraphTextOf(Node p) {
    StringBuilder sb = new StringBuilder();
    for (Element t : descendants(p, "t")) {
      NodeList ch = t.getChildNodes();
      for (int i = 0; i < ch.getLength(); i++) {
        Node n = ch.item(i);
        if (n.getNodeType() == Node.TEXT_NODE) {
          sb.append(n.getNodeValue());
        }
      }
    }
    return sb.toString();
  }

  private static Element uniqueIn(Node documentRoot, String local, String id) {
    List<Element> found = new ArrayList<>();
    for (Element e : descendants(documentRoot, local)) {
      if (id.equals(e.getAttributeNS(W_NS, "id"))) {
        found.add(e);
      }
    }
    assertThat(found).as("%s w:id=%s 在 document.xml 中应恰好 1 个", local, id).hasSize(1);
    return found.get(0);
  }

  private static void assertElementNamed(Node node, String local) {
    assertThat(node).isInstanceOf(Element.class);
    assertThat(node.getNamespaceURI()).isEqualTo(W_NS);
    assertThat(node.getLocalName()).isEqualTo(local);
  }

  private static void assertEmptyMarker(Element marker) {
    NodeList ch = marker.getChildNodes();
    for (int i = 0; i < ch.getLength(); i++) {
      Node n = ch.item(i);
      if (n.getNodeType() == Node.ELEMENT_NODE) {
        throw new AssertionError("标记内不应有子元素: " + n.getLocalName());
      }
      if (n.getNodeType() == Node.TEXT_NODE && !n.getTextContent().trim().isEmpty()) {
        throw new AssertionError("标记内不应有非空白文本");
      }
    }
  }

  private static Element assertPureReferenceRun(Element ref, Node expectedP) {
    Node run = ref.getParentNode();
    assertElementNamed(run, "r");
    assertThat(run.getParentNode()).isSameAs(expectedP);
    int refCount = 0;
    boolean rprSeen = false;
    boolean nonRprSeen = false;
    NodeList ch = run.getChildNodes();
    for (int i = 0; i < ch.getLength(); i++) {
      Node n = ch.item(i);
      if (n.getNodeType() == Node.ELEMENT_NODE) {
        assertThat(n.getNamespaceURI()).isEqualTo(W_NS);
        String local = n.getLocalName();
        if ("rPr".equals(local)) {
          assertThat(rprSeen).isFalse();
          assertThat(nonRprSeen).isFalse();
          rprSeen = true;
        } else if ("commentReference".equals(local)) {
          assertThat(n).isSameAs(ref);
          refCount++;
          nonRprSeen = true;
        } else {
          throw new AssertionError("引用 run 内不允许的子元素: " + local);
        }
      } else if (n.getNodeType() == Node.TEXT_NODE && !n.getTextContent().trim().isEmpty()) {
        throw new AssertionError("引用 run 内不允许有文字");
      }
    }
    assertThat(refCount).isEqualTo(1);
    return (Element) run;
  }

  private static int childNodeIndex(Node parent, Node child) {
    NodeList ch = parent.getChildNodes();
    for (int i = 0; i < ch.getLength(); i++) {
      if (ch.item(i) == child) {
        return i;
      }
    }
    throw new AssertionError("节点不是父节点的直接子节点: " + child.getNodeName());
  }

  private static void assertThreadAndText(
      Document doc,
      String rootId,
      String replyId,
      String rootText,
      String replyText,
      String expectedText) {
    Comment root = doc.comments().get(rootId);
    Comment reply = doc.comments().get(replyId);
    assertThat(root.parentId()).isEmpty();
    assertThat(reply.parentId()).hasValue(rootId);
    assertThat(root.text()).isEqualTo(rootText);
    assertThat(reply.text()).isEqualTo(replyText);
    // 段落正文文本不变（原文本不被标记吞噬或重复）
    boolean anyParaMatches =
        doc.paragraphs().stream().anyMatch(p -> p.text().equals(expectedText))
            || doc.tables().stream()
                .flatMap(t -> t.rows().stream())
                .flatMap(r -> r.cells().stream())
                .anyMatch(c -> c.text().equals(expectedText));
    assertThat(anyParaMatches).as("原正文文字保持为 %s", expectedText).isTrue();
  }

  /** 建一个含内容的段落 + 1 条根批注(用 authoring 的 addComment)。返回写好的 docx 路径。 */
  private Path writeDocWithRootComment(Path tmp) throws Exception {
    Path file = tmp.resolve("with-root.docx");
    try (Document doc = Docx.create()) {
      Paragraph p = doc.addParagraph("一段被批注的内容");
      p.addComment("原作者", "这是根批注");
      doc.save(file);
    }
    return file;
  }

  private static Optional<Comment> findById(List<Comment> list, String id) {
    return list.stream().filter(c -> c.id().equals(id)).findFirst();
  }

  private static int countOccurrences(String haystack, String needle) {
    int count = 0;
    int idx = 0;
    while ((idx = haystack.indexOf(needle, idx)) >= 0) {
      count++;
      idx += needle.length();
    }
    return count;
  }
}
