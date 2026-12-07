package app.crm.mt5sim;

import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * 示例网关（只在测试里）：演示 crm 的 MT 网关对模拟器 / 真实 MT5 必须做的几件事，D 阶段写正式网关时照这个思路：
 * 1. 余额操作把 crm 单号写进备注（"CRM#单号"），重试或收到重复回调前先按备注查 deal，查到就不再调用，防止重复入账；
 * 2. 调用超时 = 状态不明：先查，查不到也不立刻当失败（可能还在路上），交给后续对账；
 * 3. 返佣按时间段拉 deal（MT5 服务器时间），只算平仓 deal（Entry = 1）。
 */
final class ExampleGateway {
  static final String PREFIX = "CRM#";
  private final SimClient c;
  private final long timeoutMs;

  ExampleGateway(SimClient c, long timeoutMs) {
    this.c = c;
    this.timeoutMs = timeoutMs;
  }

  /** 入金 / 出金。返回 MT5 deal 号；状态不明时返回 -1（交对账）。 */
  long balance(long login, double amount, String crmOrderNo) throws Exception {
    String comment = PREFIX + crmOrderNo;
    Long existing = findByComment(login, comment);
    if (existing != null) return existing; // 重复回调 / 重试：已经做过
    try {
      JsonNode r = c.apiT("/api/trade/balance", timeoutMs, "login", login, "type", 2, "balance", amount, "comment", comment,
          "check_margin", 1);
      if (!SimClient.done(r)) throw new IllegalStateException(r.path("retcode").asString());
      return r.path("answer").path("ticket").asLong();
    } catch (HttpTimeoutException e) {
      Long after = findByComment(login, comment);
      return after == null ? -1 : after;
    }
  }

  Long findByComment(long login, String comment) throws Exception {
    long now = c.api("/api/time/server").path("answer").path("Time").asLong();
    for (JsonNode d : deals(login, now - 30L * 86400, now + 60)) {
      if (comment.equals(d.path("Comment").asString())) return d.path("Deal").asLong();
    }
    return null;
  }

  List<JsonNode> deals(Long login, long from, long to) throws Exception {
    List<JsonNode> out = new ArrayList<>();
    int offset = 0;
    while (true) {
      JsonNode r = login == null
          ? c.api("/api/deal/get_page", "from", from, "to", to, "offset", offset, "total", 100)
          : c.api("/api/deal/get_page", "login", login, "from", from, "to", to, "offset", offset, "total", 100);
      if (!SimClient.done(r)) throw new IllegalStateException(r.path("retcode").asString());
      JsonNode page = r.path("answer");
      page.forEach(out::add);
      if (page.size() < 100) return out;
      offset += 100;
    }
  }

  /** 返佣示例：每手固定 perLot 美元，只算平仓 deal。 */
  double rebate(long login, long from, long to, double perLot) throws Exception {
    double lots = 0;
    for (JsonNode d : deals(login, from, to)) {
      int action = d.path("Action").asInt();
      if ((action == 0 || action == 1) && d.path("Entry").asInt() == 1) lots += d.path("Volume").asLong() / 10000.0;
    }
    return Math.round(lots * perLot * 100) / 100.0;
  }
}
