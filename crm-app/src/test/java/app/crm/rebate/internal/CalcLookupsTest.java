package app.crm.rebate.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.customer.api.Customers;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * B214/B222：提佣核对批量重算在内存里挑段（{@link CalcLookups#segAt}、{@link CalcLookups#verAt}），要和写明细逐条查库的 SQL（{@link CalcLookups#SEG_AT}、
 * {@link CalcLookups#VER_AT}）挑出同一段。造一个没人用的账号，写一组故意刁钻的组段 / 归属段（起点为空、起点相同靠 id 定、段落重叠、终点 = 查询时刻、带毫秒的时刻），
 * 在每个边界前后逐一比两边的结果。另一组用例（{@link #versionLookupsMatchDirect}）造一条三人链，比链路额度版本、方案版本、上级段、账号、格子、额度、人员。
 * 九样查询都比了：account、attrAt、groupAt、chainAt、planVersionAt、has、rates、members、parentAt。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b214-lookups"})
@ActiveProfiles("test")
class CalcLookupsTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired Customers customers;

  static final LocalDateTime T0 = LocalDateTime.parse("2031-03-01T10:00:00");
  static final LocalDateTime T1 = T0.plusHours(1);
  static final LocalDateTime T2 = T0.plusHours(2);
  static final LocalDateTime T3 = T0.plusHours(3);
  /** 组段同一账号只能有一段终点为空（uk_account_group_log_open），别的"不封口"段用很远的终点 */
  static final LocalDateTime FAR = T3.plusYears(100);

  long login() {
    return 9_000_000_000L + ThreadLocalRandom.current().nextLong(1_000_000_000L);
  }

  void seg(long login, String group, Long ib, LocalDateTime from, LocalDateTime to) {
    jdbc.update("INSERT INTO account_group_log (login, old_group, new_group, effective_from_mt5_utc, effective_to_mt5_utc) VALUES (?, NULL, ?, ?, ?)", login, group, from, to);
    jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, ?, ?, 'OPEN', NOW(3))", login, ib,
        from, to);
  }

  static List<LocalDateTime> probes() {
    List<LocalDateTime> out = new ArrayList<>();
    for (LocalDateTime b : List.of(T0, T1, T2, T3)) {
      out.add(b.minusSeconds(1));
      out.add(b);
      out.add(b.plusNanos(500_000_000));
      out.add(b.plusSeconds(1));
    }
    out.add(T0.minusYears(5));
    out.add(T3.plusYears(5));
    return out;
  }

  @Test
  @DisplayName("段落类（组段、归属段、上级段同一条件）：内存挑段和逐条 SQL 每个边界前后都一致")
  void segmentsMatchSql() {
    long login = login();
    seg(login, "g-null-null", 6L, null, FAR); // 起点终点都为空、id 小：被后面同样起点为空的段盖过
    seg(login, "g-null-open", 1L, null, T1); // 第一段（不设起点）
    seg(login, "g-T0-open", 2L, T0, null); // 和上一段在 [T0, T1) 重叠：起点非空的优先
    seg(login, "g-T1-T2-a", 3L, T1, T2);
    seg(login, "g-T1-T2-b", null, T1, T2); // 起点相同：id 大的优先；归属段里上级为空
    seg(login, "g-T2-T3", 5L, T2, T3); // 终点 = T3：T3 不在段里
    CalcLookups direct = CalcLookups.direct(jdbc);
    CalcLookups pre = CalcLookups.preloaded(jdbc);
    List<String> seen = new ArrayList<>();
    for (LocalDateTime t : probes()) {
      assertThat(pre.groupAt(login, t)).as("组段 t=%s", t).isEqualTo(direct.groupAt(login, t));
      assertThat(pre.attrAt(login, t)).as("归属段 t=%s", t).isEqualTo(direct.attrAt(login, t));
      seen.add(direct.groupAt(login, t));
    }
    // 造的数真的覆盖了这几种情况（不是两边都返回同一个默认值）
    assertThat(seen).contains("g-null-open", "g-T0-open", "g-T1-T2-b", "g-T2-T3").doesNotContain("g-T1-T2-a", "g-null-null");
    assertThat(direct.groupAt(login() + 1, T0)).isNull();
    assertThat(pre.groupAt(login() + 1, T0)).isNull();
  }

  @Test
  @DisplayName("版本类（链路额度版本、方案绑定、方案版本同一条件）：起点为空的不算、起点降序 id 降序——内存挑段和 VER_AT 的 SQL 每个边界前后都一致")
  void versionsMatchSql() {
    long login = login();
    seg(login, "v-null", 1L, null, FAR); // 起点为空：版本类不算
    seg(login, "v-T0-T2", 2L, T0, T2);
    seg(login, "v-T1-open-a", 3L, T1, FAR);
    seg(login, "v-T1-open-b", 4L, T1, null);
    seg(login, "v-T2-T3", 5L, T2, T3);
    List<CalcLookups.Seg> all = jdbc.query(CalcLookups.GROUP, (rs, i) -> new CalcLookups.Seg(rs.getLong(1), rs.getObject(2, LocalDateTime.class),
        rs.getObject(3, LocalDateTime.class), null, rs.getString(4)), login);
    List<String> seen = new ArrayList<>();
    for (LocalDateTime t : probes()) {
      List<String> sql = jdbc.queryForList("SELECT new_group FROM account_group_log WHERE login = ?" + CalcLookups.VER_AT, String.class, login, t, t);
      CalcLookups.Seg mem = CalcLookups.verAt(all, t);
      assertThat(mem == null ? null : mem.text()).as("t=%s", t).isEqualTo(sql.isEmpty() ? null : sql.get(0));
      seen.add(mem == null ? null : mem.text());
    }
    assertThat(seen).contains(null, "v-T0-T2", "v-T1-open-b", "v-T2-T3").doesNotContain("v-null", "v-T1-open-a");
  }

  // ------------------------------------------------------------------ 版本类、上级段、账号、格子 / 额度 / 人员（复审 🟡1）

  static final LocalDateTime T2_10 = T2.plusMinutes(10);
  static final LocalDateTime T2_30 = T2.plusMinutes(30);

  long ib(Long parent) {
    String email = "b214lk" + System.nanoTime() + "@example.test";
    long c = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "B214", null, null, "自然流量", null, "127.0.0.1",
        LocalDateTime.of(2026, 12, 20, 2, 0)));
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, ?, 1, NULL, 'ACTIVE', ?, ?)", c, parent,
        T0.minusYears(1), T0.minusYears(1));
    return jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, c);
  }

  long customerOf(long ib) {
    return jdbc.queryForObject("SELECT customer_id FROM ib_node WHERE id = ?", Long.class, ib);
  }

  void parent(long ib, Long parent, LocalDateTime from, LocalDateTime to) {
    jdbc.update("INSERT INTO ib_parent_log (ib_id, parent_ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, ?, ?, 'B214', NOW(3))", ib, parent,
        from, to);
  }

  long plan() {
    String name = "B214-" + System.nanoTime();
    jdbc.update("INSERT INTO rebate_plan (name, status, created_by, created_at, updated_at) VALUES (?, 'ACTIVE', 1, NOW(3), NOW(3))", name);
    return jdbc.queryForObject("SELECT id FROM rebate_plan WHERE name = ?", Long.class, name);
  }

  long planVersion(long plan, int no, String status, LocalDateTime from, LocalDateTime to) {
    jdbc.update("INSERT INTO plan_version (plan_id, version_no, status, content_json, effective_from_mt5_utc, effective_to_mt5_utc, created_by, created_at, updated_at)"
        + " VALUES (?, ?, ?, JSON_OBJECT(), ?, ?, 1, NOW(3), NOW(3))", plan, no, status, from, to);
    return jdbc.queryForObject("SELECT id FROM plan_version WHERE plan_id = ? AND version_no = ?", Long.class, plan, no);
  }

  void bind(long ib, long plan, LocalDateTime from, LocalDateTime to) {
    jdbc.update("INSERT INTO ib_plan_binding (ib_id, plan_id, effective_from_mt5_utc, effective_from_server, effective_from_offset, effective_to_mt5_utc, source, created_at)"
        + " VALUES (?, ?, ?, ?, 2, ?, 'B214', NOW(3))", ib, plan, from, from.plusHours(2), to);
  }

  long chain(long bottom, long plan, int no, String status, LocalDateTime from, LocalDateTime to, List<Long> members, String group, String rate) {
    jdbc.update("INSERT INTO chain_quota_version (bottom_ib_id, version_no, status, origin, plan_id, content_json, effective_from_mt5_utc, effective_to_mt5_utc, created_by,"
        + " created_at, updated_at) VALUES (?, ?, ?, 'QUOTA', ?, JSON_OBJECT(), ?, ?, 1, NOW(3), NOW(3))", bottom, no, status, plan, from, to);
    long v = jdbc.queryForObject("SELECT id FROM chain_quota_version WHERE bottom_ib_id = ? AND version_no = ?", Long.class, bottom, no);
    for (int i = 0; i < members.size(); i++) {
      jdbc.update("INSERT INTO chain_quota_member (chain_version_id, ib_id, layer) VALUES (?, ?, ?)", v, members.get(i), i + 1);
      jdbc.update("INSERT INTO chain_quota (chain_version_id, group_name, symbol_group, symbol, ib_id, rate_per_lot) VALUES (?, ?, 'Forex\\\\Major', '', ?, ?)", v, group,
          members.get(i), new BigDecimal(rate).add(BigDecimal.valueOf(i)));
    }
    return v;
  }

  static List<LocalDateTime> versionProbes() {
    List<LocalDateTime> out = new ArrayList<>(probes());
    for (LocalDateTime b : List.of(T2_10, T2_30)) {
      out.add(b.minusSeconds(1));
      out.add(b);
      out.add(b.plusNanos(500_000_000));
    }
    return out;
  }

  @Test
  @DisplayName("复审 🟡1：链路额度版本 / 方案绑定 / 方案版本 / 上级段 / 账号 / 格子 / 额度 / 人员——同一 IB 两个方案版本、草稿和待复核版本不算、中途换绑方案、链路版本切换、"
      + "起点为空的已取代版本不算、换上级：preloaded 和 direct 在每个边界前后一致")
  void versionLookupsMatchDirect() {
    String group = "real\\b214-" + System.nanoTime();
    long x = ib(null);
    long y = ib(x);
    long z = ib(y);
    parent(x, null, null, null);
    parent(y, x, null, null);
    parent(z, y, null, T1); // 换上级：T1 起 z 直接挂 x
    parent(z, x, T1, null);
    // 方案 P1：v0 已取代但起点为空（版本类不算）、v1 [T0, T2)、v2 [T2, ∞)、草稿 v3 T1 起、待复核 v4 T2+10 分起（都不算）
    long p1 = plan();
    long p1v0 = planVersion(p1, 1, "SUPERSEDED", null, T0);
    long p1v1 = planVersion(p1, 2, "SUPERSEDED", T0, T2);
    long p1v2 = planVersion(p1, 3, "ACTIVE", T2, null);
    long p1v3 = planVersion(p1, 4, "DRAFT", T1, null);
    long p1v4 = planVersion(p1, 5, "PENDING", T2_10, null);
    long p2 = plan();
    long p2v1 = planVersion(p2, 1, "ACTIVE", T0, null);
    // z 绑 P1 [T0, T2+30 分)，之后换绑 P2
    bind(z, p1, T0, T2_30);
    bind(z, p2, T2_30, null);
    for (long pv : List.of(p1v1, p1v2, p2v1)) {
      jdbc.update("INSERT INTO plan_rule (plan_version_id, group_name, symbol_group, symbol, cap_per_lot) VALUES (?, ?, 'Forex\\\\Major', '', 10.00)", pv, group);
    }
    jdbc.update("INSERT INTO plan_rule (plan_version_id, group_name, symbol_group, symbol, cap_per_lot) VALUES (?, ?, '', 'XAUUSD', 10.00)", p1v2, group);
    // 链 z：c0 已取代起点为空（不算）、c1 [T0, T2) 三人、c2 [T2, ∞) 两人、草稿 c3 T1 起、待复核 c4 T2+10 分起（都不算）
    long c0 = chain(z, p1, 1, "SUPERSEDED", null, T0, List.of(x, z), group, "0.10");
    long c1 = chain(z, p1, 2, "SUPERSEDED", T0, T2, List.of(x, y, z), group, "1.00");
    long c2 = chain(z, p1, 3, "ACTIVE", T2, null, List.of(x, z), group, "2.00");
    long c3 = chain(z, p1, 4, "DRAFT", T1, null, List.of(z), group, "3.00");
    long c4 = chain(z, p1, 5, "PENDING", T2_10, null, List.of(z), group, "4.00");
    // 账号：归客户的、不归客户的、没有的
    long withCustomer = login();
    long noCustomer = withCustomer + 1;
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?, ?, ?, 100, 0, 0, 'ACTIVE', NOW(3))",
        withCustomer, customerOf(z), group);
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?, NULL, ?, 100, 0, 0, 'ACTIVE', NOW(3))",
        noCustomer, group);

    CalcLookups direct = CalcLookups.direct(jdbc);
    CalcLookups pre = CalcLookups.preloaded(jdbc);
    List<Long> chains = new ArrayList<>();
    List<Long> plans = new ArrayList<>();
    List<Long> parents = new ArrayList<>();
    for (LocalDateTime t : versionProbes()) {
      for (long ib : List.of(x, y, z)) {
        assertThat(pre.chainAt(ib, t)).as("链路版本 ib=%s t=%s", ib, t).isEqualTo(direct.chainAt(ib, t));
        assertThat(pre.planVersionAt(ib, t)).as("方案版本 ib=%s t=%s", ib, t).isEqualTo(direct.planVersionAt(ib, t));
        assertThat(pre.parentAt(ib, t)).as("上级段 ib=%s t=%s", ib, t).isEqualTo(direct.parentAt(ib, t));
      }
      chains.add(direct.chainAt(z, t));
      plans.add(direct.planVersionAt(z, t));
      CalcLookups.Parent p = direct.parentAt(z, t);
      parents.add(p == null ? null : p.parent());
    }
    // 造的数真的走到了每种情况（不是两边都返回同一个默认值）
    assertThat(chains).contains(null, c1, c2).doesNotContain(c0, c3, c4);
    assertThat(plans).contains(null, p1v1, p1v2, p2v1).doesNotContain(p1v0, p1v3, p1v4);
    assertThat(parents).contains(y, x);

    for (long login : List.of(withCustomer, noCustomer, noCustomer + 1)) {
      assertThat(pre.account(login)).as("账号 %s", login).isEqualTo(direct.account(login));
      assertThat(pre.account(login)).as("账号 %s 第二次（走记住的结果）", login).isEqualTo(direct.account(login));
    }
    assertThat(direct.account(withCustomer)).isEqualTo(new CalcLookups.Account(customerOf(z)));
    assertThat(direct.account(noCustomer)).isEqualTo(new CalcLookups.Account(null));
    assertThat(direct.account(noCustomer + 1)).isNull();

    List<String[]> cells = List.of(new String[] {group, "Forex\\Major", ""}, new String[] {group, "", "XAUUSD"}, new String[] {group, "", "EURUSD"},
        new String[] {group + " ", "Forex\\Major", ""}, new String[] {group.toUpperCase(), "Forex\\Major", ""});
    List<Boolean> hasSeen = new ArrayList<>();
    for (int round = 0; round < 2; round++) {
      for (long pv : List.of(p1v0, p1v1, p1v2, p1v3, p2v1)) {
        for (String[] cell : cells) {
          assertThat(pre.has(pv, cell[0], cell[1], cell[2])).as("格子 pv=%s %s", pv, List.of(cell)).isEqualTo(direct.has(pv, cell[0], cell[1], cell[2]));
          hasSeen.add(direct.has(pv, cell[0], cell[1], cell[2]));
        }
      }
      for (long cv : List.of(c0, c1, c2, c3, c4)) {
        assertThat(pre.members(cv)).as("人员 cv=%s", cv).isEqualTo(direct.members(cv));
        for (String[] cell : cells) {
          Map<Long, BigDecimal> d = direct.rates(cv, cell);
          assertThat(pre.rates(cv, cell)).as("额度 cv=%s %s", cv, List.of(cell)).isEqualTo(d);
          assertThat(List.copyOf(pre.rates(cv, cell).keySet())).as("额度顺序 cv=%s", cv).isEqualTo(List.copyOf(d.keySet()));
        }
      }
    }
    assertThat(hasSeen).contains(true, false);
    assertThat(direct.members(c1)).containsExactly(new CalcLookups.Member(x, 1), new CalcLookups.Member(y, 2), new CalcLookups.Member(z, 3));
    assertThat(direct.rates(c2, cells.get(0))).containsExactly(Map.entry(x, new BigDecimal("2.00")), Map.entry(z, new BigDecimal("3.00")));
  }

  // ------------------------------------------------------------------ AC-30-02（B6-8 口径总核）

  @Test
  @DisplayName("AC-30-02：用户组变更段、账号归属段、IB 上级段、IB 方案绑定段、方案版本、链路额度版本——生效起那一秒（含带毫秒）查到新值，前一秒是旧值；"
      + "direct 和 preloaded 两种查法都核（销售分配段在 PerfBoardTest.AC_12_02_主路径：13:59:59 记旧销售、14:00:00 记新销售）")
  void AC_30_02_生效那一秒切换() {
    LocalDateTime b = T1; // 切换时刻
    List<LocalDateTime> before = List.of(b.minusSeconds(1), b.minusNanos(1_000_000));
    List<LocalDateTime> after = List.of(b, b.plusNanos(500_000_000), b.plusSeconds(1));
    long oldIb = ib(null);
    long newIb = ib(null);
    // 组段、归属段：一个账号 T1 前在 old 组、归 oldIb，T1 起在 new 组、归 newIb
    long login = login();
    seg(login, "ac3002-old", oldIb, null, b);
    seg(login, "ac3002-new", newIb, b, null);
    // 上级段：z 的上级 T1 前是 oldIb，T1 起是 newIb
    long z = ib(oldIb);
    parent(z, oldIb, null, b);
    parent(z, newIb, b, null);
    // 方案绑定段：z T1 前绑方案 A、T1 起绑方案 B（两个方案各只有一个版本，从 T0 起）
    long pa = plan();
    long pav = planVersion(pa, 1, "ACTIVE", T0, null);
    long pb = plan();
    long pbv = planVersion(pb, 1, "ACTIVE", T0, null);
    bind(z, pa, T0, b);
    bind(z, pb, b, null);
    // 方案版本：w 一直绑方案 C，C 的 v1 [T0, T1)、v2 [T1, ∞)
    long w = ib(null);
    long pc = plan();
    long pcv1 = planVersion(pc, 1, "SUPERSEDED", T0, b);
    long pcv2 = planVersion(pc, 2, "ACTIVE", b, null);
    bind(w, pc, T0, null);
    // 链路额度版本：链 z 的 c1 [T0, T1)、c2 [T1, ∞)
    String group = "real\\ac3002-" + System.nanoTime();
    long c1 = chain(z, pa, 1, "SUPERSEDED", T0, b, List.of(oldIb, z), group, "1.00");
    long c2 = chain(z, pa, 2, "ACTIVE", b, null, List.of(newIb, z), group, "2.00");
    // 不清数据：这几张段 / 版本表只增（运行账号没有 DELETE，同本类别的用例）；起点都在 2031 年、账号和 IB 都是新造的，不影响别的用例
    for (CalcLookups q : List.of(CalcLookups.direct(jdbc), CalcLookups.preloaded(jdbc))) {
      for (LocalDateTime t : before) {
        assertThat(q.groupAt(login, t)).as("用户组变更段 前一秒 t=%s", t).isEqualTo("ac3002-old");
        assertThat(q.attrAt(login, t)).as("账号归属段 前一秒 t=%s", t).isEqualTo(oldIb);
        assertThat(q.parentAt(z, t).parent()).as("IB 上级段 前一秒 t=%s", t).isEqualTo(oldIb);
        assertThat(q.planVersionAt(z, t)).as("IB 方案绑定段 前一秒 t=%s", t).isEqualTo(pav);
        assertThat(q.planVersionAt(w, t)).as("方案版本 前一秒 t=%s", t).isEqualTo(pcv1);
        assertThat(q.chainAt(z, t)).as("链路额度版本 前一秒 t=%s", t).isEqualTo(c1);
      }
      for (LocalDateTime t : after) {
        assertThat(q.groupAt(login, t)).as("用户组变更段 那一秒起 t=%s", t).isEqualTo("ac3002-new");
        assertThat(q.attrAt(login, t)).as("账号归属段 那一秒起 t=%s", t).isEqualTo(newIb);
        assertThat(q.parentAt(z, t).parent()).as("IB 上级段 那一秒起 t=%s", t).isEqualTo(newIb);
        assertThat(q.planVersionAt(z, t)).as("IB 方案绑定段 那一秒起 t=%s", t).isEqualTo(pbv);
        assertThat(q.planVersionAt(w, t)).as("方案版本 那一秒起 t=%s", t).isEqualTo(pcv2);
        assertThat(q.chainAt(z, t)).as("链路额度版本 那一秒起 t=%s", t).isEqualTo(c2);
      }
    }
  }
}
