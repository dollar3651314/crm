package app.crm.rebate.contract;

import app.crm.common.time.ServerTime;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/**
 * 契约 E 的假 MT5（第 5 批 B5-2，我方写，外包原样放进仓库、不许改）。只替掉"网关 + MT5"那一端，只认两条命令，回包照 mt5-sim 造：
 * <ul>
 *   <li>{@code deal/get_batch}：参数 {@code group}（必填，组掩码，这里不按组筛）、{@code from}、{@code to}（MT5 服务器时间秒数，两头都含；数字或字符串都认）；
 *       按成交时间、同一秒按 deal 号排，最多回 {@link #MAX} 笔、不认 offset（mt5-sim {@code WebApiController#dealGetBatch} 的默认 {@code time_only}）；
 *       每笔的键照 mt5-sim {@code Model.Deal#toJson}：Deal、Login、Order、PositionID、Action、Entry、Symbol、Volume、VolumeClosed、Price、Profit、
 *       Commission、Storage、Comment、Time、TimeMsc。参数不对回 {@code FAILED}（mt5-sim 回 {@code Mt5Error.PARAMS}，网关判成查询失败）。</li>
 *   <li>{@code time/server}：{@code Time} = 时钟现在的墙上时间秒数、{@code TimeZone} = 偏移分钟（mt5-sim {@code /api/time/server}）。</li>
 * </ul>
 * 别的命令按父类走：网关地址为空，等于没配网关（503 {@code GATEWAY_URL_MISSING}）。
 */
final class CommissionCalcMt5Fake extends MtGatewayClient {
  /** 一次最多回多少笔（mt5-sim {@code Mt5Sim.BATCH_DEALS_MAX}） */
  static final int MAX = 1000;
  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** 一笔成交：time 是 UTC；entry 0 IN / 1 OUT / 2 INOUT / 3 OUT_BY；action 0 买 / 1 卖 / 2 余额；余额类的金额在 profit、备注在 comment（B6-7） */
  record Deal(long deal, long login, Instant time, int action, int entry, String symbol, long volume, long volumeClosed, String comment, double profit) {
    Deal(long deal, long login, Instant time, int action, int entry, String symbol, long volume, long volumeClosed) {
      this(deal, login, time, action, entry, symbol, volume, volumeClosed, "", 0.0);
    }

    long serverSeconds() {
      return ServerTime.toMt5Seconds(time);
    }

    Map<String, Object> json() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("Deal", deal);
      m.put("Login", login);
      m.put("Order", deal);
      m.put("PositionID", deal);
      m.put("Action", action);
      m.put("Entry", entry);
      m.put("Symbol", symbol);
      m.put("Volume", volume);
      m.put("VolumeClosed", volumeClosed);
      m.put("Price", 1.1);
      m.put("Profit", profit);
      m.put("Commission", 0.0);
      m.put("Storage", 0.0);
      m.put("Comment", comment);
      m.put("Time", serverSeconds());
      m.put("TimeMsc", serverSeconds() * 1000);
      return m;
    }
  }

  private final Clock clock;
  private final List<Deal> deals = new ArrayList<>();
  private int batchCalls;
  private int failAt;

  CommissionCalcMt5Fake(Clock clock) {
    super("", "", Duration.ofSeconds(1), Duration.ofSeconds(1));
    this.clock = clock;
  }

  synchronized void reset() {
    deals.clear();
    batchCalls = 0;
    failAt = 0;
  }

  /** MT5 里多了这笔成交（同一笔加两次，回包里就出现两次） */
  synchronized void add(Deal d) {
    deals.add(d);
  }

  synchronized int batchCalls() {
    return batchCalls;
  }

  /** B6-2：MT5 删了这笔（整天补拉拉不到） */
  synchronized void remove(long deal) {
    deals.removeIf(d -> d.deal() == deal);
  }

  /** B6-2：MT5 改了这笔（同一 deal 号换成新的内容，比如成交量） */
  synchronized void replace(Deal d) {
    remove(d.deal());
    deals.add(d);
  }

  /** B6-2：从现在起第 n 次 {@code deal/get_batch} 回查询失败（只失败那一次；分页中途失败用） */
  synchronized void failBatchCall(int n) {
    failAt = batchCalls + n;
  }

  @Override
  public GatewayResult call(String command, Map<String, ?> params) {
    if ("time/server".equals(command)) {
      Instant now = Instant.now(clock);
      return done(Map.of("Time", ServerTime.toMt5Seconds(now), "TimeZone", ServerTime.offsetHours(now) * 60));
    }
    if ("deal/get_batch".equals(command)) return batch(params);
    return super.call(command, params);
  }

  private synchronized GatewayResult batch(Map<String, ?> params) {
    batchCalls++;
    if (failAt != 0 && batchCalls == failAt) {
      failAt = 0;
      return new GatewayResult("FAILED", "3", null, true, true);
    }
    Object group = params == null ? null : params.get("group");
    Long from = num(params, "from");
    Long to = num(params, "to");
    if (group == null || String.valueOf(group).isBlank() || from == null || to == null || from > to) return new GatewayResult("FAILED", "3", null, true, true);
    List<Deal> hit = new ArrayList<>();
    for (Deal d : deals) if (d.serverSeconds() >= from && d.serverSeconds() <= to) hit.add(d);
    hit.sort(Comparator.comparingLong(Deal::serverSeconds).thenComparingLong(Deal::deal));
    List<Map<String, Object>> out = new ArrayList<>();
    for (Deal d : hit.subList(0, Math.min(MAX, hit.size()))) out.add(d.json());
    return done(out);
  }

  private static Long num(Map<String, ?> params, String key) {
    Object v = params == null ? null : params.get(key);
    if (v == null) return null;
    try {
      return Long.parseLong(String.valueOf(v).strip());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** 照 {@code MtGatewayClient.call} 的写法：answer 走一遍 JSON 来回 */
  private static GatewayResult done(Object answer) {
    return new GatewayResult("DONE", "0", JSON.readTree(JSON.writeValueAsString(answer)), true, true);
  }
}
