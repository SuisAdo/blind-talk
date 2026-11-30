package dev.blindtalk;

import java.nio.charset.StandardCharsets;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * Redis 跨实例进度订阅的装配入口，仅在启用 Redis 时生效。
 * 收到会话变化通知后交给 Events 读取并推送快照；通知本身不保存训练结果。
 */
@Configuration
@ConditionalOnProperty(name = "blind.redis-enabled", havingValue = "true")
public class RedisFeatures {
  @Bean
  RedisMessageListenerContainer eventListener(RedisConnectionFactory factory, Events events) {
    var container = new RedisMessageListenerContainer();
    container.setConnectionFactory(factory);
    container.addMessageListener(
        (message, pattern) ->
            events.broadcast(new String(message.getBody(), StandardCharsets.UTF_8)),
        new ChannelTopic("blind-events"));
    return container;
  }
}
