package dev.blindtalk;

import java.util.*;

/**
 * 诊断之后的后端追问裁决，结合库存题、已问问题和已覆盖考查点限制重复追问。
 * 保留模型建议与最终选择的区别；当前部分约束针对 volatile 题，说明一个机制不等于掌握全部考查点。
 */
public final class FollowupPolicy {
  public record Context(TranscriptHints.Result transcriptHints, List<String> usedFollowupIds,
                        List<String> coveredCheckpoints) {
    public static Context empty() { return new Context(TranscriptHints.none(), List.of(), List.of()); }
  }
  public record Decision(String version, String suggestedFollowupId, String selectedPromptId,
                         String reason, String message, List<String> excludedPromptIds) {}

  public static List<String> coverage(List<String> previous, Providers.Diagnosis diagnosis) {
    var covered = new LinkedHashSet<>(previous);
    var grouped = new LinkedHashMap<String, Set<String>>();
    for (var f : diagnosis.findings()) grouped.computeIfAbsent(f.checkpoint(), key -> new HashSet<>()).add(f.verdict());
    grouped.forEach((checkpoint, verdicts) -> {
      if (verdicts.equals(Set.of("CORRECT"))) covered.add(checkpoint);
      else if (verdicts.contains("WRONG") || verdicts.contains("CORRECT")) covered.remove(checkpoint);
    });
    return List.copyOf(covered);
  }

  public static Decision select(Catalog.Question question, String kind, Providers.Diagnosis diagnosis, Context context) {
    var used = context.usedFollowupIds();
    var excluded = new LinkedHashSet<>(used);
    boolean wrongConcept = "volatile-v1".equals(question.id())
        && diagnosis.findings().stream().anyMatch(f -> "WRONG".equals(f.verdict()));
    boolean mechanismCovered = "volatile-v1".equals(question.id())
        && !wrongConcept && coverage(context.coveredCheckpoints(), diagnosis).contains("读改写交错");
    if (mechanismCovered) excluded.add("mechanism");
    String selected, reason, message;
    if ("TRANSFER".equals(kind)) {
      selected = "complete"; reason = "COMPLETED"; message = "变式已完成，保留本次诊断与复练记录。";
    } else if (used.size() >= 2) {
      selected = question.transfer().id(); reason = "PROBE_LIMIT"; message = "已完成两次追问，接下来换个场景验证；这不代表所有考查点均已掌握。";
    } else if ("transfer".equals(diagnosis.followupId())
        && coverage(context.coveredCheckpoints(), diagnosis).containsAll(question.checkpoints())) {
      selected = question.transfer().id(); reason = "ALL_CORRECT"; message = "本轮考查点判断通过，接下来用变式验证。";
    } else if (wrongConcept && !used.contains("mechanism")) {
      selected = "mechanism"; reason = "WRONG_CONCEPT"; message = "本轮仍有明确错误，先用两个线程的执行过程核对结论。";
    } else {
      var candidates = question.probes().stream().filter(p -> !excluded.contains(p.id())).toList();
      var next = candidates.stream().filter(p -> p.id().equals(diagnosis.followupId())).findFirst()
          .orElse(candidates.isEmpty() ? null : candidates.getFirst());
      if (next == null) {
        selected = question.transfer().id(); reason = "NO_NEW_PROBE"; message = "现有追问已使用或覆盖，改用变式继续验证，尚未确认的缺口仍保留。";
      } else {
        selected = next.id();
        reason = "transfer".equals(diagnosis.followupId()) ? "INCOMPLETE_COVERAGE"
            : used.contains(diagnosis.followupId()) ? "ALREADY_ASKED"
            : mechanismCovered && "mechanism".equals(diagnosis.followupId()) ? "ALREADY_COVERED" : "MODEL_SUGGESTION";
        message = "ALREADY_COVERED".equals(reason) ? "你已说明读改写交错过程，下一问转向尚未说明的解决方法。"
            : "ALREADY_ASKED".equals(reason) ? "这道追问已答过，接下来检查另一个缺口。" : "根据本轮诊断继续检查理解缺口。";
      }
    }
    return new Decision("followup-v2", diagnosis.followupId(), selected, reason, message, List.copyOf(excluded));
  }
  private FollowupPolicy() {}
}
