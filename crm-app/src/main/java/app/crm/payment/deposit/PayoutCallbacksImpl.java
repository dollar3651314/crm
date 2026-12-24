package app.crm.payment.deposit;

import app.crm.payment.api.PayoutCallbacks;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 第 7 批 B7-3：{@link PayoutCallbacks} 的实现。读 provider_callback（本模块的表），状态 / 哈希 / 原因从原始回调体的 data 里取。 */
@Component
class PayoutCallbacksImpl implements PayoutCallbacks {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final JdbcTemplate jdbc;

  PayoutCallbacksImpl(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Map<Long, List<Callback>> since(List<Long> fundTxIds, LocalDateTime sinceUtc) {
    Map<Long, List<Callback>> out = new LinkedHashMap<>();
    if (fundTxIds.isEmpty()) return out;
    List<Object> args = new ArrayList<>(fundTxIds);
    args.add(sinceUtc);
    String in = String.join(",", java.util.Collections.nCopies(fundTxIds.size(), "?"));
    jdbc.query("SELECT fund_tx_id, received_at_utc, callback_type, handle_result, raw_body FROM provider_callback"
        + " WHERE fund_tx_id IN (" + in + ") AND received_at_utc >= ? ORDER BY received_at_utc, id", rs -> {
          JsonNode data = parse(rs.getString("raw_body"));
          out.computeIfAbsent(rs.getLong("fund_tx_id"), k -> new ArrayList<>()).add(new Callback(
              rs.getObject("received_at_utc", LocalDateTime.class), rs.getString("callback_type"), rs.getString("handle_result"),
              text(data, "status"), text(data, "txid"), text(data, "reason")));
        }, args.toArray());
    return out;
  }

  @Override
  public List<Callback> sinceLocked(long fundTxId, LocalDateTime sinceUtc) {
    List<Callback> out = new ArrayList<>();
    jdbc.query("SELECT p.received_at_utc, p.callback_type, p.handle_result, p.raw_body FROM provider_callback p FORCE INDEX (fk_provider_callback_fund_tx)"
        + " WHERE p.fund_tx_id = ? AND p.received_at_utc >= ? ORDER BY p.received_at_utc, p.id FOR SHARE OF p", rs -> {
          JsonNode data = parse(rs.getString("raw_body"));
          out.add(new Callback(rs.getObject("received_at_utc", LocalDateTime.class), rs.getString("callback_type"), rs.getString("handle_result"),
              text(data, "status"), text(data, "txid"), text(data, "reason")));
        }, fundTxId, sinceUtc);
    return out;
  }

  private static JsonNode parse(String raw) {
    try {
      JsonNode n = JSON.readTree(raw == null ? "{}" : raw);
      return n.has("data") ? n.get("data") : n;
    } catch (RuntimeException e) {
      return JSON.createObjectNode();
    }
  }

  private static String text(JsonNode data, String key) {
    JsonNode v = data.get(key);
    return v == null || v.isNull() ? null : v.asString(null);
  }
}
