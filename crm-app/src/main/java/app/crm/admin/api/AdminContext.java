package app.crm.admin.api;

import app.crm.common.web.DataScope;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;

/**
 * 当前请求的后台身份（后台拦截器放进请求属性）。别的模块要知道"谁在操作"从这里取。
 * roleCode：预置角色的代码（sa 超管……），新建的角色为空；perms：角色的权限点（超管不看这个集合，按全部算，R-31-05）；
 * testAdmin = 测试管理员（只在测试环境，员工号 0，没有任何权限点，能调的接口按允许列表）。
 * <p>dataScopeCode 是本人角色上的 data_scope（R-31-02，第 1 批 D4-a1）：每次请求和权限点一起从库里读（{@code AdminAuthService}）；
 * {@link #dataScope()} 给出枚举，空的、认不出的值按最严的 OWN。
 * <p>teamStaffIds：数据范围是"本团队"时，本人当前所在团队的当前成员（含本人；第 5 批我方先给第 7 项，V43 员工团队段），认证时和数据范围一起读；
 * 别的范围、没有团队时为空集（TEAM 退成只看本人）。拼数据范围条件一律用 {@link #scope(String)}，不要自己传 null。
 */
public record AdminContext(long staffId, String name, String email, String roleCode, Set<String> perms, String ip, String sessionHash,
    boolean testAdmin, String dataScopeCode, Set<Long> teamStaffIds) {
  public static final String ATTR = "crm.admin.ctx";

  public AdminContext {
    perms = perms == null ? Set.of() : Set.copyOf(perms);
    teamStaffIds = teamStaffIds == null ? Set.of() : Set.copyOf(teamStaffIds);
  }

  /** 不带团队成员（测试、别的范围） */
  public AdminContext(long staffId, String name, String email, String roleCode, Set<String> perms, String ip, String sessionHash, boolean testAdmin,
      String dataScopeCode) {
    this(staffId, name, email, roleCode, perms, ip, sessionHash, testAdmin, dataScopeCode, null);
  }

  /** 不带数据范围的写法（测试管理员、单元测试）：按最严的 OWN 算；只有从库里认证出来的员工才带角色上的真值 */
  public AdminContext(long staffId, String name, String email, String roleCode, Set<String> perms, String ip, String sessionHash, boolean testAdmin) {
    this(staffId, name, email, roleCode, perms, ip, sessionHash, testAdmin, null);
  }

  /** 本人角色上的数据范围 */
  public DataScope dataScope() {
    return DataScope.of(dataScopeCode);
  }

  /** 按本人的数据范围拼条件（R-31-02）：salesColumn 是"客户当前的销售"那一列；本团队带上 {@link #teamStaffIds()} */
  public DataScope.Clause scope(String salesColumn) {
    return dataScope().clause(salesColumn, staffId, teamStaffIds);
  }

  public boolean superAdmin() {
    return !testAdmin && "sa".equals(roleCode);
  }

  /** 有没有这个权限点：超管全部有；测试管理员一个都没有 */
  public boolean has(String perm) {
    if (testAdmin) return false;
    return superAdmin() ? Perms.CODES.contains(perm) : perms.contains(perm);
  }

  /** 实际拥有的权限点（给前端显示菜单、按钮） */
  public Set<String> effectivePerms() {
    if (testAdmin) return Set.of();
    return superAdmin() ? Perms.CODES : perms;
  }

  public static AdminContext of(HttpServletRequest req) {
    Object o = req.getAttribute(ATTR);
    if (o instanceof AdminContext c) return c;
    throw new IllegalStateException("这个请求没有经过后台拦截器");
  }
}
