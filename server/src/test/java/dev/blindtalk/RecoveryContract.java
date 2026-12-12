package dev.blindtalk;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

/**
 * 在评测契约上扩展租约接管、未知重试、迟到观察和一致性报告验证。
 * 控制故障窗口并使用工程标签；不把替身结果解释为真实模型效果。
 */
abstract class RecoveryContract extends EvaluationContract {
  @Test void pairedPlanKeepsSameInputAndReportsMissingArmsBeforeResuming() throws Exception {
    String text="我还不清楚原子性";
    var s=source(text);var ledger=ledger(s);var requests=new ArrayList<JsonNode>();
    try(var http=new HttpFixture(text)) {
      http.effect=n->requests.add(http.last.get());
      var control=adapterControl(100);
      var runner=new EvaluationSingleRound(ledger,http.remote(control),control);
      rejected(()->runner.create(user,new EvaluationLedger.Plan(Support.id(),s.release(),List.of(),2,3,0,true,false)));
      var run=runner.create(user,new EvaluationLedger.Plan(Support.id(),s.release(),List.of(),2,4,0,true,false));
      String id=(String)run.get("id");
      assertThat(db.queryForList("SELECT DISTINCT input_hash FROM eval_unit WHERE run_id=?",String.class,id)).hasSize(1);
      runner.execute(user,id,unit(run),true);
      var reports=reports(s,ledger);
      var partial=report((String)reports.freeze(user,id,Support.id()).get("reportId"));
      assertThat(partial.path("pairing").path("incompletePairs").asInt()).isEqualTo(2);
      assertThat(partial.path("states").path("PENDING").asInt()).isEqualTo(3);

      runner.resume(user,id,true);runner.resume(user,id,true);
      assertThat(http.calls).hasValue(4);
      assertThat(usage(user)).isEqualTo(4);
      assertThat(requests).allSatisfy(request->{
        var modelInput=Support.read(request.path("messages").get(1).path("content").asText(),JsonNode.class);
        assertThat(modelInput.path("answer").asText()).isEqualTo(text);
        assertThat(modelInput.toString()).doesNotContain("ENGINEERING_FIXTURE reference");
      });
      assertThat(requests.stream().filter(r->r.path("messages").get(0).path("content").asText().contains("术语同音错字"))).hasSize(2);
      var complete=report((String)reports.freeze(user,id,Support.id()).get("reportId"));
      assertThat(complete.path("completePairs").asInt()).isEqualTo(2);
      assertThat(complete.path("pairing").path("actualRoute").path("bothHit").asInt()).isEqualTo(2);
      assertThat(complete.path("quality").path("engineeringFixtureUnits").asInt()).isEqualTo(4);
      assertThat(complete.toString()).doesNotContain(text);
      revoke(s.sample());
      var withdrawn=report((String)reports.freeze(user,id,Support.id()).get("reportId"));
      assertThat(withdrawn.path("completePairs").asInt()).isZero();
      assertThat(withdrawn.path("pairing").path("plannedPairs").asInt()).isEqualTo(2);
    }
  }

  @Test void replayAsrUsesTheOriginalAudioUnderItsOwnBudgetAndKeepsDiagnosisInput() throws Exception {
    var ffmpeg=System.getenv("D_EVAL_FFMPEG");
    org.junit.jupiter.api.Assumptions.assumeTrue(ffmpeg!=null,"使用已有 FFmpeg 执行真实转码");
    byte[] wav=new byte[44+3200];
    var bytes=java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    bytes.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(wav.length-8)
        .put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(16)
        .putShort((short)1).putShort((short)1).putInt(16000).putInt(32000)
        .putShort((short)2).putShort((short)16).put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(3200);
    String original="两个县程不能保证2次";
    var sample=sample(true,original,wav);
    var h=human(sample,0,null);
    reviews.review(user,"fixture",new QualityReview.Input(h.requestId(),h.feedbackId(),0,h.sourceHash(),h.conclusion(),
        h.labelStatus(),h.reviewSource(),h.reason(),true,true,true,"两个线程不能保证2次",h.verdicts(),h.allowedFollowupIds(),false,null));
    var publisher=publisher();
    String release=(String)prepared(publisher,sample,"audio-pair").get("releaseId");
    publisher.publish(user,release);
    var source=new Source(sample,publisher,release);
    var ledger=ledger(source);
    try(var http=new HttpFixture(original)) {
      var asrRequests=new AtomicInteger();
      http.server.createContext("/asr",exchange->{
        byte[] input=exchange.getRequestBody().readAllBytes();
        if(exchange.getRequestHeaders().getFirst("Content-Type").contains("multipart/form-data")
            &&new String(input,java.nio.charset.StandardCharsets.ISO_8859_1).contains("RIFF"))asrRequests.incrementAndGet();
        byte[] payload=Support.json(Map.of("text","两个线程不能保证2次")).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200,payload.length);exchange.getResponseBody().write(payload);exchange.close();
      });
      var control=adapterControl(100);
      var remote=new Providers(db,control,"remote",http.url(),"fixture-key","deepseek-flash",
          http.url().replace("/chat","/asr"),"fixture-key","ASR-fixture",100);
      var runner=new EvaluationSingleRound(ledger,remote,control,
          new AudioStorage(db,tx,training,"local",qualityDir.toString(),"http://127.0.0.1:1","fixture","fixture-test","fixture",ffmpeg){
            @Override public java.io.InputStream open(String owner,String id) throws Exception {return storage.open(owner,id);}
          });
      var run=runner.create(user,new EvaluationLedger.Plan(Support.id(),release,List.of(),1,2,1,true,true));
      String id=(String)run.get("id");
      var done=runner.resume(user,id,true);runner.resume(user,id,true);
      assertThat(done.get("state")).isEqualTo("COMPLETED");
      assertThat(http.calls).hasValue(2);
      assertThat(asrRequests).hasValue(1);
      assertThat(usage(user)).isEqualTo(3);
      var input=http.last.get().path("messages").get(1).path("content").asText();
      assertThat(input).contains(original).doesNotContain("两个线程不能保证2次");
      var snapshot=report((String)reports(source,ledger).freeze(user,id,Support.id()).get("reportId"));
      var asr=snapshot.path("asrComparison");
      assertThat(asr.path("scored").asInt()).isEqualTo(1);
      assertThat(asr.path("originalEdits").asInt()).isEqualTo(1);
      assertThat(asr.path("replayEdits").asInt()).isZero();
      assertThat(snapshot.path("reservedAsrCalls").asInt()).isEqualTo(1);
      assertThat(snapshot.toString()).doesNotContain(original,"两个线程不能保证2次");
    }
  }

  EvaluationReports reports(Source s,EvaluationLedger ledger){return new EvaluationReports(db,tx,ledger,s.publisher(),new QualityFiles(qualityDir.toString()));}
  String reserve(CallControl.Evaluation c,String outcome) {
    String id=Support.id();tx.executeWithoutResult(status->{
      db.update("INSERT INTO daily_usage(user_id,usage_date,calls) VALUES(?,?,1) ON DUPLICATE KEY UPDATE calls=calls+1",c.owner(),Training.today().toString());
      db.update("UPDATE eval_run SET llm_calls=llm_calls+1,revision=revision+1 WHERE id=?",c.run());
      db.update("INSERT INTO provider_call(id,provider,started_at,result,scope,budget_user_id,eval_run_id,eval_unit_id,eval_attempt_id,request_seq,request_hash,lease_token) VALUES(?,'LLM',?,?,'EVALUATION',?,?,?,?,1,?,?)",
          id,CallControl.databaseTime(db),outcome,c.owner(),c.run(),c.unit(),c.attempt(),"0".repeat(64),c.token());
    });return id;
  }
  JsonNode report(String id){return Support.read(db.queryForObject("SELECT payload FROM eval_report WHERE id=?",String.class,id),JsonNode.class);}
  void expire(String run){db.update("UPDATE eval_run SET lease_until=0 WHERE id=?",run);}
  static void until(java.util.function.BooleanSupplier condition) throws Exception {
    long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);while(!condition.getAsBoolean()){if(System.nanoTime()>deadline)throw new AssertionError("condition deadline");Thread.sleep(20);}
  }

  @Test void expiredOwnerBeforeAuthorizationRecoversWithoutCostAndRejectsOldResult() throws Exception {
    var s=source("我还不清楚原子性");var l=ledger(s);var runner=new EvaluationSingleRound(l,providers,adapterControl(100));var run=runner.create(user,plan(s,4));String id=(String)run.get("id");
    var old=l.begin(user,id,unit(run),runner.identity());
    assertThatThrownBy(()->l.acquire(user,id,runner.identity())).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    assertThat(l.renew(new EvaluationLedger.Lease(user,id,old.token()))).isTrue();expire(id);
    var next=l.acquire(user,id,runner.identity());assertThat(next.token()).isNotEqualTo(old.token());assertThat(l.renew(new EvaluationLedger.Lease(user,id,old.token()))).isFalse();
    assertThat(db.queryForObject("SELECT error_code FROM eval_attempt WHERE id=?",String.class,old.attempt())).isEqualTo("RECOVERED_BEFORE_AUTH");
    assertThatThrownBy(()->l.finish(old,"SUCCEEDED",null,Map.of("late",true))).isInstanceOf(CancellationException.class);
    l.release(next);var done=runner.resume(user,id,false);assertThat(done.get("state")).isEqualTo("COMPLETED");
    assertThat(db.queryForObject("SELECT COUNT(*) FROM eval_attempt WHERE unit_id=?",Integer.class,old.unit())).isEqualTo(2);assertThat(usage(user)).isZero();
  }

  @Test void authorizedCrashStaysUnknownEvenIfTransportSaysSuccess() throws Exception {
    for(String transport:List.of("UNKNOWN","SUCCESS")) {
      var sample=sample(true,"我还不清楚原子性",false);reviewed(sample);var publisher=publisher();var prepared=prepared(publisher,sample,"v-"+transport.toLowerCase(Locale.ROOT));
      String release=(String)prepared.get("releaseId");publisher.publish(user,release);var s=new Source(sample,publisher,release);
      var l=ledger(s);var runner=new EvaluationSingleRound(l,providers,adapterControl(100));var run=runner.create(user,plan(s,4));String id=(String)run.get("id");
      var c=l.begin(user,id,unit(run),runner.identity());reserve(c,transport);expire(id);var recovered=runner.resume(user,id,false);
      assertThat(recovered.get("state")).isEqualTo("INCOMPLETE");assertThat(db.queryForObject("SELECT state FROM eval_unit WHERE id=?",String.class,c.unit())).isEqualTo("UNKNOWN");
      runner.resume(user,id,false);assertThat(db.queryForObject("SELECT COUNT(*) FROM eval_attempt WHERE unit_id=?",Integer.class,c.unit())).isEqualTo(1);
      assertThat(db.queryForObject("SELECT result_payload FROM eval_unit WHERE id=?",String.class,c.unit())).isNull();
    }
    assertThat(usage(user)).isEqualTo(2);
  }

  @Test void successfulUnitsAreSkippedWhenRestOfBatchResumes() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=ledger(s);
    try(var http=new HttpFixture(text)) {
      var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);
      var run=runner.create(user,new EvaluationLedger.Plan(Support.id(),s.release(),List.of(),2,6,0));String id=(String)run.get("id");
      runner.execute(user,id,unit(run),true);assertThat(http.calls).hasValue(1);
      db.update("UPDATE eval_run SET state='RUNNING',execution_token=?,lease_until=0 WHERE id=?",Support.id(),id);
      var done=runner.resume(user,id,true);assertThat(done.get("state")).isEqualTo("COMPLETED");assertThat(http.calls).hasValue(2);assertThat(usage(user)).isEqualTo(2);
      runner.resume(user,id,true);assertThat(http.calls).hasValue(2);assertThat(db.queryForObject("SELECT COUNT(*) FROM eval_attempt WHERE run_id=?",Integer.class,id)).isEqualTo(2);
    }
  }

  @Test void explicitUnknownRetryIsIdempotentAndCreatesNewAttemptAndCall() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=ledger(s);
    try(var http=new HttpFixture(text)) {
      var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,4));String id=(String)run.get("id");
      var c=l.begin(user,id,unit(run),runner.identity());String original=reserve(c,"UNKNOWN");expire(id);runner.resume(user,id,true);
      String request=Support.id();l.retry(user,id,c.unit(),c.attempt(),request,"ENGINEERING_FIXTURE retry uncertain call",true);
      l.retry(user,id,c.unit(),c.attempt(),request,"ENGINEERING_FIXTURE retry uncertain call",true);
      assertThat(http.calls).hasValue(0);assertThat(usage(user)).isEqualTo(1);
      runner.resume(user,id,true);assertThat(http.calls).hasValue(1);assertThat(usage(user)).isEqualTo(2);
      assertThat(db.queryForObject("SELECT state FROM eval_attempt WHERE id=?",String.class,c.attempt())).isEqualTo("UNKNOWN");
      assertThat(db.queryForObject("SELECT result FROM provider_call WHERE id=?",String.class,original)).isEqualTo("UNKNOWN");
      assertThat(db.queryForObject("SELECT COUNT(*) FROM eval_attempt WHERE unit_id=?",Integer.class,c.unit())).isEqualTo(2);
      l.retry(user,id,c.unit(),c.attempt(),request,"ENGINEERING_FIXTURE retry uncertain call",true);runner.resume(user,id,true);assertThat(http.calls).hasValue(1);
      assertThatThrownBy(()->l.retry(user,id,c.unit(),c.attempt(),request,"different",true)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
      assertThatThrownBy(()->l.retry(user,id,c.unit(),c.attempt(),Support.id(),"stale",true)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
      assertThat(db.queryForObject("SELECT COUNT(*) FROM eval_retry_request WHERE run_id=?",Integer.class,id)).isEqualTo(1);
    }
  }

  @Test void lateAndContradictoryObservationsDoNotChangeUnknownUnitOrBudget() throws Exception {
    var s=source("我还不清楚原子性");var l=ledger(s);var runner=new EvaluationSingleRound(l,providers,adapterControl(100));var run=runner.create(user,plan(s,4));String id=(String)run.get("id");
    var c=l.begin(user,id,unit(run),runner.identity());String call=reserve(c,"UNKNOWN");expire(id);runner.resume(user,id,false);
    CallObservations.record(db,tx,c,call,"SUCCESS",200,"1".repeat(64),120);
    CallObservations.record(db,tx,c,call,"SUCCESS",200,"1".repeat(64),150);
    CallObservations.record(db,tx,c,call,"FAILED",500,null,160);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM call_observation WHERE call_id=?",Integer.class,call)).isEqualTo(2);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM call_observation WHERE call_id=? AND late=true",Integer.class,call)).isEqualTo(2);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM call_observation WHERE call_id=? AND conflicting=true",Integer.class,call)).isEqualTo(1);
    assertThat(db.queryForObject("SELECT result FROM provider_call WHERE id=?",String.class,call)).isEqualTo("UNKNOWN");assertThat(usage(user)).isEqualTo(1);
    assertThat(db.queryForObject("SELECT state FROM eval_unit WHERE id=?",String.class,c.unit())).isEqualTo("UNKNOWN");
    assertThatThrownBy(()->CallObservations.record(db,tx,new CallControl.Evaluation(user,id,c.unit(),c.attempt(),Support.id(),c.inputHash()),call,"SUCCESS",200,null,1)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
  }

  @Test void heartbeatKeepsLongCallOwnedAndRejectsSecondProcess() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=new EvaluationLedger(db,tx,s.publisher(),1800,100);
    try(var http=new HttpFixture(text);var thread=Executors.newSingleThreadExecutor()) {
      var entered=new CountDownLatch(1);var release=new CountDownLatch(1);http.effect=n->{entered.countDown();try{release.await(8,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}};
      var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,4));String id=(String)run.get("id");
      var future=thread.submit(()->runner.resume(user,id,true));
      try {
        assertThat(entered.await(8,TimeUnit.SECONDS)).isTrue();long first=db.queryForObject("SELECT lease_until FROM eval_run WHERE id=?",Long.class,id);
        until(()->db.queryForObject("SELECT lease_until FROM eval_run WHERE id=?",Long.class,id)>first+300);
        assertThatThrownBy(()->l.acquire(user,id,runner.identity())).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
      }finally{release.countDown();}
      assertThat(future.get(10,TimeUnit.SECONDS).get("state")).isEqualTo("COMPLETED");assertThat(http.calls).hasValue(1);
    }
  }

  @Test void heartbeatDatabaseFailureCancelsCallAndPreventsRepair() throws Exception {
    String text="我还不清楚原子性";var s=source(text);
    var l=new EvaluationLedger(db,tx,s.publisher(),900,100) {
      @Override public boolean renew(Lease lease){throw new org.springframework.dao.TransientDataAccessResourceException("ENGINEERING_FIXTURE heartbeat failure");}
    };
    try(var http=new HttpFixture("伪造引用");var thread=Executors.newSingleThreadExecutor()) {
      var entered=new CountDownLatch(1);var release=new CountDownLatch(1);http.effect=n->{entered.countDown();try{release.await(8,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}};
      var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,4));String id=(String)run.get("id");
      var future=thread.submit(()->runner.resume(user,id,true));
      try {assertThat(entered.await(8,TimeUnit.SECONDS)).isTrue();assertThatThrownBy(()->future.get(8,TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(CancellationException.class);}
      finally{release.countDown();}
      assertThat(http.calls).hasValue(1);assertThat(usage(user)).isEqualTo(1);assertThat(db.queryForObject("SELECT state FROM eval_unit WHERE id=?",String.class,unit(run))).isEqualTo("UNKNOWN");
    }
  }

  @Test void temporaryFailuresWaitPersistentlyAndAutomaticallyRetryOnlyOnce() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=new EvaluationLedger(db,tx,s.publisher(),180000,60000);
    try(var http=new HttpFixture(text)) {
      http.status=429;var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,5));String id=(String)run.get("id");
      assertThat(runner.resume(user,id,true).get("state")).isEqualTo("WAITING");assertThat(http.calls).hasValue(1);
      runner.resume(user,id,true);assertThat(http.calls).hasValue(1);
      db.update("UPDATE eval_unit SET next_run=0 WHERE run_id=?",id);runner.resume(user,id,true);
      assertThat(http.calls).hasValue(2);assertThat(db.queryForObject("SELECT state FROM eval_unit WHERE id=?",String.class,unit(run))).isEqualTo("FAILED");
      assertThat(db.queryForObject("SELECT auto_retries FROM eval_unit WHERE id=?",Integer.class,unit(run))).isEqualTo(1);
      runner.resume(user,id,true);assertThat(http.calls).hasValue(2);
      String current=db.queryForObject("SELECT current_attempt_id FROM eval_unit WHERE id=?",String.class,unit(run));
      assertThatThrownBy(()->l.retry(user,id,unit(run),current,Support.id(),"wrong type",true)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
      l.retry(user,id,unit(run),current,Support.id(),"ENGINEERING_FIXTURE explicit definite retry",false);http.status=200;
      runner.resume(user,id,true);assertThat(http.calls).hasValue(3);assertThat(db.queryForObject("SELECT state FROM eval_unit WHERE id=?",String.class,unit(run))).isEqualTo("SUCCEEDED");
    }
  }

  @Test void rateWaitDoesNotSpendBudgetOrTemporaryRetryCount() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=ledger(s);
    var denied=org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class,invocation->1_000L);
    var control=new CallControl(db,tx,denied,publishedDatasets,training,circuitBreaker,true,100,5,10,30,30);
    try(var http=new HttpFixture(text)) {
      var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,4));String id=(String)run.get("id");
      runner.resume(user,id,true);assertThat(usage(user)).isZero();assertThat(http.calls).hasValue(0);
      assertThat(db.queryForObject("SELECT next_run FROM eval_unit WHERE id=?",Long.class,unit(run))).isGreaterThan(CallControl.databaseTime(db));
      assertThat(db.queryForObject("SELECT auto_retries FROM eval_unit WHERE id=?",Integer.class,unit(run))).isZero();
      db.update("UPDATE eval_unit SET next_run=0 WHERE id=?",unit(run));var restored=adapterControl(100);new EvaluationSingleRound(l,http.remote(restored),restored).resume(user,id,true);
      assertThat(http.calls).hasValue(1);assertThat(usage(user)).isEqualTo(1);assertThat(db.queryForObject("SELECT COUNT(*) FROM eval_attempt WHERE unit_id=?",Integer.class,unit(run))).isEqualTo(2);
    }
  }

  @Test void reportFreezeSerializesWithAuthorizationAndKeepsItsOriginalCutoff() throws Exception {
    String text="我还不清楚原子性";var s=source(text);var l=ledger(s);var reports=reports(s,l);
    try(var http=new HttpFixture(text);var threads=Executors.newFixedThreadPool(2)) {
      var control=adapterControl(100);var runner=new EvaluationSingleRound(l,http.remote(control),control);var run=runner.create(user,plan(s,4));String id=(String)run.get("id");
      var c=l.begin(user,id,unit(run),runner.identity());var barrier=new CyclicBarrier(2);String request=Support.id();
      var call=threads.submit(()->{control.bind(c);try{barrier.await();return control.execute(user,null,"LLM","fixture",http.request(),new okhttp3.OkHttpClient());}finally{control.clear();}});
      var snapshot=threads.submit(()->{barrier.await();return reports.freeze(user,id,request);});call.get(15,TimeUnit.SECONDS);var frozen=snapshot.get(15,TimeUnit.SECONDS);var payload=report((String)frozen.get("reportId"));
      assertThat(payload.path("callCountersConsistent").asBoolean()).isTrue();assertThat(payload.path("reservedLlmCalls").asInt()).isEqualTo(payload.path("calls").size());
      assertThat(payload.path("plannedUnits").asInt()).isEqualTo(1);assertThat(payload.path("states").path("RUNNING").asInt()).isEqualTo(1);
      assertThat(payload.toString()).doesNotContain(text,"fixture-key",c.token(),"execution_token","lease_token");
      var result=DiagnosisRound.run(providers,user,null,catalog.get("volatile-v1"),"main","p","r",text,List.of(),FollowupPolicy.Context.empty(),"MAIN");
      l.finish(c,"SUCCEEDED",null,result);l.release(new EvaluationLedger.Lease(user,id,c.token()));
      assertThat(reports.freeze(user,id,request).get("reportId")).isEqualTo(frozen.get("reportId"));
      var latest=reports.freeze(user,id,Support.id());assertThat(((Number)latest.get("cutoffRevision")).longValue()).isGreaterThan(((Number)frozen.get("cutoffRevision")).longValue());
      assertThat(report((String)frozen.get("reportId")).path("states").path("RUNNING").asInt()).isEqualTo(1);
    }
  }

  @Test void missingOrFailedReportExportRebuildsBytesWithoutCallingModels() throws Exception {
    var s=source("我还不清楚原子性");var l=ledger(s);var runner=new EvaluationSingleRound(l,providers,adapterControl(100));var run=runner.create(user,plan(s,4));String id=(String)run.get("id");runner.resume(user,id,false);
    var reports=reports(s,l);var frozen=reports.freeze(user,id,Support.id());String report=(String)frozen.get("reportId");
    Path obstruction=qualityDir.resolve("evaluation");Files.writeString(obstruction,"ENGINEERING_FIXTURE export obstruction");
    assertThatThrownBy(()->reports.export(user,report)).isInstanceOf(java.io.IOException.class);assertThat(db.queryForObject("SELECT export_state FROM eval_report WHERE id=?",String.class,report)).isEqualTo("FAILED");
    Files.delete(obstruction);var exported=reports.export(user,report);Path path=qualityDir.resolve((String)exported.get("path"));byte[] bytes=Files.readAllBytes(path);
    Files.delete(path);reports.export(user,report);assertThat(Files.readAllBytes(path)).containsExactly(bytes);
    Files.writeString(path,"tampered");assertThatThrownBy(()->reports.export(user,report)).isInstanceOf(java.io.IOException.class);
    assertThat(db.queryForObject("SELECT report_hash FROM eval_report WHERE id=?",String.class,report)).isEqualTo(frozen.get("reportHash"));assertThat(usage(user)).isZero();
    assertThat(db.queryForObject("SELECT COUNT(*) FROM eval_attempt WHERE run_id=?",Integer.class,id)).isEqualTo(1);
  }

  @Test void withdrawalSkipsRemainingUnitsAndInvalidatesNewReportQualityOnly() throws Exception {
    var s=source("我还不清楚原子性");var l=ledger(s);var runner=new EvaluationSingleRound(l,providers,adapterControl(100));var run=runner.create(user,new EvaluationLedger.Plan(Support.id(),s.release(),List.of(),2,4,0));String id=(String)run.get("id");
    runner.execute(user,id,unit(run),false);var reports=reports(s,l);var before=reports.freeze(user,id,Support.id());String hash=(String)before.get("reportHash");revoke(s.sample());
    runner.resume(user,id,false);var after=reports.freeze(user,id,Support.id());var snapshot=report((String)after.get("reportId"));
    assertThat(snapshot.path("plannedUnits").asInt()).isEqualTo(2);assertThat(snapshot.path("states").path("SUCCEEDED").asInt()).isEqualTo(1);assertThat(snapshot.path("states").path("SKIPPED").asInt()).isEqualTo(1);
    assertThat(snapshot.path("sourceEligibleAtCutoff").asBoolean()).isFalse();assertThat(snapshot.path("quality").path("eligibleSucceededUnits").asInt()).isZero();assertThat(snapshot.path("pairingAvailable").asBoolean()).isFalse();
    assertThat(db.queryForObject("SELECT report_hash FROM eval_report WHERE id=?",String.class,before.get("reportId"))).isEqualTo(hash);
    assertThat(reports.export(user,(String)before.get("reportId")).get("sourceCurrentlyEligible")).isEqualTo(false);assertThat(usage(user)).isZero();
  }

  @Test void revokedSourceBetweenLeaseAndNextUnitCannotMakeARequest() throws Exception {
    var s=source("我还不清楚原子性");var l=ledger(s);var runner=new EvaluationSingleRound(l,providers,adapterControl(100));var run=runner.create(user,plan(s,4));String id=(String)run.get("id");
    var lease=l.acquire(user,id,runner.identity());revoke(s.sample());assertThat(l.beginUnit(lease,null)).isNull();l.release(lease);
    assertThat(db.queryForObject("SELECT state FROM eval_unit WHERE id=?",String.class,unit(run))).isEqualTo("SKIPPED");assertThat(usage(user)).isZero();assertThat(db.queryForObject("SELECT COUNT(*) FROM eval_attempt WHERE run_id=?",Integer.class,id)).isZero();
  }

  @Test void v7MigrationPreservesOldPlanAsReadOnlyInsteadOfChangingItsImplementation() throws Exception {
    String suffix=Support.id().replace("-","");String url="jdbc:h2:mem:recovery_upgrade_"+suffix+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",username="sa",password="";
    try(var connection=db.getDataSource().getConnection()) {
      if(connection.getMetaData().getURL().startsWith("jdbc:mysql:")) {
        var mysql=MySqlTrainingTest.MYSQL;String schema="recovery_upgrade_"+suffix;
        var admin=new org.springframework.jdbc.datasource.DriverManagerDataSource(mysql.getJdbcUrl(),"root",mysql.getPassword());new org.springframework.jdbc.core.JdbcTemplate(admin).execute("CREATE DATABASE "+schema);
        url=mysql.getJdbcUrl().replace("/"+mysql.getDatabaseName(),"/"+schema);username="root";password=mysql.getPassword();
      }
    }
    var source=new org.springframework.jdbc.datasource.DriverManagerDataSource(url,username,password);
    org.flywaydb.core.Flyway.configure().dataSource(source).locations("classpath:db/migration").target("7").load().migrate();var old=new org.springframework.jdbc.core.JdbcTemplate(source);
    old.update("INSERT INTO app_user(id,username,password_hash) VALUES('u','u','fixture')");old.update("INSERT INTO dataset_release(id,owner_id,dataset_key,version_name,request_hash,manifest_hash,manifest_payload,state,created_at) VALUES('d','u','old','v1',?,?,'{}','PUBLISHED',1)","0".repeat(64),Support.hash("{}"));
    String plan=Feedback.canonical(Map.of("schemaVersion","evaluation-plan-v1","implementation",Map.of("old",true)));
    old.update("INSERT INTO eval_run(id,owner_user_id,request_id,request_hash,release_id,manifest_hash,plan_hash,plan_payload,state,llm_limit,asr_limit,created_at,updated_at) VALUES('r','u','old-request',?,'d',?,?,?,'INCOMPLETE',4,0,1,1)","0".repeat(64),Support.hash("{}"),Support.hash(plan),plan);
    org.flywaydb.core.Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
    assertThat(old.queryForObject("SELECT plan_payload FROM eval_run WHERE id='r'",String.class)).isEqualTo(plan);assertThat(old.queryForObject("SELECT revision FROM eval_run WHERE id='r'",Long.class)).isZero();
    var transaction=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(source));var ledger=new EvaluationLedger(old,transaction,publishedDatasets);
    assertThat(ledger.inspect("u","r").get("state")).isEqualTo("INCOMPLETE");assertThatThrownBy(()->ledger.acquire("u","r",Map.of("old",true))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    assertThatThrownBy(()->ledger.retry("u","r","absent-unit",Support.id(),Support.id(),"ENGINEERING_FIXTURE old plan must stay read-only",true)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    assertThat(old.queryForObject("SELECT state FROM eval_run WHERE id='r'",String.class)).isEqualTo("INCOMPLETE");
    assertThat(old.queryForObject("SELECT plan_hash FROM eval_run WHERE id='r'",String.class)).isEqualTo(Support.hash(plan));
  }

  @Test void reportAlignsEveryCheckpointKeepsUnknownInPlanAndDetectsLabelDrift() throws Exception {
    String text="ENGINEERING_FIXTURE 两个线程读到5再写回6。";var c=sample(true,text,false);var template=human(c,0,null);
    reviews.review(user,"fixture",new QualityReview.Input(template.requestId(),c.id(),0,c.hash(),template.conclusion(),template.labelStatus(),template.reviewSource(),template.reason(),
        true,false,true,null,Map.of("可见性与原子性","WRONG","读改写交错","CORRECT"),List.of("mechanism"),false,null));
    var p=publisher();String release=(String)prepared(p,c,"v1").get("releaseId");p.publish(user,release);var s=new Source(c,p,release);var l=ledger(s);
    var runner=new EvaluationSingleRound(l,providers,adapterControl(100));var run=runner.create(user,new EvaluationLedger.Plan(Support.id(),release,List.of(),2,4,0));String id=(String)run.get("id");
    var first=l.begin(user,id,unit(run),runner.identity());var diagnosis=new Providers.Diagnosis(List.of(new Providers.Finding("读改写交错","CORRECT",text),new Providers.Finding("可见性与原子性","WRONG",text)),"mechanism","ENGINEERING_FIXTURE","fixture","v4");
    var decision=FollowupPolicy.select(catalog.get("volatile-v1"),"MAIN",diagnosis,FollowupPolicy.Context.empty());l.finish(first,"SUCCEEDED",null,new DiagnosisRound.Result(diagnosis,decision));l.release(new EvaluationLedger.Lease(user,id,first.token()));
    String other=db.queryForObject("SELECT id FROM eval_unit WHERE run_id=? AND state='PENDING'",String.class,id);var second=l.begin(user,id,other,runner.identity());reserve(second,"UNKNOWN");expire(id);runner.resume(user,id,false);
    var reports=reports(s,l);var complete=reports.freeze(user,id,Support.id());var snapshot=report((String)complete.get("reportId"));
    assertThat(snapshot.path("plannedUnits").asInt()).isEqualTo(2);assertThat(snapshot.path("states").path("UNKNOWN").asInt()).isEqualTo(1);assertThat(snapshot.path("quality").path("checkpointDenominator").asInt()).isEqualTo(2);assertThat(snapshot.path("quality").path("matchingCheckpoints").asInt()).isEqualTo(2);
    assertThat(snapshot.path("quality").path("actualFollowupHits").asInt()).isEqualTo(1);assertThat(snapshot.path("quality").path("engineeringFixtureUnits").asInt()).isEqualTo(2);
    var saved=Support.read(db.queryForObject("SELECT case_payload FROM eval_unit WHERE id=?",String.class,first.unit()),JsonNode.class);
    ((com.fasterxml.jackson.databind.node.ObjectNode)saved.path("source").path("labels").path("verdicts")).put("读改写交错","WRONG");db.update("UPDATE eval_unit SET case_payload=? WHERE id=?",Feedback.canonical(saved),first.unit());
    var changed=report((String)reports.freeze(user,id,Support.id()).get("reportId"));assertThat(changed.path("inputIntegrityFailures").size()).isEqualTo(1);assertThat(changed.path("quality").path("checkpointDenominator").asInt()).isZero();assertThat(changed.path("plannedUnits").asInt()).isEqualTo(2);
  }
}
