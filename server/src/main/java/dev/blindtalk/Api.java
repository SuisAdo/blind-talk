package dev.blindtalk;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.InputStreamResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 用户侧 HTTP 入口，接收登录、训练、录音、反馈和进度订阅请求。
 * 校验身份与参数后交给对应业务服务；回答受理后的后台处理从 Worker 继续。
 */
@RestController
@RequestMapping("/api")
public class Api {
  public record Credentials(@NotBlank String username, @NotBlank String password) {}

  public record Create(@NotBlank String questionId, String reviewId) {}

  public record Answer(
      @NotBlank String requestId,
      @Min(0) long version,
      @Size(max = 12000) String text,
      String audioId) {}

  public record Schedule(@NotNull LocalDate date) {}

  private final Auth auth;
  private final Training training;
  private final Catalog catalog;
  private final AudioStorage storage;
  private final Events events;
  private final Providers providers;
  private final Feedback feedback;
  private final StringRedisTemplate redis;
  private final boolean redisEnabled;
  private static final DefaultRedisScript<Long> LIMIT =
      new DefaultRedisScript<>(
          "local n=redis.call('INCR',KEYS[1]); if n==1 then redis.call('EXPIRE',KEYS[1],60) end;"
              + " return n",
          Long.class);

  public Api(
      Auth auth,
      Training training,
      Catalog catalog,
      AudioStorage storage,
      Events events,
      Providers providers,
      Feedback feedback,
      StringRedisTemplate redis,
      @Value("${blind.redis-enabled:false}") boolean enabled) {
    this.auth = auth;
    this.training = training;
    this.catalog = catalog;
    this.storage = storage;
    this.events = events;
    this.providers = providers;
    this.feedback = feedback;
    this.redis = redis;
    this.redisEnabled = enabled;
  }

  @PostMapping("/auth/register")
  public Object register(@Valid @RequestBody Credentials input) {
    return auth.register(input.username(), input.password());
  }

  @PostMapping("/auth/login")
  public Object login(@Valid @RequestBody Credentials input) {
    return auth.login(input.username(), input.password());
  }

  @GetMapping("/config")
  public Object config() {
    return Map.of("demo", providers.demo(), "maxAudioMinutes", 5);
  }

  @GetMapping("/questions")
  public Object questions(@RequestHeader(value = "Authorization", required = false) String token) {
    auth.user(token);
    if (redisEnabled)
      try {
        String cached = redis.opsForValue().get("blind:questions:v1");
        if (cached != null) return Support.read(cached, List.class);
        var result = catalog.list();
        redis
            .opsForValue()
            .set("blind:questions:v1", Support.json(result), java.time.Duration.ofMinutes(5));
        return result;
      } catch (RuntimeException ignored) {
        /* MySQL remains authoritative. */
      }
    return catalog.list();
  }

  @PostMapping("/sessions")
  public Object create(
      @RequestHeader(value = "Authorization", required = false) String token,
      @Valid @RequestBody Create input) {
    return training.create(auth.user(token), input.questionId(), input.reviewId());
  }

  @GetMapping("/sessions")
  public Object sessions(@RequestHeader(value = "Authorization", required = false) String token) {
    return training.sessions(auth.user(token));
  }

  @GetMapping("/sessions/{id}")
  public Object session(
      @RequestHeader(value = "Authorization", required = false) String token,
      @PathVariable String id) {
    return training.session(auth.user(token), id);
  }

  @PostMapping("/sessions/{id}/turns/{turn}/answers")
  public ResponseEntity<?> answer(
      @RequestHeader(value = "Authorization", required = false) String token,
      @PathVariable String id,
      @PathVariable String turn,
      @Valid @RequestBody Answer input) {
    String user = auth.user(token);
    limit(user);
    return ResponseEntity.accepted()
        .body(
            training.submit(
                user, id, turn, input.requestId(), input.version(), input.text(), input.audioId()));
  }

  @PostMapping("/sessions/{id}/turns/{turn}/feedback")
  public ResponseEntity<?> feedback(
      @RequestHeader(value="Authorization",required=false) String token,
      @PathVariable String id, @PathVariable String turn, @Valid @RequestBody Feedback.Input input) {
    String user=auth.user(token); limit(user);
    var result=feedback.submit(user,id,turn,input);
    return ResponseEntity.status(result.created()?HttpStatus.CREATED:HttpStatus.OK).body(result.feedback());
  }

  @GetMapping("/feedback")
  public Object feedbacks(@RequestHeader(value="Authorization",required=false) String token,
      @RequestParam(required=false) String sessionId, @RequestParam(required=false) String turnId,
      @RequestParam(required=false) String cursor, @RequestParam(defaultValue="20") int limit) {
    return feedback.list(auth.user(token),sessionId,turnId,cursor,limit);
  }

  @GetMapping("/feedback/{id}")
  public Object feedbackDetail(@RequestHeader(value="Authorization",required=false) String token,@PathVariable String id) {
    return feedback.detail(auth.user(token),id);
  }

  @PatchMapping("/feedback/{id}/evaluation-permission")
  public Object feedbackPermission(@RequestHeader(value="Authorization",required=false) String token,
      @PathVariable String id,@Valid @RequestBody Feedback.Permission input) {
    String user=auth.user(token);limit(user);return feedback.permission(user,id,input);
  }

  @GetMapping("/jobs/failed")
  public Object failedJobs(
      @RequestHeader(value = "Authorization", required = false) String token) {
    return training.failedJobs(auth.user(token));
  }

  @GetMapping("/jobs/{id}/calls")
  public Object calls(@RequestHeader(value="Authorization",required=false) String token,@PathVariable String id) { return training.calls(auth.user(token),id); }

  @GetMapping("/jobs/{id}")
  public Object job(
      @RequestHeader(value = "Authorization", required = false) String token,
      @PathVariable String id) {
    return training.publicJob(auth.user(token), id);
  }

  @PostMapping("/jobs/{id}/retry")
  public Object retry(
      @RequestHeader(value = "Authorization", required = false) String token,
      @PathVariable String id) {
    String user = auth.user(token);
    limit(user);
    return training.retry(user, id);
  }

  @GetMapping(value = "/sessions/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public SseEmitter stream(
      @RequestHeader(value = "Authorization", required = false) String token,
      @PathVariable String id) {
    return events.subscribe(token, auth.user(token), id);
  }

  @GetMapping("/reviews/due")
  public Object due(@RequestHeader(value = "Authorization", required = false) String token) {
    return training.reviews(auth.user(token), true);
  }

  @GetMapping("/reviews")
  public Object reviews(@RequestHeader(value = "Authorization", required = false) String token) {
    return training.reviews(auth.user(token), false);
  }

  @PatchMapping("/reviews/{id}")
  public Object schedule(
      @RequestHeader(value = "Authorization", required = false) String token,
      @PathVariable String id,
      @Valid @RequestBody Schedule input) {
    training.reschedule(auth.user(token), id, input.date());
    return Map.of("updated", true);
  }

  @PostMapping("/audio")
  public Object upload(
      @RequestHeader(value = "Authorization", required = false) String token,
      @RequestParam MultipartFile file, @RequestParam(required=false) String requestId)
      throws Exception {
    String user = auth.user(token);
    limit(user);
    return storage.upload(user, file, requestId==null?Support.id():requestId);
  }

  @GetMapping("/audio/{id}")
  public ResponseEntity<InputStreamResource> audio(
      @RequestHeader(value = "Authorization", required = false) String token,
      @PathVariable String id)
      throws Exception {
    String user = auth.user(token);
    var metadata = training.owned("audio_file", id, user);
    return ResponseEntity.ok()
        .header("Cache-Control", "no-store")
        .contentType(MediaType.parseMediaType((String) metadata.get("content_type")))
        .body(new InputStreamResource(storage.open(user, id)));
  }

  private void limit(String user) {
    if (!redisEnabled) return;
    Long count;
    try {
      count = redis.execute(LIMIT, List.of("blind:rate:" + user));
    } catch (RuntimeException e) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "限流服务暂不可用，请稍后重试");
    }
    if (count != null && count > 30)
      throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "请求过于频繁，请稍后重试");
  }
}
