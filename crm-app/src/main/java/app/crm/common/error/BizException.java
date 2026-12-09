package app.crm.common.error;

import java.util.Map;

/**
 * 业务错误：HTTP 状态 + 错误码 + 给人看的固定文案（照 Trading 的统一错误处理，技术方案 11.9 第 4 条：不回显输入）。
 * {@code extra} 放给前端用的少量字段（例如剩余分钟数、Retry-After 秒数），不能放用户输入的原值。
 */
public class BizException extends RuntimeException {
  private final int status;
  private final String code;
  private final transient Map<String, Object> extra;

  public BizException(int status, String code, String message) {
    this(status, code, message, Map.of());
  }

  public BizException(int status, String code, String message, Map<String, Object> extra) {
    super(message, null, false, false);
    this.status = status;
    this.code = code;
    this.extra = extra == null ? Map.of() : Map.copyOf(extra);
  }

  public int status() {
    return status;
  }

  public String code() {
    return code;
  }

  public Map<String, Object> extra() {
    return extra;
  }
}
