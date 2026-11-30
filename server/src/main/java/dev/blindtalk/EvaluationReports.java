package dev.blindtalk;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 从评测台账冻结同一截止版本的状态、调用、观察与统计，并导出报告。
 * 与写入方遵守同一运行锁；文件丢失只重导出已冻结正文，不决定执行进度或触发模型。
 */
@Service
public class EvaluationReports {
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final EvaluationLedger ledger;
  private final DatasetPublisher datasets;
  private final QualityFiles files;
  public EvaluationReports(JdbcTemplate db,TransactionTemplate tx,EvaluationLedger ledger,DatasetPublisher datasets,QualityFiles files) {
    this.db=db;this.tx=tx;this.ledger=ledger;this.datasets=datasets;this.files=files;
  }
  public Map<String,Object> freeze(String owner,String runId,String request) throws Exception {
    if(request==null||!request.matches("[A-Za-z0-9_-]{8,80}"))throw Support.bad("报告请求 ID 无效");
    var before=ledger.owned(owner,runId);var plan=ledger.plan(before);String sourceError=ledger.sourceError(before,plan);
    return tx.execute(status->{
      boolean eligible=datasets.lockAudit(plan.path("sourceOwner").asText(),(String)before.get("release_id"));
      var run=db.queryForMap("SELECT * FROM eval_run WHERE id=? AND owner_user_id=? FOR UPDATE",runId,owner);
      var old=db.queryForList("SELECT * FROM eval_report WHERE run_id=? AND request_id=?",runId,request);
      if(!old.isEmpty())return summary(old.getFirst());
      var units=db.queryForList("SELECT * FROM eval_unit WHERE run_id=? ORDER BY case_id,candidate_id,repetition,id",runId);
      var integrityFailures=new TreeSet<String>();
      for(var unit:units){try{ledger.verifyCase(unit,ledger.plan(run));}catch(org.springframework.web.server.ResponseStatusException e){integrityFailures.add((String)unit.get("id"));}}
      var attempts=db.queryForList("SELECT id,unit_id,attempt_number,state,reason,error_code,started_at,finished_at FROM eval_attempt WHERE run_id=? ORDER BY unit_id,attempt_number",runId);
      var calls=db.queryForList("SELECT id,provider,model_name,eval_unit_id,eval_attempt_id,request_seq,request_hash,repair_call,result,http_status,elapsed_ms FROM provider_call WHERE eval_run_id=? ORDER BY started_at,id",runId);
      var observations=db.queryForList("SELECT o.* FROM call_observation o JOIN provider_call c ON c.id=o.call_id WHERE c.eval_run_id=? ORDER BY o.observed_at,o.id",runId);
      long now=CallControl.databaseTime(db),generation=((Number)run.get("report_generation")).longValue()+1;String id=Support.id();
      var payload=new LinkedHashMap<String,Object>();
      boolean paired=plan.path("candidateIds").size()==2, replayAsr=plan.path("replayAsr").asBoolean();
      payload.put("schemaVersion",paired||replayAsr?"evaluation-report-v2":"evaluation-report-v1");
      payload.put("reportId",id);payload.put("runId",runId);payload.put("generation",generation);
      payload.put("cutoffRevision",run.get("revision"));payload.put("capturedAt",now);payload.put("planHash",run.get("plan_hash"));payload.put("manifestHash",run.get("manifest_hash"));
      payload.put("runState",run.get("state"));payload.put("budgetOwner",owner);payload.put("implementation",plan.path("implementation"));
      payload.put("sourceEligibleAtCutoff",eligible&&sourceError==null);payload.put("sourceError",sourceError==null&&eligible?null:sourceError==null?"SOURCE_INELIGIBLE":sourceError);
      payload.put("states",counts(units,"state"));payload.put("plannedUnits",units.size());payload.put("attempts",attempts);
      payload.put("calls",calls);payload.put("observations",observations);payload.put("transportStates",counts(calls,"result"));
      payload.put("lateObservations",observations.stream().filter(o->Boolean.TRUE.equals(o.get("late"))).count());
      payload.put("conflictingObservations",observations.stream().filter(o->Boolean.TRUE.equals(o.get("conflicting"))).count());
      payload.put("reservedLlmCalls",run.get("llm_calls"));payload.put("reservedAsrCalls",run.get("asr_calls"));
      long externalMs=0;
      for(var call:calls) {
        long elapsed=call.get("elapsed_ms") instanceof Number n?n.longValue():0;
        for(var observation:observations)if(call.get("id").equals(observation.get("call_id")))elapsed=Math.max(elapsed,((Number)observation.get("elapsed_ms")).longValue());
        externalMs+=elapsed;
      }
      payload.put("externalObservedMs",externalMs);
      payload.put("callCountersConsistent",((Number)run.get("llm_calls")).longValue()==calls.stream().filter(c->"LLM".equals(c.get("provider"))).count()
          &&((Number)run.get("asr_calls")).longValue()==calls.stream().filter(c->"ASR".equals(c.get("provider"))).count());
      payload.put("wallClockMs",Math.max(0,now-((Number)run.get("created_at")).longValue()));
      boolean validSource=eligible&&sourceError==null;
      var diagnoses=units.stream().filter(u->"DIAGNOSE".equals(u.get("stage"))).toList();
      payload.put("inputIntegrityFailures",integrityFailures);payload.put("quality",quality(diagnoses,validSource,integrityFailures));
      if(paired) {
        var comparison=EvaluationComparison.pairs(plan,diagnoses,validSource,integrityFailures);
        var candidates=new TreeMap<String,Object>();
        plan.path("candidateIds").forEach(arm->candidates.put(arm.asText(),quality(
            diagnoses.stream().filter(u->arm.asText().equals(u.get("candidate_id"))).toList(),validSource,integrityFailures)));
        payload.put("candidateQuality",candidates);
        payload.put("candidateVersions",plan.path("candidateVersions"));
        payload.put("pairing",comparison);
        payload.put("completePairs",comparison.get("completePairs"));
        payload.put("pairingReason",validSource?"PAIRED_PLAN":"SOURCE_INELIGIBLE");
      } else {
        payload.put("completePairs",0);
        payload.put("pairingReason","CURRENT_CANDIDATE_ONLY");
      }
      payload.put("pairingAvailable",paired&&validSource);
      if(replayAsr) {
        var asr=EvaluationComparison.asrSummary(units,validSource,integrityFailures);
        payload.put("asrComparison",asr);
        payload.put("asrComparisonAvailable",((Number)asr.get("scored")).intValue()>0);
      } else payload.put("asrComparisonAvailable",false);
      payload.put("rawAnswersIncluded",false);
      String json=Feedback.canonical(payload);
      db.update("INSERT INTO eval_report(id,run_id,owner_user_id,request_id,generation,cutoff_revision,report_hash,payload,created_at) VALUES(?,?,?,?,?,?,?,?,?)",id,runId,owner,request,generation,run.get("revision"),Support.hash(json),json,now);
      db.update("UPDATE eval_run SET report_generation=? WHERE id=?",generation,runId);
      return summary(db.queryForMap("SELECT * FROM eval_report WHERE id=?",id));
    });
  }
  private static Map<String,Long> counts(List<Map<String,Object>> rows,String key) {
    var result=new TreeMap<String,Long>();for(var row:rows)result.merge(Objects.toString(row.get(key),"UNKNOWN"),1L,Long::sum);return result;
  }
  private static Map<String,Object> quality(List<Map<String,Object>> units,boolean eligible,Set<String> integrityFailures) {
    var details=new ArrayList<Object>();var splitCounts=new TreeMap<String,Long>();int declared=0,fixtures=0,scored=0,points=0,matches=0,uncertain=0,missing=0,contradictory=0,routeHits=0,modelHits=0;
    for(var unit:units) {
      var saved=Support.read((String)unit.get("case_payload"),JsonNode.class);var source=saved.path("source");var labels=source.path("labels");
      splitCounts.merge(source.path("split").asText("UNSET"),1L,Long::sum);
      if("HUMAN_REVIEWED".equals(labels.path("labelStatus").asText()))declared++;
      if(labels.path("reason").asText().contains("ENGINEERING_FIXTURE"))fixtures++;
      var detail=new LinkedHashMap<String,Object>();detail.put("unitId",unit.get("id"));detail.put("caseId",unit.get("case_id"));detail.put("state",unit.get("state"));detail.put("errorCode",unit.get("error_code"));
      detail.put("candidateId",unit.get("candidate_id"));detail.put("repetition",unit.get("repetition"));detail.put("nextRun",unit.get("next_run"));
      detail.put("inputIntegrityValid",!integrityFailures.contains(unit.get("id")));
      if(eligible&&!integrityFailures.contains(unit.get("id"))&&"SUCCEEDED".equals(unit.get("state"))&&unit.get("result_payload") instanceof String json) {
        var result=Support.read(json,JsonNode.class);scored++;var allowed=new HashSet<String>();labels.path("allowedFollowupIds").forEach(n->allowed.add(n.asText()));
        String selected=result.path("routing").path("selectedPromptId").asText(),suggested=result.path("diagnosis").path("followupId").asText();
        if(allowed.contains(selected))routeHits++;if(allowed.contains(suggested))modelHits++;
        detail.put("selectedPromptId",selected);detail.put("suggestedFollowupId",suggested);
        var actual=new HashMap<String,Set<String>>();result.path("diagnosis").path("findings").forEach(f->actual.computeIfAbsent(f.path("checkpoint").asText(),k->new HashSet<>()).add(f.path("verdict").asText()));
        var fields=labels.path("verdicts").fields();
        while(fields.hasNext()) {
          var expected=fields.next();if("UNCERTAIN".equals(expected.getValue().asText())){uncertain++;continue;}
          points++;var found=actual.getOrDefault(expected.getKey(),Set.of());
          if(found.isEmpty())missing++;else if(found.size()>1)contradictory++;else if(found.contains(expected.getValue().asText()))matches++;
        }
      }
      details.add(detail);
    }
    var result=new LinkedHashMap<String,Object>();result.put("declaredHumanUnits",declared);result.put("engineeringFixtureUnits",fixtures);
    result.put("humanDeclarationIsNotVerifiedIdentity",true);result.put("eligibleSucceededUnits",scored);result.put("checkpointDenominator",points);result.put("matchingCheckpoints",matches);
    result.put("uncertainLabels",uncertain);result.put("missingCheckpoints",missing);result.put("contradictoryCheckpoints",contradictory);
    result.put("actualFollowupHits",routeHits);result.put("modelFollowupHits",modelHits);result.put("splitCounts",splitCounts);result.put("units",details);return result;
  }
  private Map<String,Object> owned(String owner,String report) {
    var rows=db.queryForList("SELECT * FROM eval_report WHERE id=? AND owner_user_id=?",report,owner);
    if(rows.isEmpty())throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND,"报告不存在");return rows.getFirst();
  }
  private Map<String,Object> summary(Map<String,Object> row) {
    return Map.of("reportId",row.get("id"),"runId",row.get("run_id"),"generation",row.get("generation"),"cutoffRevision",row.get("cutoff_revision"),"reportHash",row.get("report_hash"),"exportState",row.get("export_state"));
  }
  public Map<String,Object> export(String owner,String report) throws Exception {
    var row=owned(owner,report);String payload=(String)row.get("payload");
    if(!Support.hash(payload).equals(row.get("report_hash")))throw Support.conflict("报告快照哈希不一致");
    String path="evaluation/"+row.get("run_id")+"/reports/"+row.get("generation")+"-"+report+".json";
    try {
      files.immutable(path,payload.getBytes(StandardCharsets.UTF_8));
      db.update("UPDATE eval_report SET export_state='EXPORTED',exported_at=?,export_error=NULL WHERE id=?",CallControl.databaseTime(db),report);
    }catch(java.io.IOException e){db.update("UPDATE eval_report SET export_state='FAILED',export_error='ARTIFACT_WRITE_FAILED' WHERE id=?",report);throw e;}
    var result=new LinkedHashMap<>(summary(owned(owner,report)));result.put("path",path);
    var run=ledger.owned(owner,(String)row.get("run_id"));var plan=ledger.plan(run);
    result.put("sourceCurrentlyEligible",ledger.sourceError(run,plan)==null);return result;
  }
}
