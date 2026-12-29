package app.crm.admin.auth;

import app.crm.common.error.BizException;
import app.crm.common.guard.NonProductionOnly;
import app.crm.common.guard.ProductionGuard;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code crm demo-seed}（crm-demo-env#1，Amos 2026-12-25"没有 MT5 测试服，做一个模拟数据出来，让我将 crm 跑起来"）：只在测试环境。
 * 宿主机脚本经容器里的本机回环调这里（关卡同 {@link OpsController}：本机来源 + 容器里的随机令牌），拿一张"演示管理员"的邀请令牌，
 * 转给 mt5-sim 里的灌数程序当场激活、登录后台，再用真接口灌演示数据。
 * <p>生产三道：① 类上的非生产 profile，生产配置根本不注册；② {@link NonProductionOnly}：万一注册了，ProductionGuard 拒绝启动；
 * ③ 方法里再按 {@link ProductionGuard#isProduction} 判一次，生产一律 404（和令牌不对一样）。
 */
@RestController
@Profile(ProductionGuard.NON_PROD)
@NonProductionOnly
class DemoOpsController {
  record DemoAdminReq(String operator, Map<String, String> identity, Boolean resume) {}

  private final OpsController ops;
  private final StaffService staff;
  private final Reset2faService reset;
  private final boolean production;

  DemoOpsController(OpsController ops, StaffService staff, Reset2faService reset, Environment env) {
    this.ops = ops;
    this.staff = staff;
    this.reset = reset;
    this.production = ProductionGuard.isProduction(env);
  }

  @PostMapping("/internal/ops/demo-admin")
  Map<String, Object> demoAdmin(@RequestBody DemoAdminReq r, HttpServletRequest req) {
    ops.check(req);
    if (production) throw new BizException(404, "HTTP_404", "没有这个接口");
    try {
      return staff.demoAdmin(r.operator(), OpsController.identity(r.identity()), Boolean.TRUE.equals(r.resume()));
    } catch (BizException e) {
      if (OpsController.REFUSED_AUDITED.contains(e.code())) reset.serverRefused("demo-seed", r.operator(), e.getMessage(), OpsController.identity(r.identity()));
      throw e;
    }
  }
}
