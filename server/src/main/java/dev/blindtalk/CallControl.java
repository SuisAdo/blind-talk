package dev.blindtalk;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 每次实际外部请求（包括诊断修复）的统一保护入口，由 Providers 调用。
 * 检查执行权和真实调用归属，控制频率并在短事务预占预算、记录调用；不裁决下一问。
 */
@Service
public class CallControl {
  public static class Deferred extends RuntimeException {
    final String code; final long until;
    Deferred(String code, long until) { super("等待调用服务恢复或限流窗口释放"); this.code=code; this.until=until; }
  }
  public static class Failure extends Providers.PermanentFailure {
    final String code;
    Failure(String code, String message) { super(message); this.code=code; }
  }
  public static class TemporaryFailure extends java.io.IOException {
    final int status;
    TemporaryFailure(int status) {super("提供方暂时不可用 HTTP "+status);this.status=status;}
  }
  public record Evaluation(String owner,String run,String unit,String attempt,String token,String inputHash) {}
  public static class Execution {
    final Map<String,Object> job;
    final Evaluation evaluation;
    final AtomicBoolean lost=new AtomicBoolean();
    volatile Call call;
    boolean started;
    int calls;
    Execution(Map<String,Object> job) { this.job=job;this.evaluation=null; }
    Execution(Evaluation evaluation) { this.job=null;this.evaluation=evaluation; }
    boolean cancelIfActive() {
      boolean first = lost.compareAndSet(false, true);
      var c = call;
      if (c != null) c.cancel();
      return first;
    }
    void cancel() { cancelIfActive(); }
    void check() { if(lost.get())throw new CancellationException("执行权已失效"); }
  }
  private final ThreadLocal<Execution> current=new ThreadLocal<>();
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final StringRedisTemplate redis;
  private final DatasetPublisher datasets;
  private final Training training;
  private final ProviderCircuitBreaker circuitBreaker;
  private final boolean enabled;
  private final int budget, asrUser, llmUser, asrGlobal, llmGlobal;
  public CallControl(JdbcTemplate db,TransactionTemplate tx,StringRedisTemplate redis,DatasetPublisher datasets,Training training,
      ProviderCircuitBreaker circuitBreaker,
      @Value("${blind.redis-enabled:false}") boolean enabled,
      @Value("${blind.daily-call-budget:100}") int budget,
      @Value("${blind.calls.asr-user:5}") int asrUser,@Value("${blind.calls.llm-user:10}") int llmUser,
      @Value("${blind.calls.asr-global:30}") int asrGlobal,@Value("${blind.calls.llm-global:30}") int llmGlobal) {
    this.db=db;this.tx=tx;this.redis=redis;this.datasets=datasets;this.training=training;this.enabled=enabled;this.budget=budget;
    this.circuitBreaker=circuitBreaker;
    this.asrUser=asrUser;this.llmUser=llmUser;this.asrGlobal=asrGlobal;this.llmGlobal=llmGlobal;
  }
  Execution bind(Map<String,Object> job) { return bindExecution(new Execution(job)); }
  Execution bind(Evaluation evaluation) { return bindExecution(new Execution(evaluation)); }
  private Execution bindExecution(Execution e) {
    if(current.get()!=null)throw new IllegalStateException("调用上下文尚未清理");current.set(e);return e;
  }
  void clear() { current.remove(); }
  void start(Execution e) {
    e.check();
    if(e.started)return;
    tx.executeWithoutResult(status -> {
      // 与 Worker 保持 session → job 的加锁顺序。
      db.queryForMap("SELECT id FROM training_session WHERE id=? FOR UPDATE", e.job.get("session_id"));
      if(db.update("UPDATE job SET attempts=attempts+1 WHERE id=? AND state='RUNNING' AND lease_token=? AND lease_until>? AND attempts<3",
          e.job.get("id"),e.job.get("lease_token"),System.currentTimeMillis())!=1)
        throw new Failure("ATTEMPTS_EXHAUSTED","本阶段执行次数已耗尽");
      bumpSessionVersion(e);
    });
    e.started=true;
  }
  private void bumpSessionVersion(Execution e) {
    String session = (String) e.job.get("session_id");
    db.update("UPDATE training_session SET version=version+1 WHERE id=?", session);
    training.invalidateUpdatedSession(session);
  }
  static long databaseTime(JdbcTemplate db) {
    return db.queryForObject("SELECT CURRENT_TIMESTAMP(3)",java.sql.Timestamp.class).getTime();
  }
  private void requireContext(Execution e,String user,String job,String provider) {
    if(e==null)throw new Failure("INVALID_CALL_CONTEXT","付费调用缺少真实训练或评测上下文");
    e.check();
    if(!Set.of("ASR","LLM").contains(provider))throw new Failure("INVALID_CALL_CONTEXT","未知服务阶段");
    if(e.evaluation!=null) {
      if(job!=null||!user.equals(e.evaluation.owner())||e.calls>=2)throw new Failure("INVALID_CALL_CONTEXT","评测调用归属或请求序号无效");
    } else if(!user.equals(e.job.get("user_id"))||!Objects.equals(job,e.job.get("id")))
      throw new Failure("INVALID_CALL_CONTEXT","训练调用归属不匹配");
  }
  private void lockTraining(Execution e,String user,String job,String provider) {
    var sessions=db.queryForList("SELECT current_turn,status,user_id FROM training_session WHERE id=? FOR UPDATE",e.job.get("session_id"));
    if(sessions.isEmpty()||!user.equals(sessions.getFirst().get("user_id"))
        ||!Objects.equals(e.job.get("turn_id"),sessions.getFirst().get("current_turn"))
        ||!"PROCESSING".equals(sessions.getFirst().get("status")))throw new CancellationException("训练已不在当前轮");
    var jobs=db.queryForList("SELECT * FROM job WHERE id=? AND user_id=? AND state='RUNNING' AND lease_token=? AND lease_until>? FOR UPDATE",
        job,user,e.job.get("lease_token"),System.currentTimeMillis());
    if(jobs.isEmpty()||!Objects.equals(jobs.getFirst().get("session_id"),e.job.get("session_id"))
        ||!Objects.equals(jobs.getFirst().get("turn_id"),e.job.get("turn_id"))
        ||!Objects.equals(jobs.getFirst().get("stage"),e.job.get("stage"))
        ||!("ASR".equals(provider)?"ASR":"DIAGNOSE").equals(jobs.getFirst().get("stage")))throw new CancellationException("训练执行权或阶段失效");
  }
  private void lockEvaluation(Execution e,String provider) {
    var c=e.evaluation;
    var runs=db.queryForList("SELECT r.*,d.owner_id AS source_owner FROM eval_run r JOIN dataset_release d ON d.id=r.release_id WHERE r.id=? AND r.owner_user_id=?",c.run(),c.owner());
    if(runs.isEmpty())throw new Failure("INVALID_CALL_CONTEXT","评测运行不存在或预算主体不匹配");
    var before=runs.getFirst();
    // Global order: source sessions/feedback -> release -> run -> unit -> attempt -> daily budget.
    datasets.authorizeUse((String)before.get("source_owner"),(String)before.get("release_id"));
    var run=db.queryForMap("SELECT * FROM eval_run WHERE id=? FOR UPDATE",c.run());
    var units=db.queryForList("SELECT * FROM eval_unit WHERE id=? AND run_id=? FOR UPDATE",c.unit(),c.run());
    long now=databaseTime(db);
    if(units.isEmpty()||!"RUNNING".equals(run.get("state"))||!c.token().equals(run.get("execution_token"))
        ||((Number)run.get("lease_until")).longValue()<=now)throw new CancellationException("评测执行权已失效");
    var unit=units.getFirst();
    var attempts=db.queryForList("SELECT * FROM eval_attempt WHERE id=? AND unit_id=? AND run_id=? FOR UPDATE",c.attempt(),c.unit(),c.run());
    if(attempts.isEmpty()||!"RUNNING".equals(unit.get("state"))||!c.attempt().equals(unit.get("current_attempt_id"))
        ||!c.inputHash().equals(unit.get("input_hash"))||!"RUNNING".equals(attempts.getFirst().get("state"))
        ||!c.token().equals(attempts.getFirst().get("execution_token"))
        ||!("ASR".equals(provider)?"ASR":"DIAGNOSE").equals(unit.get("stage")))throw new CancellationException("评测单元或尝试不匹配");
    String column="ASR".equals(provider)?"asr":"llm";
    if(db.update("UPDATE eval_run SET "+column+"_calls="+column+"_calls+1,revision=revision+1 WHERE id=? AND "+column+"_calls<"+column+"_limit",c.run())!=1)
      throw new Failure("RUN_BUDGET_EXHAUSTED","本次评测调用上限已到达");
  }
  private static String requestHash(Request request) throws java.io.IOException {
    var digest=okio.HashingSink.sha256(okio.Okio.blackhole());
    try(var sink=okio.Okio.buffer(digest)) {
      sink.writeUtf8(request.method()+"\n"+request.url()+"\n");
      if(request.body()!=null)request.body().writeTo(sink);sink.flush();return digest.hash().hex();
    }
  }
  public String execute(String user,String job,String provider,String model,Request request,OkHttpClient http) throws Exception {
    Execution e=current.get();
    requireContext(e,user,job,provider);
    String hash=requestHash(request);
    long now=System.currentTimeMillis();
    var decision = circuitBreaker.tryAcquire(provider, now);
    if (!decision.permitted()) throw new Deferred("CIRCUIT_OPEN", decision.retryAtMs());
    var permit = decision.permit();
    try {
      if (enabled) limit(user, provider, now);
      return executeAllowed(e, user, job, provider, model, request, http, hash, now, permit);
    } finally {
      circuitBreaker.recordIgnored(permit);
    }
  }

  private void limit(String user, String provider, long now) {
    boolean asr = "ASR".equals(provider);
    String prefix = "blind:tb:{" + provider + "}:";
    long waitMs;
    try {
      waitMs = RedisTokenBucket.waitMs(redis, now, List.of(prefix + "u:{" + user + "}", prefix + "global"),
          asr ? asrUser : llmUser, asr ? asrGlobal : llmGlobal);
    } catch (RuntimeException ex) {
      throw new Deferred("LIMITER_UNAVAILABLE", now + 5000);
    }
    if (waitMs > 0) throw new Deferred("RATE_LIMITED", now + Math.max(1000L, waitMs));
  }

  private String executeAllowed(Execution e, String user, String job, String provider, String model,
      Request request, OkHttpClient http, String hash, long now, ProviderCircuitBreaker.Permit permit)
      throws IOException {
    String id=Support.id(),date=Training.today().toString();
    tx.executeWithoutResult(status->{
      if(e.evaluation==null)lockTraining(e,user,job,provider);else lockEvaluation(e,provider);
      // Insert only if absent; concurrent first calls are serialized by the unique key.
      db.update("INSERT INTO daily_usage(user_id,usage_date,calls) VALUES(?,?,0) ON DUPLICATE KEY UPDATE calls=calls",user,date);
      if(db.update("UPDATE daily_usage SET calls=calls+1 WHERE user_id=? AND usage_date=? AND calls<?",user,date,budget)!=1)
        throw new Failure("BUDGET_EXHAUSTED","今日调用预算已用完，次日可继续");
      if(e.evaluation==null&&!e.started) {
        if(db.update("UPDATE job SET attempts=attempts+1 WHERE id=? AND attempts<3",job)!=1)throw new Failure("ATTEMPTS_EXHAUSTED","本阶段执行次数已耗尽");
        bumpSessionVersion(e);
      }
      var c=e.evaluation;
      db.update("INSERT INTO provider_call(id,job_id,provider,started_at,model_name,stage,retry_generation,lease_token,repair_call,result,scope,budget_user_id,eval_run_id,eval_unit_id,eval_attempt_id,request_seq,request_hash) VALUES(?,?,?,?,?,?,?,?,?,'UNKNOWN',?,?,?,?,?,?,?)",
          id,job,provider,now,model,c==null?e.job.get("stage"):"ASR".equals(provider)?"ASR":"DIAGNOSE",c==null?e.job.get("retry_generation"):null,
          c==null?e.job.get("lease_token"):c.token(),e.calls>0,c==null?"TRAINING":"EVALUATION",user,
          c==null?null:c.run(),c==null?null:c.unit(),c==null?null:c.attempt(),e.calls+1,hash);
    });
    e.started=true;e.calls++;
    Call call=http.newCall(request);
    e.call=call;if(e.lost.get())call.cancel();
    String outcome="UNKNOWN",responseHash=null;Integer code=null;
    try {
      e.check();
      try(Response response=call.execute()) {
        code=response.code();
        if(!response.isSuccessful()) {
          outcome="FAILED";
          if(code==429||code>=500)throw new TemporaryFailure(code);
          throw new Failure(code==401||code==403?"PROVIDER_CONFIG":"PROVIDER_REJECTED","提供方拒绝请求 HTTP "+code);
        }
        String body=response.body()==null?"":response.body().string();
        responseHash=Support.hash(body);
        outcome="SUCCESS";
        circuitBreaker.recordSuccess(permit);
        return body;
      }
    } catch (IOException ex) {
      if (ex instanceof TemporaryFailure || !e.lost.get())
        circuitBreaker.recordUpstreamFailure(permit, System.currentTimeMillis());
      throw ex;
    } finally {
      e.call=null;
      org.slf4j.LoggerFactory.getLogger(CallControl.class).info("provider_call scope={} jobId={} runId={} unitId={} attemptId={} callId={} provider={} result={} http={}",
          e.evaluation==null?"TRAINING":"EVALUATION",job,e.evaluation==null?null:e.evaluation.run(),
          e.evaluation==null?null:e.evaluation.unit(),e.evaluation==null?null:e.evaluation.attempt(),id,provider,outcome,code);
      try {
        if(e.evaluation==null)db.update("UPDATE provider_call SET elapsed_ms=?,result=?,http_status=? WHERE id=?",System.currentTimeMillis()-now,outcome,code,id);
        else CallObservations.record(db,tx,e.evaluation,id,outcome,code,responseHash,System.currentTimeMillis()-now);
      }
      catch(RuntimeException ex) { org.slf4j.LoggerFactory.getLogger(CallControl.class).warn("call_record_update_failed callId={} jobId={}",id,job); }
    }
  }
}
