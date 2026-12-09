package app.crm.common.docno;

import java.sql.Date;
import java.time.LocalDate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 取单号：{@code doc_seq(type, server_day)} 一行一个计数，用 MySQL 的 {@code LAST_INSERT_ID(expr)} 在同一条语句里加一并取回，
 * 行锁保证并发下不重号。单独的事务：业务回滚也不回收号（号可以有空洞，不能重复）。
 */
@Component
public class DocNoAllocator {
  private final JdbcTemplate jdbc;

  public DocNoAllocator(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public String next(DocNo.Type type, LocalDate serverDay) {
    jdbc.update("INSERT INTO doc_seq (type, server_day, last_seq) VALUES (?, ?, LAST_INSERT_ID(1)) "
        + "ON DUPLICATE KEY UPDATE last_seq = LAST_INSERT_ID(last_seq + 1)", type.name(), Date.valueOf(serverDay));
    Long seq = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    return DocNo.format(type, serverDay, seq);
  }
}
