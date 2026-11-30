package dev.blindtalk;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 后端可靠性指标与健康详情采集器，连接 Outbox、Worker 与 Actuator。
 * 用计数器记录投递、冲突、接管、失权和停机释放，用周期采样 Gauge 暴露积压与时钟偏差，不在抓取时直查数据库。
 */
@Component
public class ReliabilityMetrics {
  private static final Logger log = LoggerFactory.getLogger(ReliabilityMetrics.class);
  private final JdbcTemplate db;
  private final MeterRegistry registry;
  private final boolean maintenance;
  private final AtomicLong outboxPending = new AtomicLong();
  private final AtomicLong outboxOldestAgeMs = new AtomicLong();
  private final AtomicLong jobReadyAsr = new AtomicLong();
  private final AtomicLong jobReadyDiagnose = new AtomicLong();
  private final AtomicLong jobLeaseExpired = new AtomicLong();
  private final AtomicLong clockSkewMs = new AtomicLong();
  private final AtomicLong lastSampledAt = new AtomicLong();
  private final AtomicReference<String> lastSampleError = new AtomicReference<>();

  public ReliabilityMetrics(
      JdbcTemplate db,
      ObjectProvider<MeterRegistry> registryProvider,
      @Value("${blind.maintenance-mode:false}") boolean maintenance) {
    this.db = db;
    this.registry = registryProvider.getIfAvailable(SimpleMeterRegistry::new);
    this.maintenance = maintenance;
    Gauge.builder("blind.outbox.pending", outboxPending, AtomicLong::get).register(this.registry);
    Gauge.builder("blind.outbox.oldest.age", outboxOldestAgeMs, AtomicLong::get)
        .baseUnit("milliseconds")
        .register(this.registry);
    Gauge.builder("blind.job.ready", jobReadyAsr, AtomicLong::get)
        .tag("stage", "ASR")
        .register(this.registry);
    Gauge.builder("blind.job.ready", jobReadyDiagnose, AtomicLong::get)
        .tag("stage", "DIAGNOSE")
        .register(this.registry);
    Gauge.builder("blind.job.lease.expired", jobLeaseExpired, AtomicLong::get)
        .register(this.registry);
    Gauge.builder("blind.clock.skew", clockSkewMs, AtomicLong::get)
        .baseUnit("milliseconds")
        .register(this.registry);
  }

  MeterRegistry registry() {
    return registry;
  }

  void bindPool(String name, ThreadPoolExecutor pool) {
    new ExecutorServiceMetrics(pool, name, List.of()).bindTo(registry);
  }

  void outboxDelivery(String result) {
    registry.counter("blind.outbox.delivery", "result", result).increment();
  }

  void outboxConflict() {
    registry.counter("blind.outbox.scan.conflict").increment();
  }

  void outboxPurged(int count) {
    if (count > 0) registry.counter("blind.outbox.purged").increment(count);
  }

  void dispatchRejected(String stage) {
    registry.counter("blind.job.dispatch.rejected", "stage", stage).increment();
  }

  void claimTakeover(String stage) {
    registry.counter("blind.job.claim.takeover", "stage", stage).increment();
  }

  void leaseLost(String stage, String reason) {
    registry.counter("blind.job.lease.lost", "stage", stage, "reason", reason).increment();
  }

  void shutdownReleased(String stage) {
    registry.counter("blind.job.shutdown.released", "stage", stage).increment();
  }

  @Scheduled(fixedDelay = 10000)
  public void sample() {
    if (maintenance) return;
    try {
      long now = System.currentTimeMillis();
      Long pending = db.queryForObject("SELECT COUNT(*) FROM outbox WHERE sent_at IS NULL", Long.class);
      Long oldest = db.queryForObject("SELECT MIN(created_at) FROM outbox WHERE sent_at IS NULL", Long.class);
      Long readyAsr =
          db.queryForObject(
              "SELECT COUNT(*) FROM job WHERE state='QUEUED' AND stage='ASR' AND next_run<=?",
              Long.class,
              now);
      Long readyDiagnose =
          db.queryForObject(
              "SELECT COUNT(*) FROM job WHERE state='QUEUED' AND stage='DIAGNOSE' AND next_run<=?",
              Long.class,
              now);
      Long expired =
          db.queryForObject(
              "SELECT COUNT(*) FROM job WHERE state='RUNNING' AND lease_until<?", Long.class, now);
      long skew = CallControl.databaseTime(db) - System.currentTimeMillis();
      outboxPending.set(pending == null ? 0L : pending);
      outboxOldestAgeMs.set(oldest == null ? 0L : Math.max(0L, now - oldest));
      jobReadyAsr.set(readyAsr == null ? 0L : readyAsr);
      jobReadyDiagnose.set(readyDiagnose == null ? 0L : readyDiagnose);
      jobLeaseExpired.set(expired == null ? 0L : expired);
      clockSkewMs.set(skew);
      lastSampledAt.set(now);
      lastSampleError.set(null);
    } catch (RuntimeException e) {
      lastSampleError.set(e.getClass().getSimpleName());
      log.warn("reliability_metrics_sample_failed type={}", e.getClass().getSimpleName());
    }
  }

  @Bean("reliability")
  HealthIndicator reliabilityHealthIndicator() {
    return () -> {
      // Backlog is a degradation signal, not a liveness failure; always report UP with details.
      Health.Builder builder =
          Health.up()
              .withDetail("outboxPending", outboxPending.get())
              .withDetail("outboxOldestAgeMs", outboxOldestAgeMs.get())
              .withDetail("jobReadyAsr", jobReadyAsr.get())
              .withDetail("jobReadyDiagnose", jobReadyDiagnose.get())
              .withDetail("jobLeaseExpired", jobLeaseExpired.get())
              .withDetail("clockSkewMs", clockSkewMs.get())
              .withDetail("lastSampledAt", lastSampledAt.get());
      String error = lastSampleError.get();
      if (error != null) builder.withDetail("lastSampleError", error);
      return builder.build();
    };
  }
}
