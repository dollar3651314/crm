package app.crm.gateway;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * crm-app 调网关的内部接口（技术方案 1.3、1.4、4.1）：只在 Docker 内网，带服务令牌，命令白名单。
 *
 * <p>令牌：{@code GATEWAY_SERVICE_TOKEN}（只写变量名）。没配或不对一律 401；生产没配时网关拒绝服务
 * （宁可挡住，也不做没有门的内网接口）。日志只记命令名和结果，<b>不记参数</b>——参数里有密码、初始密码。
 */
@RestController
public class GatewayController {
  private final Mt5Client client;
  private final DealFinder deals;
  private final String token;

  GatewayController(Mt5Client client, DealFinder deals, @Value("${mt-gateway.service-token:${GATEWAY_SERVICE_TOKEN:}}") String token) {
    this.client = client;
    this.deals = deals;
    this.token = token == null ? "" : token.strip();
  }

  /** 不带来源头的调用（单元测试用；等同请求里没有 X-Crm-Origin） */
  public Map<String, Object> call(String given, Map<String, Object> body) {
    return call(given, null, body);
  }

  /** 一条命令：body {"command":"trade/balance","params":{...}}。返回判定、retcode、answer。 */
  @PostMapping("/internal/mt5/call")
  @SuppressWarnings("unchecked")
  public Map<String, Object> call(@RequestHeader(value = "X-Gateway-Token", required = false) String given,
      @RequestHeader(value = Mt5Client.ORIGIN_HEADER, required = false) String origin, @RequestBody(required = false) Map<String, Object> body) {
    checkToken(given);
    Object cmd = body == null ? null : body.get("command");
    String command = cmd == null ? "" : String.valueOf(cmd);
    if (!command.contains("/")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "命令名不对");
    Object raw = body.get("params");
    Map<String, Object> params = raw instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    Mt5Client.Result r;
    try {
      // 来源标记（#94 审查第 1 条）：crm-app 定时任务发起的带 X-Crm-Origin: job，只认这一个值，原样转给 MT5（模拟器据此分开计推断标记）
      r = client.execute(command, params, Mt5Client.JOB_ORIGIN.equals(origin) ? Mt5Client.JOB_ORIGIN : null);
    } catch (IllegalArgumentException e) {
      // 不在白名单：400，不回显白名单内容
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "命令不在白名单里");
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("outcome", r.outcome().name());
    m.put("retcode", r.retcode());
    m.put("answer", r.answer());
    m.put("simulator", r.simulator());
    m.put("inferred", r.inferred());
    return m;
  }

  /** 网关状态：crm-app 的开户、划转按钮据此显示"暂停中"（R-03-03）。 */
  @GetMapping("/internal/status")
  public Map<String, Object> status(@RequestHeader(value = "X-Gateway-Token", required = false) String given) {
    checkToken(given);
    return Map.of("connected", client.sessionReady(), "lastHandshake", client.lastHandshake() == null ? "" : client.lastHandshake());
  }

  /**
   * 按单号去 MT5 找：body {login, remark, from, to}。<b>from / to 是 MT5 服务器时间秒数</b>（"服务器墙上时间当 UTC 数出来的秒数"），
   * 原样交给 {@code deal/get_page}（mt5-sim {@code WebApiController.dealPage}：from / to 是服务器时间秒、两头都含）。
   * 网关不做时区换算；crm-app 用 {@code MtGatewayClient.findBalanceDeals} 把 UTC 时刻按技术方案 10.3 换好再传（以前这里写"UTC 秒"，是错的）。
   */
  @PostMapping("/internal/deals/find")
  public Map<String, Object> find(@RequestHeader(value = "X-Gateway-Token", required = false) String given,
      @RequestBody Map<String, Object> body) {
    checkToken(given);
    long login = num(body.get("login"), "login");
    String remark = body.get("remark") == null ? "" : String.valueOf(body.get("remark"));
    long from = num(body.get("from"), "from");
    long to = num(body.get("to"), "to");
    if (from > to) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "时间段反了");
    List<DealFinder.Found> found;
    try {
      found = deals.byRemark(login, remark, from, to);
    } catch (IllegalStateException e) {
      // 查询本身失败：不是"没找到"，让 crm-app 下一轮再查
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage());
    }
    return Map.of("found", found.stream().map(f -> Map.of("ticket", f.ticket(), "comment", f.comment(), "profit", f.profit(),
        "action", f.action(), "time", f.time())).toList());
  }

  private void checkToken(String given) {
    if (token.isEmpty()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "网关没有配服务令牌");
    if (given == null || !java.security.MessageDigest.isEqual(token.getBytes(java.nio.charset.StandardCharsets.UTF_8),
        given.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "服务令牌不对");
    }
  }

  private static long num(Object v, String name) {
    if (v instanceof Number n) return n.longValue();
    try {
      return Long.parseLong(String.valueOf(v));
    } catch (RuntimeException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name + " 不是数字");
    }
  }
}
