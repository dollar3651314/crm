package app.crm.admin.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 后台接口要的权限点（技术方案 8.2 第 ③ 道）。后台拦截器对 {@code /api/admin/**} 默认拒绝：方法上（或类上）既没有这个注解、也没有
 * {@link LoginOnly}，一律 403。没有权限点的请求 403 并记一条审计"越权访问"（R-31-01）。
 * <p>写一个权限点（{@code @RequiresPermission("XT-01")}）= 要有这一个；写多个（{@code @RequiresPermission({"FY-01", "FY-02"})}）= 有其中<b>任一</b>即可，
 * 只用于读接口（第 5 批 B5-1，Amos 2026-12-20 定：返佣读接口 FY-01～04 任一即可查看）；写接口照旧只写自己那一个。空数组视同没声明，一律拒绝。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface RequiresPermission {
  /** 权限点编号（{@link Perms}）；多个 = 任一即可 */
  String[] value();
}
