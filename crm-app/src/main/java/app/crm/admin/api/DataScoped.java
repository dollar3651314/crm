package app.crm.admin.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 后台列表接口带数据范围（D4-a1）。被标上的接口要么按 {@link AdminContext#dataScope()} 拼条件，
 * 要么在方法体里显式说明为什么不影响结果。
 * <p>机器检查：{@code app.crm.arch.DataScopeEndpointsTest} 扫编译产物，后台每个返回 {@code Paging.Page} 的 GET
 * 必须标 {@link DataScoped} 或 {@link NoDataScope}，漏一个就红。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface DataScoped {
}
