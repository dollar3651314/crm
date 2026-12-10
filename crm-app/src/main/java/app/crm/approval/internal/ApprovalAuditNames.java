package app.crm.approval.internal;

import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.AuditObjectNames;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 审计日志页里审批单的显示名 = APR- 单号（{@link AuditObjectNames}；PR #18 产品审查 🔴1）。单号是单据编号、不含个人信息，
 * 看得到这条审计的人（超管，或只看"资金"类的人看资金类审批的记录）都给；不给审什么、发起人这些内容。
 */
@Component
class ApprovalAuditNames implements AuditObjectNames {
  private final JdbcTemplate jdbc;

  ApprovalAuditNames(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String objectType() {
    return ApprovalCenter.OBJECT;
  }

  @Override
  public Map<String, String> names(Collection<String> ids, boolean superAdmin) {
    List<Long> n = AuditObjectNames.numericIds(ids);
    if (n.isEmpty()) return Collections.emptyMap();
    Map<String, String> out = new LinkedHashMap<>();
    jdbc.query("SELECT id, approval_no FROM approval WHERE id IN (" + String.join(",", Collections.nCopies(n.size(), "?")) + ")",
        rs -> {
          out.put(String.valueOf(rs.getLong(1)), rs.getString(2));
        }, n.toArray());
    return out;
  }
}
