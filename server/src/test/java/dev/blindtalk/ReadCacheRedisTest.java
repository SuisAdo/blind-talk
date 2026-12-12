package dev.blindtalk;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.server.ResponseStatusException;

/** 在指定的本机 Redis 端口验证 Lua 版本水位与两个独立 L1 实例之间的失效。 */
@EnabledIfEnvironmentVariable(named = "READ_CACHE_TEST_REDIS_PORT", matches = "[0-9]+")
class ReadCacheRedisTest {
  @Test
  void redisRejectsStaleWriteAndEvictsPeerAfterPublication() throws Exception {
    var connection = new LettuceConnectionFactory(
        "127.0.0.1", Integer.parseInt(System.getenv("READ_CACHE_TEST_REDIS_PORT")));
    connection.afterPropertiesSet();
    var redis = new StringRedisTemplate(connection);
    var writerMetrics = mock(ReliabilityMetrics.class);
    var readerMetrics = mock(ReliabilityMetrics.class);
    var lateWriterMetrics = mock(ReliabilityMetrics.class);
    var writer = new ReadCache(redis, writerMetrics, true, true, 30, 30, 300);
    var reader = new ReadCache(redis, readerMetrics, true, true, 30, 30, 300);
    var lateWriter = new ReadCache(redis, lateWriterMetrics, true, true, 30, 30, 300);
    var remoteInvalidation = new CountDownLatch(1);
    doAnswer(call -> {
      remoteInvalidation.countDown();
      return null;
    }).when(readerMetrics).cacheInvalidation("remote");

    String id = Support.id();
    String key = "blind:snap:{" + id + "}";
    var listener = new RedisFeatures().eventListener(connection, mock(Events.class), reader);
    try {
      listener.afterPropertiesSet();
      listener.start();
      assertThat(writer.putSnapshot(id, entry(id, 1))).isTrue();
      assertThat(reader.getSessionSnapshot("owner", id, ReadCacheRedisTest::unexpectedLoad))
          .containsEntry("version", 1L);
      verify(readerMetrics).cacheAccess("snapshot", "l2", "hit");
      assertThatThrownBy(() -> lateWriter.getSessionSnapshot("other", id, ReadCacheRedisTest::unexpectedLoad))
          .isInstanceOfSatisfying(ResponseStatusException.class,
              failure -> assertThat(failure.getStatusCode().value()).isEqualTo(404));

      writer.invalidateSessionAfterCommit(id, 2);
      assertThat(remoteInvalidation.await(5, SECONDS)).isTrue();
      assertThat(redis.opsForHash().entries(key)).containsExactlyEntriesOf(Map.of("min_ver", "2"));
      assertThat(redis.getExpire(key, SECONDS)).isBetween(55L, 71L);
      assertThat(lateWriter.putSnapshot(id, entry(id, 1))).isFalse();
      verify(lateWriterMetrics).cacheAccess("snapshot", "l2", "stale_rejected");

      assertThat(reader.getSessionSnapshot("owner", id,
          () -> Map.of("id", id, "user_id", "owner", "version", 2))).containsEntry("version", 2L);
      writer.invalidateSessionAfterCommit(id, 1);
      assertThat(redis.opsForHash().entries(key)).containsEntry("ver", "2").containsEntry("min_ver", "2");
      assertThat(reader.getSessionSnapshot("owner", id, ReadCacheRedisTest::unexpectedLoad))
          .containsEntry("version", 2L);
    } finally {
      listener.destroy();
      try {
        redis.delete(key);
      } finally {
        connection.destroy();
      }
    }
  }

  private static ReadCache.SessionEntry entry(String id, long version) {
    return new ReadCache.SessionEntry("owner", version,
        Support.json(Map.of("id", id, "user_id", "owner", "version", version)));
  }

  private static Map<String, Object> unexpectedLoad() {
    throw new AssertionError("应从缓存读取快照");
  }
}
