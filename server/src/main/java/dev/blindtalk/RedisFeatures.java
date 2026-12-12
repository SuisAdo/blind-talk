package dev.blindtalk;

import java.nio.charset.StandardCharsets;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * 装配 Redis 跨实例订阅，将进度消息交给 Events，将提交后的缓存失效交给 ReadCache。
 */
@Configuration
@ConditionalOnProperty(name = "blind.redis-enabled", havingValue = "true")
public class RedisFeatures {
  @Bean
  RedisMessageListenerContainer eventListener(RedisConnectionFactory factory, Events events, ReadCache readCache) {
    var container = new RedisMessageListenerContainer();
    container.setConnectionFactory(factory);
    container.addMessageListener(
        (message, pattern) ->
            events.broadcast(new String(message.getBody(), StandardCharsets.UTF_8)),
        new ChannelTopic("blind-events"));
    container.addMessageListener(
        (message, pattern) ->
            readCache.onRemoteInvalidation(new String(message.getBody(), StandardCharsets.UTF_8)),
        new ChannelTopic(ReadCache.INVALIDATION_CHANNEL));
    return container;
  }
}
