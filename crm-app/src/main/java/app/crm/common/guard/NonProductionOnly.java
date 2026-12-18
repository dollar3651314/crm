package app.crm.common.guard;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 只给测试环境的 Bean（第 1 批 D2：测试审批类型的处理器）。类上还要有 {@code @Profile(ProductionGuard.NON_PROD)}；
 * 万一 @Profile 被删了、生产里注册了这个 Bean，{@link ProductionGuard} 在连数据库之前拒绝启动（第二道）。
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface NonProductionOnly {}
