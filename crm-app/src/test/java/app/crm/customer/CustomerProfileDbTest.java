package app.crm.customer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.customer.internal.CustomerProfileService;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** B2-5：数据范围、邮箱打码、标签、跟进、分配与离职交接。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-profile")
@ActiveProfiles("test")
class CustomerProfileDbTest {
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
    clean();
  }

  private void clean() {
    jdbc.update("DELETE FROM customer_tag_link WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-T-%')");
    jdbc.update("DELETE FROM customer_follow_up WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-T-%')");
    jdbc.update("DELETE FROM sales_assignment_log WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-T-%')");
    jdbc.update("DELETE FROM customer_handover");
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
  @DisplayName("🟢4：客户号精确匹配，姓名只做前缀")
  void searchIsExactOrPrefix() {
    assertThat(service.list(buildCtx(allStaff, "ALL"), "KH-T-0001", null, null, null, 20, null).items()).hasSize(1);
    assertThat(service.list(buildCtx(allStaff, "ALL"), "alice@example.test", null, null, null, 20, null).items()).isEmpty();
    assertThat(service.list(buildCtx(allStaff, "ALL"), "ali", null, null, null, 20, null).items()).isEmpty();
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
}
