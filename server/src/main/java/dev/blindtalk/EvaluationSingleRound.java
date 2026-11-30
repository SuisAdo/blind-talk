package dev.blindtalk;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.concurrent.CancellationException;
import org.springframework.stereotype.Service;

/**
 * 本机顺序评测执行器，连接 EvaluationLedger、DiagnosisRound 和实际调用保护。
 * 负责租约续租、逐单元执行及提交结果；成功单元跳过，UNKNOWN 需要独立的幂等重试决定。
 */
@Service
public class EvaluationSingleRound {
  private final EvaluationLedger ledger;
  private final Providers providers;
  private final CallControl control;
  private final AudioStorage audio;
  public EvaluationSingleRound(EvaluationLedger ledger,Providers providers,CallControl control) {
    this(ledger,providers,control,null);
  }
  @org.springframework.beans.factory.annotation.Autowired
  public EvaluationSingleRound(EvaluationLedger ledger,Providers providers,CallControl control,AudioStorage audio) {
    this.ledger=ledger;this.providers=providers;this.control=control;this.audio=audio;
  }
  public Map<String,Object> identity() {
    var classes=new TreeMap<String,String>();
    for(Class<?> type:List.of(Providers.class,DiagnosisRound.class,FollowupPolicy.class,TranscriptHints.class,CallControl.class,CallObservations.class,EvaluationSingleRound.class,EvaluationLedger.class,DatasetPublisher.class,EvaluationCandidates.class,EvaluationComparison.class,EvaluationReports.class,AudioStorage.class)) {
      try(var in=type.getResourceAsStream(type.getSimpleName()+".class")) {
        classes.put(type.getSimpleName(),HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(in.readAllBytes())));
      } catch(Exception e){throw new IllegalStateException("无法固定运行实现",e);}
    }
    String artifactHash="classes-only";
    var classpath=java.nio.file.Path.of(System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))[0]);
    if(classpath.toString().endsWith(".jar")&&java.nio.file.Files.isRegularFile(classpath)) {
      try(var in=java.nio.file.Files.newInputStream(classpath)) {
        var digest=java.security.MessageDigest.getInstance("SHA-256");byte[] buffer=new byte[8192];int count;
        while((count=in.read(buffer))!=-1)digest.update(buffer,0,count);artifactHash=HexFormat.of().formatHex(digest.digest());
      } catch(Exception e){throw new IllegalStateException("无法固定运行包",e);}
    }
    return Map.of("adapter",providers.identity(),"codeHash",Support.hash(Feedback.canonical(classes)),"artifactHash",artifactHash,"policyVersion","followup-v2","inputSchema","evaluation-input-v1");
  }
  private Map<String,Object> identity(boolean replayAsr) {
    var identity=new LinkedHashMap<>(identity());
    if(replayAsr) {
      if(audio==null||providers.demo())throw Support.bad("ASR 重放需要启用远程 ASR 的运行模式");
      identity.put("asrAdapter",providers.asrIdentity());
      identity.put("transcodeCommandHash",audio.evaluationTranscodeIdentity());
    }
    return identity;
  }
  public Map<String,Object> create(String owner,EvaluationLedger.Plan plan) throws Exception {
    return ledger.create(owner,plan,identity(plan!=null&&plan.replayAsr()));
  }
  static JsonNode freeze(JsonNode item) {
    var source=item.path("input");
    if(!Support.hash(Feedback.canonical(source)).equals(item.path("inputHash").asText()))throw Support.conflict("样本原输入哈希不一致");
    var question=Support.read(source.path("question").toString(),Catalog.Question.class);
    if(!question.id().equals(source.path("questionVersion").asText()))throw Support.conflict("题目版本不一致");
    var history=new ArrayList<String>();var used=new ArrayList<String>();List<String> covered=List.of();
    for(var prior:source.path("history")) {
      if("PROBE".equals(prior.path("kind").asText()))used.add(prior.path("prompt_id").asText());
      if(prior.path("diagnosis").isNull()||prior.path("diagnosis").isMissingNode())continue;
      try {
        var diagnosis=Support.read(prior.path("diagnosis").toString(),Providers.Diagnosis.class);
        Providers.validate(question,prior.path("transcript").asText(),diagnosis);
        history.add(Support.json(diagnosis));covered=FollowupPolicy.coverage(covered,diagnosis);
      } catch(IllegalArgumentException ignored){ /* Invalid old evidence cannot authorize suppression. */ }
    }
    var turn=item.path("evidence").path("turn");
    if("PROBE".equals(source.path("kind").asText()))used.add(turn.path("prompt_id").asText());
    var hints=turn.path("transcript_hints");
    var guidance=new FollowupPolicy.Context(hints.isObject()?Support.read(hints.toString(),TranscriptHints.Result.class):TranscriptHints.none(),List.copyOf(used),covered);
    var input=new LinkedHashMap<String,Object>();
    input.put("schemaVersion","evaluation-input-v1");input.put("question",question);input.put("promptId",turn.path("prompt_id").asText());
    input.put("prompt",source.path("prompt").asText());input.put("reference",source.path("reference").asText());
    input.put("answer",source.path("answer").asText());input.put("kind",source.path("kind").asText());input.put("history",history);input.put("guidance",guidance);
    return Support.JSON.valueToTree(input);
  }
  public Map<String,Object> execute(String owner,String run,String unit,boolean live) throws Exception {
    return runUnits(owner,run,unit,live);
  }
  public Map<String,Object> resume(String owner,String run,boolean live) throws Exception {return runUnits(owner,run,null,live);}
  private Map<String,Object> runUnits(String owner,String run,String requested,boolean live) throws Exception {
    if(!providers.demo()&&!live)throw Support.bad("远程评测须显式允许 live；当前命令没有发起调用");
    var before=ledger.owned(owner,run);var plan=ledger.plan(before);
    if(requested!=null&&ledger.sourceError(before,plan)!=null)throw Support.conflict("样本资格或证据已失效");
    var lease=ledger.acquire(owner,run,identity(plan.path("replayAsr").asBoolean()));
    try(var guard=new LeaseGuard(lease)) {
      while(true) {
        guard.check();var context=ledger.beginUnit(lease,requested);
        if(context==null){if(requested!=null)throw Support.conflict("样本资格已失效");break;}
        perform(context,guard);if(requested!=null)break;
      }
    } finally {ledger.release(lease);}
    return ledger.inspect(owner,run);
  }
  private final class LeaseGuard implements AutoCloseable {
    final java.util.concurrent.atomic.AtomicBoolean lost=new java.util.concurrent.atomic.AtomicBoolean();
    final java.util.concurrent.atomic.AtomicReference<CallControl.Execution> active=new java.util.concurrent.atomic.AtomicReference<>();
    final java.util.concurrent.ScheduledExecutorService scheduler=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("evaluation-heartbeat").factory());
    LeaseGuard(EvaluationLedger.Lease lease) {
      long interval=Math.max(25,ledger.leaseMs()/3);
      scheduler.scheduleWithFixedDelay(()->{
        try{if(!ledger.renew(lease))lose();}catch(RuntimeException e){lose();org.slf4j.LoggerFactory.getLogger(EvaluationSingleRound.class).warn("evaluation_heartbeat_lost runId={} type={}",lease.run(),e.getClass().getSimpleName());}
      },interval,interval,java.util.concurrent.TimeUnit.MILLISECONDS);
    }
    void lose(){lost.set(true);var execution=active.get();if(execution!=null)execution.cancel();}
    void check(){if(lost.get())throw new CancellationException("评测续租未确认，停止后续调用");}
    @Override public void close(){scheduler.shutdownNow();}
  }
  private void perform(CallControl.Evaluation context,LeaseGuard guard) throws Exception {
    var execution=control.bind(context);guard.active.set(execution);
    try {
      guard.check();var row=ledger.executionUnit(context.owner(),context.run(),context.unit());
      var saved=Support.read((String)row.get("case_payload"),JsonNode.class);
      if("ASR".equals(row.get("stage"))) {
        var result=replayAsr(context,guard,saved.path("source"));
        guard.check();ledger.finish(context,"SUCCEEDED",null,result);return;
      }
      var input=saved.path("executionInput");
      var question=Support.read(input.path("question").toString(),Catalog.Question.class);
      var guidance=Support.read(input.path("guidance").toString(),FollowupPolicy.Context.class);
      var history=new ArrayList<String>();input.path("history").forEach(h->history.add(h.asText()));
      String promptId=input.path("promptId").asText(),prompt=input.path("prompt").asText(),reference=input.path("reference").asText();
      String answer=input.path("answer").asText(),kind=input.path("kind").asText();
      DiagnosisRound.Result result;
      if(EvaluationCandidates.BASELINE.equals(row.get("candidate_id"))) {
        var diagnosis=providers.diagnose(context.owner(),null,question,promptId,prompt,reference,answer,history,guidance,true);
        Providers.validate(question,answer,diagnosis);
        result=new DiagnosisRound.Result(diagnosis,EvaluationCandidates.baselineRoute(question,kind,diagnosis,guidance));
      } else {
        result=DiagnosisRound.run(providers,context.owner(),null,question,promptId,prompt,reference,answer,history,guidance,kind);
      }
      guard.check();ledger.finish(context,"SUCCEEDED",null,result);
    } catch(Exception e) {
      String state="FAILED",code="EVALUATION_FAILED";
      if(e instanceof CallControl.Deferred d){ledger.waiting(context,d.code,d.until);return;}
      else if(e instanceof CallControl.Failure f){code=f.code;if(code.contains("BUDGET"))state="BLOCKED_BUDGET";}
      else if(e instanceof CallControl.TemporaryFailure){code="PROVIDER_TEMPORARY";}
      else if(e instanceof java.io.IOException||e instanceof CancellationException||e instanceof org.springframework.dao.DataAccessException){state="UNKNOWN";code="RESULT_UNCONFIRMED";}
      else if(e instanceof org.springframework.web.server.ResponseStatusException){state="SKIPPED";code="SOURCE_INELIGIBLE";}
      ledger.finish(context,state,code,null);
    } finally {guard.active.set(null);control.clear();}
  }
  private Map<String,Object> replayAsr(CallControl.Evaluation context,LeaseGuard guard,JsonNode source) throws Exception {
    var evidence=source.path("evidence");
    String audioId=evidence.path("turn").path("audio_id").asText();
    String hash=evidence.path("audio").path("content_hash").asText();
    String reference=source.path("labels").path("referenceText").asText();
    String original=source.path("input").path("answer").asText();
    if(EvaluationComparison.normalized(reference).length==0)
      throw new Providers.PermanentFailure("人工转写参照没有可评分字符");
    var plan=ledger.plan(ledger.owned(context.owner(),context.run()));
    var workspace=java.nio.file.Files.createTempDirectory("blind-asr-evaluation-");
    try {
      var wav=audio.wav(plan.path("sourceOwner").asText(),audioId,workspace,hash);
      guard.check();
      String observed=providers.transcribe(context.owner(),null,wav);
      return EvaluationComparison.asr(reference,original,observed,hash);
    } finally {
      try {
        for(String name:List.of("input","answer.wav","ffmpeg.log"))java.nio.file.Files.deleteIfExists(workspace.resolve(name));
        java.nio.file.Files.deleteIfExists(workspace);
      } catch(java.io.IOException e) {
        org.slf4j.LoggerFactory.getLogger(EvaluationSingleRound.class).warn("evaluation_audio_cleanup_failed runId={}",context.run());
      }
    }
  }
}
