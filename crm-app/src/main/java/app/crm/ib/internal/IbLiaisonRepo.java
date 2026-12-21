package app.crm.ib.internal;

import app.crm.ib.api.IbLiaisons;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** {@link IbLiaisons} 的实现 */
@Component
class IbLiaisonRepo implements IbLiaisons {
  private final JdbcTemplate jdbc;

  IbLiaisonRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public long countOf(long staffId) {
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM ib_node n JOIN customer c ON c.id = n.customer_id"
        + " WHERE n.liaison_sales_id = ? OR (n.liaison_sales_id IS NULL AND c.sales_id = ?)", Long.class, staffId, staffId);
    return n == null ? 0 : n;
  }

  @Override
  public int handover(long fromStaff, long toStaff) {
    return jdbc.update("UPDATE ib_node SET liaison_sales_id = ? WHERE liaison_sales_id = ?", toStaff, fromStaff);
  }
}
