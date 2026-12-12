package dev.blindtalk;

import static org.assertj.core.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * 训练主链路的共享测试契约，覆盖作答、并发、异步阶段、恢复、复练及资源归属。
 * 由后续契约逐层扩展，最终分别在 DemoTrainingTest 和 MySqlTrainingTest 环境运行。
 */
abstract class TrainingContract {
  private static final String INITIAL_ATOMICITY_MISTAKE = "volatile 保证自增原子";

  @Autowired Training training;
  @Autowired Worker worker;
  @Autowired Catalog catalog;
  @Autowired JdbcTemplate db;
  @Autowired Auth auth;
  @Autowired AudioStorage storage;
  @Autowired org.springframework.transaction.support.TransactionTemplate tx;
  @Autowired org.springframework.data.redis.core.StringRedisTemplate redis;
  @Autowired DatasetPublisher publishedDatasets;
  @Autowired ReadCache readCache;
  @Autowired ProviderCircuitBreaker circuitBreaker;
  String user;

  CallControl adapterControl(int budget) {return new CallControl(db,tx,redis,publishedDatasets,training,circuitBreaker,false,budget,5,10,30,30);}
  String bindAdapterJob(CallControl control,String stage,String answer) {
    var job=submit(newSession(),Support.id(),answer);
    db.update("UPDATE job SET stage=? WHERE id=?",stage,job.get("id"));
    control.bind(worker.claim((String)job.get("id")));return (String)job.get("id");
  }

  @BeforeEach
  void createUser() {
    user =
        auth.register("u" + Support.id().replace("-", "").substring(0, 16), "training-password")
            .get("userId");
  }

  Map<String, Object> newSession() {
    return training.create(user, "volatile-v1", null);
  }

  @Test
  void uploadRetryAndCleanupRespectReferencedAudio() throws Exception {
    var file=new org.springframework.mock.web.MockMultipartFile("file","answer.wav","audio/wav",new byte[]{1,2,3});
    String request=Support.id();
    String audio=storage.upload(user,file,request).get("id");
    assertThat(storage.upload(user,file,request).get("id")).isEqualTo(audio);
    assertThatThrownBy(()->storage.upload(user,new org.springframework.mock.web.MockMultipartFile("file","answer.wav","audio/wav",new byte[]{4}),request))
        .isInstanceOf(ResponseStatusException.class);
    var session=newSession();
    training.submit(user,(String)session.get("id"),(String)session.get("current_turn"),Support.id(),0,null,audio);
    String orphan=storage.upload(user,file,Support.id()).get("id");
    db.update("UPDATE audio_file SET created_at=0 WHERE id IN (?,?)",audio,orphan);
    storage.cleanup();
    assertThat(db.queryForObject("SELECT upload_state FROM audio_file WHERE id=?",String.class,audio)).isEqualTo("READY");
    assertThat(db.queryForObject("SELECT upload_state FROM audio_file WHERE id=?",String.class,orphan)).isEqualTo("DELETED");
    try(var in=storage.open(user,audio)){assertThat(in.readAllBytes()).containsExactly(1,2,3);}
  }

  @Test
  void claimingDoesNotSpendExecutionAttempts() {
    var job=submit(newSession(),Support.id(),"我还不能解释");
    var first=worker.claim((String)job.get("id"));
    assertThat(((Number)first.get("attempts")).intValue()).isZero();
    db.update("UPDATE job SET lease_until=0 WHERE id=?",job.get("id"));
    var next=worker.claim((String)job.get("id"));
    assertThat(((Number)next.get("attempts")).intValue()).isZero();
    assertThat(((Number)next.get("claim_count")).intValue()).isEqualTo(2);
  }

  @Test
  void rawTranscriptHintsAndRoutingDecisionSurviveReload() {
    var session = newSession();
    String audio = Support.id(), raw = "两个县程都读到5，分别加一写回6，丢掉一次更新。";
    db.update("INSERT INTO audio_file(id,user_id,object_key,content_type,size_bytes,created_at) VALUES(?,?,?,'audio/wav',10,?)", audio, user, "fixture", System.currentTimeMillis());
    var job = training.submit(user, (String)session.get("id"), (String)session.get("current_turn"), Support.id(), 0, null, audio);
    assertThat(worker.saveTranscript(worker.claim((String)job.get("id")), raw, 1)).isTrue();
    var diagnosis = new Providers.Diagnosis(List.of(new Providers.Finding("读改写交错","CORRECT",raw), new Providers.Finding("可见性与原子性","MISSING",raw)), "mechanism","补充可见性术语","fixture","v3");
    assertThat(worker.complete(worker.claim((String)job.get("id")),diagnosis,1)).isTrue();
    var turn = db.queryForMap("SELECT * FROM training_turn WHERE id=?",session.get("current_turn"));
    assertThat(turn.get("transcript")).isEqualTo(raw);
    assertThat(Support.read((String)turn.get("transcript_hints"),TranscriptHints.Result.class).hints().getFirst().candidate()).isEqualTo("线程");
    var decision=Support.read((String)turn.get("routing_decision"),FollowupPolicy.Decision.class);
    assertThat(decision.suggestedFollowupId()).isEqualTo("mechanism");
    assertThat(decision.selectedPromptId()).isEqualTo("solution");
    assertThat(decision.reason()).isEqualTo("ALREADY_COVERED");
    assertThat(training.session(user,(String)session.get("id")).get("turns")).isNotNull();
  }

  @Test
  void remoteTerminologyHintsNeverAuthorizeCorrectedQuotes() throws Exception {
    String raw="两个县程都读到5，分别加一写回6，所以丢更新。";
    var http=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
    var calls=new java.util.concurrent.atomic.AtomicInteger();
    var context=new java.util.concurrent.atomic.AtomicReference<com.fasterxml.jackson.databind.JsonNode>();
    http.createContext("/chat",exchange->{
      var request=Support.JSON.readTree(exchange.getRequestBody());
      context.set(Support.JSON.readTree(request.path("messages").get(1).path("content").asText().split("\n上次结构")[0]));
      String quote=calls.incrementAndGet()==1?raw.replace("县程","线程"):raw;
      var result=new Providers.Diagnosis(List.of(new Providers.Finding("读改写交错","CORRECT",quote)),"solution","feedback",null,null);
      byte[] bytes=Support.json(Map.of("choices",List.of(Map.of("message",Map.of("content",Support.json(result)))))).getBytes(java.nio.charset.StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
    });
    http.start();
    var control=adapterControl(2);
    try {
      var question=catalog.get("volatile-v1");
      String job=bindAdapterJob(control,"DIAGNOSE",raw);
      var remote=new Providers(db,control,"remote",
          "http://127.0.0.1:"+http.getAddress().getPort()+"/chat","fixture","deepseek-flash","","","",2);
      var guidance=new FollowupPolicy.Context(TranscriptHints.forAudio(question,raw),List.of("mechanism"),List.of("读改写交错"));
      var diagnosis=remote.diagnose(user,job,question,"mechanism","prompt","reference",raw,List.of(),guidance);
      assertThat(calls.get()).isEqualTo(2);
      assertThat(diagnosis.findings().getFirst().quote()).isEqualTo(raw);
      assertThat(diagnosis.promptVersion()).isEqualTo("diagnose-v4");
      assertThat(context.get().path("transcriptHints").path("hints").get(0).path("original").asText()).isEqualTo("县程");
      assertThat(context.get().path("availableProbes").size()).isEqualTo(1);
      assertThat(context.get().path("availableProbes").get(0).path("id").asText()).isEqualTo("solution");
    } finally { control.clear();http.stop(0); }
  }

  @Test
  void dailyBudgetRecoveryBecomesAvailableAfterResetTime() {
    var job=submit(newSession(),Support.id(),"不确定");
    db.update("UPDATE job SET state='FAILED',error_code='BUDGET_EXHAUSTED',next_run=? WHERE id=?",System.currentTimeMillis()+60000,job.get("id"));
    db.update("UPDATE training_session SET status='FAILED' WHERE id=?",job.get("session_id"));
    assertThat(training.publicJob(user,(String)job.get("id")).get("recovery_action")).isEqualTo("WAIT_BUDGET");
    assertThatThrownBy(()->training.retry(user,(String)job.get("id"))).isInstanceOf(ResponseStatusException.class);
    db.update("UPDATE job SET next_run=0 WHERE id=?",job.get("id"));
    assertThat(training.retry(user,(String)job.get("id")).get("state")).isEqualTo("QUEUED");
  }

  Map<String, Object> submit(Map<String, Object> session, String request, String answer) {
    return training.submit(
        user,
        (String) session.get("id"),
        (String) session.get("current_turn"),
        request,
        ((Number) session.get("version")).longValue(),
        answer,
        null);
  }

  @Test
  void idempotencyAndOwnership() {
    var session = newSession();
    String request = Support.id();
    var first = submit(session, request, "volatile 就是原子的");
    assertThat(submit(session, request, "volatile 就是原子的").get("id")).isEqualTo(first.get("id"));
    assertThatThrownBy(() -> submit(session, request, "改了回答"))
        .isInstanceOf(ResponseStatusException.class);
    assertThatThrownBy(() -> training.session("another-user", (String) session.get("id")))
        .isInstanceOf(ResponseStatusException.class);
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM job WHERE session_id=?", Integer.class, session.get("id")))
        .isEqualTo(1);
  }

  @Test
  void concurrentRetriesReturnTheSameJob() throws Exception {
    var session = newSession();
    String request = Support.id();
    var barrier = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      Callable<Object> retry = () -> {
        barrier.await();
        return submit(session, request, "我不确定").get("id");
      };
      var first = threads.submit(retry);
      var second = threads.submit(retry);
      assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
    }
  }

  @Test
  void concurrentSubmissionsOnlyOneWins() throws Exception {
    var session = newSession();
    var barrier = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      Callable<Boolean> task =
          () -> {
            barrier.await();
            try {
              submit(session, Support.id(), "我不确定");
              return true;
            } catch (ResponseStatusException e) {
              return false;
            }
          };
      var a = threads.submit(task);
      var b = threads.submit(task);
      assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(true, false);
    }
  }

  @Test
  void leaseExpiryRejectsOldWorkerAndDuplicateCompletion() {
    var session = newSession();
    var job = submit(session, Support.id(), "volatile 就是原子的");
    String id = (String) job.get("id");
    var old = worker.claim(id);
    assertThat(worker.claim(id)).isNull();
    db.update("UPDATE job SET lease_until=0 WHERE id=?", id);
    var fresh = worker.claim(id);
    var result = Providers.demonstration(catalog.get("volatile-v1"), "volatile 就是原子的");
    assertThat(worker.complete(old, result, 1)).isFalse();
    assertThat(worker.complete(fresh, result, 1)).isTrue();
    assertThat(worker.complete(fresh, result, 1)).isFalse();
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM training_turn WHERE session_id=?",
                Integer.class,
                session.get("id")))
        .isEqualTo(2);
  }

  @Test
  void transcriptCheckpointSurvivesNewClaim() {
    var session = newSession();
    String audio = Support.id();
    db.update(
        "INSERT INTO audio_file(id,user_id,object_key,content_type,size_bytes,created_at)"
            + " VALUES(?,?,?,'audio/wav',10,0)",
        audio,
        user,
        "fixture");
    var job =
        training.submit(
            user,
            (String) session.get("id"),
            (String) session.get("current_turn"),
            Support.id(),
            0,
            null,
            audio);
    String id = (String) job.get("id");
    var claim = worker.claim(id);
    assertThat(worker.saveTranscript(claim, "读和写可以交错，两次都写回 6", 12)).isTrue();
    assertThat(worker.saveTranscript(claim, "旧执行器重复写入", 20)).isFalse();
    worker.run(id, "ASR");
    assertThat(training.publicJob(user, id).get("state")).isEqualTo("QUEUED");
    // A fresh claim reads the durable stage and never invokes ASR again.
    worker.run(id);
    assertThat(training.publicJob(user, id).get("state")).isEqualTo("COMPLETED");
    assertThat(training.publicJob(user, id).get("asr_ms")).isEqualTo(12L);
    var next = training.session(user, (String) session.get("id"));
    assertThat(
            db.queryForObject(
                "SELECT prompt_id FROM training_turn WHERE id=?",
                String.class,
                next.get("current_turn")))
        .isEqualTo("solution");
  }

  @Test
  void badEvidenceCannotAdvanceAndCanBeRetried() {
    var session = newSession();
    var job = submit(session, Support.id(), "我还不确定");
    var claim = worker.claim((String) job.get("id"));
    var invalid =
        new Providers.Diagnosis(
            List.of(new Providers.Finding("可见性与原子性", "WRONG", "编造的原话")),
            "mechanism",
            "feedback",
            "fixture",
            "v1");
    assertThatThrownBy(() -> worker.complete(claim, invalid, 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM training_turn WHERE session_id=?",
                Integer.class,
                session.get("id")))
        .isEqualTo(1);
    db.update("UPDATE job SET state='FAILED' WHERE id=?", job.get("id"));
    db.update("UPDATE training_session SET status='FAILED' WHERE id=?", session.get("id"));
    training.retry(user, (String) job.get("id"));
    worker.run((String) job.get("id"));
    assertThat(training.publicJob(user, (String) job.get("id")).get("state"))
        .isEqualTo("COMPLETED");
  }

  @Test
  void fullTrainingAndReviewAreLinkedExactlyOnce() {
    var session = newSession();
    String sessionId = (String) session.get("id");
    finish(session);
    assertThat(training.session(user, sessionId).get("status")).isEqualTo("COMPLETED");
    var review = db.queryForMap("SELECT * FROM review_task WHERE source_session=?", sessionId);
    assertThat(review.get("due_date")).isEqualTo(Training.today().plusDays(1).toString());
    training.reschedule(user, (String) review.get("id"), Training.today());
    assertThat(training.reviews(user, true)).hasSize(1);
    var second = training.create(user, "volatile-v1", (String) review.get("id"));
    assertThat(training.create(user, "volatile-v1", (String) review.get("id")).get("id"))
        .isEqualTo(second.get("id"));
    finish(second);
    var completed = db.queryForMap("SELECT * FROM review_task WHERE id=?", review.get("id"));
    assertThat(completed.get("state")).isEqualTo("COMPLETED");
    assertThat(completed.get("completed_session")).isEqualTo(second.get("id"));
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM review_task WHERE source_session=?",
                Integer.class,
                sessionId))
        .isEqualTo(1);
  }

  @Test
  void reviewComparesOriginalMistakeWithIndependentStockReasoning() {
    String quote = "检查库存和扣减必须一起完成";
    var result = completeStockReview(startStockReview(), quote + "。可用带条件的数据库更新。");
    assertThat(result.checkpointId()).isEqualTo("visibility-vs-atomicity");
    assertThat(result.initial().verdict()).isEqualTo("WRONG");
    assertThat(result.initial().quote()).isEqualTo(INITIAL_ATOMICITY_MISTAKE);
    assertThat(result.review().verdict()).isEqualTo("CORRECT");
    assertThat(result.review().quote()).isEqualTo(quote);
    assertThat(result.outcome()).isEqualTo(ReviewComparison.Outcome.IMPROVED);
    assertThat(result.suggestion()).isNull();
  }

  @Test
  void reviewKeepsPracticeAdviceWhenTheMistakePersists() {
    String quote = "volatile 能保证检查库存和扣减是原子的";
    var result = completeStockReview(startStockReview(), quote + "。");
    assertThat(result.initial().verdict()).isEqualTo("WRONG");
    assertThat(result.initial().quote()).isEqualTo(INITIAL_ATOMICITY_MISTAKE);
    assertThat(result.review().verdict()).isEqualTo("WRONG");
    assertThat(result.review().quote()).isEqualTo(quote);
    assertThat(result.outcome()).isEqualTo(ReviewComparison.Outcome.NEEDS_PRACTICE);
    assertThat(result.suggestion()).contains("两个请求都读到最后一件库存");
  }

  @Test
  void comparisonRequiresVerbatimEvidenceAndAnUnambiguousJudgment() {
    var review = startStockReview();
    var result = completeStockReview(
        review, "检查库存和扣减必须一起完成。volatile 能防止超卖。");
    assertThat(result.outcome()).isEqualTo(ReviewComparison.Outcome.UNCERTAIN);
    assertThat(result.review().verdict()).isEqualTo("UNCERTAIN");

    tx.executeWithoutResult(status -> {
      db.update("UPDATE training_turn SET transcript=? WHERE id=?",
          "没有原来的引文", review.get("current_turn"));
      db.update("UPDATE training_session SET version=version+1 WHERE id=?", review.get("id"));
      training.invalidateUpdatedSession((String) review.get("id"));
    });
    var reloaded = (ReviewComparison) training.session(user, (String) review.get("id"))
        .get("reviewComparison");
    assertThat(reloaded.outcome()).isEqualTo(ReviewComparison.Outcome.UNCERTAIN);
    assertThat(reloaded.review().quote()).isNull();
  }

  @Test
  void existingReviewWithOriginalMainTurnKeepsItsHistory() {
    var review = startStockReview();
    var question = catalog.get("volatile-v1");
    db.update(
        "UPDATE training_turn SET kind='MAIN',prompt_id='main',prompt_text=?,reference_text=?"
            + " WHERE id=?",
        question.title(), question.reference(), review.get("current_turn"));
    var resumed = training.create(user, question.id(), (String) review.get("review_id"));
    assertThat(resumed.get("id")).isEqualTo(review.get("id"));
    finish(resumed);
    var historical = training.session(user, (String) review.get("id"));
    assertThat(historical.get("status")).isEqualTo("COMPLETED");
    assertThat((List<?>) historical.get("turns")).hasSize(4);
    assertThat(historical).doesNotContainKey("reviewComparison");
  }

  private Map<String, Object> startStockReview() {
    var initial = newSession();
    String initialId = (String) initial.get("id");
    var job = submit(initial, Support.id(), INITIAL_ATOMICITY_MISTAKE);
    worker.run((String) job.get("id"));
    finish(training.session(user, initialId));
    var task = db.queryForMap("SELECT id FROM review_task WHERE source_session=?", initialId);
    assertThat(training.session(user, initialId)).doesNotContainKey("reviewComparison");
    return training.create(user, "volatile-v1", (String) task.get("id"));
  }

  private ReviewComparison completeStockReview(Map<String, Object> review, String answer) {
    String id = (String) review.get("id");
    assertThat(review).doesNotContainKey("reviewComparison");
    String request = Support.id();
    String jobId = (String) submit(review, request, answer).get("id");
    worker.run(jobId);
    assertThat(submit(review, request, answer).get("id")).isEqualTo(jobId);
    worker.run(jobId);

    var completed = training.session(user, id);
    assertThat(completed.get("status")).isEqualTo("COMPLETED");
    assertThat((List<?>) completed.get("turns")).hasSize(1);
    assertThat((List<?>) completed.get("jobs")).hasSize(1);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM review_task WHERE source_session=?",
        Integer.class, id)).isEqualTo(1);
    return (ReviewComparison) completed.get("reviewComparison");
  }

  void finish(Map<String, Object> initial) {
    String id = (String) initial.get("id");
    for (int i = 0; i < 4; i++) {
      var current = training.session(user, id);
      if ("COMPLETED".equals(current.get("status"))) return;
      var job = submit(current, Support.id(), "我还不能解释这个问题");
      worker.run((String) job.get("id"));
      worker.run((String) job.get("id"));
    }
    assertThat(training.session(user, id).get("status")).isEqualTo("COMPLETED");
    assertThat(
            db.queryForObject(
                "SELECT COUNT(*) FROM training_turn WHERE session_id=?", Integer.class, id))
        .isEqualTo(4);
  }

  @Test
  void catalogAndDifferentAnswers() {
    assertThat(catalog.list()).hasSize(15);
    var q = catalog.get("volatile-v1");
    assertThat(Providers.demonstration(q, "volatile 就是原子的").followupId()).isEqualTo("mechanism");
    assertThat(Providers.demonstration(q, "读和写可以交错，都写回 6").followupId()).isEqualTo("solution");
  }

  @ParameterizedTest
  @ValueSource(strings = {"quote", "checkpoint", "verdict", "followupId", "null"})
  void remoteProviderRepairsInvalidDiagnosesAndEnforcesBudget(String invalid) throws Exception {
    var http =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    var request = new java.util.concurrent.atomic.AtomicReference<com.fasterxml.jackson.databind.JsonNode>();
    String answer = "我还不确定";
    http.createContext(
        "/chat",
        exchange -> {
          request.set(Support.JSON.readTree(exchange.getRequestBody()));
          int count = calls.incrementAndGet();
          var finding = new HashMap<>(Map.of(
              "checkpoint", "可见性与原子性", "verdict", "UNCERTAIN", "quote", answer));
          var diagnosis = new HashMap<String, Object>(Map.of(
              "findings", List.of(finding), "followupId", "mechanism", "feedback", "请按执行顺序推演"));
          if (count == 1) {
            switch (invalid) {
              case "quote" -> finding.put("quote", "用户没说的话");
              case "checkpoint", "verdict" -> finding.remove(invalid);
              case "followupId" -> diagnosis.remove(invalid);
            }
          }
          String content = count == 1 && "null".equals(invalid) ? "null" : Support.json(diagnosis);
          byte[] response =
              Support.json(
                      Map.of("choices", List.of(Map.of("message", Map.of("content", content)))))
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, response.length);
          exchange.getResponseBody().write(response);
          exchange.close();
        });
    http.start();
    var control=adapterControl(2);
    try {
      String url = "http://127.0.0.1:" + http.getAddress().getPort() + "/chat";
      String job=bindAdapterJob(control,"DIAGNOSE",answer);
      Providers remote =
          new Providers(db, control, "remote", url, "fixture-key", "deepseek-flash", "", "", "", 2);
      var result =
          remote.diagnose(
              user,
              job,
              catalog.get("volatile-v1"),
              "main",
              "question",
              "reference",
              answer,
              List.of());
      assertThat(calls.get()).isEqualTo(2);
      assertThat(request.get().path("thinking").path("type").asText()).isEqualTo("disabled");
      assertThat(request.get().path("response_format").path("type").asText()).isEqualTo("json_object");
      assertThat(request.get().path("max_tokens").asInt()).isEqualTo(2048);
      assertThat(result.findings().getFirst().quote()).isEqualTo(answer);
      assertThatThrownBy(() ->
              remote.diagnose(
                  user,
                  job,
                  catalog.get("volatile-v1"),
                  "main",
                  "question",
                  "reference",
                  answer,
                  List.of()))
          .isInstanceOf(Providers.PermanentFailure.class);
      assertThat(calls.get()).isEqualTo(2);
    } finally {
      control.clear();
      http.stop(0);
    }
  }

  @Test
  void remoteAsrRequiresATranscriptString(@TempDir java.nio.file.Path workspace) throws Exception {
    var audio = java.nio.file.Files.write(workspace.resolve("answer.wav"), new byte[] {1});
    var http =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    String transcript = " 两个线程都读到五。 ";
    http.createContext("/asr", exchange -> {
      exchange.getRequestBody().readAllBytes();
      var response = Support.json(Map.of("text", calls.incrementAndGet() == 1 ? 42 : transcript))
          .getBytes(java.nio.charset.StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, response.length);
      exchange.getResponseBody().write(response);
      exchange.close();
    });
    http.start();
    var control=adapterControl(2);
    try {
      String url = "http://127.0.0.1:" + http.getAddress().getPort() + "/asr";
      String job=bindAdapterJob(control,"ASR","音频适配器测试");
      var remote = new Providers(db, control, "remote", "", "", "", url, "fixture-key", "fixture-model", 2);
      assertThatThrownBy(() -> remote.transcribe(user, job, audio))
          .isInstanceOf(Providers.PermanentFailure.class);
      assertThat(remote.transcribe(user, job, audio)).isEqualTo(transcript);
    } finally {
      control.clear();
      http.stop(0);
    }
  }
}

