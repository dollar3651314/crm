package app.crm.admin.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 登录了就能用、不要权限点的后台接口（"我是谁"这类）。没有这个注解也没有 {@link RequiresPermission} 的接口一律 403。 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface LoginOnly {}
