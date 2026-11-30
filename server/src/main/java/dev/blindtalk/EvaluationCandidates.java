package dev.blindtalk;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/**
 * 评测专用的候选身份与执行顺序，供台账固定计划和执行器选择策略。
 * 对照组共用同一冻结输入，基线关闭后期术语和覆盖规则，仍保留生产安全校验。
 */
final class EvaluationCandidates {
  static final String BASELINE = "baseline-guidance-off";
  static final String CURRENT = "current";
  static final String ASR = "asr-replay";

  static Map<String, Map<String, String>> versions() {
    return Map.of(
        BASELINE, Map.of("prompt", "evaluation-baseline-prompt-v1", "routing", "evaluation-baseline-routing-v1"),
        CURRENT, Map.of("prompt", "diagnose-v4 / diagnose-review-v4", "routing", "followup-v2"));
  }

  static boolean audio(JsonNode source) {
    return "AUDIO".equals(source.path("sourceType").asText());
  }

  static Comparator<Map<String, Object>> order(JsonNode plan) {
    String seed = plan.path("orderSeed").asText("20261111");
    if (!"seeded-alternating-arms-v1".equals(plan.path("executionOrder").asText())) {
      return Comparator.comparing(unit -> Support.hash(seed + ":" + unit.get("case_id")
          + ":" + unit.get("candidate_id") + ":" + unit.get("repetition")));
    }
    var keys = new ArrayList<String>();
    for (var sample : plan.path("cases")) {
      for (int repetition = 1; repetition <= plan.path("repetitions").asInt(); repetition++) {
        keys.add(Support.hash(seed + ":" + sample.path("caseId").asText() + ":" + repetition));
      }
    }
    keys.sort(String::compareTo);
    var baselineFirstKeys = new HashSet<String>();
    for (int i = 0; i < keys.size(); i += 2) baselineFirstKeys.add(keys.get(i));
    return Comparator.<Map<String, Object>, Boolean>comparing(unit -> "ASR".equals(unit.get("stage")))
        .thenComparing(unit -> pairOrder(seed, unit))
        .thenComparingInt(unit -> {
          boolean baselineFirst = baselineFirstKeys.contains(pairOrder(seed, unit));
          return BASELINE.equals(unit.get("candidate_id")) == baselineFirst ? 0 : 1;
        })
        .thenComparing(unit -> (String) unit.get("id"));
  }

  private static String pairOrder(String seed, Map<String, Object> unit) {
    return Support.hash(seed + ":" + unit.get("case_id") + ":" + unit.get("repetition"));
  }

  static FollowupPolicy.Decision baselineRoute(Catalog.Question question, String kind,
      Providers.Diagnosis diagnosis, FollowupPolicy.Context guidance) {
    List<String> used = guidance.usedFollowupIds();
    String suggested = diagnosis.followupId();
    String selected;
    if ("TRANSFER".equals(kind)) selected = "complete";
    else if (used.size() >= 2 || "transfer".equals(suggested)) selected = question.transfer().id();
    else {
      var candidates = question.probes().stream().map(Catalog.Probe::id).filter(id -> !used.contains(id)).toList();
      selected = candidates.contains(suggested) ? suggested : candidates.isEmpty() ? question.transfer().id() : candidates.getFirst();
    }
    return new FollowupPolicy.Decision("evaluation-baseline-routing-v1", suggested, selected,
        "BASELINE_MODEL_SUGGESTION", "评测基线按模型建议及已有追问次数选题。", used);
  }

  private EvaluationCandidates() {}
}
