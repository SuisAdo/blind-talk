package dev.blindtalk;

import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** 在 Redis 中原子补充和扣减入口单桶或上游双桶，并计算最早重试时间。 */
final class RedisTokenBucket {
  private static final DefaultRedisScript<Long> LIMIT = new DefaultRedisScript<>("""
      local now = tonumber(ARGV[#ARGV - 1])
      local ttl = tonumber(ARGV[#ARGV])
      -- RPM 为整数，用 1/60000 令牌为计量单位，避免补充量的浮点舍入影响毫秒边界。
      local units = 60000
      local remaining, timestamps = {}, {}
      local waitMs = 0
      for i = 1, #KEYS do
        local cap = tonumber(ARGV[2 * i - 1]) * units
        local refill = math.floor(tonumber(ARGV[2 * i]) * units + 0.5)
        local saved = redis.call('HMGET', KEYS[i], 'tokens', 'ts')
        local tokens = saved[1] and math.floor(tonumber(saved[1]) * units + 0.5) or cap
        local ts = tonumber(saved[2]) or now
        local elapsed = math.min(units, math.max(0, now - ts))
        tokens = math.min(cap, tokens + elapsed * refill)
        if cap < units then
          waitMs = math.max(waitMs, units)
        elseif tokens < units then
          waitMs = math.max(waitMs, math.max(0, ts - now) + math.ceil((units - tokens) / refill))
        end
        remaining[i] = tokens - units
        timestamps[i] = math.max(ts, now)
      end
      if waitMs > 0 then return waitMs end
      for i = 1, #KEYS do
        redis.call('HSET', KEYS[i], 'tokens', string.format('%.17g', remaining[i] / units),
            'ts', string.format('%.0f', timestamps[i]))
        redis.call('EXPIRE', KEYS[i], ttl)
      end
      return 0
      """, Long.class);

  private RedisTokenBucket() {}

  static long waitMs(StringRedisTemplate redis, long now, List<String> keys, int... rates) {
    String[] args = new String[2 * rates.length + 2];
    for (int i = 0; i < rates.length; i++) {
      args[2 * i] = Integer.toString(rates[i]);
      args[2 * i + 1] = Double.toString(rates[i] / 60000.0);
    }
    args[args.length - 2] = Long.toString(now);
    args[args.length - 1] = "120";
    Long wait = redis.execute(LIMIT, keys, (Object[]) args);
    if (wait == null || wait < 0) throw new IllegalStateException("限流脚本未返回有效结果");
    return wait;
  }
}
