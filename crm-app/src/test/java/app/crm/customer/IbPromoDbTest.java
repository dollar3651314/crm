package app.crm.customer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.customer.internal.IbPromoService;
import java.time.LocalDateTime;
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

/** B2-6：推广码生成/停用/落地页、组校验、账号归属分段。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-ib")
@ActiveProfiles("test")
class IbPromoDbTest {
  @Autowired
  IbPromoService service;
  @Autowired
  JdbcTemplate jdbc;

  long ibNodeId;
  long ibCustomer;
  String code;

  @BeforeEach
  void setUp() {
    clean();
    ibCustomer = customer("KH-IB-0001", "ib@example.test");
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?,NULL,1,NULL,'ACTIVE',?,?)",
        ibCustomer, LocalDateTime.now(), LocalDateTime.now());
    ibNodeId = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id=?", Long.class, ibCustomer);
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?,?,?,?,0,0,'ACTIVE',?)",
        8_300_001L, ibCustomer, "real\\standard", 100, LocalDateTime.now());
  }

  @AfterEach
  void tearDown() {
    clean();
  }

  private void clean() {
    jdbc.update("DELETE FROM promo_code");
    jdbc.update("DELETE FROM ib_account_owner");
    jdbc.update("DELETE FROM mt_account WHERE login = 8300001");
    jdbc.update("UPDATE customer SET parent_ib_id = NULL WHERE customer_no LIKE 'KH-IB-%'");
    jdbc.update("UPDATE ib_node SET parent_ib_id = NULL WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-IB-%')");
    jdbc.update("DELETE FROM ib_node WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-IB-%')");
    jdbc.update("DELETE FROM customer WHERE customer_no LIKE 'KH-IB-%'");
  }

  private long customer(String no, String email) {
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', '自然流量', ?, ?)", no, email, email, no, LocalDateTime.now(), LocalDateTime.now());
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, no);
  }

  private AdminContext ctx() {
    return new AdminContext(1, "tester", "t@example.test", "sa", Set.of(), "127.0.0.1", "hash", false);
  }

  @Test
  @DisplayName("生成推广码：IB+8 位十六进制、可重复取；落地页返回 IB 与组")
  void createAndPage() {
    Map<String, Object> r = service.createCode(ctx(), ibNodeId, "real\\standard");
    code = (String) r.get("code");
    assertThat(code).matches("IB[0-9A-F]{8}");
    Map<String, Object> page = service.promoPage(code.toLowerCase());
    assertThat(page.get("ibId")).isEqualTo(ibNodeId);
    assertThat(page.get("group")).isEqualTo("real\\standard");
    assertThat(page.get("link")).isEqualTo("/r/" + code);
  }

  @Test
  @DisplayName("停用后落地页 404；组不匹配拒绝")
  void disableAndGroup() {
    code = (String) service.createCode(ctx(), ibNodeId, "real\\standard").get("code");
    assertThatThrownBy(() -> service.resolve(code, "real\\ecn"))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("PROMO_GROUP_MISMATCH"));
    service.disable(ctx(), code);
    assertThatThrownBy(() -> service.promoPage(code))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("PROMO_CODE_NOT_FOUND"));
  }

  @Test
  @DisplayName("账号归属：换 IB 关旧段开新段，历史保留")
  void ownerSegments() {
    long second = customer("KH-IB-0002", "ib2@example.test");
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, status, became_ib_at_utc, created_at) VALUES (?,?,2,'ACTIVE',?,?)",
        second, ibNodeId, LocalDateTime.now(), LocalDateTime.now());
    long secondNode = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id=?", Long.class, second);

    service.assignOwner(ctx(), 8_300_001L, ibNodeId, "首挂");
    service.assignOwner(ctx(), 8_300_001L, secondNode, "换上级");
    assertThat(service.owner(8_300_001L).get("ibId")).isEqualTo(secondNode);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ib_account_owner WHERE login=8300001", Integer.class)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ib_account_owner WHERE login=8300001 AND effective_to IS NULL", Integer.class)).isEqualTo(1);
  }

  @Test
  @DisplayName("默认上级：只能设成已有 IB 的客户；清空允许")
  void defaultParent() {
    assertThatThrownBy(() -> service.setDefaultParent(ctx(), "KH-NOT-EXIST", null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("CUSTOMER_NOT_FOUND"));
    service.setDefaultParent(ctx(), "KH-IB-0001", "默认上级");
    assertThat(service.defaultParent()).isEqualTo(String.valueOf(ibCustomer));
    service.setDefaultParent(ctx(), null, "清空");
    assertThat(service.defaultParent()).isEmpty();
  }
}
