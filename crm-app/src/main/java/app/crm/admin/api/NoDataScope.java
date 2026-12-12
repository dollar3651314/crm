package app.crm.admin.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 后台列表接口不涉及客户数据范围时用它，必须写理由（D4-a1）。理由不能是空串——
 * 机器检查会读这个值，空串和不标一样算漏写。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface NoDataScope {
  /** 为什么这个列表不受数据范围影响（例如：审计日志按权限点隔离，不按客户归属） */
  String value();
}
