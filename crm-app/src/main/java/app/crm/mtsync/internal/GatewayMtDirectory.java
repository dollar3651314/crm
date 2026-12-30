package app.crm.mtsync.internal;

import app.crm.common.error.BizException;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtDirectory;
import app.crm.mtsync.api.MtGatewayClient;
import tools.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 用网关读 MT5 目录（技术方案 4.4：group/get、symbol/total+next、user/logins、user/get_batch）。
 * 批量接口都是模拟器推断实现，真实 MT5 文档核对前照推断写；返回头带 X-Mt5-Sim-Inferred 时 {@link GatewayResult#inferred()} 为真。
 */
@Component
class GatewayMtDirectory implements MtDirectory {
  static final int BATCH = 500;
  private final MtGatewayClient client;

  GatewayMtDirectory(MtGatewayClient client) {
    this.client = client;
  }

  @Override
  public List<Group> groups() {
    JsonNode a = call("group/get", Map.of());
    List<Group> out = new ArrayList<>();
    for (JsonNode n : a) {
      if (n.isTextual()) {
        out.add(new Group(n.asText(), null));
        continue;
      }
      String name = text(n, "Group", "group");
      if (name != null) out.add(new Group(name, text(n, "Currency", "currency")));
    }
    return out;
  }

  @Override
  public List<Symbol> symbols() {
    int total = intOf(call("symbol/total", Map.of()), "total");
    List<Symbol> out = new ArrayList<>();
    for (int i = 0; i < total; i++) {
      JsonNode n = call("symbol/next", Map.of("index", i));
      String s = text(n, "Symbol", "symbol");
      if (s == null) continue;
      out.add(new Symbol(s, text(n, "Description", "description"), text(n, "Path", "path"), integer(n, "Digits", "digits"),
          optionalDecimal(n, "ContractSize", "contractSize")));
    }
    return out;
  }

  @Override
  public List<Account> accounts() {
    JsonNode logins = call("user/logins", Map.of("group", "*"));
    List<Long> ids = new ArrayList<>();
    for (JsonNode n : logins) if (n.isNumber()) ids.add(n.asLong()); else if (n.isTextual()) ids.add(Long.parseLong(n.asText()));
    List<Account> out = new ArrayList<>();
    for (int from = 0; from < ids.size(); from += BATCH) {
      List<Long> part = ids.subList(from, Math.min(ids.size(), from + BATCH));
      JsonNode users = call("user/get_batch", Map.of("login", join(part)));
      for (JsonNode u : users) {
        long login = u.path("Login").asLong(u.path("login").asLong());
        if (login <= 0) continue;
        out.add(new Account(login, text(u, "Group", "group"), integer(u, "Leverage", "leverage"), decimal(u, "Balance", "balance"),
            decimal(u, "Credit", "credit"), time(u)));
      }
    }
    return out;
  }

  private JsonNode call(String command, Map<String, ?> params) {
    GatewayResult r = client.call(command, params);
    if (!r.done()) {
      String why = r.retcode() == null ? r.outcome() : r.outcome() + "/" + r.retcode();
      throw new BizException(502, "MT_SYNC_FAILED", "读 MT5 " + command + " 失败：" + why);
    }
    JsonNode a = r.answer();
    if (a == null) throw new BizException(502, "MT_SYNC_FAILED", "读 MT5 " + command + " 没有返回内容");
    return a;
  }

  private static String join(List<Long> ids) {
    StringBuilder b = new StringBuilder();
    for (Long id : ids) b.append(b.isEmpty() ? "" : ",").append(id);
    return b.toString();
  }

  /** 键名大小写都认：模拟器首字母大写，真实 MT5 常见小写（和 DealFinder 同一条经验） */
  static String text(JsonNode n, String... keys) {
    for (String k : keys) {
      JsonNode v = n.get(k);
      if (v != null && !v.isNull()) return v.asText();
    }
    return null;
  }

  static Integer integer(JsonNode n, String... keys) {
    for (String k : keys) {
      JsonNode v = n.get(k);
      if (v != null && v.isNumber()) return v.asInt();
    }
    return null;
  }

  static BigDecimal decimal(JsonNode n, String... keys) {
    for (String k : keys) {
      JsonNode v = n.get(k);
      if (v != null && v.isNumber()) return v.decimalValue();
    }
    return BigDecimal.ZERO;
  }

  /** 同 {@link #decimal}，读不到回空（合约大小没有就是没有，不当 0） */
  static BigDecimal optionalDecimal(JsonNode n, String... keys) {
    for (String k : keys) {
      JsonNode v = n.get(k);
      if (v != null && v.isNumber()) return v.decimalValue();
    }
    return null;
  }

  static int intOf(JsonNode n, String key) {
    JsonNode v = n.get(key);
    return v == null ? 0 : v.asInt();
  }

  /** Registration：模拟器是毫秒时间戳；也接受 ISO 字符串 */
  static LocalDateTime time(JsonNode u) {
    for (String k : new String[] {"Registration", "registration"}) {
      JsonNode v = u.get(k);
      if (v == null || v.isNull()) continue;
      if (v.isNumber()) return LocalDateTime.ofInstant(Instant.ofEpochMilli(v.asLong()), ZoneOffset.UTC);
      try {
        return LocalDateTime.parse(v.asText());
      } catch (RuntimeException ignored) {
        return null;
      }
    }
    return null;
  }

  static Map<String, Object> params(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
    return m;
  }
}
