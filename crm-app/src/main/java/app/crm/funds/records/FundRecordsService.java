package app.crm.funds.records;

import app.crm.common.web.DayRange;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 门户「资金记录」（L16，说明书 05 的 CU-16、流程 20 的 L16；crm-funds-list#1 补做第 3 批漏掉的整页）。
 * <p>只看自己的 {@code fund_tx}：入金、出金、钱包 ↔ MT5 划转、账号互转（父单；子单不单列）、人工调整（只列已完成、主钱包的），
 * MT5 后台改余额（S-Q25：只写"MT5 余额调整"和金额，不写原因）。佣金入账、提佣在门户"佣金"页，不在这里。
 * <p>回应里不放单号、自增 id、TopUP 编号（C162 编号泄露契约，{@code ExternalIdLeakContractTest}）。
 * <p>口径：入金合计 = 没冲正的入金；出金合计 = 已完成和还在付款中的出金（驳回、撤回、退回的不算）；净入金 = 入金合计 − 出金合计；
 * 人工调整、MT5 余额调整不算入金、出金（R-13-11）。统计卡按筛选后的全部结果算（LB-3），时间默认近 30 天（LB-2）。
 */
@Service
public class FundRecordsService {
  /** 一次最多取的行数（一个客户 12 个月内远到不了；到了就提示缩小时间段，不悄悄截断统计） */
  static final int MAX_ROWS = 2000;
  /** 回给页面的行数上限（统计卡仍按全部） */
  static final int MAX_ITEMS = 500;
  /** 人工调整原因摘要的长度（原因全文只在后台，R-13-10） */
  static final int REASON_SUMMARY = 60;

  public static final Set<String> KINDS = Set.of("DEPOSIT", "WITHDRAW", "TRANSFER", "ADJUSTMENT");
  public static final Set<String> STATES = Set.of("DONE", "IN_PROGRESS", "PARTIAL", "FAILED", "REJECTED", "PAY_FAILED", "CANCELLED", "REVERSED");

  private static final String TYPES = "('DEPOSIT','WITHDRAW','WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_PARENT','ADJUSTMENT','MT5_BALANCE')";

  private final JdbcTemplate jdbc;
  private final Clock clock;

  public FundRecordsService(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** 一行资金记录（给门户看的形状） */
  record Rec(String kind, String type, String status, String state, BigDecimal amount, Long login, Long toLogin, String chain,
      String note, LocalDateTime createdAt, String paid, String txHash, boolean checking) {
    Rec(String kind, String type, String status, String state, BigDecimal amount, Long login, Long toLogin, String chain, String note, LocalDateTime createdAt) {
      this(kind, type, status, state, amount, login, toLogin, chain, note, createdAt, null, null, false);
    }

    Rec withPaid(String p) {
      return new Rec(kind, type, status, state, amount, login, toLogin, chain, note, createdAt, p, txHash, checking);
    }

    Rec withTxHash(String h) {
      return new Rec(kind, type, status, state, amount, login, toLogin, chain, note, createdAt, paid, h, checking);
    }

    /** 资金第 14 条（crm-batch-b#2）：互转父单"处理中"且第二段财务标失败、钱还冻着等日对账，和划转页最近记录同一个 checking */
    Rec withChecking(boolean c) {
      return new Rec(kind, type, status, state, amount, login, toLogin, chain, note, createdAt, paid, txHash, c);
    }

    /**
     * 搜索框（crm-proto-gap-2 H1）：交易哈希包含这段（不分大小写），或 MT5 账号整号相等。门户不给单号（C162），
     * 客户手里能拿来对的是链上交易哈希（入金：TopUP 回调的 txid；出金：付款的交易哈希）和 MT5 账号
     */
    boolean matches(String q) {
      if (txHash != null && txHash.toLowerCase(java.util.Locale.ROOT).contains(q.toLowerCase(java.util.Locale.ROOT))) return true;
      return (login != null && q.equals(login.toString())) || (toLogin != null && q.equals(toLogin.toString()));
    }
  }

  /** 搜索词最长几个字符（交易哈希最长 128） */
  static final int Q_MAX = 128;

  public Map<String, Object> list(long customerId, String span, String from, String to, String kind, String state) {
    return list(customerId, span, from, to, kind, state, null);
  }

  /** 同上，再加搜索框 q（交易哈希、MT5 账号，见 {@link Rec#matches}）；统计卡照样按筛完的全部行算 */
  public Map<String, Object> list(long customerId, String span, String from, String to, String kind, String state, String q) {
    String query = q == null ? "" : q.strip().replaceFirst("^#", "");
    if (query.codePointCount(0, query.length()) > Q_MAX) {
      throw new app.crm.common.error.BizException(400, "BAD_FILTER", "搜索内容太长");
    }
    if (kind != null && !kind.isBlank() && !KINDS.contains(kind)) {
      throw new app.crm.common.error.BizException(400, "BAD_FILTER", "类型只能是入金、出金、划转、调整");
    }
    if (state != null && !state.isBlank() && !STATES.contains(state)) {
      throw new app.crm.common.error.BizException(400, "BAD_FILTER", "状态不对");
    }
    DayRange range = DayRange.of(span, from, to, clock);
    List<Object> args = new ArrayList<>();
    args.add(customerId);
    args.addAll(range.args());
    args.add(MAX_ROWS + 1);
    // 走 idx_fund_tx_customer (customer_id, id)：一位客户的资金单不多，按时间筛、在内存里分类
    List<Rec> all = jdbc.query("SELECT f.type, f.status, f.amount, f.login, f.to_login, f.to_chain, f.reversed, f.wallet_kind,"
            + " f.adj_direction, f.actual_amount, f.source, f.reason, f.created_at, f.paid_raw,"
            // 入金的交易哈希在 TopUP 回调里（按 fund_tx_id 外键的索引取，一张入金单取最早那条回调的）；出金的在 paid_raw（付款完成时写）
            + " CASE WHEN f.type = 'DEPOSIT' THEN (SELECT pc.txid FROM provider_callback pc WHERE pc.fund_tx_id = f.id ORDER BY pc.id LIMIT 1)"
            + " WHEN f.type = 'WITHDRAW' THEN f.paid_raw END AS tx_hash,"
            // 资金第 14 条：互转第二段财务标失败、钱还冻着（同 TransferService#history 的 checking）
            + " (f.type = 'TRANSFER_PARENT' AND f.status = 'PROCESSING' AND EXISTS (SELECT 1 FROM fund_tx c WHERE c.parent_tx_id = f.id"
            + " AND c.type = 'TRANSFER_CHILD' AND c.leg = 2 AND c.status = 'FAILED' AND c.unfrozen_at_utc IS NULL)) AS checking"
            + " FROM fund_tx f WHERE f.customer_id=? AND f.type IN " + TYPES + range.sql("f.created_at")
            + " ORDER BY f.created_at DESC, f.id DESC LIMIT ?",
        (rs, i) -> checked(rs.getBoolean("checking"), toRec(rs.getString("type"), rs.getString("status"), rs.getBigDecimal("amount"), rs.getObject("login", Long.class),
            rs.getObject("to_login", Long.class), rs.getString("to_chain"), rs.getBoolean("reversed"), rs.getString("wallet_kind"),
            rs.getString("adj_direction"), rs.getBigDecimal("actual_amount"), rs.getString("source"), rs.getString("reason"),
            rs.getObject("created_at", LocalDateTime.class), rs.getString("paid_raw"), rs.getString("tx_hash"))),
        args.toArray());
    boolean tooMany = all.size() > MAX_ROWS;
    if (tooMany) all = all.subList(0, MAX_ROWS);
    List<Rec> rows = new ArrayList<>();
    for (Rec r : all) {
      if (r == null) continue;
      if (kind != null && !kind.isBlank() && !kind.equals(r.kind())) continue;
      if (state != null && !state.isBlank() && !state.equals(r.state())) continue;
      if (!query.isEmpty() && !r.matches(query)) continue;
      rows.add(r);
    }
    BigDecimal in = BigDecimal.ZERO;
    BigDecimal out = BigDecimal.ZERO;
    int inN = 0;
    int outN = 0;
    for (Rec r : rows) {
      if ("DEPOSIT".equals(r.kind()) && !"REVERSED".equals(r.state())) {
        in = in.add(r.amount());
        inN++;
      }
      if ("WITHDRAW".equals(r.kind()) && ("DONE".equals(r.state()) || "IN_PROGRESS".equals(r.state()))) {
        out = out.add(r.amount().abs());
        outN++;
      }
    }
    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("count", rows.size());
    stats.put("depositSum", money(in));
    stats.put("depositCount", inN);
    stats.put("withdrawSum", money(out));
    stats.put("withdrawCount", outN);
    stats.put("net", money(in.subtract(out)));
    List<Map<String, Object>> items = new ArrayList<>();
    for (Rec r : rows.subList(0, Math.min(rows.size(), MAX_ITEMS))) items.add(view(r));
    Map<String, Object> res = new LinkedHashMap<>();
    res.put("items", items);
    res.put("total", rows.size());
    res.put("truncated", tooMany || rows.size() > MAX_ITEMS);
    res.put("stats", DayRange.withRange(stats, range));
    return res;
  }

  private static Map<String, Object> view(Rec r) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("kind", r.kind());
    m.put("type", r.type());
    m.put("status", r.status());
    m.put("state", r.state());
    m.put("amount", money(r.amount()));
    m.put("login", r.login());
    m.put("toLogin", r.toLogin());
    m.put("chain", r.chain());
    m.put("note", r.note());
    m.put("createdAt", r.createdAt());
    // crm-usdt-wording#1：入金的"实付"（TopUP 原始精度，和入金邮件、站内信、后台"实付"同一个数）；和入账一样时不给
    if (r.paid() != null) m.put("paidAmount", r.paid());
    // crm-proto-gap-2 H1：入金、出金的链上交易哈希（公开在链上，不是我方编号）；没有时不给
    if (r.txHash() != null) m.put("txHash", r.txHash());
    if (r.checking()) m.put("checking", true); // 资金第 14 条：只在为真时给
    return m;
  }

  private static Rec checked(boolean checking, Rec r) {
    return r == null || !checking ? r : r.withChecking(true);
  }

  /** 同下，另带交易哈希（入金、出金；别的类型传 null） */
  static Rec toRec(String type, String status, BigDecimal amount, Long login, Long toLogin, String chain, boolean reversed,
      String walletKind, String adjDirection, BigDecimal actual, String source, String reason, LocalDateTime at, String paidRaw, String txHash) {
    Rec r = toRec(type, status, amount, login, toLogin, chain, reversed, walletKind, adjDirection, actual, source, reason, at, paidRaw);
    return r == null || txHash == null || txHash.isBlank() ? r : r.withTxHash(txHash.strip());
  }

  /** 同 {@link #toRec(String, String, BigDecimal, Long, Long, String, boolean, String, String, BigDecimal, String, String, LocalDateTime)}，入金另带实付 */
  static Rec toRec(String type, String status, BigDecimal amount, Long login, Long toLogin, String chain, boolean reversed,
      String walletKind, String adjDirection, BigDecimal actual, String source, String reason, LocalDateTime at, String paidRaw) {
    Rec r = toRec(type, status, amount, login, toLogin, chain, reversed, walletKind, adjDirection, actual, source, reason, at);
    if (r == null || !"DEPOSIT".equals(r.kind())) return r;
    return r.withPaid(paidDiffers(paidRaw, r.amount()));
  }

  /**
   * crm-usdt-wording#1：TopUP 给的原始金额和入账金额不一样（入账按两位小数四舍五入）时回原始金额的写法，一样或读不懂回 null。
   * 门户"金额"列仍是入账金额（钱包实际加的、统计卡按它合计），实付只作附注，客户能把它和入金邮件对上
   */
  static String paidDiffers(String raw, BigDecimal credited) {
    if (raw == null || raw.isBlank() || credited == null) return null;
    try {
      BigDecimal v = new BigDecimal(raw.strip());
      return v.signum() > 0 && v.compareTo(credited) != 0 ? v.toPlainString() : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** 资金单 → 门户的一行；不给客户看的（没完成的人工调整、佣金钱包的调整）返回 null */
  static Rec toRec(String type, String status, BigDecimal amount, Long login, Long toLogin, String chain, boolean reversed,
      String walletKind, String adjDirection, BigDecimal actual, String source, String reason, LocalDateTime at) {
    BigDecimal a = amount == null ? BigDecimal.ZERO : amount;
    switch (type) {
      case "DEPOSIT":
        return new Rec("DEPOSIT", type, status, reversed ? "REVERSED" : "DONE", a, null, null, chain, null, at);
      case "WITHDRAW":
        return new Rec("WITHDRAW", type, "PENDING_FIN_CONFIRM".equals(status) ? "PAYING" : status, withdrawState(status), a.negate(),
            null, null, chain, null, at);
      case "WALLET_TO_MT5":
        return new Rec("TRANSFER", type, status, transferState(status), a.negate(), login, null, null, null, at);
      case "MT5_TO_WALLET":
        return new Rec("TRANSFER", type, status, transferState(status), a, login, null, null, null, at);
      case "TRANSFER_PARENT":
        return new Rec("TRANSFER", type, status, transferState(status), a, login, toLogin, null, null, at);
      case "ADJUSTMENT": {
        // 只给客户看已执行的主钱包调整（审批中、驳回、撤回的是后台内部过程）；佣金钱包的调整在佣金页
        if (!"DONE".equals(status) || (walletKind != null && !"MAIN".equals(walletKind))) return null;
        BigDecimal v = actual == null ? a : actual;
        return new Rec("ADJUSTMENT", type, status, "DONE", "SUBTRACT".equals(adjDirection) ? v.negate() : v, null, null, null,
            summary(reason), at);
      }
      case "MT5_BALANCE":
        // S-Q25：只写"MT5 余额调整"和金额，不写原因
        return new Rec("ADJUSTMENT", type, status, "DONE", "SUBTRACT".equals(source) ? a.negate() : a, null, null, null, null, at);
      default:
        return null;
    }
  }

  /**
   * 出金单 → 门户资金记录的状态（crm-regression-fix-a#1 🟡14：和出金页同一个说法）：审批驳回是"已驳回"（REJECTED），
   * 付款失败退回钱包是"付款失败"（PAY_FAILED），不再都叫"失败"；"失败"（FAILED）只留给划转
   */
  static String withdrawState(String s) {
    return switch (s) {
      case "DONE" -> "DONE";
      case "REJECTED" -> "REJECTED";
      case "REFUNDED" -> "PAY_FAILED";
      case "WITHDRAWN" -> "CANCELLED";
      default -> "IN_PROGRESS";
    };
  }

  static String transferState(String s) {
    return switch (s) {
      case "DONE" -> "DONE";
      case "FAILED", "FAILED_VOID" -> "FAILED";
      case "PARTIAL", "PARTIAL_DEBT_REPAID" -> "PARTIAL";
      default -> "IN_PROGRESS";
    };
  }

  /** 原因里像"类型-日期-序号"的单号（DEP-261218-000123、W2M261217100001……）：门户不露单号（C162），换成"（单号）" */
  static final java.util.regex.Pattern DOC_NO = java.util.regex.Pattern.compile("[A-Za-z]{2,4}[-\\s]?\\d{6}[-\\s]?\\d{3,}");

  /**
   * 原因摘要：钱包地址只留前 6 后 4（LB-11，和后台同一个 {@code WalletMask}；先打码再并空白，夹空格的地址也认得出）、去掉换行、
   * 单号换成"（单号）"，超过 60 个字截断加"…"；没有原因为 null
   */
  static String summary(String reason) {
    if (reason == null || reason.isBlank()) return null;
    String s = DOC_NO.matcher(app.crm.common.text.WalletMask.mask(reason).strip().replaceAll("\\s+", " ")).replaceAll("（单号）");
    return s.codePointCount(0, s.length()) <= REASON_SUMMARY ? s : s.substring(0, s.offsetByCodePoints(0, REASON_SUMMARY)) + "…";
  }

  private static String money(BigDecimal v) {
    return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }
}
