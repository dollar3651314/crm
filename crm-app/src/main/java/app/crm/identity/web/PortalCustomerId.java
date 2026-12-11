package app.crm.identity.web;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** 门户控制器取当前客户号（拦截器已经放进 request 属性；没有就是没登录，拦截器已回 401） */
public final class PortalCustomerId {
  private PortalCustomerId() {}

  public static long current() {
    var attrs = RequestContextHolder.getRequestAttributes();
    if (attrs instanceof ServletRequestAttributes s && s.getRequest().getAttribute(PortalAuthInterceptor.ATTR) instanceof Long id) return id;
    throw new IllegalStateException("没有门户会话（拦截器漏挂了？）");
  }
}
