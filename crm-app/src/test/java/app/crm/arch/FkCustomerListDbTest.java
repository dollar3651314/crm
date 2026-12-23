package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 规则 17 的外键名单（{@link LockOrder#FK_CUSTOMER}）对着测试库（迁移跑完的结构）核对：引用 customer(id) 的外键一条不多、一条不少，
 * 列名也对得上。新加引用 customer 的外键不登记就红（#177 复审：customer 自引用 fk_customer_parent_ib 漏过一次）。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-fk-customer")
@ActiveProfiles("test")
class FkCustomerListDbTest {
  @Autowired
  JdbcTemplate jdbc;

  @Test
  @DisplayName("规则 17：FK_CUSTOMER 和库里所有 REFERENCES customer(id) 的外键（表 → 列）完全一致")
  void fkListMatchesSchema() {
    Map<String, String> db = new HashMap<>();
    jdbc.query("SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA = DATABASE()"
        + " AND REFERENCED_TABLE_NAME = 'customer' AND REFERENCED_COLUMN_NAME = 'id'", rs -> {
          String prev = db.put(rs.getString(1).toLowerCase(java.util.Locale.ROOT), rs.getString(2).toLowerCase(java.util.Locale.ROOT));
          assertThat(prev).as("同一张表引用 customer 两次（规则 17 的名单一张表只认一列，要扩展）：" + rs.getString(1)).isNull();
        });
    assertThat(db).as("库里引用 customer 的外键至少有 14 条（13 张子表 + customer 自引用），查询没写错").hasSizeGreaterThanOrEqualTo(14);
    assertThat(LockOrder.FK_CUSTOMER).as("LockOrder.FK_CUSTOMER 要和库里引用 customer 的外键一致（新外键要登记）").isEqualTo(db);
  }
}
