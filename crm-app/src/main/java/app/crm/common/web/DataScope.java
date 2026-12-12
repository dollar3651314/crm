package app.crm.common.web;

import java.util.Locale;

/**
 * 数据范围（R-31-02）：ALL 全部 / TEAM 本团队 / OWN 名下。
 * <p>D4-a1 只放定义和 {@link AdminContext} 的读取口子；第 1 批还没有客户表，拼 SQL 条件（{@code DataScope#sqlWhere}）
 * 等到有客户数据的批次再接。这里先保证：角色上的 data_scope 能一路从库里读到请求上下文，员工列表也能读出来、能筛。
 */
public enum DataScope {
  ALL,
  TEAM,
  OWN;

  /** 库里的值不认识的按最严的 OWN 算（宁可少看，不要多看） */
  public static DataScope of(String code) {
    if (code == null) return OWN;
    try {
      return valueOf(code.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      return OWN;
    }
  }

  public boolean seesAll() {
    return this == ALL;
  }
}
