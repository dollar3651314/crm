package app.crm.gateway;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * 按单号去 MT5 找（技术方案 4.2 第 4 条）：资金单"状态不明"以后，crm-app 用登录号 + 时间段 + 备注
 * {@code CRM#单号} 来问网关"MT5 里到底有没有这一笔"。
 *
 * <p>网关只负责把 {@code deal/get_page} 翻完、挑出备注<b>完全相等</b>的余额类 deal，不判断金额、不改业务状态；
 * 金额对不对、要不要转人工由 crm-app 决定。找到两条同备注也照样返回两条——那说明有人手工造了同备注，
 * crm-app 按"高级提醒 + 转人工"处理，网关不替它选一条。
 */
@Component
public class DealFinder {
  /** deal/get_page 一次最多 1000（模拟器口径，真实 MT5 实测后调）；最多翻 50 页，防止接口异常时死循环 */
  static final int PAGE = 1000;
  static final int MAX_PAGES = 50;

  /** 一条找到的 deal：号码、备注、金额（正负）、动作、时间 */
  public record Found(long ticket, String comment, double profit, String action, long time) {}

  private final Mt5Client client;

  public DealFinder(Mt5Client client) {
    this.client = client;
  }

  /**
   * 翻完 [from, to] 这个账号的 deal，返回备注完全等于 {@code remark} 的那些。
   *
   * @param fromEpoch MT5 服务器时间秒数（含；不是 UTC 秒，见 {@link GatewayController#find}）
   * @param toEpoch   MT5 服务器时间秒数（含）
   * @throws IllegalStateException 查询本身失败（不是"没找到"）：MT5 回失败、回包不是列表、翻满 {@link #MAX_PAGES} 页还没翻完；
   *     调用方按"这一轮没查到，下一轮再来"处理
   */
  public List<Found> byRemark(long login, String remark, long fromEpoch, long toEpoch) {
    if (remark == null || remark.isBlank()) throw new IllegalArgumentException("备注不能为空");
    List<Found> out = new ArrayList<>();
    long offset = 0;
    for (int page = 0; page < MAX_PAGES; page++) {
      Map<String, Object> q = new LinkedHashMap<>();
      q.put("login", login);
      q.put("from", fromEpoch);
      q.put("to", toEpoch);
      q.put("offset", offset);
      q.put("total", PAGE);
      Mt5Client.Result r = client.execute("deal/get_page", q);
      if (!r.done()) throw new IllegalStateException("deal/get_page 失败：" + r.outcome() + " " + r.retcode());
      JsonNode a = r.answer();
      // B6-6（#120 审查 🟡3）：回包不是数组不能当"这一页没有"——crm 会把"查不到"当成 MT5 没这笔去解冻；算查询失败
      if (a == null || !a.isArray()) throw new IllegalStateException("deal/get_page 回包不是列表");
      int n = a.size();
      for (JsonNode d : a) {
        String c = text(d, "Comment", "comment");
        if (!remark.equals(c)) continue;
        out.add(new Found(number(d, "Deal", "ticket").longValue(), c, number(d, "Profit", "profit").doubleValue(),
            text(d, "Action", "action"), number(d, "Time", "time").longValue()));
      }
      if (n < PAGE) return List.copyOf(out);
      offset += n;
    }
    // 翻满 MAX_PAGES 页最后一页还是满的 = 没翻完：不能把翻到的部分当全部（同上，会被当成"查不到"），算查询失败
    throw new IllegalStateException("翻满 " + MAX_PAGES + " 页（" + (long) MAX_PAGES * PAGE + " 笔）还没翻完，时间段太长");
  }

  /** MT5 返回首字母大写键（Deal/Comment/Profit），本地双写用小写；两种都认 */
  private static String text(JsonNode d, String mt5, String local) {
    JsonNode v = d.has(mt5) ? d.get(mt5) : d.get(local);
    return v == null || v.isNull() ? "" : v.asString("");
  }

  private static Number number(JsonNode d, String mt5, String local) {
    JsonNode v = d.has(mt5) ? d.get(mt5) : d.get(local);
    return v == null || v.isNull() ? 0 : v.asDouble();
  }

  /** 用例/日志用：现在（UTC 秒） */
  static long now() {
    return Instant.now().getEpochSecond();
  }
}
