package app.crm.mt5sim;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 模拟器核心：账号、余额、持仓、成交（deal）。所有改动在一把锁里做，改完发事件。
 * 两个来源：Web API（crm 网关调用，见 WebApiController）和"MT5 后台直接改"（/sim/admin，见 SimControlController）。
 */
@Service
public class Mt5Sim {
  /** MT5 备注字段长度上限（推断：32 字节含结尾，留 31 个字符；上线前实测核对）。 */
  public static final int COMMENT_MAX = 31;

  private final SimProperties props;
  private final ServerClock clock;
  private final EventHub events;
  private final Map<Long, Model.User> users = new LinkedHashMap<>();
  private final Map<Long, Model.Position> positions = new LinkedHashMap<>();
  private final List<Model.Deal> deals = new ArrayList<>();
  private final Map<String, Double> lastPrice = new LinkedHashMap<>();
  private long nextLogin;
  private long nextDeal;
  private long nextOrder;

  public Mt5Sim(SimProperties props, ServerClock clock, EventHub events) {
    this.props = props;
    this.clock = clock;
    this.events = events;
    reset();
  }

  public synchronized void reset() {
    users.clear();
    positions.clear();
    deals.clear();
    lastPrice.clear();
    nextLogin = props.firstLogin();
    nextDeal = 1;
    nextOrder = 1;
  }

  // ---------- 账号 ----------

  public synchronized Map<String, Object> userAdd(Long login, String group, Integer leverage, String name, String email,
      String passMain, String passInvestor) {
    requireGroup(group);
    if (leverage == null || leverage < 1 || leverage > 1000) throw new Mt5Error(Mt5Error.PARAMS, "杠杆要在 1～1000");
    checkPassword(passMain);
    checkPassword(passInvestor);
    long l = login == null || login == 0 ? nextLogin++ : login;
    if (users.containsKey(l)) throw new Mt5Error(Mt5Error.USER_EXISTS, "登录号已存在");
    Model.User u = new Model.User();
    u.login = l;
    u.group = group;
    u.leverage = leverage;
    u.name = name == null ? "" : name;
    u.email = email == null ? "" : email;
    u.passMainHash = hash(passMain);
    u.passInvestorHash = hash(passInvestor);
    u.registration = clock.nowServerSeconds();
    users.put(l, u);
    events.publish("UserAdd", l, u.toJson());
    return u.toJson();
  }

  public synchronized Map<String, Object> userGet(long login) {
    return user(login).toJson();
  }

  /** 改组 / 杠杆 / 名字。source 区分"网关调用"和"MT5 后台直接改"，事件里带上，方便 crm 判断要不要标差异。 */
  public synchronized Map<String, Object> userUpdate(long login, String group, Integer leverage, String name, String source) {
    Model.User u = user(login);
    if (group != null) {
      requireGroup(group);
      u.group = group;
    }
    if (leverage != null) {
      if (leverage < 1 || leverage > 1000) throw new Mt5Error(Mt5Error.PARAMS, "杠杆要在 1～1000");
      u.leverage = leverage;
    }
    if (name != null) u.name = name;
    Map<String, Object> payload = u.toJson();
    payload.put("Source", source);
    events.publish("UserUpdate", login, payload);
    return u.toJson();
  }

  public synchronized void changePassword(long login, String type, String password) {
    Model.User u = user(login);
    checkPassword(password);
    switch (type == null ? "main" : type) {
      case "main" -> u.passMainHash = hash(password);
      case "investor" -> u.passInvestorHash = hash(password);
      default -> throw new Mt5Error(Mt5Error.PARAMS, "type 只能是 main 或 investor");
    }
  }

  public synchronized boolean checkPassword(long login, String type, String password) {
    Model.User u = user(login);
    String h = hash(password == null ? "" : password);
    return "investor".equals(type) ? h.equals(u.passInvestorHash) : h.equals(u.passMainHash);
  }

  /** 账户资金状态（对应 /api/user/account/get）。 */
  public synchronized Map<String, Object> account(long login) {
    Model.User u = user(login);
    double floating = 0;
    double margin = 0;
    for (Model.Position p : positions.values()) {
      if (p.login != login) continue;
      floating += profit(p, price(p.symbol, p.priceOpen));
      margin += marginOf(p.symbol, p.lots, price(p.symbol, p.priceOpen), u.leverage);
    }
    double equity = u.balance + u.credit + floating;
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("Login", login);
    m.put("Balance", round2(u.balance));
    m.put("Credit", round2(u.credit));
    m.put("Profit", round2(floating));
    m.put("Equity", round2(equity));
    m.put("Margin", round2(margin));
    m.put("MarginFree", round2(equity - margin));
    m.put("MarginLeverage", u.leverage);
    return m;
  }

  // ---------- 余额 ----------

  /**
   * 余额 / 赠金操作（对应 /api/trade/balance）。amount 正数入账、负数出账。
   * 和真实 MT5 一样不按备注去重：防重复要网关自己做（重试前按备注里的 crm 单号查 deal）。
   */
  public synchronized Map<String, Object> balance(long login, int type, double amount, String comment, boolean checkMargin,
      String source) {
    Model.User u = user(login);
    if (type != Model.DEAL_BALANCE && type != Model.DEAL_CREDIT) throw new Mt5Error(Mt5Error.PARAMS, "type 只支持 2（余额）和 3（赠金）");
    if (amount == 0 || !Double.isFinite(amount)) throw new Mt5Error(Mt5Error.PARAMS, "金额要是非 0 的有限数");
    String c = comment == null ? "" : comment;
    if (c.length() > COMMENT_MAX) throw new Mt5Error(Mt5Error.PARAMS, "备注最多 " + COMMENT_MAX + " 个字符");
    if (amount < 0) {
      double current = type == Model.DEAL_BALANCE ? u.balance : u.credit;
      if (current + amount < -1e-9) throw new Mt5Error(Mt5Error.NO_MONEY, "余额不够");
      if (checkMargin && type == Model.DEAL_BALANCE) {
        double free = ((Number) account(login).get("MarginFree")).doubleValue();
        if (free + amount < -1e-9) throw new Mt5Error(Mt5Error.NO_MONEY, "可用保证金不够");
      }
    }
    if (type == Model.DEAL_BALANCE) u.balance = round2(u.balance + amount);
    else u.credit = round2(u.credit + amount);
    Model.Deal d = newDeal(login);
    d.action = type;
    d.entry = Model.ENTRY_IN;
    d.profit = round2(amount);
    d.comment = c;
    deals.add(d);
    publishDeal(d, source);
    Map<String, Object> answer = new LinkedHashMap<>();
    answer.put("ticket", d.deal);
    return answer;
  }

  // ---------- 交易（客户在 MT5 终端下单，模拟器用 /sim/trade 代替） ----------

  public synchronized Map<String, Object> open(long login, String symbol, String side, double lots, double price) {
    Model.User u = user(login);
    double contract = contract(symbol);
    if (!(lots > 0 && price > 0) || !Double.isFinite(lots) || !Double.isFinite(price)) throw new Mt5Error(Mt5Error.PARAMS, "手数和价格要是大于 0 的有限数");
    int action = switch (side) {
      case "buy" -> Model.DEAL_BUY;
      case "sell" -> Model.DEAL_SELL;
      default -> throw new Mt5Error(Mt5Error.PARAMS, "side 只能是 buy 或 sell");
    };
    lastPrice.put(symbol, price);
    double free = ((Number) account(login).get("MarginFree")).doubleValue();
    if (marginOf(symbol, lots, price, u.leverage) > free + 1e-9) throw new Mt5Error(Mt5Error.NO_MONEY, "保证金不够");
    Model.Deal d = newDeal(login);
    Model.Position p = new Model.Position();
    p.position = d.order;
    p.login = login;
    p.symbol = symbol;
    p.action = action;
    p.lots = lots;
    p.priceOpen = price;
    p.timeCreate = d.time;
    positions.put(p.position, p);
    d.action = action;
    d.entry = Model.ENTRY_IN;
    d.positionId = p.position;
    d.symbol = symbol;
    d.lots = lots;
    d.price = price;
    deals.add(d);
    publishDeal(d, "trade");
    events.publish("PositionAdd", login, p.toJson(price, 0));
    return d.toJson();
  }

  /** 平仓（lots 为空或等于持仓手数就全平，否则部分平仓）。 */
  public synchronized Map<String, Object> close(long positionId, Double lots, double price) {
    Model.Position p = positions.get(positionId);
    if (p == null) throw new Mt5Error(Mt5Error.NOT_FOUND, "持仓不存在");
    double closeLots = lots == null ? p.lots : lots;
    if (!(closeLots > 0 && price > 0) || closeLots > p.lots + 1e-9 || !Double.isFinite(price)) throw new Mt5Error(Mt5Error.PARAMS, "手数或价格不对");
    lastPrice.put(p.symbol, price);
    double pnl = round2((price - p.priceOpen) * closeLots * contract(p.symbol) * (p.action == Model.DEAL_BUY ? 1 : -1));
    Model.User u = user(p.login);
    u.balance = round2(u.balance + pnl);
    Model.Deal d = newDeal(p.login);
    d.action = p.action == Model.DEAL_BUY ? Model.DEAL_SELL : Model.DEAL_BUY;
    d.entry = Model.ENTRY_OUT;
    d.positionId = p.position;
    d.symbol = p.symbol;
    d.lots = closeLots;
    d.price = price;
    d.profit = pnl;
    deals.add(d);
    p.lots = round2(p.lots - closeLots);
    publishDeal(d, "trade");
    if (p.lots <= 1e-9) {
      positions.remove(positionId);
      events.publish("PositionDelete", p.login, p.toJson(price, 0));
    }
    return d.toJson();
  }

  public synchronized void setPrice(String symbol, double price) {
    contract(symbol);
    if (!(price > 0) || !Double.isFinite(price)) throw new Mt5Error(Mt5Error.PARAMS, "价格要是大于 0 的有限数");
    lastPrice.put(symbol, price);
  }

  // ---------- 查询 ----------

  public synchronized List<Map<String, Object>> positions(long login) {
    user(login);
    List<Map<String, Object>> out = new ArrayList<>();
    for (Model.Position p : positions.values()) {
      if (p.login == login) {
        double cur = price(p.symbol, p.priceOpen);
        out.add(p.toJson(cur, round2(profit(p, cur))));
      }
    }
    return out;
  }

  /** 按服务器时间段 [from, to]（两头都含，秒）查 deal；login 为空查全部，按 deal 号升序。 */
  public synchronized List<Map<String, Object>> deals(Long login, long from, long to) {
    if (from > to) throw new Mt5Error(Mt5Error.PARAMS, "from 不能大于 to");
    if (login != null) user(login);
    List<Map<String, Object>> out = new ArrayList<>();
    for (Model.Deal d : deals) {
      if ((login == null || d.login == login) && d.time >= from && d.time <= to) out.add(d.toJson());
    }
    return out;
  }

  public synchronized Map<String, Object> deal(long ticket) {
    for (Model.Deal d : deals) if (d.deal == ticket) return d.toJson();
    throw new Mt5Error(Mt5Error.NOT_FOUND, "deal 不存在");
  }

  public List<String> groups() {
    return props.groups();
  }

  // ---------- 内部 ----------

  private Model.User user(long login) {
    Model.User u = users.get(login);
    if (u == null) throw new Mt5Error(Mt5Error.NOT_FOUND, "账号不存在");
    return u;
  }

  private void requireGroup(String group) {
    if (group == null || !props.groups().contains(group)) throw new Mt5Error(Mt5Error.PARAMS, "组不存在：" + group);
  }

  private double contract(String symbol) {
    Double c = symbol == null ? null : props.contractSizes().get(symbol);
    if (c == null) throw new Mt5Error(Mt5Error.PARAMS, "品种不存在：" + symbol);
    return c;
  }

  private double price(String symbol, double fallback) {
    return lastPrice.getOrDefault(symbol, fallback);
  }

  private double profit(Model.Position p, double cur) {
    return (cur - p.priceOpen) * p.lots * contract(p.symbol) * (p.action == Model.DEAL_BUY ? 1 : -1);
  }

  /** 简化保证金：手数 × 合约大小 × 价格 ÷ 杠杆（账户币种按 USD，不做汇率换算）。 */
  private double marginOf(String symbol, double lots, double price, int leverage) {
    return lots * contract(symbol) * price / leverage;
  }

  private Model.Deal newDeal(long login) {
    Model.Deal d = new Model.Deal();
    d.deal = nextDeal++;
    d.order = nextOrder++;
    d.login = login;
    d.time = clock.nowServerSeconds();
    d.timeMsc = clock.nowServerMillis();
    return d;
  }

  private void publishDeal(Model.Deal d, String source) {
    Map<String, Object> payload = d.toJson();
    payload.put("Source", source);
    events.publish("DealAdd", d.login, payload);
  }

  /** 密码规则（推断，以 MT5 组设置为准）：至少 8 位，同时有字母和数字。 */
  private static void checkPassword(String p) {
    if (p == null || p.length() < 8 || !p.matches(".*[A-Za-z].*") || !p.matches(".*\\d.*")) {
      throw new Mt5Error(Mt5Error.PARAMS, "密码至少 8 位，要有字母和数字");
    }
  }

  private static String hash(String p) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(p.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static double round2(double v) {
    return Math.round(v * 100.0) / 100.0;
  }
}
