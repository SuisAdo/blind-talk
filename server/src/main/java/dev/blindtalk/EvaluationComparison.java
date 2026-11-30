package dev.blindtalk;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/**
 * 计算同输入的候选配对覆盖、差异和 ASR 字符错误率。
 * 由报告快照调用汇总，只输出计数和状态，不输出回答、人工参照或重转写全文。
 */
final class EvaluationComparison {
  static int[] normalized(String text) {
    return text.codePoints().filter(c -> !Character.isWhitespace(c) && !Character.isSpaceChar(c)
        && "，。！？；：、,.!?;:“”‘’\"'（）()《》".indexOf(c) < 0)
        .map(c -> c >= 'A' && c <= 'Z' ? c + ('a' - 'A') : c).toArray();
  }

  private static int edits(int[] reference, int[] observed) {
    int[] row = new int[reference.length + 1];
    for (int j = 0; j < row.length; j++) row[j] = j;
    for (int i = 0; i < observed.length; i++) {
      int previousDiagonal = row[0];
      row[0] = i + 1;
      for (int j = 1; j < row.length; j++) {
        int previous = row[j];
        row[j] = Math.min(previousDiagonal + (reference[j - 1] == observed[i] ? 0 : 1),
            1 + Math.min(row[j - 1], previous));
        previousDiagonal = previous;
      }
    }
    return row[reference.length];
  }

  static Map<String, Object> asr(String reference, String original, String replay, String audioHash) {
    int[] normalizedReference = normalized(reference);
    if (normalizedReference.length == 0) throw new IllegalArgumentException("空的人工转写参照");
    return Map.of("audioHash", audioHash, "replayHash", Support.hash(replay), "normalization", "cer-v1",
        "referenceCharacters", normalizedReference.length,
        "originalEdits", edits(normalizedReference, normalized(original)),
        "replayEdits", edits(normalizedReference, normalized(replay)));
  }

  private record Key(String caseId, int repetition) {}
  private record Outcome(boolean routeHit, boolean modelHit, String route) {}

  static Map<String, Object> pairs(JsonNode plan, List<Map<String, Object>> units,
      boolean eligible, Set<String> integrityFailures) {
    var grouped = new HashMap<Key, Map<String, Map<String, Object>>>();
    for (var unit : units) {
      if (!"DIAGNOSE".equals(unit.get("stage"))) continue;
      var key = new Key((String) unit.get("case_id"), ((Number) unit.get("repetition")).intValue());
      grouped.computeIfAbsent(key, ignored -> new HashMap<>()).put((String) unit.get("candidate_id"), unit);
    }
    var rows = new ArrayList<Map<String, Object>>();
    var bySplit = new TreeMap<String, int[]>();
    var routesByCase = new HashMap<String, Map<String, List<String>>>();
    int complete = 0, baselineOnly = 0, currentOnly = 0, bothHit = 0, neitherHit = 0, differentRoute = 0;
    int baselineModelHits = 0, currentModelHits = 0;
    for (var item : plan.path("cases")) {
      String caseId = item.path("caseId").asText();
      for (int repetition = 1; repetition <= plan.path("repetitions").asInt(); repetition++) {
        var arms = grouped.getOrDefault(new Key(caseId, repetition), Map.of());
        var baseline = arms.get(EvaluationCandidates.BASELINE);
        var current = arms.get(EvaluationCandidates.CURRENT);
        String split = item.path("split").asText("UNSET");
        var baseScore = outcome(baseline, eligible, integrityFailures);
        var currentScore = outcome(current, eligible, integrityFailures);
        int[] splitCounts = bySplit.computeIfAbsent(split, ignored -> new int[2]);
        splitCounts[0]++;
        boolean ready = baseScore != null && currentScore != null
            && Objects.equals(baseline.get("input_hash"), current.get("input_hash"));
        rows.add(Map.of("caseId", caseId, "repetition", repetition, "split", split,
            "baselineState", state(baseline), "currentState", state(current), "complete", ready));
        if (!ready) continue;
        splitCounts[1]++;
        complete++;
        if (baseScore.routeHit() && currentScore.routeHit()) bothHit++;
        else if (baseScore.routeHit()) baselineOnly++;
        else if (currentScore.routeHit()) currentOnly++;
        else neitherHit++;
        if (baseScore.modelHit()) baselineModelHits++;
        if (currentScore.modelHit()) currentModelHits++;
        if (!baseScore.route().equals(currentScore.route())) differentRoute++;
        var routes = routesByCase.computeIfAbsent(caseId, ignored -> new TreeMap<>());
        routes.computeIfAbsent(EvaluationCandidates.BASELINE, ignored -> new ArrayList<>()).add(baseScore.route());
        routes.computeIfAbsent(EvaluationCandidates.CURRENT, ignored -> new ArrayList<>()).add(currentScore.route());
      }
    }
    var splits = new TreeMap<String, Object>();
    bySplit.forEach((split, counts) -> splits.put(split, Map.of("plannedPairs", counts[0], "completePairs", counts[1])));
    var repeats = new TreeMap<String, Object>();
    for (String candidate : List.of(EvaluationCandidates.BASELINE, EvaluationCandidates.CURRENT)) {
      int comparable = 0, changed = 0;
      for (var arms : routesByCase.values()) {
        var routes = arms.getOrDefault(candidate, List.of());
        if (routes.size() > 1) {
          comparable++;
          if (new HashSet<>(routes).size() > 1) changed++;
        }
      }
      repeats.put(candidate, Map.of("comparableCases", comparable, "changedRouteCases", changed));
    }
    var answer = new LinkedHashMap<String, Object>();
    answer.put("plannedPairs", rows.size());
    answer.put("completePairs", complete);
    answer.put("incompletePairs", rows.size() - complete);
    answer.put("actualRoute", Map.of("baselineOnlyHit", baselineOnly, "currentOnlyHit", currentOnly,
        "bothHit", bothHit, "neitherHit", neitherHit, "differentRoute", differentRoute));
    answer.put("modelSuggestion", Map.of("baselineHits", baselineModelHits, "currentHits", currentModelHits));
    answer.put("splits", splits);
    answer.put("repeatStability", repeats);
    answer.put("units", rows);
    answer.put("semanticRepeatScoring", "REQUIRES_REVIEW_OF_EACH_CANDIDATE_OUTPUT");
    return answer;
  }

  private static String state(Map<String, Object> unit) {
    return unit == null ? "MISSING" : (String) unit.get("state");
  }

  private static Outcome outcome(Map<String, Object> unit, boolean eligible, Set<String> integrityFailures) {
    if (!eligible || !"SUCCEEDED".equals(state(unit)) || integrityFailures.contains(unit.get("id"))
        || !(unit.get("result_payload") instanceof String json)) return null;
    var saved = Support.read((String) unit.get("case_payload"), JsonNode.class);
    var result = Support.read(json, JsonNode.class);
    String route = result.path("routing").path("selectedPromptId").asText();
    String suggestion = result.path("diagnosis").path("followupId").asText();
    if (route.isBlank() || suggestion.isBlank()) return null;
    var allowed = new HashSet<String>();
    saved.path("source").path("labels").path("allowedFollowupIds").forEach(value -> allowed.add(value.asText()));
    return new Outcome(allowed.contains(route), allowed.contains(suggestion), route);
  }

  static Map<String, Object> asrSummary(List<Map<String, Object>> units, boolean eligible, Set<String> integrityFailures) {
    var rows = new ArrayList<Map<String, Object>>();
    long chars = 0, original = 0, replay = 0;
    int scored = 0;
    for (var unit : units) {
      if (!"ASR".equals(unit.get("stage"))) continue;
      var detail = new LinkedHashMap<String, Object>();
      detail.put("caseId", unit.get("case_id"));
      detail.put("state", unit.get("state"));
      detail.put("errorCode", unit.get("error_code"));
      if (eligible && !integrityFailures.contains(unit.get("id")) && "SUCCEEDED".equals(state(unit))
          && unit.get("result_payload") instanceof String json) {
        var metrics = Support.read(json, JsonNode.class);
        int length = metrics.path("referenceCharacters").asInt();
        int before = metrics.path("originalEdits").asInt(-1), after = metrics.path("replayEdits").asInt(-1);
        if (length > 0 && before >= 0 && after >= 0) {
          detail.put("referenceCharacters", length);
          detail.put("originalEdits", before);
          detail.put("replayEdits", after);
          chars += length;
          original += before;
          replay += after;
          scored++;
        }
      }
      rows.add(detail);
    }
    var summary = new LinkedHashMap<String, Object>();
    summary.put("planned", rows.size());
    summary.put("scored", scored);
    summary.put("referenceCharacters", chars);
    summary.put("originalEdits", original);
    summary.put("replayEdits", replay);
    summary.put("originalCer", chars == 0 ? null : (double) original / chars);
    summary.put("replayCer", chars == 0 ? null : (double) replay / chars);
    summary.put("units", rows);
    return summary;
  }

  private EvaluationComparison() {}
}
