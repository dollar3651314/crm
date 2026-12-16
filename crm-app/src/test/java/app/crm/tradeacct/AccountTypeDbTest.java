package app.crm.tradeacct;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.tradeacct.internal.AccountTypeService;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 第 2 轮 🔴B：账号类型可见性、杠杆档位、超管维护。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-type")
@ActiveProfiles("test")
class AccountTypeDbTest {
  @Autowired
  AccountTypeService service;
  @Autowired
  JdbcTemplate jdbc;

  private AdminContext ctx() {
    return new AdminContext(1, "tester", "t@example.test", "sa", Set.of(), "127.0.0.1", "hash", true);
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM mt_account_type WHERE code LIKE 'T_%'");
  }

  @Test
  @DisplayName("🔴B：隐藏类型不可选，杠杆档位外拒绝")
  void resolveRejectsInvisibleAndTier() {
    jdbc.update("INSERT INTO mt_account_type (code, name_zh, name_en, mt_group, leverage_tiers, visible, sort, created_at) VALUES ('T_HIDE','隐藏','Hidden','real\\\\standard','100,200',0,1,NOW(3))");
    assertThatThrownBy(() -> service.resolveForOpen("T_HIDE", 100))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("ACCOUNT_TYPE_INVALID"));
    jdbc.update("UPDATE mt_account_type SET visible=1 WHERE code='T_HIDE'");
    assertThatThrownBy(() -> service.resolveForOpen("T_HIDE", 500))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("LEVERAGE_TIER"));
    assertThat(service.resolveForOpen("T_HIDE", 200).group()).startsWith("real");
  }

  @Test
  @DisplayName("🔴B：超管新增类型，写审计")
  void saveWritesAudit() {
    service.save(ctx(), "T_PRO", "专业", "Pro", "real\\\\pro", List.of(100, 200, 500), true, 5, "新增");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_account_type WHERE code='T_PRO' AND name_zh='专业'", Integer.class)).isGreaterThanOrEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='mt_account_type' AND object_id='T_PRO'", Integer.class)).isGreaterThanOrEqualTo(1);
  }
}
