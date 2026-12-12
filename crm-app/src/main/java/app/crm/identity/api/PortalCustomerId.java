package app.crm.identity.api;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 门户控制器取当前客户号（拦截器已经放进 request 属性；没有就是没登录，拦截器已回 401）。
 * 放在 api 包：别的模块的门户控制器（kyc）也要用（第 2 轮 🟡11：以前在 identity.web，kyc 直接引了 identity 的内部类）。
 */
public final class PortalCustomerId {
  /** 拦截器放客户号用的 request 属性名 */
  public static final String ATTR = "crm.portal.customerId";

  private PortalCustomerId() {}

  public static long current() {
    var attrs = RequestContextHolder.getRequestAttributes();
    if (attrs instanceof ServletRequestAttributes s && s.getRequest().getAttribute(ATTR) instanceof Long id) return id;
    throw new IllegalStateException("没有门户会话（拦截器漏挂了？）");
  }
}
