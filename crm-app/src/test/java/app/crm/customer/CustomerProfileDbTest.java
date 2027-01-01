package app.crm.customer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.customer.internal.CustomerProfileService;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** B2-5：数据范围、邮箱打码、标签、跟进、分配与离职交接。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-profile")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class CustomerProfileDbTest {
  /** TestClockConfig 的起点；每个用例结束拨回来 */
  static final Instant CLOCK_START = Instant.parse("2026-12-09T08:00:00Z");

  @Autowired
  MutableClock clock;
  @Autowired
  CustomerProfileService service;
  @Autowired
  JdbcTemplate jdbc;

  long allStaff;
  long ownStaff;
  long otherStaff;
  long c1;
  long c2;

  @BeforeEach
  void setUp() {
    // 改销售、交接的段起止经 EffectiveTime 取（crm-a-batch#2）：别的用例留下的时钟样本（取样时刻更晚的排前面）会让偏差、夏令时判断跟着变，先清空（同 EffectiveTimeDbTest 等）
    jdbc.update("DELETE FROM clock_sample");
    clean();
    long roleAll = role("范围全部", "ALL");
    long roleOwn = role("只看名下", "OWN");
    allStaff = staff("all@example.test", roleAll);
    ownStaff = staff("own@example.test", roleOwn);
    otherStaff = staff("other@example.test", roleOwn);
    c1 = customer("KH-T-0001", "alice@example.test", ownStaff);
    c2 = customer("KH-T-0002", "bob@example.test", otherStaff);
  }

  @AfterEach
  void tearDown() {
    clock.set(CLOCK_START);
    jdbc.update("DELETE FROM clock_sample");
    clean();
  }

  private void clean() {
    jdbc.update("DELETE FROM customer_tag_link WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-T-%')");
    jdbc.update("DELETE FROM customer_follow_up WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-T-%')");
    jdbc.update("DELETE FROM sales_assignment_log WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-T-%')");
    jdbc.update("DELETE FROM customer_handover");
    jdbc.update("DELETE FROM ib_node WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-T-%')");
    jdbc.update("DELETE FROM mt_change WHERE login = 8400001");
    jdbc.update("DELETE FROM mt_account WHERE login = 8400001");
    jdbc.update("DELETE FROM customer WHERE customer_no LIKE 'KH-T-%'");
    jdbc.update("DELETE FROM staff WHERE email = 'nosales@example.test'");
    jdbc.update("DELETE FROM staff WHERE email LIKE '%@example.test' AND email IN ('all@example.test','own@example.test','other@example.test')");
    jdbc.update("DELETE FROM role WHERE name IN ('范围全部','只看名下')");
  }

  private long role(String name, String scope) {
    jdbc.update("INSERT INTO role (name, data_scope, builtin, status, version, created_at) VALUES (?,?,0,'ACTIVE',0,?)", name, scope, LocalDateTime.now());
    return jdbc.queryForObject("SELECT id FROM role WHERE name = ? ORDER BY id DESC LIMIT 1", Long.class, name);
  }

  private long staff(String email, long roleId) {
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) VALUES (?,?,?,?,'ACTIVE','x',?)",
        email, email, email.split("@")[0], roleId, LocalDateTime.now());
    return jdbc.queryForObject("SELECT id FROM staff WHERE email = ?", Long.class, email);
  }

  private long customer(String no, String email, Long salesId) {
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', ?, '自然流量', ?, ?)", no, email, email, no, salesId, LocalDateTime.now(), LocalDateTime.now());
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, no);
  }

  private AdminContext ctx(long staffId, String... perms) {
    return buildCtx(staffId, "OWN", perms);
  }

  private AdminContext buildCtx(long staffId, String scope, String... perms) {
    return new AdminContext(staffId, "s" + staffId, "x@example.test", null, Set.of(perms), "127.0.0.1", "hash", false, scope);
  }

  @Test
  @DisplayName("数据范围：OWN 只看名下，ALL 看全部；列表邮箱打码")
  void scopeAndMask() {
    var own = service.list(ctx(ownStaff, "KH-01"), null, null, null, null, 20, null);
    assertThat(own.total()).isEqualTo(1);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> items = own.items();
    assertThat(items.get(0).get("email")).isEqualTo("al***@example.test");

    var all = service.list(buildCtx(allStaff, "ALL", "KH-01"), null, null, null, null, 20, null);
    assertThat(all.total()).isGreaterThanOrEqualTo(2);

    assertThatThrownBy(() -> service.detail(ctx(ownStaff, "KH-01"), c2))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("CUSTOMER_NOT_FOUND"));
  }

  @Test
  @DisplayName("档案：有 KH-02 给完整邮箱，没有就打码；含标签、跟进、交易账号")
  void detailMasking() {
    Map<String, Object> full = service.detail(ctx(ownStaff, "KH-01", "KH-02"), c1);
    assertThat(full.get("email")).isEqualTo("alice@example.test");
    assertThat(full.get("followUps")).isEqualTo(List.of());

    Map<String, Object> masked = service.detail(ctx(ownStaff, "KH-01"), c1);
    assertThat(masked.get("email")).isEqualTo("al***@example.test");
  }

  @Test
  @DisplayName("标签可加可去、重复加不报错；按标签筛列表")
  void tags() {
    long tag = jdbc.queryForObject("SELECT id FROM customer_tag WHERE name='重点客户'", Long.class);
    service.addTag(ctx(ownStaff, "KH-11"), c1, List.of(tag));
    service.addTag(ctx(ownStaff, "KH-11"), c1, List.of(tag));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_tag_link WHERE customer_id=?", Integer.class, c1)).isEqualTo(1);
    var r = service.list(ctx(ownStaff, "KH-01"), null, null, tag, null, 20, null);
    assertThat(r.total()).isEqualTo(1);
    service.removeTag(ctx(ownStaff, "KH-11"), c1, tag);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_tag_link WHERE customer_id=?", Integer.class, c1)).isZero();
  }

  @Test
  @DisplayName("跟进只追加，空内容拒；按有无跟进筛")
  void followUp() {
    service.addFollowUp(ctx(ownStaff, "XS-02"), c1, "  第一次电话  ");
    assertThat(service.followUps(c1).get(0).get("content")).isEqualTo("第一次电话");
    assertThatThrownBy(() -> service.addFollowUp(ctx(ownStaff, "XS-02"), c1, "   "))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("FOLLOW_UP_EMPTY"));
    assertThat(service.list(ctx(ownStaff, "KH-01"), null, null, null, true, 20, null).total()).isEqualTo(1);
  }

  @Test
  @DisplayName("LB-11（crm-scope-fix#3，#283 审查 🟡2）：跟进记录、客户列表的最近一次跟进里的钱包地址只留前 6 后 4")
  void followUpMasked() {
    service.addFollowUp(ctx(ownStaff, "XS-02"), c1, "客户发来新地址 0x52908400098527886E0F7030069857D2E4169EE7 要求改");
    String want = "客户发来新地址 0x5290…9EE7 要求改";
    assertThat(service.followUps(c1).get(0).get("content")).isEqualTo(want);
    assertThat(service.list(ctx(ownStaff, "KH-01"), null, null, null, true, 20, null).items()).extracting(m -> m.get("lastFollowUp"))
        .containsExactly(want);
  }

  @Test
  @DisplayName("分配销售写归属流水；离职交接整批转并记交接单")
  void assignAndHandover() {
    service.assign(buildCtx(allStaff, "ALL", "XS-04"), List.of(c1), otherStaff, "补分配");
    assertThat(((Number) jdbc.queryForObject("SELECT sales_id FROM customer WHERE id=?", Object.class, c1)).longValue()).isEqualTo(otherStaff);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sales_assignment_log WHERE customer_id=? AND effective_to_mt5_utc IS NULL", Integer.class, c1)).isEqualTo(1);

    Map<String, Object> h = service.handover(ctx(allStaff, "XS-07"), otherStaff, allStaff, "离职");
    assertThat(h.get("customers")).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE sales_id=?", Integer.class, allStaff)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT customer_cnt FROM customer_handover ORDER BY id DESC LIMIT 1", Integer.class)).isEqualTo(2);
  }

  @Test
  @DisplayName("🟢4：客户号精确匹配，姓名只做前缀；crm-batch-b#1（验收 N2.6，Amos 01-01 定）：邮箱完整匹配、推广码完整匹配，都不模糊")
  void searchIsExactOrPrefix() {
    assertThat(service.list(buildCtx(allStaff, "ALL"), "KH-T-0001", null, null, null, 20, null).items()).hasSize(1);
    assertThat(service.list(buildCtx(allStaff, "ALL"), "ali", null, null, null, 20, null).items()).isEmpty();
    // 邮箱：完整匹配、不区分大小写；半截邮箱、只有域名都不算
    assertThat(service.list(buildCtx(allStaff, "ALL"), "alice@example.test", null, null, null, 20, null).items()).extracting(m -> m.get("id")).containsExactly(c1);
    assertThat(service.list(buildCtx(allStaff, "ALL"), " ALICE@Example.TEST ", null, null, null, 20, null).items()).extracting(m -> m.get("id")).containsExactly(c1);
    assertThat(service.list(buildCtx(allStaff, "ALL"), "ali@example.test", null, null, null, 20, null).items()).isEmpty();
    assertThat(service.list(buildCtx(allStaff, "ALL"), "@example.test", null, null, null, 20, null).items()).isEmpty();
    // 推广码（注册时用掉的）：完整匹配，去空格、横杠，不区分大小写；半截不算
    jdbc.update("UPDATE customer SET promo_code = 'TSTPROMO8' WHERE id = ?", c2);
    assertThat(service.list(buildCtx(allStaff, "ALL"), "tst-promo 8", null, null, null, 20, null).items()).extracting(m -> m.get("id")).containsExactly(c2);
    assertThat(service.list(buildCtx(allStaff, "ALL"), "TSTPROMO", null, null, null, 20, null).items()).isEmpty();
  }

  @Test
  @DisplayName("crm-batch-b#1（验收 N2.6）：按邮箱 / 推广码搜照数据范围——只看名下的人搜别人名下客户的邮箱、推广码按不存在；搜到的列表里邮箱照旧打码")
  void emailAndPromoSearchRespectScope() {
    jdbc.update("UPDATE customer SET promo_code = 'TSTPROMO9' WHERE id = ?", c2);
    assertThat(service.list(ctx(ownStaff, "KH-01"), "bob@example.test", null, null, null, 20, null).total()).as("别人名下：按不存在").isZero();
    assertThat(service.list(ctx(ownStaff, "KH-01"), "TSTPROMO9", null, null, null, 20, null).total()).as("别人名下：按不存在").isZero();
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> mine = service.list(ctx(ownStaff, "KH-01", "KH-02"), "alice@example.test", null, null, null, 20, null).items();
    assertThat(mine).extracting(m -> m.get("id")).containsExactly(c1);
    assertThat(mine.get(0).get("email")).as("列表里照旧打码（有 KH-02 也一样，完整邮箱只在档案里给）").isEqualTo("al***@example.test");
  }

  @Test
  @DisplayName("crm-regression-fix-b#1 第 5 项：新号客户号小写、全角、分段空格、全角空格、O/I/L 抄错都搜得到；校验字符不对搜不到")
  void searchNormalizesCustomerNo() {
    String no = app.crm.customer.api.CustomerNo.generate(new java.util.Random(System.nanoTime()));
    long id = customer(no, "fixb5-" + System.nanoTime() + "@example.test", allStaff);
    jdbc.update("UPDATE customer SET name = '规范化搜索' WHERE id = ?", id); // 名字不是客户号，免得按姓名前缀（不分大小写）碰巧搜到
    try {
      String full = no.chars().mapToObj(ch -> String.valueOf((char) (ch + 0xFEE0))).collect(java.util.stream.Collectors.joining());
      for (String q : List.of(no.toLowerCase(), full, no.substring(0, 4) + "\u3000" + no.substring(4, 8) + " " + no.substring(8), " " + no + "\n")) {
        assertThat(service.list(buildCtx(allStaff, "ALL"), q, null, null, null, 20, null).items()).as(q).extracting(m -> m.get("id")).containsExactly(id);
      }
      char last = no.charAt(no.length() - 1);
      String wrong = no.substring(0, no.length() - 1) + (last == '0' ? '2' : '0');
      assertThat(service.list(buildCtx(allStaff, "ALL"), wrong, null, null, null, 20, null).items()).as("校验字符不对").isEmpty();
    } finally {
      jdbc.update("DELETE FROM sales_assignment_log WHERE customer_id = ?", id);
      jdbc.update("DELETE FROM customer WHERE id = ?", id);
    }
  }

  /** 一个客户的销售归属段，按开始先后（effective_from 相同的按 id） */
  private List<Map<String, Object>> segments(long customerId) {
    return jdbc.queryForList("SELECT id, sales_id, effective_from_mt5_utc f, effective_to_mt5_utc t FROM sales_assignment_log WHERE customer_id=?"
        + " ORDER BY effective_from_mt5_utc, id", customerId);
  }

  @Test
  @DisplayName("🔴D：分配、再分配、离职交接后，销售归属段首尾相接（上一段的止 = 下一段的起）、不重叠，只有最后一段开着")
  void salesSegmentsAreContinuous() {
    service.assign(buildCtx(allStaff, "ALL", "XS-04"), List.of(c1), otherStaff, "第一次");
    service.assign(buildCtx(allStaff, "ALL", "XS-04"), List.of(c1), ownStaff, "改回");
    service.handover(ctx(allStaff, "XS-07"), ownStaff, allStaff, "离职");
    List<Map<String, Object>> seg = segments(c1);
    assertThat(seg).hasSize(3);
    assertThat(seg.stream().map(m -> ((Number) m.get("sales_id")).longValue()).toList()).containsExactly(otherStaff, ownStaff, allStaff);
    for (int i = 0; i < seg.size(); i++) {
      Object f = seg.get(i).get("f");
      Object t = seg.get(i).get("t");
      assertThat(f).as("第 %d 段有起点", i + 1).isNotNull();
      if (i < seg.size() - 1) {
        assertThat(t).as("第 %d 段已关", i + 1).isNotNull();
        assertThat(t).as("第 %d 段的止 = 第 %d 段的起（连续）", i + 1, i + 2).isEqualTo(seg.get(i + 1).get("f"));
        assertThat(((java.time.LocalDateTime) f)).as("第 %d 段起 ≤ 止（不倒挂）", i + 1).isBeforeOrEqualTo((java.time.LocalDateTime) t);
      } else {
        assertThat(t).as("只有最后一段开着").isNull();
      }
    }
    // 不重叠：任意两段 [f, t) 没有交集（开着的段 t 当无穷大）
    for (int i = 0; i < seg.size(); i++) {
      for (int j = i + 1; j < seg.size(); j++) {
        java.time.LocalDateTime ti = (java.time.LocalDateTime) seg.get(i).get("t");
        java.time.LocalDateTime fj = (java.time.LocalDateTime) seg.get(j).get("f");
        assertThat(ti).as("第 %d 段和第 %d 段不重叠", i + 1, j + 1).isNotNull();
        assertThat(ti).as("第 %d 段和第 %d 段不重叠", i + 1, j + 1).isBeforeOrEqualTo(fj);
      }
    }
  }

  @Test
  @DisplayName("crm-a-batch#2（遗留 MT5 第 1 条⑤，10.3 表\"销售分配\"、10.5）：改销售、离职交接的段起点 = crm 时钟 + 最近一次偏差、向下取整到秒（MT5 时钟），"
      + "不是 crm 时钟；客户 updated_at、段 created_at 仍记 crm 时钟")
  void salesSegmentUsesEffectiveTime() {
    clock.set(Instant.parse("2026-12-09T08:00:00.400Z"));
    jdbc.update("INSERT INTO clock_sample (sampled_at_utc, mt5_server_time, rtt_ms, skew_ms) VALUES (?, ?, 0, 5300)",
        java.time.LocalDateTime.parse("2026-12-09T08:00:00"), java.time.LocalDateTime.parse("2026-12-09T10:00:05"));
    try {
      service.assign(buildCtx(allStaff, "ALL", "XS-04"), List.of(c1), otherStaff, "按 MT5 时钟");
      java.time.LocalDateTime mt5 = java.time.LocalDateTime.parse("2026-12-09T08:00:05");
      java.time.LocalDateTime crm = java.time.LocalDateTime.parse("2026-12-09T08:00:00.400");
      List<Map<String, Object>> seg = segments(c1);
      Map<String, Object> last = seg.get(seg.size() - 1);
      assertThat(last.get("f")).as("新段起点：08:00:00.400 + 5.3 秒 → 取整到 08:00:05").isEqualTo(mt5);
      assertThat(jdbc.queryForObject("SELECT created_at FROM sales_assignment_log WHERE id = ?", java.time.LocalDateTime.class, last.get("id"))).isEqualTo(crm);
      assertThat(jdbc.queryForObject("SELECT updated_at FROM customer WHERE id = ?", java.time.LocalDateTime.class, c1)).isEqualTo(crm);
      clock.set(Instant.parse("2026-12-09T08:10:00.900Z"));
      service.handover(ctx(allStaff, "XS-07"), otherStaff, ownStaff, "离职");
      seg = segments(c1);
      java.time.LocalDateTime handover = java.time.LocalDateTime.parse("2026-12-09T08:10:06");
      assertThat(seg.get(seg.size() - 1).get("f")).as("交接：08:10:00.900 + 5.3 秒 → 08:10:06").isEqualTo(handover);
      assertThat(seg.get(seg.size() - 2).get("t")).as("旧段止点 = 同一个生效时刻").isEqualTo(handover);
    } finally {
      jdbc.update("DELETE FROM clock_sample");
    }
  }

  @Test
  @DisplayName("🟡11：OWN 范围的人给别人名下的客户改销售 → 404（和没有这个客户一样），销售和归属段都不动")
  void assignOutOfScopeIs404() {
    Object before = jdbc.queryForObject("SELECT sales_id FROM customer WHERE id=?", Object.class, c2);
    int segs = jdbc.queryForObject("SELECT COUNT(*) FROM sales_assignment_log WHERE customer_id=?", Integer.class, c2);
    assertThatThrownBy(() -> service.assign(ctx(ownStaff, "XS-04"), List.of(c2), ownStaff, "越权"))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(404);
          assertThat(e.code()).isEqualTo("CUSTOMER_NOT_FOUND");
        });
    assertThat(jdbc.queryForObject("SELECT sales_id FROM customer WHERE id=?", Object.class, c2)).isEqualTo(before);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sales_assignment_log WHERE customer_id=?", Integer.class, c2)).isEqualTo(segs);
    // 自己名下 + 别人名下一起提交：整批回滚，自己名下的那个也不动
    assertThatThrownBy(() -> service.assign(ctx(ownStaff, "XS-04"), List.of(c1, c2), otherStaff, "夹带"))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(404));
    assertThat(((Number) jdbc.queryForObject("SELECT sales_id FROM customer WHERE id=?", Object.class, c1)).longValue()).isEqualTo(ownStaff);
  }
  @Test
  @DisplayName("B6-9 LB-2（AC-35-06 L1）按注册时间筛：span=30d 含第 30 天服务器日 0 点、不含前一毫秒；不带时间参数不筛（待分配池同接口）；"
      + "\"全部\" = 最近 12 个月；自定义按服务器日；自定义超 12 个月 400 RANGE_TOO_LONG；总数、统计卡同样按时间段")
  void b69RegisteredRange() {
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
    java.time.LocalDate today = app.crm.common.time.ServerTime.serverDay(clock.instant());
    LocalDateTime start30 = LocalDateTime.ofInstant(app.crm.common.time.ServerTime.dayStartUtc(today.minusDays(29)), java.time.ZoneOffset.UTC);
    String[][] rows = {{"KH-T-R1", now.minusDays(5).toString()}, {"KH-T-R2", start30.toString()}, {"KH-T-R3", start30.minusNanos(1_000_000).toString()},
        {"KH-T-R4", now.minusDays(100).toString()}, {"KH-T-R5", now.minusDays(400).toString()}};
    for (String[] r : rows) {
      LocalDateTime at = LocalDateTime.parse(r[1]);
      jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source, created_at, updated_at, kyc_verified_at)"
          + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', NULL, '自然流量', ?, ?, ?)", r[0], r[0] + "@example.test", r[0] + "@example.test", r[0], at, at, at);
    }
    AdminContext all = buildCtx(allStaff, "ALL", "KH-01");
    java.util.function.Function<app.crm.common.web.Paging.Page<Map<String, Object>>, List<Object>> nos = pg -> pg.items().stream().map(m -> m.get("customerNo")).toList();
    var d30 = service.list(all, "KH-T-R", null, null, null, null, null, null, "30d", null, null, 20, null);
    assertThat(nos.apply(d30)).containsExactly("KH-T-R2", "KH-T-R1");
    assertThat(d30.total()).isEqualTo(2);
    assertThat(d30.stats()).containsEntry("verified", 2);
    assertThat(d30.stats()).containsEntry("from", today.minusDays(29).toString()).containsEntry("to", today.toString());
    var none = service.list(all, "KH-T-R", null, null, null, null, null, null, null, null, null, 20, null);
    assertThat(none.total()).as("不带时间参数不筛").isEqualTo(5);
    assertThat(none.stats()).doesNotContainKeys("from", "to");
    assertThat(nos.apply(service.list(all, "KH-T-R", null, null, null, null, null, null, "all", null, null, 20, null)))
        .as("全部 = 最近 12 个月").containsExactlyInAnyOrder("KH-T-R1", "KH-T-R2", "KH-T-R3", "KH-T-R4");
    String day100 = app.crm.common.time.ServerTime.serverDay(now.minusDays(100).toInstant(java.time.ZoneOffset.UTC)).toString();
    assertThat(nos.apply(service.list(all, "KH-T-R", null, null, null, null, null, null, null, day100, day100, 20, null))).containsExactly("KH-T-R4");
    assertThatThrownBy(() -> service.list(all, "KH-T-R", null, null, null, null, null, null, null, today.minusMonths(12).minusDays(1).toString(),
        today.toString(), 20, null)).isInstanceOf(BizException.class).extracting("code").isEqualTo("RANGE_TOO_LONG");
  }

  @Test
  @DisplayName("AC-35-03：23 个客户注册时间完全相同，每页 10 条翻 3 页，合起来正好 23 个、不重复不漏；每页的总数都是 23（游标是 注册时间_id）")
  void ac3503SameTimePaging() {
    LocalDateTime same = LocalDateTime.of(2026, 12, 9, 11, 0, 0);
    for (int i = 1; i <= 23; i++) {
      String no = String.format("KH-T-P%02d", i);
      jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source, created_at, updated_at)"
          + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', NULL, '自然流量', ?, ?)", no, no + "@example.test", no + "@example.test", no, same, same);
    }
    AdminContext all = buildCtx(allStaff, "ALL", "KH-01");
    java.util.LinkedHashSet<Object> seen = new java.util.LinkedHashSet<>();
    String after = null;
    int pages = 0;
    do {
      var page = service.list(all, "KH-T-P", null, null, null, null, null, 10, after);
      assertThat(page.total()).as("第 %d 页的总数", pages + 1).isEqualTo(23);
      for (Map<String, Object> m : page.items()) assertThat(seen.add(m.get("id"))).as("不重复：%s", m.get("customerNo")).isTrue();
      after = page.next();
      pages++;
    } while (after != null && pages < 5);
    assertThat(pages).isEqualTo(3);
    assertThat(seen).hasSize(23);
  }

  @Test
  @DisplayName("AC-35-04：只看名下的销售打开客户列表只列自己名下的、总数也只算自己的；按姓名搜别人名下的客户搜不到")
  void ac3504OwnScopeListAndSearch() {
    var own = service.list(ctx(ownStaff, "KH-01"), null, null, null, null, 20, null);
    assertThat(own.total()).isEqualTo(1);
    assertThat(own.items()).extracting(m -> m.get("id")).containsExactly(c1);
    assertThat(service.list(ctx(ownStaff, "KH-01"), "KH-T-0002", null, null, null, 20, null).items()).isEmpty();
    assertThat(service.list(ctx(ownStaff, "KH-01"), "KH-T-0002", null, null, null, 20, null).total()).isZero();
    // 同一个搜索，范围全部的人搜得到（证明不是关键字本身搜不到）
    assertThat(service.list(buildCtx(allStaff, "ALL", "KH-01"), "KH-T-0002", null, null, null, 20, null).items()).hasSize(1);
  }

  @Test
  @DisplayName("AC-35-07：给 3 个客户打同一个标签（其中 1 个已被禁用）都成功，审计每人 1 条\"打标签\"")
  void ac3507TagIncludesDisabled() {
    long c3 = customer("KH-T-0003", "carol@example.test", ownStaff);
    jdbc.update("UPDATE customer SET status = 'DISABLED' WHERE id = ?", c3);
    long tag = jdbc.queryForObject("SELECT id FROM customer_tag WHERE name='重点客户'", Long.class);
    AdminContext cs = buildCtx(allStaff, "ALL", "KH-11");
    for (long id : List.of(c1, c2, c3)) service.addTag(cs, id, List.of(tag));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_tag_link WHERE tag_id = ? AND customer_id IN (?,?,?)", Integer.class, tag, c1, c2, c3))
        .isEqualTo(3);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'customer' AND action = '打标签' AND object_id IN (?,?,?)",
        Integer.class, String.valueOf(c1), String.valueOf(c2), String.valueOf(c3))).isEqualTo(3);
  }

  @Test
  @DisplayName("后台第 2 批页面：列表按销售筛、只看待分配池；行里带销售名；分配后统计卡已认证人数按筛选算")
  void listFiltersForPages() {
    long pool = customer("KH-T-0004", "dave@example.test", null);
    AdminContext all = buildCtx(allStaff, "ALL", "KH-01");
    var bySales = service.list(all, "KH-T-", null, null, null, ownStaff, null, 20, null);
    assertThat(bySales.items()).extracting(m -> m.get("id")).containsExactly(c1);
    assertThat(bySales.items().get(0).get("salesName")).isEqualTo("own");
    var unassigned = service.list(all, "KH-T-", null, null, null, null, true, 20, null);
    assertThat(unassigned.items()).extracting(m -> m.get("id")).containsExactly(pool);
    assertThat(unassigned.stats().get("verified")).isEqualTo(0);
    jdbc.update("UPDATE customer SET kyc_verified_at = ? WHERE id = ?", LocalDateTime.now(), pool);
    assertThat(service.list(all, "KH-T-", null, null, null, null, true, 20, null).stats().get("verified")).isEqualTo(1);
  }

  @Test
  @DisplayName("后台第 2 批页面：销售下拉列出名下有客户的员工（含已禁用），不列既不是销售角色、名下也没客户的员工")
  void salesOptions() {
    long nobody = staff("nosales@example.test", jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, allStaff));
    jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", otherStaff);
    List<Map<String, Object>> opts = service.salesOptions();
    assertThat(opts).extracting(m -> m.get("id")).contains(ownStaff, otherStaff).doesNotContain(nobody, allStaff);
    assertThat(opts).filteredOn(m -> m.get("id").equals(otherStaff)).singleElement().extracting(m -> m.get("status")).isEqualTo("DISABLED");
  }
  private Long salesOf(long customerId) {
    Object v = jdbc.queryForObject("SELECT sales_id FROM customer WHERE id=?", Object.class, customerId);
    return v == null ? null : ((Number) v).longValue();
  }

  @Test
  @DisplayName("AC-35-05：列表按\"已认证\"筛——verified=true 只列认证过的、false 只列没认证的，总数跟着筛")
  void ac3505VerifiedFilter() {
    jdbc.update("UPDATE customer SET kyc_verified_at = ? WHERE id = ?", LocalDateTime.now(), c1);
    AdminContext all = buildCtx(allStaff, "ALL", "KH-01");
    var yes = service.list(all, "KH-T-", null, null, null, null, null, true, 20, null);
    assertThat(yes.items()).extracting(m -> m.get("id")).containsExactly(c1);
    assertThat(yes.total()).isEqualTo(1);
    var no = service.list(all, "KH-T-", null, null, null, null, null, false, 20, null);
    assertThat(no.items()).extracting(m -> m.get("id")).containsExactly(c2);
    assertThat(service.list(all, "KH-T-", null, null, null, null, null, null, 20, null).total()).isEqualTo(2);
  }

  @Test
  @DisplayName("AC-12-56：批量改销售 2 个客户，两段新归属的生效时刻完全相同（= 整批取的那一次当前时间），旧段的止也是这一刻")
  void ac1256BatchSameEffectiveTime() {
    AdminContext all = buildCtx(allStaff, "ALL", "XS-04");
    service.assign(all, List.of(c1), otherStaff, "先各有一段");
    service.assign(all, List.of(c2), ownStaff, "先各有一段");
    clock.set(Instant.parse("2026-12-09T08:00:05Z"));
    service.assign(all, List.of(c1, c2), allStaff, "批量");
    List<Object> from = jdbc.queryForList("SELECT effective_from_mt5_utc FROM sales_assignment_log WHERE customer_id IN (?,?) AND effective_to_mt5_utc IS NULL",
        Object.class, c1, c2);
    assertThat(from).hasSize(2);
    assertThat(from.get(0)).isEqualTo(from.get(1));
    assertThat(from.get(0)).isEqualTo(LocalDateTime.parse("2026-12-09T08:00:05"));
    List<Object> to = jdbc.queryForList("SELECT effective_to_mt5_utc FROM sales_assignment_log WHERE customer_id IN (?,?) AND effective_to_mt5_utc IS NOT NULL",
        Object.class, c1, c2);
    assertThat(to).hasSize(2).allSatisfy(t -> assertThat(t).isEqualTo(from.get(0)));
  }

  @Test
  @DisplayName("AC-12-60：页面打开时看到的销售（expectedSales）和库里现在的对不上 → 409 SALES_CHANGED\"客户销售已变，请刷新\"，整批一个都不改、不补段；对得上照常改")
  void ac1260ConcurrentChangeRejected() {
    AdminContext all = buildCtx(allStaff, "ALL", "XS-04");
    // 别人刚把 c2 从 otherStaff 改给了 ownStaff，我这边页面还以为是 otherStaff
    service.assign(all, List.of(c2), ownStaff, "别人先改");
    int segs = jdbc.queryForObject("SELECT COUNT(*) FROM sales_assignment_log WHERE customer_id IN (?,?)", Integer.class, c1, c2);
    Map<Long, Long> seen = new java.util.HashMap<>();
    seen.put(c1, ownStaff);
    seen.put(c2, otherStaff);
    assertThatThrownBy(() -> service.assign(all, List.of(c1, c2), allStaff, "我也改", seen))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo("SALES_CHANGED");
          assertThat(e.getMessage()).isEqualTo("客户销售已变，请刷新");
        });
    assertThat(salesOf(c1)).isEqualTo(ownStaff);
    assertThat(salesOf(c2)).isEqualTo(ownStaff);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sales_assignment_log WHERE customer_id IN (?,?)", Integer.class, c1, c2)).isEqualTo(segs);
    seen.put(c2, ownStaff);
    assertThat(service.assign(all, List.of(c1, c2), allStaff, "刷新后再改", seen).get("changed")).isEqualTo(2);
    assertThat(salesOf(c1)).isEqualTo(allStaff);
    // 待分配池（改前销售为空）也能核对：expected = null
    long pool = customer("KH-T-0005", "eve@example.test", null);
    Map<Long, Long> poolSeen = new java.util.HashMap<>();
    poolSeen.put(pool, null);
    assertThat(service.assign(all, List.of(pool), ownStaff, "从池里分", poolSeen).get("changed")).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-12-51、AC-12-52、AC-12-53、AC-12-54：夏令时结束那天服务器 08:00～08:59（两遍都算）分配、批量改销售、离职交接都 409 DST_SWITCHING，不改不补段；销售下拉和交接清单告诉页面要置灰")
  void ac1251DstFreeze() {
    AdminContext all = buildCtx(allStaff, "ALL", "XS-04");
    for (String t : List.of("2026-11-01T05:00:00Z", "2026-11-01T06:59:59Z")) {
      clock.set(Instant.parse(t));
      assertThatThrownBy(() -> service.assign(all, List.of(c1), otherStaff, "分配"))
          .as(t).isInstanceOfSatisfying(BizException.class, e -> {
            assertThat(e.status()).isEqualTo(409);
            assertThat(e.code()).isEqualTo("DST_SWITCHING");
          });
      assertThatThrownBy(() -> service.handover(ctx(allStaff, "XS-07"), otherStaff, allStaff, "离职"))
          .as(t).isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("DST_SWITCHING"));
      assertThat(service.dstFreeze()).isTrue();
      assertThat(service.handoverPreview(otherStaff).get("dstFreeze")).isEqualTo(true);
    }
    assertThat(salesOf(c1)).isEqualTo(ownStaff);
    assertThat(salesOf(c2)).isEqualTo(otherStaff);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_handover", Integer.class)).isZero();
  }

  @Test
  @DisplayName("AC-12-55：冻结的那一小时写跟进照常；07:59:59 和 09:00:00 分配照常")
  void ac1255FollowUpAllowedAndEdges() {
    clock.set(Instant.parse("2026-11-01T05:30:00Z"));
    service.addFollowUp(ctx(ownStaff, "XS-02"), c1, "切换时打的电话");
    assertThat(service.followUps(c1)).hasSize(1);
    AdminContext all = buildCtx(allStaff, "ALL", "XS-04");
    clock.set(Instant.parse("2026-11-01T04:59:59Z"));
    assertThat(service.dstFreeze()).isFalse();
    service.assign(all, List.of(c1), otherStaff, "07:59:59");
    clock.set(Instant.parse("2026-11-01T07:00:00Z"));
    service.assign(all, List.of(c1), ownStaff, "09:00:00");
    assertThat(salesOf(c1)).isEqualTo(ownStaff);
  }

  @Test
  @DisplayName("AC-12-54（部分）：离职交接前的核对清单列出名下客户数、作为对接销售的 IB 数（B5-9 起有）；未完成跟进数库里还没有列，回 null")
  void ac1254HandoverPreview() {
    customer("KH-T-0006", "frank@example.test", otherStaff);
    Map<String, Object> m = service.handoverPreview(otherStaff);
    assertThat(m.get("customers")).isEqualTo(2);
    assertThat(m.get("ibs")).as("还没有 IB").isEqualTo(0L);
    assertThat(m.get("openFollowUps")).isNull();
    assertThat(m.get("dstFreeze")).isEqualTo(false);
  }

  @Test
  @DisplayName("AC-31-02（审计部分）：只看名下的销售打开别人名下客户的档案 → 404，记一条\"越权访问\"（账号与权限，带接口、不在数据范围）；打开不存在的客户 404 但不记")
  void ac3102OutOfScopeAudited() {
    String q = "SELECT COUNT(*) FROM audit_log WHERE action = '越权访问' AND object_type = 'customer' AND object_id = ?";
    assertThatThrownBy(() -> service.detail(ctx(ownStaff, "KH-01"), c2))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(404));
    assertThat(jdbc.queryForObject(q, Integer.class, String.valueOf(c2))).isEqualTo(1);
    Map<String, Object> row = jdbc.queryForMap("SELECT category, JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.why')) why FROM audit_log"
        + " WHERE action = '越权访问' AND object_type = 'customer' AND object_id = ?", String.valueOf(c2));
    assertThat(row.get("category")).isEqualTo("账号与权限");
    assertThat(row.get("why")).isEqualTo("不在数据范围");
    long missing = c2 + 1_000_000;
    assertThatThrownBy(() -> service.detail(ctx(ownStaff, "KH-01"), missing)).isInstanceOf(BizException.class);
    assertThat(jdbc.queryForObject(q, Integer.class, String.valueOf(missing))).isZero();
    // 自己名下的照常打开，不记
    service.detail(ctx(ownStaff, "KH-01"), c1);
    assertThat(jdbc.queryForObject(q, Integer.class, String.valueOf(c1))).isZero();
  }
  @Test
  @DisplayName("AC-15-02（后端）：档案带近 30 天 MT5 侧直接改了这位客户账号的记录（source = MT5，最新在前）；本方操作（CRM）和 30 天前的不带")
  void ac1502Mt5ChangesInDetail() {
    LocalDateTime now = LocalDateTime.parse("2026-12-09T08:00:00");
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (8400001,?,'real\\\\std',100,0,0,'ACTIVE',?)",
        c1, now);
    String ins = "INSERT INTO mt_change (kind, login, field, before_value, after_value, source, severity, status, detected_at) VALUES (?,8400001,?,?,?,?,'MEDIUM','NEW',?)";
    jdbc.update(ins, "LEVERAGE", "leverage", "100", "500", "MT5", now.minusDays(1));
    jdbc.update(ins, "GROUP", "group", "real\\a", "real\\b", "MT5", now.minusHours(1));
    jdbc.update(ins, "LEVERAGE", "leverage", "500", "200", "CRM", now.minusHours(2));
    jdbc.update(ins, "LEVERAGE", "leverage", "50", "100", "MT5", now.minusDays(31));
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> chg = (List<Map<String, Object>>) service.detail(ctx(ownStaff, "KH-01", "KH-15"), c1).get("mt5Changes");
    assertThat(chg).extracting(m -> m.get("kind")).containsExactly("GROUP", "LEVERAGE");
    assertThat(chg.get(1)).containsEntry("login", 8_400_001L).containsEntry("before", "100").containsEntry("after", "500");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> other = (List<Map<String, Object>>) service.detail(buildCtx(allStaff, "ALL", "KH-01", "KH-15"), c2).get("mt5Changes");
    assertThat(other).isEmpty();
    // 没有 KH-15（看客户的交易账号）：交易账号、MT5 改动整块不回（返回体按权限点分块）
    Map<String, Object> noKh15 = service.detail(ctx(ownStaff, "KH-01"), c1);
    assertThat(noKh15).doesNotContainKeys("accounts", "mt5Changes");
  }

  private void ib(long customerId, Long liaison) {
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at, liaison_sales_id)"
        + " VALUES (?, NULL, 1, NULL, 'ACTIVE', ?, ?, ?)", customerId, LocalDateTime.now(), LocalDateTime.now(), liaison);
  }

  private Long liaisonOf(long customerId) {
    return jdbc.queryForObject("SELECT liaison_sales_id FROM ib_node WHERE customer_id = ?", Long.class, customerId);
  }

  @Test
  @DisplayName("B5-9 AC-12-03 / R-12-06、R-12-11：IB 的对接销售换客户的销售时不动，离职交接时一起换成接手人；核对清单列出 IB 数（空的按客户档案上的销售算）")
  void ac1203HandoverMovesLiaison() {
    long c3 = customer("KH-T-0031", "ib3@example.test", ownStaff);
    long c4 = customer("KH-T-0032", "ib4@example.test", ownStaff);
    ib(c2, otherStaff);
    ib(c3, otherStaff);
    ib(c4, null);
    // c3 的客户销售是 ownStaff，对接销售仍是 otherStaff（换客户的销售不改对接销售）；c4 没记对接销售，按客户档案上的 ownStaff 算
    assertThat(service.handoverPreview(otherStaff).get("ibs")).isEqualTo(2L);
    assertThat(service.handoverPreview(ownStaff).get("ibs")).isEqualTo(1L);
    Map<String, Object> h = service.handover(ctx(allStaff, "XS-07"), otherStaff, allStaff, "离职");
    assertThat(h.get("ibs")).isEqualTo(2);
    assertThat(liaisonOf(c2)).isEqualTo(allStaff);
    assertThat(liaisonOf(c3)).isEqualTo(allStaff);
    assertThat(liaisonOf(c4)).isNull();
    assertThat(service.handoverPreview(otherStaff).get("ibs")).isEqualTo(0L);
  }
}
