package dev.blindtalk;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * 训练会话与作答受理中枢，承接 Api 的创建、作答、查询、重试及复练请求。
 * 负责归属、幂等、当前轮次检查及受理事务，向 Worker 交接持久化作业并提供恢复快照；后台结果由 Worker 事务接受并推进。
 */
@Service
public class Training {
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final TransactionTemplate readTx;
  private final boolean h2;
  private final Catalog catalog;
  private final ApplicationEventPublisher events;
  private final Feedback feedback;
  private final ReadCache readCache;

  public Training(
      JdbcTemplate db, TransactionTemplate tx, Catalog catalog, ApplicationEventPublisher events,
      Feedback feedback, ReadCache readCache) throws org.springframework.jdbc.support.MetaDataAccessException {
    this.db = db;
    this.tx = tx;
    this.catalog = catalog;
    this.events = events;
    this.feedback = feedback;
    this.readCache = readCache;
    this.readTx = new TransactionTemplate(tx.getTransactionManager());
    this.readTx.setReadOnly(true);
    h2 = "H2".equalsIgnoreCase(JdbcUtils.extractDatabaseMetaData(
        Objects.requireNonNull(db.getDataSource()), metadata -> metadata.getDatabaseProductName()));
    if (!h2) readTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  public Map<String, Object> owned(String table, String id, String user) {
    return owned(table, id, user, false);
  }

  private Map<String, Object> owned(String table, String id, String user, boolean lock) {
    if (!List.of("training_session", "job", "audio_file", "review_task").contains(table))
      throw new IllegalArgumentException("table");
    var rows = db.queryForList(
        "SELECT * FROM " + table + " WHERE id=? AND user_id=?" + (lock ? " FOR UPDATE" : ""),
        id, user);
    if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "资源不存在");
    return rows.getFirst();
  }

  public Map<String, Object> create(String user, String questionId, String reviewId) {
    return tx.execute(status -> {
      if (reviewId != null) {
        var review = owned("review_task", reviewId, user, true);
        questionIdCheck(questionId, (String) review.get("question_id"));
        if (review.get("active_session") != null)
          return loadConsistentSnapshot(user, (String) review.get("active_session"));
        if ("COMPLETED".equals(review.get("state"))) throw Support.conflict("复练已完成");
      }
      Catalog.Question question = catalog.get(questionId);
      String id = Support.id(), turn = Support.id();
      db.update(
          "INSERT INTO"
              + " training_session(id,user_id,question_id,status,current_turn,version,review_id,created_at)"
              + " VALUES(?,?,?,'WAITING',?,0,?,?)",
          id,
          user,
          questionId,
          turn,
          reviewId,
          System.currentTimeMillis());
      var checkpoint = reviewId == null ? null : Catalog.reviewCheckpoint(questionId);
      if (checkpoint == null) {
        insertTurn(turn, id, 1, "MAIN", "main", question.title(), question.reference());
      } else {
        var variant = checkpoint.variant();
        insertTurn(turn, id, 1, "TRANSFER", variant.id(), variant.prompt(), variant.reference());
      }
      if (reviewId != null)
        db.update("UPDATE review_task SET active_session=? WHERE id=?", id, reviewId);
      readCache.invalidateSessionAfterCommit(id, 0L);
      return loadSnapshot(user, id);
    });
  }

  private void questionIdCheck(String actual, String expected) {
    if (!Objects.equals(actual, expected)) throw Support.bad("复练题目不匹配");
  }

  public List<Map<String, Object>> sessions(String user) {
    return db.queryForList(
        "SELECT s.*,q.title FROM training_session s JOIN question q ON s.question_id=q.id WHERE"
            + " s.user_id=? ORDER BY s.created_at DESC LIMIT 100",
        user);
  }

  public Map<String, Object> session(String user, String id) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) return loadConsistentSnapshot(user, id);
    var snapshot = readCache.getSessionSnapshot(user, id,
        () -> readTx.execute(status -> loadConsistentSnapshot(user, id)));
    restoreSnapshotView(snapshot);
    return snapshot;
  }

  private Map<String, Object> loadConsistentSnapshot(String user, String id) {
    for (;;) {
      var result = loadSnapshot(user, id);
      // H2 默认 READ COMMITTED，每条语句可看到更新的提交版本。
      if (!h2 || version(result) == sessionVersion(id)) return result;
    }
  }

  @SuppressWarnings("unchecked")
  private static void restoreSnapshotView(Map<String, Object> snapshot) {
    // Java 调用者仍可直接使用复练对照记录。
    if (snapshot.get("reviewComparison") instanceof Map<?, ?> comparison)
      snapshot.put("reviewComparison", Support.JSON.convertValue(comparison, ReviewComparison.class));
    // 等待预算的操作提示可随时间变化，即使会话版本没变。
    var jobs = (List<Map<String, Object>>) snapshot.get("jobs");
    for (var job : jobs) {
      if ("BUDGET_EXHAUSTED".equals(job.get("error_code"))) JobView.refreshRecovery(job);
    }
  }

  private Map<String, Object> loadSnapshot(String user, String id) {
    var result = owned("training_session", id, user, false);
    var turns = db.queryForList(
        "SELECT id,turn_number,kind,prompt_id,prompt_text,reference_text,answer_text,audio_id,transcript,transcript_hints,diagnosis,routing_decision"
            + " FROM training_turn WHERE session_id=? ORDER BY turn_number",
        id);
    result.put("turns", turns);
    feedback.enrich(user,id,turns);
    turns.forEach(turn -> turn.remove("reference_text"));
    result.put(
        "jobs",
        db.queryForList(
            "SELECT"
                + " id,turn_id,state,stage,last_error,error_code,wait_reason,next_run,stage_started_at,updated_at,retry_generation,attempts,claim_count,queue_ms,retry_wait_ms,asr_ms,diagnosis_ms,created_at,started_at,finished_at"
                + " FROM job WHERE session_id=? ORDER BY created_at",
            id).stream().map(JobView::of).toList());
    result.put("title", catalog.get((String) result.get("question_id")).title());
    if (result.get("review_id") != null && "COMPLETED".equals(result.get("status"))) {
      var checkpoint = Catalog.reviewCheckpoint((String) result.get("question_id"));
      if (checkpoint != null) {
        turns.stream()
            .filter(turn -> "TRANSFER".equals(turn.get("kind"))
                && checkpoint.variant().id().equals(turn.get("prompt_id")))
            .findFirst()
            .ifPresent(turn -> result.put(
                "reviewComparison", compareReview(user, result, checkpoint, turn)));
      }
    }
    return result;
  }

  private static long version(Map<String, Object> session) {
    return ((Number) session.get("version")).longValue();
  }

  private long sessionVersion(String id) {
    return db.queryForObject("SELECT version FROM training_session WHERE id=?", Long.class, id);
  }

  void invalidateUpdatedSession(String id) {
    readCache.invalidateSessionAfterCommit(id, sessionVersion(id));
  }

  private ReviewComparison compareReview(
      String user, Map<String, Object> session, Catalog.ReviewCheckpoint checkpoint,
      Map<String, Object> variant) {
    var initial = db.queryForList(
        """
        SELECT t.prompt_text,t.transcript,t.diagnosis
        FROM review_task r
        JOIN training_session s ON s.id=r.source_session AND s.user_id=r.user_id
            AND s.question_id=r.question_id
        JOIN training_turn t ON t.session_id=s.id
        WHERE r.id=? AND r.user_id=? AND r.question_id=? AND r.completed_session=?
            AND r.state='COMPLETED' AND s.status='COMPLETED'
            AND t.turn_number=1
            AND ((t.kind='MAIN' AND t.prompt_id=?) OR (t.kind='TRANSFER' AND t.prompt_id=?))
        """,
        session.get("review_id"), user, session.get("question_id"), session.get("id"),
        checkpoint.sourcePromptId(), checkpoint.variant().id());
    return ReviewComparison.from(checkpoint, initial.isEmpty() ? Map.of() : initial.getFirst(), variant);
  }

  public Map<String, Object> submit(
      String user,
      String session,
      String turn,
      String request,
      long version,
      String text,
      String audio) {
    if (request == null || !request.matches("[A-Za-z0-9_-]{8,80}")) throw Support.bad("请求 ID 无效");
    if ((text == null || text.isBlank()) == (audio == null || audio.isBlank()))
      throw Support.bad("提交文字或录音其中一种");
    if (text != null && text.length() > 12000) throw Support.bad("回答超过 12000 字符");
    String fingerprint =
        Support.hash(
            Support.json(
                List.of(
                    session,
                    turn,
                    version,
                    Objects.toString(text, ""),
                    Objects.toString(audio, ""))));
    try {
      return tx.execute(status -> {
        var current = owned("training_session", session, user, true);
        var previous =
            db.queryForList("SELECT * FROM job WHERE user_id=? AND request_id=?", user, request);
        if (!previous.isEmpty()) {
          if (!fingerprint.equals(previous.getFirst().get("request_hash")))
            throw Support.conflict("请求 ID 已用于不同内容");
          return publicJob(user, (String) previous.getFirst().get("id"));
        }
        if (!turn.equals(current.get("current_turn"))
            || !"WAITING".equals(current.get("status"))
            || ((Number) current.get("version")).longValue() != version) {
          throw Support.conflict("本轮已提交或版本过期，请刷新训练");
        }
        if (audio != null && !"READY".equals(owned("audio_file",audio,user,true).get("upload_state")))throw Support.conflict("录音未上传成功或已过期");
        String job = Support.id(), stage = audio == null ? "DIAGNOSE" : "ASR";
        db.update(
            "UPDATE training_turn SET answer_text=?,audio_id=?,transcript=? WHERE id=?",
            text,
            audio,
            text,
            turn);
        db.update(
            "INSERT INTO"
                + " job(id,user_id,session_id,turn_id,request_id,request_hash,stage,state,created_at)"
                + " VALUES(?,?,?,?,?,?,?,'QUEUED',?)",
            job,
            user,
            session,
            turn,
            request,
            fingerprint,
            stage,
            System.currentTimeMillis());
        db.update(
            "UPDATE training_session SET status='PROCESSING',version=version+1 WHERE id=?",
            session);
        readCache.invalidateSessionAfterCommit(session, version + 1);
        outbox(job, stage);
        return publicJob(user, job);
      });
    } catch (org.springframework.dao.DuplicateKeyException e) {
      throw Support.conflict("重复请求，请查询原作业或刷新会话");
    }
  }

  public Map<String, Object> publicJob(String user, String id) {
    var result = owned("job", id, user);
    var totals=db.queryForMap("SELECT COUNT(*) AS call_count,COALESCE(SUM(elapsed_ms),0) AS call_ms FROM provider_call WHERE scope='TRAINING' AND job_id=? AND budget_user_id=?",id,user);
    result.putAll(totals);
    if(result.get("finished_at") instanceof Number end)
      result.put("total_ms",end.longValue()-((Number)result.get("created_at")).longValue());
    result.remove("lease_token");
    result.remove("request_hash");
    return JobView.of(result);
  }

  public List<Map<String, Object>> calls(String user,String id) {
    owned("job",id,user);
    return db.queryForList("SELECT id,provider,model_name,stage,retry_generation,started_at,elapsed_ms,result,http_status,repair_call FROM provider_call WHERE scope='TRAINING' AND job_id=? AND budget_user_id=? ORDER BY started_at,id",id,user);
  }

  public List<Map<String, Object>> failedJobs(String user) {
    return db.queryForList(
        """
        SELECT j.id,j.session_id,j.turn_id,j.state,j.error_code,j.wait_reason,j.next_run,j.updated_at,j.stage_started_at,j.stage,j.attempts,j.retry_generation,j.last_error,
            j.asr_ms,j.diagnosis_ms,j.created_at,q.title
        FROM job j
        JOIN training_session s ON s.id=j.session_id AND s.user_id=j.user_id
        JOIN question q ON q.id=s.question_id
        WHERE j.user_id=? AND j.state='FAILED'
            AND s.status='FAILED' AND s.current_turn=j.turn_id
        ORDER BY j.created_at DESC,j.id LIMIT 100
        """,
        user).stream().map(JobView::of).toList();
  }

  public Map<String, Object> retry(String user, String id) {
    return tx.execute(status -> {
      var job = owned("job", id, user);
      var session = owned("training_session", (String) job.get("session_id"), user, true);
      if (!session.get("current_turn").equals(job.get("turn_id"))
          || !"FAILED".equals(session.get("status"))) throw Support.conflict("该轮不可重试");
      if(!Boolean.TRUE.equals(JobView.of(job).get("can_retry")))throw Support.conflict("请按提示等待预算恢复或重新开始训练");
      int count =
          db.update(
              "UPDATE job SET"
                  + " state='QUEUED',attempts=0,retry_generation=retry_generation+1,lease_token=NULL,lease_until=0,next_run=0,last_error=NULL,error_code=NULL,wait_reason=NULL,updated_at=?"
                  + " WHERE id=? AND state='FAILED'",
              System.currentTimeMillis(),
              id);
      if (count != 1) throw Support.conflict("作业已重试");
      db.update(
          "UPDATE training_session SET status='PROCESSING',version=version+1 WHERE id=?",
          job.get("session_id"));
      readCache.invalidateSessionAfterCommit((String) job.get("session_id"), version(session) + 1);
      outbox(id, (String) job.get("stage"));
      return publicJob(user, id);
    });
  }

  public void insertTurn(
      String id,
      String session,
      int number,
      String kind,
      String promptId,
      String prompt,
      String reference) {
    db.update(
        "INSERT INTO"
            + " training_turn(id,session_id,turn_number,kind,prompt_id,prompt_text,reference_text,created_at)"
            + " VALUES(?,?,?,?,?,?,?,?)",
        id,
        session,
        number,
        kind,
        promptId,
        prompt,
        reference,
        System.currentTimeMillis());
  }

  public void outbox(String job, String stage) {
    db.update(
        "INSERT INTO outbox(id,job_id,stage,created_at) VALUES(?,?,?,?)",
        Support.id(),
        job,
        stage,
        System.currentTimeMillis());
    events.publishEvent(new Worker.Ready(job, stage));
  }

  public List<Map<String, Object>> reviews(String user, boolean due) {
    String sql =
        "SELECT r.*,q.title FROM review_task r JOIN question q ON q.id=r.question_id WHERE"
            + " user_id=?";
    if (due)
      return db.queryForList(
          sql + " AND r.state='PENDING' AND due_date<=? ORDER BY due_date",
          user,
          today().toString());
    return db.queryForList(sql + " ORDER BY due_date", user);
  }

  public void reschedule(String user, String id, LocalDate date) {
    owned("review_task", id, user);
    if (date == null || date.isBefore(today())) throw Support.bad("复练日期不能早于今天");
    if (db.update(
            "UPDATE review_task SET due_date=? WHERE id=? AND user_id=? AND state='PENDING'",
            date.toString(),
            id,
            user)
        != 1) throw Support.conflict("复练已完成");
  }

  public static LocalDate today() {
    return LocalDate.now(ZoneId.of("Asia/Shanghai"));
  }
}
