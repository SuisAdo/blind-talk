package dev.blindtalk;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 训练后台作业执行器，连接提交后的回答、音频转写、诊断和下一轮。
 * 分阶段领取与续租，保存转写检查点，调用共享诊断后事务推进；续租异常按边界自隔离，停机按生命周期等待并释放租约。
 */
@Service
public class Worker implements SmartLifecycle {
  private static final Logger log = LoggerFactory.getLogger(Worker.class);
  private final JdbcTemplate db;
  private final JdbcTemplate renewDb;
  private final CallControl control;
  private final ReliabilityMetrics metrics;
  private final long recoveryDelay;
  private final long shutdownGrace;
  private final TransactionTemplate tx;
  private final Training training;
  private final Catalog catalog;
  private final Providers providers;
  private final AudioStorage storage;
  private final ApplicationEventPublisher events;
  private final boolean enabled;
  private final boolean mqEnabled;
  private final long lease;
  private final ThreadPoolExecutor asr, diagnosis;
  private final ScheduledThreadPoolExecutor heartbeats;
  private final AtomicBoolean running = new AtomicBoolean(false);
  private final AtomicBoolean stopping = new AtomicBoolean(false);
  private final AtomicBoolean drained = new AtomicBoolean(false);
  private final ConcurrentHashMap<String, CallControl.Execution> active = new ConcurrentHashMap<>();
  private final Set<String> shutdownCancelled = ConcurrentHashMap.newKeySet();

  public record Changed(String sessionId) {}
  public record Ready(String jobId, String stage) {}

  public Worker(
      JdbcTemplate db,
      CallControl control,
      ReliabilityMetrics metrics,
      @Value("${blind.asr-threads:2}") int asrThreads,
      @Value("${blind.diagnosis-threads:2}") int diagnosisThreads,
      @Value("${blind.recovery-delay-ms:5000}") long recoveryDelay,
      @Value("${blind.shutdown-grace-ms:20000}") long shutdownGrace,
      TransactionTemplate tx,
      Training training,
      Catalog catalog,
      Providers providers,
      AudioStorage storage,
      ApplicationEventPublisher events,
      @Value("${blind.worker-enabled:true}") boolean enabled,
      @Value("${blind.mq-enabled:false}") boolean mqEnabled,
      @Value("${blind.lease-ms:180000}") long lease) {
    this.db = db;
    this.control = control;
    this.metrics = metrics;
    this.recoveryDelay = recoveryDelay;
    this.shutdownGrace = Math.max(0L, shutdownGrace);
    this.asr = pool("asr", asrThreads);
    this.diagnosis = pool("diagnose", diagnosisThreads);
    this.tx = tx;
    this.training = training;
    this.catalog = catalog;
    this.providers = providers;
    this.storage = storage;
    this.events = events;
    this.enabled = enabled;
    this.mqEnabled = mqEnabled;
    if (lease <= 0) throw new IllegalArgumentException("作业租约必须大于零");
    this.lease = lease;
    int heartbeatThreads = Math.max(2, asrThreads + diagnosisThreads);
    this.heartbeats =
        new ScheduledThreadPoolExecutor(
            heartbeatThreads, Thread.ofPlatform().name("blind-lease-", 0).factory());
    this.heartbeats.setRemoveOnCancelPolicy(true);
    this.renewDb = new JdbcTemplate(Objects.requireNonNull(db.getDataSource()));
    long interval = Math.max(1L, lease / 3);
    this.renewDb.setQueryTimeout(Math.max(1, (int) Math.min(Integer.MAX_VALUE, interval / 1000L)));
    this.metrics.bindPool("blind-asr", this.asr);
    this.metrics.bindPool("blind-diagnose", this.diagnosis);
  }

  private static ThreadPoolExecutor pool(String name, int count) {
    return new ThreadPoolExecutor(
        count,
        count,
        0,
        TimeUnit.SECONDS,
        new SynchronousQueue<>(),
        Thread.ofPlatform().name("blind-" + name + "-", 0).factory(),
        new ThreadPoolExecutor.AbortPolicy());
  }

  static boolean mustFence(long now, long leaseUntil, long interval) {
    return now + interval >= leaseUntil;
  }

  @Override
  public void start() {
    running.set(true);
  }

  @Override
  public void stop() {
    if (running.compareAndSet(true, false)) {
      drain(shutdownGrace);
    }
  }

  @Override
  public boolean isRunning() {
    return running.get();
  }

  @Override
  public boolean isAutoStartup() {
    return true;
  }

  @Override
  public int getPhase() {
    // Stop after WebServer graceful shutdown (DEFAULT_PHASE - 1024 / -2048) and before DataSource @PreDestroy.
    return SmartLifecycle.DEFAULT_PHASE - 4096;
  }

  @Scheduled(fixedDelay = 1000)
  public void scan() {
    if (!enabled || stopping.get()) return;
    long now = System.currentTimeMillis();
    long recoveryDelay = mqEnabled ? this.recoveryDelay : 0;
    for (String stage : List.of("ASR", "DIAGNOSE")) {
      var rows =
          db.queryForList(
              "SELECT id FROM job WHERE stage=? AND ((state='QUEUED' AND next_run<=? AND created_at<=?) OR"
                  + " (state='RUNNING' AND lease_until<?)) ORDER BY created_at LIMIT 8",
              stage,
              now - recoveryDelay,
              now - recoveryDelay,
              now);
      for (var row : rows) dispatch((String) row.get("id"), stage);
    }
  }

  @TransactionalEventListener
  public void ready(Ready event) {
    if (!mqEnabled && !stopping.get()) dispatch(event.jobId(), event.stage());
  }

  public void dispatch(String id, String stage) {
    if (!enabled || stopping.get()) return;
    try {
      ("ASR".equals(stage) ? asr : diagnosis).execute(() -> run(id, stage));
    } catch (RejectedExecutionException ignored) {
      metrics.dispatchRejected(stage);
      /* Durable scanner will claim it when capacity is available. */
    }
  }

  public Map<String, Object> claim(String id) {
    return claim(id, null);
  }

  private Map<String, Object> claim(String id, String stage) {
    return tx.execute(
        status -> {
          long now = System.currentTimeMillis();
          String token = Support.id();
          var sessions =
              db.queryForList(
                  "SELECT s.id FROM training_session s JOIN job j ON j.session_id=s.id WHERE j.id=? FOR UPDATE",
                  id);
          if (sessions.isEmpty()) return null;
          var before = db.queryForMap("SELECT * FROM job WHERE id=?", id);
          int changed =
              db.update(
                  "UPDATE job SET state='RUNNING',lease_token=?,lease_until=?,claim_count=claim_count+1,wait_reason=NULL,stage_started_at=?,updated_at=?,started_at=COALESCE(started_at,?) WHERE id=? AND stage=COALESCE(?,stage) AND ((state='QUEUED' AND next_run<=?) OR (state='RUNNING' AND lease_until<?))",
                  token,
                  now + lease,
                  now,
                  now,
                  now,
                  id,
                  stage,
                  now,
                  now);
          if (changed == 0) return null;
          if ("QUEUED".equals(before.get("state"))) {
            long since =
                before.get("updated_at") instanceof Number n
                    ? n.longValue()
                    : ((Number) before.get("created_at")).longValue();
            long eligible = Math.max(since, ((Number) before.get("next_run")).longValue());
            db.update(
                "UPDATE job SET queue_ms=queue_ms+?,retry_wait_ms=retry_wait_ms+? WHERE id=?",
                Math.max(0, now - eligible),
                Math.max(0, Math.min(now, eligible) - since),
                id);
          } else if ("RUNNING".equals(before.get("state"))) {
            metrics.claimTakeover((String) before.get("stage"));
          }
          db.update(
              "UPDATE training_session SET version=version+1 WHERE id=?",
              sessions.getFirst().get("id"));
          training.invalidateUpdatedSession((String) sessions.getFirst().get("id"));
          db.update("UPDATE provider_call SET result='UNKNOWN' WHERE job_id=? AND result IS NULL", id);
          return db.queryForMap("SELECT * FROM job WHERE id=? AND lease_token=?", id, token);
        });
  }

  public void run(String id) {
    run(id, null);
  }

  void run(String id, String stage) {
    Map<String, Object> job = claim(id, stage);
    if (job == null) return;
    long interval = Math.max(1, lease / 3);
    var leaseUntil = new AtomicLong(((Number) job.get("lease_until")).longValue());
    var execution = control.bind(job);
    String token = (String) job.get("lease_token");
    active.put(token, execution);
    if (stopping.get()) {
      shutdownCancelled.add(token);
      execution.cancel();
    }
    var heartbeat =
        heartbeats.scheduleWithFixedDelay(
            () -> renew(job, execution, leaseUntil, interval),
            interval,
            interval,
            TimeUnit.MILLISECONDS);
    try {
      if (((Number) job.get("attempts")).intValue() >= 3)
        throw new CallControl.Failure("ATTEMPTS_EXHAUSTED", "任务执行次数已耗尽，可重试本阶段");
      var turn = db.queryForMap("SELECT * FROM training_turn WHERE id=?", job.get("turn_id"));
      long started = System.currentTimeMillis();
      if ("ASR".equals(job.get("stage"))) {
        Path workspace = Files.createTempDirectory("blind-asr-");
        try {
          Path wav =
              storage.wav((String) job.get("user_id"), (String) turn.get("audio_id"), workspace);
          String text = providers.transcribe((String) job.get("user_id"), id, wav);
          saveTranscript(job, text, System.currentTimeMillis() - started);
        } finally {
          cleanWorkspace(workspace);
        }
      } else {
        var session =
            db.queryForMap("SELECT * FROM training_session WHERE id=?", job.get("session_id"));
        var question = catalog.get((String) session.get("question_id"));
        var history =
            db.queryForList(
                    "SELECT diagnosis FROM training_turn WHERE session_id=? AND diagnosis IS NOT"
                        + " NULL ORDER BY turn_number",
                    job.get("session_id"))
                .stream()
                .map(row -> (String) row.get("diagnosis"))
                .toList();
        if (providers.demo()) {
          control.start(execution);
        }
        execution.check();
        var result =
            DiagnosisRound.run(
                    providers,
                    (String) job.get("user_id"),
                    id,
                    question,
                    (String) turn.get("prompt_id"),
                    (String) turn.get("prompt_text"),
                    (String) turn.get("reference_text"),
                    (String) turn.get("transcript"),
                    history,
                    guidance(question, turn, (String) session.get("id")),
                    (String) turn.get("kind"))
                .diagnosis();
        complete(job, result, System.currentTimeMillis() - started);
      }
    } catch (Exception e) {
      if (shutdownCancelled.contains(token)) {
        log.info("job_shutdown_releasing id={} stage={}", id, job.get("stage"));
        release(job);
      } else {
        log.warn(
            "job_failed id={} stage={} type={}",
            id,
            job.get("stage"),
            e.getClass().getSimpleName());
        fail(job, e);
      }
    } finally {
      heartbeat.cancel(false);
      active.remove(token, execution);
      shutdownCancelled.remove(token);
      control.clear();
      if (!stopping.get()) {
        try {
          events.publishEvent(new Changed((String) job.get("session_id")));
        } catch (RuntimeException e) {
          log.warn("job_notification_failed id={} type={}", id, e.getClass().getSimpleName());
        }
      }
    }
  }

  private void renew(
      Map<String, Object> job,
      CallControl.Execution execution,
      AtomicLong leaseUntil,
      long interval) {
    long now = System.currentTimeMillis();
    long nextUntil = now + lease;
    try {
      int updated =
          renewDb.update(
              "UPDATE job SET lease_until=? WHERE id=? AND stage=? AND state='RUNNING'"
                  + " AND lease_token=? AND lease_until>?",
              nextUntil,
              job.get("id"),
              job.get("stage"),
              job.get("lease_token"),
              now);
      if (updated == 0) {
        if (execution.cancelIfActive()) {
          metrics.leaseLost((String) job.get("stage"), "revoked");
        }
      } else {
        leaseUntil.set(nextUntil);
      }
    } catch (org.springframework.dao.DataAccessException e) {
      log.warn("job_lease_renew_failed id={} type={}", job.get("id"), e.getClass().getSimpleName());
      if (mustFence(now, leaseUntil.get(), interval) && execution.cancelIfActive()) {
        metrics.leaseLost((String) job.get("stage"), "fenced");
        log.warn("job_lease_fenced id={} stage={}", job.get("id"), job.get("stage"));
      }
    }
  }

  private void cleanWorkspace(Path workspace) {
    try (var paths = Files.walk(workspace)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
        Files.deleteIfExists(path);
    } catch (IOException | UncheckedIOException e) {
      log.warn("audio_cleanup_failed type={}", e.getClass().getSimpleName());
    }
  }

  private boolean lockAndOwn(Map<String, Object> job) {
    var sessions =
        db.queryForList(
            "SELECT * FROM training_session WHERE id=? FOR UPDATE", job.get("session_id"));
    if (sessions.isEmpty()
        || !sessions.getFirst().get("current_turn").equals(job.get("turn_id"))
        || !"PROCESSING".equals(sessions.getFirst().get("status"))) return false;
    return !db.queryForList(
            "SELECT id FROM job WHERE id=? AND state='RUNNING' AND lease_token=? AND lease_until>?"
                + " FOR UPDATE",
            job.get("id"),
            job.get("lease_token"),
            System.currentTimeMillis())
        .isEmpty();
  }

  public boolean saveTranscript(Map<String, Object> job, String text, long elapsed) {
    return Boolean.TRUE.equals(
        tx.execute(
            status -> {
              if (!lockAndOwn(job)) return false;
              var question =
                  catalog.get(
                      db.queryForObject(
                          "SELECT question_id FROM training_session WHERE id=?",
                          String.class,
                          job.get("session_id")));
              db.update(
                  "UPDATE training_turn SET transcript=?,transcript_hints=? WHERE id=?",
                  text,
                  Support.json(TranscriptHints.forAudio(question, text)),
                  job.get("turn_id"));
              db.update(
                  "UPDATE job SET"
                      + " stage='DIAGNOSE',state='QUEUED',attempts=0,lease_token=NULL,lease_until=0,error_code=NULL,wait_reason=NULL,next_run=?,asr_ms=?"
                      + " WHERE id=?",
                  System.currentTimeMillis(),
                  elapsed,
                  job.get("id"));
              db.update(
                  "UPDATE training_session SET version=version+1 WHERE id=?",
                  job.get("session_id"));
              training.invalidateUpdatedSession((String) job.get("session_id"));
              db.update(
                  "UPDATE job SET updated_at=? WHERE id=?",
                  System.currentTimeMillis(),
                  job.get("id"));
              training.outbox((String) job.get("id"), "DIAGNOSE");
              return true;
            }));
  }

  public boolean complete(Map<String, Object> job, Providers.Diagnosis result, long elapsed) {
    return Boolean.TRUE.equals(
        tx.execute(
            status -> {
              if (!lockAndOwn(job)) return false;
              var session =
                  db.queryForMap(
                      "SELECT * FROM training_session WHERE id=?", job.get("session_id"));
              var turn = db.queryForMap("SELECT * FROM training_turn WHERE id=?", job.get("turn_id"));
              var question = catalog.get((String) session.get("question_id"));
              Providers.validate(question, (String) turn.get("transcript"), result);
              var decision =
                  FollowupPolicy.select(
                      question,
                      (String) turn.get("kind"),
                      result,
                      guidance(question, turn, (String) session.get("id")));
              db.update(
                  "UPDATE training_turn SET diagnosis=?,routing_decision=? WHERE id=?",
                  Support.json(result),
                  Support.json(decision),
                  job.get("turn_id"));
              if ("TRANSFER".equals(turn.get("kind"))) {
                db.update(
                    "UPDATE training_session SET status='COMPLETED',version=version+1 WHERE id=?",
                    session.get("id"));
                db.update(
                    "INSERT INTO review_task(id,user_id,source_session,question_id,due_date,state)"
                        + " VALUES(?,?,?,?,?,'PENDING')",
                    Support.id(),
                    job.get("user_id"),
                    session.get("id"),
                    session.get("question_id"),
                    Training.today().plusDays(1).toString());
                if (session.get("review_id") != null)
                  db.update(
                      "UPDATE review_task SET state='COMPLETED',completed_session=? WHERE id=? AND"
                          + " active_session=?",
                      session.get("id"),
                      session.get("review_id"),
                      session.get("id"));
              } else {
                Catalog.Probe next =
                    question.probes().stream()
                        .filter(probe -> probe.id().equals(decision.selectedPromptId()))
                        .findFirst()
                        .orElse(null);
                String kind = "PROBE";
                if (next == null) {
                  next = question.transfer();
                  kind = "TRANSFER";
                }
                String nextId = Support.id();
                training.insertTurn(
                    nextId,
                    (String) session.get("id"),
                    ((Number) turn.get("turn_number")).intValue() + 1,
                    kind,
                    next.id(),
                    next.prompt(),
                    next.reference());
                db.update(
                    "UPDATE training_session SET status='WAITING',current_turn=?,version=version+1"
                        + " WHERE id=?",
                    nextId,
                    session.get("id"));
              }
              db.update(
                  "UPDATE job SET"
                      + " state='COMPLETED',finished_at=?,diagnosis_ms=?,lease_token=NULL,lease_until=0,last_error=NULL,error_code=NULL,wait_reason=NULL"
                      + " WHERE id=?",
                  System.currentTimeMillis(),
                  elapsed,
                  job.get("id"));
              db.update(
                  "UPDATE job SET updated_at=? WHERE id=?",
                  System.currentTimeMillis(),
                  job.get("id"));
              training.invalidateUpdatedSession((String) session.get("id"));
              return true;
            }));
  }

  private FollowupPolicy.Context guidance(
      Catalog.Question question, Map<String, Object> turn, String session) {
    var used =
        db.queryForList(
            "SELECT prompt_id FROM training_turn WHERE session_id=? AND kind='PROBE' ORDER BY turn_number",
            String.class,
            session);
    List<String> covered = List.of();
    for (var prior :
        db.queryForList(
            "SELECT transcript,diagnosis FROM training_turn WHERE session_id=? AND id<>? AND diagnosis IS NOT NULL ORDER BY turn_number",
            session,
            turn.get("id"))) {
      if (!(prior.get("transcript") instanceof String)) continue;
      try {
        var diagnosis = Support.read((String) prior.get("diagnosis"), Providers.Diagnosis.class);
        Providers.validate(question, (String) prior.get("transcript"), diagnosis);
        covered = FollowupPolicy.coverage(covered, diagnosis);
      } catch (IllegalArgumentException ignored) {
        /* Unverifiable history cannot suppress a question. */
      }
    }
    var hints =
        turn.get("transcript_hints") instanceof String json
            ? Support.read(json, TranscriptHints.Result.class)
            : TranscriptHints.none();
    return new FollowupPolicy.Context(hints, used, covered);
  }

  private void release(Map<String, Object> job) {
    // Clear interrupt status if shutdownNow interrupted this thread so the short DB release tx can commit.
    Thread.interrupted();
    boolean released =
        Boolean.TRUE.equals(
            tx.execute(
                status -> {
                  if (!lockAndOwn(job)) return false;
                  long now = System.currentTimeMillis();
                  db.update(
                      "UPDATE job SET state='QUEUED',lease_token=NULL,lease_until=0,next_run=?,"
                          + "wait_reason='SHUTDOWN_RELEASED',updated_at=? WHERE id=?",
                      now,
                      now,
                      job.get("id"));
                  db.update(
                      "UPDATE training_session SET version=version+1 WHERE id=?",
                      job.get("session_id"));
                  training.invalidateUpdatedSession((String) job.get("session_id"));
                  training.outbox((String) job.get("id"), (String) job.get("stage"));
                  return true;
                }));
    if (released) {
      metrics.shutdownReleased((String) job.get("stage"));
    }
  }

  private void fail(Map<String, Object> job, Exception error) {
    tx.executeWithoutResult(
        status -> {
          if (!lockAndOwn(job)) return;
          boolean deferred = error instanceof CallControl.Deferred;
          if (!deferred && !(error instanceof Providers.PermanentFailure))
            db.update(
                "UPDATE job SET attempts=attempts+1 WHERE id=? AND attempts=? AND attempts<3",
                job.get("id"),
                job.get("attempts"));
          var live = db.queryForMap("SELECT attempts FROM job WHERE id=?", job.get("id"));
          boolean terminal =
              error instanceof Providers.PermanentFailure
                  || (!deferred && ((Number) live.get("attempts")).intValue() >= 3);
          String message =
              error instanceof Providers.PermanentFailure
                  ? error.getMessage()
                  : "外部调用或处理暂时失败，系统将按次数限制重试";
          if (message.length() > 480) message = message.substring(0, 480);
          long next =
              System.currentTimeMillis()
                  + 1000L * (1L << Math.min(6, ((Number) live.get("attempts")).intValue()));
          String code =
              error instanceof CallControl.Failure f
                  ? f.code
                  : deferred
                      ? ((CallControl.Deferred) error).code
                      : error instanceof Providers.PermanentFailure
                          ? (message.contains("音频")
                              ? "AUDIO_INVALID"
                              : message.contains("配置")
                                  ? "PROVIDER_CONFIG"
                                  : message.contains("引用") || message.contains("诊断")
                                      ? "INVALID_DIAGNOSIS"
                                      : "INPUT_INVALID")
                          : "PROVIDER_TEMPORARY";
          if (deferred) next = ((CallControl.Deferred) error).until;
          if ("BUDGET_EXHAUSTED".equals(code))
            next =
                Training.today()
                    .plusDays(1)
                    .atStartOfDay(java.time.ZoneId.of("Asia/Shanghai"))
                    .toInstant()
                    .toEpochMilli();
          db.update(
              "UPDATE job SET error_code=?,wait_reason=?,updated_at=? WHERE id=?",
              code,
              deferred ? code : terminal ? null : "AUTO_RETRY",
              System.currentTimeMillis(),
              job.get("id"));
          db.update(
              "UPDATE training_session SET version=version+1 WHERE id=?", job.get("session_id"));
          db.update(
              "UPDATE job SET state=?,last_error=?,lease_token=NULL,lease_until=0,next_run=? WHERE"
                  + " id=?",
              terminal ? "FAILED" : "QUEUED",
              message,
              next,
              job.get("id"));
          if (terminal)
            db.update(
                "UPDATE training_session SET status='FAILED',version=version+1 WHERE id=?",
                job.get("session_id"));
          else training.outbox((String) job.get("id"), (String) job.get("stage"));
          training.invalidateUpdatedSession((String) job.get("session_id"));
        });
  }

  void drain(long graceMs) {
    if (!drained.compareAndSet(false, true)) return;
    stopping.set(true);
    asr.shutdown();
    diagnosis.shutdown();
    try {
      if (!awaitPools(Math.max(0L, graceMs))) {
        active.forEach(
            (token, execution) -> {
              shutdownCancelled.add(token);
              execution.cancel();
            });
        if (!awaitPools(2000L)) {
          asr.shutdownNow();
          diagnosis.shutdownNow();
          if (!awaitPools(3000L)) {
            log.warn("worker_drain_incomplete active={}", active.size());
          }
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      asr.shutdownNow();
      diagnosis.shutdownNow();
    } finally {
      heartbeats.shutdownNow();
    }
  }

  private boolean awaitPools(long timeoutMs) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    for (ThreadPoolExecutor pool : List.of(asr, diagnosis)) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        if (!pool.isTerminated()) return false;
      } else if (!pool.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
        return false;
      }
    }
    return asr.isTerminated() && diagnosis.isTerminated();
  }

  @PreDestroy
  public void close() {
    drain(0L);
  }
}
