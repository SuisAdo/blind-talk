package dev.blindtalk;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 本机评测维护命令入口，提供建计划、执行、续跑、显式重试、查询及报告导出。
 * 交给评测服务处理，不是用户 HTTP 接口；指定已有预算用户，真实远程执行还需显式授权。
 */
@Component
@Order(210)
public class EvaluationCli implements ApplicationRunner {
  private final EvaluationSingleRound rounds;
  private final EvaluationLedger ledger;
  private final QualityFiles files;
  private final EvaluationReports reports;
  private final String command,owner,file,run,unit,report,request,expected,reason;
  private final boolean live;
  public EvaluationCli(EvaluationSingleRound rounds,EvaluationLedger ledger,QualityFiles files,EvaluationReports reports,
      @Value("${blind.evaluation-command:}") String command,@Value("${blind.evaluation-owner:}") String owner,
      @Value("${blind.evaluation-file:plans/evaluation.json}") String file,@Value("${blind.evaluation-run:}") String run,
      @Value("${blind.evaluation-unit:}") String unit,@Value("${blind.evaluation-live:false}") boolean live,
      @Value("${blind.evaluation-report:}") String report,@Value("${blind.evaluation-request:}") String request,
      @Value("${blind.evaluation-expected-attempt:}") String expected,@Value("${blind.evaluation-reason:}") String reason) {
    this.rounds=rounds;this.ledger=ledger;this.files=files;this.reports=reports;this.command=command;this.owner=owner;this.file=file;this.run=run;this.unit=unit;this.live=live;
    this.report=report;this.request=request;this.expected=expected;this.reason=reason;
  }
  @Override public void run(ApplicationArguments args) throws Exception {
    if(command.isBlank())return;
    QualityReview.required(owner,36,"必须指定已有预算用户");
    if(Set.of("report","export-report").contains(command)) {
      String reportId=report;
      if("report".equals(command)) {
        var frozen=reports.freeze(owner,run,request);reportId=(String)frozen.get("reportId");
        System.out.println("Evaluation report frozen: "+Feedback.canonical(frozen));
      }
      System.out.println("Evaluation result: "+Feedback.canonical(reports.export(owner,reportId)));return;
    }
    Map<String,Object> result=switch(command) {
      case "create" -> rounds.create(owner,Support.read(new String(files.read(file),StandardCharsets.UTF_8),EvaluationLedger.Plan.class));
      case "inspect" -> ledger.inspect(owner,run);
      case "execute" -> rounds.execute(owner,run,unit,live);
      case "resume" -> rounds.resume(owner,run,live);
      case "retry-unknown" -> ledger.retry(owner,run,unit,expected,request,reason,true);
      case "retry-failed" -> ledger.retry(owner,run,unit,expected,request,reason,false);
      default -> throw Support.bad("未知 evaluation-command");
    };
    String path="evaluation/"+result.get("id")+"/snapshot-"+Support.id()+".json";
    files.immutable(path,Feedback.canonical(result).getBytes(StandardCharsets.UTF_8));
    System.out.println("Evaluation result: "+Feedback.canonical(Map.of("runId",result.get("id"),"state",result.get("state"),
        "llmCalls",result.get("llm_calls"),"asrCalls",result.get("asr_calls"),"snapshot",path)));
  }
}
