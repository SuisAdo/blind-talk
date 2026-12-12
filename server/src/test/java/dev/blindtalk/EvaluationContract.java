package dev.blindtalk;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import okhttp3.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 在复核契约上扩展评测台账、真实调用归属和预算事务验证。
 * 使用受控工程样本与本机替身，不增加实际真人标注数量。
 */
abstract class EvaluationContract extends QualityContract {
  @Autowired Providers providers;
  record Source(Case sample,DatasetPublisher publisher,String release) {}
  Source source(String text) throws Exception {
    var c=sample(true,text,false);reviewed(c);var p=publisher();var prepared=prepared(p,c,"v1");
    String id=(String)prepared.get("releaseId");p.publish(user,id);return new Source(c,p,id);
  }
  EvaluationLedger ledger(Source s){return new EvaluationLedger(db,tx,s.publisher());}
  EvaluationLedger.Plan plan(Source s,int limit){return new EvaluationLedger.Plan(Support.id(),s.release(),List.of(),1,limit,0);}
  @SuppressWarnings("unchecked") String unit(Map<String,Object> run){return (String)((List<Map<String,Object>>)run.get("units")).getFirst().get("id");}
  int usage(String owner){return db.queryForObject("SELECT COALESCE(SUM(calls),0) FROM daily_usage WHERE user_id=?",Integer.class,owner);}
  void revoke(Case c){var f=feedback.detail(user,c.id());feedback.permission(user,c.id(),new Feedback.Permission(((Number)f.get("version")).longValue(),false));}
  Request request(){return new Request.Builder().url("http://127.0.0.1:1/not-sent").post(RequestBody.create("{}",MediaType.parse("application/json"))).build();}
  String body(String quote){
    var diagnosis=Map.of("findings",List.of(Map.of("checkpoint","可见性与原子性","verdict","UNCERTAIN","quote",quote)),"followupId","mechanism","feedback","ENGINEERING_FIXTURE");
    return Support.json(Map.of("choices",List.of(Map.of("message",Map.of("content",Support.json(diagnosis))))));
  }
  class HttpFixture implements AutoCloseable {
    final HttpServer server;final AtomicInteger calls=new AtomicInteger();final AtomicReference<JsonNode> last=new AtomicReference<>();
    java.util.function.IntFunction<String> response;
    java.util.function.IntConsumer effect=n->{};volatile int status=200;boolean disconnect;
    HttpFixture(String text) throws Exception {
      response=n->body(text);server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
      server.createContext("/chat",exchange->{
        var bytes=exchange.getRequestBody().readAllBytes();last.set(Support.JSON.readTree(bytes));int n=calls.incrementAndGet();effect.accept(n);
        if(disconnect){exchange.close();return;}
        byte[] out=response.apply(n).getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(status,out.length);exchange.getResponseBody().write(out);exchange.close();
      });server.start();
    }
    String url(){return "http://127.0.0.1:"+server.getAddress().getPort()+"/chat";}
    Providers remote(CallControl control){return new Providers(db,control,"remote",url(),"fixture-key","deepseek-flash","","","",100);}
    Request request(){return new Request.Builder().url(url()).post(RequestBody.create("{}",MediaType.parse("application/json"))).build();}
    @Override public void close(){server.stop(0);}
  }

  @Test void fixedPlanIsIdempotentAndDemoUnitHasNoPaidCalls() throws Exception {
    var s=source("我还不清楚原子性");var l=ledger(s);var runner=new EvaluationSingleRound(l,providers,adapterControl(100));
    var input=plan(s,4);var run=runner.create(user,input);String id=(String)run.get("id"),unit=unit(run);
    assertThat(runner.create(user,input).get("id")).isEqualTo(id);
    assertThatThrownBy(()->runner.create(user,new EvaluationLedger.Plan(input.requestId(),s.release(),List.of(),2,4,0))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    var done=runner.execute(user,id,unit,false);assertThat(done.get("state")).isEqualTo("COMPLETED");assertThat(done.get("llm_calls")).isEqualTo(0);
    assertThat(db.queryForObject("SELECT state FROM eval_unit WHERE id=?",String.class,unit)).isEqualTo("SUCCEEDED");
    assertThatThrownBy(()->runner.execute(user,id,unit,false)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    assertThat(usage(user)).isZero();assertThat(db.queryForObject("SELECT COUNT(*) FROM provider_call WHERE eval_run_id=?",Integer.class,id)).isZero();
    assertThat(Feedback.canonical(done)).doesNotContain("execution_token","lease_token");
  }

  @Test void remoteRequiresLiveAndChangedImplementationCannotConsumeBudget() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=ledger(s);
    try(var http=new HttpFixture(text)) {
      var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,4));String id=(String)run.get("id");
      assertThatThrownBy(()->runner.execute(user,id,unit(run),false)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
      var changed=new LinkedHashMap<>(runner.identity());changed.put("codeHash","0".repeat(64));
      assertThatThrownBy(()->l.begin(user,id,unit(run),changed)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
      assertThat(http.calls).hasValue(0);assertThat(usage(user)).isZero();assertThat(db.queryForObject("SELECT state FROM eval_run WHERE id=?",String.class,id)).isEqualTo("CREATED");
    }
  }

  @Test void repairHasItsOwnCallSequenceAndReferenceNeverLeaksIntoRequest() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=ledger(s);
    try(var http=new HttpFixture(text)) {
      http.response=n->body(n==1?"伪造引用":text);var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);
      var run=runner.create(user,plan(s,4));String id=(String)run.get("id");var done=runner.execute(user,id,unit(run),true);
      assertThat(done.get("state")).isEqualTo("COMPLETED");assertThat(http.calls).hasValue(2);assertThat(usage(user)).isEqualTo(2);
      var calls=db.queryForList("SELECT * FROM provider_call WHERE eval_run_id=? ORDER BY request_seq",id);
      assertThat(calls).hasSize(2);assertThat(calls).allSatisfy(c->{assertThat(c.get("scope")).isEqualTo("EVALUATION");assertThat(c.get("job_id")).isNull();assertThat(c.get("budget_user_id")).isEqualTo(user);assertThat(c.get("result")).isEqualTo("SUCCESS");assertThat(c.get("request_hash").toString()).hasSize(64);});
      assertThat(calls.get(0).get("repair_call")).isEqualTo(false);assertThat(calls.get(1).get("repair_call")).isEqualTo(true);
      assertThat(calls.get(0).get("request_hash")).isNotEqualTo(calls.get(1).get("request_hash"));
      var modelInput=http.last.get().path("messages").get(1).path("content").asText();
      assertThat(modelInput).doesNotContain("ENGINEERING_FIXTURE reference must not enter model input","referenceText","allowedFollowupIds","fixture-reviewer-private");
      assertThat(db.queryForObject("SELECT llm_calls FROM eval_run WHERE id=?",Integer.class,id)).isEqualTo(2);
    }
  }

  @Test void transportSuccessIsNotDiagnosisSuccess() throws Exception {
    var s=source("我还不清楚原子性");var l=ledger(s);
    try(var http=new HttpFixture("不是原话")) {
      var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,4));
      runner.execute(user,(String)run.get("id"),unit(run),true);
      assertThat(db.queryForObject("SELECT state FROM eval_unit WHERE id=?",String.class,unit(run))).isEqualTo("FAILED");
      assertThat(db.queryForList("SELECT result FROM provider_call WHERE eval_run_id=?",String.class,run.get("id"))).containsExactly("SUCCESS","SUCCESS");
      assertThat(db.queryForObject("SELECT result_payload FROM eval_unit WHERE id=?",String.class,unit(run))).isNull();assertThat(usage(user)).isEqualTo(2);
      // Valid HTTP output is still unconfirmed when the acceptance transaction cannot commit.
      var interrupted=new EvaluationLedger(db,tx,s.publisher()) {
        @Override public Map<String,Object> finish(CallControl.Evaluation c,String state,String error,Object result) {
          if("SUCCEEDED".equals(state))throw new org.springframework.dao.TransientDataAccessResourceException("ENGINEERING_FIXTURE acceptance transaction unavailable");
          return super.finish(c,state,error,result);
        }
      };
      http.response=n->body("我还不清楚原子性");var interruptedRunner=new EvaluationSingleRound(interrupted,http.remote(control),control);
      var next=interruptedRunner.create(user,plan(s,4));interruptedRunner.execute(user,(String)next.get("id"),unit(next),true);
      assertThat(db.queryForObject("SELECT state FROM eval_unit WHERE id=?",String.class,unit(next))).isEqualTo("UNKNOWN");
      assertThat(db.queryForObject("SELECT result FROM provider_call WHERE eval_run_id=?",String.class,next.get("id"))).isEqualTo("SUCCESS");
      assertThat(db.queryForObject("SELECT result_payload FROM eval_unit WHERE id=?",String.class,unit(next))).isNull();
    }
  }

  @Test void runLimitRejectsRepairAndRollsBackDailyReservation() throws Exception {
    var s=source("我还不清楚原子性");var l=ledger(s);
    try(var http=new HttpFixture("不是原话")) {
      var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,1));
      var done=runner.execute(user,(String)run.get("id"),unit(run),true);
      assertThat(done.get("state")).isEqualTo("INCOMPLETE");assertThat(done.get("llm_calls")).isEqualTo(1);assertThat(http.calls).hasValue(1);assertThat(usage(user)).isEqualTo(1);
      assertThat(db.queryForObject("SELECT error_code FROM eval_unit WHERE id=?",String.class,unit(run))).isEqualTo("RUN_BUDGET_EXHAUSTED");
    }
  }

  @Test void trainingAndEvaluationContendForSameDailyBudget() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=ledger(s);var control=adapterControl(1);
    try(var http=new HttpFixture(text);var threads=Executors.newFixedThreadPool(2)) {
      var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,4));
      var evaluation=l.begin(user,(String)run.get("id"),unit(run),runner.identity());var job=submit(newSession(),Support.id(),text);var claimed=worker.claim((String)job.get("id"));
      var barrier=new CyclicBarrier(2);var successes=new AtomicInteger();var refusals=new AtomicInteger();
      java.util.function.Consumer<Boolean> action=eval->{
        if(eval)control.bind(evaluation);else control.bind(claimed);
        try{barrier.await();control.execute(user,eval?null:(String)job.get("id"),"LLM","fixture",http.request(),new OkHttpClient());successes.incrementAndGet();}
        catch(CallControl.Failure e){assertThat(e.code).isEqualTo("BUDGET_EXHAUSTED");refusals.incrementAndGet();}
        catch(Exception e){throw new RuntimeException(e);}finally{control.clear();}
      };
      var a=threads.submit(()->action.accept(true));var b=threads.submit(()->action.accept(false));a.get(20,TimeUnit.SECONDS);b.get(20,TimeUnit.SECONDS);
      assertThat(successes).hasValue(1);assertThat(refusals).hasValue(1);assertThat(http.calls).hasValue(1);assertThat(usage(user)).isEqualTo(1);
      assertThat(db.queryForObject("SELECT COUNT(*) FROM provider_call WHERE budget_user_id=?",Integer.class,user)).isEqualTo(1);
      int evalCalls=db.queryForObject("SELECT COUNT(*) FROM provider_call WHERE eval_run_id=?",Integer.class,run.get("id"));
      assertThat(db.queryForObject("SELECT llm_calls FROM eval_run WHERE id=?",Integer.class,run.get("id"))).isEqualTo(evalCalls);
      assertThat(training.calls(user,(String)job.get("id"))).hasSize(1-evalCalls);
    }
  }

  @Test void budgetPrincipalCanDifferFromAuthorButOtherUserCannotInspectRun() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=ledger(s);
    String budget=auth.register("budget_"+Support.id().replace("-","").substring(0,16),"fixture-password").get("userId");
    try(var http=new HttpFixture(text)) {
      var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(budget,plan(s,4));
      runner.execute(budget,(String)run.get("id"),unit(run),true);
      assertThat(usage(user)).isZero();assertThat(usage(budget)).isEqualTo(1);
      assertThatThrownBy(()->l.inspect(user,(String)run.get("id"))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
      var plan=(JsonNode)Support.JSON.valueToTree(run.get("plan"));assertThat(plan.path("sourceOwner").asText()).isEqualTo(user);assertThat(plan.path("budgetOwner").asText()).isEqualTo(budget);
      var calls=db.queryForMap("SELECT scope,job_id,budget_user_id FROM provider_call WHERE eval_run_id=?",run.get("id"));assertThat(calls.get("job_id")).isNull();assertThat(calls.get("budget_user_id")).isEqualTo(budget);
    }
  }

  @Test void revokedSourceStopsRepairWithoutAnotherBudgetReservation() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=ledger(s);
    try(var http=new HttpFixture("伪造引用")) {
      http.effect=n->{if(n==1)revoke(s.sample());};var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,4));
      runner.execute(user,(String)run.get("id"),unit(run),true);
      assertThat(http.calls).hasValue(1);assertThat(usage(user)).isEqualTo(1);
      assertThat(db.queryForObject("SELECT state FROM eval_unit WHERE id=?",String.class,unit(run))).isEqualTo("SKIPPED");
      assertThat(db.queryForObject("SELECT llm_calls FROM eval_run WHERE id=?",Integer.class,run.get("id"))).isEqualTo(1);
    }
  }

  @Test void unknownRequestIsNotAutomaticallyRepeatedAndKnownHttpFailureIsSeparate() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=ledger(s);
    try(var http=new HttpFixture(text)) {
      http.disconnect=true;var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,4));String id=(String)run.get("id");
      runner.execute(user,id,unit(run),true);assertThat(http.calls).hasValue(1);assertThat(usage(user)).isEqualTo(1);
      assertThat(db.queryForObject("SELECT state FROM eval_unit WHERE id=?",String.class,unit(run))).isEqualTo("UNKNOWN");
      assertThat(db.queryForObject("SELECT result FROM provider_call WHERE eval_run_id=?",String.class,id)).isEqualTo("UNKNOWN");
      assertThatThrownBy(()->runner.execute(user,id,unit(run),true)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);assertThat(http.calls).hasValue(1);
      http.disconnect=false;http.status=429;var next=runner.create(user,plan(s,4));runner.execute(user,(String)next.get("id"),unit(next),true);
      assertThat(db.queryForObject("SELECT state FROM eval_unit WHERE id=?",String.class,unit(next))).isEqualTo("WAITING");
      assertThat(db.queryForObject("SELECT result FROM provider_call WHERE eval_run_id=?",String.class,next.get("id"))).isEqualTo("FAILED");
    }
  }

  @Test void absentOrForgedContextCannotCreateCallsAndOldRemoteRunnerIsBlocked() throws Exception {
    String text="我还不清楚原子性";
    try(var http=new HttpFixture(text)) {
      var control=adapterControl(100);var remote=http.remote(control);
      assertThatThrownBy(()->control.execute(user,Support.id(),"LLM","fixture",http.request(),new OkHttpClient())).isInstanceOf(CallControl.Failure.class);
      var job=submit(newSession(),Support.id(),text);var claimed=worker.claim((String)job.get("id"));var forged=new HashMap<>(claimed);forged.put("id",Support.id());control.bind(forged);
      try{assertThatThrownBy(()->control.execute(user,(String)forged.get("id"),"LLM","fixture",http.request(),new OkHttpClient())).isInstanceOf(CancellationException.class);}finally{control.clear();}
      var old=new EvaluationRunner(catalog,remote,db,qualityDir.resolve("forbidden.json").toString());
      assertThatThrownBy(()->old.run(new org.springframework.boot.DefaultApplicationArguments())).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
      assertThat(http.calls).hasValue(0);assertThat(usage(user)).isZero();
    }
  }

  @Test void duplicateAttemptSequenceAndLostTokenCannotAuthorizeAgain() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=ledger(s);
    try(var http=new HttpFixture(text)) {
      var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,4));
      var c=l.begin(user,(String)run.get("id"),unit(run),runner.identity());control.bind(c);
      try{control.execute(user,null,"LLM","fixture",http.request(),new OkHttpClient());}finally{control.clear();}
      control.bind(c);
      try{assertThatThrownBy(()->control.execute(user,null,"LLM","fixture",http.request(),new OkHttpClient())).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);}finally{control.clear();}
      assertThat(usage(user)).isEqualTo(1);assertThat(db.queryForObject("SELECT llm_calls FROM eval_run WHERE id=?",Integer.class,run.get("id"))).isEqualTo(1);
      db.update("UPDATE eval_run SET execution_token=? WHERE id=?",Support.id(),run.get("id"));control.bind(c);
      try{assertThatThrownBy(()->control.execute(user,null,"LLM","fixture",http.request(),new OkHttpClient())).isInstanceOf(CancellationException.class);}finally{control.clear();}
      assertThatThrownBy(()->l.finish(c,"SUCCEEDED",null,Map.of("invalid","late"))).isInstanceOf(CancellationException.class);
      assertThat(http.calls).hasValue(1);assertThat(db.queryForObject("SELECT result_payload FROM eval_unit WHERE id=?",String.class,unit(run))).isNull();
    }
  }

  @Test void compositeReferencesRejectMixedRunsOwnersAndScopeShapes() throws Exception {
    var s=source("我还不清楚原子性");var l=ledger(s);var runner=new EvaluationSingleRound(l,providers,adapterControl(100));
    var a=runner.create(user,plan(s,4));var b=runner.create(user,plan(s,4));var ca=l.begin(user,(String)a.get("id"),unit(a),runner.identity());var cb=l.begin(user,(String)b.get("id"),unit(b),runner.identity());
    String sql="INSERT INTO provider_call(id,provider,started_at,result,scope,budget_user_id,eval_run_id,eval_unit_id,eval_attempt_id,request_seq,request_hash) VALUES(?,'LLM',1,'UNKNOWN','EVALUATION',?,?,?,?,1,?)";
    assertThatThrownBy(()->db.update(sql,Support.id(),user,ca.run(),ca.unit(),cb.attempt(),"0".repeat(64))).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    String other=auth.register("other_"+Support.id().replace("-","").substring(0,16),"fixture-password").get("userId");
    assertThatThrownBy(()->db.update(sql,Support.id(),other,ca.run(),ca.unit(),ca.attempt(),"0".repeat(64))).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    assertThatThrownBy(()->db.update("INSERT INTO provider_call(id,provider,started_at,scope,budget_user_id,job_id) VALUES(?,'LLM',1,'EVALUATION',?,NULL)",Support.id(),user)).isInstanceOf(org.springframework.dao.DataAccessException.class).satisfies(e->assertThat(e.getMessage().toLowerCase(Locale.ROOT)).contains("call_source_shape"));
    assertThatThrownBy(()->db.update("INSERT INTO provider_call(id,provider,started_at,scope,legacy_origin) VALUES(?,'LLM',1,'LEGACY_UNKNOWN','fake')",Support.id())).isInstanceOf(org.springframework.dao.DataAccessException.class).satisfies(e->assertThat(e.getMessage().toLowerCase(Locale.ROOT)).contains("call_source_shape"));
    assertThat(usage(user)).isZero();
  }

  @Test void v6MigrationClassifiesOnlyProvableTrainingAndPreservesLegacyOrigin() throws Exception {
    String suffix=Support.id().replace("-","");String url="jdbc:h2:mem:eval_upgrade_"+suffix+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",username="sa",password="";
    try(var connection=db.getDataSource().getConnection()) {
      if(connection.getMetaData().getURL().startsWith("jdbc:mysql:")) {
        var mysql=MySqlTrainingTest.MYSQL;String schema="eval_upgrade_"+suffix;
        var admin=new org.springframework.jdbc.datasource.DriverManagerDataSource(mysql.getJdbcUrl(),"root",mysql.getPassword());new org.springframework.jdbc.core.JdbcTemplate(admin).execute("CREATE DATABASE "+schema);
        url=mysql.getJdbcUrl().replace("/"+mysql.getDatabaseName(),"/"+schema);username="root";password=mysql.getPassword();
      }
    }
    var source=new org.springframework.jdbc.datasource.DriverManagerDataSource(url,username,password);
    org.flywaydb.core.Flyway.configure().dataSource(source).locations("classpath:db/migration").target("6").load().migrate();var old=new org.springframework.jdbc.core.JdbcTemplate(source);
    old.update("INSERT INTO app_user(id,username,password_hash) VALUES('u','u','fixture')");
    old.update("INSERT INTO training_session(id,user_id,question_id,status,current_turn,created_at) VALUES('s','u','volatile-v1','COMPLETED','t',1)");
    old.update("INSERT INTO training_turn(id,session_id,turn_number,kind,prompt_id,prompt_text,reference_text,transcript,created_at) VALUES('t','s',1,'MAIN','main','p','r','原文',1)");
    old.update("INSERT INTO job(id,user_id,session_id,turn_id,request_id,request_hash,stage,state,created_at) VALUES('j','u','s','t','request','hash','DIAGNOSE','COMPLETED',1)");
    old.update("INSERT INTO provider_call(id,job_id,provider,started_at,result) VALUES('known','j','LLM',7,'SUCCESS'),('unknown','random-old-job','LLM',9,'UNKNOWN')");
    old.update("INSERT INTO daily_usage(user_id,usage_date,calls) VALUES('evaluation-old-user','2026-11-01',5)");
    org.flywaydb.core.Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
    var known=old.queryForMap("SELECT * FROM provider_call WHERE id='known'");assertThat(known.get("scope")).isEqualTo("TRAINING");assertThat(known.get("budget_user_id")).isEqualTo("u");assertThat(known.get("job_id")).isEqualTo("j");
    var unknown=old.queryForMap("SELECT * FROM provider_call WHERE id='unknown'");assertThat(unknown.get("scope")).isEqualTo("LEGACY_UNKNOWN");assertThat(unknown.get("legacy_origin")).isEqualTo("random-old-job");assertThat(unknown.get("job_id")).isNull();assertThat(unknown.get("budget_user_id")).isNull();assertThat(unknown.get("result")).isEqualTo("UNKNOWN");assertThat(((Number)unknown.get("started_at")).longValue()).isEqualTo(9);
    assertThat(old.queryForObject("SELECT calls FROM daily_usage WHERE user_id='evaluation-old-user'",Integer.class)).isEqualTo(5);
    assertThatThrownBy(()->old.update("INSERT INTO provider_call(id,job_id,provider,started_at,scope,budget_user_id) VALUES('bad','absent','LLM',1,'TRAINING','u')")).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
  }

  @Test void limiterFailureDoesNotReserveEitherBudgetOrSendRequest() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=ledger(s);
    var unavailable=org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class,
        invocation->{throw new IllegalStateException("ENGINEERING_FIXTURE limiter unavailable");});
    var control=new CallControl(db,tx,unavailable,publishedDatasets,training,circuitBreaker,true,100,5,10,30,30);
    try(var http=new HttpFixture(text)) {
      var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,4));
      var done=runner.execute(user,(String)run.get("id"),unit(run),true);
      assertThat(done.get("state")).isEqualTo("WAITING");assertThat(done.get("llm_calls")).isEqualTo(0);assertThat(usage(user)).isZero();assertThat(http.calls).hasValue(0);
      assertThat(db.queryForObject("SELECT error_code FROM eval_unit WHERE id=?",String.class,unit(run))).isEqualTo("LIMITER_UNAVAILABLE");
      assertThat(db.queryForObject("SELECT COUNT(*) FROM provider_call WHERE eval_run_id=?",Integer.class,run.get("id"))).isZero();
    }
  }

  @Test void inputDriftAndWithdrawalBeforeBeginningCannotCreateAnAttempt() throws Exception {
    var s=source("我还不清楚原子性");var l=ledger(s);var runner=new EvaluationSingleRound(l,providers,adapterControl(100));
    var run=runner.create(user,plan(s,4));String unit=unit(run);
    var saved=Support.read(db.queryForObject("SELECT case_payload FROM eval_unit WHERE id=?",String.class,unit),JsonNode.class);
    ((com.fasterxml.jackson.databind.node.ObjectNode)saved.path("executionInput")).put("answer","被替换的回答");
    db.update("UPDATE eval_unit SET case_payload=? WHERE id=?",Feedback.canonical(saved),unit);
    assertThatThrownBy(()->runner.execute(user,(String)run.get("id"),unit,false)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    var second=runner.create(user,plan(s,4));revoke(s.sample());
    assertThatThrownBy(()->runner.execute(user,(String)second.get("id"),unit(second),false)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM eval_attempt WHERE run_id IN (?,?)",Integer.class,run.get("id"),second.get("id"))).isZero();assertThat(usage(user)).isZero();
  }
}
