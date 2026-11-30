package dev.blindtalk;

import static org.assertj.core.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 不依赖数据库的术语提示与追问策略单元测试。
 * 检查原文保持、否定和错误因果边界，以及重复追问约束；不是模型准确率评估。
 */
class DiagnosticGuidanceTest {
  final Catalog.Question question = new Catalog.Question("volatile-v1", "volatile", "并发",
      List.of("可见性与原子性", "读改写交错"), "reference", List.of(),
      List.of(new Catalog.Probe("mechanism", "读到5后写回", "reference"),
          new Catalog.Probe("solution", "如何解决", "reference")),
      new Catalog.Probe("transfer", "库存", "reference"));
  final String raw = "两个县程都读到5，分别加一写回6，丢掉一次更新。";
  Providers.Diagnosis result(String mechanism, String suggested) {
    return new Providers.Diagnosis(List.of(
        new Providers.Finding("可见性与原子性", "MISSING", raw),
        new Providers.Finding("读改写交错", mechanism, raw)), suggested, "feedback", "fixture", "v3");
  }
  @Test void terminologyOnlySuggestsAndPreservesRawOffsets() {
    var hint = TranscriptHints.forAudio(question, raw).hints().getFirst();
    assertThat(raw.substring(hint.start(), hint.end())).isEqualTo(hint.original());
    assertThat(hint.candidate()).isEqualTo("线程");
    assertThat(raw).contains("县程").contains("5").contains("6");
  }
  @Test void namesAndPlacesAreNotRewritten() {
    for (String answer : List.of("县程是业务类名", "名为县程的类", "我去了县城", "两个线程读到5"))
      assertThat(TranscriptHints.forAudio(question, answer).hints()).isEmpty();
  }
  @Test void correctedSpellingCannotBeQuotedAsRawEvidence() {
    var fabricated = new Providers.Diagnosis(List.of(new Providers.Finding("读改写交错", "CORRECT", raw.replace("县程", "线程"))), "solution", "feedback", "fixture", "v3");
    assertThatThrownBy(() -> Providers.validate(question, raw, fabricated)).isInstanceOf(IllegalArgumentException.class);
  }
  @Test void coveredMechanismDoesNotRequireOverallMastery() {
    var decision = FollowupPolicy.select(question, "MAIN", result("CORRECT", "mechanism"), FollowupPolicy.Context.empty());
    assertThat(decision.selectedPromptId()).isEqualTo("solution");
    assertThat(decision.reason()).isEqualTo("ALREADY_COVERED");
    assertThat(decision.suggestedFollowupId()).isEqualTo("mechanism");
  }
  @Test void wrongOrUncertainMechanismStillAllowsClarification() {
    for (String verdict : List.of("WRONG", "UNCERTAIN", "MISSING"))
      assertThat(FollowupPolicy.select(question, "MAIN", result(verdict, "mechanism"), FollowupPolicy.Context.empty()).selectedPromptId()).isEqualTo("mechanism");
  }
  @Test void contradictoryFindingsDoNotSuppressClarification() {
    var findings = List.of(new Providers.Finding("读改写交错", "CORRECT", raw), new Providers.Finding("读改写交错", "WRONG", raw));
    var result = new Providers.Diagnosis(findings, "mechanism", "feedback", "fixture", "v3");
    assertThat(FollowupPolicy.select(question, "MAIN", result, FollowupPolicy.Context.empty()).selectedPromptId()).isEqualTo("mechanism");
  }
  @Test void usedAndCoveredQuestionsAreExcludedTogether() {
    var context = new FollowupPolicy.Context(TranscriptHints.none(), List.of("solution"), List.of("读改写交错"));
    var decision = FollowupPolicy.select(question, "PROBE", result("MISSING", "mechanism"), context);
    assertThat(decision.reason()).isEqualTo("NO_NEW_PROBE");
    assertThat(decision.selectedPromptId()).isEqualTo("transfer");
  }
  @Test void explicitWrongAnswerReopensPreviouslyCoveredCheckpoint() {
    var context = new FollowupPolicy.Context(TranscriptHints.none(), List.of(), List.of("读改写交错"));
    assertThat(FollowupPolicy.select(question, "MAIN", result("WRONG", "mechanism"), context).selectedPromptId()).isEqualTo("mechanism");
  }
  @Test void probeLimitIsNotAMasteryClaim() {
    var context = new FollowupPolicy.Context(TranscriptHints.none(), List.of("mechanism", "solution"), List.of());
    assertThat(FollowupPolicy.select(question, "PROBE", result("WRONG", "mechanism"), context).reason()).isEqualTo("PROBE_LIMIT");
  }
  @Test void omittedCheckpointCannotTriggerMasteryTransfer() {
    var partial = new Providers.Diagnosis(List.of(new Providers.Finding("读改写交错", "CORRECT", raw)), "transfer", "feedback", "fixture", "v3");
    assertThat(FollowupPolicy.select(question, "MAIN", partial, FollowupPolicy.Context.empty()).selectedPromptId()).isEqualTo("solution");
  }
  @Test void correctExecutionFragmentWithWrongConclusionMustBeClarified() {
    var diagnosis = new Providers.Diagnosis(List.of(new Providers.Finding("读改写交错", "CORRECT", raw),
        new Providers.Finding("可见性与原子性", "WRONG", raw)), "solution", "feedback", "fixture", "v4");
    var decision = FollowupPolicy.select(question, "MAIN", diagnosis, FollowupPolicy.Context.empty());
    assertThat(decision.selectedPromptId()).isEqualTo("mechanism");
    assertThat(decision.reason()).isEqualTo("WRONG_CONCEPT");
  }
}
