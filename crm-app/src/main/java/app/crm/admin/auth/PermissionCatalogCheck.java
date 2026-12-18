package app.crm.admin.auth;

import app.crm.admin.api.Perms;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 启动时把代码里的权限点（{@link Perms}）和 {@code permission} 表逐条比对（技术方案 8.2）：编号、★ 有一处对不上就拒绝启动。 */
@Component
class PermissionCatalogCheck implements ApplicationRunner {
  private final JdbcTemplate jdbc;

  PermissionCatalogCheck(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public void run(ApplicationArguments args) {
    Map<String, Boolean> db = new LinkedHashMap<>();
    jdbc.query("SELECT code, high_risk FROM permission", rs -> {
      db.put(rs.getString(1), rs.getBoolean(2));
    });
    List<String> p = problems(db);
    if (!p.isEmpty()) throw new IllegalStateException("权限点和数据库对不上，拒绝启动：" + String.join("；", p));
  }

  static List<String> problems(Map<String, Boolean> db) {
    List<String> out = new ArrayList<>();
    for (Perms.Perm p : Perms.ALL) {
      Boolean hr = db.get(p.code());
      if (hr == null) out.add("库里没有 " + p.code());
      else if (hr != p.highRisk()) out.add(p.code() + " 的 ★ 和代码不一致");
    }
    for (String c : db.keySet()) if (!Perms.BY_CODE.containsKey(c)) out.add("代码里没有 " + c);
    return out;
  }
}
