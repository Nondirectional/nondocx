package io.github.nondirectional.docx.toolkit;

import com.non.chain.tool.ToolDef;
import com.non.chain.tool.ToolParam;
import io.github.nondirectional.docx.core.api.Document;
import io.github.nondirectional.docx.toolkit.capability.CapabilityLevel;
import io.github.nondirectional.docx.toolkit.capability.CapabilityOperation;
import io.github.nondirectional.docx.toolkit.capability.NestedParamCapability;
import io.github.nondirectional.docx.toolkit.capability.ParamCapability;
import io.github.nondirectional.docx.toolkit.capability.ParamType;
import io.github.nondirectional.docx.toolkit.capability.ToolCapability;
import io.github.nondirectional.docx.toolkit.compiler.DocumentCompiler;
import io.github.nondirectional.docx.toolkit.compiler.MarkdownDoc;
import io.github.nondirectional.docx.toolkit.compiler.MarkdownParser;
import io.github.nondirectional.docx.toolkit.compiler.MarkdownView;
import io.github.nondirectional.docx.toolkit.compiler.PatchEngine;
import io.github.nondirectional.docx.toolkit.compiler.RenderPreview;
import io.github.nondirectional.docx.toolkit.compiler.StyleProfile;
import io.github.nondirectional.docx.toolkit.compiler.TemplateFiller;
import io.github.nondirectional.docx.toolkit.ref.ReadSnapshot;
import io.github.nondirectional.docx.toolkit.result.ToolResult;
import io.github.nondirectional.docx.toolkit.result.ToolResultCode;
import io.github.nondirectional.docx.toolkit.result.ToolResultRenderer;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 编译器工具组（第 9 组，实验性）：「文档 IR + 编译器」路线的 Agent 入口。
 *
 * <p><b>它解决什么问题。</b> 既有工具面把「写文档」拆成几十个细粒度 API 调用，新建一份 文档要 10+ 次 insert/update；本组把「整篇文档的表达」收敛为一次
 * Markdown 提交—— {@code create_document(markdown, style_profile)} 解析、套用样式 profile、经 nondocx-core 编译成
 * docx，排版脏活（CJK 双字体槽、行距换算、首行缩进、表头底纹、 WPS 安全列宽）全部由编译器兜底。读侧 {@code read_document} 返回带 读取标识完整锚点（{@code
 * pN@viewId}/{@code tN@viewId}）的 Markdown 视图，与写侧同构（注释锚点被解析器剥离，不产生脏块）；工具层 {@code edit_document}
 * 只接受本句柄最近一次读取完整展示的对象身份锚点，正式写入后须重读。底层单次调用位置编号入口仍保留在 {@code MarkdownView.render} 与 {@code
 * PatchEngine.apply}。
 *
 * <p><b>会话语义。</b> {@code create_document} 用编译产物<b>替换</b> {@code doc_id} 会话
 * 句柄背后的文档：句柄不变、generation+1、旧元素引用失效——与 {@code SessionTools.reopen} 同一条换血路径（{@code
 * ToolkitToolContext#replaceSessionDocument}）。失败路径（解析/ 编译错误）不触碰会话，旧文档原样保留。
 *
 * <p><b>实验性标记。</b> 本组处于路线图 P1 spike 阶段（{@code docs/11}），默认不进 demo/eval 的 full 工具面；能力清单以
 * EXPERIMENTAL 级别收录。
 */
public final class CompilerTools extends ToolkitToolContext {

  private final QualityCheckTools qualityCheck;

  /**
   * @param sharedSessions 门面注入的共享会话
   * @param sharedSeq 共享 docId 序号
   * @param sharedReferences 共享元素引用上下文
   * @param sharedGenerations 共享 generation 状态
   * @param qualityCheck 质检工具组（validate_document 复用其 10 项检查）
   */
  public CompilerTools(
      Map<String, Document> sharedSessions,
      java.util.concurrent.atomic.AtomicInteger sharedSeq,
      io.github.nondirectional.docx.toolkit.ref.ReferenceContext sharedReferences,
      Map<String, Long> sharedGenerations,
      QualityCheckTools qualityCheck) {
    super(sharedSessions, sharedSeq, sharedReferences, sharedGenerations);
    this.qualityCheck = qualityCheck;
  }

  // ==================== 工具方法 ====================

  /**
   * 用 Markdown 编译生成一份新文档，替换 doc_id 当前会话文档。
   *
   * @param docId 文档句柄（保持不变，generation+1）
   * @param markdown 整份文档的 Markdown（支持 # 标题、粗体、斜体、行内代码、下划线、列表、表格、{align=…} 属性）
   * @param styleProfile 样式 profile 名：report-cn（中文报告）/ plain（纯结构）
   * @return 编译结果（段落数/表格数/warnings）
   */
  @ToolDef(
      name = "create_document",
      description =
          "用一份 Markdown 一次性生成整份 docx 文档，替换 doc_id 当前的文档（句柄不变）。"
              + "Markdown 支持：# ~ ###### 标题（可加 {align=center} 属性）、段落、**粗体**、"
              + "*斜体*、`代码`、<u>下划线</u>、- 无序列表、1. 有序列表、|表格|（首行为表头）。"
              + "style_profile=report-cn 时自动套中文报告排版（黑体标题、宋体小四正文、"
              + "1.5 倍行距、首行缩进 2 字符、表头加粗灰底）；plain 只做结构。"
              + "新建/整篇重写文档时用它，不要逐段 insert。结果自带质量检查反馈（qualityIssues）。")
  @ToolCapability(
      operation = CapabilityOperation.ADD,
      element = "document",
      level = CapabilityLevel.EXPERIMENTAL)
  public String createDocument(
      @ToolParam(name = "doc_id", description = "文档句柄（生成的新文档将替换它）")
          @ParamCapability(type = ParamType.STRING)
          String docId,
      @ToolParam(name = "markdown", description = "整份文档的 Markdown 文本")
          @ParamCapability(type = ParamType.STRING)
          String markdown,
      @ToolParam(
              name = "style_profile",
              description = "样式 profile：report-cn（中文报告）/ plain（纯结构）",
              required = false)
          @ParamCapability(type = ParamType.STRING)
          String styleProfile) {
    Document doc = document(docId);
    if (doc == null) {
      return renderDocNotFound(docId);
    }
    try {
      StyleProfile profile =
          styleProfile == null || styleProfile.isBlank()
              ? StyleProfile.builtin("report-cn")
              : StyleProfile.builtin(styleProfile.trim());
      if (profile == null) {
        return renderInvalidArgument(
            "未知样式 profile: "
                + styleProfile
                + "（可选: "
                + String.join("/", StyleProfile.builtins().keySet())
                + "）");
      }
      // 先完整解析+编译，成功后才替换会话——失败路径不触碰旧文档。
      MarkdownDoc parsed = MarkdownParser.parse(markdown);
      DocumentCompiler.CompiledDocument compiled = DocumentCompiler.compile(parsed, profile);
      replaceSessionDocument(docId, compiled.document());
      Map<String, Object> data = new LinkedHashMap<>();
      data.put("docId", docId);
      data.put("generation", generations.getOrDefault(docId, 1L));
      data.put("styleProfile", profile.name());
      data.put("paragraphCount", compiled.paragraphCount());
      data.put("tableCount", compiled.tableCount());
      data.put("warnings", compiled.warnings());
      String message =
          "已用 Markdown 编译新文档并替换 "
              + docId
              + "：段落数 "
              + compiled.paragraphCount()
              + "，表格数 "
              + compiled.tableCount()
              + "，profile="
              + profile.name()
              + (compiled.warnings().isEmpty() ? "" : "，警告 " + compiled.warnings().size() + " 条")
              + qualityPostCondition(data, document(docId));
      return ToolResultRenderer.render(ToolResult.ok(data, message));
    } catch (IllegalArgumentException e) {
      return renderInvalidArgument(e.getMessage());
    } catch (RuntimeException e) {
      return ToolResultRenderer.render(
          ToolResult.fail(ToolResultCode.INVALID_ARGUMENT, "编译失败: " + rootMessage(e)));
    }
  }

  /**
   * 读取整份文档的严格 Markdown 视图（锚点带本次读取标识 pN@viewId / tN@viewId）。
   *
   * <p>每次成功读取生成新 {@link ReadSnapshot} 并替换该 docId 的旧快照；先完整渲染出响应字符串， 最后一步才发布快照，响应生成失败不会触碰旧快照。
   *
   * @param docId 文档句柄
   * @param maxChars 输出上限（默认 6000，超过按行截断）
   * @return Markdown 视图 + 段落/表格计数
   */
  @ToolDef(
      name = "read_document",
      description =
          "读取整份文档的紧凑 Markdown 视图：标题层级、粗斜体、列表、表格全保留，"
              + "每个段落/表格尾带完整锚点注释 <!-- pN@16位小写hex --> / <!-- tN@16位小写hex -->（如 <!-- p1@7cd41a036b29e50f -->）。"
              + "每次读取生成新标识并替换本句柄旧位置锚点：edit_document 只能复制本句柄最近一次完整展示的 token（含 @ 与 16 位标识），"
              + "裸 p1/t0 或旧读锚点会被拒绝；若 truncated=true（已截断，请调大 max_chars 重读），未完整展示的编号不可编辑。"
              + "批注以整行元数据注释紧跟被评段落：<!-- 批注 pN@… #id [作者]: 内容 -->，"
              + "回复批注额外带「回复#父id」——#id 就是 edit_document 的 comment.reply 用的 comment_id。"
              + "了解整篇文档结构/内容时优先用它，不要逐段 read_paragraph。")
  @ToolCapability(
      operation = CapabilityOperation.READ,
      element = "document",
      level = CapabilityLevel.EXPERIMENTAL)
  public String readDocument(
      @ToolParam(name = "doc_id", description = "文档句柄") @ParamCapability(type = ParamType.STRING)
          String docId,
      @ToolParam(name = "max_chars", description = "输出字符上限（默认 6000）", required = false)
          @ParamCapability(type = ParamType.NUMBER)
          Integer maxChars) {
    Document doc = document(docId);
    if (doc == null) {
      return renderDocNotFound(docId);
    }
    int max = maxChars == null ? MarkdownView.DEFAULT_MAX_CHARS : maxChars;
    long generation = generations.getOrDefault(docId, 1L);
    ReadSnapshot previous = references.readSnapshot(docId);
    MarkdownView.Rendered rendered = MarkdownView.renderForEdit(doc, max, docId, generation);
    // 每次读取换新标识，至少排除与当前值相同的结果（64 位随机碰撞时重生成）。
    while (previous != null
        && rendered.snapshot() != null
        && previous.viewId().equals(rendered.snapshot().viewId())) {
      rendered = MarkdownView.renderForEdit(doc, max, docId, generation);
    }
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("docId", docId);
    data.put("markdown", rendered.markdown());
    data.put("paragraphCount", rendered.paragraphs());
    data.put("tableCount", rendered.tables());
    data.put("truncated", rendered.truncated());
    String message =
        "文档 Markdown 视图（段落 "
            + rendered.paragraphs()
            + "，表格 "
            + rendered.tables()
            + (rendered.truncated() ? "，已截断，请调大 max_chars 重读" : "")
            + "）";
    String out = ToolResultRenderer.render(ToolResult.ok(data, message));
    // 响应串完整构造成功后才发布快照；即使截断到没有任何锚点也替换旧快照。
    references.publishReadSnapshot(rendered.snapshot());
    return out;
  }

  /**
   * 对整份文档跑 10 项确定性质量检查，返回带编号的问题清单。
   *
   * @param docId 文档句柄
   * @return 问题数组（id/severity/message/suggestion），通过时 issues 为空
   */
  @ToolDef(
      name = "validate_document",
      description =
          "对文档跑结构/版式/兼容性质量检查（空白页、行距、SOLID 底纹、表格分页、图片溢出等），" + "返回带 v1/v2 编号的问题清单。修改完成后调用它确认无版式问题。")
  @ToolCapability(
      operation = CapabilityOperation.QUALITY,
      element = "document",
      level = CapabilityLevel.EXPERIMENTAL)
  public String validateDocument(
      @ToolParam(name = "doc_id", description = "文档句柄") @ParamCapability(type = ParamType.STRING)
          String docId) {
    Document doc = document(docId);
    if (doc == null) {
      return renderDocNotFound(docId);
    }
    List<QualityCheckTools.CheckResult> results = qualityCheck.runAllChecks(doc);
    List<Map<String, Object>> issues = new ArrayList<>();
    int failed = 0;
    for (QualityCheckTools.CheckResult r : results) {
      if (r.passed()) {
        continue;
      }
      failed++;
      Map<String, Object> issue = new LinkedHashMap<>();
      issue.put("id", "v" + failed);
      issue.put("check", r.name());
      issue.put("severity", r.severity());
      issue.put("message", r.message());
      issues.add(issue);
    }
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("docId", docId);
    data.put("totalChecks", results.size());
    data.put("failed", failed);
    data.put("issues", issues);
    String message =
        failed == 0
            ? "质量检查全部通过（" + results.size() + " 项）"
            : "质量检查发现 " + failed + " 个问题（共 " + results.size() + " 项检查）";
    return ToolResultRenderer.render(ToolResult.ok(data, message));
  }

  /**
   * 对既有文档应用一批原子编辑（patch），位置锚点用本句柄最近一次 {@code read_document} 的完整 token。
   *
   * @param docId 文档句柄
   * @param ops op 数组，每个 op 至少含 {@code op} 字段；位置锚点用 {@code pN@viewId}/{@code tN@viewId} 完整 token
   * @param dryRun 只返回计划不写入
   * @param styleProfile set_style 套用的样式 profile
   * @param expectedGeneration 调用方持有的 generation（不匹配则拒绝）
   * @return applied/changed/warnings（dry_run 时为 planned 清单）
   */
  @ToolDef(
      name = "edit_document",
      description =
          "对当前文档应用一批原子编辑 ops。位置 anchor 只能复制本句柄最近一次 read_document 完整展示的完整锚点 token，"
              + "语法 [pt](0|[1-9][0-9]*)@[0-9a-f]{16}（如 p1@7cd41a036b29e50f，p 为段落、t 为表格，@ 后是本次读取标识）。"
              + "裸 p1/t0、前导零或格式错、当前标识但未展示/被截断编号报 invalid_ref；旧读、跨句柄、正式写入后未重读或目标对象已变报 stale_ref；"
              + "段传表锚点或表传段锚点报 ref_type_mismatch；缺必填 anchor、参数错误、读时坐标越界、无位置误带非空 anchor 或业务预检失败报 invalid_argument；"
              + "句柄不存在 document_closed 与 expected_generation 不符 generation_mismatch 优先于锚点检查。"
              + "无位置操作可省略 anchor：insert 的 position=start/end（省略 position 默认 end）、footer.set_page_number、"
              + "header.set_text、comment.reply（用 comment_id 不用 anchor），误带非空 anchor 会被 invalid_argument 拒绝。"
              + "正式写入（含无位置写入）后旧锚点全部失效，须重新 read_document 选新锚点；dry_run=true 预演通过后直接以同一 ops 设 dry_run=false 执行，"
              + "两次调用之间不要重新 read_document。"
              + "op 类型（14 种）：insert（position=before/after/start/end + block=Markdown 块，含表格时仅 end）、"
              + "replace_text（anchor+find+text，段落内精确子串；同段全部非重叠命中从左到右匹配后统一替换，重复文本会全部替换；"
              + "text 支持行内标记 **粗体**/*斜体*/`代码`/<u>下划线</u>，如把「结论」换成加粗：text=**结论：通过**；跨 run 保留前后缀与字符属性）、"
              + "delete（anchor 段落）、set_style（anchor + style=body/heading 或 align/line_spacing/bold/italic）、"
              + "table.set_cell（anchor+row+col+text）、table.add_row（anchor+cells）、"
              + "tracked.insert/tracked.delete/tracked.replace（修订模式，anchor+find/text+author 必传，text 支持行内标记）、"
              + "tracked.set_style（anchor+find+bold/italic+author 必传，bold/italic 至少给一个，不改文本只提交通属性修订）、"
              + "footer.set_page_number（format 含 {page}/{pages} 占位符）、header.set_text（text 支持行内标记，追加页眉段）、"
              + "comment.add（anchor+text+author 给整段加批注，不改文本不占独占）、"
              + "comment.reply（comment_id+text+author，comment_id 取 read_document 批注行的 #N，编译器只回根批注、不占 anchor；"
              + "预检会校验父批注起点/终点/引用唯一且同段层级完好，父锚点缺失/重复/嵌套/跨段等结构损坏报 invalid_argument，通过后才在执行期回复）。"
              + "同批 comment.reply 与 delete（被删段含该父批注起点）或 table.set_cell（目标单元格首段含该父批注起点，纯文本与富文本同规则）"
              + "不论先后顺序都判冲突整批报 invalid_argument，须拆两次调用且中间重新 read_document。"
              + "先校验全部 op 再写入：任一 op 非法或段落含超链接/图片/域/既有修订、目标带 rPrChange 无法安全切片则整批拒绝、零改动（预演与正式一致）。"
              + "每个段落锚点一批里至多一个改文本 op（tracked.*/replace_text），要改多处请拆两次调用且拆批之间必须重新 read_document。"
              + "dry_run=true 只返回 planned。结果自带质量检查反馈（qualityIssues，提示性，除非用户要求排版规范无需处理）。")
  @ToolCapability(
      operation = CapabilityOperation.UPDATE,
      element = "document",
      level = CapabilityLevel.EXPERIMENTAL,
      examples = {
        "{\"doc_id\":\"doc-1\",\"dry_run\":true,\"ops\":[{\"op\":\"replace_text\",\"anchor\":\"p1@7cd41a036b29e50f\",\"find\":\"一百万元\",\"text\":\"两百万元\"}]}",
        "{\"doc_id\":\"doc-1\",\"ops\":[{\"op\":\"table.set_cell\",\"anchor\":\"t0@7cd41a036b29e50f\",\"row\":1,\"col\":1,\"text\":\"120\"},{\"op\":\"footer.set_page_number\"}]}",
        "{\"doc_id\":\"doc-1\",\"ops\":[{\"op\":\"comment.reply\",\"comment_id\":\"3\",\"text\":\"同意，请补充依据。\",\"author\":\"复核员\"},{\"op\":\"insert\",\"position\":\"end\",\"block\":\"补充说明\"}]}"
      })
  public String editDocument(
      @ToolParam(name = "doc_id", description = "文档句柄") @ParamCapability(type = ParamType.STRING)
          String docId,
      @ToolParam(
              name = "ops",
              description =
                  "op 对象数组，如 [{\"op\":\"insert\",\"anchor\":\"p3@7cd41a036b29e50f\",\"position\":\"after\","
                      + "\"block\":\"# 小节 {align=center}\"}, {\"op\":\"table.set_cell\",\"anchor\":\"t0@7cd41a036b29e50f\","
                      + "\"row\":1,\"col\":2,\"text\":\"完成\"}, {\"op\":\"tracked.replace\","
                      + "\"anchor\":\"p1@7cd41a036b29e50f\",\"find\":\"一百万元\",\"text\":\"两百万元\",\"author\":\"审查员\"}, "
                      + "{\"op\":\"tracked.set_style\",\"anchor\":\"p2@7cd41a036b29e50f\",\"find\":\"逾期率\","
                      + "\"bold\":true,\"author\":\"审查员\"}, "
                      + "{\"op\":\"comment.add\",\"anchor\":\"p1@7cd41a036b29e50f\",\"text\":\"金额需复核\","
                      + "\"author\":\"审查员\"}, "
                      + "{\"op\":\"comment.reply\",\"comment_id\":\"3\",\"text\":\"同意，请补充上季度数据。\","
                      + "\"author\":\"复核员\"}, {\"op\":\"footer.set_page_number\"}, "
                      + "{\"op\":\"header.set_text\",\"text\":\"**机密** 内部文档\"}]")
          @NestedParamCapability(path = "ops.op", type = ParamType.STRING)
          @NestedParamCapability(path = "ops.anchor", type = ParamType.STRING)
          @NestedParamCapability(path = "ops.position", type = ParamType.STRING)
          @NestedParamCapability(path = "ops.block", type = ParamType.STRING)
          @NestedParamCapability(path = "ops.find", type = ParamType.STRING)
          @NestedParamCapability(path = "ops.text", type = ParamType.STRING)
          @NestedParamCapability(path = "ops.style", type = ParamType.STRING)
          @NestedParamCapability(path = "ops.align", type = ParamType.STRING)
          @NestedParamCapability(path = "ops.line_spacing", type = ParamType.NUMBER)
          @NestedParamCapability(path = "ops.bold", type = ParamType.BOOLEAN)
          @NestedParamCapability(path = "ops.italic", type = ParamType.BOOLEAN)
          @NestedParamCapability(path = "ops.row", type = ParamType.INTEGER)
          @NestedParamCapability(path = "ops.col", type = ParamType.INTEGER)
          @NestedParamCapability(path = "ops.cells", type = ParamType.STRING_ARRAY)
          @NestedParamCapability(path = "ops.author", type = ParamType.STRING)
          @NestedParamCapability(path = "ops.comment_id", type = ParamType.STRING)
          @NestedParamCapability(path = "ops.format", type = ParamType.STRING)
          List<Map<String, Object>> ops,
      @ToolParam(name = "dry_run", description = "只返回计划不写入（默认 false）", required = false)
          @ParamCapability(type = ParamType.BOOLEAN)
          Boolean dryRun,
      @ToolParam(
              name = "style_profile",
              description = "set_style 套用的样式 profile（默认 report-cn）",
              required = false)
          @ParamCapability(type = ParamType.STRING)
          String styleProfile,
      @ToolParam(
              name = "expected_generation",
              description = "调用方持有的 session generation，与当前不符则拒绝写入",
              required = false)
          @ParamCapability(type = ParamType.INTEGER)
          Integer expectedGeneration) {
    Document doc = document(docId);
    if (doc == null) {
      return renderDocNotFound(docId);
    }
    if (!checkExpectedGeneration(docId, expectedGeneration)) {
      long current = generations.getOrDefault(docId, 1L);
      return renderGenerationMismatch(
          expectedGeneration == null ? current : expectedGeneration, current);
    }
    StyleProfile profile =
        styleProfile == null || styleProfile.isBlank()
            ? StyleProfile.builtin("report-cn")
            : StyleProfile.builtin(styleProfile.trim());
    if (profile == null) {
      return renderInvalidArgument(
          "未知样式 profile: "
              + styleProfile
              + "（可选: "
              + String.join("/", StyleProfile.builtins().keySet())
              + "）");
    }
    try {
      PatchEngine.PatchResult result =
          PatchEngine.applyFromRead(
              doc,
              coerceList(ops),
              profile,
              Boolean.TRUE.equals(dryRun),
              references.readSnapshot(docId),
              generations.getOrDefault(docId, 1L));
      Map<String, Object> data = new LinkedHashMap<>();
      data.put("docId", docId);
      data.put("generation", generations.getOrDefault(docId, 1L));
      if (result.dryRun()) {
        data.put("dryRun", true);
        data.put("planned", result.planned());
        data.put("warnings", result.warnings());
        String message = "dry-run 通过：将应用 " + result.applied() + " 个 op（未写入）";
        return ToolResultRenderer.render(ToolResult.ok(data, message));
      }
      // 正式写入成功（含无位置 op）后旧读取快照立即失效；先清快照再做质检与回执构造。
      references.clearReadSnapshot(docId);
      data.put("applied", result.applied());
      data.put("changed", result.changed());
      data.put("warnings", result.warnings());
      String message =
          "已应用 "
              + result.applied()
              + " 个 op，触碰 "
              + result.changed().size()
              + " 个锚点"
              + (result.warnings().isEmpty() ? "" : "，警告 " + result.warnings().size() + " 条")
              + qualityPostCondition(data, doc);
      return ToolResultRenderer.render(ToolResult.ok(data, message));
    } catch (PatchEngine.PatchException e) {
      // preflight 失败 = 零写入且保留快照（拒绝不消耗本次读取），回执携带结构化 code 与重读恢复办法。
      String msg = e.getMessage() == null ? "patch 预检未通过" : e.getMessage();
      if (!msg.contains("文档未被修改")) {
        msg = msg + "（已拒绝，文档未被修改）";
      }
      return ToolResultRenderer.render(ToolResult.fail(e.code(), msg));
    } catch (RuntimeException e) {
      // 执行期意外异常可能已部分写入：清除快照且绝不声称未修改。
      references.clearReadSnapshot(docId);
      return ToolResultRenderer.render(
          ToolResult.fail(
              ToolResultCode.INVALID_ARGUMENT,
              "patch 执行异常（文档可能被部分修改，建议 read_document 核对）: " + rootMessage(e)));
    }
  }

  /**
   * 用数据填充当前文档的模板占位符（mustache 子集，原地修改）。
   *
   * @param docId 文档句柄（模板 = 当前文档）
   * @param data 键值数据：值替换 String/Number/Boolean；列表驱动表格模板行与条件块
   * @param expectedGeneration 调用方持有的 generation（不匹配则拒绝）
   * @return 填充计数与警告
   */
  @ToolDef(
      name = "fill_template",
      description =
          "把数据填进当前文档的模板占位符（模板就是当前文档）。语法：{{key}} 值替换（Word 拆 run 也能命中）；"
              + "{{#key}}…{{/key}} 整段标记为条件块（key 为 false/缺失/空列表时删除块内段落）；"
              + "表格里任一单元格含 {{#key}} 的行是模板行，data[key] 为列表时按元素复制（行内 {{field}} "
              + "取元素字段，标量元素用 {{.}}，复制行保留模板行格式）。缺 key 的占位符保留原样并在 "
              + "warnings 里提示。用户给出「模板 + 数据」时用它，比逐段 edit 更稳。"
              + "结果自带质量检查反馈（qualityIssues）。")
  @ToolCapability(
      operation = CapabilityOperation.UPDATE,
      element = "document",
      level = CapabilityLevel.EXPERIMENTAL)
  public String fillTemplate(
      @ToolParam(name = "doc_id", description = "文档句柄") @ParamCapability(type = ParamType.STRING)
          String docId,
      @ToolParam(
              name = "data",
              description =
                  "键值数据对象，如 {\"party_a\":\"甲公司\",\"urgent\":true,\"items\":[{\"name\":\"甲\",\"qty\":2}]}")
          @ParamCapability(type = ParamType.OBJECT)
          Map<String, Object> data,
      @ToolParam(
              name = "expected_generation",
              description = "调用方持有的 session generation，与当前不符则拒绝写入",
              required = false)
          @ParamCapability(type = ParamType.INTEGER)
          Integer expectedGeneration) {
    Document doc = document(docId);
    if (doc == null) {
      return renderDocNotFound(docId);
    }
    if (!checkExpectedGeneration(docId, expectedGeneration)) {
      long current = generations.getOrDefault(docId, 1L);
      return renderGenerationMismatch(
          expectedGeneration == null ? current : expectedGeneration, current);
    }
    if (data == null || data.isEmpty()) {
      return renderInvalidArgument("data 不能为空（至少给一个占位符的值）");
    }
    try {
      TemplateFiller.FillResult result = TemplateFiller.fill(doc, data);
      // 模板填充成功（含零命中）均视为文档被原地处理，旧读取快照失效。
      references.clearReadSnapshot(docId);
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("docId", docId);
      out.put("generation", generations.getOrDefault(docId, 1L));
      out.put("placeholdersFilled", result.placeholdersFilled());
      out.put("rowsExpanded", result.rowsExpanded());
      out.put("paragraphsDropped", result.paragraphsDropped());
      out.put("warnings", result.warnings());
      String message =
          "已填充 "
              + result.placeholdersFilled()
              + " 个占位符，复制 "
              + result.rowsExpanded()
              + " 行，删除 "
              + result.paragraphsDropped()
              + " 段"
              + (result.warnings().isEmpty()
                  ? ""
                  : "，警告 " + result.warnings().size() + " 条（缺数据的占位符保留原样）")
              + qualityPostCondition(out, doc);
      return ToolResultRenderer.render(ToolResult.ok(out, message));
    } catch (RuntimeException e) {
      references.clearReadSnapshot(docId);
      return ToolResultRenderer.render(
          ToolResult.fail(
              ToolResultCode.INVALID_ARGUMENT,
              "模板填充异常（文档可能被部分修改，建议 read_document 核对）: " + rootMessage(e)));
    }
  }

  /**
   * 渲染预览：当前文档转 PDF/PNG（LibreOffice headless，只读——不修改文档）。
   *
   * @param docId 文档句柄
   * @param format {@code pdf} 或 {@code png}（png 为首页；默认 pdf）
   * @return 产物路径/格式/大小
   */
  @ToolDef(
      name = "render_preview",
      description =
          "把当前文档渲染成 PDF 或 PNG 供视觉检查（不修改文档）。需要 LibreOffice（soffice），"
              + "路径可用环境变量 NONDOCX_SOFFICE 指定。format=png 只输出首页。"
              + "检查分页/溢出/表格断行等视觉问题时用它。")
  @ToolCapability(
      operation = CapabilityOperation.READ,
      element = "document",
      level = CapabilityLevel.EXPERIMENTAL)
  public String renderPreview(
      @ToolParam(name = "doc_id", description = "文档句柄") @ParamCapability(type = ParamType.STRING)
          String docId,
      @ToolParam(name = "format", description = "渲染格式：pdf（默认）/ png（首页）", required = false)
          @ParamCapability(type = ParamType.STRING)
          String format) {
    Document doc = document(docId);
    if (doc == null) {
      return renderDocNotFound(docId);
    }
    String soffice =
        System.getenv("NONDOCX_SOFFICE") == null ? "soffice" : System.getenv("NONDOCX_SOFFICE");
    Path workDir = Paths.get(System.getProperty("java.io.tmpdir"), "nondocx-render");
    try {
      RenderPreview.RenderResult result = RenderPreview.render(doc, format, workDir, soffice, 60);
      Map<String, Object> data = new LinkedHashMap<>();
      data.put("docId", docId);
      data.put("file", result.file().toString());
      data.put("format", result.format());
      data.put("bytes", result.bytes());
      String message = "已渲染 " + result.format().toUpperCase() + ": " + result.file();
      return ToolResultRenderer.render(ToolResult.ok(data, message));
    } catch (RenderPreview.RenderException e) {
      return ToolResultRenderer.render(
          ToolResult.fail(ToolResultCode.UNSUPPORTED_FEATURE, "渲染失败: " + e.getMessage()));
    }
  }

  // ==================== 质量 post-condition（P2 收尾） ====================

  /**
   * 写入后的质量 post-condition：10 项检查自动随写结果返回（docs/11 P2「升级成编译器的 post-condition，而不是事后可选检查」），模型无需单独调
   * validate_document 才能看到质量信号。
   *
   * <p>失败项全量放进 {@code data.qualityIssues}（{@code [{name,severity,message}]}，全过不设键）， message
   * 追加摘要。**非阻塞**——写入已发生，检查纯读不回滚；检查自身异常按「无信号」处理， 不污染写结果。error 级罕见；warning 常见于未排版文档（如 seed
   * 无首行缩进——不是本次编辑 之过），摘要里明确「提示性、无需主动修复」，防模型看到警告就修用户没要的排版。
   *
   * @param data 工具结果 data（失败项写入 {@code qualityIssues}）
   * @param doc 刚写入的活文档
   * @return message 后缀（含前导逗号）
   */
  private String qualityPostCondition(Map<String, Object> data, Document doc) {
    List<Map<String, Object>> failed = new ArrayList<>();
    try {
      for (QualityCheckTools.CheckResult cr : qualityCheck.runAllChecks(doc)) {
        if (cr.passed()) {
          continue;
        }
        if ("toc".equals(cr.name())) {
          // toc 未过的语义是「有标题但没插目录」——内容完整性建议，不是写质量信号；
          // 每次带标题的 create 都会触发，进 post-condition 就是恒定噪音。要看它走 validate_document。
          continue;
        }
        Map<String, Object> issue = new LinkedHashMap<>();
        issue.put("name", cr.name());
        issue.put("severity", cr.severity());
        issue.put("message", cr.message());
        failed.add(issue);
      }
    } catch (RuntimeException ignored) {
      // 质检自身崩溃不应影响写结果：按「无信号」处理
    }
    if (failed.isEmpty()) {
      return "，质量检查通过";
    }
    data.put("qualityIssues", failed);
    List<String> names = new ArrayList<>();
    for (Map<String, Object> issue : failed) {
      names.add(String.valueOf(issue.get("name")));
    }
    return "，质量检查 " + failed.size() + " 项未过（" + String.join("/", names) + "，提示性：除非用户要求排版规范，无需主动修复）";
  }
}
