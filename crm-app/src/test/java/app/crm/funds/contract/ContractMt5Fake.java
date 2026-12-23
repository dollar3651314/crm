package app.crm.funds.contract;

import app.crm.common.time.ServerTime;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 契约 B 的假 MT5（第 3 批 B3-6，我方写，外包原样放进仓库、不许改）。只替掉"网关 + MT5"那一端，回包按真实接口的样子造，
 * 自检见 {@link ContractMt5FakeSelfCheckTest}（替身回包和出处不一致就红；案例《假替身不查参数真接口全被拒》第 3 次）：
 * <ul>
 *   <li>{@link #tradeBalance}：参数校验照 {@code MtGatewayClient.tradeBalance}（金额非 0、最多两位小数；备注要有、≤ 31）；
 *       余额规则照 mt5-sim {@code Mt5Sim.balance()}（出账超余额回 {@code 10019 No money}，带 check_margin 时超可用保证金也回 10019）；
 *       回包先造成 mt-gateway {@code GatewayController.call} 的 JSON（outcome / retcode / answer / simulator / inferred），
 *       再照 {@code MtGatewayClient.call} 的写法解析——成功时 {@code answer = {"ticket": 成交号}}（mt5-sim {@code Mt5Sim.balance()} 末尾 {@code answer.put("ticket", d.deal)}）；
 *       超时照 {@code MtGatewayClient.tradeBalance} 的 catch：{@code UNKNOWN / GATEWAY_TRANSPORT}、answer 为 null。</li>
 *   <li>{@link #findBalanceDeals}：每条成交的键照 mt-gateway {@code GatewayController.find}：{@code ticket / comment / profit / action / time}，
 *       类型照 {@code DealFinder.Found}（action 是字符串，余额 = "2"，mt5-sim {@code Model.DEAL_BALANCE = 2}）；time 是 MT5 服务器时间秒
 *       （{@code ServerTime.toMt5Seconds}），按 [from, to] 两头都含筛；再走一遍 JSON 来回，和 {@code MtGatewayClient.findDeals} 拿到的 Map 一样。</li>
 *   <li>{@link Mode#UNKNOWN_EXECUTED}：MT5 已经执行（余额已变、成交已记）但回包丢了；成交先"看不见"，{@link #reveal} 之后按单号才查得到
 *       （同 mt5-sim 的 visibleAfterSeconds）。</li>
 * </ul>
 * 没覆盖的方法（{@code call}、{@code findDeals} 等）按父类走：网关地址为空，等于没配网关。
 */
final class ContractMt5Fake extends MtGatewayClient {
  /** 每个账号下一笔余额操作的结果；没设 = DONE */
  enum Mode { DONE, REFUSED, UNKNOWN_EXECUTED, UNKNOWN_NOT_EXECUTED }

  /** 一次 tradeBalance 调用（收到的参数原样记下）；ticket = MT5 真执行了的成交号（回包丢了也有），没执行为 null */
  record Send(long login, BigDecimal signedAmount, String comment, boolean checkMargin, String outcome, String ticket) {}

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final AtomicLong TICKETS = new AtomicLong(70_000_001L);

  private final Clock clock;
  private final Map<Long, BigDecimal> balance = new HashMap<>();
  private final Map<Long, BigDecimal> marginFree = new HashMap<>();
  private final Map<Long, Mode> mode = new HashMap<>();
  private final List<Send> sends = new ArrayList<>();
  /** 已执行的余额成交：ticket、login、comment、profit、time（服务器秒）、看得见没有 */
  private final List<Object[]> deals = new ArrayList<>();

  /** 第 7 批 B7-4（#159 审查 🟡1）：为真时 tradeBalance 一进来就抛 {@link Crash}（Error，调用方不 catch），模拟"认领提交后、发 MT5 前进程崩了" */
  volatile boolean crashOnSend;

  /** 模拟进程崩溃（不是业务异常，各层的 catch (RuntimeException) 都接不住） */
  static final class Crash extends Error {
    Crash() {
      super("用例：模拟进程崩溃");
    }
  }

  /** 第 7 批 B7-4：为真时按单号查成交抛 502（和 MtGatewayClient.findDeals 查询失败一样），模拟"查询失败" */
  volatile boolean failFind;

  ContractMt5Fake(Clock clock) {
    super("", "", Duration.ofSeconds(1), Duration.ofSeconds(1));
    this.clock = clock;
  }

  // ------------------------------------------------------------------ 用例设置 / 读数

  /** 开一个 MT5 账号（只在假 MT5 里；crm 的 mt_account 由用例另插） */
  synchronized void open(long login, String bal, String free) {
    balance.put(login, new BigDecimal(bal));
    marginFree.put(login, new BigDecimal(free));
    mode.remove(login);
  }

  /** 这个账号下一笔余额操作的结果（一直有效，直到再设） */
  synchronized void next(long login, Mode m) {
    mode.put(login, m);
  }

  /** 让这个账号已执行但"看不见"的成交按单号查得到 */
  synchronized void reveal(long login) {
    for (Object[] d : deals) if ((long) d[1] == login) d[5] = Boolean.TRUE;
  }

  /** B6-10（E-43）：把这个账号记下的成交金额改成别的数（模拟"按单号找到了、金额不一致"，06 的 AC-06-60） */
  synchronized void tamper(long login, String signedAmount) {
    for (Object[] d : deals) if ((long) d[1] == login) d[3] = new BigDecimal(signedAmount).doubleValue();
  }

  synchronized BigDecimal balanceOf(long login) {
    return balance.get(login);
  }

  /** 发给这些账号的余额操作（按调用顺序） */
  synchronized List<Send> sendsTo(long... logins) {
    List<Send> out = new ArrayList<>();
    for (Send s : sends) for (long l : logins) if (s.login() == l) out.add(s);
    return out;
  }

  // ------------------------------------------------------------------ 真实接口那一端

  @Override
  public boolean connected() {
    return true;
  }

  @Override
  public synchronized GatewayResult tradeBalance(long login, BigDecimal signedAmount, String comment, boolean checkMargin) {
    if (crashOnSend) throw new Crash();
    // 和 MtGatewayClient.tradeBalance 开头的校验一样
    if (signedAmount == null || signedAmount.signum() == 0 || signedAmount.stripTrailingZeros().scale() > 2) {
      throw new IllegalArgumentException("金额不能为 0、最多两位小数");
    }
    if (comment == null || comment.length() > COMMENT_MAX) throw new IllegalArgumentException("备注要有、最多 " + COMMENT_MAX + " 个字符");
    Mode m = mode.getOrDefault(login, Mode.DONE);
    GatewayResult r;
    String executed = null;
    if (!balance.containsKey(login)) {
      r = parse("{\"outcome\":\"REFUSED\",\"retcode\":\"13 Not found\",\"answer\":null,\"simulator\":true,\"inferred\":false}");
    } else if (m == Mode.REFUSED) {
      r = parse("{\"outcome\":\"REFUSED\",\"retcode\":\"10019 No money\",\"answer\":null,\"simulator\":true,\"inferred\":false}");
    } else if (m == Mode.UNKNOWN_NOT_EXECUTED) {
      r = new GatewayResult("UNKNOWN", "GATEWAY_TRANSPORT", null, false, false);
    } else {
      BigDecimal bal = balance.get(login);
      BigDecimal free = marginFree.get(login);
      boolean noMoney = signedAmount.signum() < 0
          && (bal.add(signedAmount).signum() < 0 || (checkMargin && free.add(signedAmount).signum() < 0));
      if (noMoney) {
        r = parse("{\"outcome\":\"REFUSED\",\"retcode\":\"10019 No money\",\"answer\":null,\"simulator\":true,\"inferred\":false}");
      } else {
        balance.put(login, bal.add(signedAmount).setScale(2, RoundingMode.HALF_UP));
        marginFree.put(login, free.add(signedAmount).setScale(2, RoundingMode.HALF_UP));
        long ticket = TICKETS.getAndIncrement();
        executed = String.valueOf(ticket);
        long time = ServerTime.toMt5Seconds(clock.instant());
        deals.add(new Object[] {ticket, login, comment, signedAmount.doubleValue(), time, m == Mode.DONE});
        r = m == Mode.DONE
            ? parse("{\"outcome\":\"DONE\",\"retcode\":\"0 Done\",\"answer\":{\"ticket\":" + ticket + "},\"simulator\":true,\"inferred\":false}")
            : new GatewayResult("UNKNOWN", "GATEWAY_TRANSPORT", null, false, false);
      }
    }
    sends.add(new Send(login, signedAmount, comment, checkMargin, r.outcome(), executed));
    return r;
  }

  @Override
  public synchronized LiveAccount liveAccount(long login) {
    BigDecimal bal = balance.get(login);
    if (bal == null) throw new app.crm.common.error.BizException(502, "GATEWAY_ACCOUNT_QUERY", "查账号资金失败：FAILED");
    return new LiveAccount(login, bal, BigDecimal.ZERO.setScale(2), bal, BigDecimal.ZERO.setScale(2), marginFree.get(login));
  }

  @Override
  @SuppressWarnings("unchecked")
  public synchronized List<Map<String, Object>> findBalanceDeals(long login, String remark, Instant fromUtc, Instant toUtc) {
    if (fromUtc == null || toUtc == null || fromUtc.isAfter(toUtc)) throw new IllegalArgumentException("时间段要有、不能反");
    if (failFind) throw new app.crm.common.error.BizException(502, "GATEWAY_DEAL_QUERY", "查成交失败，下一轮再查");
    long from = ServerTime.toMt5Seconds(fromUtc);
    long to = ServerTime.toMt5Seconds(toUtc);
    List<Map<String, Object>> found = new ArrayList<>();
    for (Object[] d : deals) {
      if ((long) d[1] != login || !remark.equals(d[2]) || !(Boolean) d[5]) continue;
      long time = (long) d[4];
      if (time < from || time > to) continue;
      // 键和类型照 GatewayController.find + DealFinder.Found(long ticket, String comment, double profit, String action, long time)
      Map<String, Object> wire = new LinkedHashMap<>();
      wire.put("ticket", (long) d[0]);
      wire.put("comment", (String) d[2]);
      wire.put("profit", (double) d[3]);
      wire.put("action", "2");
      wire.put("time", time);
      found.add(wire);
    }
    // 和 MtGatewayClient.findDeals 一样：网关回 {"found": [...]}，逐条 convertValue 成 Map
    JsonNode body = JSON.readTree(JSON.writeValueAsString(Map.of("found", found)));
    List<Map<String, Object>> out = new ArrayList<>();
    for (JsonNode d : body.path("found")) out.add(JSON.convertValue(d, Map.class));
    return out;
  }

  /** 照 MtGatewayClient.call 解析网关回包的写法 */
  static GatewayResult parse(String gatewayJson) {
    JsonNode r = JSON.readTree(gatewayJson);
    return new GatewayResult(r.path("outcome").asString("UNKNOWN"), r.path("retcode").asString(null), r.path("answer"),
        r.path("simulator").asBoolean(false), r.path("inferred").asBoolean(false));
  }
}
