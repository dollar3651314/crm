package app.crm.tradeacct.internal;

import app.crm.admin.api.AdminContext;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 首页待办：开户单 / 改杠杆单待人工核对（说明书 03 AC-03-01"转待人工核对，客服待办 +1"、15 AC-15-07"30 分钟后待人工，客服待办 +1"）。
 * 开户单要 SP-04、改杠杆单要 SP-09，各自一条、写张数；去处理落到后台 MT5 › 开户单 / 改杠杆单（筛"待人工"）。没有截止（需求没给时限）。
 * 后台 MT5 页面第 2 批加（之前单子转了待人工，首页没有入口）。
 */
@Component
class MtManualTodoSource implements TodoSource {
  static final String SOURCE = "MT_MANUAL";
  private final JdbcTemplate jdbc;

  MtManualTodoSource(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Set<String> perms() {
    return Set.of("SP-04", "SP-09");
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    List<TodoItem> out = new ArrayList<>();
    // #46 审查：待办只给点进去看得到列表的人——开户单列表要 SP-01、改杠杆单列表要 SP-03（和页面标签的权限点对齐）
    if (ctx.has("SP-04") && ctx.has("SP-01")) {
      long n = count("SELECT COUNT(*) FROM mt_open_order WHERE status = 'MANUAL'");
      if (n > 0) {
        out.add(new TodoItem(SOURCE, "开户单 " + n + " 张待人工核对（MT5 里查不到结果）", n + (n == 1 ? " account opening needs" : " account openings need") + " a manual check",
            null, "/mt5/open?status=MANUAL", "去核对开户单", "Check openings"));
      }
    }
    if (ctx.has("SP-09") && ctx.has("SP-03")) {
      long n = count("SELECT COUNT(*) FROM mt_leverage_order WHERE status = 'MANUAL'");
      if (n > 0) {
        out.add(new TodoItem(SOURCE, "改杠杆单 " + n + " 张待人工核对（MT5 里查不到结果）", n + (n == 1 ? " leverage change needs" : " leverage changes need") + " a manual check",
            null, "/mt5/leverage?status=MANUAL", "去核对改杠杆单", "Check leverage changes"));
      }
    }
    return out;
  }

  private long count(String sql) {
    Long n = jdbc.queryForObject(sql, Long.class);
    return n == null ? 0 : n;
  }
}
