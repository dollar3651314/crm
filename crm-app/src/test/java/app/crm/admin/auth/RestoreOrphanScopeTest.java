package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.payment.fake.FakeTopUp;
import app.crm.risk.api.Restrictions;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * crm-scope-fix#1（#161 审查 🟡4 / 🟡6）：恢复核对页"恢复后孤儿差异"块按数据范围——导入的付款清单里有客户不在导入人的数据范围（或库里没有），整份拒绝；
 * 汇总按看的人的范围数。和 {@link RestoreOrphanTest} 同样只用假 TopUP；单独一个类，类结束按 {@code TestRows.CleanupAfterClass} 删自己造的客户、员工
 * （{@link RestoreOrphanTest} 留下的客户、员工行数已登记在 LeftoverRowsBaseline，不能再多）。
 */
@org.springframework.test.context.TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-restore-orphan-scope")
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class RestoreOrphanScopeTest extends ApprovalTestSupport {
  static final String BASE = RestoreOrphanTest.BASE;
  static final String TRON_ADDRESS = RestoreOrphanTest.TRON_ADDRESS;
  static volatile Clock now = Clock.systemUTC();
  static final FakeTopUp TOPUP = new FakeTopUp("ros-key", "ros-secret", new Clock() {
    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now.instant();
    }
  });

  static {
    TOPUP.start();
  }

  @DynamicPropertySource
  static void topup(DynamicPropertyRegistry r) {
    r.add("crm.payment.topup.url", TOPUP::baseUrl);
    r.add("crm.payment.topup.key", () -> "ros-key");
    r.add("crm.payment.topup.secret", () -> "ros-secret");
  }

  @Autowired Customers customers;
  @Autowired Wallets wallets;
  @Autowired Restrictions restrictions;

  Instant point;

  @BeforeEach
  void setUp() {
    now = clock;
    TOPUP.reset();
    jdbc.update("DELETE FROM restore_state");
    made.clear();
    unknownNos.clear();
  }

  /** 本类造的客户、认不出客户的差异单号：收尾只把这些差异标已处理，不动别的用例的行（crm-scope-fix#2，#279 审查 🟡6） */
  final List<Long> made = new java.util.ArrayList<>();
  final List<String> unknownNos = new java.util.ArrayList<>();

  @AfterEach
  void tearDown() {
    now = Clock.systemUTC();
    jdbc.update("DELETE FROM restore_state");
    for (long c : made) jdbc.update("UPDATE recon_diff SET status='DONE' WHERE diff_type LIKE 'RESTORE_ORPHAN_%' AND customer_id = ?", c);
    for (String no : unknownNos) jdbc.update("UPDATE recon_diff SET status='DONE' WHERE diff_type LIKE 'RESTORE_ORPHAN_%' AND ref_no = ?", no);
  }

  long customer() {
    String email = "ros-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", id);
    wallets.createBoth(id);
    made.add(id);
    return id;
  }

  /** 恢复：恢复点 = 现在 − 2 小时，恢复命令 = 现在，待确认 */
  void restore() {
    point = clock.instant().minus(Duration.ofHours(2));
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc, restore_point_utc) VALUES (1, 1, ?, ?)",
        Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)), Timestamp.valueOf(LocalDateTime.ofInstant(point, ZoneOffset.UTC)));
  }

  JsonNode importCsv(Who f, String file, String csv) throws Exception {
    return body(post(BASE + "/import", f, Map.of("fileName", file, "content", csv)).andExpect(status().isOk()));
  }

  long diffId(String refNo) {
    return jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type LIKE 'RESTORE_ORPHAN_%' AND ref_no = ?", Long.class, refNo);
  }

  long denials(Who w) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", Long.class, w.id());
  }

  boolean restricted(long c) {
    return restrictions.active(c, Restrictions.RESTORE_DIFF);
  }

  /** 只带 ZJ-06 的自建角色，数据范围 scope；返回角色代码 */
  String zj06Role(String scope) {
    String code = "ro_" + scope.toLowerCase() + "_" + System.nanoTime() % 1_000_000;
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?,?,?, 0, 'ACTIVE', UTC_TIMESTAMP(3))", code, code, scope);
    jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?, 'ZJ-06')", roleId(code));
    return code;
  }

  @Test
  @DisplayName("crm-scope-fix#1（#161 审查 🟡4 / 🟡6）：名下范围的员工导入的文件里有一行客户不在他的范围（或库里没有）→ 403 IMPORT_OUT_OF_SCOPE 列出行号，"
      + "整份不导入：不记导入、不记差异、不加限制、除一条\"越权访问\"外不记审计、TopUP 状态不更新；只有名下客户和认不出客户的行照常导入；核对页汇总按范围数，全部范围的财务数全局")
  void importScoped() throws Exception {
    Who own = who(zj06Role("OWN"), "名下核对员");
    Who other = who(zj06Role("OWN"), "别的销售");
    Who fn = who("fn", "财务全局");
    long mine = customer();
    long theirs = customer();
    jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", own.id(), mine);
    jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", other.id(), theirs);
    restore();
    TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("30.00"), String.valueOf(mine), "WDR-SCOPE-1", "completed", point.plus(Duration.ofMinutes(5)));
    TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("40.00"), String.valueOf(theirs), "WDR-SCOPE-2", "completed", point.plus(Duration.ofMinutes(6)));
    String both = TOPUP.exportWithdrawalsCsv();
    String missing = both.replace("," + theirs + ",", ",9" + theirs + "999,"); // 库里没有的客户号也算范围外（不让人用导入试客户号）

    long imports0 = count("SELECT COUNT(*) FROM restore_orphan_import");
    long diffs0 = count("SELECT COUNT(*) FROM recon_diff");
    long audit0 = count("SELECT COUNT(*) FROM audit_log");
    long denied0 = denials(own);
    // 汇总按"导入前 + 本用例新增"比，不把别的用例留下的差异改成已处理
    int own0 = getOk(BASE, own).get("summary").get("unsettled").asInt();
    int other0 = getOk(BASE, other).get("summary").get("unsettled").asInt();
    int fn0 = getOk(BASE, fn).get("summary").get("unsettled").asInt();
    for (String csv : List.of(both, missing)) {
      post(BASE + "/import", own, Map.of("fileName", "scoped.csv", "content", csv)).andExpect(status().isForbidden())
          .andExpect(jsonPath("$.code").value("IMPORT_OUT_OF_SCOPE")).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("第 3 行")))
          .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("第 2"))));
    }
    assertThat(count("SELECT COUNT(*) FROM restore_orphan_import")).isEqualTo(imports0);
    assertThat(count("SELECT COUNT(*) FROM recon_diff")).isEqualTo(diffs0);
    // crm-scope-fix#2（#279 审查 🟡1）：每次被拒记一条"越权访问"（接口、原因、被拒行数，不带客户号），此外审计不变
    assertThat(denials(own)).isEqualTo(denied0 + 2);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audit0 + 2);
    Map<String, Object> d = jdbc.queryForMap("SELECT object_type, object_id, extra_json FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问' ORDER BY id DESC LIMIT 1", own.id());
    assertThat(d.get("object_type")).isEqualTo("restore_orphan_import");
    assertThat(d.get("object_id")).isNull();
    assertThat(String.valueOf(d.get("extra_json"))).contains("orphans/import").contains("\"rows\": 1").doesNotContain(String.valueOf(theirs)).doesNotContain(String.valueOf(mine));
    assertThat(restricted(mine)).isFalse();
    assertThat(restricted(theirs)).isFalse();

    // 只有名下客户 + 认不出客户的行：照常导入，名下客户加限制
    TOPUP.reset();
    TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("30.00"), String.valueOf(mine), "WDR-SCOPE-1", "completed", point.plus(Duration.ofMinutes(5)));
    FakeTopUp.Withdrawal unknown = TOPUP.addOrphanWithdrawal("tron", "TUnknownAddr0000000000000000000002", new BigDecimal("5.00"), "", "", "completed",
        point.plus(Duration.ofMinutes(7)));
    unknownNos.add(unknown.no);
    assertThat(importCsv(own, "mine.csv", TOPUP.exportWithdrawalsCsv()).get("orphansNew").asInt()).isEqualTo(2);
    assertThat(restricted(mine)).isTrue();
    assertThat(jdbc.queryForObject("SELECT customer_id FROM recon_diff WHERE id = ?", Long.class, diffId(unknown.no))).isNull();
    // 全部范围的财务导入别人的客户：照常
    TOPUP.reset();
    TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("40.00"), String.valueOf(theirs), "WDR-SCOPE-2", "completed", point.plus(Duration.ofMinutes(6)));
    assertThat(importCsv(fn, "all.csv", TOPUP.exportWithdrawalsCsv()).get("orphansNew").asInt()).isEqualTo(1);
    assertThat(restricted(theirs)).isTrue();

    // 核对页汇总（没处理完的条数）：名下范围只多出自己客户的 + 认不出客户的（2 条），和列表同口径；财务全局多出 3 条。
    String mineRef = jdbc.queryForObject("SELECT ref_no FROM recon_diff WHERE customer_id = ? AND diff_type = 'RESTORE_ORPHAN_PAYOUT'", String.class, mine);
    String theirsRef = jdbc.queryForObject("SELECT ref_no FROM recon_diff WHERE customer_id = ? AND diff_type = 'RESTORE_ORPHAN_PAYOUT'", String.class, theirs);
    JsonNode mineView = getOk(BASE, own);
    assertThat(mineView.get("summary").get("unsettled").asInt()).isEqualTo(own0 + 2);
    assertThat(mineView.get("diffs").toString()).contains(mineRef).contains(unknown.no).doesNotContain(theirsRef);
    JsonNode otherView = getOk(BASE, other);
    assertThat(otherView.get("summary").get("unsettled").asInt()).as("别的销售：自己客户的 1 条 + 认不出客户的 1 条").isEqualTo(other0 + 2);
    assertThat(otherView.get("diffs").toString()).contains(theirsRef).doesNotContain(mineRef);
    JsonNode all = getOk(BASE, fn);
    assertThat(all.get("summary").get("unsettled").asInt()).isEqualTo(fn0 + 3);
    assertThat(all.get("summary").get("total").asInt()).as("全部范围的总数比名下范围的多出范围外那些").isGreaterThan(mineView.get("summary").get("total").asInt());

    // 全部范围不核：库里没有的客户号照原来的口径导入（记差异、不加限制），不会被当成范围外整份拒绝
    TOPUP.reset();
    TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("50.00"), "9" + theirs + "999", "WDR-SCOPE-3", "completed", point.plus(Duration.ofMinutes(8)));
    assertThat(importCsv(fn, "nobody.csv", TOPUP.exportWithdrawalsCsv()).get("orphansNew").asInt()).isEqualTo(1);
  }
}
