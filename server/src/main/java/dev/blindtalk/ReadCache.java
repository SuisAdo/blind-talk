package dev.blindtalk;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

/**
 * 统一管理题库、令牌和会话读缓存，合并进程内并发回源。
 * 会话按版本回填和失效，数据库提交后才向其他实例传播失效消息。
 */
@Component
public class ReadCache {
  static final String INVALIDATION_CHANNEL = "blind-cache-invalidate";
  private static final Logger log = LoggerFactory.getLogger(ReadCache.class);
  private static final String MISSING = "-";
  private static final String QUESTION_LIST = "blind:question-list:v1";
  private static final TokenEntry MISSING_TOKEN = new TokenEntry(null, 0);
  private static final DefaultRedisScript<Long> PUT_SNAPSHOT = new DefaultRedisScript<>("""
      local minv = tonumber(redis.call('HGET', KEYS[1], 'min_ver') or '-1')
      local ver = tonumber(redis.call('HGET', KEYS[1], 'ver') or '-1')
      local nxt = tonumber(ARGV[1])
      if nxt >= minv and nxt > ver then
        redis.call('HSET', KEYS[1], 'ver', ARGV[1], 'min_ver', ARGV[1], 'owner', ARGV[2], 'payload', ARGV[3])
        redis.call('EXPIRE', KEYS[1], tonumber(ARGV[4]))
        return 1
      end
      return 0
      """, Long.class);
  private static final DefaultRedisScript<Long> INVALIDATE_SNAPSHOT = new DefaultRedisScript<>("""
      local minv = tonumber(redis.call('HGET', KEYS[1], 'min_ver') or '-1')
      local nxt = tonumber(ARGV[1])
      if nxt > minv then
        redis.call('HSET', KEYS[1], 'min_ver', ARGV[1])
      end
      local ver = tonumber(redis.call('HGET', KEYS[1], 'ver') or '-1')
      if nxt < 0 or ver < nxt then
        redis.call('HDEL', KEYS[1], 'payload', 'owner', 'ver')
      end
      redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
      return 1
      """, Long.class);

  record TokenEntry(String user, long expiresAt) {}
  record SessionEntry(String owner, long version, String payloadJson) {}
  private record SessionLookup(String user, String id) {}

  private final StringRedisTemplate redis;
  private final ReliabilityMetrics metrics;
  private final boolean enabled, redisEnabled;
  private final int sessionTtlSec, tokenTtlSec, questionTtlSec, floorTtlSec;
  private final Cache<String, String> questionListCache;
  private final Cache<String, String> questionCache;
  private final Cache<String, TokenEntry> tokenCache;
  private final Cache<String, SessionEntry> sessionCache;
  private final Cache<String, Long> sessionMinVersion;
  private final Cache<SessionLookup, Boolean> sessionNegativeCache;
  private final ConcurrentHashMap<String, CompletableFuture<Object>> inflight = new ConcurrentHashMap<>();
  private final Object[] sessionLocks = new Object[64];

  public ReadCache(
      StringRedisTemplate redis, ReliabilityMetrics metrics,
      @Value("${blind.cache-enabled:true}") boolean enabled,
      @Value("${blind.redis-enabled:false}") boolean redisEnabled,
      @Value("${blind.cache.session-ttl-sec:30}") int sessionTtlSec,
      @Value("${blind.cache.token-ttl-sec:30}") int tokenTtlSec,
      @Value("${blind.cache.question-ttl-sec:300}") int questionTtlSec) {
    this.redis = redis;
    this.metrics = metrics;
    this.enabled = enabled;
    this.redisEnabled = enabled && redisEnabled;
    this.sessionTtlSec = sessionTtlSec;
    this.tokenTtlSec = tokenTtlSec;
    this.questionTtlSec = questionTtlSec;
    floorTtlSec = Math.max(60, sessionTtlSec * 2);
    questionListCache = Caffeine.newBuilder().maximumSize(16)
        .expireAfterWrite(Duration.ofSeconds(questionTtlSec)).build();
    questionCache = Caffeine.newBuilder().maximumSize(128)
        .expireAfter(Expiry.<String, String>writing((key, value) ->
            Duration.ofSeconds(MISSING.equals(value) ? 30 : questionTtlSec))).build();
    tokenCache = Caffeine.newBuilder().maximumSize(2048)
        .expireAfter(Expiry.<String, TokenEntry>writing((key, value) -> value.user() == null
            ? Duration.ofSeconds(10)
            : Duration.ofMillis(Math.max(0, Math.min(TimeUnit.SECONDS.toMillis(tokenTtlSec),
                value.expiresAt() - System.currentTimeMillis()))))).build();
    sessionCache = Caffeine.newBuilder().maximumSize(1024)
        .expireAfterWrite(Duration.ofSeconds(sessionTtlSec)).build();
    sessionMinVersion = Caffeine.newBuilder().maximumSize(4096)
        .expireAfterWrite(Duration.ofSeconds(floorTtlSec)).build();
    sessionNegativeCache = Caffeine.newBuilder().maximumSize(2048)
        .expireAfterWrite(Duration.ofSeconds(5)).build();
    for (int i = 0; i < sessionLocks.length; i++) sessionLocks[i] = new Object();
  }

  @SuppressWarnings("unchecked")
  <T> T coalesce(String cacheName, String key, Supplier<T> loader) {
    var future = new CompletableFuture<Object>();
    var running = inflight.putIfAbsent(cacheName + ":" + key, future);
    if (running != null) {
      metrics.cacheSingleflightCoalesced(cacheName);
      try {
        return (T) running.join();
      } catch (CompletionException e) {
        if (e.getCause() instanceof RuntimeException cause) throw cause;
        if (e.getCause() instanceof Error cause) throw cause;
        throw e;
      }
    }
    try {
      T value = loader.get();
      future.complete(value);
      return value;
    } catch (RuntimeException | Error e) {
      future.completeExceptionally(e);
      throw e;
    } finally {
      inflight.remove(cacheName + ":" + key, future);
    }
  }

  @SuppressWarnings("unchecked")
  List<Map<String, String>> getQuestionList(Supplier<List<Map<String, String>>> loader) {
    if (!enabled) return loader.get();
    String json = getQuestionValue("question_list", QUESTION_LIST, questionListCache,
        () -> Support.json(loader.get()));
    return Support.read(json, List.class);
  }

  Catalog.Question getQuestion(String id, Supplier<Catalog.Question> loader) {
    if (!enabled) return loader.get();
    String json = getQuestionValue("question", questionKey(id), questionCache, () -> {
      Catalog.Question question = loader.get();
      return question == null ? MISSING : Support.json(question);
    });
    return MISSING.equals(json) ? null : Support.read(json, Catalog.Question.class);
  }

  private String getQuestionValue(
      String name, String key, Cache<String, String> local, Supplier<String> loader) {
    String cached = local.getIfPresent(key);
    recordAccess(name, "l1", cached, MISSING.equals(cached));
    if (cached != null) return cached;
    return coalesce(name, key, () -> {
      String value = local.getIfPresent(key);
      if (value != null) return value;
      if (redisEnabled) {
        value = redisOperation("question_read", () -> redis.opsForValue().get(key));
        recordAccess(name, "l2", value, MISSING.equals(value));
      }
      if (value == null) {
        value = loader.get();
        writeValue(key, value, MISSING.equals(value) ? 30 : questionTtlSec);
      }
      local.put(key, value);
      return value;
    });
  }

  void invalidateQuestions(List<String> insertedIds) {
    if (!enabled) return;
    evictLocalQuestions();
    if (!redisEnabled) return;
    redisOperation("question_invalidate", () -> {
      var keys = new ArrayList<>(insertedIds.stream().map(ReadCache::questionKey).toList());
      keys.add(QUESTION_LIST);
      return redis.delete(keys);
    });
    redisOperation("question_publish", () -> redis.convertAndSend(INVALIDATION_CHANNEL, "questions"));
  }

  private static String questionKey(String id) {
    return "blind:question:v1:" + id;
  }

  private void evictLocalQuestions() {
    questionListCache.invalidateAll();
    questionCache.invalidateAll();
  }

  TokenEntry getToken(String hash, Supplier<TokenEntry> loader) {
    if (!enabled) return loader.get();
    var cached = tokenCache.getIfPresent(hash);
    recordAccess("token", "l1", cached, cached != null && cached.user() == null);
    if (cached != null) return cached;
    return coalesce("token", hash, () -> {
      var token = tokenCache.getIfPresent(hash);
      if (token != null) return token;
      String key = "blind:token:v1:" + hash;
      if (redisEnabled) {
        token = redisOperation("token_read", () -> {
          String value = redis.opsForValue().get(key);
          if (value == null) return null;
          if (MISSING.equals(value)) return MISSING_TOKEN;
          var entry = Support.read(value, TokenEntry.class);
          return entry.user() != null && entry.expiresAt() > System.currentTimeMillis() ? entry : null;
        });
        recordAccess("token", "l2", token, token == MISSING_TOKEN);
      }
      if (token == null) {
        token = loader.get();
        if (token == null || token.expiresAt() <= System.currentTimeMillis()) {
          token = MISSING_TOKEN;
          writeValue(key, MISSING, 10);
        } else if (redisEnabled) {
          var entry = token;
          redisOperation("token_write", () -> {
            long ttl = Math.min(TimeUnit.SECONDS.toMillis(jitter(tokenTtlSec)),
                entry.expiresAt() - System.currentTimeMillis());
            if (ttl > 0) redis.opsForValue().set(key, Support.json(entry), Duration.ofMillis(ttl));
            return null;
          });
        }
      }
      tokenCache.put(hash, token);
      return token;
    });
  }

  @SuppressWarnings("unchecked")
  Map<String, Object> getSessionSnapshot(String user, String id, Supplier<Map<String, Object>> loader) {
    if (!enabled) return loader.get();
    var key = new SessionLookup(user, id);
    SessionEntry entry;
    do {
      entry = localSession(key);
      recordAccess("snapshot", "l1", entry, false);
      if (entry == null)
        entry = coalesce("snapshot", user + ":" + id, () -> loadSession(key, loader));
      // 等待 single-flight 的线程也要避开等待期间已失效的版本。
    } while (entry.version() < minimumVersion(id));
    if (!entry.owner().equals(user)) throw missingSession();
    Map<String, Object> snapshot = Support.read(entry.payloadJson(), Map.class);
    snapshot.put("version", entry.version());
    return snapshot;
  }

  private SessionEntry localSession(SessionLookup key) {
    var entry = sessionCache.getIfPresent(key.id());
    if (entry != null && !entry.owner().equals(key.user())) {
      metrics.cacheAccess("snapshot", "l1", "negative_hit");
      throw missingSession();
    }
    if (entry == null && sessionNegativeCache.getIfPresent(key) != null) {
      metrics.cacheAccess("snapshot", "l1", "negative_hit");
      throw missingSession();
    }
    return entry;
  }

  private SessionEntry loadSession(SessionLookup key, Supplier<Map<String, Object>> loader) {
    for (;;) {
      var current = localSession(key);
      if (current != null) return current;
      var shared = redisEnabled ? readRedisSession(key.id()) : null;
      if (redisEnabled) recordAccess("snapshot", "l2", shared, false);
      if (shared != null) {
        if (!shared.owner().equals(key.user())) throw missingSession();
        if (putLocalSnapshot(key.id(), shared)) return shared;
      }
      long beforeLoad = minimumVersion(key.id());
      Map<String, Object> snapshot;
      try {
        snapshot = loader.get();
      } catch (ResponseStatusException e) {
        if (e.getStatusCode() == HttpStatus.NOT_FOUND) putNegativeSession(key, beforeLoad);
        throw e;
      }
      var loaded = new SessionEntry((String) snapshot.get("user_id"),
          ((Number) snapshot.get("version")).longValue(), Support.json(snapshot));
      if (!loaded.owner().equals(key.user())) throw missingSession();
      // MySQL 的字符排序规则可能匹配同一主键的其他写法。
      if (!key.id().equals(snapshot.get("id"))) return loaded;
      if (putSnapshot(key.id(), loaded)) return loaded;
    }
  }

  private SessionEntry readRedisSession(String id) {
    return redisOperation("snapshot_read", () -> {
      var fields = redis.<String, String>opsForHash()
          .multiGet(snapshotKey(id), List.of("ver", "min_ver", "owner", "payload"));
      if (fields.get(0) == null || fields.get(2) == null || fields.get(3) == null) return null;
      long version = Long.parseLong(fields.get(0));
      if (fields.get(1) != null && version < Long.parseLong(fields.get(1))) return null;
      return new SessionEntry(fields.get(2), version, fields.get(3));
    });
  }

  private void putNegativeSession(SessionLookup key, long beforeLoad) {
    synchronized (sessionLock(key.id())) {
      // 创建可能与一次尚未读到记录的查询重叠。
      if (sessionCache.getIfPresent(key.id()) == null && minimumVersion(key.id()) == beforeLoad)
        sessionNegativeCache.put(key, true);
    }
  }

  boolean putSnapshot(String id, SessionEntry entry) {
    if (rejectLocalVersion(id, entry)) return false;
    if (redisEnabled) {
      Long result = redisOperation("snapshot_write", () -> redis.execute(
          PUT_SNAPSHOT, List.of(snapshotKey(id)), Long.toString(entry.version()),
          entry.owner(), entry.payloadJson(), Integer.toString(jitter(sessionTtlSec))));
      if (Long.valueOf(0).equals(result)) {
        metrics.cacheAccess("snapshot", "l2", "stale_rejected");
        return false;
      }
    }
    return putLocalSnapshot(id, entry);
  }

  private long minimumVersion(String id) {
    Long floor = sessionMinVersion.getIfPresent(id);
    return floor == null ? -1 : floor;
  }

  private boolean rejectLocalVersion(String id, SessionEntry entry) {
    SessionEntry old = sessionCache.getIfPresent(id);
    boolean rejected = entry.version() < minimumVersion(id)
        || (old != null && entry.version() <= old.version());
    if (rejected) metrics.cacheAccess("snapshot", "l1", "stale_rejected");
    return rejected;
  }

  private boolean putLocalSnapshot(String id, SessionEntry entry) {
    synchronized (sessionLock(id)) {
      if (rejectLocalVersion(id, entry)) return false;
      sessionMinVersion.asMap().merge(id, entry.version(), Math::max);
      sessionCache.put(id, entry);
      return true;
    }
  }

  public void invalidateSessionAfterCommit(String id) {
    invalidateSessionAfterCommit(id, -1);
  }

  public void invalidateSessionAfterCommit(String id, long minVersion) {
    if (!enabled) return;
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCommit() {
          invalidateSession(id, minVersion);
        }
      });
    } else {
      invalidateSession(id, minVersion);
    }
  }

  private void invalidateSession(String id, long minVersion) {
    evictLocalSession(id, minVersion);
    metrics.cacheInvalidation("local");
    if (!redisEnabled) return;
    redisOperation("snapshot_invalidate", () -> redis.execute(
        INVALIDATE_SNAPSHOT, List.of(snapshotKey(id)), Long.toString(minVersion),
        Integer.toString(jitter(floorTtlSec))));
    redisOperation("snapshot_publish", () ->
        redis.convertAndSend(INVALIDATION_CHANNEL, id + ":" + minVersion));
  }

  public void onRemoteInvalidation(String message) {
    if (!enabled) return;
    if ("questions".equals(message)) {
      evictLocalQuestions();
    } else {
      int separator = message.lastIndexOf(':');
      if (separator <= 0) return;
      try {
        long minVersion = Long.parseLong(message.substring(separator + 1));
        if (minVersion < -1) return;
        evictLocalSession(message.substring(0, separator), minVersion);
      } catch (NumberFormatException e) {
        return;
      }
    }
    metrics.cacheInvalidation("remote");
  }

  private void evictLocalSession(String id, long minVersion) {
    synchronized (sessionLock(id)) {
      if (minVersion >= 0) sessionMinVersion.asMap().merge(id, minVersion, Math::max);
      SessionEntry old = sessionCache.getIfPresent(id);
      if (old != null && (minVersion < 0 || old.version() < minVersion)) sessionCache.invalidate(id);
      sessionNegativeCache.asMap().keySet().removeIf(key -> key.id().equals(id));
    }
  }

  private Object sessionLock(String id) {
    return sessionLocks[Math.floorMod(id.hashCode(), sessionLocks.length)];
  }

  private static String snapshotKey(String id) {
    return "blind:snap:{" + id + "}";
  }

  private static ResponseStatusException missingSession() {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "资源不存在");
  }

  private void recordAccess(String name, String layer, Object value, boolean negative) {
    metrics.cacheAccess(name, layer, value == null ? "miss" : negative ? "negative_hit" : "hit");
  }

  private void writeValue(String key, String value, int ttlSec) {
    if (!redisEnabled) return;
    redisOperation("value_write", () -> {
      redis.opsForValue().set(key, value, Duration.ofSeconds(jitter(ttlSec)));
      return null;
    });
  }

  private static int jitter(int baseSec) {
    return baseSec + ThreadLocalRandom.current().nextInt(Math.max(1, baseSec / 5));
  }

  private <T> T redisOperation(String operation, Supplier<T> action) {
    try {
      return action.get();
    } catch (RuntimeException e) {
      log.warn("read_cache_redis_failed operation={} type={}", operation, e.getClass().getSimpleName());
      return null;
    }
  }
}
