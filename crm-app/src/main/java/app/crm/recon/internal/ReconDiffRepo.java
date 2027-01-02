package app.crm.recon.internal;

import app.crm.common.time.ClockConfig;
import app.crm.recon.api.ReconDiffs;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * {@link ReconDiffs} 的实现。按唯一键 {@code (server_day, party, diff_type, ref_no)} 一条语句"没有就插、有就只更新最后发现时间和次数"：
 * 不先查再插（两轮扫描并发时会撞键），也不先插再在撞键后另发 UPDATE（RR 下两边各拿共享锁再升级会死锁）。
 */
@Component
class ReconDiffRepo implements ReconDiffs {
  private static final Set<String> PARTIES = Set.of(PARTY_TOPUP, PARTY_MT5);

  /** 这位客户某类、某个单号还没处理完的差异（加锁）：钉死 idx_recon_diff_customer（crm-lock-index-check#1：表上有两个以上能用的二级索引，不指定时优化器随统计信息换索引，并发的两个事务锁的顺序不同会死锁，同 #223；scripts/check-lock-index.mjs 检查） */
  static final String OPEN_DIFF_LOCKED_SQL = "SELECT d.id FROM recon_diff d FORCE INDEX (idx_recon_diff_customer) WHERE d.customer_id=? AND d.diff_type=? AND d.ref_no=?"
      + " AND d.status<>? ORDER BY d.id FOR SHARE OF d";

  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final ApplicationEventPublisher events;
  private final app.crm.common.audit.Audit audit;

  ReconDiffRepo(JdbcTemplate jdbc, Clock clock, ApplicationEventPublisher events, app.crm.common.audit.Audit audit) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.events = events;
    this.audit = audit;
  }

  @Override
  public boolean record(NewDiff d) {
    Objects.requireNonNull(d, "diff");
    if (d.serverDay() == null) throw new IllegalArgumentException("差异的服务器日不能为空");
    if (d.party() == null || !PARTIES.contains(d.party())) throw new IllegalArgumentException("对账方只许 " + PARTIES);
    if (d.type() == null || d.type().isBlank() || d.type().length() > 32) throw new IllegalArgumentException("差异类型不能为空、最多 32 字");
    if (d.refNo() == null || d.refNo().isBlank() || d.refNo().length() > 128) throw new IllegalArgumentException("关联号不能为空、最多 128 字");
    if (d.partyAmountRaw() != null && d.partyAmountRaw().length() > 64) throw new IllegalArgumentException("对方金额原文最多 64 字");
    // 插 / 撞上已有差异的外键给客户行加共享锁（#177 方向 B）；认不出客户的（customer_id 空）不锁客户行
    if (d.customerId() != null) app.crm.customer.api.CustomerLocks.requireHeld(d.customerId(), "记对账差异 recon_diff");
    LocalDateTime now = ClockConfig.utc(clock);
    // 新插：影响 1 行；已有、更新了 last_seen / seen_count：影响 2 行（MySQL 的约定，seen_count 每次都变，所以不会是 0）
    int n = jdbc.update("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, fund_tx_id, crm_amount, party_amount,"
            + " party_amount_raw, detail, status, found_at_utc, last_seen_at_utc, seen_count, login, crm_volume_raw, party_volume_raw, ib_id)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,1,?,?,?,?)"
            + " ON DUPLICATE KEY UPDATE last_seen_at_utc = ?, seen_count = seen_count + 1",
        d.serverDay(), d.party(), d.type(), d.refNo(), d.customerId(), d.fundTxId(), d.crmAmount(), d.partyAmount(), d.partyAmountRaw(),
        clip(d.detail(), 500), OPEN, now, now, d.login(), d.crmVolumeRaw(), d.partyVolumeRaw(), d.ibId(), now);
    return n == 1;
  }

  @Override
  public boolean recordWithoutCustomer(NewDiff d) {
    Objects.requireNonNull(d, "diff");
    if (d.customerId() != null) throw new IllegalArgumentException("recordWithoutCustomer 只给认不出客户的差异用");
    checkNoCustomer(d);
    LocalDateTime now = ClockConfig.utc(clock);
    int n = jdbc.update("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, fund_tx_id, crm_amount, party_amount,"
            + " party_amount_raw, detail, status, found_at_utc, last_seen_at_utc, seen_count, login, crm_volume_raw, party_volume_raw, ib_id)"
            + " VALUES (?,?,?,?,NULL,?,?,?,?,?,?,?,?,1,?,?,?,?)"
            + " ON DUPLICATE KEY UPDATE last_seen_at_utc = ?, seen_count = seen_count + 1",
        d.serverDay(), d.party(), d.type(), d.refNo(), d.fundTxId(), d.crmAmount(), d.partyAmount(), d.partyAmountRaw(),
        clip(d.detail(), 500), OPEN, now, now, d.login(), d.crmVolumeRaw(), d.partyVolumeRaw(), d.ibId(), now);
    return n == 1;
  }

  @Override
  public String recordContentConflict(NewDiff d) {
    Objects.requireNonNull(d, "diff");
    if (d.refNo() == null || !d.refNo().matches("[0-9]{1,20}")) throw new IllegalArgumentException("关联号给 deal 号（数字）");
    String like = d.refNo() + "#%";
    List<Map<String, Object>> last = jdbc.queryForList("SELECT ref_no, detail FROM recon_diff WHERE server_day = ? AND party = ? AND diff_type = ?"
        + " AND (ref_no = ? OR ref_no LIKE ?) ORDER BY id DESC LIMIT 1", d.serverDay(), d.party(), d.type(), d.refNo(), like);
    // crm-batch-b#1（遗留 返佣与IB B1）：租约失效时两轮同时算出同一个 #n。以前"撞键就累加次数"，后写的那份内容不同也被当成同一条、丢了。
    // 现在从上面读到的最后一个号起（只当起点，快照里看不到的号靠撞键往上找），一句 INSERT … ON DUPLICATE KEY UPDATE 按内容分三种：
    // 新插入 → 记下这个号；号已被占、内容一样 → 又见到一次（次数 + 1）；号已被占、内容不同 → 不改那一行，换下一个号。
    // 不在撞键后加锁读（#339 审查 crm-review#63 🔴1：违反规则 15 / 规则 9 / LockingReadTest）
    String ref = last.isEmpty() ? d.refNo() : (String) last.get(0).get("ref_no");
    for (int i = 0; i < CONFLICT_RETRIES; i++) {
      switch (upsertConflict(withRef(d, ref))) {
        case INSERTED: return ref;
        case SAME: return null;
        default: ref = d.refNo() + "#" + (copyNo(ref) + 1);
      }
    }
    throw new IllegalStateException("成交 " + d.refNo() + " 的内容冲突连续 " + CONFLICT_RETRIES + " 次撞上同一个关联号，没记上（下一轮再见到会补）");
  }

  /** 没有客户的差异的字段检查（{@link #recordWithoutCustomer}、{@link #upsertConflict} 共用） */
  private static void checkNoCustomer(NewDiff d) {
    if (d.serverDay() == null) throw new IllegalArgumentException("差异的服务器日不能为空");
    if (d.party() == null || !PARTIES.contains(d.party())) throw new IllegalArgumentException("对账方只许 " + PARTIES);
    if (d.type() == null || d.type().isBlank() || d.type().length() > 32) throw new IllegalArgumentException("差异类型不能为空、最多 32 字");
    if (d.refNo() == null || d.refNo().isBlank() || d.refNo().length() > 128) throw new IllegalArgumentException("关联号不能为空、最多 128 字");
    if (d.partyAmountRaw() != null && d.partyAmountRaw().length() > 64) throw new IllegalArgumentException("对方金额原文最多 64 字");
  }

  /** 同一笔成交的内容冲突，撞关联号最多换几次号 */
  static final int CONFLICT_RETRIES = 20;

  enum Upsert { INSERTED, SAME, TAKEN }

  /**
   * 内容冲突记一行：关联号没被占 → 插入；被占且内容一样（{@code <=>}，说明可以是 null）→ 次数 + 1、更新最后见到；被占且内容不同 → 那一行一个字段都不改。
   * 怎么分：影响行数 2 = 改了已有行（内容一样）；插入会生成自增 id（驱动的 getGeneratedKeys 有值）；都不是 = 内容不同。
   * 连接默认"找到的行数"（Connector/J useAffectedRows=false）时内容不同回 1、按"改到的行数"时回 0，两种都按"没生成 id"认，不靠 0 和 1 区分。
   */
  private Upsert upsertConflict(NewDiff d) {
    if (d.customerId() != null) throw new IllegalArgumentException("内容冲突只给认不出客户的差异用");
    checkNoCustomer(d);
    LocalDateTime now = ClockConfig.utc(clock);
    String detail = clip(d.detail(), 500);
    Object[] args = {d.serverDay(), d.party(), d.type(), d.refNo(), d.fundTxId(), d.crmAmount(), d.partyAmount(), d.partyAmountRaw(),
        detail, OPEN, now, now, d.login(), d.crmVolumeRaw(), d.partyVolumeRaw(), d.ibId(), now};
    org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
    int n = jdbc.update(con -> {
      java.sql.PreparedStatement ps = con.prepareStatement("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, fund_tx_id,"
          + " crm_amount, party_amount, party_amount_raw, detail, status, found_at_utc, last_seen_at_utc, seen_count, login, crm_volume_raw,"
          + " party_volume_raw, ib_id) VALUES (?,?,?,?,NULL,?,?,?,?,?,?,?,?,1,?,?,?,?)"
          + " ON DUPLICATE KEY UPDATE last_seen_at_utc = IF(detail <=> VALUES(detail), ?, last_seen_at_utc),"
          + " seen_count = IF(detail <=> VALUES(detail), seen_count + 1, seen_count)", java.sql.Statement.RETURN_GENERATED_KEYS);
      for (int k = 0; k < args.length; k++) ps.setObject(k + 1, args[k]);
      return ps;
    }, keys);
    if (n == 2) return Upsert.SAME;
    return keys.getKeyList().isEmpty() ? Upsert.TAKEN : Upsert.INSERTED;
  }

  /** deal号 → 1，deal号#n → n */
  private static int copyNo(String ref) {
    int i = ref.indexOf('#');
    return i < 0 ? 1 : Integer.parseInt(ref.substring(i + 1));
  }

  private static NewDiff withRef(NewDiff d, String ref) {
    return new NewDiff(d.serverDay(), d.party(), d.type(), ref, d.customerId(), d.fundTxId(), d.crmAmount(), d.partyAmount(), d.partyAmountRaw(), d.detail(),
        d.login(), d.crmVolumeRaw(), d.partyVolumeRaw(), d.ibId());
  }

  @Override
  public Diff find(long diffId) {
    var rows = jdbc.query("SELECT id, party, diff_type, ref_no, customer_id, crm_amount, status, claimed_by, ib_id, crm_volume_raw, party_volume_raw"
        + " FROM recon_diff WHERE id=?",
        (rs, i) -> new Diff(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getObject(5, Long.class), rs.getBigDecimal(6),
            rs.getString(7), rs.getObject(8, Long.class), rs.getObject(9, Long.class), rs.getObject(10, Long.class), rs.getObject(11, Long.class)), diffId);
    return rows.isEmpty() ? null : rows.get(0);
  }

  @Override
  public Diff findVisible(app.crm.admin.api.AdminContext ctx, long diffId, String api) {
    app.crm.common.web.DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new java.util.ArrayList<>(scope.args());
    args.add(diffId);
    var rows = jdbc.query("SELECT d.id, d.party, d.diff_type, d.ref_no, d.customer_id, d.crm_amount, d.status, d.claimed_by, d.ib_id, d.crm_volume_raw,"
        + " d.party_volume_raw FROM recon_diff d LEFT JOIN customer c ON c.id=d.customer_id WHERE (" + scope.sql() + ")"
        + (ctx.dataScope().seesAll() ? "" : " AND d.customer_id IS NOT NULL") + " AND d.id=?",
        (rs, i) -> new Diff(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getObject(5, Long.class), rs.getBigDecimal(6),
            rs.getString(7), rs.getObject(8, Long.class), rs.getObject(9, Long.class), rs.getObject(10, Long.class), rs.getObject(11, Long.class)),
        args.toArray());
    if (!rows.isEmpty()) return rows.get(0);
    if (find(diffId) != null) {
      audit.writeAlone(new app.crm.common.audit.Audit.Entry(app.crm.common.audit.Audit.Actor.staff(ctx.staffId(), ctx.name()), "账号与权限", "recon_diff",
          String.valueOf(diffId), "越权访问", null, null, Map.of("api", api, "why", "不在数据范围"), ctx.ip(), null, false));
    }
    throw new app.crm.common.error.BizException(404, NOT_FOUND_CODE, NOT_FOUND_TEXT);
  }

  @Override
  public boolean beginAdjustment(long diffId, long customerId, long staffId, boolean admin) {
    return jdbc.update("UPDATE recon_diff SET status=?, wait_since_utc=?, reminded_day=NULL"
        + " WHERE id=? AND status=? AND claimed_by=? AND adjustment_fund_tx_id IS NULL"
        // 佣金类只认按 IB 拆的（扣回对象 ib_id，整笔一条为空不能扣）；客户核对在事务外按 ib_id 找 IB 的客户做（ib_id 写入后不变）。别的类型按差异上的客户
        + " AND ((diff_type IN (?, ?) AND ib_id IS NOT NULL) OR (diff_type NOT IN (?, ?) AND customer_id=?))"
        // B6-5：出金退回后又付的，先改判已完成才能扣回（R-05-16）；B6-6：划转"MT5 有、crm 没完成"先改判完成才能扣回 / 补加
        + " AND (diff_type NOT IN (?, ?) OR handle_method = ?)"
        // 第 7 批 B7-5 #161 复审：导入这条孤儿付款的人不能发起扣回
        + " AND (diff_type <> ? OR ? OR ((recorded_by IS NULL OR recorded_by <> ?) AND (party_status_by IS NULL OR party_status_by <> ?)))"
        // B7-5 ②：比对时记下这条孤儿成交的人不能发起扣回 / 补加（超管例外）
        + " AND (diff_type <> ? OR ? OR recorded_by IS NULL OR recorded_by <> ?)",
        WAITING_ADJUSTMENT, ClockConfig.utc(clock), diffId, PROCESSING, staffId, DEAL_MISSING, VOLUME_MISMATCH, DEAL_MISSING, VOLUME_MISMATCH,
        customerId, PAYOUT_PAID_AFTER_REFUND, CRM_NOT_DONE, METHOD_REJUDGE, RESTORE_ORPHAN_PAYOUT, admin, staffId, staffId,
        RESTORE_ORPHAN_DEAL, admin, staffId) > 0;
  }

  @Override
  public boolean importedBy(long diffId, long staffId) {
    // B7-5 ②：孤儿成交的"记录人"是比对的人（recorded_by）
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE id=? AND diff_type IN (?, ?) AND (recorded_by=? OR party_status_by=?)", Long.class,
        diffId, RESTORE_ORPHAN_PAYOUT, RESTORE_ORPHAN_DEAL, staffId, staffId);
    return n != null && n > 0;
  }

  @Override
  public void attachAdjustment(long diffId, long fundTxId) {
    int n = jdbc.update("UPDATE recon_diff SET adjustment_fund_tx_id=? WHERE id=? AND status=? AND adjustment_fund_tx_id IS NULL",
        fundTxId, diffId, WAITING_ADJUSTMENT);
    if (n != 1) throw new IllegalStateException("差异 " + diffId + " 不在等调账、或已经挂了别的调账单");
  }

  @Override
  public void finishAdjustment(long diffId, long fundTxId, String method) {
    int n = jdbc.update("UPDATE recon_diff SET status=?, handled_by=claimed_by, handled_at_utc=?, handle_method=?, handle_fund_tx_id=?"
        + " WHERE id=? AND adjustment_fund_tx_id=? AND status=?",
        DONE, ClockConfig.utc(clock), method, fundTxId, diffId, fundTxId, WAITING_ADJUSTMENT);
    // B7-5：孤儿差异标已处理后，提交后另开事务看要不要撤"恢复后差异"限制（不是孤儿差异的，监听那边直接跳过）
    if (n == 1) events.publishEvent(new RestoreOrphanSettled(diffId));
  }

  @Override
  public void reopenAdjustment(long fundTxId) {
    // 按调账单号找行，钉 idx_recon_diff_adjustment（crm-a-batch#3#3：UPDATE 也查索引，status 上另有两个索引，优化器可能换）
    jdbc.update("UPDATE recon_diff FORCE INDEX (idx_recon_diff_adjustment) SET status=?, adjustment_fund_tx_id=NULL, claimed_by=NULL, claimed_at_utc=NULL, wait_since_utc=NULL,"
        + " reminded_day=NULL WHERE adjustment_fund_tx_id=? AND status=?",
        OPEN, fundTxId, WAITING_ADJUSTMENT);
  }

  @Override
  public boolean finishMakeup(long diffId, long staffId, long fundTxId) {
    boolean ok = jdbc.update("UPDATE recon_diff SET status=?, handled_by=?, handled_at_utc=?, handle_method=?, handle_fund_tx_id=?, fund_tx_id=?"
        + " WHERE id=? AND party=? AND diff_type IN (?, ?) AND status=? AND claimed_by=?",
        DONE, staffId, ClockConfig.utc(clock), METHOD_MAKEUP, fundTxId, fundTxId, diffId, PARTY_TOPUP, TOPUP_MISSING, RESTORE_ORPHAN_DEPOSIT, PROCESSING,
        staffId) == 1;
    // B7-5：恢复后孤儿入金补单了结（少拿钱的一方，本来不加限制；统一发事件，监听那边按客户判）
    if (ok) events.publishEvent(new RestoreOrphanSettled(diffId));
    return ok;
  }

  @Override
  public java.util.Set<Long> lockImporters(long diffId) {
    java.util.Set<Long> out = new java.util.HashSet<>();
    jdbc.query("SELECT d.diff_type, d.recorded_by, d.party_status_by FROM recon_diff d WHERE d.id=? FOR UPDATE OF d", rs -> {
      // crm-batch-b#7（#355 审查 🟡2）：孤儿成交的记录人（比对的人，recorded_by）同样带回，扣回 / 补加调账审批要用
      if (!RESTORE_ORPHAN_PAYOUT.equals(rs.getString(1)) && !RESTORE_ORPHAN_DEAL.equals(rs.getString(1))) return;
      Long a = rs.getObject(2, Long.class);
      Long b = rs.getObject(3, Long.class);
      if (a != null) out.add(a);
      if (b != null) out.add(b);
    }, diffId);
    return java.util.Set.copyOf(out);
  }

  @Override
  public boolean markRejudged(long diffId, long staffId) {
    return jdbc.update("UPDATE recon_diff SET handle_method=?, handled_by=?, handled_at_utc=?"
        + " WHERE id=? AND ((party=? AND diff_type=?) OR (party=? AND diff_type=?)) AND status=? AND claimed_by=? AND handle_method IS NULL",
        METHOD_REJUDGE, staffId, ClockConfig.utc(clock), diffId, PARTY_TOPUP, PAYOUT_PAID_AFTER_REFUND, PARTY_MT5, CRM_NOT_DONE, PROCESSING, staffId) == 1;
  }

  @Override
  public Long openDiff(long customerId, String type, String refNo) {
    var ids = jdbc.queryForList("SELECT id FROM recon_diff WHERE customer_id=? AND diff_type=? AND ref_no=? AND status<>? ORDER BY id LIMIT 1",
        Long.class, customerId, type, refNo, DONE);
    return ids.isEmpty() ? null : ids.get(0);
  }

  @Override
  public Long openDiffLocked(long customerId, String type, String refNo) {
    var ids = jdbc.queryForList(OPEN_DIFF_LOCKED_SQL, Long.class, customerId, type, refNo, DONE);
    return ids.isEmpty() ? null : ids.get(0);
  }

  private static String clip(String s, int max) {
    if (s == null) return null;
    return s.codePointCount(0, s.length()) <= max ? s : s.substring(0, s.offsetByCodePoints(0, max));
  }
}
