package app.crm.recon.internal;

import app.crm.admin.api.AdminContext;
import app.crm.alert.api.AlertCategory;
import app.crm.alert.api.AlertRecipients;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.web.DataScope;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import app.crm.payment.api.TopUpArrivals;
import app.crm.recon.api.ReconDiffs;
import app.crm.restore.api.RestoreGate;
import app.crm.restore.api.RestoreOrphans;
import app.crm.risk.api.Restrictions;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 7 批 B7-5：恢复点之后的孤儿差异（说明书 R-43-08、R-43-04 / 05 的孤儿部分；技术方案 08-权限与审计-3 第 33～42 行；任务书 第7批-任务书-4 B7-5）。
 *
 * <p><b>主流程</b>：恢复后财务在「资金管理 › 恢复核对」导入 TopUP 后台导出的付款清单（任务书 Q3 A）→ 比对 [恢复点 − 1 小时, 现在] 的付款，
 * 库里没有这张出金单的记 {@link ReconDiffs#RESTORE_ORPHAN_PAYOUT}（处理中、审核中的也算）→ 对应客户由系统加"恢复后差异"限制
 * （{@link Restrictions#RESTORE_DIFF}，限制出金、划转、互转；他待审 / 待付款的出金挂同名原因）、发高级提醒 → 财务在差异页领取后
 * 发起扣回调账（执行后才记欠款）、或附 TopUP 记录标已处理 → 放行条件（{@link #unsettled()}）：每条已了结或已挂"已通过·等执行"的调账。
 * 到账同样比（{@link #scanArrivals}，按天拉 {@link TopUpArrivals}，全部客户查完才算拉完），库里没有的记 {@link ReconDiffs#RESTORE_ORPHAN_DEPOSIT}，
 * 补单入账了结（少拿钱的，不加限制）。
 *
 * <p><b>撤限制</b>：差异标已处理（调账执行、补单、标已处理）的事务提交后，另开事务看这个客户的孤儿差异是不是全部已处理，是才由系统撤
 * 限制和出金上的同名挂起原因（{@link #onSettled}；同 Q-D5 C 冲正原因的写法）。两条差异同时处理完：各自提交后各看一次，先看的那个看到另一条还没处理完就不撤，
 * 后看的撤；都看到全部处理完时撤限制是条件更新，只有一个改到（只撤一次、只记一条审计）。
 *
 * <p><b>客户对得上吗</b>：付款清单的 customer_id 列（crm 发付款时填的客户 id）在库里有就是这位；没有就按收款地址找用过这个地址出金的客户，
 * 只有一位才算；都对不上只记差异（customer 空），同样挡确认。
 */
@Service
public class RestoreOrphanService implements RestoreOrphans {
  private static final Logger log = LoggerFactory.getLogger(RestoreOrphanService.class);
  /** 比对起点：恢复点往前多取 1 小时（R-43-08、AC-43-13） */
  static final Duration LOOKBACK = Duration.ofHours(1);
  static final int MAX_BYTES = 2 * 1024 * 1024;
  /** 付款清单的列（我方定的格式，FakeTopUp 生成同格式；表头必须有这几列，顺序不限、多的列不管） */
  static final List<String> COLUMNS = List.of("withdrawal_no", "merchant_ref", "customer_id", "chain", "to_address", "amount", "status", "created_at");
  /** 这几种状态钱没付出去，不算孤儿（R-43-08：处理中、审核中的也算） */
  static final Set<String> NOT_PAID = Set.of("failed", "rejected", "closed", "cancelled", "canceled");

  /** 导入加限制 / 撤限制前数这位客户的孤儿差异（加锁）：钉死 idx_recon_diff_customer（crm-lock-index-check#1：表上有两个以上能用的二级索引，不指定时优化器随统计信息换索引，并发的两个事务锁的顺序不同会死锁，同 #223；scripts/check-lock-index.mjs 检查） */
  static final String OPEN_ORPHAN_SQL = "SELECT COUNT(*) FROM recon_diff d FORCE INDEX (idx_recon_diff_customer) WHERE d.customer_id=? AND d.diff_type=? AND d.status<>?"
      + " FOR SHARE OF d";
  /**
   * 孤儿成交里客户多拿了钱（MT5 加了钱，crm 金额正）、还没处理完的条数（B7-5 ②：只有这种才加限制）。
   * 锁后再数的互斥靠前面先锁客户行；这里为满足规则 15（锁过之后的读要加锁读，PlainReadFirstTest）保持加锁读（#355 审查 🟢2），同 {@link #OPEN_ORPHAN_SQL}
   */
  static final String OPEN_GAIN_DEAL_SQL = "SELECT COUNT(*) FROM recon_diff d FORCE INDEX (idx_recon_diff_customer) WHERE d.customer_id=? AND d.diff_type=?"
      + " AND d.status<>? AND d.crm_amount>0 FOR SHARE OF d";
  static final String OPEN_ORPHANS_SQL = "SELECT COUNT(*) FROM recon_diff d FORCE INDEX (idx_recon_diff_customer) WHERE d.customer_id=? AND d.diff_type IN (?,?,?)"
      + " AND d.status<>? FOR SHARE OF d";

  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final TransactionTemplate tx;
  private final TransactionTemplate liftTx;
  private final RestoreGate restore;
  private final ReconDiffs diffs;
  private final Restrictions restrictions;
  private final app.crm.customer.api.Customers customers;
  private final TopUpArrivals arrivals;
  private final Audit audit;
  private final TemplateMailer mailer;
  private final AlertRecipients recipients;

  public RestoreOrphanService(JdbcTemplate jdbc, Clock clock, PlatformTransactionManager txm, RestoreGate restore, ReconDiffs diffs,
      @Lazy Restrictions restrictions, @Lazy TopUpArrivals arrivals, Audit audit, TemplateMailer mailer, AlertRecipients recipients,
      @Lazy app.crm.customer.api.Customers customers) {
    this.customers = customers;
    this.jdbc = jdbc;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
    // 提交后回调里线程上还挂着刚提交的那个事务：默认传播会加入它、永远不提交（锁一直不放），所以撤限制一定另开新事务
    this.liftTx = new TransactionTemplate(txm);
    this.liftTx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.restore = restore;
    this.diffs = diffs;
    this.restrictions = restrictions;
    this.arrivals = arrivals;
    this.audit = audit;
    this.mailer = mailer;
    this.recipients = recipients;
  }

  // ---------------------------------------------------------------- 导入付款清单

  /** 一行付款 */
  record PayoutRow(int line, String withdrawalNo, String merchantRef, String customerId, String chain, String address, String amountRaw,
      BigDecimal amount, String status, Instant createdAt) {}

  /**
   * 导入 TopUP 付款清单（ZJ-06）。文件原文存 {@code restore_orphan_import}（附件），比对结果记差异；同一个文件导入两次差异不重复（seen_count + 1）。
   * 格式不对整份拒绝（400，带行号），什么都不写。
   */
  public Map<String, Object> importPayouts(AdminContext ctx, String fileName, String content) {
    RestoreGate.State s = restore.state().orElseThrow(() -> new BizException(409, "RESTORE_NONE", "没有恢复数据记录，不用比对"));
    if (s.restorePointUtc() == null || s.restoredAtUtc() == null) throw new BizException(409, "RESTORE_NONE", "恢复记录里没有恢复点，不能比对");
    String name = fileName == null ? "" : fileName.strip();
    int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
    if (slash >= 0) name = name.substring(slash + 1);
    if (name.isEmpty()) throw new BizException(400, "FILE_NAME_REQUIRED", "请选择 TopUP 导出的付款清单文件");
    if (name.length() > 255) throw new BizException(400, "FILE_NAME_TOO_LONG", "文件名最多 255 个字");
    if (content == null || content.isBlank()) throw new BizException(400, "IMPORT_EMPTY", "文件是空的");
    if (content.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new BizException(400, "IMPORT_TOO_LARGE", "文件最大 2 MB");
    List<PayoutRow> rows = parse(content);
    requireInScope(ctx, rows);
    LocalDateTime from = s.restorePointUtc().minus(LOOKBACK);
    Instant fromAt = from.toInstant(ZoneOffset.UTC);
    List<PayoutRow> inWindow = rows.stream().filter(r -> !r.createdAt().isBefore(fromAt) && !NOT_PAID.contains(r.status())).toList();
    // crm-a-batch#3（#161 审查 🟡7）：以前每行 2～3 条查询、逐行自动提交，2 MB 文件慢，中途出错已记的差异留下、导入记录和审计没写。
    // 现在：库里有没有、客户在不在、出没出过金到这个地址都按批查（每批 500，事务外普通读，和以前一样）；记差异、改 TopUP 状态、导入记录、审计放一个事务，
    // 要么都写、要么都不写。这个事务先按客户号从小到大锁文件里认出的客户行（记差异的外键要求，#177 方向 B），再写对账差异（按提现号排序，两份导入同时不交叉等锁）。
    Set<String> known = inCrm(inWindow);
    Map<Long, Set<String>> paidTo = new java.util.HashMap<>();
    Set<Long> exists = existingCustomers(inWindow, paidTo);
    List<PayoutRow> orphans = inWindow.stream().filter(r -> !known.contains("M:" + low(r.merchantRef())) && !known.contains("P:" + low(r.withdrawalNo())))
        .sorted(java.util.Comparator.comparing(PayoutRow::withdrawalNo)).toList();
    List<PayoutRow> notPaid = rows.stream().filter(r -> !r.createdAt().isBefore(fromAt) && NOT_PAID.contains(r.status()))
        .sorted(java.util.Comparator.comparing(PayoutRow::withdrawalNo)).toList();
    Map<String, Match> matches = new java.util.HashMap<>();
    Set<Long> restrict = new java.util.TreeSet<>();
    for (PayoutRow r : orphans) {
      Match m = customerOf(r, exists, paidTo);
      matches.put(r.withdrawalNo(), m);
      if (m.customerId() != null) restrict.add(m.customerId());
    }
    String sha = sha256(content);
    final String file = name;
    int[] counts = new int[2];
    List<String> newRefs = new ArrayList<>();
    long importId = tx.execute(st -> {
      customers.lockAll(restrict);
      // #161 审查 🔴3：已经记过的孤儿付款，TopUP 后来变成失败 / 拒绝 / 关闭（审核中那种）——只更新记下的 TopUP 状态（之后才能附记录标已处理），不新记差异
      for (PayoutRow r : notPaid) setPartyStatus(r, ctx.staffId());
      for (PayoutRow r : orphans) {
        Match m = matches.get(r.withdrawalNo());
        Long customerId = m.customerId();
        String detail = "恢复点之后 TopUP 有这笔付款、库里没有对应出金单：TopUP 状态 " + r.status() + "，" + r.chain() + " " + mask(r.address())
            + "，商户单号 " + (r.merchantRef().isEmpty() ? "（空）" : r.merchantRef()) + "，付款时刻 " + ServerTime.toWall(r.createdAt())
            + (customerId == null ? "；认不出客户：" + m.why() + "（不加限制、不能扣回；核实后提交标已处理，另一位同事复核通过才算了结）"
                : m.why() == null ? "" : "；扣回前人工确认：" + m.why());
        boolean isNew = diffs.record(new ReconDiffs.NewDiff(ServerTime.serverDay(r.createdAt()), ReconDiffs.PARTY_TOPUP, ReconDiffs.RESTORE_ORPHAN_PAYOUT,
            r.withdrawalNo(), customerId, null, r.amount(), r.amount(), r.amountRaw(), detail));
        setPartyStatus(r, ctx.staffId());
        // 首次记下这条的人（#161 复审：导入人不能标已处理 / 发起扣回）。按唯一键 uk_recon_diff 找行（带上记差异用的同一个 server_day），
        // 只锁这一行（crm-a-batch#3#3，#291 审查 🟡1：以前没带 server_day，走不上索引，导入事务把整张对账差异表锁到提交）
        jdbc.update(RECORDED_BY_SQL, ctx.staffId(), ServerTime.serverDay(r.createdAt()), ReconDiffs.PARTY_TOPUP, ReconDiffs.RESTORE_ORPHAN_PAYOUT, r.withdrawalNo());
        if (isNew) {
          counts[0]++;
          newRefs.add(r.withdrawalNo());
        } else {
          counts[1]++;
        }
      }
      LocalDateTime now = ClockConfig.utc(clock);
      jdbc.update("INSERT INTO restore_orphan_import (restore_at_utc, window_from_utc, file_name, file_sha256, content, rows_total, rows_in_window,"
              + " orphans_new, orphans_seen, staff_id, staff_name, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
          Timestamp.valueOf(s.restoredAtUtc()), Timestamp.valueOf(from), file, sha, content, rows.size(), inWindow.size(), counts[0], counts[1],
          ctx.staffId(), ctx.name(), now);
      Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("file", file);
      after.put("sha256", sha);
      after.put("rows", rows.size());
      after.put("inWindow", inWindow.size());
      after.put("orphansNew", counts[0]);
      after.put("orphansSeen", counts[1]);
      after.put("windowFrom", ServerTime.toWall(from.toInstant(ZoneOffset.UTC)).toString());
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "restore_orphan_import", String.valueOf(id),
          "导入恢复后付款清单", null, after, null, ctx.ip(), null, true));
      return id;
    });
    int fresh = counts[0];
    int seen = counts[1];
    // 多拿了钱的客户：系统加"恢复后差异"限制（已经在限制中的不重复加）；这个客户的孤儿付款差异还有没处理完的才加（导入时已标已处理的不再限制）。
    // 一位客户一个事务（锁客户行 → 他的出金单 → 挂起原因；几位客户放一个事务锁顺序就乱了，LockOrderTest）。差异和导入记录已经提交：
    // 这里中途出错，同一份文件再导一次会把认出来的客户（新记的、已记过的都算）再走一遍，补上没加的限制。
    // #161 审查 🔴2：事务第一句先锁客户行，锁后再数（RR 下普通读的快照从锁后第一句普通读开始），和撤限制（liftCustomer，同样先锁客户行）串行：
    // 不会出现"撤的那边按旧快照数到 0、这边看到限制还在就不加"，结果新差异没处理、限制却撤了
    for (long c : restrict) {
      tx.executeWithoutResult(st -> {
        customers.lockForUpdate(c);
        // 加锁读（规则 15）：锁客户行后普通读会定下快照，之后 addBySystem 锁限制 / 钱包 / 出金单 / 审批单再读的就是旧状态；
        // 按客户的索引 idx_recon_diff_customer 锁这位客户的差异行（全局锁顺序：客户行 → 对账差异 → 客户限制 → …）
        Long open = jdbc.queryForObject(OPEN_ORPHAN_SQL, Long.class, c,
            ReconDiffs.RESTORE_ORPHAN_PAYOUT, ReconDiffs.DONE);
        if (open != null && open > 0) restrictions.addBySystem(c, Restrictions.RESTORE_DIFF, "恢复后差异：恢复点之后 TopUP 付款库里没有对应出金单");
      });
    }
    if (fresh > 0) alert("TopUP 付款", fresh, newRefs);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("importId", importId);
    out.put("rows", rows.size());
    out.put("inWindow", inWindow.size());
    out.put("orphansNew", fresh);
    out.put("orphansSeen", seen);
    out.put("page", page(ctx));
    return out;
  }

  /** 拒绝时最多列几个行号 */
  static final int OUT_OF_SCOPE_LIST = 20;

  /**
   * 数据范围（crm-scope-fix#1，#161 审查 🟡4）：不是全部范围的员工导入，文件里写了客户（customer_id 列是数字）的每一行，这位客户都要在他的数据范围里；
   * 有一行不在（库里没有的也算，不让人用导入试客户号）就整份拒绝（403），列出行号，除一条"越权访问"审计（被拒行数，不带客户号）外什么都不写——导入会给认出来的客户加"恢复后差异"限制、挡出金开关，
   * 不能让范围小的人限制范围外的客户。customer_id 为空、不是数字的行认不出客户、不加限制，照常导入。全部范围不查。
   */
  private void requireInScope(AdminContext ctx, List<PayoutRow> rows) {
    if (ctx.dataScope().seesAll()) return;
    Map<Long, List<Integer>> lines = new java.util.TreeMap<>();
    for (PayoutRow r : rows) {
      if (r.customerId().matches("[0-9]{1,18}")) lines.computeIfAbsent(Long.parseLong(r.customerId()), k -> new ArrayList<>()).add(r.line());
    }
    if (lines.isEmpty()) return;
    Set<Long> visible = new java.util.HashSet<>();
    List<Long> ids = new ArrayList<>(lines.keySet());
    DataScope.Clause scope = ctx.scope("c.sales_id");
    for (int i = 0; i < ids.size(); i += 500) {
      List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + 500));
      List<Object> args = new ArrayList<>(scope.args());
      args.addAll(chunk);
      visible.addAll(jdbc.queryForList("SELECT c.id FROM customer c WHERE " + scope.sql() + " AND c.id IN ("
          + String.join(",", java.util.Collections.nCopies(chunk.size(), "?")) + ")", Long.class, args.toArray()));
    }
    List<Integer> bad = new ArrayList<>();
    lines.forEach((id, ls) -> {
      if (!visible.contains(id)) bad.addAll(ls);
    });
    if (bad.isEmpty()) return;
    java.util.Collections.sort(bad);
    String list = bad.subList(0, Math.min(bad.size(), OUT_OF_SCOPE_LIST)).stream().map(String::valueOf).collect(java.util.stream.Collectors.joining("、"))
        + (bad.size() > OUT_OF_SCOPE_LIST ? " 等 " + bad.size() + " 行" : "");
    // crm-scope-fix#2（#279 审查 🟡1）：和别处范围外访问一样记一条"越权访问"（借第二个连接，这里还没开事务）；只写接口和被拒的行数，不写客户号
    audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "restore_orphan_import", null, "越权访问", null, null,
        Map.of("api", "POST /api/admin/funds/restore-check/orphans/import", "why", "不在数据范围", "rows", bad.size()), ctx.ip(), null, false));
    throw new BizException(403, "IMPORT_OUT_OF_SCOPE", "第 " + list + " 行的客户不在你的数据范围里，整份没有导入；请让能看全部客户的同事导入");
  }

  /** 每批多少个参数（IN 列表） */
  static final int BATCH = 500;

  private static String low(String x) {
    return x.toLowerCase(java.util.Locale.ROOT);
  }

  private static String marks(int n) {
    return String.join(",", java.util.Collections.nCopies(n, "?"));
  }

  /**
   * 这些付款库里有没有（按批查）：商户单号就是出金单号（crm 发付款时 merchant_ref = 单号），或 TopUP 提现号记在出金单的付款号上。
   * 回"M:单号"（按商户单号认出的）和"P:提现号"（按付款号认出的），都转小写（列是不分大小写的排序规则，SQL 里大小写不同也算同一个，和以前逐行查一样）
   */
  private Set<String> inCrm(List<PayoutRow> rows) {
    Set<String> out = new java.util.HashSet<>();
    List<String> refs = rows.stream().map(PayoutRow::merchantRef).filter(x -> !x.isEmpty()).distinct().toList();
    for (int i = 0; i < refs.size(); i += BATCH) {
      List<String> chunk = refs.subList(i, Math.min(refs.size(), i + BATCH));
      for (String x : jdbc.queryForList("SELECT tx_no FROM fund_tx WHERE type='WITHDRAW' AND tx_no IN (" + marks(chunk.size()) + ")", String.class,
          chunk.toArray())) out.add("M:" + low(x));
    }
    List<String> nos = rows.stream().map(PayoutRow::withdrawalNo).distinct().toList();
    for (int i = 0; i < nos.size(); i += BATCH) {
      List<String> chunk = nos.subList(i, Math.min(nos.size(), i + BATCH));
      for (String x : jdbc.queryForList("SELECT payout_no FROM fund_tx WHERE type='WITHDRAW' AND payout_no IN (" + marks(chunk.size()) + ")", String.class,
          chunk.toArray())) out.add("P:" + low(x));
    }
    return out;
  }

  /** 文件里写了的客户号哪些库里有（按批查）；顺带把这些客户出过金的收款地址放进 paidTo（ERC20 / BSC 的 0x 地址另存一份小写） */
  private Set<Long> existingCustomers(List<PayoutRow> rows, Map<Long, Set<String>> paidTo) {
    List<Long> ids = rows.stream().map(PayoutRow::customerId).filter(x -> x.matches("[0-9]{1,18}")).map(Long::parseLong).distinct().toList();
    Set<Long> out = new java.util.HashSet<>();
    for (int i = 0; i < ids.size(); i += BATCH) {
      List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + BATCH));
      out.addAll(jdbc.queryForList("SELECT id FROM customer WHERE id IN (" + marks(chunk.size()) + ")", Long.class, chunk.toArray()));
      jdbc.query("SELECT DISTINCT customer_id, to_address FROM fund_tx WHERE type='WITHDRAW' AND to_address IS NOT NULL AND customer_id IN ("
          + marks(chunk.size()) + ")", rs -> {
            String addr = rs.getString(2);
            Set<String> set = paidTo.computeIfAbsent(rs.getLong(1), k -> new java.util.HashSet<>());
            set.add(addr);
            if (addr.startsWith("0x") || addr.startsWith("0X")) set.add("hex:" + addr.toLowerCase(java.util.Locale.ROOT));
          }, chunk.toArray());
    }
    return out;
  }

  /** 首次记下这条差异的人：按唯一键 uk_recon_diff (server_day, party, diff_type, ref_no) 找行 */
  static final String RECORDED_BY_SQL = "UPDATE recon_diff SET recorded_by=? WHERE server_day=? AND party=? AND diff_type=? AND ref_no=? AND recorded_by IS NULL";
  /** TopUP 状态：同样按唯一键找行（crm-a-batch#3#3，#291 审查 🟡1：只锁这一行，不锁整张表） */
  static final String PARTY_STATUS_SQL = "UPDATE recon_diff SET party_status_by = IF(party_status <=> ?, party_status_by, ?), party_status = ?"
      + " WHERE server_day=? AND party=? AND diff_type=? AND ref_no=? AND status<>?";

  /** 写 TopUP 状态（没处理完的那条）；状态真的变了才记"最后改状态的人"（SET 从左往右算，先算改的人） */
  private void setPartyStatus(PayoutRow r, long staffId) {
    jdbc.update(PARTY_STATUS_SQL, r.status(), staffId, r.status(), ServerTime.serverDay(r.createdAt()), ReconDiffs.PARTY_TOPUP, ReconDiffs.RESTORE_ORPHAN_PAYOUT,
        r.withdrawalNo(), ReconDiffs.DONE);
  }

  /** 认出来的客户（空 = 认不出）；why：认不出的原因，或认出了但要扣回前人工确认的提示（没有为空） */
  record Match(Long customerId, String why) {}

  /**
   * 认客户（#161 复审 🔴4，宁可多限制）：customer_id 列是库里的客户 → 就按这位客户（加限制）；他在 crm 没出过金到这个收款地址只作"扣回前人工确认"的提示。
   * customer_id 为空、不是数字或库里没有 → 认不出（不加限制、不能扣回，标已处理要两人）。
   * 地址比对：TRC20（base58）区分大小写；ERC20 / BSC（0x 十六进制）不区分大小写（to_address 列是 utf8mb4_bin，按原样比会把大小写不同的同一地址当成两个）。
   * 库里有没有、出过金的地址由 {@link #existingCustomers} 按批查好传进来
   */
  static Match customerOf(PayoutRow r, Set<Long> exists, Map<Long, Set<String>> paidTo) {
    if (!r.customerId().matches("[0-9]{1,18}")) return new Match(null, "customer_id 为空或不是数字");
    long id = Long.parseLong(r.customerId());
    if (!exists.contains(id)) return new Match(null, "customer_id " + id + " 库里没有");
    if (r.address().isEmpty()) return new Match(id, "TopUP 清单里收款地址为空，核对不了是不是这位客户的地址");
    boolean hex = r.address().startsWith("0x") || r.address().startsWith("0X");
    Set<String> used = paidTo.getOrDefault(id, Set.of());
    boolean ok = hex ? used.contains("hex:" + r.address().toLowerCase(java.util.Locale.ROOT)) : used.contains(r.address());
    if (!ok) return new Match(id, "这位客户在 crm 没出过金到这个地址");
    return new Match(id, null);
  }

  /**
   * 解析 TopUP 导出的付款清单。格式不对抛 400 IMPORT_FORMAT，extra 带 line（第几行）和 reason（第 7 批 B7-5 ⑧，crm-batch-b#5：后台按 reason 取中英文案
   * {@code err.IMPORT_FORMAT_<reason>}，英文界面不再显示后端的中文原文）：HEADER 表头缺列（另带 column、columns）、CELLS 列数不够、NO 提现号为空或太长、
   * DUP 提现号重复（另带 no）、AMOUNT_NAN 金额不是数字、AMOUNT 金额不对、TIME 时间格式不对。
   */
  static List<PayoutRow> parse(String content) {
    String[] lines = content.replace("\r\n", "\n").replace('\r', '\n').split("\n");
    int i = 0;
    while (i < lines.length && lines[i].isBlank()) i++;
    if (i >= lines.length) throw new BizException(400, "IMPORT_EMPTY", "文件是空的");
    String head = lines[i].startsWith("\uFEFF") ? lines[i].substring(1) : lines[i];
    List<String> cols = cells(head).stream().map(c -> c.toLowerCase(Locale.ROOT)).toList();
    Map<String, Integer> at = new LinkedHashMap<>();
    for (String c : COLUMNS) {
      int k = cols.indexOf(c);
      if (k < 0) throw new BizException(400, "IMPORT_FORMAT", "表头缺少列 " + c + "（要有 " + String.join(",", COLUMNS) + "）",
          Map.of("line", i + 1, "reason", "HEADER", "column", c, "columns", String.join(",", COLUMNS)));
      at.put(c, k);
    }
    List<PayoutRow> out = new ArrayList<>();
    Set<String> nos = new LinkedHashSet<>();
    for (int n = i + 1; n < lines.length; n++) {
      if (lines[n].isBlank()) continue;
      int line = n + 1;
      List<String> v = cells(lines[n]);
      if (v.size() < cols.size()) throw new BizException(400, "IMPORT_FORMAT", "第 " + line + " 行列数不够", Map.of("line", line, "reason", "CELLS"));
      String no = v.get(at.get("withdrawal_no"));
      if (no.isEmpty() || no.length() > 128) throw new BizException(400, "IMPORT_FORMAT", "第 " + line + " 行提现号为空或太长", Map.of("line", line, "reason", "NO"));
      if (!nos.add(no)) throw new BizException(400, "IMPORT_FORMAT", "第 " + line + " 行提现号 " + no + " 重复", Map.of("line", line, "reason", "DUP", "no", no));
      String raw = v.get(at.get("amount"));
      BigDecimal amt;
      try {
        amt = new BigDecimal(raw).setScale(2, RoundingMode.HALF_UP);
      } catch (NumberFormatException e) {
        throw new BizException(400, "IMPORT_FORMAT", "第 " + line + " 行金额不是数字", Map.of("line", line, "reason", "AMOUNT_NAN"));
      }
      if (amt.signum() <= 0 || raw.length() > 64) throw new BizException(400, "IMPORT_FORMAT", "第 " + line + " 行金额不对", Map.of("line", line, "reason", "AMOUNT"));
      Instant created;
      try {
        created = OffsetDateTime.parse(v.get(at.get("created_at"))).toInstant();
      } catch (DateTimeParseException e) {
        throw new BizException(400, "IMPORT_FORMAT", "第 " + line + " 行时间格式不对（要带时区，例如 2026-12-22T11:40:00Z）", Map.of("line", line, "reason", "TIME"));
      }
      out.add(new PayoutRow(line, no, v.get(at.get("merchant_ref")), v.get(at.get("customer_id")), v.get(at.get("chain")), v.get(at.get("to_address")),
          raw, amt, v.get(at.get("status")).toLowerCase(Locale.ROOT), created));
    }
    return out;
  }

  /** 一行 CSV：逗号分隔，单元格可以用双引号包（里面两个双引号代表一个） */
  static List<String> cells(String line) {
    List<String> out = new ArrayList<>();
    StringBuilder cur = new StringBuilder();
    boolean quoted = false;
    for (int k = 0; k < line.length(); k++) {
      char ch = line.charAt(k);
      if (quoted) {
        if (ch == '"' && k + 1 < line.length() && line.charAt(k + 1) == '"') {
          cur.append('"');
          k++;
        } else if (ch == '"') {
          quoted = false;
        } else {
          cur.append(ch);
        }
      } else if (ch == '"') {
        quoted = true;
      } else if (ch == ',') {
        out.add(cur.toString().strip());
        cur.setLength(0);
      } else {
        cur.append(ch);
      }
    }
    out.add(cur.toString().strip());
    return out;
  }

  // ---------------------------------------------------------------- 到账

  /**
   * 比对到账（ZJ-06）：从恢复点 − 1 小时那天到今天，按服务器日逐天拉 TopUP 到账（全部客户）。库里没有入金单、到账时刻在比对起点之后的记
   * {@link ReconDiffs#RESTORE_ORPHAN_DEPOSIT}（补单入账了结）。有客户没查到（TopUP 出错）的天算"没拉完"，返回里列出来，下次再点。
   */
  public Map<String, Object> scanArrivals(AdminContext ctx) {
    RestoreGate.State s = restore.state().orElseThrow(() -> new BizException(409, "RESTORE_NONE", "没有恢复数据记录，不用比对"));
    if (s.restorePointUtc() == null) throw new BizException(409, "RESTORE_NONE", "恢复记录里没有恢复点，不能比对");
    Instant fromAt = s.restorePointUtc().minus(LOOKBACK).toInstant(ZoneOffset.UTC);
    LocalDate day = ServerTime.serverDay(fromAt);
    LocalDate today = ServerTime.serverDay(clock.instant());
    int fresh = 0;
    int seen = 0;
    List<String> incomplete = new ArrayList<>();
    List<String> newRefs = new ArrayList<>();
    for (; !day.isAfter(today); day = day.plusDays(1)) {
      TopUpArrivals.Day d = arrivals.arrivals(day);
      if (!d.failedCustomers().isEmpty()) incomplete.add(day.toString());
      for (TopUpArrivals.Arrival a : d.arrivals()) {
        if (a.fundTxId() != null || a.at() == null || a.at().isBefore(fromAt)) continue;
        BigDecimal paid;
        try {
          paid = new BigDecimal(a.amountRaw()).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException | NullPointerException e) {
          paid = null;
        }
        boolean isNew = diffs.record(new ReconDiffs.NewDiff(ServerTime.serverDay(a.at()), ReconDiffs.PARTY_TOPUP, ReconDiffs.RESTORE_ORPHAN_DEPOSIT,
            a.depositId(), a.customerId(), null, null, paid, a.amountRaw(),
            "恢复点之后 TopUP 有这笔到账、库里没有入金单：" + a.chain() + " 实付 " + a.amountRaw() + "，到账时刻 " + ServerTime.toWall(a.at())
                + "。按实付补单入账了结（补单入账 24 小时内不能出金）"));
        if (isNew) {
          fresh++;
          newRefs.add(a.depositId());
        } else {
          seen++;
        }
      }
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("orphansNew", fresh);
    after.put("orphansSeen", seen);
    after.put("incompleteDays", incomplete);
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "restore_state", "1", "比对恢复后到账", null, after,
        null, ctx.ip(), null, false));
    if (fresh > 0) alert("TopUP 到账", fresh, newRefs);
    Map<String, Object> out = new LinkedHashMap<>(after);
    out.put("complete", incomplete.isEmpty());
    out.put("page", page(ctx));
    return out;
  }

  /** 孤儿成交只认这三种单号：钱包 → MT5、MT5 → 钱包、互转子单（备注都是 CRM#单号）；别的类型码不是改 MT5 余额的，留给日对账 */
  static final Set<String> DEAL_DOC_TYPES = Set.of("W2M", "M2W", "TRF");
  /** 每天一份：补拉完成标记在、最后一页不满、没有 V47 之前的旧记录才算拉完（和日对账同一道闸，Mt5ReconService.gate） */
  static final String REFILL_DONE_SQL = "SELECT COUNT(*) FROM settle_run WHERE server_day=? AND refill_done_utc IS NOT NULL AND refill_last_partial=1"
      + " AND NOT EXISTS (SELECT 1 FROM refill_seen s WHERE s.server_day=? AND s.action IS NULL)";

  /** 按唯一键 uk_recon_diff 找日对账记的那一条（同一个 server_day、同一个成交号），只关没处理完的 */
  static final String CLOSE_NON_CRM_SQL = "UPDATE recon_diff SET status=?, handled_by=?, handled_at_utc=?, handle_method=?, handle_reason=?"
      + " WHERE server_day=? AND party=? AND diff_type=? AND ref_no=? AND status IN (?, ?)";

  /** 比对到的一笔孤儿成交 */
  record OrphanDeal(LocalDate day, long deal, long login, String profitRaw, BigDecimal amount, String txNo, Long customerId) {}

  /**
   * 比对 MT5 成交（ZJ-06，B7-5 ②，主会话 01-01 定做法 A）：从恢复点 − 1 小时那天到今天，逐天读夜间任务链整天补拉记下的余额类成交
   * （{@code refill_seen}，action ≥ 2），备注 CRM#单号、单号是 W2M / M2W / TRF、库里没有这张资金单的记 {@link ReconDiffs#RESTORE_ORPHAN_DEAL}。
   * <p><b>只读、不触发拉取</b>：整天补拉没做完的天（含今天，过了服务器日夜间链才补拉）不比，列在返回的 {@code incompleteDays} 里，下次再点。
   * crm 自己列不出"某天全部余额成交"（网关只按备注精确查），能整天拉的只有返佣的补拉（契约 E 的包内方法），恢复期间从网页触发算佣副作用说不清，不做。
   * <p><b>方向</b>按成交金额正负：MT5 加了钱（钱包 → MT5、互转第 2 段）差异上的 crm 金额记正数，客户多拿了钱，加"恢复后差异"限制，处理是从主钱包扣回；
   * MT5 扣了钱（MT5 → 钱包、互转第 1 段）记负数，客户少拿了钱，不加限制，处理是补加进主钱包（都走调账审批，审批通过才动钱）。
   * 比对的人记为这条差异的记录人，不能自己发起扣回 / 补加（超管例外，同导入付款清单）。
   */
  public Map<String, Object> scanDeals(AdminContext ctx) {
    RestoreGate.State s = restore.state().orElseThrow(() -> new BizException(409, "RESTORE_NONE", "没有恢复数据记录，不用比对"));
    if (s.restorePointUtc() == null) throw new BizException(409, "RESTORE_NONE", "恢复记录里没有恢复点，不能比对");
    Instant fromAt = s.restorePointUtc().minus(LOOKBACK).toInstant(ZoneOffset.UTC);
    LocalDate today = ServerTime.serverDay(clock.instant());
    List<String> incomplete = new ArrayList<>();
    List<OrphanDeal> found = new ArrayList<>();
    for (LocalDate day = ServerTime.serverDay(fromAt); !day.isAfter(today); day = day.plusDays(1)) {
      Long done = jdbc.queryForObject(REFILL_DONE_SQL, Long.class, java.sql.Date.valueOf(day), java.sql.Date.valueOf(day));
      if (done == null || done == 0) {
        incomplete.add(day.toString());
        continue;
      }
      found.addAll(orphanDeals(day));
    }
    int[] counts = new int[3];
    List<String> newRefs = new ArrayList<>();
    Set<Long> restrict = new java.util.TreeSet<>();
    for (OrphanDeal o : found) {
      String ref = String.valueOf(o.deal());
      String detail = "恢复点之后 MT5 有这笔余额成交、库里没有对应资金单：成交 " + o.deal() + "，账号 " + o.login() + "，备注 CRM#" + o.txNo()
          + "，金额 " + o.profitRaw() + "（服务器日 " + o.day() + "）。"
          + (o.customerId() == null ? "认不出客户（账号不在库里）：不能扣回 / 补加，核实后标已处理"
              : o.amount().signum() > 0 ? "MT5 多加了钱：从主钱包扣回 " + o.amount().toPlainString() + "（调账审批通过才扣）"
                  : "MT5 扣了钱、钱包没加：补加进主钱包 " + o.amount().negate().toPlainString() + "（调账审批通过才加）");
      boolean isNew = diffs.record(new ReconDiffs.NewDiff(o.day(), ReconDiffs.PARTY_MT5, ReconDiffs.RESTORE_ORPHAN_DEAL, ref, o.customerId(), null,
          o.amount(), o.amount(), o.profitRaw(), detail, o.login(), null, null));
      jdbc.update(RECORDED_BY_SQL, ctx.staffId(), o.day(), ReconDiffs.PARTY_MT5, ReconDiffs.RESTORE_ORPHAN_DEAL, ref);
      if (isNew) {
        counts[0]++;
        newRefs.add(ref);
      } else {
        counts[1]++;
      }
      if (o.customerId() != null && o.amount().signum() > 0) restrict.add(o.customerId());
      // 日对账先记过的"MT5 余额成交 crm 没有这张单"（MT5_NON_CRM_BALANCE）关掉：这笔由孤儿成交扣回 / 补加，两边只处理一次。
      // 已领取的同样关（认领那边见到孤儿成交会拒，ReconDiffService#acknowledge）；等调账的不会有（这类不走调账）
      counts[2] += jdbc.update(CLOSE_NON_CRM_SQL, ReconDiffs.DONE, ctx.staffId(), ClockConfig.utc(clock), ReconDiffs.METHOD_CLOSE,
          "已记成恢复后孤儿成交（差异类型 RESTORE_ORPHAN_DEAL），由那条扣回 / 补加", o.day(), ReconDiffs.PARTY_MT5, ReconDiffs.MT5_NON_CRM_BALANCE, ref,
          ReconDiffs.OPEN, ReconDiffs.PROCESSING);
    }
    // 多拿了钱的客户加"恢复后差异"限制：一位客户一个事务，先锁客户行、锁后再数（同 importPayouts，#161 审查 🔴2）
    for (long c : restrict) {
      tx.executeWithoutResult(st -> {
        customers.lockForUpdate(c);
        Long open = jdbc.queryForObject(OPEN_GAIN_DEAL_SQL, Long.class, c, ReconDiffs.RESTORE_ORPHAN_DEAL, ReconDiffs.DONE);
        if (open != null && open > 0) restrictions.addBySystem(c, Restrictions.RESTORE_DIFF, "恢复后差异：恢复点之后 MT5 余额成交库里没有对应资金单");
      });
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("orphansNew", counts[0]);
    after.put("orphansSeen", counts[1]);
    after.put("nonCrmClosed", counts[2]);
    after.put("incompleteDays", incomplete);
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), AuditQuery.FUNDS, "restore_state", "1", "比对恢复后 MT5 成交", null, after,
        null, ctx.ip(), null, false));
    if (counts[0] > 0) alert("MT5 余额成交", counts[0], newRefs);
    Map<String, Object> out = new LinkedHashMap<>(after);
    out.put("complete", incomplete.isEmpty());
    out.put("page", page(ctx));
    return out;
  }

  /** 这一天（已拉完）的孤儿成交：余额类、备注 CRM#单号、单号类型对、库里没有这张资金单 */
  private List<OrphanDeal> orphanDeals(LocalDate day) {
    List<OrphanDeal> out = new ArrayList<>();
    jdbc.query("SELECT s.deal, s.login, s.profit_raw, s.comment, a.customer_id FROM refill_seen s LEFT JOIN mt_account a ON a.login = s.login"
        + " WHERE s.server_day = ? AND s.action >= 2 ORDER BY s.deal", rs -> {
          String no = app.crm.common.docno.DocNo.fromMt5Comment(rs.getString("comment"));
          if (no == null || !DEAL_DOC_TYPES.contains(no.substring(0, 3))) return;
          BigDecimal amt;
          try {
            amt = new BigDecimal(rs.getString("profit_raw")).setScale(2, RoundingMode.HALF_UP);
          } catch (NumberFormatException | NullPointerException e) {
            return; // 金额认不出的留给日对账（记 MT5_NON_CRM_BALANCE / 金额不一致）
          }
          if (amt.signum() == 0) return;
          out.add(new OrphanDeal(day, rs.getLong("deal"), rs.getLong("login"), rs.getString("profit_raw"), amt, no, rs.getObject("customer_id", Long.class)));
        }, java.sql.Date.valueOf(day));
    if (out.isEmpty()) return out;
    Set<String> have = new java.util.HashSet<>();
    List<String> nos = out.stream().map(OrphanDeal::txNo).distinct().toList();
    for (int i = 0; i < nos.size(); i += 500) {
      List<String> chunk = nos.subList(i, Math.min(nos.size(), i + 500));
      have.addAll(jdbc.queryForList("SELECT tx_no FROM fund_tx WHERE tx_no IN (" + marks(chunk.size()) + ")", String.class, chunk.toArray()));
    }
    out.removeIf(o -> have.contains(o.txNo()));
    return out;
  }

  private void alert(String what, int n, List<String> refs) {
    try {
      String list = String.join("、", refs.subList(0, Math.min(refs.size(), 20))) + (refs.size() > 20 ? " 等" : "");
      mailer.alertList(TemplateKey.FUND_ALERT, recipients.emailsOf(AlertCategory.RECON), MailVars.of()
          .put("level", "高级", "High")
          .put("what", "恢复后孤儿差异 " + n + " 条（" + what + "）", "Orphan differences after restore: " + n + " (" + what + ")")
          .put("detail", "恢复点之后 " + what + " 有、库里没有对应单子：" + list + "。没处理完之前恢复确认执行不了、出金开关打不开，请在差异页处理。",
              "After the restore point, " + what + " has records missing from crm: " + list + ". Restore confirmation and the withdrawal switch stay blocked "
                  + "until they are settled; handle them on the differences page."));
    } catch (RuntimeException e) {
      log.warn("恢复后孤儿差异提醒没发出去（差异已记）", e);
    }
  }

  // ---------------------------------------------------------------- 页面

  /** 恢复核对页上的"恢复后孤儿差异"块：汇总、差异列表（按数据范围）、最近的导入 */
  public Map<String, Object> page(AdminContext ctx) {
    reconcileLifts(); // #161 审查 🟡1：兜底重算
    Map<String, Object> out = new LinkedHashMap<>();
    RestoreGate.State s = restore.state().orElse(null);
    out.put("present", s != null);
    if (s == null) return out;
    if (s.restorePointUtc() != null) out.put("windowFrom", ServerTime.toWall(s.restorePointUtc().minus(LOOKBACK).toInstant(ZoneOffset.UTC)).toString());
    // 汇总按看的人的数据范围算（crm-scope-fix#1，#161 审查 🟡6），和下面的列表同一口径（认不出客户的差异都算）；全部范围照旧全局
    Summary sum = ctx.dataScope().seesAll() ? summary() : summary(ctx.scope("c.sales_id"));
    out.put("summary", Map.of("total", sum.total(), "done", sum.done(), "waitingAdjustment", sum.waitingAdjustment(), "unsettled", sum.unsettled()));
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(ReconDiffs.RESTORE_ORPHAN_TYPES);
    args.addAll(scope.args());
    Set<Long> blocking = new LinkedHashSet<>(unsettled());
    String in = "?,?,?";
    out.put("diffs", jdbc.query("SELECT d.id, d.diff_type, d.ref_no, d.status, d.party_status, d.crm_amount, d.party_amount, d.party_amount_raw, d.detail, d.found_at_utc,"
        + " d.seen_count, d.handle_method, d.adjustment_fund_tx_id, a.tx_no AS adj_no, a.status AS adj_status, c.customer_no"
        + " FROM recon_diff d LEFT JOIN customer c ON c.id=d.customer_id LEFT JOIN fund_tx a ON a.id=d.adjustment_fund_tx_id"
        + " WHERE d.diff_type IN (" + in + ") AND (d.customer_id IS NULL OR " + scope.sql() + ") ORDER BY d.id DESC LIMIT 500", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          long id = rs.getLong("id");
          m.put("id", id);
          m.put("type", rs.getString("diff_type"));
          m.put("refNo", rs.getString("ref_no"));
          m.put("status", rs.getString("status"));
          m.put("topupStatus", rs.getString("party_status"));
          m.put("customerNo", rs.getString("customer_no"));
          BigDecimal amt = rs.getBigDecimal("party_amount") != null ? rs.getBigDecimal("party_amount") : rs.getBigDecimal("crm_amount");
          m.put("amount", amt == null ? null : amt.setScale(2, RoundingMode.HALF_UP).toPlainString());
          m.put("detail", rs.getString("detail"));
          m.put("foundAt", ServerTime.toWall(rs.getObject("found_at_utc", LocalDateTime.class).toInstant(ZoneOffset.UTC)).toString());
          m.put("seenCount", rs.getInt("seen_count"));
          m.put("handleMethod", rs.getString("handle_method"));
          m.put("adjustmentNo", rs.getString("adj_no"));
          m.put("adjustmentStatus", rs.getString("adj_status"));
          m.put("blocking", blocking.contains(id));
          return m;
        }, args.toArray()));
    out.put("imports", jdbc.query("SELECT id, file_name, rows_total, rows_in_window, orphans_new, orphans_seen, staff_name, created_at"
        + " FROM restore_orphan_import WHERE restore_at_utc=? ORDER BY id DESC LIMIT 20", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("fileName", rs.getString("file_name"));
          m.put("rows", rs.getInt("rows_total"));
          m.put("inWindow", rs.getInt("rows_in_window"));
          m.put("orphansNew", rs.getInt("orphans_new"));
          m.put("orphansSeen", rs.getInt("orphans_seen"));
          m.put("staffName", rs.getString("staff_name"));
          m.put("at", ServerTime.toWall(rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC)).toString());
          return m;
        }, Timestamp.valueOf(s.restoredAtUtc())));
    return out;
  }

  // ---------------------------------------------------------------- 放行条件（RestoreOrphans）

  /** 没处理完、也没挂"已通过·等执行"调账的孤儿差异 */
  @Override
  public List<Long> unsettled() {
    return jdbc.queryForList("SELECT d.id FROM recon_diff d LEFT JOIN fund_tx a ON a.id=d.adjustment_fund_tx_id"
        + " WHERE d.diff_type IN (?,?,?) AND d.status<>? AND NOT (d.status=? AND a.status='APPROVED_WAITING') ORDER BY d.id", Long.class,
        ReconDiffs.RESTORE_ORPHAN_PAYOUT, ReconDiffs.RESTORE_ORPHAN_DEPOSIT, ReconDiffs.RESTORE_ORPHAN_DEAL, ReconDiffs.DONE, ReconDiffs.WAITING_ADJUSTMENT);
  }

  @Override
  public List<Long> notDone() {
    return jdbc.queryForList("SELECT id FROM recon_diff WHERE diff_type IN (?,?,?) AND status<>? ORDER BY id", Long.class,
        ReconDiffs.RESTORE_ORPHAN_PAYOUT, ReconDiffs.RESTORE_ORPHAN_DEPOSIT, ReconDiffs.RESTORE_ORPHAN_DEAL, ReconDiffs.DONE);
  }

  @Override
  public List<Long> adjustmentsToRun() {
    return jdbc.queryForList("SELECT a.id FROM recon_diff d JOIN fund_tx a ON a.id=d.adjustment_fund_tx_id"
        + " WHERE d.diff_type IN (?,?,?) AND d.status=? AND a.status='APPROVED_WAITING' ORDER BY a.updated_at, a.id", Long.class,
        ReconDiffs.RESTORE_ORPHAN_PAYOUT, ReconDiffs.RESTORE_ORPHAN_DEPOSIT, ReconDiffs.RESTORE_ORPHAN_DEAL, ReconDiffs.WAITING_ADJUSTMENT);
  }

  @Override
  public Summary summary() {
    return summary(null);
  }

  /** 汇总；scope 不为空时只数认不出客户的和这个范围里的客户的差异（恢复确认、出金开关这些放行条件一律用全局的 {@link #summary()}） */
  Summary summary(DataScope.Clause scope) {
    List<Object> args = new ArrayList<>(List.of(ReconDiffs.RESTORE_ORPHAN_PAYOUT, ReconDiffs.RESTORE_ORPHAN_DEPOSIT, ReconDiffs.RESTORE_ORPHAN_DEAL));
    if (scope != null) args.addAll(scope.args());
    Map<String, Object> m = jdbc.queryForMap("SELECT COUNT(*) AS total, COALESCE(SUM(d.status='DONE'),0) AS done,"
        + " COALESCE(SUM(d.status='WAITING_ADJUSTMENT' AND a.status='APPROVED_WAITING'),0) AS waiting"
        + " FROM recon_diff d LEFT JOIN fund_tx a ON a.id=d.adjustment_fund_tx_id"
        + (scope == null ? "" : " LEFT JOIN customer c ON c.id=d.customer_id") + " WHERE d.diff_type IN (?,?,?)"
        + (scope == null ? "" : " AND (d.customer_id IS NULL OR " + scope.sql() + ")"), args.toArray());
    int total = ((Number) m.get("total")).intValue();
    int done = ((Number) m.get("done")).intValue();
    int waiting = ((Number) m.get("waiting")).intValue();
    return new Summary(total, done, waiting, total - done - waiting);
  }

  // ---------------------------------------------------------------- 撤限制

  /**
   * 差异标已处理的事务提交后（没有事务时当场）另开事务：是孤儿差异、有客户、这个客户的孤儿差异全部已处理 → 系统撤"恢复后差异"限制
   * 和出金上的同名挂起原因（{@link Restrictions#releaseBySystem}：先锁客户行，条件更新只撤还在的；不发 E-48）。失败只记日志、限制保持（宁可多限制）。
   */
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onSettled(RestoreOrphanSettled e) {
    try {
      liftIfAllDone(e.diffId());
    } catch (RuntimeException ex) {
      log.warn("孤儿差异 {} 处理完后撤恢复后差异限制失败，限制保持", e.diffId(), ex);
    }
  }

  void liftIfAllDone(long diffId) {
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT customer_id, diff_type FROM recon_diff WHERE id=?", diffId);
    if (rows.isEmpty()) return;
    Object c = rows.get(0).get("customer_id");
    if (c == null || !ReconDiffs.RESTORE_ORPHAN_TYPES.contains((String) rows.get(0).get("diff_type"))) return;
    liftCustomer(((Number) c).longValue(), "恢复后孤儿差异全部已处理（最后一条差异 " + diffId + "），系统撤限制");
  }

  /**
   * 这位客户的孤儿差异全部已处理 → 撤"恢复后差异"限制。另开事务，第一句先锁客户行、锁后再数（#161 审查 🔴2，和导入加限制串行）。返回撤没撤。
   */
  boolean liftCustomer(long customerId, String why) {
    Boolean done = liftTx.execute(st -> {
      customers.lockForUpdate(customerId);
      // 加锁读（规则 15，同导入加限制）
      Long open = jdbc.queryForObject(OPEN_ORPHANS_SQL, Long.class,
          customerId, ReconDiffs.RESTORE_ORPHAN_PAYOUT, ReconDiffs.RESTORE_ORPHAN_DEPOSIT, ReconDiffs.RESTORE_ORPHAN_DEAL, ReconDiffs.DONE);
      return open != null && open == 0 && restrictions.releaseBySystem(customerId, Restrictions.RESTORE_DIFF, why);
    });
    return Boolean.TRUE.equals(done);
  }

  /**
   * 兜底重算（#161 审查 🟡1）：提交后撤限制那一步失败 / 进程崩了，限制会一直挂着。打开核对页、导入清单、比对到账时，
   * 对"还挂着恢复后差异限制、孤儿差异却已全部处理"的客户再撤一次（每位客户同样先锁客户行再数）。返回撤了几位。
   */
  int reconcileLifts() {
    int n = 0;
    for (long c : restrictions.activeCustomers(Restrictions.RESTORE_DIFF)) {
      try {
        if (liftCustomer(c, "兜底重算：恢复后孤儿差异全部已处理，系统撤限制")) n++;
      } catch (RuntimeException e) {
        log.warn("兜底撤恢复后差异限制失败（客户 {}），限制保持", c, e);
      }
    }
    return n;
  }

  // ---------------------------------------------------------------- 小工具

  static String mask(String address) {
    if (address == null || address.length() <= 10) return address == null ? "" : address;
    return address.substring(0, 6) + "…" + address.substring(address.length() - 4);
  }

  static String sha256(String content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
