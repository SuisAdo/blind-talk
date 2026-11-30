package dev.blindtalk;

import static org.assertj.core.api.Assertions.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;
import org.springframework.context.ApplicationEventPublisher;

/**
 * 在恢复契约上扩展 Outbox 扫描并发、按主键跳过、优雅停机释放、保留清理与健康采样验证。
 * H2 与真实 MySQL 共用同一契约，验证无锁读与停机租约交还边界。
 */
abstract class ReliabilityContract extends RecoveryContract {
  @Autowired Messaging messaging;
  @Autowired ReliabilityMetrics reliabilityMetrics;
  @Autowired ApplicationEventPublisher eventPublisher;
  @Autowired @org.springframework.beans.factory.annotation.Qualifier("reliability") HealthIndicator reliability;

  private double counterValue(String name, String... tags) {
    var counter = reliabilityMetrics.registry().find(name).tags(tags).counter();
    return counter == null ? 0.0 : counter.count();
  }

  @Test
  void outboxScanAndStageTransitionsDoNotDeadlock() throws Exception {
    int writers = 4;
    long deadline = System.currentTimeMillis() + 5000L;
    var stop = new AtomicBoolean(false);
    var writerErrors = new CopyOnWriteArrayList<Throwable>();
    var publisherErrors = new CopyOnWriteArrayList<Throwable>();
    var completed = new AtomicInteger();
    var question = catalog.get("volatile-v1");
    var start = new CountDownLatch(1);
    double conflictsBefore = counterValue("blind.outbox.scan.conflict");
    try (var pool = Executors.newFixedThreadPool(writers + 1)) {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < writers; i++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    start.await();
                    while (!stop.get() && System.currentTimeMillis() < deadline) {
                      String audio = Support.id();
                      db.update(
                          "INSERT INTO audio_file(id,user_id,object_key,content_type,size_bytes,created_at,upload_state)"
                              + " VALUES(?,?,?,'audio/wav',10,?,'READY')",
                          audio,
                          user,
                          user + "/" + audio,
                          System.currentTimeMillis());
                      var session = newSession();
                      var job =
                          training.submit(
                              user,
                              (String) session.get("id"),
                              (String) session.get("current_turn"),
                              Support.id(),
                              0,
                              null,
                              audio);
                      String jobId = (String) job.get("id");
                      var asrClaim = worker.claim(jobId);
                      assertThat(asrClaim).isNotNull();
                      assertThat(worker.saveTranscript(asrClaim, "volatile 就是原子的", 1)).isTrue();
                      var diagClaim = worker.claim(jobId);
                      assertThat(diagClaim).isNotNull();
                      var diagnosis = Providers.demonstration(question, "volatile 就是原子的");
                      assertThat(worker.complete(diagClaim, diagnosis, 1)).isTrue();
                      completed.incrementAndGet();
                    }
                  } catch (Throwable t) {
                    writerErrors.add(t);
                  }
                }));
      }
      var pubFuture =
          pool.submit(
              () -> {
                try {
                  start.await();
                  while (!stop.get() && System.currentTimeMillis() < deadline) {
                    try {
                      messaging.publish();
                    } catch (Throwable t) {
                      publisherErrors.add(t);
                    }
                  }
                } catch (Throwable t) {
                  publisherErrors.add(t);
                }
              });
      start.countDown();
      for (var f : futures) f.get(30, TimeUnit.SECONDS);
      stop.set(true);
      pubFuture.get(30, TimeUnit.SECONDS);
    }
    messaging.publish();
    assertThat(writerErrors).as("writer lock/db errors").isEmpty();
    assertThat(publisherErrors).as("publisher lock/db errors").isEmpty();
    assertThat(counterValue("blind.outbox.scan.conflict")).isEqualTo(conflictsBefore);
    assertThat(completed.get()).isGreaterThanOrEqualTo(writers);
    Integer dangling =
        db.queryForObject(
            "SELECT COUNT(*) FROM outbox o JOIN job j ON j.id=o.job_id WHERE o.sent_at IS NULL AND j.state IN ('COMPLETED','FAILED')",
            Integer.class);
    assertThat(dangling).isZero();
  }

  @Test
  void publishSkipsStaleRowsByPrimaryKey() {
    long now = System.currentTimeMillis();
    // Drain any pre-existing outbox rows from prior tests.
    messaging.publish();

    var completedJob = submit(newSession(), Support.id(), "volatile 保证可见性");
    String completedId = (String) completedJob.get("id");
    db.update("UPDATE job SET state='COMPLETED' WHERE id=?", completedId);
    String completedOutbox = Support.id();
    db.update(
        "INSERT INTO outbox(id,job_id,stage,created_at) VALUES(?,?,'DIAGNOSE',?)",
        completedOutbox,
        completedId,
        now - 1000);

    var stageMismatchJob = submit(newSession(), Support.id(), "volatile 保证可见性");
    String mismatchId = (String) stageMismatchJob.get("id");
    String mismatchOutbox = Support.id();
    db.update(
        "INSERT INTO outbox(id,job_id,stage,created_at) VALUES(?,?,'ASR',?)",
        mismatchOutbox,
        mismatchId,
        now - 1000);

    var readyJob = submit(newSession(), Support.id(), "volatile 保证可见性");
    String readyId = (String) readyJob.get("id");
    String readyOutbox =
        db.queryForObject(
            "SELECT id FROM outbox WHERE job_id=? ORDER BY created_at DESC LIMIT 1",
            String.class,
            readyId);

    var backoffJob = submit(newSession(), Support.id(), "volatile 保证可见性");
    String backoffId = (String) backoffJob.get("id");
    db.update("UPDATE job SET next_run=? WHERE id=?", now + 60_000L, backoffId);
    String backoffOutbox =
        db.queryForObject(
            "SELECT id FROM outbox WHERE job_id=? ORDER BY created_at DESC LIMIT 1",
            String.class,
            backoffId);

    messaging.publish();

    assertThat(db.queryForMap("SELECT sent_at,delivery_result FROM outbox WHERE id=?", completedOutbox))
        .containsEntry("delivery_result", "SKIPPED")
        .extracting("sent_at")
        .isNotNull();
    assertThat(db.queryForMap("SELECT sent_at,delivery_result FROM outbox WHERE id=?", mismatchOutbox))
        .containsEntry("delivery_result", "SKIPPED")
        .extracting("sent_at")
        .isNotNull();
    assertThat(db.queryForMap("SELECT sent_at,delivery_result FROM outbox WHERE id=?", readyOutbox))
        .containsEntry("delivery_result", "SENT")
        .extracting("sent_at")
        .isNotNull();
    assertThat(db.queryForMap("SELECT sent_at,delivery_result FROM outbox WHERE id=?", backoffOutbox))
        .containsEntry("sent_at", null);
  }

  @Test
  void shutdownReleasesInFlightLeaseWithoutExtraAttempt() throws Exception {
    var entered = new CountDownLatch(1);
    var releaseStub = new CountDownLatch(1);
    var http = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    http.createContext(
        "/chat",
        exchange -> {
          entered.countDown();
          try {
            releaseStub.await(15, TimeUnit.SECONDS);
          } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
          }
          exchange.close();
        });
    http.start();
    var localControl = adapterControl(10);
    var localProviders =
        new Providers(
            db,
            localControl,
            "remote",
            "http://127.0.0.1:" + http.getAddress().getPort() + "/chat",
            "fixture",
            "fixture",
            "",
            "",
            "",
            10);
    var localWorker =
        new Worker(
            db,
            localControl,
            reliabilityMetrics,
            1,
            1,
            0,
            200,
            tx,
            training,
            catalog,
            localProviders,
            storage,
            eventPublisher,
            true,
            false,
            30_000L);
    double releasedBefore = counterValue("blind.job.shutdown.released", "stage", "DIAGNOSE");
    try {
      var session = newSession();
      var job = submit(session, Support.id(), "volatile 不能保证自增原子性");
      String jobId = (String) job.get("id");
      localWorker.dispatch(jobId, "DIAGNOSE");
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

      localWorker.drain(200L);

      var row = db.queryForMap("SELECT * FROM job WHERE id=?", jobId);
      assertThat(row.get("state")).isEqualTo("QUEUED");
      assertThat(row.get("wait_reason")).isEqualTo("SHUTDOWN_RELEASED");
      assertThat(row.get("lease_token")).isNull();
      assertThat(((Number) row.get("lease_until")).longValue()).isZero();
      assertThat(((Number) row.get("attempts")).intValue()).isEqualTo(1);

      var calls =
          db.queryForList("SELECT result FROM provider_call WHERE job_id=?", jobId);
      assertThat(calls).hasSize(1);
      assertThat(calls.getFirst().get("result")).isEqualTo("UNKNOWN");

      Integer unsentOutbox =
          db.queryForObject(
              "SELECT COUNT(*) FROM outbox WHERE job_id=? AND sent_at IS NULL",
              Integer.class,
              jobId);
      assertThat(unsentOutbox).isGreaterThanOrEqualTo(1);
      assertThat(
              db.queryForObject(
                  "SELECT status FROM training_session WHERE id=?",
                  String.class,
                  session.get("id")))
          .isEqualTo("PROCESSING");
      assertThat(counterValue("blind.job.shutdown.released", "stage", "DIAGNOSE"))
          .isGreaterThan(releasedBefore);

      var reclaimed = worker.claim(jobId);
      assertThat(reclaimed).isNotNull();
      assertThat(reclaimed.get("state")).isEqualTo("RUNNING");
    } finally {
      releaseStub.countDown();
      localWorker.close();
      http.stop(0);
    }
  }

  @Test
  void drainLetsInFlightJobFinishWithinGrace() throws Exception {
    var entered = new CountDownLatch(1);
    String answer = "volatile 保证可见性但不保证自增原子性";
    var http = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    http.createContext(
        "/chat",
        exchange -> {
          entered.countDown();
          try {
            Thread.sleep(300L);
          } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
          }
          var diagnosis =
              new Providers.Diagnosis(
                  List.of(new Providers.Finding("可见性与原子性", "CORRECT", answer)),
                  "solution",
                  "请说明并发安全方案",
                  null,
                  null);
          byte[] bytes =
              Support.json(
                      Map.of(
                          "choices",
                          List.of(Map.of("message", Map.of("content", Support.json(diagnosis))))))
                  .getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    http.start();
    var localControl = adapterControl(10);
    var localProviders =
        new Providers(
            db,
            localControl,
            "remote",
            "http://127.0.0.1:" + http.getAddress().getPort() + "/chat",
            "fixture",
            "fixture",
            "",
            "",
            "",
            10);
    var localWorker =
        new Worker(
            db,
            localControl,
            reliabilityMetrics,
            1,
            1,
            0,
            5000,
            tx,
            training,
            catalog,
            localProviders,
            storage,
            eventPublisher,
            true,
            false,
            30_000L);
    double releasedBefore = counterValue("blind.job.shutdown.released", "stage", "DIAGNOSE");
    try {
      var session = newSession();
      var job = submit(session, Support.id(), answer);
      String jobId = (String) job.get("id");
      localWorker.dispatch(jobId, "DIAGNOSE");
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

      localWorker.drain(5000L);

      var row = db.queryForMap("SELECT state,wait_reason FROM job WHERE id=?", jobId);
      assertThat(row.get("state")).isEqualTo("COMPLETED");
      assertThat(row.get("wait_reason")).isNull();
      assertThat(
              db.queryForObject(
                  "SELECT COUNT(*) FROM training_turn WHERE session_id=?",
                  Integer.class,
                  session.get("id")))
          .isEqualTo(2);
      assertThat(counterValue("blind.job.shutdown.released", "stage", "DIAGNOSE"))
          .isEqualTo(releasedBefore);
    } finally {
      localWorker.close();
      http.stop(0);
    }
  }

  @Test
  void outboxPurgeKeepsPendingAndRecentRows() {
    long now = System.currentTimeMillis();
    long dayMs = 86_400_000L;
    var job = submit(newSession(), Support.id(), "volatile 保证可见性");
    String jobId = (String) job.get("id");
    String oldSent = Support.id(), recentSent = Support.id(), oldPending = Support.id();
    db.update(
        "INSERT INTO outbox(id,job_id,stage,sent_at,delivery_result,created_at) VALUES(?,?,'DIAGNOSE',?,'SENT',?)",
        oldSent,
        jobId,
        now - 10 * dayMs,
        now - 10 * dayMs);
    db.update(
        "INSERT INTO outbox(id,job_id,stage,sent_at,delivery_result,created_at) VALUES(?,?,'DIAGNOSE',?,'SENT',?)",
        recentSent,
        jobId,
        now - 3_600_000L,
        now - 3_600_000L);
    db.update(
        "INSERT INTO outbox(id,job_id,stage,sent_at,created_at) VALUES(?,?,'DIAGNOSE',NULL,?)",
        oldPending,
        jobId,
        now - 10 * dayMs);

    int purged = messaging.purgeOlderThan(now - 7 * dayMs);
    assertThat(purged).isGreaterThanOrEqualTo(1);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox WHERE id=?", Integer.class, oldSent))
        .isZero();
    assertThat(
            db.queryForObject("SELECT COUNT(*) FROM outbox WHERE id=?", Integer.class, recentSent))
        .isEqualTo(1);
    assertThat(
            db.queryForObject("SELECT COUNT(*) FROM outbox WHERE id=?", Integer.class, oldPending))
        .isEqualTo(1);

    reliabilityMetrics.sample();
    var health = reliability.health();
    assertThat(health.getStatus()).isEqualTo(Status.UP);
    assertThat(health.getDetails()).containsKeys("outboxPending", "clockSkewMs", "lastSampledAt");
  }
}
