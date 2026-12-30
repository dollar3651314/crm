package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.LoginOnly;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.common.guard.NonProductionOnly;
import app.crm.common.guard.ProductionGuard;
import app.crm.mtsync.api.SimTradeTargets;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 后台"测试环境"页的接口（crm-sim-console#1）：测试经理（超管）自己点"模拟入金""模拟一笔交易"等，不再找 Amos 上服务器执行
 * {@code sudo crm topup-sim / demo-trade}。crm-app 经 compose 内网调 mt5-sim 的 /sim/ 控制接口（{@link SimConsoleClient}），不经过宿主机。
 * <ul>
 *   <li>生产三道（同 {@link SimMailboxController}）：① 类上的非生产 profile，生产配置根本不注册（请求 404）；② {@link NonProductionOnly}：万一注册了，
 *       ProductionGuard 拒绝启动；③ 方法里再按 {@link ProductionGuard#isProduction} 判一次，生产一律 404。生产编排里也没有 mt5-sim。</li>
 *   <li>只有超管（角色 sa）能用：非超管哪怕有全部权限点也 403，并记一条"越权访问"，不碰模拟器。</li>
 *   <li>参数核对和提示原文和 deploy/crm 的 {@code topup-sim}、{@code demo-trade} 一致（{@code SimConsoleTest} 逐条核对两边的原文）；参数不对 400，
 *       不碰模拟器、不记审计。客户不存在、没有 MT5 账号、有几个账号、账号没有归属客户：在 crm 这边就拒，不发给模拟器。</li>
 *   <li>参数核过的每次操作记一条审计"模拟器操作"（谁、几点、做什么、参数、成功没有、结果第一行），拒了也记（结果写拒的原因）。</li>
 *   <li>每次操作回 {@code {ok, text, simStatus, raw}}：text 是给人看的结果（和命令行同样的说法），raw 是模拟器回的原文（截 4000 字）。</li>
 * </ul>
 */
@RestController
@Profile(ProductionGuard.NON_PROD)
@NonProductionOnly
class SimConsoleController {
  static final String ACTION = "模拟器操作";
  static final String BASE = "/api/admin/sim-console";
  static final int RAW_MAX = 4000;
  /**
   * 给前端看的模拟器原始回复只抄这些字段（crm-sim-console#2，#260 审查 🟡4：以前整段回复原样给前端，模拟器以后多回什么都会漏出去）。
   * 路径用 . 分层；模拟器回错时只给 retcode、message。各操作另有自己的一份
   */
  static final String[] RAW_ERROR = {"retcode", "message"};
  static final String[] RAW_TOPUP_EVENT = {"retcode", "answer.eventId", "answer.status", "answer.response"};
  static final String[] RAW_PAUSE = {"retcode", "answer.paused", "answer.was"};
  static final String[] RAW_TRADE = {"retcode", "answer.login", "answer.symbol", "answer.closed.position", "answer.closed.dealIn", "answer.closed.dealOut",
      "answer.closed.lots", "answer.closed.priceOpen", "answer.closed.priceClose", "answer.closed.profit", "answer.open.position", "answer.open.deal",
      "answer.open.lots", "answer.open.price", "answer.balance"};
  static final String[] RAW_DEAL = {"retcode", "message", "answer.Deal", "answer.Login", "answer.Symbol", "answer.Volume", "answer.Profit"};
  /** 查看某笔成交（只读）给前端的字段：成交号、类型（买卖 / 开平）、登录号、品种、手数（Volume / 10000）、盈亏、时间 */
  static final String[] RAW_DEAL_VIEW = {"retcode", "message", "answer.Deal", "answer.Action", "answer.Entry", "answer.Login", "answer.Symbol", "answer.Volume",
      "answer.Profit", "answer.Time"};
  /** 回调响应体（crm-app 回给模拟器的）在 raw 里最多留这么多字 */
  static final int RAW_RESPONSE_MAX = 300;

  // —— 参数不对的提示（和 deploy/crm 同一句；SimConsoleTest 核对 deploy/crm 里有这些原文）——
  static final String MSG_TARGET = "客户号是 C 开头的 12 位（门户右上角、后台客户列表里的客户号，带空格也行），MT5 登录号只能是数字";
  static final String MSG_SYMBOL = "品种只能是字母、数字、点和下划线，例如 EURUSD、XAUUSD";
  static final String MSG_LOTS = "平仓那笔的手数要在 0.01～100 之间（最多 2 位小数），例如 0.10";
  static final String MSG_HOLD = "持仓手数要在 0～100 之间（最多 2 位小数；0 = 不留持仓）";
  static final String MSG_PROFIT = "平仓盈亏要是金额（最多 2 位小数，亏损写负数，绝对值不超过 1,000,000），例如 25.00 或 -12.5";
  static final String MSG_DEPOSIT_NO = "客户号只能是字母和数字（门户右上角、后台客户列表里的客户号）";
  static final String MSG_AMOUNT = "金额要是大于 0 的数字（最多 6 位小数），例如 1000 或 250.5";
  static final String MSG_EVENT = "事件号是 evt_ 开头的一串字母数字";
  static final String MSG_REPLAY_AMOUNT = "要是大于 0 的数字（最多 6 位小数），例如 20 或 10.5";
  static final String MSG_CHAIN = "链只认 TRC20、ERC20、BSC";
  static final String MSG_DEAL = "成交号只能是数字（模拟一笔交易的结果、后台\"佣金与日结 › 佣金明细\"里有）";
  static final String MSG_DEAL_LOTS = "手数要在 0.01～100 之间（最多 2 位小数），例如 0.10";
  static final String MSG_PAUSED = "paused 要是 true 或 false";

  // —— crm 这边拒的（和 deploy/crm 同一句，%s / %d 处是变量）——
  static final String NO_LOGIN = "✗ crm 里没有 MT5 登录号 %s（门户\"账户\"页、后台客户详情里能看到登录号）";
  static final String NO_CUSTOMER = "✗ 没有客户 %s（客户号在门户右上角、后台客户列表里）";
  static final String NO_ACCOUNT = "✗ 客户 %s 还没有 MT5 账号：先在门户\"账户\"页开一个（或后台代开），再造成交";
  static final String MANY_ACCOUNTS = "✗ 客户 %s 有 %d 个 MT5 账号，用登录号指定是哪一个：%s";
  static final String NO_OWNER = "✗ MT5 账号 %s 在 crm 里没有归属客户（对不上的账号），不造成交";
  static final String SIM_DOWN = "✗ 连不上 MT5 模拟器（mt5-sim 没起或正在重启）：什么都没发。稍后再试；还不行请运维看 mt5-sim 容器";

  private static final Pattern LOGIN = Pattern.compile("[1-9][0-9]{0,18}");
  private static final Pattern OLD_NO = Pattern.compile("KH-[0-9]{6}-[0-9]{6,9}");
  private static final Pattern NEW_NO = Pattern.compile("C[0-9A-HJKMNP-TV-Z]{11}");
  private static final Pattern SYMBOL = Pattern.compile("[A-Za-z0-9._]{1,32}");
  private static final Pattern LOTS = Pattern.compile("[0-9]{1,3}(\\.[0-9]{1,2})?");
  private static final Pattern PROFIT = Pattern.compile("-?[0-9]{1,7}(\\.[0-9]{1,2})?");
  private static final Pattern AMOUNT = Pattern.compile("[0-9]{1,9}(\\.[0-9]{1,6})?");
  private static final Pattern EVENT = Pattern.compile("evt_[A-Za-z0-9]{1,64}");
  private static final Pattern DEAL = Pattern.compile("[1-9][0-9]{0,17}");
  private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
  private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

  private final SimConsoleClient client;
  private final SimTradeTargets targets;
  private final Audit audit;
  private final boolean production;

  SimConsoleController(SimConsoleClient client, SimTradeTargets targets, Audit audit, Environment env) {
    this.client = client;
    this.targets = targets;
    this.audit = audit;
    this.production = ProductionGuard.isProduction(env);
  }

  /** 这个环境有没有"测试环境"页（"我是谁"给前端决定显不显示菜单）：只在非生产 */
  boolean enabled() {
    return !production;
  }

  /** 一次操作的结果 */
  record Outcome(boolean ok, List<String> lines, Integer simStatus, JsonNode raw) {
    static Outcome refused(String line) {
      return new Outcome(false, List.of(line), null, null);
    }
  }

  // ———————————————————————————— 接口 ————————————————————————————

  /** 模拟器状态（GET /sim/topup） */
  @LoginOnly
  @GetMapping(BASE)
  Map<String, Object> status(HttpServletRequest req) {
    gate(req, "GET " + BASE);
    SimConsoleClient.Reply r = client.call("GET", "/sim/topup", null);
    Outcome o;
    if (!r.reached()) o = new Outcome(false, List.of(SIM_DOWN), null, null);
    else if (r.status() != 200) o = new Outcome(false, List.of("✗ 读不到模拟器状态（" + r.status() + "）"), r.status(), pick(r.body(), RAW_ERROR));
    else {
      JsonNode a = r.body().path("answer");
      List<String> l = new ArrayList<>();
      l.add("TopUP 模拟器：" + (a.path("running").asBoolean(false) ? "在跑" : "没起（.env 里没有 CRM_TOPUP_SIM_KEY / CRM_TOPUP_SIM_SECRET？等下一次 crm update 补上）"));
      if (a.path("paused").asBoolean(false)) l.add("⚠ 暂停服务中（crm 调 TopUP 都是 503）：恢复点本页\"恢复 TopUP\"");
      l.add("到账 " + a.path("deposits").size() + " 笔、打款 " + a.path("payouts").size() + " 笔；最近的回调：");
      JsonNode d = a.path("deliveries");
      for (int i = Math.max(0, d.size() - 5); i < d.size(); i++) {
        JsonNode x = d.get(i);
        l.add("  " + x.path("type").asString("") + " " + x.path("eventId").asString("") + " → crm-app 回 " + x.path("status").asString(""));
      }
      o = new Outcome(true, l, 200, statusRaw(a));
    }
    // GET 只读、不改模拟器：不记操作审计（crm-sim-console#2，#260 审查 🟡3）；越权访问照样在 gate 里记
    Map<String, Object> out = reply(o);
    out.put("available", r.reached() && r.status() == 200);
    out.put("running", r.reached() && r.body().path("answer").path("running").asBoolean(false));
    out.put("paused", r.reached() && r.body().path("answer").path("paused").asBoolean(false));
    return out;
  }

  /** 模拟入金：{customerNo, amount, chain?=TRC20} → POST /sim/topup/deposit */
  @LoginOnly
  @PostMapping(BASE + "/deposit")
  Map<String, Object> deposit(@RequestBody(required = false) Map<String, Object> b, HttpServletRequest req) {
    AdminContext ctx = gate(req, "POST " + BASE + "/deposit");
    String no = customerNo(str(b, "customerNo"));
    if (no == null) throw bad(MSG_DEPOSIT_NO);
    String amount = str(b, "amount");
    if (amount == null || !AMOUNT.matcher(amount).matches() || new BigDecimal(amount).signum() <= 0) throw bad(MSG_AMOUNT);
    String chain = str(b, "chain") == null ? "TRC20" : str(b, "chain").toUpperCase(Locale.ROOT);
    if (!List.of("TRC20", "ERC20", "BSC").contains(chain)) throw bad(MSG_CHAIN);
    String params = "客户 " + no + "，" + amount + " USDT，" + chain;
    if (targets.byCustomerNo(no).isEmpty()) return done(ctx, "模拟入金", params, Outcome.refused(NO_CUSTOMER.formatted(no)));
    SimConsoleClient.Reply r = client.call("POST", "/sim/topup/deposit", Map.of("customerId", no, "amount", amount, "chain", chain));
    Outcome o;
    if (!r.reached()) o = Outcome.refused(SIM_DOWN);
    else if (r.status() != 200) o = new Outcome(false, List.of("✗ 模拟器没发（" + r.status() + "）：" + r.body().path("message").asString("")), r.status(), pick(r.body(), RAW_ERROR));
    else {
      JsonNode d = r.body().path("answer");
      int st = d.path("status").asInt(0);
      List<String> l = new ArrayList<>();
      if (st == 200) l.add("✓ 已发到账回调，crm-app 收下了（" + amount + " USDT，" + chain + "）：刷新门户看钱包余额");
      else l.add("✗ 已发到账回调，crm-app 回 " + st + "：" + cut(d.path("response").asString(""), 300));
      l.add("  事件号 " + d.path("eventId").asString("") + "（造\"回调重放\"：在本页\"回调重放\"填这个事件号）");
      o = new Outcome(st == 200, l, 200, topupRaw(r.body()));
    }
    return done(ctx, "模拟入金", params, o);
  }

  /** 回调重放：{eventId, amount?} → POST /sim/topup/replay */
  @LoginOnly
  @PostMapping(BASE + "/replay")
  Map<String, Object> replay(@RequestBody(required = false) Map<String, Object> b, HttpServletRequest req) {
    AdminContext ctx = gate(req, "POST " + BASE + "/replay");
    String evt = str(b, "eventId");
    if (evt == null || !EVENT.matcher(evt).matches()) throw bad(MSG_EVENT + "（本页\"模拟器状态\"的\"最近的回调\"、模拟入金的结果里有）");
    String amount = str(b, "amount");
    if (amount != null && (!AMOUNT.matcher(amount).matches() || new BigDecimal(amount).signum() <= 0)) throw bad("换的金额" + MSG_REPLAY_AMOUNT);
    String params = "事件号 " + evt + (amount == null ? "，原样" : "，换成 " + amount + " USDT");
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("eventId", evt);
    if (amount != null) body.put("amount", amount);
    SimConsoleClient.Reply r = client.call("POST", "/sim/topup/replay", body);
    Outcome o;
    if (!r.reached()) o = Outcome.refused(SIM_DOWN);
    else if (r.status() != 200) o = new Outcome(false, List.of("✗ 模拟器没发（" + r.status() + "）：" + r.body().path("message").asString("")), r.status(), pick(r.body(), RAW_ERROR));
    else {
      JsonNode d = r.body().path("answer");
      int st = d.path("status").asInt(0);
      List<String> l = new ArrayList<>();
      if (amount != null) l.add("已把到账回调 " + evt + " 换成金额 " + amount + " USDT 再发一次（同一事件号不同金额：crm 不再入账，记\"金额不一致\"进后台\"资金管理 › 入金回调待财务\"）：");
      else l.add("已把到账回调 " + evt + " 原样再发一次（回调重放：crm 应当只入账一次，钱包余额不变、不再发通知）：");
      l.add("  事件号 " + d.path("eventId").asString(""));
      String res = cut(d.path("response").asString(""), 300);
      l.add(st == 200 ? "✓ crm-app 收下了（HTTP 200）：" + res : "✗ crm-app 回 " + st + "：" + res);
      o = new Outcome(st == 200, l, 200, topupRaw(r.body()));
    }
    return done(ctx, "回调重放", params, o);
  }

  /** TopUP 暂停 / 恢复：{paused: true | false} → POST /sim/topup/pause */
  @LoginOnly
  @PostMapping(BASE + "/pause")
  Map<String, Object> pause(@RequestBody(required = false) Map<String, Object> b, HttpServletRequest req) {
    AdminContext ctx = gate(req, "POST " + BASE + "/pause");
    Object v = b == null ? null : b.get("paused");
    if (!(v instanceof Boolean on)) throw bad(MSG_PAUSED);
    SimConsoleClient.Reply r = client.call("POST", "/sim/topup/pause", Map.of("paused", on));
    Outcome o;
    if (!r.reached()) o = Outcome.refused(SIM_DOWN);
    else if (r.status() != 200) o = new Outcome(false, List.of("✗ 模拟器没改（" + r.status() + "）：" + r.body().path("message").asString("")), r.status(), pick(r.body(), RAW_ERROR));
    else if (on) {
      o = new Outcome(true, List.of("✓ TopUP 模拟器已暂停服务：crm 调 TopUP 一律收到 503 service_unavailable（取入金地址、打款、查到账、查付款都不通；到账、打款完成的回调照发）。",
          "  门户入金页取新地址会提示\"入金地址暂时取不到，请稍后重试\"；测完一定要恢复：点本页\"恢复 TopUP\"（模拟器重启后仍是暂停的）"), 200, pick(r.body(), RAW_PAUSE));
    } else o = new Outcome(true, List.of("✓ TopUP 模拟器已恢复服务"), 200, pick(r.body(), RAW_PAUSE));
    return done(ctx, on ? "TopUP 暂停" : "TopUP 恢复", on ? "暂停" : "恢复", o);
  }

  /** 模拟一笔交易：{target: 客户号 | MT5 登录号, symbol?, lots?, profit?, holdLots?} → POST /sim/demo/trade */
  @LoginOnly
  @PostMapping(BASE + "/trade")
  Map<String, Object> trade(@RequestBody(required = false) Map<String, Object> b, HttpServletRequest req) {
    AdminContext ctx = gate(req, "POST " + BASE + "/trade");
    String target = str(b, "target") == null ? null : str(b, "target").replace(" ", "").toUpperCase(Locale.ROOT);
    if (target == null) throw bad(MSG_TARGET);
    boolean byLogin = LOGIN.matcher(target).matches();
    if (!byLogin && !OLD_NO.matcher(target).matches()) {
      target = target.replace("-", "").replace('O', '0').replace('I', '1').replace('L', '1');
      if (!NEW_NO.matcher(target).matches()) throw bad(MSG_TARGET);
    }
    String symbol = orDefault(str(b, "symbol"), "EURUSD");
    if (!SYMBOL.matcher(symbol).matches()) throw bad(MSG_SYMBOL);
    String lots = orDefault(str(b, "lots"), "0.10");
    if (!LOTS.matcher(lots).matches() || new BigDecimal(lots).signum() <= 0 || new BigDecimal(lots).compareTo(HUNDRED) > 0) throw bad(MSG_LOTS);
    String hold = orDefault(str(b, "holdLots"), "0.10");
    if (!LOTS.matcher(hold).matches() || new BigDecimal(hold).compareTo(HUNDRED) > 0) throw bad(MSG_HOLD);
    String profit = orDefault(str(b, "profit"), "25.00");
    if (!PROFIT.matcher(profit).matches() || new BigDecimal(profit).abs().compareTo(MILLION) > 0) throw bad(MSG_PROFIT);
    String params = (byLogin ? "MT5 登录号 " : "客户 ") + target + "，" + symbol + " " + lots + " 手，盈亏 " + profit + "，持仓 " + hold + " 手";

    List<SimTradeTargets.Target> rows;
    if (byLogin) {
      long login;
      try {
        login = Long.parseLong(target);
      } catch (NumberFormatException e) {
        return done(ctx, "模拟一笔交易", params, Outcome.refused(NO_LOGIN.formatted(target)));
      }
      rows = targets.byLogin(login);
      if (rows.size() != 1) return done(ctx, "模拟一笔交易", params, Outcome.refused(NO_LOGIN.formatted(target)));
    } else {
      rows = targets.byCustomerNo(target);
      if (rows.isEmpty()) return done(ctx, "模拟一笔交易", params, Outcome.refused(NO_CUSTOMER.formatted(target)));
      if (rows.size() == 1 && rows.get(0).login() == null) return done(ctx, "模拟一笔交易", params, Outcome.refused(NO_ACCOUNT.formatted(target)));
      if (rows.size() > 1) {
        String all = rows.stream().map(t -> String.valueOf(t.login())).collect(Collectors.joining(" "));
        return done(ctx, "模拟一笔交易", params, Outcome.refused(MANY_ACCOUNTS.formatted(target, rows.size(), all)));
      }
    }
    SimTradeTargets.Target t = rows.get(0);
    if (t.customerNo() == null) return done(ctx, "模拟一笔交易", params, Outcome.refused(NO_OWNER.formatted(t.login())));

    Map<String, Object> body = new LinkedHashMap<>();
    body.put("login", String.valueOf(t.login()));
    body.put("symbol", symbol);
    body.put("lots", lots);
    body.put("profit", profit);
    body.put("holdLots", hold);
    SimConsoleClient.Reply r = client.call("POST", "/sim/demo/trade", body);
    Outcome o;
    if (!r.reached()) o = Outcome.refused(SIM_DOWN);
    else if (r.status() != 200) o = new Outcome(false, List.of("✗ 没有造（模拟器回 " + r.status() + "）：" + r.body().path("message").asString("")), r.status(), pick(r.body(), RAW_ERROR));
    else {
      JsonNode a = r.body().path("answer");
      JsonNode c = a.path("closed");
      JsonNode open = a.path("open");
      List<String> l = new ArrayList<>();
      l.add("✓ 已在 MT5 模拟器里给客户 " + t.customerNo() + "（MT5 登录号 " + a.path("login").asString("") + "）造好成交：");
      l.add(String.format(Locale.ROOT, "  已平仓：%s 买 %s 手，开 %.5f → 平 %.5f，盈亏 %+.2f（成交号 %s、%s）", a.path("symbol").asString(""), c.path("lots").asString(""),
          c.path("priceOpen").asDouble(0), c.path("priceClose").asDouble(0), c.path("profit").asDouble(0), c.path("dealIn").asString(""), c.path("dealOut").asString("")));
      if (open.isObject()) {
        l.add(String.format(Locale.ROOT, "  持仓：%s 买 %s 手 @ %.5f（持仓号 %s）", a.path("symbol").asString(""), open.path("lots").asString(""), open.path("price").asDouble(0),
            open.path("position").asString("")));
      } else l.add("  持仓：没留（持仓手数 0）");
      l.add(String.format(Locale.ROOT, "  MT5 余额：%.2f", a.path("balance").asDouble(0)));
      l.add("门户\"账户\"页的净值、持仓数马上是新的；余额列 crm 每 10 分钟同步一次（急的话后台\"MT5\"页点\"立即同步\"）。");
      if (t.hasParentIb()) {
        l.add("这个客户有上级 IB：平仓那笔几分钟后出佣金明细（crm-app 每 5 分钟算一轮、只算 2 分钟前的成交），IB 门户\"佣金\"页、后台\"佣金与日结 › 佣金明细\"按成交号 "
            + c.path("dealOut").asString("") + " 查。");
      } else l.add("这个客户没有上级 IB：不产生佣金。");
      l.add("再点一次会再多 1 笔平仓成交（新成交号），已算过的成交不会重复算佣金。");
      o = new Outcome(true, l, 200, pick(r.body(), RAW_TRADE));
    }
    return done(ctx, "模拟一笔交易", params, o);
  }

  /** 改模拟器里某笔成交的手数（验收 R7 的 Z3：成交事后被改）：{deal, lots} → PATCH /sim/deals/{deal}（volume = 手数 × 10000） */
  @LoginOnly
  @PostMapping(BASE + "/deal-lots")
  Map<String, Object> dealLots(@RequestBody(required = false) Map<String, Object> b, HttpServletRequest req) {
    AdminContext ctx = gate(req, "POST " + BASE + "/deal-lots");
    String deal = str(b, "deal");
    if (deal == null || !DEAL.matcher(deal).matches()) throw bad(MSG_DEAL);
    String lots = str(b, "lots");
    if (lots == null || !LOTS.matcher(lots).matches() || new BigDecimal(lots).signum() <= 0 || new BigDecimal(lots).compareTo(HUNDRED) > 0) throw bad(MSG_DEAL_LOTS);
    long volume = new BigDecimal(lots).multiply(BigDecimal.valueOf(10_000)).longValueExact();
    String params = "成交号 " + deal + "，手数改成 " + lots;
    SimConsoleClient.Reply r = client.call("PATCH", "/sim/deals/" + deal, Map.of("volume", volume));
    Outcome o;
    String retcode = r.body() == null ? "" : r.body().path("retcode").asString("");
    if (!r.reached()) o = Outcome.refused(SIM_DOWN);
    else if (r.status() != 200 || !retcode.startsWith("0 ")) {
      o = new Outcome(false, List.of("✗ 没改（模拟器回 " + r.status() + " " + retcode + "）：" + r.body().path("message").asString("")), r.status(), pick(r.body(), RAW_ERROR));
    } else {
      o = new Outcome(true, List.of("✓ 已把模拟器里成交 " + deal + " 的手数改成 " + lots + "（模拟器发了一条成交修改事件 DealUpdate）",
          "crm 下一轮 MT5 同步收到修改；这笔已经算过佣金的，按验收 R7 的 Z3 看 crm 怎么处理（后台\"佣金与日结\"、对账差异）。"), 200, pick(r.body(), RAW_DEAL));
    }
    return done(ctx, "改成交手数", params, o);
  }

  /**
   * 查看某笔成交（只读，crm-sim-console#2）：GET /sim/deals/{deal}，给测试经理核对造的成交、改过的手数。成交号校验、只给超管、生产不存在同"改成交手数"；
   * GET 不记操作审计（同状态）；raw 只给 {@link #RAW_DEAL_VIEW}
   */
  @LoginOnly
  @GetMapping(BASE + "/deals/{deal}")
  Map<String, Object> deal(@PathVariable String deal, HttpServletRequest req) {
    gate(req, "GET " + BASE + "/deals/{deal}");
    if (deal == null || !DEAL.matcher(deal).matches()) throw bad(MSG_DEAL);
    SimConsoleClient.Reply r = client.call("GET", "/sim/deals/" + deal, null);
    String retcode = r.body() == null ? "" : r.body().path("retcode").asString("");
    Outcome o;
    if (!r.reached()) o = Outcome.refused(SIM_DOWN);
    else if (r.status() != 200 || !retcode.startsWith("0 ")) {
      o = new Outcome(false, List.of("✗ 查不到（模拟器回 " + r.status() + " " + retcode + "）：" + r.body().path("message").asString("")), r.status(), pick(r.body(), RAW_ERROR));
    } else {
      JsonNode a = r.body().path("answer");
      int action = a.path("Action").asInt(-1);
      int entry = a.path("Entry").asInt(-1);
      String what;
      if (action == 0 || action == 1) {
        String in = entry == 0 ? "开仓" : entry == 1 ? "平仓" : entry == 2 ? "反手" : entry == 3 ? "对冲平仓" : "方向 " + entry;
        what = String.format(Locale.ROOT, "%s %s，%s %s 手，盈亏 %+.2f", a.path("Symbol").asString(""), action == 0 ? "买" : "卖", in,
            BigDecimal.valueOf(a.path("Volume").asLong(0)).movePointLeft(4).stripTrailingZeros().toPlainString(), a.path("Profit").asDouble(0));
      } else {
        // 余额类成交（MT5 成交类型 2 余额、3 信用、4 费用、5 更正、6 奖金）：没有品种、手数，金额在 Profit（crm-regression-fix-b 🟡18：以前写成"开仓 0 手"）
        String kind = switch (action) {
          case 2 -> "余额操作";
          case 3 -> "信用额操作";
          case 4 -> "费用";
          case 5 -> "更正";
          case 6 -> "奖金";
          default -> "成交类型 " + action;
        };
        what = String.format(Locale.ROOT, "%s %+.2f", kind, a.path("Profit").asDouble(0));
      }
      o = new Outcome(true, List.of(String.format(Locale.ROOT, "成交 %s：MT5 登录号 %s，%s，时间 %s", a.path("Deal").asString(""),
          a.path("Login").asString(""), what, dealTime(a.path("Time")))), 200, pick(r.body(), RAW_DEAL_VIEW));
    }
    return reply(o);
  }

  /**
   * 成交时间：MT5 给的是服务器时间（"墙上时间当 UTC 数出来的秒数"，GMT+2 / 夏令时 GMT+3），和 crm 同步成交（{@code CommissionCalcService.insertDeal}）
   * 同一套 {@link app.crm.common.time.ServerTime} 换算成 UTC（crm-regression-fix-b 🟡18：以前直接当 UTC 显示，比佣金明细多 2 小时）。
   * 夏令时结束那一小时墙上时间出现两遍，这里按第一遍算（同步时按读数分遍，这里只是显示）；不存在的那一小时只写服务器时间。
   */
  static String dealTime(JsonNode time) {
    if (!time.isNumber() || time.asLong() <= 0) return "—";
    java.time.LocalDateTime wall = app.crm.common.time.ServerTime.fromMt5Seconds(time.asLong());
    java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
    try {
      java.time.Instant utc = app.crm.common.time.ServerTime.toUtc(wall, app.crm.common.time.ServerTime.Pass.FIRST);
      return java.time.LocalDateTime.ofInstant(utc, java.time.ZoneOffset.UTC).format(f) + "（UTC），服务器时间 " + wall.format(f);
    } catch (IllegalArgumentException e) {
      return "服务器时间 " + wall.format(f);
    }
  }

  // ———————————————————————————— 公共 ————————————————————————————

  /** 生产 404；非超管 403 并记"越权访问"。都在碰模拟器、读参数之前 */
  private AdminContext gate(HttpServletRequest req, String api) {
    if (production) throw new BizException(404, "HTTP_404", "没有这个接口");
    AdminContext ctx = AdminContext.of(req);
    if (!ctx.superAdmin()) {
      audit.writeAlone(new Entry(Actor.staff(ctx.staffId(), ctx.name()), AdminAuthService.CATEGORY, null, null, "越权访问", null, null,
          Map.of("api", api, "perm", "超管"), ctx.ip(), null, false));
      throw new BizException(403, "FORBIDDEN", "没有权限：测试环境页只给超管用");
    }
    return ctx;
  }

  /** 记审计、拼回复 */
  private Map<String, Object> done(AdminContext ctx, String op, String params, Outcome o) {
    Map<String, Object> extra = new LinkedHashMap<>();
    extra.put("simOp", op);
    extra.put("simParams", params);
    extra.put("simOk", o.ok());
    extra.put("simStatus", o.simStatus() == null ? "—" : o.simStatus());
    extra.put("simReply", cut(o.lines().get(0), 300));
    audit.writeAlone(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "系统", "sim_console", null, ACTION, null, null, extra, ctx.ip(), null, false));
    return reply(o);
  }

  /** 拼回复（不记审计） */
  private static Map<String, Object> reply(Outcome o) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("ok", o.ok());
    out.put("text", String.join("\n", o.lines()));
    out.put("simStatus", o.simStatus());
    out.put("raw", o.raw() == null ? null : cut(o.raw().toString(), RAW_MAX));
    return out;
  }

  /** 白名单：只把 paths 列出的字段（a.b.c 分层）抄进新对象，src 里其他字段一律不要；src 没有的路径、值是对象或数组的跳过 */
  static JsonNode pick(JsonNode src, String... paths) {
    ObjectNode out = JsonNodeFactory.instance.objectNode();
    if (src == null) return out;
    for (String p : paths) {
      String[] seg = p.split("\\.");
      JsonNode v = src;
      for (String k : seg) v = v == null || !v.isObject() ? null : v.get(k);
      if (v == null || v.isContainer()) continue;
      ObjectNode at = out;
      for (int i = 0; i < seg.length - 1; i++) at = at.has(seg[i]) ? (ObjectNode) at.get(seg[i]) : at.putObject(seg[i]);
      at.set(seg[seg.length - 1], v);
    }
    return out;
  }

  /** 模拟入金、回调重放的 raw：事件号、crm-app 回的 HTTP 码、回的响应体（截 300 字） */
  private static JsonNode topupRaw(JsonNode body) {
    JsonNode o = pick(body, RAW_TOPUP_EVENT);
    JsonNode res = o.path("answer").path("response");
    if (res.isString()) ((ObjectNode) o.get("answer")).put("response", cut(res.asString(), RAW_RESPONSE_MAX));
    return o;
  }

  /** 状态的 raw：在不在跑、暂停没有、到账 / 打款笔数、最近 5 条回调（类型、事件号、crm-app 回的 HTTP 码）；客户、地址、金额明细不给 */
  private static JsonNode statusRaw(JsonNode a) {
    ObjectNode o = JsonNodeFactory.instance.objectNode();
    o.put("running", a.path("running").asBoolean(false));
    o.put("paused", a.path("paused").asBoolean(false));
    o.put("deposits", a.path("deposits").size());
    o.put("payouts", a.path("payouts").size());
    ArrayNode recent = o.putArray("deliveries");
    JsonNode d = a.path("deliveries");
    for (int i = Math.max(0, d.size() - 5); i < d.size(); i++) recent.add(pick(d.get(i), "type", "eventId", "status"));
    return o;
  }

  /** 客户号：去空格、转大写；旧号 KH-日期-序号原样，新号去 -、O→0、I/L→1 后要像 C + 11 位（和 deploy/crm demo-trade 同一规则）；不像 → null */
  static String customerNo(String input) {
    if (input == null) return null;
    String t = input.replace(" ", "").toUpperCase(Locale.ROOT);
    if (t.length() > 40) return null;
    if (OLD_NO.matcher(t).matches()) return t;
    t = t.replace("-", "").replace('O', '0').replace('I', '1').replace('L', '1');
    return NEW_NO.matcher(t).matches() ? t : null;
  }

  private static BizException bad(String msg) {
    return new BizException(400, "BAD_PARAM", msg);
  }

  /** 去掉首尾空白；空白当没给 */
  private static String str(Map<String, Object> b, String k) {
    Object v = b == null ? null : b.get(k);
    if (v == null) return null;
    String s = v.toString().strip();
    return s.isEmpty() ? null : s;
  }

  private static String orDefault(String v, String d) {
    return v == null ? d : v;
  }

  private static String cut(String s, int max) {
    return s == null ? "" : s.length() <= max ? s : s.substring(0, max) + "…";
  }
}
