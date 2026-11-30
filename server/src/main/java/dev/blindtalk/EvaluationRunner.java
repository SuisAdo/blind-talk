package dev.blindtalk;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 早期预置样本的演示评估入口，目前仅允许 demo 固定诊断。
 * 用于查看原有规则样本表现；有真实归属、预算和恢复要求的评测应走 EvaluationCli。
 */
@Component
@Order(100)
@ConditionalOnProperty(name = "blind.evaluate", havingValue = "true")
public class EvaluationRunner implements ApplicationRunner {
  public record Sample(
      String id,
      String questionId,
      String answer,
      String expectedProbe,
      String expectedVerdict,
      String labelStatus) {}

  private final Catalog catalog;
  private final Providers providers;
  private final JdbcTemplate db;
  private final String output;

  public EvaluationRunner(
      Catalog catalog,
      Providers providers,
      JdbcTemplate db,
      @Value("${blind.evaluation-output:.data/evaluation.json}") String output) {
    this.catalog = catalog;
    this.providers = providers;
    this.db = db;
    this.output = output;
  }

  @Override
  public void run(ApplicationArguments args) throws Exception {
    if(!providers.demo())throw Support.bad("旧预标注评估仅保留 demo；远程调用请使用真实归属的 evaluation-command 工具");
    // Seed ordering is explicit because evaluation must see the complete catalog.
    catalog.run(args);
    var results = new ArrayList<Map<String, Object>>();
    int matches = 0, modelMatches = 0, verdicts = 0, valid = 0, baseline = 0;
    try (var input = new ClassPathResource("evaluation.json").getInputStream()) {
      for (Sample sample : Support.JSON.readValue(input, Sample[].class)) {
        long started = System.currentTimeMillis();
        var row = new LinkedHashMap<String, Object>();
        row.put("id", sample.id());
        row.put("expectedProbe", sample.expectedProbe());
        row.put("labelStatus", sample.labelStatus());
        if ("mechanism".equals(sample.expectedProbe())) baseline++;
        try {
          var question = catalog.get(sample.questionId());
          var diagnosis =
              Providers.demonstration(question,sample.answer());
          Providers.validate(question, sample.answer(), diagnosis);
          valid++;
          var decision = FollowupPolicy.select(question, "MAIN", diagnosis, FollowupPolicy.Context.empty());
          if (sample.expectedProbe().equals(decision.selectedPromptId())) matches++;
          if (sample.expectedProbe().equals(diagnosis.followupId())) modelMatches++;
          if (sample.expectedVerdict().equals(diagnosis.findings().getFirst().verdict()))
            verdicts++;
          row.put("diagnosis", diagnosis);
          row.put("routingDecision", decision);
        } catch (Exception e) {
          row.put("error", e.getClass().getSimpleName());
        }
        row.put("elapsedMs", System.currentTimeMillis() - started);
        results.add(row);
      }
    }
    var report = new LinkedHashMap<String, Object>();
    report.put("mode", providers.demo() ? "demo" : "remote");
    report.put("labelStatus", "provisional_requires_human_review");
    report.put("sampleCount", results.size());
    report.put("validEvidence", valid);
    report.put("matchingProbe", matches);
    report.put("modelMatchingProbe", modelMatches);
    report.put("matchingVerdict", verdicts);
    report.put("fixedProbeBaseline", baseline);
    report.put(
        "externalCallCount",
        0);
    report.put("legacyDemoOnly",true);
    report.put("samples", results);
    Path path = Path.of(output).toAbsolutePath();
    Files.createDirectories(path.getParent());
    Files.writeString(path, Support.json(report));
    System.out.println("Evaluation saved to " + path);
  }
}
