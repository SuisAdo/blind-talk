package dev.blindtalk;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 训练作业的 RocketMQ 与 Outbox 连接层，负责可靠投递、阶段唤醒与历史清理。
 * 扫描先做无锁读，再按主键逐行跳过或领取，避免与 Worker 阶段事务形成反向加锁死锁；去重与恢复仍归数据库作业。
 */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
    name = "blind.maintenance-mode",
    havingValue = "false",
    matchIfMissing = true)
public class Messaging {
  private static final Logger log = LoggerFactory.getLogger(Messaging.class);
  private static final long DELIVERY_LEASE_MS = 30000;
  private final JdbcTemplate db;
  private final Worker worker;
  private final ReliabilityMetrics metrics;
  private final boolean enabled;
  private final String address;
  private final long retentionHours;
  @Value("${blind.asr-threads:2}") private int asrThreads;
  @Value("${blind.diagnosis-threads:2}") private int diagnosisThreads;
  private DefaultMQProducer producer;
  private final List<DefaultMQPushConsumer> consumers = new ArrayList<>();

  public Messaging(
      JdbcTemplate db,
      Worker worker,
      ReliabilityMetrics metrics,
      @Value("${blind.mq-enabled:false}") boolean enabled,
      @Value("${blind.mq-address}") String address,
      @Value("${blind.outbox-retention-hours:168}") long retentionHours) {
    this.db = db;
    this.worker = worker;
    this.metrics = metrics;
    this.enabled = enabled;
    this.address = address;
    this.retentionHours = Math.max(1L, retentionHours);
  }

  @PostConstruct
  @Scheduled(fixedDelay = 10000)
  public void start() throws Exception {
    if (!enabled) return;
    if (producer != null && consumers.size() == 2) return;
    try {
      producer = new DefaultMQProducer("blind-outbox");
      producer.setNamesrvAddr(address);
      producer.setInstanceName(Support.id());
      producer.start();
      for (String stage : List.of("ASR", "DIAGNOSE")) {
        var consumer = new DefaultMQPushConsumer("blind-" + stage.toLowerCase());
        consumer.setNamesrvAddr(address);
        consumer.setInstanceName(Support.id());
        int threads = "ASR".equals(stage) ? asrThreads : diagnosisThreads;
        consumer.setConsumeThreadMin(threads);
        consumer.setConsumeThreadMax(threads);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.subscribe("blind-" + stage.toLowerCase(), "*");
        consumer.registerMessageListener(
            (MessageListenerConcurrently)
                (messages, context) -> {
                  for (var message : messages)
                    worker.dispatch(new String(message.getBody(), StandardCharsets.UTF_8), stage);
                  // Database scanner owns recovery if local capacity is full or the process exits
                  // after ACK.
                  return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
                });
        consumers.add(consumer);
        consumer.start();
      }
    } catch (Exception e) {
      consumers.forEach(DefaultMQPushConsumer::shutdown);
      consumers.clear();
      if (producer != null) producer.shutdown();
      producer = null;
      log.warn("mq_start_unavailable_scanner_active type={}", e.getClass().getSimpleName());
    }
  }

  @Scheduled(fixedDelay = 1000)
  public void publish() {
    long now = System.currentTimeMillis();
    // Outbox is a wakeup signal only: every schedulable transition inserts a new outbox row in the
    // same transaction, so reading job state without locks and updating outbox strictly by primary
    // key eliminates the reverse lock order (outbox range -> job S lock) against Worker transactions.
    var rows =
        db.queryForList(
            "SELECT o.id,o.job_id,o.stage,j.state AS job_state,j.stage AS job_stage"
                + " FROM outbox o LEFT JOIN job j ON j.id=o.job_id"
                + " WHERE o.sent_at IS NULL AND o.next_attempt<=? AND o.delivery_until<=?"
                + " AND (j.id IS NULL OR j.stage<>o.stage OR j.state IN ('COMPLETED','FAILED') OR j.next_run<=?)"
                + " ORDER BY o.next_attempt,o.created_at LIMIT 30",
            now,
            now,
            now);
    for (var row : rows) {
      String id = (String) row.get("id");
      try {
        if (isStale(row)) {
          long skippedAt = System.currentTimeMillis();
          if (db.update(
                  "UPDATE outbox SET sent_at=?,delivery_result='SKIPPED',delivery_token=NULL,delivery_until=0"
                      + " WHERE id=? AND sent_at IS NULL AND delivery_until<=?",
                  skippedAt,
                  id,
                  skippedAt)
              == 1) {
            metrics.outboxDelivery("skipped");
          }
          continue;
        }
        deliver(row);
      } catch (DataAccessException e) {
        metrics.outboxConflict();
        log.warn("outbox_row_conflict id={} type={}", id, e.getClass().getSimpleName());
      }
    }
  }

  private static boolean isStale(Map<String, Object> row) {
    String jobState = (String) row.get("job_state");
    String jobStage = (String) row.get("job_stage");
    return jobState == null
        || "COMPLETED".equals(jobState)
        || "FAILED".equals(jobState)
        || !Objects.equals(jobStage, row.get("stage"));
  }

  private void deliver(Map<String, Object> row) {
    String id = (String) row.get("id"), token = Support.id();
    long claimedAt = System.currentTimeMillis();
    if (db.update(
            "UPDATE outbox SET delivery_token=?,delivery_until=?,attempts=attempts+1"
                + " WHERE id=? AND sent_at IS NULL AND next_attempt<=? AND delivery_until<=?",
            token,
            claimedAt + DELIVERY_LEASE_MS,
            id,
            claimedAt,
            claimedAt)
        != 1) return;
    try {
      String job = (String) row.get("job_id"), stage = (String) row.get("stage");
      if (enabled) {
        if (producer == null) throw new IllegalStateException("MQ 暂不可用");
        var message =
            new Message("blind-" + stage.toLowerCase(), job.getBytes(StandardCharsets.UTF_8));
        message.setKeys(id);
        var sent = producer.send(message, 3000);
        if (sent.getSendStatus() != SendStatus.SEND_OK)
          throw new IllegalStateException("消息发送未确认");
      } else {
        worker.dispatch(job, stage);
      }
      long sentAt = System.currentTimeMillis();
      if (db.update(
              "UPDATE outbox SET sent_at=?,delivery_result='SENT',delivery_token=NULL,delivery_until=0,last_error=NULL"
                  + " WHERE id=? AND sent_at IS NULL AND delivery_token=? AND delivery_until>?",
              sentAt,
              id,
              token,
              sentAt)
          == 1) {
        metrics.outboxDelivery("sent");
      }
      log.info("outbox_trigger_processed outboxId={} jobId={} stage={} mq={}", id, job, stage, enabled);
    } catch (DataAccessException e) {
      throw e;
    } catch (Exception e) {
      var owned =
          db.queryForList(
              "SELECT attempts FROM outbox WHERE id=? AND sent_at IS NULL AND delivery_token=?"
                  + " AND delivery_until>?",
              id,
              token,
              System.currentTimeMillis());
      if (owned.isEmpty()) return;
      int attempts = ((Number) owned.getFirst().get("attempts")).intValue();
      long delay = Math.min(60000L, 1000L << Math.min(6, attempts));
      if (db.update(
              "UPDATE outbox SET delivery_token=NULL,delivery_until=0,next_attempt=?,last_error=?"
                  + " WHERE id=? AND sent_at IS NULL AND delivery_token=? AND delivery_until>?",
              System.currentTimeMillis() + delay,
              "任务投递暂时失败，等待自动重试（" + e.getClass().getSimpleName() + "）",
              id,
              token,
              System.currentTimeMillis())
          == 1) {
        metrics.outboxDelivery("failed");
      }
      log.warn(
          "outbox_delivery_failed id={} job={} stage={} attempts={} type={}",
          id,
          row.get("job_id"),
          row.get("stage"),
          attempts,
          e.getClass().getSimpleName());
    }
  }

  @Scheduled(fixedDelay = 600000)
  public void purge() {
    purgeOlderThan(System.currentTimeMillis() - retentionHours * 3_600_000L);
  }

  int purgeOlderThan(long cutoffMs) {
    int total = 0;
    for (int batch = 0; batch < 10; batch++) {
      List<String> ids =
          db.queryForList(
              "SELECT id FROM outbox WHERE sent_at IS NOT NULL AND sent_at<? ORDER BY sent_at LIMIT 500",
              String.class,
              cutoffMs);
      if (ids.isEmpty()) break;
      String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
      int deleted =
          db.update(
              "DELETE FROM outbox WHERE id IN (" + placeholders + ") AND sent_at IS NOT NULL",
              ids.toArray());
      total += deleted;
      metrics.outboxPurged(deleted);
      if (ids.size() < 500) break;
    }
    return total;
  }

  @PreDestroy
  public void close() {
    consumers.forEach(DefaultMQPushConsumer::shutdown);
    if (producer != null) producer.shutdown();
  }
}
