package io.github.nondirectional.docx.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 锁定 Demo 消息渲染的三层信息结构与实时/回放权威轮末口径一致性。 */
class MessageRenderingContractTest {

  private static final Path APP_JS = Path.of("src", "main", "resources", "static", "app.js");
  private static final Path STYLE_CSS = Path.of("src", "main", "resources", "static", "style.css");
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void rendersChatBubbleExecutionCardAndCollapsedTrace() throws Exception {
    String app = Files.readString(APP_JS, StandardCharsets.UTF_8);
    String css = Files.readString(STYLE_CSS, StandardCharsets.UTF_8);

    assertTrue(app.contains("className = 'msg assistant empty'"));
    assertTrue(app.contains("className = 'execution-card'"));
    assertTrue(app.contains("查看执行过程（"));
    assertTrue(app.contains("run.reply += data.delta || ''"));
    assertTrue(app.contains("if (data.message) run.reply = data.message;"));
    assertTrue(app.contains("card.open = false"));
    // 2026-07-17：质检改为意图复审，前端解析 review_intent 的 <verdict>+<diff> 三态结论
    assertTrue(app.contains("parseReviewReport"));
    assertTrue(app.contains("reviewVerdictMeta"));
    assertTrue(app.contains("review-verdict"));
    assertTrue(app.contains("quality-stats"));
    assertTrue(app.contains("buildTraceSteps"));
    assertTrue(app.contains("查看参数和返回值"));
    assertTrue(app.contains("查看模型原始日志"));
    assertTrue(css.contains(".execution-card"));
    assertTrue(css.contains(".execution-step.active .step-icon"));
    assertTrue(css.contains(".quality-stats"));
    assertTrue(css.contains(".review-verdict"));
    assertTrue(css.contains(".trace-step"));
    assertTrue(css.contains(".trace-panel"));
  }

  @Test
  void doesNotRenderLegacyTimelineStructure() throws Exception {
    String app = Files.readString(APP_JS, StandardCharsets.UTF_8);
    String css = Files.readString(STYLE_CSS, StandardCharsets.UTF_8);

    assertFalse(app.contains("className = 'timeline-run'"));
    assertFalse(css.contains(".timeline-run"));
    assertFalse(css.contains(".tool-call"));
    // 2026-07-17：旧的规则质检 JSON 解析（parseQualityReport/10项标签）已移除，改为复审三态
    assertFalse(app.contains("parseQualityReport"));
    assertFalse(app.contains("QUALITY_CHECK_LABELS"));
    assertFalse(app.contains("appendQualityStat"));
  }

  @Test
  void isReadonlyToolMatchesJavaBridgeExactly() throws Exception {
    JsonNode result = runNodeReducerScript();
    JsonNode readonly = result.get("readonly");
    assertNotNull(readonly);
    assertTrue(readonly.size() >= 15);
    for (JsonNode entry : readonly) {
      String name = entry.get("name").asText();
      assertEquals(
          AgentBridge.isReadonly(name),
          entry.get("js").asBoolean(),
          "前端 isReadonlyTool 与后端不一致: " + name);
    }
  }

  /**
   * 用 Node 内置 {@code vm} 在最小 DOM stub 环境加载真实 {@code app.js}，同一驱动脚本分别走 {@code
   * handleSseFrame}（实时，replay=false）与 JSONL {@code split('\n') + JSON.parse +
   * reduceTimelineEvent(obj, true)}（回放）， 逐组断言 {@code run.result}、{@code
   * executionSummary(run)}、{@code run.status}、各步骤 status/detail 完全一致且符合设计 §5.3 文案。
   */
  @Test
  void realtimeAndReplayRenderIdenticalAuthoritativeOutcomes() throws Exception {
    JsonNode result = runNodeReducerScript();
    JsonNode scenarios = result.get("scenarios");
    assertNotNull(scenarios);
    assertTrue(scenarios.size() >= 10, "场景数不足: " + scenarios.size());

    for (JsonNode sc : scenarios) {
      String name = sc.get("name").asText();
      JsonNode live = sc.get("live");
      JsonNode replay = sc.get("replay");
      assertEquals(live, replay, "实时与回放结果不一致 [" + name + "]: live=" + live + " replay=" + replay);

      String resultText = live.get("result").asText();
      String summary = live.get("summary").asText();
      String status = live.get("status").asText();
      JsonNode steps = live.get("steps");
      JsonNode saveStep = stepById(steps, "save");
      JsonNode editStep = stepById(steps, "edit");
      JsonNode qualityStep = stepById(steps, "quality");
      assertNotNull(saveStep, "缺 save 步骤: " + name);
      assertFalse("已完成保存".equals(qualityStep.get("detail").asText()), "quality 步骤不得写已完成保存");

      switch (name) {
        case "consult-noop-old":
        case "consult-noop-new":
          assertEquals("completed", status, name);
          assertTrue(resultText.contains("本轮未写入文档"), resultText);
          assertFalse(resultText.contains("保存失败"), resultText);
          assertTrue(summary.contains("本轮未写入文档") && !summary.contains("纯咨询"), summary);
          assertEquals("done", saveStep.get("status").asText(), name);
          assertEquals("未写入，无需保存", saveStep.get("detail").asText(), name);
          assertEquals(Boolean.FALSE, live.get("changed").asBoolean());
          break;
        case "noop-rejected-failed-hasWrite":
        case "noop-rolledback-failed-hasWrite":
          assertEquals("completed", status, name);
          assertEquals("本轮未写入文档，编辑未生效", resultText);
          assertFalse(resultText.contains("保存失败"), resultText);
          assertFalse(summary.contains("纯咨询") || summary.contains("保存失败"), summary);
          assertEquals("done", saveStep.get("status").asText(), "noop 时 save 步骤不得标 failed");
          assertEquals("done", editStep.get("status").asText());
          assertEquals(Boolean.FALSE, live.get("changed").asBoolean());
          break;
        case "noop-unknown":
          assertEquals("completed", status);
          assertTrue(resultText.contains("本轮未写入文档") && resultText.contains("待核对"), resultText);
          assertFalse(resultText.contains("保存失败"));
          break;
        case "saved-failed-mixed":
          assertEquals("completed", status);
          assertEquals("已保存成功的修改，另有操作失败", resultText);
          assertEquals("done", saveStep.get("status").asText());
          assertEquals("已保存成功的修改，另有操作失败", saveStep.get("detail").asText());
          assertEquals("部分操作未生效", editStep.get("detail").asText());
          assertEquals("未执行意图复审", qualityStep.get("detail").asText());
          assertEquals(Boolean.TRUE, live.get("changed").asBoolean());
          break;
        case "saved-unknown":
          assertEquals("completed", status);
          assertTrue(resultText.contains("已保存") && resultText.contains("待核对"), resultText);
          break;
        case "saved-legacy-no-writeIssue":
          assertEquals("completed", status);
          assertEquals("文档已保存", resultText);
          assertEquals("none", live.get("writeIssue").asText());
          break;
        case "cancelled":
          assertEquals("cancelled", status);
          assertTrue(resultText.contains("未保存"), resultText);
          assertEquals(Boolean.FALSE, live.get("changed").asBoolean());
          break;
        case "rolled_back":
          assertEquals("rolled_back", status);
          assertTrue(resultText.contains("未保存"), resultText);
          assertEquals(Boolean.FALSE, live.get("changed").asBoolean());
          break;
        case "saved-then-error":
          assertEquals("completed", status, "saved 后 error 帧不得把状态刷成 blocked");
          assertEquals("saved", live.get("outcome").asText());
          assertEquals("done", saveStep.get("status").asText());
          break;
        default:
          throw new AssertionError("未处理场景: " + name);
      }
    }
  }

  private static JsonNode stepById(JsonNode steps, String id) {
    for (JsonNode step : steps) {
      if (id.equals(step.get("id").asText())) return step;
    }
    return null;
  }

  private static JsonNode runNodeReducerScript() throws Exception {
    return CachedNodeResult.get();
  }

  private static final class CachedNodeResult {
    private static JsonNode cached;

    static synchronized JsonNode get() throws Exception {
      if (cached != null) return cached;
      Path appPath = APP_JS.toAbsolutePath().normalize();
      Path driverFile = Files.createTempFile("demo-reducer-driver-", ".js");
      Path runnerFile = Files.createTempFile("demo-reducer-runner-", ".js");
      try {
        Files.writeString(driverFile, DRIVER_JS, StandardCharsets.UTF_8);
        Files.writeString(runnerFile, RUNNER_JS, StandardCharsets.UTF_8);
        ProcessBuilder pb = new ProcessBuilder("node", runnerFile.toString(), appPath.toString());
        pb.environment().put("DRIVER_JS_PATH", driverFile.toAbsolutePath().toString());
        pb.directory(Path.of("").toAbsolutePath().toFile());
        Process process = pb.start();
        byte[] stdout = process.getInputStream().readAllBytes();
        byte[] stderr = process.getErrorStream().readAllBytes();
        boolean finished = process.waitFor(30, TimeUnit.SECONDS);
        assertTrue(finished, "node vm 测试 30 秒超时未结束");
        assertEquals(
            0,
            process.exitValue(),
            "node vm 执行失败 stderr="
                + new String(stderr, StandardCharsets.UTF_8)
                + " stdout="
                + new String(stdout, StandardCharsets.UTF_8));
        cached = MAPPER.readTree(new String(stdout, StandardCharsets.UTF_8));
        assertNotNull(cached, "node 未返回有效 JSON");
        return cached;
      } finally {
        Files.deleteIfExists(driverFile);
        Files.deleteIfExists(runnerFile);
      }
    }
  }

  private static final String RUNNER_JS =
      String.join(
          "\n",
          "const fs = require('fs');",
          "const vm = require('vm');",
          "function makeEl(tag) {",
          "  return {",
          "    tagName: String(tag || 'div').toUpperCase(),",
          "    className: '', textContent: '', innerHTML: '', value: '', type: '',",
          "    disabled: false, hidden: false, open: false, files: [],",
          "    style: {}, dataset: {}, scrollTop: 0, scrollHeight: 0, children: [],",
          "    classList: { add() {}, remove() {}, toggle() {}, contains() { return false; } },",
          "    addEventListener() {}, removeEventListener() {},",
          "    appendChild(c) { this.children.push(c); return c; },",
          "    append(...cs) { for (const c of cs) this.children.push(c); },",
          "    remove() {}, click() {}, focus() {}, setAttribute() {}, getAttribute() { return null; },",
          "  };",
          "}",
          "const elements = new Map();",
          "const documentStub = {",
          "  getElementById(id) { if (!elements.has(id)) elements.set(id, makeEl('div')); return elements.get(id); },",
          "  createElement(tag) { return makeEl(tag); },",
          "  querySelector() { return makeEl('div'); },",
          "  querySelectorAll() { return []; },",
          "  addEventListener() {}, body: makeEl('body'),",
          "};",
          "const sandbox = {",
          "  document: documentStub,",
          "  window: { location: { href: 'http://localhost:8080/' }, addEventListener() {} },",
          "  URL, TextDecoder,",
          "  fetch: () => Promise.resolve({ ok: false, json: async () => ({}), text: async () => '' }),",
          "  console: { log() {}, warn() {}, error() {} },",
          "  setTimeout, clearTimeout, setInterval, clearInterval,",
          "  FormData: class { append() {} },",
          "};",
          "const ctx = vm.createContext(sandbox);",
          "const appSource = fs.readFileSync(process.argv[2], 'utf8');",
          "const driverSource = fs.readFileSync(process.env.DRIVER_JS_PATH, 'utf8');",
          "vm.runInContext(appSource, ctx, { filename: 'app.js' });",
          "const result = vm.runInContext(driverSource, ctx, { filename: 'driver.js' });",
          "process.stdout.write(JSON.stringify(result));",
          "");

  private static final String DRIVER_JS =
      String.join(
          "\n",
          "refreshFromBackend = async function () {};",
          "const readonlyNames = ['current_document', 'describe_capabilities', 'get_subagent_result',",
          "  'steer_subagent', 'view_stats', 'read_document', 'validate_document', 'render_preview',",
          "  'review_intent', 'check_quality', 'edit_document', 'create_document', 'fill_template',",
          "  'insert_paragraph', 'some_future_tool'];",
          "const readonly = readonlyNames.map(n => ({ name: n, js: isReadonlyTool(n) }));",
          "function snapshot(run) {",
          "  return {",
          "    result: run.result, summary: executionSummary(run), status: run.status, outcome: run.outcome,",
          "    writeIssue: run.writeIssue, changed: !!run.changed,",
          "    steps: ['read', 'edit', 'quality', 'save'].map(id => ({ id, status: run.steps[id].status, detail: run.steps[id].detail })),",
          "  };",
          "}",
          "function oc(turnId, status, extra) {",
          "  return Object.assign({ type: 'edit_outcome', turnId, status, changed: status === 'saved', qualityReport: '', error: '' }, extra || {});",
          "}",
          "function ts(turnId, tool) { return { type: 'trace', turnId, agent: 'DocumentAgent', event: 'tool_start', tool, arguments: '{}' }; }",
          "const scenarios = [",
          "  { name: 'consult-noop-old', turnId: 't1', events: [ts('t1', 'view_stats'), oc('t1', 'noop')] },",
          "  { name: 'consult-noop-new', turnId: 't2', events: [ts('t2', 'read_document'), oc('t2', 'noop', { writeIssue: 'none' })] },",
          "  { name: 'noop-rejected-failed-hasWrite', turnId: 't3', events: [ts('t3', 'edit_document'), oc('t3', 'noop', { writeIssue: 'failed', error: '本轮编辑未生效' })] },",
          "  { name: 'noop-rolledback-failed-hasWrite', turnId: 't4', events: [ts('t4', 'edit_document'), ts('t4', 'edit_document'), oc('t4', 'noop', { writeIssue: 'failed' })] },",
          "  { name: 'noop-unknown', turnId: 't5', events: [ts('t5', 'edit_document'), oc('t5', 'noop', { writeIssue: 'unknown' })] },",
          "  { name: 'saved-failed-mixed', turnId: 't6', events: [ts('t6', 'edit_document'), oc('t6', 'saved', { writeIssue: 'failed' })] },",
          "  { name: 'saved-unknown', turnId: 't7', events: [ts('t7', 'edit_document'), oc('t7', 'saved', { writeIssue: 'unknown' })] },",
          "  { name: 'saved-legacy-no-writeIssue', turnId: 't8', events: [ts('t8', 'edit_document'), oc('t8', 'saved')] },",
          "  { name: 'cancelled', turnId: 't9', events: [ts('t9', 'edit_document'), oc('t9', 'cancelled', { writeIssue: 'none', error: '用户已取消，未保存修改' })] },",
          "  { name: 'rolled_back', turnId: 't10', events: [ts('t10', 'edit_document'), oc('t10', 'rolled_back', { error: '保存失败：磁盘满；未保存改动已恢复' })] },",
          "  { name: 'saved-then-error', turnId: 't11', events: [ts('t11', 'edit_document'), oc('t11', 'saved', { writeIssue: 'none' }), { type: 'error', turnId: 't11', message: '保存成功后通知异常提示' }] },",
          "];",
          "const outScenarios = [];",
          "for (const sc of scenarios) {",
          "  timelineRuns.clear(); messagesEl.innerHTML = ''; pendingTurnUserEl = null;",
          "  for (const ev of sc.events) handleSseFrame('data: ' + JSON.stringify(ev));",
          "  const live = snapshot(timelineRuns.get(sc.turnId));",
          "  timelineRuns.clear(); messagesEl.innerHTML = ''; pendingTurnUserEl = null;",
          "  const jsonl = sc.events.map(e => JSON.stringify(e)).join('\\n');",
          "  for (const line of jsonl.split('\\n')) {",
          "    if (!line.trim()) continue;",
          "    reduceTimelineEvent(JSON.parse(line), true);",
          "  }",
          "  const replay = snapshot(timelineRuns.get(sc.turnId));",
          "  outScenarios.push({ name: sc.name, live, replay });",
          "}",
          "({ readonly, scenarios: outScenarios });",
          "");
}
