package app.crm.common.web;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 数据范围（R-31-02，第 1 批 D4-a1）：角色上的一项，ALL 全部 / TEAM 本团队 / OWN 名下。名下 = 客户当前的销售是本人；
 * 本团队 = 客户当前的销售在本人所在团队（含本人）。列表、统计卡、关键字搜索都只算范围内的（35 的 LB-7）。
 *
 * <p>员工这一侧从后台请求上下文取（{@code AdminContext#dataScope()}）；客户列表、统计等要按它过滤的接口，用 {@link #clause} 拼 WHERE 条件，
 * 接口标 {@code @DataScoped}（机器检查 {@code DataScopeEndpointsTest}）。D4-a1 只放这个口子和单元测试，还没有接口用它（团队怎么划分等销售批次定）。
 */
public enum DataScope {
  ALL,
  TEAM,
  OWN;

  /** 列名只许"别名.列名"或"列名"（字母、数字、下划线）：列名是拼进 SQL 的，不能来自用户输入 */
  private static final Pattern COLUMN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}(?:\\.[A-Za-z_][A-Za-z0-9_]{0,63})?");

  /** 库里的值认不出（空、拼错）的按最严的 OWN 算（宁可少看，不要多看） */
  public static DataScope of(String code) {
    if (code == null) return OWN;
    try {
      return valueOf(code.strip().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      return OWN;
    }
  }

  public boolean seesAll() {
    return this == ALL;
  }

  /** 一段 WHERE 条件（不带 WHERE / AND）和它的参数，按顺序绑定 */
  public record Clause(String sql, List<Object> args) {
    public Clause {
      args = List.copyOf(args);
    }
  }

  /**
   * 按本人的数据范围拼条件：ALL → {@code 1 = 1}；OWN → {@code 列 = 本人}；TEAM → {@code 列 IN (团队成员…)}，团队成员总是含本人
   * （没给团队、团队是空的，就只有本人）。{@code salesColumn} 是"客户当前的销售"那一列（例如 {@code c.sales_id}），只许字面写死的列名，
   * 不合法直接抛 IllegalArgumentException。
   */
  public Clause clause(String salesColumn, long staffId, Collection<Long> teamStaffIds) {
    if (salesColumn == null || !COLUMN.matcher(salesColumn).matches()) throw new IllegalArgumentException("数据范围的列名不合法：" + salesColumn);
    return switch (this) {
      case ALL -> new Clause("1 = 1", List.of());
      case OWN -> new Clause(salesColumn + " = ?", List.of(staffId));
      case TEAM -> {
        Set<Long> ids = new LinkedHashSet<>();
        ids.add(staffId);
        if (teamStaffIds != null) for (Long id : teamStaffIds) if (id != null) ids.add(id);
        List<Object> args = new ArrayList<>(ids);
        yield new Clause(salesColumn + " IN (" + String.join(", ", java.util.Collections.nCopies(ids.size(), "?")) + ")", args);
      }
    };
  }
}
