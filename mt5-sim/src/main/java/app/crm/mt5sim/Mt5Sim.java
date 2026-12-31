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
  private final Catalog catalog;
  /** 组掩码语义：current = 按账号现在的组过滤成交；at_deal = 按成交那一刻的组（技术方案 4.4，两种都要能测）。 */
  private String maskMode = "current";
  /** deal/get_batch 的分页口径：time_only（默认）或 offset（见 WebApiController#dealGetBatch）。 */
  private String batchPaging = "time_only";
  /** 晚 N 秒才查得到的成交，到点后推不推 DealAdd 事件：never（默认，逼调用方靠轮询补）或 on_visible【推断：真实 MT5 的行为待核】。 */
  private String delayedEvents = "never";
  private final List<Model.Deal> pendingEvents = new ArrayList<>();
  private final Map<Long, Model.User> users = new LinkedHashMap<>();
  private final Map<Long, Model.Position> positions = new LinkedHashMap<>();
  private final List<Model.Deal> deals = new ArrayList<>();
  private final Map<String, Double> lastPrice = new LinkedHashMap<>();
  private long nextLogin;
  private long nextDeal;
  private long nextOrder;
  /** 改过几次（SimStore 看它变了才落盘；只增不减，reset 也算一次） */
  private long mod;

  public Mt5Sim(SimProperties props, ServerClock clock, EventHub events) {
    this.props = props;
    this.clock = clock;
    this.events = events;
    this.catalog = new Catalog(props);
    reset();
  }

  public synchronized void reset() {
    mod++;
    users.clear();
    deleted.clear();
    positions.clear();
    deals.clear();
    lastPrice.clear();
    catalog.reset();
    maskMode = "current";
    batchPaging = "time_only";
    delayedEvents = "never";
    pendingEvents.clear();
    nextLogin = props.firstLogin();
    nextDeal = 1;
    nextOrder = 1;
  }

  // ---------- 落盘（crm-demo-env#5，SimStore） ----------

  /** 落盘的整份状态（晚 N 秒才推的事件不存：重启后按"never"处理，调用方靠轮询补） */
  record State(List<Model.User> users, List<Model.Position> positions, List<Model.Deal> deals, Map<String, Double> lastPrice, long nextLogin,
      long nextDeal, long nextOrder, String maskMode, String batchPaging, String delayedEvents, List<Catalog.Symbol> symbols, List<Catalog.Group> groups) {}

  synchronized long mod() {
    return mod;
  }

  /** 在锁里把状态交给 writer 写（写盘也在锁里，写的时候没人能改；对象不拷贝，十万笔成交也不翻倍占内存） */
  synchronized <E extends Exception> long writeState(StateWriter<E> writer) throws E {
    writer.write(new State(new ArrayList<>(users.values()), new ArrayList<>(positions.values()), deals, lastPrice, nextLogin, nextDeal, nextOrder, maskMode,
        batchPaging, delayedEvents, new ArrayList<>(catalog.symbols.values()), new ArrayList<>(catalog.groups.values())));
    return mod;
  }

  interface StateWriter<E extends Exception> {
    void write(State s) throws E;
  }

  /** 启动时从盘上恢复（整份替换；缺项按坏文件处理，由调用方报错，不静默清空） */
  synchronized void restore(State s) {
    if (s.users() == null || s.positions() == null || s.deals() == null || s.lastPrice() == null || s.symbols() == null || s.groups() == null) {
      throw new IllegalStateException("缺少 users / positions / deals / lastPrice / symbols / groups");
    }
    users.clear();
    positions.clear();
    deals.clear();
    lastPrice.clear();
    catalog.symbols.clear();
    catalog.groups.clear();
    pendingEvents.clear();
    for (Model.User u : s.users()) users.put(u.login, u);
    for (Model.Position p : s.positions()) positions.put(p.position, p);
    deals.addAll(s.deals());
    lastPrice.putAll(s.lastPrice());
    for (Catalog.Symbol x : s.symbols()) catalog.symbols.put(x.name, x);
    for (Catalog.Group g : s.groups()) catalog.groups.put(g.name, g);
    nextLogin = s.nextLogin();
    nextDeal = s.nextDeal();
    nextOrder = s.nextOrder();
    maskMode = s.maskMode() == null ? "current" : s.maskMode();
    batchPaging = s.batchPaging() == null ? "time_only" : s.batchPaging();
    delayedEvents = s.delayedEvents() == null ? "never" : s.delayedEvents();
  }

  /** crm 镜像里的一个账号（crm sim-restore 用） */
  public record AccountSpec(long login, String group, int leverage, double balance, double credit, String name) {}

  /**
   * {@code crm sim-restore}（crm-demo-env#5）：按 crm 的镜像把模拟器里没有的账号补回来（登录号、组、杠杆、余额、信用、名字）；
   * 已经在模拟器里的一个不动。组不在模拟器里就先建上。密码随机（谁都不知道，客户在门户"改 MT5 密码"重设），不补成交和持仓（丢了就是丢了），
   * 余额直接写、不造入金成交（不然 crm 对账会多出一笔不认识的余额成交）。回 {added: [...], skipped: [...]}
   */
  public synchronized Map<String, Object> restoreAccounts(List<AccountSpec> specs) {
    return restoreAccounts(specs, 0);
  }

  /**
   * 同上，再把成交号、单号（持仓号 = 开仓单号）抬到 crm 见过的最大号之上（crm-demo-env-review#4 🔴1）：模拟器丢了数据从 1 重新数，
   * 新成交会和 crm deal_copy 里已有的号撞上，crm 按"已入过"静默跳过、不算佣。floor = crm 见过的最大成交号 / 持仓号 / 资金单 deal 号；只抬不降，0 = 不动。
   * 回 {added, skipped, nextDeal, nextOrder}
   */
  public synchronized Map<String, Object> restoreAccounts(List<AccountSpec> specs, long floor) {
    if (floor < 0) throw new Mt5Error(Mt5Error.PARAMS, "dealFloor 不能是负数");
    for (AccountSpec a : specs) {
      if (a.login() <= 0 || a.group() == null || a.group().isBlank() || a.leverage() < 1 || a.leverage() > 1000 || !Double.isFinite(a.balance())
          || !Double.isFinite(a.credit())) {
        throw new Mt5Error(Mt5Error.PARAMS, "账号 " + a.login() + " 的组 / 杠杆 / 余额不对");
      }
    }
    mod++;
    List<Long> added = new ArrayList<>();
    List<Long> skipped = new ArrayList<>();
    for (AccountSpec a : specs) {
      if (users.containsKey(a.login())) {
        skipped.add(a.login());
        continue;
      }
      if (!catalog.groups.containsKey(a.group())) catalog.addGroup(a.group(), null);
      Model.User u = new Model.User();
      u.login = a.login();
      u.group = a.group();
      u.leverage = a.leverage();
      u.name = a.name() == null ? "" : a.name();
      u.comment = "restored";
      String pw = java.util.UUID.randomUUID() + "Aa1";
      u.passMainHash = hash(pw);
      u.passInvestorHash = hash(pw + "i");
      u.balance = round2(a.balance());
      u.credit = round2(a.credit());
      u.registration = clock.nowServerSeconds();
      users.put(u.login, u);
      if (u.login >= nextLogin) nextLogin = u.login + 1;
      added.add(u.login);
    }
    while (users.containsKey(nextLogin)) nextLogin++;
    if (floor >= nextDeal) nextDeal = floor + 1;
    if (floor >= nextOrder) nextOrder = floor + 1;
    return Map.of("added", added, "skipped", skipped, "nextDeal", nextDeal, "nextOrder", nextOrder);
  }

  /** 成交号、单号是不是落在 crm 见过的号里（下一笔会撞号）：floor 见上；0 = 不比 */
  public synchronized boolean countersBehind(long floor) {
    return floor > 0 && (nextDeal <= floor || nextOrder <= floor);
  }

  /** 这些登录号里模拟器没有的（灌数前的前置检查用） */
  public synchronized List<Long> missingLogins(java.util.Collection<Long> logins) {
    return logins.stream().filter(l -> !users.containsKey(l)).toList();
  }

  // ---------- 账号 ----------

  public synchronized Map<String, Object> userAdd(Long login, String group, Integer leverage, String name, String email,
      String passMain, String passInvestor) {
    return userAdd(login, group, leverage, name, email, passMain, passInvestor, null);
  }

  /** 开户：login 不写或写 0 由模拟器分配，写了就用指定的（已存在回 3004）；comment 是账号备注。 */
  public synchronized Map<String, Object> userAdd(Long login, String group, Integer leverage, String name, String email,
      String passMain, String passInvestor, String comment) {
    mod++;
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
    u.comment = checkComment(comment == null ? "" : comment);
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
    return userUpdate(login, group, leverage, name, null, source);
  }

  public synchronized Map<String, Object> userUpdate(long login, String group, Integer leverage, String name, String comment,
      String source) {
    mod++;
    Model.User u = user(login);
    if (comment != null) u.comment = checkComment(comment);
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
    mod++;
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
    return balance(login, type, amount, comment, checkMargin, source, null);
  }

  /** 余额操作；visibleAfterSeconds > 0 时钱先入账、成交晚 N 秒才出现在查询结果里（模拟延迟成交、对账靠轮询补）。 */
  public synchronized Map<String, Object> balance(long login, int type, double amount, String comment, boolean checkMargin,
      String source, Long visibleAfterSeconds) {
    mod++;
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
    long after = visibleAfterSeconds == null ? 0 : Math.max(0L, visibleAfterSeconds);
    d.visibleAtUtcMs = after <= 0 ? 0 : clock.nowUtc().toEpochMilli() + after * 1000;
    if (d.visibleAtUtcMs == 0) publishDeal(d, source);
    else if ("on_visible".equals(delayedEvents)) pendingEvents.add(d);
    Map<String, Object> answer = new LinkedHashMap<>();
    answer.put("ticket", d.deal);
    return answer;
  }

  // ---------- 交易（客户在 MT5 终端下单，模拟器用 /sim/trade 代替） ----------

  public synchronized Map<String, Object> open(long login, String symbol, String side, double lots, double price) {
    mod++;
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
    d.volume = Math.round(lots * 10000);
    d.price = price;
    deals.add(d);
    publishDeal(d, "trade");
    events.publish("PositionAdd", login, p.toJson(price, 0));
    return d.toJson();
  }

  /** 账户余额（灌演示数据时等划转到账） */
  public synchronized double balanceOf(long login) {
    return user(login).balance;
  }

  /** 这个账号有没有这个登录号（灌演示数据接着灌时用：mt5-sim 重启过，crm 里的账号在模拟器里就没有了） */
  public synchronized boolean hasLogin(long login) {
    return users.containsKey(login);
  }

  /** 这个账号平过几笔仓（ENTRY_OUT 的成交笔数；接着灌时判断交易做过没有） */
  public synchronized int closedTrades(long login) {
    int n = 0;
    for (Model.Deal d : deals) if (d.login == login && d.entry == Model.ENTRY_OUT) n++;
    return n;
  }

  /** 演示成交的默认价格（这个品种还没人交易过、模拟器里没有最新价时用；和灌演示数据的开仓价同一档） */
  static final Map<String, Double> DEMO_PRICES = Map.of("EURUSD", 1.08500, "XAUUSD", 2350.00);

  /**
   * {@code crm demo-trade}（crm-demo-env#4）：给一个账号造 1 笔已平仓（买 lots 手、按 profit 算平仓价，盈亏进余额）+ 1 笔持仓（买 holdLots 手，0 = 不留持仓）。
   * 先把能拒的都拒了再动手（账号不在模拟器、品种不对、没有价格、亏损超过余额、保证金不够），拒了不留任何成交；同一把锁里做完，中间不会插进别的成交。
   * 每执行一次就多 1 笔平仓成交（deal 号递增），crm 按 deal 号去重、一笔只算一次佣金。
   */
  public synchronized Map<String, Object> demoTrade(long login, String symbol, double lots, double profit, double holdLots) {
    if (!users.containsKey(login)) throw new Mt5Error(Mt5Error.NOT_FOUND, "模拟器里没有 MT5 账号 " + login + "（模拟器重启过会清空，见《运维/测试服演示环境》）");
    if (!catalog.symbols.containsKey(symbol)) throw new Mt5Error(Mt5Error.PARAMS, "模拟器里没有品种 " + symbol);
    if (!(lots > 0) || !Double.isFinite(lots) || !(holdLots >= 0) || !Double.isFinite(holdLots) || !Double.isFinite(profit)) {
      throw new Mt5Error(Mt5Error.PARAMS, "手数要大于 0、持仓手数不能是负数、盈亏要是数");
    }
    Double last = lastPrice.containsKey(symbol) ? lastPrice.get(symbol) : DEMO_PRICES.get(symbol);
    if (last == null) throw new Mt5Error(Mt5Error.PARAMS, "品种 " + symbol + " 在模拟器里还没有价格，用 EURUSD 或 XAUUSD");
    double contract = contract(symbol);
    double closePrice = last + profit / (lots * contract);
    Model.User u = user(login);
    if (!(closePrice > 0)) throw new Mt5Error(Mt5Error.PARAMS, "亏损太大：平仓价会小于等于 0，把亏损调小或手数调大");
    if (u.balance + profit < 0) throw new Mt5Error(Mt5Error.NO_MONEY, "亏损 " + round2(-profit) + " 超过账户余额 " + round2(u.balance));
    double free = ((Number) account(login).get("MarginFree")).doubleValue();
    if (marginOf(symbol, lots, last, u.leverage) > free + 1e-9) throw new Mt5Error(Mt5Error.NO_MONEY, "保证金不够开 " + lots + " 手（可用保证金 " + round2(free) + "），先入金或把手数调小");
    if (holdLots > 0 && marginOf(symbol, holdLots, closePrice, u.leverage) > free + profit + 1e-9) {
      throw new Mt5Error(Mt5Error.NO_MONEY, "平仓后保证金不够留 " + holdLots + " 手持仓（可用保证金约 " + round2(free + profit) + "），把持仓手数调小或设 0");
    }
    Map<String, Object> in = open(login, symbol, "buy", lots, last);
    long pos = ((Number) in.get("PositionID")).longValue();
    Map<String, Object> out = close(pos, null, closePrice);
    Map<String, Object> r = new LinkedHashMap<>();
    r.put("login", login);
    r.put("symbol", symbol);
    r.put("closed", Map.of("position", pos, "dealIn", in.get("Deal"), "dealOut", out.get("Deal"), "lots", lots, "priceOpen", last, "priceClose", closePrice,
        "profit", out.get("Profit")));
    if (holdLots > 0) {
      Map<String, Object> hold = open(login, symbol, "buy", holdLots, closePrice);
      r.put("open", Map.of("position", hold.get("PositionID"), "deal", hold.get("Deal"), "lots", holdLots, "price", closePrice));
    }
    r.put("balance", round2(u.balance));
    return r;
  }

  public synchronized boolean hasSymbol(String symbol) {
    return catalog.symbols.containsKey(symbol);
  }

  /** 平仓（lots 为空或等于持仓手数就全平，否则部分平仓）。 */
  public synchronized Map<String, Object> close(long positionId, Double lots, double price) {
    mod++;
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
    d.volume = Math.round(closeLots * 10000);
    d.volumeClosed = d.volume;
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
    mod++;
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
    for (Model.Deal d : sortedVisible()) {
      if ((login == null || d.login == login) && d.time >= from && d.time <= to) out.add(d.toJson());
    }
    return out;
  }

  public synchronized Map<String, Object> deal(long ticket) {
    for (Model.Deal d : sortedVisible()) if (d.deal == ticket) return d.toJson();
    throw new Mt5Error(Mt5Error.NOT_FOUND, "deal 不存在");
  }

  public synchronized List<String> groups() {
    return List.copyOf(catalog.groups.keySet());
  }

  // ---------- 批量接口（技术方案 4.4 第 14～21 项，全部"推断实现"：官方文档或真实测试服核对之前，参数和返回形状照推断写） ----------

  public synchronized int groupTotal() {
    return catalog.groups.size();
  }

  /** 按序号取组（0 起）。 */
  public synchronized Map<String, Object> groupNext(int index) {
    List<Catalog.Group> all = new ArrayList<>(catalog.groups.values());
    if (index < 0 || index >= all.size()) throw new Mt5Error(Mt5Error.NOT_FOUND, "没有这个序号的组：" + index);
    return all.get(index).toJson();
  }

  public synchronized Map<String, Object> groupGet(String name) {
    return catalog.group(name).toJson();
  }

  public synchronized int symbolTotal() {
    return catalog.symbols.size();
  }

  public synchronized Map<String, Object> symbolNext(int index) {
    List<Catalog.Symbol> all = new ArrayList<>(catalog.symbols.values());
    if (index < 0 || index >= all.size()) throw new Mt5Error(Mt5Error.NOT_FOUND, "没有这个序号的品种：" + index);
    return all.get(index).toJson();
  }

  /** 组里某个品种的设置（覆盖点差、代理佣金）；组里没单独设置时返回 0。 */
  public synchronized Map<String, Object> symbolGetGroup(String symbol, String group) {
    Catalog.GroupSymbol gs = catalog.groupSymbol(group, symbol, false);
    return (gs == null ? new Catalog.GroupSymbol() : gs).toJson(group, symbol);
  }

  /** MT5 后台直接删掉的账号（{@link #deleteUsers}），{@link #undeleteUsers} 原样放回 */
  private final Map<Long, Model.User> deleted = new LinkedHashMap<>();

  /**
   * 模拟"MT5 后台直接删账号"（crm-a-batch#3，同步基线确认流程的 e2e）：这些登录号从模拟器里拿掉（Web API 上查不到了），原样留一份给 {@link #undeleteUsers}；
   * 持仓、成交不动。没有的登录号跳过。返回删掉的登录号
   */
  public synchronized List<Long> deleteUsers(List<Long> logins) {
    List<Long> out = new ArrayList<>();
    for (long l : logins) {
      Model.User u = users.remove(l);
      if (u != null) {
        deleted.put(l, u);
        out.add(l);
      }
    }
    return out;
  }

  /** 把 {@link #deleteUsers} 删掉的账号原样放回（这期间同号又开了的不动）；返回放回的登录号 */
  public synchronized List<Long> undeleteUsers(List<Long> logins) {
    List<Long> out = new ArrayList<>();
    for (long l : logins) {
      Model.User u = deleted.remove(l);
      if (u != null && !users.containsKey(l)) {
        users.put(l, u);
        out.add(l);
      }
    }
    return out;
  }

  /** 按组掩码取登录号（升序）。 */
  public synchronized List<Long> userLogins(String mask) {
    if (mask == null || mask.isBlank()) throw new Mt5Error(Mt5Error.PARAMS, "group 必填");
    List<Long> out = new ArrayList<>();
    for (Model.User u : users.values()) if (Catalog.maskMatches(mask, u.group)) out.add(u.login);
    out.sort(null);
    return out;
  }

  /** 批量取账号，每批最多 {@link #BATCH_MAX} 个【推断】；不存在的登录号跳过。 */
  public synchronized List<Map<String, Object>> userGetBatch(List<Long> logins) {
    checkBatch(logins);
    List<Map<String, Object>> out = new ArrayList<>();
    for (long l : logins) {
      Model.User u = users.get(l);
      if (u != null) out.add(u.toJson());
    }
    return out;
  }

  public synchronized List<Map<String, Object>> accountGetBatch(List<Long> logins) {
    checkBatch(logins);
    List<Map<String, Object>> out = new ArrayList<>();
    for (long l : logins) if (users.containsKey(l)) out.add(account(l));
    return out;
  }

  /** 按组掩码 + 服务器时间段拉成交；组按 {@link #maskMode} 的语义比较。 */
  public synchronized List<Map<String, Object>> dealGetBatch(String mask, long from, long to) {
    if (mask == null || mask.isBlank()) throw new Mt5Error(Mt5Error.PARAMS, "group 必填");
    if (from > to) throw new Mt5Error(Mt5Error.PARAMS, "from 不能大于 to");
    List<Map<String, Object>> out = new ArrayList<>();
    List<Model.Deal> visible = sortedVisible();
    if ("time_only".equals(batchPaging)) visible.sort(java.util.Comparator.<Model.Deal>comparingLong(x -> x.time).thenComparingLong(x -> x.deal));
    for (Model.Deal d : visible) {
      if (d.time < from || d.time > to) continue;
      Model.User u = users.get(d.login);
      String g = "at_deal".equals(maskMode) ? d.group : (u == null ? "" : u.group);
      if (Catalog.maskMatches(mask, g)) out.add(d.toJson());
    }
    return out;
  }

  public static final int BATCH_MAX = 500;
  /** deal/get_batch 一次最多返回的笔数【推断，T5 实测】。 */
  public static final int BATCH_DEALS_MAX = 1000;

  public synchronized void setBatchPaging(String mode) {
    mod++;
    if (!"time_only".equals(mode) && !"offset".equals(mode)) throw new Mt5Error(Mt5Error.PARAMS, "mode 只能是 time_only 或 offset");
    batchPaging = mode;
  }

  public synchronized String batchPaging() {
    return batchPaging;
  }

  public synchronized void setDelayedEvents(String mode) {
    mod++;
    if (!"never".equals(mode) && !"on_visible".equals(mode)) throw new Mt5Error(Mt5Error.PARAMS, "mode 只能是 never 或 on_visible");
    delayedEvents = mode;
  }

  public synchronized String delayedEvents() {
    return delayedEvents;
  }

  /** 把已经到点可见、登记了要推的成交推出去（每次 /api/ 调用和拉事件前调一次）。 */
  public synchronized void flushDueEvents() {
    if (pendingEvents.isEmpty()) return;
    long now = clock.nowUtc().toEpochMilli();
    for (var it = pendingEvents.iterator(); it.hasNext(); ) {
      Model.Deal d = it.next();
      if (d.visibleAtUtcMs > now) continue;
      it.remove();
      if (deals.contains(d)) publishDeal(d, "sim");
    }
  }

  private static void checkBatch(List<Long> logins) {
    if (logins == null || logins.isEmpty()) throw new Mt5Error(Mt5Error.PARAMS, "login 必填");
    if (logins.size() > BATCH_MAX) throw new Mt5Error(Mt5Error.PARAMS, "一批最多 " + BATCH_MAX + " 个");
  }

  // ---------- 品种和组（/sim/ 控制） ----------

  public synchronized Map<String, Object> putSymbol(String name, String path, Double contractSize, Double tickValue, Integer digits,
      String currencyProfit) {
    mod++;
    return catalog.putSymbol(name, path, contractSize, tickValue, digits, currencyProfit).toJson();
  }

  public synchronized void removeSymbol(String name) {
    mod++;
    catalog.removeSymbol(name);
  }

  public synchronized Map<String, Object> addGroup(String name, String currency) {
    mod++;
    return catalog.addGroup(name, currency).toJson();
  }

  public synchronized void removeGroup(String name) {
    mod++;
    for (Model.User u : users.values()) if (u.group.equals(name)) throw new Mt5Error(Mt5Error.PARAMS, "组里还有账号：" + name);
    catalog.removeGroup(name);
  }

  public synchronized Map<String, Object> setGroupSymbol(String group, String symbol, Integer spreadDiff, Double commAgent) {
    mod++;
    Catalog.GroupSymbol gs = catalog.groupSymbol(group, symbol, true);
    if (spreadDiff != null) gs.spreadDiff = spreadDiff;
    if (commAgent != null) gs.commAgent = commAgent;
    events.publish("GroupUpdate", 0, catalog.group(group).toJson());
    return gs.toJson(group, symbol);
  }

  public synchronized void setMaskMode(String mode) {
    mod++;
    if (!"current".equals(mode) && !"at_deal".equals(mode)) throw new Mt5Error(Mt5Error.PARAMS, "mode 只能是 current 或 at_deal");
    maskMode = mode;
  }

  public synchronized String maskMode() {
    return maskMode;
  }

  // ---------- 直接造成交（/sim/deals，技术方案 12.3 第 3 类） ----------

  /** 造一笔成交的参数；null 的用默认值。 */
  public record DealSpec(Long deal, long login, Integer action, Integer entry, String symbol, Long volume, Long volumeClosed,
      Double price, Double profit, String comment, Long timeServer, Long positionId, String group, Long visibleAfterSeconds) {}

  /**
   * 直接插入一笔成交：可以指定 deal 号（号可以比已有的小，模拟"号不按时间递增"）、成交时间（服务器时间秒，可以落在已拉过的时间段里，
   * 模拟"事后插入"）、Entry（IN / OUT / INOUT / OUT_BY）、晚 N 秒才查得到。只记成交，不改余额和持仓。
   */
  public synchronized Map<String, Object> insertDeal(DealSpec s) {
    mod++;
    Model.User u = user(s.login());
    if (s.symbol() != null && !s.symbol().isEmpty()) catalog.symbol(s.symbol());
    Model.Deal d = new Model.Deal();
    if (s.deal() != null) {
      for (Model.Deal x : deals) if (x.deal == s.deal()) throw new Mt5Error(Mt5Error.PARAMS, "deal 号已存在：" + s.deal());
      d.deal = s.deal();
      nextDeal = Math.max(nextDeal, s.deal() + 1);
    } else {
      d.deal = nextDeal++;
    }
    d.order = nextOrder++;
    d.login = s.login();
    d.action = s.action() == null ? Model.DEAL_BUY : s.action();
    d.entry = s.entry() == null ? Model.ENTRY_OUT : s.entry();
    if (d.entry < Model.ENTRY_IN || d.entry > Model.ENTRY_OUT_BY) throw new Mt5Error(Mt5Error.PARAMS, "entry 只能是 0～3");
    d.symbol = s.symbol() == null ? "" : s.symbol();
    d.volume = s.volume() == null ? 10000 : s.volume();
    d.volumeClosed = s.volumeClosed() != null ? s.volumeClosed() : (d.entry == Model.ENTRY_IN ? 0 : d.volume);
    if (d.volume < 0 || d.volumeClosed < 0) throw new Mt5Error(Mt5Error.PARAMS, "volume 不能是负数");
    d.price = s.price() == null ? 0 : s.price();
    d.profit = s.profit() == null ? 0 : round2(s.profit());
    d.comment = checkComment(s.comment() == null ? "" : s.comment());
    d.positionId = s.positionId() == null ? d.order : s.positionId();
    d.group = s.group() == null ? u.group : s.group();
    d.time = s.timeServer() == null ? clock.nowServerSeconds() : s.timeServer();
    d.timeMsc = d.time * 1000;
    long after = s.visibleAfterSeconds() == null ? 0 : s.visibleAfterSeconds();
    d.visibleAtUtcMs = after <= 0 ? 0 : clock.nowUtc().toEpochMilli() + after * 1000;
    deals.add(d);
    if (d.visibleAtUtcMs == 0) publishDeal(d, "sim");
    else if ("on_visible".equals(delayedEvents)) pendingEvents.add(d);
    return d.toJson();
  }

  /** 同一秒造 count 笔平仓成交（测 1,001 笔同秒时的分页和不漏不重）。 */
  public synchronized List<Long> insertDeals(long login, int count, String symbol, Long timeServer) {
    if (count < 1 || count > 100_000) throw new Mt5Error(Mt5Error.PARAMS, "count 要在 1～100000");
    long t = timeServer == null ? clock.nowServerSeconds() : timeServer;
    List<Long> out = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      var m = insertDeal(new DealSpec(null, login, Model.DEAL_SELL, Model.ENTRY_OUT, symbol, 10000L, null, 1.0, 0.0, null, t, null, null, null));
      out.add((Long) m.get("Deal"));
    }
    return out;
  }

  /** 事后改一笔成交（量、盈亏、备注、时间）。 */
  public synchronized Map<String, Object> editDeal(long ticket, Long volume, Double profit, String comment, Long timeServer) {
    mod++;
    Model.Deal d = findDeal(ticket);
    if (volume != null) d.volume = volume;
    if (profit != null) d.profit = round2(profit);
    if (comment != null) d.comment = checkComment(comment);
    if (timeServer != null) {
      d.time = timeServer;
      d.timeMsc = timeServer * 1000;
    }
    Map<String, Object> payload = d.toJson();
    payload.put("Source", "manager");
    events.publish("DealUpdate", d.login, payload);
    return d.toJson();
  }

  /** 事后删一笔成交。 */
  public synchronized void deleteDeal(long ticket) {
    mod++;
    Model.Deal d = findDeal(ticket);
    deals.remove(d);
    Map<String, Object> payload = d.toJson();
    payload.put("Source", "manager");
    events.publish("DealDelete", d.login, payload);
  }

  private Model.Deal findDeal(long ticket) {
    for (Model.Deal d : deals) if (d.deal == ticket) return d;
    throw new Mt5Error(Mt5Error.NOT_FOUND, "deal 不存在");
  }

  /** 现在查得到的成交，按 deal 号升序。 */
  private List<Model.Deal> sortedVisible() {
    long now = clock.nowUtc().toEpochMilli();
    List<Model.Deal> out = new ArrayList<>();
    for (Model.Deal d : deals) if (d.visibleAtUtcMs <= now) out.add(d);
    out.sort(java.util.Comparator.comparingLong(x -> x.deal));
    return out;
  }

  // ---------- 内部 ----------

  private Model.User user(long login) {
    Model.User u = users.get(login);
    if (u == null) throw new Mt5Error(Mt5Error.NOT_FOUND, "账号不存在");
    return u;
  }

  private void requireGroup(String group) {
    if (group == null || !catalog.groups.containsKey(group)) throw new Mt5Error(Mt5Error.PARAMS, "组不存在：" + group);
  }

  private double contract(String symbol) {
    return catalog.symbol(symbol).contractSize;
  }

  private static String checkComment(String c) {
    if (c.length() > COMMENT_MAX) throw new Mt5Error(Mt5Error.PARAMS, "备注最多 " + COMMENT_MAX + " 个字符");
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
    d.group = user(login).group;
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
