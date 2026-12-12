package dev.blindtalk;

import static dev.blindtalk.ProviderCircuitBreaker.State.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.List;
import java.util.Map;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** H2 与 MySQL 共享的熔断契约，用本机 HTTP 桩验证作业等待、预算和恢复。 */
abstract class ResilienceAndCacheContract extends ReadCacheContract {
  private static final String ANSWER = "volatile 不能保证自增原子性";
  @Autowired WebApplicationContext web;

  @BeforeEach
  @AfterEach
  void resetCircuit() {
    circuitBreaker.reset();
  }

  @Test
  void openCircuitDefersWithoutSpendingBudgetOrAttemptsAndRecovers() throws Exception {
    var control = adapterControl(100);
    double rejectedBefore = reliabilityMetrics.registry()
        .counter("blind.circuit.rejected", "provider", "LLM").count();
    try (var http = new HttpFixture(ANSWER)) {
      var localWorker = new Worker(db, control, reliabilityMetrics, 1, 1, 0, 200, tx, training,
          catalog, http.remote(control), storage, eventPublisher, true, false, 30_000L);
      try {
        http.status = 503;
        for (int i = 0; i < 5; i++) localWorker.run(newJob());
        assertThat(http.calls).hasValue(5);
        assertThat(circuitBreaker.state("LLM")).isEqualTo(OPEN);
        assertThat(circuitBreaker.state("ASR")).isEqualTo(CLOSED);
        assertThat(reliabilityMetrics.registry().get("blind.circuit.state").tag("provider", "LLM").gauge().value())
            .isEqualTo(2);

        String deferred = newJob();
        int usageBefore = usage(user);
        localWorker.run(deferred);
        var waiting = jobRow(deferred);
        assertThat(waiting).containsEntry("state", "QUEUED").containsEntry("wait_reason", "CIRCUIT_OPEN")
            .containsEntry("attempts", 0);
        assertThat(JobView.of(waiting)).containsEntry("recovery_action", "WAIT").containsEntry("can_retry", false);
        assertThat((String) JobView.of(waiting).get("last_error")).contains("冷却后自动继续");
        assertThat(http.calls).hasValue(5);
        assertThat(usage(user)).isEqualTo(usageBefore);
        assertThat(reliabilityMetrics.registry().get("blind.circuit.rejected").tag("provider", "LLM").counter().count())
            .isEqualTo(rejectedBefore + 1);

        MockMvcBuilders.webAppContextSetup(web).build().perform(get("/actuator/health"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.components.reliability.status").value("UP"))
            .andExpect(jsonPath("$.components.reliability.details.circuitAsr").value("CLOSED"))
            .andExpect(jsonPath("$.components.reliability.details.circuitLlm").value("OPEN"));

        http.status = 200;
        long retryAt = ((Number) waiting.get("next_run")).longValue();
        while (System.currentTimeMillis() < retryAt) {
          Thread.sleep(Math.min(100, Math.max(1, retryAt - System.currentTimeMillis())));
        }
        localWorker.run(deferred);
        assertThat(jobRow(deferred)).containsEntry("state", "COMPLETED").containsEntry("attempts", 1);
        assertThat(circuitBreaker.state("LLM")).isEqualTo(HALF_OPEN);
        localWorker.run(newJob());
        assertThat(circuitBreaker.state("LLM")).isEqualTo(CLOSED);
        assertThat(http.calls).hasValue(7);
        assertThat(usage(user)).isEqualTo(usageBefore + 2);
      } finally {
        localWorker.close();
      }
    }
  }

  @Test
  void clientRejectionsAndPreHttpDeferralsReturnHalfOpenPermits() throws Exception {
    long past = System.currentTimeMillis() - 10_000;
    for (int i = 0; i < 5; i++) {
      circuitBreaker.recordUpstreamFailure(circuitBreaker.tryAcquire("LLM", past).permit(), past);
    }
    assertThat(circuitBreaker.state("LLM")).isEqualTo(OPEN);
    var redisDenied = mock(StringRedisTemplate.class, invocation -> {
      assertThat(invocation.<List<String>>getArgument(1))
          .containsExactly("blind:tb:{LLM}:u:{" + user + "}", "blind:tb:{LLM}:global");
      return 1234L;
    });
    var rateLimited = new CallControl(db, tx, redisDenied, publishedDatasets, training, circuitBreaker,
        true, 100, 5, 10, 30, 30);
    var budgetExhausted = adapterControl(0);
    var normal = adapterControl(100);
    try (var http = new HttpFixture(ANSWER)) {
      assertThatThrownBy(() -> call(rateLimited, http)).isInstanceOfSatisfying(CallControl.Deferred.class,
          error -> assertThat(error.code).isEqualTo("RATE_LIMITED"));
      assertThatThrownBy(() -> call(budgetExhausted, http)).isInstanceOfSatisfying(CallControl.Failure.class,
          error -> assertThat(error.code).isEqualTo("BUDGET_EXHAUSTED"));
      assertThat(http.calls).hasValue(0);
      assertThat(usage(user)).isZero();
      for (int status : new int[]{400, 401, 403}) {
        http.status = status;
        assertThatThrownBy(() -> call(normal, http)).isInstanceOfSatisfying(CallControl.Failure.class,
            error -> assertThat(error.code).isEqualTo(status == 400 ? "PROVIDER_REJECTED" : "PROVIDER_CONFIG"));
        assertThat(circuitBreaker.state("LLM")).isEqualTo(HALF_OPEN);
      }
      http.status = 200;
      call(normal, http);
      call(normal, http);
      assertThat(http.calls).hasValue(5);
      assertThat(circuitBreaker.state("LLM")).isEqualTo(CLOSED);
    }
  }

  private String newJob() {
    return (String) submit(newSession(), Support.id(), ANSWER).get("id");
  }

  private Map<String, Object> jobRow(String id) {
    return db.queryForMap("SELECT * FROM job WHERE id=?", id);
  }

  private void call(CallControl control, HttpFixture http) throws Exception {
    String id = bindAdapterJob(control, "DIAGNOSE", ANSWER);
    try {
      control.execute(user, id, "LLM", "fixture", http.request(), new OkHttpClient());
    } finally {
      control.clear();
    }
  }
}
