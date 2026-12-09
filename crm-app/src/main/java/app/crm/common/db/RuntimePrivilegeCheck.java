package app.crm.common.db;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 启动时查运行账号（crm-app 平时连库的账号）的权限（PR #8 测试审查 🔴1）：不许有全局权限、库级权限；只增的表只许 SELECT、INSERT。
 * 不对就拒绝启动——迁移账号和运行账号配成同一个、或者运行账号是镜像建的"整库全部权限"账号，都在这里拦下。
 * 只看 {@code SHOW GRANTS}（自己的权限，谁都看得到），不需要额外权限。
 */
@Component
public class RuntimePrivilegeCheck implements ApplicationRunner {
  private static final Pattern GRANT = Pattern.compile("^GRANT (.+?) ON (\\S+) TO .*$");
  private final JdbcTemplate jdbc;

  public RuntimePrivilegeCheck(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public void run(ApplicationArguments args) {
    List<String> p = problems(jdbc.queryForList("SHOW GRANTS", String.class));
    if (!p.isEmpty()) {
      throw new IllegalStateException("运行账号的数据库权限太大，拒绝启动（迁移账号和运行账号要分开，见项目地图第 9 条）：" + String.join("；", p));
    }
  }

  /** 不合要求的地方（空表示可以） */
  public static List<String> problems(List<String> grants) {
    List<String> out = new ArrayList<>();
    for (String g : grants) {
      Matcher m = GRANT.matcher(g.strip());
      if (!m.matches()) {
        // 角色、代理授权（GRANT PROXY、GRANT `role` TO ...）都不许
        out.add("不认识的授权：" + g);
        continue;
      }
      if (g.toUpperCase(Locale.ROOT).contains("WITH GRANT OPTION")) out.add("能再授权给别人（WITH GRANT OPTION）：" + g);
      String privs = m.group(1).toUpperCase(Locale.ROOT);
      String on = m.group(2).replace("`", "");
      if (on.equals("*.*")) {
        if (!privs.equals("USAGE")) out.add("有全局权限：" + privs);
      } else if (on.endsWith(".*")) {
        out.add("有库级权限（" + on + "）：" + privs);
      } else {
        String table = on.substring(on.indexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (RuntimeGrants.READ_ONLY.contains(table)) {
          for (String p : privs.split(",\\s*")) if (!p.equals("SELECT")) out.add("只读的表 " + table + " 多了权限：" + p);
        } else if (RuntimeGrants.APPEND_ONLY.contains(table)) {
          for (String p : privs.split(",\\s*")) if (!p.equals("SELECT") && !p.equals("INSERT")) out.add("只增的表 " + table + " 多了权限：" + p);
        } else {
          for (String p : privs.split(",\\s*")) {
            if (!List.of("SELECT", "INSERT", "UPDATE", "DELETE").contains(p)) out.add("表 " + table + " 多了权限：" + p);
          }
        }
      }
    }
    return out;
  }
}
