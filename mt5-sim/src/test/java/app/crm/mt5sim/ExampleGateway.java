package app.crm.mt5sim;

import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;

/**
 * 示例网关（只在测试里）：演示 crm 的 MT 网关对模拟器 / 真实 MT5 必须做的几件事，D 阶段写正式网关时照这个思路
 * （正式版的"单号状态"要落库：crm 单号唯一约束 + 状态字段，这里用内存 map 代替）：
 * 1. 每个 crm 单号一条状态：处理中 / 状态不明 / 完成。认领单号是原子的（putIfAbsent），同一单号同时只有一个调用能发出去；
 * 2. 余额操作把 crm 单号写进备注（"CRM#单号"），发之前先按备注查 deal（防进程重启后丢了状态）；
 * 3. 调用超时或 HTTP 层出错 = 状态不明：先按备注查，查到算完成；查不到就停在"状态不明"，**之后再调也不会发给 MT5**，
 *    只能 confirm() 再查，或人工确认没入账后 resolveNotApplied() 放行；
 * 4. MT5 明确返回错误（retcode 不是 0 Done）= 没做，释放单号，可以重试；
 * 5. 同一单号金额不同 → 报金额不一致，不静默返回旧 deal；
 * 6. 返佣按时间段拉 deal（MT5 服务器时间），只算平仓 deal（Entry = 1）。
 */
final class ExampleGateway {
  static final String PREFIX = "CRM#";

  enum State { PROCESSING, UNKNOWN, DONE }

  static final class Order {
    final double amount;
    volatile State state = State.PROCESSING;
    volatile long ticket = -1;

    Order(double amount) {
      this.amount = amount;
    }
  }

  static final class InProgressException extends IllegalStateException {
    InProgressException(String no) {
      super("单号 " + no + " 正在处理，不能同时再发");
    }
  }

  static final class AmountMismatchException extends IllegalStateException {
    AmountMismatchException(String no, double had, double now) {
      super("单号 " + no + " 金额不一致：之前 " + had + "，这次 " + now);
    }
  }

  private final SimClient c;
  private final long timeoutMs;
  private final ConcurrentHashMap<String, Order> orders = new ConcurrentHashMap<>();
  private final AtomicInteger mt5Calls = new AtomicInteger();
  private final AtomicInteger timeouts = new AtomicInteger();

  ExampleGateway(SimClient c, long timeoutMs) {
    this.c = c;
    this.timeoutMs = timeoutMs;
  }

  /** 入金 / 出金。返回 MT5 deal 号；状态不明时返回 -1（不再发给 MT5，等 confirm 或人工）。 */
  long balance(long login, double amount, String crmOrderNo) throws Exception {
    Order mine = new Order(amount);
    Order existing = orders.putIfAbsent(crmOrderNo, mine);
    if (existing != null) {
      if (existing.amount != amount) throw new AmountMismatchException(crmOrderNo, existing.amount, amount);
      return switch (existing.state) {
        case DONE -> existing.ticket;
        case PROCESSING -> throw new InProgressException(crmOrderNo);
        case UNKNOWN -> confirm(login, crmOrderNo); // 只查，不再发
      };
    }
    String comment = PREFIX + crmOrderNo;
    JsonNode found;
    try {
      found = findDeal(login, comment); // 发之前先查（防进程重启后丢了状态）
    } catch (Exception e) {
      orders.remove(crmOrderNo, mine); // 还没发：释放单号
      throw e;
    }
    if (found != null) return done(mine, crmOrderNo, found);
    mt5Calls.incrementAndGet();
    JsonNode r;
    try {
      r = c.apiT("/api/trade/balance", timeoutMs, "login", login, "type", 2, "balance", amount, "comment", comment,
          "check_margin", 1);
    } catch (java.io.IOException e) { // 超时、断连、HTTP 层出错：状态不明
      if (e instanceof HttpTimeoutException) timeouts.incrementAndGet();
      mine.state = State.UNKNOWN;
      return confirm(login, crmOrderNo);
    }
    if (!SimClient.done(r)) {
      orders.remove(crmOrderNo, mine); // MT5 明确说没做：释放单号
      throw new IllegalStateException(r.path("retcode").asString());
    }
    mine.ticket = r.path("answer").path("ticket").asLong();
    mine.state = State.DONE;
    return mine.ticket;
  }

  /** 状态不明的单号：按备注再查一次，查到就完成；查不到仍然状态不明（返回 -1），不发给 MT5。 */
  long confirm(long login, String crmOrderNo) throws Exception {
    Order o = orders.get(crmOrderNo);
    if (o == null || o.state == State.DONE) return o == null ? -1 : o.ticket;
    JsonNode found = findDeal(login, PREFIX + crmOrderNo);
    return found == null ? -1 : done(o, crmOrderNo, found);
  }

  /** 人工核对 MT5 确实没入账后放行：删掉状态，下次可以重新发。 */
  void resolveNotApplied(String crmOrderNo) {
    orders.computeIfPresent(crmOrderNo, (k, o) -> o.state == State.UNKNOWN ? null : o);
  }

  State state(String crmOrderNo) {
    Order o = orders.get(crmOrderNo);
    return o == null ? null : o.state;
  }

  int mt5Calls() {
    return mt5Calls.get();
  }

  int timeouts() {
    return timeouts.get();
  }

  private long done(Order o, String no, JsonNode deal) {
    if (deal.path("Profit").asDouble() != o.amount) {
      o.state = State.UNKNOWN;
      throw new AmountMismatchException(no, deal.path("Profit").asDouble(), o.amount);
    }
    o.ticket = deal.path("Deal").asLong();
    o.state = State.DONE;
    return o.ticket;
  }

  Long findByComment(long login, String comment) throws Exception {
    JsonNode d = findDeal(login, comment);
    return d == null ? null : d.path("Deal").asLong();
  }

  private JsonNode findDeal(long login, String comment) throws Exception {
    long now = c.api("/api/time/server").path("answer").path("Time").asLong();
    for (JsonNode d : deals(login, now - 30L * 86400, now + 60)) {
      if (comment.equals(d.path("Comment").asString())) return d;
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
