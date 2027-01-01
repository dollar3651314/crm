package app.crm.common.error;

import app.crm.common.monitor.MonitorCounts;
import app.crm.common.trace.TraceIdFilter;
import app.crm.common.web.ClientIp;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.TypeMismatchException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 统一错误处理（技术方案 11.9 第 4 条，照 Trading 的 GlobalExceptionHandler）：返回 {@code {code, message, traceId, ...extra}}，不回显输入；
 * 429 带 {@code Retry-After}。未处理的异常只回"服务暂时不可用"，日志里只记异常类型和追踪号（不记异常信息：可能带 SQL 和参数值）。
 */
@RestControllerAdvice
public class ApiExceptionHandler {
  private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);
  /** 记进限流计数的 429：验证码、登录被限流（门户 TOO_FREQUENT、后台 RATE_LIMITED）；查询排队 BUSY、出金限流不算（13.7"被拦的验证码、登录请求"） */
  static final java.util.Set<String> RATE_LIMIT_CODES = java.util.Set.of("TOO_FREQUENT", "RATE_LIMITED");

  private final MonitorCounts counts;

  /** 单元测试用：不记限流计数 */
  public ApiExceptionHandler() {
    this(null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public ApiExceptionHandler(MonitorCounts counts) {
    this.counts = counts;
  }

  @ExceptionHandler(BizException.class)
  public ResponseEntity<Map<String, Object>> biz(BizException e, jakarta.servlet.http.HttpServletRequest req) {
    if (e.status() == 429 && counts != null && RATE_LIMIT_CODES.contains(e.code())) countRateLimited(req);
    return biz(e);
  }

  /**
   * 13.7 限流 429（B6-7）：这一小时全站合计、按 IP、按网段（IPv4 /24、IPv6 /48）各记一次，运行监控按 ≥ 200 / ≥ 50 判。
   * 只在内存里加（{@link MonitorCounts#hitLater}），不在请求线程上等数据库（#113 审查 🟡4）；每分钟写进库一次。
   * 按 IP 的键经 {@link MonitorCounts#hitLaterUnder} 记：同一网段这一小时最多 16 个不同的 IP / 64 键，超了只记网段（#113 复审 🟡A）。
   */
  private void countRateLimited(jakarta.servlet.http.HttpServletRequest req) {
    counts.hitLater(MonitorCounts.RL429);
    if (req == null) return;
    String ip = ClientIp.of(req);
    if (ip == null || ip.isBlank()) return;
    // #113 复审 🟡A：同一网段下不同 IP / 64 的键有上限（超了只记网段），换 /64 撑不大内存和 monitor_count
    counts.hitLaterUnder(MonitorCounts.RL429_NET + ClientIp.wideKey(ip), MonitorCounts.RL429_IP + ClientIp.rateKey(ip));
  }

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
    // 请求体里字段自己的校验（例如金额写法 Amounts.Strict）抛的业务错误：照业务错误回（crm-accept-fix#1），别的仍是"请求格式不对"
    for (Throwable t = e.getCause(); t != null && t != t.getCause(); t = t.getCause()) {
      if (t instanceof BizException b) return biz(b);
    }
    return ResponseEntity.badRequest().body(Map.of("code", "BAD_REQUEST", "message", "请求格式不对"));
  }

  /**
   * 参数类型不对（size=abc、数字超过 Long 上限……）：Spring 转换失败抛 {@link TypeMismatchException}，原来落到兜底回 500
   * （PR #18 测试审查 🟡5）。回 400 BAD_PARAM，只说是哪个参数，不回显输入的值。
   */
  @ExceptionHandler(TypeMismatchException.class)
  public ResponseEntity<Map<String, Object>> badParam(TypeMismatchException e) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("code", "BAD_PARAM");
    String name = e instanceof MethodArgumentTypeMismatchException m ? m.getName() : e.getPropertyName();
    body.put("message", name == null ? "参数格式不对" : "参数 " + name + " 格式不对");
    body.put("traceId", MDC.get(TraceIdFilter.MDC_KEY));
    return ResponseEntity.badRequest().body(body);
  }

  /**
   * 数据库死锁（MySQL 1213）、等锁超时（1205）：事务已整个回滚，什么都没改；回 409"状态刚被改过，请刷新"，不回 500（PR #12 测试审查 🟡1）。
   * 已知的锁顺序问题要在代码里改掉（员工禁用 / 改角色先锁在职超管再锁目标），这里只兜底；日志记 WARN 方便发现新的锁顺序问题。
   */
  @ExceptionHandler(PessimisticLockingFailureException.class)
  public ResponseEntity<Map<String, Object>> lockFailed(PessimisticLockingFailureException e) {
    String trace = MDC.get(TraceIdFilter.MDC_KEY);
    log.warn("数据库死锁或等锁超时，已回滚：{}（追踪号 {}）", e.getClass().getName(), trace);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("code", "STATE_CHANGED");
    body.put("message", "状态刚被改过，请刷新");
    body.put("traceId", trace);
    return ResponseEntity.status(409).body(body);
  }

  /**
   * 上传超过 {@code spring.servlet.multipart.max-file-size}（10 MB）/ {@code max-request-size}：Tomcat 解析 multipart 时就拒，还没进控制器。
   * 回 413 + 和控制器同一句话（第 2 轮 🟡3：以前经 Nginx 回 HTML、不经 Nginx 回通用的 HTTP_413）。
   */
  @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
  public ResponseEntity<Map<String, Object>> tooLarge(org.springframework.web.multipart.MaxUploadSizeExceededException e) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("code", "DOC_TOO_LARGE");
    body.put("message", "单个文件不能超过 10 MB，一次提交合计不能超过 45 MB");
    body.put("traceId", MDC.get(TraceIdFilter.MDC_KEY));
    return ResponseEntity.status(413).body(body);
  }

  /**
   * 证件上传太慢、太久（PR #29 第 2 轮 🟡2，{@code app.crm.kyc.web.SlowUploadValve}）：Tomcat 读请求体时已回 408 并关连接，
   * 这里只是不让它落到兜底、按 500 记 ERROR 日志；别的 multipart 解析失败照旧走兜底（和以前一样）。
   */
  @ExceptionHandler(org.springframework.web.multipart.MultipartException.class)
  public ResponseEntity<Map<String, Object>> badMultipart(org.springframework.web.multipart.MultipartException e) {
    String trace = MDC.get(TraceIdFilter.MDC_KEY);
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof java.net.SocketTimeoutException) {
        log.info("证件上传太慢被断开：{}（追踪号 {}）", t.getMessage(), trace);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "UPLOAD_TOO_SLOW");
        body.put("message", "上传太慢或太久，请换个网络或压缩照片后重试");
        body.put("traceId", trace);
        return ResponseEntity.status(408).body(body);
      }
    }
    return other(e);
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
