package dev.blindtalk;

import static dev.blindtalk.ProviderCircuitBreaker.State.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** 以可控时钟测试滑窗、提供方隔离与并发探针。 */
class CircuitBreakerTest {
  private final ReliabilityMetrics metrics = mock(ReliabilityMetrics.class);
  private final ProviderCircuitBreaker breaker = new ProviderCircuitBreaker(metrics, true, 4, 4, 0.5, 1000, 2);

  @Test
  void ignoresUncountedResultsAndOpensAtThresholdAfterMinimumCalls() {
    var first = breaker.tryAcquire("llm", 0);
    assertThat(first.permitted()).isTrue();
    breaker.recordUpstreamFailure(first.permit(), 0);
    for (int i = 0; i < 3; i++) breaker.recordIgnored(breaker.tryAcquire("LLM", 1).permit());
    breaker.recordSuccess(breaker.tryAcquire("LLM", 2).permit());
    breaker.recordSuccess(breaker.tryAcquire("LLM", 3).permit());
    assertThat(breaker.state("LLM")).isEqualTo(CLOSED);

    fail(4);
    assertThat(breaker.state("LLM")).isEqualTo(OPEN);
    assertThat(breaker.tryAcquire("LLM", 999).retryAtMs()).isEqualTo(1004);
    assertThat(breaker.tryAcquire("ASR", 999).permitted()).isTrue();
    verify(metrics).circuitTransition("LLM", "CLOSED", "OPEN");
    verify(metrics).circuitRejected("LLM");
  }

  @Test
  void evictsOldFailuresAndResetInvalidatesOutstandingPermits() {
    fail(0);
    for (int i = 1; i <= 4; i++) breaker.recordSuccess(breaker.tryAcquire("LLM", i).permit());
    fail(5);
    assertThat(breaker.state("LLM")).isEqualTo(CLOSED);
    var stale = breaker.tryAcquire("LLM", 6).permit();
    breaker.reset();
    breaker.recordUpstreamFailure(stale, 7);
    breaker.recordSuccess(breaker.tryAcquire("LLM", 8).permit());
    breaker.recordSuccess(breaker.tryAcquire("LLM", 9).permit());
    fail(10);
    assertThat(breaker.state("LLM")).isEqualTo(CLOSED);
  }

  @Test
  void limitsConcurrentProbesAndClosesAfterTwoSuccesses() throws Exception {
    open();
    var start = new CountDownLatch(1);
    var calls = new ArrayList<Future<ProviderCircuitBreaker.Decision>>();
    var probes = new ArrayList<ProviderCircuitBreaker.Permit>();
    try (var pool = Executors.newFixedThreadPool(8)) {
      for (int i = 0; i < 8; i++) {
        calls.add(pool.submit(() -> {
          start.await();
          return breaker.tryAcquire("LLM", 1003);
        }));
      }
      start.countDown();
      for (var call : calls) {
        var decision = call.get(5, java.util.concurrent.TimeUnit.SECONDS);
        if (decision.permitted()) probes.add(decision.permit());
        else assertThat(decision.retryAtMs()).isEqualTo(1503);
      }
    }
    assertThat(probes).hasSize(2);
    assertThat(breaker.state("LLM")).isEqualTo(HALF_OPEN);
    breaker.recordSuccess(probes.getFirst());
    assertThat(breaker.tryAcquire("LLM", 1004).permitted()).isFalse();
    breaker.recordIgnored(probes.getLast());
    breaker.recordIgnored(probes.getLast());
    var replacement = breaker.tryAcquire("LLM", 1005);
    assertThat(replacement.permitted()).isTrue();
    assertThat(breaker.tryAcquire("LLM", 1005).permitted()).isFalse();
    breaker.recordSuccess(replacement.permit());
    assertThat(breaker.state("LLM")).isEqualTo(CLOSED);
    verify(metrics).circuitTransition("LLM", "OPEN", "HALF_OPEN");
    verify(metrics).circuitTransition("LLM", "HALF_OPEN", "CLOSED");
  }

  @Test
  void probeFailureReopensAndIgnoresLateSuccess() {
    open();
    var first = breaker.tryAcquire("LLM", 1003).permit();
    var second = breaker.tryAcquire("LLM", 1003).permit();
    breaker.recordUpstreamFailure(first, 1010);
    assertThat(breaker.state("LLM")).isEqualTo(OPEN);
    assertThat(breaker.tryAcquire("LLM", 2009).retryAtMs()).isEqualTo(2010);
    var fresh = breaker.tryAcquire("LLM", 2010);
    breaker.recordSuccess(second);
    breaker.recordSuccess(fresh.permit());
    assertThat(breaker.state("LLM")).isEqualTo(HALF_OPEN);
    verify(metrics).circuitTransition("LLM", "HALF_OPEN", "OPEN");
  }

  @Test
  void disabledBreakerAllowsUntrackedCalls() {
    var disabled = new ProviderCircuitBreaker(metrics, false, 1, 1, 1, 1000, 1);
    var decision = disabled.tryAcquire("ASR", 0);
    assertThat(decision.permitted()).isTrue();
    assertThat(decision.permit()).isNull();
    disabled.recordUpstreamFailure(decision.permit(), 0);
    assertThat(disabled.state("ASR")).isEqualTo(CLOSED);
  }

  private void open() {
    for (int i = 0; i < 4; i++) fail(i);
    assertThat(breaker.state("LLM")).isEqualTo(OPEN);
  }

  private void fail(long now) {
    var decision = breaker.tryAcquire("LLM", now);
    assertThat(decision.permitted()).isTrue();
    breaker.recordUpstreamFailure(decision.permit(), now);
  }
}
