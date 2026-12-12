package app.crm.mtsync.api;

import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * crm-app → mt-gateway 的调用结果（技术方案 4.1）。网关已经判好结果，这里只透传，crm-app 不做第二套判定、不重试资金类。
 *
 * <ul>
 *   <li>{@code DONE}：MT5 retcode 0，确定执行成功；</li>
 *   <li>{@code REFUSED}：3 / 13 / 10019，确定没执行，可以作废单据；</li>
 *   <li>{@code FAILED}：查询类失败，下一轮可再查；</li>
 *   <li>{@code UNKNOWN}：超时 / 非 0 非白名单，资金类只查不发，禁止重放。</li>
 * </ul>
 */
public record GatewayResult(String outcome, String retcode, JsonNode answer, boolean simulator, boolean inferred) {
  public boolean done() {
    return "DONE".equals(outcome);
  }

  public boolean refused() {
    return "REFUSED".equals(outcome);
  }

  public boolean unknown() {
    return "UNKNOWN".equals(outcome);
  }
}
