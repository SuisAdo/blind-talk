package dev.blindtalk;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 在独立 Redis 上验证 Lua 的补充时点、同次双扣和拒绝时原值保留。 */
@EnabledIfEnvironmentVariable(named = "TOKEN_BUCKET_TEST_REDIS_PORT", matches = "[0-9]+")
class RedisTokenBucketTest {
  @Test
  void refillsAtExactMillisecondAndLeavesBothBucketsUntouchedOnDenial() {
    var connection = connection();
    var redis = new StringRedisTemplate(connection);
    String prefix = "test:blind:tb:{LLM}:" + Support.id() + ":";
    String user = prefix + "u:user", global = prefix + "global", api = prefix + "api";
    var keys = List.of(user, global);
    long now = 1_800_000_000_000L;
    try {
      assertThat(RedisTokenBucket.waitMs(redis, now, keys, 2, 3)).isZero();
      assertThat(RedisTokenBucket.waitMs(redis, now, keys, 2, 3)).isZero();
      var beforeUser = redis.opsForHash().entries(user);
      var beforeGlobal = redis.opsForHash().entries(global);
      assertThat(RedisTokenBucket.waitMs(redis, now + 10_000, keys, 2, 3)).isEqualTo(20_000);
      assertThat(redis.opsForHash().entries(user)).isEqualTo(beforeUser);
      assertThat(redis.opsForHash().entries(global)).isEqualTo(beforeGlobal);
      assertThat(RedisTokenBucket.waitMs(redis, now + 29_999, keys, 2, 3)).isEqualTo(1);
      assertThat(RedisTokenBucket.waitMs(redis, now + 30_000, keys, 2, 3)).isZero();
      assertThat(redis.opsForHash().get(user, "tokens")).isEqualTo("0");
      assertThat(redis.getExpire(global, TimeUnit.SECONDS)).isBetween(115L, 120L);

      String anotherUser = prefix + "u:another";
      assertThat(RedisTokenBucket.waitMs(redis, now + 30_000, List.of(anotherUser, global), 2, 3)).isZero();
      assertThat(RedisTokenBucket.waitMs(redis, now + 30_000, List.of(anotherUser, global), 2, 3)).isEqualTo(10_000);
      assertThat(redis.opsForHash().get(anotherUser, "tokens")).isEqualTo("1");

      for (int i = 0; i < 7; i++) assertThat(RedisTokenBucket.waitMs(redis, now, List.of(api), 7)).isZero();
      assertThat(RedisTokenBucket.waitMs(redis, now, List.of(api), 7)).isEqualTo(8572);
      assertThat(RedisTokenBucket.waitMs(redis, now + 8571, List.of(api), 7)).isEqualTo(1);
      assertThat(RedisTokenBucket.waitMs(redis, now + 8572, List.of(api), 7)).isZero();
      assertThat(RedisTokenBucket.waitMs(redis, now + 8572, List.of(api), 7)).isEqualTo(8571);
    } finally {
      try {
        redis.delete(List.of(user, global, api, prefix + "u:another"));
      } finally {
        connection.destroy();
      }
    }
  }

  @Test
  void apiReturns429ForEmptyBucketAnd503ForRedisFailure() {
    var connection = connection();
    var redis = new StringRedisTemplate(connection);
    String user = Support.id();
    String key = "blind:tb:api:{" + user + "}";
    var auth = mock(Auth.class);
    when(auth.user("test-token")).thenReturn(user);
    var training = mock(Training.class);
    var answer = new Api.Answer("request", 0, "answer", null);
    try {
      var api = new Api(auth, training, null, null, null, null, null, redis, true, 1);
      assertThat(api.answer("test-token", "session", "turn", answer).getStatusCode())
          .isEqualTo(HttpStatus.ACCEPTED);
      assertThat(redis.opsForHash().get(key, "tokens")).isEqualTo("0");
      assertThatThrownBy(() -> api.answer("test-token", "session", "turn", answer))
          .isInstanceOfSatisfying(ResponseStatusException.class,
              error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));

      var unavailable = mock(StringRedisTemplate.class, ignored -> {
        throw new IllegalStateException("Redis unavailable");
      });
      var failClosed = new Api(auth, training, null, null, null, null, null, unavailable, true, 1);
      assertThatThrownBy(() -> failClosed.answer("test-token", "session", "turn", answer))
          .isInstanceOfSatisfying(ResponseStatusException.class,
              error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
      verify(training).submit(user, "session", "turn", "request", 0, "answer", null);
    } finally {
      try {
        redis.delete(key);
      } finally {
        connection.destroy();
      }
    }
  }

  private static LettuceConnectionFactory connection() {
    var connection = new LettuceConnectionFactory(
        "127.0.0.1", Integer.parseInt(System.getenv("TOKEN_BUCKET_TEST_REDIS_PORT")));
    connection.afterPropertiesSet();
    return connection;
  }
}
