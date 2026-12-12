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
 * 记录投递、租约、停机和读缓存指标，定期采样积压与时钟偏差。
 */
@Component
public class ReliabilityMetrics {
  private static final Logger log = LoggerFactory.getLogger(ReliabilityMetrics.class);
  private final JdbcTemplate db;
  private final MeterRegistry registry;
  private final boolean maintenance;
  private final boolean cacheEnabled;
  private final AtomicLong outboxPending = new AtomicLong();
  private final AtomicLong outboxOldestAgeMs = new AtomicLong();
  private final AtomicLong jobReadyAsr = new AtomicLong();
  private final AtomicLong jobReadyDiagnose = new AtomicLong();
  private final AtomicLong jobLeaseExpired = new AtomicLong();
  private final AtomicLong clockSkewMs = new AtomicLong();
  private final AtomicLong lastSampledAt = new AtomicLong();
  private final AtomicReference<String> lastSampleError = new AtomicReference<>();
  private volatile ProviderCircuitBreaker circuitBreaker;

  public ReliabilityMetrics(
      JdbcTemplate db,
      ObjectProvider<MeterRegistry> registryProvider,
      @Value("${blind.maintenance-mode:false}") boolean maintenance,
      @Value("${blind.cache-enabled:true}") boolean cacheEnabled) {
    this.db = db;
    this.registry = registryProvider.getIfAvailable(SimpleMeterRegistry::new);
    this.maintenance = maintenance;
    this.cacheEnabled = cacheEnabled;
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

  void bindCircuitBreaker(ProviderCircuitBreaker breaker) {
    for (String provider : List.of("ASR", "LLM")) {
      Gauge.builder("blind.circuit.state", breaker, value -> value.state(provider).ordinal())
          .tag("provider", provider)
          .register(registry);
    }
    circuitBreaker = breaker;
  }

  void circuitRejected(String provider) {
    registry.counter("blind.circuit.rejected", "provider", provider).increment();
  }

  void circuitTransition(String provider, String from, String to) {
    registry.counter("blind.circuit.transitions", "provider", provider, "from", from, "to", to).increment();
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

  void cacheAccess(String cache, String layer, String result) {
    registry.counter("blind.cache.access", "cache", cache, "layer", layer, "result", result).increment();
  }

  void cacheSingleflightCoalesced(String cache) {
    registry.counter("blind.cache.singleflight.coalesced", "cache", cache).increment();
  }

  void cacheInvalidation(String source) {
    registry.counter("blind.cache.invalidations", "source", source).increment();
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
              .withDetail("cacheEnabled", cacheEnabled)
              .withDetail("outboxPending", outboxPending.get())
              .withDetail("outboxOldestAgeMs", outboxOldestAgeMs.get())
              .withDetail("jobReadyAsr", jobReadyAsr.get())
              .withDetail("jobReadyDiagnose", jobReadyDiagnose.get())
              .withDetail("jobLeaseExpired", jobLeaseExpired.get())
              .withDetail("clockSkewMs", clockSkewMs.get())
              .withDetail("lastSampledAt", lastSampledAt.get());
      var breaker = circuitBreaker;
      if (breaker != null) {
        builder.withDetail("circuitAsr", breaker.state("ASR").name())
            .withDetail("circuitLlm", breaker.state("LLM").name());
      }
      String error = lastSampleError.get();
      if (error != null) builder.withDetail("lastSampleError", error);
      return builder.build();
    };
  }
}
