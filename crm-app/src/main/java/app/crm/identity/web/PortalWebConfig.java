package app.crm.identity.web;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 门户拦截器挂在 /api/portal/**；注册、登录、发验证码、找回密码本身不过会话这一关 */
@Configuration
class PortalWebConfig implements WebMvcConfigurer {
  private final PortalAuthInterceptor interceptor;

  PortalWebConfig(PortalAuthInterceptor interceptor) {
    this.interceptor = interceptor;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(interceptor).addPathPatterns("/api/portal/**").excludePathPatterns("/api/portal/auth/**");
  }
}
