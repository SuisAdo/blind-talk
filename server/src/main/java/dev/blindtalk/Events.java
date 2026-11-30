package dev.blindtalk;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 训练进度的 SSE 通知服务，将已保存的会话快照送到当前用户页面。
 * 接收 Worker 的变化事件，可经 Redis 通知其他实例；通知丢失或连接中断后仍从数据库快照恢复。
 */
@Service
public class Events {
  private record Subscriber(
      String authorization, String user, String session, SseEmitter emitter) {}

  private final ConcurrentHashMap<String, Subscriber> subscribers = new ConcurrentHashMap<>();
  private final Training training;
  private final Auth auth;
  private final StringRedisTemplate redis;
  private final boolean enabled;
  private final ThreadPoolExecutor notifications = new ThreadPoolExecutor(
      1, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64),
      Thread.ofPlatform().name("blind-snapshot-", 0).factory(),
      new ThreadPoolExecutor.DiscardPolicy());

  public Events(
      Training training,
      Auth auth,
      StringRedisTemplate redis,
      @Value("${blind.redis-enabled:false}") boolean enabled) {
    this.training = training;
    this.auth = auth;
    this.redis = redis;
    this.enabled = enabled;
  }

  public SseEmitter subscribe(String authorization, String user, String session) {
    training.owned("training_session", session, user);
    String id = Support.id();
    var emitter = new SseEmitter(120000L);
    var subscriber = new Subscriber(authorization, user, session, emitter);
    subscribers.put(id, subscriber);
    emitter.onCompletion(() -> subscribers.remove(id));
    emitter.onTimeout(() -> {
      subscribers.remove(id);
      emitter.complete();
    });
    emitter.onError(error -> subscribers.remove(id));
    notifications.execute(() -> send(id, subscriber));
    return emitter;
  }

  @EventListener
  public void changed(Worker.Changed event) {
    broadcast(event.sessionId());
    if (enabled) {
      try {
        redis.convertAndSend("blind-events", event.sessionId());
      } catch (RuntimeException ignored) {
        /* Snapshot refresh is the fallback. */
      }
    }
  }

  public void broadcast(String session) {
    subscribers.forEach((id, subscriber) -> {
      if (subscriber.session().equals(session))
        notifications.execute(() -> send(id, subscriber));
    });
  }

  @Scheduled(fixedDelay = 5000)
  public void refresh() {
    subscribers.forEach((id, subscriber) ->
        notifications.execute(() -> send(id, subscriber)));
  }

  private void send(String id, Subscriber subscriber) {
    try {
      auth.user(subscriber.authorization());
      synchronized (subscriber) {
        subscriber
            .emitter()
            .send(
                SseEmitter.event()
                    .name("snapshot")
                    .data(training.session(subscriber.user(), subscriber.session())));
      }
    } catch (Exception e) {
      subscribers.remove(id);
      subscriber.emitter().complete();
    }
  }

  @PreDestroy
  public void close() {
    notifications.shutdownNow();
    subscribers.forEach((id, subscriber) -> subscriber.emitter().complete());
    subscribers.clear();
  }
}
