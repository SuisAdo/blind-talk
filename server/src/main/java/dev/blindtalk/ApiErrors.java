package dev.blindtalk;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.server.ResponseStatusException;

/**
 * HTTP 异常的统一出口，将业务冲突、参数错误和上传失败转换为页面可读的响应。
 * 已断开的 SSE 连接单独处理，避免把通知断开误当成一次新的业务失败。
 */
@RestControllerAdvice
public class ApiErrors {
  @ExceptionHandler(org.springframework.web.context.request.async.AsyncRequestNotUsableException.class)
  public void disconnected(org.springframework.web.context.request.async.AsyncRequestNotUsableException e) {
    // The SSE response has already disconnected; writing JSON would fail again.
    org.slf4j.LoggerFactory.getLogger(ApiErrors.class).debug("stream_disconnected");
  }
  @ExceptionHandler(ResponseStatusException.class)
  public ResponseEntity<?> status(ResponseStatusException e) {
    return ResponseEntity.status(e.getStatusCode())
        .body(Map.of("message", e.getReason() == null ? "请求失败" : e.getReason()));
  }

  @ExceptionHandler({MethodArgumentNotValidException.class, IllegalArgumentException.class,
      org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
      org.springframework.http.converter.HttpMessageNotReadableException.class})
  public ResponseEntity<?> invalid(Exception e) {
    return ResponseEntity.badRequest().body(Map.of("message", "输入无效，请检查字段与日期格式"));
  }

  @ExceptionHandler(MaxUploadSizeExceededException.class)
  public ResponseEntity<?> large(Exception e) {
    return ResponseEntity.status(413).body(Map.of("message", "音频超过 20MB"));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> unexpected(Exception e) {
    org.slf4j.LoggerFactory.getLogger(ApiErrors.class)
        .error("request_failed type={}", e.getClass().getSimpleName());
    return ResponseEntity.internalServerError().body(Map.of("message", "处理失败，请稍后重试并检查服务配置"));
  }
}
