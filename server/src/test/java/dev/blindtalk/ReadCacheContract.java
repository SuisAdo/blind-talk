package dev.blindtalk;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** H2 与 MySQL 共用的读链路契约，验证无锁读取、版本一致性和缓存边界。 */
abstract class ReadCacheContract extends ReliabilityContract {
  @Test
  void concurrentReadsAndWritesDoNotBlockOrDeadlock() throws Exception {
    var initial = newSession();
    String id = (String) initial.get("id");
    String answer = "volatile 就是原子的";
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(9)) {
      // 冷读必须在另一个事务释放会话写锁之前完成。
      tx.executeWithoutResult(status -> {
        db.update("UPDATE training_session SET version=version+1 WHERE id=?", id);
        try {
          var snapshot = pool.submit(() -> training.session(user, id)).get(3, SECONDS);
          assertThat(version(snapshot)).isZero();
        } catch (Exception e) {
          throw new AssertionError("持有写锁时，冷快照仍应读到已提交版本", e);
        } finally {
          status.setRollbackOnly();
        }
      });
      readCache.invalidateSessionAfterCommit(id);

      var readers = new ArrayList<Future<?>>();
      for (int i = 0; i < 8; i++) {
        readers.add(pool.submit(() -> {
          assertThat(start.await(5, SECONDS)).isTrue();
          long previousVersion = 0;
          for (int read = 0; read < 120; read++) {
            var snapshot = training.session(user, id);
            assertThat(version(snapshot)).isGreaterThanOrEqualTo(previousVersion);
            assertSnapshotState(snapshot, answer);
            previousVersion = version(snapshot);
          }
          return null;
        }));
      }
      var writer = pool.submit(() -> {
        assertThat(start.await(5, SECONDS)).isTrue();
        var job = submit(initial, Support.id(), answer);
        assertThat(version(training.session(user, id))).isEqualTo(1);
        var claim = worker.claim((String) job.get("id"));
        assertThat(claim).isNotNull();
        assertThat(version(training.session(user, id))).isEqualTo(2);
        var control = adapterControl(100);
        try {
          control.start(control.bind(claim));
          var started = training.session(user, id);
          assertThat(version(started)).isEqualTo(3);
          assertSnapshotState(started, answer);
        } finally {
          control.clear();
        }
        var diagnosis = Providers.demonstration(catalog.get("volatile-v1"), answer);
        assertThat(worker.complete(claim, diagnosis, 1)).isTrue();
        return null;
      });
      start.countDown();
      writer.get(15, SECONDS);
      for (var reader : readers) reader.get(15, SECONDS);
      var finished = training.session(user, id);
      assertThat(version(finished)).isEqualTo(4);
      assertSnapshotState(finished, answer);
    }
  }

  private static void assertSnapshotState(Map<String, Object> snapshot, String answer) {
    var turns = rows(snapshot, "turns");
    var jobs = rows(snapshot, "jobs");
    if (version(snapshot) == 0) {
      assertThat(jobs).isEmpty();
      assertThat(turns).hasSize(1);
      assertThat(turns.getFirst().get("answer_text")).isNull();
      assertThat(snapshot.get("status")).isEqualTo("WAITING");
      return;
    }
    assertThat(jobs).hasSize(1);
    var job = jobs.getFirst();
    var answered = turns.getFirst();
    assertThat(job.get("turn_id")).isEqualTo(answered.get("id"));
    assertThat(answered.get("answer_text")).isEqualTo(answer);
    assertThat(job.get("attempts")).isEqualTo(version(snapshot) >= 3 ? 1 : 0);
    if (version(snapshot) == 4) {
      assertThat(job.get("state")).isEqualTo("COMPLETED");
      assertThat(answered.get("diagnosis")).isNotNull();
      assertThat(turns).hasSize(2);
      assertThat(snapshot.get("current_turn")).isEqualTo(turns.getLast().get("id"));
      assertThat(snapshot.get("status")).isEqualTo("WAITING");
    } else {
      assertThat(job.get("state")).isEqualTo(version(snapshot) == 1 ? "QUEUED" : "RUNNING");
      assertThat(answered.get("diagnosis")).isNull();
      assertThat(turns).hasSize(1);
      assertThat(snapshot.get("current_turn")).isEqualTo(answered.get("id"));
      assertThat(snapshot.get("status")).isEqualTo("PROCESSING");
    }
  }

  @Test
  void cacheSingleFlightCoalescesConcurrentMisses() throws Exception {
    var initial = newSession();
    String id = (String) initial.get("id");
    readCache.invalidateSessionAfterCommit(id);
    var loaderEntered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var calls = new AtomicInteger();
    String metric = "blind.cache.singleflight.coalesced";
    double before = counter(metric, "cache", "snapshot");
    try (var pool = Executors.newFixedThreadPool(8)) {
      var results = new ArrayList<Future<Map<String, Object>>>();
      try {
        for (int i = 0; i < 8; i++) {
          results.add(pool.submit(() -> readCache.getSessionSnapshot(user, id, () -> {
            calls.incrementAndGet();
            loaderEntered.countDown();
            try {
              assertThat(release.await(10, SECONDS)).isTrue();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new AssertionError(e);
            }
            return tx.execute(status -> training.session(user, id));
          })));
        }
        assertThat(loaderEntered.await(5, SECONDS)).isTrue();
        long deadline = System.nanoTime() + SECONDS.toNanos(5);
        while (counter(metric, "cache", "snapshot") - before < 7 && System.nanoTime() < deadline)
          Thread.sleep(5);
        assertThat(counter(metric, "cache", "snapshot") - before).isEqualTo(7);
      } finally {
        release.countDown();
      }
      for (var result : results) assertThat(result.get(5, SECONDS).get("id")).isEqualTo(id);
      assertThat(calls).hasValue(1);
      var first = results.getFirst().get();
      first.put("status", "CHANGED");
      rows(first, "turns").getFirst().put("kind", "CHANGED");
      var next = training.session(user, id);
      assertThat(next.get("status")).isEqualTo("WAITING");
      assertThat(rows(next, "turns").getFirst().get("kind")).isEqualTo("MAIN");
    }
  }

  @Test
  void staleSnapshotWriteBackIsRejectedByVersionGuard() {
    var initial = newSession();
    String id = (String) initial.get("id");
    var stale = training.session(user, id);
    submit(initial, Support.id(), "volatile 就是原子的");
    double before = access("snapshot", "stale_rejected");
    assertThat(readCache.putSnapshot(id,
        new ReadCache.SessionEntry(user, version(stale), Support.json(stale)))).isFalse();
    assertThat(access("snapshot", "stale_rejected")).isGreaterThan(before);
    assertThat(version(training.session(user, id))).isEqualTo(1);
  }

  @Test
  void negativeCacheBlocksRepeatedInvalidLookups() {
    String missing = Support.id();
    String invalidToken = "Bearer " + Support.id();
    for (String cache : List.of("question", "token", "snapshot")) {
      double before = access(cache, "negative_hit");
      for (int i = 0; i < 2; i++) {
        switch (cache) {
          case "question" -> expectStatus(HttpStatus.NOT_FOUND, () -> catalog.get(missing));
          case "token" -> expectStatus(HttpStatus.UNAUTHORIZED, () -> auth.user(invalidToken));
          case "snapshot" -> expectStatus(HttpStatus.NOT_FOUND, () -> training.session(user, missing));
          default -> throw new AssertionError(cache);
        }
      }
      assertThat(access(cache, "negative_hit") - before).isEqualTo(1);
    }
    String id = (String) newSession().get("id");
    expectStatus(HttpStatus.NOT_FOUND, () -> training.session("other-user", id));
    assertThat(training.session(user, id).get("user_id")).isEqualTo(user);
    expectStatus(HttpStatus.NOT_FOUND, () -> training.session("other-user", id));
  }

  @Test
  void rolledBackTransactionDoesNotEvictCachedSnapshot() {
    String id = (String) newSession().get("id");
    assertThat(version(training.session(user, id))).isZero();
    double before = counter("blind.cache.invalidations", "source", "local");
    tx.executeWithoutResult(status -> {
      db.update("UPDATE training_session SET version=version+1 WHERE id=?", id);
      readCache.invalidateSessionAfterCommit(id, 1);
      status.setRollbackOnly();
    });
    var stillCached = readCache.getSessionSnapshot(user, id, () -> {
      throw new AssertionError("回滚后不应重新加载");
    });
    assertThat(version(stillCached)).isZero();
    assertThat(counter("blind.cache.invalidations", "source", "local")).isEqualTo(before);

    tx.executeWithoutResult(status -> {
      db.update("UPDATE training_session SET version=version+1 WHERE id=?", id);
      readCache.invalidateSessionAfterCommit(id, 1);
    });
    assertThat(counter("blind.cache.invalidations", "source", "local")).isEqualTo(before + 1);
    assertThat(version(training.session(user, id))).isEqualTo(1);
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> rows(Map<String, Object> snapshot, String key) {
    return (List<Map<String, Object>>) snapshot.get(key);
  }

  private static long version(Map<String, Object> snapshot) {
    return ((Number) snapshot.get("version")).longValue();
  }

  private void expectStatus(HttpStatus status, Runnable action) {
    assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
        failure -> assertThat(failure.getStatusCode()).isEqualTo(status));
  }

  private double access(String cache, String result) {
    return counter("blind.cache.access", "cache", cache, "layer", "l1", "result", result);
  }

  private double counter(String name, String... tags) {
    var counter = reliabilityMetrics.registry().find(name).tags(tags).counter();
    return counter == null ? 0 : counter.count();
  }
}
