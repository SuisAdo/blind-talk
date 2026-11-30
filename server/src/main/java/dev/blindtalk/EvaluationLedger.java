package dev.blindtalk;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * MySQL 评测台账，管理计划、单元、尝试、租约和重试决定，是恢复状态的事实源。
 * 由 EvaluationSingleRound 驱动；授权与结果受数据库时间及当前令牌约束，未知调用不能自动当作失败重发。
 */
@Service
public class EvaluationLedger {
  public static final String SCHEMA="evaluation-plan-v3";
  public record Plan(String requestId,String releaseId,List<String> caseIds,int repetitions,int llmLimit,int asrLimit,
      boolean paired,boolean replayAsr) {
    public Plan(String requestId,String releaseId,List<String> caseIds,int repetitions,int llmLimit,int asrLimit) {
      this(requestId,releaseId,caseIds,repetitions,llmLimit,asrLimit,false,false);
    }
  }
  public record Lease(String owner,String run,String token) {}
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final DatasetPublisher datasets;
  private final long leaseMs,backoffMs;
  public EvaluationLedger(JdbcTemplate db,TransactionTemplate tx,DatasetPublisher datasets) {
    this(db,tx,datasets,180000,1000);
  }
  @org.springframework.beans.factory.annotation.Autowired
  public EvaluationLedger(JdbcTemplate db,TransactionTemplate tx,DatasetPublisher datasets,
      @org.springframework.beans.factory.annotation.Value("${blind.evaluation-lease-ms:180000}") long leaseMs,
      @org.springframework.beans.factory.annotation.Value("${blind.evaluation-backoff-ms:1000}") long backoffMs) {
    if(leaseMs<100||backoffMs<1)throw new IllegalArgumentException("评测租期或退避配置无效");
    this.db=db;this.tx=tx;this.datasets=datasets;this.leaseMs=leaseMs;this.backoffMs=backoffMs;
  }
  public long leaseMs(){return leaseMs;}
  Map<String,Object> owned(String owner,String id) {
    var rows=db.queryForList("SELECT * FROM eval_run WHERE id=? AND owner_user_id=?",id,owner);
    if(rows.isEmpty())throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND,"评测运行不存在");return rows.getFirst();
  }
  private Map<String,Object> release(String id) {return db.queryForMap("SELECT * FROM dataset_release WHERE id=?",id);}
  public Map<String,Object> create(String owner,Plan request,Map<String,Object> implementation) throws Exception {
    if(request==null||request.requestId()==null||!request.requestId().matches("[A-Za-z0-9_-]{8,80}")
        ||request.releaseId()==null||request.repetitions()<1||request.repetitions()>2
        ||request.llmLimit()<1||request.llmLimit()>48||request.asrLimit()<0||request.asrLimit()>10)throw Support.bad("评测计划或调用上限无效");
    if(db.queryForObject("SELECT COUNT(*) FROM app_user WHERE id=?",Integer.class,owner)!=1)throw Support.bad("必须指定已有用户作为预算主体");
    List<String> selected=request.caseIds()==null?List.of():request.caseIds();
    if(selected.stream().anyMatch(Objects::isNull)||new HashSet<>(selected).size()!=selected.size())throw Support.bad("样本选择重复或无效");
    var normalized=new Plan(request.requestId(),request.releaseId(),selected.stream().sorted().toList(),request.repetitions(),request.llmLimit(),request.asrLimit(),request.paired(),request.replayAsr());
    String fingerprint=Support.hash(Feedback.canonical(Map.of("owner",owner,"request",normalized,"implementation",implementation)));
    var existing=db.queryForList("SELECT id,request_hash FROM eval_run WHERE owner_user_id=? AND request_id=?",owner,request.requestId());
    if(!existing.isEmpty())return replay(owner,existing.getFirst(),fingerprint);
    var source=release(request.releaseId());String sourceOwner=(String)source.get("owner_id");
    var manifest=datasets.readPublished(sourceOwner,request.releaseId());
    var cases=new ArrayList<JsonNode>();
    for(var item:manifest.path("cases"))if(selected.isEmpty()||selected.contains(item.path("caseId").asText()))cases.add(item);
    if(cases.isEmpty()||cases.size()>10||!selected.isEmpty()&&cases.size()!=selected.size())throw Support.bad("首批须选择 1–10 个已冻结样本");
    cases.sort(Comparator.comparing(item->item.path("caseId").asText()));
    var candidates=request.paired()?List.of(EvaluationCandidates.BASELINE,EvaluationCandidates.CURRENT):List.of(EvaluationCandidates.CURRENT);
    long audioCases=cases.stream().filter(EvaluationCandidates::audio).count();
    if(request.replayAsr()&&(audioCases==0||request.asrLimit()<audioCases))
      throw Support.bad("ASR 重放需要已复核录音及足够的基础预算");
    if(request.paired()&&request.llmLimit()<cases.size()*request.repetitions()*candidates.size())
      throw Support.bad("LLM 上限必须覆盖全部基础配对调用");
    var identities=new ArrayList<Map<String,Object>>();
    for(var item:cases)identities.add(Map.of("caseId",item.path("caseId").asText(),"sourceHash",item.path("sourceHash").asText(),
        "sourceInputHash",item.path("inputHash").asText(),"caseHash",Support.hash(Feedback.canonical(item)),
        "inputHash",Support.hash(Feedback.canonical(EvaluationSingleRound.freeze(item))),"split",item.path("split").asText("UNSET")));
    var plan=new LinkedHashMap<String,Object>();
    plan.put("schemaVersion",SCHEMA);plan.put("releaseId",request.releaseId());plan.put("manifestHash",source.get("manifest_hash"));
    plan.put("budgetOwner",owner);plan.put("sourceOwner",sourceOwner);plan.put("candidateId","current");plan.put("implementation",implementation);
    plan.put("candidateIds",candidates);plan.put("replayAsr",request.replayAsr());
    plan.put("candidateVersions",request.paired()?EvaluationCandidates.versions():Map.of("current",EvaluationCandidates.versions().get("current")));
    plan.put("repetitions",request.repetitions());plan.put("llmLimit",request.llmLimit());plan.put("asrLimit",request.asrLimit());
    plan.put("stage","DIAGNOSE");plan.put("cases",identities);plan.put("orderSeed",20261111);
    plan.put("executionOrder",request.paired()?"seeded-alternating-arms-v1":"seeded-unit-hash-v1");
    plan.put("retryPolicy",Map.of("temporaryRetryLimit",1,"temporaryBackoffMs",backoffMs,"repairLimit",1,"unknownAutoRetry",false));
    String payload=Feedback.canonical(plan),hash=Support.hash(payload),id=Support.id();
    try {
      tx.executeWithoutResult(status->{
        datasets.authorizeUse(sourceOwner,request.releaseId());long now=CallControl.databaseTime(db);
        db.update("INSERT INTO eval_run(id,owner_user_id,request_id,request_hash,release_id,manifest_hash,plan_hash,plan_payload,state,llm_limit,asr_limit,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,'CREATED',?,?,?,?)",
            id,owner,request.requestId(),fingerprint,request.releaseId(),source.get("manifest_hash"),hash,payload,request.llmLimit(),request.asrLimit(),now,now);
        for(var item:cases) {
          var frozen=EvaluationSingleRound.freeze(item);String inputHash=Support.hash(Feedback.canonical(frozen));
          var saved=Map.of("source",item,"executionInput",frozen);
          for(int repetition=1;repetition<=request.repetitions();repetition++)
            for(String candidate:candidates) insertUnit(id,request.releaseId(),item,candidate,repetition,"DIAGNOSE",inputHash,saved,now);
          if(request.replayAsr()&&EvaluationCandidates.audio(item))
            insertUnit(id,request.releaseId(),item,EvaluationCandidates.ASR,1,"ASR",inputHash,saved,now);
        }
      });
    } catch(DuplicateKeyException e) {
      var rows=db.queryForList("SELECT id,request_hash FROM eval_run WHERE owner_user_id=? AND request_id=?",owner,request.requestId());
      if(rows.isEmpty())throw e;return replay(owner,rows.getFirst(),fingerprint);
    }
    return inspect(owner,id);
  }
  private void insertUnit(String run,String release,JsonNode item,String candidate,int repetition,String stage,
      String inputHash,Map<String,JsonNode> saved,long now) {
    db.update("INSERT INTO eval_unit(id,run_id,release_id,feedback_id,case_id,candidate_id,repetition,stage,input_hash,case_payload,state,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,'PENDING',?,?)",
        Support.id(),run,release,item.path("feedbackId").asText(),item.path("caseId").asText(),
        candidate,repetition,stage,inputHash,Feedback.canonical(saved),now,now);
  }
  private Map<String,Object> replay(String owner,Map<String,Object> old,String fingerprint) {
    if(!fingerprint.equals(old.get("request_hash")))throw Support.conflict("同一评测请求已用于不同计划");return inspect(owner,(String)old.get("id"));
  }
  JsonNode plan(Map<String,Object> run) {
    String payload=(String)run.get("plan_payload");
    if(!Support.hash(payload).equals(run.get("plan_hash")))throw Support.conflict("评测计划哈希不一致");
    var plan=Support.read(payload,JsonNode.class);
    if(!Set.of(SCHEMA,"evaluation-plan-v2","evaluation-plan-v1").contains(plan.path("schemaVersion").asText()))throw Support.conflict("评测计划版本不支持");return plan;
  }
  void verifyCase(Map<String,Object> unit,JsonNode plan) {
    var saved=Support.read((String)unit.get("case_payload"),JsonNode.class);
    String input=Support.hash(Feedback.canonical(saved.path("executionInput")));
    var reference=new ArrayList<JsonNode>();plan.path("cases").forEach(reference::add);
    var identity=reference.stream().filter(c->c.path("caseId").asText().equals(unit.get("case_id"))).findFirst().orElseThrow(()->Support.conflict("单元不在固定计划中"));
    if(!input.equals(unit.get("input_hash"))||!input.equals(identity.path("inputHash").asText())
        ||!saved.path("source").path("sourceHash").asText().equals(identity.path("sourceHash").asText())
        ||!saved.path("source").path("inputHash").asText().equals(identity.path("sourceInputHash").asText())
        ||!Support.hash(Feedback.canonical(saved.path("source"))).equals(identity.path("caseHash").asText()))throw Support.conflict("单元输入与计划不一致");
    if(SCHEMA.equals(plan.path("schemaVersion").asText())) {
      int repetition=((Number)unit.get("repetition")).intValue();
      boolean valid="ASR".equals(unit.get("stage"))
          ? plan.path("replayAsr").asBoolean()&&EvaluationCandidates.ASR.equals(unit.get("candidate_id"))&&repetition==1&&EvaluationCandidates.audio(saved.path("source"))
          : "DIAGNOSE".equals(unit.get("stage"))&&repetition>=1&&repetition<=plan.path("repetitions").asInt()
              &&plan.path("candidateVersions").has((String)unit.get("candidate_id"));
      if(!valid)throw Support.conflict("单元阶段、候选或重复序号不在固定计划中");
    }
  }
  public CallControl.Evaluation begin(String owner,String id,String unitId,Map<String,Object> implementation) throws Exception {
    var before=owned(owner,id);var frozen=plan(before);
    if(sourceError(before,frozen)!=null)throw Support.conflict("样本资格或证据已失效");
    var lease=acquire(owner,id,implementation);
    try {var context=beginUnit(lease,unitId);if(context==null)throw Support.conflict("样本资格已失效");return context;}catch(Exception e){release(lease);throw e;}
  }
  private void compatible(JsonNode plan,Map<String,Object> implementation) {
    if(!SCHEMA.equals(plan.path("schemaVersion").asText())||!Feedback.canonical(plan.path("implementation")).equals(Feedback.canonical(implementation)))
      throw Support.conflict("计划 schema、运行包或模型配置已变化；历史只读，执行须新建计划");
  }
  String sourceError(Map<String,Object> run,JsonNode plan) throws Exception {
    try {
      var source=datasets.readPublished(plan.path("sourceOwner").asText(),(String)run.get("release_id"));
      if(!Support.hash(Feedback.canonical(source)).equals(run.get("manifest_hash")))return "SOURCE_HASH_CHANGED";
      return null;
    }catch(java.io.IOException e){return "EVIDENCE_UNAVAILABLE";}
    catch(org.springframework.web.server.ResponseStatusException e){return "SOURCE_INELIGIBLE";}
  }
  public Lease acquire(String owner,String id,Map<String,Object> implementation) throws Exception {
    var before=owned(owner,id);var frozen=plan(before);compatible(frozen,implementation);
    String sourceError=sourceError(before,frozen);
    try {return claim(owner,id,frozen,sourceError);}
    catch(org.springframework.web.server.ResponseStatusException e) {
      // Permission can change between the file check and the short lock transaction.
      String changed=sourceError(before,frozen);if(sourceError==null&&changed!=null)return claim(owner,id,frozen,changed);throw e;
    }
  }
  private Lease claim(String owner,String id,JsonNode frozen,String sourceError) {
    return tx.execute(status->{
      if(sourceError==null)datasets.authorizeUse(frozen.path("sourceOwner").asText(),frozen.path("releaseId").asText());
      var run=db.queryForMap("SELECT * FROM eval_run WHERE id=? AND owner_user_id=? FOR UPDATE",id,owner);long now=CallControl.databaseTime(db);
      if("CANCELLED".equals(run.get("state")))throw Support.conflict("评测已取消");
      if("RUNNING".equals(run.get("state"))&&((Number)run.get("lease_until")).longValue()>now)throw Support.conflict("评测仍由有效执行者持有");
      for(var unit:db.queryForList("SELECT * FROM eval_unit WHERE run_id=? AND state='RUNNING' ORDER BY id FOR UPDATE",id)) {
        String attempt=(String)unit.get("current_attempt_id");
        int calls=db.queryForObject("SELECT COUNT(*) FROM provider_call WHERE eval_attempt_id=?",Integer.class,attempt);
        String recovered=calls==0?"PENDING":"UNKNOWN",reason=calls==0?"RECOVERED_BEFORE_AUTH":"RECOVERED_UNCONFIRMED";
        db.update("UPDATE eval_attempt SET state=?,error_code=?,finished_at=? WHERE id=? AND state='RUNNING'",calls==0?"FAILED":"UNKNOWN",reason,now,attempt);
        db.update("UPDATE eval_unit SET state=?,error_code=?,pending_reason=?,next_run=0,updated_at=? WHERE id=?",recovered,reason,reason,now,unit.get("id"));
      }
      if(sourceError!=null)skipPending(id,sourceError,now);
      String token=Support.id();db.update("UPDATE eval_run SET state='RUNNING',execution_token=?,lease_until=?,updated_at=?,revision=revision+1 WHERE id=?",token,now+leaseMs,now,id);
      return new Lease(owner,id,token);
    });
  }
  private Map<String,Object> lockLease(Lease lease) {
    var run=db.queryForMap("SELECT * FROM eval_run WHERE id=? AND owner_user_id=? FOR UPDATE",lease.run(),lease.owner());
    if(!"RUNNING".equals(run.get("state"))||!lease.token().equals(run.get("execution_token"))||((Number)run.get("lease_until")).longValue()<=CallControl.databaseTime(db))
      throw new java.util.concurrent.CancellationException("评测运行执行权失效");return run;
  }
  private void skipPending(String id,String error,long now) {
    db.update("UPDATE eval_unit SET state='SKIPPED',error_code=?,updated_at=? WHERE run_id=? AND state IN ('PENDING','WAITING','BLOCKED_BUDGET')",error,now,id);
  }
  private static boolean eligible(Map<String,Object> unit,long now) {
    return "PENDING".equals(unit.get("state"))||"WAITING".equals(unit.get("state"))&&((Number)unit.get("next_run")).longValue()<=now
        ||"BLOCKED_BUDGET".equals(unit.get("state"))&&"BUDGET_EXHAUSTED".equals(unit.get("error_code"))
        &&((Number)unit.get("next_run")).longValue()>0&&((Number)unit.get("next_run")).longValue()<=now;
  }
  public CallControl.Evaluation beginUnit(Lease lease,String requested) throws Exception {
    var before=owned(lease.owner(),lease.run());var frozen=plan(before);String sourceError=sourceError(before,frozen);
    return tx.execute(status->{
      if(sourceError==null)datasets.authorizeUse(frozen.path("sourceOwner").asText(),(String)before.get("release_id"));
      lockLease(lease);long now=CallControl.databaseTime(db);
      if(sourceError!=null){skipPending(lease.run(),sourceError,now);db.update("UPDATE eval_run SET revision=revision+1 WHERE id=?",lease.run());return null;}
      var units=db.queryForList("SELECT * FROM eval_unit WHERE run_id=? ORDER BY id FOR UPDATE",lease.run());
      if(units.stream().anyMatch(u->"RUNNING".equals(u.get("state"))))throw Support.conflict("当前尝试尚未结束");
      Map<String,Object> unit;
      if(requested!=null) {
        unit=units.stream().filter(u->requested.equals(u.get("id"))).findFirst().orElseThrow(()->Support.bad("单元不属于此运行"));
        if(!eligible(unit,now))throw Support.conflict("单元已处理或尚未到恢复时间；未知或失败需显式重试");
      }else unit=units.stream().filter(u->eligible(u,now)).min(EvaluationCandidates.order(frozen)).orElse(null);
      if(unit==null)return null;verifyCase(unit,frozen);
      int number=db.queryForObject("SELECT COALESCE(MAX(attempt_number),0)+1 FROM eval_attempt WHERE unit_id=?",Integer.class,unit.get("id"));String attempt=Support.id();
      db.update("INSERT INTO eval_attempt(id,unit_id,run_id,attempt_number,execution_token,state,started_at,reason) VALUES(?,?,?,?,?,'RUNNING',?,?)",attempt,unit.get("id"),lease.run(),number,lease.token(),now,unit.get("pending_reason"));
      db.update("UPDATE eval_unit SET state='RUNNING',current_attempt_id=?,next_run=0,error_code=NULL,updated_at=? WHERE id=?",attempt,now,unit.get("id"));
      db.update("UPDATE eval_run SET revision=revision+1,updated_at=? WHERE id=?",now,lease.run());
      return new CallControl.Evaluation(lease.owner(),lease.run(),(String)unit.get("id"),attempt,lease.token(),(String)unit.get("input_hash"));
    });
  }
  public boolean renew(Lease lease) {
    return Boolean.TRUE.equals(tx.execute(status->{long now=CallControl.databaseTime(db);return db.update("UPDATE eval_run SET lease_until=? WHERE id=? AND owner_user_id=? AND state='RUNNING' AND execution_token=? AND lease_until>?",now+leaseMs,lease.run(),lease.owner(),lease.token(),now)==1;}));
  }
  public void release(Lease lease) {
    tx.executeWithoutResult(status->{
      var rows=db.queryForList("SELECT * FROM eval_run WHERE id=? AND owner_user_id=? FOR UPDATE",lease.run(),lease.owner());
      if(rows.isEmpty()||!"RUNNING".equals(rows.getFirst().get("state"))||!lease.token().equals(rows.getFirst().get("execution_token")))return;
      var states=db.queryForList("SELECT state FROM eval_unit WHERE run_id=?",String.class,lease.run());
      if(states.contains("RUNNING")){db.update("UPDATE eval_run SET lease_until=0,revision=revision+1 WHERE id=?",lease.run());return;}
      String next=states.stream().anyMatch(s->Set.of("UNKNOWN","BLOCKED_BUDGET").contains(s))?"INCOMPLETE":states.contains("PENDING")?"CREATED":states.contains("WAITING")?"WAITING":"COMPLETED";
      db.update("UPDATE eval_run SET state=?,execution_token=NULL,lease_until=0,updated_at=?,revision=revision+1 WHERE id=?",next,CallControl.databaseTime(db),lease.run());
    });
  }
  public Map<String,Object> finish(CallControl.Evaluation c,String state,String error,Object result) {
    return finishAt(c,state,error,result,0);
  }
  public Map<String,Object> waiting(CallControl.Evaluation c,String error,long until) {return finishAt(c,"WAITING",error,null,until);}
  private Map<String,Object> finishAt(CallControl.Evaluation c,String state,String error,Object result,long until) {
    if(!Set.of("SUCCEEDED","FAILED","UNKNOWN","WAITING","BLOCKED_BUDGET","SKIPPED").contains(state))throw new IllegalArgumentException("unit state");
    return tx.execute(status->{
      var before=owned(c.owner(),c.run());var plan=plan(before);
      // Accepted results must still have current source permission. Terminal failure audit does not need permission.
      if("SUCCEEDED".equals(state))datasets.authorizeUse(plan.path("sourceOwner").asText(),(String)before.get("release_id"));
      var run=db.queryForMap("SELECT * FROM eval_run WHERE id=? FOR UPDATE",c.run());
      var unit=db.queryForMap("SELECT * FROM eval_unit WHERE id=? AND run_id=? FOR UPDATE",c.unit(),c.run());
      var attempt=db.queryForMap("SELECT * FROM eval_attempt WHERE id=? AND unit_id=? AND run_id=? FOR UPDATE",c.attempt(),c.unit(),c.run());
      long now=CallControl.databaseTime(db);
      if(!"RUNNING".equals(run.get("state"))||!c.token().equals(run.get("execution_token"))||((Number)run.get("lease_until")).longValue()<=now
          ||!"RUNNING".equals(unit.get("state"))||!c.attempt().equals(unit.get("current_attempt_id"))
          ||!"RUNNING".equals(attempt.get("state"))||!c.token().equals(attempt.get("execution_token")))throw new java.util.concurrent.CancellationException("评测执行权失效，结果未接受");
      verifyCase(unit,plan);
      if("SUCCEEDED".equals(state)&&result==null)throw Support.bad("成功单元缺少有效产物");
      String next=state;long nextRun=0;int retries=((Number)unit.get("auto_retries")).intValue();String reason=(String)unit.get("pending_reason");
      if("FAILED".equals(state)&&"PROVIDER_TEMPORARY".equals(error)&&retries<plan.path("retryPolicy").path("temporaryRetryLimit").asInt()) {
        next="WAITING";retries++;reason="TEMPORARY_RETRY";nextRun=now+plan.path("retryPolicy").path("temporaryBackoffMs").asLong();
      }else if("WAITING".equals(state)){nextRun=Math.max(now+1,until);reason="DEFERRED";}
      else if("BLOCKED_BUDGET".equals(state)&&"BUDGET_EXHAUSTED".equals(error)) {
        nextRun=Training.today().plusDays(1).atStartOfDay(java.time.ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();reason="BUDGET_RESET";
      }
      db.update("UPDATE eval_attempt SET state=?,finished_at=?,error_code=? WHERE id=? AND unit_id=? AND run_id=? AND execution_token=?",state,now,error,c.attempt(),c.unit(),c.run(),c.token());
      db.update("UPDATE eval_unit SET state=?,result_payload=?,error_code=?,updated_at=?,next_run=?,auto_retries=?,pending_reason=? WHERE id=?",next,result==null?null:Feedback.canonical(result),error,now,nextRun,retries,reason,c.unit());
      db.update("UPDATE eval_run SET revision=revision+1,updated_at=? WHERE id=?",now,c.run());
      return inspect(c.owner(),c.run());
    });
  }
  public Map<String,Object> retry(String owner,String id,String unitId,String expectedAttempt,String requestId,String reason,boolean unknown) {
    owned(owner,id);QualityReview.required(expectedAttempt,36,"必须指定期望尝试");
    if(requestId==null||!requestId.matches("[A-Za-z0-9_-]{8,80}"))throw Support.bad("重试请求 ID 无效");QualityReview.required(reason,500,"重试必须填写原因");
    String fingerprint=Support.hash(Feedback.canonical(Arrays.asList(owner,id,unitId,expectedAttempt,reason,unknown)));
    return tx.execute(status->{
      var run=db.queryForMap("SELECT * FROM eval_run WHERE id=? AND owner_user_id=? FOR UPDATE",id,owner);
      if(!SCHEMA.equals(plan(run).path("schemaVersion").asText()))throw Support.conflict("历史计划只读，不允许重新排队");
      var old=db.queryForList("SELECT request_hash FROM eval_retry_request WHERE run_id=? AND request_id=?",id,requestId);
      if(!old.isEmpty()){if(!fingerprint.equals(old.getFirst().get("request_hash")))throw Support.conflict("重试 ID 已用于不同请求");return inspect(owner,id);}
      if("RUNNING".equals(run.get("state")))throw Support.conflict("请先通过 resume 核对运行，重试不能绕过在途执行");
      var unit=db.queryForMap("SELECT * FROM eval_unit WHERE id=? AND run_id=? FOR UPDATE",unitId,id);String expected=unknown?"UNKNOWN":"FAILED";
      if(!expected.equals(unit.get("state"))||!Objects.equals(expectedAttempt,unit.get("current_attempt_id")))throw Support.conflict("重试状态或期望尝试已变化");
      long now=CallControl.databaseTime(db);
      db.update("INSERT INTO eval_retry_request(id,run_id,unit_id,owner_user_id,request_id,request_hash,expected_attempt_id,from_state,reason,created_at) VALUES(?,?,?,?,?,?,?,?,?,?)",Support.id(),id,unitId,owner,requestId,fingerprint,expectedAttempt,expected,reason,now);
      db.update("UPDATE eval_unit SET state='PENDING',pending_reason=?,next_run=0,error_code=NULL,updated_at=? WHERE id=?",unknown?"MANUAL_UNKNOWN":"MANUAL_FAILED",now,unitId);
      db.update("UPDATE eval_run SET state='CREATED',revision=revision+1,updated_at=? WHERE id=?",now,id);return inspect(owner,id);
    });
  }
  Map<String,Object> executionUnit(String owner,String run,String unit) {
    owned(owner,run);var rows=db.queryForList("SELECT * FROM eval_unit WHERE id=? AND run_id=?",unit,run);
    if(rows.isEmpty())throw Support.bad("单元不属于此运行");return rows.getFirst();
  }
  public Map<String,Object> inspect(String owner,String id) {
    var run=owned(owner,id);var result=new LinkedHashMap<String,Object>();
    for(String key:List.of("id","owner_user_id","release_id","manifest_hash","plan_hash","state","llm_limit","asr_limit","llm_calls","asr_calls","created_at","updated_at","revision","report_generation"))result.put(key,run.get(key));
    result.put("plan",plan(run));
    result.put("units",db.queryForList("SELECT id,case_id,candidate_id,repetition,stage,input_hash,state,error_code,result_payload,current_attempt_id,next_run,auto_retries,pending_reason FROM eval_unit WHERE run_id=? ORDER BY case_id,repetition,id",id));
    result.put("calls",db.queryForList("SELECT id,scope,provider,model_name,stage,eval_unit_id,eval_attempt_id,request_seq,request_hash,repair_call,result,http_status,elapsed_ms FROM provider_call WHERE scope='EVALUATION' AND eval_run_id=? AND budget_user_id=? ORDER BY started_at,id",id,owner));
    result.put("attempts",db.queryForList("SELECT id,unit_id,attempt_number,state,reason,error_code,started_at,finished_at FROM eval_attempt WHERE run_id=? ORDER BY started_at,id",id));
    result.put("observations",db.queryForList("SELECT o.* FROM call_observation o JOIN provider_call c ON c.id=o.call_id WHERE c.eval_run_id=? ORDER BY o.observed_at,o.id",id));
    result.put("reports",db.queryForList("SELECT id,generation,cutoff_revision,report_hash,export_state,export_error FROM eval_report WHERE run_id=? ORDER BY generation",id));
    result.put("retryRequests",db.queryForList("SELECT id,request_id,unit_id,expected_attempt_id,from_state,reason,created_at FROM eval_retry_request WHERE run_id=? ORDER BY created_at,id",id));
    return result;
  }
}
