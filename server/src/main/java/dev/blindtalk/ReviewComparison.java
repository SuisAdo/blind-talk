package dev.blindtalk;

import java.util.Map;

/**
 * 初练与复练的证据对照结果，供 Training 会话快照和前端回顾展示。
 * 按同一考查点核对两次判断与原文引文；证据缺失或冲突时保留待确认，不推断已掌握。
 */
public record ReviewComparison(
    String checkpointId, String checkpoint, Evidence initial, Evidence review,
    Outcome outcome, String suggestion) {

  public enum Outcome { IMPROVED, RETAINED, NEEDS_PRACTICE, UNCERTAIN }

  public record Evidence(String prompt, String verdict, String quote) {}

  static ReviewComparison from(
      Catalog.ReviewCheckpoint checkpoint, Map<String, Object> initialTurn,
      Map<String, Object> reviewTurn) {
    var initial = evidence(checkpoint.label(), initialTurn);
    var review = evidence(checkpoint.label(), reviewTurn);
    Outcome outcome;
    String suggestion = null;
    if ("UNCERTAIN".equals(initial.verdict()) || "UNCERTAIN".equals(review.verdict())) {
      outcome = Outcome.UNCERTAIN;
      suggestion = "请用两个请求的执行顺序解释检查库存和扣减的关系，补足判断依据。";
    } else if (!"CORRECT".equals(review.verdict())) {
      outcome = Outcome.NEEDS_PRACTICE;
      suggestion = "再推演两个请求都读到最后一件库存的情况，说明为什么检查和扣减必须一起完成。";
    } else {
      outcome = "CORRECT".equals(initial.verdict()) ? Outcome.RETAINED : Outcome.IMPROVED;
    }
    return new ReviewComparison(checkpoint.id(), checkpoint.label(), initial, review, outcome, suggestion);
  }

  private static Evidence evidence(String checkpoint, Map<String, Object> turn) {
    String prompt = (String) turn.get("prompt_text");
    var unknown = new Evidence(prompt, "UNCERTAIN", null);
    if (!(turn.get("diagnosis") instanceof String json)
        || !(turn.get("transcript") instanceof String transcript)) return unknown;

    try {
      var diagnosis = Support.read(json, Providers.Diagnosis.class);
      if (diagnosis == null || diagnosis.findings() == null) return unknown;
      Evidence evidence = null;
      for (var finding : diagnosis.findings()) {
        if (finding == null || !checkpoint.equals(finding.checkpoint())) continue;
        if (finding.quote() == null || finding.quote().isBlank()
            || !transcript.contains(finding.quote())) continue;
        String verdict = finding.verdict();
        if (!"CORRECT".equals(verdict) && !"MISSING".equals(verdict) && !"WRONG".equals(verdict)
            && !"UNCERTAIN".equals(verdict)) continue;
        if (evidence == null) evidence = new Evidence(prompt, verdict, finding.quote());
        else if (!evidence.verdict().equals(verdict)) return unknown;
      }
      return evidence == null ? unknown : evidence;
    } catch (IllegalArgumentException ignored) {
      return unknown;
    }
  }
}
