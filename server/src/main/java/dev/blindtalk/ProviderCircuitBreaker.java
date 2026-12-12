package dev.blindtalk;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 按提供方统计调用结果，控制熔断冷却和半开探针。 */
@Component
public class ProviderCircuitBreaker {
  public enum State { CLOSED, HALF_OPEN, OPEN }

  public record Decision(boolean permitted, long retryAtMs, Permit permit) {}

  public static final class Permit {
    private final Bucket bucket;
    private final long generation;
    private boolean completed;

    private Permit(Bucket bucket) {
      this.bucket = bucket;
      this.generation = bucket.generation;
    }
  }

  private enum Outcome { SUCCESS, FAILURE, IGNORED }

  private static final class Bucket {
    final String provider;
    final boolean[] outcomes;
    State state = State.CLOSED;
    long generation;
    long openUntil;
    int cursor;
    int sampleCount;
    int failures;
    int halfOpenInFlight;
    int halfOpenSuccesses;

    Bucket(String provider, int windowSize) {
      this.provider = provider;
      this.outcomes = new boolean[windowSize];
    }

    void append(boolean failed) {
      if (sampleCount < outcomes.length) sampleCount++;
      else if (outcomes[cursor]) failures--;
      outcomes[cursor] = failed;
      if (failed) failures++;
      cursor = (cursor + 1) % outcomes.length;
    }

    void clearWindow() {
      Arrays.fill(outcomes, false);
      cursor = sampleCount = failures = 0;
    }
  }

  private final ReliabilityMetrics metrics;
  private final boolean enabled;
  private final int minimumCalls;
  private final double failureRateThreshold;
  private final long openDurationMs;
  private final int halfOpenProbes;
  private final Map<String, Bucket> buckets;

  public ProviderCircuitBreaker(ReliabilityMetrics metrics,
      @Value("${blind.circuit.enabled:true}") boolean enabled,
      @Value("${blind.circuit.window-size:10}") int windowSize,
      @Value("${blind.circuit.minimum-calls:5}") int minimumCalls,
      @Value("${blind.circuit.failure-rate-threshold:0.5}") double failureRateThreshold,
      @Value("${blind.circuit.open-duration-ms:30000}") long openDurationMs,
      @Value("${blind.circuit.half-open-probes:2}") int halfOpenProbes) {
    if (minimumCalls < 1 || windowSize < minimumCalls || !(failureRateThreshold > 0 && failureRateThreshold <= 1)
        || openDurationMs < 1 || halfOpenProbes < 1) {
      throw new IllegalArgumentException("熔断器窗口、故障率阈值、冷却时间或探针数无效");
    }
    this.metrics = metrics;
    this.enabled = enabled;
    this.minimumCalls = minimumCalls;
    this.failureRateThreshold = failureRateThreshold;
    this.openDurationMs = openDurationMs;
    this.halfOpenProbes = halfOpenProbes;
    buckets = Map.of("ASR", new Bucket("ASR", windowSize), "LLM", new Bucket("LLM", windowSize));
    metrics.bindCircuitBreaker(this);
  }

  public Decision tryAcquire(String provider, long nowMs) {
    if (!enabled) return new Decision(true, 0, null);
    Bucket bucket = bucket(provider);
    synchronized (bucket) {
      if (bucket.state == State.OPEN) {
        if (nowMs < bucket.openUntil) return reject(bucket, bucket.openUntil);
        transition(bucket, State.HALF_OPEN);
      }
      if (bucket.state == State.HALF_OPEN) {
        if (bucket.halfOpenInFlight + bucket.halfOpenSuccesses >= halfOpenProbes) {
          return reject(bucket, nowMs + Math.min(2000L, Math.max(500L, openDurationMs / 2)));
        }
        bucket.halfOpenInFlight++;
      }
      return new Decision(true, 0, new Permit(bucket));
    }
  }

  public void recordSuccess(Permit permit) {
    record(permit, Outcome.SUCCESS, 0);
  }

  public void recordUpstreamFailure(Permit permit, long nowMs) {
    record(permit, Outcome.FAILURE, nowMs);
  }

  public void recordIgnored(Permit permit) {
    record(permit, Outcome.IGNORED, 0);
  }

  private void record(Permit permit, Outcome outcome, long nowMs) {
    if (permit == null) return;
    Bucket bucket = permit.bucket;
    synchronized (bucket) {
      // 迟到结果不能改变新一轮统计，重复结算也不能归还别人的名额。
      if (permit.completed || permit.generation != bucket.generation) return;
      permit.completed = true;
      if (bucket.state == State.HALF_OPEN) {
        bucket.halfOpenInFlight--;
        if (outcome == Outcome.FAILURE) open(bucket, nowMs);
        if (outcome == Outcome.SUCCESS && ++bucket.halfOpenSuccesses == halfOpenProbes) {
          bucket.clearWindow();
          transition(bucket, State.CLOSED);
        }
      } else if (outcome != Outcome.IGNORED) {
        bucket.append(outcome == Outcome.FAILURE);
        if (outcome == Outcome.FAILURE && bucket.sampleCount >= minimumCalls
            && (double) bucket.failures / bucket.sampleCount >= failureRateThreshold) {
          open(bucket, nowMs);
        }
      }
    }
  }

  private Decision reject(Bucket bucket, long retryAtMs) {
    metrics.circuitRejected(bucket.provider);
    return new Decision(false, retryAtMs, null);
  }

  private void open(Bucket bucket, long nowMs) {
    bucket.openUntil = nowMs + openDurationMs;
    transition(bucket, State.OPEN);
  }

  private void transition(Bucket bucket, State next) {
    State previous = bucket.state;
    bucket.state = next;
    bucket.generation++;
    bucket.halfOpenInFlight = bucket.halfOpenSuccesses = 0;
    metrics.circuitTransition(bucket.provider, previous.name(), next.name());
  }

  public State state(String provider) {
    Bucket bucket = bucket(provider);
    synchronized (bucket) {
      return bucket.state;
    }
  }

  void reset() {
    for (Bucket bucket : buckets.values()) {
      synchronized (bucket) {
        bucket.generation++;
        bucket.state = State.CLOSED;
        bucket.openUntil = 0;
        bucket.halfOpenInFlight = bucket.halfOpenSuccesses = 0;
        bucket.clearWindow();
      }
    }
  }

  private Bucket bucket(String provider) {
    Bucket bucket = buckets.get(provider.trim().toUpperCase(Locale.ROOT));
    if (bucket == null) throw new IllegalArgumentException("未知提供方 " + provider);
    return bucket;
  }
}
