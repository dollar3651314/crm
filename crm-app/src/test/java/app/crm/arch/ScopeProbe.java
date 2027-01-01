package app.crm.arch;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标在"按单号接口的数据范围探测用例"上（crm-batch-b#3，#328 审查 🟡1）：写明这条用例探的是哪些接口（"方法 路径"，和 {@code adminEndpoints.json} 同一写法）。
 * {@link ScopeProbeRegistryTest} 核对：登记表里每个接口指到的用例方法必须存在、是 {@code @Test}、并且这个注解里列了这个接口。
 * 探测的口径：拿范围外的单号和不存在的单号各调一次，响应（状态码 + body，去掉追踪号）一模一样，单子不变（见 {@code admin.auth.ScopeByIdProbeTest}）。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface ScopeProbe {
  String[] value();
}
