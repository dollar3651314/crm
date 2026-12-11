package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.ModelAndView;

/**
 * 绕过页面发的 ★ 请求被拒时记一条"越权·★"审计（Amos 2026-12-11）。页面上这些操作本来就是灰的（★ 角色、★ 权限点、超管行只有超管能动），
 * 被拒说明有人直接调接口——记下是谁、哪个接口、要的是哪些 ★ 权限点、结果，<b>不发邮件</b>。
 *
 * <p>哪些算 ★ 被拒：{@link #STAR_CODES} 里的 403 错误码。生产代码里每个 403 错误码要么在这里、要么在 StarRefusalAuditTest 的"不算 ★"名单里
 * （机器检查：扫全部生产代码的 {@code BizException(403, ...)}，新加的 403 不归类就红）。
 *
 * <p>不让它被用来刷审计：每位员工 {@link #WINDOW} 内只记一条，期间再被拒的只计数，下一条记录里写"这之前还有 N 次没单独记"（只在这一个进程里算，
 * 和 PerStaffGate 一样；crm-app 是单实例，重启后最多多记一条）。
 *
 * <p>被拒这条路上别的什么都不变：在 Spring 统一错误处理之前看一眼异常、记审计（另起事务，业务事务这时已经整个回滚），返回 null 交回原来的错误处理，
 * 响应（403 + 错误码 + 文案）和以前一字不差；记审计本身出错只记日志，不影响响应。
 */
@Component
class StarRefusalAudit implements HandlerExceptionResolver, Ordered {
  private static final Logger log = LoggerFactory.getLogger(StarRefusalAudit.class);
  /** 算 ★ 被拒的 403 错误码：★ 角色只有超管能分给员工、★ 权限点只有超管能分给角色、★ 角色的数据范围只有超管能改、超管（拥有全部 ★）的事只有超管能做 */
  static final Set<String> STAR_CODES = Set.of(StaffService.HIGH_RISK_ROLE, "HIGH_RISK_PERM", "HIGH_RISK_SCOPE", "SUPER_ADMIN_ONLY");
  static final String ACTION = "越权·★";
  /** 每位员工多久最多记一条 */
  static final Duration WINDOW = Duration.ofMinutes(1);

  private final Audit audit;
  private final Clock clock;
  /** 员工号 → [上次记的时刻（毫秒）, 这之后没单独记的次数] */
  private final Map<Long, long[]> last = new ConcurrentHashMap<>();

  StarRefusalAudit(Audit audit, Clock clock) {
    this.audit = audit;
    this.clock = clock;
  }

  @Override
  public int getOrder() {
    return Ordered.HIGHEST_PRECEDENCE;
  }

  @Override
  public ModelAndView resolveException(HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
    if (ex instanceof BizException b && b.status() == 403 && STAR_CODES.contains(b.code()) && req.getAttribute(AdminContext.ATTR) instanceof AdminContext ctx) {
      try {
        record(ctx, req, b);
      } catch (RuntimeException e) {
        log.warn("记\"越权·★\"审计失败：{}", e.getClass().getName());
      }
    }
    return null;
  }

  private void record(AdminContext ctx, HttpServletRequest req, BizException b) {
    long now = clock.millis();
    long[] skipped = {-1};
    last.compute(ctx.staffId(), (k, v) -> {
      if (v != null && now - v[0] < WINDOW.toMillis()) {
        v[1]++;
        return v;
      }
      skipped[0] = v == null ? 0 : v[1];
      return new long[] {now, 0};
    });
    if (skipped[0] < 0) return;
    String api = AdminInterceptor.api(req);
    Map<String, Object> extra = new LinkedHashMap<>();
    extra.put("api", api);
    // 结果写错误码（不叫 code：Audit.SENSITIVE 里有 code，会被打码成"已改"）；页面按 auditLabels.json 的 *.result 翻成"已拒绝：★ 角色只有超管能分"这类话
    extra.put("result", b.code());
    Object perms = b.extra().get("perms");
    if (perms != null) extra.put("perms", perms);
    if (skipped[0] > 0) extra.put("notRecordedBefore", skipped[0]);
    Object vars = req.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
    String objectId = vars instanceof Map<?, ?> m && m.get("id") != null ? String.valueOf(m.get("id")) : null;
    String objectType = objectId == null ? null : api.contains("/api/admin/roles/") ? "role" : api.contains("/api/admin/staff/") ? "staff" : null;
    Actor actor = ctx.testAdmin() ? new Actor(Audit.ActorType.TEST_ADMIN, null, TestAdmin.NAME) : Actor.staff(ctx.staffId(), ctx.name());
    audit.writeAlone(new Entry(actor, AdminAuthService.CATEGORY, objectType, objectId, ACTION, null, null, extra, ctx.ip(), null, true));
  }
}
