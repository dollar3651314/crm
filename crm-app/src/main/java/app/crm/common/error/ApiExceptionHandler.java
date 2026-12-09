package app.crm.common.error;

import app.crm.common.trace.TraceIdFilter;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 统一错误处理（技术方案 11.9 第 4 条，照 Trading 的 GlobalExceptionHandler）：返回 {@code {code, message, traceId, ...extra}}，不回显输入；
 * 429 带 {@code Retry-After}。未处理的异常只回"服务暂时不可用"，日志里只记异常类型和追踪号（不记异常信息：可能带 SQL 和参数值）。
 */
@RestControllerAdvice
public class ApiExceptionHandler {
  private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

  @ExceptionHandler(BizException.class)
  public ResponseEntity<Map<String, Object>> biz(BizException e) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("code", e.code());
    body.put("message", e.getMessage());
    body.putAll(e.extra());
    body.put("traceId", MDC.get(TraceIdFilter.MDC_KEY));
    var b = ResponseEntity.status(e.status());
    Object retry = e.extra().get("retryAfterSeconds");
    if (retry != null) b = b.header("Retry-After", String.valueOf(retry));
    return b.body(body);
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException e) {
    return ResponseEntity.badRequest().body(Map.of("code", "BAD_REQUEST", "message", "请求格式不对"));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Map<String, Object>> other(Exception e) {
    String trace = MDC.get(TraceIdFilter.MDC_KEY);
    if (e instanceof ErrorResponse er) {
      // Spring 自己的 4xx（路径不存在、方法不对、缺参数……）：照它的状态码回，不当成 500
      int st = er.getStatusCode().value();
      return ResponseEntity.status(st).body(Map.of("code", "HTTP_" + st, "message", st == 404 ? "没有这个接口" : "请求不对"));
    }
    log.error("未处理的异常：{}（追踪号 {}）", e.getClass().getName(), trace);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("code", "INTERNAL");
    body.put("message", "服务暂时不可用");
    body.put("traceId", trace);
    return ResponseEntity.status(500).body(body);
  }
}
