package app.crm.admin.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 后台列表接口按看的人的数据范围过滤（D4-a1）：被标上的接口要用 {@link AdminContext#dataScope()} 和
 * {@code DataScope.clause} 拼条件（ALL 不限、TEAM 本人 + 团队、OWN 只看本人；认不出的值按 OWN）。
 * <p>机器检查 M9：{@code app.crm.arch.DataScopeEndpointsTest} 扫编译产物，{@code /api/admin} 下每个列表接口
 * （返回分页、集合、数组、Stream，或登记在 M4 豁免名单里的）必须标 {@link DataScoped} 或 {@link NoDataScope}（二选一），漏一个就红。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface DataScoped {
}
