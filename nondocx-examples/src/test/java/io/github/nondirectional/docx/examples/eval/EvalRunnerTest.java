package io.github.nondirectional.docx.examples.eval;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.nondirectional.docx.toolkit.result.ToolResultParser;
import org.junit.jupiter.api.Test;

class EvalRunnerTest {

  @Test
  void exposedToolCountMatchesDemoSurfaceWithoutSkills() {
    // 57 个普通工具 + 1 个只读复审 SubAgent；不含 6 条 Skill。
    assertThat(EvalRunner.exposedToolCount()).isEqualTo(58);
  }

  @Test
  void compilerSurfaceExposesEightEntriesOnly() {
    // compiler 面 = current_document + create/read/validate/edit_document
    // + fill_template + render_preview + 1 个只读复审 SubAgent（P2 收尾后 6→8）。
    // 工具数从 58 收敛到 8 是「文档 IR + 编译器」路线的核心假设，必须锁死。
    assertThat(EvalRunner.compilerToolCount()).isEqualTo(8);
  }

  @Test
  void compilerPromptTeachesFullAnchorsAndReadWriteReloadFlow() throws Exception {
    java.lang.reflect.Field field = EvalRunner.class.getDeclaredField("COMPILER_SYSTEM_PROMPT");
    field.setAccessible(true);
    String prompt = (String) field.get(null);

    assertThat(prompt).contains("pN@16位").contains("dry_run=true").contains("dry_run=false");
    assertThat(prompt).contains("重新 read_document").contains("max_chars").contains("省略 anchor");
    assertThat(prompt).contains("stale_ref").contains("invalid_ref");
    assertThat(prompt).doesNotContain("<!-- pN -->").doesNotContain("pN/tN 短 ID");
  }

  @Test
  void currentDocumentToolReturnsParsedDocId() {
    EvalRunner.CurrentDocumentTool tool = new EvalRunner.CurrentDocumentTool("doc-1");

    String raw = tool.currentDocument();
    ToolResultParser.Snapshot parsed = ToolResultParser.parse(raw);

    assertThat(parsed).isNotNull();
    assertThat(parsed.success()).isTrue();
    assertThat(parsed.dataText()).isEqualTo("doc-1");
  }
}
