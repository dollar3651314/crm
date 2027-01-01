package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 后台 IB 列表显示真实状态（crm-regression-fix-b#1 第 10 项）：IB 的客户被禁用期间不显示"正常"。本类造的客户、IB 在类结束时删掉 */
class IbListStatusDbTest extends AdminTestSupport {
  static app.crm.arch.LeftoverRowsGuard.Marks marks;
  @Autowired app.crm.ib.internal.IbListService ibList;
  final LocalDateTime now = LocalDateTime.now();

  @BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  long customer() {
    String no = "R6B" + UUID.randomUUID().toString().replace("-", "").substring(0, 9).toUpperCase();
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', '自然流量', ?, ?)", no, no + "@example.test", no.toLowerCase() + "@example.test", no, now, now);
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no=?", Long.class, no);
  }

  @Test
  @DisplayName("crm-regression-fix-b#1 第 10 项：IB 的客户被禁用期间，IB 列表显示\"已停用（客户已禁用）\"，不显示\"正常\"；筛\"正常\"不含它、筛\"已停用\"含它；IB 本身停用照旧；详情同列表")
  void ibListCustomerDisabled() {
    String key = "IBST" + System.nanoTime();
    long[] c = new long[3];
    String[] node = {"ACTIVE", "ACTIVE", "SUSPENDED"};
    String[] cust = {"ACTIVE", "DISABLED", "DISABLED"};
    for (int k = 0; k < 3; k++) {
      c[k] = customer();
      jdbc.update("UPDATE customer SET name=?, status=? WHERE id=?", key + "-" + k, cust[k], c[k]);
      jdbc.update("INSERT INTO ib_node (customer_id, level, status, became_ib_at_utc, created_at) VALUES (?, 1, ?, ?, ?)", c[k], node[k], now, now);
    }
    java.util.function.Function<String, java.util.Map<String, Object>> by = (suffix) -> ibList.list(key, null, null, null, 50, null).items().stream()
        .filter(m -> (key + "-" + suffix).equals(m.get("name"))).findFirst().orElseThrow();
    assertThat(by.apply("0").get("status")).isEqualTo("ACTIVE");
    assertThat(by.apply("1").get("status")).as("IB 正常、客户被禁用").isEqualTo("CUSTOMER_DISABLED");
    assertThat(by.apply("2").get("status")).as("IB 本身停用").isEqualTo("SUSPENDED");
    assertThat(ibList.list(key, null, null, "ACTIVE", 50, null).items()).extracting(m -> m.get("name")).containsExactly(key + "-0");
    assertThat(ibList.list(key, null, null, "SUSPENDED", 50, null).items()).extracting(m -> m.get("name")).containsExactlyInAnyOrder(key + "-1", key + "-2");
    // crm-accept-fix#1 🟢1：关键字里的 _ % 按字面找（转义符换成 !，不靠反斜杠）：把最后一位换成 _、开头加 %，都一个也搜不到
    assertThat(ibList.list(key.substring(0, key.length() - 1) + "_", null, null, null, 50, null).items()).as("_ 不当通配").isEmpty();
    assertThat(ibList.list(key + "_0", null, null, null, 50, null).items()).as("_ 不当通配（-0 里的 - 不是 _）").isEmpty();
    assertThat(ibList.list("%" + key.substring(1), null, null, null, 50, null).items()).as("% 不当通配").isEmpty();
  }
}
