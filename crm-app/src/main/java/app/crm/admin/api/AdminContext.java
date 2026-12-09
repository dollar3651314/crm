package app.crm.admin.api;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 当前请求的后台身份（后台拦截器放进请求属性）。别的模块要知道"谁在操作"从这里取。
 * roleCode：预置角色的代码（sa 超管……），新建的角色为空；testAdmin = 测试管理员（只在测试环境，员工号 0）。
 * 权限点、数据范围在第 1 批 C 加进来。
 */
public record AdminContext(long staffId, String name, String email, String roleCode, String ip, String sessionHash, boolean testAdmin) {
  public static final String ATTR = "crm.admin.ctx";

  public boolean superAdmin() {
    return !testAdmin && "sa".equals(roleCode);
  }

  public static AdminContext of(HttpServletRequest req) {
    Object o = req.getAttribute(ATTR);
    if (o instanceof AdminContext c) return c;
    throw new IllegalStateException("这个请求没有经过后台拦截器");
  }
}
