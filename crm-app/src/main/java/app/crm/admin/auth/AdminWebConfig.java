package app.crm.admin.auth;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 后台拦截器挂在 /api/admin/**；登录本身（/api/admin/auth/**）不过会话这一关，白名单在登录服务里查 */
@Configuration
class AdminWebConfig implements WebMvcConfigurer {
  private final AdminInterceptor interceptor;

  AdminWebConfig(AdminInterceptor interceptor) {
    this.interceptor = interceptor;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(interceptor).addPathPatterns("/api/admin/**").excludePathPatterns("/api/admin/auth/**");
  }
}
